package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.data.LmsAssignmentDetail
import kr.ac.kongju.knupick.data.LmsAssignmentDraft
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.userMessage

@Composable
internal fun LmsAssignmentSubmissionDialog(
    detail: LmsAssignmentDetail,
    chooseFile: suspend () -> PortalReportFile?,
    close: () -> Unit,
    submit: suspend (LmsAssignmentDraft, (String) -> Unit) -> LmsAssignmentDetail,
    onResult: (LmsAssignmentDetail) -> Unit,
) {
    var files by remember { mutableStateOf(emptyList<PortalReportFile>()) }
    var comment by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val busy = progress != null
    val extensions = detail.allowedExtensions

    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        properties = DialogProperties(dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
        shape = RoundedCornerShape(22.dp),
        title = { Text("과제 제출", fontWeight = FontWeight.SemiBold, color = Ink) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(detail.assignment.title, color = Ink, fontWeight = FontWeight.SemiBold)
                if (detail.submissionUnconfirmed) {
                    Caption("이전 제출이 접수되지 않은 경우에만 다시 보내주세요. 제출하기를 누르면 Canvas에서 먼저 확인합니다.")
                }
                if (extensions.isNotEmpty()) Caption("허용 파일 형식 · ${extensions.joinToString(", ")}")
                for (file in files) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium)
                        IconButton(onClick = { files = files - file }, enabled = !busy,
                            modifier = Modifier.semantics { contentDescription = "${file.name} 첨부 해제" }) {
                            PickIcon(6, Modifier.size(17.dp))
                        }
                    }
                }
                OutlinedButton(onClick = {
                    choosing = true
                    error = null
                    scope.launch {
                        try {
                            chooseFile()?.let { file ->
                                require(file.size != 0L) { "비어 있는 파일은 첨부할 수 없어요." }
                                require(extensions.isEmpty() || file.name.substringAfterLast('.', "").lowercase() in extensions) {
                                    "학교 LMS에서 허용한 파일 형식을 선택해주세요."
                                }
                                if (files.none { it.uri == file.uri }) files = files + file
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.userMessage()
                        } finally {
                            choosing = false
                        }
                    }
                }, enabled = !busy && !choosing) { Text("파일 첨부") }
                OutlinedTextField(
                    value = comment, onValueChange = { comment = it }, label = { Text("제출 코멘트 (선택)") },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, maxLines = 5,
                )
                progress?.let { message ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LoadingSpinner(size = 18.dp, description = message)
                        Caption(message)
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("취소") } },
        confirmButton = {
            Button(
                enabled = files.isNotEmpty() && !busy && !choosing,
                colors = ButtonDefaults.buttonColors(containerColor = Blue),
                onClick = {
                    val draft = LmsAssignmentDraft(files, comment.trim(), retryUnconfirmed = detail.submissionUnconfirmed)
                    progress = "제출 준비 중…"
                    error = null
                    scope.launch {
                        try {
                            onResult(submit(draft) { progress = it })
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.userMessage()
                        } finally {
                            progress = null
                        }
                    }
                },
            ) { Text("제출하기") }
        },
    )
}
