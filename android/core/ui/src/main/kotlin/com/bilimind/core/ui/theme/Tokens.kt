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
 * 手机左右留白 16dp，平板 24–32dp；长文最大宽度 640dp（大屏 680–720dp），
 * 对话最大宽度 680dp，宽度到 840dp 时进入双栏/平板布局。
 */
object Layout {
    val phoneGutter = 16.dp
    val tabletGutter = 32.dp
    val maxContentWidth = 640.dp
    val maxDialogueWidth = 680.dp
    val wideContentWidth = 1200.dp
    const val expandedBreakpointDp = 840
    const val tabletBreakpointDp = 840
}

/**
 * 窗口宽度档位（对齐 Material 3 / Apple iPad 的布局直觉）：
 * - COMPACT  (< 600dp)：手机竖屏
 * - MEDIUM   (600–839dp)：折叠屏展开 / 小平板竖屏
 * - EXPANDED (840–1199dp)：平板横屏 / 13 寸竖屏
 * - LARGE    (>= 1200dp)：13 寸横屏、桌面窗口
 */
enum class WindowWidthClass { COMPACT, MEDIUM, EXPANDED, LARGE }

/**
     * 自适应尺寸：按窗口宽度档位逐级放大点击目标、留白、图标与顶栏；
     * 字号只做轻微放大（Apple 式的克制），更多靠间距、控件高度和列宽建立层级。
     * 字号通过 [BiliMindTheme] 里的 LocalDensity.fontScale 统一放大，
     * 其余尺寸由本类提供，屏幕无需各自硬编码判断。
 */
@Immutable
data class AdaptiveSizes(val widthClass: WindowWidthClass) {
    /** 兼容旧的二值判断：EXPANDED 及以上视作平板。 */
    constructor(isTablet: Boolean) : this(
        if (isTablet) WindowWidthClass.EXPANDED else WindowWidthClass.COMPACT,
    )

    val isTablet: Boolean get() = widthClass == WindowWidthClass.EXPANDED || widthClass == WindowWidthClass.LARGE

    /** 字号缩放系数（由主题乘到系统 fontScale 上，sp 自动跟随）。 */
    val fontScale: Float
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 1f
            WindowWidthClass.MEDIUM -> 1.04f
            WindowWidthClass.EXPANDED -> 1.08f
            WindowWidthClass.LARGE -> 1.12f
        }

    /** 主按钮最小高度（更大的屏幕给更大的点击目标）。 */
    val buttonMinHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 50.dp
            WindowWidthClass.MEDIUM -> 52.dp
            WindowWidthClass.EXPANDED -> 56.dp
            WindowWidthClass.LARGE -> 60.dp
        }

    val touchTarget: Dp get() = buttonMinHeight

    val icon: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 22.dp
            WindowWidthClass.MEDIUM -> 24.dp
            WindowWidthClass.EXPANDED -> 28.dp
            WindowWidthClass.LARGE -> 32.dp
        }

    val topBarHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 56.dp
            WindowWidthClass.MEDIUM -> 56.dp
            WindowWidthClass.EXPANDED -> 60.dp
            WindowWidthClass.LARGE -> 64.dp
        }

    /** 页面左右留白。 */
    val screenGutter: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 16.dp
            WindowWidthClass.MEDIUM -> 20.dp
            WindowWidthClass.EXPANDED -> 24.dp
            WindowWidthClass.LARGE -> 32.dp
        }

    /** 阅读列最大宽度（大屏字号变大后同步放宽，保持舒适行长）。 */
    val contentMaxWidth: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 640.dp
            WindowWidthClass.MEDIUM -> 660.dp
            WindowWidthClass.EXPANDED -> 680.dp
            WindowWidthClass.LARGE -> 720.dp
        }

    /** 卡片/分组内部留白。 */
    val cardPadding: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 16.dp
            WindowWidthClass.MEDIUM -> 18.dp
            WindowWidthClass.EXPANDED -> 20.dp
            WindowWidthClass.LARGE -> 24.dp
        }

    /** 列表行最小高度。 */
    val listRowMinHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 52.dp
            WindowWidthClass.MEDIUM -> 56.dp
            WindowWidthClass.EXPANDED -> 60.dp
            WindowWidthClass.LARGE -> 64.dp
        }

    /** 视频封面缩略图宽度（16:9）。 */
    val thumbnailWidth: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 96.dp
            WindowWidthClass.MEDIUM -> 112.dp
            WindowWidthClass.EXPANDED -> 128.dp
            WindowWidthClass.LARGE -> 144.dp
        }

    val thumbnailHeight: Dp get() = thumbnailWidth * 0.5625f

    /** 双栏设置页/列表页的侧栏宽度。 */
    val sidebarWidth: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 0.dp
            WindowWidthClass.MEDIUM -> 220.dp
            WindowWidthClass.EXPANDED -> 280.dp
            WindowWidthClass.LARGE -> 320.dp
        }
}

val LocalAdaptiveSizes = compositionLocalOf { AdaptiveSizes(false) }

/**
 * 阅读器排版 Token。
 *
 * 正文 17sp / 行高 27sp（≈1.6×）保证中文长文不挤；
 * 段间距 16dp 让段落靠留白分隔，不依赖首行缩进或卡片。
 */
object ReaderTokens {
    val bodySize = 17.sp
    val bodyLineHeight = 27.sp
    val paragraphGap = 16.dp
    val titleSize = 24.sp
    val metaSize = 13.sp
}
