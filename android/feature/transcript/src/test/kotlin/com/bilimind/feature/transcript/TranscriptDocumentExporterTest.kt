package com.bilimind.feature.transcript

import com.bilimind.core.common.export.TranscriptDocumentExporter
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptDocumentExporterTest {

    @Test
    fun `txt contains title and body with trailing newline`() {
        val text = TranscriptDocumentExporter.toTxt(
            title = "示例视频",
            body = "[00:01] 你好\n[00:03] 世界",
        )
        assertEquals("示例视频\n\n[00:01] 你好\n[00:03] 世界\n", text)
    }

    @Test
    fun `txt falls back for blank title and handles blank body and crlf`() {
        assertEquals("视频转写\n", TranscriptDocumentExporter.toTxt("  ", ""))
        assertEquals(
            "标题\n\n第一行\n第二行\n",
            TranscriptDocumentExporter.toTxt("标题", "第一行\r\n第二行\r\n"),
        )
        assertEquals("多行标题\n", TranscriptDocumentExporter.toTxt("多行\n标题", "   "))
    }

    @Test
    fun `docx is a valid zip with required ooxml parts`() {
        val bytes = TranscriptDocumentExporter.toDocx(
            title = "测试标题",
            body = "[00:01] 你好 & <世界>\n[00:03] \"引号\" '单引号'",
        )
        assertTrue(bytes.isNotEmpty())

        val entries = unzip(bytes)
        assertEquals(
            setOf("[Content_Types].xml", "_rels/.rels", "word/document.xml"),
            entries.keys,
        )
        assertTrue(entries.getValue("[Content_Types].xml").contains("word/document.xml"))
        assertTrue(
            entries.getValue("[Content_Types].xml")
                .contains(TranscriptDocumentExporter.DOCX_MIME),
        )
        assertTrue(entries.getValue("_rels/.rels").contains("word/document.xml"))
        val xml = entries.getValue("word/document.xml")
        assertTrue(xml.contains("<w:document"))
        assertTrue(xml.contains("测试标题"))
        assertTrue(xml.contains("&amp;"))
        assertTrue(xml.contains("&lt;世界&gt;"))
        assertTrue(xml.contains("&quot;引号&quot;"))
        assertTrue(xml.contains("&apos;单引号&apos;"))
        assertFalse(xml.contains("<世界>"))

        // 用标准 XML 解析器验证文档格式合法并取回原文
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val nodes = doc.getElementsByTagNameNS(
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main",
            "t",
        )
        val texts = (0 until nodes.length).map { nodes.item(it).textContent }
        assertTrue(texts.contains("测试标题"))
        assertTrue(texts.contains("[00:01] 你好 & <世界>"))
        assertTrue(texts.contains("[00:03] \"引号\" '单引号'"))
    }

    @Test
    fun `docx keeps blank lines and strips illegal xml control chars`() {
        val bytes = TranscriptDocumentExporter.toDocx(
            title = "A\u0000B\u0001C",
            body = "第一行\n\n第二行\u0008结束",
        )
        val xml = unzip(bytes).getValue("word/document.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val ns = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        val paragraphs = doc.getElementsByTagNameNS(ns, "p")
        // 标题 1 段 + 正文 3 段（第一行 / 空行 / 第二行）
        assertEquals(4, paragraphs.length)
        val texts = doc.getElementsByTagNameNS(ns, "t")
        val all = (0 until texts.length).map { texts.item(it).textContent }
        assertTrue(all.contains("ABC"))
        assertTrue(all.contains("第一行"))
        assertTrue(all.contains("第二行结束"))
        assertFalse(xml.contains("\u0000"))
        assertFalse(xml.contains("\u0008"))
    }

    @Test
    fun `docx for blank body is still valid`() {
        val bytes = TranscriptDocumentExporter.toDocx("", "")
        val entries = unzip(bytes)
        val xml = entries.getValue("word/document.xml")
        assertTrue(xml.contains("视频转写"))
        assertNotNull(
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))),
        )
    }

    @Test
    fun `file name sanitizes invalid chars and keeps extension`() {
        val name = TranscriptDocumentExporter.fileName("视频:标题/测试?*", "BV1xx411c7mD", ".DOCX")
        assertTrue(name.endsWith(".docx"))
        listOf(':', '/', '?', '*', '\\', '"', '<', '>', '|').forEach { ch ->
            assertFalse("文件名不能包含 $ch", name.contains(ch))
        }
        assertTrue(name.contains("视频_标题_测试__"))
        assertTrue(name.contains("BV1xx411c7mD"))

        assertEquals("转写.txt", TranscriptDocumentExporter.fileName("   ", "", "TXT"))
        val longName = TranscriptDocumentExporter.fileName("长".repeat(200), "id123", "txt")
        assertTrue(longName.endsWith(".txt"))
        assertTrue(longName.removeSuffix(".txt").length <= 80)
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val content = zip.readBytes().toString(Charsets.UTF_8)
                assertFalse("重复 entry: ${entry.name}", result.containsKey(entry.name))
                result[entry.name] = content
                entry = zip.nextEntry
            }
        }
        return result
    }
}
