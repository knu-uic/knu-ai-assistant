package kr.ac.kongju.knupick

import android.app.Application
import android.Manifest
import android.content.ActivityNotFoundException
import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.SchoolPortalConnection
import kr.ac.kongju.knupick.data.KnuApi
import kr.ac.kongju.knupick.data.LmsAlertPreferences
import kr.ac.kongju.knupick.data.LmsAlertSettings
import kr.ac.kongju.knupick.data.LmsAlertType
import kr.ac.kongju.knupick.data.LmsBackgroundSettings
import kr.ac.kongju.knupick.data.PortalBoardActions
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalBoardJob
import kr.ac.kongju.knupick.data.PortalBoardRequest
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalReportDraft
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.RecentNotificationHistory
import kr.ac.kongju.knupick.ui.KnuApp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

class PickViewModel(application: Application) : AndroidViewModel(application) {
    private val updates = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val localNetwork = AndroidLocalNetworkAccess(application)
    val portal = AndroidPortalClient(application)
    internal val personalCalendarStore = AndroidPersonalCalendarStore(application)
    internal val noticeAlerts = AndroidNoticeAlerts(application)
    private val client = HttpClient(OkHttp) {
        followRedirects = false // Never forward student credentials to a redirected server.
        install(HttpTimeout) { requestTimeoutMillis = 180000; connectTimeoutMillis = 15000; socketTimeoutMillis = 180000 }
    }
    init {
        client.plugin(HttpSend).intercept { request ->
            localNetwork.ensureAccess(request.url.host)
            execute(request)
        }
    }
    val controller = AppController(KnuApi(client, AndroidSessionStore(application)), allowLocalHttp = BuildConfig.DEBUG,
        devicePortal = portal, interestStore = AndroidInterestSettings(application), noticeAlertStore = noticeAlerts,
        contentCacheStore = AndroidContentCache(application), chatCacheStore = AndroidChatCache(application))
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    private val schoolNetwork = object : ConnectivityManager.NetworkCallback() {
        private var ready = connectivity.activeNetwork?.takeIf { network ->
            connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                if (ready == network) ready = null
                return
            }
            if (ready != network) {
                ready = network
                updates.launch { controller.schoolNetworkRestored() }
            }
        }

