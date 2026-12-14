package kr.ac.kongju.knupick.ui

import android.graphics.BitmapFactory
import android.text.Html
import android.text.style.ImageSpan
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

@Composable
internal actual fun AssignmentBody(
    html: String, baseUrl: String, loadImage: suspend (String) -> ByteArray, openLink: (String) -> Unit,
    emptyContent: @Composable () -> Unit,
) {
    val latestOpenLink = rememberUpdatedState(openLink)
    val text = remember(html, baseUrl) {
        AnnotatedString.fromHtml(
            htmlString = html,
            linkStyles = TextLinkStyles(style = SpanStyle(color = Blue, textDecoration = TextDecoration.Underline)),
            linkInteractionListener = { link ->
                resolvedAssignmentUrl(baseUrl, (link as? LinkAnnotation.Url)?.url)?.let(latestOpenLink.value)
            },
        )
    }
    if (text.isBlank()) {
        emptyContent()
        return
    }
    val imageSlots = remember(text) { text.text.indices.filter { text[it] == '\uFFFC' } }
    if (imageSlots.isEmpty()) {
        AssignmentBodyText(text)
        return
    }
    val sources = remember(html, baseUrl) {
        val richText = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
        richText.getSpans(0, richText.length, ImageSpan::class.java)
            .sortedBy { richText.getSpanStart(it) }.map { resolvedAssignmentUrl(baseUrl, it.source) }
    }
    // Both Android HTML parsers replace image tags with object replacement characters.
    var start = 0
    imageSlots.forEachIndexed { index, position ->
        AssignmentBodyText(text.subSequence(start, position))
        key(index, sources.getOrNull(index)) {
            AssignmentBodyImage(sources.getOrNull(index), loadImage)
        }
        start = position + 1
    }
    AssignmentBodyText(text.subSequence(start, text.length))
}

private fun resolvedAssignmentUrl(baseUrl: String, href: String?): String? {
    val url = href?.takeIf { it.isNotBlank() }?.let { runCatching { URI(baseUrl).resolve(it) }.getOrNull() }
    return url?.takeIf { it.scheme in listOf("https", "http") && it.host != null && it.rawUserInfo == null }?.toString()
}

@Composable
private fun AssignmentBodyImage(url: String?, loadImage: suspend (String) -> ByteArray) {
    if (url == null) {
        Caption("과제 사진 주소를 확인할 수 없어요.")
        return
    }
    var retry by remember { mutableIntStateOf(0) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(url, retry) {
        failed = false
        try {
            val bytes = loadImage(url)
            bitmap = withContext(Dispatchers.Default) { decodeAssignmentImage(bytes) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val loaded = bitmap
    when {
        loaded != null -> Image(
            bitmap = loaded, contentDescription = "과제 본문 사진",
            modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)
                .aspectRatio(loaded.width.toFloat() / loaded.height.coerceAtLeast(1)),
            contentScale = ContentScale.Fit,
        )
        failed -> TextButton(onClick = { retry++ }) { Text("사진 다시 불러오기") }
        else -> Box(Modifier.fillMaxWidth().height(60.dp), contentAlignment = Alignment.Center) {
            LoadingSpinner(size = 20.dp, description = "과제 사진 불러오는 중")
        }
    }
}

private fun decodeAssignmentImage(bytes: ByteArray): ImageBitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0)
    var sampleSize = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > 2_048) sampleSize *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).asImageBitmap()
}
