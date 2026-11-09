package dev.pocket.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject

/**
 * Debian, npm/Bun and Python (pipx) packages in the private runtime. Lists and searches run as
 * queued helper commands; installs and removals run in a terminal so their output stays visible.
 */
internal object PackagesUi {
    private val sources = listOf("apt" to "Debian", "npm" to "npm", "python" to "Python")
    private val names = mapOf(
        "apt" to Regex("[a-z0-9][a-z0-9+.-]{0,127}"),
        "npm" to Regex("(@[a-z0-9][a-z0-9._~-]{0,63}/)?[a-z0-9][a-z0-9._~-]{0,127}"),
        "bun" to Regex("(@[a-z0-9][a-z0-9._~-]{0,63}/)?[a-z0-9][a-z0-9._~-]{0,127}"),
        "python" to Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    )
    private data class Change(val action: String, val source: String, val name: String)

    private fun sourceLabel(source: String) = when (source) { "apt" -> "Debian"; "bun" -> "Bun global"; "npm" -> "npm global"; else -> "Python app" }

    private fun run(a: MainActivity, change: Change) {
        if (names[change.source]?.matches(change.name) != true) return
        val verb = if (change.action == "install") "Install" else "Remove"
        a.terminalCommand("packages:${change.action}:${change.source}:${change.name}", "$verb ${change.name}",
            "python3 /root/.local/share/workbench/packages.py terminal ${change.action} ${change.source} ${MainActivity.quote(change.name)}")
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable fun Screen(a: MainActivity, busy: Boolean, close: () -> Unit) {
        val revision = rememberPrefsRevision(a) { it == "packages:installed" || it == "packages:search" || it == "lastError" }
        val installed = remember(revision) { jsonObject(a.prefs.getString("packages:installed", "")) }
        val found = remember(revision) { jsonObject(a.prefs.getString("packages:search", "")) }
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var source by rememberSaveable { mutableStateOf("apt") }
        var query by rememberSaveable { mutableStateOf("") }
        var filter by rememberSaveable { mutableStateOf("") }
        var showDependencies by rememberSaveable { mutableStateOf(false) }
        var change by remember { mutableStateOf<Change?>(null) }
        val refresh = { if (!a.busy()) a.packagesAction("installed", JSONObject()) }
        BackHandler(onBack = close)
        // Installs run in a terminal activity; reload the installed list when returning from it.
        DisposableEffect(a) {
            val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
            a.lifecycle.addObserver(observer)
            onDispose { a.lifecycle.removeObserver(observer) }
        }
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(
                    title = { Text("Packages") },
                    navigationIcon = { IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                    actions = { Loading.BarAction(busy) { IconButton(onClick = refresh) { Icon(Icons.Default.Refresh, "Refresh installed packages") } } }
                )
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                PrimaryTabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Installed") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Search") })
                }
                val error = a.prefs.getString("lastError", "").orEmpty()
                if (tab == 0) {
                    val all = remember(installed) { listOf("apt", "npm", "python").flatMap { installed.optJSONArray(it).objectList() } }
                    val hidden = all.count { it.optBoolean("dependency") }
                    val rows = remember(all, filter, showDependencies) {
                        all.filter { row ->
                            if (filter.isBlank()) showDependencies || !row.optBoolean("dependency")
                            else row.optString("name").contains(filter.trim(), true) || row.optString("summary").contains(filter.trim(), true)
                        }
                    }
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                                placeholder = { Text("Filter installed") }, leadingIcon = { Icon(Icons.Default.Search, null) })
                        }
                        if (installed.length() == 0) item {
                            if (busy) Loading.Placeholder("Reading installed packages…") else Text("Refresh to list installed packages.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${all.count { it.optString("source") == "apt" && !it.optBoolean("dependency") }} Debian packages you or Workbench added (${installed.optInt("aptTotal")} installed in total), " +
                                    "${installed.optJSONArray("npm").objectList().size} JavaScript globals, ${installed.optJSONArray("python").objectList().size} Python apps.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (hidden > 0 && filter.isBlank()) FilterChip(selected = showDependencies, onClick = { showDependencies = !showDependencies },
                                    label = { Text("Show $hidden pulled in by other packages") })
                            }
                        }
                        if (installed.has("error")) item { ErrorCard(installed.optString("error")) }
                        if (error.isNotBlank()) item { ErrorCard(error) }
                        items(rows, key = { it.optString("source") + ":" + it.optString("name") }) { row ->
                            PackageRow(row, installed = true, enabled = !busy) { change = Change("remove", row.optString("source"), row.optString("name")) }
                        }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                sources.forEach { (id, label) -> FilterChip(selected = source == id, onClick = { source = id }, label = { Text(label) }) }
                            }
                        }
                        item {
                            val search = { if (query.isNotBlank() && !a.busy()) a.packagesAction("search", JSONObject().put("source", source).put("query", query.trim())) }
                            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                                placeholder = { Text(if (source == "python") "Exact PyPI name, such as httpie" else "Search ${sources.first { it.first == source }.second} packages") },
                                leadingIcon = { Icon(Icons.Default.Search, null) },
                                trailingIcon = { TextButton(onClick = search, enabled = !busy && query.isNotBlank()) { Text("Search") } },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }))
                        }
                        if (source == "python") item {
                            Text("Python apps install with pipx into their own environments. PyPI has no search, so enter the exact project name." +
                                if (!installed.optBoolean("pipx")) " pipx is installed from Debian the first time." else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val current = found.optString("source") == source
                        if (current && found.has("error")) item { ErrorCard(found.optString("error")) }
                        if (error.isNotBlank()) item { ErrorCard(error) }
                        if (busy) item { Loading.Placeholder("Searching…") }
                        if (current && !busy) {
                            val results = found.optJSONArray("results").objectList()
                            item {
                                Text(if (results.isEmpty()) "No packages match “${found.optString("query")}”." else
                                    "${found.optInt("count")} results for “${found.optString("query")}”" + if (found.optInt("count") > results.size) ", showing ${results.size}" else "",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            items(results, key = { "found:" + it.optString("name") }) { row ->
                                PackageRow(row, installed = row.optBoolean("installed"), enabled = !busy) {
                                    change = Change(if (row.optBoolean("installed")) "remove" else "install", source, row.optString("name"))
                                }
                            }
                        }
                    }
                }
            }
        }
        change?.let { pending ->
            val install = pending.action == "install"
            AlertDialog(
                onDismissRequest = { change = null },
                title = { Text("${if (install) "Install" else "Remove"} ${pending.name}?") },
                text = {
                    Text(when {
                        install && pending.source == "apt" -> "Installs the Debian package and its dependencies with apt-get, without recommended extras. Package lists refresh first if they are older than a day."
                        install && pending.source == "npm" -> "Installs the npm package globally with npm install -g. Its install scripts run inside the private runtime."
                        install -> "Installs the Python app with pipx into its own environment."
                        pending.source == "apt" -> "Removes the Debian package with apt-get remove. Its configuration files and unused dependencies stay."
                        else -> "Removes the ${sourceLabel(pending.source)} package."
                    } + " Output appears in a terminal.")
                },
                confirmButton = { TextButton(onClick = { change = null; run(a, pending) }) { Text(if (install) "Install" else "Remove") } },
                dismissButton = { TextButton(onClick = { change = null }) { Text("Cancel") } }
            )
        }
    }

    @Composable private fun PackageRow(row: JSONObject, installed: Boolean, enabled: Boolean, onAction: () -> Unit) {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(row.optString("name"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val meta = listOf(sourceLabel(row.optString("source")), row.optString("version")).filter { it.isNotBlank() }.joinToString(" · ")
                    Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val summary = row.optString("summary")
                    if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                when {
                    row.optBoolean("protected") -> Text("Required", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    installed -> TextButton(onClick = onAction, enabled = enabled) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                    else -> FilledTonalButton(onClick = onAction, enabled = enabled) { Text("Install") }
                }
            }
        }
    }

    @Composable private fun ErrorCard(message: String) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
            Text(message, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
