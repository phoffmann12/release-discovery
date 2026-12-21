package io.github.phoffmann12.releasediscovery

import android.os.Build
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

// ------------------------------------------------------------------ theme

private val Dark = darkColorScheme(
    primary = Color(0xFFE5484D), onPrimary = Color.White,
    primaryContainer = Color(0xFF5C1A1D), onPrimaryContainer = Color(0xFFFFDAD9),
    secondary = Color(0xFFC9B58A), onSecondary = Color(0xFF2B2410),
    secondaryContainer = Color(0xFF3A3322), onSecondaryContainer = Color(0xFFEADFC2),
    tertiary = Color(0xFF7FC8A9), onTertiary = Color(0xFF0E3324),
    tertiaryContainer = Color(0xFF1F3D31), onTertiaryContainer = Color(0xFFBDEBD5),
    background = Color(0xFF121214), onBackground = Color(0xFFE7E5E4),
    surface = Color(0xFF121214), onSurface = Color(0xFFE7E5E4),
    surfaceVariant = Color(0xFF2A2A2F), onSurfaceVariant = Color(0xFFB4B2B0),
    surfaceDim = Color(0xFF121214), surfaceBright = Color(0xFF38383E),
    surfaceContainerLowest = Color(0xFF0D0D0F), surfaceContainerLow = Color(0xFF17171A),
    surfaceContainer = Color(0xFF1B1B1F), surfaceContainerHigh = Color(0xFF232328),
    surfaceContainerHighest = Color(0xFF2C2C32),
    outline = Color(0xFF6E6C6A), outlineVariant = Color(0xFF3A3A40),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF4A1512), onErrorContainer = Color(0xFFFFDAD6),
)

private val Light = lightColorScheme(
    primary = Color(0xFFB3261E), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD6), onPrimaryContainer = Color(0xFF410002),
    secondary = Color(0xFF6B5D3A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFF1E3BF), onSecondaryContainer = Color(0xFF231B04),
    tertiary = Color(0xFF2E6B52), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCDEEDD), onTertiaryContainer = Color(0xFF07271A),
    background = Color(0xFFFAF8F7), onBackground = Color(0xFF1C1B1A),
    surface = Color(0xFFFAF8F7), onSurface = Color(0xFF1C1B1A),
    surfaceVariant = Color(0xFFE7E2DF), onSurfaceVariant = Color(0xFF4E4A47),
    surfaceDim = Color(0xFFDCD9D7), surfaceBright = Color(0xFFFAF8F7),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF5F2F0),
    surfaceContainer = Color(0xFFF0EDEB), surfaceContainerHigh = Color(0xFFEAE7E5),
    surfaceContainerHighest = Color(0xFFE4E1DF),
    outline = Color(0xFF807A76), outlineVariant = Color(0xFFD1CBC7),
)

private val Base = Typography()
private val AppTypography = Typography(
    headlineMedium = Base.headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineSmall = Base.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.25).sp),
    titleLarge = Base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = Base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    titleSmall = Base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
    // Used as the overline above titles and for section headers in lists.
    labelSmall = Base.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** [dynamic]: take the colours from the wallpaper (Android 12+) instead of the app's own. */
@Composable
fun AppTheme(dynamic: Boolean = false, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            LocalContext.current.let { if (dark) dynamicDarkColorScheme(it) else dynamicLightColorScheme(it) }
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, typography = AppTypography, shapes = AppShapes, content = content)
}

// ------------------------------------------------------------- components

/** A titled group of controls or facts. */
@Composable
fun Section(title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (icon != null) Icon(icon, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

/** A small coloured label. */
@Composable
fun Tag(text: String, container: Color, content: Color, modifier: Modifier = Modifier) {
    Surface(modifier, color = container, contentColor = content, shape = MaterialTheme.shapes.extraSmall) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
    }
}

/** A filter chip that shows a check mark while it is on. */
@Composable
fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected, onClick = onClick, label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null, Modifier.size(FilterChipDefaults.IconSize)) }
        } else null,
    )
}

/** What a list shows instead of nothing. */
@Composable
fun EmptyState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, contentDescription = null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Pulsing placeholders in the shape of list cards, shown while the first page loads. */
@Composable
fun SkeletonCards(count: Int = 5, height: Int = 96) {
    val pulse by rememberInfiniteTransition(label = "skeleton").animateFloat(
        0.35f, 0.9f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "alpha",
    )
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        repeat(count) {
            Box(
                Modifier.fillMaxWidth().height(height.dp).alpha(pulse)
                    .clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainer),
            )
        }
    }
}

// ------------------------------------------------------------------ dates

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

/** Shown instead of an empty list while the service is still on its very first cycle. */
@Composable
fun FirstBuild(vm: AppViewModel) {
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            vm.loadStatus(quiet = true)
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyState(
            Icons.Default.Refresh, "Der Service baut deinen Geschmack auf",
            "Beim ersten Mal prüft er jeden Künstler aus Spotify bei MusicBrainz. Das kann bis zu ein paar Stunden dauern; " +
                "bis dahin gibt es keine Funde und keine Künstlerliste.",
        )
        vm.status?.lastLog?.substringAfter("] ")?.takeIf { it.isNotBlank() }?.let {
            Text(it, Modifier.padding(horizontal = 32.dp), style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.primary)
        }
    }
}
