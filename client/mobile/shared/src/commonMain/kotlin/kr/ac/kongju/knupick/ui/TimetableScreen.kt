package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.TimetableTerm
import kr.ac.kongju.knupick.data.WeekTimetable
import kr.ac.kongju.knupick.data.timetableTerm
import kr.ac.kongju.knupick.data.weekTimetable
import kotlinx.datetime.LocalDate

@Composable
internal fun TimetableScreen(
    state: AppState,
    controller: AppController,
    openTask: (LmsTask, LmsCourseItemTarget?) -> Unit,
) {
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    var selectedDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val syncKind = PortalAcademicSection.Timetable.name
    val todoStage = state.lmsRefreshStages[LmsRefreshTarget.Todo]
    val lookup = state.timetableLookup
    val selectedData = if (lookup == null) state.timetable else lookup.data
    val timetable = remember(selectedData) { weekTimetable(selectedData) }
    val emptyTimetable = timetable.rows.none { row -> row.cells.any { it != null } }
    val loadingEmptyTimetable = emptyTimetable &&
        (lookup?.loading ?: state.academicContentLoading(PortalAcademicSection.Timetable))
    if (!showCalendar && lookup == null) RefreshAcademicOnOpen(controller, PortalAcademicSection.Timetable, state.profile?.student_id)

    RefreshablePage(
        refreshKey = when {
            showCalendar -> LmsRefreshTarget.Todo
            lookup != null -> lookup.term
            else -> PortalAcademicSection.Timetable
        },
        enabled = state.canRefreshSchoolData(),
        refreshing = when {
            showCalendar -> state.lmsPullRefreshBusy(LmsRefreshTarget.Todo, controller.devicePortalAvailable)
            lookup != null -> lookup.loading
            else -> state.schoolRefreshRequested(syncKind)
        },
        onRefresh = {
            when {
                showCalendar -> controller.requestPullRefresh(LmsRefreshTarget.Todo,
                    refreshing = { it.lmsPullRefreshBusy(LmsRefreshTarget.Todo, controller.devicePortalAvailable) }) {
                    controller.refreshLmsTodo(emptyList())
                }
                lookup != null -> controller.requestPullRefresh(lookup.term,
                    refreshing = { it.timetableLookup?.loading == true },
                    relevant = { it.timetableLookup?.term == lookup.term }) {
                    controller.lookupTimetable(lookup.term, refresh = true)
                }
                else -> controller.requestAcademicPullRefresh(PortalAcademicSection.Timetable)
            }
        },
        pullFromStaticContent = !showCalendar,
        loadingEmptyContent = !showCalendar && loadingEmptyTimetable,
        loadingLabel = "시간표 가져오는 중..",
        header = {
            Column {
                PageTitle(
                    "시간표", syncState = state, schoolSyncKind = syncKind.takeUnless { showCalendar || lookup != null },
                    refreshStage = todoStage.takeIf { showCalendar },
                )
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
                    listOf("주간 시간표", "캘린더").forEachIndexed { index, label ->
                        val calendarTab = index == 1
                        SegmentedButton(
                            selected = showCalendar == calendarTab,
                            onClick = { showCalendar = calendarTab },
                            shape = SegmentedButtonDefaults.itemShape(index, count = 2),
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) {
        if (showCalendar) {
            TodoCalendar(state, selectedDay, { selectedDay = it }, openTask, controller::openPortalPost)
        } else {
            WeeklyTimetable(
                state, controller, timetable, selectedData.timetableTerm(),
                showEmptyMessage = emptyTimetable && !loadingEmptyTimetable,
            )
        }
    }
}

@Composable
private fun WeeklyTimetable(
    state: AppState,
    controller: AppController,
    timetable: WeekTimetable,
    savedTerm: TimetableTerm?,
    showEmptyMessage: Boolean,
) {
    val lookup = state.timetableLookup
    val term = lookup?.term ?: savedTerm
    val hasData = if (lookup == null) state.timetable != null else lookup.data != null
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    if (pickerOpen) {
        val current = term ?: TimetableTerm.regularTermOn(LocalDate.fromEpochDays(rememberKoreanToday()))
        TimetableTermPicker(current, dismiss = { pickerOpen = false }) {
            pickerOpen = false
            controller.lookupTimetable(it)
        }
    }
    val canLookUp = controller.timetableTermLookupSupported && state.canRefreshSchoolData()
    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PickCard(modifier = Modifier.weight(1f), contentPadding = 6.dp, horizontalPadding = 0.dp) {
            CalendarPeriodHeading(
                label = term?.label ?: "학년도·학기",
                openPicker = { pickerOpen = true }.takeIf { canLookUp },
            )
            WeekCalendar(timetable, Modifier.weight(1f).fillMaxWidth())
            if (showEmptyMessage && (hasData || lookup == null)) {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    Caption(if (hasData) "이 학기에 조회된 수업이 없습니다." else "동기화된 시간표가 없습니다.")
                }
            }
        }
        lookup?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
    }
}
