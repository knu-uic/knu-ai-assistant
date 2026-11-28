package kr.ac.kongju.knupick

import android.os.SystemClock
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CounselingAdvisors
import kr.ac.kongju.knupick.data.CounselingOptions
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingRecord
import kr.ac.kongju.knupick.data.PortalWriteStage
import org.json.JSONObject

/** One on-demand conversation with the school's counseling forms. */
internal class SchoolCounselingFlow(private val task: SchoolCounselingRequest) {
    private enum class Step { OpenInquiry, InquirySearch, InquiryRead, HistorySearch, ReadHistory, OpenHistoryDetail, ReadHistoryDetail,
        OpenForm, OpenAdvisors, ReadAdvisors,
        SetMode, ReadOptions, Prepare, Save, Confirm }

    private val application = when (task) {
        is SchoolCounselingRequest.Submit -> task.application
        is SchoolCounselingRequest.Verify -> task.application
        else -> null
    }
    private val options = task as? SchoolCounselingRequest.Options
    private val historyRequest = task as? SchoolCounselingRequest.History
    private val prefetch = historyRequest?.prefetch
    private var history: PortalCounselingHistory? = null
    private val pendingDetails = mutableListOf<PortalCounselingRecord>()
    private var detailRecord: PortalCounselingRecord? = null
    private var step = if (application != null || task is SchoolCounselingRequest.History) Step.OpenInquiry else Step.OpenForm
    private var stepStarted = SystemClock.elapsedRealtime()
    private var started = stepStarted
    private var priorMatches = (task as? SchoolCounselingRequest.Verify)?.priorMatches ?: 0
    var dispatched = false
        private set
    val awaitingConfirmation get() = dispatched && step in setOf(Step.Save, Step.Confirm)
    val submissionStage: PortalWriteStage?
        get() = when {
            task !is SchoolCounselingRequest.Submit -> null
            !dispatched -> PortalWriteStage.FindingTarget
            awaitingConfirmation -> PortalWriteStage.Sending
            else -> PortalWriteStage.Confirming
        }
    var result: SchoolCounselingResult? = null
        private set
    var error: String? = null
        private set

    private fun next(step: Step) {
        this.step = step
        stepStarted = SystemClock.elapsedRealtime()
    }

    fun begin() { started = SystemClock.elapsedRealtime(); stepStarted = started }

    private fun nextHistoryDetail() {
        val preferred = prefetch?.preferredKey()
        val priority = if (preferred == null) -1 else pendingDetails.indexOfFirst { it.portal_key == preferred }
        detailRecord = if (pendingDetails.isEmpty()) null else pendingDetails.removeAt(maxOf(0, priority))
        if (detailRecord != null) next(Step.OpenHistoryDetail)
        else result = SchoolCounselingResult(history = requireNotNull(history))
    }

    fun command(): JSONObject {
        val elapsed = SystemClock.elapsedRealtime() - stepStarted
        if (step in setOf(Step.Save, Step.Confirm) && elapsed > 12_000) next(Step.OpenInquiry)
        if (history != null && (elapsed > 15_000 || SystemClock.elapsedRealtime() - started > 240_000)) {
            result = SchoolCounselingResult(history = history)
        } else if (history == null && SystemClock.elapsedRealtime() - started > 95_000) {
            if (dispatched || task is SchoolCounselingRequest.Verify) result = SchoolCounselingResult()
            else error = "학교 포털의 상담 화면이 응답하지 않았습니다. 다시 시도해 주세요."
        }
        val command = when (step) {
            Step.OpenInquiry -> JSONObject().put("op", "open_menu").put("menu", "1000000249")
            Step.OpenForm -> JSONObject().put("op", "open_menu").put("menu", "1000000248")
            else -> JSONObject().put("op", step.name)
        }
        if (step !in setOf(Step.OpenInquiry, Step.OpenForm)) {
            if (application != null) command.put("application", JSONObject(Json.encodeToString(application)))
            command.put("advisor", options?.advisor?.name ?: application?.advisor)
                .put("department", options?.advisor?.department ?: application?.advisor_department)
                .put("mode", options?.mode ?: application?.mode)
                .put("advisor_id", options?.advisor?.portal_id ?: application?.advisor_portal_id)
            val source = options?.advisor?.source ?: application?.advisor_source
            if (source != null) command.put("advisor_source", Json.encodeToString(source).removeSurrounding("\""))
            if (task is SchoolCounselingRequest.Search) command.put("name_query", task.name)
            if (historyRequest != null && step == Step.HistorySearch) {
                command.put("from", historyRequest.from).put("to", historyRequest.to)
            }
            if (historyRequest != null && step in setOf(Step.OpenHistoryDetail, Step.ReadHistoryDetail)) {
                command.put("portal_key", detailRecord?.portal_key ?: historyRequest.portalKey)
            }
        }
        return command
    }

