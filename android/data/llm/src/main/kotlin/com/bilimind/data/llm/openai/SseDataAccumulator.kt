package com.bilimind.data.llm.openai

/**
 * SSE `data:` 负载累积器（纯逻辑，便于单测）。
 *
 * 兼容两种服务端写法：
 * 1. 标准 SSE：一个事件可跨多行 `data:`，空行结束事件，多行按 `\n` 拼接后
 *    （OpenAI 兼容接口实际是每行一个完整 JSON，但规范允许跨行）再解析；
 * 2. 简化写法：每行一个完整 JSON / `[DONE]`，事件之间没有空行。
 *
 * 对「单行就能判断完整」的负载立即返回，不会为了等空行把整段流攒到结束
 * （那样会表现为「流式没有输出」）；不完整的 JSON 才暂存等空行/流结束。
 */
internal class SseDataAccumulator {

    private val buffer = StringBuilder()

    /**
     * 喂入一行原始响应（不含换行符），返回本行触发的待处理负载列表。
     * 绝大多数行返回空列表；空行/完整 JSON/[DONE] 行可能返回一个负载。
     */
    fun onLine(rawLine: String): List<String> {
        val line = rawLine.removePrefix(BOM)
        if (line.isEmpty()) return flush()
        if (line.startsWith(":")) return emptyList()
        if (line.startsWith("data:")) {
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) return emptyList()
            if (payload == DONE_MARKER) return flush() + listOf(payload)
            if (buffer.isEmpty() && isSelfContained(payload)) return listOf(payload)
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(payload)
            return emptyList()
        }
        // event: / id: / retry: 等字段不影响 data 负载内容，忽略。
        return emptyList()
    }

    /** 流结束时把尚未由空行收尾的负载吐出来。 */
    fun flush(): List<String> {
        if (buffer.isEmpty()) return emptyList()
        val payload = buffer.toString().trim()
        buffer.setLength(0)
        return if (payload.isEmpty()) emptyList() else listOf(payload)
    }

    private fun isSelfContained(payload: String): Boolean {
        if (payload == DONE_MARKER) return true
        // 只有能完整解析成 JSON 对象的单行负载才立即发；
        // 半截 JSON（如 `{"choices":[`）仍留在 buffer 等后续 data 行/空行。
        return parseJsonObject(payload) != null
    }

    private companion object {
        const val BOM = "\uFEFF"
        const val DONE_MARKER = "[DONE]"
    }
}
