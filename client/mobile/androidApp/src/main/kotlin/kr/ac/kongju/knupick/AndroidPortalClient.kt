package kr.ac.kongju.knupick

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import kr.ac.kongju.knupick.data.AcademicField
import kr.ac.kongju.knupick.data.mergeAcademicSync
import kr.ac.kongju.knupick.data.DevicePortalClient
import kr.ac.kongju.knupick.data.DeviceCounselingClient
import kr.ac.kongju.knupick.data.CounselingAdvisor
import kr.ac.kongju.knupick.data.CounselingAdvisors
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.CounselingOptions
import kr.ac.kongju.knupick.data.CounselingReceipt
import kr.ac.kongju.knupick.data.CounselingRequests
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingRecord
import kr.ac.kongju.knupick.data.PortalCounselingSelection
import kr.ac.kongju.knupick.data.DevicePortalData
import kr.ac.kongju.knupick.data.DevicePortalLogin
import kr.ac.kongju.knupick.data.CanvasAccessToken
import kr.ac.kongju.knupick.data.CourseListObservation
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.LmsInboxEntry
import kr.ac.kongju.knupick.data.LmsInboxPage
import kr.ac.kongju.knupick.data.LMS_INBOX_OFFLINE_LIMIT
import kr.ac.kongju.knupick.data.LMS_INBOX_PAGE_SIZE
import kr.ac.kongju.knupick.data.LmsInboxCache
import kr.ac.kongju.knupick.data.LmsArchivePreview
import kr.ac.kongju.knupick.data.LmsInboxAttachment
import kr.ac.kongju.knupick.data.LmsInboxDraft
import kr.ac.kongju.knupick.data.LmsInboxMessageRemoval
import kr.ac.kongju.knupick.data.LmsCourseRecipientPage
import kr.ac.kongju.knupick.data.LmsRecipientRole
import kr.ac.kongju.knupick.data.LmsInboxConversation
import kr.ac.kongju.knupick.data.LmsInboxConversationMissing
import kr.ac.kongju.knupick.data.LmsCourseContent
import kr.ac.kongju.knupick.data.LmsAssignmentDetail
import kr.ac.kongju.knupick.data.LmsAssignmentAction
import kr.ac.kongju.knupick.data.LmsAssignmentComment
import kr.ac.kongju.knupick.data.LmsAssignmentCommentResult
import kr.ac.kongju.knupick.data.LmsAssignmentDraft
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.LmsClassicQuiz
import kr.ac.kongju.knupick.data.LmsQuizAttempt
import kr.ac.kongju.knupick.data.LmsQuizRequest
import kr.ac.kongju.knupick.data.LmsSubmissionStatus
import kr.ac.kongju.knupick.data.withAssignmentStatus
import kr.ac.kongju.knupick.data.withVideoStatus
import kr.ac.kongju.knupick.data.LmsCourseAnnouncement
import kr.ac.kongju.knupick.data.LmsCourseInvitation
import kr.ac.kongju.knupick.data.LmsInvitationDecision
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.withLocalTaskIds
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.TimetableTerm
import kr.ac.kongju.knupick.data.SchoolPortalLoginRequired
import kr.ac.kongju.knupick.data.userMessage
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalReportDraft
import kr.ac.kongju.knupick.data.PortalWriteStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.ConcurrentHashMap

internal suspend fun refreshTodoSources(
    refreshLms: suspend () -> Unit,
    refreshReports: suspend () -> Unit,
): Unit = coroutineScope {
    suspend fun failureOf(refresh: suspend () -> Unit): Exception? = try {
        refresh()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error
    }

    val lms = async { failureOf(refreshLms) }
    val reports = async { failureOf(refreshReports) }
    val lmsError = lms.await()
    val reportsError = reports.await()
    if (lmsError != null && reportsError != null) {
        throw IllegalArgumentException("${lmsError.userMessage()}\n${reportsError.userMessage()}", lmsError)
    }
    (lmsError ?: reportsError)?.let { throw it }
}

