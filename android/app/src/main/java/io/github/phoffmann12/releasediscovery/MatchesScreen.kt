package io.github.phoffmann12.releasediscovery

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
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

/** The artist on Spotify: their page when the service knows the id, else Spotify's search. */
private fun spotifyUrl(name: String, id: String?): String =
    if (!id.isNullOrBlank()) "https://open.spotify.com/artist/$id"
    else "https://open.spotify.com/search/" + Uri.encode(name)

/** "Starke Treffer": a discovery must be similar to at least this many of the user's artists. */
private const val STRONG_SOURCES = 3

/** The time-window chips: days ahead → label. */
private val WINDOWS = listOf(30 to "30 Tage", 90 to "3 Monate")

/** Hands a concert to the phone's calendar app as a timed event on the concert day
 *  ([calendarSpan]); the user confirms there. */
private fun addToCalendar(context: Context, item: MatchItem): Boolean {
    val (begin, end) = calendarSpan(item, ZoneId.systemDefault()) ?: return false
    val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
        .putExtra(CalendarContract.Events.TITLE, item.title)
        .putExtra(CalendarContract.Events.EVENT_LOCATION, listOf(item.venue, item.city).filter { it.isNotBlank() }.joinToString(", "))
        .putExtra(CalendarContract.Events.DESCRIPTION, item.url)
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
    return try {
        context.startActivity(intent); true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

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

/** The Funde tab's top-bar actions: search, the hidden matches, the Release playlist. */
@Composable
fun MatchesActions(vm: AppViewModel) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    IconButton(onClick = { vm.toggleSearch() }) {
        Icon(if (vm.searchOpen) Icons.Default.Close else Icons.Default.Search,
            contentDescription = if (vm.searchOpen) "Suche schließen" else "Suchen")
    }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "Weitere Aktionen") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            val playlist = vm.status?.playlist
            if (playlist != null && playlist.url.isNotBlank()) DropdownMenuItem(
                text = { Text("Release-Playlist öffnen") },
                leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
                onClick = { menu = false; open(context, playlist.url) },
            )
            DropdownMenuItem(
                text = { Text(if (vm.filter.hidden) "Zurück zu allen Funden" else "Ausgeblendete anzeigen") },
                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                onClick = { menu = false; vm.setMatchesFilter { copy(hidden = !hidden) } },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MatchesScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) { vm.loadMatches() }
    val today = remember { LocalDate.now() }
    Column(Modifier.fillMaxSize()) {
        val f = vm.filter
        AnimatedVisibility(vm.searchOpen) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(
                vm.searchText, { vm.search(it) },
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).focusRequester(focus),
                placeholder = { Text("Band, Ort oder Album") }, singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (vm.searchText.isNotEmpty()) IconButton(onClick = { vm.search("") }) {
                        Icon(Icons.Default.Close, contentDescription = "Suche leeren")
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            )
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (f.hidden) {
                Choice("Ausgeblendete", true) { vm.setMatchesFilter { copy(hidden = false) } }
                ChipDivider()
            }
            Choice("Releases", f.kind == "release") { vm.setMatchesFilter { withKind(if (kind == "release") "" else "release") } }
            Choice("Konzerte", f.kind == "concert") { vm.setMatchesFilter { withKind(if (kind == "concert") "" else "concert") } }
            ChipDivider()
            Choice("Lieblingsbands", f.match == "favorite") { vm.setMatchesFilter { copy(match = if (match == "favorite") "" else "favorite") } }
            Choice("Meine Bands", f.match == "known") { vm.setMatchesFilter { copy(match = if (match == "known") "" else "known") } }
            Choice("Ähnliche Bands", f.match == "discovery") { vm.setMatchesFilter { copy(match = if (match == "discovery") "" else "discovery") } }
            Choice("Starke Treffer", f.minSources > 0) {
                vm.setMatchesFilter { copy(minSources = if (minSources > 0) 0 else STRONG_SOURCES) }
            }
            ChipDivider()
            // one choice of three: everything upcoming, or a window of it — each sorted by date
            Choice("Nach Datum", f.upcoming && f.within == 0) {
                vm.setMatchesFilter { copy(upcoming = !(upcoming && within == 0), within = 0) }
            }
            WINDOWS.forEach { (days, label) ->
                Choice(label, f.within == days) {
                    vm.setMatchesFilter { if (within == days) copy(upcoming = false, within = 0) else copy(upcoming = true, within = days) }
                }
            }
        }
        // Where the concerts are: only while concerts are chosen; the counts follow the other chips.
        AnimatedVisibility(f.kind == "concert" && vm.cities.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Place, contentDescription = "Stadt", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                vm.cities.forEach { (city, count) ->
                    Choice("$city  $count", f.city == city) {
                        vm.setMatchesFilter { copy(city = if (this.city == city) "" else city) }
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
                        when {
                            f == MatchFilter() -> "Noch keine Funde"
                            f.hidden -> "Nichts ausgeblendet"
                            else -> "Nichts für diese Auswahl"
                        },
                        when {
                            f == MatchFilter() -> "Die Liste füllt sich mit dem nächsten Scan."
                            f.hidden -> "Wische einen Fund nach links, um ihn auszublenden."
                            else -> "Tippe einen Filter oben an, um ihn wieder zu lösen."
                        },
                    )
                }
                var group = ""
                vm.matches.forEachIndexed { i, item ->
                    val g = groupOf(item, f.upcoming, today)
                    if (g != group) {
                        group = g
                        stickyHeader(key = "header-$i", contentType = "header") { GroupHeader(g) }
                    }
                    item(key = item.id, contentType = "match") {
                        SwipeToHide(item, vm, Modifier.animateItem().padding(horizontal = 16.dp, vertical = 5.dp))
                    }
                }
                if (vm.matches.isNotEmpty() && !vm.matchesEnd) item { LaunchedEffect(vm.matches.size) { vm.loadMatches(more = true) } }
            }
        }
    }
}

