package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.ChatContextUsage
import kr.ac.kongju.knupick.data.ChatModelControls
import kr.ac.kongju.knupick.data.LlmAccount
import kotlinx.coroutines.CancellationException

internal fun modelProviderLabel(provider: String, model: String, school: Boolean): String = when {
    provider == "openai-codex" -> "Codex"
    provider == "openai" -> "OpenAI"
    provider == "google" -> "Gemini"
    model.substringAfterLast('/').startsWith("gemma4", ignoreCase = true) -> "Gemma 4"
    provider == "ollama" -> "Ollama"
    provider == "lmstudio" -> "LM Studio"
    provider == "vllm" -> "vLLM"
    school -> "학교 모델"
    else -> "개인 모델"
}

internal fun personalAiAccountNames(accounts: List<LlmAccount>): Map<String, String> = buildMap {
    accounts.groupBy { it.provider }.values.forEach { group ->
        val names = group.map { account ->
            val provider = modelProviderLabel(account.provider, account.model, false)
            account.label.trim().takeUnless { label ->
                label.isEmpty() || label.equals(provider, ignoreCase = true) ||
                    label.equals("$provider API", ignoreCase = true) ||
                    (account.provider == "openai-codex" && label.equals("OpenAI Codex", ignoreCase = true))
            }
        }
        val counts = names.filterNotNull().groupingBy { it.lowercase() }.eachCount()
        group.forEachIndexed { index, account ->
            val name = names[index]
            val number = "${index + 1}번 계정"
            put(account.id, when {
                name == null -> number
                counts.getValue(name.lowercase()) > 1 -> "$name · $number"
                else -> name
            })
        }
    }
}

private fun effortLabel(effort: String?, toggle: Boolean = false) = when (effort) {
    "none" -> "끔"
    "minimal" -> "최소"
    "low" -> "낮음"
    "medium" -> if (toggle) "켬" else "보통"
    "high" -> "높음"
    "xhigh" -> "매우 높음"
    "max" -> "최대"
    else -> "자동"
}

