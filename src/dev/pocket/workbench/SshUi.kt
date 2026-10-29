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
        },actions={IconButton(onClick={refreshNeeded=true},enabled=!busy){Icon(Icons.Default.Refresh,"Refresh SSH status")}})}) {padding->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if(busy||phase=="starting"||phase=="stopping")LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal=16.dp))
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
                        Text("Connect to another computer",style=MaterialTheme.typography.titleLarge)
                        Text("An SSH client connects out; it does not listen for incoming connections. Turning these managed controls off prevents new managed connections, but does not end existing terminal sessions, disable Debian's command-line ssh or act as a firewall.")
                        Toggle("Managed outgoing SSH",data.optBoolean("client",true),!busy) {a.sshAction("client",request("enabled" to it))}
                        if(data.optBoolean("client",true)) {
                            Block("1 · Prepare your key") {
                                Text("Generate a private key kept in this app's Debian sandbox. It is unencrypted on disk; protect the phone and its backups. Only the public half is shown or copied.")
                                if(data.optString("publicKey").isEmpty())Button(onClick={a.sshAction("generate-key",JSONObject())},enabled=!busy) {Text("Generate Ed25519 key")}
                                else {
                                    PublicValue(data.optString("identityFingerprint"))
                                    PublicValue(data.optString("publicKey"))
                                    OutlinedButton(onClick={copy(a,"Workbench public key",data.getString("publicKey"))}) {Text("Copy public key")}
                                    val importCommand="install -d -m 700 ~/.ssh && printf '%s\\n' "+MainActivity.quote(data.getString("publicKey"))+" >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
                                    Text("For a Linux/OpenSSH server, run this in an existing trusted terminal logged into the remote account:")
                                    PublicValue(importCommand)
                                    OutlinedButton(onClick={copy(a,"Authorize Workbench on remote account",importCommand)}) {Text("Copy public-key import command")}
                                }
                                Text("For a hosted SSH service, add the public key in its SSH-key settings instead. Never copy the private key. You can choose an existing Debian private-key path below; encrypted keys prompt in the terminal.")
                            }
                            Block("2 · Save a destination") {
                                Text("The destination must already run an SSH server and be reachable from this phone. Use its hostname or IP, your login name on that computer, and its SSH port (usually 22). This is separate from Workbench's incoming port.")
                                Button(onClick={hostEditor=JSONObject()},enabled=!busy) {Text("Add host")}
                                data.rows("hosts").forEach {host->
                                    HorizontalDivider()
                                    Text("${host.optString("user")}@${host.optString("host")}:${host.optInt("port")}",style=MaterialTheme.typography.titleMedium)
                                    Text(if(host.optString("identity")=="managed")"Key: managed Ed25519" else "Key: ${host.optString("identity")}")
                                    val verified=host.optString("verifiedFingerprints")
                                    if(verified.isEmpty())Text("Host key not trusted yet. The first connection asks you to verify its fingerprint.")
                                    else {Text("Previously accepted host keys");PublicValue(verified)}
                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        Button(onClick={
                                            a.terminalCommand("ssh:"+host.getString("id"),"SSH · "+host.getString("host"),"$helper connect "+MainActivity.quote(host.getString("id")))
                                        },enabled=!busy){Text("Connect")}
                                        OutlinedButton(onClick={hostEditor=host},enabled=!busy){Text("Edit")}
                                    }
                                    TextButton(onClick={confirmation="Remove this saved destination? Its private key and known host key are kept." to {a.sshAction("delete-host",request("id" to host.getString("id")))}} ,enabled=!busy){Text("Remove saved host")}
                                    if(verified.isNotEmpty())TextButton(onClick={confirmation="Forget the accepted host key? Only do this after independently verifying why the remote key changed. The next connection will ask again; this does not verify the new key." to {a.sshAction("forget-host-key",request("id" to host.getString("id")))}} ,enabled=!busy){Text("Forget accepted host key")}
                                }
                            }
                            Block("3 · Verify and connect") {
                                Text("Ask the server owner for its SHA256 host-key fingerprint through a separate trusted channel. In the dedicated terminal, compare it before answering yes. A changed key is rejected; do not bypass that warning. Use exit to disconnect. Connect returns to the same terminal while it is running; editing a profile does not move that existing connection. Returning here does not end it.")
                            }
                        }
                    } else {
                        Text("Connect into Workbench",style=MaterialTheme.typography.titleLarge)
                        Text("The root account is root inside this app's Debian sandbox, not Android root. A login can read and change Workbench projects, keys and saved tool credentials. Start only when needed; Stop ends the listener and all its SSH sessions.")
                        Block("Server status") {
                            val actual=when {
                                phase=="running"->"Listening · ${owned.optString("detail")}"
                                phase=="starting"->"Starting · verifying the owned listener and host key"
                                phase=="stopping"->"Stopping listener and sessions"
                                phase=="error"->"Stopped or failed · ${owned.optString("detail")}. Refresh to confirm."
                                backend.optBoolean("running")->if(backend.optBoolean("listening"))"Listener exists without a confirmed service owner. Stop it now." else "Server process exists; listening is not confirmed. Stop it now."
                                phase=="unconfirmed"->"No live service owner. Refresh to confirm watchdog shutdown."
                                else->"Off · no managed listener"
                            }
                            Text(actual,style=MaterialTheme.typography.titleMedium)
                            Text("Never started on launch, reboot or Android process recreation. Closing this screen leaves an explicitly started foreground service running; removing the app task stops it. If Android kills its owner, the control-pipe watchdog closes SSH instead of resurrecting it.")
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Button(onClick={SshService.start(a)},enabled=!busy&&!active&&!dirty&&phase!="unconfirmed") {Text("Start server")}
                                OutlinedButton(onClick={SshService.stop(a)},enabled=active||phase=="unconfirmed"||phase=="error") {Text("Stop server")}
                            }
                            if(dirty)Text("Save the settings below before starting.",color=MaterialTheme.colorScheme.primary)
                        }
                        Block("1 · Authorize a computer") {
                            Text("On the connecting computer, run ssh-keygen -t ed25519 only if you do not already have a key; do not overwrite an existing one. Then run the command below and paste its public-key output here. Existing ~/.ssh/authorized_keys is not used by this managed server.")
                            PublicValue("cat ~/.ssh/id_ed25519.pub")
                            OutlinedButton(onClick={copy(a,"Read computer public key","cat ~/.ssh/id_ed25519.pub")}) {Text("Copy public-key read command")}
                            OutlinedTextField(value=publicInput,onValueChange={publicInput=it},label={Text("Computer's public key")},modifier=Modifier.fillMaxWidth(),minLines=2,maxLines=5,enabled=!busy)
                            Button(onClick={a.sshAction("authorize",request("publicKey" to publicInput));publicInput=""},enabled=!busy&&publicInput.isNotBlank()){Text("Authorize public key")}
                            data.rows("authorizedKeys").forEach {key->
                                HorizontalDivider();if(key.optString("comment").isNotEmpty())Text(key.optString("comment"))
                                PublicValue(key.getString("fingerprint"))
                                TextButton(onClick={confirmation="Revoke this computer's key? New connections using it will be denied. Stop the server too if you need to end an already connected session." to {a.sshAction("remove-authorized",request("key" to key.getString("key")))}} ,enabled=!busy){Text("Revoke key")}
                            }
                        }
                        Block("2 · Choose exposure and authentication") {
                            OutlinedTextField(value=configuredPort,onValueChange={configuredPort=it},label={Text("Port (1024–65535)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),enabled=!busy&&!active,modifier=Modifier.fillMaxWidth())
                            Toggle("Allow LAN connections",lan,!busy&&!active) {if(it)lanConsent=true else lan=false}
                            Text(if(lan)"Binds IPv4 0.0.0.0: reachable through any accessible IPv4 interface, potentially Wi-Fi, VPN or cellular. This is not a LAN firewall. Do not configure router port forwarding or public tunnels." else "Default: 127.0.0.1 only. Other devices cannot connect directly. For a trusted USB computer, use adb forward as shown below, or explicitly allow network exposure.")
                            Text("Key-only is the default. Debian may ship root locked; startup replaces only a locked/empty account password with an unpredictable, never-retained hash so OpenSSH can accept keys. It never creates an empty/default password or enables password login automatically.")
                            OutlinedButton(onClick={a.terminalCommand("ssh:passwd","Debian root password","passwd root")},enabled=!busy&&!active){Text("Set / change Debian root password")}
                            Text("The native passwd terminal asks privately for the password twice. Press Ctrl+C at a password prompt to cancel without changing it. The password is not placed in a command, app form, log or saved UI state. Finish with exit if a shell remains, then Refresh here. Setting a password alone does not enable SSH password login.")
                            Toggle("Allow SSH password login (optional)",password,!busy&&!active&&(password||data.optBoolean("passwordReady"))) {password=it}
                            if(!data.optBoolean("passwordReady"))Text("Password login stays unavailable until you set a nonempty Debian root password and refresh.")
                            Button(onClick={a.sshAction("server-settings",request("port" to configuredPort,"lan" to lan,"lanConsent" to lan,"password" to password))},enabled=!busy&&!active&&dirty){Text("Save server settings")}
                        }
                        Block("3 · Verify this server and connect") {
                            Text("Before accepting this server on another computer, compare its SHA256 fingerprint below. Per-install private host keys stay in Debian; they are never copied by this screen.")
                            data.rows("hostKeys").forEach {key->
                                PublicValue(key.optString("fingerprint"))
                                OutlinedButton(onClick={copy(a,"SSH host fingerprint",key.getString("fingerprint"))}){Text("Copy fingerprint")}
                            }
                            val number=data.optInt("port",8022)
                            val ips=addresses(a)
                            val endpoint=if(data.optBoolean("lan"))ips.firstOrNull() else "127.0.0.1"
                            if(!data.optBoolean("lan")) {
                                Text("For a trusted USB computer with Android platform-tools and authorized USB debugging, run:")
                                PublicValue("adb forward tcp:$number tcp:$number")
                                OutlinedButton(onClick={copy(a,"USB SSH forwarding","adb forward tcp:$number tcp:$number")}){Text("Copy USB forwarding command")}
                            } else {
                                Text("Current active-network IPv4 candidates: "+if(ips.isEmpty())"none detected; connect to a trusted network and refresh." else ips.joinToString())
                                Text("Use the phone's reachable address. Network isolation or a VPN may prevent access. This app does not open router/firewall ports.")
                            }
                            if(endpoint!=null) {
                                val command="ssh -p $number root@$endpoint"
                                PublicValue(command)
                                OutlinedButton(onClick={copy(a,"Connect to Workbench",command)}){Text("Copy connection command")}
                            }
                            Text("On the other computer, use the matching private key (ssh -i PATH … if it is not your default). Root here means Debian only. Stop the server when finished; for USB also remove the forward with adb forward --remove tcp:$number.")
                        }
                    }
                }
            }
        }
        hostEditor?.let {host->HostEditor(host,busy,onDismiss={hostEditor=null}) {payload->a.sshAction("save-host",payload);hostEditor=null}}
        if(lanConsent)AlertDialog(onDismissRequest={lanConsent=false},title={Text("Allow network access?")},text={Text("This binds all IPv4 interfaces, not just Wi-Fi. Anyone who can reach this phone can attempt login. Only authorized keys work unless you separately enable password login. Use a trusted network, do not forward a public router port, and stop the server when done.")},confirmButton={TextButton(onClick={lan=true;lanConsent=false}){Text("Allow network binding")}},dismissButton={TextButton(onClick={lanConsent=false}){Text("Keep phone-only")}})
        confirmation?.let {(message,action)->AlertDialog(onDismissRequest={confirmation=null},title={Text("Confirm SSH change")},text={Text(message)},confirmButton={TextButton(onClick={confirmation=null;action()}){Text("Confirm")}},dismissButton={TextButton(onClick={confirmation=null}){Text("Cancel")}})}
    }

    @Composable private fun Block(title:String,content:@Composable ColumnScope.()->Unit) {
        Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(title,style=MaterialTheme.typography.titleMedium);content()
            }
        }
    }
    @Composable private fun PublicValue(value:String) {SelectionContainer {Text(value,style=MaterialTheme.typography.bodySmall)}}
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
                OutlinedTextField(identity,{identity=it},label={Text("Key: managed or Debian private-key path")},singleLine=true,modifier=Modifier.fillMaxWidth())
                Text("Use managed for the generated key, or an existing absolute private-key path such as /root/.ssh/id_ed25519. Never paste key contents here.")
                Text("Enter the address only, without ssh://, username or port. The username belongs to the remote computer; it need not be root.")
            }
        },confirmButton={TextButton(onClick={onSave(request("id" to value.optString("id"),"host" to host,"user" to user,"port" to port,"identity" to identity))},enabled=!busy&&host.isNotBlank()&&user.isNotBlank()){Text("Save host")}},dismissButton={TextButton(onClick=onDismiss){Text("Cancel")}})
    }
}
