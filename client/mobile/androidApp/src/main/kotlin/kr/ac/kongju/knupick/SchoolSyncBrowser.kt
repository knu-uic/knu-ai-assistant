package kr.ac.kongju.knupick

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.webkit.*
import android.widget.FrameLayout
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.AcademicField
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.DevicePortalCodec
import kr.ac.kongju.knupick.data.DevicePortalData
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalWriteStage
import kr.ac.kongju.knupick.data.SchoolPasswordMismatchMessage
import kr.ac.kongju.knupick.data.SchoolPortalLoginRequired
import kr.ac.kongju.knupick.data.TimetableTerm
import kr.ac.kongju.knupick.data.withLocalTaskIds
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.time.Clock

internal class SchoolCredentialsRejected(passwordMismatch: Boolean = false) : SchoolPortalLoginRequired(
    if (passwordMismatch) SchoolPasswordMismatchMessage else "학교 포털이 로그인 정보를 거절했습니다. 학번과 비밀번호를 확인해 주세요.",
)

internal val schoolLoginHosts = setOf("portal.kongju.ac.kr", "login.kongju.ac.kr", "kncu.kongju.ac.kr")
internal const val SchoolDesktopUserAgent =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"

internal fun isSchoolPasswordMismatch(url: String, message: String): Boolean {
    val source = url.toUri()
    if (source.scheme != "https" || source.host !in schoolLoginHosts) return false
    val text = message.filterNot(Char::isWhitespace)
    return "비밀번호" in text && listOf("일치하지", "틀렸", "잘못되", "오류횟수").any { it in text }
}
internal open class SchoolPortalInterrupted(message: String) : IllegalArgumentException(message)
internal class SchoolPortalSessionExpired : SchoolPortalInterrupted("학교 포털 로그인이 만료되었습니다.")
internal class PortalBoardWriteRejected(message: String, val beforeWrite: Boolean = false) : IllegalArgumentException(message)

internal class PortalStageReload {
    private val retried = mutableSetOf<String>()
    private var stage: String? = null
    private var progress: String? = null
    private var changedAt = 0L

    fun shouldReload(stage: String, progress: String, now: Long, stallMs: Long = 12_000L): Boolean {
        if (stage != this.stage || progress != this.progress) {
            this.stage = stage
            this.progress = progress
            changedAt = now
        }
        return now - changedAt >= stallMs && retried.add(stage)
    }
}

