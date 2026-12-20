package io.github.phoffmann12.releasediscovery

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** What a row on this screen stands for: an artist the service knows, or a bare override. */
private data class Entry(val name: String, val artist: Artist?, val override: String?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtistsScreen(vm: AppViewModel) {
    var query by rememberSaveable { mutableStateOf(vm.artistQuery) }
    var manualOnly by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    var adding by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.loadArtists() }
    LaunchedEffect(query) {
        if (query != vm.artistQuery) {
            delay(350)   // wait for a pause in typing
            vm.setArtistFilter(query = query)
        }
    }

    val overrideOf = vm.overrides.associate { it.name.lowercase() to it.mode }
    val rows = if (manualOnly) {
        vm.overrides.filter { it.name.contains(query.trim(), ignoreCase = true) }
            .map { o -> Entry(o.name, vm.artists.firstOrNull { it.name.equals(o.name, true) }, o.mode) }
    } else vm.artists.map { Entry(it.name, it, overrideOf[it.name.lowercase()] ?: it.override) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                placeholder = { Text("Künstler suchen") }, singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Default.Clear, contentDescription = "Suche leeren") }
                },
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                fun verdict(v: String) { manualOnly = false; vm.setArtistFilter(verdict = if (vm.artistVerdict == v) "" else v) }
                fun role(r: String) { manualOnly = false; vm.setArtistFilter(role = if (vm.artistRole == r) "" else r) }
                FilterChip(!manualOnly && vm.artistVerdict == "pass", { verdict("pass") }, { Text("Dabei") })
                FilterChip(!manualOnly && vm.artistVerdict == "drop", { verdict("drop") }, { Text("Aussortiert") })
                FilterChip(!manualOnly && vm.artistVerdict == "untagged", { verdict("untagged") }, { Text("Ohne Tags") })
                Spacer(Modifier.width(4.dp))
                FilterChip(!manualOnly && vm.artistRole == "taste", { role("taste") }, { Text("Meine") })
                FilterChip(!manualOnly && vm.artistRole == "similar", { role("similar") }, { Text("Ähnliche") })
                Spacer(Modifier.width(4.dp))
                FilterChip(manualOnly, { manualOnly = !manualOnly }, { Text("Manuell (${vm.overrides.size})") })
            }
            Text(
                if (manualOnly) "${rows.size} von Hand festgelegt" else "${vm.artistTotal} Künstler",
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                if (rows.isEmpty() && !vm.artistBusy) item {
                    Text(
                        if (manualOnly) "Du hast noch keinen Künstler von Hand zugelassen oder gesperrt."
                        else "Keine Künstler für diese Auswahl. Die Liste entsteht beim ersten Aufbau des Geschmacks.",
                        Modifier.fillMaxWidth().padding(32.dp), textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(rows, key = { it.name }) { row ->
                    ArtistRow(row) { selected = row }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                if (!manualOnly && vm.artists.size < vm.artistTotal) item {
                    LaunchedEffect(vm.artists.size) { vm.loadArtists(more = true) }
                }
            }
        }
        ExtendedFloatingActionButton(
            onClick = { adding = true }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            icon = { Icon(Icons.Default.Add, contentDescription = null) }, text = { Text("Band folgen") },
        )
    }

    selected?.let { row ->
        ModalBottomSheet(onDismissRequest = { selected = null }) {
            ArtistSheet(row) { mode -> vm.setOverride(row.name, mode); selected = null }
        }
    }
    if (adding) AddDialog(onDismiss = { adding = false }) { vm.setOverride(it, "allow"); adding = false }
}

@Composable
private fun verdictLabel(row: Entry): Pair<String, androidx.compose.ui.graphics.Color> {
    val c = MaterialTheme.colorScheme
    return when {
        row.override == "block" -> "Gesperrt" to c.error
        row.override == "allow" -> "Zugelassen" to c.tertiary
        row.artist?.verdict == "pass" -> "Dabei" to c.tertiary
        row.artist?.verdict == "untagged" -> "Ohne Tags" to c.onSurfaceVariant
        row.artist?.verdict == "drop" -> "Aussortiert" to c.error
        else -> "" to c.onSurfaceVariant
    }
}

@Composable
private fun ArtistRow(row: Entry, onClick: () -> Unit) {
    val (label, color) = verdictLabel(row)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            val tags = row.artist?.tags.orEmpty().take(3).joinToString(" · ")
            if (tags.isNotEmpty()) Text(tags, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun ArtistSheet(row: Entry, setMode: (String?) -> Unit) {
    val a = row.artist
    val (label, color) = verdictLabel(row)
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(row.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        if (label.isNotEmpty()) Text(label, color = color, style = MaterialTheme.typography.labelLarge)
        Text(
            when {
                a == null -> "Von Hand eingetragen."
                a.role == "taste" -> "Aus deiner Spotify-Bibliothek."
                else -> "Ähnlich zu " + a.sources.take(6).joinToString(", ") + "."
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (a != null) Text(
            if (a.tags.isEmpty()) "Last.fm kennt keine Tags für diesen Künstler – er zählt nur für Releases, nicht für Konzerte."
            else "Last.fm-Tags: " + a.tags.joinToString(", "),
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.width(1.dp))
        if (row.override != "allow") Button(onClick = { setMode("allow") }, Modifier.fillMaxWidth()) { Text("Immer zulassen") }
        if (row.override != "block") OutlinedButton(onClick = { setMode("block") }, Modifier.fillMaxWidth()) { Text("Sperren") }
        if (row.override != null) TextButton(onClick = { setMode(null) }, Modifier.fillMaxWidth()) { Text("Wieder automatisch entscheiden") }
    }
}

@Composable
private fun AddDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Band folgen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Die Band wird behandelt, als wäre sie in deiner Spotify-Bibliothek – auch ohne Rock- oder Metal-Tags.")
                OutlinedTextField(name, { name = it }, label = { Text("Bandname") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(name.trim()) }, enabled = name.isNotBlank()) { Text("Folgen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
