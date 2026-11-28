package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.SchoolPortalConnection

internal fun schoolSyncing(state: AppState) = state.profile?.portal_syncing == true ||
    state.manualAcademicSyncStage != null || state.academicSectionStages.isNotEmpty()
internal fun schoolSyncVisible(state: AppState) = schoolSyncing(state) || state.academicSyncIssue != null ||
    state.profile?.portal_sync_error != null || state.profile?.lms_sync_error != null

internal val LocalOpenSchoolReconnect = staticCompositionLocalOf<(() -> Unit)?> { null }
internal val LocalSchoolPortalConnection = compositionLocalOf<SchoolPortalConnection?> { null }

private val ConnectedLed = Color(0xFF22C55E)
private val WaitingLed = Color(0xFFF59E0B)
private val DisconnectedLed = Color(0xFFEF4444)

@Composable
internal fun SchoolSyncIndicator(
    state: AppState, showLed: Boolean = true, modifier: Modifier = Modifier, refreshStage: String? = null,
    schoolSyncKind: String? = null,
) {
    val activeStage = state.manualAcademicSyncStage.takeIf {
        schoolSyncKind == null || state.manualAcademicSyncKind == schoolSyncKind || state.manualAcademicSyncKind == "all"
    }
    val sectionStage = if (schoolSyncKind == null) state.academicSectionStages.values.firstOrNull()
        else state.academicSectionStages[schoolSyncKind]
    val syncing = refreshStage != null || activeStage != null || sectionStage != null || state.profile?.portal_syncing == true
    val waiting = schoolSyncKind != null && schoolSyncKind in state.queuedSchoolSyncKinds
    val issues = listOfNotNull(
        state.academicSyncIssue,
        state.profile?.portal_sync_error?.let { "포털: $it" },
        state.profile?.lms_sync_error?.let { "LMS: $it" },
        state.backgroundLmsIssue?.takeIf { state.backgroundSchoolSyncFailed },
    )
    val hasError = issues.isNotEmpty()
    val syncFailed = state.schoolSyncFailed && state.academicSyncIssue != null
    if (!showLed && !syncing && !waiting && !syncFailed) return
    val openReconnect = LocalOpenSchoolReconnect.current

    val stage = if (waiting) "갱신 대기 중…" else if (syncing) {
        refreshStage ?: activeStage ?: sectionStage ?: state.profile?.sync_stage?.takeIf { it.isNotBlank() } ?: "동기화 중…"
    } else if (hasError) "동기화 실패" else "동기화 완료"
    val schoolConnected = state.profile?.portal_linked == true &&
        !state.schoolSyncFailed && !state.backgroundSchoolSyncFailed &&
        state.profile.portal_sync_error == null && state.profile.lms_sync_error == null
    val portalConnection = LocalSchoolPortalConnection.current
    val (schoolLabel, schoolColor) = when (portalConnection) {
        SchoolPortalConnection.Waiting -> "통합정보시스템 연결 대기 중" to WaitingLed
        SchoolPortalConnection.Connecting -> "통합정보시스템 연결 중…" to WaitingLed
        SchoolPortalConnection.Connected -> "통합정보시스템 연결됨" to ConnectedLed
        SchoolPortalConnection.ReconnectRequired -> "통합정보시스템 다시 연결 필요" to DisconnectedLed
        SchoolPortalConnection.Failed -> "통합정보시스템 연결 실패" to DisconnectedLed
        null -> if (schoolConnected) "학교 포털·LMS 연결됨" to ConnectedLed
            else "학교 포털·LMS 연결 확인 필요" to DisconnectedLed
    }
    val lmsLinked = state.profile?.lms_linked == true &&
        !state.backgroundSchoolSyncFailed && state.profile.lms_sync_error == null
    val lmsLabel = if (lmsLinked) "LMS 계정 연동됨" else "LMS 계정 연동 확인 필요"
    val serverLabel = if (state.knuServerConnected) "KNU 서버 연결됨" else "KNU 서버 연결 대기 중"
    val connectionColor = when {
        schoolColor != ConnectedLed -> schoolColor
        portalConnection != null && !lmsLinked -> DisconnectedLed
        state.knuServerConnected -> ConnectedLed
        else -> WaitingLed
    }

    var expanded by remember(state.profile?.student_id) { mutableStateOf(false) }

    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "동기화 상태 확인") { expanded = !expanded }
                .semantics {
                    contentDescription = if (showLed) "서버 연결 상태" else "동기화 상태"
                    stateDescription = if (showLed) listOfNotNull(schoolLabel, lmsLabel.takeIf { portalConnection != null },
                        serverLabel).joinToString(" · ") else stage
                },
            contentAlignment = Alignment.Center
        ) {
            if (showLed) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(connectionColor.copy(alpha = 0.2f)))
                Box(Modifier.size(8.dp).clip(CircleShape).background(connectionColor))
            }
            if (waiting) {
                CompositionLocalProvider(LocalContentColor provides Muted) { PickIcon(7, Modifier.size(16.dp)) }
            } else if (syncing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(if (showLed) 20.dp else 14.dp),
                    strokeWidth = 2.dp,
                    color = Blue
                )
            } else if (!showLed && syncFailed) {
                Text("!", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(Color.White, RoundedCornerShape(12.dp))
        ) {
            Column(
                modifier = Modifier
                    .background(Color.White)
                    .widthIn(min = 200.dp, max = 280.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = when {
                        showLed -> "서버 연결 상태"
                        waiting -> "갱신 대기 중"
                        syncing -> "동기화 진행 중"
                        else -> "동기화 실패"
                    },
                    color = Ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                if (showLed) {
                    ConnectionStatusRow(schoolLabel, schoolColor)
                    if (portalConnection != null) ConnectionStatusRow(lmsLabel, if (lmsLinked) ConnectedLed else DisconnectedLed)
                    ConnectionStatusRow(serverLabel, if (state.knuServerConnected) ConnectedLed else WaitingLed)
                }
                if (syncing && !waiting) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp, color = Blue)
                        Text(stage, color = Muted, fontSize = 12.sp)
                    }
                }
                issues.forEach { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                if (!syncing && state.schoolReconnectKind != null && openReconnect != null) {
                    TextButton(onClick = { expanded = false; openReconnect() }) { Text("학교 계정 다시 연결") }
                }
            }
        }
    }
}

@Composable private fun ConnectionStatusRow(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(label, color = Muted, fontSize = 12.sp)
    }
}

@Composable
internal fun SchoolSyncLed(state: AppState, modifier: Modifier = Modifier) =
    SchoolSyncIndicator(state, showLed = true, modifier = modifier)
