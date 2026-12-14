package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.time.Clock

const val MAX_INTERESTS = 15
const val MAX_KEYWORD_LENGTH = 40
val interestPresets = listOf("인턴", "장학금", "캡스톤", "해커톤", "교환학생", "공모전", "근로장학", "특강", "동아리", "취업박람회")
val noticeAlertCategories = listOf("장학", "수강", "취업(진로)", "행사(공모전)", "일반(기타)")

fun cleanInterest(value: String) = value.trim().replace(Regex("\\s+"), " ")

fun normalizeInterests(values: List<String>): List<String> = values.map(::cleanInterest)
    .filter { it.isNotEmpty() && it.length <= MAX_KEYWORD_LENGTH }
    .distinctBy { it.lowercase() }.take(MAX_INTERESTS)

// Apply only changes made on this device since its last merge.
private fun mergeSelections(base: List<String>, local: List<String>, remote: List<String>): List<String> {
    val added = local.filter { it !in base }
    val removed = base.filter { it !in local }.toSet()
    val additionsFromOtherDevices = remote.filter { it !in base && it !in added }
    return remote.filter { it in base && it !in removed } + added + additionsFromOtherDevices
}

fun mergeInterests(base: List<String>, local: List<String>, remote: List<String>): List<String> =
    normalizeInterests(mergeSelections(base, local, remote))

@Serializable data class NoticeAlertFilter(
    val departments: List<String>? = null,
    val grades: List<Int>? = null,
    val without_keywords: Boolean = false,
) {
    fun receive(base: NoticeAlertFilter, remote: NoticeAlertFilter) = NoticeAlertFilter(
        departments = if (departments == base.departments) remote.departments else departments,
        grades = if (grades == base.grades) remote.grades else grades,
        without_keywords = if (without_keywords == base.without_keywords) remote.without_keywords else without_keywords,
    )
}

@Serializable data class LocalInterestSettings(
    val keywords: List<String> = emptyList(), val base: List<String> = emptyList(), val revision: Long? = null,
    val categories: List<String> = emptyList(), val baseCategories: List<String> = emptyList(),
    val alertFilter: NoticeAlertFilter = NoticeAlertFilter(), val baseAlertFilter: NoticeAlertFilter = NoticeAlertFilter(),
    val hiddenRecommendedNoticeUrls: Set<String> = emptySet(),
) {
    val pending get() = keywords != base || categories != baseCategories || alertFilter != baseAlertFilter
}

@Serializable data class RemoteInterestSettings(
    val revision: Long, val keywords: List<String>, val categories: List<String> = emptyList(),
    val alert_filter: NoticeAlertFilter = NoticeAlertFilter(),
)

fun LocalInterestSettings.receive(remote: RemoteInterestSettings): LocalInterestSettings {
    val remoteKeywords = normalizeInterests(remote.keywords)
    val merged = if (keywords == base) remoteKeywords else mergeInterests(base, keywords, remoteKeywords)
    val remoteCategories = noticeAlertCategories.filter(remote.categories::contains)
    val mergedCategories = if (categories == baseCategories) remoteCategories else
        noticeAlertCategories.filter(mergeSelections(baseCategories, categories, remoteCategories)::contains)
    return copy(
        keywords = merged, base = remoteKeywords, revision = remote.revision,
        categories = mergedCategories, baseCategories = remoteCategories,
        alertFilter = alertFilter.receive(baseAlertFilter, remote.alert_filter), baseAlertFilter = remote.alert_filter,
    )
}

interface InterestSettingsStore {
    fun read(scope: String): LocalInterestSettings
    fun write(scope: String, settings: LocalInterestSettings)
}

fun recommendedNotices(
    home: HomeData,
    interests: List<String>,
    profile: Profile?,
    limit: Int = 3,
    hiddenUrls: Set<String> = emptySet(),
    today: LocalDate = LocalDate.fromEpochDays(Clock.System.now().koreanDayNumber()),
): List<HomeNotice> {
    val cutoff = today.minus(3, DateTimeUnit.MONTH)
    val todayDay = today.toEpochDays()
    return home.candidates.mapNotNull { candidate ->
        if (candidate.url in hiddenUrls) return@mapNotNull null
        val posted = candidate.posted_at?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: return@mapNotNull null
        if (posted !in cutoff..today) return@mapNotNull null
        val deadline = candidate.end_date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val daysLeft = deadline?.let { (it.toEpochDays() - todayDay).toInt() } ?: candidate.days_left
        if (daysLeft != null && daysLeft < 0) return@mapNotNull null
        val haystack = "${candidate.title} ${candidate.search_text}".lowercase()
        val matched = interests.filter { it.lowercase() in haystack }
        val relevant = matched.isNotEmpty() ||
            (!profile?.major.isNullOrBlank() && candidate.department == profile?.major) ||
            (profile?.year != null && "${profile.year}학년" in candidate.target) ||
            "전체" in candidate.target
        if (relevant) posted to candidate.copy(days_left = daysLeft, matched_keywords = matched.take(2)) else null
    }.sortedByDescending { it.first }.take(limit).map { it.second }
}
