package kr.ac.kongju.knupick

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CounselingApplication
import kr.ac.kongju.knupick.data.CounselingCancellation
import kr.ac.kongju.knupick.data.CounselingCancellationStatus
import kr.ac.kongju.knupick.data.DevicePortalData
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalBoardJob
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardRequest
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalBoardsSnapshot
import kr.ac.kongju.knupick.data.PortalCounselingSelection
import kr.ac.kongju.knupick.data.PortalReportDraft
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.PortalPostOperation
import kr.ac.kongju.knupick.data.PortalWriteStage
import kr.ac.kongju.knupick.data.isSubmitted
import kr.ac.kongju.knupick.data.matches
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

@Serializable
internal enum class PortalWritePhase {
    Queued, Dispatched, Sent, Rejected, Unconfirmed;

    val pending: Boolean get() = this == Queued || this == Dispatched
}

@Serializable
internal data class PortalWriteJob(
    val id: String,
    val server: String,
    val student: String,
    val year: Int = 0,
    val semester: Int = 0,
    val courseId: Int = 0,
    val reportId: String = "",
    val replacing: Boolean = false,
    val previousSubmittedAt: String = "",
    val file: PortalReportFile? = null,
    val phase: PortalWritePhase = PortalWritePhase.Queued,
    val error: String = "",
    val draft: PortalBoardDraft? = null,
    val existingPostIds: Set<String> = emptySet(),
    val previousAttachmentRevision: String = "",
    val confirmedPostId: String? = null,
    val counseling: CounselingApplication? = null,
    val counselingCancellation: PortalCounselingSelection? = null,
    @Transient val stage: PortalWriteStage? = null,
) {
    val request get() = draft?.request ?: PortalBoardRequest(courseId, PortalBoardAction.Report, reportId)
    val isCounseling get() = counseling != null || counselingCancellation != null

    fun matches(server: String, student: String?, boards: PortalBoardsSnapshot?): Boolean =
        !isCounseling && this.server == server && this.student == student &&
            boards?.year == year && boards.semester == semester

    fun canRun(server: String, account: DevicePortalData?): Boolean =
        if (!isCounseling) matches(server, account?.student_id, account?.portal_boards)
        else this.server == server && student == account?.student_id

    val progressStage: PortalWriteStage?
        get() = when (phase) {
            PortalWritePhase.Queued -> stage ?: PortalWriteStage.Queued
            PortalWritePhase.Dispatched -> stage ?: PortalWriteStage.Confirming
            else -> null
        }

    fun newReceipt(boards: PortalBoardsSnapshot?): PortalBoardPost? =
        boards?.takeIf { it.year == year && it.semester == semester }
            ?.courses?.get(courseId)?.get(PortalBoardCategory.Reports)?.firstOrNull {
                it.id == reportId && it.isSubmitted && it.submitted_at.isNotBlank() && it.submitted_at != previousSubmittedAt
            }

    fun confirmedPost(posts: List<PortalBoardPost>, schoolId: String? = confirmedPostId): String? {
        val writing = draft ?: return null
        val attachment = writing.attachment
        val itemId = request.itemId
        if (writing.operation == PortalPostOperation.Delete) return itemId?.takeIf { id -> posts.none { it.id == id } }
        val id = itemId ?: schoolId
        return posts.singleOrNull { post ->
            val target = if (id != null) post.id == id else post.id !in existingPostIds
            target && post.can_edit == true && when (writing.operation) {
                PortalPostOperation.RemoveAttachment -> post.attachment.isBlank()
                PortalPostOperation.Save -> post.matches(writing) && (
                    attachment == null || (post.attachment == attachment.name &&
                        (itemId == null || post.attachment_revision.isNotBlank() && post.attachment_revision != previousAttachmentRevision))
                    )
                PortalPostOperation.Delete -> false
            }
        }?.id
    }

    fun uiStatus() = PortalBoardJob(
        result = when (phase) {
            PortalWritePhase.Queued, PortalWritePhase.Dispatched -> PortalBoardSendResult.Sending
            PortalWritePhase.Sent -> PortalBoardSendResult.Sent(confirmedPostId)
            PortalWritePhase.Rejected -> PortalBoardSendResult.Rejected(error)
            PortalWritePhase.Unconfirmed -> PortalBoardSendResult.Unconfirmed
        },
        draft = draft,
        existingPostIds = existingPostIds,
        stage = progressStage,
    )

    fun cancellationStatus() = CounselingCancellation(
        status = when (phase) {
            PortalWritePhase.Queued, PortalWritePhase.Dispatched -> CounselingCancellationStatus.Pending
            PortalWritePhase.Sent -> CounselingCancellationStatus.Confirmed
            PortalWritePhase.Unconfirmed -> CounselingCancellationStatus.Unconfirmed
            PortalWritePhase.Rejected -> CounselingCancellationStatus.Rejected
        },
        message = error,
    )
}