@Composable
internal fun ChatModelBar(
    state: AppState, controller: AppController, visible: Boolean,
    controls: ChatModelControls?, effort: String?, changeEffort: (String?) -> Unit, openSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val personal = state.accounts.firstOrNull { it.active }
    val school = state.chatSource == "school"
    val provider = if (school) state.school.provider else personal?.provider.orEmpty()
    val model = if (school) state.school.model else personal?.model.orEmpty()
    val label = modelProviderLabel(provider, model, school)
    var sourceOpen by remember(visible) { mutableStateOf(false) }
    var optionsOpen by remember(visible, state.chatSource) { mutableStateOf(false) }
    val enabled = state.knuServerConnected && !state.busy

    Surface(modifier, shape = RoundedCornerShape(12.dp), color = Color.White, border = BorderStroke(1.dp, Soft)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { sourceOpen = true }, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(start = 9.dp, end = 2.dp, top = 4.dp, bottom = 4.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(label, color = if (enabled) Ink else Muted, fontSize = 13.sp, lineHeight = 15.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(model.ifBlank { "모델 설정 필요" }, color = Muted, fontSize = 10.sp, lineHeight = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Box(Modifier.padding(start = 2.dp)) { PickIcon(9, Modifier.size(12.dp)) }
                }
                DropdownMenu(expanded = sourceOpen && visible, onDismissRequest = { sourceOpen = false },
                    modifier = Modifier.widthIn(min = 232.dp, max = 288.dp),
                    shape = RoundedCornerShape(17.dp), containerColor = Color.White, border = BorderStroke(1.dp, Soft),
                    tonalElevation = 0.dp, shadowElevation = 8.dp) {
                    Text("대화 모델", Modifier.padding(start = 18.dp, top = 4.dp, bottom = 7.dp),
                        color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    listOf("school", "personal").forEach { source ->
                        val isSchool = source == "school"
                        val itemProvider = if (isSchool) state.school.provider else personal?.provider.orEmpty()
                        val itemModel = if (isSchool) state.school.model else personal?.model.orEmpty()
                        ModelSourceOption(
                            label = modelProviderLabel(itemProvider, itemModel, isSchool),
                            model = itemModel, school = isSchool, selected = source == state.chatSource,
                            choose = { sourceOpen = false; controller.chatSource(source) },
                        )
                    }
                }
            }
            VerticalDivider(Modifier.height(21.dp), color = Soft)
            IconButton(onClick = { optionsOpen = true }, enabled = enabled,
                modifier = Modifier.size(40.dp).semantics { contentDescription = "모델 및 추론 설정" },
                colors = IconButtonDefaults.iconButtonColors(contentColor = Blue)) {
                PickIcon(14, Modifier.size(18.dp))
            }
        }
    }

    if (optionsOpen) ModelOptionsDialog(
        label, model, school, state, controller, controls, effort, changeEffort,
        close = { optionsOpen = false },
        openSettings = { optionsOpen = false; openSettings() },
    )
}

@Composable
private fun ModelSourceOption(label: String, model: String, school: Boolean, selected: Boolean, choose: () -> Unit) {
    Surface(onClick = choose, modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp).width(232.dp)
        .semantics { this.selected = selected },
        shape = RoundedCornerShape(11.dp), color = if (selected) Soft else Color.White) {
        Row(Modifier.padding(horizontal = 9.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp).background(if (selected) Color.White else Background, RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center) {
                CompositionLocalProvider(LocalContentColor provides Blue) {
                    PickIcon(if (school) 12 else 2, Modifier.size(17.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(label, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(model.ifBlank { "모델 설정 필요" }, color = Muted, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(if (school) "학교" else "개인", color = Muted, fontSize = 10.sp)
            if (selected) SelectionCheck()
        }
    }
}

@Composable
private fun ModelOptionsDialog(
    label: String, model: String, school: Boolean, state: AppState, controller: AppController,
    controls: ChatModelControls?, effort: String?, changeEffort: (String?) -> Unit,
    close: () -> Unit, openSettings: () -> Unit,
) {
    var accountId by remember { mutableStateOf(state.accounts.firstOrNull { it.active }?.id) }
    val account = state.accounts.firstOrNull { it.id == accountId } ?: state.accounts.firstOrNull()
    val currentControls = controls?.takeIf { it.model == model && (school || account?.active == true) }
    val defaultEffort = currentControls?.default_reasoning?.let { effortLabel(it, currentControls.reasoning_toggle) }
    val effortChoices = currentControls?.reasoning_options.orEmpty().takeIf { it.isNotEmpty() }?.let { values ->
        listOf("" to (defaultEffort?.let { "기본 설정 · $it" } ?: "기본 설정")) +
            values.map { it to effortLabel(it, currentControls?.reasoning_toggle == true) }
    }.orEmpty()

    Dialog(onDismissRequest = close) {
        Surface(Modifier.widthIn(max = 374.dp).fillMaxWidth(), shape = RoundedCornerShape(23.dp), color = Color.White) {
            Column(Modifier.heightIn(max = 540.dp).padding(15.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Box(Modifier.size(38.dp).background(Soft, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                        CompositionLocalProvider(LocalContentColor provides Blue) { PickIcon(14, Modifier.size(20.dp)) }
                    }
                    Text("$label 설정", Modifier.weight(1f), color = Ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    IconButton(onClick = close, modifier = Modifier.size(36.dp).semantics { contentDescription = "모델 설정 닫기" }) {
                        PickIcon(6, Modifier.size(17.dp))
                    }
                }
                Column(Modifier.padding(top = 12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!school && account != null && state.accounts.size > 1) {
                        val names = remember(state.accounts) { personalAiAccountNames(state.accounts) }
                        val accounts = state.accounts.map { it.id to names.getValue(it.id) }
                        val providers = state.accounts.associate { it.id to modelProviderLabel(it.provider, it.model, false) }
                        ModelSelectBox("계정", account.id, accounts, enabled = !state.busy, choiceDetails = providers) { accountId = it }
                    }
                    if (!school && account != null) {
                        key(controller.serverUrl, account.id) {
                            AccountModelSelect(account, state.models[account.id], state.knuServerConnected && !state.busy, controller)
                        }
                    } else {
                        ModelSelectBox("모델", model, emptyList(), enabled = false,
                            placeholder = if (school) "학교 모델 미설정" else "개인 계정 연결 필요") {}
                        if (school) Text("학교 서버에서 지정한 모델", Modifier.padding(start = 3.dp), color = Muted, fontSize = 11.sp)
                    }
                    key(model, account?.id) {
                        ModelSelectBox("추론 옵션", effort.orEmpty(), effortChoices, enabled = !state.busy,
                            placeholder = when {
                                !school && account?.active != true -> "모델 선택 후 변경 가능"
                                currentControls == null -> "추론 옵션 확인 대기"
                                else -> "선택 가능한 옵션 없음"
                            }) { changeEffort(it.ifEmpty { null }) }
                    }
                }

                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!school) TextButton(onClick = openSettings) { Text("개인 계정 관리", fontSize = 12.sp) }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = close) { Text("닫기", fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}

@Composable
private fun AccountModelSelect(account: LlmAccount, models: List<String>?, enabled: Boolean, controller: AppController) {
    var request by remember { mutableIntStateOf(0) }
    var refreshing by remember(request) { mutableStateOf(request > 0) }
    var failed by remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (request == 0) return@LaunchedEffect
        try {
            controller.refreshChatModelList(account.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            refreshing = false
        }
    }

    val status = when {
        refreshing && models.isNullOrEmpty() -> "모델 목록을 불러오는 중…"
        failed -> if (models.isNullOrEmpty()) "목록을 확인하지 못했습니다. 다시 열어 주세요." else "최신 목록을 확인하지 못했습니다."
        !refreshing && models.orEmpty().isEmpty() -> "사용 가능한 모델이 없습니다."
        else -> null
    }
    ModelSelectBox("모델", account.model, models.orEmpty().map { it to it }, enabled,
        placeholder = "모델 선택", onOpen = { request++ }, refreshing = refreshing, status = status) { name ->
        if (!account.active || name != account.model) controller.selectModel(account, name)
    }
    if (models != null && account.model.isNotBlank() && account.model !in models) {
        Text("현재 모델이 제공자 목록에 없습니다.", Modifier.padding(start = 3.dp), color = Muted, fontSize = 11.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSelectBox(
    label: String, selectedId: String, choices: List<Pair<String, String>>, enabled: Boolean,
    placeholder: String = "", onOpen: (() -> Unit)? = null, refreshing: Boolean = false,
    status: String? = null, choiceDetails: Map<String, String> = emptyMap(), select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val canOpen = enabled && (choices.isNotEmpty() || onOpen != null)
    val showMenu = expanded && (choices.isNotEmpty() || onOpen != null)
    val value = choices.firstOrNull { it.first == selectedId }?.second ?: selectedId.ifBlank { placeholder }
    ExposedDropdownMenuBox(expanded = showMenu, onExpandedChange = { opening ->
        if (!opening) expanded = false
        else if (canOpen) {
            expanded = true
            onOpen?.invoke()
        }
    }) {
        OutlinedTextField(value = value, onValueChange = {}, readOnly = true, singleLine = true,
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = canOpen),
            label = { Text(label) }, textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, color = Ink),
            shape = RoundedCornerShape(11.dp),
            trailingIcon = if (canOpen) ({ ExposedDropdownMenuDefaults.TrailingIcon(showMenu) }) else null,
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Background, unfocusedContainerColor = Background,
                unfocusedBorderColor = Soft, focusedBorderColor = Blue))
        ExposedDropdownMenu(expanded = showMenu, onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 270.dp), shape = RoundedCornerShape(13.dp), containerColor = Color.White,
            tonalElevation = 0.dp, shadowElevation = 7.dp, border = BorderStroke(1.dp, Soft)) {
            if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Blue, trackColor = Soft)
            choices.forEach { (id, title) ->
                val chosen = id == selectedId
                DropdownMenuItem(text = {
                    Column {
                        Text(title, color = Ink, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        choiceDetails[id]?.let { Text(it, color = Muted, fontSize = 11.sp) }
                    }
                },
                    modifier = Modifier.padding(horizontal = 5.dp).background(if (chosen) Soft else Color.White, RoundedCornerShape(8.dp))
                        .semantics { selected = chosen },
                    enabled = enabled,
                    trailingIcon = if (chosen) ({ SelectionCheck() }) else null,
                    onClick = { expanded = false; select(id) })
            }
            if (status != null) Text(status, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SelectionCheck() {
    Box(Modifier.size(16.dp).background(Blue, CircleShape), contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalContentColor provides Color.White) { PickIcon(19, Modifier.size(12.dp)) }
    }
}

@Composable
internal fun ChatContextIndicator(usage: ChatContextUsage?, window: Int?, visible: Boolean, modifier: Modifier = Modifier) {
    val show = remember(visible) { MutableTransitionState(false) }
    val limit = usage?.window ?: window
    val used = usage?.input_tokens
    val estimated = usage?.estimated == true
    val fraction = if (limit != null && limit > 0 && used != null) (used.toFloat() / limit).coerceIn(0f, 1f) else 0f
    val percentage = when {
        used == null || limit == null -> "—"
        fraction < .01f && used > 0 -> "<1%"
        else -> "${(fraction * 100).toInt()}%"
    }
    Box(modifier) {
        IconButton(onClick = { show.targetState = !show.targetState },
            modifier = Modifier.size(40.dp).semantics {
                contentDescription = "컨텍스트 사용량"
                stateDescription = if (used == null || limit == null) "사용량 대기 중" else "$percentage 사용"
            }) {
            Box(Modifier.size(27.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.matchParentSize()) {
                    val stroke = 2.dp.toPx()
                    val ring = Stroke(width = stroke, cap = StrokeCap.Round)
                    drawCircle(Soft, radius = (size.minDimension - stroke) / 2f, style = ring)
                    if (fraction > 0f) drawArc(Blue, -90f, 360f * fraction, false, style = ring,
                        topLeft = Offset(stroke / 2, stroke / 2), size = Size(size.width - stroke, size.height - stroke))
                }
                Text(percentage, color = if (used == null) Muted else Blue,
                    fontSize = 8.sp, lineHeight = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        if (visible && (show.currentState || show.targetState || !show.isIdle)) {
            val margin = with(LocalDensity.current) { 8.dp.roundToPx() }
            val position = remember(margin) { ContextBubblePosition(margin) }
            Popup(popupPositionProvider = position, onDismissRequest = { show.targetState = false },
                properties = PopupProperties(focusable = true)) {
                AnimatedVisibility(show, enter = fadeIn(tween(150)), exit = fadeOut(tween(130))) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Canvas(Modifier.size(width = 15.dp, height = 7.dp)) {
                            drawPath(Path().apply {
                                moveTo(size.width / 2, 0f)
                                lineTo(size.width, size.height)
                                lineTo(0f, size.height)
                                close()
                            }, Color.White)
                        }
                        Surface(Modifier.widthIn(min = 198.dp, max = 246.dp), shape = RoundedCornerShape(15.dp),
                            color = Color.White, border = BorderStroke(1.dp, Soft), shadowElevation = 8.dp) {
                            Column(Modifier.padding(horizontal = 13.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("컨텍스트 사용량", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                if (limit == null) Text("모델 한도를 확인하지 못했습니다.", color = Muted, fontSize = 12.sp)
                                else {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        ContextAmount("입력 토큰", used?.let { (if (estimated) "≈ " else "") + tokenDigits(it) } ?: "—",
                                            Modifier.weight(1f))
                                        ContextAmount("모델 한도", tokenDigits(limit), Modifier.weight(1f))
                                    }
                                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().height(3.dp),
                                        color = Blue, trackColor = Soft, strokeCap = StrokeCap.Round, drawStopIndicator = {})
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextAmount(label: String, amount: String, modifier: Modifier) {
    Column(modifier) {
        Text(label, color = Muted, fontSize = 10.sp)
        Text(amount, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

private class ContextBubblePosition(private val margin: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ): IntOffset {
        val centered = anchorBounds.center.x - popupContentSize.width / 2
        val x = centered.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin))
        return IntOffset(x, anchorBounds.bottom + margin / 2)
    }
}

private fun tokenDigits(tokens: Int) = tokens.toString().reversed().chunked(3).joinToString(",").reversed()
