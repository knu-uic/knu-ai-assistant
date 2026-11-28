package kr.ac.kongju.knupick.ui

import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

@Composable internal actual fun DocumentBodyView(html: String, text: String, baseUrl: String, modifier: Modifier) {
    AndroidView(modifier = modifier, onReset = null, factory = { context ->
        WebView(context).apply {
            settings.javaScriptEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
            }
        }
    }, update = { view ->
        val identity = baseUrl to html
        if (view.tag != identity) {
            view.tag = identity
            view.loadDataWithBaseURL("$baseUrl/", documentBodyHtml(html), "text/html", "UTF-8", null)
        }
    }, onRelease = { it.stopLoading(); it.destroy() })
}
