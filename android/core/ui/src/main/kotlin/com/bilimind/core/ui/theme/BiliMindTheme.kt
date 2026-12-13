package com.bilimind.core.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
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
    )
}

private val LightScheme = lightColorScheme(
    primary = Palette.MagnetLight,
    onPrimary = Color.White,
    primaryContainer = Palette.MagnetContainerLight,
    onPrimaryContainer = Color(0xFF00363B),
    secondary = Palette.Slate,
    onSecondary = Color.White,
    background = Palette.Paper,
    onBackground = Palette.Ink,
    surface = Palette.Surface,
    onSurface = Palette.Ink,
    surfaceVariant = Color(0xFFF0F2F5),
    onSurfaceVariant = Palette.Slate,
    outline = Palette.Hairline,
    outlineVariant = Color(0xFFEDEFF2),
    error = Palette.Danger,
    onError = Color.White,
)

private val DarkScheme = darkColorScheme(
    primary = Palette.MagnetDark,
    onPrimary = Color(0xFF00363B),
    primaryContainer = Palette.MagnetContainerDark,
    onPrimaryContainer = Palette.MagnetDark,
    secondary = Palette.SlateDark,
    onSecondary = Color(0xFF101216),
    background = Palette.PaperDark,
    onBackground = Palette.InkDark,
    surface = Palette.SurfaceDark,
    onSurface = Palette.InkDark,
    surfaceVariant = Color(0xFF23272D),
    onSurfaceVariant = Palette.SlateDark,
    outline = Palette.HairlineDark,
    outlineVariant = Color(0xFF1F232A),
    error = Palette.DangerDark,
    onError = Color(0xFF3B0907),
)

private val AmoledDarkScheme = DarkScheme.copy(
    background = Palette.PureBlack,
    surface = Palette.SurfaceAmoled,
    surfaceVariant = Color(0xFF14161A),
)

/**
 * 排版：标题收紧字距显克制；正文行高放宽保证长文可读。
 * 不引入自定义字体文件以控制包体。
 */
private val BiliMindTypography = Typography(
    headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontSize = 25.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 26.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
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

/** 圆角体系：克制，不用过度圆角。 */
object Radius {
    val sm = 6.dp
    val md = 10.dp
    val lg = 14.dp
    val pill = 999.dp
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
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !dark
        }
    }

    CompositionLocalProvider(LocalBiliMindExtra provides extra) {
        MaterialTheme(
            colorScheme = scheme,
            typography = BiliMindTypography,
            content = content,
        )
    }
}
