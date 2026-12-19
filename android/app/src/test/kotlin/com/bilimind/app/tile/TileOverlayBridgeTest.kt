package com.bilimind.app.tile

import com.bilimind.core.common.repo.ParseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TileOverlayBridgeTest {

    @Test
    fun `parse route matches BiliMindRoot route format`() {
        val raw = "https://www.bilibili.com/video/BV1abc?p=2"
        val id = TileOverlayBridge.requestParse(raw, ParseMode.AI)
        val request = TileOverlayBridge.requests.value
        assertEquals(id, request?.id)
        assertEquals(
            "parse/https%3A%2F%2Fwww.bilibili.com%2Fvideo%2FBV1abc%3Fp%3D2?mode=AI",
            request?.route,
        )
        TileOverlayBridge.consume(id)
        assertNull(TileOverlayBridge.requests.value)
    }

    @Test
    fun `prepare route carries bvid partId and TEXT_ONLY mode`() {
        val id = TileOverlayBridge.requestPrepare("direct_0123456789abcdef01234567", 987654L)
        val request = TileOverlayBridge.requests.value
        assertEquals(
            "prepare/direct_0123456789abcdef01234567/987654?mode=TEXT_ONLY",
            request?.route,
        )
        TileOverlayBridge.consume(id)
    }

    @Test
    fun `consume with stale id keeps the newer request`() {
        val old = TileOverlayBridge.requestParse("https://b23.tv/abc", ParseMode.AI)
        val newer = TileOverlayBridge.requestParse("https://example.com/a.mp4", ParseMode.TEXT_ONLY)
        TileOverlayBridge.consume(old)
        assertEquals(newer, TileOverlayBridge.requests.value?.id)
        TileOverlayBridge.consume(newer)
        assertNull(TileOverlayBridge.requests.value)
    }

    @Test
    fun `encode leaves uri unreserved chars and encodes reserved ones`() {
        assertEquals(
            "https%3A%2F%2Fexample.com%2Fa-b_c.d~e%3Fx%3D1%26y%3D2",
            TileOverlayBridge.encodeUriComponent("https://example.com/a-b_c.d~e?x=1&y=2"),
        )
    }
}
