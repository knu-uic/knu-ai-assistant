package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal enum class SettingsPage(val title: String, val icon: Int) {
    Notifications("알림 설정", 17),
    Interests("공지 알림 설정", 22),
    LmsAlerts("LMS 알림 설정", 12),
    // Older Android saved navigation state can still contain this enum name.
    PersonalAi("개인 AI 계정 관리", 2),
    PersonalAiAccounts("개인 AI 계정 관리", 2),
    Server("서버 연결", 23);

    val parent: SettingsPage? get() = when (this) {
        Interests, LmsAlerts -> Notifications
        else -> null
    }
}

@Composable internal fun SettingsScreen(
    state: AppState, controller: AppController, page: SettingsPage?, navigate: (SettingsPage?) -> Unit,
    serverSettings: () -> Unit, openUrl: (String) -> Unit, allowBack: Boolean,
    phoneNotificationSettings: (() -> Unit)? = null,
    fromRecentNotifications: Boolean = false,
    lmsAlertSettings: LmsAlertSettings? = null,
    lmsBackgroundSettings: LmsBackgroundSettings? = null,
    returnToChat: (() -> Unit)? = null,
) {
    val parentPage = page?.parent
    val back = returnToChat ?: page?.let { { navigate(parentPage) } }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = allowBack && back != null,
        onBackCompleted = { back?.invoke() },
    )

    var showBatteryExemptionDialog by rememberSaveable { mutableStateOf(false) }
    var showBatteryOptimizeDialog by rememberSaveable { mutableStateOf(false) }

    if (lmsBackgroundSettings != null && showBatteryExemptionDialog) {
        AlertDialog(
            onDismissRequest = { showBatteryExemptionDialog = false },
            title = { Text("백그라운드 동기화") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("화면이 꺼진 동안에도 지연 없이 알림을 받으려면 배터리 설정을 '제한 없음'으로 변경해주세요.")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("배터리 →", color = Muted)
                        Tag("제한 없음")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBatteryExemptionDialog = false; lmsBackgroundSettings.open() }) { Text("설정 열기") }
            },
            dismissButton = { TextButton(onClick = { showBatteryExemptionDialog = false }) { Text("취소") } },
        )
    }

    if (lmsBackgroundSettings != null && showBatteryOptimizeDialog) {
        AlertDialog(
            onDismissRequest = { showBatteryOptimizeDialog = false },
            title = { Text("배터리 최적화 설정") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("배터리 사용량을 최적화하려면 설정 화면의 '배터리' 항목에서 '최적화됨'을 선택해주세요.")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("배터리 →", color = Muted)
                        Tag("최적화됨")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBatteryOptimizeDialog = false; lmsBackgroundSettings.open() }) { Text("설정 열기") }
            },
            dismissButton = { TextButton(onClick = { showBatteryOptimizeDialog = false }) { Text("취소") } },
        )
    }

    Column(Modifier.fillMaxSize()) {
        val backDescription = when {
            returnToChat != null -> "AI 채팅으로 돌아가기"
            parentPage == SettingsPage.Notifications -> "알림 설정으로 돌아가기"
            page == SettingsPage.Notifications && fromRecentNotifications -> "최근 알림으로 돌아가기"
            else -> "설정 목록으로 돌아가기"
        }
        val pageTitle = page?.title ?: "설정"
        PageTitle(pageTitle, onBack = back, backDescription = backDescription) {
            if (page != SettingsPage.LmsAlerts) RecentNotificationsButton()
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (page) {
                null -> SettingsMenu(
                    listOf(SettingsPage.Notifications, SettingsPage.PersonalAiAccounts, SettingsPage.Server)
                        .map { entry -> SettingsEntry(entry.title, entry.icon) { navigate(entry) } },
                )
                SettingsPage.Notifications -> NotificationSettingsPage(
                    phoneNotificationSettings = phoneNotificationSettings,
                    lmsAlertSettings = lmsAlertSettings,
                    lmsBackgroundSettings = lmsBackgroundSettings,
                    onRequestBatteryExemption = {
                        if (lmsBackgroundSettings?.requestEnable() != true) {
                            showBatteryExemptionDialog = true
                        }
                    },
                    onRequestBatteryOptimize = {
                        showBatteryOptimizeDialog = true
                    },
                    navigate = navigate,
                )
                SettingsPage.Interests -> InterestSettings(state, controller, phoneNotificationSettings != null)
                SettingsPage.LmsAlerts -> lmsAlertSettings?.let {
                    LmsNotificationSettings(it)
                }
                SettingsPage.PersonalAi, SettingsPage.PersonalAiAccounts -> PersonalAiAccountManagement(state, controller, openUrl)
                SettingsPage.Server -> ServerSettings(state, controller.serverUrl, serverSettings)
            }
        }
    }
}

