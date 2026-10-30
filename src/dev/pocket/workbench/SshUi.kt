package dev.pocket.workbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** Guided native controls; all Linux filesystem and authentication work stays in ssh.py. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
internal object SshUi {
    private const val helper="python3 /root/.local/share/workbench/ssh.py"
    private fun obj(raw:String?)=try {JSONObject(raw?:"{}")}catch(_:Exception){JSONObject()}
    private fun JSONObject.rows(name:String):List<JSONObject> {
        val rows=optJSONArray(name)?:JSONArray()
        return (0 until rows.length()).map {rows.getJSONObject(it)}
    }
    private fun request(vararg values:Pair<String,Any>)=JSONObject().apply {values.forEach {(k,v)->put(k,v)}}
    private fun copy(a:MainActivity,label:String,value:String) {
        a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label,value))
    }
    private fun addresses(a:MainActivity):List<String> {
        val manager=a.getSystemService(ConnectivityManager::class.java)?:return emptyList()
        return manager.getLinkProperties(manager.activeNetwork)?.linkAddresses?.map {it.address}
            ?.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.address.size==4 }
            ?.mapNotNull {it.hostAddress}?:emptyList()
    }

    /** Saved outgoing destinations from the last SSH status, for terminal launchers elsewhere. */
    fun hosts(a:MainActivity):List<JSONObject> {
        val data=obj(a.prefs.getString("ssh","{}"))
        return if(data.optBoolean("client",true))data.rows("hosts") else emptyList()
    }
    fun label(host:JSONObject)="${host.optString("user")}@${host.optString("host")}"+(host.optInt("port",22).takeIf {it!=22}?.let {":$it"}?:"")
    fun connect(a:MainActivity,host:JSONObject) {
        a.terminalCommand("ssh:"+host.getString("id"),label(host),"$helper connect "+MainActivity.quote(host.getString("id")))
    }

    @Composable fun Screen(a:MainActivity,busy:Boolean,close:()->Unit) {
        var revision by remember {mutableIntStateOf(0)}
        DisposableEffect(a) {
            val listener=SharedPreferences.OnSharedPreferenceChangeListener {_,key->
                if(key=="ssh"||key=="sshServer"||key=="lastError")revision++
            }
            a.prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose {a.prefs.unregisterOnSharedPreferenceChangeListener(listener)}
        }
        val data=remember(revision) {obj(a.prefs.getString("ssh","{}"))}
        val owned=remember(revision) {SshService.state(a)}
        val backend=data.optJSONObject("server")?:JSONObject()
        val phase=owned.optString("state","stopped")
        val active=phase in listOf("starting","running","stopping","unconfirmed") || backend.optBoolean("running")
        var section by rememberSaveable {mutableIntStateOf(0)}
        var hostEditor by remember {mutableStateOf<JSONObject?>(null)}
        var confirmation by remember {mutableStateOf<Pair<String,()->Unit>?>(null)}
        var publicInput by rememberSaveable {mutableStateOf("")}
        var lanConsent by remember {mutableStateOf(false)}
        var configuredPort by rememberSaveable(data.optInt("port",8022)) {mutableStateOf(data.optInt("port",8022).toString())}
        var lan by rememberSaveable(data.optBoolean("lan")) {mutableStateOf(data.optBoolean("lan"))}
        var password by rememberSaveable(data.optBoolean("password")) {mutableStateOf(data.optBoolean("password"))}
        val dirty=configuredPort!=data.optInt("port",8022).toString() || lan!=data.optBoolean("lan") || password!=data.optBoolean("password")
        var refreshNeeded by remember {mutableStateOf(true)}
        LaunchedEffect(busy,refreshNeeded) {
            if(refreshNeeded&&!busy){refreshNeeded=false;a.sshAction("status",JSONObject())}
        }
        // A service result changes independently of a runtime command. Refresh its
        // confirmed guest state when startup/shutdown completes, never start it here.
        LaunchedEffect(phase) {if(phase in listOf("running","stopped","error"))refreshNeeded=true}
        BackHandler {close()}
        Scaffold(modifier=Modifier.imePadding(),topBar={TopAppBar(title={Text("SSH")},navigationIcon={
            IconButton(onClick=close){Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back")}
        },actions={Loading.BarAction(busy||phase=="starting"||phase=="stopping"){IconButton(onClick={refreshNeeded=true}){Icon(Icons.Default.Refresh,"Refresh SSH status")}}})}) {padding->
            Column(Modifier.fillMaxSize().padding(padding)) {
                PrimaryTabRow(selectedTabIndex=section) {
                    Tab(selected=section==0,onClick={section=0},text={Text("Connect out")})
                    Tab(selected=section==1,onClick={section=1},text={Text("Accept in")})
                }
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                    val error=a.prefs.getString("lastError","")?:""
                    if(error.isNotEmpty())Card(Modifier.fillMaxWidth()) {Column(Modifier.padding(12.dp)) {
                        Text(error,color=MaterialTheme.colorScheme.error)
                        TextButton(onClick={a.prefs.edit().remove("lastError").apply()}) {Text("Dismiss")}
                    }}
                    if(section==0) {
                        Toggle("Saved SSH connections",data.optBoolean("client",true),!busy) {a.sshAction("client",request("enabled" to it))}
                        if(data.optBoolean("client",true)) {
                            Block("Hosts") {
                                data.rows("hosts").forEachIndexed {index,host->
                                    if(index>0)HorizontalDivider()
                                    Text(label(host),style=MaterialTheme.typography.titleMedium)
                                    if(host.optString("identity")!="managed")Text(host.optString("identity"),style=MaterialTheme.typography.bodySmall)
                                    val verified=host.optString("verifiedFingerprints")
                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        Button(onClick={connect(a,host)},enabled=!busy){Text("Connect")}
                                        OutlinedButton(onClick={hostEditor=host},enabled=!busy){Text("Edit")}
                                    }
                                    Row {
                                        TextButton(onClick={confirmation="Remove ${label(host)}? Keys are kept." to {a.sshAction("delete-host",request("id" to host.getString("id")))}} ,enabled=!busy){Text("Remove")}
                                        if(verified.isNotEmpty())TextButton(onClick={confirmation="Forget the accepted host key? Only do this if you know why the server's key changed." to {a.sshAction("forget-host-key",request("id" to host.getString("id")))}} ,enabled=!busy){Text("Forget host key")}
                                    }
                                }
                                Button(onClick={hostEditor=JSONObject()},enabled=!busy) {Text("Add host")}
                                Text("On first connect, compare the server's fingerprint before typing yes.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Block("This phone's key") {
                                if(data.optString("publicKey").isEmpty())Button(onClick={a.sshAction("generate-key",JSONObject())},enabled=!busy) {Text("Generate Ed25519 key")}
                                else {
                                    PublicValue(data.optString("identityFingerprint"))
                                    val importCommand="install -d -m 700 ~/.ssh && printf '%s\\n' "+MainActivity.quote(data.getString("publicKey"))+" >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
                                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick={copy(a,"Workbench public key",data.getString("publicKey"))}) {Text("Copy public key")}
                                        TextButton(onClick={copy(a,"Authorize Workbench on remote account",importCommand)}) {Text("Copy install command")}
                                    }
                                    Text("Run the install command on the server, or add the public key in your host's SSH settings.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    } else {
                        Block("Server") {
                            val actual=when {
                                phase=="running"->"Listening · ${owned.optString("detail")}"
                                phase=="starting"->"Starting…"
                                phase=="stopping"->"Stopping…"
                                phase=="error"->"Stopped · ${owned.optString("detail")}"
                                backend.optBoolean("running")->"A listener is running without an owner. Stop it."
                                phase=="unconfirmed"->"Not confirmed. Refresh."
                                else->"Off"
                            }
                            Text(actual,style=MaterialTheme.typography.titleMedium)
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Button(onClick={SshService.start(a)},enabled=!busy&&!active&&!dirty&&phase!="unconfirmed") {Text("Start server")}
                                OutlinedButton(onClick={SshService.stop(a)},enabled=active||phase=="unconfirmed"||phase=="error") {Text("Stop server")}
                            }
                            if(dirty)Text("Save settings before starting.",color=MaterialTheme.colorScheme.primary)
                            Text("Logins act as root inside Workbench's Debian, with access to your projects and saved credentials.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Block("Authorized computers") {
                            data.rows("authorizedKeys").forEach {key->
                                if(key.optString("comment").isNotEmpty())Text(key.optString("comment"))
                                PublicValue(key.getString("fingerprint"))
                                TextButton(onClick={confirmation="Revoke this key? Existing sessions stay open until you stop the server." to {a.sshAction("remove-authorized",request("key" to key.getString("key")))}} ,enabled=!busy){Text("Revoke")}
                                HorizontalDivider()
                            }
                            OutlinedTextField(value=publicInput,onValueChange={publicInput=it},label={Text("Public key (e.g. ~/.ssh/id_ed25519.pub)")},modifier=Modifier.fillMaxWidth(),minLines=2,maxLines=5,enabled=!busy)
                            Button(onClick={a.sshAction("authorize",request("publicKey" to publicInput));publicInput=""},enabled=!busy&&publicInput.isNotBlank()){Text("Authorize key")}
                        }
                        Block("Settings") {
                            OutlinedTextField(value=configuredPort,onValueChange={configuredPort=it},label={Text("Port")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),enabled=!busy&&!active,modifier=Modifier.fillMaxWidth())
                            Toggle("Allow network connections",lan,!busy&&!active) {if(it)lanConsent=true else lan=false}
                            Toggle("Allow password login",password,!busy&&!active&&(password||data.optBoolean("passwordReady"))) {password=it}
                            if(!data.optBoolean("passwordReady"))Text("Set a root password first to enable password login.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Button(onClick={a.sshAction("server-settings",request("port" to configuredPort,"lan" to lan,"lanConsent" to lan,"password" to password))},enabled=!busy&&!active&&dirty){Text("Save")}
                                TextButton(onClick={a.terminalCommand("ssh:passwd","Debian root password","passwd root")},enabled=!busy&&!active){Text("Set root password")}
                            }
                        }
                        Block("Connect") {
                            data.rows("hostKeys").forEach {key->
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) {PublicValue(key.optString("fingerprint"))}
                                    TextButton(onClick={copy(a,"SSH host fingerprint",key.getString("fingerprint"))}){Text("Copy")}
                                }
                            }
                            val number=data.optInt("port",8022)
                            val ips=addresses(a)
                            val endpoint=if(data.optBoolean("lan"))ips.firstOrNull() else "127.0.0.1"
                            if(!data.optBoolean("lan")) {
                                Text("Phone-only. Over USB, forward the port first:",style=MaterialTheme.typography.bodySmall)
                                CopyLine(a,"adb forward tcp:$number tcp:$number")
                            } else if(ips.isEmpty())Text("No network address found. Join a network and refresh.",style=MaterialTheme.typography.bodySmall)
                            if(endpoint!=null)CopyLine(a,"ssh -p $number root@$endpoint")
                        }
                    }
                }
            }
        }
        hostEditor?.let {host->HostEditor(host,busy,onDismiss={hostEditor=null}) {payload->a.sshAction("save-host",payload);hostEditor=null}}
        if(lanConsent)AlertDialog(onDismissRequest={lanConsent=false},title={Text("Allow network access?")},text={Text("The server listens on every network interface, including Wi-Fi, VPN and mobile data. Anyone who can reach this phone can try to log in. Use trusted networks and stop the server when done.")},confirmButton={TextButton(onClick={lan=true;lanConsent=false}){Text("Allow")}},dismissButton={TextButton(onClick={lanConsent=false}){Text("Keep phone-only")}})
        confirmation?.let {(message,action)->AlertDialog(onDismissRequest={confirmation=null},text={Text(message)},confirmButton={TextButton(onClick={confirmation=null;action()}){Text("Confirm")}},dismissButton={TextButton(onClick={confirmation=null}){Text("Cancel")}})}
    }

    @Composable private fun Block(title:String,content:@Composable ColumnScope.()->Unit) {
        Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(title,style=MaterialTheme.typography.titleMedium);content()
            }
        }
    }
    @Composable private fun PublicValue(value:String) {SelectionContainer {Text(value,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}}
    @Composable private fun CopyLine(a:MainActivity,value:String) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {PublicValue(value)}
            TextButton(onClick={copy(a,"Command",value)}){Text("Copy")}
        }
    }
    @Composable private fun Toggle(label:String,checked:Boolean,enabled:Boolean,onChecked:(Boolean)->Unit) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(label,Modifier.weight(1f));Switch(checked=checked,onCheckedChange=onChecked,enabled=enabled)
        }
    }
    @Composable private fun HostEditor(value:JSONObject,busy:Boolean,onDismiss:()->Unit,onSave:(JSONObject)->Unit) {
        var host by remember(value) {mutableStateOf(value.optString("host"))}
        var user by remember(value) {mutableStateOf(value.optString("user"))}
        var port by remember(value) {mutableStateOf(value.optInt("port",22).toString())}
        var identity by remember(value) {mutableStateOf(value.optString("identity","managed"))}
        AlertDialog(onDismissRequest=onDismiss,title={Text(if(value.has("id"))"Edit SSH host" else "Add SSH host")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host,{host=it},label={Text("Hostname or IP address")},singleLine=true,modifier=Modifier.fillMaxWidth())
                OutlinedTextField(user,{user=it},label={Text("Remote username")},singleLine=true,modifier=Modifier.fillMaxWidth())
                OutlinedTextField(port,{port=it},label={Text("SSH port")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth())
                OutlinedTextField(identity,{identity=it},label={Text("Key")},supportingText={Text("managed, or a private-key path such as /root/.ssh/id_ed25519")},singleLine=true,modifier=Modifier.fillMaxWidth())
            }
        },confirmButton={TextButton(onClick={onSave(request("id" to value.optString("id"),"host" to host,"user" to user,"port" to port,"identity" to identity))},enabled=!busy&&host.isNotBlank()&&user.isNotBlank()){Text("Save host")}},dismissButton={TextButton(onClick=onDismiss){Text("Cancel")}})
    }
}
