package kr.ac.kongju.knupick.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kr.ac.kongju.knupick.AppState

@Composable
internal fun KnuPullRefreshIndicator(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val isReady = fraction >= 1f

    // Haptic feedback when crossing the release threshold
    val haptic = LocalHapticFeedback.current
    var wasReady by remember { mutableStateOf(false) }
    LaunchedEffect(isReady) {
        if (isReady && !wasReady) {
            try {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            } catch (_: Throwable) {}
        }
        wasReady = isReady
    }

    // Dynamic arrow flipping animation (points down when pulling, flips up with spring when ready)
    val arrowRotation by animateFloatAsState(
        targetValue = if (isReady) 180f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
    )

    // Dynamic scale pop when ready to release
    val scale by animateFloatAsState(
        targetValue = if (isReady) 1.08f else (0.85f + 0.15f * fraction.coerceIn(0f, 1f)),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
    )

    val alpha = when {
        fraction < 0.08f -> 0f
        else -> ((fraction - 0.08f) / 0.32f).coerceIn(0f, 1f)
    }

    if (alpha <= 0.01f) return

    val borderColor = if (isReady) Blue else Color(0xFFE2E8F0)

    Surface(
        modifier = modifier
            .alpha(alpha)
            .scale(scale)
            .shadow(
                elevation = if (isReady) 6.dp else 3.dp,
                shape = CircleShape,
                spotColor = Blue.copy(alpha = if (isReady) 0.25f else 0.1f),
                ambientColor = Color.Black.copy(alpha = 0.04f),
            ),
        shape = CircleShape,
        color = Color.White,
        border = BorderStroke(if (isReady) 1.5.dp else 1.2.dp, borderColor),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(if (isReady) Soft else Color.White),
            contentAlignment = Alignment.Center,
        ) {
            // Circular progress ring showing exact pull percentage
            Canvas(Modifier.size(20.dp)) {
                val strokeWidth = 2.2.dp.toPx()
                val arcRadius = (size.minDimension - strokeWidth) / 2
                val center = Offset(size.width / 2, size.height / 2)

                // Light background track
                drawCircle(
                    color = Color(0xFFE2E8F0),
                    radius = arcRadius,
                    style = Stroke(strokeWidth, cap = StrokeCap.Round),
                )

                // Active sweep
                val sweep = (fraction * 360f).coerceIn(0f, 360f)
                if (sweep > 0f) {
                    drawArc(
                        color = Blue,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
                        size = Size(arcRadius * 2, arcRadius * 2),
                        style = Stroke(strokeWidth, cap = StrokeCap.Round),
                    )
                }
            }

            // Directional arrow inside progress ring
            Canvas(
                Modifier
                    .size(9.dp)
                    .rotate(arrowRotation)
            ) {
                val stroke = 1.7.dp.toPx()
                val color = Blue
                val midX = size.width / 2f
                drawLine(
                    color = color,
                    start = Offset(midX, 0f),
                    end = Offset(midX, size.height),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = color,
                    start = Offset(0f, size.height * 0.45f),
                    end = Offset(midX, size.height),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = color,
                    start = Offset(size.width, size.height * 0.45f),
                    end = Offset(midX, size.height),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshablePage(
    refreshing: Boolean,
    enabled: Boolean,
    onRefresh: () -> Unit,
    pullFromStaticContent: Boolean = false,
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val pullState = rememberPullToRefreshState()
    val canPull = enabled && !refreshing
    val indicatorHeight = 36.dp
    val restingTop = 12.dp
    val bodyTravel = 48.dp

    // Only offset while actively pulling; immediately return to 0 when refreshing so the user can interact freely
    val indicatorFraction by animateFloatAsState(
        targetValue = if (refreshing) 0f else pullState.distanceFraction,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
    )

    // Let the nested refresh handle drags on fixed headers or static content
    val fixedContentPull = Modifier.scrollable(
        rememberScrollableState { 0f },
        Orientation.Vertical,
        enabled = enabled || refreshing,
    )

    Box(
        Modifier
            .fillMaxSize()
            .pullToRefresh(false, pullState, enabled = canPull, onRefresh = {
                if (canPull) onRefresh()
            })
    ) {
        val pageModifier = Modifier.fillMaxSize()
        Column(if (pullFromStaticContent) pageModifier.then(fixedContentPull) else pageModifier) {
            if (pullFromStaticContent) header()
            else Box(Modifier.fillMaxWidth().then(fixedContentPull)) { header() }

            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                // Existing screen content: completely unobstructed and usable
                Column(
                    Modifier
                        .fillMaxSize()
                        .offset {
                            val pushDown = (bodyTravel * indicatorFraction.coerceAtLeast(0f)).roundToPx()
                            IntOffset(0, pushDown)
                        },
                    content = content,
                )

                // Compact circular pull indicator: only visible while actively pulling down
                if (!refreshing && indicatorFraction > 0.01f) {
                    val currentOffsetY = -indicatorHeight +
                        (restingTop + indicatorHeight) * indicatorFraction.coerceIn(0f, 1f) +
                        12.dp * (indicatorFraction - 1f).coerceAtLeast(0f)

                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .offset { IntOffset(0, currentOffsetY.roundToPx()) }
                    ) {
                        KnuPullRefreshIndicator(
                            fraction = indicatorFraction,
                        )
                    }
                }
            }
        }
    }
}

internal fun AppState.canRefreshSchoolData() = authenticated && profile?.student_id != null
internal fun AppState.schoolRefreshRequested(kind: String) = manualAcademicSyncKind == kind || kind in queuedSchoolSyncKinds || kind in academicSectionStages
