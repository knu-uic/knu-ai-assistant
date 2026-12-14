package kr.ac.kongju.knupick

import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kr.ac.kongju.knupick.data.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class CalendarTest {
    @Test
    fun assignmentListUsesAnOpenSubmissionEndWhenTheDueDateIsMissing() {
        val course = LmsCourse(7, "수업")
        val now = Instant.parse("2026-12-13T04:00:00Z")
        val end = Instant.parse("2026-12-20T14:59:59Z")
        val assignment = LmsAssignment(11, "홈페이지", "/courses/7/assignments/11", null, 0.0,
            LmsSubmissionStatus.Unsubmitted, lockAtMillis = end.toEpochMilliseconds())
        val original = DeviceLmsData(listOf(course), emptyList())
        fun merge(base: DeviceLmsData, vararg items: LmsAssignment) =
            base.withAssignmentLists(mapOf(7 to listOf(LmsAssignmentGroup(null, "과제", items.toList()))))
        fun items(snapshot: DeviceLmsData, at: Instant = now) =
            lmsTodoItems(snapshot.tasks, null, snapshot.courses, setOf(7), at)

        val visible = merge(original, assignment)
        val item = items(visible).single()
        assertEquals("제출 종료 · 2026-12-20 23:59", item.dateLabel)
        assertEquals(7, item.daysLeft)
        assertEquals(end, item.deadline)
        assertEquals(emptyList(), items(visible, end))
        assertEquals(emptyList(), items(merge(visible, assignment.copy(submissionStatus = LmsSubmissionStatus.Submitted))))
        assertEquals(emptyList(), items(merge(visible)))
        assertEquals(item, items(visible.withAssignmentLists(emptyMap())).single())
    }

    @Test
    fun optionalPersonalTimeUsesA24HourClock() {
        assertEquals(570, parseCalendarTime("9:30"))
        assertEquals("09:30", 570.calendarTime())
        assertEquals(1439, parseCalendarTime("23:59"))
        assertNull(parseCalendarTime(""))
        assertNull(parseCalendarTime("24:00"))
        assertNull(parseCalendarTime("12:60"))
    }

    @Test
    fun monthGridStartsOnMondayAndKeepsEveryDateInACompleteWeek() {
        val leapFebruary = calendarWeeks(YearMonth(2028, 2))
        assertNull(leapFebruary.first().first())
        assertEquals(LocalDate(2028, 2, 1), leapFebruary.first()[1])
        assertEquals(LocalDate(2028, 2, 29), leapFebruary.last()[1])
        assertEquals((1..29).toList(), leapFebruary.flatten().filterNotNull().map { it.day })

        val august = calendarWeeks(YearMonth(2026, 8))
        assertEquals(6, august.size)
        assertEquals(LocalDate(2026, 8, 1), august.first()[5])
        assertEquals(LocalDate(2026, 8, 31), august.last().first())
        assertEquals(setOf(7), (leapFebruary + august).map { it.size }.toSet())
    }

    @Test
    fun calendarDaysUseKoreanDatesForBothTimedAndDateOnlyDeadlines() {
        val now = Instant.parse("2026-12-08T14:00:00Z")
        val midnight = Instant.parse("2026-12-08T15:00:00Z")
        val courses = listOf(LmsCourse(7, "즐겨찾는 강의"), LmsCourse(8, "다른 강의"))
        val assignment = LmsTask(1, "assignment", "과제", url = "/courses/7/assignments/1", due_date = "2026-12-08")
        val quiz = LmsTask(2, "quiz", "퀴즈", url = "/courses/7/quizzes/2", due_at = midnight.toEpochMilliseconds(),
            due_date = "2026-12-08")
        val tasks = listOf(
            assignment,
            quiz,
            assignment.copy(id = 3, title = "기한 없는 과제", due_date = null),
            assignment.copy(id = 4, url = "/courses/8/assignments/4"),
        )
        val reports = mapOf(PortalBoardCategory.Reports to listOf(PortalBoardPost("1", "리포트", date = "2026.12.08")))
        val boards = PortalBoardsSnapshot(2026, 2, mapOf(7 to reports))

        val entries = lmsTodoItems(tasks, boards, courses, setOf(7), now).associateBy { it.key }
        val december8 = LocalDate(2026, 12, 8).toEpochDays()
        assertEquals(setOf("lms:1", "lms:2", "lms:3", "portal:7:1"), entries.keys)
        assertEquals(december8, entries.getValue("lms:1").deadlineDay)
        assertEquals(december8, entries.getValue("portal:7:1").deadlineDay)
        assertEquals(december8 + 1, entries.getValue("lms:2").deadlineDay)
        assertNull(entries.getValue("lms:3").deadlineDay)
    }
}
