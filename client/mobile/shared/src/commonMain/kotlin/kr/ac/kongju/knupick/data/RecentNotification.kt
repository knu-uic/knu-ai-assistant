package kr.ac.kongju.knupick.data

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
data class RecentNotification(
    val key: String,
    val title: String,
    val subtitle: String,
    val receivedAt: Long,
    val noticeId: Long? = null,
    val lmsTarget: LmsCourseItemTarget? = null,
    val isRead: Boolean = false,
    val isSeen: Boolean = false,
    val lmsInbox: Boolean = false,
    val lmsUrl: String? = null,
    val portalTarget: PortalBoardTarget? = null,
    val lmsConversationId: Long? = null,
)

fun RecentNotification.hasUnseenBadge(): Boolean = !isRead && !isSeen

fun RecentNotification.showsNewDot(sessionUnseenKeys: Set<String>): Boolean =
    !isRead && (!isSeen || key in sessionUnseenKeys)

fun List<RecentNotification>.hasUnseenNotifications(): Boolean = any(RecentNotification::hasUnseenBadge)

interface RecentNotificationHistory {
    val entries: StateFlow<List<RecentNotification>>
    fun markRead(key: String)
    fun markAllSeen()
    fun dismiss(key: String)
    fun clear()
}
