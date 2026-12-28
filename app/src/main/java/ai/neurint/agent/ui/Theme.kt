package ai.neurint.agent.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import ai.neurint.agent.R
import ai.neurint.agent.data.Look

private val nunito = FontFamily(Font(R.font.nunito_regular), Font(R.font.nunito_medium, FontWeight.Medium), Font(R.font.nunito_semibold, FontWeight.SemiBold), Font(R.font.nunito_bold, FontWeight.Bold))

private val type = Typography().run {
  fun TextStyle.own() = copy(fontFamily = nunito)
  Typography(displayLarge.own(), displayMedium.own(), displaySmall.own(), headlineLarge.own(), headlineMedium.own(), headlineSmall.own(), titleLarge.own(), titleMedium.own(), titleSmall.own(),
    bodyLarge.own(), bodyMedium.own(), bodySmall.own(), labelLarge.own(), labelMedium.own(), labelSmall.own())
}

// Quiet surfaces; colour is only for state and for what can be tapped.
private val light = lightColorScheme(
  primary = Color(0xFF3557A6), onPrimary = Color.White, primaryContainer = Color(0xFFDDE5FA), onPrimaryContainer = Color(0xFF14295C),
  secondary = Color(0xFF565E71), onSecondary = Color.White, secondaryContainer = Color(0xFFDDE3F2), onSecondaryContainer = Color(0xFF1B2233),
  background = Color(0xFFFBFBFD), onBackground = Color(0xFF1B1C1F), surface = Color(0xFFFBFBFD), onSurface = Color(0xFF1B1C1F),
  surfaceVariant = Color(0xFFE4E6EC), onSurfaceVariant = Color(0xFF545862), outline = Color(0xFF7C808B), outlineVariant = Color(0xFFD3D6DE),
  surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F7FA), surfaceContainer = Color(0xFFF1F2F6), surfaceContainerHigh = Color(0xFFEBECF2), surfaceContainerHighest = Color(0xFFE4E6EC),
  error = Color(0xFFB3261E), onError = Color.White,
)
private val dark = darkColorScheme(
  primary = Color(0xFFAFC4FA), onPrimary = Color(0xFF16295A), primaryContainer = Color(0xFF2F4375), onPrimaryContainer = Color(0xFFDDE5FA),
  secondary = Color(0xFFBEC5D8), onSecondary = Color(0xFF283041), secondaryContainer = Color(0xFF3B4458), onSecondaryContainer = Color(0xFFDDE3F2),
  background = Color(0xFF121316), onBackground = Color(0xFFE4E4E8), surface = Color(0xFF121316), onSurface = Color(0xFFE4E4E8),
  surfaceVariant = Color(0xFF41444D), onSurfaceVariant = Color(0xFFB9BCC6), outline = Color(0xFF8A8E99), outlineVariant = Color(0xFF3A3D45),
  surfaceContainerLowest = Color(0xFF0D0E10), surfaceContainerLow = Color(0xFF191A1E), surfaceContainer = Color(0xFF1D1F23), surfaceContainerHigh = Color(0xFF26282D), surfaceContainerHighest = Color(0xFF303338),
  error = Color(0xFFF2B8B5), onError = Color(0xFF601410),
)

val Done = Color(0xFF34A853)

/** Data leaves the phone. Used for nothing else. */
val Leaves @Composable get() = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFFF5B971) else Color(0xFF9A5200)

@Composable
fun AppTheme(look: Look, content: @Composable () -> Unit) {
  val isDark = when (look) { Look.SYSTEM -> isSystemInDarkTheme(); Look.LIGHT -> false; Look.DARK -> true }
  MaterialTheme(colorScheme = if (isDark) dark else light, typography = type, content = content)
}
