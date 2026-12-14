package kr.ac.kongju.knupick.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kr.ac.kongju.knupick.data.LmsArchivePreview
import kr.ac.kongju.knupick.data.LMS_INBOX_OFFLINE_LIMIT
import kr.ac.kongju.knupick.data.LMS_INBOX_PAGE_SIZE
import kr.ac.kongju.knupick.data.LmsInboxAttachment
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.LmsInboxEntry
import kr.ac.kongju.knupick.data.LmsInboxCache
import kr.ac.kongju.knupick.data.LmsInboxConversation
import kr.ac.kongju.knupick.data.LmsInboxConversationMissing
import kr.ac.kongju.knupick.data.LmsInboxHead
import kr.ac.kongju.knupick.data.LmsInboxMessage
import kr.ac.kongju.knupick.data.LmsInboxPage
import kr.ac.kongju.knupick.data.LmsInboxRecipient
import kr.ac.kongju.knupick.data.formatInboxAuthorName
import kr.ac.kongju.knupick.data.formatInboxDateDivider
import kr.ac.kongju.knupick.data.formatInboxFullDateTime
import kr.ac.kongju.knupick.data.formatInboxMessageTime
import kr.ac.kongju.knupick.data.LmsInboxDraft
import kr.ac.kongju.knupick.data.defaultReplyRecipients
import kr.ac.kongju.knupick.data.lmsInboxPreviewText
import kr.ac.kongju.knupick.data.lmsInboxSubject
import kr.ac.kongju.knupick.data.lmsInboxTimeline
import kr.ac.kongju.knupick.data.lmsInboxTimelineDates
import kr.ac.kongju.knupick.data.lmsInboxTitle
import kr.ac.kongju.knupick.data.lmsRecipientTag
import kr.ac.kongju.knupick.data.mergeLmsInboxEntries
import kr.ac.kongju.knupick.data.userMessage
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.withReadMessage

