package kr.ac.kongju.knupick

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kr.ac.kongju.knupick.data.CanvasAccessToken
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** The current school's token belongs to the student, independent of the optional KNU server address. */
internal class AndroidCanvasTokens(context: Context) {
    private val file = AndroidSecretFile(File(context.noBackupFilesDir, "canvas-token.enc"), "knu_pick_canvas_token_v1")
    private val learningXFile = AndroidSecretFile(
        File(context.noBackupFilesDir, "learningx-tokens.enc"), "knu_pick_learningx_tokens_v1",
    )

    fun read(student: String): CanvasAccessToken? = synchronized(guard) {
        runCatching {
            val bytes = file.read(student, 4_096)
            try { Json.decodeFromString<CanvasAccessToken>(bytes.toString(Charsets.UTF_8)) }
            finally { bytes.fill(0) }
        }.getOrNull()
    }

    fun replace(student: String, expected: CanvasAccessToken?, value: CanvasAccessToken?) = synchronized(guard) {
        if (read(student) != expected || value == expected) return@synchronized
        if (value == null) {
            file.delete()
        } else {
            val bytes = Json.encodeToString(CanvasAccessToken.serializer(), value).toByteArray(Charsets.UTF_8)
            try { file.write(student, bytes) } finally { bytes.fill(0) }
        }
        learningXFile.delete()
    }

    fun clear() = synchronized(guard) {
        file.delete()
        learningXFile.delete()
    }

    fun learningXStore(student: String, canvas: CanvasAccessToken): LearningXCredentialStore {
        // Bind the encrypted cache to the exact Canvas credential that launched the course.
        val scope = "learningx\n$student\n${canvas.issuedAt}\n${canvas.token}"
        return object : LearningXCredentialStore {
            override fun launchLock(courseId: Int): Mutex = learningXLaunchLocks.computeIfAbsent(courseId) { Mutex() }

            override fun read(courseId: Int): LearningXCredential? = synchronized(guard) {
                if (this@AndroidCanvasTokens.read(student) != canvas) return@synchronized null
                readLearningX(scope)[courseId]?.let(::LearningXCredential)
            }

            override fun save(courseId: Int, credential: LearningXCredential) = synchronized(guard) {
                if (!credential.isReusable() || this@AndroidCanvasTokens.read(student) != canvas) return@synchronized
                val current = readLearningX(scope).filterValues { LearningXCredential(it).isReusable() }
                writeLearningX(scope, current + (courseId to credential.token))
            }

            override fun discard(courseId: Int, rejected: LearningXCredential) = synchronized(guard) {
                if (this@AndroidCanvasTokens.read(student) != canvas) return@synchronized
                val current = readLearningX(scope)
                if (current[courseId] == rejected.token) writeLearningX(scope, current - courseId)
            }
        }
    }

    private fun readLearningX(scope: String): Map<Int, String> = runCatching {
        val bytes = learningXFile.read(scope, MaxLearningXCacheBytes)
        try { Json.decodeFromString<Map<Int, String>>(bytes.toString(Charsets.UTF_8)) }
        finally { bytes.fill(0) }
    }.getOrDefault(emptyMap())

    private fun writeLearningX(scope: String, credentials: Map<Int, String>) {
        if (credentials.isEmpty()) {
            learningXFile.delete()
            return
        }
        val bytes = Json.encodeToString(credentials).toByteArray(Charsets.UTF_8)
        try {
            if (bytes.size + 29 <= MaxLearningXCacheBytes) learningXFile.write(scope, bytes)
        } catch (_: Exception) {
            // A cache write failure must not interrupt the current school read.
        } finally { bytes.fill(0) }
    }

    private companion object {
        const val MaxLearningXCacheBytes = 512 * 1024
        val guard = Any()
        val learningXLaunchLocks = ConcurrentHashMap<Int, Mutex>()
    }
}

internal fun schoolCanvasReader(
    context: Context, student: String, cache: AndroidCanvasReadCache? = null, weeklyTiming: WeeklyLmsTiming? = null,
    allowWebViewSession: Boolean = true, retryConnection: Boolean = true, isolateSchoolCookies: Boolean = false,
): AndroidLmsReader {
    val tokens = AndroidCanvasTokens(context)
    val credential = tokens.read(student)
    return AndroidLmsReader(client = schoolLmsHttpClient(weeklyTiming, retryConnection), readCache = cache, canvasToken = credential?.token,
        learningXStore = credential?.let { tokens.learningXStore(student, it) },
        onCanvasTokenRejected = { tokens.replace(student, credential, null) },
        weeklyTiming = weeklyTiming, allowWebViewSession = allowWebViewSession, isolateSchoolCookies = isolateSchoolCookies)
}

private const val SettingsUrl = "https://knulms.kongju.ac.kr/profile/settings"

