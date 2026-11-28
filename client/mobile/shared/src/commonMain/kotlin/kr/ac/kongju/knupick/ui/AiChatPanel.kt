package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Stable internal class AiChatPanelState(internal val drag: AnchoredDraggableState<DrawerValue>) {
    val isOpen: Boolean get() = drag.currentValue == DrawerValue.Open || drag.targetValue == DrawerValue.Open
    suspend fun open() = drag.animateTo(DrawerValue.Open)
    suspend fun close() = drag.animateTo(DrawerValue.Closed)
}

@Composable internal fun rememberAiChatPanelState(): AiChatPanelState {
    val drag = rememberSaveable(saver = AnchoredDraggableState.Saver()) { AnchoredDraggableState(DrawerValue.Closed) }
    return remember(drag) { AiChatPanelState(drag) }
}

/** Native anchored dragging follows the finger and settles using distance and fling velocity. */
@Composable internal fun AiChatPanel(state: AiChatPanelState, gesturesEnabled: Boolean,
    chat: @Composable () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var previouslyOpen by remember { mutableStateOf(false) }
    LaunchedEffect(state.isOpen) {
        if (previouslyOpen && !state.isOpen) { focus.clearFocus(); keyboard?.hide() }
        previouslyOpen = state.isOpen
    }
    val fling = AnchoredDraggableDefaults.flingBehavior(state.drag)
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().aiDrawerSwipe(state, gesturesEnabled, fling, scope)) {
        val panelWidth = (maxWidth * .9f).coerceIn(300.dp, 430.dp).coerceAtMost(maxWidth)
        val widthPx = with(LocalDensity.current) { panelWidth.toPx() }
        val anchors = remember(widthPx) { DraggableAnchors { DrawerValue.Open at 0f; DrawerValue.Closed at widthPx } }
        SideEffect { state.drag.updateAnchors(anchors, state.drag.targetValue) }
        val offset = state.drag.offset.takeIf(Float::isFinite) ?: widthPx
        val fraction = (1f - offset / widthPx).coerceIn(0f, 1f)
        val visible = fraction > .001f
        NavigationBackHandler(state = rememberNavigationEventState(NavigationEventInfo.None),
            isBackEnabled = visible, onBackCompleted = { scope.launch { state.close() } })

        content()
        if (visible) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .24f * fraction))
                .semantics { contentDescription = "AI 닫기" }
                .clickable { scope.launch { state.close() } })
        }
        Surface(modifier = Modifier.align(Alignment.CenterEnd).width(panelWidth).fillMaxHeight()
            .absoluteOffset { IntOffset((state.drag.offset.takeIf(Float::isFinite) ?: widthPx).roundToInt(), 0) }
            .semantics {
                if (!visible) hideFromAccessibility()
                else {
                    paneTitle = "AI"
                    dismiss { scope.launch { state.close() }; true }
                }
            }, color = Background, shape = AbsoluteRoundedCornerShape(topLeft = 20.dp, bottomLeft = 20.dp)) { chat() }
    }
}

private fun Modifier.aiDrawerSwipe(
    state: AiChatPanelState, enabled: Boolean, fling: FlingBehavior, scope: CoroutineScope,
) = pointerInput(state, enabled, fling) {
    if (!enabled) return@pointerInput
    // Both drawers cover the content width. Give child controls first chance to scroll.
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (state.drag.isAnimationRunning || !state.drag.offset.isFinite()) return@awaitEachGesture
        val wasOpen = state.isOpen
        val velocity = VelocityTracker()
        velocity.addPointerInputChange(down)
        val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
            // When closed, leave rightward motion for the parent navigation drawer.
            if (if (wasOpen) overSlop > 0f else overSlop < 0f) {
                state.drag.dispatchRawDelta(overSlop)
                change.consume()
            }
        } ?: return@awaitEachGesture
        velocity.addPointerInputChange(start)
        val released = horizontalDrag(start.id) { change ->
            velocity.addPointerInputChange(change)
            state.drag.dispatchRawDelta(change.positionChange().x)
            change.consume()
        }
        currentEvent.changes.firstOrNull { it.id == start.id && !it.pressed }?.let(velocity::addPointerInputChange)
        scope.launch {
            if (!released) {
                if (wasOpen) state.open() else state.close()
                return@launch
            }
            state.drag.anchoredDrag { anchors ->
                val scrollScope = object : ScrollScope {
                    override fun scrollBy(pixels: Float): Float {
                        val previous = state.drag.requireOffset()
                        val next = (previous + pixels).coerceIn(anchors.minPosition(), anchors.maxPosition())
                        dragTo(next)
                        return next - previous
                    }
                }
                with(fling) { scrollScope.performFling(velocity.calculateVelocity().x) }
            }
        }
    }
}
