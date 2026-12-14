package kr.ac.kongju.knupick.data

import kotlinx.serialization.json.*

data class Lesson(val day: String, val period: String, val time: String, val name: String, val room: String)
data class WeekTimetableRow(val period: String, val time: String, val cells: List<Lesson?>)
data class WeekTimetable(val days: List<String>, val rows: List<WeekTimetableRow>)
data class TimetableBlock(val dayIndex: Int, val startRow: Int, val rowSpan: Int, val lesson: Lesson)
data class CreditRow(val label: String, val standard: String, val taken: String, val deficit: String) {
    val progress: Float?
        get() {
            val required = creditAmount(standard) ?: return null
            val acquired = creditAmount(taken) ?: return null
            return if (required > 0) (acquired / required).coerceIn(0.0, 1.0).toFloat() else null
        }
}
data class GradeGrid(val title: String, val columns: List<String>, val rows: List<List<String>>)

// The portal's course and summary grids use different official display forms.
private fun normalizeGradeField(label: String, value: String): String {
    val compact = value.filterNot(Char::isWhitespace)
    return when (label) {
        "학기" -> when (compact) {
            "1", "1학기" -> "1학기"
            "2", "2학기" -> "2학기"
            else -> value
        }
        "이수구분" -> when (compact) {
            "교필" -> "교양필수"
            "교선" -> "교양선택"
            "전필" -> "전공필수"
            "전선" -> "전공선택"
            "일선" -> "일반선택"
            else -> value
        }
        else -> value
    }
}

fun GradeGrid.latestSemesterFirst(): GradeGrid {
    val yearIndex = columns.indexOfFirst { it == "년도" || it == "연도" }
    val semesterIndex = columns.indexOf("학기")
    if (yearIndex < 0 || semesterIndex < 0) return this
    fun semesterOrder(row: List<String>): Int {
        val term = normalizeGradeField("학기", row.getOrNull(semesterIndex).orEmpty()).filterNot(Char::isWhitespace)
        return when {
            "겨울" in term || "동계" in term -> 4
            term == "2학기" -> 3
            "여름" in term || "하계" in term -> 2
            term == "1학기" -> 1
            else -> 0
        }
    }
    return copy(rows = rows.sortedWith(compareByDescending<List<String>> {
        it.getOrNull(yearIndex)?.trim()?.toIntOrNull() ?: Int.MIN_VALUE
    }.thenByDescending(::semesterOrder)))
}

/** Match official semester/category fields; never broaden missing criteria to all courses. */
fun GradeGrid.courseGradesFor(group: GradeGrid, selectedRow: List<String>): GradeGrid {
    fun empty() = copy(rows = emptyList())
    if ("과목명" !in columns || "과목명" in group.columns) return empty()
    val keys = when {
        "학기" in group.columns -> listOf(listOf("년도", "연도"), listOf("학기"))
        "이수구분" in group.columns -> listOf(listOf("이수구분"))
        else -> return empty()
    }
    val whitespace = Regex("\\s+")
    fun normalize(label: String, value: String) = normalizeGradeField(label, value).replace(whitespace, "")
    val criteria = keys.map { names ->
        val sourceIndex = group.columns.indexOfFirst { it in names }
        val courseIndex = columns.indexOfFirst { it in names }
        val wanted = selectedRow.getOrNull(sourceIndex)?.let { normalize(names.first(), it) }.orEmpty()
        if (sourceIndex < 0 || courseIndex < 0 || wanted.isEmpty()) return empty()
        Triple(courseIndex, names.first(), wanted)
    }
    return copy(rows = rows.filter { row ->
        criteria.all { (index, label, wanted) -> row.getOrNull(index)?.let { normalize(label, it) } == wanted }
    })
}

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()

/** Merge only identical courses in adjacent real time slots, not across empty hours or day/night gaps. */
fun timetableBlocks(grid: WeekTimetable): List<TimetableBlock> = buildList {
    fun minutes(time: String): Int? {
        val parts = time.trim().split(':')
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
    }
    grid.days.indices.forEach { day ->
        var index = 0
        while (index < grid.rows.size) {
            val first = grid.rows[index].cells.getOrNull(day)
            if (first == null) { index++; continue }
            var last = index
            while (last + 1 < grid.rows.size) {
                val next = grid.rows[last + 1].cells.getOrNull(day) ?: break
                val previous = grid.rows[last].cells.getOrNull(day)!!
                val end = minutes(previous.time.substringAfter('~', "")) ?: break
                val start = minutes(next.time.substringBefore('~')) ?: break
                if (first.name != next.name || first.room != next.room || start - end !in 0..20) break
                last++
            }
            val end = grid.rows[last].cells[day]!!
            val lesson = if (index == last) first else first.copy(period = "${first.period}~${end.period}",
                time = "${first.time.substringBefore('~')}~${end.time.substringAfter('~')}")
            add(TimetableBlock(day, index, last - index + 1, lesson))
            index = last + 1
        }
    }
}

private val standardTimetablePeriods = 1..9

