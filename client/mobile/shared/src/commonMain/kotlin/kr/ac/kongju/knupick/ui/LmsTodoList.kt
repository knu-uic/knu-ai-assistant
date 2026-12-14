package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.LmsCourseItemKind
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.LmsTodoItem
import kr.ac.kongju.knupick.data.PersonalCalendarKind
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.courseItemKind
import kr.ac.kongju.knupick.data.courseItemTarget
import kr.ac.kongju.knupick.data.calendarTime
import kr.ac.kongju.knupick.data.koreanDayNumber
import kr.ac.kongju.knupick.data.lmsTodoItems
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

@Composable
internal fun LmsTodoList(
    state: AppState,
    controller: AppController,
    listState: LazyListState,
    selectedCourseIds: List<Int>,
    selectCourses: (List<Int>) -> Unit,
    modifier: Modifier,
    openTask: (LmsTask, LmsCourseItemTarget?) -> Unit,
) {
    val favorites = state.favoriteCourseIds
    val favoriteCourses = state.courses.filter { it.course_id in favorites }
    val favoriteIds = favoriteCourses.map { it.course_id }.toSet()
    val selected = selectedCourseIds.filter { it in favoriteIds }.takeUnless { it.size == favoriteIds.size }.orEmpty()
    var showFavorites by remember { mutableStateOf(false) }
    val visibleIds = if (selected.isEmpty()) favoriteIds else selected.toSet()
    val calendar = LocalPersonalCalendar.current
    val schoolItems = rememberLmsTodoItems(state, visibleIds).map {
        it.asTodoRow(it.openAction(state.courses, openTask, controller::openPortalPost))
    }
    val entries = (personalTodoRows(calendar, tasksOnly = true) + schoolItems).inTodoOrder()
    LaunchedEffect(favoriteIds) {
        if (selected != selectedCourseIds) selectCourses(selected)
    }

    val loadingEmpty = entries.isEmpty() && state.lmsContentLoading(LmsRefreshTarget.Todo)
    Box(modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize(), state = listState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            state.backgroundLmsIssue?.let { issue ->
                item(key = "lms_sync_issue") { Text(issue, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            calendar?.error?.let { issue ->
                item(key = "personal_calendar_error") { Text(issue, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            state.lmsRefreshErrors[LmsRefreshTarget.Todo]?.let { error ->
                item(key = "lms_todo_refresh_error") { Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            item(key = "lms_todo_filters") {
                Row(Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val all = selected.isEmpty()
                    Surface(
                        modifier = Modifier.combinedClickable(
                            role = Role.Button,
                            onLongClickLabel = "강의 즐겨찾기 설정",
                            onLongClick = { showFavorites = true },
                            onClick = { selectCourses(emptyList()) },
                        ).semantics { this.selected = all },
                        shape = RoundedCornerShape(8.dp), color = if (all) Soft else MaterialTheme.colorScheme.surface,
                        contentColor = if (all) Blue else Muted,
                        border = BorderStroke(1.dp, if (all) Blue.copy(alpha = .24f) else MaterialTheme.colorScheme.outline),
                    ) {
                        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                            Text("전체 강의", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (favoriteCourses.isNotEmpty()) VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp))
                    favoriteCourses.forEach { course ->
                        val id = course.course_id
                        FilterChip(
                            selected = id in selected,
                            onClick = {
                                val next = if (id in selected) selected - id else selected + id
                                selectCourses(if (next.size == favoriteIds.size) emptyList() else next)
                            },
                            label = { Text(course.course_name, fontSize = 12.sp, maxLines = 1) },
                        )
                    }
                }
            }
            state.lmsFavoriteError?.let { error ->
                item(key = "lms_favorite_error") { Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
            if (entries.isEmpty() && !loadingEmpty) item {
                EmptyAcademic(if (favoriteIds.isEmpty()) "전체 강의를 길게 눌러 즐겨찾는 강의를 선택하세요." else "남은 할 일이 없습니다.")
            }
            todoRows(entries)
        }
        if (loadingEmpty) LoadingStatus("할 일 가져오는 중..", Modifier.align(Alignment.Center).padding(horizontal = 24.dp))
    }
    if (showFavorites) AlertDialog(
        onDismissRequest = { showFavorites = false },
        title = { Text("강의 즐겨찾기", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            if (state.courses.isEmpty()) Caption("수강 과목이 없습니다.")
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 288.dp)) {
                items(state.courses, key = { it.course_id }) { course ->
                    val checked = course.course_id in favorites
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 44.dp)
                            .toggleable(checked, enabled = controller.devicePortalAvailable || !state.busy, role = Role.Checkbox) {
                                controller.favorite(course.course_id)
                            }.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked, onCheckedChange = null)
                        Text(course.course_name, Modifier.weight(1f), fontSize = 13.sp)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showFavorites = false }) { Text("닫기") } },
    )
}

@Composable
internal fun rememberLmsTodoItems(state: AppState, visibleIds: Set<Int> = state.favoriteCourseIds): List<LmsTodoItem> {
    var now by remember { mutableStateOf(Clock.System.now()) }
    val entries = remember(state.tasks, state.portalBoards, state.courses, visibleIds, now) {
        lmsTodoItems(state.tasks, state.portalBoards, state.courses, visibleIds, now)
    }
    val nextDeadline = entries.firstOrNull { it.deadline?.let { due -> due > now } == true }?.deadline
    val nextMidnight = Instant.fromEpochSeconds((now.koreanDayNumber() + 1) * 86_400) - 9.hours
    val nextUpdate = nextDeadline?.let { minOf(it, nextMidnight) } ?: nextMidnight
    LaunchedEffect(nextUpdate) {
        delay(nextUpdate - Clock.System.now())
        now = Clock.System.now()
    }
    return entries
}

internal data class TodoRow(
    val key: String,
    val title: String,
    val label: String,
    val subtitle: String?,
    val dateLabel: String?,
    val day: Long?,
    val daysLeft: Int?,
    val open: (() -> Unit)?,
    val submitted: Boolean? = null,
    val completed: Boolean? = null,
    val toggleCompleted: ((Boolean) -> Unit)? = null,
)

internal fun LmsTodoItem.asTodoRow(open: (() -> Unit)?): TodoRow =
    TodoRow(key, title, label, course.course_name, dateLabel, deadlineDay, daysLeft, open, submitted = submitted)

@Composable
internal fun personalTodoRows(calendar: PersonalCalendarState?, tasksOnly: Boolean): List<TodoRow> {
    if (calendar == null) return emptyList()
    val scope = rememberCoroutineScope()
    val today = rememberKoreanToday()
    return calendar.entries.asSequence()
        .filter { !tasksOnly || it.kind == PersonalCalendarKind.Task }
        .sortedWith(compareBy({ it.day }, { it.minuteOfDay ?: -1 }))
        .map { entry ->
            val isTask = entry.kind == PersonalCalendarKind.Task
            val date = LocalDate.fromEpochDays(entry.day)
            val dateAndTime = if (entry.minuteOfDay != null) "$date ${entry.minuteOfDay.calendarTime()}" else date.toString()
            TodoRow(
                key = "personal:${entry.id}", title = entry.title, label = entry.kind.label, subtitle = null,
                dateLabel = if (isTask) "마감 · $dateAndTime" else dateAndTime, day = entry.day,
                daysLeft = (entry.day - today).toInt(), open = { calendar.edit(entry) },
                completed = entry.completed.takeIf { isTask },
                toggleCompleted = if (isTask) ({ completed ->
                    scope.launch { calendar.setCompleted(entry, completed) }
                }) else null,
            )
        }.toList()
}

internal fun List<TodoRow>.inTodoOrder(): List<TodoRow> =
    sortedWith(compareBy({ it.completed == true }, { it.day ?: Long.MAX_VALUE }))

internal fun todoCategoryColor(label: String): Color = when (label) {
    "과제" -> Color(0xFF902334)
    "강의" -> Color(0xFF185A3A)
    "퀴즈" -> Color(0xFF754C08)
    "리포트" -> Color(0xFF175B64)
    PersonalCalendarKind.Task.label -> Color(0xFF583784)
    else -> Blue
}

internal fun LazyListScope.todoRows(entries: List<TodoRow>) {
    items(entries, key = { it.key }) { entry ->
        val open = entry.open
        val action = if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "열기", onClick = open)
        PickCard(action, contentPadding = 12.dp,
            containerColor = if (entry.submitted == true || entry.completed == true) Color(0xFFF3F8F5) else MaterialTheme.colorScheme.surface) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                entry.completed?.let { completed ->
                    Checkbox(completed, onCheckedChange = entry.toggleCompleted, modifier = Modifier.semantics {
                        contentDescription = "${entry.title} 완료"
                    })
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        textDecoration = TextDecoration.LineThrough.takeIf { entry.completed == true })
                    entry.subtitle?.let { Caption(it) }
                    entry.dateLabel?.let { Caption(it) }
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Tag(entry.label)
                    entry.submitted?.let { TodoSubmissionBadge(it) }
                }
            }
        }
    }
}

internal fun LmsTodoItem.openAction(
    courses: List<LmsCourse>,
    openTask: (LmsTask, LmsCourseItemTarget?) -> Unit,
    openReport: (PortalBoardTarget) -> Unit,
): (() -> Unit)? {
    report?.let { return { openReport(it) } }
    val item = task ?: return null
    val target = item.courseItemTarget(courses)
    val kind = item.courseItemKind()
    val canOpenUrl = item.url != null && (kind == null || kind == LmsCourseItemKind.Learning)
    if (target == null && !canOpenUrl) return null
    return { openTask(item, target) }
}

@Composable
private fun TodoSubmissionBadge(submitted: Boolean) {
    val (label, background, foreground) = if (submitted) {
        Triple("제출 완료", Color(0xFFE2F4EA), Color(0xFF126143))
    } else {
        Triple("미제출", Color(0xFFFFEED6), Color(0xFF824403))
    }
    Surface(shape = RoundedCornerShape(6.dp), color = background, contentColor = foreground) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold)
    }
}
