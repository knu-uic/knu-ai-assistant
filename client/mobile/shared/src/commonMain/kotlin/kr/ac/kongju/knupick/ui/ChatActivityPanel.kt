package kr.ac.kongju.knupick.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.data.ChatActivity
import kr.ac.kongju.knupick.data.ChatToolActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun ChatWorkingStatus(label: String, modifier: Modifier = Modifier) {
    ChatToolStatusRow(label, tool = null, modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        active = true, icon = 7)
}

@Composable
internal fun ChatWorkStatus(durationMs: Long?, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val label = remember(durationMs) {
        if (durationMs == null) "작업 내역" else {
            val seconds = durationMs / 1000
            val duration = buildList {
                if (seconds >= 3600) add("${seconds / 3600}시간")
                if (seconds % 3600 >= 60) add("${seconds % 3600 / 60}분")
                if (seconds % 60 != 0L) add("${seconds % 60}초")
            }.joinToString(" ")
            if (duration.isEmpty()) "1초 미만 작업" else "$duration 동안 작업"
        }
    }
    ChatToolStatusRow(label, tool = null, modifier = modifier.then(workDisclosure(expanded, "작업 내역", onToggle)),
        icon = 7, disclosure = expanded)
}

private fun workDisclosure(expanded: Boolean, label: String, onToggle: () -> Unit) = Modifier
    .clip(RoundedCornerShape(8.dp))
    .clickable(role = Role.Button, onClickLabel = "$label ${if (expanded) "접기" else "펼치기"}", onClick = onToggle)
    .semantics { stateDescription = if (expanded) "펼쳐짐" else "접힘" }
    .heightIn(min = 36.dp)

@Composable
internal fun ChatActivityPanel(
    activity: ChatActivity, expanded: Boolean, onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasSummary = activity.reasoningSummary.isNotBlank()
    val grouped = activity.tools.size > 1
    val tool = activity.tools.singleOrNull()
    val failures = activity.tools.count { it.status == "failed" }
    val label = when {
        grouped && failures > 0 -> "도구 ${activity.tools.size}건 · 실패 ${failures}건"
        grouped -> "도구 ${activity.tools.size}건 완료"
        tool != null -> tool.label
        else -> "추론 요약"
    }
    val control = if (hasSummary || grouped) workDisclosure(expanded, if (grouped) "도구 내역" else "추론 요약", onToggle)
        else Modifier
    Column(modifier.fillMaxWidth()) {
        val groupColor = if (failures > 0) MaterialTheme.colorScheme.error else Muted
        ChatToolStatusRow(label, tool, control, icon = if (grouped) 5 else 2,
            color = groupColor, disclosure = expanded.takeIf { grouped || hasSummary })
    }
}

@Composable
internal fun ChatActivityToolDetail(tool: ChatToolActivity, modifier: Modifier = Modifier) {
    ChatToolStatusRow(tool.label, tool, modifier)
}

@Composable
private fun ChatToolStatusRow(
    label: String, tool: ChatToolActivity?, modifier: Modifier = Modifier,
    active: Boolean = tool?.status == "running", icon: Int = 2, color: Color = Muted, disclosure: Boolean? = null,
) {
    val status = when (tool?.status) {
        "running" -> "진행 중"
        "failed" -> "실패"
        "completed" -> "완료"
        else -> null
    }
    val statusColor = if (tool?.status == "failed") MaterialTheme.colorScheme.error else color
    CompositionLocalProvider(LocalContentColor provides statusColor) {
        Row(Modifier.fillMaxWidth().then(modifier).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                tool?.status == "running" -> PickIcon(13, Modifier.size(14.dp))
                tool?.status == "failed" -> PickIcon(6, Modifier.size(14.dp))
                tool != null -> PickIcon(19, Modifier.size(14.dp))
                else -> PickIcon(icon, Modifier.size(14.dp))
            }
            val labelModifier = if (active) statusShimmer(label, startDelay = if (tool == null) 600 else 0) else Modifier
            Text(label, modifier = labelModifier.weight(1f, fill = false),
                color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (disclosure != null) PickIcon(9, Modifier.size(16.dp).rotate(if (disclosure) 0f else -90f))
            if (status != null) Text(status, color = statusColor, fontSize = 11.sp)
        }
    }
}

@Composable
private fun statusShimmer(label: String, startDelay: Long): Modifier {
    val sweep = remember(label) { Animatable(0f) }
    LaunchedEffect(sweep, startDelay) {
        // Begin the sweep immediately for short-lived tool calls.
        delay(startDelay)
        while (isActive) {
            sweep.animateTo(1f, tween(1000, easing = LinearEasing))
            sweep.snapTo(0f)
            delay(3000)
        }
    }
    return Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val progress = sweep.value
        if (progress > 0f && progress < 1f && size.width > 0f) {
            val halfWidth = maxOf(size.width * .22f, 15.dp.toPx())
            val center = (size.width + 2f * halfWidth) * progress - halfWidth
            val highlight = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Ink, Color.Transparent),
                startX = center - halfWidth, endX = center + halfWidth,
            )
            drawRect(highlight, blendMode = BlendMode.SrcAtop)
        }
    }
}
