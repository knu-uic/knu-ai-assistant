package kr.ac.kongju.knupick

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.ac.kongju.knupick.data.DevicePortalCodec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.parseGrades
import kr.ac.kongju.knupick.data.courseGradesFor
import org.json.JSONArray

/** Optional live audits. Counts by default; grouping diagnostics explicitly opt in to schemas/keys. */
@RunWith(AndroidJUnit4::class)
class CurrentAcademicSnapshotTest {
    /** Optional on-device join audit. Reports schemas/group keys, never course names or grades. */
    @Test fun savedGradeGroupsResolveCourses() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cached = AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl)
        assumeNotNull(cached)
        val data = cached!!
        val cumulative = parseGrades(data.cumulative_grades)
        val course = cumulative.firstOrNull { "과목명" in it.columns }
        assertNotNull("A saved course grid is required for this live audit", course)
        val courses = course!!
        val diagnostics = JSONObject().put("course_rows", courses.rows.size)
            .put("course_columns", JSONArray(courses.columns))
        val details = InstrumentationRegistry.getArguments().getString("grade_join_diagnostics") == "true"
        if (details) {
            val keys = JSONObject()
            for (name in listOf("년도", "연도", "학기", "이수구분")) {
                val index = courses.columns.indexOf(name)
                if (index >= 0) keys.put(name, JSONArray(courses.rows.mapNotNull { it.getOrNull(index) }.distinct()))
            }
            diagnostics.put("course_group_keys", keys)
        }
        val groups = JSONArray()
        var matched = 0
        var total = 0
        for (grid in parseGrades(data.grade_distribution) + cumulative.filter { "과목명" !in it.columns }) {
            val counts = JSONArray()
            for (row in grid.rows) {
                val count = courses.courseGradesFor(grid, row).rows.size
                if (count > 0) matched++
                total++
                val result = JSONObject().put("course_count", count)
                if (details) for (name in listOf("년도", "연도", "학기", "이수구분")) {
                    val index = grid.columns.indexOf(name)
                    if (index >= 0) result.put(name, row.getOrNull(index))
                }
                counts.put(result)
            }
            groups.put(JSONObject().put("columns", JSONArray(grid.columns)).put("rows", counts))
        }
        diagnostics.put("groups", groups).put("matched_groups", matched).put("total_groups", total)
        instrumentation.sendStatus(0, Bundle().apply { putString("knu_grade_join_metrics", diagnostics.toString()) })
        assertTrue("Saved semester/category groups must link to course records", matched > 0)
        if (InstrumentationRegistry.getArguments().getString("require_all_grade_links") == "true") {
            assertEquals("Every group in the supplied snapshot must resolve its course records", total, matched)
        }
    }

    @Test fun savedSnapshotHasConsistentTablesAndExplicitPartialFailures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val cached = AndroidAcademicStore(context).read(server)
        assumeNotNull(cached)
        val data = cached!!
        InstrumentationRegistry.getArguments().getString("synced_after")?.toLong()?.let { minimum ->
            assertTrue("The current run must have written a new snapshot", data.synced_at >= minimum)
        }
        assertTrue(data.student_id.matches(Regex("[0-9]{5,20}")))
        assertTrue(data.name.isNotBlank() && data.major.isNotBlank())
        val value = JSONObject(DevicePortalCodec.encode(data))
        val metrics = JSONObject().put("snapshot_present", true).put("warnings", data.warnings.size).put("synced_at", data.synced_at)
        val timetable = value.optJSONArray("timetable")
        if (timetable != null) {
            val rows = timetable.getJSONObject(0).getJSONArray("rows")
            assertTrue(rows.length() > 0)
            metrics.put("timetable_rows", rows.length() - 1)
        }
        for (key in listOf("grade_distribution", "cumulative_grades")) {
            val grades = value.optJSONObject(key) ?: continue
            val grids = grades.getJSONObject("grids")
            val counts = JSONObject()
            for (id in grids.keys()) {
                val grid = grids.getJSONObject(id)
                val width = grid.getJSONArray("columns").length()
                val rows = grid.getJSONArray("rows")
                for (i in 0 until rows.length()) assertEquals(width, rows.getJSONArray(i).length())
                counts.put(id, rows.length())
            }
            metrics.put(key, counts)
        }
        fun leaves(node: JSONObject): Int {
            if (node.has("기준") && node.has("취득")) return 1
            var count = 0
            for (key in node.keys()) node.optJSONObject(key)?.let { count += leaves(it) }
            return count
        }
        value.optJSONObject("graduation_credits")?.let { metrics.put("credit_categories", leaves(it)) }
        data.lms?.let { lms ->
            assertEquals(lms.tasks.size, lms.tasks.map { it.id }.toSet().size)
            assertTrue(lms.tasks.all { it.external_id?.isNotBlank() == true })
            metrics.put("lms_courses", lms.courses.size).put("lms_tasks", lms.tasks.size)
            metrics.put("lms_task_types", JSONObject(lms.tasks.groupingBy { it.task_type }.eachCount()))
        }
        val complete = listOf("timetable", "grade_distribution", "cumulative_grades", "graduation_credits")
            .all { value.has(it) && !value.isNull(it) }
        metrics.put("all_sections_present", complete)
        if (!complete) assertTrue("Missing sections must be reported to the student", data.warnings.isNotEmpty())
        instrumentation.sendStatus(0, Bundle().apply { putString("knu_portal_metrics", metrics.toString()) })
        if (InstrumentationRegistry.getArguments().getString("verify_server") == "true") runBlocking {
            val store = AndroidSessionStore(context)
            HttpClient(OkHttp) {
                followRedirects = false
                install(HttpTimeout) { requestTimeoutMillis = 15000 }
            }.use { client ->
                val response = client.put("${store.serverUrl}/api/me/portal/device-data") {
                    bearerAuth(store.token!!); contentType(ContentType.Application.Json)
                    setBody(DevicePortalCodec.encodeForServer(data))
                }
                val diagnostics = JSONObject().put("status", response.status.value)
                val body = runCatching { JSONObject(response.bodyAsText()) }.getOrNull()
                body?.optJSONArray("detail")?.let { errors ->
                    val safeErrors = org.json.JSONArray()
                    for (i in 0 until errors.length()) {
                        val error = errors.getJSONObject(i)
                        safeErrors.put(JSONObject().put("location", error.optJSONArray("loc")).put("type", error.optString("type")))
                    }
                    diagnostics.put("validation", safeErrors)
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("knu_server_metrics", diagnostics.toString()) })
                assertEquals("Server must accept the normalized mobile snapshot", 200, response.status.value)
                val api = KnuApi(client, store)
                data.lms?.let { lms ->
                    assertEquals(lms.courses.map { it.course_id }.toSet(), api.courses().courses.map { it.course_id }.toSet())
                    assertEquals(lms.tasks.groupingBy { it.task_type }.eachCount(), api.tasks().tasks.groupingBy { it.task_type }.eachCount())
                }
            }
        }
    }
}
