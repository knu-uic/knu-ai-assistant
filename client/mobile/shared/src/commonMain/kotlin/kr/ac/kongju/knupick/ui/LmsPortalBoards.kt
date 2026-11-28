package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.PortalBoardActions
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardRequest
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalBoardJob
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalReportDraft
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.PortalPostOperation
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalWriteStage
import kr.ac.kongju.knupick.data.isSubmitted
import kr.ac.kongju.knupick.data.schoolDeadline
import kr.ac.kongju.knupick.data.writeAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock

internal fun LazyListScope.lmsPortalBoards(
    courseId: Int,
    boards: Map<PortalBoardCategory, List<PortalBoardPost>>,
    category: PortalBoardCategory,
    openPost: (PortalBoardPost) -> Unit,
    onReport: ((PortalBoardPost) -> Unit)?,
    onCheck: ((PortalBoardRequest) -> Unit)?,
    onCompose: ((PortalBoardAction) -> Unit)?,
    onPostAction: ((PortalBoardPost, PortalPostOperation) -> Unit)?,
    jobs: Map<PortalBoardRequest, PortalBoardJob>,
) {
    val action = category.writeAction
    val writing = action?.let { jobs[PortalBoardRequest(courseId, it)] }
    val posts = boards[category].orEmpty()
    val pending = writing?.takeUnless { it.isInSchoolList(posts) }
    val draft = pending?.draft
    item(key = "portal_board_list_header") {
        Row(
            Modifier.fillMaxWidth().background(Soft.copy(alpha = .55f)).heightIn(min = 34.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("제목", Modifier.weight(1f), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            if (onCompose != null && action != null) {
                val enabled = writing?.result !in setOf(PortalBoardSendResult.Sending, PortalBoardSendResult.Unconfirmed)
                Text(
                    action.label,
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = { onCompose(action) })
                        .padding(horizontal = 4.dp, vertical = 9.dp),
                    color = if (enabled) Blue else Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }
        HorizontalDivider(color = Soft)
    }
    if (pending != null && draft != null) item(key = "portal_${category.name}_pending") {
        val post = PortalBoardPost(id = "local_pending", title = draft.title, body = draft.body,
            attachment = draft.attachment?.name.orEmpty())
        PortalBoardListRow(category, { openPost(post) }) {
            PortalPostTitleRow(post, category, draft.request.action, pending.activeStage()) {
                if (pending.result == PortalBoardSendResult.Unconfirmed && onCheck != null) {
                    TextButton(onClick = { onCheck(draft.request) }) { Text("상태 확인") }
                }
            }
            PortalActionStatus(pending.result, report = false)
        }
    }
    if (posts.isEmpty() && draft == null) item(key = "empty_portal_board") {
        Box(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 10.dp, vertical = 12.dp)) {
            Caption("등록된 ${category.label} 글이 없습니다.")
        }
        HorizontalDivider(color = Soft)
    }
    items(posts, key = { "portal_${category.name}_${it.id}" }) { post ->
        val report = category == PortalBoardCategory.Reports
        val itemRequest = (if (report) PortalBoardAction.Report else action)?.let { PortalBoardRequest(courseId, it, post.id) }
        val job = itemRequest?.let(jobs::get)
        val status = job?.result
        val deleteStatus = job?.takeIf { it.draft?.operation == PortalPostOperation.Delete }?.result
        val deleting = deleteStatus == PortalBoardSendResult.Sending
        val editable = action != null && post.can_edit == true && status != PortalBoardSendResult.Unconfirmed
        PortalBoardListRow(
            category, { openPost(post) },
            modifier = if (action != null) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = tween(220)) else Modifier,
            enabled = !deleting,
        ) {
            PortalPostTitleRow(
                post, category, itemRequest?.action ?: PortalBoardAction.Report,
                stage = if (deleteStatus == null) job?.activeStage() else null,
                dimmed = deleting,
            ) {
                when {
                    deleting -> PortalPostDeleteProgress()
                    deleteStatus is PortalBoardSendResult.Rejected -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PortalPostDeleteNotice("삭제 실패", MaterialTheme.colorScheme.error, "다시 시도",
                                onPostAction?.takeIf { editable }?.let { { it(post, PortalPostOperation.Delete) } })
                            if (editable && onPostAction != null) PortalPostActions(post, onPostAction)
                        }
                    }
                    deleteStatus == PortalBoardSendResult.Unconfirmed -> {
                        PortalPostDeleteNotice("삭제 확인 필요", Muted, "상태 확인",
                            onCheck?.let { { it(itemRequest) } })
                    }
                    status == PortalBoardSendResult.Unconfirmed && onCheck != null -> {
                        TextButton(onClick = { onCheck(itemRequest) }) { Text("상태 확인") }
                    }
                    report && onReport != null && reportDeadlineHasNotPassed(post.date) -> {
                        TextButton(onClick = { onReport(post) }, contentPadding = PaddingValues(horizontal = 7.dp)) {
                            Text(if (post.isSubmitted) "재제출" else "제출")
                        }
                    }
                    editable && onPostAction != null -> PortalPostActions(post, onPostAction)
                }
            }
            if (deleteStatus is PortalBoardSendResult.Rejected) {
                Text(deleteStatus.message, color = Muted, fontSize = 12.sp)
            } else if (deleteStatus == null && status != null && status !is PortalBoardSendResult.Sent) {
                PortalActionStatus(status, report)
            }
        }
    }
}