@Composable private fun NotificationSettingsPage(
    phoneNotificationSettings: (() -> Unit)?,
    lmsAlertSettings: LmsAlertSettings?,
    lmsBackgroundSettings: LmsBackgroundSettings?,
    onRequestBatteryExemption: () -> Unit,
    onRequestBatteryOptimize: () -> Unit,
    navigate: (SettingsPage) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        if (phoneNotificationSettings != null || lmsBackgroundSettings != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("수신 동의 관리", Modifier.padding(start = 12.dp), color = Muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = Color.White,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Column {
                        val isUnrestricted = lmsBackgroundSettings?.unrestricted == true
                        Row(
                            Modifier.fillMaxWidth()
                                .then(
                                    if (lmsBackgroundSettings != null) {
                                        Modifier.toggleable(
                                            value = isUnrestricted,
                                            role = Role.Switch,
                                            onValueChange = { targetOn ->
                                                if (targetOn) onRequestBatteryExemption()
                                                else onRequestBatteryOptimize()
                                            },
                                        )
                                    } else if (phoneNotificationSettings != null) {
                                        Modifier.clickable(role = Role.Button, onClick = phoneNotificationSettings)
                                    } else Modifier
                                )
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(shape = RoundedCornerShape(10.dp), color = Soft, contentColor = Blue) {
                                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                                    PickIcon(17, Modifier.size(19.dp))
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("휴대폰 알림 설정", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                                if (lmsBackgroundSettings != null) {
                                    Caption(
                                        if (isUnrestricted) "백그라운드 제한 없음 · 실시간 알림 수신"
                                        else "백그라운드 최적화됨 · 절전 시 알림이 지연될 수 있음"
                                    )
                                }
                            }
                            if (lmsBackgroundSettings != null) {
                                Switch(
                                    checked = isUnrestricted,
                                    onCheckedChange = null,
                                )
                            } else if (phoneNotificationSettings != null) {
                                CompositionLocalProvider(LocalContentColor provides Muted) {
                                    PickIcon(9, Modifier.size(17.dp).rotate(-90f))
                                }
                            }
                        }

                        if (lmsBackgroundSettings != null && phoneNotificationSettings != null) {
                            HorizontalDivider(
                                Modifier.padding(start = 60.dp, end = 16.dp),
                                color = MaterialTheme.colorScheme.outline,
                            )
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                    .clickable(role = Role.Button, onClick = phoneNotificationSettings)
                                    .padding(start = 60.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "시스템 알림 상세 설정 (소리, 진동, 차단)",
                                    color = Muted,
                                    fontSize = 13.sp,
                                )
                                CompositionLocalProvider(LocalContentColor provides Muted) {
                                    PickIcon(9, Modifier.size(15.dp).rotate(-90f))
                                }
                            }
                        }
                    }
                }
            }
        }
        SettingsSection(
            title = "기능 설정",
            entries = buildList {
                val interests = SettingsPage.Interests
                add(SettingsEntry(interests.title, interests.icon) { navigate(interests) })
                if (lmsAlertSettings != null) {
                    val lms = SettingsPage.LmsAlerts
                    add(SettingsEntry(lms.title, lms.icon) { navigate(lms) })
                }
            },
        )
    }
}