/** Use the school's existing settings form in the verified WebView session. */
@SuppressLint("SetJavaScriptEnabled")
internal suspend fun issueCanvasToken(context: Context): CanvasAccessToken? = withContext(Dispatchers.Main) {
    val browser = WebView(context)
    val host = (context as? Activity)?.findViewById<ViewGroup>(android.R.id.content)
    try {
        val metrics = context.resources.displayMetrics
        browser.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        browser.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            userAgentString = SchoolDesktopUserAgent
        }
        browser.alpha = 0f
        browser.isFocusable = false
        browser.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        host?.addView(browser, 0, ViewGroup.LayoutParams(-1, -1))
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !isCanvasSettings(request.url)
        }
        browser.loadUrl(SettingsUrl)
        withTimeoutOrNull(18_000) {
            while (true) {
                if (browser.url?.let { isCanvasSettings(Uri.parse(it)) } == true) {
                    val result = browser.evaluateTokenForm()
                    if (result != null) {
                        if (!result.startsWith("issued:")) {
                            if (BuildConfig.DEBUG) {
                                val status = result.takeIf {
                                    it in setOf("control_missing", "form_changed", "token_missing", "request_failed", "csrf_rejected") ||
                                        it.matches(Regex("http_[1-5][0-9]{2}"))
                                } ?: "invalid_status"
                                Log.d("KnuLmsSync", "canvas_issue_result=$status")
                            }
                            return@withTimeoutOrNull null
                        }
                        val fields = result.split(':', limit = 3)
                        val issuedAt = fields.getOrNull(1)?.toLongOrNull()
                        val token = fields.getOrNull(2)
                        if (token == null || token.length !in 1..512 || token.any { it !in '!'..'~' } ||
                            issuedAt == null || issuedAt <= 0) {
                            if (BuildConfig.DEBUG) Log.d("KnuLmsSync", "canvas_issue_result=invalid_response")
                            return@withTimeoutOrNull null
                        }
                        return@withTimeoutOrNull CanvasAccessToken(token, issuedAt)
                    }
                }
                delay(250)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    } finally {
        browser.stopLoading()
        host?.removeView(browser)
        browser.destroy()
    }
}

private fun isCanvasSettings(url: Uri): Boolean =
    url.scheme == "https" && url.host == "knulms.kongju.ac.kr" && url.port in listOf(-1, 443) &&
        url.userInfo == null && url.path == "/profile/settings"

private suspend fun WebView.evaluateTokenForm(): String? = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(CanvasTokenForm) { raw ->
        if (continuation.isActive) continuation.resume(
            runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.contentOrNull }.getOrNull(),
        )
    }
}

private val CanvasTokenForm = """
    (() => {
        if (location.origin !== 'https://knulms.kongju.ac.kr' || location.pathname !== '/profile/settings') return null;
        const visible = element => element && element.getClientRects().length && !element.disabled;
        if (window.knuPickTokenSubmitted) return window.knuPickIssuedToken || null;
        const purpose = document.querySelector('#access_token_purpose');
        if (visible(purpose)) {
            const form = purpose.form;
            if (!form || form.method !== 'post' || form.action !== location.origin + '/profile/tokens') return 'form_changed';
            purpose.value = 'KNU Pick';
            const csrf = document.cookie.split(';').map(part => part.trim()).find(part => part.startsWith('_csrf_token='));
            const headers = { Accept: 'application/json', 'X-Requested-With': 'XMLHttpRequest' };
            if (csrf) headers['X-CSRF-Token'] = decodeURIComponent(csrf.slice('_csrf_token='.length));
            window.knuPickTokenSubmitted = true;
            fetch(form.action, {
                method: 'POST', body: new URLSearchParams(new FormData(form)), credentials: 'same-origin', redirect: 'error',
                headers
            }).then(async response => {
                const body = await response.text();
                if (!response.ok) return /authenticity token|invalid csrf/i.test(body) ? 'csrf_rejected' : 'http_' + response.status;
                const payload = JSON.parse(body.replace(/^while\s*\(\s*1\s*\)\s*;\s*/, ''));
                const record = payload.access_token && typeof payload.access_token === 'object' ? payload.access_token : payload;
                const rawToken = [record.visible_token, record.token, payload.access_token]
                    .find(value => typeof value === 'string' && value.trim().length);
                const issuedAt = Date.parse(record.created_at) || Date.parse(response.headers.get('Date')) || Date.now();
                return rawToken ? 'issued:' + String(Math.trunc(issuedAt)) + ':' + rawToken.trim() : 'token_missing';
            }).then(result => { window.knuPickIssuedToken = result; })
                .catch(() => { window.knuPickIssuedToken = 'request_failed'; });
            return null;
        }
        const add = document.querySelector('.add_access_token_link');
        if (visible(add) && add.getAttribute('aria-disabled') !== 'true') add.click();
        else if (document.readyState === 'complete') return 'control_missing';
        return null;
    })()
""".trimIndent()