@Composable
internal fun LmsInboxScreen(
    state: AppState, controller: AppController, allowBack: Boolean, modifier: Modifier,
    chooseFile: (suspend () -> PortalReportFile?)?,
) {
    key(state.profile?.student_id, controller.serverUrl) {
        val selected = state.requestedLmsConversation
        val currentConversation by rememberUpdatedState(selected)
        val screenVisible = remember { mutableStateOf(true) }
        DisposableEffect(Unit) {
            screenVisible.value = true
            onDispose { screenVisible.value = false }
        }
        var entries by remember { mutableStateOf<List<LmsInboxEntry>>(emptyList()) }
        var cachedInbox by remember { mutableStateOf(LmsInboxCache()) }
        var visibleLimit by rememberSaveable { mutableIntStateOf(LMS_INBOX_PAGE_SIZE) }
        var prefetchCount by remember { mutableIntStateOf(0) }
        var prefetchAllowed by remember { mutableStateOf(false) }
        var openedList by remember { mutableStateOf(false) }
        var unpersistedDeletions by remember { mutableStateOf(emptySet<Long>()) }
        var conversation by remember(selected) { mutableStateOf<LmsInboxConversation?>(null) }
        var nextPage by remember { mutableStateOf<String?>(null) }
        var inboxComplete by remember { mutableStateOf(false) }
        var cursor by remember(selected) { mutableStateOf<String?>(null) }
        var reload by remember { mutableIntStateOf(0) }
        var handledReload by remember { mutableIntStateOf(0) }
        var lastRefreshRevision by remember(selected) { mutableIntStateOf(state.lmsInboxRefreshRevision) }
        var appliedCacheRevision by remember { mutableIntStateOf(state.lmsInboxCacheRevision) }
        var busy by remember { mutableStateOf(true) }
        var issue by remember(selected) { mutableStateOf<String?>(null) }
        val inboxListState = rememberLazyListState()
        val listState = if (selected == null) inboxListState else key(selected) { rememberLazyListState() }
        var jumpToLatestOnLoad by remember(selected) { mutableStateOf(false) }
        var hasNewMessages by remember(selected) { mutableStateOf(false) }
        var checkedHead by remember(selected) { mutableStateOf<LmsInboxHead?>(null) }
        val latestHead = state.lmsInboxConversationHead?.takeIf { it.first == selected }?.second
        val schoolHasNewMessages = remember(latestHead, conversation) {
            conversation?.let { latestHead?.isNewerThan(it) } == true
        }
        val availableEntries = remember(entries, cachedInbox.entries, unpersistedDeletions, inboxComplete) {
            val rows = if (inboxComplete || entries.size >= LMS_INBOX_OFFLINE_LIMIT) entries
                else mergeLmsInboxEntries(cachedInbox.entries, entries)
            rows.filterNot { it.id in unpersistedDeletions }
        }
        val visibleEntries = availableEntries.take(visibleLimit)
        val selectedEntry = availableEntries.firstOrNull { it.id == selected }
        val subject = conversation?.subject ?: selectedEntry?.subject
        val courseId = conversation?.courseId ?: selectedEntry?.courseId
        val courseName = conversation?.contextName ?: selectedEntry?.contextName
        val defaultRecipients = remember(conversation) { conversation?.defaultReplyRecipients().orEmpty() }
        var chosenRecipients by remember(selected) { mutableStateOf<List<LmsInboxRecipient>?>(null) }
        val replyRecipients = chosenRecipients ?: defaultRecipients
        val replyParticipants = conversation?.replyRecipients.orEmpty()
        val timeline = remember(conversation) { lmsInboxTimeline(conversation?.messages.orEmpty()) }
        val timelineDates = remember(timeline) { lmsInboxTimelineDates(timeline) }
        var compose by remember(selected) { mutableStateOf(false) }
        var deletionTarget by remember(selected) { mutableStateOf<LmsInboxEntry?>(null) }
        var deleting by remember { mutableStateOf(false) }
        var deletionError by remember { mutableStateOf<String?>(null) }
        var showingRecipients by remember(selected) { mutableStateOf(false) }
        var handlingAttachment by remember(selected) { mutableStateOf(false) }
        var downloadConfirmation by remember(selected) { mutableStateOf<LmsInboxAttachment?>(null) }
        var recipientDetails by remember(selected) { mutableStateOf<LmsInboxMessage?>(null) }
        var archivePreview by remember(selected) { mutableStateOf<Pair<String, LmsArchivePreview>?>(null) }
        var attachmentIssue by remember(selected) { mutableStateOf<String?>(null) }
        val scope = key(selected) { rememberCoroutineScope() }

        fun displayConversation(value: LmsInboxConversation) {
            if (jumpToLatestOnLoad || (!listState.canScrollBackward && !listState.isScrollInProgress)) {
                listState.requestScrollToItem(0)
                hasNewMessages = false
            } else if (!hasNewMessages) {
                conversation?.let { previous ->
                    val known = previous.messages.mapTo(mutableSetOf()) { it.id }
                    hasNewMessages = value.messages.any { it.id !in known && !it.isFromMe && !it.isSystemMessage }
                }
            }
            conversation = value
            jumpToLatestOnLoad = false
        }

        fun handleAttachment(action: suspend () -> Unit) {
            if (handlingAttachment) return
            handlingAttachment = true
            attachmentIssue = null
            scope.launch {
                try { action() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { attachmentIssue = e.userMessage() }
                finally { handlingAttachment = false }
            }
        }

        fun openFile(file: LmsInboxAttachment) = handleAttachment {
            controller.openLmsAttachment(file)?.let { archivePreview = file.name to it }
        }

        downloadConfirmation?.let { file ->
            LmsAttachmentDownloadDialog(file, close = { downloadConfirmation = null }) {
                downloadConfirmation = null
                handleAttachment { controller.downloadLmsAttachment(file) }
            }
        }
        archivePreview?.let { (name, preview) ->
            LmsArchivePreviewDialog(name, preview) { archivePreview = null }
        }
        if (showingRecipients) {
            InboxRecipientPicker(
                courseId, courseName, replyRecipients, controller::loadLmsCourseRecipients,
                close = { showingRecipients = false },
                applySelection = { recipients ->
                    chosenRecipients = recipients
                    showingRecipients = false
                },
                participants = (defaultRecipients + replyParticipants).distinctBy { it.id },
                requireSelection = true,
            )
        }
        recipientDetails?.let { message ->
            AlertDialog(
                onDismissRequest = { recipientDetails = null },
                title = { Text("쪽지 참여 기록") },
                text = {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        item {
                            Text("학교 LMS가 제공한 목록이에요. 회신할 때 추가된 사람도 포함될 수 있어요.",
                                Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        val recipients = message.recipients.orEmpty()
                        if (recipients.isEmpty()) item("unknown") {
                            Text("참여 기록 확인 불가", Modifier.padding(vertical = 6.dp))
                        }
                        items(recipients, key = { it.id }) { recipient ->
                            Text(recipient.name, Modifier.padding(vertical = 6.dp))
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { recipientDetails = null }) { Text("닫기") } },
            )
        }

        fun refresh(page: String? = null) {
            cursor = page
            prefetchCount = 0
            reload++
        }

        fun displayInbox(page: LmsInboxPage) {
            entries = page.entries.filterNot { it.id in unpersistedDeletions }
            nextPage = page.nextPage
            inboxComplete = page.nextPage == null && page.refreshIssue == null
            issue = page.refreshIssue
            prefetchAllowed = true
        }

        fun displaySavedInbox(snapshot: LmsInboxCache) {
            cachedInbox = snapshot
            if (inboxComplete || entries.isNotEmpty()) {
                entries = mergeLmsInboxEntries(snapshot.entries, entries)
            }
        }

        val atLatest = !listState.canScrollBackward && !listState.isScrollInProgress
        LaunchedEffect(atLatest) {
            if (atLatest) hasNewMessages = false
        }
        LaunchedEffect(latestHead, schoolHasNewMessages, atLatest, busy) {
            if (schoolHasNewMessages && atLatest && !busy && latestHead != checkedHead) {
                checkedHead = latestHead
                refresh()
            }
        }

        deletionTarget?.let { entry ->
            fun closeDeletion() {
                deletionTarget = null
                deletionError = null
            }
            AlertDialog(
                onDismissRequest = { if (!deleting) closeDeletion() },
                title = { Text("내 쪽지함에서 삭제할까요?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(lmsInboxTitle(entry.subject, entry.contextName), style = MaterialTheme.typography.titleSmall)
                        Text("내 계정에서만 삭제돼요. 상대방 쪽지함에는 대화가 그대로 남아요.")
                        deletionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                },
                dismissButton = { TextButton(onClick = ::closeDeletion, enabled = !deleting) { Text("취소") } },
                confirmButton = {
                    Button(
                        enabled = !deleting,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError),
                        onClick = {
                            if (deleting) return@Button
                            deleting = true
                            deletionError = null
                            scope.launch {
                                try {
                                    if (!controller.deleteLmsConversation(entry.id)) unpersistedDeletions += entry.id
                                    entries = entries.filterNot { it.id == entry.id }
                                    closeDeletion()
                                    refresh()
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { deletionError = e.userMessage() }
                                finally { deleting = false }
                            }
                        },
                    ) { Text(if (deleting) "삭제 중…" else "삭제") }
                },
            )
        }

        LaunchedEffect(selected, reload, state.lmsInboxRefreshRevision) {
            val forced = handledReload != reload
            handledReload = reload
            val refreshedConnection = lastRefreshRevision != state.lmsInboxRefreshRevision
            if (refreshedConnection) {
                lastRefreshRevision = state.lmsInboxRefreshRevision
                if (!forced) cursor = null
            }
            busy = true
            issue = null
            try {
                if (selected != null) {
                    prefetchAllowed = false
                    val saved = controller.cachedLmsConversation(selected)
                    if (conversation == null) conversation = saved?.value
                    displayConversation(controller.loadLmsConversation(selected))
                } else {
                    val requestedPage = cursor
                    val openingList = !openedList
                    openedList = true
                    if (requestedPage == null) {
                        displaySavedInbox(controller.cachedLmsInbox())
                    }
                    val page = if (requestedPage != null) controller.loadLmsInbox(requestedPage, entries)
                        else if (openingList || forced || refreshedConnection) controller.loadLmsInbox(null)
                        else controller.loadLmsInboxAfterDetail() ?: return@LaunchedEffect
                    if (requestedPage == null) prefetchCount = 0
                    cachedInbox = controller.cachedLmsInbox()
                    displayInbox(page)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: LmsInboxConversationMissing) {
                conversation = null
                entries = entries.filterNot { it.id == selected }
                issue = e.message
            } catch (e: Exception) { issue = e.userMessage() }
            finally { busy = false }
        }

        LaunchedEffect(selected, busy, state.lmsInboxCacheRevision) {
            if (selected != null || busy || appliedCacheRevision == state.lmsInboxCacheRevision) return@LaunchedEffect
            val cached = try { controller.cachedLmsInbox() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            cached?.let(::displaySavedInbox)
            appliedCacheRevision = state.lmsInboxCacheRevision
        }

        LaunchedEffect(state.lmsInboxReadPreview) {
            val (id, message) = state.lmsInboxReadPreview ?: return@LaunchedEffect
            entries.firstOrNull { it.id == id }?.let { row ->
                entries = mergeLmsInboxEntries(listOf(row.withReadMessage(message)), entries)
            }
        }

        LaunchedEffect(selected, busy, nextPage, visibleLimit, prefetchAllowed) {
            val continuation = nextPage ?: return@LaunchedEffect
            val target = maxOf(visibleLimit, LMS_INBOX_OFFLINE_LIMIT)
            if (selected != null || busy || !prefetchAllowed || entries.size >= target || prefetchCount >= 3) return@LaunchedEffect
            delay(300)
            prefetchCount++
            try {
                val page = controller.loadLmsInbox(continuation, entries)
                if (!busy && nextPage == continuation) {
                    cachedInbox = controller.cachedLmsInbox()
                    displayInbox(page)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }

        if (compose) {
            LmsMessageComposer(
                state.courses, controller, chooseFile,
                close = { compose = false }, sent = { sentIds ->
                    compose = false
                    controller.openLmsInbox(sentIds.singleOrNull())
                },
            )
        }
        NavigationBackHandler(state = rememberNavigationEventState(NavigationEventInfo.None),
            isBackEnabled = allowBack && selected != null && !showingRecipients,
            onBackCompleted = { controller.openLmsInbox() })
        Column(modifier.fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                RefreshablePage(
                    refreshKey = selected,
                    enabled = state.canRefreshSchoolData(),
                    refreshing = state.inboxPullRefreshBusy(selected),
                    pullFromStaticContent = true,
                    loadingEmptyContent = busy && if (selected == null) visibleEntries.isEmpty() else conversation == null,
                    loadingLabel = "쪽지 가져오는 중…",
                    onRefresh = {
                        fun showingTarget() = screenVisible.value && currentConversation == selected
                        controller.requestPullRefresh(
                            "inbox" to selected,
                            refreshing = { it.inboxPullRefreshBusy(selected) },
                        ) {
                            if (showingTarget()) {
                                cursor = null
                                issue = null
                                busy = true
                            }
                            try {
                                if (selected == null) {
                                    val page = controller.loadLmsInbox(null)
                                    if (showingTarget()) {
                                        cachedInbox = controller.cachedLmsInbox()
                                        displayInbox(page)
                                        prefetchCount = 0
                                    }
                                } else {
                                    val page = controller.loadLmsConversation(selected)
                                    if (showingTarget()) displayConversation(page)
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (e: LmsInboxConversationMissing) {
                                if (showingTarget()) {
                                    conversation = null
                                    entries = entries.filterNot { it.id == selected }
                                    issue = e.message
                                }
                            } catch (e: Exception) {
                                if (showingTarget()) issue = e.userMessage()
                            } finally {
                                if (showingTarget()) busy = false
                            }
                        }
                    },
                    header = {
                        if (selected != null) {
                            Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, end = 16.dp, bottom = 8.dp)) {
                                if (subject != null) Text(
                                    lmsInboxTitle(subject, courseName),
                                    modifier = Modifier.padding(start = 4.dp),
                                    style = MaterialTheme.typography.titleLarge,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            attachmentIssue?.let {
                                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error)
                            }
                            HorizontalDivider()
                        }
                    },
                ) {
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f),
                        state = listState,
                        reverseLayout = selected != null,
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            top = 8.dp,
                            end = 16.dp,
                            bottom = if (selected == null) 88.dp else 8.dp,
                        ),
                        verticalArrangement = if (selected != null && timeline.isNotEmpty()) {
                            Arrangement.spacedBy(8.dp, Alignment.Bottom)
                        } else Arrangement.spacedBy(8.dp),
                    ) {
                        fun LazyListScope.addInboxError() {
                            issue?.let { error ->
                                item("inbox-error") {
                                    Text(error, color = MaterialTheme.colorScheme.error)
                                    TextButton(onClick = { refresh(cursor?.let { nextPage ?: it }) }) { Text("다시 시도") }
                                }
                            }
                        }
                        if (selected == null) {
                            addInboxError()
                            if (unpersistedDeletions.isNotEmpty()) {
                                item("inbox-deletion-cache-error") {
                                    Text("학교 LMS에서는 삭제됐지만 기기에 결과를 저장하지 못했어요.",
                                        color = MaterialTheme.colorScheme.error)
                                }
                            }
                            items(visibleEntries, key = { it.id }) { entry ->
                                val unread = entry.unread
                                val preview = lmsInboxPreviewText(entry)
                                Column(Modifier.fillMaxWidth().combinedClickable(
                                    onClick = { controller.openLmsInbox(entry.id) },
                                    onLongClick = { deletionTarget = entry },
                                    onLongClickLabel = "대화 삭제",
                                ).padding(vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(lmsInboxSubject(entry.subject), Modifier.weight(1f),
                                            style = MaterialTheme.typography.titleMedium, maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium)
                                        if (unread) {
                                            val count = entry.unreadCount
                                            if (count != null) Badge(
                                                containerColor = MaterialTheme.colorScheme.primary,
                                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.semantics { contentDescription = "읽지 않은 쪽지 ${count}개" },
                                            ) {
                                                Text(if (count > 99) "99+" else count.toString(), Modifier.clearAndSetSemantics {})
                                            } else {
                                                Text("안 읽음", style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary)
                                            }
                                        }
                                    }
                                    if (preview.isNotBlank()) {
                                        Text(preview,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                    InboxByline(entry.contextName.orEmpty().trim(), entry.sentAt)
                                }
                                HorizontalDivider()
                            }
                            val hasLocalMore = visibleEntries.size < availableEntries.size
                            val hasSchoolMore = nextPage != null || !inboxComplete && cachedInbox.hasMore != false
                            if (hasLocalMore || hasSchoolMore && (visibleEntries.isNotEmpty() || nextPage != null)) {
                                item("more-inbox") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        TextButton(enabled = hasLocalMore || !busy, onClick = {
                                            visibleLimit = visibleEntries.size + LMS_INBOX_PAGE_SIZE
                                            if (!hasLocalMore || availableEntries.size < visibleLimit && hasSchoolMore && !busy) {
                                                refresh(nextPage)
                                            }
                                        }) { Text("더 보기") }
                                    }
                                }
                            }
                            if (visibleEntries.isEmpty() && nextPage == null && !busy && issue == null) {
                                item("empty-inbox") { Text("표시할 쪽지가 없어요.") }
                            }
                        } else {
                            itemsIndexed(timeline.asReversed(), key = { _, message -> message.id }) { index, message ->
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    timelineDates[timeline.lastIndex - index]?.let { date -> InboxDateDivider(date) }
                                    InboxMessageBubble(
                                        message, !handlingAttachment, ::openFile,
                                        showRecipients = { recipientDetails = it },
                                        confirmDownload = { downloadConfirmation = it },
                                    )
                                }
                            }
                            if (timeline.isEmpty() && conversation != null && !busy) item("empty-conversation") {
                                Text("표시할 쪽지가 없어요.")
                            }
                            addInboxError()
                        }
                    }
                }
                if (selected == null) {
                    var showComposeButton by remember { mutableStateOf(!listState.isScrollInProgress) }
                    LaunchedEffect(listState.isScrollInProgress) {
                        if (listState.isScrollInProgress) {
                            showComposeButton = false
                        } else {
                            delay(150L)
                            showComposeButton = true
                        }
                    }
                    InboxComposeFab(showComposeButton, Modifier.align(Alignment.BottomEnd)) {
                        compose = true
                    }
                } else {
                    ScrollToLatestButton(
                        list = listState,
                        label = "최신 쪽지로 이동",
                        newContent = hasNewMessages || schoolHasNewMessages,
                        newContentLabel = "새 쪽지 있음",
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp),
                        onJump = {
                            if (schoolHasNewMessages) {
                                jumpToLatestOnLoad = true
                                if (!busy) {
                                    checkedHead = latestHead
                                    refresh()
                                }
                            }
                        },
                    )
                }
            }
            if (selected != null) key(selected) {
                InboxChatComposer(
                    replyRecipients, chooseFile,
                    chooseRecipients = { showingRecipients = true }.takeIf { conversation != null },
                ) { body, files ->
                    val sentIds = controller.sendLmsMessage(LmsInboxDraft(selected, courseId, replyRecipients, "", body, files))
                    if (sentIds == listOf(selected)) {
                        jumpToLatestOnLoad = true
                        refresh()
                    } else {
                        controller.openLmsInbox(sentIds.singleOrNull())
                    }
                }
            }
        }
    }
}

@Composable
private fun InboxComposeFab(visible: Boolean, modifier: Modifier, onClick: () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.78f),
        exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.78f),
    ) {
        FloatingActionButton(
            onClick = onClick,
            modifier = Modifier
                .padding(end = 16.dp, bottom = 16.dp)
                .semantics { contentDescription = "새 쪽지" },
            shape = CircleShape,
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 4.dp, pressedElevation = 6.dp),
        ) {
            PickIcon(8, Modifier.size(24.dp))
        }
    }
}

