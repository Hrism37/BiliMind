package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeepSeek 云端 ASR 的纯函数部分：发送前校验、响应解析、HTTP/IO 错误映射、multipart 请求构建。
 *
 * 这些函数不访问网络，因此可在纯 JVM 单测里穷举边界；真实 HTTP 行为（OkHttp 执行）留给集成环境。
 */
class DeepSeekAsrClientTest {

    // ---------- 响应解析 ----------

    @Test
    fun `成功响应解析出 request_id text duration_ms`() {
        val result = parseDeepSeekAsrResponse(
            """{"request_id":"req-abc","text":"你好，世界","duration_ms":4321}"""
        )
        val data = successData(result)
        assertEquals("req-abc", data.requestId)
        assertEquals("你好，世界", data.text)
        assertEquals(4321L, data.durationMs)
    }

    @Test
    fun `缺少 request_id 和 duration_ms 仍成功 只是它们为 null`() {
        val result = parseDeepSeekAsrResponse("""{"text":"只有文本"}""")
        val data = successData(result)
        assertNull(data.requestId)
        assertNull(data.durationMs)
        assertEquals("只有文本", data.text)
    }

    @Test
    fun `缺少 text 字段返回失败且 detail 不泄露完整响应体`() {
        val raw = """{"request_id":"req-secret-ish","duration_ms":1000,"debug":"不应进入日志"}"""
        val error = failureError(parseDeepSeekAsrResponse(raw))
        assertEquals(ErrorCode.UNKNOWN, error.code)
        assertTrue(error.message.contains("缺少文本"))
        assertEquals("missing field: text", error.detail)
        // detail 不得含响应体片段。
        assertFalse(error.detail.orEmpty().contains("req-secret-ish"))
        assertFalse(error.detail.orEmpty().contains("不应进入日志"))
    }

    @Test
    fun `text 为 null 或非字符串时视为缺失`() {
        val nullText = failureError(parseDeepSeekAsrResponse("""{"text":null}"""))
        assertTrue(nullText.message.contains("缺少文本"))
        val numericText = failureError(parseDeepSeekAsrResponse("""{"text":123}"""))
        assertTrue(numericText.message.contains("缺少文本"))
        val objectText = failureError(parseDeepSeekAsrResponse("""{"text":{"a":1}}"""))
        assertTrue(objectText.message.contains("缺少文本"))
    }

    @Test
    fun `非法 JSON 或空响应返回失败且不泄露响应原文`() {
        val malformed = failureError(parseDeepSeekAsrResponse("<html>502 Bad Gateway</html>"))
        assertEquals(ErrorCode.UNKNOWN, malformed.code)
        assertEquals(true, malformed.retryable)
        assertFalse(malformed.detail.orEmpty().contains("502 Bad Gateway"))

        val empty = failureError(parseDeepSeekAsrResponse("   "))
        assertEquals(ErrorCode.UNKNOWN, empty.code)
        assertEquals(true, empty.retryable)

        val arrayRoot = failureError(parseDeepSeekAsrResponse("""[1,2,3]"""))
        assertEquals(ErrorCode.UNKNOWN, arrayRoot.code)
    }

    // ---------- HTTP / IO 错误映射 ----------

    @Test
    fun `401 和 403 映射为认证失败且不可重试`() {
        val e401 = mapDeepSeekHttpError(401)
        assertEquals(ErrorCode.API_KEY_INVALID, e401.code)
        assertEquals(false, e401.retryable)
        assertEquals("HTTP 401", e401.detail)
        assertTrue(e401.message.contains("API Key"))

        val e403 = mapDeepSeekHttpError(403)
        assertEquals(ErrorCode.API_KEY_INVALID, e403.code)
        assertEquals(false, e403.retryable)
        assertEquals("HTTP 403", e403.detail)
    }

    @Test
    fun `429 映射为限流且可重试`() {
        val e = mapDeepSeekHttpError(429)
        assertEquals(ErrorCode.RATE_LIMITED, e.code)
        assertEquals(true, e.retryable)
        assertEquals("HTTP 429", e.detail)
    }

    @Test
    fun `408 和 504 映射为超时且可重试`() {
        for (code in intArrayOf(408, 504)) {
            val e = mapDeepSeekHttpError(code)
            assertEquals(ErrorCode.PROVIDER_TIMEOUT, e.code)
            assertEquals(true, e.retryable)
            assertEquals("HTTP $code", e.detail)
        }
    }

    @Test
    fun `其余状态码映射为 UNKNOWN 且 5xx 可重试`() {
        val e400 = mapDeepSeekHttpError(400)
        assertEquals(ErrorCode.UNKNOWN, e400.code)
        assertEquals(false, e400.retryable)
        assertEquals("HTTP 400", e400.detail)

        val e500 = mapDeepSeekHttpError(500)
        assertEquals(ErrorCode.UNKNOWN, e500.code)
        assertEquals(true, e500.retryable)
        assertEquals("HTTP 500", e500.detail)

        val e503 = mapDeepSeekHttpError(503)
        assertEquals(ErrorCode.UNKNOWN, e503.code)
        assertEquals(true, e503.retryable)
    }

