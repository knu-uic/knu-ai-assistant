package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.LmsInboxRecipient
import kr.ac.kongju.knupick.data.lmsRecipientTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LmsInboxRecipientLabelTest {
    @Test
    fun distinguishesDirectDeliveryFromUnknownAndSummarizesLargeAudiences() {
        val me = LmsInboxRecipient(1, "나", isSelf = true)
        val teacher = LmsInboxRecipient(2, "서영정")
        assertNull(lmsRecipientTag(null))
        assertEquals("나", lmsRecipientTag(listOf(me)))
        assertEquals("나, 서영정", lmsRecipientTag(listOf(me, teacher)))
        val students = List(30) { LmsInboxRecipient(it + 3L, "학생 ${it + 1}") }
        assertEquals("나, 서영정 외 30명", lmsRecipientTag(listOf(me, teacher) + students))
    }
}
