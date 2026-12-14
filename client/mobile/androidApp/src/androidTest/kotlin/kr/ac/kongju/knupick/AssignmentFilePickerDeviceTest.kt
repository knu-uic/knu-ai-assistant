package kr.ac.kongju.knupick

import android.graphics.Rect
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.resume

@RunWith(AndroidJUnit4::class)
class AssignmentFilePickerDeviceTest {
    @Test fun theSchoolAssignmentPageOffersGalleryAndFiles() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val course = args.getString("assignmentPickerCourse")?.toIntOrNull()
        val assignment = args.getString("assignmentPickerItem")?.toLongOrNull()
        assumeTrue(course != null && assignment != null)
        val path = "/courses/$course/assignments/$assignment"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val intent = Intent(instrumentation.targetContext, LmsPlayerActivity::class.java)
            .putExtra(LmsPlayerActivity.COURSE_ID, requireNotNull(course))
            .putExtra(LmsPlayerActivity.PAGE_URL, "https://knulms.kongju.ac.kr$path")
        ActivityScenario.launch<LmsPlayerActivity>(intent).use { scenario ->
            var viewer: WebView? = null
            withTimeout(45_000L) {
                while (viewer == null) {
                    scenario.onActivity { activity ->
                        viewer = views(activity.window.decorView).filterIsInstance<WebView>().firstOrNull {
                            it.isShown && it.progress == 100 && Uri.parse(it.url.orEmpty()).path == path
                        }
                    }
                    if (viewer == null) delay(250)
                }
            }
            val web = requireNotNull(viewer)
            suspend fun runScript(script: String) = suspendCancellableCoroutine<String> { result ->
                instrumentation.runOnMainSync {
                    web.evaluateJavascript(script) { if (result.isActive) result.resume(it.orEmpty()) }
                }
            }
            // Open the assignment editor and dismiss each picker without attaching anything.
            withTimeout(25_000L) {
                while (runScript("""
                    (() => {
                        const inputs = [...document.querySelectorAll('input[type=file]')];
                        const visible = inputs.find(input => !input.disabled && input.getClientRects().length);
                        if (visible) {
                            const trigger = document.createElement('button');
                            trigger.id = 'knu-picker-test';
                            trigger.type = 'button';
                            trigger.textContent = 'KNU picker test';
                            trigger.style.cssText = 'position:fixed;top:24px;left:20px;z-index:2147483647;width:210px;height:64px';
                            trigger.onclick = () => visible.click();
                            document.body.appendChild(trigger);
                            return true;
                        }
                        const start = [...document.querySelectorAll('button,[role=button]')].find(button =>
                            button.getClientRects().length && /과제\s*제출\s*시작|Start Assignment/.test(button.innerText));
                        if (start && !window.__knuPickerTestStarted) { window.__knuPickerTestStarted = true; start.click(); }
                        return false;
                    })()
                """.trimIndent()) != "true") delay(300)
            }
            suspend fun bounds(label: String) = withTimeout(12_000L) {
                val bounds = Rect()
                while (bounds.isEmpty) {
                    automation.rootInActiveWindow?.let { root ->
                        nodes(root).firstOrNull { node ->
                            node.isVisibleToUser &&
                                (node.text?.toString() == label || node.contentDescription?.toString() == label)
                        }?.getBoundsInScreen(bounds)
                    }
                    if (bounds.isEmpty) delay(200)
                }
                bounds
            }

            suspend fun tap(label: String) {
                val bounds = bounds(label)
                val x = bounds.centerX().toFloat()
                val y = bounds.centerY().toFloat()
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, x, y, 0)
                    try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
            }

            suspend fun waitForPicker(vararg packages: String) = withTimeout(12_000L) {
                while (true) {
                    val current = automation.rootInActiveWindow?.packageName?.toString().orEmpty()
                    if (packages.any { current.contains(it, ignoreCase = true) }) break
                    delay(200)
                }
            }

            tap("KNU picker test")
            bounds("갤러리")
            bounds("파일")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

            tap("KNU picker test")
            tap("갤러리")
            waitForPicker("photopicker", "providers.media", "documentsui")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

            tap("KNU picker test")
            tap("파일")
            waitForPicker("documentsui")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        }
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
    }
}
