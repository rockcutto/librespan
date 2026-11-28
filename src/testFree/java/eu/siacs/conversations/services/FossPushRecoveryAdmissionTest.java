package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import android.content.Context;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.ListenableWorker.Result;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

/** Actual enqueueUniqueWork + durable WorkInfo DB. Terminal transitions are controlled,
 * not a model registry; the Android scheduler/Doze itself is not executed by this test. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class FossPushRecoveryAdmissionTest {
    static <T>T background(Callable<T> action)throws Exception{ExecutorService executor=Executors.newSingleThreadExecutor();try{return executor.submit(action).get(5,TimeUnit.SECONDS);}finally{executor.shutdownNow();}}
    static void state(WorkManager manager,UUID id,WorkInfo.State state)throws Exception{
        // WorkSpecDao's setState is Java(varargs) or Kotlin(single ID) across WorkManager
        // releases. Reflection keeps the fixture independent of this internal ABI.
        background(()->{
            Object db=manager.getClass().getMethod("getWorkDatabase").invoke(manager);
            Object dao=db.getClass().getMethod("workSpecDao").invoke(db);
            for(Method m:dao.getClass().getMethods())if(m.getName().equals("setState") && m.getParameterCount()==2 && m.getParameterTypes()[0]==WorkInfo.State.class){
                m.setAccessible(true);Object ids=m.getParameterTypes()[1].isArray()?new String[]{id.toString()}:id.toString();m.invoke(dao,state,ids);return null;
            }
            throw new AssertionError("No WorkSpecDao.setState signature");
        });
    }
    static List<WorkInfo> live(WorkManager manager,String uuid)throws Exception{
        List<WorkInfo> result=new ArrayList<>();
        for(int lane=0;lane<2;lane++)for(WorkInfo info:manager.getWorkInfosForUniqueWork(FossPushRecoveryWorker.laneName(uuid,lane)).get(5,TimeUnit.SECONDS))if(!info.getState().isFinished())result.add(info);
        return result;
    }
    static void admit(Context c,FossPushStore.WakeReceipt receipt)throws Exception{assertTrue(background(()->FossPushRecoveryWorker.admit(c,receipt,true)));}
    static void cleanup(WorkManager manager,String uuid)throws Exception{for(int lane=0;lane<2;lane++)manager.cancelUniqueWork(FossPushRecoveryWorker.laneName(uuid,lane)).getResult().get(5,TimeUnit.SECONDS);}
    @Test public void burstKeepsPendingWorkDeadlineAndAdmitsAfterFinishedBudget()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);WorkManager manager=WorkManager.getInstance(f.context);FossPushStore.Record r=f.ready("recovery-"+UUID.randomUUID());
        try{
            admit(f.context,f.store.acceptWake(r,100));List<WorkInfo> first=live(manager,r.accountUuid);assertEquals(1,first.size());UUID old=first.get(0).getId();long deadline=first.get(0).getNextScheduleTimeMillis();
            for(int i=0;i<20;i++)admit(f.context,f.other().acceptWake(r,101+i));
            List<WorkInfo> burst=live(manager,r.accountUuid);assertEquals(1,burst.size());assertEquals(old,burst.get(0).getId());assertEquals(deadline,burst.get(0).getNextScheduleTimeMillis());assertEquals(WorkInfo.State.ENQUEUED,burst.get(0).getState());
            assertEquals(Result.failure(),FossPushRecoveryWorker.recover(f.context,r.accountUuid,r.subscriptionOwner,100,5,f.store));state(manager,old,WorkInfo.State.FAILED);
            admit(f.context,f.store.acceptWake(r,200));List<WorkInfo> after=live(manager,r.accountUuid);assertEquals(1,after.size());assertNotEquals(old,after.get(0).getId());assertEquals(0,after.get(0).getRunAttemptCount());assertTrue(f.other().read(r.accountUuid).pendingWake);
        }finally{cleanup(manager,r.accountUuid);}
    }
    @Test public void wakeAfterLastWorkerReadHasIndependentDurableSuccessor()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);WorkManager manager=WorkManager.getInstance(f.context);FossPushStore.Record r=f.ready("finish-"+UUID.randomUUID());FossPushStore.WakeReceipt oldWake=f.store.acceptWake(r,100);admit(f.context,oldWake);UUID old=live(manager,r.accountUuid).get(0).getId();f.store.confirmWake(r.accountUuid,r.generation,100);state(manager,old,WorkInfo.State.RUNNING);
        CountDownLatch lastRead=new CountDownLatch(1),mayFinish=new CountDownLatch(1);ExecutorService worker=Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<?> finishing=worker.submit(()->{try{assertEquals(Result.success(),FossPushRecoveryWorker.recover(f.context,r.accountUuid,r.subscriptionOwner,100,0,f.other()));lastRead.countDown();assertTrue(mayFinish.await(3,TimeUnit.SECONDS));state(manager,old,WorkInfo.State.SUCCEEDED);}catch(Exception e){throw new AssertionError(e);}});
        try{
            assertTrue(lastRead.await(3,TimeUnit.SECONDS));admit(f.context,f.other().acceptWake(r,101));assertEquals(2,live(manager,r.accountUuid).size());mayFinish.countDown();finishing.get(5,TimeUnit.SECONDS);
            List<WorkInfo> surviving=live(WorkManager.getInstance(f.context),r.accountUuid);assertEquals(1,surviving.size());assertNotEquals(old,surviving.get(0).getId());assertEquals(WorkInfo.State.ENQUEUED,surviving.get(0).getState());assertTrue(f.other().read(r.accountUuid).pendingWake);
        }finally{mayFinish.countDown();worker.shutdownNow();cleanup(manager,r.accountUuid);}
    }
    @Test public void twoRunningLanesStayBoundedAndFollowingBurstDoesNotReplaceQueuedLane()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);WorkManager manager=WorkManager.getInstance(f.context);FossPushStore.Record r=f.ready("both-"+UUID.randomUUID());
        try{
            admit(f.context,f.store.acceptWake(r,100));state(manager,live(manager,r.accountUuid).get(0).getId(),WorkInfo.State.RUNNING);
            admit(f.context,f.store.acceptWake(r,101));for(WorkInfo info:live(manager,r.accountUuid))state(manager,info.getId(),WorkInfo.State.RUNNING);
            admit(f.context,f.store.acceptWake(r,102));List<WorkInfo> lanes=live(manager,r.accountUuid);assertEquals(2,lanes.size());WorkInfo queued=null;for(WorkInfo info:lanes)if(info.getState()==WorkInfo.State.ENQUEUED)queued=info;assertNotNull(queued);UUID keeper=queued.getId();long deadline=queued.getNextScheduleTimeMillis();
            for(int i=0;i<20;i++){admit(f.context,f.store.acceptWake(r,103+i));assertTrue(live(manager,r.accountUuid).size()<=2);}
            WorkInfo retained=manager.getWorkInfoById(keeper).get(5,TimeUnit.SECONDS);assertEquals(WorkInfo.State.ENQUEUED,retained.getState());assertEquals(deadline,retained.getNextScheduleTimeMillis());
        }finally{cleanup(manager,r.accountUuid);}
    }
    @Test public void changedSubscriptionDoesNotReuseAnotherOwnersQueuedWork()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);WorkManager manager=WorkManager.getInstance(f.context);FossPushStore.Record r=f.ready("owner-"+UUID.randomUUID());
        try{
            admit(f.context,f.store.acceptWake(r,100));FossPushStore.Record replacement=f.store.read(r.accountUuid);replacement.subscriptionOwner="new-owner";replacement.generation="new-generation";replacement.confirmedGeneration=replacement.generation;f.store.write(replacement);FossPushStore.WakeReceipt receipt=f.store.acceptWake(replacement,101);admit(f.context,receipt);
            boolean covered=false;for(WorkInfo info:live(manager,r.accountUuid))if(info.getTags().contains(FossPushRecoveryWorker.ownerTag(receipt.owner)))covered=true;assertTrue(covered);assertTrue(live(manager,r.accountUuid).size()<=2);
        }finally{cleanup(manager,r.accountUuid);}
    }
}
