package dev.pocket.workbench;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.service.notification.StatusBarNotification;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * Native chat reply notifications: one per project (tag = project path). While a reply streams and the
 * activity is not in front, a silent ongoing note shows tool status; at the end it is replaced by a reply
 * preview with direct Reply, or removed when the activity is in front. Reply text is shown, never logged.
 */
final class ChatNotifications {
    static final String OPEN_CHAT="dev.pocket.workbench.OPEN_CHAT",REPLY_KEY="reply";
    private static final String LIVE_CHANNEL="chatLive",DONE_CHANNEL="chat",ASKED="notificationPermissionAsked";
    private static final String PROMOTED_EXTRA="android.requestPromotedOngoing";
    private static final int ID=2,APPROVAL_ID=3,PERMISSION_REQUEST=0x4e01,PREVIEW=120,ENDED_LIMIT=16;
    private static final Object LOCK=new Object();
    private static final Map<String,Live> LIVE=new HashMap<>();
    private static final LinkedHashSet<String> ENDED=new LinkedHashSet<>();
    private static volatile boolean foreground,channels;
    private static final class Live {
        final String project,engine;
        final long started=System.currentTimeMillis();
        String shown,approvalShown;
        Live(String project,String engine){this.project=project;this.engine=engine;}
    }

    /** Called from MainActivity onResume/onPause; live notes hide within one progress tick. */
    static void foreground(boolean visible){foreground=visible;}

    /** Removes live notes left by a process that died mid-reply; keeps this process's streaming notes. */
    static void recover(Context context){
        NotificationManager manager=manager(context);
        HashSet<String> live=new HashSet<>();
        synchronized(LOCK){for(Live entry:LIVE.values())live.add(entry.project);}
        for(StatusBarNotification note:manager.getActiveNotifications())
            if(note.getId()==ID&&note.getTag()!=null&&LIVE_CHANNEL.equals(note.getNotification().getChannelId())&&!live.contains(note.getTag()))
                manager.cancel(note.getTag(),ID);
    }

    /**
     * Scheduled once per second while a chat turn runs; posts only when the status text changes.
     * Never throws: a failing tick must not cancel the scheduled task.
     */
    static void progress(Context context,String jobId,String project,String engine,ChatStore chat){
        try{
            String status=chat.liveStatus();
            org.json.JSONObject approval=chat.pendingApproval();
            synchronized(LOCK){
                if(ENDED.contains(jobId))return;
                Live live=LIVE.get(jobId);
                if(live==null){live=new Live(project,engine);LIVE.put(jobId,live);}
                NotificationManager manager=manager(context);
                String requestId=approval==null||foreground?null:approval.optString("requestId");
                if(requestId==null&&live.approvalShown!=null){manager.cancel(project,APPROVAL_ID);live.approvalShown=null;}
                else if(requestId!=null&&!requestId.equals(live.approvalShown)){
                    manager.notify(project,APPROVAL_ID,approvalNotification(context,live,jobId,approval));
                    live.approvalShown=requestId;
                }
                if(foreground){
                    if(live.shown!=null){manager.cancel(project,ID);live.shown=null;}
                    return;
                }
                if(status.equals(live.shown))return;
                manager.notify(project,ID,liveNotification(context,live,status));
                live.shown=status;
            }
        }catch(RuntimeException failure){AppLog.failure("chat_progress_failed",failure);}
    }

    /** Called once after the chat job's journal and history are final. */
    static void completed(Context context,String jobId){
        synchronized(LOCK){
            LIVE.remove(jobId);ENDED.add(jobId);
            for(Iterator<String> old=ENDED.iterator();ENDED.size()>ENDED_LIMIT;){old.next();old.remove();}
        }
        try{
            JSONObject job=new JobJournal(context).info(jobId);
            String project=job.getString("project"),engine=job.optString("engine");
            NotificationManager manager=manager(context);
            manager.cancel(project,APPROVAL_ID);
            if(foreground){manager.cancel(project,ID);return;}
            JSONObject row=null;
            JSONArray history=new JSONArray(context.getSharedPreferences(RuntimeService.PREFS,0).getString(ChatStore.key(project),"[]"));
            for(int n=history.length()-1;n>=0&&row==null;n--){
                JSONObject candidate=history.optJSONObject(n);
                if(candidate!=null&&(jobId+":assistant").equals(candidate.optString("id")))row=candidate;
            }
            String error=row==null?job.optString("failure"):row.optString("error"),text=row==null?"":row.optString("text");
            boolean failed=!error.isEmpty()||job.optInt("exit",-1)!=0;
            String body=preview(!error.isEmpty()?error:text);
            if(body.isEmpty())body=failed?"Reply failed":"Reply finished";
            manager.notify(project,ID,doneNotification(context,project,engine,job.optString("model"),job.optString("thinkingLevel"),body,failed?"Reply failed":"Reply ready",true));
        }catch(Exception failure){AppLog.event("chat_notification_failed");}
    }

