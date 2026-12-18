package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** multipart 里音频字段名（DeepSeek 官方文档：`file`）。 */
const val DEEPSEEK_ASR_FILE_FIELD = "file"

/** 上传时给服务端的文件名。服务端按内容判断格式，扩展名只影响其日志。 */
const val DEEPSEEK_ASR_DEFAULT_FILE_NAME = "audio.wav"

private const val TAG = "DeepSeekAsrClient"

private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()

/**
 * DeepSeek 云端 ASR 的响应体。
 *
 * 官方只返回 `{request_id, text, duration_ms}`，**没有任何时间戳字段**，
 * 所以下游只能用 `TimestampType.CHUNK_LEVEL`，不能假装知道句级时间。
 */
data class DeepSeekAsrResult(
    val requestId: String?,
    val text: String,
    val durationMs: Long?,
)

/**
 * DeepSeek 云端 ASR 传输层。
 *
 * 只做四件事：发请求前校验硬限制、按官方 multipart 格式上传 WAV、解析响应、
 * 把 HTTP/网络失败翻译成中文可读的 [AppError]。不负责音频读取/切分（那是 provider 的事），
 * 也不负责读 SecretStore（API Key 由 `:app` 装配层从密钥存储取出后经 [AsrConfig.cloudApiKey] 传入）。
 *
 * @param config 云端参数（endpoint、超时、长度/大小上限）。
 * @param apiKey DeepSeek API Key。**只出现在请求头里，绝不进日志、detail、异常消息。**
 * @param httpClient 基础客户端；默认复用 [HttpClientFactory.generic] 的共享连接池，
 *   再通过 `newBuilder()` 派生带 180 秒超时的副本（普通请求 30 秒读超时不够 110 秒音频的上传+识别）。
 */
class DeepSeekAsrClient(
    config: AsrConfig = AsrConfig(),
    private val apiKey: String = config.cloudApiKey,
    private val httpClient: OkHttpClient = HttpClientFactory.generic,
) {

    private val endpoint: String = config.cloudEndpoint.ifBlank { AsrConfig.CLOUD_ENDPOINT }

    private val timeoutMs: Long =
        if (config.cloudTimeoutMs > 0L) config.cloudTimeoutMs else AsrConfig.CLOUD_TIMEOUT_MS

    private val client: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 上传一个已准备好的 WAV 并识别。
     *
     * 发请求前完成全部硬校验（未配置 Key、采样率不在白名单、时长 > 120 秒、体积 > 8 MiB），
     * 任何一条不满足都直接返回 Failure，**不会把请求发出去**：
     * 传上去再被 400/413 拒掉既浪费流量，错误信息也还是服务端的英文。
     *
     * @param wavBytes 16 bit PCM WAV 的完整字节（含头）。
     * @param durationMs 该段音频的时长；调用方应填实际边界与服务端口径的较严值。
     * @param sampleRate WAV 采样率（Hz）。
     * @param fileName multipart 里的文件名。
     */
    suspend fun transcribe(
        wavBytes: ByteArray,
        durationMs: Long,
        sampleRate: Int = AsrConfig.SAMPLE_RATE,
        fileName: String = DEEPSEEK_ASR_DEFAULT_FILE_NAME,
    ): AppResult<DeepSeekAsrResult> {
        val validationError = validateDeepSeekAsrInput(
            apiKey = apiKey,
            durationMs = durationMs,
            wavSizeBytes = wavBytes.size.toLong(),
            sampleRate = sampleRate,
        )
        if (validationError != null) {
            // 校验失败直接返回，不构造请求、不触发网络。
            return AppResult.Failure(validationError)
        }
        val request = buildDeepSeekAsrRequest(
            endpoint = endpoint,
            apiKey = apiKey,
            wavBytes = wavBytes,
            fileName = fileName,
        )
        return withContext(Dispatchers.IO) { execute(request) }
    }

    private fun execute(request: Request): AppResult<DeepSeekAsrResult> = try {
        client.newCall(request).execute().use { response ->
            // 响应体只在内存里读完用于解析；错误分支丢弃它，避免把服务端原文塞进 detail。
            val responseBody: String = response.body.string()
            if (response.isSuccessful) {
                parseDeepSeekAsrResponse(responseBody)
            } else {
                AppResult.Failure(mapDeepSeekHttpError(response.code))
            }
        }
    } catch (e: IOException) {
        AppResult.Failure(mapDeepSeekIOException(e))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // 兜底：detail 只放异常类名，避免把可能含 URL/响应片段的 message 泄漏给用户或日志。
        AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "云端语音识别失败，请稍后重试",
                detail = e::class.java.simpleName,
                retryable = false,
                cause = e,
            )
        )
    }
}

