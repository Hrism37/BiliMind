package com.bilimind.core.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** 语义扩展色，Material3 配色之外的业务色。 */
data class BiliMindExtraColors(
    val hairline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val biliPink: Color,
    val isAmoled: Boolean,
    // 语义色容器底色（StatusPill / ErrorCallout 等使用）。
    // 追加在末尾并带默认值，保证既有 9 参数构造/调用方不破坏。
    val successContainer: Color = Color.Transparent,
    val warningContainer: Color = Color.Transparent,
    val dangerContainer: Color = Color.Transparent,
    // 科技蓝浅调 / 次级容器，追加在末尾保持旧构造兼容。
    val accentBright: Color = Color(0xFF3D7EFF),
    val surfaceMuted: Color = Color(0xFFF0F3F7),
)

val LocalBiliMindExtra = staticCompositionLocalOf {
    BiliMindExtraColors(
        hairline = Palette.Hairline,
        textPrimary = Palette.Ink,
        textSecondary = Palette.Slate,
        textTertiary = Palette.Mist,
        success = Palette.Success,
        warning = Palette.Warning,
        danger = Palette.Danger,
        biliPink = Palette.BiliPink,
        isAmoled = false,
        successContainer = Palette.MagnetContainerLight,
        warningContainer = Color(0xFFFFF4D6),
        dangerContainer = Color(0xFFFFE8E6),
        accentBright = Palette.MagnetBrightLight,
        surfaceMuted = Palette.SurfaceMuted,
    )
}

private val LightScheme = lightColorScheme(
    primary = Palette.MagnetLight,
    onPrimary = Color.White,
    primaryContainer = Palette.MagnetContainerLight,
    onPrimaryContainer = Color(0xFF0051A8),
    secondary = Palette.MagnetBrightLight,
    onSecondary = Color.White,
    secondaryContainer = Palette.SurfaceMuted,
    onSecondaryContainer = Palette.Ink,
    background = Palette.Paper,
    onBackground = Palette.Ink,
    surface = Palette.Surface,
    onSurface = Palette.Ink,
    surfaceVariant = Palette.SurfaceMuted,
    onSurfaceVariant = Palette.Slate,
    outline = Color(0xFFC6C6C8),
    outlineVariant = Palette.SurfaceMuted,
    surfaceTint = Color.Transparent,
    error = Palette.Danger,
    onError = Color.White,
    errorContainer = Color(0xFFFFE8E6),
    onErrorContainer = Palette.Danger,
)

private val DarkScheme = darkColorScheme(
    primary = Palette.MagnetDark,
    onPrimary = Color.White,
    primaryContainer = Palette.MagnetContainerDark,
    onPrimaryContainer = Palette.MagnetBrightDark,
    secondary = Palette.MagnetBrightDark,
    onSecondary = Color(0xFF001E33),
    secondaryContainer = Palette.SurfaceMutedDark,
    onSecondaryContainer = Palette.InkDark,
    background = Palette.PaperDark,
    onBackground = Palette.InkDark,
    surface = Palette.SurfaceDark,
    onSurface = Palette.InkDark,
    surfaceVariant = Palette.SurfaceMutedDark,
    onSurfaceVariant = Palette.SlateDark,
    outline = Color(0xFF48484A),
    outlineVariant = Palette.HairlineDark,
    error = Palette.DangerDark,
    onError = Color.White,
    errorContainer = Color(0xFF3A1D1A),
    onErrorContainer = Palette.DangerDark,
    surfaceTint = Color.Transparent,
)

private val AmoledDarkScheme = DarkScheme.copy(
    background = Palette.PureBlack,
    surface = Palette.SurfaceAmoled,
    surfaceVariant = Color(0xFF222224),
)

/** 变曲率圆角体系映射到 Material3 Shapes，替代普通圆弧圆角。 */
private val BiliMindShapes: Shapes = BiliMindShapesFactory.create(
    VariableCornerShape(8.dp),
    VariableCornerShape(12.dp),
    VariableCornerShape(16.dp),
    VariableCornerShape(18.dp),
    VariableCornerShape(28.dp),
)

/**
 * 排版：Apple HIG 式字号阶梯（大标题 34、标题 28/22/20、正文 17、脚注 13、说明 12），
 * 标题收紧字距、正文行高放宽保证长文可读。
 * 不引入自定义字体文件以控制包体。
 */
private val BiliMindTypography = Typography(
    displaySmall = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineLarge = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)

/** 间距体系，避免各处 magic number。 */
object Space {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val huge = 48.dp
}

/**
 * 圆角体系：偏好「更方」的 Apple 式克制圆角（变曲率，但不做胶囊）。
 * 按钮/标签/卡片统一走 [VariableCornerShape] 或 Material3 Shapes。
 * pill 仅为兼容旧调用保留名称，实际值同样收小，不再画成 999dp 胶囊。
 */
object Radius {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 28.dp
    val pill = 10.dp
}

@Composable
fun BiliMindTheme(
    mode: ThemeMode = ThemeMode.SYSTEM,
    amoled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (mode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val scheme = when {
        dark && amoled -> AmoledDarkScheme
        dark -> DarkScheme
        else -> LightScheme
    }
    val extra = BiliMindExtraColors(
        hairline = scheme.outline,
        textPrimary = scheme.onBackground,
        textSecondary = scheme.onSurfaceVariant,
        textTertiary = if (dark) Palette.MistDark else Palette.Mist,
        success = if (dark) Palette.SuccessDark else Palette.Success,
        warning = if (dark) Palette.WarningDark else Palette.Warning,
        danger = if (dark) Palette.DangerDark else Palette.Danger,
        biliPink = Palette.BiliPink,
        isAmoled = dark && amoled,
        successContainer = if (dark) Palette.MagnetContainerDark else Palette.MagnetContainerLight,
        warningContainer = if (dark) Color(0xFF3A2F12) else Color(0xFFFFF4D6),
        dangerContainer = if (dark) Color(0xFF3A1D1A) else Color(0xFFFFE8E6),
        accentBright = if (dark) Palette.MagnetBrightDark else Palette.MagnetBrightLight,
        surfaceMuted = if (dark) Palette.SurfaceMutedDark else Palette.SurfaceMuted,
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !dark
        }
    }

    val configuration = LocalConfiguration.current
    val screenWidth = configuration.screenWidthDp
    val smallestWidth = configuration.smallestScreenWidthDp
    val tabletLike = smallestWidth >= 600
    val widthClass = when {
        // 手机横屏仍是手机：不因为 screenWidthDp 变大就放大整套字号。
        !tabletLike && screenWidth < 1200 -> WindowWidthClass.COMPACT
        screenWidth >= 1200 -> WindowWidthClass.LARGE
        screenWidth >= Layout.expandedBreakpointDp -> WindowWidthClass.EXPANDED
        screenWidth >= 600 -> WindowWidthClass.MEDIUM
        else -> WindowWidthClass.COMPACT
    }
    val adaptive = AdaptiveSizes(
        widthClass = widthClass,
    )
    val density = LocalDensity.current
    // 大屏按窗口档位放大字号；保留系统字号设置（无障碍放大）作为乘数。
    val scaledDensity = Density(
        density = density.density,
        fontScale = density.fontScale * adaptive.fontScale,
    )
    CompositionLocalProvider(
        LocalBiliMindExtra provides extra,
        LocalAdaptiveSizes provides adaptive,
        LocalDensity provides scaledDensity,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = BiliMindTypography,
            shapes = BiliMindShapes,
            content = content,
        )
    }
}