internal suspend fun readTodoLectures(
    courses: List<LmsCourse>,
    read: suspend (LmsCourse) -> List<LmsTask>,
    reconnect: suspend (LmsCourse) -> Boolean,
): Map<Int, List<LmsTask>> {
    val permits = Semaphore(3)
    suspend fun readCourses(batch: List<LmsCourse>) = coroutineScope {
        batch.map { course ->
            async {
                course to permits.withPermit {
                    withTimeoutOrNull(25_000) {
                        try {
                            Result.success(read(course))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    }
                }
            }
        }.awaitAll()
    }
    val first = readCourses(courses)
    val retry = first.mapNotNull { (course, result) ->
        val error = result?.exceptionOrNull()
        course.takeIf { error is LmsSessionExpired || (error is LmsFetchFailed && error.status == 400) }
    }
    val retried = if (retry.isNotEmpty() && withTimeoutOrNull(25_000) { reconnect(retry.first()) } == true)
        readCourses(retry) else emptyList()
    return (first + retried).mapNotNull { (course, result) ->
        result?.getOrNull()?.let { course.course_id to it }
    }.toMap()
}

class AndroidPortalClient(
    context: Context,
    private val reuseAcademicPortal: Boolean = true,
    private val parallelInitialSync: Boolean = true,
) : DevicePortalClient, DeviceCounselingClient {
    private val context = context.applicationContext
    private val store = AndroidAcademicStore(context.applicationContext)
    private val timetableStore = AndroidTimetableStore(this.context)
    private val credentials = AndroidSchoolCredentials(context.applicationContext)
    private val canvasTokens = AndroidCanvasTokens(context.applicationContext)
    override val supportsCanvasTokens = true
    override val supportsTimetableTermLookup = true
    override val supportsClassicQuiz = true
    private var activity: Activity? = null
    @Volatile private var accountVersion = 0L
    private val active = mutableSetOf<Request>()
    private var loginPortal: Job? = null
    private var counselingPrefetch: CounselingPrefetch? = null
    private val counselingHistoryLock = kotlinx.coroutines.sync.Mutex()
    private val counselingAdvisorsLock = kotlinx.coroutines.sync.Mutex()
    private val inboxListLock = kotlinx.coroutines.sync.Mutex()
    private val quizLocks = ConcurrentHashMap<Pair<Int, Long>, Mutex>()

    private class CounselingPrefetch(
        val server: String,
        val student: String,
        val version: Long,
        val pending: Map<PortalCounselingRecord, CompletableDeferred<PortalCounselingDetail?>>,
        var preferredKey: String? = null,
    )

    internal class Result(
        val data: DevicePortalData? = null, val lmsCookie: String = "",
        val boards: PortalBoardsSnapshot? = null, val credentialsVerified: Boolean = false,
        val boardSent: Boolean = false, val boardPostId: String? = null,
        val reportSubmission: String? = null, val reportSubmittedAt: String? = null,
        val questionReplies: List<PortalQuestionReply>? = null,
        val counseling: SchoolCounselingResult? = null,
        val timetable: JsonElement? = null,
    )
    internal class AcademicBatch(
        var section: PortalAcademicSection?,
        val nextSection: () -> PortalAcademicSection?,
        val onSection: (PortalAcademicSection?, DevicePortalData) -> Unit,
    )
    internal class InitialSync(val readBoards: Boolean) {
        val courses = CompletableDeferred<List<LmsCourse>>()
        val academicRead = CompletableDeferred<Unit>()
    }
    internal class Request(val studentId: String, var password: String?, val progress: (String) -> Unit,
                          val kind: String, val previous: DevicePortalData?, val boardCourses: List<LmsCourse> = emptyList(),
                          val boardDraft: PortalBoardDraft? = null, val reportDraft: PortalReportDraft? = null,
                          val reportTransfer: PortalReportTransfer? = null,
                          val previousReportSubmittedAt: String? = null,
                          val writeStage: ((PortalWriteStage) -> Unit)? = null,
                          val beforeBoardDispatch: (() -> Boolean)? = null,
                          val beforeReportDispatch: (() -> Boolean)? = null,
                          val boardCategory: PortalBoardCategory? = null,
                          val academicSection: PortalAcademicSection? = null,
                          val academicBatch: AcademicBatch? = null,
                          val questionTarget: PortalBoardTarget? = null,
                          val learningxCourseId: Int? = null,
                          val onAcademicRead: ((DevicePortalData) -> Unit)? = null,
                          val reuseAcademicPortal: Boolean = false,
                          val initialSync: InitialSync? = null,
                          val canvasCacheServer: String? = null,
                          val counseling: SchoolCounselingRequest? = null,
                          val academicFields: Set<AcademicField>? = null,
                          val timetableTerm: TimetableTerm? = null,
                          val allowPortalPassword: (() -> Boolean)? = null,
                          val backgroundBoardRead: Boolean = false,
                          val onBoardSnapshot: (suspend (PortalBoardsSnapshot) -> Unit)? = null) {
        val result = CompletableDeferred<Result>()
        val boardRead = CourseListRequests.begin()
        var boardsReadSoFar: PortalBoardsSnapshot? = null
        @Volatile var writeDispatched = false
    }
    fun attach(activity: Activity) {
        this.activity = activity
        SchoolPortalSessions.attach(activity)
    }
    fun detach(activity: Activity) {
        if (this.activity === activity) {
            cancel()
            this.activity = null
            SchoolPortalSessions.detach(activity)
        }
    }
    internal suspend fun warmUpPortal(server: String, student: String) =
        SchoolPortalSessions.warmUpSaved(context, server, student)

    override fun cached(serverUrl: String, studentId: String?) = store.read(serverUrl, studentId)
    override fun attachServer(previous: String, server: String, value: DevicePortalData) {
        synchronized(AndroidLmsBackground.accountGuard) {
            val snapshot = store.read(previous, value.student_id) ?: value
            save(server, snapshot)
            credentials.read(previous, value.student_id)?.let {
                credentials.saveVerified(server, value.student_id, it)
            }
            store.clear(previous)
        }
    }

    override fun canvasAccessToken(studentId: String) = canvasTokens.read(studentId)

    override suspend fun replaceCanvasToken(studentId: String, expected: CanvasAccessToken?, value: CanvasAccessToken?) {
        val version = accountVersion
        val server = AndroidSessionStore(context).serverUrl
        if (value != null && value.token != expected?.token) verifyCanvasToken(studentId, value)
        synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, studentId, version)
            canvasTokens.replace(studentId, expected, value)
        }
    }

    override suspend fun ensureCanvasToken(studentId: String, onStep: (String) -> Unit) {
        val version = accountVersion
        val server = AndroidSessionStore(context).serverUrl
        SchoolSyncCoordinator.mutex.withLock { ensureCanvasTokenLocked(server, studentId, version, onStep) }
    }

    private suspend fun ensureCanvasTokenLocked(server: String, studentId: String, version: Long, onStep: (String) -> Unit) {
        try {
            requireSchoolAccount(server, studentId, version)
            val existing = canvasTokens.read(studentId)
            if (existing != null) {
                try {
                    verifyCanvasToken(studentId, existing)
                    return
                } catch (_: LmsSessionExpired) {
                    canvasTokens.replace(studentId, existing, null)
                }
            }
            val cookieReader = AndroidLmsReader()
            try { cookieReader.verify(studentId) } finally { cookieReader.close() }
            onStep("학교 Canvas 토큰 발급 중…")
            val issued = issueCanvasToken(activity ?: context) ?: return
            verifyCanvasToken(studentId, issued)
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, studentId, version)
                canvasTokens.replace(studentId, null, issued)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.w("KnuLmsSync", "canvas_token_check_failed type=${error.javaClass.simpleName}")
        }
    }

    private suspend fun verifyCanvasToken(studentId: String, value: CanvasAccessToken) {
        val reader = AndroidLmsReader(sessionCookie = { null }, canvasToken = value.token)
        try { reader.verify(studentId) } finally { reader.close() }
    }

    override fun save(serverUrl: String, value: DevicePortalData) {
        synchronized(AndroidLmsBackground.accountGuard) {
            store.write(serverUrl, value)
            AndroidLmsBackground.foregroundSaved(context, serverUrl, value)
        }
    }
    override fun saveAcademicSync(serverUrl: String, value: DevicePortalData, scheduleLms: Boolean): DevicePortalData =
        synchronized(AndroidLmsBackground.accountGuard) {
            val previous = store.read(serverUrl)
            if (AndroidSessionStore(context).serverUrl != serverUrl ||
                (previous != null && previous.student_id != value.student_id)) throw CancellationException()
            val merged = value.mergeAcademicSync(previous)
            val cachedLms = if (scheduleLms) merged.lms?.let {
                AndroidCourseListStore(context, serverUrl, value.student_id).withCachedAssignmentTasks(it)
            } else null
            merged.copy(lms = cachedLms ?: merged.lms).also { snapshot ->
                store.write(serverUrl, snapshot)
                if (scheduleLms) AndroidLmsBackground.foregroundSaved(context, serverUrl, snapshot)
            }
        }
    override fun updateAcademicCache(serverUrl: String, studentId: String, edit: (DevicePortalData) -> DevicePortalData) =
        synchronized(AndroidLmsBackground.accountGuard) {
            if (AndroidSessionStore(context).serverUrl != serverUrl) return@synchronized null
            val previous = store.read(serverUrl)
            if (previous != null && previous.student_id != studentId) return@synchronized null
            val existing = previous ?: DevicePortalData(studentId, "", "", 0, synced_at = 0)
            edit(existing).takeIf { it != existing }?.also { store.write(serverUrl, it) }
        }
    override suspend fun saveLmsSync(serverUrl: String, value: DevicePortalData) {
        synchronized(AndroidLmsBackground.accountGuard) {
            val latest = store.read(serverUrl, value.student_id)
            val retained = value.retaining(latest)
            val saved = retained.copy(lms = retained.lms?.let {
                val oldRows = latest?.lms?.withRefreshedCourses(it)?.tasks.orEmpty()
                    .filter { task -> task.task_type == "assignment" || task.task_type == "quiz" }
                val data = it.copy(tasks = (it.tasks + oldRows).distinctBy { task -> task.external_id }.withLocalTaskIds())
                AndroidCourseListStore(context, serverUrl, value.student_id).withCachedAssignmentTasks(data)
            })
            store.write(serverUrl, saved)
            AndroidLmsBackground.foregroundSaved(context, serverUrl, saved, checkAlerts = true)
        }
        AndroidLmsBackground.checkManualAlerts(context, serverUrl, value.student_id)
    }
    override fun editLms(serverUrl: String, studentId: String, edit: (DeviceLmsData) -> DeviceLmsData): DevicePortalData? =
        synchronized(AndroidLmsBackground.accountGuard) {
            store.update(serverUrl, studentId) { latest ->
                latest.copy(lms = edit(latest.lms ?: return@update null), synced_at = latest.synced_at + 1)
            }?.also { AndroidLmsBackground.foregroundSaved(context, serverUrl, it) }
        }
    override fun clear(serverUrl: String) = synchronized(AndroidLmsBackground.accountGuard) {
        accountVersion++
        cancel()
        AndroidLmsBackground.stop(context)
        context.stopService(Intent(context, PortalWriteService::class.java))
        runCatching { PortalWriteQueue.get(context).signOut(serverUrl) }
        val student = store.read(serverUrl)?.student_id
        store.clear(serverUrl)
        if (student != null) {
            timetableStore.clear(student)
            AndroidNotificationHistory(context).clear("$serverUrl\n$student")
            AndroidCanvasReadCache(context, serverUrl, student).clear()
            AndroidCourseListStore(context, serverUrl, student).clear()
            AndroidLmsInboxStore(context, serverUrl, student).clear()
            AndroidClassicQuizDraftStore.clearAccount(context, serverUrl, student)
        }
        credentials.clear()
        canvasTokens.clear()
        SchoolPortalSessions.reset()
        CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
    }
    override suspend fun synchronize(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData {
        return requireNotNull(performWithSavedLogin(studentId, password, onStep, "portal").data)
    }
    override suspend fun synchronizeProfile(studentId: String, password: String?, onStep: (String) -> Unit): DevicePortalData =
        requireNotNull(performWithSavedLogin(studentId, password, onStep, "profile").data)
    override suspend fun synchronizeAcademic(
        studentId: String, section: PortalAcademicSection, onStep: (String) -> Unit,
    ): DevicePortalData =
        requireNotNull(performWithSavedLogin(studentId, null, onStep, "portal", academicSection = section).data)
    override suspend fun lookupTimetable(studentId: String, term: TimetableTerm): JsonElement? {
        val server = AndroidSessionStore(context).serverUrl
        val password = credentials.read(server, studentId)
        return try {
            readPortalWithRetry({}) { progress ->
                val request = Request(
                    studentId, password, progress, "portal", null,
                    academicFields = setOf(AcademicField.Timetable), timetableTerm = term,
                )
                runBrowser(request, server)
            }.timetable
        } catch (e: SchoolCredentialsRejected) {
            password?.let { credentials.discardRejected(server, studentId, it) }
            throw e
        }
    }

    override suspend fun cachedTimetable(serverUrl: String, studentId: String, term: TimetableTerm): JsonElement? {
        val version = accountVersion
        return withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(serverUrl, studentId, version)
                timetableStore.read(studentId, term)
            }
        }
    }

    override suspend fun saveTimetable(serverUrl: String, studentId: String, term: TimetableTerm, data: JsonElement) {
        val version = accountVersion
        withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                coroutineContext.ensureActive()
                requireSchoolAccount(serverUrl, studentId, version)
                timetableStore.write(studentId, term, data)
            }
        }
    }

    override suspend fun synchronizeAcademicBatch(
        studentId: String, first: PortalAcademicSection?, nextSection: () -> PortalAcademicSection?,
        onStep: (String) -> Unit, onSection: (PortalAcademicSection?, DevicePortalData) -> Unit, password: String?,
    ) {
        performWithSavedLogin(studentId, password, onStep, "portal",
            academicBatch = AcademicBatch(first, nextSection, onSection))
    }

    override suspend fun synchronizeAll(
        studentId: String, password: String?, onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
    ): DevicePortalData = if (parallelInitialSync && reuseAcademicPortal) {
        synchronizeInitial(studentId, password, onStep, onPartial)
    } else synchronizeWithBoards(studentId, password, onStep, "all", onPartial = onPartial)
    override suspend fun recoverSchoolData(
        previous: DevicePortalData, fields: Set<AcademicField>, includeLms: Boolean, password: String?,
        onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
        prepareLms: (suspend (suspend () -> Unit) -> Unit)?,
    ): DevicePortalData = when {
        prepareLms != null -> synchronizeInitial(previous.student_id, password, onStep, onPartial, fields, includeLms, prepareLms)
        fields.isEmpty() && !includeLms -> previous
        fields.isEmpty() -> synchronizeLms(previous, password, onStep)
        includeLms -> synchronizeInitial(previous.student_id, password, onStep, onPartial, fields)
        else -> requireNotNull(performWithSavedLogin(previous.student_id, password, onStep, "portal",
            previous, onAcademicRead = onPartial, academicFields = fields).data)
    }

    override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        authenticateSchool(studentId, password, onStep, reconnect = false)

    override suspend fun reauthenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        authenticateSchool(studentId, password, onStep, reconnect = true)

    private suspend fun authenticateSchool(
        studentId: String, password: String, onStep: (String) -> Unit, reconnect: Boolean,
    ): DevicePortalLogin = withContext(Dispatchers.Main.immediate) {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        val result = SchoolSyncCoordinator.mutex.withLock {
            val owner = activity ?: error("앱 화면을 연 상태에서 로그인해주세요.")
            loginPortal?.cancel()
            SchoolPortalSessions.prepareAuthentication()
            var authenticated = false
            val connecting = CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    SchoolPortalSessions.connectDuringLogin(owner, server, studentId, password) { authenticated }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
                        "login_portal_failed type=${error.javaClass.simpleName}")
                }
            }
            loginPortal = connecting
            try {
                val loggedIn = runBrowser(Request(studentId, password, onStep, "login", null), server, owner)
                require(loggedIn.lmsCookie.isNotBlank()) { "학교 LMS 로그인 세션을 확인하지 못했습니다." }
                if (reconnect) require(loggedIn.credentialsVerified) { "학교 LMS에서 새 비밀번호를 확인하지 못했습니다." }
                requireSchoolAccount(server, studentId, version)
                if (loggedIn.credentialsVerified) {
                    credentials.saveVerified(server, studentId, password)
                    if (reconnect) {
                        require(credentials.read(server, studentId) == password) { "휴대폰에 새 비밀번호를 저장하지 못했습니다." }
                    }
                    SchoolPortalSessions.passwordVerified(server, studentId)
                }
                authenticated = true
                loggedIn
            } finally {
                if (!authenticated) {
                    connecting.cancel()
                    SchoolPortalSessions.reset(clearPasswordRejection = false)
                }
            }
        }
        if (reconnect) {
            onStep("통합정보시스템 다시 연결 중…")
            SchoolPortalSessions.warmUp(context, server, studentId) { password }
            requireSchoolAccount(server, studentId, version)
        }
        DevicePortalLogin(studentId, result.lmsCookie)
    }
    override suspend fun savedSchoolPassword(serverUrl: String, studentId: String): String? =
        withContext(Dispatchers.IO) { credentials.read(serverUrl, studentId) }

    private fun requireSchoolAccount(server: String, student: String, version: Long) {
        val storedStudent = store.read(server)?.student_id
        if (version != accountVersion || AndroidSessionStore(context).serverUrl != server ||
            (storedStudent != null && storedStudent != student)) {
            throw CancellationException("학교 계정이 변경되었습니다.")
        }
    }

    private suspend fun runCounseling(
        server: String, student: String, version: Long, task: SchoolCounselingRequest,
        browserContext: Context? = activity,
        writeStage: ((PortalWriteStage) -> Unit)? = null,
        retryWhenExpired: () -> Boolean = { true },
    ): SchoolCounselingResult = withContext(Dispatchers.Main.immediate) {
        requireSchoolAccount(server, student, version)
        val password = credentials.read(server, student)
        suspend fun visit(): SchoolCounselingResult {
            requireSchoolAccount(server, student, version)
            val request = Request(student, password, {}, "counseling", null, writeStage = writeStage, counseling = task)
            try {
                val result = requireNotNull(runBrowser(request, server, browserContext).counseling)
                requireSchoolAccount(server, student, version)
                return result
            } catch (error: SchoolPortalInterrupted) {
                if (request.writeDispatched) throw IllegalStateException("포털 접수 여부를 확인해 주세요.")
                throw error
            }
        }
        try { try { visit() } catch (error: SchoolPortalSessionExpired) { if (retryWhenExpired()) visit() else throw error } }
        catch (error: SchoolCredentialsRejected) {
            password?.let { credentials.discardRejected(server, student, it) }
            throw error
        }
    }

    override suspend fun counselingAdvisors(server: String, student: String, refresh: Boolean): CounselingAdvisors {
        val version = accountVersion
        val cache = AndroidCounselingAdvisorCache(context, server, student)
        suspend fun cached() = withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                cache.read()?.let { CounselingAdvisors(success = true, advisors = it) }
            }
        }
        if (!refresh) cached()?.let { return it }
        return counselingAdvisorsLock.withLock {
            if (!refresh) cached()?.let { return@withLock it }
            try {
                val result = requireNotNull(runCounseling(server, student, version, SchoolCounselingRequest.Directory).advisors)
                withContext(Dispatchers.IO) {
                    synchronized(AndroidLmsBackground.accountGuard) {
                        requireSchoolAccount(server, student, version)
                        cache.write(result.advisors)
                    }
                }
                result
            } catch (_: SchoolPortalLoginRequired) {
                CounselingAdvisors(success = false, needs_reconnect = true)
            }
        }
    }

    override suspend fun searchCounselingAdvisors(server: String, student: String, name: String): CounselingAdvisors {
        val query = name.trim()
        require(query.count { !it.isWhitespace() } >= 2) { "교수 이름을 두 글자 이상 입력해 주세요." }
        val version = accountVersion
        return try {
            requireNotNull(runCounseling(server, student, version, SchoolCounselingRequest.Search(query)).advisors)
        } catch (_: SchoolPortalLoginRequired) {
            CounselingAdvisors(success = false, needs_reconnect = true)
        }
    }

    override suspend fun counselingOptions(
        server: String, student: String, advisor: CounselingAdvisor?, mode: String,
    ): CounselingOptions {
        if (advisor == null) {
            val result = counselingAdvisors(server, student, refresh = false)
            return CounselingOptions(result.success, result.needs_reconnect, result.advisors)
        }
        val version = accountVersion
        return try {
            requireNotNull(runCounseling(server, student, version, SchoolCounselingRequest.Options(advisor, mode)).options)
        } catch (_: SchoolPortalLoginRequired) {
            CounselingOptions(success = false, needs_reconnect = true)
        }
    }

    override suspend fun counselingHistory(server: String, student: String): CounselingRequests =
        withContext(Dispatchers.IO) {
            requireSchoolAccount(server, student, accountVersion)
            CounselingRequests(AndroidCounselingJournal(context, server, student).entries().take(30).map { it.summary() })
        }

    override suspend fun cachedPortalCounselingHistory(server: String, student: String): PortalCounselingHistory? {
        val version = accountVersion
        return withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                AndroidCounselingHistoryCache(context, server, student).history()
            }
        }
    }

    override suspend fun portalCounselingHistory(
        server: String, student: String, from: String?, to: String?,
        onHistory: (PortalCounselingHistory) -> Unit,
    ): PortalCounselingHistory {
        val start = from?.let(java.time.LocalDate::parse)
        val end = to?.let(java.time.LocalDate::parse)
        require(start == null || end == null || start <= end) { "종료일은 시작일 이후여야 합니다." }
        val version = accountVersion
        return withContext(Dispatchers.Main.immediate) {
            counselingHistoryLock.withLock {
                val cache = AndroidCounselingHistoryCache(context, server, student)
                var published: PortalCounselingHistory? = null
                var batch: CounselingPrefetch? = null
                suspend fun <T> accessCache(action: () -> T): T = withContext(Dispatchers.IO) {
                    synchronized(AndroidLmsBackground.accountGuard) {
                        requireSchoolAccount(server, student, version)
                        action()
                    }
                }
                val prefetch = SchoolCounselingRequest.HistoryPrefetch(
                    onHistory = { history ->
                        val stored = accessCache { cache.saveHistory(history) }
                        val cachedKeys = stored.cachedKeys
                        val records = history.items.filter { it.portal_key in cachedKeys }.distinctBy { it.portal_key }
                            .sortedWith(compareByDescending<PortalCounselingRecord> { it.applied_date.orEmpty() }
                                .thenByDescending { it.counseling_date.orEmpty() })
                        val current = CounselingPrefetch(server, student, version, records.associateWith { CompletableDeferred() })
                        batch = current
                        counselingPrefetch = current
                        published = stored
                        onHistory(stored)
                        val cached = accessCache { records.associateWith { cache.detail(it) } }
                        for ((record, detail) in cached) {
                            if (detail != null) current.pending.getValue(record).complete(detail)
                        }
                        records.filter { cached[it] == null }
                    },
                    onDetail = { record, detail ->
                        if (detail != null) accessCache { cache.saveDetail(record, detail) }
                        batch?.pending?.get(record)?.complete(detail)
                    },
                    preferredKey = { batch?.preferredKey },
                )
                try {
                    val task = SchoolCounselingRequest.History(from, to, prefetch = prefetch)
                    val fetched = runCounseling(server, student, version, task) { published == null }
                    requireNotNull(published ?: fetched.history)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    published ?: if (error is SchoolPortalLoginRequired) {
                        PortalCounselingHistory(success = false, needs_reconnect = true)
                    } else throw error
                } finally {
                    batch?.pending?.values?.forEach { it.complete(null) }
                    if (counselingPrefetch === batch) counselingPrefetch = null
                }
            }
        }
    }

    override suspend fun portalCounselingDetail(
        server: String, student: String, selection: PortalCounselingSelection,
    ): PortalCounselingDetail {
        val version = accountVersion
        val record = selection.record
        val key = requireNotNull(record.portal_key)
        val cache = AndroidCounselingHistoryCache(context, server, student)
        suspend fun cached() = withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                cache.detail(record)
            }
        }
        cached()?.let { return it }
        val pending = withContext(Dispatchers.Main.immediate) {
            val batch = counselingPrefetch?.takeIf { it.server == server && it.student == student && it.version == version }
            batch?.pending?.get(record)?.also { batch.preferredKey = key }
        }
        pending?.await()?.let { return it }
        return counselingHistoryLock.withLock {
            cached()?.let { return@withLock it }
            try {
                val task = SchoolCounselingRequest.History(selection.from, selection.to, key)
                val detail = requireNotNull(runCounseling(server, student, version, task).detail)
                withContext(Dispatchers.IO) {
                    synchronized(AndroidLmsBackground.accountGuard) {
                        requireSchoolAccount(server, student, version)
                        cache.saveDetail(record, detail)
                    }
                }
                detail
            } catch (_: SchoolPortalLoginRequired) {
                PortalCounselingDetail(success = false, needs_reconnect = true)
            }
        }
    }

    override suspend fun submitCounseling(
        server: String, student: String, application: CounselingApplication,
    ): CounselingReceipt {
        val version = accountVersion
        withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                PortalWriteQueue.get(context).enqueue(server, student, application)
            }
        }
        runCatching { PortalWriteService.resume(context) }
        return CounselingReceipt("queued")
    }

    override fun portalCounselingCancellations(server: String, student: String) =
        PortalWriteQueue.get(context).jobs.map { jobs ->
            jobs.filter { it.server == server && it.student == student }.mapNotNull { job ->
                job.counselingCancellation?.record?.portal_key?.let { it to job.cancellationStatus() }
            }.toMap()
        }.distinctUntilChanged()

    override suspend fun cancelPortalCounseling(server: String, student: String, selection: PortalCounselingSelection) {
        val version = accountVersion
        withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                val from = java.time.LocalDate.parse(selection.from)
                val to = java.time.LocalDate.parse(selection.to)
                require(from <= to) { "상담 조회 기간을 확인해 주세요." }
                PortalWriteQueue.get(context).enqueueCancellation(server, student, selection)
            }
        }
        PortalWriteService.resume(context)
    }

    override suspend fun checkPortalCounselingCancellation(server: String, student: String, portalKey: String) {
        val version = accountVersion
        withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                PortalWriteQueue.get(context).checkCancellation(server, student, portalKey)
            }
        }
        PortalWriteService.resume(context)
    }

    internal suspend fun runQueuedCounselingCancellation(
        job: PortalWriteJob, onStage: (PortalWriteStage) -> Unit, beforeDispatch: (() -> Boolean)? = null,
    ): Boolean {
        val version = accountVersion
        val selection = requireNotNull(job.counselingCancellation)
        val key = requireNotNull(selection.record.portal_key)
        val task = SchoolCounselingRequest.Cancellation(selection, beforeDispatch)
        if (beforeDispatch != null) onStage(PortalWriteStage.FindingTarget)
        val outcome = runCounseling(job.server, job.student, version, task, context, onStage).cancellation
        val done = outcome == CounselingCancellationObservation.Canceled || outcome == CounselingCancellationObservation.Removed
        if (done) withContext(Dispatchers.IO) {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(job.server, job.student, version)
                AndroidCounselingHistoryCache(context, job.server, job.student)
                    .confirmCancellation(key, removed = outcome == CounselingCancellationObservation.Removed)
            }
        }
        return done
    }

    internal suspend fun submitQueuedCounseling(
        job: PortalWriteJob, onStage: (PortalWriteStage) -> Unit, beforeDispatch: () -> Boolean,
    ): CounselingReceipt {
        val server = job.server
        val student = job.student
        val application = requireNotNull(job.counseling)
        val version = accountVersion
        return SchoolSyncCoordinator.mutex.withLock {
            requireSchoolAccount(server, student, version)
            val journal = AndroidCounselingJournal(context, server, student)
            val id = AndroidCounselingJournal.id(application)
            val existing = journal.entryFor(application)
            if (existing != null) {
                if (!beforeDispatch()) return@withLock CounselingReceipt("verification_required")
                onStage(PortalWriteStage.Confirming)
                return@withLock verifyCounselingEntry(server, student, version, journal, existing, context)
            }
            if (journal.hasUnidentifiedDispatchFor(application)) return@withLock CounselingReceipt("verification_required")
            var dispatched = false
            val task = SchoolCounselingRequest.Submit(application) { baseline ->
                synchronized(AndroidLmsBackground.accountGuard) {
                    requireSchoolAccount(server, student, version)
                    require(!journal.hasPendingReceiptFor(application, baseline.advisorId)) {
                        "같은 상담의 기존 신청 건을 포털에서 먼저 확인해 주세요."
                    }
                    // A restart between the two saves will find this record and only look up the receipt.
                    dispatched = journal.dispatch(AndroidCounselingJournal.Entry(id, application, baseline = baseline))
                    dispatched && beforeDispatch()
                }
            }
            try {
                onStage(PortalWriteStage.Connecting)
                val receipt = runCounseling(server, student, version, task, context, onStage).receiptKey
                if (receipt != null && journal.markSubmitted(id, receipt)) {
                    CounselingReceipt("submitted")
                } else CounselingReceipt("verification_required")
            } catch (error: CancellationException) {
                throw error
            } catch (_: SchoolPortalLoginRequired) {
                CounselingReceipt("needs_reconnect")
            } catch (error: Exception) {
                if (!dispatched) throw error
                CounselingReceipt("verification_required")
            }
        }
    }

    override suspend fun verifyCounseling(server: String, student: String, id: String): CounselingReceipt =
        verifyCounseling(server, student, id, activity)

    internal suspend fun confirmQueuedCounseling(job: PortalWriteJob): CounselingReceipt {
        val version = accountVersion
        return SchoolSyncCoordinator.mutex.withLock {
            requireSchoolAccount(job.server, job.student, version)
            val journal = AndroidCounselingJournal(context, job.server, job.student)
            val entry = journal.entryFor(requireNotNull(job.counseling)) ?: error("이 휴대폰의 상담 신청 내역을 찾지 못했습니다.")
            verifyCounselingEntry(job.server, job.student, version, journal, entry, context)
        }
    }

    private suspend fun verifyCounseling(server: String, student: String, id: String, browserContext: Context?): CounselingReceipt {
        val version = accountVersion
        return SchoolSyncCoordinator.mutex.withLock {
            requireSchoolAccount(server, student, version)
            val journal = AndroidCounselingJournal(context, server, student)
            val entry = journal.entries().firstOrNull { it.id == id }
                ?: error("이 휴대폰의 상담 신청 내역을 찾지 못했습니다.")
            verifyCounselingEntry(server, student, version, journal, entry, browserContext)
        }
    }

    private suspend fun verifyCounselingEntry(
        server: String, student: String, version: Long, journal: AndroidCounselingJournal,
        entry: AndroidCounselingJournal.Entry, browserContext: Context?,
    ): CounselingReceipt {
        if (entry.submitted) return CounselingReceipt("submitted")
        val baseline = entry.baseline ?: return CounselingReceipt("verification_required")
        return try {
            val result = runCounseling(server, student, version,
                SchoolCounselingRequest.Verify(entry.application, baseline), browserContext)
            val receipt = result.receiptKey
            if (receipt != null && journal.markSubmitted(entry.id, receipt)) {
                CounselingReceipt("submitted")
            } else CounselingReceipt("verification_required")
        } catch (_: SchoolPortalLoginRequired) {
            CounselingReceipt("needs_reconnect")
        }
    }

    override suspend fun lmsSessionCookie(): String? = withContext(Dispatchers.Main) {
        CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr")?.takeIf { it.isNotBlank() }
    }
    override suspend fun synchronizeLms(
        previous: DevicePortalData, password: String?, onStep: (String) -> Unit,
    ): DevicePortalData {
        val student = previous.student_id
        if (canvasTokens.read(student) == null) return synchronizeWithBoards(student, password, onStep, "lms", previous)
        onStep("학교 Canvas 과제·공지 확인 중…")
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        fun current() = AndroidSessionStore(context).serverUrl == server && accountVersion == version
        val fresh = withVerifiedSchoolLms("할 일", student, useCache = true, access = LmsAccess.SharedCourseRead) {
            val canvas = read(student, previous.lms)
            val cache = AndroidCourseListStore(context, server, student)
            coroutineScope {
                val assignments = async { cache.refreshAssignmentLists(canvas.courses, ::current) { courseAssignments(it.course_id) } }
                val withLectures = withLectureTasks(canvas, canvas.courses.filter { it.course_id in canvas.favoriteIds() })
                assignments.await()
                cache.withCachedAssignmentTasks(withLectures)
            }
        }
        return previous.copy(lms = fresh.retaining(previous.lms), synced_at = System.currentTimeMillis(), warnings = emptyList())
    }

    private suspend fun AndroidLmsReader.withLectureTasks(canvas: DeviceLmsData, courses: List<LmsCourse>): DeviceLmsData {
        val lectures = withTimeoutOrNull(25_000) {
            readTodoLectures(courses, ::pendingLectures) { false }
        }.orEmpty()
        return canvas.withRefreshedTasks(lectures.keys, setOf("lecture"), lectures.values.flatten())
    }

    internal suspend fun sendPortalBoard(
        job: PortalWriteJob, onStage: (PortalWriteStage) -> Unit, beforeDispatch: () -> Boolean,
    ): PortalBoardSendResult {
        val draft = requireNotNull(job.draft)
        val server = job.server
        val student = job.student
        return SchoolSyncCoordinator.mutex.withLock {
            val cached = store.read(server, student)
            val courseId = draft.request.courseId
            val course = cached?.lms?.courses?.firstOrNull { it.course_id == courseId }
            if (course == null || !job.matches(AndroidSessionStore(context).serverUrl, cached.student_id, cached.portal_boards)) {
                return@withLock PortalBoardSendResult.Rejected("포털과 연결된 과목을 확인하지 못했습니다.")
            }
            val transfer = try {
                job.file?.let {
                    onStage(PortalWriteStage.PreparingFile)
                    PortalReportTransfer.read(context.contentResolver, it)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                return@withLock PortalBoardSendResult.Rejected((e as? IllegalArgumentException)?.message
                    ?: "선택한 파일을 읽지 못했습니다.")
            }
            val password = credentials.read(server, student)
            val request = Request(student, password, {}, "eclass", null, listOf(course), boardDraft = draft,
                reportTransfer = transfer, writeStage = onStage, beforeBoardDispatch = beforeDispatch)
            try {
                onStage(PortalWriteStage.Connecting)
                val result = kotlinx.coroutines.withTimeoutOrNull(120_000) { runSchoolBrowser(context, server, request) }
                if (result?.boardSent == true || result?.boardPostId != null) {
                    PortalBoardSendResult.Sent(result.boardPostId)
                } else if (request.writeDispatched) PortalBoardSendResult.Unconfirmed
                else PortalBoardSendResult.Rejected("학교 등록 화면이 응답하지 않았습니다. 다시 시도해주세요.")
            } catch (e: CancellationException) { throw e }
            catch (e: SchoolCredentialsRejected) {
                password?.let { credentials.discardRejected(server, student, it) }
                PortalBoardSendResult.Rejected(e.message.orEmpty())
            } catch (e: PortalBoardWriteRejected) {
                PortalBoardSendResult.Rejected(e.message.orEmpty(), beforeWrite = e.beforeWrite)
            } catch (e: Exception) {
                if (request.writeDispatched) PortalBoardSendResult.Unconfirmed
                else PortalBoardSendResult.Rejected((e as? IllegalArgumentException)?.message
                    ?: "학교 등록 화면을 연결하지 못했습니다.")
            }
        }
    }

    internal suspend fun confirmPortalPost(
        job: PortalWriteJob, schoolId: String?, viewer: Activity?,
    ): String? = SchoolSyncCoordinator.mutex.withLock {
        val cached = store.read(job.server, job.student) ?: return@withLock null
        if (!job.matches(AndroidSessionStore(context).serverUrl, cached.student_id, cached.portal_boards)) return@withLock null
        val course = cached.lms?.courses?.firstOrNull { it.course_id == job.courseId } ?: return@withLock null
        val browserContext = viewer?.takeUnless { it.isFinishing || it.isDestroyed } ?: context
        val posts = refreshPortalBoardCategory(job.server, job.student, course, job.request.action.category, browserContext)
            ?: return@withLock null
        job.confirmedPost(posts, schoolId)
    }

    internal suspend fun refreshPortalBoardCategory(
        server: String, student: String, course: LmsCourse, category: PortalBoardCategory,
        browserContext: Context = activity ?: context,
    ): List<PortalBoardPost>? {
        val fresh = readPortalBoards(browserContext, server, student, listOf(course), category = category) ?: return null
        val saved = synchronized(AndroidLmsBackground.accountGuard) {
            if (AndroidSessionStore(context).serverUrl != server) return@synchronized null
            store.update(server, student) { latest ->
                val boards = latest.portal_boards?.withCategoryFrom(fresh, course.course_id, category)
                    ?: return@update null
                val updatedAt = if (category == PortalBoardCategory.Reports && boards != latest.portal_boards)
                    maxOf(System.currentTimeMillis(), latest.synced_at + 1) else latest.synced_at
                latest.copy(portal_boards = boards, synced_at = updatedAt)
            }
        }
        return saved?.portal_boards?.courses?.get(course.course_id)?.get(category)
    }

    internal suspend fun submitPortalReport(
        job: PortalWriteJob,
        onStage: (PortalWriteStage) -> Unit,
        beforeDispatch: () -> Boolean,
    ): PortalBoardSendResult {
        val server = job.server
        val student = job.student
        val file = requireNotNull(job.file)
        val draft = PortalReportDraft(job.request, file, job.replacing)
        return SchoolSyncCoordinator.mutex.withLock {
            val cached = store.read(server, student)
            val course = cached?.lms?.courses?.firstOrNull { it.course_id == job.courseId }
            if (course == null || !job.matches(AndroidSessionStore(context).serverUrl, cached.student_id, cached.portal_boards)) {
                return@withLock PortalBoardSendResult.Rejected("학교 리포트와 과목을 확인하지 못했습니다.")
            }
            onStage(PortalWriteStage.PreparingFile)
            val transfer = try { PortalReportTransfer.read(context.contentResolver, file) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                return@withLock PortalBoardSendResult.Rejected((e as? IllegalArgumentException)?.message
                    ?: "선택한 파일을 읽지 못했습니다. 다시 선택해주세요.")
            }
            val password = credentials.read(server, student)
            val request = Request(student, password, {}, "eclass", null, listOf(course),
                reportDraft = draft, reportTransfer = transfer, previousReportSubmittedAt = job.previousSubmittedAt,
                writeStage = onStage, beforeReportDispatch = beforeDispatch)
            try {
                onStage(PortalWriteStage.Connecting)
                val result = kotlinx.coroutines.withTimeoutOrNull(180_000) { runSchoolBrowser(context, server, request) }
                when {
                    result?.reportSubmission != null && result.reportSubmittedAt != null -> {
                        if (saveReportReceipt(job, result.reportSubmission, result.reportSubmittedAt)) PortalBoardSendResult.Sent()
                        else PortalBoardSendResult.Unconfirmed
                    }
                    request.writeDispatched -> PortalBoardSendResult.Unconfirmed
                    else -> PortalBoardSendResult.Rejected("학교 리포트 제출 화면이 응답하지 않았습니다.")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: SchoolCredentialsRejected) {
                password?.let { credentials.discardRejected(server, student, it) }
                PortalBoardSendResult.Rejected(e.message.orEmpty())
            } catch (e: PortalBoardWriteRejected) {
                PortalBoardSendResult.Rejected(e.message.orEmpty())
            } catch (e: Exception) {
                if (request.writeDispatched) PortalBoardSendResult.Unconfirmed
                else PortalBoardSendResult.Rejected((e as? IllegalArgumentException)?.message ?: "학교 리포트 제출에 실패했습니다.")
            }
        }
    }

    internal suspend fun confirmPortalReport(job: PortalWriteJob): Boolean = SchoolSyncCoordinator.mutex.withLock {
        val cached = store.read(job.server, job.student) ?: return@withLock false
        if (!job.matches(AndroidSessionStore(context).serverUrl, cached.student_id, cached.portal_boards)) return@withLock false
        if (job.newReceipt(cached.portal_boards) != null) return@withLock true
        val course = cached.lms?.courses?.firstOrNull { it.course_id == job.courseId } ?: return@withLock false
        val snapshot = readPortalBoards(context, job.server, job.student, listOf(course))
        val report = job.newReceipt(snapshot) ?: return@withLock false
        saveReportReceipt(job, report.submission, report.submitted_at)
    }

    private fun saveReportReceipt(job: PortalWriteJob, submission: String, submittedAt: String): Boolean =
        synchronized(AndroidLmsBackground.accountGuard) {
            val server = AndroidSessionStore(context).serverUrl
            store.update(job.server, job.student) { latest ->
                if (!job.matches(server, latest.student_id, latest.portal_boards)) return@update null
                val boards = latest.portal_boards?.withReportSubmission(job.courseId, job.reportId, submission, submittedAt)
                    ?: return@update null
                val category = PortalBoardCategory.Reports
                val checks = boards.checked[job.courseId].orEmpty()
                val observation = CourseListRequests.begin().copy(checkedAt = checks[category]?.checkedAt ?: 0)
                val updated = boards.copy(checked = boards.checked + (job.courseId to (checks + (category to observation))))
                latest.copy(portal_boards = updated, synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
            } != null
        }

    private suspend fun synchronizeInitial(
        studentId: String, password: String?, onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
        academicFields: Set<AcademicField>? = null, includeLms: Boolean = true,
        prepareLms: (suspend (suspend () -> Unit) -> Unit)? = null,
    ): DevicePortalData = SchoolSyncCoordinator.mutex.withLock {
        coroutineScope {
            val server = AndroidSessionStore(context).serverUrl
            val version = accountVersion
            val loginSecret = password ?: credentials.read(server, studentId)
            val empty = DevicePortalData(studentId, "", "", 0, synced_at = 0)
            var snapshot = cached(server, studentId) ?: empty
            val initial = InitialSync(readBoards = includeLms && (academicFields == null || snapshot.portal_boards == null))
            val remaining = academicFields?.toMutableSet()
            val lms = async {
                val cache = AndroidCourseListStore(context, server, studentId)
                fun current() = AndroidSessionStore(context).serverUrl == server && accountVersion == version
                suspend fun readLegacy(): DeviceLmsData? =
                    runBrowser(Request(studentId, null, {}, "lms", empty, initialSync = initial)).data?.lms?.let {
                        withLegacyAssignmentLists(server, studentId, it)
                    }
                suspend fun read(): DeviceLmsData? {
                    if (canvasTokens.read(studentId) == null) return readLegacy()
                    return withContext(Dispatchers.IO) {
                        val source = schoolCanvasReader(context, studentId, AndroidCanvasReadCache(context, server, studentId) {
                            AndroidSessionStore(context).serverUrl == server
                        })
                        try {
                            val canvas = source.read(studentId, snapshot.lms, onCourses = { initial.courses.complete(it) })
                            coroutineScope {
                                val assignments = async {
                                    cache.refreshAssignmentLists(canvas.courses, ::current) { source.courseAssignments(it.course_id) }
                                }
                                val withLectures = source.withLectureTasks(canvas, canvas.courses)
                                assignments.await()
                                cache.withCachedAssignmentTasks(withLectures)
                            }
                        } finally { source.close() }
                    }
                }
                try {
                    prepareLms?.invoke {
                        ensureCanvasTokenLocked(server, studentId, version) { step ->
                            if (initial.academicRead.isCompleted) onStep(step)
                        }
                    }
                    if (!includeLms) return@async snapshot.lms
                    val data = try {
                        read()
                    } catch (_: LmsSessionExpired) {
                        initial.academicRead.await()
                        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "initial_lms_reconnect")
                        if (reconnectSchoolLms(activity ?: context, server, studentId, loginSecret)) read() else null
                    }
                    if (data != null) {
                        snapshot = snapshot.copy(lms = data, synced_at = System.currentTimeMillis())
                        onPartial(snapshot)
                    }
                    data
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "initial_lms_failed type=${error.javaClass.simpleName}")
                    null
                } finally {
                    initial.courses.complete(emptyList())
                }
            }
            val academic = try {
                readPortalWithRetry(onStep) { progress ->
                    if (remaining?.isEmpty() == true) return@readPortalWithRetry Result(data = snapshot)
                    val previous = snapshot.takeIf { remaining != null }
                    runBrowser(Request(studentId, loginSecret, progress, "portal", previous, onAcademicRead = { data ->
                        snapshot = data.retaining(snapshot)
                        onPartial(snapshot)
                        remaining?.removeAll(data.academic_observations.keys)
                    }, reuseAcademicPortal = true, initialSync = initial, academicFields = remaining?.toSet()))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (error is SchoolCredentialsRejected && loginSecret != null) {
                    credentials.discardRejected(server, studentId, loginSecret)
                }
                initial.academicRead.complete(Unit)
                lms.await()
                throw error
            } finally {
                initial.academicRead.complete(Unit)
            }
            if (password != null && academic.credentialsVerified) credentials.saveVerified(server, studentId, password)
            academic.boards?.let { boards ->
                snapshot = snapshot.copy(portal_boards = boards, synced_at = System.currentTimeMillis())
                onPartial(snapshot)
            }
            val lmsData = lms.await()
            val boards = academic.boards ?: if (initial.readBoards) {
                reconnectBoards(server, studentId, initial.courses.await(), loginSecret, onStep, "all")
            } else null
            val warnings = if (includeLms && lmsData == null) snapshot.warnings + "LMS를 가져오지 못했습니다. 이전 자료를 유지했습니다."
                else snapshot.warnings
            snapshot.copy(portal_boards = boards ?: snapshot.portal_boards, warnings = warnings)
        }
    }

    private suspend fun synchronizeWithBoards(
        studentId: String, password: String?, onStep: (String) -> Unit, kind: String,
        previous: DevicePortalData? = null, onPartial: ((DevicePortalData) -> Unit)? = null,
    ): DevicePortalData {
        val server = AndroidSessionStore(context).serverUrl
        val result = performWithSavedLogin(studentId, password, onStep, kind, previous, onAcademicRead = onPartial)
        val raw = requireNotNull(result.data)
        val data = if (kind == "lms") raw.lms?.let { raw.copy(lms = withLegacyAssignmentLists(server, studentId, it)) } ?: raw else raw
        val boards = result.boards ?: reconnectBoards(server, studentId, data.lms?.courses.orEmpty(), password, onStep, kind)
        return boards?.let { data.copy(portal_boards = it) } ?: data
    }

    private suspend fun withLegacyAssignmentLists(server: String, student: String, lms: DeviceLmsData): DeviceLmsData =
        withContext(Dispatchers.IO) {
            val version = accountVersion
            val session = AndroidSessionStore(context)
            val cache = AndroidCourseListStore(context, server, student)
            fun current() = session.serverUrl == server && accountVersion == version
            val reader = schoolCanvasReader(context, student, AndroidCanvasReadCache(context, server, student, ::current))
            try {
                reader.verify(student)
                cache.refreshAssignmentLists(lms.courses, ::current) { reader.courseAssignments(it.course_id) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsRefresh", "legacy_assignment_lists_failed type=${error.javaClass.simpleName}")
            } finally { reader.close() }
            cache.withCachedAssignmentTasks(lms)
        }

    private suspend fun reconnectBoards(
        server: String, studentId: String, courses: List<LmsCourse>, password: String?, onStep: (String) -> Unit, kind: String,
    ): PortalBoardsSnapshot? {
        if (courses.none { !it.term.isNullOrBlank() }) return null
        val started = SystemClock.elapsedRealtime()
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "phase=boards_reconnect event=start kind=$kind")
        val snapshot = readPortalBoards(activity ?: context, server, studentId, courses, password, onStep)
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync",
            "phase=boards_reconnect event=end kind=$kind success=${snapshot != null} elapsed_ms=${SystemClock.elapsedRealtime() - started}")
        return snapshot
    }

    private suspend fun readPortalWithRetry(onStep: (String) -> Unit, read: suspend ((String) -> Unit) -> Result): Result =
        try { read(onStep) }
        catch (_: SchoolPortalInterrupted) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "academic_retry")
            onStep("포털을 다시 연결하는 중…")
            try { read { step -> onStep("재시도 · $step") } }
            catch (_: SchoolPortalSessionExpired) {
                throw SchoolPortalLoginRequired("학교 로그인 상태를 복구하지 못했습니다. 비밀번호를 다시 입력해주세요.")
            }
        }

    private suspend fun performWithSavedLogin(
        studentId: String, password: String?, onStep: (String) -> Unit, kind: String,
        previous: DevicePortalData? = null,
        academicSection: PortalAcademicSection? = null,
        academicBatch: AcademicBatch? = null,
        onAcademicRead: ((DevicePortalData) -> Unit)? = null,
        academicFields: Set<AcademicField>? = null,
    ): Result {
        val server = AndroidSessionStore(context).serverUrl
        val loginSecret = password ?: credentials.read(server, studentId)
        val remaining = academicFields?.toMutableSet()
        val publish: ((DevicePortalData) -> Unit)? = onAcademicRead?.let { save ->
            { data ->
                save(data)
                remaining?.removeAll(data.academic_observations.keys)
            }
        }
        return try {
            val result = readPortalWithRetry(onStep) { progress ->
                val section = academicBatch?.section ?: academicSection
                val requestKind = if (academicBatch != null && section == null) "profile" else kind
                val saved = when {
                    remaining != null -> cached(server, studentId) ?: previous
                    section == null -> previous
                    else -> cached(server, studentId)?.takeIf {
                        it.name.isNotBlank() && it.major.isNotBlank() && it.year in 0..12
                    }
                }
                if (remaining?.isEmpty() == true) return@readPortalWithRetry Result(data = saved)
                perform(studentId, loginSecret, progress, requestKind, saved, academicSection, academicBatch, publish,
                    canvasCacheServer = server.takeIf { requestKind == "lms" }, academicFields = remaining?.toSet())
            }
            if (password != null && result.credentialsVerified) credentials.saveVerified(server, studentId, password)
            result
        }
        catch (e: SchoolCredentialsRejected) {
            loginSecret?.let { credentials.discardRejected(server, studentId, it) }
            throw e
        }
    }
    private fun updateSchoolSnapshot(
        server: String, student: String, edit: (DevicePortalData) -> DevicePortalData,
    ) = synchronized(AndroidLmsBackground.accountGuard) {
        if (AndroidSessionStore(context).serverUrl != server) throw CancellationException()
        store.update(server, student) { latest ->
            val updated = edit(latest)
            if (updated == latest) null
            else updated.copy(synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
        }
    }

    private suspend fun <T> measureLmsRefresh(tab: String, read: suspend () -> T): T {
        val start = SystemClock.elapsedRealtime()
        var outcome = "interrupted"
        if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsRefresh", "tab=$tab event=start")
        try {
            return read().also { outcome = "complete" }
        } finally {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuLmsRefresh",
                "tab=$tab event=end outcome=$outcome elapsed_ms=${SystemClock.elapsedRealtime() - start}")
        }
    }

    override suspend fun refreshLmsCourses(serverUrl: String, studentId: String) = measureLmsRefresh("courses") {
        withVerifiedSchoolLms("수강 과목", studentId, serverUrl, useCache = true) {
            val fresh = readCourses()
            updateSchoolSnapshot(serverUrl, studentId) { latest ->
                latest.copy(lms = latest.lms?.withRefreshedCourses(fresh) ?: fresh)
            }
        }
        Unit
    }

    override suspend fun refreshLmsTodo(
        serverUrl: String, studentId: String, courseIds: Set<Int>, onStep: (String) -> Unit,
    ) = measureLmsRefresh("todo") {
        if (courseIds.isEmpty()) return@measureLmsRefresh
        val active = store.read(serverUrl, studentId)?.lms?.courses.orEmpty()
        val selected = active.filter { it.course_id in courseIds }
        if (selected.isEmpty()) return@measureLmsRefresh
        val reportCourses = selected.filter { !it.term.isNullOrBlank() }
        onStep(if (reportCourses.isEmpty()) "학교 LMS 확인 중…" else "LMS·포털 리포트 확인 중…")
        refreshTodoSources(
            refreshLms = {
                measureLmsRefresh("todo_lms") { refreshLmsTodoTasks(serverUrl, studentId, selected) }
            },
            refreshReports = {
                if (reportCourses.isNotEmpty()) measureLmsRefresh("todo_reports") {
                    refreshBoardLists(serverUrl, studentId, reportCourses, PortalBoardCategory.Reports)
                }
            },
        )
    }

    private suspend fun refreshLmsTodoTasks(
        serverUrl: String, studentId: String, selected: List<LmsCourse>,
    ) = coroutineScope {
        val version = accountVersion
        val cache = AndroidCourseListStore(context, serverUrl, studentId)
        fun current() = accountVersion == version && AndroidSessionStore(context).serverUrl == serverUrl
        val pendingAssignments = async {
            try {
                withVerifiedSchoolLms("과제", studentId, serverUrl, useCache = true) {
                    cache.refreshAssignmentLists(selected, ::current, force = true) { courseAssignments(it.course_id) }.firstOrNull()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e }
        }
        val lecturesByCourse = measureLmsRefresh("todo_lectures") {
            withVerifiedSchoolLms("주차별 학습", studentId, serverUrl, useCache = true, access = LmsAccess.SharedCourseRead) {
                readTodoLectures(selected, ::pendingLectures) { course ->
                    if (hasCanvasToken) return@readTodoLectures false
                    requireSchoolAccount(serverUrl, studentId, version)
                    val password = credentials.read(serverUrl, studentId)
                    if (!reconnectSchoolLms(context, serverUrl, studentId, password, course.course_id)) {
                        return@readTodoLectures false
                    }
                    verify(studentId)
                    true
                }
            }
        }
        val assignmentError = pendingAssignments.await()
        coroutineContext.ensureActive()
        updateSchoolSnapshot(serverUrl, studentId) { latest ->
            if (version != accountVersion) throw CancellationException("학교 계정이 변경되었습니다.")
            val lms = latest.lms ?: return@updateSchoolSnapshot latest
            val currentIds = lms.courses.map { it.course_id }.toSet()
            val updated = cache.withCachedAssignmentTasks(lms)
            latest.copy(lms = if (lecturesByCourse.isEmpty()) updated else updated.withRefreshedTasks(
                lecturesByCourse.keys.intersect(currentIds), setOf("lecture"), lecturesByCourse.values.flatten(),
            ))
        }
        assignmentError?.let { throw it }
        Unit
    }

    override suspend fun refreshLmsBoard(
        serverUrl: String, studentId: String, courseId: Int, category: PortalBoardCategory,
    ) = measureLmsRefresh("portal_${category.name}") {
        val course = store.read(serverUrl, studentId)?.lms?.courses?.firstOrNull { it.course_id == courseId }
            ?: throw IllegalArgumentException("현재 수강 중인 과목을 찾을 수 없습니다.")
        if (refreshBoardLists(serverUrl, studentId, listOf(course), category)
                ?.courses?.get(courseId)?.containsKey(category) != true) {
            throw IllegalArgumentException("학교 포털에서 ${category.label} 목록을 확인하지 못했습니다.")
        }
    }

    private suspend fun refreshBoardLists(
        server: String, student: String, courses: List<LmsCourse>, category: PortalBoardCategory,
    ): PortalBoardsSnapshot? {
        val version = accountVersion
        if (AndroidSessionStore(context).serverUrl != server || store.read(server, student) == null) {
            throw CancellationException()
        }
        val fresh = readPortalBoards(activity ?: context, server, student, courses, category = category)
            ?.takeIf { result -> result.courses.values.any { category in it } }
            ?: throw IllegalArgumentException("학교 포털에서 ${category.label} 목록을 확인하지 못했습니다.")
        coroutineContext.ensureActive()
        updateSchoolSnapshot(server, student) { latest ->
            if (version != accountVersion) throw CancellationException("학교 계정이 변경되었습니다.")
            val boards = latest.portal_boards?.withRefreshedCategory(fresh, category) ?: fresh.copy(incomplete = true)
            latest.copy(portal_boards = boards)
        }
        return fresh
    }

    override suspend fun courseContent(studentId: String, courseId: Int): LmsCourseContent =
        measureLmsRefresh("weekly") { readCourseContent(studentId, courseId) }

    private suspend fun readCourseContent(studentId: String, courseId: Int): LmsCourseContent {
        val timing = if (BuildConfig.DEBUG) WeeklyLmsTiming() else null
        timing?.mark("weekly_start")
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        val content = readStoredCourseList(server, studentId, courseId, AndroidCourseListStore.Weekly, "주차별 학습", timing) {
            courseContent(courseId, includeVideoProgress = true)
        }
        if (BuildConfig.DEBUG) {
            val source = if (content.fromCanvas) "canvas" else "learningx"
            android.util.Log.d("KnuLmsRefresh", "tab=weekly event=modules_ready source=$source")
            timing?.mark("modules_ready", "source=$source")
        }
        val confirmed = content.modules.flatMap { it.items }
            .filter { it.completed == true || it.attendance == "attendance" }
            .map { "lecture_item:$courseId:${it.id}" }.toSet()
        updateSchoolSnapshot(server, studentId) { latest ->
            if (version != accountVersion) throw CancellationException("학교 계정이 변경되었습니다.")
            if (!content.fromCanvas) SchoolSyncCoordinator.recordWeeklyRead(courseId)
            latest.withCompletedLectureTasks(confirmed)
        }
        AndroidLmsBackground.sessionVerified(context, server, studentId)
        timing?.mark("weekly_end")
        return content
    }

    override suspend fun cachedCourseContent(server: String, student: String, course: LmsCourse) =
        withContext(Dispatchers.IO) { AndroidCourseListStore(context, server, student).read(course, AndroidCourseListStore.Weekly) }

    override suspend fun cachedCourseAssignments(server: String, student: String, course: LmsCourse) =
        withContext(Dispatchers.IO) { AndroidCourseListStore(context, server, student).read(course, AndroidCourseListStore.Assignments) }

    override suspend fun cachedCourseAnnouncements(server: String, student: String, course: LmsCourse) =
        withContext(Dispatchers.IO) { AndroidCourseListStore(context, server, student).read(course, AndroidCourseListStore.Announcements) }

    override suspend fun courseAssignments(studentId: String, courseId: Int): List<LmsAssignmentGroup> =
        measureLmsRefresh("assignments") {
            readStoredCourseList(AndroidSessionStore(context).serverUrl, studentId, courseId, AndroidCourseListStore.Assignments, "과제") {
                courseAssignments(courseId)
            }
        }

    override suspend fun courseAssignmentDetail(server: String, student: String, course: LmsCourse, assignmentId: Long): LmsAssignmentDetail =
        measureLmsRefresh("assignment_detail") {
            val cache = AndroidCourseListStore(context, server, student)
            val version = accountVersion
            readStoredCourseItem(server, student, course, AndroidCourseListStore.Assignments, "과제 상세",
                load = {
                    val detail = courseAssignmentDetail(course.course_id, assignmentId)
                    synchronized(AndroidLmsBackground.accountGuard) {
                        requireSchoolAccount(server, student, version)
                        val pending = cache.pendingAssignmentFiles(course, assignmentId)
                        if (detail.hasSubmittedFiles(pending)) cache.recordPendingAssignmentFiles(course, assignmentId, emptyList())
                        detail.copy(submissionUnconfirmed = pending.isNotEmpty() && !detail.hasSubmittedFiles(pending))
                    }
                },
                merge = { groups, detail ->
                    detail.assignment.submissionStatus?.let { groups.withAssignmentStatus(assignmentId, it) } ?: groups
                },
                allowMissingSnapshot = true,
            ) ?: throw IllegalArgumentException("학교 LMS에서 과제 상세를 불러오지 못했어요. 다시 시도해주세요.")
        }

    override suspend fun courseAssignmentComments(
        server: String, student: String, courseId: Int, assignmentId: Long,
    ): List<LmsAssignmentComment> = withTimeoutOrNull(12_000) {
        withVerifiedSchoolLms("제출 코멘트", student, server) { courseAssignmentComments(courseId, assignmentId) }
    } ?: throw IllegalArgumentException("학교 LMS에서 제출 코멘트를 불러오지 못했어요.")

    override suspend fun sendCourseAssignmentComment(
        server: String, student: String, courseId: Int, assignmentId: Long, text: String,
    ): LmsAssignmentCommentResult = withContext(Dispatchers.IO) {
        val version = accountVersion
        requireSchoolAccount(server, student, version)
        val reader = schoolCanvasReader(context, student, allowWebViewSession = false, retryConnection = false)
        try {
            reader.verify(student)
            requireSchoolAccount(server, student, version)
            reader.sendCourseAssignmentComment(courseId, assignmentId, text).also {
                requireSchoolAccount(server, student, version)
            }
        } catch (_: LmsSessionExpired) {
            throw IllegalArgumentException("학교 Canvas 인증이 만료됐어요. 학교 LMS를 다시 동기화해주세요.")
        } finally {
            reader.close()
        }
    }

    override suspend fun courseClassicQuiz(
        server: String, student: String, course: LmsCourse, assignmentId: Long, quizId: Long, request: LmsQuizRequest,
    ): LmsClassicQuiz = withContext(Dispatchers.IO) {
        val version = accountVersion
        val cache = AndroidClassicQuizDraftStore(context, server, student, course.course_id, quizId)
        val result = quizLocks.getOrPut(course.course_id to quizId) { Mutex() }.withLock {
            requireSchoolAccount(server, student, version)
            val reader = schoolCanvasReader(context, student, allowWebViewSession = false, retryConnection = false)
            var draft = cache.read()
            fun persist(value: StoredClassicQuizDraft) = synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                cache.save(value)
                draft = value
            }
            val requested = when (request) {
                is LmsQuizRequest.Save -> request.attempt to request.answers
                is LmsQuizRequest.Submit -> request.attempt to request.answers
                else -> null
            }
            requested?.let { (attempt, answers) ->
                val stored = draft?.takeIf { it.attempt == attempt }
                if (answers.isNotEmpty()) persist(StoredClassicQuizDraft(attempt, stored?.token, stored?.answers.orEmpty() + answers))
            }
            val session = try {
                reader.verify(student)
                reader.courseClassicQuiz(course.course_id, quizId, request,
                    tokenFor = { ref -> draft?.takeIf { it.attempt == ref }?.token },
                    rememberAttempt = { ref, token ->
                        val existing = draft?.takeIf { it.attempt == ref }
                        val value = token ?: existing?.token
                        if (existing == null || existing.token != value) persist(StoredClassicQuizDraft(ref, value, existing?.answers.orEmpty()))
                    },
                    beforeWrite = { requireSchoolAccount(server, student, version) },
                )
            } finally { reader.close() }
            val pending = draft?.takeIf { it.attempt == session.attempt }
            if (session.submitted) synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                cache.clear()
            }
            else if (request is LmsQuizRequest.Save && pending != null) {
                val remaining = pending.answers.filter { (id, value) -> request.answers[id] != value }
                if (remaining != pending.answers) persist(StoredClassicQuizDraft(pending.attempt, pending.token, remaining))
            }
            requireSchoolAccount(server, student, version)
            session.copy(pendingAnswers = if (session.submitted) emptyMap() else draft?.takeIf { it.attempt == session.attempt }?.answers.orEmpty())
        }
        if (result.submitted) {
            val lists = AndroidCourseListStore(context, server, student)
            try {
                lists.foregroundItem(course, AndroidCourseListStore.Assignments,
                    active = { accountVersion == version && AndroidSessionStore(context).serverUrl == server },
                    load = { LmsSubmissionStatus.Submitted },
                    merge = { groups, status ->
                        if (groups.any { group -> group.assignments.any { it.id == assignmentId && it.submissionStatus == LmsSubmissionStatus.Graded } }) groups
                        else groups.withAssignmentStatus(assignmentId, status)
                    })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The school's receipt is already confirmed. */ }
        }
        result
    }

    override suspend fun saveClassicQuizDraft(
        server: String, student: String, course: LmsCourse, quizId: Long, attempt: LmsQuizAttempt, questionId: Long, answer: JsonElement,
    ): Unit = withContext(Dispatchers.IO) {
        val version = accountVersion
        quizLocks.getOrPut(course.course_id to quizId) { Mutex() }.withLock {
            synchronized(AndroidLmsBackground.accountGuard) {
                requireSchoolAccount(server, student, version)
                val cache = AndroidClassicQuizDraftStore(context, server, student, course.course_id, quizId)
                val draft = cache.read()?.takeIf { it.attempt == attempt } ?: return@synchronized
                cache.save(StoredClassicQuizDraft(attempt, draft.token, draft.answers + (questionId to answer)))
            }
        }
    }

    override suspend fun submitCourseAssignment(
        server: String, student: String, course: LmsCourse, assignmentId: Long, draft: LmsAssignmentDraft,
        onStep: (String) -> Unit,
    ): LmsAssignmentDetail = withContext(Dispatchers.IO) {
        require(draft.files.isNotEmpty() && draft.files.distinctBy { it.uri }.size == draft.files.size) {
            "제출할 파일을 선택해주세요."
        }
        val version = accountVersion
        fun current(): Boolean = version == accountVersion && AndroidSessionStore(context).serverUrl == server &&
            store.read(server, student)?.lms?.courses?.any { it.course_id == course.course_id && it.term == course.term } == true
        val cache = AndroidCourseListStore(context, server, student)
        fun recordPending(ids: List<Long>) = synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, student, version)
            cache.recordPendingAssignmentFiles(course, assignmentId, ids)
        }
        checkNotNull(cache.foregroundItem(course, AndroidCourseListStore.Assignments, ::current, load = {
            val reader = schoolCanvasReader(context, student, allowWebViewSession = false, retryConnection = false)
            try {
                reader.verify(student)
                val before = reader.courseAssignmentDetail(course.course_id, assignmentId)
                val previousPending = cache.pendingAssignmentFiles(course, assignmentId)
                if (before.hasSubmittedFiles(previousPending)) {
                    recordPending(emptyList())
                    return@foregroundItem before
                }
                if (previousPending.isNotEmpty() && !draft.retryUnconfirmed) {
                    return@foregroundItem before.copy(submissionUnconfirmed = true)
                }
                require(before.action == LmsAssignmentAction.Upload) { "학교 LMS에서 현재 파일 제출을 허용하지 않아요." }
                val extensions = before.allowedExtensions
                require(extensions.isEmpty() || draft.files.all { it.name.substringAfterLast('.', "").lowercase() in extensions }) {
                    "학교 LMS에서 허용한 파일 형식(${extensions.joinToString(", ")})을 선택해주세요."
                }
                val files = draft.files.mapIndexed { index, selected ->
                    requireSchoolAccount(server, student, version)
                    withContext(Dispatchers.Main.immediate) { onStep("파일 올리는 중 (${index + 1}/${draft.files.size})") }
                    reader.uploadCourseAssignmentDocument(course.course_id, assignmentId, context.contentResolver, selected)
                }
                val sentIds = files.map { requireNotNull(it.canvasId) }
                withContext(Dispatchers.Main.immediate) { onStep("학교 LMS에 제출하는 중…") }
                coroutineContext.ensureActive()
                recordPending(sentIds)
                val receipt = try {
                    reader.submitCourseAssignmentFiles(course.course_id, before, files, draft.comment)
                } catch (_: CanvasSubmissionUnconfirmed) {
                    null
                } catch (rejected: IllegalArgumentException) {
                    recordPending(previousPending)
                    throw rejected
                }
                withContext(Dispatchers.Main.immediate) { onStep("제출 결과 확인 중…") }
                val latest = try {
                    withTimeoutOrNull(12_000) { reader.courseAssignmentDetail(course.course_id, assignmentId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val receiptIds = receipt?.submittedFiles.orEmpty().mapNotNull { it.canvasId }
                if (latest?.hasSubmittedFiles(sentIds) == true || latest?.hasSubmittedFiles(receiptIds) == true) {
                    recordPending(emptyList())
                    return@foregroundItem latest
                }
                if (receipt != null) {
                    recordPending(emptyList())
                    return@foregroundItem receipt
                }
                (latest ?: before).copy(submissionUnconfirmed = true)
            } catch (_: LmsSessionExpired) {
                throw IllegalArgumentException("학교 Canvas 인증이 만료됐어요. 학교 LMS를 다시 동기화해주세요.")
            } finally {
                reader.close()
            }
        }, merge = { groups, detail ->
            detail.assignment.submissionStatus?.let { groups.withAssignmentStatus(assignmentId, it) } ?: groups
        }, allowMissingSnapshot = true))
    }

    private fun LmsAssignmentDetail.hasSubmittedFiles(expected: List<Long>): Boolean =
        expected.isNotEmpty() && submittedFiles.size == expected.size &&
            submittedFiles.mapNotNull { it.canvasId }.toSet() == expected.toSet()

    override suspend fun courseAssignmentImage(studentId: String, courseId: Int, url: String): ByteArray =
        withVerifiedSchoolLms("과제 사진", studentId) { courseAssignmentImage(courseId, url) }

    override suspend fun downloadCourseAssignmentFile(studentId: String, courseId: Int, url: String) {
        val server = AndroidSessionStore(context).serverUrl
        val checkAccount = inboxAttachmentAccountGuard(server)
        val attachment = withVerifiedSchoolLms("과제 첨부파일", studentId, server) { courseAssignmentAttachment(courseId, url) }
        checkAccount()
        downloadLmsAttachment(studentId, attachment)
    }

    override suspend fun refreshCourseAssignmentStatus(server: String, student: String, course: LmsCourse, assignmentId: Long) =
        readStoredCourseItem(server, student, course, AndroidCourseListStore.Assignments, "과제 제출 상태",
            load = { groups ->
                if (groups.orEmpty().any { group -> group.assignments.any { it.id == assignmentId } }) {
                    courseAssignmentStatus(course.course_id, assignmentId)
                } else null
            }, merge = { groups, status -> groups.withAssignmentStatus(assignmentId, status) })

    override suspend fun refreshCourseVideoStatus(server: String, student: String, course: LmsCourse, moduleItemId: Long) =
        withContext(Dispatchers.IO) {
            val version = accountVersion
            readStoredCourseItem(server, student, course, AndroidCourseListStore.Weekly, "영상 학습 상태",
                load = { content ->
                    val item = content?.modules.orEmpty().asSequence().flatMap { it.items.asSequence() }
                        .firstOrNull { it.id == moduleItemId.toString() && it.kind == "video" && !it.locked }
                    item?.let { courseVideoStatus(course.course_id, it) }
                }, merge = { content, item -> content.withVideoStatus(item) })?.also { item ->
                if (item.completed == true || item.attendance == "attendance") {
                    try {
                        updateSchoolSnapshot(server, student) { latest ->
                            if (version != accountVersion) throw CancellationException("학교 계정이 변경되었습니다.")
                            latest.withCompletedLectureTasks(setOf("lecture_item:${course.course_id}:${item.id}"))
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* The video status is already in the course cache. */ }
                }
            }
        }

    private fun DevicePortalData.withCompletedLectureTasks(confirmed: Set<String>): DevicePortalData {
        val snapshot = lms ?: return this
        if (confirmed.isEmpty()) return this
        val tasks = snapshot.tasks.map { task ->
            if (task.task_type == "lecture" && task.external_id in confirmed) task.copy(is_done = true) else task
        }
        return copy(lms = snapshot.copy(tasks = tasks))
    }

    private suspend fun <T, R : Any> readStoredCourseItem(
        server: String, student: String, course: LmsCourse, kind: AndroidCourseListStore.Kind<T>, label: String,
        load: suspend AndroidLmsReader.(T?) -> R?, merge: (T, R) -> T, allowMissingSnapshot: Boolean = false,
    ): R? = withContext(Dispatchers.IO) {
        val version = accountVersion
        fun current() = accountVersion == version && AndroidSessionStore(context).serverUrl == server &&
            store.read(server, student)?.lms?.courses?.any { it.course_id == course.course_id && it.term == course.term } == true
        AndroidCourseListStore(context, server, student).foregroundItem(course, kind, ::current, load = { saved ->
            val access = if (kind == AndroidCourseListStore.Weekly) LmsAccess.SharedCourseRead else LmsAccess.CanvasRead
            withTimeoutOrNull(10_000L) { withVerifiedSchoolLms(label, student, server, access = access) { load(saved) } }
        }, merge = merge, allowMissingSnapshot = allowMissingSnapshot)
    }

    override suspend fun courseAnnouncements(studentId: String, courseId: Int): List<LmsCourseAnnouncement> =
        measureLmsRefresh("announcements") {
            readStoredCourseList(AndroidSessionStore(context).serverUrl, studentId, courseId, AndroidCourseListStore.Announcements, "공지") {
                courseAnnouncements(courseId)
            }
        }

    private suspend fun <T> readStoredCourseList(
        server: String, student: String, courseId: Int, kind: AndroidCourseListStore.Kind<T>, label: String,
        timing: WeeklyLmsTiming? = null, load: suspend AndroidLmsReader.() -> T,
    ): T = withContext(Dispatchers.IO) {
        val version = accountVersion
        fun selectedCourse() = store.read(server, student)?.lms?.courses?.firstOrNull { it.course_id == courseId }
        val course = selectedCourse() ?: throw IllegalArgumentException("현재 수강 중인 과목을 찾을 수 없습니다.")
        fun current() = accountVersion == version && AndroidSessionStore(context).serverUrl == server &&
            selectedCourse()?.let { it.term == course.term } == true
        AndroidCourseListStore(context, server, student).foreground(course, kind, ::current) {
            val access = if (kind == AndroidCourseListStore.Weekly) LmsAccess.SharedCourseRead else LmsAccess.CanvasRead
            withVerifiedSchoolLms(label, student, server, useCache = true, access = access,
                weeklyTiming = timing, request = load)
        }
    }

    override suspend fun lmsInbox(studentId: String, nextPage: String?, previous: List<LmsInboxEntry>): LmsInboxPage =
        measureLmsRefresh("inbox") { inboxListLock.withLock { refreshInbox(studentId, nextPage, previous) } }

    private suspend fun refreshInbox(studentId: String, nextPage: String?, previous: List<LmsInboxEntry>): LmsInboxPage {
        val requests = LmsInboxCursors.requests(nextPage)
        return readStoredInbox(studentId, "쪽지함", sessionLists = true, load = { inbox ->
            val requestedScopes = requests.mapValues { (scope, _) ->
                inbox.readScope(scope)?.value?.entries.orEmpty()
            }
            val fetched = coroutineScope {
                requests.map { (scope, cursor) ->
                    async {
                        val result = try {
                            val known = if (nextPage == null) emptySet()
                                else requestedScopes.getValue(scope).mapTo(mutableSetOf()) { it.id }
                            inboxPagesWithMeta(cursor, scope, known)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { InboxScopeResult(emptyList(), e) }
                        scope to result
                    }
                }.awaitAll().toMap().also { pages ->
                    if (pages.values.all { it.pages.isEmpty() }) {
                        throw pages.values.firstNotNullOfOrNull { it.error }
                            ?: IllegalStateException("학교 쪽지가 응답하지 않았어요. 다시 시도해주세요.")
                    }
                }
            }
            val present = fetched.values.flatMap { result ->
                result.pages.flatMap { (_, parsed) -> parsed.page.entries.map { it.id } }
            }.toSet()
            val missing = if (nextPage != null) emptySet() else fetched.flatMap { (scope, result) ->
                val last = result.pages.lastOrNull()?.second?.page ?: return@flatMap emptyList()
                val oldest = result.pages.flatMap { it.second.page.entries }.mapNotNull { inboxInstant(it.sentAt) }.minOrNull()
                requestedScopes.getValue(scope).filter { entry ->
                    result.error == null && (last.nextPage == null || (oldest != null &&
                        inboxInstant(entry.sentAt)?.let { it >= oldest } == true))
                }.map { it.id }
            }.toSet() - present
            val removed = if (missing.isEmpty()) emptySet() else {
                val confirmed = mutableSetOf<Long>()
                withTimeoutOrNull(5_000L) {
                    val permits = Semaphore(4)
                    coroutineScope {
                        missing.map { id ->
                            async {
                                permits.withPermit {
                                    val deleted = try { isInboxConversationDeleted(id) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { false }
                                    if (deleted) synchronized(confirmed) { confirmed.add(id) }
                                }
                            }
                        }.awaitAll()
                    }
                }
                confirmed
            }
            val knownAuthoredIds = fetched.values.flatMapTo(mutableSetOf()) { result ->
                result.pages.flatMap { (_, parsed) -> parsed.authoredTimesKnown }
            }
            val cachedEntries = previous + requestedScopes.values.flatten()
            val requestedReadStates = inbox.readStates()
            val activities = buildMap {
                for (scope in LmsInboxScope.entries) {
                    for ((_, page) in fetched[scope]?.pages.orEmpty()) {
                        page.activities.forEach { (id, activity) -> if (id !in this) put(id, activity) }
                    }
                }
            }
            val resolvedPreviews = mutableMapOf<Long, LmsInboxLatestPreview>()
            val fetchedDetails = mutableMapOf<Long, LmsInboxDetails>()
            val savedOverlaid = mutableMapOf<Long, LmsInboxEntry>()
            val unresolved = mutableMapOf<Long, LmsInboxEntry>()
            for ((_, result) in fetched) {
                for ((_, parsed) in result.pages) {
                    for (entry in parsed.page.entries) {
                        if (entry.id in resolvedPreviews || entry.id in savedOverlaid) continue
                        val overlaid = overlaySavedConversation(entry, inbox.readConversation(entry.id)?.value)
                        if (overlaid != entry) savedOverlaid[entry.id] = overlaid
                        val missingAuthoredTime = overlaid.previewIsFromMe &&
                            entry.id !in knownAuthoredIds && overlaid.sentAt == entry.sentAt
                        val missingOpponentAuthor = !overlaid.previewIsFromMe && overlaid.previewAuthor == null
                        val needsCount = activities[entry.id]?.let { requestedReadStates[entry.id]?.needsCount(it) } == true
                        if (needsCount) unresolved[entry.id] = overlaid
                        if (!missingAuthoredTime && !missingOpponentAuthor) continue
                        val cachedAuthor = if (missingOpponentAuthor && !missingAuthoredTime) {
                            cachedEntries.firstNotNullOfOrNull { prior ->
                                prior.previewAuthor?.takeIf {
                                    prior.id == overlaid.id && !prior.previewIsFromMe &&
                                        prior.sentAt == overlaid.sentAt && prior.preview == overlaid.preview
                                }
                            }
                        } else null
                        if (cachedAuthor != null) {
                            resolvedPreviews[entry.id] = LmsInboxLatestPreview(
                                overlaid.preview, overlaid.sentAt, false, cachedAuthor,
                            )
                        } else {
                            unresolved[entry.id] = overlaid
                        }
                    }
                }
            }
            if (unresolved.isNotEmpty()) {
                withTimeoutOrNull(4_000L) {
                    val permits = Semaphore(6)
                    coroutineScope {
                        unresolved.values.map { entry ->
                            async {
                                permits.withPermit {
                                    val detail = try {
                                        inboxDetailsForList(entry.id, entry.subject, requestedReadStates[entry.id]?.readThrough)
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { null }
                                    if (detail != null) synchronized(fetchedDetails) { fetchedDetails[entry.id] = detail }
                                }
                            }
                        }.awaitAll()
                    }
                }
            }
            val enrichedFetched = fetched.mapValues { (_, result) ->
                result.copy(
                    pages = result.pages.map { (cursor, parsed) ->
                        cursor to parsed.copy(page = parsed.page.copy(entries = parsed.page.entries.map { raw ->
                            val entry = savedOverlaid[raw.id] ?: raw
                            val resolved = fetchedDetails[raw.id]?.preview ?: resolvedPreviews[raw.id] ?: return@map entry
                            applyInboxLatestPreview(
                                entry,
                                resolved,
                                replaceMissingAuthoredTime = entry.previewIsFromMe && raw.id !in knownAuthoredIds,
                            )
                        }))
                    },
                )
            }
            InboxRefresh(enrichedFetched, removed, activities, requestedReadStates, fetchedDetails)
        }) { (fetched, removed, activities, requestedReadStates, details), request ->
            removeConversations(removed, request)
            runCatching { recordInboxReadStates(activities, requestedReadStates, details, request) }
            val unsaved = mutableMapOf<LmsInboxScope, LmsInboxPage>()
            for ((scope, result) in fetched) {
                if (nextPage == null && result.pages.isNotEmpty()) resetOnlineScope(scope)
                for ((cursor, parsed) in result.pages) {
                    val page = parsed.page
                    if (runCatching { savePage(cursor, page, request, scope) }.isFailure) {
                        val prior = unsaved[scope]?.entries.orEmpty()
                        unsaved[scope] = page.copy(entries = prior + page.entries)
                    }
                }
            }
            fun shown(scope: LmsInboxScope): LmsInboxPage? {
                val saved = readScope(scope)?.value
                val live = unsaved[scope]?.let { visiblePage(it, request) } ?: return saved
                val prior = saved?.entries ?: visiblePage(LmsInboxPage(previous), null).entries
                return live.copy(entries = (live.entries + prior).distinctBy { it.id })
            }
            val refreshIssue = fetched.entries.firstOrNull { it.value.error != null }?.key
                ?.let { "${it.label} 일부를 불러오지 못했어요." }
            val inbox = shown(LmsInboxScope.Inbox)
            val sent = shown(LmsInboxScope.Sent)
            val combined = combineInboxPages(inbox, sent)
            val unfinishedCount = listOfNotNull(inbox, sent)
                .filter { it.nextPage != null }
                .minOfOrNull { it.entries.size }
            // An older result from one scope can only fill a page once the other scope has caught up.
            val entries = unfinishedCount?.let { combined.entries.take(it.coerceAtLeast(LMS_INBOX_PAGE_SIZE)) }
                ?: combined.entries
            val incomplete = combined.nextPage != null || refreshIssue != null
            runCatching {
                saveInboxNewest(entries, incomplete, request,
                    hasMore = incomplete || entries.size > LMS_INBOX_OFFLINE_LIMIT)
            }
            combined.copy(entries = entries, refreshIssue = refreshIssue)
        }
    }

    private data class InboxRefresh(
        val pages: Map<LmsInboxScope, InboxScopeResult>,
        val removed: Set<Long>,
        val activities: Map<Long, LmsInboxActivity>,
        val requestedReadStates: Map<Long, LmsInboxReadState>,
        val details: Map<Long, LmsInboxDetails>,
    )

    override suspend fun cachedLmsInbox(studentId: String) =
        cachedInbox(studentId) { readCachedInbox() } ?: LmsInboxCache()

    override suspend fun cachedLmsInboxUnread(studentId: String) = cachedInbox(studentId) { unreadSummary() }

    override suspend fun lmsConversation(studentId: String, conversationId: Long): LmsInboxConversation =
        readStoredInbox(studentId, "쪽지", load = {
            try { openConversation(conversationId) }
            catch (_: LmsInboxConversationMissing) { null }
        }) { value, request ->
            if (value == null) {
                removeConversations(setOf(conversationId), request)
                throw LmsInboxConversationMissing()
            }
            saveConversation(conversationId, value, request)
        }

    override suspend fun cachedLmsConversation(studentId: String, conversationId: Long) =
        cachedInbox(studentId) { readConversation(conversationId) }

    override suspend fun deleteLmsConversation(studentId: String, conversationId: Long): Boolean = withContext(Dispatchers.IO) {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        withVerifiedSchoolLms("대화 삭제", studentId, server, access = LmsAccess.Write, retryConnection = false) {
            deleteInboxConversation(conversationId)
        }
        updateDeletedInbox(server, studentId, version) { removeConversation(conversationId) }
    }

    override suspend fun deleteLmsMessage(studentId: String, conversationId: Long, messageId: Long): LmsInboxMessageRemoval =
        withContext(Dispatchers.IO) {
            val server = AndroidSessionStore(context).serverUrl
            val version = accountVersion
            val remaining = withVerifiedSchoolLms("쪽지 삭제", studentId, server, access = LmsAccess.Write, retryConnection = false) {
                deleteInboxMessage(conversationId, messageId)
            }
            val empty = remaining == 0
            val cached = updateDeletedInbox(server, studentId, version) {
                removeMessage(conversationId, messageId, empty)
                for (scope in LmsInboxScope.entries) runCatching { invalidateFirstPage(scope) }
            }
            LmsInboxMessageRemoval(empty, cached)
        }

    private suspend fun updateDeletedInbox(
        server: String, studentId: String, version: Long, update: AndroidLmsInboxStore.() -> Unit,
    ): Boolean = withContext(NonCancellable) {
        synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, studentId, version)
            runCatching { AndroidLmsInboxStore(context, server, studentId).update() }.isSuccess
        }
    }

    private suspend fun <T> cachedInbox(
        student: String, read: AndroidLmsInboxStore.() -> T?,
    ) = withContext(Dispatchers.IO) {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, student, version)
            if (store.read(server, student) == null) null else AndroidLmsInboxStore(context, server, student).read()
        }
    }

    private suspend fun <T, R> readStoredInbox(
        student: String, label: String, sessionLists: Boolean = false, load: suspend AndroidLmsReader.(AndroidLmsInboxStore) -> T,
        storeResult: AndroidLmsInboxStore.(T, CourseListObservation) -> R,
    ): R = withContext(Dispatchers.IO) {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        val network = context.getSystemService(ConnectivityManager::class.java)
        require(network == null || network.activeNetwork != null) { "인터넷 연결을 확인해주세요." }
        val request = CourseListRequests.begin().copy(checkedAt = System.currentTimeMillis())
        val inbox = AndroidLmsInboxStore(context, server, student, sessionLists)
        val value = withVerifiedSchoolLms(label, student, server) { load(inbox) }
        coroutineContext.ensureActive()
        synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, student, version)
            inbox.storeResult(value, request)
        }
    }

    override suspend fun lmsCourseRecipients(
        studentId: String, courseId: Int, role: LmsRecipientRole, search: String, nextPage: String?,
    ): LmsCourseRecipientPage = withVerifiedSchoolLms("쪽지 수신자", studentId) {
        inboxCourseRecipients(courseId, role, search, nextPage)
    }

    override suspend fun sendLmsMessage(studentId: String, draft: LmsInboxDraft): List<Long> = withContext(Dispatchers.IO) {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        val sent = withVerifiedSchoolLms("쪽지 보내기", studentId, server, access = LmsAccess.Write, retryConnection = false) {
            val uploaded = draft.files.map { selected ->
                val transfer = PortalReportTransfer.read(context.contentResolver, selected)
                uploadInboxFile(transfer.name, transfer.type, transfer.bytes)
            }
            sendInboxMessage(draft, uploaded)
        }
        val sentIds = sent.map { it.id }
        synchronized(AndroidLmsBackground.accountGuard) {
            requireSchoolAccount(server, studentId, version)
            val inbox = AndroidLmsInboxStore(context, server, studentId)
            val confirmed = CourseListRequests.begin().copy(checkedAt = System.currentTimeMillis())
            runCatching { inbox.recordSentEntries(sent, confirmed) }
            for (scope in LmsInboxScope.entries) runCatching { inbox.invalidateFirstPage(scope) }
            for (id in (sentIds + listOfNotNull(draft.conversationId)).distinct()) {
                runCatching { inbox.invalidate(AndroidLmsInboxStore.conversation(id)) }
            }
        }
        sentIds
    }

    override suspend fun openLmsAttachment(studentId: String, attachment: LmsInboxAttachment): LmsArchivePreview? {
        val server = AndroidSessionStore(context).serverUrl
        val checkAccount = inboxAttachmentAccountGuard(server)
        return withContext(Dispatchers.IO) {
            val file = fetchInboxAttachment(studentId, server, attachment, checkAccount)
            var handedToViewer = false
            try {
                checkAccount()
                if (attachment.isZip) {
                    try {
                        return@withContext java.util.zip.ZipFile(file).use { zip ->
                            LmsArchivePreview(zip.entries().asSequence().take(200).map { it.name }.toList(), zip.size())
                        }
                    } catch (e: java.util.zip.ZipException) {
                        throw IllegalArgumentException("ZIP 파일의 목록을 열지 못했습니다.", e)
                    }
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.lms-attachments", file)
                withContext(Dispatchers.Main) {
                    checkAccount()
                    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, inboxAttachmentMimeType(attachment))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(view)
                        handedToViewer = true
                    } catch (_: android.content.ActivityNotFoundException) {
                        throw IllegalArgumentException("이 파일 형식을 열 수 있는 앱이 없습니다.")
                    }
                }
                null
            } finally {
                if (!handedToViewer) file.parentFile?.deleteRecursively()
            }
        }
    }

    override suspend fun downloadLmsAttachment(studentId: String, attachment: LmsInboxAttachment) {
        val server = AndroidSessionStore(context).serverUrl
        val checkAccount = inboxAttachmentAccountGuard(server)
        val name = inboxAttachmentFileName(attachment)
        val mimeType = inboxAttachmentMimeType(attachment)
        val started = withContext(Dispatchers.IO) {
            val url = withVerifiedSchoolLms("쪽지 첨부파일", studentId, server, access = LmsAccess.SharedCourseRead) {
                inboxAttachmentDownloadUrl(attachment)
            } ?: return@withContext false
            checkAccount()
            require(LmsAttachmentDownload.enqueueInboxAttachment(context, url, name, mimeType)) {
                "첨부파일 다운로드를 시작하지 못했습니다."
            }
            true
        }
        if (started) {
            showLmsDownloadToast("첨부파일 다운로드를 시작했습니다.")
            return
        }

        val saved = withContext(Dispatchers.IO) {
            val file = fetchInboxAttachment(studentId, server, attachment, checkAccount)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveInboxAttachmentToDownloads(context, file, mimeType, checkAccount)
                } else {
                    val destination = withContext(Dispatchers.Main) {
                        checkAccount()
                        val host = activity as? MainActivity
                            ?: throw IllegalArgumentException("앱 화면에서 첨부파일을 다시 눌러주세요.")
                        host.chooseLmsDownloadDestination(name, mimeType)
                    } ?: return@withContext false
                    saveInboxAttachmentAt(context, file, destination, checkAccount)
                }
                true
            } finally {
                file.parentFile?.deleteRecursively()
            }
        }
        if (saved) showLmsDownloadToast("첨부파일 다운로드를 완료했습니다.")
    }

    private suspend fun showLmsDownloadToast(message: String) = withContext(Dispatchers.Main) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun inboxAttachmentAccountGuard(server: String): () -> Unit {
        val version = accountVersion
        return {
            if (version != accountVersion || AndroidSessionStore(context).serverUrl != server) throw CancellationException()
        }
    }

    private fun inboxAttachmentFileName(attachment: LmsInboxAttachment): String {
        val name = attachment.name.filterNot { it in "/\\" || it.isISOControl() }.trim()
        val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }
        val suffix = extension?.let { ".$it" }.orEmpty()
        return name.removeSuffix(suffix).trim(' ', '.').take(65).ifBlank { "첨부파일" } + suffix
    }

    private fun inboxAttachmentMimeType(attachment: LmsInboxAttachment): String {
        if (attachment.isZip) return "application/zip"
        return attachment.mimeType?.substringBefore(';')?.trim()?.takeUnless {
            it.isEmpty() || it.equals("application/octet-stream", ignoreCase = true)
        } ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(attachment.extension) ?: "application/octet-stream"
    }

    private suspend fun fetchInboxAttachment(
        studentId: String, server: String, attachment: LmsInboxAttachment, checkAccount: () -> Unit,
    ): java.io.File {
        checkAccount()
        val cache = java.io.File(context.cacheDir, "lms-attachments")
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000
        cache.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        val directory = java.io.File(cache, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        val file = java.io.File(directory, inboxAttachmentFileName(attachment))
        try {
            withVerifiedSchoolLms("쪽지 첨부파일", studentId, server, access = LmsAccess.SharedCourseRead) {
                file.outputStream().use { copyInboxAttachment(attachment, it) }
            }
            checkAccount()
            return file
        } catch (e: Exception) {
            directory.deleteRecursively()
            throw e
        }
    }

    override suspend fun courseInvitations(studentId: String): List<LmsCourseInvitation> =
        withVerifiedSchoolLms("초대", studentId) { pendingCourseInvitations() }

    override suspend fun respondToCourseInvitation(
        studentId: String, invitation: LmsCourseInvitation, decision: LmsInvitationDecision,
    ) = withVerifiedSchoolLms("초대", studentId, access = LmsAccess.Write) { respondToCourseInvitation(invitation, decision) }

    override suspend fun courseFavoriteIds(studentId: String): Set<Int> =
        withVerifiedSchoolLms("즐겨찾기", studentId, useCache = true) { courseFavoriteIds() }

    override suspend fun setCourseFavorite(studentId: String, courseId: Int, selected: Boolean): Set<Int> =
        withVerifiedSchoolLms("즐겨찾기", studentId, access = LmsAccess.Write) { setCourseFavorite(courseId, selected) }

    private enum class LmsAccess { CanvasRead, SharedCourseRead, Write }

    private suspend fun <T> withVerifiedSchoolLms(
        label: String, studentId: String, server: String = AndroidSessionStore(context).serverUrl,
        useCache: Boolean = false, access: LmsAccess = LmsAccess.CanvasRead,
        weeklyTiming: WeeklyLmsTiming? = null, retryConnection: Boolean = true,
        request: suspend AndroidLmsReader.() -> T,
    ): T {
        val session = AndroidSessionStore(context)
        val version = accountVersion
        fun current() = accountVersion == version && session.serverUrl == server
        val cache = if (useCache) AndroidCanvasReadCache(context, server, studentId, ::current) else null
        return readCourseList(label, studentId, cache, access, weeklyTiming, retryConnection) { allowReconnect ->
            if (!current() || store.read(server, studentId) == null) throw CancellationException()
            weeklyTiming?.mark("verify_start", "auth=${if (hasCanvasToken) "token" else "cookie"}")
            try { verify(studentId) }
            catch (e: LmsSessionExpired) {
                if (!allowReconnect) throw e
                val password = AndroidSchoolCredentials(context).read(server, studentId) ?: throw e
                if (!current() || !reconnectSchoolLms(context, server, studentId, password, reuseVerifiedSession = true)) throw e
                verify(studentId)
            }
            weeklyTiming?.mark("verified")
            if (!current() || store.read(server, studentId) == null) throw CancellationException()
            // Reconnect before the request. A response with an uncertain outcome is never replayed.
            request().also {
                if (!current() || store.read(server, studentId) == null) throw CancellationException()
            }
        }
    }

    private suspend fun <T> readCourseList(
        label: String, student: String, cache: AndroidCanvasReadCache? = null,
        access: LmsAccess, weeklyTiming: WeeklyLmsTiming? = null,
        retryConnection: Boolean = true, fetch: suspend AndroidLmsReader.(allowReconnect: Boolean) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            suspend fun fetchWithReader(allowWebViewSession: Boolean): T {
                weeklyTiming?.mark("entered_sync", "mode=${if (allowWebViewSession) "shared_session" else "independent_token"}")
                val reader = schoolCanvasReader(
                    context, student, cache, weeklyTiming, allowWebViewSession, retryConnection,
                    isolateSchoolCookies = allowWebViewSession && access == LmsAccess.CanvasRead,
                )
                return try { reader.fetch(allowWebViewSession) } finally { reader.close() }
            }
            try {
                withTimeout(120000) {
                    if (access != LmsAccess.Write && canvasTokens.read(student) != null) {
                        try {
                            return@withTimeout fetchWithReader(allowWebViewSession = false)
                        } catch (_: LmsSessionExpired) {
                            weeklyTiming?.mark("fallback_to_shared_session")
                        }
                    }
                    when (access) {
                        LmsAccess.CanvasRead -> fetchWithReader(allowWebViewSession = true)
                        LmsAccess.SharedCourseRead ->
                            SchoolSyncCoordinator.withWeeklyRead { fetchWithReader(allowWebViewSession = true) }
                        LmsAccess.Write ->
                            SchoolSyncCoordinator.mutex.withLock { fetchWithReader(allowWebViewSession = true) }
                    }
                }
            } catch (e: LmsSessionExpired) {
                throw IllegalArgumentException(e.message, e)
            } catch (e: LmsFetchFailed) {
                val message = when (e.status) {
                    403 -> "이 과목의 $label 목록을 조회할 권한이 없습니다."
                    404 -> "학교 LMS에서 이 과목의 $label 목록을 찾을 수 없습니다."
                    else -> "학교 LMS에서 $label 목록을 불러오지 못했습니다. (${e.status})"
                }
                throw IllegalArgumentException(message, e)
            } catch (_: TimeoutCancellationException) {
                throw IllegalArgumentException("$label 목록 조회가 지연되고 있습니다. 잠시 후 다시 시도해주세요.")
            }
        }

    private suspend fun perform(studentId: String, password: String?, onStep: (String) -> Unit,
                                kind: String, previous: DevicePortalData? = null,
                                academicSection: PortalAcademicSection? = null,
                                academicBatch: AcademicBatch? = null,
                                onAcademicRead: ((DevicePortalData) -> Unit)? = null,
                                canvasCacheServer: String? = null,
                                academicFields: Set<AcademicField>? = null): Result {
        val request = Request(studentId, password, onStep, kind, previous,
            academicSection = academicSection, academicBatch = academicBatch, onAcademicRead = onAcademicRead,
            reuseAcademicPortal = kind == "all" && reuseAcademicPortal, canvasCacheServer = canvasCacheServer,
            academicFields = academicFields)
        return when (kind) {
            "lms", "all" -> SchoolSyncCoordinator.mutex.withLock { runBrowser(request) }
            else -> runBrowser(request)
        }
    }

    private suspend fun runBrowser(
        request: Request, server: String = AndroidSessionStore(context).serverUrl, browserContext: Context? = activity,
    ): Result =
        withContext(Dispatchers.Main.immediate) {
            val owner = browserContext ?: error("앱 화면을 연 상태에서 동기화해주세요.")
            active.add(request)
            try {
                withTimeout(if (request.kind == "login") 720_000 else 480_000) { runSchoolBrowser(owner, server, request) }
            } catch (_: TimeoutCancellationException) {
                throw IllegalArgumentException("포털 동기화 시간이 초과되었습니다. 저장된 자료는 유지했습니다. 다시 시도해주세요.")
            } finally {
                if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "request_end kind=${request.kind} completed=${request.result.isCompleted}")
                active.remove(request)
            }
        }

    override fun cancel() {
        loginPortal?.cancel()
        loginPortal = null
        if (BuildConfig.DEBUG && active.isNotEmpty()) android.util.Log.d("KnuPortalSync", "cancel_requested")
        active.toList().forEach { it.result.cancel(CancellationException("포털 동기화를 취소했습니다.")) }
    }
}
