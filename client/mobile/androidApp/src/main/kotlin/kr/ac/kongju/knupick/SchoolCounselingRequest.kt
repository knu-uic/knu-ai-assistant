package kr.ac.kongju.knupick

import kotlinx.serialization.Serializable
import kr.ac.kongju.knupick.data.CounselingAdvisor
import kr.ac.kongju.knupick.data.CounselingAdvisors
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.CounselingOptions
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingRecord
import kr.ac.kongju.knupick.data.PortalCounselingSelection

internal sealed interface SchoolCounselingRequest {
    data object Directory : SchoolCounselingRequest
    data class Search(val name: String) : SchoolCounselingRequest
    data class History(
        val from: String?, val to: String?, val portalKey: String? = null, val prefetch: HistoryPrefetch? = null,
    ) : SchoolCounselingRequest
    data class HistoryPrefetch(
        val onHistory: suspend (PortalCounselingHistory) -> List<PortalCounselingRecord>,
        val onDetail: suspend (PortalCounselingRecord, PortalCounselingDetail?) -> Unit,
        val preferredKey: () -> String?,
    )
    data class Options(val advisor: CounselingAdvisor, val mode: String) : SchoolCounselingRequest
    data class Submit(
        val application: CounselingApplication, val beforeDispatch: (CounselingReceiptBaseline) -> Boolean,
    ) : SchoolCounselingRequest
    data class Verify(val application: CounselingApplication, val baseline: CounselingReceiptBaseline) : SchoolCounselingRequest
    data class Cancellation(
        val selection: PortalCounselingSelection,
        val beforeDispatch: (() -> Boolean)? = null,
    ) : SchoolCounselingRequest
}

@Serializable
internal data class CounselingReceiptBaseline(val advisorId: String, val existingKeys: Set<String>)

internal enum class CounselingCancellationObservation { Ready, Canceled, Removed, Unchanged }

internal data class SchoolCounselingResult(
    val options: CounselingOptions? = null,
    val advisors: CounselingAdvisors? = null,
    val receiptKey: String? = null,
    val history: PortalCounselingHistory? = null,
    val detail: PortalCounselingDetail? = null,
    val cancellation: CounselingCancellationObservation? = null,
)
