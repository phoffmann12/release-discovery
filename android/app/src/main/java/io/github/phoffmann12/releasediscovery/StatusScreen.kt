package io.github.phoffmann12.releasediscovery

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Switch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (s == null) {
            Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (vm.statusBusy) CircularProgressIndicator() else Text("Kein Status – ist der Service erreichbar?")
            }
        } else {
            if (s.spotifyReauthNeeded) Problem("Spotify-Anmeldung abgelaufen", "Im Container `python main.py auth` ausführen und neu starten. Bis dahin läuft der Service mit dem zuletzt bekannten Geschmack.")
            if (s.lastError.isNotEmpty()) Problem("Letzter Scan fehlgeschlagen", s.lastError)
            if (s.concertLastError.isNotEmpty()) Problem("Konzert-Scan fehlgeschlagen", s.concertLastError)

            Section("Service") {
                Text(
                    if (s.running) "Scan läuft" else "Wartet auf den nächsten Scan",
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    color = if (s.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
                if (s.running && s.lastLog.isNotEmpty()) Text(
                    s.lastLog.substringAfter("] "), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Fact("Letzter Scan", relativeTime(s.lastCycle))
                if (!s.running) Fact("Nächster Scan", relativeTime(s.nextScan))
                Fact("Geschmack aufgebaut", relativeTime(s.tasteRefreshed))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { vm.scan(false) }, Modifier.weight(1f)) { Text("Jetzt scannen") }
                    OutlinedButton(onClick = { vm.scan(true) }, Modifier.weight(1f)) { Text("Neu aufbauen") }
                }
            }
            Section("Wonach gesucht wird") {
                Fact("Deine Bands", "${s.counts["taste"] ?: 0}")
                Fact("Ähnliche Bands", "${s.counts["similar"] ?: 0}")
                Fact("davon ohne Tags (nur Releases)", "${s.counts["untagged"] ?: 0}")
                Fact("Vom Genre-Filter aussortiert", if (s.genreFilter) "${s.counts["dropped"] ?: 0}" else "Filter aus")
                Fact("Releases", if (s.releasesEnabled) "${s.counts["releases"] ?: 0} gefunden" else "aus")
                Fact("Konzerte", if (s.concertCities.isEmpty()) "aus" else "${s.counts["concerts"] ?: 0} gefunden")
                if (s.concertCities.isNotEmpty()) Fact("Städte", s.concertCities.joinToString(", "))
            }
        }
        PushSection(vm)
        Section("Verbindung") {
            Fact("Server", vm.serverUrl)
            TextButton(onClick = { vm.disconnect() }) { Text("Verbindung trennen") }
        }
        if (vm.logLines.isNotEmpty()) Section("Protokoll") {
            TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Ausblenden" else "Letzte ${vm.logLines.size} Zeilen anzeigen") }
            if (showLog) Text(
                vm.logLines.asReversed().joinToString("\n") { it.replaceFirst(Regex("""^\[\d{4}-\d\d-\d\dT(\d\d:\d\d:\d\d)[^]]*] """), "$1  ") },
                Modifier.horizontalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false,
            )
        }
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Neue Funde melden", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Die App fragt etwa alle 15 Minuten nach, solange der Server erreichbar ist. Unterwegs ohne VPN kommt alles gesammelt, sobald du wieder im Heimnetz bist.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(vm.pushEnabled, { on ->
                if (on && !Push.permitted(context) && Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                else vm.setPush(on)
            })
        }
        if (vm.pushEnabled) TextButton(onClick = { vm.pollNow() }) { Text("Jetzt prüfen") }
    }
}

@Composable
private fun Problem(title: String, detail: String) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}
