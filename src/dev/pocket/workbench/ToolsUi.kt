package dev.pocket.workbench

import android.content.SharedPreferences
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Optional downloads and per-user CLI accounts; credentials never enter Compose state. */
internal object ToolsUi {
    private fun parse(value: String?): JSONObject = try { JSONObject(value ?: "{}") } catch (_: Exception) { JSONObject() }
    private fun JSONObject.objects(name: String): List<JSONObject> = optJSONArray(name)?.let { values ->
        (0 until values.length()).mapNotNull { values.optJSONObject(it) }
    } ?: emptyList()

    private fun terminal(a: MainActivity, action: String, id: String, title: String) {
        // IDs originate only in this catalog. No credential, URL or user-supplied
        // shell text is passed in arguments. Parent retains one dedicated PTY/key.
        if (!id.matches(Regex("[a-z-]+"))) return
        a.terminalCommand("tools:$action:$id", title, "python3 /root/.local/share/workbench/tools.py terminal $action $id")
    }
    private fun statusCommand(id: String): String = when (id) {
        "codex" -> "codex login status"
        "claude" -> "claude auth status"
        "google-ai" -> "agy: Google account and plan"
        "gh" -> "gh auth status"
        "aws" -> "aws sts get-caller-identity"
        "omp" -> "omp usage --no-extensions"
        "git" -> "git config: commit identity"
        else -> "OpenCode startup diagnostics"
    }


