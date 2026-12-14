package kr.ac.kongju.knupick

import android.content.Context
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.CourseListObservation
import kr.ac.kongju.knupick.data.CourseListSnapshot
import kr.ac.kongju.knupick.data.LMS_INBOX_OFFLINE_LIMIT
import kr.ac.kongju.knupick.data.LmsInboxCache
import kr.ac.kongju.knupick.data.LmsInboxConversation
import kr.ac.kongju.knupick.data.LmsInboxEntry
import kr.ac.kongju.knupick.data.LmsInboxHead
import kr.ac.kongju.knupick.data.LmsInboxPage
import kr.ac.kongju.knupick.data.LmsInboxUnreadSummary
import kr.ac.kongju.knupick.data.formatInboxAuthorName
import java.io.File
import java.security.MessageDigest
import java.time.Instant

internal enum class LmsInboxScope(val label: String) { Inbox("기본 쪽지함"), Sent("보낸 쪽지") }

@Serializable
internal data class LmsInboxCursors(val inbox: String? = null, val sent: String? = null) {
    fun encode(): String? = if (inbox == null && sent == null) null else Json.encodeToString(serializer(), this)

    companion object {
        fun requests(cursor: String?): Map<LmsInboxScope, String?> {
            if (cursor == null) return LmsInboxScope.entries.associateWith { null }
            val next = Json.decodeFromString(serializer(), cursor)
            return buildMap {
                next.inbox?.let { put(LmsInboxScope.Inbox, it) }
                next.sent?.let { put(LmsInboxScope.Sent, it) }
            }
        }
    }
}

internal data class LmsInboxLatestPreview(
    val preview: String,
    val sentAt: String?,
    val fromMe: Boolean,
    val author: String?,
)

@Serializable
internal data class LmsInboxActivity(val unread: Boolean, val lastMessageAt: String?, val messageCount: Int?)

internal data class LmsInboxBackgroundChange(
    val server: String, val student: String, val listChanged: Boolean, val heads: Map<Long, LmsInboxHead>,
)

@Serializable
internal data class LmsInboxReadPoint(val sentAt: String, val messageId: Long? = null)

internal fun inboxInstant(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }

@Serializable
internal data class LmsInboxReadState(
    val observation: CourseListObservation,
    val activity: LmsInboxActivity,
    val readThrough: LmsInboxReadPoint?,
    val unreadCount: Int? = null,
) {
    fun needsCount(current: LmsInboxActivity) = current.unread && readThrough != null &&
        (current != activity || unreadCount == null)
}

internal data class LmsInboxDetails(
    val preview: LmsInboxLatestPreview?,
    val activity: LmsInboxActivity?,
    val unreadCount: Int?,
)

internal fun applyInboxLatestPreview(
    entry: LmsInboxEntry,
    latest: LmsInboxLatestPreview,
    replaceMissingAuthoredTime: Boolean = false,
): LmsInboxEntry {
    val entryAt = entry.sentAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val latestAt = latest.sentAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
    return when {
        latestAt != null && (entryAt == null || latestAt > entryAt || replaceMissingAuthoredTime) -> entry.copy(
            preview = latest.preview.take(140).ifBlank { entry.preview },
            sentAt = latest.sentAt,
            previewIsFromMe = latest.fromMe,
            previewAuthor = if (latest.fromMe) null else formatInboxAuthorName(latest.author),
        )
        (latestAt == entryAt || latestAt == null) && !latest.fromMe && entry.previewAuthor == null ->
            entry.copy(previewAuthor = formatInboxAuthorName(latest.author) ?: entry.previewAuthor)
        else -> entry
    }
}

internal fun overlaySavedConversation(entry: LmsInboxEntry, conversation: LmsInboxConversation?): LmsInboxEntry {
    val latest = conversation?.messages?.lastOrNull { !it.isSystemMessage } ?: return entry
    return applyInboxLatestPreview(
        entry,
        LmsInboxLatestPreview(latest.body, latest.sentAt, latest.isFromMe, latest.author),
    )
}

