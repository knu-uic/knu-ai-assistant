package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kr.ac.kongju.knupick.data.RecentNotification
import kr.ac.kongju.knupick.data.hasUnseenBadge
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

@Composable
internal fun RecentNotificationsDialog(
    notifications: List<RecentNotification>, back: () -> Unit, openNotificationSettings: () -> Unit,
    settings: (@Composable () -> Unit)?,
    dismiss: (String) -> Unit, clear: () -> Unit,
    showNewBadge: (RecentNotification) -> Boolean = RecentNotification::hasUnseenBadge,
    open: (RecentNotification) -> Unit,
) {
    val listState = rememberLazyListState()
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Background) {
            if (settings != null) {
                settings()
                return@Surface
            }
            Column {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back, modifier = Modifier.semantics { contentDescription = "최근 알림 닫기" }) {
                        PickIcon(24)
                    }
                    Text("최근 알림", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (notifications.isNotEmpty()) {
                        TextButton(onClick = clear) { Text("모두 지우기") }
                    }
                    IconButton(onClick = openNotificationSettings, modifier = Modifier.semantics {
                        contentDescription = "앱 알림 설정"
                    }) { PickIcon(11, Modifier.size(20.dp)) }
                }
                if (notifications.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Caption("최근 받은 알림이 없습니다.")
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(notifications, key = { it.key }) { notification ->
                            val swipe = rememberSwipeToDismissBoxState()
                            SwipeToDismissBox(
                                state = swipe,
                                modifier = Modifier.animateItem().clip(RoundedCornerShape(12.dp)),
                                enableDismissFromStartToEnd = false,
                                onDismiss = { dismiss(notification.key) },
                                backgroundContent = {
                                    Box(
                                        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer)
                                            .padding(end = 20.dp),
                                        contentAlignment = Alignment.CenterEnd,
                                    ) {
                                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onErrorContainer) {
                                            PickIcon(29, Modifier.size(20.dp))
                                        }
                                    }
                                },
                            ) {
                                NotificationRow(
                                    notification,
                                    showNewBadge = showNewBadge(notification),
                                    dismiss = { dismiss(notification.key) },
                                ) { open(notification) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationRow(
    notification: RecentNotification,
    showNewBadge: Boolean,
    dismiss: () -> Unit,
    open: () -> Unit,
) {
    val local = (Instant.fromEpochMilliseconds(notification.receivedAt) + 9.hours).toString()
    val received = local.substring(5, 10).replace('-', '.') + " " + local.substring(11, 16)
    val unread = !notification.isRead
    Surface(color = if (unread) Soft else MaterialTheme.colorScheme.surface) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open)
                .semantics {
                    stateDescription = if (unread) "읽지 않음" else "읽음"
                    customActions = listOf(CustomAccessibilityAction("알림 지우기") { dismiss(); true })
                }.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = RoundedCornerShape(10.dp), color = if (unread) MaterialTheme.colorScheme.surface else Soft,
                contentColor = Blue) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    val icon = when {
                        notification.lmsInbox -> LmsInboxIcon
                        notification.noticeId != null -> 1
                        else -> 12
                    }
                    PickIcon(icon, Modifier.size(18.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(notification.title, color = Ink, fontSize = 15.sp,
                    fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium)
                Caption(notification.subtitle)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(received, color = Muted, fontSize = 11.sp, maxLines = 1)
                if (showNewBadge) Box(Modifier.size(6.dp).background(MaterialTheme.colorScheme.error, CircleShape))
            }
        }
    }
}
