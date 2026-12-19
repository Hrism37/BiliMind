package com.bilimind.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.ReaderTokens
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape

/**
 * 轻量 Markdown 正文渲染组件（AI 回答 / 总结正文共用）。
 *
 * 设计取舍：
 * - 字体/间距沿用阅读器 Token（17sp / 28sp / 段落间距 16dp），标题用 `titleLarge/Medium/Small`
 *   并加 `semantics { heading() }`，保持文章式排版，不套气泡；
 * - 行内 `**粗体**`、`*斜体*`、`` `代码` ``、`[链接](url)` 转成 AnnotatedString SpanStyle；
 *   链接用 `LinkAnnotation.Url`（只对 http/https/mailto/tel 生效，避免未知 scheme 点开崩溃）；
 * - 代码块用等宽字体 + `surfaceMuted` 圆角底 + 横向滚动（长行不折行）；
 * - 列表用悬挂缩进，引用用 2dp 左竖线，分隔线复用 [HairlineDivider]；
 * - 解析在 [remember] 中缓存，流式文本每次追加只重解析当前文本；解析器对半截输入容错（见
 *   [MarkdownParser]），任何前缀都不会抛异常；
 * - 默认可选中性由调用方控制（`SelectionContainer` 外层），`selectable = true` 时组件自己包一层
 *   （注意不要在外层已经是 `SelectionContainer` 的总结页重复包裹）。
 *
 * @param text Markdown 原文（可为流式半截文本）
 * @param modifier 作用于根组件
 * @param color 正文文字颜色，默认 `textPrimary`
 * @param selectable 是否在组件内部包一层 `SelectionContainer`
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalBiliMindExtra.current.textPrimary,
    selectable: Boolean = false,
) {
    val blocks = remember(text) { MarkdownParser.parse(text) }
    if (blocks.isEmpty()) return
    val content: @Composable () -> Unit = {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            blocks.forEach { block ->
                MarkdownBlockContent(block = block, color = color)
            }
        }
    }
    if (selectable) {
        SelectionContainer { content() }
    } else {
        content()
    }
}

@Composable
private fun MarkdownBlockContent(block: MarkdownBlock, color: Color) {
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = ReaderTokens.bodySize,
        lineHeight = ReaderTokens.bodyLineHeight,
    )
    when (block) {
        is MarkdownBlock.Heading -> {
            val headingStyle = when (block.level) {
                1 -> MaterialTheme.typography.titleLarge
                2 -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleSmall
            }.copy(fontWeight = FontWeight.SemiBold)
            InlineMarkdownText(
                text = block.text,
                style = headingStyle,
                color = color,
                modifier = Modifier.semantics { heading() },
            )
        }

        is MarkdownBlock.Paragraph -> {
            InlineMarkdownText(
                text = block.text,
                style = bodyStyle,
                color = color,
            )
        }

        is MarkdownBlock.CodeBlock -> {
            CodeBlockView(block = block, color = color)
        }

        is MarkdownBlock.UnorderedList -> {
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                block.items.forEach { item ->
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                        Text(
                            text = "•",
                            modifier = Modifier.width(18.dp),
                            style = bodyStyle,
                            color = LocalBiliMindExtra.current.textSecondary,
                        )
                        InlineMarkdownText(
                            text = item,
                            style = bodyStyle,
                            color = color,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        is MarkdownBlock.OrderedList -> {
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                block.items.forEachIndexed { index, item ->
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                        Text(
                            text = (block.start + index).toString() + ".",
                            modifier = Modifier.widthIn(min = 22.dp),
                            style = bodyStyle,
                            color = LocalBiliMindExtra.current.textSecondary,
                        )
                        InlineMarkdownText(
                            text = item,
                            style = bodyStyle,
                            color = color,
                            modifier = Modifier.weight(1f).padding(start = Space.xs),
                        )
                    }
                }
            }
        }

        is MarkdownBlock.Quote -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(LocalBiliMindExtra.current.hairline),
                )
                InlineMarkdownText(
                    text = block.lines.joinToString("\n"),
                    style = bodyStyle,
                    color = LocalBiliMindExtra.current.textSecondary,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = Space.sm),
                )
            }
        }

        MarkdownBlock.HorizontalRule -> {
            HairlineDivider()
        }
    }
}

@Composable
private fun CodeBlockView(block: MarkdownBlock.CodeBlock, color: Color) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(extra.surfaceMuted, VariableCornerShape(Radius.md))
            .padding(Space.md),
    ) {
        if (block.language.isNotBlank()) {
            Text(
                text = block.language,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
                modifier = Modifier.padding(bottom = Space.xs),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            Text(
                text = block.code,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                ),
                color = color,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun InlineMarkdownText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBackground = extra.surfaceMuted
    val annotated = remember(text, color, linkColor, codeBackground) {
        buildAnnotatedString {
            appendInlines(
                nodes = MarkdownInlineParser.parse(text),
                textColor = color,
                linkColor = linkColor,
                codeBackground = codeBackground,
            )
        }
    }
    Text(
        text = annotated,
        modifier = modifier,
        style = style,
        color = color,
    )
}

private fun AnnotatedString.Builder.appendInlines(
    nodes: List<MarkdownInline>,
    textColor: Color,
    linkColor: Color,
    codeBackground: Color,
) {
    nodes.forEach { node ->
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInlines(node.children, textColor, linkColor, codeBackground)
            }
            is MarkdownInline.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlines(node.children, textColor, linkColor, codeBackground)
            }
            is MarkdownInline.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                    color = textColor,
                ),
            ) {
                append(node.text)
            }
            is MarkdownInline.Link -> appendLink(node = node, linkColor = linkColor)
        }
    }
}

private fun AnnotatedString.Builder.appendLink(node: MarkdownInline.Link, linkColor: Color) {
    val style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
    if (isOpenableUrl(node.url)) {
        withLink(LinkAnnotation.Url(node.url, TextLinkStyles(style))) {
            append(node.label)
        }
    } else {
        // 未知 scheme 或相对路径：只展示可读文本，不做可点击链接，避免打开时崩溃。
        withStyle(style) { append(node.label) }
    }
}

private fun isOpenableUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("mailto:") ||
        lower.startsWith("tel:")
}
