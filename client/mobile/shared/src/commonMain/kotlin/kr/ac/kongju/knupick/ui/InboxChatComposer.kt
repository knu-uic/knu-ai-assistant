package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.data.LmsInboxRecipient
import kr.ac.kongju.knupick.data.LmsSendUnconfirmed
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.userMessage

@Composable
internal fun InboxChatComposer(
    recipients: List<LmsInboxRecipient>,
    chooseFile: (suspend () -> PortalReportFile?)?,
    chooseRecipients: (() -> Unit)?,
    send: suspend (String, List<PortalReportFile>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val editor = rememberTextFieldState()
    val editorScroll = rememberScrollState()
    var files by remember { mutableStateOf(emptyList<PortalReportFile>()) }
    var choosing by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var unconfirmed by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val editable = !sending && !choosing && !unconfirmed
    val ready = editable && recipients.isNotEmpty() && editor.text.isNotBlank()

    Surface(Modifier.fillMaxWidth().imePadding(), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (files.isNotEmpty()) Column(Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState())) {
                for (file in files) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f).padding(horizontal = 6.dp), maxLines = 1,
                            style = MaterialTheme.typography.bodySmall, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { files = files - file }, enabled = editable,
                            modifier = Modifier.semantics { contentDescription = "${file.name} 첨부 제거" }) {
                            PickIcon(6, Modifier.size(16.dp))
                        }
                    }
                }
            }
            error?.let { Text(it, Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    state = editor,
                    modifier = Modifier.weight(1f).semantics { contentDescription = "쪽지 입력" },
                    placeholder = { Text("쪽지 입력", style = MaterialTheme.typography.bodyMedium) },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    enabled = editable,
                    shape = RoundedCornerShape(18.dp),
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 6),
                    scrollState = editorScroll,
                    leadingIcon = {
                        IconButton(
                            onClick = { chooseRecipients?.invoke() },
                            enabled = editable && chooseRecipients != null,
                            modifier = Modifier.semantics {
                                contentDescription = "받는 사람 선택"
                                if (recipients.isNotEmpty()) stateDescription = inboxRecipientSelectionLabel(recipients)
                            },
                        ) {
                            BadgedBox(badge = { if (recipients.isNotEmpty()) Badge { Text(recipients.size.toString()) } }) {
                                PickIcon(InboxRecipientIcon, Modifier.size(20.dp))
                            }
                        }
                    },
                    trailingIcon = chooseFile?.let { pick ->
                        {
                            IconButton(onClick = {
                                if (choosing) return@IconButton
                                choosing = true
                                error = null
                                scope.launch {
                                    try { pick()?.let { file -> if (files.none { it.uri == file.uri }) files += file } }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { error = e.userMessage() }
                                    finally {
                                        choosing = false
                                    }
                                }
                            }, enabled = editable, modifier = Modifier.semantics { contentDescription = "첨부파일 추가" }) {
                                PickIcon(InboxAttachIcon, Modifier.size(21.dp))
                            }
                        }
                    },
                )
                FilledIconButton(
                    enabled = ready,
                    onClick = {
                        if (sending) return@FilledIconButton
                        val text = editor.text.toString()
                        sending = true
                        error = null
                        scope.launch {
                            try {
                                send(text, files)
                                editor.edit { replace(0, length, "") }
                                files = emptyList()
                            } catch (e: CancellationException) { throw e }
                            catch (e: LmsSendUnconfirmed) {
                                unconfirmed = true
                                error = e.userMessage()
                            } catch (e: Exception) { error = e.userMessage() }
                            finally {
                                sending = false
                            }
                        }
                    },
                    modifier = Modifier.padding(bottom = 4.dp).semantics {
                        contentDescription = if (sending) "전송 중" else "전송"
                    },
                ) {
                    if (sending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else PickIcon(InboxSendIcon, Modifier.size(21.dp))
                }
            }
        }
    }
}
