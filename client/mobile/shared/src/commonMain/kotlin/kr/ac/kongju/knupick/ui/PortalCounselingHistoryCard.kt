package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DatePicker
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.data.CounselingCancellation
import kr.ac.kongju.knupick.data.CounselingCancellationStatus
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingRecord
import kr.ac.kongju.knupick.data.PortalCounselingSelection
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PortalCounselingHistoryCard(
    controller: AppController,
    visible: Boolean,
    available: Boolean,
    modifier: Modifier,
    cancellations: Map<String, CounselingCancellation>,
    reconnect: () -> Unit,
    open: (PortalCounselingSelection) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val today = remember { (Clock.System.now() + 9.hours).toString().take(10) }
    var from by remember { mutableStateOf(today.take(4) + "-01-01") }
    var to by remember { mutableStateOf(today) }
    var appliedRange by remember { mutableStateOf(Pair(from, to)) }
    var cacheReady by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PortalCounselingHistory?>(null) }
    var loading by remember { mutableStateOf(false) }
    var querying by remember { mutableStateOf(false) }
    var needsReconnect by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var dateField by remember { mutableStateOf<Boolean?>(null) }
    val historyScroll = rememberLazyListState()
    val reversed = from > to

    val confirmedCancellations = cancellations.filterValues { it.status == CounselingCancellationStatus.Confirmed }.keys
    LaunchedEffect(available, confirmedCancellations) {
        if (!available || (cacheReady && confirmedCancellations.isEmpty())) return@LaunchedEffect
        controller.cachedPortalCounselingHistory()?.let {
            result = it
            if (!cacheReady) {
                from = it.from
                to = it.to
                appliedRange = it.from to it.to
            }
        }
        cacheReady = true
    }
    LaunchedEffect(appliedRange, result?.from, result?.to) {
        if (result?.recordsIn(appliedRange.first, appliedRange.second)?.isNotEmpty() == true) {
            historyScroll.scrollToItem(0)
        }
    }

    fun search() {
        if (!available || !cacheReady || querying || reversed) return
        val start = from
        val end = to
        appliedRange = start to end
        querying = true
        loading = true
        needsReconnect = false
        error = null
        scope.launch {
            try {
                val history = controller.portalCounselingHistory(start, end) {
                    result = it
                    loading = false
                }
                if (history.success) result = history
                else {
                    needsReconnect = history.needs_reconnect
                    error = if (needsReconnect) "학교 계정을 다시 연결해 주세요." else "상담 내역을 불러오지 못했습니다."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "상담 내역을 불러오지 못했습니다."
            } finally {
                querying = false
                loading = false
            }
        }
    }

    if (!visible) return
    dateField?.let { start ->
        val current = if (start) from else to
        val picker = rememberDatePickerState(initialSelectedDateMillis =
            runCatching { Instant.parse("${current}T00:00:00Z").toEpochMilliseconds() }.getOrNull())
        DatePickerDialog(
            onDismissRequest = { dateField = null },
            confirmButton = {
                TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                    val millis = picker.selectedDateMillis ?: return@TextButton
                    val chosen = Instant.fromEpochMilliseconds(millis).toString().take(10)
                    if (start) from = chosen else to = chosen
                    dateField = null
                }) { Text("선택") }
            },
            dismissButton = { TextButton(onClick = { dateField = null }) { Text("취소") } },
        ) { DatePicker(picker) }
    }

    val cached = result?.takeIf { available }
    val (appliedFrom, appliedTo) = appliedRange
    val partialCache = cached != null && !cached.covers(appliedFrom, appliedTo)
    val items = remember(cached, appliedRange) {
        cached?.recordsIn(appliedFrom, appliedTo).orEmpty().sortedWith(compareByDescending<PortalCounselingRecord> { it.applied_date.orEmpty() }
            .thenByDescending { it.counseling_date.orEmpty() })
    }
    val density = LocalDensity.current
    val rowHeight = 54.dp * maxOf(1f, density.fontScale)
    val previewHeight = with(density) { (rowHeight.roundToPx() * 5).toDp() }
    PickCard(modifier, contentPadding = 14.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val canEdit = available && cacheReady && !loading
            val controls: @Composable () -> Unit = {
                HistoryDateRange(from, to, canEdit, canEdit && !querying && !reversed, { dateField = it }, ::search)
            }
            if (maxWidth >= 296.dp && LocalDensity.current.fontScale <= 1.1f) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    HistoryHeading(Modifier.weight(1f))
                    controls()
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HistoryHeading()
                    Box(Modifier.align(Alignment.End)) { controls() }
                }
            }
        }
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).height(previewHeight)) {
            if (reversed) Caption("종료일은 시작일 이후여야 합니다.")
            if (!available) Caption("학교 계정으로 로그인하면 상담 내역을 볼 수 있습니다.")
            if (loading && items.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (querying && !loading) Caption("상담 내용 저장 중…")
            if (partialCache && !loading) Caption("저장된 내역만 표시됩니다. 전체 내역은 조회로 확인할 수 있습니다.")
            error?.let { Caption(it) }
            if (needsReconnect) TextButton(onClick = reconnect) { Text("학교 계정 다시 연결") }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    Modifier.fillMaxSize()
                        .semantics { contentDescription = "상담 내역 목록" },
                    state = historyScroll,
                ) {
                    items(items.size) { index ->
                        val record = items[index]
                        val selection = if (record.portal_key != null) cached?.selectionFor(record) else null
                        val action = selection?.let { selected -> { open(selected) } }
                        Box(Modifier.fillMaxWidth().height(rowHeight)) {
                            val cancellation = cancellations[record.portal_key]?.status
                            val status = when (cancellation) {
                                CounselingCancellationStatus.Pending -> "취소 확인 중"
                                CounselingCancellationStatus.Unconfirmed -> "취소 확인 필요"
                                CounselingCancellationStatus.Confirmed -> "취소"
                                else -> record.status
                            }
                            PortalCounselingHistoryRow(record.copy(status = status), rowHeight, action)
                            if (index < items.lastIndex) HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Background)
                        }
                    }
                }
                if (items.isEmpty() && (loading || (available && !cacheReady))) {
                    LoadingStatus("상담 가져오는 중..", Modifier.align(Alignment.Center).padding(horizontal = 24.dp))
                } else if (cached != null && items.isEmpty()) {
                    Box(Modifier.align(Alignment.Center)) { Caption("선택한 기간에 저장된 상담 내역이 없습니다.") }
                }
            }
        }
    }
}

