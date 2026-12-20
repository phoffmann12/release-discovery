package io.github.phoffmann12.releasediscovery

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

private val Red = Color(0xFFE5484D)

private val Dark = darkColorScheme(
    primary = Red, onPrimary = Color.White,
    primaryContainer = Color(0xFF5C1A1D), onPrimaryContainer = Color(0xFFFFDAD9),
    secondary = Color(0xFFC9B58A), onSecondary = Color(0xFF2B2410),
    secondaryContainer = Color(0xFF3A3322), onSecondaryContainer = Color(0xFFEADFC2),
    tertiary = Color(0xFF7FC8A9),
    background = Color(0xFF121214), onBackground = Color(0xFFE7E5E4),
    surface = Color(0xFF121214), onSurface = Color(0xFFE7E5E4),
    surfaceVariant = Color(0xFF2A2A2F), onSurfaceVariant = Color(0xFFB4B2B0),
    surfaceContainer = Color(0xFF1B1B1F), surfaceContainerHigh = Color(0xFF232328),
    surfaceContainerHighest = Color(0xFF2C2C32), surfaceContainerLow = Color(0xFF17171A),
    outline = Color(0xFF6E6C6A), outlineVariant = Color(0xFF3A3A40),
    error = Color(0xFFFFB4AB),
)

private val Light = lightColorScheme(
    primary = Color(0xFFB3261E), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD6), onPrimaryContainer = Color(0xFF410002),
    secondary = Color(0xFF6B5D3A), secondaryContainer = Color(0xFFF1E3BF), onSecondaryContainer = Color(0xFF231B04),
    tertiary = Color(0xFF2E6B52),
    background = Color(0xFFFAF8F7), surface = Color(0xFFFAF8F7),
    surfaceContainer = Color(0xFFF0EDEB), surfaceContainerHigh = Color(0xFFEAE7E5),
    surfaceContainerLow = Color(0xFFF5F2F0),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

/** A titled group of controls or facts. */
@Composable
fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
fun Badge(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(6.dp)) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private val DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy")

/** "2026-12-25" -> "25.12.2026"; anything else is shown as it came. */
fun germanDate(iso: String): String =
    try { LocalDate.parse(iso).format(DAY) } catch (e: Exception) { iso }

/** An ISO timestamp as "vor 5 Min." / "in 3 Std."; empty in, dash out. */
fun relativeTime(iso: String, now: OffsetDateTime = OffsetDateTime.now()): String {
    val t = try { OffsetDateTime.parse(iso) } catch (e: Exception) { return "–" }
    val minutes = Duration.between(t, now).toMinutes()
    val ago = minutes >= 0
    val m = kotlin.math.abs(minutes)
    val span = when {
        m < 1 -> return if (ago) "gerade eben" else "gleich"
        m < 60 -> "$m Min."
        m < 48 * 60 -> "${m / 60} Std."
        else -> "${m / 1440} Tagen"
    }
    return if (ago) "vor $span" else "in $span"
}
