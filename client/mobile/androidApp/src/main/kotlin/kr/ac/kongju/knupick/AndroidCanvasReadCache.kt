package kr.ac.kongju.knupick

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Encrypted HTTP validators and responses for one verified school account. */
internal class AndroidCanvasReadCache(
    context: Context, server: String, private val studentId: String, private val active: () -> Boolean = { true },
) {
    @Serializable data class Entry(val etag: String, val data: JsonElement, val link: String?)

    private val scope = "$server\n$studentId"
    private val directory = File(context.noBackupFilesDir, "canvas-read/${digest(scope)}")

    fun belongsTo(student: String) = student == studentId

    private fun file(path: String) = AndroidSecretFile(File(directory, "${digest(path)}.enc"), "knu_pick_canvas_read_v1")

    fun read(path: String): Entry? = synchronized(guard) {
        if (!active()) return@synchronized null
        runCatching { Json.decodeFromString<Entry>(file(path).read(scope, MAX_ENTRY_BYTES + 29).decodeToString()) }.getOrNull()
    }

    fun write(path: String, entry: Entry?) = synchronized(guard) {
        if (!active()) return@synchronized
        runCatching {
            val target = file(path)
            val bytes = entry?.let { Json.encodeToString(Entry.serializer(), it).encodeToByteArray() }
            if (bytes == null || bytes.size > MAX_ENTRY_BYTES) {
                target.delete()
            } else {
                directory.mkdirs()
                target.write(scope, bytes)
                var retained = 0L
                directory.listFiles { file -> file.extension == "enc" }.orEmpty()
                    .sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
                        retained += file.length()
                        if (index >= MAX_ENTRIES || retained > MAX_CACHE_BYTES) file.delete()
                    }
            }
        }
        Unit
    }

    fun clear() = synchronized(guard) { directory.deleteRecursively() }

    private companion object {
        val guard = Any()
        const val MAX_ENTRY_BYTES = 512 * 1024
        const val MAX_ENTRIES = 192
        const val MAX_CACHE_BYTES = 32L * 1024 * 1024
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
    }
}
