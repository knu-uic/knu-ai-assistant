package kr.ac.kongju.knupick.data

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.time.Instant

const val LMS_INBOX_PAGE_SIZE = 10
const val LMS_INBOX_OFFLINE_LIMIT = 30

data class LmsInboxCache(
    val entries: List<LmsInboxEntry> = emptyList(),
    val hasMore: Boolean? = null,
)

@Serializable
data class LmsInboxEntry(
    val id: Long, val subject: String, val participants: String, val preview: String,
    val sentAt: String?, val unread: Boolean,
    val contextName: String? = null, val previewIsFromMe: Boolean = false,
    val courseId: Int? = null, val previewAuthor: String? = null,
    val unreadCount: Int? = null,
)

@Serializable
data class LmsInboxPage(
    val entries: List<LmsInboxEntry>, val nextPage: String? = null,
    @Transient val refreshIssue: String? = null,
)

data class LmsInboxUnreadSummary(val minimumCount: Int, val hasUnknownCount: Boolean)

@Serializable
data class LmsInboxMessage(
    val id: Long, val author: String, val body: String, val sentAt: String?, val isFromMe: Boolean = false,
    val attachments: List<LmsInboxAttachment> = emptyList(),
    val recipients: List<LmsInboxRecipient>? = null,
    val authorId: Long? = null,
    val isSystemMessage: Boolean = false,
    val forwardedMessages: List<LmsInboxMessage> = emptyList(),
)

internal fun lmsRecipientTag(recipients: List<LmsInboxRecipient>?): String? {
    if (recipients.isNullOrEmpty()) return null
    val names = recipients.take(2).joinToString(", ") { it.name }
    val remaining = recipients.size - 2
    return if (remaining > 0) "$names 외 ${remaining}명" else names
}

@Serializable
data class LmsInboxConversation(
    val subject: String, val messages: List<LmsInboxMessage>, val contextName: String? = null,
    val replyRecipients: List<LmsInboxRecipient> = emptyList(),
    val courseId: Int? = null,
    val schoolHead: LmsInboxHead? = null,
)

@Serializable
data class LmsInboxHead(val lastMessageAt: String?, val messageCount: Int?) {
    internal fun isNewerThan(conversation: LmsInboxConversation): Boolean {
        val latest = lastMessageAt.inboxInstant()
        val displayed = conversation.schoolHead?.lastMessageAt.inboxInstant()
            ?: conversation.messages.mapNotNull { it.sentAt.inboxInstant() }.maxOrNull()
        val count = conversation.schoolHead?.messageCount ?: conversation.messages.size
        return when {
            latest == null -> displayed == null && messageCount != null && messageCount > count
            displayed == null -> true
            latest != displayed -> latest > displayed
            else -> messageCount != null && messageCount > count
        }
    }
}

private fun String?.inboxInstant(): Instant? = this?.let { runCatching { Instant.parse(it) }.getOrNull() }

internal fun LmsInboxEntry.withReadMessage(message: LmsInboxMessage): LmsInboxEntry {
    val displayedAt = sentAt.inboxInstant()
    val readAt = message.sentAt.inboxInstant()
    if (displayedAt != null && (readAt == null || readAt < displayedAt)) return this
    return copy(preview = message.body.take(140), sentAt = message.sentAt ?: sentAt, unread = false,
        previewIsFromMe = message.isFromMe, previewAuthor = formatInboxAuthorName(message.author).takeUnless { message.isFromMe },
        unreadCount = null)
}

internal fun mergeLmsInboxEntries(recent: List<LmsInboxEntry>, saved: List<LmsInboxEntry>): List<LmsInboxEntry> =
    (recent + saved).distinctBy { it.id }.map { it to it.sentAt.inboxInstant() }
        .sortedWith(compareByDescending<Pair<LmsInboxEntry, Instant?>> { it.second }.thenByDescending { it.first.id })
        .map { it.first }

internal fun LmsInboxConversation.defaultReplyRecipients(): List<LmsInboxRecipient> {
    val sender = messages.asReversed().firstNotNullOfOrNull { message ->
        message.authorId?.takeIf { it > 0 && !message.isFromMe && !message.isSystemMessage }
            ?.let { LmsInboxRecipient(it, message.author) }
    }
    val known = replyRecipients.associateBy { it.id }
    if (sender != null) return listOf(known[sender.id] ?: sender)
    val latestSent = messages.lastOrNull { it.isFromMe && !it.isSystemMessage }
    return latestSent?.recipients.orEmpty()
        .filter { it.id > 0 && !it.isSelf }.distinctBy { it.id }.map { known[it.id] ?: it }
}