    @OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
    @Composable fun Screen(a: MainActivity, busy: Boolean, close: () -> Unit) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            a.toolsScreenVisible = true
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "tools" || key == "lastError") revision++
            }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {
                a.toolsScreenVisible = false
                a.prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        val suggestedTool = remember { a.suggestedSetupTool }
        DisposableEffect(suggestedTool) {
            onDispose { if (a.suggestedSetupTool == suggestedTool) a.suggestedSetupTool = "" }
        }
        val data = remember(revision) { parse(a.prefs.getString("tools", "{}")) }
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
                        IconButton(onClick = { a.toolsAction("catalog", "") }, enabled = !busy) {
                            Icon(Icons.Default.Refresh, "Refresh installed tools")
                        }
                    }
                )
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Text("Optional tools, your own accounts", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "CLI tools run in Workbench's private Debian ARM64 environment, not Android root. Nothing downloads until you agree. Existing versions, settings and account stores are kept.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Sign-in and direct status/usage commands open dedicated native terminals, never your current shell. Refresh detects installed files and checks Workbench's Tailscale socket; it does not start daemons or every CLI. Account checks send no model prompt.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Background jobs", style = MaterialTheme.typography.titleMedium)
                                Text(RuntimePower.statusText(a), style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = { RuntimePower.showSettings(a) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Battery & notification settings")
                                }
                            }
                        }
                    }
                    if (suggestedTool.isNotBlank()) item {
                        val name = if (suggestedTool == "google-ai") "Antigravity" else tools.firstOrNull { it.optString("id") == suggestedTool }?.optString("name") ?: suggestedTool
                        Text("Suggested for this chat: $name. Install it or complete its sign-in below, then return to Chat and refresh its catalog.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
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
                    if (data.optString("message").isNotEmpty()) item {
                        Text(data.optString("message"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                "js-tooling" -> "You are explicitly approving a Bun prerelease for native lint, format and check. Its archive size, SHA-256 and revision are pinned. It runs only from Workbench's private toolchain; your global Bun and agent Bun are not replaced. Crash-report uploads are disabled. Missing Node.js/npm may be installed from signed Debian repositories; an older Debian Node.js may be upgraded to meet Node ≥20. Existing unrelated pnpm versions, accounts and shell/editor configuration are kept."
                                "tailscale" -> "Downloads the official Linux ARM64 CLI and daemon into private Debian storage and checks the archive SHA-256. Installation does not start the daemon or sign in. Workbench creates a separate phone node; it never imports your PC's keys or changes the Android Tailscale app."
                                else -> "Uses internet data and device storage. The public installer runs inside Debian as this user. No personal credentials are bundled. Existing installed tools are never upgraded automatically."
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

    @Composable private fun ToolCard(a: MainActivity, tool: JSONObject, busy: Boolean, install: () -> Unit) {
        val id = tool.optString("id")
        if (id == "tailscale") {
            TailscaleCard(a, tool, busy, install)
            return
        }
        val shared = id == "js-tooling"
        val installed = tool.optBoolean("installed")
        val name = if (id == "google-ai") "Antigravity" else tool.optString("name")
        val version = tool.optString("version")
        var expanded by rememberSaveable(id) { mutableStateOf(id == a.suggestedSetupTool) }
        var identityConsent by remember { mutableStateOf<JSONObject?>(null) }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, style = MaterialTheme.typography.titleLarge)
                Text(
                    when {
                        shared && tool.optString("health") == "unverified" -> "Shared setup not checked · optional"
                        shared && !installed -> "Setup incomplete · optional"
                        !installed -> "Not installed · optional"
                        tool.optString("health") == "detected" -> "Executable found · version not checked"
                        tool.optString("health") != "ready" -> "Executable found · version check unverified"
                        version.isNotEmpty() -> "Installed · $version"
                        else -> "Installed"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(tool.optString("description"), style = MaterialTheme.typography.bodyMedium)
                val versionChecked = tool.optLong("versionCheckedAt")
                if (versionChecked > 0) {
                    val checked = remember(versionChecked) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(versionChecked * 1000)) }
                    Text("Installation metadata last checked: $checked · refresh does not repeat this check", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (shared) {
                    tool.objects("components").forEach { component ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                (if (!component.optBoolean("checked", true)) "Not checked · " else if (component.optBoolean("ready")) "Last check ready · " else "Last check missing · ") + component.optString("name"),
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(component.optString("detail"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (installed) {
                    if (id != "omp" && !shared) AccountStatus(tool.optJSONObject("account") ?: JSONObject())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (id != "omp") {
                            OutlinedButton(
                                onClick = { a.toolsAction("status", id) }, enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text("Check status") }
                        }
                        if (id in listOf("omp", "opencode", "codex", "claude", "google-ai", "gh", "aws")) {
                            Button(
                                onClick = { terminal(a, "login", id, "$name sign-in") }, enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text("Sign in") }
                        }
                        if (id == "fzf" || id == "zoxide") {
                            Button(
                                onClick = { terminal(a, "shell", id, "Enhanced shell") }, enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text("Try in shell") }
                        }
                    }
                    if (shared) {
                        Button(
                            onClick = { terminal(a, "shell", id, "Shared JS/TS tooling") },
                            enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text("Open tooling shell") }
                        OutlinedButton(
                            onClick = { terminal(a, "inspect", id, "Shared language server configuration") },
                            enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text("Show editor configuration") }
                        Text("In the tooling shell, cd to any project and run wb-js lint, wb-js format-check, wb-js check or wb-js verify. wb-js format writes formatting changes.", style = MaterialTheme.typography.bodySmall)
                        Text("Direct shared command (no shell setup needed):", style = MaterialTheme.typography.labelLarge)
                        SelectionContainer {
                            Text("/root/.local/share/workbench/tooling/workbench-js lsp --stdio\n\n/root/.local/share/workbench/tooling/workbench-js verify", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (id == "omp") {
                        HorizontalDivider()
                        tool.objects("accounts").forEach { provider ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(provider.optString("name"), style = MaterialTheme.typography.titleSmall)
                                if (provider.optString("id") in listOf("omp-gemini", "omp-antigravity")) {
                                    Text(
                                        "OMP's upstream Google integration is separate from the official Antigravity CLI. A configured login is not proof that a Jio Google AI Pro plan permits this route. Gemini API keys use separate billing. For the documented consumer sign-in route, use Antigravity below.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                AccountStatus(provider)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { a.toolsAction("status", provider.optString("id")) }, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Check status") }
                                    TextButton(onClick = { terminal(a, "login", provider.optString("id"), provider.optString("name") + " sign-in") }, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Sign in") }
                                }
                                TextButton(onClick = { terminal(a, "inspect", provider.optString("id"), provider.optString("name") + " usage") }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text("Run provider usage in terminal")
                                }
                            }
                        }
                    }
                    if (id == "git") {
                        OutlinedButton(onClick = { a.toolsAction("git-identity-propose", "git") }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Get identity from phone's GitHub profile")
                        }
                        tool.optJSONObject("identityProposal")?.let { proposal ->
                            SelectionContainer {
                                Text("Proposed name: ${proposal.optString("name")}\nProposed email: ${proposal.optString("email")}", style = MaterialTheme.typography.bodyMedium)
                            }
                            Text("From this phone's signed-in github.com/${proposal.optString("login")} profile. Git configuration has not changed.", style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { identityConsent = proposal }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review & configure Git identity") }
                        }
                    }
                    if (id == "aws") {
                        TextButton(onClick = { terminal(a, "configure", id, "Configure AWS SSO") }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Set up IAM Identity Center") }
                    }
                    if (id == "opencode") {
                        Text("OpenCode 2 may take longer than its CLI's five-second plugin barrier on a cold start. Checks wait for this tool's own private startup; existing plugins and accounts are kept.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (id in listOf("omp", "opencode", "codex", "claude", "google-ai", "gh", "aws", "git")) {
                        TextButton(onClick = { terminal(a, "inspect", id, "$name private diagnostics") }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (id == "opencode") "Run OpenCode account status" else "Run ${statusCommand(id)}")
                        }
                    }
                } else {
                    Button(onClick = install, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Install $name") }
                    if (shared) {
                        OutlinedButton(onClick = { a.toolsAction("status", id) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Check setup status") }
                    }
                }
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (expanded) "Hide distribution details" else "Distribution details") }
                if (expanded) {
                    Text(tool.optString("distribution"), style = MaterialTheme.typography.bodySmall)
                    SelectionContainer { Text(tool.optString("source"), style = MaterialTheme.typography.bodySmall) }
                    if (id == "opencode") {
                        Text("Workbench waits for a private, authenticated OpenCode 2 server and checks the actual plugin inventory before running its native account command. A cold-start timeout alone is not a broken-plugin diagnosis. Private logs stay in Debian; no plugin, account store, session database or configuration is removed.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        identityConsent?.let { proposal ->
            AlertDialog(
                onDismissRequest = { identityConsent = null },
                title = { Text("Set this Git commit identity?") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Source: this phone's signed-in github.com/${proposal.optString("login")} profile.")
                        SelectionContainer { Text("Name: ${proposal.optString("name")}\nEmail: ${proposal.optString("email")}") }
                        if (proposal.optBoolean("nameFallback")) Text("This GitHub profile has no display name, so its account login is proposed as the commit name.", style = MaterialTheme.typography.bodySmall)
                        Text("Only confirming below sets both global user.name and user.email for this Debian user. Any existing global values stay unchanged until you confirm. Repository-specific overrides, other Git settings and remote credentials are kept. The email is GitHub's account-ID/login noreply address, not a copied personal email.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        identityConsent = null
                        a.toolsAction("git-identity-confirm", "git:" + proposal.optString("id"))
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Set this Git identity") }
                },
                dismissButton = { TextButton(onClick = { identityConsent = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep current identity") } }
            )
        }
    }

    @Composable private fun TailscaleCard(a: MainActivity, tool: JSONObject, busy: Boolean, install: () -> Unit) {
        val current = tool.optString("runtime") == "debian-userspace"
        val installed = current && tool.optBoolean("installed")
        val connection = if (current) tool.optString("connection") else ""
        val reachable = connection == "running" || connection == "needs_login"
        val owned = a.tailscaleDaemonOwned()
        val version = if (current) tool.optString("version") else ""
        var expanded by rememberSaveable { mutableStateOf(false) }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Tailscale · Debian userspace", style = MaterialTheme.typography.titleLarge)
                Text(
                    when {
                        !current -> "Runtime installation not checked"
                        !installed -> "Not installed · optional"
                        version.isNotEmpty() -> "Installed · $version"
                        else -> "Installed"
                    },
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary
                )
                Text("A separate phone node inside Workbench. The daemon stays off until you start it.", style = MaterialTheme.typography.bodyMedium)
                Text(
                    when (connection) {
                        "not_running" -> "Not running"
                        "needs_login" -> "Needs login · daemon reachable"
                        "running" -> "Running · signed in"
                        else -> "Status not verified"
                    },
                    style = MaterialTheme.typography.labelLarge
                )
                if (current) {
                    Text(tool.optString("connectionDetail", "Check status to query the private daemon socket."), style = MaterialTheme.typography.bodySmall)
                    val hostname = tool.optString("hostname")
                    val configuredHostname = tool.optString("configuredHostname")
                    if (hostname.isNotEmpty()) Text("Host: $hostname", style = MaterialTheme.typography.bodySmall)
                    else if (configuredHostname.isNotEmpty()) Text("Requested host name: $configuredHostname · actual host not checked", style = MaterialTheme.typography.bodySmall)
                }
                if (!installed) {
                    Button(onClick = install, enabled = !busy && current, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Install Debian Tailscale") }
                } else {
                    Button(
                        onClick = { a.terminalCommand("tailscale:daemon", "Tailscale daemon", "exec python3 /root/.local/share/workbench/tailscale.py serve") },
                        enabled = !busy && (owned || connection == "not_running"),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(if (owned) "Reopen daemon terminal" else "Start daemon") }
                    if (owned) {
                        OutlinedButton(onClick = { a.stopTailscaleDaemon() }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Stop daemon") }
                    } else if (reachable) {
                        Text("The private socket is reachable, but Workbench has no owned terminal to stop. Other processes will not be killed.", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(
                        onClick = { a.terminalCommand("tailscale:login", "Tailscale sign-in", "exec python3 /root/.local/share/workbench/tailscale.py login") },
                        enabled = !busy && reachable,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Open sign-in terminal") }
                    Text("Sign in with your existing Tailscale account to add this phone as a fresh node. Open the link from that private terminal in your browser; PC keys are never copied.", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { a.toolsAction("status", "tailscale") }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Check daemon status") }
                Text("Status comes from Workbench's private daemon socket. Check again after starting, signing in or ending a session.", style = MaterialTheme.typography.bodySmall)
                Text("SOCKS5 and HTTP proxies listen only on 127.0.0.1:1055. Configure each client to use the proxy; Workbench does not change global proxy settings. There is no LAN listener or transparent kernel VPN.", style = MaterialTheme.typography.bodySmall)
                Text("Node identity stays in private Debian storage across daemon stops and APK updates. Back keeps the daemon terminal alive while the app process lives. Android may stop it with the screen off or under memory pressure; it does not start automatically.", style = MaterialTheme.typography.bodySmall)
                Text("This does not open, disconnect or change the Android Tailscale app.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (expanded) "Hide distribution details" else "Distribution details") }
                if (expanded) {
                    Text(tool.optString("distribution"), style = MaterialTheme.typography.bodySmall)
                    SelectionContainer { Text(tool.optString("source"), style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }

    @Composable private fun AccountStatus(value: JSONObject) {
        val label = when (value.optString("state")) {
            "verified_metadata" -> "Metadata verified · no inference test"
            "configured_unverified" -> "Configured · live access unverified"
            "missing" -> "Not configured in this CLI context"
            "plugin_activation_blocked" -> "Plugin activation blocked · account unknown"
            "not_required" -> "No account required"
            "not_installed" -> "CLI not installed"
            "unverified" -> "Account unverified"
            else -> "Account not checked"
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val previous = value.optBoolean("cached") && value.optString("state") !in listOf("not_checked", "not_installed")
            Text((if (previous) "Previous check · " else "") + label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(value.optString("detail", "No account check has run."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val checked = value.optLong("checkedAt")
            if (checked > 0 && value.optString("state") !in listOf("not_checked", "not_installed")) {
                val time = remember(checked) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(checked * 1000)) }
                Text("Last checked $time · check again after sign-in", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
