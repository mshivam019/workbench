package dev.pocket.workbench

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal object ChatSessionsUi {
    private data class Session(val id: String, val title: String, val updated: String, val current: Boolean)

    @Composable fun Dialog(a: MainActivity, engine: String, busy: Boolean, onDismiss: () -> Unit) {
        val project = a.project()
        val cacheKey = "chatSessions:$engine:$project"
        val errorKey = "chatSessionsError:$engine:$project"
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a, cacheKey, errorKey) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == cacheKey || key == errorKey || key == "pending" || key == "terminalRevision" || key == "chatHandoff:$project") revision++
            }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val cached = remember(revision, cacheKey) { runCatching { JSONObject(a.prefs.getString(cacheKey, "{}") ?: "{}") }.getOrDefault(JSONObject()) }
        val sessions = remember(cached) {
            val rows = cached.optJSONArray("sessions")
            val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            buildList {
                if (rows != null) for (n in 0 until rows.length()) {
                    val row = rows.optJSONObject(n) ?: continue
                    val id = row.optString("id")
                    if (id.isEmpty()) continue
                    val timestamp = row.optLong("updatedAt")
                    add(Session(id, row.optString("title").ifBlank { "Untitled conversation" }, if (timestamp > 0) format.format(Date(timestamp)) else "", row.optBoolean("current")))
                }
            }
        }
        val loading = remember(revision, engine, project) {
            val pending = a.prefs.getString("pending", "") ?: ""
            val job = runCatching { JSONObject(a.prefs.getString("job.$pending", "{}") ?: "{}") }.getOrDefault(JSONObject())
            pending.isNotEmpty() && job.optString("kind") == "chatSessions" && job.optString("engine") == engine && job.optString("project") == project
        }
        val error = remember(revision, errorKey) { a.prefs.getString(errorKey, "") ?: "" }
        val canChoose = !busy && !loading && a.canNewChat(engine)
        LaunchedEffect(a, engine, project) {
            if (!busy && System.currentTimeMillis() - cached.optLong("refreshedAt") > 30_000) a.listChatSessions(engine)
        }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Resume chat") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Saved $engine conversations in this project. Opening this list does not change the current chat.", style = MaterialTheme.typography.bodySmall)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (sessions.isEmpty() && !loading && error.isEmpty()) Text("No saved conversations found.")
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(sessions, key = { it.id }) { session ->
                            TextButton(onClick = { a.resumeChat(engine, session.id); onDismiss() }, enabled = canChoose, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(session.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                    if (session.current) Text("Current conversation", style = MaterialTheme.typography.labelSmall)
                                    if (session.updated.isNotEmpty()) Text(session.updated, style = MaterialTheme.typography.bodySmall)
                                    Text(session.id, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    Text("Resuming keeps your draft and model. The current chat is archived privately before switching; the CLI's saved history supplies the resumed messages.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
            dismissButton = { TextButton(onClick = { a.listChatSessions(engine) }, enabled = canChoose) { Text("Refresh") } }
        )
    }
}
