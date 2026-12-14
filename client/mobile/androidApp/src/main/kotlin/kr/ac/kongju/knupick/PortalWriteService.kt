package kr.ac.kongju.knupick

import android.app.Notification
import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kr.ac.kongju.knupick.data.PortalBoardSendResult
import kr.ac.kongju.knupick.data.PortalWriteStage
import java.lang.ref.WeakReference

internal class PortalWriteService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue by lazy { PortalWriteQueue.get(this) }
    private val portal by lazy { AndroidPortalClient(this) }
    private val notifications by lazy { PortalWriteNotifications(this) }
    private var runner: Job? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (runner?.isActive == true) return START_STICKY
        val first = queue.nextPending()
        val notice = notifications.progress(first, first?.progressStage ?: PortalWriteStage.Queued)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(PortalWriteNotifications.ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(PortalWriteNotifications.ID, notice)
        runner = scope.launch {
            var next = first
            var result: Pair<String, Notification>? = null
            try {
                while (next != null) {
                    val job = next
                    // Keep the previous result available when another job takes the foreground slot.
                    result?.let { (jobId, notification) -> notifications.show(notification, jobId) }
                    result = null
                    notifications.clearResult(job.id)
                    if (job.id != first?.id) notifications.show(notifications.progress(job, requireNotNull(job.progressStage)))
                    val wakeLock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnuPick:reportSubmission")
                    wakeLock.acquire(390_000L)
                    try {
                        val finished = process(job) ?: break
                        result = job.id to finished
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        // Leave a dispatched job eligible for receipt lookup if writing the result failed.
                        break
                    }
                    finally { if (wakeLock.isHeld) wakeLock.release() }
                    next = queue.nextPending()
                }
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                result?.let { (jobId, notification) -> notifications.show(notification, jobId) }
                stopSelfResult(lastStartId)
            }
        }
        return START_STICKY
    }

    private suspend fun process(job: PortalWriteJob): Notification? {
        fun stage(value: PortalWriteStage) {
            if (queue.showStage(job, value)) notifications.show(notifications.progress(job, value))
        }
        if (job.counselingCancellation != null) return processCounselingCancellation(job, ::stage)
        if (job.counseling != null) return processCounseling(job, ::stage)
        val report = job.draft == null
        if (job.phase == PortalWritePhase.Queued) {
            val result = withTimeoutOrNull(300_000L) {
                val dispatch = { queue.beginDispatch(job) }
                if (report) portal.submitPortalReport(job, ::stage, dispatch)
                else portal.sendPortalBoard(job, ::stage, dispatch)
            }
            if (report && result is PortalBoardSendResult.Sent) {
                return finish(job, PortalWritePhase.Sent)
            }
            val rejected = result as? PortalBoardSendResult.Rejected
            if (!queue.wasDispatched(job) || rejected?.beforeWrite == true) {
                val message = rejected?.message
                    ?: "학교 포털 작업을 시작하지 못했습니다. 다시 시도해주세요."
                return finish(job, PortalWritePhase.Rejected, message, beforeWrite = rejected?.beforeWrite == true)
            }
            (result as? PortalBoardSendResult.Sent)?.postId?.let { queue.recordPostId(job, it) }
        }

        // Once dispatched, re-open the school list for verification without repeating the write.
        stage(PortalWriteStage.Confirming)
        val postId = if (report) null else withTimeoutOrNull(85_000L) {
            portal.confirmPortalPost(job, queue.recordedPostId(job), visibleActivity.get())
        }
        val confirmed = if (report) withTimeoutOrNull(85_000L) { portal.confirmPortalReport(job) } == true else postId != null
        return finish(job, if (confirmed) PortalWritePhase.Sent else PortalWritePhase.Unconfirmed)
    }

    private suspend fun processCounseling(job: PortalWriteJob, stage: (PortalWriteStage) -> Unit): Notification? {
        if (job.phase == PortalWritePhase.Queued) {
            val result = try {
                withTimeoutOrNull(300_000L) {
                    portal.submitQueuedCounseling(job, stage) { queue.beginDispatch(job) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!queue.wasDispatched(job)) {
                    val message = (error as? IllegalArgumentException)?.message
                        ?: "학교 포털에서 상담 신청을 시작하지 못했습니다."
                    return finish(job, PortalWritePhase.Rejected, message)
                }
                null
            }
            if (result?.status == "submitted") return finish(job, PortalWritePhase.Sent)
            if (!queue.wasDispatched(job)) {
                if (result?.status == "verification_required") return finish(job, PortalWritePhase.Unconfirmed)
                val message = if (result?.status == "needs_reconnect")
                    "학교 계정을 다시 연결한 뒤 신청해 주세요."
                else "학교 포털에서 상담 신청을 시작하지 못했습니다. 다시 시도해 주세요."
                return finish(job, PortalWritePhase.Rejected, message)
            }
        }

        stage(PortalWriteStage.Confirming)
        val confirmed = try {
            withTimeoutOrNull(85_000L) { portal.confirmQueuedCounseling(job).status == "submitted" } == true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        return finish(job, if (confirmed) PortalWritePhase.Sent else PortalWritePhase.Unconfirmed)
    }

    private suspend fun processCounselingCancellation(job: PortalWriteJob, stage: (PortalWriteStage) -> Unit): Notification? {
        if (job.phase == PortalWritePhase.Queued) {
            val confirmed = try {
                withTimeoutOrNull(120_000L) {
                    portal.runQueuedCounselingCancellation(job, stage) { queue.beginDispatch(job) }
                } == true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!queue.wasDispatched(job)) {
                    val message = error.message ?: "학교 포털에서 취소할 상담을 확인하지 못했습니다."
                    return finish(job, PortalWritePhase.Rejected, message)
                }
                false
            }
            if (confirmed) return finish(job, PortalWritePhase.Sent)
            if (!queue.wasDispatched(job)) {
                return finish(job, PortalWritePhase.Rejected, "학교 포털에서 취소할 상담을 확인하지 못했습니다.")
            }
        }

        stage(PortalWriteStage.Confirming)
        val confirmed = try {
            withTimeoutOrNull(85_000L) { portal.runQueuedCounselingCancellation(job, stage) } == true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        return finish(job, if (confirmed) PortalWritePhase.Sent else PortalWritePhase.Unconfirmed)
    }

    private fun finish(job: PortalWriteJob, phase: PortalWritePhase, error: String = "", beforeWrite: Boolean = false): Notification? =
        if (queue.finish(job, phase, error, beforeWrite)) notifications.result(job, phase, error) else null

    override fun onTimeout(startId: Int, fgsType: Int) {
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private var visibleActivity = WeakReference<Activity>(null)

        fun attachViewer(activity: Activity) { visibleActivity = WeakReference(activity) }

        fun detachViewer(activity: Activity) {
            if (visibleActivity.get() === activity) visibleActivity.clear()
        }

        fun resume(context: Context) {
            if (PortalWriteQueue.get(context).nextPending() != null) {
                context.startForegroundService(Intent(context, PortalWriteService::class.java))
            } else {
                PortalWriteNotifications(context).clearProgress()
            }
        }
    }
}
