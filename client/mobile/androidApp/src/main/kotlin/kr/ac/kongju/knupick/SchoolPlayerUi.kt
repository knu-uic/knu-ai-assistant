package kr.ac.kongju.knupick

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/** UI-only adapter for the school's UniPlayer; the school still owns playback and reporting. */
internal object SchoolPlayerUi {
    private const val canvasDetailPattern = """^\/courses\/[0-9]+\/(?:assignments|discussion_topics)\/[0-9]+\/?$"""
    private val canvasDetailPath = Regex(canvasDetailPattern)
    fun isCanvasDetail(path: String) = canvasDetailPath.matches(path)

    fun isCanvasCoursePage(url: Uri, courseId: Int): Boolean {
        if (!isSchoolHttps(url) || url.host != "knulms.kongju.ac.kr" || courseId <= 0) return false
        val path = url.path.orEmpty()
        return path == "/courses/$courseId" || path.startsWith("/courses/$courseId/")
    }

    fun isCanvasLogin(url: Uri): Boolean {
        if (!isSchoolHttps(url)) return false
        val path = url.path.orEmpty()
        return url.host in schoolLoginHosts ||
            (url.host == "knulms.kongju.ac.kr" && (path == "/login" || path.startsWith("/login/")))
    }

    private fun isSchoolHttps(url: Uri): Boolean =
        url.scheme == "https" && url.userInfo == null && url.port in listOf(-1, 443)

    private val nativeControls = Regex(
        "(<use_android_html5_default_controls\\b[^>]*>)\\s*(?:false|true)\\s*(</use_android_html5_default_controls\\s*>)",
        RegexOption.IGNORE_CASE,
    )

    // The school layout can grow to the WebView's viewport. Size the native
    // scroll area from visible content instead of the surrounding layout.
    val inlineContentHeight = """
        (() => {
            function contentBottom(root, view) {
                let bottom = 0;
                function include(element, rect) {
                    if (rect.width > 0 && rect.height > 0 && rect.right > 0 && rect.left < view.innerWidth &&
                        view.getComputedStyle(element).visibility === 'visible') {
                        bottom = Math.max(bottom, rect.bottom + view.scrollY);
                    }
                }
                const doc = root.ownerDocument;
                const text = doc.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                const range = doc.createRange();
                while (text.nextNode()) {
                    const node = text.currentNode;
                    const parent = node.parentElement;
                    if (!node.textContent.trim() || !parent || /^(STYLE|SCRIPT|NOSCRIPT)$/.test(parent.tagName)) continue;
                    if (parent.closest('.screenreader-only, .sr-only')) continue;
                    range.selectNodeContents(node);
                    include(parent, range.getBoundingClientRect());
                }
                for (const element of root.querySelectorAll('iframe, img, video, audio, canvas, input, select, textarea, button, svg, object, embed')) {
                    if (!element.closest('.screenreader-only, .sr-only')) include(element, element.getBoundingClientRect());
                }
                return bottom;
            }
            function measure(doc, depth) {
                const view = doc.defaultView;
                if (!view || doc.location.origin !== 'https://knulms.kongju.ac.kr') return null;
                if (/$canvasDetailPattern/.test(doc.location.pathname)) {
                    const roots = doc.querySelectorAll('#content, #right-side');
                    if (!roots.length) return null;
                    const bottom = Math.max(...Array.from(roots, root => contentBottom(root, view)));
                    return bottom > 0 ? bottom + 12 : 0;
                }
                if (/^\/learningx\/lti\/lecture_attendance\/items\/view\/[0-9]+\/?$/.test(doc.location.pathname)) {
                    const body = doc.querySelector('.xn-lecture-attendance-item-learn');
                    const bottom = body ? contentBottom(body, view) : 0;
                    return bottom > 0 ? bottom + 12 : 0;
                }
                if (depth >= 3) return null;
                for (const frame of doc.querySelectorAll('iframe')) {
                    const child = frame.contentDocument;
                    if (!child || !child.location || child.location.origin !== doc.location.origin) continue;
                    const bottom = measure(child, depth + 1);
                    if (bottom !== null) return bottom > 0 ? frame.getBoundingClientRect().top + view.scrollY + bottom : 0;
                }
                return null;
            }
            const bottom = measure(document, 0);
            return bottom === null ? null : Math.ceil(bottom * window.devicePixelRatio);
        })();
    """.trimIndent()

