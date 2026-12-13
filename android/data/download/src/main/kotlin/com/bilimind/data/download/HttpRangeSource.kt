package com.bilimind.data.download

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.errorOrNull
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.core.network.NetworkErrors
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val HTTP_OK = 200
internal const val HTTP_PARTIAL_CONTENT = 206
internal const val HTTP_UNAUTHORIZED = 401
internal const val HTTP_FORBIDDEN = 403
internal const val HTTP_RANGE_NOT_SATISFIABLE = 416

/**
 * 401/403 的 `detail` 标记。
 *
 * 为什么用 `detail` 而不是只看 `ErrorCode`：B站直链过期（签名参数到期）与「真的没权限」
 * 都落在 `NO_PERMISSION` 上，但只有前者可以通过重新拉 playurl 解决。
 * 用 detail 打标记，刷新逻辑就能精确区分这两种情况，不会拿「无权限」去掩盖真正的问题，
 * 也不会对真正无权限的资源反复刷新 URL —— 那就是在绕过访问控制了。
 */
internal const val DETAIL_URL_EXPIRED = "http_401_or_403"

/** 探测 / 下载用的响应头摘要。只保留下载真正用得到的字段。 */
data class HttpHead(
    val code: Int,
    val contentLength: Long,
    val acceptRanges: String?,
    val contentRange: String?,
    val etag: String?,
    val lastModified: String?,
) {
    /**
     * 是否声明支持字节区间。
     *
     * 用 `contains("bytes", ignoreCase = true)` 而不是等值比较：现实中既有
     * `Accept-Ranges: bytes`，也有 `Accept-Ranges: Bytes` 和带空格的变体。
     * 注意这只是「声明」，最终仍要由 [RangeProbe] 用真实 206 响应确认。
     */
    val acceptsByteRanges: Boolean
        get() = acceptRanges?.contains("bytes", ignoreCase = true) == true
}

/**
 * 一次可读的字节流响应。
 *
 * 只有 200/206 才会被 [DownloadHttpClient] 包装成 Success 返回，其余状态码一律变成 Failure，
 * 因此这里 [code] 的取值只有这两种，[stream] 理论上非空（仍保留可空是为了让调用方必须显式处理，
 * 而不是靠一个 `!!` 蒙过去）。**用完必须 [close]**，否则连接不会归还连接池。
 */
class HttpStream(
    val code: Int,
    val contentLength: Long,
    val contentRange: String?,
    val stream: InputStream?,
    private val closer: (() -> Unit)? = null,
) : Closeable {

    override fun close() {
        // 先关流再关响应：OkHttp 要求 body 关闭后才能安全复用连接。
        // 用 try/finally 保证即使流关闭抛异常，响应句柄也会被释放。
        try {
            stream?.close()
        } finally {
            closer?.invoke()
        }
    }
}

/**
 * 下载引擎对 HTTP 的最小依赖面。
 *
 * 之所以抽出接口而不是直接吃 `OkHttpClient`：本模块的单测必须能在纯 JVM 上跑，
 * 而 libs.versions.toml 里没有 MockWebServer 坐标，任务约束也不允许为单测新增依赖。
 * 有了这个接口，单测注入 [FakeDownloadHttp][com.bilimind.data.download.FakeDownloadHttp] 即可，
 * 不需要起真实服务器。
 */
interface DownloadHttpClient {

    /** HEAD 探测。实现方必须把非 2xx 状态码翻译成 Failure。 */
    suspend fun head(url: String, headers: Map<String, String>): AppResult<HttpHead>

    /**
     * 发一个带 `Range: bytes=start-end` 的 GET。
     *
     * [start] 与 [end] 都是**闭区间**端点（end 含），与 `DownloadChunkEntity.startByte/endByte`
     * 的语义保持一致——块边界只有一种语义，才不会在续传时差一个字节。
     */
    suspend fun openRange(
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long,
    ): AppResult<HttpStream>
}

