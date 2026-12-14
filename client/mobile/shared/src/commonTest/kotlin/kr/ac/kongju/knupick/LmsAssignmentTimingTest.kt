package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import kr.ac.kongju.knupick.data.timing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class LmsAssignmentTimingTest {
    private val due = Instant.parse("2026-12-16T14:59:00Z")
    private val closed = Instant.parse("2026-12-18T14:59:00Z")
    private val assignment = LmsAssignment(
        id = 1, title = "과제", url = "", dueAt = "2026.12.16 23:59", pointsPossible = null,
        submissionStatus = LmsSubmissionStatus.Unsubmitted, dueAtMillis = due.toEpochMilliseconds(),
        lockAtMillis = closed.toEpochMilliseconds(),
    )

    @Test fun deadlineUsesSeoulCalendarDaysAndChangesAtTheExactDueTime() {
        val before = assignment.timing(Instant.parse("2026-12-12T15:00:00Z"))
        assertEquals("D-3", before.label)
        assertEquals("12월 16일 23:59까지", before.dateLabel)
        assertEquals(Instant.parse("2026-12-13T15:00:00Z"), before.nextChange)
        assertEquals("D-DAY", assignment.timing(Instant.parse("2026-12-16T14:58:59Z")).label)
        assertEquals("기한 지남", assignment.timing(due).label)
    }

    @Test fun lateSubmissionRemainsDistinctFromAClosedAssignment() {
        val late = assignment.timing(due)
        assertFalse(late.closed)
        assertEquals(closed, late.nextChange)
        val ended = assignment.timing(closed)
        assertEquals("마감", ended.label)
        assertTrue(ended.closed)
        assertEquals("12월 16일 23:59까지", ended.dateLabel)
    }

    @Test fun oldOfflineDatesAndAssignmentsWithoutDueDatesStillRender() {
        val legacy = assignment.copy(dueAtMillis = null, lockAtMillis = null)
        assertEquals("D-3", legacy.timing(Instant.parse("2026-12-13T03:00:00Z")).label)
        assertEquals("기한 지남", legacy.timing(closed).label)
        val noDeadline = assignment.copy(dueAt = null, dueAtMillis = null, lockAtMillis = null)
        assertEquals("기한 없음", noDeadline.timing(due).label)
        assertEquals("제출 예정", noDeadline.copy(unlockAtMillis = closed.toEpochMilliseconds()).timing(due).label)
    }
}
