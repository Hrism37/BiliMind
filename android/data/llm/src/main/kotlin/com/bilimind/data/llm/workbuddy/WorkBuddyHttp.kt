package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.NetworkErrors
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource

/**
 * WorkBuddy 传输层：只做「发请求 / 收响应 / 把失败翻译成 AppError」这三件事。
 *
 * 刻意不包含的东西（都是为了守住单一职责）：
 * - **不刷新 token**。检测到会话失效只返回 `detail = "auth_expired"` 的 Failure，
 *   刷新+重试由上层 provider 做。传输层保持无状态，才能被多个协程并发复用而不会
 *   出现"两个请求同时刷新、互相覆盖对方的新 token"的经典竞态。
 * - **不拼业务 body**。请求体由上层用 kotlinx.serialization 组好再传进来，
 *   这样模型名、温度这些参数的改动不需要动传输层。
 * - **不解析 SSE**。流式响应原样交出去（[WbStreamResponse]），由 [WorkBuddySseParser] 处理。
 *
 * 传入的 [client] 用 `HttpClientFactory.generic`（全局共享连接池，省掉重复 TLS 握手）。
 * 流式请求会基于它派生一个"读超时 = 0"的客户端，见 [streamClient]。
 */
class WorkBuddyHttp(
    private val client: OkHttpClient,
    private val json: Json = WB_JSON,
) {

    private companion object {
        const val TAG = "WbHttp"

        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 普通 JSON 请求的超时（秒）。与 HttpClientFactory 的默认读超时一致。 */
        const val JSON_READ_TIMEOUT_SECONDS = 30L

        /** 流式请求的建连超时（秒）。 */
        const val STREAM_CONNECT_TIMEOUT_SECONDS = 30L
    }

    /**
     * 流式专用客户端：**读超时设成 0（无限）**。
     *
     * 为什么必须这么做：模型在吐第一个字之前可能有十几秒的"思考"静默期，
     * 吐字过程中也可能因为排队而停顿。用 30 秒读超时会让正常的长回答被
     * `SocketTimeoutException` 腰斩——这是流式接入最容易踩的坑。
     * 无限读超时不会真的挂死：调用方（UI）取消协程时 OkHttp 的 call 会被取消，
     * 或者用 callTimeout 兜底。
     *
     * 用 `newBuilder()` 而不是新建 OkHttpClient：共享同一个连接池 / 线程池，
     * 这是 OkHttp 官方推荐的"按请求微调参数"的方式。
     */
    private val streamClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(STREAM_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * GET，返回响应体原文。
     *
     * 返回 String 而不是解析好的对象：本协议的三个 GET（auth/state、auth/token、/v3/config）
     * 的 data 结构完全不同，让调用方各自用 [WbEnvelopeCodec] 解，传输层不必知道有几种 schema。
     */
    suspend fun getJson(url: String, headers: Map<String, String>): AppResult<String> =
        executeJson(
            Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .get()
                .build(),
        )

    /**
     * POST JSON，返回响应体原文。语义同 [getJson]。
     */
    suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        body: String,
    ): AppResult<String> = executeJson(
        Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build(),
    )

    /**
     * 发起流式对话请求。**成功时返回的 [WbStreamResponse] 必须由调用方 close()**，
     * 否则连接泄漏（连接池里的 socket 不会被回收，久了就是 Too many open files）。
     *
     * 非 2xx 时把响应体读出来做错误分类，然后关掉 response——错误响应不是 SSE，
     * 留在那里只会让调用方误以为拿到了流。
     */
    suspend fun streamChat(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
    ): AppResult<WbStreamResponse> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val response: Response = try {
            streamClient.newCall(request).execute()
        } catch (e: IOException) {
            // 建连阶段的失败（DNS、TLS、被墙）走统一映射，文案和其他网络请求保持一致。
            AppLogger.w(TAG, "streamChat 建连失败：${e.message}")
            return@withContext AppResult.Failure(NetworkErrors.fromIOException(e))
        }

        if (!response.isSuccessful) {
            // 错误体一定不是 SSE（是 JSON 信封或网关 HTML），可以安全地整体读出来。
            val raw: String? = try {
                response.body.string()
            } catch (e: IOException) {
                // 读错误体本身失败（连接已被对端掐断）时不能让原始错误丢失，
                // 用状态码兜底分类，至少能告诉用户"401 / 500"。
                AppLogger.w(TAG, "读取错误响应体失败：${e.message}")
                null
            }
            response.close()
            AppLogger.w(TAG, "streamChat HTTP ${response.code}")
            return@withContext AppResult.Failure(wbHttpError(response.code, raw))
        }

        AppResult.Success(WbStreamResponse(response, json))
    }

    /**
     * 普通 JSON 请求的公共执行路径。
     *
     * 注意这里读的是 `body.string()`：普通接口的响应体很小（几 KB），一次性读进内存最简单；
     * 流式接口绝不能走这条路，否则要等整个回答生成完才能返回，用户看到的就是"卡住"。
     */
    private suspend fun executeJson(request: Request): AppResult<String> = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                val raw: String = response.body.string()
                if (response.isSuccessful) {
                    AppResult.Success(raw)
                } else {
                    AppLogger.w(TAG, "HTTP ${response.code} ${request.url.encodedPath}")
                    AppResult.Failure(wbHttpError(response.code, raw))
                }
            }
        } catch (e: IOException) {
            AppLogger.w(TAG, "请求失败 ${request.url.encodedPath}：${e.message}")
            AppResult.Failure(NetworkErrors.fromIOException(e))
        }
    }
}

/**
 * 一个已建立、尚未消费的流式响应。
 *
 * 为什么不直接把 `Response` 交给上层：上层如果忘了关，编译期不会报错、运行期只泄漏；
 * 包一层 [java.io.Closeable] 并提供一个 [chunks]，让"取流"和"关闭"都只有一个正确入口。
 *
 * 生命周期约定：**必须在 [chunks] 收集完之后（或取消时）调用 [close]**。
 * 收集过程中取消协程会抛 CancellationException，调用方应在 finally 里 close。
 */
class WbStreamResponse internal constructor(
    private val response: Response,
    private val json: Json,
) : java.io.Closeable {

    /** HTTP 状态码。200 之外理论上不会构造出本对象，保留给日志/调试用。 */
    val httpCode: Int get() = response.code

    /** 响应体字节流。直接暴露给上层是为了让上层自己决定用哪种解析（默认 [chunks]）。 */
    val source: BufferedSource get() = response.body.source()

    /**
     * 解析成事件流。
     *
     * 每次调用都会重新读 socket，所以**只应调用一次**；需要多次消费请在上层自己缓存。
     * 这点在注释里写清楚，比在运行期抛异常更友好。
     */
    fun chunks(onWarn: (String) -> Unit = { AppLogger.w("WbSse", it) }): Flow<WbStreamChunk> =
        WorkBuddySseParser.parse(response.body.source(), json, onWarn)

    override fun close() {
        // close 幂等：OkHttp 的 Response.close() 对同一对象重复调用是安全的。
        response.close()
    }
}
