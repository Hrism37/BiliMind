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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ConnectionTestingAiModelRepository] 的单测：验证装饰器只接管 `testConnection`，
 * 其余方法原样委托；并验证「配置 id → SecretStore 里的 API Key 键」这段接线。
 *
 * 用假的 [AiModelRepository] + 内存 [SecretStore] + 拦截器版 [OkHttpClient] 驱动真实的
 * [ConnectionTester]：这样测的是装饰器接线本身，而不是把探测逻辑再 mock 一遍。
 */
class ConnectionTestingAiModelRepositoryTest {

    @Test
    fun openAiProvider_readsApiKeyFromSecretStoreAndReturnsProbeReport() = runBlocking {
        val delegate = FakeAiModelRepository(openAiConfig(id = "p1"))
        val store = FakeSecretStore(mutableMapOf(SecretKeys.apiKey("p1") to API_KEY))
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" -> FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
                req.body.contains("\"stream\":true") ->
                    FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
                else -> FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val repository = ConnectionTestingAiModelRepository(
            delegate = delegate,
            secretStore = store,
            tester = ConnectionTester(store, client),
        )

        val report = repository.testConnection("p1").requireSuccess()

        assertTrue(report.allPassed)
        assertTrue(report.streamOk)
        assertTrue(report.message.startsWith("连接测试通过："))
        // Key 必须按 provider id 从 SecretStore 读，并放进 Authorization 头。
        assertEquals(listOf(SecretKeys.apiKey("p1")), store.getKeys)
        assertEquals("Bearer $API_KEY", recorded[0].headers["Authorization"])
        // 装饰器只接管 testConnection，不得调用 delegate 的 testConnection。
        assertFalse(delegate.calls.contains("testConnection:p1"))
    }

