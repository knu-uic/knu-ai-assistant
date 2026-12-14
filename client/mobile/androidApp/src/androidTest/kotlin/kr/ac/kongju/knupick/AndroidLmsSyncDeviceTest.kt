package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.DevicePortalData
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidLmsSyncDeviceTest {
    private val student = "20990001"
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun scheduledCanvasReadAndPortalWarmupStartTogetherAndBoardsUseTheFreshRoster() = runBlocking {
        val canvasStarted = CompletableDeferred<Unit>()
        val preparingPortal = CompletableDeferred<Unit>()
        val boardsStarted = CompletableDeferred<Unit>()
        val freshCourses = listOf(LmsCourse(51, "데이터베이스", "2026년 2학기"))
        val result = withTimeout(5_000) {
            syncWithPreparedPortal(
                readLms = { onCourses ->
                    canvasStarted.complete(Unit)
                    preparingPortal.await()
                    onCourses(freshCourses)
                    boardsStarted.await()
                    "canvas"
                },
                preparePortal = {
                    preparingPortal.complete(Unit)
                    canvasStarted.await()
                },
                readBoards = { courses ->
                    assertEquals(freshCourses, courses)
                    boardsStarted.complete(Unit)
                    "boards"
                },
            )
        }
        assertEquals("canvas" to "boards", result)
    }

    @Test fun liveScheduledSyncUsesTheCanvasAndPortalPaths() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_live_background_portal") == "true")
        val owner = checkNotNull(context.getSharedPreferences("knu_lms_background", 0).getString("owner", null))
        withTimeout(150_000) { AndroidLmsBackground.run(context, owner) }
        Unit
    }

    @Test fun weeklyLookupDefersRunningBackgroundSyncAndKeepsTheSessionExclusive() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val background = async {
                SchoolSyncCoordinator.withBackgroundLms(busy = "busy", deferred = "retry") {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally { closed.complete(Unit) }
                }
            }
            started.await()
            SchoolSyncCoordinator.withWeeklyRead {
                assertTrue(closed.isCompleted)
                assertEquals("retry", SchoolSyncCoordinator.withBackgroundLms(busy = "busy", deferred = "retry") {
                    error("A background sync overlapped the weekly read")
                })
            }
            assertEquals("retry", background.await())
            assertEquals("synced", SchoolSyncCoordinator.withBackgroundLms(busy = "busy", deferred = "retry") { "synced" })
        }
    }

    @Test fun canvasUsesItsTokenWithoutReadingWebViewCookies() = runBlocking {
        val client = HttpClient(MockEngine { request ->
            assertEquals("knulms.kongju.ac.kr", request.url.host)
            assertEquals("Bearer canvas-test-token", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers[HttpHeaders.Cookie])
            val body = when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> """{"id":41,"login_id":"20990001"}"""
                "/api/v1/courses" -> """[{"id":7,"name":"Canvas 과목","is_favorite":true}]"""
                else -> error("Unexpected Canvas request: ${request.url.encodedPath}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val reader = AndroidLmsReader(client = client, sessionCookie = { error("Canvas must not read WebView cookies") },
            canvasToken = "canvas-test-token")
        try {
            reader.verify(student)
            assertEquals(setOf(7), reader.courseFavoriteIds())
        } finally { reader.close() }
    }

    @Test fun rejectedTokenFallsBackToAVerifiedSchoolCookie() = runBlocking {
        var rejected = false
        val client = HttpClient(MockEngine { request ->
            if (request.headers[HttpHeaders.Authorization] != null) {
                respond("{}", HttpStatusCode.Unauthorized)
            } else {
                assertTrue(rejected)
                assertEquals("school=fixture", request.headers[HttpHeaders.Cookie])
                respond("""{"id":41,"login_id":"20990001"}""")
            }
        })
        val reader = AndroidLmsReader(client = client, sessionCookie = { "school=fixture" }, canvasToken = "revoked",
            onCanvasTokenRejected = { rejected = true })
        try { reader.verify(student); assertTrue(rejected) }
        finally { reader.close() }
    }

    @Test fun independentTokenReaderLeavesWebViewRecoveryToTheSharedSession() = runBlocking {
        val client = HttpClient(MockEngine { respond("{}", HttpStatusCode.Unauthorized) })
        val reader = AndroidLmsReader(
            client = client, canvasToken = "revoked", allowWebViewSession = false,
            sessionCookie = { error("An independent reader must not use WebView cookies") },
        )
        try {
            reader.verify(student)
            fail("A rejected Canvas token should request reconnect")
        } catch (_: LmsSessionExpired) {
            assertFalse(reader.hasCanvasToken)
        } finally { reader.close() }
    }

    @Test fun todoLecturesRunThreeAtATimeAndShareOneReconnect() = runBlocking {
        val courses = (1..6).map { LmsCourse(it, "과목 $it") }
        val groupStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempts = mutableMapOf<Int, Int>()
        var active = 0
        var peak = 0
        var reconnects = 0
        withTimeout(5_000) {
            val refresh = async {
                readTodoLectures(courses, read = { course ->
                    val id = course.course_id
                    val attempt = attempts.getOrDefault(id, 0) + 1
                    attempts[id] = attempt
                    active++
                    peak = maxOf(peak, active)
                    if (active == 3) groupStarted.complete(Unit)
                    try {
                        release.await()
                        if (id <= 2 && attempt == 1) throw LmsSessionExpired()
                        if (id == 3) throw LmsFetchFailed(503)
                        emptyList()
                    } finally { active-- }
                }, reconnect = {
                    assertEquals(0, active)
                    reconnects++
                    true
                })
            }
            groupStarted.await()
            assertEquals(3, attempts.size)
            release.complete(Unit)
            assertEquals(setOf(1, 2, 4, 5, 6), refresh.await().keys)
            assertEquals(3, peak)
            assertEquals(1, reconnects)
            assertEquals(listOf(2, 2, 1, 1, 1, 1), (1..6).map(attempts::get))
        }
    }

    @Test fun stalledPortalStageCanOnlyReloadOnceAndProgressRestartsItsTimer() {
        val recovery = PortalStageReload()
        assertFalse(recovery.shouldReload("entry", "opening", 0))
        assertFalse(recovery.shouldReload("entry", "redirect", 11_999))
        assertFalse(recovery.shouldReload("entry", "redirect", 23_998))
        assertTrue(recovery.shouldReload("entry", "redirect", 23_999))
        assertFalse(recovery.shouldReload("entry", "redirect", 40_000))
        assertFalse(recovery.shouldReload("identity", "waiting", 41_000))
        assertTrue(recovery.shouldReload("identity", "waiting", 53_000))
    }

    @Test fun todoRefreshPublishesOneSourceWhileTheOtherIsPending() = runBlocking {
        val server = "https://todo-test-${UUID.randomUUID()}.example"
        val store = AndroidAcademicStore(context)
        val initial = DevicePortalData(student, "시험 학생", "시험 학과", 1, synced_at = 1,
            lms = DeviceLmsData(emptyList(), listOf(LmsTask(1, "assignment", "기존 과제"))),
            portal_boards = PortalBoardsSnapshot(2026, 2))
        val pendingLms = CompletableDeferred<Unit>()
        val reportsSaved = CompletableDeferred<Unit>()
        val failure = IllegalArgumentException("LMS 조회 실패")
        store.write(server, initial)
        try {
            withTimeout(5_000) {
                val refresh = async { runCatching {
                    refreshTodoSources(
                        refreshLms = { pendingLms.await(); throw failure },
                        refreshReports = {
                            store.update(server, student) { it.copy(portal_boards = PortalBoardsSnapshot(2027, 1)) }
                            reportsSaved.complete(Unit)
                        },
                    )
                } }
                reportsSaved.await()
                assertFalse(refresh.isCompleted)
                val partial = requireNotNull(store.read(server, student))
                assertEquals(2027, partial.portal_boards?.year)
                assertEquals(initial.lms, partial.lms)
                pendingLms.complete(Unit)
                assertSame(failure, refresh.await().exceptionOrNull())
                assertEquals(partial, store.read(server, student))
            }
        } finally { store.clear(server) }
    }

    @Test fun todoRefreshKeepsWorkingAfterTheOtherSourceFails() = runBlocking {
        val reportsFailed = CompletableDeferred<Unit>()
        val allowLms = CompletableDeferred<Unit>()
        val failure = IllegalArgumentException("포털 조회 실패")
        var lmsSaved = false
        withTimeout(5_000) {
            val refresh = async { runCatching {
                refreshTodoSources(
                    refreshLms = { allowLms.await(); lmsSaved = true },
                    refreshReports = { reportsFailed.complete(Unit); throw failure },
                )
            } }
            reportsFailed.await()
            assertFalse(refresh.isCompleted)
            allowLms.complete(Unit)
            assertSame(failure, refresh.await().exceptionOrNull())
            assertTrue(lmsSaved)
        }
    }

    @Test fun announcementsAreBatchedAndMergedUntilDailyReconciliation() = runBlocking {
        val first = Instant.parse("2026-11-25T00:00:00.321Z")
        val second = first.plusSeconds(900)
        val third = first.plusSeconds(86400)
        val starts = mutableListOf<String>()
        var failDelta = false
        val reader = AndroidLmsReader(HttpClient(MockEngine { request ->
            val response = when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> """{"id":41,"login_id":"20990001"}"""
                "/api/v1/courses" -> """[{"id":7,"name":"A","is_favorite":false},{"id":8,"name":"B","is_favorite":false}]"""
                "/api/v1/announcements" -> {
                    assertEquals(listOf("course_7", "course_8"), request.url.parameters.getAll("context_codes[]"))
                    val since = checkNotNull(request.url.parameters["start_date"])
                    starts.add(since)
                    if (failDelta) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
                    when (since) {
                        "2026-11-11" -> """[
                            {"id":1,"context_code":"course_7","title":"keep","posted_at":"2026-11-24T23:00:00Z"},
                            {"id":2,"context_code":"course_8","title":"delete","posted_at":"2026-11-24T22:00:00Z"}]"""
                        "2026-11-25T00:00:00Z" -> """[
                            {"id":3,"context_code":"course_8","title":"new","posted_at":"2026-11-25T00:00:00Z"},
                            {"id":3,"context_code":"course_8","title":"new","posted_at":"2026-11-25T00:00:00Z"}]"""
                        "2026-11-12" -> """[
                            {"id":1,"context_code":"course_7","title":"edited","posted_at":"2026-11-24T23:00:00Z"},
                            {"id":3,"context_code":"course_8","title":"new","posted_at":"2026-11-25T00:00:00Z"}]"""
                        else -> error("Unexpected announcement boundary")
                    }
                }
                else -> error("Unexpected request")
            }
            respond(response)
        })) { "canvas=fixture" }
        try {
            val before = reader.read(student, now = first)
            assertEquals(first.toEpochMilli(), before.announcementSyncedAt)
            failDelta = true
            val failure = runCatching { reader.read(student, before, second) }.exceptionOrNull()
            assertEquals(503, (failure as? LmsFetchFailed)?.status)
            failDelta = false
            val delta = reader.read(student, before, second)
            assertEquals(listOf("keep", "delete", "new"), delta.tasks.map { it.title })
            assertEquals("B", delta.tasks.last().course_name)
            assertEquals(second.toEpochMilli(), delta.announcementSyncedAt)
            assertEquals(first.toEpochMilli(), delta.announcementReconciledAt)

            val reconciled = reader.read(student, delta, third)
            assertEquals(listOf("edited", "new"), reconciled.tasks.map { it.title })
            assertEquals(third.toEpochMilli(), reconciled.announcementReconciledAt)
            assertEquals(listOf("2026-11-11", "2026-11-25T00:00:00Z", "2026-11-25T00:00:00Z", "2026-11-12"), starts)
        } finally { reader.close() }
    }

    @Test fun rosterAndAssignmentsReadOnlyTheirOwnCanvasEndpoints() = runBlocking {
        val paths = mutableListOf<String>()
        val reader = AndroidLmsReader(HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            paths += path
            respond(when (path) {
                "/api/v1/users/self/profile" -> """{"id":41,"login_id":"20990001"}"""
                "/api/v1/courses" -> """[{"id":7,"name":"A","is_favorite":true}]"""
                "/api/v1/courses/7/assignment_groups" -> "[]"
                "/api/v1/courses/7/assignments" -> """[{"id":3,"name":"A3","course_id":7}]"""
                else -> error("Unexpected request")
            })
        })) { "canvas=fixture" }
        try {
            reader.verify(student)
            val roster = reader.readCourses()
            assertEquals(listOf("/api/v1/users/self/profile", "/api/v1/courses"), paths)
            assertEquals(setOf(7), roster.favoriteIds())
            paths.clear()
            reader.verify(student)
            val assignments = reader.courseAssignments(roster.courses.single().course_id)
            assertEquals(listOf("/api/v1/users/self/profile", "/api/v1/courses/7/assignment_groups", "/api/v1/courses/7/assignments"), paths)
            assertEquals(listOf(3L), assignments.flatMap { it.assignments }.map { it.id })
        } finally { reader.close() }
    }

    @Test fun validatorReusesCachedBodiesAndContinuesPagination() = runBlocking {
        val server = "https://cache-test-${UUID.randomUUID()}.example"
        val now = Instant.parse("2026-11-25T00:00:00Z")
        val coursePath = "/api/v1/courses"
        val seen = mutableListOf<Pair<Boolean, String?>>()
        var round = 0
        fun reader(cache: AndroidCanvasReadCache) = AndroidLmsReader(HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> {
                    assertNull(request.headers[HttpHeaders.IfNoneMatch])
                    respond("""{"id":41,"login_id":"20990001"}""")
                }
                coursePath -> {
                    val next = request.url.parameters["page"] == "2"
                    val tag = request.headers[HttpHeaders.IfNoneMatch]
                    seen += next to tag
                    if (round == 1 && !next) respond("", HttpStatusCode.NotModified)
                    else if (next) respond(
                        if (round == 0) """[{"id":8,"name":"B","is_favorite":false}]"""
                        else """[{"id":8,"name":"B changed","is_favorite":false}]""",
                        headers = headersOf(HttpHeaders.ETag, if (round == 0) "\"b-1\"" else "\"b-2\""),
                    ) else respond(
                        """[{"id":7,"name":"A","is_favorite":false}]""",
                        headers = headersOf(HttpHeaders.ETag to listOf("\"a\""),
                            HttpHeaders.Link to listOf("<https://knulms.kongju.ac.kr/api/v1/courses?page=2>; rel=\"next\"")),
                    )
                }
                "/api/v1/announcements" -> respond("[]")
                else -> error("Unexpected request")
            }
        }), readCache = cache) { "canvas=fixture" }

        val cache = AndroidCanvasReadCache(context, server, student)
        try {
            val before = reader(cache).let { try { it.read(student, now = now) } finally { it.close() } }
            assertEquals(listOf("A", "B"), before.courses.map { it.course_name })
            round = 1
            val freshCache = AndroidCanvasReadCache(context, server, student)
            val checked = reader(freshCache).let { try { it.read(student, before, now.plusSeconds(900)) } finally { it.close() } }
            assertEquals(listOf("A", "B changed"), checked.courses.map { it.course_name })
            assertEquals(listOf(false to null, true to null, false to "\"a\"", true to "\"b-1\""), seen)
        } finally { cache.clear() }
    }
}
