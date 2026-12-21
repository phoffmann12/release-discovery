package io.github.phoffmann12.releasediscovery

import android.net.Uri
import android.content.Intent
import android.content.ActivityNotFoundException
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
fun StatusScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) {
        vm.loadStatus()
        while (true) {          // cancelled when the tab is left
            delay(5_000)
            vm.loadStatus(quiet = true)
        }
    }
    var showLog by rememberSaveable { mutableStateOf(false) }
    val s = vm.status
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (s == null) {
            if (vm.statusBusy) SkeletonCards(count = 2, height = 160)
            else EmptyState(Icons.Outlined.Info, "Kein Status", "Ist der Service erreichbar? Oben rechts neu laden.")
        } else {
            if (s.spotifyReauthNeeded) Problem("Spotify-Anmeldung abgelaufen", "Im Container `python main.py auth` ausführen und neu starten. Bis dahin läuft der Service mit dem zuletzt bekannten Geschmack.")
            if (s.lastError.isNotEmpty()) Problem("Letzter Scan fehlgeschlagen", s.lastError)
            if (s.concertLastError.isNotEmpty()) Problem("Konzert-Scan fehlgeschlagen", s.concertLastError)
            if (s.spotifyError.isNotEmpty()) Problem("Spotify-Abgleich fehlgeschlagen", s.spotifyError)

            ServiceCard(s, vm)

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat("${s.counts["taste"] ?: 0}", "Deine Bands", Modifier.weight(1f))
                Stat("${s.counts["similar"] ?: 0}", "Ähnliche Bands", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat(if (s.releasesEnabled) "${s.counts["releases"] ?: 0}" else "aus", "Releases gefunden", Modifier.weight(1f))
                Stat(if (s.concertCities.isEmpty()) "aus" else "${s.counts["concerts"] ?: 0}", "Konzerte gefunden", Modifier.weight(1f))
            }
            Section("Wonach gesucht wird") {
                Fact("Lieblingsbands (Spotify-Top-Künstler)", "${s.counts["favorites"] ?: 0}")
                Fact("Ohne Tags (nur Releases)", "${s.counts["untagged"] ?: 0}")
                Fact("Vom Genre-Filter aussortiert", if (s.genreFilter) "${s.counts["dropped"] ?: 0}" else "Filter aus")
                if (s.concertCities.isNotEmpty()) Fact("Städte", s.concertCities.joinToString(", "))
            }
            s.playlist?.takeIf { it.enabled }?.let { PlaylistSection(it) }
        }
        PushSection(vm)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Section("Darstellung") {
            SwitchLine(
                "Farben vom Hintergrundbild", "Aus: die eigenen Farben der App.",
                vm.dynamicColor, vm::chooseDynamicColor,
            )
        }
        Section("Verbindung") {
            Fact("Server", vm.serverUrl)
            OutlinedButton(
                onClick = { vm.disconnect() },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Verbindung trennen") }
        }
        if (vm.logLines.isNotEmpty()) Section("Protokoll") {
            TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Ausblenden" else "Letzte ${vm.logLines.size} Zeilen anzeigen") }
            AnimatedVisibility(showLog) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.small) {
                    Text(
                        vm.logLines.asReversed().joinToString("\n") { it.replaceFirst(Regex("""^\[\d{4}-\d\d-\d\dT(\d\d:\d\d:\d\d)[^]]*] """), "$1  ") },
                        Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false,
                    )
                }
            }
        }
    }
}

/** What the service is doing right now, and the two ways to make it do something. */
@Composable
private fun ServiceCard(s: Status, vm: AppViewModel) {
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(if (s.running) colors.primaryContainer else colors.surfaceContainer, label = "service")
    val content = if (s.running) colors.onPrimaryContainer else colors.onSurface
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = container, contentColor = content)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("SERVICE", style = MaterialTheme.typography.labelSmall, color = content.copy(alpha = 0.7f))
            Text(if (s.running) "Scan läuft" else "Wartet auf den nächsten Scan", style = MaterialTheme.typography.headlineSmall)
            if (s.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (s.lastLog.isNotEmpty()) Text(s.lastLog.substringAfter("] "), style = MaterialTheme.typography.bodySmall)
            }
            Fact("Letzter Scan", relativeTime(s.lastCycle))
            if (!s.running) Fact("Nächster Scan", relativeTime(s.nextScan))
            Fact("Geschmack aufgebaut", relativeTime(s.tasteRefreshed))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { vm.scan(false) }, Modifier.weight(1f)) { Text("Jetzt scannen") }
                FilledTonalButton(onClick = { vm.scan(true) }, Modifier.weight(1f)) { Text("Neu aufbauen") }
            }
        }
    }
}

/** One big number with what it counts. */
@Composable
private fun Stat(value: String, label: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = MaterialTheme.typography.headlineMedium)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SwitchLine(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}

@Composable
private fun PushSection(vm: AppViewModel) {
    val context = LocalContext.current
    // Asked only when the switch is turned on, so the system dialog has a visible reason.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.setPush(true) else vm.message = "Ohne die Erlaubnis kann die App nichts melden."
    }
    Section("Benachrichtigungen") {
        SwitchLine(
            "Neue Funde melden",
            "Die App fragt etwa alle 15 Minuten nach, solange der Server erreichbar ist. Unterwegs ohne VPN kommt alles gesammelt, sobald du wieder im Heimnetz bist.",
            vm.pushEnabled,
        ) { on ->
            if (on && !Push.permitted(context) && Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else vm.setPush(on)
        }
        if (vm.pushEnabled) FilledTonalButton(onClick = { vm.pollNow() }) { Text("Jetzt prüfen") }
    }
}

@Composable
private fun PlaylistSection(p: Playlist) {
    val context = LocalContext.current
    Section("Entdeckungs-Playlist") {
        when {
            p.needsAuth -> Text(
                "Spotify muss die Playlist einmal erlauben: in Portainer beim Container auf „Console“, " +
                    "`python main.py auth` ausführen und dem Link folgen. Alles andere läuft bis dahin normal weiter.",
                style = MaterialTheme.typography.bodyMedium,
            )
            p.url.isBlank() -> Text(
                "Entsteht, sobald eine ähnliche Band in den nächsten 3 Monaten bei dir spielt.",
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> {
                Fact("Inhalt", "${p.tracks} Songs von ${p.artists} Bands")
                FilledTonalButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.url)))
                    } catch (e: ActivityNotFoundException) {
                        // no browser and no Spotify — nothing to open it with
                    }
                }) { Text("In Spotify öffnen") }
            }
        }
    }
}

@Composable
private fun Problem(title: String, detail: String) {
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.Warning, contentDescription = null, Modifier.size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
