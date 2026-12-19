package com.bilimind.core.common.export

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 纯 Kotlin 的转写稿文档导出器：不依赖 Android 与第三方库。
 *
 * TXT 为 UTF-8 纯文本；DOCX 用 java.util.zip 手写最小合法 OOXML 包
 * （[Content_Types].xml + _rels/.rels + word/document.xml）。
 */
object TranscriptDocumentExporter {

    const val TXT_MIME = "text/plain"
    const val DOCX_MIME =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    private const val DOCX_MAIN_CONTENT_TYPE =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
    private const val REL_OFFICE_DOCUMENT =
        "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"
    /** 固定 zip 时间，保证同样输入生成字节稳定（1980-01-01）。 */
    private const val FIXED_ZIP_TIME = 315_532_800_000L
    private const val MAX_FILE_BASE_LENGTH = 80
    private val INVALID_FILE_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]""")
    private val WHITESPACE_RUN = Regex("""\s+""")

    /**
     * 生成 TXT 文本：第一行标题，空行后是正文，总是以换行结尾。
     * 空标题回退「视频转写」；空正文只保留标题行。
     */
    fun toTxt(title: String, body: String): String {
        val cleanTitle = singleLine(title).ifEmpty { "视频转写" }
        val cleanBody = normalizeBody(body).trim()
        return if (cleanBody.isEmpty()) {
            "$cleanTitle\n"
        } else {
            "$cleanTitle\n\n$cleanBody\n"
        }
    }

    /**
     * 生成最小 DOCX 字节：标题加粗大字号，正文按行分段；
     * 所有 XML 内容转义并剔除 XML 1.0 非法控制字符。
     */
    fun toDocx(title: String, body: String): ByteArray {
        val cleanTitle = singleLine(title).ifEmpty { "视频转写" }
        val cleanBody = normalizeBody(body).trim('\n', ' ')
        val paragraphs = buildString {
            append(titleParagraph(cleanTitle))
            if (cleanBody.isNotEmpty()) {
                cleanBody.split('\n').forEach { line ->
                    append(bodyParagraph(line))
                }
            }
        }
        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">""" +
            "<w:body>" + paragraphs +
            """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr>""" +
            "</w:body></w:document>"
        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
            """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
            """<Default Extension="xml" ContentType="application/xml"/>""" +
            """<Override PartName="/word/document.xml" ContentType="$DOCX_MAIN_CONTENT_TYPE"/>""" +
            "</Types>"
        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" Type="$REL_OFFICE_DOCUMENT" Target="word/document.xml"/>""" +
            "</Relationships>"

        val out = ByteArrayOutputStream()
        ZipOutputStream(out, Charsets.UTF_8).use { zip ->
            zip.putText("[Content_Types].xml", contentTypes)
            zip.putText("_rels/.rels", rootRels)
            zip.putText("word/document.xml", documentXml)
        }
        return out.toByteArray()
    }

    /**
     * 生成 SAF 建议文件名：去掉路径非法字符，空格折叠，中文保留；
     * 标题为空回退「转写」，截断到安全长度后追加扩展名。
     */
    fun fileName(title: String, videoId: String, extension: String): String {
        val safeExt = extension.trim().trimStart('.').lowercase().takeIf { it.isNotEmpty() }
        val cleanTitle = sanitizeFileBase(title)
        val cleanId = sanitizeFileBase(videoId)
        val base = when {
            cleanTitle.isNotEmpty() && cleanId.isNotEmpty() -> "${cleanTitle}_$cleanId"
            cleanTitle.isNotEmpty() -> cleanTitle
            cleanId.isNotEmpty() -> cleanId
            else -> "转写"
        }.take(MAX_FILE_BASE_LENGTH).trimEnd('.', ' ').ifEmpty { "转写" }
        return if (safeExt == null) base else "$base.$safeExt"
    }

    private fun sanitizeFileBase(raw: String): String {
        val noBreaks = normalizeBody(raw).replace('\n', ' ')
        return noBreaks.replace(INVALID_FILE_CHARS, "_").replace(WHITESPACE_RUN, " ").trim().trimEnd('.')
    }

    private fun singleLine(raw: String): String =
        raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\n", "")
            .replace(WHITESPACE_RUN, " ")
            .trim()

    private fun normalizeBody(raw: String): String =
        raw.replace("\r\n", "\n").replace('\r', '\n')

    private fun titleParagraph(text: String): String =
        """<w:p><w:pPr><w:spacing w:after="240"/></w:pPr>""" +
            """<w:r><w:rPr><w:b/><w:sz w:val="36"/><w:szCs w:val="36"/></w:rPr>""" +
            """<w:t xml:space="preserve">${escapeXml(text)}</w:t></w:r></w:p>"""

    private fun bodyParagraph(line: String): String {
        if (line.isEmpty()) return "<w:p/>"
        return """<w:p><w:r><w:t xml:space="preserve">${escapeXml(line)}</w:t></w:r></w:p>"""
    }

    /** 转义 XML 特殊字符，并去掉 XML 1.0 不允许的孤立控制字符。 */
    private fun escapeXml(raw: String): String = buildString(raw.length) {
        raw.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\t' -> append(ch)
                '\n' -> append(ch)
                '\r' -> append(ch)
                else -> {
                    val code = ch.code
                    if (code >= 0x20 && code != 0xFFFE && code != 0xFFFF) append(ch)
                }
            }
        }
    }

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name).apply { time = FIXED_ZIP_TIME })
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
