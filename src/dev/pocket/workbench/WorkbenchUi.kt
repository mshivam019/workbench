package dev.pocket.workbench

import android.content.SharedPreferences
import android.content.Context
import android.content.res.Configuration
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
object WorkbenchUi {
    @JvmStatic fun show(activity: MainActivity) {
        activity.enableEdgeToEdge()
        activity.setContent {
            val dark=isSystemInDarkTheme()
            MaterialExpressiveTheme(colorScheme = appColors(dark), typography = type) { Workspace(activity) }
        }
    }

    private val type = Typography().run {
        copy(
            titleLarge = titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
            titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
            bodyLarge = bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
            bodyMedium = bodyMedium.copy(lineHeight = 20.sp, letterSpacing = 0.sp),
            labelLarge = labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp)
        )
    }
    private val powderBlue = Color(0xffc7deed)
    private val blueInk = Color(0xff142c3d)
    private val deepBlue = Color(0xff295975)
    private val night = darkColorScheme(
        primary = powderBlue, onPrimary = blueInk, surfaceTint = powderBlue,
        primaryFixed = powderBlue, onPrimaryFixed = blueInk,
        primaryContainer = Color(0xff294455), onPrimaryContainer = Color(0xffdceefb),
        secondary = Color(0xffb9cddb), onSecondary = Color(0xff1a3243),
        secondaryContainer = Color(0xff223542), onSecondaryContainer = Color(0xffdeedf6),
        tertiary = Color(0xffbac8f2), tertiaryContainer = Color(0xff303b56), onTertiaryContainer = Color(0xffdee4ff),
        background = Color(0xff0f1318), surface = Color(0xff0f1318), surfaceDim = Color(0xff0f1318),
        onBackground = Color(0xffecf0f4), onSurface = Color(0xffecf0f4),
        surfaceVariant = Color(0xff29323b), onSurfaceVariant = Color(0xffafbcc7),
        surfaceContainerLowest = Color(0xff090d12), surfaceContainerLow = Color(0xff151b21),
        surfaceContainer = Color(0xff1b222a), surfaceContainerHigh = Color(0xff232c35),
        surfaceContainerHighest = Color(0xff303b46), surfaceBright = Color(0xff36414b),
        outline = Color(0xff81909b), outlineVariant = Color(0xff34414c),
        error = Color(0xffffa99f), errorContainer = Color(0xff412422), onErrorContainer = Color(0xffffccc6),
        inverseSurface = Color(0xffecf0f4), inverseOnSurface = Color(0xff1b222a), inversePrimary = deepBlue
    )
    private val day = lightColorScheme(
        primary = deepBlue, onPrimary = Color.White, surfaceTint = deepBlue,
        primaryFixed = powderBlue, onPrimaryFixed = blueInk,
        primaryContainer = powderBlue, onPrimaryContainer = blueInk,
        secondary = Color(0xff405f73), onSecondary = Color.White,
        secondaryContainer = Color(0xffdeedf6), onSecondaryContainer = Color(0xff1a3243),
        tertiary = Color(0xff475b89), tertiaryContainer = Color(0xffe1e7ff), onTertiaryContainer = Color(0xff1a2b4c),
        background = Color(0xfff9fbfd), surface = Color(0xfff9fbfd),
        onBackground = Color(0xff141e26), onSurface = Color(0xff141e26),
        surfaceVariant = Color(0xffe3ecf2), onSurfaceVariant = Color(0xff4d606d),
        surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff3f7fa),
        surfaceContainer = Color(0xffedf3f7), surfaceContainerHigh = Color(0xffe5edf3),
        surfaceContainerHighest = Color(0xffd9e4ec), surfaceDim = Color(0xffd9e4ec), surfaceBright = Color.White,
        outline = Color(0xff718290), outlineVariant = Color(0xffc7d4de),
        inverseSurface = Color(0xff1b222a), inverseOnSurface = Color(0xffecf0f4), inversePrimary = powderBlue
    )
    internal fun appColors(dark: Boolean) = if (dark) night else day

    @JvmStatic fun terminalColors(context:Context):IntArray {
        val colors=appColors(context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES)
        return intArrayOf(colors.surface.toArgb(),colors.onSurface.toArgb(),colors.primary.toArgb(),colors.surfaceContainerHigh.toArgb())
    }

    private fun JSONObject.objects(name: String) = optJSONArray(name).objects()
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
    private fun array(value: String): JSONArray = try { JSONArray(value) } catch (_: Exception) { JSONArray() }
    private fun obj(value: String): JSONObject = try { JSONObject(value) } catch (_: Exception) { JSONObject() }
    private fun strings(value: String): List<String> = array(value).let { a -> (0 until a.length()).map { a.getString(it) }.filter { it.isNotBlank() } }
    private fun request(vararg values: Pair<String, Any>): JSONObject = JSONObject().apply { values.forEach { (k,v) -> put(k,v) } }

    @Composable private fun Workspace(a: MainActivity) {
        @Suppress("UNUSED_VARIABLE") val observed = rememberPrefsRevision(a)
        if(!AppRuntime(a).ready()) {RuntimeSetup(a,a.busy(),a.prefs.getString("runtimeState","new")?:"new",a.prefs.getString("runtimeStep","")?:"",a.prefs.getString("lastError","")?:"");return}
        val project = a.project()
        val tab = a.prefs.getString("tab", "Chat") ?: "Chat"
        val busy = a.busy()
        var utility by rememberSaveable {mutableStateOf("")}
        var pickingFolder by rememberSaveable {mutableStateOf(false)}
        when(utility){
            "tools"->{ToolsUi.Screen(a,busy){utility=""};return}
            "packages"->{PackagesUi.Screen(a,busy){utility=""};return}
            "storage"->{StorageUi.Screen(a,busy){utility=""};return}
            "ssh"->{SshUi.Screen(a,busy){utility=""};return}
            "files"->{FolderBrowserUi.Screen(a,busy,pickingFolder){utility=""};return}
            "github"->{GithubCloneUi.Screen(a,busy){utility=""};return}
            "sessions"->{TerminalSessionsUi.Screen(a,{utility="ssh"}){utility=""};return}
        }
        var actions by remember { mutableStateOf(false) }
        var newProject by remember { mutableStateOf(false) }
        var publish by remember { mutableStateOf(false) }
        var deleteTarget by remember {mutableStateOf<String?>(null)}
        val changes = obj(a.stored("workspace:changes"))
        LaunchedEffect(project,tab) { if(project.isNotEmpty() && !a.busy() && (tab=="Changes"||changes.length()==0)) a.workspace("changes", JSONObject()) }
        BackHandler(project.isNotEmpty()) {a.projects()}
        val chatOpen = project.isNotEmpty() && tab == "Chat"
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = { if (!chatOpen) TopAppBar(
                title = { Column {
                    if (project.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(30.dp).background(MaterialTheme.colorScheme.primaryFixed, RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Code, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onPrimaryFixed)
                        }
                        Text("Workbench", style = MaterialTheme.typography.titleLarge)
                    } else {
                        Text(project.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            BranchMark()
                            Text(changes.optString("branch", "Git project"), style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } },
                navigationIcon = { if(project.isNotEmpty()) IconButton(onClick={a.onBackPressedDispatcher.onBackPressed()}) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back") } },
                actions = {
                    if(project.isEmpty()) Box {
                        var terminalMenu by remember { mutableStateOf(false) }
                        val hosts=SshUi.hosts(a)
                        IconButton(onClick={if(hosts.isEmpty())a.terminal() else terminalMenu=true}) { Icon(Icons.Default.Terminal,"Open terminal") }
                        DropdownMenu(expanded=terminalMenu,onDismissRequest={terminalMenu=false}) {
                            DropdownMenuItem(text={Text("Debian shell")},leadingIcon={Icon(Icons.Default.Terminal,null)},onClick={terminalMenu=false;a.terminal()})
                            hosts.forEach {host->DropdownMenuItem(text={Text(SshUi.label(host))},leadingIcon={Icon(Icons.Default.Dns,null)},onClick={terminalMenu=false;SshUi.connect(a,host)})}
                        }
                    }
                    if(project.isEmpty()) Loading.BarAction(busy) { IconButton(onClick={a.workspace("projects",JSONObject())}) { Icon(Icons.Default.Refresh,"Refresh projects") } }
                    IconButton(onClick={actions=true}) { Icon(Icons.Default.MoreHoriz,"Commands") }
                }
            ) },
            bottomBar = {
                val keyboardVisible=WindowInsets.ime.getBottom(LocalDensity.current)>0
                if (project.isNotEmpty() && !keyboardVisible) {
                    val changed = remember(changes) {
                        (changes.objects("staged") + changes.objects("unstaged")).map { it.optString("path") }.distinct().size
                    }
                    Row(Modifier.navigationBarsPadding().fillMaxWidth().selectableGroup().padding(horizontal = 8.dp, vertical = 3.dp)) {
                        listOf("Chat" to Icons.Outlined.Forum, "Files" to Icons.Outlined.Folder,
                            "Changes" to Icons.Outlined.Difference, "Run" to Icons.Outlined.Terminal).forEach { (name, icon) ->
                            val selected = tab == name
                            val tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            Column(
                                Modifier.weight(1f).heightIn(min = 50.dp).selectable(selected, role = Role.Tab) { a.select(name) },
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
                            ) {
                                BadgedBox(badge = {
                                    if (name == "Changes" && changed > 0) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text(changed.toString()) }
                                }) { Icon(icon, null, Modifier.size(20.dp), tint = tint) }
                                Text(name, Modifier.padding(top = 2.dp), color = tint, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        ) { padding -> Column(Modifier.fillMaxSize().padding(padding)) {
            val error = a.prefs.getString("lastError", "") ?: ""
            if(error.isNotEmpty()&&project.isNotEmpty()) ErrorCard(error) { a.prefs.edit().remove("lastError").apply() }
            val notice = a.prefs.getString("notice", "") ?: ""
            // Results such as "Reverted 1 file" are informational; clear them instead of leaving them on every screen.
            LaunchedEffect(notice) { if (notice.isNotEmpty()) { kotlinx.coroutines.delay(10_000); if (a.prefs.getString("notice", "") == notice) a.prefs.edit().remove("notice").apply() } }
            if(notice.isNotEmpty()) Card(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp)) {
                Row(Modifier.padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                    SelectionContainer(Modifier.weight(1f)) { Text(notice,style=MaterialTheme.typography.bodySmall) }
                    IconButton(onClick={a.prefs.edit().remove("notice").apply()}) { Icon(Icons.Default.Close,"Dismiss result") }
                }
            }
            if(project.isEmpty()) Projects(a,busy,TerminalPane.activeSessions().size+NativeAgentSession.activeSessions().size,{pickingFolder=true;utility="files"},{route->pickingFolder=false;utility=route}) {newProject=true}
            else when(tab) {
                "Chat" -> ChatUi.Screen(a, busy, changes.optString("branch"), onCommands = { actions = true }) { utility = "tools" }
                "Files" -> Files(a,project,busy)
                "Changes" -> ChangesUi.Screen(a,project,changes,busy) {publish=true}
                else -> LocalDev.Run(a)
            }
        } }
        if(newProject) NewProject(a,busy) {newProject=false}
        if(publish) Publish(a,busy) {publish=false}
        deleteTarget?.let {path->DeleteProject(a,path,busy){deleteTarget=null}}
        if(actions) ModalBottomSheet(onDismissRequest={actions=false}) {
            Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())) {
            Text("Commands",Modifier.padding(24.dp),style=MaterialTheme.typography.titleLarge)
            var query by remember { mutableStateOf("") }
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=16.dp),placeholder={Text("Find an action…")},singleLine=true,leadingIcon={Icon(Icons.Default.Search,null)})
            val commands=remember(a,project){buildList<Pair<String,()->Unit>> {
                add("Switch project" to {a.projects()})
                add("New local Git project" to {newProject=true})
                add("Sessions" to {utility="sessions"})
                add("Debian files" to {pickingFolder=false;utility="files"})
                add("Tools & accounts" to {utility="tools"})
                add("Packages" to {utility="packages"})
                add("Storage" to {utility="storage"})
                add("SSH" to {utility="ssh"})
                if(project.isNotEmpty()){
                    add("Refresh changes" to {a.workspace("changes",JSONObject())})
                    add("Publish to GitHub" to {publish=true})
                    add("Remove project from Home" to {a.removeProject(project)})
                    add("Delete local project" to {deleteTarget=project})
                }
            }}
            commands.filter { matches(query,it.first)>=0 }.forEach { (label,action) ->
                ListItem(headlineContent={Text(label,color=if(label=="Delete local project")MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)},colors=ListItemDefaults.colors(containerColor=Color.Transparent),modifier=Modifier.clickable(enabled=!busy||label in setOf("SSH","Tools & accounts","Debian files","Sessions","Packages","Storage")) {actions=false;action()})
            }
            Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Ordered-subsequence matching keeps short abbreviations useful without a network round trip.
    // The incoming project order is zoxide's rank; stable sorting preserves that tie-breaker.
    private fun matches(query: String, value: String): Int {
        if(query.isBlank()) return 0
        var at=0;var score=0;var previous=-2
        val needle=query.trim().lowercase();val haystack=value.lowercase()
        for(i in haystack.indices) if(at<needle.length&&haystack[i]==needle[at]) {
            score+=if(i==previous+1) 0 else i-previous
            previous=i;at++
        }
        return if(at==needle.length) score else -1
    }

    @Composable private fun RuntimeSetup(a:MainActivity,busy:Boolean,state:String,detail:String,error:String) {
        Scaffold(topBar={TopAppBar(title={Text("Workbench")})}) {padding->
            LazyColumn(Modifier.fillMaxSize().padding(padding),contentPadding=PaddingValues(24.dp),verticalArrangement=Arrangement.spacedBy(20.dp)) {
                item {Icon(Icons.Default.Terminal,null,Modifier.size(48.dp),tint=MaterialTheme.colorScheme.primary)}
                item {Text("Set up Workbench",style=MaterialTheme.typography.headlineLarge)}
                item {Text("Installs a private Debian environment with Git, Python and SSH. About 100 MB to download.",style=MaterialTheme.typography.bodyLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)}
                if(busy) item {Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)){Loading.Spinner(size=40.dp);Text(detail.ifEmpty {"Preparing…"})}}
                else item {Button(onClick={a.installRuntime()},modifier=Modifier.fillMaxWidth().heightIn(min=56.dp)){Text(if(state=="failed"||state=="interrupted")"Retry setup" else "Install runtime")}}
                if(error.isNotEmpty()) item {ErrorCard(error){a.prefs.edit().remove("lastError").apply()}}
            }
        }
    }

    @Composable private fun SearchField(value: String, hint: String, update: (String) -> Unit) {
        TextField(value, update, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(14.dp),
            leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(20.dp)) },
            trailingIcon = if (value.isBlank()) null else ({ IconButton(onClick = { update("") }) { Icon(Icons.Default.Close, "Clear search") } }),
            placeholder = { Text(hint) }, colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
    }

    @Composable private fun Projects(a:MainActivity,busy:Boolean,live:Int,onOpen:()->Unit,onUtility:(String)->Unit,onNew:()->Unit) {
        var query by rememberSaveable { mutableStateOf("") }
        var menuProject by remember {mutableStateOf<String?>(null)}
        var deleteTarget by remember {mutableStateOf<String?>(null)}
        val hidden=a.prefs.getStringSet("hiddenProjects",emptySet())?:emptySet()
        val paths=(strings(a.prefs.getString("projects","[]")?:"[]")+strings(a.prefs.getString("recent","[]")?:"[]")).distinct().filterNot {it in hidden}
        val last=a.prefs.getString("lastProject","")?.takeIf {it in paths}?:paths.firstOrNull()
        val error=a.prefs.getString("lastError","")?:""
        val filtered = remember(paths, query, last) {
            paths.filterNot { query.isEmpty() && it == last }.map { it to matches(query, it) }
                .filter { it.second >= 0 }.sortedBy { it.second }
        }
        var utilities by rememberSaveable { mutableStateOf(false) }
        if (utilities) ModalBottomSheet(onDismissRequest = { utilities = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
                Text("Workspace tools", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.titleLarge)
                listOf(Triple("Sessions", "sessions", Icons.Default.Terminal), Triple("Debian files", "files", Icons.Outlined.Folder),
                    Triple("Tools & accounts", "tools", Icons.Default.Tune), Triple("SSH", "ssh", Icons.Default.Dns),
                    Triple("Packages", "packages", Icons.Default.Inventory2), Triple("Storage", "storage", Icons.Default.Storage)
                ).forEach { (title, route, icon) ->
                    ListItem(headlineContent = { Text(title) }, leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
                        trailingContent = { if (route == "sessions" && live > 0) Text("$live active") else Icon(Icons.Default.ChevronRight, null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { utilities = false; onUtility(route) })
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
            if (query.isEmpty() && last != null) item {
                val branch = obj(a.prefs.getString("workspace:changes:$last", "") ?: "").optString("branch")
                Surface(Modifier.fillMaxWidth().combinedClickable(enabled = !busy, onClick = { a.openProject(last) }, onLongClick = { menuProject = last }),
                    color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(18.dp)) {
                    Row(Modifier.padding(start = 18.dp, end = 8.dp, top = 16.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Continue working", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                Icon(Icons.Default.ArrowOutward, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                            Text(last.substringAfterLast('/'), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (branch.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                BranchMark()
                                Text(branch, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        IconButton(onClick = { menuProject = last }, enabled = !busy) { Icon(Icons.Default.MoreHoriz, "Project actions") }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val shape = RoundedCornerShape(12.dp)
                    Button(onClick = onNew, enabled = !busy, modifier = Modifier.weight(1f), shape = shape, contentPadding = PaddingValues(6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primaryFixed, contentColor = MaterialTheme.colorScheme.onPrimaryFixed)) {
                        Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(5.dp)); Text("New")
                    }
                    FilledTonalButton(onClick = onOpen, enabled = !busy, modifier = Modifier.weight(1f), shape = shape, contentPadding = PaddingValues(6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface)) {
                        Icon(Icons.Outlined.Folder, null, Modifier.size(18.dp)); Spacer(Modifier.width(5.dp)); Text("Open")
                    }
                    FilledTonalButton(onClick = { onUtility("github") }, enabled = !busy, modifier = Modifier.weight(1f), shape = shape, contentPadding = PaddingValues(6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface)) {
                        Icon(Icons.Default.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(5.dp)); Text("Clone")
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onUtility("sessions") }) {
                        Icon(Icons.Default.Terminal, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                        Text(if (live > 0) "Sessions · $live" else "Sessions")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { utilities = true }) {
                        Icon(Icons.Default.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Workspace tools")
                    }
                }
            }
            if(error.isNotEmpty()) item {
                Card(shape=RoundedCornerShape(20.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.errorContainer)) {
                    Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text("Last command failed",Modifier.weight(1f),color=MaterialTheme.colorScheme.onErrorContainer)
                        TextButton(onClick={a.message(error)}) {Text("Details")}
                        IconButton(onClick={a.prefs.edit().remove("lastError").apply()}) {Icon(Icons.Default.Close,"Dismiss error")}
                    }
                }
            }
            if (paths.size > 3 || query.isNotEmpty()) item { SearchField(query, "Search projects") { query = it } }
            if (filtered.isNotEmpty()) item {
                Text(if (query.isEmpty()) "Other projects" else "Results · ${filtered.size}", Modifier.padding(top = 18.dp, bottom = 6.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(filtered, key = { it.first }) { (p, _) ->
                val parent = p.substringBeforeLast('/').takeIf { it != "/root/GitHub" }?.replaceFirst(Regex("^/root"), "~")
                Row(Modifier.fillMaxWidth().combinedClickable(enabled = !busy, onClick = { a.openProject(p) }, onLongClick = { menuProject = p })
                    .heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Folder, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(p.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (parent != null) Text(parent, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { menuProject = p }, enabled = !busy) { Icon(Icons.Default.MoreHoriz, "Project actions: " + p.substringAfterLast('/'), Modifier.size(20.dp)) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            }
            if (paths.isEmpty() || (query.isNotEmpty() && filtered.isEmpty())) item {
                Text(if (query.isEmpty()) "Create a project or clone a repository to get started." else "No matching projects.",
                    Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        menuProject?.let {p->ModalBottomSheet(onDismissRequest={menuProject=null}) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(p.substringAfterLast('/'),Modifier.padding(horizontal=24.dp,vertical=12.dp),style=MaterialTheme.typography.titleLarge)
            ListItem(headlineContent={Text("Remove from Home")},leadingContent={Icon(Icons.Default.RemoveCircleOutline,null)},colors=ListItemDefaults.colors(containerColor=Color.Transparent),modifier=Modifier.clickable(enabled=!busy){menuProject=null;a.removeProject(p)})
            ListItem(headlineContent={Text("Delete local project",color=MaterialTheme.colorScheme.error)},leadingContent={Icon(Icons.Default.DeleteOutline,null,tint=MaterialTheme.colorScheme.error)},colors=ListItemDefaults.colors(containerColor=Color.Transparent),modifier=Modifier.clickable(enabled=!busy){menuProject=null;deleteTarget=p})
            Spacer(Modifier.height(24.dp))
            }
        }}
        deleteTarget?.let {p->DeleteProject(a,p,busy){deleteTarget=null}}
    }

    @Composable private fun DeleteProject(a:MainActivity,path:String,busy:Boolean,close:()->Unit) {
        var confirmation by remember(path){mutableStateOf("")}
        val name=path.substringAfterLast('/')
        AlertDialog(onDismissRequest=close,title={Text("Delete local project?")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text("Permanently deletes $path on this phone, including uncommitted work. Remote copies are not affected.")
            OutlinedTextField(confirmation,{confirmation=it},label={Text("Type $name to confirm")},singleLine=true)
        }},dismissButton={TextButton(onClick=close){Text("Cancel")}},confirmButton={Button(onClick={a.deleteProject(path,confirmation);close()},enabled=!busy&&confirmation==name,colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,contentColor=MaterialTheme.colorScheme.onError)){Text("Delete local folder")}})
    }

    @Composable private fun NewProject(a:MainActivity,busy:Boolean,close:()->Unit) {
        var name by remember { mutableStateOf("") }
        val valid=name.isNotBlank()&&name!="."&&name!=".."&&!name.contains('/')&&!name.contains('\\')
        AlertDialog(onDismissRequest=close,title={Text("New local project")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name,{name=it},label={Text("Folder name")},supportingText={Text("/root/GitHub/${name.trim()}")},singleLine=true,isError=name.isNotEmpty()&&!valid)
        }},dismissButton={TextButton(onClick=close){Text("Cancel")}},confirmButton={Button(onClick={a.createProject("/root/GitHub/"+name.trim());close()},enabled=valid&&!busy){Text("Create project")}})
    }


    @Composable private fun Files(a:MainActivity,project:String,busy:Boolean) {
        var folder by rememberSaveable(project) { mutableStateOf("") }
        var query by rememberSaveable(project) { mutableStateOf("") }
        var sent by remember(project) { mutableStateOf<String?>(null) }
        var viewing by rememberSaveable(project) { mutableStateOf(false) }
        // Run's test summary opens failing files here.
        LaunchedEffect(project) { if(a.prefs.getBoolean(LocalDev.OPEN_FILE,false)){a.prefs.edit().remove(LocalDev.OPEN_FILE).apply();viewing=true} }
        var newFile by remember { mutableStateOf(false) }
        var creating by rememberSaveable(project) { mutableStateOf(false) }
        val file=obj(a.stored("workspace:file"))
        val listing=array(a.stored("workspace:files")).objects()
        // Files is skipped on unrelated preference changes, so observe the import result directly.
        val importRevision=rememberPrefsRevision(a) { it==PhoneImport.STATE }
        val importState=remember(importRevision) { obj(a.prefs.getString(PhoneImport.STATE,"")?:"") }
        val destination=project.trimEnd('/')+(if(folder.isEmpty())"" else "/$folder")
        val importing=importState.optString("state")=="copying"
        val wanted=folder+"\n"+query+"\n"+(if(importState.optString("state")=="done") importState.optLong("at") else 0L)
        LaunchedEffect(wanted,busy) { if(!busy&&sent!=wanted){delay(200);if(!a.busy()){sent=wanted;a.workspace("files",request("folder" to folder,"query" to query))}} }
        LaunchedEffect(busy,creating,file.toString()) {
            if(creating&&!busy){if(file.optBoolean("created"))viewing=true;creating=false;sent=null}
        }
        BackHandler(viewing||folder.isNotEmpty()) {if(viewing)viewing=false else folder=folder.substringBeforeLast('/',"")}
        if(viewing) {
            if(file.has("content")) FileDocument(a,project,file,busy){viewing=false}
            else Loading.Placeholder()
        } else Column(Modifier.fillMaxSize()) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { SearchField(query, "Find a file") { query = it } }
            Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                if (folder.isNotEmpty() && query.isEmpty()) IconButton(onClick = { folder = folder.substringBeforeLast('/', "") }, enabled = !busy) {
                    Icon(Icons.Default.ArrowUpward, "Parent folder", Modifier.size(18.dp))
                }
                Text(if (query.isNotEmpty()) "Matches" else folder.ifEmpty { "Project files" }, Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if(importing||(busy&&listing.isNotEmpty())) Box(Modifier.size(48.dp),contentAlignment=Alignment.Center){Loading.Spinner()}
                else IconButton(onClick={PhoneImport.pick(a,destination)},enabled=!busy){Icon(Icons.Default.FileUpload,"Import from phone")}
                IconButton(onClick={newFile=true},enabled=!busy){Icon(Icons.AutoMirrored.Filled.NoteAdd,"New file")}
            }
            if(listing.isEmpty()&&(busy||sent!=wanted)) Loading.Placeholder(modifier=Modifier.weight(1f))
            else LazyColumn(Modifier.weight(1f)) {
                if(listing.isEmpty()) item {Text(if(query.isEmpty()) "Empty folder" else "No matching files",Modifier.padding(24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)}
                items(listing,key={it.getString("path")}) { row -> val path=row.getString("path");val dir=row.getBoolean("directory")
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                        if (dir) { folder = path; query = "" }
                        else { viewing = true; a.save("workspace:file", ""); a.workspace("file", request("path" to path)) }
                    }.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(if (dir) Icons.Outlined.Folder else Icons.Default.InsertDriveFile, null, Modifier.size(19.dp),
                            tint = if (dir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (query.isEmpty()) path.substringAfterLast('/') else path, Modifier.weight(1f), maxLines = 2,
                            overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        if (dir) Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if(newFile) {
            var name by remember {mutableStateOf("")}
            val valid=name.isNotBlank()&&name!="."&&name!=".."&&name.none {it=='/'||it=='\\'||it=='\u0000'}
            AlertDialog(onDismissRequest={newFile=false},title={Text("New file")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                OutlinedTextField(name,{name=it},label={Text("File name")},singleLine=true,isError=name.isNotEmpty()&&!valid)
            }},dismissButton={TextButton(onClick={newFile=false}){Text("Cancel")}},confirmButton={Button(onClick={
                a.save("workspace:file","");creating=true;newFile=false
                a.workspace("newfile",request("folder" to folder,"name" to name))
            },enabled=valid&&!busy){Text("Create & edit")}})
        }
    }

    private data class EditorLocation(val path:String,val line:Int,val column:Int)

    @Composable fun RuntimeFileDocument(a:MainActivity,file:JSONObject,busy:Boolean,openDefinition:(String)->Unit,close:()->Unit){FileDocument(a,"runtime",file,busy,true,openDefinition,close)}

    @Composable private fun FileDocument(a:MainActivity,project:String,file:JSONObject,busy:Boolean,runtime:Boolean=false,openRuntimeDefinition:((String)->Unit)?=null,close:()->Unit) {
        val path=file.getString("path");val content=file.getString("content");val revision=file.getString("revision")
        val draftKey="editorDraft:$path:$project";val revisionKey="editorRevision:$path:$project"
        val guestRoot=if(runtime)path.substringBeforeLast('/',"/").ifEmpty{"/"} else project.trimEnd('/').ifEmpty{"/"}
        val guestPath=if(path.startsWith('/'))path else guestRoot.trimEnd('/')+"/"+path
        var definitionLocation by remember(project) {mutableStateOf<EditorLocation?>(null)}
        var draft by remember(project,path) {mutableStateOf(if(a.prefs.contains(draftKey))a.prefs.getString(draftKey,"")?:"" else content)}
        var baseRevision by remember(project,path) {mutableStateOf((a.prefs.getString(revisionKey,"")?:"").ifEmpty {revision})}
        var editing by rememberSaveable(project,path) {mutableStateOf(draft!=content||file.optBoolean("created"))}
        var leaving by remember {mutableStateOf(false)}
        var reloading by remember {mutableStateOf(false)}
        var editorTools by rememberSaveable {mutableStateOf(false)}
        val markdown=path.substringAfterLast('.',"").lowercase() in setOf("md","markdown")
        var preview by rememberSaveable(project,path) {mutableStateOf(false)}
        fun awaitingSave()=a.editorSavePending(path,project)||(a.prefs.contains(revisionKey)&&a.prefs.getString(revisionKey,"")!=baseRevision)
        val dirty=draft!=content||awaitingSave()
        fun persist(){
            val edit=a.prefs.edit()
            if(draft!=content||awaitingSave()){
                edit.putString(draftKey,draft)
                // A save acknowledgment may already have advanced the persisted revision.
                if(!a.prefs.contains(revisionKey))edit.putString(revisionKey,baseRevision)
            }else edit.remove(draftKey).remove(revisionKey)
            edit.apply()
        }
        fun readFile(){if(runtime)a.browseAction("runtime-file",request("path" to path))else a.workspace("file",request("path" to path))}
        fun saveFile(){persist();val value=request("path" to path,"content" to draft,"revision" to (a.prefs.getString(revisionKey,baseRevision)?:baseRevision));if(runtime)a.browseAction("runtime-save",value)else a.workspace("save",value)}
        val latestPersist=remember(project,path) {mutableStateOf({persist()})}
        latestPersist.value={persist()}
        DisposableEffect(a,project,path){
            val flush=Runnable {latestPersist.value()}
            a.editorDraftFlush=flush
            onDispose{flush.run();if(a.editorDraftFlush===flush)a.editorDraftFlush=null}
        }
        LaunchedEffect(draft,baseRevision){delay(400);persist()}
        LaunchedEffect(revision){
            if(file.optBoolean("saved")&&baseRevision==file.optString("previousRevision")){
                baseRevision=revision
            }else if(!editing||draft==content){
                draft=content;baseRevision=revision
            }
        }
        Dialog(
            onDismissRequest={if(dirty)leaving=true else close()},
            properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)
        ) {
            Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
                        IconButton(onClick={if(dirty)leaving=true else close()}){Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back to files")}
                        Column(Modifier.weight(1f)){
                            Text(path.substringAfterLast('/'),maxLines=1,overflow=TextOverflow.Ellipsis)
                            if(dirty||a.editorSavePending(path,project)) Text(if(a.editorSavePending(path,project))"Saving…" else "Unsaved",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick={editorTools=!editorTools}){Icon(Icons.Default.Tune,"Editor options")}
                        if(editing) TextButton(onClick={saveFile()},enabled=dirty&&!busy){Text("Save")}
                        else TextButton(onClick={editing=true;preview=false},enabled=!busy){Text("Edit")}
                    }
                    if(markdown) Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                        FilterChip(selected=!preview,onClick={preview=false;editing=true},label={Text("Edit")})
                        FilterChip(selected=preview,onClick={preview=true},label={Text("Preview")})
                    }
                    if(editorTools) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                        Text(path,Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.labelSmall)
                        TextButton(onClick={if(dirty)reloading=true else readFile()},enabled=!busy){Text("Reload")}
                    }
                    HorizontalDivider()
                    val documentError=a.prefs.getString("lastError","")?:""
                    definitionLocation?.takeIf{it.path!=guestPath}?.let { location->
                        Text(if(documentError.isEmpty())"Opening definition: ${location.path}" else "Definition could not be opened. The source draft is still open.",Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(documentError.isNotEmpty())ErrorCard(documentError){a.prefs.edit().remove("lastError").apply();definitionLocation=null}
                    CodePreview(a,draft,path,guestRoot,guestPath,editing,markdown&&preview,editorTools,
                        definitionLocation?.takeIf{it.path==guestPath},{definitionLocation=null},
                        {target,line,column->
                            if(a.busy())a.message("Wait for the current operation before opening a definition.")
                            else if(!runtime&&!target.startsWith(guestRoot.trimEnd('/')+"/"))a.message("This definition is outside the open project.")
                            else {
                                persist()
                                definitionLocation=EditorLocation(target,line,column)
                                if(target!=guestPath) {
                                    if(runtime)requireNotNull(openRuntimeDefinition).invoke(target)
                                    else a.workspace("file",request("path" to target.removePrefix(guestRoot.trimEnd('/')+"/")))
                                }
                            }
                        },{draft=it},Modifier.weight(1f))
                }
            }
        }
        if(leaving) AlertDialog(onDismissRequest={leaving=false},title={Text("Keep this draft?")},text={Text("The file has not been saved. Keep the draft on this phone and return to the file list?")},confirmButton={TextButton(onClick={persist();leaving=false;close()}){Text("Keep draft & leave")}},dismissButton={TextButton(onClick={leaving=false}){Text("Keep editing")}})
        if(reloading) AlertDialog(onDismissRequest={reloading=false},title={Text("Discard draft and reload?")},text={Text("This replaces the unsaved editor draft with the file currently on disk.")},confirmButton={TextButton(onClick={draft=content;editing=false;baseRevision=revision;persist();reloading=false;readFile()}){Text("Discard & reload")}},dismissButton={TextButton(onClick={reloading=false}){Text("Cancel")}})
    }

    @Composable private fun CodePreview(a:MainActivity,content:String,path:String,guestRoot:String,guestPath:String,editing:Boolean,preview:Boolean,showTools:Boolean,target:EditorLocation?,onTargetReached:()->Unit,onDefinition:(String,Int,Int)->Unit,onEdit:(String)->Unit,modifier:Modifier) {
        var size by rememberSaveable {mutableIntStateOf(15)}
        var wrap by rememberSaveable {mutableStateOf(true)}
        var editor by remember(path) {mutableStateOf<CodeEditorView?>(null)}
        var pendingLink by remember(path) {mutableStateOf<String?>(null)}
        val lspSupported=remember(path) {path.substringAfterLast('.',"").lowercase() in setOf("js","jsx","ts","tsx","mjs","cjs","mts","cts")}
        var languageStatus by remember(path) {mutableStateOf("Starting language tools…")}
        val markdown=remember(path) {path.substringAfterLast('.',"").lowercase() in setOf("md","markdown")}
        val color=MaterialTheme.colorScheme.onSurface.toArgb()
        val gutter=MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
        val keyword=MaterialTheme.colorScheme.primary.toArgb()
        val codeBackground=MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
        LaunchedEffect(preview,editor) {
            if(preview) editor?.let {
                a.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken,0)
                it.clearFocus()
            }
        }
        Column(modifier) {
            if(showTools) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick={size=(size-1).coerceAtLeast(10)}){Text("A−")}
                TextButton(onClick={size=(size+1).coerceAtMost(24)}){Text("A+")}
                if(!preview) {
                    FilterChip(selected=wrap,onClick={wrap=!wrap},label={Text("Wrap lines")})
                    if(lspSupported)TextButton(onClick={editor?.goToDefinition()},enabled=languageStatus=="TypeScript ready"){Text("Definition")}
                    if(editing) {
                        TextButton(onClick={editor?.undo()}){Text("Undo")}
                        TextButton(onClick={editor?.redo()}){Text("Redo")}
                        listOf("Indent" to "    ","{" to "{","}" to "}","(" to "(",")" to ")","[" to "[","]" to "]").forEach{(label,text)->TextButton(onClick={editor?.insert(text)}){Text(label)}}
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                // Keep the source view mounted: Preview must not reset its selection, scroll or undo history.
                key(path) {
                    AndroidView(
                        factory={context->CodeEditorView(context).also{it.language(path);editor=it}},
                        onRelease={it.dispose();if(editor===it)editor=null},
                        update={
                            it.bind(content,editing,size,wrap,color,gutter){text->onEdit(text)}
                            it.visibility=if(preview)View.INVISIBLE else View.VISIBLE
                            it.importantForAccessibility=if(preview)View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            if(lspSupported)it.connectLsp(guestRoot,guestPath,object:WorkbenchLspSession.Listener {
                                override fun status(value:String) {languageStatus=value}
                                override fun definition(file:String,line:Int,column:Int) {onDefinition(file,line,column)}
                            })
                            if(target!=null) {it.jumpTo(target.line,target.column);onTargetReached()}
                        },
                        modifier=Modifier.fillMaxSize().padding(start=4.dp,end=4.dp)
                    )
                    if(markdown) AndroidView(
                        factory={context->MarkdownPreviewView(context)},
                        update={
                            if(preview)it.bind(content,size,color,keyword,codeBackground){target->pendingLink=target}
                            it.visibility=if(preview)View.VISIBLE else View.INVISIBLE
                            it.importantForAccessibility=if(preview)View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        },
                        modifier=Modifier.fillMaxSize()
                    )
                }
            }
            if(lspSupported&&!preview&&languageStatus!="TypeScript ready")Text(languageStatus,Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        pendingLink?.let { target->
            val uri=remember(target) {
                runCatching {Uri.parse(target)}.getOrNull()?.takeIf {
                    (it.scheme.equals("https",true)||it.scheme.equals("http",true))&&!it.host.isNullOrBlank()&&it.userInfo==null&&target.none {c->c.isISOControl()}
                }
            }
            AlertDialog(
                onDismissRequest={pendingLink=null},
                title={Text(if(uri!=null)"Open external link?" else "Link blocked")},
                text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text(if(uri!=null)"This opens another app. The destination can receive the complete URL below." else "Only explicit HTTP and HTTPS links can be opened. Local files, app links and other URL schemes stay blocked.")
                    SelectionContainer {Text(target,Modifier.heightIn(max=240.dp).verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)}
                }},
                confirmButton={TextButton(onClick={
                    pendingLink=null
                    if(uri!=null)try {a.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE))}
                    catch(_:ActivityNotFoundException){a.message("No app can open this link.")}
                    catch(_:SecurityException){a.message("This link could not be opened.")}
                }){Text(if(uri!=null)"Open link" else "Close")}},
                dismissButton={if(uri!=null)TextButton(onClick={pendingLink=null}){Text("Cancel")}}
            )
        }
    }

    @Composable private fun Publish(a:MainActivity,busy:Boolean,close:()->Unit) {
        var name by remember {mutableStateOf(a.project().substringAfterLast('/'))}
        var public by remember {mutableStateOf(false)}
        var confirm by remember {mutableStateOf(false)}
        AlertDialog(onDismissRequest=close,title={Text(if(confirm)"Create remote and push?" else "Publish to GitHub")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            if(confirm) Text("Creates a ${if(public)"public" else "private"} GitHub repository $name and pushes your commits.${if(public)" Anyone can see public history." else ""}")
            else {OutlinedTextField(name,{name=it},label={Text("Repository name or owner/name")},singleLine=true);Row(verticalAlignment=Alignment.CenterVertically){Switch(public,{public=it});Text(if(public)"Public" else "Private",Modifier.padding(start=12.dp))}}
        }},dismissButton={TextButton(onClick=close){Text("Cancel")}},confirmButton={Button(onClick={if(confirm){a.workspace("publish",request("name" to name,"visibility" to if(public)"public" else "private"));close()}else confirm=true},enabled=name.isNotBlank()&&!busy){Text(if(confirm)"Create & push" else "Review")}})
    }

    @Composable private fun ErrorCard(error:String,dismiss:()->Unit) {
        var expanded by remember(error){mutableStateOf(false)}
        Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer) {
            Column {
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ErrorOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                    Text("Command failed", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Details", color = MaterialTheme.colorScheme.onErrorContainer) }
                    IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "Dismiss error", Modifier.size(18.dp)) }
                }
                if (expanded) SelectionContainer(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                    Text(error, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
                }
            }
        }
    }
}
