package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CourseListObservation
import kr.ac.kongju.knupick.data.CourseListSnapshot
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsCourseAnnouncement
import kr.ac.kongju.knupick.data.LmsCourseContent
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal object CourseListRequests {
    private val run = UUID.randomUUID().toString()
    private val next = AtomicLong()
    fun begin() = CourseListObservation(0, run, next.incrementAndGet())
}

internal class AndroidCourseListStore(private val context: Context, private val server: String, private val student: String) {
    internal class Kind<T>(val name: String, val serializer: KSerializer<T>)

    private val scope = "$server\n$student"
    private val directory = File(context.noBackupFilesDir, "course-lists/${digest(scope)}")
    private fun key(course: LmsCourse, kind: Kind<*>): String = "${course.course_id}\n${course.term.orEmpty()}\n${kind.name}"
    private fun file(key: String) = AndroidSecretFile(File(directory, "${digest(key)}.enc"), "knu_pick_course_lists_v1")

    fun <T> read(course: LmsCourse, kind: Kind<T>): CourseListSnapshot<T>? = synchronized(guard) {
        val key = key(course, kind)
        runCatching {
            Json.decodeFromString(CourseListSnapshot.serializer(kind.serializer),
                file(key).read("$scope\n$key", MAX_BYTES + 29).decodeToString())
        }.getOrNull()
    }

    fun <T> save(
        course: LmsCourse, kind: Kind<T>, value: T, started: CourseListObservation,
    ): CourseListSnapshot<T> = synchronized(guard) {
        val previous = read(course, kind)
        if (previous != null && !previous.observation.accepts(started)) return@synchronized previous
        val snapshot = CourseListSnapshot(value, started.copy(checkedAt = System.currentTimeMillis()))
        write(course, kind, snapshot)
        snapshot
    }

    private fun <T> write(course: LmsCourse, kind: Kind<T>, snapshot: CourseListSnapshot<T>) {
        val key = key(course, kind)
        val bytes = Json.encodeToString(CourseListSnapshot.serializer(kind.serializer), snapshot).encodeToByteArray()
        require(bytes.size <= MAX_BYTES) { "강의 목록이 저장 한도를 초과했습니다." }
        directory.mkdirs()
        file(key).write("$scope\n$key", bytes)
    }

    private suspend fun <T> fetch(
        course: LmsCourse, kind: Kind<T>, active: () -> Boolean, load: suspend () -> T,
    ): T {
        if (!active()) throw CancellationException()
        val request = CourseListRequests.begin()
        val item = load()
        currentCoroutineContext().ensureActive()
        return synchronized(AndroidLmsBackground.accountGuard) {
            if (!active()) throw CancellationException()
            val existing = read(course, kind)
            if (item is LmsCourseContent && item.fromCanvas &&
                existing != null && (existing.value as? LmsCourseContent)?.fromCanvas == false) {
                existing.value
            } else {
                val saved = save(course, kind, item, request).value
                if (kind == Assignments) publishAssignmentTasks(course)
                saved
            }
        }
    }

    suspend fun <T> foreground(
        course: LmsCourse, kind: Kind<T>, active: () -> Boolean, load: suspend () -> T,
    ): T = access(course, kind).foreground { fetch(course, kind, active, load) }

    suspend fun <T, R : Any> foregroundItem(
        course: LmsCourse, kind: Kind<T>, active: () -> Boolean, load: suspend (T?) -> R?, merge: (T, R) -> T,
        allowMissingSnapshot: Boolean = false,
    ): R? = access(course, kind).foreground {
        if (!active()) throw CancellationException()
        val snapshot = read(course, kind)
        if (snapshot == null && !allowMissingSnapshot) return@foreground null
        val result = load(snapshot?.value) ?: return@foreground null
        currentCoroutineContext().ensureActive()
        synchronized(AndroidLmsBackground.accountGuard) {
            if (!active()) throw CancellationException()
            synchronized(guard) update@ {
                val latest = read(course, kind) ?: return@update result.takeIf { allowMissingSnapshot }
                val value = merge(latest.value, result)
                if (value != latest.value) write(course, kind, latest.copy(value = value))
                result
            }.also { if (it != null && kind == Assignments) publishAssignmentTasks(course) }
        }
    }