        override fun onLost(network: Network) {
            if (ready == network) ready = null
        }
    }
    private val schoolNetworkRegistered = runCatching { connectivity.registerDefaultNetworkCallback(schoolNetwork) }.isSuccess

    private var portalWarmup: Job? = null
    private var warmupAccount: Pair<String, String>? = null

    internal fun prepareSchoolPortal(account: Pair<String, String>?) {
        if (account == warmupAccount && portalWarmup?.isActive == true) return
        portalWarmup?.cancel()
        warmupAccount = account
        portalWarmup = account?.let { (server, student) ->
            viewModelScope.launch { portal.warmUpPortal(server, student) }
        }
    }

    private val notificationHistory = AndroidNotificationHistory(application)
    private fun notificationOwner(state: AppState): String? =
        state.profile?.student_id?.takeIf { state.authenticated }?.let { "${controller.serverUrl}\n$it" }

    val lmsAlertSettings: LmsAlertSettings = object : LmsAlertSettings {
        private val revision = MutableStateFlow(0)
        override val preferences = combine(
            controller.state.map { state ->
                state.profile?.student_id?.takeIf { state.authenticated }?.let { controller.serverUrl to it }
            }
                .distinctUntilChanged(), revision,
        ) { account, _ ->
            account?.let { (server, student) -> AndroidLmsBackground.alertPreferences(application, server, student) }
                ?: LmsAlertPreferences()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), LmsAlertPreferences())

        override fun setNotificationsEnabled(enabled: Boolean) {
            val state = controller.state.value
            if (!state.authenticated) return
            val student = state.profile?.student_id ?: return
            AndroidLmsBackground.setAlertsEnabled(application, controller.serverUrl, student, enabled)
            revision.update { it + 1 }
        }

        override fun setEnabled(type: LmsAlertType, enabled: Boolean) {
            val state = controller.state.value
            if (!state.authenticated) return
            val student = state.profile?.student_id ?: return
            AndroidLmsBackground.setAlertType(application, controller.serverUrl, student, type, enabled)
            revision.update { it + 1 }
        }
    }

    val recentNotifications: RecentNotificationHistory = object : RecentNotificationHistory {
        override val entries = combine(
            controller.state.map(::notificationOwner).distinctUntilChanged(), AndroidNotificationHistory.changes,
        ) { owner, _ -> owner?.let(notificationHistory::read).orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

        override fun markRead(key: String) = editNotificationHistory { notificationHistory.markRead(it, key) }
        override fun markAllSeen() = editNotificationHistory(notificationHistory::markAllSeen)
        override fun dismiss(key: String) = editNotificationHistory { notificationHistory.dismiss(it, key) }
        override fun clear() = editNotificationHistory(notificationHistory::clear)
    }

    private fun editNotificationHistory(edit: (String) -> Unit) {
        val owner = notificationOwner(controller.state.value) ?: return
        viewModelScope.launch(Dispatchers.IO) { edit(owner) }
    }
    private val mutableBoardStatus = MutableStateFlow<Map<PortalBoardRequest, PortalBoardJob>>(emptyMap())
    private val writes = PortalWriteQueue.get(application)
    val boardStatus = combine(mutableBoardStatus, writes.jobs, controller.state) { errors, queue, state ->
        val server = controller.serverUrl
        val student = state.profile?.student_id
        queue.filter { it.matches(server, student, state.portalBoards) }.associate { it.request to it.uiStatus() } + errors
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    fun submitReport(draft: PortalReportDraft) = startPortalWrite(draft.request) { server, student ->
        writes.enqueue(server, student, draft)
    }

    fun sendBoard(draft: PortalBoardDraft) = startPortalWrite(draft.request, draft) { server, student ->
        writes.enqueue(server, student, draft)
    }

    fun check(request: PortalBoardRequest) = startPortalWrite(request, checking = true) { server, student ->
        writes.check(server, student, request)
    }

    private fun startPortalWrite(
        request: PortalBoardRequest,
        draft: PortalBoardDraft? = null,
        checking: Boolean = false,
        prepare: (String, String) -> Unit,
    ) {
        val student = controller.state.value.profile?.student_id ?: return
        try {
            prepare(controller.serverUrl, student)
            mutableBoardStatus.update { it - request }
        } catch (e: Exception) {
            if (checking) return // The existing receipt is still unconfirmed if lookup could not be queued.
            val message = (e as? IllegalStateException)?.message ?: (e as? IllegalArgumentException)?.message
                ?: "학교 포털 작업을 저장하지 못했습니다."
            mutableBoardStatus.update { it + (request to PortalBoardJob(PortalBoardSendResult.Rejected(message), draft)) }
            return
        }
        resumePortalWrites()
    }

    fun resumePortalWrites() {
        // If Android defers a foreground start, the durable job is picked up next time the app is opened.
        runCatching { PortalWriteService.resume(getApplication()) }
    }

    suspend fun refreshPosts(request: PortalBoardRequest) {
        val state = controller.state.value
        val student = state.profile?.student_id ?: return
        val server = controller.serverUrl
        val course = state.courses.firstOrNull { it.course_id == request.courseId } ?: return
        if (controller.state.value.profile?.student_id == student && controller.serverUrl == server) {
            try { portal.refreshPortalBoardCategory(server, student, course, request.action.category) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* The regular sync can refresh the board. */ }
        }
    }

    suspend fun loadQuestionReplies(target: PortalBoardTarget): List<PortalQuestionReply>? {
        val student = controller.state.value.profile?.student_id ?: return null
        val server = controller.serverUrl
        fun current() = controller.serverUrl == server && controller.state.value.authenticated &&
            controller.state.value.profile?.student_id == student
        if (!current() || target.category != PortalBoardCategory.Questions) return null
        val snapshot = portal.cached(server, student) ?: return null
        if (snapshot.portal_boards?.post(target)?.can_edit != true) return null
        val course = snapshot.lms?.courses?.firstOrNull { it.course_id == target.courseId } ?: return null
        return readPortalQuestionReplies(getApplication(), server, student, course, target).takeIf { current() }
    }

    init {
        updates.launch {
            AndroidAcademicStore.changes.collect { refreshLocal() }
        }
        updates.launch {
            AndroidLmsInboxStore.backgroundChanges.collect { (server, student, listChanged, heads) ->
                controller.lmsInboxCacheChanged(server, student, listChanged, heads)
            }
        }
        updates.launch {
            combine(controller.state, AndroidLmsBackground.inboxReads) { state, reads ->
                state.authenticated && (controller.serverUrl to state.profile?.student_id) in reads
            }.distinctUntilChanged().collect(controller::setLmsInboxBackgroundRefreshing)
        }
        updates.launch {
            combine(controller.state, AndroidLmsBackground.lmsReads) { state, reads ->
                val server = controller.serverUrl
                val student = state.profile?.student_id?.takeIf { state.authenticated }
                Triple(server, student, reads[server to student]?.keys.orEmpty())
            }.distinctUntilChanged().collect { (server, student, targets) ->
                controller.setLmsBackgroundReadTargets(server, student, targets)
            }
        }
        updates.launch {
            var student = controller.state.value.profile?.student_id
            var server = controller.serverUrl
            var connected = false
            controller.state.collect { state ->
                val current = state.profile?.student_id
                val currentServer = controller.serverUrl
                if (student != current || server != currentServer) {
                    mutableBoardStatus.value = emptyMap()
                    student = current
                    server = currentServer
                }
                if (state.knuServerConnected && !connected) noticeAlerts.schedule()
                connected = state.knuServerConnected
            }
        }
    }
    fun refreshLocal() {
        val status = AndroidLmsBackground.status(getApplication())
        controller.refreshDeviceData(status.issue, status.syncFailed)
    }
    override fun onCleared() {
        if (schoolNetworkRegistered) connectivity.unregisterNetworkCallback(schoolNetwork)
        updates.cancel()
        controller.close()
    }
}

class MainActivity : ComponentActivity() {
    private val pickViewModel by lazy { ViewModelProvider(this)[PickViewModel::class.java] }
    private var lmsBatteryUnrestricted by mutableStateOf(false)
    private var lmsNotificationsAllowed by mutableStateOf(false)
    private var started by mutableStateOf(false)
    private var chosenReport: CompletableDeferred<Uri?>? = null
    private val lmsFilePicker = LmsFilePicker(this)
    private var lmsDownloadDestination: CompletableDeferred<Uri?>? = null
    private val lmsDownloadPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        lmsDownloadDestination?.complete(result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK })
    }

    internal suspend fun chooseLmsDownloadDestination(name: String, mimeType: String): Uri? {
        check(lmsDownloadDestination == null)
        val result = CompletableDeferred<Uri?>()
        lmsDownloadDestination = result
        return try {
            lmsDownloadPicker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimeType)
                .putExtra(Intent.EXTRA_TITLE, name))
            result.await()
        } finally {
            lmsDownloadDestination = null
        }
    }

    private val reportPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        chosenReport?.complete(uri)
    }

    private suspend fun pickDocument(): Uri? {
        if (chosenReport != null) return null
        val choice = CompletableDeferred<Uri?>()
        chosenReport = choice
        return try {
            reportPicker.launch(arrayOf("*/*"))
            choice.await()
        } finally {
            chosenReport = null
        }
    }

    private suspend fun chooseAssignmentFile(): PortalReportFile? {
        val uri = pickDocument() ?: return null
        return withContext(Dispatchers.IO) { contentResolver.selectedDocument(uri) }
    }

    private val boardActions by lazy { object : PortalBoardActions {
        override val status = pickViewModel.boardStatus
        override fun send(draft: PortalBoardDraft) = pickViewModel.sendBoard(draft)
        override fun submit(draft: PortalReportDraft) = pickViewModel.submitReport(draft)
        override fun check(request: PortalBoardRequest) = pickViewModel.check(request)
        override suspend fun refreshPosts(request: PortalBoardRequest) = pickViewModel.refreshPosts(request)
        override suspend fun loadQuestionReplies(target: PortalBoardTarget) = pickViewModel.loadQuestionReplies(target)
        override suspend fun chooseFile(): PortalReportFile? {
            val uri = pickDocument() ?: return null
            return withContext(Dispatchers.IO) { contentResolver.reportFile(uri) }
        }
    } }
    private val player = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val courseId = result.data?.getIntExtra(LmsPlayerActivity.COURSE_ID, 0) ?: 0
        if (courseId > 0) {
            pickViewModel.controller.loadLmsCourse(courseId, refresh = true)
            pickViewModel.refreshLocal()
        }
    }
    internal fun openLmsPage(request: LmsPageRequest) {
        player.launch(Intent(this, LmsPlayerActivity::class.java)
            .putExtra(LmsPlayerActivity.COURSE_ID, request.courseId)
            .putExtra(LmsPlayerActivity.PAGE_URL, request.url)
            .putExtra(LmsPlayerActivity.DIRECT_PLAYER, request.directPlayer)
            .putExtra(LmsPlayerActivity.TITLE, request.title))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val viewModel = pickViewModel
        AndroidLmsBackground.openFromNotification(this, intent, viewModel.controller, ::openUrl)
        viewModel.noticeAlerts.open(intent)?.let(viewModel.controller::openPushedNotice)
        setContent {
            val appState by viewModel.controller.state.collectAsState()
            val portalAccount = appState.profile?.student_id?.takeIf { appState.authenticated }
                ?.let { viewModel.controller.serverUrl to it }
            val recoveringSchool = appState.manualAcademicSyncKind == "all" || "all" in appState.queuedSchoolSyncKinds
            LaunchedEffect(started, portalAccount, recoveringSchool) {
                if (portalAccount == null || recoveringSchool) {
                    viewModel.prepareSchoolPortal(null)
                } else if (started) {
                    // Let the first composed screen draw before creating the hidden WebView.
                    withFrameNanos { }
                    withFrameNanos { }
                    viewModel.prepareSchoolPortal(portalAccount)
                }
            }
            val rejectedPassword by SchoolPortalSessions.passwordRejection.collectAsState()
            LaunchedEffect(started, portalAccount, rejectedPassword) {
                if (started) rejectedPassword?.let { viewModel.controller.schoolPasswordRejected(it.server, it.student) }
            }
            val portalState by SchoolPortalSessions.connectionState.collectAsState()
            val portalConnection = portalState?.takeIf { it.server == portalAccount?.first && it.student == portalAccount?.second }
                ?.status ?: SchoolPortalConnection.Waiting
            val requested by viewModel.localNetwork.request.collectAsState()
            var systemPromptPending by rememberSaveable { mutableStateOf(false) }
            var enablingLmsAlerts by rememberSaveable { mutableStateOf(false) }
            fun finishLmsAlertSetup() {
                refreshLmsSettingsStatus()
                if (lmsNotificationsAllowed) {
                    viewModel.lmsAlertSettings.setNotificationsEnabled(true)
                }
            }
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                systemPromptPending = false
                viewModel.localNetwork.permissionResult(allowed)
            }
            val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                systemPromptPending = false
                if (enablingLmsAlerts) {
                    enablingLmsAlerts = false
                    finishLmsAlertSetup()
                } else refreshLmsSettingsStatus()
                viewModel.refreshLocal()
                viewModel.noticeAlerts.schedule()
            }
            val lmsNotificationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                systemPromptPending = false
                finishLmsAlertSetup()
            }
            fun requestLmsNotificationAccess(forceSettings: Boolean = false) {
                refreshLmsSettingsStatus()
                if (lmsNotificationsAllowed) {
                    finishLmsAlertSetup()
                    return
                }
                systemPromptPending = true
                if (AndroidLmsBackground.shouldAskNotificationPermission(this@MainActivity) ||
                    shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                    enablingLmsAlerts = true
                    AndroidLmsBackground.notificationPermissionRequested(this@MainActivity)
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else if (forceSettings) {
                    lmsNotificationSettings.launch(notificationSettingsIntent())
                } else {
                    systemPromptPending = false
                }
            }
            val lmsBatterySettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                systemPromptPending = false
                refreshLmsSettingsStatus()
                if (!lmsNotificationsAllowed && (AndroidLmsBackground.shouldAskNotificationPermission(this@MainActivity) || enablingLmsAlerts)) {
                    requestLmsNotificationAccess(forceSettings = enablingLmsAlerts)
                } else {
                    finishLmsAlertSetup()
                }
            }
            LaunchedEffect(requested, systemPromptPending) {
                if (systemPromptPending) return@LaunchedEffect
                if (requested && Build.VERSION.SDK_INT >= 37) {
                    systemPromptPending = true
                    viewModel.localNetwork.promptLaunched()
                    permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    return@LaunchedEffect
                }
                if (AndroidLmsBackground.shouldAskBatteryExemption(this@MainActivity)) {
                    systemPromptPending = true
                    AndroidLmsBackground.batteryExemptionRequested(this@MainActivity)
                    val launched = requestLmsBatteryExemption { lmsBatterySettings.launch(it) }
                    if (!launched) {
                        systemPromptPending = false
                        if (AndroidLmsBackground.shouldAskNotificationPermission(this@MainActivity)) {
                            requestLmsNotificationAccess()
                        }
                    }
                    return@LaunchedEffect
                }
                if (AndroidLmsBackground.shouldAskNotificationPermission(this@MainActivity)) {
                    requestLmsNotificationAccess()
                }
            }
            KnuApp(viewModel.controller, ::openUrl, schoolPortalConnection = portalConnection, notificationSettings = {
                startActivity(notificationSettingsIntent())
            }, lmsPage = ::openLmsPage, lmsPlayer = { request, modifier, close ->
                InlineLmsPlayer(this@MainActivity, request, lmsFilePicker, modifier, close)
            }, portalBoardActions = boardActions, recentNotificationHistory = viewModel.recentNotifications,
                chooseLmsAssignmentFile = ::chooseAssignmentFile,
                personalCalendarStore = viewModel.personalCalendarStore,
                lmsAlertSettings = viewModel.lmsAlertSettings,
                lmsBackgroundSettings = LmsBackgroundSettings(
                    unrestricted = lmsBatteryUnrestricted,
                    open = {
                        systemPromptPending = true
                        lmsBatterySettings.launch(lmsBatterySettingsIntent())
                    },
                    notificationsAllowed = lmsNotificationsAllowed,
                    requestEnable = {
                        refreshLmsSettingsStatus()
                        when {
                            systemPromptPending -> true
                            lmsBatteryUnrestricted -> {
                                requestLmsNotificationAccess(forceSettings = true)
                                true
                            }
                            else -> {
                                systemPromptPending = true
                                enablingLmsAlerts = true
                                requestLmsBatteryExemption { lmsBatterySettings.launch(it) }
                                    .also { if (!it) systemPromptPending = false }
                            }
                        }
                    },
                ))
        }
        // Set up Compose before mounting the WebView from an existing portal session.
        viewModel.portal.attach(this)
    }
    override fun onStart() {
        super.onStart()
        started = true
        PortalWriteService.attachViewer(this)
        pickViewModel.refreshLocal()
        pickViewModel.controller.setForeground(true)
    }
    override fun onResume() {
        super.onResume()
        refreshLmsSettingsStatus()
        pickViewModel.resumePortalWrites()
        pickViewModel.noticeAlerts.schedule()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pickViewModel.refreshLocal()
        AndroidLmsBackground.openFromNotification(this, intent, pickViewModel.controller, ::openUrl)
        pickViewModel.noticeAlerts.open(intent)?.let(pickViewModel.controller::openPushedNotice)
    }
    override fun onStop() {
        started = false
        PortalWriteService.detachViewer(this)
        pickViewModel.controller.setForeground(false)
        super.onStop()
    }
    override fun onDestroy() {
        chosenReport?.cancel()
        pickViewModel.portal.detach(this)
        super.onDestroy()
    }
    private fun refreshLmsSettingsStatus() {
        lmsBatteryUnrestricted = AndroidLmsBackground.batteryUnrestricted(this)
        lmsNotificationsAllowed = AndroidLmsBackground.notificationAllowed(this)
    }
    private fun notificationSettingsIntent() =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)

    private fun lmsBatterySettingsIntent() =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            // Settings can scroll to and highlight this preference. Devices without the hint still open app info.
            .putExtra(":settings:fragment_args_key", "battery")

    private fun requestLmsBatteryExemption(launch: (Intent) -> Unit): Boolean = try {
        launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null)))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
    private fun openUrl(value: String) {
        val uri = Uri.parse(value)
        if (uri.scheme !in listOf("https", "http") || uri.host.isNullOrBlank()) {
            Toast.makeText(this, "안전한 웹 주소가 아닙니다.", Toast.LENGTH_SHORT).show()
            return
        }
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        catch (_: Exception) { Toast.makeText(this, "브라우저를 열 수 없습니다.", Toast.LENGTH_SHORT).show() }
    }
}
