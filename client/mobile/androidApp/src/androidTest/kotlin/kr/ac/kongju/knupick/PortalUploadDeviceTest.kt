package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kr.ac.kongju.knupick.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PortalUploadDeviceTest {
    @Test fun backgroundUsesTheSameSavedReceiptAsTheForegroundApp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://upload-${UUID.randomUUID()}.invalid"
        val student = "20990001"
        val token = "upload-test-token"
        val requests = mutableListOf<Boolean>()
        fun client() = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals("/api/me/portal/device-data", request.url.encodedPath)
            assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            requests += body.getValue("todo_items").jsonArray.single().jsonObject.getValue("is_submitted").jsonPrimitive.boolean
            respond("""{"student_id":"$student"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val session = MemorySessionStore(server).apply { this.token = token }
        val receipts = AndroidSessionStore(context)
        val first = DevicePortalData(student, "시험 학생", "컴퓨터공학과", 1,
            synced_at = 1, lms = DeviceLmsData(listOf(LmsCourse(7, "수업")), emptyList(), favorite_course_ids = listOf(7)),
            portal_boards = PortalBoardsSnapshot(2099, 2, mapOf(7 to mapOf(
                PortalBoardCategory.Reports to listOf(PortalBoardPost("4", "리포트", date = "2099-12-31")),
            ))),
        )
        try {
            client().use { KnuApi(it, session, receipts).saveDevicePortal(first) }
            assertEquals(listOf(false), requests)
            AndroidLmsBackground.upload(context, server, token, first.copy(synced_at = 2), client())
            assertEquals(listOf(false), requests)
            assertEquals(2L, AndroidSessionStore(context).read(server, student)?.syncedAt)
            assertNull(receipts.read(server, "20990002"))

            val boards = requireNotNull(first.portal_boards?.withReportSubmission(7, "4", "제출", "2026-11-25"))
            val submitted = first.copy(portal_boards = boards, synced_at = 3)
            AndroidLmsBackground.upload(context, server, token, submitted, client())
            assertEquals(listOf(false, true), requests)
            client().use { KnuApi(it, session, AndroidSessionStore(context)).saveDevicePortal(submitted.copy(synced_at = 4)) }
            assertEquals(listOf(false, true), requests)
        } finally {
            receipts.clear(server, student)
        }
    }
}
