package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.AcademicField
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.PortalCounselingSelection
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.SchoolPortalConnection
import kr.ac.kongju.knupick.data.TimetableTerm
import kr.ac.kongju.knupick.data.timetableTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Clock

@RunWith(AndroidJUnit4::class)
class SchoolPortalSessionDeviceTest {
    @Test fun directEclassRequestDefersAnAutomaticReadWithoutOverlappingTheFrame() = runBlocking {
        withTimeout(5_000) {
            val access = PortalEclassAccess()
            val automaticStarted = CompletableDeferred<Unit>()
            val automaticClosed = CompletableDeferred<Unit>()
            val automatic = async {
                try {
                    access.withBackgroundRead {
                        automaticStarted.complete(Unit)
                        try { awaitCancellation() } finally { automaticClosed.complete(Unit) }
                    }
                } catch (_: BackgroundPortalBoardReadDeferred) { "deferred" }
            }
            automaticStarted.await()
            val resumed = CompletableDeferred<Unit>()
            val selected = access.withForeground {
                assertTrue(automaticClosed.isCompleted)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    access.awaitForeground()
                    access.withBackgroundRead { resumed.complete(Unit) }
                }
                assertTrue(!resumed.isCompleted)
                try {
                    access.withBackgroundRead { error("An automatic read overlapped the direct read") }
                } catch (_: BackgroundPortalBoardReadDeferred) { "selected" }
            }
            assertEquals("selected", selected)
            assertEquals("deferred", automatic.await())
            resumed.await()
        }
    }

    @Test fun directReportRefreshUsesThePortalWhileAutomaticBoardWorkYields() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("livePortalBoardPriority") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val courseId = requireNotNull(args.getString("portalCourseId")?.toIntOrNull())
        val password = AndroidSchoolCredentials(context).read(server, account.student_id)
        val started = CompletableDeferred<Unit>()
        val automatic = async {
            val request = AndroidPortalClient.Request(account.student_id, password, {}, "eclass", null,
                backgroundBoardRead = true)
            try {
                SchoolPortalSessions.use(context, server, request) { portal, _ ->
                    checkNotNull(portal)
                    started.complete(Unit)
                    awaitCancellation()
                }
            } catch (_: BackgroundPortalBoardReadDeferred) { true }
        }
        try {
            withTimeout(60_000) { started.await() }
            withTimeout(45_000) {
                AndroidPortalClient(context).refreshLmsBoard(server, account.student_id, courseId, PortalBoardCategory.Reports)
                assertTrue(automatic.await())
                val boards = requireNotNull(AndroidAcademicStore(context).read(server, account.student_id)?.portal_boards)
                assertTrue(boards.isFresh(courseId, PortalBoardCategory.Reports, System.currentTimeMillis()))
            }
        } finally { automatic.cancelAndJoin() }
    }

    @Test fun initialAcademicDataArrivesWhileCanvasSetupIsPending() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val password = AndroidSchoolCredentials(context).read(server, account.student_id)
        val fields = AcademicField.entries.toSet()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var client: AndroidPortalClient
            scenario.onActivity { client = AndroidPortalClient(context).also { portal -> portal.attach(it) } }
            try {
                runBlocking {
                    withTimeout(140_000L) {
                        val preparing = CompletableDeferred<Unit>()
                        val canvas = CompletableDeferred<Unit>()
                        val academic = CompletableDeferred<Set<AcademicField>>()
                        val started = System.currentTimeMillis()
                        val sync = async {
                            client.recoverSchoolData(account, fields, includeLms = true, password,
                                onStep = {}, onPartial = { snapshot ->
                                    val observed = snapshot.academic_observations.filterValues { it.observed_at >= started }.keys
                                    if (observed.containsAll(fields)) academic.complete(observed)
                                }, prepareLms = {
                                    preparing.complete(Unit)
                                    canvas.await()
                                })
                        }
                        preparing.await()
                        assertEquals(fields, academic.await())
                        assertTrue("Academic data must arrive before Canvas setup finishes", !canvas.isCompleted)
                        assertTrue("LMS sync should still be waiting for Canvas", sync.isActive)
                        sync.cancelAndJoin()
                    }
                }
            } finally {
                scenario.onActivity { client.detach(it) }
            }
        }
    }

    @Test fun freshLoginStartsTheIntegratedPortalBeforeLmsAuthenticationCompletes() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val student = requireNotNull(AndroidAcademicStore(context).read(server)).student_id
        val password = requireNotNull(AndroidSchoolCredentials(context).read(server, student))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var client: AndroidPortalClient
            scenario.onActivity { client = AndroidPortalClient(context).also { portal -> portal.attach(it) } }
            try {
                runBlocking {
                    withTimeout(90_000L) {
                        var portalStartedDuringAuthentication = false
                        val login = client.authenticate(student, password) {
                            val portal = SchoolPortalSessions.connectionState.value
                            if (portal?.student == student && portal.status == SchoolPortalConnection.Connecting) {
                                portalStartedDuringAuthentication = true
                            }
                        }
                        assertTrue("Integrated portal navigation should start while authenticating LMS", portalStartedDuringAuthentication)
                        assertEquals(student, login.studentId)
                        val request = AndroidPortalClient.Request(student, null, {}, "portal", null,
                            academicFields = setOf(AcademicField.Timetable))
                        SchoolPortalSessions.connectionState.first {
                            it?.student == student && it.status == SchoolPortalConnection.Connected
                        }
                        SchoolPortalSessions.use(context, server, request) { session, _ ->
                            assertTrue("The login connection should be available for the initial timetable read", session?.valid == true)
                        }
                    }
                }
            } finally {
                scenario.onActivity { client.detach(it) }
            }
        }
    }

    @Test fun firstAcademicSyncGetsTheCurrentDefaultTimetableWithoutCachedSchoolData() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val student = requireNotNull(AndroidAcademicStore(context).read(server)).student_id
        val password = AndroidSchoolCredentials(context).read(server, student)
        val current = TimetableTerm.regularTermAt(Clock.System.now())
        val request = AndroidPortalClient.Request(student, password, {}, "portal", null,
            academicFields = setOf(AcademicField.Profile, AcademicField.Timetable))
        val result = withTimeout(145_000L) { runSchoolBrowser(context, server, request).data }
        val term = requireNotNull(result?.timetable.timetableTerm())
        assertTrue("Default timetable must cover the current school term",
            term.year > current.year || (term.year == current.year &&
                (current.semester == 1 || term.semester == 2 || term.semester == 4)))
        assertTrue(result?.academic_observations?.containsKey(AcademicField.Timetable) == true)
    }

    @Test fun preparesAnApplicationWithoutSendingIt() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val student = account.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)
        suspend fun run(task: SchoolCounselingRequest) = runSchoolBrowser(context, server, AndroidPortalClient.Request(
            student, password, {}, "counseling", null, counseling = task,
        )).counseling
        withTimeout(160_000L) {
            val advisors = requireNotNull(run(SchoolCounselingRequest.Directory)?.advisors)
            val advisor = requireNotNull(advisors.advisors.firstOrNull { it.portal_id != null })
            val options = requireNotNull(run(SchoolCounselingRequest.Options(advisor, "online"))?.options)
            val application = CounselingApplication(advisor.name, "online", "앱 신청 준비 검증", "전송 없이 준비 단계만 확인합니다.",
                listOf(options.topics.first()), advisor_department = advisor.department, advisor_source = advisor.source,
                advisor_portal_id = advisor.portal_id)
            var prepared = false
            val result = withTimeout(45_000L) {
                run(SchoolCounselingRequest.Submit(application) { baseline ->
                    assertEquals(advisor.portal_id, baseline.advisorId)
                    prepared = true
                    false
                })
            }
            assertTrue("The portal did not reach a prepared application", prepared)
            assertEquals(null, result?.receiptKey)
        }
    }

    @Test fun readsTheCancellationReceiptWithoutSendingACancellation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val password = AndroidSchoolCredentials(context).read(server, account.student_id)
        suspend fun read(task: SchoolCounselingRequest) = runSchoolBrowser(context, server, AndroidPortalClient.Request(
            account.student_id, password, {}, "counseling", null, counseling = task,
        )).counseling

        val to = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).toString()
        withTimeout(160_000L) {
            val history = requireNotNull(read(SchoolCounselingRequest.History("2022-01-01", to))?.history)
            assertTrue(history.success)
            val candidate = history.items.firstOrNull { it.canCancel }
                ?: history.items.firstOrNull { it.portal_key != null }
            assumeTrue("Requires a counseling record to check against the portal", candidate != null)
            val record = requireNotNull(candidate)
            val target = PortalCounselingSelection(record, history.from, history.to)
            val detail = read(SchoolCounselingRequest.History(history.from, history.to, record.portal_key))?.detail
            assertTrue("The portal could not open the detail for the exact history row", detail?.success == true)
            val checked = read(SchoolCounselingRequest.Cancellation(target))?.cancellation
            assertEquals(if (record.status == "취소") CounselingCancellationObservation.Canceled
                else CounselingCancellationObservation.Unchanged, checked)
            if (record.canCancel) {
                var prepared = false
                val result = read(SchoolCounselingRequest.Cancellation(target) {
                    prepared = true
                    false
                })
                assertTrue("The school cancellation form did not prepare the exact row", prepared)
                assertEquals(CounselingCancellationObservation.Ready, result?.cancellation)
            }
        }
    }

    @Test fun academicReadsAndCounselingHistoryReuseTheSharedReader() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val store = AndroidAcademicStore(context)
        val saved = requireNotNull(store.read(server)) { "An existing school account is required" }
        val student = saved.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)
        val fields = setOf(AcademicField.Profile, AcademicField.GradeDistribution,
            AcademicField.CumulativeGrades, AcademicField.GraduationCredits)

        suspend fun academic() = runSchoolBrowser(context, server, AndroidPortalClient.Request(
            student, password, {}, "portal", saved, academicFields = fields,
        )).data
        suspend fun history(to: String) = runSchoolBrowser(context, server, AndroidPortalClient.Request(
            student, password, {}, "counseling", null, counseling = SchoolCounselingRequest.History("2022-01-01", to),
        )).counseling?.history

        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).toString()
        withTimeout(200_000L) {
            for (to in listOf(today, "2022-01-02")) {
                val nextAcademic = async { academic() }
                val nextHistory = async { history(to) }
                assertEquals(fields, nextAcademic.await()?.academic_observations?.keys)
                assertTrue("Counseling history did not apply the selected dates",
                    nextHistory.await()?.let { it.success && it.to == to } == true)
            }
            assertEquals(saved, store.read(server, student))
        }
    }

    @Test fun timetableAndEclassUseTheSharedReaderOnFreshAndReusedTabs() = runBlocking {
        val registry = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = registry.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val store = AndroidAcademicStore(context)
        val profile = requireNotNull(store.read(server)) { "An existing school account is required" }
        val student = profile.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)
        val courses = profile.lms?.courses.orEmpty().filter { !it.term.isNullOrBlank() }
        require(courses.isNotEmpty()) { "An existing E-Class course is required" }
        val term = TimetableTerm(2025, 4)

        suspend fun timetable() = runSchoolBrowser(context, server, AndroidPortalClient.Request(
            student, password, {}, "portal", profile,
            academicFields = setOf(AcademicField.Timetable), timetableTerm = term,
        )).timetable
        suspend fun reports() = readPortalBoards(context, server, student, courses, category = PortalBoardCategory.Reports)

        withTimeout(180_000) {
            val selected = async { timetable() }
            val firstReports = async { reports() }
            assertEquals(term, selected.await().timetableTerm())
            val reportedCourses = firstReports.await()?.courses.orEmpty()
            assertTrue("E-Class reports did not load", reportedCourses.isNotEmpty())
            assertEquals(term, timetable().timetableTerm())
            val course = courses.first { it.course_id in reportedCourses }
            val board = readPortalBoards(context, server, student, listOf(course), category = PortalBoardCategory.Board)
            assertTrue("The reused E-Class tab did not return its board list",
                board?.courses?.get(course.course_id)?.containsKey(PortalBoardCategory.Board) == true)
            assertEquals(profile.timetable, store.read(server, student)?.timetable)
            assertEquals(profile.portal_boards, store.read(server, student)?.portal_boards)
        }
    }

    @Test fun readsAndReopensIntegratedPortalTabs() = runBlocking {
        val registry = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = registry.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val profile = requireNotNull(AndroidAcademicStore(context).read(server)) { "An existing school account is required" }
        val student = profile.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)

        suspend fun academic(section: PortalAcademicSection) = runSchoolBrowser(context, server,
            AndroidPortalClient.Request(student, password, {}, "portal", profile, academicSection = section)).data
        suspend fun counseling(task: SchoolCounselingRequest) = runSchoolBrowser(context, server,
            AndroidPortalClient.Request(student, password, {}, "counseling", null, counseling = task)).counseling

        val through = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).toString()
        val courses = profile.lms?.courses.orEmpty().filter { !it.term.isNullOrBlank() }
        withTimeout(180_000) {
            val advisors = async { counseling(SchoolCounselingRequest.Directory) }
            val boards = async {
                require(courses.isNotEmpty()) { "An existing E-Class course is required" }
                readPortalBoards(context, server, student, courses, category = PortalBoardCategory.Reports)
            }
            assertTrue("Counseling directory did not load", advisors.await()?.advisors?.success == true)
            val reportCourses = boards.await()?.courses.orEmpty()
            assertTrue("E-Class reports did not load", reportCourses.isNotEmpty())
            assertTrue("The counseling form could not be reused",
                counseling(SchoolCounselingRequest.Directory)?.advisors?.success == true)

            val timetable = async { academic(PortalAcademicSection.Timetable) }
            val history = async { counseling(SchoolCounselingRequest.History("2022-01-01", through)) }
            assertTrue("Timetable data is missing", timetable.await()?.timetable != null)
            assertTrue("Counseling history did not load", history.await()?.history?.success == true)

            val empty = async { counseling(SchoolCounselingRequest.History("2022-01-01", "2022-01-02")) }
            val again = async { academic(PortalAcademicSection.Timetable) }
            assertTrue("A reused timetable tab did not return its data", again.await()?.timetable != null)
            assertTrue("The reused history tab did not apply the new dates",
                empty.await()?.history?.let { it.success && it.to == "2022-01-02" } == true)

            val grades = async { academic(PortalAcademicSection.Grades) }
            val credits = async { academic(PortalAcademicSection.Credits) }
            assertTrue("Grades did not load", grades.await()?.cumulative_grades != null)
            assertTrue("Graduation credits did not load", credits.await()?.graduation_credits != null)

            val course = courses.first { it.course_id in reportCourses }
            val reusedReports = readPortalBoards(context, server, student, listOf(course), category = PortalBoardCategory.Reports)
            assertTrue("The E-Class tab could not be reused", reusedReports?.courses?.isNotEmpty() == true)
        }
    }
}
