package dev.pocket.workbench

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Explicit Git shortcuts, remote sync and pull requests. Existing workspace jobs retain results and errors. */
internal object GitActionsUi {
    /** Modes that move HEAD or the working tree and therefore require a clean tree. */
    private val treeModes = setOf("switch", "create", "checkout", "pull")

    /** True when the branch is the remote's default; without a known default, main/master count as default. */
    fun onDefaultBranch(state: JSONObject): Boolean {
        val branch = state.optString("branch")
        val default = state.optString("defaultBranch")
        return if (default.isNotEmpty()) branch == default else branch == "main" || branch == "master"
    }

    /** The newer of the last pull-request status check and creation for the current branch. */
    private fun pullRequest(a: MainActivity, branch: String): JSONObject? =
        listOf("workspace:pr-status", "workspace:pr-create").map { jsonObject(a.stored(it)) }
            .filter { it.has("state") && it.optString("branch") == branch }
            .maxByOrNull { it.optDouble("at", 0.0) }

    @Composable fun Actions(a: MainActivity, project: String, state: JSONObject, busy: Boolean, mode: String, onMode: (String) -> Unit, modifier: Modifier = Modifier) {
        val revision = rememberPrefsRevision(a)
        var branch by rememberSaveable(project) { mutableStateOf("") }
        var target by rememberSaveable(project) { mutableStateOf("") }
        var title by rememberSaveable(project) { mutableStateOf("") }
        var body by rememberSaveable(project) { mutableStateOf("") }
        var submitted by remember(project) { mutableStateOf("") }
        var attempted by remember(project) { mutableStateOf(false) }
        // Background jobs (fetch, PR check) show their spinner on the control that started them.
        var backgroundJob by remember(project) { mutableStateOf("" to "") }
        // Reset dialog fields only when a dialog is newly opened, not when it is restored after recreation.
        var opened by rememberSaveable(project) { mutableStateOf("") }
        val listing = remember(revision, project) {
            try { JSONObject(a.stored("workspace:branches")) } catch (_: Exception) { JSONObject() }
        }
        val error = remember(revision) { a.prefs.getString("lastError", "") ?: "" }
        val pending = remember(revision) { a.prefs.getString("pending", "") ?: "" }
        val dirty = (state.optJSONArray("staged")?.length() ?: 0) > 0 || (state.optJSONArray("unstaged")?.length() ?: 0) > 0
        val current = state.optString("branch")
        val detached = state.optBoolean("detached")
        val hasRemote = (state.optJSONArray("remotes")?.length() ?: 0) > 0
        val pr = remember(revision, current) { pullRequest(a, current) }
        LaunchedEffect(pending, submitted) {
            if (submitted.isNotEmpty() && pending != submitted) {
                submitted = ""
                if (a.prefs.getString("lastError", "").isNullOrEmpty()) onMode("")
            }
        }
        LaunchedEffect(mode) {
            if (mode == opened) return@LaunchedEffect
            opened = mode
            attempted = false
            branch = ""
            target = ""
            if (mode == "switch" || mode == "checkout") {
                a.save("workspace:branches", "")
                a.workspace("branches", JSONObject())
            }
            if (mode == "pr" && title.isBlank()) title = pr?.optString("suggestedTitle").orEmpty()
        }
        // A created pull request clears the draft; a failure keeps it for another attempt.
        LaunchedEffect(pr?.optDouble("at")) { if (pr != null && pr.has("output") && pr.optJSONObject("pr") != null) { title = ""; body = "" } }
        fun submit(op: String, request: JSONObject) {
            attempted = true
            a.workspace(op, request)
            submitted = a.prefs.getString("pending", "") ?: ""
        }
        fun background(op: String) {
            a.workspace(op, JSONObject())
            backgroundJob = op to (a.prefs.getString("pending", "") ?: "")
        }
        fun running(op: String) = backgroundJob.first == op && backgroundJob.second.isNotEmpty() && backgroundJob.second == pending

        Column(modifier.fillMaxWidth()) {
            if (hasRemote && !detached) RemoteRow(state, busy, running("fetch"), { background("fetch") }) { onMode("pull") }
            if (hasRemote && !detached && !onDefaultBranch(state)) PullRequestRow(a, pr, busy, running("pr-status"), { background("pr-status") }) { onMode("pr") }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onMode("switch") }, enabled = !busy) { Text("Switch") }
                TextButton(onClick = { onMode("create") }, enabled = !busy) { Text("New branch") }
                TextButton(onClick = { onMode("checkout") }, enabled = !busy) { Text("Commit / tag") }
            }
        }
        if (mode.isEmpty()) return
        val working = busy || submitted.isNotEmpty()
        val branches = listing.optJSONArray("branches")
        val tags = listing.optJSONArray("tags")
        val selectedCurrent = if (branches == null) false else (0 until branches.length()).any {
            val row = branches.getJSONObject(it)
            row.optString("name") == branch && row.optBoolean("current")
        }
        val setUpstream = state.optString("upstream").isEmpty() || state.optBoolean("upstreamGone")
        val ahead = state.optInt("ahead")
        val behind = state.optInt("behind")
        val pushed = !setUpstream && ahead == 0
        AlertDialog(
            onDismissRequest = { if (!working) onMode("") },
            title = { Text(when (mode) {
                "switch" -> "Switch branch"; "create" -> "Create and switch branch"; "checkout" -> "Detached checkout"
                "push" -> "Push to ${state.optString("remote")}?"; "pr" -> "Create pull request"; else -> "Pull fast-forward only"
            }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("On ${state.optString("branch", "—")}", style = MaterialTheme.typography.labelLarge)
                    if (dirty && mode in treeModes) Text("Commit or move your changes first. Nothing is stashed or discarded.", color = MaterialTheme.colorScheme.error)
                    if (mode == "switch") {
                        Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                            if (branches != null) for (index in 0 until branches.length()) {
                                val row = branches.getJSONObject(index)
                                val name = row.getString("name")
                                ListItem(
                                    headlineContent = { Text(name) },
                                    supportingContent = row.optString("upstream").takeIf { it.isNotEmpty() && !row.optBoolean("current") }?.let { { Text(it) } },
                                    leadingContent = { RadioButton(selected = branch == name, onClick = null) },
                                    modifier = Modifier.clickable(enabled = !working) { branch = name }
                                )
                            }
                            if (!working && (branches?.length() ?: 0) == 0) Text("No branches yet. Make a first commit.")
                        }
                        TextButton(onClick = { a.workspace("branches", JSONObject()) }, enabled = !working) { Text("Refresh branches") }
                    } else if (mode == "create") {
                        Text("Creates the branch at the current commit and switches to it.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(branch, { branch = it }, label = { Text("New branch name") }, singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                    } else if (mode == "checkout") {
                        Text("Checks out a commit or tag without a branch. Create a branch before committing.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(target, { target = it }, label = { Text("Commit ID or tag") }, singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                        if ((tags?.length() ?: 0) > 0) {
                            Text("Local tags", style = MaterialTheme.typography.labelLarge)
                            Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                                if (tags != null) for (index in 0 until tags.length()) {
                                    val tag = tags.getString(index)
                                    TextButton(onClick = { target = tag }, enabled = !working) { Text(tag) }
                                }
                            }
                        }
                    } else if (mode == "push") {
                        // Safety-critical: show exactly where committed history goes before it leaves the phone.
                        Text("${state.optString("branch")} → ${state.optString("remote")}/${state.optString("remoteBranch")}", style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer { Text(state.optString("remoteUrl"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                        if (setUpstream) Text("Sets ${state.optString("remote")}/${state.optString("remoteBranch")} as upstream.", style = MaterialTheme.typography.bodySmall)
                        else if (ahead == 0) Text("Nothing to push.", style = MaterialTheme.typography.bodySmall)
                        else Text("$ahead ${if (ahead == 1) "commit" else "commits"}", style = MaterialTheme.typography.bodySmall)
                        if (behind > 0) Text("Remote has $behind ${if (behind == 1) "commit" else "commits"} not here. Pull first; the push will be rejected.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    } else if (mode == "pr") {
                        Text("${state.optString("remoteBranch")} → default branch", style = MaterialTheme.typography.bodyMedium)
                        if (!pushed) Text("Push this branch first.", color = MaterialTheme.colorScheme.error)
                        else {
                            OutlinedTextField(title, { title = it.replace('\n', ' ') }, label = { Text("Title") }, singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(body, { body = it }, label = { Text("Description") }, minLines = 3, enabled = !working, modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        Text("Fast-forwards from the upstream branch. Diverged history is refused.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (working) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Loading.Spinner(size = 32.dp) }
                    if (error.isNotEmpty() && (attempted || mode == "switch" || mode == "checkout")) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            },
            dismissButton = { TextButton(onClick = { onMode("") }, enabled = !working) { Text("Cancel") } },
            confirmButton = {
                val valid = when (mode) {
                    "switch" -> branch.isNotBlank() && !selectedCurrent; "create" -> branch.isNotBlank(); "checkout" -> target.isNotBlank()
                    "push" -> setUpstream || ahead > 0; "pr" -> !pushed || title.isNotBlank(); else -> true
                }
                Button(onClick = {
                    when (mode) {
                        "switch", "create" -> submit("switch", JSONObject().put("branch", branch).put("create", mode == "create"))
                        "checkout" -> submit("checkout", JSONObject().put("revision", target).put("detached", true))
                        "push" -> submit("push", JSONObject().apply { listOf("remote", "remoteUrl", "branch", "remoteBranch").forEach { put(it, state.optString(it)) } })
                        "pr" -> if (pushed) submit("pr-create", JSONObject().put("title", title.trim()).put("body", body)) else onMode("push")
                        else -> submit("pull", JSONObject())
                    }
                }, enabled = valid && !working && !(dirty && mode in treeModes)) {
                    Text(when (mode) {
                        "switch" -> "Switch"; "create" -> "Create & switch"; "checkout" -> "Checkout detached"
                        "push" -> "Push"; "pr" -> if (pushed) "Create" else "Push first"; else -> "Pull ff-only"
                    })
                }
            }
        )
    }

    @Composable private fun RemoteRow(state: JSONObject, busy: Boolean, fetching: Boolean, fetch: () -> Unit, pull: () -> Unit) {
        val upstream = state.optString("upstream")
        val ahead = state.optInt("ahead")
        val behind = state.optInt("behind")
        val summary = when {
            upstream.isEmpty() -> "No upstream"
            state.optBoolean("upstreamGone") -> "$upstream · gone"
            ahead == 0 && behind == 0 -> "$upstream · up to date"
            else -> listOfNotNull(upstream, if (ahead > 0) "↑$ahead" else null, if (behind > 0) "↓$behind" else null).joinToString(" ")
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (fetching) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Loading.Spinner() }
            else TextButton(onClick = fetch, enabled = !busy) { Text("Fetch") }
            TextButton(onClick = pull, enabled = !busy && upstream.isNotEmpty() && !state.optBoolean("upstreamGone")) { Text("Pull") }
        }
    }

    @Composable private fun PullRequestRow(a: MainActivity, status: JSONObject?, busy: Boolean, checking: Boolean, check: () -> Unit, create: () -> Unit) {
        val pr = status?.optJSONObject("pr")
        val state = status?.optString("state").orEmpty()
        val message = status?.optString("message").orEmpty()
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (pr != null) "#${pr.optInt("number")} ${pr.optString("title")}" else "Pull request", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = when {
                    pr != null -> {
                        val checks = pr.optJSONObject("checks") ?: JSONObject()
                        val counts = listOf("✓" to checks.optInt("passed"), "✗" to checks.optInt("failed"), "•" to checks.optInt("pending")).filter { it.second > 0 }.joinToString(" ") { it.first + it.second }
                        listOf(state.replaceFirstChar { it.uppercase() }, counts).filter { it.isNotEmpty() }.joinToString(" · ")
                    }
                    state == "none" -> "None"
                    state == "signed-out" -> "GitHub CLI signed out"
                    else -> message
                }
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (state == "signed-out") TextButton(onClick = { a.message(message) }) { Text("Details") }
            if (pr != null) TextButton(onClick = { open(a, pr.optString("url")) }) { Text("Open") }
            if (state == "none") TextButton(onClick = create, enabled = !busy) { Text("Create") }
            if (checking) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Loading.Spinner() }
            else IconButton(onClick = check, enabled = !busy) { Icon(Icons.Default.Refresh, "Check pull request") }
        }
    }

    private fun open(a: MainActivity, url: String) {
        val uri = runCatching { Uri.parse(url) }.getOrNull()?.takeIf { it.scheme.equals("https", true) && !it.host.isNullOrBlank() && it.userInfo == null }
        if (uri == null) { a.message("This pull request link could not be opened."); return }
        try { a.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: ActivityNotFoundException) { a.message("No app can open this link.") }
        catch (_: SecurityException) { a.message("This link could not be opened.") }
    }
}
