package dev.pocket.workbench

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Uses the phone's gh account; no repository token enters the Android UI. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
internal object GithubCloneUi {
    private const val resultKey = "workspace:github-repos:"
    @Composable fun Screen(a: MainActivity, busy: Boolean, close: () -> Unit) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val raw = remember(revision) { a.prefs.getString(resultKey, "") ?: "" }
        val error = remember(revision) { a.prefs.getString("lastError", "") ?: "" }
        val project = remember(revision) { a.project() }
        var query by rememberSaveable { mutableStateOf("") }
        var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
        var page by remember { mutableIntStateOf(0) }
        var more by remember { mutableStateOf(false) }
        var loadPage by remember { mutableIntStateOf(1) }
        var expectedPage by remember { mutableIntStateOf(1) }
        var selected by remember { mutableStateOf<JSONObject?>(null) }
        var folder by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(busy, loadPage) {
            if (!busy && loadPage > 0) {
                expectedPage = loadPage
                loadPage = 0
                a.workspace("github-repos", JSONObject().put("page", expectedPage))
            }
        }
        LaunchedEffect(raw) {
            val result = try { JSONObject(raw) } catch (_: Exception) { return@LaunchedEffect }
            if (result.optInt("page") != expectedPage) return@LaunchedEffect
            val values = result.optJSONArray("repositories") ?: return@LaunchedEffect
            val incoming = (0 until values.length()).map { values.getJSONObject(it) }
            page = expectedPage
            rows = (if (page == 1) incoming else rows + incoming).distinctBy { it.getString("fullName") }
            more = result.optBoolean("hasMore")
        }
        LaunchedEffect(project) { if (project.isNotEmpty()) close() }
        BackHandler { if (selected != null && !busy) selected = null else close() }
        Scaffold(modifier = Modifier.imePadding(), topBar = {
            TopAppBar(title = { Text("Clone from GitHub") }, navigationIcon = {
                IconButton(onClick = { if (selected != null && !busy) selected = null else close() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                }
            })
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Text("Uses GitHub CLI's signed-in phone account, including accessible private, organization and collaborator repositories.", style = MaterialTheme.typography.bodySmall)
                if (error.isNotEmpty()) {
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (selected == null) TextButton(onClick = { loadPage = if (page == 0) 1 else expectedPage }, enabled = !busy) { Text("Retry") }
                }
                val repository = selected
                if (repository != null) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(repository.getString("fullName"), style = MaterialTheme.typography.titleLarge)
                        Text("Downloads this repository into Workbench's private Debian filesystem. Existing folders are never overwritten.")
                        OutlinedTextField(folder, { folder = it }, label = { Text("Local folder name") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                        Text("/root/GitHub/${folder.trim()}", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            a.workspace("github-clone", JSONObject().put("fullName", repository.getString("fullName")).put("folder", folder.trim()))
                        }, enabled = !busy && folder.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Clone and open project") }
                        if (busy) Text("The clone continues if you leave this screen. It opens as a project when finished.", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    OutlinedTextField(query, { query = it }, label = { Text("Search loaded repositories") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                        val filtered = rows.filter { it.optString("fullName").contains(query.trim(), ignoreCase = true) || it.optString("description").contains(query.trim(), ignoreCase = true) }
                        items(filtered, key = { it.getString("fullName") }) { row ->
                            ListItem(headlineContent = { Text(row.getString("fullName")) }, supportingContent = {
                                Text((if (row.optBoolean("private")) "Private" else "Public") + row.optString("description").takeIf { it.isNotBlank() && it != "null" }?.let { " · $it" }.orEmpty())
                            }, modifier = Modifier.clickable(enabled = !busy && loadPage == 0) { selected = row; folder = row.getString("name") })
                        }
                        if (filtered.isEmpty() && !busy) item { Text(if (rows.isEmpty()) "No repositories loaded. Sign in to GitHub CLI in Tools if needed." else "No match in the loaded repositories.", Modifier.padding(vertical = 12.dp)) }
                        if (more) item { OutlinedButton(onClick = { loadPage = page + 1 }, enabled = !busy && loadPage == 0, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Load more repositories") } }
                        item { TextButton(onClick = { loadPage = 1 }, enabled = !busy && loadPage == 0) { Text("Refresh repositories") } }
                    }
                }
            }
        }
    }
}
