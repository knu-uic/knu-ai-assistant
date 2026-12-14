package kr.ac.kongju.knupick

import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import java.io.ByteArrayOutputStream
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kr.ac.kongju.knupick.data.CourseListObservation
import kr.ac.kongju.knupick.data.CourseListSnapshot
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.DevicePortalClient
import kr.ac.kongju.knupick.data.DevicePortalData
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.LmsAlertType
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsCourseRecipientPage
import kr.ac.kongju.knupick.data.LmsInboxAttachment
import kr.ac.kongju.knupick.data.LmsInboxConversation
import kr.ac.kongju.knupick.data.LmsInboxConversationMissing
import kr.ac.kongju.knupick.data.LmsInboxDraft
import kr.ac.kongju.knupick.data.LmsInboxEntry
import kr.ac.kongju.knupick.data.LmsInboxHead
import kr.ac.kongju.knupick.data.LmsInboxMessage
import kr.ac.kongju.knupick.data.LmsInboxPage
import kr.ac.kongju.knupick.data.LmsInboxRecipient
import kr.ac.kongju.knupick.data.LmsInboxUnreadSummary
import kr.ac.kongju.knupick.data.LmsRecipientRole
import kr.ac.kongju.knupick.data.LmsSendUnconfirmed
import kr.ac.kongju.knupick.data.MemorySessionStore
import kr.ac.kongju.knupick.data.formatInboxAuthorName
import kr.ac.kongju.knupick.data.lmsInboxSubject
import kr.ac.kongju.knupick.data.lmsInboxTitle
import kr.ac.kongju.knupick.ui.KnuApp
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LmsInboxDeviceTest {
    @Test fun concurrentCanvasReadsKeepTheirVerifiedSchoolCookies() = runBlocking<Unit> {
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var schoolCookie = "canvas_session=first"
        val replies = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> {
                    val student = when (request.headers[HttpHeaders.Cookie]) {
                        "canvas_session=first" -> "first"
                        "canvas_session=second" -> "second"
                        else -> error("Expected school cookie")
                    }
                    respond("""{"id":1,"login_id":"$student"}""", headers = headers)
                }
                "/api/v1/conversations" -> {
                    assertEquals("canvas_session=first", request.headers[HttpHeaders.Cookie])
                    respond("[]", headers = headers)
                }
                "/api/v1/courses" -> {
                    assertEquals("canvas_session=second", request.headers[HttpHeaders.Cookie])
                    respond("[]", headers = headers)
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }
        val first = AndroidLmsReader(client = HttpClient(replies), sessionCookie = { schoolCookie }, isolateSchoolCookies = true)
        val second = AndroidLmsReader(client = HttpClient(replies), sessionCookie = { schoolCookie }, isolateSchoolCookies = true)
        try {
            first.verify("first")
            schoolCookie = "canvas_session=second"
            second.verify("second")
            assertTrue(first.inboxPage(null).entries.isEmpty())
            assertTrue(second.readCourses().courses.isEmpty())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test fun confirmedRepliesUpdateTheSavedListWithoutFetchingIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-send-test-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val received = LmsInboxEntry(21, "안내", "교수", "원문", "2026-12-12T03:00:00Z", false)
        val other = received.copy(id = 22, sentAt = "2026-12-12T03:10:00Z")
        val reply = received.copy(preview = "회신", sentAt = "2026-12-12T03:20:00Z", previewIsFromMe = true)
        try {
            store.saveInboxNewest(listOf(other, received), incomplete = false, CourseListRequests.begin())
            store.recordSentEntries(listOf(reply), CourseListRequests.begin())
            assertEquals(listOf(reply, other), AndroidLmsInboxStore(context, server, "student").readCachedInbox().entries)
        } finally { store.clear() }
    }

    @Test fun savesInboxDataAcrossInstancesAndKeepsItWhenInvalidated() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-test-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val inbox = AndroidLmsInboxStore.page(null)
        val thread = AndroidLmsInboxStore.conversation(21)
        val entry = LmsInboxEntry(21, "쪽지", "발신자", "본문", null, false, courseId = 7)
        val page = LmsInboxPage(listOf(entry), nextPage = "?page=2")
        val original = LmsInboxConversation("쪽지", listOf(LmsInboxMessage(28, "발신자", "본문", null,
            attachments = listOf(LmsInboxAttachment("파일.pdf", "/files/7/download", canvasId = 7)))))
        try {
            store.save(inbox, page, CourseListRequests.begin())
            store.save(thread, original, CourseListRequests.begin())
            val reopened = AndroidLmsInboxStore(context, server, "student")
            assertEquals(page, reopened.read(inbox)?.value)
            assertEquals(original, reopened.read(thread)?.value)
            assertNull(AndroidLmsInboxStore(context, server, "different-student").read(thread))
            val pending = CourseListRequests.begin()
            store.invalidate(thread)
            store.save(thread, original.copy(messages = emptyList()), pending)
            assertEquals(original, reopened.read(thread)?.value)
            assertEquals(false, reopened.read(thread)?.observation?.isFresh(System.currentTimeMillis()))
            store.clear()
            assertNull(reopened.read(inbox))
            assertNull(reopened.read(thread))
        } finally { store.clear() }
    }

    @Test fun restoresDownloadedPagesByIdAndRetainsThemIfTheCursorChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-pages-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        fun entry(id: Long) = LmsInboxEntry(id, "같은 제목", "발신자", "쪽지 $id", null, false, courseId = 7)
        try {
            store.savePage(null, LmsInboxPage(listOf(entry(1)), "?page=2"), CourseListRequests.begin())
            store.savePage("?page=2", LmsInboxPage(listOf(entry(1), entry(2)), "?page=3"), CourseListRequests.begin())
            val reopened = AndroidLmsInboxStore(context, server, "student")
            assertEquals(LmsInboxPage(listOf(entry(1), entry(2)), "?page=3"), reopened.readScope(LmsInboxScope.Inbox)?.value)
            store.savePage(null, LmsInboxPage(listOf(entry(3)), "?page=2"), CourseListRequests.begin())
            assertEquals(LmsInboxPage(listOf(entry(3), entry(1), entry(2)), "?page=3"), reopened.readScope(LmsInboxScope.Inbox)?.value)
            store.savePage(null, LmsInboxPage(listOf(entry(3), entry(1)), "?page=new-cursor"), CourseListRequests.begin())
            assertEquals(LmsInboxPage(listOf(entry(3), entry(1), entry(2)), "?page=new-cursor"), reopened.readScope(LmsInboxScope.Inbox)?.value)
            store.savePage("?page=new-cursor", LmsInboxPage(listOf(entry(2))), CourseListRequests.begin())
            assertEquals(LmsInboxPage(listOf(entry(3), entry(1), entry(2))), reopened.readScope(LmsInboxScope.Inbox)?.value)
        } finally { store.clear() }
    }

    @Test fun combinesPersistentInboxAndSentPagesByLatestActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://sent-pages-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val received = LmsInboxEntry(1, "쪽지", "발신자", "받은 내용", "2026-12-11T03:15:00Z", true)
        val sent = received.copy(id = 2, preview = "내가 보낸 내용", sentAt = "2026-12-12T04:04:47Z", unread = false, previewIsFromMe = true)
        val both = sent.copy(id = 1, sentAt = "2026-12-12T03:24:00Z")
        try {
            store.savePage(null, LmsInboxPage(listOf(received), "inbox-more"), CourseListRequests.begin())
            val singleScope = requireNotNull(store.readInbox())
            assertEquals(listOf(received), singleScope.value.entries)
            assertTrue(!singleScope.observation.isFresh(System.currentTimeMillis()))
            store.savePage(null, LmsInboxPage(listOf(sent, both), "sent-more"), CourseListRequests.begin(), LmsInboxScope.Sent)
            store.savePage("sent-more", LmsInboxPage(listOf(sent.copy(id = 3, sentAt = null))), CourseListRequests.begin(), LmsInboxScope.Sent)
            val reopened = requireNotNull(AndroidLmsInboxStore(context, server, "student").readInbox())
            assertEquals(listOf(2L, 1L, 3L), reopened.value.entries.map { it.id })
            assertEquals(both.copy(unread = true), reopened.value.entries[1])
            assertEquals(mapOf(LmsInboxScope.Inbox to "inbox-more"), LmsInboxCursors.requests(reopened.value.nextPage))
            assertTrue(reopened.observation.isFresh(System.currentTimeMillis()))

            val replyTime = "2026-12-12T10:20:00Z"
            store.saveConversation(
                1,
                LmsInboxConversation(
                    "쪽지",
                    listOf(
                        LmsInboxMessage(10, "발신자", "받은 내용", "2026-12-12T03:24:00Z"),
                        LmsInboxMessage(11, "나", "방금 보낸 답장", replyTime, isFromMe = true),
                    ),
                ),
                CourseListRequests.begin(),
            )
            val synced = requireNotNull(store.readInbox())
            assertEquals(listOf(1L, 2L, 3L), synced.value.entries.map { it.id })
            assertEquals("방금 보낸 답장", synced.value.entries.first().preview)
            assertEquals(replyTime, synced.value.entries.first().sentAt)
            assertTrue(synced.value.entries.first().previewIsFromMe)
        } finally { store.clear() }
    }

    @Test fun countsIncomingMessagesFromTheLastReadPointAndClearsOnExternalRead() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-unread-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val readAt = "2026-12-12T04:00:00Z"
        val latestAt = "2026-12-12T04:04:00Z"
        val previous = LmsInboxActivity(false, readAt, 1)
        val unread = LmsInboxActivity(true, latestAt, 6)
        val entry = LmsInboxEntry(21, "쪽지", "발신자", "내용", latestAt, true)
        val page = LmsInboxPage(listOf(entry))
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations/21" -> {
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    respond(
                        """{"id":21,"workflow_state":"unread","last_message_at":"$latestAt","message_count":6,
                            "messages":[{"id":16,"author_id":2,"created_at":"$latestAt"},
                            {"id":15,"author_id":3,"created_at":"2026-12-12T04:03:00Z","generated":true},
                            {"id":14,"author_id":2,"created_at":"2026-12-12T04:02:00Z"},
                            {"id":13,"author_id":1,"created_at":"2026-12-12T04:02:00Z"},
                            {"id":12,"author_id":2,"created_at":"2026-12-12T04:01:00Z"},
                            {"id":11,"author_id":2,"created_at":"$readAt"}]}""", headers = headers,
                    )
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            store.savePage(null, page, CourseListRequests.begin())
            store.saveUnreadCoverage(true, CourseListRequests.begin())
            store.recordInboxReadStates(mapOf(21L to unread), emptyMap(), emptyMap(), CourseListRequests.begin())
            assertEquals(true, store.readInbox()?.value?.entries?.single()?.unread)
            assertNull(store.readInbox()?.value?.entries?.single()?.unreadCount)
            assertEquals(LmsInboxUnreadSummary(1, true), store.unreadSummary())

            store.recordInboxReadStates(mapOf(21L to previous), store.readStates(), emptyMap(), CourseListRequests.begin())
            val baseline = store.readStates()
            assertEquals(true, baseline.getValue(21).needsCount(unread))
            val detail = requireNotNull(reader.inboxDetailsForList(21, "쪽지", baseline.getValue(21).readThrough))
            assertEquals(3, detail.unreadCount)
            store.recordInboxReadStates(mapOf(21L to unread), baseline, mapOf(21L to detail), CourseListRequests.begin())
            val reopened = AndroidLmsInboxStore(context, server, "student")
            assertEquals(3, reopened.readInbox()?.value?.entries?.single()?.unreadCount)
            assertEquals(LmsInboxUnreadSummary(3, false), reopened.unreadSummary())
            assertEquals(false, reopened.readStates().getValue(21).needsCount(unread))
            val stale = CourseListRequests.begin()
            store.recordInboxReadStates(mapOf(21L to unread.copy(unread = false)), store.readStates(), emptyMap(),
                CourseListRequests.begin())
            store.recordInboxReadStates(mapOf(21L to unread), baseline, mapOf(21L to detail), stale)
            val cleared = requireNotNull(reopened.readInbox()?.value?.entries?.single())
            assertEquals(false, cleared.unread)
            assertNull(cleared.unreadCount)
            assertEquals(LmsInboxUnreadSummary(0, false), reopened.unreadSummary())
            assertEquals(LmsInboxReadPoint(latestAt), reopened.readStates().getValue(21).readThrough)
        } finally {
            reader.close()
            store.clear()
        }
    }

    @Test fun discoversAndClearsOlderUnreadMessagesWithoutPushAlerts() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = AndroidLmsInboxStore(context, "https://unread-only-${System.nanoTime()}.example.test", "student")
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var unread = true
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations" -> {
                    assertEquals("unread", request.url.parameters["scope"])
                    respond(if (unread) """[{"id":21,"subject":"지난 쪽지","workflow_state":"unread","message_count":1}]"""
                        else "[]", headers = headers)
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            suspend fun sync() {
                val saved = store.readStates()
                val updates = reader.inboxUpdates(1L, emptyList(), emptySet(), saved)
                val started = CourseListRequests.begin()
                assertTrue(updates.alerts.isEmpty())
                store.recordInboxReadStates(updates.activities, saved, updates.details, started)
                store.saveUnreadCoverage(requireNotNull(updates.unreadCoverage), started)
            }
            sync()
            assertEquals(LmsInboxUnreadSummary(1, false), store.unreadSummary())
            unread = false
            sync()
            assertEquals(LmsInboxUnreadSummary(0, false), store.unreadSummary())
        } finally {
            reader.close()
            store.clear()
        }
    }

    @Test fun reusesBackgroundAlertDetailsAndClearsReadBadgesWithoutOpeningConversations() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-background-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val baseline = "2026-12-12T03:00:00Z"
        val recent = "2026-12-12T04:10:00Z"
        val older = "2026-12-12T03:58:00Z"
        val since = java.time.Instant.parse("2026-12-12T04:00:00Z").toEpochMilli()
        val reads = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        var unreadListComplete = false
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        fun summary(id: Int, state: String, at: String) =
            """{"id":$id,"subject":"제목 $id","last_message":"새 쪽지","last_message_at":"$at","workflow_state":"$state","message_count":3}"""
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (val path = request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations" -> if (request.url.parameters["scope"] == "unread") {
                    val scopedHeaders = if (unreadListComplete) headers else headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.Link to listOf("""<https://knulms.kongju.ac.kr/api/v1/conversations?scope=unread&page=2>; rel="next""""),
                    )
                    respond("[]", headers = scopedHeaders)
                } else respond(
                    listOf(summary(21, "unread", recent), summary(22, "read", older), summary(24, "unread", older),
                        summary(26, "unread", older)).joinToString(prefix = "[", postfix = "]"), headers = headers,
                )
                "/api/v1/conversations/21", "/api/v1/conversations/24" -> {
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    val id = path.substringAfterLast('/').toInt()
                    reads.merge(id, 1, Int::plus)
                    val at = if (id == 21) recent else older
                    val baseSummary = summary(id, "unread", at).dropLast(1)
                    respond(baseSummary + ""","messages":[{"id":51,"author_id":2,"created_at":"$at","body":"새 쪽지"},
                        {"id":50,"author_id":2,"created_at":"2026-12-12T03:15:00Z"},
                        {"id":49,"author_id":2,"created_at":"$baseline"}]}""", headers = headers)
                }
                else -> error("Unexpected request: $path")
            }
        }), canvasToken = "fixture", allowWebViewSession = false)
        fun entry(id: Long) = LmsInboxEntry(id, "제목 $id", "발신자", "기존", older, true)
        val requested = (21L..26L).filter { it != 25L }.associateWith { id ->
            val wasUnread = id in setOf(22L, 23L, 26L)
            LmsInboxReadState(
                CourseListRequests.begin(), LmsInboxActivity(wasUnread, if (wasUnread) older else baseline, 3),
                LmsInboxReadPoint(baseline), if (wasUnread) 2 else null,
            )
        }
        try {
            reader.verify("student")
            store.savePage(null, LmsInboxPage(listOf(entry(22), entry(23), entry(24), entry(26)), "?page=2"), CourseListRequests.begin())
            val types = setOf(LmsAlertType.Message, LmsAlertType.ConversationAdded)
            val partial = reader.inboxUpdates(since, emptyList(), types, requested)
            assertEquals(setOf(21L, 24L), partial.details.keys)
            assertEquals(mapOf(21 to 1, 24 to 1), reads)
            assertNull(partial.activities[23L])

            unreadListComplete = true
            val updates = reader.inboxUpdates(since, emptyList(), types, requested)
            assertEquals(listOf(21L), updates.alerts.mapNotNull { it.conversationId })
            assertEquals(mapOf(21 to 2, 24 to 2), reads)
            assertEquals(false, updates.activities.getValue(22L).unread)
            assertEquals(false, updates.activities.getValue(23L).unread)
            store.recordInboxReadStates(requested.mapValues { (_, state) -> state.activity.copy(unread = false, lastMessageAt = baseline) },
                emptyMap(), emptyMap(), CourseListRequests.begin())
            val savedStates = store.readStates()
            val started = CourseListRequests.begin()
            assertTrue(store.recordInboxReadStates(updates.activities, savedStates, updates.details, started))
            assertTrue(store.mergeBackgroundEntries(updates.entries, started))
            val refreshed = requireNotNull(store.readInbox()).value
            assertEquals(21L, refreshed.entries.first().id)
            assertEquals(2, refreshed.entries.first().unreadCount)
            assertEquals(false, refreshed.entries.single { it.id == 22L }.unread)
            assertEquals(false, refreshed.entries.single { it.id == 23L }.unread)
            assertEquals("?page=2", LmsInboxCursors.requests(refreshed.nextPage)[LmsInboxScope.Inbox])
        } finally {
            reader.close()
            store.clear()
        }
    }

    @Test fun removesOnlyTheSelectedConversationFromAllCachedPagesAndIgnoresLateReads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-delete-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val otherAccount = AndroidLmsInboxStore(context, server, "other-student")
        val deleted = LmsInboxEntry(21, "같은 제목", "상대", "삭제할 쪽지", null, false)
        val retained = deleted.copy(id = 22, preview = "남길 쪽지")
        val sentOnly = deleted.copy(id = 23, preview = "보낸 쪽지")
        val thread = LmsInboxConversation("같은 제목", listOf(LmsInboxMessage(27, "상대", "내용", null)))
        try {
            store.savePage(null, LmsInboxPage(listOf(deleted, retained), "older"), CourseListRequests.begin())
            store.savePage("older", LmsInboxPage(listOf(deleted), "next"), CourseListObservation(0, "previous-run", 1))
            store.savePage(null, LmsInboxPage(listOf(retained), "replacement"), CourseListRequests.begin())
            store.savePage(null, LmsInboxPage(listOf(deleted, sentOnly)), CourseListRequests.begin(), LmsInboxScope.Sent)
            store.saveConversation(21, thread, CourseListRequests.begin())
            otherAccount.savePage(null, LmsInboxPage(listOf(deleted)), CourseListRequests.begin())
            val late = CourseListRequests.begin()

            store.removeConversation(21)
            val reopened = AndroidLmsInboxStore(context, server, "student")
            assertEquals(setOf(22L, 23L), reopened.readInbox()?.value?.entries?.map { it.id }?.toSet())
            assertNull(reopened.readConversation(21))
            assertEquals(listOf(deleted), otherAccount.readInbox()?.value?.entries)

            store.savePage("replacement", LmsInboxPage(listOf(deleted), "next"), late)
            assertTrue(runCatching { store.saveConversation(21, thread, late) }.isFailure)
            store.invalidateFirstPage(LmsInboxScope.Sent)
            assertEquals(setOf(22L, 23L), reopened.readInbox()?.value?.entries?.map { it.id }?.toSet())
            assertNull(reopened.readConversation(21))

            val newActivity = deleted.copy(preview = "새로 받은 쪽지")
            store.savePage(null, LmsInboxPage(listOf(newActivity, retained)), CourseListRequests.begin())
            assertEquals(newActivity, reopened.readInbox()?.value?.entries?.firstOrNull { it.id == 21L })
        } finally {
            store.clear()
            otherAccount.clear()
        }
    }

    @Test fun reconcilesRemoteDeletionsWithoutRemovingDisplacedOrTemporarilyUnavailableConversations() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://remote-inbox-delete-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("false", request.url.parameters["auto_mark_as_read"])
            when (request.url.encodedPath) {
                "/api/v1/conversations/1" -> respond("{}", HttpStatusCode.NotFound, json)
                "/api/v1/conversations/2" -> respond("""{"id":2,"message_count":0,"messages":[]}""", headers = json)
                "/api/v1/conversations/3" -> respond("""{"id":3,"message_count":1,"messages":[{"id":31}]}""", headers = json)
                "/api/v1/conversations/4" -> respond("{}", HttpStatusCode.ServiceUnavailable, json)
                else -> error("Unexpected request")
            }
        }), canvasToken = "fixture", allowWebViewSession = false)
        fun entry(id: Long) = LmsInboxEntry(id, "대화", "발신자", "내용", null, false)
        val conversation = LmsInboxConversation("대화", listOf(LmsInboxMessage(10, "발신자", "내용", null)))
        try {
            store.savePage(null, LmsInboxPage(listOf(entry(1), entry(3)), "older"), CourseListRequests.begin())
            store.savePage("older", LmsInboxPage(listOf(entry(2), entry(4))), CourseListRequests.begin())
            store.savePage(null, LmsInboxPage(listOf(entry(1), entry(2)), "sent-older"),
                CourseListRequests.begin(), LmsInboxScope.Sent)
            store.saveConversation(1, conversation, CourseListRequests.begin())
            store.saveConversation(2, conversation, CourseListRequests.begin())
            val late = CourseListRequests.begin()
            val observed = CourseListRequests.begin()
            val deleted = (1L..4L).filterTo(mutableSetOf()) {
                runCatching { reader.isInboxConversationDeleted(it) }.getOrDefault(false)
            }
            assertEquals(setOf(1L, 2L), deleted)
            store.removeConversations(deleted, observed)
            store.savePage(null, LmsInboxPage(listOf(entry(5)), "replacement"), observed)
            store.savePage("replacement", LmsInboxPage(listOf(entry(3)), "remaining"), observed)
            store.savePage("remaining", LmsInboxPage(listOf(entry(1), entry(2)), "next"), late)
            val offline = AndroidLmsInboxStore(context, server, "student")
            assertEquals(setOf(3L, 4L, 5L), offline.readInbox()?.value?.entries?.map { it.id }?.toSet())
            assertNull(offline.readConversation(1))
            assertNull(offline.readConversation(2))
            assertTrue(runCatching { reader.openConversation(1) }.exceptionOrNull() is LmsInboxConversationMissing)
        } finally {
            reader.close()
            store.clear()
        }
    }

    @Test fun deletesOnlyTheCurrentAccountsCopyAndChecksUnclearResponsesWithoutResending() = runBlocking<Unit> {
        var deletes = 0
        var reads = 0
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations/21" -> when (request.method) {
                    HttpMethod.Delete -> {
                        assertEquals("Bearer fixture", request.headers[HttpHeaders.Authorization])
                        assertTrue(request.url.parameters.isEmpty())
                        assertTrue(request.body is OutgoingContent.NoContent)
                        deletes++
                        if (deletes == 1) respond("""{"id":21,"message_count":0,"visible":false}""", headers = headers)
                        else respond("{}", HttpStatusCode.BadGateway, headers)
                    }
                    HttpMethod.Get -> {
                        assertEquals("false", request.url.parameters["auto_mark_as_read"])
                        reads++
                        if (deletes == 2) respond("{}", HttpStatusCode.NotFound, headers)
                        else respond("""{"id":21,"message_count":1}""", headers = headers)
                    }
                    else -> error("Unexpected method")
                }
                else -> error("Unexpected endpoint")
            }
        }) { followRedirects = false }, canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            reader.deleteInboxConversation(21)
            assertEquals(0, reads)
            reader.deleteInboxConversation(21)
            assertEquals(1, reads)
            assertTrue(runCatching { reader.deleteInboxConversation(21) }.isFailure)
            assertEquals(3, deletes)
            assertEquals(2, reads)
        } finally { reader.close() }
    }

    @Test fun removesOnlyOneCachedMessageAndReplacesTheDeletedPreview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "https://inbox-message-remove-${System.nanoTime()}.example.test"
        val store = AndroidLmsInboxStore(context, server, "student")
        val first = LmsInboxMessage(61, "상대", "남길 본문", "2026-12-10T00:00:00Z")
        val last = LmsInboxMessage(62, "나", "삭제할 본문", "2026-12-11T00:00:00Z", isFromMe = true)
        val thread = LmsInboxConversation("쪽지", listOf(first, last))
        val entry = LmsInboxEntry(21, "쪽지", "상대", last.body, last.sentAt, unread = false, previewIsFromMe = true)
        try {
            store.savePage(null, LmsInboxPage(listOf(entry)), CourseListRequests.begin(), LmsInboxScope.Sent)
            store.saveConversation(21, thread, CourseListRequests.begin())
            val pending = CourseListRequests.begin()
            store.removeMessage(21, 62, conversationEmpty = false)
            store.savePage(null, LmsInboxPage(listOf(entry)), pending, LmsInboxScope.Sent)
            store.saveConversation(21, thread, pending)

            val reopened = AndroidLmsInboxStore(context, server, "student")
            assertEquals(listOf(first), reopened.readConversation(21)?.value?.messages)
            assertEquals(entry.copy(preview = first.body, sentAt = first.sentAt, previewIsFromMe = false, previewAuthor = first.author),
                reopened.readInbox()?.value?.entries?.single())

            store.removeMessage(21, 61, conversationEmpty = true)
            assertNull(reopened.readConversation(21))
            assertEquals(emptyList<LmsInboxEntry>(), reopened.readInbox()?.value?.entries)
        } finally { store.clear() }
    }

    @Test fun deletionPostsOnlyTheSelectedMessageIdAndConfirmsAnUnclearWriteByReading() = runBlocking<Unit> {
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var writes = 0
        var reads = 0
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations/21/remove_messages" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertTrue(request.url.parameters.isEmpty())
                    val payload = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    assertEquals("""{"remove":["62"]}""", payload)
                    writes++
                    if (writes == 1) respond("""{"id":21,"message_count":1}""", headers = headers)
                    else respond("{}", HttpStatusCode.BadGateway, headers)
                }
                "/api/v1/conversations/21" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    reads++
                    if (writes == 2) respond("""{"id":21,"message_count":1,"messages":[{"id":61}]}""", headers = headers)
                    else respond("""{"id":21,"message_count":2,"messages":[{"id":62},{"id":61}]}""", headers = headers)
                }
                else -> error("Unexpected endpoint")
            }
        }) { followRedirects = false }, canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            assertEquals(1, reader.deleteInboxMessage(21, 62))
            assertEquals(0, reads)
            assertEquals(1, reader.deleteInboxMessage(21, 62))
            assertEquals(1, reads)
            assertTrue(runCatching { reader.deleteInboxMessage(21, 62) }.isFailure)
            assertEquals(3, writes)
            assertEquals(2, reads)
        } finally { reader.close() }
    }

    @Test fun readsSentPreviewAndActivityWithoutAnIncomingMessage() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            val headers = headersOf(HttpHeaders.ContentType, "application/json")
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations" -> {
                    assertEquals("sent", request.url.parameters["scope"])
                    respond("""[{"id":31,"subject":"기말고사","last_message_at":null,
                        "last_authored_message_at":"2026-12-12T04:04:47Z","last_authored_message":"보낸 회신"}]""", headers = headers)
                }
                else -> error("Unexpected request")
            }
        }
        val reader = AndroidLmsReader(client = HttpClient(engine), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val entry = reader.inboxPage(null, LmsInboxScope.Sent).entries.single()
            assertEquals("보낸 회신", entry.preview)
            assertEquals("2026-12-12T04:04:47Z", entry.sentAt)
            assertTrue(entry.previewIsFromMe)
        } finally { reader.close() }
    }

    @Test fun hidesLearningNoticesKeepsHumanRepliesAndMarksOnlyOpenedConversations() = runBlocking {
        val writes = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val learning = "학습 요소 바로가기 https://knulms.kongju.ac.kr/courses/7/modules/items/12"
            val response = when (path) {
                "/api/v1/users/self/profile" -> """{"id":1,"login_id":"student"}"""
                "/api/v1/conversations" -> """[
                    {"id":10,"subject":"새 학습 요소 등록 알림","last_message":"새 자료"},
                    {"id":11,"subject":"새 학습 요소 등록 알림","workflow_state":"unread"},
                    {"id":12,"subject":"test","last_message":"질문","context_name":"인공지능","properties":["last_author"]}]"""
                "/api/v1/conversations/10" -> {
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    """{"messages":[{"id":30,"body":"$learning"}]}"""
                }
                "/api/v1/conversations/11" -> if (request.method == HttpMethod.Put) {
                    writes += path
                    """{"workflow_state":"read"}"""
                } else {
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    """{"subject":"새 학습 요소 등록 알림","workflow_state":"unread","participants":[{"id":2,"name":"교수"}],
                        "messages":[{"id":32,"author_id":2,"body":"수업에서 설명할게요."},{"id":31,"body":"$learning"}]}"""
                }
                "/api/v1/conversations/12" -> """{"subject":"test","context_name":"인공지능","workflow_state":"read",
                    "participants":[{"id":1,"name":"학생"},{"id":2,"name":"교수"}],
                    "messages":[{"id":43,"author_id":3,"body":"시스템 메시지"},
                                {"id":42,"author_id":2,"body":"답장이에요.","attachments":[
                                  {"id":7,"display_name":"자료.pdf","url":"/files/7/download","content-type":"application/pdf"}]},
                                {"id":41,"author_id":1,"body":"질문이에요."}]}"""
                else -> error("Unexpected request")
            }
            respond(response, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val reader = AndroidLmsReader(client = HttpClient(engine), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val page = reader.inboxPage(null)
            assertEquals(listOf(11L, 12L), page.entries.map { it.id })
            assertEquals("수업에서 설명할게요.", page.entries.first().preview)
            assertEquals(listOf(false, true), page.entries.map { it.previewIsFromMe })
            assertEquals(listOf("교수", null), page.entries.map { it.previewAuthor })
            val parsedMeta = reader.inboxPageWithMeta(null)
            assertEquals(setOf(11L), parsedMeta.authoredTimesKnown)
            val latest = page.entries.last()
            assertEquals("[인공지능] test", lmsInboxTitle(latest.subject, latest.contextName))
            assertEquals("[인공지능] test", lmsInboxTitle("[인공지능] test", latest.contextName))
            val conversation = reader.openConversation(latest.id)
            assertEquals("인공지능", conversation.contextName)
            assertEquals(listOf(41L, 42L, 43L), conversation.messages.map { it.id })
            assertEquals(listOf(true, false, false), conversation.messages.map { it.isFromMe })
            assertEquals(
                LmsInboxAttachment("자료.pdf", "/files/7/download", "application/pdf", canvasId = 7),
                conversation.messages[1].attachments.single(),
            )
            assertTrue(writes.isEmpty())
            assertTrue(reader.openConversation(10).messages.isEmpty())
            assertTrue(writes.isEmpty())
            assertEquals(listOf(32L), reader.openConversation(11).messages.map { it.id })
            assertEquals(listOf("/api/v1/conversations/11"), writes)
        } finally { reader.close() }
    }


    @Test fun recipientPagesReuseTheSelectedCourseRoleAndSearchBeyondTheListLimit() = runBlocking {
        val engine = MockEngine { request ->
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            if (request.url.encodedPath == "/api/v1/users/self/profile") {
                return@MockEngine respond("""{"id":1,"login_id":"student"}""", headers = json)
            }
            assertEquals("/api/v1/search/recipients", request.url.encodedPath)
            assertEquals("course_7_students", request.url.parameters["context"])
            assertEquals("김 학생", request.url.parameters["search"])
            assertEquals("101", request.url.parameters["page"])
            respond("""[{"id":1,"name":"본인"},{"id":42,"name":"김 학생"},{"id":"42","name":"김 학생"}]""",
                headers = headersOf(HttpHeaders.Link,
                    """<https://knulms.kongju.ac.kr/api/v1/search/recipients?page=102>; rel="next""""))
        }
        val reader = AndroidLmsReader(HttpClient(engine), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val page = reader.inboxCourseRecipients(7, LmsRecipientRole.Students, "김 학생", "101")
            assertEquals(listOf(LmsInboxRecipient(42, "김 학생")), page.entries)
            assertEquals("102", page.nextPage)
        } finally { reader.close() }
    }

    @Test fun liveLargeCourseRecipientDirectoryLoadsSeparatePages() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveLargeRecipientDirectory") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = checkNotNull(AndroidAcademicStore(context).read(server))
        val course = checkNotNull(account.lms?.courses?.firstOrNull { "진로탐색특강" in it.course_name })
        val client = AndroidPortalClient(context)
        val teachers = client.lmsCourseRecipients(account.student_id, course.course_id, LmsRecipientRole.Teachers, "", null)
        val students = client.lmsCourseRecipients(account.student_id, course.course_id, LmsRecipientRole.Students, "", null)
        val more = client.lmsCourseRecipients(account.student_id, course.course_id, LmsRecipientRole.Students, "", checkNotNull(students.nextPage))
        assertTrue(students.entries.isNotEmpty())
        assertTrue(more.entries.any { person -> students.entries.none { it.id == person.id } })
        val learner = students.entries.first { checkNotNull(formatInboxAuthorName(it.name)).length >= 2 }
        val search = client.lmsCourseRecipients(account.student_id, course.course_id, LmsRecipientRole.Students,
            checkNotNull(formatInboxAuthorName(learner.name)), null)
        assertTrue(search.entries.any { it.id == learner.id })
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "\nRecipient lookup first pages: teachers=${teachers.entries.size}, students=${students.entries.size}+${more.entries.size}\n")
        })
        Unit
    }

    @Test fun individualComposeUsesPrivateConversationsAndKeepsEachReceivedAudience() = runBlocking {
        var writes = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/api/v1/users/self/profile") {
                return@MockEngine respond("""{"id":1,"login_id":"student"}""")
            }
            assertEquals("/api/v1/conversations", request.url.encodedPath)
            assertEquals(HttpMethod.Post, request.method)
            val payload = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
            assertEquals("course_7", payload.getValue("context_code").jsonPrimitive.content)
            assertEquals(listOf("2", "3"), payload.getValue("recipients").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("7", payload.getValue("attachment_ids").jsonArray.single().jsonPrimitive.content)
            when (++writes) {
                1 -> {
                    assertEquals("true", payload.getValue("group_conversation").jsonPrimitive.content)
                    assertEquals("true", payload.getValue("force_new").jsonPrimitive.content)
                    respond("""[{"id":30,"audience":[2,3]}]""")
                }
                else -> {
                    assertEquals("false", payload.getValue("group_conversation").jsonPrimitive.content)
                    assertNull(payload["force_new"])
                    if (writes == 2) respond("""[{"id":32,"audience":[3]},{"id":31,"audience":[2]}]""")
                    else respond("""[{"id":30,"audience":[2,3]}]""")
                }
            }
        }
        val reader = AndroidLmsReader(HttpClient(engine), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val draft = LmsInboxDraft(null, 7, listOf(LmsInboxRecipient(2, "첫째"), LmsInboxRecipient(3, "둘째")),
                "제목", "본문", emptyList())
            assertEquals(listOf(30L), reader.sendInboxMessage(draft, listOf(7L)).map { it.id })
            val sent = reader.sendInboxMessage(draft.copy(sendIndividually = true), listOf(7L))
            assertEquals(mapOf(32L to "둘째", 31L to "첫째"), sent.associate { it.id to it.participants })
            val unconfirmed = runCatching { reader.sendInboxMessage(draft.copy(sendIndividually = true), listOf(7L)) }.exceptionOrNull()
            assertTrue(unconfirmed is LmsSendUnconfirmed)
            assertEquals(3, writes)
        } finally { reader.close() }
    }

    @Test fun sendsAttachmentsAndDoesNotReplayAnUnconfirmedReply() = runBlocking {
        var replies = 0
        var storageReads = 0
        var enrollmentType = "StudentEnrollment"
        var expectedRecipients = """"recipients":["2"]"""
        val storageUrl = "https://kr.object.gov-ncloudstorage.com/inbox/download?signature=fixture"
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val token = request.headers[HttpHeaders.Authorization]
            val fixture = """{"id":32}"""
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            fun payload() = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            when (path) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = jsonHeaders)
                "/api/v1/search/recipients" -> {
                    assertEquals("user", request.url.parameters["type"])
                    val search = request.url.parameters["search"]
                    if (search != null) {
                        val result = if (search == "새 수신자" && request.url.parameters["context"] == "course_7_students") {
                            """[{"id":5,"name":"새 수신자(2023###12)"}]"""
                        } else "[]"
                        return@MockEngine respond(result, headers = jsonHeaders)
                    }
                    when (request.url.parameters["context"]) {
                        "course_7_teachers" -> respond("""[{"id":"2","name":"교수"}]""", headers = jsonHeaders)
                        "course_7_students" -> if (request.url.parameters["page"] == "2") {
                            respond("""[{"id":5,"name":"새 수신자(2023###12)"}]""", headers = jsonHeaders)
                        } else respond("""[{"id":1,"name":"본인"},{"id":3,"name":"학생"}]""", headers = headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            HttpHeaders.Link to listOf("""<https://knulms.kongju.ac.kr/api/v1/search/recipients?type=user&context=course_7_students&page=2>; rel="next""""),
                        ))
                        else -> error("Unexpected recipient directory")
                    }
                }
                "/api/v1/users/self/files" -> {
                    assertEquals("Bearer fixture", token)
                    assertTrue(payload().contains("conversation attachments"))
                    respond("""{"upload_url":"https://files.instructure.com/upload","upload_params":{"key":"signed"}}""",
                        headers = jsonHeaders)
                }
                "/upload" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertNull(token)
                    assertNull(request.headers[HttpHeaders.Cookie])
                    assertTrue(request.body.contentType.toString().startsWith("multipart/form-data"))
                    respond("", HttpStatusCode.SeeOther, headersOf(HttpHeaders.Location, "https://knulms.kongju.ac.kr/confirm"))
                }
                "/confirm" -> {
                    assertEquals("Bearer fixture", token)
                    respond("""{"id":7}""", headers = jsonHeaders)
                }
                "/api/v1/conversations" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("Bearer fixture", token)
                    assertTrue(payload().contains(expectedRecipients))
                    assertTrue(payload().contains(""""attachment_ids":["7"]"""))
                    assertTrue(payload().contains(""""context_code":"course_7""""))
                    if (payload().contains(""""from_conversation_id":32""")) {
                        assertTrue(payload().contains(""""group_conversation":${expectedRecipients.contains(',')}"""))
                        assertTrue(payload().contains(""""force_new":true"""))
                        assertTrue(payload().contains(""""body":"회신""""))
                        assertTrue(!payload().contains("included_messages") && !payload().contains("forwarded_message_ids"))
                        respond("""[{"id":33}]""", headers = jsonHeaders)
                    } else respond("[$fixture]", headers = jsonHeaders)
                }
                "/api/v1/conversations/32" -> respond("""{"id":32,"subject":"제목","audience":[2,3,4],"context_code":"course_7"}""",
                    headers = jsonHeaders)
                "/api/v1/courses/7/enrollments" -> {
                    assertEquals("1", request.url.parameters["user_id"])
                    respond("""[{"type":"$enrollmentType"}]""", headers = jsonHeaders)
                }
                "/api/v1/conversations/32/add_message" -> {
                    assertTrue(payload().contains(expectedRecipients))
                    assertTrue(payload().contains(""""attachment_ids":["7"]"""))
                    replies++
                    if (replies == 1) respond(fixture, headers = jsonHeaders)
                    else if (replies == 2) respond("", HttpStatusCode.BadGateway)
                    else respond(fixture, headers = jsonHeaders)
                }
                "/files/7/download" -> {
                    assertEquals("Bearer fixture", token)
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, storageUrl))
                }
                "/inbox/download" -> {
                    storageReads++
                    assertEquals("kr.object.gov-ncloudstorage.com", request.url.host)
                    assertNull(token)
                    assertNull(request.headers[HttpHeaders.Cookie])
                    respond("preview", headers = headersOf(HttpHeaders.ContentType, "application/pdf"))
                }
                else -> error("Unexpected request")
            }
        }
        val client = HttpClient(engine) { followRedirects = false }
        val reader = AndroidLmsReader(client = client, canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val recipient = reader.inboxCourseRecipients(7, LmsRecipientRole.Teachers).entries.single()
            val students = reader.inboxCourseRecipients(7, LmsRecipientRole.Students)
            val following = reader.inboxCourseRecipients(7, LmsRecipientRole.Students, nextPage = requireNotNull(students.nextPage))
            val studentEntries = students.entries + following.entries
            assertEquals(LmsInboxRecipient(2, "교수"), recipient)
            assertEquals(listOf(3L, 5L), studentEntries.map { it.id })
            assertEquals("새 수신자(2023###12)", studentEntries.last().name)
            val fileId = reader.uploadInboxFile("자료.pdf", "application/pdf", byteArrayOf(1, 2))
            val sent = reader.sendInboxMessage(
                LmsInboxDraft(null, 7, listOf(recipient), "제목", "내용", emptyList()), listOf(fileId),
            ).single()
            val messageId = sent.id
            assertEquals(32L, messageId)
            assertEquals("내용", sent.preview)
            assertTrue(sent.previewIsFromMe)
            val reply = LmsInboxDraft(messageId, null, listOf(recipient), "", "회신", emptyList())
            assertEquals(listOf(messageId), reader.sendInboxMessage(reply, listOf(fileId)).map { it.id })
            val failed = runCatching { reader.sendInboxMessage(reply, listOf(fileId)) }.exceptionOrNull()
            assertTrue(failed is LmsSendUnconfirmed)
            assertEquals(2, replies)
            assertTrue(runCatching { reader.sendInboxMessage(reply.copy(recipients = emptyList()), emptyList()) }.isFailure)
            assertTrue(runCatching { reader.sendInboxMessage(reply.copy(recipients = listOf(LmsInboxRecipient(9, "다른 사람"))), emptyList()) }.isFailure)
            assertEquals(2, replies)
            enrollmentType = "TeacherEnrollment"
            assertEquals(listOf(33L), reader.sendInboxMessage(reply, listOf(fileId)).map { it.id })
            assertEquals(2, replies)

            val toTwo = reply.copy(recipients = listOf(recipient, LmsInboxRecipient(3, "다른 학생")))
            expectedRecipients = """"recipients":["2","3"]"""
            enrollmentType = "StudentEnrollment"
            assertEquals(listOf(messageId), reader.sendInboxMessage(toTwo, listOf(fileId)).map { it.id })

            expectedRecipients = """"recipients":["2","5"]"""
            val includingOutsideParticipant = reply.copy(recipients = listOf(recipient, studentEntries.last()))
            assertEquals(listOf(33L), reader.sendInboxMessage(includingOutsideParticipant, listOf(fileId)).map { it.id })
            assertEquals(3, replies)

            val archive = LmsInboxAttachment("자료.zip", "/files/7/download", "application/zip")
            assertEquals(storageUrl, reader.inboxAttachmentDownloadUrl(archive).toString())
            assertEquals(0, storageReads)

            val stream = ByteArrayOutputStream()
            reader.copyInboxAttachment(LmsInboxAttachment("자료.pdf", "/files/7/download", "application/pdf"), stream)
            assertEquals("preview", stream.toString(Charsets.UTF_8.name()))
        } finally { reader.close() }
    }

    @Test fun readsPreviouslyForwardedMessagesAndTheirAttachments() = runBlocking {
        val original = """{"id":51,"author_id":2,"body":"원문","attachments":[{"id":7,"display_name":"원본.pdf","url":"/files/7/download"}]}"""
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val reader = AndroidLmsReader(client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = headers)
                "/api/v1/conversations/32" -> respond(
                    """{"id":32,"subject":"제목","participants":[{"id":2,"name":"원 발신자"}],"messages":[{"id":61,"author_id":1,"body":"쪽지를 전달합니다.","forwarded_messages":[$original]}]}""",
                    headers = headers,
                )
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val forwarded = reader.openConversation(32).messages.single().forwardedMessages.single()
            assertEquals("원 발신자", forwarded.author)
            assertEquals("원문", forwarded.body)
            assertEquals(LmsInboxAttachment("원본.pdf", "/files/7/download", canvasId = 7), forwarded.attachments.single())
        } finally { reader.close() }
    }

    @Test fun keepsSameTitleConversationsSeparateAndReadsActualMessageRecipients() = runBlocking<Unit> {
        val files = """[{"id":8,"display_name":"안내.pdf","url":"/files/8/download"}]"""
        fun entry(id: Int, subject: String = "안내") =
            """{"id":$id,"subject":"$subject","context_name":"데이터베이스","last_message":"최근 회신"}"""
        fun nextPage(query: String) = headersOf(
            HttpHeaders.ContentType to listOf("application/json"),
            HttpHeaders.Link to listOf("""<https://knulms.kongju.ac.kr/api/v1/conversations?$query>; rel="next""""),
        )
        val engine = MockEngine { request ->
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            when (request.url.encodedPath) {
                "/api/v1/users/self/profile" -> respond("""{"id":1,"login_id":"student"}""", headers = jsonHeaders)
                "/api/v1/conversations" -> {
                    val page = request.url.parameters["page"]
                    if (page == "2") respond("[${entry(22)},${entry(23)}]", headers = jsonHeaders)
                    else respond("[${entry(21)}]", headers = nextPage("page=2"))
                }
                "/api/v1/conversations/21", "/api/v1/conversations/22", "/api/v1/conversations/23" -> {
                    val id = request.url.encodedPath.substringAfterLast('/')
                    val body = if (id == "22") "제목이 같은 별도 쪽지" else "동일한 원문"
                    val course = if (id == "23") 8 else 7
                    assertEquals("false", request.url.parameters["auto_mark_as_read"])
                    respond("""{"id":$id,"subject":"안내","context_code":"course_$course","audience":[2,3],
                        "participants":[{"id":1,"name":"학생"},{"id":2,"name":"서영정"},{"id":3,"name":"다른 학생"}],
                        "messages":[
                            {"id":${id}3,"author_id":3,"body":"수신자 정보 없음"},
                            {"id":${id}2,"author_id":3,"body":"나에게만 보낸 회신","participating_user_ids":[3,1]},
                            {"id":${id}1,"author_id":2,"body":"$body","created_at":"2026-11-03T10:03:47Z",
                                "participating_user_ids":[2,1,3],"attachments":$files}
                        ]}""", headers = jsonHeaders)
                }
                else -> error("Unexpected request")
            }
        }
        val reader = AndroidLmsReader(client = HttpClient(engine), canvasToken = "fixture", allowWebViewSession = false)
        try {
            reader.verify("student")
            val first = reader.inboxPage(null)
            assertNull(first.entries.single().courseId)
            val second = reader.inboxPage(requireNotNull(first.nextPage))
            assertEquals(listOf(21L, 22L, 23L), (first.entries + second.entries).map { it.id })
            assertTrue(second.entries.all { it.subject == first.entries.single().subject })
            val detail = reader.openConversation(21)
            assertEquals(listOf(211L, 212L, 213L), detail.messages.map { it.id })
            assertEquals(listOf(listOf("나", "다른 학생"), listOf("나"), null), detail.messages.map { it.recipients?.map { person -> person.name } })
            assertEquals(listOf(2L, 3L), detail.replyRecipients.map { it.id })
            assertEquals(LmsInboxLatestPreview("수신자 정보 없음", null, false, "다른 학생"), reader.inboxLatestPreview(21, "안내"))
        } finally { reader.close() }
    }

    @Test fun cachedConversationStartsAtTheNewestMessageWhileTheSchoolReadIsPending() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val saved = LmsInboxConversation("쪽지 위치 확인", (1L..60L).map { id ->
            LmsInboxMessage(id, "보낸 사람", "예시 쪽지 $id", null)
        })
        var remote = CompletableDeferred<LmsInboxConversation>()
        var unreadSummary = LmsInboxUnreadSummary(3, false)
        val started = CompletableDeferred<Unit>()
        val snapshot = DevicePortalData("1234", "학생", "학과", 1,
            synced_at = 1L, lms = DeviceLmsData(emptyList(), emptyList()))
        val portal = object : DevicePortalClient {
            override fun cached(serverUrl: String, studentId: String?) = snapshot
            override fun save(serverUrl: String, value: DevicePortalData) = Unit
            override fun clear(serverUrl: String) = Unit
            override fun cancel() = Unit
            override suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit) = snapshot
            override suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit) = previous
            override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit) =
                error("The test uses the already signed-in account.")
            override suspend fun lmsSessionCookie(): String? = null
            override suspend fun cachedLmsInboxUnread(studentId: String) = unreadSummary
            override suspend fun cachedLmsConversation(studentId: String, conversationId: Long) =
                CourseListSnapshot(saved, CourseListObservation(1L))
            override suspend fun lmsConversation(studentId: String, conversationId: Long): LmsInboxConversation {
                started.complete(Unit)
                return remote.await()
            }
        }
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var controller: AppController
            scenario.onActivity { activity ->
                controller = AppController(KnuApi(http, MemorySessionStore("")), allowLocalHttp = false, devicePortal = portal)
                activity.setContent { KnuApp(controller, openUrl = {}) }
                controller.openLmsInbox(21)
            }
            try {
                withTimeout(10_000) {
                    started.await()
                    val newest = saved.messages.last().body
                    while (true) {
                        val root = instrumentation.uiAutomation.rootInActiveWindow
                        if (root != null && containsText(root, newest)) {
                            assertTrue(!containsText(root, saved.messages.first().body))
                            assertTrue(!remote.isCompleted)
                            break
                        }
                        delay(50)
                    }
                }
                val fresh = LmsInboxMessage(61L, "보낸 사람", "학교에서 새로 받은 쪽지", null)
                remote.complete(saved.copy(messages = saved.messages + fresh))
                withTimeout(10_000) {
                    while (instrumentation.uiAutomation.rootInActiveWindow
                            ?.let { containsText(it, fresh.body) } != true) delay(50)
                }

                val automation = instrumentation.uiAutomation
                val root = requireNotNull(automation.rootInActiveWindow)
                val bounds = Rect().also(root::getBoundsInScreen)
                val density = instrumentation.targetContext.resources.displayMetrics.density
                val titleBounds = requireNotNull(findTextBounds(root, "쪽지함"))
                suspend fun waitForInboxBadge(visible: Boolean) {
                    val ready = withTimeoutOrNull(5_000) {
                        while (true) {
                            val screenshot = automation.takeScreenshot()
                            if (screenshot != null) {
                                val redBadge = try {
                                    val left = bounds.right - (45 * density).toInt()
                                    val right = bounds.right - (5 * density).toInt()
                                    val top = titleBounds.centerY() - (22 * density).toInt()
                                    val bottom = titleBounds.centerY()
                                    (top until bottom step 2).any { y ->
                                        (left until right step 2).any { x ->
                                            val pixel = screenshot.getPixel(x, y)
                                            android.graphics.Color.red(pixel) > 155 && android.graphics.Color.green(pixel) < 115
                                        }
                                    }
                                } finally { screenshot.recycle() }
                                if (redBadge == visible) return@withTimeoutOrNull true
                            }
                            delay(80)
                        }
                    }
                    assertEquals("Show or clear the unread badge after synchronization", true, ready)
                }
                waitForInboxBadge(true)
                scenario.onActivity {
                    unreadSummary = LmsInboxUnreadSummary(0, false)
                    controller.lmsInboxCacheChanged("", snapshot.student_id, listChanged = true, heads = emptyMap())
                }
                waitForInboxBadge(false)
                val composer = Rect().also(requireNotNull(findDescription(root, "쪽지 입력"))::getBoundsInScreen)
                val buttonX = bounds.centerX()
                val buttonY = composer.top - (36 * density).toInt()
                fun buttonPixel(x: Int, y: Int, test: (Int) -> Boolean): Boolean {
                    val shot = automation.takeScreenshot() ?: return false
                    try {
                        val radius = (3 * density).toInt()
                        return (y - radius..y + radius).any { row ->
                            (x - radius..x + radius).any { col -> test(shot.getPixel(col, row)) }
                        }
                    } finally { shot.recycle() }
                }
                fun arrowVisible() = buttonPixel(buttonX, buttonY + (2 * density).toInt()) {
                    android.graphics.Color.red(it) < 172 && android.graphics.Color.blue(it) < 186
                }
                val downTime = SystemClock.uptimeMillis()
                for (step in 0..12) {
                    val action = when (step) {
                        0 -> MotionEvent.ACTION_DOWN
                        12 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val y = bounds.top + bounds.height() * (.36f + .34f * step / 12f)
                    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                        bounds.centerX().toFloat(), y, 0).also { it.source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                    try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
                    delay(24)
                }
                val shownAfterScroll = withTimeoutOrNull(5_000) {
                    while (!arrowVisible()) delay(80)
                    true
                }
                assertEquals("Show the latest button after scrolling", true, shownAfterScroll)
                val faded = withTimeoutOrNull(5_000) {
                    while (arrowVisible()) delay(100)
                    true
                }
                assertEquals("Fade the unbadged button after scrolling", true, faded)

                val head = LmsInboxHead("2026-12-12T12:17:40Z", 62)
                val newest = LmsInboxMessage(62L, "보낸 사람", "동기화로 확인한 새 쪽지", null)
                scenario.onActivity {
                    remote = CompletableDeferred(saved.copy(messages = saved.messages + fresh + newest, schoolHead = head))
                    controller.lmsInboxCacheChanged("", snapshot.student_id, listChanged = false, heads = mapOf(21L to head))
                }
                val jumped = withTimeoutOrNull(5_000) {
                    while (!buttonPixel(buttonX + (15 * density).toInt(), buttonY - (15 * density).toInt()) {
                            android.graphics.Color.blue(it) > android.graphics.Color.red(it) + 35
                        }) delay(80)
                    assertTrue(automation.rootInActiveWindow?.let { !containsText(it, newest.body) } == true)
                    val tapTime = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(tapTime, SystemClock.uptimeMillis(), action,
                            buttonX.toFloat(), buttonY.toFloat(), 0)
                        try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                    }
                    true
                }
                assertEquals("Show and activate the badged button on a school update", true, jumped)
                withTimeout(10_000) {
                    while (automation.rootInActiveWindow?.let { containsText(it, newest.body) } != true) delay(50)
                }
            } finally {
                scenario.onActivity { controller.close() }
            }
        }
    }

    @Test fun newMessageDialogSendsTheCheckedIndividualOption() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val course = LmsCourse(7, "테스트 과목")
        val first = LmsInboxRecipient(21, "수신자 하나")
        val second = LmsInboxRecipient(22, "수신자 둘")
        val sentDraft = CompletableDeferred<LmsInboxDraft>()
        val snapshot = DevicePortalData("1234", "학생", "학과", 1,
            synced_at = 1L, lms = DeviceLmsData(listOf(course), emptyList()))
        val portal = object : DevicePortalClient {
            override fun cached(serverUrl: String, studentId: String?) = snapshot
            override fun save(serverUrl: String, value: DevicePortalData) = Unit
            override fun clear(serverUrl: String) = Unit
            override fun cancel() = Unit
            override suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit) = snapshot
            override suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit) = previous
            override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit) =
                error("The test uses the already signed-in account.")
            override suspend fun lmsSessionCookie(): String? = null
            override suspend fun lmsInbox(studentId: String, nextPage: String?, previous: List<LmsInboxEntry>) = LmsInboxPage(emptyList())
            override suspend fun lmsCourseRecipients(
                studentId: String, courseId: Int, role: LmsRecipientRole, search: String, nextPage: String?,
            ) = LmsCourseRecipientPage(listOf(first, second), null)
            override suspend fun sendLmsMessage(studentId: String, draft: LmsInboxDraft): List<Long> {
                sentDraft.complete(draft)
                return listOf(31, 32)
            }
        }
        fun tap(bounds: Rect) {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
        }
        suspend fun tapText(label: String) {
            val bounds = withTimeout(8_000) {
                var found: Rect? = null
                while (found == null) {
                    found = instrumentation.uiAutomation.rootInActiveWindow?.let { findTextBounds(it, label) }
                    if (found == null) delay(60)
                }
                found
            }
            tap(bounds)
        }
        fun inputNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
            if (node.isEditable) listOf(node) else (0 until node.childCount).flatMap { index ->
                node.getChild(index)?.let(::inputNodes).orEmpty()
            }
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var controller: AppController
            scenario.onActivity { activity ->
                controller = AppController(KnuApi(http, MemorySessionStore("")), allowLocalHttp = false, devicePortal = portal)
                activity.setContent { KnuApp(controller, openUrl = {}) }
                controller.openLmsInbox()
            }
            try {
                withTimeout(8_000) {
                    while (true) {
                        val root = instrumentation.uiAutomation.rootInActiveWindow
                        val compose = root?.let { findDescription(it, "새 쪽지") }
                        if (compose != null) {
                            tap(Rect().also(compose::getBoundsInScreen))
                            break
                        }
                        delay(60)
                    }
                }
                tapText("과목 선택")
                tapText(course.course_name)
                tapText("받는 사람 선택")
                tapText(first.name)
                tapText(second.name)
                tapText("2명 선택 완료")
                tapText("개별 메시지로 보내기")
                val fields = withTimeout(8_000) {
                    while (true) {
                        val nodes = instrumentation.uiAutomation.rootInActiveWindow?.let(::inputNodes).orEmpty()
                        if (nodes.size == 2) return@withTimeout nodes
                        delay(60)
                    }
                    error("The compose fields did not appear")
                }
                for ((field, value) in fields.zip(listOf("테스트 제목", "테스트 본문"))) {
                    assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                    }))
                }
                tapText("보내기")
                val submitted = withTimeout(8_000) { sentDraft.await() }
                assertTrue(submitted.sendIndividually)
                assertEquals(listOf(first, second), submitted.recipients)
            } finally { scenario.onActivity { controller.close() } }
        }
    }

    @Test fun liveInboxListsSchoolConversations() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveLmsInbox") == "true")
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val portal = AndroidPortalClient(context)
        val page = coroutineScope {
            val courses = async { portal.refreshLmsCourses(server, account.student_id) }
            val inbox = portal.lmsInbox(account.student_id, null)
            courses.await()
            inbox
        }
        assertTrue(page.entries.isNotEmpty())
        assertTrue(page.entries.all { it.id > 0 })

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: PickViewModel
            scenario.onActivity {
                it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                model = ViewModelProvider(it)[PickViewModel::class.java]
            }
            withTimeout(10_000) { model.controller.state.first { it.authenticated } }
            val automation = instrumentation.uiAutomation
            suspend fun button(label: String): AccessibilityNodeInfo = requireNotNull(
                withTimeoutOrNull(10_000) {
                    var node = automation.rootInActiveWindow?.let { findDescription(it, label) }
                    while (node == null || !node.isVisibleToUser) {
                        delay(70)
                        node = automation.rootInActiveWindow?.let { findDescription(it, label) }
                    }
                    node
                }
            ) { "Missing button: $label" }
            button("최근 알림")
            scenario.onActivity { model.controller.selectLmsTab("tasks") }
            assertTrue(button("메뉴 열기").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            button("메뉴 닫기")
            val courseMenu = requireNotNull(withTimeoutOrNull(10_000) {
                var node = automation.rootInActiveWindow?.let { findTextNode(it, "강의") }
                while (node == null || !node.isVisibleToUser) {
                    delay(70)
                    node = automation.rootInActiveWindow?.let { findTextNode(it, "강의") }
                }
                generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
            }) { "Missing drawer destination: 강의" }
            assertTrue(courseMenu.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue("Reset to courses on entry from the drawer",
                withTimeoutOrNull(10_000) { model.controller.state.first { it.lmsTab == "courses" } } != null)
            val coursesShown = withTimeoutOrNull(10_000) {
                while (automation.rootInActiveWindow?.let { containsText(it, "수강 과목") } != true) delay(70)
                true
            }
            assertEquals("Show the course list directly from the drawer", true, coursesShown)
            assertEquals("courses", model.controller.state.value.lmsTab)
            assertNull(automation.rootInActiveWindow?.let { findDescription(it, "최근 알림") })
            val todoButton = button("할 일 목록")
            val inboxButton = button("쪽지함")
            val todoBounds = Rect().also(todoButton::getBoundsInScreen)
            val inboxBounds = Rect().also(inboxButton::getBoundsInScreen)
            assertEquals(todoBounds.centerY(), inboxBounds.centerY())
            assertTrue(todoBounds.centerX() < inboxBounds.centerX())
            assertTrue(todoButton.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue("Open the task list from its icon",
                withTimeoutOrNull(10_000) { model.controller.state.first { it.lmsTab == "tasks" } } != null)
            assertTrue(button("강의 목록으로 돌아가기").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue("Return to the course list",
                withTimeoutOrNull(10_000) { model.controller.state.first { it.lmsTab == "courses" } } != null)
            assertTrue(button("쪽지함").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            withTimeout(20_000) {
                while (true) {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    val first = page.entries.first()
                    if (root != null && containsText(root, lmsInboxSubject(first.subject))) break
                    delay(200)
                }
            }
            withTimeout(30_000) { model.controller.state.first { !it.lmsInboxRefreshing } }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                coroutineScope {
                    val queuedRead = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(30_000) { model.controller.state.first { it.lmsInboxRefreshing } }
                    }
                    AndroidLmsBackground.trackInboxRead(server, account.student_id) {
                        withTimeout(10_000) {
                            model.controller.state.first { it.lmsInboxBackgroundRefreshing }
                            val subject = lmsInboxSubject(page.entries.first().subject)
                            while (true) {
                                val root = instrumentation.uiAutomation.rootInActiveWindow
                                val bounds = root?.let { findTextBounds(it, subject) }
                                if (bounds != null) {
                                    val density = context.resources.displayMetrics.density
                                    val x = bounds.centerX().toFloat()
                                    val y = bounds.centerY().toFloat()
                                    val downTime = SystemClock.uptimeMillis()
                                    for (step in 0..9) {
                                        val action = when (step) {
                                            0 -> MotionEvent.ACTION_DOWN
                                            9 -> MotionEvent.ACTION_UP
                                            else -> MotionEvent.ACTION_MOVE
                                        }
                                        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                                            action, x, y + 32 * step * density, 0)
                                        try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                                        delay(17)
                                    }
                                    break
                                }
                                delay(100)
                            }
                        }
                        delay(300)
                        assertTrue(!queuedRead.isCompleted)
                    }
                    queuedRead.await()
                }
                withTimeout(30_000) {
                    model.controller.state.first { !it.lmsInboxBackgroundRefreshing && !it.lmsInboxRefreshing }
                }
            }
        }
    }

    private fun containsText(node: AccessibilityNodeInfo, text: String): Boolean =
        findTextBounds(node, text) != null

    private fun findDescription(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (node.contentDescription?.toString() == label) return node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findDescription(it, label)?.let { match -> return match } }
        }
        return null
    }

    private fun findTextBounds(node: AccessibilityNodeInfo, text: String): Rect? {
        return findTextNode(node, text)?.let { Rect().also(it::getBoundsInScreen) }
    }

    private fun findTextNode(node: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        if (node.text?.toString() == text) return node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findTextNode(it, text)?.let { match -> return match } }
        }
        return null
    }
}
