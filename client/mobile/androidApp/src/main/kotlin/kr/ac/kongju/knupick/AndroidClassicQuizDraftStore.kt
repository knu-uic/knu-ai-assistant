package kr.ac.kongju.knupick

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kr.ac.kongju.knupick.data.LmsQuizAttempt

@Serializable
internal class StoredClassicQuizDraft(
    val attempt: LmsQuizAttempt,
    val token: String? = null,
    val answers: Map<Long, JsonElement> = emptyMap(),
)

internal class AndroidClassicQuizDraftStore(context: Context, server: String, student: String, course: Int, quiz: Long) {
    private val directory = directory(context, server, student)
    private val scope = "$server\n$student\n$course\n$quiz"
    private val file = AndroidSecretFile(File(directory, "$course-$quiz.enc"), "knu_pick_classic_quiz_v1")

    fun read(): StoredClassicQuizDraft? = runCatching {
        Json.decodeFromString<StoredClassicQuizDraft>(file.read(scope, MaxBytes + 29).decodeToString())
    }.getOrNull()

    fun save(value: StoredClassicQuizDraft) {
        val bytes = Json.encodeToString(StoredClassicQuizDraft.serializer(), value).encodeToByteArray()
        require(bytes.size <= MaxBytes) { "기기에 저장할 수 있는 답변 크기를 넘었어요." }
        directory.mkdirs()
        file.write(scope, bytes)
    }

    fun clear() = file.delete()

    companion object {
        private const val MaxBytes = 2_000_000

        private fun directory(context: Context, server: String, student: String): File {
            val digest = MessageDigest.getInstance("SHA-256").digest("$server\n$student".encodeToByteArray()).toHexString()
            return File(context.noBackupFilesDir, "classic-quiz/$digest")
        }

        fun clearAccount(context: Context, server: String, student: String) {
            directory(context, server, student).deleteRecursively()
        }
    }
}