/** School SSO and collection use the app's WebView session, including in the periodic worker. */
internal class SchoolSyncBrowser(
    private val context: Context,
    private val server: String,
    private val request: AndroidPortalClient.Request,
    private val session: SchoolPortalSession? = null,
    private val verifiedWhileConnecting: Boolean = false,
) {
    @Volatile var ownedSession: SchoolPortalSession? = null
        private set
    private val pendingPopups = mutableMapOf<WebView, Set<SchoolSyncBrowser>>()
    private val operationId = java.util.UUID.randomUUID().toString()
    private var counselingMenuNumber = 0
    private val activity = context as? Activity
    private val draft = request.boardDraft
    private val report = request.reportDraft
    private val question = request.questionTarget
    private val counseling = request.counseling?.let(::SchoolCounselingFlow)
    @Volatile private var reportBrowser: WebView? = null
    @Volatile private var writeBrowser: WebView? = null
    private var writeDocument: Long? = null
    private var draftTarget: JSONObject? = null
    private var boardState: String? = null
    private val stageReload = PortalStageReload()
    private val readingEclassLists get() = draft == null && report == null && question == null
    private var questionContext: JSONObject? = null
    private val lmsAuthOnly = request.kind in listOf("login", "lms_reconnect")
    private val handler = Handler(Looper.getMainLooper())
    private val browsers = mutableListOf<WebView>()
    private val documents = mutableMapOf<WebView, Long>()
    private val loginAttempts = mutableSetOf<WebView>()
    private val academicWindows = mutableSetOf<WebView>()
    private var reusablePortal: Pair<WebView, Long>? = null
    private lateinit var hiddenHost: FrameLayout
    private lateinit var container: FrameLayout
    private lateinit var script: String
    private lateinit var lmsScript: String
    private lateinit var counselingScript: String
    private lateinit var specs: JSONObject
    private val collected = JSONObject()
    private var warnings = JSONArray()
    private var stage = 0
    private var stageStarted = 0L
    private var opened = false
    private var academicCallbackTimeouts = 0
    private var portalRead: Job? = null
    private var loginSubmitted = false
    private var lmsBrowser: WebView? = null
    private var lmsStarted = false
    private var canvasRead: Job? = null
    private var canvasSnapshot: DeviceLmsData? = null
    private var learningxOpened = false
    private var learningxBrowser: WebView? = null
    private var learningxDiscovery: Job? = null
    private var boardPreparation: Job? = null
    private var learningxStarted = 0L
    private var previousLearningxToken: String? = null
    private var lmsLoginSubmitted = false
    private var syncPhase: String? = null
    private var phaseStartedAt = 0L
    private var closed = false
    private val isFinishing get() = closed || activity?.isFinishing == true
    private val isDestroyed get() = closed || activity?.isDestroyed == true
    private val stages = listOf(
        Triple("학적정보", SchoolPortalSessions.Profile, "WHHHJV0210"),
        Triple("시간표", SchoolPortalSessions.Timetable, "WHHSKV0580"),
        Triple("성적분포", SchoolPortalSessions.GradeDistribution, "WHHSJV0275"),
        Triple("누적성적", SchoolPortalSessions.CumulativeGrades, "WHHSJV0270"),
        Triple("취득학점", SchoolPortalSessions.Graduation, "WHHJUV0910"),
    )
    private val academicFieldKeys = listOf("profile", "timetable", "grade_distribution", "cumulative_grades", "graduation_credits")
    private val academicObservedAt = mutableMapOf<Int, Long>()

    // The extraction script uses these original indexes even for partial syncs.
    private fun sectionStages(section: PortalAcademicSection) =
        AcademicField.entries.mapIndexedNotNull { index, field -> index.takeIf { field in section.fields } }
    private val initialAcademicSection = request.academicBatch?.section ?: request.academicSection
    private val cachedAcademicProfile = request.previous?.takeIf {
        it.student_id == request.studentId && it.name.isNotBlank() && it.major.isNotBlank() && it.year in 0..12
    }
    private val requestedStages = mutableListOf<Int>().apply {
        if (request.kind == "portal_session") return@apply
        request.academicFields?.let { fields ->
            AcademicField.entries.forEachIndexed { index, field -> if (field in fields) add(index) }
            return@apply
        }
        if ((initialAcademicSection == null || cachedAcademicProfile == null) && counseling == null) add(0)
        if (request.kind !in listOf("profile", "counseling", "portal_session")) {
            addAll(initialAcademicSection?.let(::sectionStages) ?: (1 until stages.size))
        }
    }
    private val readingAcademicPortal get() =
        request.kind == "portal_session" || (request.kind in listOf("portal", "all", "profile") && stage < requestedStages.size)
    private val readingInitialLms get() = request.kind == "lms" && request.initialSync != null

    private fun invalidateReusedPortal(view: WebView) {
        if (view === reusablePortal?.first) reusablePortal = null
    }

    private fun startPhase(phase: String) {
        if (!BuildConfig.DEBUG || syncPhase == phase) return
        syncPhase = phase
        phaseStartedAt = SystemClock.elapsedRealtime()
        android.util.Log.d("KnuPortalSync", "phase=$phase event=start kind=${request.kind} reuse=${request.reuseAcademicPortal}")
    }

    private fun finishPhase(outcome: String) {
        val phase = syncPhase ?: return
        syncPhase = null
        android.util.Log.d("KnuPortalSync",
            "phase=$phase event=end kind=${request.kind} outcome=$outcome elapsed_ms=${SystemClock.elapsedRealtime() - phaseStartedAt}")
    }

    fun start() {
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
            "started kind=${request.kind} section=${request.academicBatch?.section ?: request.academicSection} background=true")
        request.result.invokeOnCompletion { error ->
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "result_finished kind=${request.kind} error=${error?.javaClass?.simpleName}")
            handler.post { if (ownedSession == null) close() }
        }
        script = context.assets.open("portal-extraction.js").bufferedReader().use { it.readText() }
        if (counseling != null) {
            counselingScript = context.assets.open("counseling-extraction.js").bufferedReader().use { it.readText() }
        }
        if (request.kind in listOf("login", "lms", "lms_reconnect", "all")) {
            lmsScript = context.assets.open("lms-extraction.js").bufferedReader().use { it.readText() }
        }
        if (requestedStages.isNotEmpty() || request.academicBatch != null) {
            specs = JSONObject(context.assets.open("portal-extraction-spec.json").bufferedReader().use { it.readText() })
        }
        hiddenHost = object : FrameLayout(context) {
            override fun onInterceptTouchEvent(event: MotionEvent) = true
            override fun onTouchEvent(event: MotionEvent) = false
        }.apply {
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        container = FrameLayout(context)
        hiddenHost.addView(container, FrameLayout.LayoutParams(-1, -1))
        // Keep a real viewport and running JS, behind the app without intercepting touch or focus.
        mount(activity)
        if (session != null) {
            if (!session.valid) { expireAcademicPortal(); return }
            browsers.add(session.browser)
            documents[session.browser] = 1
            session.readers.add(this)
            if (report != null) session.reportReader = this
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "tab_request event=start kind=${request.kind} section=${request.academicSection} session=${session.id}")
            counseling?.begin()
        }
        stageStarted = SystemClock.elapsedRealtime()
        fun start() {
            if (isFinishing || request.result.isCompleted) return
            when (request.kind) {
                "login", "lms", "lms_reconnect" -> stage = requestedStages.size
                else -> {
                    if (readingAcademicPortal) startPhase("academic")
                    if (session == null) createBrowser().loadUrl("https://portal.kongju.ac.kr/index.jsp")
                }
            }
            tick()
        }
        start()
    }

    fun mount(activity: Activity?) {
        if (!::hiddenHost.isInitialized || closed) return
        val parent = activity?.findViewById<ViewGroup>(android.R.id.content)
        if (hiddenHost.parent !== parent) {
            (hiddenHost.parent as? ViewGroup)?.removeView(hiddenHost)
            parent?.addView(hiddenHost, 0, ViewGroup.LayoutParams(-1, -1))
        }
    }

    fun endSession(error: Exception = SchoolPortalSessionExpired()) {
        if (!closed && !request.result.isCompleted) request.result.completeExceptionally(error)
    }

    private fun finish() = close()

    private fun allowed(url: String?): Boolean {
        val uri = Uri.parse(url ?: return false)
        return uri.scheme == "https" && (uri.host == "kongju.ac.kr" || uri.host?.endsWith(".kongju.ac.kr") == true)
    }
    private fun fail(message: String, error: Exception = IllegalArgumentException(message)) {
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "failed kind=${request.kind} reason=$message")
        ownedSession?.let { it.invalidate(); return }
        if (!request.result.isCompleted) request.result.completeExceptionally(error)
        finish()
    }

    private fun interruptAcademicPortal(message: String) = fail(message, SchoolPortalInterrupted(message))
    private fun expireAcademicPortal() {
        val error = SchoolPortalSessionExpired()
        fail(requireNotNull(error.message), error)
    }
    private fun expiredPortalSession(message: String) = "만료" in message && ("세션" in message || "로그인" in message)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createBrowser(): WebView {
        val browser = WebView(context)
        documents[browser] = 0
        browser.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        browser.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            allowFileAccess = false; allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true); javaScriptCanOpenWindowsAutomatically = true
            useWideViewPort = true; loadWithOverviewMode = true
            userAgentString = SchoolDesktopUserAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)
        installClients(browser)
        addBrowserView(browser)
        return browser
    }

    private fun sharedRoot(view: WebView) = ownedSession?.takeIf { it.browser === view }

    private fun installClients(browser: WebView) {
        browser.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                sharedRoot(view)?.let { it.invalidate(); return }
                if (view in pendingPopups) {
                    if (url == null || url == "about:blank") return
                    val candidates = pendingPopups.getValue(view)
                    val reader = ownedSession?.readers?.singleOrNull { it in candidates && it.acceptsPopup(url) }
                    if (reader == null) {
                        handler.post { if (pendingPopups.remove(view) != null) discardBrowser(view) }
                    } else {
                        pendingPopups.remove(view)
                        browsers.remove(view)
                        documents.remove(view)
                        container.removeView(view)
                        reader.documents[view] = 0
                        reader.installClients(view)
                        reader.addBrowserView(view)
                        view.webViewClient.onPageStarted(view, url, favicon)
                    }
                    return
                }
                documents[view] = (documents[view] ?: 0) + 1
                if (readingAcademicPortal && allowed(url)) academicCallbackTimeouts = 0
                if (view === lmsBrowser) lmsStarted = false
                if (view === reportBrowser && request.writeDispatched) {
                    request.result.complete(AndroidPortalClient.Result())
                    return
                }
                if (BuildConfig.DEBUG && request.kind == "eclass" && allowed(url)) {
                    android.util.Log.d("KnuPortalSync", "boards_navigation host=" + Uri.parse(url).host)
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (allowed(request.url.toString()) || request.url.toString() == "about:blank") return false
                if (request.isForMainFrame && view !== learningxBrowser) {
                    if (view in academicWindows) invalidateReusedPortal(view)
                    else fail("학교 외부 페이지로 이동하여 동기화를 중단했습니다.")
                }
                return true
            }
            override fun shouldInterceptRequest(view: WebView, navigation: WebResourceRequest): WebResourceResponse? {
                val portal = sharedRoot(view)
                val response = if (portal == null) interceptReport(view, navigation)
                    else portal.reportReader?.interceptReport(view, navigation)
                return response ?: PortalReportTransfer.guardInactivePath(navigation.url)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                ownedSession?.invalidate()
                if (ownedSession == null && !closed) {
                    if (session != null) session.invalidate()
                    endSession()
                    handler.post { close() }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                sharedRoot(view)?.let {
                    if (request.isForMainFrame) it.invalidate()
                    return
                }
                if (BuildConfig.DEBUG && request.isForMainFrame) android.util.Log.d("KnuPortalSync",
                    "navigation_error code=${error.errorCode} host=${request.url.host}")
                if (!request.isForMainFrame || view === learningxBrowser) return
                if (view in academicWindows) { invalidateReusedPortal(view); return }
                val message = "학교 포털에 연결하지 못했습니다. 휴대폰의 인터넷 연결이나 학교 포털 상태를 확인해주세요."
                if (readingAcademicPortal && error.errorCode in listOf(
                        WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_CONNECT,
                        WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_IO,
                    )) {
                    interruptAcademicPortal(message)
                } else fail(message)
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                sharedRoot(view)?.let {
                    if (response.statusCode == 401 && (request.isForMainFrame ||
                            (request.url.host == "knuis-s.kongju.ac.kr" && request.url.path == "/crossurl.jsp"))) it.invalidate()
                    return
                }
                if (!request.isForMainFrame || view === learningxBrowser || !allowed(request.url.toString())) return
                if (view in academicWindows) { invalidateReusedPortal(view); return }
                if (readingInitialLms && view === lmsBrowser && response.statusCode in listOf(401, 403)) {
                    expireInitialLms()
                    return
                }
                if ((readingAcademicPortal || counseling != null) && response.statusCode == 401) {
                    expireAcademicPortal()
                } else if (response.statusCode in 500..599) {
                    val message = "학교 서버에서 오류가 발생했습니다. 잠시 후 다시 시도해주세요."
                    if (readingAcademicPortal) interruptAcademicPortal(message)
                    else if (lmsAuthOnly) fail(message)
                }
            }
        }
        browser.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG && message.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                    android.util.Log.d("KnuPortalSync", "page_script_error line=${message.lineNumber()} host=${Uri.parse(message.sourceId()).host}")
                return true
            }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!allowed(view.url) || browsers.size >= 6) return false
                val portal = sharedRoot(view)
                val candidates = portal?.readers?.filter { it.canOpenPopup() }.orEmpty()
                if (portal != null && (!portal.valid || candidates.isEmpty())) return false
                val child = createBrowser()
                if (portal != null) {
                    pendingPopups[child] = candidates.toSet()
                    child.visibility = View.INVISIBLE
                    view.visibility = View.VISIBLE
                    handler.postDelayed({ if (pendingPopups.remove(child) != null) discardBrowser(child) }, 10_000L)
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = child
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) {
                sharedRoot(window)?.let { it.invalidate(); return }
                pendingPopups.remove(window)
                if (window === writeBrowser && request.writeDispatched && isWritingPopup(window)) {
                    // Several school forms close after a successful mutation without displaying a confirmation message.
                    handler.post { request.result.complete(AndroidPortalClient.Result()) }
                    return
                }
                container.removeView(window); browsers.remove(window); window.destroy()
                documents.remove(window)
                invalidateReusedPortal(window)
                if (lmsBrowser === window) { lmsBrowser = browsers.lastOrNull { it !in academicWindows }; lmsStarted = false }
                academicWindows.remove(window)
                browsers.lastOrNull()?.visibility = View.VISIBLE
            }
            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                if (!allowed(url)) { result.cancel(); return true }
                result.confirm()
                sharedRoot(view)?.let { portal ->
                    if (expiredPortalSession(message) || "로그인에 실패" in message) portal.invalidate()
                    else if (message.replace(Regex("\\s+"), "").trimEnd('.') == "상담신청이완료되었습니다") {
                        portal.readers.firstOrNull { it.counseling?.awaitingConfirmation == true }?.counseling?.portalConfirmed()
                    }
                    return true
                }
                if (view in academicWindows) {
                    if (expiredPortalSession(message) || "로그인에 실패" in message) invalidateReusedPortal(view)
                    return true
                }
                val rejectedPassword = isSchoolPasswordMismatch(url, message)
                if (rejectedPassword || "아이디가 존재하지" in message) {
                    val error = SchoolCredentialsRejected(passwordMismatch = rejectedPassword)
                    val submittedPassword = request.password
                    if (rejectedPassword && view in loginAttempts && request.kind != "login" && submittedPassword != null) {
                        SchoolPortalSessions.recordPasswordRejection(context, server, request.studentId, submittedPassword)
                    }
                    fail(requireNotNull(error.message), error)
                    return true
                }
                if (counseling != null && isIntegratedPortal(view) &&
                    message.replace(Regex("\\s+"), "").trimEnd('.') == "상담신청이완료되었습니다") {
                    counseling.portalConfirmed()
                }
                if ((readingAcademicPortal || counseling != null) && expiredPortalSession(message)) {
                    expireAcademicPortal()
                } else if ("로그인에 실패" in message) {
                    fail("학교 로그인을 완료하지 못했습니다. 잠시 후 다시 시도해주세요.")
                }
                return true
            }
            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                if (!allowed(url)) { result.cancel(); return true }
                val counselingConfirmation = Uri.parse(url).path?.endsWith("/WEESDV0060.html") == true &&
                    message.replace(Regex("\\s+"), "") in
                    setOf("상담신청을하시겠습니까?", "상담신청하시겠습니까?", "자료를저장하시겠습니까?", "저장하시겠습니까?")
                sharedRoot(view)?.let { portal ->
                    if (expiredPortalSession(message)) {
                        result.cancel()
                        portal.invalidate()
                    } else if (counselingConfirmation && portal.readers.any { it.counseling?.acceptNativeConfirmation() == true }) {
                        result.confirm()
                    } else result.cancel()
                    return true
                }
                if (counseling != null) {
                    if (counselingConfirmation && isIntegratedPortal(view) && counseling.acceptNativeConfirmation()) {
                        result.confirm()
                    } else result.cancel()
                    if (expiredPortalSession(message)) expireAcademicPortal()
                    return true
                }
                if (isWritingPopup(view) || view === reportBrowser) { result.cancel(); return true }
                if (view in academicWindows && expiredPortalSession(message)) {
                    result.cancel()
                    invalidateReusedPortal(view)
                    return true
                }
                if (readingAcademicPortal && expiredPortalSession(message)) {
                    result.cancel()
                    expireAcademicPortal()
                    return true
                }
                result.confirm()
                return true
            }
            override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
                if (allowed(url)) result.confirm() else result.cancel()
                return true
            }
            override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
                result.cancel()
                if (sharedRoot(view) != null) sharedRoot(view)?.invalidate()
                else if (view in academicWindows) invalidateReusedPortal(view)
                else fail("학교 페이지의 알림을 처리하지 못했습니다. 다시 동기화해주세요.")
                return true
            }
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                callback.onReceiveValue(null)
                return true
            }
        }
    }

    private fun interceptReport(view: WebView, navigation: WebResourceRequest): WebResourceResponse? {
        val upload = request.reportTransfer ?: return null
        if (navigation.url.path != upload.path) return null
        if (view === writeBrowser) {
            return upload.serve(navigation.url, navigation.method, navigation.isForMainFrame) {
                request.writeDispatched && !request.result.isCompleted
            }
        }
        if (view !== reportBrowser) return PortalReportTransfer.guardInactivePath(navigation.url)
        return upload.serve(navigation.url, navigation.method, navigation.isForMainFrame) {
            if (request.result.isCompleted || request.beforeReportDispatch?.invoke() != true) false
            else {
                request.writeDispatched = true
                !request.result.isCompleted
            }
        }
    }

    private fun canOpenPopup() = draft != null || question != null || request.counseling.let {
        it != null && it !is SchoolCounselingRequest.History && it !is SchoolCounselingRequest.Verify
    }

    private fun acceptsPopup(url: String): Boolean {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || uri.host != "knuis-s.kongju.ac.kr" || uri.port !in listOf(-1, 443)) return false
        return when {
            question != null -> uri.path == "/View/HAKSA/HE/HECV/WHHECV0110.html"
            draft != null -> writingPopupPath() == uri.path
            counseling != null && canOpenPopup() -> uri.path?.endsWith("/WEESDV0080.html") == true
            else -> false
        }
    }

    private fun discardBrowser(browser: WebView) {
        container.removeView(browser)
        browsers.remove(browser)
        documents.remove(browser)
        browser.destroy()
    }

    private fun addBrowserView(browser: WebView) {
        browsers.filter { it !== session?.browser && it !== ownedSession?.browser }.forEach { it.visibility = View.INVISIBLE }
        browser.visibility = View.VISIBLE
        browsers.add(browser)
        container.addView(browser, FrameLayout.LayoutParams(-1, -1))
        if (activity == null) {
            // Webcrea measures its tables even when the reader has no Activity window.
            hiddenHost.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            hiddenHost.layout(0, 0, 1280, 900)
        }
    }

    private fun evaluate(browser: WebView, command: JSONObject, source: String = script, callback: (JSONObject) -> Unit) {
        if (session?.valid == false) { endSession(); return }
        val document = documents[browser]
        val url = browser.url
        if (document == null || !allowed(url)) { callback(JSONObject()); return }
        // A portal navigation or popup can leave the old document's callback undelivered.
        // Keep the academic polling loop running so it can see the new window or reach its stage deadline.
        var waiting = true
        val timeout = if (readingAcademicPortal || counseling != null || session != null) Runnable {
            waiting = false
            if (!isFinishing && !request.result.isCompleted) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                    "academic_callback_timeout op=${command.optString("op")} host=${Uri.parse(url.orEmpty()).host}")
                // The connection loop already bounds startup while the KNUIS frames initialize.
                if (readingAcademicPortal && request.kind != "portal_session" && !command.has("tab_read_key") &&
                    ++academicCallbackTimeouts >= 2) {
                    interruptAcademicPortal("학교 포털 화면이 응답하지 않았습니다.")
                } else callback(JSONObject())
            }
        } else null
        timeout?.let { handler.postDelayed(it, 4_000L) }
        browser.evaluateJavascript("($source)($command)") { encoded ->
            if (!waiting) return@evaluateJavascript
            waiting = false
            timeout?.let(handler::removeCallbacks)
            if (document != documents[browser]) {
                if (!isDestroyed && !isFinishing && !request.result.isCompleted) callback(JSONObject())
                return@evaluateJavascript
            }
            val value = runCatching { JSONTokener(encoded ?: "null").nextValue() }.getOrNull()
            val result = when (value) {
                is String -> runCatching { JSONObject(value) }.getOrDefault(JSONObject())
                is JSONObject -> value
                else -> JSONObject()
            }
            if (BuildConfig.DEBUG && command.optString("op") == "login") android.util.Log.d("KnuPortalSync",
                "login_result valid=${value != null && value != JSONObject.NULL} submitted=${result.optBoolean("login_submitted")} ready=${result.optBoolean("login_ready")} windows=${result.optInt("window_count", -1)} host=${result.optString("host")} runtime_was_synced=${result.optBoolean("runtime_was_synced", true)} value_mismatch=${result.optBoolean("login_value_mismatch")}")
            if (!isDestroyed && !isFinishing && !request.result.isCompleted) callback(result)
        }
    }

    private fun attemptLogin(browser: WebView, source: String, callback: (JSONObject) -> Unit) {
        val url = browser.url.orEmpty().toUri()
        if (url.scheme != "https" || url.host !in schoolLoginHosts) {
            callback(JSONObject())
            return
        }
        if (request.kind != "login" && request.allowPortalPassword == null &&
            SchoolPortalSessions.needsNewPassword(server, request.studentId)
        ) {
            val error = SchoolCredentialsRejected(passwordMismatch = true)
            fail(requireNotNull(error.message), error)
            return
        }
        loginAttempts.add(browser)
        evaluate(browser, JSONObject().put("op", "login").put("student_id", request.studentId).put("password", request.password), source) { auth ->
            if (!auth.optBoolean("login_submitted")) loginAttempts.remove(browser)
            if (auth.optBoolean("login_ready") && request.password.isNullOrEmpty()) {
                val error = SchoolPortalLoginRequired("학교 로그인 상태가 만료되었습니다. 비밀번호를 다시 입력해주세요.")
                fail(requireNotNull(error.message), error)
            } else callback(auth)
        }
    }

    private fun tick() {
        if (isFinishing || isDestroyed || request.result.isCompleted) return
        if (request.kind == "portal_session") { tickPortalConnection(); return }
        if (request.kind == "eclass") {
            if (readingEclassLists) {
                if (portalRead?.isActive != true) {
                    val browser = requireNotNull(session).browser
                    portalRead = CoroutineScope(Dispatchers.Main + request.result).launch {
                        try {
                            val boards = readEclassTab(browser, request.boardCourses, request.boardCategory)
                            request.result.complete(AndroidPortalClient.Result(
                                boards = boards, credentialsVerified = verifiedWhileConnecting || loginSubmitted,
                            ))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            request.result.completeExceptionally(e)
                        }
                    }
                }
            } else tickBoards()
            return
        }
        if (stage >= requestedStages.size) {
            val batch = request.academicBatch
            if (counseling != null) tickCounseling(counseling)
            else if (batch != null) advanceAcademicBatch(batch)
            else if (lmsAuthOnly || request.kind in listOf("all", "lms")) {
                if (syncPhase == "academic") finishPhase("complete")
                if (!lmsAuthOnly) startPhase("lms")
                tickLms()
            }
            else if (request.initialSync != null) completeInitialAcademic(request.initialSync)
            else complete()
            return
        }
        if (portalRead?.isActive != true) {
            val browser = requireNotNull(session).browser
            portalRead = CoroutineScope(Dispatchers.Main + request.result).launch {
                try { readSharedAcademic(browser) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val message = (e as? IllegalArgumentException)?.message?.takeIf { request.timetableTerm != null }
                        ?: "학교 학사정보를 불러오지 못했습니다."
                    fail(message, IllegalArgumentException(message, e))
                }
            }
        }
    }

    private fun tickPortalConnection() {
        val now = SystemClock.elapsedRealtime()
        if (now - stageStarted > 35_000L) {
            interruptAcademicPortal("통합정보시스템을 열지 못했습니다. 잠시 후 다시 시도해주세요.")
            return
        }
        val candidates = browsers.asReversed().toList()
        val portal = candidates.firstOrNull(::isIntegratedPortal)
        if (portal != null) {
            request.progress("통합정보시스템 연결 중…")
            evaluate(portal, JSONObject().put("op", "session_status")) { result ->
                when (result.optString("student_id")) {
                    "" -> {
                        if (stageReload.shouldReload("portal_identity", portal.url.orEmpty(), SystemClock.elapsedRealtime())) {
                            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_stage_reload stage=portal_identity")
                            portal.loadUrl("https://knuis-s.kongju.ac.kr/index.jsp")
                        }
                        handler.postDelayed({ tick() }, 350L)
                    }
                    request.studentId -> {
                        ownedSession = SchoolPortalSession(portal, this, loginSubmitted)
                        portal.visibility = View.VISIBLE
                        watchForSessionExtension(portal)
                        request.password = null
                        finishPhase("complete")
                        request.result.complete(AndroidPortalClient.Result())
                    }
                    else -> {
                        val error = SchoolPortalLoginRequired("포털에 로그인한 학번이 앱에 연결된 학번과 다릅니다.")
                        fail(requireNotNull(error.message), error)
                    }
                }
            }
            return
        }
        request.progress("포털 연결 중…")
        val entry = browsers.firstOrNull()
        val entryProgress = candidates.joinToString("|") { Uri.parse(it.url.orEmpty()).let { url -> "${url.host}${url.path}" } }
        if (entry != null && stageReload.shouldReload("portal_entry", entryProgress, now,
                stallMs = if (browsers.size > 1) 8_000L else 12_000L)) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_stage_reload stage=portal_entry")
            browsers.drop(1).forEach(::discardBrowser)
            entry.visibility = View.VISIBLE
            entry.loadUrl("https://portal.kongju.ac.kr/index.jsp")
            handler.postDelayed({ tick() }, 350L)
            return
        }

        fun openPortal() {
            val browser = browsers.singleOrNull()
            if (browser == null) handler.postDelayed({ tick() }, 750L)
            else evaluate(browser, JSONObject().put("op", "open_knuis")) { handler.postDelayed({ tick() }, 750L) }
        }

        fun login(index: Int) {
            val browser = candidates.getOrNull(index)
            if (browser == null || loginSubmitted) { openPortal(); return }
            attemptLogin(browser, script) { auth ->
                if (auth.optBoolean("login_submitted")) {
                    loginSubmitted = true
                    openPortal()
                } else login(index + 1)
            }
        }
        // Start navigation right away. If both services prompt for a password, let LMS
        // validate it first so an incorrect password is not submitted twice.
        if (request.allowPortalPassword?.invoke() == false) openPortal() else login(0)
    }

    private fun watchForSessionExtension(portal: WebView) {
        val source = context.assets.open("portal-session-extension.js").bufferedReader().use { it.readText() }
        val account = JSONObject().put("student_id", request.studentId)
        portal.evaluateJavascript("($source)($account)", null)
    }

    private suspend fun readSharedAcademic(browser: WebView) = coroutineScope {
        if (request.timetableTerm != null) {
            val timetable = requireNotNull(readAcademicTab(browser, stage)?.first) {
                "학교에서 선택한 학기의 시간표를 불러오지 못했습니다. 다시 시도해주세요."
            }
            finishPhase("complete")
            request.result.complete(AndroidPortalClient.Result(timetable = Json.parseToJsonElement(timetable.toString())))
            return@coroutineScope
        }
        // Open and query each frame independently, but publish snapshots in the established section order.
        val reads = (stage until requestedStages.size).associateWith { slot -> async { readAcademicTab(browser, slot) } }
        for ((slot, pending) in reads) {
            val index = requestedStages[slot]
            val name = stages[index].first
            request.progress("${slot + 1}/${requestedStages.size} $name 동기화 중…")
            val read = pending.await()
            if (read == null && index == 0 && (cachedAcademicProfile == null || requestedStages.size == 1)) {
                fail("학교 포털에서 학적정보를 불러오지 못했습니다. 잠시 후 다시 시도해주세요.")
                return@coroutineScope
            }
            if (read == null) warnings.put("${name}를 가져오지 못했습니다.")
            else {
                val (data, observedAt) = read
                if (index == 0) {
                    val profile = data as JSONObject
                    if (profile.optString("student_id") != request.studentId) {
                        session?.invalidate()
                        return@coroutineScope
                    }
                    profile.put("checked_at", observedAt)
                }
                academicObservedAt[index] = observedAt
                collected.put(index.toString(), data)
                if (!publishAcademicStage(index)) return@coroutineScope
            }
            stage = slot + 1
        }
        handler.post { tick() }
    }

    private suspend fun evaluateTabCommand(browser: WebView, command: JSONObject, source: String = script): JSONObject =
        suspendCancellableCoroutine { continuation ->
            evaluate(browser, command, source) { value ->
                if (continuation.isActive) continuation.resume(value)
            }
        }

    private suspend fun readPortalTab(
        browser: WebView,
        menu: JSONObject,
        readKey: String,
        active: () -> Boolean = { true },
        onOpened: suspend (JSONObject) -> Unit = {},
        onProgress: suspend (JSONObject) -> Unit = {},
        read: suspend (String) -> JSONObject,
    ): JSONObject? {
        menu.put("op", "open_menu").put("await_tab", true).put("tab_read_key", readKey)
        var opened = false
        var openingAttempt = 0
        var progress = 0
        var retriedProgress: Int? = null
        var deadline = SystemClock.elapsedRealtime() + 25_000L
        while (active()) {
            val attemptKey = "$readKey:$openingAttempt"
            val result = if (opened) read(attemptKey) else {
                evaluateTabCommand(browser, menu.put("reuse_key", attemptKey).put("reload_tab", openingAttempt > 0))
            }
            if (!active()) return null
            val now = SystemClock.elapsedRealtime()
            if (!opened && result.optBoolean("menu_opened")) {
                opened = true
                deadline = now + 25_000L
                onOpened(result)
                continue
            }
            if (opened) {
                if (result.optBoolean("success") || result.has("error") || result.optBoolean("invalid_timetable_term")) {
                    return result
                }
                val nextProgress = result.optInt("progress", progress)
                if (nextProgress > progress) {
                    progress = nextProgress
                    deadline = now + 25_000L
                }
                onProgress(result)
            }
            if (result.optBoolean("retry_tab") || now >= deadline) {
                if (retriedProgress == progress) return null
                retriedProgress = progress
                openingAttempt++
                opened = false
                deadline = now + 25_000L
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                    "portal_tab_retry frame=${menu.optString("frame")} progress=$progress")
            }
            delay(350L)
        }
        return null
    }

    private suspend fun readAcademicTab(browser: WebView, slot: Int): Pair<Any, Long>? {
        val index = requestedStages[slot]
        val (_, menu, frame) = stages[index]
        val readKey = "$operationId:academic:$slot"
        val open = JSONObject().put("menu", menu).put("frame", frame)
        val term = request.timetableTerm
        val op = when {
            term != null -> "timetable_term"
            index == AcademicField.CumulativeGrades.ordinal -> "search_all"
            else -> "snapshot"
        }
        val query = JSONObject().put("op", op).put("kind", index).put("frame", frame)
            .put("specs", specs).put("tab_read_key", readKey).put("student_id", request.studentId)
        if (term != null) query.put("term", JSONObject().put("year", term.year).put("semester", term.semester))
        else if (index == AcademicField.Timetable.ordinal) {
            val current = TimetableTerm.regularTermAt(Clock.System.now())
            query.put("current_regular_term", JSONObject().put("year", current.year).put("semester", current.semester))
        }
        val result = readPortalTab(browser, open, readKey) { attemptKey ->
            evaluateTabCommand(browser, query.put("reuse_key", attemptKey))
        } ?: return null
        if (term != null && result.optBoolean("invalid_timetable_term")) {
            throw IllegalArgumentException("학교에서 선택한 학년도와 학기를 조회할 수 없습니다.")
        }
        return result.takeIf { it.optBoolean("success") }?.let { it.get("data") to System.currentTimeMillis() }
    }

    private fun boardCoursePayload(boardCourses: List<LmsCourse>): JSONArray {
        val courses = JSONArray()
        boardCourses.forEach { course ->
            courses.put(JSONObject().put("course_id", course.course_id)
                .put("course_name", course.course_name).put("term", course.term))
        }
        return courses
    }

    private fun tickCounseling(flow: SchoolCounselingFlow) {
        if (portalRead?.isActive == true) return
        val command = flow.command()
        flow.error?.let { fail(it); return }
        flow.result?.let {
            request.result.complete(AndroidPortalClient.Result(counseling = it))
            return
        }
        flow.submissionStage?.let { request.writeStage?.invoke(it) }
        if (flow.usesSharedInquiryTab) {
            portalRead = CoroutineScope(Dispatchers.Main + request.result).launch {
                try {
                    val browser = requireNotNull(session).browser
                    val outcome = readCounselingInquiry(browser, flow)
                    if (outcome == null) {
                        // The read-only baseline finished. Continue on the separate application form.
                        handler.post { tick() }
                        return@launch
                    }
                    if (outcome.cancellation == CounselingCancellationObservation.Ready) {
                        val task = request.counseling as SchoolCounselingRequest.Cancellation
                        if (task.beforeDispatch?.invoke() == true) {
                            request.writeDispatched = true
                            request.writeStage?.invoke(PortalWriteStage.Sending)
                            val target = task.selection
                            val send = JSONObject().put("op", "SendCancellation")
                                .put("portal_key", target.record.portal_key).put("from", target.from).put("to", target.to)
                            // The persisted queue owns all subsequent attempts, which only read the receipt.
                            evaluateTabCommand(browser, send, counselingScript)
                        }
                    }
                    request.result.complete(AndroidPortalClient.Result(counseling = outcome))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    request.result.completeExceptionally(e)
                }
            }
            return
        }
        val candidates = browsers.filter(::isIntegratedPortal).asReversed()
        val opening = command.optString("op") == "open_menu"
        if (opening && session != null) {
            val frame = if (command.optString("menu") == SchoolPortalSessions.CounselingHistory) "WEESDV0050" else "WEESDV0060"
            command.put("frame", frame).put("reuse_key", "$operationId:counseling:$counselingMenuNumber").put("await_tab", true)
        }
        val writing = flow.isWriteCommand(command)
        val source = if (opening) script else counselingScript
        fun visit(index: Int) {
            val browser = candidates.getOrNull(index)
            if (browser == null) { handler.postDelayed({ tick() }, 350L); return }
            if (writing && !flow.issueWrite(command)) {
                handler.post { tick() }
                return
            }
            evaluate(browser, command, source) { value ->
                CoroutineScope(Dispatchers.Main.immediate + request.result).launch {
                    try {
                        if (flow.accept(command, value) || writing) {
                            if (opening && value.optBoolean("menu_opened")) counselingMenuNumber++
                            request.writeDispatched = flow.dispatched
                            handler.postDelayed({ tick() }, 550L)
                        } else visit(index + 1)
                    } catch (cancelled: CancellationException) {
                        request.result.cancel(cancelled)
                        throw cancelled
                    } catch (error: Exception) {
                        val message = "학교 포털에서 상담 정보를 불러오지 못했습니다."
                        fail(message, IllegalArgumentException(message, error))
                    }
                }
            }
        }
        visit(0)
    }

    private suspend fun readCounselingInquiry(browser: WebView, flow: SchoolCounselingFlow): SchoolCounselingResult? {
        val menu = JSONObject().put("menu", SchoolPortalSessions.CounselingHistory).put("frame", "WEESDV0050")
        val purpose = if (flow.preparingSubmission) "baseline" else "inquiry"
        val readKey = "$operationId:counseling:$purpose"
        withTimeoutOrNull(240_000L) {
            readPortalTab(browser, menu, readKey, onOpened = flow::inquiryOpened) { attemptKey ->
                val command = flow.command().put("tab_read_key", readKey).put("reuse_key", attemptKey)
                val value = evaluateTabCommand(browser, command, counselingScript)
                val retry = value.optString("error") in setOf("history_search_failed", "history_detail_failed", "inquiry_search_failed")
                if (!retry) flow.accept(command, value)
                JSONObject().put("progress", flow.historyProgress).put("retry_tab", retry)
                    .put("success", flow.result != null || flow.error != null || !flow.usesSharedInquiryTab)
            }
        }
        flow.error?.let { throw IllegalArgumentException(it) }
        if (!flow.usesSharedInquiryTab) return null
        return flow.result ?: flow.savedHistoryResult
            ?: if (request.counseling is SchoolCounselingRequest.History) {
                val message = if (request.counseling.portalKey == null) "학교 포털에서 상담 내역을 불러오지 못했습니다."
                else "학교 포털에서 상담 내용을 불러오지 못했습니다."
                throw IllegalArgumentException(message)
            } else if (flow.preparingSubmission) {
                throw IllegalArgumentException("학교 포털에서 기존 상담 신청 내역을 확인하지 못했습니다.")
            } else if ((request.counseling as? SchoolCounselingRequest.Cancellation)?.beforeDispatch != null) {
                throw IllegalArgumentException("학교 포털에서 취소할 상담을 확인하지 못했습니다.")
            } else SchoolCounselingResult()
    }

    private fun openBoardMenu() = JSONObject().put("op", "open_menu").put("menu", SchoolPortalSessions.Eclass)
        .put("frame", "WHHECV0170").put("reuse_key", "$operationId:eclass")
        .put("await_tab", true).put("activate_tab", true).put("reuse_eclass_reader", readingEclassLists)

    private suspend fun readEclassTab(
        browser: WebView,
        courses: List<LmsCourse>,
        category: PortalBoardCategory?,
        active: () -> Boolean = { true },
    ): PortalBoardsSnapshot? {
        if (courses.isEmpty()) return null
        val readKey = "$operationId:eclass"
        val query = JSONObject().put("op", "eclass_boards").put("student_id", request.studentId).put("tab_read_key", readKey)
            .put("courses", boardCoursePayload(courses)).put("category", category?.name)
        val result = readPortalTab(browser, openBoardMenu(), readKey, active, onProgress = { event ->
            if (event.has("data")) {
                decodeBoards(event)?.let { snapshot ->
                    request.boardsReadSoFar = snapshot.copy(incomplete = true)
                    query.put("boards_seen", snapshot.courses.size)
                    request.onBoardSnapshot?.invoke(snapshot.copy(incomplete = true))
                }
            }
        }) { attemptKey -> evaluateTabCommand(browser, query.put("reuse_key", attemptKey)) }
        if (!active() || result?.has("error") == true) return null
        return (result?.let(::decodeBoards) ?: request.boardsReadSoFar)?.takeIf { it.courses.isNotEmpty() }
    }

    private fun decodeBoards(result: JSONObject): PortalBoardsSnapshot? = runCatching {
        val snapshot = Json.decodeFromString<PortalBoardsSnapshot>(result.getJSONObject("data").toString())
        val now = System.currentTimeMillis()
        snapshot.copy(
            reportsCheckedAt = snapshot.courses.filterValues { PortalBoardCategory.Reports in it }.mapValues { now },
            checked = snapshot.courses.mapValues { (_, categories) ->
                categories.mapValues { request.boardRead.copy(checkedAt = now) }
            },
        )
    }.getOrNull()

    private fun tickBoards() {
        val courses = boardCoursePayload(request.boardCourses)
        fun visit(index: Int) {
            val browser = browsers.getOrNull(index)
            if (browser == null) { handler.postDelayed({ tick() }, 400); return }
            if (draft != null && draftTarget != null && isWritingPopup(browser)) {
                tickBoardDraft(browser) { visit(index + 1) }
                return
            }
            val url = Uri.parse(browser.url.orEmpty())
            if (url.host == "knuis-s.kongju.ac.kr") {
                val replyContext = questionContext
                val command = when {
                    replyContext != null -> JSONObject().put("op", "eclass_question_replies").put("target", replyContext)
                    !opened -> {
                        request.writeStage?.invoke(PortalWriteStage.OpeningEclass)
                        openBoardMenu()
                    }
                    question != null -> JSONObject().put("op", "eclass_action").put("student_id", request.studentId)
                        .put("course", courses.getJSONObject(0)).put("action", "ReadQuestion")
                        .put("post_id", question.postId).put("year", question.year).put("semester", question.semester)
                    draft != null -> {
                        request.writeStage?.invoke(PortalWriteStage.FindingTarget)
                        JSONObject().put("op", "eclass_action").put("student_id", request.studentId)
                            .put("course", courses.getJSONObject(0)).put("action", draft.request.action.name)
                            .put("post_id", draft.request.itemId)
                    }
                    report != null -> {
                        request.writeStage?.invoke(PortalWriteStage.FindingTarget)
                        val transfer = requireNotNull(request.reportTransfer)
                        if (reportBrowser == null) reportBrowser = browser
                        JSONObject().put("op", "eclass_action").put("student_id", request.studentId)
                            .put("course", courses.getJSONObject(0)).put("action", PortalBoardAction.Report.name)
                            .put("report_id", report.request.itemId).put("replacing", report.replacing)
                            .put("previous_submitted_at", request.previousReportSubmittedAt)
                            .put("upload", JSONObject().put("path", transfer.path).put("name", transfer.name)
                                .put("type", transfer.type).put("size", transfer.size))
                    }
                    else -> error("E-Class list reads use the portal tab reader")
                }
                evaluate(browser, command) { result ->
                    if (BuildConfig.DEBUG) {
                        val state = when {
                            result.optBoolean("frame_reused") -> "frame_reused"
                            result.optBoolean("menu_opened") -> "menu_opened"
                            result.optBoolean("working") -> "query_pending"
                            result.optBoolean("success") -> "loaded"
                            result.has("waiting_for") -> result.optString("waiting_for")
                            else -> command.optString("op")
                        }
                        if (boardState != state) {
                            boardState = state
                            android.util.Log.d("KnuPortalSync", "eclass state=$state")
                        }
                    }
                    if (result.optBoolean("menu_opened")) opened = true
                    if (draft != null && result.optBoolean("popup_requested")) draftTarget = result.optJSONObject("target")
                    if (question != null && result.optBoolean("popup_requested")) questionContext = result.optJSONObject("target")
                    if (question != null && result.has("error")) {
                        fail("학교 포털에서 이 질문의 답변을 확인하지 못했습니다.")
                        return@evaluate
                    }
                    when (result.optString("error")) {
                        "account_mismatch" -> { fail("포털과 앱 계정의 학번이 다릅니다."); return@evaluate }
                        "wrong_course" -> { fail("학교 포털에서 같은 학기와 분반의 과목을 확인하지 못했습니다."); return@evaluate }
                        "post_unavailable" -> {
                            val message = "학교 포털에서 수정·삭제할 수 있는 글을 확인하지 못했습니다."
                            fail(message, PortalBoardWriteRejected(message))
                            return@evaluate
                        }
                        "report_unavailable", "report_status_changed", "invalid_report_file", "report_file_rejected",
                        "report_upload_failed" -> {
                            val message = when (result.optString("error")) {
                                "report_status_changed" -> "학교의 리포트 제출 상태가 바뀌었습니다. 동기화 후 다시 확인해주세요."
                                "invalid_report_file" -> "파일을 학교 제출 화면에 전달하지 못했습니다."
                                "report_file_rejected" -> "학교가 파일 이름, 크기 또는 형식을 거절했습니다."
                                "report_upload_failed" -> "학교에서 파일 업로드 실패를 반환했습니다."
                                else -> "학교 포털에서 이 리포트의 제출 버튼을 확인하지 못했습니다."
                            }
                            fail(message, PortalBoardWriteRejected(message))
                            return@evaluate
                        }
                        "action_unavailable" -> { fail("학교 포털의 등록 화면을 열 수 없습니다.", PortalBoardWriteRejected("학교 포털의 등록 화면을 열 수 없습니다.")); return@evaluate }
                    }
                    if (report != null && opened && command.optString("op") == "eclass_action") {
                        if (result.length() == 0 && reportBrowser === browser) {
                            if (request.writeDispatched) {
                                request.result.complete(AndroidPortalClient.Result())
                                finish()
                                return@evaluate
                            }
                            reportBrowser = null
                        }
                        when (result.optString("report_status")) {
                            "uploading" -> request.writeStage?.invoke(PortalWriteStage.Sending)
                            "checking" -> request.writeStage?.invoke(PortalWriteStage.Confirming)
                            "sent" -> {
                                request.result.complete(AndroidPortalClient.Result(
                                    reportSubmission = result.getString("submission"),
                                    reportSubmittedAt = result.getString("submitted_at"),
                                ))
                                finish()
                                return@evaluate
                            }
                            "unconfirmed" -> {
                                request.result.complete(AndroidPortalClient.Result())
                                finish()
                                return@evaluate
                            }
                        }
                    }
                    if (result.optBoolean("success")) {
                        if (question != null) {
                            val replies = runCatching {
                                Json.decodeFromString<List<PortalQuestionReply>>(result.getJSONArray("replies").toString())
                            }.getOrNull()
                            if (replies == null) { fail("포털 답변 형식을 확인하지 못했습니다."); return@evaluate }
                            request.result.complete(AndroidPortalClient.Result(questionReplies = replies))
                            finish()
                            return@evaluate
                        }
                        fail("학교 포털 응답의 형식을 확인하지 못했습니다.")
                    } else {
                        visit(index + 1)
                    }
                }
            } else if (!opened && !loginSubmitted && url.host in listOf("portal.kongju.ac.kr", "login.kongju.ac.kr")) {
                attemptLogin(browser, script) { auth ->
                    if (auth.optBoolean("login_ready") || auth.optBoolean("login_submitted")) {
                        request.writeStage?.invoke(PortalWriteStage.SigningIn)
                    }
                    if (auth.optBoolean("login_submitted")) loginSubmitted = true
                    if (browsers.size == 1) evaluate(browser, JSONObject().put("op", "open_knuis")) { visit(index + 1) }
                    else visit(index + 1)
                }
            } else if (!opened && browsers.size == 1) {
                evaluate(browser, JSONObject().put("op", "open_knuis")) { visit(index + 1) }
            } else visit(index + 1)
        }
        visit(0)
    }

    private fun isWritingPopup(browser: WebView): Boolean {
        val path = writingPopupPath() ?: return false
        val uri = Uri.parse(browser.url.orEmpty())
        return uri.scheme == "https" && uri.host == "knuis-s.kongju.ac.kr" && uri.port in listOf(-1, 443) && uri.path == path
    }

    private fun writingPopupPath() = when (draft?.request?.action) {
        PortalBoardAction.Question -> "/View/HAKSA/HE/HECV/WHHECV0090.html"
        PortalBoardAction.BoardPost -> "/View/HAKSA/HE/HECV/WHHECV0130.html"
        else -> null
    }

    private fun tickBoardDraft(browser: WebView, next: () -> Unit) {
        if (request.writeDispatched && (browser !== writeBrowser || documents[browser] != writeDocument)) {
            request.result.complete(AndroidPortalClient.Result())
            finish()
            return
        }
        val text = requireNotNull(draft)
        val command = JSONObject(requireNotNull(draftTarget).toString())
            .put("op", "eclass_write").put("action", text.request.action.name)
            .put("title", text.title).put("body", text.body)
            .put("operation", text.operation.name).put("post_id", text.request.itemId)
            .put("prepare_only", !request.writeDispatched)
        val upload = request.reportTransfer
        if (upload != null) command.put("upload", JSONObject().put("path", upload.path).put("name", upload.name)
            .put("type", upload.type).put("size", upload.size))
        evaluate(browser, command) { result ->
            when (result.optString("write_status")) {
                "ready" -> {
                    if (runCatching { request.beforeBoardDispatch?.invoke() }.getOrDefault(false) != true) {
                        fail("포털 작업 기록을 확인하지 못했습니다.")
                        return@evaluate
                    }
                    writeBrowser = browser
                    writeDocument = documents[browser]
                    request.writeDispatched = true
                    request.writeStage?.invoke(PortalWriteStage.Sending)
                    tickBoardDraft(browser, next)
                }
                "attaching", "uploading" -> handler.postDelayed({ tick() }, 400)
                "sent" -> {
                    val postId = result.optString("post_id").takeIf { it.isNotBlank() }
                    request.result.complete(AndroidPortalClient.Result(boardSent = true, boardPostId = postId))
                    finish()
                }
                "wrong_course", "invalid_fields", "form_changed", "school_error", "invalid_file", "attachment_rejected" -> {
                    val status = result.optString("write_status")
                    val message = when (status) {
                        "wrong_course" -> "학교 입력 화면의 과목이나 분반이 일치하지 않습니다."
                        "invalid_fields" -> "학교 입력 화면에 제목과 내용을 넣을 수 없습니다. 길이 또는 문자를 확인해주세요."
                        "school_error" -> "학교 포털에서 등록 오류를 반환했습니다."
                        "invalid_file", "attachment_rejected" -> "학교 포털이 첨부파일을 받지 못했습니다. 파일명·형식·크기를 확인해주세요."
                        else -> "학교 포털의 저장 버튼을 확인하지 못했습니다."
                    }
                    fail(message, PortalBoardWriteRejected(message, beforeWrite = status == "attachment_rejected"))
                }
                "awaiting_school" -> {
                    request.result.complete(AndroidPortalClient.Result(boardPostId = result.optString("post_id").takeIf { it.isNotBlank() }))
                    finish()
                }
                "loading" -> if (!request.writeDispatched) next()
                    else { request.result.complete(AndroidPortalClient.Result()); finish() }
                else -> { request.result.complete(AndroidPortalClient.Result()); finish() }
            }
        }
    }

    private fun publishAcademicStage(index: Int): Boolean {
        val publish = request.onAcademicRead ?: return true
        return try {
            publish(collectedData() ?: return false)
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "academic_snapshot_saved stage=$index")
            true
        } catch (error: Exception) {
            request.result.completeExceptionally(error)
            finish()
            false
        }
    }

    private fun collectedData(): DevicePortalData? {
        val previous = request.previous
        val payload = if (request.kind == "lms" && previous != null) JSONObject(DevicePortalCodec.encode(previous)) else {
            val profile = collected.optJSONObject("0") ?: cachedAcademicProfile?.let { saved ->
                JSONObject().put("name", saved.name).put("major", saved.major).put("year", saved.year)
                    .put("checked_at", saved.profile_checked_at)
            } ?: run { fail("학적정보가 없습니다."); return null }
            val year = Regex("\\d+").find(profile.optString("year"))?.value?.toIntOrNull()?.takeIf { it in 0..12 }
                ?: run { fail("학교 학적정보에서 학년을 확인하지 못했습니다."); return null }
            JSONObject().put("student_id", request.studentId).put("name", profile.getString("name"))
                .put("major", profile.getString("major")).put("year", year)
                .put("profile_checked_at", profile.opt("checked_at"))
                .put("timetable", collected.opt("1")).put("grade_distribution", collected.opt("2"))
                .put("cumulative_grades", collected.opt("3")).put("graduation_credits", collected.opt("4"))
                .put("academic_observations", JSONObject().apply {
                    academicObservedAt.forEach { (index, observedAt) ->
                        if (collected.has(index.toString())) {
                            put(academicFieldKeys[index], JSONObject().put("observed_at", observedAt).put("pending", true))
                        }
                    }
                })
        }
        collected.optJSONObject("lms")?.let { payload.put("lms", it) }
        payload.put("synced_at", System.currentTimeMillis()).put("warnings", warnings)
        return runCatching { DevicePortalCodec.decode(payload.toString()) }.getOrElse {
            fail("학교 데이터 형식을 확인하지 못했습니다. 다시 동기화해주세요."); null
        }
    }

    private fun advanceAcademicBatch(batch: AndroidPortalClient.AcademicBatch) {
        val data = collectedData() ?: return
        try {
            batch.onSection(batch.section, data)
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                "academic_section_saved section=${batch.section} warnings=${data.warnings.size}")
            val next = batch.nextSection()
            if (next == null) {
                finishPhase("complete")
                request.result.complete(AndroidPortalClient.Result(credentialsVerified = verifiedWhileConnecting || (loginSubmitted && collected.has("0"))))
                finish()
                return
            }
            // Reuse the browser and publish each section's data separately.
            batch.section?.let { sectionStages(it).forEach { index -> collected.remove(index.toString()) } }
            warnings = JSONArray()
            batch.section = next
            requestedStages.addAll(sectionStages(next))
            tick()
        } catch (e: Exception) {
            request.result.completeExceptionally(e)
            finish()
        }
    }

    private fun complete(data: DevicePortalData? = collectedData(), boards: PortalBoardsSnapshot? = null) {
        if (data == null) return
        finishPhase(if (syncPhase == "lms" && data.lms == null) "incomplete" else "complete")
        request.password = null
        val proof = if (request.kind == "login") CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr") ?: "" else ""
        val credentialsVerified = verifiedWhileConnecting || (loginSubmitted && collected.has("0")) || (lmsLoginSubmitted && collected.has("lms"))
        request.result.complete(AndroidPortalClient.Result(data, proof, boards = boards, credentialsVerified = credentialsVerified))
        finish()
    }

    private fun completeLms() {
        val data = collectedData() ?: return
        finishPhase("complete")
        if (request.kind != "all") { complete(data); return }
        try {
            request.onAcademicRead?.invoke(data)
        } catch (error: Exception) {
            request.result.completeExceptionally(error)
            finish()
            return
        }
        reusePortalForBoards(data, data.lms?.courses.orEmpty())
    }

    private fun retainIntegratedPortal() {
        val portal = browsers.lastOrNull(::isIntegratedPortal) ?: return
        reusablePortal = portal to documents.getValue(portal)
        academicWindows.addAll(browsers)
    }

    private fun completeInitialAcademic(initial: AndroidPortalClient.InitialSync) {
        val data = collectedData() ?: return
        finishPhase("complete")
        retainIntegratedPortal()
        initial.academicRead.complete(Unit)
        if (reusablePortal == null || !initial.readBoards) { complete(data); return }
        if (!initial.courses.isCompleted) request.progress("LMS 과목 목록 확인 중…")
        boardPreparation = CoroutineScope(Dispatchers.Main).launch {
            reusePortalForBoards(data, initial.courses.await())
        }
    }

    private fun reusePortalForBoards(data: DevicePortalData, boardCourses: List<LmsCourse>) {
        val courses = boardCourses.filter { !it.term.isNullOrBlank() }
        val portal = reusablePortal
        if (portal == null || courses.isEmpty()) { complete(data); return }
        val (browser, document) = portal
        browsers.forEach { it.visibility = if (it === browser) View.VISIBLE else View.INVISIBLE }
        request.progress("포털 게시판 동기화 중…")
        val startedAt = SystemClock.elapsedRealtime()
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_boards_reuse_started")
        fun active() = !isFinishing && !request.result.isCompleted &&
            reusablePortal == portal && documents[browser] == document && isIntegratedPortal(browser)
        boardPreparation = CoroutineScope(Dispatchers.Main).launch {
            val boards = withTimeoutOrNull(75_000L) { readEclassTab(browser, courses, category = null, ::active) }
                ?: request.boardsReadSoFar
            if (request.result.isCompleted || isFinishing) return@launch
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                "portal_boards_reuse_finished success=${boards != null} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            complete(data, boards)
        }
    }

    private fun isIntegratedPortal(browser: WebView): Boolean {
        val uri = Uri.parse(browser.url.orEmpty())
        return uri.scheme == "https" && uri.host == "knuis-s.kongju.ac.kr"
    }

    private fun lmsToken(): String? = CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr/learningx/api/v1/")
        ?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("xn_api_token=") }?.substringAfter('=')

    private fun usableLearningxToken(): String? = lmsToken()?.takeIf { token ->
        val expiresAt = runCatching {
            val payload = Base64.decode(token.split('.')[1], Base64.URL_SAFE)
            JSONObject(String(payload, Charsets.UTF_8)).getLong("exp")
        }.getOrNull()
        expiresAt == null || expiresAt > System.currentTimeMillis() / 1000
    }

    private fun openWeeklyLearning() {
        learningxOpened = true
        previousLearningxToken = usableLearningxToken()
        learningxDiscovery = CoroutineScope(Dispatchers.Main.immediate).launch {
            val source = AndroidLmsReader()
            val url = try {
                withTimeoutOrNull(12_000) { source.weeklyLearningLaunchUrl(request.studentId, request.learningxCourseId) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } finally {
                source.close()
            }
            if (url != null && !isFinishing && !request.result.isCompleted) {
                learningxStarted = SystemClock.elapsedRealtime()
                val browser = createBrowser()
                learningxBrowser = browser
                browser.loadUrl(url)
            }
            handler.postDelayed({ tick() }, 750)
        }
    }

    private fun readManualCanvas(server: String): Job = CoroutineScope(Dispatchers.Main).launch {
        request.progress("LMS 강의·과제·공지 확인 중…")
        val session = AndroidSessionStore(context.applicationContext)
        val cache = AndroidCanvasReadCache(context, server, request.studentId) {
            request.result.isActive && session.serverUrl == server
        }
        val source = schoolCanvasReader(context, request.studentId, cache)
        try {
            // A manual refresh revalidates the full recent announcement window for edits and deletions.
            canvasSnapshot = withContext(Dispatchers.IO) { source.read(request.studentId) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: LmsSessionExpired) {
            // Let the existing WebView path handle a session still settling after SSO.
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "manual_canvas_fallback session_expired")
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "manual_canvas_error type=${error.javaClass.simpleName}")
            warnings.put("LMS를 가져오지 못했습니다. 이전 자료를 유지했습니다.")
            complete()
        } finally {
            source.close()
        }
    }

    private fun publishLms(data: JSONObject) {
        val canvas = canvasSnapshot
        if (canvas == null) {
            collected.put("lms", data)
        } else {
            val lectures = runCatching { Json.decodeFromString<DeviceLmsData>(data.toString()) }.getOrElse {
                fail("학교 데이터 형식을 확인하지 못했습니다. 다시 동기화해주세요.")
                return
            }
            val lms = canvas.copy(
                tasks = (canvas.tasks + lectures.tasks).withLocalTaskIds(),
                lecture_detail_course_ids = lectures.lecture_detail_course_ids,
            )
            collected.put("lms", JSONObject(Json.encodeToString(DeviceLmsData.serializer(), lms)))
        }
        completeLms()
    }

    private fun tickLms() {
        if (isFinishing || request.result.isCompleted) return
        var browser = lmsBrowser
        if (browser == null) {
            if (request.reuseAcademicPortal && academicWindows.isEmpty()) {
                retainIntegratedPortal()
            }
            val obsolete = browsers.filter { it !== session?.browser && it !in academicWindows }
            obsolete.forEach { container.removeView(it); documents.remove(it); it.destroy() }
            browsers.removeAll(obsolete)
            browser = createBrowser(); lmsBrowser = browser
            stageStarted = SystemClock.elapsedRealtime()
            browser.loadUrl("https://knulms.kongju.ac.kr")
            handler.postDelayed({ tick() }, 750); return
        }
        if (SystemClock.elapsedRealtime() - stageStarted > 240000) {
            if (lmsAuthOnly) fail("LMS 로그인·수집 시간이 초과되었습니다. 다시 시도해주세요.")
            else { warnings.put("LMS를 가져오지 못했습니다. 이전 자료를 유지했습니다."); complete() }
            return
        }
        if (!lmsStarted && canvasRead == null) request.progress("LMS 로그인 확인 중…")
        val target = if (lmsStarted || learningxOpened) browser else
            browsers.asReversed().firstOrNull { it !in academicWindows && Uri.parse(it.url.orEmpty()).host == "knulms.kongju.ac.kr" } ?: browser
        lmsBrowser = target
        val location = Uri.parse(target.url.orEmpty())
        val host = location.host
        if (lmsAuthOnly && host == "kncu.kongju.ac.kr" && location.path == "/xn-sso/gw-cb.php") {
            evaluate(target, JSONObject().put("op", "login_status"), lmsScript) { result ->
                if (result.optBoolean("authentication_failed")) {
                    fail("학교에서 사용자 인증에 실패했습니다. 학번과 비밀번호를 확인한 뒤 다시 시도해주세요.")
                } else handler.postDelayed({ tick() }, 750)
            }
            return
        }
        if (host != "knulms.kongju.ac.kr") {
            if (readingInitialLms) {
                if (host in listOf("kncu.kongju.ac.kr", "login.kongju.ac.kr", "portal.kongju.ac.kr")) expireInitialLms()
                else handler.postDelayed({ tick() }, 750)
                return
            }
            if (!lmsLoginSubmitted) {
                val lmsWindows = browsers.filterNot(academicWindows::contains)
                fun visit(index: Int) {
                    val candidate = lmsWindows.getOrNull(index)
                    if (candidate == null) { handler.postDelayed({ tick() }, 750); return }
                    val candidateHost = Uri.parse(candidate.url ?: "").host
                    attemptLogin(candidate, if (candidateHost == "kncu.kongju.ac.kr") lmsScript else script) {
                        if (it.optBoolean("login_submitted")) {
                            lmsLoginSubmitted = true
                            handler.postDelayed({ tick() }, 750)
                        } else visit(index + 1)
                    }
                }
                visit(0)
            } else handler.postDelayed({ tick() }, 750)
            return
        }
        val learningxToken = usableLearningxToken()
        if (!learningxOpened && (request.learningxCourseId != null || (!lmsAuthOnly && learningxToken == null))) {
            openWeeklyLearning()
            return
        }
        val awaitingLearningx = learningxBrowser != null && (learningxToken == null || learningxToken == previousLearningxToken)
        if (awaitingLearningx && SystemClock.elapsedRealtime() - learningxStarted < 8000) {
            handler.postDelayed({ tick() }, 750); return
        }
        request.canvasCacheServer?.let { server ->
            val read = canvasRead ?: readManualCanvas(server).also { canvasRead = it }
            if (!read.isCompleted) {
                handler.postDelayed({ tick() }, 750)
                return
            }
        }
        val canvas = canvasSnapshot
        val operation = when {
            lmsStarted -> "poll"
            canvas != null -> "start_lectures"
            else -> "start"
        }
        val command = JSONObject().put("op", operation)
            .put("student_id", request.studentId).put("learningx_token", learningxToken).put("auth_only", lmsAuthOnly)
            .put("emit_courses", readingInitialLms)
        if (!lmsStarted && canvas != null) command.put("courses", JSONArray(Json.encodeToString(canvas.courses)))
        evaluate(target, command, lmsScript) { result ->
            if (result.optBoolean("missing")) {
                lmsStarted = false
                handler.postDelayed({ tick() }, 750)
                return@evaluate
            }
            if (result.optBoolean("started")) lmsStarted = true
            if (readingInitialLms) {
                val coursesReady = requireNotNull(request.initialSync).courses
                val courseRows = result.optJSONArray("courses") ?: result.optJSONObject("data")?.optJSONArray("courses")
                if (!coursesReady.isCompleted && courseRows != null) {
                    val courses = runCatching { Json.decodeFromString<List<LmsCourse>>(courseRows.toString()) }.getOrNull()
                    if (courses != null && coursesReady.complete(courses) && BuildConfig.DEBUG) {
                        android.util.Log.d("KnuPortalSync", "initial_lms_courses_ready count=${courses.size}")
                    }
                }
            }
            val step = result.optString("step", "LMS 수집 중…")
            request.progress(step)
            if (result.optBoolean("success")) {
                if (lmsAuthOnly) {
                    val proof = CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr").orEmpty()
                    request.result.complete(AndroidPortalClient.Result(lmsCookie = proof, credentialsVerified = lmsLoginSubmitted))
                    finish()
                } else publishLms(result.getJSONObject("data"))
            } else if (result.has("error")) {
                if (readingInitialLms && result.optString("error") in listOf("http_401", "http_403", "account_mismatch", "session_redirect")) {
                    expireInitialLms()
                    return@evaluate
                }
                if (lmsAuthOnly && result.optString("error") in listOf("http_401", "http_403")) {
                    // A top-level SSO redirect can still be setting cookies when the first API probe runs.
                    lmsStarted = false
                    evaluate(target, JSONObject().put("op", "reset"), lmsScript) { handler.postDelayed({ tick() }, 750) }
                    return@evaluate
                }
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "lms_error=${result.optString("error")}")
                if (result.optString("error") == "account_mismatch") {
                    val error = SchoolPortalLoginRequired("학교 LMS에 로그인한 학번이 앱에 연결된 학번과 다릅니다.")
                    fail(requireNotNull(error.message), error)
                } else if (lmsAuthOnly) {
                    fail("학교 LMS에서 로그인 상태를 확인하지 못했습니다. 잠시 후 다시 시도해주세요.")
                } else { warnings.put("LMS를 가져오지 못했습니다. 이전 자료를 유지했습니다."); complete() }
            } else handler.postDelayed({ tick() }, 750)
        }
    }

    private fun expireInitialLms() {
        val error = LmsSessionExpired()
        fail(requireNotNull(error.message), error)
    }

    fun close() {
        if (closed) return
        closed = true
        ownedSession?.invalidate()
        finishPhase("interrupted")
        learningxDiscovery?.cancel()
        canvasRead?.cancel()
        boardPreparation?.cancel()
        portalRead?.cancel()
        handler.removeCallbacksAndMessages(null)
        if (session != null && session.readers.remove(this) && BuildConfig.DEBUG) {
            android.util.Log.d("KnuPortalSync", "tab_request event=end kind=${request.kind} section=${request.academicSection} session=${session.id}")
        }
        if (session?.reportReader === this) session.reportReader = null
        browsers.filter { it !== session?.browser }.forEach(::discardBrowser)
        browsers.clear()
        pendingPopups.clear()
        documents.clear()
        loginAttempts.clear()
        academicWindows.clear()
        reusablePortal = null
        reportBrowser = null
        if (::hiddenHost.isInitialized) (hiddenHost.parent as? ViewGroup)?.removeView(hiddenHost)
        CookieManager.getInstance().flush()
        if (!request.result.isCompleted) request.result.cancel()
    }
}