@Composable
private fun HistoryHeading(modifier: Modifier = Modifier) {
    Text("상담 조회", modifier, fontWeight = FontWeight.Bold, color = Ink,
        style = MaterialTheme.typography.titleMedium, maxLines = 1)
}

@Composable
private fun HistoryDateRange(
    from: String,
    to: String,
    editable: Boolean,
    canSearch: Boolean,
    edit: (Boolean) -> Unit,
    search: () -> Unit,
) {
    val border = MaterialTheme.colorScheme.outline
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.height(40.dp).clip(shape).border(1.dp, border, shape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HistoryDateField(from, "시작일", editable) { edit(true) }
        VerticalDivider(color = border)
        Box(Modifier.width(14.dp).height(40.dp).background(Background), contentAlignment = Alignment.Center) {
            Text("~", style = MaterialTheme.typography.labelSmall, color = Muted)
        }
        VerticalDivider(color = border)
        HistoryDateField(to, "종료일", editable) { edit(false) }
        VerticalDivider(color = border)
        Box(
            Modifier.height(40.dp).background(Soft).clickable(enabled = canSearch, role = Role.Button, onClick = search)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("조회", style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = if (canSearch) Blue else Muted)
        }
    }
}

@Composable
private fun HistoryDateField(value: String, label: String, enabled: Boolean, edit: () -> Unit) {
    Row(
        Modifier.height(40.dp).clickable(enabled = enabled, role = Role.Button, onClick = edit)
            .semantics { contentDescription = "$label $value" }.padding(horizontal = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(value, style = MaterialTheme.typography.labelSmall, color = Ink, maxLines = 1)
        CompositionLocalProvider(LocalContentColor provides Muted) { PickIcon(3, Modifier.size(13.dp)) }
    }
}

@Composable
private fun PortalCounselingHistoryRow(record: PortalCounselingRecord, rowHeight: Dp, open: (() -> Unit)?) {
    val click = if (open != null) Modifier.clip(RoundedCornerShape(8.dp)).clickable(
        role = Role.Button, onClickLabel = "상담 내용 보기", onClick = open,
    ) else Modifier
    Row(Modifier.fillMaxWidth().height(rowHeight).then(click).padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(listOfNotNull(record.advisor.takeIf(String::isNotBlank), record.advisor_type)
                .joinToString(" · ").ifEmpty { "상담자 미표시" }, fontWeight = FontWeight.SemiBold, color = Ink,
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val dates = listOfNotNull(record.counseling_date?.let { "상담일 $it" },
                record.applied_date?.let { "신청일 $it" }).joinToString(" · ")
            if (dates.isNotEmpty()) Text(dates, color = Muted, style = MaterialTheme.typography.labelSmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        record.status?.let { Tag(it, danger = it == "취소") }
        if (open != null) Text("›", style = MaterialTheme.typography.titleSmall, color = Muted)
    }
}

@Composable
internal fun PortalCounselingDetailsCard(
    controller: AppController,
    selection: PortalCounselingSelection,
    available: Boolean,
    cancellation: CounselingCancellation?,
    reconnect: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var details by remember(selection) { mutableStateOf<PortalCounselingDetail?>(null) }
    var error by remember(selection) { mutableStateOf<String?>(null) }
    var reconnectRequired by remember(selection) { mutableStateOf(false) }
    var retry by remember(selection) { mutableIntStateOf(0) }
    var confirmCancel by remember(selection) { mutableStateOf(false) }
    var queuing by remember(selection) { mutableStateOf(false) }
    var cancelError by remember(selection) { mutableStateOf<String?>(null) }
    val record = selection.record
    val status = cancellation?.status
    val canceled = status == CounselingCancellationStatus.Confirmed || details?.canceled == true
    val pending = queuing || status == CounselingCancellationStatus.Pending
    val canCancel = available && record.canCancel && !canceled && !pending &&
        (status == null || status == CounselingCancellationStatus.Rejected)

    fun submitCancellation(verify: Boolean) {
        if (queuing) return
        queuing = true
        cancelError = null
        scope.launch {
            try {
                if (verify) controller.checkPortalCounselingCancellation(requireNotNull(record.portal_key))
                else controller.cancelPortalCounseling(selection)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                cancelError = failure.message ?: "상담 취소 상태를 확인하지 못했습니다."
            } finally {
                queuing = false
            }
        }
    }

    if (confirmCancel) AlertDialog(
        onDismissRequest = { confirmCancel = false },
        title = { Text("상담을 취소할까요?") },
        text = { Text("${record.advisor.ifBlank { "선택한 상담자" }} 상담이 학교 포털에서 취소됩니다.") },
        confirmButton = {
            TextButton(enabled = canCancel, onClick = {
                confirmCancel = false
                submitCancellation(verify = false)
            }) { Text("상담 취소", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("돌아가기") } },
    )

    LaunchedEffect(selection, available, retry) {
        if (!available) return@LaunchedEffect
        error = null
        reconnectRequired = false
        try {
            val response = controller.portalCounselingDetail(selection)
            if (response.success) details = response
            else {
                reconnectRequired = response.needs_reconnect
                error = if (reconnectRequired) "학교 계정을 다시 연결해 주세요." else "상담 내용을 불러오지 못했습니다."
            }
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (failure: Exception) {
            error = failure.message ?: "상담 내용을 불러오지 못했습니다."
        }
    }
    val detail = details
    PickCard {
        if (detail != null) {
            Text("신청 제목", Modifier.semantics { heading() }, color = Muted,
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            if (detail.title == null) Caption("등록된 제목이 없습니다.")
            else SelectionContainer {
                Text(detail.title, Modifier.fillMaxWidth(), color = Ink, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleLarge.copy(lineHeight = 29.sp))
            }
        }
        CounselingDetailSummary(if (canceled) record.copy(status = "취소") else record, detail?.mode)
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
        when {
            !available -> Caption("학교 계정으로 로그인하면 상담 내용을 볼 수 있습니다.")
            error != null && !canceled -> {
                Caption(error.orEmpty())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (reconnectRequired) TextButton(onClick = reconnect) { Text("학교 계정 다시 연결") }
                    TextButton(onClick = { retry++ }) { Text("다시 조회") }
                }
            }
            detail == null && !canceled -> Box(Modifier.fillMaxWidth().heightIn(min = 96.dp), contentAlignment = Alignment.Center) {
                LoadingStatus("상담 내용 가져오는 중..")
            }
            detail != null -> {
                CounselingDetailEntry("Q", "신청 내용", detail.request, "등록된 신청 내용이 없습니다.")
                if (!canceled || detail.canceled) {
                    HorizontalDivider(Modifier.padding(start = 36.dp), color = MaterialTheme.colorScheme.outline)
                    CounselingDetailEntry(
                        if (detail.canceled) "!" else "A",
                        if (detail.canceled) "취소 내용" else "상담 내용 (답변)",
                        detail.reply, "포털에 등록된 내용이 없습니다.", highlighted = true,
                    )
                }
            }
        }
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        when {
            status == CounselingCancellationStatus.Confirmed -> Caption("학교 포털에서 상담 취소를 확인했습니다.")
            pending -> Caption("상담 취소 상태 확인 중…")
            status == CounselingCancellationStatus.Unconfirmed -> {
                Caption("포털에서 취소 여부를 아직 확인하지 못했습니다.")
                TextButton(enabled = available, onClick = { submitCancellation(verify = true) }) { Text("취소 여부 확인") }
            }
            status == CounselingCancellationStatus.Rejected -> Caption(cancellation?.message.orEmpty())
        }
        cancelError?.let { Caption(it) }
        if (canCancel) TextButton(onClick = { confirmCancel = true }) {
            Text("상담 취소", color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CounselingDetailSummary(record: PortalCounselingRecord, mode: String?) {
    val kind = listOfNotNull(record.advisor_type, mode).joinToString(" · ")
    val facts = listOfNotNull(
        record.counseling_date?.let { "상담일 $it" },
        record.applied_date?.let { "신청일 $it" },
    )
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                Text(record.advisor.ifBlank { "상담자 미표시" }, color = Ink,
                    fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                if (kind.isNotEmpty()) Caption(kind)
            }
            record.status?.let { Tag(it, danger = it == "취소") }
        }
        if (facts.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (fact in facts) Caption(fact)
            }
        }
    }
}

@Composable
private fun CounselingDetailEntry(
    marker: String,
    label: String,
    text: String?,
    empty: String,
    highlighted: Boolean = false,
) {
    val accent = if (highlighted) Blue else Muted
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)).background(if (highlighted) Soft else Background)
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            Text(marker, color = accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.semantics { heading() }.padding(top = 3.dp),
                color = if (highlighted) Blue else Ink, style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold)
            if (text == null) Caption(empty)
            else SelectionContainer {
                Text(text, Modifier.fillMaxWidth(), color = Ink,
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 23.sp))
            }
        }
    }
}
