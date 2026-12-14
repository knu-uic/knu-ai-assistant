package kr.ac.kongju.knupick

import kotlinx.datetime.LocalDate
import kr.ac.kongju.knupick.data.HomeData
import kr.ac.kongju.knupick.data.HomeNotice
import kr.ac.kongju.knupick.data.recommendedNotices
import kotlin.test.Test
import kotlin.test.assertEquals

class RecommendedNoticeTest {
    @Test
    fun sortByPublicationDateAndIgnoreCountdownInRecommendationOrder() {
        val today = LocalDate(2026, 5, 31)
        val new = HomeNotice("장학", "new", posted_at = "2026-05-30")
        val boundary = HomeNotice("장학 장학금 인턴", "boundary", posted_at = "2026-02-28",
            end_date = "2026-05-31", days_left = 10)
        val candidates = listOf(
            boundary,
            new.copy(url = "too old", posted_at = "2026-02-27"),
            new.copy(url = "unknown", posted_at = null),
            new.copy(url = "future", posted_at = "2026-06-01"),
            new.copy(url = "expired", end_date = "2026-05-30", days_left = 1),
            new,
        )
        val results = recommendedNotices(HomeData(candidates), listOf("장학", "장학금", "인턴"), null, today = today)

        assertEquals(listOf("new", "boundary"), results.map { it.url })
        assertEquals(0, results.last().days_left)
    }

    @Test
    fun hiddenNoticesAreRemovedBeforeTakingTheVisibleLimit() {
        val today = LocalDate(2026, 12, 9)
        val candidates = listOf(
            HomeNotice("장학 안내", "hidden", posted_at = "2026-12-09"),
            HomeNotice("장학 신청", "visible", posted_at = "2026-12-08"),
        )
        val results = recommendedNotices(HomeData(candidates), listOf("장학"), null,
            limit = 1, hiddenUrls = setOf("hidden"), today = today)

        assertEquals(listOf("visible"), results.map { it.url })
    }
}
