package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.LocalReferenceLinkHandler
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.model.MarkdownDimens
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import io.ktor.http.Url
import kr.ac.kongju.knupick.data.ChatDetailTarget
import kr.ac.kongju.knupick.data.chatDetailTarget
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

internal val LocalChatDetailButtons = staticCompositionLocalOf { false }

internal data class ChatDetailLink(val url: String, val title: String) {
    val target: ChatDetailTarget? get() = chatDetailTarget(url)
}

internal fun chatDetailLinks(
    content: String, node: ASTNode, reference: (String) -> String? = { null },
): Map<Int, ChatDetailLink> = buildMap {
    fun add(node: ASTNode, url: String?, title: String?) {
        if (url == null || title.isNullOrBlank() || !url.startsWith("https://", true) && !url.startsWith("http://", true)) return
        val parsed = runCatching { Url(url) }.getOrNull() ?: return
        if (parsed.host.isNotBlank() && parsed.user == null && parsed.password == null) {
            put(node.startOffset, ChatDetailLink(url, title))
        }
    }
    fun visit(node: ASTNode) {
        fun childText(type: IElementType) =
            node.findChildOfType(type)?.getUnescapedTextInNode(content)
        when (node.type) {
            MarkdownElementTypes.IMAGE, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.CODE_SPAN,
            MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.LINK_DEFINITION -> return
            MarkdownElementTypes.INLINE_LINK -> {
                val url = childText(MarkdownElementTypes.LINK_DESTINATION)?.removeSurrounding("<", ">")
                add(node, url, childText(MarkdownElementTypes.LINK_TEXT)?.removeSurrounding("[", "]"))
            }
            MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
                val label = childText(MarkdownElementTypes.LINK_LABEL) ?: return
                add(node, reference(label), (childText(MarkdownElementTypes.LINK_TEXT) ?: label).removeSurrounding("[", "]"))
            }
            MarkdownElementTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK -> {
                val url = node.getUnescapedTextInNode(content).removeSurrounding("<", ">")
                add(node, url, url)
            }
            else -> node.children.forEach(::visit)
        }
    }
    visit(node)
}

private fun detailTag(offset: Int) = "knu-detail-$offset"
private val buttonPadding = 4.dp
private val verticalPadding = 1.dp
private val documentSize = 13.dp
private val arrowSize = 11.dp
private const val documentIcon = "detail-document"
private const val linkIcon = "detail-link"
private const val arrowIcon = "detail-arrow"

