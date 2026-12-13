package com.bilimind.data.llm.workbuddy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SSE 解析器。
 *
 * 这里全部走纯函数 [WorkBuddySseParser.parseLines]，不碰网络也不碰协程，
 * 所以测试是确定性的、毫秒级。重点是容错：上游网关并不总是吐教科书式的 SSE。
 *
 * 每个用例都用 `warnings` 收集 onWarn 回调，既验证"坏行被跳过"，
 * 也验证"坏行确实记了日志"——静默吞掉错误会让线上问题无从排查。
 */
class WorkBuddySseParserTest {

    /**
     * 造一条标准的 OpenAI 风格 chunk。
     *
     * 故意用字符串拼接 + 显式转义而不是 """ 多行串：多行串里连续引号的截断规则
     * 很反直觉（`""""` 到底是内容还是结束符），测试夹具本身出错会非常难查。
     */
    private fun chunk(
        content: String? = null,
        reasoning: String? = null,
        finish: String? = null,
        usage: String? = null,
    ): String {
        val q = "\""
        val delta = StringBuilder().apply {
            append("{").append(q).append("role").append(q).append(":").append(q).append("assistant").append(q)
            if (content != null) append(",").append(q).append("content").append(q).append(":").append(q).append(content).append(q)
            if (reasoning != null) append(",").append(q).append("reasoning_content").append(q).append(":").append(q).append(reasoning).append(q)
            append("}")
        }
        val finishPart = if (finish != null) {
            "," + q + "finish_reason" + q + ":" + q + finish + q
        } else {
            "," + q + "finish_reason" + q + ":" + q + q
        }
        val usagePart = usage ?: "null"
        return "{" + q + "id" + q + ":" + q + "1" + q +
            "," + q + "model" + q + ":" + q + "hy4-flash-free" + q +
            "," + q + "object" + q + ":" + q + "chat.completion.chunk" + q +
            "," + q + "choices" + q + ":[{" + q + "index" + q + ":0," + q + "delta" + q + ":" + delta + finishPart + "}]" +
            "," + q + "usage" + q + ":" + usagePart + "}"
    }

    private fun parse(lines: List<String>): Pair<List<WbStreamChunk>, List<String>> {
        val warnings = mutableListOf<String>()
        val chunks = WorkBuddySseParser.parseLines(lines.asSequence(), onWarn = { warnings += it }).toList()
        return chunks to warnings
    }

    // ---------- 正常流 ----------

    @Test
    fun `多段内容按顺序产出`() {
        val (chunks, warnings) = parse(
            listOf(
                "data: ${chunk(content = "你")}",
                "",
                "data: ${chunk(content = "好")}",
                "",
                "data: ${chunk(content = "呀")}",
                "",
                "data: [DONE]",
            ),
        )
        assertEquals(
            listOf(
                WbStreamChunk.Content("你"),
                WbStreamChunk.Content("好"),
                WbStreamChunk.Content("呀"),
                WbStreamChunk.Done,
            ),
            chunks,
        )
        assertTrue("正常流不该有告警：$warnings", warnings.isEmpty())
    }

    @Test
    fun `reasoning_content 单独产出且不与正文混淆`() {
        // 协议要求思维链和正文分开，混在一起会让用户看到模型的内心独白。
        val (chunks, _) = parse(
            listOf(
                "data: ${chunk(reasoning = "让我想想")}",
                "data: ${chunk(content = "答案是 42")}",
                "data: [DONE]",
            ),
        )
        assertEquals(
            listOf(
                WbStreamChunk.Reasoning("让我想想"),
                WbStreamChunk.Content("答案是 42"),
                WbStreamChunk.Done,
            ),
            chunks,
        )
    }

    @Test
    fun `首帧空 content 不产出空事件`() {
        // 第一帧通常只有 role 和空 content，产出空 Content 会让 UI 闪一下。
        val (chunks, _) = parse(listOf("data: ${chunk(content = "")}", "data: [DONE]"))
        assertEquals(listOf(WbStreamChunk.Done), chunks)
    }

    @Test
    fun `usage 被解析出来`() {
        val usage = """{"prompt_tokens":12,"completion_tokens":34,"total_tokens":46}"""
        val (chunks, _) = parse(listOf("data: ${chunk(content = "x", usage = usage)}", "data: [DONE]"))
        assertEquals(WbStreamChunk.Usage(12, 34), chunks.first())
    }

    @Test
    fun `usage 字段缺失时为 null 而不是 0`() {
        // 0 会被上层当成"真的用了 0 token"，null 才是"不知道"。
        // usage 里一个 token 字段都没有时干脆不发 Usage 事件——发 (null, null) 没有意义。
        val usage = """{"total_tokens":5}"""
        val (chunks, _) = parse(listOf("data: ${chunk(content = "x", usage = usage)}", "data: [DONE]"))
        assertEquals(listOf(WbStreamChunk.Content("x"), WbStreamChunk.Done), chunks)
    }

    // ---------- 结束条件 ----------

    @Test
    fun `DONE 之后不再读取后续行`() {
        // 有的网关在 [DONE] 之后还吐心跳，继续读会产出脏事件。
        val (chunks, _) = parse(
            listOf(
                "data: ${chunk(content = "a")}",
                "data: [DONE]",
                "data: ${chunk(content = "不该出现")}",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("a"), WbStreamChunk.Done), chunks)
    }

