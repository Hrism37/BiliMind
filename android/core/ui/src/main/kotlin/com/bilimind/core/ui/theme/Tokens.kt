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
 * 窗口宽度档位（对齐 Material 3 / Apple iPad 的布局直觉）：
 * - COMPACT  (< 600dp)：手机竖屏
 * - MEDIUM   (600–839dp)：折叠屏展开 / 小平板竖屏
 * - EXPANDED (840–1199dp)：平板横屏 / 13 寸竖屏
 * - LARGE    (>= 1200dp)：13 寸横屏、桌面窗口
 */
enum class WindowWidthClass { COMPACT, MEDIUM, EXPANDED, LARGE }

/**
 * 自适应尺寸：不是只在「手机 / 平板」二选一，而是按窗口宽度逐级放大字体、
 * 按钮、图标、顶栏与留白（13 寸平板横屏不再显小）。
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
            WindowWidthClass.MEDIUM -> 1.10f
            WindowWidthClass.EXPANDED -> 1.22f
            WindowWidthClass.LARGE -> 1.34f
        }

    /** 主按钮最小高度（更大的屏幕给更大的点击目标）。 */
    val buttonMinHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 48.dp
            WindowWidthClass.MEDIUM -> 54.dp
            WindowWidthClass.EXPANDED -> 60.dp
            WindowWidthClass.LARGE -> 68.dp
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
            WindowWidthClass.MEDIUM -> 64.dp
            WindowWidthClass.EXPANDED -> 72.dp
            WindowWidthClass.LARGE -> 80.dp
        }

    /** 页面左右留白。 */
    val screenGutter: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 20.dp
            WindowWidthClass.MEDIUM -> 24.dp
            WindowWidthClass.EXPANDED -> 32.dp
            WindowWidthClass.LARGE -> 44.dp
        }

    /** 阅读列最大宽度（大屏字号变大后同步放宽，保持舒适行长）。 */
    val contentMaxWidth: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 680.dp
            WindowWidthClass.MEDIUM -> 680.dp
            WindowWidthClass.EXPANDED -> 760.dp
            WindowWidthClass.LARGE -> 880.dp
        }

    /** 卡片/分组内部留白。 */
    val cardPadding: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 16.dp
            WindowWidthClass.MEDIUM -> 18.dp
            WindowWidthClass.EXPANDED -> 22.dp
            WindowWidthClass.LARGE -> 26.dp
        }

    /** 列表行最小高度。 */
    val listRowMinHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 56.dp
            WindowWidthClass.MEDIUM -> 62.dp
            WindowWidthClass.EXPANDED -> 70.dp
            WindowWidthClass.LARGE -> 78.dp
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
            WindowWidthClass.EXPANDED -> 260.dp
            WindowWidthClass.LARGE -> 300.dp
        }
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
