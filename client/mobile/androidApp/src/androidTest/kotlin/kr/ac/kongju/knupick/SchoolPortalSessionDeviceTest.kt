package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.PortalBoardCategory
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SchoolPortalSessionDeviceTest {
    @Test fun readsAndReopensIntegratedPortalTabs() = runBlocking {
        val registry = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val context = registry.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val profile = requireNotNull(AndroidAcademicStore(context).read(server)) { "An existing school account is required" }
        val student = profile.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)

        suspend fun academic(section: PortalAcademicSection) = runSchoolBrowser(context, server,
            AndroidPortalClient.Request(student, password, {}, "portal", profile, academicSection = section)).data
        suspend fun counseling(task: SchoolCounselingRequest) = runSchoolBrowser(context, server,
            AndroidPortalClient.Request(student, password, {}, "counseling", null, counseling = task)).counseling

        val through = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).toString()
        val courses = profile.lms?.courses.orEmpty().filter { !it.term.isNullOrBlank() }
        withTimeout(180_000) {
            val advisors = async { counseling(SchoolCounselingRequest.Directory) }
            val boards = async {
                require(courses.isNotEmpty()) { "An existing E-Class course is required" }
                readPortalBoards(context, server, student, courses, category = PortalBoardCategory.Reports)
            }
            assertTrue("Counseling directory did not load", advisors.await()?.advisors?.success == true)
            val reportCourses = boards.await()?.courses.orEmpty()
            assertTrue("E-Class reports did not load", reportCourses.isNotEmpty())
            assertTrue("The counseling form could not be reused",
                counseling(SchoolCounselingRequest.Directory)?.advisors?.success == true)

            val timetable = async { academic(PortalAcademicSection.Timetable) }
            val history = async { counseling(SchoolCounselingRequest.History("2022-01-01", through)) }
            assertTrue("Timetable data is missing", timetable.await()?.timetable != null)
            assertTrue("Counseling history did not load", history.await()?.history?.success == true)

            val empty = async { counseling(SchoolCounselingRequest.History("2022-01-01", "2022-01-02")) }
            val again = async { academic(PortalAcademicSection.Timetable) }
            assertTrue("A reused timetable tab did not return its data", again.await()?.timetable != null)
            assertTrue("The reused history tab did not apply the new dates",
                empty.await()?.history?.let { it.success && it.to == "2022-01-02" } == true)

            val grades = async { academic(PortalAcademicSection.Grades) }
            val credits = async { academic(PortalAcademicSection.Credits) }
            assertTrue("Grades did not load", grades.await()?.cumulative_grades != null)
            assertTrue("Graduation credits did not load", credits.await()?.graduation_credits != null)

            val course = courses.first { it.course_id in reportCourses }
            val reusedReports = readPortalBoards(context, server, student, listOf(course), category = PortalBoardCategory.Reports)
            assertTrue("The E-Class tab could not be reused", reusedReports?.courses?.isNotEmpty() == true)
        }
    }
}
