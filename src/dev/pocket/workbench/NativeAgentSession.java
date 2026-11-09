package dev.pocket.workbench;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** One private JSONL worker per project/tool. Requests are never retained or replayed. */
final class NativeAgentSession {
    private static final Map<String,Worker> WORKERS=new HashMap<>();
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static String key(String project,String engine){return engine+'\u0000'+project;}
    static final class SessionInfo {
        final String key,project,engine;
        final boolean busy,closing;
        final int workerPid,nativePid;
        SessionInfo(String key,Worker worker){
            this.key=key;project=worker.project;engine=worker.engine;busy=worker.busy;closing=worker.closing;
            workerPid=worker.workerPid;nativePid=worker.nativePid;
        }
    }
    static List<SessionInfo> activeSessions(){
        ArrayList<SessionInfo> sessions=new ArrayList<>();
        synchronized(WORKERS){for(Map.Entry<String,Worker> entry:WORKERS.entrySet())if(entry.getValue().process.isAlive())sessions.add(new SessionInfo(entry.getKey(),entry.getValue()));}
        sessions.sort((left,right)->left.key.compareTo(right.key));
        return sessions;
    }
    private static void changed(Context context){
        context.getSharedPreferences(RuntimeService.PREFS,0).edit().putLong("terminalRevision",System.nanoTime()).apply();
    }

    static boolean hasSession(String project,String engine){
        synchronized(WORKERS){Worker worker=WORKERS.get(key(project,engine));return worker!=null&&!worker.closing&&worker.process.isAlive();}
    }
    static int residentCount(){
        synchronized(WORKERS){int count=0;for(Worker worker:WORKERS.values())if(worker.process.isAlive())count++;return count;}
    }
    static int submit(Context context,String project,String engine,String input,ChatStore store,JobJournal.Writer stdout,JobJournal.Writer stderr)throws IOException {
        Context app=context.getApplicationContext();
        String identity;
        try{
            JSONObject request=new JSONObject(input);
            identity=request.getString("id");
            if(identity.isEmpty()||identity.length()>128||!engine.equals(request.getString("engine"))||!project.equals(request.getString("project")))throw new IOException("Chat request does not match its resident worker.");
        }catch(JSONException invalid){throw new IOException("Invalid resident Chat request.",invalid);}
        Worker worker;
        String key=key(project,engine);
        while(true){
            synchronized(WORKERS){
                worker=WORKERS.get(key);
                if(worker!=null&&worker.closing)throw new IOException("The resident native session is closing. Wait for it to be reaped before sending again.");
                if(worker==null){worker=new Worker(app,project,engine);WORKERS.put(key,worker);break;}
                if(worker.process.isAlive())break;
                WORKERS.remove(key);
            }
            worker.shutdown();
        }
        RuntimeService.residentChanged(app);
        changed(app);
        try{return worker.submit(identity,input,store,stdout,stderr);}
        catch(IOException failure){
            synchronized(WORKERS){if(WORKERS.get(key)==worker)WORKERS.remove(key);}
            worker.shutdown();
            RuntimeService.residentChanged(app);
            changed(app);
            throw failure;
        }
    }
    static void close(String project,String engine,Runnable onReaped){
        Worker worker;
        synchronized(WORKERS){worker=WORKERS.get(key(project,engine));if(worker!=null)worker.closing=true;}
        if(worker==null){if(onReaped!=null)MAIN.post(onReaped);return;}
        changed(worker.context);
        Worker selected=worker;
        new Thread(()->{
            selected.shutdown();
            synchronized(WORKERS){if(WORKERS.get(key(project,engine))==selected)WORKERS.remove(key(project,engine));}
            RuntimeService.residentChanged(selected.context);
            changed(selected.context);
            if(onReaped!=null)MAIN.post(onReaped);
        },"workbench-agent-close").start();
    }
    /** Sends the user's decision for a pending approval in the running turn. False when that turn is not running. */
    static boolean respond(String project,String engine,String turnId,String requestId,String decision){
        if(!java.util.Arrays.asList("allow","always","deny").contains(decision))return false;
        Worker worker;
        synchronized(WORKERS){worker=WORKERS.get(key(project,engine));}
        if(worker==null||worker.closing||!worker.busy||!worker.process.isAlive())return false;
        try{
            worker.write(new JSONObject().put("op","approval").put("turnId",turnId).put("requestId",requestId).put("decision",decision).toString());
            return true;
        }catch(IOException|JSONException failure){return false;}
    }
    /**
     * Asks an idle resident chat worker for this CLI to report its model catalog from the process
     * it already has open, avoiding a fresh CLI startup. Null when no such worker can answer.
     */
    static JSONObject catalog(String engine){
        Worker idle=null;
        synchronized(WORKERS){
            for(Worker worker:WORKERS.values())
                if(worker.engine.equals(engine)&&!worker.closing&&!worker.busy&&worker.process.isAlive()){idle=worker;break;}
        }
        if(idle==null)return null;
        try{return idle.catalog();}catch(IOException|JSONException failure){return null;}
    }

