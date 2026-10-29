package dev.pocket.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;

/** Bounded private recovery copies; native CLI history remains the source of truth. */
final class ChatArchive {
    private static final int MAX_ENTRIES=20,MAX_BYTES=8*1024*1024;
    private static AtomicFile file(Context context){return new AtomicFile(new File(context.getNoBackupFilesDir(),"chat-history-archive.jsonl"));}
    private static ArrayDeque<String> read(Context context)throws IOException {
        AtomicFile file=file(context);
        ArrayDeque<String> entries=new ArrayDeque<>();
        if(!file.getBaseFile().exists()&&!new File(file.getBaseFile()+".bak").exists())return entries;
        try(InputStream input=file.openRead();BufferedReader reader=new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))){
            if(file.getBaseFile().length()>MAX_BYTES)throw new IOException("The private conversation archive exceeded its size limit; saved history was kept.");
            String line;while((line=reader.readLine())!=null){if(!line.isEmpty())entries.add(line);}
        }
        return entries;
    }
    static synchronized void save(Context context,SharedPreferences prefs,String project,String engine)throws IOException,JSONException {
        JSONArray all=new JSONArray(prefs.getString(ChatStore.key(project),"[]")),messages=new JSONArray();
        for(int n=0;n<all.length();n++){JSONObject row=all.getJSONObject(n);if(engine.equals(row.optString("engine")))messages.put(row);}
        String entry=new JSONObject().put("project",project).put("engine",engine).put("sessionId",prefs.getString("chatSession:"+engine+":"+project,""))
            .put("archivedAt",System.currentTimeMillis()).put("messages",messages).toString();
        byte[] entryBytes=entry.getBytes(StandardCharsets.UTF_8);
        if(entryBytes.length+1>MAX_BYTES)throw new IOException("This conversation is too large for the private archive; saved history was kept and no session was changed.");
        ArrayDeque<byte[]> entries=new ArrayDeque<>();
        int bytes=entryBytes.length+1;
        for(String row:read(context)){byte[] encoded=row.getBytes(StandardCharsets.UTF_8);entries.add(encoded);bytes+=encoded.length+1;}
        entries.add(entryBytes);
        while(entries.size()>MAX_ENTRIES||bytes>MAX_BYTES)bytes-=entries.removeFirst().length+1;
        AtomicFile file=file(context);FileOutputStream output=null;
        try{
            output=file.startWrite();
            try{Os.fchmod(output.getFD(),0600);}catch(ErrnoException failure){throw new IOException("Could not protect the private conversation archive.",failure);}
            for(byte[] row:entries){output.write(row);output.write('\n');}
            output.getFD().sync();file.finishWrite(output);output=null;
        }finally{if(output!=null)file.failWrite(output);}
    }
    static synchronized void attachments(Context context,String project,String engine,String sessionId,Map<String,JSONArray> target)throws IOException,JSONException {
        for(String entry:read(context)){
            JSONObject snapshot=new JSONObject(entry);
            if(!project.equals(snapshot.optString("project"))||!engine.equals(snapshot.optString("engine"))||!sessionId.equals(snapshot.optString("sessionId")))continue;
            JSONArray messages=snapshot.getJSONArray("messages");
            for(int n=0;n<messages.length();n++){
                JSONObject row=messages.getJSONObject(n);String id=row.optString("nativeId");JSONArray attachments=row.optJSONArray("attachments");
                if("user".equals(row.optString("role"))&&!id.isEmpty()&&attachments!=null&&attachments.length()>0)target.put(id,attachments);
            }
        }
    }
}
