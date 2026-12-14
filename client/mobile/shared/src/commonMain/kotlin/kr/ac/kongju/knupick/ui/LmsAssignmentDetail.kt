package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.data.LmsArchivePreview
import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsAssignmentAction
import kr.ac.kongju.knupick.data.LmsAssignmentComment
import kr.ac.kongju.knupick.data.LmsAssignmentCommentResult
import kr.ac.kongju.knupick.data.LmsAssignmentDetail
import kr.ac.kongju.knupick.data.LmsInboxAttachment
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.lmsAssignmentFileId
import kr.ac.kongju.knupick.data.pageRequest
import kr.ac.kongju.knupick.data.userMessage

@Composable
internal fun LmsAssignmentDetailScreen(
    request: LmsPageRequest,
    summary: LmsAssignment?,
    controller: AppController,
    reload: Int,
    openLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    chooseAssignmentFile: (suspend () -> PortalReportFile?)? = null,
    openSubmission: (LmsPageRequest) -> Unit,
    openClassicQuiz: (Long) -> Unit,
    submissionContent: (@Composable () -> Unit)? = null,
) {
    var detail by remember { mutableStateOf<LmsAssignmentDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var handlingFile by remember { mutableStateOf(false) }
    var fileError by remember { mutableStateOf<String?>(null) }
    var downloadConfirmation by remember { mutableStateOf<LmsInboxAttachment?>(null) }
    var archivePreview by remember { mutableStateOf<Pair<String, LmsArchivePreview>?>(null) }
    var showingSubmissionForm by remember { mutableStateOf(false) }
    var submissionCompleted by remember { mutableStateOf(false) }
    var commentsRevision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    LaunchedEffect(reload, retry) {
        loading = true
        failed = false
        try {
            detail = controller.loadLmsAssignmentDetail(request.courseId, requireNotNull(request.itemId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    if (submissionContent != null) {
        Box(modifier) { submissionContent() }
        return
    }

    fun handleFile(failure: String, action: suspend () -> Unit) {
        if (handlingFile) return
        handlingFile = true
        fileError = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                fileError = failure
            } finally {
                handlingFile = false
            }
        }
    }
    downloadConfirmation?.let { file ->
        LmsAttachmentDownloadDialog(file, close = { downloadConfirmation = null }) {
            downloadConfirmation = null
            handleFile("첨부파일을 내려받지 못했어요.") { controller.downloadLmsAttachment(file) }
        }
    }
    archivePreview?.let { (name, preview) ->
        LmsArchivePreviewDialog(name, preview) { archivePreview = null }
    }

    val current = detail
    val assignment = current?.assignment ?: summary
    val timing = assignment?.let { rememberAssignmentTiming(it) }
    val action = current?.action
    if (showingSubmissionForm && current != null && chooseAssignmentFile != null) {
        LmsAssignmentSubmissionDialog(
            current, chooseAssignmentFile, close = { showingSubmissionForm = false },
            submit = { draft, onStep -> controller.submitLmsAssignment(request.courseId, current.assignment.id, draft, onStep) },
            onResult = { result ->
                detail = result
                submissionCompleted = !result.submissionUnconfirmed
                commentsRevision++
                showingSubmissionForm = false
            },
        )
    }
    Column(modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PickCard(contentPadding = 0.dp) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (timing?.closed == true) ClosedAssignmentBackground else Color.Transparent)
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(assignment?.title ?: request.title, Modifier.semantics { heading() },
                            color = Ink, fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                        if (timing != null) AssignmentDeadline(timing, assignment.pointsPossible)
                    }
                    if (timing != null) AssignmentSubmissionBadge(assignment.submissionStatus, timing.closed)
                }
                if (current != null) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HorizontalDivider(color = Soft)
                        if (current.locked) Caption("이 과제는 현재 제출할 수 없어요.")
                        AssignmentBody(
                            html = current.descriptionHtml,
                            baseUrl = current.assignment.url,
                            loadImage = { url -> controller.lmsAssignmentImage(request.courseId, url) },
                            openLink = { url ->
                                if (lmsAssignmentFileId(request.courseId, url) == null) {
                                    openLink(url)
                                } else {
                                    handleFile("첨부파일을 내려받지 못했어요.") {
                                        controller.downloadLmsAssignmentFile(request.courseId, url)
                                    }
                                }
                            },
                        ) {
                            if (current.locked) Caption("학교 LMS에서 볼 수 있는 과제 설명이 없습니다.")
                            else Caption("등록된 과제 설명이 없습니다.")
                        }
                    }
                }
            }
            if (failed) {
                PickCard {
                    Text("학교 LMS에서 과제 상세를 불러오지 못했어요.", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    TextButton(onClick = { retry++ }) { Text("다시 시도") }
                }
            }
            if (loading) {
                Box(Modifier.fillMaxWidth().padding(vertical = if (current == null) 34.dp else 8.dp),
                    contentAlignment = Alignment.Center) {
                    LoadingSpinner(description = "과제 상세 불러오는 중")
                }
            }
            if (current != null) {
                PickCard {
                    if (current.submittedFiles.isNotEmpty()) {
                        Text("내가 제출한 파일", Modifier.semantics { heading() }, color = Ink,
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        for (file in current.submittedFiles) {
                            LmsAttachmentRow(file, enabled = !handlingFile, open = {
                                handleFile("첨부파일을 열지 못했어요.") {
                                    controller.openLmsAttachment(file)?.let { archivePreview = file.name to it }
                                }
                            }, download = { downloadConfirmation = file })
                        }
                        HorizontalDivider(color = Soft)
                    }
                    LmsAssignmentComments(
                        refresh = reload + retry + commentsRevision,
                        load = { controller.loadLmsAssignmentComments(request.courseId, current.assignment.id) },
                        send = if (current.hasSubmitted) { text ->
                            controller.sendLmsAssignmentComment(request.courseId, current.assignment.id, text)
                        } else null,
                    )
                }
            }
        }
        if (handlingFile) Caption("첨부파일 준비 중…")
        fileError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
        if (submissionCompleted) Caption("학교 LMS에서 제출을 확인했어요.")
        if (current?.submissionUnconfirmed == true) {
            Caption("학교 LMS의 제출 결과를 아직 확인하지 못했어요.")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (action == LmsAssignmentAction.Upload && chooseAssignmentFile != null) {
                    TextButton(onClick = { showingSubmissionForm = true }, enabled = !loading) { Text("다시 제출…") }
                }
                Button(onClick = { retry++ }, enabled = !loading) { Text("제출 결과 확인") }
            }
        } else if (action != null) {
            Button(
                onClick = {
                    if (action == LmsAssignmentAction.Upload && chooseAssignmentFile != null) {
                        showingSubmissionForm = true
                    } else if (action == LmsAssignmentAction.Quiz && controller.classicQuizAvailable && current.assignment.quizId != null) {
                        openClassicQuiz(current.assignment.quizId)
                    } else openSubmission(current.assignment.pageRequest(request.courseId))
                },
                enabled = !loading && !failed,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Blue),
            ) {
                Text(when (action) {
                    LmsAssignmentAction.Upload -> "파일 첨부·제출"
                    LmsAssignmentAction.Submit -> "학교에서 제출"
                    LmsAssignmentAction.Quiz -> "퀴즈 응시"
                    LmsAssignmentAction.ExternalTool -> "외부 도구에서 과제 열기"
                })
            }
        }
    }
}