@Composable
private fun InboxMessageBubble(
    message: LmsInboxMessage, attachmentActionsEnabled: Boolean,
    open: (LmsInboxAttachment) -> Unit,
    showRecipients: (LmsInboxMessage) -> Unit,
    confirmDownload: (LmsInboxAttachment) -> Unit,
) {
    val outgoing = message.isFromMe
    val hasContent = message.body.isNotBlank() || message.attachments.isNotEmpty() || message.forwardedMessages.isNotEmpty()
    val time = formatInboxMessageTime(message.sentAt)
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = if (outgoing) Alignment.TopEnd else Alignment.TopStart) {
        val messageWidth = maxWidth * 0.78f
        Column(
            horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val showHeader: @Composable (Modifier) -> Unit = { headerModifier ->
                Box(headerModifier.widthIn(max = messageWidth)) {
                    InboxMessageHeader(message, showRecipients)
                }
            }
            if (hasContent) showHeader(Modifier)
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (outgoing && time != null) InboxMessageTime(time)
                if (hasContent) Surface(
                    modifier = Modifier.weight(1f, fill = false).widthIn(max = messageWidth),
                    shape = RoundedCornerShape(
                        topStart = if (outgoing) 16.dp else 4.dp,
                        topEnd = if (outgoing) 4.dp else 16.dp,
                        bottomEnd = 16.dp,
                        bottomStart = 16.dp,
                    ),
                    color = if (outgoing) colors.primaryContainer else colors.surfaceVariant,
                    contentColor = if (outgoing) colors.onPrimaryContainer else colors.onSurfaceVariant,
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                        InboxMessageContent(message, attachmentActionsEnabled, open, confirmDownload)
                    }
                } else showHeader(Modifier.weight(1f, fill = false))
                if (!outgoing && time != null) InboxMessageTime(time)
            }
        }
    }
}

