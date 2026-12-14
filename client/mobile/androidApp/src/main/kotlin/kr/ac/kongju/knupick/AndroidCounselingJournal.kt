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
        val priorMatches: Int? = null, // Old entries have a count without record identities.
        val submitted: Boolean = false,
        val baseline: CounselingReceiptBaseline? = null,
        val receiptKey: String? = null,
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

    fun entryFor(application: CounselingApplication): Entry? {
        val requestedId = id(application)
        val fingerprint = legacyId(application)
        return entries().firstOrNull { entry ->
            entry.id == requestedId ||
                (legacyId(entry.application) == fingerprint && entry.knownAdvisorId == application.advisor_portal_id)
        }
    }

    fun hasUnidentifiedDispatchFor(application: CounselingApplication): Boolean = application.advisor_portal_id != null &&
        entries().any { it.knownAdvisorId == null && legacyId(it.application) == legacyId(application) }

    fun hasPendingReceiptFor(application: CounselingApplication, advisorId: String): Boolean = entries().any { entry ->
        val previous = entry.application
        val knownAdvisor = entry.knownAdvisorId
        val sameAdvisor = if (knownAdvisor != null) knownAdvisor == advisorId
            else previous.advisor == application.advisor &&
                (previous.advisor_department == null || application.advisor_department == null ||
                    previous.advisor_department == application.advisor_department)
        !entry.submitted && sameAdvisor && previous.mode == application.mode &&
            previous.title == application.title && previous.content == application.content &&
            (application.mode != "visit" ||
                (previous.date == application.date && slotStart(previous.time) == slotStart(application.time)))
    }

    private val Entry.knownAdvisorId get() = baseline?.advisorId ?: application.advisor_portal_id

    fun dispatch(entry: Entry): Boolean {
        val previous = entries()
        if (previous.any { it.id == entry.id }) return false
        save(listOf(entry) + previous)
        return true
    }

    fun markSubmitted(id: String, receiptKey: String): Boolean {
        val previous = entries()
        val entry = previous.firstOrNull { it.id == id } ?: return false
        if (previous.any { it.id != id && it.receiptKey == receiptKey }) return false
        if (entry.submitted) return entry.receiptKey == receiptKey
        save(previous.map { if (it.id == id) it.copy(submitted = true, receiptKey = receiptKey) else it })
        return true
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
            advisor_portal_id = value.advisor_portal_id?.trim()?.takeIf(String::isNotEmpty),
        )

        fun id(value: CounselingApplication): String {
            if (value.advisor_portal_id == null) return legacyId(value)
            return digest(Json.encodeToString(value.copy(advisor = "", advisor_department = null, advisor_source = null)))
        }

        private fun legacyId(value: CounselingApplication) =
            digest(Json.encodeToString(value.copy(advisor_source = null, advisor_portal_id = null)))

        private fun slotStart(time: String?) = time?.substringBefore('~')?.trim()?.trimStart('0')

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}
