package kr.ac.kongju.knupick

import android.app.DownloadManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.LmsCourseItemKind
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class LmsAttachmentDownloadDeviceTest {
    @Test fun webProgrammingWeekFourteenAttachmentDownloads() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveLmsAttachmentDownload") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = requireNotNull(context.getSystemService(DownloadManager::class.java))
        val attachmentName = "운영체제와 웹 서버.zip"
        val before = downloads(manager, "운영체제와 웹 서버").mapTo(mutableSetOf()) { it.id }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: PickViewModel
            scenario.onActivity { model = ViewModelProvider(it)[PickViewModel::class.java] }
            val state = withTimeout(20_000) {
                model.controller.state.first { it.authenticated && it.courses.any { course -> "웹프로그래밍" in course.course_name } }
            }
            val student = requireNotNull(state.profile?.student_id)
            val enrolled = state.courses.filter { "웹프로그래밍" in it.course_name }
            val client = AndroidPortalClient(context)
            val target = enrolled.firstNotNullOfOrNull { course ->
                client.courseContent(student, course.course_id).modules
                    .firstOrNull { it.title.startsWith("14주") }?.items
                    ?.firstOrNull { it.title == "운영체제와 웹 서버" && !it.locked }?.let {
                        LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Learning, it.id.toLong())
                    }
            }
            scenario.onActivity { model.controller.openLms(requireNotNull(target)) }
            val automation = instrumentation.uiAutomation
            val bounds = withTimeout(30_000) {
                val found = Rect()
                while (found.isEmpty) {
                    automation.rootInActiveWindow?.let { root ->
                        nodes(root).firstOrNull { it.isVisibleToUser && it.text?.toString() == attachmentName }?.getBoundsInScreen(found)
                    }
                    if (found.isEmpty) delay(150)
                }
                found
            }
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val click = MotionEvent.obtain(now, now, action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try { check(automation.injectInputEvent(click, true)) } finally { click.recycle() }
            }
            try {
                val saved = withTimeout(45_000) {
                    var complete: Download? = null
                    while (complete == null) {
                        val added = downloads(manager, "운영체제와 웹 서버").firstOrNull { it.id !in before }
                        if (added != null) {
                            check(added.status != DownloadManager.STATUS_FAILED) { "DownloadManager failure ${added.reason}" }
                            if (added.status == DownloadManager.STATUS_SUCCESSFUL) complete = added
                        }
                        if (complete == null) delay(250)
                    }
                    complete
                }
                val path = requireNotNull(saved.path)
                assertTrue("The saved file keeps its ZIP extension", path.endsWith(".zip"))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    assertTrue("The file is in the public Downloads folder", "/${Environment.DIRECTORY_DOWNLOADS}/" in path)
                }
                val descriptor = manager.openDownloadedFile(saved.id)
                ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(descriptor)).use {
                    assertNotNull("The school returned an actual ZIP archive", it.nextEntry)
                    while (it.nextEntry != null) { /* Reading every entry verifies archive integrity. */ }
                }
            } finally {
                val added = downloads(manager, "운영체제와 웹 서버").map { it.id }.filter { it !in before }
                if (added.isNotEmpty()) manager.remove(*added.toLongArray())
            }
        }
    }

    private data class Download(val id: Long, val status: Int, val reason: Int, val path: String?)

    private fun downloads(manager: DownloadManager, prefix: String): List<Download> =
        manager.query(DownloadManager.Query()).use { cursor ->
            val title = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)
            val id = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val status = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val reason = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
            val localUri = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(title)
                    if (name.startsWith(prefix)) {
                        val path = cursor.getString(localUri)?.let { Uri.parse(it).path }
                        add(Download(cursor.getLong(id), cursor.getInt(status), cursor.getInt(reason), path))
                    }
                }
            }
        }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (index in 0 until root.childCount) root.getChild(index)?.let { yieldAll(nodes(it)) }
    }
}
