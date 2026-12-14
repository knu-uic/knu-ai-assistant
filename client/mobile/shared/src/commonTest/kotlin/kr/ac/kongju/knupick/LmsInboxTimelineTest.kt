package kr.ac.kongju.knupick

import kotlinx.datetime.LocalDate
import kr.ac.kongju.knupick.data.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LmsInboxTimelineTest {
    @Test
    fun defaultsToTheLatestIncomingSenderAndUsesRecipientsForSentOnlyThreads() {
        val me = LmsInboxRecipient(1, "나", isSelf = true)
        val sender = LmsInboxRecipient(2, "정영석")
        val peer = LmsInboxRecipient(3, "이승원")
        val notice = LmsInboxMessage(1, sender.name, "원문", null, recipients = listOf(me, peer), authorId = sender.id)
        val reply = LmsInboxMessage(2, peer.name, "회신", null, recipients = listOf(me), authorId = peer.id)
        val system = notice.copy(id = 3, isSystemMessage = true)
        val conversation = LmsInboxConversation("안내", listOf(notice, reply, system), replyRecipients = listOf(sender, peer))
        assertEquals(listOf(peer), conversation.defaultReplyRecipients())
        assertEquals(listOf(sender), conversation.copy(messages = listOf(notice)).defaultReplyRecipients())
        val outgoing = reply.copy(author = me.name, authorId = me.id, isFromMe = true, recipients = listOf(peer))
        assertEquals(listOf(sender), conversation.copy(messages = listOf(notice, outgoing)).defaultReplyRecipients())
        assertEquals(listOf(peer), conversation.copy(messages = listOf(outgoing)).defaultReplyRecipients())
    }

    @Test
    fun keepsSeparatelySentMessagesWithIdenticalTextAndAttachments() {
        val me = LmsInboxRecipient(1, "나", isSelf = true)
        val student = LmsInboxRecipient(2, "학생")
        val file = LmsInboxAttachment("자료.pdf", "/files/8/download", canvasId = 8)
        val otherFile = LmsInboxAttachment("양식.pdf", "/files/9/download", canvasId = 9)
        val sameNameDifferentFile = file.copy(url = "/files/10/download", canvasId = 10)
        val first = LmsInboxMessage(2, "교수", "기말고사 안내", "2026-12-11T06:19:10Z",
            attachments = listOf(file, otherFile), recipients = listOf(me), authorId = 8)
        val second = LmsInboxMessage(3, "교수", "기말고사 안내", "2026-12-11T06:19:11Z",
            attachments = listOf(file.copy(url = "/files/8/download?location=other"), otherFile),
            recipients = listOf(me, student), authorId = 8)
        val reply = LmsInboxMessage(4, "학생", "확인했습니다", "2026-12-11T10:35:18Z",
            attachments = listOf(file), recipients = listOf(me), authorId = 9)
        val laterCopy = LmsInboxMessage(5, "교수", "기말고사 안내", "2026-12-11T11:00:00Z",
            attachments = listOf(sameNameDifferentFile), authorId = 8)
        val replyWithSameText = LmsInboxMessage(6, "학생", "기말고사 안내", "2026-12-11T11:10:00Z", authorId = 9)
        val result = lmsInboxTimeline(listOf(second, reply, first, laterCopy, reply, replyWithSameText))
        assertEquals(listOf(first, second, reply, laterCopy, replyWithSameText), result)
    }

    @Test
    fun identicalRepliesFromTheSameSenderStaySeparateEvenAtTheSameTime() {
        val me = LmsInboxRecipient(1, "나", isSelf = true)
        val sent = LmsInboxMessage(1, "보낸 사람", "ddddd", "2026-12-12T12:16:53Z",
            recipients = listOf(me), authorId = 7)
        val later = sent.copy(id = 2, sentAt = "2026-12-12T12:17:40Z")
        val simultaneous = sent.copy(id = 3, sentAt = "2026-12-12T21:17:40+09:00")
        assertEquals(listOf(sent, later, simultaneous), lmsInboxTimeline(listOf(simultaneous, later, sent, later)))
    }

    @Test
    fun schoolHeadRecognizesAnotherMessageInTheSameSecondAndIgnoresAnOlderResult() {
        val sentAt = "2026-12-12T12:17:40Z"
        val conversation = LmsInboxConversation("쪽지", listOf(LmsInboxMessage(1, "학생", "본문", sentAt)),
            schoolHead = LmsInboxHead(sentAt, 2))
        assertFalse(LmsInboxHead("2026-12-12T21:17:40+09:00", 2).isNewerThan(conversation))
        assertTrue(LmsInboxHead("2026-12-12T21:17:40+09:00", 3).isNewerThan(conversation))
        assertTrue(LmsInboxHead("2026-12-12T12:17:41Z", null).isNewerThan(conversation))
        assertFalse(LmsInboxHead("2026-12-12T12:17:39Z", 3).isNewerThan(conversation))
    }

    @Test
    fun readPreviewClearsItsBadgeWithoutOverwritingANewerMessage() {
        val before = LmsInboxEntry(1, "쪽지", "학생", "받은 쪽지", "2026-12-12T12:17:40Z", true, unreadCount = 2)
        val reply = LmsInboxMessage(2, "나", "답장", "2026-12-12T12:17:41Z", isFromMe = true)
        assertEquals(before, before.withReadMessage(reply.copy(sentAt = "2026-12-12T12:17:39Z")))
        val after = before.withReadMessage(reply)
        assertEquals("답장", after.preview)
        assertEquals(reply.sentAt, after.sentAt)
        assertTrue(after.previewIsFromMe)
        assertFalse(after.unread)
        assertNull(after.unreadCount)
    }

    @Test
    fun formatsDateDividerAndBubbleTimeInKoreanStandardTime() {
        assertEquals("2026년 11월 3일", formatInboxDateDivider(LocalDate(2026, 11, 3)))
        assertEquals("오전 12:00", formatInboxMessageTime("2026-12-10T15:00:00Z"))
        assertEquals("오전 9:05", formatInboxMessageTime("2026-12-11T00:05:00Z"))
        assertEquals("오전 11:00", formatInboxMessageTime("2026-12-11T02:00:00Z"))
        assertEquals("오후 12:00", formatInboxMessageTime("2026-12-11T03:00:00Z"))
        assertEquals("오후 7:00", formatInboxMessageTime("2026-12-11T10:00:00Z"))
        assertEquals("오후 11:30", formatInboxMessageTime("2026-12-11T14:30:00Z"))
        assertEquals("2026-12-11 19:00", formatInboxFullDateTime("2026-12-11T10:00:00Z"))
        assertNull(formatInboxMessageTime("not-a-timestamp"))

        fun timed(id: Long, at: String?) = LmsInboxMessage(id, "보낸 사람", "내용", at)
        assertEquals(
            listOf(LocalDate(2026, 12, 11), null),
            lmsInboxTimelineDates(listOf(timed(1, "2026-12-11T01:00:00Z"), timed(2, "2026-12-11T10:00:00Z"))),
        )
        assertEquals(
            listOf(LocalDate(2025, 12, 31), null, LocalDate(2026, 1, 1), LocalDate(2026, 11, 3)),
            lmsInboxTimelineDates(
                listOf(
                    timed(1, "2025-12-31T01:00:00Z"),
                    timed(2, "2025-12-31T14:59:00Z"),
                    timed(3, "2025-12-31T15:00:00Z"),
                    timed(4, "2026-11-03T10:00:00Z"),
                ),
            ),
        )
        assertEquals(
            listOf(null, LocalDate(2026, 11, 2), null, LocalDate(2026, 11, 3)),
            lmsInboxTimelineDates(
                listOf(
                    timed(1, null),
                    timed(2, "2026-11-02T14:59:00Z"),
                    timed(3, null),
                    timed(4, "2026-11-02T15:00:00Z"),
                ),
            ),
        )
    }

    @Test
    fun formatsInboxListSubjectAndPreviewWithSender() {
        assertEquals("제목 없는 쪽지", lmsInboxSubject(""))
        assertEquals("기말고사 안내", lmsInboxSubject("기말고사 안내"))
        assertEquals("[창의적문제해결 02분반] 기말고사 안내", lmsInboxTitle("기말고사 안내", "창의적문제해결 02분반"))
        assertNull(formatInboxAuthorName(null))
        assertNull(formatInboxAuthorName("   "))
        assertEquals("심원보", formatInboxAuthorName("심원보(20230001)"))
        assertEquals("(안내)", formatInboxAuthorName("(안내)"))

        val base = LmsInboxEntry(1L, "안내", "서영정, 이승원", "과제 확인 부탁드립니다.", "2026-12-12T09:00:00Z", false)
        assertEquals("나: 과제 확인 부탁드립니다.", lmsInboxPreviewText(base.copy(previewIsFromMe = true, previewAuthor = "서영정")))
        assertEquals("서영정: 과제 확인 부탁드립니다.", lmsInboxPreviewText(base.copy(previewAuthor = "서영정(교수)")))
        assertEquals("과제 확인 부탁드립니다.", lmsInboxPreviewText(base.copy(previewAuthor = null)))
        assertEquals("", lmsInboxPreviewText(base.copy(preview = "   ", previewAuthor = "서영정")))
    }
}
