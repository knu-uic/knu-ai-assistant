package kr.ac.kongju.knupick

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AcademicSyncTest {
    private class Fixture(interestStore: InterestSettingsStore? = null) {
        var profile = Profile(student_id = "test-student", portal_syncing = true, sync_stage = "포털 조회")
        var timetable: JsonElement? = null
        var portal = PortalData()
        var home = HomeData()
        var university = UniversityLifePage()
        var universityDocument: UniversityDocumentDetail? = null
        var noticeOptions: NoticeFilterOptions? = NoticeFilterOptions()
        var pushedNotice: Notice? = null
        var tasks = listOf<LmsTask>()
        var courses = listOf<LmsCourse>()
        var profileStatus = HttpStatusCode.OK
        var tasksStatus = HttpStatusCode.OK
        var coursesGate: CompletableDeferred<Unit>? = null
        var remoteInterests = RemoteInterestSettings(0, emptyList())
        var interestsAvailable = true
        var interestConflicts = 0
        val requests = mutableListOf<String>()
        val json = Json { encodeDefaults = true }
        val conversation = Conversation("chat-id", "진행 중 대화", "personal", 3, "2026-11-16", "2026-11-16",
            listOf(ChatMessage("user", "작성한 질문"), ChatMessage("assistant", "기존 답변")))
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = Dispatchers.Main
            addHandler { request ->
                val path = request.url.encodedPath
                requests += path
                val text = when (path) {
                    "/api/auth/portal-login" -> json.encodeToString(TokenResponse("test-session"))
                    "/api/me" -> {
                        if (profileStatus != HttpStatusCode.OK) return@addHandler respond("{}", profileStatus)
                        json.encodeToString(profile)
                    }
                    "/api/me/home" -> json.encodeToString(home)
                    "/api/health" -> """{"status":"ok"}"""
                    "/api/me/llm/accounts" -> json.encodeToString(AccountPage())
                    "/api/university-life" -> json.encodeToString(university)
                    "/api/university-life/7" -> json.encodeToString(universityDocument)
                    "/api/notices/filter-options" -> {
                        assertNull(request.headers[HttpHeaders.Authorization])
                        val options = noticeOptions ?: return@addHandler respond("{}", HttpStatusCode.ServiceUnavailable)
                        json.encodeToString(options)
                    }
                    "/api/notices/135" -> json.encodeToString(pushedNotice)
                    "/api/me/interest-settings" -> {
                        if (request.method == HttpMethod.Put) {
                            if (!interestsAvailable) return@addHandler respond("{}", HttpStatusCode.ServiceUnavailable)
                            val body = json.parseToJsonElement((request.body as TextContent).text).jsonObject
                            if (body.getValue("revision").jsonPrimitive.long != remoteInterests.revision) {
                                interestConflicts++
                                return@addHandler respond("{}", HttpStatusCode.Conflict)
                            }
                            remoteInterests = RemoteInterestSettings(remoteInterests.revision + 1,
                                body.getValue("keywords").jsonArray.map { it.jsonPrimitive.content },
                                body.getValue("categories").jsonArray.map { it.jsonPrimitive.content },
                                json.decodeFromJsonElement<NoticeAlertFilter>(body.getValue("alert_filter")))
                        }
                        json.encodeToString(remoteInterests)
                    }
                    "/api/me/timetable" -> json.encodeToString(TimetableResponse(timetable))
                    "/api/me/portal" -> json.encodeToString(portal)
                    "/api/me/lms/tasks" -> {
                        if (tasksStatus != HttpStatusCode.OK) return@addHandler respond("{}", tasksStatus)
                        json.encodeToString(TaskPage(tasks))
                    }
                    "/api/me/lms/courses" -> {
                        coursesGate?.await()
                        json.encodeToString(CoursePage(courses))
                    }
                    "/api/me/conversations" -> json.encodeToString(ConversationPage(listOf(conversation.summary())))
                    "/api/me/conversations/chat-id" -> json.encodeToString(conversation)
                    else -> "{}"
                }
                respond(text, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }))
        val store = MemorySessionStore("https://knu.example.test")
        val controller = AppController(KnuApi(client, store), true, interestStore = interestStore)
        fun login() { controller.setForeground(true); controller.login("test-student", "test-password") }
        fun complete() {
            profile = profile.copy(portal_syncing = false, sync_stage = null, major = "컴퓨터공학과", portal_linked = true, lms_linked = true)
            timetable = Json.parseToJsonElement("""[{"rows":[["교시","월요일"],["1교시","수업"]]}]""")
            portal = PortalData(grade_distribution = buildJsonObject { put("grades", "성적 분포") },
                cumulative_grades = buildJsonObject { put("credits", 18) },
                graduation_credits = buildJsonObject { put("taken", 60) })
            home = HomeData(candidates = listOf(HomeNotice("새 추천 공지", "https://school.example.test/notice")))
            courses = listOf(LmsCourse(7, "새 강의"))
            tasks = listOf(LmsTask(9, "assignment", "새 과제", "새 강의"))
        }
        fun calls(path: String) = requests.count { it == path }
    }

    @Test fun menuRefreshesRequestOnlyTheirOwnData() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.complete()
            f.login(); runCurrent()

            val homeRequests = f.requests.size
            f.controller.refreshHome(); runCurrent()
            assertEquals(listOf("/api/me/home"), f.requests.drop(homeRequests))

            val settingsRequests = f.requests.size
            f.controller.refreshSettings(personalModels = false); runCurrent()
            assertEquals(listOf("/api/me/interest-settings"), f.requests.drop(settingsRequests))

            val modelRequests = f.requests.size
            f.controller.refreshSettings(noticeAlerts = false); runCurrent()
            assertEquals(listOf("/api/me/llm/accounts"), f.requests.drop(modelRequests))

            val connectionRequests = f.requests.size
            f.controller.refreshServerConnection(); runCurrent()
            assertEquals(listOf("/api/health"), f.requests.drop(connectionRequests))

            val url = "https://school.example.test/curriculum"
            val doc = UniversityDocument(7, "교과과정", url)
            f.university = UniversityLifePage(listOf(UniversityGroup("cse", doc.title, "컴퓨터공학과", listOf(doc))))
            f.universityDocument = UniversityDocumentDetail(7, doc.title, url, url, "", "갱신된 교과과정")
            f.controller.universityLife(); runCurrent()
            val universityRequests = f.requests.size
            f.controller.universityLife(refreshDocumentId = 7); runCurrent()
            assertEquals(listOf("/api/university-life", "/api/university-life/7"), f.requests.drop(universityRequests))
            assertEquals(f.universityDocument, f.controller.state.value.universityDocument)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun homeRefreshesImmediatelyThenOnlyWhileTheHomeScreenIsVisible() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.complete()
            f.login(); runCurrent()
            f.home = HomeData(candidates = listOf(HomeNotice("방금 저장한 공지", "https://school.example.test/new")))

            val beforeOpen = f.calls("/api/me/home")
            f.controller.setHomeVisible(true); runCurrent()
            assertEquals(beforeOpen + 1, f.calls("/api/me/home"))
            assertEquals("방금 저장한 공지", f.controller.state.value.home.candidates.single().title)

            f.home = HomeData(candidates = listOf(HomeNotice("다음 공지", "https://school.example.test/next")))
            advanceTimeBy(20_000); runCurrent()
            assertEquals("다음 공지", f.controller.state.value.home.candidates.single().title)

            f.controller.setHomeVisible(false)
            val beforeHidden = f.calls("/api/me/home")
            advanceTimeBy(60_000); runCurrent()
            assertEquals(beforeHidden, f.calls("/api/me/home"))
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun noticeDepartmentOptionsCanReloadAfterAnInitialFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.noticeOptions = null
            f.login(); runCurrent()
            assertTrue(f.controller.state.value.noticeOptions.departments.isEmpty())

            val options = NoticeFilterOptions(noticeAlertCategories, listOf("경영학과", "소프트웨어공학과", "컴퓨터공학과"))
            f.noticeOptions = options
            f.controller.refreshNoticeFilterOptions()
            assertEquals(options, f.controller.state.value.noticeOptions)
            assertEquals(2, f.calls("/api/notices/filter-options"))
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun aNotificationOpensItsNoticeByIdWithoutSearchingTheList() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            val expected = Notice("https://school.example.test/notice/135", "관심 공지", "장학금 신청")
            f.pushedNotice = expected
            f.profile = f.profile.copy(portal_syncing = false)
            f.login(); runCurrent()
            val beforeTap = f.requests.size
            f.controller.openPushedNotice(135); runCurrent()
            assertEquals("notices", f.controller.state.value.requestedScreen)
            assertEquals(expected, f.controller.state.value.pushedNotice)
            assertEquals(listOf("/api/notices/135"), f.requests.drop(beforeTap))
            f.controller.dismissPushedNotice()
            assertNull(f.controller.state.value.pushedNoticeId)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun hidingARecommendationPersistsForTheAccountWithoutUploadingIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val storage = object : InterestSettingsStore {
            val records = mutableMapOf<String, LocalInterestSettings>()
            override fun read(scope: String) = records[scope] ?: LocalInterestSettings()
            override fun write(scope: String, settings: LocalInterestSettings) { records[scope] = settings }
        }
        val f = Fixture(storage)
        try {
            val notice = HomeNotice("장학 안내", "https://school.example.test/notice", posted_at = "2026-12-09")
            f.home = HomeData(candidates = listOf(notice))
            f.profile = f.profile.copy(portal_syncing = false, interest_settings = f.remoteInterests)
            f.login(); runCurrent()
            val requests = f.requests.toList()
            f.controller.hideRecommendedNotice(notice.url)
            assertEquals(setOf(notice.url), f.controller.state.value.hiddenRecommendedNoticeUrls)
            assertEquals(listOf(notice), f.controller.state.value.home.candidates)
            val saved = storage.records.getValue("https://knu.example.test\ntest-student")
            assertEquals(setOf(notice.url), saved.hiddenRecommendedNoticeUrls)
            assertEquals(saved.hiddenRecommendedNoticeUrls,
                saved.receive(RemoteInterestSettings(1, listOf("새 키워드"))).hiddenRecommendedNoticeUrls)
            assertEquals(requests, f.requests)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun interestEditsKeepFifteenKeywordsAndNeverUploadSixteen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val storage = object : InterestSettingsStore {
            var record = LocalInterestSettings()
            override fun read(scope: String) = record
            override fun write(scope: String, settings: LocalInterestSettings) { record = settings }
        }
        val f = Fixture(storage)
        try {
            f.profile = f.profile.copy(portal_syncing = false, interest_settings = f.remoteInterests)
            f.login(); runCurrent()
            val keywords = (1..15).map { "키워드 $it" }
            f.controller.changeInterests(keywords)
            advanceTimeBy(351); runCurrent()
            assertEquals(keywords, f.remoteInterests.keywords)
            val calls = f.calls("/api/me/interest-settings")
            f.controller.changeInterests(keywords + "열여섯 번째")
            advanceTimeBy(351); runCurrent()
            assertEquals(keywords, f.controller.state.value.interestKeywords)
            assertEquals(keywords, storage.record.keywords)
            assertEquals(calls, f.calls("/api/me/interest-settings"))
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun interestEditsPersistImmediatelyAndMergeWithWebAfterReconnect() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val storage = object : InterestSettingsStore {
            var record = LocalInterestSettings()
            override fun read(scope: String) = record
            override fun write(scope: String, settings: LocalInterestSettings) { record = settings }
        }
        val f = Fixture(storage)
        try {
            f.remoteInterests = RemoteInterestSettings(1, listOf("장학금"))
            f.profile = f.profile.copy(portal_syncing = false, interest_settings = f.remoteInterests)
            f.login(); runCurrent()
            assertEquals(listOf("장학금"), f.controller.state.value.interestKeywords)
            assertEquals(0, f.calls("/api/me/interest-settings"))

            f.interestsAvailable = false
            f.controller.changeInterests(listOf("자율주행 설계"))
            f.controller.setNoticeAlertFilters(listOf("장학"), listOf("컴퓨터공학과"), null)
            f.controller.setNoticeAlertsWithoutKeywords(true)
            assertEquals(listOf("자율주행 설계"), storage.record.keywords)
            assertEquals(listOf("장학"), storage.record.categories)
            advanceTimeBy(351); runCurrent()
            assertEquals(1, f.calls("/api/me/interest-settings"))

            f.interestsAvailable = true
            f.remoteInterests = RemoteInterestSettings(2, listOf("장학금", "인턴"), listOf("행사(공모전)"),
                NoticeAlertFilter(grades = listOf(3)))
            f.controller.setForeground(false)
            f.controller.setForeground(true)
            advanceTimeBy(351); runCurrent()
            assertEquals(1, f.interestConflicts)
            assertEquals(listOf("자율주행 설계", "인턴"), f.remoteInterests.keywords)
            assertEquals(f.remoteInterests.keywords, storage.record.base)
            assertEquals(listOf("장학", "행사(공모전)"), f.remoteInterests.categories)
            assertEquals(f.remoteInterests.categories, f.controller.state.value.noticeAlertCategories)
            assertEquals(f.remoteInterests.categories, storage.record.baseCategories)
            assertEquals(NoticeAlertFilter(listOf("컴퓨터공학과"), listOf(3), true), f.remoteInterests.alert_filter)
            assertEquals(f.remoteInterests.alert_filter, storage.record.baseAlertFilter)
            assertNull(f.controller.state.value.interestSyncMessage)
            f.controller.changeInterests(f.remoteInterests.keywords + "특강")
            advanceTimeBy(351); runCurrent()
            assertFalse(f.remoteInterests.alert_filter.without_keywords)
            assertEquals(listOf("자율주행 설계", "인턴", "특강"), f.remoteInterests.keywords)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun loginTracksProgressAndRefreshesAllSchoolDataOnceWithoutResettingChat() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            assertTrue(f.controller.state.value.profile!!.portal_syncing)
            assertFalse(f.controller.state.value.busy)
            assertNull(f.controller.state.value.timetable)
            f.controller.openConversation(f.conversation.summary()); runCurrent()
            val chat = f.controller.state.value
            f.profile = f.profile.copy(sync_stage = "LMS 조회")
            advanceTimeBy(2000); runCurrent()
            assertEquals("LMS 조회", f.controller.state.value.profile!!.sync_stage)
            val before = f.requests.size
            f.complete()
            val states = mutableListOf<AppState>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { f.controller.state.collect { states += it } }
            advanceTimeBy(2000); runCurrent()
            val result = f.controller.state.value
            assertFalse(result.profile!!.portal_syncing)
            assertEquals(f.timetable, result.timetable)
            assertEquals(f.portal, result.portal)
            assertEquals(f.tasks, result.tasks)
            assertEquals(f.courses, result.courses)
            assertEquals(f.home, result.home)
            assertEquals(chat.messages, result.messages)
            assertEquals(chat.conversationId, result.conversationId)
            assertEquals(chat.chatSource, result.chatSource)
            assertTrue(states.none { it.busy })
            assertTrue(states.filter { it.profile?.portal_syncing == false }.all { it.courses == f.courses && it.portal == f.portal })
            assertTrue(f.requests.drop(before).none { it.contains("conversations") || it.contains("llm") || it.contains("sync/start") })
            val finished = f.requests.size
            advanceTimeBy(10000); runCurrent()
            assertEquals(finished, f.requests.size) // Completed sync has no idle polling loop.
            observer.cancel()
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun backgroundPausesRequestsAndResumeRecoversCompletionImmediately() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            f.controller.setForeground(false)
            val paused = f.requests.size
            f.complete(); advanceTimeBy(20000); runCurrent()
            assertEquals(paused, f.requests.size)
            assertTrue(f.controller.state.value.profile!!.portal_syncing)
            f.controller.setForeground(true); runCurrent()
            assertFalse(f.controller.state.value.profile!!.portal_syncing)
            assertEquals(f.tasks, f.controller.state.value.tasks)
            assertFalse(f.controller.state.value.busy)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun networkAndPartialReadFailuresKeepPreviousDataAndRetryWithoutLoadingScreen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            val original = buildJsonObject { put("existing", true) }
            f.timetable = original
            f.login(); runCurrent()
            f.profileStatus = HttpStatusCode.ServiceUnavailable
            advanceTimeBy(2000); runCurrent()
            assertEquals(original, f.controller.state.value.timetable)
            assertNotNull(f.controller.state.value.academicSyncIssue)
            assertNull(f.controller.state.value.error)
            assertFalse(f.controller.state.value.busy)
            val calls = f.calls("/api/me")
            advanceTimeBy(2000); runCurrent(); assertEquals(calls, f.calls("/api/me"))
            f.complete(); f.profileStatus = HttpStatusCode.OK; f.tasksStatus = HttpStatusCode.ServiceUnavailable
            advanceTimeBy(2000); runCurrent()
            assertEquals(original, f.controller.state.value.timetable) // No partially refreshed snapshot.
            assertTrue(f.controller.state.value.profile!!.portal_syncing)
            f.tasksStatus = HttpStatusCode.OK
            advanceTimeBy(8000); runCurrent()
            assertEquals(f.timetable, f.controller.state.value.timetable)
            assertFalse(f.controller.state.value.profile!!.portal_syncing)
            assertNull(f.controller.state.value.academicSyncIssue)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun serverSyncFailureStopsProgressAndExposesPortalAndLmsErrors() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            f.profile = f.profile.copy(portal_syncing = false, portal_sync_error = "포털 처리 실패", lms_sync_error = "LMS 연결 실패")
            advanceTimeBy(2000); runCurrent()
            assertFalse(f.controller.state.value.profile!!.portal_syncing)
            assertEquals("포털 처리 실패", f.controller.state.value.profile!!.portal_sync_error)
            assertEquals("LMS 연결 실패", f.controller.state.value.profile!!.lms_sync_error)
            val calls = f.requests.size
            advanceTimeBy(10000); runCurrent(); assertEquals(calls, f.requests.size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun serverChangeCancelsPendingSnapshotAndCannotRestorePreviousAccountData() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent(); f.complete()
            val held = CompletableDeferred<Unit>(); f.coursesGate = held
            advanceTimeBy(2000); runCurrent()
            assertTrue(f.controller.state.value.profile!!.portal_syncing)
            f.controller.configureServer("https://new-server.example.test")
            held.complete(Unit); runCurrent()
            assertFalse(f.controller.state.value.authenticated)
            assertNull(f.controller.state.value.profile)
            assertNull(f.controller.state.value.timetable)
            assertNull(f.store.token)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }

    @Test fun sessionExpiryStopsPollingAndClearsOnlyTheExpiredSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        try {
            f.login(); runCurrent()
            f.profileStatus = HttpStatusCode.Unauthorized
            advanceTimeBy(2000); runCurrent()
            assertFalse(f.controller.state.value.authenticated)
            assertNull(f.store.token)
            assertTrue(f.controller.state.value.error!!.contains("세션"))
            val calls = f.requests.size
            advanceTimeBy(10000); runCurrent(); assertEquals(calls, f.requests.size)
        } finally { f.controller.close(); Dispatchers.resetMain() }
    }
}
