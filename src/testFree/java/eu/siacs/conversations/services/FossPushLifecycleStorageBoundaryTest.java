package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import java.lang.reflect.Field;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushLifecycleStorageBoundaryTest {
    @SuppressWarnings("unchecked") Map<String,String> markers(PushManagementService manager)throws Exception{Field f=PushManagementService.class.getDeclaredField("inFlight");f.setAccessible(true);return (Map<String,String>)f.get(manager);}
    @Test public void renewalStorageFailureIsContainedAndRetryWorks()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(a.getUuid());f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);f.failAt.set(f.commits.get()+2);
        manager.onRenewal(r.accountUuid,r.generation);assertFalse(markers(manager).containsKey(r.accountUuid));assertTrue(f.store.read(r.accountUuid).pendingWake);assertTrue(service.requests.isEmpty());
        f.failAt.set(0);manager.onRenewal(r.accountUuid,r.generation);assertEquals(1,service.requests.size());assertTrue(markers(manager).containsKey(r.accountUuid));
    }
    @Test public void existingBusyIqMarkerIsNotReleasedByRenewalWriteFailure()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(a.getUuid());FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);
        markers(manager).put(r.accountUuid,r.generation);f.failures.set(1);manager.onRenewal(r.accountUuid,r.generation);assertEquals(r.generation,markers(manager).get(r.accountUuid));assertTrue(service.requests.isEmpty());
    }
    @Test public void autoRetryWriteFailureReleasesOnlyNewOperationAndPreservesWake()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReviewOwnershipTest.initializeWork(f.context);FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(a.getUuid());r.phase="error";r.failureReason="INTERNAL_ERROR";f.store.write(r);f.store.acceptWake(r,100);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,f.store);f.failAt.set(f.commits.get()+2);
        manager.onAutoRetry(r.accountUuid,r.publicKey);assertFalse(markers(manager).containsKey(r.accountUuid));assertTrue(f.store.read(r.accountUuid).pendingWake);assertTrue(service.requests.isEmpty());
        f.failAt.set(0);manager.onAutoRetry(r.accountUuid,r.publicKey);assertEquals(1,service.requests.size());assertTrue(markers(manager).containsKey(r.accountUuid));
    }
    @Test public void keyReadFailureDoesNotEscapeMaintenanceEntryPoints(){
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online a=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(a.getUuid());
        FossPushStore unavailable=new FossPushStore(f.prefs,create->{throw new java.security.GeneralSecurityException("controlled");});FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=a;PushManagementService manager=new PushManagementService(service,unavailable);
        manager.onRenewal(r.accountUuid,r.generation);manager.onAutoRetry(r.accountUuid,r.publicKey);assertTrue(service.requests.isEmpty());assertEquals(r.generation,f.store.read(r.accountUuid).generation);
    }
}
