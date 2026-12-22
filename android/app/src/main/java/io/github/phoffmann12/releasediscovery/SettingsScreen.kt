package io.github.phoffmann12.releasediscovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) { vm.loadSettings() }
    val d = vm.draft
    if (d == null) {
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            if (vm.settingsBusy) CircularProgressIndicator()
            else OutlinedButton(onClick = { vm.loadSettings() }) { Text("Einstellungen laden") }
        }
        return
    }
    fun edit(change: SettingsValues.() -> SettingsValues) { vm.draft = d.change() }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Section("Genre-Filter") {
                SwitchRow("Nur Rock und Metal", "Aus: jeder Künstler aus Spotify zählt.", d.genreFilter) { edit { copy(genreFilter = it) } }
                if (d.genreFilter) {
                    SliderRow(
                        "Mindestgewicht des Rock/Metal-Tags", "${d.genreMinWeight} von 100",
                        d.genreMinWeight.toFloat(), 0f..100f,
                    ) { edit { copy(genreMinWeight = (it / 5).roundToInt() * 5) } }
                    WordList("Zählt als Rock/Metal", "Tag-Stichwort, z. B. shoegaze", d.genreAllow) { edit { copy(genreAllow = it) } }
                    WordList("Darf nicht überwiegen", "Genre, z. B. ambient", d.genreBlock) { edit { copy(genreBlock = it) } }
                    WordList("Sieht nur so aus", "Tag, z. B. cyberpunk", d.genreLookalike) { edit { copy(genreLookalike = it) } }
                    Hint("Stichwörter sind Teile von MusicBrainz-Tags. Ein Künstler ist dabei, wenn sein stärkstes Rock/Metal-Tag das Mindestgewicht erreicht und kein Genre aus der zweiten Liste stärker ist.")
                }
            }
            Section("Konzerte") {
                WordList("Städte", "Stadt, deutsche Schreibweise", d.concertCities, lowercase = false) { edit { copy(concertCities = it) } }
                if (d.concertCities.isEmpty()) Hint("Ohne Städte sind Konzerte aus.")
                else StepRow("Vorschau", "${d.concertLookahead} Tage", { edit { copy(concertLookahead = (concertLookahead - 30).coerceAtLeast(30)) } },
                    { edit { copy(concertLookahead = (concertLookahead + 30).coerceAtMost(720)) } })
            }
            Section("Releases") {
                SwitchRow("Releases von Metal Archives", "Aus: nur Konzerte.", d.releasesEnabled) { edit { copy(releasesEnabled = it) } }
                if (d.releasesEnabled) StepRow("Vorlauf", "${d.leadDays} Tage vor Erscheinen", { edit { copy(leadDays = (leadDays - 1).coerceAtLeast(0)) } },
                    { edit { copy(leadDays = (leadDays + 1).coerceAtMost(60)) } })
            }
            Section("Entdeckungen") {
                SliderRow("Ähnlichkeit zu einer deiner Bands", percent(d.scoreMin), d.scoreMin.toFloat(), 0f..1f) { edit { copy(scoreMin = snap(it)) } }
                StepRow("Oder ähnlich zu mehreren", "mindestens ${d.consensus} Bands", { edit { copy(consensus = (consensus - 1).coerceAtLeast(1)) } },
                    { edit { copy(consensus = (consensus + 1).coerceAtMost(10)) } })
                SliderRow("… mit Mindest-Ähnlichkeit", percent(d.consensusScoreMin), d.consensusScoreMin.toFloat(), 0f..1f) { edit { copy(consensusScoreMin = snap(it)) } }
                Hint("Höhere Werte bedeuten weniger, aber treffendere Entdeckungen.")
            }
            Section("Was gemeldet wird") {
                NOTIFY_CHOICES.forEach { (value, title, hint) ->
                    ChoiceRow(title, hint, d.notifyFilter == value) { edit { copy(notifyFilter = value) } }
                }
                Hint("Gilt für neue Funde. In der Liste erscheinen trotzdem alle.")
            }
            Section("Spotify") {
                SwitchRow(
                    "Release-Playlist",
                    "Je zwei Songs aus den neuen Releases der letzten 3 Monate – deiner Bands und deiner Entdeckungen.",
                    d.releasePlaylist,
                ) { edit { copy(releasePlaylist = it) } }
            }
            if (!vm.settingsDirty && vm.settings?.overridden?.isNotEmpty() == true) {
                TextButton(onClick = { vm.resetSettings() }, Modifier.fillMaxWidth(), enabled = !vm.settingsBusy) {
                    Text("Alles auf die Standardwerte des Containers zurücksetzen")
                }
            }
        }
        if (vm.settingsDirty) Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint("Speichern startet sofort einen Scan. Änderungen an Filter oder Ähnlichkeit bauen den Geschmack neu auf – das dauert einige Minuten.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { vm.discardSettings() }, Modifier.weight(1f), enabled = !vm.settingsBusy) { Text("Verwerfen") }
                    Button(onClick = { vm.saveSettings() }, Modifier.weight(1f), enabled = !vm.settingsBusy) { Text("Speichern") }
                }
            }
        }
    }
}

/** NOTIFY_FILTER values with their German title and explanation. */
private val NOTIFY_CHOICES = listOf(
    Triple("all", "Alle neuen Funde", "Jede Band aus deinem Spotify und jede Entdeckung."),
    Triple("strong", "Meine Bands und starke Entdeckungen", "Entdeckungen nur, wenn sie mindestens 3 deiner Bands ähneln."),
    Triple("favorites", "Nur Lieblingsbands", "Deine meistgehörten Künstler auf Spotify."),
)

@Composable
private fun ChoiceRow(title: String, hint: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Hint(hint)
        }
    }
}

/** Sliders move in steps of 5 %; snapping here keeps the track free of tick marks. */
private fun snap(v: Float): Double = (v * 20).roundToInt() / 20.0
private fun percent(v: Double): String = "${(v * 100).roundToInt()} %"

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Hint(hint)
        }
        Switch(checked, onChange)
    }
}

@Composable
private fun SliderRow(title: String, value: String, position: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(position, onChange, valueRange = range)
    }
}

@Composable
private fun StepRow(title: String, value: String, onLess: () -> Unit, onMore: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        FilledTonalIconButton(onClick = onLess, Modifier.semantics { contentDescription = "$title verringern" }) { Text("−", style = MaterialTheme.typography.titleLarge) }
        FilledTonalIconButton(onClick = onMore, Modifier.semantics { contentDescription = "$title erhöhen" }) { Icon(Icons.Default.Add, contentDescription = null) }
    }
}

/** An editable list of short entries shown as removable chips. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WordList(title: String, placeholder: String, words: List<String>, lowercase: Boolean = true, onChange: (List<String>) -> Unit) {
    var entry by remember { mutableStateOf("") }
    fun add() {
        val w = entry.trim().let { if (lowercase) it.lowercase() else it }
        if (w.isNotEmpty() && words.none { it.equals(w, ignoreCase = true) }) onChange(words + w)
        entry = ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            words.forEach { w ->
                InputChip(
                    selected = false, onClick = { onChange(words - w) }, label = { Text(w) },
                    trailingIcon = { Icon(Icons.Default.Close, contentDescription = "$w entfernen", Modifier.size(16.dp)) },
                )
            }
        }
        OutlinedTextField(
            entry, { entry = it }, Modifier.fillMaxWidth(), placeholder = { Text(placeholder) }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { add() }),
            trailingIcon = { IconButton(onClick = { add() }, enabled = entry.isNotBlank()) { Icon(Icons.Default.Add, contentDescription = "Hinzufügen") } },
        )
    }
}
