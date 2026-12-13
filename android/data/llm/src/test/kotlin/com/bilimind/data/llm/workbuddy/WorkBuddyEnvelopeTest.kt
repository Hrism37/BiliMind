package com.bilimind.data.llm.workbuddy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WorkBuddy 响应信封的解析与错误映射。
 *
 * 这些用例全部是纯 JVM 逻辑（不碰 Android、不碰网络），所以能直接在 `test/` 里跑。
 * 覆盖重点是**容错**：真实网关经常吐不规范的信封（code 是字符串、混进 HTML、
 * 只有 displayMsg 没有 msg），任何一条都不该让 App 崩或者显示空白错误。
 */
class WorkBuddyEnvelopeTest {

    // ---------- 正常成功 ----------

    @Test
    fun `成功信封解析出 data`() {
        val raw = """{"code":0,"msg":"ok","requestId":"abc","data":{"accessToken":"tk"}}"""
        val env = WbEnvelopeCodec.parse(raw)
        assertEquals(0, env?.code)
        assertEquals("abc", env?.requestId)

        // data 原样保留成 JsonElement，调用方按各接口自己的 schema 再解一次。
        val data = WbEnvelopeCodec.decodeData(raw, kotlinx.serialization.json.JsonElement.serializer())
        assertTrue(data.toString().contains("accessToken"))
    }

    @Test
    fun `code 是字符串也能解析`() {
        // 实测网关偶尔把 code 序列化成字符串，严格模式会直接抛异常。
        val env = WbEnvelopeCodec.parse("""{"code":"0","data":null}""")
        assertEquals(0, env?.code)
    }

    @Test
    fun `request_id 下划线写法兼容`() {
        val env = WbEnvelopeCodec.parse("""{"code":0,"request_id":"xyz"}""")
        assertEquals("xyz", env?.requestId)
    }

    // ---------- 容错 ----------

    @Test
    fun `空体或非 JSON 返回 null 而不抛异常`() {
        assertNull(WbEnvelopeCodec.parse(null))
        assertNull(WbEnvelopeCodec.parse(""))
        assertNull(WbEnvelopeCodec.parse("<html>502 Bad Gateway</html>"))
        assertNull(WbEnvelopeCodec.parse("{"))
    }

    @Test
    fun `未知字段被忽略`() {
        val env = WbEnvelopeCodec.parse("""{"code":0,"data":{},"brandNewField":123}""")
        assertEquals(0, env?.code)
    }

    // ---------- 错误文案 ----------

    @Test
    fun `displayMsg 的中文优先于 msg`() {
        // 协议 §6：错误体可能同时给 displayMsg 和 msg，要优先给用户看 displayMsg.zh。
        val raw = """{"code":11140,"msg":"restricted","displayMsg":{"en":"Restricted","zh":"账号已被限制"}}"""
        val env = WbEnvelopeCodec.parse(raw)
        assertEquals("账号已被限制", wbErrorMessage(env, 200))
    }

    @Test
    fun `没有 displayMsg 时回退到 msg`() {
        val env = WbEnvelopeCodec.parse("""{"code":11101,"msg":"Non-stream chat not supported"}""")
        assertEquals("Non-stream chat not supported", wbErrorMessage(env, 200))
    }

    @Test
    fun `displayMsg 只有英文时用英文`() {
        val env = WbEnvelopeCodec.parse("""{"code":1,"displayMsg":{"en":"Something wrong"}}""")
        assertEquals("Something wrong", wbErrorMessage(env, 200))
    }

    @Test
    fun `displayMsg 中文繁体兜底`() {
        val env = WbEnvelopeCodec.parse("""{"code":1,"displayMsg":{"zh-hant":"帳號已失效"}}""")
        assertEquals("帳號已失效", wbErrorMessage(env, 200))
    }

    @Test
    fun `什么都没有时按 HTTP 状态给中文兜底`() {
        // 绝不能把 null 或空串丢给 UI，用户会看到一片空白。
        assertTrue(wbErrorMessage(null as WbEnvelope<*>?, 401).isNotEmpty())
        assertTrue(wbErrorMessage(null as WbEnvelope<*>?, 500).isNotEmpty())
        assertTrue(wbErrorMessage(null as WbEnvelope<*>?, 429).isNotEmpty())
    }

