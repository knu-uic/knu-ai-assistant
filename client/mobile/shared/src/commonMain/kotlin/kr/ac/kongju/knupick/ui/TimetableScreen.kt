package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.weekTimetable

@Composable
internal fun TimetableScreen(state: AppState, onRefresh: () -> Unit) {
    val syncing = schoolSyncing(state)
    val timetable = remember(state.timetable) { weekTimetable(state.timetable) }

    RefreshablePage(
        refreshing = state.schoolRefreshRequested(PortalAcademicSection.Timetable.name),
        enabled = state.canRefreshSchoolData(),
        onRefresh = onRefresh,
        pullFromStaticContent = true,
        header = {
            PageTitle("시간표", "포털에 연동된 이번 학기 주간 시간표입니다.", syncState = state,
                schoolSyncKind = PortalAcademicSection.Timetable.name) { RecentNotificationsButton() }
        },
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.devicePortalStoredAt != null) Caption("휴대폰에 저장된 학사정보")
            if (timetable.rows.isEmpty()) {
                Box(Modifier.weight(1f)) {
                    if (state.timetable == null && state.waitingForInitialAcademicData()) {
                        InitialAcademicLoading("시간표", Modifier.align(Alignment.TopCenter))
                    } else if (!syncing) EmptyAcademic("동기화된 시간표가 없습니다.")
                }
            } else {
                WeekCalendar(timetable, Modifier.weight(1f).fillMaxWidth())
            }
            Text("수업을 누르면 과목·시간·강의실을 볼 수 있어요.", color = Muted, fontSize = 11.sp, maxLines = 1)
        }
    }
}
