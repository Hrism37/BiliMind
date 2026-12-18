package com.bilimind.data.download

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HttpRangeSource] 与 `httpError` 的纯 JVM 单测。
 *
 * 覆盖不经过 `AppLogger` 的路径：状态码 → [AppError] 映射、默认/自定义请求头、
 * 直链与请求头透传给 [DownloadHttpClient]、以及「非直链失效错误不触发刷新 / 直链失效但
 * 没有刷新器时原样返回」两条短路分支。
 *
 * 不覆盖「401/403 → 调用 urlRefresher 刷新后重试」：`withExpiryRefresh` 在调用刷新器前
 * 会先执行 `AppLogger.w`，而 `AppLogger` 走 `android.util.Log`；本模块单测不允许设置
 * `testOptions.unitTests.isReturnDefaultValues = true`，触发即抛 `not mocked`。
 */
class HttpRangeSourceTest {

    // ---------- httpError：状态码映射 ----------

    @Test
    fun `httpError 401 与 403 映射为直链失效且不可重试`() {
        val unauthorized = httpError(401, "获取播放地址", "unauthorized")
        assertEquals(ErrorCode.NO_PERMISSION, unauthorized.code)
        assertEquals(DETAIL_URL_EXPIRED, unauthorized.detail)
        assertFalse(unauthorized.retryable)
        assertTrue(unauthorized.message.contains("下载直链已失效"))

        val forbidden = httpError(403, "下载", null)
        assertEquals(ErrorCode.NO_PERMISSION, forbidden.code)
        assertEquals(DETAIL_URL_EXPIRED, forbidden.detail)
        assertFalse(forbidden.retryable)
    }

    @Test
    fun `httpError 416 映射为区间不支持且不可重试`() {
        val error = httpError(416, "分块下载", "range not satisfiable")
        assertEquals(ErrorCode.RANGE_UNSUPPORTED, error.code)
        assertEquals("http_416", error.detail)
        assertFalse(error.retryable)
        assertTrue(error.message.contains("无法分块续传"))
    }

    @Test
    fun `httpError 其余状态码沿用通用 HTTP 错误映射`() {
        val notFound = httpError(404, "下载", "not found")
        assertEquals(ErrorCode.VIDEO_NOT_FOUND, notFound.code)
        assertEquals("HTTP 404", notFound.detail)
        assertFalse(notFound.retryable)

        val limited = httpError(429, "下载", "slow down")
        assertEquals(ErrorCode.RATE_LIMITED, limited.code)
        assertEquals("HTTP 429", limited.detail)
        assertTrue(limited.retryable)

        val server = httpError(503, "下载", "unavailable")
        assertEquals(ErrorCode.NETWORK, server.code)
        assertEquals("HTTP 503", server.detail)
        assertTrue(server.retryable)
        assertTrue(server.message.contains("服务端错误（503）"))

        val bad = httpError(400, "下载", "bad request")
        assertEquals(ErrorCode.UNKNOWN, bad.code)
        assertEquals("bad request", bad.detail)
        assertFalse(bad.retryable)
    }

    // ---------- HttpRangeSource：请求头与 url ----------

    @Test
    fun `HttpRangeSource 默认请求头包含 Referer 与统一 UA`() {
        val source = HttpRangeSource(
            client = FakeDownloadHttp(),
            initialUrl = "https://example.com/a.m4a",
        )
        assertEquals("https://www.bilibili.com", source.headers["Referer"])
        assertEquals(HttpClientFactory.DEFAULT_UA, source.headers["User-Agent"])
        assertEquals(setOf("Referer", "User-Agent"), source.headers.keys)
    }

    @Test
    fun `HttpRangeSource 额外请求头可覆盖默认值且保留其余默认头`() {
        val source = HttpRangeSource(
            client = FakeDownloadHttp(),
            initialUrl = "https://example.com/a.m4a",
            extraHeaders = mapOf(
                "User-Agent" to "BiliMind-test",
                "Cookie" to "SESSDATA=x",
            ),
        )
        assertEquals("BiliMind-test", source.headers["User-Agent"])
        assertEquals("https://www.bilibili.com", source.headers["Referer"])
        assertEquals("SESSDATA=x", source.headers["Cookie"])
        assertEquals(3, source.headers.size)
    }