    @Test
    fun workBuddyProvider_doesNotTouchApiKeyEntry() = runBlocking {
        val config = workBuddyConfig()
        val delegate = FakeAiModelRepository(config)
        val store = FakeSecretStore(workBuddySecrets())
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" -> FakeResponse(body = WB_CONFIG_JSON)
                else -> FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
            }
        }
        val repository = ConnectionTestingAiModelRepository(
            delegate = delegate,
            secretStore = store,
            tester = ConnectionTester(store, client),
        )

        val report = repository.testConnection(config.id).requireSuccess()

        assertTrue(report.allPassed)
        assertTrue(report.streamOk)
        // WorkBuddy 用整套登录态，不读 provider.<id>.api_key 这个键。
        assertTrue(store.getKeys.none { it == SecretKeys.apiKey(config.id) })
        assertTrue(store.getKeys.contains(SecretKeys.WORKBUDDY_ACCESS_TOKEN))
        assertEquals("Bearer $WB_TOKEN", recorded[0].headers["Authorization"])
        assertFalse(report.message.contains(WB_TOKEN))
    }

    @Test
    fun missingProvider_returnsFailureWithoutNetworkOrSecretAccess() = runBlocking {
        val delegate = FakeAiModelRepository(provider = null)
        val store = FakeSecretStore()
        val (client, recorded) = buildClient { _ -> FakeResponse(code = 500) }
        val repository = ConnectionTestingAiModelRepository(
            delegate = delegate,
            secretStore = store,
            tester = ConnectionTester(store, client),
        )

        val error = repository.testConnection("ghost").requireFailure()

        assertTrue(error.message.contains("模型配置不存在"))
        assertTrue(recorded.isEmpty())
        assertTrue(store.getKeys.isEmpty())
    }

    @Test
    fun secretStoreFailure_returnsFailureBeforeAnyProbe() = runBlocking {
        val delegate = FakeAiModelRepository(openAiConfig(id = "p1"))
        val store = FakeSecretStore()
        store.failGetWith = AppError(
            code = ErrorCode.UNKNOWN,
            message = "keystore unavailable",
            detail = "test",
        )
        val (client, recorded) = buildClient { _ -> FakeResponse(code = 500) }
        val repository = ConnectionTestingAiModelRepository(
            delegate = delegate,
            secretStore = store,
            tester = ConnectionTester(store, client),
        )

        val error = repository.testConnection("p1").requireFailure()

        assertTrue(error.message.contains("读取「测试模型」的 API Key 失败：keystore unavailable"))
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun otherMethods_delegateUnchanged() = runBlocking {
        val config = openAiConfig(id = "p1")
        val delegate = FakeAiModelRepository(config)
        val store = FakeSecretStore()
        val (client, _) = buildClient { _ -> FakeResponse(code = 500) }
        val repository = ConnectionTestingAiModelRepository(delegate, store, ConnectionTester(store, client))

        assertEquals(listOf(config), repository.observeProviders().first())
        assertEquals(config, repository.getProvider("p1"))
        assertTrue(repository.saveProvider(config).isSuccess())
        assertTrue(repository.deleteProvider("p1").isSuccess())
        assertTrue(repository.setDefaultForSummary("p1").isSuccess())
        assertTrue(repository.setDefaultForChat("p1").isSuccess())
        assertTrue(repository.saveApiKey("p1", "sk-x").isSuccess())
        assertTrue(repository.deleteApiKey("p1").isSuccess())

        assertEquals(
            listOf(
                "getProvider:p1",
                "saveProvider:p1",
                "deleteProvider:p1",
                "setDefaultForSummary:p1",
                "setDefaultForChat:p1",
                "saveApiKey:p1",
                "deleteApiKey:p1",
            ),
            delegate.calls,
        )
    }

    // ------------------------------------------------------------------
    // 测试工具
    // ------------------------------------------------------------------

    private fun openAiConfig(id: String): AiProviderConfig = AiProviderConfig(
        id = id,
        kind = ProviderKind.OPENAI_COMPATIBLE,
        displayName = "测试模型",
        baseUrl = "https://api.example.com/v1",
        modelId = "gpt-4o-mini",
        hasKey = true,
        supportsStream = true,
        supportsMultiTurn = true,
        maxContextTokens = 128_000,
        temperature = 0.3,
        maxOutputTokens = 2048,
        timeoutMs = 5_000,
        isDefaultForSummary = false,
        isDefaultForChat = false,
        disabledReason = null,
    )

    private fun workBuddyConfig(): AiProviderConfig = AiProviderConfig(
        id = "workbuddy:deepseek-chat",
        kind = ProviderKind.WORKBUDDY,
        displayName = "WorkBuddy",
        baseUrl = "https://copilot.tencent.com",
        modelId = "deepseek-chat",
        hasKey = true,
        supportsStream = true,
        supportsMultiTurn = true,
        maxContextTokens = 128_000,
        temperature = 0.3,
        maxOutputTokens = 2048,
        timeoutMs = 10_000,
        isDefaultForSummary = false,
        isDefaultForChat = false,
        disabledReason = null,
    )

    private fun workBuddySecrets(): MutableMap<String, String> = mutableMapOf(
        SecretKeys.WORKBUDDY_ACCESS_TOKEN to WB_TOKEN,
        SecretKeys.WORKBUDDY_REFRESH_TOKEN to WB_REFRESH_TOKEN,
        SecretKeys.WORKBUDDY_DOMAIN to "www.codebuddy.cn",
        // 设成未来时间，避免测试触发 refresh 网络请求。
        SecretKeys.WORKBUDDY_EXPIRES_AT to ((System.currentTimeMillis() / 1000L) + 3600L).toString(),
        SecretKeys.WORKBUDDY_UID to "user-42",
    )

    private fun buildClient(
        handler: (RecordedRequest) -> FakeResponse,
    ): Pair<OkHttpClient, MutableList<RecordedRequest>> {
        val recorded = mutableListOf<RecordedRequest>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                val rec = RecordedRequest(
                    method = request.method,
                    url = request.url.toString(),
                    headers = request.headers,
                    body = buffer.readUtf8(),
                )
                recorded.add(rec)
                val fake = handler(rec)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(fake.code)
                    .message("fake")
                    .body(fake.body.toResponseBody(fake.contentType.toMediaTypeOrNull()))
                    .build()
            }
            .build()
        return client to recorded
    }

    private data class RecordedRequest(
        val method: String,
        val url: String,
        val headers: Headers,
        val body: String,
    )

    private data class FakeResponse(
        val code: Int = 200,
        val body: String = "",
        val contentType: String = "application/json; charset=utf-8",
    )

    /** 记录调用顺序的假仓储；testConnection 被调用说明装饰器没接管，测试会显式断言。 */
    private class FakeAiModelRepository(
        provider: AiProviderConfig?,
    ) : AiModelRepository {
        private val providerRef: AiProviderConfig? = provider
        val providers = MutableStateFlow(listOfNotNull(provider))
        val calls = mutableListOf<String>()

        override fun observeProviders(): Flow<List<AiProviderConfig>> = providers

        override suspend fun getProvider(id: String): AiProviderConfig? {
            calls += "getProvider:$id"
            return providerRef?.takeIf { it.id == id }
        }

        override suspend fun saveProvider(config: AiProviderConfig): AppResult<Unit> {
            calls += "saveProvider:${config.id}"
            return AppResult.Success(Unit)
        }

        override suspend fun deleteProvider(id: String): AppResult<Unit> {
            calls += "deleteProvider:$id"
            return AppResult.Success(Unit)
        }

        override suspend fun setDefaultForSummary(id: String): AppResult<Unit> {
            calls += "setDefaultForSummary:$id"
            return AppResult.Success(Unit)
        }

        override suspend fun setDefaultForChat(id: String): AppResult<Unit> {
            calls += "setDefaultForChat:$id"
            return AppResult.Success(Unit)
        }

        override suspend fun testConnection(id: String): AppResult<ConnectionTestReport> {
            calls += "testConnection:$id"
            return AppResult.Failure(AppError(ErrorCode.UNKNOWN, "delegate.testConnection 不应被调用"))
        }

        override suspend fun saveApiKey(providerId: String, apiKey: String): AppResult<Unit> {
            calls += "saveApiKey:$providerId"
            return AppResult.Success(Unit)
        }

        override suspend fun deleteApiKey(providerId: String): AppResult<Unit> {
            calls += "deleteApiKey:$providerId"
            return AppResult.Success(Unit)
        }
    }

    private class FakeSecretStore(
        private val values: MutableMap<String, String> = mutableMapOf(),
    ) : SecretStore {
        var failGetWith: AppError? = null
        val getKeys = mutableListOf<String>()

        override suspend fun put(key: String, value: String): AppResult<Unit> {
            if (value.isEmpty()) values.remove(key) else values[key] = value
            return AppResult.Success(Unit)
        }

        override suspend fun get(key: String): AppResult<String?> {
            getKeys += key
            val failure = failGetWith
            if (failure != null) return AppResult.Failure(failure)
            return AppResult.Success(values[key])
        }

        override suspend fun remove(key: String): AppResult<Unit> {
            values.remove(key)
            return AppResult.Success(Unit)
        }

        override suspend fun has(key: String): Boolean = !values[key].isNullOrBlank()

        override suspend fun clearAll(): AppResult<Unit> {
            values.clear()
            return AppResult.Success(Unit)
        }
    }

    private companion object {
        const val API_KEY = "sk-decorator-secret-123456"
        const val WB_TOKEN = "wb-access-token-secret-123456"
        const val WB_REFRESH_TOKEN = "wb-refresh-token-secret-123456"

        const val SSE_OK_BODY =
            "data: {\"choices\":[{\"delta\":{\"content\":\"O\"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"K\"}}]}\n\n" +
                "data: [DONE]\n\n"

        const val WB_CONFIG_JSON =
            """{"code":0,"data":{"models":[{"id":"deepseek-chat","name":"DeepSeek"}],"agents":[{"name":"cli","models":["deepseek-chat"]}]}}"""
    }
}

/** 测试辅助：成功时取出数据，失败时带错误信息断言失败。 */
private fun <T> AppResult<T>.requireSuccess(): T = when (this) {
    is AppResult.Success -> data
    is AppResult.Failure -> throw AssertionError(
        "期望 Success，实际 Failure：${error.code} ${error.message}（${error.detail}）"
    )
}

/** 测试辅助：失败时取出错误，成功时断言失败。 */
private fun <T> AppResult<T>.requireFailure(): AppError = when (this) {
    is AppResult.Failure -> error
    is AppResult.Success -> throw AssertionError("期望 Failure，实际 Success：$data")
}

private fun <T> AppResult<T>.isSuccess(): Boolean = this is AppResult.Success