@Composable
internal fun WithChatDetailButtons(
    model: MarkdownComponentModel,
    style: TextStyle,
    table: Boolean = false,
    content: @Composable (TextStyle) -> Unit,
) {
    if (!LocalChatDetailButtons.current) {
        content(style)
        return
    }
    val references = LocalReferenceLinkHandler.current
    val links = remember(model.content, model.node, references) {
        chatDetailLinks(model.content, model.node, references::find)
    }
    if (links.isEmpty()) {
        content(style)
        return
    }

    BoxWithConstraints {
        val dimensions = LocalMarkdownDimens.current
        // Make room for the inline button in a table even when the table has to scroll horizontally.
        val cellWidth = maxOf(dimensions.tableCellWidth, 128.dp)
        val available = when {
            table -> cellWidth - dimensions.tableCellPadding * 2
            maxWidth == Dp.Infinity -> 240.dp
            else -> maxWidth
        }
        if (available < 52.dp) {
            content(style)
            return@BoxWithConstraints
        }
        val labelStyle = style.copy(color = Ink, fontWeight = FontWeight.Medium,
            lineHeight = TextUnit.Unspecified, textDecoration = TextDecoration.None)
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val handler = LocalUriHandler.current
        val (buttons, needsNaturalLineHeight) = remember(links, available, style, labelStyle, density, measurer, handler) {
            val document = with(density) { documentSize.toSp() }
                .let { Placeholder(it, it, PlaceholderVerticalAlign.TextCenter) }
            val arrow = with(density) { arrowSize.toSp() }
                .let { Placeholder(it, it, PlaceholderVerticalAlign.TextCenter) }
            val icons = mapOf(
                documentIcon to InlineTextContent(document) { PickIcon(1, Modifier.fillMaxSize()) },
                linkIcon to InlineTextContent(document) { PickIcon(LinkIcon, Modifier.fillMaxSize()) },
                arrowIcon to InlineTextContent(arrow) { PickIcon(9, Modifier.fillMaxSize().rotate(-90f)) },
            )
            var needsNaturalLineHeight = false
            val buttons = with(density) {
                val widthPadding = buttonPadding.roundToPx() * 2
                val heightPadding = verticalPadding.roundToPx() * 2
                val labelWidth = (available.roundToPx() - widthPadding).coerceAtLeast(1)
                links.map { (offset, link) ->
                    val text = buildAnnotatedString {
                        appendInlineContent(if (link.target == null) linkIcon else documentIcon)
                        append('\u202F')
                        append(link.title)
                        append('\u202F')
                        appendInlineContent(arrowIcon)
                    }
                    val layout = measurer.measure(text, style = labelStyle, placeholders = listOf(
                        AnnotatedString.Range(document, 0, 1),
                        AnnotatedString.Range(arrow, text.length - 1, text.length),
                    ), constraints = Constraints(maxWidth = labelWidth))
                    val width = layout.size.width + widthPadding
                    val height = layout.size.height + heightPadding
                    // A fixed paragraph line height can make an inline button overlap its neighbors.
                    if (layout.lineCount > 1 || (style.lineHeight.isSpecified && height > style.lineHeight.toPx())) {
                        needsNaturalLineHeight = true
                    }
                    detailTag(offset) to InlineTextContent(
                        Placeholder(width.toSp(), height.toSp(), PlaceholderVerticalAlign.Center),
                    ) {
                        ChatDetailButton(link, labelStyle, layout, icons) { handler.openUri(link.url) }
                    }
                }.toMap()
            }
            buttons to needsNaturalLineHeight
        }
        val previousAnnotator = LocalMarkdownAnnotator.current
        val annotator = remember(links, previousAnnotator) {
            markdownAnnotator(config = previousAnnotator.config) { source, node ->
                val link = links[node.startOffset]?.takeIf { node.type in chatLinkTypes }
                if (link == null) previousAnnotator.annotate?.invoke(this, source, node) ?: false
                else {
                    appendInlineContent(detailTag(node.startOffset), link.title)
                    true
                }
            }
        }
        val inherited = LocalMarkdownInlineContent.current.inlineContent
        val inline = markdownInlineContent(remember(inherited, buttons) { inherited + buttons })
        val sizedTable = remember(dimensions, table, cellWidth) {
            if (table) object : MarkdownDimens by dimensions {
                override val tableCellWidth = cellWidth
            } else dimensions
        }
        CompositionLocalProvider(
            LocalMarkdownAnnotator provides annotator,
            LocalMarkdownInlineContent provides inline,
            LocalMarkdownDimens provides sizedTable,
        ) {
            content(if (needsNaturalLineHeight) style.copy(lineHeight = TextUnit.Unspecified) else style)
        }
    }
}

@Composable
private fun ChatDetailButton(
    link: ChatDetailLink,
    style: TextStyle,
    layout: TextLayoutResult,
    icons: Map<String, InlineTextContent>,
    open: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize()
            .clickable(role = Role.Button, onClickLabel = link.target?.actionLabel ?: "외부 링크 열기", onClick = open)
            .semantics { contentDescription = link.title }
            .drawWithCache {
                val strokeWidth = 1.dp.toPx()
                val halfStroke = strokeWidth / 2
                val corners = PathEffect.cornerPathEffect(5.dp.toPx())
                val fill = Paint().apply {
                    color = Soft
                    pathEffect = corners
                }
                val outline = Paint().apply {
                    color = Blue.copy(alpha = 0.14f)
                    this.style = PaintingStyle.Stroke
                    this.strokeWidth = strokeWidth
                    pathEffect = corners
                }
                val horizontal = buttonPadding.roundToPx()
                val vertical = verticalPadding.roundToPx()
                var path = Path()
                // Join adjacent line backgrounds into one outline with no seams between lines.
                for (line in 0 until layout.lineCount) {
                    val left = (layout.getLineLeft(line) + halfStroke).coerceAtLeast(halfStroke)
                    val right = (layout.getLineRight(line) + horizontal * 2 - halfStroke).coerceAtMost(size.width - halfStroke)
                    val top = if (line == 0) halfStroke else layout.getLineTop(line) + vertical
                    val bottom = if (line == layout.lineCount - 1) size.height - halfStroke else layout.getLineBottom(line) + vertical
                    val segment = Path().apply { addRect(Rect(left, top, right, bottom)) }
                    path = if (line == 0) segment else Path.combine(PathOperation.Union, path, segment)
                }
                onDrawBehind {
                    drawIntoCanvas { canvas ->
                        canvas.drawPath(path, fill)
                        canvas.drawPath(path, outline)
                    }
                }
            }
            .padding(horizontal = buttonPadding, vertical = verticalPadding),
    ) {
        CompositionLocalProvider(LocalContentColor provides Blue) {
            BasicText(layout.layoutInput.text, Modifier.clearAndSetSemantics { }, style = style, inlineContent = icons)
        }
    }
}

private val chatLinkTypes = setOf(MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK,
    MarkdownElementTypes.SHORT_REFERENCE_LINK, MarkdownElementTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK)
