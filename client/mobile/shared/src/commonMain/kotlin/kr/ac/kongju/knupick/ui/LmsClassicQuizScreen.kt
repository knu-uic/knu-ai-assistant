package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.data.*
import kotlin.time.Clock

@Composable
internal fun LmsClassicQuizScreen(
    courseId: Int, assignmentId: Long, quizId: Long, title: String, controller: AppController,
    openLink: (String) -> Unit, openSchoolQuiz: () -> Unit, modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var quiz by remember(quizId) { mutableStateOf<LmsClassicQuiz?>(null) }
    var changes by remember(quizId) { mutableStateOf(emptyMap<Long, JsonElement>()) }
    var accessCode by remember(quizId) { mutableStateOf("") }
    var busy by remember(quizId) { mutableStateOf(false) }
    var error by remember(quizId) { mutableStateOf<String?>(null) }
    var saved by remember(quizId) { mutableStateOf(false) }
    var confirmSubmit by remember(quizId) { mutableStateOf(false) }
    var draftWrite by remember(quizId) { mutableStateOf<Job?>(null) }
    val baseUrl = "https://knulms.kongju.ac.kr/courses/$courseId/quizzes/$quizId"

    fun run(request: LmsQuizRequest) {
        if (busy) return
        busy = true
        error = null
        saved = false
        scope.launch {
            try {
                draftWrite?.join()
                val previous = quiz?.attempt
                val result = controller.classicQuiz(courseId, assignmentId, quizId, request)
                quiz = result
                changes = if (request == LmsQuizRequest.Read && result.attempt == previous && !result.submitted) {
                    result.pendingAnswers + changes
                } else result.pendingAnswers
                saved = request is LmsQuizRequest.Save && !result.submitted && changes.isEmpty()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = failure.message?.takeIf { it.length < 180 && it.any { c -> c in '가'..'힣' } }
                    ?: "학교 퀴즈에 연결하지 못했어요. 다시 시도해주세요."
            } finally { busy = false }
        }
    }

    LaunchedEffect(quizId) { run(LmsQuizRequest.Read) }
    val current = quiz
    val attempt = current?.attempt
    val questions = current?.questions.orEmpty()
    val end = current?.endsAtMillis.takeIf { questions.isNotEmpty() }
    var now by remember(end) { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(end) {
        while (end != null && now < end) {
            delay(1_000)
            now = Clock.System.now().toEpochMilliseconds()
        }
    }
    val expired = end != null && now >= end
    val code = accessCode.takeIf { it.isNotBlank() }
    val hasCode = current?.requiresAccessCode != true || code != null
    val answerable = questions.filter { it.type != LmsQuizQuestionType.TextOnly }
    val answered = answerable.count { question -> (changes[question.id] ?: question.answer).hasQuizAnswer() }
    val hasUnsupported = questions.any { it.type == LmsQuizQuestionType.Unsupported }

    if (confirmSubmit && attempt != null) {
        AlertDialog(
            onDismissRequest = { confirmSubmit = false },
            title = { Text("퀴즈를 제출할까요?") },
            text = { Text(if (answered < answerable.size) "답변하지 않은 문항이 ${answerable.size - answered}개 있어요. 제출하면 이 응시의 답변을 수정할 수 없어요."
                else "제출하면 이 응시의 답변을 수정할 수 없어요.") },
            confirmButton = { TextButton(onClick = {
                confirmSubmit = false
                run(LmsQuizRequest.Submit(attempt, changes, code))
            }, enabled = !busy && !expired) { Text("제출") } },
            dismissButton = { TextButton(onClick = { confirmSubmit = false }) { Text("계속 풀기") } },
        )
    }

    Column(modifier.imePadding()) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "summary") {
                PickCard {
                    Text(current?.title ?: title, color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    val details = listOfNotNull(
                        current?.questionCount?.let { "${it}문항" }, current?.timeLimitMinutes?.let { "제한 시간 ${it}분" },
                        attempt?.let { "${it.number}회차" },
                    )
                    if (details.isNotEmpty()) Caption(details.joinToString(" · "))
                    if (current?.submitted == true) Text("퀴즈 제출 완료", color = Blue, fontWeight = FontWeight.SemiBold)
                    if (questions.isNotEmpty()) {
                        Caption("답변 $answered / ${answerable.size}")
                        if (end != null) {
                            val seconds = ((end - now + 999) / 1_000).coerceAtLeast(0)
                            Caption("남은 시간 ${seconds / 60}분 ${seconds % 60}초")
                        }
                    }
                    current?.reason?.takeIf { current.submitted != true }?.let { Caption(it) }
                    if (current?.requiresAccessCode == true && (current.canStart || questions.isNotEmpty())) {
                        OutlinedTextField(accessCode, { accessCode = it }, Modifier.fillMaxWidth(), label = { Text("응시 코드") },
                            enabled = !busy, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    }
                }
            }
            itemsIndexed(questions, key = { _, question -> question.id }) { index, question ->
                val value = changes[question.id] ?: question.answer
                QuizQuestionCard(question, index + 1, value, !busy && !expired,
                    renderHtml = { html -> AssignmentBody(html, baseUrl, { url -> controller.lmsAssignmentImage(courseId, url) }, openLink) {} },
                    change = { answer ->
                        changes = changes + (question.id to answer)
                        saved = false
                        if (attempt != null) {
                            val previousWrite = draftWrite
                            draftWrite = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                previousWrite?.join()
                                try { controller.saveQuizDraft(courseId, quizId, attempt, question.id, answer) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { error = "답변을 기기에 저장하지 못했어요. 연결을 확인한 뒤 답변 저장을 눌러주세요." }
                            }
                        }
                    })
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            if (busy) Caption("학교 퀴즈 상태 확인 중…")
            if (saved) Caption("학교에 답변을 저장했어요.")
            if (changes.isNotEmpty() && !busy) Caption("학교에 저장할 답변이 있어요.")
            if (expired) Caption("응시 시간이 끝났어요. 제출 상태를 다시 확인해주세요.")
            if (hasUnsupported || (current?.reason != null && current.submitted != true && !expired)) {
                TextButton(onClick = openSchoolQuiz, enabled = !busy) { Text("학교 퀴즈 열기") }
            }
            when {
                current?.canStart == true -> Button(
                    onClick = { run(LmsQuizRequest.Start(attempt, code)) }, enabled = !busy && hasCode,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (current.submitted) "다시 응시" else "응시 시작") }
                attempt != null && questions.isNotEmpty() && !expired -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ run(LmsQuizRequest.Save(attempt, changes, code)) }, Modifier.weight(1f),
                        enabled = !busy && hasCode && changes.isNotEmpty()) { Text("답변 저장") }
                    Button({ confirmSubmit = true }, Modifier.weight(1f), enabled = !busy && hasCode && !hasUnsupported) { Text("제출하기") }
                }
            }
            if (error != null || expired || (current != null && attempt != null && !current.submitted && questions.isEmpty())) {
                TextButton({ run(LmsQuizRequest.Read) }, enabled = !busy) { Text("응시 상태 다시 확인") }
            }
        }
    }
}

