package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
data class NoticeFilters(
    val scopes: List<String> = emptyList(),
    // Empty uses the signed-in student's major; explicit selections override it.
    val departments: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val query: String = "",
    val sort: String = "default",
    val status: String = "any",
    val timeScope: String = "current",
    val dateFrom: String = "",
    val dateTo: String = "",
) {
    val scope get() = scopes.singleOrNull() ?: "all"
    val hasAdvanced get() = status != "any" || timeScope != "current" || dateFrom.isNotBlank() || dateTo.isNotBlank()
}

@Serializable
data class NoticeFilterOptions(
    val categories: List<String> = emptyList(),
    val departments: List<String> = emptyList(),
)

@Serializable
data class NoticeAlertSettings(
    val enabled: Boolean = false,
    // These selections restore the notice list filters on this device.
    val scopes: List<String> = emptyList(),
    val departments: List<String> = emptyList(),
)

interface NoticeAlertStore {
    val available: Boolean
    fun read(owner: String): NoticeAlertSettings
    fun write(owner: String, settings: NoticeAlertSettings)
    fun subscriptionId(owner: String): String?
    fun sessionEnded()
}

/** An empty row selects all, also when every individual choice has been selected. */
fun toggleNoticeCard(selected: List<String>, value: String, choices: List<String>): List<String> {
    if (value.isEmpty()) return emptyList()
    val next = choices.filter { if (it == value) it !in selected else it in selected }
    return next.takeUnless { it.size == choices.size }.orEmpty()
}

internal fun noticePageWindow(current: Int, first: Int, total: Int): IntRange {
    if (total <= 0) return IntRange.EMPTY
    val width = minOf(total, 5)
    val start = first.coerceIn(1, total - width + 1)
    val page = current.coerceIn(1, total)
    val visibleStart = start.coerceIn(maxOf(1, page - width + 1), page)
    return visibleStart..(visibleStart + width - 1)
}