@Composable private fun SettingsSection(title: String, entries: List<SettingsEntry>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.padding(start = 12.dp), color = Muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = Color.White,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column {
                entries.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(
                        Modifier.padding(start = 60.dp, end = 16.dp), color = MaterialTheme.colorScheme.outline,
                    )
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 60.dp)
                            .clickable(role = Role.Button, onClick = entry.open)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(shape = RoundedCornerShape(10.dp), color = Soft, contentColor = Blue) {
                            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                                PickIcon(entry.icon, Modifier.size(19.dp))
                            }
                        }
                        Text(entry.title, modifier = Modifier.weight(1f), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        CompositionLocalProvider(LocalContentColor provides Muted) {
                            PickIcon(9, Modifier.size(17.dp).rotate(-90f))
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun LmsNotificationSettings(settings: LmsAlertSettings) {
    val preferences by settings.preferences.collectAsState()

    LaunchedEffect(Unit) {
        settings.setNotificationsEnabled(true)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        LmsNotificationGroup(
            "과목 활동", listOf(
                LmsAlertType.DueDateChange, LmsAlertType.Assignment, LmsAlertType.File,
                LmsAlertType.Announcement, LmsAlertType.Grade,
                LmsAlertType.Invitation, LmsAlertType.SubmissionComment,
            ),
            preferences.types, editable = true, settings::setEnabled,
        )
        LmsNotificationGroup(
            "대화", listOf(LmsAlertType.ConversationAdded, LmsAlertType.Message, LmsAlertType.ConversationCreated),
            preferences.types, editable = true, settings::setEnabled,
        )
    }
}

@Composable private fun LmsNotificationGroup(
    title: String, items: List<LmsAlertType>, enabled: Set<LmsAlertType>, editable: Boolean,
    onChange: (LmsAlertType, Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.padding(start = 12.dp), color = Muted, fontWeight = FontWeight.SemiBold)
        Surface(
            shape = RoundedCornerShape(18.dp), color = Color.White,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column {
                items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outline)
                    val checked = item in enabled
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .toggleable(checked, enabled = editable, role = Role.Switch, onValueChange = { onChange(item, it) })
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.title, color = Ink, fontWeight = FontWeight.Medium)
                            Text(item.description, color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked, onCheckedChange = null, enabled = editable)
                    }
                }
            }
        }
    }
}

private data class SettingsEntry(val title: String, val icon: Int, val open: () -> Unit)

@Composable private fun SettingsMenu(entries: List<SettingsEntry>) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        shape = RoundedCornerShape(18.dp),
        color = Color.White,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column {
            entries.forEachIndexed { index, entry ->
                if (index > 0) HorizontalDivider(
                    Modifier.padding(start = 60.dp, end = 16.dp), color = MaterialTheme.colorScheme.outline,
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .clickable(role = Role.Button, onClick = entry.open)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(shape = RoundedCornerShape(10.dp), color = Soft, contentColor = Blue) {
                        Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                            PickIcon(entry.icon, Modifier.size(19.dp))
                        }
                    }
                    Text(entry.title, modifier = Modifier.weight(1f), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    CompositionLocalProvider(LocalContentColor provides Muted) {
                        PickIcon(9, Modifier.size(17.dp).rotate(-90f))
                    }
                }
            }
        }
    }
}

