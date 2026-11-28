package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.GradeGrid
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.courseGradesFor
import kr.ac.kongju.knupick.data.latestSemesterFirst
import kr.ac.kongju.knupick.data.parseGrades

internal data class GradeView(val id: String, val label: String, val source: String, val grid: GradeGrid)
internal data class GradeDetail(val title: String, val subtitle: String, val fields: List<Pair<String, String>>,
    val courses: GradeGrid? = null)

@Composable internal fun AcademicGradeScreen(state: AppState, onRefresh: () -> Unit) {
    val distribution = remember(state.portal.grade_distribution) { parseGrades(state.portal.grade_distribution) }
    val cumulative = remember(state.portal.cumulative_grades) { parseGrades(state.portal.cumulative_grades) }
    // Course records back both drilldowns even though they have no standalone menu.
    val courseGrid = cumulative.firstOrNull { "과목명" in it.columns }
    val views = remember(distribution, cumulative) {
        fun GradeGrid.isSemesterGrade() = "학기" in columns && "과목명" !in columns
        // Use the distribution source's richer semester fields (including ranks),
        // falling back to cumulative semester data when it is unavailable.
        val semesters = (distribution + cumulative).filter { it.isSemesterGrade() }
        val semester = semesters.firstOrNull { it.rows.isNotEmpty() } ?: semesters.firstOrNull()
        buildList {
            semester?.let { grid ->
                add(GradeView("semester", "학기별 성적", "포털 성적", grid.latestSemesterFirst().copy(title = "학기별 성적")))
            }
            cumulative.firstOrNull { it.isCategoryGrade }?.let { grid ->
                add(GradeView("category", "이수구분별 성적", "누적 성적", grid.copy(title = "이수구분별 성적")))
            }
        }
    }
    val summary = remember(state.portal.grade_distribution) {
        (state.portal.grade_distribution?.get("summary") as? JsonArray)?.mapNotNull { raw ->
            val pair = raw as? JsonArray ?: return@mapNotNull null
            val label = (pair.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            label to ((pair.getOrNull(1) as? JsonPrimitive)?.contentOrNull.orEmpty())
        }.orEmpty()
    }
    var selectedView by rememberSaveable { mutableStateOf<String?>(null) }
    val active = views.firstOrNull { it.id == selectedView } ?: views.firstOrNull()
    var detail by remember { mutableStateOf<GradeDetail?>(null) }
    val rows = active?.grid?.rows.orEmpty()

    detail?.let { selected ->
        GradeDetailsSheet(selected) { detail = null }
    }

    PortalAcademicScreen("성적", state, PortalAcademicSection.Grades, onRefresh) {
        if (summary.isNotEmpty()) item {
            GradeSummaryCard(summary) { detail = GradeDetail("전체 성적 요약", "전체 누적 성적", summary) }
        }
        if (active != null) {
            item {
                GradePicker(active.label, views.map { it.id to it.label }, Modifier.fillMaxWidth()) { selectedView = it }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Caption("${active.source} · ${active.grid.title}")
                    Spacer(Modifier.weight(1f))
                    Text("${rows.size}개", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Blue)
                }
            }
            itemsIndexed(rows) { index, row ->
                val presentation = gradeDetail(active.grid, row, index)
                GradeEntryCard(presentation, active.grid) {
                    detail = if ("과목명" in active.grid.columns) presentation else presentation.copy(
                        courses = courseGrid?.courseGradesFor(active.grid, row)
                            ?: GradeGrid("과목별 성적", emptyList(), emptyList()))
                }
            }
            if (rows.isEmpty()) item { PickCard { Caption("표시할 성적이 없습니다.") } }
        } else if (state.portal.grade_distribution == null && state.portal.cumulative_grades == null &&
            state.waitingForInitialAcademicData()) {
            item { InitialAcademicLoading("성적") }
        } else if (!schoolSyncing(state)) item { PickCard { Caption("동기화된 성적 자료가 없습니다.") } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun GradeDetailsSheet(selection: GradeDetail, dismiss: () -> Unit) {
    var selectedCourse by remember(selection) { mutableStateOf<GradeDetail?>(null) }
    val current = selectedCourse ?: selection
    val courses = selection.courses.takeIf { selectedCourse == null }
    val courseScroll = rememberLazyListState()
    val detailScroll = remember(selectedCourse) { LazyListState() }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.85f),
            state = if (courses != null) courseScroll else detailScroll,
            contentPadding = PaddingValues(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                if (selectedCourse != null && selection.courses != null) {
                    TextButton(onClick = { selectedCourse = null }) { Text("‹ 과목 목록") }
                }
                Text(current.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
                if (current.subtitle.isNotBlank()) Text(current.subtitle, color = Muted, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp))
            }
            if (courses != null) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("과목별 성적 · ${courses.rows.size}개", color = Blue, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { selectedCourse = selection.copy(courses = null) }) { Text("요약 상세") }
                    }
                }
                itemsIndexed(courses.rows) { index, row ->
                    val course = gradeDetail(courses, row, index)
                    GradeEntryCard(course, courses) { selectedCourse = course }
                }
                if (courses.rows.isEmpty()) item {
                    PickCard { Caption("해당 항목에 연결된 과목 성적이 없습니다.") }
                }
            } else {
                itemsIndexed(current.fields) { _, (label, value) ->
                    Row(Modifier.fillMaxWidth().background(Background, RoundedCornerShape(12.dp)).padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.Top) {
                        Text(label, Modifier.weight(1f), color = Muted, fontSize = 13.sp)
                        Text(value.ifBlank { "—" }, Modifier.weight(1f), color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            item { TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("닫기") } }
        }
    }
}

