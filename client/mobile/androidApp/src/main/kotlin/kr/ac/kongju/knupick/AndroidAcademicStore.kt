package kr.ac.kongju.knupick

import android.content.Context
import kr.ac.kongju.knupick.data.DevicePortalCodec
import kr.ac.kongju.knupick.data.DevicePortalData
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableSharedFlow

/** Atomic, encrypted snapshots scoped to the selected KNU server and student. */
class AndroidAcademicStore(context: Context) {
    companion object {
        private val guard = Any()
        internal val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }
    private val directory = File(context.noBackupFilesDir, "academic").apply { mkdirs() }
    private fun file(server: String): AndroidSecretFile {
        val digest = MessageDigest.getInstance("SHA-256").digest(server.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return AndroidSecretFile(File(directory, "$digest.enc"), "knu_pick_academic_v1")
    }
    fun read(server: String, studentId: String? = null): DevicePortalData? = synchronized(guard) { try {
        val value = DevicePortalCodec.decode(file(server).read(server, 2_097_152).toString(Charsets.UTF_8))
        value.takeIf { studentId == null || it.student_id == studentId }
    } catch (_: Exception) { null } }

    fun write(server: String, value: DevicePortalData) = synchronized(guard) {
        val plain = DevicePortalCodec.encode(value).toByteArray(Charsets.UTF_8)
        require(plain.size <= 2_000_000) { "학사정보가 저장 한도를 초과했습니다." }
        file(server).write(server, plain)
        changes.tryEmit(Unit)
    }
    fun update(server: String, studentId: String, edit: (DevicePortalData) -> DevicePortalData?): DevicePortalData? = synchronized(guard) {
        val latest = read(server, studentId) ?: return@synchronized null
        edit(latest)?.also { write(server, it) }
    }
    fun clear(server: String) = synchronized(guard) { file(server).delete(); changes.tryEmit(Unit); Unit }
}
