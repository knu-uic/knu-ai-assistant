package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Instant

private val noticeSorts = listOf("default" to "기본순", "posted_desc" to "게시일 · 최신순", "posted_asc" to "게시일 · 오래된순")
private val closedNoticeShape = RoundedCornerShape(16.dp)
private val closedNoticeShade = Brush.verticalGradient(listOf(Color(0xFFF7F8FA), Color(0xFFE9EDF2)))
private val closedNoticeInk = Color(0xFF455165)

internal fun deadlineBadgeColors(daysLeft: Long?, closed: Boolean = false): Pair<Color, Color> = when {
    closed || (daysLeft != null && daysLeft < 0) -> closedNoticeInk to Color(0xFFE1E5EB)
    daysLeft == 0L -> Color(0xFF9A2125) to Color(0xFFFFDBDD)
    daysLeft in 1L..3L -> Color(0xFFA62833) to Color(0xFFFDEBEC)
    daysLeft in 4L..7L -> Color(0xFF884611) to Color(0xFFFFEDDB)
    daysLeft in 8L..14L -> Color(0xFF77561A) to Color(0xFFFFF4D9)
    else -> Blue to Soft
}

@Composable
internal fun NoticeDeadlineBadge(label: String, daysLeft: Int? = null, compact: Boolean = false) {
    val remaining = daysLeft ?: when (label) {
        "오늘 마감", "D-DAY" -> 0
        else -> label.removePrefix("D-").toIntOrNull()
    }
    val (ink, background) = deadlineBadgeColors(remaining?.toLong(), closed = label == "마감")
    Surface(shape = RoundedCornerShape(8.dp), color = background, contentColor = ink) {
        Text(
            label, modifier = Modifier.padding(horizontal = if (compact) 7.dp else 9.dp, vertical = if (compact) 2.dp else 4.dp),
            fontSize = 11.sp, lineHeight = if (compact) 14.sp else TextUnit.Unspecified,
            fontWeight = FontWeight.SemiBold, maxLines = 1,
        )
    }
}

