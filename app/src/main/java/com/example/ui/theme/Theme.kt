package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val OfficeCamDarkColorScheme = darkColorScheme(
    primary = SignalEmerald,
    onPrimary = SignalEmeraldDark,
    primaryContainer = SignalEmeraldContainer,
    onPrimaryContainer = SignalEmeraldOnContainer,
    secondary = TelemetryCyan,
    onSecondary = TelemetryCyanDark,
    secondaryContainer = TelemetryCyanContainer,
    onSecondaryContainer = TelemetryCyanOnContainer,
    tertiary = StandbyAmber,
    onTertiary = StandbyAmberContainer,
    tertiaryContainer = StandbyAmberContainer,
    onTertiaryContainer = StandbyAmberOnContainer,
    error = LiveCrimson,
    onError = LiveCrimsonDark,
    errorContainer = LiveCrimsonContainer,
    onErrorContainer = LiveCrimsonOnContainer,
    background = VoidObsidian,
    onBackground = InkPrimary,
    surface = PanelSlate,
    onSurface = InkPrimary,
    surfaceVariant = ElevatedSlate,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = VoidObsidian,
    surfaceContainerLow = PanelSlate,
    surfaceContainer = CardSlate,
    surfaceContainerHigh = ElevatedSlate,
    surfaceContainerHighest = HighestSlate,
    outline = GridOutline,
    outlineVariant = GridOutlineSubtle,
)

private val OfficeCamShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun OfficeCamTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = OfficeCamDarkColorScheme,
        typography = OfficeCamTypography,
        shapes = OfficeCamShapes,
        content = content,
    )
}
