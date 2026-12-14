package kr.ac.kongju.knupick

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.LmsQuizAttempt
import kr.ac.kongju.knupick.data.LmsQuizQuestionType
import kr.ac.kongju.knupick.data.LmsQuizRequest
import org.junit.Assert.*
import org.junit.Test

class CanvasClassicQuizDeviceTest {
    @Test fun openingOnlyReadsAndLostStartResponseResumesTheSameAttempt() = runBlocking<Unit> {
        val school = Fixture()
        val quiz = school.reader()
        val ready = quiz.execute(LmsQuizRequest.Read)
        assertTrue(ready.canStart)
        assertTrue(school.writes.isEmpty())
        school.loseStartResponse = true
        val active = quiz.execute(LmsQuizRequest.Start(null, null))
        assertEquals(LmsQuizAttempt(86, 1), active.attempt)
        assertEquals(listOf(LmsQuizQuestionType.SingleChoice, LmsQuizQuestionType.Essay), active.questions.map { it.type })
        assertEquals(listOf("/submissions"), school.writes)
        val reopened = school.reader().execute(LmsQuizRequest.Read)
        assertEquals(active.attempt, reopened.attempt)
        assertFalse(reopened.canStart)
        school.reader().execute(LmsQuizRequest.Start(null, null))
        assertEquals(listOf("/submissions"), school.writes)
    }

    @Test fun answersAndFinalSubmissionCanBeConfirmedAfterTheirResponsesAreLost() = runBlocking<Unit> {
        val school = Fixture()
        val quiz = school.reader()
        val attempt = requireNotNull(quiz.execute(LmsQuizRequest.Start(null, null)).attempt)
        school.omitTokenFromReads = true
        school.loseSaveResponse = true
        val saved = school.reader().execute(LmsQuizRequest.Save(attempt, mapOf(1L to JsonPrimitive(3)), null))
        assertEquals(JsonPrimitive("3"), saved.questions.first().answer)
        assertEquals(JsonPrimitive("3"), school.reader().execute(LmsQuizRequest.Read).questions.first().answer)
        assertFalse(saved.submitted)
        school.loseCompleteResponse = true
        val complete = school.reader().execute(LmsQuizRequest.Submit(attempt, mapOf(2L to JsonPrimitive("응답")), null))
        assertTrue(complete.submitted)
        assertEquals(JsonPrimitive("응답"), school.answers[2L])
        assertTrue(school.reader().execute(LmsQuizRequest.Submit(attempt, emptyMap(), null)).submitted)
        assertEquals(1, school.writes.count { it == "/submissions/86/complete" })
    }

    @Test fun schoolExamRestrictionsDoNotCreateAnAttempt() = runBlocking<Unit> {
        val school = Fixture()
        school.singleQuestionMode = true
        val quiz = school.reader().execute(LmsQuizRequest.Start(null, null))
        assertFalse(quiz.canStart)
        assertNotNull(quiz.reason)
        assertTrue(school.writes.isEmpty())
    }

    private class Fixture {
        val writes = mutableListOf<String>()
        val answers = mutableMapOf<Long, JsonElement>()
        var loseStartResponse = false
        var loseSaveResponse = false
        var loseCompleteResponse = false
        var singleQuestionMode = false
        var omitTokenFromReads = false
        private var started = false
        private var finished = false
        private var localToken: String? = null
        private val root = "/api/v1/courses/8/quizzes/13"
        private val questionPath = "/api/v1/quiz_submissions/86/questions"

        fun reader() = CanvasClassicQuiz(8, 13, 55, get = ::read, post = { path, _, data -> write(path, data) },
            tokenFor = { localToken }, rememberAttempt = { _, token -> if (token != null) localToken = token })

        private fun read(path: String): JsonElement = when (path.substringBefore('?')) {
            root -> buildJsonObject {
                put("id", 13); put("title", "설문"); put("allowed_attempts", 1); put("one_question_at_a_time", singleQuestionMode)
                putJsonObject("permissions") { put("submit", true) }
            }
            "$root/submissions" -> submissions(useToken = !omitTokenFromReads)
            questionPath -> questions(setOf(1, 2))
            else -> error("Unexpected read: $path")
        }

        private fun write(path: String, data: JsonObject): JsonElement {
            writes += path.removePrefix(root)
            if (path.startsWith(questionPath) || path.endsWith("/complete")) {
                assertEquals(1, data.getValue("attempt").jsonPrimitive.int)
                assertEquals("fixture-token", data.getValue("validation_token").jsonPrimitive.content)
            }
            return when (path) {
                "$root/submissions" -> {
                    assertFalse(started)
                    started = true
                    if (loseStartResponse) error("Lost start response")
                    submissions(useToken = true)
                }
                questionPath -> {
                    val changes = data.getValue("quiz_questions").jsonArray.associate { value ->
                        val item = value.jsonObject
                        item.getValue("id").jsonPrimitive.long to item.getValue("answer")
                    }
                    answers.putAll(changes)
                    if (loseSaveResponse) { loseSaveResponse = false; error("Lost save response") }
                    questions(changes.keys)
                }
                "$root/submissions/86/complete" -> {
                    assertFalse(finished)
                    finished = true
                    if (loseCompleteResponse) error("Lost completion response")
                    submissions(useToken = false)
                }
                else -> error("Unexpected write: $path")
            }
        }

        private fun submissions(useToken: Boolean) = buildJsonObject {
            putJsonArray("quiz_submissions") {
                if (started) addJsonObject {
                    put("id", 86); put("quiz_id", 13); put("user_id", 55); put("attempt", 1)
                    put("started_at", "2026-12-13T01:00:00Z")
                    put("workflow_state", if (finished) "pending_review" else "untaken")
                    if (useToken) put("validation_token", "fixture-token")
                }
            }
        }

        private fun questions(ids: Set<Long>) = buildJsonObject {
            putJsonArray("quiz_submission_questions") {
                for (id in ids) addJsonObject {
                    put("id", id); put("question_text", "<p>문항 $id</p>")
                    put("question_type", if (id == 1L) "multiple_choice_question" else "essay_question")
                    if (id == 1L) putJsonArray("answers") { addJsonObject { put("id", 3); put("text", "선택지") } }
                    val answer = answers[id]
                    put("answer", if (id == 1L && answer is JsonPrimitive) JsonPrimitive(answer.content) else answer ?: JsonNull)
                }
            }
        }
    }
}
