package kr.ac.kongju.knupick

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatAssignmentDeviceTest {
    @Test fun aLiveChatAssignmentLinkOpensTheMatchingInlineLmsPage() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveChatAssignment") == "true")
        val reuseAnswer = InstrumentationRegistry.getArguments().getString("reuseChatAssignmentAnswer") == "true"
        val expectBrokenLinks = InstrumentationRegistry.getArguments().getString("expectSavedNestedAssignment") == "true"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: PickViewModel
            scenario.onActivity { model = ViewModelProvider(it)[PickViewModel::class.java] }
            val controller = model.controller
            val state = controller.state
            val ready = withTimeout(35_000) { state.first { it.authenticated && it.knuServerConnected && !it.busy } }
            assertTrue("The signed-in student must have LMS courses.", ready.courses.isNotEmpty())
            withTimeout(10_000) {
                while (!automation.clickText("AI 열기")) delay(200)
            }
            if (!reuseAnswer) {
                scenario.onActivity {
                    controller.clearChat()
                    if (ready.school.available) controller.chatSource("school")
                    controller.ask("현재 할 일 목록에 있는 LMS 과제를 제출 여부와 상관없이 제목과 마감일을 항목별 한 줄로 알려줘.")
                }
            }
            val reply = withTimeout(180_000) {
                state.first { !it.busy && (it.error != null || it.messages.lastOrNull()?.role == "assistant") }
            }
            assertTrue("The real chat request must finish successfully.", reply.error == null)
            val answer = reply.messages.last().content
            val matches = assignmentLink.findAll(answer).toList()
            val nested = matches.filter { answer.startsWith("](knu-task:", it.range.last + 1) }
            if (expectBrokenLinks) assertTrue("The saved reply must contain the original nested-link regression.", nested.isNotEmpty())
            if (!reuseAnswer) assertTrue("The new reply must resolve assignment references.", "knu-task:" !in answer)
            val candidates = if (expectBrokenLinks) nested else matches
            instrumentation.sendStatus(0, Bundle().apply {
                putInt("assignment_links", matches.size)
                putInt("saved_nested_links", nested.size)
                putInt("current_lms_assignments", reply.tasks.count { it.task_type == "assignment" })
            })
            assertTrue("The live answer must contain at least one resolved assignment link.", matches.isNotEmpty())

            val chosen = withTimeoutOrNull(20_000) {
                var selected: MatchResult? = null
                while (selected == null) {
                    selected = candidates.lastOrNull { match ->
                        val label = markdownEscape.replace(match.groupValues[1], "$1")
                        automation.tapAssignmentButton(label)
                    }
                    if (selected == null) delay(250)
                }
                selected
            }
            if (chosen == null) {
                val tree = automation.rootInActiveWindow?.let { nodes(it).toList() }.orEmpty()
                val labels = matches.map { markdownEscape.replace(it.groupValues[1], "$1") }
                instrumentation.sendStatus(0, Bundle().apply {
                    putBoolean("chat_drawer_visible", tree.any { it.contentDescription?.toString() == "AI 닫기" })
                    putInt("matching_button_labels", tree.count { it.contentDescription?.toString() in labels })
                    putInt("matching_text_labels", tree.count { node -> labels.any { node.text?.contains(it) == true } })
                })
            }
            assertNotNull("An assignment button must be visible in the live reply.", chosen)
            val expected = requireNotNull(chosen).groupValues[2]
            withTimeout(45_000) {
                var opened = false
                while (!opened) {
                    scenario.onActivity { activity ->
                        opened = views(activity.window.decorView).filterIsInstance<WebView>().any { browser ->
                            browser.isShown && browser.url?.substringBefore('?')?.trimEnd('/') == expected && browser.progress == 100
                        }
                    }
                    if (!opened) delay(300)
                }
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("assignment_destination", "assignment button opened matching LMS page inline")
            })
        }
    }

    private fun UiAutomation.clickText(label: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return nodes(root).filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
            .any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) || it.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
    }

    private fun UiAutomation.tapAssignmentButton(label: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val labelNode = nodes(root).firstOrNull {
            it.isVisibleToUser && it.contentDescription?.toString() == label
        } ?: return false
        // The button's label can be a virtual child whose bounds are the visible chip.
        val bounds = Rect().also { labelNode.getBoundsInScreen(it) }
        return !bounds.isEmpty && tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }

    private fun UiAutomation.tap(x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, x, y, 0)
        try { return injectInputEvent(down, true) && injectInputEvent(up, true) }
        finally { down.recycle(); up.recycle() }
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (index in 0 until root.childCount) root.getChild(index)?.let { yieldAll(nodes(it)) }
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    private val assignmentLink = Regex(
        """\[((?:\\.|[^\[\]\\\r\n])+)]\((https://knulms\.kongju\.ac\.kr/courses/\d+/assignments/\d+)#knu-pick-assignment\)""",
    )
    private val markdownEscape = Regex("""\\(.)""")
}