    suspend fun <T> background(
        course: LmsCourse, kind: Kind<T>, active: () -> Boolean, load: suspend () -> T,
    ): T {
        val cached = read(course, kind)
        if (cached?.observation?.isFresh(System.currentTimeMillis()) == true) return cached.value
        return access(course, kind).background {
            val latest = read(course, kind)
            if (latest?.observation?.isFresh(System.currentTimeMillis()) == true) latest.value
            else fetch(course, kind, active, load)
        }
    }

    suspend fun refreshAssignmentLists(
        courses: List<LmsCourse>, active: () -> Boolean, force: Boolean = false,
        load: suspend (LmsCourse) -> List<LmsAssignmentGroup>,
    ): List<Exception> = coroutineScope {
        val permits = Semaphore(3)
        courses.map { course ->
            async {
                try {
                    val fetch = suspend { permits.withPermit { withTimeout(25_000) { load(course) } } }
                    if (force) foreground(course, Assignments, active, fetch)
                    else background(course, Assignments, active, fetch)
                    null
                } catch (e: TimeoutCancellationException) { e }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { e }
            }
        }.awaitAll().filterNotNull()
    }

    fun withCachedAssignmentTasks(lms: DeviceLmsData): DeviceLmsData = lms.withAssignmentLists(
        lms.courses.mapNotNull { course -> read(course, Assignments)?.let { course.course_id to it.value } }.toMap(),
    )

    // Called with the account lock after saving the shared list or updating a submission.
    private fun publishAssignmentTasks(course: LmsCourse) {
        val groups = read(course, Assignments)?.value ?: return
        AndroidAcademicStore(context).update(server, student) { latest ->
            val lms = latest.lms ?: return@update null
            if (lms.courses.none { it.course_id == course.course_id && it.term == course.term }) return@update null
            val updated = lms.withAssignmentLists(mapOf(course.course_id to groups))
            if (updated == lms) null else latest.copy(lms = updated,
                synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
        }
    }

    private fun access(course: LmsCourse, kind: Kind<*>): CourseListAccess =
        accesses.computeIfAbsent(digest("$scope\n${key(course, kind)}")) { CourseListAccess() }

    fun pendingAssignmentFiles(course: LmsCourse, assignmentId: Long): List<Long> =
        read(course, pendingAssignmentKind(assignmentId))?.value.orEmpty()

    fun recordPendingAssignmentFiles(course: LmsCourse, assignmentId: Long, ids: List<Long>) {
        val kind = pendingAssignmentKind(assignmentId)
        if (ids.isEmpty()) synchronized(guard) { file(key(course, kind)).delete() }
        else save(course, kind, ids, CourseListRequests.begin())
    }

    private fun pendingAssignmentKind(assignmentId: Long) =
        Kind("assignment-submission-$assignmentId", ListSerializer(Long.serializer()))

    fun clear() = synchronized(guard) { directory.deleteRecursively() }

    companion object {
        val Weekly = Kind("weekly", LmsCourseContent.serializer())
        val Assignments = Kind("assignments", ListSerializer(LmsAssignmentGroup.serializer()))
        val Announcements = Kind("announcements", ListSerializer(LmsCourseAnnouncement.serializer()))
        private val guard = Any()
        private val accesses = ConcurrentHashMap<String, CourseListAccess>()
        private const val MAX_BYTES = 2_000_000
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()
    }
}

private class CourseListAccess {
    private val mutex = Mutex()
    private val guard = Any()
    private var readers = 0
    private var automatic: Job? = null
    private var idle = CompletableDeferred(Unit)
    private class YieldToForeground : CancellationException()

    suspend fun <T> foreground(work: suspend () -> T): T {
        val waiting = synchronized(guard) {
            if (readers++ == 0) idle = CompletableDeferred()
            automatic
        }
        try {
            waiting?.cancel(YieldToForeground())
            return mutex.withLock { work() }
        } finally {
            synchronized(guard) { if (--readers == 0) idle.complete(Unit) }
        }
    }

    suspend fun <T> background(work: suspend () -> T): T {
        while (true) {
            try {
                return coroutineScope {
                    val attempt = coroutineContext.job
                    mutex.withLock {
                        synchronized(guard) {
                            if (readers > 0) throw YieldToForeground()
                            automatic = attempt
                        }
                        try { work() } finally { synchronized(guard) { automatic = null } }
                    }
                }
            } catch (_: YieldToForeground) {
                currentCoroutineContext().ensureActive()
                synchronized(guard) { idle }.await()
            }
        }
    }
}
