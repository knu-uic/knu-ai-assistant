package kr.ac.kongju.knupick

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kr.ac.kongju.knupick.data.LmsPageRequest

/** Sizes the school page for the app's vertical scroll. */
@Composable
internal fun InlineLmsPlayer(
    activity: ComponentActivity, request: LmsPageRequest, filePicker: LmsFilePicker, modifier: Modifier, close: () -> Unit,
) {
    var viewer by remember { mutableStateOf<SchoolLmsPlayerView?>(null) }
    var fullscreen by remember { mutableStateOf(false) }
    var documentHeight by remember { mutableIntStateOf(0) }
    val height = with(LocalDensity.current) { documentHeight.toDp().coerceAtLeast(240.dp) }
    val owner = activity
    val closeCurrent by rememberUpdatedState(close)
    BackHandler(enabled = fullscreen) { viewer?.handleBack() }
    AndroidView(modifier = modifier.height(height), onReset = null, factory = {
        SchoolLmsPlayerView(activity, request, filePicker, inlineMode = true,
            onClosed = { closeCurrent() }, onFullscreenChanged = { fullscreen = it },
            onDocumentHeightChanged = { documentHeight = it }).also { viewer = it }
    }, onRelease = {
        it.destroy()
        if (viewer === it) viewer = null
    })
    DisposableEffect(owner, viewer) {
        val active = viewer
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> active?.resume()
                Lifecycle.Event.ON_PAUSE -> active?.pause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) active?.resume()
        onDispose { owner.lifecycle.removeObserver(observer); active?.pause() }
    }
}
