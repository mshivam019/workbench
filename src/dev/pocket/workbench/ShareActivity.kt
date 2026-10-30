package dev.pocket.workbench

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Receives files shared from other apps and saves them into a project or the project's chat draft.
 * It stays open until copying finishes, because the sender's read grant ends with this activity.
 */
class ShareActivity : ComponentActivity() {
    private val preparer = Executors.newSingleThreadExecutor()
    private var sources by mutableStateOf<List<SharedSource>?>(null)
    private var error by mutableStateOf("")
    private var working by mutableStateOf(false)

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uris = sharedUris(intent)
        val text = if (uris.isEmpty()) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() } else null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() } ?: "Shared text"
        preparer.execute {
            try {
                val prepared = uris.map { SharedSource.of(this, it) } + listOfNotNull(text?.let { SharedSource.text("$subject.txt", it) })
                runOnUiThread { sources = prepared; if (prepared.isEmpty()) error = "Nothing to share." }
            } catch (failure: IOException) {
                runOnUiThread { sources = emptyList(); error = failure.message ?: "Could not read the shared files." }
            }
        }
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = remember(dark) { WorkbenchUi.appColors(this, dark) }
            MaterialExpressiveTheme(colorScheme = colors) { Screen() }
        }
    }

    override fun onDestroy() {
        preparer.shutdown()
        super.onDestroy()
    }

    private fun sharedUris(intent: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> stream(intent)?.let(uris::add)
            Intent.ACTION_SEND_MULTIPLE -> streams(intent)?.let(uris::addAll)
        }
        if (uris.isEmpty()) intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add) }
        return uris.distinct()
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<Uri>? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)

    private fun save(project: String, items: List<SharedSource>) {
        working = true; error = ""
        PhoneImport.importShared(this, project, items) { ok, outcome ->
            working = false
            if (ok) { Toast.makeText(applicationContext, outcome, Toast.LENGTH_LONG).show(); finish() } else error = outcome
        }
    }

    private fun attach(project: String, items: List<SharedSource>) {
        working = true; error = ""
        ChatAttachments.attachShared(this, project, items) { failure ->
            working = false
            if (failure == null) {
                startActivity(Intent(AppLaunch.OPEN_PROJECT).setClass(this, MainActivity::class.java)
                    .putExtra(AppLaunch.EXTRA_PATH, project).putExtra(AppLaunch.EXTRA_TAB, "Chat").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            } else error = failure
        }
    }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
    @Composable private fun Screen() {
        val prefs = remember { getSharedPreferences(RuntimeService.PREFS, 0) }
        val projects = remember { AppLaunch.projects(prefs) }
        val ready = remember { AppRuntime(this).ready() }
        var selected by rememberSaveable { mutableStateOf(prefs.getString("project", "")?.takeIf { it in projects } ?: projects.firstOrNull()) }
        val items = sources
        // Leaving mid-copy would revoke the sender's read grant.
        BackHandler(working) {}
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Share to Workbench") },
                    navigationIcon = { IconButton(onClick = { finish() }, enabled = !working) { Icon(Icons.Default.Close, "Cancel") } },
                    actions = { Loading.BarAction(working) }
                )
            },
            bottomBar = {
                val enabled = ready && !working && selected != null && !items.isNullOrEmpty()
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { attach(selected!!, items!!) }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("Attach to chat") }
                    Button(onClick = { save(selected!!, items!!) }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("Save to project") }
                }
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (items == null) { Loading.Placeholder(modifier = Modifier.weight(1f)); return@Column }
                if (items.isNotEmpty()) {
                    val names = items.map { it.safeName("file", 200) }
                    Text(
                        names.take(3).joinToString(", ") + if (names.size > 3) " +${names.size - 3}" else "",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
                val message = when {
                    error.isNotEmpty() -> error
                    !ready -> "Install the Workbench runtime first."
                    projects.isEmpty() -> "No projects yet."
                    else -> ""
                }
                if (message.isNotEmpty()) Text(message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error)
                LazyColumn(Modifier.weight(1f)) {
                    items(projects, key = { it }) { path ->
                        val parent = path.substringBeforeLast('/').takeIf { it != "/root/GitHub" }?.replaceFirst(Regex("^/root"), "~")
                        ListItem(
                            headlineContent = { Text(path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = parent?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                            leadingContent = { RadioButton(selected = selected == path, onClick = null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable(enabled = !working) { selected = path }
                        )
                    }
                }
            }
        }
    }
}
