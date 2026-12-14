package kr.ac.kongju.knupick

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.*
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal object SchoolSyncCoordinator {
    val mutex = Mutex()
    private val guard = Any()
    private var backgroundLms: Job? = null
    private var weeklyReaders = 0
    private var foregroundIdle = CompletableDeferred(Unit)
    private val latestWeeklyReads = ConcurrentHashMap<Int, Long>()

    private class BackgroundLmsDeferred : CancellationException("Foreground weekly read requested")

    fun recordWeeklyRead(courseId: Int) {
        latestWeeklyReads[courseId] = SystemClock.elapsedRealtimeNanos()
    }

    fun weeklyReadVersions(): Map<Int, Long> = latestWeeklyReads.toMap()

    suspend fun <T> withWeeklyRead(read: suspend () -> T): T {
        val background = synchronized(guard) {
            if (weeklyReaders++ == 0) foregroundIdle = CompletableDeferred()
            backgroundLms
        }
        try {
            background?.cancel(BackgroundLmsDeferred())
            return mutex.withLock { read() }
        } finally {
            synchronized(guard) { if (--weeklyReaders == 0) foregroundIdle.complete(Unit) }
        }
    }

    suspend fun awaitForeground() {
        synchronized(guard) { foregroundIdle }.await()
        mutex.withLock {}
    }

    suspend fun <T> withBackgroundLms(busy: T, deferred: T, sync: suspend () -> T): T = try {
        // Cancel the read-only attempt while leaving its WorkManager job free to retry.
        coroutineScope {
            val attempt = currentCoroutineContext().job
            synchronized(guard) {
                if (weeklyReaders > 0) return@coroutineScope deferred
                if (!mutex.tryLock()) return@coroutineScope busy
                backgroundLms = attempt
            }
            try {
                currentCoroutineContext().ensureActive()
                sync()
            } finally {
                synchronized(guard) {
                    backgroundLms = null
                    mutex.unlock()
                }
            }
        }
    } catch (_: BackgroundLmsDeferred) {
        currentCoroutineContext().ensureActive()
        if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsRefresh", "tab=weekly event=background_deferred")
        deferred
    }
}

internal suspend fun <T> syncWithPreparedPortal(
    readLms: suspend (onCourses: (List<LmsCourse>) -> Unit) -> T,
    preparePortal: suspend () -> Unit,
    readBoards: suspend (List<LmsCourse>) -> T,
): Pair<T, T?> = coroutineScope {
    val coursesReady = CompletableDeferred<List<LmsCourse>>()
    val portal = async {
        preparePortal()
        coursesReady.await().takeIf { it.isNotEmpty() }?.let { readBoards(it) }
    }
    val lms = try { readLms { coursesReady.complete(it) } }
    finally { coursesReady.complete(emptyList()) }
    lms to portal.await()
}

/** One account-scoped periodic job, persistent deduplication, and device-local notifications. */
internal object AndroidLmsBackground {
    private const val WORK = "knu-lms-background"
    private const val PORTAL_INITIAL_SYNC = "knu-portal-boards-initial"
    private const val CHANNEL = "lms_updates"
    private const val OPEN_LMS = "knu_open_lms"
    private const val OPEN_LMS_ITEM = "kr.ac.kongju.knupick.OPEN_LMS_ITEM"
    private const val NOTIFICATION_ID = 1
    private const val COURSE_ID = "course_id"
    private const val ITEM_KIND = "item_kind"
    private const val ITEM_ID = "item_id"
    private const val OPEN_INBOX = "lms_open_inbox"
    private const val CONVERSATION_ID = "lms_conversation_id"
    private const val SCHOOL_URL = "lms_school_url"
    private const val PORTAL_TARGET = "portal_target"
    private val inboxTypes = setOf(LmsAlertType.Assignment, LmsAlertType.Message,
        LmsAlertType.ConversationAdded, LmsAlertType.ConversationCreated)
    private val courseActivityTypes = setOf(LmsAlertType.DueDateChange, LmsAlertType.File, LmsAlertType.Grade,
        LmsAlertType.Invitation, LmsAlertType.SubmissionComment)
    private val schoolActivityUrl = Regex("""https://knulms\.kongju\.ac\.kr/(?:courses/[1-9][0-9]*(?:/files)?)?""")
    val accountGuard = Any()
    private val scheduledSync = Mutex()
    private val activeInboxReads = MutableStateFlow<Map<Pair<String, String>, Int>>(emptyMap())
    val inboxReads = activeInboxReads.asStateFlow()
    private val activeLmsReads = MutableStateFlow<Map<Pair<String, String>, Map<LmsRefreshTarget, Int>>>(emptyMap())
    val lmsReads = activeLmsReads.asStateFlow()
    private fun prefs(context: Context) = context.getSharedPreferences("knu_lms_background", Context.MODE_PRIVATE)
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun owner(server: String, student: String) = digest("$server\n$student")
    private fun initialWork(owner: String) = "$PORTAL_INITIAL_SYNC:$owner"
    private fun notificationTagPrefix(owner: String) = "lms:$owner:"
    private fun keys(data: DeviceLmsData) = (data.tasks.mapNotNull { it.external_id } + data.deleted_ids).toSet()
    private fun LmsTask.lectureCourseId(): Int? =
        external_id?.takeIf { it.startsWith("lecture_item:") }?.substringAfter(':')?.substringBefore(':')?.toIntOrNull()

    internal fun restoreLearningTarget(
        context: Context, account: String, notificationKey: String, target: LmsCourseItemTarget?,
    ): LmsCourseItemTarget? {
        if (target?.kind != LmsCourseItemKind.Learning || target.itemId != null || !notificationKey.startsWith("lms:")) {
            return target
        }
        val prefix = "learning:${target.courseId}:"
        val seen = prefs(context).getStringSet("${digest(account)}.seen", emptySet()).orEmpty()
        val itemId = seen.firstOrNull { it.startsWith(prefix) && "lms:${digest(it)}" == notificationKey }
            ?.removePrefix(prefix)?.toLongOrNull()?.takeIf { it > 0 }
        return target.copy(itemId = itemId)
    }