@Composable
internal fun NoticeScreen(state: AppState, controller: AppController, openUrl: (String) -> Unit) {
    val connected = state.knuServerConnected
    val loadingEmpty = connected && state.noticesLoading && state.notices.isEmpty()
    val filters = state.noticeFilters
    val latestFilters by rememberUpdatedState(filters)
    var query by rememberSaveable { mutableStateOf(filters.query) }
    var showFilters by remember { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    var showDepartments by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Notice?>(null) }
    val focus = LocalFocusManager.current
    val listState = rememberLazyListState()
    var searchVisible by remember { mutableStateOf(true) }
    var searchFocused by remember { mutableStateOf(false) }
    var firstPage by rememberSaveable(filters) { mutableIntStateOf(1) }
    val window = noticePageWindow(state.noticePage, firstPage, state.noticeTotalPages)
    SideEffect { if (!window.isEmpty()) firstPage = window.first }
    val revealThreshold = with(LocalDensity.current) { 12.dp.toPx() }
    val searchScroll = remember(listState, revealThreshold) {
        object : NestedScrollConnection {
            private var distance = 0f

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val delta = consumed.y
                if (source != NestedScrollSource.UserInput || delta == 0f) return Offset.Zero
                if ((delta > 0) != (distance > 0)) distance = 0f
                distance = (distance + delta).coerceIn(-revealThreshold, revealThreshold)
                if (!listState.canScrollBackward || distance >= revealThreshold) searchVisible = true
                else if (distance <= -revealThreshold) searchVisible = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(filters, state.noticePage) {
        searchVisible = true
        listState.scrollToItem(0)
    }
    fun search() { focus.clearFocus(); controller.notices(latestFilters.copy(query = query.trim())) }
    LaunchedEffect(query) {
        delay(350)
        if (query.trim() != latestFilters.query) controller.notices(latestFilters.copy(query = query.trim()))
    }
    if (showFilters) NoticeFilterSheet(filters, { showFilters = false }) {
        controller.notices(it.copy(query = query.trim())); showFilters = false
    }
    if (showDepartments) NoticeDepartmentDialog(
        ownDepartment = state.profile?.major?.takeIf { it.isNotBlank() },
        choices = state.noticeOptions.departments,
        selected = filters.departments,
        dismiss = { showDepartments = false },
    ) { departments ->
        controller.notices(latestFilters.copy(scopes = listOf("department"), departments = departments, query = query.trim()))
        showDepartments = false
    }
    fun closeNotice() { selected = null; controller.dismissPushedNotice() }
    (state.pushedNotice ?: selected)?.let { notice ->
        NoticeDetailDialog(notice, controller, connected, openUrl, ::closeNotice)
    }
    if (state.pushedNoticeId != null && state.pushedNotice == null && selected == null) {
        AlertDialog(
            onDismissRequest = ::closeNotice,
            title = { Text("공지") },
            text = {
                when {
                    state.pushedNoticeError != null -> Text(state.pushedNoticeError)
                    !connected -> Text("KNU 서버에 연결되면 공지를 엽니다.")
                    else -> Box(Modifier.fillMaxWidth().heightIn(min = 80.dp), contentAlignment = Alignment.Center) {
                        LoadingStatus("공지 가져오는 중..", fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                if (state.pushedNoticeError != null) TextButton(onClick = {
                    state.pushedNoticeId?.let(controller::openPushedNotice)
                }) { Text("다시 시도") }
            },
            dismissButton = { TextButton(onClick = ::closeNotice) { Text("닫기") } },
        )
    }

    val refreshPage = if (state.noticesLoading) state.noticeRequestedPage else state.noticePage
    val noticeTarget = state.noticeFilters to refreshPage
    RefreshablePage(
        refreshKey = noticeTarget,
        loadingEmptyContent = loadingEmpty,
        loadingLabel = "공지 가져오는 중..",
        enabled = connected,
        refreshing = state.noticesLoading,
        onRefresh = {
            controller.requestPullRefresh(
                noticeTarget, refreshing = { it.noticesLoading },
                relevant = { it.noticeFilters == noticeTarget.first && it.noticeRequestedPage == refreshPage && it.knuServerConnected },
            ) {
                controller.notices(noticeTarget.first, refreshPage, keepExisting = true, refreshing = true)
            }
        },
        header = {
            Column(Modifier.fillMaxWidth()) {
                PageTitle("공지", syncState = state, refreshStage = "공지 갱신 중…".takeIf { state.noticesRefreshing })
                AnimatedVisibility(
                    visible = searchVisible || searchFocused,
                    enter = expandVertically(expandFrom = Alignment.Bottom),
                    exit = shrinkVertically(shrinkTowards = Alignment.Bottom),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                Modifier.weight(1f).height(46.dp),
                                shape = CircleShape,
                                color = Color.White,
                                border = BorderStroke(1.dp, Color(0xFFDFE5EE)),
                                shadowElevation = 1.dp
                            ) {
                                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    BasicTextField(
                                        query, onValueChange = { query = it.take(300) }, singleLine = true,
                                        textStyle = TextStyle(color = Ink, fontSize = 14.sp),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        keyboardActions = KeyboardActions(onSearch = { search() }),
                                        modifier = Modifier.weight(1f).onFocusChanged { searchFocused = it.isFocused }
                                            .semantics { contentDescription = "공지 검색어" },
                                        decorationBox = { input ->
                                            Box {
                                                if (query.isEmpty()) Text(
                                                    "공지 검색", color = Muted, fontSize = 14.sp,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                                )
                                                input()
                                            }
                                        }
                                    )
                                    IconButton(
                                        onClick = { focus.clearFocus(); showFilters = true },
                                        modifier = Modifier.size(40.dp).semantics { contentDescription = "상세 필터" },
                                        colors = IconButtonDefaults.iconButtonColors(contentColor = if (filters.hasAdvanced) Blue else Muted)
                                    ) {
                                        Box {
                                            PickIcon(14, Modifier.size(18.dp))
                                            if (filters.hasAdvanced) Box(Modifier.size(5.dp).background(Blue, CircleShape).align(Alignment.TopEnd))
                                        }
                                    }
                                    Box(Modifier.width(1.dp).height(18.dp).background(Color(0xFFE1E7F0)))
                                    IconButton(
                                        onClick = { search() },
                                        modifier = Modifier.size(40.dp).semantics { contentDescription = "검색" }
                                    ) {
                                        PickIcon(13, Modifier.size(19.dp))
                                    }
                                }
                            }
                            Box {
                                IconButton(
                                    onClick = { focus.clearFocus(); showSort = true },
                                    modifier = Modifier.size(44.dp).semantics { contentDescription = "공지 정렬: ${noticeSorts.firstOrNull { it.first == filters.sort }?.second.orEmpty()}" }
                                ) {
                                    PickIcon(15, Modifier.size(22.dp))
                                }
                                DropdownMenu(showSort, onDismissRequest = { showSort = false }) {
                                    noticeSorts.forEach { (value, label) ->
                                        DropdownMenuItem(
                                            text = { Text(label, color = if (filters.sort == value) Blue else Ink) },
                                            trailingIcon = { if (filters.sort == value) Text("✓", color = Blue) },
                                            onClick = { showSort = false; controller.notices(filters.copy(sort = value, query = query.trim())) }
                                        )
                                    }
                                }
                            }
                        }
                        val canFilter = connected || state.noticeOptions.categories.isNotEmpty()
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = Color.White,
                            border = BorderStroke(1.dp, Color(0xFFEEF2F7)),
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                NoticeCardRow("구분", listOf("common" to "공통", "department" to "학과"), filters.scopes, enabled = canFilter,
                                    onLongClick = { if (it == "department") { focus.clearFocus(); showDepartments = true } }) { value ->
                                    controller.notices(filters.copy(scopes = toggleNoticeCard(filters.scopes, value,
                                        listOf("common", "department")), query = query.trim()))
                                }
                                NoticeCardRow("카테고리", state.noticeOptions.categories.map { it to it }, filters.categories, enabled = canFilter) {
                                    controller.notices(filters.copy(categories = toggleNoticeCard(filters.categories, it,
                                        state.noticeOptions.categories), query = query.trim()))
                                }
                            }
                        }
                    }
                }
            }
        },
    ) {
        if (state.noticesLoading && !state.noticesRefreshing && !loadingEmpty) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().nestedScroll(searchScroll),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (filters.hasAdvanced || filters.query.isNotBlank()) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull(filters.query.takeIf { it.isNotBlank() }?.let { "‘$it’ 검색" },
                        if (filters.hasAdvanced) "상세 필터 적용 중" else null).joinToString(" · "),
                        color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { query = ""; controller.notices(NoticeFilters()) }) { Text("초기화", fontSize = 12.sp) }
                }
            }
            if (connected) {
                if (state.notices.isEmpty() && !state.noticesLoading && state.noticesError == null && !state.busy) item {
                    PickCard { Caption("조건에 맞는 공지가 없습니다.") }
                }
            } else if (state.notices.isEmpty()) item {
                PickCard { KnuDisconnectedLabel() }
            }
            items(state.notices, key = { it.url }) { n ->
                val closed = n.deadline_tone == "neutral"
                val backdrop = if (closed) Modifier.clip(closedNoticeShape).background(closedNoticeShade) else Modifier
                PickCard(
                    modifier = backdrop.clickable { selected = n },
                    contentPadding = 16.dp, containerColor = if (closed) Color.Transparent else Color.White,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(n.source_name ?: "학교 공지", color = if (closed) closedNoticeInk else Blue,
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        n.deadline_label?.let { NoticeDeadlineBadge(it) }
                    }
                    Text(n.title, color = if (closed) closedNoticeInk else Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 24.sp)
                    Text(n.summary ?: n.content.orEmpty(), fontSize = 13.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Caption(listOfNotNull(n.category, n.department, n.posted_at).joinToString(" · "))
                }
            }
            if (connected) {
                state.noticesError?.let { error -> item {
                    PickCard {
                        Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                        TextButton(onClick = {
                            controller.notices(page = state.noticeRequestedPage, keepExisting = true)
                        }) { Text("다시 시도") }
                    }
                } }
            }
            if (!window.isEmpty()) item {
                PageNumberBar(window, state.noticePage, state.noticeTotalPages, enabled = !state.noticesLoading) { page ->
                    focus.clearFocus()
                    if (page != state.noticePage) controller.notices(page = page, keepExisting = true)
                }
            }
        }
    }
}

