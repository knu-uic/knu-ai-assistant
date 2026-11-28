package kr.ac.kongju.knupick

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.MemorySessionStore
import kr.ac.kongju.knupick.data.NoticeAlertSettings
import kr.ac.kongju.knupick.data.NoticeAlertStore
import kr.ac.kongju.knupick.data.RecentNotification
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AndroidNoticeAlerts(private val context: Context) : NoticeAlertStore {
    companion object {
        private const val WORK = "knu-notice-push-registration"
        internal const val CHANNEL = "interest_notice_updates"
        private const val ACTION = "kr.ac.kongju.knupick.OPEN_MATCHED_NOTICE"
    }

    private val prefs = context.getSharedPreferences("notice_alerts", Context.MODE_PRIVATE)
    override val available get() = FirebaseApp.getApps(context).isNotEmpty()
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()
    private fun slot(owner: String) = digest(owner)

    override fun read(owner: String): NoticeAlertSettings = runCatching {
        prefs.getString("${slot(owner)}.settings", null)?.let { Json.decodeFromString<NoticeAlertSettings>(it) }
    }.getOrNull() ?: NoticeAlertSettings()

    override fun subscriptionId(owner: String): String? = prefs.getString("${slot(owner)}.id", null)

    override fun sessionEnded() {
        if (available) FirebaseMessaging.getInstance().isAutoInitEnabled = false
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.notification.channelId == CHANNEL }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    override fun write(owner: String, settings: NoticeAlertSettings) {
        val old = read(owner)
        if (old == settings) return
        val slot = slot(owner)
        prefs.edit().apply {
            putString("$slot.settings", Json.encodeToString(settings))
            if (settings.enabled && !old.enabled) {
                putString("$slot.id", UUID.randomUUID().toString())
            }
        }.apply()
        if (settings.enabled != old.enabled) schedule()
    }

    fun schedule() {
        if (!available) return
        val owner = currentOwner() ?: return
        if (!read(owner).enabled && prefs.getString("${slot(owner)}.uploaded", null) == null) return
        val work = OneTimeWorkRequestBuilder<NoticeRegistrationWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, work)
    }

    private fun currentOwner(server: String = AndroidSessionStore(context).serverUrl): String? =
        AndroidAcademicStore(context).read(server)?.student_id?.let { "$server\n$it" }

    private fun permitted(): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private suspend fun token(): String = suspendCancellableCoroutine { continuation ->
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("FCM 등록 토큰을 받지 못했습니다."))
        }
    }

    suspend fun reconcile() {
        if (!available) return
        val session = AndroidSessionStore(context)
        val server = session.serverUrl
        val bearer = session.token ?: return // The next successful KNU connection schedules it again.
        val owner = currentOwner(server) ?: return
        val slot = slot(owner)
        val id = subscriptionId(owner) ?: return
        val settings = read(owner)
        val uploaded = prefs.getString("$slot.uploaded", null)
        val enabled = settings.enabled && permitted()
        val messaging = FirebaseMessaging.getInstance()
        if (messaging.isAutoInitEnabled != enabled) messaging.isAutoInitEnabled = enabled
        val registrationToken = if (enabled) token() else null
        val fingerprint = registrationToken?.let { "$id:v2:${digest(it)}" }
        if (uploaded == fingerprint || currentOwner() != owner || read(owner).enabled != settings.enabled) return

        HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { connectTimeoutMillis = 8000 }
        }.use { client ->
            val api = KnuApi(client, MemorySessionStore(server).apply { token = bearer })
            if (registrationToken != null) api.registerNoticePush(id, registrationToken)
            else if (uploaded != null) api.unregisterNoticePush(uploaded.substringBefore(':'))
        }
        // If permissions or account changed during upload, receipt is still gated by the current settings.
        prefs.edit().putString("$slot.uploaded", fingerprint).apply()
    }

    fun post(data: Map<String, String>) {
        if (data["type"] != "knu_notice" || !permitted()) return
        val id = data["notice_id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return
        val title = data["title"]?.trim()?.take(140)?.takeIf(String::isNotBlank) ?: return
        synchronized(AndroidLmsBackground.accountGuard) {
            val owner = currentOwner() ?: return
            val binding = subscriptionId(owner)?.takeIf { it == data["subscription_id"] } ?: return
            if (!read(owner).enabled) return
            val seenKey = "${slot(owner)}.seen"
            val seen = prefs.getString(seenKey, "").orEmpty().split(',').filter(String::isNotEmpty)
            if (id.toString() in seen) return
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "관심 공지", NotificationManager.IMPORTANCE_DEFAULT))
            val uri = Uri.Builder().scheme("knupick").authority("notice").appendPath(binding).appendPath(id.toString()).build()
            val intent = Intent(context, MainActivity::class.java).setAction(ACTION).setData(uri)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val click = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val subtitle = "관심 공지"
            val notification = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_lms_notification)
                .setContentTitle(title).setContentText("알림 설정에 맞는 새 공지")
                .setContentIntent(click).setAutoCancel(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            try {
                manager.notify("notice:$id", 0, notification)
                AndroidNotificationHistory(context).add(owner, RecentNotification(
                    "notice:$id", title, subtitle, notification.`when`, noticeId = id,
                ))
                prefs.edit().putString(seenKey, (seen + id.toString()).takeLast(2048).joinToString(",")).commit()
            } catch (_: SecurityException) { /* Permission changed while the message arrived. */ }
        }
    }

    fun open(intent: Intent): Long? {
        if (intent.action != ACTION) return null
        val uri = intent.data
        intent.action = null
        intent.data = null
        val owner = currentOwner() ?: return null
        val binding = subscriptionId(owner) ?: return null
        if (uri?.scheme != "knupick" || uri.authority != "notice" || uri.pathSegments.size != 2 ||
            uri.pathSegments.first() != binding || !read(owner).enabled) return null
        val id = uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        AndroidNotificationHistory(context).markRead(owner, "notice:$id")
        return id
    }
}

class NoticeMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { AndroidNoticeAlerts(applicationContext).schedule() }
    override fun onMessageReceived(message: RemoteMessage) { AndroidNoticeAlerts(applicationContext).post(message.data) }
}

class NoticeRegistrationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        AndroidNoticeAlerts(applicationContext).reconcile()
        Result.success()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { if (runAttemptCount < 5) Result.retry() else Result.failure() }
}
