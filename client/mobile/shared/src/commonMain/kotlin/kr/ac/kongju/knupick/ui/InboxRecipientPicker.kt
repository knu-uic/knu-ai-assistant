package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kr.ac.kongju.knupick.data.LmsCourseRecipientPage
import kr.ac.kongju.knupick.data.LmsInboxRecipient
import kr.ac.kongju.knupick.data.LmsRecipientRole
import kr.ac.kongju.knupick.data.userMessage

private enum class InboxRecipientGroup(val label: String, val role: LmsRecipientRole? = null) {
    Conversation("대화 상대"), Teachers("교수", LmsRecipientRole.Teachers), Students("학생", LmsRecipientRole.Students),
}

@Composable
internal fun InboxRecipientPicker(
    courseId: Int?,
    courseName: String?,
    selected: List<LmsInboxRecipient>,
    load: suspend (Int, LmsRecipientRole, String, String?) -> LmsCourseRecipientPage,
    close: () -> Unit,
    applySelection: (List<LmsInboxRecipient>) -> Unit,
    participants: List<LmsInboxRecipient> = emptyList(),
    requireSelection: Boolean = false,
) {
    val knownParticipants = (participants + selected).distinctBy { it.id }
    var group by remember(courseId) { mutableStateOf(
        if (courseId == null || participants.isNotEmpty()) InboxRecipientGroup.Conversation else InboxRecipientGroup.Teachers,
    ) }
    var picked by remember(courseId) { mutableStateOf(selected.distinctBy { it.id }) }
    var query by remember(courseId) { mutableStateOf("") }
    val role = group.role
    val search = query.trim()
    var entries by remember(courseId, role, search) { mutableStateOf<List<LmsInboxRecipient>>(emptyList()) }
    var requestedPage by remember(courseId, role, search) { mutableStateOf<String?>(null) }
    var nextPage by remember(courseId, role, search) { mutableStateOf<String?>(null) }
    var loading by remember(courseId, role, search) { mutableStateOf(role != null) }
    var issue by remember(courseId, role, search) { mutableStateOf<String?>(null) }
    var retry by remember(courseId, role, search) { mutableIntStateOf(0) }
    val visited = remember(courseId, role, search) { mutableSetOf<String?>() }
    LaunchedEffect(courseId, role, search, requestedPage, retry) {
        if (courseId == null || role == null) return@LaunchedEffect
        val cursor = requestedPage
        loading = true
        issue = null
        try {
            if (cursor == null && search.isNotEmpty() && retry == 0) delay(250)
            val page = load(courseId, role, search, cursor)
            visited += cursor
            entries = (entries + page.entries).distinctBy { it.id }
            nextPage = page.nextPage?.takeUnless { it in visited }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = e.userMessage() }
        finally { loading = false }
    }
    val visible = if (role == null) knownParticipants else entries
    val pickedIds = picked.mapTo(mutableSetOf()) { it.id }
    val colors = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = close,
        containerColor = colors.surface,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(22.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("받는 사람 선택", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface)
                if (!courseName.isNullOrBlank()) Text(courseName, style = MaterialTheme.typography.bodySmall, color = Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (courseId != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in InboxRecipientGroup.entries) {
                        if (option != InboxRecipientGroup.Conversation || participants.isNotEmpty()) FilterChip(
                            selected = group == option, onClick = { group = option },
                            label = { Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }, modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (role != null) OutlinedTextField(query, { query = it.take(100) }, Modifier.fillMaxWidth(),
                    label = { Text("이름 검색") }, singleLine = true)
                when {
                    visible.isEmpty() && issue != null -> {
                        Text(issue.orEmpty(), color = colors.error)
                        TextButton(onClick = { loading = true; retry++ }) { Text("다시 시도") }
                    }
                    visible.isEmpty() && loading -> Box(
                        Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center,
                    ) {
                        LoadingSpinner(description = "받는 사람 목록 불러오는 중")
                    }
                    visible.isEmpty() && nextPage == null -> Text(
                        if (search.isNotEmpty() && role != null) "검색 결과가 없어요." else "선택할 수 있는 사람이 없어요.",
                        color = Muted)
                    else -> key(group, search) {
                        val footer: (@Composable () -> Unit)? = if (role != null && (loading || issue != null || nextPage != null)) {
                            {
                                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    issue?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                                    TextButton(
                                        enabled = !loading,
                                        onClick = {
                                            loading = true
                                            if (issue != null) retry++ else requestedPage = nextPage
                                        },
                                    ) {
                                        Text(when {
                                            loading -> "불러오는 중…"
                                            issue != null -> "다시 시도"
                                            else -> "더 보기"
                                        })
                                    }
                                }
                            }
                        } else null
                        InboxRecipientList(visible, Modifier.heightIn(max = 264.dp), pickedIds, footer) { person, select ->
                            picked = if (select) (picked + person).distinctBy { it.id } else picked.filterNot { it.id == person.id }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("취소") } },
        confirmButton = {
            Button(
                onClick = { applySelection(picked) },
                enabled = !requireSelection || picked.isNotEmpty(),
            ) {
                Text(if (picked.isEmpty()) "선택 완료" else "${picked.size}명 선택 완료")
            }
        },
    )
}

@Composable
private fun InboxRecipientList(
    recipients: List<LmsInboxRecipient>,
    modifier: Modifier,
    selectedIds: Set<Long> = emptySet(),
    footer: (@Composable () -> Unit)? = null,
    toggle: ((LmsInboxRecipient, Boolean) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        color = colors.surface,
    ) {
        LazyColumn(Modifier.fillMaxWidth()) {
            itemsIndexed(recipients, key = { _, person -> person.id }) { index, person ->
                if (index > 0) HorizontalDivider(Modifier.padding(start = 56.dp, end = 12.dp), color = colors.outlineVariant)
                val checked = person.id in selectedIds
                val selection = if (toggle == null) Modifier else Modifier.toggleable(checked, role = Role.Checkbox) {
                    toggle(person, it)
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).then(selection)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        modifier = Modifier.size(32.dp), shape = CircleShape,
                        color = if (checked) colors.primaryContainer else colors.surfaceVariant,
                        contentColor = if (checked) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    ) {
                        Box(contentAlignment = Alignment.Center) { PickIcon(InboxRecipientIcon, Modifier.size(16.dp)) }
                    }
                    Text(person.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (toggle != null) Checkbox(checked = checked, onCheckedChange = null)
                }
            }
            if (footer != null) item("recipient-footer") { footer() }
        }
    }
}

internal fun inboxRecipientSelectionLabel(recipients: List<LmsInboxRecipient>): String {
    if (recipients.isEmpty()) return "받는 사람 선택"
    return "받는 사람  ${inboxRecipientNames(recipients)}"
}

internal fun inboxRecipientNames(recipients: List<LmsInboxRecipient>): String {
    val names = recipients.take(2).joinToString(", ") { it.name.substringBefore('(').trim().ifBlank { it.name } }
    val remaining = recipients.size - 2
    return names + if (remaining > 0) " 외 ${remaining}명" else ""
}
