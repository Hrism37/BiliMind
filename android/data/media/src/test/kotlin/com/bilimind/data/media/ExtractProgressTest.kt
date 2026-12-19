package com.bilimind.data.media

import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExtractProgressTest {

    @Test
    fun `progress maps decoded frames into 0 to 99 and finalizes at 100`() {
        assertEquals(0, extractionPercent(0, 100))
        assertEquals(49, extractionPercent(50, 100))
        assertEquals(99, extractionPercent(100, 100))
        assertEquals(99, extractionPercent(200, 100))
        assertEquals(100, extractionPercent(100, 100, finalized = true))
    }

    @Test
    fun `progress handles unknown total frames without dividing by zero`() {
        assertEquals(0, extractionPercent(10, 0))
        assertEquals(0, extractionPercent(10, -1))
    }

    @Test
    fun `timeout returns value when block finishes in time`() = runBlocking {
        val result = withExtractionTimeout(1_000L) { 42 }
        assertEquals(42, result)
    }

    @Test
    fun `timeout throws readable chinese audio error instead of hanging`() = runBlocking {
        try {
            withExtractionTimeout(50L) {
                delay(10_000L)
                "never"
            }
            fail("expected timeout")
        } catch (e: AppException) {
            assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, e.error.code)
            assertTrue(e.error.message.contains("超时"))
            assertNotNull(e.error.detail)
        }
    }

    @Test
    fun `outer cancellation propagates and is not converted to a timeout error`() = runBlocking {
        var cancelled = false
        try {
            withExtractionTimeout(10_000L) {
                throw CancellationException("stop")
            }
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `zero timeout disables the wrapper`() = runBlocking {
        assertEquals("ok", withExtractionTimeout(0L) { "ok" })
    }
}
