package dev.pocket.workbench;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Notification direct reply: sends the text as the next native chat turn, or reports why it was not sent. */
public final class ChatReplyReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent intent){
        String project=extra(intent,"project"),engine=extra(intent,"engine"),model=extra(intent,"model"),thinkingLevel=extra(intent,"thinkingLevel");
        if(project.isEmpty())return;
        Bundle results=RemoteInput.getResultsFromIntent(intent);
        CharSequence typed=results==null?null:results.getCharSequence(ChatNotifications.REPLY_KEY);
        String prompt=typed==null?"":typed.toString().trim();
        String failure=prompt.isEmpty()?"Empty reply":MainActivity.sendReply(context,project,engine,model,thinkingLevel,prompt);
        if(failure==null){AppLog.event("chat_reply_sent");ChatNotifications.replySent(context,project);}
        else{AppLog.event("chat_reply_refused");ChatNotifications.replyFailed(context,project,engine,model,thinkingLevel,failure);}
    }
    private static String extra(Intent intent,String key){String value=intent.getStringExtra(key);return value==null?"":value;}
}