    private static final class Worker {
        final Context context;
        final String project,engine;
        final Process process;
        final OutputStream input;
        final Reader output;
        final Thread errors;
        final Object capture=new Object(),writes=new Object();
        JobJournal.Writer activeOut,activeErr;
        IOException streamFailure;
        int turnBytes;
        volatile boolean closing,busy;
        volatile int workerPid=-1,nativePid=-1;
        Worker(Context context,String project,String engine)throws IOException {
            this.project=project;this.engine=engine;
            this.context=context;
            AppRuntime runtime=new AppRuntime(context);
            process=runtime.shell(project,"exec python3 /root/.local/share/workbench/chat.py --worker --engine "+MainActivity.quote(engine)+" --project "+MainActivity.quote(project)).start();
            input=process.getOutputStream();
            InputStream captured=new FilterInputStream(process.getInputStream()){
                @Override public int read(byte[] bytes,int offset,int count)throws IOException {
                    int read=super.read(bytes,offset,count);
                    if(read>0)synchronized(capture){
                        if(activeOut!=null){activeOut.append(bytes,offset,read);turnBytes+=read;if(turnBytes>ChatStream.MAX_TURN_CHARS)throw new IOException("Chat stream exceeded the turn limit.");}
                    }
                    return read;
                }
            };
            output=new BufferedReader(new InputStreamReader(captured,StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)),8192);
            errors=new Thread(()->{
                try(InputStream source=process.getErrorStream()){
                    byte[] buffer=new byte[8192];int count;
                    while((count=source.read(buffer))!=-1)synchronized(capture){if(activeErr!=null)activeErr.append(buffer,0,count);}
                }catch(IOException failure){synchronized(capture){if(!closing)streamFailure=new IOException("Could not capture native Chat stderr.",failure);}}
                finally{
                    try{process.waitFor();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                    synchronized(WORKERS){if(WORKERS.get(key(project,engine))==this)WORKERS.remove(key(project,engine));}
                    RuntimeService.residentChanged(context);
                    changed(context);
                }
            },"workbench-agent-stderr");
            errors.start();
        }
        synchronized int submit(String identity,String request,ChatStore store,JobJournal.Writer stdout,JobJournal.Writer stderr)throws IOException {
            if(closing||!process.isAlive())throw new IOException("The resident native agent stopped. Send again to reopen the same conversation; this turn was not replayed.");
            synchronized(capture){activeOut=stdout;activeErr=stderr;turnBytes=0;}
            busy=true;changed(context);
            try{
                write(request);
                while(true){
                    String line=readLine();
                    if(line==null)throw new IOException("The resident native agent stopped before reporting this turn's result. Partial output is preserved; this turn was not replayed.");
                    JSONObject event;
                    try{event=new JSONObject(line);}catch(JSONException invalid){throw new IOException("The resident native agent emitted an invalid event.",invalid);}
                    if(!identity.equals(event.optString("turnId")))throw new IOException("The resident native agent returned an unrelated turn event.");
                    if("worker_info".equals(event.optString("type"))){
                        workerPid=event.optInt("workerPid",-1);nativePid=event.optInt("nativePid",-1);changed(context);
                    }
                    if("turn_end".equals(event.optString("type"))){
                        int exit;
                        try{Object value=event.get("exit");if(!(value instanceof Integer))throw new JSONException("Invalid exit");exit=(Integer)value;}catch(JSONException invalid){throw new IOException("The resident native agent omitted its turn exit status.",invalid);}
                        synchronized(capture){if(streamFailure!=null)throw streamFailure;}
                        if(exit!=0)nativePid=-1;
                        return exit;
                    }
                    store.accept(event);
                }
            }finally{synchronized(capture){activeOut=null;activeErr=null;}busy=false;changed(context);}
        }
        /** Serialized with submit(): never interleaves with a chat turn's event stream. */
        synchronized JSONObject catalog()throws IOException,JSONException {
            if(closing||busy||!process.isAlive())return null;
            String identity="catalog-"+java.util.UUID.randomUUID();
            write(new JSONObject().put("id",identity).put("op","catalog").toString());
            JSONObject catalog=null;
            while(true){
                String line=readLine();
                if(line==null)throw new IOException("The resident native agent stopped.");
                JSONObject event=new JSONObject(line);
                if(!identity.equals(event.optString("turnId")))throw new IOException("The resident native agent returned an unrelated event.");
                if("catalog".equals(event.optString("type")))catalog=event.optJSONObject("catalog");
                if("turn_end".equals(event.optString("type")))return event.optInt("exit",1)==0?catalog:null;
            }
        }
        /** One framed line on the worker's stdin; turns and approval replies never interleave bytes. */
        void write(String line)throws IOException {
            synchronized(writes){input.write(line.getBytes(StandardCharsets.UTF_8));input.write('\n');input.flush();}
        }
        private String readLine()throws IOException {
            StringBuilder line=new StringBuilder();int value;
            while((value=output.read())!=-1){
                if(value=='\n')break;
                if(line.length()>=ChatStream.MAX_LINE_CHARS)throw new IOException("Chat event exceeded the line limit.");
                line.append((char)value);
            }
            if(value==-1&&line.length()==0)return null;
            if(line.length()>0&&line.charAt(line.length()-1)=='\r')line.setLength(line.length()-1);
            return line.toString();
        }
        void shutdown(){
            closing=true;
            try{input.close();}catch(IOException ignored){}
            if(busy&&workerPid>0&&process.isAlive())android.os.Process.sendSignal(workerPid,15);
            boolean interrupted=false;
            try{
                // EOF lets the Python owner close/reap its own native process groups first.
                if(!process.waitFor(20,TimeUnit.SECONDS)){
                    if(workerPid>0)android.os.Process.sendSignal(workerPid,15);
                    if(!process.waitFor(15,TimeUnit.SECONDS)){
                        process.destroy();
                        if(!process.waitFor(5,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor();}
                    }
                }
                errors.join();
            }catch(InterruptedException failure){
                interrupted=true;process.destroyForcibly();
                while(true){try{process.waitFor();errors.join();break;}catch(InterruptedException again){interrupted=true;}}
            }
            finally{
                try{output.close();}catch(IOException ignored){}
                if(interrupted)Thread.currentThread().interrupt();
            }
        }
    }
    private NativeAgentSession(){}
}
