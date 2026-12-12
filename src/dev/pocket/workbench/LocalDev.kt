package dev.pocket.workbench

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.text.format.DateUtils
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Local development helpers for the Run tab: scripts, run history, test summaries and running dev servers. */
internal object LocalDev {
    data class Script(val label: String, val command: String, val server: Boolean)

    private const val SCRIPT = "python3 /root/.local/share/workbench/devtools.py"
    private const val MAX_OUTPUT = 1024 * 1024
    /** Summaries sit at the end of test output; failing paths are rarely further back than this. */
    private const val SUMMARY_INPUT = 512 * 1024
    private const val HISTORY_LIMIT = 20
    private const val LOG_LINES = 12
    /** Set by Run before switching to Files; Files consumes it to show the requested file. */
    const val OPEN_FILE = "runOpenFile"
    /** Ports used by common dev servers: Vite, Next, CRA, Angular, Django, Flask, Rails, Expo and others. */
    private val commonPorts = listOf(3000, 3001, 4000, 4173, 4200, 4321, 5000, 5173, 5174, 6006, 8000, 8080, 8081, 8888, 9000, 19006)
    /** devtools.py probes run off the command queue, one at a time, like CatalogLoader. */
    private val runner = Executors.newSingleThreadExecutor { Thread(it, "workbench-devtools") }.asCoroutineDispatcher()
    // Read and written on the main thread only.
    private val scriptCache = HashMap<String, List<Script>>()
    private val summaryCache = HashMap<String, Pair<String, JSONObject?>>()

    private fun historyKey(project: String) = "runHistory:$project"
    private fun serverPrefix(project: String) = "command:run:$project:"

