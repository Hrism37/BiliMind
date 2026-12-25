package com.bilimind.data.media.local

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.media.LocalMediaImporter
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.result.AppResult
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** LocalMediaImporterImpl 的纯 JVM 单测：身份稳定性、复制、校验与路径安全。 */
class LocalMediaImporterImplTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun import(
        importer: LocalMediaImporterImpl,
        name: String?,
        mime: String?,
        bytes: ByteArray,
    ) = runBlocking {
        importer.import(name, mime, ByteArrayInputStream(bytes))
    }

    private fun success(result: AppResult<VideoInfo>): VideoInfo =
        (result as AppResult.Success<VideoInfo>).data

    @Test
    fun `imports mp3 copies content and builds stable identity`() = runBlocking {
        val dir = temporaryFolder.newFolder("imports")
        val importer = LocalMediaImporterImpl(dir)
        val content = "fake-mp3-content".toByteArray()

        val first = success(import(importer, "我的 录音.mp3", "audio/mpeg", content))
        val second = success(import(importer, "另一个名字.mp3", "audio/mpeg", content))

        assertTrue(first.bvid.startsWith(LocalMediaImporter.BVID_PREFIX))
        assertEquals(first.bvid, second.bvid)
        assertEquals(first.parts.single().cid, second.parts.single().cid)
        assertEquals(first.desc, second.desc)
        assertTrue(first.desc.endsWith(".mp3"))
        assertEquals("我的 录音", first.title)
        assertEquals("本地文件", first.ownerName)
        assertTrue(first.sourceNote.contains("MP3"))
        assertTrue(first.subtitleTracks.isEmpty())
        assertTrue(first.parts.single().cid > 0)

        val file = importer.resolveFile(first.desc)
        assertNotNull(file)
        assertArrayEquals(content, file!!.readBytes())
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test
    fun `mime fallback works when display name has no extension`() {
        val dir = temporaryFolder.newFolder("imports-mime")
        val importer = LocalMediaImporterImpl(dir)
        val info = success(import(importer, "voice", "audio/flac", "abc".toByteArray()))
        assertTrue(info.desc.endsWith(".flac"))
        assertEquals("voice", info.title)
    }

    @Test
    fun `rejects unsupported extension and empty stream`() {
        val dir = temporaryFolder.newFolder("imports-invalid")
        val importer = LocalMediaImporterImpl(dir)

        val unsupported = import(importer, "clip.mp4", "video/mp4", "x".toByteArray())
        assertTrue(unsupported is AppResult.Failure)
        assertEquals(
            ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
            (unsupported as AppResult.Failure).error.code,
        )

        val empty = import(importer, "silence.mp3", "audio/mpeg", ByteArray(0))
        assertTrue(empty is AppResult.Failure)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, (empty as AppResult.Failure).error.code)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `resolveFile rejects traversal and missing files`() {
        val dir = temporaryFolder.newFolder("imports-secure")
        val importer = LocalMediaImporterImpl(dir)

        assertNull(importer.resolveFile("local://imports/../../secret.mp3"))
        assertNull(importer.resolveFile("local://imports/not-there.mp3"))
        assertNull(importer.resolveFile("https://example.com/a.mp3"))
        assertNull(LocalMediaImporter.fileNameFromDesc("local://imports/.hidden"))
        assertFalse(File(dir, "not-there.mp3").exists())
    }
}
