package kr.ac.kongju.knupick

import com.mikepenz.markdown.model.State
import kr.ac.kongju.knupick.data.*
import kr.ac.kongju.knupick.ui.ChatAnswerBlock
import kr.ac.kongju.knupick.ui.ChatMarkdownCache
import kr.ac.kongju.knupick.ui.ChatDetailLink
import kr.ac.kongju.knupick.ui.chatDetailLinks
import kr.ac.kongju.knupick.ui.parseChatMarkdown
import kr.ac.kongju.knupick.ui.prepare
import kotlinx.coroutines.test.runTest
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import kotlin.test.*

class AnswerContentTest {
    @Test fun canonicalImagesPreserveOrder() {
        assertEquals(listOf(AnswerPart(text="정류장\n"), AnswerPart(assetId="42", caption="위치"), AnswerPart(text="\n설명")),
            answerParts("정류장\n![위치](/api/notice-assets/42/content)\n설명"))
    }
    @Test fun arbitraryUrlsStayText() {
        for (url in listOf("https://tracker.test/img", "//tracker.test", "/api/notice-assets/0/content", "/api/notice-assets/42/content?token=secret")) {
            val value = "![x]($url)"
            assertEquals(listOf(AnswerPart(text=value)), answerParts(value))
        }
    }

    @Test fun preparedBlocksKeepTableAndReferenceLinksWithTheirSource() = runTest {
        val before = """
            ## 신청 안내

            [학교 원문][notice]

            | 항목 | 기한 |
            | --- | --- |
            | 접수 | 11월 30일 |

            [notice]: https://example.com/notice
        """.trimIndent()
        val answer = "$before\n\n![위치](/api/notice-assets/42/content)\n\n마무리"
        val blocks = ChatMarkdownCache().prepare(answerParts(answer))
        val figure = blocks.indexOfFirst { it is ChatAnswerBlock.Image }
        assertTrue(figure > 0 && figure < blocks.lastIndex)
        assertEquals("42", (blocks[figure] as ChatAnswerBlock.Image).part.assetId)
        val opening = blocks.take(figure).filterIsInstance<ChatAnswerBlock.Markdown>()
        assertTrue(opening.size > 1)
        val parsed = assertIs<State.Success>(opening.first().state)
        assertTrue(opening.all { it.state === parsed })
        assertEquals("https://example.com/notice", parsed.referenceLinkHandler.find("[notice]"))
        assertTrue(opening.flatMap { it.nodes.orEmpty() }.any { it.type == GFMElementTypes.TABLE })
    }

    @Test fun quotedBoldRendersWhenFollowedByKoreanSuffix() {
        val answer = "예시는 **\"한 문장\"**입니다. **항목(3개)**가 있습니다."
        val parsed = assertIs<State.Success>(parseChatMarkdown(answer))
        assertEquals("예시는 \"**한 문장**\"입니다. **항목(3개**)가 있습니다.", parsed.content)
        fun ASTNode.strongText(): List<String> =
            if (type == MarkdownElementTypes.STRONG) listOf(parsed.content.substring(startOffset, endOffset))
            else children.flatMap { it.strongText() }
        assertEquals(listOf("**한 문장**", "**항목(3개**"), parsed.node.strongText())
    }

    @Test fun preservesCodeEscapesAndAlreadyValidBold() {
        val answer = """
            `**"문장"**입니다`

            ~~~markdown
            **"문장"**입니다
            ~~~

            \**"문장"**입니다. **정상**입니다.
        """.trimIndent()
        assertEquals(answer, assertIs<State.Success>(parseChatMarkdown(answer)).content)
    }

    @Test fun internalAndExternalButtonsKeepTheirExactDestinations() {
        val first = "https://knulms.kongju.ac.kr/courses/8/assignments/54#knu-pick-assignment"
        val second = first.replace("/54#", "/55#")
        val reply = """
            오늘까지 [실습 \[보고서\]]($first)를 제출하세요.

            - [정규화 연습 문제]($second) · 12월 2일
            - [지정 구글폼](https://docs.google.com/forms/d/e/test/viewform?usp=sf_link)
            - [일반 LMS 주소](${first.substringBefore('#')})
            - <https://forms.gle/example>
            - https://example.com/notice
            - [신청서][form]

            [form]: https://forms.gle/verified

            `[예시]($first)`
        """.trimIndent()
        val parsed = assertIs<State.Success>(parseChatMarkdown(reply))
        assertEquals(reply, parsed.content)
        assertEquals(
            listOf(ChatDetailLink(first, "실습 [보고서]"), ChatDetailLink(second, "정규화 연습 문제"),
                ChatDetailLink("https://docs.google.com/forms/d/e/test/viewform?usp=sf_link", "지정 구글폼"),
                ChatDetailLink(first.substringBefore('#'), "일반 LMS 주소"),
                ChatDetailLink("https://forms.gle/example", "https://forms.gle/example"),
                ChatDetailLink("https://example.com/notice", "https://example.com/notice"),
                ChatDetailLink("https://forms.gle/verified", "신청서")),
            chatDetailLinks(parsed.content, parsed.node, parsed.referenceLinkHandler::find).values.toList(),
        )
    }

    @Test fun savedNestedAndUnmatchedAssignmentLinksStillRenderAsButtons() {
        val url = "https://knulms.kongju.ac.kr/courses/8/assignments/54#knu-pick-assignment"
        val valid = "[\\[필수\\] 자료구조 실습]($url)"
        val nested = "[$valid](knu-task:8-54)"
        val unmatched = "$valid](knu-task:8-54)"
        val reply = "- **$nested** · 금요일\n- $unmatched\n\n`$nested` `$unmatched`"
        val parsed = assertIs<State.Success>(parseChatMarkdown(reply))
        assertEquals("- **$valid** · 금요일\n- $valid\n\n`$nested` `$unmatched`", parsed.content)
        assertEquals(List(2) { ChatDetailLink(url, "[필수] 자료구조 실습") },
            chatDetailLinks(parsed.content, parsed.node).values.toList())
    }

    @Test fun noticeAndLectureButtonsResolveTheirExactDestinations() {
        val noticeUrl = "https://www.kongju.ac.kr/bbs/notice/123/artclView.do#knu-pick-notice-123"
        val lectureUrl = "https://knulms.kongju.ac.kr/courses/8/modules/items/55#knu-pick-lecture"
        val answer = "- [장학 공지]($noticeUrl)\n- [정규화 강의]($lectureUrl)"
        val parsed = assertIs<State.Success>(parseChatMarkdown(answer))
        val links = chatDetailLinks(parsed.content, parsed.node).values.toList()
        assertEquals(listOf(ChatDetailLink(noticeUrl, "장학 공지"), ChatDetailLink(lectureUrl, "정규화 강의")), links)
        assertEquals(ChatDetailTarget.Notice(123), chatDetailTarget(links[0].url))
        assertEquals(ChatDetailTarget.LmsItem(LmsCourseItemTarget(8, LmsCourseItemKind.Learning, 55)), chatDetailTarget(links[1].url))
        assertNull(chatDetailTarget(lectureUrl.replace("knulms.kongju.ac.kr", "example.org")))
        assertNull(chatDetailTarget(noticeUrl.replace("https://", "https://user@")))
        assertNull(chatDetailTarget(noticeUrl.substringBefore('#')))
    }
}
