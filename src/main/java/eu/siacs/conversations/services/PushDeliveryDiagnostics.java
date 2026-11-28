package eu.siacs.conversations.services;

import android.content.Context;
import android.content.Intent;
import android.app.ActivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Bounded observation only. No network/polling, secrets, account IDs or message correlation. */
public final class PushDeliveryDiagnostics {
    public enum Event {
        PUSH_RECEIVED, PUSH_ACCEPTED, PUSH_REJECTED, PUSH_ACK_SENT,
        WAKE_PERSISTED, WAKE_STORAGE_ERROR, WAKE_START_REQUESTED, WAKE_START_DENIED,
        WAKE_START_ACCEPTED, WAKE_COALESCED, WAKE_RECOVERY, WAKE_SERVICE_ENTERED, WAKE_DEFERRED,
        XMPP_WAKE_CONFIRMED, WAKE_CONFIRM_STALE, WAKE_CONFIRM_STORAGE_ERROR,
        NOTIFICATION_CANDIDATE, NOTIFICATION_PUBLISHED, NOTIFICATION_SUPPRESSED,
        FGS_PROMOTED, FGS_PROMOTION_FAILED, XMPP_RECONNECT_REQUESTED
    }
    public enum Reason {
        NONE, TOKEN, TRUST, NOT_READY, REVOKED, PAYLOAD, READ, COMMIT, STORAGE, ACCOUNT_DISABLED,
        MALFORMED_INTENT, ANDROID_RESTRICTION, WORK_UNAVAILABLE, CRYPTO_LOCKED, SECRETS_UNAVAILABLE,
        NO_NETWORK, CONNECTING, IQ_TIMEOUT, IQ_ID, OLD_OWNER, NEWER_WAKE,
        SEND_FAILED, RETRIES_EXHAUSTED, RECEIPT_ONLY, PERMISSION, PRESENTATION, ANDROID_ACCEPTED,
        NETWORK_TRANSITION, WAITING_FOR_PING, PING_DEADLINE, OFFLINE
    }
    private static final int LIMIT=128;
    private static final Object LOCK=new Object();
    private static final String FILE="push_delivery_diagnostics_v1";
    private static final String SESSION=UUID.randomUUID().toString().substring(0,8);
    private static final ArrayDeque<String> rows=new ArrayDeque<>();
    private static final ScheduledExecutorService IO=Executors.newSingleThreadScheduledExecutor();
    private static boolean loaded,scheduled;
    private static boolean persistenceFailed;
    private PushDeliveryDiagnostics() {}

