package kr.ac.kongju.knupick

import android.content.ContentResolver
import android.net.Uri
import android.webkit.CookieManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.Headers
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.*
import kr.ac.kongju.knupick.data.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

internal class LmsSessionExpired : Exception("LMS 로그인이 만료되었습니다. 앱에서 LMS를 다시 동기화해주세요.")
internal class LmsFetchFailed(val status: Int) : Exception("LMS 조회 실패 ($status)")
internal class CanvasSubmissionUnconfirmed : Exception()

private val assignmentDateTime = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm").withZone(ZoneId.of("Asia/Seoul"))

internal data class LmsAlert(
    val key: String,
    val title: String,
    val type: LmsAlertType,
    val courseName: String? = null,
    val target: LmsCourseItemTarget? = null,
    val schoolUrl: String? = null,
    val conversationId: Long? = null,
) {
    val opensInbox: Boolean get() = type in listOf(
        LmsAlertType.Message, LmsAlertType.ConversationAdded, LmsAlertType.ConversationCreated,
    )
}

internal data class CourseAlertEntry(val alert: LmsAlert, val revision: String = "")

internal fun assignmentDeadlines(course: LmsCourse, groups: List<LmsAssignmentGroup>): List<CourseAlertEntry> =
    groups.flatMap { group -> group.assignments.map { item ->
        CourseAlertEntry(
            LmsAlert("${course.course_id}:${item.id}", item.title, LmsAlertType.DueDateChange, course.course_name,
                LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, item.id)),
            item.dueAtMillis?.toString() ?: item.dueAt ?: "-",
        )
    } }

internal fun schoolLmsHttpClient(
    timing: WeeklyLmsTiming? = null, retryConnection: Boolean = true,
): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    install(HttpTimeout) { requestTimeoutMillis = 25000; connectTimeoutMillis = 10000; socketTimeoutMillis = 25000 }
    engine { config {
        retryOnConnectionFailure(retryConnection)
        if (timing != null) eventListenerFactory(timing)
    } }
}

