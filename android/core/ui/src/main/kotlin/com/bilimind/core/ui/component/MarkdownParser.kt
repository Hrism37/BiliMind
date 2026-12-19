package com.bilimind.core.ui.component

/**
 * 轻量 Markdown 解析结果（块级）。
 *
 * 为什么自己写而不引第三方库：对话/总结只需要常见的标题、列表、代码块、引用、链接与强调；
 * 完整 CommonMark 解析器会引入额外依赖，而且流式输出时经常拿到「半截」文本（未闭合的
 * 代码围栏、未闭合的 `**` / 反引号），解析器必须对任何前缀输入都稳定返回结果、绝不抛异常。
 * 本文件只依赖 Kotlin 标准库，便于纯 JVM 单测。
 */
sealed interface MarkdownBlock {
    /** 标题：level 为 1..6（渲染层只区分三级，更深的按小号标题处理）。 */
    data class Heading(val level: Int, val text: String) : MarkdownBlock

    /** 段落：内部换行用 `\n` 保留（中文软换行不插空格）。 */
    data class Paragraph(val text: String) : MarkdownBlock

    /** 围栏代码块（``` 开始、``` 结束）；流式未闭合时把剩余内容都当作代码。 */
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock

    /** 无序列表（- / * / +）。 */
    data class UnorderedList(val items: List<String>) : MarkdownBlock

    /** 有序列表（1. / 1)），start 是第一条的序号。 */
    data class OrderedList(val start: Int, val items: List<String>) : MarkdownBlock

    /** 引用块：保存每行去掉 `>` 后的原文。 */
    data class Quote(val lines: List<String>) : MarkdownBlock

    /** 分隔线（--- / *** / ___）。 */
    data object HorizontalRule : MarkdownBlock
}

/** 行内 Markdown 节点。 */
sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline
    data class Bold(val children: List<MarkdownInline>) : MarkdownInline
    data class Italic(val children: List<MarkdownInline>) : MarkdownInline
    data class Code(val text: String) : MarkdownInline
    data class Link(val label: String, val url: String) : MarkdownInline
}

/**
 * 极简 Markdown 解析器（块级 + 行内），对所有输入做容错处理。
 *
 * 支持：`#` ~ `######` 标题、``` 围栏代码块、`-`/`*`/`+` 无序列表、`1.`/`1)` 有序列表、
 * `>` 引用、`---`/`***`/`___` 分隔线、段落；行内支持 `**粗体**`、`*斜体*`、`` `代码` ``、
 * `[文本](链接)`、反斜杠转义。
 *
 * 容错约定：
 * - 未闭合的代码围栏：后面的所有行都作为代码块内容；
 * - 未闭合的 `**` / `*` / 反引号 / `[`：保留为普通文本，不吞字；
 * - 空输入 / 全空白：返回空列表；
 * - 不识别的内容（表格、缩进代码等）：按段落原样展示。
 */
object MarkdownParser {

    private const val FENCE = "```"

    private val HEADING_REGEX = Regex("^(#{1,6})[ \\t]+(.*)$")
    private val UNORDERED_REGEX = Regex("^[ \\t]{0,3}[-*+][ \\t]+(.*)$")
    private val ORDERED_REGEX = Regex("^[ \\t]{0,3}(\\d{1,9})[.)][ \\t]+(.*)$")
    private val QUOTE_REGEX = Regex("^[ \\t]{0,3}>[ \\t]?(.*)$")
    private val HR_REGEX = Regex("^[ \\t]{0,3}([-*_])(?:[ \\t]*\\1){2,}[ \\t]*$")

    /**
     * 解析整段 Markdown。永不抛异常；对任意前缀（流式输出）都返回可渲染的块列表。
     */
    fun parse(source: String): List<MarkdownBlock> {
        if (source.isBlank()) return emptyList()
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            // 1) 围栏代码块：``` 开头，直到另一个 ```（或文本结束）。
            if (isFenceLine(line)) {
                val language = line.trim().removePrefix(FENCE).trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !isFenceLine(lines[i])) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                if (i < lines.size) i++ // 吃掉结束围栏
                if (code.isNotEmpty()) {
                    blocks.add(MarkdownBlock.CodeBlock(language = language, code = code.toString()))
                }
                continue
            }

