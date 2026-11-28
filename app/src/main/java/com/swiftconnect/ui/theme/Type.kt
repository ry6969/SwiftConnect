package com.swiftconnect.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.swiftconnect.R

val SpaceGroteskFamily = FontFamily(
    Font(R.font.space_grotesk_light, FontWeight.Light),
    Font(R.font.space_grotesk_regular, FontWeight.Normal),
    Font(R.font.space_grotesk_medium, FontWeight.Medium),
    Font(R.font.space_grotesk_semibold, FontWeight.SemiBold),
    Font(R.font.space_grotesk_bold, FontWeight.Bold),
)

private val defaultTypography = Typography()

val Typography = Typography(
    displayLarge = defaultTypography.displayLarge.copy(fontFamily = SpaceGroteskFamily),
    displayMedium = defaultTypography.displayMedium.copy(fontFamily = SpaceGroteskFamily),
    displaySmall = defaultTypography.displaySmall.copy(fontFamily = SpaceGroteskFamily),
    headlineLarge = defaultTypography.headlineLarge.copy(fontFamily = SpaceGroteskFamily),
    headlineMedium = defaultTypography.headlineMedium.copy(fontFamily = SpaceGroteskFamily),
    headlineSmall = defaultTypography.headlineSmall.copy(fontFamily = SpaceGroteskFamily),
    titleLarge = defaultTypography.titleLarge.copy(fontFamily = SpaceGroteskFamily),
    titleMedium = defaultTypography.titleMedium.copy(fontFamily = SpaceGroteskFamily),
    titleSmall = defaultTypography.titleSmall.copy(fontFamily = SpaceGroteskFamily),
    bodyLarge = defaultTypography.bodyLarge.copy(fontFamily = SpaceGroteskFamily),
    bodyMedium = defaultTypography.bodyMedium.copy(fontFamily = SpaceGroteskFamily),
    bodySmall = defaultTypography.bodySmall.copy(fontFamily = SpaceGroteskFamily),
    labelLarge = defaultTypography.labelLarge.copy(fontFamily = SpaceGroteskFamily),
    labelMedium = defaultTypography.labelMedium.copy(fontFamily = SpaceGroteskFamily),
    labelSmall = defaultTypography.labelSmall.copy(fontFamily = SpaceGroteskFamily),
)
