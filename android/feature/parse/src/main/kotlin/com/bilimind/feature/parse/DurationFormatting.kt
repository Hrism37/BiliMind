package com.bilimind.feature.parse

/**
 * 毫秒转 `mm:ss` / `h:mm:ss`。
 *
 * 为什么单独成文件而不是塞在界面文件里：它是纯函数、有单测（见 [FormatDurationTest]），
 * 和 Compose 无关。混在界面文件里会让单测模块不得不去编译整个界面文件。
 *
 * 负数与 0 都显示 `00:00`：上游约定「获取失败」用 0 表示，
 * 把负数原样打出来比显示 00:00 更让人困惑。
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
