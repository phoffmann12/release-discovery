package io.github.phoffmann12.releasediscovery

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("connection", Context.MODE_PRIVATE)
    /** How the app looks and was left; unlike [prefs], it survives a disconnect. */
    private val ui = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    var serverUrl by mutableStateOf(prefs.getString("url", "") ?: ""); private set
    var token by mutableStateOf(prefs.getString("token", "") ?: ""); private set
    val configured get() = serverUrl.isNotBlank() && token.isNotBlank()

    /** One-shot text for the snackbar. */
    var message by mutableStateOf<String?>(null)
    /** What the snackbar's "Rückgängig" does for the current [message]; null: no such button. */
    var undo: (() -> Unit)? = null

    private fun say(text: String, undoWith: (() -> Unit)? = null) {
        undo = undoWith
        message = text
    }

    /** Colours from the wallpaper instead of the app's own; a property of the phone, so it survives a disconnect. */
    var dynamicColor by mutableStateOf(prefs.getBoolean("dynamic_color", false)); private set

    fun chooseDynamicColor(on: Boolean) {
        prefs.edit().putBoolean("dynamic_color", on).apply()
        dynamicColor = on
    }

    private fun describe(e: Exception): String = when {
        e is ApiException && e.status == 401 -> "Der Server lehnt das Token ab."
        e is ApiException -> e.message ?: "Fehler ${e.status}"
        e is IOException -> "Server nicht erreichbar (${e.message ?: e.javaClass.simpleName})"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun <T> call(
        api: Api = Api(serverUrl, token),
        busy: (Boolean) -> Unit = {},
        failed: () -> Unit = {},
        block: (Api) -> T,
        done: (T) -> Unit,
    ) {
        viewModelScope.launch {
            busy(true)
            try {
                done(withContext(Dispatchers.IO) { block(api) })
            } catch (e: Exception) {
                message = describe(e)
                failed()
            } finally {
                busy(false)
            }
        }
    }

    // ------------------------------------------------------------ connection
    var connecting by mutableStateOf(false); private set

    /** Saves the connection only once the service has answered with it. */
    fun connect(url: String, newToken: String) {
        call(api = Api(url, newToken), busy = { connecting = it }, block = { it.status() }) {
            prefs.edit().putString("url", url.trim()).putString("token", newToken.trim()).apply()
            serverUrl = url.trim()
            token = newToken.trim()
            status = it
        }
    }

    fun disconnect() {
        Push.cancel(getApplication())
        pushEnabled = false
        prefs.edit().clear().putBoolean("dynamic_color", dynamicColor).apply()
        serverUrl = ""; token = ""
        matches = emptyList(); artists = emptyList(); settings = null; draft = null; status = null
    }

    // --------------------------------------------------------- notifications
    var pushEnabled by mutableStateOf(prefs.getBoolean(Push.ENABLED, false)); private set

    /** Starts from the service's "now": switching this on never replays old matches. */
    fun setPush(on: Boolean) {
        if (!on) {
            Push.cancel(getApplication())
            prefs.edit().putBoolean(Push.ENABLED, false).remove(Push.CURSOR).apply()
            pushEnabled = false
            return
        }
        call(block = { it.status() }) {
            prefs.edit().putBoolean(Push.ENABLED, true).putString(Push.CURSOR, it.now).apply()
            Push.schedule(getApplication())
            pushEnabled = true
            status = it
        }
    }

    fun pollNow() {
        Push.pollNow(getApplication())
        message = "Prüfung läuft – neue Funde erscheinen als Benachrichtigung."
    }

    // ------------------------------------------------------------------ matches
    var matches by mutableStateOf(emptyList<MatchItem>()); private set
    var matchesBusy by mutableStateOf(false); private set
    var matchesEnd by mutableStateOf(false); private set
    /** Starts with the chips chosen last time. */
    var filter by mutableStateOf(MatchFilter.fromJson(ui.getString("filter", null))); private set
    /** The city chips: concert cities with their counts under the rest of [filter]. */
    var cities by mutableStateOf(emptyList<Pair<String, Int>>()); private set
    private var matchesRequest = 0
    private var citiesRequest = 0

    /** The search field's text as typed; [filter] follows it once typing pauses. */
    var searchText by mutableStateOf(""); private set
    var searchOpen by mutableStateOf(false); private set
    private var searchJob: Job? = null

    fun search(text: String) {
        searchText = text
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(300)
            if (filter.query != text.trim()) setMatchesFilter { copy(query = text.trim()) }
        }
    }

    fun toggleSearch() {
        searchOpen = !searchOpen
        if (!searchOpen && searchText.isNotEmpty()) search("")
    }

    /** Hiding is undoable from the snackbar; in the hidden list the same swipe shows it again. */
    fun hide(item: MatchItem) {
        val hidden = !filter.hidden
        val before = matches
        matches = matches.filter { it.id != item.id }
        call(failed = { matches = before }, block = { it.hide(item.id, hidden) }) {
            if (filter.kind == "concert") loadCities(filter)
            say(if (hidden) "Ausgeblendet: ${item.title}" else "Wieder eingeblendet: ${item.title}") {
                call(block = { it.hide(item.id, !hidden) }) { loadMatches() }
            }
        }
    }

    /** A city only narrows concerts, so it is dropped as soon as concerts are no longer chosen. */
    fun setMatchesFilter(change: MatchFilter.() -> MatchFilter) {
        filter = filter.change().let { if (it.kind == "concert") it else it.copy(city = "") }
        ui.edit().putString("filter", filter.toJson()).apply()
        loadMatches()
    }

    fun loadMatches(more: Boolean = false) {
        if (more && (matchesBusy || matchesEnd)) return
        val offset = if (more) matches.size else 0
        val request = ++matchesRequest
        val f = filter
        call(busy = { matchesBusy = it }, block = { it.matches(f, offset) }) {
            if (request != matchesRequest) return@call   // a newer filter has taken over
            matches = if (more) matches + it else it
            matchesEnd = it.size < 50
        }
        if (!more && f.kind == "concert") loadCities(f)
    }

    private fun loadCities(f: MatchFilter) {
        val request = ++citiesRequest
        call(block = { it.cities(f) }) {
            if (request != citiesRequest) return@call
            // a chosen city stays visible even when the other filters leave it nothing
            cities = if (f.city.isEmpty() || it.any { (c, _) -> c == f.city }) it else listOf(f.city to 0) + it
        }
    }

    // --------------------------------------------------------------- artists
    var artists by mutableStateOf(emptyList<Artist>()); private set
    var artistTotal by mutableStateOf(0); private set
    var artistBusy by mutableStateOf(false); private set
    var artistRole by mutableStateOf(""); private set
    var artistVerdict by mutableStateOf(""); private set
    var artistQuery by mutableStateOf(""); private set
    var overrides by mutableStateOf(emptyList<Override>()); private set
    private var artistRequest = 0

    fun setArtistFilter(role: String = artistRole, verdict: String = artistVerdict, query: String = artistQuery) {
        artistRole = role; artistVerdict = verdict; artistQuery = query
        loadArtists()
    }

    fun loadArtists(more: Boolean = false) {
        if (more && (artistBusy || artists.size >= artistTotal)) return
        val offset = if (more) artists.size else 0
        val request = ++artistRequest
        call(busy = { artistBusy = it },
            block = { it.artists(artistRole, artistVerdict, artistQuery.trim(), offset) to it.overrides() }) { (page, ov) ->
            if (request != artistRequest) return@call
            artists = if (more) artists + page.artists else page.artists
            artistTotal = page.total
            overrides = ov
        }
    }

    fun setOverride(name: String, mode: String?, undoable: Boolean = true) {
        val before = overrides.firstOrNull { it.name.equals(name, ignoreCase = true) }?.mode
        call(block = { it.setOverride(name, mode) }) { ov ->
            overrides = ov
            artists = artists.map { if (it.name.equals(name, ignoreCase = true)) it.copy(override = mode) else it }
            // a block takes the artist's matches out of the list (ADR-0016), lifting it brings them back
            loadMatches()
            val text = when (mode) {
                "block" -> "$name ist gesperrt."
                "allow" -> "$name wird zugelassen – der Geschmack wird jetzt neu aufgebaut."
                else -> "$name läuft wieder automatisch – der Geschmack wird jetzt neu aufgebaut."
            }
            if (mode == "block" && undoable) say(text) { setOverride(name, before, undoable = false) } else message = text
        }
    }

    // -------------------------------------------------------------- settings
    var settings by mutableStateOf<SettingsState?>(null); private set
    var draft by mutableStateOf<SettingsValues?>(null)
    var settingsBusy by mutableStateOf(false); private set
    val settingsDirty get() = draft != null && draft != settings?.values

    private fun adopt(state: SettingsState) { settings = state; draft = state.values }

    fun loadSettings() {
        if (settingsDirty) return   // don't wipe unsaved edits when the tab is reopened
        call(busy = { settingsBusy = it }, block = { it.settings() }, done = ::adopt)
    }

    fun discardSettings() { draft = settings?.values }

    fun saveSettings() {
        val saved = settings?.values ?: return
        val changes = draft?.diff(saved) ?: return
        call(busy = { settingsBusy = it }, block = { it.saveSettings(changes) }) {
            adopt(it)
            message = "Gespeichert – der Service scannt jetzt mit den neuen Einstellungen."
        }
    }

    fun resetSettings() {
        val keys = settings?.overridden ?: return
        call(busy = { settingsBusy = it }, block = { it.resetSettings(keys) }) {
            adopt(it)
            message = "Zurück auf die Standardwerte des Containers."
        }
    }

    // ---------------------------------------------------------------- status
    var status by mutableStateOf<Status?>(null); private set

    /** The service has never finished a cycle and is working on it: lists are empty because nothing exists yet. */
    val firstBuild get() = status?.let { it.running && it.lastCycle.isEmpty() } == true
    var logLines by mutableStateOf(emptyList<String>()); private set
    var statusBusy by mutableStateOf(false); private set
    private var statusFailed = false

    /** [quiet]: the periodic poll — report a failure once, not every five seconds. */
    fun loadStatus(quiet: Boolean = false) {
        viewModelScope.launch {
            if (!quiet) statusBusy = true
            try {
                val api = Api(serverUrl, token)
                val (s, l) = withContext(Dispatchers.IO) { api.status() to api.log() }
                status = s; logLines = l; statusFailed = false
            } catch (e: Exception) {
                if (!quiet || !statusFailed) message = describe(e)
                statusFailed = true
            } finally {
                statusBusy = false
            }
        }
    }

    fun scan(refreshTaste: Boolean) {
        call(block = { it.scan(refreshTaste); it.status() }) {
            status = it
            message = if (refreshTaste) "Geschmack wird neu aufgebaut – das dauert einige Minuten." else "Scan angestoßen."
        }
    }
}
