package kr.ac.kongju.knupick.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.interop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSURL
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration

@OptIn(ExperimentalForeignApi::class)
@Composable internal actual fun DocumentBodyView(html: String, text: String, baseUrl: String, modifier: Modifier) {
    androidx.compose.runtime.key(baseUrl, html) {
        UIKitView(modifier = modifier, factory = {
            val config = WKWebViewConfiguration().apply { defaultWebpagePreferences.allowsContentJavaScript = false }
            WKWebView(frame = CGRectZero.readValue(), configuration = config).apply {
                loadHTMLString(documentBodyHtml(html), baseURL = NSURL.URLWithString("$baseUrl/"))
            }
        }, onRelease = { it.stopLoading() })
    }
}
