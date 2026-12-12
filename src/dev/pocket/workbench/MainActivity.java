package dev.pocket.workbench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.os.Bundle;
import android.util.Base64;
import androidx.activity.ComponentActivity;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Command ownership remains outside composition; results survive activity recreation. */
public final class MainActivity extends ComponentActivity {
    static final String HOME="/root";
    static final int PANEL=0xff14171d, TEXT=0xffe4e7ee, ACCENT=0xff82b1ff;
    SharedPreferences prefs;
    boolean registered;
    boolean toolsScreenVisible;
    String suggestedSetupTool="";
    Runnable editorDraftFlush;
    void flushEditorDraft(){if(editorDraftFlush!=null)editorDraftFlush.run();}
    boolean editorSavePending(String path,String scope){
        try{
            JSONObject job=new JSONObject(prefs.getString("job."+prefs.getString("pending",""),"{}"));
            return path.equals(job.optString("editorPath"))&&scope.equals(job.optString("editorScope"));
        }catch(JSONException ignored){return false;}
    }
    final BroadcastReceiver updates=new BroadcastReceiver(){@Override public void onReceive(Context c,Intent i){consumeResult();}};

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        AppLog.init(this);
        prefs=getSharedPreferences(RuntimeService.PREFS,0);
        try{
            new JobJournal(this).recover();
            String pending=prefs.getString("pending","");
            if(!pending.isEmpty()&&"interrupted".equals(new JobJournal(this).read(pending).optString("state")))
                prefs.edit().putString("runtimeState",new AppRuntime(this).ready()?"ready":"interrupted").commit();
        }catch(Exception error){prefs.edit().putString("lastError","Could not recover the interrupted command metadata. Existing artifacts and history were preserved. "+error.getMessage()).commit();}
        AppLog.event("activity_create");
        ChatNotifications.recover(this);
        CatalogLoader.prefetch(this);
        for(String key:prefs.getAll().keySet()){
            if(key.startsWith("chatTerminalView:")){
                String p=key.substring("chatTerminalView:".length()),engine=prefs.getString(key,"");
                if(!TerminalPane.hasLiveSession(TerminalPane.chatKey(p,engine)))prefs.edit().remove(key).putBoolean(chatKey("chatSynced",engine,p),false).apply();
            }
        }
        repairProjectPaths();
        consumeResult();
        continueChatHandoffs();
        if(!ChatNotifications.open(this,prefs,getIntent())&&state==null)projects();
        WorkbenchUi.show(this);
        AppLaunch.created(this,state);
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);
        if(!ChatNotifications.open(this,prefs,intent)&&Intent.ACTION_MAIN.equals(intent.getAction()))projects();
        AppLaunch.handle(this,intent);
    }
    @Override protected void onResume(){
        super.onResume();
        ChatNotifications.foreground(true);
        if(!registered){registerReceiver(updates,new IntentFilter("dev.pocket.workbench.RESULT"),Context.RECEIVER_NOT_EXPORTED);registered=true;}
        consumeResult();
        if("Chat".equals(prefs.getString("tab",""))){
            String engine=stored("engine");
            if(!engine.isEmpty()&&!chatTerminalActive()&&!chatHandoffActive()&&!chatHistoryReady(engine)&&chatSyncError(engine).isEmpty())syncChat(engine);
        }
        if(toolsScreenVisible&&!busy()&&new AppRuntime(this).ready())toolsAction("status","tailscale");
    }
    @Override protected void onPause(){flushEditorDraft();if(registered){unregisterReceiver(updates);registered=false;}ChatNotifications.foreground(false);super.onPause();}
    @Override protected void onSaveInstanceState(Bundle state){flushEditorDraft();super.onSaveInstanceState(state);}
    @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){super.onActivityResult(requestCode,resultCode,data);if(!PhoneImport.onActivityResult(this,requestCode,resultCode,data))ChatAttachments.onActivityResult(this,requestCode,resultCode,data);}
    String project(){return prefs.getString("project","");}
    /** Main command queue only; Run commands use their own lane. */
    boolean busy(){return !prefs.getString("pending","").isEmpty();}
    /** True while a Run command (kind "run") awaits its result; at most one at a time. */
    boolean runBusy(){return !prefs.getString("runPending","").isEmpty();}
    private static String lane(String kind){return kind.equals("run")?"runPending":"pending";}
    void message(String value){new AlertDialog.Builder(this).setMessage(value).setPositiveButton("OK",null).show();}
    void select(String tab){prefs.edit().putString("tab",tab).apply();}
    void save(String key,String value){prefs.edit().putString(key+":"+project(),value).apply();}
    String stored(String key){return prefs.getString(key+":"+project(),"");}
    static String quote(String value){return "'"+value.replace("'","'\\''")+"'";}
    static String pythonString(String value){return "__import__('base64').b64decode('"+Base64.encodeToString(value.getBytes(StandardCharsets.UTF_8),Base64.NO_WRAP)+"').decode('utf-8')";}
    void projects(){SharedPreferences.Editor edit=prefs.edit();String current=project();if(!current.isEmpty())edit.putString("lastProject",current);edit.putString("project","").apply();}
    void openProject(String path){
        if(!wellFormedProjectPath(path)){message("Choose an absolute folder path without backslashes.");return;}
        try{workspace("open",new JSONObject().put("path",path));}catch(JSONException e){message(e.toString());}
    }
    void createProject(String path){
        if(!wellFormedProjectPath(path)){message("Choose an absolute folder path without backslashes.");return;}
        try{workspace("create",new JSONObject().put("path",path));}catch(JSONException e){message(e.toString());}
    }
    /** Mirrors workspace.py well_formed_project_path. JSON-escaped text such as \/root\/GitHub\/test is relative and once resolved under /root/GitHub. */
    static boolean wellFormedProjectPath(String value){
        if(value==null||!value.startsWith("/"))return false;
        for(int n=0;n<value.length();n++){char c=value.charAt(n);if(c=='\\'||c<32||c==127)return false;}
        String trimmed=value.replaceFirst("/+$","");
        if(trimmed.isEmpty())return false;
        for(String part:trimmed.substring(1).split("/",-1))if(part.isEmpty()||part.equals(".")||part.equals(".."))return false;
        return true;
    }
    /** Drops malformed saved project paths from Home's lists and selection. Per-project data keys are left untouched. */
    private void repairProjectPaths(){
        SharedPreferences.Editor edit=prefs.edit();
        boolean changed=false;
        for(String list:new String[]{"recent","projects"}){
            try{
                JSONArray old=new JSONArray(prefs.getString(list,"[]")),next=new JSONArray();
                for(int n=0;n<old.length();n++){String path=old.optString(n);if(wellFormedProjectPath(path))next.put(path);}
                if(next.length()!=old.length()){edit.putString(list,next.toString());changed=true;}
            }catch(JSONException malformed){AppLog.event("project_list_unreadable");}
        }
        for(String key:new String[]{"project","lastProject"}){
            String path=prefs.getString(key,"");
            if(!path.isEmpty()&&!wellFormedProjectPath(path)){edit.remove(key);changed=true;}
        }
        if(changed&&edit.commit())AppLog.event("project_paths_repaired");
    }
    void deleteProject(String path,String confirmation){
        if(busy()||runBusy()){message("Wait for the current command to finish.");return;}
        if(TerminalActivity.hasLiveSession(path)){message("End this project's terminal session before deleting its files.");return;}
        try{workspace("delete",new JSONObject().put("path",path).put("confirm",confirmation));}catch(JSONException e){message(e.toString());}
    }
    void removeProject(String path){
        try{SharedPreferences.Editor edit=prefs.edit();forgetProject(path,true,edit);edit.putString("notice","Removed from Home. The repository and its files remain on the phone.").apply();}
        catch(JSONException e){message(e.toString());}
    }
    private void forgetProject(String path,boolean hide,SharedPreferences.Editor edit)throws JSONException{
        for(String list:new String[]{"recent","projects"}){
            JSONArray old=new JSONArray(prefs.getString(list,"[]")),next=new JSONArray();
            for(int n=0;n<old.length();n++)if(!old.getString(n).equals(path))next.put(old.getString(n));
            edit.putString(list,next.toString());
        }
        java.util.Set<String> hidden=new java.util.HashSet<>(prefs.getStringSet("hiddenProjects",java.util.Collections.emptySet()));
        if(hide)hidden.add(path);else hidden.remove(path);
        edit.putStringSet("hiddenProjects",hidden);
        if(project().equals(path))edit.putString("project","");
        if(prefs.getString("lastProject","").equals(path))edit.remove("lastProject");
        if(!hide)for(String key:prefs.getAll().keySet())if(key.endsWith(":"+path))edit.remove(key);
    }
    void workspace(String operation,JSONObject request){
        if(busy())return;
        try{
            request.put("op",operation);
            String p=project();
            if(!p.isEmpty())request.put("project",p);
            execute("workspace:"+operation,"python3 /root/.local/share/workbench/workspace.py",p.isEmpty()||operation.equals("open")||operation.equals("create")||operation.equals("init")||operation.equals("github-clone")?HOME:p,request.toString());
        }catch(Exception e){message(e.toString());}
    }
    void terminal(){
        if(!new AppRuntime(this).ready()){message("Install the Workbench runtime first.");return;}
        startActivity(new Intent(this,TerminalActivity.class).putExtra("project",project().isEmpty()?HOME:project()).putExtra("title",project().isEmpty()?"Debian shell":project().substring(project().lastIndexOf('/')+1)));
    }
    void terminalCommand(String key,String title,String command){
        if(!new AppRuntime(this).ready()){message("Install the Workbench runtime first.");return;}
        startActivity(new Intent(this,TerminalActivity.class).putExtra("project",HOME).putExtra("sessionKey","command:"+key).putExtra("title",title).putExtra("command",command));
    }
    boolean chatTerminalActive(){return TerminalPane.hasChatSession(project());}
    boolean nativeChatResident(String engine){return NativeAgentSession.hasSession(project(),engine);}
    void closeNativeAgent(String p,String engine,Runnable onReaped){NativeAgentSession.close(p,engine,onReaped);}
    boolean nativeChatRunning(){
        try{
            JSONObject job=new JSONObject(prefs.getString("job."+prefs.getString("pending",""),"{}"));
            return "chat".equals(job.optString("kind"))&&project().equals(job.optString("project"))&&!job.optBoolean("finished",true);
        }catch(JSONException ignored){return false;}
    }
    private static String chatKey(String prefix,String engine,String project){return prefix+":"+engine+":"+project;}
    boolean chatHistoryReady(String engine){return prefs.getBoolean(chatKey("chatSynced",engine,project()),false);}
    String chatSyncError(String engine){return prefs.getString(chatKey("chatSyncError",engine,project()),"");}
    boolean chatHandoffActive(){return !prefs.getString("chatHandoff:"+project(),"").isEmpty();}
    boolean chatTerminalVisible(String engine){return engine.equals(prefs.getString("chatTerminalView:"+project(),""));}
    boolean canNewChat(String engine){
        if(project().isEmpty()||!java.util.Arrays.asList("omp","opencode","codex","claude","gemini").contains(engine)||
            !new AppRuntime(this).ready()||busy()||chatHandoffActive())return false;
        for(NativeAgentSession.SessionInfo session:NativeAgentSession.activeSessions())
            if(session.busy||(project().equals(session.project)&&engine.equals(session.engine)&&session.closing))return false;
        return !chatTerminalActive()||TerminalPane.hasLiveSession(TerminalPane.chatKey(project(),engine));
    }
    void newChat(String engine){changeChat(engine,"new","");}
    void resumeChat(String engine,String sessionId){
        if(sessionId==null||sessionId.isEmpty()){message("Choose a conversation to resume.");return;}
        changeChat(engine,"resume",sessionId);
    }
    private void changeChat(String engine,String operation,String sessionId){
        if(!canNewChat(engine)){message("Wait for the current reply, command or handoff to finish. Switch any other CLI terminal back to Native chat first.");return;}
        String p=project();
        if(TerminalPane.hasLiveSession(TerminalPane.chatKey(p,engine))){
            new AlertDialog.Builder(this).setTitle(operation.equals("new")?"Start a new chat?":"Resume this chat?")
                .setMessage("The CLI terminal may still be generating a reply or running a tool. Stop it before changing conversations. Its saved history and your unsent draft will be kept; an unfinished reply may be interrupted.")
                .setNegativeButton("Wait",null).setPositiveButton(operation.equals("new")?"Stop and new":"Stop and resume",(dialog,which)->beginChatChange(p,engine,operation,sessionId)).show();
        }else beginChatChange(p,engine,operation,sessionId);
    }
    private void beginChatChange(String p,String engine,String operation,String sessionId){
        if(!p.equals(project())||!canNewChat(engine)){message("The active project or command changed. Try again when it is idle.");return;}
        try{
            JSONObject request=new JSONObject().put("op",operation).put("engine",engine).put("mode","native").put("stage","stopping").put("changeId",UUID.randomUUID().toString());
            if(operation.equals("resume"))request.put("sessionId",sessionId);
            if(!prefs.edit().putString("chatHandoff:"+p,request.toString()).commit())throw new IOException("Could not save the conversation change request.");
            TerminalPane.endSession(TerminalPane.chatKey(p,engine),()->{
                try{
                    request.put("stage","waiting");
                    if(!prefs.edit().putString("chatHandoff:"+p,request.toString()).remove("chatTerminalView:"+p).commit())throw new IOException("Could not save the stopped CLI state.");
                    continueChatHandoff(p);
                }catch(Exception error){prefs.edit().remove("chatHandoff:"+p).putString("lastError",error.toString()).apply();}
            });
        }catch(Exception error){message(error.toString());}
    }
    boolean listChatSessions(String engine){
        if(!canNewChat(engine))return false;
        try{return execute("chatSessions","python3 /root/.local/share/workbench/session_sync.py",project(),
            new JSONObject().put("op","list").put("engine",engine).put("project",project()).toString());}
        catch(JSONException error){message(error.toString());return false;}
    }
    boolean canStartChatTerminal(String engine){
        if(project().isEmpty()){message("Open a project before starting chat.");return false;}
        if(!java.util.Arrays.asList("omp","opencode","codex","claude","gemini").contains(engine)){message("Choose a supported CLI first.");return false;}
        if(!new AppRuntime(this).ready()){message("Install the Workbench runtime first.");return false;}
        if(chatHandoffActive())return false;
        if(busy()&&!nativeChatRunning()){message("Wait for the current command to finish.");return false;}
        if(chatTerminalActive()&&!TerminalPane.hasLiveSession(TerminalPane.chatKey(project(),engine))){
            message("Switch the active CLI back to Native chat before choosing another CLI.");return false;
        }
        return true;
    }
    /** The CLI command for a chat terminal, or null when its handoff configuration is unavailable. */
    String chatTerminalCommand(String engine){
        try{
            JSONObject config=new JSONObject(prefs.getString("chatTerminalConfig:"+project(),"{}"));
            if(!engine.equals(config.optString("engine"))||!config.has("model"))return null;
            return "exec python3 "+quote("/root/.local/share/workbench/chat_terminal.py")+" --engine "+quote(engine)+" --project "+quote(project())+" --model "+quote(config.getString("model"))+" --thinking-level "+quote(config.optString("thinkingLevel"));
        }catch(JSONException error){return null;}
    }
    void openChatTerminal(String engine,String model,String thinkingLevel){
        if(!canStartChatTerminal(engine))return;
        if(TerminalPane.hasLiveSession(TerminalPane.chatKey(project(),engine))){
            prefs.edit().putString("chatTerminalView:"+project(),engine).apply();return;
        }
        try{
            JSONObject request=new JSONObject().put("engine",engine).put("model",model).put("thinkingLevel",thinkingLevel).put("mode","terminal").put("stage","waiting");
            prefs.edit().putString("chatHandoff:"+project(),request.toString()).putBoolean(chatKey("chatSynced",engine,project()),false).remove(chatKey("chatSyncError",engine,project())).commit();
            continueChatHandoff(project());
        }catch(JSONException error){message(error.toString());}
    }
    void returnToNativeChat(String engine){
        String p=project(),key=TerminalPane.chatKey(p,engine);
        if(chatHandoffActive())return;
        if(TerminalPane.hasLiveSession(key)){
            new AlertDialog.Builder(this).setTitle("Switch to Native chat?")
                .setMessage("The CLI may still be generating a reply or running a tool. Wait to keep it running, or stop it and switch. Workbench will wait for the CLI to exit, then load this same conversation; any unfinished reply may be interrupted.")
                .setNegativeButton("Wait",null).setPositiveButton("Stop and switch",(dialog,which)->finishChatTerminal(p,engine)).show();
        }else finishChatTerminal(p,engine);
    }
    void chatTerminalEnded(String p,String engine){
        if(!TerminalPane.hasLiveSession(TerminalPane.chatKey(p,engine))&&prefs.getString("chatHandoff:"+p,"").isEmpty())finishChatTerminal(p,engine);
    }
    private void finishChatTerminal(String p,String engine){
        try{
            JSONObject request=new JSONObject().put("engine",engine).put("mode","native").put("stage","stopping");
            prefs.edit().putString("chatHandoff:"+p,request.toString()).putBoolean(chatKey("chatSynced",engine,p),false).remove(chatKey("chatSyncError",engine,p)).commit();
            TerminalPane.endSession(TerminalPane.chatKey(p,engine),()->{
                try{
                    request.put("stage","waiting");
                    prefs.edit().putString("chatHandoff:"+p,request.toString()).remove("chatTerminalView:"+p).commit();
                    continueChatHandoff(p);
                }catch(JSONException error){prefs.edit().remove("chatHandoff:"+p).putString(chatKey("chatSyncError",engine,p),error.toString()).apply();}
            });
        }catch(JSONException error){message(error.toString());}
    }
    boolean syncChat(String engine){
        if(engine.isEmpty()||busy()||chatTerminalActive()||chatHandoffActive()||NativeAgentSession.hasSession(project(),engine)||!new AppRuntime(this).ready())return false;
        return launchChatSync(project(),engine,new JSONObject());
    }
    private boolean launchChatSync(String p,String engine,JSONObject handoff){
        try{
            JSONObject request=new JSONObject(handoff.toString()).put("op",handoff.optString("op","sync")).put("engine",engine).put("project",p);
            boolean changing=!request.getString("op").equals("sync");
            if(!changing)prefs.edit().putBoolean(chatKey("chatSynced",engine,p),false).remove(chatKey("chatSyncError",engine,p)).apply();
            boolean launched=execute("chatSync","python3 /root/.local/share/workbench/session_sync.py",p,request.toString());
            if(!launched)prefs.edit().putString(chatKey("chatSyncError",engine,p),prefs.getString("lastError","Could not start the CLI conversation sync.")).apply();
            return launched;
        }catch(JSONException error){prefs.edit().putString(chatKey("chatSyncError",engine,p),error.toString()).apply();return false;}
    }
    private void continueChatHandoff(String p){
        if(busy())return;
        String raw=prefs.getString("chatHandoff:"+p,"");if(raw.isEmpty())return;
        try{
            JSONObject request=new JSONObject(raw);String engine=request.getString("engine");
            if(TerminalPane.hasLiveSession(TerminalPane.chatKey(p,engine)))return;
            if(!request.optString("op","sync").equals("sync")&&!"reaped".equals(request.optString("stage"))){
                NativeAgentSession.close(p,engine,()->{
                    try{
                        JSONObject current=new JSONObject(prefs.getString("chatHandoff:"+p,"{}"));
                        if(!request.getString("changeId").equals(current.optString("changeId"))||"reaped".equals(current.optString("stage")))return;
                        current.put("stage","reaped");
                        if(!prefs.edit().putString("chatHandoff:"+p,current.toString()).commit())throw new IOException("Could not save the stopped CLI state.");
                        continueChatHandoff(p);
                    }catch(Exception error){prefs.edit().remove("chatHandoff:"+p).putString("lastError",error.toString()).apply();}
                });
                return;
            }
            if(NativeAgentSession.hasSession(p,engine)){
                NativeAgentSession.close(p,engine,()->continueChatHandoff(p));
                return;
            }
            if(!launchChatSync(p,engine,request))prefs.edit().remove("chatHandoff:"+p).apply();
        }catch(JSONException error){prefs.edit().remove("chatHandoff:"+p).putString("lastError",error.toString()).apply();}
    }
    private void continueChatHandoffs(){
        for(String key:prefs.getAll().keySet()){
            if(busy())return;
            if(key.startsWith("chatHandoff:"))continueChatHandoff(key.substring("chatHandoff:".length()));
        }
    }
    void toolsAction(String operation,String tool){
        try{helper("tools","tools.py",operation,new JSONObject().put("tool",tool));}catch(JSONException error){message(error.toString());}
    }
    boolean tailscaleDaemonOwned(){return TerminalActivity.hasTailscaleDaemonSession();}
    void stopTailscaleDaemon(){
        if(!tailscaleDaemonOwned()){message("Workbench has no active Tailscale daemon terminal to stop. Refresh status to check the private socket.");return;}
        new AlertDialog.Builder(this).setTitle("Stop Workbench Tailscale?")
            .setMessage("End only the Tailscale daemon terminal. Other terminals and the Android Tailscale app stay untouched. The saved node identity remains in Workbench's private Debian storage.")
            .setNegativeButton("Cancel",null).setPositiveButton("Stop daemon",(dialog,which)->{
                TerminalActivity.endTailscaleDaemonSession();
                if(!busy())toolsAction("status","tailscale");
            }).show();
    }
    void sshAction(String operation,JSONObject request){helper("ssh","ssh.py",operation,request);}
    void browseAction(String operation,JSONObject request){helper("browser","workspace.py",operation,request);}
    void packagesAction(String operation,JSONObject request){helper("packages","packages.py",operation,request);}
    void storageAction(String operation,JSONObject request){helper("storage","storage.py",operation,request);}
    private void helper(String kind,String script,String operation,JSONObject request){
        try{request.put("op",operation);execute(kind,"python3 /root/.local/share/workbench/"+script,HOME,request.toString());}catch(JSONException error){message(error.toString());}
    }
    String cachedModelCatalog(String engine){return prefs.getString(CatalogLoader.cacheKey(engine),"");}
    String latestModelCatalog(String engine){return prefs.getString(CatalogLoader.attemptKey(engine),"");}
    boolean refreshEngineInventory(){
        try{return execute("engines","python3 /root/.local/share/workbench/providers.py",HOME,new JSONObject().put("op","engines").toString());}
        catch(JSONException error){message(error.toString());return false;}
    }
    /** Loads catalogs in the background, outside the command queue; results land in the global cache. */
    void modelCatalogs(java.util.Collection<String> engines){CatalogLoader.load(this,engines);}
    /** Reasoning levels for the selected model; empty until loaded for CLIs that defer them. */
    String modelEffort(String engine,String model){return prefs.getString(CatalogLoader.effortKey(engine,model),"");}
    void loadModelEffort(String engine,String model){CatalogLoader.loadEffort(this,engine,model);}
    void installRuntime(){
        new AlertDialog.Builder(this).setTitle("Install private runtime?").setMessage("Download Debian ARM64, Git, Python, certificates and SSH into Workbench. Allow about 100 MB download and 500 MB storage. Existing Termux data stays untouched. No accounts or projects are imported. SSH server stays off.")
            .setNegativeButton("Cancel",null).setPositiveButton("Install",(dialog,which)->launchJob("runtimeInstall","","/root",true,null)).show();
    }
    boolean send(String prompt,String engine,String model,String thinkingLevel,JSONArray attachments){
        String p=project();
        if(p.isEmpty()){message("Open a project before starting chat.");return false;}
        if(prompt.trim().isEmpty()&&attachments.length()==0)return false;
        if(!java.util.Arrays.asList("omp","opencode","codex","claude","gemini").contains(engine)){message("Choose a supported CLI first.");return false;}
        if(chatTerminalActive()||chatHandoffActive()){message("Switch to Native chat to finish the CLI handoff before sending.");return false;}
        if(busy()||!chatHistoryReady(engine)){message("Wait for this CLI's conversation to sync before sending. Retry the sync if it failed.");return false;}
        try{
            JSONObject request=new JSONObject().put("engine",engine).put("project",p).put("model",model).put("thinkingLevel",thinkingLevel).put("message",prompt).put("attachments",attachments).put("permissions",permissionMode(prefs,p));
            boolean accepted=execute("chat","",p,request.toString());
            if(accepted){prefs.edit().putString("prompt:"+p,"").apply();ChatNotifications.requestPermission(this);}
            return accepted;
        }catch(JSONException error){message(error.toString());return false;}
    }
    /** "ask" sends each tool approval to Chat; "all" grants every request without asking. Per project. */
    static String permissionMode(SharedPreferences prefs,String project){return "all".equals(prefs.getString("permissions:"+project,""))?"all":"ask";}
    void respondApproval(String engine,String turn,String requestId,String decision){
        String p=project();
        new Thread(()->{
            if(!NativeAgentSession.respond(p,engine,turn,requestId,decision))runOnUiThread(()->message("This approval is no longer pending."));
        },"workbench-approval").start();
    }
    /** Notification direct reply: send()'s gates without UI. Main thread. Returns null once launched, else a short reason. Leaves the prompt draft alone. */
    static String sendReply(Context context,String p,String engine,String model,String thinkingLevel,String prompt){
        SharedPreferences prefs=context.getSharedPreferences(RuntimeService.PREFS,0);
        if(p==null||p.isEmpty()||prompt==null||prompt.trim().isEmpty())return "Empty reply";
        if(!java.util.Arrays.asList("omp","opencode","codex","claude","gemini").contains(engine))return "Unsupported CLI";
        if(!new AppRuntime(context).ready())return "Runtime not installed";
        if(TerminalPane.hasChatSession(p)||!prefs.getString("chatHandoff:"+p,"").isEmpty())return "CLI terminal active";
        String pending=prefs.getString("pending","");
        if(!pending.isEmpty()){
            try{if(!settleChat(prefs,pending,new JobJournal(context).info(pending)))return "Workbench is busy";}
            catch(Exception error){return "Workbench is busy";}
        }
        if(!prefs.getBoolean(chatKey("chatSynced",engine,p),false))return "Chat not synced";
        try{
            JSONObject request=new JSONObject().put("engine",engine).put("project",p).put("model",model).put("thinkingLevel",thinkingLevel).put("message",prompt).put("attachments",new JSONArray()).put("permissions",permissionMode(prefs,p));
            return startJob(context,prefs,"chat","",p,false,request.toString());
        }catch(JSONException error){return error.toString();}
    }
    boolean execute(String kind,String command,String directory,String input){
        if(!new AppRuntime(this).ready()){message("Install the Workbench runtime first.");return false;}
        return launchJob(kind,command,directory,false,input);
    }
    private boolean launchJob(String kind,String command,String directory,boolean install,String input){
        String failure=startJob(this,prefs,kind,command,directory,install,input);
        if(failure!=null)message(failure);
        return failure==null;
    }
    /** Persists and starts one job in its lane (main queue or Run). Main thread. Returns null once started, else the reason it was not. */
    private static String startJob(Context context,SharedPreferences prefs,String kind,String command,String directory,boolean install,String input){
        String lane=lane(kind);
        if(!prefs.getString(lane,"").isEmpty())return kind.equals("run")?"A Run command is still awaiting its result.":"A command is still awaiting its result. Workbench will not guess whether it has stopped.";
        String id=UUID.randomUUID().toString();
        try{
            JSONObject job=new JSONObject().put("kind",kind).put("project",directory).put("finished",false);
            String history=null;
            if(kind.equals("chat")){
                JSONObject request=new JSONObject(input);
                job.put("engine",request.getString("engine")).put("model",request.optString("model")).put("thinkingLevel",request.optString("thinkingLevel"));
                history=ChatStore.begin(prefs,directory,id,request.getString("message"),request.getString("engine"),request.optString("model"),request.optJSONArray("attachments"));
            }
            if(kind.equals("chatSync")||kind.equals("chatSessions")){
                JSONObject request=new JSONObject(input);
                String operation=request.optString("op","sync"),engine=request.getString("engine");
                job.put("engine",engine).put("syncOp",operation).put("syncMode",request.optString("mode","native"));
                if(operation.equals("resume"))job.put("sessionId",request.getString("sessionId"));
                if(operation.equals("new")||operation.equals("resume"))ChatArchive.save(context,prefs,directory,engine);
                if(request.optString("mode").equals("terminal"))job.put("terminalConfig",request);
            }
            if(kind.equals("tools"))job.put("toolsOperation",new JSONObject(input).optString("op"));
            if(kind.equals("workspace:save")||kind.equals("browser")){
                JSONObject request=new JSONObject(input);
                if(kind.equals("workspace:save")||request.optString("op").equals("runtime-save"))
                    job.put("editorPath",request.getString("path")).put("editorScope",kind.equals("browser")?"runtime":directory);
            }
            SharedPreferences.Editor edit=prefs.edit().putString(lane,id).putString("job."+id,job.toString());
            if(!kind.equals("run"))edit.remove("lastError");
            if(history!=null)edit.putString(ChatStore.key(directory),history);
            if(!edit.commit())throw new IOException("Could not persist the command before starting it.");
            new JobJournal(context).create(id,job);
            AppLog.job("job_start",kind,id,Integer.MIN_VALUE);
            context.startForegroundService(new Intent(context,RuntimeService.class).setAction(install?"install":"command").putExtra("lane",kind.equals("run")?"run":"main").putExtra("id",id).putExtra("command",command).putExtra("directory",directory).putExtra("input",input));
            return null;
        }catch(Exception error){
            AppLog.event("job_start_failed");
            try{new JobJournal(context).interrupted(id,"The command could not be started. It was not replayed. "+error.getMessage());}catch(Exception saveFailure){AppLog.event("job_start_recovery_failed");}
            SharedPreferences.Editor edit=prefs.edit().remove(lane);
            if(kind.equals("run"))edit.putString("run:"+directory,"Could not start: "+error.getMessage());else edit.putString("lastError",error.toString());
            if(kind.equals("chat"))try{ChatStore.interrupted(prefs,directory,id,edit);}catch(JSONException ignored){}
            edit.commit();return error.toString();
        }
    }
    private void acknowledgeEditorSave(JSONObject result,String scope,SharedPreferences.Editor edit)throws JSONException{
        if(!result.optBoolean("saved"))return;
        String suffix=result.getString("path")+":"+scope;
        String draftKey="editorDraft:"+suffix,revisionKey="editorRevision:"+suffix;
        if(prefs.contains(draftKey)&&prefs.getString(revisionKey,"").equals(result.getString("previousRevision")))
            edit.putString(revisionKey,result.getString("revision"));
    }
    void consumeResult(){consumeRun();consumeMain();}
    /** Run lane: live partial output while running, then final output. Never touches lastError or the main queue. */
    private void consumeRun(){
        String id=prefs.getString("runPending","");if(id.isEmpty())return;
        String p="";
        try{
            JSONObject job=new JobJournal(this).read(id);
            p=job.getString("project");
            String err=job.optString("stderr"),output=job.optString("stdout")+(err.isEmpty()?"":"\n"+err);
            boolean truncated=job.optBoolean("truncated");
            if(!job.optBoolean("finished")){
                prefs.edit().putString("run:"+p,output+"\n[Running; exit status pending]"+(truncated?"\n[Output exceeded the capture limit]":"")).apply();
                return;
            }
            int code=job.optInt("exit",-1);
            boolean interrupted="interrupted".equals(job.optString("state"));
            AppLog.job(code==0&&job.optInt("error")==Activity.RESULT_OK&&!truncated?"job_complete":"job_failed","run",id,code);
            SharedPreferences.Editor edit=prefs.edit().remove("runPending").putString("run:"+p,output+(interrupted?"\n[Interrupted; exit status unknown; not replayed]":"\n[exit "+code+"]")+(truncated?"\n[Output exceeded the capture limit; result not applied]":""));
            LocalDev.finishRun(prefs,edit,p,interrupted?null:Integer.valueOf(code));
            if(!edit.commit())throw new IOException("Could not persist the completed Run result.");
        }catch(Exception e){
            SharedPreferences.Editor edit=prefs.edit().remove("runPending");
            if(p.isEmpty())edit.putString("lastError","Could not read the Run result. "+e);else edit.putString("run:"+p,"Could not read the Run result. "+e);
            edit.apply();
        }
    }
    /** Settles a successful native chat turn that needs no follow-up sync or handoff, so it works without the activity. Returns whether `pending` was cleared. */
    private static boolean settleChat(SharedPreferences prefs,String id,JSONObject job)throws IOException{
        String p=job.optString("project"),engine=job.optString("engine");
        if(!"chat".equals(job.optString("kind"))||!job.optBoolean("finished")||"interrupted".equals(job.optString("state"))||job.optInt("exit",-1)!=0
            ||job.optInt("error")!=Activity.RESULT_OK||job.optBoolean("truncated")||!prefs.getString("chatHandoff:"+p,"").isEmpty()||!NativeAgentSession.hasSession(p,engine))return false;
        AppLog.job("job_complete","chat",id,0);
        if(!prefs.edit().remove("pending").remove("lastError").commit())throw new IOException("Could not persist the completed command result.");
        return true;
    }
    private boolean chatErrorVisible(String p, String id, String engine) throws JSONException {
        if (!p.equals(project()) || !"Chat".equals(prefs.getString("tab", "Chat")) || !engine.equals(stored("engine"))) return false;
        JSONArray history = new JSONArray(prefs.getString(ChatStore.key(p), "[]"));
        JSONObject reply = history.optJSONObject(history.length() - 1);
        return reply != null && (id + ":assistant").equals(reply.optString("id")) && !reply.optString("error").isEmpty();
    }

    private void consumeMain(){
        String id=prefs.getString("pending","");if(id.isEmpty())return;
        String resultDetails="";
        try{
            JobJournal journal=new JobJournal(this);
            JSONObject job=journal.info(id);
            if(!job.optBoolean("finished"))return;
            if(settleChat(prefs,id,job)){flushEditorDraft();continueChatHandoffs();return;}
            job=journal.read(id);
            String kind=job.getString("kind"),p=job.getString("project"),out=job.optString("stdout"),err=job.optString("stderr");
            int code=job.optInt("exit",-1);
            boolean truncated=job.optBoolean("truncated");
            boolean ok=code==0&&job.optInt("error")==Activity.RESULT_OK&&!truncated;
            if(ok)flushEditorDraft();
            AppLog.job(ok?"job_complete":"job_failed",kind,id,code);
            boolean interrupted="interrupted".equals(job.optString("state"));
            String value=out+(err.isEmpty()?"":"\n"+err)+(interrupted?"\n[Interrupted; exit status unknown; not replayed]":"\n[exit "+code+"]")+(truncated?"\n[Output exceeded the capture limit; result not applied]":"");
            resultDetails=value;
            SharedPreferences.Editor edit=prefs.edit().remove("pending");
            if(kind.equals("tools")&&job.optString("toolsOperation").equals("install-consented"))edit.putBoolean("engineInventoryDirty",true);
            if(interrupted)edit.putString("lastError",value);
            else if(kind.equals("chatSync")){
                String engine=job.getString("engine");
                String operation=job.optString("syncOp","sync");
                boolean changing=operation.equals("new")||operation.equals("resume");
                try{
                    if(truncated)throw new IOException("The CLI conversation exceeded the 1 MiB capture limit; saved history was kept.");
                    JSONObject result=new JSONObject(out);
                    if(!ok||!result.optBoolean("ok"))throw new IOException(result.optString("error").isEmpty()?(err.isEmpty()?"The CLI conversation could not be synced (exit "+code+").":err):result.optString("error"));
                    if(!engine.equals(result.optString("engine"))||!p.equals(result.optString("project")))throw new IOException("The CLI returned a different conversation; saved history was kept.");
                    if(operation.equals("new")&&result.getJSONArray("messages").length()!=0)throw new IOException("The CLI did not return an empty new conversation; saved history was kept.");
                    if(operation.equals("new")&&result.optString("sessionId").equals(prefs.getString("chatSession:"+engine+":"+p,"")))throw new IOException("The CLI did not create a different conversation identity; saved history was kept.");
                    if(operation.equals("resume")&&!job.getString("sessionId").equals(result.optString("sessionId")))throw new IOException("The CLI returned a different conversation; saved history was kept.");
                    ChatStore.importHistory(this,prefs,p,engine,result,changing,edit);
                    edit.putBoolean(chatKey("chatSynced",engine,p),true).remove(chatKey("chatSyncError",engine,p)).remove("lastError");
                    if(changing)edit.remove("chatTerminalView:"+p).remove(chatKey("chatSessions",engine,p));
                    if("terminal".equals(job.optString("syncMode")))edit.putString("chatTerminalConfig:"+p,job.getJSONObject("terminalConfig").toString()).putString("chatTerminalView:"+p,engine);
                }catch(Exception failure){
                    String detail=failure.getMessage()==null?failure.toString():failure.getMessage();
                    if(!changing)edit.putBoolean(chatKey("chatSynced",engine,p),false);
                    edit.putString(chatKey("chatSyncError",engine,p),detail).putString("lastError",detail);
                    if(!changing)edit.remove("chatTerminalView:"+p);
                }
                edit.remove("chatHandoff:"+p);
            }
            else if(kind.equals("chatSessions")){
                String engine=job.getString("engine");
                try{
                    if(!ok)throw new IOException(truncated?"The conversation list exceeded the capture limit.":"Could not list this CLI's conversations. "+err);
                    JSONObject result=new JSONObject(out);
                    if(!result.optBoolean("ok")||!engine.equals(result.optString("engine"))||!p.equals(result.optString("project"))||result.optJSONArray("sessions")==null)
                        throw new IOException(result.optString("error","The CLI returned an invalid conversation list."));
                    edit.putString(chatKey("chatSessions",engine,p),result.put("refreshedAt",System.currentTimeMillis()).toString()).remove(chatKey("chatSessionsError",engine,p)).remove("lastError");
                }catch(Exception failure){
                    edit.putString(chatKey("chatSessionsError",engine,p),failure.getMessage()==null?failure.toString():failure.getMessage());
                }
            }
            else if(kind.equals("engines")){
                JSONObject result;
                try{result=truncated?new JSONObject():new JSONObject(out);}
                catch(JSONException malformed){result=new JSONObject();}
                if(ok&&result.optBoolean("ok")&&result.optJSONArray("engines")!=null){
                    result.put("refreshedAt",System.currentTimeMillis());
                    edit.putString("engineInventory",result.toString()).putBoolean("engineInventoryDirty",false).remove("engineInventoryError").remove("lastError");
                }else{
                    String error=result.optString("error","Could not detect installed CLIs. Refresh to retry; the previous inventory was kept.");
                    edit.putString("engineInventoryError",error).putString("lastError",error);
                }
            }
            else if(kind.equals("chat") && (ok || chatErrorVisible(p, id, job.optString("engine")))){
                // Keep the command banner as a fallback only if the reply couldn't display its error.
                edit.remove("lastError");
            }
            else if(!ok)edit.putString("lastError",value);
            else if(kind.equals("tools")||kind.equals("ssh")||kind.equals("browser")||kind.equals("packages")||kind.equals("storage")){
                JSONObject result=new JSONObject(out);
                // Packages and Storage keep one result per operation (installed list, search, scan).
                edit.putString(kind.equals("packages")||kind.equals("storage")?kind+":"+result.optString("op"):kind,result.toString()).remove("lastError");
                if(kind.equals("browser"))acknowledgeEditorSave(result,"runtime",edit);
            }
            else if(kind.startsWith("workspace:")){
                String op=kind.substring(10);
                if(op.equals("projects")){
                    JSONArray found=new JSONArray(out),valid=new JSONArray();
                    for(int n=0;n<found.length();n++)if(wellFormedProjectPath(found.optString(n)))valid.put(found.getString(n));
                    edit.putString("projects",valid.toString());
                }
                else if(op.equals("open")||op.equals("create")||op.equals("init")||op.equals("github-clone")){
                    JSONObject selected=new JSONObject(out);String path=selected.getString("path"),state=selected.getString("state");
                    if(!wellFormedProjectPath(path))throw new IOException("The runtime returned an invalid project path; it was not saved.");
                    if(state.equals("repository")){
                        java.util.Set<String> hidden=new java.util.HashSet<>(prefs.getStringSet("hiddenProjects",java.util.Collections.emptySet()));hidden.remove(path);edit.putStringSet("hiddenProjects",hidden);
                        edit.putString("project",path).putString("folder:"+path,"");
                        JSONArray recent=new JSONArray(prefs.getString("recent","[]")),next=new JSONArray().put(path);
                        for(int n=0;n<recent.length()&&next.length()<12;n++){String previous=recent.getString(n);if(wellFormedProjectPath(previous)&&!previous.equals(path))next.put(previous);}
                        edit.putString("recent",next.toString());
                    }else if(state.equals("missing"))new AlertDialog.Builder(this).setTitle("Create local Git project?").setMessage(path+"\n\nThis folder does not exist. Create it and initialize Git without a remote?").setNegativeButton("Cancel",null).setPositiveButton("Create",(d,w)->createProject(path)).show();
                    else new AlertDialog.Builder(this).setTitle("Initialize this folder as a local Git project?").setMessage(path+"\n\nExisting files stay in place. No remote repository is created. You can also cancel and keep browsing runtime files.").setNegativeButton("Cancel",null).setPositiveButton("Initialize",(d,w)->{try{workspace("init",new JSONObject().put("path",path));}catch(JSONException error){message(error.toString());}}).show();
                }else{
                    JSONObject result=new JSONObject("{}");
                    if(!op.equals("files"))result=new JSONObject(out);
                    edit.putString("workspace:"+op+":"+p,out);
                    if(op.equals("github-repos"))edit.putString("workspace:github-repos:",out);
                    if(op.equals("file")||op.equals("save")||op.equals("newfile"))edit.putString("workspace:file:"+p,out);
                    if(op.equals("save"))acknowledgeEditorSave(result,p,edit);
                    if(op.equals("changes")||op.equals("stage")||op.equals("unstage"))edit.putString("workspace:changes:"+p,out);
                    if(result.has("changes"))edit.putString("workspace:changes:"+p,result.getJSONObject("changes").toString());
                    if(result.has("output"))edit.putString("notice",result.getString("output"));
                    if(op.equals("delete"))forgetProject(result.getString("deleted"),false,edit);
                    if(op.equals("undo-turn"))ChatStore.undone(prefs,p,result,edit);
                }
                edit.remove("lastError");
            }else edit.putString(kind+":"+p,value);
            if(!edit.commit())throw new IOException("Could not persist the completed command result.");
            if(!prefs.getString("chatHandoff:"+p,"").isEmpty())continueChatHandoff(p);
            else if(kind.equals("chat")&&ok&&!interrupted&&!NativeAgentSession.hasSession(p,job.optString("engine")))launchChatSync(p,job.getString("engine"),new JSONObject());
            continueChatHandoffs();
        }catch(Exception e){prefs.edit().remove("pending").putString("lastError",(resultDetails.isEmpty()?"":resultDetails+"\n")+e.toString()).apply();}
    }
}
