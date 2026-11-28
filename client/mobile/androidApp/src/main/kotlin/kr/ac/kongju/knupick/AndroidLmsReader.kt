package kr.ac.kongju.knupick

import android.webkit.CookieManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

internal class LmsSessionExpired : Exception("LMS 로그인이 만료되었습니다. 앱에서 LMS를 다시 동기화해주세요.")
internal class LmsFetchFailed(val status: Int) : Exception("LMS 조회 실패 ($status)")

internal data class LmsAlert(
    val key: String,
    val title: String,
    val type: LmsAlertType,
    val courseName: String? = null,
    val target: LmsCourseItemTarget? = null,
    val schoolUrl: String? = null,
) {
    val opensInbox: Boolean get() = type in listOf(
        LmsAlertType.Message, LmsAlertType.ConversationAdded, LmsAlertType.ConversationCreated,
    )
}

internal data class CourseAlertEntry(val alert: LmsAlert, val revision: String = "")

/** Activity-free Canvas GET requests using this app's own school login cookies. */
internal class AndroidLmsReader(
    private val client: HttpClient = HttpClient(OkHttp) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 25000; connectTimeoutMillis = 10000; socketTimeoutMillis = 25000 }
    },
    private val readCache: AndroidCanvasReadCache? = null,
    private val sessionCookie: suspend (String) -> String? = { url ->
        withContext(Dispatchers.Main) { CookieManager.getInstance().getCookie(url) }
    },
) {
    private val base = URI("https://knulms.kongju.ac.kr")
    private var canvasUserId: Long? = null
    private var canvasUserName: String? = null
    private var useReadCache = false
    private val json = Json { ignoreUnknownKeys = true }
    fun close() = client.close()
    private fun target(path: String): URI = base.resolve(path).also {
        require(it.scheme == "https" && it.host == base.host && it.port in listOf(-1, 443) &&
            it.rawUserInfo == null && it.fragment == null &&
            (it.path.startsWith("/api/v1/") || it.path.startsWith("/learningx/api/v1/")))
    }
    private suspend fun get(
        path: String, forbiddenAsExpired: Boolean = true, cacheable: Boolean = false,
    ): Pair<JsonElement, String?> {
        val url = target(path).toString()
        val cookie = sessionCookie(url)
        if (cookie.isNullOrBlank()) throw LmsSessionExpired()
        val learningx = URI(url).path.startsWith("/learningx/api/v1/")
        val learningxToken = if (learningx) cookie.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("xn_api_token=") }?.substringAfter('=') else null
        if (learningx && learningxToken.isNullOrBlank()) throw LmsSessionExpired()
        val cache = readCache?.takeIf { useReadCache && cacheable && !learningx }
        val cached = cache?.read(url)
        val response = client.get(url) {
            header(HttpHeaders.Cookie, cookie)
            header(HttpHeaders.Accept, "application/json")
            // LearningX validates the module-builder context. Match the
            // first-party web client context that is already used by the
            // server-side LMS reader; Canvas accepts the ordinary root page.
            header(HttpHeaders.Referrer, if (learningx) "$base/learningx/lti/modulebuilder" else "$base/")
            if (learningxToken != null) header(HttpHeaders.Authorization, "Bearer $learningxToken")
            cached?.let { header(HttpHeaders.IfNoneMatch, it.etag) }
        }
        if (response.status.value in listOf(301, 302, 303, 307, 308, 401) ||
            (forbiddenAsExpired && response.status.value == 403)) throw LmsSessionExpired()
        val unchanged = response.status.value == 304 && cached != null
        if (!response.status.isSuccess() && !unchanged) throw LmsFetchFailed(response.status.value)
        response.headers.getAll(HttpHeaders.SetCookie)?.let { cookies ->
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
            next = link?.let { Regex("<([^>]+)>\\s*;\\s*rel=\"next\"").find(it)?.groupValues?.get(1) }
        }
        require(next == null) { "LMS 페이지 수가 너무 많습니다." }
        return values
    }
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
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
        useReadCache = false
        val profile = get("/api/v1/users/self/profile").first.jsonObject
        val identity = listOf("login_id", "sis_user_id", "integration_id").mapNotNull { profile.text(it)?.trim()?.takeIf(String::isNotEmpty) }.firstOrNull()
        if (identity != studentId) throw LmsSessionExpired()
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

    private suspend fun writeCanvas(path: String, verb: HttpMethod, label: String): JsonObject {
        val url = target(path).toString()
        val cookie = sessionCookie(url)
            ?.takeIf { it.isNotBlank() } ?: throw LmsSessionExpired()
        val csrfToken = canvasCsrfToken(cookie) ?: throw LmsSessionExpired()
        val response = client.request(url) {
            method = verb
            header(HttpHeaders.Cookie, cookie)
            header(HttpHeaders.Accept, "application/json")
            header(HttpHeaders.Origin, base.toString())
            header(HttpHeaders.Referrer, "$base/")
            header("X-CSRF-Token", csrfToken)
            if (verb == HttpMethod.Post) {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
        }
        if (response.status.value in listOf(301, 302, 303, 307, 308, 401)) throw LmsSessionExpired()
        if (!response.status.isSuccess()) {
            throw IllegalArgumentException("학교 LMS에서 $label 요청을 처리하지 못했습니다. (${response.status.value})")
        }
        val body = response.bodyAsText().replaceFirst(Regex("^while\\s*\\(\\s*1\\s*\\)\\s*;\\s*"), "")
        return runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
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
            val tabs = try {
                pages("/api/v1/courses/$courseId/tabs?include[]=external&per_page=100", forbiddenAsExpired = false)
            } catch (error: LmsFetchFailed) {
                if (error.status in listOf(403, 404)) continue
                throw error
            }
            val weekly = tabs.firstOrNull {
                it.text("label")?.filterNot(Char::isWhitespace) in listOf("주차학습", "주차별학습")
            }
            val launch = schoolUrl(weekly?.text("html_url"))?.takeIf {
                URI(it).path.matches(Regex("/courses/$courseId/external_tools/[0-9]+"))
            }
            if (launch != null) return launch
        }
        return null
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
    suspend fun courseContent(courseId: Int, requireLearningDetails: Boolean = false): LmsCourseContent {
        require(courseId > 0)
        val learningx = try {
            val result = get("/learningx/api/v1/courses/$courseId/modules?include_detail=true").first
            val array = result as? JsonArray ?: (result as? JsonObject)?.let { obj ->
                listOf("modules", "data", "items", "result").firstNotNullOfOrNull { obj[it] as? JsonArray }
            }
            requireNotNull(array) { "학교 강의 목록 형식을 확인하지 못했습니다." }
            array.map { it.jsonObject }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: LmsSessionExpired) { if (requireLearningDetails) throw e else null }
        // LearningX's detail endpoint is not uniformly available for every
        // course/session. Canvas exposes the same module launch items, so a
        // rejected LearningX response must fall through rather than failing
        // the whole course screen.
        catch (e: LmsFetchFailed) { if (requireLearningDetails) throw e else null }
        catch (e: IllegalArgumentException) { if (requireLearningDetails) throw e else null }
        if (learningx != null) return LmsCourseContent(courseId, learningx.mapIndexed { index, module ->
            val locked = module.flag("locked_for_user")
            val items = (module["module_items"] as? JsonArray).orEmpty().mapNotNull { element ->
                val item = element.jsonObject
                val id = item.text("module_item_id")?.takeIf { Regex("[1-9][0-9]*").matches(it) } ?: return@mapNotNull null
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
                    externalTool = learningxItem)
            }
            LmsLearningModule(module.text("id") ?: module.text("module_id") ?: "module_$index",
                module.text("title") ?: "학습 단원 ${index + 1}", items, locked)
        })
        // Canvas also provides the original module launch URLs when LearningX's session is not available.
        val modules = pages("/api/v1/courses/$courseId/modules?include[]=items&include[]=content_details&per_page=100")
        return LmsCourseContent(courseId, modules.mapIndexed { index, module ->
            val id = module.text("id") ?: return@mapIndexed LmsLearningModule("module_$index", "학습 단원 ${index + 1}", emptyList())
            val embedded = (module["items"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
            val items = if ((module.text("items_count")?.toIntOrNull() ?: 0) > embedded.size)
                pages("/api/v1/courses/$courseId/modules/$id/items?include[]=content_details&per_page=100") else embedded
            val locked = module.text("state") == "locked"
            LmsLearningModule(id, module.text("name") ?: "학습 단원 ${index + 1}", items.mapNotNull { item ->
                val itemId = item.text("id")?.takeIf { Regex("[1-9][0-9]*").matches(it) } ?: return@mapNotNull null
                val kind = when (item.text("type")) { "Assignment" -> "assignment"; "Quiz" -> "quiz"; "File" -> "file"; "SubHeader" -> "heading"; else -> "material" }
                LmsLearningItem(itemId, item.text("title") ?: "학습 항목",
                    if (kind == "heading") null else "$base/courses/$courseId/modules/items/$itemId", kind,
                    completed = item.obj("completion_requirement").boolean("completed"),
                    dueAt = item.obj("content_details").text("due_at"), locked = locked || item.obj("content_details").flag("locked_for_user"),
                    externalTool = item.text("type") == "ExternalTool")
            }, locked)
        })
    }

    suspend fun pendingLectures(course: LmsCourse): List<LmsTask> {
        // Canvas module links can load while attendance deadlines are unavailable.
        // Only a successful detail read may replace the stored lecture list.
        val content = courseContent(course.course_id, requireLearningDetails = true)
        return content.modules.flatMap { module ->
            module.items.mapNotNull { item ->
                val isLecture = item.kind == "video" || (item.kind == "material" && item.externalTool && item.completed == false)
                if (!isLecture || item.completed == true || item.attendance == "attendance") return@mapNotNull null
                val due = item.dueAt ?: return@mapNotNull null
                LmsTask(
                    id = 0, task_type = "lecture", title = "${module.title} · ${item.title}",
                    course_name = course.course_name, due_date = day(due), url = item.url,
                    external_id = "lecture_item:${course.course_id}:${item.id}", due_at = timestamp(due),
                )
            }
        }.distinctBy { it.external_id }
    }

    suspend fun courseAssignments(courseId: Int): List<LmsAssignmentGroup> {
        require(courseId > 0)
        val coursePath = "/api/v1/courses/$courseId"
        val groups = pages("$coursePath/assignment_groups?per_page=100", forbiddenAsExpired = false)
        val assignments = pages("$coursePath/assignments?include[]=submission&per_page=100", forbiddenAsExpired = false)
        val deadline = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm").withZone(ZoneId.of("Asia/Seoul"))
        val byGroup = assignments.mapNotNull { item ->
            val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = item.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (item.boolean("published") == false) return@mapNotNull null
            val submission = item.obj("submission")
            val workflow = submission.text("workflow_state")
            val status = when {
                submission.flag("excused") -> LmsSubmissionStatus.Excused
                submission.flag("missing") -> LmsSubmissionStatus.Missing
                workflow == "graded" -> LmsSubmissionStatus.Graded
                workflow in listOf("submitted", "pending_review") || submission.text("submitted_at") != null ->
                    LmsSubmissionStatus.Submitted
                workflow == "unsubmitted" && (item["submission_types"] as? JsonArray)?.any {
                    (it as? JsonPrimitive)?.contentOrNull in setOf(
                        "online_upload", "online_text_entry", "online_url", "media_recording", "student_annotation", "online_quiz"
                    )
                } == true -> LmsSubmissionStatus.Unsubmitted
                else -> null
            }
            val dueAt = item.text("due_at")?.let { runCatching { deadline.format(Instant.parse(it)) }.getOrNull() }
            val url = schoolUrl(item.text("html_url"))?.takeIf { URI(it).path.startsWith("/courses/$courseId/") }
                ?: "$base/courses/$courseId/assignments/$id"
            val assignment = LmsAssignment(id, title, url, dueAt, item.text("points_possible")?.toDoubleOrNull(), status)
            item.text("assignment_group_id")?.toLongOrNull() to assignment
        }.distinctBy { it.second.id }.groupBy({ it.first }, { it.second }).toMutableMap()

        val result = groups.sortedBy { it.text("position")?.toIntOrNull() ?: Int.MAX_VALUE }.mapNotNull { group ->
            val id = group.text("id")?.toLongOrNull() ?: return@mapNotNull null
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
            forbiddenAsExpired = false).mapNotNull { item ->
            val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = item.text("title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val posted = item.text("posted_at")?.let { runCatching { date.format(Instant.parse(it)) }.getOrNull() }
            LmsCourseAnnouncement(id, title, posted, "$base/courses/$courseId/discussion_topics/$id")
        }.distinctBy { it.id }
    }

    suspend fun inboxAlerts(
        since: Long, courses: List<LmsCourse>, enabled: Set<LmsAlertType> = LmsAlertType.entries.toSet(),
    ): List<LmsAlert> {
        val conversations = pages("/api/v1/conversations?per_page=50", forbiddenAsExpired = false) { page ->
            page.any { (timestamp(it.text("last_message_at")) ?: Long.MIN_VALUE) >= since }
        }
        return conversations.mapNotNull { item ->
            val id = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val sentAt = timestamp(item.text("last_message_at"))?.takeIf { it >= since } ?: return@mapNotNull null
            val properties = item["properties"] as? JsonArray
            val ownMessage = properties.orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == "last_author" }
            val count = item.text("message_count")?.toIntOrNull() ?: 1
            val subject = item.text("subject")?.trim()?.takeIf { it.isNotEmpty() }
            val couldBeLearning = !ownMessage && subject.orEmpty().endsWith("등록되었습니다.")
            val checkMembership = !ownMessage && LmsAlertType.ConversationAdded in enabled
            val detail = if (couldBeLearning || checkMembership) {
                get("/api/v1/conversations/$id?auto_mark_as_read=false", forbiddenAsExpired = false).first.jsonObject
            } else null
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
            LmsAlert("conversation:$id:$sentAt", subject?.take(200) ?: type.title, type, courseName)
        }
    }

    suspend fun courseDeadlines(course: LmsCourse): List<CourseAlertEntry> =
        pages("/api/v1/courses/${course.course_id}/assignments?per_page=100",
            forbiddenAsExpired = false).mapNotNull { item ->
            val assignment = item.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = item.text("name") ?: return@mapNotNull null
            if (item.boolean("published") == false) return@mapNotNull null
            val revision = when (val deadline = item["due_at"]) {
                JsonNull -> "-"
                is JsonPrimitive -> timestamp(deadline.contentOrNull)?.toString() ?: return@mapNotNull null
                else -> return@mapNotNull null
            }
            CourseAlertEntry(assignmentAlert(course, assignment, title, LmsAlertType.DueDateChange), revision)
        }

    suspend fun courseFiles(course: LmsCourse): List<CourseAlertEntry> =
        courseContent(course.course_id).modules.filterNot { it.locked }.flatMap { module ->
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

    suspend fun readTodo(courses: List<LmsCourse>, now: Instant = Instant.now()): List<LmsTask> =
        readTaskRows(courses, now.atOffset(ZoneOffset.UTC).toLocalDate(), includeDiscussions = false).values.toList()

    private suspend fun readTaskRows(
        courses: List<LmsCourse>, today: LocalDate, includeDiscussions: Boolean,
    ): MutableMap<String, LmsTask> {
        val names = courses.associate { it.course_id to it.course_name }
        val tasks = linkedMapOf<String, LmsTask>()
        fun add(key: String, type: String, title: String?, courseId: String?, due: String?, url: String?,
                done: Boolean = false, courseName: String? = null, activity: String? = null, submitted: Boolean? = null) {
            val old = tasks[key]
            tasks[key] = LmsTask(id = 0, external_id = key, task_type = type,
                title = (title ?: "LMS 항목").take(2000),
                course_name = (courseName ?: names[courseId?.toIntOrNull()] ?: old?.course_name)?.take(200),
                due_date = day(due) ?: old?.due_date, url = schoolUrl(url) ?: old?.url, is_done = done,
                activity_at = timestamp(activity) ?: old?.activity_at,
                due_at = if (type == "notice") null else timestamp(due) ?: old?.due_at,
                is_submitted = submitted ?: old?.is_submitted)
        }
        pages("/api/v1/users/self/todo?per_page=100").forEach { item ->
            val a = item.obj("assignment"); val url = a.text("html_url") ?: item.text("html_url")
            add(a.text("id")?.let { "assignment:$it" } ?: "todo:${url ?: item.text("type") ?: item.text("title")}",
                "assignment", a.text("name") ?: item.text("title"), item.obj("course").text("id") ?: a.text("course_id"),
                a.text("due_at"), url, courseName = item.obj("course").text("name"),
                activity = a.text("unlock_at") ?: a.text("created_at"),
                submitted = false.takeIf { item.text("type") == "submitting" })
        }
        // Stable window during the day so unchanged planner responses can be validated.
        val plannerStart = today.minusDays(7).atStartOfDay().toInstant(ZoneOffset.UTC)
        val plannerEnd = today.plusDays(46).atStartOfDay().toInstant(ZoneOffset.UTC)
        pages("/api/v1/planner/items?per_page=100&start_date=${encode(plannerStart.toString())}&end_date=${encode(plannerEnd.toString())}").forEach { item ->
            val type = item.text("plannable_type").orEmpty().lowercase()
            val taskType = when {
                type == "quiz" -> "quiz"
                type == "assignment" || type == "sub_assignment" -> "assignment"
                includeDiscussions && type.contains("discussion") -> "notice"
                else -> return@forEach
            }
            val p = item.obj("plannable"); val url = item.text("html_url") ?: p.text("html_url")
            val key = if (type == "assignment" && item.text("plannable_id") != null) "assignment:${item.text("plannable_id")}" else
                "planner:${item.text("plannable_id") ?: item.text("id") ?: url ?: item.text("title") }"
            val submission = item.obj("submissions")
            val submitted = submission.boolean("submitted") ?: false.takeIf { submission.flag("missing") }
            add(key, taskType, item.text("title") ?: p.text("title") ?: p.text("name"),
                item.text("course_id") ?: p.text("course_id"), p.text("due_at") ?: item.text("plannable_date") ?: item.text("todo_date"), url,
                item.obj("planner_override").flag("marked_complete") || submitted == true || submission.flag("excused"),
                item.text("context_name"), activity = p.text("posted_at") ?: p.text("unlock_at") ?: p.text("created_at"),
                submitted = submitted)
        }
        return tasks
    }

    suspend fun read(studentId: String, previous: DeviceLmsData? = null, now: Instant = Instant.now()): DeviceLmsData {
        val observedAt = now.toEpochMilli()
        verify(studentId)
        val records = activeCourseRecords()
        val courses = records.mapNotNull(::toCourse)
        val today = now.atOffset(ZoneOffset.UTC).toLocalDate()
        val tasks = readTaskRows(courses, today, includeDiscussions = true)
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

internal fun learningRegistrationAlert(subject: String, body: String, courses: List<LmsCourse>): LmsAlert? {
    if (!subject.endsWith("등록되었습니다.") || "학습요소 바로가기" !in body) return null
    val match = learningItemLink.find(body) ?: return null
    val courseId = match.groupValues[1].toIntOrNull() ?: return null
    val itemId = match.groupValues[2].toLongOrNull() ?: return null
    val title = subject.substringAfter("] '", "").substringBeforeLast("'").ifBlank { subject }.take(200)
    val courseName = courses.firstOrNull { it.course_id == courseId }?.course_name
    return LmsAlert("learning:$courseId:$itemId", title, LmsAlertType.LearningItem, courseName,
        LmsCourseItemTarget(courseId, LmsCourseItemKind.Learning, itemId))
}
