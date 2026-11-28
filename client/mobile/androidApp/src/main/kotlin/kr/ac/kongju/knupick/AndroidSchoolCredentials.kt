package kr.ac.kongju.knupick

import android.content.Context
import java.io.File

/** One verified school login, scoped to the selected server and student on this phone. */
internal class AndroidSchoolCredentials(private val context: Context) {
    private val record = AndroidSecretFile(File(context.noBackupFilesDir, "school-login.enc"), "knu_pick_school_login_v1")

    private fun scope(server: String, student: String) = "$server\n$student"

    fun read(server: String, student: String): String? = synchronized(AndroidLmsBackground.accountGuard) {
        runCatching {
            val bytes = record.read(scope(server, student), maxSize = 4_096)
            try { bytes.toString(Charsets.UTF_8) } finally { bytes.fill(0) }
        }.getOrNull()
    }

    fun saveVerified(server: String, student: String, password: String) = synchronized(AndroidLmsBackground.accountGuard) {
        if (AndroidSessionStore(context).serverUrl != server) return@synchronized
        val bytes = password.toByteArray(Charsets.UTF_8)
        try {
            if (bytes.size in 1..4_067) record.write(scope(server, student), bytes)
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.w("KnuPortalSync", "credentials_save_failed type=" + e.javaClass.simpleName)
        } finally { bytes.fill(0) }
    }

    fun discardRejected(server: String, student: String, password: String) = synchronized(AndroidLmsBackground.accountGuard) {
        if (read(server, student) != password) return@synchronized false
        record.delete()
        true
    }

    fun clear() = synchronized(AndroidLmsBackground.accountGuard) { record.delete() }
}