    /** Runs one devtools.py operation in [directory] inside Debian; blocking, so call it on [runner]. */
    private fun devtools(context: Context, directory: String, args: String, input: String? = null): JSONObject {
        val runtime = AppRuntime(context.applicationContext)
        if (!runtime.ready()) throw IOException("The Workbench runtime is not installed.")
        runtime.prepare()
        val process = runtime.shell(directory, "$SCRIPT $args").start()
        // Diagnostics are not shown, but must be drained so the helper never blocks.
        Thread({
            runCatching { process.errorStream.use { errors -> val sink = ByteArray(8192); while (errors.read(sink) != -1) Unit } }
        }, "workbench-devtools-stderr").start()
        try {
            process.outputStream.use { if (input != null) it.write(input.toByteArray()) }
            val output = ByteArrayOutputStream()
            process.inputStream.use { stream ->
                val buffer = ByteArray(16384)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    if (output.size() + count > MAX_OUTPUT) throw IOException("devtools output exceeded its limit.")
                    output.write(buffer, 0, count)
                }
            }
            return JSONObject(output.toString("UTF-8"))
        } finally {
            if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    /** Project scripts from package.json, pyproject.toml, justfile, Taskfile.yml and Makefile; null when unreadable. */
    private suspend fun scripts(a: MainActivity, project: String): List<Script>? = withContext(runner) {
        runCatching {
            devtools(a, project, "scripts").optJSONArray("scripts").objectList()
                .map { Script(it.getString("label"), it.getString("command"), it.optBoolean("server")) }
        }.getOrNull()
    }

    /** Listening dev servers as (port, address): /proc/net when Android allows it, else a common-port probe. */
    private suspend fun openPorts(a: MainActivity): List<Pair<Int, String>> {
        val listed = withContext(runner) { runCatching { devtools(a, MainActivity.HOME, "ports ${android.os.Process.myUid()}") }.getOrNull() }
        if (listed?.optBoolean("ok") == true) return listed.optJSONArray("ports").objectList().map { it.getInt("port") to it.optString("address", "127.0.0.1") }
        return withContext(Dispatchers.IO) {
            coroutineScope {
                commonPorts.map { port ->
                    async { port.takeIf { runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess } }
                }.awaitAll().filterNotNull().map { it to "127.0.0.1" }
            }
        }
    }

    private fun history(prefs: SharedPreferences, project: String): List<JSONObject> =
        runCatching { JSONArray(prefs.getString(historyKey(project), "[]")) }.getOrNull().objectList()

    /** Starts [command] on the Run lane and records it as the newest history entry. */
    private fun run(a: MainActivity, project: String, command: String) {
        if (!a.execute("run", command, project, null)) return
        val next = JSONArray().put(JSONObject().put("command", command).put("at", System.currentTimeMillis()))
        history(a.prefs, project).filter { it.optString("command") != command }.take(HISTORY_LIMIT - 1).forEach { next.put(it) }
        a.prefs.edit().putString(historyKey(project), next.toString()).apply()
    }

    /** Called by MainActivity when a Run job finishes; [exit] is null when it was interrupted. */
    @JvmStatic fun finishRun(prefs: SharedPreferences, edit: SharedPreferences.Editor, project: String, exit: Int?) {
        val entries = history(prefs, project)
        val latest = entries.firstOrNull() ?: return
        if (latest.has("exit") || latest.has("interrupted")) return
        if (exit == null) latest.put("interrupted", true) else latest.put("exit", exit)
        edit.putString(historyKey(project), JSONArray(entries).toString())
    }

    private fun openInFiles(a: MainActivity, path: String) {
        if (a.busy()) { a.message("Wait for the current operation before opening a file."); return }
        a.prefs.edit().putBoolean(OPEN_FILE, true).apply()
        a.save("workspace:file", "")
        a.workspace("file", JSONObject().put("path", path))
        a.select("Files")
    }

    @Composable fun Run(a: MainActivity) {
        val project = a.project()
        @Suppress("UNUSED_VARIABLE") val observed = rememberPrefsRevision(a) {
            it == "runPending" || it == "run:$project" || it == historyKey(project) || it == "terminalRevision"
        }
        val busy = a.runBusy()
        var command by rememberSaveable(project) { mutableStateOf(a.stored("command")) }
        var pane by rememberSaveable(project) { mutableStateOf("Output") }
        val output = a.stored("run")
        fun fill(value: String) { command = value; a.save("command", value) }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(command, { fill(it) }, Modifier.weight(1f), placeholder = { Text("Shell command") }, maxLines = 4,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    shape = RoundedCornerShape(14.dp),
                    colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer, focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent),
                    leadingIcon = { Text("$", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary) },
                    trailingIcon = if (command.isBlank()) null else ({ IconButton(onClick = { fill("") }) { Icon(Icons.Default.Close, "Clear command") } }))
                if (busy) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Loading.Spinner() }
                else FilledIconButton(onClick = { pane = "Output"; run(a, project, command) }, enabled = command.isNotBlank()) {
                    Icon(Icons.Default.PlayArrow, "Run command")
                }
            }
            Shortcuts(a, project, busy) { script -> fill(script); pane = "Output"; run(a, project, script) }
            TestSummary(a, project, output, busy)
            val servers = TerminalPane.activeSessions().count { it.key.startsWith(serverPrefix(project)) }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                listOf("Output", "History", "Servers").forEach { name ->
                    val active = pane == name
                    Column(Modifier.weight(1f).selectable(active, role = Role.Tab) { pane = name }) {
                        Box(Modifier.heightIn(min = 46.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(if (name == "Servers" && servers > 0) "Servers ($servers)" else name, style = MaterialTheme.typography.labelLarge,
                                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider(thickness = 2.dp, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
            when (pane) {
                "History" -> History(a, project, busy, Modifier.weight(1f), { pane = "Output"; run(a, project, it) }, ::fill)
                "Servers" -> Servers(a, project, Modifier.weight(1f))
                else -> if (output.isBlank()) {
                    Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Terminal, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(if (busy) "Waiting for output…" else "Run a command to see output here.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else SelectionContainer(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState()).padding(12.dp)) {
                    Text(output, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
        }
    }

    @Composable private fun Shortcuts(a: MainActivity, project: String, busy: Boolean, run: (String) -> Unit) {
        var scripts by remember(project) { mutableStateOf(scriptCache[project]) }
        LaunchedEffect(project) {
            val found = scripts(a, project)
            if (found != null) scriptCache[project] = found
            scripts = found ?: scripts ?: emptyList()
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AssistChip(onClick = { a.terminal() }, label = { Text("Terminal") }, leadingIcon = { Icon(Icons.Default.Terminal, null, Modifier.size(18.dp)) })
            if (scripts == null) Loading.Spinner(size = 18.dp)
            scripts?.forEach { script ->
                AssistChip(
                    onClick = {
                        // Servers keep running, so they get their own terminal instead of blocking Run.
                        if (script.server) a.terminalCommand("run:$project:${script.command}", "${project.substringAfterLast('/')} · ${script.label}",
                            "cd -- " + MainActivity.quote(project) + " && " + script.command)
                        else run(script.command)
                    },
                    enabled = script.server || !busy,
                    label = { Text(script.label) },
                    leadingIcon = { Icon(if (script.server) Icons.Default.Terminal else Icons.Default.PlayArrow, null, Modifier.size(18.dp)) }
                )
            }
            AssistChip(onClick = { run("git status --short") }, enabled = !busy, label = { Text("git status") })
        }
    }

    /** Pass/fail counts and failing files for the last finished Run output. */
    @Composable private fun TestSummary(a: MainActivity, project: String, output: String, busy: Boolean) {
        val finished = !busy && output.takeLast(256).contains("\n[exit ")
        var summary by remember(project) { mutableStateOf(summaryCache[project]?.takeIf { it.first == output }?.second) }
        LaunchedEffect(project, output, finished) {
            if (!finished) { summary = null; return@LaunchedEffect }
            summaryCache[project]?.takeIf { it.first == output }?.let { summary = it.second; return@LaunchedEffect }
            val input = output.takeLast(SUMMARY_INPUT)
            val result = withContext(runner) { runCatching { devtools(a, project, "summary", input).optJSONObject("summary") }.getOrNull() }
            summaryCache[project] = output to result
            summary = result
        }
        val shown = summary ?: return
        val failed = shown.optInt("failed") > 0
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuggestionChip(onClick = {}, label = { Text(shown.optString("label")) }, icon = {
                Icon(if (failed) Icons.Default.ErrorOutline else Icons.Default.CheckCircle, null, Modifier.size(18.dp),
                    tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            })
            shown.optJSONArray("failures").objectList().forEach { failure ->
                val path = failure.getString("path")
                val line = failure.optInt("line")
                AssistChip(onClick = { openInFiles(a, path) }, label = { Text(path.substringAfterLast('/') + if (line > 0) ":$line" else "") },
                    leadingIcon = { Icon(Icons.Default.Description, null, Modifier.size(18.dp)) })
            }
        }
    }

    @Composable private fun History(a: MainActivity, project: String, busy: Boolean, modifier: Modifier, rerun: (String) -> Unit, fill: (String) -> Unit) {
        val entries = history(a.prefs, project)
        if (entries.isEmpty()) {
            Text("No commands yet", modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return
        }
        LazyColumn(modifier.fillMaxWidth()) {
            itemsIndexed(entries) { index, entry ->
                val command = entry.optString("command")
                val running = index == 0 && busy && !entry.has("exit") && !entry.has("interrupted")
                val exit = if (entry.has("exit")) entry.optInt("exit") else null
                val status = when {
                    exit != null -> "exit $exit"
                    entry.optBoolean("interrupted") -> "interrupted"
                    running -> "running"
                    else -> ""
                }
                val time = DateUtils.getRelativeTimeSpanString(entry.optLong("at"), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
                ListItem(
                    headlineContent = { Text(command, maxLines = 2, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
                    supportingContent = { Text(listOf(status, time).filter { it.isNotEmpty() }.joinToString(" · ")) },
                    leadingContent = {
                        when {
                            running -> Loading.Spinner(size = 18.dp)
                            exit == 0 -> Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                            exit != null || entry.optBoolean("interrupted") -> Icon(Icons.Default.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                            else -> Icon(Icons.Default.History, null)
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.combinedClickable(onClickLabel = "Run again", onLongClickLabel = "Edit command",
                        onClick = { rerun(command) }, onLongClick = { fill(command) })
                )
            }
        }
    }

    /** Dev servers started from Run, with their latest screen lines, plus listening ports. */
    @Composable private fun Servers(a: MainActivity, project: String, modifier: Modifier) {
        var tick by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(2000)
                if (a.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) tick++
            }
        }
        var stopKey by remember { mutableStateOf<String?>(null) }
        // Keyed on tick: the session list and their logs refresh every two seconds while visible.
        val sessions = remember(tick) { TerminalPane.activeSessions().filter { it.key.startsWith(serverPrefix(project)) }.sortedBy { it.title } }
        Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Ports(a)
            sessions.forEach { session ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(session.title.substringAfter(" · "), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(TerminalPane.screenTail(session.key, LOG_LINES).orEmpty(), Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace, fontSize = 11.sp, softWrap = false, maxLines = LOG_LINES)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                a.startActivity(Intent(a, TerminalActivity::class.java).putExtra("project", session.project)
                                    .putExtra("sessionKey", session.key).putExtra("title", session.title).putExtra("requireExisting", true))
                            }) { Icon(Icons.Default.Terminal, null, Modifier.size(18.dp)); Text("Open terminal", Modifier.padding(start = 8.dp)) }
                            if (session.closing) Loading.Spinner(size = 18.dp)
                            else TextButton(onClick = { stopKey = session.key }) { Icon(Icons.Default.Stop, null, Modifier.size(18.dp)); Text("Stop", Modifier.padding(start = 8.dp)) }
                        }
                    }
                }
            }
        }
        val selected = sessions.firstOrNull { it.key == stopKey }
        if (selected != null) AlertDialog(
            onDismissRequest = { stopKey = null },
            title = { Text("Stop ${selected.title.substringAfter(" · ")}?") },
            text = { Text("Ends this terminal and anything running in it.") },
            confirmButton = { TextButton(onClick = { TerminalPane.closeSession(selected.key); stopKey = null }) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { stopKey = null }) { Text("Cancel") } }
        )
    }

    @Composable private fun Ports(a: MainActivity) {
        var ports by remember { mutableStateOf<List<Pair<Int, String>>?>(null) }
        var scan by remember { mutableIntStateOf(0) }
        LaunchedEffect(scan) { ports = null; ports = openPorts(a) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Listening ports", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Loading.BarAction(ports == null) { IconButton(onClick = { scan++ }) { Icon(Icons.Default.Refresh, "Scan for running servers") } }
        }
        val found = ports ?: return
        if (found.isEmpty()) Text("None found", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            found.forEach { (port, address) ->
                val host = if (address == "::1") "[::1]" else "127.0.0.1"
                AssistChip(onClick = { PreviewActivity.open(a, "http://$host:$port/", a.project()) },
                    label = { Text("localhost:$port") }, leadingIcon = { Icon(Icons.Default.Language, null, Modifier.size(18.dp)) })
            }
            AssistChip(onClick = { PreviewActivity.open(a, "", a.project()) },
                label = { Text("Browser") }, leadingIcon = { Icon(Icons.Default.TravelExplore, null, Modifier.size(18.dp)) })
        }
    }
}
