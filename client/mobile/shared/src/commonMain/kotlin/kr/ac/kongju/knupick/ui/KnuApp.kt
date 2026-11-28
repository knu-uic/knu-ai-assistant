package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import kotlin.math.abs
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import org.jetbrains.compose.resources.decodeToImageBitmap

internal val Blue = Color(0xFF15539C)
internal val Ink = Color(0xFF14253F)
internal val Muted = Color(0xFF65748B)
internal val Soft = Color(0xFFE8F1FB)
internal val Background = Color(0xFFF4F7FB)
private val LocalOpenMenu = staticCompositionLocalOf<(() -> Unit)?> { null }
private val LocalOpenRecentNotifications = staticCompositionLocalOf<(() -> Unit)?> { null }
private val LocalHasUnreadNotifications = compositionLocalOf { false }
private val scheme = lightColorScheme(primary = Blue, onPrimary = Color.White,
    primaryContainer = Soft, onPrimaryContainer = Blue, background = Background,
    secondary = Blue, onSecondary = Color.White, secondaryContainer = Soft, onSecondaryContainer = Blue,
    surface = Color.White, onSurface = Ink, onBackground = Ink,
    outline = Color(0xFFE2E8F1), error = Color(0xFFD23B4A))

private enum class AppPage(val label: String, val icon: Int) {
    Home("홈", 0),
    Notices("공지", 1),
    UniversityLife("대학생활", 10),
    Timetable("시간표", 3),
    Lms("강의", 12),
    Grades("성적", 25),
    Credits("취득학점", 26),
    Counseling("상담", CounselingIcon),
    Settings("설정", 11),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KnuApp(controller: AppController, openUrl: (String) -> Unit, notificationSettings: (() -> Unit)? = null,
    lmsPage: ((LmsPageRequest) -> Unit)? = null,
    lmsPlayer: (@Composable (LmsPageRequest, Modifier, () -> Unit) -> Unit)? = null,
    portalBoardActions: PortalBoardActions? = null,
    recentNotificationHistory: RecentNotificationHistory? = null,
    lmsAlertSettings: LmsAlertSettings? = null,
    lmsBackgroundSettings: LmsBackgroundSettings? = null,
    schoolPortalConnection: SchoolPortalConnection? = null) {
    val state by controller.state.collectAsState()
    val recentNotifications = recentNotificationHistory?.entries?.collectAsState()?.value
    var page by rememberSaveable(state.authenticated) { mutableStateOf(AppPage.Home) }
    var settingsPage by rememberSaveable(state.authenticated) { mutableStateOf<SettingsPage?>(null) }
    var showChatAccountManagement by rememberSaveable(state.authenticated) { mutableStateOf(false) }
    val displayedPage = if (showChatAccountManagement) AppPage.Settings else page
    var recentSettingsPage by rememberSaveable(state.authenticated) { mutableStateOf<SettingsPage?>(null) }
    var serverDialog by remember { mutableStateOf(false) }
    var showRecentNotifications by rememberSaveable(state.authenticated) { mutableStateOf(false) }
    var loggingOut by remember(state.authenticated) { mutableStateOf(false) }
    var schoolReconnectDismissed by remember(state.schoolReconnectKind) { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val chatDrawer = key(state.authenticated) { rememberAiChatPanelState() }
    LaunchedEffect(state.authenticated, state.requestedScreen) {
        if (state.authenticated && state.requestedScreen != null) {
            page = when (state.requestedScreen) {
                "notices" -> AppPage.Notices
                "lms" -> AppPage.Lms
                else -> return@LaunchedEffect
            }
            showChatAccountManagement = false
            showRecentNotifications = false
            recentSettingsPage = null
            chatDrawer.close(); drawer.close(); controller.consumeScreenRequest()
        }
    }
    val uiScope = rememberCoroutineScope()
    fun openChat() { uiScope.launch { drawer.close(); chatDrawer.open() } }
    fun closeChat() { uiScope.launch { chatDrawer.close() } }
    LaunchedEffect(chatDrawer.isOpen, state.authenticated) {
        controller.setChatVisible(state.authenticated && chatDrawer.isOpen)
    }
    val homeVisible = state.authenticated && state.knuServerConnected && displayedPage == AppPage.Home &&
        !chatDrawer.isOpen && drawer.currentValue == DrawerValue.Closed && !showRecentNotifications
    LaunchedEffect(homeVisible) { controller.setHomeVisible(homeVisible) }
    DisposableEffect(controller) {
        onDispose {
            controller.setChatVisible(false)
            controller.setHomeVisible(false)
        }
    }
    MaterialTheme(colorScheme = scheme, shapes = Shapes(medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(24.dp))) {
        if (serverDialog) ServerDialog(controller) { serverDialog = false }
        val studentId = state.profile?.student_id
        if (state.authenticated && studentId != null && state.schoolReconnectKind != null && !schoolReconnectDismissed) {
            SchoolReconnectDialog(studentId, state.academicSyncIssue, dismiss = { schoolReconnectDismissed = true }) { id, password ->
                schoolReconnectDismissed = true
                controller.reconnectSchoolPortal(id, password)
            }
        }
        if (state.authenticated && showRecentNotifications && recentNotifications != null) {
            val settings = recentSettingsPage
            RecentNotificationsDialog(
                recentNotifications,
                back = {
                    if (settings == null) showRecentNotifications = false
                    else recentSettingsPage = settings.parent
                },
                openNotificationSettings = { recentSettingsPage = SettingsPage.Notifications },
                settings = if (settings == null) null else {
                    {
                        SettingsScreen(
                            state, controller, settings, navigate = { recentSettingsPage = it },
                            serverSettings = { serverDialog = true }, openUrl = openUrl, allowBack = false,
                            phoneNotificationSettings = notificationSettings, fromRecentNotifications = true,
                            lmsAlertSettings = lmsAlertSettings,
                            lmsBackgroundSettings = lmsBackgroundSettings,
                        )
                    }
                },
                dismiss = recentNotificationHistory::dismiss, clear = recentNotificationHistory::clear,
            ) { notification ->
                recentNotificationHistory.markRead(notification.key)
                showRecentNotifications = false
                when {
                    notification.noticeId != null -> controller.openPushedNotice(notification.noticeId)
                    notification.portalTarget != null -> controller.openPortalPost(notification.portalTarget)
                    notification.lmsInbox -> openUrl(SCHOOL_LMS_INBOX_URL)
                    notification.lmsUrl != null -> openUrl(notification.lmsUrl)
                    else -> controller.openLms(notification.lmsTarget)
                }
            }
        }
        if (state.authenticated && loggingOut) AlertDialog(
            onDismissRequest = { loggingOut = false },
            title = { Text("로그아웃") },
            text = { Text("이 기기에서 로그아웃할까요? 휴대폰의 학사정보와 포털 로그인 상태를 지웁니다. 서버에 저장된 대화 기록은 유지됩니다.") },
            confirmButton = { TextButton(onClick = { loggingOut = false; controller.logout() }) { Text("로그아웃") } },
            dismissButton = { TextButton(onClick = { loggingOut = false }) { Text("취소") } },
        )
        if (!state.authenticated) {
            LoginScreen(state, controller, { serverDialog = true })
        } else {
            ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = !chatDrawer.isOpen,
                scrimColor = Color.Black.copy(alpha = .25f), drawerContent = {
                    ModalDrawerSheet(drawerState = drawer, modifier = Modifier.width(288.dp), drawerContainerColor = Color.White) {
                        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            BrandMark(36)
                            Text("KNU PICK", modifier = Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, color = Blue)
                            IconButton(onClick = { uiScope.launch { drawer.close() } }, modifier = Modifier.semantics { contentDescription = "메뉴 닫기" }) { PickIcon(6) }
                        }
                        Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) { Caption("공주대학교 학생 어시스턴트") }
                        Spacer(Modifier.height(22.dp))
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            AppPage.entries.filter { it != AppPage.Settings }.forEach { destination ->
                                NavigationDrawerItem(
                                    selected = displayedPage == destination,
                                    onClick = { showChatAccountManagement = false; page = destination; uiScope.launch { drawer.close() } },
                                    icon = { PickIcon(destination.icon) },
                                    label = { Text(destination.label) },
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                                    colors = NavigationDrawerItemDefaults.colors(selectedContainerColor = Soft,
                                        selectedIconColor = Blue, selectedTextColor = Blue),
                                )
                            }
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = scheme.outline)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            DrawerStudentInfo(state.profile, Modifier.weight(1f).padding(start = 4.dp))
                            IconButton(
                                onClick = { loggingOut = true; uiScope.launch { drawer.close() } },
                                modifier = Modifier.semantics { contentDescription = "로그아웃" },
                                colors = IconButtonDefaults.iconButtonColors(contentColor = Muted),
                            ) {
                                PickIcon(21)
                            }
                            IconButton(
                                onClick = {
                                    showChatAccountManagement = false
                                    settingsPage = null
                                    page = AppPage.Settings
                                    uiScope.launch { drawer.close() }
                                },
                                colors = IconButtonDefaults.iconButtonColors(contentColor = if (displayedPage == AppPage.Settings) Blue else Muted),
                                modifier = Modifier
                                    .then(if (displayedPage == AppPage.Settings) Modifier.background(Soft, RoundedCornerShape(12.dp)) else Modifier)
                                    .semantics { contentDescription = AppPage.Settings.label }
                            ) {
                                PickIcon(AppPage.Settings.icon)
                            }
                        }
                    }
                }) {
                CompositionLocalProvider(
                    LocalOpenMenu provides { uiScope.launch { chatDrawer.close(); drawer.open() } },
                    LocalOpenRecentNotifications provides if (recentNotifications == null) null else {
                        { showRecentNotifications = true }
                    },
                    LocalHasUnreadNotifications provides recentNotifications.orEmpty().any { !it.isRead },
                    LocalOpenSchoolReconnect provides { schoolReconnectDismissed = false },
                    LocalSchoolPortalConnection provides schoolPortalConnection,
                ) {
                    Scaffold(containerColor = Background, contentWindowInsets = WindowInsets.safeDrawing) { padding ->
                        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                            Column(Modifier.fillMaxSize()) {
                                Box(Modifier.fillMaxWidth().height(3.dp)) {
                                    if (state.busy && state.chatOutput == null && !chatDrawer.isOpen) {
                                        LinearProgressIndicator(Modifier.fillMaxWidth())
                                    }
                                }
                                Feedback(state, controller::dismissMessage)
                                AiChatPanel(chatDrawer, gesturesEnabled = !drawer.isOpen && !showChatAccountManagement,
                                    chat = {
                                        ChatScreen(state, controller,
                                            settings = {
                                                showChatAccountManagement = true
                                                closeChat()
                                            }, openUrl = openUrl,
                                            visible = chatDrawer.isOpen, close = ::closeChat)
                                    }) {
                                    when (displayedPage) {
                                        AppPage.Notices -> NoticeScreen(state, controller, openUrl)
                                        AppPage.UniversityLife -> UniversityLifeScreen(state, controller, openUrl)
                                        AppPage.Timetable -> TimetableScreen(state) { controller.refreshAcademic(PortalAcademicSection.Timetable) }
                                        AppPage.Lms -> LmsScreen(state, controller, openUrl, lmsPage, lmsPlayer,
                                            allowBack = !chatDrawer.isOpen && drawer.currentValue == DrawerValue.Closed,
                                            portalBoardActions = portalBoardActions)
                                        AppPage.Grades -> AcademicGradeScreen(state) { controller.refreshAcademic(PortalAcademicSection.Grades) }
                                        AppPage.Credits -> AcademicCreditScreen(state) { controller.refreshAcademic(PortalAcademicSection.Credits) }
                                        AppPage.Counseling -> key(controller.serverUrl, state.profile?.student_id) {
                                            CounselingScreen(
                                                if (controller.counselingOnDevice) state.profile?.student_id?.isNotBlank() == true
                                                else state.knuServerConnected,
                                                controller,
                                                allowBack = !chatDrawer.isOpen && drawer.currentValue == DrawerValue.Closed,
                                            )
                                        }
                                        AppPage.Settings -> SettingsScreen(
                                            state, controller, if (showChatAccountManagement) SettingsPage.PersonalAiAccounts else settingsPage,
                                            navigate = { settingsPage = it },
                                            serverSettings = { serverDialog = true }, openUrl = openUrl,
                                            allowBack = !chatDrawer.isOpen && drawer.currentValue == DrawerValue.Closed,
                                            returnToChat = if (showChatAccountManagement) ({
                                                showChatAccountManagement = false
                                                openChat()
                                            }) else null,
                                            phoneNotificationSettings = notificationSettings,
                                            lmsAlertSettings = lmsAlertSettings,
                                            lmsBackgroundSettings = lmsBackgroundSettings,
                                        )
                                        AppPage.Home -> HomeScreen(
                                            state, controller, { page = AppPage.Notices }, ::openChat, openUrl, lmsPage,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DrawerStudentInfo(profile: Profile?, modifier: Modifier = Modifier) {
    val department = listOfNotNull(
        profile?.major?.takeIf { it.isNotBlank() },
        profile?.year?.let { "${it}학년" },
    ).joinToString(" · ")
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BrandMark(34)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    profile?.name?.takeIf { it.isNotBlank() } ?: "학생",
                    modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
                    color = Ink,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                profile?.student_id?.takeIf { it.isNotBlank() }?.let { studentId ->
                    Text(studentId, Modifier.alignByBaseline(), color = Muted, fontSize = 11.sp,
                        lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (department.isNotEmpty()) Text(department, color = Muted, fontSize = 11.sp,
                lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable internal fun BrandMark(size: Int = 48) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size / 3).dp)).background(Blue), contentAlignment = Alignment.Center) {
        Text("K", color = Color.White, fontSize = (size * .58).sp, fontWeight = FontWeight.Black)
    }
}

@Composable internal fun MenuButton() {
    val open = LocalOpenMenu.current ?: return
    IconButton(onClick = open, modifier = Modifier.semantics { contentDescription = "메뉴 열기" }) { PickIcon(5) }
}

internal fun pageIconFor(title: String): Int? = when (title) {
    "공지" -> 1
    "대학생활" -> 10
    "시간표" -> 3
    "강의" -> 12
    "성적" -> 25
    "취득학점" -> 26
    "상담" -> CounselingIcon
    "설정" -> 11
    else -> null
}

@Composable internal fun PageTitle(
    title: String,
    subtitle: String = "",
    showMenu: Boolean = true,
    syncState: AppState? = null,
    icon: Int? = null,
    onBack: (() -> Unit)? = null,
    backDescription: String = "설정 목록으로 돌아가기",
    refreshStage: String? = null,
    schoolSyncKind: String? = null,
    actions: @Composable (RowScope.() -> Unit)? = null,
) {
    val resolvedIcon = icon ?: pageIconFor(title).takeIf { onBack == null }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = if (showMenu) 8.dp else 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = backDescription }) {
                    PickIcon(24)
                }
            } else if (showMenu) {
                MenuButton()
            }
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (resolvedIcon != null) {
                    PickIcon(resolvedIcon, Modifier.size(24.dp))
                }
                Text(
                    title,
                    modifier = Modifier.weight(1f, fill = false),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (syncState != null) SchoolSyncIndicator(syncState, showLed = false,
                    refreshStage = refreshStage, schoolSyncKind = schoolSyncKind)
            }
            actions?.invoke(this)
        }
        if (subtitle.isNotBlank()) {
            Text(
                subtitle,
                fontSize = 13.sp,
                color = Muted,
                lineHeight = 19.sp,
                modifier = Modifier.padding(horizontal = 20.dp)
            )
        }
    }
}

@Composable internal fun RecentNotificationsButton() {
    LocalOpenRecentNotifications.current?.let { open ->
        val unread = LocalHasUnreadNotifications.current
        IconButton(onClick = open, modifier = Modifier.semantics {
            contentDescription = "최근 알림"
            if (unread) stateDescription = "읽지 않은 알림 있음"
        }) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                PickIcon(17, Modifier.size(20.dp))
                if (unread) Box(Modifier.align(Alignment.TopEnd).size(7.dp)
                    .background(MaterialTheme.colorScheme.error, CircleShape))
            }
        }
    }
}

