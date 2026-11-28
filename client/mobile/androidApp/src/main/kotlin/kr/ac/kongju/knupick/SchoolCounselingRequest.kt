package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.CounselingAdvisor
import kr.ac.kongju.knupick.data.CounselingAdvisors
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.CounselingOptions
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingRecord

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
        val application: CounselingApplication, val beforeDispatch: (Int) -> Boolean,
    ) : SchoolCounselingRequest
    data class Verify(val application: CounselingApplication, val priorMatches: Int) : SchoolCounselingRequest
}

internal data class SchoolCounselingResult(
    val options: CounselingOptions? = null,
    val advisors: CounselingAdvisors? = null,
    val submitted: Boolean = false,
    val history: PortalCounselingHistory? = null,
    val detail: PortalCounselingDetail? = null,
)
