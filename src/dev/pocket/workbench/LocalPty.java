package dev.pocket.workbench;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;
import id.or.oo.pr.engine.PtyNative;
import java.io.IOException;

/** A direct PTY owned by Workbench. No socket, daemon or external app. */
final class LocalPty {
    interface Sink {
        void onOutput(byte[] bytes,int offset,int count);
        void onClosed(int exitStatus);
    }
    private final Context context;
    private final String project;
    private final String command;
    private int fd=-1,pid=-1,columns,rows;
    private final Object writeLock=new Object();
    private boolean closed,held;
    LocalPty(Context context,String project,String command){this.context=context.getApplicationContext();this.project=project;this.command=command;AppLog.init(context);}
    void start(int columns,int rows,Sink sink)throws IOException {
        try{
            AppRuntime runtime=new AppRuntime(context);
            if(!runtime.ready())throw new IOException("Install the Workbench runtime first.");
            runtime.prepare();
            String[] args=runtime.shellArguments(project,command);
            String[] environment=runtime.nativeEnvironment();
            synchronized(this){
                if(closed)throw new IOException("Terminal was closed");
                RuntimeService.hold(context);held=true;
                int[] process=PtyNative.open(args[0],args,environment,rows,columns);
                fd=process[0];pid=process[1];this.columns=columns;this.rows=rows;
                if(fd<0)throw new IOException("Could not open a local PTY");
            }
            AppLog.event("pty_open");AppLog.size(columns,rows);
            new Thread(()->read(sink),"workbench-pty-reader").start();
        }catch(Exception error){AppLog.failure("pty_open_failed",error);close();throw new IOException(error.getMessage(),error);}
    }
    private void read(Sink sink){
        int descriptor,child;synchronized(this){descriptor=fd;child=pid;}
        byte[] buffer=new byte[8192];
        int exit=-1;
        boolean drained=false;
        try{
            while(true){int count=PtyNative.nativeRead(descriptor,buffer,0,buffer.length);if(count<0)break;if(count>0)sink.onOutput(buffer,0,count);}
            drained=true;
        }finally{
            // A reader/sink failure must still stop and reap the child before reporting completion.
            if(!drained)close();
            exit=PtyNative.nativeWaitPidBlocking(child);
            synchronized(writeLock){
                synchronized(this){if(fd>=0){PtyNative.nativeClose(fd);fd=-1;}pid=-1;closed=true;release();}
            }
            AppLog.job("pty_exit",null,null,exit);sink.onClosed(exit);
        }
    }
    void write(byte[] bytes,int offset,int count){
        // Never hold the lifecycle monitor across a blocking write: a full paste must not
        // block UI status/close, or prevent the reader from draining the child's output.
        synchronized(writeLock){
            int descriptor;synchronized(this){if(closed||fd<0)return;descriptor=fd;}
            int sent=0;
            while(sent<count){
                int n=PtyNative.nativeWrite(descriptor,bytes,offset+sent,count-sent);
                if(n<0){AppLog.event("pty_write_failed");close();return;}
                if(n>0)sent+=n;
                synchronized(this){if(closed)return;}
            }
        }
    }
    synchronized boolean isConnected(){return !closed&&fd>=0;}
    synchronized void resize(int columns,int rows){
        this.columns=columns;this.rows=rows;
        if(!closed&&fd>=0){PtyNative.nativeResize(fd,rows,columns);AppLog.size(columns,rows);}
    }
    synchronized void close(){
        if(closed)return;closed=true;AppLog.event("pty_close_requested");
        // PRoot ignores HUP/TERM. QUIT invokes its kill-all-tracees handler and exits through its event loop.
        if(pid>0)try{Os.kill(pid,OsConstants.SIGQUIT);}catch(Exception error){AppLog.failure("pty_signal_failed",error);}
        if(pid<0)release();
    }
    private void release(){if(held){held=false;RuntimeService.release(context);}}
}
