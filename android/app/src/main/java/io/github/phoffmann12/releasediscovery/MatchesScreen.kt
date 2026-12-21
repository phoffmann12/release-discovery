package io.github.phoffmann12.releasediscovery

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun open(context: Context, url: String) {
    if (url.isBlank()) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
        // no browser installed — nothing sensible to do
    }
}

private val MONTH_YEAR = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.GERMAN)
private val MONTH_SHORT = DateTimeFormatter.ofPattern("MMM", Locale.GERMAN)

private fun day(iso: String): LocalDate? = try { LocalDate.parse(iso) } catch (e: Exception) { null }

/** The list header an item falls under: its month when sorted by date, else how long ago it was found. */
private fun groupOf(item: MatchItem, byDate: Boolean, today: LocalDate): String {
    if (byDate) return day(item.date)?.format(MONTH_YEAR) ?: "Ohne Datum"
    val found = try { OffsetDateTime.parse(item.seen).toLocalDate() } catch (e: Exception) { return "Früher" }
    return when {
        !found.isBefore(today) -> "Heute"
        found == today.minusDays(1) -> "Gestern"
        found.isAfter(today.minusDays(7)) -> "Diese Woche"
        found.isAfter(today.minusDays(30)) -> "Diesen Monat"
        else -> "Früher"
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MatchesScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) { vm.loadMatches() }
    val today = remember { LocalDate.now() }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Choice("Releases", vm.matchesKind == "release") { vm.setMatchesFilter(kind = if (vm.matchesKind == "release") "" else "release") }
            Choice("Konzerte", vm.matchesKind == "concert") { vm.setMatchesFilter(kind = if (vm.matchesKind == "concert") "" else "concert") }
            ChipDivider()
            Choice("Meine Bands", vm.matchesType == "known") { vm.setMatchesFilter(match = if (vm.matchesType == "known") "" else "known") }
            Choice("Ähnliche Bands", vm.matchesType == "discovery") { vm.setMatchesFilter(match = if (vm.matchesType == "discovery") "" else "discovery") }
            ChipDivider()
            Choice("Nach Datum", vm.matchesUpcoming) { vm.setMatchesFilter(upcoming = !vm.matchesUpcoming) }
        }
        // Where the concerts are: only while concerts are chosen; the counts follow the other chips.
        AnimatedVisibility(vm.matchesKind == "concert" && vm.cities.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Place, contentDescription = "Stadt", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                vm.cities.forEach { (city, count) ->
                    Choice("$city  $count", vm.matchesCity == city) {
                        vm.setMatchesFilter(city = if (vm.matchesCity == city) "" else city)
                    }
                }
            }
        }
        PullToRefreshBox(isRefreshing = vm.matchesBusy && vm.matches.isNotEmpty(), onRefresh = { vm.loadMatches() }, modifier = Modifier.fillMaxSize()) {
            if (vm.matches.isEmpty() && vm.matchesBusy) SkeletonCards()
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                if (vm.matches.isEmpty()) item {
                    if (vm.firstBuild) FirstBuild(vm)
                    else EmptyState(
                        Icons.Outlined.Notifications,
                        if (vm.matchesUpcoming) "Nichts Anstehendes" else "Noch keine Funde",
                        if (vm.matchesUpcoming) "Für diese Auswahl steht nichts an."
                        else "Die Liste füllt sich mit dem nächsten Scan.",
                    )
                }
                var group = ""
                vm.matches.forEachIndexed { i, item ->
                    val g = groupOf(item, vm.matchesUpcoming, today)
                    if (g != group) {
                        group = g
                        stickyHeader(key = "header-$i", contentType = "header") { GroupHeader(g) }
                    }
                    item(key = item.id, contentType = "match") {
                        MatchCard(item, vm, Modifier.animateItem().padding(horizontal = 16.dp, vertical = 5.dp))
                    }
                }
                if (vm.matches.isNotEmpty() && !vm.matchesEnd) item { LaunchedEffect(vm.matches.size) { vm.loadMatches(more = true) } }
            }
        }
    }
}

@Composable
private fun ChipDivider() {
    Box(Modifier.padding(horizontal = 2.dp).width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

@Composable
private fun GroupHeader(text: String) {
    Text(
        text.uppercase(Locale.GERMAN),
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The date as a calendar leaf; coloured by what the item is. */
@Composable
private fun DateLeaf(item: MatchItem) {
    val colors = MaterialTheme.colorScheme
    val d = day(item.date)
    Surface(
        Modifier.size(width = 56.dp, height = 64.dp), shape = MaterialTheme.shapes.small,
        color = if (item.isConcert) colors.secondaryContainer else colors.primaryContainer,
        contentColor = if (item.isConcert) colors.onSecondaryContainer else colors.onPrimaryContainer,
    ) {
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            if (d == null) Icon(if (item.isConcert) Icons.Outlined.DateRange else Icons.Outlined.Notifications, contentDescription = null)
            else {
                Text("${d.dayOfMonth}", style = MaterialTheme.typography.titleLarge)
                Text(
                    d.format(MONTH_SHORT).trimEnd('.').uppercase(Locale.GERMAN) +
                        if (d.year != LocalDate.now().year) " ${d.year % 100}" else "",
                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun MatchCard(item: MatchItem, vm: AppViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = { open(context, item.url) }, modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
    ) {
        Row(Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.Top) {
            DateLeaf(item)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    listOf(if (item.isConcert) "Konzert" else "Release", if (item.isConcert) item.city else item.type)
                        .filter { it.isNotBlank() }.joinToString(" · ").uppercase(Locale.GERMAN),
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (item.isConcert) colors.secondary else colors.primary,
                )
                Text(item.title, style = MaterialTheme.typography.titleMedium)
                val detail = if (item.isConcert) {
                    listOf(item.venue, item.artists.drop(1).joinToString(", ").let { if (it.isEmpty()) "" else "mit $it" })
                } else listOf(item.genre)
                detail.filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (item.isDiscovery) Row(
                    Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Filled.Star, contentDescription = null, Modifier.size(14.dp), tint = colors.tertiary)
                    Text(
                        if (item.sources.isEmpty()) "Entdeckung" else "Ähnlich zu " + item.sources.take(4).joinToString(", "),
                        style = MaterialTheme.typography.bodySmall, color = colors.tertiary,
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "Aktionen für ${item.title}") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (item.isConcert) "Tickets ansehen" else "Auf Metal Archives ansehen") },
                        onClick = { menu = false; open(context, item.url) },
                    )
                    if (item.artists.isNotEmpty()) HorizontalDivider()
                    item.artists.take(4).forEach { name ->
                        DropdownMenuItem(
                            text = { Text("$name sperren") },
                            leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                            onClick = { menu = false; vm.setOverride(name, "block") },
                        )
                    }
                }
            }
        }
    }
}
