package com.bilimind.feature.home

import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.ParseMode
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * 解析模式在首页上的文案。
 *
 * 为什么放在这里而不是写死在界面里：模式名称与副说明在「首页」和「解析页」各出现一次，
 * 两个 feature 模块互不依赖，这份文案只能各留一份；单独成文件并注明，
 * 至少让改文案的人能在同一个地方看全，也便于以后收敛到 `:core:ui`。
 */
internal fun parseModeLabel(mode: ParseMode): String = when (mode) {
    ParseMode.TEXT_ONLY -> "仅转文字"
    ParseMode.AI -> "AI 智能解析"
}

internal fun parseModeDescription(mode: ParseMode): String = when (mode) {
    ParseMode.TEXT_ONLY -> "只出转写稿，不调用 AI；不需要 LLM Key"
    ParseMode.AI -> "转写后生成总结与对话；需要配置模型"
}

/**
 * 「最近处理」行尾的时间。
 *
 * 输入是 `VideoInfo.fetchedAt`（毫秒时间戳），不是「最后打开时间」：
 * `VideoInfo` 目前没有暴露 `lastAccessedAt`，而仓库的 `observeRecent` 是按最后访问排序的。
 * 所以这里只如实展示「元数据获取时间」，不假装是处理状态。
 * 取不到时间（<= 0，上游失败时会写 0）返回空串，由调用方直接省略这一段。
 *
 * [nowMs] / [zone] 可注入，方便单测固定「今天」与「昨天」的边界。
 */
internal fun formatRecentTime(
    timestampMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (timestampMs <= 0L) return ""
    val moment = Instant.ofEpochMilli(timestampMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val date = moment.toLocalDate()
    val clock = String.format(Locale.ROOT, "%02d:%02d", moment.hour, moment.minute)
    return when {
        date == today -> "今天 $clock"
        date == today.minusDays(1) -> "昨天 $clock"
        date.year == today.year -> String.format(Locale.ROOT, "%02d-%02d", date.monthValue, date.dayOfMonth)
        else -> String.format(Locale.ROOT, "%d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)
    }
}

/**
 * 「最近处理」每一行的元信息：`UP主 · 分P数（仅多 P 时） · 时间`。
 *
 * 需求里写的是「UP主 · 状态/时间」，但 `VideoInfo` 没有任何处理状态字段
 * （状态由转写稿 / 总结是否存在决定，首页没有订阅那两个仓库）；
 * 与其编一个假状态，不如只展示真实可得的信息：多 P 视频的分 P 数量 + 获取时间。
 */
internal fun recentMetaLine(
    video: VideoInfo,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val parts = if (video.parts.size > 1) "${video.parts.size} 个分 P" else null
    val time = formatRecentTime(video.fetchedAt, nowMs).ifEmpty { null }
    return listOfNotNull(
        video.ownerName.trim().ifEmpty { null },
        parts,
        time,
    ).joinToString(" · ")
}