    /** Direct reply accepted: clear the note unless the new turn already shows its live note. */
    static void replySent(Context context,String project){
        synchronized(LOCK){for(Live live:LIVE.values())if(project.equals(live.project)&&live.shown!=null)return;}
        manager(context).cancel(project,ID);
    }

    /** Direct reply refused: replace the note with the reason and keep Reply for a retry. Nothing is queued. */
    static void replyFailed(Context context,String project,String engine,String model,String thinkingLevel,String reason){
        manager(context).notify(project,ID,doneNotification(context,project,engine,model,thinkingLevel,"Not sent: "+reason,"Reply not sent",false));
    }

    /**
     * Handles a notification tap: opens that project's Chat tab with the replying CLI selected.
     * The intent is replaced so activity recreation does not reopen it.
     */
    static boolean open(Activity activity,SharedPreferences prefs,Intent intent){
        if(intent==null||!OPEN_CHAT.equals(intent.getAction())||(intent.getFlags()&Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)!=0)return false;
        activity.setIntent(new Intent(activity,MainActivity.class).setAction(Intent.ACTION_MAIN));
        String project=intent.getStringExtra("project"),engine=intent.getStringExtra("engine");
        if(project==null||project.isEmpty())return false;
        SharedPreferences.Editor edit=prefs.edit().putString("project",project).putString("tab","Chat");
        if(engine!=null&&!engine.isEmpty())edit.putString("engine:"+project,engine);
        edit.apply();
        manager(activity).cancel(project,ID);
        return true;
    }