@Composable
internal fun PortalBoardCategories(category: PortalBoardCategory, select: (PortalBoardCategory) -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).border(1.dp, Soft).selectableGroup()) {
        PortalBoardCategory.entries.forEachIndexed { index, option ->
            if (index != 0) VerticalDivider(color = Soft)
            val active = option == category
            Column(
                Modifier.weight(1f).background(if (active) Soft else Color.White)
                    .selectable(selected = active, role = Role.Tab, onClick = { select(option) }),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.heightIn(min = 34.dp).padding(horizontal = 3.dp), contentAlignment = Alignment.Center) {
                    Text(option.label, color = if (active) Blue else Ink, fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(thickness = 2.dp, color = if (active) Blue else Soft)
            }
        }
    }
}

@Composable
private fun PortalBoardListRow(
    category: PortalBoardCategory,
    open: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().background(Color.White)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "${category.label} 글 열기", onClick = open)
                .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        ) { content() }
        HorizontalDivider(color = Soft)
    }
}

@Composable
private fun PortalPostActions(post: PortalBoardPost, onAction: (PortalBoardPost, PortalPostOperation) -> Unit) {
    var showActions by remember { mutableStateOf(false) }
    val offset = with(LocalDensity.current) { IntOffset(-40.dp.roundToPx(), 0) }
    Box {
        IconButton(onClick = { showActions = true },
            modifier = Modifier.size(42.dp).semantics { contentDescription = "게시글 더보기" }) {
            PickIcon(27, Modifier.size(18.dp))
        }
        if (showActions) {
            Popup(
                alignment = Alignment.CenterEnd,
                offset = offset,
                onDismissRequest = { showActions = false },
                properties = PopupProperties(focusable = true),
            ) {
                Surface(color = Color.White, shape = RoundedCornerShape(10.dp), shadowElevation = 5.dp,
                    border = BorderStroke(1.dp, Soft)) {
                    Row(Modifier.height(40.dp).padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { showActions = false; onAction(post, PortalPostOperation.Save) },
                            modifier = Modifier.size(38.dp).semantics { contentDescription = "수정" },
                            colors = IconButtonDefaults.iconButtonColors(contentColor = Blue),
                        ) { PickIcon(28, Modifier.size(18.dp)) }
                        VerticalDivider(Modifier.height(18.dp), color = Soft)
                        IconButton(
                            onClick = { showActions = false; onAction(post, PortalPostOperation.Delete) },
                            modifier = Modifier.size(38.dp).semantics { contentDescription = "글 삭제" },
                            colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { PickIcon(29, Modifier.size(18.dp)) }
                    }
                }
            }
        }
    }
}

private fun PortalBoardJob.activeStage(): PortalWriteStage? =
    if (result == PortalBoardSendResult.Sending) stage ?: PortalWriteStage.Queued else null

