package kr.ac.kongju.knupick

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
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
        CheckCancellation, PrepareCancellation,
        OpenForm, OpenAdvisors, ReadAdvisors,
        SetMode, ReadOptions, Prepare, Save, ConfirmReady, Confirm }

    private val application = when (task) {
        is SchoolCounselingRequest.Submit -> task.application
        is SchoolCounselingRequest.Verify -> task.application
        else -> null
    }
    private val options = task as? SchoolCounselingRequest.Options
    private val historyRequest = task as? SchoolCounselingRequest.History
    private val cancellation = task as? SchoolCounselingRequest.Cancellation
    private val prefetch = historyRequest?.prefetch
    private var history: PortalCounselingHistory? = null
    private val pendingDetails = mutableListOf<PortalCounselingRecord>()
    private var detailRecord: PortalCounselingRecord? = null
    private var step = if (application != null || historyRequest != null || cancellation != null) Step.OpenInquiry else Step.OpenForm
    private var stepStarted = SystemClock.elapsedRealtime()
    private var started = stepStarted
    private var existingKeys: Set<String> = emptySet()
    private var advisorId: String? = null
    private var receiptBaseline = (task as? SchoolCounselingRequest.Verify)?.baseline
    private var issuedWrite: Step? = null
    private var confirmationSent = false
    var dispatched = false
        private set
    val preparingSubmission get() = task is SchoolCounselingRequest.Submit && !dispatched
    val awaitingConfirmation get() = dispatched && step in setOf(Step.Save, Step.ConfirmReady, Step.Confirm)
    val usesSharedInquiryTab get() = historyRequest != null || cancellation != null ||
        (application != null && step in setOf(Step.OpenInquiry, Step.InquirySearch, Step.InquiryRead))
    val savedHistoryResult get() = history?.let { SchoolCounselingResult(history = it) }
    var historyProgress = 0
        private set
    val submissionStage: PortalWriteStage?
        get() = when {
            task !is SchoolCounselingRequest.Submit -> null
            preparingSubmission && usesSharedInquiryTab -> PortalWriteStage.Connecting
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
        issuedWrite = null
        stepStarted = SystemClock.elapsedRealtime()
    }

    fun begin() { started = SystemClock.elapsedRealtime(); stepStarted = started }

    suspend fun inquiryOpened(value: JSONObject) {
        next(Step.OpenInquiry)
        accept(command(), value)
    }

    fun isWriteCommand(command: JSONObject) = command.optString("op") in setOf(Step.Save.name, Step.Confirm.name)

    fun issueWrite(command: JSONObject): Boolean {
        if (!awaitingConfirmation || command.optString("op") != step.name || issuedWrite != null) return false
        if (step == Step.Confirm) {
            if (confirmationSent) return false
            confirmationSent = true
        }
        issuedWrite = step
        return true
    }

    fun acceptNativeConfirmation(): Boolean {
        if (confirmationSent || (issuedWrite != Step.Save && step != Step.ConfirmReady)) return false
        confirmationSent = true
        next(Step.OpenInquiry)
        return true
    }

    private fun nextHistoryDetail() {
        val preferred = prefetch?.preferredKey()
        val priority = if (preferred == null) -1 else pendingDetails.indexOfFirst { it.portal_key == preferred }
        detailRecord = if (pendingDetails.isEmpty()) null else pendingDetails.removeAt(maxOf(0, priority))
        if (detailRecord != null) next(Step.OpenHistoryDetail)
        else result = SchoolCounselingResult(history = requireNotNull(history))
    }

    fun command(): JSONObject {
        val elapsed = SystemClock.elapsedRealtime() - stepStarted
        if (awaitingConfirmation && (issuedWrite == step || elapsed > 12_000)) next(Step.OpenInquiry)
        if (!usesSharedInquiryTab && SystemClock.elapsedRealtime() - started > 95_000) {
            if (dispatched) next(Step.OpenInquiry)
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
                .put("advisor_id", receiptBaseline?.advisorId ?: options?.advisor?.portal_id ?: application?.advisor_portal_id)
            if (step == Step.InquiryRead && preparingSubmission) command.put("collect_existing_keys", true)
            val source = options?.advisor?.source ?: application?.advisor_source
            if (source != null) command.put("advisor_source", Json.encodeToString(source).removeSurrounding("\""))
            if (task is SchoolCounselingRequest.Search) command.put("name_query", task.name)
            if (step == Step.HistorySearch || cancellation != null) {
                command.put("from", cancellation?.selection?.from ?: historyRequest?.from)
                    .put("to", cancellation?.selection?.to ?: historyRequest?.to)
            }
            if (cancellation != null) {
                command.put("portal_key", cancellation.selection.record.portal_key)
            } else if (historyRequest != null && step in setOf(Step.OpenHistoryDetail, Step.ReadHistoryDetail)) {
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
                historyProgress++
                nextHistoryDetail()
            } else if (dispatched) next(Step.OpenInquiry)
            else error = when (problem) {
                "advisor_unavailable" -> "선택한 교수를 확인할 수 없습니다. 교수 목록을 다시 불러와 주세요."
                "advisor_search_failed" -> "학교 포털에서 교수 이름을 검색하지 못했습니다. 다시 시도해 주세요."
                "history_search_failed" -> "학교 포털에서 상담 내역을 불러오지 못했습니다. 다시 시도해 주세요."
                "inquiry_identity_unavailable" -> "학교 포털에서 상담 기록 번호를 확인하지 못했습니다."
                "invalid_history_range" -> "상담 조회 기간을 확인해 주세요."
                "history_detail_missing" -> "포털에서 해당 상담 기록을 찾지 못했습니다. 목록을 다시 조회해 주세요."
                "history_detail_failed" -> "학교 포털에서 상담 내용을 불러오지 못했습니다. 다시 시도해 주세요."
                "cancellation_unavailable" -> "포털에서 취소할 수 있는 상담을 확인하지 못했습니다."
                "slot_unavailable" -> "선택한 시간이 예약 목록에서 사라졌습니다. 예약 가능 시간을 다시 확인해 주세요."
                "topics_unavailable" -> "선택 가능한 상담 주제가 바뀌었습니다. 다시 조회해 주세요."
                else -> "포털 상담 신청서를 확인하지 못했습니다. 입력 내용을 다시 확인해 주세요."
            }
            return true
        }
        when (step) {
            Step.OpenInquiry -> if (value.optBoolean("menu_opened")) {
                next(if (historyRequest != null || cancellation != null) Step.HistorySearch else Step.InquirySearch)
            } else return false
            Step.HistorySearch -> if (value.optBoolean("searched")) {
                next(when {
                    cancellation != null -> Step.CheckCancellation
                    historyRequest?.portalKey == null && history == null -> Step.ReadHistory
                    else -> Step.OpenHistoryDetail
                })
            } else return false
            Step.ReadHistory -> {
                if (!value.has("items")) return false
                value.put("success", true)
                val list = Json.decodeFromString<PortalCounselingHistory>(value.toString())
                if (prefetch == null) result = SchoolCounselingResult(history = list)
                else {
                    history = list
                    pendingDetails += prefetch.onHistory(list)
                    historyProgress++
                    nextHistoryDetail()
                }
            }
            Step.OpenHistoryDetail -> if (value.optBoolean("opened")) {
                next(if (cancellation != null) Step.PrepareCancellation else Step.ReadHistoryDetail)
            } else return false
            Step.CheckCancellation -> {
                val status = value.optString("cancellation_status")
                if (status.isEmpty()) return false
                val preparing = cancellation?.beforeDispatch != null
                when {
                    status == "canceled" -> result = SchoolCounselingResult(cancellation = CounselingCancellationObservation.Canceled)
                    status == "missing" && !preparing ->
                        result = SchoolCounselingResult(cancellation = CounselingCancellationObservation.Removed)
                    status == "applied" && preparing -> next(Step.OpenHistoryDetail)
                    preparing -> error = "신청 상태인 상담만 취소할 수 있습니다. 상담 내역을 다시 확인해 주세요."
                    else -> result = SchoolCounselingResult(cancellation = CounselingCancellationObservation.Unchanged)
                }
            }
            Step.PrepareCancellation -> if (value.optBoolean("ready")) {
                result = SchoolCounselingResult(cancellation = CounselingCancellationObservation.Ready)
            } else return false
            Step.ReadHistoryDetail -> {
                val detail = value.optJSONObject("detail") ?: return false
                detail.put("success", true)
                val record = Json.decodeFromString<PortalCounselingDetail>(detail.toString())
                if (prefetch == null) result = SchoolCounselingResult(detail = record)
                else {
                    prefetch.onDetail(requireNotNull(detailRecord), record)
                    historyProgress++
                    nextHistoryDetail()
                }
            }
            Step.InquirySearch -> if (value.optBoolean("searched")) next(Step.InquiryRead) else return false
            Step.InquiryRead -> {
                val keys = value.optJSONArray("receipt_keys") ?: return false
                val observedKeys = (0 until keys.length()).map { keys.getString(it) }.toSet()
                if (dispatched || task is SchoolCounselingRequest.Verify) {
                    val receipt = (observedKeys - requireNotNull(receiptBaseline).existingKeys).singleOrNull()
                    if (receipt == null && SystemClock.elapsedRealtime() - stepStarted < 8_000) return false
                    result = SchoolCounselingResult(receiptKey = receipt)
                } else {
                    existingKeys = observedKeys
                    next(Step.OpenForm)
                    started = stepStarted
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
            Step.SetMode -> if (value.optBoolean("set")) {
                advisorId = value.optString("advisor_id").takeIf { it.isNotBlank() }
                if (preparingSubmission && advisorId == null) error = "학교 포털에서 선택한 교수의 식별번호를 확인하지 못했습니다."
                else next(if (options != null) Step.ReadOptions else Step.Prepare)
            } else return false
            Step.ReadOptions -> {
                if (!value.has("topics")) return false
                value.put("success", true)
                result = SchoolCounselingResult(options = Json.decodeFromString<CounselingOptions>(value.toString()))
            }
            Step.Prepare -> {
                if (!value.optBoolean("ready")) return false
                try {
                    val baseline = CounselingReceiptBaseline(requireNotNull(advisorId), existingKeys)
                    dispatched = (task as SchoolCounselingRequest.Submit).beforeDispatch(baseline)
                    receiptBaseline = baseline
                    if (dispatched) next(Step.Save) else result = SchoolCounselingResult()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (rejected: IllegalArgumentException) {
                    error = rejected.message ?: "휴대폰에 신청 기록을 저장하지 못했습니다. 다시 시도해 주세요."
                } catch (_: Exception) {
                    error = "휴대폰에 신청 기록을 저장하지 못했습니다. 다시 시도해 주세요."
                }
            }
            Step.Save -> if (value.optBoolean("saving")) next(Step.ConfirmReady) else return false
            Step.ConfirmReady -> if (value.optBoolean("ready")) next(Step.Confirm) else return false
            Step.Confirm -> if (value.optBoolean("confirmed")) next(Step.OpenInquiry) else return false
        }
        return true
    }

    fun portalConfirmed() {
        if (awaitingConfirmation) next(Step.OpenInquiry)
    }

}