@Composable private fun InterestSettings(state: AppState, controller: AppController, showNoticePush: Boolean) {
    val interests = state.interestKeywords
    val filter = state.noticeAlertFilter
    val focus = LocalFocusManager.current
    var showFilters by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    val keyword = cleanInterest(draft)
    val full = interests.size >= MAX_INTERESTS
    val duplicate = keyword.isNotEmpty() && interests.any { it.equals(keyword, ignoreCase = true) }
    fun addKeyword() {
        if (keyword.isEmpty()) controller.setNoticeAlertsWithoutKeywords(true)
        else {
            if (full || duplicate) return
            controller.changeInterests(interests + keyword)
        }
        draft = ""
        focus.clearFocus()
    }
    if (showFilters) {
        NoticeAlertFilterSheet(state, controller, onDismiss = { showFilters = false }) { categories, departments, grades ->
            controller.setNoticeAlertFilters(categories, departments, grades)
            showFilters = false
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PickCard(contentPadding = 16.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(shape = RoundedCornerShape(10.dp), color = Soft, contentColor = Blue) {
                    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) { PickIcon(22, Modifier.size(18.dp)) }
                }
                Text("내 키워드", Modifier.weight(1f), color = Ink, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Tag("${interests.size} / $MAX_INTERESTS")
            }
            LinearProgressIndicator(
                progress = { interests.size.toFloat() / MAX_INTERESTS },
                modifier = Modifier.fillMaxWidth().height(4.dp),
                trackColor = Soft,
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
            if (showNoticePush) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("공지 푸시 알림", Modifier.weight(1f), color = Ink, fontWeight = FontWeight.SemiBold)
                    Switch(state.noticeAlertsEnabled, controller::setNoticeAlertsEnabled,
                        enabled = controller.noticeAlertsAvailable,
                        modifier = Modifier.semantics { contentDescription = "공지 푸시 알림" })
                }
                if (!controller.noticeAlertsAvailable) Caption("Firebase 연결이 필요해요.")
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(draft, { draft = it.take(MAX_KEYWORD_LENGTH) }, Modifier.weight(1f),
                    label = { Text("키워드 직접 입력") }, singleLine = true, enabled = !full,
                    shape = RoundedCornerShape(12.dp), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addKeyword() }))
                val customized = filter.departments != null || filter.grades != null || state.noticeAlertCategories.isNotEmpty()
                FilledTonalIconButton(
                    onClick = { focus.clearFocus(); showFilters = true },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "공지 알림 필터" },
                    shape = RoundedCornerShape(12.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(contentColor = if (customized) Blue else Muted),
                ) { PickIcon(14, Modifier.size(19.dp)) }
                Button(
                    onClick = ::addKeyword,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 13.dp),
                ) {
                    PickIcon(8, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("추가")
                }
            }
            if (full) Caption("최대 ${MAX_INTERESTS}개에 도달했어요. 키워드를 지우면 새로 추가할 수 있어요.")
            else if (duplicate) Caption("이미 등록한 키워드예요.")
            if (filter.without_keywords) {
                InputChip(
                    selected = true,
                    onClick = { controller.setNoticeAlertsWithoutKeywords(false) },
                    label = { Text("키워드 없이 받기") },
                    trailingIcon = { PickIcon(6, Modifier.size(14.dp)) },
                    modifier = Modifier.semantics { contentDescription = "키워드 없이 받기 해제" },
                )
            }
            if (interests.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                interests.forEach { word ->
                    InputChip(
                        selected = true,
                        onClick = { controller.changeInterests(interests - word) },
                        modifier = Modifier.widthIn(max = 270.dp).semantics { contentDescription = "$word 삭제" },
                        shape = RoundedCornerShape(12.dp),
                        label = { Text(word, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { PickIcon(6, Modifier.size(14.dp)) },
                        colors = InputChipDefaults.inputChipColors(
                            selectedContainerColor = Soft, selectedLabelColor = Blue, selectedTrailingIconColor = Blue,
                        ),
                    )
                }
            }
            Text("추천 키워드", color = Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                interestPresets.forEach { preset ->
                    val selected = preset in interests
                    FilterChip(
                        selected = selected,
                        onClick = { controller.changeInterests(if (selected) interests - preset else interests + preset) },
                        enabled = selected || !full,
                        shape = RoundedCornerShape(12.dp),
                        label = { Text(preset, fontSize = 13.sp) },
                        leadingIcon = if (selected) { { PickIcon(19, Modifier.size(14.dp)) } } else null,
                    )
                }
            }
            state.interestSyncMessage?.let { Caption(it) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun NoticeAlertFilterSheet(
    state: AppState, controller: AppController, onDismiss: () -> Unit,
    onApply: (List<String>, List<String>?, List<Int>?) -> Unit,
) {
    var categories by remember { mutableStateOf(state.noticeAlertCategories) }
    var departments by remember { mutableStateOf(state.noticeAlertFilter.departments) }
    var grades by remember { mutableStateOf(state.noticeAlertFilter.grades) }
    var departmentLoadFailed by remember { mutableStateOf(false) }
    var departmentLoadAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(controller, state.knuServerConnected, departmentLoadAttempt) {
        departmentLoadFailed = false
        try {
            controller.refreshNoticeFilterOptions()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            departmentLoadFailed = true
        }
    }
    val major = state.profile?.major?.trim()?.takeIf(String::isNotEmpty)
    val year = state.profile?.year?.takeIf { it > 0 }
    val categoryCards = categories.takeUnless { it.size == noticeAlertCategories.size }.orEmpty()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("공지 알림 필터", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("알림 대상", color = Ink, fontWeight = FontWeight.SemiBold)
            NoticeAlertDepartmentCards(major, departments, state.noticeOptions.departments) { departments = it }
            if (departmentLoadFailed && state.noticeOptions.departments.isEmpty()) {
                TextButton(onClick = { departmentLoadAttempt++ }) { Text("학과 목록 다시 불러오기") }
            }
            AlertAudienceChips("학년", year, grades, (1..4).map { it to "${it}학년" }) { grades = it }
            Text("카테고리", color = Ink, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                FilterChip(categoryCards.isEmpty(), { categories = noticeAlertCategories }, label = { Text("전체") })
                noticeAlertCategories.forEach { category ->
                    FilterChip(category in categoryCards, {
                        categories = if (category in categoryCards) categoryCards - category else categoryCards + category
                    }, label = { Text(category) })
                }
            }
            Button(onClick = { onApply(categories, departments, grades) }, modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp)) { Text("필터 적용") }
        }
    }
}

@Composable private fun NoticeAlertDepartmentCards(
    ownDepartment: String?, selection: List<String>?, options: List<String>,
    onChange: (List<String>?) -> Unit,
) {
    val ownSelection = listOfNotNull(ownDepartment)
    val selected = selection ?: ownSelection
    val departments = remember(ownDepartment, selection, options) {
        (ownSelection + selected.sorted() + options.sorted()).distinct()
    }
    val listState = rememberLazyListState()
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var searchResult by rememberSaveable { mutableIntStateOf(0) }
    var searchAttempt by remember { mutableIntStateOf(0) }
    val focus = LocalFocusManager.current
    fun searchKey(value: String) = value.filterNot(Char::isWhitespace).lowercase()
    val term = searchKey(query)
    val matches = remember(term, departments) {
        if (term.isEmpty()) emptyList() else {
            departments.sorted().filter { searchKey(it).contains(term) }.sortedBy {
                val name = searchKey(it)
                when {
                    name == term -> 0
                    name.startsWith(term) -> 1
                    else -> 2
                }
            }
        }
    }
    val resultIndex = searchResult.coerceAtMost(matches.lastIndex)
    val match = matches.getOrNull(resultIndex)
    val cardIndex = if (match == null) 0 else departments.indexOf(match) + 1
    LaunchedEffect(term, cardIndex, searchAttempt) {
        if (cardIndex > 0) {
            delay(150)
            listState.animateScrollToItem(cardIndex)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption("학과")
            FilterChip(
                selected = searchOpen,
                onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) {
                        query = ""
                        searchResult = 0
                        listState.requestScrollToItem(0)
                    }
                },
                label = { Text("검색", fontSize = 12.sp) },
                leadingIcon = { PickIcon(13, Modifier.size(14.dp)) },
                modifier = Modifier.semantics { contentDescription = "학과 검색" },
            )
        }
        if (searchOpen) {
            val focusRequester = remember { FocusRequester() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it; searchResult = 0 }, singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester),
                    placeholder = { Text("학과 이름", fontSize = 13.sp) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { searchAttempt++; focus.clearFocus() }),
                )
                if (matches.size > 1) {
                    IconButton(
                        onClick = { searchResult = resultIndex - 1; focus.clearFocus() },
                        enabled = resultIndex > 0,
                        modifier = Modifier.size(40.dp).semantics { contentDescription = "이전 검색 결과" },
                    ) { PickIcon(9, Modifier.size(18.dp).rotate(90f)) }
                    Text("${resultIndex + 1}/${matches.size}", color = Muted, fontSize = 12.sp)
                    IconButton(
                        onClick = { searchResult = resultIndex + 1; focus.clearFocus() },
                        enabled = resultIndex < matches.lastIndex,
                        modifier = Modifier.size(40.dp).semantics { contentDescription = "다음 검색 결과" },
                    ) { PickIcon(9, Modifier.size(18.dp).rotate(-90f)) }
                }
            }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            if (term.isNotEmpty() && match == null) Caption("일치하는 학과가 없습니다.")
        }
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            state = listState,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            item {
                FilterChip(selection?.isEmpty() == true, {
                    query = ""
                    searchResult = 0
                    listState.requestScrollToItem(0)
                    onChange(emptyList())
                }, label = { Text("전체") })
            }
            items(departments, key = { it }) { name ->
                val checked = name in selected
                FilterChip(
                    selected = checked,
                    onClick = {
                        val updated = if (checked) selected - name else selected + name
                        if (match == null) listState.requestScrollToItem(0)
                        onChange(updated.takeUnless { it == ownSelection })
                    },
                    label = { Text(name, maxLines = 1) },
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true, selected = checked,
                        borderColor = if (match == name) Blue else MaterialTheme.colorScheme.outline,
                        selectedBorderColor = if (match == name) Blue else Color.Transparent,
                        selectedBorderWidth = if (match == name) 1.dp else 0.dp,
                    ),
                )
            }
        }
    }
}

