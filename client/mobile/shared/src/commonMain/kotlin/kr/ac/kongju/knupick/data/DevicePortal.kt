package kr.ac.kongju.knupick.data

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

enum class SchoolPortalConnection { Waiting, Connecting, Connected, ReconnectRequired, Failed }

/** A verified portal account's school data; never contains credentials or cookies. */
@Serializable data class DevicePortalData(
    val student_id: String,
    val name: String,
    val major: String,
    val year: Int,
    val timetable: JsonElement? = null,
    val grade_distribution: JsonObject? = null,
    val cumulative_grades: JsonObject? = null,
    val graduation_credits: JsonObject? = null,
    val synced_at: Long,
    val warnings: List<String> = emptyList(),
    val lms: DeviceLmsData? = null,
    val portal_boards: PortalBoardsSnapshot? = null,
    val profile_checked_at: Long? = null,
    val academic_observations: Map<AcademicField, AcademicObservation> = emptyMap(),
) {
    fun profile(base: Profile = Profile()): Profile {
        val confirmed = academic_observations[AcademicField.Profile]?.pending == false
        return base.copy(student_id = student_id,
            name = name.takeIf { it.isNotBlank() } ?: base.name.takeUnless { confirmed },
            major = major.takeIf { it.isNotBlank() } ?: base.major.takeUnless { confirmed },
            year = year.takeIf { it > 0 } ?: base.year.takeUnless { confirmed },
            portal_linked = true, lms_linked = lms != null || base.lms_linked,
            favorite_courses = lms?.favorite_courses ?: base.favorite_courses)
    }
    fun portal() = PortalData(grade_distribution, cumulative_grades, graduation_credits)
    fun reportsObservedAt(): Long? {
        val favorites = lms?.favoriteIds()?.takeIf { it.isNotEmpty() } ?: return null
        val boards = portal_boards ?: return null
        val times = favorites.map { course ->
            if (boards.courses[course]?.containsKey(PortalBoardCategory.Reports) != true) return null
            boards.reportsCheckedAt[course] ?: return null
        }
        return times.minOrNull()
    }

    fun retaining(previous: DevicePortalData?): DevicePortalData {
        if (previous?.student_id != student_id) return this
        return retainAcademicValues(previous).copy(
            lms = lms?.retaining(previous.lms) ?: previous.lms,
            portal_boards = portal_boards?.retaining(previous.portal_boards) ?: previous.portal_boards,
        )
    }
}

fun DevicePortalData.mergeAcademicSync(previous: DevicePortalData?): DevicePortalData =
    retaining(previous).copy(synced_at = maxOf(synced_at, (previous?.synced_at ?: 0) + 1))