/** 未配置云端 Key 时的统一错误（provider 与 client 共用同一文案）。 */
fun missingDeepSeekApiKeyError(): AppError = AppError(
    code = ErrorCode.API_KEY_INVALID,
    message = "未配置 DeepSeek API Key，请前往「设置 → 模型」填写后重试",
    detail = "cloudApiKey is blank",
    retryable = false,
)

/**
 * 校验云端采样率是否在官方白名单内（纯函数）。
 *
 * 为什么必须本地拒绝：非白名单采样率服务端会按「格式错误」返回 400/413，
 * 用户看到的是含糊的英文错误；而真正的修复方法（转成 16 kHz）只能由我们给出。
 */
fun checkCloudSampleRate(sampleRate: Int): AppError? {
    if (sampleRate in AsrConfig.CLOUD_SUPPORTED_SAMPLE_RATES) return null
    return AppError(
        code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
        message = "云端语音识别不支持 ${sampleRate} Hz 采样率，请先转为 16 kHz 单声道",
        detail = "sampleRate=$sampleRate",
        retryable = false,
    )
}

/**
 * 发请求前的统一校验（纯函数）：Key 非空、音频非空、采样率白名单、120 秒 / 8 MiB 上限。
 *
 * 返回 null 表示可以发送；否则返回可直接展示给用户的 `AppError`。
 */
fun validateDeepSeekAsrInput(
    apiKey: String,
    durationMs: Long,
    wavSizeBytes: Long,
    sampleRate: Int,
): AppError? {
    if (apiKey.isBlank()) return missingDeepSeekApiKeyError()
    if (wavSizeBytes <= 0L) {
        return AppError(
            code = ErrorCode.AUDIO_EXTRACT_FAILED,
            message = "音频数据为空，无法上传识别",
            detail = "wavSizeBytes=$wavSizeBytes",
            retryable = false,
        )
    }
    checkCloudSampleRate(sampleRate)?.let { return it }
    return checkCloudLimits(durationMs, wavSizeBytes)
}

/**
 * 构造官方格式的 multipart 请求（纯函数，便于单测校验字段名/鉴权头）。
 *
 * 依据 docs/01-技术实施方案.md §5.3 与 docs/asr-feasibility.md：
 * `POST /v1/tools/asr`，`Authorization: Bearer <key>`，`multipart/form-data` 字段名 `file`。
 * 这里显式 `header("Authorization", ...)`：OkHttp 不会把它写进 URL 或错误信息。
 */
fun buildDeepSeekAsrRequest(
    endpoint: String,
    apiKey: String,
    wavBytes: ByteArray,
    fileName: String = DEEPSEEK_ASR_DEFAULT_FILE_NAME,
): Request {
    val filePart = wavBytes.toRequestBody(WAV_MEDIA_TYPE)
    val multipartBody = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart(DEEPSEEK_ASR_FILE_FIELD, fileName, filePart)
        .build()
    return Request.Builder()
        .url(endpoint)
        .header("Authorization", "Bearer $apiKey")
        .header("Accept", "application/json")
        .post(multipartBody)
        .build()
}

/**
 * 解析云端响应体（纯函数）。
 *
 * - `request_id` / `duration_ms` 缺失不视为失败（只影响排查与费用展示）；
 * - `text` 缺失或类型不对是失败：没有文本的 2xx 响应基本是网关/代理改写了 body；
 * - 解析失败的 detail 只放异常类名，**绝不把完整响应体写进 AppError**（响应里可能有用户音频转写文本）。
 */
