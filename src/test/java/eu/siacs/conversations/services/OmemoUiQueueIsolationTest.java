package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.SQLiteAxolotlStore;
import eu.siacs.conversations.entities.*;
import eu.siacs.conversations.persistance.OmemoNormalizationBackend;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionStateV1;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.storage.secure.SecureMessageTextRepository;
import eu.siacs.conversations.ui.OmemoTrustUiResolver;
import eu.siacs.conversations.utils.OmemoUiTrustExecutor;
import eu.siacs.conversations.utils.SerialSingleThreadExecutor;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoUiQueueIsolationTest {
    static void await(CountDownLatch latch) { try { assertTrue("controlled barrier",latch.await(5,TimeUnit.SECONDS)); } catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);} }
    static class Service extends XmppConnectionService {
        final CountDownLatch scsReached=new CountDownLatch(1);
        Service() {attachBaseContext(RuntimeEnvironment.getApplication());}
        @Override public void updateAccountUi() {}
        @Override public void updateConversationUi() {}
        @Override public SecureMessageTextRepository getSecureMessageTextRepository() {
            assertNotSame(Looper.getMainLooper(),Looper.myLooper());scsReached.countDown();return null;
        }
    }
    static void resetRuntime() {
        // Test-only INACTIVE profile, following the existing privacy tests. No production bypass.
        Class<?> runtime=SecureContentCryptoSessionRuntimeV1.class;
        eu.siacs.conversations.security.cryptolock.AppMasterKey key=ReflectionHelpers.getStaticField(runtime,"activeMasterKey");if(key!=null)key.close();
        ReflectionHelpers.setStaticField(runtime,"initialized",false);ReflectionHelpers.setStaticField(runtime,"activationStore",null);
        ReflectionHelpers.setStaticField(runtime,"activeMasterKey",null);ReflectionHelpers.setStaticField(runtime,"activationTransactionId",null);
        ReflectionHelpers.setStaticField(runtime,"state",SecureContentCryptoSessionStateV1.INACTIVE);
        RuntimeEnvironment.getApplication().getSharedPreferences("inactive_device_activation_v1",0).edit().clear().commit();
    }
    static Object field(Object owner,Class<?> type,String name) throws Exception {Field f=type.getDeclaredField(name);f.setAccessible(true);return f.get(owner);}
    static void closeReader(SerialSingleThreadExecutor reader) throws Exception {
        ExecutorService executor=(ExecutorService)field(reader,SerialSingleThreadExecutor.class,"executor");executor.shutdownNow();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));
    }
    @Test public void originalSerialReaderCreatesQueueWaitingEvenWithoutSharedDatabaseLocks() throws Exception {
        SerialSingleThreadExecutor reader=new SerialSingleThreadExecutor("queue-positive-control");CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),history=new CountDownLatch(1),scs=new CountDownLatch(1);
        try {
            reader.execute(()->{entered.countDown();await(release);});await(entered);
            reader.execute(history::countDown);reader.execute(scs::countDown);
            assertEquals(1,history.getCount());assertEquals(1,scs.getCount());
            release.countDown();await(history);await(scs);
        } finally {release.countDown();closeReader(reader);}
    }
    @Test public void blockedProductionOmemoReadLeavesMainLocalHistoryAndScsAdmissionResponsive() throws Exception {
        resetRuntime();Service service=new Service();Account account=new Account(Jid.of("owner@example.test"),"fixture");
        account.setKey(SQLiteAxolotlStore.JSONKEY_REGISTRATION_ID,"1");account.setKey(SQLiteAxolotlStore.JSONKEY_CURRENT_PREKEY_ID,"0");
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),historyRead=new CountDownLatch(1),historyCallback=new CountDownLatch(1),readersDone=new CountDownLatch(1);
        OmemoNormalizationBackend backend=new OmemoNormalizationBackend() {
            @Override public ArrayList<Message> getMessages(Conversation c,int limit) {
                assertNotSame(Looper.getMainLooper(),Looper.myLooper());historyRead.countDown();
                throw new IllegalStateException("stop at local history read seam");
            }
        };
        service.databaseBackend=backend;AxolotlService crypto=new AxolotlService(account,service);
        SerialSingleThreadExecutor reader=(SerialSingleThreadExecutor)field(service,XmppConnectionService.class,"mDatabaseReaderExecutor");
        try {
            backend.beforeIdentityRead=()->{entered.countDown();await(release);};
            var resolver=crypto.getUiTrustResolver();Object lease=new Object();assertEquals(OmemoTrustUiResolver.Status.PENDING,resolver.request("peer@example.test",lease,false).status);await(entered);
            AtomicInteger main=new AtomicInteger();new Handler(Looper.getMainLooper()).post(main::incrementAndGet);ShadowLooper.idleMainLooper();assertEquals(1,main.get());
            Conversation protectedChat=new Conversation("scs",account,Jid.of("scs@example.test"),Conversation.MODE_SINGLE, null);
            service.getConversations().add(protectedChat);
            Message missing=new Message(protectedChat,"",Message.ENCRYPTION_AXOLOTL);missing.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);protectedChat.add(missing);
            assertTrue(SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(service));
            service.scheduleProtectedTextRehydrateForConversation(protectedChat);
            await(service.scsReached); // Actual SCS scheduler reaches its repository seam before OMEMO is released.
            Conversation history=new Conversation("history",account,Jid.of("history@example.test"),Conversation.MODE_SINGLE, null);
            service.loadMoreMessages(history,0,false,(count,c)->historyCallback.countDown());
            await(historyRead);await(historyCallback);reader.execute(readersDone::countDown);await(readersDone);
            assertEquals(1,release.getCount());assertEquals(OmemoTrustUiResolver.Status.PENDING,resolver.request("peer@example.test",lease,false).status);
            release.countDown();CountDownLatch done=new CountDownLatch(1);service.executeOmemoUiTrustRead(crypto,done::countDown);await(done);
        } finally {
            release.countDown();crypto.closeUiTrustResolver();((OmemoUiTrustExecutor)field(service,XmppConnectionService.class,"mOmemoUiTrustExecutor")).close();closeReader(reader);backend.close();resetRuntime();
        }
    }
    @Test public void omemoQueueIsBoundedRejectsOnCallerAndDropsRetiredOwnerJobs() {
        OmemoUiTrustExecutor queue=new OmemoUiTrustExecutor();Object active=new Object(),retired=new Object();CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),latest=new CountDownLatch(1);AtomicInteger staleRuns=new AtomicInteger();
        try {
            queue.execute(active,()->{entered.countDown();await(release);});await(entered);
            for(int i=0;i<OmemoUiTrustExecutor.QUEUE_CAPACITY;i++)queue.execute(retired,staleRuns::incrementAndGet);
            assertThrows(RejectedExecutionException.class,()->queue.execute(new Object(),()->fail("must never run rejected work on MAIN")));
            queue.cancel(retired);queue.execute(active,latest::countDown);release.countDown();await(latest);assertEquals(0,staleRuns.get());
        } finally {release.countDown();queue.close();}
    }
    @Test public void closingOwnerRejectsNewWorkAndDiscardsQueuedWorkWithoutInterruptingActiveRead() {
        OmemoUiTrustExecutor queue=new OmemoUiTrustExecutor();Object owner=new Object();CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),finished=new CountDownLatch(1);AtomicInteger queued=new AtomicInteger();
        try {
            queue.execute(owner,()->{entered.countDown();await(release);finished.countDown();});await(entered);queue.execute(owner,queued::incrementAndGet);queue.close();
            assertThrows(RejectedExecutionException.class,()->queue.execute(owner,queued::incrementAndGet));
            release.countDown();await(finished);assertEquals(0,queued.get());
        } finally {release.countDown();queue.close();}
    }
}
