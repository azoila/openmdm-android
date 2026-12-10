package com.openmdm.agent.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Agent color palette: dark indigo with an orange accent.
 *
 * Apps embedding the agent can supply their own theme instead.
 */
object AgentColors {
    // Primary colors - Indigo
    val Primary = Color(0xFF303F9F)          // Indigo 700 - Main brand color
    val PrimaryDark = Color(0xFF1A237E)      // Indigo 900 - Darker variant
    val PrimaryLight = Color(0xFF5C6BC0)     // Indigo 400 - Lighter accents
    val PrimaryVariant = Color(0xFF3F51B5)   // Indigo 500 - Alternative

    // Accent colors - Orange
    val Accent = Color(0xFFFF9800)           // Orange 500 - CTAs, Progress
    val AccentLight = Color(0xFFFFCC80)      // Orange 200 - Badges, highlights
    val AccentDark = Color(0xFFE65100)       // Orange 900 - Pressed states

    // Semantic colors
    val Success = Color(0xFF4CAF50)          // Green 500
    val Error = Color(0xFFE53935)            // Red 600
    val Warning = Color(0xFFFFC107)          // Amber 500
    val Info = Color(0xFF64B5F6)             // Blue 300

    // Background colors (dark theme)
    val Background = Color(0xFF0F1642)       // Deep indigo
    val BackgroundLight = Color(0xFF1A237E)  // Card backgrounds
    val Surface = Color(0xFF1E2666)          // Surface elements
    val SurfaceVariant = Color(0xFF283593)   // Elevated surfaces

    // Text colors
    val OnPrimary = Color.White
    val OnBackground = Color.White
    val OnSurface = Color.White
    val TextSecondary = Color(0xB3FFFFFF)    // White 70%
    val TextTertiary = Color(0x80FFFFFF)     // White 50%
    val TextDisabled = Color(0x4DFFFFFF)     // White 30%

    // Outline and dividers
    val Outline = Color(0xFF5C6BC0)          // Indigo 400
    val OutlineVariant = Color(0x33FFFFFF)   // White 20%

    // Status indicator colors
    val StatusOnline = Color(0xFF4CAF50)     // Green
    val StatusOffline = Color(0xFF9E9E9E)    // Gray
    val StatusPending = Color(0xFFFFC107)    // Amber
    val StatusError = Color(0xFFE53935)      // Red

    // Download/Install progress colors
    val ProgressBackground = Color(0x33FFFFFF)
    val ProgressForeground = Accent
}