/** Keep the nine standard periods and extend the grid around them for earlier or later classes. */
fun weekTimetable(data: JsonElement?): WeekTimetable {
    val rows = (((data as? JsonArray)?.firstOrNull() as? JsonObject)?.get("rows") as? JsonArray).orEmpty()
    val header = (rows.firstOrNull() as? JsonArray)?.map { it.text() }.orEmpty()
    val columns = header.mapIndexedNotNull { index, value ->
        if (index == 0) null else value.firstOrNull { it in "월화수목금토일" }?.let { it.toString() to index }
    }.toMap()
    val days = listOf("월", "화", "수", "목", "금") + listOf("토", "일").filter { day ->
        val index = columns[day] ?: return@filter false
        rows.drop(1).any { (it as? JsonArray)?.getOrNull(index).text().isNotBlank() }
    }
    val all = rows.drop(1).mapNotNull { raw ->
        val row = raw as? JsonArray ?: return@mapNotNull null
        val periodRaw = row.firstOrNull().text()
        val periodMatch = Regex("(\\d+)\\s*교시").find(periodRaw)
        val period = periodMatch?.value ?: periodRaw.trim()
        val number = periodMatch?.groupValues?.get(1)?.toIntOrNull()
        val position = if ("야간" in periodRaw) standardTimetablePeriods.last + 1 else number
        val time = Regex("\\d{1,2}:\\d{2}\\s*~\\s*\\d{1,2}:\\d{2}").find(periodRaw)?.value.orEmpty().replace(" ", "")
        position to WeekTimetableRow(period, time, days.map { day ->
            val name = columns[day]?.let { row.getOrNull(it).text().trim() }.orEmpty()
            if (name.isEmpty()) null else {
                val split = Regex("^(.*\\))\\s*(.+)$").matchEntire(name)
                Lesson(day, period, time, split?.groupValues?.get(1) ?: name, split?.groupValues?.get(2).orEmpty())
            }
        })
    }
    val visible = all.indices.filter { index ->
        val (position, row) = all[index]
        (position != null && position in standardTimetablePeriods) || row.cells.any { it != null }
    }
    val grid = buildList {
        var nextStandard = standardTimetablePeriods.first
        val emptyCells = List<Lesson?>(days.size) { null }
        fun fillBefore(position: Int) {
            while (nextStandard < position && nextStandard <= standardTimetablePeriods.last) {
                add(WeekTimetableRow("${nextStandard}교시", "", emptyCells))
                nextStandard++
            }
        }
        if (visible.isNotEmpty()) {
            for (index in visible.first()..visible.last()) {
                val (position, row) = all[index]
                if (position != null) fillBefore(position)
                add(row)
                if (position == nextStandard) nextStandard++
            }
        }
        fillBefore(standardTimetablePeriods.last + 1)
    }
    return WeekTimetable(days, grid)
}

/** Read the portal's original rows without assigning a guessed weekday. */
fun parseTimetable(data: JsonElement?): List<Lesson> {
    val rows = ((data as? JsonArray)?.firstOrNull() as? JsonObject)?.get("rows") as? JsonArray ?: return emptyList()
    val header = (rows.firstOrNull() as? JsonArray)?.map { it.text() } ?: return emptyList()
    return rows.drop(1).flatMap { raw ->
        val row = raw as? JsonArray ?: return@flatMap emptyList()
        val period = row.firstOrNull().text()
        header.mapIndexedNotNull { index, day ->
            if (index == 0 || day.none { it in "월화수목금토일" }) return@mapIndexedNotNull null
            val name = row.getOrNull(index).text().trim()
            if (name.isEmpty()) return@mapIndexedNotNull null
            val split = Regex("^(.*\\))\\s*(.+)$").matchEntire(name)
            Lesson(day.replace("요일", ""),
                Regex("(\\d+)\\s*교시").find(period)?.value ?: period.trim(),
                Regex("\\d{1,2}:\\d{2}\\s*~\\s*\\d{1,2}:\\d{2}").find(period)?.value.orEmpty(),
                split?.groupValues?.get(1) ?: name, split?.groupValues?.get(2).orEmpty())
        }
    }
}

// Portal cells can include a parenthesized annotation, e.g. "37(-1)".
// Keep that display text, but use the leading credit amount for arithmetic.
private fun creditAmount(value: String): Double? = value.substringBefore('(').trim()
    .toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }

fun parseCredits(data: JsonObject?): List<CreditRow> {
    val result = mutableListOf<CreditRow>()
    fun visit(node: JsonObject, path: List<String>) {
        if ("기준" in node || "취득" in node) {
            val standard = node["기준"].text().ifEmpty { "0" }
            val taken = node["취득"].text().ifEmpty { "0" }
            val required = creditAmount(standard)
            val acquired = creditAmount(taken)
            val deficit = if (required != null && acquired != null) maxOf(0.0, required - acquired) else null
            result += CreditRow(path.joinToString(" · "), standard, taken,
                when {
                    deficit == null -> "-"
                    deficit % 1.0 == 0.0 -> deficit.toInt().toString()
                    else -> deficit.toString()
                })
        } else node.forEach { (key, value) -> if (value is JsonObject) visit(value, path + key) }
    }
    if (data != null) visit(data, emptyList())
    return result
}

fun parseGrades(data: JsonObject?): List<GradeGrid> =
    ((data?.get("grids") as? JsonObject)?.values ?: emptyList()).mapNotNull { raw ->
        val grid = raw as? JsonObject ?: return@mapNotNull null
        val columns = (grid["columns"] as? JsonArray)?.map { it.text() }.orEmpty()
        GradeGrid(grid["title"].text(), columns,
            (grid["rows"] as? JsonArray)?.mapNotNull { (it as? JsonArray)?.mapIndexed { index, cell ->
                normalizeGradeField(columns.getOrNull(index).orEmpty(), cell.text())
            } }.orEmpty())
    }
