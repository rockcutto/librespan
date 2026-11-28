package eu.siacs.conversations.services;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.work.BackoffPolicy;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import eu.siacs.conversations.receiver.SystemEventReceiver;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** At most two independent recovery lanes/account. Pending work keeps its deadline/backoff. */
public final class FossPushRecoveryWorker extends Worker {
    private static final Object ADMISSION_LOCK=new Object();
    private static final ExecutorService ADMISSION=Executors.newSingleThreadExecutor();
    private static final String OWNER_TAG="foss-wake-owner-", VERSION_TAG="foss-wake-version-";
    public FossPushRecoveryWorker(@NonNull Context c,@NonNull WorkerParameters p){super(c,p);}
    static String laneName(String uuid,int lane){return "foss-push-recovery-"+uuid+"-lane-"+lane;}
    static String ownerTag(String owner){return OWNER_TAG+owner;}

    static void schedule(Context c,String uuid){
        if(uuid==null){
            // Control journal retains its own name and existing finite KEEP chain.
            WorkManager.getInstance(c).enqueueUniqueWork("foss-push-recovery-events",
                    ExistingWorkPolicy.KEEP,request("","",0));
            return;
        }
        Context app=c.getApplicationContext();
        ADMISSION.execute(()->{
            try{
                FossPushStore.Record r=new FossPushStore(app).read(uuid);
                if(r!=null && r.enabled && r.pendingWake) admit(app,new FossPushStore.WakeReceipt(r,true),false);
            }catch(FossPushStore.StorageException unavailable){
                PushDeliveryDiagnostics.record(app,PushDeliveryDiagnostics.Event.WAKE_STORAGE_ERROR,PushDeliveryDiagnostics.Reason.READ);
            }
        });
    }
    static void scheduleWake(Context c,FossPushStore.WakeReceipt receipt){
        Context app=c.getApplicationContext();
        // The connector runs on its receiving executor. Never wait for WorkManager's DB on MAIN.
        if(Looper.myLooper()==Looper.getMainLooper()) ADMISSION.execute(()->admit(app,receipt,true));
        else admit(app,receipt,true);
    }
    private static OneTimeWorkRequest request(String uuid,String owner,long version){
        OneTimeWorkRequest.Builder work=new OneTimeWorkRequest.Builder(FossPushRecoveryWorker.class)
                .setInputData(new Data.Builder().putString("uuid",uuid).putString("owner",owner)
                        .putLong("version",version).build())
                .setInitialDelay(10,TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS);
        if(!owner.isEmpty())work.addTag(ownerTag(owner)).addTag(VERSION_TAG+version);
        return work.build();
    }
    private static WorkInfo live(List<WorkInfo> infos){
        for(WorkInfo info:infos)if(!info.getState().isFinished())return info;
        return null;
    }
    private static long version(WorkInfo info){
        for(String tag:info.getTags())if(tag.startsWith(VERSION_TAG)){
            try{return Long.parseLong(tag.substring(VERSION_TAG.length()));}
            catch(NumberFormatException malformed){return -1;}
        }
        return -1;
    }
    private static boolean covers(WorkInfo info,FossPushStore.WakeReceipt receipt,boolean newWake){
        return info!=null && info.getTags().contains(ownerTag(receipt.owner))
                && (info.getState()==WorkInfo.State.ENQUEUED || info.getState()==WorkInfo.State.BLOCKED)
                && (!newWake || info.getRunAttemptCount()<5 || version(info)>=receipt.version);
    }
    private static <T>T await(java.util.concurrent.Future<T> future,long deadline)
            throws InterruptedException,ExecutionException,TimeoutException {
        long remaining=deadline-SystemClock.elapsedRealtime();
        if(remaining<=0)throw new TimeoutException("Recovery admission deadline");
        return future.get(remaining,TimeUnit.MILLISECONDS);
    }
    static boolean admit(Context c,FossPushStore.WakeReceipt receipt,boolean newWake){
        final long deadline=SystemClock.elapsedRealtime()+3000L;
        synchronized(ADMISSION_LOCK){
            try{
                WorkManager manager=WorkManager.getInstance(c);
                WorkInfo[] lanes={live(await(manager.getWorkInfosForUniqueWork(laneName(receipt.uuid,0)),deadline)),
                        live(await(manager.getWorkInfosForUniqueWork(laneName(receipt.uuid,1)),deadline))};
                // Snapshot is after durable acceptWake. Pending work schedules a future
                // attempt; the normal terminal-read window is RUNNING. WorkManager owns
                // cancellation/rescheduling and ignores retired attempts' terminal results.
                if(!covers(lanes[0],receipt,newWake) && !covers(lanes[1],receipt,newWake)){
                    int target=lanes[0]==null?0:lanes[1]==null?1:
                            !lanes[0].getTags().contains(ownerTag(receipt.owner))?0:
                            !lanes[1].getTags().contains(ownerTag(receipt.owner))?1:0;
                    // A RUNNING job may already have decided success/failure. An independent
                    // second lane survives its terminal result (no dependent APPEND chain).
                    // If both lanes run, replace only one. The next event sees queued work
                    // and leaves its original start time/backoff intact.
                    await(manager.enqueueUniqueWork(laneName(receipt.uuid,target),
                            lanes[target]==null?ExistingWorkPolicy.KEEP:ExistingWorkPolicy.REPLACE,
                            request(receipt.uuid,receipt.owner,receipt.version))
                            .getResult(),deadline);
                }
                // Upgrade migration: retire the old single-name job only after coverage exists.
                String legacy="foss-push-recovery-"+receipt.uuid;
                if(live(await(manager.getWorkInfosForUniqueWork(legacy),deadline))!=null)
                    await(manager.cancelUniqueWork(legacy).getResult(),deadline);
                return true;
            }catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();
            }catch(ExecutionException|TimeoutException|IllegalStateException unavailable){
                // The authenticated pendingWake remains durable. Normal startup still consumes it.
            }
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_DEFERRED,
                    PushDeliveryDiagnostics.Reason.WORK_UNAVAILABLE,receipt.owner,receipt.version);
            return false;
        }
    }
    @NonNull @Override public Result doWork(){
        if(isStopped())return Result.failure();
        Context c=getApplicationContext();
        return recover(c,getInputData().getString("uuid"),getInputData().getString("owner"),
                getInputData().getLong("version",0),getRunAttemptCount(),new FossPushStore(c));
    }
    static Result recover(Context c,String uuid,int attempt,FossPushStore store){
        return recover(c,uuid,"",0,attempt,store); // Legacy jobs/control journal.
    }
    static Result recover(Context c,String uuid,String expectedOwner,long expectedVersion,int attempt,FossPushStore store){
        boolean events=uuid==null || uuid.isEmpty();
        final FossPushStore.Record record;
        try{record=events?null:store.read(uuid);}
        catch(FossPushStore.StorageException storageFailure){
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_STORAGE_ERROR,PushDeliveryDiagnostics.Reason.READ,
                    expectedOwner,expectedVersion);
            return retryOrExhaust(c,attempt,expectedOwner,expectedVersion);
        }
        String owner=record==null?"":record.subscriptionOwner;
        long version=record==null?0:record.lastWake;
        PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_RECOVERY,PushDeliveryDiagnostics.Reason.NONE,owner,version);
        if(!events && expectedOwner!=null && !expectedOwner.isEmpty()
                && (!expectedOwner.equals(owner) || version<expectedVersion)){
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_CONFIRM_STALE,
                    PushDeliveryDiagnostics.Reason.OLD_OWNER,expectedOwner,expectedVersion);
            return Result.success();
        }
        if(events?!new FossPushEventJournal(c).hasPending():record==null || !record.enabled || !record.pendingWake)
            return Result.success();
        if(!events){
            // The second lane shares the same successful-start admission as the receiver;
            // concurrent jobs must not duplicate an already accepted local FGS request.
            FossPushWakeStarter.request(c,new FossPushStore.WakeReceipt(record,true));
            return retryOrExhaust(c,attempt,owner,version);
        }
        try{
            Intent intent=new Intent(c,XmppConnectionService.class);
            intent.setAction(events?XmppConnectionService.ACTION_FOSS_PUSH_DRAIN:XmppConnectionService.ACTION_FOSS_PUSH_WAKE);
            if(!events){intent.putExtra("push_account_uuid",uuid);PushDeliveryDiagnostics.putWakeTrace(intent,owner,version);}
            intent.putExtra(SystemEventReceiver.EXTRA_NEEDS_FOREGROUND_SERVICE,true);
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_START_REQUESTED,PushDeliveryDiagnostics.Reason.NONE,owner,version);
            ContextCompat.startForegroundService(c,intent);
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_START_ACCEPTED,PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED,owner,version);
        }catch(RuntimeException denied){
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_START_DENIED,
                    PushDeliveryDiagnostics.Reason.ANDROID_RESTRICTION,owner,version);
        }
        return retryOrExhaust(c,attempt,owner,version);
    }
    private static Result retryOrExhaust(Context c,int attempt,String owner,long version){
        if(attempt>=5){
            PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_DEFERRED,
                    PushDeliveryDiagnostics.Reason.RETRIES_EXHAUSTED,owner,version);
            return Result.failure();
        }
        return Result.retry();
    }
}
