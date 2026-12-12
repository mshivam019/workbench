package dev.pocket.workbench

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.SolidColor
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

@Composable internal fun BranchMark() {
    val ink = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(13.dp)) {
        val unit = size.width / 16
        val stroke = unit * 1.6f
        drawLine(ink, Offset(4 * unit, 4 * unit), Offset(4 * unit, 10 * unit), stroke)
        drawLine(ink, Offset(4 * unit, 10 * unit), Offset(12 * unit, 5 * unit), stroke)
        drawCircle(ink, 1.8f * unit, Offset(4 * unit, 2.5f * unit), style = Stroke(stroke))
        drawCircle(ink, 1.8f * unit, Offset(4 * unit, 12.5f * unit), style = Stroke(stroke))
        drawCircle(ink, 1.8f * unit, Offset(12 * unit, 3 * unit), style = Stroke(stroke))
    }
}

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

    private data class ModelRow(val provider: String, val id: String, val name: String, val available: Boolean, val auth: String, val thinkingLevels: List<String>, val defaultThinkingLevel: String?, val thinkingDeferred: Boolean = false)
    private fun levels(values: JSONArray?) = values?.let { (0 until it.length()).mapNotNull { i -> it.optString(i).takeIf(String::isNotBlank) }.distinct() } ?: emptyList()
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
                model.optString("defaultThinkingLevel").takeIf { it.isNotBlank() && it != "null" },
                model.optBoolean("thinkingDeferred")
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

    @Composable fun Screen(a: MainActivity, busy: Boolean, branch: String, onCommands: () -> Unit, onTools: () -> Unit) {
        val project = a.project()
        val observed = rememberPrefsRevision(a)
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
        val terminalCommand = if (selectedTerminalActive) "" else if (a.chatTerminalVisible(engine)) a.chatTerminalCommand(engine) else null
        // A saved Terminal view without a live session or its handoff config cannot be restored; show native chat.
        val terminalMode = selectedTerminalActive || terminalCommand != null
        LaunchedEffect(project, engine, terminalMode) {
            if (!terminalMode && a.chatTerminalVisible(engine)) a.prefs.edit().remove("chatTerminalView:$project").apply()
        }
        val handoff = a.chatHandoffActive()
        val historyReady = a.chatHistoryReady(engine)
        val syncError = a.chatSyncError(engine)
        var syncInitialized by remember(project, engine) { mutableStateOf(false) }
        BackHandler(terminalMode) { a.returnToNativeChat(engine) }
        var prompt by rememberSaveable(project) { mutableStateOf(a.stored("prompt")) }
        val resumeCommand = prompt.trim() == "/resume"
        val attachments = ChatAttachments.draft(a, project)
        val copyingAttachments = ChatAttachments.isCopying(a, project)
        val blockedAttachment = AttachmentsUi.blocked(attachments, engine)
        val enteredAt = remember(project) { System.currentTimeMillis() }
        var requestedEngines by remember { mutableStateOf(emptySet<String>()) }
        val catalogRaw = a.cachedModelCatalog(engine)
        val attemptRaw = a.latestModelCatalog(engine)
        // One global catalog per CLI: the same list appears in every project.
        val catalog = remember(catalogRaw, engine) {
            obj(catalogRaw).takeIf { it.optString("engine") == engine } ?: JSONObject()
        }
        val needsCapabilityRefresh = remember(catalog) {
            rows(catalog.optJSONArray("providers")).any { provider ->
                rows(provider.optJSONArray("models")).any { !it.has("thinkingLevels") }
            }
        }
        val attempt = remember(attemptRaw, engine) {
            obj(attemptRaw).takeIf { it.optString("engine") == engine } ?: JSONObject()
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
        // Some CLIs need a separate start per model to report reasoning levels; load them only for the selected model.
        val effort = if (choice?.thinkingDeferred == true) obj(a.modelEffort(engine, choice.id)) else null
        val thinkingLevels = if (effort != null) levels(effort.optJSONArray("thinkingLevels")) else choice?.thinkingLevels ?: emptyList()
        val thinkingPreference = a.stored("thinking:$engine:$selectedModel")
        val thinkingLevel = thinkingPreference.takeIf { it in thinkingLevels } ?: ""
        val defaultThinkingLevel = (if (effort != null) effort.optString("defaultThinkingLevel").takeIf { it.isNotBlank() && it != "null" } else choice?.defaultThinkingLevel)?.takeIf { it in thinkingLevels }
        var thinkingChooser by remember(engine, selectedModel) { mutableStateOf(false) }
        val openSetup = {
            a.suggestedSetupTool = attempt.optString("setupTool", if (engine == "gemini") "google-ai" else engine)
            onTools()
        }
        val job = pending(a)
        val running = job.optString("kind") == "chat" && job.optString("project") == project && !job.optBoolean("finished", true)
        val loadingCatalog = CatalogLoader.loading(a, engine)
        val loadingInventory = job.optString("kind") == "engines" && !job.optBoolean("finished", true)
        val syncing = job.optString("kind") == "chatSync" && job.optString("project") == project && job.optString("engine") == engine && !job.optBoolean("finished", true)
        val loadingEffort = a.prefs.getBoolean(CatalogLoader.effortLoadingKey(engine, selectedModel), false)
        LaunchedEffect(engine, selectedModel, effort?.length()) {
            if (choice?.thinkingDeferred == true && effort?.length() == 0) a.loadModelEffort(engine, choice.id)
        }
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
        // Other screens (the in-app browser) can append to the saved draft; typing saves it first.
        LaunchedEffect(storedPrompt) { val latest = a.stored("prompt"); if (latest != prompt) prompt = latest }
        LaunchedEffect(project) {
            // The old unrestricted model preference belonged only to omp.
            if (a.stored("model:omp").isBlank() && a.stored("model").isNotBlank()) a.save("model:omp", a.stored("model"))
        }
        LaunchedEffect(project, engine) {
            syncInitialized = true
        }
        // While the picker is open, its catalog load takes priority; history sync runs once it closes.
        LaunchedEffect(syncInitialized, engineInstalled, busy, terminalMode, handoff, historyReady, syncError, chooser) {
            if (syncInitialized && engineInstalled && !busy && !terminalMode && !handoff && !historyReady && syncError.isBlank() && !chooser) a.syncChat(engine)
        }
        LaunchedEffect(engine, busy, catalogRaw, inventoryRaw, inventoryDirty, requestedEngines, inventoryRequested, inventoryRefreshRequested, catalogRefreshRequested, chooser) {
            if (inventoryRefreshRequested || (!inventoryRequested && (!inventoryKnown || inventoryDirty))) {
                // Installed-CLI detection is a short queued command; catalogs load outside the queue.
                if (!a.busy()) {
                    inventoryRequested = true
                    inventoryRefreshRequested = false
                    a.refreshEngineInventory()
                }
            } else if (engineInstalled && (catalogRefreshRequested || (catalog.length() == 0 && engine !in requestedEngines))) {
                // The selected CLI loads first; running several CLIs at once slows each of them down.
                requestedEngines = requestedEngines + engine
                catalogRefreshRequested = false
                a.modelCatalogs(listOf(engine))
            } else if (chooser && installedEngines.any { it.first !in requestedEngines && a.cachedModelCatalog(it.first).isEmpty() }) {
                // While the picker is open, queue the other CLIs that have no catalog yet, together.
                val wanted = installedEngines.map { it.first }.filter { it !in requestedEngines && a.cachedModelCatalog(it).isEmpty() }
                requestedEngines = requestedEngines + wanted
                a.modelCatalogs(wanted)
            } else if (inventoryKnown && !inventoryDirty && !engineInstalled) {
                catalogRefreshRequested = false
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
        var undo by remember(project, engine) { mutableStateOf<JSONObject?>(null) }
        var review by remember(project, engine) { mutableStateOf<JSONObject?>(null) }
        var permissionConfirm by remember { mutableStateOf(false) }
        val allowAll = MainActivity.permissionMode(a.prefs, project) == "all"
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { a.onBackPressedDispatcher.onBackPressed() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", Modifier.size(21.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(project.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (!terminalMode && branch.isNotBlank()) {
                            BranchMark()
                            Text(branch, Modifier.widthIn(max = 92.dp), color = MaterialTheme.colorScheme.primary,
                                fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (engine.isNotBlank()) Text(
                            (if (terminalMode) "Terminal · " else if (branch.isNotBlank()) "·  " else "") + engineName(engine),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (terminalMode) {
                    IconButton(onClick = { a.returnToNativeChat(engine) }, enabled = !handoff && !syncing && (!busy || running)) {
                        Icon(Icons.AutoMirrored.Filled.Chat, "Return to chat", Modifier.size(20.dp))
                    }
                } else {
                    IconButton(onClick = { resumeChooser = true }, enabled = engineInstalled && !busy && !handoff) {
                        Icon(Icons.Default.History, "Resume conversation", Modifier.size(21.dp))
                    }
                    IconButton(onClick = { a.newChat(engine) }, enabled = engineInstalled && a.canNewChat(engine)) {
                        Icon(Icons.Outlined.Edit, "New chat", Modifier.size(20.dp))
                    }
                }
                Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreHoriz, "More actions", Modifier.size(22.dp)) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (!terminalMode) DropdownMenuItem(
                            text = { Text("Open chat in terminal") }, leadingIcon = { Icon(Icons.Default.Terminal, null) },
                            enabled = !handoff && !syncing && (!busy || running) && !terminalActive && available && choice != null,
                            onClick = { menu = false; if (a.canStartChatTerminal(engine)) terminalConfirm = true }
                        )
                        DropdownMenuItem(text = { Text("Commands") }, leadingIcon = { Icon(Icons.Default.Search, null) },
                            onClick = { menu = false; onCommands() })
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f), thickness = 0.5.dp)
            if (handoff || syncing) Row(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Loading.Spinner(size = 16.dp)
                Text(if (running) "Finishing reply…" else if (terminalMode) "Waiting for the CLI to exit…" else "Syncing conversation…",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
                                terminalCommand ?: "", true, null,
                                { a.chatTerminalEnded(project, engine) }
                            )
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                }
            } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = list, modifier = Modifier.fillMaxSize().onSizeChanged { layoutRevision++ },
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (legacy.isNotBlank()) item(key = "legacy") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Earlier conversation · read-only", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer { Text(legacy, style = MaterialTheme.typography.bodyMedium) }
                            HorizontalDivider()
                        }
                    }
                    if (history.isEmpty() && legacy.isBlank()) item(key = "empty") {
                        Column(Modifier.fillParentMaxHeight().padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center) {
                            Icon(Icons.Default.Terminal, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("Where should we start?", Modifier.padding(top = 12.dp, bottom = 16.dp),
                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                            listOf("Explain this project" to "Explain how this project works and where I should start reading.",
                                "Review my changes" to "Review my uncommitted changes for bugs and missing tests.",
                                "Find the test commands" to "Which commands should I run to test this project?").forEach { (title, draft) ->
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Row(Modifier.fillMaxWidth().clickable {
                                    prompt = if (prompt.isBlank()) draft else "$prompt\n$draft"
                                    a.save("prompt", prompt)
                                }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                    Icon(Icons.Default.NorthWest, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    itemsIndexed(history, key = { _, it -> it.optString("id") }) { index, message ->
                        val turn = message.optString("id").removeSuffix(":assistant")
                        val request = history.getOrNull(index - 1)?.takeIf { it.optString("role") == "user" }
                        val asked = request?.optString("text").orEmpty()
                        val files = request?.optJSONArray("attachments")
                        Message(message, onSize = { layoutRevision++ }, onLink = { link = it },
                            onApprove = { requestId, decision -> a.respondApproval(message.optString("engine"), turn, requestId, decision) },
                            onReview = if (!busy && !handoff && !running) ({ review = it }) else null,
                            onUndo = if (!busy && !handoff && !running) ({ undo = message }) else null,
                            onRetry = if (asked.isNotBlank() || (files?.length() ?: 0) > 0) ({
                                if (prompt.isNotEmpty() || !ChatAttachments.restore(a, project, files ?: JSONArray())) {
                                    a.message("Clear your draft or finish importing files before retrying.")
                                } else {
                                    prompt = asked
                                    a.save("prompt", asked)
                                }
                            }) else null)
                    }
                }
                if (!follow && history.isNotEmpty()) FilledTonalIconButton(
                    onClick = { follow = true; layoutRevision++ },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                ) { Icon(Icons.Default.ArrowDownward, "Jump to latest message") }
            }
            val keyboardOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val canSend = !busy && !handoff && !terminalActive && (if (resumeCommand) engineInstalled else
                blockedAttachment == null && (prompt.isNotBlank() || attachments.length() > 0) && !copyingAttachments &&
                    syncInitialized && historyReady && available && choice != null)
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, if (keyboardOpen) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)) {
                Column(Modifier.padding(horizontal = 5.dp, vertical = 2.dp)) {
                    if (!loadingCatalog && (setup.isNotBlank() || refreshError.isNotBlank())) {
                        TextButton(onClick = { chooser = true }) {
                            Text(setup.ifBlank { "Refresh failed · view details" }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Column(Modifier.padding(horizontal = 8.dp)) {
                        AttachmentsUi.Composer(a, project, attachments, blockedAttachment, engine,
                            !busy && !handoff && !terminalActive && !copyingAttachments) { chooser = true }
                    }
                    BasicTextField(
                        prompt, { prompt = it; a.save("prompt", it) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp).heightIn(min = 40.dp).padding(top = 10.dp, bottom = 4.dp),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), maxLines = if (keyboardOpen) 3 else 5,
                        decorationBox = { field ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (prompt.isEmpty()) Text(when {
                                    running -> "Draft a follow-up…"
                                    syncing || (!historyReady && engineInstalled) -> "Syncing conversation…"
                                    choice == null && engine.isNotBlank() -> "Choose a model"
                                    history.isEmpty() -> "Ask about this project…"
                                    else -> "Ask a follow-up…"
                                }, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                field()
                            }
                        }
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            var attachMenu by remember { mutableStateOf(false) }
                            IconButton(
                                onClick = { attachMenu = true },
                                enabled = !busy && !handoff && !terminalActive && !copyingAttachments && attachments.length() < ChatAttachments.MAX_FILES
                            ) { Icon(Icons.Default.Add, "Attach files or images", Modifier.size(21.dp)) }
                            DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                                DropdownMenuItem(text = { Text("Photos") }, leadingIcon = { Icon(Icons.Default.PhotoLibrary, null) }, onClick = { attachMenu = false; ChatAttachments.pickPhotos(a) })
                                DropdownMenuItem(text = { Text("Files") }, leadingIcon = { Icon(Icons.Default.Description, null) }, onClick = { attachMenu = false; ChatAttachments.pick(a) })
                            }
                        }
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = !terminalActive && !handoff) { chooser = true },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(choice?.let { it.name + if (thinkingLevel.isBlank()) "" else " · $thinkingLevel" }
                                ?: if (engine.isBlank()) "Choose CLI & model" else "Choose model",
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                                fontSize = 13.sp, modifier = Modifier.weight(1f, fill = false))
                            Icon(Icons.Default.ExpandMore, "Choose CLI and model", Modifier.padding(start = 3.dp).size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (loadingCatalog || loadingInventory || copyingAttachments || syncing || handoff)
                            Loading.Spinner(Modifier.padding(horizontal = 4.dp), size = 16.dp)
                        TextButton(onClick = { if (allowAll) a.save("permissions", "ask") else permissionConfirm = true },
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            val tint = if (allowAll) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            Icon(if (allowAll) Icons.Default.LockOpen else Icons.Outlined.Shield, null, Modifier.size(16.dp), tint = tint)
                            Text(if (allowAll) "Allow all" else "Ask", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium, color = tint)
                        }
                        IconButton(onClick = {
                            if (resumeCommand) {
                                resumeChooser = true
                                prompt = ""
                                a.save("prompt", "")
                            } else if (!ChatAttachments.isCopying(a, project)) {
                                val accepted = ChatAttachments.draft(a, project)
                                if (AttachmentsUi.blocked(accepted, engine) == null && a.send(prompt.trim(), engine, selectedModel, thinkingLevel, accepted))
                                    ChatAttachments.sent(a, project, accepted)
                            }
                        }, enabled = canSend) {
                            Box(Modifier.size(34.dp).background(
                                if (canSend) MaterialTheme.colorScheme.primaryFixed else MaterialTheme.colorScheme.surfaceContainerHighest,
                                RoundedCornerShape(50)), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.ArrowUpward, if (running) "Reply in progress" else "Send message", Modifier.size(20.dp),
                                    tint = if (canSend) MaterialTheme.colorScheme.onPrimaryFixed else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            }
        }
        if (resumeChooser) ChatSessionsUi.Dialog(a, engine, busy) { resumeChooser = false }
        if (chooser) ModelChooser(
            // Choosing a model or reasoning level only saves a preference, so a background job need not block it.
            engine, selectedModel, catalog, modelRows, loadingCatalog || loadingInventory, terminalActive || handoff, catalogStatus, setup, refreshError,
            installedEngines, inventoryMessage, engineInstalled,
            onEngine = { id -> if (id != engine) a.save("engine", id) },
            onRefresh = refresh,
            onSelect = { id -> a.save("model:$engine", id); chooser = false },
            onTools = { chooser = false; openSetup() }, onClose = { chooser = false },
            settings = {
                Box {
                    OutlinedButton(onClick = { thinkingChooser = true }, enabled = thinkingLevels.isNotEmpty() && !terminalActive && !handoff) {
                        Text("Reasoning · " + if (loadingEffort) "loading…" else thinkingLevel.ifBlank { "CLI default" })
                        if (loadingEffort) Loading.Spinner(Modifier.padding(start = 8.dp), size = 16.dp) else Icon(Icons.Default.ExpandMore, null)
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
            }
        )
        if (terminalConfirm) AlertDialog(
            onDismissRequest = { terminalConfirm = false },
            title = { Text("Open ${engineName(engine)} terminal?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${engineName(engine)} · ${choice?.name ?: selectedModel}")
                    Text("Continues this conversation in the real CLI. Switching back imports its history.")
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
        if (permissionConfirm) AlertDialog(
            onDismissRequest = { permissionConfirm = false },
            icon = { Icon(Icons.Default.LockOpen, null) },
            title = { Text("Allow all permissions?") },
            text = { Text("For this project, agents run commands, edit any file and use the network without asking. Codex also runs without its sandbox. Applies from the next message. Undo still works for file changes.") },
            confirmButton = { TextButton(onClick = { a.save("permissions", "all"); permissionConfirm = false }) { Text("Allow all") } },
            dismissButton = { TextButton(onClick = { permissionConfirm = false }) { Text("Cancel") } }
        )
        review?.let { checkpoint ->
            TurnReview(a, checkpoint, busy, observed) { review = null }
        }
        undo?.let { message ->
            val checkpoint = message.getJSONObject("checkpoint")
            val files = rows(checkpoint.optJSONArray("files"))
            AlertDialog(
                onDismissRequest = { undo = null },
                title = { Text("Undo this turn's changes?") },
                text = {
                    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Restores ${checkpoint.optInt("count")} file${if (checkpoint.optInt("count") == 1) "" else "s"} to how they were before this reply. Files you changed afterwards are kept. Commits and staged files are not touched.")
                        files.forEach { row ->
                            Text(when (row.optString("status")) { "A" -> "Remove "; "D" -> "Restore "; else -> "Revert " } + row.optString("path"),
                                style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                        }
                        if (checkpoint.optInt("count") > files.size) Text("…and ${checkpoint.optInt("count") - files.size} more", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = { TextButton(onClick = {
                    undo = null
                    a.workspace("undo-turn", turnRequest(checkpoint).put("messageId", message.getString("id")))
                }, enabled = !busy && !handoff && !running) { Text("Undo changes") } },
                dismissButton = { TextButton(onClick = { undo = null }) { Text("Cancel") } }
            )
        }
    }

    private fun turnRequest(checkpoint: JSONObject) = JSONObject()
        .put("before", checkpoint.getString("before")).put("after", checkpoint.getString("after"))

    @Composable private fun TurnReview(a: MainActivity, checkpoint: JSONObject, busy: Boolean, revision: Int, close: () -> Unit) {
        val count = checkpoint.getInt("count")
        var index by remember(checkpoint) { mutableIntStateOf(0) }
        val result = remember(revision, index) {
            obj(a.stored("workspace:review-turn")).takeIf {
                it.optString("before") == checkpoint.getString("before") &&
                    it.optString("after") == checkpoint.getString("after") && it.optInt("index", -1) == index
            }
        }
        fun load() = a.workspace("review-turn", turnRequest(checkpoint).put("index", index))
        LaunchedEffect(index) { if (result == null) load() }
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close review") }
                        Column(Modifier.weight(1f)) {
                            Text("Turn changes", style = MaterialTheme.typography.titleMedium)
                            Text("File ${index + 1} of $count · Read only", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { index-- }, enabled = !busy && index > 0) { Icon(Icons.Default.ChevronLeft, "Previous file") }
                        IconButton(onClick = { index++ }, enabled = !busy && index + 1 < count) { Icon(Icons.Default.ChevronRight, "Next file") }
                    }
                    HorizontalDivider()
                    if (result == null) {
                        if (busy) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Loading.Spinner() }
                        else Column(Modifier.padding(20.dp)) {
                            Text("Could not read this snapshot. It may have expired or been removed in Storage.")
                            TextButton(onClick = { load() }) { Text("Try again") }
                        }
                    } else {
                        val change = when (result.optString("status")) { "A" -> "Added"; "D" -> "Deleted"; else -> "Modified" }
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text(change, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                Text(result.getString("path"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                                if (result.optBoolean("truncated")) Text("Partial preview · 96 KiB or 2,000 lines max", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (result.has("note")) Text(result.getString("note"), Modifier.padding(16.dp))
                        else ChangesUi.DiffPreview(result.getString("diff"), Modifier.weight(1f))
                    }
                }
            }
        }
    }

    @Composable private fun Message(message: JSONObject, onSize: () -> Unit, onLink: (String) -> Unit, onApprove: (String, String) -> Unit, onReview: ((JSONObject) -> Unit)?, onUndo: (() -> Unit)?, onRetry: (() -> Unit)?) {
        val user = message.optString("role") == "user"
        val status = message.optString("status")
        Column(Modifier.fillMaxWidth().onSizeChanged { onSize() }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val text = message.optString("text")
            if (user) {
                Surface(Modifier.align(Alignment.End).padding(start = 28.dp), color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(17.dp, 17.dp, 5.dp, 17.dp)) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        if (text.isNotEmpty()) SelectionContainer { Text(text, fontSize = 15.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurface) }
                        message.optJSONArray("attachments")?.let { AttachmentsUi.Review(androidx.compose.ui.platform.LocalContext.current, it) }
                    }
                }
                return@Column
            }
            val tools = message.optJSONArray("tools").objectList()
            if (tools.isNotEmpty()) ToolLog(tools)
            if (text.isNotEmpty()) {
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
            if (status == "streaming") Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Loading.Spinner(size = 16.dp)
                Text(message.optString("toolStatus").ifBlank { "${engineName(message.optString("engine"))} is working…" },
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (status == "complete" && text.isNotEmpty()) {
                val context = LocalContext.current
                var copied by remember(text) { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { delay(1800); copied = false } }
                Row(Modifier.heightIn(min = 40.dp).clickable {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Workbench reply", text))
                    copied = true
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val color = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, null, Modifier.size(15.dp), tint = color)
                    Text(if (copied) "Copied" else "Copy reply", style = MaterialTheme.typography.labelMedium, color = color)
                }
            }
            val approval = message.optJSONObject("approval")
            if (status == "streaming" && approval != null) Approval(approval, onApprove)
            val checkpoint = message.optJSONObject("checkpoint")
            if (status != "streaming" && checkpoint != null) {
                val count = checkpoint.optInt("count")
                val label = "$count file${if (count == 1) "" else "s"} changed"
                val undone = checkpoint.optBoolean("undone")
                val skipped = checkpoint.optInt("skipped")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when { skipped > 0 -> "${count - skipped} reverted · $skipped kept"; undone -> "$label · undone"; else -> label },
                        Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { onReview?.invoke(checkpoint) }, enabled = onReview != null) { Text("Review") }
                    if (!undone) TextButton(onClick = { onUndo?.invoke() }, enabled = onUndo != null) {
                        Icon(Icons.AutoMirrored.Filled.Undo, null, Modifier.size(18.dp)); Text("Undo", Modifier.padding(start = 6.dp))
                    }
                }
            }
            val error = message.optString("error")
            if (error.isNotBlank() || status == "error" || status == "interrupted") {
                var details by remember(error) { mutableStateOf(false) }
                var overflow by remember(error) { mutableStateOf(false) }
                val reason = error.ifBlank { if (status == "interrupted") "This run was interrupted. Any partial response is shown above." else "The CLI could not finish this request." }
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.ErrorOutline, "Reply failed", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
                    Column(Modifier.weight(1f)) {
                        SelectionContainer {
                            Text(reason, maxLines = if (details) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                                onTextLayout = { if (!details) overflow = it.hasVisualOverflow }, style = MaterialTheme.typography.bodyMedium)
                        }
                        Row {
                            if (overflow) TextButton(onClick = { details = !details }) { Text(if (details) "Less" else "Details") }
                            if (onRetry != null) TextButton(onClick = onRetry) { Text("Edit and resend") }
                        }
                    }
                }
            }
        }
    }

    /** Collapsed list of the tools a reply used, with each call's command, path or URL. */
    @Composable private fun ToolLog(tools: List<JSONObject>) {
        var open by remember { mutableStateOf(false) }
        Column {
            TextButton(onClick = { open = !open }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp))
                Text("${tools.size} tool call${if (tools.size == 1) "" else "s"}${if (tools.size >= 100) "+" else ""}", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium)
            }
            if (open) SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tools.forEach { tool ->
                        Text(tool.optString("name") + tool.optString("detail").takeIf { it.isNotBlank() }?.let { "  $it" }.orEmpty(),
                            style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    @Composable private fun Approval(approval: JSONObject, onApprove: (String, String) -> Unit) {
        val requestId = approval.optString("requestId")
        var sent by remember(requestId) { mutableStateOf(false) }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Shield, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(approval.optString("title", "Allow this action?"), style = MaterialTheme.typography.titleSmall)
                }
                val detail = approval.optString("detail")
                if (detail.isNotBlank()) SelectionContainer {
                    Text(detail, Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { sent = true; onApprove(requestId, "deny") }, enabled = !sent) { Text("Deny") }
                    if (approval.optBoolean("session", true)) OutlinedButton(onClick = { sent = true; onApprove(requestId, "always") }, enabled = !sent) { Text("Always") }
                    Button(onClick = { sent = true; onApprove(requestId, "allow") }, enabled = !sent) { Text("Allow") }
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
                        Loading.BarAction(loading) { IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "Refresh installed CLIs and model catalog") } }
                        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close model chooser") }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        installedEngines.forEach { (id, name) -> FilterChip(selected = id == engine, onClick = { onEngine(id) }, label = { Text(name) }) }
                    }
                    if (inventoryMessage.isNotBlank() && !loading) Text(inventoryMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (installedEngines.isEmpty() && !loading) Text("No installed CLIs to choose. Install one in Tools, then refresh.", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Search models") }, leadingIcon = { Icon(Icons.Default.Search, null) })
                    if (!loading && (setup.isNotBlank() || refreshError.isNotBlank())) Text(setup.ifBlank { "Refresh failed: $refreshError" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    settings()
                    val waiting = engineInstalled && catalog.length() == 0 && setup.isBlank() && refreshError.isBlank()
                    if ((loading || waiting) && matching.isEmpty()) Loading.Placeholder(if (loading) "Loading models…" else "Waiting for the current task…", Modifier.weight(1f))
                    else LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (matching.isEmpty()) item {
                            Text(if (query.isNotBlank()) "No matching models" else if (!available && setup.isBlank() && refreshError.isBlank()) "Refresh to load models" else "No models", Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(matching, key = { it.id }) { model ->
                            val enabled = available && model.available && !busy
                            ListItem(
                                headlineContent = { Text(model.name, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant) },
                                supportingContent = {
                                    Text((if (!model.available) "Unavailable · " else "") + model.provider + if (model.id == catalog.optString("defaultModel")) " · default" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (model.available) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                                },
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
            onDismissRequest = close, title = { Text(if (uri != null) "Open link?" else "Link blocked") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (uri != null) "Open it in Workbench's browser, or in another app. Another app receives the complete URL below." else "Only explicit HTTP and HTTPS links can be opened. Local files, app links and other URL schemes stay blocked.")
                SelectionContainer { Text(target, Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) }
            } },
            confirmButton = { Row {
                if (uri != null) TextButton(onClick = {
                    close()
                    try { a.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    catch (_: ActivityNotFoundException) { a.message("No app can open this link.") }
                    catch (_: SecurityException) { a.message("This link could not be opened.") }
                }) { Text("Other app") }
                TextButton(onClick = { close(); if (uri != null) PreviewActivity.open(a, target, a.project()) }) { Text(if (uri != null) "Open here" else "Close") }
            } },
            dismissButton = { if (uri != null) TextButton(onClick = close) { Text("Cancel") } }
        )
    }
}
