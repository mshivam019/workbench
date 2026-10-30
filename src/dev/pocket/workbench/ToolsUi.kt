package dev.pocket.workbench

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Optional downloads and per-user CLI accounts; credentials never enter Compose state. */
internal object ToolsUi {
    private fun JSONObject.objects(name: String): List<JSONObject> = optJSONArray(name).objectList()

    private fun terminal(a: MainActivity, action: String, id: String, title: String) {
        // IDs originate only in this catalog. No credential, URL or user-supplied
        // shell text is passed in arguments. Parent retains one dedicated PTY/key.
        if (!id.matches(Regex("[a-z-]+"))) return
        BiometricGate.require(a, title) {
            a.terminalCommand("tools:$action:$id", title, "python3 /root/.local/share/workbench/tools.py terminal $action $id")
        }
    }


    @OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
    @Composable fun Screen(a: MainActivity, busy: Boolean, close: () -> Unit) {
        val revision = rememberPrefsRevision(a) { it == "tools" || it == "lastError" }
        DisposableEffect(a) {
            a.toolsScreenVisible = true
            onDispose { a.toolsScreenVisible = false }
        }
        val suggestedTool = remember { a.suggestedSetupTool }
        DisposableEffect(suggestedTool) {
            onDispose { if (a.suggestedSetupTool == suggestedTool) a.suggestedSetupTool = "" }
        }
        val data = remember(revision) { jsonObject(a.prefs.getString("tools", "{}")) }
        val tools = data.objects("tools").sortedBy { it.optString("id") != suggestedTool }
        var consent by remember { mutableStateOf<JSONObject?>(null) }
        BackHandler(onBack = close)
        LaunchedEffect(Unit) { if (!a.busy()) a.toolsAction("catalog", "") }
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(
                    title = { Text("Tools & accounts") },
                    navigationIcon = { IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                    actions = {
                        Loading.BarAction(busy) {
                            IconButton(onClick = { a.toolsAction("catalog", "") }) { Icon(Icons.Default.Refresh, "Refresh installed tools") }
                        }
                    }
                )
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Background jobs", style = MaterialTheme.typography.titleMedium)
                                    Text(RuntimePower.statusText(a), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { RuntimePower.showSettings(a) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Settings") }
                            }
                        }
                    }
                    item { DiagnosticsRow(a) }
                    if (suggestedTool.isNotBlank()) item {
                        val name = if (suggestedTool == "google-ai") "Antigravity" else tools.firstOrNull { it.optString("id") == suggestedTool }?.optString("name") ?: suggestedTool
                        Text("Set up $name to use it in chat.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    val error = a.prefs.getString("lastError", "") ?: ""
                    if (error.isNotEmpty()) item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                            SelectionContainer(Modifier.padding(16.dp)) { Text(error, color = MaterialTheme.colorScheme.onErrorContainer) }
                        }
                    }
                    if (tools.isEmpty()) item {
                        OutlinedButton(onClick = { a.toolsAction("catalog", "") }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Detect installed tools")
                        }
                    }
                    items(tools, key = { it.optString("id") }) { tool ->
                        ToolCard(a, tool, busy) { consent = tool }
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
        consent?.let { tool ->
            AlertDialog(
                onDismissRequest = { consent = null },
                title = { Text("Download ${if (tool.optString("id") == "google-ai") "Antigravity" else tool.optString("name")}?") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(tool.optString("download"))
                        Text(tool.optString("distribution"), style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer { Text(tool.optString("source"), style = MaterialTheme.typography.bodySmall) }
                        Text(
                            when (tool.optString("id")) {
                                "js-tooling" -> "Installs a pinned Bun build for lint, format and checks in Workbench's private toolchain. Node.js may be installed from Debian."
                                "tailscale" -> "Downloads the official Tailscale CLI and daemon. Nothing starts or signs in until you choose."
                                else -> "Runs the official installer inside Debian. Uses data and storage."
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        consent = null
                        a.toolsAction("install-consented", tool.optString("id"))
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Agree & download") }
                },
                dismissButton = { TextButton(onClick = { consent = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Not now") } }
            )
        }
    }

    private fun accountLabel(value: JSONObject?): String = when (value?.optString("state")) {
        "verified_metadata", "configured_unverified" -> "Signed in"
        "missing" -> "Not signed in"
        else -> ""
    }

    /** Lifecycle and crash records hold no prompts, commands or terminal text, so they are safe to copy for a bug report. */
    @Composable private fun DiagnosticsRow(a: MainActivity) {
        val scope = rememberCoroutineScope()
        var copying by remember { mutableStateOf(false) }
        val crash by produceState<Long?>(null) { value = withContext(Dispatchers.IO) { AppLog.lastCrash() } }
        val status = when (val time = crash) {
            null -> ""
            0L -> "No crashes"
            else -> "Last crash " + DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        }
        ToolRow("Diagnostics", status, action = {
            Loading.BarAction(copying) {
                TextButton(onClick = {
                    copying = true
                    scope.launch {
                        val log = withContext(Dispatchers.IO) { AppLog.recent(200).joinToString("\n") }
                        a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Workbench diagnostics", log.ifEmpty { "No diagnostic records" }))
                        copying = false
                    }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy") }
            }
        })
    }
    @Composable private fun ToolRow(name: String, status: String, action: @Composable () -> Unit, extra: @Composable ColumnScope.() -> Unit = {}) {
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleMedium)
                        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    action()
                }
                extra()
            }
        }
    }

    @Composable private fun ToolCard(a: MainActivity, tool: JSONObject, busy: Boolean, install: () -> Unit) {
        val id = tool.optString("id")
        if (id == "tailscale") {
            TailscaleCard(a, tool, busy, install)
            return
        }
        val installed = tool.optBoolean("installed")
        val name = if (id == "google-ai") "Antigravity" else tool.optString("name")
        val status = when {
            !installed -> "Not installed"
            id == "js-tooling" -> if (tool.objects("components").all { it.optBoolean("ready") }) "Ready" else "Incomplete"
            else -> listOf(tool.optString("version"), accountLabel(tool.optJSONObject("account"))).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Installed" }
        }
        val signIn = id in listOf("opencode", "codex", "claude", "google-ai", "gh", "aws")
        var identityConsent by remember { mutableStateOf<JSONObject?>(null) }
        ToolRow(name, status, action = {
            if (!installed) FilledTonalButton(onClick = install, enabled = !busy) { Text("Install") }
            else if (signIn) OutlinedButton(onClick = { terminal(a, "login", id, "$name sign-in") }, enabled = !busy) { Text("Sign in") }
            else if (id == "git") TextButton(onClick = { a.toolsAction("git-identity-propose", "git") }, enabled = !busy) { Text("Set identity") }
        }) {
            if (installed && id == "omp") tool.objects("accounts").forEach { provider ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(provider.optString("name").substringBefore(" · "), style = MaterialTheme.typography.bodyMedium)
                        accountLabel(provider).takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    TextButton(onClick = { terminal(a, "login", provider.optString("id"), provider.optString("name") + " sign-in") }, enabled = !busy) { Text("Sign in") }
                }
            }
            if (installed && id == "git") tool.optJSONObject("identityProposal")?.let { proposal ->
                Button(onClick = { identityConsent = proposal }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Use ${proposal.optString("name")}") }
            }
        }
        identityConsent?.let { proposal ->
            AlertDialog(
                onDismissRequest = { identityConsent = null },
                title = { Text("Set Git identity?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SelectionContainer { Text("${proposal.optString("name")}\n${proposal.optString("email")}") }
                        Text("From github.com/${proposal.optString("login")}. Sets Debian's global Git name and email.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        identityConsent = null
                        a.toolsAction("git-identity-confirm", "git:" + proposal.optString("id"))
                    }, enabled = !busy) { Text("Set identity") }
                },
                dismissButton = { TextButton(onClick = { identityConsent = null }) { Text("Cancel") } }
            )
        }
    }

    @Composable private fun TailscaleCard(a: MainActivity, tool: JSONObject, busy: Boolean, install: () -> Unit) {
        val current = tool.optString("runtime") == "debian-userspace"
        val installed = current && tool.optBoolean("installed")
        val connection = if (current) tool.optString("connection") else ""
        val owned = a.tailscaleDaemonOwned()
        val status = when {
            !installed -> "Not installed"
            connection == "running" -> listOf("Connected", tool.optString("hostname")).filter { it.isNotEmpty() }.joinToString(" · ")
            connection == "needs_login" -> "Needs sign-in"
            owned -> "Starting…"
            else -> "Stopped"
        }
        ToolRow("Tailscale", status, action = {
            when {
                !installed -> FilledTonalButton(onClick = install, enabled = !busy && current) { Text("Install") }
                connection == "needs_login" -> OutlinedButton(onClick = {
                    BiometricGate.require(a, "Tailscale sign-in") { a.terminalCommand("tailscale:login", "Tailscale sign-in", "exec python3 /root/.local/share/workbench/tailscale.py login") }
                }, enabled = !busy) { Text("Sign in") }
                owned -> OutlinedButton(onClick = { a.stopTailscaleDaemon() }, enabled = !busy) { Text("Stop") }
                else -> OutlinedButton(onClick = { a.terminalCommand("tailscale:daemon", "Tailscale daemon", "exec python3 /root/.local/share/workbench/tailscale.py serve") }, enabled = !busy) { Text("Start") }
            }
        }) {
            if (connection == "running") Text("Proxy on 127.0.0.1:1055", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (connection == "needs_login" && owned) TextButton(onClick = { a.stopTailscaleDaemon() }, enabled = !busy) { Text("Stop daemon") }
        }
    }
}