    fun alertPreferences(context: Context, server: String, student: String): LmsAlertPreferences {
        val id = owner(server, student)
        return LmsAlertPreferences(alertsEnabled(context, id), alertTypes(context, id))
    }

    private fun alertsEnabled(context: Context, id: String) = prefs(context).getBoolean("$id.alerts_enabled", true)

    private fun canSendAlerts(context: Context, id: String) =
        alertsEnabled(context, id) && notificationAllowed(context)

    private fun activeAlertTypes(context: Context, id: String): Set<LmsAlertType> =
        if (canSendAlerts(context, id)) alertTypes(context, id) else emptySet()

    fun setAlertsEnabled(context: Context, server: String, student: String, enabled: Boolean) {
        synchronized(accountGuard) {
            val id = owner(server, student)
            if (alertsEnabled(context, id) == enabled) return
            val settings = prefs(context)
            val edit = settings.edit().putBoolean("$id.alerts_enabled", enabled)
            resetLearningAlertBaseline(settings, edit, id)
            if (enabled) {
                edit.putLong("$id.inbox.checkpoint", System.currentTimeMillis())
                for (type in courseActivityTypes) {
                    val revision = "$id.alertRevision.${type.name}"
                    edit.putLong(revision, settings.getLong(revision, 0) + 1)
                }
                settings.all.keys.filter { it.startsWith("$id.courseAlert.") }.forEach(edit::remove)
            }
            edit.apply()
            if (!enabled) cancelNotifications(context, id)
        }
    }

    private fun alertTypes(context: Context, id: String): Set<LmsAlertType> =
        LmsAlertType.entries.filterTo(mutableSetOf()) {
            prefs(context).getBoolean("$id.alert.${it.name}", it.defaultEnabled)
        }

    fun setAlertType(context: Context, server: String, student: String, type: LmsAlertType, enabled: Boolean) {
        synchronized(accountGuard) {
            val id = owner(server, student)
            val settings = prefs(context)
            val previous = alertTypes(context, id)
            val edit = settings.edit().putBoolean("$id.alert.${type.name}", enabled)
            if (enabled && type in inboxTypes && previous.none { it in inboxTypes }) {
                edit.putLong("$id.inbox.checkpoint", System.currentTimeMillis())
            }
            if (type == LmsAlertType.Assignment && enabled != (type in previous)) {
                resetLearningAlertBaseline(settings, edit, id)
            }
            if (type in courseActivityTypes && enabled != (type in previous)) {
                val revision = "$id.alertRevision.${type.name}"
                edit.putLong(revision, settings.getLong(revision, 0) + 1)
                settings.all.keys.filter { it.startsWith("$id.courseAlert.${type.name}.") }.forEach(edit::remove)
            }
            edit.apply()
        }
    }

    private fun resetLearningAlertBaseline(settings: SharedPreferences, edit: SharedPreferences.Editor, id: String) {
        val revision = "$id.learning.revision"
        edit.putLong(revision, settings.getLong(revision, 0) + 1)
        settings.all.keys.filter { it.startsWith("$id.learning.initialized.") }.forEach(edit::remove)
    }

