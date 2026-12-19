package com.bilimind.app.di

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.llm.ConnectionTester
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/**
 * 给 [AiModelRepository] 补上真实连接测试的装饰器。
 *
 * 为什么不在 `:core:database` 的 `AiModelRepositoryImpl` 里直接实现 `testConnection`：
 * 数据库层不应依赖网络与 LLM 协议（[ConnectionTester] 在 `:data:llm`，依赖 `:core:network`），
 * 反向依赖会让模块边界失效。所以做成装饰器放在组合根（:app）旁边，由 `AppGraph` 统一装配；
 * 除 `testConnection` 外的所有方法都原样委托，不改变仓储的任何语义。
 *
 * 为什么 `testConnection` 要自己读 Key 再传进去：Key 以 [SecretKeys.apiKey] 为键存在
 * [SecretStore]，只有这里知道「配置 id → 密钥键」的映射；[ConnectionTester] 不直接读 Key，
 * 这样它在单测里可以完全用假响应驱动，不需要伪造密钥存储。
 */
class ConnectionTestingAiModelRepository(
    private val delegate: AiModelRepository,
    private val secretStore: SecretStore,
    private val tester: ConnectionTester,
) : AiModelRepository {

    override fun observeProviders(): Flow<List<AiProviderConfig>> = delegate.observeProviders()

    override suspend fun getProvider(id: String): AiProviderConfig? = delegate.getProvider(id)

    override suspend fun saveProvider(config: AiProviderConfig): AppResult<Unit> =
        delegate.saveProvider(config)

    override suspend fun deleteProvider(id: String): AppResult<Unit> = delegate.deleteProvider(id)

    override suspend fun setDefaultForSummary(id: String): AppResult<Unit> =
        delegate.setDefaultForSummary(id)

    override suspend fun setDefaultForChat(id: String): AppResult<Unit> =
        delegate.setDefaultForChat(id)

    override suspend fun saveApiKey(providerId: String, apiKey: String): AppResult<Unit> =
        delegate.saveApiKey(providerId, apiKey)

    override suspend fun deleteApiKey(providerId: String): AppResult<Unit> =
        delegate.deleteApiKey(providerId)

    /**
     * 真实连接测试：读配置 → 读 Key（仅 OpenAI 兼容 / DeepSeek）→ 调 [ConnectionTester]。
     *
     * 返回类型保持 `AppResult<ConnectionTestReport>`：配置不存在或密钥读不出来属于
     * 「测试没能开始」，用 Failure 让界面按错误处理；一旦开始探测，六项结果都在报告里，
     * 不再把「探测失败」伪装成异常。
     */
    override suspend fun testConnection(id: String): AppResult<ConnectionTestReport> {
        val config = delegate.getProvider(id)
            ?: return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "模型配置不存在，可能已被删除，请刷新模型列表后重试",
                    detail = "provider_not_found: $id",
                    retryable = false,
                )
            )
        val apiKey: String? = if (config.kind == ProviderKind.WORKBUDDY) {
            // WorkBuddy 的凭据是 SecretStore 里的整套登录态，由 ConnectionTester 经 WorkBuddyAuth
            // 读取；这里不碰 provider.<id>.api_key，避免把「登录态」和「API Key」混为一谈。
            null
        } else {
            when (val read = secretStore.get(SecretKeys.apiKey(id))) {
                is AppResult.Failure -> return AppResult.Failure(
                    AppError(
                        code = read.error.code,
                        message = "读取「${config.displayName.ifBlank { config.id }}」的 API Key 失败：" +
                            read.error.message,
                        detail = read.error.detail,
                        retryable = read.error.retryable,
                        cause = read.error.cause,
                    )
                )
                is AppResult.Success -> read.data
            }
        }
        return try {
            AppResult.Success(tester.test(config, apiKey))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // ConnectionTester 的契约是不抛业务异常；走到这里说明是意料外的编码/环境问题。
            // 仍包成 Failure 交给界面，而不是把未捕获异常抛进 ViewModel 的协程。
            AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "连接测试执行时出现意外错误，请重试",
                    detail = "unexpected: ${e.javaClass.simpleName}",
                    retryable = true,
                    cause = e,
                )
            )
        }
    }
}
