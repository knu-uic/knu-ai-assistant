package kr.ac.kongju.knupick.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun KnuPullRefreshIndicator(
    fraction: Float,
    isReady: Boolean,
    queued: Boolean,
    modifier: Modifier = Modifier,
) {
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

    val progress = fraction.coerceIn(0f, 1f)
    val overshoot = (fraction - 1f).coerceAtLeast(0f)
    val alpha = ((fraction - .08f) / .32f).coerceIn(0f, 1f)
    if (alpha <= .01f) return

    if (queued) {
        val textScale = .66f + .38f * progress
        Text(
            "새로고침 대기중",
            modifier = modifier
                .zIndex(1f)
                .offset(y = (-24).dp + 36.dp * progress + 8.dp * overshoot)
                .alpha(alpha)
                .scale(textScale)
                .textShimmer(highlightColor = Color.White.copy(alpha = .46f),
                    durationMillis = 700, pauseMillis = 120)
                .semantics { liveRegion = LiveRegionMode.Polite },
            color = Color(0xFF81858C),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 22.sp,
            maxLines = 1,
        )
        return
    }

    // Dynamic arrow flipping animation (points down when pulling, flips up with spring when ready)
    val arrowRotation by animateFloatAsState(
        targetValue = if (isReady) 180f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
    )

    // Dynamic scale pop when ready to release
    val scale by animateFloatAsState(
        targetValue = if (isReady) 1.08f else (0.85f + 0.15f * progress),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
    )

    val borderColor = if (isReady) Blue else Color(0xFFE2E8F0)

    Surface(
        modifier = modifier
            .offset(y = (-36).dp + 48.dp * progress + 12.dp * overshoot)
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

private val dotSpring = CubicBezierEasing(.22f, 1.12f, .45f, 1f)

@Composable
internal fun LoadingSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 30.dp,
    color: Color = Blue,
    description: String = "불러오는 중",
) {
    val dotCount = if (size < 20.dp) 8 else 10
    val rotation by rememberInfiniteTransition(label = "Loading dots").animateFloat(
        initialValue = 0f,
        targetValue = dotCount.toFloat(),
        animationSpec = infiniteRepeatable(tween(durationMillis = 920, easing = LinearEasing)),
        label = "Loading phase",
    )
    Canvas(
        modifier.size(size).semantics {
            contentDescription = description
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        },
    ) {
        val diameter = this.size.minDimension
        val orbit = diameter * (if (dotCount == 8) .38f else .39f)
        val dotSize = diameter * (if (dotCount == 8) .105f else .088f)
        val riseFraction = .22f
        repeat(dotCount) { index ->
            val phase = ((rotation - index + dotCount) % dotCount) / dotCount
            val strength = if (phase < riseFraction) {
                dotSpring.transform(phase / riseFraction)
            } else {
                (1f - phase) / (1f - riseFraction)
            }
            val clamped = strength.coerceIn(0f, 1f)
            val tail = clamped * (0.45f + 0.55f * clamped)
            val angle = 2.0 * PI * index / dotCount - PI / 2
            val dotRadius = dotSize * (.62f + .38f * strength)
            drawCircle(
                color = color.copy(alpha = .18f + .78f * tail),
                radius = dotRadius,
                center = center + Offset(cos(angle).toFloat() * orbit, sin(angle).toFloat() * orbit),
            )
        }
    }
}

/** Sweeps a soft highlight over status text without distorting readability. */
@Composable
internal fun Modifier.textShimmer(
    key: Any = Unit,
    highlightColor: Color = Color.White.copy(alpha = .48f),
    durationMillis: Int = 1500,
    pauseMillis: Long = 450L,
    startDelay: Long = 0L,
    halfWidthRatio: Float = .30f,
    minHalfWidth: Dp = 20.dp,
): Modifier {
    val sweep = remember(key) { Animatable(0f) }
    LaunchedEffect(sweep, durationMillis, pauseMillis, startDelay) {
        if (startDelay > 0L) delay(startDelay)
        while (isActive) {
            sweep.animateTo(1f, tween(durationMillis, easing = LinearEasing))
            sweep.snapTo(0f)
            if (pauseMillis > 0L) delay(pauseMillis)
        }
    }
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val progress = sweep.value
        if (progress > 0f && progress < 1f && size.width > 0f) {
            val halfWidth = maxOf(size.width * halfWidthRatio, minHalfWidth.toPx())
            val center = (size.width + 2f * halfWidth) * progress - halfWidth
            val highlight = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, highlightColor, Color.Transparent),
                startX = center - halfWidth,
                endX = center + halfWidth,
            )
            drawRect(highlight, blendMode = BlendMode.SrcAtop)
        }
    }
}

