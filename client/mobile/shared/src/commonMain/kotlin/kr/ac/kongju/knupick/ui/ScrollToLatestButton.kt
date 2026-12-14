package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@Composable
internal fun ScrollToLatestButton(
    list: LazyListState,
    label: String,
    newContent: Boolean,
    newContentLabel: String,
    modifier: Modifier = Modifier,
    onJump: () -> Unit = {},
) {
    var showAfterScroll by remember(list) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(list) {
        var didScroll = false
        snapshotFlow { list.isScrollInProgress }.collectLatest { scrolling ->
            if (scrolling) {
                didScroll = true
                showAfterScroll = false
            } else if (didScroll && list.canScrollBackward) {
                showAfterScroll = true
                delay(2_000)
                showAfterScroll = false
            }
        }
    }

    AnimatedVisibility(
        visible = list.canScrollBackward && (showAfterScroll || newContent),
        modifier = modifier.zIndex(1f),
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(280)),
    ) {
        val colors = MaterialTheme.colorScheme
        Box(
            modifier = Modifier.size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = label) {
                    onJump()
                    scope.launch { list.animateScrollToItem(0) }
                }
                .semantics {
                    contentDescription = label
                    if (newContent) stateDescription = newContentLabel
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier.size(36.dp).background(colors.surface.copy(alpha = .68f), CircleShape)
                    .border(1.dp, colors.outline.copy(alpha = .8f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                    PickIcon(9, Modifier.size(22.dp))
                }
                if (newContent) Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 1.dp, y = (-1).dp)
                        .size(8.dp).background(colors.primary, CircleShape),
                )
            }
        }
    }
}
