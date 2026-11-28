package kr.ac.kongju.knupick

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.ac.kongju.knupick.data.LmsPageRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LmsActivityResultDeviceTest {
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