@Serializable data class DeviceLmsData(
    val courses: List<LmsCourse>, val tasks: List<LmsTask>,
    val favorite_courses: List<String> = emptyList(), val deleted_ids: List<String> = emptyList(),
    val favorite_course_ids: List<Int>? = null,
    val lecture_detail_course_ids: List<Int>? = null,
    val observedAt: Long? = null,
    val announcementSyncedAt: Long? = null,
    val announcementReconciledAt: Long? = null,
) {
    fun favoriteIds(): Set<Int> = favorite_course_ids?.toSet() ?: courses.favoriteIdsByName(favorite_courses)

    fun withFavoriteIds(ids: Set<Int>): DeviceLmsData = copy(
        favorite_course_ids = ids.sorted(),
        favorite_courses = courses.filter { it.course_id in ids }.map { it.course_name }.distinct(),
    )

    fun withRefreshedCourses(fresh: DeviceLmsData): DeviceLmsData {
        val ids = fresh.courses.map { it.course_id }.toSet()
        val changed = ids != courses.map { it.course_id }.toSet()
        return copy(
            courses = fresh.courses,
            tasks = if (changed) tasks.filter { task -> task.courseIdIn(courses)?.let { it in ids } != false } else tasks,
            announcementSyncedAt = announcementSyncedAt.takeUnless { changed },
            announcementReconciledAt = announcementReconciledAt.takeUnless { changed },
        ).withFavoriteIds(fresh.favorite_course_ids?.toSet() ?: favoriteIds().intersect(ids))
    }

    fun withRefreshedTasks(courseIds: Set<Int>, types: Set<String>, fresh: List<LmsTask>): DeviceLmsData {
        fun inScope(task: LmsTask) = task.task_type in types && task.courseIdIn(courses) in courseIds
        val updates = fresh.filter(::inScope)
        val keys = updates.mapNotNull { it.external_id }.toSet()
        val retained = tasks.filterNot { inScope(it) || it.external_id in keys }
        val checked = if ("lecture" in types) lecture_detail_course_ids.orEmpty().toSet() + courseIds else null
        return copy(tasks = (retained + updates).withLocalTaskIds(),
            lecture_detail_course_ids = checked?.sorted() ?: lecture_detail_course_ids).retaining(this)
    }

    fun withAssignmentLists(lists: Map<Int, List<LmsAssignmentGroup>>): DeviceLmsData {
        if (lists.isEmpty()) return this
        val items = lists.mapValues { (_, groups) -> groups.flatMap { it.assignments } }
        val assignments = courses.flatMap { course ->
            items[course.course_id].orEmpty().filter { item ->
                item.dueAtMillis != null || !item.dueAt.isNullOrBlank() || item.lockAtMillis != null
            }.map { it.asTask(course) }
        }
        val quizIds = items.mapValues { (_, assignments) -> assignments.mapNotNull { it.quizId }.toSet() }
        val retained = tasks.filterNot { task ->
            if (task.task_type != "quiz") return@filterNot false
            val quizId = task.url?.substringAfter("/quizzes/", "")?.takeWhile(Char::isDigit)?.toLongOrNull()
                ?: task.external_id?.takeIf { it.startsWith("planner:") }?.substringAfter(':')?.toLongOrNull()
            quizId != null && quizId in quizIds[task.courseIdIn(courses)].orEmpty()
        }
        return copy(tasks = retained).withRefreshedTasks(lists.keys, setOf("assignment"), assignments)
    }

    fun retaining(previous: DeviceLmsData?): DeviceLmsData {
        if (previous == null) return this
        val byId = previous.tasks.mapNotNull { task -> task.external_id?.let { it to task } }.toMap()
        val carriedLectures = lecture_detail_course_ids?.let { checked ->
            val activeCourses = courses.map { it.course_id }.toSet()
            val currentItems = tasks.map { it.external_id }.toSet()
            previous.tasks.filter { task ->
                val courseId = task.linkedCourseId()
                task.task_type == "lecture" && courseId in activeCourses && courseId !in checked &&
                    task.external_id != null && task.external_id !in currentItems
            }
        }.orEmpty()
        val updatedTasks = if (carriedLectures.isEmpty()) tasks else (tasks + carriedLectures).withLocalTaskIds()
        return copy(tasks = updatedTasks.filter { it.external_id !in previous.deleted_ids }
            .map { task ->
                val old = byId[task.external_id]
                task.copy(
                    is_done = task.is_done || (task.task_type != "lecture" && old?.is_done == true),
                    progress = if (task.task_type == "lecture") task.progress ?: old?.progress else task.progress,
                    activity_at = task.activity_at ?: old?.activity_at,
                    is_submitted = task.is_submitted ?: old?.is_submitted,
                )
            },
            deleted_ids = previous.deleted_ids).withFavoriteIds(favorite_course_ids?.toSet() ?: previous.favoriteIds())
    }
}

fun Iterable<LmsTask>.withLocalTaskIds(): List<LmsTask> {
    val ids = mutableSetOf<Int>()
    return sortedBy { it.external_id }.map { task ->
        val hash = task.external_id.orEmpty().fold(0) { h, c -> h * 31 + c.code }
        var id = -((hash.toUInt().toLong() % 2147483646L + 1).toInt())
        while (!ids.add(id)) id = if (id == -2147483647) -1 else id - 1
        task.copy(id = id)
    }
}

