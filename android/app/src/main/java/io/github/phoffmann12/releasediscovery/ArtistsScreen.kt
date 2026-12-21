package io.github.phoffmann12.releasediscovery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** What a row on this screen stands for: an artist the service knows, or a bare override. */
private data class Entry(val name: String, val artist: Artist?, val override: String?)

/** How an entry is judged, and the colours that say so. */
private class Verdict(val label: String, val container: Color, val content: Color, val text: Color, val blocked: Boolean = false)

@Composable
private fun verdictOf(row: Entry): Verdict {
    val c = MaterialTheme.colorScheme
    return when {
        row.override == "block" -> Verdict("Gesperrt", c.errorContainer, c.onErrorContainer, c.error, blocked = true)
        row.override == "allow" -> Verdict("Zugelassen", c.tertiaryContainer, c.onTertiaryContainer, c.tertiary)
        row.artist?.verdict == "pass" -> Verdict("Dabei", c.tertiaryContainer, c.onTertiaryContainer, c.tertiary)
        row.artist?.verdict == "untagged" -> Verdict("Ohne Tags", c.surfaceContainerHighest, c.onSurfaceVariant, c.onSurfaceVariant)
        row.artist?.verdict == "drop" -> Verdict("Aussortiert", c.errorContainer, c.onErrorContainer, c.error)
        else -> Verdict("", c.surfaceContainerHighest, c.onSurfaceVariant, c.onSurfaceVariant)
    }
}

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
            TextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                placeholder = { Text("Künstler suchen") }, singleLine = true, shape = CircleShape,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Default.Clear, contentDescription = "Suche leeren") }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                fun verdict(v: String) { manualOnly = false; vm.setArtistFilter(verdict = if (vm.artistVerdict == v) "" else v) }
                fun role(r: String) { manualOnly = false; vm.setArtistFilter(role = if (vm.artistRole == r) "" else r) }
                Choice("Dabei", !manualOnly && vm.artistVerdict == "pass") { verdict("pass") }
                Choice("Aussortiert", !manualOnly && vm.artistVerdict == "drop") { verdict("drop") }
                Choice("Ohne Tags", !manualOnly && vm.artistVerdict == "untagged") { verdict("untagged") }
                Spacer(Modifier.width(4.dp))
                Choice("Meine", !manualOnly && vm.artistRole == "taste") { role("taste") }
                Choice("Ähnliche", !manualOnly && vm.artistRole == "similar") { role("similar") }
                Spacer(Modifier.width(4.dp))
                Choice("Manuell (${vm.overrides.size})", manualOnly) { manualOnly = !manualOnly }
            }
            Text(
                (if (manualOnly) "${rows.size} von Hand festgelegt" else "${vm.artistTotal} Künstler").uppercase(),
                Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 4.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PullToRefreshBox(isRefreshing = vm.artistBusy && rows.isNotEmpty(), onRefresh = { vm.loadArtists() }, modifier = Modifier.fillMaxSize()) {
                if (rows.isEmpty() && vm.artistBusy) SkeletonCards(count = 8, height = 56)
                else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (rows.isEmpty()) item {
                        if (vm.firstBuild && !manualOnly) FirstBuild(vm)
                        else EmptyState(
                            Icons.Outlined.Person,
                            if (manualOnly) "Nichts von Hand festgelegt" else "Keine Künstler",
                            if (manualOnly) "Du hast noch keinen Künstler zugelassen oder gesperrt."
                            else "Für diese Auswahl gibt es keine. Die Liste entsteht beim ersten Aufbau des Geschmacks.",
                        )
                    }
                    items(rows, key = { it.name }) { row -> ArtistRow(row, Modifier.animateItem()) { selected = row } }
                    if (!manualOnly && vm.artists.size < vm.artistTotal) item {
                        LaunchedEffect(vm.artists.size) { vm.loadArtists(more = true) }
                    }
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

/** The artist's initial on the colour of its verdict; a lock when blocked. */
@Composable
private fun Avatar(row: Entry, verdict: Verdict, size: Int = 40) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(verdict.container), contentAlignment = Alignment.Center) {
        if (verdict.blocked) Icon(Icons.Filled.Lock, contentDescription = null, Modifier.size((size / 2).dp), tint = verdict.content)
        else Text(
            row.name.trim().take(1).uppercase(), color = verdict.content,
            style = if (size > 48) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun ArtistRow(row: Entry, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val verdict = verdictOf(row)
    val tags = row.artist?.tags.orEmpty().take(3).joinToString(" · ")
    ListItem(
        modifier = modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { Avatar(row, verdict) },
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(row.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.artist?.favorite == true) Icon(
                    Icons.Filled.Favorite, contentDescription = "Lieblingsband", Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        supportingContent = if (tags.isNotEmpty()) {
            { Text(tags, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        } else null,
        trailingContent = if (verdict.label.isNotEmpty()) {
            { Text(verdict.label, style = MaterialTheme.typography.labelMedium, color = verdict.text) }
        } else null,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtistSheet(row: Entry, setMode: (String?) -> Unit) {
    val a = row.artist
    val verdict = verdictOf(row)
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Avatar(row, verdict, size = 56)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(row.name, style = MaterialTheme.typography.headlineSmall)
                if (verdict.label.isNotEmpty()) Tag(verdict.label, verdict.container, verdict.content)
            }
        }
        Text(
            when {
                a == null -> "Von Hand eingetragen."
                a.role == "taste" -> "Aus deiner Spotify-Bibliothek."
                else -> "Ähnlich zu " + a.sources.take(6).joinToString(", ") + "."
            },
            color = colors.onSurfaceVariant,
        )
        if (a != null) {
            if (a.tags.isEmpty()) Text(
                "MusicBrainz kennt keine Tags für diesen Künstler – er zählt nur für Releases, nicht für Konzerte.",
                style = MaterialTheme.typography.bodyMedium,
            ) else {
                Text("MUSICBRAINZ-TAGS", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    a.tags.forEach { Tag(it, colors.surfaceContainerHighest, colors.onSurface) }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        if (row.override != "allow") Button(onClick = { setMode("allow") }, Modifier.fillMaxWidth()) { Text("Immer zulassen") }
        if (row.override != "block") FilledTonalButton(onClick = { setMode("block") }, Modifier.fillMaxWidth()) { Text("Sperren") }
        if (row.override != null) TextButton(onClick = { setMode(null) }, Modifier.fillMaxWidth()) { Text("Wieder automatisch entscheiden") }
    }
}

@Composable
private fun AddDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Add, contentDescription = null) },
        title = { Text("Band folgen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Die Band wird behandelt, als wäre sie in deiner Spotify-Bibliothek – auch ohne Rock- oder Metal-Tags.")
                OutlinedTextField(
                    name, { name = it }, label = { Text("Bandname") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onAdd(name.trim()) }),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(name.trim()) }, enabled = name.isNotBlank()) { Text("Folgen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