@Composable private fun <T : Any> AlertAudienceChips(
    label: String, ownValue: T?, selection: List<T>?, options: List<Pair<T, String>>,
    onChange: (List<T>?) -> Unit,
) {
    Caption(label)
    val ownSelection = listOfNotNull(ownValue)
    val selectedValues = selection ?: ownSelection
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        FilterChip(selection?.isEmpty() == true, { onChange(emptyList()) }, label = { Text("전체") })
        options.forEach { (value, text) ->
            val selected = value in selectedValues
            FilterChip(selected, {
                val updated = if (selected) selectedValues - value else selectedValues + value
                onChange(updated.takeUnless { it == ownSelection })
            }, label = { Text(text) })
        }
    }
}

private val personalAiProviders = listOf("openai-codex" to "Codex", "openai" to "OpenAI", "google" to "Gemini")

@Composable private fun PersonalAiAccountManagement(state: AppState, controller: AppController, openUrl: (String) -> Unit) {
    var addingApiProvider by remember { mutableStateOf<Pair<String, String>?>(null) }
    var removing by remember { mutableStateOf<LlmAccount?>(null) }
    val enabled = state.knuServerConnected && !state.busy
    val accountsByProvider = state.accounts.groupBy { it.provider }
    val names = remember(state.accounts) { personalAiAccountNames(state.accounts) }
    removing?.let { account -> AlertDialog(onDismissRequest = { removing = null }, title = { Text("개인 AI 계정 연결 해제") },
        text = { Text("${names[account.id] ?: account.label} 연결을 서버에서 삭제할까요? 다시 사용하려면 재연결해야 합니다.") },
        confirmButton = { TextButton(onClick = { controller.removeAccount(account); removing = null }, enabled = enabled) {
            Text("연결 해제")
        } },
        dismissButton = { TextButton(onClick = { removing = null }) { Text("취소") } }) }
    addingApiProvider?.let { (provider, label) ->
        ApiAccountDialog(label, enabled, close = { addingApiProvider = null }) { apiKey ->
            controller.addKey(provider, apiKey)
            addingApiProvider = null
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!state.knuServerConnected) item { KnuDisconnectedLabel() }
        personalAiProviders.forEach { entry ->
            val (provider, label) = entry
            val codex = provider == "openai-codex"
            val login = state.codexLogin.takeIf { codex }
            item(key = "provider:$provider") {
                Row(Modifier.fillMaxWidth().padding(start = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), color = Ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    OutlinedButton(onClick = {
                        if (codex) controller.startCodex() else addingApiProvider = entry
                    }, enabled = enabled && login == null,
                        modifier = Modifier.semantics { contentDescription = "$label 계정 추가" },
                        border = BorderStroke(1.dp, Soft), contentPadding = PaddingValues(horizontal = 11.dp)) {
                        PickIcon(8, Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("계정 추가", fontSize = 12.sp)
                    }
                }
            }
            if (login != null) item(key = "codex-auth") {
                PickCard(contentPadding = 12.dp) {
                    Text(login.user_code, color = Blue, fontWeight = FontWeight.Bold, fontSize = 24.sp)
                    Button(onClick = { openUrl(login.verification_url) }, enabled = enabled) { Text("브라우저에서 인증하기") }
                    Caption("인증 완료를 기다리고 있습니다.")
                    TextButton(onClick = controller::cancelCodex) { Text("인증 대기 취소") }
                }
            }
            items(accountsByProvider[provider].orEmpty(), key = { it.id }) { account ->
                AiAccountCard(names.getValue(account.id), account.active, enabled, onRemove = { removing = account })
            }
        }
    }
}

@Composable private fun AiAccountCard(name: String, active: Boolean, enabled: Boolean, onRemove: () -> Unit) {
    PickCard(contentPadding = 12.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(name, Modifier.weight(1f), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (active) ActiveAiAccountIcon()
            IconButton(onClick = onRemove, enabled = enabled,
                modifier = Modifier.size(44.dp).semantics { contentDescription = "$name 연결 해제" },
                colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                PickIcon(UnlinkIcon, Modifier.size(20.dp))
            }
        }
    }
}

@Composable private fun ActiveAiAccountIcon() {
    Box(Modifier.size(23.dp).background(Soft, CircleShape).semantics { contentDescription = "사용 중" },
        contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalContentColor provides Blue) { PickIcon(19, Modifier.size(17.dp)) }
    }
}

@Composable private fun ApiAccountDialog(label: String, enabled: Boolean, close: () -> Unit, connect: (String) -> Unit) {
    var apiKey by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = close, title = { Text("$label 계정 추가") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(apiKey, { apiKey = it }, modifier = Modifier.fillMaxWidth(), label = { Text("개인 API 키") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = enabled)
                Caption("API 키는 서버에 저장됩니다.")
            }
        },
        confirmButton = { TextButton(onClick = { connect(apiKey) }, enabled = enabled && apiKey.trim().length in 20..500) {
            Text("계정 연결")
        } },
        dismissButton = { TextButton(onClick = close) { Text("취소") } })
}

@Composable private fun ServerSettings(state: AppState, serverUrl: String, editAddress: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        PickCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("서버 주소", fontWeight = FontWeight.SemiBold, color = Ink)
                Tag(if (state.knuServerConnected) "연결됨" else "연결 대기 중")
            }
            Caption(serverUrl)
            OutlinedButton(onClick = editAddress, enabled = !state.busy) { Text("서버 주소 변경") }
        }
    }
}
