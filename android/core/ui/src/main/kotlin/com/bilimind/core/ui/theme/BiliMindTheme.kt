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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** 语义扩展色，Material3 配色之外的业务色。新增字段必须带默认值以保持兼容。 */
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
    val successContainer: Color = Color.Transparent,
    val warningContainer: Color = Color.Transparent,
    val dangerContainer: Color = Color.Transparent,
    val accentBright: Color = Color(0xFF3D7EFF),
    val surfaceMuted: Color = Color(0xFFF0F3F7),
    val surfaceElevated: Color = Color.Unspecified,
    val surfacePressed: Color = Color.Unspecified,
    val onAccent: Color = Color.White,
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
        successContainer = Palette.SuccessContainer,
        warningContainer = Palette.WarningContainer,
        dangerContainer = Palette.DangerContainer,
        accentBright = Palette.MagnetBrightLight,
        surfaceMuted = Palette.SurfaceMuted,
        surfaceElevated = Palette.SurfaceElevated,
        surfacePressed = Palette.SurfacePressed,
    )
}

private val LightScheme = lightColorScheme(
    primary = Palette.AccentLight,
    onPrimary = Color.White,
    primaryContainer = Palette.AccentContainerLight,
    onPrimaryContainer = Palette.AccentLight,
    secondary = Palette.AccentLight,
    onSecondary = Color.White,
    secondaryContainer = Palette.SurfacePressed,
    onSecondaryContainer = Palette.Ink,
    background = Palette.Paper,
    onBackground = Palette.Ink,
    surface = Palette.Surface,
    onSurface = Palette.Ink,
    surfaceVariant = Palette.SurfacePressed,
    onSurfaceVariant = Palette.Slate,
    outline = Palette.Hairline,
    outlineVariant = Palette.Hairline,
    surfaceTint = Color.Transparent,
    error = Palette.Danger,
    onError = Color.White,
    errorContainer = Palette.DangerContainer,
    onErrorContainer = Palette.Danger,
)

private val DarkScheme = darkColorScheme(
    primary = Palette.AccentDark,
    onPrimary = Color.White,
    primaryContainer = Palette.AccentContainerDark,
    onPrimaryContainer = Palette.AccentDark,
    secondary = Palette.AccentDark,
    onSecondary = Color.White,
    secondaryContainer = Palette.SurfacePressedDark,
    onSecondaryContainer = Palette.InkDark,
    background = Palette.PaperDark,
    onBackground = Palette.InkDark,
    surface = Palette.SurfaceDark,
    onSurface = Palette.InkDark,
    surfaceVariant = Palette.SurfacePressedDark,
    onSurfaceVariant = Palette.SlateDark,
    outline = Palette.HairlineDark,
    outlineVariant = Palette.HairlineDark,
    surfaceTint = Color.Transparent,
    error = Palette.DangerDark,
    onError = Color(0xFF1C0505),
    errorContainer = Palette.DangerContainerDark,
    onErrorContainer = Palette.DangerDark,
)

private val AmoledDarkScheme = DarkScheme.copy(
    background = Palette.PureBlack,
    surface = Palette.SurfaceAmoled,
    surfaceVariant = Palette.SurfacePressedDark,
)

/** 变曲率圆角体系映射到 Material3 Shapes，替代普通圆弧圆角。 */
private val BiliMindShapes: Shapes = BiliMindShapesFactory.create(
    VariableCornerShape(8.dp),
    VariableCornerShape(12.dp),
    VariableCornerShape(16.dp),
    VariableCornerShape(20.dp),
    VariableCornerShape(28.dp),
)

/**
 * 排版阶梯：Display 32、Title 24/20、Headline 17、Body 15、Callout 13、Caption 12。
 * 行高与字重克制，不引入自定义字体文件。
 */
private val BiliMindTypography = Typography(
    displaySmall = TextStyle(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineLarge = TextStyle(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)

/** 间距体系（4dp 基准），避免各处 magic number。 */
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
 * 圆角体系：Apple 式克制的变曲率圆角。
 * 控制 12dp、卡片/分组 20dp、弹窗/面板 28dp；不把所有组件做成胶囊。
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
        successContainer = if (dark) Palette.SuccessContainerDark else Palette.SuccessContainer,
        warningContainer = if (dark) Palette.WarningContainerDark else Palette.WarningContainer,
        dangerContainer = if (dark) Palette.DangerContainerDark else Palette.DangerContainer,
        accentBright = if (dark) Palette.AccentDark else Palette.AccentLight,
        surfaceMuted = if (dark) Palette.SurfaceMutedDark else Palette.SurfaceMuted,
        surfaceElevated = when {
            dark && amoled -> Palette.SurfaceAmoledElevated
            dark -> Palette.SurfaceElevatedDark
            else -> Palette.SurfaceElevated
        },
        surfacePressed = if (dark) Palette.SurfacePressedDark else Palette.SurfacePressed,
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !dark
        }
    }

    // 依据当前窗口宽度判定大小类（折叠屏/分屏/横竖屏切换都会触发重组）。
    val configuration = LocalConfiguration.current
    val widthClass = WindowWidthClass.fromWidthDp(configuration.screenWidthDp)
    val adaptive = AdaptiveSizes(widthClass = widthClass)
    val density = LocalDensity.current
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
