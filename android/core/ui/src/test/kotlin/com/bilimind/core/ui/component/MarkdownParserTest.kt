package com.bilimind.core.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MarkdownParser] / [MarkdownInlineParser] 的纯 JVM 单测。
 *
 * 覆盖：常见块级语法、行内语法、嵌套强调、转义、CRLF、以及「流式半截输入」容错
 * （未闭合代码围栏 / 粗体 / 斜体 / 反引号 / 链接必须不抛异常且不吞字）。
 */
class MarkdownParserTest {

    // --- 块级语法 --------------------------------------------------------------

    @Test
    fun headings_and_paragraph() {
        val blocks = MarkdownParser.parse(
            "# 一级\n## 二级\n### 三级\n#### 四级\n\n正文第一行\n正文第二行",
        )
        assertEquals(
            listOf(
                MarkdownBlock.Heading(level = 1, text = "一级"),
                MarkdownBlock.Heading(level = 2, text = "二级"),
                MarkdownBlock.Heading(level = 3, text = "三级"),
                MarkdownBlock.Heading(level = 4, text = "四级"),
                MarkdownBlock.Paragraph(text = "正文第一行\n正文第二行"),
            ),
            blocks,
        )
    }

    @Test
    fun paragraph_stops_at_heading_without_blank_line() {
        val blocks = MarkdownParser.parse("普通段落\n## 新章节")
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph(text = "普通段落"),
                MarkdownBlock.Heading(level = 2, text = "新章节"),
            ),
            blocks,
        )
    }

    @Test
    fun code_block_keeps_language_and_inner_blank_lines() {
        val blocks = MarkdownParser.parse(
            "前文\n\n```kotlin\nval a = 1\n\nprintln(a)\n```\n\n后文",
        )
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph(text = "前文"),
                MarkdownBlock.CodeBlock(language = "kotlin", code = "val a = 1\n\nprintln(a)"),
                MarkdownBlock.Paragraph(text = "后文"),
            ),
            blocks,
        )
    }

    @Test
    fun unterminated_code_fence_does_not_throw() {
        val blocks = MarkdownParser.parse("```python\nprint(1)")
        assertEquals(
            listOf(MarkdownBlock.CodeBlock(language = "python", code = "print(1)")),
            blocks,
        )
    }

    @Test
    fun fence_only_produces_no_empty_code_block() {
        assertTrue(MarkdownParser.parse("```").isEmpty())
        assertTrue(MarkdownParser.parse("```kotlin\n").isEmpty())
    }

    @Test
    fun unordered_list_with_continuation_and_loose_blank() {
        val blocks = MarkdownParser.parse("- 第一项\n  继续说明\n- 第二项\n\n- 第三项")
        assertEquals(
            listOf(
                MarkdownBlock.UnorderedList(
                    items = listOf("第一项\n继续说明", "第二项", "第三项"),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun ordered_list_keeps_start_number() {
        val blocks = MarkdownParser.parse("3. 三\n4. 四")
        assertEquals(
            listOf(MarkdownBlock.OrderedList(start = 3, items = listOf("三", "四"))),
            blocks,
        )
    }

    @Test
    fun unordered_then_ordered_are_separate_blocks() {
        val blocks = MarkdownParser.parse("- 无序\n\n1. 有序")
        assertEquals(
            listOf(
                MarkdownBlock.UnorderedList(items = listOf("无序")),
                MarkdownBlock.OrderedList(start = 1, items = listOf("有序")),
            ),
            blocks,
        )
    }

    @Test
    fun quote_groups_consecutive_lines_then_paragraph() {
        val blocks = MarkdownParser.parse("> 引用一\n> 引用二\n正文段落")
        assertEquals(
            listOf(
                MarkdownBlock.Quote(lines = listOf("引用一", "引用二")),
                MarkdownBlock.Paragraph(text = "正文段落"),
            ),
            blocks,
        )
    }

    @Test
    fun horizontal_rule_variants() {
        val blocks = MarkdownParser.parse("***\n\n___\n\n- - -\n\n---")
        assertEquals(
            listOf(
                MarkdownBlock.HorizontalRule,
                MarkdownBlock.HorizontalRule,
                MarkdownBlock.HorizontalRule,
                MarkdownBlock.HorizontalRule,
            ),
            blocks,
        )
    }

    @Test
    fun bullet_item_is_not_horizontal_rule() {
        val blocks = MarkdownParser.parse("- 普通列表项")
        assertEquals(listOf(MarkdownBlock.UnorderedList(items = listOf("普通列表项"))), blocks)
    }

    @Test
    fun crlf_and_cr_are_normalized() {
        val blocks = MarkdownParser.parse("## 标题\r\n\r\n正文")
        assertEquals(
            listOf(
                MarkdownBlock.Heading(level = 2, text = "标题"),
                MarkdownBlock.Paragraph(text = "正文"),
            ),
            blocks,
        )
    }

    @Test
    fun blank_input_returns_empty() {
        assertTrue(MarkdownParser.parse("").isEmpty())
        assertTrue(MarkdownParser.parse("   \n\t\n  ").isEmpty())
        assertTrue(MarkdownInlineParser.parse("").isEmpty())
    }

    // --- 行内语法 --------------------------------------------------------------

    @Test
    fun inline_bold_italic_code_link() {
        val nodes = MarkdownInlineParser.parse(
            "普通 **粗体** 和 *斜体* 与 `code` 和 [链接](https://example.com)",
        )
        assertEquals(
            listOf(
                MarkdownInline.Text("普通 "),
                MarkdownInline.Bold(listOf(MarkdownInline.Text("粗体"))),
                MarkdownInline.Text(" 和 "),
                MarkdownInline.Italic(listOf(MarkdownInline.Text("斜体"))),
                MarkdownInline.Text(" 与 "),
                MarkdownInline.Code("code"),
                MarkdownInline.Text(" 和 "),
                MarkdownInline.Link(label = "链接", url = "https://example.com"),
            ),
            nodes,
        )
    }

    @Test
    fun bold_can_contain_italic() {
        val nodes = MarkdownInlineParser.parse("**a *b* c**")
        assertEquals(
            listOf(
                MarkdownInline.Bold(
                    listOf(
                        MarkdownInline.Text("a "),
                        MarkdownInline.Italic(listOf(MarkdownInline.Text("b"))),
                        MarkdownInline.Text(" c"),
                    ),
                ),
            ),
            nodes,
        )
    }

    @Test
    fun code_span_does_not_parse_emphasis_inside() {
        val nodes = MarkdownInlineParser.parse("`**not bold**`")
        assertEquals(listOf(MarkdownInline.Code("**not bold**")), nodes)
    }

    @Test
    fun backslash_escape_keeps_literal_markers() {
        val nodes = MarkdownInlineParser.parse("\\*not italic\\*")
        assertEquals(listOf(MarkdownInline.Text("*not italic*")), nodes)
    }

    @Test
    fun image_is_kept_as_link_label() {
        val nodes = MarkdownInlineParser.parse("![替代文字](https://example.com/a.png)")
        assertEquals(
            listOf(MarkdownInline.Link(label = "替代文字", url = "https://example.com/a.png")),
            nodes,
        )
    }

    @Test
    fun unclosed_inline_markers_are_literal() {
        assertEquals(
            listOf(MarkdownInline.Text("**未闭合 *斜体 `代码")),
            MarkdownInlineParser.parse("**未闭合 *斜体 `代码"),
        )
        assertEquals(
            listOf(MarkdownInline.Text("[链接](")),
            MarkdownInlineParser.parse("[链接]("),
        )
    }

    @Test
    fun streaming_partial_inputs_never_throw() {
        val partials = listOf(
            "#", "# ", "# 标题", "##", "### 子节",
            "**", "***", "*", "*斜", "**粗", "`", "```", "```kotlin", "```kotlin\n",
            "[", "[链接]", "[链接](", "[链接](https://", "![图", "![图](",
            "-", "- ", "- 项", "1", "1.", "1. ", ">", "> 引", "---", "***",
            "普通 **粗体", "a *b* `c", "a [b](c", "标题\n\n", "\n\n",
        )
        partials.forEach { partial ->
            // 不抛异常即可；同时行内解析也要安全
            MarkdownParser.parse(partial)
            MarkdownInlineParser.parse(partial)
        }
    }
}
