package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LmsFavoritesDeviceTest {
    @Test fun updateTheRequestedSchoolCourseAndReadBackTheFlags() = runBlocking {
        var selected = false
        val writes = mutableListOf<HttpMethod>()
        val engine = MockEngine { request ->
            assertEquals("knulms.kongju.ac.kr", request.url.host)
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":7,"login_id":"test-student"}""")
                "/api/v1/courses" -> {
                    assertTrue(request.url.parameters.getAll("include[]").orEmpty().contains("favorites"))
                    respond("""[{"id":5,"name":"동일 강의명","is_favorite":$selected},{"id":6,"name":"동일 강의명","is_favorite":true}]""")
                }
                "/api/v1/users/self/favorites/courses/5" -> {
                    assertEquals("fixture+csrf", request.headers["X-CSRF-Token"])
                    writes += request.method
                    selected = request.method == HttpMethod.Post
                    if (selected) respond("""{"context_id":5,"context_type":"Course"}""") else respond("{}")
                }
                else -> error("Unexpected favorite request")
            }
        }
        val reader = AndroidLmsReader(HttpClient(engine)) { "_csrf_token=fixture%2Bcsrf" }
        try {
            reader.verify("test-student")
            assertEquals(setOf(5, 6), reader.setCourseFavorite(5, true))
            assertEquals(setOf(6), reader.setCourseFavorite(5, false))
            assertEquals(listOf(HttpMethod.Post, HttpMethod.Delete), writes)
        } finally { reader.close() }
    }

    @Test fun loadFavoriteCourseIdsFromTheSchool() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_live_course_favorites") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val student = requireNotNull(AndroidAcademicStore(context).read(server)).student_id
        val favorites = AndroidPortalClient(context).courseFavoriteIds(student)
        assertTrue(favorites.all { it > 0 })
        println("LMS favorite courses read: count=${favorites.size}")
    }
}
