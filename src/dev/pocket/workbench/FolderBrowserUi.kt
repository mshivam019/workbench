package dev.pocket.workbench

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
internal object FolderBrowserUi {
    private data class Entry(val path: String, val name: String, val directory: Boolean)
    private data class Crumb(val path: String, val name: String)

    @Composable
    fun Screen(a: MainActivity, busy: Boolean, picking: Boolean, close: () -> Unit) {
        var preferenceRevision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> preferenceRevision++ }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        @Suppress("UNUSED_VARIABLE") val observed = preferenceRevision
        val resultRaw = a.prefs.getString("browser", "") ?: ""
        val result = remember(resultRaw) { json(resultRaw) }
        var path by rememberSaveable {
            mutableStateOf(a.prefs.getString("browserPath", "/root")?.takeIf { it.startsWith('/') } ?: "/root")
        }
        var listingRaw by remember {
            mutableStateOf(a.prefs.getString("browserListing", "") ?: "")
        }
        var filePath by rememberSaveable(picking) {
            mutableStateOf(if (picking) "" else a.prefs.getString("browserFile", "") ?: "")
        }
        var sent by rememberSaveable { mutableStateOf("") }
        var reload by rememberSaveable { mutableIntStateOf(0) }
        var creating by rememberSaveable { mutableStateOf("") }
        var entryName by rememberSaveable { mutableStateOf("") }
        var createdFileName by rememberSaveable { mutableStateOf("") }
        var cachedDocument by remember { mutableStateOf<JSONObject?>(null) }
        val listing = remember(listingRaw) { json(listingRaw) }
        val hasListing = listing.has("entries") && listing.optString("path") == path
        val matchingDocument = result.takeIf {
            filePath.isNotEmpty() && it.optString("path") == filePath && it.has("content") && it.has("revision")
        }
        val file = matchingDocument ?: cachedDocument.takeIf { filePath.isNotEmpty() }
        LaunchedEffect(matchingDocument) {
            if (matchingDocument != null) cachedDocument = matchingDocument
        }
        val showDocument = !picking && file != null
        val target = filePath.ifEmpty { path }
        val operation = if (filePath.isEmpty()) "browse" else "runtime-file"
        val requestKey = "$operation:$target:$reload"
        val error = a.prefs.getString("lastError", "") ?: ""
        val entries = remember(listingRaw, picking) {
            val rows = listing.optJSONArray("entries")
            buildList {
                if (rows != null) for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val directory = row.optBoolean("directory")
                    if (!picking || directory) add(Entry(row.getString("path"), row.getString("name"), directory))
                }
            }.sortedWith(compareBy<Entry> { !it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name })
        }
        val parent = if (hasListing) listing.optString("parent", "").takeIf { it.startsWith('/') && it != path }
            else path.takeUnless { it == "/" }?.substringBeforeLast('/', "")?.ifEmpty { "/" }
        val listState = key(path) { rememberLazyListState() }

        fun navigate(destination: String) {
            filePath = ""
            cachedDocument = null
            path = destination
            a.prefs.edit().putString("browserPath", destination).apply()
        }
        fun closeFile() { filePath = ""; cachedDocument = null }
        fun openDefinition(destination: String) {
            filePath = destination
            path = destination.substringBeforeLast('/', "").ifEmpty { "/" }
            a.prefs.edit().putString("browserPath", path).apply()
        }
        fun back() {
            if (filePath.isNotEmpty()) closeFile()
            else if (parent != null) navigate(parent)
            else close()
        }

        LaunchedEffect(resultRaw, busy) {
            if (result.has("entries")) {
                listingRaw = resultRaw
                a.prefs.edit().putString("browserListing", resultRaw).apply()
            }
            if (!busy && createdFileName.isNotEmpty()) {
                if (result.optBoolean("created") && result.has("content") &&
                    result.optString("path").substringAfterLast('/') == createdFileName) {
                    filePath = result.getString("path")
                    createdFileName = ""
                } else if (error.isNotEmpty()) createdFileName = ""
            }
        }
        LaunchedEffect(filePath, picking) {
            if (!picking) a.prefs.edit().putString("browserFile", filePath).apply()
        }
        LaunchedEffect(requestKey, busy) {
            if (!busy && !a.busy() && sent != requestKey) {
                sent = requestKey
                a.browseAction(operation, JSONObject().put("path", target))
            }
        }
        // The document owns dirty-draft/back confirmation; returning from it keeps this directory.
        BackHandler(enabled = !showDocument) { back() }

        if (creating.isNotEmpty()) AlertDialog(
            onDismissRequest = { if (!busy) creating = "" },
            title = { Text(if (creating == "file") "New file" else "New folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Create inside $path", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = entryName, onValueChange = { entryName = it },
                        label = { Text(if (creating == "file") "File name" else "Folder name") }, singleLine = true,
                        enabled = !busy, modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && entryName.isNotBlank(),
                    onClick = {
                        if (creating == "file") createdFileName = entryName
                        a.browseAction(if (creating == "file") "runtime-newfile" else "runtime-mkdir",
                            JSONObject().put("path", path).put("name", entryName))
                        creating = ""
                    }
                ) { Text(if (creating == "file") "Create & edit" else "Create folder") }
            },
            dismissButton = { TextButton(onClick = { creating = "" }, enabled = !busy) { Text("Cancel") } }
        )

        if (showDocument) {
            Scaffold(modifier = Modifier.imePadding()) { padding ->
                Column(Modifier.fillMaxSize().padding(padding)) {
                    if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                    if (error.isNotEmpty() && !busy) Failure(error, null) {
                        a.prefs.edit().remove("lastError").apply()
                    }
                    Column(Modifier.weight(1f)) {
                        WorkbenchUi.RuntimeFileDocument(a, file!!, busy, ::openDefinition, ::closeFile)
                    }
                }
            }
            return
        }

        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(
                    title = { Text(if (picking) "Open folder" else "Runtime files", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = ::back, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, if (filePath.isNotEmpty()) "Back to folder" else if (parent != null) "Back to parent folder" else "Close file browser")
                        }
                    },
                    actions = {
                        TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (picking) "Cancel" else "Close") }
                    }
                )
            },
            bottomBar = {
                if (picking) Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Button(
                        onClick = { a.openProject(path); close() },
                        enabled = hasListing && !busy && filePath.isEmpty(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    ) { Text("Choose this folder") }
                    Text(
                        "Not a Git repository? You can choose whether to initialize it next.",
                        Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Text(
                    "Workbench’s Debian filesystem · not Android root",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(
                        selected = path == "/", onClick = { navigate("/") }, enabled = !busy,
                        label = { Text("Root /") }, modifier = Modifier.heightIn(min = 48.dp)
                    )
                    FilterChip(
                        selected = path == "/root", onClick = { navigate("/root") }, enabled = !busy,
                        label = { Text("Home /root") }, modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = { entryName = ""; creating = "folder" }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Default.CreateNewFolder, null, Modifier.size(20.dp))
                        Text("New folder", Modifier.padding(start = 6.dp))
                    }
                    if (!picking) TextButton(onClick = { entryName = ""; creating = "file" }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Default.Description, null, Modifier.size(20.dp))
                        Text("New file", Modifier.padding(start = 6.dp))
                    }
                }
                Breadcrumbs(path, busy, ::navigate)
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (picking) "Folders" else "Folders and files", Modifier.weight(1f).padding(start = 8.dp),
                        style = MaterialTheme.typography.labelLarge
                    )
                    IconButton(onClick = { reload++ }, enabled = !busy, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Default.Refresh, "Refresh folder")
                    }
                }
                if (busy) {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                    Text(
                        if (sent != requestKey) "Waiting for the current command…" else if (filePath.isNotEmpty()) "Opening file…" else "Loading folder…",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall
                    )
                }
                if (error.isNotEmpty() && !busy) Failure(error, { reload++ }) {
                    a.prefs.edit().remove("lastError").apply()
                }
                if (filePath.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (error.isNotEmpty() && !busy) "File could not be opened" else "Opening file…", style = MaterialTheme.typography.titleMedium)
                        SelectionContainer { Text(filePath, style = MaterialTheme.typography.bodySmall) }
                        TextButton(onClick = ::closeFile, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to folder") }
                    }
                } else if (hasListing) {
                    LazyColumn(
                        modifier = Modifier.weight(1f), state = listState,
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        if (entries.isEmpty()) item {
                            Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.Folder, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(if (picking) "No folders here" else "This folder is empty", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    if (picking) "You can choose this folder, go up, or use a starting point above." else "Go up or use a starting point above to keep browsing.",
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        items(entries, key = { it.path }) { entry ->
                            ListItem(
                                headlineContent = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(if (entry.directory) "Folder" else "Open as text", style = MaterialTheme.typography.bodySmall) },
                                leadingContent = { Icon(if (entry.directory) Icons.Default.Folder else Icons.Default.Description, null) },
                                trailingContent = { Icon(Icons.Default.ChevronRight, null) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(enabled = !busy) {
                                    if (entry.directory) navigate(entry.path) else filePath = entry.path
                                }
                            )
                        }
                    }
                } else if (!busy && error.isEmpty()) {
                    Text("Opening folder…", Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    @Composable
    private fun Breadcrumbs(path: String, busy: Boolean, navigate: (String) -> Unit) {
        val crumbs = remember(path) {
            buildList {
                add(Crumb("/", "/"))
                var current = ""
                for (part in path.split('/').filter { it.isNotEmpty() }) {
                    current += "/$part"
                    add(Crumb(current, part))
                }
            }
        }
        val scroll = rememberScrollState()
        LaunchedEffect(path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            crumbs.forEachIndexed { index, crumb ->
                if (index > 0) Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp))
                TextButton(
                    onClick = { navigate(crumb.path) }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(crumb.name, color = if (crumb.path == path) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    private fun Failure(error: String, retry: (() -> Unit)?, dismiss: () -> Unit) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Request could not be completed", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    IconButton(onClick = dismiss, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Dismiss error") }
                }
                SelectionContainer(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                    Text(error, style = MaterialTheme.typography.bodySmall)
                }
                if (retry != null) TextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
            }
        }
    }

    private fun json(value: String): JSONObject = try { JSONObject(value) } catch (_: Exception) { JSONObject() }
}