/** Records dispatch before the file is made available to the school WebView. */
internal class PortalWriteQueue private constructor(private val context: Context) {
    private val journal = AndroidSecretFile(File(context.noBackupFilesDir, "portal-report-queue.enc"), "knu_pick_report_queue_v1")
    private val resolver = context.contentResolver
    private val history = runCatching {
        try { Json.decodeFromString<List<PortalWriteJob>>(journal.read(SCOPE, 1_048_576).decodeToString()) }
        catch (_: FileNotFoundException) { emptyList() }
    }
    private val mutableJobs = MutableStateFlow(history.getOrDefault(emptyList()))
    val jobs = mutableJobs.asStateFlow()

    private fun save(updated: List<PortalWriteJob>) {
        check(history.isSuccess) { "학교 포털 작업 기록을 읽지 못했습니다." }
        journal.write(SCOPE, Json.encodeToString(updated).encodeToByteArray())
        val released = mutableJobs.value.mapNotNull { it.file?.uri }.toSet() - updated.mapNotNull { it.file?.uri }.toSet()
        mutableJobs.value = updated
        released.forEach { uri -> runCatching { resolver.releasePersistableUriPermission(Uri.parse(uri), READ) } }
    }

    fun enqueue(server: String, student: String, draft: PortalReportDraft) = synchronized(AndroidLmsBackground.accountGuard) {
        check(history.isSuccess) { "리포트 제출 기록을 읽지 못했습니다." }
        val cached = AndroidAcademicStore(context).read(server, student)
        val boards = cached?.portal_boards
        val request = draft.request
        val report = boards?.courses?.get(request.courseId)?.get(PortalBoardCategory.Reports)
            ?.firstOrNull { it.id == request.itemId }
        require(boards != null && report != null && request.action == PortalBoardAction.Report &&
            AndroidSessionStore(context).serverUrl == server) { "학교 리포트와 과목을 확인하지 못했습니다." }
        val previous = jobs.value.firstOrNull { it.matches(server, student, boards) && it.request == request }
        if (previous?.phase?.pending == true || previous?.phase == PortalWritePhase.Unconfirmed) return@synchronized
        require(draft.replacing == report.isSubmitted) { "제출 상태가 변경됐습니다. 리포트를 다시 확인해주세요." }

        enqueueJob(PortalWriteJob(UUID.randomUUID().toString(), server, student, boards.year, boards.semester,
            request.courseId, report.id, draft.replacing, report.submitted_at, draft.file), previous, boards)
    }

    fun enqueue(server: String, student: String, draft: PortalBoardDraft) = synchronized(AndroidLmsBackground.accountGuard) {
        check(history.isSuccess) { "학교 포털 작업 기록을 읽지 못했습니다." }
        val boards = AndroidAcademicStore(context).read(server, student)?.portal_boards
        val request = draft.request
        val posts = boards?.courses?.get(request.courseId)?.get(request.action.category)
        require(boards != null && posts != null && request.action != PortalBoardAction.Report &&
            AndroidSessionStore(context).serverUrl == server) { "학교 포털과 연결된 게시판을 확인하지 못했습니다." }
        val previous = jobs.value.firstOrNull { it.matches(server, student, boards) && it.request == request }
        if (previous?.phase?.pending == true || previous?.phase == PortalWritePhase.Unconfirmed) return@synchronized
        val post = request.itemId?.let { id -> posts.firstOrNull { it.id == id } }
        if (request.itemId != null) require(post?.can_edit == true) { "학교에서 수정할 수 있는 글을 확인하지 못했습니다." }
        if (draft.operation != PortalPostOperation.Save) require(post != null && draft.attachment == null)
        if (draft.operation == PortalPostOperation.RemoveAttachment) require(post?.attachment?.isNotBlank() == true)
        if (draft.operation == PortalPostOperation.Save && post != null) {
            require(draft.attachment != null || !post.matches(draft)) { "변경된 내용이 없습니다." }
        }
        enqueueJob(PortalWriteJob(UUID.randomUUID().toString(), server, student, boards.year, boards.semester,
            request.courseId, file = draft.attachment, draft = draft, existingPostIds = posts.map { it.id }.toSet(),
            previousAttachmentRevision = post?.attachment_revision.orEmpty()), previous, boards)
    }