    // The player reads this setting before creating its media controls, including
    // inside cross-origin LTI frames. Use that supported switch rather than
    // replacing the video element or any school JavaScript/event handlers.
    fun resourceResponse(request: WebResourceRequest, userAgent: String, gestures: String): WebResourceResponse? {
        val uri = request.url
        val settings = uri.path == "/settings/viewer/uniplayer/uniplayer_settings.xml"
        val script = uri.path == "/viewer/uniplayer/custom/uniplayer_cscript.js"
        if (request.method != "GET" || uri.scheme != "https" || uri.host != "kools.kongju.ac.kr" ||
            uri.port !in listOf(-1, 443) || uri.userInfo != null ||
            (!settings && !script)) return null

        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "identity")
                request.requestHeaders.forEach { (name, value) ->
                    if (name.equals("Accept", true) || name.equals("Accept-Language", true) || name.equals("Referer", true))
                        setRequestProperty(name, value)
                }
                CookieManager.getInstance().getCookie(uri.toString())?.let { setRequestProperty("Cookie", it) }
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                if (BuildConfig.DEBUG) Log.d("SchoolPlayerUi", "UI resource unavailable: ${connection.responseCode}")
                return null
            }
            val original = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            // All other settings (seek bounds, rate limits, tracking, etc.) are
            // returned byte-for-byte as text. Never cache one lecture's policy
            // and reuse it for a different launch.
            val enabled = if (settings) {
                if (!nativeControls.containsMatchIn(original)) {
                    if (BuildConfig.DEBUG) Log.d("SchoolPlayerUi", "Native control setting not recognized")
                    return null
                }
                nativeControls.replace(original) { "${it.groupValues[1]}true${it.groupValues[2]}" }
            } else original + "\n;\n" + gestures
            val headers = connection.headerFields.entries.filter { (name, _) ->
                name != null && name.lowercase() !in setOf(
                    "content-length", "content-encoding", "transfer-encoding", "connection", "set-cookie", "cache-control", "etag",
                )
            }.associate { (name, values) -> name!! to values.joinToString(", ") }.toMutableMap()
            headers["Cache-Control"] = "no-store"
            connection.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.forEach { (_, values) ->
                values.forEach { CookieManager.getInstance().setCookie(uri.toString(), it) }
            }
            if (BuildConfig.DEBUG) Log.d("SchoolPlayerUi", if (settings) "Native controls enabled" else "Player gestures attached")
            WebResourceResponse(if (settings) "application/xml" else "application/javascript", "UTF-8", 200, "OK", headers, enabled.byteInputStream(Charsets.UTF_8))
        } catch (e: Exception) {
            // A UI adaptation failure must not replace the school's own error
            // handling or make a previously playable lecture unavailable.
            if (BuildConfig.DEBUG) Log.d("SchoolPlayerUi", "UI resource adaptation failed: ${e.javaClass.simpleName}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    // Canvas and LearningX nest the viewer in iframes. Adapt only school UI,
    // including frames inserted after page load. Playback/reporting stays intact.
    fun pageUi(hideSchoolNavigation: Boolean, fitInlineWidth: Boolean): String = """
        (() => {
            const hosts = new Set(['knulms.kongju.ac.kr', 'kools.kongju.ac.kr']);
            const visited = new WeakSet();
            function install(doc) {
                try {
                    if (!hosts.has(doc.location.hostname) || doc.location.protocol !== 'https:' || visited.has(doc)) return;
                    visited.add(doc);
                    if (($hideSchoolNavigation || $fitInlineWidth) && doc.location.hostname === 'knulms.kongju.ac.kr' &&
                        /^\/learningx\/lti\/lecture_attendance\/items\/view\/[0-9]+\/?$/.test(doc.location.pathname)) {
                        const style = doc.createElement('style');
                        // LearningX's back link opens the school list. The
                        // app supplies its own way back to the weekly list.
                        if ($hideSchoolNavigation) style.textContent =
                            '.xnlailct-button-go_to_list, .xnlail-unpublished-description-go_to_list { display: none !important; }';
                        if ($fitInlineWidth) style.textContent += `
                            html, body {
                                max-inline-size: 100% !important;
                                overflow-x: clip !important;
                            }
                            .xnlailct-button-wrapper:has(.xnlailct-button-go_to_list):not(:has(.xnlailct-button-wrapper-right > *)) {
                                display: none !important;
                            }
                            .xnlail-component-title {
                                margin-block-start: 0 !important;
                                padding-block-start: 10px !important;
                            }
                            .xnlailct-title {
                                color: #14253f !important;
                                font-size: 17px !important;
                                font-weight: 600 !important;
                                line-height: 1.4 !important;
                            }
                            body :where(div, main, section, article, header, h1, h2, h3, h4, p, span) {
                                min-inline-size: 0;
                                overflow-wrap: anywhere;
                            }
                            body :where(img, iframe, video, canvas, svg) {
                                max-inline-size: 100% !important;
                            }
                            body pre {
                                white-space: pre-wrap;
                                overflow-wrap: anywhere;
                            }
                        `;
                        (doc.head || doc.documentElement).appendChild(style);
                    }
                    if ($fitInlineWidth && doc.location.hostname === 'knulms.kongju.ac.kr' &&
                        /$canvasDetailPattern/.test(doc.location.pathname)) {
                        const style = doc.createElement('style');
                        style.textContent = `
                            html, body {
                                margin: 0 !important;
                                max-inline-size: 100% !important;
                                overflow: hidden !important;
                                overscroll-behavior: none;
                            }
                            body:has(#content) :is(#header, #mobile-header, #mobileContextNavContainer, #left-side,
                                #breadcrumbs, .ic-app-nav-toggle-and-crumbs, .instui-topnav-container) {
                                display: none !important;
                            }
                            :is(#application, #wrapper, #main, #not_right_side, #content-wrapper, #content,
                                #right-side-wrapper, #right-side) {
                                box-sizing: border-box;
                                inline-size: 100% !important;
                                min-inline-size: 0 !important;
                                max-inline-size: 100% !important;
                                min-block-size: 0 !important;
                                margin: 0 !important;
                            }
                            #main { display: block !important; }
                            #content, #right-side { padding: 8px 12px 0 !important; }
                            :is(#content, #right-side) {
                                overflow-wrap: anywhere;
                            }
                            :is(#content, #right-side) :where(img, iframe, video, canvas, svg, input, select, textarea, table) {
                                max-inline-size: 100% !important;
                            }
                            #content pre { white-space: pre-wrap; }
                        `;
                        (doc.head || doc.documentElement).appendChild(style);
                    }
                    function update(frame) {
                        const url = new URL(frame.getAttribute('src') || 'about:blank', doc.baseURI);
                        let child = null;
                        try { child = frame.contentDocument; } catch (_) {}
                        const childTrusted = child && child.location.protocol === 'https:' && hosts.has(child.location.hostname);
                        if (!childTrusted && url.href !== 'about:blank' && (url.protocol !== 'https:' || !hosts.has(url.hostname))) return;
                        frame.allowFullscreen = true;
                        const directives = (frame.getAttribute('allow') || '').split(';')
                            .map(value => value.trim()).filter(value => value && !/^fullscreen(?:\s|$)/i.test(value));
                        directives.push('fullscreen https://knulms.kongju.ac.kr https://kools.kongju.ac.kr');
                        const allow = directives.join('; ');
                        if (frame.getAttribute('allow') !== allow) frame.setAttribute('allow', allow);
                        try { if (childTrusted) install(child); } catch (_) {}
                    }
                    function scan(node) {
                        if (node.nodeType !== 1 && node.nodeType !== 9) return;
                        if (node.tagName === 'IFRAME') update(node);
                        node.querySelectorAll('iframe').forEach(update);
                    }
                    scan(doc);
                    new MutationObserver(records => {
                        for (const record of records) {
                            if (record.type === 'attributes') update(record.target);
                            else record.addedNodes.forEach(scan);
                        }
                    }).observe(doc, {childList: true, subtree: true, attributes: true, attributeFilter: ['src']});
                    doc.addEventListener('load', event => {
                        if (event.target.tagName === 'IFRAME') update(event.target);
                    }, true);
                } catch (_) {}
            }
            if (!window.__knuSchoolPageUi) {
                window.__knuSchoolPageUi = true;
                install(document);
            }
        })();
    """.trimIndent()
}
