package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import androidx.work.Configuration;
import androidx.work.WorkManager;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushReviewOwnershipTest {
    static void initializeWork(android.content.Context c){try{WorkManager.getInstance(c);}catch(IllegalStateException absent){WorkManager.initialize(c,new Configuration.Builder().build());}}
    @Test public void authenticatedSnapshotSurvivesRealTechnicalRetryButOldIqCannotConfirm(){
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();a.online=false;
        FossPushStore.Record r=f.ready(a.getUuid());r.phase="error";r.failureReason="INTERNAL_ERROR";f.store.write(r);
        FossPushStore.Record authenticated=f.store.findByToken(r.token);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);
        manager.retry(a);FossPushStore.Record current=f.store.read(r.accountUuid);assertNotEquals(r.generation,current.generation);assertEquals(r.subscriptionOwner,current.subscriptionOwner);
        FossPushStore.WakeReceipt receipt=f.store.acceptWake(authenticated,100);assertNotNull(receipt);assertEquals(current.generation,receipt.generation);assertEquals(current.subscriptionOwner,receipt.owner);
        assertEquals(FossPushStore.WakeConfirmation.STALE,f.store.confirmWake(r.accountUuid,r.generation,100));assertTrue(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void actualEndpointAtoBtoARetiresTheOldIncarnation(){
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();initializeWork(f.context);FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();a.online=false;FossPushStore.Record original=f.ready(a.getUuid());
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);
        manager.onEndpoint(original.token,"https://push.example.test/B");assertNull(f.store.acceptWake(original,100));
        manager.onEndpoint(original.token,original.endpoint);FossPushStore.Record current=f.store.read(original.accountUuid);
        // Controlled successful server re-confirmation; endpoint/token/keys have returned to A.
        current.node=original.node;current.pendingDisable=false;current.pendingUnregister=false;current.phase="connected";current.confirmedGeneration=current.generation;f.store.write(current);
        assertTrue(FossPushStore.deliveryReady(current));assertEquals(original.token,current.token);assertEquals(original.publicKey,current.publicKey);assertNotEquals(original.subscriptionOwner,current.subscriptionOwner);
        assertNull(f.store.acceptWake(original,101));assertNotNull(f.store.acceptWake(current,102));
    }
    @Test public void eachIdentityChangeRejectsOldAuthenticatedSnapshot(){
        for(String field:new String[]{"token","endpoint","publicKey","privateKey","auth","vapid","mode","distributor","service","subscriptionOwner"}){
            FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record old=f.ready(),current=f.store.read(old.accountUuid);
            try{java.lang.reflect.Field value=FossPushStore.Record.class.getDeclaredField(field);value.setAccessible(true);value.set(current,value.get(current)+"-changed");}catch(Exception e){throw new AssertionError(e);}
            f.store.write(current);assertNull(field,f.store.acceptWake(old,100));
        }
    }
    @Test public void disconnectAndNewConsentCannotResurrectOldOwner(){
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();initializeWork(f.context);FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();a.online=false;FossPushStore.Record old=f.ready(a.getUuid());
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);manager.disconnect(a);assertNull(f.store.acceptWake(old,100));
        FossPushStore.Record fresh=f.store.read(old.accountUuid);fresh.enabled=true;fresh.phase="connected";fresh.pendingDisable=false;fresh.pendingUnregister=false;fresh.node=old.node;fresh.endpoint=old.endpoint;fresh.token=old.token;fresh.confirmedGeneration=fresh.generation;f.store.write(fresh);
        assertTrue(FossPushStore.deliveryReady(fresh));assertNull(f.store.acceptWake(old,101));assertNotNull(f.store.acceptWake(fresh,102));
    }
    @Test public void fixtureCreatesOnlyTargetAccountAndUniqueTokens(){
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record one=f.ready("target-one");assertEquals(1,f.prefs.getAll().size());assertFalse(f.prefs.contains("fixture-account"));assertEquals(one.accountUuid,f.store.findByToken(one.token).accountUuid);
        FossPushStore.Record two=f.ready("target-two");assertNotEquals(one.token,two.token);assertEquals(2,f.prefs.getAll().size());assertEquals(two.accountUuid,f.store.findByToken(two.token).accountUuid);assertEquals(one.accountUuid,f.store.findByToken(one.token).accountUuid);
    }
}
