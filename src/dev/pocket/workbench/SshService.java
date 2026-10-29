package dev.pocket.workbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Explicit, non-sticky owner of the SSH listener and its PRoot process tree. */
public final class SshService extends Service {
    private static volatile SshService owner;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private RuntimePower power;
    private volatile Process process;
    private volatile boolean stopRequested, launched;
    private volatile int prootPid;
    private volatile String prootStart="";
    private final Runnable heartbeat=new Runnable(){public void run(){
        Process child=process;
        if(child!=null&&!stopRequested){
            try{OutputStream pipe=child.getOutputStream();pipe.write("ping\n".getBytes(StandardCharsets.US_ASCII));pipe.flush();}
            catch(Exception failure){requestStop();}
        }
        if(!stopRequested)main.postDelayed(this,2000);
    }};

    public static void start(Context context){context.startForegroundService(new Intent(context,SshService.class).setAction("start"));}
    public static void stop(Context context){
        SshService live=owner;
        if(live!=null){live.requestStop();return;}
        context.startForegroundService(new Intent(context,SshService.class).setAction("stop"));
    }
    public static JSONObject state(Context context){
        try{
            SharedPreferences stored=context.getSharedPreferences(RuntimeService.PREFS,0);
            JSONObject value=new JSONObject(stored.getString("sshServer","{}"));
            if(owner==null&&!"stopped".equals(value.optString("state","stopped"))&&!"error".equals(value.optString("state"))){
                JSONObject observed=new JSONObject(stored.getString("ssh","{}"));
                JSONObject server=observed.optJSONObject("server");
                if(server!=null&&!server.optBoolean("running")&&observed.optLong("observedAt")>value.optLong("recordedAt"))
                    value.put("state","stopped").put("listening",false).put("detail","Guest process shutdown confirmed.");
                else value.put("state","unconfirmed").put("listening",false)
                    .put("detail","No live Android owner. Refresh to confirm watchdog shutdown; the server is never restarted automatically.");
            }
            return value;
        }catch(Exception ignored){return new JSONObject();}
    }
    @Override public void onCreate(){
        super.onCreate();owner=this;prefs=getSharedPreferences(RuntimeService.PREFS,0);
        AppLog.init(this);AppLog.event("ssh_service_create");
        power=new RuntimePower(this,"ssh");
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("ssh","SSH server",NotificationManager.IMPORTANCE_LOW));
        notification("Preparing explicit SSH action");
    }
    private void notification(String detail){
        PendingIntent open=PendingIntent.getActivity(this,30,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop=PendingIntent.getService(this,31,new Intent(this,SshService.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification note=new Notification.Builder(this,"ssh").setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Workbench SSH server").setContentText(detail).setOngoing(true).setContentIntent(open)
            .addAction(new Notification.Action.Builder(null,"Stop server",stop).build()).build();
        if(Build.VERSION.SDK_INT>=34)startForeground(3,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);else startForeground(3,note);
    }
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent==null){requestStop();if(!launched){power.acquire();launched=true;worker.execute(this::cleanOrphan);}return START_NOT_STICKY;}
        if("stop".equals(intent.getAction())){
            requestStop();
            if(!launched){power.acquire();launched=true;worker.execute(this::cleanOrphan);}
            return START_NOT_STICKY;
        }
        if(!"start".equals(intent.getAction())){
            if(!launched)finishService();
            return START_NOT_STICKY;
        }
        if(launched)return START_NOT_STICKY;
        power.acquire();
        launched=true;writeState("starting","Checking keys and opening the selected listener",null);
        worker.execute(this::serve);
        return START_NOT_STICKY;
    }
    private void writeState(String state,String detail,JSONObject extra){
        try{JSONObject value=extra==null?new JSONObject():new JSONObject(extra.toString());
            value.remove("prootPid");value.remove("prootStart");
            value.put("state",state).put("detail",detail).put("recordedAt",System.currentTimeMillis());
            prefs.edit().putString("sshServer",value.toString()).commit();
            // State names are fixed lifecycle metadata; never record the detail,
            // listener result, command, host keys or authentication diagnostics.
            AppLog.event("ssh_server_"+state);
        }catch(Exception ignored){}
    }
    private void serve(){
        ByteArrayOutputStream errors=new ByteArrayOutputStream();
        Thread reader=null;
        try{
            AppRuntime runtime=new AppRuntime(this);
            if(!runtime.ready())throw new IllegalStateException("Install the Workbench runtime first.");
            runtime.prepare();
            if(stopRequested)return;
            Process child=runtime.shell("/root","exec python3 /root/.local/share/workbench/ssh.py serve").start();
            process=child;
            reader=new Thread(()->capture(child.getErrorStream(),errors),"ssh-stderr");reader.start();
            if(stopRequested)closeControl();else main.post(heartbeat);
            try(BufferedReader input=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))){
                String line;
                boolean confirmed=false;
                while((line=input.readLine())!=null){
                    JSONObject result=new JSONObject(line);
                    prootStart=result.getString("prootStart");prootPid=result.getInt("prootPid");
                    if(stopRequested){signalProot();continue;}
                    // The first message identifies the owner before setup; only
                    // the subsequent pinned listener proof can announce readiness.
                    if(!result.has("listening"))continue;
                    if(confirmed||!result.optBoolean("running")||!result.optBoolean("listening"))
                        throw new IllegalStateException("SSH did not confirm its owned listener and host key.");
                    confirmed=true;
                    String address=result.optBoolean("lan")?"LAN · 0.0.0.0":"This phone only · 127.0.0.1";
                    writeState("running",address+":"+result.getInt("port"),result);
                    main.post(()->{if(!stopRequested)notification(address+":"+result.optInt("port"));});
                }
            }
            int exit=child.waitFor();reader.join();
            if(!stopRequested)throw new IllegalStateException(errors.size()>0?errors.toString(StandardCharsets.UTF_8.name()).trim():"SSH listener stopped (exit "+exit+"). It will not restart automatically.");
        }catch(Exception failure){
            if(!stopRequested)writeState("error",failure.getMessage()==null?"SSH server failed.":failure.getMessage(),null);
        }finally{
            main.removeCallbacks(heartbeat);closeControl();signalProot();
            Process child=process;
            boolean ended=child==null;
            if(child!=null)try{ended=child.waitFor(15,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            boolean stopped=ended&&!prootLive();
            process=null;
            if(stopRequested)writeState(stopped?"stopped":"error",
                stopped?"Server off. No managed listener.":"Could not confirm SSH shutdown. Refresh and use Stop again.",null);
            main.post(this::finishService);
        }
    }
    private void cleanOrphan(){
        try{
            AppRuntime runtime=new AppRuntime(this);runtime.prepare();
            Process child=runtime.shell("/root","exec python3 /root/.local/share/workbench/ssh.py").start();
            ByteArrayOutputStream errors=new ByteArrayOutputStream();
            Thread reader=new Thread(()->capture(child.getErrorStream(),errors),"ssh-stop-stderr");reader.start();
            try(OutputStream input=child.getOutputStream()){input.write("{\"op\":\"stop-server\"}".getBytes(StandardCharsets.UTF_8));}
            try(InputStream output=child.getInputStream()){byte[] buffer=new byte[1024];while(output.read(buffer)!=-1){}}
            int exit=child.waitFor();reader.join();
            if(exit!=0)throw new IllegalStateException(errors.toString(StandardCharsets.UTF_8.name()));
            writeState("stopped","Server off. No managed listener.",null);
        }catch(Exception failure){writeState("error","Could not confirm shutdown: "+failure.getMessage(),null);}
        finally{main.post(this::finishService);}
    }
    private void capture(InputStream stream,ByteArrayOutputStream output){
        try(InputStream input=stream){byte[] bytes=new byte[1024];int count;
            while((count=input.read(bytes))!=-1){int keep=Math.min(count,Math.max(0,8192-output.size()));output.write(bytes,0,keep);}
        }catch(Exception ignored){}
    }
    private void requestStop(){
        stopRequested=true;main.removeCallbacks(heartbeat);
        if(prefs!=null)writeState("stopping","Stopping listener and all SSH sessions",null);
        closeControl();signalProot();
    }
    private void closeControl(){Process child=process;if(child!=null)try{child.getOutputStream().close();}catch(Exception ignored){}}
    private boolean prootLive(){
        int pid=prootPid;String expected=prootStart;
        if(pid<=0||expected.isEmpty())return false;
        try{
            String raw=new String(Files.readAllBytes(new File("/proc/"+pid+"/stat").toPath()),StandardCharsets.UTF_8);
            String[] fields=raw.substring(raw.lastIndexOf(')')+2).split(" +");
            return fields.length>19&&expected.equals(fields[19])&&!"Z".equals(fields[0])&&!"X".equals(fields[0]);
        }catch(Exception ignored){return false;}
    }
    private void signalProot(){
        if(!prootLive())return;
        try{
            // Check executable identity too; a listener PID is never a stop target.
            byte[] raw=Files.readAllBytes(new File("/proc/"+prootPid+"/cmdline").toPath());
            int end=0;while(end<raw.length&&raw[end]!=0)end++;
            String name=new File(new String(raw,0,end,StandardCharsets.UTF_8)).getName();
            if(("libproot.so".equals(name)||"proot".equals(name))&&prootLive())Os.kill(prootPid,OsConstants.SIGQUIT);
        }catch(Exception ignored){}
    }
    private void finishService(){power.release();stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();}
    @Override public void onTaskRemoved(Intent rootIntent){requestStop();super.onTaskRemoved(rootIntent);}
    @Override public void onDestroy(){
        if(process!=null)requestStop();
        else{stopRequested=true;main.removeCallbacks(heartbeat);}
        power.release();
        worker.shutdown();if(owner==this)owner=null;AppLog.event("ssh_service_destroy");super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent){return null;}
}
