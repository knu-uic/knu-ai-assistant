package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.GradeGrid
import kr.ac.kongju.knupick.data.courseGradesFor
import kr.ac.kongju.knupick.data.parseGrades
import kr.ac.kongju.knupick.data.latestSemesterFirst
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class GradeCourseTest {
    @Test fun semestersSortByDescendingYearAndAcademicTermWithoutChangingGradeCells() {
        val grid = GradeGrid("학기별 성적", listOf("학기", "평점", "연도"), listOf(
            listOf("2학기", "3.5", "2025"), listOf("1", "4", "2026"),
            listOf("여름계절학기", "4.5", "2026"), listOf("2학기", "3.8", "2026"),
            listOf("겨울계절학기", "4", "2026"), listOf("1학기", "3.5", "2025")))
        assertEquals(listOf(grid.rows[4], grid.rows[3], grid.rows[2], grid.rows[1], grid.rows[0], grid.rows[5]),
            grid.latestSemesterFirst().rows)
        assertEquals(grid.columns, grid.latestSemesterFirst().columns)
    }

    private val courses = GradeGrid("과목별 성적",
        listOf("과목명", "학기", "년도", "이수구분", "학점", "등급", "평점"), listOf(
            listOf("기초과목", "1학기", "2025", "전공기초", "3", "A+", "4.5"),
            listOf("교양과목", "1학기", "2026", "교양선택", "2", "B+", "3.5"),
            listOf("심화과목", "1학기", "2026", "전공선택", "3", "A", "4"),
            listOf("계절과목", "여름계절학기", "2026", "전공선택", "3", "P", ""),
            listOf("후속과목", "2학기", "2026", "전공선택", "3", "B", "3")
        ))

    @Test fun semesterSelectionMatchesBothYearAndTermAndPreservesOriginalGradeCells() {
        val semester = GradeGrid("학기별 성적", listOf("연도", "학기", "평균평점"), emptyList())
        val selected = courses.courseGradesFor(semester, listOf("2026", "1학기", "3.8"))
        assertEquals(listOf("교양과목", "심화과목"), selected.rows.map { it[0] })
        assertEquals(courses.columns, selected.columns)
        assertEquals(courses.rows.subList(1, 3), selected.rows)
        assertEquals(listOf("계절과목"), courses.courseGradesFor(semester,
            listOf("2026", "여름계절학기", "")).rows.map { it[0] })
    }

    @Test fun categorySelectionKeepsEverySemesterButDoesNotMatchOtherMajorCategories() {
        val category = GradeGrid("이수구분별 성적", listOf("평점", "이수구분"), emptyList())
        val selected = courses.courseGradesFor(category, listOf("3.7", "전공선택"))
        assertEquals(listOf("심화과목", "계절과목", "후속과목"), selected.rows.map { it[0] })
        assertTrue(courses.courseGradesFor(category, listOf("", "전공")).rows.isEmpty())
    }

    @Test fun missingCriteriaOrColumnsNeverExposeUnrelatedCourses() {
        val semester = GradeGrid("학기별 성적", listOf("년도", "학기"), emptyList())
        assertTrue(courses.courseGradesFor(semester, listOf("", "1학기")).rows.isEmpty())
        assertTrue(courses.courseGradesFor(semester, listOf("2026")).rows.isEmpty())
        assertTrue(courses.copy(columns = listOf("과목명")).courseGradesFor(semester,
            listOf("2026", "1학기")).rows.isEmpty())
        assertTrue(courses.courseGradesFor(GradeGrid("기타", listOf("평점"), emptyList()), listOf("4")).rows.isEmpty())
    }

    @Test fun PortalSpacingDifferencesDoNotPreventMatchingTheSameTerm() {
        val semester = GradeGrid("학기별 성적", listOf("년도", "학기"), emptyList())
        assertEquals(listOf("교양과목", "심화과목"), courses.courseGradesFor(semester,
            listOf(" 2026 ", "1 학기")).rows.map { it[0] })
    }

    @Test fun numericCourseSemestersMatchPortalSummarySemesterNames() {
        val coded = courses.copy(rows = courses.rows.map { row ->
            row.mapIndexed { index, value -> if (index == 1 && value in listOf("1학기", "2학기")) value.removeSuffix("학기") else value }
        })
        val semester = GradeGrid("학기별 성적", listOf("년도", "학기"), emptyList())
        assertEquals(listOf("교양과목", "심화과목"), coded.courseGradesFor(semester,
            listOf("2026", "1학기")).rows.map { it[0] })
        assertEquals(listOf("후속과목"), coded.courseGradesFor(semester,
            listOf("2026", "2학기")).rows.map { it[0] })
    }

    @Test fun officialCategoryAbbreviationsMatchFullCourseCategoryNames() {
        val category = GradeGrid("이수구분별 성적", listOf("이수구분"), emptyList())
        val all = GradeGrid("과목별 성적", listOf("과목명", "이수구분"), listOf(
            listOf("교양필수과목", "교양필수"), listOf("교양선택과목", "교양선택"),
            listOf("전공필수과목", "전공필수"), listOf("전공선택과목", "전공선택"), listOf("일반선택과목", "일반선택")))
        listOf("교필", "교선", "전필", "전선", "일선").forEachIndexed { index, label ->
            assertEquals(listOf(all.rows[index]), all.courseGradesFor(category, listOf(label)).rows)
        }
        assertTrue(all.courseGradesFor(category, listOf("전공")).rows.isEmpty())
    }

    @Test fun displayNormalizationDoesNotAlterCourseNamesGradesOrOtherNumericCells() {
        val parsed = parseGrades(Json.parseToJsonElement("""{"grids":{"G1":{
            "title":"과목별 성적","columns":["년도","학기","이수구분","과목명","등급","평점","기타"],
            "rows":[["2026","1","교필","교필 지도","A+","4.5","1"],["2026","여름계절학기","미분류","계절과목","P","","2"]]
        }}}""").jsonObject).single()
        assertEquals(listOf("2026", "1학기", "교양필수", "교필 지도", "A+", "4.5", "1"), parsed.rows[0])
        assertEquals(listOf("2026", "여름계절학기", "미분류", "계절과목", "P", "", "2"), parsed.rows[1])
    }
}
