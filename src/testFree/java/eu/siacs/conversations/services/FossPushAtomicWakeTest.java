package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class, manifest=Config.NONE, sdk=28)
public class FossPushAtomicWakeTest {
    @Test public void confirmationIsDurableAndIdempotentAcrossInstances() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture(); FossPushStore.Record r=f.ready();
        FossPushStore.WakeReceipt wake=f.store.acceptWake(r,100);
        assertEquals(FossPushStore.WakeConfirmation.CONFIRMED,f.other().confirmWake(r.accountUuid,r.generation,wake.version));
        assertFalse(f.other().read(r.accountUuid).pendingWake); int writes=f.commits.get();
        assertEquals(FossPushStore.WakeConfirmation.ALREADY_CONFIRMED,f.store.confirmWake(r.accountUuid,r.generation,wake.version));
        assertEquals(writes,f.commits.get());
    }
    @Test public void newerWakeWinsWithControlledCrossInstanceOrdering() throws Exception {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture(); FossPushStore.Record r=f.ready();
        FossPushStore.WakeReceipt first=f.store.acceptWake(r,100);
        CountDownLatch mayWrite=new CountDownLatch(1),written=new CountDownLatch(1);
        AtomicReference<Throwable> failure=new AtomicReference<>();
        Thread receiver=new Thread(()->{try{assertTrue(mayWrite.await(2,TimeUnit.SECONDS));f.other().acceptWake(r,101);}catch(Throwable e){failure.set(e);}finally{written.countDown();}});
        receiver.start(); mayWrite.countDown(); assertTrue(written.await(2,TimeUnit.SECONDS)); receiver.join(2000); assertNull(failure.get());
        assertEquals(FossPushStore.WakeConfirmation.NEWER_WAKE_PENDING,f.store.confirmWake(r.accountUuid,r.generation,first.version));
        assertTrue(f.other().read(r.accountUuid).pendingWake); assertEquals(101,f.store.read(r.accountUuid).lastWake);
    }
    @Test public void unrelatedLifecycleChangeSurvivesConfirmation() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture(); FossPushStore.Record r=f.ready();
        FossPushStore.WakeReceipt wake=f.store.acceptWake(r,100);
        FossPushStore.Record latest=f.other().read(r.accountUuid); latest.attempts=2; f.other().write(latest);
        assertEquals(FossPushStore.WakeConfirmation.CONFIRMED,f.store.confirmWake(r.accountUuid,r.generation,wake.version));
        assertEquals(2,f.store.read(r.accountUuid).attempts);
    }
    @Test public void lifecycleMergePreservesOnlyConcurrentWakeAndCasStaysStrict() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture(); FossPushStore.Record r=f.ready();
        FossPushStore.Record lifecycle=f.store.read(r.accountUuid),stale=f.store.read(r.accountUuid);
        f.other().acceptWake(r,100); lifecycle.phase="connecting"; f.store.writeLifecycle(lifecycle);
        assertTrue(f.other().read(r.accountUuid).pendingWake); assertEquals(100,f.store.read(r.accountUuid).lastWake);
        try{f.store.write(stale);fail("CAS must reject");}catch(FossPushStore.StorageException expected){}
        FossPushStore.Record another=f.store.read(r.accountUuid),changed=f.other().read(r.accountUuid);
        changed.attempts=2; f.other().write(changed); another.phase="enabling";
        try{f.store.writeLifecycle(another);fail("non-wake conflict must reject");}catch(FossPushStore.StorageException expected){}
        assertEquals(2,f.store.read(r.accountUuid).attempts);
    }
    @Test public void generationChangeCannotBeConfirmedByOldOwner() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture(); FossPushStore.Record r=f.ready(); f.store.acceptWake(r,100);
        FossPushStore.Record latest=f.store.read(r.accountUuid);latest.generation="replacement";f.store.write(latest);
        assertEquals(FossPushStore.WakeConfirmation.STALE,f.other().confirmWake(r.accountUuid,r.generation,100));
        assertTrue(f.store.read(r.accountUuid).pendingWake);assertNull(f.store.acceptWake(r,101));
    }
    @Test public void failedCommitCannotBecomeFalseAlreadyConfirmed() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();f.store.acceptWake(r,100);
        f.failures.set(2); // failure + failed restoration, both change the in-memory preferences.
        assertEquals(FossPushStore.WakeConfirmation.STORAGE_ERROR,f.other().confirmWake(r.accountUuid,r.generation,100));
        assertTrue(f.store.read(r.accountUuid).pendingWake); // first read repairs durability, then decrypts.
        assertEquals(FossPushStore.WakeConfirmation.CONFIRMED,f.store.confirmWake(r.accountUuid,r.generation,100));
    }
    @Test public void keyFailureIsStorageErrorAndDoesNotConfirm() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();f.store.acceptWake(r,100);
        FossPushStore unavailable=new FossPushStore(f.prefs,create->{throw new java.security.GeneralSecurityException("controlled");});
        assertEquals(FossPushStore.WakeConfirmation.STORAGE_ERROR,unavailable.confirmWake(r.accountUuid,r.generation,100));
        assertTrue(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void callbackStorageFailureTimeoutAndWrongIdNeverEscapeOrConfirm() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());
        f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();PushManagementService manager=new PushManagementService(service,f.store);
        manager.confirmPendingWake(account);service.callbacks.get(0).accept(new Iq(Iq.Type.TIMEOUT));assertTrue(f.store.read(r.accountUuid).pendingWake);
        manager.confirmPendingWake(account);Iq wrong=new Iq(Iq.Type.RESULT);wrong.setId("wrong");service.callbacks.get(1).accept(wrong);assertTrue(f.store.read(r.accountUuid).pendingWake);
        manager.confirmPendingWake(account);f.failures.set(1);service.callbacks.get(2).accept(service.result(2));assertTrue(f.store.read(r.accountUuid).pendingWake);
        manager.confirmPendingWake(account);service.callbacks.get(3).accept(service.result(3));assertFalse(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void oldCallbackCannotRemoveReplacementPingAndSendFailureReleasesOwner() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());
        f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();PushManagementService manager=new PushManagementService(service,f.store);
        manager.confirmPendingWake(account);FossPushStore.Record replacement=f.store.read(r.accountUuid);replacement.generation="g2";replacement.confirmedGeneration="g2";f.store.write(replacement);
        manager.confirmPendingWake(account);assertEquals(2,service.requests.size());service.callbacks.get(0).accept(service.result(0));manager.confirmPendingWake(account);assertEquals(2,service.requests.size());
        service.callbacks.get(1).accept(service.result(1));assertFalse(f.store.read(r.accountUuid).pendingWake);
        f.store.acceptWake(replacement,200);service.sendFailure=true;manager.confirmPendingWake(account);service.sendFailure=false;manager.confirmPendingWake(account);assertEquals(3,service.requests.size());
    }
    @Test public void confirmedRegistrationWorksThroughTechnicalPhasesButNotRevocation() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();
        for(String phase:new String[]{"connected","connecting","enabling"}){r=f.store.read(r.accountUuid);r.phase=phase;f.store.write(r);assertTrue(FossPushStore.deliveryReady(f.other().read(r.accountUuid)));assertNotNull(f.other().acceptWake(r,100));}
        r=f.store.read(r.accountUuid);r.confirmedGeneration="";f.store.write(r);assertFalse(FossPushStore.deliveryReady(r));assertNull(f.store.acceptWake(r,200));
        r=f.store.read(r.accountUuid);r.confirmedGeneration=r.generation;r.enabled=false;f.store.write(r);assertNull(f.store.acceptWake(r,200));
    }
    @Test public void acceptAndConfirmSerializeAcrossStoreInstancesUnderOneLock()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();f.store.acceptWake(r,100);
        java.lang.reflect.Field field=FossPushStore.class.getDeclaredField("WRITE_LOCK");field.setAccessible(true);Object lock=field.get(null);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),confirmerStarted=new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean block=new java.util.concurrent.atomic.AtomicBoolean(true);AtomicReference<Throwable> failure=new AtomicReference<>();AtomicReference<FossPushStore.WakeConfirmation> result=new AtomicReference<>();
        FossPushStore receiving=new FossPushStore(f.prefs,create->{assertTrue(Thread.holdsLock(lock));if(block.getAndSet(false)){entered.countDown();assertTrue(release.await(2,TimeUnit.SECONDS));}return f.keys.get(create);});
        Thread receiver=new Thread(()->{try{assertNotNull(receiving.acceptWake(r,101));}catch(Throwable e){failure.set(e);}});
        Thread confirmer=new Thread(()->{try{confirmerStarted.countDown();result.set(f.other().confirmWake(r.accountUuid,r.generation,100));}catch(Throwable e){failure.set(e);}});
        receiver.setDaemon(true);confirmer.setDaemon(true);receiver.start();assertTrue(entered.await(2,TimeUnit.SECONDS));confirmer.start();assertTrue(confirmerStarted.await(2,TimeUnit.SECONDS));release.countDown();receiver.join(3000);confirmer.join(3000);assertFalse(receiver.isAlive());assertFalse(confirmer.isAlive());assertNull(failure.get());
        assertEquals(FossPushStore.WakeConfirmation.NEWER_WAKE_PENDING,result.get());assertTrue(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void lostCallbackExpiresAndDuplicateReplyCannotWriteAgain()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();PushManagementService manager=new PushManagementService(service,f.store);manager.confirmPendingWake(account);
        java.lang.reflect.Field map=PushManagementService.class.getDeclaredField("wakePings");map.setAccessible(true);Object owner=((java.util.Map<?,?>)map.get(manager)).get(r.accountUuid);java.lang.reflect.Field deadline=owner.getClass().getDeclaredField("deadline");deadline.setAccessible(true);deadline.setLong(owner,0);
        manager.confirmPendingWake(account);assertEquals(2,service.requests.size());service.callbacks.get(0).accept(service.result(0));assertTrue(f.store.read(r.accountUuid).pendingWake);service.callbacks.get(1).accept(service.result(1));int writes=f.commits.get();service.callbacks.get(1).accept(service.result(1));assertEquals(writes,f.commits.get());assertFalse(f.store.read(r.accountUuid).pendingWake);
    }

    @Test public void disabledAccountDiscardsObservedWakeWithoutSendingAnIq() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();PushManagementService manager=new PushManagementService(service,f.store);account.setOption(eu.siacs.conversations.entities.Account.OPTION_DISABLED,true);
        assertFalse(manager.consumePendingWake(account));assertFalse(f.store.read(r.accountUuid).pendingWake);manager.confirmPendingWake(account);assertTrue(service.requests.isEmpty());
    }

}
