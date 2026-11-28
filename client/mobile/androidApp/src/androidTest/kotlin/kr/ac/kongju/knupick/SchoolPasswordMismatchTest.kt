package kr.ac.kongju.knupick

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SchoolPasswordMismatchTest {
    @Test fun recognisesTheSchoolLoginAlertWithoutConfusingTimeoutOrUntrustedOrigins() {
        val alert = "비밀번호가 일치하지 않습니다.\n확인부탁드립니다.(오류횟수 : 1회)"
        assertTrue(isSchoolPasswordMismatch("https://portal.kongju.ac.kr/index.jsp", alert))
        assertTrue(isSchoolPasswordMismatch("https://login.kongju.ac.kr/sso", alert))
        assertTrue(isSchoolPasswordMismatch("https://kncu.kongju.ac.kr/xn-sso/gw-cb.php", alert))
        assertFalse(isSchoolPasswordMismatch("https://portal.kongju.ac.kr/index.jsp", "로그인 세션이 만료되었습니다."))
        assertFalse(isSchoolPasswordMismatch("https://knuis-s.kongju.ac.kr/index.jsp", alert))
        assertFalse(isSchoolPasswordMismatch("http://portal.kongju.ac.kr/index.jsp", alert))
        assertFalse(isSchoolPasswordMismatch("https://portal.kongju.ac.kr.example.org/index.jsp", alert))
    }

    @Test fun theAppOffersAnAccountAndMaskedPasswordAfterARejection() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("schoolReconnectUi") == "true")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val serviceInfo = automation.serviceInfo
        serviceInfo.flags = serviceInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var owner: String
            scenario.onActivity { activity ->
                val controller = ViewModelProvider(activity)[PickViewModel::class.java].controller
                owner = requireNotNull(controller.state.value.profile?.student_id) { "A signed-in account is required." }
                controller.schoolPasswordRejected(controller.serverUrl, owner)
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var title = false
            var idField = false
            var passwordField = false
            while (!(title && idField && passwordField) && SystemClock.uptimeMillis() < deadline) {
                val nodes = automation.windows.flatMap { nodesOf(it.root).toList() }
                title = nodes.any { it.text?.toString() == "학교 계정 다시 로그인" }
                idField = nodes.any { it.isEditable && it.text?.toString() == owner }
                passwordField = nodes.any { it.isEditable && it.isPassword }
                if (!(title && idField && passwordField)) SystemClock.sleep(150)
            }
            assertTrue("Reconnect fields were missing (title=$title, ID=$idField, password=$passwordField).",
                title && idField && passwordField)
        }
    }

    private fun nodesOf(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        node ?: return@sequence
        yield(node)
        for (child in 0 until node.childCount) yieldAll(nodesOf(node.getChild(child)))
    }
}
