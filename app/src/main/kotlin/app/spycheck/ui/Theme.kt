package app.spycheck.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.spycheck.core.Level

private val light = lightColorScheme(
    primary = Color(0xFF12573F), onPrimary = Color.White, primaryContainer = Color(0xFFCFE6DA), onPrimaryContainer = Color(0xFF0B2E21),
    secondary = Color(0xFF51615A), onSecondary = Color.White, secondaryContainer = Color(0xFFDDE6DF), onSecondaryContainer = Color(0xFF14211B),
    background = Color(0xFFF6F7F4), onBackground = Color(0xFF14211B), surface = Color(0xFFF6F7F4), onSurface = Color(0xFF14211B),
    surfaceVariant = Color(0xFFE6EAE4), onSurfaceVariant = Color(0xFF51615A), outline = Color(0xFF84938B), outlineVariant = Color(0xFFD5DBD4),
    surfaceContainer = Color(0xFFECEFEA), surfaceContainerLow = Color(0xFFF1F3EF), surfaceContainerHigh = Color(0xFFE6EAE4),
    error = Color(0xFFB3261E), onError = Color.White,
)
private val dark = darkColorScheme(
    primary = Color(0xFF7FD1AD), onPrimary = Color(0xFF0B2018), primaryContainer = Color(0xFF1E4838), onPrimaryContainer = Color(0xFFCFE6DA),
    secondary = Color(0xFF9FB0A7), onSecondary = Color(0xFF14211B), secondaryContainer = Color(0xFF2B3832), onSecondaryContainer = Color(0xFFDDE6DF),
    background = Color(0xFF0F1512), onBackground = Color(0xFFE6ECE7), surface = Color(0xFF0F1512), onSurface = Color(0xFFE6ECE7),
    surfaceVariant = Color(0xFF2B3832), onSurfaceVariant = Color(0xFF9FB0A7), outline = Color(0xFF6E7F76), outlineVariant = Color(0xFF2B3832),
    surfaceContainer = Color(0xFF18201C), surfaceContainerLow = Color(0xFF141B17), surfaceContainerHigh = Color(0xFF212B26),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
)

private val type = Typography().run {
    copy(
        headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    )
}

@Composable
fun SpyCheckTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, typography = type, content = content)

/** Red, amber and green mean the same thing everywhere, and always come with words. */
@Composable
fun Level.color(): Color = if (isSystemInDarkTheme()) when (this) {
    Level.OK -> Color(0xFF7FD1AD)
    Level.REVIEW -> Color(0xFFF2BE5C)
    Level.DANGER -> Color(0xFFFF8A80)
} else when (this) {
    Level.OK -> Color(0xFF12573F)
    Level.REVIEW -> Color(0xFF8A5300)
    Level.DANGER -> Color(0xFFB3261E)
}
