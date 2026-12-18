package com.bilimind.feature.chat

import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TimestampType

/**
 * 引用片段的时间标签工具。
 *
 * 为什么单独成文件并配单测：时间戳是「用户会据此跳转到原片」的强承诺，
 * 一旦我们为一个没有真实时间戳的片段显示了 `[mm:ss]`，用户点过去会跳到错误的画面，
 * 而且无从分辨这是数据问题还是界面问题。所以这里把「什么时候允许显示时间」写成唯一入口，
 * 并覆盖 `TimestampType.UNKNOWN` 的回归用例。
 */

/**
 * 把毫秒格式化为视频时间标签，固定 `mm:ss`（分钟不按 60 进制回绕：3,600,000ms → `60:00`）。
 *
 * 为什么用总分钟而不是 `h:mm:ss`：视频来源（B 站字幕 / 本地 ASR / 云端 ASR）的时间戳都以
 * `mm:ss` 或毫秒表示，长视频里 `125:03` 比 `2:05:03` 更贴近用户看进度条的直觉；
 * 且引用标签的形态统一为 `[mm:ss]`，不随视频长度变化。
 * 负数或非法值按 0 处理（`00:00`），不抛异常——调用方拿到的永远是可用字符串。
 *
 * @param ms 毫秒；负值视为 0
 * @return `mm:ss`，分钟至少两位（`01:05`），超过 59 分钟继续累加（`60:00`）
 */
fun formatClock(ms: Long): String {
    val safeMs = if (ms < 0L) 0L else ms
    val totalSeconds = safeMs / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return pad2(minutes) + ":" + pad2(seconds)
}

/**
 * 计算引用片段的时间标签；**不满足条件时返回 null，调用方必须不显示时间**。
 *
 * 防伪造规则（与 `VideoChatEngineImpl.timestampMark` 的语义对齐，但更保守）：
 * - `timestampType == TimestampType.UNKNOWN` → null。未知类型意味着片段的时间来源不明
 *   （例如历史会话的 `citationsJson` 不存 `timestampType`，解析后按 UNKNOWN 处理），
 *   哪怕 `startTime` 有值也不能展示时间，否则就是替引擎「补」出了它没承诺的时间；
 * - `startTime == null` → null，没有起点就无法定位；
 * - `startTime < 0` → null，负时间没有意义。
 *
 * 只有 `SENTENCE_LEVEL` / `CHUNK_LEVEL` 且带非负 `startTime` 才返回 `mm:ss`。
 *
 * @param segment 检索命中的转写片段
 * @return `mm:ss` 或 null
 */
fun labelFor(segment: RetrievedSegment): String? {
    if (segment.timestampType == TimestampType.UNKNOWN) return null
    val start = segment.startTime ?: return null
    if (start < 0L) return null
    return formatClock(start)
}

/** 两位补零；用于分钟与秒。 */
private fun pad2(value: Long): String = if (value < 10L) "0" + value.toString() else value.toString()
