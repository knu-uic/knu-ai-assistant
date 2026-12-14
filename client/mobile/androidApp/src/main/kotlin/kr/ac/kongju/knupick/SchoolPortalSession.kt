package kr.ac.kongju.knupick

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kr.ac.kongju.knupick.data.AcademicField
import kr.ac.kongju.knupick.data.PortalAcademicSection
import kr.ac.kongju.knupick.data.SchoolPortalConnection
import kr.ac.kongju.knupick.data.SchoolPortalLoginRequired
import kotlin.coroutines.resume

internal class BackgroundPortalBoardReadDeferred : CancellationException("A direct portal board request is waiting")

/** One Webcrea E-Class frame, accessed on the main thread. Only automatic list reads can be deferred. */
internal class PortalEclassAccess {
    private val mutex = Mutex()
    private var automaticRead: Job? = null
    private var foregroundRequests = 0
    private var foregroundIdle = CompletableDeferred(Unit)

    suspend fun <T> withForeground(work: suspend () -> T): T {
        if (foregroundRequests == 0) foregroundIdle = CompletableDeferred()
        foregroundRequests++
        try {
            automaticRead?.cancel(BackgroundPortalBoardReadDeferred())
            return mutex.withLock { work() }
        } finally {
            foregroundRequests--
            if (foregroundRequests == 0) foregroundIdle.complete(Unit)
        }
    }

    suspend fun awaitForeground() {
        while (foregroundRequests > 0) foregroundIdle.await()
    }

    suspend fun <T> withBackgroundRead(work: suspend () -> T): T = coroutineScope {
        if (foregroundRequests > 0) throw BackgroundPortalBoardReadDeferred()
        mutex.withLock {
            if (foregroundRequests > 0) throw BackgroundPortalBoardReadDeferred()
            automaticRead = coroutineContext.job
            try { work() } finally { automaticRead = null }
        }
    }
}

/** One verified integrated portal per app process. All access to the WebView is on the main thread. */
internal class SchoolPortalSession(val browser: WebView, val owner: SchoolSyncBrowser, val credentialsVerified: Boolean) {
    val id = android.os.SystemClock.elapsedRealtime()
    private val locks = mutableMapOf<String, Mutex>()
    private val eclass = PortalEclassAccess()
    val readers = mutableSetOf<SchoolSyncBrowser>()
    @Volatile var reportReader: SchoolSyncBrowser? = null
    private var ended: Exception? = null
    val valid get() = ended == null

    suspend fun awaitForegroundEclass() = eclass.awaitForeground()

    suspend fun <T> withTabs(tabs: List<String>, backgroundBoardRead: Boolean, work: suspend () -> T): T {
        suspend fun lock(index: Int): T {
            ended?.let { throw it }
            if (index == tabs.size) return work()
            val tab = tabs[index]
            if (tab == SchoolPortalSessions.Eclass) {
                return if (backgroundBoardRead) eclass.withBackgroundRead { lock(index + 1) }
                else eclass.withForeground { lock(index + 1) }
            }
            return locks.getOrPut(tab) { Mutex() }.withLock { lock(index + 1) }
        }
        return lock(0)
    }

    fun invalidate(error: Exception = SchoolPortalSessionExpired()) {
        if (!valid) return
        ended = error
        SchoolPortalSessions.sessionEnded(this, error)
        readers.toList().forEach { it.endSession(error) }
        // Native callbacks can invalidate the session while their WebView is still on the stack.
        Handler(Looper.getMainLooper()).post { owner.close() }
    }
}

internal object SchoolPortalSessions {
    const val Profile = "1000000033"
    const val Timetable = "1000000062"
    const val GradeDistribution = "1000000103"
    const val CumulativeGrades = "1000000102"
    const val Graduation = "1000000111"
    const val Eclass = "1000000086"
    const val CounselingForm = "1000000248"
    const val CounselingHistory = "1000000249"

    data class Account(val server: String, val student: String)
    data class ConnectionState(val server: String, val student: String, val status: SchoolPortalConnection)
    private data class LmsReconnectResult(val account: Account, val verified: Boolean)

    private val status = MutableStateFlow<ConnectionState?>(null)
    val connectionState = status.asStateFlow()
    private val rejectedPassword = MutableStateFlow<Account?>(null)
    val passwordRejection = rejectedPassword.asStateFlow()
    private val connection = Mutex()
    private var completedLmsReconnect: LmsReconnectResult? = null
    private var pendingConnection: Pair<Account, CompletableDeferred<SchoolPortalSession>>? = null
    // These browser owners use the application context and are unmounted on Activity destruction.
    @SuppressLint("StaticFieldLeak")
    private var session: Pair<Account, SchoolPortalSession>? = null
    @SuppressLint("StaticFieldLeak")
    private var connecting: SchoolSyncBrowser? = null
    private var activity: java.lang.ref.WeakReference<Activity>? = null

