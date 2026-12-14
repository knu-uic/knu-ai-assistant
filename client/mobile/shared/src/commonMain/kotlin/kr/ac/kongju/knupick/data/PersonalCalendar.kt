package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
enum class PersonalCalendarKind(val label: String) {
    Event("개인 일정"),
    Task("개인 할 일"),
}

@Serializable
data class PersonalCalendarEntry(
    val id: String,
    val day: Long,
    val title: String,
    val kind: PersonalCalendarKind,
    val minuteOfDay: Int? = null,
    val completed: Boolean = false,
)

interface PersonalCalendarStore {
    fun read(owner: String): List<PersonalCalendarEntry>
    fun update(
        owner: String,
        edit: (List<PersonalCalendarEntry>) -> List<PersonalCalendarEntry>,
    ): List<PersonalCalendarEntry>
}

internal fun Int.calendarTime(): String =
    (this / 60).toString().padStart(2, '0') + ":" + (this % 60).toString().padStart(2, '0')

internal fun parseCalendarTime(value: String): Int? {
    val match = CalendarTimePattern.matchEntire(value.trim()) ?: return null
    val (hour, minute) = match.destructured
    val hours = hour.toInt()
    val minutes = minute.toInt()
    return if (hours in 0..23 && minutes in 0..59) hours * 60 + minutes else null
}

private val CalendarTimePattern = Regex("([0-9]{1,2}):([0-9]{2})")