    @Test
    fun `超时异常映射为 PROVIDER_TIMEOUT 其他 IO 异常映射为 NETWORK`() {
        val timeout1 = mapDeepSeekIOException(SocketTimeoutException("read timed out"))
        assertEquals(ErrorCode.PROVIDER_TIMEOUT, timeout1.code)
        assertEquals(true, timeout1.retryable)
        assertEquals("SocketTimeoutException", timeout1.detail)
        assertFalse(timeout1.detail.orEmpty().contains("read timed out"))

        val timeout2 = mapDeepSeekIOException(InterruptedIOException("timeout"))
        assertEquals(ErrorCode.PROVIDER_TIMEOUT, timeout2.code)

        val unknownHost = mapDeepSeekIOException(UnknownHostException("api.deepseek.com"))
        assertEquals(ErrorCode.NETWORK, unknownHost.code)
        assertEquals(true, unknownHost.retryable)
        assertEquals("UnknownHostException", unknownHost.detail)

        val generic = mapDeepSeekIOException(IOException("connection reset"))
        assertEquals(ErrorCode.NETWORK, generic.code)
        assertEquals(true, generic.retryable)
        assertEquals("IOException", generic.detail)
    }

    // ---------- 发送前校验 ----------

    @Test
    fun `缺少 API Key 直接拒绝并提示去设置填 Key`() {
        val missing = validateDeepSeekAsrInput(
            apiKey = "  ",
            durationMs = 1_000L,
            wavSizeBytes = 32_044L,
            sampleRate = 16_000,
        ) ?: throw AssertionError("期望缺少 API Key 时校验失败")
        assertEquals(ErrorCode.API_KEY_INVALID, missing.code)
        assertEquals(false, missing.retryable)
        assertTrue(missing.message.contains("设置 → 模型"))
        assertEquals("cloudApiKey is blank", missing.detail)
    }

    @Test
    fun `时长超过 120 秒拒绝 边界 120 秒放行`() {
        val over = validateDeepSeekAsrInput("sk-test", 120_001L, 3_840_044L, 16_000)
        assertNotNull(over)
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, over?.code)
        assertTrue(over?.message.orEmpty().contains("120"))
        assertEquals(false, over?.retryable)

        assertNull(validateDeepSeekAsrInput("sk-test", 120_000L, 3_840_044L, 16_000))
    }

    @Test
    fun `体积超过 8 MiB 拒绝 边界 8 MiB 放行`() {
        val tooBig = validateDeepSeekAsrInput("sk-test", 44_000L, AsrConfig.CLOUD_MAX_BYTES + 1L, 16_000)
        assertNotNull(tooBig)
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, tooBig?.code)
        assertTrue(tooBig?.message.orEmpty().contains("8"))
        assertEquals(false, tooBig?.retryable)

        assertNull(validateDeepSeekAsrInput("sk-test", 44_000L, AsrConfig.CLOUD_MAX_BYTES, 16_000))
    }

    @Test
    fun `采样率不支持或音频为空在发请求前拒绝`() {
        val badRate = validateDeepSeekAsrInput("sk-test", 1_000L, 32_044L, 11_025)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, badRate?.code)
        assertEquals(false, badRate?.retryable)

        val emptyAudio = validateDeepSeekAsrInput("sk-test", 1_000L, 0L, 16_000)
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, emptyAudio?.code)
    }

    // ---------- multipart 请求构建 ----------

    @Test
    fun `请求头与 multipart 字段名符合官方格式 且 Key 不出现在 URL 和请求体`() {
        val wavBytes = "RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)
        val request = buildDeepSeekAsrRequest(
            endpoint = AsrConfig.CLOUD_ENDPOINT,
            apiKey = "sk-test-secret-key",
            wavBytes = wavBytes,
            fileName = "segment_000.wav",
        )
        assertEquals(AsrConfig.CLOUD_ENDPOINT, request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer sk-test-secret-key", request.header("Authorization"))
        assertEquals("application/json", request.header("Accept"))
        // Key 只在 Authorization 头里，不能出现在 URL（避免被日志/代理记录）。
        assertFalse(request.url.toString().contains("sk-test-secret-key"))

        val body = request.body ?: throw AssertionError("请求缺少 body")
        val contentType = body.contentType()?.toString().orEmpty()
        assertTrue("contentType=$contentType", contentType.startsWith("multipart/form-data"))

        val buffer = Buffer()
        body.writeTo(buffer)
        val bodyText = String(buffer.readByteArray(), Charsets.ISO_8859_1)
        assertTrue("缺少 name=\"file\" 字段", bodyText.contains("name=\"file\""))
        assertTrue("缺少文件名", bodyText.contains("filename=\"segment_000.wav\""))
        assertTrue("缺少音频负载", bodyText.contains("RIFF"))
        assertFalse("请求体不得包含 API Key", bodyText.contains("sk-test-secret-key"))
    }

    @Test
    fun `默认文件名为 audio_wav 且音频部分带 audio wav 类型`() {
        val request = buildDeepSeekAsrRequest(
            endpoint = AsrConfig.CLOUD_ENDPOINT,
            apiKey = "sk-test",
            wavBytes = ByteArray(16),
        )
        val body = request.body ?: throw AssertionError("请求缺少 body")
        val buffer = Buffer()
        body.writeTo(buffer)
        val bodyText = String(buffer.readByteArray(), Charsets.ISO_8859_1)
        assertTrue(bodyText.contains("filename=\"audio.wav\""))
        assertTrue(bodyText.contains("audio/wav"))
    }

    // ---------- helpers ----------

    private fun successData(result: AppResult<DeepSeekAsrResult>): DeepSeekAsrResult = when (result) {
        is AppResult.Success -> result.data
        is AppResult.Failure -> throw AssertionError("期望成功，实际失败：${result.error.code} ${result.error.message}")
    }

    private fun failureError(result: AppResult<DeepSeekAsrResult>): AppError = when (result) {
        is AppResult.Failure -> result.error
        is AppResult.Success -> throw AssertionError("期望失败，实际成功：${result.data}")
    }

}