/**
 * 真实实现：复用 [HttpClientFactory.download]。
 *
 * 不自己 new 一个 OkHttpClient：全局单例共享连接池与线程池，下载和 API 请求之间的
 * TLS 握手、DNS 缓存都能复用；而且 `download` 那个实例的读超时已经放宽到 60 秒，
 * 正是分块下载需要的。
 *
 * 主构造函数是 internal 且带 [OkHttpClient]：okhttp 在本模块是 `implementation` 依赖，
 * 公共 API 不应该把 implementation 里的类型暴露出去。
 */
class OkHttpDownloadClient internal constructor(
    private val client: OkHttpClient,
) : DownloadHttpClient {

    constructor() : this(HttpClientFactory.download)

    override suspend fun head(url: String, headers: Map<String, String>): AppResult<HttpHead> =
        withContext(Dispatchers.IO) {
            try {
                val request = newRequestBuilder(url, headers).head().build()
                // use 会把 Response 关掉；HEAD 没有 body 可读，只看头。
                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code != HTTP_OK && code != HTTP_PARTIAL_CONTENT) {
                        return@withContext AppResult.Failure(httpError(code, "探测下载地址", null))
                    }
                    AppResult.Success(
                        HttpHead(
                            code = code,
                            contentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L,
                            acceptRanges = response.header("Accept-Ranges"),
                            contentRange = response.header("Content-Range"),
                            etag = response.header("ETag"),
                            lastModified = response.header("Last-Modified"),
                        )
                    )
                }
            } catch (e: IOException) {
                AppResult.Failure(NetworkErrors.fromIOException(e))
            } catch (e: IllegalArgumentException) {
                // OkHttp 的 url(String) 对非法地址抛 IllegalArgumentException，不是 IOException。
                AppResult.Failure(
                    AppError(ErrorCode.INVALID_URL, "下载地址无效", e.message, retryable = false, cause = e)
                )
            }
        }

    override suspend fun openRange(
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long,
    ): AppResult<HttpStream> = withContext(Dispatchers.IO) {
        try {
            val request = newRequestBuilder(url, headers)
                .header("Range", "bytes=$start-$end")
                .build()
            val response = client.newCall(request).execute()
            val code = response.code
            if (code != HTTP_OK && code != HTTP_PARTIAL_CONTENT) {
                // 错误响应要把 body 读掉再关：不读就关连接，部分 CDN 会记一条「客户端中断」。
                val snippet = try {
                    response.body.string().take(ERROR_SNIPPET_CHARS)
                } catch (e: IOException) {
                    null
                }
                response.close()
                return@withContext AppResult.Failure(httpError(code, "下载", snippet))
            }
            AppResult.Success(
                HttpStream(
                    code = code,
                    contentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L,
                    contentRange = response.header("Content-Range"),
                    stream = response.body.byteStream(),
                    // 不在这里 close：连接要活到调用方读完为止，由 HttpStream.close 负责释放。
                    closer = { response.close() },
                )
            )
        } catch (e: IOException) {
            AppResult.Failure(NetworkErrors.fromIOException(e))
        } catch (e: IllegalArgumentException) {
            AppResult.Failure(
                AppError(ErrorCode.INVALID_URL, "下载地址无效", e.message, retryable = false, cause = e)
            )
        }
    }

    private fun newRequestBuilder(url: String, headers: Map<String, String>): Request.Builder {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
    }

    private companion object {
        const val ERROR_SNIPPET_CHARS = 256
    }
}

/**
 * B站音频流下载适配层。
 *
 * 这一层解决三个只有真实环境才会遇到的问题：
 *
 * 1. **直链有时效**。playurl 返回的 URL 带签名参数，几分钟后就过期，长下载必然中途 403。
 *    遇到 401/403 时调用注入的 [urlRefresher] 重新取一次 URL，然后**只重试一次**。
 *    绝不无限重试同一个 URL —— 那既没用又像在压测对方的鉴权。
 * 2. **必须带 Referer**。不带 Referer 时 B站 CDN 会直接 403，这是最常见的「代码看着没错但下不动」。
 * 3. **UA 要像浏览器**。复用 [HttpClientFactory.DEFAULT_UA]，与接口请求保持一致。
 *
 * 合规红线：本类只处理「用户本来有权访问、只是签名过期」的情形。刷新失败后如实返回
 * `NO_PERMISSION`，不做任何绕过登录 / 付费 / 风控的尝试。
 */
