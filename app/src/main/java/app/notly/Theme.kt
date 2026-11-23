package app.notly

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Hoarding Wall: flat signboard paint on poster paper, ink for the shell, magenta for the brand. */
object Paint {
    val Ink = Color(0xFF14101C)
    val InkRaised = Color(0xFF221B2C)
    val Paper = Color(0xFFF6F1EA)
    val Magenta = Color(0xFFC2185B)
    val MagentaLight = Color(0xFFFF8FB8)
    val Turmeric = Color(0xFFF2A007)

    /** One flat paint per top-level category, each with an ink that passes 4.5:1 on it. */
    private val categories = mapOf(
        "tech" to (Color(0xFF00695C) to Color.White),
        "ent" to (Color(0xFFAD1457) to Color.White),
        "learn" to (Color(0xFF283593) to Color.White),
        "food" to (Turmeric to Ink),
        "money" to (Color(0xFF2E7D32) to Color.White),
        "news" to (Color(0xFF37474F) to Color.White),
        "health" to (Color(0xFFC62828) to Color.White),
        "science" to (Color(0xFF6A1B9A) to Color.White),
        "sports" to (Color(0xFFEF6C00) to Ink),
        "travel" to (Color(0xFF0277BD) to Color.White),
        "shop" to (Color(0xFFBF360C) to Color.White),
        "personal" to (Color(0xFF5D4037) to Color.White),
    )

    /** (paint, ink) for a top-level category id; unsorted and unknown items are painted ink. */
    fun of(topId: String?): Pair<Color, Color> = categories[topId] ?: (Ink to Paper)
}

val Yatra = FontFamily(Font(R.font.yatra_one))

private val base = Typography()
private val NotlyType = base.copy(
    displayLarge = base.displayLarge.copy(fontFamily = Yatra),
    displayMedium = base.displayMedium.copy(fontFamily = Yatra),
    displaySmall = base.displaySmall.copy(fontFamily = Yatra, fontSize = 34.sp, lineHeight = 40.sp),
    headlineMedium = base.headlineMedium.copy(fontFamily = Yatra),
    titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Bold),
)

private val Light = lightColorScheme(
    primary = Paint.Magenta, onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9E3), onPrimaryContainer = Color(0xFF3E001D),
    secondary = Paint.Ink, onSecondary = Paint.Paper,
    secondaryContainer = Paint.Ink, onSecondaryContainer = Paint.Paper,
    tertiary = Color(0xFF8A5A00), onTertiary = Color.White,
    tertiaryContainer = Paint.Turmeric, onTertiaryContainer = Paint.Ink,
    background = Paint.Paper, onBackground = Paint.Ink,
    surface = Paint.Paper, onSurface = Paint.Ink,
    surfaceVariant = Color(0xFFEAE2D8), onSurfaceVariant = Color(0xFF4F4656),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFBF8F3),
    surfaceContainer = Color(0xFFF0EAE1), surfaceContainerHigh = Color(0xFFEAE3D9), surfaceContainerHighest = Color(0xFFE4DCD1),
    outline = Paint.Ink, outlineVariant = Color(0xFFCFC5BA),
    inverseSurface = Paint.Ink, inverseOnSurface = Paint.Paper, inversePrimary = Paint.MagentaLight,
)

private val Dark = darkColorScheme(
    primary = Paint.MagentaLight, onPrimary = Color(0xFF5E1133),
    primaryContainer = Color(0xFF8E0F45), onPrimaryContainer = Color(0xFFFFD9E3),
    secondary = Paint.Paper, onSecondary = Paint.Ink,
    secondaryContainer = Paint.Paper, onSecondaryContainer = Paint.Ink,
    tertiary = Paint.Turmeric, onTertiary = Paint.Ink,
    tertiaryContainer = Paint.Turmeric, onTertiaryContainer = Paint.Ink,
    background = Paint.Ink, onBackground = Paint.Paper,
    surface = Paint.Ink, onSurface = Paint.Paper,
    surfaceVariant = Color(0xFF2E2638), onSurfaceVariant = Color(0xFFD3C8DA),
    surfaceContainerLowest = Color(0xFF0E0B14), surfaceContainerLow = Color(0xFF1B1524),
    surfaceContainer = Paint.InkRaised, surfaceContainerHigh = Color(0xFF2B2336), surfaceContainerHighest = Color(0xFF352C41),
    outline = Color(0xFFBDB2C6), outlineVariant = Color(0xFF4A4054),
    inverseSurface = Paint.Paper, inverseOnSurface = Paint.Ink, inversePrimary = Paint.Magenta,
)

@Composable
fun NotlyTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, typography = NotlyType, content = content)
