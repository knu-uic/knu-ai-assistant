package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.ContentCacheStore
import kr.ac.kongju.knupick.data.LocalContentCache
import java.io.File
import java.security.MessageDigest

internal class AndroidContentCache(context: Context) : ContentCacheStore {
    private val root = File(context.filesDir, "content_cache").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

    private fun ownerDir(owner: String): File = File(root, hash(owner)).apply { mkdirs() }
    private fun cacheFile(owner: String): File = File(ownerDir(owner), "cache.json")
    private fun bytesFile(owner: String, key: String): File = File(ownerDir(owner), "${hash(key)}.bin")

    override fun read(owner: String): LocalContentCache = runCatching {
        val file = cacheFile(owner)
        if (!file.exists()) LocalContentCache() else json.decodeFromString<LocalContentCache>(file.readText())
    }.getOrElse { LocalContentCache() }

    override fun write(owner: String, cache: LocalContentCache) {
        runCatching {
            val target = cacheFile(owner)
            val temp = File(target.parentFile, "cache.json.tmp")
            temp.writeText(json.encodeToString(cache))
            if (!temp.renameTo(target)) {
                target.writeText(temp.readText())
                temp.delete()
            }
        }
    }

    override fun clear(owner: String) {
        runCatching {
            File(root, hash(owner)).deleteRecursively()
        }
    }

    override fun readBytes(owner: String, key: String): ByteArray? = runCatching {
        val file = bytesFile(owner, key)
        if (file.exists()) file.readBytes() else null
    }.getOrNull()

    override fun writeBytes(owner: String, key: String, bytes: ByteArray) {
        runCatching {
            val target = bytesFile(owner, key)
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                target.writeBytes(bytes)
                temp.delete()
            }
        }
    }
}
