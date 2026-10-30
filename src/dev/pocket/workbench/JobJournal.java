package dev.pocket.workbench;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.util.AtomicFile;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.UUID;

/** Private command artifacts, not diagnostic logs. No command or request is retained or replayed. */
final class JobJournal {
    static final int CAPTURE_LIMIT=1024*1024;
    private static final int MAX_JOBS=24;
    private static final long MAX_AGE=7L*24*60*60*1000;
    private static final String OWNER=UUID.randomUUID().toString();
    private static final Object LOCK=new Object();
    private final File root;
    private final SharedPreferences prefs;

    JobJournal(Context context){root=new File(context.getNoBackupFilesDir(),"jobs");prefs=context.getSharedPreferences(RuntimeService.PREFS,0);}
    private static void mode(File file,int mode)throws IOException {
        try{Os.chmod(file.getAbsolutePath(),mode);}catch(ErrnoException failure){throw new IOException("Could not protect private job artifacts.",failure);}
    }
    private File directory(String id)throws IOException {
        if(id==null||!id.matches("[a-zA-Z0-9-]{1,80}"))throw new IOException("Invalid job identity.");
        File directory=new File(root,id);
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("Could not create private job artifacts.");
        mode(root,0700);mode(directory,0700);return directory;
    }
    private JSONObject metadata(String id)throws IOException,JSONException {
        File file=new File(directory(id),"metadata.json");
        AtomicFile atomic=new AtomicFile(file);
        if(file.exists()||new File(file.getPath()+".bak").exists()){
            try(InputStream input=atomic.openRead()){ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int count;while((count=input.read(buffer))!=-1)bytes.write(buffer,0,count);return new JSONObject(bytes.toString("UTF-8"));}
        }
        return new JSONObject(prefs.getString("job."+id,"{}"));
    }
    private void save(String id,JSONObject job)throws IOException {
        AtomicFile atomic=new AtomicFile(new File(directory(id),"metadata.json"));
        FileOutputStream output=null;
        try{
            output=atomic.startWrite();
            try{Os.fchmod(output.getFD(),0600);}catch(ErrnoException failure){throw new IOException("Could not protect private job metadata.",failure);}
            output.write(job.toString().getBytes(StandardCharsets.UTF_8));output.getFD().sync();atomic.finishWrite(output);output=null;
        }finally{if(output!=null)atomic.failWrite(output);}
        if(!prefs.edit().putString("job."+id,job.toString()).commit())throw new IOException("Could not publish durable job metadata.");
    }
    void create(String id,JSONObject job)throws IOException,JSONException {
        synchronized(LOCK){
            job.put("id",id).put("state","created").put("owner",OWNER).put("createdAt",System.currentTimeMillis()).put("finished",false);
            save(id,job);prune(id);
        }
    }
    boolean running(String id)throws IOException,JSONException {
        synchronized(LOCK){
            JSONObject job=metadata(id);
            if(job.optBoolean("finished")||!"created".equals(job.optString("state"))||!OWNER.equals(job.optString("owner")))return false;
            job.put("state","running").put("startedAt",System.currentTimeMillis());save(id,job);return true;
        }
    }
    JSONObject info(String id)throws IOException,JSONException {synchronized(LOCK){return metadata(id);}}
    JSONObject read(String id)throws IOException,JSONException {
        synchronized(LOCK){
            JSONObject job=metadata(id);
            File directory=directory(id);
            job.put("stdout",readText(new File(directory,"stdout"),job.optString("stdout")));
            String error=readText(new File(directory,"stderr"),job.optString("stderr")),failure=job.optString("failure");
            job.put("stderr",error+(failure.isEmpty()?"":(error.isEmpty()?"":"\n")+failure));
            return job;
        }
    }
    private static String readText(File file,String fallback)throws IOException {
        if(!file.isFile())return fallback;
        try(InputStream input=new FileInputStream(file)){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream((int)Math.min(file.length(),CAPTURE_LIMIT));byte[] buffer=new byte[8192];int count;
            while(bytes.size()<CAPTURE_LIMIT&&(count=input.read(buffer,0,Math.min(buffer.length,CAPTURE_LIMIT-bytes.size())))!=-1)bytes.write(buffer,0,count);
            return bytes.toString("UTF-8");
        }
    }
    void finish(String id,int exit,boolean truncated,String failure)throws IOException,JSONException {
        synchronized(LOCK){
            JSONObject job=metadata(id);
            job.put("state","finished").put("finished",true).put("finishedAt",System.currentTimeMillis()).put("exit",exit).put("error",Activity.RESULT_OK).put("truncated",truncated||job.optBoolean("truncated"));
            if(failure!=null&&!failure.isEmpty())job.put("failure",failure.substring(0,Math.min(8192,failure.length())));
            save(id,job);
        }
    }
    void interrupted(String id,String detail)throws IOException,JSONException {
        synchronized(LOCK){
            JSONObject job=metadata(id);
            if(job.optBoolean("finished")&&(!"interrupted".equals(job.optString("state"))||job.optBoolean("recoveryPublished")))return;
            if(!job.optBoolean("finished")){
                job.put("state","interrupted").put("finished",true).put("finishedAt",System.currentTimeMillis()).put("exit",-1).put("error",Activity.RESULT_CANCELED).put("failure",detail);
                save(id,job);
            }
            SharedPreferences.Editor edit=prefs.edit().remove("chatHandoff:"+job.optString("project"));
            if("chat".equals(job.optString("kind")))ChatStore.interrupted(prefs,job.optString("project"),id,edit);
            if("chat".equals(job.optString("kind"))||"chatSync".equals(job.optString("kind")))
                edit.putString("chatSyncError:"+job.optString("engine")+":"+job.optString("project"),detail);
            if(!edit.commit())throw new IOException("Could not publish interrupted job recovery.");
            job.put("recoveryPublished",true);save(id,job);
        }
    }
    void recover()throws IOException,JSONException {
        synchronized(LOCK){
            // Reconcile atomic artifacts first, including a process death between file and preference commits.
            File[] directories=root.listFiles();
            if(directories!=null)for(File directory:directories)if(directory.isDirectory()){
                JSONObject job=metadata(directory.getName());
                String restored=job.toString();
                if(job.has("kind")&&!restored.equals(prefs.getString("job."+directory.getName(),""))&&!prefs.edit().putString("job."+directory.getName(),restored).commit())throw new IOException("Could not restore job metadata.");
            }
            for(String key:prefs.getAll().keySet())if(key.startsWith("job.")){
                String id=key.substring(4);JSONObject job=metadata(id);
                if((!job.optBoolean("finished")&&!OWNER.equals(job.optString("owner")))||("interrupted".equals(job.optString("state"))&&!job.optBoolean("recoveryPublished")))
                    interrupted(id,job.optString("failure","The Android process stopped before this command completed. Partial output is preserved. Its exit status is unknown; Workbench did not run it again."));
            }
            prune(null);
        }
    }
    Writer stream(String id,boolean stderr)throws IOException {return new Writer(id,stderr);}
    final class Writer implements Closeable {
        private final String id;
        private final boolean stderr;
        private final File file;
        private final FileOutputStream output;
        private int size;
        private boolean truncated;
        Writer(String id,boolean stderr)throws IOException {
            this.id=id;this.stderr=stderr;file=new File(directory(id),stderr?"stderr":"stdout");size=(int)Math.min(CAPTURE_LIMIT,file.length());
            output=new FileOutputStream(file,true);mode(file,0600);
        }
        void append(byte[] bytes,int offset,int count)throws IOException {
            int keep=Math.min(count,CAPTURE_LIMIT-size);
            if(keep>0){output.write(bytes,offset,keep);output.getFD().sync();size+=keep;}
            if(keep<count&&!truncated){
                truncated=true;
                synchronized(LOCK){try{JSONObject job=metadata(id);job.put("truncated",true).put(stderr?"stderrTruncated":"stdoutTruncated",true);save(id,job);}catch(JSONException failure){throw new IOException("Could not record truncated job output.",failure);}}
            }
        }
        boolean truncated(){return truncated;}
        String text()throws IOException {return readText(file,"");}
        public void close()throws IOException {output.close();}
    }
    /** Never expires the job being created or either lane's unconsumed result. */
    private void prune(String protectedId)throws IOException,JSONException {
        ArrayList<JSONObject> finished=new ArrayList<>();
        String pending=prefs.getString("pending",""),runPending=prefs.getString("runPending","");
        for(String key:prefs.getAll().keySet())if(key.startsWith("job.")){
            String id=key.substring(4);
            JSONObject job=new JSONObject(prefs.getString(key,"{}"));
            if(job.optBoolean("finished")&&!id.equals(protectedId)&&!id.equals(pending)&&!id.equals(runPending)){job.put("id",id);finished.add(job);}
        }
        finished.sort(Comparator.comparingLong((JSONObject job)->job.optLong("createdAt")).reversed());
        long cutoff=System.currentTimeMillis()-MAX_AGE;
        for(int n=0;n<finished.size();n++){
            JSONObject job=finished.get(n);
            if(n<MAX_JOBS-1&&job.optLong("createdAt",System.currentTimeMillis())>=cutoff)continue;
            String id=job.getString("id");File directory=new File(root,id);File[] files=directory.listFiles();
            if(files!=null)for(File file:files)if(!file.delete())throw new IOException("Could not expire a private job artifact.");
            if(directory.exists()&&!directory.delete())throw new IOException("Could not expire a private job directory.");
            if(!prefs.edit().remove("job."+id).commit())throw new IOException("Could not expire job metadata.");
        }
    }
}