@Composable
private fun InboxMessageTime(time: String) {
    Text(
        time,
        modifier = Modifier.padding(bottom = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        softWrap = false,
        maxLines = 1,
    )
}

@Composable
private fun InboxMessageContent(
    message: LmsInboxMessage,
    attachmentActionsEnabled: Boolean,
    open: (LmsInboxAttachment) -> Unit,
    confirmDownload: (LmsInboxAttachment) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (message.body.isNotBlank()) SelectionContainer {
            Text(message.body, style = MaterialTheme.typography.bodyMedium)
        }
        if (message.attachments.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (attachment in message.attachments.distinctBy { it.canvasId ?: it }) {
                    LmsAttachmentRow(attachment, attachmentActionsEnabled,
                        open = { open(attachment) }, download = { confirmDownload(attachment) })
                }
            }
        }
        for (original in message.forwardedMessages) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("전달된 쪽지 · ${original.author}", style = MaterialTheme.typography.labelMedium)
                    InboxMessageContent(original, attachmentActionsEnabled, open, confirmDownload)
                }
            }
        }
    }
}

@Composable
private fun InboxDateDivider(date: LocalDate) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outline)
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .75f),
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Text(
                formatInboxDateDivider(date),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
        }
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun InboxMessageHeader(
    message: LmsInboxMessage, showRecipients: (LmsInboxMessage) -> Unit,
) {
    val name = if (message.isFromMe) "나" else formatInboxAuthorName(message.author) ?: message.author
    val recipients = message.recipients
    val tag = lmsRecipientTag(recipients)
    val onlyMe = recipients?.singleOrNull()?.isSelf == true
    val canInspect = !recipients.isNullOrEmpty()
    val pillBackground = if (onlyMe) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.09f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.08f)
    }
    val pillContent = if (onlyMe) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val senderLabel: @Composable () -> Unit = {
        Text(
            name,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, lineHeight = 16.sp),
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val recipientChip: @Composable (Modifier) -> Unit = { chipModifier ->
        Surface(
            modifier = chipModifier,
            shape = CircleShape,
            color = pillBackground,
            contentColor = pillContent,
        ) {
            Text(
                tag ?: "참여 기록 확인 불가",
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    letterSpacing = 0.1.sp,
                ),
                fontWeight = if (onlyMe) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Row(
        modifier = if (canInspect) {
            Modifier.clickable(
                interactionSource = null,
                indication = null,
                onClickLabel = "쪽지 참여 기록 보기",
            ) { showRecipients(message) }
        } else Modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.isFromMe) {
            recipientChip(Modifier.weight(1f, fill = false))
            senderLabel()
        } else {
            senderLabel()
            recipientChip(Modifier.weight(1f, fill = false))
        }
    }
}

@Composable
internal fun LmsAttachmentRow(
    file: LmsInboxAttachment, enabled: Boolean, open: () -> Unit, download: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 52.dp).clickable(enabled = enabled, onClick = open)
                    .semantics { contentDescription = "${file.name} 열기" }
                    .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                InboxAttachmentIcon(file.extension)
                Text(file.name, style = MaterialTheme.typography.labelLarge, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = download, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = "${file.name} 다운로드" }) {
                PickIcon(AttachmentDownloadIcon, Modifier.size(21.dp))
            }
        }
    }
}