@Composable internal fun PickCard(
    modifier: Modifier = Modifier,
    contentPadding: Dp = 18.dp,
    horizontalPadding: Dp = contentPadding,
    containerColor: Color = Color.White,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, Color(0xFFEEF2F7)), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(horizontal = horizontalPadding, vertical = contentPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable internal fun Caption(text: String) { Text(text, fontSize = 12.sp, color = Muted, lineHeight = 19.sp) }
@Composable internal fun Tag(text: String, danger: Boolean = false) {
    Text(text, color = if (danger) MaterialTheme.colorScheme.error else Blue, fontSize = 11.sp,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (danger) Color(0xFFFDECEE) else Soft).padding(horizontal = 9.dp, vertical = 5.dp))
}

@Composable private fun Feedback(state: AppState, dismiss: () -> Unit) {
    val text = state.error ?: state.message ?: return
    Row(Modifier.fillMaxWidth().background(if (state.error != null) Color(0xFFFDECEE) else Soft).padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(text, modifier = Modifier.weight(1f), fontSize = 12.sp, maxLines = 4, overflow = TextOverflow.Ellipsis,
            color = if (state.error != null) MaterialTheme.colorScheme.error else Blue)
        TextButton(onClick = dismiss) { Text("닫기") }
    }
}

@Composable private fun LoginScreen(state: AppState, controller: AppController, serverSettings: () -> Unit) {
    var studentId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(Background).safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(26.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Spacer(Modifier.height(28.dp))
        BrandMark(64)
        Text("학교 생활에 필요한 정보,\nKNU PICK 하나로.", fontSize = 30.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold)
        Caption("내 학과 공지부터 시간표와 과제까지.\n공주대학교 포털 계정으로 시작하세요.")
        PickCard {
            Text("포털 로그인", fontWeight = FontWeight.Bold, fontSize = 20.sp)
            OutlinedTextField(studentId, { studentId = it }, label = { Text("학번") }, singleLine = true,
                enabled = !state.busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("포털 비밀번호") }, singleLine = true,
                enabled = !state.busy, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
            Caption("웹과 앱에서 학교 자료를 자동으로 조회할 수 있도록 비밀번호를 학번별로 암호화해 서버에 일정 기간 보관합니다.")
            if (controller.devicePortalAvailable) Caption("이 기기의 학사정보 동기화를 위한 인증 정보도 기기에 암호화해 저장합니다.")
            Button(onClick = { controller.login(studentId, password); password = "" },
                enabled = !state.busy && controller.serverUrl.isNotBlank() && studentId.isNotBlank() && password.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(50.dp)) {
                Text(if (state.busy) state.manualAcademicSyncStage ?: "학교 로그인 중…" else "로그인",
                    fontWeight = FontWeight.Bold)
            }
        }
        Feedback(state, controller::dismissMessage)
        TextButton(onClick = serverSettings, enabled = !state.busy, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("서버 연결 설정") }
        Caption(if (controller.serverUrl.isBlank()) "서버 연결 설정에서 KNU 서버 주소를 입력해주세요."
            else "연결 서버: ${controller.serverUrl}")
        if (controller.serverUrl.startsWith("http:")) Caption("개발용 HTTP 연결입니다. 신뢰할 수 있는 로컬 환경에서만 사용하세요.")
    }
}