    @Test
    fun `没有 DONE 直接 EOF 也算正常结束`() {
        // 这是实测会遇到的情况：上游直接关连接。绝不能因此报错或死等，
        // 而且必须补一个 Done 让上层知道流已结束（否则 UI 的加载圈不会停）。
        val (chunks, warnings) = parse(
            listOf("data: ${chunk(content = "半句话")}"),
        )
        assertEquals(listOf(WbStreamChunk.Content("半句话"), WbStreamChunk.Done), chunks)
        assertTrue("EOF 不该被当成错误：$warnings", warnings.isEmpty())
    }

    @Test
    fun `空输入只产出一个 Done`() {
        // 空流也必须收尾，否则上层等不到 Done 会一直转圈。
        val (chunks, warnings) = parse(emptyList())
        assertEquals(listOf(WbStreamChunk.Done), chunks)
        assertTrue(warnings.isEmpty())
    }

    // ---------- 容错 ----------

    @Test
    fun `坏 JSON 行被跳过并记录告警`() {
        val (chunks, warnings) = parse(
            listOf(
                "data: ${chunk(content = "前")}",
                "data: {这不是合法 JSON",
                "data: ${chunk(content = "后")}",
                "data: [DONE]",
            ),
        )
        // 关键：坏行不能中断整个流，前后内容都要在。
        assertEquals(
            listOf(
                WbStreamChunk.Content("前"),
                WbStreamChunk.Content("后"),
                WbStreamChunk.Done,
            ),
            chunks,
        )
        assertEquals(1, warnings.size)
    }

    @Test
    fun `空行和注释行被忽略`() {
        val (chunks, warnings) = parse(
            listOf(
                "",
                ": heartbeat",
                "   ",
                "data: ${chunk(content = "ok")}",
                "",
                "data: [DONE]",
                "",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("ok"), WbStreamChunk.Done), chunks)
        assertTrue("空行/注释不是错误：$warnings", warnings.isEmpty())
    }

    @Test
    fun `event 和 id 字段被忽略`() {
        val (chunks, _) = parse(
            listOf(
                "event: message",
                "id: 42",
                "data: ${chunk(content = "x")}",
                "data: [DONE]",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("x"), WbStreamChunk.Done), chunks)
    }

    @Test
    fun `CRLF 行尾被正确处理`() {
        // 有的网关用 \r\n，readUtf8Line 会剥掉 \n 但可能留下 \r。
        val (chunks, _) = parse(
            listOf(
                "data: ${chunk(content = "a")}\r",
                "data: [DONE]\r",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("a"), WbStreamChunk.Done), chunks)
    }

    @Test
    fun `裸 JSON 行也能解析`() {
        // 少数代理会剥掉 SSE 框架。裸 JSON 以 { 开头，不可能和合法 SSE 字段混淆。
        val (chunks, _) = parse(
            listOf(
                chunk(content = "裸的"),
                "data: [DONE]",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("裸的"), WbStreamChunk.Done), chunks)
    }

    @Test
    fun `结构合法但缺少 choices 的帧被跳过`() {
        // 既没有 choices 也没有 code/error 的帧（纯 usage 帧）不算错误，静默跳过。
        val (chunks, warnings) = parse(
            listOf(
                """data: {"id":"1","usage":null}""",
                "data: ${chunk(content = "ok")}",
                "data: [DONE]",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("ok"), WbStreamChunk.Done), chunks)
        assertTrue("纯元数据帧不是错误：$warnings", warnings.isEmpty())
    }

    @Test
    fun `流内错误帧不产出内容但会告警`() {
        // 上游偶尔在流中间吐 {"code":11140,...} 这种错误信封。
        val (chunks, warnings) = parse(
            listOf(
                "data: ${chunk(content = "开始")}",
                """data: {"code":11140,"msg":"restricted"}""",
                "data: ${chunk(content = "不该出现")}",
            ),
        )
        // 错误帧直接收尾，后面的内容不再产出。
        assertEquals(listOf(WbStreamChunk.Content("开始"), WbStreamChunk.Done), chunks)
        assertTrue(warnings.isNotEmpty())
    }

    @Test
    fun `data 后无空格也能解析`() {
        // SSE 规范里 "data:" 后空格可选，严格按 "data: " 匹配会漏。
        val payload = chunk(content = "x")
        val (chunks, _) = parse(listOf("data:$payload", "data: [DONE]"))
        assertEquals(listOf(WbStreamChunk.Content("x"), WbStreamChunk.Done), chunks)
    }

    @Test
    fun `空 data 行被跳过`() {
        val (chunks, warnings) = parse(
            listOf(
                "data:",
                "data: ",
                "data: ${chunk(content = "x")}",
                "data: [DONE]",
            ),
        )
        assertEquals(listOf(WbStreamChunk.Content("x"), WbStreamChunk.Done), chunks)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `finish_reason 为 stop 时正常收尾`() {
        // finish_reason=stop 之后通常紧跟 [DONE]，但即便没有，EOF 也能收尾。
        val (chunks, _) = parse(listOf("data: ${chunk(content = "完", finish = "stop")}"))
        assertEquals(listOf(WbStreamChunk.Content("完"), WbStreamChunk.Done), chunks)
    }
}
