package kr.ac.kongju.knupick.data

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
)

data class LmsLearningItem(
    val id: String,
    val title: String,
    val url: String?,
    val kind: String,
    val completed: Boolean? = null,
    val attendance: String? = null,
    val dueAt: String? = null,
    val locked: Boolean = false,
    val externalTool: Boolean = false,
)
data class LmsLearningModule(val id: String, val title: String, val items: List<LmsLearningItem>, val locked: Boolean = false)
data class LmsCourseContent(val courseId: Int, val modules: List<LmsLearningModule>)

internal fun LmsLearningItem.pageRequest(courseId: Int): LmsPageRequest? =
    url?.takeUnless { locked }?.let { LmsPageRequest(courseId, it, title, externalTool, kind == "video") }

enum class LmsSubmissionStatus { Excused, Missing, Graded, Submitted, Unsubmitted }

data class LmsAssignment(
    val id: Long,
    val title: String,
    val url: String,
    val dueAt: String?,
    val pointsPossible: Double?,
    val submissionStatus: LmsSubmissionStatus?,
)

data class LmsAssignmentGroup(val id: Long?, val title: String, val assignments: List<LmsAssignment>)

data class LmsCourseAnnouncement(val id: Long, val title: String, val postedDate: String?, val url: String)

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

private fun Instant.daysLeft(now: Instant, dateOnly: Boolean): Int {
    val lastDay = if (dateOnly) (this - 1.nanoseconds).koreanDayNumber() else koreanDayNumber()
    return (lastDay - now.koreanDayNumber()).toInt()
}

internal data class LmsTodoItem(
    val key: String,
    val title: String,
    val course: LmsCourse,
    val label: String,
    val deadline: Instant?,
    val dateLabel: String?,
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
            val deadline = time ?: schoolDeadline(task.due_date)
            if (deadline != null && deadline <= now) continue
            if (task.task_type == "lecture" && (deadline == null || task.is_done)) continue
            if (deadline == null && task.is_submitted == true) continue
            val dateLabel = time?.let { "마감 · ${(it + 9.hours).toString().take(16).replace('T', ' ')}" }
                ?: task.displayDateLabel()
            add(LmsTodoItem("lms:${task.id}", task.title, course, label, deadline, dateLabel,
                deadline?.daysLeft(now, dateOnly = time == null && task.due_date?.trim()?.length == 10),
                task = task, submitted = task.is_submitted))
        }
        if (boards != null) for ((courseId, course) in visible) {
            val category = PortalBoardCategory.Reports
            for (post in boards.courses[courseId]?.get(category).orEmpty()) {
                val deadline = schoolDeadline(post.date)
                if (deadline?.let { it <= now } ?: post.isSubmitted) continue
                val target = PortalBoardTarget(boards.year, boards.semester, courseId, category, post.id)
                val label = post.date.takeIf { it.isNotBlank() }?.let { "마감 · $it" }
                add(LmsTodoItem("portal:$courseId:${post.id}", post.title, course, "리포트", deadline, label,
                    deadline?.daysLeft(now, dateOnly = post.date.trim().length == 10),
                    report = target, submitted = post.isSubmitted))
            }
        }
    }.sortedBy { it.deadline ?: Instant.DISTANT_FUTURE }
}
