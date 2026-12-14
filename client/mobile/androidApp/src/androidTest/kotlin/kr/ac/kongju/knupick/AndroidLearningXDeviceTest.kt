package kr.ac.kongju.knupick

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.CanvasAccessToken
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsAlertType
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AndroidLearningXDeviceTest {
    private val course = LmsCourse(51, "테스트 강의")
    private val student = "20990001"
    private val host = "knulms.kongju.ac.kr"

    private class TemporaryTokenFiles(context: Context) : ContextWrapper(context), AutoCloseable {
        private val directory = Files.createTempDirectory(context.cacheDir.toPath(), "learningx-tokens-").toFile()
        override fun getNoBackupFilesDir(): File = directory
        override fun close() { directory.deleteRecursively() }
    }

    @Test fun tokenLaunchReadsTheModulesAndRenewsARejectedLearningSession() = runBlocking {
        var launches = 0
        var issued = 0
        var rejectFirstSession = false
        var moduleReads = 0
        var videoCompleted = false
        fun jwt(version: Int) = "header.eyJleHAiOjQxMDI0NDQ4MDB9.signature$version"
        fun client() = HttpClient(MockEngine { request ->
            assertEquals(host, request.url.host)
            assertNull(request.headers[HttpHeaders.Cookie])
            val authorization = request.headers[HttpHeaders.Authorization]
            val response = when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> {
                    assertEquals("Bearer canvas-token", authorization)
                    """{"id":71,"login_id":"$student"}"""
                }
                "/api/v1/courses/51/tabs" -> {
                    assertEquals("Bearer canvas-token", authorization)
                    """[{"label":"주차 학습","html_url":"https://$host/courses/51/external_tools/62"}]"""
                }
                "/api/v1/courses/51/external_tools/sessionless_launch" -> {
                    assertEquals("Bearer canvas-token", authorization)
                    assertEquals("62", request.url.parameters["id"])
                    """{"url":"https://$host/courses/51/external_tools/62?verifier=${++launches}"}"""
                }
                "/courses/51/external_tools/62" -> {
                    assertNull(authorization)
                    """<form method="post" action="/learningx/lti/modulebuilder">
                        <input value="A&amp;B" type="hidden" name="oauth_signature">
                    </form>"""
                }
                "/learningx/lti/modulebuilder" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertNull(authorization)
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    assertEquals("oauth_signature=A%26B", body)
                    return@MockEngine respond("", headers = headersOf(HttpHeaders.SetCookie, "xn_api_token=${jwt(++issued)}; Path=/learningx"))
                }
                "/learningx/api/v1/courses/51/modules" -> {
                    moduleReads++
                    if (rejectFirstSession && authorization == "Bearer ${jwt(1)}") {
                        return@MockEngine respond("{}", HttpStatusCode.Unauthorized)
                    }
                    assertEquals("Bearer ${jwt(issued)}", authorization)
                    """[{"id":"11","title":"1주차","module_items":[{"module_item_id":101,"title":"영상",
                        "content_type":"attendance_item","completed":false,"attendance_status":"absent",
                        "content_data":{"item_id":301,"due_at":"2026-12-22T01:00:00Z",
                        "item_content_data":{"content_type":"mp4"}}}]}]"""
                }
                "/learningx/api/v1/courses/51/attendance_items/301" -> {
                    assertEquals("Bearer ${jwt(issued)}", authorization)
                    if (videoCompleted) """{"item_id":301,"attendance_data":{"progress":120,"completed":true,
                        "attendance_status":"attendance"},"item_content_data":{"duration":120}}"""
                    else """{"attendance_data":{"progress":30},"item_content_data":{"duration":120}}"""
                }
                else -> error("Unexpected request path ${request.url.encodedPath}")
            }
            respond(response, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { followRedirects = false }
        TemporaryTokenFiles(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            val canvas = CanvasAccessToken("canvas-token", 1)
            AndroidCanvasTokens(context).replace(student, null, canvas)
            suspend fun read(block: suspend (AndroidLmsReader) -> Unit) {
                val reader = AndroidLmsReader(client = client(), canvasToken = canvas.token,
                    learningXStore = AndroidCanvasTokens(context).learningXStore(student, canvas),
                    sessionCookie = { error("Token-backed LearningX must not read WebView cookies") })
                try {
                    reader.verify(student)
                    block(reader)
                } finally { reader.close() }
            }
            read { reader ->
                val content = reader.courseContent(course.course_id, requireLearningDetails = true, includeVideoProgress = true)
                val video = content.modules.single().items.single()
                assertEquals("absent", video.attendance)
                assertEquals(25, video.progressPercent)
                assertEquals("learning:51:101", reader.learningItemAlerts(course, content).single().key)
                assertEquals(25, reader.pendingLectures(course, content).single().progress)
                assertEquals("lecture_item:51:101", reader.pendingLectures(course).single().external_id)
                assertEquals(301L, video.attendanceItemId)
                videoCompleted = true
                val before = moduleReads
                val updated = checkNotNull(reader.courseVideoStatus(course.course_id, video))
                assertEquals(true, updated.completed)
                assertEquals("attendance", updated.attendance)
                assertNull(updated.progressPercent)
                assertEquals(before, moduleReads)
                assertEquals(updated, reader.courseVideoStatus(course.course_id, video.copy(attendanceItemId = null)))
                assertEquals(before + 1, moduleReads)
            }
            read { it.courseContent(course.course_id, requireLearningDetails = true) }
            assertEquals(1, launches)
            rejectFirstSession = true
            read { it.courseContent(course.course_id, requireLearningDetails = true) }
            read { it.courseContent(course.course_id, requireLearningDetails = true) }
            assertEquals(2, launches)
        }
    }

    @Test fun singleAssignmentStatusReadsOnlyTheRequestedAssignment() = runBlocking {
        val client = HttpClient(MockEngine { request ->
            assertEquals("/api/v1/courses/51/assignments/22", request.url.encodedPath)
            assertEquals("submission", request.url.parameters["include[]"])
            respond("""{"id":22,"submission_types":["online_upload"],"submission":{"workflow_state":"submitted"}}""")
        })
        val reader = AndroidLmsReader(client = client, canvasToken = "test")
        try { assertEquals(LmsSubmissionStatus.Submitted, reader.courseAssignmentStatus(course.course_id, 22)) }
        finally { reader.close() }
    }

    @Test fun weeklyReadUsesCanvasAfterLearningXRejectsTheListRequest() = runBlocking {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            requests += path
            val body = when (path) {
                "/api/v1/users/self/profile" -> """{"id":71,"login_id":"$student"}"""
                "/learningx/api/v1/courses/51/modules" -> {
                    return@MockEngine respond("{}", HttpStatusCode.NotFound)
                }
                "/api/v1/courses/51/modules" ->
                    """[{"id":10,"items_count":1,"items":[{"id":101,"title":"Canvas 자료","type":"File"}]}]"""
                else -> error("Unexpected request path $path")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val reader = AndroidLmsReader(client = client, sessionCookie = { "xn_api_token=fixture" })
        try {
            reader.verify(student)
            val content = reader.courseContent(course.course_id)
            assertTrue(content.fromCanvas)
            assertEquals("101", content.modules.single().items.single().id)
            assertEquals(listOf("/api/v1/users/self/profile", "/learningx/api/v1/courses/51/modules",
                "/api/v1/courses/51/modules"), requests)
        } finally { reader.close() }
    }

    @Test fun cachedLearningCredentialsAreBoundToTheStudentCourseAndCanvasToken() {
        TemporaryTokenFiles(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            val tokens = AndroidCanvasTokens(context)
            val canvas = CanvasAccessToken("canvas-token", 1)
            tokens.replace(student, null, canvas)
            val store = tokens.learningXStore(student, canvas)
            assertSame(store.launchLock(51), tokens.learningXStore(student, canvas).launchLock(51))
            val valid = LearningXCredential("header.eyJleHAiOjQxMDI0NDQ4MDB9.signature")
            val expiring = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"exp":${System.currentTimeMillis() / 1000 + 10}}""".toByteArray(),
            )
            store.save(51, valid)
            store.save(52, LearningXCredential("header.$expiring.signature"))
            assertEquals(valid.token, AndroidCanvasTokens(context).learningXStore(student, canvas).read(51)?.token)
            assertNull(store.read(52))
            assertNull(tokens.learningXStore("20990002", canvas).read(51))
            assertFalse(File(context.noBackupFilesDir, "learningx-tokens.enc").readBytes().decodeToString().contains(valid.token))
            val rotated = CanvasAccessToken("new-canvas-token", 2)
            tokens.replace(student, canvas, rotated)
            assertNull(store.read(51))
            assertFalse(File(context.noBackupFilesDir, "learningx-tokens.enc").exists())
            store.save(51, valid)
            assertNull(tokens.learningXStore(student, rotated).read(51))
            tokens.learningXStore(student, rotated).save(51, valid)
            tokens.clear()
            assertFalse(File(context.noBackupFilesDir, "learningx-tokens.enc").exists())
        }
    }

    @Test fun anOffSchoolFormCannotReceiveTheSignedLaunch() = runBlocking {
        val html = """<form action="https://example.com/learningx/lti" method="post">
            <input type="hidden" name="oauth_signature" value="fixture">
            </form>"""
        val client = HttpClient(MockEngine { request ->
            assertEquals(host, request.url.host)
            assertEquals(HttpMethod.Get, request.method)
            respond(html)
        }) { followRedirects = false }
        try {
            val failure = runCatching {
                launchLearningX(client, java.net.URI("https://$host/courses/51/external_tools/62"))
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        } finally { client.close() }
    }

    @Test fun newLearningAlertsSkipTheBaselineAndDeduplicateInboxItems() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "learning_alert_test_" + UUID.randomUUID()
        val settings = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        fun item(id: Int) = LmsAlert("learning:51:$id", "강의 $id", LmsAlertType.LearningItem)
        try {
            assertTrue(AndroidLmsBackground.recordLearningItemSnapshot(settings, "account", 51, listOf(item(101))).isEmpty())
            assertTrue(settings.edit().putStringSet("account.seen", setOf(item(101).key, item(102).key)).commit())
            val all = listOf(item(101), item(102), item(103))
            assertEquals(listOf(item(103)), AndroidLmsBackground.recordLearningItemSnapshot(settings, "account", 51, all))
            assertTrue(AndroidLmsBackground.recordLearningItemSnapshot(settings, "account", 51, all).isEmpty())
        } finally { context.deleteSharedPreferences(name) }
    }

    @Test fun liveSyncReusesTheEncryptedLearningCredentialAcrossReaders() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("check_live_learningx") == "true")
        val context = instrumentation.targetContext
        val snapshot = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val studentId = snapshot.student_id
        val canvas = checkNotNull(AndroidCanvasTokens(context).read(studentId))
        val courseId = checkNotNull(arguments.getString("learningx_course")?.toIntOrNull()
            ?: snapshot.lms?.courses?.firstOrNull { !it.term.isNullOrBlank() }?.course_id)
        TemporaryTokenFiles(context).use { isolated ->
            AndroidCanvasTokens(isolated).replace(studentId, null, canvas)
            val store = AndroidCanvasTokens(isolated).learningXStore(studentId, canvas)
            val requests = AtomicInteger()
            val launches = AtomicInteger()
            suspend fun read(): List<String> {
                val client = HttpClient(OkHttp) {
                    followRedirects = false
                    install(HttpTimeout) { requestTimeoutMillis = 25_000; connectTimeoutMillis = 10_000; socketTimeoutMillis = 25_000 }
                    engine {
                        config {
                            addNetworkInterceptor { chain ->
                                val request = chain.request()
                                assertNull(request.header("Cookie"))
                                requests.incrementAndGet()
                                val path = request.url.encodedPath
                                if (path.startsWith("/api/v1/") && path.endsWith("/external_tools/sessionless_launch")) {
                                    launches.incrementAndGet()
                                }
                                chain.proceed(request)
                            }
                        }
                    }
                }
                val reader = AndroidLmsReader(client = client, canvasToken = canvas.token,
                    learningXStore = store, weeklyTiming = WeeklyLmsTiming(),
                    sessionCookie = { error("WebView cookies are disabled") })
                try {
                    reader.verify(studentId)
                    return reader.courseContent(courseId, requireLearningDetails = true).modules.map { it.id }
                } finally { reader.close() }
            }
            val first = read()
            val firstRequests = requests.getAndSet(0)
            assertTrue(first.isNotEmpty())
            assertEquals(1, launches.get())
            val issued = checkNotNull(store.read(courseId))
            val remainingAtIssue = issued.remainingSeconds()
            val lifetime = issued.lifetimeSeconds()
            assertEquals(first, read())
            val warmRequests = requests.get()
            assertEquals(1, launches.get())
            assertEquals(4, firstRequests - warmRequests)
            assertTrue("The cached LearningX credential should survive a second reader", issued.token == store.read(courseId)?.token)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nLearningX HTTP requests: first sync=$firstRequests, reused credential=$warmRequests, " +
                    "launches across both=${launches.get()}, lifetime_s=$lifetime, remaining_at_issue_s=$remainingAtIssue\n")
            })
        }
    }

    @Test fun liveWeeklyScreenReceivesTheModuleList() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("check_live_learningx") == "true")
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val snapshot = checkNotNull(AndroidAcademicStore(context).read(server))
        val courseId = checkNotNull(arguments.getString("learningx_course")?.toIntOrNull()
            ?: snapshot.lms?.courses?.firstOrNull()?.course_id)
        val backgroundStarted = CompletableDeferred<Unit>()
        val releaseBackground = CompletableDeferred<Unit>()
        val background = if (arguments.getString("check_weekly_parallel") == "true") async {
            SchoolSyncCoordinator.withBackgroundLms(busy = false, deferred = false) {
                backgroundStarted.complete(Unit)
                releaseBackground.await()
                true
            }
        } else null
        if (background != null) withTimeout(5_000) { backgroundStarted.await() }
        val start = android.os.SystemClock.elapsedRealtime()
        val content = try {
            val loaded = withTimeout(45_000) { AndroidPortalClient(context).courseContent(snapshot.student_id, courseId) }
            if (background != null) {
                assertTrue("The background read should still be running", background.isActive)
                releaseBackground.complete(Unit)
                assertTrue(withTimeout(5_000) { background.await() })
            }
            loaded
        } finally { background?.cancel() }
        assertTrue(content.modules.any { module -> module.items.any { item -> item.url != null } })
        assertEquals(courseId, content.courseId)
        val items = content.modules.flatMap { it.items }
        val knownStatus = items.count { it.completed != null }
        val deadlines = items.count { !it.dueAt.isNullOrBlank() }
        if (arguments.getString("check_weekly_details") == "true") {
            assertFalse(content.fromCanvas)
            assertTrue(knownStatus > 0)
            assertTrue(deadlines > 0)
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\nWeekly lookup finished in ${android.os.SystemClock.elapsedRealtime() - start} ms, " +
                "completion states=$knownStatus, dates=$deadlines\n")
        })
    }

    @Test fun savedTokenCanReadLiveLearningXWithNoBrowser() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("check_live_learningx") == "true")
        val context = instrumentation.targetContext
        val snapshot = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val token = checkNotNull(AndroidCanvasTokens(context).read(snapshot.student_id)).token
        val lms = checkNotNull(snapshot.lms)
        val candidate = arguments.getString("learningx_course")?.toIntOrNull()
        val course = checkNotNull(lms.courses.firstOrNull {
            if (candidate != null) it.course_id == candidate else !it.term.isNullOrBlank()
        })
        val reader = AndroidLmsReader(canvasToken = token, sessionCookie = { error("WebView cookies are disabled") })
        try {
            reader.verify(snapshot.student_id)
            val content = reader.courseContent(course.course_id, requireLearningDetails = true, includeVideoProgress = true)
            val items = content.modules.flatMap { it.items }
            val attendance = items.count { it.attendance != null }
            val progress = items.count { it.progressPercent != null }
            val alerts = reader.learningItemAlerts(course, content)
            assertTrue(content.modules.isNotEmpty())
            assertTrue(attendance > 0)
            assertTrue(progress > 0)
            assertTrue(alerts.isNotEmpty())
            val appContent = AndroidPortalClient(context).courseContent(snapshot.student_id, course.course_id)
            assertEquals(content.modules.map { it.id }, appContent.modules.map { it.id })
            assertEquals(attendance, appContent.modules.sumOf { module -> module.items.count { it.attendance != null } })
            val prefsName = "learning_worker_test_" + UUID.randomUUID()
            val isolated = object : ContextWrapper(context) {
                override fun getSharedPreferences(name: String?, mode: Int) =
                    super.getSharedPreferences(if (name == "knu_lms_background") prefsName else name, mode)
            }
            try {
                val workerSnapshot = snapshot.copy(lms = lms.copy(courses = listOf(course)).withFavoriteIds(setOf(course.course_id)))
                val tasks = AndroidLmsBackground.syncLearningX(isolated, "", "fixture", workerSnapshot, reader) { true }
                assertTrue(tasks.containsKey(course.course_id))
                if (course.course_id == 50905) assertTrue(tasks.getValue(course.course_id).any { it.progress != null })
            } finally { context.deleteSharedPreferences(prefsName) }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nLearningX modules=${content.modules.size}, attendance=$attendance, " +
                    "video progress=$progress, alert candidates=${alerts.size}\n")
            })
        } finally { reader.close() }
    }
}
