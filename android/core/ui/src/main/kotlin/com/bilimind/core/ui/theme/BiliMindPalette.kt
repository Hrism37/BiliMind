package com.bilimind.core.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * BiliMind 调色板（Apple 分组式黑白灰 + 系统科技蓝）。
 *
 * 浅色：#F2F2F7 分组背景、#FFFFFF 卡片、#C6C6C8/#E5E5EA 分隔、#6C6C70 次要文字、
 * #1C1C1E 正文、#007AFF 主色（systemBlue）、#E8F2FF 浅蓝容器。
 * 深色：#000000 背景、#1C1C1E 卡片、#2C2C2E 抬升表面、#38383A/#48484A 分隔、
 * #AEAEB2 次要文字、#F2F2F7 正文、#0A84FF 主色（dark systemBlue）、#64D2FF 亮蓝点缀。
 * 蓝色只用于主操作、选中与链接；成功态沿用科技蓝，不引入绿色调。
 */
internal object Palette {

    // 中性骨架 —— 浅色
    val Ink = Color(0xFF1C1C1E)          // 正文
    val Slate = Color(0xFF6C6C70)        // 次级文字（保证 4.5:1 对比度）
    val Mist = Color(0xFFAEAEB2)         // 占位/三级
    val Hairline = Color(0xFFD1D1D6)     // 分隔线
    val Paper = Color(0xFFF2F2F7)        // 分组页面底色
    val Surface = Color(0xFFFFFFFF)      // 卡片
    val SurfaceMuted = Color(0xFFE5E5EA) // 次级容器 / 搜索框 / 分段底

    // 中性骨架 —— 深色
    val InkDark = Color(0xFFF2F2F7)
    val SlateDark = Color(0xFFAEAEB2)
    val MistDark = Color(0xFF6C6C70)
    val HairlineDark = Color(0xFF38383A)
    val PaperDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF1C1C1E)
    val SurfaceMutedDark = Color(0xFF2C2C2E)

    // AMOLED
    val PureBlack = Color(0xFF000000)
    val SurfaceAmoled = Color(0xFF151517)

    // 科技蓝（主强调）
    val MagnetLight = Color(0xFF007AFF)
    val MagnetDark = Color(0xFF0A84FF)
    val MagnetContainerLight = Color(0xFFE8F2FF)
    val MagnetContainerDark = Color(0xFF12304F)
    val MagnetBrightLight = Color(0xFF007AFF)
    val MagnetBrightDark = Color(0xFF64D2FF)

    // 语义色 —— 克制使用，仅状态。成功态也走蓝色系，避免出现绿色调。
    val Success = Color(0xFF007AFF)
    val SuccessDark = Color(0xFF0A84FF)
    val Warning = Color(0xFF9A6700)
    val WarningDark = Color(0xFFFFD60A)
    val Danger = Color(0xFFD70015)
    val DangerDark = Color(0xFFFF453A)

    // B站标识色，仅用于「来源标记」，不做主题色
    val BiliPink = Color(0xFFFB7299)
}
