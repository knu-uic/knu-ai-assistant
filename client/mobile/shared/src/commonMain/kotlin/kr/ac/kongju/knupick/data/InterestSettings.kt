package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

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
    return LocalInterestSettings(
        merged, remoteKeywords, remote.revision, mergedCategories, remoteCategories,
        alertFilter.receive(baseAlertFilter, remote.alert_filter), remote.alert_filter,
    )
}

interface InterestSettingsStore {
    fun read(scope: String): LocalInterestSettings
    fun write(scope: String, settings: LocalInterestSettings)
}

fun recommendedNotices(home: HomeData, interests: List<String>, profile: Profile?, limit: Int = 3): List<HomeNotice> =
    home.candidates.mapNotNull { candidate ->
        val haystack = "${candidate.title} ${candidate.search_text}".lowercase()
        val matched = interests.filter { it.lowercase() in haystack }
        var score = matched.size * 10
        if (!profile?.major.isNullOrBlank() && candidate.department == profile?.major) score += 5
        if (profile?.year != null && "${profile.year}학년" in candidate.target) score += 3
        if ("전체" in candidate.target) score += 1
        candidate.days_left?.takeIf { it in 0..14 }?.let { score += 5 - it / 3 }
        if (score == 0) null else score to candidate.copy(matched_keywords = matched.take(2))
    }.sortedByDescending { it.first }.take(limit).map { it.second }
