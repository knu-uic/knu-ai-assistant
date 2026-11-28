package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.ChatActivity
import kr.ac.kongju.knupick.data.ChatDetailTarget
import kr.ac.kongju.knupick.data.ChatMessage
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.answerParts
import kr.ac.kongju.knupick.data.chatDetailTarget

private data class PreparedChatAnswer(val message: ChatMessage, val blocks: List<ChatAnswerBlock>)
private data class TranscriptAnchor(val key: String, val offset: Int)
private data class TranscriptRow(
    val messageIndex: Int,
    val section: Int = 0,
    val block: ChatAnswerBlock? = null,
    val timelineRow: ChatTimelineRow? = null,
)

private val userMessageShape = RoundedCornerShape(16.dp)

@Composable
internal fun ChatTranscript(
    state: AppState, api: KnuApi, scroll: LazyListState, visible: Boolean,
    openUrl: (String) -> Unit, openLmsItem: (LmsCourseItemTarget) -> Unit, openNotice: (Long) -> Unit,
    onSuggestion: (String) -> Unit, onLoadOlder: () -> Unit = {}, modifier: Modifier = Modifier,
) {
    fun openAnswerLink(url: String) {
        when (val target = chatDetailTarget(url)) {
            is ChatDetailTarget.LmsItem -> openLmsItem(target.item)
            is ChatDetailTarget.Notice -> openNotice(target.id)
            null -> openUrl(url)
        }
    }
    val cache = remember(state.conversationId) { ChatMarkdownCache() }
    var expandedActivity by remember(state.conversationId, state.conversationOpenCount) { mutableStateOf(emptySet<String>()) }
    var disclosureAnchor by remember(scroll) { mutableStateOf<TranscriptAnchor?>(null) }
    fun toggleActivity(id: String) {
        disclosureAnchor = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.let { TranscriptAnchor(id, it.offset) }
        expandedActivity = if (id in expandedActivity) expandedActivity - id else expandedActivity + id
    }
    val messages = state.messages
    val firstMessage = state.oldestMessageIndex ?: 0
    val hasTranscript = messages.isNotEmpty() || state.chatOutput != null
    var prepared by remember(cache) { mutableStateOf(emptyMap<Int, PreparedChatAnswer>()) }
    var ready by remember(cache, state.conversationOpenCount) {
        mutableStateOf(messages.isEmpty() || prepared.isNotEmpty() || (state.busy && state.conversationOpenCount == 0))
    }
    LaunchedEffect(messages, cache, visible) {
        if (!visible) return@LaunchedEffect
        val next = mutableMapOf<Int, PreparedChatAnswer>()
        var remaining = 64_000
        // Prepare recent replies off the UI thread. Older replies still load on demand.
        for (index in messages.indices.reversed()) {
            val message = messages[index]
            if (message.role != "assistant") continue
            if (next.size == 16 || (next.isNotEmpty() && message.content.length > remaining)) break
            remaining -= message.content.length
            next[index] = prepared[index]?.takeIf { it.message == message }
                ?: PreparedChatAnswer(message, cache.prepare(answerParts(message.content)))
        }
        prepared = next
        ready = true
    }
    val rows = remember(messages, prepared, state.chatActivities, firstMessage, expandedActivity) {
        buildList {
            for (index in messages.indices.reversed()) {
                val message = messages[index]
                val blocks = prepared[index]?.takeIf { it.message == message }?.blocks.orEmpty()
                for (part in blocks.indices.reversed()) {
                    add(TranscriptRow(index, section = part, block = blocks[part]))
                }
                if (blocks.isEmpty()) add(TranscriptRow(index))
                if (message.role == "assistant") {
                    val live = state.chatActivities[index]?.takeIf { it.first == message }?.second
                    val liveTools = live?.tools.orEmpty().associateBy { it.id }
                    val activity = ChatActivity(
                        tools = message.tool_activity.map { tool ->
                            tool.copy(text_before = tool.text_before.ifBlank { liveTools[tool.id]?.text_before.orEmpty() })
                        }.ifEmpty { live?.tools.orEmpty() },
                        reasoningSummary = live?.reasoningSummary.orEmpty(),
                    )
                    val timeline = chatTimelineRows(message.timeline, activity, foldCompleted = true)
                    if (timeline.isNotEmpty()) {
                        val work = ChatTimelineRow.Work("work", message.timeline.lastOrNull()?.duration_ms)
                        if (timelineKey(firstMessage + index, work) in expandedActivity) {
                            timeline.expandActivities(firstMessage + index, expandedActivity).asReversed().forEach {
                                add(TranscriptRow(index, timelineRow = it))
                            }
                        }
                        add(TranscriptRow(index, timelineRow = work))
                    }
                }
            }
        }
    }
    val output = state.chatOutput
    val liveRows = remember(output?.activity, output?.timeline, output?.text) {
        output?.let {
            val drafts = it.timeline?.drafts ?: mapOf("legacy-draft" to it.text)
            chatTimelineRows(it.timeline?.events.orEmpty(), it.activity, drafts, foldCompleted = false)
        }.orEmpty()
    }
    val liveTools = liveRows.filterIsInstance<ChatTimelineRow.Activity>().flatMap { it.value.tools }
    val showStage = output != null && liveRows.none { it is ChatTimelineRow.Message && it.draft } &&
        liveTools.none { it.status == "running" } && (output.stageStatus != "executing_tool" || liveTools.isEmpty())
    val pendingMessage = firstMessage + messages.size
    val displayedLive = liveRows.expandActivities(pendingMessage, expandedActivity).asReversed()
    val stageItems = if (showStage) 1 else 0
    val rowCount = rows.size + displayedLive.size + stageItems
    var laidOutCount by remember(scroll) { mutableIntStateOf(rowCount) }
    SideEffect {
        val anchor = disclosureAnchor
        if (anchor != null) {
            val liveIndex = displayedLive.indexOfFirst { timelineKey(pendingMessage, it) == anchor.key }
            val index = if (liveIndex >= 0) liveIndex + stageItems else rows.indexOfFirst {
                it.timelineRow?.let { entry -> timelineKey(firstMessage + it.messageIndex, entry) } == anchor.key
            }.takeIf { it >= 0 }?.plus(displayedLive.size + stageItems)
            // The lazy column lays out from the bottom. Keep the same header offset when inserting below it.
            if (index != null) scroll.requestScrollToItem(index, -anchor.offset)
            disclosureAnchor = null
        } else if (rowCount != laidOutCount && !scroll.canScrollBackward) scroll.requestScrollToItem(0)
        laidOutCount = rowCount
    }
    if (!ready && output == null) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        return
    }
    key(state.conversationId, state.conversationOpenCount) {
        LazyColumn(modifier.fillMaxWidth(), state = scroll, reverseLayout = hasTranscript,
            contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.Top) {
            if (output != null) {
                if (showStage) {
                    item(key = "pending-stage", contentType = "activity") {
                        ChatWorkingStatus(output.stage, activityPadding(if (messages.isEmpty()) 0.dp else 8.dp))
                    }
                }
                items(displayedLive, key = { timelineKey(pendingMessage, it) }, contentType = { it.contentType }) { entry ->
                    val id = timelineKey(pendingMessage, entry)
                    RenderTimelineRow(entry, 8.dp, openUrl, ::openAnswerLink, cache, id in expandedActivity) { toggleActivity(id) }
                }
            }
            items(rows, key = {
                when {
                    it.timelineRow != null -> timelineKey(firstMessage + it.messageIndex, it.timelineRow)
                    it.section == 0 && messages[it.messageIndex].timeline.lastOrNull()?.type == "final_answer" ->
                        "timeline:${firstMessage + it.messageIndex}:assistant:${messages[it.messageIndex].timeline.last().id}"
                    else -> "${it.messageIndex}:${it.section}:${messages[it.messageIndex].role}"
                }
            }, contentType = {
                when {
                    it.timelineRow != null -> it.timelineRow.contentType
                    it.block is ChatAnswerBlock.Image -> "image"
                    it.block != null -> "markdown"
                    else -> messages[it.messageIndex].role
                }
            }) { row ->
                val message = messages[row.messageIndex]
                val topPadding = if (row.section == 0 && row.messageIndex > 0) 10.dp else 0.dp
                if (row.timelineRow != null) {
                    val id = timelineKey(firstMessage + row.messageIndex, row.timelineRow)
                    RenderTimelineRow(row.timelineRow, 8.dp, openUrl, ::openAnswerLink, cache, id in expandedActivity) { toggleActivity(id) }
                } else if (message.role == "user") {
                    Box(Modifier.fillMaxWidth().padding(top = topPadding), contentAlignment = Alignment.CenterEnd) {
                        Card(Modifier.widthIn(max = 320.dp), colors = CardDefaults.cardColors(containerColor = Soft),
                            shape = userMessageShape) {
                            Text(message.content, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 14.sp, lineHeight = 21.sp, textAlign = TextAlign.End)
                        }
                    }
                } else if (row.block != null) {
                    val padding = answerPadding(if (row.section == 0) topPadding else 6.dp)
                    when (val block = row.block) {
                        is ChatAnswerBlock.Image -> Column(Modifier.fillMaxWidth().then(padding)) {
                            NoticeAnswerImage(api, block.part, openUrl)
                        }
                        is ChatAnswerBlock.Markdown -> ChatMarkdownContent(block.text, block.state, ::openAnswerLink,
                            modifier = padding, nodes = block.nodes, detailButtons = true)
                    }
                } else {
                    Column(Modifier.fillMaxWidth().then(answerPadding(topPadding)), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val parts = remember(message.content) { answerParts(message.content) }
                        parts.forEach { part ->
                            val text = part.text
                            if (text != null) ChatMarkdown(text, ::openAnswerLink, cache = cache, detailButtons = true)
                            else NoticeAnswerImage(api, part, openUrl)
                        }
                    }
                }
            }
            if (hasTranscript && state.hasOlderMessages) {
                item(key = "load-older", contentType = "older") {
                    LaunchedEffect(state.oldestMessageIndex, state.loadingOlderMessages) {
                        if (!state.loadingOlderMessages) onLoadOlder()
                    }
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        if (state.loadingOlderMessages) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else TextButton(onClick = onLoadOlder) { Text("이전 대화 불러오기", fontSize = 12.sp) }
                    }
                }
            }
            if (!hasTranscript) item {
                PickCard(contentPadding = 12.dp) {
                    Text("무엇이 궁금한가요?", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Caption("학교 공지와 내 학사 정보에 대해 물어보세요. AI 답변의 중요한 내용은 학교 원문과 함께 확인하세요.")
                    listOf("내 학과 장학금 정보를 알려줘", "이번 학기 시간표를 알려줘", "LMS 미완료 과제를 정리해줘").forEach { value ->
                        OutlinedButton(onClick = { onSuggestion(value) }, modifier = Modifier.fillMaxWidth()) { Text(value, fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}

private val ChatTimelineRow.contentType get() = when (this) {
    is ChatTimelineRow.Activity -> "activity"
    is ChatTimelineRow.Message -> "assistant"
    is ChatTimelineRow.Work -> "work"
    is ChatTimelineRow.ToolDetail -> "tool-detail"
    is ChatTimelineRow.ReasoningDetail -> "reasoning-detail"
}

private fun timelineKey(message: Int, row: ChatTimelineRow) = "timeline:$message:${row.contentType}:${row.id}"

private fun List<ChatTimelineRow>.expandActivities(message: Int, expanded: Set<String>) = flatMap { row ->
    if (row is ChatTimelineRow.Activity && timelineKey(message, row) in expanded) listOf(row) + row.details()
    else listOf(row)
}

@Composable
private fun RenderTimelineRow(
    row: ChatTimelineRow, topPadding: Dp, openUrl: (String) -> Unit, openAnswerLink: (String) -> Unit,
    cache: ChatMarkdownCache, expanded: Boolean, onToggle: () -> Unit,
) {
    when (row) {
        is ChatTimelineRow.Message -> ChatMarkdown(row.text, openAnswerLink, modifier = answerPadding(topPadding),
            cache = cache.takeUnless { row.draft }, detailButtons = !row.draft)
        is ChatTimelineRow.Activity -> ChatActivityPanel(row.value, expanded, onToggle, activityPadding(topPadding))
        is ChatTimelineRow.Work -> ChatWorkStatus(row.durationMs, expanded, onToggle, activityPadding(topPadding))
        is ChatTimelineRow.ToolDetail -> ChatActivityToolDetail(row.tool, activityDetailPadding())
        is ChatTimelineRow.ReasoningDetail -> ChatMarkdown(row.text, openUrl, modifier = activityDetailPadding(), compact = true)
    }
}

private fun activityPadding(top: Dp) = Modifier.padding(start = 8.dp, end = 6.dp, top = top)

private fun activityDetailPadding() = Modifier.padding(start = 15.dp, end = 6.dp).drawBehind {
    drawLine(Muted.copy(alpha = .24f), Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
}.padding(start = 15.dp)

private fun answerPadding(top: Dp) = Modifier.padding(start = 8.dp, end = 8.dp, top = top)