fun lmsInboxSubject(subject: String): String = subject.ifBlank { "제목 없는 쪽지" }

fun lmsInboxTitle(subject: String, contextName: String?): String {
    val title = lmsInboxSubject(subject)
    val context = contextName?.trim()?.takeIf { it.isNotEmpty() } ?: return title
    val label = "[$context]"
    return if (title.startsWith(label)) title else "$label $title"
}

fun formatInboxAuthorName(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { trimmed ->
        trimmed.substringBefore('(').trim().ifBlank { trimmed }
    }

internal fun lmsInboxPreviewText(entry: LmsInboxEntry): String {
    if (entry.preview.isBlank()) return ""
    val sender = if (entry.previewIsFromMe) "나" else formatInboxAuthorName(entry.previewAuthor)
    return if (sender != null) "$sender: ${entry.preview}" else entry.preview
}

@Serializable
data class LmsInboxAttachment(
    val name: String, val url: String, val mimeType: String? = null, val canvasId: Long? = null,
) {
    val extension: String get() = name.trimEnd().substringAfterLast('.', "").lowercase()
    val isZip: Boolean get() = extension == "zip"
}

internal fun lmsInboxTimeline(messages: List<LmsInboxMessage>): List<LmsInboxMessage> =
    messages.distinctBy { it.id }.map { message ->
        message to message.sentAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
    }.sortedWith(compareBy({ it.second == null }, { it.second }, { it.first.id })).map { it.first }

private val SeoulTimeZone = TimeZone.of("Asia/Seoul")

internal fun parseInboxSeoulDateTime(sentAt: String?): LocalDateTime? =
    sentAt?.let { raw -> runCatching { Instant.parse(raw).toLocalDateTime(SeoulTimeZone) }.getOrNull() }

internal fun formatInboxFullDateTime(sentAt: String?): String? =
    parseInboxSeoulDateTime(sentAt)?.let { local ->
        "${local.date} ${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
    }

internal fun formatInboxDateDivider(date: LocalDate): String =
    "${date.year}년 ${date.month.ordinal + 1}월 ${date.day}일"

internal fun formatInboxMessageTime(sentAt: String?): String? =
    parseInboxSeoulDateTime(sentAt)?.let { local ->
        val period = if (local.hour < 12) "오전" else "오후"
        val hour = when (val hour12 = local.hour % 12) {
            0 -> 12
            else -> hour12
        }
        "$period $hour:${local.minute.toString().padStart(2, '0')}"
    }

internal fun lmsInboxTimelineDates(timeline: List<LmsInboxMessage>): List<LocalDate?> {
    var previousDate: LocalDate? = null
    return timeline.map { message ->
        val date = parseInboxSeoulDateTime(message.sentAt)?.date
        when {
            date == null || date == previousDate -> null
            else -> {
                previousDate = date
                date
            }
        }
    }
}

data class LmsArchivePreview(val entries: List<String>, val totalEntries: Int)

@Serializable
data class LmsInboxRecipient(val id: Long, val name: String, val isSelf: Boolean = false)

enum class LmsRecipientRole(val contextSuffix: String) { Teachers("teachers"), Students("students") }

data class LmsCourseRecipientPage(val entries: List<LmsInboxRecipient>, val nextPage: String?)

data class LmsInboxMessageRemoval(val conversationEmpty: Boolean, val cacheUpdated: Boolean)

data class LmsInboxDraft(
    val conversationId: Long?, val courseId: Int?, val recipients: List<LmsInboxRecipient>,
    val subject: String, val body: String, val files: List<PortalReportFile>,
    val sendIndividually: Boolean = false,
)

class LmsInboxConversationMissing : IllegalArgumentException("학교 LMS에서 삭제된 대화예요.")

class LmsSendUnconfirmed : IllegalArgumentException("전송 결과를 확인하지 못했어요. 보낸 쪽지가 있는지 학교 LMS에서 먼저 확인해주세요.")
