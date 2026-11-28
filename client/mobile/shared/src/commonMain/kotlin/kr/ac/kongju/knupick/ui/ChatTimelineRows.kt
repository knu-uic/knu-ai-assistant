package kr.ac.kongju.knupick.ui

import kr.ac.kongju.knupick.data.ChatActivity
import kr.ac.kongju.knupick.data.ChatTimelineEvent
import kr.ac.kongju.knupick.data.ChatToolActivity

internal sealed interface ChatTimelineRow {
    val id: String

    data class Message(override val id: String, val text: String, val draft: Boolean = false) : ChatTimelineRow
    data class Activity(override val id: String, val value: ChatActivity) : ChatTimelineRow
    data class Work(override val id: String, val durationMs: Long?) : ChatTimelineRow
    data class ToolDetail(override val id: String, val tool: ChatToolActivity) : ChatTimelineRow
    data class ReasoningDetail(override val id: String, val text: String) : ChatTimelineRow
}

internal fun ChatTimelineRow.Activity.details(): List<ChatTimelineRow> = buildList {
    if (value.tools.size > 1) value.tools.forEach { add(ChatTimelineRow.ToolDetail("$id:${it.id}", it)) }
    if (value.reasoningSummary.isNotBlank()) add(ChatTimelineRow.ReasoningDetail(id, value.reasoningSummary.trim()))
}

internal fun chatTimelineRows(
    events: List<ChatTimelineEvent>, activity: ChatActivity,
    drafts: Map<String, String> = emptyMap(), foldCompleted: Boolean,
): List<ChatTimelineRow> {
    val rows = buildList {
        if (events.none { it.type == "text" || it.type == "tool_started" }) {
            for (tool in activity.tools) {
                if (tool.text_before.isNotBlank()) add(ChatTimelineRow.Message("before:${tool.id}", tool.text_before))
                add(ChatTimelineRow.Activity(tool.id, ChatActivity(listOf(tool))))
            }
        } else {
            val ordered = events.sortedBy { it.seq }
            val finished = ordered.filter { it.type == "tool_finished" }.associate { it.id to it.status }
            for (event in ordered) {
                when (event.type) {
                    "text" -> if (event.text.isNotBlank()) add(ChatTimelineRow.Message(event.id, event.text))
                    "tool_started" -> add(ChatTimelineRow.Activity(event.id, ChatActivity(listOf(
                        ChatToolActivity(event.id, event.label, finished[event.id] ?: "running"),
                    ))))
                }
            }
        }
        if (activity.reasoningSummary.isNotBlank()) {
            val index = indexOfLast { it is ChatTimelineRow.Activity }
            val last = getOrNull(index) as? ChatTimelineRow.Activity
            if (last != null) set(index, last.copy(value = last.value.copy(reasoningSummary = activity.reasoningSummary)))
            else add(ChatTimelineRow.Activity("reasoning", ChatActivity(reasoningSummary = activity.reasoningSummary)))
        }
        drafts.forEach { (id, text) -> if (text.isNotBlank()) add(ChatTimelineRow.Message(id, text, draft = true)) }
    }
    if (!foldCompleted) return rows

    return buildList {
        var index = 0
        while (index < rows.size) {
            val start = index
            val row = rows[index++]
            if (row is ChatTimelineRow.Activity && row.value.tools.isNotEmpty()) {
                val tools = row.value.tools.toMutableList()
                var summary = row.value.reasoningSummary
                while (index < rows.size) {
                    val next = rows[index] as? ChatTimelineRow.Activity ?: break
                    if (next.value.tools.isEmpty()) break
                    tools.addAll(next.value.tools)
                    if (next.value.reasoningSummary.isNotBlank()) summary = next.value.reasoningSummary
                    index++
                }
                if (tools.size > 1 && tools.none { it.status == "running" }) {
                    add(row.copy(value = ChatActivity(tools, summary)))
                } else {
                    addAll(rows.subList(start, index))
                }
            } else add(row)
        }
    }
}
