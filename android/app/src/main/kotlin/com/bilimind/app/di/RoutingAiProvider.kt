package com.bilimind.app.di

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiChatResponse
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * 把「按 [AiProviderConfig.kind] 选择实现」包装成一个 [AiProvider]。
 *
 * 为什么需要这一层：`VideoSummarizerImpl` / `VideoChatEngineImpl` 的构造只收一个
 * `AiProvider`，而真正决定协议的 `kind` 在每次请求的 `config` 里（用户可以在总结和
 * 对话用不同服务商）。这个委托在**每次调用**时现按 `config.kind` 选实现，
 * 不做任何缓存，也不读磁盘/密钥。
 *
 * `id` / `kind` 对引擎无意义（引擎只用 `chat` / `streamChat`），这里给固定值；
 * 任何直接按 id 找实现的调用方应改用 [AppGraph.aiProviderFor]。
 */
class RoutingAiProvider(
    private val resolve: (ProviderKind) -> AiProvider?,
) : AiProvider {

    override val id: String = "routed"

    override val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE

    override fun streamChat(
        config: AiProviderConfig,
        request: AiChatRequest,
    ): Flow<AiStreamEvent> {
        val delegate = resolve(config.kind)
            ?: return flowOf(AiStreamEvent.Error(unsupported(config.kind)))
        return delegate.streamChat(config, request)
    }

    override suspend fun chat(
        config: AiProviderConfig,
        request: AiChatRequest,
    ): AppResult<AiChatResponse> {
        val delegate = resolve(config.kind)
            ?: return AppResult.Failure(unsupported(config.kind))
        return delegate.chat(config, request)
    }

    private fun unsupported(kind: ProviderKind): AppError = AppError(
        code = ErrorCode.PROVIDER_UNSUPPORTED,
        message = "当前版本不支持 ${kind.name} 类型的服务商，请在模型页选择其他类型。",
        retryable = false,
    )
}
