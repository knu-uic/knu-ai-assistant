package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.StateFlow

@Serializable
enum class PortalBoardAction(val label: String, val category: PortalBoardCategory) {
    Question("질의사항 등록", PortalBoardCategory.Questions),
    BoardPost("게시물 등록", PortalBoardCategory.Board),
    Report("리포트 제출", PortalBoardCategory.Reports),
}

@Serializable
data class PortalBoardRequest(val courseId: Int, val action: PortalBoardAction, val itemId: String? = null)

@Serializable
enum class PortalPostOperation { Save, Delete, RemoveAttachment }

@Serializable
data class PortalBoardDraft(
    val request: PortalBoardRequest,
    val title: String,
    val body: String,
    val operation: PortalPostOperation = PortalPostOperation.Save,
    val attachment: PortalReportFile? = null,
)

@Serializable
data class PortalReportFile(val uri: String, val name: String, val size: Long?)

data class PortalReportDraft(
    val request: PortalBoardRequest, val file: PortalReportFile, val replacing: Boolean,
)

interface PortalBoardActions {
    val status: StateFlow<Map<PortalBoardRequest, PortalBoardJob>>
    fun send(draft: PortalBoardDraft)
    suspend fun chooseFile(): PortalReportFile?
    fun submit(draft: PortalReportDraft)
    fun check(request: PortalBoardRequest)
    suspend fun refreshPosts(request: PortalBoardRequest)
    suspend fun loadQuestionReplies(target: PortalBoardTarget): List<PortalQuestionReply>?
}

sealed interface PortalBoardSendResult {
    data object Sending : PortalBoardSendResult
    data class Sent(val postId: String? = null) : PortalBoardSendResult
    data class Rejected(val message: String, val beforeWrite: Boolean = false) : PortalBoardSendResult
    data object Unconfirmed : PortalBoardSendResult
}

enum class PortalWriteStage(private val reportLabel: String, private val postLabel: String = reportLabel) {
    Queued("제출 대기 중", "전송 대기 중"),
    PreparingFile("파일 준비 중"),
    Connecting("학교 포털 연결 중"),
    SigningIn("학교 포털 로그인 중"),
    OpeningEclass("통합정보시스템에서 e-class 여는 중"),
    FindingTarget("과목·분반 및 리포트 확인 중", "과목·분반 및 등록 화면 확인 중"),
    Sending("학교에 파일 전송 중", "학교에 글 전송 중"),
    Confirming("학교 제출 결과 확인 중", "학교 등록 결과 확인 중");

    val progress: Float get() = (ordinal + 1f) / (entries.size + 1)
    fun label(action: PortalBoardAction): String = if (action == PortalBoardAction.Report) reportLabel else postLabel
}

data class PortalBoardJob(
    val result: PortalBoardSendResult,
    val draft: PortalBoardDraft? = null,
    val existingPostIds: Set<String> = emptySet(),
    val stage: PortalWriteStage? = null,
) {
    fun isInSchoolList(posts: List<PortalBoardPost>): Boolean {
        val sent = result as? PortalBoardSendResult.Sent ?: return false
        val expected = draft ?: return false
        sent.postId?.let { id -> return posts.any { it.id == id } }
        return posts.singleOrNull { it.id !in existingPostIds && it.matches(expected) } != null
    }
}

@Serializable
enum class PortalBoardCategory(val label: String) {
    Board("게시판"), LectureNotes("강의록"), Questions("질의사항"), Reports("리포트"),
}

@Serializable
data class PortalBoardTarget(
    val year: Int,
    val semester: Int,
    val courseId: Int,
    val category: PortalBoardCategory,
    val postId: String,
)

@Serializable
data class PortalQuestionReply(val id: String, val body: String, val author: String, val date: String)

internal val PortalBoardCategory.writeAction: PortalBoardAction?
    get() = when (this) {
        PortalBoardCategory.Board -> PortalBoardAction.BoardPost
        PortalBoardCategory.Questions -> PortalBoardAction.Question
        else -> null
    }

@Serializable
data class PortalBoardPost(
    val id: String,
    val title: String,
    val body: String = "",
    val author: String = "",
    val date: String = "",
    val attachment: String = "",
    val submission: String = "",
    val submitted_at: String = "",
    val can_edit: Boolean? = null,
    val attachment_revision: String = "",
    val answer_count: Int? = null,
)

data class PortalBoardAlertChanges(
    val seen: Map<String, Int>,
    val newPosts: List<PortalBoardPost>,
)