    private fun cancelNotifications(context: Context, owner: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(owner.hashCode())
        manager.activeNotifications.filter { it.tag?.startsWith(notificationTagPrefix(owner)) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    fun restore(context: Context): Unit = synchronized(accountGuard) {
        val session = AndroidSessionStore(context)
        val cached = AndroidAcademicStore(context).read(session.serverUrl) ?: run { stop(context); return@synchronized }
        val id = owner(session.serverUrl, cached.student_id)
        val settings = prefs(context)
        val previousOwner = settings.getString("owner", null)
        val changed = previousOwner != id
        val manager = WorkManager.getInstance(context)
        if (changed && previousOwner != null) {
            manager.cancelUniqueWork(initialWork(previousOwner))
            cancelNotifications(context, previousOwner)
        }
        settings.edit().putString("owner", id).apply()
        cached.lms?.let { lms ->
            val lists = AndroidCourseListStore(context, session.serverUrl, cached.student_id)
            val existing = lms.courses.filter { !settings.contains(assignmentBaselineKey(id, it)) }.mapNotNull { course ->
                lists.read(course, AndroidCourseListStore.Assignments)?.let { course to it.value }
            }
            if (existing.isNotEmpty()) {
                val assignments = existing.associate { (course, groups) -> course.course_id to groups }
                AndroidAcademicStore(context).update(session.serverUrl, cached.student_id) { latest ->
                    val updated = latest.lms?.withAssignmentLists(assignments) ?: return@update null
                    if (updated == latest.lms) null else latest.copy(lms = updated,
                        synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
                }
                existing.forEach { (course, groups) -> recordAssignmentSnapshot(settings, id, course, groups) }
            }
        }
        val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<LmsSyncWorker>(15, TimeUnit.MINUTES)
            .setInputData(workDataOf("owner" to id))
            .setInitialDelay(15, TimeUnit.MINUTES)
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .addTag(WORK).build()
        manager.enqueueUniquePeriodicWork(WORK,
            if (changed) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP, request)
        if (cached.portal_boards == null && cached.lms?.courses?.isNotEmpty() == true &&
            (!settings.getBoolean("$id.expired", false) ||
                AndroidSchoolCredentials(context).read(session.serverUrl, cached.student_id) != null)) {
            val initial = OneTimeWorkRequestBuilder<LmsSyncWorker>()
                .setInputData(workDataOf("owner" to id))
                .setConstraints(network)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .addTag(PORTAL_INITIAL_SYNC).build()
            manager.enqueueUniqueWork(initialWork(id), ExistingWorkPolicy.KEEP, initial)
        }
    }
    fun stop(context: Context) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(WORK)
        val id = prefs(context).getString("owner", null)
        if (id != null) {
            manager.cancelUniqueWork(initialWork(id))
            cancelNotifications(context, id)
        }
        prefs(context).edit().remove("owner").apply()
    }
    fun foregroundSaved(context: Context, server: String, data: DevicePortalData, checkAlerts: Boolean = false) {
        val id = owner(server, data.student_id)
        data.lms?.let { lms ->
            val settings = prefs(context)
            val edit = settings.edit().remove("$id.issue").putBoolean("$id.expired", false)
            if (!checkAlerts) {
                edit.putStringSet("$id.seen", settings.getStringSet("$id.seen", emptySet()).orEmpty().toSet() + keys(lms))
                    .putBoolean("$id.initialized", true)
            }
            edit.apply()
        }
        restore(context)
        if (checkAlerts && prefs(context).getString("owner", null) == id) notifyNewItems(context, id, data)
        AndroidAcademicStore.changes.tryEmit(Unit)
    }

    suspend fun checkManualAlerts(context: Context, server: String, student: String) = withContext(Dispatchers.IO) {
        val id = owner(server, student)
        val session = AndroidSessionStore(context)
        fun current() = session.serverUrl == server && prefs(context).getString("owner", null) == id
        if (!current() || activeAlertTypes(context, id).isEmpty()) return@withContext
        SchoolSyncCoordinator.mutex.withLock {
            if (!current()) return@withLock
            val snapshot = AndroidAcademicStore(context).read(server, student) ?: return@withLock
            val source = schoolCanvasReader(context, student, AndroidCanvasReadCache(context, server, student, ::current))
            try {
                withTimeout(15_000) { source.verify(student) }
                if (current()) syncInboxAlerts(context, id, snapshot, source)
                if (current()) syncCourseActivityAlerts(context, id, snapshot, source)
                if (BuildConfig.DEBUG && current()) android.util.Log.d("KnuLmsAlerts", "manual_alert_check_done")
            } catch (_: TimeoutCancellationException) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsAlerts", "manual_alert_check_timed_out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsAlerts", "manual_alert_check_failed type=${e.javaClass.simpleName}")
            } finally {
                source.close()
            }
        }
    }
    data class Status(val issue: String? = null, val syncFailed: Boolean = false)
    fun status(context: Context): Status {
        val settings = prefs(context)
        val id = settings.getString("owner", null) ?: return Status()
        val issue = settings.getString("$id.issue", null)
        return Status(issue ?: if (alertsEnabled(context, id) && !notificationAllowed(context))
            "LMS 알림이 꺼져 있습니다. 알림 설정에서 허용해주세요." else null,
            syncFailed = issue != null)
    }
    fun sessionVerified(context: Context, server: String, student: String) {
        val id = owner(server, student)
        if (prefs(context).getString("owner", null) == id) issue(context, id, null)
    }
    private fun issue(context: Context, id: String, message: String?, expired: Boolean = false) {
        prefs(context).edit().putString("$id.issue", message).putBoolean("$id.expired", expired).apply()
        AndroidAcademicStore.changes.tryEmit(Unit)
    }
    fun shouldAskNotificationPermission(context: Context) = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
        !prefs(context).getBoolean("notification_permission_requested", false)
    fun notificationPermissionRequested(context: Context) { prefs(context).edit().putBoolean("notification_permission_requested", true).apply() }
    fun shouldAskBatteryExemption(context: Context): Boolean =
        !batteryUnrestricted(context) &&
        !prefs(context).getBoolean("battery_exemption_requested", false)
    fun batteryExemptionRequested(context: Context) { prefs(context).edit().putBoolean("battery_exemption_requested", true).apply() }
    fun batteryUnrestricted(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    fun notificationAllowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun newItems(context: Context, id: String, data: DeviceLmsData): List<LmsTask> {
        val settings = prefs(context)
        val seen = settings.getStringSet("$id.seen", emptySet()).orEmpty().toSet()
        val new = if (!settings.getBoolean("$id.initialized", false)) emptyList() else data.tasks.filter {
            it.external_id != null && it.external_id !in seen && !it.is_done && it.task_type == "notice"
        }
        // Persist before notifying: a retry, process restart or a recurring item cannot alert twice.
        check(settings.edit().putStringSet("$id.seen", seen + keys(data)).putBoolean("$id.initialized", true).commit())
        return new
    }

    internal fun notifyNewItems(context: Context, id: String, snapshot: DevicePortalData) {
        val lms = snapshot.lms ?: return
        postNotifications(context, snapshot, newItems(context, id, lms))
    }

    internal fun postNotifications(context: Context, snapshot: DevicePortalData, items: List<LmsTask>) {
        val courses = snapshot.lms?.courses.orEmpty()
        val alerts = items.mapNotNull { task ->
            val key = task.external_id ?: return@mapNotNull null
            val type = if (task.task_type == "assignment") LmsAlertType.Assignment else LmsAlertType.Announcement
            LmsAlert(key, task.title, type, task.course_name, task.courseItemTarget(courses))
        }
        postAlerts(context, snapshot, alerts)
    }

    internal fun postAlerts(context: Context, snapshot: DevicePortalData, items: List<LmsAlert>): Unit = synchronized(accountGuard) {
        if (items.isEmpty()) return
        val server = AndroidSessionStore(context).serverUrl
        val id = owner(server, snapshot.student_id)
        if (prefs(context).getString("owner", null) != id) return
        val enabled = activeAlertTypes(context, id)
        if (enabled.isEmpty()) return
        for (item in items) {
            val setting = if (item.type == LmsAlertType.LearningItem) LmsAlertType.Assignment else item.type
            if (setting !in enabled) continue
            val label = if (item.type == LmsAlertType.Assignment) "새 과제" else item.type.title
            val subtitle = listOfNotNull(label, item.courseName).joinToString(" · ")
            postSchoolNotification(context, server, snapshot.student_id, id, RecentNotification(
                "lms:${digest(item.key)}", item.title, subtitle, System.currentTimeMillis(),
                lmsTarget = item.target, lmsInbox = item.opensInbox, lmsUrl = item.schoolUrl,
                lmsConversationId = item.conversationId,
            ))
        }
    }

    private fun notifyPortalChanges(
        context: Context, server: String, snapshot: DevicePortalData, id: String, boards: PortalBoardsSnapshot,
    ) {
        val settings = prefs(context)
        val edit = settings.edit()
        val courses = snapshot.lms?.courses.orEmpty().associateBy { it.course_id }
        val alerts = mutableListOf<RecentNotification>()
        for ((courseId, categories) in boards.courses) {
            val course = courses[courseId] ?: continue
            for ((category, posts) in categories) {
                val key = "$id.portal.${boards.year}.${boards.semester}.$courseId.${category.name}"
                val previous = settings.getStringSet(key, null)?.associate { entry ->
                    entry.substringAfter(':') to entry.substringBefore(':').toInt()
                }
                val changes = category.observeAlerts(posts, previous)
                if (changes.seen != previous) {
                    edit.putStringSet(key, changes.seen.mapTo(mutableSetOf()) { (postId, count) -> "$count:$postId" })
                }
                for (post in changes.newPosts) {
                    val target = PortalBoardTarget(boards.year, boards.semester, courseId, category, post.id)
                    val label = when (category) {
                        PortalBoardCategory.Board -> "새 게시글"
                        PortalBoardCategory.LectureNotes -> "새 강의록"
                        PortalBoardCategory.Questions -> "내 질의사항에 새 답변"
                        PortalBoardCategory.Reports -> "새 리포트"
                    }
                    val revision = changes.seen.getValue(post.id)
                    alerts += RecentNotification("portal:${digest("$key:${post.id}:$revision")}",
                        post.title, "$label · ${course.course_name}", System.currentTimeMillis(), portalTarget = target)
                }
            }
        }
        if (edit.commit() && canSendAlerts(context, id)) {
            alerts.forEach { postSchoolNotification(context, server, snapshot.student_id, id, it) }
        }
    }

    private fun postSchoolNotification(context: Context, server: String, student: String, id: String, item: RecentNotification) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "LMS 알림", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "과목 활동, 대화 및 포털 게시판 알림" })
        }
        val itemKey = item.key.substringAfter(':')
        val target = item.lmsTarget
        val intent = Intent(context, MainActivity::class.java).setAction(OPEN_LMS_ITEM)
            .setData(Uri.Builder().scheme("knupick").authority("lms").appendPath(id).appendPath(itemKey).build())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(COURSE_ID, target?.courseId ?: 0)
            .putExtra(ITEM_KIND, target?.kind?.name)
            .putExtra(ITEM_ID, target?.itemId ?: 0L)
            .putExtra(OPEN_INBOX, item.lmsInbox)
            .putExtra(CONVERSATION_ID, item.lmsConversationId ?: 0L)
            .putExtra(SCHOOL_URL, item.lmsUrl)
        item.portalTarget?.let { intent.putExtra(PORTAL_TARGET, Json.encodeToString(it)) }
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_lms_notification)
            .setContentTitle(item.title).setContentText(item.subtitle).setWhen(item.receivedAt)
            .setContentIntent(pending).setAutoCancel(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE).build()
        try {
            manager.notify(notificationTagPrefix(id) + itemKey, NOTIFICATION_ID, notification)
            AndroidNotificationHistory(context).add("$server\n$student", item)
        }
        catch (_: SecurityException) { /* Permission changed while posting. */ }
    }

    fun openFromNotification(context: Context, intent: Intent, controller: AppController, openUrl: (String) -> Unit) {
        if (intent.action != OPEN_LMS_ITEM) {
            if (intent.getBooleanExtra(OPEN_LMS, false)) {
                intent.removeExtra(OPEN_LMS)
                controller.openLms()
            }
            return
        }
        val data = intent.data
        intent.action = null
        intent.data = null
        val student = controller.state.value.profile?.student_id ?: return
        val server = controller.serverUrl
        val id = owner(server, student)
        if (data?.authority != "lms" || data.pathSegments.firstOrNull() != id ||
            prefs(context).getString("owner", null) != id) return
        intent.getStringExtra(PORTAL_TARGET)?.let { payload ->
            val target = runCatching { Json.decodeFromString<PortalBoardTarget>(payload) }.getOrNull() ?: return
            data.pathSegments.getOrNull(1)?.let { key ->
                AndroidNotificationHistory(context).markRead("$server\n$student", "portal:$key")
            }
            controller.openPortalPost(target)
            return
        }
        val courseId = intent.getIntExtra(COURSE_ID, 0)
        val kindName = intent.getStringExtra(ITEM_KIND)
        val kind = LmsCourseItemKind.entries.firstOrNull { it.name == kindName }
        val itemId = intent.getLongExtra(ITEM_ID, 0L).takeIf { it > 0 }
        var target = if (kind != null && courseId > 0) LmsCourseItemTarget(courseId, kind, itemId) else null
        data.pathSegments.getOrNull(1)?.let { key ->
            val account = "$server\n$student"
            val notificationKey = "lms:$key"
            target = restoreLearningTarget(context, account, notificationKey, target)
            AndroidNotificationHistory(context).markRead(account, notificationKey)
        }
        val url = intent.getStringExtra(SCHOOL_URL)?.takeIf(schoolActivityUrl::matches)
        when {
            intent.getBooleanExtra(OPEN_INBOX, false) -> controller.openLmsInbox(intent.getLongExtra(CONVERSATION_ID, 0L))
            url != null -> openUrl(url)
            else -> controller.openLms(target)
        }
    }

    private suspend fun syncInboxAlerts(context: Context, id: String, snapshot: DevicePortalData, source: AndroidLmsReader) {
        val settings = prefs(context)
        val key = "$id.inbox.checkpoint"
        val enabled = activeAlertTypes(context, id).intersect(inboxTypes)
        val server = AndroidSessionStore(context).serverUrl
        val student = snapshot.student_id
        val inbox = AndroidLmsInboxStore(context, server, student)
        val since = synchronized(accountGuard) {
            if (settings.getString("owner", null) != id) return
            settings.getLong(key, 0).takeIf { it != 0L } ?: System.currentTimeMillis().also {
                settings.edit().putLong(key, it).apply()
            }
        }
        trackInboxRead(server, student) {
            val checkedAt = System.currentTimeMillis()
            val request = CourseListRequests.begin().copy(checkedAt = checkedAt)
            val readStates = inbox.readStates()
            val updates = try {
                source.inboxUpdates(since, snapshot.lms?.courses.orEmpty(), enabled, readStates)
            } catch (_: TimeoutCancellationException) { return@trackInboxRead }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsAlerts", "inbox_check_failed type=${e.javaClass.simpleName}")
                return@trackInboxRead
            }
            currentCoroutineContext().ensureActive()
            synchronized(accountGuard) {
                if (AndroidSessionStore(context).serverUrl != server || settings.getString("owner", null) != id ||
                    settings.getLong(key, 0) != since) return@trackInboxRead
                val badgesChanged = runCatching {
                    inbox.recordInboxReadStates(updates.activities, readStates, updates.details, request)
                }.getOrDefault(false)
                val coverageChanged = updates.unreadCoverage?.let { complete ->
                    runCatching { inbox.saveUnreadCoverage(complete, request) }.getOrDefault(false)
                } == true
                val entriesChanged = runCatching { inbox.mergeBackgroundEntries(updates.entries, request) }.getOrDefault(false)
                val heads = updates.activities.mapValues { (conversation, activity) ->
                    val listedAt = inboxInstant(activity.lastMessageAt)
                    val latest = updates.details[conversation]?.activity?.takeIf {
                        val detailAt = inboxInstant(it.lastMessageAt)
                        detailAt != null && (listedAt == null || detailAt >= listedAt)
                    } ?: activity
                    LmsInboxHead(latest.lastMessageAt, latest.messageCount)
                }
                val listChanged = badgesChanged || coverageChanged || entriesChanged
                if (listChanged || heads.isNotEmpty()) {
                    AndroidLmsInboxStore.backgroundChanges.tryEmit(
                        LmsInboxBackgroundChange(server, student, listChanged, heads),
                    )
                }

                if (enabled.isEmpty() || !updates.alertsComplete || !canSendAlerts(context, id)) return@trackInboxRead
                val seen = settings.getStringSet("$id.seen", emptySet()).orEmpty()
                val learning = updates.alerts.filter { it.type == LmsAlertType.LearningItem }
                val new = updates.alerts.filter { it.type != LmsAlertType.LearningItem || it.key !in seen }
                if (!settings.edit().putLong(key, checkedAt)
                        .putStringSet("$id.seen", seen + learning.map { it.key }).commit()) return@trackInboxRead
                for (conversation in new.mapNotNull { it.conversationId }.distinct()) {
                    runCatching { inbox.invalidate(AndroidLmsInboxStore.conversation(conversation)) }
                }
                postAlerts(context, snapshot, new.distinctBy { it.key })
            }
            if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsAlerts", "inbox_checked items=${updates.alerts.size}")
        }
    }

    internal suspend fun trackInboxRead(server: String, student: String, read: suspend () -> Unit) {
        val account = server to student
        activeInboxReads.update { reads -> reads + (account to (reads.getOrDefault(account, 0) + 1)) }
        try {
            read()
        } finally {
            activeInboxReads.update { reads ->
                val count = reads.getOrDefault(account, 0)
                if (count <= 1) reads - account else reads + (account to (count - 1))
            }
        }
    }

    private suspend fun <T> trackLmsReads(
        server: String, student: String, targets: Set<LmsRefreshTarget>, read: suspend () -> T,
    ): T {
        val account = server to student
        fun adjust(delta: Int) = activeLmsReads.update { reads ->
            val counts = reads[account].orEmpty().toMutableMap()
            targets.forEach { target ->
                val count = counts.getOrDefault(target, 0) + delta
                if (count == 0) counts.remove(target) else counts[target] = count
            }
            if (counts.isEmpty()) reads - account else reads + (account to counts)
        }
        adjust(1)
        try {
            return read()
        } finally {
            adjust(-1)
        }
    }

    private suspend fun syncCourseActivityAlerts(
        context: Context, id: String, snapshot: DevicePortalData, source: AndroidLmsReader,
        courseLists: AndroidCourseListStore? = null,
    ) {
        val settings = prefs(context)
        val enabled = activeAlertTypes(context, id).intersect(courseActivityTypes)
        if (enabled.isEmpty()) return
        val revisions = enabled.associateWith { settings.getLong("$id.alertRevision.${it.name}", 0) }
        val courses = snapshot.lms?.courses.orEmpty()
        val assignmentsCache = courseLists ?: AndroidCourseListStore(context, AndroidSessionStore(context).serverUrl, snapshot.student_id)
        suspend fun read(scope: String, types: Set<LmsAlertType>, fetch: suspend () -> List<CourseAlertEntry>) {
            if (types.isEmpty() || !canSendAlerts(context, id)) return
            val entries = try { fetch() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsAlerts", "activity_check_failed types=$types error=${e.javaClass.simpleName}")
                return
            }
            synchronized(accountGuard) {
                if (settings.getString("owner", null) != id) return
                val currentTypes = activeAlertTypes(context, id)
                for (type in types) {
                    if (type !in currentTypes || settings.getLong("$id.alertRevision.${type.name}", 0) != revisions[type]) continue
                    saveCourseAlertSnapshot(context, id, snapshot, scope, type, entries.filter { it.alert.type == type })
                }
            }
        }
        val feedback = enabled.intersect(setOf(LmsAlertType.Grade, LmsAlertType.SubmissionComment))
        withTimeoutOrNull(60_000) {
            read("all", enabled.intersect(setOf(LmsAlertType.Invitation))) { source.courseInvitations(courses) }
            for (course in courses) {
                val scope = course.course_id.toString()
                read(scope, enabled.intersect(setOf(LmsAlertType.DueDateChange))) {
                    val assignments = checkNotNull(assignmentsCache.read(course, AndroidCourseListStore.Assignments)
                        ?.takeIf { it.observation.isFresh(System.currentTimeMillis()) }?.value)
                    assignmentDeadlines(course, assignments)
                }
                read(scope, enabled.intersect(setOf(LmsAlertType.File))) {
                    if (courseLists == null) source.courseFiles(course)
                    else {
                        val content = courseLists.read(course, AndroidCourseListStore.Weekly)
                            ?.takeIf { it.observation.isFresh(System.currentTimeMillis()) }?.value
                            ?: throw IllegalStateException("주차별 학습 동기화가 완료되지 않았습니다.")
                        source.courseFiles(course, content)
                    }
                }
                read(scope, feedback) { source.courseFeedback(course, feedback) }
            }
        }
    }

    internal suspend fun syncLearningX(
        context: Context, server: String, id: String, snapshot: DevicePortalData, source: AndroidLmsReader,
        courseLists: AndroidCourseListStore? = null,
        reconnect: (suspend (LmsCourse) -> Boolean)? = null,
        current: () -> Boolean,
    ): Map<Int, List<LmsTask>> {
        val lms = snapshot.lms ?: return emptyMap()
        val favorites = lms.favoriteIds()
        val settings = prefs(context)
        val revision = settings.getLong("$id.learning.revision", 0)
        val notify = LmsAlertType.Assignment in activeAlertTypes(context, id)
        val courses = lms.courses.filter { courseLists != null || it.course_id in favorites || (notify && !it.term.isNullOrBlank()) }
            .sortedByDescending { it.course_id in favorites }
        val pending = ConcurrentHashMap<Int, List<LmsTask>>()
        val permits = Semaphore(3)
        coroutineScope {
            for (course in courses) launch {
                if (!current()) return@launch
                val favorite = course.course_id in favorites
                suspend fun read() = permits.withPermit {
                    trackLmsReads(server, snapshot.student_id, setOf(LmsRefreshTarget.Weekly(course.course_id))) {
                        withTimeout(25_000) {
                            try {
                                source.courseContent(course.course_id, requireLearningDetails = reconnect != null,
                                    includeVideoProgress = favorite)
                            } catch (e: LmsSessionExpired) {
                                if (reconnect?.invoke(course) != true) throw e
                                source.courseContent(course.course_id, includeVideoProgress = favorite)
                            }
                        }
                    }
                }
                val content = try {
                    if (courseLists == null) permits.withPermit {
                        withTimeout(25_000) {
                            source.courseContent(course.course_id, requireLearningDetails = true, includeVideoProgress = favorite)
                        }
                    } else courseLists.background(course, AndroidCourseListStore.Weekly, current, ::read)
                } catch (_: TimeoutCancellationException) { return@launch }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { return@launch }
                if (favorite && !content.fromCanvas) pending[course.course_id] = source.pendingLectures(course, content)
                if (notify && !content.fromCanvas && (favorite || !course.term.isNullOrBlank())) {
                    val alerts = source.learningItemAlerts(course, content)
                    synchronized(accountGuard) {
                        if (current() && settings.getLong("$id.learning.revision", 0) == revision &&
                            LmsAlertType.Assignment in activeAlertTypes(context, id)) {
                            postAlerts(context, snapshot, recordLearningItemSnapshot(settings, id, course.course_id, alerts))
                        }
                    }
                }
            }
        }
        return pending.toMap()
    }

    private suspend fun syncCourseLists(
        context: Context, server: String, id: String, snapshot: DevicePortalData, source: AndroidLmsReader,
        cache: AndroidCourseListStore, current: () -> Boolean,
    ) = coroutineScope {
        val student = snapshot.student_id
        val permits = Semaphore(3)
        suspend fun <T> sync(
            course: LmsCourse, kind: AndroidCourseListStore.Kind<T>, target: LmsRefreshTarget, load: suspend () -> T,
        ): T? = try {
            cache.background(course, kind, current) {
                permits.withPermit {
                    trackLmsReads(server, student, setOf(target)) { withTimeout(25_000) { load() } }
                }
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsRefresh", "background_list_failed kind=${kind.name} type=${e.javaClass.simpleName}")
            null
        }
        for (course in snapshot.lms?.courses.orEmpty()) {
            launch {
                val assignments = sync(course, AndroidCourseListStore.Assignments, LmsRefreshTarget.Assignments(course.course_id)) {
                    source.courseAssignments(course.course_id)
                }
                if (assignments != null) synchronized(accountGuard) {
                    if (!current()) return@synchronized
                    val latest = cache.read(course, AndroidCourseListStore.Assignments)?.value ?: return@synchronized
                    postAlerts(context, snapshot, recordAssignmentSnapshot(prefs(context), id, course, latest))
                }
            }
            launch {
                sync(course, AndroidCourseListStore.Announcements, LmsRefreshTarget.Announcements(course.course_id)) {
                    source.courseAnnouncements(course.course_id)
                }
            }
        }
    }

    private fun assignmentBaselineKey(id: String, course: LmsCourse) = "$id.assignments.${course.course_id}"

    internal fun recordAssignmentSnapshot(
        settings: SharedPreferences, id: String, course: LmsCourse, groups: List<LmsAssignmentGroup>,
    ): List<LmsAlert> {
        val key = assignmentBaselineKey(id, course)
        val seen = settings.getStringSet(key, null)
        val items = groups.flatMap { it.assignments }.distinctBy { it.id }
        val observed = seen.orEmpty() + items.map { it.id.toString() }
        if (seen != observed && !settings.edit().putStringSet(key, observed).commit()) return emptyList()
        if (seen == null) return emptyList()
        return items.filter { it.id.toString() !in seen && it.submissionStatus !in
            setOf(LmsSubmissionStatus.Submitted, LmsSubmissionStatus.Graded, LmsSubmissionStatus.Excused) }
            .map { item -> LmsAlert("assignment:${item.id}", item.title, LmsAlertType.Assignment, course.course_name,
                LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, item.id)) }
    }

    internal fun recordLearningItemSnapshot(
        settings: SharedPreferences, id: String, courseId: Int, alerts: List<LmsAlert>,
    ): List<LmsAlert> {
        val seenKey = "$id.seen"
        val initializedKey = "$id.learning.initialized.$courseId"
        val seen = settings.getStringSet(seenKey, emptySet()).orEmpty()
        val fresh = if (settings.getBoolean(initializedKey, false)) alerts.filter { it.key !in seen } else emptyList()
        if (!settings.edit().putBoolean(initializedKey, true).putStringSet(seenKey, seen + alerts.map { it.key }).commit()) {
            return emptyList()
        }
        return fresh
    }

    internal fun saveCourseAlertSnapshot(
        context: Context, id: String, snapshot: DevicePortalData, scope: String,
        type: LmsAlertType, entries: List<CourseAlertEntry>,
    ) {
        val settings = prefs(context)
        val key = "$id.courseAlert.${type.name}.$scope"
        val previous = settings.getStringSet(key, null)
            ?.associate { it.substringBefore('|') to it.substringAfter('|') }
        val revisions = entries.associate { it.alert.key to digest(it.revision) }
        val encoded = revisions.mapTo(mutableSetOf()) { (item, revision) -> "$item|$revision" }
        if (!settings.edit().putStringSet(key, encoded).commit() || previous == null) return
        val changes = entries.distinctBy { it.alert.key }.filter { entry ->
            val before = previous[entry.alert.key]
            (type != LmsAlertType.DueDateChange || before != null) && before != revisions[entry.alert.key]
        }
        val observedAt = System.currentTimeMillis()
        postAlerts(context, snapshot, changes.map { it.alert.copy(key = "${type.name}:${it.alert.key}:$observedAt") })
    }

    suspend fun run(context: Context, expectedOwner: String): ListenableWorker.Result {
        if (!scheduledSync.tryLock()) return ListenableWorker.Result.success()
        return try { sync(context, expectedOwner) } finally { scheduledSync.unlock() }
    }

    private suspend fun sync(context: Context, expectedOwner: String): ListenableWorker.Result {
        val session = AndroidSessionStore(context)
        val server = session.serverUrl
        val store = AndroidAcademicStore(context)
        val previous = store.read(server) ?: return ListenableWorker.Result.success()
        val id = owner(server, previous.student_id)
        fun current() = expectedOwner == id && session.serverUrl == server &&
            prefs(context).getString("owner", null) == id
        if (!current()) return ListenableWorker.Result.success()
        val credentials = AndroidSchoolCredentials(context)
        val hasCanvasToken = AndroidCanvasTokens(context).read(previous.student_id) != null
        if (prefs(context).getBoolean("$id.expired", false) && credentials.read(server, previous.student_id) == null &&
            !hasCanvasToken) {
            return ListenableWorker.Result.success()
        }
        var lmsSaved = false

        suspend fun withPortalSession(work: suspend () -> ListenableWorker.Result): ListenableWorker.Result =
            SchoolSyncCoordinator.withBackgroundLms(
                busy = ListenableWorker.Result.retry(), deferred = ListenableWorker.Result.retry(), sync = work,
            )

        suspend fun syncPortalBoards(courses: List<LmsCourse>): ListenableWorker.Result {
            val eligible = courses.filter { !it.term.isNullOrBlank() }
            val attempted = mutableSetOf<Pair<Int, PortalBoardCategory>>()
            suspend fun save(boards: PortalBoardsSnapshot): Unit = withContext(Dispatchers.IO) {
                synchronized(accountGuard) {
                    if (current()) store.update(server, previous.student_id) { latest ->
                        val merged = boards.copy(incomplete = true).retaining(latest.portal_boards)
                        if (merged == latest.portal_boards) null
                        else latest.copy(portal_boards = merged, synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
                    }?.let { updated ->
                        val accepted = boards.courses.mapValues { (course, categories) ->
                            categories.filterKeys { category ->
                                updated.portal_boards?.checked?.get(course)?.get(category) == boards.checked[course]?.get(category)
                            }
                        }.filterValues { it.isNotEmpty() }
                        if (accepted.isNotEmpty()) notifyPortalChanges(context, server, updated, id, boards.copy(courses = accepted))
                    }
                    Unit
                }
            }
            while (current()) {
                val saved = store.read(server, previous.student_id)?.portal_boards
                val now = System.currentTimeMillis()
                val due = eligible.associateWith { course ->
                    PortalBoardCategory.entries.filter { category ->
                        (course.course_id to category) !in attempted && saved?.isFresh(course.course_id, category, now) != true
                    }
                }.filterValues { it.isNotEmpty() }
                val first = due.values.firstOrNull() ?: break
                val category = if (first.size == PortalBoardCategory.entries.size) null else first.first()
                val batch = due.filterValues {
                    if (category == null) it.size == PortalBoardCategory.entries.size else category in it
                }.keys.toList()
                val checked = category?.let(::listOf) ?: PortalBoardCategory.entries
                try {
                    if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "background_boards_start courses=${batch.size}")
                    val targets = batch.flatMap { course ->
                        checked.map { LmsRefreshTarget.Board(course.course_id, it) }
                    }.toSet()
                    trackLmsReads(server, previous.student_id, targets) {
                        readPortalBoards(context, server, previous.student_id, batch, category = category,
                            backgroundRead = true, onSnapshot = ::save)?.let { save(it) }
                    }
                } catch (_: BackgroundPortalBoardReadDeferred) {
                    if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "background_boards_deferred")
                    SchoolPortalSessions.awaitForegroundEclass(server, previous.student_id)
                    continue
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "background_boards_failed type=${e.javaClass.simpleName}")
                }
                batch.forEach { course -> checked.forEach { attempted += course.course_id to it } }
            }
            return ListenableWorker.Result.success()
        }

        suspend fun syncLms(
            allowWebViewSession: Boolean, onCourses: (List<LmsCourse>) -> Unit,
        ): ListenableWorker.Result {
            if (!current()) return ListenableWorker.Result.success()
            val source = schoolCanvasReader(context, previous.student_id,
                AndroidCanvasReadCache(context, server, previous.student_id, ::current),
                allowWebViewSession = allowWebViewSession)
            return try {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                    "background_lms_start auth=${if (source.hasCanvasToken) "token" else "webview"}")
                suspend fun readRoster() = trackLmsReads(server, previous.student_id, setOf(LmsRefreshTarget.Courses, LmsRefreshTarget.Todo)) {
                    withTimeout(240000) {
                        try { source.read(previous.student_id, previous.lms) }
                        catch (e: LmsSessionExpired) {
                            if (!allowWebViewSession) throw e
                            val password = credentials.read(server, previous.student_id) ?: throw e
                            if (!current() || !reconnectSchoolLms(context, server, previous.student_id, password)) throw e
                            source.read(previous.student_id, previous.lms)
                        }
                    }
                }
                var roster: DeviceLmsData? = null
                if (allowWebViewSession) {
                    while (current() && roster == null) {
                        withPortalSession {
                            roster = readRoster()
                            ListenableWorker.Result.success()
                        }
                        if (roster == null) SchoolSyncCoordinator.awaitForeground()
                    }
                } else roster = readRoster()
                val lms = roster ?: return ListenableWorker.Result.success()
                val saved = synchronized(accountGuard) {
                    if (!current()) return ListenableWorker.Result.success()
                    val value = store.update(server, previous.student_id) { latest ->
                        val ids = lms.courses.map { it.course_id }.toSet()
                        val lectures = latest.lms?.tasks.orEmpty().filter { it.task_type == "lecture" && it.lectureCourseId() in ids }
                        val lists = AndroidCourseListStore(context, server, previous.student_id)
                        val currentAssignments = latest.lms?.withRefreshedCourses(lms)?.tasks.orEmpty()
                            .filter { it.task_type == "assignment" || it.task_type == "quiz" }
                        val tasks = (currentAssignments + lms.tasks + lectures).distinctBy { it.external_id }.withLocalTaskIds()
                        latest.copy(lms = lists.withCachedAssignmentTasks(lms.copy(tasks = tasks)).retaining(latest.lms),
                            synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
                    } ?: return ListenableWorker.Result.success()
                    notifyNewItems(context, id, value)
                    issue(context, id, null)
                    value
                }
                lmsSaved = true
                onCourses(lms.courses)
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                    "background_lms_details_start auth=${if (source.hasCanvasToken) "token" else "webview"}")
                val cache = AndroidCourseListStore(context, server, previous.student_id)
                if (current()) {
                    val previousWeeklyReads = SchoolSyncCoordinator.weeklyReadVersions()
                    val reconnect: (suspend (LmsCourse) -> Boolean)? = if (allowWebViewSession) { course ->
                        SchoolSyncCoordinator.mutex.withLock {
                            current() && reconnectSchoolLms(context, server, previous.student_id,
                                credentials.read(server, previous.student_id), learningxCourseId = course.course_id)
                        }
                    } else null
                    val refreshed = syncLearningX(context, server, id, saved, source, cache, reconnect, ::current)
                    if (refreshed.isNotEmpty()) synchronized(accountGuard) {
                        if (current()) store.update(server, previous.student_id) { latest ->
                            val archived = latest.lms ?: return@update null
                            val latestWeeklyReads = SchoolSyncCoordinator.weeklyReadVersions()
                            // Keep the selected course's newer completion state when its foreground read overlapped this scan.
                            val currentRefresh = refreshed.filterKeys { previousWeeklyReads[it] == latestWeeklyReads[it] }
                            if (currentRefresh.isEmpty()) return@update null
                            val retained = archived.tasks.filterNot { it.task_type == "lecture" && it.lectureCourseId() in currentRefresh }
                            val updated = archived.copy(tasks = (retained + currentRefresh.values.flatten()).withLocalTaskIds(),
                                lecture_detail_course_ids = currentRefresh.keys.toList()).retaining(archived)
                            if (updated.tasks == archived.tasks) null else latest.copy(lms = updated,
                                synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
                        }
                    }
                }
                if (current()) syncCourseLists(context, server, id, saved, source, cache, ::current)
                if (current()) syncInboxAlerts(context, id, saved, source)
                if (current()) syncCourseActivityAlerts(context, id, saved, source, cache)
                ListenableWorker.Result.success()
            } finally { source.close() }
        }

        suspend fun syncWithWebViewLms(): ListenableWorker.Result {
            val (lms, portal) = syncWithPreparedPortal(
                readLms = { onCourses -> syncLms(allowWebViewSession = true, onCourses = onCourses) },
                preparePortal = {},
                readBoards = ::syncPortalBoards,
            )
            return portal ?: lms
        }

        try {
            val result = if (hasCanvasToken) {
                try {
                    val (lms, portal) = syncWithPreparedPortal(
                        readLms = { onCourses -> syncLms(allowWebViewSession = false, onCourses = onCourses) },
                        preparePortal = {
                            val now = System.currentTimeMillis()
                            if (current() && previous.lms?.courses?.any { course ->
                                    !course.term.isNullOrBlank() && PortalBoardCategory.entries.any {
                                        previous.portal_boards?.isFresh(course.course_id, it, now) != true
                                    }
                                } != false) {
                                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "background_portal_prepare_start")
                                SchoolPortalSessions.warmUpSaved(context, server, previous.student_id)
                            }
                        },
                        readBoards = ::syncPortalBoards,
                    )
                    portal ?: lms
                } catch (_: LmsSessionExpired) {
                    // The token reader has stopped before recovering or using shared WebView cookies.
                    syncWithWebViewLms()
                }
            } else syncWithWebViewLms()
            if (lmsSaved && current()) session.token?.let { token ->
                store.read(server, previous.student_id)?.let { upload(context, server, token, it) }
            }
            return result
        } catch (e: LmsSessionExpired) {
            if (current()) issue(context, id, e.message, expired = true)
            return ListenableWorker.Result.success()
        } catch (_: TimeoutCancellationException) {
            if (current()) issue(context, id, "LMS 자동 동기화 연결이 지연되고 있습니다. 다음에 다시 시도합니다.")
            return ListenableWorker.Result.retry()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (current()) issue(context, id, "LMS 자동 동기화를 완료하지 못했습니다. 저장된 자료를 유지하며 다음에 다시 시도합니다.")
            return ListenableWorker.Result.retry()
        }
    }
    internal suspend fun upload(
        context: Context, server: String, token: String, data: DevicePortalData,
        client: HttpClient = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 10000; connectTimeoutMillis = 5000; socketTimeoutMillis = 10000 }
        },
    ) {
        val capturedSession = MemorySessionStore(server).apply { this.token = token }
        try {
            KnuApi(client, capturedSession, portalUploads = AndroidSessionStore(context)).saveDevicePortal(data)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Retried by the next sync or foreground upload. */ }
        finally { client.close() }
    }
}

class LmsSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        AndroidLmsBackground.run(applicationContext, inputData.getString("owner") ?: return@withContext Result.success())
    }
}

class KnuApplication : Application() {
    override fun onCreate() { super.onCreate(); AndroidLmsBackground.restore(this) }
}
class LmsPackageUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) AndroidLmsBackground.restore(context)
    }
}
