package kr.ac.kongju.knupick

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CounselingAdvisor

internal class AndroidCounselingAdvisorCache(context: Context, server: String, student: String) {
    private val owner = "$server\n$student"
    private val digest = MessageDigest.getInstance("SHA-256")
        .digest(owner.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    private val file = AndroidSecretFile(
        File(context.noBackupFilesDir, "counseling-advisors-$digest.enc"), "knu_pick_counseling_advisors_v1",
    )

    fun read(): List<CounselingAdvisor>? = runCatching {
        val plain = file.read(owner, 4 * 1024 * 1024)
        try { Json.decodeFromString<List<CounselingAdvisor>>(plain.decodeToString()) }
        finally { plain.fill(0) }
    }.getOrNull()

    fun write(advisors: List<CounselingAdvisor>) {
        val plain = Json.encodeToString(advisors).encodeToByteArray()
        try { file.write(owner, plain) }
        finally { plain.fill(0) }
    }
}
