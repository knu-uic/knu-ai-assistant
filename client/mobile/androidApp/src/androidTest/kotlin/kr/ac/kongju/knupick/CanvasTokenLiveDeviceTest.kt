package kr.ac.kongju.knupick

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.MemorySessionStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume

@RunWith(AndroidJUnit4::class)
class CanvasTokenLiveDeviceTest {
    @Test fun tryOpeningTheSchoolWebPageWithTheStoredCanvasToken() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_canvas_token_webview") == "true")
        val context = instrumentation.targetContext
        val account = checkNotNull(AndroidAcademicStore(context).read(AndroidSessionStore(context).serverUrl))
        val credential = checkNotNull(AndroidCanvasTokens(context).read(account.student_id))
        val host = "knulms.kongju.ac.kr"
        val page = "https://$host/profile/settings"
        val client = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 15_000 }
            engine { config {
                addNetworkInterceptor { chain ->
                    val request = chain.request()
                    check(request.url.isHttps && request.url.host == host && request.header("Cookie") == null)
                    chain.proceed(request)
                }
            } }
        }
        try {
            val api = client.get("https://$host/api/v1/users/self/profile") {
                header(HttpHeaders.Authorization, "Bearer ${credential.token}")
                header(HttpHeaders.Accept, "application/json")
            }
            check(api.status.isSuccess()) { "The saved token is not accepted by the Canvas API." }
            val direct = client.get(page) {
                header(HttpHeaders.Authorization, "Bearer ${credential.token}")
                header(HttpHeaders.Accept, "text/html")
            }
            val exchange = client.get("https://$host/login/session_token") {
                header(HttpHeaders.Authorization, "Bearer ${credential.token}")
                header(HttpHeaders.Accept, "application/json")
                parameter("return_to", page)
            }
            val sessionUrl = if (exchange.status.isSuccess()) {
                runCatching {
                    val body = exchange.bodyAsText().substringAfter("while(1);").trim()
                    Json.parseToJsonElement(body).jsonObject["session_url"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()?.let(Uri::parse)?.takeIf { it.scheme == "https" && it.host == host && it.userInfo == null }
            } else null
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nCanvas API=${api.status.value}, web HTML with bearer=${direct.status.value}, " +
                    "session exchange=${exchange.status.value}, same-origin launch URL=${sessionUrl != null}\n")
            })
            val result = withContext(Dispatchers.Main) {
                WebView.setDataDirectorySuffix("canvas_webview_check_" + UUID.randomUUID())
                val cookies = CookieManager.getInstance()
                check(cookies.getCookie(page).isNullOrBlank()) { "The isolated WebView is not empty." }
                val bearerOnly = openSchoolPage(context, Uri.parse(page), host, mapOf(HttpHeaders.Authorization to "Bearer ${credential.token}"))
                val fromExchange = if (sessionUrl != null) {
                    clearWebViewCheckCookies(cookies)
                    check(cookies.getCookie(page).isNullOrBlank())
                    try {
                        openSchoolPage(context, sessionUrl, host, emptyMap())
                    } finally {
                        clearWebViewCheckCookies(cookies)
                    }
                } else "unavailable"
                "WebView bearer-only=$bearerOnly, WebView via session exchange=$fromExchange"
            }
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$result\n") })
        } finally {
            client.close()
        }
    }

    private suspend fun clearWebViewCheckCookies(cookies: CookieManager) = suspendCancellableCoroutine<Unit> { operation ->
        cookies.removeAllCookies { if (operation.isActive) operation.resume(Unit) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun openSchoolPage(context: Context, url: Uri, host: String, headers: Map<String, String>): String {
        val result = CompletableDeferred<String>()
        val view = WebView(context)
        try {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = SchoolDesktopUserAgent
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    val requestedHost = request.url.host
                    val isSchoolLogin = requestedHost in schoolLoginHosts
                    val allow = request.url.scheme == "https" && request.url.userInfo == null &&
                        (requestedHost == host || (headers.isEmpty() && isSchoolLogin))
                    if (allow) return false
                    result.complete(when {
                        request.url.scheme != "https" -> "redirected_to_non_https"
                        isSchoolLogin -> "redirected_to_school_sign_in"
                        else -> "redirected_outside_school"
                    })
                    return true
                }

                override fun onReceivedHttpError(webView: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame) result.complete("http_${response.statusCode}")
                }

                override fun onReceivedError(webView: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) result.complete("navigation_error_${error.errorCode}")
                }

                override fun onPageFinished(webView: WebView, address: String) {
                    val page = Uri.parse(address)
                    if (page.host == host && page.path == "/profile/settings") {
                        webView.evaluateJavascript("Boolean(document.getElementById('access_tokens_holder'))") {
                            result.complete(if (it == "true") "authenticated_settings" else "settings_not_authenticated")
                        }
                    } else if (page.host in schoolLoginHosts || page.host == host && page.path?.startsWith("/login") == true) {
                        webView.evaluateJavascript("Boolean(document.querySelector('input[type=password]'))") {
                            if (it == "true") result.complete("sign_in_page")
                        }
                    }
                }
            }
            view.loadUrl(url.toString(), headers)
            return withTimeoutOrNull(18_000) { result.await() } ?: "timed_out"
        } finally {
            view.stopLoading()
            view.destroy()
        }
    }

    @Test fun theStoredCanvasTokenAloneCanReadLiveLms() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_stored_canvas_token") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val server = AndroidSessionStore(context).serverUrl
        val student = checkNotNull(AndroidAcademicStore(context).read(server)) { "No local school account." }.student_id
        val tokens = AndroidCanvasTokens(context)
        val saved = checkNotNull(tokens.read(student)) { "No existing Canvas token." }
        val client = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 25_000 }
            engine { config {
                addNetworkInterceptor { chain ->
                    val request = chain.request()
                    check(request.url.isHttps && request.url.host == "knulms.kongju.ac.kr")
                    check(request.header("Cookie") == null) { "A Cookie header was present." }
                    check(request.header("Authorization") == "Bearer ${saved.token}") { "The stored token was not used." }
                    chain.proceed(request)
                }
            } }
        }
        val reader = AndroidLmsReader(client = client, canvasToken = saved.token,
            sessionCookie = { error("The reader tried to use a WebView cookie.") })
        try {
            val data = reader.read(student)
            assertTrue(data.courses.isNotEmpty())
            assertEquals(saved, tokens.read(student))
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nCanvas token only: courses=${data.courses.size}, " +
                    "assignments=${data.tasks.count { it.task_type == "assignment" }}, " +
                    "notices=${data.tasks.count { it.task_type == "notice" }}\n")
            })
        } finally {
            reader.close()
        }
    }

    @Test fun aSignedInPhoneCanIssueAndUseACanvasTokenWithoutAKnuServer() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_live_canvas_token") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(AndroidSessionStore(context).serverUrl.isBlank()) { "Run this check in school-only mode." }
        val snapshot = checkNotNull(AndroidAcademicStore(context).read("")) { "Sign in to the school first." }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: AndroidPortalClient
            scenario.onActivity { activity -> portal = AndroidPortalClient(context).also { it.attach(activity) } }
            runBlocking {
                portal.ensureCanvasToken(snapshot.student_id) {}
                val token = checkNotNull(portal.canvasAccessToken(snapshot.student_id)) { "Canvas token was not stored." }
                val reader = AndroidLmsReader(canvasToken = token.token, sessionCookie = { null })
                try {
                    reader.verify(snapshot.student_id)
                    assertTrue(reader.readCourses().courses.isNotEmpty())
                } finally {
                    reader.close()
                }
            }
        }
    }

    @Test fun theKnuServerCanRestoreTheTokenIssuedOnThePhone() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("check_live_canvas_token") == "true")
        val server = arguments.getString("live_canvas_server")
        assumeTrue(server?.startsWith("https://") == true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val student = checkNotNull(AndroidAcademicStore(context).read("")).student_id
        val token = checkNotNull(AndroidCanvasTokens(context).read(student))
        val loopbackCa = arguments.getString("canvas_loopback_ca")?.let { encoded ->
            require(URI(checkNotNull(server)).host in setOf("127.0.0.1", "localhost"))
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(Base64.decode(encoded, Base64.DEFAULT).inputStream())
            val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setCertificateEntry("knu-test-gateway", certificate)
            }
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
                init(roots)
                trustManagers.filterIsInstance<X509TrustManager>().single()
            }
        }
        val client = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 40_000 }
            if (loopbackCa != null) engine { config {
                val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(loopbackCa), null) }
                sslSocketFactory(tls.socketFactory, loopbackCa)
            } }
        }
        try {
            val store = MemorySessionStore(checkNotNull(server))
            val api = KnuApi(client, store)
            store.token = api.canvasLogin(student, token)
            val saved = api.syncCanvasToken(token)
            assertTrue(saved?.token == token.token)
            assertEquals(saved, api.syncCanvasToken(null))
        } finally {
            client.close()
        }
    }
}
