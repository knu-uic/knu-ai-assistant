package kr.ac.kongju.knupick.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.*
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private val LearningCompleteColor = Color(0xFF126143)
private val LearningIncompleteColor = Color(0xFF824403)

internal enum class LmsCourseSection(val title: String) {
    Announcements("과목 공지"), PortalBoards("포털 게시판"), Weekly("주차별 학습"), Assignments("과제 및 평가"),
}

internal fun LazyListScope.lmsCourseList(state: AppState, controller: AppController, course: LmsCourse?,
    content: LmsCourseContent?, expanded: List<String>, select: (LmsCourse) -> Unit,
    section: LmsCourseSection, focusedItemId: Long?,
    toggle: (String) -> Unit, open: (LmsPageRequest) -> Unit, openItem: (String, LmsPageRequest) -> Unit,
    openInvitations: (() -> Unit)? = null) {
    if (course == null) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("수강 과목", Modifier.weight(1f), fontSize = 17.sp, color = Ink, fontWeight = FontWeight.Bold)
                if (openInvitations != null) {
                    TextButton(onClick = openInvitations, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        val invitations = state.lmsInvitations
                        Text(if (invitations.loaded) "초대(${invitations.items.size})" else "초대", color = Blue, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        state.lmsFavoriteError?.let { error ->
            item(key = "lms_favorite_error") {
                Text(error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }
        if (state.courses.isEmpty() && !state.lmsContentLoading(LmsRefreshTarget.Courses)) item { PickCard { Caption("LMS를 동기화하면 수강 과목이 표시됩니다.") } }
        val favoriteIds = state.favoriteCourseIds
        val (favorites, otherCourses) = state.courses.partition { it.course_id in favoriteIds }
        items(favorites + otherCourses, key = { "course_${it.course_id}" }) { item ->
            val favorite = item.course_id in favoriteIds
            PickCard(Modifier.animateItem().clickable { select(item) }, contentPadding = 16.dp,
                containerColor = if (favorite) Color.White else Color(0xFFF2F4F6)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(42.dp).background(Soft, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { PickIcon(10) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.course_name, fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Caption("강의·과제 보기")
                    }
                    TextButton(onClick = { controller.favorite(item.course_id) }, enabled = controller.devicePortalAvailable || !state.busy,
                        modifier = Modifier.semantics {
                            contentDescription = "${item.course_name} 즐겨찾기"
                            stateDescription = if (favorite) "선택됨" else "선택 안 됨"
                        }) {
                        Text(if (favorite) "★" else "☆", color = if (favorite) Blue else Muted, fontSize = 21.sp)
                    }
                }
            }
        }
        return
    }
    if (section == LmsCourseSection.Announcements) {
        lmsCourseAnnouncementList(state, controller, course, focusedItemId, open, openItem)
        return
    }
    if (section == LmsCourseSection.Assignments) {
        lmsAssignmentList(
            state.lmsAssignmentGroups[course.course_id],
            LmsRefreshTarget.Assignments(course.course_id) in state.lmsRefreshStages,
            state.lmsRefreshErrors[LmsRefreshTarget.Assignments(course.course_id)],
            focusedItemId,
            { controller.loadLmsAssignments(course.course_id, refresh = true) },
        ) { assignment -> openItem(assignment.title, assignment.pageRequest(course.course_id)) }
        return
    }
    val target = LmsRefreshTarget.Weekly(course.course_id)
    val loading = target in state.lmsRefreshStages
    state.lmsRefreshErrors[target]?.takeUnless { loading }?.let { error -> item {
        PickCard {
            Text(error, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { controller.loadLmsCourse(course.course_id, refresh = true) }) { Text("다시 시도") }
                TextButton(onClick = { open(LmsPageRequest(course.course_id, "https://knulms.kongju.ac.kr/courses/${course.course_id}/modules", "학교 강의실")) }) { Text("학교 강의실 열기") }
            }
        }
    } }
    if (content != null && content.modules.isEmpty() && !loading) item {
        PickCard { Caption("등록된 주차별 학습 항목이 없습니다.")
            TextButton(onClick = { open(LmsPageRequest(course.course_id, "https://knulms.kongju.ac.kr/courses/${course.course_id}/modules", "학교 강의실")) }) { Text("학교 강의실 열기") } }
    }
    content?.modules?.let(::weeklyModulesForDisplay)?.forEach { module ->
        item(key = "module_${course.course_id}_${module.id}") {
            val isExpanded = module.id in expanded
            PickCard(contentPadding = 14.dp, horizontalPadding = 8.dp) {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(role = Role.Button, onClickLabel = if (isExpanded) "주차 접기" else "주차 펼치기") {
                            toggle(module.id)
                        }
                        .semantics { stateDescription = if (isExpanded) "펼쳐짐" else "접힘" },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(module.title, Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Ink, fontSize = 15.sp)
                    if (module.locked) Tag("잠김")
                    val unknown = module.items.isNotEmpty() && module.items.all { it.completed == null }
                    val complete = if (unknown) null else module.items.count { it.completed == true }
                    val total = if (unknown) null else module.items.count { it.completed != null }
                    LearningProgressBattery(complete, total)
                    CompositionLocalProvider(LocalContentColor provides Muted) {
                        PickIcon(9, Modifier.size(20.dp).rotate(if (isExpanded) 180f else 0f))
                    }
                }
                if (isExpanded) {
                    if (module.items.isEmpty()) Caption("등록된 학습 항목이 없습니다.")
                    module.items.forEach { item ->
                        HorizontalDivider(color = Soft)
                        LearningItemRow(item) {
                            item.pageRequest(course.course_id)?.let { openItem(module.title, it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LmsCourseInvitationsDialog(
    state: LmsInvitations,
    reload: () -> Unit,
    respond: (LmsCourseInvitation, LmsInvitationDecision) -> Unit,
    onDismiss: () -> Unit,
) {
    val available = !state.loading && state.respondingTo == null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("강의 초대") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.loading && state.items.isEmpty()) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 88.dp), contentAlignment = Alignment.Center) {
                        LoadingStatus("강의 초대 가져오는 중..", fontSize = 13.sp)
                    }
                } else if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = reload, enabled = available) { Text("다시 확인") }
                }
                if (state.loaded && state.items.isEmpty() && state.error == null) Caption("대기 중인 강의 초대가 없습니다.")
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(state.items, key = { it.enrollmentId }) { invitation ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(invitation.course.course_name, color = Ink, fontWeight = FontWeight.SemiBold)
                            invitation.course.term?.let { Caption(it) }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                if (state.respondingTo == invitation.enrollmentId) {
                                    LoadingSpinner(size = 16.dp, description = "초대 처리 중")
                                }
                                TextButton(onClick = { respond(invitation, LmsInvitationDecision.Reject) }, enabled = available,
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                    Text("거절")
                                }
                                TextButton(onClick = { respond(invitation, LmsInvitationDecision.Accept) }, enabled = available) {
                                    Text("수락")
                                }
                            }
                            HorizontalDivider(color = Soft)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("닫기") } },
    )
}

@Composable
private fun LearningProgressBattery(complete: Int?, total: Int?) {
    val hasItems = complete != null && total != null && total > 0
    val progress = if (hasItems) (complete.toFloat() / total).coerceIn(0f, 1f) else 0f
    val animatedProgress by animateFloatAsState(progress, tween(280), label = "module_progress")
    val isFull = hasItems && complete == total
    val isIncomplete = hasItems && complete < total
    val borderColor = when {
        isFull -> Color(0xFF8DB7EA)
        isIncomplete -> Color(0xFFE7A2AA)
        else -> Color(0xFFD5DDE7)
    }
    val bodyBackground = when {
        isFull -> Color(0xFFF3F8FF)
        isIncomplete -> Color(0xFFFFF7F8)
        else -> Color(0xFFF6F8FB)
    }
    val fillColors = when {
        isFull -> listOf(Color(0xFFCDE3FD), Color(0xFFB3D3FA))
        isIncomplete -> listOf(Color(0xFFFCD6DA), Color(0xFFF7BFC6))
        else -> listOf(Color.Transparent, Color.Transparent)
    }
    val textColor = when {
        isFull -> Color(0xFF134B8E)
        isIncomplete -> Color(0xFFB42334)
        else -> Muted
    }
    val bodyShape = RoundedCornerShape(6.5.dp)
    val trackShape = RoundedCornerShape(4.5.dp)
    val description = if (complete == null || total == null) "완료·미완료 상태 미확인"
    else "완료 ${complete}개, 미완료 ${total - complete}개"

    Row(
        Modifier.clearAndSetSemantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.5.dp),
    ) {
        Box(
            Modifier
                .height(20.dp)
                .clip(bodyShape)
                .background(bodyBackground)
                .border(1.dp, borderColor, bodyShape)
                .padding(2.dp),
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .defaultMinSize(minWidth = 42.dp)
                    .clip(trackShape)
                    .drawBehind {
                        if (animatedProgress > 0.005f) {
                            drawRoundRect(
                                brush = Brush.horizontalGradient(fillColors, startX = 0f, endX = size.width * animatedProgress),
                                size = Size(size.width * animatedProgress, size.height),
                                cornerRadius = CornerRadius(4.5.dp.toPx()),
                            )
                        }
                    }
                    .padding(horizontal = 5.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    buildAnnotatedString {
                        if (complete != null && total != null) {
                            withStyle(SpanStyle(color = textColor, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold)) {
                                append(complete.toString())
                            }
                            withStyle(SpanStyle(color = textColor.copy(alpha = .74f), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)) {
                                append("/$total")
                            }
                        } else {
                            withStyle(SpanStyle(color = textColor, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)) {
                                append("—")
                            }
                        }
                    },
                    softWrap = false,
                    maxLines = 1,
                    style = LocalTextStyle.current.copy(
                        fontFeatureSettings = "tnum",
                        lineHeight = 11.sp,
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both,
                        ),
                    ),
                )
            }
        }
        Box(
            Modifier
                .width(1.8.dp)
                .height(6.dp)
                .background(borderColor, RoundedCornerShape(topEnd = 1.8.dp, bottomEnd = 1.8.dp)),
        )
    }
}

