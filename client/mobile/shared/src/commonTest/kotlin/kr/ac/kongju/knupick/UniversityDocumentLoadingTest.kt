package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.first
import kr.ac.kongju.knupick.data.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class UniversityDocumentLoadingTest {
    private fun document(id: Int) = """{"content_id":$id,"title":"year $id","url":"https://school","original_url":"https://school/pdf","html":"","text":"","document_type":"curriculum","page_image_url":"/api/notice-attachments/435/pages/$id/image"}"""

    @Test fun switchingYearUsesDocumentSpecificLoadingAndErrors() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val second = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/university-life/2" -> { second.await(); respond(document(2), headers = headersOf(HttpHeaders.ContentType, "application/json")) }
                "/api/university-life/3" -> respond("""{"detail":"offline"}""", HttpStatusCode.ServiceUnavailable)
                else -> respond(document(1), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })
        val controller = AppController(KnuApi(client, MemorySessionStore()), true)
        try {
            controller.universityDocument(1); controller.state.first { it.universityDocumentLoadingId == null }
            assertEquals(1, controller.state.value.universityDocument?.content_id)
            controller.universityDocument(2); runCurrent()
            assertFalse(controller.state.value.busy)
            // The curriculum screen retains its own previous image while the new document loads.
            assertNull(controller.state.value.universityDocument)
            assertEquals(2, controller.state.value.universityDocumentLoadingId)
            second.complete(Unit); controller.state.first { it.universityDocumentLoadingId == null }
            assertEquals(2, controller.state.value.universityDocument?.content_id)
            assertNull(controller.state.value.universityDocumentLoadingId)
            controller.universityDocument(3); controller.state.first { it.universityDocumentLoadingId == null }
            assertNull(controller.state.value.universityDocument)
            assertNull(controller.state.value.universityDocumentLoadingId)
            assertFalse(controller.state.value.busy)
            assertNotNull(controller.state.value.universityDocumentError)
            assertNull(controller.state.value.error)
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun rapidlySelectingAnotherYearCannotBeOverwrittenByAnOlderResponse() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val oldResponse = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine { request ->
            val id = request.url.encodedPath.substringAfterLast('/').toInt()
            if (id == 1) oldResponse.await()
            respond(document(id), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val controller = AppController(KnuApi(client, MemorySessionStore()), true)
        try {
            controller.universityDocument(1); runCurrent()
            controller.universityDocument(2); controller.state.first { it.universityDocumentLoadingId == null }
            oldResponse.complete(Unit); runCurrent()
            assertEquals(2, controller.state.value.universityDocument?.content_id)
            assertNull(controller.state.value.universityDocumentLoadingId)
            assertNull(controller.state.value.universityDocumentError)
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun pageImageUsesOnlyCanonicalServerPathAndDoesNotSendStudentCredentials() = runTest {
        val client = HttpClient(MockEngine { request ->
            assertEquals("/api/notice-attachments/435/pages/5/image", request.url.encodedPath)
            assertNull(request.headers[HttpHeaders.Authorization])
            respond(byteArrayOf(1,2,3), headers = headersOf(HttpHeaders.ContentType, "image/png"))
        })
        try {
            val api = KnuApi(client, MemorySessionStore().apply { token = "student-token" })
            assertContentEquals(byteArrayOf(1,2,3), api.universityPageImage("/api/notice-attachments/435/pages/5/image"))
            assertFailsWith<IllegalArgumentException> { api.universityPageImage("https://other.example/pixel") }
            assertFailsWith<IllegalArgumentException> { api.universityPageImage("/api/notice-attachments/435/pages/5/image\" onerror=\"x") }
        } finally { client.close() }
    }
}