@Composable
private fun InboxAttachmentIcon(extension: String, isFolder: Boolean = false) {
    val icon = if (isFolder) AttachmentFolderIcon else when (extension) {
        "zip", "7z", "rar", "gz", "tar" -> AttachmentArchiveIcon
        "png", "jpg", "jpeg", "gif", "webp", "heic", "bmp", "svg" -> AttachmentImageIcon
        "xls", "xlsx", "csv", "ods" -> AttachmentTableIcon
        "ppt", "pptx", "odp" -> AttachmentSlidesIcon
        "mp4", "mov", "avi", "mkv", "webm" -> 16
        "mp3", "wav", "m4a", "ogg" -> AttachmentAudioIcon
        else -> 1
    }
    val colors = MaterialTheme.colorScheme
    val pdf = extension == "pdf"
    val accent = when {
        pdf -> colors.onErrorContainer to colors.errorContainer
        icon == AttachmentArchiveIcon || icon == AttachmentSlidesIcon -> colors.tertiary to colors.tertiaryContainer
        else -> colors.primary to colors.primaryContainer
    }
    Surface(
        modifier = Modifier.size(33.dp),
        shape = RoundedCornerShape(8.dp),
        color = accent.second,
        contentColor = accent.first,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (pdf) Text("PDF", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            else PickIcon(icon, Modifier.size(19.dp))
        }
    }
}

