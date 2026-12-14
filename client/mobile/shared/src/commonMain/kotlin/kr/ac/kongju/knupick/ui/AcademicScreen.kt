package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.CreditRow
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.parseCredits

@Composable internal fun RefreshAcademicOnOpen(controller: AppController, section: PortalAcademicSection, studentId: String?) {
    if (studentId == null) return
    DisposableEffect(controller, section, studentId) {
        controller.setAcademicScreenVisible(section, true)
        onDispose { controller.setAcademicScreenVisible(section, false) }
    }
}

internal fun AppController.requestAcademicPullRefresh(section: PortalAcademicSection): Boolean =
    requestPullRefresh(section, refreshing = { it.schoolRefreshRequested(section.name) }) { refreshAcademic(section) }

@Composable internal fun AcademicCreditScreen(state: AppState, onRefresh: () -> Boolean) {
    val credits = remember(state.portal.graduation_credits) { parseCredits(state.portal.graduation_credits) }
    val graduationCredits = credits.firstOrNull { it.label == "졸업학점계" }
    val creditGroups = credits.filterNot { it.label == "졸업학점계" }.groupBy { credit ->
        when (credit.label.substringBefore(" · ")) {
            "교양" -> "교양"
            "전공" -> "전공"
            else -> "기타"
        }
    }

    val loadingEmpty = credits.isEmpty() && state.academicContentLoading(PortalAcademicSection.Credits)
    PortalAcademicScreen("취득학점", state, PortalAcademicSection.Credits, onRefresh, loadingEmpty, "취득학점 가져오는 중..") {
        graduationCredits?.let { credit -> item { GraduationCreditCard(credit) } }
        listOf("교양", "전공", "기타").forEach { group ->
            val groupRows = creditGroups[group].orEmpty()
            if (groupRows.isNotEmpty()) item(key = "credit-group-$group") { CreditGroupCard(group, groupRows) }
        }
        if (credits.isNotEmpty()) {
            item { Caption("부족학점은 기준학점에서 취득학점을 뺀 참고값입니다. 최종 졸업 충족 여부는 학교 포털과 담당 부서에서 확인하세요.") }
        } else if (!loadingEmpty) {
            item { EmptyAcademic("동기화된 학점 자료가 없습니다.") }
        }
    }
}

@Composable internal fun PortalAcademicScreen(
    title: String,
    state: AppState,
    section: PortalAcademicSection,
    onRefresh: () -> Boolean,
    loadingEmpty: Boolean,
    loadingLabel: String = "불러오는 중..",
    content: LazyListScope.() -> Unit,
) {
    RefreshablePage(
        refreshKey = section,
        enabled = state.canRefreshSchoolData(),
        refreshing = state.schoolRefreshRequested(section.name),
        onRefresh = onRefresh,
        loadingEmptyContent = loadingEmpty,
        loadingLabel = loadingLabel,
        header = { PageTitle(title, syncState = state, schoolSyncKind = section.name) },
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable internal fun CreditProgress(credit: CreditRow, color: Color = Blue) {
    credit.progress?.let { progress ->
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(),
            color = color, trackColor = color.copy(alpha = .12f))
    }
}

@Composable internal fun GraduationCreditCard(credit: CreditRow) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Blue)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("졸업학점계", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                credit.progress?.let {
                    Text("${(it * 100).toInt()}% 달성", color = Color.White.copy(alpha = .8f), fontSize = 12.sp)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("기준" to credit.standard, "취득" to credit.taken, "부족" to credit.deficit).forEach { (label, value) ->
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

@Composable internal fun CreditGroupCard(title: String, credits: List<CreditRow>) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(200))
    val accent = when (title) {
        "교양" -> Blue
        "전공" -> Color(0xFF147D75)
        else -> Color(0xFF56678C)
    }
    val tint = when (title) {
        "교양" -> Soft
        "전공" -> Color(0xFFEAF7F3)
        else -> Color(0xFFF0F2F8)
    }
    val total = credits.firstOrNull { it.label == "$title · 계" }
    val details = credits.filterNot { it === total }
    // Other categories can overlap (e.g. collage credits). Count fulfilled requirements
    // instead of inventing an additive credit total not supplied by the school.
    val requirements = details.filter { it.progress != null }
    val fulfilled = requirements.count { it.deficit == "0" }
    val progress = if (total != null) total.progress else requirements.takeIf { it.isNotEmpty() }
        ?.let { fulfilled.toFloat() / it.size }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = .18f)),
        colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Row(Modifier.fillMaxWidth().background(tint)
            .semantics { stateDescription = if (expanded) "펼쳐짐" else "접힘" }
            .clickable(role = Role.Button, onClickLabel = if (expanded) "$title 세부 항목 접기" else "$title 세부 항목 펼치기") {
                expanded = !expanded
            }.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.background(accent, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when {
                    total != null -> "합계 ${total.taken} / ${total.standard}학점"
                    requirements.isNotEmpty() -> "기준 항목 $fulfilled / ${requirements.size} 충족"
                    else -> "별도 이수 기준 없음"
                }, color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                LinearProgressIndicator(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = accent, trackColor = accent.copy(alpha = .12f))
            }
            Box(Modifier.size(32.dp).background(Color.White.copy(alpha = .8f), CircleShape), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(16.dp).graphicsLayer { rotationZ = rotation }) {
                    val stroke = 2.dp.toPx()
                    drawLine(accent, Offset(size.width * .2f, size.height * .35f), Offset(size.width * .5f, size.height * .65f), stroke, StrokeCap.Round)
                    drawLine(accent, Offset(size.width * .5f, size.height * .65f), Offset(size.width * .8f, size.height * .35f), stroke, StrokeCap.Round)
                }
            }
        }
        AnimatedVisibility(expanded, enter = expandVertically(tween(220)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(220)) + fadeOut(tween(120))) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                details.forEach { credit ->
                    Column(Modifier.fillMaxWidth().background(Background, RoundedCornerShape(12.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val label = if (title == "기타") credit.label else credit.label.removePrefix("$title · ")
                        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Ink)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Caption("기준 ${credit.standard}")
                            Caption("취득 ${credit.taken}")
                            Text("부족 ${credit.deficit}", fontSize = 12.sp,
                                color = if (credit.deficit != "0" && credit.deficit != "-") MaterialTheme.colorScheme.error else Muted)
                        }
                        CreditProgress(credit, accent)
                    }
                }
            }
        }
    }
}
@Composable internal fun EmptyAcademic(text: String) { PickCard { Caption(text) } }