internal fun sortLmsInboxEntries(entries: List<LmsInboxEntry>): List<LmsInboxEntry> = entries
    .map { entry -> entry to entry.sentAt?.let { runCatching { Instant.parse(it) }.getOrNull() } }
    .sortedWith(compareByDescending<Pair<LmsInboxEntry, Instant?>> { it.second }.thenByDescending { it.first.id })
    .map { it.first }

internal fun combineLmsInboxPages(inbox: LmsInboxPage?, sent: LmsInboxPage?): LmsInboxPage {
    val combined = (inbox?.entries.orEmpty() + sent?.entries.orEmpty())
        .map { entry -> entry to entry.sentAt?.let { runCatching { Instant.parse(it) }.getOrNull() } }
        .groupBy { it.first.id }.values.map { matches ->
            val primary = matches.first().first
            val (latest, _) = matches.maxWith(compareBy({ it.second }, { it.first.preview.isNotBlank() }))
            val author = latest.previewAuthor ?: matches.firstNotNullOfOrNull { match ->
                match.first.previewAuthor?.takeIf {
                    !latest.previewIsFromMe && match.first.sentAt == latest.sentAt && match.first.preview == latest.preview
                }
            }
            latest.copy(unread = primary.unread, unreadCount = primary.unreadCount, contextName = latest.contextName ?: primary.contextName,
                courseId = latest.courseId ?: primary.courseId,
                previewAuthor = if (latest.previewIsFromMe) null else author)
        }
    return LmsInboxPage(sortLmsInboxEntries(combined), LmsInboxCursors(inbox?.nextPage, sent?.nextPage).encode())
}

internal class AndroidLmsInboxStore(context: Context, server: String, student: String, private val sessionLists: Boolean = false) {
    internal class Key<T>(val value: String, val serializer: KSerializer<T>, val listPage: Boolean = false)

    @Serializable
    private data class SavedInbox(
        val newest: List<LmsInboxEntry>,
        val opened: Map<Int, List<LmsInboxEntry>> = emptyMap(),
        val hasMore: Boolean? = null,
    )

    @Serializable
    private data class RemovedMessages(
        val ids: Set<Long>,
        val cutoff: CourseListObservation,
        val preview: String?,
        val sentAt: String?,
        val fromMe: Boolean,
        val author: String? = null,
    )

    private data class InboxVisibility(
        val conversations: Map<Long, CourseListObservation>,
        val messages: Map<Long, RemovedMessages>,
    )

    private val scope = "$server\n$student"
    private val directory = File(context.noBackupFilesDir, "lms-inbox/${digest(scope)}")
    private fun file(key: Key<*>) = AndroidSecretFile(File(directory, "${digest(key.value)}.enc"), "knu_pick_lms_inbox_v1")

    private fun onlinePages(): MutableMap<String, CourseListSnapshot<*>> {
        if (onlineOwner != scope) {
            onlineOwner = scope
            onlineLists.clear()
        }
        return onlineLists
    }

    fun <T> read(key: Key<T>): CourseListSnapshot<T>? = synchronized(guard) {
        if (sessionLists && key.listPage) {
            @Suppress("UNCHECKED_CAST")
            return@synchronized onlinePages()[key.value] as? CourseListSnapshot<T>
        }
        runCatching {
            json.decodeFromString(CourseListSnapshot.serializer(key.serializer),
                file(key).read("$scope\n${key.value}", maxBytes + 29).decodeToString())
        }.getOrNull()
    }

    fun <T> save(key: Key<T>, value: T, started: CourseListObservation) = synchronized(guard) {
        val previous = read(key)
        if (previous == null || previous.observation.accepts(started)) {
            write(key, CourseListSnapshot(value, started.copy(checkedAt = System.currentTimeMillis())))
        }
    }

    fun <T> invalidate(key: Key<T>) = synchronized(guard) {
        read(key)?.let { write(key, it.copy(observation = CourseListRequests.begin())) }
    }

    fun invalidateFirstPage(scope: LmsInboxScope) = synchronized(guard) {
        val key = page(null, scope)
        val saved = read(key) ?: return@synchronized
        val visible = visiblePage(saved.value, saved.observation, visibility())
        write(key, CourseListSnapshot(visible, CourseListRequests.begin()))
    }