@Composable
internal fun LmsCourseHeading(
    name: String,
    section: LmsCourseSection,
    selectSection: (LmsCourseSection) -> Unit,
    modifier: Modifier = Modifier,
    showPortalBoards: Boolean = false,
) {
    Column(modifier.fillMaxWidth()) {
        Text(name, fontWeight = FontWeight.Bold, color = Ink, fontSize = 20.sp, lineHeight = 28.sp)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp).selectableGroup()) {
            LmsCourseSection.entries.filter { it != LmsCourseSection.PortalBoards || showPortalBoards }.forEach { tab ->
                val isAnnouncements = tab == LmsCourseSection.Announcements
                Column(if (isAnnouncements) Modifier.width(if (showPortalBoards) 48.dp else 54.dp) else Modifier.weight(1f)) {
                    Tab(
                        selected = section == tab,
                        onClick = { selectSection(tab) },
                        modifier = Modifier.fillMaxWidth(),
                        selectedContentColor = Blue,
                        unselectedContentColor = Muted,
                    ) {
                        Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                            if (isAnnouncements) {
                                PickIcon(20, Modifier.size(21.dp).semantics { contentDescription = tab.title })
                            } else {
                                Text(tab.title, fontSize = if (showPortalBoards) 12.sp else 14.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    HorizontalDivider(thickness = 2.dp, color = if (section == tab) Blue else Soft)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LearningItemRow(item: LmsLearningItem, open: () -> Unit) {
    val action = if (item.url != null && !item.locked) {
        Modifier.clickable(
            role = Role.Button,
            onClickLabel = if (item.kind == "video") "강의 시청" else "학습 항목 열기",
            onClick = open,
        )
    } else Modifier
    Row(Modifier.fillMaxWidth().then(action)
        .padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(34.dp).background(Soft, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            if (item.kind == "video") PickIcon(16, Modifier.size(18.dp)) else PickIcon(1, Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(item.title, color = if (item.locked) Muted else Ink, fontSize = 14.sp, lineHeight = 21.sp,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            val attendance = when (item.attendance) {
                "attendance" -> "출석" to Blue
                "late" -> "지각" to Color(0xFF824403)
                "absent" -> "결석" to MaterialTheme.colorScheme.error
                else -> null
            }
            val kind = when (item.kind) {
                "assignment" -> "과제"
                "quiz" -> "퀴즈"
                "file" -> "파일"
                else -> null
            }
            if (kind != null || attendance != null || item.dueAt != null || item.locked || item.progressPercent != null) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    kind?.let { Text(it, fontSize = 11.sp, lineHeight = 14.sp, color = Muted) }
                    attendance?.let { (label, tint) ->
                        Text(label, color = tint, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    item.dueAt?.let { LearningDeadline(it, showSeparator = attendance != null || kind != null) }
                    item.progressPercent?.let { Text("시청 $it%", fontSize = 11.sp, lineHeight = 14.sp, color = Muted) }
                    if (item.locked) Text("잠김", fontSize = 11.sp, lineHeight = 14.sp, color = Muted)
                }
            }
        }
        item.completed?.let { completed ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (completed) Color(0xFFE2F4EA) else Color(0xFFFFEED6),
                contentColor = if (completed) LearningCompleteColor else LearningIncompleteColor,
            ) {
                Text(
                    if (completed) "완료" else "미완료",
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun LearningDeadline(due: String, showSeparator: Boolean) {
    val dateOnly = due.length == 10
    val instant = remember(due) {
        runCatching { Instant.parse(if (dateOnly) "${due}T00:00:00+09:00" else due) }.getOrNull()
    }
    val deadline = if (dateOnly) instant?.plus(1.days) else instant
    val now by key(deadline) {
        produceState(Clock.System.now()) {
            val end = deadline ?: return@produceState
            while (true) {
                val current = Clock.System.now()
                value = current
                val nextMidnight = Instant.fromEpochSeconds((current.koreanDayNumber() + 1) * 86_400) - 9.hours
                val nextChange = if (current < end) minOf(end, nextMidnight) else nextMidnight
                delay(nextChange - current)
            }
        }
    }
    val date = instant?.plus(9.hours)?.toString()?.take(10) ?: due.take(10)
    val label = instant?.let {
        val daysLeft = it.koreanDayNumber() - now.koreanDayNumber()
        when {
            daysLeft > 0 -> "$date (D-$daysLeft)"
            daysLeft < 0 -> "$date (D+${-daysLeft})"
            else -> "$date (D-Day)"
        }
    } ?: date
    val tint = if (deadline != null && now >= deadline) Muted else Blue
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (showSeparator) Text("|", color = Muted.copy(alpha = 0.65f), fontSize = 11.sp, lineHeight = 14.sp)
        CompositionLocalProvider(LocalContentColor provides tint) {
            PickIcon(3, Modifier.size(13.dp))
            Text(label, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { contentDescription = "기한 $label" })
        }
    }
}
