package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val PhoenixDarkColorScheme = darkColorScheme(
    primary = PhoenixEmber,
    onPrimary = Color(0xFF1A0700),
    primaryContainer = PhoenixEmberContainer,
    onPrimaryContainer = PhoenixOnEmberContainer,
    secondary = SolarGold,
    onSecondary = Color(0xFF1E1300),
    secondaryContainer = SolarGoldContainer,
    onSecondaryContainer = SolarOnGoldContainer,
    tertiary = SecureJade,
    onTertiary = Color(0xFF002116),
    tertiaryContainer = SecureJadeContainer,
    onTertiaryContainer = SecureOnJadeContainer,
    background = ObsidianBackground,
    onBackground = IceWhite,
    surface = ObsidianSurface,
    onSurface = IceWhite,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = SlateMuted,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceVariant,
    surfaceContainerHigh = ObsidianSurfaceElevated,
    surfaceContainerHighest = Color(0xFF283145),
    outline = ObsidianOutline,
    outlineVariant = Color(0xFF202839),
    error = CrimsonAlert,
    onError = Color.White,
    errorContainer = CrimsonContainer,
    onErrorContainer = CrimsonOnContainer,
)

private val PhoenixLightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = Color.White,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = Color.White,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = Color(0xFF2B1700),
    tertiary = LightTertiary,
    onTertiary = Color.White,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = Color(0xFF002819),
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLow = LightSurface,
    surfaceContainer = Color(0xFFF3EFEA),
    surfaceContainerHigh = Color(0xFFEBE5DD),
    outline = LightOutline,
    error = Color(0xFFD32F2F),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

val PhoenixShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun PhoenixTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) PhoenixDarkColorScheme else PhoenixLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = PhoenixTypography,
        shapes = PhoenixShapes,
        content = content,
    )
}
