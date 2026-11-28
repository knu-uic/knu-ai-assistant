package kr.ac.kongju.knupick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.observeAlerts

class PortalBoardAlertTest {
    @Test
    fun existingPostsSetTheBaselineAndNewPostsNotifyOnce() {
        val old = PortalBoardPost("15", "기존 글")
        val new = PortalBoardPost("16", "새 글")
        for (category in listOf(PortalBoardCategory.Board, PortalBoardCategory.LectureNotes, PortalBoardCategory.Reports)) {
            val baseline = category.observeAlerts(listOf(old), null)
            assertEquals(emptyList(), baseline.newPosts)
            val update = category.observeAlerts(listOf(old.copy(title = "편집"), new, new), baseline.seen)
            assertEquals(listOf(new), update.newPosts)
            val empty = category.observeAlerts(emptyList(), update.seen)
            assertEquals(emptyList(), category.observeAlerts(listOf(new), empty.seen).newPosts)
        }
    }

    @Test
    fun onlyNewVerifiedAnswersToOwnQuestionsNotify() {
        val category = PortalBoardCategory.Questions
        val own = PortalBoardPost("1", "내 질문", can_edit = true, answer_count = 0)
        val others = PortalBoardPost("2", "다른 질문", can_edit = false, answer_count = 3)
        val unknown = PortalBoardPost("3", "답변 수를 가져오지 못한 질문", can_edit = true)
        val baseline = category.observeAlerts(listOf(own, others, unknown), null)
        val answered = own.copy(answer_count = 1)
        val update = category.observeAlerts(listOf(answered, others.copy(answer_count = 4), unknown.copy(answer_count = 1)), baseline.seen)
        assertEquals(listOf(answered), update.newPosts)
        val decreased = category.observeAlerts(listOf(own), update.seen)
        assertEquals(emptyList(), category.observeAlerts(listOf(answered), decreased.seen).newPosts)
        val second = answered.copy(answer_count = 2)
        assertEquals(listOf(second), category.observeAlerts(listOf(second), decreased.seen).newPosts)
    }

    @Test
    fun aTargetResolvesOnlyWithinItsTermCourseAndCategory() {
        val report = PortalBoardPost("8", "리포트")
        val target = PortalBoardTarget(2026, 2, 5, PortalBoardCategory.Reports, report.id)
        val snapshot = PortalBoardsSnapshot(2026, 2, mapOf(5 to mapOf(
            PortalBoardCategory.Reports to listOf(report),
            PortalBoardCategory.Board to listOf(report.copy(title = "같은 번호의 게시글")),
        )))
        assertEquals(report, snapshot.post(target))
        assertNull(snapshot.post(target.copy(courseId = 6)))
        assertNull(snapshot.post(target.copy(semester = 1)))
        assertNull(snapshot.post(target.copy(year = 2025)))
        assertNull(snapshot.post(target.copy(category = PortalBoardCategory.Questions)))
    }
}
