package com.bilimind.core.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * BiliMind 调色板 · Apple 克制 × 硬核工具（黑白灰 + 科技蓝）。
 *
 * 亮色：分组背景 #F5F5F7、卡片 #FFFFFF、分隔 #E5E5EA、正文 #111113、次级 #5C5C63、
 * 科技蓝 #0A6CFF；暗色：背景 #0B0B0D、卡片 #161618、抬升 #1F1F23、分隔 #2C2C30、
 * 正文 #F5F5F7、次级 #A1A1AA、科技蓝 #3B8CFF。AMOLED 时背景纯黑。
 * 蓝色只用于主操作、选中与链接；成功/警告/危险只做语义状态色。
 */
internal object Palette {

    // ---- 中性色 · 亮色 ----
    val Ink = Color(0xFF111113)
    val Slate = Color(0xFF5C5C63)
    val Mist = Color(0xFF86868B)
    val Hairline = Color(0xFFE5E5EA)
    val Paper = Color(0xFFF5F5F7)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceElevated = Color(0xFFFFFFFF)
    val SurfacePressed = Color(0xFFECECEF)
    val SurfaceMuted = Color(0xFFECECEF)

    // ---- 中性色 · 暗色 ----
    val InkDark = Color(0xFFF5F5F7)
    val SlateDark = Color(0xFFA1A1AA)
    val MistDark = Color(0xFF6E6E76)
    val HairlineDark = Color(0xFF2C2C30)
    val PaperDark = Color(0xFF0B0B0D)
    val SurfaceDark = Color(0xFF161618)
    val SurfaceElevatedDark = Color(0xFF1F1F23)
    val SurfacePressedDark = Color(0xFF2A2A2F)
    val SurfaceMutedDark = Color(0xFF2A2A2F)

    // ---- AMOLED ----
    val PureBlack = Color(0xFF000000)
    val SurfaceAmoled = Color(0xFF121214)
    val SurfaceAmoledElevated = Color(0xFF1A1A1D)

    // ---- 科技蓝 ----
    val AccentLight = Color(0xFF0A6CFF)
    val AccentDark = Color(0xFF3B8CFF)
    val AccentContainerLight = Color(0xFFE6F0FF)
    val AccentContainerDark = Color(0xFF162B45)
    val AccentContainerAmoled = Color(0xFF13243A)

    // 保留旧成员名，避免主题/旧组件编译中断。
    val MagnetLight = AccentLight
    val MagnetDark = AccentDark
    val MagnetContainerLight = AccentContainerLight
    val MagnetContainerDark = AccentContainerDark
    val MagnetBrightLight = AccentLight
    val MagnetBrightDark = AccentDark

    // ---- 语义状态色 ----
    val Success = Color(0xFF1F9D55)
    val SuccessDark = Color(0xFF3DD68C)
    val Warning = Color(0xFFB86E00)
    val WarningDark = Color(0xFFF5A524)
    val Danger = Color(0xFFD92D20)
    val DangerDark = Color(0xFFFF6961)

    val SuccessContainer = Color(0xFFEAF7F0)
    val SuccessContainerDark = Color(0xFF13271E)
    val WarningContainer = Color(0xFFFFF4E5)
    val WarningContainerDark = Color(0xFF33270F)
    val DangerContainer = Color(0xFFFDECEC)
    val DangerContainerDark = Color(0xFF35181A)

    // B站标识色，仅用于「来源标记」，不做主题色。
    val BiliPink = Color(0xFFFB7299)
}
