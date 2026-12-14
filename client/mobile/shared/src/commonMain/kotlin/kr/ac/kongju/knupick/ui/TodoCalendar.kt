package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.plus
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.calendarWeeks
import kr.ac.kongju.knupick.data.koreanDayNumber
import kr.ac.kongju.knupick.data.koreanWeekdays
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

@Composable
internal fun TodoCalendar(
    state: AppState,
    selectedDay: Long?,
    selectDay: (Long) -> Unit,
    openTask: (LmsTask, LmsCourseItemTarget?) -> Unit,
    openReport: (PortalBoardTarget) -> Unit,
) {
    val calendar = LocalPersonalCalendar.current
    val todayDay = rememberKoreanToday()
    val today = LocalDate.fromEpochDays(todayDay)
    val selected = LocalDate.fromEpochDays(selectedDay ?: todayDay)
    var showDay by rememberSaveable { mutableStateOf(false) }
    val schoolItems = rememberLmsTodoItems(state).map { item ->
        val open = item.openAction(state.courses, openTask, openReport)
        item.asTodoRow(open?.let { { showDay = false; it() } })
    }
    val byDay = (personalTodoRows(calendar, tasksOnly = false) + schoolItems).inTodoOrder()
        .mapNotNull { entry -> entry.day?.let { it to entry } }.groupBy({ it.first }, { it.second })
    val dayEntries = byDay[selected.toEpochDays()].orEmpty()
    val issue = state.lmsRefreshErrors[LmsRefreshTarget.Todo] ?: state.backgroundLmsIssue

    val loadingEmpty = state.lmsContentLoading(LmsRefreshTarget.Todo) && byDay.keys.none {
        val date = LocalDate.fromEpochDays(it)
        date.year == selected.year && date.month == selected.month
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "month") { TodoMonthGrid(today, selected, byDay, selectDay) { day -> selectDay(day); showDay = true } }
            issue?.let {
                item(key = "sync_issue") { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            calendar?.error?.let {
                item(key = "personal_calendar_error") { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
        }
        if (loadingEmpty) LoadingSpinner(Modifier.align(Alignment.Center), size = 32.dp)
    }
    if (showDay) {
        CalendarDaySheet(
            selected, dayEntries, { showDay = false },
            add = calendar?.let { { it.add(selected.toEpochDays()) } },
            issue = calendar?.error,
        )
    }
}

@Composable
internal fun rememberKoreanToday(): Long {
    var day by remember { mutableLongStateOf(Clock.System.now().koreanDayNumber()) }
    LaunchedEffect(day) {
        val midnight = Instant.fromEpochSeconds((day + 1) * 86_400) - 9.hours
        delay(midnight - Clock.System.now())
        day = Clock.System.now().koreanDayNumber()
    }
    return day
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarDaySheet(
    date: LocalDate,
    entries: List<TodoRow>,
    dismiss: () -> Unit,
    add: (() -> Unit)?,
    issue: String?,
) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = Background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(date.koreanDateLabel(), Modifier.weight(1f).semantics { heading() },
                fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
            if (add != null) FilledTonalButton(onClick = add) {
                PickIcon(8, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("추가")
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().fillMaxHeight(.65f),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            issue?.let {
                item(key = "personal_calendar_error") { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            if (entries.isEmpty()) item(key = "empty_day") { EmptyAcademic("이날 등록된 일정이 없습니다.") }
            todoRows(entries)
        }
    }
}

@Composable
private fun TodoMonthGrid(
    today: LocalDate,
    selected: LocalDate,
    entriesByDay: Map<Long, List<TodoRow>>,
    changeDate: (Long) -> Unit,
    openDay: (Long) -> Unit,
) {
    val month = YearMonth(selected.year, selected.month)
    val weeks = remember(month) { calendarWeeks(month) }
    var showMonthPicker by rememberSaveable { mutableStateOf(false) }
    if (showMonthPicker) {
        CalendarMonthPicker(month, dismiss = { showMonthPicker = false }) { target ->
            val day = minOf(selected.day, target.numberOfDays)
            changeDate(LocalDate(target.year, target.month, day).toEpochDays())
            showMonthPicker = false
        }
    }
    PickCard(contentPadding = 6.dp, horizontalPadding = 0.dp) {
        CalendarPeriodHeading(
            label = "${month.year}년 ${month.month.ordinal + 1}월",
            openPicker = { showMonthPicker = true },
            previousMonth = { changeDate(selected.plus(-1, DateTimeUnit.MONTH).toEpochDays()) },
            nextMonth = { changeDate(selected.plus(1, DateTimeUnit.MONTH).toEpochDays()) },
        )
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            Row(Modifier.fillMaxWidth()) {
                koreanWeekdays.forEach { day ->
                    Box(Modifier.weight(1f).height(24.dp), contentAlignment = Alignment.Center) {
                        Text(day, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Muted)
                    }
                }
            }
            weeks.forEach { week ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    week.forEach { day ->
                        val cell = Modifier.weight(1f).heightIn(min = 66.dp).fillMaxHeight()
                            .border(.5.dp, Color(0xFFF0F3F7))
                        if (day == null) Spacer(cell)
                        else CalendarDay(cell, day, day == today, day == selected, entriesByDay[day.toEpochDays()].orEmpty()) {
                            openDay(day.toEpochDays())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarDay(
    modifier: Modifier,
    date: LocalDate,
    today: Boolean,
    selected: Boolean,
    entries: List<TodoRow>,
    select: () -> Unit,
) {
    val maxVisible = 2
    Column(
        modifier
            .background(if (selected) Soft.copy(alpha = .55f) else Color.Transparent)
            .selectable(selected, role = Role.Button, onClick = select)
            .semantics {
                val dateText = (if (today) "오늘, " else "") + date.koreanDateLabel()
                val listed = entries.take(maxVisible).joinToString(". ") { entry ->
                    listOfNotNull(entry.previewCourseName(), entry.title, entry.label).joinToString(", ")
                }
                contentDescription = if (entries.isEmpty()) dateText else "$dateText, ${entries.size}건, $listed"
            }
            .padding(horizontal = 2.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            Modifier.align(Alignment.CenterHorizontally).size(20.dp).clip(CircleShape)
                .background(if (selected) Blue else Color.Transparent)
                .then(if (today && !selected) Modifier.border(1.dp, Blue, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Text("${date.day}", Modifier.clearAndSetSemantics {}, fontSize = 11.sp,
                color = if (selected) Color.White else if (today) Blue else Ink,
                fontWeight = if (selected || today) FontWeight.Bold else FontWeight.Medium)
        }
        entries.take(maxVisible).forEach { CalendarEntryPreview(it) }
        if (entries.size > maxVisible) Text(
            "+${entries.size - maxVisible}개", Modifier.padding(start = 2.dp).clearAndSetSemantics {},
            fontSize = 9.sp, lineHeight = 11.sp, color = Muted, maxLines = 1,
        )
    }
}

@Composable
private fun CalendarEntryPreview(entry: TodoRow) {
    val color = todoCategoryColor(entry.label)
    val courseName = entry.previewCourseName()
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(color, RoundedCornerShape(1.dp)))
        Column(Modifier.weight(1f)) {
            courseName?.let {
                Text(it, fontSize = 9.sp, lineHeight = 11.sp, color = color, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(entry.title, fontSize = 10.sp, lineHeight = 12.sp, color = color,
                maxLines = if (courseName == null) 2 else 1, overflow = TextOverflow.Ellipsis,
                textDecoration = TextDecoration.LineThrough.takeIf { entry.completed == true })
        }
    }
}

private fun TodoRow.previewCourseName(): String? = subtitle?.takeIf { it.isNotBlank() && it != title }

private fun LocalDate.koreanDateLabel(): String =
    "${month.ordinal + 1}월 ${day}일 ${koreanWeekdays[dayOfWeek.isoDayNumber - 1]}요일"
