package kr.ac.kongju.knupick

import android.content.Context
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.CounselingRequest

/** A write is recorded once, before handing control to the portal's save button. */
internal class AndroidCounselingJournal(context: Context, server: String, student: String) {
    private val owner = "$server\n$student"
    private val file = AndroidSecretFile(
        File(context.noBackupFilesDir, "counseling-${digest(owner)}.enc"), "knu_pick_counseling_v1",
    )

    @Serializable
    data class Entry(
        val id: String,
        val application: CounselingApplication,
        val priorMatches: Int,
        val submitted: Boolean = false,
    ) {
        fun status() = if (submitted) "submitted" else "verification_required"

        fun summary() = with(application) {
            CounselingRequest(id, status(), advisor, mode, title, date, time, advisor_department)
        }
    }

    fun entries(): List<Entry> = try {
        val plain = file.read(owner, 4 * 1024 * 1024)
        try { Json.decodeFromString<List<Entry>>(plain.decodeToString()) }
        finally { plain.fill(0) }
    } catch (_: FileNotFoundException) {
        emptyList()
    }

    fun dispatch(entry: Entry): Boolean {
        val previous = entries()
        if (previous.any { it.id == entry.id }) return false
        save(listOf(entry) + previous)
        return true
    }

    fun markSubmitted(id: String) {
        save(entries().map { if (it.id == id) it.copy(submitted = true) else it })
    }

    private fun save(entries: List<Entry>) {
        val plain = Json.encodeToString(entries).encodeToByteArray()
        try { file.write(owner, plain) }
        finally { plain.fill(0) }
    }

    companion object {
        fun normalize(value: CounselingApplication): CounselingApplication = value.copy(
            advisor = value.advisor.trim(), title = value.title.trim(),
            content = value.content.replace("\r\n", "\n").trim(),
            topics = value.topics.map(String::trim).distinct().sorted(),
            date = value.date?.takeIf { value.mode == "visit" },
            time = value.time?.trim()?.replace(Regex("\\s*~\\s*"), " ~ ")?.takeIf { value.mode == "visit" },
            advisor_department = value.advisor_department?.trim()?.takeIf(String::isNotEmpty),
        )

        // Picker metadata can change across app versions and between the portal's tabs.
        fun id(value: CounselingApplication): String = digest(Json.encodeToString(
            value.copy(advisor_source = null, advisor_portal_id = null),
        ))

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}
