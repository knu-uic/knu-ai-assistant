package kr.ac.kongju.knupick.data

import kotlinx.coroutines.flow.StateFlow

enum class LmsAlertType(val title: String, val description: String, val defaultEnabled: Boolean = false) {
    Assignment("과목 콘텐츠", "위키페이지, 퀴즈 및 과제에서 과목 내용이 변경되면 알림을 받습니다.", true),
    Announcement("공지", "과목에 새로운 공지가 있을 때 알림을 받습니다.", true),
    LearningItem("새 학습요소", ""),
    DueDateChange("마감일시", "과제 마감일시가 변경되면 알림을 받습니다."),
    File("파일", "새로운 파일이 과목에 추가되면 알림을 받습니다."),
    Grade("평가", "과제/제출물의 성적이 매겨지거나 변경되었을 때, 그리고 채점 가중치가 변경되었을 때 알림을 받습니다."),
    Invitation("초대", "웹 회의, 그룹, 공동 작업, 피어 리뷰 및 알리미에 대한 초대 알림을 받습니다."),
    SubmissionComment("제출물 댓글", "귀하의 제출물에 대한 댓글이 작성되었을 때 알림을 받습니다."),
    ConversationAdded("대화에 추가", "대화에 추가되면 알림을 받습니다."),
    Message("대화 메시지", "새 메시지가 도착하면 알림을 받습니다."),
    ConversationCreated("귀하가 생성한 대화", "새 대화를 만들 때 알림을 받습니다."),
}

data class LmsAlertPreferences(
    val notificationsEnabled: Boolean = true,
    val types: Set<LmsAlertType> = LmsAlertType.entries.filter { it.defaultEnabled }.toSet(),
)

interface LmsAlertSettings {
    val preferences: StateFlow<LmsAlertPreferences>
    fun setNotificationsEnabled(enabled: Boolean)
    fun setEnabled(type: LmsAlertType, enabled: Boolean)
}

data class LmsBackgroundSettings(
    val unrestricted: Boolean,
    val open: () -> Unit,
    val notificationsAllowed: Boolean,
    val requestEnable: () -> Boolean,
)

const val SCHOOL_LMS_INBOX_URL = "https://knulms.kongju.ac.kr/conversations"