    fun removeConversation(id: Long) {
        removeConversations(setOf(id), CourseListRequests.begin().copy(checkedAt = System.currentTimeMillis()))
    }

    fun removeConversations(ids: Set<Long>, observed: CourseListObservation) = synchronized(guard) {
        if (ids.isEmpty()) return@synchronized
        val removed = deletions()
        val confirmed = ids.filter { survivedDeletion(observed, removed[it]) }
        if (confirmed.isEmpty()) return@synchronized
        write(deleted, CourseListSnapshot(removed + confirmed.associateWith { observed }, observed))
        for (id in confirmed) {
            val key = conversation(id)
            if (!survivedDeletion(read(key)?.observation, observed)) file(key).delete()
        }
        val states = readStates()
        val retained = states.filter { (id, state) ->
            id !in confirmed || survivedDeletion(state.observation, observed)
        }
        if (retained.size != states.size) saveReadStates(retained, observed)
    }

    fun readConversation(id: Long): CourseListSnapshot<LmsInboxConversation>? = synchronized(guard) {
        read(conversation(id))?.takeIf { survivedDeletion(it.observation, deletions()[id]) }
            ?.let { it.copy(value = withoutRemovedMessages(it.value, messageRemovals()[id])) }
    }

    fun saveConversation(id: Long, value: LmsInboxConversation, started: CourseListObservation) = synchronized(guard) {
        require(survivedDeletion(started, deletions()[id])) { "내 쪽지함에서 삭제된 대화예요." }
        val visible = withoutRemovedMessages(value, messageRemovals()[id])
        runCatching { save(conversation(id), visible, started) }
        val states = readStates()
        if (survivedDeletion(started, states[id]?.observation)) {
            val lastMessage = visible.messages.asSequence().filterNot { it.isSystemMessage }
                .mapNotNull { row -> inboxInstant(row.sentAt)?.let { it to row.id } }
                .maxWithOrNull(compareBy({ it.first }, { it.second }))
                ?.let { (time, id) -> LmsInboxReadPoint(time.toString(), id) }
            val state = LmsInboxReadState(started, LmsInboxActivity(false, null, null),
                lastMessage ?: states[id]?.readThrough)
            runCatching { saveReadStates(states + (id to state), started) }
        }
        visible
    }

    fun readStates(): Map<Long, LmsInboxReadState> = read(readState)?.value.orEmpty()

    fun unreadSummary(): LmsInboxUnreadSummary = synchronized(guard) {
        val coverage = read(unreadCoverage)?.value
        val savedInbox = if (coverage == true) null else readScope(LmsInboxScope.Inbox)?.value
        val counts = savedInbox?.entries.orEmpty().filter { it.unread }.associate { it.id to it.unreadCount }.toMutableMap()
        for ((id, state) in readStates()) {
            if (state.activity.unread) {
                counts[id] = state.unreadCount ?: 1.takeIf { state.activity.messageCount == 1 }
            } else counts.remove(id)
        }
        val complete = coverage ?: (savedInbox != null && savedInbox.nextPage == null)
        LmsInboxUnreadSummary(counts.values.sumOf { it?.coerceAtLeast(1) ?: 1 },
            !complete || counts.values.any { it == null })
    }

    fun saveUnreadCoverage(complete: Boolean, started: CourseListObservation): Boolean = synchronized(guard) {
        val previous = read(unreadCoverage)
        if (previous != null && !previous.observation.accepts(started)) return@synchronized false
        save(unreadCoverage, complete, started)
        previous?.value != complete
    }

