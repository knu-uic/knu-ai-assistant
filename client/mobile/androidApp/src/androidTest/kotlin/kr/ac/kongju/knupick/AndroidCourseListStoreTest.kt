package kr.ac.kongju.knupick

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsCourseAnnouncement
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import kr.ac.kongju.knupick.data.LmsAssignment
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.withAssignmentStatus
import kr.ac.kongju.knupick.data.withVideoStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidCourseListStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val course = LmsCourse(17, "테스트 강의", "2026년 2학기")
    private val notice = LmsCourseAnnouncement(1, "기존 공지", null, "https://knulms.kongju.ac.kr")
    private val kind = AndroidCourseListStore.Announcements

    private fun isolatedContext(): Context = object : ContextWrapper(context) {
        val directory = context.cacheDir.resolve("course-lists-test-${UUID.randomUUID()}")
        override fun getNoBackupFilesDir() = directory
    }

    @Test fun liveCourseListsCanBeReadFromStorageByANewClient() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("liveCourseLists") == "true")
        val server = AndroidSessionStore(context).serverUrl
        val account = requireNotNull(AndroidAcademicStore(context).read(server))
        val id = requireNotNull(arguments.getString("learningx_course")?.toIntOrNull())
        val course = requireNotNull(account.lms?.courses?.firstOrNull { it.course_id == id })
        val client = AndroidPortalClient(context)
        val weekly = client.courseContent(account.student_id, id)
        val assignments = client.courseAssignments(account.student_id, id)
        val notices = client.courseAnnouncements(account.student_id, id)
        assertTrue(weekly.modules.isNotEmpty())

        val reopened = AndroidPortalClient(context)
        val now = System.currentTimeMillis()
        val cachedWeekly = requireNotNull(reopened.cachedCourseContent(server, account.student_id, course))
        val cachedAssignments = requireNotNull(reopened.cachedCourseAssignments(server, account.student_id, course))
        val cachedNotices = requireNotNull(reopened.cachedCourseAnnouncements(server, account.student_id, course))
        assertEquals(weekly, cachedWeekly.value)
        assertEquals(assignments, cachedAssignments.value)
        assertEquals(notices, cachedNotices.value)
        assertTrue(listOf(cachedWeekly.observation, cachedAssignments.observation, cachedNotices.observation).all { it.isFresh(now) })
    }

    @Test fun persistEmptyAndRejectEarlierResponsesAndOtherTerms() {
        val isolated = isolatedContext()
        val cache = AndroidCourseListStore(isolated, "test", "student")
        try {
            val earlier = CourseListRequests.begin()
            val later = CourseListRequests.begin()
            val removed = cache.save(course, kind, emptyList(), later)
            assertEquals(removed, cache.save(course, kind, listOf(notice), earlier))
            val reopened = AndroidCourseListStore(isolated, "test", "student")
            assertEquals(removed, reopened.read(course, kind))
            assertNull(reopened.read(course.copy(term = "2027년 1학기"), kind))
            assertNull(AndroidCourseListStore(isolated, "test", "other").read(course, kind))
        } finally { isolated.noBackupFilesDir.deleteRecursively() }
    }

    @Test fun itemUpdateKeepsOtherRowsAndDoesNotRefreshTheListTimestamp() = runBlocking {
        val isolated = isolatedContext()
        val cache = AndroidCourseListStore(isolated, "test", "student")
        val assignments = AndroidCourseListStore.Assignments
        val first = LmsAssignment(1, "과제 1", "", null, null, LmsSubmissionStatus.Unsubmitted)
        val second = first.copy(id = 2, title = "과제 2")
        val initialRows = listOf(LmsAssignmentGroup(1, "과제", listOf(first, second)))
        val original = cache.save(course, assignments, initialRows, CourseListRequests.begin())
        val merge = { groups: List<LmsAssignmentGroup>, status: LmsSubmissionStatus -> groups.withAssignmentStatus(2, status) }
        try {
            cache.foregroundItem(course, assignments, { true }, load = { null }, merge = merge)
            assertEquals(original, cache.read(course, assignments))
            cache.foregroundItem(course, assignments, { true }, load = { LmsSubmissionStatus.Submitted }, merge = merge)
            val saved = checkNotNull(AndroidCourseListStore(isolated, "test", "student").read(course, assignments))
            assertEquals(original.observation, saved.observation)
            assertEquals(listOf(first, second.copy(submissionStatus = LmsSubmissionStatus.Submitted)), saved.value.single().assignments)
        } finally { isolated.noBackupFilesDir.deleteRecursively() }
    }

    @Test fun liveDetailReadsKeepWholeListTimestamps() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCourseItemStatus") == "true")
        val server = AndroidSessionStore(context).serverUrl
        val account = checkNotNull(AndroidAcademicStore(context).read(server))
        val student = account.student_id
        val course = checkNotNull(account.lms?.courses?.firstOrNull { "리눅스시스템" in it.course_name })
        val client = AndroidPortalClient(context)
        val assignments = client.courseAssignments(student, course.course_id)
        val selected = assignments.flatMap { it.assignments }.first { it.submissionStatus != null }
        val assignmentCheck = checkNotNull(client.cachedCourseAssignments(server, student, course)).observation
        val detail = client.courseAssignmentDetail(server, student, course, selected.id)
        val status = checkNotNull(detail.assignment.submissionStatus)
        val savedAssignments = checkNotNull(client.cachedCourseAssignments(server, student, course))
        assertEquals(assignmentCheck, savedAssignments.observation)
        assertEquals(assignments.withAssignmentStatus(selected.id, status), savedAssignments.value)

        val modules = client.courseContent(student, course.course_id)
        val video = modules.modules.flatMap { it.items }.first { it.kind == "video" && !it.locked && it.completed == false }
        val weeklyCheck = checkNotNull(client.cachedCourseContent(server, student, course)).observation
        val updated = checkNotNull(client.refreshCourseVideoStatus(server, student, course, video.id.toLong()))
        val savedWeekly = checkNotNull(client.cachedCourseContent(server, student, course))
        assertEquals(weeklyCheck, savedWeekly.observation)
        assertEquals(modules.withVideoStatus(updated), savedWeekly.value)
        assertNotNull(updated.attendanceItemId)
    }

    @Test fun manualReadPreemptsTheSameListAndBackgroundSkipsItsSuccessfulResult() = runBlocking {
        val isolated = isolatedContext()
        val cache = AndroidCourseListStore(isolated, "test", "student")
        try {
            withTimeout(5_000) {
                val started = CompletableDeferred<Unit>()
                val stopped = CompletableDeferred<Unit>()
                val background = async {
                    cache.background(course, kind, { true }) {
                        assertTrue(started.complete(Unit))
                        try { awaitCancellation() } finally { stopped.complete(Unit) }
                    }
                }
                started.await()
                val result = cache.foreground(course, kind, { true }) {
                    assertTrue(stopped.isCompleted)
                    assertFalse(background.isCompleted)
                    listOf(notice)
                }
                assertEquals(result, background.await())
                assertEquals(result, cache.read(course, kind)?.value)
                cache.foreground(course, kind, { true }) { emptyList() }
                assertEquals(emptyList<LmsCourseAnnouncement>(), cache.read(course, kind)?.value)
            }
        } finally { isolated.noBackupFilesDir.deleteRecursively() }
    }

    @Test fun failedManualReadKeepsThePriorResultAndBackgroundImmediatelyRetries() = runBlocking {
        val isolated = isolatedContext()
        val cache = AndroidCourseListStore(isolated, "test", "student")
        try {
            withTimeout(5_000) {
                val old = cache.save(course, kind, listOf(notice), CourseListRequests.begin())
                try {
                    cache.foreground(course, kind, { true }) { throw IOException("Offline") }
                    error("The failure must reach the caller")
                } catch (_: IOException) {
                    assertEquals(old, cache.read(course, kind))
                }

                val missing = course.copy(course_id = 19)
                val started = CompletableDeferred<Unit>()
                val failed = CompletableDeferred<Unit>()
                val background = async {
                    cache.background(missing, kind, { true }) {
                        if (started.complete(Unit)) awaitCancellation()
                        assertTrue(failed.isCompleted)
                        listOf(notice)
                    }
                }
                started.await()
                try {
                    cache.foreground(missing, kind, { true }) {
                        assertNull(cache.read(missing, kind))
                        failed.complete(Unit)
                        throw IOException("Connection interrupted")
                    }
                    error("The failure must reach the caller")
                } catch (_: IOException) {
                    assertTrue(failed.isCompleted)
                }
                assertEquals(listOf(notice), background.await())
            }
        } finally { isolated.noBackupFilesDir.deleteRecursively() }
    }
}