@Composable private fun SchoolReconnectDialog(
    studentId: String, issue: String?, dismiss: () -> Unit, connect: (String, String) -> Unit,
) {
    var id by remember(studentId) { mutableStateOf(studentId) }
    var password by remember(studentId) { mutableStateOf("") }
    val matchesAccount = id.trim() == studentId
    val showAccountError = id.isNotBlank() && !matchesAccount
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("학교 계정 다시 로그인") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                issue?.let { Text(it, fontSize = 13.sp, color = Muted) }
                OutlinedTextField(
                    id, { id = it }, label = { Text("포털 아이디(학번)") }, singleLine = true,
                    isError = showAccountError,
                    supportingText = if (showAccountError) {
                        { Text("현재 앱에 연결된 학번을 입력해 주세요.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    password, { password = it }, label = { Text("포털 비밀번호") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = matchesAccount && password.isNotEmpty(), onClick = {
                connect(id.trim(), password)
                password = ""
            }) { Text("로그인") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("나중에") } },
    )
}

@Composable private fun ServerDialog(controller: AppController, dismiss: () -> Unit) {
    var url by remember { mutableStateOf(controller.serverUrl) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("서버 연결 설정") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("주소 변경 시 이 기기의 로그인·저장된 학사정보·표시 중인 대화를 비웁니다. 서버에 저장된 기록은 삭제되지 않습니다.", fontSize = 13.sp)
            OutlinedTextField(url, { url = it }, label = { Text("KNU API 서버 주소") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            Caption("서버매니저에 표시된 HTTPS 접속 주소를 입력하세요.")
        }
    }, confirmButton = { TextButton(onClick = { controller.configureServer(url); if (controller.serverUrl == runCatching { normalizeServerUrl(url, controller.allowLocalHttp) }.getOrNull()) dismiss() }) { Text("저장") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}

@Composable internal fun KnuDisconnectedLabel() = Caption("서버 매니저 연결 대기 중")

private const val HomeSummaryVisibleRows = 5
private const val HomeSummaryMaxItems = 10

@Composable private fun HomeScreen(
    state: AppState,
    controller: AppController,
    openNotices: () -> Unit,
    openChat: () -> Unit,
    openUrl: (String) -> Unit,
    openLmsPage: ((LmsPageRequest) -> Unit)?,
) {
    val todoItems = rememberLmsTodoItems(state).asSequence()
        .filter { it.submitted != true }.take(HomeSummaryMaxItems).toList()
    val recommended = remember(state.home, state.interestKeywords, state.profile) {
        recommendedNotices(state.home, state.interestKeywords, state.profile, limit = HomeSummaryMaxItems)
    }
    val (noticeRowHeight, todoRowHeight) = with(LocalDensity.current) {
        val firstLine = maxOf(17.sp.toDp(), 14.sp.toDp() + 4.dp)
        maxOf(36.dp, firstLine + 8.dp).roundToPx().toDp() to
            maxOf(42.dp, firstLine + 13.sp.toDp() + 6.dp).roundToPx().toDp()
    }
    val sectionHeadingHeight = with(LocalDensity.current) { maxOf(48.dp, 22.sp.toDp() + 12.dp) }
    fun openTask(task: LmsTask, target: LmsCourseItemTarget?) {
        if (target != null) {
            controller.openLms(target)
            return
        }
        val url = task.url ?: return
        val courseId = task.linkedCourseId()
        if (courseId == null || openLmsPage == null) {
            openUrl(url)
        } else {
            val isLecture = task.task_type == "lecture"
            openLmsPage(LmsPageRequest(courseId, url, task.title, isLecture, isLecture))
        }
    }
    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 8.dp),
        ) {
            Box(Modifier.align(Alignment.CenterStart)) { MenuButton() }
            Row(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(28.dp))
                Text(
                    "KNU PICK",
                    modifier = Modifier.weight(1f, fill = false),
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 23.sp,
                    color = Blue,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                SchoolSyncLed(state)
            }
            Box(Modifier.align(Alignment.CenterEnd)) { RecentNotificationsButton() }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp)) {
            val sectionGap = 8.dp
            val minimumWelcomeHeight = with(LocalDensity.current) { 48.dp + 4.dp + 19.sp.toDp() + 8.dp + 72.dp }
            val availableListHeight = maxHeight - (sectionHeadingHeight + sectionGap) * 2 - minimumWelcomeHeight
            val visibleRows = (availableListHeight / (noticeRowHeight + todoRowHeight)).toInt().coerceIn(1, HomeSummaryVisibleRows)
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(sectionGap),
            ) {
                HomeWelcome(state.profile, openChat, Modifier.weight(1f))
                HomeSummarySection(
                    "나를 위한 공지", recommended,
                    noticeRowHeight, visibleRows, sectionHeadingHeight,
                    openNotices, empty = {
                        if (state.knuServerConnected) Caption("추천 공지가 아직 없습니다.") else KnuDisconnectedLabel()
                    },
                ) { notice ->
                    HomeSummaryRow(
                        label = notice.category.orEmpty().ifBlank { "일반" },
                        title = notice.title,
                        daysLeft = notice.days_left,
                        deadlineLabel = notice.d_label,
                        open = { openUrl(notice.url) },
                    )
                }
                HomeSummarySection(
                    "할 일 목록", todoItems, todoRowHeight, visibleRows,
                    sectionHeadingHeight, { controller.openLms() },
                    empty = { Caption(if (schoolSyncing(state)) "강의를 동기화하고 있어요." else "남은 할 일이 없습니다.") },
                ) { task ->
                    HomeSummaryRow(task.label, task.title, task.daysLeft, subtitle = task.course.course_name,
                        open = task.openAction(state.courses, ::openTask, controller::openPortalPost))
                }
            }
        }
    }
}

