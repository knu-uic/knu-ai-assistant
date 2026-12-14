package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kr.ac.kongju.knupick.data.TimetableTerm
import kr.ac.kongju.knupick.data.timetableTerm
import java.io.File
import java.security.MessageDigest

/** Stores school timetable lookups independently of the default timetable and KNU server sync. */
internal class AndroidTimetableStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "timetables")

    fun read(student: String, term: TimetableTerm): JsonElement? = synchronized(guard) {
        runCatching {
            val bytes = file(student, term).read(scope(student, term), maxBytes + 29)
            Json.parseToJsonElement(bytes.decodeToString()).takeIf { it.timetableTerm() == term }
        }.getOrNull()
    }

    fun write(student: String, term: TimetableTerm, data: JsonElement) = synchronized(guard) {
        require(data.timetableTerm() == term)
        val bytes = data.toString().encodeToByteArray()
        require(bytes.size <= maxBytes)
        file(student, term).write(scope(student, term), bytes)
    }

    fun clear(student: String) {
        synchronized(guard) { studentDirectory(student).deleteRecursively() }
    }

    private fun studentDirectory(student: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(student.encodeToByteArray()).toHexString()
        return File(directory, digest)
    }

    private fun file(student: String, term: TimetableTerm) = AndroidSecretFile(
        File(studentDirectory(student), "${term.year}-${term.semester}.enc"),
        "knu_pick_timetable_v1",
    )

    private fun scope(student: String, term: TimetableTerm) = "$student\n${term.year}\n${term.semester}"

    private companion object {
        val guard = Any()
        const val maxBytes = 2_000_000
    }
}
