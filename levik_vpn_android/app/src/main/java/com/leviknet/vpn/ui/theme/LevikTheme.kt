package com.leviknet.vpn.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontVariation
import com.leviknet.vpn.R
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.leviknet.vpn.data.ThemeMode

val LevikBlue = Color(0xFF2563EB)
val LevikDarkBlue = Color(0xFF1D4ED8)
val LevikBrightBlue = Color(0xFF0284C7)
val LevikCyan = Color(0xFF06B6D4)
val LevikGreen = Color(0xFF008677)
val LevikGreenRingFill = Color(0x2422C55E)
val LevikGreenRingBorder = Color(0xFF22C55E)
val LevikPurple = Color(0xFF6366F1)
val LevikPurpleContainer = Color(0xFF23204E)
val LevikTextPrimary = Color(0xFF0F172A)
val LevikTextSecondary = Color(0xFF536581)

// Reference UI specific colors
val LevikDarkBg = Color(0xFF090E18)
val LevikDarkSurface = Color(0xFF0E1520)
val LevikDarkSurfaceCard = Color(0xFF131C2A)
val LevikDarkBorder = Color(0xFF304054)
val LevikDarkBadgeBg = Color(0xFF0D192C)
val LevikDarkMutedText = Color(0xFF9AA8BE)
val LevikLightBg = Color(0xFFF4F7FD)
val LevikLightSurface = Color(0xFFFFFFFF)
val LevikLightSurfaceCard = Color(0xFFE7EDF8)

object LevikDimensions {
    val ScreenHorizontalPadding = 20.dp
    val ScreenVerticalPadding = 18.dp
    val CardRadius = 22.dp
    val ControlRadius = 16.dp
    val ButtonHeight = 52.dp
    val IconButtonSize = 48.dp
    val SectionSpacing = 16.dp
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEEAFE),
    onPrimaryContainer = Color(0xFF1D4ED8),
    secondary = Color(0xFF4F46E5),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEEF2FF),
    onSecondaryContainer = Color(0xFF3730A3),
    tertiary = Color(0xFF008677),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDCFCE7),
    onTertiaryContainer = Color(0xFF14532D),
    background = LevikLightBg,
    onBackground = Color(0xFF0F172A),
    surface = LevikLightSurface,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = LevikLightSurfaceCard,
    onSurfaceVariant = Color(0xFF536581),
    surfaceTint = Color(0xFF2563EB),
    inverseSurface = Color(0xFF111827),
    inverseOnSurface = Color(0xFFF4F7FD),
    inversePrimary = Color(0xFF93C5FD),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFDCE4EF),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B),
    surfaceDim = Color(0xFFE7EDF8),
    surfaceBright = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF4F7FD),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFE7EDF8),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    scrim = Color.Black,
)

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private val Onest = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(R.font.onest, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    },
)

private val LevikTypography = Typography(
    displayLarge = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 48.sp, lineHeight = 56.sp),
    displayMedium = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 40.sp, lineHeight = 48.sp),
    headlineLarge = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 31.sp, lineHeight = 39.sp, letterSpacing = (-1).sp),
    titleSmall = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    labelSmall = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    displaySmall = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.6).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Bold,
        fontSize = 27.sp,
        lineHeight = 33.sp,
        letterSpacing = (-0.35).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Bold,
        fontSize = 23.sp,
        lineHeight = 29.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = Onest,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.15.sp,
    ),
)

private val LevikShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(22.dp),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF69ADFF),
    onPrimary = Color(0xFF06192E),
    primaryContainer = Color(0xFF173054),
    onPrimaryContainer = Color(0xFFA6D0FF),
    secondary = Color(0xFFB7A3FF),
    onSecondary = Color(0xFF1E1B4B),
    secondaryContainer = Color(0xFF2E2A6E),
    onSecondaryContainer = Color(0xFFE0E7FF),
    tertiary = Color(0xFF51DDC2),
    onTertiary = Color(0xFF032A17),
    tertiaryContainer = Color(0xFF0B3D28),
    onTertiaryContainer = Color(0xFF8FF0B8),
    background = LevikDarkBg,
    onBackground = Color(0xFFF4F7FF),
    surface = LevikDarkSurface,
    onSurface = Color(0xFFF4F7FF),
    surfaceVariant = LevikDarkSurfaceCard,
    onSurfaceVariant = LevikDarkMutedText,
    surfaceTint = LevikBlue,
    inverseSurface = Color(0xFFEAF0FA),
    inverseOnSurface = Color(0xFF0A1220),
    inversePrimary = LevikDarkBlue,
    outline = LevikDarkBorder,
    outlineVariant = Color(0xFF263041),
    error = Color(0xFFF87171),
    onError = Color(0xFF3B0808),
    errorContainer = Color(0xFF531919),
    onErrorContainer = Color(0xFFFFCACA),
    surfaceDim = Color(0xFF020611),
    surfaceBright = Color(0xFF111D30),
    surfaceContainerLowest = Color(0xFF020611),
    surfaceContainerLow = Color(0xFF06101E),
    surfaceContainer = LevikDarkSurfaceCard,
    surfaceContainerHigh = LevikDarkSurfaceCard,
    surfaceContainerHighest = Color(0xFF111E31),
    scrim = Color.Black,
)

@Composable
fun LevikTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    useDynamicColors: Boolean = false,
    content: @Composable () -> Unit,
) {
    val systemInDark = isSystemInDarkTheme()
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> systemInDark
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }
    val colorScheme = when {
        useDynamicColors && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        isDark -> DarkColors
        else -> LightColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            window.statusBarColor = colorScheme.background.toArgb()
            window.navigationBarColor = colorScheme.background.toArgb()
            insetsController.isAppearanceLightStatusBars = !isDark
            insetsController.isAppearanceLightNavigationBars = !isDark
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = LevikTypography,
        shapes = LevikShapes,
    ) {
        CompositionLocalProvider(LocalContentColor provides colorScheme.onBackground, content = content)
    }
}

object LevikSwitchDefaults {
    @Composable
    fun colors(
        checkedThumbColor: Color = Color.White,
        checkedTrackColor: Color = MaterialTheme.colorScheme.primary,
        checkedBorderColor: Color = MaterialTheme.colorScheme.primary,
        uncheckedThumbColor: Color = if (MaterialTheme.colorScheme.background.luminance() > 0.5f) {
            Color(0xFF64748B) // High contrast Slate-500 thumb on light background
        } else {
            Color(0xFF94A3B8) // Slate-400 thumb on dark background
        },
        uncheckedTrackColor: Color = if (MaterialTheme.colorScheme.background.luminance() > 0.5f) {
            Color(0xFFE2E8F0) // Slate-200 track on light background
        } else {
            Color(0xFF1E293B) // Slate-800 track on dark background
        },
        uncheckedBorderColor: Color = if (MaterialTheme.colorScheme.background.luminance() > 0.5f) {
            Color(0xFF94A3B8) // Slate-400 border contour on light background
        } else {
            Color(0xFF334155) // Slate-700 border contour on dark background
        },
    ): androidx.compose.material3.SwitchColors = androidx.compose.material3.SwitchDefaults.colors(
        checkedThumbColor = checkedThumbColor,
        checkedTrackColor = checkedTrackColor,
        checkedBorderColor = checkedBorderColor,
        uncheckedThumbColor = uncheckedThumbColor,
        uncheckedTrackColor = uncheckedTrackColor,
        uncheckedBorderColor = uncheckedBorderColor,
    )
}