    suspend fun accept(command: JSONObject, value: JSONObject): Boolean {
        val operation = command.optString("op")
        if (if (operation == "open_menu") {
                when (step) {
                    Step.OpenInquiry -> command.optString("menu") != "1000000249"
                    Step.OpenForm -> command.optString("menu") != "1000000248"
                    else -> true
                }
            } else operation != step.name) return false
        val problem = value.optString("error")
        if (problem.isNotEmpty()) {
            if (prefetch != null && detailRecord != null) {
                prefetch.onDetail(requireNotNull(detailRecord), null)
                nextHistoryDetail()
            } else if (dispatched) next(Step.OpenInquiry)
            else error = when (problem) {
                "advisor_unavailable" -> "선택한 교수를 확인할 수 없습니다. 교수 목록을 다시 불러와 주세요."
                "advisor_search_failed" -> "학교 포털에서 교수 이름을 검색하지 못했습니다. 다시 시도해 주세요."
                "history_search_failed" -> "학교 포털에서 상담 내역을 불러오지 못했습니다. 다시 시도해 주세요."
                "invalid_history_range" -> "상담 조회 기간을 확인해 주세요."
                "history_detail_missing" -> "포털에서 해당 상담 기록을 찾지 못했습니다. 목록을 다시 조회해 주세요."
                "history_detail_failed" -> "학교 포털에서 상담 내용을 불러오지 못했습니다. 다시 시도해 주세요."
                "slot_unavailable" -> "선택한 시간이 예약 목록에서 사라졌습니다. 예약 가능 시간을 다시 확인해 주세요."
                "topics_unavailable" -> "선택 가능한 상담 주제가 바뀌었습니다. 다시 조회해 주세요."
                else -> "포털 상담 신청서를 확인하지 못했습니다. 입력 내용을 다시 확인해 주세요."
            }
            return true
        }
        when (step) {
            Step.OpenInquiry -> if (value.optBoolean("menu_opened")) {
                next(if (task is SchoolCounselingRequest.History) Step.HistorySearch else Step.InquirySearch)
            } else return false
            Step.HistorySearch -> if (value.optBoolean("searched")) {
                next(if ((task as SchoolCounselingRequest.History).portalKey == null) Step.ReadHistory else Step.OpenHistoryDetail)
            } else return false
            Step.ReadHistory -> {
                if (!value.has("items")) return false
                value.put("success", true)
                val list = Json.decodeFromString<PortalCounselingHistory>(value.toString())
                if (prefetch == null) result = SchoolCounselingResult(history = list)
                else {
                    history = list
                    pendingDetails += prefetch.onHistory(list)
                    nextHistoryDetail()
                }
            }
            Step.OpenHistoryDetail -> if (value.optBoolean("opened")) next(Step.ReadHistoryDetail) else return false
            Step.ReadHistoryDetail -> {
                val detail = value.optJSONObject("detail") ?: return false
                detail.put("success", true)
                val record = Json.decodeFromString<PortalCounselingDetail>(detail.toString())
                if (prefetch == null) result = SchoolCounselingResult(detail = record)
                else {
                    prefetch.onDetail(requireNotNull(detailRecord), record)
                    nextHistoryDetail()
                }
            }
            Step.InquirySearch -> if (value.optBoolean("searched")) next(Step.InquiryRead) else return false
            Step.InquiryRead -> {
                if (!value.has("matches")) return false
                val count = value.getInt("matches")
                if (dispatched || task is SchoolCounselingRequest.Verify) {
                    if (count <= priorMatches && SystemClock.elapsedRealtime() - stepStarted < 8_000) return false
                    result = SchoolCounselingResult(submitted = count > priorMatches)
                } else {
                    priorMatches = count
                    next(Step.OpenForm)
                }
            }
            Step.OpenForm -> if (value.optBoolean("menu_opened")) next(Step.OpenAdvisors) else return false
            Step.OpenAdvisors -> if (value.optBoolean("opened")) next(Step.ReadAdvisors) else return false
            Step.ReadAdvisors -> {
                if (task is SchoolCounselingRequest.Directory || task is SchoolCounselingRequest.Search) {
                    if (!value.has("advisors")) return false
                    value.put("success", true)
                    result = SchoolCounselingResult(advisors = Json.decodeFromString<CounselingAdvisors>(value.toString()))
                } else if (value.optBoolean("selected")) next(Step.SetMode) else return false
            }
            Step.SetMode -> if (value.optBoolean("set")) next(if (options != null) Step.ReadOptions else Step.Prepare) else return false
            Step.ReadOptions -> {
                if (!value.has("topics")) return false
                value.put("success", true)
                result = SchoolCounselingResult(options = Json.decodeFromString<CounselingOptions>(value.toString()))
            }
            Step.Prepare -> {
                if (!value.optBoolean("ready")) return false
                try {
                    dispatched = (task as SchoolCounselingRequest.Submit).beforeDispatch(priorMatches)
                    if (dispatched) next(Step.Save) else result = SchoolCounselingResult()
                } catch (_: Exception) {
                    error = "휴대폰에 신청 기록을 저장하지 못했습니다. 다시 시도해 주세요."
                }
            }
            Step.Save -> if (value.optBoolean("saving")) next(Step.Confirm) else return false
            Step.Confirm -> if (value.optBoolean("confirmed")) next(Step.OpenInquiry) else return false
        }
        return true
    }

    fun portalConfirmed() {
        if (awaitingConfirmation) next(Step.OpenInquiry)
    }

}