@Composable
private fun QuizQuestionCard(
    question: LmsQuizQuestion, number: Int, value: JsonElement?, enabled: Boolean,
    renderHtml: @Composable (String) -> Unit, change: (JsonElement) -> Unit,
) = PickCard {
    if (question.type != LmsQuizQuestionType.TextOnly) Text("문항 $number", color = Blue, fontWeight = FontWeight.SemiBold)
    renderHtml(question.html)
    when (question.type) {
        LmsQuizQuestionType.SingleChoice -> question.options.forEach { option ->
            val selected = value.quizId() == option.id
            Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton,
                onClick = { change(JsonPrimitive(option.id)) }).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RadioButton(selected, onClick = null, enabled = enabled)
                QuizOptionText(option, renderHtml)
            }
        }
        LmsQuizQuestionType.MultipleChoice -> {
            val choices = (value as? JsonArray).orEmpty().mapNotNull { it.quizId() }.toSet()
            question.options.forEach { option ->
                val selected = option.id in choices
                Row(Modifier.fillMaxWidth().toggleable(value = selected, enabled = enabled, role = Role.Checkbox) { checked ->
                    val updated = if (checked) choices + option.id else choices - option.id
                    change(JsonArray(updated.map(::JsonPrimitive)))
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Checkbox(selected, onCheckedChange = null, enabled = enabled)
                    QuizOptionText(option, renderHtml)
                }
            }
        }
        LmsQuizQuestionType.Essay, LmsQuizQuestionType.ShortAnswer, LmsQuizQuestionType.Number -> {
            val essay = question.type == LmsQuizQuestionType.Essay
            val visible = value.quizText().let { if (essay) it.quizPlainText() else it }
            OutlinedTextField(visible, { change(JsonPrimitive(if (essay) it.quizEssayHtml() else it)) }, Modifier.fillMaxWidth(),
                label = { Text("답변") }, enabled = enabled, singleLine = !essay, minLines = if (essay) 3 else 1,
                keyboardOptions = KeyboardOptions(keyboardType = if (question.type == LmsQuizQuestionType.Number) KeyboardType.Decimal else KeyboardType.Text))
        }
        LmsQuizQuestionType.Blanks -> {
            val answers = (value as? JsonObject).orEmpty().filterValues { it != JsonNull }
            question.blanks.forEach { name ->
                OutlinedTextField(answers[name].quizText(), { change(JsonObject(answers + (name to JsonPrimitive(it)))) },
                    Modifier.fillMaxWidth(), label = { Text(name) }, enabled = enabled, singleLine = true)
            }
        }
        LmsQuizQuestionType.Dropdowns -> {
            val answers = (value as? JsonObject).orEmpty().filterValues { it != JsonNull }
            question.options.filter { it.blankId != null }.groupBy { requireNotNull(it.blankId) }.forEach { (name, options) ->
                QuizOptionPicker(name, options, answers[name].quizId(), enabled, renderHtml) {
                    change(JsonObject(answers + (name to JsonPrimitive(it))))
                }
            }
        }
        LmsQuizQuestionType.Matching -> {
            val pairs = (value as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
                val left = row["answer_id"].quizId() ?: return@mapNotNull null
                val right = row["match_id"].quizId() ?: return@mapNotNull null
                left to right
            }.toMap()
            question.options.forEach { option ->
                QuizOptionText(option, renderHtml)
                QuizOptionPicker("연결할 답변", question.matches, pairs[option.id], enabled, renderHtml) { match ->
                    change(JsonArray((pairs + (option.id to match)).map { (left, right) ->
                        buildJsonObject { put("answer_id", left); put("match_id", right) }
                    }))
                }
            }
        }
        LmsQuizQuestionType.TextOnly -> Unit
        LmsQuizQuestionType.Unsupported -> Caption("이 문항은 학교 퀴즈 화면에서 응답할 수 있어요.")
    }
}