    fun recordInboxReadStates(
        activities: Map<Long, LmsInboxActivity>,
        requestedStates: Map<Long, LmsInboxReadState>,
        details: Map<Long, LmsInboxDetails>,
        started: CourseListObservation,
    ) = synchronized(guard) {
        val states = readStates().toMutableMap()
        val removed = deletions()
        var saved = false
        var badgesChanged = false
        for ((id, listed) in activities) {
            val previous = states[id]
            if (!survivedDeletion(started, previous?.observation) || !survivedDeletion(started, removed[id])) continue
            val detail = details[id]?.takeIf {
                val detailAt = inboxInstant(it.activity?.lastMessageAt)
                val listAt = inboxInstant(listed.lastMessageAt)
                detailAt != null && (listAt == null || detailAt >= listAt)
            }
            val activity = detail?.activity ?: listed
            val priorPoint = previous?.readThrough
            val readThrough = if (activity.unread) priorPoint else {
                val latest = inboxInstant(activity.lastMessageAt)
                val priorTime = inboxInstant(priorPoint?.sentAt)
                when {
                    latest == null -> priorPoint
                    priorTime != null && latest <= priorTime -> priorPoint
                    else -> LmsInboxReadPoint(latest.toString())
                }
            }
            val count = if (activity.unread) {
                detail?.unreadCount?.takeIf { priorPoint == requestedStates[id]?.readThrough }
                    ?: previous?.unreadCount?.takeIf { previous.activity == activity }
            } else null
            states[id] = LmsInboxReadState(started, activity, readThrough, count)
            saved = true
            badgesChanged = badgesChanged || previous?.activity?.unread != activity.unread || previous?.unreadCount != count ||
                (activity.unread && previous?.activity?.messageCount != activity.messageCount)
        }
        if (saved) saveReadStates(states, started)
        badgesChanged
    }

    fun mergeBackgroundEntries(entries: List<LmsInboxEntry>, started: CourseListObservation): Boolean = synchronized(guard) {
        if (entries.isEmpty()) return@synchronized false
        val cached = read(savedInbox)
        val removed = visibility()
        val updates = visiblePage(LmsInboxPage(entries), started, removed).entries
        if (cached != null) {
            mergeOnlineEntries(updates, started, LmsInboxScope.Inbox, removed)
            val newest = visiblePage(LmsInboxPage(cached.value.newest), cached.observation, removed).entries
            val merged = mergeInboxUpdates(newest, updates).take(LMS_INBOX_OFFLINE_LIMIT)
            if (merged == newest || !cached.observation.accepts(started)) return@synchronized false
            saveInboxNewest(merged, incomplete = false, started)
            return@synchronized true
        }
        val key = page(null)
        val saved = read(key) ?: return@synchronized false
        if (!saved.observation.accepts(started)) return@synchronized false
        val oldPage = visiblePage(saved.value, saved.observation, removed)
        val merged = mergeInboxUpdates(oldPage.entries, updates)
        if (merged == oldPage.entries) return@synchronized false
        save(key, oldPage.copy(entries = merged), started)
        true
    }

    fun recordSentEntries(entries: List<LmsInboxEntry>, started: CourseListObservation) = synchronized(guard) {
        val cached = read(savedInbox) ?: migrateInboxPages()
        val removed = visibility()
        val prior = cached?.let { visiblePage(LmsInboxPage(it.value.newest), it.observation, removed).entries }.orEmpty()
        mergeOnlineEntries(entries, started, LmsInboxScope.Sent, removed)
        val updated = mergeInboxUpdates(prior, entries)
        saveInboxNewest(updated, incomplete = false, started, hasMore = true.takeIf { updated.size > LMS_INBOX_OFFLINE_LIMIT })
    }

    private fun mergeOnlineEntries(
        updates: List<LmsInboxEntry>, started: CourseListObservation, inboxScope: LmsInboxScope, removed: InboxVisibility,
    ) {
        if (onlineOwner != scope) return
        val key = page(null, inboxScope).value
        @Suppress("UNCHECKED_CAST")
        val online = onlineLists[key] as? CourseListSnapshot<LmsInboxPage> ?: return
        if (!online.observation.accepts(started)) return
        val current = visiblePage(online.value, online.observation, removed)
        val merged = mergeInboxUpdates(current.entries, updates)
        if (merged != current.entries) onlineLists[key] = CourseListSnapshot(current.copy(entries = merged), started)
    }

    private fun mergeInboxUpdates(previous: List<LmsInboxEntry>, incoming: List<LmsInboxEntry>): List<LmsInboxEntry> {
        val previousEntries = previous.associateBy { it.id }
        val updates = incoming.map { entry ->
            val previous = previousEntries[entry.id]
            if (previous == null) entry else {
                applyInboxLatestPreview(
                    entry, LmsInboxLatestPreview(previous.preview, previous.sentAt, previous.previewIsFromMe, previous.previewAuthor),
                )
            }
        }
        return sortLmsInboxEntries((updates + previous).distinctBy { it.id })
    }