/** Activity-free Canvas requests with the student's token or existing school session. */
internal class AndroidLmsReader(
    private val client: HttpClient = schoolLmsHttpClient(),
    private val readCache: AndroidCanvasReadCache? = null,
    private var canvasToken: String? = null,
    private val onCanvasTokenRejected: () -> Unit = {},
    private val learningXStore: LearningXCredentialStore? = null,
    private val weeklyTiming: WeeklyLmsTiming? = null,
    private val allowWebViewSession: Boolean = true,
    private val isolateSchoolCookies: Boolean = false,
    private val sessionCookie: suspend (String) -> String? = { url ->
        withContext(Dispatchers.Main) { CookieManager.getInstance().getCookie(url) }
    },
) {
    private val base = URI("https://knulms.kongju.ac.kr")
    private var canvasUserId: Long? = null
    private var canvasUserName: String? = null
    private var useReadCache = false
    private val json = Json { ignoreUnknownKeys = true }
    private val learningXSessions = ConcurrentHashMap<Int, LearningXCredential>()
    private val learningXLaunchLocks = ConcurrentHashMap<Int, Mutex>()
    val hasCanvasToken: Boolean get() = canvasToken != null
    fun close() = client.close()

    private var verifiedCookie: String? = null

    private suspend fun schoolCookie(url: String): String {
        if (!allowWebViewSession) throw LmsSessionExpired()
        return verifiedCookie ?: sessionCookie(url)?.takeIf { it.isNotBlank() }?.also { cookie ->
            if (isolateSchoolCookies) verifiedCookie = cookie
        } ?: throw LmsSessionExpired()
    }

    private fun target(path: String, apiPrefix: String = "/api/v1/"): URI = base.resolve(path).normalize().also {
        require(it.scheme == "https" && it.host == base.host && it.port in listOf(-1, 443) &&
            it.rawUserInfo == null && it.fragment == null && it.path.startsWith(apiPrefix))
    }
    private suspend fun get(
        path: String, forbiddenAsExpired: Boolean = true, cacheable: Boolean = false,
    ): Pair<JsonElement, String?> {
        val url = target(path).toString()
        val bearer = canvasToken
        val cookie = if (bearer == null) schoolCookie(url) else null
        val cache = readCache?.takeIf { useReadCache && cacheable }
        val cached = cache?.read(url)
        val response = client.get(url) {
            cookie?.let { header(HttpHeaders.Cookie, it) }
            header(HttpHeaders.Accept, "application/json")
            header(HttpHeaders.Referrer, "$base/")
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            cached?.let { header(HttpHeaders.IfNoneMatch, it.etag) }
        }
        if (response.status.value in listOf(301, 302, 303, 307, 308, 401) ||
            (forbiddenAsExpired && response.status.value == 403)) {
            if (bearer != null && path == "/api/v1/users/self/profile") {
                rejectCanvasToken()
                return get(path, forbiddenAsExpired, cacheable)
            }
            throw LmsSessionExpired()
        }
        val unchanged = response.status.value == 304 && cached != null
        if (!response.status.isSuccess() && !unchanged) throw LmsFetchFailed(response.status.value)
        response.headers.getAll(HttpHeaders.SetCookie)?.takeIf { bearer == null && !isolateSchoolCookies }?.let { cookies ->
            withContext(Dispatchers.Main) { cookies.forEach { CookieManager.getInstance().setCookie(url, it) } }
        }
        val link = response.headers[HttpHeaders.Link]
        if (unchanged) {
            val entry = checkNotNull(cached)
            return entry.data to (link ?: entry.link)
        }
        val body = response.bodyAsText().replaceFirst(Regex("^while\\s*\\(\\s*1\\s*\\)\\s*;\\s*"), "")
        // A login HTML page must not be treated as an empty successful LMS snapshot.
        if (body.trimStart().startsWith("<")) throw LmsSessionExpired()
        val data = json.parseToJsonElement(body)
        val noStore = response.headers.getAll(HttpHeaders.CacheControl).orEmpty().any { value ->
            value.split(',').any { it.trim().equals("no-store", ignoreCase = true) }
        }
        if (cache != null) {
            val etag = response.headers[HttpHeaders.ETag]?.takeIf { !noStore && it.isNotBlank() }
            cache.write(url, etag?.let { AndroidCanvasReadCache.Entry(it, data, link) })
        }
        return data to link
    }

    private fun rejectCanvasToken() {
        canvasToken = null
        learningXSessions.clear()
        onCanvasTokenRejected()
    }

    private class LearningXAuthorization(val credential: LearningXCredential, val reused: Boolean)

    private fun discardLearningXCredential(courseId: Int, rejected: LearningXCredential) {
        learningXSessions.computeIfPresent(courseId) { _, stored ->
            stored.takeUnless { it.token == rejected.token }
        }
        learningXStore?.discard(courseId, rejected)
    }

    private suspend fun learningXCredential(
        courseId: Int, rejected: LearningXCredential? = null,
    ): LearningXAuthorization =
        (learningXStore?.launchLock(courseId) ?: learningXLaunchLocks.computeIfAbsent(courseId) { Mutex() }).withLock {
            if (!hasCanvasToken || canvasUserId == null) throw LmsSessionExpired()
            rejected?.let { discardLearningXCredential(courseId, it) }
            val inMemory = learningXSessions[courseId]?.takeIf { it.isReusable() }
            val cached = inMemory ?: learningXStore?.read(courseId)
            cached?.takeIf { it.isReusable() && it.token != rejected?.token }?.let {
                learningXSessions[courseId] = it
                val source = if (inMemory == null) "disk" else "memory"
                weeklyTiming?.mark("learningx_auth", "source=$source lifetime_s=${it.lifetimeSeconds()} remaining_s=${it.remainingSeconds()}")
                return@withLock LearningXAuthorization(it, reused = true)
            }
            val reason = when {
                rejected != null -> "rejected"
                cached == null -> "missing"
                else -> "expiring"
            }
            weeklyTiming?.mark("learningx_issue_start", "reason=$reason")
            val tool = weeklyLearningToolUrl(courseId)?.substringAfterLast('/') ?: throw LmsFetchFailed(404)
            val launch = get("/api/v1/courses/$courseId/external_tools/sessionless_launch?id=$tool").first.jsonObject
            val url = schoolUrl(launch.text("url"))?.let(::URI)
            require(url != null && url.path.startsWith("/courses/$courseId/external_tools/") && url.rawFragment == null) {
                "학교의 LearningX 실행 주소를 확인하지 못했습니다."
            }
            val credential = launchLearningX(client, url)
            learningXSessions[courseId] = credential
            learningXStore?.save(courseId, credential)
            weeklyTiming?.mark("learningx_auth",
                "source=issued lifetime_s=${credential.lifetimeSeconds()} remaining_s=${credential.remainingSeconds()}")
            LearningXAuthorization(credential, reused = false)
        }

    private suspend fun getLearningX(courseId: Int, path: String): JsonElement {
        val url = target(path, "/learningx/api/v1/courses/$courseId/").toString()
        suspend fun fetch(token: String, cookie: String? = null): HttpResponse = client.get(url) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json")
            header(HttpHeaders.Referrer, "$base/learningx/lti/modulebuilder")
            cookie?.let { header(HttpHeaders.Cookie, it) }
        }
        val response = if (hasCanvasToken) {
            fun rejected(response: HttpResponse) = response.status.value in listOf(301, 302, 303, 307, 308, 401) ||
                (response.status.value in listOf(400, 403) && "/modules?" in path) ||
                (response.status.isSuccess() && response.headers[HttpHeaders.ContentType]?.startsWith("text/html", true) == true)
            val authorization = learningXCredential(courseId)
            val first = fetch(authorization.credential.token)
            if (!rejected(first)) {
                first
            } else if (authorization.reused) {
                val refreshed = learningXCredential(courseId, rejected = authorization.credential)
                fetch(refreshed.credential.token).also {
                    if (rejected(it)) discardLearningXCredential(courseId, refreshed.credential)
                }
            } else {
                discardLearningXCredential(courseId, authorization.credential)
                first
            }
        } else {
            val cookie = schoolCookie(url)
            val token = cookie.split(';').firstNotNullOfOrNull { part ->
                part.trim().takeIf { it.startsWith("xn_api_token=") }?.substringAfter('=')?.takeIf { it.isNotBlank() }
            } ?: throw LmsSessionExpired()
            fetch(token, cookie).also { legacy ->
                if (legacy.status.isSuccess()) {
                    legacy.headers.getAll(HttpHeaders.SetCookie)?.let { cookies ->
                        withContext(Dispatchers.Main) { cookies.forEach { CookieManager.getInstance().setCookie(url, it) } }
                    }
                }
            }
        }
        if (response.status.value in listOf(301, 302, 303, 307, 308, 401, 403)) throw LmsSessionExpired()
        if (!response.status.isSuccess()) throw LmsFetchFailed(response.status.value)
        val body = response.bodyAsText().replaceFirst(Regex("^while\\s*\\(\\s*1\\s*\\)\\s*;\\s*"), "")
        if (body.trimStart().startsWith("<")) throw LmsSessionExpired()
        return json.parseToJsonElement(body)
    }
    private suspend fun pages(
        path: String, forbiddenAsExpired: Boolean = true, cacheable: Boolean = true,
        keepPage: (List<JsonObject>) -> Boolean = { true },
    ): List<JsonObject> {
        val values = mutableListOf<JsonObject>()
        var next: String? = path
        repeat(100) {
            val current = next ?: return values
            val (data, link) = get(current, forbiddenAsExpired, cacheable)
            require(data is JsonArray) { "LMS 목록 형식을 확인하지 못했습니다." }
            val page = data.map { it.jsonObject }
            if (!keepPage(page)) return values
            values += page
            require(values.size <= 10000) { "LMS 목록이 너무 큽니다." }
            next = nextLink(link)
        }
        require(next == null) { "LMS 페이지 수가 너무 많습니다." }
        return values
    }
    private fun nextLink(link: String?): String? = link?.let { Regex("<([^>]+)>\\s*;\\s*rel=\"next\"").find(it)?.groupValues?.get(1) }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.listId(key: String): Long =
        requireNotNull(text(key)?.toLongOrNull()?.takeIf { it > 0 }) { "학교 목록의 항목 식별자를 확인하지 못했습니다." }

    private fun JsonObject.listTitle(key: String): String =
        requireNotNull(text(key)?.takeIf { it.isNotBlank() }) { "학교 목록의 항목 제목을 확인하지 못했습니다." }

    private fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.boolean(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun day(value: String?): String? = value?.let {
        runCatching { Instant.parse(it).atOffset(ZoneOffset.UTC).toLocalDate().toString() }.getOrNull()
            ?: it.takeIf { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) }
    }
    private fun timestamp(value: String?): Long? =
        value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    private fun schoolUrl(value: String?): String? = value?.let {
        runCatching { base.resolve(it) }.getOrNull()?.takeIf { uri ->
            uri.scheme == "https" && uri.host == base.host && uri.port in listOf(-1, 443) && uri.rawUserInfo == null
        }?.toString()
    }

    /** Never attach a school session's data to a different KNU student. */
    suspend fun verify(studentId: String) {
        verifiedCookie = null
        useReadCache = false
        canvasUserId = null
        val profile = get("/api/v1/users/self/profile").first.jsonObject
        val identity = listOf("login_id", "sis_user_id", "integration_id").mapNotNull { profile.text(it)?.trim()?.takeIf(String::isNotEmpty) }.firstOrNull()
        if (identity != studentId) {
            if (canvasToken != null) {
                rejectCanvasToken()
            }
            throw LmsSessionExpired()
        }
        canvasUserId = profile.text("id")?.toLongOrNull()?.takeIf { it > 0 }
        canvasUserName = profile.text("name")?.takeIf { it.isNotBlank() }
        useReadCache = readCache?.belongsTo(studentId) == true
    }

    private suspend fun pendingCourseEnrollments(): List<Pair<Long, Int>> {
        val userId = canvasUserId ?: throw LmsSessionExpired()
        return pages("/api/v1/users/self/enrollments?state[]=invited&per_page=100").mapNotNull { entry ->
            val enrollmentId = entry.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val courseId = entry.text("course_id")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            if (entry.text("user_id")?.toLongOrNull() != userId || entry.text("enrollment_state") != "invited") return@mapNotNull null
            enrollmentId to courseId
        }.distinct()
    }

    suspend fun pendingCourseInvitations(): List<LmsCourseInvitation> {
        val enrollments = pendingCourseEnrollments()
        if (enrollments.isEmpty()) return emptyList()
        val courses = pages("/api/v1/courses?enrollment_state=invited_or_pending&per_page=100&include[]=term")
            .mapNotNull(::toCourse).associateBy { it.course_id }
        return enrollments.map { (id, courseId) ->
            LmsCourseInvitation(id, courses[courseId] ?: LmsCourse(courseId, "강의 $courseId"))
        }.sortedBy { it.course.course_name }
    }

    suspend fun respondToCourseInvitation(invitation: LmsCourseInvitation, decision: LmsInvitationDecision) {
        val courseId = invitation.course.course_id
        val enrollmentId = invitation.enrollmentId
        if ((enrollmentId to courseId) !in pendingCourseEnrollments()) {
            throw IllegalArgumentException("이미 응답했거나 만료된 초대입니다. 목록을 다시 확인해주세요.")
        }
        val result = writeCanvas("/api/v1/courses/$courseId/enrollments/$enrollmentId/${decision.action}",
            HttpMethod.Post, "초대 응답")
        if (!result.flag("success")) throw IllegalArgumentException("초대 응답 결과를 확인하지 못했습니다. 목록을 다시 확인해주세요.")
    }

    private suspend fun writeCanvas(path: String, verb: HttpMethod, label: String, payload: String? = null): JsonObject =
        writeCanvasValue(path, verb, label, payload).jsonObject

    private suspend fun writeCanvasValue(
        path: String, verb: HttpMethod, label: String, payload: String?, unconfirmed: (() -> Exception)? = null,
    ): JsonElement {
        val url = target(path).toString()
        val bearer = canvasToken
        val cookie = if (bearer == null) schoolCookie(url) else null
        val csrfToken = cookie?.let { canvasCsrfToken(it) ?: throw LmsSessionExpired() }
        val response = try { client.request(url) {
            method = verb
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            cookie?.let { header(HttpHeaders.Cookie, it) }
            header(HttpHeaders.Accept, "application/json")
            header(HttpHeaders.Origin, base.toString())
            header(HttpHeaders.Referrer, "$base/")
            csrfToken?.let { header("X-CSRF-Token", it) }
            if (payload != null || verb == HttpMethod.Post) {
                contentType(ContentType.Application.Json)
                setBody(payload ?: "{}")
            }
        } } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw unconfirmed?.invoke() ?: e }
        if (response.status.value in listOf(301, 302, 303, 307, 308, 401)) throw LmsSessionExpired()
        if (!response.status.isSuccess()) {
            if (unconfirmed != null && (response.status.value >= 500 || response.status.value == 408)) throw unconfirmed()
            throw IllegalArgumentException("학교 LMS에서 $label 요청을 처리하지 못했습니다. (${response.status.value})")
        }
        val body = try { response.bodyAsText() } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw unconfirmed?.invoke() ?: e }
        val clean = body.replaceFirst(Regex("^while\\s*\\(\\s*1\\s*\\)\\s*;\\s*"), "")
        return runCatching { json.parseToJsonElement(clean) }.getOrElse {
            if (unconfirmed != null) throw unconfirmed()
            throw IllegalArgumentException("$label 결과를 확인하지 못했습니다. 목록을 다시 확인해주세요.")
        }
    }

    private suspend fun activeCourseRecords() =
        pages("/api/v1/courses?enrollment_state=active&per_page=100&include[]=term&include[]=favorites")

    suspend fun weeklyLearningLaunchUrl(studentId: String, preferredCourseId: Int?): String? {
        verify(studentId)
        val courseIds = listOfNotNull(preferredCourseId) + activeCourseRecords()
            .mapNotNull(::toCourse).filter { !it.term.isNullOrBlank() }.map { it.course_id }
        for (courseId in courseIds.distinct()) {
            try {
                weeklyLearningToolUrl(courseId)?.let { return it }
            } catch (error: LmsFetchFailed) {
                if (error.status in listOf(403, 404)) continue
                throw error
            }
        }
        return null
    }

    private suspend fun weeklyLearningToolUrl(courseId: Int): String? {
        val tabs = pages("/api/v1/courses/$courseId/tabs?include[]=external&per_page=100", forbiddenAsExpired = false)
        val weekly = tabs.firstOrNull {
            it.text("label")?.filterNot(Char::isWhitespace) in listOf("주차학습", "주차별학습")
        }
        return schoolUrl(weekly?.text("html_url"))?.takeIf {
            URI(it).path.matches(Regex("/courses/$courseId/external_tools/[0-9]+"))
        }
    }

    suspend fun courseFavoriteIds(): Set<Int> = courseFavoriteIds(activeCourseRecords())

    private suspend fun courseFavoriteIds(courses: List<JsonObject>): Set<Int> {
        if (courses.all { it.boolean("is_favorite") != null }) {
            return courses.filter { it.flag("is_favorite") }.mapNotNull { it.text("id")?.toIntOrNull() }.toSet()
        }
        return pages("/api/v1/users/self/favorites/courses?per_page=100")
            .mapNotNull { it.text("id")?.toIntOrNull()?.takeIf { id -> id > 0 } }.toSet()
    }

    suspend fun setCourseFavorite(courseId: Int, selected: Boolean): Set<Int> {
        require(courseId > 0)
        val result = writeCanvas("/api/v1/users/self/favorites/courses/$courseId",
            if (selected) HttpMethod.Post else HttpMethod.Delete, "즐겨찾기 변경")
        if (selected && result.text("context_id")?.toIntOrNull() != courseId) {
            throw IllegalArgumentException("학교 LMS의 즐겨찾기 추가 결과를 확인하지 못했습니다.")
        }
        return courseFavoriteIds()
    }

    private fun toCourse(course: JsonObject): LmsCourse? {
        val id = course.text("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return LmsCourse(id, (course.text("name") ?: course.text("course_code") ?: "강의 $id").take(200),
            course.obj("term").text("name"))
    }

    /** Resolve a fresh, single-use LTI launch, not a media URL or a cached verifier. */
    suspend fun playerLaunch(studentId: String, courseId: Int, itemId: String): String {
        require(courseId > 0 && Regex("[1-9][0-9]*").matches(itemId))
        verify(studentId)
        val launch = get("/api/v1/courses/$courseId/external_tools/sessionless_launch" +
            "?launch_type=module_item&module_item_id=$itemId").first.jsonObject
        val url = schoolUrl(launch.text("url"))
        // A launch contains a short-lived credential. Only the issuing school
        // origin and the requested course's LTI route may receive it.
        require(url != null && URI(url).path.startsWith("/courses/$courseId/external_tools/")) {
            "학교에서 올바른 플레이어 실행 주소를 받지 못했습니다."
        }
        return url
    }
    suspend fun courseContent(
        courseId: Int, requireLearningDetails: Boolean = false, includeVideoProgress: Boolean = false,
    ): LmsCourseContent {
        require(courseId > 0)
        val learningx = try { readLearningXModules(courseId) }
        catch (e: CancellationException) { throw e }
        catch (e: LmsSessionExpired) { if (requireLearningDetails) throw e else null }
        catch (e: LmsFetchFailed) { if (requireLearningDetails) throw e else null }
        catch (e: IllegalArgumentException) { if (requireLearningDetails) throw e else null }
        val content = learningx?.let { readLearningXContent(courseId, it) } ?: readCanvasModules(courseId)
        return if (learningx != null && includeVideoProgress && hasCanvasToken) {
            withVideoProgress(content)
        } else content
    }

    private suspend fun readLearningXModules(courseId: Int): List<JsonObject> {
        val result = getLearningX(courseId, "/learningx/api/v1/courses/$courseId/modules?include_detail=true")
        val array = result as? JsonArray ?: (result as? JsonObject)?.let { obj ->
            listOf("modules", "data", "items", "result").firstNotNullOfOrNull { obj[it] as? JsonArray }
        }
        requireNotNull(array) { "학교 강의 목록 형식을 확인하지 못했습니다." }
        return array.map { it.jsonObject }
    }

    private fun readLearningXContent(courseId: Int, learningx: List<JsonObject>) =
        LmsCourseContent(courseId, learningx.mapIndexed { index, module ->
            val locked = module.flag("locked_for_user")
            val rows = requireNotNull(module["module_items"] as? JsonArray) { "학교에서 학습 항목 목록을 확인하지 못했습니다." }
            val items = rows.map { element ->
                val item = element.jsonObject
                val id = item.listId("module_item_id").toString()
                val data = item.obj("content_data")
                val type = item.text("content_type")
                val learningxItem = type == "attendance_item"
                val media = data.obj("item_content_data").text("content_type").orEmpty().lowercase()
                val kind = when {
                    learningxItem && media in setOf("mp4", "movie", "readystream", "everlec") -> "video"
                    learningxItem && media == "pdf" -> "file"
                    type == "assignment" || type == "quiz" || type == "file" -> type
                    else -> "material"
                }
                LmsLearningItem(id, item.text("title") ?: "학습 항목", "$base/courses/$courseId/modules/items/$id", kind,
                    completed = item.boolean("completed"), attendance = item.text("attendance_status"),
                    dueAt = data.text("due_at"), locked = locked || item.flag("locked_for_user"),
                    externalTool = learningxItem, attendanceItemId = item.attendanceItemId().takeIf { learningxItem })
            }
            LmsLearningModule(module.text("id") ?: module.text("module_id") ?: "module_$index",
                module.text("title") ?: "학습 단원 ${index + 1}", items, locked)
        })

    private suspend fun readCanvasModules(courseId: Int): LmsCourseContent {
        val modules = pages("/api/v1/courses/$courseId/modules?include[]=items&include[]=content_details&per_page=100")
        return LmsCourseContent(courseId, modules.mapIndexed { index, module ->
            val id = module.listId("id").toString()
            val embedded = (module["items"] as? JsonArray)?.map { it.jsonObject }
            val expected = module.text("items_count")?.toIntOrNull()
            val items = when {
                embedded != null && (expected == null || embedded.size >= expected) -> embedded
                expected == 0 -> emptyList()
                else -> pages("/api/v1/courses/$courseId/modules/$id/items?include[]=content_details&per_page=100")
            }
            val locked = module.text("state") == "locked"
            LmsLearningModule(id, module.text("name") ?: "학습 단원 ${index + 1}", items.map { item ->
                val itemId = item.listId("id")
                val kind = when (item.text("type")) { "Assignment" -> "assignment"; "Quiz" -> "quiz"; "File" -> "file"; "SubHeader" -> "heading"; else -> "material" }
                LmsLearningItem(itemId.toString(), item.text("title") ?: "학습 항목",
                    if (kind == "heading") null else "$base/courses/$courseId/modules/items/$itemId", kind,
                    completed = item.obj("completion_requirement").boolean("completed"),
                    dueAt = item.obj("content_details").text("due_at"), locked = locked || item.obj("content_details").flag("locked_for_user"),
                    externalTool = item.text("type") == "ExternalTool")
            }, locked)
        }, fromCanvas = true)
    }

    private fun JsonObject.attendanceItemId(): Long? =
        obj("content_data").text("item_id")?.toLongOrNull()?.takeIf { it > 0 }

    private suspend fun learningAttendanceItem(courseId: Int, itemId: Long): JsonObject =
        getLearningX(courseId, "/learningx/api/v1/courses/$courseId/attendance_items/$itemId").jsonObject

    private fun JsonObject.videoProgressPercent(): Int? {
        val seen = obj("attendance_data").text("progress")?.toDoubleOrNull() ?: return null
        val duration = obj("item_content_data").text("duration")?.toDoubleOrNull() ?: return null
        if (!seen.isFinite() || !duration.isFinite() || seen < 0 || duration <= 0) return null
        return (seen / duration * 100).toInt().coerceIn(0, 100)
    }

    suspend fun courseVideoStatus(courseId: Int, item: LmsLearningItem): LmsLearningItem? {
        require(courseId > 0 && item.kind == "video")
        // Older offline lists only have the Canvas module item ID.
        val attendanceId = item.attendanceItemId ?: readLearningXModules(courseId).asSequence()
            .flatMap { (it["module_items"] as? JsonArray).orEmpty().asSequence() }
            .map { it.jsonObject }
            .firstOrNull { it.text("module_item_id") == item.id && it.text("content_type") == "attendance_item" }
            ?.attendanceItemId() ?: return null
        val detail = learningAttendanceItem(courseId, attendanceId)
        val returnedId = detail.text("item_id")?.toLongOrNull()
        if (returnedId != null && returnedId != attendanceId) return null
        val attendanceData = detail.obj("attendance_data")
        val completed = attendanceData.boolean("completed")
        val attendance = attendanceData.text("attendance_status")?.takeIf { it.isNotBlank() }
        val progress = detail.videoProgressPercent()
        if (completed == null && attendance == null && progress == null) return null
        val latestCompleted = completed ?: item.completed
        return item.copy(completed = latestCompleted, attendance = attendance ?: item.attendance,
            progressPercent = if (latestCompleted == true) null else progress ?: item.progressPercent,
            attendanceItemId = attendanceId)
    }

    private suspend fun withVideoProgress(content: LmsCourseContent): LmsCourseContent {
        val itemIds = content.modules.flatMap { it.items }
            .filter { it.kind == "video" && it.completed == false && !it.locked }
            .mapNotNull { item -> item.attendanceItemId?.let { item.id to it } }.distinctBy { it.first }
        if (itemIds.isEmpty()) return content
        val progress = ConcurrentHashMap<String, Int>()
        val permits = Semaphore(4)
        withTimeoutOrNull(7_000) {
            coroutineScope {
                for ((moduleItem, itemId) in itemIds) launch {
                    permits.withPermit {
                        try {
                            learningAttendanceItem(content.courseId, itemId).videoProgressPercent()?.let { progress[moduleItem] = it }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Module completion and attendance are still available. */ }
                    }
                }
            }
        }
        if (progress.isEmpty()) return content
        return content.copy(modules = content.modules.map { module ->
            module.copy(items = module.items.map { item ->
                progress[item.id]?.let { item.copy(progressPercent = it) } ?: item
            })
        })
    }

    suspend fun pendingLectures(course: LmsCourse): List<LmsTask> =
        // Canvas module links can load while attendance deadlines are unavailable.
        // Only a successful detail read may replace the stored lecture list.
        pendingLectures(course, courseContent(course.course_id, requireLearningDetails = true))

    fun pendingLectures(course: LmsCourse, content: LmsCourseContent): List<LmsTask> =
        content.modules.flatMap { module ->
            module.items.mapNotNull { item ->
                val isLecture = item.kind == "video" || (item.kind == "material" && item.externalTool && item.completed == false)
                if (!isLecture || item.completed == true || item.attendance == "attendance") return@mapNotNull null
                val due = item.dueAt ?: return@mapNotNull null
                LmsTask(
                    id = 0, task_type = "lecture", title = "${module.title} · ${item.title}",
                    course_name = course.course_name, due_date = day(due), url = item.url, progress = item.progressPercent,
                    external_id = "lecture_item:${course.course_id}:${item.id}", due_at = timestamp(due),
                )
            }
        }.distinctBy { it.external_id }

    fun learningItemAlerts(course: LmsCourse, content: LmsCourseContent): List<LmsAlert> =
        content.modules.flatMap { module ->
            if (module.locked) return@flatMap emptyList()
            module.items.mapNotNull { item ->
                val id = item.id.toLongOrNull() ?: return@mapNotNull null
                if (item.locked || item.url == null || item.kind == "heading") return@mapNotNull null
                LmsAlert("learning:${course.course_id}:$id", item.title.take(200), LmsAlertType.LearningItem,
                    course.course_name, LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Learning, id))
            }
        }.distinctBy { it.key }

    private fun JsonObject.submissionTypes(): Set<String> =
        (get("submission_types") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()

    private fun JsonObject.assignmentSubmissionStatus(): LmsSubmissionStatus? {
        val submission = obj("submission")
        val workflow = submission.text("workflow_state")
        return when {
            submission.flag("excused") -> LmsSubmissionStatus.Excused
            submission.flag("missing") -> LmsSubmissionStatus.Missing
            workflow == "graded" -> LmsSubmissionStatus.Graded
            workflow in listOf("submitted", "pending_review") || submission.text("submitted_at") != null -> LmsSubmissionStatus.Submitted
            workflow == "unsubmitted" && submissionTypes().any {
                it in setOf(
                    "online_upload", "online_text_entry", "online_url", "media_recording", "student_annotation", "online_quiz"
                )
            } -> LmsSubmissionStatus.Unsubmitted
            else -> null
        }
    }

    private suspend fun readAssignment(courseId: Int, assignmentId: Long, include: String): JsonObject? {
        require(courseId > 0 && assignmentId > 0)
        val item = get("/api/v1/courses/$courseId/assignments/$assignmentId?$include", forbiddenAsExpired = false).first.jsonObject
        return item.takeIf { it.text("id")?.toLongOrNull() == assignmentId && it.boolean("published") != false }
    }

    suspend fun courseAssignmentStatus(courseId: Int, assignmentId: Long): LmsSubmissionStatus? =
        readAssignment(courseId, assignmentId, "include[]=submission")?.assignmentSubmissionStatus()

    suspend fun courseAssignmentComments(courseId: Int, assignmentId: Long): List<LmsAssignmentComment> {
        val student = canvasUserId ?: throw LmsSessionExpired()
        return readOwnAssignmentSubmission(courseId, assignmentId, student)?.assignmentComments(student).orEmpty()
    }

    private suspend fun readOwnAssignmentSubmission(courseId: Int, assignmentId: Long, student: Long): JsonObject? {
        require(courseId > 0 && assignmentId > 0)
        val submission = try {
            get("/api/v1/courses/$courseId/assignments/$assignmentId/submissions/$student?include[]=submission_comments",
                forbiddenAsExpired = false).first.jsonObject
        } catch (failed: LmsFetchFailed) {
            if (failed.status == 404) return null
            throw failed
        }
        require(submission.text("assignment_id")?.toLongOrNull() == assignmentId &&
            submission.text("user_id")?.toLongOrNull() == student) { "학교 LMS의 제출 코멘트를 확인할 수 없어요." }
        return submission
    }

    private fun JsonObject.assignmentComments(student: Long): List<LmsAssignmentComment> =
        (get("submission_comments") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filterNot { it.flag("draft") }
            .sortedWith(compareBy({ timestamp(it.text("created_at")) ?: Long.MAX_VALUE }, { it.text("id")?.toLongOrNull() }))
            .mapNotNull { row ->
                val text = row.text("comment")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val author = row.obj("author")
                val authorId = row.text("author_id")?.toLongOrNull() ?: author.text("id")?.toLongOrNull()
                val authorName = row.text("author_name")?.takeIf { it.isNotBlank() }
                    ?: author.text("display_name")?.takeIf { it.isNotBlank() }
                    ?: author.text("name")?.takeIf { it.isNotBlank() }
                val postedAt = timestamp(row.text("created_at"))?.let { assignmentDateTime.format(Instant.ofEpochMilli(it)) }
                LmsAssignmentComment(row.text("id")?.toLongOrNull(), authorName, authorId == student, postedAt, text)
            }.distinctBy { it.id ?: it }

    suspend fun sendCourseAssignmentComment(courseId: Int, assignmentId: Long, text: String): LmsAssignmentCommentResult {
        require(text.isNotBlank()) { "보낼 코멘트를 입력해주세요." }
        val student = canvasUserId?.takeIf { hasCanvasToken } ?: throw LmsSessionExpired()
        val submission = readOwnAssignmentSubmission(courseId, assignmentId, student)
        require(!submission?.text("submitted_at").isNullOrBlank()) { "과제를 제출한 뒤 코멘트를 남길 수 있어요." }
        val before = checkNotNull(submission).assignmentComments(student)
        val previousIds = before.mapNotNull { it.id }.toSet()
        fun confirmed(comments: List<LmsAssignmentComment>) = comments.any { row ->
            row.isMine && row.id != null && row.id !in previousIds && row.text.trim() == text.trim()
        }
        val payload = buildJsonObject {
            putJsonObject("comment") {
                put("text_comment", text)
                put("group_comment", false)
            }
        }
        val written = try {
            withTimeoutOrNull(18_000) {
                writeCanvasValue("/api/v1/courses/$courseId/assignments/$assignmentId/submissions/$student",
                    HttpMethod.Put, "제출 코멘트", payload.toString(), unconfirmed = ::CanvasSubmissionUnconfirmed) as? JsonObject
            }
        } catch (_: CanvasSubmissionUnconfirmed) {
            null
        } catch (_: LmsSessionExpired) {
            null
        }
        if (written?.text("assignment_id")?.toLongOrNull() == assignmentId && written.text("user_id")?.toLongOrNull() == student) {
            val comments = written.assignmentComments(student)
            if (confirmed(comments)) return LmsAssignmentCommentResult(comments, confirmed = true)
        }
        // A lost response is reconciled from this student's visible submission without resending the comment.
        val observed = try {
            withTimeoutOrNull(8_000) { readOwnAssignmentSubmission(courseId, assignmentId, student)?.assignmentComments(student) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return LmsAssignmentCommentResult(observed ?: before, observed != null && confirmed(observed))
    }

    suspend fun courseAssignmentDetail(courseId: Int, assignmentId: Long): LmsAssignmentDetail {
        val item = readAssignment(courseId, assignmentId, "include[]=submission&include[]=can_submit&include[]=academic_integrity_pledge")
            ?: throw LmsFetchFailed(404)
        val assignment = item.assignment(courseId)
        val locked = item.flag("locked_for_user")
        val types = item.submissionTypes()
        val action = when {
            locked || assignment.submissionStatus == LmsSubmissionStatus.Excused -> null
            "online_quiz" in types -> LmsAssignmentAction.Quiz
            "external_tool" in types -> LmsAssignmentAction.ExternalTool
            !item.flag("can_submit") -> null
            "online_upload" in types && !item.flag("turnitin_enabled") && !item.flag("vericite_enabled") &&
                item.text("academic_integrity_pledge").isNullOrBlank() -> LmsAssignmentAction.Upload
            else -> LmsAssignmentAction.Submit
        }
        val extensions = (item["allowed_extensions"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix(".")?.lowercase()?.takeIf(String::isNotEmpty)
        }
        val submission = item.obj("submission")
        return LmsAssignmentDetail(assignment, item.text("description").orEmpty(), locked, action,
            submission.submittedAttachments(), extensions, hasSubmitted = !submission.text("submitted_at").isNullOrBlank())
    }

    suspend fun courseClassicQuiz(
        courseId: Int, quizId: Long, request: LmsQuizRequest,
        tokenFor: (LmsQuizAttempt) -> String?, rememberAttempt: (LmsQuizAttempt, String?) -> Unit,
        beforeWrite: () -> Unit,
    ): LmsClassicQuiz {
        require(courseId > 0 && quizId > 0)
        val student = canvasUserId?.takeIf { hasCanvasToken } ?: throw LmsSessionExpired()
        return CanvasClassicQuiz(courseId, quizId, student,
            get = { path -> get(path, forbiddenAsExpired = false).first },
            post = { path, label, payload ->
                beforeWrite()
                writeCanvasValue(path, HttpMethod.Post, label, payload.toString(), unconfirmed = {
                    IllegalStateException("$label 결과를 확인하지 못했어요. 학교 응시 상태를 다시 확인해주세요.")
                })
            }, tokenFor = tokenFor, rememberAttempt = rememberAttempt).execute(request)
    }

    private fun JsonObject.submittedAttachments(): List<LmsInboxAttachment> =
        (get("attachments") as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>().mapNotNull { file ->
                val url = file.text("url")?.takeIf { it.isNotBlank() }
                    ?: file.text("id")?.toLongOrNull()?.takeIf { it > 0 }?.let { "/files/$it/download" }
                    ?: return@mapNotNull null
                val resolved = runCatching { attachmentRoute(base.resolve(url)) }.getOrNull() ?: return@mapNotNull null
                file.canvasAttachment(resolved.toString())
            }.distinctBy { it.canvasId ?: it.url }

    suspend fun uploadCourseAssignmentFile(
        courseId: Int, assignmentId: Long, name: String, mime: String, size: Long?, attachFile: FormBuilder.() -> Unit,
    ): LmsInboxAttachment {
        val student = canvasUserId?.takeIf { hasCanvasToken } ?: throw LmsSessionExpired()
        val stage = writeCanvas("/api/v1/courses/$courseId/assignments/$assignmentId/submissions/$student/files",
            HttpMethod.Post, "첨부파일 준비", buildJsonObject {
                put("name", name)
                size?.let { put("size", it) }
                put("content_type", mime)
                put("on_duplicate", "rename")
                put("submit_assignment", false)
            }.toString())
        val file = finishCanvasFileUpload(stage, allowLargeFile = true, attachFile = attachFile)
        val id = file.listId("id")
        val url = file.text("url")?.let { runCatching { attachmentRoute(base.resolve(it)).toString() }.getOrNull() }
            ?: "$base/files/$id/download"
        return file.canvasAttachment(url).let { if (it.name == "첨부파일") it.copy(name = name, mimeType = mime) else it }
    }

    suspend fun uploadCourseAssignmentDocument(
        courseId: Int, assignmentId: Long, resolver: ContentResolver, selected: PortalReportFile,
    ): LmsInboxAttachment {
        val uri = Uri.parse(selected.uri)
        val file = resolver.selectedDocument(uri)
        require(file.name == selected.name && (file.size == null || selected.size == null || selected.size == file.size)) {
            "선택한 파일이 변경되었어요. 다시 선택해주세요."
        }
        require(file.size != 0L) { "비어 있는 파일은 제출할 수 없어요." }
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        return uploadCourseAssignmentFile(courseId, assignmentId, file.name, mime, file.size) {
            appendInput("file", canvasUploadHeaders(file.name, mime), file.size) {
                requireNotNull(resolver.openInputStream(uri)) { "선택한 파일을 열 수 없어요." }.asSource().buffered()
            }
        }
    }

    suspend fun submitCourseAssignmentFiles(
        courseId: Int, detail: LmsAssignmentDetail, files: List<LmsInboxAttachment>, comment: String,
    ): LmsAssignmentDetail {
        val student = canvasUserId?.takeIf { hasCanvasToken } ?: throw LmsSessionExpired()
        val assignmentId = detail.assignment.id
        val fileIds = files.map { requireNotNull(it.canvasId) }
        require(fileIds.isNotEmpty() && fileIds.distinct().size == fileIds.size)
        val payload = buildJsonObject {
            putJsonObject("submission") {
                put("submission_type", "online_upload")
                putJsonArray("file_ids") { fileIds.forEach { add(JsonPrimitive(it)) } }
            }
            if (comment.isNotBlank()) putJsonObject("comment") { put("text_comment", comment) }
        }
        val receipt = try {
            withTimeoutOrNull(35_000) {
                writeCanvasValue("/api/v1/courses/$courseId/assignments/$assignmentId/submissions", HttpMethod.Post,
                    "과제 제출", payload.toString(), unconfirmed = ::CanvasSubmissionUnconfirmed) as? JsonObject
            }
        } catch (_: LmsSessionExpired) {
            throw CanvasSubmissionUnconfirmed()
        } ?: throw CanvasSubmissionUnconfirmed()
        if (receipt.text("assignment_id")?.toLongOrNull() != assignmentId ||
            receipt.text("user_id")?.toLongOrNull() != student || receipt.text("submitted_at").isNullOrBlank()) {
            throw CanvasSubmissionUnconfirmed()
        }
        val confirmedFiles = receipt.submittedAttachments()
        val status = if (receipt.text("workflow_state") == "graded") LmsSubmissionStatus.Graded else LmsSubmissionStatus.Submitted
        return detail.copy(assignment = detail.assignment.copy(submissionStatus = status), action = null,
            submittedFiles = confirmedFiles.ifEmpty { files }, submissionUnconfirmed = false, hasSubmitted = true)
    }

    private fun JsonObject.assignment(courseId: Int): LmsAssignment {
        val id = listId("id")
        val dueAtMillis = timestamp(text("due_at"))
        val dueAt = dueAtMillis?.let { assignmentDateTime.format(Instant.ofEpochMilli(it)) }
        val lockInfo = obj("lock_info")
        val url = schoolUrl(text("html_url"))?.takeIf { URI(it).path.startsWith("/courses/$courseId/") }
            ?: "$base/courses/$courseId/assignments/$id"
        return LmsAssignment(id, listTitle("name"), url, dueAt, text("points_possible")?.toDoubleOrNull(),
            assignmentSubmissionStatus(), dueAtMillis = dueAtMillis,
            lockAtMillis = timestamp(lockInfo.text("lock_at") ?: text("lock_at")),
            unlockAtMillis = timestamp(lockInfo.text("unlock_at") ?: text("unlock_at")),
            quizId = text("quiz_id")?.toLongOrNull())
    }

    suspend fun courseAssignments(courseId: Int): List<LmsAssignmentGroup> {
        require(courseId > 0)
        val coursePath = "/api/v1/courses/$courseId"
        val groups = pages("$coursePath/assignment_groups?per_page=100", forbiddenAsExpired = false)
        val assignments = pages("$coursePath/assignments?include[]=submission&per_page=100", forbiddenAsExpired = false)
        val byGroup = assignments.mapNotNull { item ->
            if (item.boolean("published") == false) return@mapNotNull null
            item.text("assignment_group_id")?.toLongOrNull() to item.assignment(courseId)
        }.distinctBy { it.second.id }.groupBy({ it.first }, { it.second }).toMutableMap()

        val result = groups.sortedBy { it.text("position")?.toIntOrNull() ?: Int.MAX_VALUE }.mapNotNull { group ->
            val id = group.listId("id")
            val items = byGroup.remove(id) ?: return@mapNotNull null
            LmsAssignmentGroup(id, group.text("name")?.takeIf { it.isNotBlank() } ?: "과제", items)
        }
        val others = byGroup.values.flatten()
        return if (others.isEmpty()) result else result + LmsAssignmentGroup(null, "기타 과제", others)
    }

    suspend fun courseAnnouncements(courseId: Int): List<LmsCourseAnnouncement> {
        require(courseId > 0)
        val date = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneId.of("Asia/Seoul"))
        return pages("/api/v1/courses/$courseId/discussion_topics?only_announcements=true&per_page=100",
            forbiddenAsExpired = false).map { item ->
            val id = item.listId("id")
            val title = item.listTitle("title")
            val posted = item.text("posted_at")?.let { runCatching { date.format(Instant.parse(it)) }.getOrNull() }
            LmsCourseAnnouncement(id, title, posted, "$base/courses/$courseId/discussion_topics/$id")
        }.distinctBy { it.id }
    }


    private suspend fun conversation(id: Long) =
        get("/api/v1/conversations/$id?auto_mark_as_read=false", forbiddenAsExpired = false).first.jsonObject

    private suspend fun availableInboxConversation(id: Long): JsonObject? {
        val detail = try {
            conversation(id)
        } catch (e: LmsFetchFailed) {
            if (e.status == 404) return null
            throw e
        }
        return detail.takeUnless {
            it.text("message_count")?.toIntOrNull() == 0 || (it["messages"] as? JsonArray)?.isEmpty() == true
        }
    }

    suspend fun isInboxConversationDeleted(id: Long): Boolean = availableInboxConversation(id) == null

    private fun JsonObject.people() = (get("participants") as? JsonArray).orEmpty().map { it.jsonObject }

    private fun JsonObject.visibleMessages(subject: String): List<JsonObject> =
        requireNotNull(get("messages") as? JsonArray).map { it.jsonObject }.filterNot {
            learningRegistrationAlert(subject, it.text("body").orEmpty(), emptyList()) != null
        }

    private fun JsonObject.hasCurrentUserAsLastAuthor(): Boolean =
        (get("properties") as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == "last_author" }

    private fun JsonObject.isMessageFromCurrentUser(): Boolean =
        canvasUserId?.let { it == text("author_id")?.toLongOrNull() } == true

    private fun JsonObject.inboxPeopleNames(): Map<Long, String> = people().mapNotNull { person ->
        val id = person.text("id")?.toLongOrNull() ?: return@mapNotNull null
        val name = person.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        id to name
    }.toMap()

    private fun JsonObject.inboxMessageAuthorName(
        conversationNames: Map<Long, String>, fallbackNames: Map<Long, String> = emptyMap(),
    ): String? {
        if (isMessageFromCurrentUser()) return null
        val authorId = text("author_id")?.toLongOrNull()
        val raw = authorId?.let { conversationNames[it] ?: fallbackNames[it] }
        return formatInboxAuthorName(raw) ?: "학교 LMS"
    }

    internal data class ParsedInboxPage(
        val page: LmsInboxPage, val authoredTimesKnown: Set<Long>, val activities: Map<Long, LmsInboxActivity>,
    )

    private fun JsonObject.inboxActivity(): LmsInboxActivity? {
        val state = text("workflow_state") ?: return null
        return LmsInboxActivity(state == "unread", text("last_message_at"), text("message_count")?.toIntOrNull())
    }

    private fun List<JsonObject>.latestInboxMessage(): JsonObject? =
        if (all { timestamp(it.text("created_at")) != null }) {
            maxWithOrNull(compareBy({ timestamp(it.text("created_at")) ?: Long.MIN_VALUE },
                { it.text("id")?.toLongOrNull() ?: Long.MIN_VALUE }))
        } else {
            firstOrNull()
        }

    suspend fun inboxLatestPreview(id: Long, subject: String): LmsInboxLatestPreview? =
        inboxDetailsForList(id, subject)?.preview

    suspend fun inboxDetailsForList(
        id: Long, subject: String, readThrough: LmsInboxReadPoint? = null,
    ): LmsInboxDetails? {
        val detail = availableInboxConversation(id) ?: return null
        return detail.inboxDetails(subject, readThrough)
    }

    private fun JsonObject.inboxDetails(subject: String, readThrough: LmsInboxReadPoint?): LmsInboxDetails {
        val rows = visibleMessages(subject)
        val preview = rows.latestInboxMessage()?.let { latest ->
            val fromMe = latest.isMessageFromCurrentUser()
            LmsInboxLatestPreview(
                latest.text("body").orEmpty().take(140), latest.text("created_at"), fromMe,
                if (fromMe) null else latest.inboxMessageAuthorName(inboxPeopleNames()),
            )
        }
        val activity = inboxActivity()
        val receivedCount = if (activity?.unread == true && readThrough != null) countInboxMessages(rows, readThrough) else null
        return LmsInboxDetails(preview, activity, receivedCount)
    }

    private fun countInboxMessages(rows: List<JsonObject>, readThrough: LmsInboxReadPoint): Int? {
        val me = canvasUserId ?: return null
        val boundary = inboxInstant(readThrough.sentAt) ?: return null
        val incoming = mutableSetOf<Long>()
        for (row in rows) {
            if (row.flag("generated") || row.text("author_id")?.toLongOrNull() == me) continue
            val at = inboxInstant(row.text("created_at")) ?: return null
            if (at < boundary || (at == boundary && readThrough.messageId == null)) continue
            val id = row.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            if (at == boundary && id <= requireNotNull(readThrough.messageId)) continue
            if (row.text("author_id")?.toLongOrNull() == null) return null
            incoming += id
        }
        return incoming.size.takeIf { it > 0 }
    }

    private suspend fun inboxEntryWithMeta(
        row: JsonObject, existingDetail: JsonObject? = null, loadNotice: Boolean = true,
    ): Pair<LmsInboxEntry, Boolean>? {
        if (row.text("message_count")?.toIntOrNull() == 0) return null
        val id = row.listId("id")
        val subject = row.text("subject")?.trim().orEmpty()
        val receivedAt = row.text("last_message_at")
        val authoredAt = row.text("last_authored_message_at")
        val latestIsAuthored = timestamp(authoredAt)?.let { it >= (timestamp(receivedAt) ?: Long.MIN_VALUE) } == true
        val preview = (if (latestIsAuthored) row.text("last_authored_message") else row.text("last_message")).orEmpty()
        val checkNotice = couldBeLearningRegistration(subject) || "학습요소 바로가기" in preview
        if (loadNotice && existingDetail == null && row.text("message_count")?.toIntOrNull() == 1 &&
            learningRegistrationAlert(subject, preview, emptyList()) != null) return null
        val listedCourseId = row.inboxCourseId()
        val detail = existingDetail ?: if (loadNotice && checkNotice) availableInboxConversation(id) ?: return null else null
        val visible = detail?.visibleMessages(subject)
        if (visible?.isEmpty() == true) return null
        val latest = visible?.latestInboxMessage()
        val rowNames = row.inboxPeopleNames()
        val otherPeople = row.people().filter { it.text("id")?.toLongOrNull() != canvasUserId }
        val people = otherPeople.mapNotNull { it.text("name") }.joinToString(", ")
        val singleOther = otherPeople.mapNotNull { formatInboxAuthorName(it.text("name")) }.distinct().singleOrNull()
        val previewIsFromMe = latest?.isMessageFromCurrentUser()
            ?: (latestIsAuthored || (authoredAt == null && row.hasCurrentUserAsLastAuthor()))
        val previewAuthor = if (previewIsFromMe) null else {
            latest?.inboxMessageAuthorName(detail.inboxPeopleNames(), rowNames) ?: singleOther
        }
        val authoredTimeKnown = (latest?.text("created_at") != null) || !previewIsFromMe || authoredAt != null
        return LmsInboxEntry(id, subject, people,
            latest?.text("body")?.take(140) ?: preview,
            latest?.text("created_at") ?: (if (latestIsAuthored) authoredAt else receivedAt), row.text("workflow_state") == "unread",
            contextName = row.text("context_name") ?: detail?.text("context_name"),
            previewIsFromMe = previewIsFromMe,
            courseId = listedCourseId ?: detail?.inboxCourseId(),
            previewAuthor = previewAuthor) to authoredTimeKnown
    }

    suspend fun inboxPageWithMeta(nextPage: String?, scope: LmsInboxScope = LmsInboxScope.Inbox): ParsedInboxPage {
        val page = target(nextPage ?: "/api/v1/conversations?per_page=30")
        require(page.path == "/api/v1/conversations")
        val hasScope = page.rawQuery?.split('&')?.any { it.startsWith("scope=") } == true
        val endpoint = if (scope == LmsInboxScope.Sent && !hasScope) {
            val separator = if (page.rawQuery.isNullOrEmpty()) "?" else "&"
            "$page${separator}scope=sent"
        } else page.toString()
        val (data, link) = get(endpoint, forbiddenAsExpired = false)
        val rows = data as? JsonArray ?: error("학교 쪽지 목록을 확인하지 못했습니다.")
        val parsed = coroutineScope {
            val permits = Semaphore(6)
            rows.map { row ->
                async { permits.withPermit { inboxEntryWithMeta(row.jsonObject) } }
            }.awaitAll().filterNotNull().distinctBy { it.first.id }
        }
        val knownAuthored = parsed.filter { it.second }.map { it.first.id }.toSet()
        val shownIds = parsed.mapTo(mutableSetOf()) { it.first.id }
        val activities = rows.mapNotNull { row ->
            val item = row.jsonObject
            val id = item.text("id")?.toLongOrNull()?.takeIf { it in shownIds } ?: return@mapNotNull null
            item.inboxActivity()?.let { id to it }
        }.toMap()
        return ParsedInboxPage(LmsInboxPage(parsed.map { it.first }, nextLink(link)), knownAuthored, activities)
    }

    suspend fun inboxPage(nextPage: String?, scope: LmsInboxScope = LmsInboxScope.Inbox): LmsInboxPage =
        inboxPageWithMeta(nextPage, scope).page

    private fun JsonObject.inboxUserIds(key: String): Set<Long>? =
        (get(key) as? JsonArray)?.map {
            (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { id -> id > 0 } ?: return null
        }?.toSet()

    private fun JsonObject.inboxMessageRows(key: String): List<JsonObject> =
        (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun JsonObject.canvasAttachment(url: String): LmsInboxAttachment {
        val name = listOf("display_name", "filename").firstNotNullOfOrNull { text(it)?.takeIf(String::isNotBlank) } ?: "첨부파일"
        val id = text("id")?.toLongOrNull()?.takeIf { it > 0 }
        return LmsInboxAttachment(name, url, text("content-type"), canvasId = id)
    }

    private fun JsonObject.inboxMessage(names: Map<Long, String>): LmsInboxMessage {
        val author = text("author_id")?.toLongOrNull()
        val recipients = if (author == null) null else inboxUserIds("participating_user_ids")
            ?.filterNot { it == author }?.sortedBy { it != canvasUserId }?.map { id ->
                val self = id == canvasUserId
                val name = if (self) "나" else names[id]?.substringBefore('(')?.trim()?.takeIf { it.isNotEmpty() } ?: "이름 미확인"
                LmsInboxRecipient(id, name, isSelf = self)
            }
        val attachments = inboxMessageRows("attachments").mapNotNull { file ->
            val url = file.text("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            file.canvasAttachment(url)
        }
        return LmsInboxMessage(
            listId("id"), names[author] ?: "학교 LMS", text("body").orEmpty(), text("created_at"), isMessageFromCurrentUser(),
            attachments = attachments, recipients = recipients, authorId = author, isSystemMessage = flag("generated"),
            forwardedMessages = inboxMessageRows("forwarded_messages").map { it.inboxMessage(names) },
        )
    }

    suspend fun openConversation(id: Long): LmsInboxConversation {
        require(id > 0)
        val detail = availableInboxConversation(id) ?: throw LmsInboxConversationMissing()
        val names = detail.inboxPeopleNames()
        val replyRecipients = detail.inboxUserIds("audience").orEmpty().mapNotNull { id ->
            names[id]?.takeIf { id > 0 && id != canvasUserId }?.let { LmsInboxRecipient(id, it) }
        }
        val messages = detail.visibleMessages(detail.text("subject").orEmpty()).map { it.inboxMessage(names) }.asReversed()
        if (messages.isNotEmpty() && detail.text("workflow_state") == "unread") {
            try {
                withTimeoutOrNull(4_000) {
                    writeCanvas("/api/v1/conversations/$id", HttpMethod.Put, "읽음 표시",
                        payload = """{"conversation":{"workflow_state":"read"}}""")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the conversation visible if only the read receipt fails. */ }
        }
        return LmsInboxConversation(detail.text("subject")?.trim().orEmpty(), messages,
            contextName = detail.text("context_name"), replyRecipients = replyRecipients, courseId = detail.inboxCourseId(),
            schoolHead = detail.inboxActivity()?.let { LmsInboxHead(it.lastMessageAt, it.messageCount) })
    }

    private fun JsonObject.inboxCourseId(): Int? =
        text("context_code")?.takeIf { it.startsWith("course_") }?.removePrefix("course_")
            ?.toIntOrNull()?.takeIf { it > 0 }

    suspend fun deleteInboxConversation(id: Long) {
        require(id > 0)
        requireNotNull(canvasUserId)
        val failure = try {
            // Canvas deletes only the caller's copy when no other-participant option is supplied.
            val result = withTimeoutOrNull(30_000) {
                writeCanvas("/api/v1/conversations/$id", HttpMethod.Delete, "대화 삭제")
            }
            if (result != null && result.text("id")?.toLongOrNull() == id && result.text("message_count")?.toIntOrNull() == 0) return
            null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { e }

        val removed = try {
            withTimeoutOrNull(8_000) { conversation(id).text("message_count")?.toIntOrNull() == 0 }
        } catch (e: LmsFetchFailed) { e.status == 404 }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
        if (removed != true) {
            throw failure ?: IllegalArgumentException("대화 삭제 결과를 확인하지 못했어요. 목록을 다시 확인해주세요.")
        }
    }

    suspend fun deleteInboxMessage(conversationId: Long, messageId: Long): Int {
        require(conversationId > 0 && messageId > 0)
        requireNotNull(canvasUserId)
        val payload = buildJsonObject {
            putJsonArray("remove") { add(JsonPrimitive(messageId.toString())) }
        }
        val failure = try {
            val result = withTimeoutOrNull(30_000) {
                writeCanvas("/api/v1/conversations/$conversationId/remove_messages", HttpMethod.Post, "쪽지 삭제",
                    payload.toString())
            }
            val count = result?.text("message_count")?.toIntOrNull()
            if (result?.text("id")?.toLongOrNull() == conversationId && count != null && count >= 0) return count
            null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { e }
        val remaining = try {
            withTimeoutOrNull(8_000) {
                val current = conversation(conversationId)
                val messages = (current["messages"] as? JsonArray)?.filterIsInstance<JsonObject>()
                if (messages == null || messages.any { it.text("id")?.toLongOrNull() == messageId }) null
                else current.text("message_count")?.toIntOrNull() ?: messages.size
            }
        } catch (e: LmsFetchFailed) { if (e.status == 404) 0 else null }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        return remaining ?: throw failure ?: IllegalArgumentException("쪽지 삭제 결과를 확인하지 못했어요. 목록을 다시 확인해주세요.")
    }

    suspend fun inboxCourseRecipients(
        courseId: Int, role: LmsRecipientRole, search: String = "", nextPage: String? = null,
    ): LmsCourseRecipientPage {
        require(courseId > 0)
        val me = requireNotNull(canvasUserId)
        val url = URLBuilder("$base/api/v1/search/recipients").apply {
            parameters.append("type", "user")
            parameters.append("context", "course_${courseId}_${role.contextSuffix}")
            parameters.append("per_page", "50")
            search.trim().takeIf { it.isNotEmpty() }?.let { parameters.append("search", it) }
            nextPage?.let { parameters.append("page", it) }
        }.buildString()
        val (data, link) = get(url, forbiddenAsExpired = false)
        require(data is JsonArray) { "학교에서 받는 사람 목록을 확인하지 못했어요." }
        val entries = data.mapNotNull { value ->
            val entry = value.jsonObject
            val id = entry.text("id")?.toLongOrNull()?.takeIf { it > 0 && it != me } ?: return@mapNotNull null
            val name = entry.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            LmsInboxRecipient(id, name)
        }.distinctBy { it.id }
        val cursor = nextLink(link)?.let { Url(target(it).toString()).parameters["page"] }
        return LmsCourseRecipientPage(entries, cursor?.takeIf { it.isNotBlank() && it != (nextPage ?: "1") })
    }

    private suspend fun findCourseRecipient(courseId: Int, role: LmsRecipientRole, search: String, id: Long): Boolean {
        val visited = mutableSetOf<String?>()
        var cursor: String? = null
        do {
            val page = inboxCourseRecipients(courseId, role, search, cursor)
            if (page.entries.any { it.id == id }) return true
            cursor = page.nextPage
        } while (cursor != null && visited.add(cursor))
        return false
    }

    private suspend fun courseRecipientsAllowed(courseId: Int, recipients: List<LmsInboxRecipient>): Boolean = coroutineScope {
        val permits = Semaphore(4)
        recipients.distinctBy { it.id }.map { person ->
            async {
                permits.withPermit {
                    val name = formatInboxAuthorName(person.name) ?: return@withPermit false
                    LmsRecipientRole.entries.any { role -> findCourseRecipient(courseId, role, name, person.id) }
                }
            }
        }.awaitAll().all { it }
    }

    suspend fun sendInboxMessage(draft: LmsInboxDraft, attachmentIds: List<Long>): List<LmsInboxEntry> {
        val recipientIds = draft.recipients.map { it.id }.toSet()
        require(recipientIds.isNotEmpty()) { "받는 사람을 선택해주세요." }
        val me = requireNotNull(canvasUserId)
        require(recipientIds.all { it > 0 && it != me }) { "받는 사람을 다시 선택해주세요." }
        require(draft.body.isNotBlank()) { "쪽지 내용을 입력해주세요." }
        val conversationId = draft.conversationId
        val sendIndividually = conversationId == null && draft.sendIndividually && recipientIds.size > 1
        val thread = conversationId?.let { id ->
            require(id > 0)
            conversation(id)
        }
        val courseId = thread?.inboxCourseId()
        val courseContext = courseId?.let { "course_$it" }
        val threadAudience = thread?.inboxUserIds("audience")
        val withinThread = threadAudience?.containsAll(recipientIds) == true
        // Some instructor enrollments expand a scoped reply to the entire audience.
        val canReplyInPlace = withinThread && (threadAudience == recipientIds ||
            (courseContext != null && isStudentOnlyInCourse(courseContext, me)))
        val targetId = conversationId?.takeIf { canReplyInPlace }
        if (thread != null && !withinThread) {
            require(courseId != null) { "이 대화에서 받을 수 있는 사람을 다시 선택해주세요." }
            require(courseRecipientsAllowed(courseId, draft.recipients.filterNot { it.id in threadAudience.orEmpty() })) {
                "이 과목에서 쪽지를 받을 수 있는 사람을 다시 선택해주세요."
            }
        }
        val payload = buildJsonObject {
            put("body", draft.body)
            putJsonArray("recipients") { recipientIds.forEach { add(JsonPrimitive(it.toString())) } }
            if (attachmentIds.isNotEmpty()) putJsonArray("attachment_ids") {
                attachmentIds.forEach { add(JsonPrimitive(it.toString())) }
            }
            if (targetId == null) {
                val subject = if (thread == null) draft.subject else thread.text("subject")?.ifBlank { null } ?: "쪽지 회신"
                require(subject.isNotBlank() && subject.length <= 255)
                put("subject", subject)
                // Canvas can route force_new through its group batch even with group_conversation=false.
                if (!sendIndividually) put("force_new", true)
                put("group_conversation", recipientIds.size > 1 && !sendIndividually)
                if (conversationId != null) {
                    put("from_conversation_id", conversationId)
                    courseContext?.let { put("context_code", it) }
                } else {
                    put("context_code", "course_${requireNotNull(draft.courseId).also { require(it > 0) }}")
                }
            }
        }
        val endpoint = if (targetId == null) "/api/v1/conversations" else "/api/v1/conversations/$targetId/add_message"
        val result = try {
            withTimeoutOrNull(30_000) {
                writeCanvasValue(endpoint, HttpMethod.Post, "쪽지 보내기", payload.toString(), unconfirmed = ::LmsSendUnconfirmed)
            } ?: throw LmsSendUnconfirmed()
        } catch (_: TimeoutCancellationException) {
            throw LmsSendUnconfirmed()
        }
        val conversations = (result as? JsonArray)?.toList() ?: listOf(result)
        if (conversations.isEmpty()) throw LmsSendUnconfirmed()
        val confirmed = conversations.map { entry ->
            val row = entry as? JsonObject ?: throw LmsSendUnconfirmed()
            val id = row.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: throw LmsSendUnconfirmed()
            id to row
        }.distinctBy { it.first }
        val ids = confirmed.map { it.first }
        if (targetId != null && ids != listOf(targetId)) throw LmsSendUnconfirmed()
        if (targetId == null && conversationId in ids) throw LmsSendUnconfirmed()
        val individualRecipients = if (sendIndividually) {
            if (confirmed.size != recipientIds.size) throw LmsSendUnconfirmed()
            val audiences = confirmed.associate { (id, row) ->
                val audience = row.inboxUserIds("audience").orEmpty() - me
                if (audience.size > 1 || !recipientIds.containsAll(audience)) throw LmsSendUnconfirmed()
                id to audience.singleOrNull()
            }
            val identified = audiences.values.filterNotNull()
            if (identified.size != identified.toSet().size) throw LmsSendUnconfirmed()
            audiences
        } else emptyMap()
        return confirmed.map { (id, row) ->
            val sentAt = row.inboxMessageRows("messages").filter {
                it.isMessageFromCurrentUser() && it.text("body") == draft.body
            }.latestInboxMessage()?.text("created_at")
                ?: row.text("last_authored_message_at")
                ?: row.text("last_message_at")?.takeIf { row.text("last_message") == draft.body }
                ?: Instant.now().toString()
            val people = if (sendIndividually) draft.recipients.filter { it.id == individualRecipients[id] }
                else draft.recipients
            LmsInboxEntry(id,
                row.text("subject") ?: thread?.text("subject") ?: draft.subject,
                people.joinToString(", ") { it.name }, draft.body.take(140), sentAt,
                unread = row.text("workflow_state") == "unread",
                contextName = row.text("context_name") ?: thread?.text("context_name"),
                previewIsFromMe = true, courseId = row.inboxCourseId() ?: courseId ?: draft.courseId)
        }
    }

    private suspend fun isStudentOnlyInCourse(courseContext: String, me: Long): Boolean {
        val courseId = courseContext.removePrefix("course_")
        val rows = try {
            pages("/api/v1/courses/$courseId/enrollments?user_id=$me&per_page=100", forbiddenAsExpired = false)
        } catch (e: LmsFetchFailed) {
            if (e.status in listOf(403, 404)) return false
            throw e
        }
        return rows.isNotEmpty() && rows.all { it.text("type") == "StudentEnrollment" }
    }

    suspend fun uploadInboxFile(name: String, mime: String, bytes: ByteArray): Long {
        val stage = writeCanvas("/api/v1/users/self/files", HttpMethod.Post, "첨부파일 준비", buildJsonObject {
            put("name", name)
            put("size", bytes.size)
            put("content_type", mime)
            put("parent_folder_path", "conversation attachments")
            put("on_duplicate", "rename")
        }.toString())
        return finishCanvasFileUpload(stage) { append("file", bytes, canvasUploadHeaders(name, mime)) }.listId("id")
    }

    private fun canvasUploadHeaders(name: String, mime: String) = Headers.build {
        append(HttpHeaders.ContentType, mime)
        append(HttpHeaders.ContentDisposition, "filename=\"${name.replace("\"", "_")}\"")
    }

    private suspend fun finishCanvasFileUpload(
        stage: JsonObject, allowLargeFile: Boolean = false, attachFile: FormBuilder.() -> Unit,
    ): JsonObject {
        val url = attachmentRoute(base.resolve(requireNotNull(stage.text("upload_url"))))
        val params = stage["upload_params"]?.jsonObject ?: error("학교 LMS에서 업로드 정보를 확인하지 못했습니다.")
        var response = client.request(url.toString()) {
            method = HttpMethod.Post
            if (allowLargeFile) timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
            setBody(MultiPartFormDataContent(formData {
                params.forEach { (key, value) -> append(key, value.jsonPrimitive.content) }
                attachFile()
            }))
        }
        if (response.status.value in listOf(301, 302, 303, 307, 308)) {
            val next = attachmentRoute(url.resolve(requireNotNull(response.headers[HttpHeaders.Location])))
            response = client.get(next.toString()) { authenticateAttachmentRequest(next) }
        }
        check(response.status.isSuccess()) { "학교 LMS에 첨부파일을 저장하지 못했습니다. (${response.status.value})" }
        val result = response.bodyAsText().replaceFirst(Regex("^while\\s*\\(\\s*1\\s*\\)\\s*;\\s*"), "")
        if (allowLargeFile && result.isBlank()) {
            val location = response.headers[HttpHeaders.Location]?.let { url.resolve(it) }
            if (location != null && location.host == base.host && location.path.startsWith("/api/v1/files/")) {
                return get(location.toString(), forbiddenAsExpired = false).first.jsonObject
            }
        }
        return json.parseToJsonElement(result).jsonObject
    }

    private fun attachmentRoute(uri: URI): URI {
        val host = uri.host.orEmpty()
        require(uri.scheme == "https" && uri.rawUserInfo == null && uri.port in listOf(-1, 443) &&
            (host.endsWith(".kongju.ac.kr") || LmsAttachmentDownload.isInboxStorage(uri))) {
            "학교 LMS의 첨부파일 주소를 확인하지 못했습니다."
        }
        return uri
    }

    private suspend fun HttpRequestBuilder.authenticateAttachmentRequest(url: URI) {
        if (url.host != base.host) return
        val token = canvasToken
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        else header(HttpHeaders.Cookie, schoolCookie(url.toString()))
    }

    suspend fun inboxAttachmentDownloadUrl(attachment: LmsInboxAttachment): URI? {
        var url = attachmentRoute(base.resolve(attachment.url))
        repeat(6) {
            if (LmsAttachmentDownload.isInboxStorage(url) && !url.rawQuery.isNullOrBlank()) return url
            if (url.host != base.host) return null
            val next = client.prepareGet(url.toString()) {
                authenticateAttachmentRequest(url)
                header(HttpHeaders.Range, "bytes=0-0")
            }.execute { response ->
                when {
                    response.status.value in listOf(301, 302, 303, 307, 308) ->
                        attachmentRoute(url.resolve(requireNotNull(response.headers[HttpHeaders.Location])))
                    response.status.isSuccess() -> null
                    else -> throw IllegalArgumentException("첨부파일 다운로드를 준비하지 못했습니다. (${response.status.value})")
                }
            } ?: return null
            url = next
        }
        throw IllegalArgumentException("첨부파일 주소를 확인하지 못했습니다.")
    }

    suspend fun courseAssignmentImage(courseId: Int, url: String): ByteArray {
        require(lmsAssignmentFileId(courseId, url) != null)
        val output = ByteArrayOutputStream()
        copyCanvasAttachment(attachmentRoute(URI(url)), output, imageOnly = true)
        return output.toByteArray()
    }

    suspend fun courseAssignmentAttachment(courseId: Int, url: String): LmsInboxAttachment {
        val fileId = requireNotNull(lmsAssignmentFileId(courseId, url))
        val file = get("/api/v1/courses/$courseId/files/$fileId", forbiddenAsExpired = false).first.jsonObject
        check(file.listId("id") == fileId)
        val name = file.text("display_name") ?: file.text("filename") ?: "과제 첨부파일"
        return LmsInboxAttachment(name, url, file.text("content-type"), fileId)
    }

    suspend fun copyInboxAttachment(attachment: LmsInboxAttachment, output: OutputStream) =
        copyCanvasAttachment(attachmentRoute(base.resolve(attachment.url)), output)

    private suspend fun copyCanvasAttachment(source: URI, output: OutputStream, imageOnly: Boolean = false) {
        var url = source
        repeat(6) {
            val redirect = client.prepareGet(url.toString()) { authenticateAttachmentRequest(url) }.execute { response ->
                if (response.status.value in listOf(301, 302, 303, 307, 308)) {
                    return@execute attachmentRoute(url.resolve(requireNotNull(response.headers[HttpHeaders.Location])))
                }
                check(response.status.isSuccess()) { "첨부파일을 다운로드하지 못했습니다. (${response.status.value})" }
                val type = response.headers[HttpHeaders.ContentType].orEmpty()
                check(!type.startsWith("text/html", ignoreCase = true) ||
                    response.headers[HttpHeaders.ContentDisposition].orEmpty().startsWith("attachment", ignoreCase = true)) {
                    "학교 LMS에서 첨부파일을 열 수 없습니다."
                }
                if (imageOnly) {
                    val mime = type.substringBefore(';').trim().lowercase()
                    require(mime.startsWith("image/") || mime in listOf("", "application/octet-stream")) {
                        "학교 LMS에서 과제 사진을 확인하지 못했습니다."
                    }
                }
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                var imageBytes = 0
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (imageOnly) {
                        imageBytes += count
                        require(imageBytes <= 16 * 1024 * 1024) { "과제 사진이 너무 큽니다." }
                    }
                    if (count > 0) output.write(buffer, 0, count)
                }
                null
            }
            if (redirect == null) return
            url = redirect
        }
        error("첨부파일 주소를 확인하지 못했습니다.")
    }

    suspend fun inboxAlerts(
        since: Long, courses: List<LmsCourse>, enabled: Set<LmsAlertType> = LmsAlertType.entries.toSet(),
    ): List<LmsAlert> {
        return inboxUpdates(since, courses, enabled).alerts
    }

    internal data class InboxUpdates(
        val alerts: List<LmsAlert>,
        val alertsComplete: Boolean,
        val entries: List<LmsInboxEntry>,
        val activities: Map<Long, LmsInboxActivity>,
        val details: Map<Long, LmsInboxDetails>,
        val unreadCoverage: Boolean?,
    )

    suspend fun inboxUpdates(
        since: Long, courses: List<LmsCourse>, enabled: Set<LmsAlertType>,
        readStates: Map<Long, LmsInboxReadState> = emptyMap(),
    ): InboxUpdates {
        val observed = linkedMapOf<Long, JsonObject>()
        val alertDetails = mutableMapOf<Long, JsonObject>()
        val attemptedAlertDetails = mutableSetOf<Long>()
        var alertsComplete = true
        val inboxEntries = mutableListOf<LmsInboxEntry>()
        val alerts = if (enabled.isEmpty()) emptyList() else withTimeout(25_000L) {
            val conversations = pages("/api/v1/conversations?per_page=50", forbiddenAsExpired = false) { page ->
                // The last fetched page also supplies read states even when it has no new alerts.
                for (row in page) row.text("id")?.toLongOrNull()?.let { observed.putIfAbsent(it, row) }
                page.any { (timestamp(it.text("last_message_at")) ?: Long.MIN_VALUE) >= since }
            }
            conversations.mapNotNull { item ->
                val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val sentAt = timestamp(item.text("last_message_at"))?.takeIf { it >= since } ?: return@mapNotNull null
                val ownMessage = item.hasCurrentUserAsLastAuthor()
                val count = item.text("message_count")?.toIntOrNull() ?: 1
                val subject = item.text("subject")?.trim()?.takeIf { it.isNotEmpty() }
                val couldBeLearning = !ownMessage && (couldBeLearningRegistration(subject.orEmpty()) ||
                    "학습요소 바로가기" in item.text("last_message").orEmpty())
                val checkMembership = !ownMessage && LmsAlertType.ConversationAdded in enabled
                val detail = if (couldBeLearning || checkMembership) {
                    attemptedAlertDetails += id
                    val fetched = withTimeoutOrNull(4_000L) {
                        try { conversation(id) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    }
                    if (fetched == null) {
                        alertsComplete = false
                        return@mapNotNull null
                    }
                    fetched
                } else null
                if (detail != null) alertDetails[id] = detail
                val message = (detail?.get("messages") as? JsonArray)?.firstOrNull() as? JsonObject
                val body = message?.text("body").orEmpty()
                val courseName = item.text("context_name")?.takeIf { it.isNotBlank() }
                learningRegistrationAlert(subject.orEmpty(), body, courses)?.let { return@mapNotNull it }
                val type = when {
                    ownMessage && count == 1 -> LmsAlertType.ConversationCreated
                    ownMessage -> return@mapNotNull null
                    message?.flag("generated") == true -> {
                        val addressedToSelf = "added you" in body.lowercase() ||
                            canvasUserName?.let { name -> name in body && ("added" in body.lowercase() || "추가" in body) } == true ||
                            ("회원님" in body && "추가" in body)
                        if (addressedToSelf) LmsAlertType.ConversationAdded else return@mapNotNull null
                    }
                    else -> LmsAlertType.Message
                }
                inboxEntryWithMeta(item, detail?.takeIf { it["messages"] is JsonArray }, loadNotice = false)
                    ?.first?.let(inboxEntries::add)
                LmsAlert("conversation:$id:$sentAt", subject?.take(200) ?: type.title, type, courseName, conversationId = id)
            }
        }
        val trackedIds = readStates.keys + inboxEntries.map { it.id }
        val activities = observed.mapNotNull { (id, row) ->
            if (id in trackedIds) row.inboxActivity()?.let { id to it } else null
        }.toMap().toMutableMap()
        val missingUnread = readStates.filter { (id, state) -> state.activity.unread && id !in activities }
        val unread = withTimeoutOrNull(2_500L) {
            try { get("/api/v1/conversations?scope=unread&per_page=100", forbiddenAsExpired = false) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        var unreadCoverage: Boolean? = null
        val rows = unread?.first as? JsonArray
        if (rows != null) {
            val unreadRows = rows.filterIsInstance<JsonObject>().mapNotNull { row ->
                row.text("id")?.toLongOrNull()?.takeIf { it > 0 }?.let { it to row }
            }.toMap()
            val complete = unreadRows.size == rows.size && rows.size < 100 && nextLink(unread.second) == null
            // An older conversation can be confirmed read without opening its detail.
            if (complete) for ((id, previous) in missingUnread) {
                if (id !in unreadRows) activities[id] = previous.activity.copy(unread = false)
            }
            val checked = withTimeoutOrNull(4_000L) {
                var allClassified = true
                for ((id, row) in unreadRows) {
                    if (id in activities) continue
                    val activity = row.inboxActivity()
                    if (activity == null) {
                        allClassified = false
                        continue
                    }
                    val subject = row.text("subject").orEmpty()
                    val preview = row.text("last_message").orEmpty()
                    if (id !in trackedIds && (couldBeLearningRegistration(subject) || "학습요소 바로가기" in preview)) {
                        val detail = alertDetails[id] ?: try { availableInboxConversation(id) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            allClassified = false
                            continue
                        }
                        if (detail == null) continue
                        if (detail["messages"] !is JsonArray) {
                            allClassified = false
                            continue
                        }
                        if (detail.visibleMessages(subject).isEmpty()) continue
                        alertDetails[id] = detail
                    }
                    observed[id] = row
                    activities[id] = activity
                }
                allClassified
            }
            unreadCoverage = complete && checked == true
        }

        val details = mutableMapOf<Long, LmsInboxDetails>()
        val pendingCounts = activities.filter { (id, activity) -> readStates[id]?.needsCount(activity) == true }
        for ((id, detail) in alertDetails) {
            if (detail["messages"] is JsonArray) {
                details[id] = detail.inboxDetails(observed[id]?.text("subject").orEmpty(), readStates[id]?.readThrough)
            }
        }
        withTimeoutOrNull(4_000L) {
            val permits = Semaphore(4)
            coroutineScope {
                (pendingCounts.keys - attemptedAlertDetails).map { id ->
                    async {
                        permits.withPermit {
                            val detail = try {
                                inboxDetailsForList(id, observed[id]?.text("subject").orEmpty(), readStates[id]?.readThrough)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { null }
                            if (detail != null) synchronized(details) { details[id] = detail }
                        }
                    }
                }.awaitAll()
            }
        }
        return InboxUpdates(alerts, alertsComplete, inboxEntries, activities, details, unreadCoverage)
    }

    suspend fun courseFiles(course: LmsCourse) = courseFiles(course, courseContent(course.course_id))

    fun courseFiles(course: LmsCourse, content: LmsCourseContent): List<CourseAlertEntry> =
        content.modules.filterNot { it.locked }.flatMap { module ->
            module.items.filter { it.kind == "file" && !it.locked }.map { item ->
                CourseAlertEntry(LmsAlert("${course.course_id}:${item.id}", item.title, LmsAlertType.File, course.course_name,
                    LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Learning, item.id.toLongOrNull())))
            }
        }

    suspend fun courseFeedback(course: LmsCourse, enabled: Set<LmsAlertType>): List<CourseAlertEntry> {
        val userId = canvasUserId ?: return emptyList()
        val path = "/api/v1/courses/${course.course_id}/students/submissions?student_ids[]=$userId&include[]=assignment&per_page=100"
        val includeComments = if (LmsAlertType.SubmissionComment in enabled) "&include[]=submission_comments" else ""
        return pages(path + includeComments, forbiddenAsExpired = false).flatMap { item ->
            val assignment = item.text("assignment_id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@flatMap emptyList()
            if (item.text("user_id")?.toLongOrNull() != userId) return@flatMap emptyList()
            val title = item.obj("assignment").text("name") ?: "과제 평가"
            buildList {
                val grade = item.text("grade") ?: item.text("score")
                // Keep hidden grades out of the snapshot. Old Canvas responses may omit posted_at.
                if (LmsAlertType.Grade in enabled && grade != null &&
                    (!item.containsKey("posted_at") || item.text("posted_at") != null)) {
                    val revision = listOf(item.text("graded_at"), item.text("posted_at"), grade).joinToString("|")
                    add(CourseAlertEntry(assignmentAlert(course, assignment, title, LmsAlertType.Grade), revision))
                }
                if (LmsAlertType.SubmissionComment in enabled) {
                    for (entry in (item["submission_comments"] as? JsonArray).orEmpty()) {
                        val comment = entry as? JsonObject ?: continue
                        val commentId = comment.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: continue
                        val author = comment.text("author_id")?.toLongOrNull() ?: continue
                        if (author == userId) continue
                        val alert = assignmentAlert(course, assignment, title, LmsAlertType.SubmissionComment)
                        add(CourseAlertEntry(alert.copy(key = "${alert.key}:$commentId")))
                    }
                }
            }
        }
    }

    suspend fun courseInvitations(courses: List<LmsCourse>): List<CourseAlertEntry> {
        val invitations = pages("/api/v1/users/self/activity_stream?per_page=50", forbiddenAsExpired = false)
        val byId = courses.associateBy { it.course_id }
        return invitations.mapNotNull { item ->
            if (item.text("type") !in setOf("AssessmentRequest", "Conference", "Collaboration")) return@mapNotNull null
            val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val courseId = item.text("course_id")?.toIntOrNull()?.takeIf { it > 0 }
            val title = item.text("title")?.takeIf { it.isNotBlank() } ?: "새 과목 활동 초대"
            CourseAlertEntry(LmsAlert(id.toString(), title, LmsAlertType.Invitation, byId[courseId]?.course_name,
                schoolUrl = if (courseId == null) "$base/" else "$base/courses/$courseId"))
        }
    }

    private fun assignmentAlert(course: LmsCourse, assignment: Long, title: String, type: LmsAlertType) =
        LmsAlert("${course.course_id}:$assignment", title, type, course.course_name,
            LmsCourseItemTarget(course.course_id, LmsCourseItemKind.Assignment, assignment))

    private suspend fun announcementRows(
        courseIds: List<Int>, start: String, cacheable: Boolean,
    ): List<Pair<Int, JsonObject>> {
        suspend fun group(ids: List<Int>): List<Pair<Int, JsonObject>> {
            val contexts = ids.joinToString("") { "&context_codes[]=course_$it" }
            return pages("/api/v1/announcements?per_page=100&start_date=${encode(start)}$contexts",
                forbiddenAsExpired = false, cacheable = cacheable).map { item ->
                val course = item.text("context_code")?.takeIf { it.startsWith("course_") }
                    ?.substringAfter('_')?.toIntOrNull()
                    ?: ids.singleOrNull()
                    ?: error("LMS 공지의 과목을 확인하지 못했습니다.")
                check(course in ids) { "LMS 공지의 과목이 조회 범위에 속하지 않습니다." }
                course to item
            }
        }
        return courseIds.distinct().sorted().chunked(50).flatMap { ids ->
            try { group(ids) }
            catch (e: LmsFetchFailed) {
                if (ids.size == 1 || e.status !in setOf(400, 403, 414)) throw e
                ids.flatMap { group(listOf(it)) }
            }
        }
    }

    suspend fun readCourses(): DeviceLmsData {
        val records = activeCourseRecords()
        val courses = DeviceLmsData(records.mapNotNull(::toCourse), emptyList())
        return try { courses.withFavoriteIds(courseFavoriteIds(records)) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { courses }
    }

    suspend fun read(
        studentId: String, previous: DeviceLmsData? = null, now: Instant = Instant.now(),
        onCourses: (List<LmsCourse>) -> Unit = {},
    ): DeviceLmsData {
        val observedAt = now.toEpochMilli()
        verify(studentId)
        val records = activeCourseRecords()
        val courses = records.mapNotNull(::toCourse)
        onCourses(courses)
        val today = now.atOffset(ZoneOffset.UTC).toLocalDate()
        val tasks = linkedMapOf<String, LmsTask>()
        val roster = DeviceLmsData(courses, emptyList())
        previous?.withRefreshedCourses(roster)?.tasks.orEmpty().forEach { task ->
            val key = task.external_id
            if (key != null && task.task_type in setOf("assignment", "quiz")) tasks[key] = task
        }
        val windowStart = today.minusDays(14)
        val oldest = windowStart.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val cursor = previous?.announcementSyncedAt
        val lastReconciled = previous?.announcementReconciledAt
        val courseIds = courses.map { it.course_id }
        val incremental = previous != null && cursor != null && cursor in oldest..observedAt &&
            lastReconciled != null && observedAt - lastReconciled in 0 until ChronoUnit.DAYS.duration.toMillis() &&
            previous.courses.map { it.course_id }.toSet() == courseIds.toSet()
        val start = if (incremental) {
            // Inclusive whole-second boundary: repeats are merged by the school's announcement ID.
            Instant.ofEpochMilli(checkNotNull(cursor)).truncatedTo(ChronoUnit.SECONDS).toString()
        } else windowStart.toString()
        if (incremental) {
            previous.tasks.filter { it.external_id?.startsWith("announcement:") == true &&
                (it.activity_at ?: oldest) >= oldest }.forEach { tasks[checkNotNull(it.external_id)] = it }
        }
        for ((courseId, item) in announcementRows(courseIds, start, cacheable = !incremental)) {
            val posted = item.text("posted_at")
            val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: continue
            val url = item.text("html_url")?.takeIf { schoolUrl(it) != null } ?: "$base/courses/$courseId/discussion_topics/$id"
            val key = "announcement:$id"
            val old = tasks[key]
            tasks[key] = LmsTask(0, "notice", (item.text("title") ?: "LMS 항목").take(2000),
                course_name = (courses.firstOrNull { it.course_id == courseId }?.course_name ?: old?.course_name)?.take(200),
                due_date = day(posted) ?: old?.due_date, url = schoolUrl(url) ?: old?.url, external_id = key,
                activity_at = timestamp(posted) ?: old?.activity_at)
        }
        val lms = DeviceLmsData(courses, tasks.values.withLocalTaskIds(), observedAt = observedAt,
            announcementSyncedAt = observedAt, announcementReconciledAt = if (incremental) lastReconciled else observedAt)
        return try { lms.withFavoriteIds(courseFavoriteIds(records)) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { lms }
    }
}

internal fun canvasCsrfToken(cookie: String): String? =
    cookie.split(';').firstNotNullOfOrNull { part ->
        part.trim().takeIf { it.startsWith("_csrf_token=") }?.substringAfter('=')?.let {
            runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrNull()?.takeIf { token ->
                token.isNotBlank() && token.none { character -> character.isISOControl() }
            }
        }
    }

private val learningItemLink = Regex(
    """https?://knulms\.kongju\.ac\.kr/courses/([1-9][0-9]*)/modules/items/([1-9][0-9]*)(?=[?\s"'<>]|$)""",
)

private fun couldBeLearningRegistration(subject: String): Boolean =
    subject.trim().endsWith("등록되었습니다.") ||
        Regex("""새\s*학습\s*요소\s*등록\s*알림""").containsMatchIn(subject)

internal fun learningRegistrationAlert(subject: String, body: String, courses: List<LmsCourse>): LmsAlert? {
    if (subject.isNotBlank() && !couldBeLearningRegistration(subject)) return null
    if (!Regex("""학습\s*요소\s*바로가기""").containsMatchIn(body)) return null
    val match = learningItemLink.find(body) ?: return null
    val courseId = match.groupValues[1].toIntOrNull() ?: return null
    val itemId = match.groupValues[2].toLongOrNull() ?: return null
    val title = subject.substringAfter("] '", "").substringBeforeLast("'").ifBlank { subject.ifBlank { "새 학습요소" } }.take(200)
    val courseName = courses.firstOrNull { it.course_id == courseId }?.course_name
    return LmsAlert("learning:$courseId:$itemId", title, LmsAlertType.LearningItem, courseName,
        LmsCourseItemTarget(courseId, LmsCourseItemKind.Learning, itemId))
}