@Composable
internal fun LmsAttachmentDownloadDialog(file: LmsInboxAttachment, close: () -> Unit, download: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        shape = RoundedCornerShape(22.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { InboxDialogTitle("첨부파일을 다운로드할까요?", AttachmentDownloadIcon) },
        text = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InboxAttachmentIcon(file.extension)
                    Text(file.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("취소") } },
        confirmButton = { Button(onClick = download) { Text("다운로드") } },
    )
}

@Composable
internal fun LmsArchivePreviewDialog(name: String, preview: LmsArchivePreview, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        shape = RoundedCornerShape(22.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { InboxDialogTitle("ZIP 파일 목록", AttachmentArchiveIcon) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${preview.totalEntries}개 항목", style = MaterialTheme.typography.labelMedium, color = Muted)
                }
                if (preview.entries.isEmpty()) Text("ZIP 파일에 항목이 없어요.", color = Muted)
                else Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 288.dp)) {
                        items(preview.entries.size) { index ->
                            if (index > 0) HorizontalDivider(Modifier.padding(start = 54.dp), color = MaterialTheme.colorScheme.outline)
                            InboxArchiveEntry(preview.entries[index])
                        }
                        val remaining = preview.totalEntries - preview.entries.size
                        if (remaining > 0) item {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                            Text("이 외 ${remaining}개 항목", Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                style = MaterialTheme.typography.labelMedium, color = Muted)
                        }
                    }
                }
            }
        },
        confirmButton = { Button(onClick = close) { Text("닫기") } },
    )
}

@Composable
internal fun InboxDialogTitle(title: String, icon: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            modifier = Modifier.size(38.dp),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) { PickIcon(icon, Modifier.size(21.dp)) }
        }
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun InboxArchiveEntry(entry: String) {
    val isFolder = entry.endsWith('/')
    val path = entry.trimEnd('/')
    val name = path.substringAfterLast('/').ifBlank { entry }
    val parent = path.substringBeforeLast('/', "")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        InboxAttachmentIcon(name.substringAfterLast('.', "").lowercase(), isFolder)
        Column {
            Text(name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (parent.isNotBlank()) Text(parent, style = MaterialTheme.typography.bodySmall, color = Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun InboxByline(name: String, sentAt: String?) {
    val date = formatInboxFullDateTime(sentAt)
    val text = listOfNotNull(name.takeIf { it.isNotBlank() }, date).joinToString(" · ")
    if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
