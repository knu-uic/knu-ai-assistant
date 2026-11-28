package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHeader
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.utils.resolveImageAlt
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kr.ac.kongju.knupick.data.AnswerPart

private fun detailHeading(style: (MarkdownTypography) -> TextStyle, setext: Boolean = false): MarkdownComponent = { heading ->
    WithChatDetailButtons(heading, style(heading.typography)) { textStyle ->
        val childType = if (setext) MarkdownTokenTypes.SETEXT_CONTENT else MarkdownTokenTypes.ATX_CONTENT
        MarkdownHeader(heading.content, heading.node, textStyle, childType)
    }
}

private val chatMarkdownComponents = markdownComponents(
    checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
    heading1 = detailHeading({ it.h1 }),
    heading2 = detailHeading({ it.h2 }),
    heading3 = detailHeading({ it.h3 }),
    heading4 = detailHeading({ it.h4 }),
    heading5 = detailHeading({ it.h5 }),
    heading6 = detailHeading({ it.h6 }),
    setextHeading1 = detailHeading({ it.h1 }, setext = true),
    setextHeading2 = detailHeading({ it.h2 }, setext = true),
    paragraph = { paragraph ->
        WithChatDetailButtons(paragraph, paragraph.typography.paragraph) { style ->
            val settings = annotatorSettings()
            val text = remember(paragraph.content, paragraph.node, settings) {
                buildAnnotatedString { buildMarkdownAnnotatedString(paragraph.content, paragraph.node, settings) }
            }
            // Chat renders trusted images as separate answer blocks.
            BasicText(text = text, style = style,
                inlineContent = LocalMarkdownInlineContent.current.inlineContent)
        }
    },
    table = { table ->
        WithChatDetailButtons(table, table.typography.table, table = true) { textStyle ->
            MarkdownTable(
                content = table.content, node = table.node, style = textStyle,
                headerBlock = { content, header, width, style ->
                    MarkdownTableHeader(content, header, width, style, maxLines = Int.MAX_VALUE)
                },
                rowBlock = { content, row, width, style ->
                    MarkdownTableRow(content, row, width, style, verticalAlignment = Alignment.Top, maxLines = Int.MAX_VALUE)
                },
            )
        }
    },
)

@Composable
internal fun ChatMarkdown(
    text: String, openUrl: (String) -> Unit, modifier: Modifier = Modifier,
    compact: Boolean = false, cache: ChatMarkdownCache? = null, detailButtons: Boolean = false,
) {
    val state = if (cache != null) {
        var parsed by remember(cache, text) { mutableStateOf(cache[text]) }
        LaunchedEffect(cache, text) {
            if (parsed == null) {
                parsed = cache.load(text)
            }
        }
        parsed
    } else {
        val latestText by rememberUpdatedState(text)
        var parsed by remember { mutableStateOf<State?>(null) }
        LaunchedEffect(Unit) {
            snapshotFlow { latestText }.conflate().collect { value ->
                parsed = withContext(Dispatchers.Default) { parseChatMarkdown(value) }
            }
        }
        parsed
    }
    if (state != null) ChatMarkdownContent(text, state, openUrl, modifier, compact, detailButtons = detailButtons)
}

internal sealed interface ChatAnswerBlock {
    data class Markdown(val text: String, val state: State, val nodes: List<ASTNode>? = null) : ChatAnswerBlock
    data class Image(val part: AnswerPart) : ChatAnswerBlock
}

internal suspend fun ChatMarkdownCache.prepare(parts: List<AnswerPart>): List<ChatAnswerBlock> = buildList {
    for (part in parts) {
        val text = part.text
        if (text == null) {
            add(ChatAnswerBlock.Image(part))
        } else if (text.isNotBlank()) {
            val parsed = load(text)
            if (parsed is State.Success) {
                parsed.node.children.chunked(3).forEach { nodes ->
                    add(ChatAnswerBlock.Markdown(text, parsed, nodes))
                }
            } else add(ChatAnswerBlock.Markdown(text, parsed))
        }
    }
}

@Composable
internal fun ChatMarkdownContent(
    text: String, state: State, openUrl: (String) -> Unit, modifier: Modifier = Modifier,
    compact: Boolean = false, nodes: List<ASTNode>? = null, detailButtons: Boolean = false,
) {
    val density = LocalDensity.current
    val bodyMedium = MaterialTheme.typography.bodyMedium
    val body = remember(bodyMedium, compact) {
        bodyMedium.copy(
            color = Ink, fontSize = if (compact) 12.sp else 14.sp, lineHeight = if (compact) 19.sp else 23.sp,
        )
    }
    val heading = remember(body) { body.copy(fontWeight = FontWeight.Bold) }
    val minColumnWidth = remember(density) { with(density) { 48.sp.toDp() }.coerceAtLeast(48.dp) }
    val uriHandler = remember(openUrl) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("https://", ignoreCase = true) || uri.startsWith("http://", ignoreCase = true)) openUrl(uri)
            }
        }
    }
    // Answer attachments are resolved by the KNU API. Render other image markup as alt text.
    val annotator = remember {
        markdownAnnotator { source, node ->
            if (node.type == MarkdownElementTypes.IMAGE) {
                append(node.resolveImageAlt(source).orEmpty())
                true
            } else false
        }
    }
    CompositionLocalProvider(LocalUriHandler provides uriHandler, LocalChatDetailButtons provides detailButtons) {
        Markdown(
            state = state,
            modifier = modifier.fillMaxWidth(),
            colors = markdownColor(text = Ink),
            dimens = markdownDimens(tableCellWidth = minColumnWidth, tableCellPadding = 4.dp),
            typography = markdownTypography(
                h1 = heading.copy(fontSize = if (compact) 15.sp else 19.sp),
                h2 = heading.copy(fontSize = if (compact) 14.sp else 17.sp),
                h3 = heading.copy(fontSize = if (compact) 13.sp else 15.sp),
                h4 = heading, h5 = heading, h6 = heading,
                text = body, paragraph = body, list = body, bullet = body, ordered = body,
                table = body.copy(fontSize = 12.sp, lineHeight = 17.sp),
                textLink = TextLinkStyles(body.copy(color = Blue, textDecoration = TextDecoration.Underline).toSpanStyle()),
            ),
            annotator = annotator,
            components = chatMarkdownComponents,
            animations = markdownAnimations(animateTextSize = { this }),
            success = { parsed, components, contentModifier ->
                Column(contentModifier) {
                    (nodes ?: parsed.node.children).forEach { node ->
                        MarkdownElement(node, components, parsed.content)
                    }
                }
            },
            error = { Text(text, style = body) },
        )
    }
}

/** Holds recently visible answers across LazyColumn item disposal. */
internal class ChatMarkdownCache {
    private val entries = LinkedHashMap<String, State>()
    private var characters = 0

    operator fun get(text: String): State? {
        val state = entries.remove(text) ?: return null
        entries[text] = state
        return state
    }

    suspend fun load(text: String): State {
        get(text)?.let { return it }
        val state = withContext(Dispatchers.Default) { parseChatMarkdown(text) }
        if (entries.containsKey(text)) return entries.getValue(text)
        entries[text] = state
        characters += text.length
        while (entries.size > 1 && (entries.size > 64 || characters > 200_000)) {
            val oldest = entries.keys.first()
            entries.remove(oldest)
            characters -= oldest.length
        }
        return state
    }
}
