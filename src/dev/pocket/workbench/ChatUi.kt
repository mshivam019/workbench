package dev.pocket.workbench

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Project-scoped chat. Model choices come only from the selected CLI's native catalog. */
internal object ChatUi {
    private val engines = listOf(
        "omp" to "omp", "opencode" to "OpenCode", "codex" to "Codex",
        "claude" to "Claude Code", "gemini" to "Antigravity"
    )
    private fun obj(value: String?): JSONObject = runCatching { JSONObject(value ?: "") }.getOrDefault(JSONObject())
    private fun rows(value: JSONArray?): List<JSONObject> = value?.let { array ->
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    } ?: emptyList()
    private fun messages(value: String) = rows(runCatching { JSONArray(value) }.getOrNull())
    private fun engineName(id: String) = engines.firstOrNull { it.first == id }?.second ?: id
    private fun pending(a: MainActivity) = obj(a.prefs.getString("job." + a.prefs.getString("pending", ""), "{}"))

    private data class ModelRow(val provider: String, val id: String, val name: String, val available: Boolean, val auth: String, val thinkingLevels: List<String>, val defaultThinkingLevel: String?)
    private fun models(catalog: JSONObject): List<ModelRow> = rows(catalog.optJSONArray("providers")).flatMap { provider ->
        rows(provider.optJSONArray("models")).mapNotNull { model ->
            val id = model.optString("selectionId", model.optString("id"))
            if (id.isBlank()) null else ModelRow(
                provider.optString("name", provider.optString("id")), id,
                model.optString("name", id),
                provider.optBoolean("available", true) && model.optBoolean("available", true),
                model.optString("authState", provider.optString("authState")),
                model.optJSONArray("thinkingLevels")?.let { values ->
                    (0 until values.length()).mapNotNull { values.optString(it).takeIf(String::isNotBlank) }.distinct()
                } ?: emptyList(),
                model.optString("defaultThinkingLevel").takeIf { it.isNotBlank() && it != "null" }
            )
        }
    }.distinctBy { it.id }

    private fun setupMessage(engine: String, result: JSONObject): String {
        val error = result.optString("error")
        if (result.optBoolean("ok") && !result.optBoolean("available", true)) {
            return "Install ${engineName(engine)} in Tools, then complete its sign-in to choose a model."
        }
        val signIn = result.optString("setupRequired") in listOf("sign_in", "signin", "login") ||
            (engine == "gemini" && (error.contains("sign-in", true) || error.contains("sign in", true) || error.contains("Google-account", true)))
        if (signIn) return "${engineName(engine)} sign-in required. Open Tools and sign in to its own account, then refresh this catalog."
        return if (result.optString("setupRequired").isNotBlank() && result.optString("setupRequired") != "false")
            result.optString("detail").ifBlank { error }.ifBlank { "Set up ${engineName(engine)} in Tools, then refresh this catalog." }
        else ""
    }

