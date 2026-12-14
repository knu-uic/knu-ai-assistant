package kr.ac.kongju.knupick

import android.app.DownloadManager
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.Html
import android.text.style.ImageSpan
import android.text.style.URLSpan
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.LmsAssignmentAction
import kr.ac.kongju.knupick.data.LmsAssignmentDetail
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.LmsCourseItemKind
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LmsActivityResultDeviceTest {
    @Test fun canvasAuthenticationRedirectsAreRecognizedForCoursePages() {
        fun uri(url: String) = Uri.parse(url)
        assertTrue(SchoolPlayerUi.isCanvasCoursePage(uri("https://knulms.kongju.ac.kr/courses/17/assignments/8"), 17))
        assertTrue(SchoolPlayerUi.isCanvasCoursePage(uri("https://knulms.kongju.ac.kr/courses/17/quizzes/8"), 17))
        assertFalse(SchoolPlayerUi.isCanvasCoursePage(uri("https://knulms.kongju.ac.kr/courses/171/assignments/8"), 17))
        assertTrue(SchoolPlayerUi.isCanvasLogin(uri("https://knulms.kongju.ac.kr/login/canvas")))
        assertTrue(SchoolPlayerUi.isCanvasLogin(uri("https://login.kongju.ac.kr/")))
        assertFalse(SchoolPlayerUi.isCanvasLogin(uri("https://knulms.kongju.ac.kr/courses/17/assignments/8")))
        assertFalse(SchoolPlayerUi.isCanvasLogin(uri("https://example.com/login/canvas")))
    }

    @Test fun canvasAssignmentDetailLoadsDescriptionAndRespectsSubmissionPermissions() = runBlocking<Unit> {
        var locked = false
        var canSubmit = true
        var submission = """{"workflow_state":"unsubmitted"}"""
        val http = HttpClient(MockEngine { request ->
            assertEquals("/api/v1/courses/17/assignments/8", request.url.encodedPath)
            assertEquals(listOf("submission", "can_submit", "academic_integrity_pledge"), request.url.parameters.getAll("include[]"))
            assertEquals("Bearer test", request.headers[HttpHeaders.Authorization])
            respond("""{
                "id":8,"name":"과제","description":"<p>과제 설명</p>","due_at":"2026-12-10T03:00:00Z",
                "published":true,"locked_for_user":$locked,"can_submit":$canSubmit,
                "submission_types":["online_upload"],"submission":$submission
            }""".trimIndent())
        })
        val reader = AndroidLmsReader(client = http, canvasToken = "test", allowWebViewSession = false)
        try {
            val detail = reader.courseAssignmentDetail(17, 8)
            assertEquals("<p>과제 설명</p>", detail.descriptionHtml)
            assertEquals("2026.12.10 12:00", detail.assignment.dueAt)
            assertEquals(LmsSubmissionStatus.Unsubmitted, detail.assignment.submissionStatus)
            assertEquals(LmsAssignmentAction.Upload, detail.action)
            assertTrue(detail.submittedFiles.isEmpty())
            canSubmit = false
            assertNull(reader.courseAssignmentDetail(17, 8).action)
            locked = true
            canSubmit = true
            submission = """{"workflow_state":"submitted","attachments":[
                {"id":4,"display_name":"답안.zip","url":"/files/4/download","content-type":"application/zip"},
                {"id":4,"filename":"duplicate.zip","url":"/files/4/download"},
                {"id":5,"filename":"outside.zip","url":"https://example.com/files/5"}
            ]}""".trimIndent()
            val lockedDetail = reader.courseAssignmentDetail(17, 8)
            assertTrue(lockedDetail.locked)
            assertEquals("<p>과제 설명</p>", lockedDetail.descriptionHtml)
            assertNull(lockedDetail.action)
            assertEquals(LmsSubmissionStatus.Submitted, lockedDetail.assignment.submissionStatus)
            val submitted = lockedDetail.submittedFiles.single()
            assertEquals("답안.zip", submitted.name)
            assertEquals("https://knulms.kongju.ac.kr/files/4/download", submitted.url)
            assertTrue(submitted.isZip)
        } finally {
            reader.close()
        }
    }

    @Test fun liveAssignmentUsesNativeDetailsBeforeOpeningSubmission() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCanvasAssignment") == "true")
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val account = checkNotNull(AndroidAcademicStore(context).read(server))
        val course = checkNotNull(account.lms?.courses?.firstOrNull { "리눅스시스템" in it.course_name })
        val reader = schoolCanvasReader(context, account.student_id, allowWebViewSession = false)
        val detail = try {
            reader.verify(account.student_id)
            val assignments = reader.courseAssignments(course.course_id).flatMap { it.assignments }
            var readable: LmsAssignmentDetail? = null
            for (assignment in assignments.reversed()) {
                val candidate = reader.courseAssignmentDetail(course.course_id, assignment.id)
                if (candidate.descriptionHtml.readableText().isNotBlank()) {
                    readable = candidate
                    if (candidate.action == LmsAssignmentAction.Upload) break
                }
            }
            checkNotNull(readable) { "The live course should have an assignment with a readable description" }
        } finally { reader.close() }
        val assignment = detail.assignment
        val body = detail.descriptionHtml.readableText()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewModel: PickViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[PickViewModel::class.java] }
            withTimeout(15_000) { viewModel.controller.state.first { it.authenticated && it.courses.isNotEmpty() } }
            scenario.onActivity {
                viewModel.controller.openLms(LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, assignment.id))
            }
            awaitNode { it.text?.toString()?.normalizedText()?.contains(body.take(20)) == true }
            assignment.dueAt?.let { due ->
                val (_, month, day) = due.substringBefore(' ').split(".")
                awaitNode { it.text?.toString()?.contains("${month.toInt()}월 ${day.toInt()}일 ${due.substringAfter(' ')}까지") == true }
            }
            val statusLabel = when (assignment.submissionStatus) {
                LmsSubmissionStatus.Excused -> "면제"
                LmsSubmissionStatus.Missing -> "미제출"
                LmsSubmissionStatus.Graded -> "채점 완료"
                LmsSubmissionStatus.Submitted -> "제출 완료"
                LmsSubmissionStatus.Unsubmitted -> "미제출"
                null -> "제출 상태 확인 불가"
            }
            awaitNode { it.text?.toString() == statusLabel }
            scenario.onActivity { activity ->
                assertFalse(schoolPlayers(activity.findViewById(android.R.id.content)).any { it.isShown })
            }
            val actionLabel = when (detail.action) {
                LmsAssignmentAction.Upload -> "파일 첨부·제출"
                LmsAssignmentAction.Submit -> "학교에서 제출"
                LmsAssignmentAction.Quiz -> "퀴즈 응시"
                LmsAssignmentAction.ExternalTool -> "외부 도구에서 과제 열기"
                null -> {
                    android.util.Log.i("KnuAssignmentDetailTest", "Native details verified; selected assignment has no submission action.")
                    return@use
                }
            }
            val action = awaitNode { it.text?.toString() == actionLabel }
            val button = generateSequence(action) { it.parent }.first { it.isClickable }
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            if (detail.action == LmsAssignmentAction.Upload) {
                awaitNode { it.text?.toString() == "제출 코멘트 (선택)" }
                val attach = awaitNode { it.text?.toString() == "파일 첨부" }
                val submit = awaitNode { it.text?.toString() == "제출하기" }
                assertFalse(generateSequence(submit) { it.parent }.any { it.isClickable && it.isEnabled })
                val directory = File(context.cacheDir, "lms-attachments/${UUID.randomUUID()}").apply { mkdirs() }
                val document = File(directory, "제출 화면 확인.${detail.allowedExtensions.firstOrNull() ?: "txt"}")
                    .apply { writeText("Canvas assignment UI fixture") }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.lms-attachments", document)
                val picker = object : Instrumentation.ActivityMonitor() {
                    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                        if (intent.action != Intent.ACTION_OPEN_DOCUMENT) null
                        else Instrumentation.ActivityResult(android.app.Activity.RESULT_OK, Intent().setData(uri))
                }
                instrumentation.addMonitor(picker)
                try {
                    assertTrue(generateSequence(attach) { it.parent }.first { it.isClickable }
                        .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    awaitNode { it.text?.toString() == document.name }
                    val field = awaitNode { it.isEditable }
                    assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "제출 코멘트 입력 확인")
                    }))
                    awaitNode { it.text?.toString() == "제출하기" && generateSequence(it) { node -> node.parent }
                        .any { node -> node.isClickable && node.isEnabled } }
                } finally {
                    instrumentation.removeMonitor(picker)
                    directory.deleteRecursively()
                }
                scenario.onActivity { activity ->
                    assertFalse(schoolPlayers(activity.findViewById(android.R.id.content)).any { it.isShown })
                }
                val cancel = awaitNode { it.text?.toString() == "취소" }
                assertTrue(generateSequence(cancel) { it.parent }.first { it.isClickable }
                    .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return@use
            }
            withTimeout(85_000) {
                while (true) {
                    val ready = CompletableDeferred<Boolean>()
                    scenario.onActivity { activity ->
                        val view = schoolPlayers(activity.findViewById(android.R.id.content)).flatMap(::webViews).firstOrNull { web ->
                            val url = Uri.parse(web.url.orEmpty())
                            SchoolPlayerUi.isCanvasCoursePage(url, course.course_id) && web.progress == 100 && web.isShown
                        }
                        if (view == null) ready.complete(false)
                        else view.evaluateJavascript(
                            "document.readyState === 'complete' && !!document.getElementById('content') && !document.querySelector('input[type=password]')",
                        ) { value -> ready.complete(value == "true") }
                    }
                    if (ready.await()) break
                    delay(200)
                }
            }
            val back = awaitNode { it.contentDescription?.toString() == "과제 상세로 돌아가기" }
            assertTrue(back.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitNode { it.text?.toString()?.normalizedText()?.contains(body.take(20)) == true }
            scenario.onActivity { activity ->
                assertFalse(schoolPlayers(activity.findViewById(android.R.id.content)).any { it.isShown })
            }
            android.util.Log.i("KnuAssignmentDetailTest", "Native details and submission WebView verified.")
        }
    }

    @Test fun liveTeamAssignmentShowsThePublishedDescriptionWhileLocked() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCanvasTeamAssignment") == "true")
        val context = instrumentation.targetContext
        val account = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val course = checkNotNull(account.lms?.courses?.firstOrNull { "데이터베이스설계" in it.course_name.filterNot(Char::isWhitespace) })
        val reader = schoolCanvasReader(context, account.student_id, allowWebViewSession = false)
        val detail = try {
            reader.verify(account.student_id)
            val assignments = reader.courseAssignments(course.course_id).flatMap { it.assignments }
            val assignment = checkNotNull(assignments.firstOrNull { it.title.filterNot(Char::isWhitespace) == "팀구성" })
            reader.courseAssignmentDetail(course.course_id, assignment.id)
        } finally { reader.close() }
        assertTrue("Canvas reports the assignment as locked", detail.locked)
        val body = detail.descriptionHtml.readableText()
        assertTrue("Canvas returned a readable description for the locked assignment", body.isNotBlank())
        assertNull(detail.action)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewModel: PickViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[PickViewModel::class.java] }
            withTimeout(15_000) {
                viewModel.controller.state.first { it.authenticated && it.courses.any { item -> item.course_id == course.course_id } }
            }
            scenario.onActivity {
                viewModel.controller.openLms(LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, detail.assignment.id))
            }
            awaitNode { it.text?.toString() == "이 과제는 현재 제출할 수 없어요." }
            awaitNode { it.text?.toString()?.normalizedText()?.contains(body.take(20)) == true }
            scenario.onActivity { activity ->
                assertFalse(schoolPlayers(activity.findViewById(android.R.id.content)).any { it.isShown })
            }
        }
    }

    @Test fun liveTermProjectShowsItsCanvasImageAndResolvesItsFileDownload() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCanvasAssignmentMedia") == "true")
        val context = instrumentation.targetContext
        val account = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val course = checkNotNull(account.lms?.courses?.firstOrNull { "데이터베이스설계" in it.course_name.filterNot(Char::isWhitespace) })
        val reader = schoolCanvasReader(context, account.student_id, allowWebViewSession = false)
        val (detail, submittedDownload) = try {
            reader.verify(account.student_id)
            val target = checkNotNull(reader.courseAssignments(course.course_id).flatMap { it.assignments }
                .firstOrNull {
                    val title = it.title.filterNot(Char::isWhitespace)
                    "최종제출" in title && "텀프로젝트" in title
                }) { "Term project not found in the course" }
            val detail = reader.courseAssignmentDetail(course.course_id, target.id)
            val baseUrl = URI(detail.assignment.url)
            val html = Html.fromHtml(detail.descriptionHtml, Html.FROM_HTML_MODE_COMPACT)
            val image = html.getSpans(0, html.length, ImageSpan::class.java).single()
            val bytes = reader.courseAssignmentImage(course.course_id, baseUrl.resolve(image.source).toString())
            assertTrue(bytes.isNotEmpty())
            val link = html.getSpans(0, html.length, URLSpan::class.java).single()
            val file = reader.courseAssignmentAttachment(course.course_id, baseUrl.resolve(link.url).toString())
            assertTrue(file.name.isNotBlank())
            val download = checkNotNull(reader.inboxAttachmentDownloadUrl(file))
            assertTrue(LmsAttachmentDownload.isInboxStorage(download))
            val submitted = detail.submittedFiles.single()
            assertTrue(submitted.name.isNotBlank())
            assertFalse(file.canvasId == submitted.canvasId)
            val submittedDownload = checkNotNull(reader.inboxAttachmentDownloadUrl(submitted))
            assertTrue(LmsAttachmentDownload.isInboxStorage(submittedDownload))
            detail to submittedDownload
        } finally { reader.close() }
        val submitted = detail.submittedFiles.single()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewModel: PickViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[PickViewModel::class.java] }
            withTimeout(15_000) {
                viewModel.controller.state.first { it.authenticated && it.courses.any { item -> item.course_id == course.course_id } }
            }
            scenario.onActivity {
                viewModel.controller.openLms(LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, detail.assignment.id))
            }
            awaitNode { it.text?.toString() == detail.assignment.title }
            awaitNode { it.text?.toString() == "이 과제는 현재 제출할 수 없어요." }
            awaitNode(scrollForward = true) { it.contentDescription?.toString() == "과제 본문 사진" }
            awaitNode(scrollForward = true) { it.text?.toString() == "내가 제출한 파일" }
            val downloadFile = awaitNode(scrollForward = true) { it.contentDescription?.toString() == "${submitted.name} 다운로드" }
            assertTrue(downloadFile.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitNode { it.text?.toString() == "첨부파일을 다운로드할까요?" }
            val confirm = awaitNode { it.text?.toString() == "다운로드" }
            val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
            val before = downloadStatuses(manager, submittedDownload).keys
            try {
                assertTrue(generateSequence(confirm) { it.parent }.first { it.isClickable }
                    .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                val saved = withTimeout(45_000) {
                    var completed: Long? = null
                    while (completed == null) {
                        val added = downloadStatuses(manager, submittedDownload).filterKeys { it !in before }
                        assertFalse(DownloadManager.STATUS_FAILED in added.values)
                        completed = added.entries.firstOrNull { it.value == DownloadManager.STATUS_SUCCESSFUL }?.key
                        if (completed == null) delay(250)
                    }
                    completed
                }
                ParcelFileDescriptor.AutoCloseInputStream(manager.openDownloadedFile(saved)).use {
                    assertTrue("The Android download contains the submitted file", it.read() >= 0)
                }
            } finally {
                val added = downloadStatuses(manager, submittedDownload).keys - before
                if (added.isNotEmpty()) manager.remove(*added.toLongArray())
            }
            suspend fun openSubmittedFile() {
                val label = awaitNode {
                    it.contentDescription?.toString() == "${submitted.name} 열기" &&
                        generateSequence(it) { node -> node.parent }.any { node -> node.isClickable && node.isEnabled }
                }
                val button = generateSequence(label) { it.parent }.first { it.isClickable && it.isEnabled }
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            if (submitted.isZip) {
                openSubmittedFile()
                awaitNode { it.text?.toString() == "ZIP 파일 목록" }
                val close = awaitNode { it.text?.toString() == "닫기" }
                assertTrue(generateSequence(close) { it.parent }.first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            } else {
                val delivered = CompletableDeferred<Uri>()
                val viewer = object : Instrumentation.ActivityMonitor() {
                    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                        val uri = intent.data ?: return null
                        if (intent.action != Intent.ACTION_VIEW || uri.authority != "${context.packageName}.lms-attachments") {
                            return null
                        }
                        delivered.complete(uri)
                        return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
                    }
                }
                instrumentation.addMonitor(viewer)
                try {
                    openSubmittedFile()
                    val uri = withTimeout(25_000) { delivered.await() }
                    try {
                        checkNotNull(context.contentResolver.openInputStream(uri)).use { assertTrue(it.read() >= 0) }
                    } finally {
                        context.contentResolver.delete(uri, null, null)
                    }
                } finally {
                    instrumentation.removeMonitor(viewer)
                }
            }
            awaitNode(scrollForward = true) { it.text?.toString() == "제출 코멘트" }
            scenario.onActivity { activity ->
                assertFalse(schoolPlayers(activity.findViewById(android.R.id.content)).any { it.isShown })
            }
        }
    }

    private fun downloadStatuses(manager: DownloadManager, expected: URI): Map<Long, Int> =
        manager.query(DownloadManager.Query()).use { cursor ->
            val uriColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)
            val idColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val statusColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            buildMap {
                while (cursor.moveToNext()) {
                    val source = Uri.parse(cursor.getString(uriColumn).orEmpty())
                    if (source.host == expected.host && source.path == expected.path) {
                        put(cursor.getLong(idColumn), cursor.getInt(statusColumn))
                    }
                }
            }
        }

    @Test fun liveSubmittedCommentShowsAuthorTimeAndReplyField() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val courseId = arguments.getString("canvasFeedbackCourse")?.toIntOrNull()
        val assignmentId = arguments.getString("canvasFeedbackAssignment")?.toLongOrNull()
        assumeTrue(courseId != null && assignmentId != null)
        val course = requireNotNull(courseId)
        val assignment = requireNotNull(assignmentId)
        val context = instrumentation.targetContext
        val account = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val reader = schoolCanvasReader(context, account.student_id, allowWebViewSession = false)
        val comment = try {
            reader.verify(account.student_id)
            reader.courseAssignmentComments(course, assignment).first { it.isMine && it.postedAt != null }
        } finally { reader.close() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: PickViewModel
            scenario.onActivity { model = ViewModelProvider(it)[PickViewModel::class.java] }
            withTimeout(15_000) { model.controller.state.first { it.authenticated && it.courses.any { item -> item.course_id == course } } }
            scenario.onActivity {
                model.controller.openLms(LmsCourseItemTarget(course, LmsCourseItemKind.Assignment, assignment))
            }
            awaitNode(scrollForward = true) { it.text?.toString() == "제출 코멘트" }
            awaitNode(scrollForward = true) { it.text?.toString() == comment.postedAt }
            awaitNode { it.text?.toString() == "나" }
            awaitNode(scrollForward = true) { it.text?.toString() == comment.text }
            awaitNode(scrollForward = true) { it.text?.toString() == "코멘트 작성" }
            val send = awaitNode(scrollForward = true) { it.text?.toString() == "코멘트 보내기" }
            assertFalse(generateSequence(send) { it.parent }.any { it.isClickable && it.isEnabled })
        }
    }

    private fun String.normalizedText() = replace(Regex("[\\s\\u00a0]+"), " ").trim()
    private fun String.readableText() = Html.fromHtml(this, Html.FROM_HTML_MODE_COMPACT).toString().normalizedText()

    private suspend fun awaitNode(
        scrollForward: Boolean = false, matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo = withTimeout(30_000) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var found: AccessibilityNodeInfo? = null
        while (found == null) {
            val visible = automation.rootInActiveWindow?.let { nodes(it).filter(AccessibilityNodeInfo::isVisibleToUser).toList() }.orEmpty()
            found = visible.firstOrNull(matches)
            if (found == null) {
                if (scrollForward && visible.none {
                    it.contentDescription?.toString() in listOf("과제 사진 불러오는 중", "제출 코멘트 불러오는 중")
                }) {
                    visible.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
                delay(if (scrollForward) 350 else 150)
            }
        }
        found
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (index in 0 until root.childCount) root.getChild(index)?.let { yieldAll(nodes(it)) }
    }

    private fun webViews(view: View): Sequence<WebView> = when (view) {
        is WebView -> sequenceOf(view)
        is ViewGroup -> (0 until view.childCount).asSequence().flatMap { webViews(view.getChildAt(it)) }
        else -> emptySequence()
    }

    private fun schoolPlayers(view: View): Sequence<SchoolLmsPlayerView> = when (view) {
        is SchoolLmsPlayerView -> sequenceOf(view)
        is ViewGroup -> (0 until view.childCount).asSequence().flatMap { schoolPlayers(view.getChildAt(it)) }
        else -> emptySequence()
    }

    @Test fun closingSeparateLmsActivityRefreshesTheOpenedCourse() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSchoolPortal") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val opened = CompletableDeferred<LmsPlayerActivity>()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is LmsPlayerActivity && stage == Stage.RESUMED) opened.complete(activity)
        }
        instrumentation.runOnMainSync { monitor.addLifecycleCallback(callback) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var viewModel: PickViewModel
                scenario.onActivity { viewModel = ViewModelProvider(it)[PickViewModel::class.java] }
                val state = viewModel.controller.state
                val account = withTimeout(15_000) { state.first { it.authenticated && it.courses.isNotEmpty() } }
                val courseId = account.courses.first().course_id
                val target = LmsRefreshTarget.Weekly(courseId)
                assertFalse(target in account.lmsRefreshStages)
                withTimeout(20_000) {
                    val returned = async(start = CoroutineStart.UNDISPATCHED) { state.first { target in it.lmsRefreshStages } }
                    scenario.onActivity {
                        it.openLmsPage(LmsPageRequest(courseId, "https://knulms.kongju.ac.kr/courses/$courseId", "학교 강의실"))
                    }
                    val lms = opened.await()
                    instrumentation.runOnMainSync { lms.finish() }
                    returned.await()
                    scenario.onActivity { assertEquals(Stage.RESUMED, monitor.getLifecycleStageOf(it)) }
                }
            }
        } finally {
            instrumentation.runOnMainSync { monitor.removeLifecycleCallback(callback) }
        }
    }
}
