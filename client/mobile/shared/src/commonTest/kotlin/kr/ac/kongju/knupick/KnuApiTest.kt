package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.*
import kr.ac.kongju.knupick.ui.ChatTimelineRow
import kr.ac.kongju.knupick.ui.chatTimelineRows
import kotlin.test.*

class KnuApiTest {
    @Test fun counselingMenuLoadsOptionsAndVerifiesAnExistingReceipt() = runTest {
        val requests = mutableListOf<String>()
        val root = "/api/me/counseling"
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            assertEquals("Bearer student-token", request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "$root/options" -> {
                    assertEquals("김상담", request.url.parameters["advisor"])
                    assertEquals("전자공학과", request.url.parameters["advisor_department"])
                    assertEquals("visit", request.url.parameters["mode"])
                    respond("""{"success":true,"topics":["학업"],"slots":[{"date":"2026-12-02","time":"10:00 ~ 10:30"}]}""",
                        headers = jsonHeaders)
                }
                "$root/requests" -> if (request.method == HttpMethod.Post) {
                    val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals("전자공학과", body["advisor_department"]?.jsonPrimitive?.content)
                    assertEquals("2026-12-02", body["date"]?.jsonPrimitive?.content)
                    respond("""{"status":"verification_required"}""", headers = jsonHeaders)
                } else {
                    respond("""{"items":[{"confirmation_id":"receipt-id","status":"verification_required","advisor":"김상담","mode":"visit","title":"학업 상담"}]}""",
                        headers = jsonHeaders)
                }
                "$root/requests/receipt-id/confirm" -> respond("""{"status":"submitted"}""", headers = jsonHeaders)
                else -> error("Unexpected request ${request.url.encodedPath}")
            }
        }) { install(HttpTimeout) }
        try {
            val api = KnuApi(client, MemorySessionStore().apply { token = "student-token" })
            val advisor = CounselingAdvisor("김상담", "전자공학과")
            val options = api.counselingOptions(advisor, "visit")
            val slot = options.slots.single()
            val application = CounselingApplication(advisor.name, "visit", "학업 상담", "수강 계획을 상담합니다.",
                options.topics, slot.date, slot.time, advisor.department)
            assertEquals("verification_required", api.submitCounseling(application).status)
            val receipt = api.counselingHistory().items.single()
            assertEquals("submitted", api.confirmCounseling(receipt.confirmation_id).status)
            assertEquals(listOf("GET $root/options", "POST $root/requests", "GET $root/requests",
                "POST $root/requests/receipt-id/confirm"), requests)
        } finally { client.close() }
    }

    @Test fun deviceUploadRetriesOnlyWhenAnOlderServerRejectsTheTodoField() = runTest {
        val requests = mutableListOf<JsonObject>()
        var healthChecks = 0
        var upgraded = false
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/api/health") {
                healthChecks++
                return@MockEngine respond(if (upgraded) """{"status":"ok","device_portal_todo":true}"""
                    else """{"status":"ok"}""", headers = headers)
            }
            assertEquals("/api/me/portal/device-data", request.url.encodedPath)
            requests += Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            if (requests.size == 1) respond(
                """{"detail":[{"type":"extra_forbidden","loc":["body","todo_items"]}]}""",
                HttpStatusCode.UnprocessableEntity, headers,
            ) else respond("""{"student_id":"20260001"}""", headers = headers)
        })
        try {
            val value = DevicePortalData("20260001", "시험", "컴퓨터공학과", 1, synced_at = 1,
                lms = DeviceLmsData(emptyList(), emptyList()))
            val api = KnuApi(client, MemorySessionStore())
            assertEquals(value.student_id, api.saveDevicePortal(value)?.student_id)
            assertEquals(JsonArray(emptyList()), requests.first()["todo_items"])
            assertEquals(requests.first() - "todo_items", requests.last())
            assertEquals(2, requests.size)
            assertNull(api.saveDevicePortal(value.copy(synced_at = 2)))
            assertEquals(2, requests.size)
            assertEquals(1, healthChecks)
            upgraded = true
            assertNotNull(api.saveDevicePortal(value.copy(synced_at = 3)))
            assertEquals(3, requests.size)
            assertEquals(JsonArray(emptyList()), requests.last()["todo_items"])
            assertNull(api.saveDevicePortal(value.copy(synced_at = 4)))
            assertEquals(3, requests.size)
            assertEquals(2, healthChecks)
        } finally { client.close() }
    }

    @Test fun homeUsesETagToSkipAnUnchangedCandidatePayload() = runTest {
        var requests = 0
        val client = HttpClient(MockEngine { request ->
            requests++
            assertEquals("Bearer student-token", request.headers[HttpHeaders.Authorization])
            assertEquals("/api/me/home", request.url.encodedPath)
            if (request.headers[HttpHeaders.IfNoneMatch] == "\"home-revision\"") {
                respond("", HttpStatusCode.NotModified, headers = headersOf(HttpHeaders.ETag to listOf("\"home-revision\"")))
            } else {
                respond("""{"candidates":[{"title":"새 공지","url":"https://school/notice"}],"deadlines":[]}""",
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.ETag to listOf("\"home-revision\""),
                    ))
            }
        })
        try {
            val api = KnuApi(client, MemorySessionStore().apply { token = "student-token" })
            val initial = api.homeIfChanged()
            assertEquals("새 공지", initial.data?.candidates?.single()?.title)
            val unchanged = api.homeIfChanged(initial.eTag)
            assertNull(unchanged.data)
            assertEquals("\"home-revision\"", unchanged.eTag)
            assertEquals(2, requests)
        } finally { client.close() }
    }

    @Test fun noticesRequestTenFromTheSelectedPageWithServerFilters() = runTest {
        val client = HttpClient(MockEngine { request ->
            assertEquals("/api/notices", request.url.encodedPath)
            assertEquals("10", request.url.parameters["limit"])
            assertEquals("6", request.url.parameters["page"])
            assertNull(request.url.parameters["cursor"])
            assertEquals("장학금", request.url.parameters["q"])
            assertEquals("historical", request.url.parameters["time_scope"])
            assertEquals(listOf("장학"), request.url.parameters.getAll("categories"))
            respond("""{"notices":[],"page":6,"total_pages":7}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val api = KnuApi(client, MemorySessionStore())
            val result = api.notices(NoticeFilters(query = "장학금", categories = listOf("장학"), timeScope = "historical"), page = 6)
            assertEquals(6, result.page)
            assertEquals(7, result.total_pages)
        } finally { client.close() }
    }

    @Test fun noticePageWindowMovesByOneOnNextAndPreservesVisibleNumbersOnDirectSelection() {
        assertEquals(1..5, noticePageWindow(3, 1, 12))
        assertEquals(2..6, noticePageWindow(6, 1, 12))
        assertEquals(3..7, noticePageWindow(7, 2, 12))
        assertEquals(2..6, noticePageWindow(2, 3, 12))
        assertEquals(1..2, noticePageWindow(2, 8, 2))
        assertTrue(noticePageWindow(1, 1, 0).isEmpty())
    }

    @Test fun universityLifeUsesDedicatedCatalogAndYearDetailInsteadOfNoticesOrAdmin() = runTest {
        val paths = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            assertEquals("Bearer student-token", request.headers[HttpHeaders.Authorization])
            val body = if (request.url.encodedPath == "/api/university-life") {
                assertEquals("curriculum", request.url.parameters["document_type"])
                assertEquals("컴퓨터공학과", request.url.parameters["department"])
                """{"groups":[{"key":"cse","title":"교과과정표","documents":[{"content_id":26,"title":"2026","url":"https://school/26","year_label":"2026학년도"},{"content_id":25,"title":"2025","url":"https://school/25"}]}],"departments":["컴퓨터공학과"]}"""
            } else {
                assertEquals("/api/university-life/25", request.url.encodedPath)
                """{"content_id":25,"title":"2025","url":"https://school/25","original_url":"https://school/pdf","html":"<table><tr><td>원문</td></tr></table>","text":"원문"}"""
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val api = KnuApi(client, MemorySessionStore().apply { token = "student-token" })
            val page = api.universityLife("curriculum", "컴퓨터공학과")
            assertEquals(listOf(26, 25), page.groups.single().documents.map { it.content_id })
            assertEquals("2026학년도", page.groups.single().documents.first().year_label)
            assertTrue(api.universityDocument(25).html.startsWith("<table>"))
            assertEquals(listOf("/api/university-life", "/api/university-life/25"), paths)
            assertFailsWith<IllegalArgumentException> { api.universityLife("notice") }
        } finally { client.close() }
    }

    @Test fun toolBackedChatCanOutlastOneModelCallWithoutExtendingHealthTimeout() = runTest {
        val client = HttpClient(MockEngine { request ->
            val config = request.getCapabilityOrNull(HttpTimeoutCapability)!!
            assertEquals(15000L, config.connectTimeoutMillis)
            if (request.url.encodedPath == "/api/chat/stream") {
                assertEquals(600000L, config.requestTimeoutMillis)
                assertEquals(600000L, config.socketTimeoutMillis)
                respond("event: answer\ndata: {\"answer\":\"답변\"}\n\nevent: done\ndata: {}\n\n",
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                assertEquals(180000L, config.requestTimeoutMillis)
                assertEquals(180000L, config.socketTimeoutMillis)
                respond("""{"status":"ok","min_app_version":"1.0.0"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }) {
            install(HttpTimeout) { requestTimeoutMillis = 180000; socketTimeoutMillis = 180000; connectTimeoutMillis = 15000 }
        }
        try {
            val api = KnuApi(client, MemorySessionStore())
            api.chat("공지 사진 보여줘", "conversation-id", 0, "request-id", "school")
            api.health()
        } finally { client.close() }
    }

    @Test fun noticeImageFetchUsesOnlyCanonicalPathWithoutStudentBearer() = runTest {
        val client=HttpClient(MockEngine { request ->
            assertEquals("/api/notice-assets/42/content",request.url.encodedPath)
            assertNull(request.headers[HttpHeaders.Authorization])
            respond(byteArrayOf(1,2,3),headers=headersOf(HttpHeaders.ContentType,"image/png"))
        })
        try {
            val api=KnuApi(client,MemorySessionStore("https://knu.example.com").apply { token="student-secret" })
            assertContentEquals(byteArrayOf(1,2,3),api.noticeImage("42"))
            assertFailsWith<IllegalArgumentException> { api.noticeImage("../account") }
        } finally { client.close() }
    }
    @Test fun localNetworkPermissionClassificationIsSeparateFromCleartextPolicy() {
        for (host in listOf("10.0.2.2", "192.168.0.10", "172.16.1.1", "169.254.1.2", "localhost", "KNU.local.", "[::1]", "fd00::1", "fe80::1")) {
            assertTrue(isLocalNetworkHost(host), host)
        }
        for (host in listOf("knu.example.com", "8.8.8.8", "172.15.1.1", "172.32.1.1", "10.0.2.999", "2001:4860:4860::8888")) {
            assertFalse(isLocalNetworkHost(host), host)
        }
        assertFailsWith<IllegalArgumentException> { normalizeServerUrl("http://knu.local", true) }
    }

    @Test fun healthDoesNotSendStudentCredentialsOrBearer() = runTest {
        val client = HttpClient(MockEngine { request ->
            assertEquals("/api/health", request.url.encodedPath)
            assertEquals(HttpMethod.Get, request.method)
            assertNull(request.headers[HttpHeaders.Authorization])
            respond("""{"status":"ok","min_app_version":"1.0.0"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try { KnuApi(client, MemorySessionStore().apply { token = "must-not-be-sent" }).health() }
        finally { client.close() }
    }

    @Test fun urlsRequireHttpsExceptDebugPrivateAddresses() {
        assertEquals("https://knu.example.com", normalizeServerUrl("https://knu.example.com/api/", false))
        assertEquals("http://10.0.2.2:8000", normalizeServerUrl("http://10.0.2.2:8000", true))
        assertEquals("http://192.168.0.10:8000", normalizeServerUrl("http://192.168.0.10:8000", true))
        for (url in listOf("http://knu.example.com", "http://8.8.8.8", "https://user:password@example.com", "https://example.com/private", "https://example.com?token=secret", "file:///tmp/test")) {
            assertFailsWith<IllegalArgumentException> { normalizeServerUrl(url, true) }
        }
        assertFailsWith<IllegalArgumentException> { normalizeServerUrl("http://10.0.2.2:8000", false) }
    }

    @Test fun chatSendsOnlyServerIdentityRevisionAndQuestionNotFixedCountHistory() = runTest {
        val store=MemorySessionStore("https://knu.example.com").apply { token="student-token" }
        val client=HttpClient(MockEngine { request ->
            assertEquals("Bearer student-token", request.headers[HttpHeaders.Authorization])
            assertEquals("/api/chat/stream", request.url.encodedPath)
            assertEquals("true", request.url.parameters["live"])
            val body=Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertFalse("history" in body)
            assertEquals("conversation-id",body["conversation_id"]?.jsonPrimitive?.content)
            assertEquals(42,body["revision"]?.jsonPrimitive?.int)
            assertEquals("school",body["source"]?.jsonPrimitive?.content)
            respond("event: answer\ndata: {\"answer\":\"앞의 맥락을 참고한 답변\",\"unknown\":\"ignored\"}\n\nevent: done\ndata: {}\n\n",
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        val api=KnuApi(client,store)
        assertEquals("앞의 맥락을 참고한 답변",api.chat("앞에서 한 말 계속", "conversation-id",42,"request-id","school").answer)
        client.close()
    }

    @Test fun loginDoesNotSendOldServersBearerAndTaskDoneHandles204() = runTest {
        val store=MemorySessionStore("https://knu.example.com").apply { token="old-token" }
        val client=HttpClient(MockEngine { request ->
            if(request.url.encodedPath.endsWith("portal-login")) {
                assertNull(request.headers[HttpHeaders.Authorization])
                respond("""{"access_token":"new-token"}""",headers=headersOf(HttpHeaders.ContentType,"application/json"))
            } else respond("",HttpStatusCode.NoContent)
        })
        val api=KnuApi(client,store)
        assertEquals("new-token",api.login("20260001","test-only"))
        api.taskDone(1,true)
        client.close()
    }

    @Test fun revisionConflictIsNotReportedAsSuccessfulDelete() = runTest {
        val client=HttpClient(MockEngine { request ->
            assertEquals("7",request.url.parameters["revision"])
            respond("""{"detail":"다른 기기에서 변경"}""",HttpStatusCode.Conflict)
        })
        val error=assertFailsWith<ApiException> { KnuApi(client,MemorySessionStore()).deleteConversation("id",7) }
        assertEquals(409,error.status)
        client.close()
    }

    @Test fun lmsDeletionHandles204WithoutParsingJson() = runTest {
        val client=HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals("/api/me/lms/tasks/12",request.url.encodedPath)
            assertEquals("Bearer test",request.headers[HttpHeaders.Authorization])
            respond("",HttpStatusCode.NoContent)
        })
        try { KnuApi(client,MemorySessionStore().apply { token="test" }).deleteTask(12) }
        finally { client.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun serverTranscriptRefreshAndLostReplyRecoveryPreserveOriginals() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val json=Json { encodeDefaults=true }
        var saved=Conversation("conversation-id","서버 대화","personal",7,"2026-10-07","2026-10-07",
            List(20) { ChatMessage(if(it%2==0) "user" else "assistant","원본 $it") })
        val client=HttpClient(MockEngine { request ->
            val path=request.url.encodedPath
            val text=when(path) {
                "/api/me/conversations/conversation-id" -> json.encodeToString(saved)
                "/api/me/conversations" -> json.encodeToString(ConversationPage(listOf(saved.summary())))
                "/api/chat/stream" -> {
                    val body=Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertFalse("history" in body)
                    assertEquals(8,body["revision"]!!.jsonPrimitive.int)
                    assertEquals("이어서",body["question"]!!.jsonPrimitive.content)
                    saved=saved.copy(revision=9,messages=saved.messages + listOf(ChatMessage("user","이어서"),ChatMessage("assistant","저장된 답변")))
                    return@MockEngine respond("""{"detail":"connection lost after commit"}""",HttpStatusCode.ServiceUnavailable)
                }
                else -> "{}"
            }
            respond(text,headers=headersOf(HttpHeaders.ContentType,"application/json"))
        })
        val controller=AppController(KnuApi(client,MemorySessionStore().apply { token="test" }),true)
        try {
            controller.state.first { !it.busy }
            controller.openConversation(saved.summary()); controller.state.first { !it.busy }
            assertEquals(20,controller.state.value.messages.size)
            saved=saved.copy(revision=8,messages=saved.messages + listOf(ChatMessage("user","다른 기기"),ChatMessage("assistant","변경된 기록")))
            controller.loadHistory(); controller.state.first { !it.busy }
            assertEquals(8,controller.state.value.conversationRevision)
            assertEquals("변경된 기록",controller.state.value.messages.last().content)
            controller.ask("이어서"); controller.state.first { !it.busy }
            assertEquals(24,controller.state.value.messages.size)
            assertEquals("원본 0",controller.state.value.messages.first().content)
            assertEquals(9,controller.state.value.conversationRevision)
            assertNull(controller.state.value.error)
            assertTrue(controller.state.value.message!!.contains("복원"))
            assertFalse(controller.state.value.unsavedHistory)
        } finally { controller.close(); Dispatchers.resetMain() }
    }

    @Test fun chatKeepsTextBeforeEachToolAndDoesNotResetItOnCompletion() = runTest {
        val updates = mutableListOf<ChatOutput>()
        val client = HttpClient(MockEngine {
            respond(
                """event: draft
data: {"text":"초안"}

: keepalive

event: step
data: {"label":"자료 확인 중","reset":true}

event: tool
data: {"id":"search","label":"학교 자료 검색","status":"running"}

event: tool
data: {"id":"search","label":"학교 자료 검색","status":"completed"}

event: reasoning_summary
data: {"text":"학교 자료를 확인함","new_block":true}

event: draft
data: {"text":"서울"}

event: step
data: {"label":"원문 확인 중","status":"executing_tool","reset":true}

event: tool
data: {"id":"read","label":"원문 읽기","status":"running","text_before":"서울"}

event: draft
data: {"text":"서울입니다"}

event: tool
data: {"id":"read","label":"원문 읽기","status":"completed"}

event: answer
data: {"answer":"서울입니다."}

event: done
data: {}

""".replace("\n", "\r\n"),
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        })
        try {
            val result = KnuApi(client, MemorySessionStore()).chat("장소?", "id", 0, "turn", "school") { updates += it }
            assertEquals(listOf("초안", "", "", "", "", "서울", "서울", "", "서울입니다", "서울입니다"), updates.map { it.text })
            assertEquals("자료 확인 중", updates[1].stage)
            assertEquals("running", updates[2].activity.tools.single().status)
            assertEquals(listOf("초안", "서울"), updates.last().activity.tools.map { it.text_before })
            assertEquals(listOf("search", "read"), updates.last().activity.tools.map { it.id })
            assertTrue(updates.last().activity.tools.all { it.status == "completed" })
            assertEquals("학교 자료를 확인함", updates.last().activity.reasoningSummary)
            assertEquals("서울입니다.", result.answer)
        } finally { client.close() }
    }

    @Test fun timelineKeepsInterimTextAndFoldsOnlyAdjacentSettledTools() = runTest {
        val updates = mutableListOf<ChatOutput>()
        val client = HttpClient(MockEngine { request ->
            assertEquals("true", request.url.parameters["timeline"])
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertEquals("high", body["reasoning_effort"]?.jsonPrimitive?.content)
            respond("""event: timeline
data: {"op":"delta","id":"preface","text":"과제부터 확인"}

event: timeline
data: {"op":"item","item":{"seq":1,"type":"text","id":"preface","phase":"commentary","text":"과제부터 확인합니다."}}

event: timeline
data: {"op":"item","item":{"seq":2,"type":"tool_started","id":"tasks","label":"과제 조회"}}

event: timeline
data: {"op":"item","item":{"seq":3,"type":"tool_finished","id":"tasks","status":"completed"}}

event: step
data: {"label":"생각중","status":"streaming"}

event: timeline
data: {"op":"item","item":{"seq":4,"type":"text","id":"middle","phase":"partial_answer","text":"이어서 원문을 확인합니다."}}

event: timeline
data: {"op":"item","item":{"seq":5,"type":"tool_started","id":"notice","label":"공지 조회"}}

event: timeline
data: {"op":"item","item":{"seq":6,"type":"tool_finished","id":"notice","status":"failed"}}

event: timeline
data: {"op":"item","item":{"seq":7,"type":"tool_started","id":"read","label":"원문 조회"}}

event: timeline
data: {"op":"item","item":{"seq":8,"type":"tool_finished","id":"read","status":"completed"}}

event: context_usage
data: {"provider":"openai-codex","model":"gpt-6-luna","window":128000,"input_tokens":7420,"estimated":true}

event: timeline
data: {"op":"delta","id":"final","text":"최종 답변"}

event: answer
data: {"answer":"최종 답변입니다."}

event: done
data: {}

""", headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        try {
            val result = KnuApi(client, MemorySessionStore()).chat("정보를 알려줘", "id", 0, "turn", "personal", "high") { updates += it }
            assertEquals("과제부터 확인", updates.first().timeline?.drafts?.get("preface"))
            assertTrue(updates[1].timeline?.drafts.orEmpty().isEmpty())
            assertTrue(updates.any { it.stage == "생각중" && it.stageStatus == "streaming" &&
                it.timeline?.events?.lastOrNull()?.type == "tool_finished" })
            val live = requireNotNull(updates.last().timeline)
            val rows = chatTimelineRows(live.events, ChatActivity(), live.drafts, foldCompleted = false)
            assertEquals(listOf("preface", "tasks", "middle", "notice", "read", "final"), rows.map { it.id })
            val saved = chatTimelineRows(live.events + ChatTimelineEvent(9, "final_answer", "final"), ChatActivity(), foldCompleted = true)
            assertEquals(listOf("preface", "tasks", "middle", "notice"), saved.map { it.id })
            val folded = assertIs<ChatTimelineRow.Activity>(saved.last()).value.tools
            assertEquals(listOf("notice", "read"), folded.map { it.id })
            assertEquals(listOf("failed", "completed"), folded.map { it.status })
            assertEquals(7420, updates.last().contextUsage?.input_tokens)
            assertTrue(updates.last().contextUsage?.estimated == true)
            assertEquals("최종 답변입니다.", result.answer)
        } finally { client.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun schoolModelRefreshReadsNewSettingsWithoutSwitchingTheSelectedSource() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var model = SchoolModel(available = true, model = "initial-model")
        var fail = false
        val failureServed = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = Dispatchers.Main
            addHandler { request ->
                if (request.url.encodedPath == "/api/chat/models" && fail) {
                    failureServed.complete(Unit)
                    respond("""{"detail":"temporary failure"}""", HttpStatusCode.ServiceUnavailable)
                } else {
                    val body = if (request.url.encodedPath == "/api/chat/models") {
                        Json.encodeToString(ChatModels(school = model))
                    } else "{}"
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }))
        val controller = AppController(KnuApi(client, MemorySessionStore().apply { token = "test" }), true)
        try {
            controller.state.first { !it.busy }
            assertEquals("initial-model", controller.state.value.school.model)
            controller.chatSource("personal")
            model = SchoolModel(available = true, model = "new-model")
            controller.refreshSchoolModel()
            controller.state.first { it.school == model }
            assertEquals(model, controller.state.value.school)
            assertEquals("personal", controller.state.value.chatSource)

            fail = true
            controller.refreshSchoolModel()
            failureServed.await()
            runCurrent()
            assertEquals("new-model", controller.state.value.school.model)
            assertNull(controller.state.value.error)
            assertFalse(controller.state.value.busy)

            fail = false
            model = SchoolModel()
            controller.refreshSchoolModel()
            controller.state.first { it.school == model }
            assertFalse(controller.state.value.school.available)
        } finally {
            controller.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun personalModelRefreshReplacesTheCatalogAndKeepsTheLastSuccessDuringFailures() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val account = LlmAccount("test-account", "openai-codex", "Codex", "removed", active = true)
        var catalog = ModelPage(listOf("removed", "shared"))
        var paused: CompletableDeferred<Unit>? = null
        var fail = false
        val pending = CompletableDeferred<Unit>()
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = Dispatchers.Main
            addHandler { request ->
                when (request.url.encodedPath) {
                    "/api/me/llm/accounts" -> respond(Json.encodeToString(AccountPage(listOf(account))), headers = headers)
                    "/api/me/llm/accounts/${account.id}/models" -> {
                        paused?.let { release -> pending.complete(Unit); release.await() }
                        if (fail) respond("""{"detail":"temporary failure"}""", HttpStatusCode.ServiceUnavailable, headers)
                        else respond(Json.encodeToString(catalog), headers = headers)
                    }
                    else -> respond("{}", headers = headers)
                }
            }
        }))
        val controller = AppController(KnuApi(client, MemorySessionStore().apply { token = "test" }), true)
        try {
            controller.state.first { it.accounts == listOf(account) && !it.busy }
            controller.refreshChatModelList(account.id)
            assertEquals(listOf("removed", "shared"), controller.state.value.models[account.id])

            val release = CompletableDeferred<Unit>()
            paused = release
            catalog = ModelPage(listOf("shared", "added"))
            val update = async { controller.refreshChatModelList(account.id) }
            pending.await()
            assertEquals(listOf("removed", "shared"), controller.state.value.models[account.id])
            assertFalse(controller.state.value.busy)
            release.complete(Unit)
            update.await()
            paused = null
            assertEquals(listOf("shared", "added"), controller.state.value.models[account.id])
            assertEquals(account, controller.state.value.accounts.single())

            fail = true
            assertEquals(503, assertFailsWith<ApiException> { controller.refreshChatModelList(account.id) }.status)
            assertEquals(listOf("shared", "added"), controller.state.value.models[account.id])
            fail = false
            catalog = ModelPage()
            controller.refreshChatModelList(account.id)
            assertEquals(emptyList(), controller.state.value.models[account.id])
        } finally {
            controller.close()
            client.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun academicParsersPreserveDaysRoomsAndNestedCredits() {
        val lessons=parseTimetable(Json.parseToJsonElement("""[{"rows":[["교시","월요일","화요일"],["1교시 주간: (09:00~09:50)","확률통계(03 김영부) 9공710",""]]}]"""))
        assertEquals(1,lessons.size)
        assertEquals("월",lessons.single().day)
        assertEquals("9공710",lessons.single().room)
        assertEquals("09:00~09:50",lessons.single().time)
        assertTrue(parseTimetable(null).isEmpty())
        val credits=parseCredits(Json.parseToJsonElement("""{"졸업":{"전공":{"기준":60,"취득":50}}}""").jsonObject)
        assertEquals("졸업 · 전공",credits.single().label)
        assertEquals("10",credits.single().deficit)
    }
}
