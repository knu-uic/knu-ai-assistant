package kr.ac.kongju.knupick.data

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

data class LmsPageRequest(
    val courseId: Int,
    val url: String,
    val title: String,
    val directPlayer: Boolean = false,
    val isVideo: Boolean = false,
    val itemId: Long? = null,
)

@Serializable data class LmsLearningItem(
    val id: String,
    val title: String,
    val url: String?,
    val kind: String,
    val completed: Boolean? = null,
    val attendance: String? = null,
    val dueAt: String? = null,
    val locked: Boolean = false,
    val externalTool: Boolean = false,
    val progressPercent: Int? = null,
    val attendanceItemId: Long? = null,
)
@Serializable data class LmsLearningModule(val id: String, val title: String, val items: List<LmsLearningItem>, val locked: Boolean = false)
@Serializable data class LmsCourseContent(
    val courseId: Int, val modules: List<LmsLearningModule>, val fromCanvas: Boolean = false,
)

internal fun LmsCourseContent.withKnownLearningDetails(previous: LmsCourseContent?): LmsCourseContent {
    if (!fromCanvas || previous?.courseId != courseId) return this
    val knownItems = previous.modules.flatMap { it.items }.associateBy { it.id }
    return copy(modules = modules.map { module ->
        module.copy(items = module.items.map item@{ item ->
            val known = knownItems[item.id] ?: return@item item
            val completed = item.completed ?: known.completed
            item.copy(
                completed = completed,
                attendance = item.attendance ?: known.attendance,
                dueAt = item.dueAt ?: known.dueAt,
                progressPercent = if (completed == true) null else item.progressPercent ?: known.progressPercent,
                attendanceItemId = item.attendanceItemId ?: known.attendanceItemId,
            )
        })
    })
}

internal fun LmsLearningItem.pageRequest(courseId: Int): LmsPageRequest? =
    url?.takeUnless { locked }?.let { LmsPageRequest(courseId, it, title, externalTool, kind == "video", id.toLongOrNull()) }

fun LmsCourseContent.withVideoStatus(updated: LmsLearningItem): LmsCourseContent = copy(modules = modules.map { module ->
    module.copy(items = module.items.map { item ->
        if (item.id != updated.id) item else item.copy(completed = updated.completed, attendance = updated.attendance,
            progressPercent = updated.progressPercent, attendanceItemId = updated.attendanceItemId)
    })
})

@Serializable enum class LmsSubmissionStatus { Excused, Missing, Graded, Submitted, Unsubmitted }

@Serializable data class LmsAssignment(
    val id: Long,
    val title: String,
    val url: String,
    val dueAt: String?,
    val pointsPossible: Double?,
    val submissionStatus: LmsSubmissionStatus?,
    val dueAtMillis: Long? = null,
    val lockAtMillis: Long? = null,
    val unlockAtMillis: Long? = null,
    val quizId: Long? = null,
)

internal data class LmsAssignmentTiming(
    val label: String,
    val dateLabel: String?,
    val closed: Boolean,
    val daysLeft: Long?,
    val nextChange: Instant?,
)

private val AssignmentTimeZone = TimeZone.of("Asia/Seoul")

internal fun LmsAssignment.timing(now: Instant): LmsAssignmentTiming {
    val due = dueAtMillis?.let(Instant::fromEpochMilliseconds) ?: schoolDeadline(dueAt)
    val lock = lockAtMillis?.let(Instant::fromEpochMilliseconds)
    val unlock = unlockAtMillis?.let(Instant::fromEpochMilliseconds)
    val dateOnly = dueAtMillis == null && dueAt?.trim()?.length == 10
    val deadline = due ?: lock
    val closed = lock != null && lock <= now
    val opensLater = unlock != null && unlock > now
    val duePassed = due != null && due <= now
    val daysLeft = deadline?.takeUnless { closed || opensLater || duePassed }
        ?.let { it.deadlineDay(dateOnly) - now.koreanDayNumber() }
    val label = when {
        closed -> "마감"
        opensLater -> "제출 예정"
        duePassed -> "기한 지남"
        daysLeft == 0L -> "D-DAY"
        daysLeft != null -> "D-$daysLeft"
        dueAt != null -> "기한 확인 불가"
        else -> "기한 없음"
    }
    val dateLabel = deadline?.let {
        val date = (if (dateOnly) it - 1.nanoseconds else it).toLocalDateTime(AssignmentTimeZone)
        val year = if (date.year == now.toLocalDateTime(AssignmentTimeZone).year) "" else "${date.year}년 "
        val day = "$year${date.month.ordinal + 1}월 ${date.day}일"
        val time = if (dateOnly) "" else " ${date.hour.toString().padStart(2, '0')}:${date.minute.toString().padStart(2, '0')}"
        "${if (due == null) "제출 종료 · " else ""}$day${time}까지"
    } ?: dueAt
    val midnight = if (daysLeft != null) {
        Instant.fromEpochSeconds((now.koreanDayNumber() + 1) * 86_400) - 9.hours
    } else null
    return LmsAssignmentTiming(label, dateLabel, closed, daysLeft, listOfNotNull(due, lock, unlock, midnight).filter { it > now }.minOrNull())
}

