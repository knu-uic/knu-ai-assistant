package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.LmsAssignmentTiming
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import kr.ac.kongju.knupick.data.timing
import kotlin.time.Clock

private val AssignmentLabelColor = Color(0xFF475569)
private val AssignmentCompleteColor = Color(0xFF126143)
private val AssignmentMissingColor = Color(0xFF9D2534)
internal val ClosedAssignmentBackground = Color(0xFFF0F1F3)

internal fun LazyListScope.lmsAssignmentList(
    groups: List<LmsAssignmentGroup>?,
    loading: Boolean,
    error: String?,
    focusedAssignmentId: Long?,
    refresh: () -> Unit,
    openAssignment: (LmsAssignment) -> Unit,
) {
    if (error != null) item(key = "lms_assignment_error") {
        PickCard {
            Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            TextButton(onClick = refresh) { Text("다시 시도") }
        }
    }
    if (!loading && error == null && groups?.isEmpty() == true) item(key = "lms_assignment_empty") {
        PickCard { Caption("등록된 과제 및 평가 항목이 없습니다.") }
    }
    groups.orEmpty().forEach { group ->
        item(key = "lms_assignment_group_${group.id}") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(group.title, Modifier.weight(1f, fill = false), color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Caption("${group.assignments.size}개")
            }
        }
        items(group.assignments, key = { "lms_assignment_${it.id}" }) { assignment ->
            AssignmentListCard(assignment, focused = assignment.id == focusedAssignmentId) { openAssignment(assignment) }
        }
    }
}

@Composable
private fun AssignmentListCard(assignment: LmsAssignment, focused: Boolean, open: () -> Unit) {
    val timing = rememberAssignmentTiming(assignment)
    PickCard(
        Modifier.clickable(role = Role.Button, onClick = open),
        contentPadding = 12.dp,
        containerColor = when {
            timing.closed -> ClosedAssignmentBackground
            focused -> Soft
            else -> Color.White
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(assignment.title, color = if (focused) Blue else Ink, fontSize = 14.sp,
                    lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                AssignmentDeadline(timing, assignment.pointsPossible)
            }
            assignment.submissionStatus?.let { status -> AssignmentSubmissionBadge(status, timing.closed) }
            Text("›", color = Blue, fontSize = 18.sp)
        }
    }
}

@Composable
internal fun AssignmentDeadline(timing: LmsAssignmentTiming, pointsPossible: Double?) {
    val labelColor = timing.daysLeft?.let { deadlineBadgeColors(it).first } ?: AssignmentLabelColor
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        AssignmentBadge(timing.label, foreground = labelColor, compact = true)
        if (timing.dateLabel != null || pointsPossible != null) {
            Text(
                buildAnnotatedString {
                    timing.dateLabel?.let { date ->
                        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough.takeIf { timing.closed })) {
                            append(date)
                        }
                    }
                    pointsPossible?.let { points ->
                        if (timing.dateLabel != null) append(' ')
                        append("(배점 ${points.toString().removeSuffix(".0")}점)")
                    }
                },
                Modifier.weight(1f, fill = false),
                color = if (timing.closed) Muted else AssignmentLabelColor,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

@Composable
internal fun rememberAssignmentTiming(assignment: LmsAssignment): LmsAssignmentTiming {
    var now by remember(assignment) { mutableStateOf(Clock.System.now()) }
    val timing = remember(assignment, now) { assignment.timing(now) }
    LaunchedEffect(timing.nextChange) {
        val next = timing.nextChange ?: return@LaunchedEffect
        delay(next - Clock.System.now())
        now = Clock.System.now()
    }
    return timing
}

private val LmsSubmissionStatus.assignmentLabel: String
    get() = when (this) {
        LmsSubmissionStatus.Graded -> "채점 완료"
        LmsSubmissionStatus.Submitted -> "제출 완료"
        LmsSubmissionStatus.Missing, LmsSubmissionStatus.Unsubmitted -> "미제출"
        LmsSubmissionStatus.Excused -> "면제"
    }

private fun LmsSubmissionStatus.assignmentColor(closed: Boolean): Color = when (this) {
    LmsSubmissionStatus.Graded, LmsSubmissionStatus.Submitted -> AssignmentCompleteColor
    LmsSubmissionStatus.Missing, LmsSubmissionStatus.Unsubmitted -> if (closed) AssignmentMissingColor else AssignmentLabelColor
    LmsSubmissionStatus.Excused -> AssignmentLabelColor
}

@Composable
internal fun AssignmentSubmissionBadge(status: LmsSubmissionStatus?, closed: Boolean) {
    if (status == null) {
        AssignmentBadge("제출 상태 확인 불가")
        return
    }
    val foreground = status.assignmentColor(closed)
    val background = when (foreground) {
        AssignmentCompleteColor -> Color(0xFFE2F4EA)
        AssignmentMissingColor -> Color(0xFFFDECEE)
        else -> Color(0xFFF1F5F9)
    }
    AssignmentBadge(status.assignmentLabel, foreground, background)
}

@Composable
private fun AssignmentBadge(
    text: String,
    foreground: Color = AssignmentLabelColor,
    background: Color = Color(0xFFF1F5F9),
    compact: Boolean = false,
) {
    Surface(shape = RoundedCornerShape(6.dp), color = background, contentColor = foreground) {
        Text(
            text,
            Modifier.padding(horizontal = if (compact) 5.dp else 8.dp, vertical = if (compact) 2.dp else 4.dp),
            fontSize = 11.sp,
            lineHeight = if (compact) 14.sp else TextUnit.Unspecified,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
