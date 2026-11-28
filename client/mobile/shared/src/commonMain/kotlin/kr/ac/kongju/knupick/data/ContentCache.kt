package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
data class CachedNoticeBucket(
    val filters: NoticeFilters = NoticeFilters(),
    val total_pages: Int = 0,
    val pages: Map<Int, List<Notice>> = emptyMap(),
    val lastAccessedAt: Long = 0L,
)

@Serializable
data class CachedNoticeArchive(
    val activeFilters: NoticeFilters = NoticeFilters(),
    val options: NoticeFilterOptions = NoticeFilterOptions(),
    val buckets: Map<String, CachedNoticeBucket> = emptyMap(),
    val details: Map<Long, Notice> = emptyMap(),
)

@Serializable
data class CachedUniversityLife(
    val curriculum: UniversityLifePage? = null,
    val curriculumDepartment: String? = null,
    val guide: UniversityLifePage? = null,
    val documents: Map<Int, UniversityDocumentDetail> = emptyMap(),
    val ownCurriculumId: Int? = null,
    val guidePages: Map<Int, UniversityLifePage> = emptyMap(),
) {
    fun storedGuidePages(): Map<Int, UniversityLifePage> {
        val previous = guide ?: return guidePages
        val total = previous.guidePageFromCatalog(1).total_pages ?: 0
        return (1..minOf(total, MAX_CACHED_UNIVERSITY_GUIDE_PAGES)).associateWith(previous::guidePageFromCatalog) + guidePages
    }
}

@Serializable
data class LocalContentCache(
    val home: HomeData? = null,
    val notices: CachedNoticeArchive = CachedNoticeArchive(),
    val university: CachedUniversityLife = CachedUniversityLife(),
)

interface ContentCacheStore {
    fun read(owner: String): LocalContentCache
    fun write(owner: String, cache: LocalContentCache)
    fun clear(owner: String)
    fun readBytes(owner: String, key: String): ByteArray?
    fun writeBytes(owner: String, key: String, bytes: ByteArray)
}
