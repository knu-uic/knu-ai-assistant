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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidLmsSyncDeviceTest {
    private val student = "20990001"
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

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
                "/api/v1/users/self/todo", "/api/v1/planner/items" -> "[]"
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

    @Test fun rosterAndTodoReadOnlyTheirOwnCanvasEndpoints() = runBlocking {
        val paths = mutableListOf<String>()
        val reader = AndroidLmsReader(HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            paths += path
            respond(when (path) {
                "/api/v1/users/self/profile" -> """{"id":41,"login_id":"20990001"}"""
                "/api/v1/courses" -> """[{"id":7,"name":"A","is_favorite":true}]"""
                "/api/v1/users/self/todo" -> """[{"assignment":{"id":3,"name":"A3","course_id":7}}]"""
                "/api/v1/planner/items" -> """[{"plannable_type":"discussion_topic","plannable_id":1,"course_id":7}]"""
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
            val todo = reader.readTodo(roster.courses)
            assertEquals(listOf("/api/v1/users/self/profile", "/api/v1/users/self/todo", "/api/v1/planner/items"), paths)
            assertEquals(listOf("assignment:3"), todo.map { it.external_id })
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
                "/api/v1/users/self/todo", "/api/v1/planner/items", "/api/v1/announcements" -> respond("[]")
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
