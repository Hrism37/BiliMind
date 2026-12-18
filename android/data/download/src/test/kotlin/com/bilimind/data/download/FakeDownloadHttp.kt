package com.bilimind.data.download

import com.bilimind.core.common.result.AppResult

/**
 * 纯 JVM 的 [DownloadHttpClient] 测试替身：记录每次调用并返回预置结果。
 *
 * 类名与 `HttpRangeSource.kt` KDoc 里的 `[FakeDownloadHttp]` 引用保持一致，
 * 让单测无需 OkHttp / 真实网络即可注入下载源。它不是线程安全的——只用于顺序调用的单测。
 */
class FakeDownloadHttp(
    var headResult: AppResult<HttpHead> = AppResult.Success(
        HttpHead(
            code = HTTP_OK,
            contentLength = 0L,
            acceptRanges = RangeProbe.ACCEPT_RANGES_BYTES,
            contentRange = null,
            etag = null,
            lastModified = null,
        )
    ),
    var rangeResult: AppResult<HttpStream> = AppResult.Success(
        HttpStream(
            code = HTTP_PARTIAL_CONTENT,
            contentLength = 1L,
            contentRange = "bytes 0-0/1",
            stream = null,
        )
    ),
) : DownloadHttpClient {

    data class HeadCall(
        val url: String,
        val headers: Map<String, String>,
    )

    data class RangeCall(
        val url: String,
        val headers: Map<String, String>,
        val start: Long,
        val end: Long,
    )

    val headCalls: MutableList<HeadCall> = mutableListOf()
    val rangeCalls: MutableList<RangeCall> = mutableListOf()

    override suspend fun head(url: String, headers: Map<String, String>): AppResult<HttpHead> {
        headCalls += HeadCall(url = url, headers = headers)
        return headResult
    }

    override suspend fun openRange(
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long,
    ): AppResult<HttpStream> {
        rangeCalls += RangeCall(url = url, headers = headers, start = start, end = end)
        return rangeResult
    }
}