internal fun List<LmsCourse>.favoriteIdsByName(names: List<String>): Set<Int> {
    val favorites = names.toSet()
    return filter { it.course_name in favorites }.map { it.course_id }.toSet()
}

/** A short-lived school session proof. Never encode this into the stored snapshot. */
class DevicePortalLogin(val studentId: String, val lmsCookie: String)

@Serializable
data class CanvasAccessToken(val token: String, @SerialName("issued_at") val issuedAt: Long) {
    override fun toString(): String = "CanvasAccessToken(issuedAt=$issuedAt)"
}

object DevicePortalCodec {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    fun encode(value: DevicePortalData): String = json.encodeToString(value)
    fun encodeForServer(
        value: DevicePortalData, includeTodo: Boolean = true, now: Instant = Clock.System.now(),
    ): String = serverPayload(value, includeTodo, now).toString()

    internal fun serverPayload(
        value: DevicePortalData, includeTodo: Boolean = true, now: Instant = Clock.System.now(),
    ): JsonObject {
        val base = value.copy(
            portal_boards = null,
            profile_checked_at = null,
            academic_observations = emptyMap(),
            timetable = value.timetable?.withoutTimetableTerm(),
            lms = value.lms?.let { lms ->
                lms.copy(favorite_course_ids = null, lecture_detail_course_ids = null, observedAt = null,
                    announcementSyncedAt = null, announcementReconciledAt = null,
                    courses = lms.courses.map { it.copy(term = null) },
                    tasks = lms.tasks.map { it.copy(activity_at = null, due_at = null, is_submitted = null,
                        submission_ends_at = null) })
            },
        )
        val lms = value.lms
        val body = json.encodeToJsonElement(DevicePortalData.serializer(), base).jsonObject
        if (!includeTodo || lms == null) return body
        val items = lmsTodoItems(lms.tasks, value.portal_boards, lms.courses, lms.favoriteIds(), now)
        val rows = items.map { item ->
            val task = item.task
            buildJsonObject {
                put("key", item.key)
                task?.let { put("id", it.id) }
                put("task_type", task?.task_type ?: "report")
                put("title", item.title)
                put("course_id", item.course.course_id)
                put("course_name", item.course.course_name)
                item.deadline?.let { cutoff ->
                    val dateOnly = task?.due_at == null && item.dateLabel?.removePrefix("마감 · ")?.trim()?.length == 10
                    val endOfDay = if (dateOnly) cutoff - 1.nanoseconds else cutoff
                    put("due_date", (endOfDay + 9.hours).toString().take(10))
                    put("deadline_at", cutoff.toEpochMilliseconds())
                }
                put("is_done", item.submitted == true)
                item.submitted?.let { put("is_submitted", it) }
                task?.progress?.let { put("progress", it) }
                task?.url?.let { put("url", it) }
            }
        }
        return JsonObject(body + ("todo_items" to JsonArray(rows)))
    }
    fun decode(value: String): DevicePortalData = json.decodeFromString(value)
}

enum class PortalAcademicSection(val fields: Set<AcademicField>) {
    Timetable(setOf(AcademicField.Timetable)),
    Grades(setOf(AcademicField.GradeDistribution, AcademicField.CumulativeGrades)),
    Credits(setOf(AcademicField.GraduationCredits)),
}

internal fun DevicePortalData.needsSchoolProfileRefresh(now: Instant): Boolean {
    val checked = profile_checked_at?.let(Instant::fromEpochMilliseconds)
    if (checked != null && checked <= now && now - checked < 24.hours) return false

    val year = (now + 9.hours).toString().take(4)
    val today = now.koreanDayNumber()
    return listOf("03-01", "09-01").any { day ->
        val start = Instant.parse("$year-${day}T00:00:00+09:00").koreanDayNumber()
        abs(today - start) <= 7
    }
}