/** Baseline old posts on the first successful read of each course and category. */
fun PortalBoardCategory.observeAlerts(posts: List<PortalBoardPost>, previous: Map<String, Int>?): PortalBoardAlertChanges {
    val seen = previous.orEmpty().toMutableMap()
    val newPosts = mutableListOf<PortalBoardPost>()
    for (post in posts.distinctBy { it.id }) {
        if (this == PortalBoardCategory.Questions && post.can_edit != true) continue
        val count = if (this == PortalBoardCategory.Questions) post.answer_count ?: -1 else 1
        val before = seen[post.id]
        // Keep the high-water mark for deleted and subsequently reappearing entries.
        if (before != null && count <= before) continue
        seen[post.id] = count
        // An older question whose count was unavailable needs a verified count before it can alert.
        if (previous != null && count > 0 && before != -1) newPosts += post
    }
    return PortalBoardAlertChanges(seen, newPosts)
}

fun PortalBoardPost.matches(draft: PortalBoardDraft): Boolean =
    title == draft.title && body.replace("\r\n", "\n").trim() == draft.body.replace("\r\n", "\n").trim()

val PortalBoardPost.isSubmitted: Boolean
    get() = submission.trim().uppercase() in setOf("Y", "1", "제출")

@Serializable
data class PortalBoardsSnapshot(
    val year: Int,
    val semester: Int,
    val courses: Map<Int, Map<PortalBoardCategory, List<PortalBoardPost>>> = emptyMap(),
    val incomplete: Boolean = false,
    val reportsCheckedAt: Map<Int, Long> = emptyMap(),
    val checked: Map<Int, Map<PortalBoardCategory, CourseListObservation>> = emptyMap(),
) {
    fun isFresh(courseId: Int, category: PortalBoardCategory, now: Long): Boolean =
        courses[courseId]?.containsKey(category) == true && checked[courseId]?.get(category)?.isFresh(now) == true

    fun post(target: PortalBoardTarget): PortalBoardPost? {
        if (year != target.year || semester != target.semester) return null
        return courses[target.courseId]?.get(target.category)?.firstOrNull { it.id == target.postId }
    }

    fun withCategoryFrom(source: PortalBoardsSnapshot, courseId: Int, category: PortalBoardCategory): PortalBoardsSnapshot? {
        if (year != source.year || semester != source.semester) return null
        if (courseId !in courses || source.courses[courseId]?.containsKey(category) != true) return null
        return withRefreshedCategory(source.copy(courses = source.courses.filterKeys { it == courseId }), category)
    }

    fun withRefreshedCategory(source: PortalBoardsSnapshot, category: PortalBoardCategory): PortalBoardsSnapshot {
        return source.copy(incomplete = true,
            courses = source.courses.mapValues { (_, categories) -> categories.filterKeys { it == category } }
                .filterValues { it.isNotEmpty() },
        ).retaining(this).let { merged ->
            if (year == merged.year && semester == merged.semester) merged.copy(incomplete = incomplete)
            else merged
        }
    }

    fun withReportSubmission(courseId: Int, reportId: String, submission: String, submittedAt: String): PortalBoardsSnapshot? {
        val boards = courses[courseId] ?: return null
        val reports = boards[PortalBoardCategory.Reports] ?: return null
        if (reports.none { it.id == reportId }) return null
        val updated = reports.map {
            if (it.id == reportId) it.copy(submission = submission, submitted_at = submittedAt) else it
        }
        return copy(courses = courses + (courseId to (boards + (PortalBoardCategory.Reports to updated))))
    }

    fun retaining(previous: PortalBoardsSnapshot?): PortalBoardsSnapshot {
        if (previous == null) return this
        if (year != previous.year || semester != previous.semester) {
            val incoming = checked.values.flatMap { it.values }.maxByOrNull { it.sequence }
            val hasNewer = incoming != null && previous.checked.values.any { categories ->
                categories.values.any { !it.accepts(incoming) }
            }
            return if (hasNewer) previous else this
        }
        val retainMissing = incomplete || checked.isNotEmpty()
        val merged = if (retainMissing) previous.courses.toMutableMap() else mutableMapOf()
        val observed = if (retainMissing) previous.checked.toMutableMap() else mutableMapOf()
        val reports = if (retainMissing) previous.reportsCheckedAt.toMutableMap() else mutableMapOf()
        for ((course, categories) in courses) for ((category, posts) in categories) {
            val before = previous.checked[course]?.get(category)
            val incoming = checked[course]?.get(category)
            val accepted = before == null || (incoming != null && before.accepts(incoming))
            val available = if (accepted) posts else previous.courses[course]?.get(category) ?: continue
            merged[course] = merged[course].orEmpty() + (category to available)
            (if (accepted) incoming else before)?.let { observed[course] = observed[course].orEmpty() + (category to it) }
            if (category == PortalBoardCategory.Reports) {
                (if (accepted) reportsCheckedAt[course] else previous.reportsCheckedAt[course])?.let { reports[course] = it }
            }
        }
        return copy(courses = merged, checked = observed, reportsCheckedAt = reports)
    }
}
