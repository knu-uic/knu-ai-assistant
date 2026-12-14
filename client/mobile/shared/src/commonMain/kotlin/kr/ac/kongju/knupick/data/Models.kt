package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable data class LoginRequest(val student_id: String, val password: String, val automatic_todo_reauth: Boolean)
@Serializable data class TokenResponse(val access_token: String)
@Serializable data class Profile(
    val student_id: String? = null, val name: String? = null, val major: String? = null,
    val year: Int? = null,
    val favorite_courses: List<String> = emptyList(), val portal_linked: Boolean = false,
    val portal_syncing: Boolean = false, val sync_stage: String? = null,
    val portal_sync_error: String? = null, val lms_sync_error: String? = null,
    val lms_linked: Boolean = false, val admission_year: Int? = null,
    val interest_settings: RemoteInterestSettings? = null,
    val academic_sync: Boolean = false,
)
@Serializable data class Notice(
    val url: String, val title: String, val content: String? = null,
    val summary: String? = null, val posted_at: String? = null,
    val category: String? = null, val target: List<String> = emptyList(),
    val source_name: String? = null, val department: String? = null,
    val deadline_label: String? = null, val deadline_tone: String? = null,
    val content_id: Long? = null, val html: String? = null,
)
@Serializable data class NoticePage(
    val notices: List<Notice> = emptyList(),
    val next_cursor: String? = null,
    val page: Int = 1,
    val total_pages: Int = 0,
)
@Serializable data class UniversityDocument(
    val content_id: Int, val title: String, val url: String,
    val year_label: String? = null, val original_url: String? = null,
    val admission_year_start: Int? = null, val admission_year_end: Int? = null, val range_status: String? = null,
)
@Serializable data class UniversityGroup(
    val key: String, val title: String, val department: String? = null,
    val documents: List<UniversityDocument> = emptyList(),
)
@Serializable data class UniversityLifePage(
    val groups: List<UniversityGroup> = emptyList(), val departments: List<String> = emptyList(),
    val page: Int? = null, val total_pages: Int? = null,
)
@Serializable data class UniversityAttachment(val attachment_id: Int, val filename: String, val download_url: String)
@Serializable data class UniversityDocumentDetail(
    val content_id: Int, val title: String, val url: String, val original_url: String,
    val html: String, val text: String, val document_type: String = "guide", val page_image_url: String? = null,
    val attachments: List<UniversityAttachment> = emptyList(),
)
@Serializable data class HomeNotice(
    val title: String, val url: String, val summary: String? = null,
    val category: String? = null, val d_label: String? = null,
    val days_left: Int? = null, val end_date: String? = null,
    val matched_keywords: List<String> = emptyList(),
    val search_text: String = "", val department: String? = null, val target: List<String> = emptyList(),
    val posted_at: String? = null,
)
@Serializable data class HomeData(
    val candidates: List<HomeNotice> = emptyList(), val deadlines: List<HomeNotice> = emptyList(),
)
@Serializable data class TimetableResponse(val timetable: JsonElement? = null)
@Serializable data class PortalData(
    val grade_distribution: JsonObject? = null, val cumulative_grades: JsonObject? = null,
    val graduation_credits: JsonObject? = null,
)
@Serializable data class LmsTask(
    val id: Int, val task_type: String, val title: String, val course_name: String? = null,
    val due_date: String? = null, val progress: Int? = null, val url: String? = null,
    val is_done: Boolean = false,
    val external_id: String? = null,
    val activity_at: Long? = null,
    val due_at: Long? = null,
    val is_submitted: Boolean? = null,
    val submission_ends_at: Long? = null,
)
@Serializable data class TaskPage(val tasks: List<LmsTask> = emptyList())
@Serializable data class LmsCourse(val course_id: Int, val course_name: String, val term: String? = null)
@Serializable data class CoursePage(val courses: List<LmsCourse> = emptyList())
@Serializable data class LlmAccount(
    val id: String, val provider: String, val label: String, val model: String = "", val active: Boolean = false,
)
@Serializable data class AccountPage(val items: List<LlmAccount> = emptyList())
@Serializable data class ModelPage(val models: List<String> = emptyList())
@Serializable data class SchoolModel(val available: Boolean = false, val model: String = "", val provider: String = "")
@Serializable data class ChatModels(val school: SchoolModel = SchoolModel())
@Serializable data class ChatModelControls(
    val provider: String, val model: String, val window: Int,
    val reasoning_options: List<String> = emptyList(), val default_reasoning: String? = null,
    val reasoning_toggle: Boolean = false,
)
@Serializable data class ChatContextUsage(
    val provider: String, val model: String, val window: Int, val input_tokens: Int? = null,
    val estimated: Boolean = false,
)
@Serializable data class ChatMessage(
    val role: String, val content: String, val tool_activity: List<ChatToolActivity> = emptyList(),
    val timeline: List<ChatTimelineEvent> = emptyList(),
)
@Serializable data class ChatRequest(val question: String, val history: List<ChatMessage>, val source: String)
@Serializable data class ChatResponse(val answer: String, val conversation: Conversation? = null, val context: JsonObject? = null)
@Serializable data class ChatToolActivity(val id: String, val label: String, val status: String, val text_before: String = "")
data class ChatActivity(val tools: List<ChatToolActivity> = emptyList(), val reasoningSummary: String = "") {
    val hasDetails: Boolean get() = tools.isNotEmpty() || reasoningSummary.isNotBlank()
}
data class ChatOutput(
    val stage: String = "답변 준비 중", val text: String = "", val activity: ChatActivity = ChatActivity(),
    val timeline: LiveChatTimeline? = null, val stageStatus: String? = null, val contextUsage: ChatContextUsage? = null,
)
@Serializable data class ChatTurnRequest(val question: String, val source: String,
    val conversation_id: String, val revision: Int, val request_id: String, val reasoning_effort: String? = null)
@Serializable data class SchoolCredentialsStatus(val linked: Boolean)
@Serializable data class CodexLogin(
    val id: String, val user_code: String, val verification_url: String, val interval: Int = 5,
)
@Serializable data class CodexStatus(val status: String, val account: LlmAccount? = null)
@Serializable data class SyncStart(val job_id: String)
@Serializable data class SyncStatus(
    val status: String, val step: String? = null, val detail: String? = null,
    val needs_reconnect: Boolean = false, val result: JsonElement? = null,
)
@Serializable data class ConversationSummary(
    val id: String, val title: String, val source: String, val revision: Int,
    val created_at: String, val updated_at: String,
)
@Serializable data class Conversation(
    val id: String, val title: String, val source: String, val revision: Int,
    val created_at: String, val updated_at: String, val messages: List<ChatMessage>,
    val total_messages: Int? = null, val oldest_index: Int? = null, val has_older: Boolean = false,
) {
    fun summary() = ConversationSummary(id, title, source, revision, created_at, updated_at)
}
@Serializable data class ConversationPage(val items: List<ConversationSummary> = emptyList(), val next_cursor: String? = null)
@Serializable data class ConversationCreate(val id: String, val title: String, val source: String, val messages: List<ChatMessage>)
@Serializable data class ConversationUpdate(val title: String, val source: String, val messages: List<ChatMessage>, val revision: Int)
