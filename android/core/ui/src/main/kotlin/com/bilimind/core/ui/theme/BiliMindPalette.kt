package com.bilimind.core.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * BiliMind 调色板。
 *
 * 设计取向：冷调石墨灰为骨、单一「磁石青」为魂。
 * 强调色只用于**主操作**与**当前状态**，禁止铺满整屏。
 */
internal object Palette {

    // 中性骨架 —— 浅色
    val Ink = Color(0xFF101216)          // 近黑，用于主文字
    val Slate = Color(0xFF4A5158)        // 次文字
    val Mist = Color(0xFF8A9299)         // 三级文字 / 占位
    val Hairline = Color(0xFFE3E6EA)     // 分割线
    val Paper = Color(0xFFF7F8FA)        // 页面底色
    val Surface = Color(0xFFFFFFFF)      // 卡片

    // 中性骨架 —— 深色
    val InkDark = Color(0xFFE8EAED)
    val SlateDark = Color(0xFFA9B0B8)
    val MistDark = Color(0xFF6B727A)
    val HairlineDark = Color(0xFF262A30)
    val PaperDark = Color(0xFF121418)
    val SurfaceDark = Color(0xFF1A1D22)

    // AMOLED
    val PureBlack = Color(0xFF000000)
    val SurfaceAmoled = Color(0xFF0A0B0D)

    // 磁石青（主强调）—— 取自磁场线的冷青，非通用「AI 蓝」
    val MagnetLight = Color(0xFF0E7C86)
    val MagnetDark = Color(0xFF4FD1C5)
    val MagnetContainerLight = Color(0xFFD3EDF0)
    val MagnetContainerDark = Color(0xFF10383C)

    // 语义色 —— 克制使用，仅状态
    val Success = Color(0xFF2E8B57)
    val SuccessDark = Color(0xFF6FD39A)
    val Warning = Color(0xFFB26A00)
    val WarningDark = Color(0xFFE8B75C)
    val Danger = Color(0xFFB3261E)
    val DangerDark = Color(0xFFF2B8B5)

    // B站标识色，仅用于「来源标记」，不做主题色
    val BiliPink = Color(0xFFFB7299)
}
