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

private class MemoryContentCacheStore : ContentCacheStore {
    val caches = mutableMapOf<String, LocalContentCache>()
    val blobs = mutableMapOf<Pair<String, String>, ByteArray>()

    override fun read(owner: String): LocalContentCache = caches[owner] ?: LocalContentCache()
    override fun write(owner: String, cache: LocalContentCache) { caches[owner] = cache }
    override fun clear(owner: String) {
        caches.remove(owner)
        blobs.keys.removeAll { it.first == owner }
    }
    override fun readBytes(owner: String, key: String): ByteArray? = blobs[owner to key]
    override fun writeBytes(owner: String, key: String, bytes: ByteArray) { blobs[owner to key] = bytes }
}

private class StubDevicePortal(private val data: DevicePortalData) : DevicePortalClient {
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
class ContentCacheTest {
    @Test
    fun noticesAndUniversityAreRestoredFromCacheBeforeNetwork() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val cacheStore = MemoryContentCacheStore()
        val portal = StubDevicePortal(DevicePortalData(student_id = "20260001", name = "학생", major = "컴퓨터공학과", year = 3, synced_at = 1000L))
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                path == "/api/me" -> respond(
                    """{"student_id":"20260001","name":"학생","major":"컴퓨터공학과","year":3}""",
                    headers = jsonHeaders,
                )
                path == "/api/me/home" -> respond("""{"candidates":[{"title":"나를 위한 공지","url":"https://h1"}],"deadlines":[]}""", headers = jsonHeaders)
                path == "/api/notices/filter-options" -> respond("""{"categories":["학사"],"departments":["컴퓨터공학과"]}""", headers = jsonHeaders)
                path == "/api/notices" -> {
                    val page = request.url.parameters["page"]?.toIntOrNull() ?: 1
                    val scope = request.url.parameters["notice_scope"] ?: "all"
                    respond(
                        """{"notices":[{"url":"https://n/$scope/$page","title":"Notice $scope p$page","content_id":$page}],"page":$page,"total_pages":5}""",
                        headers = jsonHeaders,
                    )
                }
                path == "/api/notices/2" -> respond(
                    """{"url":"https://n/all/2","title":"Notice all p2","content_id":2,"html":"<p>Detail HTML</p>"}""",
                    headers = jsonHeaders,
                )
                path == "/api/university-life" -> respond(
                    """{"groups":[{"key":"cs","title":"컴퓨터공학과","department":"컴퓨터공학과","documents":[{"content_id":42,"title":"2026 교과과정","url":"https://u"}]}],"departments":["컴퓨터공학과"]}""",
                    headers = jsonHeaders,
                )
                path == "/api/university-life/42" -> respond(
                    """{"content_id":42,"title":"2026 교과과정","url":"https://u","original_url":"https://u/pdf","html":"<p>ok</p>","text":"ok","document_type":"curriculum","page_image_url":"/api/notice-attachments/1/pages/1/image"}""",
                    headers = jsonHeaders,
                )
                path == "/api/notice-attachments/1/pages/1/image" -> respond(
                    byteArrayOf(7, 8, 9),
                    headers = headersOf(HttpHeaders.ContentType, "image/png"),
                )
                path == "/api/models" -> respond("""{"models":{},"school":{"available":false}}""", headers = jsonHeaders)
                path == "/api/llm/accounts" -> respond("""{"items":[]}""", headers = jsonHeaders)
                path == "/api/conversations" -> respond("""{"items":[]}""", headers = jsonHeaders)
                else -> respond("""{}""", HttpStatusCode.OK, headers = jsonHeaders)
            }
        })
        val first = AppController(KnuApi(client, MemorySessionStore().apply { token = "tok" }), true,
            devicePortal = portal, contentCacheStore = cacheStore)
        try {
            first.refresh()
            first.state.first { it.knuServerConnected && it.notices.isNotEmpty() }
            // Fetch page 2 for default filter and page 1 for "common" filter
            first.notices(page = 2)
            first.state.first { !it.noticesLoading && it.noticePage == 2 }
            val commonFilters = NoticeFilters(scopes = listOf("common"))
            first.notices(filters = commonFilters, page = 1)
            first.state.first { !it.noticesLoading && it.noticeFilters == commonFilters }
            // Fetch notice detail 2 (LRU)
            assertEquals("<p>Detail HTML</p>", first.noticeDetail(2)?.html)
            first.universityLife(type = "curriculum", department = "컴퓨터공학과")
            first.state.first { !it.universityLoading && it.universityLife.groups.isNotEmpty() }
            first.universityDocument(42)
            first.state.first { it.universityDocument?.content_id == 42 }
            assertContentEquals(byteArrayOf(7, 8, 9), first.universityPageImage("/api/notice-attachments/1/pages/1/image"))
        } finally {
            first.close()
            client.close()
        }

        // Second controller starts with empty network (offline MockEngine), must restore immediately from cache!
        val offlineClient = HttpClient(MockEngine { respond("""{}""", HttpStatusCode.ServiceUnavailable) })
        val second = AppController(KnuApi(offlineClient, MemorySessionStore()), true,
            devicePortal = portal, contentCacheStore = cacheStore)
        try {
            assertEquals("나를 위한 공지", second.state.value.home.candidates.single().title)
            // Restores last active filter ("common" page 1)
            assertEquals("Notice common p1", second.state.value.notices.single().title)
            // Can switch back to default filter & page 2 offline!
            second.notices(filters = NoticeFilters(), page = 2)
            assertEquals("Notice all p2", second.state.value.notices.single().title)
            // Notice detail 2 is available offline via LRU cache!
            assertEquals("<p>Detail HTML</p>", second.noticeDetail(2, fetchRemote = false)?.html)
            // Stack-shift test: 1 new notice added on page 1 -> old page 1 items shift into page 2 without wiping!
            val p1WithOverlap = NoticePage(
                notices = listOf(Notice(url = "https://n/all/new", title = "Brand New")) +
                    (1..9).map { Notice(url = "https://n/all/$it", title = "Item $it") },
                page = 1, total_pages = 5,
            )
            val p2Old = NoticePage(
                notices = (10..19).map { Notice(url = "https://n/all/$it", title = "Item $it") },
                page = 2, total_pages = 5,
            )
            // Seed pages 1..2 via a fresh controller, then push a new top item overlapping old page 1
            val shiftStore = MemoryContentCacheStore()
            var pushedTop = false
            val shiftClient = HttpClient(MockEngine { req ->
                val jh = headersOf(HttpHeaders.ContentType, "application/json")
                when (req.url.encodedPath) {
                    "/api/me" -> respond("""{"student_id":"20260001","name":"학생"}""", headers = jh)
                    "/api/me/home" -> respond("""{"candidates":[],"deadlines":[]}""", headers = jh)
                    "/api/notices/filter-options" -> respond("""{"categories":[],"departments":[]}""", headers = jh)
                    "/api/notices" -> {
                        val p = req.url.parameters["page"]?.toIntOrNull() ?: 1
                        val list = if (p == 1) {
                            if (!pushedTop) (1..10).map { Notice(url = "https://n/all/$it", title = "Item $it") }
                            else listOf(Notice(url = "https://n/all/new", title = "Brand New")) +
                                (1..9).map { Notice(url = "https://n/all/$it", title = "Item $it") }
                        } else p2Old.notices
                        respond(kotlinx.serialization.json.Json.encodeToString(NoticePage(list, page = p, total_pages = 5)), headers = jh)
                    }
                    else -> respond("""{}""", headers = jh)
                }
            })
            val shifter = AppController(KnuApi(shiftClient, MemorySessionStore().apply { token = "t" }), true,
                devicePortal = portal, contentCacheStore = shiftStore)
            try {
                shifter.refresh()
                shifter.state.first { it.knuServerConnected && it.notices.size == 10 }
                shifter.notices(page = 2)
                shifter.state.first { !it.noticesLoading && it.noticePage == 2 }
                pushedTop = true
                shifter.notices(page = 1, refreshing = true)
                shifter.state.first { !it.noticesLoading && it.notices.firstOrNull()?.title == "Brand New" }
                val cachedBucket = shiftStore.read("${shifter.serverUrl}\n20260001").notices.buckets.values.single()
                assertEquals("Item 10", cachedBucket.pages[2]?.firstOrNull()?.title)
                assertEquals(10, cachedBucket.pages[2]?.size)
            } finally {
                shifter.close()
                shiftClient.close()
            }
            assertEquals("컴퓨터공학과", second.state.value.universityLife.groups.single().department)
            second.universityDocument(42, fetchRemote = false)
            assertEquals(42, second.state.value.universityDocument?.content_id)
            assertContentEquals(byteArrayOf(7, 8, 9), second.cachedUniversityPageImage("/api/notice-attachments/1/pages/1/image"))
        } finally {
            second.close()
            offlineClient.close()
            Dispatchers.resetMain()
        }
    }
}
