package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kr.ac.kongju.knupick.data.PersonalCalendarEntry
import kr.ac.kongju.knupick.data.PersonalCalendarKind
import kr.ac.kongju.knupick.data.PersonalCalendarStore
import kr.ac.kongju.knupick.data.calendarTime
import kr.ac.kongju.knupick.data.parseCalendarTime
import kotlin.uuid.Uuid

internal val LocalPersonalCalendar = compositionLocalOf<PersonalCalendarState?> { null }

@Stable
internal class PersonalCalendarState(private val store: PersonalCalendarStore, private val owner: String) {
    private val mutex = Mutex()
    var entries by mutableStateOf(emptyList<PersonalCalendarEntry>())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var editing by mutableStateOf<PersonalCalendarEntry?>(null)
        private set

    suspend fun load() = change("개인 일정을 불러오지 못했습니다.") { store.read(owner) }

    fun add(day: Long) {
        edit(PersonalCalendarEntry(Uuid.random().toString(), day, "", PersonalCalendarKind.Event))
    }

    fun edit(entry: PersonalCalendarEntry?) {
        editing = entry
    }

    suspend fun save(entry: PersonalCalendarEntry, isNew: Boolean): Boolean =
        update("개인 일정을 저장하지 못했습니다.") { current ->
            val existing = current.firstOrNull { it.id == entry.id }
            if (isNew) {
                if (existing == null) current + entry else current
            } else {
                checkNotNull(existing)
                val updated = entry.copy(completed = entry.kind == PersonalCalendarKind.Task && existing.completed)
                current.map { if (it.id == entry.id) updated else it }
            }
        }

    suspend fun remove(entry: PersonalCalendarEntry): Boolean =
        update("개인 일정을 삭제하지 못했습니다.") { current -> current.filterNot { it.id == entry.id } }

    suspend fun setCompleted(entry: PersonalCalendarEntry, completed: Boolean): Boolean =
        update("할 일의 완료 상태를 저장하지 못했습니다.") { current ->
            current.map { if (it.id == entry.id && it.kind == PersonalCalendarKind.Task) it.copy(completed = completed) else it }
        }

    private suspend fun update(
        failureMessage: String,
        edit: (List<PersonalCalendarEntry>) -> List<PersonalCalendarEntry>,
    ): Boolean = change(failureMessage) { store.update(owner, edit) }

    private suspend fun change(failureMessage: String, run: () -> List<PersonalCalendarEntry>): Boolean = mutex.withLock {
        try {
            entries = withContext(Dispatchers.IO) { run() }
            error = null
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = failureMessage
            false
        }
    }
}

@Composable
internal fun PersonalCalendarEditor(calendar: PersonalCalendarState) {
    val entry = calendar.editing ?: return
    val isNew = entry.title.isEmpty()
    val day = LocalDate.fromEpochDays(entry.day)
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(entry.id) { mutableStateOf(entry.title) }
    var kind by rememberSaveable(entry.id) { mutableStateOf(entry.kind) }
    var time by rememberSaveable(entry.id) { mutableStateOf(entry.minuteOfDay?.calendarTime().orEmpty()) }
    var confirmingDelete by rememberSaveable(entry.id) { mutableStateOf(false) }
    var saving by remember(entry.id) { mutableStateOf(false) }
    val minuteOfDay = parseCalendarTime(time)
    val invalidTime = time.isNotBlank() && minuteOfDay == null

    if (confirmingDelete) {
        AlertDialog(
            onDismissRequest = { if (!saving) confirmingDelete = false },
            title = { Text("이 항목을 삭제할까요?") },
            text = { Text(calendar.error ?: entry.title) },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    saving = true
                    scope.launch {
                        val removed = calendar.remove(entry)
                        saving = false
                        if (removed) calendar.edit(null)
                    }
                }) { Text("삭제", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { confirmingDelete = false }) { Text("취소") } },
        )
    } else {
        AlertDialog(
            onDismissRequest = { if (!saving) calendar.edit(null) },
            title = { Text(if (isNew) "일정 추가" else "일정 수정") },
            text = {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Caption("${day.year}년 ${day.month.ordinal + 1}월 ${day.day}일")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        PersonalCalendarKind.entries.forEachIndexed { index, option ->
                            SegmentedButton(
                                selected = kind == option,
                                onClick = { kind = option },
                                enabled = !saving,
                                shape = SegmentedButtonDefaults.itemShape(index, PersonalCalendarKind.entries.size),
                                label = { Text(option.label) },
                            )
                        }
                    }
                    OutlinedTextField(
                        title, { if (it.length <= 120) title = it },
                        Modifier.fillMaxWidth(), enabled = !saving, label = { Text("제목") }, singleLine = true,
                    )
                    OutlinedTextField(
                        time, { if (it.length <= 5) time = it }, Modifier.fillMaxWidth(), enabled = !saving,
                        label = { Text("시간 (선택)") }, placeholder = { Text("HH:MM") }, singleLine = true,
                        isError = invalidTime,
                        supportingText = if (invalidTime) ({ Text("09:30처럼 입력해주세요.") }) else null,
                    )
                    calendar.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !saving && title.isNotBlank() && !invalidTime, onClick = {
                    saving = true
                    scope.launch {
                        val saved = calendar.save(entry.copy(
                            title = title.trim(), kind = kind, minuteOfDay = minuteOfDay,
                        ), isNew)
                        saving = false
                        if (saved) calendar.edit(null)
                    }
                }) { Text("저장") }
            },
            dismissButton = {
                Row {
                    if (!isNew) TextButton(enabled = !saving, onClick = { confirmingDelete = true }) {
                        Text("삭제", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(enabled = !saving, onClick = { calendar.edit(null) }) { Text("취소") }
                }
            },
        )
    }
}