    @Test
    fun `字符串重载同样可用`() {
        val msg = wbErrorMessage("""{"code":11140,"displayMsg":{"zh":"没有权限"}}""", 403)
        assertEquals("没有权限", msg)
    }

    // ---------- 错误码映射 ----------

    @Test
    fun `协议里的错误码都映射到预期 ErrorCode`() {
        // docs/04-workbuddy-protocol.md §6 的对照表，逐条钉死防回归。
        assertEquals(com.bilimind.core.common.error.ErrorCode.PROVIDER_UNSUPPORTED, mapErrorCode(11101))
        assertEquals(com.bilimind.core.common.error.ErrorCode.PROVIDER_UNSUPPORTED, mapErrorCode(11128))
        assertEquals(com.bilimind.core.common.error.ErrorCode.PROVIDER_UNSUPPORTED, mapErrorCode(12403))
        assertEquals(com.bilimind.core.common.error.ErrorCode.NO_PERMISSION, mapErrorCode(11140))
        assertEquals(com.bilimind.core.common.error.ErrorCode.API_KEY_INVALID, mapErrorCode(12153))
    }

    @Test
    fun `12151 不是错误`() {
        // 12151 是"账号信息为空"，有降级路径（换接口 / 解 JWT），不能当失败处理。
        assertEquals(com.bilimind.core.common.error.ErrorCode.UNKNOWN, mapErrorCode(12151))
    }

    @Test
    fun `未知错误码落到 UNKNOWN`() {
        assertEquals(com.bilimind.core.common.error.ErrorCode.UNKNOWN, mapErrorCode(-1))
        assertEquals(com.bilimind.core.common.error.ErrorCode.UNKNOWN, mapErrorCode(99999))
    }

    // ---------- 会话失效判定 ----------

    @Test
    fun `401 判为会话失效`() {
        assertTrue(isWbAuthExpired(401, null))
    }

    @Test
    fun `响应体里的 Offline user session not found 判为失效`() {
        // 这条文案是实测抓到的：HTTP 200 但 body 里藏着它，只看状态码会漏。
        val body = """{"code":12153,"msg":"Offline user session not found"}"""
        assertTrue(isWbAuthExpired(200, body))
    }

    @Test
    fun `响应体里的 12153 判为失效`() {
        assertTrue(isWbAuthExpired(200, """{"code":12153}"""))
    }

    @Test
    fun `正常响应不判为失效`() {
        assertFalse(isWbAuthExpired(200, """{"code":0,"data":{}}"""))
        assertFalse(isWbAuthExpired(200, null))
    }

    @Test
    fun `会话失效错误带 auth_expired 标记和专用异常`() {
        val err = wbAuthExpiredError()
        assertEquals("auth_expired", err.detail)
        assertEquals(com.bilimind.core.common.error.ErrorCode.API_KEY_INVALID, err.code)
        // 上层靠类型判断"刷新后重试一次"，所以 cause 必须真的是这个类型。
        assertTrue(err.cause is WorkBuddyAuthExpired)
        assertFalse(err.retryable)
    }

    @Test
    fun `http 错误里 401 优先走会话失效分支`() {
        val err = wbHttpError(401, """{"code":0}""")
        assertEquals("auth_expired", err.detail)
    }

    @Test
    fun `http 429 标记为可重试`() {
        val err = wbHttpError(429, null)
        assertEquals(com.bilimind.core.common.error.ErrorCode.RATE_LIMITED, err.code)
        assertTrue(err.retryable)
    }

    @Test
    fun `http 403 映射为无权限`() {
        val err = wbHttpError(403, null)
        assertEquals(com.bilimind.core.common.error.ErrorCode.NO_PERMISSION, err.code)
    }

    @Test
    fun `http 500 标记为可重试的网络错误`() {
        val err = wbHttpError(500, null)
        assertEquals(com.bilimind.core.common.error.ErrorCode.NETWORK, err.code)
        assertTrue(err.retryable)
    }
}
