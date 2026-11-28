package kr.ac.kongju.knupick

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Opt-in comparison on a phone already signed in to the school. */
@RunWith(AndroidJUnit4::class)
class FirstLoginSyncTimingTest {
    @Test fun comparePortalReuse() {
        val modes = InstrumentationRegistry.getArguments().getString("portal_reuse_runs")
        assumeTrue(!modes.isNullOrBlank())
        val sequence = requireNotNull(modes).split(',')
        require(sequence.size in 2..6 && sequence.all { it in listOf("on", "off", "parallel", "sequential") })
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val store = AndroidAcademicStore(context)
        val student = requireNotNull(store.read(server)) { "Sign in before measuring." }.student_id
        val password = requireNotNull(AndroidSchoolCredentials(context).read(server, student)) { "No verified school login on this device." }
        val benchmarkScope = "benchmark-${UUID.randomUUID()}"

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity {
                activity = it
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            try {
                runBlocking {
                    for ((index, mode) in sequence.withIndex()) withContext(Dispatchers.Main) {
                        val reuse = mode != "off"
                        val client = AndroidPortalClient(activity, reuseAcademicPortal = reuse, parallelInitialSync = mode == "parallel")
                        client.attach(activity)
                        val run = index + 1
                        Log.i("KnuPortalTiming", "run=$run mode=$mode reuse=$reuse event=start")
                        val start = SystemClock.elapsedRealtime()
                        try {
                            withTimeout(165_000) {
                                client.authenticate(student, password) { }
                                val auth = SystemClock.elapsedRealtime()
                                val data = client.synchronizeAll(student, null, onStep = {}) { partial ->
                                    store.write(benchmarkScope, partial)
                                }
                                store.write(benchmarkScope, data)
                                val elapsed = SystemClock.elapsedRealtime() - start
                                assertNotNull("LMS data required", data.lms)
                                assertNotNull("Board data required", data.portal_boards)
                                val result = "run=$run mode=$mode reuse=$reuse event=end auth_ms=${auth - start} total_ms=$elapsed " +
                                    "courses=${data.lms?.courses?.size} tasks=${data.lms?.tasks?.size} " +
                                    "board_courses=${data.portal_boards?.courses?.size} boards_incomplete=${data.portal_boards?.incomplete} " +
                                    "warnings=${data.warnings.size}"
                                Log.i("KnuPortalTiming", result)
                                instrumentation.sendStatus(0, Bundle().apply { putString("knu_portal_timing", result) })
                            }
                        } finally {
                            client.detach(activity)
                        }
                    }
                }
            } finally {
                store.clear(benchmarkScope)
            }
        }
    }
}