/** Swipe left to hide a match (or, in the hidden list, to show it again). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToHide(item: MatchItem, vm: AppViewModel, modifier: Modifier = Modifier) {
    val state = rememberSwipeToDismissBoxState(confirmValueChange = {
        if (it == SwipeToDismissBoxValue.EndToStart) vm.hide(item)
        it == SwipeToDismissBoxValue.EndToStart
    })
    val colors = MaterialTheme.colorScheme
    SwipeToDismissBox(
        state, modifier = modifier, enableDismissFromStartToEnd = false,
        backgroundContent = {
            Row(
                Modifier.fillMaxSize().background(colors.errorContainer, CardDefaults.shape).padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (vm.filter.hidden) "Einblenden" else "Ausblenden", color = colors.onErrorContainer,
                    style = MaterialTheme.typography.labelLarge)
                Icon(if (vm.filter.hidden) Icons.Default.Check else Icons.Default.Close, contentDescription = null,
                    tint = colors.onErrorContainer)
            }
        },
    ) { MatchCard(item, vm) }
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
                    listOf(item.startTime?.let { "%02d:%02d Uhr".format(it.hour, it.minute) } ?: "",
                        item.venue, item.artists.drop(1).joinToString(", ").let { if (it.isEmpty()) "" else "mit $it" })
                } else listOf(item.genre)
                detail.filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (item.favorite) Row(
                    Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Filled.Favorite, contentDescription = null, Modifier.size(14.dp), tint = colors.primary)
                    Text("Lieblingsband", style = MaterialTheme.typography.bodySmall, color = colors.primary)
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
                    if (item.isConcert && day(item.date) != null) DropdownMenuItem(
                        text = { Text("In Kalender eintragen") },
                        leadingIcon = { Icon(Icons.Outlined.DateRange, contentDescription = null) },
                        onClick = {
                            menu = false
                            if (!addToCalendar(context, item)) vm.message = "Keine Kalender-App gefunden."
                        },
                    )
                    if (item.artists.isNotEmpty()) HorizontalDivider()
                    item.artists.take(3).forEach { name ->
                        DropdownMenuItem(
                            text = { Text("$name auf Spotify") },
                            leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
                            onClick = { menu = false; open(context, spotifyUrl(name, item.spotify[name])) },
                        )
                    }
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
