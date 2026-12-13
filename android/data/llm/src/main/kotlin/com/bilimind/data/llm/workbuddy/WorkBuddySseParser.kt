package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okio.BufferedSource

/**
 * WorkBuddy 流式输出的单个增量事件。
 *
 * 为什么正文与思维链是两个独立的 case 而不是一个带两个字段的对象：
 * 上游把它们放在 `delta.content` 与 `delta.reasoning_content` 两个字段里，
 * 且**允许在同一条 chunk 里同时出现**。用独立事件可以让上层（provider）逐条映射成
 * `AiStreamEvent.Delta`，UI 侧不需要再判断"这条里有没有思维链"，
 * 也天然保证思维链不会被拼进总结正文（docs 第 7 节明确要求）。
 */
sealed interface WbStreamChunk {

    /** 正文增量。 */
    data class Content(val text: String) : WbStreamChunk

    /** 思维链增量。必须与正文分开呈现，不可混入正文。 */
    data class Reasoning(val text: String) : WbStreamChunk

    /** 用量统计。可能出现在最后一个 chunk，也可能完全不出现。 */
    data class Usage(val prompt: Int?, val completion: Int?) : WbStreamChunk

    /** 流正常结束（收到 [DONE] 或 EOF）。一次解析最多发一次。 */
    data object Done : WbStreamChunk
}

/**
 * WorkBuddy SSE 解析器。
 *
 * ## 接口选择：Flow（而不是 callback）
 *
 * 任务允许 Flow 或 callback 二选一，这里选 **Flow**，理由：
 * 1. 上层 provider 的职责是把 [WbStreamChunk] 映射成 `AiStreamEvent` 再喂给 UI，
 *    本身就是一条挂起链路，`Flow.map` 直接接得上；用 callback 反而要在传输层
 *    自己管线程切换与取消。
 * 2. Flow 的 `emit` 是挂起点，UI 消费慢时天然有背压，不会把整段回复堆在内存里；
 *    callback 需要额外队列。
 * 3. 取消语义明确：协程取消即停止读取，不需要手动登记"正在进行的流"。
 *
 * 同时把**纯函数核心** [parseLines] 暴露出来（对 `Sequence<String>` 求值，不依赖协程），
 * 好处是单测可以完全脱离协程与 OkHttp，只喂字符串序列；调试时也能用
 * `for (chunk in parseLines(lines))` 直接阻塞式跑。
 *
 * ## 容错约定（docs 2.3 节）
 * - 空行、`:` 注释/心跳行、`event:` / `id:` / `retry:` 行：跳过，不报错。
 * - `data: [DONE]`：正常结束。
 * - **EOF 也算正常结束**：上游经常不吐 `[DONE]` 直接关连接，绝不能死等。
 * - 单行解析失败：记 warn 后跳过，**不中断整个流**——一行坏 JSON 不该让用户丢掉整段回复。
 */
object WorkBuddySseParser {

    private const val TAG = "WbSse"

    /** 只保留错误行前若干字符进日志，避免把整段（可能很长的）坏数据写进 logcat。 */
    private const val WARN_SNIPPET = 160

    private val DATA_PREFIX = "data:"
    private val DONE_PAYLOAD = "[DONE]"

    /**
     * 流式解析入口。
     *
     * 调用方负责关闭 [body]（通常是 `response.body.source()`）：解析器不持有生命周期，
     * 谁打开谁关闭，避免"解析器替调用方关连接"这种隐藏副作用。
     *
     * 内部用 `generateSequence` 惰性读行：读一行解析一行，不会把整个响应读进内存。
     * 读过程中的 IOException 会原样抛给上游（由传输层映射成结构化错误），
     * 因为网络中断与"坏行"是两回事，前者必须让调用方知道。
     */
    fun parse(
        body: BufferedSource,
        json: Json = WB_JSON,
        onWarn: (String) -> Unit = { message -> AppLogger.w(TAG, message) },
    ): Flow<WbStreamChunk> = flow {
        val lines: Sequence<String> = generateSequence { body.readUtf8Line() }
        for (chunk in parseLines(lines, json, onWarn)) {
            emit(chunk)
        }
    }.flowOn(Dispatchers.IO) // 读 socket 是阻塞调用，必须离开调用方线程（多半是 Main）。

