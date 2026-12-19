package com.bilimind.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 图标尺寸阶梯。
 *
 * 图标不做单独「拍脑袋」尺寸：与 16sp 正文、18dp 行高对齐，
 * 让行内图标（16/18dp）和顶栏图标（20/24dp）保持同一套视觉节奏。
 */
object IconSize {
    val xs = 14.dp
    val sm = 16.dp
    val md = 18.dp
    val lg = 20.dp
    val xl = 24.dp
}

/**
 * 层次高度。
 *
 * Editorial Minimalism 倾向用细线和留白分层而非阴影，
 * 所以这里只保留 0 / 1 / 3dp 三档，避免卡片到处浮起。
 */
object Elevation {
    val none = 0.dp
    val raised = 1.dp
    val sheet = 3.dp
}

/**
 * 布局常量：页面留白、正文列宽上限、平板断点。
 *
 * 手机左右留白统一 20dp，平板 32dp；长文最大宽度 680dp、
 * 对话最大宽度 720dp，宽度到 840dp 时进入双栏/平板布局。
 */
object Layout {
    val phoneGutter = 20.dp
    val tabletGutter = 32.dp
    val maxContentWidth = 680.dp
    val maxDialogueWidth = 720.dp
    val wideContentWidth = 1200.dp
    const val expandedBreakpointDp = 840
    const val tabletBreakpointDp = 840
}

/**
 * 自适应尺寸：平板（尤其 13 寸横屏）用更大的按钮、图标与触控区。
 * 通过 CompositionLocal 注入，屏幕无需各自判断窗口宽度。
 */
@Immutable
data class AdaptiveSizes(val isTablet: Boolean) {
    val buttonMinHeight: Dp get() = if (isTablet) 56.dp else 48.dp
    val touchTarget: Dp get() = if (isTablet) 56.dp else 48.dp
    val icon: Dp get() = if (isTablet) 26.dp else 22.dp
    val topBarHeight: Dp get() = if (isTablet) 68.dp else 56.dp
}

val LocalAdaptiveSizes = compositionLocalOf { AdaptiveSizes(false) }

/**
 * 阅读器排版 Token。
 *
 * 正文 17sp / 行高 28sp（≈1.65×）保证中文长文不挤；
 * 段间距 16dp 让段落靠留白分隔，不依赖首行缩进或卡片。
 */
object ReaderTokens {
    val bodySize = 17.sp
    val bodyLineHeight = 28.sp
    val paragraphGap = 16.dp
    val titleSize = 22.sp
    val metaSize = 12.sp
}