            val trimmed = line.trim()

            // 2) 标题
            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                blocks.add(
                    MarkdownBlock.Heading(
                        level = headingMatch.groupValues[1].length,
                        text = headingMatch.groupValues[2].trim(),
                    ),
                )
                i++
                continue
            }

            // 3) 分隔线（要在列表前判断，避免 `* * *` 被当成列表项）
            if (HR_REGEX.matches(trimmed)) {
                blocks.add(MarkdownBlock.HorizontalRule)
                i++
                continue
            }

            // 4) 引用块：连续的 `>` 行
            if (QUOTE_REGEX.matches(line)) {
                val quoteLines = ArrayList<String>()
                while (i < lines.size) {
                    val quoteMatch = QUOTE_REGEX.matchEntire(lines[i]) ?: break
                    quoteLines.add(quoteMatch.groupValues[1].trimEnd())
                    i++
                }
                blocks.add(MarkdownBlock.Quote(quoteLines))
                continue
            }

            // 5) 无序列表
            if (UNORDERED_REGEX.matches(line)) {
                val items = ArrayList<String>()
                while (i < lines.size) {
                    val match = UNORDERED_REGEX.matchEntire(lines[i])
                    if (match != null) {
                        items.add(match.groupValues[1].trim())
                        i++
                        // 续行：非空、且不是新的块起始标记，拼到当前列表项
                        while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i])) {
                            items[items.lastIndex] = items.last() + "\n" + lines[i].trim()
                            i++
                        }
                    } else if (lines[i].isBlank()) {
                        var j = i
                        while (j < lines.size && lines[j].isBlank()) j++
                        if (j < lines.size && UNORDERED_REGEX.matches(lines[j])) {
                            i = j
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }
                if (items.isNotEmpty()) blocks.add(MarkdownBlock.UnorderedList(items))
                continue
            }

            // 6) 有序列表
            val orderedMatch = ORDERED_REGEX.matchEntire(line)
            if (orderedMatch != null) {
                val start = orderedMatch.groupValues[1].toIntOrNull() ?: 1
                val items = ArrayList<String>()
                while (i < lines.size) {
                    val match = ORDERED_REGEX.matchEntire(lines[i])
                    if (match != null) {
                        items.add(match.groupValues[2].trim())
                        i++
                        while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i])) {
                            items[items.lastIndex] = items.last() + "\n" + lines[i].trim()
                            i++
                        }
                    } else if (lines[i].isBlank()) {
                        var j = i
                        while (j < lines.size && lines[j].isBlank()) j++
                        if (j < lines.size && ORDERED_REGEX.matches(lines[j])) {
                            i = j
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }
                if (items.isNotEmpty()) blocks.add(MarkdownBlock.OrderedList(start = start, items = items))
                continue
            }

            // 7) 段落：连续的非空、非块起始行
            val paragraphLines = ArrayList<String>()
            while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i])) {
                paragraphLines.add(lines[i].trim())
                i++
            }
            if (paragraphLines.isNotEmpty()) {
                blocks.add(MarkdownBlock.Paragraph(paragraphLines.joinToString("\n")))
            } else {
                // 兜底：理论上不会走到这里；若某个块起始判断与匹配不一致，至少前进一行避免死循环。
                blocks.add(MarkdownBlock.Paragraph(trimmed))
                i++
            }
        }
        return blocks
    }

    private fun isFenceLine(line: String): Boolean = line.trim().startsWith(FENCE)

    private fun startsBlock(line: String): Boolean {
        val trimmed = line.trim()
        return isFenceLine(line) ||
            HEADING_REGEX.matches(trimmed) ||
            HR_REGEX.matches(trimmed) ||
            QUOTE_REGEX.matches(line) ||
            UNORDERED_REGEX.matches(line) ||
            ORDERED_REGEX.matches(line)
    }
}