@Composable
private fun PortalPostTitleRow(
    post: PortalBoardPost,
    category: PortalBoardCategory,
    action: PortalBoardAction,
    stage: PortalWriteStage?,
    dimmed: Boolean = false,
    trailing: @Composable () -> Unit = {},
) {
    var showHint by remember { mutableStateOf(false) }
    var hintTap by remember { mutableIntStateOf(0) }
    val sending = stage != null
    LaunchedEffect(sending, hintTap) {
        if (sending && hintTap > 0) delay(2_500)
        showHint = false
    }
    Box(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Column(Modifier.weight(1f).padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(post.title, color = if (dimmed) Muted else Ink, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val details = post.metadata(category, if (post.attachment.isBlank()) null else "첨부")
                if (details.isNotBlank()) Text(details, color = Muted, fontSize = 11.sp, lineHeight = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (stage == null) trailing()
            else PortalPostProgress(action, stage, onClick = {
                showHint = true
                hintTap++
            })
        }
        if (stage != null) {
            Box(Modifier.matchParentSize().padding(end = 64.dp), contentAlignment = Alignment.CenterEnd) {
                PortalStageHint(stage.label(action), visible = showHint)
            }
        }
    }
}

@Composable
private fun PortalPostDeleteProgress() {
    val tint = MaterialTheme.colorScheme.error
    Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalContentColor provides tint) {
            PickIcon(29, Modifier.size(15.dp))
        }
        Text("삭제 중", color = Muted, fontSize = 12.sp, softWrap = false)
        CircularProgressIndicator(Modifier.size(14.dp), color = tint, trackColor = Soft, strokeWidth = 1.5.dp)
    }
}

