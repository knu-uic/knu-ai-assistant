package kr.ac.kongju.knupick

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.os.SystemClock
import android.webkit.CookieManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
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
import kr.ac.kongju.knupick.data.DeviceLmsData
import kr.ac.kongju.knupick.data.LmsCourseContent
import kr.ac.kongju.knupick.data.LmsAssignmentGroup
import kr.ac.kongju.knupick.data.LmsCourseAnnouncement
import kr.ac.kongju.knupick.data.LmsCourseInvitation
import kr.ac.kongju.knupick.data.LmsInvitationDecision
import kr.ac.kongju.knupick.data.LmsCourse
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.SchoolPortalLoginRequired
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalReportDraft
import kr.ac.kongju.knupick.data.PortalWriteStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

class AndroidPortalClient(
    context: Context,
    private val reuseAcademicPortal: Boolean = true,
    private val parallelInitialSync: Boolean = true,
) : DevicePortalClient, DeviceCounselingClient {
    private val context = context.applicationContext
    private val store = AndroidAcademicStore(context.applicationContext)
    private val credentials = AndroidSchoolCredentials(context.applicationContext)
    private var activity: Activity? = null
    @Volatile private var accountVersion = 0L
    private val active = mutableSetOf<Request>()
    private var counselingPrefetch: CounselingPrefetch? = null
    private val counselingHistoryLock = kotlinx.coroutines.sync.Mutex()
    private val counselingAdvisorsLock = kotlinx.coroutines.sync.Mutex()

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
    )
    internal class AcademicBatch(
        var section: PortalAcademicSection?,
        val nextSection: () -> PortalAcademicSection?,
        val onSection: (PortalAcademicSection?, DevicePortalData) -> Unit,
    )
    internal class InitialSync {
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
                          val counseling: SchoolCounselingRequest? = null) {
        val result = CompletableDeferred<Result>()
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
    internal suspend fun warmUpPortal(server: String, student: String) {
        var password: String? = null
        try {
            SchoolPortalSessions.warmUp(context, server, student) {
                withContext(Dispatchers.IO) { credentials.read(server, student) }.also { password = it }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: SchoolCredentialsRejected) {
            password?.let { credentials.discardRejected(server, student, it) }
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_warmup_failed type=${error.javaClass.simpleName}")
        }
    }

    override fun cached(serverUrl: String, studentId: String?) = store.read(serverUrl, studentId)
    override fun save(serverUrl: String, value: DevicePortalData) {
        synchronized(AndroidLmsBackground.accountGuard) {
            store.write(serverUrl, value)
            AndroidLmsBackground.foregroundSaved(context, serverUrl, value)
        }
    }
    override fun saveAcademicSync(serverUrl: String, value: DevicePortalData): DevicePortalData =
        synchronized(AndroidLmsBackground.accountGuard) {
            val previous = store.read(serverUrl)
            if (AndroidSessionStore(context).serverUrl != serverUrl ||
                (previous != null && previous.student_id != value.student_id)) throw CancellationException()
            value.mergeAcademicSync(previous).also { store.write(serverUrl, it) }
        }
    override suspend fun saveLmsSync(serverUrl: String, value: DevicePortalData) {
        synchronized(AndroidLmsBackground.accountGuard) {
            store.write(serverUrl, value)
            AndroidLmsBackground.foregroundSaved(context, serverUrl, value, checkAlerts = true)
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
            AndroidNotificationHistory(context).clear("$serverUrl\n$student")
            AndroidCanvasReadCache(context, serverUrl, student).clear()
        }
        credentials.clear()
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
    override suspend fun authenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        authenticateSchool(studentId, password, onStep, reconnect = false)

    override suspend fun reauthenticate(studentId: String, password: String, onStep: (String) -> Unit): DevicePortalLogin =
        authenticateSchool(studentId, password, onStep, reconnect = true)

    private suspend fun authenticateSchool(
        studentId: String, password: String, onStep: (String) -> Unit, reconnect: Boolean,
    ): DevicePortalLogin {
        val server = AndroidSessionStore(context).serverUrl
        val version = accountVersion
        val result = perform(studentId, password, onStep, "login")
        require(result.lmsCookie.isNotBlank()) { "학교 LMS 로그인 세션을 확인하지 못했습니다." }
        if (reconnect) require(result.credentialsVerified) { "학교 LMS에서 새 비밀번호를 확인하지 못했습니다." }
        if (result.credentialsVerified) {
            requireSchoolAccount(server, studentId, version)
            credentials.saveVerified(server, studentId, password)
            if (reconnect) {
                require(credentials.read(server, studentId) == password) { "휴대폰에 새 비밀번호를 저장하지 못했습니다." }
            }
            SchoolPortalSessions.passwordVerified(server, studentId)
        }
        if (reconnect) {
            onStep("통합정보시스템 다시 연결 중…")
            SchoolPortalSessions.warmUp(context, server, studentId) { password }
            requireSchoolAccount(server, studentId, version)
        }
        return DevicePortalLogin(studentId, result.lmsCookie)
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
            val existing = journal.entries().firstOrNull { it.id == id }
            if (existing != null) {
                if (!beforeDispatch()) return@withLock CounselingReceipt("verification_required")
                onStage(PortalWriteStage.Confirming)
                return@withLock verifyCounselingEntry(server, student, version, journal, existing, context)
            }
            var dispatched = false
            val task = SchoolCounselingRequest.Submit(application) { priorMatches ->
                synchronized(AndroidLmsBackground.accountGuard) {
                    requireSchoolAccount(server, student, version)
                    // A restart between the two saves will find this record and only look up the receipt.
                    dispatched = journal.dispatch(AndroidCounselingJournal.Entry(id, application, priorMatches))
                    dispatched && beforeDispatch()
                }
            }
            try {
                onStage(PortalWriteStage.Connecting)
                if (runCounseling(server, student, version, task, context, onStage).submitted) {
                    journal.markSubmitted(id)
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

    internal suspend fun confirmQueuedCounseling(job: PortalWriteJob): CounselingReceipt =
        verifyCounseling(job.server, job.student, AndroidCounselingJournal.id(requireNotNull(job.counseling)), context)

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
        return try {
            val result = runCounseling(server, student, version,
                SchoolCounselingRequest.Verify(entry.application, entry.priorMatches), browserContext)
            if (result.submitted) {
                journal.markSubmitted(entry.id)
                CounselingReceipt("submitted")
            } else CounselingReceipt("verification_required")
        } catch (_: SchoolPortalLoginRequired) {
            CounselingReceipt("needs_reconnect")
        }
    }

    override suspend fun lmsSessionCookie(): String? = withContext(Dispatchers.Main) {
        CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr")?.takeIf { it.isNotBlank() }
    }
    override suspend fun synchronizeLms(previous: DevicePortalData, password: String?, onStep: (String) -> Unit): DevicePortalData =
        synchronizeWithBoards(previous.student_id, password, onStep, "lms", previous)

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
                latest.copy(portal_boards = boards, synced_at = maxOf(System.currentTimeMillis(), latest.synced_at + 1))
            } != null
        }

    private suspend fun synchronizeInitial(
        studentId: String, password: String?, onStep: (String) -> Unit, onPartial: (DevicePortalData) -> Unit,
    ): DevicePortalData = SchoolSyncCoordinator.mutex.withLock {
        coroutineScope {
            val server = AndroidSessionStore(context).serverUrl
            val loginSecret = password ?: credentials.read(server, studentId)
            val initial = InitialSync()
            val empty = DevicePortalData(studentId, "", "", 0, synced_at = 0)
            var snapshot = cached(server, studentId) ?: empty
            val lms = async {
                suspend fun read(): DeviceLmsData? = runBrowser(
                    Request(studentId, null, {}, "lms", empty, initialSync = initial),
                ).data?.lms
                try {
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
                    runBrowser(Request(studentId, loginSecret, progress, "portal", null, onAcademicRead = { data ->
                        snapshot = data.retaining(snapshot)
                        onPartial(snapshot)
                    }, reuseAcademicPortal = true, initialSync = initial))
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
            val boards = academic.boards ?: reconnectBoards(server, studentId, initial.courses.await(), loginSecret, onStep, "all")
            val warnings = if (lmsData == null) snapshot.warnings + "LMS를 가져오지 못했습니다. 이전 자료를 유지했습니다."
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
        val data = requireNotNull(result.data)
        val boards = result.boards ?: reconnectBoards(server, studentId, data.lms?.courses.orEmpty(), password, onStep, kind)
        return boards?.let { data.copy(portal_boards = it) } ?: data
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
    ): Result {
        val server = AndroidSessionStore(context).serverUrl
        val loginSecret = password ?: credentials.read(server, studentId)
        return try {
            val result = readPortalWithRetry(onStep) { progress ->
                val section = academicBatch?.section ?: academicSection
                val requestKind = if (academicBatch != null && section == null) "profile" else kind
                val saved = if (section == null) previous else cached(server, studentId)?.takeIf {
                    it.synced_at > 0 && it.name.isNotBlank() && it.major.isNotBlank() && it.year in 1..12
                }
                perform(studentId, loginSecret, progress, requestKind, saved, academicSection, academicBatch, onAcademicRead,
                    canvasCacheServer = server.takeIf { requestKind == "lms" })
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
        val courses = withVerifiedSchoolLms("할 일", studentId, serverUrl, useCache = true) {
            val active = store.read(serverUrl, studentId)?.lms?.courses.orEmpty()
            val selected = active.filter { it.course_id in courseIds }
            if (selected.isEmpty()) return@withVerifiedSchoolLms selected
            val assignments = readTodo(active)
            updateSchoolSnapshot(serverUrl, studentId) { latest ->
                latest.copy(lms = latest.lms?.withRefreshedTasks(courseIds, setOf("assignment", "quiz"), assignments))
            }
            var reconnected = false
            for ((index, course) in selected.withIndex()) {
                withContext(Dispatchers.Main) { onStep("미수강 강의 확인 중… ${index + 1}/${selected.size}") }
                val pending = withTimeoutOrNull(25_000) {
                    try {
                        pendingLectures(course)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val canReconnect = e is LmsSessionExpired || (e is LmsFetchFailed && e.status == 400)
                        if (reconnected || !canReconnect) return@withTimeoutOrNull null
                        reconnected = true
                        val password = credentials.read(serverUrl, studentId)
                        if (!reconnectSchoolLms(context, serverUrl, studentId, password, course.course_id)) {
                            return@withTimeoutOrNull null
                        }
                        verify(studentId)
                        try {
                            pendingLectures(course)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                } ?: continue
                updateSchoolSnapshot(serverUrl, studentId) { latest ->
                    latest.copy(lms = latest.lms?.withRefreshedTasks(setOf(course.course_id), setOf("lecture"), pending))
                }
            }
            selected
        }
        if (courses.any { !it.term.isNullOrBlank() }) {
            onStep("포털 리포트 확인 중…")
            refreshBoardLists(serverUrl, studentId, courses, PortalBoardCategory.Reports)
        }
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
        if (AndroidSessionStore(context).serverUrl != server || store.read(server, student) == null) {
            throw CancellationException()
        }
        val fresh = readPortalBoards(activity ?: context, server, student, courses, category = category)
            ?: throw IllegalArgumentException("학교 포털에서 ${category.label} 목록을 확인하지 못했습니다.")
        if (fresh.courses.values.none { category in it }) return fresh
        updateSchoolSnapshot(server, student) { latest ->
            val boards = latest.portal_boards?.withRefreshedCategory(fresh, category) ?: fresh.copy(incomplete = true)
            latest.copy(portal_boards = boards)
        }
        return fresh
    }

    override suspend fun courseContent(studentId: String, courseId: Int): LmsCourseContent =
        measureLmsRefresh("weekly") { readCourseContent(studentId, courseId) }

    private suspend fun readCourseContent(studentId: String, courseId: Int): LmsCourseContent {
        val server = AndroidSessionStore(context).serverUrl
        return withVerifiedSchoolLms("주차별 학습", studentId, server, useCache = true) {
            val content = courseContent(courseId)
            val confirmed = content.modules.flatMap { it.items }
                .filter { it.completed == true || it.attendance == "attendance" }
                .map { "lecture_item:$courseId:${it.id}" }.toSet()
            updateSchoolSnapshot(server, studentId) { latest ->
                val lms = latest.lms ?: return@updateSchoolSnapshot latest
                val tasks = lms.tasks.map { if (it.task_type == "lecture" && it.external_id in confirmed) it.copy(is_done = true) else it }
                latest.copy(lms = lms.copy(tasks = tasks))
            }
            AndroidLmsBackground.sessionVerified(context, server, studentId)
            content
        }
    }

    override suspend fun courseAssignments(studentId: String, courseId: Int): List<LmsAssignmentGroup> =
        measureLmsRefresh("assignments") { withVerifiedSchoolLms("과제", studentId, useCache = true) { courseAssignments(courseId) } }

    override suspend fun courseAnnouncements(studentId: String, courseId: Int): List<LmsCourseAnnouncement> =
        measureLmsRefresh("announcements") { withVerifiedSchoolLms("공지", studentId, useCache = true) { courseAnnouncements(courseId) } }

    override suspend fun courseInvitations(studentId: String): List<LmsCourseInvitation> =
        withVerifiedSchoolLms("초대", studentId) { pendingCourseInvitations() }

    override suspend fun respondToCourseInvitation(
        studentId: String, invitation: LmsCourseInvitation, decision: LmsInvitationDecision,
    ) = withVerifiedSchoolLms("초대", studentId) { respondToCourseInvitation(invitation, decision) }

    override suspend fun courseFavoriteIds(studentId: String): Set<Int> =
        withVerifiedSchoolLms("즐겨찾기", studentId, useCache = true) { courseFavoriteIds() }

    override suspend fun setCourseFavorite(studentId: String, courseId: Int, selected: Boolean): Set<Int> =
        withVerifiedSchoolLms("즐겨찾기", studentId) { setCourseFavorite(courseId, selected) }

    private suspend fun <T> withVerifiedSchoolLms(
        label: String, studentId: String, server: String = AndroidSessionStore(context).serverUrl,
        useCache: Boolean = false, request: suspend AndroidLmsReader.() -> T,
    ): T {
        val session = AndroidSessionStore(context)
        val version = accountVersion
        fun current() = accountVersion == version && session.serverUrl == server
        val cache = if (useCache) AndroidCanvasReadCache(context, server, studentId, ::current) else null
        return readCourseList(label, cache) {
            if (!current() || store.read(server, studentId) == null) throw CancellationException()
            try { verify(studentId) }
            catch (e: LmsSessionExpired) {
                val password = AndroidSchoolCredentials(context).read(server, studentId) ?: throw e
                if (!current() || !reconnectSchoolLms(context, server, studentId, password)) throw e
                verify(studentId)
            }
            if (!current() || store.read(server, studentId) == null) throw CancellationException()
            // Reconnect before the request. A response with an uncertain outcome is never replayed.
            request()
        }
    }

    private suspend fun <T> readCourseList(
        label: String, cache: AndroidCanvasReadCache? = null, fetch: suspend AndroidLmsReader.() -> T,
    ): T =
        withContext(Dispatchers.IO) {
            try {
                withTimeout(120000) {
                    SchoolSyncCoordinator.mutex.withLock {
                        val reader = AndroidLmsReader(readCache = cache)
                        try { reader.fetch() } finally { reader.close() }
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
                                canvasCacheServer: String? = null): Result {
        val request = Request(studentId, password, onStep, kind, previous,
            academicSection = academicSection, academicBatch = academicBatch, onAcademicRead = onAcademicRead,
            reuseAcademicPortal = kind == "all" && reuseAcademicPortal, canvasCacheServer = canvasCacheServer)
        return when (kind) {
            "login" -> SchoolSyncCoordinator.mutex.withLock { SchoolPortalSessions.authenticating { runBrowser(request) } }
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
        if (BuildConfig.DEBUG && active.isNotEmpty()) android.util.Log.d("KnuPortalSync", "cancel_requested")
        active.toList().forEach { it.result.cancel(CancellationException("포털 동기화를 취소했습니다.")) }
    }
}
