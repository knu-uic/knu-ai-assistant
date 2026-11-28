package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kr.ac.kongju.knupick.data.*
import kotlin.test.*

private class MemoryChatCacheStore : ChatCacheStore {
    val indices = mutableMapOf<String, ChatCacheIndex>()
    val conversations = mutableMapOf<Pair<String, String>, Conversation>()
    var accessSeq = 0L

    override fun readIndex(owner: String): ChatCacheIndex = indices[owner] ?: ChatCacheIndex()
    override fun writeIndex(owner: String, index: ChatCacheIndex) { indices[owner] = index }
    override fun readConversation(owner: String, id: String): Conversation? = conversations[owner to id]
    override fun writeConversation(owner: String, conversation: Conversation, maxTotalBytes: Long) {
        conversations[owner to conversation.id] = conversation
        val prev = readIndex(owner)
        val entries = prev.entries.filterNot { it.id == conversation.id } +
            ChatCacheEntryMeta(conversation.id, conversation.revision, 100L, ++accessSeq)
        writeIndex(owner, prev.copy(entries = entries))
    }
    override fun deleteConversation(owner: String, id: String) {
        conversations.remove(owner to id)
        val prev = readIndex(owner)
        writeIndex(owner, prev.copy(
            activeConversationId = prev.activeConversationId?.takeUnless { it == id },
            entries = prev.entries.filterNot { it.id == id },
        ))
    }
    override fun pruneMissing(owner: String, activeIds: Set<String>) {
        conversations.keys.removeAll { it.first == owner && it.second !in activeIds }
        val prev = readIndex(owner)
        writeIndex(owner, prev.copy(
            activeConversationId = prev.activeConversationId?.takeIf { it in activeIds },
            entries = prev.entries.filter { it.id in activeIds },
        ))
    }
    override fun clear(owner: String) {
        indices.remove(owner)
        conversations.keys.removeAll { it.first == owner }
    }
}

private class ChatStubDevicePortal(private val data: DevicePortalData) : DevicePortalClient {
    override fun cached(serverUrl: String, studentId: String?): DevicePortalData? =
        data.takeIf { studentId == null || it.student_id == studentId }
    override fun save(serverUrl: String, value: DevicePortalData) {}
    override fun clear(serverUrl: String) {}
    override fun cancel() {}
    override suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData = data
    override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        DevicePortalLogin(studentId, "cookie")
    override suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit): DevicePortalData = data
    override suspend fun lmsSessionCookie(): String? = null
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatCacheTest {
    @Test
    fun chatCacheRestoresOfflineSkipsSameRevisionAndLoadsOlderMessagesAndPrunesWebDeletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val chatCache = MemoryChatCacheStore()
        val portal = ChatStubDevicePortal(DevicePortalData(student_id = "20260001", name = "학생", major = "컴퓨터공학과", year = 3, synced_at = 1000L))
        var conversationReads = 0
        var serverSummaries = """[{"id":"c1","title":"첫 대화","source":"school","revision":1,"created_at":"2026-11-25T00:00:00Z","updated_at":"2026-11-25T00:00:00Z"}]"""
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                path == "/api/me" -> respond("""{"student_id":"20260001","name":"학생","major":"컴퓨터공학과","year":3}""", headers = jsonHeaders)
                path == "/api/me/home" -> respond("""{"candidates":[],"deadlines":[]}""", headers = jsonHeaders)
                path == "/api/notices/filter-options" -> respond("""{"categories":[],"departments":[]}""", headers = jsonHeaders)
                path == "/api/notices" -> respond("""{"notices":[],"page":1,"total_pages":0}""", headers = jsonHeaders)
                path == "/api/models" -> respond("""{"models":{},"school":{"available":false}}""", headers = jsonHeaders)
                path == "/api/llm/accounts" -> respond("""{"items":[]}""", headers = jsonHeaders)
                path == "/api/me/conversations" -> respond("""{"items":$serverSummaries,"next_cursor":null}""", headers = jsonHeaders)
                path == "/api/me/conversations/c1" -> {
                    conversationReads++
                    val before = request.url.parameters["before_index"]?.toIntOrNull()
                    if (before == 1) {
                        respond(
                            """{"id":"c1","title":"첫 대화","source":"school","revision":1,"created_at":"2026-11-25T00:00:00Z","updated_at":"2026-11-25T00:00:00Z","messages":[{"role":"user","content":"이전 질문"}],"total_messages":2,"oldest_index":0,"has_older":false}""",
                            headers = jsonHeaders,
                        )
                    } else {
                        respond(
                            """{"id":"c1","title":"첫 대화","source":"school","revision":1,"created_at":"2026-11-25T00:00:00Z","updated_at":"2026-11-25T00:00:00Z","messages":[{"role":"assistant","content":"최근 답변"}],"total_messages":2,"oldest_index":1,"has_older":true}""",
                            headers = jsonHeaders,
                        )
                    }
                }
                else -> respond("""{}""", HttpStatusCode.OK, headers = jsonHeaders)
            }
        })

        val first = AppController(KnuApi(client, MemorySessionStore().apply { token = "tok" }), true,
            devicePortal = portal, chatCacheStore = chatCache)
        try {
            first.refresh()
            first.state.first { it.knuServerConnected && it.conversations.isNotEmpty() }
            val summary = first.state.value.conversations.single()
            first.openConversation(summary)
            first.state.first { it.messages.size == 1 && it.hasOlderMessages }
            assertEquals("최근 답변", first.state.value.messages.single().content)
            assertEquals(1, conversationReads)

            // Opening same revision again uses cache with 0 extra network calls
            first.openConversation(summary)
            assertEquals(1, conversationReads)

            // Scroll up loads older message and updates cache
            first.loadOlderMessages()
            first.state.first { it.messages.size == 2 && !it.hasOlderMessages }
            assertEquals(listOf("이전 질문", "최근 답변"), first.state.value.messages.map { it.content })

            // Simulate deletion on web: server list becomes empty -> cache is pruned!
            serverSummaries = "[]"
            first.loadHistory()
            first.state.first { it.conversations.isEmpty() }
            assertNull(chatCache.readConversation("${first.serverUrl}\n20260001", "c1"))
        } finally {
            first.close()
            client.close()
            Dispatchers.resetMain()
        }
    }
}
