package com.bilimind.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 图标尺寸阶梯：与正文、行高对齐，避免各处硬编码。 */
object IconSize {
    val xs = 14.dp
    val sm = 16.dp
    val md = 18.dp
    val lg = 20.dp
    val xl = 24.dp
}

/** 层次高度：克制使用阴影，主要靠分组表面与细线分层。 */
object Elevation {
    val none = 0.dp
    val raised = 1.dp
    val sheet = 3.dp
}

/** 布局常量：页面留白、内容列宽、窗口断点。 */
object Layout {
    val phoneGutter = 16.dp
    val tabletGutter = 32.dp
    val maxContentWidth = 680.dp
    val maxDialogueWidth = 720.dp
    val wideContentWidth = 1200.dp
    const val mediumBreakpointDp = 600
    const val expandedBreakpointDp = 840
    const val largeBreakpointDp = 1200
    const val tabletBreakpointDp = 840
}

/**
 * 窗口宽度档位（依据当前窗口宽度，而非设备是否平板）：
 * - COMPACT  (< 600dp)：手机竖屏
 * - MEDIUM   (600–839dp)：折叠屏展开 / 小平板 / 手机横屏
 * - EXPANDED (840–1199dp)：平板、13 寸竖屏
 * - LARGE    (>= 1200dp)：13 寸横屏、桌面窗口（≥1600dp 通过最大宽度约束处理）
 */
enum class WindowWidthClass {
    COMPACT, MEDIUM, EXPANDED, LARGE;

    companion object {
        fun fromWidthDp(widthDp: Int): WindowWidthClass = when {
            widthDp >= Layout.largeBreakpointDp -> LARGE
            widthDp >= Layout.expandedBreakpointDp -> EXPANDED
            widthDp >= Layout.mediumBreakpointDp -> MEDIUM
            else -> COMPACT
        }
    }
}

/**
 * 自适应尺寸：按窗口宽度档位放大点击目标、留白、控制高度与少量字号。
 * 所有属性都保留旧名称，旧页面可继续编译；新页面优先使用 [isExpandedLayout] 等语义属性。
 */
@Immutable
data class AdaptiveSizes(val widthClass: WindowWidthClass) {

    /** 兼容旧的二值判断。 */
    constructor(isTablet: Boolean) : this(
        if (isTablet) WindowWidthClass.EXPANDED else WindowWidthClass.COMPACT,
    )

    val isCompact: Boolean get() = widthClass == WindowWidthClass.COMPACT
    val isTablet: Boolean get() = widthClass == WindowWidthClass.EXPANDED || widthClass == WindowWidthClass.LARGE
    val isExpandedLayout: Boolean get() = widthClass == WindowWidthClass.EXPANDED || widthClass == WindowWidthClass.LARGE

    /** 字号轻微放大（系统 fontScale 仍作为无障碍乘数保留）。 */
    val fontScale: Float
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 1f
            WindowWidthClass.MEDIUM -> 1.02f
            WindowWidthClass.EXPANDED -> 1.05f
            WindowWidthClass.LARGE -> 1.08f
        }

    /** 主按钮/操作行最小高度，保证触达 ≥48dp。 */
    val buttonMinHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 48.dp
            WindowWidthClass.MEDIUM -> 52.dp
            WindowWidthClass.EXPANDED -> 56.dp
            WindowWidthClass.LARGE -> 60.dp
        }

    val touchTarget: Dp get() = maxOf(buttonMinHeight, 48.dp)

    val icon: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 20.dp
            WindowWidthClass.MEDIUM -> 22.dp
            WindowWidthClass.EXPANDED -> 24.dp
            WindowWidthClass.LARGE -> 28.dp
        }

    val topBarHeight: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 56.dp
            WindowWidthClass.MEDIUM -> 60.dp
            WindowWidthClass.EXPANDED -> 64.dp
            WindowWidthClass.LARGE -> 68.dp
        }

    /** 页面左右留白。 */
    val screenGutter: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 16.dp
            WindowWidthClass.MEDIUM -> 20.dp
            WindowWidthClass.EXPANDED -> 24.dp
            WindowWidthClass.LARGE -> 32.dp
        }

    /** 阅读/表单列最大宽度。 */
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

    /** 双栏侧栏宽度。 */
    val sidebarWidth: Dp
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 0.dp
            WindowWidthClass.MEDIUM -> 220.dp
            WindowWidthClass.EXPANDED -> 280.dp
            WindowWidthClass.LARGE -> 320.dp
        }

    /** 内容网格列数建议。 */
    val gridColumns: Int
        get() = when (widthClass) {
            WindowWidthClass.COMPACT -> 1
            WindowWidthClass.MEDIUM -> 2
            WindowWidthClass.EXPANDED -> 2
            WindowWidthClass.LARGE -> 3
        }
}

val LocalAdaptiveSizes = compositionLocalOf { AdaptiveSizes(WindowWidthClass.COMPACT) }

/** 阅读器排版 Token：中文长文正文 16sp / 行高 26sp，段落靠留白分隔。 */
object ReaderTokens {
    val bodySize = 16.sp
    val bodyLineHeight = 26.sp
    val paragraphGap = 16.dp
    val titleSize = 24.sp
    val metaSize = 13.sp
}
