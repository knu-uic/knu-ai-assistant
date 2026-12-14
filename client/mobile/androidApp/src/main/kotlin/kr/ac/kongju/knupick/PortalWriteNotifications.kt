package kr.ac.kongju.knupick

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalPostOperation
import kr.ac.kongju.knupick.data.PortalWriteStage

internal class PortalWriteNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val openApp = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "학교 포털 작업", NotificationManager.IMPORTANCE_LOW))
    }

    fun progress(job: PortalWriteJob?, stage: PortalWriteStage): Notification {
        val message = when (stage) {
            PortalWriteStage.Queued -> "작업 대기 중"
            PortalWriteStage.FindingTarget -> when {
                job?.counselingCancellation != null -> "취소할 상담 확인 중"
                job?.counseling != null -> "상담 교수와 신청 정보 확인 중"
                else -> "과목·분반 및 작업 대상 확인 중"
            }
            PortalWriteStage.Sending -> when {
                job?.counselingCancellation != null -> "학교 포털에 상담 취소 전송 중"
                job?.counseling != null -> "학교 포털에 상담 신청 전송 중"
                job?.draft?.operation in setOf(PortalPostOperation.Delete, PortalPostOperation.RemoveAttachment) -> "학교 포털에 삭제 요청 중"
                job?.file != null -> "학교 포털에 파일 업로드 중"
                else -> "학교 포털에 글 전송 중"
            }
            PortalWriteStage.Confirming -> "학교 포털에서 결과 확인 중"
            else -> job?.let { stage.label(it.request.action) }.orEmpty()
        }
        return builder("${job?.actionLabel() ?: "학교 포털 작업"} 중", message)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setProgress(PortalWriteStage.entries.size, stage.ordinal, false)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    fun result(job: PortalWriteJob, phase: PortalWritePhase, error: String): Notification {
        val (status, message) = when (phase) {
            PortalWritePhase.Sent -> when {
                job.counselingCancellation != null -> "완료" to "학교 포털에서 상담 취소를 확인했습니다."
                job.counseling != null -> "접수 완료" to "학교 포털에서 상담 신청 접수를 확인했습니다."
                else -> "완료" to "학교 포털에서 완료를 확인했습니다."
            }
            PortalWritePhase.Rejected -> "실패" to error
            PortalWritePhase.Unconfirmed -> "확인 필요" to when {
                job.counselingCancellation != null -> "상담 내용에서 취소 여부를 다시 확인할 수 있습니다."
                job.counseling != null -> "앱의 상담 조회에서 접수 여부를 확인해 주세요."
                else -> "앱에서 상태 확인을 눌러 학교 포털 기록을 다시 조회할 수 있습니다."
            }
            PortalWritePhase.Queued, PortalWritePhase.Dispatched -> error("작업이 아직 진행 중입니다.")
        }
        return builder("${job.actionLabel()} $status", message)
            .setAutoCancel(true)
            .build()
    }

    fun show(notification: Notification, jobId: String? = null) {
        try { manager.notify(jobId, ID, notification) }
        catch (_: SecurityException) { /* The portal work can continue without notification permission. */ }
    }

    fun clearResult(jobId: String) { manager.cancel(jobId, ID) }
    fun clearProgress() { manager.cancel(ID) }

    private fun builder(title: String, message: String) = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_lms_notification)
        .setContentTitle(title)
        .setContentText(message)
        .setContentIntent(openApp)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setOnlyAlertOnce(true)

    private fun PortalWriteJob.actionLabel(): String {
        if (counselingCancellation != null) return "상담 취소"
        if (counseling != null) return "상담 신청"
        val post = draft ?: return "리포트 제출"
        val subject = if (post.request.action == PortalBoardAction.Question) "질의사항" else "게시물"
        return when (post.operation) {
            PortalPostOperation.Delete -> "$subject 삭제"
            PortalPostOperation.RemoveAttachment -> "첨부파일 삭제"
            PortalPostOperation.Save -> if (post.request.itemId == null) "$subject 등록" else "$subject 수정"
        }
    }

    companion object {
        const val ID = 2
        private const val CHANNEL = "portal_report_submission"
    }
}
