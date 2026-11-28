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
    val lmsInbox: Boolean = false,
    val lmsUrl: String? = null,
    val portalTarget: PortalBoardTarget? = null,
)

interface RecentNotificationHistory {
    val entries: StateFlow<List<RecentNotification>>
    fun markRead(key: String)
    fun dismiss(key: String)
    fun clear()
}