const val SchoolPasswordMismatchMessage = "저장된 학교 포털 비밀번호가 일치하지 않습니다. 변경한 비밀번호로 다시 로그인해 주세요."

open class SchoolPortalLoginRequired(message: String) : IllegalArgumentException(message)

/** Native browser and encrypted local storage are injected; shared code has no WebView dependency. */
interface DevicePortalClient {
    val supportsCanvasTokens: Boolean get() = false
    val supportsTimetableTermLookup: Boolean get() = false
    suspend fun lookupTimetable(studentId: String, term: TimetableTerm): JsonElement? = null
    suspend fun cachedTimetable(serverUrl: String, studentId: String, term: TimetableTerm): JsonElement? = null
    suspend fun saveTimetable(serverUrl: String, studentId: String, term: TimetableTerm, data: JsonElement) = Unit
    fun cached(serverUrl: String, studentId: String? = null): DevicePortalData?
    fun save(serverUrl: String, value: DevicePortalData)
    fun saveAcademicSync(serverUrl: String, value: DevicePortalData, scheduleLms: Boolean = false): DevicePortalData =
        value.mergeAcademicSync(cached(serverUrl, value.student_id)).also { save(serverUrl, it) }
    fun updateAcademicCache(serverUrl: String, studentId: String, edit: (DevicePortalData) -> DevicePortalData): DevicePortalData? =
        (cached(serverUrl, studentId) ?: DevicePortalData(studentId, "", "", 0, synced_at = 0)).let { existing ->
            edit(existing).takeIf { it != existing }?.also { save(serverUrl, it) }
        }
    suspend fun saveLmsSync(serverUrl: String, value: DevicePortalData) = save(serverUrl, value)
    fun editLms(serverUrl: String, studentId: String, edit: (DeviceLmsData) -> DeviceLmsData): DevicePortalData? {
        val old = cached(serverUrl, studentId) ?: return null
        val lms = old.lms ?: return null
        return old.copy(lms = edit(lms), synced_at = old.synced_at + 1).also { save(serverUrl, it) }
    }
    fun clear(serverUrl: String)
    fun attachServer(previous: String, server: String, value: DevicePortalData) = save(server, value)
    fun canvasAccessToken(studentId: String): CanvasAccessToken? = null
    suspend fun replaceCanvasToken(studentId: String, expected: CanvasAccessToken?, value: CanvasAccessToken?) = Unit
    suspend fun ensureCanvasToken(studentId: String, onStep: (String) -> Unit) = Unit
    suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData
    suspend fun synchronizeProfile(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData? = null
    suspend fun synchronizeAcademic(
        studentId: String, section: PortalAcademicSection, onStep: (String) -> Unit,
    ): DevicePortalData = synchronize(studentId, null, onStep)
    suspend fun synchronizeAcademicBatch(
        studentId: String,
        first: PortalAcademicSection?, // A null section starts with a profile refresh.
        nextSection: () -> PortalAcademicSection?,
        onStep: (String) -> Unit,
        onSection: (PortalAcademicSection?, DevicePortalData) -> Unit,
        password: String? = null,
    ) {
        var section = first
        if (section == null) {
            onSection(null, synchronizeProfile(studentId, password, onStep) ?: return)
            section = nextSection()
        }
        while (section != null) {
            onSection(section, synchronizeAcademic(studentId, section, onStep))
            section = nextSection()
        }
    }
    suspend fun synchronizeAll(
        studentId: String, password: String?, onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
    ): DevicePortalData = synchronize(studentId, password, onStep)
    suspend fun recoverSchoolData(
        previous: DevicePortalData, fields: Set<AcademicField>, includeLms: Boolean, password: String?,
        onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
        prepareLms: (suspend (verifyCanvas: suspend () -> Unit) -> Unit)? = null,
    ): DevicePortalData = coroutineScope {
        if (prepareLms != null) launch {
            prepareLms { ensureCanvasToken(previous.student_id, onStep) }
        }
        when {
            fields.isEmpty() && !includeLms -> previous
            fields.isEmpty() -> synchronizeLms(previous, password, onStep)
            includeLms -> synchronizeAll(previous.student_id, password, onStep, onPartial)
            else -> synchronize(previous.student_id, password, onStep)
        }
    }
    suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin
    suspend fun reauthenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        authenticate(studentId, password, onStep)
    suspend fun lmsSessionCookie(): String?
    suspend fun savedSchoolPassword(serverUrl: String, studentId: String): String? = null
    suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit): DevicePortalData
    suspend fun refreshLmsCourses(serverUrl: String, studentId: String): Unit =
        throw UnsupportedOperationException("학교 LMS에서 수강 과목을 확인해주세요.")
    suspend fun refreshLmsTodo(
        serverUrl: String, studentId: String, courseIds: Set<Int>, onStep: (String) -> Unit,
    ): Unit = throw UnsupportedOperationException("학교 LMS에서 할 일을 확인해주세요.")
    suspend fun refreshLmsBoard(
        serverUrl: String, studentId: String, courseId: Int, category: PortalBoardCategory,
    ): Unit = throw UnsupportedOperationException("학교 포털에서 게시판을 확인해주세요.")
    suspend fun cachedCourseContent(server: String, student: String, course: LmsCourse): CourseListSnapshot<LmsCourseContent>? = null
    suspend fun cachedCourseAssignments(server: String, student: String, course: LmsCourse): CourseListSnapshot<List<LmsAssignmentGroup>>? = null
    suspend fun cachedCourseAnnouncements(server: String, student: String, course: LmsCourse): CourseListSnapshot<List<LmsCourseAnnouncement>>? = null
    suspend fun courseContent(studentId: String, courseId: Int): LmsCourseContent =
        throw UnsupportedOperationException("이 환경에서는 학교 LMS 원문에서 강의 목록을 확인해주세요.")
    suspend fun courseAssignments(studentId: String, courseId: Int): List<LmsAssignmentGroup> =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 과제 목록을 확인해주세요.")
    suspend fun courseAssignmentDetail(server: String, student: String, course: LmsCourse, assignmentId: Long): LmsAssignmentDetail =
        throw UnsupportedOperationException("이 환경에서는 과제 상세를 불러올 수 없습니다.")
    val supportsClassicQuiz: Boolean get() = false
    suspend fun courseClassicQuiz(
        server: String, student: String, course: LmsCourse, assignmentId: Long, quizId: Long, request: LmsQuizRequest,
    ): LmsClassicQuiz = throw UnsupportedOperationException("이 환경에서는 앱에서 퀴즈에 응시할 수 없어요.")
    suspend fun saveClassicQuizDraft(
        server: String, student: String, course: LmsCourse, quizId: Long, attempt: LmsQuizAttempt, questionId: Long, answer: JsonElement,
    ): Unit = throw UnsupportedOperationException("퀴즈 답변을 기기에 저장할 수 없어요.")
    suspend fun courseAssignmentComments(server: String, student: String, courseId: Int, assignmentId: Long): List<LmsAssignmentComment> =
        throw UnsupportedOperationException("이 환경에서는 제출 코멘트를 불러올 수 없습니다.")
    suspend fun sendCourseAssignmentComment(
        server: String, student: String, courseId: Int, assignmentId: Long, text: String,
    ): LmsAssignmentCommentResult = throw UnsupportedOperationException("학교 LMS에서 제출 코멘트를 작성해주세요.")
    suspend fun submitCourseAssignment(
        server: String, student: String, course: LmsCourse, assignmentId: Long, draft: LmsAssignmentDraft,
        onStep: (String) -> Unit,
    ): LmsAssignmentDetail = throw UnsupportedOperationException("이 환경에서는 학교 LMS에서 과제를 제출해주세요.")
    suspend fun courseAssignmentImage(studentId: String, courseId: Int, url: String): ByteArray =
        throw UnsupportedOperationException("이 환경에서는 과제 사진을 불러올 수 없습니다.")
    suspend fun downloadCourseAssignmentFile(studentId: String, courseId: Int, url: String) {
        throw UnsupportedOperationException("이 환경에서는 과제 첨부파일을 내려받을 수 없습니다.")
    }
    suspend fun refreshCourseAssignmentStatus(server: String, student: String, course: LmsCourse, assignmentId: Long): LmsSubmissionStatus? = null
    suspend fun refreshCourseVideoStatus(server: String, student: String, course: LmsCourse, moduleItemId: Long): LmsLearningItem? = null
    suspend fun courseAnnouncements(studentId: String, courseId: Int): List<LmsCourseAnnouncement> =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 공지 목록을 확인해주세요.")
    suspend fun lmsInbox(studentId: String, nextPage: String?, previous: List<LmsInboxEntry> = emptyList()): LmsInboxPage =
        throw UnsupportedOperationException("이 환경에서는 학교 LMS에서 쪽지함을 열어주세요.")
    suspend fun cachedLmsInbox(studentId: String): LmsInboxCache = LmsInboxCache()
    suspend fun cachedLmsInboxUnread(studentId: String): LmsInboxUnreadSummary? = null
    suspend fun lmsConversation(studentId: String, conversationId: Long): LmsInboxConversation =
        throw UnsupportedOperationException("이 환경에서는 학교 LMS에서 쪽지를 확인해주세요.")
    suspend fun cachedLmsConversation(studentId: String, conversationId: Long): CourseListSnapshot<LmsInboxConversation>? = null
    /** Deletes the signed-in account's copy and returns whether the local cache was updated. */
    suspend fun deleteLmsConversation(studentId: String, conversationId: Long): Boolean =
        throw UnsupportedOperationException("학교 LMS에서 대화를 삭제해주세요.")
    suspend fun deleteLmsMessage(studentId: String, conversationId: Long, messageId: Long): LmsInboxMessageRemoval =
        throw UnsupportedOperationException("학교 LMS에서 쪽지를 삭제해주세요.")
    suspend fun lmsCourseRecipients(
        studentId: String, courseId: Int, role: LmsRecipientRole, search: String, nextPage: String?,
    ): LmsCourseRecipientPage =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 과목의 받는 사람 목록을 확인해주세요.")
    suspend fun sendLmsMessage(studentId: String, draft: LmsInboxDraft): List<Long> =
        throw UnsupportedOperationException("학교 LMS에서 쪽지를 보내주세요.")
    suspend fun openLmsAttachment(studentId: String, attachment: LmsInboxAttachment): LmsArchivePreview? =
        throw UnsupportedOperationException("학교 LMS에서 첨부파일을 열어주세요.")
    suspend fun downloadLmsAttachment(studentId: String, attachment: LmsInboxAttachment): Unit =
        throw UnsupportedOperationException("학교 LMS에서 첨부파일을 내려받아주세요.")
    suspend fun courseInvitations(studentId: String): List<LmsCourseInvitation> =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 초대 목록을 확인해주세요.")
    suspend fun respondToCourseInvitation(studentId: String, invitation: LmsCourseInvitation, decision: LmsInvitationDecision): Unit =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 초대에 응답해주세요.")
    suspend fun courseFavoriteIds(studentId: String): Set<Int> =
        throw IllegalArgumentException("학교 LMS에서 즐겨찾기를 확인해주세요.")
    suspend fun setCourseFavorite(studentId: String, courseId: Int, selected: Boolean): Set<Int> =
        throw IllegalArgumentException("학교 LMS에서 즐겨찾기를 변경해주세요.")
    fun cancel()
}
