package dev.pocket.workbench

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** What uses space in the private runtime, with cleanup limited to rebuildable data. */
internal object StorageUi {
    private data class Item(val id: String, val label: String, val size: Long?, val group: String)

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable fun Screen(a: MainActivity, busy: Boolean, close: () -> Unit) {
        val revision = rememberPrefsRevision(a) { it == "storage:scan" || it == "lastError" }
        val scan = remember(revision) { jsonObject(a.prefs.getString("storage:scan", "")) }
        val context = a
        fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
        val items = remember(scan) {
            scan.optJSONArray("caches").objectList().map { Item(it.optString("id"), it.optString("label"), it.optLong("size"), "Caches") } +
                scan.optJSONArray("projects").objectList().flatMap { project ->
                    project.optJSONArray("items").objectList().map {
                        Item(it.optString("id"), it.optString("label"), if (it.isNull("size")) null else it.optLong("size"), project.optString("name"))
                    }
                }
        }
        var selected by remember(scan) { mutableStateOf(emptySet<String>()) }
        var confirm by remember { mutableStateOf(false) }
        BackHandler(onBack = close)
        LaunchedEffect(Unit) { if (scan.length() == 0 && !a.busy()) a.storageAction("scan", JSONObject()) }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Storage") },
                    navigationIcon = { IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                    actions = { Loading.BarAction(busy) { IconButton(onClick = { a.storageAction("scan", JSONObject()) }) { Icon(Icons.Default.Refresh, "Scan again") } } }
                )
            },
            bottomBar = {
                if (selected.isNotEmpty()) BottomAppBar {
                    val total = items.filter { it.id in selected }.sumOf { it.size ?: 0L }
                    Text("${selected.size} selected · ${bytes(total)}", Modifier.weight(1f).padding(start = 16.dp))
                    Button(onClick = { confirm = true }, enabled = !busy, modifier = Modifier.padding(end = 16.dp)) { Text("Clean") }
                }
            }
        ) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val disk = scan.optJSONObject("disk")
                if (disk != null) item {
                    val total = disk.optLong("total"); val free = disk.optLong("free")
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("${bytes(free)} free of ${bytes(total)}", style = MaterialTheme.typography.titleMedium)
                            LinearProgressIndicator(progress = { if (total > 0) 1f - free.toFloat() / total else 0f }, modifier = Modifier.fillMaxWidth())
                            Text("Workbench's Debian home uses ${bytes(scan.optLong("home"))}.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (scan.length() == 0 || (busy && items.isEmpty())) item { Loading.Placeholder("Measuring folders… this can take a minute.") }
                if (scan.has("error")) item { Text(scan.optString("error"), color = MaterialTheme.colorScheme.error) }
                val error = a.prefs.getString("lastError", "").orEmpty()
                if (error.isNotBlank()) item { Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                val result = scan.optJSONArray("cleaned").objectStrings()
                if (result.isNotEmpty()) item {
                    Text("Freed ${bytes(scan.optLong("freed"))}: " + result.joinToString(", "), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                scan.optJSONArray("failed").objectStrings().forEach { failure -> item { Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } }
                if (scan.length() > 0 && items.isEmpty() && !busy) item { Text("Nothing to clean. Caches and build folders under 1 MB are hidden.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items.groupBy { it.group }.forEach { (group, rows) ->
                    item(key = "group:$group") {
                        val project = scan.optJSONArray("projects").objectList().firstOrNull { it.optString("name") == group }
                        Text(if (project != null) "$group · ${bytes(project.optLong("size"))}" else group, Modifier.padding(top = 12.dp),
                            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    items(rows, key = { it.id }) { row ->
                        val checked = row.id in selected
                        ListItem(
                            headlineContent = { Text(row.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(row.size?.let { bytes(it) } ?: "Space shared with Git history", style = MaterialTheme.typography.bodySmall) },
                            trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { selected = if (checked) selected - row.id else selected + row.id }
                        )
                    }
                }
            }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Clean ${selected.size} item${if (selected.size == 1) "" else "s"}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Package caches download again when needed. Dependency and build folders come back with the project's install or build command.")
                    if (selected.any { it.startsWith("checkpoints:") }) Text("Removing undo checkpoints turns off Undo for earlier chat replies in that project.", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton(onClick = {
                confirm = false
                a.storageAction("clean", JSONObject().put("targets", JSONArray(selected.toList())))
            }) { Text("Clean") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
        )
    }

    private fun JSONArray?.objectStrings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
}