    /** Asks for POST_NOTIFICATIONS once, the first time a native chat message is sent. */
    static void requestPermission(Activity activity){
        if(Build.VERSION.SDK_INT<33||activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)return;
        SharedPreferences prefs=activity.getSharedPreferences(RuntimeService.PREFS,0);
        if(prefs.getBoolean(ASKED,false))return;
        prefs.edit().putBoolean(ASKED,true).apply();
        activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},PERMISSION_REQUEST);
    }

    private static NotificationManager manager(Context context){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        if(!channels){
            manager.createNotificationChannel(new NotificationChannel(LIVE_CHANNEL,"Chat reply in progress",NotificationManager.IMPORTANCE_LOW));
            manager.createNotificationChannel(new NotificationChannel(DONE_CHANNEL,"Chat replies",NotificationManager.IMPORTANCE_DEFAULT));
            channels=true;
        }
        return manager;
    }
    private static Notification liveNotification(Context context,Live live,String status){
        Notification.Builder builder=new Notification.Builder(context,LIVE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(name(live.project)).setContentText(status)
            .setSubText(engineName(live.engine)).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
            .setWhen(live.started).setShowWhen(true).setUsesChronometer(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(openIntent(context,live.project,live.engine));
        if(Build.VERSION.SDK_INT>=36){
            builder.setStyle(new Notification.ProgressStyle().setProgressIndeterminate(true)).setShortCriticalText(engineName(live.engine));
            android.os.Bundle extras=new android.os.Bundle();extras.putBoolean(PROMOTED_EXTRA,true);builder.addExtras(extras);
        }else builder.setProgress(0,0,true);
        return builder.build();
    }
    /** Asks for an agent's tool approval from outside the app. Allow needs the phone unlocked. */
    private static Notification approvalNotification(Context context,Live live,String jobId,org.json.JSONObject approval){
        String title=approval.optString("title","Allow this action?"),detail=approval.optString("detail");
        Notification publicVersion=new Notification.Builder(context,DONE_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Workbench").setContentText("An agent is waiting for approval").build();
        Notification.Builder builder=new Notification.Builder(context,DONE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert).setContentTitle(title).setContentText(detail)
            .setStyle(new Notification.BigTextStyle().bigText(detail)).setSubText(name(live.project)+" · "+engineName(live.engine))
            .setCategory(Notification.CATEGORY_REMINDER).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
            .setContentIntent(openIntent(context,live.project,live.engine));
        String requestId=approval.optString("requestId");
        builder.addAction(approvalAction(context,live,jobId,requestId,"deny","Deny"));
        if(approval.optBoolean("session",true))builder.addAction(approvalAction(context,live,jobId,requestId,"always","Always"));
        builder.addAction(approvalAction(context,live,jobId,requestId,"allow","Allow"));
        return builder.build();
    }
    private static Notification.Action approvalAction(Context context,Live live,String jobId,String requestId,String decision,String label){
        Intent intent=new Intent(context,ChatApprovalReceiver.class)
            .setData(new Uri.Builder().scheme("workbench").authority("approval").appendPath(jobId).appendPath(requestId).appendPath(decision).build())
            .putExtra("project",live.project).putExtra("engine",live.engine).putExtra("turn",jobId).putExtra("request",requestId).putExtra("decision",decision);
        PendingIntent pending=PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action.Builder action=new Notification.Action.Builder(Icon.createWithResource(context,android.R.drawable.ic_menu_send),label,pending);
        // Granting a command or edit from the lock screen would let anyone holding the phone approve it.
        if(Build.VERSION.SDK_INT>=31&&!decision.equals("deny"))action.setAuthenticationRequired(true);
        return action.build();
    }
    static void approvalAnswered(Context context,String project){manager(context).cancel(project,APPROVAL_ID);}
    private static Notification doneNotification(Context context,String project,String engine,String model,String thinkingLevel,String body,String publicText,boolean alert){
        Notification publicVersion=new Notification.Builder(context,DONE_CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Workbench").setContentText(publicText).build();
        return new Notification.Builder(context,DONE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(name(project)).setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body)).setSubText(engineName(engine))
            .setAutoCancel(true).setOnlyAlertOnce(!alert).setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
            .setContentIntent(openIntent(context,project,engine))
            .addAction(replyAction(context,project,engine,model,thinkingLevel)).build();
    }
    private static Uri uri(String project){return new Uri.Builder().scheme("workbench").authority("chat").appendQueryParameter("project",project).build();}
    private static PendingIntent openIntent(Context context,String project,String engine){
        Intent intent=new Intent(context,MainActivity.class).setAction(OPEN_CHAT).setData(uri(project))
            .putExtra("project",project).putExtra("engine",engine).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(context,0,intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private static Notification.Action replyAction(Context context,String project,String engine,String model,String thinkingLevel){
        Intent intent=new Intent(context,ChatReplyReceiver.class).setData(uri(project)).putExtra("project",project)
            .putExtra("engine",engine).putExtra("model",model).putExtra("thinkingLevel",thinkingLevel);
        // RemoteInput fills the intent, so it must be mutable; the explicit component keeps it private.
        int flags=PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=31?PendingIntent.FLAG_MUTABLE:0);
        PendingIntent pending=PendingIntent.getBroadcast(context,0,intent,flags);
        return new Notification.Action.Builder(Icon.createWithResource(context,android.R.drawable.ic_menu_send),"Reply",pending)
            .addRemoteInput(new RemoteInput.Builder(REPLY_KEY).setLabel("Reply").build())
            .setAllowGeneratedReplies(false).setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).build();
    }
    private static String name(String project){
        String trimmed=project.endsWith("/")&&project.length()>1?project.substring(0,project.length()-1):project;
        String name=trimmed.substring(trimmed.lastIndexOf('/')+1);
        return name.isEmpty()?project:name;
    }
    private static String engineName(String engine){
        switch(engine){
            case "opencode":return "OpenCode";
            case "codex":return "Codex";
            case "claude":return "Claude Code";
            case "gemini":return "Antigravity";
            default:return engine;
        }
    }
    /** First ~120 characters on one line, with common Markdown markers dropped. */
    static String preview(String text){
        String flat=text.replaceAll("```[^\\n]*","").replaceAll("(?m)^\\s{0,3}(#{1,6}|>|[-*+])\\s+","").replace("**","").replace("`","").replaceAll("\\s+"," ").trim();
        if(flat.length()<=PREVIEW)return flat;
        int end=PREVIEW-1;
        if(Character.isHighSurrogate(flat.charAt(end-1)))end--;
        return flat.substring(0,end).trim()+"…";
    }
    private ChatNotifications(){}
}
