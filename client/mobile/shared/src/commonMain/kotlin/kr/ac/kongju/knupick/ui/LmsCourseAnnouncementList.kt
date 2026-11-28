package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsPageRequest

internal fun LazyListScope.lmsCourseAnnouncementList(
    state: AppState,
    controller: AppController,
    course: LmsCourse,
    focusedAnnouncementId: Long?,
    openSchool: (LmsPageRequest) -> Unit,
    openItem: (String, LmsPageRequest) -> Unit,
) {
    val id = course.course_id
    val notices = state.lmsCourseAnnouncements[id]
    val target = LmsRefreshTarget.Announcements(id)
    val loading = target in state.lmsRefreshStages
    val error = state.lmsRefreshErrors[target]
    if (loading && notices == null) item(key = "lms_announcements_loading") {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
    }
    if (error != null) item(key = "lms_announcements_error") {
        PickCard {
            Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { controller.loadLmsAnnouncements(id) }) { Text("다시 시도") }
                TextButton(onClick = {
                    openSchool(LmsPageRequest(id, "https://knulms.kongju.ac.kr/courses/$id/announcements", "과목 공지"))
                }) { Text("학교 공지 목록 열기") }
            }
        }
    }
    if (!loading && error == null && notices?.isEmpty() == true) item(key = "lms_announcements_empty") {
        PickCard { Caption("등록된 과목 공지가 없습니다.") }
    }
    items(notices.orEmpty(), key = { "lms_announcement_${it.id}" }) { notice ->
        PickCard(
            Modifier.clickable(role = Role.Button, onClickLabel = "공지 열기") {
                openItem(notice.title, LmsPageRequest(id, notice.url, notice.title))
            },
            contentPadding = 12.dp,
            containerColor = if (notice.id == focusedAnnouncementId) Soft else Color.White,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(notice.title, color = Ink, fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                    notice.postedDate?.let { Caption(it) }
                }
                Text("›", color = Blue, fontSize = 18.sp)
            }
        }
    }
}
