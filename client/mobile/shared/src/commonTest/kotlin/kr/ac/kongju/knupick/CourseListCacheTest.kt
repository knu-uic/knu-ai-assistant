package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.CourseListObservation
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CourseListCacheTest {
    @Test fun lastSuccessIsFreshForLessThanFifteenMinutes() {
        val stamp = CourseListObservation(1_000_000, "run", 1)
        assertFalse(stamp.isFresh(stamp.checkedAt - 1))
        assertTrue(stamp.isFresh(stamp.checkedAt + 899_999))
        assertFalse(stamp.isFresh(stamp.checkedAt + 900_000))
    }

    @Test fun portalMergesOnlySuccessfulCategoriesAndRejectsAResponseStartedEarlier() {
        val board = PortalBoardCategory.Board
        val reports = PortalBoardCategory.Reports
        val older = CourseListObservation(1_003_000, "run", 1)
        val newer = CourseListObservation(1_002_000, "run", 2)
        val oldPost = PortalBoardPost("2", "삭제된 목록 항목")
        val report = PortalBoardPost("9", "보관할 리포트")
        val prior = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(board to listOf(oldPost), reports to listOf(report))))
        val emptyBoard = PortalBoardsSnapshot(2026, 2, mapOf(7 to mapOf(board to emptyList())), incomplete = true,
            checked = mapOf(7 to mapOf(board to newer)))
        val refreshed = prior.withRefreshedCategory(emptyBoard, board)
        val late = emptyBoard.copy(courses = mapOf(7 to mapOf(board to listOf(oldPost))), checked = mapOf(7 to mapOf(board to older)))
        val failed = PortalBoardsSnapshot(2026, 2, incomplete = true)
        val result = late.retaining(failed.retaining(refreshed))

        assertEquals(emptyList(), result.courses[7]?.get(board))
        assertEquals(newer, result.checked[7]?.get(board))
        assertEquals(listOf(report), result.courses[7]?.get(reports))
        assertTrue(result.isFresh(7, board, newer.checkedAt))
        assertFalse(result.isFresh(7, reports, newer.checkedAt))
    }
}
