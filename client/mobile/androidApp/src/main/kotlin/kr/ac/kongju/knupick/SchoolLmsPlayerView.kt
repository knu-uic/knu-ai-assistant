package kr.ac.kongju.knupick

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.webkit.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kr.ac.kongju.knupick.data.LmsPageRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

/** The same authenticated school viewer can live inside LMS or a general school-page screen. */
internal class SchoolLmsPlayerView(
    private val activity: ComponentActivity,
    private val request: LmsPageRequest,
    private val filePicker: LmsFilePicker,
    private val inlineMode: Boolean,
    private val onClosed: () -> Unit,
    private val onFullscreenChanged: (Boolean) -> Unit = {},
    private val onDocumentHeightChanged: (Int) -> Unit = {},
) : FrameLayout(activity) {
    private var destroyed = false
    private var fullscreenHost: FrameLayout? = null
    private lateinit var root: FrameLayout
    private lateinit var pageHost: FrameLayout
    private lateinit var chrome: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var exitFullscreen: TextView
    private lateinit var speedHoldBadge: TextView
    private lateinit var progress: ProgressBar
    private lateinit var pageTitle: TextView
    private lateinit var origin: TextView
    private lateinit var error: TextView
    private lateinit var loading: LinearLayout
    private lateinit var loadingLabel: TextView
    private val pages = mutableListOf<WebView>()
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var launchJob: Job? = null
    private var launchGeneration = 0L
    private val directPlayer = request.directPlayer
    private val inlineCanvasDetail = inlineMode && SchoolPlayerUi.isCanvasDetail(Uri.parse(request.url).path.orEmpty())
    private val fitInlineWidth = (inlineMode && directPlayer) || inlineCanvasDetail
    private val showLoadingOverlay = inlineMode || directPlayer
    private val courseId = request.courseId
    private var moduleItemId: String? = null
    private val sourceUrl = request.url
    private var openingCanvasPage = false
    private var canvasReconnectAttempted = false
    private val loadingMessage = if (request.isVideo) "학교 플레이어 연결 중…" else "학교 자료 불러오는 중…"
    private var fullscreen: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var pageFullscreen = false
    private var fullscreenModeApplied = false
    private val isFullscreen get() = fullscreen != null || pageFullscreen
    private var oldOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private val current get() = pages.lastOrNull()
    private val playerGestures by lazy {
        activity.assets.open("lms-player-gestures.js").bufferedReader().use { it.readText() }
            .replace("__KNU_PLAYER_DEBUG__", BuildConfig.DEBUG.toString())
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun https(value: String?): Boolean = runCatching {
        val uri = Uri.parse(value.orEmpty())
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)

    init {
        val id = courseId
        val uri = Uri.parse(sourceUrl)
        val student = AndroidAcademicStore(activity).read(AndroidSessionStore(activity).serverUrl)?.student_id
        val valid = SchoolPlayerUi.isCanvasCoursePage(uri, id) && student != null
        moduleItemId = Regex("^/courses/$id/modules/items/([1-9][0-9]*)/?$")
            .matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
        root = FrameLayout(activity).apply { setBackgroundColor(Color.WHITE) }
        chrome = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
        val toolbar = LinearLayout(activity).apply { gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, dp(6), 0) }
        fun button(label: String, description: String, click: () -> Unit) = TextView(activity).apply {
            text = label; textSize = 16f; setTextColor(Color.rgb(21, 83, 156)); gravity = android.view.Gravity.CENTER
            contentDescription = description; isClickable = true; isFocusable = true; setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        toolbar.addView(button("‹", "뒤로가기") { if (!handleBack()) onClosed() })
        val heading = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        pageTitle = TextView(activity).apply { text = if (directPlayer) "강의 시청" else "학교 강의실"; textSize = 14f; setTextColor(Color.rgb(20, 37, 63)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        origin = TextView(activity).apply { text = uri.host; textSize = 10f; setTextColor(Color.rgb(101, 116, 139)); maxLines = 1 }
        heading.addView(pageTitle); heading.addView(origin)
        toolbar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(button("⛶", "전체화면") {
            pageFullscreen = true
            applyFullscreenMode()
        })
        toolbar.addView(button("↻", "다시 연결") {
            retryPage()
        })
        toolbar.addView(button("닫기", "강의실 닫기", onClosed))
        header = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        chrome.addView(header, LinearLayout.LayoutParams(-1, -2))
        header.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        header.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))
        error = TextView(activity).apply {
            visibility = View.GONE; textSize = 13f; setTextColor(Color.rgb(173, 50, 60)); setPadding(dp(16), dp(12), dp(16), dp(12))
            text = "학교 페이지를 불러오지 못했습니다. 연결을 확인한 뒤 새로고침해주세요."
        }
        header.addView(error, LinearLayout.LayoutParams(-1, -2))
        pageHost = FrameLayout(activity)
        chrome.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        loading = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setBackgroundColor(Color.WHITE); isClickable = true
            visibility = if (showLoadingOverlay) View.VISIBLE else View.GONE
            addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(32), dp(32)))
            loadingLabel = TextView(activity).apply {
                text = loadingMessage
                textSize = 14f; gravity = android.view.Gravity.CENTER
                setTextColor(Color.rgb(101, 116, 139)); setPadding(0, dp(14), 0, 0)
            }
            addView(loadingLabel)
        }
        pageHost.addView(loading, FrameLayout.LayoutParams(-1, -1))
        speedHoldBadge = TextView(activity).apply {
            text = "2배속"; textSize = 14f; setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            visibility = View.GONE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(speedHoldBadge, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(64)
        })
        exitFullscreen = TextView(activity).apply {
            text = "⤡"; textSize = 24f; setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            contentDescription = "전체화면 종료"
            visibility = View.GONE; isClickable = true; isFocusable = true
            setOnClickListener { leaveFullscreen() }
        }
        root.addView(exitFullscreen, FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.TOP or android.view.Gravity.END).apply {
            topMargin = dp(8); marginEnd = dp(8)
        })
        addView(root, FrameLayout.LayoutParams(-1, -1))
        if (inlineMode) {
            header.visibility = View.GONE
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            if (!inlineMode && !isFullscreen) view.setPadding(bars.left, bars.top, bars.right, bars.bottom) else view.setPadding(0, 0, 0, 0)
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            (exitFullscreen.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = cutout.top + dp(8); marginEnd = cutout.right + dp(8)
                exitFullscreen.layoutParams = this
            }
            insets
        }
        when {
            !valid -> showLaunchError("강의 실행 정보를 확인하지 못했습니다.")
            directPlayer -> launchPlayer()
            else -> openCanvasPage()
        }
    }

    private fun launchPlayer() {
        val generation = ++launchGeneration
        launchJob?.cancel()
        leaveFullscreen()
        destroyPages()
        loading.visibility = View.VISIBLE
        loading.bringToFront()
        error.visibility = View.GONE
        progress.isIndeterminate = true
        progress.visibility = View.VISIBLE
        val itemId = moduleItemId
        val session = AndroidSessionStore(activity)
        val server = session.serverUrl
        val store = AndroidAcademicStore(activity)
        val student = store.read(server)?.student_id
        if (itemId == null || student == null) {
            showLaunchError("강의 실행 정보를 확인하지 못했습니다. 목록으로 돌아가 LMS를 동기화해주세요.")
            return
        }
        launchJob = requests.launch {
            try {
                val launchUrl = withTimeout(60000) {
                    SchoolSyncCoordinator.mutex.withLock {
                        withContext(Dispatchers.IO) {
                            val reader = schoolCanvasReader(activity, student)
                            try { reader.playerLaunch(student, courseId, itemId) }
                            finally { reader.close() }
                        }
                    }
                }
                if (generation != launchGeneration || activity.isFinishing || activity.isDestroyed || destroyed) return@launch
                if (session.serverUrl != server || store.read(server, student) == null) { onClosed(); return@launch }
                // The school signs and posts the LTI launch in its borderless
                // page. Keep it together with its media and document frames
                // so parent/frame messages and attendance scripts keep working.
                createPage().loadUrl(launchUrl)
            } catch (_: TimeoutCancellationException) {
                showLaunchError("학교 플레이어 연결이 지연되고 있습니다. 다시 연결해주세요.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                showLaunchError(when (e) {
                    is LmsSessionExpired -> "학교 LMS 로그인이 만료되었습니다. 목록으로 돌아가 LMS를 동기화해주세요."
                    is LmsFetchFailed -> "학교 플레이어를 실행하지 못했습니다 (${e.status}). 다시 연결해주세요."
                    else -> "학교 플레이어에 연결하지 못했습니다. 연결 상태를 확인하고 다시 시도해주세요."
                })
            }
        }
    }

    private fun openCanvasPage() {
        if (launchJob?.isActive == true) return
        if (!SchoolPlayerUi.isCanvasCoursePage(Uri.parse(sourceUrl), courseId)) {
            showLaunchError("강의 실행 정보를 확인하지 못했습니다.")
            return
        }
        openingCanvasPage = true
        canvasReconnectAttempted = false
        error.visibility = View.GONE
        loadingLabel.text = loadingMessage
        destroyPages()
        if (CookieManager.getInstance().getCookie(sourceUrl).isNullOrBlank()) reconnectCanvasPage()
        else createPage().loadUrl(sourceUrl)
    }

    private fun interceptCanvasLogin(view: WebView, url: Uri): Boolean {
        if (view !== current || !openingCanvasPage || !SchoolPlayerUi.isCanvasLogin(url)) return false
        reconnectCanvasPage()
        return true
    }

    private fun reconnectCanvasPage() {
        if (launchJob?.isActive == true) return
        current?.apply { visibility = View.GONE; stopLoading() }
        val session = AndroidSessionStore(activity)
        val server = session.serverUrl
        val store = AndroidAcademicStore(activity)
        val student = store.read(server)?.student_id
        val retryMessage = "학교 LMS에 자동으로 다시 연결하지 못했습니다."
        if (student == null || canvasReconnectAttempted) {
            showLaunchError(retryMessage)
            return
        }

        canvasReconnectAttempted = true
        error.visibility = View.GONE
        loadingLabel.text = "학교 LMS 다시 연결 중…"
        loading.visibility = View.VISIBLE
        loading.bringToFront()
        launchJob = requests.launch {
            try {
                val restored = withTimeoutOrNull(120_000) {
                    val context = activity.applicationContext
                    val password = AndroidSchoolCredentials(context).read(server, student)
                    reconnectSchoolLms(context, server, student, password, reuseVerifiedSession = true)
                }
                if (activity.isFinishing || activity.isDestroyed || destroyed) return@launch
                if (session.serverUrl != server || store.read(server)?.student_id != student) { onClosed(); return@launch }
                if (restored != true) {
                    showLaunchError(retryMessage)
                    return@launch
                }
                loadingLabel.text = loadingMessage
                destroyPages()
                createPage().loadUrl(sourceUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showLaunchError(retryMessage)
            }
        }
    }

    private fun retryPage() {
        when {
            directPlayer -> launchPlayer()
            openingCanvasPage || current == null -> openCanvasPage()
            else -> current?.reload()
        }
    }

    private fun showLaunchError(message: String) {
        speedHoldBadge.visibility = View.GONE
        loading.visibility = View.GONE
        progress.visibility = View.INVISIBLE
        error.text = if (inlineMode) "$message\n\n다시 연결" else message
        if (inlineMode) {
            if (error.parent !== pageHost) {
                (error.parent as? ViewGroup)?.removeView(error)
                error.setBackgroundColor(Color.WHITE)
                pageHost.addView(error, FrameLayout.LayoutParams(-1, -1))
            }
            error.gravity = android.view.Gravity.CENTER
            error.setOnClickListener { retryPage() }
            error.bringToFront()
        }
        error.visibility = View.VISIBLE
    }

    private fun createPage(openerUrl: String? = null): WebView {
        speedHoldBadge.visibility = View.GONE
        val web = if (inlineMode) {
            object : WebView(activity) {
                private var reportedHeight = 0
                private var measuring = false

                override fun onDraw(canvas: Canvas) {
                    super.onDraw(canvas)
                    if (this !== current || isFullscreen || !isShown) return
                    if (!fitInlineWidth) {
                        val range = computeVerticalScrollRange()
                        if (range != reportedHeight) post { publishHeight(range) }
                        return
                    }
                    if (measuring) return
                    measuring = true
                    // Coalesce rapid draws while the school loads or plays media.
                    postDelayed({
                        if (this !== current || destroyed || isFullscreen || !isShown) {
                            measuring = false
                        } else {
                            evaluateJavascript(SchoolPlayerUi.inlineContentHeight) { result ->
                                measuring = false
                                if (result == "null") publishHeight(computeVerticalScrollRange())
                                else result.toIntOrNull()?.let(::publishHeight)
                            }
                        }
                    }, 180)
                }

                private fun publishHeight(height: Int) {
                    if (this !== current || destroyed || isFullscreen || height <= 0) return
                    val bounded = height.coerceAtMost(30_000)
                    if (reportedHeight != bounded) {
                        reportedHeight = bounded
                        onDocumentHeightChanged(bounded)
                    }
                }
            }
        } else WebView(activity)
        web.isHorizontalScrollBarEnabled = !fitInlineWidth
        if (inlineCanvasDetail) {
            web.isVerticalScrollBarEnabled = false
            web.overScrollMode = View.OVER_SCROLL_NEVER
        }
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            allowFileAccess = false; allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = !fitInlineWidth; loadWithOverviewMode = !fitInlineWidth
            setSupportMultipleWindows(true); javaScriptCanOpenWindowsAutomatically = true
            setSupportZoom(!fitInlineWidth)
            builtInZoomControls = !fitInlineWidth; displayZoomControls = false
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(web, true) }
        val userAgent = web.settings.userAgentString
        val gestures = playerGestures
        // Show the hold badge and keep an active player gesture out of the inline page's scroll.
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun setSpeedHold(active: Boolean) {
                web.post {
                    if (web === current && !activity.isFinishing && !activity.isDestroyed && !destroyed) {
                        if (inlineMode && !isFullscreen) web.parent?.requestDisallowInterceptTouchEvent(active)
                        speedHoldBadge.visibility = if (active) View.VISIBLE else View.GONE
                        if (active) { speedHoldBadge.bringToFront(); exitFullscreen.bringToFront() }
                    }
                }
            }
        }, "KnuPlayerGestureUi")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                SchoolPlayerUi.resourceResponse(request, userAgent, gestures) ?: super.shouldInterceptRequest(view, request)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame && !request.hasGesture() && interceptCanvasLogin(view, request.url)) return true
                if (https(request.url.toString())) return false
                if (request.url.toString() == "about:blank") return false
                if (request.isForMainFrame && request.hasGesture() && request.url.scheme in listOf("mailto", "tel"))
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                return true
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                filePicker.cancel(view)
                if (interceptCanvasLogin(view, Uri.parse(url.orEmpty()))) return
                if (view === current) {
                    error.visibility = View.GONE; progress.isIndeterminate = false; progress.visibility = View.VISIBLE
                    origin.text = Uri.parse(url.orEmpty()).host.orEmpty()
                    if (showLoadingOverlay) { loading.visibility = View.VISIBLE; loading.bringToFront() }
                }
            }
            override fun onPageFinished(view: WebView, url: String?) {
                if (openingCanvasPage && view === current) {
                    val finishedUrl = Uri.parse(url.orEmpty())
                    if (view.visibility != View.VISIBLE || interceptCanvasLogin(view, finishedUrl)) return
                    if (SchoolPlayerUi.isCanvasCoursePage(finishedUrl, courseId)) openingCanvasPage = false
                }
                CookieManager.getInstance().flush()
                view.evaluateJavascript(SchoolPlayerUi.pageUi(directPlayer, fitInlineWidth), null)
                if (view === current) loading.visibility = View.GONE
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, detail: WebResourceError) {
                if (request.isForMainFrame && view === current && view.visibility == View.VISIBLE)
                    showLaunchError("학교 페이지를 불러오지 못했습니다. 연결 상태를 확인하고 다시 연결해주세요.")
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (!request.isForMainFrame || view !== current || view.visibility != View.VISIBLE) return
                if (openingCanvasPage && response.statusCode == 401) reconnectCanvasPage()
                else
                    showLaunchError("학교 페이지를 불러오지 못했습니다 (${response.statusCode}). 다시 연결해주세요.")
            }
        }
        web.setDownloadListener { url, agent, disposition, mimeType, _ ->
            if (destroyed || web !== current || activity.isFinishing || activity.isDestroyed) return@setDownloadListener
            val pageUrl = web.url?.takeUnless { it == "about:blank" } ?: openerUrl
            val queued = runCatching {
                LmsAttachmentDownload.enqueue(activity, pageUrl, url, agent, disposition, mimeType)
            }.getOrDefault(false)
            if (pages.size > 1 && (web.url.isNullOrBlank() || web.url == "about:blank")) removePage(web)
            loading.visibility = View.GONE
            progress.visibility = View.INVISIBLE
            val message = if (queued) "첨부파일 다운로드를 시작했습니다." else "첨부파일 다운로드를 시작하지 못했습니다."
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG && message.message().startsWith("KNU_PLAYER_UI:")) {
                    android.util.Log.d("SchoolPlayerUi", message.message())
                    return true
                }
                return super.onConsoleMessage(message)
            }
            override fun onProgressChanged(view: WebView, value: Int) {
                if (view === current) { progress.progress = value; progress.visibility = if (value == 100) View.INVISIBLE else View.VISIBLE }
            }
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (view === current && !directPlayer) pageTitle.text = title?.takeIf { it.isNotBlank() } ?: "학교 강의실"
            }
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, message: Message): Boolean {
                if (pages.size >= 5 || !https(view.url)) return false
                val child = createPage(view.url)
                (message.obj as WebView.WebViewTransport).webView = child
                message.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) { if (pages.size > 1) removePage(window) }
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                val url = view.url
                if (!destroyed && view === current && view.isShown && https(url) &&
                    Uri.parse(url).host == "knulms.kongju.ac.kr"
                ) filePicker.open(view, params, callback)
                else callback.onReceiveValue(null)
                return true
            }
            override fun onShowCustomView(view: View, callback: CustomViewCallback) = showFullscreen(view, callback)
            override fun onHideCustomView() = hideFullscreen()
        }
        pages.forEach { it.visibility = View.GONE }
        pages += web
        pageHost.addView(web, FrameLayout.LayoutParams(-1, -1))
        if (showLoadingOverlay) { loading.visibility = View.VISIBLE; loading.bringToFront() }
        return web
    }
    private fun removePage(web: WebView) {
        filePicker.cancel(web)
        speedHoldBadge.visibility = View.GONE
        leaveFullscreen()
        pageHost.removeView(web); pages.remove(web); web.stopLoading(); web.destroy()
        current?.let {
            it.visibility = View.VISIBLE; origin.text = Uri.parse(it.url.orEmpty()).host.orEmpty()
            if (!directPlayer) pageTitle.text = it.title ?: "학교 강의실"
        }
    }
    private fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreen != null) { callback.onCustomViewHidden(); return }
        fullscreen = view; fullscreenCallback = callback
        (view.parent as? ViewGroup)?.removeView(view)
        applyFullscreenMode()
    }
    private fun hideFullscreen() {
        val view = fullscreen ?: return
        (view.parent as? ViewGroup)?.removeView(view); fullscreen = null
        val callback = fullscreenCallback
        fullscreenCallback = null
        callback?.onCustomViewHidden()
        applyFullscreenMode()
    }
    private fun leaveFullscreen() {
        pageFullscreen = false
        hideFullscreen()
        applyFullscreenMode()
    }
    private fun applyFullscreenMode() {
        fun place(view: View, parent: FrameLayout, params: FrameLayout.LayoutParams, index: Int = -1) {
            if (view.parent !== parent) {
                (view.parent as? ViewGroup)?.removeView(view)
                parent.addView(view, index, params)
            } else view.layoutParams = params
        }
        val host = if (isFullscreen) fullscreenHost ?: FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK); isClickable = true; keepScreenOn = true
            (activity.window.decorView as ViewGroup).addView(this, ViewGroup.LayoutParams(-1, -1))
            fullscreenHost = this
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                (exitFullscreen.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                    params.topMargin = cutout.top + dp(8); params.marginEnd = cutout.right + dp(8)
                    exitFullscreen.layoutParams = params
                }
                insets
            }
        } else root
        if (pageFullscreen) place(chrome, host, FrameLayout.LayoutParams(-1, -1), 0)
        else place(chrome, root, FrameLayout.LayoutParams(-1, -1), 0)
        fullscreen?.let { place(it, host, FrameLayout.LayoutParams(-1, -1)) }
        place(speedHoldBadge, host, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(if (isFullscreen || inlineMode) 16 else 64)
        })
        place(exitFullscreen, host, FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.TOP or android.view.Gravity.END).apply {
            topMargin = dp(8); marginEnd = dp(8)
        })
        if (!isFullscreen) {
            fullscreenHost?.let { (it.parent as? ViewGroup)?.removeView(it) }
            fullscreenHost = null
        }
        chrome.visibility = if (fullscreen != null) View.GONE else View.VISIBLE
        header.visibility = if (isFullscreen || inlineMode) View.GONE else View.VISIBLE
        exitFullscreen.visibility = if (isFullscreen) View.VISIBLE else View.GONE
        exitFullscreen.bringToFront()
        if (speedHoldBadge.visibility == View.VISIBLE) speedHoldBadge.bringToFront()
        (speedHoldBadge.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = dp(if (isFullscreen || inlineMode) 16 else 64)
            speedHoldBadge.layoutParams = this
        }
        root.setBackgroundColor(if (isFullscreen) Color.BLACK else Color.WHITE)
        if (fullscreenModeApplied != isFullscreen) {
            if (isFullscreen) {
                oldOrientation = activity.requestedOrientation
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                WindowInsetsControllerCompat(activity.window, host).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            } else {
                activity.requestedOrientation = oldOrientation
                WindowInsetsControllerCompat(activity.window, root).show(WindowInsetsCompat.Type.systemBars())
            }
            fullscreenModeApplied = isFullscreen
            onFullscreenChanged(isFullscreen)
        }
        ViewCompat.requestApplyInsets(host)
    }
    fun handleBack(): Boolean {
        return when {
            isFullscreen -> { leaveFullscreen(); true }
            pages.size > 1 -> { current?.let(::removePage); true }
            !inlineMode && !directPlayer && current?.canGoBack() == true -> { current?.goBack(); true }
            else -> false
        }
    }
    fun resume() {
        if (destroyed) return
        pages.forEach { it.onResume() }
        keepScreenOn = true
    }
    fun pause() {
        if (destroyed) return
        speedHoldBadge.visibility = View.GONE
        pages.forEach { it.onPause() }
        CookieManager.getInstance().flush()
        keepScreenOn = false
    }
    fun destroy() {
        if (destroyed) return
        requests.cancel()
        leaveFullscreen()
        destroyPages()
        keepScreenOn = false
        destroyed = true
    }
    private fun destroyPages() {
        if (::speedHoldBadge.isInitialized) speedHoldBadge.visibility = View.GONE
        pages.toList().forEach {
            filePicker.cancel(it)
            pageHost.removeView(it)
            it.stopLoading()
            it.destroy()
        }
        pages.clear()
    }
}
