package dev.pocket.workbench

import android.content.SharedPreferences
import android.content.Context
import android.content.res.Configuration
import android.os.Build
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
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
            val configuration=LocalConfiguration.current
            val colors=remember(activity,configuration,dark) {appColors(activity,dark)}
            MaterialExpressiveTheme(colorScheme=colors) {Workspace(activity)}
        }
    }

    internal fun appColors(context:Context,dark:Boolean):ColorScheme {
        val system=if(Build.VERSION.SDK_INT>=31) {
            if(dark)dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else if(dark)darkColorScheme(primary=Color(0xff82b1ff)) else lightColorScheme()
        val accents=system.copy(
            primaryContainer=system.primary.copy(alpha=0.16f),onPrimaryContainer=system.primary,
            secondaryContainer=system.primary.copy(alpha=0.12f),onSecondaryContainer=system.primary,
            tertiaryContainer=system.primary.copy(alpha=0.08f),onTertiaryContainer=system.primary
        )
        // Preserve the chosen black/neutral dark surfaces; accents come from Material You.
        return if(!dark)accents else accents.copy(
            background = Color.Black, onBackground = Color(0xffe4e7ee),
            surface = Color.Black, onSurface = Color(0xffe4e7ee),
            surfaceVariant = Color(0xff252a34), onSurfaceVariant = Color(0xffc0c7d4),
            surfaceDim = Color.Black, surfaceBright = Color(0xff292c33),
            surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xff0c0e12),
            surfaceContainer = Color(0xff14171d), surfaceContainerHigh = Color(0xff1e222a),
            surfaceContainerHighest = Color(0xff292e38),
            inverseSurface = Color(0xffe4e7ee), inverseOnSurface = Color(0xff14171d),
            outline = Color(0xff8992a2), outlineVariant = Color(0xff3e4654)
        )
    }

    @JvmStatic fun terminalColors(context:Context):IntArray {
        val colors=appColors(context,context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES)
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
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = { TopAppBar(
                title = { Column {
                    Text(if(project.isEmpty()) "Workbench" else project.substringAfterLast('/'), maxLines=1, overflow=TextOverflow.Ellipsis)
                    if(project.isNotEmpty()) Text(changes.optString("branch", "Git project"), style=MaterialTheme.typography.labelMedium, color=MaterialTheme.colorScheme.primary)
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
                    IconButton(onClick={actions=true}) { Icon(Icons.Default.MoreVert,"Commands") }
                }
            ) },
            bottomBar = {
                val keyboardVisible=WindowInsets.ime.getBottom(LocalDensity.current)>0
                if(project.isNotEmpty()&&!keyboardVisible) Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(start=16.dp,end=16.dp,top=if(tab=="Chat")0.dp else 8.dp,bottom=4.dp)) {
                    Surface(shape=RoundedCornerShape(32.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh,tonalElevation=3.dp,shadowElevation=8.dp) {
                        NavigationBar(containerColor=Color.Transparent,windowInsets=WindowInsets(0,0,0,0),modifier=Modifier.height(if(tab=="Chat")56.dp else 64.dp)) {
                            listOf("Chat" to Icons.AutoMirrored.Filled.Chat,"Files" to Icons.Default.Folder,"Changes" to Icons.Default.Difference,"Run" to Icons.Default.Terminal).forEach { (name,icon) ->
                                NavigationBarItem(selected=tab==name,onClick={a.select(name)},icon={
                                    val count=(changes.objects("staged")+changes.objects("unstaged")).map {it.optString("path")}.distinct().size
                                    TooltipBox(positionProvider=TooltipDefaults.rememberPlainTooltipPositionProvider(),tooltip={PlainTooltip {Text(name)}},state=rememberTooltipState()) {
                                        BadgedBox(badge={if(name=="Changes"&&count>0)Badge {Text(count.toString())}}) {Icon(icon,name)}
                                    }
                                },alwaysShowLabel=false)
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
                "Chat" -> ChatUi.Screen(a,busy){utility="tools"}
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

    @Composable private fun Projects(a:MainActivity,busy:Boolean,live:Int,onOpen:()->Unit,onUtility:(String)->Unit,onNew:()->Unit) {
        var query by rememberSaveable { mutableStateOf("") }
        var menuProject by remember {mutableStateOf<String?>(null)}
        var deleteTarget by remember {mutableStateOf<String?>(null)}
        val hidden=a.prefs.getStringSet("hiddenProjects",emptySet())?:emptySet()
        val paths=(strings(a.prefs.getString("projects","[]")?:"[]")+strings(a.prefs.getString("recent","[]")?:"[]")).distinct().filterNot {it in hidden}
        val last=a.prefs.getString("lastProject","")?.takeIf {it in paths}?:paths.firstOrNull()
        val error=a.prefs.getString("lastError","")?:""
        val filtered=remember(paths,query){paths.map {it to matches(query,it)}.filter {it.second>=0}.sortedBy {it.second}}
        LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(start=16.dp,end=16.dp,top=8.dp,bottom=24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(query.isEmpty()&&last!=null) item {
                val branch=obj(a.prefs.getString("workspace:changes:$last","")?:"").optString("branch")
                Card(modifier=Modifier.fillMaxWidth().combinedClickable(enabled=!busy,onClick={a.openProject(last)},onLongClick={menuProject=last}),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer),shape=RoundedCornerShape(28.dp)) {
                    Row(Modifier.fillMaxWidth().padding(20.dp),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(last.substringAfterLast('/'),style=MaterialTheme.typography.titleLarge,color=MaterialTheme.colorScheme.onPrimaryContainer,maxLines=1,overflow=TextOverflow.Ellipsis)
                            if(branch.isNotEmpty()) Text(branch,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        Icon(Icons.Default.ArrowOutward,"Continue",tint=MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick=onNew,enabled=!busy,modifier=Modifier.weight(1f).heightIn(min=52.dp),contentPadding=PaddingValues(horizontal=8.dp)) {Icon(Icons.Default.Add,null,Modifier.size(18.dp));Spacer(Modifier.width(6.dp));Text("New")}
                    OutlinedButton(onClick=onOpen,enabled=!busy,modifier=Modifier.weight(1f).heightIn(min=52.dp),contentPadding=PaddingValues(horizontal=8.dp)) {Icon(Icons.Default.FolderOpen,null,Modifier.size(18.dp));Spacer(Modifier.width(6.dp));Text("Open")}
                    OutlinedButton(onClick={onUtility("github")},enabled=!busy,modifier=Modifier.weight(1f).heightIn(min=52.dp),contentPadding=PaddingValues(horizontal=8.dp)) {Icon(Icons.Default.Download,null,Modifier.size(18.dp));Spacer(Modifier.width(6.dp));Text("Clone")}
                }
            }
            item {Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf((if(live>0)"Sessions $live" else "Sessions") to "sessions","Files" to "files","Tools" to "tools","SSH" to "ssh").forEach {(label,route)->
                    AssistChip(onClick={onUtility(route)},label={Text(label,Modifier.fillMaxWidth(),textAlign=androidx.compose.ui.text.style.TextAlign.Center,maxLines=1)},modifier=Modifier.weight(1f).heightIn(min=48.dp))
                }
            }}
            item {Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf("Packages" to "packages","Storage" to "storage").forEach {(label,route)->
                    AssistChip(onClick={onUtility(route)},label={Text(label,Modifier.fillMaxWidth(),textAlign=androidx.compose.ui.text.style.TextAlign.Center,maxLines=1)},modifier=Modifier.weight(1f).heightIn(min=48.dp))
                }
            }}
            if(error.isNotEmpty()) item {
                Card(shape=RoundedCornerShape(20.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.errorContainer)) {
                    Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text("Last command failed",Modifier.weight(1f),color=MaterialTheme.colorScheme.onErrorContainer)
                        TextButton(onClick={a.message(error)}) {Text("Details")}
                        IconButton(onClick={a.prefs.edit().remove("lastError").apply()}) {Icon(Icons.Default.Close,"Dismiss error")}
                    }
                }
            }
            if(paths.size>3) item {
                OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),placeholder={Text("Search projects")},leadingIcon={Icon(Icons.Default.Search,null)},singleLine=true,shape=RoundedCornerShape(20.dp))
            }
            item {Text("Projects",Modifier.padding(top=8.dp),style=MaterialTheme.typography.titleMedium)}
            items(filtered,key={it.first}) { (p,_) ->
                val parent=p.substringBeforeLast('/').takeIf {it!="/root/GitHub"}?.replaceFirst(Regex("^/root"),"~")
                Card(modifier=Modifier.fillMaxWidth().combinedClickable(enabled=!busy,onClick={a.openProject(p)},onLongClick={menuProject=p}),shape=RoundedCornerShape(20.dp)) {
                    ListItem(headlineContent={Text(p.substringAfterLast('/'),maxLines=1,overflow=TextOverflow.Ellipsis)},supportingContent=parent?.let {{Text(it,maxLines=1,overflow=TextOverflow.Ellipsis)}},leadingContent={Icon(Icons.Default.Folder,null,tint=MaterialTheme.colorScheme.primary)},trailingContent={IconButton(onClick={menuProject=p},enabled=!busy){Icon(Icons.Default.MoreVert,"Project actions: "+p.substringAfterLast('/'))}},colors=ListItemDefaults.colors(containerColor=Color.Transparent))
                }
            }
            if(filtered.isEmpty()) item {Text(if(query.isEmpty()) "No projects yet." else "No matching projects.",Modifier.padding(vertical=12.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)}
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
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=16.dp),placeholder={Text("Find a file")},singleLine=true,leadingIcon={Icon(Icons.Default.Search,null)})
            Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(if(query.isEmpty()) "/$folder" else "Matches",Modifier.weight(1f),style=MaterialTheme.typography.labelLarge,maxLines=1,overflow=TextOverflow.Ellipsis,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(importing||(busy&&listing.isNotEmpty())) Box(Modifier.size(48.dp),contentAlignment=Alignment.Center){Loading.Spinner()}
                else IconButton(onClick={PhoneImport.pick(a,destination)},enabled=!busy){Icon(Icons.Default.FileUpload,"Import from phone")}
                IconButton(onClick={newFile=true},enabled=!busy){Icon(Icons.AutoMirrored.Filled.NoteAdd,"New file")}
            }
            if(listing.isEmpty()&&(busy||sent!=wanted)) Loading.Placeholder(modifier=Modifier.weight(1f))
            else LazyColumn(Modifier.weight(1f)) {
                if(listing.isEmpty()) item {Text(if(query.isEmpty()) "Empty folder" else "No matching files",Modifier.padding(24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)}
                items(listing,key={it.getString("path")}) { row -> val path=row.getString("path");val dir=row.getBoolean("directory")
                    ListItem(headlineContent={Text(if(query.isEmpty())path.substringAfterLast('/') else path,maxLines=2)},leadingContent={Icon(if(dir)Icons.Default.Folder else Icons.Default.Description,null,tint=if(dir)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)},modifier=Modifier.clickable(enabled=!busy){if(dir)folder=path else {viewing=true;a.save("workspace:file","");a.workspace("file",request("path" to path))}})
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
        Card(Modifier.fillMaxWidth().padding(12.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.errorContainer)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically){Text("Command failed",Modifier.weight(1f),color=MaterialTheme.colorScheme.onErrorContainer);TextButton(onClick={expanded=!expanded}){Text(if(expanded)"Hide" else "Details")};IconButton(onClick=dismiss){Icon(Icons.Default.Close,"Dismiss error")}}
                if(expanded) SelectionContainer {Text(error,fontFamily=FontFamily.Monospace,fontSize=12.sp)}
            }
        }
    }
}
