package dev.pocket.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** A single turn's structured history, published only after its preference commit. */
final class ChatStore {
    private static final int MAX_TEXT=512*1024,MAX_PARTS=2048,MAX_TOOLS=100;
    /** Workbench-only fields of a reply that survive replacing it with the CLI's native history. */
    private static final String[] CARRIED={"checkpoint","tools"};
    private final SharedPreferences prefs;
    private final String key;
    private final JSONArray history;
    private final JSONObject assistant;
    private final JSONObject user;
    private final Runnable notify;
    private final LinkedHashMap<String,Part> parts=new LinkedHashMap<>();
    private int textLength,unnamed;
    private boolean unnamedClosed,dirty;
    private IOException saveFailure;
    private String error="";
    private static final class Part {
        final String message;
        final StringBuilder text=new StringBuilder();
        Part(String message){this.message=message;}
    }

    static void importHistory(Context context,SharedPreferences prefs,String project,String engine,JSONObject result,boolean replace,SharedPreferences.Editor edit)throws JSONException,IOException {
        if(!result.optBoolean("authoritative")||!(result.opt("sessionId") instanceof String)||result.optString("sessionId").isEmpty())
            throw new IOException("The CLI did not return an authoritative conversation identity.");
        JSONArray source=result.getJSONArray("messages"),next=new JSONArray();
        java.util.HashSet<String> ids=new java.util.HashSet<>(),preservedTurns=new java.util.HashSet<>();
        JSONArray previous=new JSONArray(prefs.getString(key(project),"[]"));
        Map<String,JSONArray> attachmentsByNativeId=new java.util.HashMap<>();
        // A turn's undo checkpoint and tool log follow the native user message that started it onto imported rows.
        boolean sameSession=result.getString("sessionId").equals(prefs.getString("chatSession:"+engine+":"+project,""));
        Map<String,JSONObject> carriedByUser=new java.util.HashMap<>(),lastAssistantByUser=new java.util.HashMap<>();
        String userNativeId="";
        for(int n=0;(!replace||sameSession)&&n<previous.length();n++){
            JSONObject row=previous.getJSONObject(n);
            if(!engine.equals(row.optString("engine")))continue;
            if("user".equals(row.optString("role"))){userNativeId=row.optString("nativeId");continue;}
            if(userNativeId.isEmpty())continue;
            for(String carried:CARRIED){
                Object value=row.opt(carried);
                if(value!=null){
                    JSONObject kept=carriedByUser.get(userNativeId);
                    if(kept==null)carriedByUser.put(userNativeId,kept=new JSONObject());
                    kept.put(carried,value);
                }
            }
        }
        userNativeId="";
        if(replace&&source.length()>0)ChatArchive.attachments(context,project,engine,result.getString("sessionId"),attachmentsByNativeId);
        for(int n=0;n<previous.length();n++){
            JSONObject row=previous.getJSONObject(n);
            if(engine.equals(row.optString("engine"))&&"user".equals(row.optString("role"))&&
                (!replace||sameSession)){
                JSONArray attachments=row.optJSONArray("attachments");
                String nativeId=row.optString("nativeId");
                if(attachments!=null&&attachments.length()>0&&!nativeId.isEmpty())attachmentsByNativeId.put(nativeId,attachments);
            }
            if(engine.equals(row.optString("engine"))&&!"complete".equals(row.optString("status"))){
                String id=row.optString("id");
                if(id.endsWith(":assistant"))preservedTurns.add(id.substring(0,id.length()-10));
            }
        }
        for(int n=0;n<source.length();n++){
            JSONObject row=source.getJSONObject(n);
            String id=row.getString("id"),role=row.getString("role");
            if(id.isEmpty()||!ids.add(id)||!("user".equals(role)||"assistant".equals(role))||
                !engine.equals(row.getString("engine"))||!"complete".equals(row.getString("status"))||!(row.get("text") instanceof String))
                throw new IOException("The CLI returned invalid conversation history; saved messages were kept.");
            JSONObject imported=new JSONObject(row.toString()).put("id","shared:"+engine+":"+id).put("nativeId",id);
            JSONArray attachments=attachmentsByNativeId.get(id);
            if(attachments!=null&&"user".equals(role))imported.put("attachments",attachments);
            next.put(imported);
            if("user".equals(role))userNativeId=id;
            else if(!userNativeId.isEmpty())lastAssistantByUser.put(userNativeId,imported);
        }
        for(Map.Entry<String,JSONObject> entry:lastAssistantByUser.entrySet()){
            JSONObject kept=carriedByUser.get(entry.getKey());
            if(kept!=null)for(String carried:CARRIED)if(kept.has(carried))entry.getValue().put(carried,kept.get(carried));
        }
        for(int n=0;n<previous.length();n++){
            JSONObject row=previous.getJSONObject(n);
            String id=row.optString("id"),turn=id.endsWith(":user")?id.substring(0,id.length()-5):id.endsWith(":assistant")?id.substring(0,id.length()-10):"";
            if(!engine.equals(row.optString("engine"))||(!replace&&(!"complete".equals(row.optString("status"))||preservedTurns.contains(turn))))next.put(row);
        }
        edit.putString(key(project),next.toString()).putString("chatSession:"+engine+":"+project,result.getString("sessionId"));
    }
    static String key(String project){return "chatMessages:"+project;}
    static String begin(SharedPreferences prefs,String project,String id,String prompt,String engine,String model,JSONArray attachments)throws JSONException {
        JSONArray history=new JSONArray(prefs.getString(key(project),"[]"));
        history.put(new JSONObject().put("id",id+":user").put("role","user").put("text",prompt).put("engine",engine).put("model",model).put("status","complete").put("attachments",attachments==null?new JSONArray():attachments));
        history.put(new JSONObject().put("id",id+":assistant").put("role","assistant").put("text","").put("engine",engine).put("model",model).put("status","streaming"));
        return history.toString();
    }
    static void interrupted(SharedPreferences prefs,String project,String id,SharedPreferences.Editor edit)throws JSONException {
        JSONArray history=new JSONArray(prefs.getString(key(project),"[]"));
        for(int n=0;n<history.length();n++){
            JSONObject row=history.getJSONObject(n);
            if((id+":assistant").equals(row.optString("id")))row.put("status","interrupted").put("error","The Android process stopped before this reply finished. Partial text is preserved; sending again starts a new turn.").remove("toolStatus");
        }
        edit.putString(key(project),history.toString());
    }
    ChatStore(SharedPreferences prefs,String project,String id,Runnable notify)throws JSONException,IOException {
        this.prefs=prefs;this.key=key(project);this.notify=notify;
        history=new JSONArray(prefs.getString(key,"[]"));
        JSONObject found=null,foundUser=null;
        for(int n=0;n<history.length();n++){
            JSONObject row=history.getJSONObject(n);
            if((id+":assistant").equals(row.optString("id")))found=row;
            if((id+":user").equals(row.optString("id")))foundUser=row;
        }
        if(found==null||foundUser==null)throw new IOException("Chat history is missing the active turn.");
        assistant=found;user=foundUser;
    }
    synchronized void accept(JSONObject event)throws IOException {
        checkSave();
        try{
            String type=event.optString("type");
            if(type.equals("user_identity")){
                String nativeId=event.getString("nativeId"),existing=user.optString("nativeId");
                if(nativeId.isEmpty()||nativeId.length()>4096||(!existing.isEmpty()&&!existing.equals(nativeId)))
                    throw new IOException("The CLI returned an inconsistent user-message identity.");
                if(existing.isEmpty()){user.put("nativeId",nativeId);dirty=true;}
            }else if(type.equals("error")){
                Object detail=event.opt("error");
                if(detail instanceof JSONObject)detail=((JSONObject)detail).optString("message","The CLI reported an error.");
                setError(detail==null?"The CLI reported an error.":String.valueOf(detail));
            }else if(type.equals("tool")){
                String name=event.optString("name","tool").replaceAll("[^a-zA-Z0-9_. -]","");
                if(name.length()>80)name=name.substring(0,80);
                if(name.isEmpty())name="tool";
                String detail=event.optString("detail").replaceAll("\\s+"," ").trim();
                assistant.put("toolStatus","Running "+name+(detail.isEmpty()?"":" · "+clip(detail,60)));
                JSONArray tools=assistant.optJSONArray("tools");
                if(tools==null)assistant.put("tools",tools=new JSONArray());
                if(tools.length()<MAX_TOOLS)tools.put(new JSONObject().put("name",name).put("detail",clip(detail,300)));
                dirty=true;
            }else if(type.equals("approval")){
                String requestId=event.getString("requestId");
                if(requestId.isEmpty()||requestId.length()>128)throw new IOException("The CLI sent an invalid approval request.");
                assistant.put("approval",new JSONObject().put("requestId",requestId).put("title",clip(event.optString("title","Allow this action?"),200))
                    .put("detail",clip(event.optString("detail"),8000)).put("session",event.optBoolean("session",true)))
                    .put("toolStatus","Waiting for your approval");
                dirty=true;
            }else if(type.equals("approval_resolved")){
                JSONObject pending=assistant.optJSONObject("approval");
                if(pending!=null&&pending.optString("requestId").equals(event.optString("requestId"))){
                    assistant.remove("approval");
                    assistant.put("toolStatus","deny".equals(event.optString("decision"))?"Declined":"Approved");
                    dirty=true;
                }
            }else if(type.equals("checkpoint")){
                String before=event.getString("before"),after=event.getString("after");
                if(!before.matches("[0-9a-f]{40}|[0-9a-f]{64}")||!after.matches("[0-9a-f]{40}|[0-9a-f]{64}"))throw new IOException("The CLI sent an invalid checkpoint.");
                JSONArray files=new JSONArray(),source=event.optJSONArray("files");
                for(int n=0;source!=null&&n<source.length()&&n<200;n++){
                    JSONObject row=source.optJSONObject(n);
                    if(row!=null)files.put(new JSONObject().put("path",clip(row.optString("path"),1024)).put("status",clip(row.optString("status"),2)));
                }
                assistant.put("checkpoint",new JSONObject().put("before",before).put("after",after).put("count",event.optInt("count",files.length())).put("files",files));
                dirty=true;
            }else if(type.equals("text_delta")||type.equals("text")){
                boolean snapshot=type.equals("text");
                JSONObject value=event.optJSONObject("part");
                String text=snapshot?(value==null?event.optString("text"):value.optString("text")):event.optString("text");
                String message=event.optString("messageID");
                if(message.isEmpty()){
                    if(!snapshot&&unnamedClosed){unnamed++;unnamedClosed=false;}
                    message="unnamed:"+unnamed;
                    if(snapshot)unnamedClosed=true;
                }
                String partID=event.optString("partID","text");
                String id=message+'\u0000'+partID;
                Part part=parts.get(id);
                if(part==null){
                    if(parts.size()>=MAX_PARTS)throw new IOException("Chat reply exceeded the message-part limit.");
                    part=new Part(message);parts.put(id,part);
                }
                int next=textLength-(snapshot?part.text.length():0)+text.length();
                if(next>MAX_TEXT)throw new IOException("Chat reply exceeded the text limit; partial text is preserved.");
                if(snapshot)part.text.setLength(0);
                part.text.append(text);textLength=next;
                assistant.remove("toolStatus");dirty=true;
            }
        }catch(JSONException invalid){throw new IOException("The CLI emitted an invalid chat event.",invalid);}
    }
    private void setError(String detail)throws JSONException {
        error=detail.length()>8192?detail.substring(0,8192)+"…":detail;
        assistant.put("error",error);dirty=true;
    }
    /** Short in-flight status for the live notification; never includes reply text. */
    synchronized String liveStatus(){
        // Tool details (commands, paths) stay out of the notification, which can show on the lock screen.
        String tool=assistant.optString("toolStatus");
        int detail=tool.indexOf(" · ");
        return !tool.isEmpty()?(detail<0?tool:tool.substring(0,detail)):textLength>0?"Writing reply":"Thinking";
    }
    /** A copy of the approval the CLI is waiting for, or null. */
    synchronized JSONObject pendingApproval(){
        JSONObject approval=assistant.optJSONObject("approval");
        try{return approval==null?null:new JSONObject(approval.toString());}catch(JSONException invalid){return null;}
    }
    synchronized void flush(){
        if(!dirty||saveFailure!=null)return;
        try{
            StringBuilder text=new StringBuilder(textLength+parts.size()*2);
            String previous=null;
            for(Map.Entry<String,Part> entry:parts.entrySet()){
                Part part=entry.getValue();
                if(previous!=null&&!previous.equals(part.message))text.append("\n\n");
                text.append(part.text);previous=part.message;
            }
            assistant.put("text",text.toString());
            if(!prefs.edit().putString(key,history.toString()).commit())throw new IOException("Could not persist the live chat reply.");
            dirty=false;notify.run();
        }catch(JSONException failure){saveFailure=new IOException("Could not encode chat history.",failure);}
        catch(IOException failure){saveFailure=failure;}
    }
    synchronized boolean finish(int exit,String failure)throws IOException {
        checkSave();
        try{
            if(failure!=null&&!failure.isEmpty())setError(failure);
            if(exit!=0&&error.isEmpty())setError("The selected CLI stopped with exit "+exit+". Partial text is preserved.");
            assistant.put("status",error.isEmpty()?"complete":"error").remove("toolStatus");assistant.remove("approval");dirty=true;
            flush();checkSave();
            return error.isEmpty();
        }catch(JSONException invalid){throw new IOException("Could not finish chat history.",invalid);}
    }
    private void checkSave()throws IOException {if(saveFailure!=null)throw saveFailure;}
    private static String clip(String value,int limit){return value.length()>limit?value.substring(0,limit)+"…":value;}
    /** Two different replies can leave the same tree, even for identical edits. */
    static void undone(SharedPreferences prefs,String project,JSONObject result,SharedPreferences.Editor edit)throws JSONException {
        int restored=result.getJSONArray("restored").length();
        if(restored==0)return;
        JSONArray history=new JSONArray(prefs.getString(key(project),"[]"));
        for(int n=0;n<history.length();n++){
            JSONObject row=history.getJSONObject(n);
            if(!row.optString("id").equals(result.optString("messageId")))continue;
            JSONObject checkpoint=row.optJSONObject("checkpoint");
            if(checkpoint==null||!checkpoint.getString("before").equals(result.getString("before"))||
                !checkpoint.getString("after").equals(result.getString("after")))continue;
            checkpoint.put("undone",true).put("skipped",result.getJSONArray("skipped").length());
            edit.putString(key(project),history.toString());
            return;
        }
    }
}
