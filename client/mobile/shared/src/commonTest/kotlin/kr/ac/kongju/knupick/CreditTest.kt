package kr.ac.kongju.knupick

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kr.ac.kongju.knupick.data.parseCredits
import kotlin.test.*

class CreditTest {
    @Test fun surplusCreditsWithPortalAnnotationHaveNoDeficitAndFullProgress() {
        val row = parseCredits(Json.parseToJsonElement(
            """{"교양":{"계":{"기준":36,"취득":"37(-1)"}}}"""
        ).jsonObject).single()
        assertEquals("교양 · 계", row.label)
        assertEquals("37(-1)", row.taken)
        assertEquals("0", row.deficit)
        assertEquals(1f, row.progress)
    }

    @Test fun annotatedAndPlainCreditsUseTheMainAmountWithoutApplyingAnnotationAgain() {
        data class Case(val standard: String, val taken: String, val deficit: String, val progress: Float)
        val cases = listOf(
            Case("36", "35(-1)", "1", 35f / 36f),
            Case("36", "36(0)", "0", 1f),
            Case("36", "37(+1)", "0", 1f),
            Case(" 36 (0) ", " 34.5 (-1.5) ", "1.5", 34.5f / 36f),
            Case("36", "35", "1", 35f / 36f),
            Case("36", "0", "36", 0f)
        )
        cases.forEach { (standard, taken, deficit, progress) ->
            val row = parseCredits(Json.parseToJsonElement(
                """{"교양":{"기준":"$standard","취득":"$taken"}}"""
            ).jsonObject).single()
            assertEquals(deficit, row.deficit, "$standard / $taken")
            assertEquals(progress, row.progress)
        }
    }

    @Test fun unavailableAmountsDoNotInventMissingCreditsOrProgress() {
        val rows = parseCredits(Json.parseToJsonElement(
            """{"미확인":{"기준":36,"취득":"-"},"기준없음":{"기준":0,"취득":3}}"""
        ).jsonObject)
        assertEquals("-", rows[0].deficit)
        assertNull(rows[0].progress)
        assertEquals("0", rows[1].deficit)
        assertNull(rows[1].progress)
        assertTrue(parseCredits(null).isEmpty())
    }
}
