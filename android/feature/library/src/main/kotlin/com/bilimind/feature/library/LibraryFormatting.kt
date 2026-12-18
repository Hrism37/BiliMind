package com.bilimind.feature.library

import com.bilimind.core.common.model.VideoInfo

/**
 * 把毫秒时长格式化为 `mm:ss` 或 `h:mm:ss`。
 *
 * 为什么在 feature 内保留一份而不是复用 :feature:parse：feature 模块之间不应互相依赖，
 * 十几行的纯函数复制一份比引入模块耦合更划算；展示规则与解析页一致（毫秒截断、负数按 0）。
 */
internal fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

/**
 * 列表行第二行的基础信息：`UP主 · 时长`。
 *
 * 为什么不用 `listOfNotNull(...).joinToString`：`ownerName` 是空字符串（不是 null）时
 * 也要跳过，否则会出现「 · 03:25」这种以分隔符开头的串；`durationMs <= 0` 表示时长未知
 * （上游未取到），显示 `00:00` 会让用户以为视频是空文件，所以同样跳过。
 * 两者都没有时返回空串，由 UI 决定不渲染这一行。
 */
internal fun buildMetaLine(video: VideoInfo): String {
    val parts = ArrayList<String>(2)
    if (video.ownerName.isNotBlank()) parts.add(video.ownerName.trim())
    if (video.durationMs > 0L) parts.add(formatDuration(video.durationMs))
    return parts.joinToString(" · ")
}
