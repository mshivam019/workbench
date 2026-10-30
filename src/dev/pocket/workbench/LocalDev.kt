package dev.pocket.workbench

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/** Local development helpers for the Run tab: the project's own scripts and running dev servers. */
internal object LocalDev {
    data class Script(val label: String, val command: String, val server: Boolean)

    private val serverNames = Regex("(?i)^(dev|start|serve|preview|watch|storybook)([:._-].*)?$")
    /** Ports used by common dev servers: Vite, Next, CRA, Angular, Django, Flask, Rails, Expo and others. */
    private val commonPorts = listOf(3000, 3001, 4000, 4173, 4200, 4321, 5000, 5173, 5174, 6006, 8000, 8080, 8081, 8888, 9000, 19006)

    /** Reads package.json scripts and Makefile targets straight from the project inside Debian. */
    fun scripts(a: MainActivity, project: String): List<Script> {
        val root = File(AppRuntime(a).rootfs, project.removePrefix("/"))
        val found = ArrayList<Script>()
        runCatching {
            val scripts = JSONObject(File(root, "package.json").readText()).optJSONObject("scripts")
            val manager = when {
                File(root, "pnpm-lock.yaml").isFile -> "pnpm"
                File(root, "bun.lock").isFile || File(root, "bun.lockb").isFile -> "bun"
                File(root, "yarn.lock").isFile -> "yarn"
                else -> "npm"
            }
            scripts?.keys()?.forEach { name ->
                if (name.matches(Regex("[A-Za-z0-9:._-]+"))) found += Script(name, "$manager run $name", serverNames.matches(name))
            }
        }
        runCatching {
            Regex("(?m)^([A-Za-z0-9][A-Za-z0-9_.-]*):(?!=)").findAll(File(root, "Makefile").readText()).map { it.groupValues[1] }
                .distinct().take(12).forEach { found += Script("make $it", "make $it", serverNames.matches(it)) }
        }
        return found
    }

    /** Ports with something listening on loopback; Workbench's runtime shares the phone's loopback. */
    suspend fun openPorts(): List<Int> = withContext(Dispatchers.IO) {
        coroutineScope {
            commonPorts.map { port ->
                async { port.takeIf { runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess } }
            }.awaitAll().filterNotNull()
        }
    }

    @Composable fun Shortcuts(a: MainActivity, project: String, busy: Boolean, run: (String) -> Unit) {
        val scripts = remember(project) { scripts(a, project) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(onClick = { a.terminal() }, label = { Text("Terminal") }, leadingIcon = { Icon(Icons.Default.Terminal, null, Modifier.size(18.dp)) })
            scripts.forEach { script ->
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

    @Composable fun Ports(a: MainActivity) {
        var ports by remember { mutableStateOf<List<Int>?>(null) }
        var scan by remember { mutableIntStateOf(0) }
        LaunchedEffect(scan) { ports = null; ports = openPorts() }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Running servers", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Loading.BarAction(ports == null) { IconButton(onClick = { scan++ }) { Icon(Icons.Default.Refresh, "Scan for running servers") } }
        }
        val found = ports ?: return
        if (found.isEmpty()) Text("None on common dev ports", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            found.forEach { port ->
                AssistChip(onClick = {
                    try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:$port/"))) }
                    catch (_: ActivityNotFoundException) { a.message("No browser is available.") }
                }, label = { Text("localhost:$port") }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp)) })
            }
        }
    }
}