/**
 * 行内 Markdown 解析：`**粗体**`、`*斜体*`、`` `代码` ``、`[文本](链接)`、反斜杠转义。
 *
 * 嵌套（例如 `**a *b* c**`）通过递归解析内部文本实现；找不到闭合标记时按普通字符处理，
 * 保证流式半截文本（如只剩一个 `**` 或反引号）也能安全渲染。
 */
object MarkdownInlineParser {

    private val ESCAPABLE = "\\`*_[]()#+-.!>~"

    fun parse(text: String): List<MarkdownInline> {
        if (text.isEmpty()) return emptyList()
        val nodes = ArrayList<MarkdownInline>()
        val plain = StringBuilder()

        fun flushPlain() {
            if (plain.isNotEmpty()) {
                nodes.add(MarkdownInline.Text(plain.toString()))
                plain.clear()
            }
        }

        var i = 0
        while (i < text.length) {
            val c = text[i]

            // 反斜杠转义
            if (c == '\\' && i + 1 < text.length && text[i + 1] in ESCAPABLE) {
                plain.append(text[i + 1])
                i += 2
                continue
            }

            // 行内代码
            if (c == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    nodes.add(MarkdownInline.Code(text.substring(i + 1, end)))
                    i = end + 1
                } else if (end == i + 1) {
                    // 空代码（``）按原样保留
                    plain.append(text, i, end + 1)
                    i = end + 1
                } else {
                    plain.append(c)
                    i++
                }
                continue
            }

            // 链接 / 图片：图片这里只保留显示文本（不加载网络图片，避免引入依赖与失败风险）
            if (c == '[' || (c == '!' && i + 1 < text.length && text[i + 1] == '[')) {
                val bracketStart = if (c == '!') i + 1 else i
                val closeBracket = text.indexOf(']', bracketStart + 1)
                if (closeBracket > bracketStart + 1 &&
                    closeBracket + 1 < text.length &&
                    text[closeBracket + 1] == '('
                ) {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 1) {
                        val label = text.substring(bracketStart + 1, closeBracket)
                        val url = text.substring(closeBracket + 2, closeParen).trim()
                        if (url.isNotEmpty() && !label.contains('\n')) {
                            flushPlain()
                            nodes.add(MarkdownInline.Link(label = label, url = url))
                            i = closeParen + 1
                            continue
                        }
                    }
                }
                plain.append(c)
                i++
                continue
            }

            // 粗体 **...**
            if (c == '*' && i + 1 < text.length && text[i + 1] == '*') {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    flushPlain()
                    val inner = text.substring(i + 2, end)
                    nodes.add(MarkdownInline.Bold(parse(inner)))
                    i = end + 2
                    continue
                }
                // 未闭合（或空 **）：保留字面量
                plain.append("**")
                i += 2
                continue
            }

            // 斜体 *...*（闭合星号不能属于 ** 对）
            if (c == '*') {
                val end = findClosingItalic(text, i + 1)
                if (end > i + 1) {
                    flushPlain()
                    val inner = text.substring(i + 1, end)
                    nodes.add(MarkdownInline.Italic(parse(inner)))
                    i = end + 1
                    continue
                }
                plain.append(c)
                i++
                continue
            }

            plain.append(c)
            i++
        }
        flushPlain()
        return nodes
    }

    private fun findClosingItalic(text: String, from: Int): Int {
        var j = from
        while (j < text.length) {
            if (text[j] == '\\' && j + 1 < text.length) {
                j += 2
                continue
            }
            if (text[j] == '*') {
                if (j + 1 < text.length && text[j + 1] == '*') {
                    j += 2
                    continue
                }
                return j
            }
            j++
        }
        return -1
    }
}