@Composable
private fun QuizOptionPicker(
    label: String, options: List<LmsQuizOption>, value: Long?, enabled: Boolean,
    renderHtml: @Composable (String) -> Unit, select: (Long) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.id == value }
    Box {
        OutlinedButton({ expanded = true }, enabled = enabled) {
            if (selected == null) Text(label) else QuizOptionText(selected, renderHtml)
        }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { QuizOptionText(option, renderHtml) }, onClick = {
                expanded = false
                select(option.id)
            }) }
        }
    }
}

@Composable
private fun QuizOptionText(option: LmsQuizOption, renderHtml: @Composable (String) -> Unit) {
    if (!option.html.isNullOrBlank()) renderHtml(option.html) else Text(option.text, color = Ink)
}

private fun JsonElement?.quizId() = (this as? JsonPrimitive)?.longOrNull
private fun JsonElement?.quizText() = (this as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonElement?.hasQuizAnswer(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonArray -> any { it.hasQuizAnswer() }
    is JsonObject -> values.any { it.hasQuizAnswer() }
    is JsonPrimitive -> content.isNotBlank()
}

private fun String.quizEssayHtml() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")

private fun String.quizPlainText() = replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
    .replace(Regex("</p>\\s*<p[^>]*>", RegexOption.IGNORE_CASE), "\n")
    .replace(Regex("<[^>]+>"), "")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
    .replace("&nbsp;", " ").replace("&amp;", "&")
