package com.bilimind.feature.summary

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 总结正文的一个章节。
 *
 * 只用「标题 + 正文」两个字段：summary 页是手机竖屏长文阅读，
 * 章节层级再深就要靠缩进表达，小屏幕上读起来反而更累。
 */
data class SummarySection(
    val title: String,
    val content: String,
)

/**
 * 把 [com.bilimind.core.common.model.SummaryDoc.sectionsJson] 解析成章节列表。
 *
 * **容错是这个函数存在的第一目的**：`sectionsJson` 是模型/上游写入的自由文本，
 * 一旦格式漂移（多了包装对象、字段改名、甚至整段被截断），绝不能让它把整页总结废掉。
 * 任何异常都退化成 [emptyList]，由调用方降级为「只显示 `doc.content` 全文」——
 * 用户宁可看到没有小标题的总结，也不要看到一个错误页。
 *
 * 解析策略是「宽进严出」：
 * - 接受顶层是数组，也接受 `{"sections": [...]}` 这种被包了一层的形态（历史上出现过）；
 * - `title` 允许缺失或为 null，此时留空串，由 UI 决定不画标题，而不是编一个「第 N 节」；
 * - `content` 缺失、空白、或不是字符串的一律丢弃该节——没有正文的标题对读者没有任何意义；
 * - 只认 JSON 字符串类型的字段，数字/布尔不当成文本，避免把 `0` 显示成一章内容。
 *
 * 不在这里截断超长标题：截断会丢信息且不可逆，显示层面用 `maxLines` + 省略号控制即可。
 */
fun parseSections(sectionsJson: String): List<SummarySection> {
    val raw = sectionsJson.trim()
    if (raw.isEmpty()) return emptyList()

    val root: JsonElement = try {
        Json.parseToJsonElement(raw)
    } catch (e: Exception) {
        // 非法 JSON / 截断的 JSON / 深度超限，全都当成「没有章节」。
        // 不记录异常本身：解析失败是常态，日志里刷屏会淹掉真正的问题。
        return emptyList()
    }

    val array: JsonArray = when (root) {
        is JsonArray -> root
        is JsonObject -> root["sections"] as? JsonArray ?: return emptyList()
        else -> return emptyList()
    }

    val result = ArrayList<SummarySection>(array.size)
    for (element in array) {
        if (element !is JsonObject) continue
        val content = element.stringOrNull("content")?.trim().orEmpty()
        // 没有正文的章节直接跳过：它既不能读，也不该占一个空标题的位置。
        if (content.isEmpty()) continue
        val title = element.stringOrNull("title")?.trim().orEmpty()
        result.add(SummarySection(title = title, content = content))
    }
    return result
}

/**
 * 取对象里的字符串字段。非字符串（数字、布尔、null、对象）一律返回 null。
 *
 * 为什么不直接把 `content` 转成字符串：`{"content": 0}` 会被显示成「0」，
 * 让用户以为模型生成了一个只有 0 的章节；宁可当成字段缺失。
 */
private fun JsonObject.stringOrNull(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}
