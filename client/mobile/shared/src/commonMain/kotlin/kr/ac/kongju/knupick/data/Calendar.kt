package kr.ac.kongju.knupick.data

import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.isoDayNumber

internal val koreanWeekdays = listOf("월", "화", "수", "목", "금", "토", "일")

internal fun calendarWeeks(month: YearMonth): List<List<LocalDate?>> {
    val leadingDays = month.firstDay.dayOfWeek.isoDayNumber - 1
    val days = leadingDays + month.numberOfDays
    val weeks = (days + 6) / 7
    return List(weeks * 7) { index ->
        val day = index - leadingDays + 1
        if (day in 1..month.numberOfDays) LocalDate(month.year, month.month, day) else null
    }.chunked(7)
}
