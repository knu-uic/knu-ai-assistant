package kr.ac.kongju.knupick

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kr.ac.kongju.knupick.data.CounselingAdvisor
import kr.ac.kongju.knupick.data.CounselingAdvisorSource
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingRecord
import kr.ac.kongju.knupick.data.PortalCounselingSelection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SchoolCounselingFlowTest {
    private val application = CounselingApplication(
        "김상담", "visit", "수강 상담", "수강 계획을 상의합니다.", listOf("학업"), "2026-12-04", "9:00 ~ 9:30",
    )

    private fun SchoolCounselingFlow.reply(expected: String, value: String) {
        val command = command()
        assertEquals(expected, command.getString("op"))
        if (isWriteCommand(command)) assertTrue(issueWrite(command))
        assertTrue(runBlocking { accept(command, JSONObject(value)) })
    }

    @Test fun submitPersistsTheReceiptBaselineBeforeSaving() {
        val prior = mutableListOf<CounselingReceiptBaseline>()
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Submit(application) {
            prior.add(it)
        })
        flow.prepareSubmission()
        assertEquals(listOf(CounselingReceiptBaseline("777", setOf("existing"))), prior)
        assertTrue(flow.dispatched)
        flow.reply("Save", """{"saving":true}""")
        flow.reply("ConfirmReady", """{"ready":true}""")
        flow.reply("Confirm", """{"confirmed":true}""")
        assertEquals("1000000249", flow.command().getString("menu"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("InquirySearch", """{"searched":true}""")
        flow.reply("InquiryRead", """{"receipt_keys":["existing","new"]}""")
        assertEquals("new", flow.result?.receiptKey)
        assertEquals(1, prior.size)
    }

    private fun SchoolCounselingFlow.prepareSubmission() {
        assertTrue(usesSharedInquiryTab)
        reply("open_menu", """{"menu_opened":true}""")
        reply("InquirySearch", """{"searched":true}""")
        reply("InquiryRead", """{"receipt_keys":["existing"]}""")
        assertFalse(usesSharedInquiryTab)
        reply("open_menu", """{"menu_opened":true}""")
        reply("OpenAdvisors", """{"opened":true}""")
        reply("ReadAdvisors", """{"selected":true}""")
        reply("SetMode", """{"set":true,"advisor_id":"777"}""")
        reply("Prepare", """{"ready":true}""")
    }

    @Test fun aLostWriteResponseOnlyOpensTheReceiptInquiry() {
        for (lost in listOf("Save", "Confirm")) {
            val flow = SchoolCounselingFlow(SchoolCounselingRequest.Submit(application) { true })
            flow.prepareSubmission()
            if (lost == "Confirm") {
                flow.reply("Save", """{"saving":true}""")
                flow.reply("ConfirmReady", """{"ready":true}""")
            }
            val write = flow.command()
            assertEquals(lost, write.getString("op"))
            assertTrue(flow.issueWrite(write))
            assertFalse(flow.issueWrite(write))
            assertFalse(runBlocking { flow.accept(write, JSONObject()) })
            assertEquals("1000000249", flow.command().getString("menu"))
            assertFalse(flow.acceptNativeConfirmation())
            assertTrue(flow.usesSharedInquiryTab)
            flow.reply("open_menu", """{"menu_opened":true}""")
            flow.reply("InquirySearch", """{"searched":true}""")
            flow.reply("InquiryRead", """{"receipt_keys":["existing","new"]}""")
            assertEquals("new", flow.result?.receiptKey)
        }
    }

    @Test fun generalSearchOnlyReadsAdvisorsFromThePicker() {
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Search("김상"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("OpenAdvisors", """{"opened":true}""")
        assertEquals("김상", flow.command().getString("name_query"))
        flow.reply("ReadAdvisors", """{"advisors":[{"name":"김상담","source":"general","portal_id":"777"}]}""")
        val advisor = flow.result?.advisors?.advisors?.single()
        assertEquals(CounselingAdvisorSource.General, advisor?.source)
        assertEquals("777", advisor?.portal_id)
        assertFalse(flow.dispatched)
    }

    @Test fun historyUsesTheSelectedRangeAndNeverStartsTheWriteFlow() {
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.History("2022-01-01", "2026-11-27"))
        assertEquals("1000000249", flow.command().getString("menu"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        assertEquals("2022-01-01", flow.command().getString("from"))
        assertEquals("2026-11-27", flow.command().getString("to"))
        flow.reply("HistorySearch", """{"searched":true}""")
        flow.reply("ReadHistory", """
            {"from":"2022-01-01","to":"2026-11-27","items":[{"advisor":"포털 교수","status":"완료","result_confirmed":true}]}
        """.trimIndent())
        assertEquals("포털 교수", flow.result?.history?.items?.single()?.advisor)
        assertFalse(flow.dispatched)
    }

    @Test fun cancellationSetupVerifiesTheExactRecordBeforeTheWriteIsAllowed() {
        val selection = PortalCounselingSelection(
            PortalCounselingRecord("교수", status = "신청", portal_key = """["P","101","7",""]"""),
            "2026-01-01", "2026-12-10",
        )
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Cancellation(selection) {
            error("Read preparation cannot dispatch a cancellation")
        })
        flow.reply("open_menu", """{"menu_opened":true}""")
        assertEquals(selection.from, flow.command().getString("from"))
        assertEquals(selection.to, flow.command().getString("to"))
        flow.reply("HistorySearch", """{"searched":true}""")
        assertEquals(selection.record.portal_key, flow.command().getString("portal_key"))
        flow.reply("CheckCancellation", """{"cancellation_status":"applied"}""")
        flow.reply("OpenHistoryDetail", """{"opened":true}""")
        flow.reply("PrepareCancellation", """{"ready":true}""")
        assertEquals(CounselingCancellationObservation.Ready, flow.result?.cancellation)
        assertFalse(flow.dispatched)
    }

    @Test fun aDispatchedCancellationOnlyChecksTheExactRecordsFreshHistory() {
        val selection = PortalCounselingSelection(
            PortalCounselingRecord("교수", status = "신청", portal_key = """["P","101","7",""]"""),
            "2026-01-01", "2026-12-10",
        )
        for ((status, expected) in listOf(
            "missing" to CounselingCancellationObservation.Removed,
            "canceled" to CounselingCancellationObservation.Canceled,
            "applied" to CounselingCancellationObservation.Unchanged,
        )) {
            val flow = SchoolCounselingFlow(SchoolCounselingRequest.Cancellation(selection))
            flow.reply("open_menu", """{"menu_opened":true}""")
            flow.reply("HistorySearch", """{"searched":true}""")
            assertEquals(selection.record.portal_key, flow.command().getString("portal_key"))
            flow.reply("CheckCancellation", """{"cancellation_status":"$status"}""")
            assertEquals(expected, flow.result?.cancellation)
            assertFalse(flow.dispatched)
        }
    }

    @Test fun confirmedCancellationUpdatesOnlyTheMatchingCachedRecord() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "cancellation-${UUID.randomUUID()}"
        val cache = AndroidCounselingHistoryCache(context, server, "student")
        val selected = PortalCounselingRecord("같은 교수", status = "신청", portal_key = "first")
        val other = selected.copy(portal_key = "other")
        val saved = PortalCounselingHistory(true, from = "2026-01-01", to = "2026-12-10", items = listOf(selected, other))
        cache.saveHistory(saved)
        val detail = PortalCounselingDetail(true, title = "제목")
        cache.saveDetail(selected, detail)
        cache.saveDetail(other, detail)
        cache.confirmCancellation("first", removed = false)
        assertEquals(listOf(selected.copy(status = "취소"), other), cache.history()?.items)
        assertNull(cache.detail(selected))
        assertEquals(detail, cache.detail(other))
        cache.confirmCancellation("first", removed = true)
        assertEquals(listOf(other), cache.history()?.items)
        assertEquals(saved.from, cache.history()?.from)
        assertEquals(saved.to, cache.history()?.to)
    }

    @Test fun historyFilesKeepTheLastQueryAndOlderRecordsAndIsolateAccounts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "history-${UUID.randomUUID()}"
        val record = PortalCounselingRecord("교수", counseling_date = "2023-05-07", status = "완료", portal_key = "key")
        val first = PortalCounselingHistory(true, from = "2022-01-01", to = "2026-11-27", items = listOf(record))
        val empty = first.copy(from = "2025-01-01", items = emptyList())
        val detail = PortalCounselingDetail(true, reply = "상담 내용")
        val cache = AndroidCounselingHistoryCache(context, server, "first")
        assertNull(cache.history())
        cache.saveHistory(first)
        cache.saveDetail(record, detail)
        cache.saveHistory(empty)
        val reopened = AndroidCounselingHistoryCache(context, server, "first")
        val stored = requireNotNull(reopened.history())
        assertEquals(empty.from, stored.from)
        assertTrue(stored.items.isEmpty())
        assertEquals(listOf(record), stored.stored_records?.map { it.record })
        assertEquals(detail, reopened.detail(record))
        assertNull(reopened.detail(record.copy(status = "취소")))
        assertNull(reopened.detail(record.copy(portal_key = "another-row")))
        val other = AndroidCounselingHistoryCache(context, server, "second")
        assertNull(other.history())
        assertNull(other.detail(record))
    }

    @Test fun theCounselingFifoEvictsTheOldestSummaryAndItsDetail() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = AndroidCounselingHistoryCache(context, "history-${UUID.randomUUID()}", "student")
        val start = java.time.LocalDate.parse("2026-01-01")
        val rows = List(51) { index ->
            PortalCounselingRecord("교수 $index", counseling_date = start.plusDays(index.toLong()).toString(), portal_key = "$index")
        }
        val first = PortalCounselingHistory(true, from = "2026-01-01", to = "2026-02-19", items = rows.take(50))
        cache.saveHistory(first)
        val detail = PortalCounselingDetail(true, reply = "상담 내용")
        cache.saveDetail(rows.first(), detail)
        cache.saveDetail(rows[1], detail)
        cache.saveHistory(PortalCounselingHistory(true, from = "2026-02-20", to = "2026-02-20", items = listOf(rows.last())))
        val stored = requireNotNull(cache.history())
        assertEquals(rows.takeLast(50), stored.stored_records?.map { it.record })
        assertEquals(listOf(rows.last()), stored.items)
        assertNull(cache.detail(rows.first()))
        assertEquals(detail, cache.detail(rows[1]))
        cache.saveDetail(rows.first(), detail)
        assertNull(cache.detail(rows.first()))
    }

    @Test fun historyPublishesBeforeFetchingMissingDetailsInTheSameFlow() {
        var published: PortalCounselingHistory? = null
        val observed = mutableListOf<Pair<String?, String?>>()
        val prefetch = SchoolCounselingRequest.HistoryPrefetch(
            onHistory = { history ->
                published = history
                history.items.filterNot { it.portal_key == "cached" }
            },
            onDetail = { record, detail -> observed += record.portal_key to detail?.reply },
            preferredKey = { "preferred" },
        )
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.History(null, null, prefetch = prefetch))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("HistorySearch", """{"searched":true}""")
        flow.reply("ReadHistory", """
            {"from":"2026-01-01","to":"2026-11-27","items":[
                {"advisor":"기존","portal_key":"cached"},{"advisor":"다음","portal_key":"next"},{"advisor":"선택","portal_key":"preferred"}
            ]}
        """.trimIndent())
        assertEquals(3, published?.items?.size)
        assertNull(flow.result)
        assertEquals("preferred", flow.command().getString("portal_key"))
        flow.reply("OpenHistoryDetail", """{"opened":true}""")
        runBlocking { flow.inquiryOpened(JSONObject("""{"menu_opened":true}""")) }
        flow.reply("HistorySearch", """{"searched":true}""")
        assertEquals("preferred", flow.command().getString("portal_key"))
        assertEquals(1, flow.historyProgress)
        flow.reply("OpenHistoryDetail", """{"opened":true}""")
        flow.reply("ReadHistoryDetail", """{"error":"history_detail_failed"}""")
        assertEquals("next", flow.command().getString("portal_key"))
        flow.reply("OpenHistoryDetail", """{"opened":true}""")
        flow.reply("ReadHistoryDetail", """{"detail":{"reply":"답변"}}""")
        assertEquals(listOf("preferred" to null, "next" to "답변"), observed)
        assertEquals(published, flow.result?.history)
    }

    @Test fun advisorCachePersistsFullAndEmptyListsForOnlyTheirOwner() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "test-${UUID.randomUUID()}"
        val first = AndroidCounselingAdvisorCache(context, server, "first")
        val second = AndroidCounselingAdvisorCache(context, server, "second")
        val otherServer = AndroidCounselingAdvisorCache(context, "other-$server", "first")
        val advisors = (1..13).map { CounselingAdvisor("교수 $it", source = CounselingAdvisorSource.Department, portal_id = "$it") }
        assertNull(first.read())
        first.write(advisors)
        assertEquals(advisors, AndroidCounselingAdvisorCache(context, server, "first").read())
        assertNull(second.read())
        assertNull(otherServer.read())
        first.write(emptyList())
        assertEquals(emptyList<CounselingAdvisor>(), first.read())
    }

    @Test fun receiptRetryUsesTheInquiryMenuFromItsFirstStep() {
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Verify(application, CounselingReceiptBaseline("777", setOf("existing"))))
        assertEquals("1000000249", flow.command().getString("menu"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("InquirySearch", """{"searched":true}""")
        assertEquals("777", flow.command().getString("advisor_id"))
        assertFalse(runBlocking { flow.accept(flow.command(), JSONObject("""{"receipt_keys":["existing"]}""")) })
        assertFalse(runBlocking { flow.accept(flow.command(), JSONObject("""{"receipt_keys":["new-a","new-b"]}""")) })
        assertNull(flow.result)
        // The new exact key still proves the receipt if an older row has been removed.
        flow.reply("InquiryRead", """{"receipt_keys":["new"]}""")
        assertEquals("new", flow.result?.receiptKey)
        assertFalse(flow.dispatched)
    }

    @Test fun reopenedLocalJournalKeepsOneWriteAndScopesItToTheStudent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "test-${UUID.randomUUID()}"
        val initial = AndroidCounselingJournal(context, server, "first")
        val original = application.copy(topics = listOf("학업", "진로"), advisor_portal_id = "777")
        val reversed = original.copy(topics = listOf("진로", "학업"), time = "9:00~9:30")
        val canonical = AndroidCounselingJournal.normalize(original)
        val id = AndroidCounselingJournal.id(canonical)
        assertEquals(id, AndroidCounselingJournal.id(AndroidCounselingJournal.normalize(reversed)))
        assertEquals(id, AndroidCounselingJournal.id(canonical.copy(advisor_source = CounselingAdvisorSource.General)))
        val otherAdvisor = canonical.copy(advisor_portal_id = "778")
        assertNotEquals(id, AndroidCounselingJournal.id(otherAdvisor))
        val entry = AndroidCounselingJournal.Entry(id, canonical, baseline = CounselingReceiptBaseline("777", setOf("earlier")))
        assertTrue(initial.dispatch(entry))
        val reopened = AndroidCounselingJournal(context, server, "first")
        assertFalse(reopened.dispatch(entry))
        assertEquals("verification_required", reopened.entries().single().status())
        assertTrue(AndroidCounselingJournal(context, server, "second").entries().isEmpty())
        assertTrue(reopened.hasPendingReceiptFor(canonical.copy(topics = listOf("다른 주제")), "777"))
        assertFalse(reopened.hasPendingReceiptFor(otherAdvisor, "778"))
        val otherEntry = AndroidCounselingJournal.Entry(AndroidCounselingJournal.id(otherAdvisor), otherAdvisor)
        assertNull(reopened.entryFor(otherAdvisor))
        assertTrue(reopened.dispatch(otherEntry))
        assertTrue(reopened.markSubmitted(id, "receipt-a"))
        assertFalse(reopened.markSubmitted(otherEntry.id, "receipt-a"))
        assertEquals("receipt-a", initial.entryFor(canonical)?.receiptKey)
        assertEquals("submitted", initial.entryFor(canonical)?.status())
    }

    @Test fun aLegacyCountOnlyEntryKeepsItsDispatchRecordAndOriginalAdvisor() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val journal = AndroidCounselingJournal(context, "legacy-${UUID.randomUUID()}", "student")
        val original = application.copy(advisor_portal_id = "777")
        val oldId = AndroidCounselingJournal.id(original.copy(advisor_portal_id = null))
        val previous = AndroidCounselingJournal.Entry(oldId, original, priorMatches = 1)
        assertTrue(journal.dispatch(previous))
        assertEquals(previous, journal.entryFor(original))
        assertNull(journal.entryFor(original.copy(advisor_portal_id = "778")))
        assertNull(journal.entryFor(original)?.baseline)

        val unassigned = application.copy(title = "이전 신청")
        assertTrue(journal.dispatch(AndroidCounselingJournal.Entry(AndroidCounselingJournal.id(unassigned), unassigned,
            priorMatches = 0, submitted = true)))
        val assigned = unassigned.copy(advisor_portal_id = "778")
        assertNull(journal.entryFor(assigned))
        assertTrue(journal.hasUnidentifiedDispatchFor(assigned))
    }
}