    fun attach(activity: Activity) {
        this.activity = java.lang.ref.WeakReference(activity)
        session?.second?.owner?.mount(activity)
        connecting?.mount(activity)
    }

    fun detach(activity: Activity) {
        if (this.activity?.get() !== activity) return
        this.activity = null
        session?.second?.owner?.mount(null)
        connecting?.mount(null)
    }

    fun reset(clearPasswordRejection: Boolean = true) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { reset(clearPasswordRejection) }
            return
        }
        if (clearPasswordRejection) rejectedPassword.value = null
        val end = CancellationException("학교 계정이 변경되었습니다.")
        status.value = null
        completedLmsReconnect = null
        pendingConnection?.second?.completeExceptionally(end)
        connecting?.close()
        session?.second?.invalidate(end)
        session = null
    }

    suspend fun prepareAuthentication() = withContext(Dispatchers.Main.immediate) {
        reset(clearPasswordRejection = false)
        connection.withLock {
            suspendCancellableCoroutine<Unit> { continuation ->
                CookieManager.getInstance().removeAllCookies {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    suspend fun connectDuringLogin(
        context: Context, server: String, student: String, password: String, allowPassword: () -> Boolean,
    ) = withContext(Dispatchers.Main.immediate) {
        acquire(context, Account(server, student), false, {}, "login", allowPassword) { password }
        Unit
    }

    // Both school login flows use WebView's SSO cookies.
    suspend fun reconnectLms(account: Account, reuseVerifiedSession: Boolean, work: suspend () -> Boolean): Boolean {
        val previous = completedLmsReconnect
        return connection.withLock {
            val completed = completedLmsReconnect
            // Share the outcome of a reconnect that finished while this caller was waiting.
            if (reuseVerifiedSession && completed !== previous && completed?.account == account) return@withLock completed.verified
            work().also { verified ->
                if (reuseVerifiedSession || verified) completedLmsReconnect = LmsReconnectResult(account, verified)
            }
        }
    }

    fun needsNewPassword(server: String, student: String): Boolean =
        rejectedPassword.value == Account(server, student)

    fun recordPasswordRejection(context: Context, server: String, student: String, password: String) {
        if (AndroidSessionStore(context).serverUrl != server ||
            AndroidAcademicStore(context).read(server)?.student_id != student) return
        if (AndroidSchoolCredentials(context).discardRejected(server, student, password)) {
            rejectedPassword.value = Account(server, student)
        }
    }

    fun passwordVerified(server: String, student: String) {
        if (needsNewPassword(server, student)) rejectedPassword.value = null
    }

    private fun tabs(request: AndroidPortalClient.Request): List<String> {
        request.academicFields?.let { fields ->
            return buildList {
                fields.forEach { field ->
                    add(when (field) {
                        AcademicField.Profile -> Profile
                        AcademicField.Timetable -> Timetable
                        AcademicField.GradeDistribution -> GradeDistribution
                        AcademicField.CumulativeGrades -> CumulativeGrades
                        AcademicField.GraduationCredits -> Graduation
                    })
                }
                if (request.initialSync?.readBoards == true) add(Eclass)
            }.sorted()
        }
        val academic = when (request.academicSection) {
            PortalAcademicSection.Timetable -> listOf(Timetable)
            PortalAcademicSection.Grades -> listOf(GradeDistribution, CumulativeGrades)
            PortalAcademicSection.Credits -> listOf(Graduation)
            null -> listOf(Timetable, GradeDistribution, CumulativeGrades, Graduation)
        }
        return when (request.kind) {
            "eclass" -> listOf(Eclass)
            "counseling" -> when (request.counseling) {
                is SchoolCounselingRequest.Submit -> listOf(CounselingForm, CounselingHistory)
                is SchoolCounselingRequest.History, is SchoolCounselingRequest.Verify,
                is SchoolCounselingRequest.Cancellation -> listOf(CounselingHistory)
                else -> listOf(CounselingForm)
            }
            "profile" -> if (request.academicBatch == null) listOf(Profile) else listOf(Profile) + academic
            "portal", "all" -> buildList {
                if (request.previous == null || request.academicBatch != null) add(Profile)
                addAll(if (request.academicBatch != null) listOf(Timetable, GradeDistribution, CumulativeGrades, Graduation) else academic)
                if (request.kind == "all" || request.initialSync != null) add(Eclass)
            }
            else -> emptyList()
        }.distinct().sorted()
    }

    suspend fun <T> use(
        context: Context, server: String, request: AndroidPortalClient.Request,
        work: suspend (SchoolPortalSession?, Boolean) -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val tabs = tabs(request)
        if (tabs.isEmpty()) return@withContext work(null, false)
        val account = Account(server, request.studentId)
        val requireCachedAccount = request.kind == "eclass" || request.kind == "counseling"
        val (portal, verification) = acquire(context, account, requireCachedAccount, request.progress, "query") { request.password }
        portal.withTabs(tabs, request.backgroundBoardRead) {
            requireAccount(context, account, requireCachedAccount)
            work(portal, verification)
        }
    }

    suspend fun warmUp(context: Context, server: String, student: String, password: suspend () -> String?) =
        withContext(Dispatchers.Main.immediate) {
            acquire(context, Account(server, student), true, {}, "warmup", password = password)
            Unit
        }

    suspend fun awaitForegroundEclass(server: String, student: String) = withContext(Dispatchers.Main.immediate) {
        session?.takeIf { it.first == Account(server, student) }?.second?.awaitForegroundEclass()
    }

    suspend fun warmUpSaved(context: Context, server: String, student: String) {
        val credentials = AndroidSchoolCredentials(context.applicationContext)
        var password: String? = null
        try {
            warmUp(context, server, student) {
                withContext(Dispatchers.IO) { credentials.read(server, student) }.also { password = it }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SchoolCredentialsRejected) {
            password?.let { credentials.discardRejected(server, student, it) }
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_warmup_failed type=${error.javaClass.simpleName}")
        }
    }

    private fun requireAccount(context: Context, account: Account, requireCachedAccount: Boolean) {
        val app = context.applicationContext
        val saved = AndroidAcademicStore(app).read(account.server)?.student_id
        if (AndroidSessionStore(app).serverUrl != account.server ||
            (saved != account.student && (saved != null || requireCachedAccount))) {
            throw CancellationException("학교 계정이 변경되었습니다.")
        }
    }

    private suspend fun acquire(
        context: Context, account: Account, requireCachedAccount: Boolean, progress: (String) -> Unit,
        source: String, allowPassword: (() -> Boolean)? = null, password: suspend () -> String?,
    ): Pair<SchoolPortalSession, Boolean> {
        val pending = pendingConnection
        if (pending?.first == account) {
            requireAccount(context, account, requireCachedAccount)
            traceConnection("waiting source=$source")
            progress("통합정보시스템 연결 중…")
            val ready = pending.second.await()
            requireAccount(context, account, requireCachedAccount)
            return ready to false
        }
        return connection.withLock {
            requireAccount(context, account, requireCachedAccount)
            val current = session
            if (current?.first == account && current.second.valid) {
                traceConnection("reused source=$source session=${current.second.id}")
                return@withLock current.second to false
            }
            if (allowPassword == null && needsNewPassword(account.server, account.student)) {
                throw SchoolCredentialsRejected(passwordMismatch = true)
            }
            current?.second?.invalidate(CancellationException("학교 로그인 세션이 바뀌었습니다."))
            session = null
            val result = CompletableDeferred<SchoolPortalSession>()
            pendingConnection = account to result
            publish(account, SchoolPortalConnection.Connecting)
            traceConnection("start source=$source")
            var owner: SchoolSyncBrowser? = null
            var bootstrap: AndroidPortalClient.Request? = null
            try {
                val secret = password()
                if (result.isCompleted) result.await()
                requireAccount(context, account, requireCachedAccount)
                bootstrap = AndroidPortalClient.Request(account.student, secret, progress, "portal_session", null,
                    allowPortalPassword = allowPassword)
                owner = SchoolSyncBrowser(context.applicationContext, account.server, bootstrap)
                connecting = owner
                owner.start()
                owner.mount(activity?.get() ?: context as? Activity)
                bootstrap.result.await()
                requireAccount(context, account, requireCachedAccount)
                val ready = owner.ownedSession ?: throw SchoolPortalSessionExpired()
                if (!ready.valid) throw SchoolPortalSessionExpired()
                CookieManager.getInstance().flush()
                session = account to ready
                publish(account, SchoolPortalConnection.Connected)
                traceConnection("ready source=$source session=${ready.id}")
                result.complete(ready)
                ready to ready.credentialsVerified
            } catch (error: Throwable) {
                if (result.completeExceptionally(error)) {
                    publish(account, when (error) {
                        is CancellationException -> SchoolPortalConnection.Waiting
                        is SchoolPortalLoginRequired -> SchoolPortalConnection.ReconnectRequired
                        else -> SchoolPortalConnection.Failed
                    })
                }
                throw error
            } finally {
                pendingConnection = null
                connecting = null
                bootstrap?.password = null
                if (session?.second?.owner !== owner) owner?.close()
            }
        }
    }

    fun sessionEnded(ended: SchoolPortalSession, error: Exception) {
        val current = session ?: return
        if (current.second !== ended || status.value == null) return
        publish(current.first, if (error is SchoolPortalSessionExpired) SchoolPortalConnection.ReconnectRequired
            else SchoolPortalConnection.Waiting)
    }

    private fun publish(account: Account, connection: SchoolPortalConnection) {
        status.value = ConnectionState(account.server, account.student, connection)
    }

    private fun traceConnection(message: String) {
        if (BuildConfig.DEBUG) android.util.Log.d("KnuPortalSync", "portal_connection event=$message")
    }
}
