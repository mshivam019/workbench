package dev.pocket.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

/** Changes tab: staging (files and hunks), commit, remote sync and pull requests. */
internal object ChangesUi {
    private fun JSONObject.objects(name: String) = optJSONArray(name).objectList()
    private fun request(vararg values: Pair<String, Any>): JSONObject = JSONObject().apply { values.forEach { (k, v) -> put(k, v) } }

    /** The opened diff, or a newer copy of it refreshed by a hunk stage/unstage. */
    private fun currentDiff(a: MainActivity): JSONObject {
        val base = jsonObject(a.stored("workspace:diff"))
        if (!base.has("path")) return base
        return listOf("stage-hunk", "unstage-hunk").mapNotNull { jsonObject(a.stored("workspace:$it")).optJSONObject("fileDiff") }
            .filter { it.optString("path") == base.optString("path") && it.optBoolean("staged") == base.optBoolean("staged") && it.optDouble("at", 0.0) > base.optDouble("at", 0.0) }
            .maxByOrNull { it.optDouble("at", 0.0) } ?: base
    }

    @Composable fun Screen(a: MainActivity, project: String, state: JSONObject, busy: Boolean, publish: () -> Unit) {
        val revision = rememberPrefsRevision(a) { it == null || it == "pending" || it.startsWith("workspace:") }
        var selected by rememberSaveable(project) { mutableStateOf(false) }
        var commit by remember { mutableStateOf(false) }
        var message by rememberSaveable(project) { mutableStateOf(a.stored("commitDraft")) }
        var gitMode by rememberSaveable(project) { mutableStateOf("") }
        var pendingHunk by remember(project) { mutableIntStateOf(-1) }
        val staged = state.objects("staged"); val unstaged = state.objects("unstaged")
        val refreshFailed = !a.prefs.getString("lastError", "").isNullOrBlank()
        val diff = remember(revision, project) { currentDiff(a) }
        LaunchedEffect(busy) { if (!busy) pendingHunk = -1 }
        BackHandler(selected) { selected = false }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (selected) diff.optString("path", "Opening diff…") else "Source control", Modifier.weight(1f).padding(8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Loading.BarAction(busy) { IconButton(onClick = { a.workspace("changes", JSONObject()) }) { Icon(Icons.Default.Refresh, "Refresh changes") } }
            }
            if (selected) {
                val isStaged = diff.optBoolean("staged")
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (isStaged) "Staged diff" else "Working tree diff", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    FilledTonalButton(onClick = { val rows = if (isStaged) staged else unstaged; val row = rows.firstOrNull { it.optString("path") == diff.optString("path") }; if (row != null) { a.workspace(if (isStaged) "unstage" else "stage", request("paths" to row.getJSONArray("paths"))); selected = false } }, enabled = !busy && diff.has("path")) { Text(if (isStaged) "Unstage file" else "Stage file") }
                }
                val ids = diff.optJSONArray("hunkIds")
                val hunkIds = if (ids == null) emptyList() else (0 until ids.length()).map { ids.getString(it) }
                DiffPreview(diff.optString("diff"), Modifier.weight(1f), hunkIds, if (isStaged) "Unstage" else "Stage", busy, pendingHunk) { index ->
                    pendingHunk = index
                    a.workspace(if (isStaged) "unstage-hunk" else "stage-hunk", request("path" to diff.getString("path"), "hunk" to index, "id" to hunkIds[index]))
                }
            } else {
                GitActionsUi.Actions(a, project, state, busy, gitMode, { gitMode = it })
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                    listOf("Staged" to staged, "Changes" to unstaged).forEach { (title, rows) ->
                        if (rows.isEmpty()) return@forEach
                        item { Surface(color = MaterialTheme.colorScheme.surfaceContainer) { Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) { Text("$title · ${rows.size}", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge); TextButton(onClick = { a.workspace(if (title == "Staged") "unstage" else "stage", request("paths" to JSONArray(rows.flatMap { r -> val ps = r.getJSONArray("paths"); (0 until ps.length()).map { ps.getString(it) } }.distinct()))) }, enabled = rows.isNotEmpty() && !busy) { Text(if (title == "Staged") "Unstage all" else "Stage all") } } } }
                        items(rows, key = { title + it.getString("path") }) { row ->
                            ListItem(headlineContent = { Text(row.getString("path"), maxLines = 2) }, supportingContent = { Text(row.getString("status"), fontFamily = FontFamily.Monospace) }, leadingContent = { Icon(Icons.Default.Description, null) }, trailingContent = { IconButton(onClick = { a.workspace(if (title == "Staged") "unstage" else "stage", request("paths" to row.getJSONArray("paths"))) }, enabled = !busy) { Icon(if (title == "Staged") Icons.Default.RemoveCircleOutline else Icons.Default.AddCircleOutline, if (title == "Staged") "Unstage ${row.getString("path")}" else "Stage ${row.getString("path")}") } }, modifier = Modifier.clickable(enabled = !busy) { selected = true; a.save("workspace:diff", ""); a.workspace("diff", request("path" to row.getString("path"), "paths" to row.getJSONArray("paths"), "staged" to (title == "Staged"))) })
                        }
                    }
                    if (staged.isEmpty() && unstaged.isEmpty() && state.has("branch")) item {
                        Column(Modifier.fillParentMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
                            when {
                                busy -> Loading.Spinner()
                                refreshFailed -> {
                                    Icon(Icons.Default.History, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("Last saved status", style = MaterialTheme.typography.titleMedium)
                                    Text("Refresh to check for local edits.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                else -> {
                                    Icon(Icons.Default.CheckCircleOutline, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                                    Text("Working tree clean", style = MaterialTheme.typography.titleMedium)
                                    Text("No local edits to stage or commit.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (staged.isNotEmpty()) Button(onClick = { commit = true }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Commit · ${staged.size}")
                    } else Text(if (unstaged.isEmpty()) state.optString("branch") else "Stage files to commit",
                        Modifier.weight(1f).align(Alignment.CenterVertically).padding(start = 4.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.optJSONArray("remotes")?.length() == 0) FilledTonalButton(onClick = publish, enabled = !busy) { Text("Publish") }
                    else {
                        val ahead = state.optInt("ahead")
                        FilledTonalButton(onClick = { gitMode = "push" }, enabled = !busy && !state.optBoolean("detached") && state.optString("remote").isNotEmpty()) { Text(if (ahead > 0) "Push ↑$ahead" else "Push") }
                    }
                }
            }
        }
        if (commit) AlertDialog(onDismissRequest = { commit = false }, title = { Text("Commit ${staged.size} ${if (staged.size == 1) "file" else "files"}") }, text = { OutlinedTextField(message, { message = it; a.save("commitDraft", it) }, label = { Text("Message") }, minLines = 2) }, dismissButton = { TextButton(onClick = { commit = false }) { Text("Cancel") } }, confirmButton = { Button(onClick = { a.workspace("commit", request("message" to message)); commit = false }, enabled = message.isNotBlank() && !busy) { Text("Commit") } })
    }

    /** Unified diff rows. With [hunkIds] matching the diff's hunks, each hunk header offers [hunkLabel]. */
    @Composable fun DiffPreview(diff: String, modifier: Modifier, hunkIds: List<String> = emptyList(), hunkLabel: String = "",
                                busy: Boolean = false, pendingHunk: Int = -1, onHunk: ((Int) -> Unit)? = null) {
        val rows = remember(diff) { DiffLines.parse(diff) }
        val hunkIndex = remember(rows, hunkIds.isEmpty()) {
            if (hunkIds.isEmpty()) emptyList() else {
                var n = -1
                rows.map { if (it.kind == DiffLines.Kind.HUNK) ++n else n }
            }
        }
        val actionable = hunkIds.isNotEmpty() && hunkIds.size == hunkIndex.lastOrNull()?.plus(1)
        val dark = isSystemInDarkTheme()
        val addedBackground = if (dark) Color(0xff173b24) else Color(0xffdafbe1)
        val removedBackground = if (dark) Color(0xff4b2027) else Color(0xffffebe9)
        val addedForeground = if (dark) Color(0xffaff5b4) else Color(0xff116329)
        val removedForeground = if (dark) Color(0xffffdcd7) else Color(0xff82071e)
        key(diff) {
            LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp)) {
                if (rows.isEmpty()) item { Text("No textual changes.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                itemsIndexed(rows) { position, row ->
                    val hunk = row.kind == DiffLines.Kind.HUNK
                    val added = row.kind == DiffLines.Kind.ADD
                    val removed = row.kind == DiffLines.Kind.REMOVE
                    val background = when { added -> addedBackground; removed -> removedBackground; hunk -> MaterialTheme.colorScheme.surfaceContainerHigh; else -> Color.Transparent }
                    val foreground = when { added -> addedForeground; removed -> removedForeground; hunk -> MaterialTheme.colorScheme.primary; else -> MaterialTheme.colorScheme.onSurface }
                    if (hunk && actionable && onHunk != null) {
                        val index = hunkIndex[position]
                        Row(Modifier.fillMaxWidth().background(background).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            SelectionContainer(Modifier.weight(1f)) { Text(row.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = foreground, softWrap = true) }
                            if (busy && pendingHunk == index) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Loading.Spinner() }
                            else TextButton(onClick = { onHunk(index) }, enabled = !busy) { Text(hunkLabel) }
                        }
                    } else SelectionContainer {
                        Row(Modifier.fillMaxWidth().background(background).padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.Top) {
                            if (!hunk) {
                                Text(if (row.oldNo > 0) row.oldNo.toString() else "", Modifier.widthIn(min = 32.dp).padding(end = 6.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = foreground)
                                Text(if (row.newNo > 0) row.newNo.toString() else "", Modifier.widthIn(min = 32.dp).padding(end = 6.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = foreground)
                                Text(when { added -> "+"; removed -> "−"; else -> " " }, Modifier.width(16.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = foreground)
                            }
                            Text(row.text, Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = foreground, softWrap = true)
                        }
                    }
                }
            }
        }
    }
}