@Serializable data class LmsAssignmentGroup(val id: Long?, val title: String, val assignments: List<LmsAssignment>)

private fun LmsSubmissionStatus?.submitted(): Boolean? = when (this) {
    LmsSubmissionStatus.Submitted, LmsSubmissionStatus.Graded, LmsSubmissionStatus.Excused -> true
    LmsSubmissionStatus.Unsubmitted, LmsSubmissionStatus.Missing -> false
    null -> null
}

internal fun LmsAssignment.asTask(course: LmsCourse): LmsTask {
    val submitted = submissionStatus.submitted()
    return LmsTask(0, "assignment", title, course_name = course.course_name,
        due_date = dueAt?.take(10), url = url, is_done = submitted == true, external_id = "assignment:$id",
        due_at = dueAtMillis, is_submitted = submitted, submission_ends_at = lockAtMillis)
}

enum class LmsAssignmentAction { Submit, Upload, Quiz, ExternalTool }

data class LmsAssignmentDetail(
    val assignment: LmsAssignment,
    val descriptionHtml: String,
    val locked: Boolean,
    val action: LmsAssignmentAction?,
    val submittedFiles: List<LmsInboxAttachment> = emptyList(),
    val allowedExtensions: List<String> = emptyList(),
    val submissionUnconfirmed: Boolean = false,
    val hasSubmitted: Boolean = false,
)

data class LmsAssignmentDraft(
    val files: List<PortalReportFile>,
    val comment: String,
    val retryUnconfirmed: Boolean = false,
)

data class LmsAssignmentComment(
    val id: Long?,
    val authorName: String?,
    val isMine: Boolean,
    val postedAt: String?,
    val text: String,
)

data class LmsAssignmentCommentResult(val comments: List<LmsAssignmentComment>, val confirmed: Boolean)

internal fun LmsAssignment.pageRequest(courseId: Int) = LmsPageRequest(courseId, url, title, itemId = id)

fun List<LmsAssignmentGroup>.withAssignmentStatus(assignmentId: Long, status: LmsSubmissionStatus) = map { group ->
    group.copy(assignments = group.assignments.map { item ->
        if (item.id == assignmentId) item.copy(submissionStatus = status) else item
    })
}

@Serializable data class LmsCourseAnnouncement(val id: Long, val title: String, val postedDate: String?, val url: String)

data class LmsCourseInvitation(val enrollmentId: Long, val course: LmsCourse)

enum class LmsInvitationDecision(val action: String) { Accept("accept"), Reject("reject") }

data class LmsInvitations(
    val items: List<LmsCourseInvitation> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val respondingTo: Long? = null,
    val error: String? = null,
)

enum class LmsCourseItemKind { Announcement, Assignment, Learning }

@Serializable
data class LmsCourseItemTarget(
    val courseId: Int, val kind: LmsCourseItemKind, val itemId: Long?, val openDirectly: Boolean = false,
)

private const val LmsOrigin = "https://knulms.kongju.ac.kr"
private val CanvasAssignmentFilePath =
    Regex("""/(?:api/v1/)?(?:courses/([1-9][0-9]*)/)?files/([1-9][0-9]*)(?:/(?:preview|download))?/?""")

fun lmsAssignmentFileId(courseId: Int, address: String): Long? {
    val url = runCatching { Url(address) }.getOrNull() ?: return null
    if (url.protocol != URLProtocol.HTTPS || url.host != "knulms.kongju.ac.kr" || url.port != 443 ||
        url.user != null || url.password != null) return null
    val match = CanvasAssignmentFilePath.matchEntire(url.encodedPath) ?: return null
    val linkedCourse = match.groupValues[1]
    if (linkedCourse.isNotEmpty() && linkedCourse.toIntOrNull() != courseId) return null
    return match.groupValues[2].toLongOrNull()
}

private val ChatAssignmentLink = Regex(
    """https://knulms\.kongju\.ac\.kr/courses/([1-9][0-9]*)/assignments/([1-9][0-9]*)#knu-pick-assignment""",
)