class HttpRangeSource(
    private val client: DownloadHttpClient,
    initialUrl: String,
    private val urlRefresher: (suspend () -> AppResult<String>)? = null,
    extraHeaders: Map<String, String> = emptyMap(),
) {

    /** 当前生效的直链。刷新后会被替换，因此用 @Volatile 保证所有下载协程都读到新值。 */
    @Volatile
    var url: String = initialUrl
        private set

    /**
     * 请求头。顺序上**调用方的头放最后**，让它能覆盖默认值：
     * B站某些音频 CDN 需要登录态 Cookie 或特定 UA，业务方比本模块更清楚该给什么。
     * 但 Referer 与 UA 的默认值必须有，否则绝大多数直链直接 403。
     */
    val headers: Map<String, String> = LinkedHashMap<String, String>().apply {
        put("Referer", BILIBILI_REFERER)
        put("User-Agent", HttpClientFactory.DEFAULT_UA)
        putAll(extraHeaders)
    }

    /** HEAD 探测；401/403 时刷新一次直链再重试。 */
    suspend fun head(): AppResult<HttpHead> =
        withExpiryRefresh("探测") { client.head(url, headers) }

    /** 带区间 GET；401/403 时刷新一次直链再重试。 */
    suspend fun openRange(start: Long, end: Long): AppResult<HttpStream> =
        withExpiryRefresh("下载") { client.openRange(url, headers, start, end) }

    private suspend fun <T> withExpiryRefresh(
        context: String,
        block: suspend () -> AppResult<T>,
    ): AppResult<T> {
        val first = block()
        val error = first.errorOrNull() ?: return first
        if (error.detail != DETAIL_URL_EXPIRED) return first
        val refresher = urlRefresher ?: return first
        AppLogger.w(TAG, "$context 时直链已失效（${error.code}），尝试刷新一次")
        val refreshed = refresher()
        val freshUrl = when (refreshed) {
            is AppResult.Success -> refreshed.data.trim()
            is AppResult.Failure -> return AppResult.Failure(refreshed.error)
        }
        if (freshUrl.isEmpty()) {
            return AppResult.Failure(
                AppError(ErrorCode.NO_PERMISSION, "刷新下载直链失败：服务端返回了空地址", "empty_url", retryable = false)
            )
        }
        url = freshUrl
        // 只重试一次：刷新后仍然 403 说明不是过期问题，继续刷只会在死循环里反复拿新签名。
        return block()
    }

    companion object {
        private const val TAG = "DlHttp"

        /** B站 CDN 的防盗链校验项，缺失即 403。 */
        const val BILIBILI_REFERER = "https://www.bilibili.com"
    }
}

/**
 * 下载场景的 HTTP 状态码 → [AppError] 映射。
 *
 * 为什么不全走 [NetworkErrors.fromHttpCode]：那个函数的文案是给 AI 接口用的，
 * 403 会显示成「鉴权失败，请检查 API Key」，放到下载里完全误导用户。
 * 这里只覆盖下载有特殊语义的几个码，其余沿用通用映射，避免重复维护。
 */
internal fun httpError(code: Int, context: String, bodySnippet: String?): AppError = when (code) {
    HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> AppError(
        code = ErrorCode.NO_PERMISSION,
        message = "$context：下载直链已失效或无权访问，请刷新后重试",
        detail = DETAIL_URL_EXPIRED,
        retryable = false,
    )
    HTTP_RANGE_NOT_SATISFIABLE -> AppError(
        code = ErrorCode.RANGE_UNSUPPORTED,
        message = "$context：服务器拒绝了该字节区间，无法分块续传",
        detail = "http_416",
        retryable = false,
    )
    else -> NetworkErrors.fromHttpCode(code, bodySnippet, context)
}
