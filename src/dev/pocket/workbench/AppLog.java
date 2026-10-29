package dev.pocket.workbench;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Lifecycle metadata only. Never pass prompts, terminal bytes, command text or credentials. */
final class AppLog {
    private static final String TAG="workbench";
    private static final long FILE_LIMIT=512*1024;
    private static volatile File directory;
    private static final ThreadPoolExecutor WRITER=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(64),r->new Thread(r,"workbench-log"),new ThreadPoolExecutor.DiscardOldestPolicy());

    static void init(Context context){directory=new File(context.getApplicationContext().getFilesDir(),"logs");}
    static void event(String event){record(event,null,null,Integer.MIN_VALUE,0,0,null,null);}
    static void job(String event,String kind,String id,int exit){record(event,kind,id,exit,0,0,null,null);}
    static void size(int columns,int rows){record("pty_resize",null,null,Integer.MIN_VALUE,columns,rows,null,null);}
    static void failure(String event,Throwable error){record(event,null,null,Integer.MIN_VALUE,0,0,error,null);}
    static void sshWarning(String message){record("ssh_warning",null,null,Integer.MIN_VALUE,0,0,null,reason(message));}

    private static String reason(String message){
        String value=message==null?"":message.toLowerCase(Locale.ROOT);
        if(value.contains("timed out")||value.contains("timeout"))return "timeout";
        if(value.contains("auth fail"))return "authentication_failed";
        if(value.contains("reset"))return "connection_reset";
        if(value.contains("end of io")||value.contains("end of stream"))return "stream_ended";
        if(value.contains("broken pipe"))return "broken_pipe";
        if(value.contains("socket closed")||value.contains("session is down"))return "connection_closed";
        if(value.contains("pipe closed"))return "pipe_closed";
        return "unclassified";
    }

    private static void record(String event,String kind,String id,int exit,int columns,int rows,Throwable error,String category){
        long time=System.currentTimeMillis(),elapsed=SystemClock.elapsedRealtime();
        WRITER.execute(()->{
            try{
                JSONObject data=new JSONObject().put("time_ms",time).put("elapsed_ms",elapsed).put("event",event);
                if(kind!=null)data.put("operation",kind);
                if(id!=null)data.put("job",id);
                if(exit!=Integer.MIN_VALUE)data.put("exit",exit);
                if(columns>0)data.put("columns",columns).put("rows",rows);
                if(category!=null)data.put("reason",category);
                if(error!=null){
                    data.put("error",error.getClass().getSimpleName());
                    Throwable root=error;while(root.getCause()!=null&&root.getCause()!=root)root=root.getCause();
                    data.put("cause",root.getClass().getSimpleName()).put("reason",reason(root.getMessage()));
                }
                String line=data.toString();
                Log.i(TAG,line);
                File folder=directory;
                if(folder==null)throw new IllegalStateException("Log directory not initialized");
                if(!folder.isDirectory()&&!folder.mkdirs())throw new java.io.IOException("Cannot create log directory");
                File current=new File(folder,"workbench.jsonl"),previous=new File(folder,"workbench.jsonl.1");
                byte[] bytes=(line+"\n").getBytes(StandardCharsets.UTF_8);
                if(current.isFile()&&current.length()+bytes.length>FILE_LIMIT)Files.move(current.toPath(),previous.toPath(),StandardCopyOption.REPLACE_EXISTING);
                try(FileOutputStream output=new FileOutputStream(current,true)){output.write(bytes);}
                Os.chmod(current.getAbsolutePath(),0600);
            }catch(Exception failure){Log.e(TAG,"Diagnostic log write failed: "+failure.getClass().getSimpleName());}
        });
    }
    private AppLog(){}
}
