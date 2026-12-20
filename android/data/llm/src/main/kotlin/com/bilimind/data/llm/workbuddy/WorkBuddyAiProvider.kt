package com.bilimind.data.llm.workbuddy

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
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val TAG = "WbProvider"

/**
 * WorkBuddy（腾讯 CodeBuddy 企业版网关）的 [AiProvider] 实现。
 *
 * ## 为什么这个类不持有 token
 *
 * [AiProviderConfig] 里只有 `hasKey: Boolean`，没有任何字段能装下 token——这是刻意的：
 * 配置对象会被 Room 持久化、被 UI 复制、被日志打印，绝不能让凭据从那里流出去。
 * 所以 token 只在**每次调用时**从 [WorkBuddyAuth] 现取，取完即用，用完即弃。
 *
 * ## 为什么 chat() 内部要绕回流式
 *
 * 上游 `stream=false` 会被直接拒绝（HTTP 400 / code 11101，见
 * `docs/04-workbuddy-protocol.md` 第 6 节）。所以非流式接口只能**在本地聚合流式结果**：
 * 收集全部 `delta.content` 拼成完整文本。代价是一次请求仍然要走完整个流，但这是
 * 上游能力决定的，不是实现偷懒。注释写在这里，避免后来者以为是多余的一层。
 */
