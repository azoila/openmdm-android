package com.openmdm.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Agent theme: dark-first, built on [AgentColors].
 */

// Light color scheme (fallback, rarely used)
private val LightColorScheme = lightColorScheme(
    primary = AgentColors.Primary,
    onPrimary = AgentColors.OnPrimary,
    primaryContainer = AgentColors.PrimaryLight,
    onPrimaryContainer = AgentColors.PrimaryDark,
    secondary = AgentColors.Accent,
    onSecondary = Color.White,
    secondaryContainer = AgentColors.AccentLight,
    onSecondaryContainer = AgentColors.AccentDark,
    tertiary = AgentColors.Info,
    onTertiary = Color.White,
    error = AgentColors.Error,
    onError = Color.White,
    errorContainer = Color(0xFFFFCDD2),
    onErrorContainer = Color(0xFFB71C1C),
    background = Color(0xFFFAFAFA),
    onBackground = Color(0xFF212121),
    surface = Color.White,
    onSurface = Color(0xFF212121),
    surfaceVariant = Color(0xFFEEEEEE),
    onSurfaceVariant = Color(0xFF424242),
    outline = AgentColors.Outline
)

// Dark color scheme (primary theme)
private val DarkColorScheme = darkColorScheme(
    primary = AgentColors.PrimaryLight,
    onPrimary = AgentColors.PrimaryDark,
    primaryContainer = AgentColors.Primary,
    onPrimaryContainer = Color.White,
    secondary = AgentColors.Accent,
    onSecondary = Color.Black,
    secondaryContainer = AgentColors.AccentDark,
    onSecondaryContainer = AgentColors.AccentLight,
    tertiary = AgentColors.Info,
    onTertiary = AgentColors.PrimaryDark,
    error = AgentColors.Error,
    onError = Color.White,
    errorContainer = Color(0xFFC62828),
    onErrorContainer = Color(0xFFFFCDD2),
    background = AgentColors.Background,
    onBackground = AgentColors.OnBackground,
    surface = AgentColors.Surface,
    onSurface = AgentColors.OnSurface,
    surfaceVariant = AgentColors.SurfaceVariant,
    onSurfaceVariant = AgentColors.TextSecondary,
    outline = AgentColors.Outline,
    outlineVariant = AgentColors.OutlineVariant
)

@Composable
fun OpenMDMAgentTheme(
    darkTheme: Boolean = true, // Dark first: kiosk screens are often in dim places
    dynamicColor: Boolean = false, // Disable dynamic color to maintain brand identity
    content: @Composable () -> Unit
) {
    // Always use the agent palette, never dynamic color
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
