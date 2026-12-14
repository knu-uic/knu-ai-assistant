package kr.ac.kongju.knupick

import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.RecentNotification
import kr.ac.kongju.knupick.data.hasUnseenNotifications
import kr.ac.kongju.knupick.data.showsNewDot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecentNotificationTest {
    @Test
    fun bellBadgeClearsOnOpenWhileRowDotPersistsOnlyForFirstVisit() {
        val first = RecentNotification("notice:1", "장학 공지", "새 공지", 1L, noticeId = 1L)
        val second = RecentNotification("notice:2", "수강 공지", "새 공지", 2L, noticeId = 2L)

        // Fresh arrivals light up both the bell badge and each row's new dot.
        val beforeOpen = listOf(second, first)
        assertTrue(beforeOpen.hasUnseenNotifications())
        val firstVisitKeys = beforeOpen.filter { !it.isRead && !it.isSeen }.map { it.key }.toSet()

        // Opening the dialog marks items seen, clearing the bell badge while keeping row dots for this visit.
        val afterMarkSeen = beforeOpen.map { it.copy(isSeen = true) }
        assertFalse(afterMarkSeen.hasUnseenNotifications())
        assertTrue(afterMarkSeen.all { it.showsNewDot(firstVisitKeys) })
        assertTrue(afterMarkSeen.none { it.isRead })

        // Reopening later has an empty session key set, so row dots are gone while unread items remain highlighted.
        assertTrue(afterMarkSeen.none { it.showsNewDot(emptySet()) })
        assertTrue(afterMarkSeen.none { it.isRead })

        // A later incoming notification turns the bell badge back on and only that item shows a row dot.
        val third = RecentNotification("notice:3", "취업 공지", "새 공지", 3L, noticeId = 3L)
        val afterThird = listOf(third) + afterMarkSeen
        assertTrue(afterThird.hasUnseenNotifications())
        val secondVisitKeys = afterThird.filter { !it.isRead && !it.isSeen }.map { it.key }.toSet()
        assertEquals(setOf("notice:3"), secondVisitKeys)

        val afterSecondSeen = afterThird.map { it.copy(isSeen = true) }
        assertFalse(afterSecondSeen.hasUnseenNotifications())
        assertTrue(afterSecondSeen[0].showsNewDot(secondVisitKeys))
        assertFalse(afterSecondSeen[1].showsNewDot(secondVisitKeys))
        assertFalse(afterSecondSeen[2].showsNewDot(secondVisitKeys))

        // Reading an item clears every indicator on it.
        val readThird = afterSecondSeen[0].copy(isRead = true)
        assertFalse(readThird.showsNewDot(secondVisitKeys))
    }

    @Test
    fun legacySerializedNotificationsWithoutIsSeenDefaultToUnseen() {
        val raw = """[{"key":"notice:9","title":"공지","subtitle":"안내","receivedAt":9,"isRead":false}]"""
        val decoded = Json.decodeFromString<List<RecentNotification>>(raw).single()
        assertFalse(decoded.isSeen)
        assertFalse(decoded.isRead)
        assertTrue(listOf(decoded).hasUnseenNotifications())
    }
}
