package io.github.phoffmann12.releasediscovery

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: AppViewModel = viewModel()
            AppTheme(dynamic = vm.dynamicColor) { App(vm) }
        }
    }
}

private enum class Tab(val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    Matches("Funde", Icons.Outlined.Notifications, Icons.Filled.Notifications),
    Artists("Künstler", Icons.Outlined.Person, Icons.Filled.Person),
    Filter("Filter", Icons.Outlined.Settings, Icons.Filled.Settings),
    Status("Status", Icons.Outlined.Info, Icons.Filled.Info),
}

/** Wider than a phone: navigation moves to a rail and the content column stops growing. */
private val RAIL_FROM = 600.dp
private val CONTENT_MAX = 720.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: AppViewModel) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm.message) {
        vm.message?.let {
            val undo = vm.undo
            vm.undo = null
            val result = snackbar.showSnackbar(it, actionLabel = if (undo != null) "Rückgängig" else null, duration = SnackbarDuration.Short)
            vm.message = null
            if (result == SnackbarResult.ActionPerformed) undo?.invoke()
        }
    }
    var tab by rememberSaveable { mutableStateOf(Tab.Matches) }
    // Every screen wants to know whether the service is still on its first cycle.
    LaunchedEffect(vm.configured) { if (vm.configured) vm.loadStatus(quiet = true) }

    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val rail = maxWidth >= RAIL_FROM && vm.configured
        Row(Modifier.fillMaxSize()) {
            if (rail) NavigationRail {
                Tab.entries.forEach {
                    NavigationRailItem(
                        selected = tab == it, onClick = { tab = it },
                        icon = { Icon(if (tab == it) it.selectedIcon else it.icon, contentDescription = null) },
                        label = { Text(it.label) },
                    )
                }
            }
            Scaffold(
                Modifier.weight(1f),
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    if (vm.configured) TopAppBar(
                        title = { Text(tab.label) },
                        actions = {
                            if (tab == Tab.Matches) MatchesActions(vm)
                            if (tab == Tab.Status) IconButton(onClick = { vm.loadStatus() }) {
                                Icon(Icons.Default.Refresh, contentDescription = "Status neu laden")
                            }
                        },
                    )
                },
                bottomBar = {
                    if (vm.configured && !rail) NavigationBar {
                        Tab.entries.forEach {
                            NavigationBarItem(
                                selected = tab == it, onClick = { tab = it },
                                icon = { Icon(if (tab == it) it.selectedIcon else it.icon, contentDescription = null) },
                                label = { Text(it.label) },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = CONTENT_MAX).fillMaxSize()) {
                        if (!vm.configured) ConnectScreen(vm) else Crossfade(tab, animationSpec = tween(180), label = "tab") {
                            when (it) {
                                Tab.Matches -> MatchesScreen(vm)
                                Tab.Artists -> ArtistsScreen(vm)
                                Tab.Filter -> SettingsScreen(vm)
                                Tab.Status -> StatusScreen(vm)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ConnectScreen(vm: AppViewModel) {
    var url by rememberSaveable { mutableStateOf("http://192.168.0.110:8787") }
    var token by rememberSaveable { mutableStateOf("") }
    val ready = url.isNotBlank() && token.isNotBlank() && !vm.connecting
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 480.dp).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Notifications, contentDescription = null, Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text("Release Discovery", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Verbinde die App mit deinem Service. Die Adresse ist der Rechner, auf dem der Container " +
                    "läuft, der Port ist 8787. Das Token ist der Wert von API_TOKEN im Stack.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Server-Adresse") }, singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Place, contentDescription = null) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                token, { token = it }, Modifier.fillMaxWidth(), label = { Text("API-Token") }, singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (ready) vm.connect(url, token) }),
            )
            Button(onClick = { vm.connect(url, token) }, Modifier.fillMaxWidth(), enabled = ready) {
                if (vm.connecting) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Verbinde …", Modifier.padding(start = 12.dp))
                } else Text("Verbinden")
            }
        }
    }
}
