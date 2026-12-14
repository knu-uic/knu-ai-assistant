package kr.ac.kongju.knupick

import android.os.SystemClock
import android.util.Log
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

internal class WeeklyLmsTiming : EventListener.Factory {
    private val started = SystemClock.elapsedRealtime()
    private val requestNumber = AtomicInteger()

    fun mark(event: String, detail: String = "") {
        Log.d("KnuWeeklyTiming", "run=$started elapsed_ms=${SystemClock.elapsedRealtime() - started} event=$event $detail")
    }

    override fun create(call: Call): EventListener {
        val path = call.request().url.encodedPath
        val route = when {
            path == "/api/v1/users/self/profile" -> "profile"
            path.startsWith("/learningx/api/") && path.endsWith("/modules") -> "learningx_modules"
            path.startsWith("/learningx/api/") && "/attendance_items/" in path -> "video_progress"
            path.startsWith("/api/v1/courses/") && "/modules" in path -> "canvas_modules"
            path.endsWith("/tabs") -> "course_tabs"
            path.endsWith("/sessionless_launch") -> "launch_url"
            else -> "learningx_launch"
        }
        val request = requestNumber.incrementAndGet()
        return object : EventListener() {
            private fun stage(name: String, extra: String = "") = mark(name, "request=$request route=$route $extra")

            override fun callStart(call: Call) = stage("http_start")
            override fun dnsStart(call: Call, domainName: String) = stage("dns_start")
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = stage("dns_end")
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = stage("connect_start")
            override fun secureConnectStart(call: Call) = stage("tls_start")
            override fun secureConnectEnd(call: Call, handshake: Handshake?) = stage("tls_end")
            override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
                stage("connect_end")
            override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) =
                stage("connect_failed", "kind=${ioe.javaClass.simpleName}")
            override fun requestHeadersEnd(call: Call, request: Request) = stage("request_sent")
            override fun responseHeadersEnd(call: Call, response: Response) = stage("headers_received", "status=${response.code}")
            override fun callEnd(call: Call) = stage("http_end")
            override fun callFailed(call: Call, ioe: IOException) = stage("http_failed", "kind=${ioe.javaClass.simpleName}")
        }
    }
}
