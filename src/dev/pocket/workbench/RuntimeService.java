package dev.pocket.workbench;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/** Owns installation and command processes while the activity is not visible. */
public final class RuntimeService extends Service {
    static final String PREFS="workbench-owned";
    static volatile boolean active;
    // Main queue and Run lane each execute one job at a time; `jobs` counts both for foreground/power ownership.
    private final java.util.concurrent.ExecutorService worker=Executors.newSingleThreadExecutor(),runWorker=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ScheduledExecutorService chatUpdates=Executors.newSingleThreadScheduledExecutor();
    private int jobs;
    private int terminals;
    private int lastStartId;
    private android.content.SharedPreferences prefs;
    private AppRuntime runtime;
    private JobJournal journal;
    private RuntimePower power;
    private final Runnable outputUpdate=this::broadcastResult;
    private synchronized void outputChanged(){if(!main.hasCallbacks(outputUpdate))main.postDelayed(outputUpdate,500);}
    static void hold(Context context){Intent i=new Intent(context,RuntimeService.class).setAction("hold");context.startForegroundService(i);}
    static void release(Context context){context.startService(new Intent(context,RuntimeService.class).setAction("release"));}
    static void residentChanged(Context context){if(active)context.startService(new Intent(context,RuntimeService.class).setAction("residents"));}
    @Override public void onCreate(){
        super.onCreate();AppLog.init(this);prefs=getSharedPreferences(PREFS,0);runtime=new AppRuntime(this);journal=new JobJournal(this);power=new RuntimePower(this,"runtime");
        active=true;
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("runtime","Local development runtime",NotificationManager.IMPORTANCE_LOW));
        ChatNotifications.recover(this);
        Notification notification=new Notification.Builder(this,"runtime").setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("Workbench runtime").setContentText("Running on this phone").setOngoing(true).setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT)).build();
        if(Build.VERSION.SDK_INT>=34)startForeground(1,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);else startForeground(1,notification);
        try{journal.recover();}catch(Exception failure){prefs.edit().putString("lastError","Could not recover saved command artifacts: "+failure.getMessage()).commit();AppLog.event("runtime_recovery_failed");}
        AppLog.event("runtime_service_start");
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        lastStartId=startId;
        if(intent==null){stopIfIdle();return START_NOT_STICKY;}
        String action=intent.getAction();
        if("hold".equals(action)){terminals++;power.acquire();return START_NOT_STICKY;}
        if("release".equals(action)){terminals=Math.max(0,terminals-1);stopIfIdle();return START_NOT_STICKY;}
        if("residents".equals(action)){stopIfIdle();return START_NOT_STICKY;}
        String id=intent.getStringExtra("id"),command=intent.getStringExtra("command"),directory=intent.getStringExtra("directory"),input=intent.getStringExtra("input");
        if(id==null||(!"install".equals(action)&&!"command".equals(action))){stopIfIdle();return START_NOT_STICKY;}
        jobs++;power.acquire();
        ("run".equals(intent.getStringExtra("lane"))?runWorker:worker).execute(()->execute(id,command,directory,input,"install".equals(action)));
        return START_NOT_STICKY;
    }
    private void step(String value){prefs.edit().putString("runtimeStep",value).apply();}
    private void execute(String id,String command,String directory,String input,boolean install){
        ChatStore chat=null;
        String failureDetail=null;
        try{
            if(!journal.running(id)){broadcastResult();return;}
            JSONObject job=journal.info(id);
            if("chat".equals(job.optString("kind")))chat=new ChatStore(prefs,directory,id,this::broadcastResult);
            synchronized(AppRuntime.class){runtime.prepare();}
            Result result;
            if(install){
                prefs.edit().putString("runtimeState","installing").apply();
                if(!runtime.installed()){
                    step("Downloading and verifying Debian ARM64…");
                    Result image=run(id,runtime.nativeCommand("install","docker.io/library/debian:trixie-slim","--override-alias",AppRuntime.DISTRO),true,null);
                    if(image.exit!=0)throw new IOException("Debian installation failed (exit "+image.exit+")\n"+image.output+image.error);
                }
                synchronized(AppRuntime.class){runtime.prepare();}step("Installing Git, Python, certificates and SSH…");
                result=run(id,runtime.shell("/root",AppRuntime.BASE_INSTALL),true,null);
                if(result.exit!=0||!runtime.ready())throw new IOException("Runtime setup failed (exit "+result.exit+")\n"+result.output+result.error);
                prefs.edit().putString("runtimeState","ready").putString("runtimeStep","Private Debian runtime ready").apply();
            }else{
                if(!runtime.ready())throw new IOException("Install the Workbench runtime first.");
                result=chat==null?run(id,runtime.shell(directory,"set -o pipefail\n"+command),false,input):runChat(id,directory,job.optString("engine"),input,chat);
            }
            if(chat!=null&&!chat.finish(result.exit,result.error))result=new Result(result.exit==0?1:result.exit,"",result.error,false);
            finish(id,result,null);
        }catch(Exception failure){
            AppLog.event("runtime_job_failed");
            failureDetail=failure.getMessage()==null?failure.getClass().getSimpleName():failure.getMessage();
            if(install)prefs.edit().putString("runtimeState","failed").putString("runtimeStep","Setup stopped. Open details, then retry.").apply();
            if(chat!=null)try{chat.finish(-1,failureDetail);}catch(Exception saveFailure){AppLog.event("chat_history_failed");}
            try{finish(id,new Result(-1,"","",false),failureDetail);}catch(Exception saveFailure){AppLog.event("runtime_result_failed");}
        }finally{main.post(()->{jobs=Math.max(0,jobs-1);stopIfIdle();});}
    }
    private void finish(String id,Result result,String failure)throws Exception{
        journal.finish(id,result.exit,result.truncated,failure);
        JSONObject job=journal.info(id);
        AppLog.job("job_callback",job.optString("kind"),id,result.exit);
        if("chat".equals(job.optString("kind")))try{ChatNotifications.completed(this,id);}catch(RuntimeException notifyFailure){AppLog.failure("chat_notification_failed",notifyFailure);}
        main.removeCallbacks(outputUpdate);broadcastResult();
    }
    private void broadcastResult(){sendBroadcast(new Intent("dev.pocket.workbench.RESULT").setPackage(getPackageName()));}
    private Result runChat(String id,String project,String engine,String input,ChatStore chat)throws Exception{
        java.util.concurrent.ScheduledFuture<?> updates=chatUpdates.scheduleAtFixedRate(chat::flush,100,100,java.util.concurrent.TimeUnit.MILLISECONDS);
        java.util.concurrent.ScheduledFuture<?> live=chatUpdates.scheduleAtFixedRate(()->ChatNotifications.progress(this,id,project,engine,chat),0,1,java.util.concurrent.TimeUnit.SECONDS);
        try(JobJournal.Writer output=journal.stream(id,false);JobJournal.Writer errors=journal.stream(id,true)){
            String request=new JSONObject(input).put("id",id).toString();
            int exit=NativeAgentSession.submit(this,project,engine,request,chat,output,errors);
            if(errors.truncated())throw new IOException("Chat error output exceeded the capture limit.");
            return new Result(exit,"",exit==0?"":errors.text(),output.truncated()||errors.truncated());
        }finally{updates.cancel(false);live.cancel(false);}
    }
    private Result run(String id,ProcessBuilder builder,boolean progress,String input)throws Exception{
        Process process=builder.start();
        Capture errors=new Capture(id,process.getErrorStream(),false,true);
        Thread errorReader=new Thread(errors,"runtime-stderr");errorReader.start();
        try{
            try(OutputStream stdin=process.getOutputStream()){if(input!=null)stdin.write(input.getBytes(StandardCharsets.UTF_8));}
            Capture output=new Capture(id,process.getInputStream(),progress,false);output.run();
            int exit=process.waitFor();errorReader.join();
            if(output.failure!=null)throw output.failure;if(errors.failure!=null)throw errors.failure;
            return new Result(exit,progress?output.text():"",progress?errors.text():"",output.truncated||errors.truncated);
        }finally{
            process.destroy();
            if(process.isAlive())process.destroyForcibly();
            try{process.getInputStream().close();}catch(IOException ignored){}
            try{process.getErrorStream().close();}catch(IOException ignored){}
        }
    }
    private final class Capture implements Runnable {
        private final String id;private final InputStream input;private final boolean progress,stderr;
        private JobJournal.Writer bytes;
        private boolean truncated;private IOException failure;
        Capture(String id,InputStream input,boolean progress,boolean stderr){this.id=id;this.input=input;this.progress=progress;this.stderr=stderr;}
        public void run(){
            try(InputStream source=input;JobJournal.Writer sink=journal.stream(id,stderr)){bytes=sink;byte[] buffer=new byte[8192];int count;long last=0;
                while((count=source.read(buffer))!=-1){
                    sink.append(buffer,0,count);truncated=sink.truncated();outputChanged();
                    long now=SystemClock.elapsedRealtime();
                    if(progress&&now-last>500){String chunk=new String(buffer,0,count,StandardCharsets.UTF_8).replaceAll("\\x1b\\[[0-9;]*[A-Za-z]","");String[] lines=chunk.trim().split("[\\r\\n]");String line=lines[lines.length-1];if(!line.isBlank())step(line.substring(0,Math.min(180,line.length())));last=now;}
                }
            }catch(IOException error){failure=error;}
        }
        String text()throws IOException{return bytes==null?"":bytes.text();}
    }
    private static final class Result {
        final int exit;final String output,error;final boolean truncated;
        Result(int exit,String output,String error,boolean truncated){this.exit=exit;this.output=output;this.error=error;this.truncated=truncated;}
    }
    private void stopIfIdle(){
        if(jobs==0&&terminals==0){
            power.release();
            if(NativeAgentSession.residentCount()==0&&stopSelfResult(lastStartId))stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }
    @Override public void onDestroy(){active=false;power.release();main.removeCallbacks(outputUpdate);worker.shutdown();runWorker.shutdown();chatUpdates.shutdown();AppLog.event("runtime_service_stop");super.onDestroy();}
    @Override public IBinder onBind(Intent intent){return null;}
}
