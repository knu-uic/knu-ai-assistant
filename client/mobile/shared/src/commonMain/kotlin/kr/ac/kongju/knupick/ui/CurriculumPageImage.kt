package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlinx.coroutines.withContext
import kr.ac.kongju.knupick.AppController
import org.jetbrains.compose.resources.decodeToImageBitmap

/** Keep the last decoded page visible until the next page is ready. No WebView reload. */
@Composable internal fun CurriculumPageImage(path: String?, controller: AppController, metadataLoading: Boolean,
    metadataError: String?, retry: () -> Unit, modifier: Modifier, connected: Boolean) {
    var loaded by remember(controller.serverUrl) { mutableStateOf<Pair<String, ImageBitmap>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var retryVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(controller.serverUrl, path, retryVersion, connected) {
        if (path == null) return@LaunchedEffect
        val cached = withContext(Dispatchers.Default) {
            controller.cachedUniversityPageImage(path)?.decodeToImageBitmap()
        }
        if (cached != null) {
            loaded = path to cached
            failure = null
            return@LaunchedEffect
        }
        if (!connected) return@LaunchedEffect
        loading = true
        failure = null
        try {
            val next = withContext(Dispatchers.Default) { controller.universityPageImage(path).decodeToImageBitmap() }
            loaded = path to next
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = "원본 이미지를 불러오지 못했습니다." }
        finally { loading = false }
    }
    val busy = metadataLoading || loading
    val bitmap = loaded?.takeIf { connected || it.first == path }?.second
    val error = metadataError ?: failure ?: if (path == null) "저장된 원본 페이지가 없습니다." else null
    Box(modifier.clipToBounds().background(Color(0xFFF1F4F8))) {
        bitmap?.let { ZoomableCurriculumImage(it, Modifier.fillMaxSize()) }
        if (!connected && bitmap == null) Box(Modifier.align(Alignment.Center).padding(16.dp)) {
            Caption("오프라인에서 열 수 있는 저장 이미지가 없습니다.")
        } else if (connected && busy && bitmap == null) {
            LoadingStatus("교과과정 가져오는 중..", Modifier.align(Alignment.Center).padding(horizontal = 24.dp))
        } else if (connected && busy) Surface(Modifier.align(Alignment.TopEnd).padding(12.dp), color = Color.White.copy(alpha = .92f)) {
            LoadingSpinner(Modifier.padding(8.dp), size = 22.dp)
        } else if (connected && error != null) Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), color = Color.White.copy(alpha = .95f)) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Caption(error)
                if (bitmap != null) Caption("이전에 보던 이미지를 유지하고 있습니다.")
                if (path != null) TextButton(onClick = { if (metadataError != null) retry() else retryVersion++ }) { Text("다시 시도") }
            }
        }
    }
}

@Composable private fun ZoomableCurriculumImage(bitmap: ImageBitmap, modifier: Modifier) {
    val minimumZoom = 1f
    var zoom by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    val rebound = remember(bitmap) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val imageWidthDp = maxWidth
        val width = with(density) { imageWidthDp.toPx() }
        val height = with(density) { maxHeight.toPx() }
        val imageHeight = width * bitmap.height / bitmap.width.coerceAtLeast(1)
        val imageHeightDp = with(density) { imageHeight.toDp() }
        fun bounded(position: Offset, scale: Float): Offset {
            fun axis(value: Float, viewport: Float, content: Float): Float {
                val finiteValue = value.takeIf { it.isFinite() } ?: 0f
                return if (content <= viewport) (viewport - content) / 2f else finiteValue.coerceIn(viewport - content, 0f)
            }
            return Offset(axis(position.x, width, width * scale), axis(position.y, height, imageHeight * scale))
        }
        fun transform(scale: Float, center: Offset, pan: Offset = Offset.Zero) {
            // A final pointer-up has no centroid. Never let unspecified/NaN
            // coordinates reach the image's graphics layer or spring animation.
            if (!scale.isFinite() || scale <= 0f || !center.x.isFinite() || !center.y.isFinite() ||
                !pan.x.isFinite() || !pan.y.isFinite()) return
            val currentZoom = zoom.takeIf { it.isFinite() && it > 0f } ?: 1f
            val nextZoom = scale.coerceIn(.5f, 6f)
            val position = (bounded(offset, currentZoom) - center) * (nextZoom / currentZoom) + center + pan
            offset = bounded(position, nextZoom)
            zoom = nextZoom
        }
        DisposableEffect(bitmap, width, height) { onDispose { rebound.value?.cancel() } }
        Box(Modifier.fillMaxSize().pointerInput(bitmap, width, height) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                rebound.value?.cancel()
                var accumulatedZoom = 1f
                var accumulatedPan = Offset.Zero
                var pastSlop = false
                var canceled: Boolean
                do {
                    val event = awaitPointerEvent()
                    canceled = event.changes.any { it.isConsumed }
                    if (!canceled) {
                        val scale = event.calculateZoom()
                        val pan = event.calculatePan()
                        if (!pastSlop) {
                            accumulatedZoom *= scale
                            accumulatedPan += pan
                            val zoomMotion = abs(1f - accumulatedZoom) * event.calculateCentroidSize(useCurrent = false)
                            pastSlop = zoomMotion > viewConfiguration.touchSlop || accumulatedPan.getDistance() > viewConfiguration.touchSlop
                        }
                        if (pastSlop) {
                            // Pointer-up/no-change events have no active centroid.
                            // Like Compose's detector, transform only when something moved.
                            if (scale != 1f || pan != Offset.Zero) {
                                var next = (zoom * scale).coerceAtMost(6f)
                                if (scale < 1f && next < minimumZoom) {
                                    // Compress movement below the fitted size, without a hard stop at that boundary.
                                    val edge = minOf(zoom, minimumZoom)
                                    next = edge + (next - edge) * .25f
                                }
                                transform(next.coerceAtLeast(.5f), event.calculateCentroid(useCurrent = false), pan)
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    }
                } while (!canceled && event.changes.any { it.pressed })
                if (zoom < minimumZoom) rebound.value = scope.launch {
                    animate(initialValue = zoom, targetValue = minimumZoom,
                        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)) { value, _ ->
                        transform(value, Offset(width / 2f, height / 2f))
                    }
                }
            }
        }) {
            val position = bounded(offset, zoom)
            Image(bitmap, contentDescription = "교과과정 원본 페이지", contentScale = ContentScale.FillBounds,
                modifier = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(imageWidthDp, imageHeightDp)
                    .graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = position.x; translationY = position.y
                        transformOrigin = TransformOrigin(0f, 0f) }
                    .border(1.dp, Color(0xFFA8B4C4)))
        }
    }
}
