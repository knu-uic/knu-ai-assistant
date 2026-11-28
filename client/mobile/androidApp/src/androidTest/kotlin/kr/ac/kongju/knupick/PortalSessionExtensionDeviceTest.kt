package kr.ac.kongju.knupick

import android.os.Bundle
import android.webkit.WebView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.PortalAcademicSection
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.resume

/** Opt-in check with a signed-in phone and the school's real Webcrea countdown and renewal button. */
@RunWith(AndroidJUnit4::class)
class PortalSessionExtensionDeviceTest {
    @Test fun extendsTheSchoolWarningAndKeepsOpenTabs() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("livePortalExtension") == "true")
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val profile = requireNotNull(AndroidAcademicStore(context).read(server)) { "A saved school account is required" }
        val student = profile.student_id
        val password = AndroidSchoolCredentials(context).read(server, student)

        fun timetable() = AndroidPortalClient.Request(student, password, {}, "portal", profile,
            academicSection = PortalAcademicSection.Timetable)
        fun history() = AndroidPortalClient.Request(student, password, {}, "counseling", null,
            counseling = SchoolCounselingRequest.History("2022-01-01", LocalDate.now(ZoneId.of("Asia/Seoul")).toString()))
        suspend fun currentPortal() = SchoolPortalSessions.use(context, server, timetable()) { session, _ -> requireNotNull(session) }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                withTimeout(120_000) {
                    val table = async { runSchoolBrowser(context, server, timetable()).data?.timetable }
                    val records = async { runSchoolBrowser(context, server, history()).counseling?.history }
                    assertTrue("The timetable tab must be open", table.await() != null)
                    assertTrue("The counseling tab must be open", records.await()?.success == true)
                    val portal = currentPortal()
                    scenario.moveToState(Lifecycle.State.CREATED)

                    val opened = portal.browser.inspect(
                        """
                        const tabs = new Map();
                        const targets = new Set(['WHHSKV0580.html', 'WEESDV0050.html']);
                        function collect(win) {
                            try {
                                for (const frame of win.document.querySelectorAll('iframe,frame')) {
                                    const child = frame.contentWindow;
                                    const path = child.location.pathname.split('/').pop();
                                    if (targets.has(path)) tabs.set(path, child.document);
                                    else collect(child);
                                }
                            } catch (_) {}
                        }
                        collect(window);
                        if (tabs.size !== 2) return {count: tabs.size, triggered: false};
                        window.__knuExtensionTestTabs = tabs;
                        const timeout = WebcreaInfo.SessionTime;
                        const past = new Date(Date.now() - (timeout + 5) * 1000);
                        const pad = value => String(value).padStart(2, '0');
                        WebcreaPack.activeTime = String(past.getFullYear()) +
                            [past.getMonth()+1, past.getDate(), past.getHours(), past.getMinutes(), past.getSeconds()].map(pad).join('');
                        WebcreaPack.EndSessionCheck();
                        return {count: tabs.size, timeout, triggered: Webcrea.bEndSession &&
                            !!document.getElementById('_my_endsessionFrame')};
                        """.trimIndent(),
                    )
                    assertEquals(2, opened.optInt("count"))
                    assertTrue("Webcrea did not create its own logout warning", opened.optBoolean("triggered"))

                    val result = withTimeout(15_000) {
                        var state: JSONObject
                        do {
                            state = portal.browser.inspect(
                                """
                                const extension = window.__knuPickSessionExtension;
                                const kept = new Set();
                                const tabs = window.__knuExtensionTestTabs;
                                function collect(win) {
                                    try {
                                        for (const frame of win.document.querySelectorAll('iframe,frame')) {
                                            const child = frame.contentWindow;
                                            const path = child.location.pathname.split('/').pop();
                                            if (tabs.get(path) === child.document) kept.add(path);
                                            else collect(child);
                                        }
                                    } catch (_) {}
                                }
                                collect(window);
                                return {attempts: extension?.attempts, last: extension?.last, kept: kept.size,
                                    warning: !!document.getElementById('_my_endsessionFrame')};
                                """.trimIndent(),
                            )
                            if (state.optJSONObject("last") == null) delay(250)
                        } while (state.optJSONObject("last") == null)
                        state
                    }
                    val timer = result.getJSONObject("last")
                    assertEquals(1, result.optInt("attempts"))
                    assertTrue(timer.optInt("before") in 1..60)
                    assertTrue(timer.optInt("after") >= opened.optInt("timeout") - 5)
                    assertEquals(2, result.optInt("kept"))
                    assertFalse(result.optBoolean("warning"))
                    assertSame(portal, currentPortal())
                    assertTrue(runSchoolBrowser(context, server, timetable()).data?.timetable != null)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("portal_extension", "before=${timer.getInt("before")}s after=${timer.getInt("after")}s same_documents=2")
                    })
                }
            } finally {
                if (scenario.state == Lifecycle.State.CREATED) scenario.moveToState(Lifecycle.State.RESUMED)
            }
        }
    }

    private suspend fun WebView.inspect(script: String): JSONObject = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            evaluateJavascript("JSON.stringify((() => { $script })())") { value ->
                if (continuation.isActive) {
                    val decoded = JSONTokener(value ?: "null").nextValue() as? String
                    continuation.resume(if (decoded == null) JSONObject() else JSONObject(decoded))
                }
            }
        }
    }
}
