package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.PersonalCalendarEntry
import kr.ac.kongju.knupick.data.PersonalCalendarStore
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

internal class AndroidPersonalCalendarStore(context: Context) : PersonalCalendarStore {
    private val directory = File(context.noBackupFilesDir, "personal-calendar").apply { mkdirs() }

    private fun file(owner: String): AndroidSecretFile {
        val digest = MessageDigest.getInstance("SHA-256").digest(owner.encodeToByteArray()).toHexString()
        return AndroidSecretFile(File(directory, "$digest.enc"), "knu_pick_personal_calendar_v1")
    }

    override fun read(owner: String): List<PersonalCalendarEntry> = synchronized(guard) {
        val bytes = try {
            file(owner).read(owner, maxBytes + 29)
        } catch (_: FileNotFoundException) {
            return@synchronized emptyList()
        }
        json.decodeFromString(bytes.decodeToString())
    }

    override fun update(
        owner: String,
        edit: (List<PersonalCalendarEntry>) -> List<PersonalCalendarEntry>,
    ): List<PersonalCalendarEntry> = synchronized(guard) {
        val current = read(owner)
        val updated = edit(current)
        if (updated != current) {
            val bytes = json.encodeToString(updated).encodeToByteArray()
            require(bytes.size <= maxBytes) { "개인 일정 저장 한도를 초과했습니다." }
            file(owner).write(owner, bytes)
        }
        updated
    }

    private companion object {
        val guard = Any()
        val json = Json { ignoreUnknownKeys = true }
        const val maxBytes = 2_000_000
    }
}