    @Composable fun Screen(a: MainActivity, busy: Boolean, onTools: () -> Unit) {
        val project = a.project()
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        @Suppress("UNUSED_VARIABLE") val observed = revision
        val inventoryRaw = a.prefs.getString("engineInventory", "") ?: ""
        val inventory = remember(inventoryRaw) { obj(inventoryRaw) }
        val inventoryKnown = inventory.optBoolean("ok") && inventory.optJSONArray("engines") != null
        val inventoryDirty = a.prefs.getBoolean("engineInventoryDirty", false)
        val installedIds = remember(inventoryRaw) {
            inventory.optJSONArray("engines")?.let { values ->
                (0 until values.length()).map { values.optString(it) }.toSet()
            } ?: emptySet()
        }
        val installedEngines = engines.filter { it.first in installedIds }
        val engine = a.stored("engine").takeIf { id -> engines.any { it.first == id } } ?: ""
        val engineInstalled = inventoryKnown && !inventoryDirty && engine in installedIds
        var inventoryRequested by remember { mutableStateOf(false) }
        var inventoryRefreshRequested by remember { mutableStateOf(false) }
        var catalogRefreshRequested by remember(project) { mutableStateOf(false) }
        val refresh = { inventoryRefreshRequested = true; catalogRefreshRequested = true }
        val selectedModel = a.stored("model:$engine")
        var chooser by rememberSaveable(project) { mutableStateOf(false) }
        var resumeChooser by rememberSaveable(project, engine) { mutableStateOf(false) }
        var terminalConfirm by remember(project, engine) { mutableStateOf(false) }
        val terminalActive = a.chatTerminalActive()
        val selectedTerminalActive = TerminalPane.hasLiveSession(TerminalPane.chatKey(project, engine))
        val terminalMode = a.chatTerminalVisible(engine) || selectedTerminalActive
        val handoff = a.chatHandoffActive()
        val historyReady = a.chatHistoryReady(engine)
        val syncError = a.chatSyncError(engine)
        var syncInitialized by remember(project, engine) { mutableStateOf(false) }
        BackHandler(terminalMode) { a.returnToNativeChat(engine) }
        var prompt by rememberSaveable(project) { mutableStateOf(a.stored("prompt")) }
        val resumeCommand = prompt.trim() == "/resume"
        val attachments = ChatAttachments.draft(a, project)
        val copyingAttachments = ChatAttachments.isCopying(a, project)
        val enteredAt = remember(project) { System.currentTimeMillis() }
        var requestedEngines by remember(project) { mutableStateOf(emptySet<String>()) }
        val catalogRaw = a.cachedModelCatalog(engine)
        val attemptRaw = a.latestModelCatalog(engine)
        val catalog = remember(catalogRaw, engine, project) {
            obj(catalogRaw).takeIf { it.optString("engine") == engine && it.optString("project") == project } ?: JSONObject()
        }
        val needsCapabilityRefresh = remember(catalog) {
            rows(catalog.optJSONArray("providers")).any { provider ->
                rows(provider.optJSONArray("models")).any { !it.has("thinkingLevels") }
            }
        }
        val attempt = remember(attemptRaw, engine, project) {
            obj(attemptRaw).takeIf { it.optString("engine") == engine && it.optString("project") == project } ?: JSONObject()
        }
        val setup = when {
            inventoryKnown && !inventoryDirty && engine.isNotBlank() && !engineInstalled -> "Saved ${engineName(engine)} CLI is no longer installed. Choose an installed CLI or reinstall it in Tools."
            inventoryKnown && !inventoryDirty && installedEngines.isEmpty() -> "No supported CLI is installed. Open Tools to install one."
            else -> setupMessage(engine, attempt)
        }
        val refreshError = if (attempt.length() > 0 && !attempt.optBoolean("ok")) attempt.optString("error") else ""
        val cached = catalog.length() > 0 && (catalog.optLong("refreshedAt") <= enteredAt || refreshError.isNotBlank() || setup.isNotBlank())
        val catalogStatus = if (catalog.length() > 0) {
            val time = catalog.optLong("refreshedAt")
            (if (cached) "Cached catalog" else "Catalog refreshed") +
                if (time > 0) " · " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(time)) else ""
        } else ""
        val modelRows = remember(catalog) { models(catalog) }
        val available = engineInstalled && catalog.optBoolean("ok") && catalog.optBoolean("available", true) && setup.isBlank()
        val choice = modelRows.firstOrNull { it.id == selectedModel && it.available }
        val thinkingLevels = choice?.thinkingLevels ?: emptyList()
        val thinkingPreference = a.stored("thinking:$engine:$selectedModel")
        val thinkingLevel = thinkingPreference.takeIf { it in thinkingLevels } ?: ""
        val defaultThinkingLevel = choice?.defaultThinkingLevel?.takeIf { it in thinkingLevels }
        var thinkingChooser by remember(engine, selectedModel) { mutableStateOf(false) }
        val openSetup = {
            a.suggestedSetupTool = attempt.optString("setupTool", if (engine == "gemini") "google-ai" else engine)
            onTools()
        }
        val job = pending(a)
        val running = job.optString("kind") == "chat" && job.optString("project") == project && !job.optBoolean("finished", true)
        val loadingCatalog = job.optString("kind") == "providers" && job.optString("project") == project && job.optString("engine") == engine && !job.optBoolean("finished", true)
        val loadingInventory = job.optString("kind") == "engines" && !job.optBoolean("finished", true)
        val syncing = job.optString("kind") == "chatSync" && job.optString("project") == project && job.optString("engine") == engine && !job.optBoolean("finished", true)
        val inventoryError = a.prefs.getString("engineInventoryError", "") ?: ""
        val inventoryMessage = when {
            loadingInventory -> "Detecting installed CLIs…"
            inventoryError.isNotBlank() -> "Installed CLI refresh failed: $inventoryError"
            !inventoryKnown -> "Refresh to detect installed CLIs."
            inventoryDirty -> "Installed CLI list needs refreshing."
            else -> ""
        }
        val historyRaw = a.stored("chatMessages")
        val history = remember(historyRaw, engine) { messages(historyRaw).filter { it.optString("engine") == engine } }
        val legacy = if (engine == "omp") a.stored("chat") else ""
        val storedPrompt = a.stored("prompt")
        LaunchedEffect(storedPrompt) { if (storedPrompt.isEmpty()) prompt = "" }
        LaunchedEffect(project) {
            // The old unrestricted model preference belonged only to omp.
            if (a.stored("model:omp").isBlank() && a.stored("model").isNotBlank()) a.save("model:omp", a.stored("model"))
        }
        LaunchedEffect(project, engine) {
            syncInitialized = true
        }
        LaunchedEffect(syncInitialized, engineInstalled, busy, terminalMode, handoff, historyReady, syncError) {
            if (syncInitialized && engineInstalled && !busy && !terminalMode && !handoff && !historyReady && syncError.isBlank()) a.syncChat(engine)
        }
        LaunchedEffect(engine, busy, catalogRaw, inventoryRaw, inventoryDirty, requestedEngines, inventoryRequested, inventoryRefreshRequested, catalogRefreshRequested) {
            if (!a.busy()) {
                if (inventoryRefreshRequested || (!inventoryRequested && (!inventoryKnown || inventoryDirty))) {
                    inventoryRequested = true
                    inventoryRefreshRequested = false
                    a.refreshEngineInventory()
                } else if (engineInstalled && (catalogRefreshRequested || (catalog.length() == 0 && engine !in requestedEngines))) {
                    requestedEngines = requestedEngines + engine
                    catalogRefreshRequested = false
                    a.modelCatalog(engine)
                } else if (inventoryKnown && !inventoryDirty && !engineInstalled) {
                    catalogRefreshRequested = false
                }
            }
        }
        val list = rememberLazyListState()
        val dragged by list.interactionSource.collectIsDraggedAsState()
        val threshold = with(LocalDensity.current) { 96.dp.roundToPx() }
        val nearBottom by remember(list, threshold) { derivedStateOf {
            val layout = list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            last == null || (last.index == layout.totalItemsCount - 1 && last.offset + last.size <= layout.viewportEndOffset + threshold)
        } }
        var follow by rememberSaveable(project) { mutableStateOf(true) }
        var userScroll by remember(project) { mutableStateOf(false) }
        LaunchedEffect(dragged, list.isScrollInProgress, nearBottom) {
            if (dragged) { userScroll = true; follow = nearBottom }
            if (userScroll && !list.isScrollInProgress) { follow = nearBottom; userScroll = false }
        }
        var layoutRevision by remember { mutableIntStateOf(0) }
        val itemCount = history.size + (if (legacy.isNotBlank()) 1 else 0) + (if (history.isEmpty() && legacy.isBlank()) 1 else 0)
        LaunchedEffect(historyRaw, layoutRevision, itemCount, follow) {
            if (follow && !userScroll && !list.isScrollInProgress && itemCount > 0) {
                delay(32)
                if (follow && !userScroll && !list.isScrollInProgress) {
                    val lastIndex = itemCount - 1
                    if (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index != lastIndex) list.scrollToItem(lastIndex)
                    val last = list.layoutInfo.visibleItemsInfo.lastOrNull()
                    if (last != null && last.index == lastIndex) {
                        val remaining = last.offset + last.size - list.layoutInfo.viewportEndOffset
                        if (remaining > 0) list.scrollBy(remaining.toFloat())
                    }
                }
            }
        }
        var link by remember { mutableStateOf<String?>(null) }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(selected = !terminalMode, onClick = { if (terminalMode) a.returnToNativeChat(engine) }, enabled = !handoff && !syncing && (!busy || running), label = { Text("Native chat") })
                FilterChip(
                    selected = terminalMode,
                    onClick = {
                        if (a.canStartChatTerminal(engine)) {
                            if (selectedTerminalActive) a.openChatTerminal(engine, selectedModel, thinkingLevel) else terminalConfirm = true
                        }
                    },
                    enabled = !handoff && !syncing && (!busy || running) && (selectedTerminalActive || (!terminalActive && available && choice != null)),
                    label = { Text("Terminal") }, leadingIcon = { Icon(Icons.Default.Terminal, null) }
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { resumeChooser = true }, enabled = engineInstalled && !busy && !handoff) {
                    Icon(Icons.Default.History, "Resume conversation")
                }
                IconButton(onClick = { a.newChat(engine) }, enabled = engineInstalled && a.canNewChat(engine)) {
                    Icon(Icons.Default.AddComment, "New chat")
                }
            }
            if (handoff || syncing) Text(
                if (running) "Waiting for the native reply before switching to the same CLI conversation…"
                else if (terminalMode) "Waiting for the CLI to exit before syncing this conversation…"
                else "Syncing this CLI's conversation…",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (syncError.isNotBlank() && !terminalMode) Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Text(syncError, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { a.syncChat(engine) }, enabled = !busy && !handoff) { Text("Retry sync") }
            }
            if (terminalMode) {
                key(project, engine) {
                    AndroidView(
                        factory = { context ->
                            TerminalPane(
                                context, project, TerminalPane.chatKey(project, engine),
                                "${engineName(engine)} · ${project.substringAfterLast('/')}",
                                a.chatTerminalCommand(engine), true, null,
                                { a.chatTerminalEnded(project, engine) }
                            )
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                }
            } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    if (legacy.isNotBlank()) item(key = "legacy") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Earlier conversation · read-only", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer { Text(legacy, style = MaterialTheme.typography.bodyMedium) }
                            HorizontalDivider()
                        }
                    }
                    if (history.isEmpty() && legacy.isBlank()) item(key = "empty") {
                        Column(Modifier.padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Default.Forum, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("What are we working on?", style = MaterialTheme.typography.headlineSmall)
                            Text("Choose a CLI and one of its models, then review the agent's changes before committing.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(history, key = { it.optString("id") }) { message ->
                        Message(message, onSize = { layoutRevision++ }, onLink = { link = it })
                    }
                }
                if (!follow && history.isNotEmpty()) FilledTonalIconButton(
                    onClick = { follow = true; layoutRevision++ },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                ) { Icon(Icons.Default.ArrowDownward, "Jump to latest message") }
            }
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (!loadingCatalog && (setup.isNotBlank() || refreshError.isNotBlank())) {
                        TextButton(onClick = { chooser = true }) {
                            Text(setup.ifBlank { "Refresh failed · view details" }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    AttachmentsUi.Composer(a, project, attachments, copyingAttachments, !busy && !handoff && !terminalActive)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                        IconButton(
                            onClick = { ChatAttachments.pick(a) },
                            enabled = !busy && !handoff && !terminalActive && !copyingAttachments && attachments.length() < ChatAttachments.MAX_FILES
                        ) { Icon(Icons.Default.AttachFile, "Attach files or images") }
                        TextField(
                            prompt, { prompt = it; a.save("prompt", it) }, modifier = Modifier.weight(1f),
                            placeholder = { Text("Message") }, minLines = 1, maxLines = 4,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent
                            )
                        )
                        FilledIconButton(onClick = {
                            if (resumeCommand) {
                                resumeChooser = true
                                prompt = ""
                                a.save("prompt", "")
                            } else if (!ChatAttachments.isCopying(a, project)) {
                                val accepted = ChatAttachments.draft(a, project)
                                if (a.send(prompt.trim(), engine, selectedModel, thinkingLevel, accepted)) ChatAttachments.sent(a, project, accepted)
                            }
                        }, enabled = !busy && !handoff && !terminalActive && (if (resumeCommand) engineInstalled else (prompt.isNotBlank() || attachments.length() > 0) && !copyingAttachments && syncInitialized && historyReady && available && choice != null)) {
                            Icon(Icons.Default.ArrowUpward, if (running) "Reply in progress" else "Send message")
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { chooser = true }, enabled = !terminalActive && !handoff, modifier = Modifier.weight(1f)) {
                            Text(
                                if (engine.isBlank()) "Choose CLI & model" else engineName(engine) + " · " + (choice?.name ?: "Choose model") + thinkingLevel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Default.ExpandMore, null, Modifier.size(18.dp))
                        }
                        if (loadingCatalog || loadingInventory || copyingAttachments || syncing || handoff || running)
                            CircularProgressIndicator(Modifier.padding(horizontal = 4.dp).size(16.dp), strokeWidth = 2.dp)
                    }
                }
            }
            }
        }
        if (resumeChooser) ChatSessionsUi.Dialog(a, engine, busy) { resumeChooser = false }
        if (chooser) ModelChooser(
            engine, selectedModel, catalog, modelRows, loadingCatalog || loadingInventory, busy || terminalActive || handoff, catalogStatus, setup, refreshError,
            installedEngines, inventoryMessage, engineInstalled,
            onEngine = { id -> if (id != engine) a.save("engine", id) },
            onRefresh = refresh,
            onSelect = { id -> a.save("model:$engine", id); chooser = false },
            onTools = { chooser = false; openSetup() }, onClose = { chooser = false },
            settings = {
                Box {
                    OutlinedButton(onClick = { thinkingChooser = true }, enabled = thinkingLevels.isNotEmpty() && !busy && !terminalActive && !handoff) {
                        Text("Reasoning · " + thinkingLevel.ifBlank { "CLI default" })
                        Icon(Icons.Default.ExpandMore, null)
                    }
                    DropdownMenu(expanded = thinkingChooser, onDismissRequest = { thinkingChooser = false }) {
                        DropdownMenuItem(
                            text = { Text("CLI default" + (defaultThinkingLevel?.let { " ($it)" } ?: "")) },
                            onClick = { a.save("thinking:$engine:$selectedModel", ""); thinkingChooser = false },
                            trailingIcon = { if (thinkingLevel.isEmpty()) Icon(Icons.Default.Check, null) }
                        )
                        thinkingLevels.forEach { level ->
                            DropdownMenuItem(
                                text = { Text(level) },
                                onClick = { a.save("thinking:$engine:$selectedModel", level); thinkingChooser = false },
                                trailingIcon = { if (thinkingLevel == level) Icon(Icons.Default.Check, null) }
                            )
                        }
                    }
                }
                if (choice != null && thinkingLevels.isEmpty()) Text(if (needsCapabilityRefresh) "Refresh the saved catalog to load reasoning options." else "This CLI reports no selectable reasoning levels for this model.", style = MaterialTheme.typography.labelSmall)
            }
        )
        if (terminalConfirm) AlertDialog(
            onDismissRequest = { terminalConfirm = false },
            title = { Text("Open ${engineName(engine)} terminal?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${engineName(engine)} · ${choice?.name ?: selectedModel} · ${thinkingLevel.ifBlank { "CLI default reasoning" }}")
                    Text("Switch to the actual CLI using this same conversation and configured account. Any native reply finishes first. Provider usage charges may apply.")
                    Text("Switching back to Native chat closes the CLI, waits for it to exit, and imports its real conversation history. If the CLI may still be working, you can wait or explicitly stop it and switch.")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (a.canStartChatTerminal(engine)) { terminalConfirm = false; a.openChatTerminal(engine, selectedModel, thinkingLevel) }
                }) { Text("Open terminal") }
            },
            dismissButton = { TextButton(onClick = { terminalConfirm = false }) { Text("Cancel") } }
        )
        link?.let { target -> LinkConfirmation(a, target) { link = null } }
    }

    @Composable private fun Message(message: JSONObject, onSize: () -> Unit, onLink: (String) -> Unit) {
        val user = message.optString("role") == "user"
        val status = message.optString("status")
        Column(Modifier.fillMaxWidth().onSizeChanged { onSize() }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (user) "You" else engineName(message.optString("engine", "Assistant")), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val text = message.optString("text")
            if (user && text.isNotEmpty()) SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
            else if (text.isNotEmpty()) {
                val foreground = MaterialTheme.colorScheme.onSurface.toArgb()
                val accent = MaterialTheme.colorScheme.primary.toArgb()
                val background = MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
                AndroidView(
                    factory = { context -> ChatMarkdownView(context) },
                    update = { it.bind(text, foreground, accent, background, onLink) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            message.optJSONArray("attachments")?.let { attachments ->
                AttachmentsUi.Review(androidx.compose.ui.platform.LocalContext.current, attachments)
            }
            if (!user && status == "streaming") Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Text(message.optString("toolStatus").ifBlank { "Running…" }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val error = message.optString("error")
            if (!user && (error.isNotBlank() || status == "error" || status == "interrupted")) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                    SelectionContainer(Modifier.padding(12.dp)) {
                        Text(error.ifBlank { if (status == "interrupted") "This run was interrupted. Any partial response is shown above." else "The CLI could not finish this request." }, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    @Composable private fun ModelChooser(
        engine: String, selected: String, catalog: JSONObject, models: List<ModelRow>, loading: Boolean, busy: Boolean,
        catalogStatus: String, setup: String, refreshError: String,
        installedEngines: List<Pair<String, String>>, inventoryMessage: String, engineInstalled: Boolean,
        onEngine: (String) -> Unit, onRefresh: () -> Unit, onSelect: (String) -> Unit, onTools: () -> Unit, onClose: () -> Unit,
        settings: @Composable () -> Unit
    ) {
        var query by rememberSaveable(engine) { mutableStateOf("") }
        val available = engineInstalled && catalog.optBoolean("ok") && catalog.optBoolean("available", true) && setup.isBlank()
        val matching = remember(models, query) {
            val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            models.filter { row -> terms.all { (row.provider + " " + row.name + " " + row.id).lowercase().contains(it) } }
        }
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxWidth().fillMaxHeight(0.92f).padding(horizontal = 12.dp).imePadding(), shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("CLI & model", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = onRefresh, enabled = !busy) { Icon(Icons.Default.Refresh, "Refresh installed CLIs and model catalog") }
                        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close model chooser") }
                    }
                    Text("1. Choose an installed CLI", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        installedEngines.forEach { (id, name) -> FilterChip(selected = id == engine, onClick = { onEngine(id) }, label = { Text(name) }) }
                    }
                    if (inventoryMessage.isNotBlank()) Text(inventoryMessage, style = MaterialTheme.typography.bodySmall)
                    if (installedEngines.isEmpty() && !loading) Text("No installed CLIs to choose. Install one in Tools, then refresh.", style = MaterialTheme.typography.bodyMedium)
                    Text(if (engine.isBlank()) "2. Select an installed CLI to choose its model" else "2. Choose from ${engineName(engine)}'s catalog", style = MaterialTheme.typography.labelLarge)
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Search providers and models") }, leadingIcon = { Icon(Icons.Default.Search, null) })
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (catalogStatus.isNotBlank()) Text(catalogStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!loading && (setup.isNotBlank() || refreshError.isNotBlank())) Text(setup.ifBlank { "Last refresh failed: $refreshError" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    val detail = catalog.optString("detail")
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    settings()
                    if (!available && !loading && setup.isBlank() && refreshError.isBlank()) Text("No verified native catalog is available yet. Refresh to read this CLI's models.", style = MaterialTheme.typography.bodyMedium)
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (!loading && matching.isEmpty()) item {
                            Text(if (query.isNotBlank()) "No models match this search." else "No selectable models were returned by this CLI. No model IDs are guessed.", Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        items(matching, key = { it.id }) { model ->
                            val enabled = available && model.available && !busy
                            ListItem(
                                headlineContent = { Text(model.name, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant) },
                                supportingContent = { Column {
                                    Text(model.provider + " · " + model.id, style = MaterialTheme.typography.bodySmall)
                                    if (!model.available) Text("Unavailable for this account", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                    else if (model.auth.contains("unverified")) Text("Account access not checked", style = MaterialTheme.typography.labelSmall)
                                    if (model.id == catalog.optString("defaultModel")) Text("CLI default", style = MaterialTheme.typography.labelSmall)
                                } },
                                trailingContent = { if (model.id == selected) Icon(Icons.Default.Check, "Selected model", tint = MaterialTheme.colorScheme.primary) },
                                modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { onSelect(model.id) },
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
                            )
                        }
                    }
                    TextButton(onClick = onTools, modifier = Modifier.fillMaxWidth()) { Text(if (engine.isBlank()) "Install CLI in Tools" else "Set up ${engineName(engine)} in Tools") }
                }
            }
        }
    }

    @Composable private fun LinkConfirmation(a: MainActivity, target: String, close: () -> Unit) {
        val uri = remember(target) {
            runCatching { Uri.parse(target) }.getOrNull()?.takeIf {
                (it.scheme.equals("https", true) || it.scheme.equals("http", true)) && !it.host.isNullOrBlank() && it.userInfo == null && target.none { c -> c.isISOControl() }
            }
        }
        AlertDialog(
            onDismissRequest = close, title = { Text(if (uri != null) "Open external link?" else "Link blocked") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (uri != null) "This opens another app. The destination can receive the complete URL below." else "Only explicit HTTP and HTTPS links can be opened. Local files, app links and other URL schemes stay blocked.")
                SelectionContainer { Text(target, Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) }
            } },
            confirmButton = { TextButton(onClick = {
                close()
                if (uri != null) try { a.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                catch (_: ActivityNotFoundException) { a.message("No app can open this link.") }
                catch (_: SecurityException) { a.message("This link could not be opened.") }
            }) { Text(if (uri != null) "Open link" else "Close") } },
            dismissButton = { if (uri != null) TextButton(onClick = close) { Text("Cancel") } }
        )
    }
}
