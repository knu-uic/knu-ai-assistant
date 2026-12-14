package kr.ac.kongju.knupick

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.*

internal class CanvasClassicQuiz(
    courseId: Int,
    private val quizId: Long,
    private val student: Long,
    private val get: suspend (String) -> JsonElement,
    private val post: suspend (String, String, JsonObject) -> JsonElement,
    private val tokenFor: (LmsQuizAttempt) -> String?,
    private val rememberAttempt: (LmsQuizAttempt, String?) -> Unit,
) {
    private val path = "/api/v1/courses/$courseId/quizzes/$quizId"

    suspend fun execute(request: LmsQuizRequest): LmsClassicQuiz {
        val quiz = get(path).jsonObject
        check(quiz.number("id") == quizId) { "학교에서 요청한 퀴즈를 확인하지 못했어요." }
        val previous = currentAttempt()
        val state = status(quiz, previous)
        return when (request) {
            LmsQuizRequest.Read -> loadQuestions(state, previous)
            is LmsQuizRequest.Start -> {
                if (previous?.active == true || previous?.ref != request.previous || !state.canStart) {
                    return loadQuestions(state, previous)
                }
                val started = writeOrCheck(
                    write = { responseAttempt(post("$path/submissions", "퀴즈 응시 시작", buildJsonObject {
                        request.accessCode?.let { put("access_code", it) }
                    })) },
                    check = { currentAttempt()?.takeIf { it.active && it.ref != previous?.ref } },
                )
                check(started.active && started.ref != previous?.ref) { "응시 시작을 확인하지 못했어요. 상태를 다시 확인해주세요." }
                loadQuestions(status(quiz, started), started)
            }
            is LmsQuizRequest.Save -> saveOrSubmit(quiz, state, previous, request.attempt, request.answers, request.accessCode, false)
            is LmsQuizRequest.Submit -> saveOrSubmit(quiz, state, previous, request.attempt, request.answers, request.accessCode, true)
        }
    }

    private suspend fun saveOrSubmit(
        quiz: JsonObject, state: LmsClassicQuiz, previous: Attempt?, expected: LmsQuizAttempt,
        answers: Map<Long, JsonElement>, accessCode: String?, submit: Boolean,
    ): LmsClassicQuiz {
        checkNotNull(previous) { "학교에 저장된 응시를 다시 확인해주세요." }
        check(previous.ref == expected) { "응시 회차가 바뀌었어요. 상태를 다시 확인해주세요." }
        if (previous.finished) return state
        check(previous.active && state.reason == null) { state.reason ?: "현재 답변을 저장할 수 없는 응시예요." }
        val token = previous.token ?: tokenFor(expected)
        check(!token.isNullOrBlank()) { "학교에서 응시 확인 정보를 받지 못했어요. 상태를 다시 확인해주세요." }
        val session = loadQuestions(state, previous)
        val questions = session.questions.associateBy { it.id }
        check(answers.keys.all { questions[it]?.type?.let { type -> type !in setOf(LmsQuizQuestionType.Unsupported, LmsQuizQuestionType.TextOnly) } == true }) {
            "학교에서 현재 응시의 문항을 확인하지 못했어요. 다시 불러온 뒤 저장해주세요."
        }
        val saved = if (answers.isEmpty()) emptyMap() else writeOrCheck(
            write = {
                val receipt = post(questionPath(expected), "퀴즈 답변 저장", payload(expected, token, accessCode) {
                    putJsonArray("quiz_questions") {
                        answers.forEach { (id, answer) -> addJsonObject { put("id", id); put("answer", answer) } }
                    }
                })
                answerRows(receipt).takeIf { it.keys.containsAll(answers.keys) }
                    ?: error("학교에서 일부 답변의 저장을 확인하지 못했어요.")
            },
            check = {
                val confirmed = answerRows(get(questionPath(expected)))
                confirmed.takeIf { rows -> answers.all { (id, answer) -> rows.containsKey(id) && sameAnswer(rows[id], answer) } }
            },
        )
        if (!submit) return session.copy(questions = session.questions.map { if (it.id in saved) it.copy(answer = saved[it.id]) else it })
        check(session.questions.none { it.type == LmsQuizQuestionType.Unsupported }) { "학교 퀴즈 화면에서 지원되지 않는 문항을 확인해주세요." }
        val complete = writeOrCheck(
            write = {
                responseAttempt(post("$path/submissions/${expected.id}/complete", "퀴즈 제출", payload(expected, token, accessCode)))
                    .also { check(it.ref == expected && it.finished) { "퀴즈의 제출 결과를 확인하지 못했어요." } }
            },
            check = { currentAttempt()?.takeIf { it.ref == expected && it.finished } },
        )
        return status(quiz, complete)
    }

    private fun payload(attempt: LmsQuizAttempt, token: String, code: String?, extra: JsonObjectBuilder.() -> Unit = {}) =
        buildJsonObject {
            put("attempt", attempt.number)
            put("validation_token", token)
            code?.let { put("access_code", it) }
            extra()
        }

    private suspend fun currentAttempt(): Attempt? = attempts(get("$path/submissions?per_page=100")).maxByOrNull { it.ref.number }

    private fun responseAttempt(value: JsonElement): Attempt = attempts(value).maxByOrNull { it.ref.number }
        ?: error("학교에서 응시 상태를 확인하지 못했어요.")

    private fun attempts(value: JsonElement): List<Attempt> = rows(value, "quiz_submissions").mapNotNull { row ->
        check(row.number("user_id") == student && row.number("quiz_id") == quizId) { "현재 계정의 퀴즈 응시를 확인하지 못했어요." }
        val number = row.field("attempt")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val id = requireNotNull(row.number("id")?.takeIf { it > 0 })
        val finished = row.field("finished_at") != null || row.field("workflow_state") in setOf("complete", "pending_review", "graded")
        Attempt(LmsQuizAttempt(id, number), !finished && row.field("started_at") != null, finished,
            row.field("validation_token"), row.field("attempts_left")?.toIntOrNull(),
            row.field("end_at")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() })
    }

    private fun status(quiz: JsonObject, attempt: Attempt?): LmsClassicQuiz {
        val allowed = quiz.field("allowed_attempts")?.toIntOrNull() ?: 1
        val canTakeAgain = attempt == null || (attempt.attemptsLeft?.let { it != 0 } ?: (allowed < 0 || attempt.ref.number < allowed))
        val reason = when {
            quiz.flag("require_lockdown_browser") || quiz.flag("require_lockdown_browser_monitor") -> "학교에서 지정한 시험 브라우저로 응시해야 해요."
            quiz.flag("one_question_at_a_time") -> "한 문항씩 표시하도록 설정된 퀴즈는 학교 퀴즈 화면에서 응시할 수 있어요."
            quiz.flag("locked_for_user") || quiz.field("published") == "false" -> "현재 응시할 수 없는 퀴즈예요."
            (quiz["permissions"] as? JsonObject)?.flag("submit") != true -> "학교에서 이 퀴즈의 응시를 허용하지 않아요."
            attempt?.active == true && attempt.endsAt?.let { it <= System.currentTimeMillis() } == true -> "응시 시간이 끝났어요. 제출 상태를 다시 확인해주세요."
            else -> null
        }
        return LmsClassicQuiz(
            quiz.field("title") ?: "퀴즈", quiz.field("question_count")?.toIntOrNull(), quiz.field("time_limit")?.toIntOrNull(),
            reason == null && attempt?.active != true && canTakeAgain, quiz.flag("has_access_code"),
            attempt?.ref, attempt?.finished == true, attempt?.endsAt, reason = reason,
        )
    }

    private suspend fun loadQuestions(state: LmsClassicQuiz, attempt: Attempt?): LmsClassicQuiz {
        if (attempt?.active != true || state.reason != null) return state
        rememberAttempt(attempt.ref, attempt.token)
        val result = get(questionPath(attempt.ref) + "?include[]=quiz_question")
        val definitions = (result.jsonObject["quiz_questions"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .associateBy { it.number("id") }
        val questions = rows(result, "quiz_submission_questions").map { row ->
            val id = requireNotNull(row.number("id"))
            val definition = definitions[id]?.let { JsonObject(it + row) } ?: row
            question(id, definition, row["answer"]?.takeUnless { it == JsonNull })
        }
        check(questions.isNotEmpty()) { "학교에서 이 응시의 문항을 받지 못했어요. 다시 불러와주세요." }
        return state.copy(questions = questions)
    }

    private fun question(id: Long, row: JsonObject, answer: JsonElement?): LmsQuizQuestion {
        val html = row.field("question_text").orEmpty()
        val field = Regex("\\[([^\\[\\]<>]+)]")
        val options = options(row["answers"])
        val matches = options(row["matches"])
        val blanks = field.findAll(html).map { it.groupValues[1] }.distinct().toList()
        val displayed = if (row.field("question_type") == "calculated_question") {
            val values = (row["answers"] as? JsonArray)?.singleOrNull()?.let { it as? JsonObject }?.get("variables") as? JsonObject
            field.replace(html) { entry ->
                values?.field(entry.groupValues[1])?.takeIf { it.toDoubleOrNull()?.isFinite() == true } ?: entry.value
            }
        } else html
        val type = when (row.field("question_type")) {
            "multiple_choice_question", "true_false_question" -> LmsQuizQuestionType.SingleChoice.takeIf { options.isNotEmpty() }
            "multiple_answers_question" -> LmsQuizQuestionType.MultipleChoice.takeIf { options.isNotEmpty() }
            "essay_question" -> LmsQuizQuestionType.Essay
            "short_answer_question" -> LmsQuizQuestionType.ShortAnswer
            "numerical_question" -> LmsQuizQuestionType.Number
            "calculated_question" -> LmsQuizQuestionType.Number.takeIf { !field.containsMatchIn(displayed) }
            "fill_in_multiple_blanks_question" -> LmsQuizQuestionType.Blanks.takeIf { blanks.isNotEmpty() }
            "multiple_dropdowns_question" -> LmsQuizQuestionType.Dropdowns.takeIf { options.any { it.blankId != null } }
            "matching_question" -> LmsQuizQuestionType.Matching.takeIf { options.isNotEmpty() && matches.isNotEmpty() }
            "text_only_question" -> LmsQuizQuestionType.TextOnly
            else -> null
        }
        return LmsQuizQuestion(id, type ?: LmsQuizQuestionType.Unsupported, displayed, options, matches, blanks, answer)
    }

    private fun options(value: JsonElement?): List<LmsQuizOption> = (value as? JsonArray).orEmpty().mapNotNull {
        val row = it as? JsonObject ?: return@mapNotNull null
        val id = row.number("id") ?: row.number("match_id") ?: return@mapNotNull null
        LmsQuizOption(id, row.field("text").orEmpty(), row.field("html"), row.field("blank_id"))
    }

    private fun answerRows(result: JsonElement) = rows(result, "quiz_submission_questions").associate {
        requireNotNull(it.number("id")) to it["answer"]?.takeUnless { value -> value == JsonNull }
    }

    private fun rows(value: JsonElement, key: String): List<JsonObject> =
        requireNotNull((value as? JsonObject)?.get(key) as? JsonArray) { "학교 퀴즈 응답을 확인하지 못했어요." }.map { it.jsonObject }

    private fun questionPath(attempt: LmsQuizAttempt) = "/api/v1/quiz_submissions/${attempt.id}/questions"

    private fun JsonObject.field(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeUnless(String::isBlank)
    private fun JsonObject.number(key: String) = field(key)?.toLongOrNull()
    private fun JsonObject.flag(key: String) = field(key) == "true"

    private fun sameAnswer(remote: JsonElement?, requested: JsonElement): Boolean = when {
        remote == null -> requested == JsonNull || requested == JsonArray(emptyList()) || requested == JsonPrimitive("")
        remote is JsonPrimitive && requested is JsonPrimitive -> remote.content == requested.content
        remote is JsonArray && requested is JsonArray -> remote.map { (it as? JsonPrimitive)?.content ?: it.toString() }.toSet() ==
            requested.map { (it as? JsonPrimitive)?.content ?: it.toString() }.toSet()
        remote is JsonObject && requested is JsonObject -> requested.all { (key, value) -> sameAnswer(remote[key], value) }
        else -> remote == requested
    }

    private suspend fun <T : Any> writeOrCheck(write: suspend () -> T, check: suspend () -> T?): T =
        try { write() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            val recovered = try { check() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            recovered ?: throw error
        }

    private class Attempt(
        val ref: LmsQuizAttempt, val active: Boolean, val finished: Boolean, val token: String?,
        val attemptsLeft: Int?, val endsAt: Long?,
    )
}
