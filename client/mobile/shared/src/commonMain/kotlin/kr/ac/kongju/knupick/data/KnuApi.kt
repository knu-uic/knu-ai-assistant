package kr.ac.kongju.knupick.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

interface SessionStore {
    var serverUrl: String
    var token: String?
    fun chatReasoning(key: String): String? = null
    fun saveChatReasoning(key: String, effort: String?) = Unit
}

class MemorySessionStore(override var serverUrl: String = "https://localhost") : SessionStore {
    override var token: String? = null
}

class ApiException(val status: Int, message: String, internal val unsupportedField: String? = null) : Exception(message)

internal const val MAX_CHAT_QUESTION_LENGTH = 100_000

/** A home response can be omitted when its server revision is unchanged. */
data class HomeUpdate(val data: HomeData?, val eTag: String?)

/** LAN classification for Android's permission preflight, separate from HTTP policy. */
fun isLocalNetworkHost(input: String): Boolean {
    val host = input.lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
    val octets = host.split('.').map { it.toIntOrNull() }
    val ipv4 = octets.size == 4 && octets.all { it != null && it in 0..255 } &&
        (octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 192 && octets[1] == 168) || (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 169 && octets[1] == 254))
    return ipv4 || host == "localhost" || host.endsWith(".local") || host == "::1" ||
        (host.contains(':') && (host.startsWith("fc") || host.startsWith("fd") ||
            host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")))
}

/** No credentials in URLs, arbitrary base paths, or non-HTTP schemes. */
fun normalizeServerUrl(input: String, allowLocalHttp: Boolean): String {
    val url = try { Url(input.trim()) } catch (_: Exception) {
        throw IllegalArgumentException("서버 주소를 확인해주세요. 예: https://knu.example.com")
    }
    require(url.host.isNotBlank() && url.user.isNullOrBlank() && url.password.isNullOrBlank() &&
        url.parameters.isEmpty() && url.fragment.isBlank() && url.encodedPath in listOf("", "/", "/api", "/api/")) {
        "서버 주소에는 계정 정보, 쿼리 또는 /api 이외의 경로를 넣을 수 없습니다."
    }
    val octets = url.host.split('.').map { it.toIntOrNull() }
    val privateIpv4 = octets.size == 4 && octets.all { it != null && it in 0..255 } &&
        (octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 192 && octets[1] == 168) || (octets[0] == 172 && octets[1] in 16..31))
    val local = url.host in listOf("localhost", "::1", "[::1]") || privateIpv4
    require(url.protocol == URLProtocol.HTTPS || (allowLocalHttp && local && url.protocol == URLProtocol.HTTP)) {
        "HTTPS 주소를 사용해주세요. 개발 빌드에서는 로컬·사설 IP의 HTTP만 허용합니다."
    }
    return URLBuilder(url).apply { encodedPath = "" }.buildString().trimEnd('/')
}

