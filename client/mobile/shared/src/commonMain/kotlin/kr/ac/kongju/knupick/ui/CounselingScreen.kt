package kr.ac.kongju.knupick.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.data.*

private const val Reconnect = "학교 계정을 다시 연결한 뒤 상담 정보를 불러와 주세요."
private val AdvisorTabHeight = 34.dp
private val AdvisorTabShape = RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CounselingScreen(available: Boolean, controller: AppController, allowBack: Boolean) {
    val scope = rememberCoroutineScope()
    val openSchoolReconnect = LocalOpenSchoolReconnect.current
    fun reconnect() {
        controller.requestCounselingReconnect()
        openSchoolReconnect?.invoke()
    }
    var advisor by remember { mutableStateOf<CounselingAdvisor?>(null) }
    var historySelection by remember { mutableStateOf<PortalCounselingSelection?>(null) }
    var cancellations by remember { mutableStateOf<Map<String, CounselingCancellation>>(emptyMap()) }
    var mode by remember { mutableStateOf("online") }
    var slot by remember { mutableStateOf<CounselingSlot?>(null) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var topics by remember { mutableStateOf(emptySet<String>()) }
    var advisors by remember { mutableStateOf(emptyList<CounselingAdvisor>()) }
    var options by remember { mutableStateOf<Pair<Triple<CounselingAdvisor?, String, Int>, CounselingOptions>?>(null) }
    var optionsError by remember { mutableStateOf<String?>(null) }
    var optionsRefresh by remember { mutableIntStateOf(0) }
    var history by remember { mutableStateOf(emptyList<CounselingRequest>()) }
    var historyError by remember { mutableStateOf(false) }
    var historyLoading by remember { mutableStateOf(false) }
    var historyRefresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var historyFeedback by remember { mutableStateOf<String?>(null) }
    val formScroll = key(advisor) { rememberScrollState() }
    val detailScroll = key(historySelection) { rememberScrollState() }
    val key = Triple(advisor, mode, optionsRefresh)
    val ready = options?.takeIf { it.first == key }?.second
    val canSubmit = available && ready != null && advisor != null && title.isNotBlank() &&
        content.isNotBlank() && topics.isNotEmpty() && (mode == "online" || slot in ready.slots)

    LaunchedEffect(controller, available) {
        cancellations = emptyMap()
        if (available && controller.counselingOnDevice) controller.portalCounselingCancellations().collect { cancellations = it }
    }

    LaunchedEffect(available, key) {
        optionsError = null
        if (!available || (controller.counselingOnDevice && advisor == null)) return@LaunchedEffect
        try {
            val result = controller.counselingOptions(advisor, mode)
            if (!result.success) {
                optionsError = if (result.needs_reconnect) Reconnect else "상담 정보를 불러오지 못했습니다."
                return@LaunchedEffect
            }
            if (!controller.counselingOnDevice) advisors = result.advisors.distinct()
            options = key to result
            topics = topics.intersect(result.topics.toSet())
            if (slot !in result.slots) slot = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            optionsError = error.message ?: "상담 정보를 불러오지 못했습니다."
        }
    }

    LaunchedEffect(available, historyRefresh) {
        if (!available || controller.counselingOnDevice) return@LaunchedEffect
        historyError = false
        historyLoading = true
        try {
            history = controller.counselingHistory().items
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            historyError = true
        } finally {
            historyLoading = false
        }
    }

    fun send(operation: String, request: suspend () -> CounselingReceipt) {
        if (busy != null) return
        busy = operation
        val isApplication = operation == "submit"
        fun report(message: String?) {
            if (isApplication) feedback = message else historyFeedback = message
        }
        report(null)
        scope.launch {
            try {
                val result = request()
                if (result.status == "queued" && isApplication) {
                    advisor = null
                    return@launch
                }
                report(when (result.status) {
                    "submitted" -> "포털에 상담 신청이 접수됐습니다."
                    "needs_reconnect" -> Reconnect
                    "submitting" -> "상담 신청을 처리하고 있습니다. 잠시 뒤 접수 여부를 확인해 주세요."
                    else -> if (controller.counselingOnDevice) "상담 조회에서 접수 여부를 확인해 주세요."
                        else "포털 접수 결과를 아직 확인하지 못했습니다. 신청 내역에서 접수 여부를 확인해 주세요."
                })
                if (result.status == "submitted" && isApplication) {
                    title = ""
                    content = ""
                    topics = emptySet()
                    slot = null
                    if (mode == "visit") optionsRefresh++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                report(error.message ?: "상담 신청 상태를 확인하지 못했습니다.")
                if (isApplication && error is ApiException && error.status == 409) optionsRefresh++
            } finally {
                historyRefresh++
                busy = null
            }
        }
    }

    fun openApplication(professor: CounselingAdvisor) {
        if (busy != null) return
        mode = "online"
        slot = null
        title = ""
        content = ""
        topics = emptySet()
        options = null
        optionsError = null
        feedback = null
        advisor = professor
    }

    fun closeApplication() {
        if (busy == null) advisor = null
    }

    val professor = advisor
    val selection = historySelection
    val showList = professor == null && selection == null
    fun back() {
        if (selection != null) historySelection = null else closeApplication()
    }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = allowBack && !showList,
        onBackCompleted = ::back,
    )
    Column(Modifier.fillMaxSize().imePadding()) {
        when {
            selection != null -> PageTitle("상담 내용", onBack = ::back, backDescription = "상담 내역으로 돌아가기")
            professor != null -> PageTitle("상담 신청", onBack = ::back, backDescription = "교수 목록으로 돌아가기")
            else -> PageTitle("상담")
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val advisorListLimit = (maxHeight * 0.48f - 48.dp).coerceAtLeast(0.dp)
            val pane = when {
                selection != null -> Modifier.verticalScroll(detailScroll)
                professor != null -> Modifier.verticalScroll(formScroll)
                else -> Modifier
            }
            Column(
                Modifier.fillMaxSize().then(pane).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (controller.counselingOnDevice) {
                    DeviceAdvisorPicker(controller, available, busy == null, showList, advisorListLimit,
                        ::reconnect, ::openApplication)
                } else if (professor == null) {
                    PickCard(contentPadding = 12.dp) {
                        AdvisorList(advisors, available && busy == null,
                            message = if (!available) "학교 계정을 연결한 뒤 교수 목록을 볼 수 있습니다." else optionsError,
                            loading = available && ready == null && optionsError == null,
                            maxHeight = advisorListLimit,
                            onApply = ::openApplication,
                        )
                    }
                }
                if (professor != null) PickCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(shape = RoundedCornerShape(12.dp), color = Soft, contentColor = Blue) {
                            Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                                PickIcon(CounselingIcon, Modifier.size(24.dp))
                            }
                        }
                        Column {
                            Text(professor.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Ink)
                            professor.department?.takeIf(String::isNotBlank)?.let { Caption(it) }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Text("상담 방식", fontWeight = FontWeight.Bold, color = Ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((value, label) in listOf("online" to "온라인", "visit" to "방문")) {
                            FilterChip(selected = mode == value, enabled = available && busy == null,
                                onClick = { if (mode != value) { mode = value; slot = null } }, label = { Text(label) })
                        }
                    }
                    if (mode == "visit") {
                        Caption("방문 일시")
                        val slots = ready?.slots.orEmpty()
                        CounselingChoice(slot?.label ?: when {
                            ready == null -> "예약 가능 시간 불러오는 중"
                            slots.isEmpty() -> "예약 가능한 시간이 없습니다"
                            else -> "시간을 선택하세요"
                        }, slots, { it.label }, busy == null && slots.isNotEmpty()) { slot = it }
                    }
                    optionsError?.let { error ->
                        Caption(error)
                        Row {
                            if (error == Reconnect && controller.counselingOnDevice) {
                                TextButton(onClick = ::reconnect, enabled = available && busy == null) { Text("학교 계정 다시 연결") }
                            }
                            TextButton(onClick = { optionsRefresh++ }, enabled = available && busy == null) { Text("다시 불러오기") }
                        }
                    }
                    if (available && ready == null && optionsError == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Text("신청 내용", fontWeight = FontWeight.Bold, color = Ink)
                    OutlinedTextField(title, { if (it.length <= 100) title = it }, label = { Text("제목") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = available && busy == null)
                    OutlinedTextField(content, { if (it.length <= 2000) content = it }, label = { Text("내용") },
                        minLines = 4, maxLines = 8, modifier = Modifier.fillMaxWidth(), enabled = available && busy == null)
                    Caption("상담 주제 · 최대 4개")
                    if (ready != null) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (topic in ready.topics.distinct()) {
                                FilterChip(selected = topic in topics, label = { Text(topic) },
                                    enabled = busy == null && (topic in topics || topics.size < 4),
                                    onClick = { topics = if (topic in topics) topics - topic else topics + topic })
                            }
                        }
                        if (ready.topics.isEmpty()) Caption("포털에서 선택 가능한 주제를 찾지 못했습니다.")
                    } else if (optionsError == null) Caption("상담 주제를 불러오는 중입니다.")
                    Button(
                        onClick = {
                            val application = CounselingApplication(professor.name, mode, title.trim(), content.trim(),
                                topics.toList(), slot?.date, slot?.time, professor.department, professor.source, professor.portal_id)
                            send("submit") { controller.submitCounseling(application) }
                        },
                        enabled = canSubmit && busy == null, modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(when {
                            busy != "submit" -> "포털에 신청하기"
                            controller.counselingOnDevice -> "신청 저장 중…"
                            else -> "포털에 접수 중…"
                        })
                    }
                    feedback?.let { Caption(it) }
                    if (feedback == Reconnect && controller.counselingOnDevice) {
                        TextButton(onClick = ::reconnect, enabled = busy == null) { Text("학교 계정 다시 연결") }
                    }
                } else if (!controller.counselingOnDevice) PickCard(Modifier.weight(1f, fill = false)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("KNU PICK 신청 내역",
                            Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Ink)
                        TextButton(onClick = { historyRefresh++ }, enabled = available && !historyLoading,
                            modifier = Modifier.semantics { contentDescription = "신청 내역 새로고침" }) { PickIcon(18) }
                    }
                    if (historyLoading && history.isEmpty()) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 96.dp), contentAlignment = Alignment.Center) {
                            LoadingStatus("신청 내역 가져오는 중..", fontSize = 13.sp)
                        }
                    } else if (historyLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    historyFeedback?.let { Caption(it) }
                    if (historyError) Caption("신청 내역을 불러오지 못했습니다.")
                    if (available && !historyError && !historyLoading && history.isEmpty()) Caption("아직 신청한 상담이 없습니다.")
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        for (item in history) {
                            HorizontalDivider()
                            Text(item.title, fontWeight = FontWeight.SemiBold, color = Ink)
                            val modeLabel = if (item.mode == "visit") "방문 · ${item.date.orEmpty()} ${item.time.orEmpty()}" else "온라인"
                            Caption(listOfNotNull(item.advisor, item.advisor_department, modeLabel).joinToString(" · "))
                            Tag(if (item.status == "submitted") "접수 완료" else "접수 확인 필요")
                            if (item.status != "submitted") {
                                TextButton(onClick = { send(item.confirmation_id) { controller.confirmCounseling(item.confirmation_id) } },
                                    enabled = available && busy == null) {
                                    Text(if (busy == item.confirmation_id) "확인 중…" else "접수 여부 확인")
                                }
                            }
                        }
                    }
                }
                if (controller.counselingOnDevice) {
                    PortalCounselingHistoryCard(controller, visible = showList, available = available,
                        modifier = if (showList) Modifier.weight(1f, fill = false) else Modifier,
                        cancellations = cancellations,
                        reconnect = ::reconnect, open = { historySelection = it })
                    if (selection != null) PortalCounselingDetailsCard(controller, selection, available,
                        cancellations[selection.record.portal_key], ::reconnect)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceAdvisorPicker(
    controller: AppController,
    available: Boolean,
    enabled: Boolean,
    visible: Boolean,
    maxListHeight: Dp,
    reconnect: () -> Unit,
    onApply: (CounselingAdvisor) -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var directorySource by remember { mutableStateOf(CounselingAdvisorSource.Department) }
    var searchOpen by remember { mutableStateOf(false) }
    var focusSearch by remember { mutableStateOf(false) }
    var directoryRefresh by remember { mutableIntStateOf(0) }
    var directory by remember { mutableStateOf<CounselingAdvisors?>(null) }
    var directoryError by remember { mutableStateOf<String?>(null) }
    var directoryLoading by remember { mutableStateOf(false) }
    var directoryRefreshQueued by remember { mutableStateOf(false) }
    val name = remember { TextFieldState() }
    var searchRequest by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var searchAttempt by remember { mutableIntStateOf(0) }
    var searchResult by remember { mutableStateOf<CounselingAdvisors?>(null) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchLoading by remember { mutableStateOf(false) }
    val query = name.text.toString().trim()
    fun canSearch(input: String) = available && enabled && !searchLoading && input.count { !it.isWhitespace() } >= 2

    LaunchedEffect(available, directoryRefresh) {
        if (!available) {
            directoryRefreshQueued = false
            return@LaunchedEffect
        }
        directoryError = null
        directoryLoading = true
        try {
            val result = controller.counselingAdvisors(refresh = directoryRefresh != 0)
            if (result.success) directory = result
            else directoryError = if (result.needs_reconnect) Reconnect else "교수 목록을 불러오지 못했습니다."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            directoryError = error.message ?: "교수 목록을 불러오지 못했습니다."
        } finally {
            directoryLoading = false
        }
        if (directoryRefreshQueued) {
            directoryRefreshQueued = false
            directoryLoading = true
            directoryRefresh++
        }
    }

    LaunchedEffect(available, query, searchRequest) {
        searchResult = null
        searchError = null
        val request = searchRequest ?: return@LaunchedEffect
        if (request.first != query) {
            searchRequest = null
            return@LaunchedEffect
        }
        if (!available) return@LaunchedEffect
        searchLoading = true
        try {
            val result = controller.searchCounselingAdvisors(request.first)
            if (result.success) searchResult = result
            else searchError = if (result.needs_reconnect) Reconnect else "교수 이름을 검색하지 못했습니다."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            searchError = error.message ?: "교수 이름을 검색하지 못했습니다."
        } finally {
            searchLoading = false
        }
    }

    fun search() {
        val currentQuery = name.text.toString().trim()
        if (!canSearch(currentQuery)) return
        focus.clearFocus(force = true)
        keyboard?.hide()
        searchRequest = currentQuery to ++searchAttempt
    }

    val canChoose = available && enabled
    val source = if (searchOpen) CounselingAdvisorSource.General else directorySource
    val scroll = key(source) { rememberLazyListState() }
    if (!visible) return
    val error = if (searchOpen) searchError else directoryError
    val result = if (searchOpen) searchResult else directory
    val choices = result?.advisors.orEmpty().filter { it.source == source }.distinct()
    val loading = if (searchOpen) searchLoading else directoryLoading
    val message = when {
        !available -> "학교 계정으로 로그인한 뒤 상담 정보를 조회할 수 있습니다."
        error != null -> error
        result != null && choices.isEmpty() -> if (searchOpen) "검색 결과가 없습니다." else "포털에 등록된 교수가 없습니다."
        else -> null
    }
    PickCard(contentPadding = 0.dp) {
        Box(Modifier.fillMaxWidth()) {
            HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.outline)
            Row(
                Modifier.padding(start = 8.dp, top = 5.dp, end = 8.dp).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AdvisorTab("학부/과 교수", !searchOpen && directorySource == CounselingAdvisorSource.Department, canChoose) {
                    directorySource = CounselingAdvisorSource.Department
                    searchOpen = false
                    focusSearch = false
                    focus.clearFocus()
                }
                AdvisorTab("지도/멘토 교수", !searchOpen && directorySource == CounselingAdvisorSource.Mentor, canChoose) {
                    directorySource = CounselingAdvisorSource.Mentor
                    searchOpen = false
                    focusSearch = false
                    focus.clearFocus()
                }
                AdvisorSearchTab(
                    modifier = Modifier.weight(1f, fill = false),
                    expanded = searchOpen,
                    enabled = canChoose,
                    canSearch = canSearch(query),
                    name = name,
                    autoFocus = focusSearch,
                    onFocused = { focusSearch = false },
                    expand = {
                        searchOpen = true
                        focusSearch = true
                    },
                    search = ::search,
                )
            }
        }

        Box(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
            val list: @Composable () -> Unit = {
                AdvisorList(choices, canChoose, message, loading,
                    reconnect.takeIf { error == Reconnect && canChoose }, scroll, maxListHeight, onApply)
            }
            if (available && !searchOpen) {
                val pullState = rememberPullToRefreshState()
                var releasedQueued by rememberReleasedPullResult(pullState)
                Box(
                    Modifier.fillMaxWidth().clipToBounds().pullToRefresh(false, pullState, enabled = canChoose, onRefresh = {
                        releasedQueued = directoryLoading
                        if (directoryLoading) {
                            directoryRefreshQueued = true
                        } else {
                            directoryLoading = true
                            directoryRefresh++
                        }
                    }),
                ) {
                    list()
                    val fraction = pullState.distanceFraction
                    KnuPullRefreshIndicator(
                        fraction = fraction,
                        isReady = fraction >= 1f,
                        queued = releasedQueued ?: directoryLoading,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            } else list()
        }
    }
}

@Composable
private fun AdvisorTab(label: String, selected: Boolean, enabled: Boolean, select: () -> Unit) {
    Surface(
        shape = AdvisorTabShape,
        color = if (selected) Soft else Color.White,
        border = BorderStroke(1.dp, if (selected) Blue.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outline),
    ) {
        val color = if (!enabled) Muted else if (selected) Blue else Ink
        Row(
            Modifier.height(AdvisorTabHeight)
                .selectable(selected, enabled = enabled, role = Role.Tab, onClick = select)
                .padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun AdvisorSearchTab(
    modifier: Modifier,
    expanded: Boolean,
    enabled: Boolean,
    canSearch: Boolean,
    name: TextFieldState,
    autoFocus: Boolean,
    onFocused: () -> Unit,
    expand: () -> Unit,
    search: () -> Unit,
) {
    BoxWithConstraints(modifier) {
        val limit = maxWidth
        val width by animateDpAsState(if (expanded) limit else minOf(62.dp, limit), tween(220), label = "그외 탭 너비")
        Surface(
            modifier = Modifier.width(width),
            shape = AdvisorTabShape,
            color = if (expanded) Soft else Color.White,
            border = BorderStroke(1.dp, if (expanded) Blue.copy(alpha = 0.32f) else MaterialTheme.colorScheme.outline),
        ) {
            if (expanded && width >= minOf(102.dp, limit)) {
                val focus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(autoFocus) {
                    if (autoFocus) {
                        focus.requestFocus()
                        keyboard?.show()
                        onFocused()
                    }
                }
                Row(Modifier.height(AdvisorTabHeight).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        state = name,
                        modifier = Modifier.weight(1f).focusRequester(focus)
                            .semantics { contentDescription = "교수 이름" },
                        enabled = enabled,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = MaterialTheme.typography.labelLarge.copy(color = Ink),
                        cursorBrush = SolidColor(Blue),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        onKeyboardAction = { search() },
                        decorator = { field ->
                            Box {
                                if (name.text.isEmpty()) Text("이름 (2자 이상)", color = Muted,
                                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                field()
                            }
                        },
                    )
                    IconButton(onClick = search, enabled = canSearch,
                        modifier = Modifier.size(AdvisorTabHeight).semantics { contentDescription = "포털에서 검색" }) {
                        PickIcon(13, Modifier.size(16.dp))
                    }
                }
            } else {
                val color = if (enabled) Ink else Muted
                Row(
                    Modifier.height(AdvisorTabHeight).selectable(expanded, enabled = enabled, role = Role.Tab, onClick = expand)
                        .padding(horizontal = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("그외", color = color, style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1)
                    CompositionLocalProvider(LocalContentColor provides color) { PickIcon(13, Modifier.size(14.dp)) }
                }
            }
        }
    }
}

@Composable
private fun AdvisorList(
    choices: List<CounselingAdvisor>,
    enabled: Boolean,
    message: String? = null,
    loading: Boolean = false,
    reconnect: (() -> Unit)? = null,
    scroll: LazyListState = rememberLazyListState(),
    maxHeight: Dp,
    onApply: (CounselingAdvisor) -> Unit,
) {
    val visibleRows = 5
    val rowHeight = 54.dp
    val listHeight = with(LocalDensity.current) { (rowHeight.roundToPx() * visibleRows).toDp() }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Box(Modifier.fillMaxWidth().height(minOf(listHeight, maxHeight))) {
            LazyColumn(
                Modifier.fillMaxSize().semantics { contentDescription = "교수 목록" },
                state = scroll,
            ) {
                items(choices.size) { index ->
                    val advisor = choices[index]
                    Box(Modifier.fillMaxWidth().height(rowHeight)) {
                        Row(
                            Modifier.fillMaxSize().padding(start = 12.dp, end = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(advisor.name, fontWeight = FontWeight.SemiBold, color = Ink,
                                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!advisor.department.isNullOrBlank()) Text(advisor.department, color = Muted,
                                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(
                                onClick = { onApply(advisor) },
                                enabled = enabled,
                                modifier = Modifier.semantics { contentDescription = "${advisor.label} 상담 신청" },
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) {
                                Text("신청", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        if (index < choices.lastIndex) HorizontalDivider(Modifier.align(Alignment.BottomCenter),
                            color = Background)
                    }
                }
            }
            if (scroll.canScrollBackward || scroll.canScrollForward) {
                Canvas(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp).padding(vertical = 7.dp)
                    .width(3.dp).fillMaxHeight()) {
                    val itemSize = rowHeight.roundToPx().toFloat()
                    val total = itemSize * choices.size
                    val thumb = size.height * (scroll.layoutInfo.viewportSize.height / total).coerceIn(0f, 1f)
                    val position = scroll.firstVisibleItemIndex * itemSize + scroll.firstVisibleItemScrollOffset
                    val top = (size.height * position / total).coerceIn(0f, size.height - thumb)
                    drawRoundRect(Blue.copy(alpha = 0.28f), topLeft = Offset(0f, top),
                        size = Size(size.width, thumb), cornerRadius = CornerRadius(size.width / 2))
                }
            }
            if (loading && choices.isEmpty()) {
                LoadingStatus("교수 목록 가져오는 중..", Modifier.align(Alignment.Center).padding(horizontal = 24.dp))
            } else if (loading) LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth())
            if (message != null) {
                val alignment = if (choices.isEmpty()) Alignment.Center else Alignment.BottomCenter
                Column(
                    Modifier.align(alignment).background(Color.White).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Caption(message)
                    if (reconnect != null) TextButton(onClick = reconnect) { Text("학교 계정 다시 연결") }
                }
            }
        }
    }
}

@Composable
private fun <T> CounselingChoice(value: String, choices: List<T>, label: (T) -> String, enabled: Boolean, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(value, Modifier.weight(1f))
            PickIcon(9)
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            for (item in choices) {
                DropdownMenuItem(text = { Text(label(item)) }, onClick = { expanded = false; select(item) })
            }
        }
    }
}
