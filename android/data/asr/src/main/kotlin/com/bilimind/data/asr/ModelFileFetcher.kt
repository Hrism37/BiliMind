package com.bilimind.data.asr

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 一次模型文件下载响应的最小抽象：状态码 + Content-Range + 响应体流。
 *
 * 不直接把 OkHttp 的 `Response` 交给 [SenseVoiceModelManager]：管理器只需要这三样东西，
 * 抽成接口后单测用内存流即可覆盖 200/206/截断/续传/取消全部分支，不依赖真实网络。
 * 调用方必须 [close]（用 `use`），否则底层连接不会归还连接池。
 */
class ModelFetchResult(
    /** HTTP 状态码；200 表示忽略 Range 从头返回，206 表示按 Range 续传。 */
    val code: Int,
    /** 响应头 `Content-Range` 原值（如 `bytes 1024-2047/2048`）；200 时为 null。 */
    val contentRange: String?,
    /** 响应体字节流，由调用方读取。 */
    val body: InputStream,
    private val onClose: () -> Unit = {},
) : Closeable {
    override fun close() {
        runCatching { body.close() }
        runCatching { onClose() }
    }
}

/**
 * 模型文件下载传输层。
 *
 * 为什么是接口而不是直接注入 `OkHttp Call.Factory`：单测要模拟 206 续传、200 忽略 Range、
 * 中途截断、挂起后取消，这些用 `Call.Factory` 的假实现需要实现整个 OkHttp `Call` 接口，
 * 又脆又长；用内存流实现本接口只需十几行，且生产实现（[OkHttpModelFileFetcher]）很薄。
 */
interface ModelFileFetcher {
    /**
     * 打开下载响应。
     *
     * @param url 模型文件直链（可能 302 到 CDN）。
     * @param rangeStart 已下载字节数；> 0 时请求 `Range: bytes=rangeStart-`。
     * @return 响应描述；HTTP 错误码由调用方解释，不进异常路径。
     * @throws IOException 网络层失败（连接重置、超时等）。
     */
    suspend fun fetch(url: String, rangeStart: Long): ModelFetchResult
}

/**
 * 基于 OkHttp 的生产实现。
 *
 * 用 `enqueue` + `suspendCancellableCoroutine` 而不是阻塞 `execute()`：协程取消时
 * 能立刻 `call.cancel()` 断开连接，不会把已取消的下载继续跑完再返回；
 * `Call.Factory` 由组合根注入（通常是 [com.bilimind.core.network.HttpClientFactory.download]，
 * 读取超时放宽到 60s）。
 */
class OkHttpModelFileFetcher(
    private val callFactory: Call.Factory,
) : ModelFileFetcher {

    override suspend fun fetch(url: String, rangeStart: Long): ModelFetchResult {
        val request = Request.Builder()
            .url(url)
            .apply {
                if (rangeStart > 0L) {
                    header("Range", "bytes=$rangeStart-")
                }
            }
            .build()
        val call = callFactory.newCall(request)
        val response: Response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    // 取消与回调可能并发：已取消时直接关掉响应，避免连接泄漏。
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            })
        }
        return ModelFetchResult(
            code = response.code,
            contentRange = response.header("Content-Range"),
            body = response.body.byteStream(),
            onClose = { response.close() },
        )
    }
}
