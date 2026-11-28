package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
data class ChatTimelineEvent(
    val seq: Int, val type: String, val id: String,
    val text: String = "", val phase: String? = null, val label: String = "", val status: String = "",
    val duration_ms: Long? = null, val context_usage: ChatContextUsage? = null,
)

data class LiveChatTimeline(
    val events: List<ChatTimelineEvent> = emptyList(),
    val drafts: Map<String, String> = emptyMap(),
)
