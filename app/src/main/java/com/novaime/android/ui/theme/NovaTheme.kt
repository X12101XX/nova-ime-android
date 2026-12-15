package com.novaime.android.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.novaime.android.settings.ThemeMode

/**
 * 精致中性蓝灰 Material 3 浅色调色板（Android 11 及以下或关闭动态取色时的回退方案）。
 * 严格遵循 tonal surface 层级：
 * - 键盘底板：surfaceContainerLow (#ECEFF4)
 * - 字母键：surfaceContainerHighest (#FFFFFF)
 * - 功能键：secondaryContainer (#D6E0EC)
 * - 主操作键：primary (#355C8C)
 */
private val NovaLightColorScheme = lightColorScheme(
    primary = Color(0xFF355C8C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD4E3FF),
    onPrimaryContainer = Color(0xFF001C3A),

    secondary = Color(0xFF536071),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD7E2F0),
    onSecondaryContainer = Color(0xFF101C2B),

    tertiary = Color(0xFF665789),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFECE3FA),
    onTertiaryContainer = Color(0xFF23173D),

    error = Color(0xFFB8521E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE3D5),
    onErrorContainer = Color(0xFF471B04),

    background = Color(0xFFF6F8FB),
    onBackground = Color(0xFF191C20),
    surface = Color(0xFFF6F8FB),
    onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFE0E5EC),
    onSurfaceVariant = Color(0xFF434952),
    outline = Color(0xFF737983),
    outlineVariant = Color(0xFFC4CBD4),

    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFECEFF4),
    surfaceContainer = Color(0xFFE6EAF0),
    surfaceContainerHigh = Color(0xFFDFE4EC),
    surfaceContainerHighest = Color(0xFFFFFFFF)
)

/**
 * 精致中性蓝灰 Material 3 深色调色板。
 * - 键盘底板：surfaceContainerLow (#181C22)
 * - 字母键：surfaceContainerHighest (#2C323B)
 * - 功能键：secondaryContainer (#354254)
 * - 主操作键：primary (#A5C8FF)
 */
private val NovaDarkColorScheme = darkColorScheme(
    primary = Color(0xFFA5C8FF),
    onPrimary = Color(0xFF06305E),
    primaryContainer = Color(0xFF1D4674),
    onPrimaryContainer = Color(0xFFD4E3FF),

    secondary = Color(0xFFBBC7D8),
    onSecondary = Color(0xFF253140),
    secondaryContainer = Color(0xFF344152),
    onSecondaryContainer = Color(0xFFD7E2F0),

    tertiary = Color(0xFFD2C0F7),
    onTertiary = Color(0xFF372957),
    tertiaryContainer = Color(0xFF3F3457),
    onTertiaryContainer = Color(0xFFECE3FA),

    error = Color(0xFFFFB591),
    onError = Color(0xFF5D2306),
    errorContainer = Color(0xFF5A2B12),
    onErrorContainer = Color(0xFFFCE3D5),

    background = Color(0xFF111418),
    onBackground = Color(0xFFE2E6EC),
    surface = Color(0xFF111418),
    onSurface = Color(0xFFE2E6EC),
    surfaceVariant = Color(0xFF282E36),
    onSurfaceVariant = Color(0xFFC3C9D2),
    outline = Color(0xFF8D939C),
    outlineVariant = Color(0xFF414852),

    surfaceContainerLowest = Color(0xFF0C0F13),
    surfaceContainerLow = Color(0xFF181C22),
    surfaceContainer = Color(0xFF1E232A),
    surfaceContainerHigh = Color(0xFF252B33),
    surfaceContainerHighest = Color(0xFF2F3640)
)

@Composable
fun NovaImeTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> NovaDarkColorScheme
        else -> NovaLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
