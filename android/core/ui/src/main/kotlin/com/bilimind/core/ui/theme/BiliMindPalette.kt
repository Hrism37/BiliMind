package com.bilimind.core.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * BiliMind 调色板（黑白灰 + 科技蓝）。
 *
 * 浅色：#F7F9FB 背景、#FFFFFF 卡片、#E8E8E8 分隔、#A6A6A6 次要文字、#393939 正文、
 * #0052D9 主色、#3D7EFF 浅调。
 * 深色：#121212 背景、#1E1E1E 卡片、#2B2B2B 分隔、#777777 次要文字、#E8E8E8 正文、
 * #1E3A5F 深蓝容器、#49D6E8 冰青蓝点亮色。
 * 蓝色占比控制在 10% 以内，仅用于主操作与当前状态；不保留绿色调。
 */
internal object Palette {

    // 中性骨架 —— 浅色
    val Ink = Color(0xFF393939)          // 正文
    val Slate = Color(0xFF6E6E6E)        // 次级（尽量少用，不做说明性灰字）
    val Mist = Color(0xFFA6A6A6)         // 占位/三级
    val Hairline = Color(0xFFE8E8E8)     // 分隔线
    val Paper = Color(0xFFF7F9FB)        // 页面底色
    val Surface = Color(0xFFFFFFFF)      // 卡片
    val SurfaceMuted = Color(0xFFF0F3F7) // 次级容器

    // 中性骨架 —— 深色
    val InkDark = Color(0xFFE8E8E8)
    val SlateDark = Color(0xFF777777)
    val MistDark = Color(0xFF5C5C5C)
    val HairlineDark = Color(0xFF2B2B2B)
    val PaperDark = Color(0xFF121212)
    val SurfaceDark = Color(0xFF1E1E1E)
    val SurfaceMutedDark = Color(0xFF262626)

    // AMOLED
    val PureBlack = Color(0xFF000000)
    val SurfaceAmoled = Color(0xFF0A0A0A)

    // 科技蓝（主强调）
    val MagnetLight = Color(0xFF0052D9)
    val MagnetDark = Color(0xFF49D6E8)
    val MagnetContainerLight = Color(0xFFEAF1FF)
    val MagnetContainerDark = Color(0xFF1E3A5F)
    val MagnetBrightLight = Color(0xFF3D7EFF)
    val MagnetBrightDark = Color(0xFF49D6E8)

    // 语义色 —— 克制使用，仅状态。成功态也走蓝色系，避免出现绿色调。
    val Success = Color(0xFF0052D9)
    val SuccessDark = Color(0xFF49D6E8)
    val Warning = Color(0xFFB26A00)
    val WarningDark = Color(0xFFE8B75C)
    val Danger = Color(0xFFB3261E)
    val DangerDark = Color(0xFFF2B8B5)

    // B站标识色，仅用于「来源标记」，不做主题色
    val BiliPink = Color(0xFFFB7299)
}