class KnuApi(
    val client: HttpClient, val store: SessionStore,
    private val portalUploads: DevicePortalUploadStore = (store as? DevicePortalUploadStore) ?: MemoryDevicePortalUploadStore(),
    private val portalUploadDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private companion object {
        val portalUploadMutex = Mutex()
    }
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    suspend fun noticeImage(assetId: String): ByteArray {
        require(Regex("[1-9][0-9]*").matches(assetId))
        return sourceImage("/api/notice-assets/$assetId/content")
    }

    suspend fun universityPageImage(path: String): ByteArray {
        require(Regex("/api/notice-attachments/[1-9][0-9]*/pages/[1-9][0-9]*/image").matches(path))
        return sourceImage(path)
    }

    private suspend fun sourceImage(path: String): ByteArray {
        return client.prepareGet("${store.serverUrl}$path").execute { response ->
            if (!response.status.isSuccess()) throw ApiException(response.status.value, "원본 그림을 불러오지 못했습니다.")
            require(response.contentType()?.contentType == "image") { "그림 형식이 올바르지 않습니다." }
            val maxBytes = 12L * 1024 * 1024
            require((response.contentLength() ?: 0) <= maxBytes) { "그림 파일이 너무 큽니다." }
            val bytes = response.bodyAsChannel().readRemaining(maxBytes + 1).readByteArray()
            require(bytes.size <= maxBytes) { "그림 파일이 너무 큽니다." }
            bytes
        }
    }

    private suspend inline fun <reified T> request(
        method: HttpMethod, path: String, body: String? = null,
        query: Map<String, String?> = emptyMap(), authenticated: Boolean = true,
        timeoutMillis: Long? = null,
        multiQuery: Map<String, List<String>> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
    ): T {
        val response = client.request("${store.serverUrl}/api$path") {
            this.method = method
            if (timeoutMillis != null) timeout {
                requestTimeoutMillis = timeoutMillis
                socketTimeoutMillis = timeoutMillis
            }
            contentType(ContentType.Application.Json)
            if (authenticated) store.token?.let { bearerAuth(it) }
            extraHeaders.forEach { (name, value) -> header(name, value) }
            query.forEach { (key, value) -> if (value != null) parameter(key, value) }
            multiQuery.forEach { (key, values) -> values.forEach { parameter(key, it) } }
            if (body != null) setBody(body)
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) throw requestError(response.status.value, text)
        return json.decodeFromString<T>(text)
    }

    private fun requestError(status: Int, body: String): ApiException {
        val detail = runCatching { json.parseToJsonElement(body).jsonObject["detail"] }.getOrNull()
        val unsupportedField = if (status == 422) (detail as? JsonArray)?.singleOrNull()?.let { entry ->
            val error = entry as? JsonObject ?: return@let null
            val location = error["loc"] as? JsonArray ?: return@let null
            if (error["type"] != JsonPrimitive("extra_forbidden") || location.firstOrNull() != JsonPrimitive("body")) {
                return@let null
            }
            when {
                location.size == 2 -> (location.last() as? JsonPrimitive)?.contentOrNull
                location.size == 5 && location[1] == JsonPrimitive("values") &&
                    location[2] == JsonPrimitive("timetable") && location[4] == JsonPrimitive("term") -> "timetable.term"
                else -> null
            }
        } else null
        return ApiException(status, (detail as? JsonPrimitive)?.contentOrNull ?: "요청 실패 ($status)", unsupportedField)
    }

    suspend fun login(studentId: String, password: String): String =
        request<TokenResponse>(HttpMethod.Post, "/auth/portal-login",
            json.encodeToString(LoginRequest(studentId.trim(), password, automatic_todo_reauth = true)),
            authenticated = false).access_token

    suspend fun schoolCredentialsLinked(): Boolean =
        request<SchoolCredentialsStatus>(HttpMethod.Get, "/auth/school-credentials", timeoutMillis = 10_000).linked

    suspend fun linkSchoolCredentials(password: String, replace: Boolean): Boolean {
        val body = buildJsonObject { put("password", password); put("replace", replace) }
        return request<SchoolCredentialsStatus>(HttpMethod.Put, "/auth/school-credentials", body.toString(),
            timeoutMillis = 60_000).linked
    }

    suspend fun saveDevicePortal(value: DevicePortalData): Profile? {
        val server = store.serverUrl
        val token = store.token
        fun current() = store.serverUrl == server && store.token == token
        return portalUploadMutex.withLock {
            if (!current()) return@withLock null
            val previous = portalUploads.read(server, value.student_id)
            if (previous != null && value.synced_at < previous.syncedAt) return@withLock null
            val observedAt = value.lms?.observedAt
            val reportsObservedAt = value.reportsObservedAt()
            val lmsHeaders = observedAt?.let { mapOf("X-KNU-LMS-Observed-At" to it.toString()) }.orEmpty()
            val headers = if (reportsObservedAt != null)
                lmsHeaders + ("X-KNU-Portal-Reports-Observed-At" to reportsObservedAt.toString()) else lmsHeaders
            val (payload, hash) = withContext(portalUploadDispatcher) {
                val body = DevicePortalCodec.serverPayload(value)
                body to body.portalContentHash(observedAt != null, reportsObservedAt)
            }
            if (!current()) return@withLock null
            if (previous?.legacy == false && previous.hash == hash) {
                if (value.synced_at > previous.syncedAt)
                    portalUploads.write(server, value.student_id, previous.copy(syncedAt = value.synced_at))
                return@withLock null
            }

            val legacyPayload = JsonObject(payload - "todo_items")
            val legacyHash = if (previous?.legacy == true)
                withContext(portalUploadDispatcher) { legacyPayload.portalContentHash(observedAt != null) } else null
            if (previous?.legacy == true && previous.hash == legacyHash) {
                val supportsTodo = "todo_items" in payload && healthInfo()["device_portal_todo"] == JsonPrimitive(true)
                if (!current()) return@withLock null
                if (!supportsTodo) {
                    if (value.synced_at > previous.syncedAt)
                        portalUploads.write(server, value.student_id, previous.copy(syncedAt = value.synced_at))
                    return@withLock null
                }
            }
            if (!current()) return@withLock null

            var accepted = DevicePortalUploadReceipt(hash, value.synced_at, legacy = false)
            val profile = try {
                request<Profile>(HttpMethod.Put, "/me/portal/device-data", payload.toString(), extraHeaders = headers)
            } catch (e: ApiException) {
                if (e.unsupportedField != "todo_items" || "todo_items" !in payload) throw e
                val acceptedHash = legacyHash ?: withContext(portalUploadDispatcher) { legacyPayload.portalContentHash(observedAt != null) }
                if (!current()) return@withLock null
                accepted = DevicePortalUploadReceipt(acceptedHash, value.synced_at, legacy = true)
                request<Profile>(HttpMethod.Put, "/me/portal/device-data", legacyPayload.toString(), extraHeaders = lmsHeaders)
            }
            if (current() && profile.student_id == value.student_id) portalUploads.write(server, value.student_id, accepted)
            profile
        }
    }
    internal suspend fun academicSnapshot(update: AcademicUpload?): AcademicSnapshot {
        if (update == null) return request(HttpMethod.Get, "/me/academic", timeoutMillis = 15_000)
        return try {
            request(HttpMethod.Put, "/me/academic", json.encodeToString(update), timeoutMillis = 15_000)
        } catch (e: ApiException) {
            val timetable = update.values.timetable
            if (e.unsupportedField != "timetable.term" || timetable.timetableTerm() == null) throw e
            val compatible = update.copy(values = update.values.copy(timetable = timetable?.withoutTimetableTerm()))
            request(HttpMethod.Put, "/me/academic", json.encodeToString(compatible), timeoutMillis = 15_000)
        }
    }

    internal suspend fun watchAcademicChanges(onChanged: suspend () -> Unit) {
        client.prepareGet("${store.serverUrl}/api/me/academic/events") {
            store.token?.let { bearerAuth(it) }
            accept(ContentType.Text.EventStream)
            timeout {
                requestTimeoutMillis = 330_000
                socketTimeoutMillis = 45_000
            }
        }.execute { response ->
            if (!response.status.isSuccess()) throw requestError(response.status.value, response.bodyAsText())
            val channel = response.bodyAsChannel()
            while (true) {
                val line = channel.readUTF8Line() ?: break
                if (line == "data: changed") onChanged()
            }
        }
    }

    fun clearDevicePortalUpload(student: String) = portalUploads.clear(store.serverUrl, student)
    suspend fun deviceLogin(studentId: String, lmsCookie: String): String =
        request<TokenResponse>(HttpMethod.Post, "/auth/device-login", buildJsonObject {
            put("student_id", studentId); put("lms_cookie", lmsCookie)
        }.toString(), authenticated = false, timeoutMillis = 25000).access_token

    suspend fun canvasLogin(studentId: String, credential: CanvasAccessToken): String =
        request<TokenResponse>(HttpMethod.Post, "/auth/canvas-login", buildJsonObject {
            put("student_id", studentId)
            put("credential", json.encodeToJsonElement(CanvasAccessToken.serializer(), credential))
        }.toString(), authenticated = false, timeoutMillis = 25000).access_token

    suspend fun syncCanvasToken(credential: CanvasAccessToken?): CanvasAccessToken? =
        request<CanvasTokenResponse>(HttpMethod.Put, "/auth/canvas-token", buildJsonObject {
            credential?.let { put("credential", json.encodeToJsonElement(CanvasAccessToken.serializer(), it)) }
        }.toString(), timeoutMillis = 35000).credential

    @Serializable
    private class CanvasTokenResponse(val credential: CanvasAccessToken? = null)
    private suspend fun healthInfo(): JsonObject {
        val result = request<JsonObject>(HttpMethod.Get, "/health", authenticated = false)
        if (result["status"]?.jsonPrimitive?.contentOrNull != "ok")
            throw ApiException(503, "서버가 아직 준비되지 않았습니다.")
        return result
    }
    suspend fun health() { healthInfo() }
    suspend fun logout() { request<JsonObject>(HttpMethod.Post, "/auth/logout") }
    suspend fun profile(timeoutMillis: Long? = null): Profile = request(HttpMethod.Get, "/me", timeoutMillis = timeoutMillis)

    suspend fun homeIfChanged(eTag: String? = null): HomeUpdate {
        val response = client.get("${store.serverUrl}/api/me/home") {
            store.token?.let { bearerAuth(it) }
            eTag?.let { header(HttpHeaders.IfNoneMatch, it) }
        }
        val responseETag = response.headers[HttpHeaders.ETag]
        if (response.status == HttpStatusCode.NotModified) return HomeUpdate(null, responseETag ?: eTag)
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) throw requestError(response.status.value, text)
        return HomeUpdate(json.decodeFromString(text), responseETag)
    }
    suspend fun noticeFilterOptions(): NoticeFilterOptions =
        request(HttpMethod.Get, "/notices/filter-options", authenticated = false, timeoutMillis = 10000)
    suspend fun notice(id: Long): Notice = request(HttpMethod.Get, "/notices/$id", timeoutMillis = 12000)
    suspend fun registerNoticePush(subscription: String, token: String) {
        request<JsonObject>(HttpMethod.Put, "/me/notice-push/$subscription", buildJsonObject {
            put("token", token)
            put("notice_scope", "all")
            put("departments", JsonArray(emptyList()))
        }.toString(), timeoutMillis = 15000)
    }
    suspend fun unregisterNoticePush(subscription: String) {
        request<JsonObject>(HttpMethod.Delete, "/me/notice-push/$subscription", timeoutMillis = 10000)
    }
    suspend fun notices(filters: NoticeFilters, page: Int = 1): NoticePage =
        request(HttpMethod.Get, "/notices", query = mapOf(
            "limit" to "10", "page" to page.toString(), "notice_scope" to filters.scope,
            "personalized" to "true",
            "q" to filters.query.trim().takeIf { it.isNotEmpty() }, "sort" to filters.sort,
            "status" to filters.status, "time_scope" to filters.timeScope,
            "date_from" to filters.dateFrom.takeIf { it.isNotBlank() },
            "date_to" to filters.dateTo.takeIf { it.isNotBlank() },
        ), multiQuery = mapOf("categories" to filters.categories,
            "departments" to filters.departments))
    suspend fun universityLife(type: String, department: String? = null, page: Int? = null): UniversityLifePage {
        require(type in listOf("curriculum", "guide"))
        return request(HttpMethod.Get, "/university-life", query = mapOf(
            "document_type" to type, "department" to department, "page" to page?.toString(),
        ))
    }
    suspend fun universityDocument(id: Int): UniversityDocumentDetail {
        require(id > 0)
        return request(HttpMethod.Get, "/university-life/$id")
    }
    suspend fun timetable(): TimetableResponse = request(HttpMethod.Get, "/me/timetable")
    suspend fun portal(): PortalData = request(HttpMethod.Get, "/me/portal")
    suspend fun tasks(): TaskPage = request(HttpMethod.Get, "/me/lms/tasks")
    suspend fun courses(): CoursePage = request(HttpMethod.Get, "/me/lms/courses")
    suspend fun interestSettings(timeoutMillis: Long? = null): RemoteInterestSettings =
        request(HttpMethod.Get, "/me/interest-settings", timeoutMillis = timeoutMillis)
    suspend fun putInterestSettings(
        revision: Long, keywords: List<String>, categories: List<String>, alertFilter: NoticeAlertFilter,
    ): RemoteInterestSettings =
        request(HttpMethod.Put, "/me/interest-settings", buildJsonObject {
            put("revision", JsonPrimitive(revision))
            put("keywords", JsonArray(keywords.map(::JsonPrimitive)))
            put("categories", JsonArray(categories.map(::JsonPrimitive)))
            put("alert_filter", json.encodeToJsonElement(alertFilter))
        }.toString())
    suspend fun favorites(values: List<String>): Profile = request(HttpMethod.Post, "/me/lms/favorites",
        buildJsonObject { put("favorite_courses", JsonArray(values.map(::JsonPrimitive))) }.toString())
    suspend fun taskDone(id: Int, done: Boolean) {
        // This endpoint intentionally returns 204, not JSON.
        val response = client.post("${store.serverUrl}/api/me/lms/tasks/$id/done") {
            store.token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("is_done", done) }.toString())
        }
        if (!response.status.isSuccess()) throw ApiException(response.status.value, "완료 상태를 저장하지 못했습니다.")
    }
    suspend fun accounts(): AccountPage = request(HttpMethod.Get, "/me/llm/accounts")
    suspend fun deleteTask(id: Int) {
        val response = client.delete("${store.serverUrl}/api/me/lms/tasks/$id") {
            store.token?.let { bearerAuth(it) }
        }
        if (!response.status.isSuccess()) throw ApiException(response.status.value, "LMS 항목을 삭제하지 못했습니다.")
    }
    suspend fun chatModels(): ChatModels = request(HttpMethod.Get, "/chat/models")
    suspend fun chatModelControls(source: String): ChatModelControls =
        request(HttpMethod.Get, "/chat/model-controls", query = mapOf("source" to source))
    suspend fun accountModels(id: String): ModelPage = request(HttpMethod.Get, "/me/llm/accounts/${id.encodeURLPathPart()}/models")
    suspend fun selectModel(id: String, model: String): LlmAccount = request(HttpMethod.Put,
        "/me/llm/accounts/${id.encodeURLPathPart()}/selection", buildJsonObject { put("model", model) }.toString())
    suspend fun addKey(provider: String, key: String): LlmAccount {
        require(provider in listOf("openai", "google"))
        return request(HttpMethod.Post, "/me/llm/$provider-key", buildJsonObject { put("api_key", key.trim()) }.toString())
    }
    suspend fun removeAccount(id: String) { request<JsonObject>(HttpMethod.Delete, "/me/llm/accounts/${id.encodeURLPathPart()}") }
    suspend fun startCodex(): CodexLogin = request(HttpMethod.Post, "/me/llm/codex/login")
    suspend fun pollCodex(id: String): CodexStatus = request(HttpMethod.Get, "/me/llm/codex/login/${id.encodeURLPathPart()}")
    suspend fun chat(
        question: String, conversationId: String, revision: Int, requestId: String, source: String, reasoningEffort: String? = null,
        onOutput: (ChatOutput) -> Unit = {},
    ): ChatResponse {
        require(source in listOf("school", "personal"))
        require(question.isNotBlank() && question.length <= MAX_CHAT_QUESTION_LENGTH)
        // A turn includes several model requests and retrieval, so it may exceed
        // one model call's 180-second limit. Other API requests keep their defaults.
        return client.preparePost("${store.serverUrl}/api/chat/stream") {
            parameter("live", true)
            parameter("timeline", true)
            contentType(ContentType.Application.Json)
            accept(ContentType.Text.EventStream)
            store.token?.let { bearerAuth(it) }
            timeout { requestTimeoutMillis = 600000; socketTimeoutMillis = 600000 }
            setBody(json.encodeToString(ChatTurnRequest(question, source, conversationId, revision, requestId, reasoningEffort)))
        }.execute { response ->
            if (!response.status.isSuccess()) throw requestError(response.status.value, response.bodyAsText())
            val channel = response.bodyAsChannel()
            val data = StringBuilder()
            val draft = StringBuilder()
            val summary = StringBuilder()
            var tools = emptyMap<String, ChatToolActivity>()
            var stage = ChatOutput().stage
            var stageStatus: String? = null
            var contextUsage: ChatContextUsage? = null
            var awaitingTool = false
            var previousDraft = ""
            var timeline: LiveChatTimeline? = null
            fun publish() = onOutput(ChatOutput(stage, draft.toString(), ChatActivity(tools.values.toList(), summary.toString()),
                timeline, stageStatus, contextUsage))
            var event = ""
            var final: ChatResponse? = null
            val interrupted = "답변 연결이 중단됐습니다. 저장된 대화를 확인해주세요."
            while (true) {
                val line = channel.readUTF8Line() ?: break
                when {
                    line.startsWith("event:") -> event = line.substringAfter(':').trim()
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substringAfter(':').removePrefix(" "))
                    }
                    line.isEmpty() -> {
                        when (event) {
                            "context_usage" -> {
                                contextUsage = json.decodeFromString<ChatContextUsage>(data.toString())
                                publish()
                            }
                            "timeline" -> {
                                val update = json.parseToJsonElement(data.toString()).jsonObject
                                val current = timeline ?: LiveChatTimeline()
                                timeline = when (update["op"]?.jsonPrimitive?.contentOrNull) {
                                    "delta" -> {
                                        val id = update["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        val text = update["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        if (id.isEmpty() || text.isEmpty()) current else
                                            current.copy(drafts = current.drafts + (id to (current.drafts[id].orEmpty() + text)))
                                    }
                                    "item" -> {
                                        val item = json.decodeFromJsonElement<ChatTimelineEvent>(update.getValue("item"))
                                        if (item.seq <= (current.events.lastOrNull()?.seq ?: 0)) current else
                                            current.copy(events = current.events + item, drafts = current.drafts - item.id)
                                    }
                                    "clear_drafts" -> current.copy(drafts = emptyMap())
                                    else -> current
                                }
                                publish()
                            }
                            "step" -> {
                                val item = json.parseToJsonElement(data.toString()).jsonObject
                                stageStatus = item["status"]?.jsonPrimitive?.contentOrNull
                                stage = item["label"]?.jsonPrimitive?.contentOrNull ?: stage
                                val reset = item["reset"]?.jsonPrimitive?.booleanOrNull == true
                                when (stageStatus) {
                                    "executing_tool" -> if (reset) awaitingTool = true
                                    "streaming" -> {
                                        if (reset || awaitingTool) draft.clear()
                                        awaitingTool = false
                                        previousDraft = ""
                                    }
                                    else -> if (reset) {
                                        previousDraft = draft.toString()
                                        draft.clear()
                                    }
                                }
                                publish()
                            }
                            "draft", "token" -> {
                                if (awaitingTool) draft.clear()
                                awaitingTool = false
                                previousDraft = ""
                                val item = json.parseToJsonElement(data.toString()).jsonObject
                                draft.append(item["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                                publish()
                            }
                            "tool" -> {
                                val tool = json.decodeFromString<ChatToolActivity>(data.toString())
                                val previous = tools[tool.id]
                                val before = if (previous == null && tool.status == "running") {
                                    val text = tool.text_before.ifBlank { draft.toString().ifBlank { previousDraft } }
                                    draft.clear()
                                    awaitingTool = false
                                    previousDraft = ""
                                    text.trim()
                                } else previous?.text_before ?: tool.text_before
                                tools = tools + (tool.id to tool.copy(text_before = before))
                                publish()
                            }
                            "reasoning_summary" -> {
                                val item = json.parseToJsonElement(data.toString()).jsonObject
                                val text = item["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                if (text.isNotEmpty()) {
                                    if (item["new_block"]?.jsonPrimitive?.booleanOrNull == true && summary.isNotEmpty())
                                        summary.append("\n\n")
                                    summary.append(text)
                                    publish()
                                }
                            }
                            "answer" -> final = json.decodeFromString<ChatResponse>(data.toString())
                            "error" -> {
                                val item = json.parseToJsonElement(data.toString()).jsonObject
                                val status = item["status"]?.jsonPrimitive?.intOrNull ?: 502
                                throw requestError(status, data.toString())
                            }
                            "done" -> return@execute final ?: throw ApiException(502, interrupted)
                        }
                        event = ""
                        data.clear()
                    }
                }
            }
            throw ApiException(502, interrupted)
        }
    }
    suspend fun counselingOptions(advisor: CounselingAdvisor?, mode: String): CounselingOptions =
        request(HttpMethod.Get, "/me/counseling/options", query = mapOf(
            "advisor" to advisor?.name, "advisor_department" to advisor?.department, "mode" to mode),
            timeoutMillis = 180000)

    suspend fun counselingHistory(): CounselingRequests = request(HttpMethod.Get, "/me/counseling/requests")

    suspend fun submitCounseling(application: CounselingApplication): CounselingReceipt =
        request(HttpMethod.Post, "/me/counseling/requests", body = json.encodeToString(application), timeoutMillis = 180000)

    suspend fun confirmCounseling(id: String): CounselingReceipt =
        request(HttpMethod.Post, "/me/counseling/requests/${id.encodeURLPathPart()}/confirm", timeoutMillis = 180000)

    suspend fun conversations(cursor: String? = null): ConversationPage = request(HttpMethod.Get, "/me/conversations", query = mapOf("cursor" to cursor))
    suspend fun conversation(
        id: String,
        tail: Int? = null,
        beforeIndex: Int? = null,
        limit: Int? = null,
    ): Conversation = request(
        HttpMethod.Get,
        "/me/conversations/${id.encodeURLPathPart()}",
        query = mapOf(
            "tail" to tail?.toString(),
            "before_index" to beforeIndex?.toString(),
            "limit" to limit?.toString(),
        ),
    )
    suspend fun saveConversation(id: String, title: String, source: String, messages: List<ChatMessage>, revision: Int?): Conversation {
        val textMessages = messages.map { ChatMessage(it.role, it.content) }
        return if (revision == null) request(HttpMethod.Post, "/me/conversations", json.encodeToString(ConversationCreate(id, title, source, textMessages)))
        else request(HttpMethod.Put, "/me/conversations/${id.encodeURLPathPart()}", json.encodeToString(ConversationUpdate(title, source, textMessages, revision)))
    }
    suspend fun deleteConversation(id: String, revision: Int) {
        val response = client.delete("${store.serverUrl}/api/me/conversations/${id.encodeURLPathPart()}") {
            store.token?.let { bearerAuth(it) }; parameter("revision", revision)
        }
        if (!response.status.isSuccess()) throw ApiException(response.status.value,
            if (response.status.value == 409) "다른 기기에서 기록이 변경됐습니다. 목록을 새로 불러와주세요." else "대화 기록을 삭제하지 못했습니다.")
    }
    suspend fun sync(kind: String, studentId: String, password: String?, onStep: (String) -> Unit) {
        require(kind in listOf("portal", "lms"))
        val body = buildJsonObject {
            put("student_id", studentId)
            if (!password.isNullOrEmpty()) put("password", password)
        }.toString()
        val job = request<SyncStart>(HttpMethod.Post, "/$kind/sync/start", body)
        repeat(120) {
            val result = request<SyncStatus>(HttpMethod.Get, "/$kind/sync/${job.job_id.encodeURLPathPart()}")
            when (result.status) {
                "done" -> {
                    val payload = result.result as? JsonObject
                    if (payload?.get("success") == JsonPrimitive(false) || payload?.get("ok") == JsonPrimitive(false)) {
                        throw ApiException(409, payload["message"]?.jsonPrimitive?.content ?: "동기화에 실패했습니다.")
                    }
                    return
                }
                "failed" -> throw ApiException(409, result.detail ?: "동기화에 실패했습니다.")
                else -> onStep(result.step ?: "동기화 대기 중…")
            }
            delay(2000)
        }
        throw ApiException(408, "동기화 시간이 초과되었습니다. 잠시 후 새로고침해주세요.")
    }
}

fun Throwable.userMessage(): String = when (this) {
    is CancellationException -> throw this
    is ApiException, is IllegalArgumentException -> message ?: "요청에 실패했습니다."
    else -> "서버에 연결하지 못했습니다. 주소와 네트워크를 확인해주세요."
}
