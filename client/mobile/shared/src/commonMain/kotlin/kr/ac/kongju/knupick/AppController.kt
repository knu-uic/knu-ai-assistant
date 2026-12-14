package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

sealed interface LmsRefreshTarget {
    data object Courses : LmsRefreshTarget
    data object Todo : LmsRefreshTarget
    data class Weekly(val courseId: Int) : LmsRefreshTarget
    data class Assignments(val courseId: Int) : LmsRefreshTarget
    data class Announcements(val courseId: Int) : LmsRefreshTarget
    data class Board(val courseId: Int, val category: PortalBoardCategory) : LmsRefreshTarget
}

data class TimetableLookup(
    val term: TimetableTerm,
    val data: JsonElement? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

data class AppState(
    val authenticated: Boolean = false,
    val knuServerConnected: Boolean = false,
    val knuConnectionIssue: String? = null,
    val busy: Boolean = false, val error: String? = null, val message: String? = null,
    val profile: Profile? = null, val home: HomeData = HomeData(), val homeLoading: Boolean = false,
    val interestKeywords: List<String> = emptyList(),
    val hiddenRecommendedNoticeUrls: Set<String> = emptySet(),
    val noticeAlertCategories: List<String> = emptyList(),
    val noticeAlertFilter: NoticeAlertFilter = NoticeAlertFilter(),
    val interestSyncMessage: String? = null,
    val notices: List<Notice> = emptyList(),
    val noticePage: Int = 1, val noticeTotalPages: Int = 0, val noticeRequestedPage: Int = 1,
    val noticeFilters: NoticeFilters = NoticeFilters(), val noticeOptions: NoticeFilterOptions = NoticeFilterOptions(),
    val noticesLoading: Boolean = false, val noticesError: String? = null,
    val noticesRefreshing: Boolean = false,
    val noticeAlertsEnabled: Boolean = false,
    val pushedNoticeId: Long? = null, val pushedNotice: Notice? = null, val pushedNoticeError: String? = null,
    val universityLife: UniversityLifePage = UniversityLifePage(), val universityLoaded: Boolean = false,
    val universityLoading: Boolean = false,
    val universityRefreshing: Boolean = false, val universityListError: String? = null,
    val universityType: String = "curriculum", val universityDepartment: String? = null,
    val universityGuidePage: Int = 1, val universityGuideTotalPages: Int = 0,
    val universityDocument: UniversityDocumentDetail? = null,
    val universityDocumentLoadingId: Int? = null, val universityDocumentError: String? = null,
    val timetable: JsonElement? = null, val timetableLookup: TimetableLookup? = null,
    val portal: PortalData = PortalData(),
    val tasks: List<LmsTask> = emptyList(), val courses: List<LmsCourse> = emptyList(),
    val accounts: List<LlmAccount> = emptyList(), val school: SchoolModel = SchoolModel(),
    val models: Map<String, List<String>> = emptyMap(), val chatSource: String = "school",
    val messages: List<ChatMessage> = emptyList(), val codexLogin: CodexLogin? = null,
    val chatOutput: ChatOutput? = null,
    val chatActivities: Map<Int, Pair<ChatMessage, ChatActivity>> = emptyMap(),
    val conversations: List<ConversationSummary> = emptyList(), val historyCursor: String? = null,
    val conversationId: String? = null, val conversationRevision: Int? = null,
    val conversationOpenCount: Int = 0,
    val hasOlderMessages: Boolean = false,
    val oldestMessageIndex: Int? = null,
    val loadingOlderMessages: Boolean = false,
    val unsavedHistory: Boolean = false, val conversationSource: String = "school",
    val historySyncIssue: String? = null,
    val academicSyncIssue: String? = null,
    val schoolSyncFailed: Boolean = false,
    val schoolReconnectKind: String? = null,
    val backgroundSchoolSyncFailed: Boolean = false,
    val manualAcademicSyncStage: String? = null,
    val manualAcademicSyncKind: String? = null,
    val academicSectionStages: Map<String, String> = emptyMap(),
    val queuedSchoolSyncKinds: Set<String> = emptySet(),
    val devicePortalStoredAt: Long? = null,
    val backgroundLmsIssue: String? = null,
    val requestedScreen: String? = null,
    val requestedLmsConversation: Long? = null,
    val lmsInboxRefreshRevision: Int = 0,
    val lmsInboxCacheRevision: Int = 0,
    val lmsInboxReadPreview: Pair<Long, LmsInboxMessage>? = null,
    val lmsInboxConversationHead: Pair<Long, LmsInboxHead>? = null,
    val lmsInboxReadTargets: Set<Long?> = emptySet(),
    val lmsInboxBackgroundRefreshing: Boolean = false,
    val requestedLmsItem: LmsCourseItemTarget? = null,
    val requestedPortalPost: PortalBoardTarget? = null,
    val lmsTab: String = "courses",
    val lmsCourseContents: Map<Int, LmsCourseContent> = emptyMap(),
    val lmsRefreshStages: Map<LmsRefreshTarget, String> = emptyMap(),
    val lmsBackgroundReadTargets: Set<LmsRefreshTarget> = emptySet(),
    val lmsRefreshErrors: Map<LmsRefreshTarget, String> = emptyMap(),
    val lmsAssignmentGroups: Map<Int, List<LmsAssignmentGroup>> = emptyMap(),
    val lmsCourseAnnouncements: Map<Int, List<LmsCourseAnnouncement>> = emptyMap(),
    val lmsInvitations: LmsInvitations = LmsInvitations(),
    val lmsFavoritesLoading: Boolean = false,
    val pendingLmsFavorites: List<Pair<Int, Boolean>> = emptyList(),
    val lmsFavoriteError: String? = null,
    val portalBoards: PortalBoardsSnapshot? = null,
    val localFavoriteCourseIds: Set<Int>? = null,
) {
    internal val confirmedFavoriteCourseIds: Set<Int> get() =
        localFavoriteCourseIds ?: courses.favoriteIdsByName(profile?.favorite_courses.orEmpty())
    val favoriteCourseIds: Set<Int> get() = confirmedFavoriteCourseIds.toMutableSet().apply {
        for ((courseId, selected) in pendingLmsFavorites) {
            if (selected) add(courseId) else remove(courseId)
        }
    }

    val lmsInboxRefreshing: Boolean get() = lmsInboxReadTargets.isNotEmpty()

    fun courseIdForTask(task: LmsTask): Int? = task.courseIdIn(courses)
}

class AppController(
    val api: KnuApi, val allowLocalHttp: Boolean, private val devicePortal: DevicePortalClient? = null,
    private val interestStore: InterestSettingsStore? = null,
    private val noticeAlertStore: NoticeAlertStore? = null,
    private val contentCacheStore: ContentCacheStore? = null,
    private val chatCacheStore: ChatCacheStore? = null,
    private val schoolClock: Clock = Clock.System,
    private val inboxTimeSource: TimeSource = TimeSource.Monotonic,
) {
    private companion object {
        const val HOME_REFRESH_INTERVAL_MILLIS = 20_000L
        const val PORTAL_RECONNECT_ONLY = "portal_session"
        const val CONVERSATION_TAIL_LIMIT = 40
        const val MAX_CACHED_NOTICE_PAGES = 5
        const val MAX_CACHED_NOTICE_FILTERS = 8
        const val MAX_CACHED_NOTICE_DETAILS = 50
        const val MAX_CACHED_GUIDE_DETAILS = 50
        const val MAX_OTHER_UNIVERSITY_DOCUMENTS = 12
    }

    private data class DeviceSyncRequest(
        val kind: String, val section: PortalAcademicSection?, val password: String?, val reconnect: Boolean,
        val initialLogin: DevicePortalLogin? = null,
    ) {
        val key get() = section?.name ?: kind
    }

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var timetableLookupJob: Job? = null
    private var checkedDefaultTimetableFor: TimetableTerm? = null
    private var codexJob: Job? = null
    private var historyJob: Job? = null
    private var schoolModelJob: Job? = null
    private var schoolModelRequest = 0L
    private var academicSyncJob: Job? = null
    private var deviceAcademicWatch: Job? = null
    private val academicReconcileMutex = Mutex()
    private var devicePortalJob: Job? = null
    private val deviceSyncQueue = ArrayDeque<DeviceSyncRequest>()
    private var universityJob: Job? = null
    private var universityRequest = 0L
    private var universityDocumentJob: Job? = null
    private var universityDocumentRequest = 0L
    private var universityCacheJob: Job? = null
    private var guideCatalogWithoutPagination: UniversityLifePage? = null
    private var noticeJob: Job? = null
    private var noticeRequest = 0L
    private var lmsFavoriteJob: Job? = null
    private var lmsFavoriteInFlight: Int? = null
    private var lmsFavoriteSession = 0L
    private var connectionRetryJob: Job? = null
    private var schoolCredentialsJob: Job? = null
    private var schoolCredentialsSession: String? = null
    private var schoolCredentialsCheckedAt = 0L
    private var homeRefreshJob: Job? = null
    private var interestJob: Job? = null
    private var interestOwner: String? = null
    private var noticeAlertOwner: String? = null
    private var pushedNoticeJob: Job? = null
    private var localInterests = LocalInterestSettings()
    private val deviceUploadMutex = Mutex()
    private val homeRefreshMutex = Mutex()
    private val universityImageMutex = Mutex()
    private var academicRefreshPending = false
    private var foreground = false
    private var homeVisible = false
    private var visibleAcademicSection: PortalAcademicSection? = null
    private var homeETag: String? = null
    private var closed = false
    private var chatVisible = false
    private var chatDraftActive = false
    private var stateEpoch = 0L
    private var openLatestOnEntry = true
    private var historyHeadIds = emptySet<String>()
    private val mutableState = MutableStateFlow(initialState())
    val state = mutableState.asStateFlow()
    val serverUrl get() = api.store.serverUrl
    val canLoginWithoutServer get() = devicePortal?.supportsCanvasTokens == true
    val devicePortalAvailable get() = devicePortal != null
    val noticeAlertsAvailable get() = noticeAlertStore?.available == true

    private fun initialState(): AppState {
        val cached = devicePortal?.cached(api.store.serverUrl)
        val owner = cached?.student_id?.takeIf { it.isNotBlank() }?.let { "${api.store.serverUrl}\n$it" }
        val content = owner?.let { contentCacheStore?.read(it) }
        val chatIndex = owner?.let { chatCacheStore?.readIndex(it) }
        val cachedConv = owner?.let { o -> chatIndex?.activeConversationId?.let { id -> chatCacheStore?.readConversation(o, id) } }
        val authenticated = cached != null || !api.store.token.isNullOrBlank()
        val activeFilters = content?.notices?.activeFilters ?: NoticeFilters()
        val activeBucket = content?.notices?.buckets?.get(noticeFilterKey(activeFilters))
        val firstCachedNotices = activeBucket?.pages?.get(1).orEmpty()
        return AppState(
            authenticated = authenticated, profile = cached?.profile(), timetable = cached?.timetable,
            portal = cached?.portal() ?: PortalData(), devicePortalStoredAt = cached?.synced_at?.takeIf { it > 0 },
            tasks = cached?.lms?.tasks.orEmpty(), courses = cached?.lms?.courses.orEmpty(), portalBoards = cached?.portal_boards,
            localFavoriteCourseIds = cached?.lms?.favoriteIds(),
            home = content?.home ?: HomeData(),
            notices = firstCachedNotices,
            noticePage = 1,
            noticeTotalPages = activeBucket?.total_pages ?: 0,
            noticeRequestedPage = 1,
            noticeFilters = activeFilters,
            noticeOptions = content?.notices?.options ?: NoticeFilterOptions(),
            universityLife = content?.university?.curriculum ?: UniversityLifePage(),
            universityDepartment = content?.university?.curriculumDepartment,
            conversations = chatIndex?.summaries.orEmpty(),
            historyCursor = chatIndex?.nextCursor,
            messages = cachedConv?.messages.orEmpty(),
            conversationId = cachedConv?.id,
            conversationRevision = cachedConv?.revision,
            hasOlderMessages = cachedConv?.has_older ?: false,
            oldestMessageIndex = cachedConv?.oldest_index,
            chatSource = cachedConv?.source ?: "school",
            conversationSource = cachedConv?.source ?: "school",
        )
    }
    private fun contentOwner(studentId: String? = state.value.profile?.student_id): String? =
        studentId?.takeIf { it.isNotBlank() }?.let { "$serverUrl\n$it" }
    private fun readContentCache(studentId: String? = state.value.profile?.student_id): LocalContentCache? =
        contentOwner(studentId)?.let { contentCacheStore?.read(it) }
    private fun updateContentCache(
        studentId: String? = state.value.profile?.student_id,
        transform: (LocalContentCache) -> LocalContentCache,
    ) {
        val owner = contentOwner(studentId) ?: return
        val store = contentCacheStore ?: return
        store.write(owner, transform(store.read(owner)))
    }
    private fun noticeFilterKey(filters: NoticeFilters): String = listOf(
        filters.scopes.joinToString(","),
        filters.departments.joinToString(","),
        filters.categories.joinToString(","),
        filters.sort,
    ).joinToString("|")
    private fun shouldCacheNotices(filters: NoticeFilters, page: Int) =
        page in 1..MAX_CACHED_NOTICE_PAGES && !filters.hasAdvanced && filters.query.isBlank() &&
            filters.sort in listOf("default", "posted_desc")
    private var cacheAccessCounter = 0L
    private fun cacheNoticesPage(
        filters: NoticeFilters,
        result: NoticePage,
        studentId: String? = state.value.profile?.student_id,
    ) {
        if (!shouldCacheNotices(filters, result.page)) return
        val key = noticeFilterKey(filters)
        updateContentCache(studentId) { cache ->
            val archive = cache.notices
            val existing = archive.buckets[key]
            val nextPages = if (existing == null) {
                mapOf(result.page to result.notices)
            } else if (result.page == 1) {
                val oldAll = existing.pages.toSortedMap().values.flatten()
                val newUrls = result.notices.mapTo(HashSet()) { it.url }
                val hasOverlap = oldAll.isNotEmpty() && oldAll.any { it.url in newUrls }
                if (!hasOverlap) {
                    mapOf(1 to result.notices)
                } else {
                    (result.notices + oldAll)
                        .distinctBy { it.url }
                        .take(MAX_CACHED_NOTICE_PAGES * 10)
                        .chunked(10)
                        .mapIndexed { idx, list -> (idx + 1) to list }
                        .toMap()
                }
            } else {
                (existing.pages + (result.page to result.notices))
                    .filterKeys { it in 1..MAX_CACHED_NOTICE_PAGES }
            }
            val updatedBuckets = archive.buckets.toMutableMap()
            updatedBuckets[key] = CachedNoticeBucket(
                filters = filters,
                total_pages = result.total_pages,
                pages = nextPages,
                lastAccessedAt = ++cacheAccessCounter,
            )
            while (updatedBuckets.size > MAX_CACHED_NOTICE_FILTERS) {
                val oldestKey = updatedBuckets.entries.minByOrNull { it.value.lastAccessedAt }?.key ?: break
                updatedBuckets.remove(oldestKey)
            }
            cache.copy(
                notices = archive.copy(
                    activeFilters = filters,
                    options = state.value.noticeOptions.takeIf { it.categories.isNotEmpty() || it.departments.isNotEmpty() }
                        ?: archive.options,
                    buckets = updatedBuckets,
                ),
            )
        }
    }
    private fun saveChatIndex(
        summaries: List<ConversationSummary>,
        nextCursor: String?,
        activeId: String? = state.value.conversationId,
        studentId: String? = state.value.profile?.student_id,
    ) {
        val owner = contentOwner(studentId) ?: return
        val store = chatCacheStore ?: return
        val prev = store.readIndex(owner)
        store.writeIndex(owner, prev.copy(summaries = summaries.take(50), nextCursor = nextCursor, activeConversationId = activeId))
        if (nextCursor == null) {
            store.pruneMissing(owner, summaries.map { it.id }.toSet())
        } else {
            val topIds = summaries.map { it.id }.toSet()
            historyHeadIds.filterNot { it in topIds }.forEach { store.deleteConversation(owner, it) }
        }
    }
    private fun saveCachedConversation(
        conversation: Conversation,
        studentId: String? = state.value.profile?.student_id,
    ) {
        val owner = contentOwner(studentId) ?: return
        val store = chatCacheStore ?: return
        store.writeConversation(owner, conversation)
        val prev = store.readIndex(owner)
        if (prev.activeConversationId != conversation.id) {
            store.writeIndex(owner, prev.copy(activeConversationId = conversation.id))
        }
    }
    private fun deleteCachedConversation(id: String, studentId: String? = state.value.profile?.student_id) {
        val owner = contentOwner(studentId) ?: return
        chatCacheStore?.deleteConversation(owner, id)
    }
    private fun localData(studentId: String? = state.value.profile?.student_id) =
        studentId?.let { devicePortal?.cached(serverUrl, it) }
    private fun localProfile(profile: Profile) = localData(profile.student_id)?.profile(profile) ?: profile
    private fun applyLocal(value: DevicePortalData) {
        val previousMajor = state.value.profile?.major
        val content = readContentCache(value.student_id)
        val owner = contentOwner(value.student_id)
        val chatIndex = owner?.let { chatCacheStore?.readIndex(it) }
        val cachedConv = owner?.let { o -> chatIndex?.activeConversationId?.let { id -> chatCacheStore?.readConversation(o, id) } }
        mutableState.update {
            val noticeArchive = content?.notices
            val activeFilters = noticeArchive?.activeFilters ?: NoticeFilters()
            val activeBucket = noticeArchive?.buckets?.get(noticeFilterKey(activeFilters))
            val cachedNotices = activeBucket?.pages?.get(1)
            val cachedUniversity = content?.university
            val cachedPage = if (it.universityType == "guide") cachedUniversity?.storedGuidePages()?.get(it.universityGuidePage) else {
                cachedUniversity?.curriculum?.takeIf {
                    cachedUniversity.curriculumDepartment == value.major || value.major.isBlank()
                }
            }
            val cachedHome = content?.home
            val restoreHome = cachedHome != null && it.home.candidates.isEmpty() && it.home.deadlines.isEmpty()
            val restoreNotices = cachedNotices != null && it.notices.isEmpty()
            val restoreUniversity = cachedPage != null && it.universityLife.groups.isEmpty()
            val restoreConversations = chatIndex != null && chatIndex.summaries.isNotEmpty() && it.conversations.isEmpty()
            val restoreMessages = cachedConv != null && it.messages.isEmpty()
            it.copy(
                profile = value.profile(it.profile ?: Profile()), timetable = value.timetable,
                portal = value.portal(), devicePortalStoredAt = value.synced_at.takeIf { at -> at > 0 },
                tasks = value.lms?.tasks ?: it.tasks, courses = value.lms?.courses ?: it.courses, portalBoards = value.portal_boards,
                localFavoriteCourseIds = value.lms?.favoriteIds() ?: it.localFavoriteCourseIds,
                home = if (restoreHome) cachedHome else it.home,
                notices = if (restoreNotices) cachedNotices else it.notices,
                noticePage = if (restoreNotices) 1 else it.noticePage,
                noticeTotalPages = if (restoreNotices) activeBucket!!.total_pages else it.noticeTotalPages,
                noticeRequestedPage = if (restoreNotices) 1 else it.noticeRequestedPage,
                noticeFilters = if (restoreNotices) activeFilters else it.noticeFilters,
                noticeOptions = if (noticeArchive != null && it.noticeOptions.categories.isEmpty()) noticeArchive.options else it.noticeOptions,
                universityLife = if (restoreUniversity) cachedPage else it.universityLife,
                universityDepartment = if (restoreUniversity && it.universityType == "curriculum") {
                    cachedUniversity?.curriculumDepartment
                } else it.universityDepartment,
                conversations = if (restoreConversations) chatIndex.summaries else it.conversations,
                historyCursor = if (restoreConversations) chatIndex.nextCursor else it.historyCursor,
                messages = if (restoreMessages) cachedConv.messages else it.messages,
                conversationId = if (restoreMessages) cachedConv.id else it.conversationId,
                conversationRevision = if (restoreMessages) cachedConv.revision else it.conversationRevision,
                hasOlderMessages = if (restoreMessages) cachedConv.has_older else it.hasOlderMessages,
                oldestMessageIndex = if (restoreMessages) cachedConv.oldest_index else it.oldestMessageIndex,
                chatSource = if (restoreMessages) cachedConv.source else it.chatSource,
                conversationSource = if (restoreMessages) cachedConv.source else it.conversationSource,
            )
        }
        if (previousMajor != state.value.profile?.major && state.value.knuServerConnected) {
            universityCacheJob?.cancel()
            prepareOwnCurriculumCache()
        }
    }
    fun refreshDeviceData(backgroundLmsIssue: String? = null, backgroundSchoolSyncFailed: Boolean = false) {
        if (!state.value.authenticated) return
        localData()?.let(::applyLocal)
        mutableState.update { it.copy(backgroundLmsIssue = backgroundLmsIssue, backgroundSchoolSyncFailed = backgroundSchoolSyncFailed) }
    }
    fun openLms(target: LmsCourseItemTarget? = null) {
        mutableState.update {
            if (!it.authenticated) it else it.copy(requestedScreen = "lms", requestedLmsItem = target, requestedPortalPost = null,
                requestedLmsConversation = null, lmsInboxConversationHead = null,
                lmsTab = if (target == null) "tasks" else it.lmsTab)
        }
    }
    internal fun openChatLmsItem(target: LmsCourseItemTarget) {
        val active = state.value
        if (!active.authenticated) return
        if (active.courses.none { it.course_id == target.courseId }) {
            mutableState.update { it.copy(error = "현재 LMS 수강 목록에서 해당 과목을 찾을 수 없습니다.") }
            return
        }
        openLms(target.copy(openDirectly = target.kind == LmsCourseItemKind.Learning))
    }
    fun consumeLmsItemRequest(target: LmsCourseItemTarget) {
        mutableState.update { if (it.requestedLmsItem == target) it.copy(requestedLmsItem = null) else it }
    }
    fun openPortalPost(target: PortalBoardTarget) {
        refreshDeviceData(state.value.backgroundLmsIssue, state.value.backgroundSchoolSyncFailed)
        mutableState.update {
            if (!it.authenticated) it else it.copy(requestedScreen = "lms", requestedLmsItem = null,
                requestedPortalPost = target, lmsTab = "courses")
        }
    }
    fun consumePortalPostRequest(target: PortalBoardTarget) {
        mutableState.update { if (it.requestedPortalPost == target) it.copy(requestedPortalPost = null) else it }
    }
    fun selectLmsTab(tab: String) {
        if (tab in listOf("courses", "tasks", "inbox")) mutableState.update {
            it.copy(lmsTab = tab, requestedLmsConversation = if (tab == "inbox") it.requestedLmsConversation else null,
                lmsInboxConversationHead = it.lmsInboxConversationHead.takeIf { _ -> tab == "inbox" })
        }
    }

    fun openLmsInbox(conversationId: Long? = null) {
        val selected = conversationId?.takeIf { it > 0 }
        mutableState.update {
            if (!it.authenticated) it else it.copy(requestedScreen = "lms", lmsTab = "inbox",
                requestedLmsConversation = selected,
                lmsInboxConversationHead = it.lmsInboxConversationHead?.takeIf { head -> head.first == selected },
                requestedLmsItem = null, requestedPortalPost = null)
        }
    }

    suspend fun loadLmsCourseRecipients(
        courseId: Int, role: LmsRecipientRole, search: String, nextPage: String?,
    ): LmsCourseRecipientPage =
        requireNotNull(devicePortal).lmsCourseRecipients(requireNotNull(state.value.profile?.student_id), courseId, role, search, nextPage)

    suspend fun sendLmsMessage(draft: LmsInboxDraft): List<Long> {
        val activeScope = scope
        val student = requireNotNull(state.value.profile?.student_id)
        val server = serverUrl
        return requireNotNull(devicePortal).sendLmsMessage(student, draft).also {
            if (scope === activeScope && serverUrl == server) lmsInboxCacheChanged(server, student, true, emptyMap())
        }
    }

    suspend fun openLmsAttachment(attachment: LmsInboxAttachment) =
        requireNotNull(devicePortal).openLmsAttachment(requireNotNull(state.value.profile?.student_id), attachment)

    suspend fun downloadLmsAttachment(attachment: LmsInboxAttachment) =
        requireNotNull(devicePortal).downloadLmsAttachment(requireNotNull(state.value.profile?.student_id), attachment)

    private data class InboxReadKey<K>(val scope: CoroutineScope, val server: String, val student: String, val target: K)
    private val inboxPageReads = mutableMapOf<InboxReadKey<String?>, Deferred<LmsInboxPage>>()
    private val inboxConversationReads = mutableMapOf<InboxReadKey<Long>, Deferred<LmsInboxConversation>>()
    private var lastInboxListRead: TimeMark? = null

    suspend fun loadLmsInbox(nextPage: String?, previous: List<LmsInboxEntry> = emptyList()): LmsInboxPage =
        completeInboxRead(inboxPageReads, nextPage, finished = {
            if (nextPage == null) lastInboxListRead = inboxTimeSource.markNow()
        }) { student -> lmsInbox(student, nextPage, previous) }

    internal suspend fun loadLmsInboxAfterDetail(): LmsInboxPage? = withContext(Dispatchers.Main.immediate) {
        val student = state.value.profile?.student_id ?: return@withContext null
        val running = inboxPageReads[InboxReadKey(scope, serverUrl, student, null)]
        if (running != null) return@withContext running.await()
        if (lastInboxListRead?.elapsedNow()?.let { it < 1.minutes } == true) null else loadLmsInbox(null)
    }

    private suspend fun <K, T : Any> completeInboxRead(
        pending: MutableMap<InboxReadKey<K>, Deferred<T>>, target: K,
        finished: (T?) -> Unit = {},
        read: suspend DevicePortalClient.(String) -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val student = requireNotNull(state.value.profile?.student_id)
        val portal = requireNotNull(devicePortal)
        val activeScope = scope
        val server = serverUrl
        val key = InboxReadKey(activeScope, server, student, target)
        fun current() = !closed && scope === activeScope && serverUrl == server &&
            state.value.authenticated && state.value.profile?.student_id == student

        if (!current()) throw CancellationException()
        // Store the result in the account scope even if the screen stops awaiting it.
        val request = pending[key] ?: activeScope.async(start = CoroutineStart.LAZY) {
            var result: T? = null
            try {
                if (!current()) throw CancellationException()
                updateInboxReadTargets(activeScope, server, student)
                portal.read(student).also {
                    if (!current()) throw CancellationException()
                    result = it
                }
            } finally {
                pending.remove(key)
                if (current()) {
                    finished(result)
                    updateInboxReadTargets(activeScope, server, student)
                }
            }
        }.also { pending[key] = it }
        request.await()
    }

    private fun updateInboxReadTargets(activeScope: CoroutineScope, server: String, student: String) {
        val loading = buildSet<Long?> {
            if (inboxPageReads.keys.any { it.scope === activeScope && it.server == server && it.student == student }) add(null)
            inboxConversationReads.keys.forEach {
                if (it.scope === activeScope && it.server == server && it.student == student) add(it.target)
            }
        }
        mutableState.update { it.copy(lmsInboxReadTargets = loading) }
    }

    private val pendingPullRefreshes = mutableSetOf<Pair<CoroutineScope, Any>>()

    internal fun requestPullRefresh(
        target: Any,
        refreshing: (AppState) -> Boolean,
        relevant: (AppState) -> Boolean = { true },
        refresh: suspend () -> Unit,
    ): Boolean {
        val activeScope = scope
        val server = serverUrl
        val student = state.value.profile?.student_id
        val key = activeScope to target
        fun current(state: AppState) = !closed && scope === activeScope && serverUrl == server &&
            state.profile?.student_id == student && relevant(state)

        val active = state.value
        if (!current(active)) return false
        if (key in pendingPullRefreshes) return true
        if (!refreshing(active)) {
            activeScope.launch(start = CoroutineStart.UNDISPATCHED) { refresh() }
            return false
        }
        pendingPullRefreshes += key
        activeScope.launch {
            val ready = try {
                state.first { !current(it) || !refreshing(it) }
            } finally {
                pendingPullRefreshes.remove(key)
            }
            if (current(ready)) refresh()
        }
        return true
    }

    fun setLmsInboxBackgroundRefreshing(refreshing: Boolean) {
        mutableState.update { it.copy(lmsInboxBackgroundRefreshing = refreshing && it.authenticated) }
    }

    fun setLmsBackgroundReadTargets(server: String, student: String?, targets: Set<LmsRefreshTarget>) {
        if (serverUrl != server) return
        mutableState.update {
            if (it.profile?.student_id != student) it
            else it.copy(lmsBackgroundReadTargets = if (it.authenticated) targets else emptySet())
        }
    }

    fun lmsInboxCacheChanged(server: String, student: String, listChanged: Boolean, heads: Map<Long, LmsInboxHead>) {
        if (serverUrl != server) return
        mutableState.update {
            if (!it.authenticated || it.profile?.student_id != student) it
            else {
                val selected = it.requestedLmsConversation
                val head = selected?.let { id -> heads[id]?.let { value -> id to value } }
                it.copy(
                    lmsInboxCacheRevision = if (listChanged) it.lmsInboxCacheRevision + 1 else it.lmsInboxCacheRevision,
                    lmsInboxConversationHead = head ?: it.lmsInboxConversationHead,
                )
            }
        }
    }

    internal suspend fun cachedLmsInbox(): LmsInboxCache =
        state.value.profile?.student_id?.let { devicePortal?.cachedLmsInbox(it) } ?: LmsInboxCache()

    internal suspend fun cachedLmsInboxUnread(): LmsInboxUnreadSummary? =
        state.value.profile?.student_id?.let { devicePortal?.cachedLmsInboxUnread(it) }

    suspend fun loadLmsConversation(conversationId: Long): LmsInboxConversation =
        completeInboxRead(inboxConversationReads, conversationId, finished = { conversation ->
            val latest = conversation?.messages?.lastOrNull { !it.isSystemMessage }
            if (latest != null) mutableState.update {
                it.copy(lmsInboxReadPreview = conversationId to latest, lmsInboxCacheRevision = it.lmsInboxCacheRevision + 1)
            }
        }) { student -> lmsConversation(student, conversationId) }

    suspend fun cachedLmsConversation(conversationId: Long): CourseListSnapshot<LmsInboxConversation>? =
        state.value.profile?.student_id?.let { devicePortal?.cachedLmsConversation(it, conversationId) }

    suspend fun deleteLmsConversation(conversationId: Long): Boolean {
        val portal = requireNotNull(devicePortal)
        val student = requireNotNull(state.value.profile?.student_id)
        return scope.async { portal.deleteLmsConversation(student, conversationId) }.await()
    }

    suspend fun deleteLmsMessage(conversationId: Long, messageId: Long): LmsInboxMessageRemoval {
        val portal = requireNotNull(devicePortal)
        val student = requireNotNull(state.value.profile?.student_id)
        return scope.async { portal.deleteLmsMessage(student, conversationId, messageId) }.await()
    }

    fun loadLmsInvitations() {
        val portal = devicePortal ?: return
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        if (active.lmsInvitations.loading || active.lmsInvitations.respondingTo != null) return
        val server = serverUrl
        fun current() = !closed && serverUrl == server && state.value.authenticated && state.value.profile?.student_id == student
        mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(loading = true, error = null)) }
        scope.launch {
            try {
                val invitations = portal.courseInvitations(student)
                if (current()) mutableState.update { it.copy(lmsInvitations = LmsInvitations(items = invitations, loaded = true)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(error = e.userMessage())) }
            } finally {
                if (current()) mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(loading = false)) }
            }
        }
    }

    fun respondToLmsInvitation(invitation: LmsCourseInvitation, decision: LmsInvitationDecision) {
        val portal = devicePortal ?: return
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        if (active.lmsInvitations.loading || active.lmsInvitations.respondingTo != null ||
            invitation !in active.lmsInvitations.items) return
        val server = serverUrl
        fun current() = !closed && serverUrl == server && state.value.authenticated && state.value.profile?.student_id == student
        mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(respondingTo = invitation.enrollmentId, error = null)) }
        scope.launch {
            try {
                portal.respondToCourseInvitation(student, invitation, decision)
                if (!current()) return@launch
                fun addCourse(courses: List<LmsCourse>) =
                    if (courses.any { it.course_id == invitation.course.course_id }) courses else courses + invitation.course
                mutableState.update {
                    it.copy(
                        courses = if (decision == LmsInvitationDecision.Accept) addCourse(it.courses) else it.courses,
                        lmsInvitations = it.lmsInvitations.copy(items = it.lmsInvitations.items - invitation),
                    )
                }
                if (decision == LmsInvitationDecision.Accept) {
                    // Only persist membership after the LMS confirms the action.
                    portal.editLms(server, student) { it.copy(courses = addCourse(it.courses)) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(error = e.userMessage())) }
            } finally {
                if (current()) mutableState.update { it.copy(lmsInvitations = it.lmsInvitations.copy(respondingTo = null)) }
            }
        }
    }

    private val queuedLmsRefreshes = mutableSetOf<Pair<Long, LmsRefreshTarget>>()
    private val courseListLocks = mutableMapOf<LmsRefreshTarget, Mutex>()
    private val assignmentCommentSends = mutableSetOf<Triple<Long, Int, Long>>()

    private fun readLms(
        target: LmsRefreshTarget, stage: String, refresh: Boolean = false,
        read: suspend (server: String, student: String, current: () -> Boolean, onStep: (String) -> Unit, refresh: Boolean) -> Unit,
    ) {
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        val server = serverUrl
        val epoch = stateEpoch
        val refreshKey = epoch to target
        if (target in active.lmsRefreshStages) {
            if (refresh) queuedLmsRefreshes += refreshKey
            return
        }
        fun current() = !closed && epoch == stateEpoch && serverUrl == server &&
            state.value.authenticated && state.value.profile?.student_id == student
        fun progress(value: String) {
            if (current()) mutableState.update { it.copy(lmsRefreshStages = it.lmsRefreshStages + (target to value)) }
        }
        mutableState.update { it.copy(lmsRefreshStages = it.lmsRefreshStages + (target to stage),
            lmsRefreshErrors = it.lmsRefreshErrors - target) }
        scope.launch {
            try {
                read(server, student, ::current, ::progress, refresh)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) mutableState.update { it.copy(lmsRefreshErrors = it.lmsRefreshErrors + (target to e.userMessage())) }
            } finally {
                val queued = queuedLmsRefreshes.remove(refreshKey)
                if (current()) {
                    mutableState.update { it.copy(lmsRefreshStages = it.lmsRefreshStages - target) }
                    if (queued) readLms(target, stage, refresh = true, read = read)
                }
            }
        }
    }

    fun refreshLmsCourses() {
        val portal = devicePortal ?: return sync("lms", null)
        refreshLmsSnapshot(LmsRefreshTarget.Courses, "수강 과목 갱신 중…", refresh = true) { server, student, _, _ ->
            portal.refreshLmsCourses(server, student)
        }
    }

    fun refreshLmsTodo(selectedCourseIds: List<Int>) {
        val portal = devicePortal ?: return sync("lms", null)
        val favorites = state.value.favoriteCourseIds
        val courseIds = selectedCourseIds.filter { it in favorites }.toSet().ifEmpty { favorites }
        refreshLmsSnapshot(LmsRefreshTarget.Todo, "과제·퀴즈 확인 중…", refresh = true) { server, student, progress, _ ->
            portal.refreshLmsTodo(server, student, courseIds, progress)
        }
    }

    fun refreshLmsBoard(courseId: Int, category: PortalBoardCategory, refresh: Boolean = true) {
        val portal = devicePortal ?: return
        refreshLmsSnapshot(LmsRefreshTarget.Board(courseId, category), "${category.label} 갱신 중…", refresh) { server, student, _, forced ->
            val cached = localData(student)?.portal_boards
            if (forced || cached?.isFresh(courseId, category, Clock.System.now().toEpochMilliseconds()) != true) {
                portal.refreshLmsBoard(server, student, courseId, category)
            }
        }
    }

    private fun refreshLmsSnapshot(
        target: LmsRefreshTarget, stage: String, refresh: Boolean = false,
        read: suspend (server: String, student: String, onStep: (String) -> Unit, refresh: Boolean) -> Unit,
    ) = readLms(target, stage, refresh) { server, student, current, progress, forced ->
        val before = localData(student)
        try {
            read(server, student, progress, forced)
        } finally {
            if (current()) {
                val saved = localData(student)
                if (saved != null && saved != before) {
                    applyLocal(saved)
                    scope.launch {
                        if (current()) try {
                            localData(student)?.let { uploadLocal(it) }
                        } catch (e: ApiException) {
                            if (e.status == 401 && current()) handleServerUnauthorized() else throw e
                        }
                    }
                }
            }
        }
    }

    fun loadLmsCourse(courseId: Int, refresh: Boolean = false) {
        val portal = devicePortal ?: return
        readCachedLms(courseId, LmsRefreshTarget.Weekly(courseId), "주차별 학습 갱신 중…", refresh,
            cache = portal::cachedCourseContent, load = portal::courseContent) { value ->
            val updated = value.withKnownLearningDetails(lmsCourseContents[courseId])
            copy(lmsCourseContents = lmsCourseContents + (courseId to updated))
        }
    }

    fun loadLmsAssignments(courseId: Int, refresh: Boolean = false) {
        val portal = devicePortal ?: return
        readCachedLms(courseId, LmsRefreshTarget.Assignments(courseId), "과제 및 평가 갱신 중…", refresh,
            cache = portal::cachedCourseAssignments, load = portal::courseAssignments) { groups ->
            copy(lmsAssignmentGroups = lmsAssignmentGroups + (courseId to groups))
        }
    }

    internal suspend fun loadLmsAssignmentDetail(courseId: Int, assignmentId: Long): LmsAssignmentDetail =
        updateLmsAssignmentDetail(courseId, assignmentId) { server, student, course ->
            courseAssignmentDetail(server, student, course, assignmentId)
        }

    internal suspend fun loadLmsAssignmentComments(courseId: Int, assignmentId: Long): List<LmsAssignmentComment> =
        withAssignmentCommentAccess(courseId) { server, student -> courseAssignmentComments(server, student, courseId, assignmentId) }

    internal val classicQuizAvailable get() = devicePortal?.supportsClassicQuiz == true

    internal suspend fun classicQuiz(
        courseId: Int, assignmentId: Long, quizId: Long, request: LmsQuizRequest,
    ): LmsClassicQuiz = withContext(Dispatchers.Main.immediate) {
        val operation: suspend () -> LmsClassicQuiz = {
            val course = requireNotNull(state.value.courses.firstOrNull { it.course_id == courseId })
            withAssignmentCommentAccess(courseId) { server, student ->
                courseClassicQuiz(server, student, course, assignmentId, quizId, request)
            }.also { quiz ->
                if (quiz.submitted) mutableState.update { latest ->
                    val groups = latest.lmsAssignmentGroups[courseId] ?: return@update latest
                    val alreadyGraded = groups.any { group ->
                        group.assignments.any { it.id == assignmentId && it.submissionStatus == LmsSubmissionStatus.Graded }
                    }
                    if (alreadyGraded) latest else latest.copy(lmsAssignmentGroups = latest.lmsAssignmentGroups +
                        (courseId to groups.withAssignmentStatus(assignmentId, LmsSubmissionStatus.Submitted)))
                }
            }
        }
        if (request == LmsQuizRequest.Read) operation()
        else scope.async(start = CoroutineStart.UNDISPATCHED) { operation() }.await()
    }

    internal suspend fun saveQuizDraft(
        courseId: Int, quizId: Long, attempt: LmsQuizAttempt, questionId: Long, answer: JsonElement,
    ) = withContext(Dispatchers.Main.immediate) {
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            val course = requireNotNull(state.value.courses.firstOrNull { it.course_id == courseId })
            withAssignmentCommentAccess(courseId) { server, student ->
                saveClassicQuizDraft(server, student, course, quizId, attempt, questionId, answer)
            }
        }.await()
    }

    internal suspend fun sendLmsAssignmentComment(courseId: Int, assignmentId: Long, text: String): LmsAssignmentCommentResult =
        withContext(Dispatchers.Main.immediate) {
            scope.async(start = CoroutineStart.UNDISPATCHED) {
                val key = Triple(stateEpoch, courseId, assignmentId)
                require(assignmentCommentSends.add(key)) { "이미 코멘트를 보내고 있어요." }
                try {
                    withAssignmentCommentAccess(courseId) { server, student ->
                        sendCourseAssignmentComment(server, student, courseId, assignmentId, text)
                    }
                } finally {
                    assignmentCommentSends.remove(key)
                }
            }.await()
        }

    private suspend fun <T> withAssignmentCommentAccess(
        courseId: Int, request: suspend DevicePortalClient.(String, String) -> T,
    ): T =
        withContext(Dispatchers.Main.immediate) {
            val portal = requireNotNull(devicePortal)
            val student = requireNotNull(state.value.profile?.student_id)
            val server = serverUrl
            val epoch = stateEpoch
            fun current() = !closed && server == serverUrl && epoch == stateEpoch && state.value.authenticated &&
                state.value.profile?.student_id == student && state.value.courses.any { it.course_id == courseId }
            if (!current()) throw CancellationException()
            portal.request(server, student).also {
                if (!current()) throw CancellationException()
            }
        }

    internal suspend fun submitLmsAssignment(
        courseId: Int, assignmentId: Long, draft: LmsAssignmentDraft, onStep: (String) -> Unit,
    ): LmsAssignmentDetail = withContext(Dispatchers.Main.immediate) {
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            updateLmsAssignmentDetail(courseId, assignmentId) { server, student, course ->
                submitCourseAssignment(server, student, course, assignmentId, draft, onStep)
            }
        }.await()
    }

    private suspend fun updateLmsAssignmentDetail(
        courseId: Int, assignmentId: Long,
        request: suspend DevicePortalClient.(String, String, LmsCourse) -> LmsAssignmentDetail,
    ): LmsAssignmentDetail =
        withContext(Dispatchers.Main.immediate) {
            val portal = requireNotNull(devicePortal)
            val active = state.value
            val student = requireNotNull(active.profile?.student_id)
            val course = requireNotNull(active.courses.firstOrNull { it.course_id == courseId })
            val server = serverUrl
            val epoch = stateEpoch
            fun current() = !closed && server == serverUrl && epoch == stateEpoch && state.value.authenticated &&
                state.value.courses.any { it.course_id == courseId && it.term == course.term }
            val target = LmsRefreshTarget.Assignments(courseId)
            courseListLocks.getOrPut(target) { Mutex() }.withLock {
                if (!current()) throw CancellationException()
                val detail = portal.request(server, student, course)
                if (!current()) throw CancellationException()
                detail.assignment.submissionStatus?.let { status ->
                    mutableState.update { latest ->
                        val groups = latest.lmsAssignmentGroups[courseId] ?: return@update latest
                        latest.copy(lmsAssignmentGroups = latest.lmsAssignmentGroups +
                            (courseId to groups.withAssignmentStatus(assignmentId, status)))
                    }
                }
                detail
            }
        }

    internal suspend fun lmsAssignmentImage(courseId: Int, url: String): ByteArray =
        requireNotNull(devicePortal).courseAssignmentImage(requireNotNull(state.value.profile?.student_id), courseId, url)

    internal suspend fun downloadLmsAssignmentFile(courseId: Int, url: String) =
        requireNotNull(devicePortal).downloadCourseAssignmentFile(requireNotNull(state.value.profile?.student_id), courseId, url)

    fun loadLmsAnnouncements(courseId: Int, refresh: Boolean = false) {
        val portal = devicePortal ?: return
        readCachedLms(courseId, LmsRefreshTarget.Announcements(courseId), "과목 공지 갱신 중…", refresh,
            cache = portal::cachedCourseAnnouncements, load = portal::courseAnnouncements) { notices ->
            copy(lmsCourseAnnouncements = lmsCourseAnnouncements + (courseId to notices))
        }
    }

    internal fun refreshLmsAssignmentStatus(courseId: Int, assignmentId: Long) =
        refreshCourseItem(courseId, LmsRefreshTarget.Assignments(courseId),
            load = { server, student, course -> refreshCourseAssignmentStatus(server, student, course, assignmentId) }) { status ->
            val groups = lmsAssignmentGroups[courseId] ?: return@refreshCourseItem this
            copy(lmsAssignmentGroups = lmsAssignmentGroups + (courseId to groups.withAssignmentStatus(assignmentId, status)))
        }

    internal fun refreshLmsVideoStatus(courseId: Int, moduleItemId: Long) =
        refreshCourseItem(courseId, LmsRefreshTarget.Weekly(courseId),
            load = { server, student, course -> refreshCourseVideoStatus(server, student, course, moduleItemId) }) { item ->
            val content = lmsCourseContents[courseId] ?: return@refreshCourseItem this
            copy(lmsCourseContents = lmsCourseContents + (courseId to content.withVideoStatus(item)))
        }

    private fun <T : Any> refreshCourseItem(
        courseId: Int, target: LmsRefreshTarget,
        load: suspend DevicePortalClient.(String, String, LmsCourse) -> T?, apply: AppState.(T) -> AppState,
    ) {
        val portal = devicePortal ?: return
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        val course = active.courses.firstOrNull { it.course_id == courseId } ?: return
        val server = serverUrl
        val epoch = stateEpoch
        fun current() = !closed && server == serverUrl && epoch == stateEpoch &&
            state.value.courses.any { it.course_id == courseId && it.term == course.term }
        scope.launch {
            try {
                courseListLocks.getOrPut(target) { Mutex() }.withLock {
                    if (!current()) return@withLock
                    val result = portal.load(server, student, course) ?: return@withLock
                    if (current()) mutableState.update { it.apply(result) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the last confirmed status on the list. */ }
        }
    }

    private fun <T> readCachedLms(
        courseId: Int, target: LmsRefreshTarget, stage: String, refresh: Boolean,
        cache: suspend (String, String, LmsCourse) -> CourseListSnapshot<T>?,
        load: suspend (String, Int) -> T,
        apply: AppState.(T) -> AppState,
    ) {
        val course = state.value.courses.firstOrNull { it.course_id == courseId } ?: return
        readLms(target, stage, refresh) { server, student, current, _, forced ->
            courseListLocks.getOrPut(target) { Mutex() }.withLock {
                fun activeCourse() = current() && state.value.courses.any { it.course_id == courseId && it.term == course.term }
                if (!activeCourse()) return@withLock
                val saved = cache(server, student, course)
                if (!activeCourse()) return@withLock
                if (saved != null) {
                    mutableState.update { it.apply(saved.value) }
                    if (!forced && saved.observation.isFresh(Clock.System.now().toEpochMilliseconds())) return@withLock
                }
                val result = load(student, courseId)
                if (activeCourse()) mutableState.update { it.apply(result) }
            }
        }
    }

    fun consumeScreenRequest() { mutableState.update { it.copy(requestedScreen = null) } }

    fun openPushedNotice(id: Long) {
        if (id <= 0 || !state.value.authenticated) return
        pushedNoticeJob?.cancel()
        pushedNoticeJob = null
        mutableState.update { it.copy(requestedScreen = "notices", pushedNoticeId = id,
            pushedNotice = null, pushedNoticeError = null) }
        loadPushedNotice()
    }

    fun dismissPushedNotice() {
        pushedNoticeJob?.cancel()
        mutableState.update { it.copy(pushedNoticeId = null, pushedNotice = null, pushedNoticeError = null) }
    }

    private fun loadPushedNotice() {
        val current = state.value
        val id = current.pushedNoticeId ?: return
        if (!current.knuServerConnected || current.pushedNotice != null || current.pushedNoticeError != null ||
            pushedNoticeJob?.isActive == true) return
        pushedNoticeJob = scope.launch {
            try {
                val notice = api.notice(id)
                mutableState.update { if (it.pushedNoticeId == id) it.copy(pushedNotice = notice) else it }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutableState.update { if (it.pushedNoticeId == id) it.copy(pushedNoticeError = e.userMessage()) else it }
            }
        }
    }

    private suspend fun reconcileDeviceAcademic(student: String, pull: Boolean, verifyServer: Boolean = false) = academicReconcileMutex.withLock {
        val native = devicePortal ?: return@withLock
        val server = serverUrl
        val token = api.store.token ?: return@withLock
        fun current() = !closed && serverUrl == server && api.store.token == token && state.value.profile?.student_id == student
        if (!current()) return@withLock
        if (state.value.profile?.academic_sync != true || !state.value.knuServerConnected) {
            if (!verifyServer || !knuProfile().academic_sync || !current()) return@withLock
        }
        val sent = native.cached(server, student)?.pendingAcademicUpload()
        if (sent == null && !pull) return@withLock
        val snapshot = api.academicSnapshot(sent)
        currentCoroutineContext().ensureActive()
        if (current()) native.updateAcademicCache(server, student) { it.reconcileAcademic(snapshot, sent) }?.let(::applyLocal)
    }

    private fun startDeviceAcademicWatch() {
        val active = state.value
        if (devicePortal == null || !foreground || !active.knuServerConnected || deviceAcademicWatch?.isActive == true) return
        val student = active.profile?.takeIf { it.academic_sync }?.student_id ?: return
        val server = serverUrl
        val token = api.store.token ?: return
        fun current() = !closed && foreground && serverUrl == server && api.store.token == token &&
            state.value.profile?.student_id == student
        deviceAcademicWatch = scope.launch {
            var retry = 1000L
            while (current()) {
                try {
                    api.watchAcademicChanges {
                        if (!current()) throw CancellationException()
                        reconcileDeviceAcademic(student, pull = true)
                        retry = 1000L
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ApiException && e.status == 401 && current()) {
                        handleServerUnauthorized()
                        return@launch
                    }
                }
                if (current()) delay(retry)
                retry = (retry * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun uploadLocal(value: DevicePortalData) = deviceUploadMutex.withLock {
        if (value.synced_at <= 0 || api.store.token.isNullOrBlank()) return@withLock
        val token = api.store.token
        try {
            reconcileDeviceAcademic(value.student_id, pull = false)
            if (api.store.token != token || value.name.isBlank() || value.major.isBlank()) return@withLock
            api.saveDevicePortal(value)
            if (api.store.token != token) return@withLock
            mutableState.update { if (it.schoolSyncFailed || it.manualAcademicSyncStage != null || it.academicSectionStages.isNotEmpty()) it
                else it.copy(academicSyncIssue = value.warnings.takeIf { w -> w.isNotEmpty() }?.joinToString("\n")) }
        } catch (e: CancellationException) { throw e }
        catch (e: Throwable) {
            if (api.store.token != token) return@withLock
            if (e is ApiException && e.status == 401) throw e
            mutableState.update { if (it.schoolSyncFailed || it.manualAcademicSyncStage != null || it.academicSectionStages.isNotEmpty()) it
                else it.copy(academicSyncIssue = (value.warnings + "학사정보는 휴대폰에 저장했습니다. 서버 반영은 연결 후 다시 시도합니다.").joinToString("\n")) }
        }
    }

    private fun refreshDeviceAcademic(native: DevicePortalClient, student: String, section: PortalAcademicSection) {
        val key = section.name
        if (key in state.value.academicSectionStages) return
        if (devicePortalJob?.isActive == true || state.value.schoolReconnectKind != null) {
            startDevicePortalSync(student, null, section = section)
            return
        }
        val server = serverUrl
        val epoch = stateEpoch
        fun current() = !closed && epoch == stateEpoch && serverUrl == server &&
            state.value.authenticated && state.value.profile?.student_id == student
        fun progress(step: String) {
            if (current()) mutableState.update { it.copy(academicSectionStages = it.academicSectionStages + (key to step)) }
        }
        progress("학교 연결 중…")
        scope.launch {
            var saved = false
            try {
                val result = native.synchronizeAcademic(student, section, ::progress)
                if (!current()) return@launch
                if (result.student_id != student) throw SchoolPortalLoginRequired("학교 계정과 앱에 연결된 학번이 다릅니다.")
                applyLocal(native.saveAcademicSync(server, result))
                saved = true
                mutableState.update { it.copy(schoolSyncFailed = it.schoolReconnectKind != null,
                    academicSyncIssue = result.warnings.takeIf { warnings -> warnings.isNotEmpty() }?.joinToString("\n")
                        ?: it.academicSyncIssue.takeIf { _ -> it.schoolReconnectKind != null }) }
            } catch (cancelled: CancellationException) {
                if (!isActive || !current()) throw cancelled
                mutableState.update { it.copy(schoolSyncFailed = true, academicSyncIssue = "학교 연결이 중단되었습니다.") }
            } catch (error: Exception) {
                if (current()) mutableState.update { it.copy(schoolSyncFailed = true, academicSyncIssue = error.userMessage(),
                    schoolReconnectKind = key.takeIf { error is SchoolPortalLoginRequired } ?: it.schoolReconnectKind) }
            } finally {
                if (current()) mutableState.update { it.copy(academicSectionStages = it.academicSectionStages - key) }
            }
            if (saved && current()) {
                if (api.store.token.isNullOrBlank()) maintainKnuConnection()
                else try { native.cached(server, student)?.let { uploadLocal(it) } }
                catch (error: ApiException) {
                    if (error.status == 401 && current()) handleServerUnauthorized() else throw error
                }
            }
        }
    }

    private fun startDevicePortalSync(
        studentId: String, password: String?, kind: String = "portal", section: PortalAcademicSection? = null,
        reconnect: Boolean = false, rerunActive: Boolean = false, initialLogin: DevicePortalLogin? = null,
    ) {
        val native = devicePortal ?: return
        val request = DeviceSyncRequest(kind, section, password, reconnect, initialLogin)
        if (reconnect) {
            deviceSyncQueue.removeAll { it.key == request.key }
            deviceSyncQueue.addFirst(request)
        } else {
            if ((!rerunActive && state.value.manualAcademicSyncKind == request.key) || deviceSyncQueue.any { it.key == request.key }) return
            deviceSyncQueue.addLast(request)
        }
        mutableState.update { it.copy(queuedSchoolSyncKinds = deviceSyncQueue.map { request -> request.key }.toSet()) }
        if (devicePortalJob?.isActive == true || (state.value.schoolReconnectKind != null && !reconnect)) return
        val server = serverUrl
        fun sameSession() = !closed && serverUrl == server && state.value.authenticated && state.value.profile?.student_id == studentId
        devicePortalJob = scope.launch {
            fun current() = isActive && sameSession()
            val progress: (String) -> Unit = { step ->
                if (current()) mutableState.update { it.copy(manualAcademicSyncStage = step) }
            }
            var locallyUpdated = false
            fun publish(saved: DevicePortalData) {
                applyLocal(saved)
                locallyUpdated = true
                mutableState.update { it.copy(schoolSyncFailed = false,
                    academicSyncIssue = saved.warnings.takeIf { warnings -> warnings.isNotEmpty() }?.joinToString("\n")) }
            }
            fun merged(result: DevicePortalData): DevicePortalData {
                if (result.student_id != studentId) throw SchoolPortalLoginRequired("학교 계정과 앱에 연결된 학번이 다릅니다.")
                val cached = native.cached(server, studentId)
                return result.retaining(cached).copy(synced_at = maxOf(result.synced_at, (cached?.synced_at ?: 0) + 1))
            }
            fun savePartial(result: DevicePortalData) {
                if (!current()) return
                if (result.student_id != studentId) throw SchoolPortalLoginRequired("학교 계정과 앱에 연결된 학번이 다릅니다.")
                publish(native.saveAcademicSync(server, result))
            }
            fun beginNext(stage: String): DeviceSyncRequest = deviceSyncQueue.removeFirst().also { work ->
                mutableState.update { it.copy(manualAcademicSyncKind = work.key, schoolReconnectKind = null,
                    queuedSchoolSyncKinds = deviceSyncQueue.map { queued -> queued.key }.toSet(),
                    manualAcademicSyncStage = stage, academicSyncIssue = null, error = null, message = null) }
            }
            while (current() && deviceSyncQueue.isNotEmpty()) {
                var work = beginNext("학교 연결 중…")
                var credentialsUpdated = !work.reconnect
                try {
                    if (work.reconnect) {
                        val password = requireNotNull(work.password)
                        val login = native.reauthenticate(studentId, password, progress)
                        if (!current()) return@launch
                        if (login.studentId != studentId) throw SchoolPortalLoginRequired("학교 계정과 앱에 연결된 학번이 다릅니다.")
                        if (server.isNotBlank() || !native.supportsCanvasTokens) {
                            progress("KNU 서버에 새 비밀번호 저장 중…")
                            replaceSchoolCredentials(server, login, password)
                        }
                        native.ensureCanvasToken(studentId, progress)
                        if (!current()) return@launch
                        credentialsUpdated = true
                        mutableState.update { it.copy(schoolSyncFailed = false, academicSyncIssue = null) }
                        if (work.kind == PORTAL_RECONNECT_ONLY) {
                            maintainKnuConnection()
                            continue
                        }
                    }
                    if (work.kind == "profile") {
                        val saved = localData(studentId) ?: continue
                        if (!foreground || !saved.needsSchoolProfileRefresh(schoolClock.now())) continue
                        native.synchronizeProfile(studentId, work.password, progress)?.let(::savePartial)
                    } else if (work.kind == "screen") {
                        val section = requireNotNull(work.section)
                        if (!foreground || visibleAcademicSection != section) continue
                        val before = localData(studentId) ?: continue
                        if (academicFieldsOnOpen(before, section).isEmpty()) continue
                        pullAcademicBeforeRecovery(studentId)
                        if (!current()) return@launch
                        if (!foreground || visibleAcademicSection != section) continue
                        val saved = localData(studentId) ?: continue
                        val fields = academicFieldsOnOpen(saved, section)
                        if (fields.isNotEmpty()) {
                            val timetableCheck = TimetableTerm.regularTermAt(schoolClock.now())
                                .takeIf { AcademicField.Timetable in fields && timetableDefaultNeedsCheck(saved, it) }
                            val result = native.recoverSchoolData(saved, fields, false, work.password, progress, ::savePartial)
                            savePartial(result)
                            if (timetableCheck != null && AcademicField.Timetable in result.academic_observations) {
                                checkedDefaultTimetableFor = timetableCheck
                            }
                        }
                    } else if (work.section != null) {
                        val completed = mutableSetOf<PortalAcademicSection>()
                        native.synchronizeAcademicBatch(studentId, work.section, nextSection = {
                            val queued = deviceSyncQueue.firstOrNull()
                            if (current() && queued?.section != null && queued.kind != "screen" && !queued.reconnect && queued.section !in completed) {
                                work = beginNext("다음 학사정보 확인 중…")
                                work.section
                            } else null
                        }, onStep = progress, onSection = { finished, result ->
                            if (current()) {
                                savePartial(result)
                                if (finished != null) completed.add(finished)
                            }
                        }, password = work.password)
                    } else {
                        val result = when (work.kind) {
                            "lms" -> {
                                val previous = localData(studentId) ?: DevicePortalData(studentId, state.value.profile?.name.orEmpty(),
                                    state.value.profile?.major.orEmpty(), state.value.profile?.year ?: 0, synced_at = 0)
                                native.synchronizeLms(previous, work.password, progress)
                            }
                            "all" -> {
                                val before = localData(studentId) ?: continue
                                val missing = before.missingAcademicFields()
                                val currentTerm = TimetableTerm.regularTermAt(schoolClock.now())
                                if (missing.isNotEmpty() || hasOlderDefaultTimetable(before, currentTerm)) {
                                    pullAcademicBeforeRecovery(studentId)
                                }
                                if (!current()) return@launch
                                val saved = localData(studentId) ?: continue
                                val fields = saved.staleAcademicFields(missing, schoolClock.now().toEpochMilliseconds()).toMutableSet()
                                if (hasOlderDefaultTimetable(saved, currentTerm)) fields.add(AcademicField.Timetable)
                                val lmsMissing = saved.lms == null
                                val prepareLms: (suspend (suspend () -> Unit) -> Unit)? = work.initialLogin?.let { login ->
                                    { verifyCanvas ->
                                        restoreCanvasOnLogin(native, login)
                                        verifyCanvas()
                                        if (current()) maintainKnuConnection(login, work.password)
                                    }
                                }
                                if (fields.isEmpty() && !lmsMissing && prepareLms == null) continue
                                native.recoverSchoolData(saved, fields, lmsMissing, work.password, progress, ::savePartial, prepareLms)
                            }
                            else -> native.synchronize(studentId, work.password, progress)
                        }
                        if (!current()) return@launch
                        val value = merged(result)
                        if (work.kind == "lms") {
                            progress("새 LMS 알림 확인 중…")
                            native.saveLmsSync(server, value)
                            if (!current()) return@launch
                            publish(native.cached(server, studentId) ?: value)
                        } else {
                            publish(native.saveAcademicSync(server, result, scheduleLms = true))
                        }
                    }
                } catch (e: CancellationException) {
                    if (!current()) throw e
                    mutableState.update { it.copy(schoolSyncFailed = true, academicSyncIssue = "학교 연결이 중단되었습니다.",
                        schoolReconnectKind = work.key.takeUnless { credentialsUpdated } ?: it.schoolReconnectKind) }
                    if (!credentialsUpdated) break
                } catch (e: Exception) {
                    if (!current()) return@launch
                    val reconnect = !credentialsUpdated || e is SchoolPortalLoginRequired
                    mutableState.update { it.copy(schoolSyncFailed = true, academicSyncIssue = e.userMessage(),
                        schoolReconnectKind = work.key.takeIf { reconnect } ?: it.schoolReconnectKind) }
                    if (reconnect) break
                } finally {
                    if (current()) {
                        mutableState.update { it.copy(manualAcademicSyncStage = null, manualAcademicSyncKind = null) }
                        work.initialLogin?.let { maintainKnuConnection(it, work.password) }
                    }
                }
            }
            if (current() && locallyUpdated) scope.launch upload@{
                if (!sameSession()) return@upload
                if (api.store.token.isNullOrBlank()) maintainKnuConnection()
                else try {
                    localData(studentId)?.let { uploadLocal(it) }
                } catch (e: ApiException) {
                    if (e.status == 401 && sameSession()) handleServerUnauthorized()
                    else throw e
                }
            }
        }
    }

    fun schoolPasswordRejected(server: String, student: String) {
        if (closed || server != serverUrl) return
        mutableState.update {
            if (!it.authenticated || it.profile?.student_id != student) it
            else it.copy(schoolSyncFailed = true, academicSyncIssue = SchoolPasswordMismatchMessage,
                schoolReconnectKind = it.schoolReconnectKind ?: it.manualAcademicSyncKind ?: PORTAL_RECONNECT_ONLY)
        }
    }

    fun reconnectSchoolPortal(studentId: String, password: String) {
        val active = state.value
        val target = active.schoolReconnectKind ?: return
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        if (studentId.trim() != student || password.isEmpty()) return
        val section = PortalAcademicSection.entries.firstOrNull { it.name == target }
        startDevicePortalSync(student, password, if (section == null) target else "portal", section, reconnect = true)
    }

    init {
        if (state.value.authenticated) {
            loadInterestSettings()
            restoreNoticeAlerts()
            if (devicePortal != null) maintainKnuConnection()
            else {
                refresh()
                retryInitialConnection()
            }
        }
    }

    private suspend fun replaceSchoolCredentials(server: String, login: DevicePortalLogin, password: String) {
        schoolCredentialsJob?.cancelAndJoin()
        val previousToken = api.store.token
        val session = MemorySessionStore(server).apply { token = previousToken }
        val capturedApi = KnuApi(api.client, session)
        suspend fun refreshToken() {
            session.token = capturedApi.deviceLogin(login.studentId, login.lmsCookie).takeIf { it.isNotBlank() }
                ?: error("KNU 서버 로그인 세션을 확인하지 못했습니다.")
        }
        try {
            if (session.token.isNullOrBlank()) refreshToken()
            val linked = try { capturedApi.linkSchoolCredentials(password, replace = true) }
            catch (error: ApiException) {
                if (error.status != 401 || session.token != previousToken) throw error
                refreshToken()
                capturedApi.linkSchoolCredentials(password, replace = true)
            }
            check(linked)
            currentCoroutineContext().ensureActive()
            if (server != serverUrl || state.value.profile?.student_id != login.studentId) throw CancellationException()
            if (api.store.token == previousToken) api.store.token = session.token
            schoolCredentialsSession = api.store.token
            schoolCredentialsCheckedAt = Clock.System.now().toEpochMilliseconds()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw SchoolPortalLoginRequired("학교 로그인은 완료했지만 KNU 서버에 새 비밀번호를 저장하지 못했습니다. 연결을 확인한 뒤 다시 시도해 주세요.")
        }
    }

    private fun linkSchoolCredentials(studentId: String, enteredPassword: String? = null) {
        val native = devicePortal ?: return
        val server = serverUrl
        val token = api.store.token ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        if (enteredPassword == null && (schoolCredentialsJob?.isActive == true ||
                schoolCredentialsSession == token && now - schoolCredentialsCheckedAt in 0 until 3_600_000)) return
        schoolCredentialsJob?.cancel()
        schoolCredentialsSession = token
        schoolCredentialsCheckedAt = now
        schoolCredentialsJob = scope.launch {
            val password = enteredPassword ?: native.savedSchoolPassword(server, studentId) ?: return@launch
            if (server != serverUrl || token != api.store.token) return@launch
            val session = MemorySessionStore(server).apply { this.token = token }
            val capturedApi = KnuApi(api.client, session)
            try {
                if (enteredPassword != null || !capturedApi.schoolCredentialsLinked()) {
                    capturedApi.linkSchoolCredentials(password, replace = enteredPassword != null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Local school use and the chat's cached data remain available.
                // Retry transient connection failures on the normal connection loop.
                if (server == serverUrl && token == api.store.token && (e !is ApiException || e.status >= 500)) {
                    schoolCredentialsCheckedAt = Clock.System.now().toEpochMilliseconds() - 3_540_000
                }
            }
        }
    }

    private suspend fun refreshCanvasToken(server: String, student: String) {
        val native = devicePortal ?: return
        if (!native.supportsCanvasTokens || !server.startsWith("https://")) return
        val knuToken = api.store.token ?: return
        val candidate = native.canvasAccessToken(student)
        val capturedApi = KnuApi(api.client, MemorySessionStore(server).apply { token = knuToken })
        val selected = capturedApi.syncCanvasToken(candidate)
        currentCoroutineContext().ensureActive()
        if (server == serverUrl && knuToken == api.store.token) {
            native.replaceCanvasToken(student, candidate, selected)
        }
    }

    private suspend fun restoreCanvasOnLogin(native: DevicePortalClient, login: DevicePortalLogin) {
        val server = serverUrl
        if (!native.supportsCanvasTokens || !server.startsWith("https://")) return
        withTimeoutOrNull(5_000) {
            try {
                val token = api.deviceLogin(login.studentId, login.lmsCookie)
                ensureActive()
                if (server != serverUrl || token.isBlank()) return@withTimeoutOrNull
                api.store.token = token
                refreshCanvasToken(server, login.studentId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // School login can finish with an unavailable or older KNU server.
            }
        }
    }

    private fun maintainKnuConnection(initialLogin: DevicePortalLogin? = null, enteredPassword: String? = null) {
        val native = devicePortal ?: return
        if (closed || serverUrl.isBlank() || !state.value.authenticated || connectionRetryJob?.isActive == true) return
        connectionRetryJob = scope.launch {
            var proof = initialLogin
            var password = enteredPassword
            var retryMillis = 5000L
            var lastCanvasSync = 0L
            var lastCanvasToken: CanvasAccessToken? = null
            do {
                var verifyingSchoolSession = false
                try {
                    if (api.store.token.isNullOrBlank()) {
                        val student = state.value.profile?.student_id ?: return@launch
                        val cookie = proof?.takeIf { it.studentId == student }?.lmsCookie ?: native.lmsSessionCookie()
                        proof = null
                        verifyingSchoolSession = true
                        val canvas = native.canvasAccessToken(student).takeIf { serverUrl.startsWith("https://") }
                        suspend fun canvasLogin(): String = canvas?.let { api.canvasLogin(student, it) }
                            ?: throw ApiException(401, "LMS를 다시 동기화하면 KNU 서버에 연결할 수 있어요.")
                        val token = if (cookie.isNullOrBlank()) canvasLogin() else try {
                            api.deviceLogin(student, cookie)
                        } catch (e: ApiException) {
                            if (e.status != 401 || canvas == null) throw e
                            canvasLogin()
                        }
                        require(token.isNotBlank()) { "서버에서 로그인 토큰을 받지 못했습니다." }
                        ensureActive()
                        api.store.token = token
                        verifyingSchoolSession = false
                    }
                    state.value.profile?.student_id?.let { student ->
                        val now = Clock.System.now().toEpochMilliseconds()
                        if (native.supportsCanvasTokens && (now - lastCanvasSync >= 300_000 ||
                                native.canvasAccessToken(student) != lastCanvasToken)) {
                            try {
                                refreshCanvasToken(serverUrl, student)
                                lastCanvasToken = native.canvasAccessToken(student)
                                lastCanvasSync = now
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                // An older server or a temporary school error does not block KNU access.
                                lastCanvasSync = now
                                lastCanvasToken = native.canvasAccessToken(student)
                            }
                        }
                        linkSchoolCredentials(student, password)
                    }
                    password = null
                    if (state.value.knuServerConnected) {
                        startDeviceAcademicWatch()
                        syncInterestSettings(api.interestSettings(timeoutMillis = 10000))
                        if (devicePortalJob?.isActive != true && state.value.academicSectionStages.isEmpty()) localData()?.let { uploadLocal(it) }
                    } else {
                        loadAll()
                        startHistorySync()
                    }
                    retryMillis = 5000L
                } catch (e: CancellationException) { throw e }
                catch (e: Throwable) {
                    val unauthorized = e is ApiException && e.status == 401
                    if (unauthorized && !verifyingSchoolSession) {
                        handleServerUnauthorized()
                        if (!state.value.authenticated) return@launch
                    }
                    mutableState.update { it.copy(knuServerConnected = false,
                        knuConnectionIssue = if (unauthorized && verifyingSchoolSession)
                            "학교 LMS 세션을 확인할 수 없어요. LMS를 다시 동기화해 주세요." else null) }
                }
                if (!foreground) return@launch
                delay(if (state.value.knuServerConnected) 30000L else retryMillis)
                retryMillis = (retryMillis * 2).coerceAtMost(30000L)
            } while (isActive && foreground && state.value.authenticated)
        }
    }

    private fun handleServerUnauthorized() {
        if (devicePortal != null && localData() != null) {
            api.store.token = null
            deviceAcademicWatch?.cancel(); deviceAcademicWatch = null
            state.value.profile?.student_id?.let(api::clearDevicePortalUpload)
            mutableState.update { it.copy(knuServerConnected = false, codexLogin = null,
                homeLoading = false, noticesLoading = false, noticesRefreshing = false, universityLoading = false,
                universityRefreshing = false, universityDocumentLoadingId = null) }
            maintainKnuConnection()
        } else {
            resetSession()
            mutableState.value = AppState(error = "세션이 만료되었습니다. 다시 로그인해주세요.")
        }
    }

    /** A USB reverse or a local server can come up just after the app process. */
    private fun retryInitialConnection() {
        connectionRetryJob?.cancel()
        connectionRetryJob = scope.launch {
            delay(1500)
            if (!closed && state.value.authenticated && !state.value.busy && state.value.error != null) refresh()
        }
    }

    private fun action(chatTurn: Boolean = false, block: suspend () -> Unit) {
        if (state.value.busy) return
        val actionEpoch = ++stateEpoch // Discard an older background read, even after this action completes.
        mutableState.update { it.copy(busy = true, error = null, message = null,
            chatOutput = if (chatTurn) ChatOutput() else null) }
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (closed || actionEpoch != stateEpoch) return@launch
                if (e is ApiException && e.status == 401) {
                    handleServerUnauthorized()
                } else mutableState.update { it.copy(error = e.userMessage()) }
            } finally {
                if (!closed && actionEpoch == stateEpoch) {
                    mutableState.update { it.copy(busy = false, chatOutput = null) }
                    startHistorySync()
                    startAcademicSync()
                }
            }
        }
    }

    private suspend fun pullAcademicBeforeRecovery(student: String) {
        if (serverUrl.isBlank() || api.store.token.isNullOrBlank()) return
        try {
            withTimeoutOrNull(3_000L) { reconcileDeviceAcademic(student, pull = true, verifyServer = true) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A school read can proceed when the KNU server is unavailable.
        }
    }

    fun schoolNetworkRestored() {
        if (foreground) {
            mutableState.update { it.copy(lmsInboxRefreshRevision = it.lmsInboxRefreshRevision + 1) }
            resumeIncompleteSchoolSync(rerunActive = true)
            refreshProfileAroundSemesterStart()
            visibleAcademicSection?.let(::refreshAcademicOnOpen)
        }
    }

    private fun refreshProfileAroundSemesterStart() {
        if (closed || state.value.schoolReconnectKind != null) return
        val saved = localData() ?: return
        if (AcademicField.Profile !in saved.missingAcademicFields() && saved.needsSchoolProfileRefresh(schoolClock.now())) {
            startDevicePortalSync(saved.student_id, null, "profile")
        }
    }

    private fun resumeIncompleteSchoolSync(rerunActive: Boolean = false) {
        val active = state.value
        if (closed || active.schoolReconnectKind != null || active.academicSectionStages.isNotEmpty()) return
        val saved = localData() ?: return
        if (saved.lms == null || saved.missingAcademicFields().isNotEmpty() ||
            hasOlderDefaultTimetable(saved, TimetableTerm.regularTermAt(schoolClock.now()))
        ) {
            startDevicePortalSync(saved.student_id, null, "all", rerunActive = rerunActive)
        }
    }

    fun setForeground(active: Boolean) {
        if (active && !foreground) {
            mutableState.update { it.copy(lmsInboxRefreshRevision = it.lmsInboxRefreshRevision + 1) }
        }
        foreground = active
        if (!active) {
            historyJob?.cancel(); historyJob = null
            academicSyncJob?.cancel(); academicSyncJob = null
            deviceAcademicWatch?.cancel(); deviceAcademicWatch = null
            homeRefreshJob?.cancel(); homeRefreshJob = null
            return
        }
        if (devicePortal != null) {
            resumeIncompleteSchoolSync(rerunActive = true)
            refreshProfileAroundSemesterStart()
            visibleAcademicSection?.let(::refreshAcademicOnOpen)
            maintainKnuConnection()
            startDeviceAcademicWatch()
        }
        startHistorySync()
        startAcademicSync(checkStatus = true)
        startHomeRefresh()
        if (devicePortal == null && state.value.authenticated && state.value.error != null) retryInitialConnection()
    }

    /** The home candidate list is checked only while the user can see the home screen. */
    fun setHomeVisible(visible: Boolean) {
        homeVisible = visible
        if (!visible) {
            homeRefreshJob?.cancel()
            homeRefreshJob = null
        } else startHomeRefresh()
    }

    private fun startHomeRefresh() {
        if (closed || !foreground || !homeVisible || !state.value.authenticated ||
            !state.value.knuServerConnected || homeRefreshJob?.isActive == true) return
        val token = api.store.token
        val server = serverUrl
        homeRefreshJob = scope.launch {
            fun current() = isActive && !closed && foreground && homeVisible && state.value.authenticated &&
                state.value.knuServerConnected && token == api.store.token && server == serverUrl
            while (current()) {
                try {
                    refreshHomeData(::current)
                } catch (error: CancellationException) { throw error }
                catch (error: Throwable) {
                    if (!current()) return@launch
                    if (error is ApiException && error.status == 401) {
                        handleServerUnauthorized()
                        return@launch
                    }
                    // Preserve the shown candidates during a transient connection retry.
                }
                delay(HOME_REFRESH_INTERVAL_MILLIS)
            }
        }
    }
    fun setChatVisible(visible: Boolean) {
        chatVisible = visible
        if (!visible) { historyJob?.cancel(); historyJob = null }
        else startHistorySync()
    }
    fun setChatDraftActive(active: Boolean) { chatDraftActive = active }

    private fun startAcademicSync(checkStatus: Boolean = false) {
        if (devicePortal != null || closed || !foreground || !state.value.authenticated || academicSyncJob?.isActive == true) return
        if (!checkStatus && !academicRefreshPending && state.value.profile?.portal_syncing != true) return
        academicSyncJob = scope.launch {
            var waitMillis = 2000L
            while (isActive && foreground && state.value.authenticated) {
                if (state.value.busy) { delay(2000); continue }
                val epoch = stateEpoch
                val token = api.store.token
                val server = serverUrl
                fun stillCurrent() = !closed && foreground && epoch == stateEpoch && token == api.store.token &&
                    server == serverUrl && state.value.authenticated && !state.value.busy
                try {
                    val profile = api.profile(timeoutMillis = 15000)
                    if (!stillCurrent()) { delay(2000); continue }
                    loadInterestSettings(profile.student_id)
                    syncInterestSettings(profile.interest_settings)
                    if (profile.portal_syncing) academicRefreshPending = true
                    if (academicRefreshPending && !profile.portal_syncing) {
                        // Refresh only school data; preserve chat, filters and model selections.
                        refreshHomeData(::stillCurrent)
                        val timetable = api.timetable()
                        val portal = api.portal()
                        val tasks = api.tasks()
                        val courses = api.courses()
                        if (!stillCurrent()) { delay(2000); continue }
                        val local = localData(profile.student_id)
                        mutableState.update { it.copy(profile = localProfile(profile), timetable = local?.timetable ?: timetable.timetable,
                            portal = local?.portal() ?: portal, tasks = local?.lms?.tasks ?: tasks.tasks, courses = local?.lms?.courses ?: courses.courses,
                            academicSyncIssue = if (devicePortal == null) null else it.academicSyncIssue) }
                        academicRefreshPending = false
                        return@launch
                    }
                    mutableState.update { it.copy(profile = localProfile(profile), academicSyncIssue = if (devicePortal == null) null else it.academicSyncIssue) }
                    if (devicePortalJob?.isActive != true && state.value.academicSectionStages.isEmpty()) localData(profile.student_id)?.let { uploadLocal(it) }
                    if (!profile.portal_syncing) return@launch
                    waitMillis = 2000L
                } catch (e: CancellationException) { throw e }
                catch (e: Throwable) {
                    if (!stillCurrent()) { delay(2000); continue }
                    if (e is ApiException && e.status == 401) {
                        handleServerUnauthorized()
                        return@launch
                    }
                    mutableState.update { it.copy(academicSyncIssue = if (devicePortal != null) it.academicSyncIssue
                        else "동기화 상태를 확인하지 못했습니다. 연결을 다시 시도하고 있습니다.") }
                    waitMillis = if (e is ApiException && e.status == 429) 30000L else (waitMillis * 2).coerceAtMost(30000L)
                }
                delay(waitMillis)
            }
        }
    }

    private fun startHistorySync() {
        if (closed || !foreground || !chatVisible || !state.value.authenticated || historyJob?.isActive == true ||
            (devicePortal != null && !state.value.knuServerConnected)) return
        historyJob = scope.launch {
            var waitMillis = 2000L
            while (isActive) {
                if (!state.value.busy && !state.value.unsavedHistory && (devicePortal == null || state.value.knuServerConnected)) {
                    val epoch = stateEpoch
                    val token = api.store.token
                    val server = serverUrl
                    try {
                        syncHistorySilently()
                        waitMillis = 2000L
                    } catch (e: CancellationException) { throw e }
                    catch (e: Throwable) {
                        if (epoch != stateEpoch || token != api.store.token || server != serverUrl || !foreground || !chatVisible) {
                            delay(2000L)
                            continue
                        }
                        if (e is ApiException && e.status == 401) {
                            handleServerUnauthorized()
                            return@launch
                        }
                        // No full-screen loading, transcript clearing, or repeated error banners.
                        mutableState.update { it.copy(historySyncIssue = if (e is ApiException && e.status == 403)
                            e.userMessage() else "자동 연결 재시도 중 · 기존 대화는 유지됩니다") }
                        waitMillis = if (e is ApiException && e.status == 429) 30000L else (waitMillis * 2).coerceAtMost(30000L)
                    }
                }
                delay(waitMillis)
            }
        }
    }
    private suspend fun syncHistorySilently() {
        val before = state.value
        val epoch = stateEpoch
        val token = api.store.token
        val server = serverUrl
        fun stillCurrent() = foreground && chatVisible && epoch == stateEpoch && token == api.store.token &&
            server == serverUrl && !state.value.busy && !state.value.unsavedHistory
        val page = api.conversations()
        if (!stillCurrent()) return
        val selected = before.conversationId
        val latest = if (selected == null && openLatestOnEntry && !chatDraftActive && before.messages.isEmpty()) page.items.firstOrNull() else null
        val summary = page.items.firstOrNull { it.id == selected }
        val readId = latest?.id ?: selected?.takeIf { summary == null || summary.revision != before.conversationRevision }
        var deleted = false
        val saved = if (readId == null) null else try { api.conversation(readId, tail = CONVERSATION_TAIL_LIMIT) }
            catch (e: ApiException) { if (e.status != 404) throw e; deleted = true; null }
        if (deleted && readId != null) deleteCachedConversation(readId)
        if (!stillCurrent() || (latest != null && chatDraftActive)) return
        val previous = state.value
        val expanded = previous.conversations.any { it.id !in historyHeadIds }
        val ids = page.items.map { it.id }.toSet()
        val tail = if (expanded && page.next_cursor != null)
            previous.conversations.filter { it.id !in historyHeadIds && it.id !in ids && (!deleted || it.id != readId) } else emptyList()
        saveChatIndex(page.items, page.next_cursor, saved?.id ?: if (deleted && selected == readId) null else previous.conversationId)
        historyHeadIds = ids
        if (latest != null && saved != null) openLatestOnEntry = false
        if (saved != null) saveCachedConversation(saved)
        mutableState.update { current ->
            current.copy(conversations = page.items + tail,
                historyCursor = if (tail.isNotEmpty()) current.historyCursor else page.next_cursor,
                messages = saved?.messages ?: if (deleted && selected == readId) emptyList() else current.messages,
                chatActivities = if ((saved != null && saved.id != current.conversationId) || (deleted && selected == readId))
                    emptyMap() else current.chatActivities,
                conversationId = saved?.id ?: if (deleted && selected == readId) null else current.conversationId,
                conversationRevision = saved?.revision ?: if (deleted && selected == readId) null else current.conversationRevision,
                hasOlderMessages = saved?.has_older ?: if (deleted && selected == readId) false else current.hasOlderMessages,
                oldestMessageIndex = saved?.oldest_index ?: if (deleted && selected == readId) null else current.oldestMessageIndex,
                chatSource = saved?.source ?: current.chatSource, conversationSource = saved?.source ?: current.conversationSource,
                historySyncIssue = null)
        }
    }

    fun dismissMessage() { mutableState.update { it.copy(error = null, message = null) } }
    fun configureServer(url: String) {
        try {
            val normalized = normalizeServerUrl(url, allowLocalHttp)
            if (normalized != api.store.serverUrl) {
                val native = devicePortal
                val school = localData()
                if (serverUrl.isBlank() && native?.supportsCanvasTokens == true && school != null) {
                    devicePortalJob?.cancel()
                    devicePortalJob = null
                    deviceSyncQueue.clear()
                    api.store.token = null
                    api.store.serverUrl = normalized
                    try {
                        native.attachServer("", normalized, school)
                    } catch (error: Exception) {
                        api.store.serverUrl = ""
                        throw error
                    }
                    mutableState.update { it.copy(message = "KNU 서버 주소를 저장했습니다.", lmsInboxReadTargets = emptySet(),
                        lmsInboxConversationHead = null,
                        lmsBackgroundReadTargets = emptySet(), lmsInboxBackgroundRefreshing = false,
                        manualAcademicSyncStage = null, manualAcademicSyncKind = null, queuedSchoolSyncKinds = emptySet()) }
                    resumeIncompleteSchoolSync()
                    maintainKnuConnection()
                    return
                }
                resetSession()
                api.store.serverUrl = normalized
                mutableState.update { it.copy(message = "서버 주소를 저장했습니다. 변경한 서버에 다시 로그인해주세요.") }
            }
        } catch (e: Throwable) { mutableState.update { it.copy(error = e.userMessage()) } }
    }
    fun login(studentId: String, password: String) = action {
        require(studentId.isNotBlank() && password.isNotEmpty()) { "학번과 비밀번호를 입력해주세요." }
        val student = studentId.trim()
        val native = devicePortal
        require(serverUrl.isNotBlank() || native?.supportsCanvasTokens == true) { "서버 연결 설정에서 KNU 서버 주소를 먼저 입력해주세요." }
        if (serverUrl.isNotBlank()) api.store.serverUrl = normalizeServerUrl(api.store.serverUrl, allowLocalHttp)
        if (native != null) {
            val login = try {
                native.authenticate(student, password) { stage -> mutableState.update { it.copy(manualAcademicSyncStage = stage) } }
            } finally { mutableState.update { it.copy(manualAcademicSyncStage = null) } }
            require(login.studentId == student) { "학교 계정의 학번이 일치하지 않습니다." }
            val identity = native.cached(serverUrl, student)
                ?: DevicePortalData(student, "", "", 0, synced_at = 0).also { native.save(serverUrl, it) }
            mutableState.update { it.copy(authenticated = true, profile = identity.profile()) }
            loadInterestSettings()
            restoreNoticeAlerts()
            applyLocal(identity)
            val canvasLogin = login.takeIf { native.supportsCanvasTokens }
            startDevicePortalSync(student, password, "all", initialLogin = canvasLogin)
            if (canvasLogin == null) maintainKnuConnection(login, password)
            return@action
        }
        val token = api.login(student, password)
        require(token.isNotBlank()) { "서버에서 로그인 토큰을 받지 못했습니다." }
        api.store.token = token
        mutableState.update { it.copy(authenticated = true) }
        loadAll()
    }
    private fun resetSession() {
        stateEpoch++
        timetableLookupJob?.cancel()
        timetableLookupJob = null
        checkedDefaultTimetableFor = null
        contentOwner()?.let { owner ->
            contentCacheStore?.clear(owner)
            chatCacheStore?.clear(owner)
        }
        devicePortal?.cancel()
        devicePortal?.clear(api.store.serverUrl)
        noticeAlertStore?.sessionEnded()
        devicePortalJob = null
        deviceSyncQueue.clear()
        state.value.profile?.student_id?.let(api::clearDevicePortalUpload)
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        lastInboxListRead = null
        courseListLocks.clear()
        codexJob = null
        historyJob = null
        schoolModelJob = null
        academicSyncJob = null
        deviceAcademicWatch = null
        universityJob = null
        universityRequest++
        universityDocumentJob = null
        universityCacheJob = null
        guideCatalogWithoutPagination = null
        connectionRetryJob = null
        schoolCredentialsJob = null
        schoolCredentialsSession = null
        schoolCredentialsCheckedAt = 0
        homeRefreshJob = null
        homeVisible = false
        visibleAcademicSection = null
        homeETag = null
        interestJob = null
        interestOwner = null
        noticeAlertOwner = null
        pushedNoticeJob = null
        localInterests = LocalInterestSettings()
        universityDocumentRequest++
        noticeJob = null
        noticeRequest++
        lmsFavoriteJob = null
        lmsFavoriteInFlight = null
        lmsFavoriteSession++
        academicRefreshPending = false
        historyHeadIds = emptySet()
        openLatestOnEntry = true
        chatDraftActive = false
        api.store.token = null
        mutableState.value = AppState()
    }
    fun logout() {
        val oldToken = api.store.token
        val url = api.store.serverUrl
        val subscription = noticeAlertOwner?.let { noticeAlertStore?.subscriptionId(it) }
        resetSession() // Clear UI and token even if revocation fails offline.
        if (oldToken != null) scope.launch {
            val capturedStore = MemorySessionStore(url).apply { token = oldToken }
            try {
                val oldApi = KnuApi(api.client, capturedStore)
                if (subscription != null) {
                    try { oldApi.unregisterNoticePush(subscription) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { }
                }
                oldApi.logout()
            }
            catch (e: CancellationException) { throw e }
            catch (_: Throwable) { mutableState.update { it.copy(message = "앱에서 로그아웃했습니다. 서버 세션 해제는 연결 실패로 확인하지 못했습니다.") } }
        }
    }
    fun refresh() {
        if (devicePortal != null && state.value.authenticated && !state.value.knuServerConnected) {
            connectionRetryJob?.cancel()
            connectionRetryJob = null
            maintainKnuConnection()
        } else action { loadAll() }
    }

    fun refreshHome() = serverAction { refreshHomeData() }

    private suspend fun refreshHomeData(current: () -> Boolean = { true }) = homeRefreshMutex.withLock {
        if (!current()) return@withLock
        val server = serverUrl
        val token = api.store.token
        fun sameSession() = serverUrl == server && api.store.token == token
        mutableState.update { it.copy(homeLoading = true) }
        try {
            val update = api.homeIfChanged(homeETag)
            currentCoroutineContext().ensureActive()
            if (!current() || !sameSession()) return@withLock
            homeETag = update.eTag
            val home = update.data ?: return@withLock
            mutableState.update { it.copy(home = home) }
            updateContentCache { cache -> cache.copy(home = home) }
        } finally {
            if (sameSession()) mutableState.update { it.copy(homeLoading = false) }
        }
    }

    fun refreshSettings(noticeAlerts: Boolean = true, personalModels: Boolean = true) = serverAction {
        if (noticeAlerts) {
            val settings = api.interestSettings()
            loadInterestSettings()
            syncInterestSettings(settings)
        }
        if (personalModels) {
            val accounts = api.accounts()
            mutableState.update { it.copy(accounts = accounts.items) }
        }
    }

    fun refreshServerConnection() {
        if (!state.value.knuServerConnected) {
            connectionRetryJob?.cancel()
            connectionRetryJob = null
            refresh()
            return
        }
        action {
            try {
                api.health()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.update { it.copy(knuServerConnected = false) }
                throw error
            }
        }
    }

    private suspend fun knuProfile(): Profile {
        val profile = api.profile(timeoutMillis = if (devicePortal != null) 10000 else null)
        val deviceStudent = if (devicePortal == null) null else state.value.profile?.student_id
        if (deviceStudent != null && profile.student_id != deviceStudent) {
            throw ApiException(401, "KNU 서버 계정이 휴대폰의 학교 계정과 일치하지 않습니다.")
        }
        return profile
    }
    private suspend fun loadAll() {
        localData()?.let(::applyLocal)
        val profile = knuProfile()
        if (devicePortal == null && profile.portal_syncing) academicRefreshPending = true
        mutableState.update { it.copy(profile = localProfile(profile), knuServerConnected = true,
            knuConnectionIssue = null, noticesError = null) }
        guideCatalogWithoutPagination = null
        prepareOwnCurriculumCache()
        startDeviceAcademicWatch()
        startHomeRefresh()
        if (devicePortalJob?.isActive != true && state.value.academicSectionStages.isEmpty()) localData(profile.student_id)?.let { uploadLocal(it) }
        val errors = mutableListOf<String>()
        suspend fun load(label: String, block: suspend () -> Unit) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: ApiException) { if (e.status == 401) throw e else errors.add("$label: ${e.userMessage()}") }
            catch (e: Throwable) { errors.add("$label: ${e.userMessage()}") }
        }
        loadInterestSettings()
        syncInterestSettings(profile.interest_settings)
        restoreNoticeAlerts()
        loadPushedNotice()
        load("공지 필터") { refreshNoticeFilterOptions() }
        load("홈") { refreshHomeData() }
        load("공지") {
            val current = state.value
            if (current.noticesLoading) return@load
            val filters = current.noticeFilters
            val request = noticeRequest
            val server = serverUrl
            val token = api.store.token
            fun sameRequest() = request == noticeRequest && serverUrl == server && api.store.token == token
            mutableState.update { it.copy(noticesLoading = true) }
            try {
                val v = api.notices(filters, current.noticePage)
                if (sameRequest() && filters == state.value.noticeFilters) {
                    mutableState.update {
                        it.copy(notices = v.notices, noticePage = v.page, noticeTotalPages = v.total_pages,
                            noticeRequestedPage = v.page, noticesError = null)
                    }
                    cacheNoticesPage(filters, v, profile.student_id)
                }
            } finally {
                if (sameRequest()) mutableState.update { it.copy(noticesLoading = false) }
            }
        }
        if (localData(profile.student_id) == null) {
            load("시간표") { val v = api.timetable(); mutableState.update { it.copy(timetable = localData(profile.student_id)?.timetable ?: v.timetable) } }
            load("포털") { val v = api.portal(); mutableState.update { it.copy(portal = localData(profile.student_id)?.portal() ?: v) } }
        }
        if (localData(profile.student_id)?.lms == null) {
            load("LMS") {
                val v = api.tasks()
                if (localData(profile.student_id)?.lms == null) mutableState.update { it.copy(tasks = v.tasks) }
            }
            load("과목") {
                val v = api.courses()
                if (localData(profile.student_id)?.lms == null) mutableState.update { it.copy(courses = v.courses) }
            }
        }
        load("개인 모델") { val v = api.accounts(); mutableState.update { it.copy(accounts = v.items) } }
        load("학교 모델") { loadSchoolModel(selectDefault = true) }
        load("대화 기록") {
            val v = api.conversations(); mutableState.update { it.copy(conversations = v.items, historyCursor = v.next_cursor) }
            saveChatIndex(v.items, v.next_cursor, studentId = profile.student_id)
            historyHeadIds = v.items.map { it.id }.toSet()
            refreshCurrentHistory()
        }
        if (errors.isNotEmpty()) mutableState.update { it.copy(error = errors.joinToString("\n")) }
    }

    fun refreshSchoolModel() {
        val current = state.value
        if (closed || !current.authenticated || !current.knuServerConnected) return
        schoolModelJob?.cancel()
        schoolModelJob = scope.launch {
            try {
                withTimeoutOrNull(8000) { loadSchoolModel() }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Keep showing the latest successful lookup if this check fails.
            }
        }
    }

    private suspend fun loadSchoolModel(selectDefault: Boolean = false) {
        val request = ++schoolModelRequest
        val server = serverUrl
        val token = api.store.token
        val school = api.chatModels().school
        if (closed || request != schoolModelRequest || server != serverUrl || token != api.store.token) return
        mutableState.update { state ->
            if (!state.authenticated) state
            else if (selectDefault && state.conversationId == null) {
                state.copy(school = school, chatSource = if (school.available) "school" else "personal")
            } else state.copy(school = school)
        }
    }

    internal suspend fun refreshNoticeFilterOptions() {
        val epoch = stateEpoch
        val server = serverUrl
        val options = api.noticeFilterOptions()
        if (!closed && epoch == stateEpoch && server == serverUrl) {
            mutableState.update { it.copy(noticeOptions = options) }
            updateContentCache { cache ->
                cache.copy(notices = cache.notices.copy(options = options))
            }
        }
    }

    fun notices(
        filters: NoticeFilters = state.value.noticeFilters,
        page: Int = 1,
        keepExisting: Boolean = false,
        refreshing: Boolean = false,
    ) {
        val active = state.value
        require(page >= 1)
        if (closed || (active.noticesLoading && filters == active.noticeFilters && page == active.noticeRequestedPage)) return
        val cachedBucket = if (shouldCacheNotices(filters, page)) {
            readContentCache()?.notices?.buckets?.get(noticeFilterKey(filters))
        } else null
        val cachedList = cachedBucket?.pages?.get(page)
        val offline = devicePortal != null && !active.knuServerConnected
        if (offline) {
            if (cachedList != null) {
                mutableState.update {
                    it.copy(
                        noticeFilters = filters, noticePage = page,
                        noticeTotalPages = cachedBucket.total_pages, noticeRequestedPage = page,
                        notices = cachedList, noticesError = null,
                    )
                }
            } else {
                val localPages = filterCachedNoticesLocally(filters)
                val targetPage = page.coerceIn(1, localPages.size.coerceAtLeast(1))
                mutableState.update {
                    it.copy(
                        noticeFilters = filters, noticePage = targetPage,
                        noticeTotalPages = localPages.size, noticeRequestedPage = targetPage,
                        notices = localPages.getOrElse(targetPage - 1) { emptyList() }, noticesError = null,
                    )
                }
            }
            return
        }
        if (filters.scopes != active.noticeFilters.scopes || filters.departments != active.noticeFilters.departments) {
            saveNoticeAlerts(active.noticeAlertsEnabled, filters)
        }
        val keepPage = keepExisting && filters == active.noticeFilters
        val request = ++noticeRequest
        noticeJob?.cancel()
        val server = serverUrl
        val token = api.store.token
        fun current() = !closed && request == noticeRequest && serverUrl == server && api.store.token == token
        mutableState.update { it.copy(noticeFilters = filters, noticesLoading = true, noticesRefreshing = refreshing,
            noticesError = null, noticeRequestedPage = page,
            noticePage = if (cachedList != null) page else if (keepPage) it.noticePage else 1,
            noticeTotalPages = if (cachedList != null) cachedBucket.total_pages else if (keepPage) it.noticeTotalPages else 0,
            notices = cachedList ?: if (keepPage) it.notices else emptyList()) }
        noticeJob = scope.launch {
            try {
                val result = api.notices(filters, page)
                if (current()) {
                    mutableState.update {
                        it.copy(noticePage = result.page, noticeTotalPages = result.total_pages,
                            noticeRequestedPage = result.page, notices = result.notices)
                    }
                    cacheNoticesPage(filters, result)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (current()) {
                    if (e is ApiException && e.status == 401) handleServerUnauthorized()
                    else if (cachedList == null) mutableState.update { it.copy(noticesError = e.userMessage()) }
                }
            } finally {
                if (current()) mutableState.update { it.copy(noticesLoading = false, noticesRefreshing = false) }
            }
        }
    }

    private fun filterCachedNoticesLocally(filters: NoticeFilters): List<List<Notice>> {
        val archive = readContentCache()?.notices ?: return emptyList()
        val ownMajor = state.value.profile?.major?.takeIf { it.isNotBlank() }
        val pool = archive.buckets.values
            .sortedByDescending { it.lastAccessedAt }
            .flatMap { it.pages.toSortedMap().values.flatten() }
            .distinctBy { it.url }
        val q = filters.query.trim()
        val filtered = pool.filter { n ->
            val scopeOk = when (filters.scope) {
                "common" -> n.department.isNullOrBlank() || n.department == "공통"
                "department" -> {
                    val dept = n.department
                    !dept.isNullOrBlank() && dept != "공통" &&
                        (filters.departments.isEmpty() || dept in filters.departments)
                }
                else -> filters.departments.isEmpty() || n.department in filters.departments ||
                    (ownMajor != null && filters.departments.isEmpty())
            }
            val categoryOk = filters.categories.isEmpty() || n.category in filters.categories
            val statusOk = when (filters.status) {
                "closed" -> n.deadline_tone == "neutral"
                "open", "upcoming" -> n.deadline_tone != "neutral"
                else -> true
            }
            val queryOk = q.isEmpty() || listOfNotNull(
                n.title, n.summary, n.content, n.department, n.source_name, n.category,
            ).any { it.contains(q, ignoreCase = true) }
            scopeOk && categoryOk && statusOk && queryOk
        }
        val sorted = when (filters.sort) {
            "posted_asc" -> filtered.sortedBy { it.posted_at.orEmpty() }
            "posted_desc" -> filtered.sortedByDescending { it.posted_at.orEmpty() }
            else -> filtered
        }
        return sorted.chunked(10)
    }

    suspend fun noticeDetail(id: Long, fetchRemote: Boolean = true): Notice? {
        val cached = readContentCache()?.notices?.details?.get(id)
        if (cached != null && !fetchRemote) return cached
        if (!fetchRemote) return null
        return try {
            val detail = api.notice(id)
            updateContentCache { cache ->
                val details = cache.notices.details.toMutableMap()
                details.remove(id)
                details[id] = detail
                while (details.size > MAX_CACHED_NOTICE_DETAILS) details.remove(details.keys.first())
                cache.copy(notices = cache.notices.copy(details = details))
            }
            detail
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            cached ?: throw e
        }
    }

    private fun restoreNoticeAlerts() {
        val store = noticeAlertStore ?: return
        val student = state.value.profile?.student_id ?: return
        val owner = "$serverUrl\n$student"
        if (owner == noticeAlertOwner) return
        val saved = store.read(owner)
        noticeAlertOwner = owner
        mutableState.update { it.copy(noticeAlertsEnabled = saved.enabled,
            noticeFilters = it.noticeFilters.copy(scopes = saved.scopes, departments = saved.departments)) }
    }

    fun setNoticeAlertsEnabled(enabled: Boolean) {
        if (!noticeAlertsAvailable) return
        saveNoticeAlerts(enabled, state.value.noticeFilters)
        mutableState.update { it.copy(noticeAlertsEnabled = enabled) }
    }

    private fun saveNoticeAlerts(enabled: Boolean, filters: NoticeFilters) {
        val owner = noticeAlertOwner ?: return
        noticeAlertStore?.write(owner, NoticeAlertSettings(enabled, filters.scopes, filters.departments))
    }
    fun universityLife(
        type: String = state.value.universityType,
        department: String? = state.value.universityDepartment,
        refreshDocumentId: Int? = null,
        refresh: Boolean = false,
        guidePage: Int = if (type == state.value.universityType) state.value.universityGuidePage else 1,
    ) {
        val active = state.value
        if (closed || (refresh && active.universityLoading)) return
        require(type in listOf("curriculum", "guide"))
        val offline = devicePortal != null && !active.knuServerConnected
        val cached = readContentCache()?.university
        val ownDepartment = active.profile?.major?.takeIf { it.isNotBlank() }
        val selectedDepartment = if (type == "guide") null else if (offline) ownDepartment ?: cached?.curriculumDepartment
            else department ?: ownDepartment
        val guidePages = if (type == "guide") cached?.storedGuidePages().orEmpty() else emptyMap()
        val savedGuideTotal = guidePages.keys.maxOrNull() ?: 0
        val selectedGuidePage = if (offline) guidePage.coerceIn(1, savedGuideTotal.coerceAtLeast(1)) else guidePage
        val cachedPage = if (type == "guide") guidePages[selectedGuidePage]
            else cached?.curriculum?.takeIf { cached.curriculumDepartment == selectedDepartment }
        val request = ++universityRequest
        universityJob?.cancel()
        if (offline) {
            mutableState.update { it.copy(universityType = type, universityDepartment = selectedDepartment,
                universityLife = cachedPage ?: UniversityLifePage(),
                universityGuidePage = selectedGuidePage, universityGuideTotalPages = savedGuideTotal,
                universityLoaded = false, universityLoading = false, universityRefreshing = false, universityListError = null) }
            return
        }
        val server = serverUrl
        val token = api.store.token
        fun current() = !closed && request == universityRequest && server == serverUrl && token == api.store.token
        mutableState.update {
            val changed = type != it.universityType || selectedDepartment != it.universityDepartment ||
                (type == "guide" && selectedGuidePage != it.universityGuidePage)
            it.copy(universityType = type, universityDepartment = selectedDepartment, universityLoaded = true,
                universityLoading = true, universityRefreshing = refresh, universityListError = null,
                universityGuidePage = selectedGuidePage, universityGuideTotalPages =
                    if (it.universityType == "guide") it.universityGuideTotalPages else cachedPage?.total_pages ?: 0,
                universityLife = if (changed) cachedPage ?: it.universityLife.copy(groups = emptyList()) else it.universityLife)
        }
        universityJob = scope.launch {
            try {
                val fallback = guideCatalogWithoutPagination?.takeIf { type == "guide" && !refresh }
                val response = fallback ?: api.universityLife(type, selectedDepartment, selectedGuidePage.takeIf { type == "guide" })
                if (!current()) return@launch
                val page = if (type == "guide" && response.page == null) {
                    guideCatalogWithoutPagination = response
                    response.guidePageFromCatalog(selectedGuidePage)
                } else {
                    if (type == "guide") guideCatalogWithoutPagination = null
                    response
                }
                mutableState.update { it.copy(universityLife = page, universityGuidePage = page.page ?: selectedGuidePage,
                    universityGuideTotalPages = page.total_pages ?: 0) }
                if (type == "guide") {
                    val number = page.page ?: selectedGuidePage
                    val total = page.total_pages ?: 0
                    updateContentCache { cache ->
                        val retained = cache.university.storedGuidePages().filterKeys { it in 1..total }
                        val pages = if (number in 1..minOf(total, MAX_CACHED_UNIVERSITY_GUIDE_PAGES)) retained + (number to page)
                            else retained
                        cache.copy(university = cache.university.copy(guide = null, guidePages = pages))
                    }
                } else if (selectedDepartment != null && selectedDepartment == ownDepartment) {
                    updateContentCache { it.copy(university = it.university.copy(curriculum = page, curriculumDepartment = selectedDepartment)) }
                }
                if (refreshDocumentId != null && page.groups.any { group -> group.documents.any { it.content_id == refreshDocumentId } }) {
                    universityDocument(refreshDocumentId)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (current()) {
                    if (e is ApiException && e.status == 401) handleServerUnauthorized()
                    else mutableState.update { it.copy(universityListError = e.userMessage()) }
                }
            } finally {
                if (current()) mutableState.update { it.copy(universityLoading = false, universityRefreshing = false) }
            }
        }
    }

    private fun cacheUniversityDocument(document: UniversityDocumentDetail, ownCurriculum: Boolean = false) {
        updateContentCache { cache ->
            val university = cache.university
            val ownId = if (ownCurriculum) document.content_id else university.ownCurriculumId
            val documents = university.documents.toMutableMap().apply {
                remove(document.content_id)
                put(document.content_id, document)
            }
            val guideIds = documents.values.filter { it.document_type == "guide" }.map { it.content_id }
            guideIds.dropLast(MAX_CACHED_GUIDE_DETAILS).forEach(documents::remove)
            val otherIds = documents.values.filter { it.content_id != ownId && it.document_type != "guide" }.map { it.content_id }
            otherIds.dropLast(MAX_OTHER_UNIVERSITY_DOCUMENTS).forEach(documents::remove)
            cache.copy(university = university.copy(documents = documents, ownCurriculumId = ownId))
        }
    }

    private fun prepareOwnCurriculumCache() {
        val active = state.value
        val profile = active.profile ?: return
        val owner = contentOwner(profile.student_id) ?: return
        val department = profile.major?.takeIf { it.isNotBlank() } ?: return
        if (contentCacheStore == null || !active.knuServerConnected || universityCacheJob?.isActive == true) return
        val token = api.store.token
        fun current() = !closed && state.value.knuServerConnected && contentOwner() == owner && api.store.token == token
        universityCacheJob = scope.launch {
            try {
                val page = api.universityLife("curriculum", department)
                if (!current()) return@launch
                updateContentCache { it.copy(university = it.university.copy(curriculum = page, curriculumDepartment = department)) }
                val group = page.groups.firstOrNull { it.department == department }
                val id = curriculumForStudent(group?.documents.orEmpty(), profile)?.content_id
                if (id != null) {
                    val detail = api.universityDocument(id)
                    if (!current()) return@launch
                    cacheUniversityDocument(detail, ownCurriculum = true)
                    detail.page_image_url?.let { path -> withContext(Dispatchers.Default) { universityPageImage(path) } }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the last available page. */ }
        }
    }

    fun universityDocument(id: Int, fetchRemote: Boolean = true) {
        if (closed) return
        val request = ++universityDocumentRequest
        universityDocumentJob?.cancel()
        val cachedDoc = readContentCache()?.university?.documents?.get(id)
        val remote = fetchRemote && (devicePortal == null || state.value.knuServerConnected)
        mutableState.update { it.copy(universityDocument = cachedDoc
            ?: it.universityDocument?.takeIf { document -> document.content_id == id },
            universityDocumentLoadingId = id.takeIf { remote }, universityDocumentError = null) }
        if (!remote) return
        val server = serverUrl
        val token = api.store.token
        fun current() = !closed && request == universityDocumentRequest && server == serverUrl && token == api.store.token
        universityDocumentJob = scope.launch {
            try {
                val document = api.universityDocument(id)
                if (current()) {
                    mutableState.update { it.copy(universityDocument = document) }
                    cacheUniversityDocument(document)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (current()) {
                    if (e is ApiException && e.status == 401) {
                        handleServerUnauthorized()
                    } else if (state.value.universityDocument?.content_id != id) {
                        mutableState.update { it.copy(universityDocumentError = e.userMessage()) }
                    }
                }
            } finally {
                if (current()) mutableState.update { it.copy(universityDocumentLoadingId = null) }
            }
        }
    }
    fun cachedUniversityPageImage(path: String): ByteArray? =
        contentOwner()?.let { contentCacheStore?.readBytes(it, path) }
    suspend fun universityPageImage(path: String): ByteArray {
        val owner = contentOwner()
        val server = serverUrl
        return universityImageMutex.withLock {
            if (owner != contentOwner() || server != serverUrl) throw CancellationException("University session changed")
            owner?.let { contentCacheStore?.readBytes(it, path) }?.let { return@withLock it }
            val bytes = api.universityPageImage(path)
            currentCoroutineContext().ensureActive()
            if (owner != null && owner == contentOwner()) contentCacheStore?.writeBytes(owner, path, bytes)
            bytes
        }
    }
    fun chatSource(source: String) {
        if (source in listOf("school", "personal") && !state.value.busy) mutableState.update { it.copy(chatSource = source) }
    }
    fun clearChat() {
        if (state.value.unsavedHistory) { mutableState.update { it.copy(error = "아직 서버에 저장되지 않은 대화가 있습니다. 먼저 기록을 저장해주세요.") }; return }
        if (!state.value.busy) {
            stateEpoch++
            openLatestOnEntry = false
            mutableState.update { it.copy(messages = emptyList(), chatActivities = emptyMap(), conversationId = null, conversationRevision = null) }
        }
    }
    private fun requireKnuServer() {
        if (devicePortal != null && !state.value.knuServerConnected) {
            throw IllegalArgumentException("KNU 서버 연결이 필요합니다.")
        }
    }
    private fun serverAction(block: suspend () -> Unit) = action { requireKnuServer(); block() }

    internal suspend fun awaitSchoolCredentials() { schoolCredentialsJob?.join() }

    val counselingOnDevice get() = devicePortal is DeviceCounselingClient

    suspend fun counselingAdvisors(refresh: Boolean): CounselingAdvisors =
        requireNotNull(counseling { device, server, student -> device.counselingAdvisors(server, student, refresh) })

    suspend fun searchCounselingAdvisors(name: String): CounselingAdvisors =
        requireNotNull(counseling { device, server, student -> device.searchCounselingAdvisors(server, student, name) })

    suspend fun counselingOptions(advisor: CounselingAdvisor?, mode: String): CounselingOptions =
        counseling { device, server, student -> device.counselingOptions(server, student, advisor, mode) }
            ?: api.counselingOptions(advisor, mode)

    suspend fun counselingHistory(): CounselingRequests =
        counseling { device, server, student -> device.counselingHistory(server, student) } ?: api.counselingHistory()

    suspend fun cachedPortalCounselingHistory(): PortalCounselingHistory? =
        counseling { device, server, student -> device.cachedPortalCounselingHistory(server, student) }

    suspend fun portalCounselingHistory(
        from: String?, to: String?, onHistory: (PortalCounselingHistory) -> Unit = {},
    ): PortalCounselingHistory =
        requireNotNull(counseling { device, server, student -> device.portalCounselingHistory(server, student, from, to, onHistory) })

    suspend fun portalCounselingDetail(selection: PortalCounselingSelection): PortalCounselingDetail =
        requireNotNull(counseling { device, server, student -> device.portalCounselingDetail(server, student, selection) })

    fun portalCounselingCancellations() = flow {
        counseling { device, server, student -> device.portalCounselingCancellations(server, student) }?.let { emitAll(it) }
    }

    suspend fun cancelPortalCounseling(selection: PortalCounselingSelection) {
        counseling { device, server, student ->
            scope.async { device.cancelPortalCounseling(server, student, selection) }.await()
        }
    }

    suspend fun checkPortalCounselingCancellation(portalKey: String) {
        counseling { device, server, student ->
            scope.async { device.checkPortalCounselingCancellation(server, student, portalKey) }.await()
        }
    }

    suspend fun submitCounseling(application: CounselingApplication): CounselingReceipt =
        counseling { device, server, student ->
            scope.async { device.submitCounseling(server, student, application) }.await()
        } ?: api.submitCounseling(application)

    suspend fun confirmCounseling(id: String): CounselingReceipt =
        counseling { device, server, student -> device.verifyCounseling(server, student, id) } ?: api.confirmCounseling(id)

    internal fun requestCounselingReconnect() {
        if (counselingOnDevice && state.value.authenticated && !state.value.profile?.student_id.isNullOrBlank()) {
            mutableState.update { if (it.schoolReconnectKind != null) it else
                it.copy(schoolReconnectKind = PORTAL_RECONNECT_ONLY, academicSyncIssue = "학교 포털을 다시 연결해 주세요.") }
        }
    }

    private suspend fun <T> counseling(block: suspend (DeviceCounselingClient, String, String) -> T): T? {
        val device = devicePortal as? DeviceCounselingClient ?: return null
        val student = state.value.profile?.student_id
        check(state.value.authenticated && !student.isNullOrBlank()) { "학교 계정으로 로그인해주세요." }
        return block(device, serverUrl, student)
    }

    fun ask(question: String, reasoningEffort: String? = null) = action(chatTurn = true) {
        requireKnuServer()
        openLatestOnEntry = false
        val q = question.trim()
        require(q.isNotEmpty() && q.length <= MAX_CHAT_QUESTION_LENGTH) { "질문은 1자 이상 100,000자 이하로 입력해주세요." }
        require(!state.value.unsavedHistory) { "저장되지 않은 대화 기록을 먼저 저장해주세요." }
        require(state.value.messages.size < 10000) { "대화 원본의 저장 한도에 도달했습니다. 새 대화를 시작해주세요." }
        if (state.value.conversationRevision != null) {
            val latest = api.conversation(state.value.conversationId!!)
            if (latest.revision != state.value.conversationRevision) throw ApiException(409, "다른 기기에서 대화가 변경됐습니다. 대화 목록에서 다시 열어주세요.")
        }
        val before = state.value.messages
        val revision = state.value.conversationRevision ?: 0
        val id = state.value.conversationId ?: Uuid.random().toString()
        mutableState.update { it.copy(messages = before + ChatMessage("user", q)) }
        try {
            awaitSchoolCredentials()
            val result = api.chat(q, id, revision, Uuid.random().toString(), state.value.chatSource, reasoningEffort) { output ->
                mutableState.update { it.copy(chatOutput = output) }
            }
            val saved = result.conversation
            mutableState.update {
                val messages = saved?.messages ?: (it.messages + ChatMessage("assistant", result.answer))
                val activity = it.chatOutput?.activity
                val answer = messages.lastOrNull()
                val activities = if (activity?.hasDetails == true && answer?.role == "assistant")
                    it.chatActivities + (messages.lastIndex to (answer to activity)) else it.chatActivities
                it.copy(messages = messages, chatActivities = activities, chatOutput = null,
                    unsavedHistory = saved == null, conversationSource = it.chatSource,
                    conversationId = saved?.id ?: id, conversationRevision = saved?.revision,
                    hasOlderMessages = false, oldestMessageIndex = 0,
                    conversations = if (saved == null) it.conversations else listOf(saved.summary()) + it.conversations.filter { c -> c.id != saved.id })
            }
            if (saved != null) saveCachedConversation(saved)
            if (saved == null) throw ApiException(502, "답변은 받았지만 서버의 저장 확인이 없습니다. 받은 기록을 저장한 뒤 다시 시도해주세요.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!state.value.unsavedHistory) {
                // A response can be lost after the server committed. Recover that UUID
                // instead of blindly replaying the question or overwriting the history.
                val saved = try { api.conversation(id, tail = CONVERSATION_TAIL_LIMIT) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                if (saved != null) saveCachedConversation(saved)
                mutableState.update { it.copy(messages = saved?.messages ?: before, chatOutput = null,
                    conversationId = saved?.id ?: it.conversationId,
                    conversationRevision = saved?.revision ?: it.conversationRevision,
                    hasOlderMessages = saved?.has_older ?: it.hasOlderMessages,
                    oldestMessageIndex = saved?.oldest_index ?: it.oldestMessageIndex,
                    chatSource = saved?.source ?: it.chatSource, conversationSource = saved?.source ?: it.conversationSource,
                    conversations = if (saved == null) it.conversations else listOf(saved.summary()) + it.conversations.filter { c -> c.id != saved.id }) }
                if (saved != null && saved.revision > revision && saved.messages.takeLast(2).firstOrNull() == ChatMessage("user", q) &&
                    saved.messages.lastOrNull()?.role == "assistant") {
                    mutableState.update { it.copy(message = "연결이 끊겼지만 서버에 저장된 답변을 복원했습니다.") }
                    return@action
                }
            }
            throw e
        }
    }
    private suspend fun persistHistory(asNew: Boolean = false) {
        val current = state.value
        val id = if (asNew) Uuid.random().toString() else current.conversationId ?: Uuid.random().toString()
        if (current.conversationId == null || asNew) mutableState.update { it.copy(conversationId = id, conversationRevision = null) }
        val title = current.messages.firstOrNull { it.role == "user" }?.content?.take(100) ?: "새 대화"
        val saved = api.saveConversation(id, title, current.conversationSource, current.messages,
            if (asNew) null else current.conversationRevision)
        saveCachedConversation(saved)
        mutableState.update { it.copy(conversationId = saved.id, conversationRevision = saved.revision,
            unsavedHistory = false, conversations = (listOf(saved.summary()) + it.conversations.filter { c -> c.id != saved.id })) }
    }
    fun retryHistory(asNew: Boolean = false) = serverAction { if (state.value.unsavedHistory) persistHistory(asNew) }
    fun loadHistory(append: Boolean = false) = serverAction {
        val page = api.conversations(if (append) state.value.historyCursor else null)
        if (!append) {
            saveChatIndex(page.items, page.next_cursor)
            historyHeadIds = page.items.map { it.id }.toSet()
        }
        mutableState.update { it.copy(conversations = if (append) (it.conversations + page.items).distinctBy { c -> c.id } else page.items, historyCursor = page.next_cursor) }
        if (!append) refreshCurrentHistory()
    }
    private suspend fun refreshCurrentHistory() {
        if (state.value.unsavedHistory) return
        val id = state.value.conversationId ?: return
        val saved = try { api.conversation(id, tail = CONVERSATION_TAIL_LIMIT) } catch (e: ApiException) {
            if (e.status != 404) throw e
            deleteCachedConversation(id)
            mutableState.update { it.copy(messages = emptyList(), chatActivities = emptyMap(), conversationId = null, conversationRevision = null,
                hasOlderMessages = false, oldestMessageIndex = null,
                message = "서버에서 삭제된 대화입니다. 새 대화를 시작할 수 있습니다.") }
            return
        }
        saveCachedConversation(saved)
        mutableState.update { it.copy(messages = saved.messages, conversationRevision = saved.revision,
            hasOlderMessages = saved.has_older, oldestMessageIndex = saved.oldest_index,
            chatSource = saved.source, conversationSource = saved.source) }
    }
    fun openConversation(summary: ConversationSummary) {
        openLatestOnEntry = false
        val owner = contentOwner()
        val cached = owner?.let { chatCacheStore?.readConversation(it, summary.id) }
        if (cached != null && cached.revision == summary.revision && cached.messages.isNotEmpty()) {
            saveCachedConversation(cached)
            mutableState.update {
                it.copy(
                    messages = cached.messages,
                    conversationId = cached.id,
                    conversationOpenCount = it.conversationOpenCount + 1,
                    chatActivities = if (it.conversationId == cached.id) it.chatActivities else emptyMap(),
                    conversationRevision = cached.revision,
                    hasOlderMessages = cached.has_older,
                    oldestMessageIndex = cached.oldest_index,
                    chatSource = cached.source,
                    conversationSource = cached.source,
                )
            }
            return
        }
        serverAction {
            require(!state.value.unsavedHistory) { "현재 대화의 저장되지 않은 기록을 먼저 저장해주세요." }
            val conversation = try {
                api.conversation(summary.id, tail = CONVERSATION_TAIL_LIMIT)
            } catch (e: ApiException) {
                if (e.status == 404) deleteCachedConversation(summary.id)
                throw e
            }
            saveCachedConversation(conversation)
            mutableState.update { it.copy(messages = conversation.messages, conversationId = conversation.id,
                conversationOpenCount = it.conversationOpenCount + 1,
                chatActivities = if (it.conversationId == conversation.id) it.chatActivities else emptyMap(),
                conversationRevision = conversation.revision,
                hasOlderMessages = conversation.has_older, oldestMessageIndex = conversation.oldest_index,
                chatSource = conversation.source, conversationSource = conversation.source) }
        }
    }
    fun loadOlderMessages() {
        val current = state.value
        if (closed || current.loadingOlderMessages || !current.hasOlderMessages) return
        val id = current.conversationId ?: return
        val beforeIndex = current.oldestMessageIndex ?: return
        val server = serverUrl
        val token = api.store.token
        mutableState.update { it.copy(loadingOlderMessages = true) }
        scope.launch {
            try {
                val older = api.conversation(id, beforeIndex = beforeIndex, limit = CONVERSATION_TAIL_LIMIT)
                if (closed || server != serverUrl || token != api.store.token || state.value.conversationId != id) return@launch
                var mergedConversation: Conversation? = null
                mutableState.update { state ->
                    if (state.conversationId != id) state
                    else {
                        val combined = older.messages + state.messages
                        val shiftedActivities = state.chatActivities.mapKeys { (idx, _) -> idx + older.messages.size }
                        mergedConversation = older.copy(messages = combined)
                        state.copy(
                            messages = combined,
                            chatActivities = shiftedActivities,
                            hasOlderMessages = older.has_older,
                            oldestMessageIndex = older.oldest_index,
                            loadingOlderMessages = false,
                        )
                    }
                }
                mergedConversation?.let(::saveCachedConversation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                mutableState.update { it.copy(loadingOlderMessages = false) }
            }
        }
    }
    fun deleteConversation(summary: ConversationSummary) = serverAction {
        require(!state.value.unsavedHistory) { "저장되지 않은 기록을 먼저 저장해주세요." }
        api.deleteConversation(summary.id, summary.revision)
        deleteCachedConversation(summary.id)
        mutableState.update { it.copy(conversations = it.conversations.filter { c -> c.id != summary.id },
            messages = if (it.conversationId == summary.id) emptyList() else it.messages,
            chatActivities = if (it.conversationId == summary.id) emptyMap() else it.chatActivities,
            conversationId = if (it.conversationId == summary.id) null else it.conversationId,
            conversationRevision = if (it.conversationId == summary.id) null else it.conversationRevision,
            hasOlderMessages = if (it.conversationId == summary.id) false else it.hasOlderMessages,
            oldestMessageIndex = if (it.conversationId == summary.id) null else it.oldestMessageIndex) }
    }
    private fun loadInterestSettings(student: String? = state.value.profile?.student_id) {
        val storage = interestStore ?: return
        if (student == null) return
        val owner = "$serverUrl\n$student"
        if (owner == interestOwner) return
        try {
            localInterests = storage.read(owner)
            interestOwner = owner
            mutableState.update { it.copy(interestKeywords = localInterests.keywords,
                hiddenRecommendedNoticeUrls = localInterests.hiddenRecommendedNoticeUrls,
                noticeAlertCategories = localInterests.categories, noticeAlertFilter = localInterests.alertFilter) }
        } catch (_: Exception) {
            mutableState.update { it.copy(interestSyncMessage = "기기의 공지 알림 설정을 읽지 못했습니다.") }
        }
    }

    private fun persistInterests(owner: String, value: LocalInterestSettings) {
        interestStore?.write(owner, value)
        localInterests = value
        mutableState.update { it.copy(interestKeywords = value.keywords,
            hiddenRecommendedNoticeUrls = value.hiddenRecommendedNoticeUrls,
            noticeAlertCategories = value.categories, noticeAlertFilter = value.alertFilter) }
    }

    fun hideRecommendedNotice(url: String) {
        val active = state.value
        if (!active.authenticated || active.home.candidates.none { it.url == url }) return
        loadInterestSettings()
        val owner = contentOwner(active.profile?.student_id)?.takeIf { it == interestOwner } ?: return
        try {
            persistInterests(owner, localInterests.copy(
                hiddenRecommendedNoticeUrls = localInterests.hiddenRecommendedNoticeUrls + url,
            ))
        } catch (_: Exception) {
            mutableState.update { it.copy(error = "추천 공지 숨김을 저장하지 못했습니다.") }
        }
    }

    fun changeInterests(values: List<String>) = changeInterestSettings { settings ->
        val keywords = normalizeInterests(values)
        val added = keywords.any { it !in settings.keywords }
        settings.copy(
            keywords = keywords,
            alertFilter = if (added) settings.alertFilter.copy(without_keywords = false) else settings.alertFilter,
        )
    }

    fun setNoticeAlertFilters(categories: List<String>, departments: List<String>?, grades: List<Int>?) = changeInterestSettings { settings ->
        settings.copy(
            categories = noticeAlertCategories.filter(categories::contains),
            alertFilter = settings.alertFilter.copy(departments = departments?.sorted(), grades = grades?.sorted()),
        )
    }

    fun setNoticeAlertsWithoutKeywords(enabled: Boolean) = changeInterestSettings { settings ->
        settings.copy(alertFilter = settings.alertFilter.copy(without_keywords = enabled))
    }

    private fun changeInterestSettings(edit: (LocalInterestSettings) -> LocalInterestSettings) {
        loadInterestSettings()
        val owner = interestOwner ?: return
        try {
            persistInterests(owner, edit(localInterests))
            if (state.value.knuServerConnected) syncInterestSettings()
        } catch (_: Exception) {
            mutableState.update { it.copy(interestSyncMessage = "기기에 공지 알림 설정을 저장하지 못했습니다.") }
        }
    }

    private fun syncInterestSettings(remote: RemoteInterestSettings? = null) {
        val owner = interestOwner ?: return
        val token = api.store.token ?: return
        if (interestJob?.isActive == true) return
        interestJob = scope.launch {
            fun current() = owner == interestOwner && token == api.store.token && state.value.authenticated
            try {
                if (remote != null && remote.revision > (localInterests.revision ?: -1)) {
                    persistInterests(owner, localInterests.receive(remote))
                }
                if (localInterests.pending) delay(350)
                if (!current()) return@launch
                repeat(3) {
                    val before = localInterests
                    val revision = before.revision ?: return@launch
                    if (!before.pending) {
                        mutableState.update { it.copy(interestSyncMessage = null) }
                        return@launch
                    }
                    try {
                        val saved = api.putInterestSettings(revision, before.keywords, before.categories, before.alertFilter)
                        if (!current()) return@launch
                        persistInterests(owner, localInterests.copy(
                            base = before.keywords, baseCategories = before.categories, baseAlertFilter = before.alertFilter,
                        ).receive(saved))
                    } catch (e: ApiException) {
                        if (e.status != 409) throw e
                        val fresh = api.interestSettings()
                        if (!current()) return@launch
                        persistInterests(owner, localInterests.receive(fresh))
                    }
                }
                mutableState.update { it.copy(interestSyncMessage = if (!localInterests.pending) null
                    else "서버에 공지 알림 설정을 저장하지 못했어요.") }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (current()) mutableState.update { it.copy(interestSyncMessage = "서버에 공지 알림 설정을 저장하지 못했어요.") }
            }
        }
    }
    fun refreshLmsFavorites() {
        val portal = devicePortal ?: return
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        if (active.lmsFavoritesLoading || active.busy) return
        val server = serverUrl
        fun current() = !closed && serverUrl == server && state.value.authenticated && state.value.profile?.student_id == student
        mutableState.update { it.copy(lmsFavoritesLoading = true) }
        scope.launch {
            try {
                val ids = portal.courseFavoriteIds(student)
                if (current()) applySchoolFavorites(portal, server, student, ids)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the last confirmed favorites when the school is unavailable. */ }
            finally { if (current()) mutableState.update { it.copy(lmsFavoritesLoading = false) } }
        }
    }

    private fun applySchoolFavorites(portal: DevicePortalClient, server: String, student: String, ids: Set<Int>) {
        mutableState.update { it.copy(localFavoriteCourseIds = ids) }
        val cached = portal.cached(server, student)?.lms
        if (cached != null && cached.favorite_course_ids?.toSet() != ids) {
            portal.editLms(server, student) { it.withFavoriteIds(ids) }
        }
    }

    fun favorite(courseId: Int) {
        val current = state.value
        val course = current.courses.firstOrNull { it.course_id == courseId } ?: return
        val selected = courseId !in current.favoriteCourseIds
        val portal = devicePortal
        if (portal != null) {
            val student = current.profile?.student_id?.takeIf { current.authenticated && !closed } ?: return
            val server = serverUrl
            val remaining = current.pendingLmsFavorites.filterNot { (id, _) -> id == courseId }
            val pending = if ((courseId in current.confirmedFavoriteCourseIds) == selected && lmsFavoriteInFlight != courseId)
                remaining else remaining + (courseId to selected)
            mutableState.update { it.copy(pendingLmsFavorites = pending, lmsFavoriteError = null) }
            sendQueuedLmsFavorites(portal, server, student)
        } else action {
            requireKnuServer()
            val ids = if (selected) current.favoriteCourseIds + courseId else current.favoriteCourseIds - courseId
            val names = current.courses.filter { it.course_id in ids }.map { it.course_name }.distinct()
            val profile = api.favorites(names)
            mutableState.update { it.copy(profile = profile, localFavoriteCourseIds = ids) }
        }
    }

    private fun sendQueuedLmsFavorites(portal: DevicePortalClient, server: String, student: String) {
        if (lmsFavoriteJob?.isActive == true) return
        val session = lmsFavoriteSession
        fun current() = !closed && session == lmsFavoriteSession && serverUrl == server &&
            state.value.authenticated && state.value.profile?.student_id == student
        lmsFavoriteJob = scope.launch {
            while (current()) {
                val request = state.value.pendingLmsFavorites.firstOrNull() ?: break
                val (courseId, selected) = request
                lmsFavoriteInFlight = courseId
                var confirmed: Set<Int>? = null
                try {
                    val ids = portal.setCourseFavorite(student, courseId, selected)
                    if (!current()) return@launch
                    confirmed = ids
                    applySchoolFavorites(portal, server, student, ids)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* A newer selection for this course remains queued. */ }
                finally { if (session == lmsFavoriteSession) lmsFavoriteInFlight = null }
                if (!current()) return@launch
                mutableState.update { active ->
                    val latest = active.pendingLmsFavorites.firstOrNull { (id, _) -> id == courseId } ?: return@update active
                    val rest = active.pendingLmsFavorites - latest
                    val latestSelected = latest.second
                    val matchesSchool = confirmed?.contains(courseId) == latestSelected
                    if (latestSelected != selected && !matchesSchool) {
                        return@update active.copy(pendingLmsFavorites = rest + latest)
                    }
                    val courseName = active.courses.firstOrNull { it.course_id == courseId }?.course_name ?: "강의"
                    active.copy(
                        pendingLmsFavorites = rest,
                        lmsFavoriteError = if (matchesSchool) active.lmsFavoriteError
                            else "${courseName} 즐겨찾기 변경을 확인하지 못했어요. 다시 눌러 시도해주세요.",
                    )
                }
            }
        }
    }
    fun taskDone(task: LmsTask) = action {
        if (editLocalLms { lms -> lms.copy(tasks = lms.tasks.map { if (it.id == task.id) it.copy(is_done = !task.is_done) else it }) }) return@action
        requireKnuServer()
        api.taskDone(task.id, !task.is_done)
        mutableState.update { it.copy(tasks = it.tasks.map { value -> if (value.id == task.id) value.copy(is_done = !task.is_done) else value }) }
    }
    fun deleteTask(task: LmsTask) = action {
        if (editLocalLms { lms -> lms.copy(tasks = lms.tasks.filter { it.id != task.id },
            deleted_ids = (lms.deleted_ids + listOfNotNull(task.external_id)).distinct()) }) return@action
        requireKnuServer()
        api.deleteTask(task.id)
        mutableState.update { it.copy(tasks = it.tasks.filter { value -> value.id != task.id }) }
    }
    private suspend fun editLocalLms(edit: (DeviceLmsData) -> DeviceLmsData): Boolean {
        val student = state.value.profile?.student_id ?: return false
        val value = devicePortal?.editLms(serverUrl, student, edit) ?: return false
        applyLocal(value)
        uploadLocal(value)
        return true
    }
    internal suspend fun refreshChatModelList(accountId: String) {
        requireKnuServer()
        val server = serverUrl
        val token = api.store.token
        fun currentSession() = !closed && server == serverUrl && token == api.store.token
        val models = try {
            api.accountModels(accountId).models.distinct()
        } catch (error: ApiException) {
            currentCoroutineContext().ensureActive()
            if (error.status == 401 && currentSession()) handleServerUnauthorized()
            throw error
        }
        currentCoroutineContext().ensureActive()
        if (currentSession()) mutableState.update { state ->
            if (state.accounts.any { it.id == accountId }) state.copy(models = state.models + (accountId to models))
            else state
        }
    }
    fun selectModel(account: LlmAccount, model: String) = serverAction {
        api.selectModel(account.id, model)
        mutableState.update { it.copy(accounts = it.accounts.map { a -> a.copy(active = a.id == account.id, model = if (a.id == account.id) model else a.model) }, message = "개인 대화 모델을 선택했습니다.") }
    }
    fun addKey(provider: String, key: String) = serverAction {
        require(key.trim().length in 20..500) { "API 키 형식을 확인해주세요." }
        api.addKey(provider, key)
        val accounts = api.accounts()
        mutableState.update { it.copy(accounts = accounts.items, message = "계정이 연결됐습니다. 사용할 모델을 선택해주세요.") }
    }
    fun removeAccount(account: LlmAccount) = serverAction {
        api.removeAccount(account.id)
        mutableState.update { it.copy(accounts = it.accounts.filter { a -> a.id != account.id }, models = it.models - account.id) }
    }
    fun startCodex() = serverAction {
        codexJob?.cancel()
        val login = api.startCodex()
        mutableState.update { it.copy(codexLogin = login) }
        codexJob = scope.launch {
            try {
                withTimeout(900000) {
                    while (isActive) {
                        delay(maxOf(3, login.interval) * 1000L)
                        when (api.pollCodex(login.id).status) {
                            "approved" -> {
                                val accounts = api.accounts()
                                mutableState.update { it.copy(accounts = accounts.items, codexLogin = null,
                                    message = "Codex 계정이 연결됐습니다. 사용할 모델을 선택해주세요.") }
                                return@withTimeout
                            }
                            "expired" -> throw ApiException(408, "인증 시간이 만료되었습니다.")
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                mutableState.update { it.copy(codexLogin = null, error = "인증 시간이 만료되었습니다.") }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (e is ApiException && e.status == 401) {
                    handleServerUnauthorized()
                } else mutableState.update { it.copy(codexLogin = null, error = e.userMessage()) }
            }
        }
    }
    fun cancelCodex() { codexJob?.cancel(); mutableState.update { it.copy(codexLogin = null) } }
    internal fun setAcademicScreenVisible(section: PortalAcademicSection, visible: Boolean) {
        if (visible) {
            visibleAcademicSection = section
            if (foreground) refreshAcademicOnOpen(section)
        } else if (visibleAcademicSection == section) {
            visibleAcademicSection = null
        }
    }

    internal val timetableTermLookupSupported get() = devicePortal?.supportsTimetableTermLookup == true

    internal fun showDefaultTimetable() {
        timetableLookupJob?.cancel()
        mutableState.update { it.copy(timetableLookup = null) }
    }

    internal fun lookupTimetable(term: TimetableTerm, refresh: Boolean = false) {
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        val native = devicePortal?.takeIf { it.supportsTimetableTermLookup } ?: return
        if (!refresh && active.timetable.timetableTerm() == term) {
            showDefaultTimetable()
            return
        }
        val previous = active.timetableLookup?.takeIf { it.term == term }
        if (previous?.loading == true) return
        timetableLookupJob?.cancel()
        mutableState.update { it.copy(timetableLookup = TimetableLookup(term, data = previous?.data)) }
        val server = serverUrl
        timetableLookupJob = scope.launch {
            fun updateLookup(edit: (TimetableLookup) -> TimetableLookup) {
                if (!isActive || closed || server != serverUrl) return
                mutableState.update { current ->
                    val lookup = current.timetableLookup
                    if (current.authenticated && current.profile?.student_id == student && lookup?.term == term) {
                        current.copy(timetableLookup = edit(lookup))
                    } else current
                }
            }
            try {
                val cached = native.cachedTimetable(server, student, term)
                if (cached != null) {
                    updateLookup { it.copy(data = cached, loading = refresh) }
                    if (!refresh) return@launch
                }
                val data = native.lookupTimetable(student, term)
                require(data != null && data.timetableTerm() == term) { "선택한 학기의 시간표를 확인하지 못했습니다." }
                var saveError: String? = null
                try {
                    native.saveTimetable(server, student, term, data)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    saveError = "조회한 시간표를 휴대폰에 저장하지 못했습니다."
                }
                updateLookup { it.copy(data = data, loading = false, error = saveError) }
            } catch (cancelled: CancellationException) {
                if (!isActive) throw cancelled
                updateLookup { it.copy(loading = false, error = "학교 연결이 중단되었습니다. 다시 시도해주세요.") }
            } catch (error: Exception) {
                updateLookup { it.copy(loading = false, error = error.userMessage()) }
            }
        }
    }

    private fun refreshAcademicOnOpen(section: PortalAcademicSection) {
        val active = state.value
        if (closed || !active.authenticated || active.schoolReconnectKind != null || section.name in active.academicSectionStages) return
        val saved = localData() ?: return
        if (section == PortalAcademicSection.Timetable && active.timetableLookup != null) return
        if (academicFieldsOnOpen(saved, section).isNotEmpty()) {
            startDevicePortalSync(saved.student_id, null, "screen", section)
        }
    }

    private fun academicFieldsOnOpen(saved: DevicePortalData, section: PortalAcademicSection): Set<AcademicField> {
        val now = schoolClock.now()
        if (section == PortalAcademicSection.Timetable && timetableDefaultNeedsCheck(saved, TimetableTerm.regularTermAt(now))) {
            return section.fields
        }
        return saved.staleAcademicFields(section.fields, now.toEpochMilliseconds())
    }

    private fun timetableDefaultNeedsCheck(saved: DevicePortalData, currentTerm: TimetableTerm) =
        timetableTermLookupSupported && checkedDefaultTimetableFor != currentTerm &&
            (saved.timetable.timetableTerm() == null || hasOlderDefaultTimetable(saved, currentTerm))

    private fun hasOlderDefaultTimetable(saved: DevicePortalData, currentTerm: TimetableTerm) =
        timetableTermLookupSupported && saved.timetable.timetableTerm()?.precedesRegularTerm(currentTerm) == true

    fun refreshAcademic(section: PortalAcademicSection) {
        val active = state.value
        val student = active.profile?.student_id?.takeIf { active.authenticated && !closed } ?: return
        devicePortal?.let { native ->
            refreshDeviceAcademic(native, student, section)
            return
        }
        serverAction {
            mutableState.update { it.copy(manualAcademicSyncKind = section.name, manualAcademicSyncStage = "학사정보 확인 중…") }
            try {
                when (section) {
                    PortalAcademicSection.Timetable -> {
                        val timetable = api.timetable().timetable
                        mutableState.update { it.copy(timetable = timetable) }
                    }
                    PortalAcademicSection.Grades, PortalAcademicSection.Credits -> {
                        val portal = api.portal()
                        mutableState.update {
                            val refreshed = if (section == PortalAcademicSection.Grades) {
                                it.portal.copy(grade_distribution = portal.grade_distribution, cumulative_grades = portal.cumulative_grades)
                            } else it.portal.copy(graduation_credits = portal.graduation_credits)
                            it.copy(portal = refreshed)
                        }
                    }
                }
            } finally {
                mutableState.update { it.copy(manualAcademicSyncKind = null, manualAcademicSyncStage = null) }
            }
        }
    }
    fun sync(kind: String, password: String?) {
        if (kind in listOf("portal", "lms") && devicePortal != null && state.value.authenticated) {
            val sid = state.value.profile?.student_id ?: return
            startDevicePortalSync(sid, password, kind)
        } else syncServer(kind, password)
    }
    private fun syncServer(kind: String, password: String?) = action {
        val studentId = state.value.profile?.student_id ?: throw IllegalArgumentException("먼저 로그인해주세요.")
        val syncEpoch = stateEpoch
        mutableState.update { it.copy(manualAcademicSyncKind = kind, manualAcademicSyncStage = "동기화 준비 중…") }
        try {
            api.sync(kind, studentId, password) { step ->
                if (syncEpoch == stateEpoch) mutableState.update { it.copy(manualAcademicSyncStage = step) }
            }
            loadAll()
        } finally {
            if (syncEpoch == stateEpoch) mutableState.update { it.copy(manualAcademicSyncStage = null, manualAcademicSyncKind = null) }
        }
    }
    fun close() { closed = true; foreground = false; homeVisible = false; devicePortal?.cancel(); historyJob?.cancel(); scope.cancel(); api.client.close() }
}
