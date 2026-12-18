package com.bilimind.data.asr

import com.bilimind.core.common.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AsrConfig 的纯函数与边界：低内存降级、云端双限制、本地 30 秒上限、采样率白名单。
 *
 * 这些是「发请求/加载模型之前」就能判定的硬约束，错误越早给出越省流量、越省内存。
 */
class AsrConfigTest {

    // ---------- shouldDisableLocalAsr ----------

    @Test
    fun `普通设备不降级本地 ASR`() {
        assertEquals(false, shouldDisableLocalAsr(isLowRam = false, memoryClassMb = 512))
        // 恰好等于 256 MB 是允许的下界（规则是 < 256 才禁用）。
        assertEquals(false, shouldDisableLocalAsr(isLowRam = false, memoryClassMb = 256))
    }

    @Test
    fun `低内存设备禁用本地 ASR`() {
        assertEquals(true, shouldDisableLocalAsr(isLowRam = true, memoryClassMb = 512))
        assertEquals(true, shouldDisableLocalAsr(isLowRam = false, memoryClassMb = 255))
        assertEquals(true, shouldDisableLocalAsr(isLowRam = false, memoryClassMb = 0))
    }

    // ---------- checkCloudLimits ----------

    @Test
    fun `云端限制边界值恰好相等时放行`() {
        // 120 秒整、8 MiB 整本身都合法（限制是「不超过」）。
        assertNull(checkCloudLimits(durationMs = AsrConfig.CLOUD_MAX_DURATION_MS, sizeBytes = AsrConfig.CLOUD_MAX_BYTES))
        assertNull(checkCloudLimits(durationMs = 0L, sizeBytes = 0L))
    }

    @Test
    fun `云端时长超过 120 秒被拒绝`() {
        val error = checkCloudLimits(durationMs = 120_001L, sizeBytes = 1_000L)
        assertNotNull(error)
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error?.code)
        assertTrue(error?.message.orEmpty().contains("120"))
        assertEquals(false, error?.retryable)
    }

    @Test
    fun `云端体积超过 8 MiB 被拒绝`() {
        val error = checkCloudLimits(durationMs = 44_000L, sizeBytes = AsrConfig.CLOUD_MAX_BYTES + 1L)
        assertNotNull(error)
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error?.code)
        assertTrue(error?.message.orEmpty().contains("8"))
        assertEquals(false, error?.retryable)
    }

    // ---------- estimateWavBytes / maxDurationMsForBytes ----------

    @Test
    fun `16k 单声道 110 秒 WAV 估算为 3520044 字节`() {
        // 110 s * 32,000 B/s + 44 = 3,520,044 —— 这是云端 3.52 MB 切段大小的依据。
        assertEquals(3_520_044L, estimateWavBytes(110_000L, 16_000))
    }

    @Test
    fun `16k 单声道下 120 秒 WAV 仍低于 8 MiB`() {
        val bytes = estimateWavBytes(AsrConfig.CLOUD_MAX_DURATION_MS, 16_000)
        assertTrue(bytes < AsrConfig.CLOUD_MAX_BYTES)
    }

    @Test
    fun `48k 立体声 44 秒就会撞 8 MiB 上限`() {
        // 192,000 B/s * 44 s + 44 = 8,448,044 > 8,388,608：所以必须先降采样到 16k mono。
        val bytes = estimateWavBytes(44_000L, 48_000, channels = 2)
        assertTrue(bytes > AsrConfig.CLOUD_MAX_BYTES)
    }

    @Test
    fun `8 MiB 能容纳的 16k 单声道时长超过 120 秒`() {
        val maxMs = maxDurationMsForBytes(AsrConfig.CLOUD_MAX_BYTES, 16_000)
        assertTrue(maxMs > AsrConfig.CLOUD_MAX_DURATION_MS)
    }

    // ---------- effectiveEngine 低内存降级 ----------

    @Test
    fun `设备低内存时本地引擎自动降级为云端`() {
        val lowRam = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = true, memoryClassMb = 512)
        assertEquals(AsrEngine.CLOUD_DEEPSEEK, lowRam.effectiveEngine)

        val lowMemoryClass = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = false, memoryClassMb = 255)
        assertEquals(AsrEngine.CLOUD_DEEPSEEK, lowMemoryClass.effectiveEngine)
    }

    @Test
    fun `设备内存足够时保留本地引擎`() {
        val config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = false, memoryClassMb = 256)
        assertEquals(AsrEngine.LOCAL_SENSE_VOICE, config.effectiveEngine)
    }

    @Test
    fun `用户显式选择云端时低内存不影响引擎`() {
        val config = AsrConfig(engine = AsrEngine.CLOUD_DEEPSEEK, isLowRamDevice = true, memoryClassMb = 128)
        assertEquals(AsrEngine.CLOUD_DEEPSEEK, config.effectiveEngine)
    }

    // ---------- 本地 30 秒上限与采样率白名单 ----------

    @Test
    fun `本地分块恰好 30 秒放行 超 1 毫秒拒绝`() {
        assertNull(validateLocalChunkDuration(AsrConfig.LOCAL_MAX_DURATION_MS))
        val error = validateLocalChunkDuration(AsrConfig.LOCAL_MAX_DURATION_MS + 1L)
        assertNotNull(error)
        assertTrue(error?.message.orEmpty().contains("30 秒"))
        assertEquals(false, error?.retryable)
    }

    @Test
    fun `云端采样率白名单拒绝 11025 Hz 接受 16k 和 48k`() {
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, checkCloudSampleRate(11_025)?.code)
        assertNull(checkCloudSampleRate(16_000))
        assertNull(checkCloudSampleRate(48_000))
        assertNull(checkCloudSampleRate(8_000))
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, checkCloudSampleRate(0)?.code)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, checkCloudSampleRate(96_000)?.code)
    }
}
