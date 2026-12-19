package com.bilimind.data.llm

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import java.io.IOException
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ConnectionTester] 的单测：用 OkHttp 拦截器伪造响应，**不引入 MockWebServer**。
 *
 * 为什么用拦截器而不是真实网络/MockWebServer：
 * 1. 测试必须离线可跑（CI 无外网，也不应消耗真实额度）；
 * 2. 拦截器能直接观察请求的方法/URL/头/body，断言「探测到底发了什么」和断言「报告长什么样」同等重要；
 * 3. 不需要新增测试依赖（项目没有 mockwebserver）。
 *
 * 覆盖维度：全通过、401、网络失败、模型不存在、空文本、无流式增量、流式错误事件、
 * 非法 URL、关闭流式、未填 Key、`/models` 不可用降级、WorkBuddy 全通过/未登录/空增量。
 */
class ConnectionTesterTest {

    // ------------------------------------------------------------------
    // OpenAI 兼容 / DeepSeek
    // ------------------------------------------------------------------

    @Test
    fun openAiCompat_allSixProbesPass() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" && req.url.endsWith("/v1/models") -> FakeResponse(
                    body = """{"object":"list","data":[{"id":"gpt-4o"},{"id":"gpt-4o-mini"}]}""",
                )
                req.method == "POST" && req.url.endsWith("/v1/chat/completions") ->
                    if (req.body.contains("\"stream\":true")) {
                        FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
                    } else {
                        FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
                    }
                else -> FakeResponse(code = 500, body = """{"error":{"message":"unexpected request"}}""")
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertTrue(report.streamOk)
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试通过："))
        assertTrue(report.message.contains("接口地址与模型 ID正常"))
        assertTrue(report.message.contains("鉴权通过"))
        assertTrue(report.message.contains("模型可用"))
        assertTrue(report.message.contains("文本生成正常"))
        assertTrue(report.message.contains("流式输出正常"))

        // 探测顺序与请求内容：GET /models → 非流式对话 → 流式对话。
        assertEquals(3, recorded.size)
        assertEquals("GET", recorded[0].method)
        assertEquals("https://api.example.com/v1/models", recorded[0].url)
        assertEquals("Bearer $API_KEY", recorded[0].headers["Authorization"])
        assertEquals("POST", recorded[1].method)
        assertEquals("https://api.example.com/v1/chat/completions", recorded[1].url)
        assertTrue(recorded[1].body.contains("\"model\":\"gpt-4o-mini\""))
        assertTrue(recorded[1].body.contains("\"stream\":false"))
        assertTrue(recorded[1].body.contains("\"max_tokens\":64"))
        assertEquals("application/json", recorded[1].headers["Accept"])
        assertEquals("POST", recorded[2].method)
        assertTrue(recorded[2].body.contains("\"stream\":true"))
        assertEquals("text/event-stream", recorded[2].headers["Accept"])
    }

    @Test
    fun openAiCompat_401_marksAuthFailedAndShortCircuits() = runBlocking {
        val (client, recorded) = buildClient {
            FakeResponse(
                code = 401,
                body = """{"error":{"message":"Incorrect API key provided: $API_KEY"}}""",
            )
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertFalse(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.startsWith("连接测试未通过："))
        assertTrue(report.message.contains("鉴权未通过（API Key 无效或无权限，HTTP 401）"))
        assertTrue(report.message.contains("模型未执行"))
        assertTrue(report.message.contains("文本生成未执行"))
        assertTrue(report.message.contains("流式输出未执行"))
        assertFalse(report.message.contains(API_KEY))
        // 401 已经能下结论，不再浪费文本/流式请求。
        assertEquals(1, recorded.size)
    }

    @Test
    fun openAiCompat_networkFailure_marksNetworkFailedAndRedactsKey() = runBlocking {
        val (client, recorded) = buildClient { _ ->
            // 模拟网络层异常；故意把 Key 写进异常消息，验证报告脱敏。
            throw IOException("connection reset while sending key $API_KEY")
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.urlOk)
        assertFalse(report.networkOk)
        assertFalse(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.contains("网络连接失败（网络请求失败：connection reset while sending key ***）"))
        assertTrue(report.message.contains("鉴权未执行"))
        assertTrue(report.message.contains("模型未执行"))
        assertTrue(report.message.contains("文本生成未执行"))
        assertFalse(report.message.contains(API_KEY))
        assertEquals(1, recorded.size)
    }

    @Test
    fun openAiCompat_modelMissingInListAnd404ModelError() = runBlocking {
        val (client, recorded) = buildClient { req ->
            if (req.method == "GET") {
                FakeResponse(body = """{"data":[{"id":"gpt-4o"},{"id":"gpt-4o-mini"}]}""")
            } else {
                FakeResponse(
                    code = 404,
                    body = """{"error":{"message":"The model `missing-model` does not exist","type":"invalid_request_error","code":"model_not_found"}}""",
                )
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(modelId = "missing-model"), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.contains("鉴权通过"))
        assertTrue(report.message.contains("模型不可用（模型「missing-model」不在服务商返回的模型列表中）"))
        assertTrue(report.message.contains("文本生成失败（模型不可用，未完成文本生成）"))
        assertTrue(report.message.contains("流式输出未执行"))
        // 目录查询 + 一次文本探测；模型已判定不存在，不再发起流式请求。
        assertEquals(2, recorded.size)
    }

    @Test
    fun openAiCompat_emptyText_marksTextFailedButKeepsAuthAndModel() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" ->
                    FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
                req.body.contains("\"stream\":false") ->
                    FakeResponse(body = """{"choices":[{"message":{"content":""}}]}""")
                else -> FakeResponse(code = 500, body = """{"error":{"message":"不应发起流式请求"}}""")
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.startsWith("连接测试未通过："))
        assertTrue(report.message.contains("文本生成失败（模型返回了空文本）"))
        assertTrue(report.message.contains("流式输出未执行"))
        assertEquals(2, recorded.size)
    }

    @Test
    fun openAiCompat_streamWithoutDelta_marksStreamFailed() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" ->
                    FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
                req.body.contains("\"stream\":false") ->
                    FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
                else -> FakeResponse(
                    // 合法 SSE，但只有 role 增量与 [DONE]，没有任何文本增量。
                    body = "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\ndata: [DONE]\n\n",
                    contentType = "text/event-stream",
                )
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertFalse(report.streamOk)
        // allPassed 不包含 streamOk（docs/01 §6.4：流式失败不影响整体通过）：五项通过即 true，
        // 但 message 前缀必须明说「流式输出未通过」，不能隐瞒成完全通过。
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试基本通过（流式输出未通过）："))
        assertTrue(report.message.contains("流式输出未通过（流式响应没有收到任何增量内容）"))
        assertEquals(3, recorded.size)
    }

    @Test
    fun openAiCompat_streamErrorEvent_marksStreamFailedWithReason() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" ->
                    FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
                req.body.contains("\"stream\":false") ->
                    FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
                else -> FakeResponse(
                    body = "data: {\"error\":{\"message\":\"upstream overloaded\"}}\n\n",
                    contentType = "text/event-stream",
                )
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        assertTrue(report.textOk)
        assertFalse(report.streamOk)
        // allPassed 不含 streamOk：五项通过即 true；流式失败由前缀与 message 如实说明。
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试基本通过（流式输出未通过）："))
        assertTrue(report.message.contains("流式输出未通过（流式请求失败：模型服务返回错误：upstream overloaded）"))
        assertEquals(3, recorded.size)
    }

    @Test
    fun openAiCompat_invalidUrl_failsLocallyWithoutAnyRequest() = runBlocking {
        val (client, recorded) = buildClient { _ -> FakeResponse(code = 500) }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val ftp = tester.test(openAiConfig(baseUrl = "ftp://example.com/v1"), API_KEY)
        assertFalse(ftp.urlOk)
        assertFalse(ftp.networkOk)
        assertFalse(ftp.authOk)
        assertFalse(ftp.modelOk)
        assertFalse(ftp.textOk)
        assertFalse(ftp.streamOk)
        assertTrue(ftp.message.contains("接口地址必须以 http:// 或 https:// 开头"))

        val blank = tester.test(openAiConfig(baseUrl = "   "), API_KEY)
        assertFalse(blank.urlOk)
        assertTrue(blank.message.contains("接口地址不能为空"))

        // 主机名含空格：前缀合法但 OkHttp 无法把它解析成合法 URL。
        val unparsable = tester.test(openAiConfig(baseUrl = "https://exa mple.com/v1"), API_KEY)
        assertFalse(unparsable.urlOk)
        assertTrue(unparsable.message.contains("接口地址格式不正确"))

        val noModel = tester.test(openAiConfig(modelId = "  "), API_KEY)
        assertFalse(noModel.urlOk)
        assertTrue(noModel.message.contains("模型 ID 不能为空"))

        // 本地校验失败时绝不应发出任何请求。
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun openAiCompat_supportsStreamDisabled_skipsStreamAndReportsBasicPass() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" ->
                    FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
                else -> FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(supportsStream = false), API_KEY)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertFalse(report.streamOk)
        // allPassed 不包含 streamOk：五项通过即为基本通过。
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试基本通过（流式输出未验证）："))
        assertTrue(report.message.contains("流式输出未执行（该模型配置未开启流式输出）"))
        // 只发目录查询和非流式对话，不发流式请求。
        assertEquals(2, recorded.size)
        assertTrue(recorded.none { it.body.contains("\"stream\":true") })
    }

    @Test
    fun openAiCompat_emptyApiKey_marksAuthFailedWithoutBearer() = runBlocking {
        val (client, recorded) = buildClient { _ ->
            FakeResponse(body = """{"data":[{"id":"gpt-4o-mini"}]}""")
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), apiKey = null)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertFalse(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertTrue(report.message.contains("鉴权未通过（还没有填写 API Key，请先到「模型」页保存密钥）"))
        assertEquals(1, recorded.size)
        assertNull(recorded[0].headers["Authorization"])
    }

    @Test
    fun deepSeek_modelsEndpoint404_fallsBackToChatProbeAndPasses() = runBlocking {
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" ->
                    FakeResponse(code = 404, body = """{"error":{"message":"not found"}}""")
                req.url.endsWith("/chat/completions") && req.body.contains("\"stream\":true") ->
                    FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
                else ->
                    FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        // DeepSeek 的 baseUrl 带版本段（/v4），验证 URL 拼接规则。
        val report = tester.test(
            openAiConfig(kind = ProviderKind.DEEPSEEK, baseUrl = "https://api.deepseek.com/v4"),
            API_KEY,
        )

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertTrue(report.streamOk)
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试通过："))
        assertEquals(3, recorded.size)
        assertEquals("https://api.deepseek.com/v4/models", recorded[0].url)
        assertEquals("https://api.deepseek.com/v4/chat/completions", recorded[1].url)
    }

    @Test
    fun openAiCompat_modelsListOmitsModelButChatSucceeds_modelOkIsTrue() = runBlocking {
        val (client, _) = buildClient { req ->
            when {
                req.method == "GET" ->
                    // 部分服务商的 /models 列表不完整，只列免费模型。
                    FakeResponse(body = """{"data":[{"id":"some-other-model"}]}""")
                req.body.contains("\"stream\":true") ->
                    FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
                else ->
                    FakeResponse(body = """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(openAiConfig(), API_KEY)

        // 以真实对话为准：模型列表说不存在，但会话确实成功，不能误报模型不可用。
        assertTrue(report.modelOk)
        assertTrue(report.authOk)
        assertTrue(report.textOk)
        assertTrue(report.streamOk)
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试通过："))
    }

    // ------------------------------------------------------------------
    // WorkBuddy
    // ------------------------------------------------------------------

    @Test
    fun workBuddy_allProbesPass_usesCatalogAndStreamingProtocol() = runBlocking {
        val store = workBuddyStore()
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" && req.url == "https://copilot.tencent.com/v3/config" ->
                    FakeResponse(body = WB_CONFIG_JSON)
                req.method == "POST" && req.url == "https://copilot.tencent.com/v2/chat/completions" ->
                    FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
                else -> FakeResponse(code = 500, body = """{"message":"unexpected request"}""")
            }
        }
        val tester = ConnectionTester(store, client)

        val report = tester.test(workBuddyConfig(), apiKey = null)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertTrue(report.streamOk)
        assertTrue(report.allPassed)
        assertTrue(report.message.startsWith("连接测试通过："))
        // 报告里绝不能出现 accessToken / refreshToken。
        assertFalse(report.message.contains(WB_TOKEN))
        assertFalse(report.message.contains(WB_REFRESH_TOKEN))
        assertFalse(report.message.contains("Bearer"))

        // 1 次目录 + 2 次对话（非流式聚合走流式、流式探测各一次）。
        assertEquals(3, recorded.size)
        val catalogReq = recorded[0]
        assertEquals("GET", catalogReq.method)
        assertEquals("Bearer $WB_TOKEN", catalogReq.headers["Authorization"])
        assertEquals("www.codebuddy.cn", catalogReq.headers["X-Domain"])
        assertTrue(!catalogReq.headers["User-Agent"].isNullOrBlank())

        val chatRequests = recorded.drop(1)
        assertTrue(chatRequests.all { it.method == "POST" })
        assertTrue(chatRequests.all { it.body.contains("\"stream\":true") })
        assertTrue(chatRequests.all { it.headers["X-User-Id"] == "user-42" })
        assertTrue(chatRequests.all { it.headers["Accept"] == "text/event-stream" })
        assertTrue(chatRequests.all { it.headers["Authorization"] == "Bearer $WB_TOKEN" })
    }

    @Test
    fun workBuddy_notLoggedIn_failsAuthWithoutAnyRequest() = runBlocking {
        val (client, recorded) = buildClient { _ -> FakeResponse(code = 500) }
        val tester = ConnectionTester(FakeSecretStore(), client)

        val report = tester.test(workBuddyConfig(), apiKey = null)

        assertTrue(report.urlOk)
        assertFalse(report.networkOk)
        assertFalse(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.contains("鉴权未通过（尚未登录 WorkBuddy，请先完成授权）"))
        assertTrue(report.message.contains("网络连接未执行"))
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun workBuddy_modelNotInCatalog_failsBeforeTextProbe() = runBlocking {
        val store = workBuddyStore()
        val (client, recorded) = buildClient { req ->
            if (req.method == "GET") FakeResponse(body = WB_CONFIG_JSON)
            else FakeResponse(code = 500, body = """{"message":"不应发起对话请求"}""")
        }
        val tester = ConnectionTester(store, client)

        val report = tester.test(workBuddyConfig(modelId = "not-in-catalog"), apiKey = null)

        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertFalse(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertTrue(report.message.contains("模型不可用（模型「not-in-catalog」不在当前 WorkBuddy 账号可用的模型列表中）"))
        // 只发了目录请求。
        assertEquals(1, recorded.size)
    }

    @Test
    fun workBuddy_routerAliasAcceptedEvenIfNotInCatalog() = runBlocking {
        val store = workBuddyStore()
        val (client, recorded) = buildClient { req ->
            when {
                req.method == "GET" -> FakeResponse(body = WB_CONFIG_JSON)
                else -> FakeResponse(body = SSE_OK_BODY, contentType = "text/event-stream")
            }
        }
        val tester = ConnectionTester(store, client)

        val report = tester.test(workBuddyConfig(modelId = "balanced-model"), apiKey = null)

        assertTrue(report.modelOk)
        assertTrue(report.textOk)
        assertTrue(report.streamOk)
        assertTrue(report.allPassed)
        assertEquals(3, recorded.size)
    }

    @Test
    fun workBuddy_emptyStream_marksTextAndStreamFailed() = runBlocking {
        val store = workBuddyStore()
        val (client, recorded) = buildClient { req ->
            if (req.method == "GET") {
                FakeResponse(body = WB_CONFIG_JSON)
            } else {
                // 合法 SSE，但没有任何 content 增量。
                FakeResponse(body = "data: [DONE]\n\n", contentType = "text/event-stream")
            }
        }
        val tester = ConnectionTester(store, client)

        val report = tester.test(workBuddyConfig(), apiKey = null)

        assertTrue(report.urlOk)
        assertTrue(report.networkOk)
        assertTrue(report.authOk)
        assertTrue(report.modelOk)
        assertFalse(report.textOk)
        assertFalse(report.streamOk)
        assertFalse(report.allPassed)
        assertTrue(report.message.startsWith("连接测试未通过："))
        assertTrue(report.message.contains("文本生成失败（模型返回了空文本）"))
        assertTrue(report.message.contains("流式输出未通过（流式响应没有收到任何增量内容）"))
        // 目录 + provider.chat 一次 + 流式探测一次。
        assertEquals(3, recorded.size)
    }

    // ------------------------------------------------------------------
    // 测试工具
    // ------------------------------------------------------------------

    private fun openAiConfig(
        kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl: String = "https://api.example.com/v1",
        modelId: String = "gpt-4o-mini",
        supportsStream: Boolean = true,
    ): AiProviderConfig = AiProviderConfig(
        id = "p1",
        kind = kind,
        displayName = "测试模型",
        baseUrl = baseUrl,
        modelId = modelId,
        hasKey = true,
        supportsStream = supportsStream,
        supportsMultiTurn = true,
        maxContextTokens = 128_000,
        temperature = 0.3,
        maxOutputTokens = 2048,
        timeoutMs = 5_000,
        isDefaultForSummary = false,
        isDefaultForChat = false,
        disabledReason = null,
    )

    private fun workBuddyConfig(modelId: String = "deepseek-chat"): AiProviderConfig = AiProviderConfig(
        id = "workbuddy:$modelId",
        kind = ProviderKind.WORKBUDDY,
        displayName = "WorkBuddy",
        baseUrl = "https://copilot.tencent.com",
        modelId = modelId,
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

    private fun workBuddyStore(expiresAtSeconds: Long = nowSeconds() + 3600): FakeSecretStore =
        FakeSecretStore(
            mutableMapOf(
                SecretKeys.WORKBUDDY_ACCESS_TOKEN to WB_TOKEN,
                SecretKeys.WORKBUDDY_REFRESH_TOKEN to WB_REFRESH_TOKEN,
                SecretKeys.WORKBUDDY_DOMAIN to "www.codebuddy.cn",
                SecretKeys.WORKBUDDY_EXPIRES_AT to expiresAtSeconds.toString(),
                SecretKeys.WORKBUDDY_UID to "user-42",
                SecretKeys.WORKBUDDY_NICKNAME to "测试用户",
            )
        )

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000L

    /**
     * 构造带拦截器的 OkHttpClient，记录每个请求并按 [handler] 返回伪造响应。
     *
     * 为什么给响应加 `Content-Type`：OpenAI 流式路径只按行读 body，不校验头；
     * 但保留真实协议里的 `text/event-stream` 能确保以后若加校验，测试仍测的是真实形态。
     */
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

    /** 内存版 SecretStore：只保留测试需要的读写语义。 */
    private class FakeSecretStore(
        private val values: MutableMap<String, String> = mutableMapOf(),
    ) : SecretStore {
        override suspend fun put(key: String, value: String): AppResult<Unit> {
            if (value.isEmpty()) values.remove(key) else values[key] = value
            return AppResult.Success(Unit)
        }

        override suspend fun get(key: String): AppResult<String?> = AppResult.Success(values[key])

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
        const val API_KEY = "sk-test-secret-key-123456"
        const val WB_TOKEN = "wb-access-token-secret-123456"
        const val WB_REFRESH_TOKEN = "wb-refresh-token-secret-123456"

        /** 两段增量 + [DONE]：OpenAI 兼容与 WorkBuddy 都能识别。 */
        const val SSE_OK_BODY =
            "data: {\"choices\":[{\"delta\":{\"content\":\"O\"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"K\"}}]}\n\n" +
                "data: [DONE]\n\n"

        /** WorkBuddy 目录：models[] 提供元数据，agents[cli].models[] 决定可用列表。 */
        const val WB_CONFIG_JSON =
            """{"code":0,"data":{"models":[{"id":"deepseek-chat","name":"DeepSeek"},{"id":"glm-4","name":"GLM"}],"agents":[{"name":"cli","models":["deepseek-chat","glm-4"]}]}}"""
    }
}
