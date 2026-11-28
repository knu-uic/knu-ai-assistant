package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
data class ChatCacheEntryMeta(
    val id: String,
    val revision: Int,
    val sizeBytes: Long,
    val lastAccessedAt: Long,
)

@Serializable
data class ChatCacheIndex(
    val summaries: List<ConversationSummary> = emptyList(),
    val nextCursor: String? = null,
    val activeConversationId: String? = null,
    val entries: List<ChatCacheEntryMeta> = emptyList(),
)

interface ChatCacheStore {
    fun readIndex(owner: String): ChatCacheIndex
    fun writeIndex(owner: String, index: ChatCacheIndex)
    fun readConversation(owner: String, id: String): Conversation?
    fun writeConversation(owner: String, conversation: Conversation, maxTotalBytes: Long = DEFAULT_MAX_BYTES)
    fun deleteConversation(owner: String, id: String)
    fun pruneMissing(owner: String, activeIds: Set<String>)
    fun clear(owner: String)

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 100L * 1024L * 1024L // 100 MB
    }
}
