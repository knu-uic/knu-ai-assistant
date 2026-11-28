package kr.ac.kongju.knupick

import kr.ac.kongju.knupick.data.LlmAccount
import kr.ac.kongju.knupick.ui.personalAiAccountNames
import kotlin.test.Test
import kotlin.test.assertEquals

class PersonalAiAccountNamesTest {
    @Test fun labelsDistinguishAccountsWithTheSameProvider() {
        val accounts = listOf(
            LlmAccount("1", "openai-codex", "first@example.test"),
            LlmAccount("2", "openai-codex", "second@example.test"),
            LlmAccount("3", "openai-codex", "OpenAI Codex"),
            LlmAccount("4", "openai-codex", "  "),
            LlmAccount("5", "openai", "OpenAI API"),
            LlmAccount("6", "openai", "OpenAI API"),
            LlmAccount("7", "google", "workspace"),
            LlmAccount("8", "google", "Workspace"),
        )

        assertEquals(mapOf(
            "1" to "first@example.test", "2" to "second@example.test", "3" to "3번 계정", "4" to "4번 계정",
            "5" to "1번 계정", "6" to "2번 계정", "7" to "workspace · 1번 계정", "8" to "Workspace · 2번 계정",
        ), personalAiAccountNames(accounts))
    }
}
