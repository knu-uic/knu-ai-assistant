package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.datetime.YearMonth
import kr.ac.kongju.knupick.data.TimetableTerm
import kotlin.math.abs

@Composable
internal fun CalendarPeriodHeading(
    label: String,
    openPicker: (() -> Unit)?,
    previousMonth: (() -> Unit)? = null,
    nextMonth: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).padding(start = 4.dp)) {
            TextButton(
                onClick = { openPicker?.invoke() },
                enabled = openPicker != null,
                modifier = Modifier.semantics { heading() },
                contentPadding = PaddingValues(start = 10.dp, end = 8.dp),
            ) {
                Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (openPicker != null) {
                    Spacer(Modifier.width(6.dp))
                    PickIcon(9, Modifier.size(16.dp))
                }
            }
        }
        if (previousMonth != null && nextMonth != null) {
            IconButton(onClick = previousMonth, modifier = Modifier.semantics { contentDescription = "이전 달" }) {
                PickIcon(9, Modifier.size(18.dp).rotate(90f))
            }
            IconButton(onClick = nextMonth, modifier = Modifier.semantics { contentDescription = "다음 달" }) {
                PickIcon(9, Modifier.size(18.dp).rotate(-90f))
            }
        }
    }
}

@Composable
internal fun CalendarMonthPicker(current: YearMonth, dismiss: () -> Unit, select: (YearMonth) -> Unit) {
    val firstYear = minOf(1, current.year)
    val lastYear = maxOf(9999, current.year)
    val years = rememberLazyListState(current.year - firstYear)
    val months = rememberLazyListState(current.month.ordinal)
    TwoWheelPicker(
        "년월 이동", years, months, lastYear - firstYear + 1, 12,
        yearLabel = { "${firstYear + it}년" }, periodLabel = { "${it + 1}월" },
        dismiss = dismiss,
        select = { year, month -> select(YearMonth(firstYear + year, month + 1)) },
    )
}

@Composable
internal fun TimetableTermPicker(current: TimetableTerm, dismiss: () -> Unit, select: (TimetableTerm) -> Unit) {
    val firstYear = 1000
    val lastYear = 9999
    val years = rememberLazyListState(current.year - firstYear)
    val options = TimetableTerm.semesterOrder
    val semesters = rememberLazyListState(options.indexOf(current.semester))
    TwoWheelPicker(
        "년학기 이동", years, semesters, lastYear - firstYear + 1, options.size,
        yearLabel = { "${firstYear + it}년" }, periodLabel = { TimetableTerm.semesterLabel(options[it]) },
        dismiss = dismiss,
        select = { year, semester -> select(TimetableTerm(firstYear + year, options[semester])) },
    )
}

@Composable
private fun TwoWheelPicker(
    title: String,
    years: LazyListState,
    periods: LazyListState,
    yearCount: Int,
    periodCount: Int,
    yearLabel: (Int) -> String,
    periodLabel: (Int) -> String,
    dismiss: () -> Unit,
    select: (Int, Int) -> Unit,
) {
    val yearIndex by remember(years) { derivedStateOf { years.centeredItemIndex() } }
    val periodIndex by remember(periods) { derivedStateOf { periods.centeredItemIndex() } }
    val rowHeight = with(LocalDensity.current) { maxOf(40.dp, 20.sp.toDp() + 12.dp) }

    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Surface(
                shape = RoundedCornerShape(14.dp), color = Background,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(rowHeight)
                            .background(Soft, RoundedCornerShape(9.dp)),
                    )
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        PickerWheel(years, yearIndex, yearCount, rowHeight, Modifier.weight(1f), yearLabel)
                        PickerWheel(periods, periodIndex, periodCount, rowHeight, Modifier.weight(.8f), periodLabel)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { select(yearIndex, periodIndex) },
                enabled = !years.isScrollInProgress && !periods.isScrollInProgress,
            ) { Text("이동") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } },
    )
}

@Composable
private fun PickerWheel(
    state: LazyListState,
    selectedIndex: Int,
    count: Int,
    rowHeight: Dp,
    modifier: Modifier,
    label: (Int) -> String,
) {
    val scope = rememberCoroutineScope()
    LazyColumn(
        modifier.height(rowHeight * 5).selectableGroup(),
        state = state,
        contentPadding = PaddingValues(vertical = rowHeight * 2),
        flingBehavior = rememberSnapFlingBehavior(state, SnapPosition.Center),
    ) {
        items(count) { index ->
            val selected = index == selectedIndex
            Box(
                Modifier.fillMaxWidth().height(rowHeight)
                    .selectable(selected, role = Role.RadioButton, onClick = {
                        scope.launch { state.animateScrollToItem(index) }
                    }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(index),
                    color = if (selected) Blue else Muted,
                    fontSize = if (selected) 18.sp else 14.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                )
            }
        }
    }
}

private fun LazyListState.centeredItemIndex(): Int {
    val layout = layoutInfo
    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
    return layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - center) }?.index ?: firstVisibleItemIndex
}
