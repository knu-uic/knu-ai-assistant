package kr.ac.kongju.knupick.data

internal const val UNIVERSITY_GUIDE_PAGE_SIZE = 10
internal const val MAX_CACHED_UNIVERSITY_GUIDE_PAGES = 5

internal fun UniversityLifePage.guidePageFromCatalog(requested: Int): UniversityLifePage {
    val total = (groups.size + UNIVERSITY_GUIDE_PAGE_SIZE - 1) / UNIVERSITY_GUIDE_PAGE_SIZE
    val page = requested.coerceIn(1, total.coerceAtLeast(1))
    return copy(groups = groups.drop((page - 1) * UNIVERSITY_GUIDE_PAGE_SIZE).take(UNIVERSITY_GUIDE_PAGE_SIZE),
        page = page, total_pages = total)
}

/** Admission year is independent of current grade (leave of absence, repeats, etc.). */
fun curriculumAdmissionYear(profile: Profile?): Int? = profile?.admission_year
    ?.takeIf { it in 1900..2200 }
    ?: profile?.student_id?.takeIf { it.length in 5..20 && it.all { c -> c in '0'..'9' } }
        ?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2200 }

fun curriculumForStudent(documents: List<UniversityDocument>, profile: Profile?): UniversityDocument? {
    val year = curriculumAdmissionYear(profile)
    return if (year != null) documents.filter { document ->
        val start = document.admission_year_start
        start != null && start <= year && (document.admission_year_end == null || year <= document.admission_year_end) &&
            document.range_status !in listOf("unknown", "conflict")
    }.maxByOrNull { it.admission_year_start!! } ?: documents.firstOrNull()
    else documents.firstOrNull()
}
