package dev.pocket.workbench

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Explicit local Git shortcuts. Existing workspace jobs retain results and errors. */
internal object GitActionsUi {
    @Composable fun Actions(a: MainActivity, project: String, state: JSONObject, busy: Boolean, modifier: Modifier = Modifier) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(a) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        var mode by rememberSaveable(project) { mutableStateOf("") }
        var branch by rememberSaveable(project) { mutableStateOf("") }
        var target by rememberSaveable(project) { mutableStateOf("") }
        var submitted by remember(project) { mutableStateOf("") }
        var attempted by remember(project) { mutableStateOf(false) }
        val listing = remember(revision, project) {
            try { JSONObject(a.stored("workspace:branches")) } catch (_: Exception) { JSONObject() }
        }
        val error = remember(revision) { a.prefs.getString("lastError", "") ?: "" }
        val pending = remember(revision) { a.prefs.getString("pending", "") ?: "" }
        val dirty = (state.optJSONArray("staged")?.length() ?: 0) > 0 || (state.optJSONArray("unstaged")?.length() ?: 0) > 0
        LaunchedEffect(pending, submitted) {
            if (submitted.isNotEmpty() && pending != submitted) {
                submitted = ""
                if (a.prefs.getString("lastError", "").isNullOrEmpty()) mode = ""
            }
        }
        fun open(value: String) {
            mode = value
            attempted = false
            branch = ""
            target = ""
            if (value == "switch" || value == "checkout") {
                a.save("workspace:branches", "")
                a.workspace("branches", JSONObject())
            }
        }
        fun submit(op: String, request: JSONObject) {
            attempted = true
            a.workspace(op, request)
            submitted = a.prefs.getString("pending", "") ?: ""
        }
        Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { open("switch") }, enabled = !busy) { Text("Switch") }
            TextButton(onClick = { open("create") }, enabled = !busy) { Text("New branch") }
            TextButton(onClick = { open("checkout") }, enabled = !busy) { Text("Commit / tag") }
            TextButton(onClick = { open("pull") }, enabled = !busy) { Text("Pull") }
        }
        if (mode.isEmpty()) return
        val working = busy || submitted.isNotEmpty()
        val branches = listing.optJSONArray("branches")
        val tags = listing.optJSONArray("tags")
        val selectedCurrent = if (branches == null) false else (0 until branches.length()).any {
            val row = branches.getJSONObject(it)
            row.optString("name") == branch && row.optBoolean("current")
        }
        AlertDialog(
            onDismissRequest = { if (!working) mode = "" },
            title = { Text(when (mode) { "switch" -> "Switch branch"; "create" -> "Create and switch branch"; "checkout" -> "Detached checkout"; else -> "Pull fast-forward only" }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("On ${state.optString("branch", "—")}", style = MaterialTheme.typography.labelLarge)
                    if (dirty) Text("Commit or move your changes first. Nothing is stashed or discarded.", color = MaterialTheme.colorScheme.error)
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
                    } else {
                        Text("Fast-forwards from the upstream branch. Diverged history is refused.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (working) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Loading.Spinner(size = 32.dp) }
                    if (error.isNotEmpty() && (attempted || mode == "switch" || mode == "checkout")) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            },
            dismissButton = { TextButton(onClick = { mode = "" }, enabled = !working) { Text("Cancel") } },
            confirmButton = {
                val valid = when (mode) { "switch" -> branch.isNotBlank() && !selectedCurrent; "create" -> branch.isNotBlank(); "checkout" -> target.isNotBlank(); else -> true }
                Button(onClick = {
                    when (mode) {
                        "switch", "create" -> submit("switch", JSONObject().put("branch", branch).put("create", mode == "create"))
                        "checkout" -> submit("checkout", JSONObject().put("revision", target).put("detached", true))
                        else -> submit("pull", JSONObject())
                    }
                }, enabled = valid && !working && !dirty) {
                    Text(when (mode) { "switch" -> "Switch"; "create" -> "Create & switch"; "checkout" -> "Checkout detached"; else -> "Pull ff-only" })
                }
            }
        )
    }
}
