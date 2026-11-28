package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.*
import kotlin.test.*

class UniversityLifeTest {
    private val documents = listOf(
        UniversityDocument(26, "2026", "https://school", admission_year_start = 2026, admission_year_end = 2026),
        UniversityDocument(25, "2025", "https://school", admission_year_start = 2025, admission_year_end = 2025),
        UniversityDocument(21, "2021~2024", "https://school", admission_year_start = 2021, admission_year_end = 2024),
        UniversityDocument(17, "2017~2020", "https://school", admission_year_start = 2017, admission_year_end = 2020),
    )
    @Test fun admissionRangeSelectsOriginalPageIndependentlyOfCurrentGrade() {
        assertEquals(21, curriculumForStudent(documents, Profile(student_id = "202200123", year = 4))?.content_id)
        assertEquals(17, curriculumForStudent(documents, Profile(student_id = "202003236", year = 2))?.content_id)
        assertEquals(25, curriculumForStudent(documents, Profile(student_id = "202200123", admission_year = 2025))?.content_id)
    }
    @Test fun unknownYearFallsBackToNewestButDoesNotInventAnAdmissionYearFromGrade() {
        assertNull(curriculumAdmissionYear(Profile(student_id = "not-a-number", year = 4)))
        assertEquals(26, curriculumForStudent(documents, Profile(year = 4))?.content_id)
        assertEquals(26, curriculumForStudent(documents, Profile(admission_year = 2014))?.content_id)
        assertNull(curriculumForStudent(emptyList(), Profile(admission_year = 2022)))
    }
    @Test fun conflictingRangeIsNotChosenOverVerifiedRange() {
        val conflicting = UniversityDocument(22, "충돌", "https://school", admission_year_start = 2022, range_status = "conflict")
        assertEquals(21, curriculumForStudent(listOf(conflicting) + documents, Profile(admission_year = 2022))?.content_id)
    }
}