internal suspend fun readPortalBoards(
    context: Context, server: String, studentId: String, courses: List<LmsCourse>, password: String? = null,
    progress: (String) -> Unit = {},
    category: PortalBoardCategory? = null, backgroundRead: Boolean = false,
    onSnapshot: (suspend (PortalBoardsSnapshot) -> Unit)? = null,
): PortalBoardsSnapshot? = withContext(Dispatchers.Main) {
    val eligible = courses.filter { !it.term.isNullOrBlank() }
    if (eligible.isEmpty()) return@withContext null
    val credentials = AndroidSchoolCredentials(context.applicationContext)
    val loginSecret = password ?: credentials.read(server, studentId)
    fun request() = AndroidPortalClient.Request(studentId, loginSecret, progress, "eclass", null, eligible,
        boardCategory = category, backgroundBoardRead = backgroundRead, onBoardSnapshot = onSnapshot)
    progress("포털 게시판 동기화 중…")
    try {
        val result = retrySchoolRead { runBackgroundBrowser(context, server, request()) }
        if (password != null && result?.credentialsVerified == true) {
            credentials.saveVerified(server, studentId, password)
        }
        result?.boards
    } catch (e: SchoolCredentialsRejected) {
        loginSecret?.let { credentials.discardRejected(server, studentId, it) }
        null
    }
}

