package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kr.ac.kongju.knupick.data.LmsAssignmentAction
import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsAssignmentDetail
import kr.ac.kongju.knupick.data.LmsInboxAttachment
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CanvasAssignmentSubmissionDeviceTest {
    @Test fun submissionCommentsUseCanvasIdentityAndSortBySeoulTime() = runBlocking<Unit> {
        val http = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("Bearer sample-token", request.headers[HttpHeaders.Authorization])
            if (request.url.encodedPath == "/api/v1/users/self/profile") {
                respond("""{"id":21,"login_id":"student"}""")
            } else {
                assertEquals("/api/v1/courses/17/assignments/8/submissions/21", request.url.encodedPath)
                assertEquals(listOf("submission_comments"), request.url.parameters.getAll("include[]"))
                respond("""{"assignment_id":8,"user_id":21,"submission_comments":[
                    {"id":2,"author_id":33,"author_name":"담당 교수","created_at":"2026-12-12T15:10:00Z","comment":"검토했습니다."},
                    {"id":1,"author":{"id":21,"display_name":"학생"},"created_at":"2026-12-12T14:50:00Z","comment":"제출합니다."},
                    {"id":3,"author_id":33,"draft":true,"created_at":"2026-12-12T15:15:00Z","comment":"아직 공개 전"},
                    {"id":4,"comment":"작성자와 시각 미제공"}
                ]}""".trimIndent())
            }
        })
        val reader = AndroidLmsReader(http, canvasToken = "sample-token", allowWebViewSession = false)
        try {
            reader.verify("student")
            val comments = reader.courseAssignmentComments(17, 8)
            assertEquals(listOf("제출합니다.", "검토했습니다.", "작성자와 시각 미제공"), comments.map { it.text })
            assertTrue(comments[0].isMine)
            assertEquals("2026.12.12 23:50", comments[0].postedAt)
            assertFalse(comments[1].isMine)
            assertEquals("담당 교수", comments[1].authorName)
            assertEquals("2026.12.13 00:10", comments[1].postedAt)
            assertNull(comments[2].authorName)
            assertNull(comments[2].postedAt)
        } finally { reader.close() }
    }

    @Test fun aFollowUpCommentUsesTheOwnSubmissionAndRequiresANewCommentId() = runBlocking<Unit> {
        for (lostResponse in listOf(false, true)) {
            var writes = 0
            var reads = 0
            val older = """{"id":1,"author_id":21,"comment":"확인 부탁드립니다.","created_at":"2026-12-12T14:50:00Z"}"""
            val newest = """{"id":2,"author_id":21,"comment":"확인 부탁드립니다.","created_at":"2026-12-12T15:10:00Z"}"""
            fun receipt(comments: String) =
                """{"assignment_id":8,"user_id":21,"submitted_at":"2026-12-12T14:00:00Z","submission_comments":[$comments]}"""
            val http = HttpClient(MockEngine { request ->
                assertEquals("Bearer sample-token", request.headers[HttpHeaders.Authorization])
                when {
                    request.url.encodedPath == "/api/v1/users/self/profile" ->
                        respond("""{"id":21,"login_id":"student"}""")
                    request.method == HttpMethod.Get -> {
                        reads++
                        assertEquals("/api/v1/courses/17/assignments/8/submissions/21", request.url.encodedPath)
                        respond(receipt(older))
                    }
                    else -> {
                        writes++
                        assertEquals(HttpMethod.Put, request.method)
                        assertEquals("/api/v1/courses/17/assignments/8/submissions/21", request.url.encodedPath)
                        val comment = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                            .getValue("comment").jsonObject
                        assertEquals("확인 부탁드립니다.", comment.getValue("text_comment").jsonPrimitive.content)
                        assertEquals("false", comment.getValue("group_comment").jsonPrimitive.content)
                        if (lostResponse) respond("", status = HttpStatusCode.ServiceUnavailable)
                        else respond(receipt("$older,$newest"))
                    }
                }
            })
            val reader = AndroidLmsReader(http, canvasToken = "sample-token", allowWebViewSession = false)
            try {
                reader.verify("student")
                val result = reader.sendCourseAssignmentComment(17, 8, "확인 부탁드립니다.")
                assertEquals(1, writes)
                if (lostResponse) {
                    assertEquals(2, reads)
                    assertFalse(result.confirmed)
                    assertEquals(listOf(1L), result.comments.map { it.id })
                } else {
                    assertEquals(1, reads)
                    assertTrue(result.confirmed)
                    assertEquals(listOf(1L, 2L), result.comments.map { it.id })
                }
            } finally {
                reader.close()
            }
        }
    }

    @Test fun uploadsFilesAndSendsTheOptionalCommentInOneSubmission() = runBlocking<Unit> {
        val assignmentPath = "/api/v1/courses/17/assignments/8"
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            requests += "${request.method.value} $path"
            if (path == "/test-upload") assertNull(request.headers[HttpHeaders.Authorization])
            else assertEquals("Bearer sample-token", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers[HttpHeaders.Cookie])
            when (path) {
                "/api/v1/users/self/profile" -> respond("""{"id":21,"login_id":"student"}""")
                assignmentPath -> respond("""{
                    "id":8,"name":"과제","published":true,"can_submit":true,"submission_types":["online_upload"],
                    "allowed_extensions":[".pdf","ZIP"],"submission":{"workflow_state":"unsubmitted"}
                }""")
                "$assignmentPath/submissions/21/files" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val data = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals("false", data.getValue("submit_assignment").jsonPrimitive.content)
                    assertEquals("4", data.getValue("size").jsonPrimitive.content)
                    respond("""{"upload_url":"https://kr.object.gov-ncloudstorage.com/test-upload","upload_params":{"policy":"signed"}}""")
                }
                "/test-upload" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val data = request.body.toByteArray().decodeToString()
                    assertTrue(data.contains("name=policy") && data.contains("signed") && data.contains("name=file"))
                    assertTrue(data.contains("data"))
                    respond("", status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "https://knulms.kongju.ac.kr/api/v1/files/57/create_success?uuid=test"))
                }
                "/api/v1/files/57/create_success" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    respond("""{"id":57,"display_name":"답안.pdf","url":"https://knulms.kongju.ac.kr/files/57/download"}""")
                }
                "$assignmentPath/submissions" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val submission = payload.getValue("submission").jsonObject
                    assertEquals("online_upload", submission.getValue("submission_type").jsonPrimitive.content)
                    assertEquals(listOf("57"), submission.getValue("file_ids").jsonArray.map { it.jsonPrimitive.content })
                    assertEquals("검토 부탁드립니다.", payload.getValue("comment").jsonObject.getValue("text_comment").jsonPrimitive.content)
                    respond("""{
                        "assignment_id":8,"user_id":21,"submitted_at":"2026-12-13T09:00:00Z","workflow_state":"submitted",
                        "attachments":[{"id":57,"display_name":"답안.pdf","url":"/files/57/download"}]
                    }""", status = HttpStatusCode.Created)
                }
                else -> error("Unexpected Canvas request")
            }
        }) { install(HttpTimeout) }
        val reader = AndroidLmsReader(http, canvasToken = "sample-token", allowWebViewSession = false)
        try {
            reader.verify("student")
            val before = reader.courseAssignmentDetail(17, 8)
            assertEquals(LmsAssignmentAction.Upload, before.action)
            assertEquals(listOf("pdf", "zip"), before.allowedExtensions)
            val file = reader.uploadCourseAssignmentFile(17, 8, "답안.pdf", "application/pdf", 4L) {
                append("file", "data".encodeToByteArray())
            }
            val result = reader.submitCourseAssignmentFiles(17, before, listOf(file), "검토 부탁드립니다.")
            assertEquals(LmsSubmissionStatus.Submitted, result.assignment.submissionStatus)
            assertEquals("답안.pdf", result.submittedFiles.single().name)
            assertFalse(result.submissionUnconfirmed)
            assertEquals(1, requests.count { it == "POST $assignmentPath/submissions" })
        } finally {
            reader.close()
        }
    }

    @Test fun aLostSubmissionResponseIsReportedAsUnconfirmedWithoutAnotherPost() = runBlocking<Unit> {
        var submissions = 0
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/api/v1/users/self/profile") respond("""{"id":21,"login_id":"student"}""")
            else {
                submissions++
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/api/v1/courses/17/assignments/8/submissions", request.url.encodedPath)
                val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertFalse("comment" in payload)
                respond("", status = HttpStatusCode.ServiceUnavailable)
            }
        })
        val reader = AndroidLmsReader(http, canvasToken = "sample-token", allowWebViewSession = false)
        try {
            reader.verify("student")
            val assignment = LmsAssignment(8, "과제", "https://knulms.kongju.ac.kr/courses/17/assignments/8",
                null, null, LmsSubmissionStatus.Unsubmitted)
            val detail = LmsAssignmentDetail(assignment, "", false, LmsAssignmentAction.Upload)
            val file = LmsInboxAttachment("답안.pdf", "https://knulms.kongju.ac.kr/files/57/download", canvasId = 57)
            try {
                reader.submitCourseAssignmentFiles(17, detail, listOf(file), "")
                fail("A missing receipt must not be reported as a completed submission")
            } catch (_: CanvasSubmissionUnconfirmed) {
                assertEquals(1, submissions)
            }
        } finally {
            reader.close()
        }
    }
}
