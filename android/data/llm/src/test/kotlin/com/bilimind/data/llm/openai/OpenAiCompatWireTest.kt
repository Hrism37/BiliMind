package com.bilimind.data.llm.openai

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import okio.Buffer

/**
 * OpenAI 兼容层的纯函数单测：URL 归一、请求体、SSE 逐行解析、非流式响应、HTTP 错误映射。
 *
 * 这里只测不碰网络的解析/组装逻辑，所以是确定性的 JVM 单测、毫秒级。
 * `streamChat` / `chat` 的网络与取消行为需要 MockWebServer 或真机，不在本类覆盖范围
 * （契约等价性见 `parseSseData` 与 `parseNonStreamResponse` 的对称用例）。
 */
class OpenAiCompatWireTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun config(
        id: String = "provider_1",
        displayName: String = "DeepSeek",
        baseUrl: String = "https://api.deepseek.com",
        modelId: String = "deepseek-chat",
        supportsStream: Boolean = true,
        temperature: Double = 0.3,
        maxOutputTokens: Int = 2048,
        timeoutMs: Long = 60_000L,
    ) = AiProviderConfig(
        id = id,
        kind = ProviderKind.OPENAI_COMPATIBLE,
        displayName = displayName,
        baseUrl = baseUrl,
        modelId = modelId,
        hasKey = true,
        supportsStream = supportsStream,
        supportsMultiTurn = true,
        maxContextTokens = 64_000,
        temperature = temperature,
        maxOutputTokens = maxOutputTokens,
        timeoutMs = timeoutMs,
        isDefaultForSummary = false,
        isDefaultForChat = false,
        disabledReason = null,
    )

    private fun request(
        messages: List<AiMessage> = listOf(AiMessage(ChatRole.USER, "你好")),
        modelId: String = "deepseek-chat",
        temperature: Double = 0.3,
        maxOutputTokens: Int = 2048,
        stream: Boolean = true,
    ) = AiChatRequest(messages, modelId, temperature, maxOutputTokens, stream)

    // ───────────────────────── buildChatHttpRequest ─────────────────────────

    @Test
    fun `流式请求体仍是 application json 而 Accept 为事件流`() {
        val built = buildChatHttpRequest(
            config = config(),
            request = request(stream = true),
            url = "https://api.deepseek.com/v1/chat/completions",
            apiKey = "sk-test",
        )
        assertEquals("application/json; charset=utf-8", built.body?.contentType().toString())
        assertEquals("text/event-stream", built.header("Accept"))
        assertEquals("Bearer sk-test", built.header("Authorization"))
        val buffer = Buffer()
        built.body?.writeTo(buffer)
        val body = json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
    }

    @Test
    fun `非流式请求 Accept 为 application json`() {
        val built = buildChatHttpRequest(
            config = config(),
            request = request(stream = false),
            url = "https://api.deepseek.com/v1/chat/completions",
            apiKey = "sk-test",
        )
        assertEquals("application/json; charset=utf-8", built.body?.contentType().toString())
        assertEquals("application/json", built.header("Accept"))
    }

    // ───────────────────────── buildChatCompletionsUrl ─────────────────────────

    @Test
    fun `url 补全 v1 与 chat completions`() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            buildChatCompletionsUrl("https://api.deepseek.com"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            buildChatCompletionsUrl("https://api.deepseek.com/"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            buildChatCompletionsUrl("  https://api.deepseek.com  "),
        )
    }

    @Test
    fun `url 已带版本段或完整端点时原样或只拼尾段`() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            buildChatCompletionsUrl("https://api.deepseek.com/v1"),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            buildChatCompletionsUrl("https://open.bigmodel.cn/api/paas/v4"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/chat/completions",
            buildChatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta"),
        )
        assertEquals(
            "https://example.com/custom/chat/completions",
            buildChatCompletionsUrl("https://example.com/custom/chat/completions"),
        )
        assertEquals(
            "https://example.com/custom/chat/completions",
            buildChatCompletionsUrl("https://example.com/custom/chat/completions/"),
        )
        assertEquals(
            "http://127.0.0.1:11434/v1/chat/completions",
            buildChatCompletionsUrl("http://127.0.0.1:11434"),
        )
    }

    @Test
    fun `url 非法时返回 null`() {
        assertNull(buildChatCompletionsUrl(""))
        assertNull(buildChatCompletionsUrl("   "))
        assertNull(buildChatCompletionsUrl("api.deepseek.com"))
        assertNull(buildChatCompletionsUrl("ftp://example.com"))
        assertNull(buildChatCompletionsUrl("ws://example.com"))
    }

    // ───────────────────────── buildChatBody ─────────────────────────

    @Test
    fun `请求体包含 model messages stream temperature max_tokens`() {
        val body = json.parseToJsonElement(
            buildChatBody(config(), request(), stream = true),
        ).jsonObject
        assertEquals("deepseek-chat", body["model"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("0.3", body["temperature"]!!.jsonPrimitive.content)
        assertEquals("2048", body["max_tokens"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("你好", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `请求体的 model 与参数取自 request 并回退到 config`() {
        val custom = request(modelId = "qwen-plus", temperature = 0.7, maxOutputTokens = 1024)
        val body1 = json.parseToJsonElement(buildChatBody(config(), custom, stream = false)).jsonObject
        assertEquals("qwen-plus", body1["model"]!!.jsonPrimitive.content)
        assertEquals("0.7", body1["temperature"]!!.jsonPrimitive.content)
        assertEquals("1024", body1["max_tokens"]!!.jsonPrimitive.content)
        assertEquals("false", body1["stream"]!!.jsonPrimitive.content)

        val fallbackModel = request(modelId = "")
        val body2 = json.parseToJsonElement(buildChatBody(config(modelId = "deepseek-chat"), fallbackModel, stream = false)).jsonObject
        assertEquals("deepseek-chat", body2["model"]!!.jsonPrimitive.content)

        val body3 = json.parseToJsonElement(
            buildChatBody(config(maxOutputTokens = 777), request(maxOutputTokens = 0), stream = true),
        ).jsonObject
        assertEquals("777", body3["max_tokens"]!!.jsonPrimitive.content)
    }

    @Test
    fun `temperature 越界被夹紧`() {
        val low = json.parseToJsonElement(
            buildChatBody(config(), request(temperature = -1.0), stream = true),
        ).jsonObject
        assertEquals("0.0", low["temperature"]!!.jsonPrimitive.content)
        val high = json.parseToJsonElement(
            buildChatBody(config(), request(temperature = 9.0), stream = true),
        ).jsonObject
        assertEquals("2.0", high["temperature"]!!.jsonPrimitive.content)
    }

    @Test
    fun `多条系统消息合并到最前且用户助手顺序不变`() {
        val messages = listOf(
            AiMessage(ChatRole.SYSTEM, " 规则一 "),
            AiMessage(ChatRole.USER, "问题"),
            AiMessage(ChatRole.SYSTEM, "规则二"),
            AiMessage(ChatRole.ASSISTANT, "回答"),
        )
        val merged = mergeSystemMessages(messages)
        assertEquals(3, merged.size)
        assertEquals(ChatRole.SYSTEM, merged[0].role)
        assertEquals("规则一\n\n规则二", merged[0].content)
        assertEquals("问题", merged[1].content)
        assertEquals(ChatRole.USER, merged[1].role)
        assertEquals(ChatRole.ASSISTANT, merged[2].role)
    }

    @Test
    fun `没有系统消息时不插入空 system 且空白 system 被丢弃`() {
        assertEquals(
            listOf(AiMessage(ChatRole.USER, "hi")),
            mergeSystemMessages(listOf(AiMessage(ChatRole.USER, "hi"))),
        )
        assertEquals(
            listOf(AiMessage(ChatRole.USER, "hi")),
            mergeSystemMessages(listOf(AiMessage(ChatRole.SYSTEM, "   "), AiMessage(ChatRole.USER, "hi"))),
        )
    }

    @Test
    fun `角色枚举转线上字符串`() {
        assertEquals("system", wireRoleName(ChatRole.SYSTEM))
        assertEquals("user", wireRoleName(ChatRole.USER))
        assertEquals("assistant", wireRoleName(ChatRole.ASSISTANT))
    }

    // ───────────────────────── parseSseData ─────────────────────────

    @Test
    fun `解析流式增量 content`() {
        val event = parseSseData("""{"choices":[{"delta":{"content":"你好"},"index":0}]}""")
        assertNotNull(event)
        assertEquals("你好", event!!.delta)
        assertNull(event.error)
    }

    @Test
    fun `只带 reasoning_content 的深度思考块提取到 reasoning 且不进正文`() {
        val event = parseSseData("""{"choices":[{"delta":{"reasoning_content":"想一想"},"index":0}]}""")
        assertNotNull(event)
        assertEquals("想一想", event!!.reasoning)
        assertNull(event.delta)
    }

    @Test
    fun `reasoning 与 content 同一块时分别取出`() {
        val event = parseSseData("""{"choices":[{"delta":{"reasoning_content":"先想","content":"答案"}}]}""")
        assertNotNull(event)
        assertEquals("先想", event!!.reasoning)
        assertEquals("答案", event.delta)
        assertNull(event.error)
    }

    @Test
    fun `reasoning 别名与 message 形式都兼容`() {
        val alias = parseSseData("""{"choices":[{"delta":{"reasoning":"别名思考"}}]}""")
        assertNotNull(alias)
        assertEquals("别名思考", alias!!.reasoning)
        assertNull(alias.delta)

        val message = parseSseData("""{"choices":[{"message":{"reasoning_content":"非流式思考"}}]}""")
        assertNotNull(message)
        assertEquals("非流式思考", message!!.reasoning)
        assertNull(message.delta)
    }

    @Test
    fun `思考与正文分开流式拼接，正文不掺思考`() {
        val events = listOf(
            """{"choices":[{"delta":{"reasoning_content":"先"}}]}""",
            """{"choices":[{"delta":{"reasoning_content":"想"}}]}""",
            """{"choices":[{"delta":{"content":"答"}}]}""",
            """{"choices":[{"delta":{"content":"案"}}]}""",
        ).mapNotNull { parseSseData(it) }
        assertEquals("先想", events.mapNotNull { it.reasoning }.joinToString(""))
        assertEquals("答案", events.mapNotNull { it.delta }.joinToString(""))
    }

    @Test
    fun `空 reasoning 字段不产出事件`() {
        assertNull(parseSseData("""{"choices":[{"delta":{"reasoning_content":"","content":""}}]}"""))
    }

    @Test
    fun `只带 role 的首块与空 choices 的用量块`() {
        // 首块只有 role 没有 content：不产出事件，但也不当错误。
        assertNull(parseSseData("""{"choices":[{"delta":{"role":"assistant"},"index":0}]}"""))
        // usage 块（choices 为空）：取用量。
        val usage = parseSseData(
            """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":34,"total_tokens":46}}""",
        )
        assertNotNull(usage)
        assertEquals(12, usage!!.promptTokens)
        assertEquals(34, usage.completionTokens)
        assertNull(usage.delta)
    }

    @Test
    fun `delta 与 usage 同一块时都取出`() {
        val event = parseSseData(
            """{"choices":[{"delta":{"content":"尾"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":1}}""",
        )
        assertEquals("尾", event!!.delta)
        assertEquals(5, event.promptTokens)
        assertEquals(1, event.completionTokens)
    }

    @Test
    fun `流内错误对象转为错误事件`() {
        val event = parseSseData("""{"error":{"message":"Rate limit reached","type":"rate_limit_error"}}""")
        assertNotNull(event)
        assertNotNull(event!!.error)
        assertEquals(ErrorCode.UNKNOWN, event.error!!.code)
        assertEquals("模型服务返回错误：Rate limit reached", event.error!!.message)
        assertTrue(event.error!!.retryable)
        assertNull(event.delta)
    }

    @Test
    fun `坏行与无关注返回 null 不抛异常`() {
        assertNull(parseSseData("not json"))
        assertNull(parseSseData(""))
        assertNull(parseSseData("[1,2,3]"))
        assertNull(parseSseData("""{"choices":[]}"""))
        assertNull(parseSseData("""{"foo":"bar"}"""))
        assertNull(parseSseData("""{"choices":[{"delta":{"content":""}}]}"""))
    }

    @Test
    fun `content 为数组时拼接文本片段`() {
        val event = parseSseData(
            """{"choices":[{"delta":{"content":[{"type":"text","text":"AB"},{"type":"text","text":"CD"}]}}]}""",
        )
        assertEquals("ABCD", event!!.delta)
    }

    // ───────────────────────── parseNonStreamResponse ─────────────────────────

    @Test
    fun `非流式成功响应取正文与用量`() {
        val result = parseNonStreamResponse(
            """{"id":"x","choices":[{"index":0,"message":{"role":"assistant","content":"完整回答"},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,"completion_tokens":20}}""",
        )
        assertTrue(result is AppResult.Success)
        val data = (result as AppResult.Success).data
        assertEquals("完整回答", data.text)
        assertEquals(100, data.promptTokens)
        assertEquals(20, data.completionTokens)
    }

    @Test
    fun `非流式文本等于流式 delta 拼接的结果`() {
        val chunks = listOf(
            """{"choices":[{"delta":{"content":"你"}}]}""",
            """{"choices":[{"delta":{"content":"好"}}]}""",
            """{"choices":[{"delta":{"content":"！"}}]}""",
        )
        val streamed = chunks.mapNotNull { parseSseData(it)?.delta }.joinToString("")
        val nonStream = parseNonStreamResponse(
            """{"choices":[{"message":{"content":"你好！"}}]}""",
        )
        assertEquals((nonStream as AppResult.Success).data.text, streamed)
    }

    @Test
    fun `非流式错误对象返回失败`() {
        val result = parseNonStreamResponse("""{"error":{"message":"Incorrect API key provided"}}""")
        assertTrue(result is AppResult.Failure)
        val error = (result as AppResult.Failure).error
        assertTrue(error.message.contains("Incorrect API key provided"))
    }

    @Test
    fun `非流式只有思考没有正文时返回明确错误`() {
        val result = parseNonStreamResponse("""{"choices":[{"message":{"reasoning_content":"只想"}}]}""")
        assertTrue(result is AppResult.Failure)
        val error = (result as AppResult.Failure).error
        assertEquals("reasoning_only", error.detail)
        assertEquals("模型只返回了思考过程，没有最终回答，请重试或关闭深度思考", error.message)
    }

    @Test
    fun `非流式非法 JSON 与空正文返回失败`() {
        val invalid = parseNonStreamResponse("<html>502</html>")
        assertTrue(invalid is AppResult.Failure)
        assertEquals(ErrorCode.UNKNOWN, (invalid as AppResult.Failure).error.code)

        val empty = parseNonStreamResponse("""{"choices":[{"message":{"content":""}}]}""")
        assertTrue(empty is AppResult.Failure)
        assertEquals("empty_response", (empty as AppResult.Failure).error.detail)
        assertTrue(empty.error.retryable)
    }

    // ───────────────────────── httpError ─────────────────────────

    @Test
    fun `鉴权失败与额度不足`() {
        val unauthorized = httpError(config(), 401, """{"error":{"message":"Invalid token"}}""")
        assertEquals(ErrorCode.API_KEY_INVALID, unauthorized.code)
        assertFalse(unauthorized.retryable)
        assertTrue(unauthorized.detail!!.contains("HTTP 401"))
        assertTrue(unauthorized.detail!!.contains("Invalid token"))
        assertTrue(unauthorized.message.contains("DeepSeek"))

        val forbidden = httpError(config(), 403, "")
        assertEquals(ErrorCode.API_KEY_INVALID, forbidden.code)

        val payment = httpError(config(), 402, "")
        assertEquals(ErrorCode.QUOTA_EXCEEDED, payment.code)
        assertFalse(payment.retryable)
    }

    @Test
    fun `地址不存在与请求过大`() {
        val notFound = httpError(config(), 404, "")
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, notFound.code)
        assertFalse(notFound.retryable)

        val tooLarge = httpError(config(), 413, "")
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, tooLarge.code)
        assertFalse(tooLarge.retryable)
    }

    @Test
    fun `限流与服务端错误可重试`() {
        val limited = httpError(config(), 429, """{"error":{"message":"Rate limit"}}""")
        assertEquals(ErrorCode.RATE_LIMITED, limited.code)
        assertTrue(limited.retryable)

        val server = httpError(config(), 503, "")
        assertEquals(ErrorCode.NETWORK, server.code)
        assertTrue(server.retryable)

        val timeout = httpError(config(), 408, "")
        assertEquals(ErrorCode.PROVIDER_TIMEOUT, timeout.code)
        assertTrue(timeout.retryable)
    }

    @Test
    fun `400 按服务端文案细分上下文超长与额度不足`() {
        val overflow = httpError(
            config(),
            400,
            """{"error":{"message":"This model's maximum context length is 65536 tokens. Please reduce the length of the messages."}}""",
        )
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, overflow.code)
        assertFalse(overflow.retryable)

        val quota = httpError(
            config(),
            400,
            """{"error":{"message":"Your account has insufficient balance, please recharge."}}""",
        )
        assertEquals(ErrorCode.QUOTA_EXCEEDED, quota.code)

        val generic = httpError(config(), 400, """{"error":{"message":"Invalid model: foo"}}""")
        assertEquals(ErrorCode.UNKNOWN, generic.code)
        assertFalse(generic.retryable)
        assertTrue(generic.detail!!.contains("Invalid model: foo"))
    }

    @Test
    fun `响应体不含可读错误时 detail 仍保留状态码`() {
        val error = httpError(config(displayName = ""), 500, "")
        assertEquals("HTTP 500", error.detail)
        assertTrue(error.message.contains("模型服务"))
    }

    // ───────────────────────── 其他错误与文案 ─────────────────────────

    @Test
    fun `提取错误信息兼容多种形态`() {
        assertEquals("boom", extractErrorMessage("""{"error":{"message":"boom"}}"""))
        assertEquals("rate_limited", extractErrorMessage("""{"error":"rate_limited"}"""))
        assertEquals("bad", extractErrorMessage("""{"message":"bad"}"""))
        assertEquals("bad2", extractErrorMessage("""{"msg":"bad2"}"""))
        assertEquals("bad3", extractErrorMessage("""{"detail":"bad3"}"""))
        assertEquals("plain text", extractErrorMessage("  plain text  "))
        assertNull(extractErrorMessage("   "))
        assertNull(extractErrorMessage("""{"ok":true}"""))
        assertTrue(extractErrorMessage("x".repeat(500))!!.length <= 200)
    }

    @Test
    fun `缺 Key 与非法地址给出可读错误`() {
        val missing = apiKeyMissingError(config(displayName = "我的 DeepSeek"))
        assertEquals(ErrorCode.API_KEY_INVALID, missing.code)
        assertTrue(missing.message.contains("我的 DeepSeek"))
        assertTrue(missing.message.contains("API Key"))
        assertFalse(missing.retryable)

        val invalid = invalidBaseUrlError(config(displayName = ""))
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, invalid.code)
        assertTrue(invalid.message.contains("http"))
        assertFalse(invalid.retryable)

        val empty = emptyResponseError()
        assertEquals(ErrorCode.UNKNOWN, empty.code)
        assertTrue(empty.retryable)
    }

    @Test
    fun `provider 标识与类型`() {
        // 与 AppGraph.aiProviders 的注册约定一致；不碰网络与密钥。
        val provider = OpenAiCompatAiProvider(NoopSecretStore)
        assertEquals("openai_compat", provider.id)
        assertEquals(ProviderKind.OPENAI_COMPATIBLE, provider.kind)
    }

    private object NoopSecretStore : SecretStore {
        override suspend fun put(key: String, value: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun get(key: String): AppResult<String?> = AppResult.Success(null)
        override suspend fun remove(key: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun has(key: String): Boolean = false
        override suspend fun clearAll(): AppResult<Unit> = AppResult.Success(Unit)
    }
}
