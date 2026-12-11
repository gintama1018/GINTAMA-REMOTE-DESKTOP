package com.sonujangir.bridge.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

object BridgeColors {
    val SurfaceWarm = Color(0xFFFAF5EE)
    val CardWhite = Color(0xFFFFFFFF)
    val ContainerLow = Color(0xFFF6F0E8)
    val Container = Color(0xFFF2ECE4)
    val ContainerHigh = Color(0xFFECE6DC)
    val PrimaryTerracotta = Color(0xFFC2652A)
    val PrimaryFixed = Color(0xFFFBE8D8)
    val InkEspresso = Color(0xFF3A302A)
    val MutedWarm = Color(0xFF78706A)
    val OutlineWarm = Color(0xFFD6CEC4)

    val RiskHighBg = Color(0x1FBA1A1A)
    val RiskHighFg = Color(0xFFBA1A1A)
    val RiskMedBg = Color(0x22D97706)
    val RiskMedFg = Color(0xFFB45309)
    val RiskLowBg = Color(0x1E16A34A)
    val RiskLowFg = Color(0xFF15803D)

    val TerminalBg = Color(0xFF1E242B)
    val TerminalBorder = Color(0xFF333D47)
    val TerminalText = Color(0xFFA9B7C6)
    val TerminalAccent = Color(0xFF50FA7B)
}

val MonoFont = FontFamily.Monospace

private val LightWarmColors = lightColorScheme(
    primary = BridgeColors.PrimaryTerracotta,
    onPrimary = Color.White,
    primaryContainer = BridgeColors.PrimaryFixed,
    onPrimaryContainer = BridgeColors.InkEspresso,
    secondary = BridgeColors.MutedWarm,
    onSecondary = Color.White,
    secondaryContainer = BridgeColors.ContainerHigh,
    onSecondaryContainer = BridgeColors.InkEspresso,
    background = BridgeColors.SurfaceWarm,
    onBackground = BridgeColors.InkEspresso,
    surface = BridgeColors.SurfaceWarm,
    onSurface = BridgeColors.InkEspresso,
    surfaceVariant = BridgeColors.Container,
    onSurfaceVariant = BridgeColors.MutedWarm,
    outline = BridgeColors.OutlineWarm,
    error = BridgeColors.RiskHighFg,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

@Composable
fun BridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightWarmColors,
        content = content
    )
}