    public static final class WakeTrace {
        public final String owner;
        public final long version;
        public WakeTrace(String owner,long version){this.owner=owner;this.version=version;}
    }
    public static void putWakeTrace(Intent intent,String owner,long version){
        intent.putExtra("push_wake_owner",owner).putExtra("push_wake_version",version);
    }
    public static WakeTrace wakeTrace(Bundle extras){
        if(extras==null)return null;
        try{
            String owner=extras.getString("push_wake_owner");
            long version=extras.getLong("push_wake_version",0);
            return owner!=null && owner.matches("[A-Za-z0-9-]{1,80}") && version>0
                    ?new WakeTrace(owner,version):null;
        }catch(RuntimeException malformed){return null;}
    }
    public static void record(Context c,Event event,Reason reason,WakeTrace trace){
        record(c,event,reason,trace==null?"":trace.owner,trace==null?0:trace.version);
    }
    public static void record(Context c,Event event,Reason reason){record(c,event,reason,"",0);}
    public static void record(Context c,Event event,Reason reason,String owner,long version){
        // Capture system state now. The later flush must never query screen/Doze state.
        final String system=systemContext(c);
        final String attempt=owner==null || owner.isEmpty()?"-"
                :Integer.toHexString(owner.hashCode())+"_"+Long.toHexString(version);
        final String row=System.currentTimeMillis()+" +"+SystemClock.elapsedRealtime()+" "+SESSION
                +" "+event.name()+" "+reason.name()+" "+attempt+" "+system;
        synchronized(LOCK){rows.addLast(row);trim();if(scheduled)return;scheduled=true;}
        final Context app=c.getApplicationContext();
        try{IO.schedule(()->flush(app),750,TimeUnit.MILLISECONDS);}
        catch(RuntimeException unavailable){synchronized(LOCK){scheduled=false;persistenceFailed=true;}}
    }
    interface BooleanQuery { boolean get(); }
    private static char state(BooleanQuery query){
        try{return query.get()?'1':'0';}catch(RuntimeException unavailable){return '?';}
    }
    static String systemContext(Context c){
        PowerManager power=null;ActivityManager activity=null;
        try{power=(PowerManager)c.getSystemService(Context.POWER_SERVICE);}catch(RuntimeException unavailable){/* unknown */}
        try{activity=(ActivityManager)c.getSystemService(Context.ACTIVITY_SERVICE);}catch(RuntimeException unavailable){/* unknown */}
        final PowerManager pm=power;final ActivityManager am=activity;
        final char idle=Build.VERSION.SDK_INT>=23 && pm!=null?state(pm::isDeviceIdleMode):'?';
        final char interactive=Build.VERSION.SDK_INT>=20 && pm!=null?state(pm::isInteractive):'?';
        final char exempt=Build.VERSION.SDK_INT>=23 && pm!=null?state(()->pm.isIgnoringBatteryOptimizations(c.getPackageName())):'?';
        final char restricted=Build.VERSION.SDK_INT>=28 && am!=null?state(am::isBackgroundRestricted):'?';
        return "ctx="+idle+interactive+exempt+restricted;
    }
    static String normalizedRow(String line){
        String[] fields=line.split(" ");
        if((fields.length!=6 && fields.length!=7)
                || !line.matches("[0-9]{1,16} \\+[0-9]{1,16} [a-f0-9]{8} [A-Z_]+ [A-Z_]+ [a-f0-9_-]{1,48}( ctx=[01?]{4})?"))return null;
        try{Event.valueOf(fields[3]);Reason.valueOf(fields[4]);}
        catch(IllegalArgumentException malformed){return null;}
        return fields.length==6?line+" ctx=????":line;
    }
    private static void trim() { while(rows.size()>LIMIT) rows.removeFirst(); }
    private static void load(Context c) {
        synchronized(LOCK){if(loaded)return;}
        final List<String> previous=new ArrayList<>();
        try {
            String raw=c.getSharedPreferences(FILE,Context.MODE_PRIVATE).getString("rows","");
            for(String line:raw.split("\n")) {
                String normalized=normalizedRow(line);
                if(normalized!=null)previous.add(normalized);
            }
        } catch(RuntimeException unavailable){synchronized(LOCK){persistenceFailed=true;}}
        synchronized(LOCK){if(!loaded){previous.addAll(rows);rows.clear();for(String row:previous)rows.addLast(row);trim();loaded=true;}}
    }
    private static void flush(Context c) {
        load(c);final String snapshot;
        synchronized(LOCK){snapshot=String.join("\n",rows);scheduled=false;}
        try {
            boolean ok=c.getSharedPreferences(FILE,Context.MODE_PRIVATE).edit().putString("rows",snapshot).commit();
            synchronized(LOCK){persistenceFailed=!ok;}
        }catch(RuntimeException unavailable){synchronized(LOCK){persistenceFailed=true;}}
    }
    /** Read/format off MAIN. Caller marshals the result to its current View. */
    public static void readAsync(Context c, Consumer<String> callback) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            load(app);final List<String> copy;final boolean failed;
            synchronized(LOCK){copy=new ArrayList<>(rows);failed=persistenceFailed;}
            StringBuilder out=new StringBuilder();
            java.text.DateFormat date=new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS",Locale.ROOT);
            for(String row:copy){String[] parts=row.split(" ",2);out.append(date.format(new java.util.Date(Long.parseLong(parts[0])))).append(' ').append(parts[1]).append('\n');}
            if(failed)out.append("DIAGNOSTIC_STORAGE_UNAVAILABLE\n");
            callback.accept(out.toString());
        });
    }
}
