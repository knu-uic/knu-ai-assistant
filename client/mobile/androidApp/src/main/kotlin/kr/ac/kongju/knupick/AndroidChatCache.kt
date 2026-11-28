package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.ChatCacheEntryMeta
import kr.ac.kongju.knupick.data.ChatCacheIndex
import kr.ac.kongju.knupick.data.ChatCacheStore
import kr.ac.kongju.knupick.data.Conversation
import java.io.File
import java.security.MessageDigest

internal class AndroidChatCache(context: Context) : ChatCacheStore {
    private val root = File(context.noBackupFilesDir, "chat_cache").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val guard = Any()

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

    private fun ownerDir(owner: String): File = File(root, hash(owner)).apply { mkdirs() }
    private fun indexFile(owner: String): AndroidSecretFile =
        AndroidSecretFile(File(ownerDir(owner), "index.enc"), KEY_ALIAS)
    private fun conversationFile(owner: String, id: String): AndroidSecretFile =
        AndroidSecretFile(File(File(ownerDir(owner), "conversations").apply { mkdirs() }, "${hash(id)}.enc"), KEY_ALIAS)

    override fun readIndex(owner: String): ChatCacheIndex = synchronized(guard) {
        runCatching {
            val bytes = indexFile(owner).read(owner, MAX_INDEX_BYTES)
            json.decodeFromString<ChatCacheIndex>(bytes.decodeToString())
        }.getOrElse { ChatCacheIndex() }
    }

    override fun writeIndex(owner: String, index: ChatCacheIndex) = synchronized(guard) {
        runCatching {
            val plain = json.encodeToString(index).encodeToByteArray()
            indexFile(owner).write(owner, plain)
        }
        Unit
    }

    override fun readConversation(owner: String, id: String): Conversation? = synchronized(guard) {
        runCatching {
            val bytes = conversationFile(owner, id).read(owner, MAX_SINGLE_BYTES)
            val conv = json.decodeFromString<Conversation>(bytes.decodeToString())
            val index = readIndex(owner)
            if (index.entries.any { it.id == id }) {
                val now = System.currentTimeMillis()
                val updatedEntries = index.entries.map { if (it.id == id) it.copy(lastAccessedAt = now) else it }
                writeIndex(owner, index.copy(entries = updatedEntries))
            }
            conv
        }.getOrNull()
    }

    override fun writeConversation(owner: String, conversation: Conversation, maxTotalBytes: Long) = synchronized(guard) {
        runCatching {
            val plain = json.encodeToString(conversation).encodeToByteArray()
            if (plain.size.toLong() > maxTotalBytes) return@synchronized
            conversationFile(owner, conversation.id).write(owner, plain)
            val now = System.currentTimeMillis()
            val index = readIndex(owner)
            val entries = index.entries.filterNot { it.id == conversation.id }.toMutableList()
            entries += ChatCacheEntryMeta(
                id = conversation.id,
                revision = conversation.revision,
                sizeBytes = plain.size.toLong(),
                lastAccessedAt = now,
            )
            var total = entries.sumOf { it.sizeBytes }
            if (total > maxTotalBytes) {
                val byOldest = entries.sortedBy { it.lastAccessedAt }
                for (victim in byOldest) {
                    if (total <= maxTotalBytes) break
                    if (victim.id == conversation.id) continue
                    conversationFile(owner, victim.id).delete()
                    entries.removeAll { it.id == victim.id }
                    total -= victim.sizeBytes
                }
            }
            writeIndex(owner, index.copy(entries = entries))
        }
        Unit
    }

    override fun deleteConversation(owner: String, id: String) = synchronized(guard) {
        runCatching {
            conversationFile(owner, id).delete()
            val index = readIndex(owner)
            val next = index.entries.filterNot { it.id == id }
            if (next.size != index.entries.size || index.activeConversationId == id) {
                writeIndex(owner, index.copy(
                    activeConversationId = index.activeConversationId?.takeUnless { it == id },
                    entries = next,
                ))
            }
        }
        Unit
    }

    override fun pruneMissing(owner: String, activeIds: Set<String>) = synchronized(guard) {
        runCatching {
            val index = readIndex(owner)
            val removed = index.entries.filterNot { it.id in activeIds }
            if (removed.isEmpty()) return@synchronized
            removed.forEach { conversationFile(owner, it.id).delete() }
            writeIndex(owner, index.copy(
                activeConversationId = index.activeConversationId?.takeIf { it in activeIds },
                entries = index.entries.filter { it.id in activeIds },
            ))
        }
        Unit
    }

    override fun clear(owner: String) = synchronized(guard) {
        runCatching {
            File(root, hash(owner)).deleteRecursively()
        }
        Unit
    }

    private companion object {
        const val KEY_ALIAS = "knu_pick_chat_cache"
        const val MAX_INDEX_BYTES = 2 * 1024 * 1024
        const val MAX_SINGLE_BYTES = 16 * 1024 * 1024
    }
}
