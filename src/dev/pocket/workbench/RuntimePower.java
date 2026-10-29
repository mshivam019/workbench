package dev.pocket.workbench;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.LinkedHashMap;
import java.util.Map;

/** CPU ownership follows an explicit foreground-service lifetime, never a screen. */
public final class RuntimePower {
    private static final Map<String,RuntimePower> owners=new LinkedHashMap<>();
    private static final String PREFS="runtime-power";
    private final Context context;
    private final String ownerTag;
    private volatile PowerManager.WakeLock lock;
    private volatile boolean requested;

    public RuntimePower(Context context,String ownerTag){
        this.context=context.getApplicationContext();this.ownerTag=ownerTag;
        synchronized(owners){owners.put(ownerTag,this);}
    }
    public synchronized boolean acquire(){
        requested=true;
        try{
            if(lock!=null&&lock.isHeld())return true;
            if(lock==null){
                PowerManager manager=context.getSystemService(PowerManager.class);
                if(manager==null)throw new IllegalStateException("Power manager unavailable");
                lock=manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Workbench:"+ownerTag);
                lock.setReferenceCounted(false);
            }
            if(!lock.isHeld())lock.acquire();
            if(!lock.isHeld())throw new IllegalStateException("CPU wake lock was not acquired");
            context.getSharedPreferences(PREFS,0).edit().remove("error:"+ownerTag).apply();
            return true;
        }catch(RuntimeException failure){recordFailure("Could not acquire CPU wake lock",failure);return false;}
    }
    public synchronized void release(){
        requested=false;
        try{if(lock!=null&&lock.isHeld())lock.release();}
        catch(RuntimeException failure){recordFailure("Could not release CPU wake lock",failure);}
    }
    private void recordFailure(String operation,RuntimeException failure){
        // Only fixed lifecycle metadata belongs here, never commands or user output.
        context.getSharedPreferences(PREFS,0).edit().putString("error:"+ownerTag,operation+" ("+failure.getClass().getSimpleName()+").").apply();
        AppLog.event("runtime_power_"+ownerTag+"_failed");
    }
    public static JSONObject state(Context context){
        JSONObject value=new JSONObject();
        try{
            JSONArray live=new JSONArray();int held=0,requested=0;
            synchronized(owners){
                for(RuntimePower owner:owners.values()){
                    boolean owns=owner.lock!=null&&owner.lock.isHeld();
                    if(owns)held++;if(owner.requested)requested++;
                    live.put(new JSONObject().put("owner",owner.ownerTag).put("requested",owner.requested).put("held",owns));
                }
            }
            value.put("owners",live).put("heldLocks",held).put("requestedOwners",requested);
            SharedPreferences stored=context.getSharedPreferences(PREFS,0);
            JSONArray errors=new JSONArray();
            for(Map.Entry<String,?> entry:stored.getAll().entrySet())if(entry.getKey().startsWith("error:"))
                errors.put(entry.getKey().substring(6)+": "+entry.getValue());
            value.put("errors",errors);
            PowerManager manager=context.getSystemService(PowerManager.class);
            if(manager==null)value.put("batteryOptimizationIgnored",JSONObject.NULL).put("powerStateError","Power manager unavailable.");
            else{
                value.put("batteryOptimizationIgnored",manager.isIgnoringBatteryOptimizations(context.getPackageName()));
                value.put("deviceIdle",manager.isDeviceIdleMode()).put("powerSaveMode",manager.isPowerSaveMode());
            }
            NotificationManager notifications=context.getSystemService(NotificationManager.class);
            if(notifications==null)value.put("notificationsEnabled",JSONObject.NULL);
            else{
                value.put("notificationsEnabled",notifications.areNotificationsEnabled());
                NotificationChannel runtime=notifications.getNotificationChannel("runtime"),ssh=notifications.getNotificationChannel("ssh");
                value.put("runtimeChannelEnabled",runtime==null?JSONObject.NULL:runtime.getImportance()!=NotificationManager.IMPORTANCE_NONE);
                value.put("sshChannelEnabled",ssh==null?JSONObject.NULL:ssh.getImportance()!=NotificationManager.IMPORTANCE_NONE);
            }
        }catch(RuntimeException|JSONException failure){
            try{value.put("powerStateError","Could not read power state ("+failure.getClass().getSimpleName()+").");}catch(JSONException ignored){}
        }
        return value;
    }
    public static String statusText(Context context){
        JSONObject value=state(context);
        String battery=value.isNull("batteryOptimizationIgnored")?"unknown":value.optBoolean("batteryOptimizationIgnored")?"not optimized":"optimized";
        String notifications=value.isNull("notificationsEnabled")?"unknown":value.optBoolean("notificationsEnabled")?"allowed":"blocked";
        StringBuilder text=new StringBuilder("Battery: ").append(battery).append(". Notifications: ").append(notifications).append('.');
        int requested=value.optInt("requestedOwners"),held=value.optInt("heldLocks");
        if(!value.has("heldLocks"))text.append(" CPU wake lock state is unknown.");
        else if(requested>0)text.append(" CPU wake locks: ").append(held).append(" held / ").append(requested).append(" requested.");
        else text.append(held>0?" Warning: CPU wake lock remains held while idle.":" No active CPU wake lock.");
        if(Boolean.FALSE.equals(value.opt("runtimeChannelEnabled")))text.append(" Runtime notifications are disabled.");
        if(Boolean.FALSE.equals(value.opt("sshChannelEnabled")))text.append(" SSH notifications are disabled.");
        JSONArray errors=value.optJSONArray("errors");
        if(errors!=null)for(int n=0;n<errors.length();n++)text.append('\n').append(errors.optString(n));
        if(value.has("powerStateError"))text.append('\n').append(value.optString("powerStateError"));
        return text.toString();
    }
    public static void showSettings(Activity activity){
        new AlertDialog.Builder(activity).setTitle("Background runtime")
            .setMessage(statusText(activity)+"\n\nActive commands and terminals request a CPU wake lock without keeping the display on. Idle resident CLI workers keep their foreground service, but do not hold a CPU wake lock. If Workbench is optimized, Android Doze can still pause CPU and network access. In battery settings, choose All apps, then Workbench, to change optimization yourself.\n\nThis uses more battery. No setting prevents force-stop, Android's Stop action, memory pressure, or manufacturer restrictions. Commands and the SSH server are never restarted automatically. Removing the app from Recents does not request local-job shutdown, but stops the explicit SSH server.")
            .setPositiveButton("Battery settings",(dialog,which)->openSettings(activity,new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)))
            .setNeutralButton("Notifications",(dialog,which)->openSettings(activity,new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,activity.getPackageName())))
            .setNegativeButton("Close",null).show();
    }
    private static void openSettings(Activity activity,Intent intent){
        try{activity.startActivity(intent);}
        catch(RuntimeException unavailable){
            new AlertDialog.Builder(activity).setTitle("Settings unavailable")
                .setMessage("This device could not open that settings page. No setting was changed. Open Workbench's App info to review battery and notification controls.")
                .setPositiveButton("App info",(dialog,which)->{
                    try{activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+activity.getPackageName())));}
                    catch(RuntimeException failure){new AlertDialog.Builder(activity).setMessage("App info is unavailable. Open system Settings manually; no setting was changed.").setPositiveButton("OK",null).show();}
                }).setNegativeButton("Close",null).show();
        }
    }
}
