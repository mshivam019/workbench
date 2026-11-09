package dev.pocket.workbench

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * In-app browser for previewing dev servers. It keeps the page's console output so errors can be
 * added to the project's chat draft. Only http and https load; other schemes are refused.
 */
class PreviewActivity : ComponentActivity() {
    private data class Line(val level: String, val text: String)

    private var web: WebView? = null
    private var address by mutableStateOf("")
    private var loading by mutableStateOf(false)
    private var canBack by mutableStateOf(false)
    private var canForward by mutableStateOf(false)
    private var loadError by mutableStateOf("")
    private val console = mutableStateListOf<Line>()

    companion object {
        private const val MAX_LINES = 300

        @JvmStatic fun open(context: Context, url: String, project: String) {
            context.startActivity(Intent(context, PreviewActivity::class.java).putExtra("url", url).putExtra("project", project))
        }

        /** The URL to load, or null when it is not plain http(s). Bare host:port gets http://. */
        internal fun normalize(input: String): String? {
            val value = input.trim()
            if (value.isEmpty() || value.any { it.isISOControl() || it.isWhitespace() }) return null
            val withScheme = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(value)) value else "http://$value"
            val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()
            return if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) withScheme else null
        }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        address = state?.getString("address") ?: intent.getStringExtra("url").orEmpty()
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = remember(dark) { WorkbenchUi.appColors(this, dark) }
            MaterialExpressiveTheme(colorScheme = colors) { Screen() }
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("address", web?.url ?: address)
    }

    override fun onDestroy() {
        web?.apply { stopLoading(); destroy() }
        web = null
        super.onDestroy()
    }

    private fun load(input: String) {
        val url = normalize(input)
        if (url == null) { loadError = "Enter an http or https address, such as localhost:5173."; return }
        loadError = ""
        address = url
        web?.loadUrl(url)
    }

    private fun record(level: String, text: String) {
        if (console.size >= MAX_LINES) console.removeAt(0)
        console.add(Line(level, text))
    }

    private fun errors() = console.filter { it.level == "error" || it.level == "warning" }

    private fun sendToChat() {
        val project = intent.getStringExtra("project").orEmpty()
        if (project.isEmpty()) { Toast.makeText(this, "Open a project to send errors to its chat.", Toast.LENGTH_SHORT).show(); return }
        val lines = errors().ifEmpty { console.toList() }.takeLast(40)
        if (lines.isEmpty()) return
        val prefs = getSharedPreferences(RuntimeService.PREFS, 0)
        val draft = prefs.getString("prompt:$project", "").orEmpty()
        val report = "The page at ${web?.url ?: address} logged these console messages:\n```\n" +
            lines.joinToString("\n") { "[${it.level}] ${it.text}" } + "\n```\n"
        prefs.edit().putString("prompt:$project", if (draft.isBlank()) report else draft.trimEnd() + "\n\n" + report).apply()
        Toast.makeText(this, "Added to the chat draft.", Toast.LENGTH_SHORT).show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context) = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportMultipleWindows(false)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") return false
                Toast.makeText(context, "Blocked a ${scheme ?: "non-web"} link.", Toast.LENGTH_SHORT).show()
                return true
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loading = true; loadError = ""; address = url ?: address
                record("info", "Loading ${url.orEmpty()}")
            }
            override fun onPageFinished(view: WebView, url: String?) {
                loading = false; address = url ?: address
                canBack = view.canGoBack(); canForward = view.canGoForward()
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                address = url ?: address; canBack = view.canGoBack(); canForward = view.canGoForward()
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) { record("error", "${error.description} · ${request.url}"); return }
                loading = false
                loadError = "${error.description}. Is the dev server running?"
                record("error", "${error.description} · ${request.url}")
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val level = when (message.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "error"
                    ConsoleMessage.MessageLevel.WARNING -> "warning"
                    ConsoleMessage.MessageLevel.DEBUG -> "debug"
                    else -> "log"
                }
                val source = message.sourceId()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                record(level, message.message() + (source?.let { " ($it:${message.lineNumber()})" } ?: ""))
                return true
            }
        }
        web = this
        normalize(address)?.let { loadUrl(it) }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun Screen() {
        var field by remember { mutableStateOf(address) }
        var editing by remember { mutableStateOf(false) }
        var showConsole by remember { mutableStateOf(false) }
        LaunchedEffect(address) { if (!editing) field = address }
        BackHandler { if (showConsole) showConsole = false else if (web?.canGoBack() == true) web?.goBack() else finish() }
        val problems = console.count { it.level == "error" }
        Scaffold(
            topBar = {
                Column(Modifier.statusBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "Close browser") }
                        OutlinedTextField(
                            field, { field = it; editing = true }, Modifier.weight(1f), singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            placeholder = { Text("localhost:5173") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { editing = false; load(field) })
                        )
                        Loading.BarAction(loading) {
                            IconButton(onClick = { web?.reload() }) { Icon(Icons.Default.Refresh, "Reload") }
                        }
                    }
                }
            },
            bottomBar = {
                BottomAppBar(Modifier.navigationBarsPadding().imePadding()) {
                    IconButton(onClick = { web?.goBack() }, enabled = canBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    IconButton(onClick = { web?.goForward() }, enabled = canForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, "Forward") }
                    Spacer(Modifier.weight(1f))
                    BadgedBox(badge = { if (problems > 0) Badge { Text(problems.toString()) } }) {
                        IconButton(onClick = { showConsole = true }) { Icon(Icons.Default.Code, "Console") }
                    }
                    IconButton(onClick = {
                        val url = normalize(web?.url ?: address) ?: return@IconButton
                        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        catch (_: ActivityNotFoundException) { Toast.makeText(this@PreviewActivity, "No browser is available.", Toast.LENGTH_SHORT).show() }
                    }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open in another browser") }
                }
            }
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                AndroidView(factory = { createWebView(it) }, modifier = Modifier.fillMaxSize())
                if (loadError.isNotBlank()) Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.align(Alignment.TopCenter).padding(12.dp)) {
                    Text(loadError, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if (showConsole) ModalBottomSheet(onDismissRequest = { showConsole = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Console", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { console.clear() }, enabled = console.isNotEmpty()) { Text("Clear") }
                    TextButton(onClick = { sendToChat(); showConsole = false }, enabled = console.isNotEmpty()) { Text(if (errors().isEmpty()) "Send to chat" else "Send errors to chat") }
                }
                if (console.isEmpty()) Text("No console output yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SelectionContainer {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(console.toList()) { line ->
                            Text("[${line.level}] ${line.text}", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                                color = when (line.level) {
                                    "error" -> MaterialTheme.colorScheme.error
                                    "warning" -> MaterialTheme.colorScheme.tertiary
                                    else -> MaterialTheme.colorScheme.onSurface
                                })
                        }
                    }
                }
            }
        }
    }
}