@Composable internal fun GradeSummaryCard(fields: List<Pair<String, String>>, onClick: () -> Unit) {
    val primary = listOf("총 취득학점", "평점평균", "환산점수").mapNotNull { label -> fields.firstOrNull { it.first == label } }
        .ifEmpty { fields.take(3) }
    Card(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "전체 성적 요약 상세 보기", onClick = onClick),
        shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Blue)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("전체 성적 요약", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("상세 보기  ›", color = Color.White.copy(alpha = .8f), fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                primary.forEach { (label, value) ->
                    Column(Modifier.weight(1f).background(Color.White.copy(alpha = .1f), RoundedCornerShape(12.dp)).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(label, fontSize = 11.sp, color = Color.White.copy(alpha = .8f))
                        Text(value.ifBlank { "—" }, fontSize = 21.sp, color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable internal fun GradePicker(value: String, options: List<Pair<String, String>>, modifier: Modifier, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)) {
            Text(value, Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Canvas(Modifier.size(12.dp)) {
                drawLine(Blue, Offset(0f, size.height * .3f), Offset(size.width / 2, size.height * .8f), 2.dp.toPx(), StrokeCap.Round)
                drawLine(Blue, Offset(size.width / 2, size.height * .8f), Offset(size.width, size.height * .3f), 2.dp.toPx(), StrokeCap.Round)
            }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 320.dp)) {
            options.forEach { (id, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { select(id); expanded = false }) }
        }
    }
}

internal val GradeGrid.isCategoryGrade: Boolean
    get() = "이수구분" in columns && "과목명" !in columns && "학기" !in columns

internal fun gradeDetail(grid: GradeGrid, row: List<String>, index: Int): GradeDetail {
    val fields = grid.columns.mapIndexed { column, label -> label to row.getOrNull(column).orEmpty() }
        .filterNot { (label, _) -> grid.isCategoryGrade && label in setOf("졸업소요", "과부족") }
    fun value(vararg labels: String) = fields.firstOrNull { it.first in labels }?.second.orEmpty()
    val term = listOf(value("년도", "연도").takeIf(String::isNotBlank)?.let { "${it}년" }.orEmpty(), value("학기"))
        .filter(String::isNotBlank).joinToString(" ")
    val course = value("과목명")
    val category = value("이수구분")
    return GradeDetail(
        title = course.ifBlank { term.ifBlank { category.ifBlank { "${grid.title} ${index + 1}" } } },
        subtitle = if (course.isNotBlank()) listOf(term, category).filter(String::isNotBlank).joinToString(" · ") else "",
        fields = fields
    )
}

@Composable internal fun GradeEntryCard(detail: GradeDetail, grid: GradeGrid, onClick: () -> Unit) {
    val labels = when {
        "과목명" in grid.columns -> listOf(listOf("등급"), listOf("학점"), listOf("평점"))
        grid.isCategoryGrade -> listOf(listOf("평점", "평균평점", "평점평균"), listOf("취득학점", "취득"))
        else -> listOf(listOf("평점", "평균평점", "평점평균"))
    }
    val metrics = labels.mapNotNull { names -> detail.fields.firstOrNull { it.first in names }?.let { names.first() to it.second } }
        .ifEmpty { detail.fields.filter { it.second.isNotBlank() }.take(3) }
    Card(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "${detail.title} 상세 보기", onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .7f))) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(detail.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    if (detail.subtitle.isNotBlank()) Text(detail.subtitle, fontSize = 11.sp, color = Muted)
                }
                Text("›", fontSize = 18.sp, color = Muted)
            }
            if ("학기" in grid.columns && "과목명" !in grid.columns) {
                SemesterGradeMetrics(detail)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    metrics.forEachIndexed { index, (label, value) ->
                        Column(Modifier.weight(1f).background(if (index == 0) Soft else Background, RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(label, fontSize = 11.sp, color = Muted)
                            Text(value.ifBlank { "—" }, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = if (index == 0) Blue else Ink)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun SemesterGradeMetrics(detail: GradeDetail) {
    fun value(vararg names: String) = detail.fields.firstOrNull { it.first in names }?.second?.takeIf(String::isNotBlank) ?: "—"
    val average = value("평균평점", "평점평균", "평점")
    val universityAverage = value("대학평균")
    val departmentAverage = value("학과평균")
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f).fillMaxHeight().background(Soft, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("성적", fontSize = 11.sp, color = Muted)
            Text(average, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Blue)
            Text("대학 $universityAverage | 학과 $departmentAverage", fontSize = 9.sp, color = Muted, maxLines = 1)
        }
        Column(Modifier.weight(1f).fillMaxHeight().background(Background, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("등수", fontSize = 11.sp, color = Muted)
            Spacer(Modifier.height(1.dp))
            Text("대학 ${value("대학등수")}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Text("학과 ${value("학과등수")}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        }
        Column(Modifier.weight(1f).fillMaxHeight().background(Background, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("백분위점수", fontSize = 11.sp, color = Muted)
            Text(value("환산점수", "백분위점수", "백분위평균점수"), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        }
    }
}
