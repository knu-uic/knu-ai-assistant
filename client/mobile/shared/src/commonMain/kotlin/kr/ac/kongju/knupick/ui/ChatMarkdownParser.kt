package kr.ac.kongju.knupick.ui

import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.parseMarkdown
import kr.ac.kongju.knupick.data.chatAssignmentTarget
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode

private val strongBeforeHangul =
    Regex("""(?<![\\*])\*\*(?![\s*])([^*\r\n`\\<>\[\]]+?)(?<!\s)\*\*(?=[\u1100-\u11FF\u3130-\u318F\uAC00-\uD7A3])""")
private val punctuationAroundContent = Regex("""([\p{P}\p{S}]*)(.*?)([\p{P}\p{S}]+)""")
private val literalMarkup = setOf(
    MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE,
    MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.LINK_DEFINITION,
)
private val protectedMarkup = literalMarkup + MarkdownElementTypes.STRONG
private val nestedAssignmentLink = Regex(
    """(?<!!)\[?(\[(?:\\[^\r\n]|[^\[\]\\\r\n])+\]\((https://[^\s)]+)\))\]\(knu-task:[^\s)]+\)""",
    RegexOption.IGNORE_CASE,
)

internal fun parseChatMarkdown(source: String): State {
    val original = parseMarkdown(source)
    if (original !is State.Success) return original
    val repairs = nestedAssignmentLink.findAll(source).mapNotNull { match ->
        if (chatAssignmentTarget(match.groupValues[2]) == null ||
            original.node.overlapsMarkup(match.range, literalMarkup + MarkdownElementTypes.IMAGE)) null
        else match.range to match.groupValues[1]
    }.toList()
    val text = replaceRanges(source, repairs)
    val parsed = if (repairs.isEmpty()) original else parseMarkdown(text)
    if (parsed !is State.Success || "**" !in text) return parsed

    val replacements = strongBeforeHangul.findAll(text).mapNotNull { match ->
        val (before, body, after) = punctuationAroundContent.matchEntire(match.groupValues[1])?.destructured
            ?: return@mapNotNull null
        if (body.isBlank() || body.first().isWhitespace() || body.last().isWhitespace() ||
            parsed.node.overlapsMarkup(match.range, protectedMarkup)) return@mapNotNull null
        // Keep the Korean suffix attached to the quote or bracket. Delimiters then close before punctuation.
        match.range to "$before**$body**$after"
    }.toList()
    if (replacements.isEmpty()) return parsed

    return parseMarkdown(replaceRanges(text, replacements))
}

private fun replaceRanges(text: String, replacements: List<Pair<IntRange, String>>): String {
    if (replacements.isEmpty()) return text
    return buildString(text.length) {
        var offset = 0
        for ((range, replacement) in replacements) {
            append(text, offset, range.first)
            append(replacement)
            offset = range.last + 1
        }
        append(text, offset, text.length)
    }
}

private fun ASTNode.overlapsMarkup(range: IntRange, types: Set<IElementType>): Boolean {
    if (endOffset <= range.first || startOffset > range.last) return false
    return type in types || children.any { it.overlapsMarkup(range, types) }
}
