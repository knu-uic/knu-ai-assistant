package kr.ac.kongju.knupick

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kr.ac.kongju.knupick.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LmsNotificationDeviceTest {
    private val fixtureCourseName = "자동 알림 시험"
    private val fixtureAssignmentTitle = "시험 새 과제"
    private val fixtureNoticeTitle = "시험 새 공지"

    @Test fun assignmentNotificationsUseTheFirstSuccessfulCourseListAsTheirBaseline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "assignment-notification-test-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val course = LmsCourse(7, "수업")
        val existing = LmsAssignment(11, "기존 과제", "/courses/7/assignments/11", null, null,
            LmsSubmissionStatus.Unsubmitted)
        val added = existing.copy(id = 12, title = "추가 과제", lockAtMillis = 1_798_000_000_000L)
        fun observe(vararg items: LmsAssignment) = AndroidLmsBackground.recordAssignmentSnapshot(
            prefs, "student", course, listOf(LmsAssignmentGroup(null, "과제", items.toList())),
        )
        try {
            assertTrue(observe(existing).isEmpty())
            assertEquals(listOf("assignment:12"), observe(existing, added).map { it.key })
            assertTrue(observe(added.copy(title = "수정"), existing, added).isEmpty())
            assertTrue(observe().isEmpty())
            assertTrue(observe(existing, added).isEmpty())
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun learningRegistrationUsesTheSchoolMessageAndCourse() {
        val subject = "[시험 과목] '학습 자료'가 등록되었습니다."
        val body = " - 학습요소 바로가기 : http://knulms.kongju.ac.kr/courses/123/modules/items/456?return_url=test"
        val courses = listOf(LmsCourse(123, "시험 과목"))
        val alert = requireNotNull(learningRegistrationAlert(subject, body, courses))
        assertEquals("learning:123:456", alert.key)
        assertEquals("학습 자료", alert.title)
        assertEquals(LmsAlertType.LearningItem, alert.type)
        assertEquals(LmsCourseItemTarget(123, LmsCourseItemKind.Learning, 456), alert.target)
        assertEquals(null, learningRegistrationAlert(subject, body.replace("knulms.kongju.ac.kr", "example.org"), courses))
        assertEquals(null, learningRegistrationAlert("일반 메시지", body, courses))
    }

    @Test fun liveInboxRecognizesAReceivedLearningRegistration() = runBlocking {
        val expected = InstrumentationRegistry.getArguments().getString("learning_alert_key")
        assumeTrue(!expected.isNullOrBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val snapshot = requireNotNull(AndroidAcademicStore(context).read(server))
        val reader = AndroidLmsReader()
        try {
            val recent = reader.inboxAlerts(System.currentTimeMillis() - 24 * 60 * 60 * 1000L, snapshot.lms?.courses.orEmpty())
            assertTrue("The received LearningX registration should appear as an LMS activity", recent.any {
                it.key == expected && it.type == LmsAlertType.LearningItem
            })
        } finally {
            reader.close()
        }
    }

    @Test fun readAvailableCourseActivityFromTheSchool() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("check_course_activity_sources") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = AndroidSessionStore(context)
        val snapshot = requireNotNull(AndroidAcademicStore(context).read(session.serverUrl))
        val reader = AndroidLmsReader()
        try {
            val courses = try { reader.read(snapshot.student_id).courses }
            catch (e: LmsSessionExpired) {
                val password = AndroidSchoolCredentials(context).read(session.serverUrl, snapshot.student_id) ?: throw e
                check(reconnectSchoolLms(context, session.serverUrl, snapshot.student_id, password))
                reader.read(snapshot.student_id).courses
            }
            assertTrue(courses.isNotEmpty())
            var deadlines = 0
            var files = 0
            var grades = 0
            var comments = 0
            var fileReads = 0
            var feedbackReads = 0
            suspend fun optionalRead(name: String, read: suspend () -> List<CourseAlertEntry>): List<CourseAlertEntry>? =
                try { read() }
                catch (e: LmsSessionExpired) { println("Course activity source $name unavailable: redirect/auth"); null }
                catch (e: LmsFetchFailed) { println("Course activity source $name unavailable: HTTP ${e.status}"); null }
            for (course in courses) {
                deadlines += assignmentDeadlines(course, reader.courseAssignments(course.course_id)).size
                optionalRead("files") { reader.courseFiles(course) }?.let { files += it.size; fileReads++ }
                optionalRead("feedback") {
                    reader.courseFeedback(course, setOf(LmsAlertType.Grade, LmsAlertType.SubmissionComment))
                }?.let { feedback ->
                    grades += feedback.count { it.alert.type == LmsAlertType.Grade }
                    comments += feedback.count { it.alert.type == LmsAlertType.SubmissionComment }
                    feedbackReads++
                }
            }
            val invites = optionalRead("activity-stream") { reader.courseInvitations(courses) }
            println("Course activity read: deadlines=$deadlines files=$files files_ok=$fileReads grades=$grades comments=$comments feedback_ok=$feedbackReads invites=${invites?.size}")
            assertTrue("Expected existing assignments in the connected LMS.", deadlines > 0)
        } finally { reader.close() }
    }

    @Test fun courseActivitySnapshotsKeepTypesIndependentAndNotifyOnlyChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testId = UUID.randomUUID().toString()
        val prefsName = "knu_lms_course_alert_test_$testId"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) =
                super.getSharedPreferences(if (name == "knu_lms_background") prefsName else name, mode)
        }
        val server = AndroidSessionStore(isolated).serverUrl
        val owner = MessageDigest.getInstance("SHA-256").digest("$server\n$testId".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertTrue(isolated.getSharedPreferences("knu_lms_background", Context.MODE_PRIVATE).edit()
            .putString("owner", owner).commit())
        assertTrue(AndroidLmsBackground.notificationAllowed(context))
        val manager = context.getSystemService(NotificationManager::class.java)
        val snapshot = DevicePortalData(testId, "시험", "시험", 1, synced_at = 1)
        val types = listOf(LmsAlertType.DueDateChange, LmsAlertType.File, LmsAlertType.Grade,
            LmsAlertType.Invitation, LmsAlertType.SubmissionComment)
        fun posted() = manager.activeNotifications.filter { it.tag?.startsWith("lms:$owner:") == true }
        fun save(type: LmsAlertType, entries: List<CourseAlertEntry>) =
            AndroidLmsBackground.saveCourseAlertSnapshot(isolated, owner, snapshot, "8", type, entries)
        fun entry(type: LmsAlertType, id: String, revision: String = "") =
            CourseAlertEntry(LmsAlert(id, "검증 ${type.title}", type), revision)
        try {
            types.forEach { AndroidLmsBackground.setAlertType(isolated, server, testId, it, true) }
            val due = LmsAlertType.DueDateChange
            save(due, listOf(entry(due, "8:1", "1700000000000")))
            types.drop(1).forEach { save(it, emptyList()) }
            assertTrue(posted().isEmpty())
            save(due, listOf(entry(due, "8:1", "1700003600000"), entry(due, "8:2", "1700003600000")))
            types.drop(1).forEach { save(it, listOf(entry(it, "8:1"))) }
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (posted().size < types.size && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            assertEquals(types.map { "검증 ${it.title}" }.sorted(),
                posted().mapNotNull { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() }.sorted())
            posted().forEach { manager.cancel(it.tag, it.id) }
            save(due, listOf(entry(due, "8:1", "1700003600000"), entry(due, "8:2", "1700003600000")))
            types.drop(1).forEach { save(it, listOf(entry(it, "8:1"))) }
            SystemClock.sleep(200)
            assertTrue(posted().isEmpty())
        } finally {
            posted().forEach { manager.cancel(it.tag, it.id) }
            isolated.deleteSharedPreferences(prefsName)
        }
    }

    @Test fun postExistingItemsForNotificationTapCheck() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("post_lms_notifications") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = AndroidSessionStore(context)
        val snapshot = requireNotNull(AndroidAcademicStore(context).read(session.serverUrl)) {
            "Sign in and save an LMS snapshot before running this device check."
        }
        val lms = requireNotNull(snapshot.lms)
        assertTrue(AndroidLmsBackground.notificationAllowed(context))
        val examples = listOf("notice", "assignment").map { type ->
            lms.tasks.filter { it.task_type == type && it.external_id != null && !it.is_done &&
                it.courseItemTarget(lms.courses)?.itemId != null }
                .maxByOrNull { it.activity_at ?: Long.MIN_VALUE }
                ?: error("No clickable $type in the saved LMS snapshot.")
        }
        // Exercise the production notifier without changing the school records or deduplication history.
        AndroidLmsBackground.postNotifications(context, snapshot, examples)
        val manager = context.getSystemService(NotificationManager::class.java)
        val titles = examples.map { it.title }.toSet()
        val deadline = SystemClock.elapsedRealtime() + 3000
        do {
            val posted = manager.activeNotifications.map { it.notification }.filter {
                it.channelId == "lms_updates" && it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() in titles
            }
            if (posted.size == examples.size) {
                assertEquals(examples.size, posted.mapNotNull { it.contentIntent }.distinct().size)
                return
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Expected both LMS notifications in the Android notification manager.")
    }

    @Test fun backgroundSnapshotNotifiesOnlyNewItemsAndPersistsDeduplication() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("check_new_lms_notifications") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(AndroidLmsBackground.notificationAllowed(context))
        val inspectLockScreen = args.getString("inspect_lms_lock_screen") == "true"
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (inspectLockScreen) {
            assertTrue("Device must be locked before posting", keyguard.isDeviceLocked)
            assertTrue("Screen must be off before posting", !context.getSystemService(PowerManager::class.java).isInteractive)
        }
        val testId = UUID.randomUUID().toString()
        val prefsName = "knu_lms_background_test_$testId"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) =
                super.getSharedPreferences(if (name == "knu_lms_background") prefsName else name, mode)
        }
        val server = AndroidSessionStore(isolated).serverUrl
        val owner = MessageDigest.getInstance("SHA-256").digest("$server\n$testId".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val prefs = isolated.getSharedPreferences("knu_lms_background", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("owner", owner).commit())
        val manager = context.getSystemService(NotificationManager::class.java)
        fun posted() = manager.activeNotifications.filter { it.tag?.startsWith("lms:$owner:") == true }
        fun clearPosted() = posted().forEach { manager.cancel(it.tag, it.id) }
        val course = LmsCourse(8, fixtureCourseName)
        fun task(id: Int, type: String, title: String, key: String, done: Boolean = false) =
            LmsTask(id, type, title, course_name = course.course_name, external_id = key, is_done = done)
        val existing = task(1, "notice", "시험 기존 공지", "announcement:1")
        val assignment = task(2, "assignment", fixtureAssignmentTitle, "assignment:2")
        val notice = task(3, "notice", fixtureNoticeTitle, "announcement:3")
        val completed = task(4, "assignment", "시험 완료 과제", "assignment:4", done = true)
        val lecture = task(5, "lecture", "시험 강의", "lecture_item:8:5")
        val baseline = DevicePortalData(testId, "시험 계정", "시험 학과", 1, synced_at = 1,
            lms = DeviceLmsData(listOf(course), listOf(existing)))
        val updated = baseline.copy(synced_at = 2,
            lms = DeviceLmsData(listOf(course), listOf(existing, assignment, notice, completed, lecture)))
        val assignmentList = listOf(LmsAssignmentGroup(null, "과제", listOf(
            LmsAssignment(2, assignment.title, "/courses/8/assignments/2", null, null, LmsSubmissionStatus.Unsubmitted),
            LmsAssignment(4, completed.title, "/courses/8/assignments/4", null, null, LmsSubmissionStatus.Submitted),
        )))
        var keepForInspection = false
        try {
            AndroidLmsBackground.notifyNewItems(isolated, owner, baseline)
            assertTrue(AndroidLmsBackground.recordAssignmentSnapshot(prefs, owner, course, emptyList()).isEmpty())
            SystemClock.sleep(300)
            assertTrue(posted().isEmpty())
            AndroidLmsBackground.notifyNewItems(isolated, owner, updated)
            AndroidLmsBackground.postAlerts(isolated, updated,
                AndroidLmsBackground.recordAssignmentSnapshot(prefs, owner, course, assignmentList))
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (posted().size < 2 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            val titles = posted().map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() }
            assertEquals(listOf(assignment.title, notice.title).sorted(), titles.filterNotNull().sorted())
            if (inspectLockScreen) {
                assertTrue("Device must still be locked after posting", keyguard.isDeviceLocked)
                keepForInspection = true
                return
            }
            clearPosted()
            AndroidLmsBackground.notifyNewItems(isolated, owner, updated)
            assertTrue(AndroidLmsBackground.recordAssignmentSnapshot(prefs, owner, course, assignmentList).isEmpty())
            SystemClock.sleep(300)
            assertTrue("A later background read must not notify for the same items", posted().isEmpty())
            AndroidLmsBackground.setAlertType(isolated, server, testId, LmsAlertType.Assignment, false)
            AndroidLmsBackground.setAlertType(isolated, server, testId, LmsAlertType.ConversationAdded, true)
            val selectedTypes = AndroidLmsBackground.alertPreferences(isolated, server, testId).types
            assertTrue(LmsAlertType.Announcement in selectedTypes)
            assertTrue(LmsAlertType.Assignment !in selectedTypes)
            assertTrue(LmsAlertType.Assignment in AndroidLmsBackground.alertPreferences(isolated, server, "another-account").types)
            AndroidLmsBackground.postAlerts(isolated, updated, listOf(
                LmsAlert("assignment:8", "끄기 시험", LmsAlertType.Assignment),
                LmsAlert("message:8", "메시지 끄기 시험", LmsAlertType.Message),
                LmsAlert("conversation-add:8", "대화에 추가 켜기 시험", LmsAlertType.ConversationAdded),
            ))
            val replyDeadline = SystemClock.elapsedRealtime() + 3000
            while (posted().isEmpty() && SystemClock.elapsedRealtime() < replyDeadline) SystemClock.sleep(100)
            assertEquals(listOf("대화에 추가 켜기 시험"),
                posted().map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() })

            AndroidLmsBackground.setAlertsEnabled(isolated, server, testId, false)
            val muted = AndroidLmsBackground.alertPreferences(isolated, server, testId)
            assertFalse(muted.notificationsEnabled)
            assertEquals(selectedTypes, muted.types)
            assertTrue(AndroidLmsBackground.alertPreferences(isolated, server, "another-account").notificationsEnabled)
            val dismissedBy = SystemClock.elapsedRealtime() + 3000
            while (posted().isNotEmpty() && SystemClock.elapsedRealtime() < dismissedBy) SystemClock.sleep(100)
            assertTrue("Disabling LMS alerts dismisses existing LMS notifications", posted().isEmpty())
            val mutedNotice = task(6, "notice", "알림 중지 중 공지", "announcement:6")
            val updatedLms = requireNotNull(updated.lms)
            val mutedLms = updatedLms.copy(tasks = updatedLms.tasks + mutedNotice)
            val mutedSnapshot = updated.copy(synced_at = 3, lms = mutedLms)
            AndroidLmsBackground.notifyNewItems(isolated, owner, mutedSnapshot)
            SystemClock.sleep(300)
            assertTrue(posted().isEmpty())

            AndroidLmsBackground.setAlertsEnabled(isolated, server, testId, true)
            assertTrue(AndroidLmsBackground.alertPreferences(isolated, server, testId).notificationsEnabled)
            assertEquals(selectedTypes, AndroidLmsBackground.alertPreferences(isolated, server, testId).types)
            AndroidLmsBackground.notifyNewItems(isolated, owner, mutedSnapshot)
            SystemClock.sleep(300)
            assertTrue("Items already synced while muted must not be replayed", posted().isEmpty())
            val newNotice = task(7, "notice", "알림 재개 후 공지", "announcement:7")
            AndroidLmsBackground.notifyNewItems(isolated, owner,
                mutedSnapshot.copy(synced_at = 4, lms = mutedLms.copy(tasks = mutedLms.tasks + newNotice)))
            val restoredBy = SystemClock.elapsedRealtime() + 3000
            while (posted().isEmpty() && SystemClock.elapsedRealtime() < restoredBy) SystemClock.sleep(100)
            assertEquals(listOf(newNotice.title),
                posted().map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() })
        } finally {
            if (!keepForInspection) clearPosted()
            isolated.deleteSharedPreferences(prefsName)
        }
    }

    @Test fun clearLockScreenTestNotifications() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("clear_lms_lock_screen_test") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val fixtureTitles = setOf(fixtureAssignmentTitle, fixtureNoticeTitle)
        manager.activeNotifications.filter {
            val extras = it.notification.extras
            it.notification.channelId == "lms_updates" &&
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() in fixtureTitles &&
                extras.getCharSequence(Notification.EXTRA_TEXT)?.endsWith(" · $fixtureCourseName") == true
        }.forEach { manager.cancel(it.tag, it.id) }
    }
}