/** Centered placeholder text with a gentle shimmer while content is loading. */
@Composable
internal fun LoadingStatus(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = Muted,
    highlightColor: Color = Color.White.copy(alpha = .48f),
    fontSize: TextUnit = 14.sp,
) {
    Text(
        text = label,
        modifier = modifier
            .textShimmer(key = label, highlightColor = highlightColor)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            },
        color = color,
        fontSize = fontSize,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshablePage(
    enabled: Boolean,
    refreshing: Boolean,
    onRefresh: () -> Boolean,
    refreshKey: Any? = Unit,
    pullFromStaticContent: Boolean = false,
    loadingEmptyContent: Boolean = false,
    loadingLabel: String = "불러오는 중..",
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val pullState = key(refreshKey) { rememberPullToRefreshState() }
    var releasedQueued by rememberReleasedPullResult(pullState)
    val bodyTravel = 48.dp

    val indicatorFraction by animateFloatAsState(
        targetValue = pullState.distanceFraction,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
    )

    // Let the nested refresh handle drags on fixed headers or static content
    val fixedContentPull = Modifier.scrollable(
        rememberScrollableState { 0f },
        Orientation.Vertical,
        enabled = enabled,
    )

    Box(
        Modifier
            .fillMaxSize()
            .pullToRefresh(false, pullState, enabled = enabled, onRefresh = {
                if (enabled) releasedQueued = onRefresh()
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

                if (loadingEmptyContent) {
                    LoadingStatus(
                        loadingLabel,
                        Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                    )
                }

                KnuPullRefreshIndicator(
                    fraction = indicatorFraction,
                    isReady = pullState.distanceFraction >= 1f,
                    queued = releasedQueued ?: refreshing,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun rememberReleasedPullResult(pullState: PullToRefreshState): MutableState<Boolean?> {
    val result = remember(pullState) { mutableStateOf<Boolean?>(null) }
    val settled = pullState.distanceFraction == 0f
    LaunchedEffect(result, settled) {
        if (settled) result.value = null
    }
    return result
}

internal fun AppState.canRefreshSchoolData() = authenticated && profile?.student_id != null
internal fun AppState.schoolRefreshRequested(kind: String) = manualAcademicSyncKind == kind || kind in queuedSchoolSyncKinds || kind in academicSectionStages

internal fun AppState.inboxPullRefreshBusy(conversationId: Long?): Boolean =
    conversationId in lmsInboxReadTargets || (conversationId == null && lmsInboxBackgroundRefreshing)

internal fun AppState.lmsPullRefreshBusy(target: LmsRefreshTarget, devicePortalAvailable: Boolean): Boolean =
    target in lmsRefreshStages || target in lmsBackgroundReadTargets ||
        ((!devicePortalAvailable || target == LmsRefreshTarget.Courses || target == LmsRefreshTarget.Todo) &&
            schoolRefreshRequested("lms"))

internal fun AppState.academicContentLoading(section: PortalAcademicSection): Boolean =
    schoolReconnectKind == null &&
        (schoolRefreshRequested(section.name) || schoolRefreshRequested("all") ||
            schoolRefreshRequested("portal") || profile?.portal_syncing == true)

internal fun AppState.lmsContentLoading(target: LmsRefreshTarget): Boolean =
    target in lmsRefreshStages ||
        ((target == LmsRefreshTarget.Courses || target == LmsRefreshTarget.Todo) && schoolReconnectKind == null &&
            (schoolRefreshRequested("lms") || schoolRefreshRequested("all") || profile?.portal_syncing == true))
