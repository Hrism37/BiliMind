package com.bilimind.feature.chat

import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TimestampType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * 解析 `ChatMessage.citationsJson` 为引用片段列表。
 *
 * 存储格式由 `VideoChatEngineImpl` 的 `ChatCitations` 决定，是一个 JSON 数组：
 * `[{"segmentId":"s1","startTime":12000,"endTime":15000,"quote":"…"}]`。
 *
 * 为什么用 `JsonElement` 手工取值而不是 `@Serializable` 绑定：
 * - 该 JSON 是「可丢的展示数据」而不是权威数据，字段增删（比如以后补 `timestampType`）不应让旧记录整页崩；
 * - 缺字段、类型不对、null、非数组等一切异常都按「该条不可用」处理，最坏退回空列表（只显示回答正文，不显示引用）。
 *
 * **防伪造时间戳**：存储的 JSON 不写 `timestampType`，所以缺省一律按 [TimestampType.UNKNOWN] 处理；
 * 只有 JSON 里显式写了合法的 `timestampType`（`SENTENCE_LEVEL` / `CHUNK_LEVEL`）才保留其值。
 * 于是历史会话里的引用永远拿不到可显示的时间（[labelFor] 对 UNKNOWN 返回 null），
 * 不会把我们不确定来源的 `startTime` 当成真实时间戳展示给用户。
 *
 * 异常容错矩阵：
 * - `null` / 空串 / 全空白 → `emptyList()`
 * - 非法 JSON（截断、乱码）→ `emptyList()`
 * - 顶层不是数组（对象、字符串、数字）→ `emptyList()`
 * - 数组元素不是对象 → 跳过该条
 * - 缺 `segmentId` 或缺文本（`quote` 与 `text` 都缺/空白）→ 跳过该条
 * - `startTime`/`endTime`/`score` 类型不对或缺失 → 该字段按 null / 0.0 处理，不丢整条
 *
 * @param citationsJson 入库时序列化的引用 JSON，可为 null
 * @return 解析出的引用片段；保证不抛异常
 */
fun parseCitations(citationsJson: String?): List<RetrievedSegment> {
    if (citationsJson.isNullOrBlank()) return emptyList()
    val root: JsonElement = try {
        // 容错：ignoreUnknownKeys 不是 parseToJsonElement 的必需项（它不做绑定），
        // 但保留 lenient 允许尾随空白/宽松数字；解析失败一律返回空列表。
        Json { isLenient = true; ignoreUnknownKeys = true }.parseToJsonElement(citationsJson)
    } catch (e: Exception) {
        return emptyList()
    }
    val array = root as? JsonArray ?: return emptyList()
    return array.mapNotNull { it.toRetrievedSegmentOrNull() }
}

/** 单条 JSON 元素的容错解析；任何缺失都返回 null（调用方 mapNotNull 跳过）。 */
private fun JsonElement.toRetrievedSegmentOrNull(): RetrievedSegment? {
    val obj = this as? JsonObject ?: return null
    val segmentId = obj.stringField("segmentId")?.takeIf { it.isNotBlank() } ?: return null
    val text = obj.stringField("quote")?.takeIf { it.isNotBlank() }
        ?: obj.stringField("text")?.takeIf { it.isNotBlank() }
        ?: return null
    return RetrievedSegment(
        segmentId = segmentId,
        startTime = obj.longField("startTime"),
        endTime = obj.longField("endTime"),
        text = text,
        // 存储格式不写 score；缺失按 0.0，仅影响内部排序展示，不影响时间戳真实性。
        score = obj.doubleField("score") ?: 0.0,
        // 关键防伪造点：缺省按 UNKNOWN，只有显式合法值才保留。
        timestampType = parseTimestampType(obj.stringField("timestampType")),
    )
}

/** 读取字符串字段；字段不存在、不是原始值（对象/数组）或值为 JSON null 时返回 null。 */
private fun JsonObject.stringField(name: String): String? {
    val element = this[name] ?: return null
    if (element !is JsonPrimitive) return null
    return element.contentOrNull
}

/** 读取整数字段；非法内容（如 "abc"、true、null）返回 null，不抛异常。 */
private fun JsonObject.longField(name: String): Long? {
    val element = this[name] ?: return null
    if (element !is JsonPrimitive) return null
    return element.longOrNull
}

/** 读取浮点字段；非法内容返回 null，不抛异常。 */
private fun JsonObject.doubleField(name: String): Double? {
    val element = this[name] ?: return null
    if (element !is JsonPrimitive) return null
    return element.doubleOrNull
}

/**
 * 解析 `timestampType` 字符串。缺省/非法/大小写不符都归为 UNKNOWN——
 * 宁可少显示时间，也不能把不确定的标记当作句级时间戳。
 */
private fun parseTimestampType(raw: String?): TimestampType {
    if (raw.isNullOrBlank()) return TimestampType.UNKNOWN
    val trimmed = raw.trim()
    return TimestampType.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        ?: TimestampType.UNKNOWN
}
