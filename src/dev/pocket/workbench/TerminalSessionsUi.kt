package dev.pocket.workbench

import android.content.Intent
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
internal object TerminalSessionsUi {
    /** Starts a terminal: the local Debian shell or a saved SSH host. Shared by Home and this screen. */
    @Composable fun LaunchMenu(a: MainActivity, expanded: Boolean, onDismiss: () -> Unit, openSsh: () -> Unit) {
        DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
            DropdownMenuItem(text = { Text("Debian shell") }, leadingIcon = { Icon(Icons.Default.Terminal, null) }, onClick = { onDismiss(); a.terminal() })
            val hosts = SshUi.hosts(a)
            hosts.forEach { host ->
                DropdownMenuItem(text = { Text(SshUi.label(host)) }, leadingIcon = { Icon(Icons.Default.Dns, null) }, onClick = { onDismiss(); SshUi.connect(a, host) })
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(if (hosts.isEmpty()) "Add SSH host" else "SSH hosts") }, leadingIcon = { Icon(Icons.Default.Settings, null) }, onClick = { onDismiss(); openSsh() })
        }
    }

    @Composable fun Screen(a: MainActivity, openSsh: () -> Unit, close: () -> Unit) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "terminalRevision" || key == "ssh") revision++
            }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val sessions = remember(revision) { TerminalPane.activeSessions() }
        val nativeSessions = remember(revision) { NativeAgentSession.activeSessions() }
        val hosts = remember(revision) { SshUi.hosts(a) }
        var closeNativeKey by rememberSaveable { mutableStateOf<String?>(null) }
        var closeKey by rememberSaveable { mutableStateOf<String?>(null) }
        val transparent = ListItemDefaults.colors(containerColor = Color.Transparent)
        BackHandler(onBack = close)
        LaunchedEffect(Unit) { if (!a.prefs.contains("ssh") && !a.busy()) a.sshAction("status", org.json.JSONObject()) }
        Scaffold(topBar = {
            TopAppBar(title = { Text("Terminals") }, navigationIcon = {
                IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            })
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(vertical = 8.dp)) {
                item { Section("New") }
                item {
                    ListItem(headlineContent = { Text("Debian shell") }, leadingContent = { Icon(Icons.Default.Terminal, null) },
                        colors = transparent, modifier = Modifier.clickable { a.terminal() })
                }
                items(hosts, key = { "host:" + it.optString("id") }) { host ->
                    ListItem(headlineContent = { Text(SshUi.label(host)) }, supportingContent = { Text("SSH") },
                        leadingContent = { Icon(Icons.Default.Dns, null) }, colors = transparent,
                        modifier = Modifier.clickable { SshUi.connect(a, host) })
                }
                item {
                    ListItem(headlineContent = { Text(if (hosts.isEmpty()) "Add SSH host" else "Manage SSH hosts") },
                        leadingContent = { Icon(Icons.Default.Add, null) }, colors = transparent, modifier = Modifier.clickable(onClick = openSsh))
                }
                if (sessions.isNotEmpty() || nativeSessions.isNotEmpty()) item { Section("Open") }
                items(sessions, key = { it.key }) { session ->
                    ListItem(
                        headlineContent = { Text(session.title) },
                        supportingContent = when {
                            session.closing -> { { Text("Closing…") } }
                            session.chat -> { { Text("Chat terminal") } }
                            else -> null
                        },
                        leadingContent = { Icon(if (session.key.startsWith("command:ssh:")) Icons.Default.Dns else Icons.Default.Terminal, null) },
                        trailingContent = { IconButton(onClick = { closeKey = session.key }, enabled = !session.closing) { Icon(Icons.Default.Close, "Close ${session.title}") } },
                        colors = transparent,
                        modifier = Modifier.clickable(enabled = !session.closing) {
                            a.startActivity(Intent(a, TerminalActivity::class.java)
                                .putExtra("project", session.project).putExtra("sessionKey", session.key)
                                .putExtra("title", session.title).putExtra("requireExisting", true))
                        }
                    )
                }
                items(nativeSessions, key = { "native:${it.key}" }) { session ->
                    val title = when (session.engine) {
                        "omp" -> "omp"; "opencode" -> "OpenCode"; "codex" -> "Codex"
                        "claude" -> "Claude Code"; "gemini" -> "Antigravity"; else -> session.engine
                    }
                    ListItem(
                        headlineContent = { Text("$title · ${session.project.substringAfterLast('/')}") },
                        supportingContent = { Text(when { session.closing -> "Closing…"; session.busy -> "Responding"; else -> "Idle" }) },
                        leadingContent = { Icon(Icons.AutoMirrored.Filled.Chat, null) },
                        trailingContent = { IconButton(onClick = { closeNativeKey = session.key }, enabled = !session.closing) { Icon(Icons.Default.Close, "Close $title") } },
                        colors = transparent,
                        modifier = Modifier.clickable(enabled = !session.closing) {
                            a.prefs.edit().putString("project", session.project).putString("tab", "Chat")
                                .putString("engine:${session.project}", session.engine)
                                .remove("chatTerminalView:${session.project}").apply()
                            close()
                        }
                    )
                }
            }
        }
        val selected = sessions.firstOrNull { it.key == closeKey }
        if (selected != null) AlertDialog(
            onDismissRequest = { closeKey = null },
            title = { Text("Close ${selected.title}?") },
            text = { Text(if (selected.key == "command:tailscale:daemon") "Stops the Tailscale daemon. Your sign-in is kept."
                else "Ends this terminal and anything running in it.") },
            confirmButton = { TextButton(onClick = { TerminalPane.closeSession(selected.key); closeKey = null }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { closeKey = null }) { Text("Cancel") } }
        )
        val selectedNative = nativeSessions.firstOrNull { it.key == closeNativeKey }
        if (selectedNative != null) AlertDialog(
            onDismissRequest = { closeNativeKey = null },
            title = { Text("Close this chat CLI?") },
            text = { Text(if (selectedNative.busy) "This interrupts the current reply. The conversation is kept."
                else "The conversation is kept and resumes with your next message.") },
            confirmButton = { TextButton(onClick = {
                a.closeNativeAgent(selectedNative.project, selectedNative.engine) {}
                closeNativeKey = null
            }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { closeNativeKey = null }) { Text("Cancel") } }
        )
    }

    @Composable private fun Section(title: String) {
        Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}