@Composable
private fun LmsAssignmentComments(
    refresh: Int, load: suspend () -> List<LmsAssignmentComment>, send: (suspend (String) -> LmsAssignmentCommentResult)?,
) {
    var comments by remember { mutableStateOf(emptyList<LmsAssignmentComment>()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var sendIssue by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val latestLoad by rememberUpdatedState(load)
    LaunchedEffect(refresh, retry) {
        if (sending) return@LaunchedEffect
        loading = true
        failed = false
        try {
            comments = latestLoad()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("제출 코멘트", Modifier.weight(1f).semantics { heading() }, color = Ink,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { retry++ }, enabled = !loading && !sending) { Text("새로고침") }
        }
        if (loading) LoadingSpinner(size = 18.dp, description = "제출 코멘트 불러오는 중")
        if (failed) {
            Text("제출 코멘트를 불러오지 못했어요.", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
        if (!loading && !failed && comments.isEmpty()) Caption("남겨진 코멘트가 없어요.")
        comments.forEachIndexed { index, comment ->
            if (index > 0) HorizontalDivider(color = Soft)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (comment.isMine) Tag("나")
                    else Text(comment.authorName ?: "작성자 확인 불가", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Caption(comment.postedAt ?: "작성 시각 확인 불가")
                }
                SelectionContainer {
                    Text(comment.text, color = Ink, fontSize = 14.sp, lineHeight = 21.sp)
                }
            }
        }
        if (send != null) {
            OutlinedTextField(
                value = draft, onValueChange = { draft = it }, label = { Text("코멘트 작성") },
                modifier = Modifier.fillMaxWidth(), enabled = !sending, maxLines = 5,
            )
            sendIssue?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(
                    onClick = {
                        val text = draft.trim()
                        sending = true
                        sendIssue = null
                        scope.launch {
                            try {
                                val result = send(text)
                                comments = result.comments
                                failed = false
                                if (result.confirmed) draft = ""
                                else sendIssue = "전송을 확인하지 못했어요. 코멘트 목록을 새로고침해 확인해주세요."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                sendIssue = error.userMessage()
                            } finally {
                                sending = false
                            }
                        }
                    },
                    enabled = draft.isNotBlank() && !sending && !loading,
                    colors = ButtonDefaults.buttonColors(containerColor = Blue),
                ) { Text(if (sending) "보내는 중…" else "코멘트 보내기") }
            }
        }
    }
}

@Composable
internal expect fun AssignmentBody(
    html: String, baseUrl: String, loadImage: suspend (String) -> ByteArray, openLink: (String) -> Unit,
    emptyContent: @Composable () -> Unit,
)

@Composable
internal fun AssignmentBodyText(text: AnnotatedString) {
    if (text.isNotBlank()) SelectionContainer {
        Text(text, Modifier.fillMaxWidth(), color = Ink, fontSize = 14.sp, lineHeight = 23.sp)
    }
}

@Composable
internal fun PlainAssignmentBody(html: String, emptyContent: @Composable () -> Unit) {
    val text = remember(html) {
        AnnotatedString(html.replace(Regex("(?i)<br\\s*/?>|</(?:p|div|li)>"), "\n").replace(Regex("<[^>]+>"), "").trim())
    }
    if (text.isBlank()) emptyContent() else AssignmentBodyText(text)
}
