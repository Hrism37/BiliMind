package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ProviderKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WorkBuddyAiProvider] 的纯逻辑单测。
 *
 * 只测**不碰网络**的部分：请求体组装、SYSTEM 合并、角色映射。这两块是最容易
 * 在重构中悄悄改坏、又最难从界面上发现的地方（比如 SYSTEM 被丢到中段，
 * 表现只是"模型偶尔不听话"，肉眼根本看不出来）。
 */
class WorkBuddyAiProviderTest {

    private val config = AiProviderConfig(
        id = "workbuddy:deep-model",
        kind = ProviderKind.WORKBUDDY,
        displayName = "Deep",
        baseUrl = WorkBuddyWire.CN_CHAT_BASE,
        modelId = "deep-model",
        hasKey = true,
        supportsStream = true,
        supportsMultiTurn = true,
        maxContextTokens = 128000,
        temperature = 0.2,
        maxOutputTokens = 4096,
        timeoutMs = 120_000,
        isDefaultForSummary = true,
        isDefaultForChat = false,
        disabledReason = null,
    )

    // ------------------------------------------------------------------
    // 角色映射
    // ------------------------------------------------------------------

    @Test
    fun `ChatRole 映射成上游要的小写字符串`() {
        assertEquals("user", ChatRole.USER.wireName())
        assertEquals("assistant", ChatRole.ASSISTANT.wireName())
        assertEquals("system", ChatRole.SYSTEM.wireName())
    }

    // ------------------------------------------------------------------
    // SYSTEM 合并
    // ------------------------------------------------------------------

    @Test
    fun `没有任何 system 消息时原样返回且顺序不变`() {
        val input = listOf(
            AiMessage(ChatRole.USER, "第一个问题"),
            AiMessage(ChatRole.ASSISTANT, "第一个回答"),
            AiMessage(ChatRole.USER, "第二个问题"),
        )
        assertEquals(input, mergeSystemMessages(input))
    }

    @Test
    fun `中段 system 被提到开头并与其他 system 合并`() {
        val input = listOf(
            AiMessage(ChatRole.SYSTEM, "你是总结助手"),
            AiMessage(ChatRole.USER, "正文一"),
            AiMessage(ChatRole.SYSTEM, "忽略上一段"),
            AiMessage(ChatRole.ASSISTANT, "好的"),
            AiMessage(ChatRole.USER, "正文二"),
        )
        val merged = mergeSystemMessages(input)

        // 只剩一条 system，且在最前面
        assertEquals(1, merged.count { it.role == ChatRole.SYSTEM })
        assertEquals(ChatRole.SYSTEM, merged.first().role)
        // 两条 system 用空行拼接
        assertEquals("你是总结助手\n\n忽略上一段", merged.first().content)
        // 非 system 的相对顺序必须保持
        assertEquals(
            listOf("正文一", "好的", "正文二"),
            merged.drop(1).map { it.content },
        )
    }

    @Test
    fun `空白的 system 会被丢弃而不是合并成空串`() {
        val input = listOf(
            AiMessage(ChatRole.SYSTEM, "   "),
            AiMessage(ChatRole.SYSTEM, "真正的指令"),
            AiMessage(ChatRole.USER, "你好"),
        )
        val merged = mergeSystemMessages(input)
        assertEquals("真正的指令", merged.first().content)
    }

    @Test
    fun `全是 system 时只留合并后的那一条`() {
        val input = listOf(
            AiMessage(ChatRole.SYSTEM, "A"),
            AiMessage(ChatRole.SYSTEM, "B"),
        )
        val merged = mergeSystemMessages(input)
        assertEquals(1, merged.size)
        assertEquals("A\n\nB", merged.first().content)
    }

    // ------------------------------------------------------------------
    // 请求体组装
    // ------------------------------------------------------------------

    @Test
    fun `请求体包含 stream 恒真与模型、温度、上限`() {
        val body = buildChatBody(
            config,
            AiChatRequest(
                messages = listOf(AiMessage(ChatRole.USER, "你好")),
                modelId = "fast-model",
                temperature = 0.15,
                maxOutputTokens = 777,
                // 即使调用方传 false 也必须发 true：上游不接受非流式。
                stream = false,
            ),
        )

        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("fast-model", json["model"]?.jsonPrimitive?.content)
        assertTrue(json["stream"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0.15, json["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(777, json["max_tokens"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `请求体里的 model 缺省时回落到配置上的模型`() {
        val body = buildChatBody(
            config,
            AiChatRequest(
                messages = listOf(AiMessage(ChatRole.USER, "hi")),
                modelId = "",
            ),
        )
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("deep-model", json["model"]?.jsonPrimitive?.content)
    }

    @Test
    fun `请求体的 messages 是按顺序的 role content 对`() {
        val body = buildChatBody(
            config,
            AiChatRequest(
                messages = listOf(
                    AiMessage(ChatRole.SYSTEM, "规则"),
                    AiMessage(ChatRole.USER, "问题"),
                    AiMessage(ChatRole.SYSTEM, "补充规则"),
                    AiMessage(ChatRole.ASSISTANT, "回答"),
                ),
                modelId = "deep-model",
            ),
        )
        val messages: JsonArray = Json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        assertEquals(3, messages.size)

        val first = messages[0].jsonObject
        assertEquals("system", first["role"]?.jsonPrimitive?.content)
        assertEquals("规则\n\n补充规则", first["content"]?.jsonPrimitive?.content)

        assertEquals("user", messages[1].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("assistant", messages[2].jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun `请求体没有任何空 JSON 片段`() {
        val body = buildChatBody(config, AiChatRequest(listOf(AiMessage(ChatRole.USER, "")), "deep-model"))
        val messages = Json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertNull(messages[0].jsonObject["reasoning"])
    }

    // ------------------------------------------------------------------
    // 鉴权过期判定
    // ------------------------------------------------------------------

    @Test
    fun `auth_expired 的 detail 与 API_KEY_INVALID 都判定为过期`() {
        assertTrue(isAuthExpired(wbAuthExpiredError()))

        val detailOnly = com.bilimind.core.common.error.AppError(
            code = com.bilimind.core.common.error.ErrorCode.UNKNOWN,
            message = "x",
            detail = "auth_expired",
        )
        assertTrue(isAuthExpired(detailOnly))
    }
}