    private fun saveReadStates(states: Map<Long, LmsInboxReadState>, started: CourseListObservation) {
        write(readState, CourseListSnapshot(states, started))
    }

    fun removeMessage(conversationId: Long, messageId: Long, conversationEmpty: Boolean) = synchronized(guard) {
        if (conversationEmpty) {
            removeConversation(conversationId)
            return@synchronized
        }
        val cutoff = CourseListRequests.begin().copy(checkedAt = System.currentTimeMillis())
        val removed = messageRemovals()
        val ids = removed[conversationId]?.ids.orEmpty() + messageId
        val saved = readConversation(conversationId)?.value
        val remaining = saved?.messages?.filterNot { it.id in ids }
        val latest = remaining?.lastOrNull { !it.isSystemMessage }
        val receipt = RemovedMessages(ids, cutoff, latest?.body?.take(140), latest?.sentAt, latest?.isFromMe == true,
            latest?.takeUnless { it.isFromMe }?.author)
        write(deletedMessages, CourseListSnapshot(removed + (conversationId to receipt), cutoff))
        if (saved != null && remaining != null) {
            write(conversation(conversationId), CourseListSnapshot(saved.copy(messages = remaining), cutoff))
        }
    }

    fun visiblePage(value: LmsInboxPage, observation: CourseListObservation?) = synchronized(guard) {
        visiblePage(value, observation, visibility())
    }

    fun combineInboxPages(inbox: LmsInboxPage?, sent: LmsInboxPage?): LmsInboxPage = synchronized(guard) {
        val combined = combineLmsInboxPages(inbox, sent)
        if (combined.entries.isEmpty()) return@synchronized combined
        val states = readStates()
        combined.copy(entries = sortLmsInboxEntries(combined.entries.map { entry ->
            val preview = overlaySavedConversation(entry, readConversation(entry.id)?.value)
            val state = states[entry.id]
            if (state == null) preview else preview.copy(
                unread = state.activity.unread,
                unreadCount = state.unreadCount.takeIf { state.activity.unread },
            )
        }))
    }

    fun readInbox(): CourseListSnapshot<LmsInboxPage>? = synchronized(guard) {
        val inbox = readScope(LmsInboxScope.Inbox)
        val sent = readScope(LmsInboxScope.Sent)
        val known = listOfNotNull(inbox, sent).minByOrNull { it.observation.checkedAt } ?: return@synchronized null
        val observation = if (inbox == null || sent == null) known.observation.copy(checkedAt = 0) else known.observation
        CourseListSnapshot(combineInboxPages(inbox?.value, sent?.value), observation)
    }

    fun readCachedInbox(): LmsInboxCache = synchronized(guard) {
        val saved = read(savedInbox) ?: migrateInboxPages() ?: return@synchronized LmsInboxCache()
        val head = saved.value.newest.take(LMS_INBOX_OFFLINE_LIMIT)
        if (saved.value.opened.isNotEmpty() || head.size != saved.value.newest.size) {
            runCatching { write(savedInbox, saved.copy(value = saved.value.copy(newest = head, opened = emptyMap()))) }
        }
        val visible = visiblePage(LmsInboxPage(head), saved.observation, visibility())
        LmsInboxCache(combineInboxPages(visible, null).entries, saved.value.hasMore)
    }

    private fun migrateInboxPages(): CourseListSnapshot<SavedInbox>? {
        if (sessionLists) return null
        val previous = readInbox() ?: return null
        val rows = previous.value.entries
        val snapshot = CourseListSnapshot(SavedInbox(rows.take(LMS_INBOX_OFFLINE_LIMIT)), previous.observation)
        if (runCatching { write(savedInbox, snapshot) }.isSuccess) {
            for (scope in LmsInboxScope.entries) {
                val visited = mutableSetOf<String?>()
                var cursor: String? = null
                while (visited.add(cursor)) {
                    val key = page(cursor, scope)
                    val next = read(key)?.value?.nextPage
                    file(key).delete()
                    cursor = next ?: break
                }
                file(savedOlder(scope)).delete()
            }
        }
        return snapshot
    }

