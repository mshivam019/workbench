package dev.pocket.workbench;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Lifecycle metadata only. Never pass prompts, terminal bytes, command text or credentials. */
final class AppLog {
    private static final String TAG="workbench";
    private static final long FILE_LIMIT=512*1024;
    private static final int STACK_FRAMES=32,CAUSES=4;
    private static volatile File directory;
    private static boolean crashHandler;
    private static final ThreadPoolExecutor WRITER=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(64),r->new Thread(r,"workbench-log"),new ThreadPoolExecutor.DiscardOldestPolicy());

    static void init(Context context){
        directory=new File(context.getApplicationContext().getFilesDir(),"logs");
        synchronized(AppLog.class){
            if(crashHandler)return;
            crashHandler=true;
            Thread.UncaughtExceptionHandler previous=Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try{crash(thread,error);}catch(Throwable ignored){}
                if(previous!=null)previous.uncaughtException(thread,error);
            });
        }
    }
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

    /** Code locations only: exception classes, a message category and stack frames; never exception text, which can quote user data. */
    private static void crash(Thread thread,Throwable error)throws Exception{
        JSONObject data=new JSONObject().put("time_ms",System.currentTimeMillis()).put("elapsed_ms",SystemClock.elapsedRealtime()).put("event","crash").put("thread",thread.getName());
        JSONArray chain=new JSONArray();
        Throwable current=error;
        for(int n=0;current!=null&&n<CAUSES;n++,current=current.getCause()==current?null:current.getCause()){
            JSONArray frames=new JSONArray();
            StackTraceElement[] stack=current.getStackTrace();
            for(int f=0;f<Math.min(STACK_FRAMES,stack.length);f++)
                frames.put(stack[f].getClassName()+"."+stack[f].getMethodName()+":"+stack[f].getLineNumber());
            chain.put(new JSONObject().put("error",current.getClass().getName()).put("reason",reason(current.getMessage())).put("stack",frames));
        }
        data.put("causes",chain);
        String line=data.toString();
        Log.e(TAG,line);
        append(line,true);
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
                append(line,false);
            }catch(Exception failure){Log.e(TAG,"Diagnostic log write failed: "+failure.getClass().getSimpleName());}
        });
    }
    /** Synchronous so a crashing thread's record lands before the process dies; only crashes pay for fsync. */
    private static synchronized void append(String line,boolean durable)throws Exception{
        File folder=directory;
        if(folder==null)throw new IllegalStateException("Log directory not initialized");
        if(!folder.isDirectory()&&!folder.mkdirs())throw new java.io.IOException("Cannot create log directory");
        File current=new File(folder,"workbench.jsonl"),previous=new File(folder,"workbench.jsonl.1");
        byte[] bytes=(line+"\n").getBytes(StandardCharsets.UTF_8);
        if(current.isFile()&&current.length()+bytes.length>FILE_LIMIT)Files.move(current.toPath(),previous.toPath(),StandardCopyOption.REPLACE_EXISTING);
        try(FileOutputStream output=new FileOutputStream(current,true)){output.write(bytes);if(durable)output.getFD().sync();}
        Os.chmod(current.getAbsolutePath(),0600);
    }
    /** All records, oldest first, across the rotated file. */
    private static synchronized List<String> lines(){
        List<String> lines=new ArrayList<>();
        File folder=directory;
        if(folder==null)return lines;
        for(String name:new String[]{"workbench.jsonl.1","workbench.jsonl"}){
            File file=new File(folder,name);
            if(!file.isFile())continue;
            try{for(String line:new String(Files.readAllBytes(file.toPath()),StandardCharsets.UTF_8).split("\n"))if(!line.isEmpty())lines.add(line);}
            catch(java.io.IOException failure){Log.e(TAG,"Diagnostic log read failed: "+failure.getClass().getSimpleName());}
        }
        return lines;
    }
    /** The newest diagnostic records, oldest first. Blocking file IO; call off the main thread. */
    static List<String> recent(int limit){
        List<String> lines=lines();
        return new ArrayList<>(lines.subList(Math.max(0,lines.size()-Math.max(0,limit)),lines.size()));
    }
    /** Time of the newest recorded crash, or 0. Blocking file IO; call off the main thread. */
    static long lastCrash(){
        List<String> lines=lines();
        for(int n=lines.size()-1;n>=0;n--){
            if(!lines.get(n).contains("\"event\":\"crash\""))continue;
            try{return new JSONObject(lines.get(n)).optLong("time_ms");}catch(JSONException ignored){}
        }
        return 0;
    }
    private AppLog(){}
}