internal suspend fun reconnectSchoolLms(
    context: Context, server: String, studentId: String, password: String?, learningxCourseId: Int? = null,
    reuseVerifiedSession: Boolean = false,
): Boolean = withContext(Dispatchers.Main) {
    SchoolPortalSessions.reconnectLms(SchoolPortalSessions.Account(server, studentId), reuseVerifiedSession) {
        // A viewer and its background refresh may encounter the same expired session.
        // Check inside the login lock, after any earlier reconnect has finished.
        if (reuseVerifiedSession) {
            val reader = AndroidLmsReader()
            try {
                reader.verify(studentId)
                return@reconnectLms true
            } catch (_: LmsSessionExpired) {
                // The caller still needs a new session.
            } finally {
                reader.close()
            }
        }
        val request = AndroidPortalClient.Request(studentId, password, {}, "lms_reconnect", null, learningxCourseId = learningxCourseId)
        try {
            !runBackgroundBrowser(context, server, request)?.lmsCookie.isNullOrBlank()
        } catch (_: SchoolCredentialsRejected) {
            password?.let { AndroidSchoolCredentials(context).discardRejected(server, studentId, it) }
            false
        }
    }
}

internal suspend fun readPortalQuestionReplies(
    context: Context, server: String, student: String, course: LmsCourse, target: PortalBoardTarget,
): List<PortalQuestionReply>? = withContext(Dispatchers.Main) {
    val credentials = AndroidSchoolCredentials(context.applicationContext)
    val password = credentials.read(server, student)
    fun request() = AndroidPortalClient.Request(
        student, password, {}, "eclass", null, listOf(course), questionTarget = target,
    )
    try {
        retrySchoolRead { runBackgroundBrowser(context, server, request()) }?.questionReplies
    } catch (_: SchoolCredentialsRejected) {
        password?.let { credentials.discardRejected(server, student, it) }
        null
    }
}