    /**
     * 纯函数核心：逐行产出事件。没有协程、没有 IO，纯 JVM 可测。
     */
    fun parseLines(
        lines: Sequence<String>,
        json: Json = WB_JSON,
        onWarn: (String) -> Unit = { message -> AppLogger.w(TAG, message) },
    ): Sequence<WbStreamChunk> = sequence {
        var finished = false

        for (rawLine in lines) {
            // 已经发过 Done 就不再读：有的网关在 [DONE] 之后还会吐心跳。
            if (finished) break

            // readUtf8Line 已经去掉 \r\n / \n；这里再兜一次 \r，是为了容忍测试
            // 或某些非标准网关直接给 "\r" 结尾的行。
            val line = rawLine.trimEnd('\r')

            // 空行是 SSE 的事件分隔符，跳过。
            if (line.isEmpty()) continue

            // SSE 注释行（常见于代理层的心跳 ":"），跳过。
            if (line.startsWith(":")) continue

            val payload: String = when {
                line.startsWith(DATA_PREFIX) -> line.substring(DATA_PREFIX.length).trim()
                // 兜底：极少数网关会剥掉 SSE 框架直接吐裸 JSON。裸 JSON 在合法 SSE 里
                // 不可能以行首出现（一定跟在 "data: " 之后），所以这样判断是安全的。
                line.startsWith("{") || line.startsWith("[") -> line.trim()
                // event: / id: / retry: 等字段本协议用不到，忽略。
                else -> continue
            }
            if (payload.isEmpty()) continue

            if (payload == DONE_PAYLOAD) {
                finished = true
                yield(WbStreamChunk.Done)
                break
            }

            val obj = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
            if (obj == null) {
                // 坏行：记 warn 后继续。绝不能因为一行坏 JSON 就断流。
                onWarn("跳过无法解析的 SSE 行: " + payload.take(WARN_SNIPPET))
                continue
            }

            // 上游可能把错误塞进 data 里（例如会话中途失效）。
            // 注意：WbStreamChunk 刻意**不设 Error 分支**——接口契约已由 provider 层固定，
            // 中途加分支会让对端 when 不再穷尽而编译失败。这里改为记 warn + 发 Done 收尾，
            // 上层若需要区分"空回复"与"出错"，请看日志或改由 provider 预检。
            val errorText = errorTextOf(obj)
            if (errorText != null) {
                onWarn("流内返回错误，已提前结束: " + errorText.take(WARN_SNIPPET))
                finished = true
                yield(WbStreamChunk.Done)
                break
            }

            // usage 可能出现在任意 chunk（常见于最后一个），有就发。
            usageOf(obj)?.let { yield(it) }

            val delta = (obj["choices"] as? JsonArray)
                ?.firstOrNull() as? JsonObject
                ?: null
            val deltaObj = delta?.get("delta") as? JsonObject

            // content 用 isEmpty 而不是 isBlank 判断：一个空格也是有效正文
            // （英文分词靠它），blank 判断会把它吞掉导致句子粘在一起。
            val content = deltaObj?.stringOrNull("content")
            if (!content.isNullOrEmpty()) {
                yield(WbStreamChunk.Content(content))
            }

            // 思维链字段实测叫 reasoning_content；个别网关简写成 reasoning，一并兜住。
            val reasoning = deltaObj?.stringOrNull("reasoning_content")
                ?: deltaObj?.stringOrNull("reasoning")
            if (!reasoning.isNullOrEmpty()) {
                yield(WbStreamChunk.Reasoning(reasoning))
            }
        }

        // EOF 也当正常结束（docs 2.3 节：不要依赖 [DONE]）。
        if (!finished) {
            yield(WbStreamChunk.Done)
        }
    }

    /** 解析 `usage.prompt_tokens` / `usage.completion_tokens`；都没有则返回 null。 */
    private fun usageOf(obj: JsonObject): WbStreamChunk.Usage? {
        val usage = obj["usage"] as? JsonObject ?: return null
        val prompt = (usage["prompt_tokens"] as? JsonPrimitive)?.intOrNull
        val completion = (usage["completion_tokens"] as? JsonPrimitive)?.intOrNull
        return if (prompt == null && completion == null) null else WbStreamChunk.Usage(prompt, completion)
    }

    /**
     * 判断这条 chunk 是不是错误体，是则给出可读文案。
     *
     * 认三种形态：
     * 1. `{"error":{"message":...}}` —— OpenAI 风格；
     * 2. `{"error":"..."}` —— 简化网关；
     * 3. `{"code":12153,"msg":"..."}` 且没有 choices —— 信封风格混进了流。
     */
    private fun errorTextOf(obj: JsonObject): String? {
        val error: JsonElement? = obj["error"] ?: obj["err"]
        if (error != null) {
            return when (error) {
                is JsonObject -> error.stringOrNull("message")
                    ?: error.stringOrNull("msg")
                    ?: error.toString().take(WARN_SNIPPET)

                is JsonPrimitive -> error.contentOrNull
                else -> error.toString().take(WARN_SNIPPET)
            }
        }
        // 信封形态：只有 code 没有 choices 才当错误，避免把正常 chunk 误判。
        val code = (obj["code"] as? JsonPrimitive)?.intOrNull
        if (code != null && code != WorkBuddyWire.WB_CODE_OK && obj["choices"] == null) {
            return obj.stringOrNull("msg") ?: "code=$code"
        }
        return null
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
