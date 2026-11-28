package kr.ac.kongju.knupick.data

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
) {
    fun profile(base: Profile = Profile()) = base.copy(student_id = student_id,
        name = name.takeIf { it.isNotBlank() } ?: base.name,
        major = major.takeIf { it.isNotBlank() } ?: base.major,
        year = year.takeIf { it > 0 } ?: base.year, portal_linked = true, lms_linked = lms != null || base.lms_linked,
        favorite_courses = lms?.favorite_courses ?: base.favorite_courses)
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
        return copy(timetable = timetable ?: previous.timetable,
            grade_distribution = grade_distribution ?: previous.grade_distribution,
            cumulative_grades = cumulative_grades ?: previous.cumulative_grades,
            graduation_credits = graduation_credits ?: previous.graduation_credits,
            lms = lms?.retaining(previous.lms) ?: previous.lms,
            portal_boards = portal_boards?.retaining(previous.portal_boards) ?: previous.portal_boards,
            profile_checked_at = profile_checked_at ?: previous.profile_checked_at)
    }
}

fun DevicePortalData.mergeAcademicSync(previous: DevicePortalData?): DevicePortalData {
    val merged = retaining(previous).copy(synced_at = maxOf(synced_at, (previous?.synced_at ?: 0) + 1))
    if (previous == null || previous.student_id != student_id ||
        (previous.profile_checked_at ?: 0) <= (profile_checked_at ?: 0)) return merged
    return merged.copy(name = previous.name, major = previous.major, year = previous.year,
        profile_checked_at = previous.profile_checked_at)
}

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
            lms = value.lms?.let { lms ->
                lms.copy(favorite_course_ids = null, lecture_detail_course_ids = null, observedAt = null,
                    announcementSyncedAt = null, announcementReconciledAt = null,
                    courses = lms.courses.map { it.copy(term = null) },
                    tasks = lms.tasks.map { it.copy(activity_at = null, due_at = null, is_submitted = null) })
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

enum class PortalAcademicSection { Timetable, Grades, Credits }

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
    fun cached(serverUrl: String, studentId: String? = null): DevicePortalData?
    fun save(serverUrl: String, value: DevicePortalData)
    fun saveAcademicSync(serverUrl: String, value: DevicePortalData): DevicePortalData =
        value.mergeAcademicSync(cached(serverUrl, value.student_id)).also { save(serverUrl, it) }
    suspend fun saveLmsSync(serverUrl: String, value: DevicePortalData) = save(serverUrl, value)
    fun editLms(serverUrl: String, studentId: String, edit: (DeviceLmsData) -> DeviceLmsData): DevicePortalData? {
        val old = cached(serverUrl, studentId) ?: return null
        val lms = old.lms ?: return null
        return old.copy(lms = edit(lms), synced_at = old.synced_at + 1).also { save(serverUrl, it) }
    }
    fun clear(serverUrl: String)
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
    suspend fun courseContent(studentId: String, courseId: Int): LmsCourseContent =
        throw UnsupportedOperationException("이 환경에서는 학교 LMS 원문에서 강의 목록을 확인해주세요.")
    suspend fun courseAssignments(studentId: String, courseId: Int): List<LmsAssignmentGroup> =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 과제 목록을 확인해주세요.")
    suspend fun courseAnnouncements(studentId: String, courseId: Int): List<LmsCourseAnnouncement> =
        throw IllegalArgumentException("이 환경에서는 학교 LMS에서 공지 목록을 확인해주세요.")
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