    fun enqueue(server: String, student: String, application: CounselingApplication) = synchronized(AndroidLmsBackground.accountGuard) {
        val normalized = AndroidCounselingJournal.normalize(application)
        val job = PortalWriteJob(UUID.randomUUID().toString(), server, student, counseling = normalized)
        val activeServer = AndroidSessionStore(context).serverUrl
        require(job.canRun(activeServer, AndroidAcademicStore(context).read(activeServer))) { "연결된 학교 계정을 확인하지 못했습니다." }
        val fingerprint = AndroidCounselingJournal.id(normalized)
        val pending = jobs.value.any {
            it.phase.pending && it.server == server && it.student == student &&
                it.counseling?.let(AndroidCounselingJournal::id) == fingerprint
        }
        if (!pending) save(jobs.value + job)
    }

    fun enqueueCancellation(server: String, student: String, target: PortalCounselingSelection) =
        synchronized(AndroidLmsBackground.accountGuard) {
            require(target.record.canCancel) { "신청 상태인 상담만 취소할 수 있습니다." }
            val activeServer = AndroidSessionStore(context).serverUrl
            val job = PortalWriteJob(UUID.randomUUID().toString(), server, student, counselingCancellation = target)
            require(job.canRun(activeServer, AndroidAcademicStore(context).read(activeServer))) {
                "연결된 학교 계정을 확인하지 못했습니다."
            }
            val previous = cancellation(server, student, requireNotNull(target.record.portal_key))
            if (previous == null || previous.phase == PortalWritePhase.Rejected) {
                save(jobs.value.filterNot { it.id == previous?.id } + job)
            }
        }

    fun checkCancellation(server: String, student: String, portalKey: String) = synchronized(AndroidLmsBackground.accountGuard) {
        val previous = cancellation(server, student, portalKey)
        if (previous?.phase == PortalWritePhase.Unconfirmed) {
            save(jobs.value.map { if (it.id == previous.id) it.copy(phase = PortalWritePhase.Dispatched, error = "") else it })
        }
    }

    private fun cancellation(server: String, student: String, portalKey: String) = jobs.value.firstOrNull {
        it.server == server && it.student == student && it.counselingCancellation?.record?.portal_key == portalKey
    }

    private fun enqueueJob(job: PortalWriteJob, previous: PortalWriteJob?, boards: PortalBoardsSnapshot) {
        val uri = job.file?.let { Uri.parse(it.uri) }
        val held = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        if (uri != null && !held) {
            try { resolver.takePersistableUriPermission(uri, READ) }
            catch (_: SecurityException) { error("백그라운드에서 읽을 수 있는 파일을 다시 선택해주세요.") }
        }
        try {
            val keep = jobs.value.filterNot {
                it === previous || (!it.isCounseling && it.server == job.server && it.student == job.student &&
                    !it.matches(job.server, job.student, boards))
            }
            save(keep + job)
        } catch (e: Exception) {
            if (uri != null && !held) runCatching { resolver.releasePersistableUriPermission(uri, READ) }
            throw e
        }
    }

    fun nextPending(): PortalWriteJob? = synchronized(AndroidLmsBackground.accountGuard) {
        val server = AndroidSessionStore(context).serverUrl
        val cached = AndroidAcademicStore(context).read(server)
        jobs.value.firstOrNull { it.phase.pending && it.canRun(server, cached) }
    }