fun parseDeepSeekAsrResponse(rawBody: String): AppResult<DeepSeekAsrResult> {
    if (rawBody.isBlank()) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "云端语音识别返回了空响应",
                detail = "empty response body",
                retryable = true,
            )
        )
    }
    val root: kotlinx.serialization.json.JsonElement = try {
        Json.parseToJsonElement(rawBody)
    } catch (e: Exception) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "云端语音识别返回的数据格式异常",
                detail = "json parse failed: ${e::class.java.simpleName}",
                retryable = true,
            )
        )
    }
    if (root !is JsonObject) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "云端语音识别返回的数据格式异常",
                detail = "unexpected json root type",
                retryable = true,
            )
        )
    }
    val text = root.stringField("text")
        ?: return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "云端语音识别结果缺少文本字段",
                detail = "missing field: text",
                retryable = false,
            )
        )
    return AppResult.Success(
        DeepSeekAsrResult(
            requestId = root.stringField("request_id"),
            text = text,
            durationMs = root.longField("duration_ms"),
        )
    )
}

/**
 * HTTP 状态码到 [AppError] 的映射（纯函数）。
 *
 * 按任务约定：401/403 → 认证类（`API_KEY_INVALID`）；429 → 限流（retryable=true）；
 * 408/504 是官方声明的超时类错误 → 超时；其余一律 `UNKNOWN`（不猜具体业务含义）。
 * detail 只写 `HTTP <code>`，绝不附带响应体。
 */
fun mapDeepSeekHttpError(httpCode: Int): AppError = when (httpCode) {
    401, 403 -> AppError(
        code = ErrorCode.API_KEY_INVALID,
        message = "DeepSeek 语音识别鉴权失败，请检查 API Key 是否正确",
        detail = "HTTP $httpCode",
        retryable = false,
    )

    429 -> AppError(
        code = ErrorCode.RATE_LIMITED,
        message = "云端语音识别请求过于频繁（并发超限），请稍后重试",
        detail = "HTTP 429",
        retryable = true,
    )

    408, 504 -> AppError(
        code = ErrorCode.PROVIDER_TIMEOUT,
        message = "云端语音识别超时，请检查网络后重试",
        detail = "HTTP $httpCode",
        retryable = true,
    )

    else -> AppError(
        code = ErrorCode.UNKNOWN,
        message = "云端语音识别失败（HTTP $httpCode），请稍后重试",
        detail = "HTTP $httpCode",
        retryable = httpCode in 500..599,
    )
}

/**
 * 网络异常到 [AppError] 的映射（纯函数）。
 *
 * 超时（含 OkHttp 的 callTimeout 触发）/ 网络不可达是两类不同的问题：
 * 前者给 `PROVIDER_TIMEOUT`，后者给 `NETWORK`。detail 只写异常类名，不携带异常 message。
 */
fun mapDeepSeekIOException(e: IOException): AppError = when (e) {
    is SocketTimeoutException, is InterruptedIOException -> AppError(
        code = ErrorCode.PROVIDER_TIMEOUT,
        message = "云端语音识别请求超时，请检查网络后重试",
        detail = e::class.java.simpleName,
        retryable = true,
        cause = e,
    )

    else -> AppError(
        code = ErrorCode.NETWORK,
        message = "云端语音识别网络请求失败，请检查网络连接",
        detail = e::class.java.simpleName,
        retryable = true,
        cause = e,
    )
}

/**
 * 只接受 JSON 字符串字段；数字/布尔/对象/JsonNull 都视为缺失。
 *
 * 为什么要单独判 `JsonNull`：它继承自 `JsonPrimitive`，直接 `as? JsonPrimitive` 会拿到
 * `content == "null"` 的假字符串。
 */
private fun JsonObject.stringField(name: String): String? {
    val element = this[name] ?: return null
    if (element is JsonNull) return null
    if (element !is JsonPrimitive) return null
    if (!element.isString) return null
    return element.content
}

/** 读取整数字段；缺失或不是数字返回 null（不把错误格式当 0）。 */
private fun JsonObject.longField(name: String): Long? {
    val element = this[name] ?: return null
    if (element is JsonNull) return null
    if (element !is JsonPrimitive) return null
    return element.content.toLongOrNull()
}

/** 测试与排查用的日志辅助：只写非敏感摘要（requestId、字数、错误行）。 */
internal fun logDeepSeekAsrSuccess(result: DeepSeekAsrResult) {
    AppLogger.i(
        TAG,
        "云端 ASR 成功：requestId=${result.requestId ?: "-"}，文本字数=${result.text.length}",
    )
}
