package com.bilimind.data.parser.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMediaLinkParserTest {

    @Test
    fun `bilibili links never use direct branch`() {
        val bilibiliInputs = listOf(
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://m.bilibili.com/video/av170001?p=2",
            "https://bilibili.com/video/BV1xx411c7mD",
            "https://b23.tv/BV1xx411c7mD",
            "https://b23.tv/abc123",
            "分享 https://www.bilibili.com/video/BV1xx411c7mD 给你",
        )
        bilibiliInputs.forEach { input ->
            assertNull("B站链接不应走直链解析: $input", DirectMediaLinkParser.parse(input))
        }
        // 原有 LinkParser 对 B站链接的识别不受影响
        assertTrue(LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD") is LinkParseResult.Bvid)
        assertTrue(LinkParser.parse("https://b23.tv/abc123") is LinkParseResult.ShortLink)
    }

    @Test
    fun `plain mp4 direct link maps to video info`() {
        val url = "https://media.example.com/videos/demo.mp4"
        val link = DirectMediaLinkParser.parse(url)
        assertNotNull(link)
        link!!
        assertEquals(url, link.url)
        assertEquals("media.example.com", link.host)
        assertEquals("demo.mp4", link.title)
        assertEquals("mp4", link.extension)
        assertEquals(DirectMediaKind.VIDEO, link.kind)
        assertEquals("video/mp4", link.mimeType)
        assertTrue(link.videoId.startsWith(DirectMediaLinkParser.ID_PREFIX))
        assertTrue(DirectMediaLinkParser.isDirectVideoId(link.videoId))
        assertTrue(link.cid > 0L)

        val now = 1_700_000_000_000L
        val info = link.toVideoInfo(now)
        assertEquals(link.videoId, info.bvid)
        assertEquals("demo.mp4", info.title)
        assertEquals("media.example.com", info.ownerName)
        assertEquals(url, info.desc)
        assertEquals(0L, info.durationMs)
        assertEquals(0L, info.aid)
        assertNull(info.coverUrl)
        assertEquals(now, info.fetchedAt)
        assertEquals(1, info.parts.size)
        val part = info.parts.single()
        assertEquals(link.cid, part.cid)
        assertEquals(1, part.page)
        assertEquals("demo.mp4", part.title)
        assertEquals(0L, part.durationMs)
        assertTrue(info.subtitleTracks.isEmpty())
        assertEquals("直链视频 · MP4", info.sourceNote)
    }

    @Test
    fun `audio direct links are detected for m4a and mp3`() {
        val m4a = DirectMediaLinkParser.parse("https://cdn.example.org/audio/voice.m4a")!!
        assertEquals(DirectMediaKind.AUDIO, m4a.kind)
        assertEquals("m4a", m4a.extension)
        assertEquals("voice.m4a", m4a.title)
        assertEquals("audio/mp4", m4a.mimeType)
        assertEquals("直链音频 · M4A", m4a.sourceNote())

        val mp3 = DirectMediaLinkParser.parse("http://files.example.net/a/b/song.MP3")!!
        assertEquals(DirectMediaKind.AUDIO, mp3.kind)
        assertEquals("mp3", mp3.extension)
        assertEquals("song.MP3", mp3.title)
        assertEquals("audio/mpeg", mp3.mimeType)
        assertEquals("直链音频 · MP3", mp3.sourceNote())
    }

    @Test
    fun `query and fragment are ignored for file name but kept in download url`() {
        val url = "https://cdn.example.com/path/%E6%B5%8B%E8%AF%95.mp4?token=abc123&expires=999#t=12"
        val link = DirectMediaLinkParser.parse(url)!!
        assertEquals(url, link.url)
        assertEquals("测试.mp4", link.title)
        assertEquals("mp4", link.extension)
        assertEquals(DirectMediaKind.VIDEO, link.kind)

        val audio = DirectMediaLinkParser.parse("https://cdn.example.com/s/voice.m4a?sign=x%2By&p=1")!!
        assertEquals("voice.m4a", audio.title)
        assertEquals(DirectMediaKind.AUDIO, audio.kind)
    }

    @Test
    fun `id is stable for same url and differs for another url`() {
        val a1 = DirectMediaLinkParser.parse("https://cdn.example.com/a.mp4")!!
        val a2 = DirectMediaLinkParser.parse("https://cdn.example.com/a.mp4")!!
        val b = DirectMediaLinkParser.parse("https://cdn.example.com/b.mp4")!!
        assertEquals(a1.videoId, a2.videoId)
        assertEquals(a1.cid, a2.cid)
        assertNotEquals(a1.videoId, b.videoId)
        assertNotEquals(a1.cid, b.cid)
        assertFalse(DirectMediaLinkParser.isDirectVideoId("BV1xx411c7mD"))
    }

    @Test
    fun `host is fallback title when path has no file name`() {
        val noPath = DirectMediaLinkParser.parse("https://stream.example.com")!!
        assertEquals("stream.example.com", noPath.title)
        assertNull(noPath.extension)
        assertEquals(DirectMediaKind.UNKNOWN, noPath.kind)
        assertEquals("application/octet-stream", noPath.mimeType)
        assertEquals("直链媒体", noPath.sourceNote())

        val dirOnly = DirectMediaLinkParser.parse("https://stream.example.com/live/")!!
        assertEquals("stream.example.com", dirOnly.title)
        assertNull(dirOnly.extension)
    }

    @Test
    fun `unknown extension is accepted as direct media`() {
        val link = DirectMediaLinkParser.parse("https://cdn.example.com/blob.bin?x=1")!!
        assertEquals("blob.bin", link.title)
        assertEquals("bin", link.extension)
        assertEquals(DirectMediaKind.UNKNOWN, link.kind)
        assertEquals("application/octet-stream", link.mimeType)
        assertEquals("直链媒体", link.sourceNote())
    }

    @Test
    fun `host with userinfo and port is handled`() {
        val link = DirectMediaLinkParser.parse("https://user:pass@cdn.example.com:8443/v/clip.webm")!!
        assertEquals("cdn.example.com", link.host)
        assertEquals("clip.webm", link.title)
        assertEquals("webm", link.extension)
        assertEquals(DirectMediaKind.VIDEO, link.kind)
        assertEquals("video/webm", link.mimeType)
    }

    @Test
    fun `non-bilibili url containing av or BV token is still a direct link`() {
        val withAv = DirectMediaLinkParser.parse("https://cdn.example.com/av170001.mp4")!!
        assertEquals(DirectMediaKind.VIDEO, withAv.kind)
        assertEquals("av170001.mp4", withAv.title)
        assertEquals("https://cdn.example.com/av170001.mp4", withAv.url)

        val withBv = DirectMediaLinkParser.parse("https://cdn.example.com/v/BV1xx411c7mD.m4a?x=1")!!
        assertEquals(DirectMediaKind.AUDIO, withBv.kind)
        assertEquals("BV1xx411c7mD.m4a", withBv.title)
        assertEquals("https://cdn.example.com/v/BV1xx411c7mD.m4a?x=1", withBv.url)
    }

    @Test
    fun `invalid urls return null`() {
        val invalidInputs = listOf(
            "",
            "   ",
            "demo.mp4",
            "BV1xx411c7mD",
            "av170001",
            "ftp://cdn.example.com/a.mp4",
            "file:///sdcard/a.mp4",
            "https://",
            "http://",
            "https://bad_host.example/a.mp4",
            "https://-bad.example/a.mp4",
            "https://a..b.example/a.mp4",
            "javascript:alert(1)",
        )
        invalidInputs.forEach { input ->
            assertNull("非法输入应返回 null: [$input]", DirectMediaLinkParser.parse(input))
        }
    }

    @Test
    fun `mime type fallback for unknown or null extension`() {
        assertEquals("application/octet-stream", DirectMediaLinkParser.mimeTypeOf(null))
        assertEquals("application/octet-stream", DirectMediaLinkParser.mimeTypeOf("xyz"))
        assertEquals("video/mp4", DirectMediaLinkParser.mimeTypeOf("MP4"))
        assertEquals("audio/mpeg", DirectMediaLinkParser.mimeTypeOf("mp3"))
    }
}