class WorkBuddyAiProvider(
    private val http: WorkBuddyHttp,
    private val auth: WorkBuddyAuth,
) : AiProvider {

    override val id: String = PROVIDER_ID

    override val kind: ProviderKind = ProviderKind.WORKBUDDY

    // ------------------------------------------------------------------
    // 流式对话
    // ------------------------------------------------------------------

    override fun streamChat(config: AiProviderConfig, request: AiChatRequest): Flow<AiStreamEvent> = flow {
        val bodyJson = buildChatBody(config, request)
        val url = WorkBuddyWire.url(WorkBuddyWire.PATH_CHAT)

        // 必须用 when 而不是 `if (x is Failure) return`：Kotlin 的智能转换只对
        // 正向分支（is Success）成立，否定式提前返回不会把类型收窄到 Success，
        // 后面的 `.data` 会直接解析失败。
        val response = when (val opened = openStreamWithAuthRetry(url, bodyJson)) {
            is AppResult.Failure -> {
                emit(AiStreamEvent.Error(opened.error))
                return@flow
            }

            is AppResult.Success -> opened.data
        }
        var usagePrompt: Int? = null
        var usageCompletion: Int? = null
        var failure: AppError? = null

        try {
            response.chunks().collect { chunk ->
                when (chunk) {
                    is WbStreamChunk.Content ->
                        if (chunk.text.isNotEmpty()) emit(AiStreamEvent.Delta(chunk.text))

                    // 思维链独立成 Reasoning 事件，由 UI 决定是否展示；绝不混进 Delta。
                    is WbStreamChunk.Reasoning ->
                        if (chunk.text.isNotEmpty()) emit(AiStreamEvent.Reasoning(chunk.text))

                    is WbStreamChunk.Usage -> {
                        usagePrompt = chunk.prompt
                        usageCompletion = chunk.completion
                    }

                    is WbStreamChunk.Done -> Unit
                }
            }
        } catch (e: CancellationException) {
            // 用户点「停止」走的是取消，不是错误：必须原样抛出，否则 Flow 会把它
            // 当成"下游正常结束"，界面上的停止按钮就永远等不到真正的取消信号。
            throw e
        } catch (e: Exception) {
            failure = mapThrowable(e)
        } finally {
            // 生命周期约定见 WbStreamResponse：不关闭就是连接池泄漏。
            // 放在 finally 是为了覆盖"取消"和"异常"两条路径。
            response.close()
        }

        val error = failure
        if (error != null) {
            AppLogger.w(TAG, "流式读取中断：${error.code} ${error.detail.orEmpty()}")
            emit(AiStreamEvent.Error(error))
            return@flow
        }

        emit(AiStreamEvent.Done(usagePrompt, usageCompletion))
    }

    // ------------------------------------------------------------------
    // 非流式对话（本地聚合）
    // ------------------------------------------------------------------

    override suspend fun chat(
        config: AiProviderConfig,
        request: AiChatRequest,
    ): AppResult<AiChatResponse> {
        val text = StringBuilder()
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var failure: AppError? = null
        var sawReasoning = false

        // 上游不支持 stream=false，所以这里必须走流式再聚合（原因见类注释）。
        streamChat(config, request.copy(stream = true)).collect { event ->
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

        // 一个字符都没吐且没报错，多半是上游静默断了连接；当成错误比返回空字符串诚实。
        if (text.isEmpty()) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = if (sawReasoning) {
                        "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考"
                    } else {
                        "模型没有返回任何内容，请重试"
                    },
                    detail = if (sawReasoning) "reasoning_only" else "empty_stream",
                    retryable = true,
                ),
            )
        }

        return AppResult.Success(
            AiChatResponse(
                text = text.toString(),
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 鉴权
    // ------------------------------------------------------------------

    /**
     * 取凭据。本地已知过期时先刷新，避免发一个必然 401 的请求。
     */
    private suspend fun obtainCredential(): AppResult<WbCredential> {
        val cached = when (val first = auth.loadCredential()) {
            is AppResult.Failure -> return first
            is AppResult.Success -> first.data
        } ?: return AppResult.Failure(noCredentialError())

        if (!cached.isExpired()) return AppResult.Success(cached)

        AppLogger.i(TAG, "凭据已过期，先刷新再请求")
        return refreshAndReload()
    }

    /** 刷新一次并重新读取。刷新成功但读回来仍过期时**不递归**，如实返回最新的凭据。 */
    private suspend fun refreshAndReload(): AppResult<WbCredential> {
        when (val refreshed = auth.refresh()) {
            is AppResult.Failure -> return AppResult.Failure(refreshed.error)
            is AppResult.Success -> Unit
        }

        val credential = when (val reloaded = auth.loadCredential()) {
            is AppResult.Failure -> return reloaded
            is AppResult.Success -> reloaded.data
        } ?: return AppResult.Failure(noCredentialError())

        return AppResult.Success(credential)
    }

    /**
     * 打开流，鉴权失败时刷新并重试**一次**。
     *
     * 为什么只重试一次：如果刷新之后仍然被判定失效，说明不是"token 过期"而是
     * 账号被踢下线 / 权限被回收，无限重试只会把用户卡在原地转圈，不如直接把
     * 错误交给界面去引导重新登录。
     *
     * 为什么只在**建流阶段**重试：内容已经开始吐之后再重试会导致前半段回答重复。
     * 宁可让用户重发一次，也不能拼出一段前后重复的文本。
     */
    private suspend fun openStreamWithAuthRetry(
        url: String,
        bodyJson: String,
    ): AppResult<WbStreamResponse> {
        val credential = when (val credentialResult = obtainCredential()) {
            is AppResult.Failure -> return credentialResult
            is AppResult.Success -> credentialResult.data
        }
        val firstAttempt = http.streamChat(url, headersFor(credential), bodyJson)
        val firstError = when (firstAttempt) {
            is AppResult.Success -> return firstAttempt
            is AppResult.Failure -> firstAttempt.error
        }

        if (!isAuthExpired(firstError)) return AppResult.Failure(firstError)

        AppLogger.w(TAG, "上游判定鉴权失效，刷新后重试一次")
        val retryCredential = when (val refreshed = refreshAndReload()) {
            is AppResult.Failure -> return refreshed
            is AppResult.Success -> refreshed.data
        }
        return http.streamChat(url, headersFor(retryCredential), bodyJson)
    }

    private fun headersFor(credential: WbCredential): Map<String, String> =
        WorkBuddyWire.chatHeaders(
            token = credential.accessToken,
            uid = credential.uid,
            domain = credential.domain,
        )

    private fun noCredentialError(): AppError = AppError(
        code = ErrorCode.API_KEY_INVALID,
        message = "请先登录 WorkBuddy 账号",
        detail = "no_credential",
        retryable = false,
    )

    private companion object {
        const val PROVIDER_ID = "workbuddy"
    }
}

// ----------------------------------------------------------------------
// 请求体组装（internal + 纯函数，便于单测直接断言）
// ----------------------------------------------------------------------

/**
 * 组装 `/v2/chat/completions` 的请求体。
 *
 * 三个硬性约束（都来自实测协议，不要"顺手优化"）：
 * 1. `stream` 恒为 `true`——上游不接受 false。
 * 2. `max_tokens` 以配置值为上限（请求可以更小、不能放大）：超了会被 11101 拒。
 * 3. system 消息必须合并（见 [mergeSystemMessages]）。
 */
internal fun buildChatBody(config: AiProviderConfig, request: AiChatRequest): String {
    val messages = mergeSystemMessages(request.messages)

    val messageArray: JsonArray = buildJsonArray {
        messages.forEach { message ->
            // 显式 add(JsonObject)：buildJsonArray 的 add(JsonElement) 重载要求类型明确，
            // 直接 add(buildJsonObject { ... }) 在部分 Kotlin 版本上会推断失败。
            val item: JsonObject = buildJsonObject {
                put("role", message.role.wireName())
                put("content", message.content)
            }
            add(item)
        }
    }

    val body: JsonObject = buildJsonObject {
        // 优先用本次请求上指定的模型：同一份配置可能被界面临时切成别的模型试效果，
        // 而配置对象是长期存在的（来自 Room），不该被一次临时选择改写。
        put("model", request.modelId.ifBlank { config.modelId })
        put("messages", messageArray)
        // 采样参数优先用本次请求指定的值；请求侧留空/非法才回落配置。
        // max_tokens 仍以配置值为上限（上游超限会回 11101），请求只能更小不能更大。
        put("stream", true)
        put("temperature", request.temperature.coerceIn(0.0, 2.0))
        put("max_tokens", maxTokens(config, request))
    }
    return body.toString()
}

private fun maxTokens(config: AiProviderConfig, request: AiChatRequest): Int {
    val configured = config.maxOutputTokens
    val requested = request.maxOutputTokens
    return when {
        requested <= 0 -> configured
        configured <= 0 -> requested
        else -> minOf(requested, configured)
    }
}

/**
 * 把散落在对话中段的 SYSTEM 消息全部抽出来，合并成**最前面的一条**。
 *
 * 为什么要合并而不是原样发：WorkBuddy CN 网关在插件链路里有 `midConvoSystemMessages`
 * 的概念（见调研记录），对"对话中段插入 system"的处理方式不稳定——有的模型会忽略它，
 * 有的会直接报错。合并到开头是唯一在所有模型上都成立的形态。
 *
 * 顺序约束：非 system 消息的相对顺序必须保持不变。对话历史是有时序的，
 * 哪怕只是把两条 user 换位置，模型看到的就是另一段对话。
 */
internal fun mergeSystemMessages(messages: List<AiMessage>): List<AiMessage> {
    val systemTexts = messages
        .filter { it.role == ChatRole.SYSTEM }
        .map { it.content.trim() }
        .filter { it.isNotEmpty() }
    val others = messages.filter { it.role != ChatRole.SYSTEM }

    if (systemTexts.isEmpty()) return others

    // 用空行拼接而不是换行：多条 system 通常是彼此独立的指令块，
    // 单换行会让它们被读成同一段连续句子。
    val merged = AiMessage(role = ChatRole.SYSTEM, content = systemTexts.joinToString("\n\n"))
    return listOf(merged) + others
}

/** 枚举 → 上游要的小写字符串。用 `when` 而不是 `name.lowercase()`，改枚举时编译期就会报错。 */
internal fun ChatRole.wireName(): String = when (this) {
    ChatRole.USER -> "user"
    ChatRole.ASSISTANT -> "assistant"
    ChatRole.SYSTEM -> "system"
}

/** 判断一个错误是不是"需要刷新 token"。类型优先，字符串兜底。 */
internal fun isAuthExpired(error: AppError): Boolean =
    error.cause is WorkBuddyAuthExpired ||
        error.detail == "auth_expired" ||
        error.code == ErrorCode.API_KEY_INVALID

/**
 * 把流读取阶段的异常转成结构化错误。
 *
 * 传输层已经处理了建连错误，能走到这里的多半是"流读到一半断开"或"本地解析炸了"。
 * 前者对用户来说是网络问题，后者是内部问题，两者文案要分开，否则用户会被
 * 引导去检查网络，而其实是 App 的 bug。
 */
internal fun mapThrowable(e: Throwable): AppError {
    val code = when (e) {
        // SocketTimeoutException 是 InterruptedIOException 的子类，两者都按超时处理。
        is java.io.InterruptedIOException -> ErrorCode.PROVIDER_TIMEOUT

        is java.io.IOException -> ErrorCode.NETWORK
        is kotlinx.serialization.SerializationException -> ErrorCode.UNKNOWN
        else -> ErrorCode.UNKNOWN
    }
    val message = when (code) {
        ErrorCode.PROVIDER_TIMEOUT -> "等待模型响应超时，请重试"
        ErrorCode.NETWORK -> "网络连接中断，请检查网络后重试"
        else -> "处理模型返回内容时出错"
    }
    // detail 只放类型名，不放 message：异常 message 里可能夹带上游返回的片段。
    return AppError(
        code = code,
        message = message,
        detail = e::class.java.simpleName,
        retryable = code != ErrorCode.UNKNOWN,
        cause = e,
    )
}