internal fun chatAssignmentTarget(url: String): LmsCourseItemTarget? {
    val match = ChatAssignmentLink.matchEntire(url) ?: return null
    val courseId = match.groupValues[1].toIntOrNull() ?: return null
    val assignmentId = match.groupValues[2].toLongOrNull() ?: return null
    return LmsCourseItemTarget(courseId, LmsCourseItemKind.Assignment, assignmentId)
}

internal fun LmsCourseItemTarget.assignmentDetailUrl(): String? =
    itemId?.takeIf { kind == LmsCourseItemKind.Assignment && courseId > 0 && it > 0 }
        ?.let { "$LmsOrigin/courses/$courseId/assignments/$it" }

internal fun LmsCourseItemTarget.announcementDetailUrl(): String? =
    itemId?.takeIf { kind == LmsCourseItemKind.Announcement && courseId > 0 && it > 0 }
        ?.let { "$LmsOrigin/courses/$courseId/discussion_topics/$it" }

internal fun LmsCourseItemTarget.learningDetailUrl(): String? =
    itemId?.takeIf { kind == LmsCourseItemKind.Learning && courseId > 0 && it > 0 }
        ?.let { "$LmsOrigin/courses/$courseId/modules/items/$it" }

internal fun LmsTask.courseItemKind(): LmsCourseItemKind? = when (task_type) {
    "notice" -> LmsCourseItemKind.Announcement
    "assignment" -> LmsCourseItemKind.Assignment
    "lecture" -> LmsCourseItemKind.Learning
    else -> null
}

