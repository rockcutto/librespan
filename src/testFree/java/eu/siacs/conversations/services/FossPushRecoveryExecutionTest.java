package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import androidx.work.ListenableWorker.Result;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** doWork delegates to this exact operation; no WorkerParameters construction or model. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushRecoveryExecutionTest {
    @Test public void readFailureRetriesAndExhaustionDoesNotClaimSuccess() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();f.store.acceptWake(r,100);
        FossPushStore unavailable=new FossPushStore(f.prefs,create->{throw new java.security.GeneralSecurityException("controlled");});
        assertEquals(Result.retry(),FossPushRecoveryWorker.recover(f.context,r.accountUuid,0,unavailable));
        assertEquals(Result.failure(),FossPushRecoveryWorker.recover(f.context,r.accountUuid,5,unavailable));assertTrue(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void deniedOrAcceptedStartNeverCompletesAPendingWake() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();f.store.acceptWake(r,100);FossPushReceptionTest.ContextSpy c=new FossPushReceptionTest.ContextSpy(f.context);c.deny=true;
        assertEquals(Result.retry(),FossPushRecoveryWorker.recover(c,r.accountUuid,0,f.other()));assertTrue(f.store.read(r.accountUuid).pendingWake);
        c.deny=false;assertEquals(Result.retry(),FossPushRecoveryWorker.recover(c,r.accountUuid,1,f.other()));assertTrue(f.store.read(r.accountUuid).pendingWake);
        assertEquals(Result.failure(),FossPushRecoveryWorker.recover(c,r.accountUuid,5,f.other()));f.store.acceptWake(r,200);
        assertEquals(Result.retry(),FossPushRecoveryWorker.recover(c,r.accountUuid,0,f.other()));
        f.store.confirmWake(r.accountUuid,r.generation,200);assertEquals(Result.success(),FossPushRecoveryWorker.recover(c,r.accountUuid,1,f.other()));
    }
    @Test public void obsoleteOwnerOrDisabledSubscriptionCannotStartService() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();FossPushStore.WakeReceipt old=f.store.acceptWake(r,100);FossPushReceptionTest.ContextSpy c=new FossPushReceptionTest.ContextSpy(f.context);
        FossPushStore.Record latest=f.store.read(r.accountUuid);latest.subscriptionOwner="new-owner";f.store.write(latest);
        assertEquals(Result.success(),FossPushRecoveryWorker.recover(c,r.accountUuid,old.owner,old.version,0,f.other()));assertEquals(0,c.starts);
        latest=f.store.read(r.accountUuid);latest.enabled=false;f.store.write(latest);assertEquals(Result.success(),FossPushRecoveryWorker.recover(c,r.accountUuid,latest.subscriptionOwner,100,0,f.other()));assertEquals(0,c.starts);assertTrue(f.store.read(r.accountUuid).pendingWake);
    }

}