    fun beginDispatch(job: PortalWriteJob): Boolean = synchronized(AndroidLmsBackground.accountGuard) {
        val server = AndroidSessionStore(context).serverUrl
        val cached = AndroidAcademicStore(context).read(server, job.student)
        val current = jobs.value.firstOrNull { it.id == job.id }
        if (current?.phase != PortalWritePhase.Queued || !job.canRun(server, cached)) {
            return@synchronized false
        }
        save(jobs.value.map { if (it.id == job.id) it.copy(phase = PortalWritePhase.Dispatched) else it })
        true
    }

    fun wasDispatched(job: PortalWriteJob) =
        jobs.value.any { it.id == job.id && it.phase == PortalWritePhase.Dispatched }

    fun showStage(job: PortalWriteJob, stage: PortalWriteStage): Boolean = synchronized(AndroidLmsBackground.accountGuard) {
        val current = jobs.value.firstOrNull { it.id == job.id } ?: return@synchronized false
        if (!current.phase.pending || current.stage?.let { it >= stage } == true) return@synchronized false
        mutableJobs.value = jobs.value.map { if (it === current) it.copy(stage = stage) else it }
        true
    }

    fun finish(
        job: PortalWriteJob, phase: PortalWritePhase, error: String = "", beforeWrite: Boolean = false,
    ): Boolean = synchronized(AndroidLmsBackground.accountGuard) {
        val current = jobs.value.firstOrNull { it.id == job.id } ?: return@synchronized false
        if (!current.phase.pending ||
            (current.phase == PortalWritePhase.Dispatched && phase == PortalWritePhase.Rejected && !beforeWrite)) return@synchronized false
        if (current.counseling != null || (phase == PortalWritePhase.Sent && current.draft != null)) {
            save(jobs.value.filterNot { it.id == job.id })
        } else {
            save(jobs.value.map {
                if (it.id == job.id) it.copy(phase = phase, file = null, error = error, stage = null) else it
            })
        }
        true
    }

    fun recordPostId(job: PortalWriteJob, postId: String) = synchronized(AndroidLmsBackground.accountGuard) {
        val current = jobs.value.firstOrNull { it.id == job.id } ?: return@synchronized
        if (current.phase == PortalWritePhase.Dispatched && current.confirmedPostId != postId) {
            save(jobs.value.map { if (it === current) it.copy(confirmedPostId = postId) else it })
        }
    }

    fun recordedPostId(job: PortalWriteJob): String? = jobs.value.firstOrNull { it.id == job.id }?.confirmedPostId

    fun check(server: String, student: String, request: PortalBoardRequest) = synchronized(AndroidLmsBackground.accountGuard) {
        val boards = AndroidAcademicStore(context).read(server, student)?.portal_boards
        val job = jobs.value.firstOrNull { it.matches(server, student, boards) && it.request == request }
        if (job?.phase != PortalWritePhase.Unconfirmed) return@synchronized
        save(jobs.value.map { if (it.id == job.id) it.copy(phase = PortalWritePhase.Dispatched) else it })
    }

    fun signOut(server: String) = synchronized(AndroidLmsBackground.accountGuard) {
        val current = jobs.value
        val kept = current.mapNotNull { job ->
            if (job.server != server) job
            else if (job.counseling != null) null
            else if (job.counselingCancellation != null) job.takeIf {
                it.phase == PortalWritePhase.Dispatched || it.phase == PortalWritePhase.Unconfirmed
            }?.copy(phase = PortalWritePhase.Unconfirmed, stage = null)
            else if (job.phase == PortalWritePhase.Dispatched || job.phase == PortalWritePhase.Unconfirmed)
                job.copy(phase = PortalWritePhase.Unconfirmed, file = null)
            else null
        }
        if (kept != current) save(kept)
    }

    companion object {
        private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
        private const val SCOPE = "portal-report-submission"
        private var instance: PortalWriteQueue? = null

        fun get(context: Context): PortalWriteQueue = synchronized(AndroidLmsBackground.accountGuard) {
            instance ?: PortalWriteQueue(context.applicationContext).also { instance = it }
        }
    }
}