    fun saveInboxNewest(
        entries: List<LmsInboxEntry>, incomplete: Boolean, started: CourseListObservation,
        hasMore: Boolean? = null,
    ) = synchronized(guard) {
        val previous = read(savedInbox)
        if (previous != null && !previous.observation.accepts(started)) return@synchronized
        val removed = visibility()
        val previousHead = previous?.let { visiblePage(LmsInboxPage(it.value.newest), it.observation, removed).entries }.orEmpty()
        val head = if (incomplete && entries.size < LMS_INBOX_OFFLINE_LIMIT) {
            sortLmsInboxEntries((entries + previousHead).distinctBy { it.id })
        } else entries
        save(savedInbox, SavedInbox(head.take(LMS_INBOX_OFFLINE_LIMIT), hasMore = hasMore ?: previous?.value?.hasMore), started)
    }

    fun readScope(scope: LmsInboxScope, onPage: () -> Unit = {}): CourseListSnapshot<LmsInboxPage>? = synchronized(guard) {
        val removed = visibility()
        readChain(null, scope, removed, onPage)?.withSavedOlderPages(scope, removed)
    }

    fun resetOnlineScope(scope: LmsInboxScope) = synchronized(guard) {
        if (sessionLists) onlinePages().keys.removeAll { it.startsWith("sent") == (scope == LmsInboxScope.Sent) }
    }

    fun savePage(cursor: String?, value: LmsInboxPage, started: CourseListObservation, scope: LmsInboxScope = LmsInboxScope.Inbox) = synchronized(guard) {
        val key = page(cursor, scope)
        val previous = read(key)
        if (previous != null && !previous.observation.accepts(started)) return@synchronized
        val removed = visibility()
        val fresh = visiblePage(value, started, removed)
        val savedOlder = savedOlder(scope)
        if (previous != null && fresh.nextPage != null) {
            val loadedIds = fresh.entries.mapTo(mutableSetOf()) { it.id }
            val displaced = visiblePage(previous.value, previous.observation, removed).entries.filterNot { it.id in loadedIds }
            val detached = previous.value.nextPage?.takeIf { it != fresh.nextPage }
                ?.let { readChain(it, scope, removed) }?.value?.entries.orEmpty()
            if (displaced.isNotEmpty() || detached.isNotEmpty()) {
                val stored = read(savedOlder)?.let { visiblePage(it.value, it.observation, removed).entries }.orEmpty()
                val older = (displaced + detached + stored).distinctBy { it.id }
                runCatching { write(savedOlder, CourseListSnapshot(LmsInboxPage(older), started)) }
            }
        }
        save(key, fresh, started)
        if (read(savedOlder) != null && readChain(null, scope, removed)?.value?.nextPage == null) {
            if (sessionLists) onlinePages().remove(savedOlder.value) else file(savedOlder).delete()
        }
    }

    private fun readChain(
        cursor: String?, scope: LmsInboxScope, removed: InboxVisibility, onPage: () -> Unit = {},
    ): CourseListSnapshot<LmsInboxPage>? {
        val first = read(page(cursor, scope)) ?: return null
        onPage()
        val entries = visiblePage(first.value, first.observation, removed).entries.associateByTo(linkedMapOf()) { it.id }
        val visited = mutableSetOf<String>()
        cursor?.let { visited.add(it) }
        var next = first.value.nextPage
        while (next != null && visited.add(next)) {
            val saved = read(page(next, scope)) ?: return first.copy(value = LmsInboxPage(entries.values.toList(), next))
            onPage()
            visiblePage(saved.value, saved.observation, removed).entries.forEach { entries.putIfAbsent(it.id, it) }
            next = saved.value.nextPage
        }
        return first.copy(value = LmsInboxPage(entries.values.toList()))
    }