@Composable
private fun PortalPostDeleteNotice(label: String, color: Color, action: String, onClick: (() -> Unit)?) {
    Column(horizontalAlignment = Alignment.End) {
        Text(label, Modifier.padding(end = 6.dp), color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        if (onClick != null) {
            TextButton(onClick, contentPadding = PaddingValues(horizontal = 6.dp)) { Text(action, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun PortalStageHint(label: String, visible: Boolean) {
    AnimatedVisibility(visible, enter = fadeIn(tween(140)), exit = fadeOut(tween(280))) {
        Surface(color = Soft, shape = RoundedCornerShape(8.dp)) {
            Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                color = Blue, fontSize = 12.sp, lineHeight = 16.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PortalPostProgress(action: PortalBoardAction, stage: PortalWriteStage, onClick: () -> Unit) {
    val progress by animateFloatAsState(stage.progress)
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(width = 60.dp, height = 48.dp).semantics {
            contentDescription = when (action) {
                PortalBoardAction.Report -> "리포트 제출 진행 단계"
                PortalBoardAction.Question -> "질의사항 전송 진행 단계"
                PortalBoardAction.BoardPost -> "게시판 전송 진행 단계"
            }
            stateDescription = stage.label(action)
        },
    ) {
        CircularProgressIndicator(
            progress = { progress },
            modifier = Modifier.size(22.dp),
            color = Blue,
            trackColor = Soft,
            strokeWidth = 2.5.dp,
        )
    }
}

@Composable
private fun PortalActionStatus(status: PortalBoardSendResult, report: Boolean) {
    val message = when (status) {
        PortalBoardSendResult.Sending -> return
        is PortalBoardSendResult.Sent -> if (report) return else "학교 포털에 등록했습니다."
        PortalBoardSendResult.Unconfirmed -> if (report) "제출 결과를 확인하지 못했습니다. 상태 확인을 눌러 학교 기록을 다시 확인해주세요."
            else "처리 결과를 확인하지 못했습니다. 상태 확인을 눌러 학교 게시판을 다시 조회해주세요."
        is PortalBoardSendResult.Rejected -> status.message
    }
    Text(message, fontSize = 13.sp, color = when (status) {
        is PortalBoardSendResult.Sent -> Blue
        else -> MaterialTheme.colorScheme.error
    })
}

@Composable
internal fun PortalBoardEditor(
    course: LmsCourse,
    action: PortalBoardAction,
    post: PortalBoardPost?,
    chooseFile: suspend () -> PortalReportFile?,
    send: (PortalBoardDraft) -> Unit,
    onRemoveAttachment: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var title by rememberSaveable(post?.id) { mutableStateOf(post?.title.orEmpty()) }
    var body by rememberSaveable(post?.id) { mutableStateOf(post?.body.orEmpty()) }
    var file by remember(post?.id) { mutableStateOf<PortalReportFile?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val bodyLimit = if (action == PortalBoardAction.Question) 1000 else 2000
    val changed = post == null || title.trim() != post.title || body.trim() != post.body || file != null
    val fieldShape = RoundedCornerShape(10.dp)
    val fieldColors = OutlinedTextFieldDefaults.colors(
        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        unfocusedLabelColor = Muted,
    )

    PortalBoardDialog(onDismiss, "편집 창 닫기", Modifier.imePadding()) {
        val focus = LocalFocusManager.current
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PortalBoardDialogTitle(if (post == null) action.label else "${action.category.label} 글 수정")
                Caption(course.course_name)
            }
            HorizontalDivider(color = Soft)
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    title, { if (it.length <= 250) title = it },
                    label = { Text("제목") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = LocalTextStyle.current.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    shape = fieldShape,
                    colors = fieldColors,
                )
                OutlinedTextField(
                    body, { if (it.length <= bodyLimit) body = it },
                    label = { Text("내용") },
                    minLines = 3,
                    maxLines = 7,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = LocalTextStyle.current.copy(fontSize = 15.sp, lineHeight = 23.sp),
                    shape = fieldShape,
                    colors = fieldColors,
                    supportingText = {
                        Text("${body.length}/$bodyLimit", Modifier.fillMaxWidth(), color = Muted, textAlign = TextAlign.End)
                    },
                )
                val attachment = file?.name ?: post?.attachment.orEmpty()
                Column(Modifier.fillMaxWidth().background(Background, fieldShape).padding(horizontal = 10.dp)) {
                    if (attachment.isNotBlank()) {
                        Box(Modifier.padding(top = 8.dp)) { Caption("첨부 $attachment") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(enabled = !choosing, onClick = {
                            focus.clearFocus()
                            choosing = true
                            error = null
                            scope.launch {
                                try { chooseFile()?.let { file = it } }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "첨부파일을 열 수 없습니다." }
                                finally { choosing = false }
                            }
                        }) { Text(if (attachment.isBlank()) "파일 첨부" else "파일 바꾸기") }
                        if (file != null) TextButton(onClick = { file = null }) { Text("선택 해제") }
                        else if (attachment.isNotBlank() && onRemoveAttachment != null) {
                            TextButton(onClick = onRemoveAttachment, enabled = !choosing) {
                                Text("첨부 삭제", color = if (choosing) Color.Unspecified else MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            }
            HorizontalDivider(color = Soft)
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
                Button(
                    enabled = title.isNotBlank() && body.isNotBlank() && changed && !choosing,
                    onClick = {
                        val draft = PortalBoardDraft(PortalBoardRequest(course.course_id, action, post?.id),
                            title.trim(), body.trim(), attachment = file)
                        onDismiss()
                        send(draft)
                    },
                    modifier = Modifier.align(Alignment.CenterEnd).widthIn(min = 84.dp),
                    shape = fieldShape,
                ) { Text(if (post == null) "전송" else "저장") }
            }
        }
    }
}

@Composable
internal fun PortalReportDialog(courseId: Int, post: PortalBoardPost, actions: PortalBoardActions, onDismiss: () -> Unit) {
    var file by remember { mutableStateOf<PortalReportFile?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val replacing = remember(post.id) { post.isSubmitted }
    val button = if (replacing) "재제출" else "제출"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("리포트 $button") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(post.title, fontWeight = FontWeight.SemiBold)
                if (replacing) Caption("이미 제출한 파일을 새 파일로 교체합니다.")
                file?.let { Text(it.name, color = Ink, fontSize = 14.sp) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                OutlinedButton(enabled = !choosing, onClick = {
                    choosing = true
                    error = null
                    scope.launch {
                        try { actions.chooseFile()?.let { file = it } }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            error = (e as? IllegalArgumentException)?.message ?: "선택한 파일을 열 수 없습니다."
                        } finally { choosing = false }
                    }
                }) { Text(if (file == null) "파일 선택" else "파일 변경") }
            }
        },
        confirmButton = {
            Button(enabled = file != null && !choosing, onClick = {
                val selected = file ?: return@Button
                onDismiss()
                actions.submit(PortalReportDraft(PortalBoardRequest(courseId, PortalBoardAction.Report, post.id), selected, replacing))
            }) { Text(button) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("닫기") } },
    )
}

private fun reportDeadlineHasNotPassed(date: String): Boolean =
    schoolDeadline(date)?.let { it > Clock.System.now() } ?: true

private fun PortalBoardPost.metadata(category: PortalBoardCategory, attachmentLabel: String? = null): String {
    val dateLabel = date.takeIf(String::isNotBlank)?.let { if (category == PortalBoardCategory.Reports) "마감 $it" else it }
    val status = when (submission.trim().uppercase()) {
        "Y", "1", "제출" -> "제출"
        "N", "0", "미제출" -> "미제출"
        else -> null
    }
    val submittedAt = submitted_at.takeIf { category == PortalBoardCategory.Reports && it.isNotBlank() }
    return listOfNotNull(author.takeIf(String::isNotBlank), dateLabel, status, submittedAt, attachmentLabel).joinToString(" · ")
}

@Composable
internal fun PortalBoardArticleDialog(
    post: PortalBoardPost,
    category: PortalBoardCategory,
    loadReplies: (suspend () -> List<PortalQuestionReply>?)?,
    close: () -> Unit,
) {
    var attempt by remember(post.id) { mutableIntStateOf(0) }
    var loading by remember(post.id, attempt) { mutableStateOf(loadReplies != null) }
    var replies by remember(post.id, attempt) { mutableStateOf<List<PortalQuestionReply>?>(null) }
    LaunchedEffect(post.id, post.answer_count, loadReplies != null, attempt) {
        if (loadReplies == null) return@LaunchedEffect
        loading = true
        replies = loadReplies()
        loading = false
    }
    PortalBoardDialog(close, "글 닫기") {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PortalBoardDialogTitle(post.title)
            val metadata = post.metadata(category)
            if (metadata.isNotBlank()) Caption(metadata)
            post.answer_count?.takeIf { category == PortalBoardCategory.Questions }?.let { Caption("답변 ${it}개") }
            if (post.attachment.isNotBlank()) Caption("첨부 ${post.attachment}")
            HorizontalDivider(color = Soft)
            if (post.body.isBlank()) Caption("본문이 없습니다.")
            else SelectionContainer { Text(post.body, color = Ink, fontSize = 15.sp, lineHeight = 23.sp) }
            if (loadReplies != null) {
                HorizontalDivider(color = Soft)
                Text("답변", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                val loadedReplies = replies
                when {
                    loading -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Caption("답변을 불러오는 중…")
                    }
                    loadedReplies == null -> {
                        Caption("답변을 불러오지 못했습니다.")
                        TextButton(onClick = { attempt++ }) { Text("다시 시도") }
                    }
                    loadedReplies.isEmpty() -> Caption("등록된 답변이 없습니다.")
                    else -> for (reply in loadedReplies) {
                        key(reply.id) {
                            Column(
                                Modifier.fillMaxWidth().background(Soft.copy(alpha = .35f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val details = listOf(reply.author, reply.date).filter(String::isNotBlank).joinToString(" · ")
                                if (details.isNotBlank()) Caption(details)
                                SelectionContainer { Text(reply.body, color = Ink, fontSize = 15.sp, lineHeight = 23.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PortalBoardDialogTitle(title: String) {
    Text(title, Modifier.padding(end = 42.dp),
        color = Ink, fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun PortalBoardDialog(
    close: () -> Unit,
    closeLabel: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = close) {
        BoxWithConstraints(modifier.fillMaxWidth()) {
            Surface(Modifier.fillMaxWidth().heightIn(max = maxHeight * .9f),
                shape = RoundedCornerShape(16.dp), color = Color.White) {
                Box {
                    content()
                    IconButton(
                        onClick = close,
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 4.dp)
                            .size(40.dp).semantics { contentDescription = closeLabel },
                        colors = IconButtonDefaults.iconButtonColors(containerColor = Color.White),
                    ) { PickIcon(6, Modifier.size(16.dp)) }
                }
            }
        }
    }
}
