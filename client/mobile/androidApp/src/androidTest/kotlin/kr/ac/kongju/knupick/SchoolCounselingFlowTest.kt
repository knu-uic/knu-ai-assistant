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
        assertTrue(runBlocking { accept(command, JSONObject(value)) })
    }

    @Test fun submitPersistsTheReceiptBaselineBeforeSaving() {
        val prior = mutableListOf<Int>()
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Submit(application) {
            prior.add(it)
        })
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("InquirySearch", """{"searched":true}""")
        flow.reply("InquiryRead", """{"matches":1}""")
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("OpenAdvisors", """{"opened":true}""")
        flow.reply("ReadAdvisors", """{"selected":true}""")
        flow.reply("SetMode", """{"set":true}""")
        assertTrue(prior.isEmpty())
        flow.reply("Prepare", """{"ready":true}""")
        assertEquals(listOf(1), prior)
        assertTrue(flow.dispatched)
        flow.reply("Save", """{"saving":true}""")
        flow.reply("Confirm", """{"confirmed":true}""")
        assertEquals("1000000249", flow.command().getString("menu"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("InquirySearch", """{"searched":true}""")
        flow.reply("InquiryRead", """{"matches":2}""")
        assertTrue(flow.result?.submitted == true)
        assertEquals(listOf(1), prior)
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
        val flow = SchoolCounselingFlow(SchoolCounselingRequest.Verify(application, 1))
        assertEquals("1000000249", flow.command().getString("menu"))
        flow.reply("open_menu", """{"menu_opened":true}""")
        flow.reply("InquirySearch", """{"searched":true}""")
        assertFalse(runBlocking { flow.accept(flow.command(), JSONObject("""{"matches":1}""")) })
        assertNull(flow.result)
        flow.reply("InquiryRead", """{"matches":2}""")
        assertTrue(flow.result?.submitted == true)
        assertFalse(flow.dispatched)
    }

    @Test fun reopenedLocalJournalKeepsOneWriteAndScopesItToTheStudent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = "test-${UUID.randomUUID()}"
        val initial = AndroidCounselingJournal(context, server, "first")
        val original = application.copy(topics = listOf("학업", "진로"))
        val reversed = original.copy(topics = listOf("진로", "학업"), time = "9:00~9:30")
        val canonical = AndroidCounselingJournal.normalize(original)
        val id = AndroidCounselingJournal.id(canonical)
        assertEquals(id, AndroidCounselingJournal.id(AndroidCounselingJournal.normalize(reversed)))
        assertEquals(id, AndroidCounselingJournal.id(canonical.copy(
            advisor_source = CounselingAdvisorSource.General, advisor_portal_id = "777",
        )))
        val entry = AndroidCounselingJournal.Entry(id, canonical, 1)
        assertTrue(initial.dispatch(entry))
        val reopened = AndroidCounselingJournal(context, server, "first")
        assertFalse(reopened.dispatch(entry))
        assertEquals("verification_required", reopened.entries().single().status())
        assertTrue(AndroidCounselingJournal(context, server, "second").entries().isEmpty())
        reopened.markSubmitted(id)
        assertEquals("submitted", initial.entries().single().status())
    }
}
