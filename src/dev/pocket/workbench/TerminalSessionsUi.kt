package dev.pocket.workbench

import android.content.Intent
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
internal object TerminalSessionsUi {
    @Composable fun Screen(a: MainActivity, close: () -> Unit) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "terminalRevision") revision++
            }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val sessions = remember(revision) { TerminalPane.activeSessions() }
        val nativeSessions = remember(revision) { NativeAgentSession.activeSessions() }
        var closeNativeKey by rememberSaveable { mutableStateOf<String?>(null) }
        var closeKey by rememberSaveable { mutableStateOf<String?>(null) }
        BackHandler(onBack = close)
        Scaffold(topBar = {
            TopAppBar(title = { Text("Terminal sessions") }, navigationIcon = {
                IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            })
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text("Active terminals and resident chat CLIs owned by this app. SSH server controls and background command jobs are managed separately.", style = MaterialTheme.typography.bodySmall) }
                if (sessions.isEmpty() && nativeSessions.isEmpty()) item {
                    Text("No active sessions", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 24.dp))
                }
                items(sessions, key = { it.key }) { session ->
                    Card(Modifier.fillMaxWidth()) {
                        ListItem(
                            headlineContent = { Text(session.title) },
                            supportingContent = { Text(session.project + if (session.closing) "\nClosing…" else if (session.chat) "\nCLI chat" else "\nTerminal") },
                            leadingContent = { Icon(Icons.Default.Terminal, null) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                        )
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                a.startActivity(Intent(a, TerminalActivity::class.java)
                                    .putExtra("project", session.project).putExtra("sessionKey", session.key)
                                    .putExtra("title", session.title).putExtra("requireExisting", true))
                            }, enabled = !session.closing) { Icon(Icons.Default.OpenInFull, null); Spacer(Modifier.width(8.dp)); Text("Reopen") }
                            TextButton(onClick = { closeKey = session.key }, enabled = !session.closing) {
                                Icon(Icons.Default.Close, null); Spacer(Modifier.width(8.dp)); Text("Close session")
                            }
                        }
                    }
                }
                items(nativeSessions, key = { "native:${it.key}" }) { session ->
                    val title = when (session.engine) {
                        "omp" -> "omp"
                        "opencode" -> "OpenCode"
                        "codex" -> "Codex"
                        "claude" -> "Claude Code"
                        "gemini" -> "Antigravity"
                        else -> session.engine
                    }
                    Card(Modifier.fillMaxWidth()) {
                        ListItem(
                            headlineContent = { Text("$title · native chat") },
                            supportingContent = { Text(session.project + when {
                                session.closing -> "\nClosing…"
                                session.busy -> "\nResponding"
                                else -> "\nIdle · ready for the next message"
                            }) },
                            leadingContent = { Icon(Icons.Default.Terminal, null) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                        )
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                a.prefs.edit().putString("project", session.project).putString("tab", "Chat")
                                    .putString("engine:${session.project}", session.engine)
                                    .remove("chatTerminalView:${session.project}").apply()
                                close()
                            }, enabled = !session.closing) { Text("Open chat") }
                            TextButton(onClick = { closeNativeKey = session.key }, enabled = !session.closing) {
                                Icon(Icons.Default.Close, null); Spacer(Modifier.width(8.dp)); Text("Close session")
                            }
                        }
                    }
                }
            }
        }
        val selected = sessions.firstOrNull { it.key == closeKey }
        if (selected != null) AlertDialog(
            onDismissRequest = { closeKey = null },
            title = { Text("Close ${selected.title}?") },
            text = { Text(if (selected.key == "command:tailscale:daemon")
                "This stops the Workbench Tailscale daemon and its proxy connections. Its saved sign-in is preserved. Other terminal sessions stay open."
                else "This ends this terminal and its attached programs. An active reply or command may be interrupted. Saved conversation history and project files are not deleted. Other terminal sessions stay open.") },
            confirmButton = { TextButton(onClick = { TerminalPane.closeSession(selected.key); closeKey = null }) { Text("Close session") } },
            dismissButton = { TextButton(onClick = { closeKey = null }) { Text("Cancel") } }
        )
        val selectedNative = nativeSessions.firstOrNull { it.key == closeNativeKey }
        if (selectedNative != null) AlertDialog(
            onDismissRequest = { closeNativeKey = null },
            title = { Text("Close this chat CLI?") },
            text = { Text(if (selectedNative.busy)
                "This interrupts the active reply and closes its CLI process. Saved conversation history and attachments remain. Other sessions stay open."
                else "This closes the idle CLI process. Your saved conversation remains and can be resumed when you send another message. Other sessions stay open.") },
            confirmButton = { TextButton(onClick = {
                a.closeNativeAgent(selectedNative.project, selectedNative.engine) {}
                closeNativeKey = null
            }) { Text("Close session") } },
            dismissButton = { TextButton(onClick = { closeNativeKey = null }) { Text("Cancel") } }
        )
    }
}