    @Test
    fun `HttpRangeSource 初始直链原样暴露`() {
        val source = HttpRangeSource(
            client = FakeDownloadHttp(),
            initialUrl = "https://example.com/a.m4a",
        )
        assertEquals("https://example.com/a.m4a", source.url)
    }

    // ---------- HttpRangeSource：透传给 DownloadHttpClient ----------

    @Test
    fun `HttpRangeSource head 向 client 传递当前直链与请求头并原样返回结果`() {
        val head = HttpHead(
            code = HTTP_OK,
            contentLength = 1024L,
            acceptRanges = "bytes",
            contentRange = null,
            etag = "\"etag-1\"",
            lastModified = null,
        )
        val fake = FakeDownloadHttp(headResult = AppResult.Success(head))
        val source = HttpRangeSource(
            client = fake,
            initialUrl = "https://example.com/a.m4a",
            extraHeaders = mapOf("X-Extra" to "1"),
        )

        val result = runBlocking { source.head() }

        val data = when (result) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> null
        }
        assertSame(head, data)
        val call = fake.headCalls.single()
        assertEquals("https://example.com/a.m4a", call.url)
        assertEquals(source.headers, call.headers)
        assertEquals("1", call.headers["X-Extra"])
    }

    @Test
    fun `HttpRangeSource openRange 向 client 传递闭区间端点并原样返回结果`() {
        val stream = HttpStream(
            code = HTTP_PARTIAL_CONTENT,
            contentLength = 100L,
            contentRange = "bytes 100-199/1000",
            stream = null,
        )
        val fake = FakeDownloadHttp(rangeResult = AppResult.Success(stream))
        val source = HttpRangeSource(
            client = fake,
            initialUrl = "https://example.com/a.m4a",
        )

        val result = runBlocking { source.openRange(100L, 199L) }

        val data = when (result) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> null
        }
        assertSame(stream, data)
        val call = fake.rangeCalls.single()
        assertEquals("https://example.com/a.m4a", call.url)
        assertEquals(100L, call.start)
        assertEquals(199L, call.end)
        assertEquals(source.headers, call.headers)
    }

    // ---------- HttpRangeSource：不触发刷新的短路分支 ----------

    @Test
    fun `HttpRangeSource 非直链失效错误不触发刷新且不改直链`() {
        var refresherCalls = 0
        val expected = AppError(
            code = ErrorCode.NETWORK,
            message = "网络连接失败",
            detail = "io",
            retryable = true,
        )
        val fake = FakeDownloadHttp(headResult = AppResult.Failure(expected))
        val source = HttpRangeSource(
            client = fake,
            initialUrl = "https://example.com/a.m4a",
            urlRefresher = {
                refresherCalls++
                AppResult.Success("https://example.com/b.m4a")
            },
        )

        val result = runBlocking { source.head() }

        assertEquals(0, refresherCalls)
        assertEquals("https://example.com/a.m4a", source.url)
        val actual = when (result) {
            is AppResult.Failure -> result.error
            is AppResult.Success -> null
        }
        assertSame(expected, actual)
    }

    @Test
    fun `HttpRangeSource 直链失效但没有刷新器时直接返回原错误`() {
        val expected = AppError(
            code = ErrorCode.NO_PERMISSION,
            message = "下载：下载直链已失效或无权访问，请刷新后重试",
            detail = DETAIL_URL_EXPIRED,
            retryable = false,
        )
        val fake = FakeDownloadHttp(rangeResult = AppResult.Failure(expected))
        val source = HttpRangeSource(
            client = fake,
            initialUrl = "https://example.com/original.m4a",
        )

        val result = runBlocking { source.openRange(0L, 0L) }

        val actual = when (result) {
            is AppResult.Failure -> result.error
            is AppResult.Success -> null
        }
        assertSame(expected, actual)
        assertEquals("https://example.com/original.m4a", source.url)
    }
}
