package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.LmsSubmissionStatus

internal fun LazyListScope.lmsAssignmentList(
    course: LmsCourse,
    groups: List<LmsAssignmentGroup>?,
    loading: Boolean,
    error: String?,
    focusedAssignmentId: Long?,
    refresh: () -> Unit,
    openSchool: (LmsPageRequest) -> Unit,
    openAssignment: (LmsAssignment) -> Unit,
) {
    if (loading && groups == null) item(key = "lms_assignment_progress") {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
    }
    if (error != null) item(key = "lms_assignment_error") {
        PickCard {
            Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = refresh) { Text("다시 시도") }
                TextButton(onClick = {
                    openSchool(LmsPageRequest(course.course_id,
                        "https://knulms.kongju.ac.kr/courses/${course.course_id}/assignments", "과제 및 평가"))
                }) { Text("학교 과제 목록 열기") }
            }
        }
    }
    if (!loading && error == null && groups?.isEmpty() == true) item(key = "lms_assignment_empty") {
        PickCard { Caption("등록된 과제 및 평가 항목이 없습니다.") }
    }
    groups.orEmpty().forEach { group ->
        item(key = "lms_assignment_group_${group.id}") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(group.title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Caption("${group.assignments.size}개")
            }
        }
        items(group.assignments, key = { "lms_assignment_${it.id}" }) { assignment ->
            PickCard(
                Modifier.clickable { openAssignment(assignment) },
                contentPadding = 12.dp,
                containerColor = if (assignment.id == focusedAssignmentId) Soft else Color.White,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(assignment.title, color = Ink, fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                        val due = assignment.dueAt?.let { "마감 $it" } ?: "마감 없음"
                        val points = assignment.pointsPossible?.let { "배점 ${it.toString().removeSuffix(".0")}점" }
                        Caption(listOfNotNull(due, points).joinToString(" · "))
                    }
                    val status = when (assignment.submissionStatus) {
                        LmsSubmissionStatus.Excused -> "면제"
                        LmsSubmissionStatus.Missing -> "기한 내 미제출"
                        LmsSubmissionStatus.Graded -> "채점 완료"
                        LmsSubmissionStatus.Submitted -> "제출 완료"
                        LmsSubmissionStatus.Unsubmitted -> "미제출"
                        null -> null
                    }
                    status?.let { Tag(it, danger = assignment.submissionStatus == LmsSubmissionStatus.Missing) }
                    Text("›", color = Blue, fontSize = 18.sp)
                }
            }
        }
    }
}