@Composable
private fun HomeWelcome(profile: Profile?, openChat: () -> Unit, modifier: Modifier) {
    val subtitle = listOfNotNull(profile?.major?.takeIf { it.isNotBlank() }, profile?.year?.let { "${it}학년" })
        .joinToString(" · ").ifEmpty { "오늘의 학교 생활을 확인하세요." }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PageTitle("${profile?.name?.takeIf { it.isNotBlank() } ?: "학생"}님, 안녕하세요", subtitle, showMenu = false)
        Card(Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Blue), shape = RoundedCornerShape(18.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("궁금한 학교 정보,\nAI에게 물어보세요", color = Color.White,
                        fontSize = 18.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text("내 학과 공지와 학사 정보를 함께 찾아드려요.", color = Color(0xFFC9DFF7),
                        fontSize = 10.sp, lineHeight = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = openChat, shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Blue),
                    contentPadding = PaddingValues(horizontal = 11.dp),
                ) {
                    PickIcon(2, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("AI 열기", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun <T> HomeSummarySection(
    title: String, entries: List<T>, rowHeight: Dp, visibleRows: Int, headingHeight: Dp, open: () -> Unit,
    empty: @Composable () -> Unit, row: @Composable (T) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth().height(headingHeight),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = open, contentPadding = PaddingValues(horizontal = 4.dp),
                modifier = Modifier.semantics { contentDescription = "$title 더보기" }) {
                Text("더보기", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                PickIcon(9, Modifier.size(13.dp).rotate(-90f))
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            val listState = rememberLazyListState()
            LazyColumn(
                Modifier.height(rowHeight * visibleRows),
                state = listState, flingBehavior = rememberSnapFlingBehavior(listState, SnapPosition.Start),
            ) {
                if (entries.isEmpty()) item { Box(Modifier.padding(12.dp)) { empty() } }
                itemsIndexed(entries) { index, entry ->
                    Box(Modifier.fillMaxWidth().height(rowHeight)) {
                        row(entry)
                        if (index < entries.lastIndex) HorizontalDivider(
                            Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp),
                            color = MaterialTheme.colorScheme.outline.copy(alpha = .6f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeSummaryRow(
    label: String,
    title: String,
    daysLeft: Int?,
    deadlineLabel: String? = null,
    subtitle: String? = null,
    open: (() -> Unit)?,
) {
    val deadline = when {
        daysLeft == 0 -> "D-Day"
        daysLeft != null && daysLeft > 0 -> "D-$daysLeft"
        daysLeft != null -> "D+${-daysLeft}"
        else -> deadlineLabel?.takeIf { it.isNotBlank() }
    }
    val click = if (open == null) Modifier else Modifier.clickable(onClick = open)
    Column(
        Modifier.fillMaxSize().then(click).padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        val labelWidth = if (subtitle == null) 67.dp else 36.dp
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, Modifier.width(labelWidth), color = Blue, fontSize = 11.sp, lineHeight = 15.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(title, Modifier.weight(1f), color = Ink, fontSize = 13.sp, lineHeight = 17.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (deadline != null) NoticeDeadlineBadge(deadline, daysLeft, compact = true)
        }
        if (subtitle != null) {
            Text(subtitle, Modifier.padding(start = labelWidth + 6.dp), color = Muted, fontSize = 10.sp,
                lineHeight = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun ChatScreen(state: AppState, controller: AppController, settings: () -> Unit,
    openUrl: (String) -> Unit, visible: Boolean, close: () -> Unit) {
    var question by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf<String?>(null) }
    var historyOpen by remember(state.conversationOpenCount) { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ConversationSummary?>(null) }
    val connected = state.knuServerConnected
    LaunchedEffect(controller, visible, connected) {
        if (!visible || !connected) { historyOpen = false; deleting = null }
        else controller.refreshSchoolModel()
    }
    LaunchedEffect(question) { controller.setChatDraftActive(question.isNotBlank()) }
    DisposableEffect(controller) { onDispose { controller.setChatDraftActive(false) } }
    LaunchedEffect(state.busy, state.error, state.messages.size) {
        val pending = submitted
        if (!state.busy && pending != null) {
            if (state.messages.takeLast(2).firstOrNull() == ChatMessage("user", pending.trim()) &&
                state.messages.lastOrNull()?.role == "assistant" && state.error == null) question = ""
            submitted = null // Keep the input on failure, so retry does not require retyping.
        }
    }
    if (historyOpen && (connected || state.conversations.isNotEmpty())) {
        ChatHistoryDialog(
            state = state,
            connected = connected,
            onDismiss = { historyOpen = false },
            onRefresh = { controller.loadHistory() },
            onLoadMore = { controller.loadHistory(true) },
            onSelect = { conversation ->
                controller.openConversation(conversation)
                historyOpen = false
            },
            onDelete = { conversation -> deleting = conversation },
        )
    }
    deleting?.let { conversation ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("대화 기록 삭제", fontWeight = FontWeight.Bold) },
            text = { Text("이 대화를 삭제하면 KNU 웹과 다른 기기에서도 함께 사라집니다. 삭제할까요?") },
            confirmButton = {
                TextButton(onClick = { controller.deleteConversation(conversation); deleting = null }) {
                    Text("삭제", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("취소") } },
        )
    }
    val personal = state.accounts.firstOrNull { it.active }
    val school = state.chatSource == "school"
    val model = if (school) state.school.model else personal?.model.orEmpty()
    val provider = if (school) state.school.provider else personal?.provider.orEmpty()
    val ready = if (school) state.school.available else model.isNotEmpty()
    val controls by produceState<ChatModelControls?>(null, controller, visible, connected, state.chatSource, model, personal?.id) {
        value = null
        if (visible && connected && ready) {
            try {
                value = controller.api.chatModelControls(state.chatSource).takeIf { it.model == model &&
                    (provider.isBlank() || it.provider == provider) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Older servers still support chat without model controls. */ }
        }
    }
    val reasoningKey = "${controller.serverUrl}\n${state.profile?.student_id.orEmpty()}\n${state.chatSource}\n${if (school) provider else personal?.id}\n$model"
    val store = controller.api.store
    var savedEffort by remember(reasoningKey) { mutableStateOf(store.chatReasoning(reasoningKey)) }
    val effort = savedEffort?.takeIf { it in controls?.reasoning_options.orEmpty() }
    val lastUsage = state.messages.lastOrNull { it.role == "assistant" }?.timeline?.lastOrNull()?.context_usage
    val usage = (state.chatOutput?.contextUsage ?: lastUsage)?.takeIf { it.model == model &&
        (provider.isBlank() || it.provider == provider) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                ChatModelBar(state, controller, visible, controls, effort, { choice ->
                    savedEffort = choice
                    store.saveChatReasoning(reasoningKey, choice)
                }, settings, modifier = Modifier.weight(1f))
                ChatContextIndicator(usage, controls?.window, visible)
                VerticalDivider(Modifier.height(22.dp), color = Soft)
                IconButton(onClick = { historyOpen = true; if (connected) controller.loadHistory() },
                    enabled = (connected || state.conversations.isNotEmpty()) && !state.busy,
                    modifier = Modifier.size(40.dp).semantics { contentDescription = "대화 기록" }) { PickIcon(7, Modifier.size(19.dp)) }
                IconButton(onClick = controller::clearChat, enabled = !state.busy && !state.unsavedHistory,
                    modifier = Modifier.size(40.dp).semantics { contentDescription = "새 대화" }) { PickIcon(8, Modifier.size(20.dp)) }
                IconButton(onClick = close, modifier = Modifier.size(40.dp).semantics { contentDescription = "AI 닫기" }) {
                    PickIcon(6, Modifier.size(19.dp))
                }
            }
            if (!connected) KnuDisconnectedLabel()
            else {
                state.historySyncIssue?.let { issue ->
                    Text(issue, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (state.unsavedHistory) {
                Caption("답변은 받았지만 서버 저장에 실패했습니다. 저장 전 앱을 종료하면 이 답변을 잃을 수 있습니다.")
                Row { TextButton(onClick = { controller.retryHistory() }, enabled = connected && !state.busy) { Text("다시 저장") }
                    TextButton(onClick = { controller.retryHistory(true) }, enabled = connected && !state.busy) { Text("새 대화로 저장") } }
            }
        }
        val scroll = remember(state.conversationId, state.conversationOpenCount) { LazyListState() }
        ChatTranscript(state, controller.api, scroll, visible, openUrl, controller::openChatLmsItem, controller::openPushedNotice,
            onSuggestion = { question = it },
            onLoadOlder = { controller.loadOlderMessages() }, modifier = Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().background(Color.White).padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(question, { if (it.length <= MAX_CHAT_QUESTION_LENGTH) { question = it; controller.setChatDraftActive(it.isNotBlank()) } }, modifier = Modifier.weight(1f),
                placeholder = { Text("학교 정보 물어보기", fontSize = 13.sp) }, maxLines = 4, enabled = !state.busy)
            Button(onClick = { scroll.requestScrollToItem(0); submitted = question; controller.ask(question, effort) },
                enabled = connected && ready && !state.busy && !state.unsavedHistory && question.isNotBlank()) { Text("전송") }
        }
    }
}

@Composable
internal fun NoticeAnswerImage(api: KnuApi, part: AnswerPart, openUrl: (String) -> Unit) {
    var bitmap by remember(api.store.serverUrl, part.assetId) { mutableStateOf<ImageBitmap?>(null) }
    var failure by remember(api.store.serverUrl, part.assetId) { mutableStateOf(false) }
    LaunchedEffect(api.store.serverUrl, part.assetId) {
        try {
            bitmap = withContext(Dispatchers.Default) { api.noticeImage(part.assetId!!).decodeToImageBitmap() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = true }
    }
    bitmap?.let { image ->
        Image(image, contentDescription = part.caption.ifBlank { "공지 원본 그림" },
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).aspectRatio(image.width.toFloat() / image.height.coerceAtLeast(1)),
            contentScale = ContentScale.Fit)
    } ?: Box(Modifier.fillMaxWidth().heightIn(min = 44.dp), contentAlignment = Alignment.CenterStart) {
        Caption(if (failure) "원본 그림을 불러오지 못했습니다." else "원본 그림을 불러오는 중…")
    }
    if (part.caption.isNotBlank()) Caption(part.caption)
    TextButton(onClick = { openUrl("${api.store.serverUrl.trimEnd('/')}/api/notice-assets/${part.assetId}/content") }) { Text("원본 크게 보기") }
}


@Composable
private fun ChatHistoryDialog(
    state: AppState,
    connected: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onSelect: (ConversationSummary) -> Unit,
    onDelete: (ConversationSummary) -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(max = 560.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            tonalElevation = 4.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("대화 기록", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                        if (!connected) {
                            Text("오프라인 · 캐시된 대화 목록", fontSize = 11.sp, color = Muted)
                        }
                    }
                    IconButton(
                        onClick = onRefresh,
                        enabled = connected && !state.busy,
                        modifier = Modifier.size(34.dp).semantics { contentDescription = "새로고침" },
                    ) {
                        PickIcon(18, Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp).semantics { contentDescription = "닫기" }) {
                        PickIcon(6, Modifier.size(18.dp))
                    }
                }
                HorizontalDivider(color = Color(0xFFE8EEF5))
                if (state.conversations.isEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(shape = CircleShape, color = Soft, modifier = Modifier.size(44.dp)) {
                            Box(contentAlignment = Alignment.Center) { PickIcon(2, Modifier.size(22.dp)) }
                        }
                        Text("저장된 대화가 없습니다", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Text("AI에게 새 질문을 보내면 대화가 자동으로 기록됩니다.", fontSize = 12.sp, color = Muted)
                    }
                } else {
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f, fill = false),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.conversations, key = { it.id }) { conversation ->
                            val isActive = conversation.id == state.conversationId
                            val selectable = !state.busy && !state.unsavedHistory
                            Surface(
                                onClick = { onSelect(conversation) },
                                enabled = selectable,
                                shape = RoundedCornerShape(14.dp),
                                color = if (isActive) Soft else Color(0xFFF7F9FC),
                                border = BorderStroke(
                                    1.dp,
                                    if (isActive) Blue.copy(alpha = 0.28f) else Color(0xFFE6ECF3),
                                ),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(
                                            conversation.title,
                                            fontSize = 14.sp,
                                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold,
                                            color = Ink,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = if (conversation.source == "school") Blue.copy(alpha = 0.1f) else Color(0xFFE8ECF2),
                                            ) {
                                                Text(
                                                    if (conversation.source == "school") "학교" else "개인",
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = if (conversation.source == "school") Blue else Muted,
                                                )
                                            }
                                            Text(
                                                conversation.updated_at.take(10),
                                                fontSize = 11.sp,
                                                color = Muted,
                                            )
                                            if (isActive) {
                                                Text("현재 대화", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Blue)
                                            }
                                        }
                                    }
                                    TextButton(
                                        onClick = { onDelete(conversation) },
                                        enabled = connected && selectable,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            "삭제",
                                            fontSize = 12.sp,
                                            color = if (connected && selectable) MaterialTheme.colorScheme.error else Muted.copy(alpha = 0.5f),
                                        )
                                    }
                                }
                            }
                        }
                        if (state.historyCursor != null) {
                            item(key = "load-more-history") {
                                Box(Modifier.fillMaxWidth().padding(top = 4.dp), contentAlignment = Alignment.Center) {
                                    OutlinedButton(
                                        onClick = onLoadMore,
                                        enabled = connected && !state.busy,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text("이전 기록 더 보기", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
