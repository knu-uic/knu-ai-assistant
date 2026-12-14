package kr.ac.kongju.knupick.data

import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

@Serializable
data class TimetableTerm(val year: Int, val semester: Int) {
    init {
        require(year in 1000..9999 && semester in 1..4)
    }

    val label: String get() = "${year}학년도 ${semesterLabel(semester)}"

    internal fun precedesRegularTerm(other: TimetableTerm): Boolean =
        year < other.year || (year == other.year && (semester == 1 || semester == 3) && other.semester == 2)

    companion object {
        internal val semesterOrder = listOf(1, 3, 2, 4)

        fun semesterLabel(semester: Int) = when (semester) {
            1 -> "1학기"
            2 -> "2학기"
            3 -> "하계학기"
            else -> "동계학기"
        }

        internal fun regularTermOn(date: LocalDate): TimetableTerm = when (date.month) {
            Month.JANUARY, Month.FEBRUARY -> TimetableTerm(date.year - 1, 2)
            in Month.MARCH..Month.AUGUST -> TimetableTerm(date.year, 1)
            else -> TimetableTerm(date.year, 2)
        }

        fun regularTermAt(now: Instant): TimetableTerm = regularTermOn(LocalDate.fromEpochDays(now.koreanDayNumber()))
    }
}

fun JsonElement?.timetableTerm(): TimetableTerm? {
    val first = (this as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
    val term = first["term"] ?: return null
    return runCatching { Json.decodeFromString<TimetableTerm>(term.toString()) }.getOrNull()
}

internal fun JsonElement.withoutTimetableTerm(): JsonElement {
    val rows = this as? JsonArray ?: return this
    return JsonArray(rows.map { if (it is JsonObject && "term" in it) JsonObject(it - "term") else it })
}
