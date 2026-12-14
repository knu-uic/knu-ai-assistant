package kr.ac.kongju.knupick.data

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@Serializable
enum class CounselingAdvisorSource {
    @SerialName("department") Department,
    @SerialName("mentor") Mentor,
    @SerialName("general") General,
}

@Serializable data class CounselingAdvisor(
    val name: String,
    val department: String? = null,
    val source: CounselingAdvisorSource? = null,
    val portal_id: String? = null,
) {
    val label get() = listOfNotNull(name, department?.takeIf(String::isNotBlank)).joinToString(" · ")
}

@Serializable data class CounselingAdvisors(
    val success: Boolean,
    val needs_reconnect: Boolean = false,
    val advisors: List<CounselingAdvisor> = emptyList(),
)

@Serializable data class CounselingSlot(val date: String, val time: String) {
    val label get() = "$date · $time"
}

@Serializable data class CounselingOptions(
    val success: Boolean,
    val needs_reconnect: Boolean = false,
    val advisors: List<CounselingAdvisor> = emptyList(),
    val topics: List<String> = emptyList(),
    val slots: List<CounselingSlot> = emptyList(),
)

@Serializable data class CounselingApplication(
    val advisor: String,
    val mode: String,
    val title: String,
    val content: String,
    val topics: List<String>,
    val date: String? = null,
    val time: String? = null,
    val advisor_department: String? = null,
    val advisor_source: CounselingAdvisorSource? = null,
    val advisor_portal_id: String? = null,
)

@Serializable data class CounselingReceipt(val status: String)

private const val MaxCachedCounselingRecords = 50

@Serializable data class PortalCounselingHistory(
    val success: Boolean,
    val needs_reconnect: Boolean = false,
    val from: String = "",
    val to: String = "",
    val items: List<PortalCounselingRecord> = emptyList(),
    val stored_records: List<PortalCounselingSelection>? = null,
    val stored_ranges: List<PortalCounselingRange>? = null,
    val items_complete: Boolean = true,
) {
    private val latestRecords get() = items.map { PortalCounselingSelection(it, from, to) }
    private val cachedRecords get() = stored_records ?: latestRecords
    private val coverage get() = stored_ranges ?: listOf(PortalCounselingRange(from, to))
    val cachedKeys: Set<String> get() = cachedRecords.mapNotNull { it.record.portal_key }.toSet()

    internal fun recordsIn(start: String, end: String): List<PortalCounselingRecord> = when {
        start > end -> emptyList()
        start == from && end == to -> items
        else -> cachedRecords.map { it.record }.filter { record ->
            val date = record.counseling_date ?: record.applied_date
            date != null && date >= start && date <= end
        }
    }

    internal fun selectionFor(record: PortalCounselingRecord): PortalCounselingSelection? =
        if (record in items) PortalCounselingSelection(record, from, to)
        else cachedRecords.firstOrNull { it.record == record }

    internal fun covers(start: String, end: String): Boolean =
        (items_complete && start == from && end == to) || coverage.any { it.from <= start && it.to >= end }

    fun retaining(previous: PortalCounselingHistory?): PortalCounselingHistory {
        if (!success) return this
        val latest = latestRecords
        val newById = latest.associateBy { it.record.cacheId() }
        val before = previous?.cachedRecords.orEmpty()
        val knownIds = before.map { it.record.cacheId() }.toSet()
        // An absent record proves nothing when the current query is narrower than the query that found it.
        val existing = before.mapNotNull { old ->
            newById[old.record.cacheId()] ?: old.takeUnless { from <= it.from && to >= it.to }
        }
        val added = latest.sortedBy { it.record.counseling_date ?: it.record.applied_date.orEmpty() }
            .takeLast(MaxCachedCounselingRecords).filterNot { it.record.cacheId() in knownIds }
        val queue = (existing + added).distinctBy { it.record.cacheId() }
        val records = queue.takeLast(MaxCachedCounselingRecords)
        val keptIds = records.map { it.record.cacheId() }.toSet()
        val keptLatest = items.filter { it.cacheId() in keptIds }
        val currentComplete = items_complete && keptLatest.size == items.size
        val previousCoverage = if (queue.size == records.size) previous?.coverage.orEmpty() else emptyList()
        val currentCoverage = if (currentComplete) listOf(PortalCounselingRange(from, to)) else emptyList()
        val ranges = mutableListOf<PortalCounselingRange>()
        for (range in (previousCoverage + currentCoverage).sortedBy { it.from }) {
            val last = ranges.lastOrNull()
            if (last != null && last.touches(range)) {
                ranges[ranges.lastIndex] = last.copy(to = maxOf(last.to, range.to))
            } else ranges.add(range)
        }
        return copy(items = keptLatest, stored_records = records, stored_ranges = ranges,
            items_complete = currentComplete)
    }

    private fun PortalCounselingRecord.cacheId(): Any = portal_key ?: this
}

