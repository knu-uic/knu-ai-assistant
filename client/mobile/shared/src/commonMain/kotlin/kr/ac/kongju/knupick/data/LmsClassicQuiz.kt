package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class LmsQuizAttempt(val id: Long, val number: Int)

data class LmsQuizOption(val id: Long, val text: String, val html: String?, val blankId: String? = null)

enum class LmsQuizQuestionType { SingleChoice, MultipleChoice, Essay, ShortAnswer, Number, Blanks, Dropdowns, Matching, TextOnly, Unsupported }

data class LmsQuizQuestion(
    val id: Long,
    val type: LmsQuizQuestionType,
    val html: String,
    val options: List<LmsQuizOption>,
    val matches: List<LmsQuizOption>,
    val blanks: List<String>,
    val answer: JsonElement?,
)

data class LmsClassicQuiz(
    val title: String,
    val questionCount: Int?,
    val timeLimitMinutes: Int?,
    val canStart: Boolean,
    val requiresAccessCode: Boolean,
    val attempt: LmsQuizAttempt?,
    val submitted: Boolean,
    val endsAtMillis: Long?,
    val questions: List<LmsQuizQuestion> = emptyList(),
    val reason: String? = null,
    val pendingAnswers: Map<Long, JsonElement> = emptyMap(),
)

sealed interface LmsQuizRequest {
    data object Read : LmsQuizRequest
    data class Start(val previous: LmsQuizAttempt?, val accessCode: String?) : LmsQuizRequest
    data class Save(val attempt: LmsQuizAttempt, val answers: Map<Long, JsonElement>, val accessCode: String?) : LmsQuizRequest
    data class Submit(val attempt: LmsQuizAttempt, val answers: Map<Long, JsonElement>, val accessCode: String?) : LmsQuizRequest
}
