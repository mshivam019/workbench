package dev.pocket.workbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/** Allow, Always or Deny from the approval notification, sent to the chat worker that asked. */
public final class ChatApprovalReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent intent){
        String project=extra(intent,"project"),engine=extra(intent,"engine"),turn=extra(intent,"turn"),request=extra(intent,"request"),decision=extra(intent,"decision");
        if(project.isEmpty()||turn.isEmpty()||request.isEmpty())return;
        PendingResult pending=goAsync();
        Context app=context.getApplicationContext();
        // Writing to the worker's stdin can block briefly; keep it off the main thread.
        new Thread(()->{
            try{
                boolean sent=NativeAgentSession.respond(project,engine,turn,request,decision);
                AppLog.event(sent?"chat_approval_notification":"chat_approval_stale");
                ChatNotifications.approvalAnswered(app,project);
                if(!sent)new android.os.Handler(android.os.Looper.getMainLooper()).post(()->Toast.makeText(app,"This approval is no longer pending.",Toast.LENGTH_SHORT).show());
            }finally{pending.finish();}
        },"workbench-approval-notification").start();
    }
    private static String extra(Intent intent,String key){String value=intent.getStringExtra(key);return value==null?"":value;}
}