@Serializable data class PortalCounselingRange(val from: String, val to: String) {
    internal fun touches(next: PortalCounselingRange): Boolean {
        if (next.from <= to) return true
        return runCatching {
            Instant.parse("${to}T00:00:00Z") + 1.days == Instant.parse("${next.from}T00:00:00Z")
        }.getOrDefault(false)
    }
}

@Serializable data class PortalCounselingRecord(
    val advisor: String,
    val advisor_type: String? = null,
    val counseling_date: String? = null,
    val applied_date: String? = null,
    val status: String? = null,
    val result_confirmed: Boolean? = null,
    val result_confirmed_at: String? = null,
    val portal_key: String? = null,
) {
    val canCancel get() = portal_key != null && status == "신청"
}

@Serializable data class PortalCounselingSelection(val record: PortalCounselingRecord, val from: String, val to: String)

enum class CounselingCancellationStatus { Pending, Confirmed, Unconfirmed, Rejected }

data class CounselingCancellation(val status: CounselingCancellationStatus, val message: String = "")

@Serializable data class PortalCounselingDetail(
    val success: Boolean,
    val needs_reconnect: Boolean = false,
    val title: String? = null,
    val request: String? = null,
    val reply: String? = null,
    val mode: String? = null,
    val canceled: Boolean = false,
)

@Serializable data class CounselingRequests(val items: List<CounselingRequest>)

@Serializable data class CounselingRequest(
    val confirmation_id: String, val status: String, val advisor: String, val mode: String,
    val title: String, val date: String? = null, val time: String? = null,
    val advisor_department: String? = null,
)

interface DeviceCounselingClient {
    suspend fun counselingAdvisors(server: String, student: String, refresh: Boolean): CounselingAdvisors
    suspend fun searchCounselingAdvisors(server: String, student: String, name: String): CounselingAdvisors
    suspend fun counselingOptions(server: String, student: String, advisor: CounselingAdvisor?, mode: String): CounselingOptions
    suspend fun cachedPortalCounselingHistory(server: String, student: String): PortalCounselingHistory?
    suspend fun portalCounselingHistory(
        server: String, student: String, from: String?, to: String?, onHistory: (PortalCounselingHistory) -> Unit,
    ): PortalCounselingHistory
    suspend fun portalCounselingDetail(server: String, student: String, selection: PortalCounselingSelection): PortalCounselingDetail
    fun portalCounselingCancellations(server: String, student: String): Flow<Map<String, CounselingCancellation>>
    suspend fun cancelPortalCounseling(server: String, student: String, selection: PortalCounselingSelection)
    suspend fun checkPortalCounselingCancellation(server: String, student: String, portalKey: String)
    suspend fun counselingHistory(server: String, student: String): CounselingRequests
    suspend fun submitCounseling(server: String, student: String, application: CounselingApplication): CounselingReceipt
    suspend fun verifyCounseling(server: String, student: String, id: String): CounselingReceipt
}