private suspend fun retrySchoolRead(read: suspend () -> AndroidPortalClient.Result?): AndroidPortalClient.Result? =
    try { read() } catch (_: SchoolPortalSessionExpired) {
        try { read() } catch (_: SchoolPortalSessionExpired) { null }
    }

private suspend fun runBackgroundBrowser(
    context: Context, server: String, request: AndroidPortalClient.Request,
): AndroidPortalClient.Result? =
    try {
        withTimeoutOrNull(75_000) { runSchoolBrowser(context, server, request) }
            ?: request.boardsReadSoFar?.let { partial ->
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "eclass_partial courses=${partial.courses.size}")
                AndroidPortalClient.Result(boards = partial)
            }
    } catch (e: CancellationException) { throw e }
    catch (e: SchoolCredentialsRejected) { throw e }
    catch (e: SchoolPortalSessionExpired) { throw e }
    catch (_: Exception) { null }

internal suspend fun runSchoolBrowser(
    context: Context, server: String, request: AndroidPortalClient.Request,
): AndroidPortalClient.Result = try {
    SchoolPortalSessions.use(context, server, request) { session, verified ->
        if (request.result.isCompleted) return@use request.result.await()
        val browser = SchoolSyncBrowser(context, server, request, session, verified)
        try {
            browser.start()
            request.result.await()
        } finally {
            browser.close()
        }
    }
} finally {
    request.password = null
    request.result.cancel()
}
