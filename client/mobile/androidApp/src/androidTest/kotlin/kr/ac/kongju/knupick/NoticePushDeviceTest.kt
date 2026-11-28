package kr.ac.kongju.knupick

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.ac.kongju.knupick.data.NoticeAlertSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NoticePushDeviceTest {
    @Test fun lockedDevicePostsOneNoticeAndKeepsItsOpenAction() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("inspect_notice_lock_screen") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        assertTrue("Lock the phone before the test.", keyguard.isDeviceLocked && !power.isInteractive)
        val server = AndroidSessionStore(context).serverUrl
        val snapshot = requireNotNull(AndroidAcademicStore(context).read(server)) { "A signed-in account is required." }
        val isolatedName = "notice_alerts_device_test_" + UUID.randomUUID()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) =
                super.getSharedPreferences(if (name == "notice_alerts") isolatedName else name, mode)
        }
        val owner = "$server\n${snapshot.student_id}"
        val alerts = AndroidNoticeAlerts(isolated)
        alerts.write(owner, NoticeAlertSettings(enabled = true))
        val id = System.currentTimeMillis()
        val tag = "notice:$id"
        val data = mapOf("type" to "knu_notice", "notice_id" to "$id",
            "title" to "관심 공지 알림 시험", "subscription_id" to requireNotNull(alerts.subscriptionId(owner)))
        val manager = context.getSystemService(NotificationManager::class.java)
        fun posted() = manager.activeNotifications.filter { it.tag == tag }
        try {
            alerts.post(data + ("subscription_id" to UUID.randomUUID().toString()))
            assertTrue(posted().isEmpty())
            alerts.post(data)
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (posted().isEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            val record = posted().single().notification
            assertEquals(data["title"], record.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertNotNull(record.contentIntent)
            assertTrue("Device remains locked while Android posts the notification.", keyguard.isDeviceLocked && !power.isInteractive)
            manager.cancel(tag, 0)
            AndroidNoticeAlerts(isolated).post(data)
            SystemClock.sleep(300)
            assertTrue("Repeated delivery must stay dismissed.", posted().isEmpty())
        } finally {
            manager.cancel(tag, 0)
            context.deleteSharedPreferences(isolatedName)
        }
    }
}
