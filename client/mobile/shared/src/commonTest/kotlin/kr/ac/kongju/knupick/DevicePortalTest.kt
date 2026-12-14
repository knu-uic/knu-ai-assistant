package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.*
import kr.ac.kongju.knupick.ui.LmsCourseSection
import kr.ac.kongju.knupick.ui.defaultExpandedWeeklyModuleId
import kr.ac.kongju.knupick.ui.findCourseItem
import kr.ac.kongju.knupick.ui.weeklyModulesForDisplay
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class DevicePortalTest {
    @Test fun lateAcademicSectionKeepsTheOtherSectionsAndNewerProfile() {
        val identity = DevicePortalData("1234", "학생", "학과", 2, synced_at = 20, profile_checked_at = 10)
        val timetable = JsonArray(listOf(JsonPrimitive("timetable")))
        val grades = JsonObject(mapOf("grades" to JsonPrimitive("updated")))
        val previous = identity.copy(year = 3, timetable = timetable, synced_at = 50, profile_checked_at = 40)
        val next = identity.copy(cumulative_grades = grades).mergeAcademicSync(previous)
        assertEquals(timetable, next.timetable)
        assertEquals(grades, next.cumulative_grades)
        assertEquals(3, next.year)
        assertEquals(40L, next.profile_checked_at)
        assertEquals(51L, next.synced_at)
    }

    @Test fun cachedCounselingRecordsFilterImmediatelyByTheSelectedDates() {
        val first = PortalCounselingRecord("첫 상담", counseling_date = "2026-03-07", applied_date = "2026-03-06")
        val noCounselingDate = PortalCounselingRecord("신청만 한 상담", applied_date = "2026-03-21")
        val later = PortalCounselingRecord("다른 달 상담", counseling_date = "2026-04-02")
        val undated = PortalCounselingRecord("날짜 미표시")
        val history = PortalCounselingHistory(true, from = "2026-01-01", to = "2026-11-27",
            items = listOf(first, noCounselingDate, later, undated))

        assertEquals(listOf(first, noCounselingDate), history.recordsIn("2026-03-07", "2026-03-21"))
        assertEquals(listOf(later), history.recordsIn("2026-04-01", "2027-01-01"))
        assertTrue(history.recordsIn("2026-03-06", "2026-03-06").isEmpty())
        assertTrue(history.recordsIn("2026-03-07", "2026-03-06").isEmpty())
        assertEquals(history.items, history.recordsIn(history.from, history.to))
    }

    @Test fun narrowingTheQueryKeepsPreviouslyStoredCounselingAndItsOriginalRange() {
        val older = PortalCounselingRecord("이전 상담", counseling_date = "2025-01-20", portal_key = "older")
        val current = PortalCounselingRecord("최근 상담", counseling_date = "2026-09-10", portal_key = "current")
        val wide = PortalCounselingHistory(true, from = "2025-01-01", to = "2026-11-27", items = listOf(older, current))
        val changed = current.copy(status = "완료")
        val narrow = PortalCounselingHistory(true, from = "2026-09-01", to = "2026-11-27", items = listOf(changed))
            .retaining(wide)

        assertEquals(listOf(changed), narrow.recordsIn(narrow.from, narrow.to))
        assertEquals(setOf(older, changed), narrow.recordsIn(wide.from, wide.to).toSet())
        assertEquals(wide.from, narrow.selectionFor(older)?.from)
        assertTrue(narrow.covers(wide.from, wide.to))
        val empty = PortalCounselingHistory(true, from = "2026-10-01", to = "2026-10-10").retaining(narrow)
        assertTrue(empty.items.isEmpty())
        assertEquals(setOf(older, changed), empty.recordsIn(wide.from, wide.to).toSet())
        assertEquals(listOf(changed), wide.copy(items = listOf(changed)).retaining(empty).recordsIn(wide.from, wide.to))
    }

    @Test fun cachedCounselingQueueKeepsFiftyAndDoesNotRotateOnTheSameQuery() {
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val entries = List(55) { index ->
            PortalCounselingRecord("상담 $index", counseling_date = (start + index.days).toString().take(10),
                portal_key = "row-$index")
        }
        val history = PortalCounselingHistory(true, from = "2026-01-01", to = "2026-03-01", items = entries)
        val capped = history.retaining(null)
        assertEquals(entries.takeLast(50), capped.items)
        assertFalse(capped.covers(history.from, history.to))
        assertEquals(capped, history.retaining(capped))
    }

    @Test fun counselingMenuUsesTheSchoolAccountWithoutAServerConnection() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val student = snapshot().student_id
        val sessions = MemorySessionStore()
        val calls = mutableListOf<String>()
        val native = object : DevicePortalClient by Native(snapshot()), DeviceCounselingClient {
            private fun track(server: String, owner: String, action: String) {
                assertEquals(student, owner)
                assertEquals(sessions.serverUrl, server)
                calls += action
            }
            override suspend fun counselingOptions(server: String, student: String, advisor: CounselingAdvisor?, mode: String): CounselingOptions {
                track(server, student, "options")
                return CounselingOptions(success = true, advisors = listOf(CounselingAdvisor("교수")))
            }
            override suspend fun counselingAdvisors(server: String, student: String, refresh: Boolean): CounselingAdvisors {
                track(server, student, if (refresh) "refresh" else "directory")
                return CounselingAdvisors(true, advisors = listOf(CounselingAdvisor("교수", source = CounselingAdvisorSource.Department)))
            }
            override suspend fun searchCounselingAdvisors(server: String, student: String, name: String): CounselingAdvisors {
                track(server, student, "search")
                assertEquals("김상담", name)
                return CounselingAdvisors(true, advisors = listOf(CounselingAdvisor(name, source = CounselingAdvisorSource.General)))
            }
            override suspend fun counselingHistory(server: String, student: String): CounselingRequests {
                track(server, student, "history")
                return CounselingRequests(emptyList())
            }
            override suspend fun cachedPortalCounselingHistory(server: String, student: String): PortalCounselingHistory? {
                track(server, student, "cached-portal-history")
                return null
            }
            override suspend fun portalCounselingHistory(
                server: String, student: String, from: String?, to: String?,
                onHistory: (PortalCounselingHistory) -> Unit,
            ): PortalCounselingHistory {
                track(server, student, "portal-history")
                assertEquals("2022-01-01", from)
                assertEquals("2026-11-27", to)
                return PortalCounselingHistory(true, from = requireNotNull(from), to = requireNotNull(to),
                    items = listOf(PortalCounselingRecord("학교 포털 교수", status = "완료"))).also(onHistory)
            }
            override suspend fun portalCounselingDetail(
                server: String, student: String, selection: PortalCounselingSelection,
            ): PortalCounselingDetail {
                track(server, student, "portal-detail")
                assertEquals("exact-record", selection.record.portal_key)
                return PortalCounselingDetail(true, reply = "상담 내용")
            }
            override fun portalCounselingCancellations(server: String, student: String) =
                kotlinx.coroutines.flow.flowOf(mapOf("exact-record" to CounselingCancellation(CounselingCancellationStatus.Unconfirmed)))
                    .also { track(server, student, "cancellation-status") }
            override suspend fun cancelPortalCounseling(server: String, student: String, selection: PortalCounselingSelection) {
                track(server, student, "cancel")
                assertEquals("exact-record", selection.record.portal_key)
            }
            override suspend fun checkPortalCounselingCancellation(server: String, student: String, portalKey: String) {
                track(server, student, "check-cancel")
                assertEquals("exact-record", portalKey)
            }
            override suspend fun submitCounseling(server: String, student: String, application: CounselingApplication): CounselingReceipt {
                track(server, student, "submit")
                return CounselingReceipt("verification_required")
            }
            override suspend fun verifyCounseling(server: String, student: String, id: String): CounselingReceipt {
                track(server, student, "verify")
                return CounselingReceipt("submitted")
            }
        }
        val client = HttpClient(MockEngine { request ->
            assertFalse(request.url.encodedPath.contains("counseling"))
            respondError(HttpStatusCode.ServiceUnavailable)
        })
        val controller = AppController(KnuApi(client, sessions), allowLocalHttp = true, devicePortal = native)
        try {
            assertFalse(controller.state.value.knuServerConnected)
            assertTrue(controller.counselingOnDevice)
            assertEquals(CounselingAdvisorSource.Department, controller.counselingAdvisors(false).advisors.single().source)
            assertTrue(controller.counselingAdvisors(true).success)
            assertEquals("김상담", controller.searchCounselingAdvisors("김상담").advisors.single().name)
            assertEquals("교수", controller.counselingOptions(null, "online").advisors.single().name)
            assertTrue(controller.counselingHistory().items.isEmpty())
            assertNull(controller.cachedPortalCounselingHistory())
            assertEquals("완료", controller.portalCounselingHistory("2022-01-01", "2026-11-27").items.single().status)
            assertEquals("상담 내용", controller.portalCounselingDetail(PortalCounselingSelection(
                PortalCounselingRecord("포털 교수", portal_key = "exact-record"), "2022-01-01", "2026-11-27",
            )).reply)
            controller.cancelPortalCounseling(PortalCounselingSelection(
                PortalCounselingRecord("포털 교수", status = "신청", portal_key = "exact-record"), "2022-01-01", "2026-11-27",
            ))
            assertEquals(CounselingCancellationStatus.Unconfirmed,
                controller.portalCounselingCancellations().first()["exact-record"]?.status)
            controller.checkPortalCounselingCancellation("exact-record")
            assertEquals("verification_required", controller.submitCounseling(
                CounselingApplication("교수", "online", "제목", "내용", listOf("진로")),
            ).status)
            assertEquals("submitted", controller.confirmCounseling("receipt").status)
            assertEquals(listOf("directory", "refresh", "search", "options", "history", "cached-portal-history",
                "portal-history", "portal-detail", "cancel", "cancellation-status", "check-cancel", "submit", "verify"), calls)
        } finally {
            controller.close()
            client.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun weeklyLearningLinkOpensTheExactAvailableModuleItem() {
        val resource = LmsLearningItem("42", "수업 자료", "https://knulms.kongju.ac.kr/courses/7/modules/items/42",
            "file", externalTool = true)
        val first = LmsLearningModule("1", "1주차", listOf(resource.copy(id = "41")))
        val second = LmsLearningModule("2", "2주차", listOf(resource))
        fun state(module: LmsLearningModule) = AppState(lmsCourseContents = mapOf(7 to LmsCourseContent(7, listOf(first, module))))
        val opened = assertNotNull(state(second).findCourseItem(7, LmsCourseSection.Weekly, 42))
        assertEquals("2", opened.moduleId)
        assertEquals("2주차", opened.moduleTitle)
        assertEquals(resource.url, opened.page.url)
        assertTrue(opened.page.directPlayer)
        assertNull(state(second).findCourseItem(8, LmsCourseSection.Weekly, 42))
        assertNull(state(second.copy(locked = true)).findCourseItem(7, LmsCourseSection.Weekly, 42))
        assertNull(state(second.copy(items = listOf(resource.copy(locked = true)))).findCourseItem(7, LmsCourseSection.Weekly, 42))
        assertEquals(0, opened.listIndex)
        assertEquals(1, state(second).findCourseItem(7, LmsCourseSection.Weekly, 41)?.listIndex)
    }

    @Test fun weeklyModulesOrderLatestFirstAndExpandNewestAvailableModule() {
        val item = LmsLearningItem("41", "강의", "https://knulms.kongju.ac.kr/courses/7/modules/items/41", "file")
        val week1 = LmsLearningModule("1", "1주차", listOf(item))
        val week2 = LmsLearningModule("2", "2주차", listOf(item.copy(id = "42")))
        val futureEmpty = LmsLearningModule("3", "3주차", emptyList())
        val futureLocked = LmsLearningModule("4", "4주차", listOf(item.copy(id = "44")), locked = true)

        assertEquals(listOf("4", "3", "2", "1"), weeklyModulesForDisplay(listOf(week1, week2, futureEmpty, futureLocked)).map { it.id })
        assertEquals("2", defaultExpandedWeeklyModuleId(listOf(week1, week2, futureEmpty, futureLocked)))
        assertEquals("3", defaultExpandedWeeklyModuleId(listOf(futureEmpty, futureLocked)))
        assertEquals("4", defaultExpandedWeeklyModuleId(listOf(futureLocked)))
        assertNull(defaultExpandedWeeklyModuleId(emptyList()))
    }

    @Test fun scopedTodoRefreshKeepsOtherCoursesAndOnlyRemovesConfirmedLectures() {
        val courses = listOf(LmsCourse(7, "A"), LmsCourse(8, "B"))
        val notice = LmsTask(-1, "notice", "공지", course_name = "A", external_id = "announcement:1")
        val oldLecture = LmsTask(-2, "lecture", "수강 완료", course_name = "A",
            url = "https://knulms.kongju.ac.kr/courses/7/modules/items/4", external_id = "lecture_item:7:4")
        val otherLecture = oldLecture.copy(course_name = "B",
            url = "https://knulms.kongju.ac.kr/courses/8/modules/items/5", external_id = "lecture_item:8:5")
        val assignment = LmsTask(-3, "assignment", "새 과제", course_name = "A", external_id = "assignment:3")
        val older = DeviceLmsData(courses, listOf(notice, oldLecture, otherLecture), lecture_detail_course_ids = listOf(8),
            announcementSyncedAt = 100L, announcementReconciledAt = 80L)
        val tasks = older.withRefreshedTasks(setOf(7), setOf("assignment", "quiz"),
            listOf(assignment, assignment.copy(course_name = "B", external_id = "assignment:8")))
        assertEquals(setOf("announcement:1", "assignment:3", "lecture_item:7:4", "lecture_item:8:5"),
            tasks.tasks.map { it.external_id }.toSet())
        val watched = tasks.withRefreshedTasks(setOf(7), setOf("lecture"), emptyList())
        assertEquals(setOf("announcement:1", "assignment:3", "lecture_item:8:5"), watched.tasks.map { it.external_id }.toSet())
        assertEquals(100L, watched.announcementSyncedAt)
        assertEquals(80L, watched.announcementReconciledAt)
        val roster = watched.withRefreshedCourses(DeviceLmsData(courses.take(1), emptyList()).withFavoriteIds(setOf(7)))
        assertEquals(setOf(7), roster.favoriteIds())
        assertNull(roster.announcementSyncedAt)
        assertEquals(setOf("announcement:1", "assignment:3"), roster.tasks.map { it.external_id }.toSet())
    }

    @Test fun refreshingOnePortalCategoryKeepsOtherCategoriesAndCourses() {
        val board = PortalBoardCategory.Board
        val reports = PortalBoardCategory.Reports
        val notes = PortalBoardCategory.LectureNotes
        val cachedReport = PortalBoardPost("5", "기존 리포트")
        val before = PortalBoardsSnapshot(2026, 2, mapOf(
            7 to mapOf(board to emptyList(), notes to emptyList()),
            8 to mapOf(board to emptyList(), reports to listOf(cachedReport))),
            reportsCheckedAt = mapOf(8 to 300L))
        val scope = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(reports to emptyList())), incomplete = true)
        val after = before.withRefreshedCategory(scope, reports)
        assertEquals(setOf(board, reports, notes), after.courses[7]?.keys)
        assertEquals(listOf(cachedReport), after.courses[8]?.get(reports))
        assertEquals(300L, after.reportsCheckedAt[8])
        val nextTerm = after.withRefreshedCategory(scope.copy(year = 2027, semester = 1), reports)
        assertEquals(setOf(reports), nextTerm.courses[7]?.keys)
        assertNull(nextTerm.courses[8])
        assertTrue(nextTerm.incomplete)
    }

    @Test fun reportObservationRequiresEachFavoriteCourseAndCountsEmptyLists() {
        val category = PortalBoardCategory.Reports
        val lms = DeviceLmsData(listOf(LmsCourse(7, "A"), LmsCourse(8, "B")), emptyList(),
            favorite_course_ids = listOf(7, 8), observedAt = 500)
        val first = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(category to emptyList())),
            reportsCheckedAt = mapOf(7 to 300L))
        val second = PortalBoardsSnapshot(2026, 2, mapOf(8 to mapOf(category to emptyList())),
            reportsCheckedAt = mapOf(8 to 400L))
        val initial = snapshot().copy(lms = lms, portal_boards = first)
        assertNull(initial.reportsObservedAt())
        val checked = first.withRefreshedCategory(second, category)
        assertEquals(300L, initial.copy(portal_boards = checked).reportsObservedAt())
        assertNull(initial.copy(portal_boards = checked.withRefreshedCategory(
            second.copy(semester = 1), category)).reportsObservedAt())
    }

    private fun snapshot(sid: String = "20260001", time: Long = 1000) = DevicePortalData(
        sid, "시험 학생", "컴퓨터공학과", 1,
        timetable = Json.parseToJsonElement("""[{"rows":[["교시","월요일"],["1교시","자료구조"]]}]"""),
        grade_distribution = buildJsonObject { put("summary", "성적분포") },
        cumulative_grades = buildJsonObject { put("grids", buildJsonObject { put("test", "원문 값") }) },
        graduation_credits = buildJsonObject { put("총학점", "18") }, synced_at = time,
        lms = DeviceLmsData(listOf(LmsCourse(7, "수업")), listOf(LmsTask(-1, "assignment", "과제", external_id = "assignment:7"))),
    )
    private class Native(var value: DevicePortalData? = null) : DevicePortalClient {
        override var supportsCanvasTokens = false
        override var supportsTimetableTermLookup = false
        val timetableLookups = mutableMapOf<TimetableTerm, CompletableDeferred<JsonElement>>()
        val timetableReads = mutableListOf<TimetableTerm>()
        val savedTimetables = mutableMapOf<Pair<String, TimetableTerm>, JsonElement>()
        override suspend fun lookupTimetable(studentId: String, term: TimetableTerm): JsonElement {
            timetableReads += term
            return timetableLookups.getValue(term).await()
        }
        override suspend fun cachedTimetable(serverUrl: String, studentId: String, term: TimetableTerm) =
            savedTimetables[studentId to term]
        override suspend fun saveTimetable(serverUrl: String, studentId: String, term: TimetableTerm, data: JsonElement) {
            savedTimetables[studentId to term] = data
        }
        var canvas: CanvasAccessToken? = null
        var canvasIssued = 0
        var canvasGate: CompletableDeferred<Unit>? = null
        override fun canvasAccessToken(studentId: String) = canvas
        override suspend fun replaceCanvasToken(studentId: String, expected: CanvasAccessToken?, value: CanvasAccessToken?) {
            if (canvas == expected) canvas = value
        }
        override suspend fun ensureCanvasToken(studentId: String, onStep: (String) -> Unit) {
            canvasGate?.await()
            if (supportsCanvasTokens && canvas == null) {
                canvasIssued++
                canvas = CanvasAccessToken("device-token", 10)
            }
        }
        var inboxResponse = CompletableDeferred<LmsInboxPage>()
        val conversationResponse = CompletableDeferred<LmsInboxConversation>()
        var inboxReads = 0
        var inboxSaves = 0
        var conversationSaves = 0
        var courseRefreshes = 0
        override suspend fun lmsInbox(studentId: String, nextPage: String?, previous: List<LmsInboxEntry>): LmsInboxPage {
            inboxReads++
            return inboxResponse.await().also { inboxSaves++ }
        }

        override suspend fun lmsConversation(studentId: String, conversationId: Long): LmsInboxConversation =
            conversationResponse.await().also { conversationSaves++ }

        override suspend fun refreshLmsCourses(serverUrl: String, studentId: String) {
            courseRefreshes++
        }
        var pending = CompletableDeferred<DevicePortalData>()
        var publishPartial: ((DevicePortalData) -> Unit)? = null
        var calls = 0; var clears = 0; var saves = 0; var authentications = 0
        var profileReads = 0
        var profileResult: DevicePortalData? = null
        var syncFailure: Exception? = null
        var authenticationFailure: Exception? = null
        val academicGates = mutableMapOf<PortalAcademicSection, CompletableDeferred<DevicePortalData>>()
        val academicReads = mutableListOf<PortalAcademicSection>()
        var academicBatches = 0
        val recoveries = mutableListOf<Pair<Set<AcademicField>, Boolean>>()
        var cookie: String? = "fixture-session"
        var schoolPassword: String? = null
        val schoolPasswordReads = mutableListOf<Pair<String, String>>()
        var invitations = emptyList<LmsCourseInvitation>()
        var invitationFailure = false
        val invitationResponses = mutableListOf<Pair<Long, LmsInvitationDecision>>()
        var favoriteFailure = false
        var favoriteWriteGate: CompletableDeferred<Unit>? = null
        var rejectedFavoriteIds = emptySet<Int>()
        var schoolFavorites = value?.lms?.favoriteIds().orEmpty()
        val favoriteChanges = mutableListOf<Pair<Int, Boolean>>()
        override fun cached(serverUrl: String, studentId: String?) = value?.takeIf { studentId == null || it.student_id == studentId }
        override fun save(serverUrl: String, value: DevicePortalData) { this.value = value; saves++ }
        override fun clear(serverUrl: String) { value = null; clears++ }
        override fun cancel() { pending.cancel() }
        override suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData {
            calls++; onStep("시간표 동기화 중…")
            syncFailure?.let { throw it }
            return pending.await()
        }
        override suspend fun synchronizeProfile(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData? {
            profileReads++
            return profileResult
        }
        override suspend fun synchronizeAll(
            studentId: String, password: String?, onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
        ): DevicePortalData {
            publishPartial = onPartial
            return try {
                synchronize(studentId, password, onStep)
            } finally {
                publishPartial = null
            }
        }
        override suspend fun recoverSchoolData(
            previous: DevicePortalData, fields: Set<AcademicField>, includeLms: Boolean, password: String?,
            onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
            prepareLms: (suspend (suspend () -> Unit) -> Unit)?,
        ): DevicePortalData {
            recoveries += fields to includeLms
            return super.recoverSchoolData(previous, fields, includeLms, password, onStep, onPartial, prepareLms)
        }
        override suspend fun synchronizeAcademic(
            studentId: String, section: PortalAcademicSection, onStep: (String) -> Unit,
        ): DevicePortalData {
            academicReads += section
            return academicGates[section]?.await() ?: super.synchronizeAcademic(studentId, section, onStep)
        }
        override suspend fun synchronizeAcademicBatch(
            studentId: String, first: PortalAcademicSection?, nextSection: () -> PortalAcademicSection?,
            onStep: (String) -> Unit, onSection: (PortalAcademicSection?, DevicePortalData) -> Unit, password: String?,
        ) {
            academicBatches++
            super.synchronizeAcademicBatch(studentId, first, nextSection, onStep, onSection, password)
        }
        override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin {
            authentications++
            authenticationFailure?.let { throw it }
            return DevicePortalLogin(studentId, requireNotNull(cookie))
        }
        override suspend fun lmsSessionCookie(): String? = cookie
        override suspend fun savedSchoolPassword(serverUrl: String, studentId: String): String? {
            schoolPasswordReads += serverUrl to studentId
            return schoolPassword
        }
        override suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit): DevicePortalData =
            synchronize(previous.student_id, password, onStep).copy(synced_at = previous.synced_at + 1)
        override suspend fun courseContent(studentId: String, courseId: Int) = LmsCourseContent(courseId, emptyList())
        override suspend fun courseAssignments(studentId: String, courseId: Int) = emptyList<LmsAssignmentGroup>()
        var cachedNotices: CourseListSnapshot<List<LmsCourseAnnouncement>>? = null
        var announcementReads = 0
        var announcementResponse: CompletableDeferred<List<LmsCourseAnnouncement>>? = null
        override suspend fun cachedCourseAnnouncements(server: String, student: String, course: LmsCourse) = cachedNotices
        override suspend fun courseAnnouncements(studentId: String, courseId: Int): List<LmsCourseAnnouncement> {
            announcementReads++
            return announcementResponse?.await().orEmpty()
        }
        override suspend fun courseInvitations(studentId: String) = invitations
        override suspend fun courseFavoriteIds(studentId: String) = schoolFavorites
        override suspend fun setCourseFavorite(studentId: String, courseId: Int, selected: Boolean): Set<Int> {
            favoriteChanges += courseId to selected
            favoriteWriteGate?.await()
            if (favoriteFailure || courseId in rejectedFavoriteIds) throw IllegalArgumentException("학교 LMS 요청 실패")
            schoolFavorites = if (selected) schoolFavorites + courseId else schoolFavorites - courseId
            return schoolFavorites
        }
        override suspend fun respondToCourseInvitation(studentId: String, invitation: LmsCourseInvitation, decision: LmsInvitationDecision) {
            invitationResponses += invitation.enrollmentId to decision
            if (invitationFailure) throw IllegalArgumentException("학교 LMS 입력 오류")
            invitations = invitations - invitation
        }
    }
    private class Fixture(
        cached: DevicePortalData? = null, loggedIn: Boolean = false, var offline: Boolean = false,
        interestStore: InterestSettingsStore? = null,
        val uploadsStore: DevicePortalUploadStore = MemoryDevicePortalUploadStore(),
        schoolClock: Clock = Clock.System,
        savedPassword: String? = null,
        enableCanvasTokens: Boolean = false,
        serverUrl: String = "https://knu.example.test",
        inboxTimeSource: TimeSource = TimeSource.Monotonic,
    ) {
        val native = Native(cached).apply {
            schoolPassword = savedPassword
            supportsCanvasTokens = enableCanvasTokens
        }
        var uploadStatus = HttpStatusCode.OK
        var rejectOldToken = false
        var remoteInterests = RemoteInterestSettings(0, emptyList())
        val requests = mutableListOf<Pair<String, JsonObject?>>()
        val lmsObservations = mutableListOf<String?>()
        var chatStream: (suspend MockRequestHandleScope.(JsonObject) -> HttpResponseData)? = null
        var schoolCredentialsLinked = false
        var profile = Profile(student_id = "20260001", name = "서버 프로필", major = "학과", portal_linked = false)
        var remoteAcademic: AcademicSnapshot? = null
        val academicStreams = mutableListOf<ByteChannel>()
        val json = Json { encodeDefaults = true }
        val store = MemorySessionStore(serverUrl).apply { if (loggedIn) token = "existing-token" }
        var remoteCanvas: CanvasAccessToken? = null
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = Dispatchers.Main
            addHandler { r ->
                val path = r.url.encodedPath
                val body = (r.body as? TextContent)?.text?.takeIf { it.isNotEmpty() }?.let { json.parseToJsonElement(it).jsonObject }
                requests += path to body
                if (path == "/api/me/portal/device-data") lmsObservations += r.headers["X-KNU-LMS-Observed-At"]
                if (offline) return@addHandler respond("{}", HttpStatusCode.ServiceUnavailable)
                if (rejectOldToken && r.headers[HttpHeaders.Authorization] == "Bearer existing-token") {
                    return@addHandler respond("{}", HttpStatusCode.Unauthorized)
                }
                if (path == "/api/chat/stream") chatStream?.let { return@addHandler it(requireNotNull(body)) }
                if (path == "/api/me/academic/events") {
                    val stream = ByteChannel(autoFlush = true)
                    stream.writeStringUtf8("data: changed\n\n")
                    academicStreams += stream
                    return@addHandler respond(stream, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
                val text = when (path) {
                    "/api/auth/portal-login" -> json.encodeToString(TokenResponse("new-token"))
                    "/api/auth/device-login" -> json.encodeToString(TokenResponse("new-token"))
                    "/api/auth/canvas-login" -> json.encodeToString(TokenResponse("new-token"))
                    "/api/auth/canvas-token" -> {
                        val offered = body?.get("credential")?.let {
                            json.decodeFromJsonElement(CanvasAccessToken.serializer(), it)
                        }
                        if (offered != null && offered.issuedAt > (remoteCanvas?.issuedAt ?: -1)) remoteCanvas = offered
                        buildJsonObject {
                            remoteCanvas?.let { put("credential", json.encodeToJsonElement(CanvasAccessToken.serializer(), it)) }
                        }.toString()
                    }
                    "/api/auth/school-credentials" -> {
                        if (r.method == HttpMethod.Put) schoolCredentialsLinked = true
                        json.encodeToString(SchoolCredentialsStatus(schoolCredentialsLinked))
                    }
                    "/api/me/interest-settings" -> json.encodeToString(remoteInterests)
                    "/api/me/academic" -> json.encodeToString(requireNotNull(remoteAcademic))
                    "/api/me", "/api/me/portal/device-data" -> {
                        if (path.endsWith("device-data") && uploadStatus != HttpStatusCode.OK) return@addHandler respond("{}", uploadStatus)
                        json.encodeToString(profile)
                    }
                    "/api/me/home" -> json.encodeToString(HomeData())
                    "/api/notices" -> json.encodeToString(NoticePage())
                    "/api/me/timetable" -> json.encodeToString(TimetableResponse())
                    "/api/me/portal" -> json.encodeToString(PortalData())
                    "/api/me/lms/tasks" -> json.encodeToString(TaskPage())
                    "/api/me/lms/courses" -> json.encodeToString(CoursePage())
                    "/api/me/llm/accounts" -> json.encodeToString(AccountPage())
                    "/api/chat/models" -> json.encodeToString(ChatModels())
                    "/api/me/conversations" -> json.encodeToString(ConversationPage())
                    else -> "{}"
                }
                respond(text, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }))
        val controller = AppController(KnuApi(client, store, uploadsStore, Dispatchers.Main),
            true, native, interestStore = interestStore, schoolClock = schoolClock, inboxTimeSource = inboxTimeSource)
        fun login() { controller.login("20260001", "not-persisted") }
        fun uploads() = requests.filter { it.first.endsWith("portal/device-data") }
    }

    @Test fun canvasTokenIsRestoredBeforeThePhoneIssuesAnotherOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(enableCanvasTokens = true)
        val token = CanvasAccessToken("server-token", 20)
        f.remoteCanvas = token
        try {
            f.login()
            runCurrent()
            assertTrue(f.controller.state.value.authenticated)
            assertEquals(token, f.native.canvas)
            assertEquals(0, f.native.canvasIssued)
        } finally { f.controller.close(); f.client.close(); Dispatchers.resetMain() }
    }

    @Test fun schoolOnlyLoginKeepsTheLmsWhenTheServerIsAddedAndUsesTheNewerToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(enableCanvasTokens = true, serverUrl = "")
        try {
            f.login()
            runCurrent()
            f.native.pending.complete(snapshot())
            runCurrent()
            assertTrue(f.controller.state.value.authenticated)
            assertTrue(f.requests.isEmpty())
            assertEquals(1, f.native.canvasIssued)
            f.native.cookie = null
            f.remoteCanvas = CanvasAccessToken("newer-server-token", 20)
            f.controller.configureServer("https://knu.example.test")
            runCurrent()
            assertTrue(f.controller.state.value.authenticated)
            assertEquals(snapshot().lms?.tasks, f.controller.state.value.tasks)
            assertTrue(f.requests.any { it.first == "/api/auth/canvas-login" })
            assertEquals(f.remoteCanvas, f.native.canvas)
            assertEquals(1, f.native.authentications)
        } finally { f.controller.close(); f.client.close(); Dispatchers.resetMain() }
    }

    @Test fun deviceRegistersTheSharedCredentialBeforeChatWithoutUserInput() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(snapshot(), loggedIn = true, savedPassword = "saved-device-password")
        lateinit var conversationId: String
        f.chatStream = { body ->
            conversationId = body.getValue("conversation_id").jsonPrimitive.content
            assertFalse("password" in body)
            assertTrue(f.schoolCredentialsLinked)
            val messages = listOf(ChatMessage("user", "오늘 할 일"), ChatMessage("assistant", "새 리포트"))
            val answer = ChatResponse("새 리포트", Conversation(conversationId, "오늘 할 일", "school", 2,
                "2026-11-26T01:00:00Z", "2026-11-26T01:00:00Z", messages))
            respond("event: step\ndata: {\"label\":\"학교 계정을 다시 연결하고 있어요…\"}\n\n" +
                "event: answer\ndata: " + f.json.encodeToString(answer) + "\n\nevent: done\ndata: {}\n\n",
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        try {
            runCurrent()
            assertTrue(f.controller.state.value.knuServerConnected)
            val enrollment = f.requests.filter { it.first == "/api/auth/school-credentials" }.map { it.second }
            assertEquals(listOf(null, buildJsonObject {
                put("password", "saved-device-password")
                put("replace", false)
            }), enrollment)
            f.controller.ask("오늘 할 일")
            runCurrent()
            assertEquals(listOf(f.store.serverUrl to "20260001"), f.native.schoolPasswordReads)
            assertEquals(enrollment.size, f.requests.count { it.first == "/api/auth/school-credentials" })
            assertEquals(listOf("/api/chat/stream"),
                f.requests.map { it.first }.filter { it.startsWith("/api/chat/") && it != "/api/chat/models" })
            assertEquals(listOf("오늘 할 일", "새 리포트"), f.controller.state.value.messages.map { it.content })
            assertEquals(conversationId, f.controller.state.value.conversationId)
            assertFalse(f.controller.state.value.busy)
        } finally {
            f.controller.close()
            f.client.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun restoresEncryptedStoreContractBeforeNetworkAndKeepsDataOffline() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot(); val f = Fixture(saved, loggedIn = true, offline = true)
        try {
            assertEquals(saved.timetable, f.controller.state.value.timetable)
            assertEquals(saved.synced_at, f.controller.state.value.devicePortalStoredAt)
            runCurrent()
            assertTrue(f.controller.state.value.authenticated)
            assertEquals(saved.portal(), f.controller.state.value.portal)
            assertEquals(saved.lms!!.tasks, f.controller.state.value.tasks)
            assertEquals(saved.lms.courses, f.controller.state.value.courses)
            assertFalse(f.controller.state.value.knuServerConnected)
            assertEquals(0, f.native.calls)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun schoolProfileRefreshWindowUsesKoreanDatesAroundBothSemesterStarts() {
        val saved = snapshot()
        fun eligible(iso: String) = saved.needsSchoolProfileRefresh(Instant.parse(iso))
        assertFalse(eligible("2028-02-22T14:59:59Z"))
        assertTrue(eligible("2028-02-22T15:00:00Z"))
        assertTrue(eligible("2028-03-08T14:59:59Z"))
        assertFalse(eligible("2028-03-08T15:00:00Z"))
        assertFalse(eligible("2028-08-24T14:59:59Z"))
        assertTrue(eligible("2028-08-24T15:00:00Z"))
        assertTrue(eligible("2028-09-08T14:59:59Z"))
        assertFalse(eligible("2028-09-08T15:00:00Z"))
    }

    @Test fun reopeningDuringSemesterStartRefreshesOnlyTheProfileAfterTwentyFourHours() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val checkedAt = Instant.parse("2027-02-28T00:00:00Z")
        var now = checkedAt + 1.days - 1.milliseconds
        val clock = object : Clock { override fun now() = now }
        val saved = snapshot().copy(profile_checked_at = checkedAt.toEpochMilliseconds())
        val f = Fixture(saved, serverUrl = "", schoolClock = clock)
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(0, f.native.profileReads)

            f.controller.setForeground(false)
            now += 1.milliseconds
            f.native.profileResult = DevicePortalData(saved.student_id, saved.name, "새 학과", 2,
                synced_at = now.toEpochMilliseconds(), profile_checked_at = now.toEpochMilliseconds())
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.profileReads)
            assertEquals("새 학과", f.controller.state.value.profile?.major)
            assertEquals(2, f.controller.state.value.profile?.year)
            assertEquals(saved.timetable, f.controller.state.value.timetable)
            assertEquals(saved.portal(), f.controller.state.value.portal)
            assertEquals(saved.lms?.courses, f.controller.state.value.courses)

            f.controller.setForeground(false)
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.profileReads)

            f.controller.setForeground(false)
            now += 30.days
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.profileReads)
            assertTrue(f.native.academicReads.isEmpty())
            assertTrue(f.native.recoveries.isEmpty())
            assertEquals(0, f.native.calls)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun openingGradesRefreshesOnlyTheFieldThatHasReachedTwentyFourHours() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val observedAt = Instant.parse("2027-02-28T00:00:00Z")
        var now = observedAt + 1.days - 1.milliseconds
        val clock = object : Clock { override fun now() = now }
        val saved = snapshot().copy(academic_observations = mapOf(
            AcademicField.GradeDistribution to AcademicObservation((observedAt + 1.days / 2).toEpochMilliseconds()),
            AcademicField.CumulativeGrades to AcademicObservation(observedAt.toEpochMilliseconds()),
            AcademicField.GraduationCredits to AcademicObservation((observedAt - 2.days).toEpochMilliseconds(), from_server = true),
        ))
        val f = Fixture(saved, serverUrl = "", schoolClock = clock)
        try {
            f.controller.setForeground(true)
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Grades, true)
            runCurrent()
            assertTrue(f.native.recoveries.isEmpty())

            f.controller.setAcademicScreenVisible(PortalAcademicSection.Grades, false)
            now += 1.milliseconds
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Grades, true)
            runCurrent()
            assertEquals(listOf(setOf(AcademicField.CumulativeGrades) to false), f.native.recoveries)

            val refreshed = buildJsonObject { put("grids", "새 누적성적") }
            f.native.pending.complete(saved.copy(cumulative_grades = refreshed, academic_observations =
                mapOf(AcademicField.CumulativeGrades to AcademicObservation(now.toEpochMilliseconds(), pending = true))))
            runCurrent()
            assertEquals(refreshed, f.controller.state.value.portal.cumulative_grades)
            assertEquals(saved.grade_distribution, f.controller.state.value.portal.grade_distribution)
            assertEquals(saved.graduation_credits, f.controller.state.value.portal.graduation_credits)
            f.controller.setForeground(false)
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.recoveries.size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun manualTimetableRefreshStillRunsDuringTheSemesterWithoutProfileOrOtherSections() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val now = Instant.parse("2027-03-01T00:00:00Z")
        val clock = object : Clock { override fun now() = now }
        val saved = snapshot().copy(profile_checked_at = now.toEpochMilliseconds(), academic_observations =
            mapOf(AcademicField.Timetable to AcademicObservation(now.toEpochMilliseconds())))
        val f = Fixture(saved, serverUrl = "", schoolClock = clock)
        val timetableGate = CompletableDeferred<DevicePortalData>()
        f.native.academicGates[PortalAcademicSection.Timetable] = timetableGate
        try {
            f.controller.setForeground(true)
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Timetable, true)
            runCurrent()
            assertTrue(f.native.recoveries.isEmpty())

            f.controller.refreshAcademic(PortalAcademicSection.Timetable)
            runCurrent()
            assertEquals(listOf(PortalAcademicSection.Timetable), f.native.academicReads)
            timetableGate.complete(saved.copy(year = 2, grade_distribution = null, cumulative_grades = null, graduation_credits = null))
            runCurrent()
            assertEquals(0, f.native.profileReads)
            assertEquals(listOf(PortalAcademicSection.Timetable), f.native.academicReads)
            assertEquals(saved.portal(), f.controller.state.value.portal)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun openingTheTimetableChecksThePortalDefaultWhenTheStoredSemesterIsOlderEvenIfRecentlySaved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val now = Instant.parse("2026-12-10T08:00:00Z")
        val clock = object : Clock { override fun now() = now }
        val older = TimetableTerm(2026, 1)
        val current = TimetableTerm(2026, 2)
        val saved = snapshot().copy(timetable = timetable(older), academic_observations = mapOf(
            AcademicField.Timetable to AcademicObservation((now - 1.milliseconds).toEpochMilliseconds()),
        ))
        val f = Fixture(saved, serverUrl = "", schoolClock = clock)
        try {
            f.native.supportsTimetableTermLookup = true
            f.controller.setForeground(true)
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Timetable, true)
            runCurrent()
            assertEquals(listOf(setOf(AcademicField.Timetable) to false), f.native.recoveries)
            assertEquals(older, f.controller.state.value.timetable.timetableTerm())
            f.native.pending.complete(saved.copy(timetable = timetable(current), academic_observations = mapOf(
                AcademicField.Timetable to AcademicObservation(now.toEpochMilliseconds(), pending = true),
            )))
            runCurrent()
            assertEquals(current, f.controller.state.value.timetable.timetableTerm())
            assertEquals(current, f.native.value?.timetable.timetableTerm())
            assertTrue(f.native.timetableReads.isEmpty())
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Timetable, false)
            f.controller.setAcademicScreenVisible(PortalAcademicSection.Timetable, true)
            runCurrent()
            assertEquals(1, f.native.recoveries.size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun portalReconnectPromptsOnlyForLoginAndResumesTheFailedSection() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val cached = snapshot()
        val f = Fixture(cached, offline = true)
        val controller = f.controller
        try {
            f.native.syncFailure = IllegalArgumentException("학교 포털에 연결하지 못했습니다.")
            controller.refreshAcademic(PortalAcademicSection.Timetable)
            runCurrent()
            assertNull(controller.state.value.schoolReconnectKind)
            assertTrue(controller.state.value.schoolSyncFailed)
            assertEquals(cached.timetable, controller.state.value.timetable)
            assertEquals(0, f.native.authentications)

            f.native.syncFailure = SchoolPortalLoginRequired("학교 로그인 상태가 만료되었습니다.")
            controller.refreshAcademic(PortalAcademicSection.Grades)
            runCurrent()
            assertEquals(PortalAcademicSection.Grades.name, controller.state.value.schoolReconnectKind)

            f.native.syncFailure = null
            f.offline = false
            controller.reconnectSchoolPortal(cached.student_id, "new-password")
            runCurrent()
            assertEquals(1, f.native.authentications)
            assertEquals(PortalAcademicSection.Grades.name, controller.state.value.manualAcademicSyncKind)
            f.native.pending.complete(cached.copy(synced_at = cached.synced_at + 1))
            runCurrent()
            assertFalse(controller.state.value.schoolSyncFailed)
            assertNull(controller.state.value.schoolReconnectKind)
            assertNull(controller.state.value.manualAcademicSyncKind)
            assertTrue(controller.state.value.authenticated)
            assertEquals(0, f.native.clears)
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun aRejectedSavedPasswordOnlyPromptsItsOwnerAndReplacesTheServerCredentialOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot()
        val f = Fixture(saved, loggedIn = true).apply { schoolCredentialsLinked = true }
        val controller = f.controller
        try {
            runCurrent()
            controller.schoolPasswordRejected("https://other.example.test", saved.student_id)
            controller.schoolPasswordRejected(f.store.serverUrl, "20269999")
            assertNull(controller.state.value.schoolReconnectKind)

            controller.schoolPasswordRejected(f.store.serverUrl, saved.student_id)
            assertNotNull(controller.state.value.schoolReconnectKind)
            assertEquals(SchoolPasswordMismatchMessage, controller.state.value.academicSyncIssue)
            controller.reconnectSchoolPortal("20269999", "new-password")
            runCurrent()
            assertEquals(0, f.native.authentications)
            assertTrue(f.requests.none { it.first.endsWith("school-credentials") && it.second != null })

            f.native.authenticationFailure = SchoolPortalLoginRequired(SchoolPasswordMismatchMessage)
            controller.reconnectSchoolPortal(saved.student_id, "incorrect")
            runCurrent()
            assertNotNull(controller.state.value.schoolReconnectKind)
            assertTrue(f.requests.none { it.first.endsWith("school-credentials") && it.second != null })

            f.native.authenticationFailure = null
            controller.reconnectSchoolPortal(saved.student_id, "new-password")
            runCurrent()
            assertEquals(2, f.native.authentications)
            assertEquals(listOf(buildJsonObject {
                put("password", "new-password")
                put("replace", true)
            }), f.requests.filter { it.first.endsWith("school-credentials") }.mapNotNull { it.second })
            assertEquals(0, f.native.calls)
            assertNull(controller.state.value.schoolReconnectKind)
            assertFalse(controller.state.value.schoolSyncFailed)
            assertTrue(controller.state.value.authenticated)
        } finally { controller.close(); f.client.close(); Dispatchers.resetMain() }
    }

    @Test fun aManualSchoolLoginReportsThatTheServerPasswordStillNeedsUpdating() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot()
        val f = Fixture(saved, loggedIn = true, offline = true)
        val controller = f.controller
        try {
            runCurrent()
            controller.schoolPasswordRejected(f.store.serverUrl, saved.student_id)
            controller.reconnectSchoolPortal(saved.student_id, "new-password")
            runCurrent()
            assertEquals(1, f.native.authentications)
            assertNotNull(controller.state.value.schoolReconnectKind)
            assertTrue(controller.state.value.academicSyncIssue.orEmpty().contains("KNU 서버에 새 비밀번호를 저장하지 못했습니다"))
            assertTrue(controller.state.value.authenticated)
            assertEquals(saved.timetable, controller.state.value.timetable)
        } finally { controller.close(); f.client.close(); Dispatchers.resetMain() }
    }

    @Test fun academicRefreshRunsDifferentSectionsTogetherAndCoalescesDuplicates() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val cached = snapshot()
        val f = Fixture(cached, offline = true)
        val controller = f.controller
        val timetable = PortalAcademicSection.Timetable
        val grades = PortalAcademicSection.Grades
        val credits = PortalAcademicSection.Credits
        listOf(timetable, grades, credits).forEach { f.native.academicGates[it] = CompletableDeferred() }
        try {
            controller.refreshAcademic(timetable)
            runCurrent()
            controller.refreshAcademic(grades)
            controller.refreshAcademic(grades)
            controller.refreshAcademic(credits)
            runCurrent()
            assertEquals(setOf(timetable.name, grades.name, credits.name), controller.state.value.academicSectionStages.keys)
            assertEquals(listOf(timetable, grades, credits), f.native.academicReads)

            val updatedGrades = buildJsonObject { put("fixture", "새 성적") }
            f.native.academicGates.getValue(grades).complete(cached.copy(timetable = null, cumulative_grades = updatedGrades, graduation_credits = null))
            runCurrent()
            assertEquals(updatedGrades, controller.state.value.portal.cumulative_grades)
            assertEquals(setOf(timetable.name, credits.name), controller.state.value.academicSectionStages.keys)
            val updatedCredits = buildJsonObject { put("fixture", "새 취득학점") }
            f.native.academicGates.getValue(credits).complete(cached.copy(
                timetable = null, cumulative_grades = null, graduation_credits = updatedCredits,
            ))
            runCurrent()
            val updated = JsonPrimitive("새 시간표")
            f.native.academicGates.getValue(timetable).complete(cached.copy(
                timetable = updated, cumulative_grades = null, graduation_credits = null,
            ))
            runCurrent()
            assertEquals(listOf(timetable, grades, credits), f.native.academicReads)
            assertEquals(0, f.native.academicBatches)
            assertEquals(updated, controller.state.value.timetable)
            assertEquals(updatedGrades, controller.state.value.portal.cumulative_grades)
            assertEquals(updatedCredits, controller.state.value.portal.graduation_credits)
            assertTrue(controller.state.value.academicSectionStages.isEmpty())
            assertTrue(controller.state.value.queuedSchoolSyncKinds.isEmpty())
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun courseInvitationsRejectAndAcceptOfflineFromTheKnuServer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fixture = Fixture(snapshot(), offline = true)
        val accepted = LmsCourseInvitation(10, LmsCourse(8, "새 수강 과목"))
        val rejected = LmsCourseInvitation(11, LmsCourse(9, "거절할 강의"))
        fixture.native.invitations = listOf(accepted, rejected)
        val controller = fixture.controller
        try {
            controller.loadLmsInvitations()
            runCurrent()
            assertEquals(listOf(accepted, rejected), controller.state.value.lmsInvitations.items)

            fixture.native.invitationFailure = true
            controller.respondToLmsInvitation(rejected, LmsInvitationDecision.Reject)
            controller.respondToLmsInvitation(rejected, LmsInvitationDecision.Reject)
            runCurrent()
            assertEquals(listOf(11L to LmsInvitationDecision.Reject), fixture.native.invitationResponses)
            assertNotNull(controller.state.value.lmsInvitations.error)
            assertEquals(2, controller.state.value.lmsInvitations.items.size)

            fixture.native.invitationFailure = false
            controller.respondToLmsInvitation(rejected, LmsInvitationDecision.Reject)
            runCurrent()
            assertEquals(listOf(accepted), controller.state.value.lmsInvitations.items)
            assertFalse(controller.state.value.courses.any { it.course_id == 9 })

            controller.respondToLmsInvitation(accepted, LmsInvitationDecision.Accept)
            runCurrent()
            assertTrue(controller.state.value.lmsInvitations.items.isEmpty())
            assertTrue(accepted.course in controller.state.value.courses)
            assertTrue(accepted.course in requireNotNull(fixture.native.value?.lms).courses)
            assertFalse(controller.state.value.knuServerConnected)
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun loginUsesDeviceModeAndPublishesOnlyAfterNativeResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            assertTrue(f.controller.state.value.authenticated) // Enter the app before the long collection finishes.
            assertEquals("fixture-session", f.requests.first { it.first.endsWith("device-login") }.second!!["lms_cookie"]!!.jsonPrimitive.content)
            assertEquals(1, f.native.calls)
            assertEquals("시간표 동기화 중…", f.controller.state.value.manualAcademicSyncStage)
            assertTrue(f.uploads().isEmpty())
            val result = snapshot()
            f.native.pending.complete(result); runCurrent()
            val auth = f.requests.first { it.first.endsWith("device-login") }.second!!
            assertEquals("fixture-session", auth["lms_cookie"]!!.jsonPrimitive.content)
            assertFalse("password" in auth)
            assertTrue(f.requests.none { it.first.endsWith("portal-login") })
            assertEquals(result, f.native.value)
            assertEquals(result.timetable, f.controller.state.value.timetable)
            assertEquals(result.portal(), f.controller.state.value.portal)
            assertNull(f.controller.state.value.manualAcademicSyncStage)
            assertEquals(1, f.uploads().size)
            assertFalse("password" in f.uploads().single().second!!)
            assertTrue(f.requests.none { it.first.contains("portal/sync") })
            f.controller.refresh(); runCurrent()
            assertEquals(result.portal(), f.controller.state.value.portal) // Empty server response cannot erase the local snapshot.
            assertEquals(1, f.uploads().size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun firstLoginPublishesEachReadWhileTheRestOfSchoolSyncIsPending() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(offline = true)
        try {
            f.login(); runCurrent()
            val saved = snapshot()
            val publish = assertNotNull(f.native.publishPartial)
            val profile = DevicePortalData(saved.student_id, saved.name, saved.major, saved.year, synced_at = saved.synced_at)
            publish(profile)
            assertEquals(saved.name, f.controller.state.value.profile?.name)
            assertEquals(saved.major, f.controller.state.value.profile?.major)
            assertEquals(saved.year, f.controller.state.value.profile?.year)
            assertNull(f.controller.state.value.timetable)

            publish(profile.copy(timetable = saved.timetable))
            assertEquals(saved.timetable, f.controller.state.value.timetable)
            assertNull(f.controller.state.value.portal.cumulative_grades)

            publish(profile.copy(grade_distribution = saved.grade_distribution))
            assertEquals(saved.grade_distribution, f.controller.state.value.portal.grade_distribution)
            assertNull(f.controller.state.value.portal.cumulative_grades)

            publish(profile.copy(cumulative_grades = saved.cumulative_grades))
            assertEquals(saved.cumulative_grades, f.controller.state.value.portal.cumulative_grades)
            assertNull(f.controller.state.value.portal.graduation_credits)

            publish(profile.copy(graduation_credits = saved.graduation_credits))
            assertEquals(saved.timetable, f.native.value?.timetable)
            assertEquals(saved.portal(), f.controller.state.value.portal)
            assertEquals(emptyList(), f.controller.state.value.tasks)

            publish(profile.copy(lms = saved.lms))
            assertEquals(saved.lms?.tasks, f.controller.state.value.tasks)
            assertNull(f.controller.state.value.portalBoards)
            assertNotNull(f.controller.state.value.manualAcademicSyncStage)

            val boards = PortalBoardsSnapshot(2026, 2)
            f.native.pending.complete(saved.copy(portal_boards = boards)); runCurrent()
            assertEquals(boards, f.controller.state.value.portalBoards)
            assertEquals(saved.portal(), f.controller.state.value.portal)
            assertNull(f.controller.state.value.manualAcademicSyncStage)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun firstLoginSavesAcademicDataWhileCanvasTokenVerificationIsPending() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(serverUrl = "", enableCanvasTokens = true)
        try {
            val canvas = CompletableDeferred<Unit>()
            f.native.canvasGate = canvas
            f.login()
            runCurrent()
            val academic = snapshot().copy(lms = null)
            assertTrue(f.controller.state.value.authenticated)
            assertNull(f.native.canvas)
            assertNotNull(f.native.publishPartial).invoke(academic)
            assertEquals(academic.timetable, f.native.value?.timetable)
            assertEquals(academic.portal(), f.controller.state.value.portal)
            assertTrue(f.controller.state.value.courses.isEmpty())

            canvas.complete(Unit)
            f.native.pending.complete(snapshot())
            runCurrent()
            assertNotNull(f.native.canvas)
            assertEquals(snapshot().lms?.courses, f.controller.state.value.courses)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun offlineSchoolLoginLoadsAcademicDataAndReconnectsWithoutPassword() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(offline = true)
        try {
            f.controller.setForeground(true)
            f.login(); runCurrent()
            assertTrue(f.controller.state.value.authenticated)
            assertFalse(f.controller.state.value.knuServerConnected)
            assertNull(f.store.token)
            assertEquals("20260001", f.native.value?.student_id)
            assertNull(f.controller.state.value.devicePortalStoredAt)

            val result = snapshot()
            f.native.pending.complete(result); runCurrent()
            assertEquals(result.timetable, f.controller.state.value.timetable)
            assertEquals(result.portal(), f.controller.state.value.portal)
            assertEquals(result.lms?.tasks, f.controller.state.value.tasks)
            f.controller.loadLmsCourse(7)
            f.controller.loadLmsAssignments(7)
            f.controller.loadLmsAnnouncements(7)
            runCurrent()
            assertTrue(7 in f.controller.state.value.lmsCourseContents)
            assertTrue(7 in f.controller.state.value.lmsAssignmentGroups)
            assertTrue(7 in f.controller.state.value.lmsCourseAnnouncements)
            assertTrue(f.uploads().isEmpty())

            f.offline = false
            advanceTimeBy(5000); runCurrent()
            assertTrue(f.controller.state.value.knuServerConnected)
            assertEquals("new-token", f.store.token)
            assertEquals(1, f.native.authentications)
            assertEquals(1, f.uploads().size)
            assertEquals(result.portal(), f.controller.state.value.portal)
            assertTrue(f.requests.filter { it.first == "/api/auth/device-login" }.all { "password" !in it.second!! })
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun switchingTabsKeepsInboxReadsAndRefreshesCoursesWithoutWaiting() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(cached = snapshot(), offline = true)
        try {
            f.controller.selectLmsTab("inbox")
            val pageView = async { f.controller.loadLmsInbox(null) }
            val conversationView = async { f.controller.loadLmsConversation(21) }
            runCurrent()
            assertEquals(1, f.native.inboxReads)
            pageView.cancel()
            conversationView.cancel()

            f.controller.selectLmsTab("courses")
            f.controller.refreshLmsCourses()
            runCurrent()
            assertEquals(1, f.native.courseRefreshes)
            assertEquals(0, f.native.inboxSaves)
            assertEquals(0, f.native.conversationSaves)
            assertTrue(f.controller.state.value.lmsInboxRefreshing)

            val reopenedInbox = async { f.controller.loadLmsInbox(null) }
            runCurrent()
            assertEquals(1, f.native.inboxReads)
            val page = LmsInboxPage(emptyList())
            f.native.inboxResponse.complete(page)
            f.native.conversationResponse.complete(LmsInboxConversation("대화", emptyList()))
            runCurrent()
            assertEquals(page, reopenedInbox.await())
            assertEquals(1, f.native.inboxSaves)
            assertEquals(1, f.native.conversationSaves)
            assertFalse(f.controller.state.value.lmsInboxRefreshing)
        } finally {
            f.controller.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun returningFromInboxDetailWaitsOneMinuteAndSharesAnInProgressListRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val time = TestTimeSource()
        val f = Fixture(cached = snapshot(), offline = true, inboxTimeSource = time)
        try {
            val page = LmsInboxPage(emptyList())
            f.native.inboxResponse.complete(page)
            assertEquals(page, f.controller.loadLmsInbox(null))
            time += 59_999.milliseconds
            assertNull(f.controller.loadLmsInboxAfterDetail())
            assertEquals(1, f.native.inboxReads)

            f.native.inboxResponse = CompletableDeferred()
            val fresh = async { f.controller.loadLmsInbox(null) }
            runCurrent()
            val returning = async { f.controller.loadLmsInboxAfterDetail() }
            runCurrent()
            assertEquals(2, f.native.inboxReads)
            assertFalse(returning.isCompleted)
            f.native.inboxResponse.complete(page)
            assertEquals(page, fresh.await())
            assertEquals(page, returning.await())
            assertNull(f.controller.loadLmsInboxAfterDetail())

            time += 60_000.milliseconds
            assertEquals(page, f.controller.loadLmsInboxAfterDetail())
            assertEquals(3, f.native.inboxReads)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun pullsDuringTheSameRefreshRunOnceAndDoNotBlockOtherCourses() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(cached = snapshot(), offline = true)
        val first: LmsRefreshTarget = LmsRefreshTarget.Announcements(7)
        val other: LmsRefreshTarget = LmsRefreshTarget.Announcements(8)
        try {
            val state = f.controller.state.value
            val student = requireNotNull(state.profile?.student_id)
            val server = f.controller.serverUrl
            val requests = mutableListOf<LmsRefreshTarget>()
            fun pull(target: LmsRefreshTarget) = f.controller.requestPullRefresh(
                target,
                refreshing = { target in it.lmsBackgroundReadTargets },
            ) { requests += target }

            f.controller.setLmsBackgroundReadTargets(server, student, setOf(first))
            assertTrue(pull(first))
            assertTrue(pull(first))
            assertFalse(pull(other))
            runCurrent()
            assertEquals(listOf(other), requests)

            f.controller.setLmsBackgroundReadTargets(server, student, emptySet())
            assertTrue(pull(first))
            runCurrent()
            assertEquals(listOf(other, first), requests)
            assertFalse(pull(first))
            assertEquals(listOf(other, first, first), requests)
        } finally {
            f.controller.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun aCourseTabShowsSavedAnnouncementsAndOnlyRefreshesFreshResultsOnDemand() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(cached = snapshot(), offline = true)
        try {
            val notices = listOf(LmsCourseAnnouncement(1, "저장한 공지", null, "https://knulms.kongju.ac.kr"))
            val recent = CourseListObservation(Clock.System.now().toEpochMilliseconds())
            f.native.cachedNotices = CourseListSnapshot(notices, recent)
            f.controller.loadLmsAnnouncements(7)
            runCurrent()
            assertEquals(notices, f.controller.state.value.lmsCourseAnnouncements[7])
            assertEquals(0, f.native.announcementReads)

            val failure = CompletableDeferred<List<LmsCourseAnnouncement>>()
            f.native.announcementResponse = failure
            f.controller.loadLmsAnnouncements(7, refresh = true)
            runCurrent()
            assertEquals(1, f.native.announcementReads)
            assertEquals(notices, f.controller.state.value.lmsCourseAnnouncements[7])
            failure.completeExceptionally(IllegalStateException("학교 연결 실패"))
            runCurrent()
            assertEquals(notices, f.controller.state.value.lmsCourseAnnouncements[7])

            f.native.cachedNotices = CourseListSnapshot(notices, recent.copy(checkedAt = recent.checkedAt - 900_000))
            f.native.announcementResponse = CompletableDeferred(emptyList())
            f.controller.loadLmsAnnouncements(7)
            runCurrent()
            assertEquals(2, f.native.announcementReads)
            assertEquals(emptyList(), f.controller.state.value.lmsCourseAnnouncements[7])
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun appRestartRestoresSchoolLoginWithoutKnuTokenAndRenewsRejectedServerToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot()
        val restored = Fixture(cached = saved, offline = true)
        val expired = Fixture(cached = saved, loggedIn = true).apply { rejectOldToken = true }
        try {
            assertTrue(restored.controller.state.value.authenticated)
            assertEquals(saved.portal(), restored.controller.state.value.portal)
            assertNull(restored.store.token)
            expired.controller.setForeground(true)
            runCurrent()
            assertTrue(expired.controller.state.value.authenticated)
            assertNull(expired.store.token)
            assertEquals(0, expired.native.clears)
            advanceTimeBy(5000); runCurrent()
            assertTrue(expired.controller.state.value.knuServerConnected)
            assertEquals("new-token", expired.store.token)
            assertEquals(saved.portal(), expired.controller.state.value.portal)
            assertEquals(0, expired.native.authentications)
        } finally { restored.controller.close(); expired.controller.close(); Dispatchers.resetMain() }
    }

    private fun timetable(term: TimetableTerm, rows: String = """[["교시","월요일"]]""") = Json.parseToJsonElement(
        """[{"rows":$rows,"term":{"year":${term.year},"semester":${term.semester}}}]""",
    )

    @Test fun selectingAnotherTimetableKeepsTheCanonicalCacheAndIgnoresTheCancelledLookup() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val default = TimetableTerm(2026, 2)
        val older = TimetableTerm(2025, 2)
        val selected = TimetableTerm(2026, 3)
        val saved = snapshot().copy(timetable = timetable(default))
        val f = Fixture(cached = saved, serverUrl = "")
        try {
            f.native.supportsTimetableTermLookup = true
            val olderResult = CompletableDeferred<JsonElement>()
            val selectedResult = CompletableDeferred<JsonElement>()
            f.native.timetableLookups.putAll(mapOf(older to olderResult, selected to selectedResult))
            f.controller.setForeground(true)
            runCurrent()

            f.controller.lookupTimetable(older)
            runCurrent()
            f.controller.lookupTimetable(selected)
            runCurrent()
            olderResult.complete(timetable(older))
            selectedResult.complete(timetable(selected))
            runCurrent()
            assertEquals(timetable(selected), f.controller.state.value.timetableLookup?.data)
            assertEquals(mapOf((saved.student_id to selected) to timetable(selected)), f.native.savedTimetables)
            assertEquals(saved.timetable, f.controller.state.value.timetable)
            assertEquals(saved, f.native.value)
            assertTrue(f.uploads().isEmpty())

            f.controller.showDefaultTimetable()
            assertNull(f.controller.state.value.timetableLookup)
            assertEquals(default, f.controller.state.value.timetable.timetableTerm())
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun previouslyViewedSemestersOpenOfflineAfterRestartAndFailedRefreshKeepsTheCache() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val default = TimetableTerm(2026, 2)
        val older = TimetableTerm(2025, 2)
        val summer = TimetableTerm(2026, 3)
        val priorClasses = timetable(older, """[["교시","월요일"],["1교시","저장된 수업"]]""")
        val emptySummer = timetable(summer)
        val saved = snapshot().copy(timetable = timetable(default))
        val original = Fixture(cached = saved, serverUrl = "")
        val restarted = Fixture(cached = saved, offline = true, serverUrl = "")
        try {
            original.native.supportsTimetableTermLookup = true
            original.native.timetableLookups[older] = CompletableDeferred(priorClasses)
            original.native.timetableLookups[summer] = CompletableDeferred(emptySummer)
            original.controller.setForeground(true)
            runCurrent()
            assertTrue(original.native.timetableReads.isEmpty())

            original.controller.lookupTimetable(older)
            runCurrent()
            original.controller.lookupTimetable(summer)
            runCurrent()
            assertEquals(listOf(older, summer), original.native.timetableReads)

            restarted.native.supportsTimetableTermLookup = true
            restarted.native.savedTimetables.putAll(original.native.savedTimetables)
            restarted.controller.setForeground(true)
            runCurrent()
            assertEquals(timetable(default), restarted.controller.state.value.timetable)
            assertNull(restarted.controller.state.value.timetableLookup)

            restarted.controller.lookupTimetable(older)
            runCurrent()
            assertEquals(priorClasses, restarted.controller.state.value.timetableLookup?.data)
            restarted.controller.lookupTimetable(summer)
            runCurrent()
            assertEquals(emptySummer, restarted.controller.state.value.timetableLookup?.data)
            assertFalse(assertNotNull(restarted.controller.state.value.timetableLookup).loading)
            assertTrue(restarted.native.timetableReads.isEmpty())

            restarted.native.timetableLookups[older] = CompletableDeferred<JsonElement>().apply {
                completeExceptionally(IllegalArgumentException("학교 네트워크에 연결하지 못했습니다."))
            }
            restarted.controller.lookupTimetable(older, refresh = true)
            runCurrent()
            assertEquals(listOf(older), restarted.native.timetableReads)
            val failedRefresh = assertNotNull(restarted.controller.state.value.timetableLookup)
            assertEquals(priorClasses, failedRefresh.data)
            assertNotNull(failedRefresh.error)
            assertEquals(priorClasses, restarted.native.savedTimetables[saved.student_id to older])
            assertEquals(saved, restarted.native.value)
            assertTrue(restarted.uploads().isEmpty())
        } finally {
            original.controller.close()
            restarted.controller.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun reopeningWithOnlyLmsDataResumesAcademicSyncWithoutKnuServer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val school = snapshot()
        val lmsOnly = DevicePortalData(school.student_id, "", "", 0, synced_at = school.synced_at, lms = school.lms)
        val f = Fixture(cached = lmsOnly, enableCanvasTokens = true, serverUrl = "")
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.calls)

            f.controller.setForeground(false)
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.calls)

            f.native.pending.complete(school.copy(lms = null))
            runCurrent()
            val restored = f.controller.state.value
            assertEquals(school.name, restored.profile?.name)
            assertEquals(school.timetable, restored.timetable)
            assertEquals(school.portal(), restored.portal)
            assertEquals(school.lms?.tasks, restored.tasks)
            assertTrue(f.requests.isEmpty())

            f.controller.setForeground(false)
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(1, f.native.calls)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun reopeningStartsMissingLmsImmediatelyWithoutRereadingAcademics() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot().copy(lms = null)
        val f = Fixture(cached = saved, serverUrl = "")
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(listOf(emptySet<AcademicField>() to true), f.native.recoveries)
            assertEquals(saved.portal(), f.controller.state.value.portal)
            f.native.pending.complete(snapshot().copy(timetable = null, graduation_credits = null))
            runCurrent()
            assertEquals(saved.timetable, f.native.value?.timetable)
            assertEquals(saved.graduation_credits, f.native.value?.graduation_credits)
            assertEquals(snapshot().lms?.courses, f.controller.state.value.courses)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun restoredNetworkRetriesOnlyMissingGradeEvenWhenTheOldRequestIsStillRunning() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot().copy(cumulative_grades = null)
        val f = Fixture(cached = saved, serverUrl = "")
        try {
            val interrupted = f.native.pending
            f.controller.setForeground(true)
            runCurrent()
            val missing = setOf(AcademicField.CumulativeGrades) to false
            assertEquals(listOf(missing), f.native.recoveries)

            f.controller.schoolNetworkRestored()
            f.native.pending = CompletableDeferred()
            interrupted.completeExceptionally(IllegalArgumentException("네트워크 연결이 중단됐습니다."))
            runCurrent()
            assertEquals(listOf(missing, missing), f.native.recoveries)
            assertEquals(saved.timetable, f.controller.state.value.timetable)
            assertEquals(saved.grade_distribution, f.controller.state.value.portal.grade_distribution)
            assertEquals(saved.lms?.courses, f.controller.state.value.courses)

            f.native.pending.complete(snapshot().copy(grade_distribution = null))
            runCurrent()
            assertEquals(snapshot().cumulative_grades, f.controller.state.value.portal.cumulative_grades)
            f.controller.schoolNetworkRestored()
            runCurrent()
            assertEquals(listOf(missing, missing), f.native.recoveries)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun recoveryUsesFreshServerFieldsAndReadsOnlyStaleServerFieldsFromSchool() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = snapshot().copy(grade_distribution = null, cumulative_grades = null)
        val f = Fixture(cached = saved, loggedIn = true)
        val now = Clock.System.now()
        val fresh = buildJsonObject { put("summary", "최근 서버 자료") }
        val stale = buildJsonObject { put("grids", "이전 서버 자료") }
        f.profile = f.profile.copy(academic_sync = true)
        f.remoteAcademic = AcademicSnapshot(AcademicValues(grade_distribution = fresh, cumulative_grades = stale),
            mapOf(AcademicField.GradeDistribution to (now - 1.days / 2).toEpochMilliseconds(),
                AcademicField.CumulativeGrades to (now - 2.days).toEpochMilliseconds()))
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(listOf(setOf(AcademicField.CumulativeGrades) to false), f.native.recoveries)
            assertEquals(fresh, f.controller.state.value.portal.grade_distribution)
            assertEquals(stale, f.controller.state.value.portal.cumulative_grades)

            val latest = buildJsonObject { put("grids", "학교에서 다시 조회한 자료") }
            f.native.pending.complete(snapshot().copy(grade_distribution = null, cumulative_grades = latest,
                academic_observations = mapOf(AcademicField.CumulativeGrades to
                    AcademicObservation(now.toEpochMilliseconds(), pending = true))))
            runCurrent()
            assertEquals(fresh, f.controller.state.value.portal.grade_distribution)
            assertEquals(latest, f.controller.state.value.portal.cumulative_grades)
            val uploaded = f.requests.first { (path, body) -> path == "/api/me/academic" && body != null }.second!!
            assertEquals(setOf("cumulative_grades"), uploaded.getValue("values").jsonObject.keys)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun reconnectUploadsOfflineChangesAndPullsLiveAndMissedServerChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val original = snapshot().copy(academic_observations =
            mapOf(AcademicField.GraduationCredits to AcademicObservation(100, pending = true)))
        val accepted = AcademicSnapshot(AcademicValues(graduation_credits = original.graduation_credits),
            mapOf(AcademicField.GraduationCredits to 100), setOf(AcademicField.GraduationCredits))
        val f = Fixture(cached = original, loggedIn = true, offline = true)
        f.profile = f.profile.copy(academic_sync = true)
        f.remoteAcademic = accepted
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertNotNull(f.native.value?.pendingAcademicUpload())

            f.offline = false
            advanceTimeBy(5000)
            runCurrent()
            assertNull(f.native.value?.pendingAcademicUpload())
            assertEquals(1, f.requests.count { (path, body) -> path == "/api/me/academic" && body != null })
            assertEquals(1, f.academicStreams.size, f.requests.map { it.first }.toString())

            val live = buildJsonObject { put("총학점", "21") }
            f.remoteAcademic = AcademicSnapshot(AcademicValues(graduation_credits = live),
                mapOf(AcademicField.GraduationCredits to 200))
            f.academicStreams.single().writeStringUtf8("data: changed\n\n")
            runCurrent()
            assertEquals(live, f.controller.state.value.portal.graduation_credits)

            f.controller.setForeground(false)
            runCurrent()
            val missed = buildJsonObject { put("총학점", "24") }
            f.remoteAcademic = AcademicSnapshot(AcademicValues(graduation_credits = missed),
                mapOf(AcademicField.GraduationCredits to 300))
            f.controller.setForeground(true)
            runCurrent()
            assertEquals(missed, f.controller.state.value.portal.graduation_credits)
            assertEquals(1, f.requests.count { (path, body) -> path == "/api/me/academic" && body != null })
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun failedServerUploadKeepsLocalSnapshotAndRetriesOnRefresh() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.uploadStatus = HttpStatusCode.ServiceUnavailable
            f.login(); runCurrent(); val result = snapshot(); f.native.pending.complete(result); runCurrent()
            assertEquals(result, f.native.value)
            assertEquals(result.portal(), f.controller.state.value.portal)
            assertNotNull(f.controller.state.value.academicSyncIssue)
            f.uploadStatus = HttpStatusCode.OK; f.controller.refresh(); runCurrent()
            assertNull(f.controller.state.value.academicSyncIssue)
            assertEquals(2, f.uploads().size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun connectedPhoneChecksNoticeSettingsWithoutReloadingTheFullProfile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val storage = object : InterestSettingsStore {
            var record = LocalInterestSettings()
            override fun read(scope: String) = record
            override fun write(scope: String, settings: LocalInterestSettings) { record = settings }
        }
        val saved = snapshot()
        val f = Fixture(saved, loggedIn = true, interestStore = storage)
        try {
            f.controller.setForeground(true)
            runCurrent()
            assertTrue(f.controller.state.value.knuServerConnected)
            assertEquals(1, f.requests.count { it.first == "/api/me" })
            assertEquals(1, f.uploads().size)

            f.remoteInterests = RemoteInterestSettings(1, listOf("장학금"), listOf("장학"),
                NoticeAlertFilter(grades = listOf(3)))
            advanceTimeBy(30_000); runCurrent()
            assertTrue(f.controller.state.value.knuServerConnected)
            assertEquals(1, f.requests.count { it.first == "/api/me" })
            assertEquals(1, f.requests.count { it.first == "/api/me/interest-settings" })
            assertEquals(1, f.uploads().size)
            assertEquals(f.remoteInterests.keywords, f.controller.state.value.interestKeywords)
            assertEquals(f.remoteInterests.categories, f.controller.state.value.noticeAlertCategories)
            assertEquals(f.remoteInterests.alert_filter, storage.record.alertFilter)

            f.offline = true
            advanceTimeBy(30_000); runCurrent()
            assertFalse(f.controller.state.value.knuServerConnected)
            assertEquals(saved.timetable, f.controller.state.value.timetable)

            f.offline = false
            advanceTimeBy(10_000); runCurrent()
            assertTrue(f.controller.state.value.knuServerConnected)
            assertEquals(2, f.requests.count { it.first == "/api/me" })
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun foregroundAndBackgroundShareUploadReceiptsAndSendReportSubmissionChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val original = snapshot().copy(
            lms = DeviceLmsData(listOf(LmsCourse(7, "수업")), emptyList(), favorite_course_ids = listOf(7), observedAt = 951),
            portal_boards = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(
                PortalBoardCategory.Reports to listOf(PortalBoardPost("4", "리포트", date = "2099-12-31")),
            ))),
        )
        val f = Fixture(original, loggedIn = true)
        val capturedSession = MemorySessionStore(f.store.serverUrl).apply { token = f.store.token }
        val background = KnuApi(f.client, capturedSession, f.uploadsStore, Dispatchers.Main)
        try {
            f.controller.setForeground(true); runCurrent()
            assertEquals(1, f.uploads().size)
            fun lastSubmission() = f.uploads().last().second?.get("todo_items")
                ?.jsonArray?.single()?.jsonObject?.get("is_submitted")?.jsonPrimitive?.boolean
            assertEquals(false, lastSubmission())

            val sameContent = original.copy(synced_at = original.synced_at + 1, warnings = listOf("재수집"),
                lms = original.lms?.copy(observedAt = 970))
            f.native.value = sameContent
            advanceTimeBy(30_000); runCurrent()
            assertEquals(1, f.uploads().size)
            assertNull(background.saveDevicePortal(sameContent.copy(synced_at = sameContent.synced_at + 1)))
            assertEquals(1, f.uploads().size)

            val report = requireNotNull(original.portal_boards?.withReportSubmission(7, "4", "제출", "2026-11-25"))
            val submitted = sameContent.copy(portal_boards = report, synced_at = sameContent.synced_at + 1)
            f.native.value = submitted
            assertNotNull(background.saveDevicePortal(submitted))
            assertEquals(2, f.uploads().size)
            assertEquals(true, lastSubmission())

            f.native.value = submitted.copy(synced_at = submitted.synced_at + 1)
            advanceTimeBy(30_000); runCurrent()
            assertEquals(2, f.uploads().size)
            assertNull(background.saveDevicePortal(original))
            assertEquals(2, f.uploads().size)

            f.native.value = requireNotNull(f.native.value).copy(portal_boards = original.portal_boards)
            advanceTimeBy(30_000); runCurrent()
            assertEquals(3, f.uploads().size)
            assertEquals(false, lastSubmission())
            assertEquals(listOf<String?>("951", "970", "970"), f.lmsObservations)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun logoutCancelsNativeRequestAndClearsAccountData() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent(); f.controller.logout(); runCurrent()
            assertFalse(f.controller.state.value.authenticated)
            assertTrue(f.native.pending.isCancelled)
            assertNull(f.native.value)
            assertNull(f.controller.state.value.timetable)
            assertTrue(f.uploads().isEmpty())
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun wrongSchoolAccountCannotBeSavedOrUploaded() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent(); f.native.pending.complete(snapshot("20269999")); runCurrent()
            assertEquals(1, f.native.saves) // Only the verified local identity was saved.
            assertEquals(0, f.native.value?.synced_at)
            assertTrue(f.uploads().isEmpty())
            assertNotNull(f.controller.state.value.academicSyncIssue)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun switchingServersDiscardsPendingNativeResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            f.controller.configureServer("https://other.example.test"); runCurrent()
            assertTrue(f.native.pending.isCancelled)
            assertFalse(f.controller.state.value.authenticated)
            assertNull(f.controller.state.value.portal.cumulative_grades)
            assertTrue(f.uploads().isEmpty())
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun partialResultRetainsPreviousSectionsOnlyForSameStudent() {
        val old = snapshot()
        val partial = old.copy(timetable = null, cumulative_grades = null, synced_at = 2000, warnings = listOf("일부 조회 실패"))
        assertEquals(old.timetable, partial.retaining(old).timetable)
        assertEquals(old.cumulative_grades, partial.retaining(old).cumulative_grades)
        assertNull(partial.copy(student_id = "20269999").retaining(old).timetable)
    }

    @Test fun sameNameFavoritesToggleByIdAndSurviveSyncAndReload() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val courses = (7..10).map { LmsCourse(it, "끝") }
        val old = snapshot().copy(lms = DeviceLmsData(courses, emptyList(), favorite_courses = listOf("끝")))
        val f = Fixture(cached = old, offline = true)
        try {
            runCurrent()
            assertEquals(setOf(7, 8, 9, 10), f.controller.state.value.favoriteCourseIds)
            f.controller.favorite(7)
            runCurrent()
            assertEquals(listOf(7 to false), f.native.favoriteChanges)
            assertEquals(setOf(8, 9, 10), f.native.schoolFavorites)
            assertEquals(setOf(8, 9, 10), f.controller.state.value.favoriteCourseIds)
            val reloaded = DevicePortalCodec.decode(DevicePortalCodec.encode(requireNotNull(f.native.value)))
            assertEquals(setOf(8, 9, 10), reloaded.lms?.favoriteIds())
            assertEquals(setOf(8, 9, 10), old.retaining(reloaded).lms?.favoriteIds())
            val onServer = DevicePortalCodec.decode(DevicePortalCodec.encodeForServer(reloaded))
            assertNull(onServer.lms?.favorite_course_ids)
            assertEquals(listOf("끝"), onServer.lms?.favorite_courses)
            f.native.schoolFavorites = setOf(10)
            f.controller.refreshLmsFavorites()
            runCurrent()
            assertEquals(setOf(10), f.controller.state.value.favoriteCourseIds)
            assertEquals(setOf(10), f.native.value?.lms?.favoriteIds())
            f.controller.favorite(7)
            runCurrent()
            assertEquals(listOf(7 to false, 7 to true), f.native.favoriteChanges)
            assertEquals(setOf(7, 10), f.controller.state.value.favoriteCourseIds)
            f.native.favoriteFailure = true
            f.controller.favorite(10)
            runCurrent()
            assertEquals(setOf(7, 10), f.controller.state.value.favoriteCourseIds)
            assertNotNull(f.controller.state.value.lmsFavoriteError)
            assertFalse(f.controller.state.value.knuServerConnected)

            val serverSnapshot = old.copy(lms = old.lms?.withFavoriteIds(emptySet()))
            assertEquals(emptySet(), serverSnapshot.retaining(reloaded).lms?.favoriteIds())
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun favoritesStayResponsiveWhileWritesAreQueuedAndOnlyFailedCoursesRevert() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val courses = (7..11).map { LmsCourse(it, "강의 $it") }
        val saved = snapshot().copy(lms = DeviceLmsData(courses, emptyList()).withFavoriteIds(setOf(7, 8, 9)))
        val fixture = Fixture(cached = saved, offline = true)
        val controller = fixture.controller
        val gate = CompletableDeferred<Unit>()
        fixture.native.favoriteWriteGate = gate
        fixture.native.rejectedFavoriteIds = setOf(8)
        try {
            controller.favorite(7)
            assertEquals(setOf(8, 9), controller.state.value.favoriteCourseIds)
            assertFalse(controller.state.value.busy)
            runCurrent()
            assertEquals(listOf(7 to false), fixture.native.favoriteChanges)

            controller.favorite(8)
            controller.favorite(9)
            controller.favorite(9)
            controller.favorite(7)
            controller.favorite(10)
            assertEquals(setOf(7, 9, 10), controller.state.value.favoriteCourseIds)
            runCurrent()
            assertEquals(listOf(7 to false), fixture.native.favoriteChanges)

            fixture.native.schoolFavorites = setOf(7, 8, 9, 11)
            controller.refreshLmsFavorites()
            runCurrent()
            assertEquals(setOf(7, 9, 10, 11), controller.state.value.favoriteCourseIds)

            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(7 to false, 8 to false, 10 to true, 7 to true), fixture.native.favoriteChanges)
            assertEquals(setOf(7, 8, 9, 10, 11), controller.state.value.favoriteCourseIds)
            assertEquals(controller.state.value.favoriteCourseIds, fixture.native.schoolFavorites)
            assertTrue(controller.state.value.pendingLmsFavorites.isEmpty())
            assertTrue(controller.state.value.lmsFavoriteError.orEmpty().contains("강의 8"))
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun portalBoardsStayOnDeviceAndSurvivePartialSyncForTheSameTerm() {
        val course = LmsCourse(7, "테스트 과목 01분반", "2026년 2학기")
        val board = mapOf(PortalBoardCategory.Reports to listOf(PortalBoardPost("1", "과제", "과제 본문")))
        val old = snapshot().copy(
            lms = DeviceLmsData(listOf(course), emptyList()),
            portal_boards = PortalBoardsSnapshot(2026, 2, mapOf(course.course_id to board)),
        )
        val reloaded = DevicePortalCodec.decode(DevicePortalCodec.encode(old))
        assertEquals(old.portal_boards, reloaded.portal_boards)
        val partial = old.copy(portal_boards = PortalBoardsSnapshot(2026, 2, incomplete = true))
        assertEquals(old.portal_boards?.courses, partial.retaining(old).portal_boards?.courses)
        assertEquals(emptyMap(), partial.copy(portal_boards = PortalBoardsSnapshot(2026, 2)).retaining(old).portal_boards?.courses)
        assertEquals(emptyMap(), partial.copy(portal_boards = PortalBoardsSnapshot(2027, 1)).retaining(old).portal_boards?.courses)
        assertNull(partial.copy(student_id = "20269999", portal_boards = null).retaining(old).portal_boards)
        val server = DevicePortalCodec.decode(DevicePortalCodec.encodeForServer(old))
        assertNull(server.portal_boards)
        assertNull(server.lms?.courses?.single()?.term)
    }

    @Test fun uploadIncludesTheAppTodoOrderAndStatusWithoutPortalBoardBodies() {
        val now = Instant.parse("2026-11-25T00:00:00Z")
        val classes = listOf(LmsCourse(7, "즐겨찾는 수업"), LmsCourse(8, "다른 수업"))
        val active = LmsTask(-1, "lecture", "남은 강의", classes[0].course_name, "2026-11-25")
        val tasks = listOf(
            active, active.copy(id = -2, title = "수강 완료", is_done = true),
            active.copy(id = -3, task_type = "notice", title = "공지"),
            active.copy(id = -4, task_type = "assignment", title = "마감 과제", due_date = "2026-11-24"),
            active.copy(id = -5, task_type = "quiz", title = "다른 수업 퀴즈", course_name = classes[1].course_name),
            active.copy(id = -6, task_type = "quiz", title = "제출 퀴즈", due_date = "2026-11-27", is_submitted = true),
        )
        val report = PortalBoardPost("3", "포털 리포트", "개인 본문", date = "2026-11-26", submission = "제출")
        val boards = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(PortalBoardCategory.Reports to listOf(report))))
        val value = snapshot().copy(lms = DeviceLmsData(classes, tasks, favorite_course_ids = listOf(7)), portal_boards = boards)
        val app = lmsTodoItems(tasks, boards, classes, setOf(7), now)
        val payload = Json.parseToJsonElement(DevicePortalCodec.encodeForServer(value, now = now)).jsonObject
        val items = payload.getValue("todo_items").jsonArray.map { it.jsonObject }
        assertEquals(listOf("남은 강의", "포털 리포트", "제출 퀴즈"), app.map { it.title })
        assertEquals(app.map { it.key }, items.map { it["key"]?.jsonPrimitive?.content })
        assertEquals(listOf("lecture", "report", "quiz"), items.map { it["task_type"]?.jsonPrimitive?.content })
        assertEquals(listOf(false, true, true), items.map { it["is_done"]?.jsonPrimitive?.boolean })
        assertEquals("2026-11-25", items[0]["due_date"]?.jsonPrimitive?.content)
        assertEquals(Instant.parse("2026-11-25T15:00:00Z").toEpochMilliseconds(), items[0]["deadline_at"]?.jsonPrimitive?.long)
        assertNull(payload["portal_boards"])
        assertFalse("개인 본문" in payload.toString())
    }

    @Test fun boardDraftReconcilesWithTheNewConfirmedPost() {
        for (action in listOf(PortalBoardAction.Question, PortalBoardAction.BoardPost)) {
            val draft = PortalBoardDraft(PortalBoardRequest(7, action), "제목", "첫 줄\n둘째 줄")
            val old = PortalBoardPost("23", draft.title, draft.body)
            val latest = PortalBoardPost("24", draft.title, "첫 줄\r\n둘째 줄")
            val sending = PortalBoardJob(PortalBoardSendResult.Sending, draft, setOf(old.id))
            val sent = sending.copy(result = PortalBoardSendResult.Sent(latest.id))
            val noId = sent.copy(result = PortalBoardSendResult.Sent())
            assertFalse(sending.isInSchoolList(listOf(latest, old)))
            assertFalse(sent.isInSchoolList(listOf(old)))
            assertTrue(sent.isInSchoolList(listOf(latest, old)))
            assertFalse(noId.isInSchoolList(listOf(old)))
            assertTrue(noId.isInSchoolList(listOf(latest, old)))
            assertFalse(noId.isInSchoolList(listOf(latest, latest.copy(id = "25"), old)))
        }
    }

    @Test fun refreshedPostListSurvivesReloadWithoutReplacingOtherBoards() {
        val oldPost = PortalBoardPost("11", "이전 글")
        val newPost = PortalBoardPost("12", "새 글", "서버에서 확인한 본문")
        for (category in listOf(PortalBoardCategory.Board, PortalBoardCategory.Questions)) {
            val otherBoard = PortalBoardCategory.Reports to listOf(PortalBoardPost("1", "리포트"))
            val otherCourse = mapOf(category to listOf(oldPost))
            val original = PortalBoardsSnapshot(2026, 2, mapOf(7 to (otherCourse + otherBoard), 8 to otherCourse))
            val scoped = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(category to listOf(newPost, oldPost))), incomplete = true)

            val updated = requireNotNull(original.withCategoryFrom(scoped, 7, category))
            val cache = DevicePortalCodec.decode(DevicePortalCodec.encode(snapshot().copy(portal_boards = updated)))
            val boards = requireNotNull(cache.portal_boards)
            assertEquals(listOf(newPost, oldPost), boards.courses[7]?.get(category))
            assertEquals(otherBoard.second, boards.courses[7]?.get(otherBoard.first))
            assertEquals(otherCourse, boards.courses[8])
            assertFalse(boards.incomplete)
            assertNull(original.withCategoryFrom(scoped.copy(semester = 1), 7, category))
            assertNull(original.withCategoryFrom(scoped, 8, category))
        }
    }

    @Test fun reportReceiptUpdatesOnlyTheSelectedCourseAndReport() {
        val original = PortalBoardPost("4", "첫 과제", submission = "미제출")
        val other = PortalBoardPost("5", "두 번째 과제", submission = "미제출")
        val category = PortalBoardCategory.Reports
        val snapshot = PortalBoardsSnapshot(2026, 2, mapOf(
            71 to mapOf(category to listOf(original, other)),
            72 to mapOf(category to listOf(original)),
        ))
        val confirmed = requireNotNull(snapshot.withReportSubmission(71, "4", "제출", "2026-11-18 20:00:00"))
        val submitted = confirmed.courses.getValue(71).getValue(category).first()
        assertTrue(submitted.isSubmitted)
        assertEquals("2026-11-18 20:00:00", submitted.submitted_at)
        assertEquals(other, confirmed.courses.getValue(71).getValue(category)[1])
        assertEquals(snapshot.courses[72], confirmed.courses[72])
        assertNull(snapshot.withReportSubmission(71, "missing", "Y", "2026-11-18 20:00:00"))
    }

    @Test fun lmsFeedSortsByActivityAndReadsLegacyAnnouncementDates() {
        val now = Instant.parse("2026-11-18T03:00:00Z")
        val early = LmsTask(1, "notice", "이른 공지", activity_at = Instant.parse("2026-11-17T23:00:00Z").toEpochMilliseconds())
        val late = LmsTask(2, "notice", "늦은 공지", activity_at = Instant.parse("2026-11-18T01:00:00Z").toEpochMilliseconds())
        val legacy = LmsTask(3, "notice", "기존 공지", due_date = "2026-11-17")
        val deadlineOnly = LmsTask(4, "assignment", "제출할 과제", due_date = "2026-12-01")
        val laterDeadline = LmsTask(5, "lecture", "남은 강의", due_date = "2026-12-09")
        val assignment = LmsTask(6, "assignment", "새 과제", due_date = "2026-12-02", activity_at = now.toEpochMilliseconds())
        assertEquals(listOf(6, 2, 1, 3, 4, 5),
            listOf(early, laterDeadline, legacy, deadlineOnly, late, assignment).latestActivityFirst(now).map { it.id })
        assertEquals("게시 · 2026-11-18", early.displayDateLabel())
        assertEquals("마감 · 2026-12-01", deadlineOnly.displayDateLabel())
    }

    @Test fun todoKeepsOpenAssignmentsAndReportsAfterSubmission() {
        val now = Instant.parse("2026-11-24T14:00:00Z")
        val courses = listOf(LmsCourse(7, "수업"), LmsCourse(8, "수업"), LmsCourse(9, "다른 수업"))
        val lecture = LmsTask(1, "lecture", "남은 강의", url = "/courses/7/modules/items/10",
            due_at = Instant.parse("2026-11-24T14:30:00Z").toEpochMilliseconds(), due_date = "2026-11-24")
        val tasks = listOf(
            lecture,
            lecture.copy(id = 2, title = "마감된 강의", due_at = now.toEpochMilliseconds()),
            lecture.copy(id = 3, title = "기한 없는 강의", due_at = null, due_date = null),
            lecture.copy(id = 4, title = "완료된 강의", is_done = true),
            LmsTask(5, "notice", "공지", url = "/courses/7/discussion_topics/4"),
            LmsTask(6, "assignment", "LMS 과제", url = "/courses/8/assignments/6", due_date = "2026-11-25",
                is_done = true, is_submitted = true),
            LmsTask(9, "assignment", "즐겨찾기 밖 과제", url = "/courses/9/assignments/7"),
            LmsTask(7, "assignment", "마감된 과제", url = "/courses/8/assignments/8", due_date = "2026-11-23",
                is_submitted = true),
            LmsTask(8, "quiz", "오늘 마감된 퀴즈", url = "/courses/7/quizzes/9", due_date = "2026-11-24",
                due_at = Instant.parse("2026-11-24T10:00:00Z").toEpochMilliseconds()),
        )
        val category = PortalBoardCategory.Reports
        val report = PortalBoardPost("3", "포털 리포트", date = "2026-11-24 23:45:00", submission = "N")
        val boards = PortalBoardsSnapshot(2026, 2, mapOf(
            7 to mapOf(category to listOf(report,
                report.copy(id = "4", title = "제출된 리포트", submission = "Y"),
                report.copy(id = "5", title = "이미 마감된 리포트", date = "2026-11-24 22:00:00"))),
            8 to mapOf(category to listOf(report.copy(title = "다른 분반 리포트", date = "2026-11-25"))),
        ))
        val selected = lmsTodoItems(tasks, boards, courses, setOf(7, 8), now)
        assertEquals(listOf("남은 강의", "포털 리포트", "제출된 리포트", "LMS 과제", "다른 분반 리포트"), selected.map { it.title })
        assertEquals("마감 · 2026-11-24 23:30", selected[0].dateLabel)
        assertEquals(listOf(0, 0, 0, 1, 1), selected.map { it.daysLeft })
        assertEquals(PortalBoardTarget(2026, 2, 7, category, "3"), selected[1].report)
        assertEquals(PortalBoardTarget(2026, 2, 8, category, "3"), selected.last().report)
        assertEquals(listOf(null, false, true, true, false), selected.map { it.submitted })
        assertEquals(listOf("LMS 과제", "다른 분반 리포트"),
            lmsTodoItems(tasks, boards, courses, setOf(8), now).map { it.title })
        assertEquals(emptyList(), lmsTodoItems(tasks, boards, courses, emptySet(), now))
        assertEquals(listOf("LMS 과제", "다른 분반 리포트"),
            lmsTodoItems(tasks, boards, courses, setOf(7, 8), Instant.parse("2026-11-24T14:45:00Z")).map { it.title })
        assertEquals(listOf(0, 0),
            lmsTodoItems(tasks, boards, courses, setOf(7, 8), Instant.parse("2026-11-25T14:59:00Z")).map { it.daysLeft })
    }

    @Test fun lmsFeedAnnouncementResolvesBySchoolIdsWithDuplicateCourseNames() {
        val state = AppState(courses = listOf(LmsCourse(7, "수업"), LmsCourse(8, "수업")))
        val task = LmsTask(1, "notice", "휴강 공지", course_name = "수업",
            url = "https://knulms.kongju.ac.kr/courses/8/discussion_topics/42?module_item_id=3#reply")
        assertEquals(8, state.courseIdForTask(task))
        assertEquals(42L, task.announcementId())
        assertEquals(42L, task.copy(url = null, external_id = "announcement:42").announcementId())
        assertNull(task.copy(url = null, external_id = "planner:42").announcementId())
    }

    @Test fun lmsFeedAssignmentUsesCanvasIdFromLinkOrExternalKey() {
        val assignment = LmsTask(-1234, "assignment", "과제", url = "/courses/8/assignments/54?module_item_id=20")
        assertEquals(54L, assignment.assignmentId())
        val quizLink = assignment.copy(url = "/courses/8/quizzes/12")
        assertEquals(54L, quizLink.copy(external_id = "assignment:54").assignmentId())
        assertNull(quizLink.copy(external_id = "planner:54").assignmentId())
    }

    @Test fun chatAssignmentLinksUseTheSchoolHostAndBothIds() {
        val url = "https://knulms.kongju.ac.kr/courses/8/assignments/54"
        val target = assertNotNull(chatAssignmentTarget("$url#knu-pick-assignment"))
        assertEquals(LmsCourseItemTarget(8, LmsCourseItemKind.Assignment, 54L), target)
        assertEquals(url, target.assignmentDetailUrl())
        assertNull(chatAssignmentTarget(url))
        assertNull(chatAssignmentTarget(url.replace("knulms.kongju.ac.kr", "knulms.kongju.ac.kr.example.org") + "#knu-pick-assignment"))
        assertNull(chatAssignmentTarget(url.replace("courses/8", "courses/2147483648") + "#knu-pick-assignment"))
    }

    @Test fun homeTodoCanOpenTheExactLectureFromItsSchoolLink() {
        val courses = listOf(LmsCourse(7, "수업"), LmsCourse(8, "수업"))
        val task = LmsTask(-1, "lecture", "강의", course_name = "수업",
            url = "https://knulms.kongju.ac.kr/courses/8/modules/items/42?from=feed")
        assertEquals(LmsCourseItemTarget(8, LmsCourseItemKind.Learning, 42L), task.courseItemTarget(courses))
        assertNull(task.copy(url = "/courses/8/modules").courseItemTarget(courses))
    }

    @Test fun incompleteLearningDetailsKeepCachedLecturesOnlyForUnverifiedActiveCourses() {
        val courses = listOf(LmsCourse(7, "수업"), LmsCourse(8, "수업"), LmsCourse(9, "종료된 수업"))
        val lectures = courses.map {
            val course = it.course_id
            LmsTask(-course, "lecture", "강의", url = "/courses/$course/modules/items/42",
                external_id = "lecture_item:$course:42", due_date = "2026-11-30")
        }
        val previous = DeviceLmsData(courses, lectures)
        val fresh = DeviceLmsData(courses.take(2), emptyList(), lecture_detail_course_ids = listOf(8))
        val merged = fresh.retaining(previous)
        assertEquals(listOf("lecture_item:7:42"), merged.tasks.map { it.external_id })
        assertTrue(fresh.copy(lecture_detail_course_ids = listOf(7, 8)).retaining(merged).tasks.isEmpty())
        val serialized = DevicePortalCodec.encodeForServer(snapshot().copy(lms = merged))
        assertNull(DevicePortalCodec.decode(serialized).lms?.lecture_detail_course_ids)
    }

    @Test fun lmsNotificationTargetSurvivesOpeningTheLmsScreenUntilConsumed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture(cached = snapshot(), loggedIn = true)
        try {
            val task = LmsTask(-1234, "assignment", "과제", course_name = "수업", external_id = "assignment:54")
            val target = assertNotNull(task.courseItemTarget(f.controller.state.value.courses))
            assertEquals(LmsCourseItemTarget(7, LmsCourseItemKind.Assignment, 54L), target)
            f.controller.openLms(target)
            assertEquals("lms", f.controller.state.value.requestedScreen)
            f.controller.consumeScreenRequest()
            assertEquals(target, f.controller.state.value.requestedLmsItem)
            val next = target.copy(kind = LmsCourseItemKind.Announcement, itemId = 87L)
            f.controller.openLms(next)
            f.controller.consumeLmsItemRequest(target)
            assertEquals(next, f.controller.state.value.requestedLmsItem)
            f.controller.consumeLmsItemRequest(next)
            assertNull(f.controller.state.value.requestedLmsItem)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun lmsSyncAndLocalTaskActionsNeverUseServerCollectionOrDeviceIdsAsDatabaseIds() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent(); f.native.pending.complete(snapshot()); runCurrent()
            f.controller.taskDone(f.controller.state.value.tasks.single()); runCurrent()
            assertTrue(f.native.value!!.lms!!.tasks.single().is_done)
            f.controller.sync("lms", null); runCurrent()
            assertEquals(2, f.native.calls)
            assertTrue(f.controller.state.value.tasks.single().is_done)
            f.controller.deleteTask(f.controller.state.value.tasks.single()); runCurrent()
            assertTrue(f.controller.state.value.tasks.isEmpty())
            assertEquals(listOf("assignment:7"), f.native.value!!.lms!!.deleted_ids)
            assertTrue(f.requests.none { it.first.contains("/lms/sync") || it.first.contains("/tasks/-") })
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun offlineServerDoesNotPreventNativeLmsSyncOrReplaceItsUploadStatus() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            val original = snapshot()
            f.login(); runCurrent(); f.native.pending.complete(original); runCurrent()
            val lms = requireNotNull(original.lms)
            val fresh = lms.copy(tasks = lms.tasks.map { it.copy(title = "학교에서 수정한 과제") })
            f.native.pending = CompletableDeferred(original.copy(lms = fresh))
            f.offline = true
            f.controller.sync("lms", null); runCurrent()
            assertEquals(1001L, f.native.value!!.synced_at)
            val issue = assertNotNull(f.controller.state.value.academicSyncIssue)
            assertTrue(issue.contains("휴대폰에 저장"))
            assertTrue(issue.contains("서버 반영"))
            f.controller.setForeground(true); runCurrent(); advanceTimeBy(4000); runCurrent()
            assertEquals(issue, f.controller.state.value.academicSyncIssue)
            assertEquals(fresh.tasks, f.controller.state.value.tasks)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }
}
