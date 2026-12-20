package io.github.phoffmann12.releasediscovery

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private fun open(context: Context, url: String) {
    if (url.isBlank()) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
        // no browser installed — nothing sensible to do
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MatchesScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) { vm.loadMatches() }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(vm.matchesKind == "release", { vm.setMatchesFilter(kind = if (vm.matchesKind == "release") "" else "release") }, { Text("Releases") })
            FilterChip(vm.matchesKind == "concert", { vm.setMatchesFilter(kind = if (vm.matchesKind == "concert") "" else "concert") }, { Text("Konzerte") })
            Spacer(Modifier.width(4.dp))
            FilterChip(vm.matchesType == "known", { vm.setMatchesFilter(match = if (vm.matchesType == "known") "" else "known") }, { Text("Meine Bands") })
            FilterChip(vm.matchesType == "discovery", { vm.setMatchesFilter(match = if (vm.matchesType == "discovery") "" else "discovery") }, { Text("Entdeckungen") })
            Spacer(Modifier.width(4.dp))
            FilterChip(vm.matchesUpcoming, { vm.setMatchesFilter(upcoming = !vm.matchesUpcoming) }, { Text("Nach Datum") })
        }
        PullToRefreshBox(isRefreshing = vm.matchesBusy, onRefresh = { vm.loadMatches() }, modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (vm.matches.isEmpty() && !vm.matchesBusy) item {
                    Text(
                        if (vm.matchesUpcoming) "Nichts Anstehendes für diese Auswahl."
                        else "Noch nichts gefunden. Die Liste füllt sich mit dem nächsten Scan.",
                        Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(vm.matches, key = { it.id }) { MatchCard(it, vm) }
                if (vm.matches.isNotEmpty() && !vm.matchesEnd) item { LaunchedEffect(vm.matches.size) { vm.loadMatches(more = true) } }
            }
        }
    }
}

@Composable
private fun MatchCard(item: MatchItem, vm: AppViewModel) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth().clickable { open(context, item.url) },
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (item.isConcert) Badge("Konzert", colors.secondaryContainer, colors.onSecondaryContainer)
                    else Badge("Release", colors.primaryContainer, colors.onPrimaryContainer)
                    if (item.isDiscovery) Badge("Entdeckung", colors.surfaceContainerHighest, colors.tertiary)
                    if (item.date.isNotEmpty()) Text(germanDate(item.date), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val detail = if (item.isConcert) {
                    listOf(item.venue, item.artists.drop(1).joinToString(", ").let { if (it.isEmpty()) "" else "mit $it" })
                } else listOf(item.type, item.genre)
                detail.filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (item.sources.isNotEmpty()) Text(
                    "Ähnlich zu " + item.sources.take(4).joinToString(", "),
                    style = MaterialTheme.typography.bodySmall, color = colors.tertiary,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "Aktionen") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (item.isConcert) "Tickets ansehen" else "Auf Metal Archives ansehen") },
                        onClick = { menu = false; open(context, item.url) },
                    )
                    item.artists.take(4).forEach { name ->
                        DropdownMenuItem(
                            text = { Text("$name sperren") },
                            onClick = { menu = false; vm.setOverride(name, "block") },
                        )
                    }
                }
            }
        }
    }
}
