package com.bilimind.data.llm.openai

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiChatResponse
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容协议的 AI Provider（`POST {baseUrl}/chat/completions`，SSE 流式 + 非流式）。
 *
 * 覆盖 DeepSeek 官方接口与任意自定义 OpenAI 兼容服务（`ProviderKind.OPENAI_COMPATIBLE` /
 * `ProviderKind.DEEPSEEK` 的配置都由本实现服务）：协议差异只在 URL 与密钥，不复制代码。
 *
 * 与其他实现的分工：
 * - 不在这里做 token 估算、上下文裁剪、重试与降级；调用方（总结/对话引擎）负责。
 * - 密钥从 [SecretStore] 按 `SecretKeys.apiKey(config.id)` 现取，配置对象不含明文。
 * - 凡是失败一律变成 [AiStreamEvent.Error]，`streamChat` 不向调用方抛非取消类异常；
 *   [CancellationException] 原样穿透，用于「停止生成」。
 *
 * 契约：
 * - [streamChat] 的 `Delta` 拼接结果 == 非流式 [chat] 的文本；
 * - 思考过程只以 [AiStreamEvent.Reasoning] 发出，绝不计入 `Delta` / [chat] 文本；
 * - 从未发出任何内容时以明确错误结束（不假装成功返回空串）；
 * - 收到 `[DONE]` 后不再发任何事件；
 * - `usage` 只在请求带了 `stream_options.include_usage` 时才由 SSE 末尾返回，缺失时为 null。
 */
