package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.data.*

@Composable
internal fun LmsMessageComposer(
    courses: List<LmsCourse>,
    controller: AppController,
    chooseFile: (suspend () -> PortalReportFile?)?,
    close: () -> Unit,
    sent: (List<Long>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var course by remember { mutableStateOf<LmsCourse?>(null) }
    var courseMenu by remember { mutableStateOf(false) }
    var recipients by remember { mutableStateOf<List<LmsInboxRecipient>>(emptyList()) }
    var pickingRecipients by remember { mutableStateOf(false) }
    var sendIndividually by remember { mutableStateOf(false) }
    var subject by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var files by remember { mutableStateOf<List<PortalReportFile>>(emptyList()) }
    var sending by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var unconfirmed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val editable = !sending && !choosing && !unconfirmed
    val ready = editable && recipients.isNotEmpty() && course != null && subject.isNotBlank() && body.isNotBlank()
    val multipleRecipients = recipients.size > 1
    val colors = MaterialTheme.colorScheme
    val fieldShape = RoundedCornerShape(12.dp)

    val selectedCourse = course
    if (pickingRecipients && selectedCourse != null) {
        InboxRecipientPicker(
            selectedCourse.course_id, selectedCourse.course_name, recipients, controller::loadLmsCourseRecipients,
            close = { pickingRecipients = false }, applySelection = {
                recipients = it
                pickingRecipients = false
            },
        )
    }

    AlertDialog(
        onDismissRequest = { if (!sending && !choosing) close() },
        containerColor = colors.surface,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(22.dp),
        title = { InboxDialogTitle("새 쪽지", LmsInboxIcon) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = fieldShape,
                    color = colors.background,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Column {
                        Box {
                            InboxComposerChoice(
                                12, "과목",
                                course?.course_name ?: if (courses.isEmpty()) "수강 과목 없음" else "과목 선택",
                                enabled = editable && courses.isNotEmpty(),
                                onClick = { courseMenu = true },
                            )
                            DropdownMenu(
                                expanded = courseMenu, onDismissRequest = { courseMenu = false },
                                modifier = Modifier.widthIn(min = 240.dp).heightIn(max = 360.dp),
                                shape = fieldShape, containerColor = colors.surface,
                            ) {
                                for (option in courses) DropdownMenuItem(
                                    text = { Text(option.course_name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                    onClick = {
                                        if (course?.course_id != option.course_id) recipients = emptyList()
                                        course = option
                                        courseMenu = false
                                    },
                                )
                            }
                        }
                        HorizontalDivider(Modifier.padding(start = 44.dp, end = 12.dp), color = colors.outlineVariant)
                        InboxComposerChoice(
                            InboxRecipientIcon, "받는 사람",
                            if (recipients.isEmpty()) "받는 사람 선택" else inboxRecipientNames(recipients),
                            enabled = editable && course != null,
                            onClick = { pickingRecipients = true },
                        )
                    }
                }
                val individual = sendIndividually && multipleRecipients
                val canSelectIndividual = editable && multipleRecipients
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = fieldShape,
                    color = if (individual) colors.primaryContainer else colors.surface,
                    border = BorderStroke(1.dp, if (individual) colors.primary.copy(alpha = 0.32f) else colors.outlineVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .toggleable(individual, enabled = canSelectIndividual, role = Role.Checkbox) { sendIndividually = it }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(individual, onCheckedChange = null, enabled = canSelectIndividual)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("개별 메시지로 보내기", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                                color = if (canSelectIndividual) colors.onSurface else Muted)
                            Text("받는 사람마다 1:1로 전달돼요.", color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                OutlinedTextField(subject, { if (it.length <= 255) subject = it }, Modifier.fillMaxWidth(),
                    label = { Text("제목") }, enabled = editable, singleLine = true, shape = fieldShape)
                OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth(),
                    label = { Text("내용") }, enabled = editable, minLines = 3, maxLines = 6, shape = fieldShape)
                for (file in files) Surface(
                    modifier = Modifier.fillMaxWidth(), shape = fieldShape, color = colors.background,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Row(
                        Modifier.padding(start = 12.dp, end = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PickIcon(InboxAttachIcon, Modifier.size(18.dp))
                        Text(file.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { files = files - file }, enabled = editable,
                            modifier = Modifier.semantics { contentDescription = "${file.name} 첨부 제거" }) {
                            PickIcon(6, Modifier.size(16.dp))
                        }
                    }
                }
                if (chooseFile != null) TextButton(onClick = {
                    choosing = true
                    scope.launch {
                        try {
                            error = null
                            chooseFile()?.let { selected -> if (files.none { it.uri == selected.uri }) files += selected }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.userMessage() }
                        finally { choosing = false }
                    }
                }, enabled = editable, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    PickIcon(InboxAttachIcon, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("첨부파일 추가")
                }
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(enabled = ready, shape = fieldShape, onClick = {
                if (sending) return@Button
                val draft = LmsInboxDraft(
                    conversationId = null,
                    courseId = course?.course_id,
                    recipients = recipients,
                    subject = subject.trim(),
                    body = body,
                    files = files,
                    sendIndividually = sendIndividually && multipleRecipients,
                )
                sending = true
                error = null
                scope.launch {
                    try { sent(controller.sendLmsMessage(draft)) }
                    catch (e: CancellationException) { throw e }
                    catch (e: LmsSendUnconfirmed) {
                        unconfirmed = true
                        error = e.userMessage()
                    } catch (e: Exception) { error = e.userMessage() }
                    finally { sending = false }
                }
            }) {
                if (!sending) {
                    PickIcon(InboxSendIcon, Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (sending) "보내는 중…" else "보내기")
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !sending && !choosing) { Text("닫기") } },
    )
}

@Composable
private fun InboxComposerChoice(icon: Int, label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), color = colors.background) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides (if (enabled) colors.primary else Muted)) {
                PickIcon(icon, Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = Muted)
                Text(value, style = MaterialTheme.typography.bodyMedium, color = if (enabled) colors.onSurface else Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            PickIcon(9, Modifier.size(16.dp))
        }
    }
}
