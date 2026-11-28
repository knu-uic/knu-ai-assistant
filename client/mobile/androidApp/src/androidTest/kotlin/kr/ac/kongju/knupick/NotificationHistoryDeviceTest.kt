package kr.ac.kongju.knupick

import android.content.ContextWrapper
import android.content.Context.MODE_PRIVATE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import java.util.UUID
import kr.ac.kongju.knupick.data.LmsCourseItemKind
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.RecentNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationHistoryDeviceTest {
    @Test fun resolvesAnExistingLearningNotificationFromItsSavedItemKey() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String?, mode: Int) =
                super.getSharedPreferences("$name-$suffix", mode)
        }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
        val account = "https://knu.example\nstudent"
        val itemKey = "learning:5:42"
        val target = LmsCourseItemTarget(5, LmsCourseItemKind.Learning, null)
        try {
            val preferences = context.getSharedPreferences("knu_lms_background", MODE_PRIVATE)
            assertTrue(preferences.edit().putStringSet("${digest(account)}.seen", setOf(itemKey, "learning:5:43")).commit())
            val history = AndroidNotificationHistory(context)
            val notification = RecentNotification("lms:${digest(itemKey)}", "수업 자료", "새 학습요소", 1, lmsTarget = target)
            history.add(account, notification)
            history.add("other", notification)
            assertEquals(target.copy(itemId = 42), history.read(account).single().lmsTarget)
            assertEquals(target, history.read("other").single().lmsTarget)
        } finally {
            base.deleteSharedPreferences("knu_lms_background-$suffix")
            base.deleteSharedPreferences("${AndroidNotificationHistory.PREFERENCES}-$suffix")
        }
    }

    @Test fun retainsNewestUniqueNotificationsForTheCurrentAccount() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "recent_notifications_test_${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(nameToRead: String?, mode: Int) =
                super.getSharedPreferences(if (nameToRead == AndroidNotificationHistory.PREFERENCES) name else nameToRead, mode)
        }
        val owner = "https://knu.example\nstudent"
        val otherOwner = "https://knu.example\nother"
        try {
            val history = AndroidNotificationHistory(context)
            for (id in 1L..51L) {
                history.add(owner, RecentNotification("notice:$id", "학교 공지", "관심 공지", id, noticeId = id))
            }
            val target = LmsCourseItemTarget(5, LmsCourseItemKind.Assignment, 3)
            val lms = RecentNotification("lms:3", "과제", "새 과제", 52, lmsTarget = target)
            history.add(owner, lms)
            history.add(owner, lms.copy(receivedAt = 53))
            val fresh = AndroidNotificationHistory(context)
            assertEquals(lms, fresh.read(owner).first())
            assertEquals((51L downTo 3L).toList(), fresh.read(owner).drop(1).map { it.noticeId })
            assertTrue(fresh.read(owner).none { it.isRead })
            assertTrue(fresh.read(otherOwner).isEmpty())
            fresh.add(otherOwner, lms)

            fresh.markRead(owner, lms.key)
            fresh.add(owner, lms.copy(receivedAt = 53))
            val reopened = AndroidNotificationHistory(context)
            assertEquals(listOf(lms.copy(isRead = true)), reopened.read(owner).filter { it.isRead })
            assertEquals(lms, reopened.read(otherOwner).single())

            reopened.dismiss(owner, "notice:51")
            reopened.dismiss(owner, "notice:51")
            assertEquals((50L downTo 3L).toList(), fresh.read(owner).drop(1).map { it.noticeId })
            fresh.clear(owner)
            assertTrue(fresh.read(owner).isEmpty())
            assertEquals(listOf(lms), fresh.read(otherOwner))
        } finally {
            base.deleteSharedPreferences(name)
        }
    }
}
