package com.bilimind.feature.home

/**
 * 毫秒转 `mm:ss` / `h:mm:ss`。首页与解析页各自持有一份：
 * 两个模块互不依赖（`feature:home` 不依赖 `feature:parse`），
 * 为十行格式化函数引入一个新的公共模块不划算。后续若 `:core:ui` 承载
 * 公共格式化工具，这两份应合并到那里。
 *
 * 负数与 0 都显示 `00:00`：上游约定「获取失败」用 0 表示。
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