class OpenAiCompatAiProvider(
    private val secrets: SecretStore,
    private val baseClient: OkHttpClient = HttpClientFactory.generic,
) : AiProvider {

    override val id: String = "openai_compat"

    override val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE

    override fun streamChat(config: AiProviderConfig, request: AiChatRequest): Flow<AiStreamEvent> =
        channelFlow {
            runStream(config, request)
        }

    override suspend fun chat(config: AiProviderConfig, request: AiChatRequest): AppResult<AiChatResponse> {
        val text = StringBuilder()
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var failure: AppError? = null
        var sawReasoning = false
        streamChat(config, request).collect { event ->
            when (event) {
                is AiStreamEvent.Delta -> text.append(event.text)
                is AiStreamEvent.Reasoning -> sawReasoning = true
                is AiStreamEvent.Done -> {
                    promptTokens = event.usagePrompt
                    completionTokens = event.usageCompletion
                }
                is AiStreamEvent.Error -> failure = event.error
            }
        }
        val error = failure
        if (error != null) return AppResult.Failure(error)
        if (text.isEmpty()) {
            return AppResult.Failure(if (sawReasoning) reasoningOnlyError() else emptyResponseError())
        }
        return AppResult.Success(AiChatResponse(text.toString(), promptTokens, completionTokens))
    }

    /** 流式请求主流程。所有失败都以事件收尾，不抛出。 */
    private suspend fun ProducerScope<AiStreamEvent>.runStream(
        config: AiProviderConfig,
        request: AiChatRequest,
    ) {
        val url = buildChatCompletionsUrl(config.baseUrl)
        if (url == null) {
            send(AiStreamEvent.Error(invalidBaseUrlError(config)))
            return
        }
        val apiKey = when (val read = secrets.get(SecretKeys.apiKey(config.id))) {
            is AppResult.Success -> read.data?.trim().orEmpty()
            is AppResult.Failure -> {
                send(AiStreamEvent.Error(read.error))
                return
            }
        }
        if (apiKey.isEmpty()) {
            send(AiStreamEvent.Error(apiKeyMissingError(config)))
            return
        }

        val useSse = request.stream && config.supportsStream
        val httpRequest = buildChatHttpRequest(
            config = config,
            request = request,
            url = url,
            apiKey = apiKey,
        )
        // 按配置里的超时单独建 client：超时是 provider 级配置，改动不应影响其他 client。
        val timeoutMs = config.timeoutMs.coerceIn(1_000L, 300_000L)
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val call = client.newCall(httpRequest)

        // OkHttp 的 execute()/read 阻塞，不响应协程取消；用 Job 完成回调主动 cancel 底层的 call。
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        var failure: AppError? = null
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var response: Response? = null
        try {
            // 所有阻塞读写都必须在 IO 调度器上（主线程会抛 NetworkOnMainThreadException）；
            // send 是 SendChannel 方法，可从任意线程安全调用，不受 Flow 上下文不变式限制。
            withContext(Dispatchers.IO) {
                response = call.execute()
                val code = response!!.code
                if (code !in 200..299) {
                    val raw = readBodySafely(response!!)
                    failure = httpError(config, code, raw)
                    AppLogger.w(TAG, "OpenAI 兼容接口返回 HTTP $code providerId=${config.id}")
                } else if (useSse) {
                    val outcome = readSseStream(response!!, config)
                    failure = outcome.failure
                    promptTokens = outcome.promptTokens
                    completionTokens = outcome.completionTokens
                } else {
                    val raw = readBodySafely(response!!)
                    when (val parsed = parseNonStreamResponse(raw)) {
                        is AppResult.Success -> {
                            // 非流式请求也按「Delta → Done」发事件，调用方无需区分两种模式。
                            if (parsed.data.text.isNotEmpty()) send(AiStreamEvent.Delta(parsed.data.text))
                            promptTokens = parsed.data.promptTokens
                            completionTokens = parsed.data.completionTokens
                        }
                        is AppResult.Failure -> {
                            failure = parsed.error
                            AppLogger.w(TAG, "OpenAI 兼容接口响应解析失败 providerId=${config.id}")
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (call.isCanceled() || !isActive) {
                // 上层取消（停止生成 / 离开页面）：用 CancellationException 结束，不报错。
                throw CancellationException("OpenAI 兼容请求已取消")
            }
            failure = AppError(
                code = ErrorCode.NETWORK,
                message = "无法连接「${config.displayName.ifBlank { config.id }}」，请检查网络后重试",
                detail = "io: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(MAX_DETAIL_LENGTH)}",
                retryable = true,
                cause = e,
            )
            AppLogger.w(TAG, "OpenAI 兼容请求网络异常 providerId=${config.id}", e)
        } finally {
            cancelHandle?.dispose()
            runCatching { response?.close() }
        }

        val error = failure
        if (error != null) {
            send(AiStreamEvent.Error(error))
        } else {
            send(AiStreamEvent.Done(promptTokens, completionTokens))
        }
    }

    /** 读取 SSE 行（在 IO 线程调用），累积内容并返回事件/用量/错误。流中途失败保留已发内容并以错误收尾。 */
    private suspend fun ProducerScope<AiStreamEvent>.readSseStream(
        response: Response,
        config: AiProviderConfig,
    ): StreamOutcome {
        var emitted = false
        var sawReasoning = false
        var done = false
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        val source = response.body.source()
        var streamError: AppError? = null
        val rawLines = StringBuilder()
        var sawData = false
        val accumulator = SseDataAccumulator()

        // 返回 true 表示该负载要求停止（[DONE] 或流内错误）。
        suspend fun consume(payload: String): Boolean {
            if (payload == "[DONE]") {
                done = true
                return true
            }
            val event = parseSseData(payload) ?: return false
            if (event.error != null) {
                streamError = event.error
                return true
            }
            event.promptTokens?.let { promptTokens = it }
            event.completionTokens?.let { completionTokens = it }
            val reasoning = event.reasoning
            if (!reasoning.isNullOrEmpty()) {
                sawReasoning = true
                send(AiStreamEvent.Reasoning(reasoning))
            }
            val delta = event.delta
            if (!delta.isNullOrEmpty()) {
                emitted = true
                send(AiStreamEvent.Delta(delta))
            }
            return false
        }

        var stop = false
        while (!stop && isActive) {
            val line = source.readUtf8Line() ?: break
            val normalized = line.removePrefix("\uFEFF")
            if (normalized.startsWith("data:")) sawData = true
            if (normalized.isNotEmpty()) {
                if (rawLines.isNotEmpty()) rawLines.append('\n')
                rawLines.append(normalized)
            }
            for (payload in accumulator.onLine(line)) {
                stop = consume(payload)
                if (stop) break
            }
        }
        if (!stop) {
            for (payload in accumulator.flush()) {
                stop = consume(payload)
                if (stop) break
            }
        }
        val error = streamError
        if (error != null) return StreamOutcome(failure = error)

        // 服务端忽略 stream 参数、直接回普通 JSON（非 SSE）时回退到非流式解析；
        // 以前这些行全部被跳过，最终只报「模型没有返回任何内容」，表现为流式无输出。
        if (!sawData && !emitted && isActive) {
            val raw = rawLines.toString().trim()
            if (raw.isNotEmpty()) {
                when (val parsed = parseNonStreamResponse(raw)) {
                    is AppResult.Success -> {
                        if (parsed.data.text.isNotEmpty()) {
                            send(AiStreamEvent.Delta(parsed.data.text))
                        }
                        return StreamOutcome(
                            promptTokens = parsed.data.promptTokens,
                            completionTokens = parsed.data.completionTokens,
                        )
                    }
                    is AppResult.Failure -> {
                        AppLogger.w(TAG, "OpenAI 兼容非 SSE 响应解析失败 providerId=${config.id}")
                        return StreamOutcome(failure = parsed.error)
                    }
                }
            }
        }

        if (!emitted) {
            if (sawReasoning) {
                AppLogger.w(TAG, "OpenAI 兼容 SSE 只返回了思考过程 providerId=${config.id}")
                return StreamOutcome(failure = reasoningOnlyError())
            }
            AppLogger.w(TAG, "OpenAI 兼容 SSE 未返回任何内容 providerId=${config.id}")
            return StreamOutcome(failure = emptyResponseError())
        }
        return StreamOutcome(promptTokens = promptTokens, completionTokens = completionTokens)
    }

    private fun readBodySafely(response: Response): String = try {
        response.body.string()
    } catch (e: IOException) {
        ""
    }

    private data class StreamOutcome(
        val failure: AppError? = null,
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
    )

    internal companion object {
        const val TAG = "OpenAiCompat"
    }
}

private const val MAX_DETAIL_LENGTH = 200
private const val MEDIA_TYPE_JSON = "application/json; charset=utf-8"

// ───────────────────────── 纯函数：便于 JVM 单测覆盖 ─────────────────────────

internal val WIRE_JSON = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private val VERSION_SEGMENT_REGEX = Regex("/v\\d+[a-z0-9]*$", RegexOption.IGNORE_CASE)

/**
 * 把用户填的 `baseUrl` 归一成 chat completions 端点。
 *
 * 规则：
 * - 空串或不是 http(s):// 开头 → null（由调用方给出「接口地址无效」的可读错误）；
 * - 已以 `/chat/completions` 结尾 → 原样；
 * - 路径以版本段结尾（`/v1`、`/v4`、`/v1beta` 等，常见于各家兼容地址）→ 直接拼 `/chat/completions`；
 * - 否则补 `/v1/chat/completions`（DeepSeek 官方 `https://api.deepseek.com` 属于此类）。
 *
 * 非标准路径（例如 `/beta`、`/v1/messages`）请用户直接填到版本段或完整端点。
 */
internal fun buildChatCompletionsUrl(baseUrl: String): String? {
    val trimmed = baseUrl.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase()
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
    if (lower.endsWith("/chat/completions")) return trimmed
    return if (VERSION_SEGMENT_REGEX.containsMatchIn(trimmed)) {
        "$trimmed/chat/completions"
    } else {
        "$trimmed/v1/chat/completions"
    }
}

/**
 * 组装 `/chat/completions` 请求。
 *
 * 关键：请求体的 `Content-Type` 永远是 `application/json`，即使响应使用 SSE。
 * `Content-Type` 描述的是**请求体**格式；曾经在流式时把请求体标成 `text/event-stream`，
 * DeepSeek 等网关会因此直接返回 HTTP 415，导致总结/对话全部失败。
 * 响应是否流式只通过 `stream` 字段与 `Accept: text/event-stream` 协商。
 */
internal fun buildChatHttpRequest(
    config: AiProviderConfig,
    request: AiChatRequest,
    url: String,
    apiKey: String,
): Request {
    val useSse = request.stream && config.supportsStream
    val payload = buildChatBody(config, request, stream = useSse)
    return Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $apiKey")
        .header("Accept", if (useSse) "text/event-stream" else "application/json")
        .post(payload.toRequestBody(MEDIA_TYPE_JSON.toMediaType()))
        .build()
}

/**
 * 组装请求体。`model` 允许空串（部分本地网关不需要），其余字段总是带上，
 * 方便用户在各家兼容服务上看到与官方 SDK 相同的请求。
 */
internal fun buildChatBody(config: AiProviderConfig, request: AiChatRequest, stream: Boolean): String {
    val messages: JsonArray = buildJsonArray {
        mergeSystemMessages(request.messages).forEach { message ->
            val item: JsonObject = buildJsonObject {
                put("role", wireRoleName(message.role))
                put("content", message.content)
            }
            add(item)
        }
    }
    val model = request.modelId.ifBlank { config.modelId }.trim()
    val maxTokens = if (request.maxOutputTokens > 0) request.maxOutputTokens else config.maxOutputTokens
    val body: JsonObject = buildJsonObject {
        put("model", model)
        put("messages", messages)
        put("stream", stream)
        put("temperature", request.temperature.coerceIn(0.0, 2.0))
        put("max_tokens", maxTokens.coerceAtLeast(1))
    }
    return body.toString()
}

/** 角色枚举 → 线上 JSON 的 role 字符串。 */
internal fun wireRoleName(role: ChatRole): String = when (role) {
    ChatRole.SYSTEM -> "system"
    ChatRole.USER -> "user"
    ChatRole.ASSISTANT -> "assistant"
}

/**
 * 合并连续/分散的 SYSTEM 消息为一个：OpenAI 兼容服务对多 system 的支持不一致，
 * 且部分网关会把非首条 system 降级成 user。合并后按出现顺序以空行连接放在最前，
 * 其他消息保持原相对顺序（多轮对话顺序即历史顺序，不能被重排）。
 */
internal fun mergeSystemMessages(messages: List<AiMessage>): List<AiMessage> {
    val systemTexts = messages.asSequence()
        .filter { it.role == ChatRole.SYSTEM }
        .map { it.content.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    val others = messages.filter { it.role != ChatRole.SYSTEM }
    if (systemTexts.isEmpty()) return others
    return listOf(AiMessage(ChatRole.SYSTEM, systemTexts.joinToString("\n\n"))) + others
}

/**
 * 解析单条 SSE `data:` 负载。
 *
 * 返回 null 表示该行不值得处理（非 JSON、未知结构、没有任何可提取字段）。
 * 可提取字段：
 * - `choices[0].delta.content` / `choices[0].message.content` / `choices[0].text`（兼容旧接口）；
 * - `choices[0].delta.reasoning_content` / `message.reasoning_content`（兼容 `reasoning` 字段）
 *   作为独立的思考过程，不混入 `delta`；
 * - `usage.prompt_tokens` / `usage.completion_tokens`（流式末尾的用量块，常与 choices 并存）；
 * - 顶层 `error`（服务端在流中断时可能以 JSON 形式返回）。
 *
 * 注意：思考过程（DeepSeek `reasoning_content`）进入 [SseEvent.reasoning]，绝不进入
 * [SseEvent.delta]：正文区与最终回答只包含 `content`，由调用方决定是否展示思考过程。
 */
internal fun parseSseData(payload: String): SseEvent? {
    val obj = parseJsonObject(payload) ?: return null
    val errorElement = obj["error"]
    if (errorElement != null && errorElement !is JsonNull) {
        val message = extractErrorMessage(payload) ?: "未知错误"
        return SseEvent(
            error = AppError(
                code = ErrorCode.UNKNOWN,
                message = "模型服务返回错误：$message",
                detail = truncateForDetail("stream_error: $message"),
                retryable = true,
            ),
        )
    }
    val prompt = usageToken(obj, "prompt_tokens")
    val completion = usageToken(obj, "completion_tokens")
    val delta = extractContentFromChoices(obj)
    val reasoning = extractReasoningFromChoices(obj)
    if (delta.isNullOrEmpty() && reasoning.isNullOrEmpty() && prompt == null && completion == null) return null
    return SseEvent(
        delta = delta,
        reasoning = reasoning,
        promptTokens = prompt,
        completionTokens = completion,
    )
}

/** 解析非流式 `/chat/completions` 响应体。 */
internal fun parseNonStreamResponse(raw: String): AppResult<AiChatResponse> {
    val obj = parseJsonObject(raw)
    if (obj == null) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "模型服务返回了无法解析的响应，请检查接口地址是否为 OpenAI 兼容接口",
                detail = truncateForDetail("invalid_json: $raw"),
                retryable = true,
            ),
        )
    }
    val errorElement = obj["error"]
    if (errorElement != null && errorElement !is JsonNull) {
        val message = extractErrorMessage(raw) ?: "未知错误"
        return AppResult.Failure(
            AppError(
                code = ErrorCode.UNKNOWN,
                message = "模型服务返回错误：$message",
                detail = truncateForDetail(message),
                retryable = true,
            ),
        )
    }
    val text = extractContentFromChoices(obj)
    if (text.isNullOrEmpty()) {
        val hasReasoning = !extractReasoningFromChoices(obj).isNullOrEmpty()
        return AppResult.Failure(if (hasReasoning) reasoningOnlyError() else emptyResponseError())
    }
    return AppResult.Success(
        AiChatResponse(
            text = text,
            promptTokens = usageToken(obj, "prompt_tokens"),
            completionTokens = usageToken(obj, "completion_tokens"),
        ),
    )
}

/**
 * HTTP 非 2xx → 可读错误。先看状态码，再看响应体的服务端错误信息做细分
 * （400 常见的两类：上下文超长、额度不足；各家的 message 用词不同，只按要求匹配）。
 */
internal fun httpError(config: AiProviderConfig, code: Int, rawBody: String): AppError {
    val context = config.displayName.ifBlank { "模型服务" }
    val message = extractErrorMessage(rawBody)
    val detail = buildString {
        append("HTTP ").append(code)
        if (!message.isNullOrBlank()) append(": ").append(message.take(MAX_DETAIL_LENGTH))
    }
    return when (code) {
        401, 403 -> AppError(
            code = ErrorCode.API_KEY_INVALID,
            message = "$context：鉴权失败，请检查 API Key 或访问权限",
            detail = detail,
            retryable = false,
        )
        402 -> AppError(
            code = ErrorCode.QUOTA_EXCEEDED,
            message = "$context：账户余额或额度不足，请充值或更换 Key",
            detail = detail,
            retryable = false,
        )
        404 -> AppError(
            code = ErrorCode.PROVIDER_UNSUPPORTED,
            message = "$context：接口地址不存在（HTTP 404），请检查模型配置里的接口地址",
            detail = detail,
            retryable = false,
        )
        408 -> AppError(
            code = ErrorCode.PROVIDER_TIMEOUT,
            message = "$context：服务器报告请求超时，请稍后重试",
            detail = detail,
            retryable = true,
        )
        413 -> AppError(
            code = ErrorCode.CONTEXT_OVERFLOW,
            message = "$context：提交内容超出服务端大小限制，请缩短文本后重试",
            detail = detail,
            retryable = false,
        )
        429 -> AppError(
            code = ErrorCode.RATE_LIMITED,
            message = "$context：请求过于频繁或额度已用尽，请稍后重试",
            detail = detail,
            retryable = true,
        )
        400 -> when {
            looksLikeContextOverflow(message.orEmpty()) -> AppError(
                code = ErrorCode.CONTEXT_OVERFLOW,
                message = "$context：输入内容超出模型上下文限制，请缩短文本或更换上下文更大的模型",
                detail = detail,
                retryable = false,
            )
            looksLikeQuota(message.orEmpty()) -> AppError(
                code = ErrorCode.QUOTA_EXCEEDED,
                message = "$context：额度不足或账户余额不足",
                detail = detail,
                retryable = false,
            )
            else -> AppError(
                code = ErrorCode.UNKNOWN,
                message = "$context：请求被拒绝（HTTP 400），请检查模型名称与参数配置",
                detail = detail,
                retryable = false,
            )
        }
        in 500..599 -> AppError(
            code = ErrorCode.NETWORK,
            message = "$context：服务端错误（HTTP $code），请稍后重试",
            detail = detail,
            retryable = true,
        )
        else -> AppError(
            code = ErrorCode.UNKNOWN,
            message = "$context：请求失败（HTTP $code）",
            detail = detail,
            retryable = code in 400..599,
        )
    }
}

internal fun emptyResponseError(): AppError = AppError(
    code = ErrorCode.UNKNOWN,
    message = "模型没有返回任何内容，请重试",
    detail = "empty_response",
    retryable = true,
)

/** 只拿到思考过程、没有正文：比「没有返回任何内容」更具体，提示用户可以回去关掉深度思考。 */
internal fun reasoningOnlyError(): AppError = AppError(
    code = ErrorCode.UNKNOWN,
    message = "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考",
    detail = "reasoning_only",
    retryable = true,
)

internal fun invalidBaseUrlError(config: AiProviderConfig): AppError = AppError(
    code = ErrorCode.PROVIDER_UNSUPPORTED,
    message = "「${config.displayName.ifBlank { config.id }}」的接口地址无效，请到「模型」页填写以 http:// 或 https:// 开头的地址",
    detail = "invalid_base_url",
    retryable = false,
)

internal fun apiKeyMissingError(config: AiProviderConfig): AppError = AppError(
    code = ErrorCode.API_KEY_INVALID,
    message = "「${config.displayName.ifBlank { config.id }}」还没有配置 API Key，请到「模型」页填写",
    detail = "missing_api_key",
    retryable = false,
)

/** 从任意错误响应体中尽力提取人类可读信息（`error.message` / `error` 字符串 / `message` / `msg` / `detail`）。 */
internal fun extractErrorMessage(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val obj = parseJsonObject(trimmed)
    if (obj == null) return trimmed.take(MAX_DETAIL_LENGTH)
    val err = obj["error"]
    if (err is JsonObject) {
        (err["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
        (err["code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
    }
    (err as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
    (obj["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
    (obj["msg"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
    (obj["detail"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
    return null
}

internal fun parseJsonObject(raw: String): JsonObject? = try {
    WIRE_JSON.parseToJsonElement(raw) as? JsonObject
} catch (e: Exception) {
    null
}

private fun usageToken(obj: JsonObject, field: String): Int? {
    val usage = obj["usage"] as? JsonObject ?: return null
    return (usage[field] as? JsonPrimitive)?.intOrNull
}

/** 取 `choices[0]` 的文本：`delta.content`、`message.content`、`text` 三选一（兼容流式/非流式/旧接口）。 */
private fun extractContentFromChoices(obj: JsonObject): String? {
    val choices = obj["choices"] as? JsonArray ?: return null
    val first = choices.firstOrNull() as? JsonObject ?: return null
    val delta = first["delta"] as? JsonObject
    val message = first["message"] as? JsonObject
    return contentText(delta?.get("content"))
        ?: contentText(message?.get("content"))
        ?: contentText(first["text"])
}

/**
 * 取 `choices[0]` 的思考过程：`delta.reasoning_content`、`delta.reasoning`、
 * `message.reasoning_content`、`message.reasoning` 依次兜底（不同兼容服务的字段名不同）。
 */
private fun extractReasoningFromChoices(obj: JsonObject): String? {
    val choices = obj["choices"] as? JsonArray ?: return null
    val first = choices.firstOrNull() as? JsonObject ?: return null
    val delta = first["delta"] as? JsonObject
    val message = first["message"] as? JsonObject
    return contentText(delta?.get("reasoning_content"))
        ?: contentText(delta?.get("reasoning"))
        ?: contentText(message?.get("reasoning_content"))
        ?: contentText(message?.get("reasoning"))
}

/** content 可能是字符串，也可能是 `[{type:"text", text:"..."}]` 数组；null/空串返回 null。 */
private fun contentText(element: JsonElement?): String? = when (element) {
    null -> null
    is JsonNull -> null
    is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotEmpty() }
    is JsonArray -> element.asSequence()
        .mapNotNull { part ->
            // 数组元素既可能是纯字符串，也可能是 `{type:"text", text:"..."}` 对象。
            val text = when (part) {
                is JsonObject -> (part["text"] as? JsonPrimitive)?.contentOrNull
                    ?: (part["content"] as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> part.contentOrNull
                else -> null
            }
            text?.takeIf { it.isNotEmpty() }
        }
        .joinToString("")
        .takeIf { it.isNotEmpty() }
    else -> null
}

private fun looksLikeContextOverflow(text: String): Boolean {
    if (text.isBlank()) return false
    val lower = text.lowercase()
    val patterns = listOf(
        "context length", "context_length", "maximum context", "context window",
        "context size", "too many tokens", "prompt is too long", "input is too long",
        "reduce the length", "too long", "exceeds the maximum",
    )
    if (patterns.any { lower.contains(it) }) return true
    if (lower.contains("上下文") && (lower.contains("长") || lower.contains("超") || lower.contains("上限"))) return true
    return lower.contains("tokens") && (lower.contains("limit") || lower.contains("max") || lower.contains("exceed"))
}

private fun looksLikeQuota(text: String): Boolean {
    if (text.isBlank()) return false
    val lower = text.lowercase()
    val patterns = listOf(
        "insufficient_quota", "insufficient quota", "quota exceeded", "exceeded your current quota",
        "insufficient balance", "insufficient_balance", "billing", "余额不足", "额度不足", "欠费", "充值",
    )
    return patterns.any { lower.contains(it) }
}

private fun truncateForDetail(raw: String): String {
    val oneLine = raw.replace(Regex("\\s+"), " ").trim()
    return if (oneLine.length <= MAX_DETAIL_LENGTH) oneLine else oneLine.take(MAX_DETAIL_LENGTH) + "…"
}

/** 单条 SSE 数据解析结果；error 非空时其余字段无意义。 */
internal data class SseEvent(
    val delta: String? = null,
    val reasoning: String? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val error: AppError? = null,
)