    private fun CourseListSnapshot<LmsInboxPage>.withSavedOlderPages(
        scope: LmsInboxScope, removed: InboxVisibility,
    ): CourseListSnapshot<LmsInboxPage> {
        if (value.nextPage == null) return this
        val snapshot = read(savedOlder(scope)) ?: return this
        val older = visiblePage(snapshot.value, snapshot.observation, removed).entries
        return copy(value = value.copy(entries = (value.entries + older).distinctBy { it.id }))
    }

    private fun deletions(): Map<Long, CourseListObservation> = read(deleted)?.value.orEmpty()

    private fun messageRemovals(): Map<Long, RemovedMessages> = read(deletedMessages)?.value.orEmpty()

    private fun visibility() = InboxVisibility(deletions(), messageRemovals())

    private fun withoutRemovedMessages(value: LmsInboxConversation, removed: RemovedMessages?): LmsInboxConversation {
        if (removed == null) return value
        return value.copy(messages = value.messages.filterNot { it.id in removed.ids })
    }

    private fun visiblePage(
        value: LmsInboxPage, observation: CourseListObservation?, removed: InboxVisibility,
    ): LmsInboxPage {
        if (removed.conversations.isEmpty() && removed.messages.isEmpty()) return value
        return value.copy(entries = value.entries.mapNotNull { entry ->
            if (!survivedDeletion(observation, removed.conversations[entry.id])) return@mapNotNull null
            val change = removed.messages[entry.id]
            if (change == null || survivedDeletion(observation, change.cutoff)) entry
            else entry.copy(preview = change.preview.orEmpty(), sentAt = change.sentAt ?: entry.sentAt,
                previewIsFromMe = change.fromMe, previewAuthor = if (change.fromMe) null else change.author)
        })
    }

    private fun survivedDeletion(observation: CourseListObservation?, cutoff: CourseListObservation?): Boolean =
        when {
            cutoff == null -> true
            observation == null -> false
            observation.run == cutoff.run -> cutoff.accepts(observation)
            else -> observation.checkedAt > cutoff.checkedAt
        }

    private fun <T> write(key: Key<T>, snapshot: CourseListSnapshot<T>) {
        if (sessionLists && key.listPage) {
            onlinePages()[key.value] = snapshot
            return
        }
        val bytes = Json.encodeToString(CourseListSnapshot.serializer(key.serializer), snapshot).encodeToByteArray()
        require(bytes.size <= maxBytes)
        directory.mkdirs()
        file(key).write("$scope\n${key.value}", bytes)
    }

    fun clear() = synchronized(guard) {
        if (onlineOwner == scope) {
            onlineOwner = null
            onlineLists.clear()
        }
        directory.deleteRecursively()
    }

    companion object {
        val backgroundChanges = MutableSharedFlow<LmsInboxBackgroundChange>(
            extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        private val guard = Any()
        private var onlineOwner: String? = null
        private val onlineLists = mutableMapOf<String, CourseListSnapshot<*>>()
        private val json = Json { ignoreUnknownKeys = true }
        private val deleted = Key("deleted-conversations", MapSerializer(Long.serializer(), CourseListObservation.serializer()))
        private val deletedMessages = Key("deleted-messages", MapSerializer(Long.serializer(), RemovedMessages.serializer()))
        private val readState = Key("inbox-read-state", MapSerializer(Long.serializer(), LmsInboxReadState.serializer()))
        private val unreadCoverage = Key("inbox-unread-coverage", Boolean.serializer())
        private val savedInbox = Key("inbox-numbered", SavedInbox.serializer())
        private const val maxBytes = 8_000_000
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

        fun page(cursor: String?, scope: LmsInboxScope = LmsInboxScope.Inbox): Key<LmsInboxPage> {
            val key = if (cursor == null) "inbox" else "page\n$cursor"
            return Key(if (scope == LmsInboxScope.Inbox) key else "sent\n$key", LmsInboxPage.serializer(), listPage = true)
        }

        private fun savedOlder(scope: LmsInboxScope) = Key(
            if (scope == LmsInboxScope.Inbox) "saved-older" else "sent\nsaved-older", LmsInboxPage.serializer(), listPage = true,
        )
        fun conversation(id: Long) = Key("conversation\n$id", LmsInboxConversation.serializer())
    }
}