fun LmsTask.courseItemTarget(courses: List<LmsCourse>): LmsCourseItemTarget? {
    val kind = courseItemKind() ?: return null
    val courseId = courseIdIn(courses)?.takeIf { id -> courses.any { it.course_id == id } } ?: return null
    val itemId = when (kind) {
        LmsCourseItemKind.Announcement -> announcementId()
        LmsCourseItemKind.Assignment -> assignmentId()
        LmsCourseItemKind.Learning -> url?.let { LmsLearningPath.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            ?: external_id?.takeIf { it.startsWith("lecture_item:$courseId:") }?.substringAfterLast(':')?.toLongOrNull()
    }?.takeIf { it > 0 }
    if (kind == LmsCourseItemKind.Learning && itemId == null) return null
    return LmsCourseItemTarget(courseId, kind, itemId)
}

private val LmsTaskCoursePath = Regex("/courses/([0-9]+)(?:[/?#]|$)")
internal fun LmsTask.linkedCourseId(): Int? = url?.let { LmsTaskCoursePath.find(it)?.groupValues?.get(1)?.toIntOrNull() }
internal fun LmsTask.courseIdIn(courses: List<LmsCourse>): Int? =
    linkedCourseId() ?: courses.singleOrNull { it.course_name == course_name }?.course_id

private val LmsDiscussionPath = Regex("/courses/[0-9]+/discussion_topics/([0-9]+)(?:[/?#]|$)")
private val LmsAssignmentPath = Regex("/courses/[0-9]+/assignments/([0-9]+)(?:[/?#]|$)")
private val LmsLearningPath = Regex("/courses/[0-9]+/modules/items/([0-9]+)(?:[/?#]|$)")

internal fun LmsTask.announcementId(): Long? =
    url?.let { LmsDiscussionPath.find(it)?.groupValues?.get(1)?.toLongOrNull() }
        ?: external_id?.takeIf { it.startsWith("announcement:") }?.substringAfter(':')?.toLongOrNull()

internal fun LmsTask.assignmentId(): Long? =
    url?.let { LmsAssignmentPath.find(it)?.groupValues?.get(1)?.toLongOrNull() }
        ?: external_id?.takeIf { it.startsWith("assignment:") }?.substringAfter(':')?.toLongOrNull()

internal fun List<LmsTask>.latestActivityFirst(now: Instant = Clock.System.now()): List<LmsTask> {
    val nowMillis = now.toEpochMilliseconds()
    return map { task ->
        val posted = task.activity_at ?: task.due_date?.takeIf { task.task_type == "notice" }?.let {
            runCatching { Instant.parse("${it}T00:00:00+09:00").toEpochMilliseconds() }.getOrNull()
        }
        task to posted?.takeIf { it <= nowMillis }
    }.sortedWith(compareByDescending<Pair<LmsTask, Long?>> { it.second }
        .thenBy { (task, posted) -> if (posted == null) task.due_date ?: "9999" else "" }
    ).map { it.first }
}

internal fun LmsTask.displayDateLabel(): String? {
    if (task_type == "notice") {
        val posted = activity_at?.let { (Instant.fromEpochMilliseconds(it) + 9.hours).toString().take(10) } ?: due_date
        return posted?.let { "게시 · $it" }
    }
    return due_date?.let { "마감 · $it" }
}

internal fun schoolDeadline(value: String?): Instant? {
    val text = value?.trim()?.replace(' ', 'T') ?: return null
    val iso = text.take(10).replace('.', '-').replace('/', '-') + text.drop(10)
    if (iso.length == 10) {
        return runCatching { Instant.parse("${iso}T00:00:00+09:00") + 1.days }.getOrNull()
    }
    return runCatching { Instant.parse(iso) }.getOrNull() ?: runCatching {
        Instant.parse((if (iso.length == 16) "$iso:00" else iso) + "+09:00")
    }.getOrNull()
}

internal fun Instant.koreanDayNumber() = (this + 9.hours).epochSeconds.floorDiv(86_400L)

// Date-only deadlines expire at the start of the following day.
private fun Instant.deadlineDay(dateOnly: Boolean): Long =
    if (dateOnly) (this - 1.nanoseconds).koreanDayNumber() else koreanDayNumber()

internal data class LmsTodoItem(
    val key: String,
    val title: String,
    val course: LmsCourse,
    val label: String,
    val deadline: Instant?,
    val dateLabel: String?,
    val deadlineDay: Long?,
    val daysLeft: Int?,
    val task: LmsTask? = null,
    val report: PortalBoardTarget? = null,
    val submitted: Boolean? = null,
)

internal fun lmsTodoItems(
    tasks: List<LmsTask>,
    boards: PortalBoardsSnapshot?,
    courses: List<LmsCourse>,
    visibleCourseIds: Set<Int>,
    now: Instant,
): List<LmsTodoItem> {
    val visible = courses.filter { it.course_id in visibleCourseIds }.associateBy { it.course_id }
    val today = now.koreanDayNumber()
    return buildList {
        for (task in tasks.latestActivityFirst(now)) {
            val label = when (task.task_type) {
                "assignment" -> "과제"
                "quiz" -> "퀴즈"
                "lecture" -> "강의"
                else -> continue
            }
            val course = visible[task.courseIdIn(courses)] ?: continue
            val time = task.due_at?.let(Instant::fromEpochMilliseconds)
            val due = time ?: schoolDeadline(task.due_date)
            val submissionEnd = task.submission_ends_at?.let(Instant::fromEpochMilliseconds)
            if (submissionEnd != null && submissionEnd <= now) continue
            val usesSubmissionEnd = due == null && submissionEnd != null
            if (usesSubmissionEnd && task.is_submitted != false) continue
            val deadline = due ?: submissionEnd
            if (deadline != null && deadline <= now) continue
            if (task.task_type == "lecture" && (deadline == null || task.is_done)) continue
            if (deadline == null && task.is_submitted == true) continue
            val dateLabel = if (usesSubmissionEnd) {
                "제출 종료 · ${(checkNotNull(submissionEnd) + 9.hours).toString().take(16).replace('T', ' ')}"
            } else time?.let { "마감 · ${(it + 9.hours).toString().take(16).replace('T', ' ')}" }
                ?: task.displayDateLabel()
            val day = deadline?.deadlineDay(dateOnly = !usesSubmissionEnd && time == null && task.due_date?.trim()?.length == 10)
            add(LmsTodoItem("lms:${task.id}", task.title, course, label, deadline, dateLabel, day, day?.let { (it - today).toInt() },
                task = task, submitted = task.is_submitted))
        }
        if (boards != null) for ((courseId, course) in visible) {
            val category = PortalBoardCategory.Reports
            for (post in boards.courses[courseId]?.get(category).orEmpty()) {
                val deadline = schoolDeadline(post.date)
                if (deadline?.let { it <= now } ?: post.isSubmitted) continue
                val target = PortalBoardTarget(boards.year, boards.semester, courseId, category, post.id)
                val label = post.date.takeIf { it.isNotBlank() }?.let { "마감 · $it" }
                val day = deadline?.deadlineDay(dateOnly = post.date.trim().length == 10)
                add(LmsTodoItem("portal:$courseId:${post.id}", post.title, course, "리포트", deadline, label,
                    day, day?.let { (it - today).toInt() },
                    report = target, submitted = post.isSubmitted))
            }
        }
    }.sortedBy { it.deadline ?: Instant.DISTANT_FUTURE }
}