@Composable
internal fun PageNumberBar(
    window: IntRange, current: Int, total: Int, enabled: Boolean, onPage: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = { onPage(window.first - 1) }, enabled = enabled && window.first > 1,
            contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("‹ 이전", fontSize = 12.sp, maxLines = 1)
        }
        Row(Modifier.widthIn(max = 220.dp).weight(1f, fill = false),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
            window.forEach { page ->
                val active = page == current
                TextButton(
                    onClick = { onPage(page) }, enabled = enabled,
                    modifier = Modifier.weight(1f, fill = false).widthIn(max = 44.dp)
                        .semantics { selected = active; contentDescription = "${page}페이지" },
                    colors = ButtonDefaults.textButtonColors(contentColor = Ink),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    val highlight = if (active) {
                        Modifier.background(if (enabled) Blue else Soft, RoundedCornerShape(7.dp))
                    } else Modifier
                    Box(
                        Modifier.defaultMinSize(minWidth = 28.dp, minHeight = 28.dp)
                            .then(highlight).padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(page.toString(), fontSize = 12.sp, maxLines = 1,
                            color = if (active && enabled) Color.White else Color.Unspecified,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
        TextButton(onClick = { onPage(window.last + 1) }, enabled = enabled && window.last < total,
            contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("다음 ›", fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun NoticeDetailDialog(
    notice: Notice, controller: AppController, connected: Boolean, openUrl: (String) -> Unit,
    close: () -> Unit,
) {
    val id = notice.content_id?.takeIf { notice.html == null }
    var html by remember(notice.url, notice.html) { mutableStateOf(notice.html) }
    var loading by remember(notice.url, id) { mutableStateOf(id != null) }
    LaunchedEffect(notice.url, id, connected) {
        if (id != null && html == null) {
            try {
                html = controller.noticeDetail(id, fetchRemote = connected)?.html
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The list's stored text is still available when detail retrieval fails.
            } finally {
                loading = false
            }
        } else {
            loading = false
        }
    }
    val body = notice.content?.takeIf { it.isNotBlank() } ?: notice.summary ?: "본문은 원문에서 확인해주세요."
    AlertDialog(
        onDismissRequest = close,
        title = { Text(notice.title, fontSize = 19.sp) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Caption(listOfNotNull(notice.source_name, notice.department, notice.posted_at).joinToString(" · "))
                notice.deadline_label?.let { NoticeDeadlineBadge(it) }
                val preview = html
                when {
                    loading -> Box(Modifier.fillMaxWidth().heightIn(min = 88.dp), contentAlignment = Alignment.Center) {
                        LoadingStatus("공지 내용 가져오는 중..")
                    }
                    !preview.isNullOrBlank() ->
                        DocumentBodyView(preview, body, controller.serverUrl, Modifier.fillMaxWidth().weight(1f))
                    else -> Text(body, modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        fontSize = 14.sp, lineHeight = 23.sp)
                }
                if (notice.target.isNotEmpty()) Caption("대상: ${notice.target.joinToString(", ")}")
            }
        },
        confirmButton = { TextButton(onClick = { openUrl(notice.url) }) { Text("학교 원문 열기") } },
        dismissButton = { TextButton(onClick = close) { Text("닫기") } },
    )
}

@Composable
private fun NoticeCardRow(label: String, choices: List<Pair<String, String>>, selected: List<String>, enabled: Boolean = true,
    onLongClick: ((String) -> Unit)? = null, onClick: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, modifier = Modifier.width(54.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            (listOf("" to "전체") + choices).forEachIndexed { index, (value, text) ->
                if (index == 1) VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp), color = Color(0xFFCAD4E1))
                val active = if (value.isEmpty()) selected.isEmpty() else value in selected
                Box(Modifier.heightIn(min = 40.dp).combinedClickable(
                    enabled = enabled,
                    role = Role.Checkbox,
                    onLongClick = if (onLongClick != null && value == "department") ({ onLongClick(value) }) else null,
                    onLongClickLabel = if (onLongClick != null && value == "department") "학과 선택" else null,
                    onClick = { onClick(value) },
                ).semantics { this.selected = active; contentDescription = "$label $text" }, contentAlignment = Alignment.Center) {
                    Surface(shape = RoundedCornerShape(9.dp),
                    color = if (active) Soft else Color(0xFFF7F9FC), contentColor = if (active) Blue else Muted,
                    border = BorderStroke(1.dp, if (active) Blue.copy(alpha = .24f) else Color(0xFFE9EEF5))) {
                    Row(Modifier.heightIn(min = 30.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (active) Box(Modifier.size(4.dp).background(Blue, CircleShape))
                        Text(text, fontSize = 12.sp, maxLines = 1, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                        if (value == "department" && onLongClick != null) Text("⋮", fontSize = 12.sp, color = Muted)
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeDepartmentDialog(ownDepartment: String?, choices: List<String>, selected: List<String>,
    dismiss: () -> Unit, apply: (List<String>) -> Unit) {
    val departments = remember(ownDepartment, choices, selected) {
        (listOfNotNull(ownDepartment) + choices + selected).distinct()
    }
    var draft by remember { mutableStateOf(selected.ifEmpty { listOfNotNull(ownDepartment) }) }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text("학과 선택", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("기본은 내 학과입니다. 다른 학과도 함께 선택할 수 있어요.", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = ownDepartment != null, onClick = { draft = listOfNotNull(ownDepartment) }) { Text("내 학과", fontSize = 12.sp) }
                    TextButton(enabled = departments.isNotEmpty(), onClick = { draft = departments }) { Text("전체 선택", fontSize = 12.sp) }
                }
                if (departments.isEmpty()) Caption("선택할 수 있는 학과가 없습니다.")
                else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 288.dp)) {
                    items(departments, key = { it }) { department ->
                        val checked = department in draft
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                            draft = if (checked) draft - department else draft + department
                        }.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Text(department, modifier = Modifier.weight(1f), fontSize = 13.sp, color = Ink,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (department == ownDepartment) Text("내 학과", fontSize = 10.sp, color = Blue)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = draft.isNotEmpty(), onClick = {
            apply(if (draft == listOfNotNull(ownDepartment)) emptyList() else draft)
        }) { Text("적용") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } },
        containerColor = Color.White,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoticeFilterSheet(filters: NoticeFilters, dismiss: () -> Unit, apply: (NoticeFilters) -> Unit) {
    var draft by remember { mutableStateOf(filters) }
    var dateField by remember { mutableStateOf<String?>(null) }
    val invalidRange = draft.dateFrom.isNotBlank() && draft.dateTo.isNotBlank() && draft.dateFrom > draft.dateTo
    dateField?.let { field ->
        val value = if (field == "from") draft.dateFrom else draft.dateTo
        val picker = rememberDatePickerState(initialSelectedDateMillis = value.takeIf { it.isNotBlank() }?.let {
            runCatching { Instant.parse("${it}T00:00:00Z").toEpochMilliseconds() }.getOrNull()
        })
        DatePickerDialog(onDismissRequest = { dateField = null }, confirmButton = {
            TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                val date = picker.selectedDateMillis?.let { Instant.fromEpochMilliseconds(it).toString().take(10) }.orEmpty()
                draft = if (field == "from") draft.copy(dateFrom = date) else draft.copy(dateTo = date)
                dateField = null
            }) { Text("선택") }
        }, dismissButton = { TextButton(onClick = { dateField = null }) { Text("취소") } }) { DatePicker(picker) }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("상세 필터", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = { draft = draft.copy(status = "any", timeScope = "current", dateFrom = "", dateTo = "") }) { Text("초기화") }
            }
            NoticeCardRow("일정 상태", listOf("open" to "진행 중", "upcoming" to "예정", "closed" to "마감"),
                if (draft.status == "any") emptyList() else listOf(draft.status)) { draft = draft.copy(status = it.ifEmpty { "any" }) }
            NoticeCardRow("조회 범위", listOf("current" to "현재 공지", "historical" to "과거 공지"),
                if (draft.timeScope == "all") emptyList() else listOf(draft.timeScope)) { draft = draft.copy(timeScope = it.ifEmpty { "all" }) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("게시 기간", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { dateField = "from" }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                        Text(draft.dateFrom.ifBlank { "시작일" }, fontSize = 13.sp)
                    }
                    OutlinedButton(onClick = { dateField = "to" }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                        Text(draft.dateTo.ifBlank { "종료일" }, fontSize = 13.sp)
                    }
                }
                if (draft.dateFrom.isNotBlank() || draft.dateTo.isNotBlank()) TextButton(onClick = { draft = draft.copy(dateFrom = "", dateTo = "") }) { Text("기간 해제") }
                if (invalidRange) Text("종료일을 시작일 이후로 선택해주세요.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
            Button(onClick = { apply(draft) }, enabled = !invalidRange, modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp)) { Text("필터 적용") }
        }
    }
}
