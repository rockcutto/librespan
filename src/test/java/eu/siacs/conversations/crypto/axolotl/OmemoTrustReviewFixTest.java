package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.*;
import android.app.Application;
import android.os.Looper;
import eu.siacs.conversations.entities.*;
import eu.siacs.conversations.persistance.OmemoNormalizationBackend;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.OmemoTrustUiResolver;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.whispersystems.libsignal.*;
import org.whispersystems.libsignal.ecc.Curve;
import org.whispersystems.libsignal.state.PreKeyBundle;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoTrustReviewFixTest {
    static final String PEER="peer@example.test";
    static IdentityKey key() { return new IdentityKey(Curve.generateKeyPair().getPublicKey()); }
    static IdentityKeyPair pair() { var p=Curve.generateKeyPair();return new IdentityKeyPair(new IdentityKey(p.getPublicKey()),p.getPrivateKey()); }
    static String fp(IdentityKey key) { return OmemoNormalizationBackend.fingerprint(key); }
    static void await(CountDownLatch latch) {
        try { assertTrue("controlled barrier",latch.await(5,TimeUnit.SECONDS)); }
        catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    static class Service extends XmppConnectionService {
        final AtomicInteger repaints=new AtomicInteger();
        Service() { attachBaseContext(RuntimeEnvironment.getApplication()); }
        @Override public void updateConversationUi() { repaints.incrementAndGet(); }
        @Override public void updateAccountUi() {}
    }
    static class Env implements AutoCloseable {
        final Account account=new Account(Jid.of("owner@example.test"),"fixture");
        final Service service=new Service(); final OmemoNormalizationBackend db=new OmemoNormalizationBackend();
        final AxolotlService crypto; final SQLiteAxolotlStore store;
        Env(BiConsumer<Account,OmemoNormalizationBackend> seed) throws Exception {
            account.setKey(SQLiteAxolotlStore.JSONKEY_REGISTRATION_ID,"1");account.setKey(SQLiteAxolotlStore.JSONKEY_CURRENT_PREKEY_ID,"0");
            db.ownIdentity=pair(); service.databaseBackend=db;seed.accept(account,db);
            crypto=new AxolotlService(account,service);
            Field owner=Account.class.getDeclaredField("axolotlService");owner.setAccessible(true);owner.set(account,crypto);
            crypto.onAccountServiceInstalled();
            Field field=AxolotlService.class.getDeclaredField("axolotlStore");field.setAccessible(true);store=(SQLiteAxolotlStore)field.get(crypto);
        }
        XmppAxolotlSession session(int id,IdentityKey identity) throws Exception {
            XmppAxolotlSession session=new XmppAxolotlSession(account,store,new SignalProtocolAddress(PEER,id),identity);
            Field f=AxolotlService.class.getDeclaredField("sessions");f.setAccessible(true);Object map=f.get(crypto);
            Method put=map.getClass().getDeclaredMethod("put",SignalProtocolAddress.class,XmppAxolotlSession.class);put.setAccessible(true);put.invoke(map,session.getRemoteAddress(),session);
            return session;
        }
        void drainReader() { CountDownLatch done=new CountDownLatch(1);service.executeOmemoUiTrustRead(crypto,done::countDown);await(done); }
        Message message(IdentityKey identity) { var c=new Conversation("fixture",account,Jid.of(PEER),Conversation.MODE_SINGLE, null);var m=new Message(c,"fixture",Message.ENCRYPTION_AXOLOTL);m.setFingerprint(fp(identity));return m; }
        public void close() throws Exception {
            crypto.closeUiTrustResolver(); Field f=XmppConnectionService.class.getDeclaredField("mOmemoUiTrustExecutor");f.setAccessible(true);((AutoCloseable)f.get(service)).close();db.close();
        }
    }
    @Test public void explicitContactVerificationDemotesTheOtherDeviceAndRepaintsItsMessage() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.session(2,first);e.session(3,second);Message message=e.message(second);assertTrue(message.isTrusted());int before=e.service.repaints.get();
            assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
            assertTrue(e.store.getFingerprintStatus(fp(first)).isVerified());
            assertEquals(FingerprintStatus.Trust.UNDECIDED,e.store.getFingerprintStatus(fp(second)).getTrust());
            assertFalse(message.isTrusted());assertTrue(e.service.repaints.get()>before);
            // MessageAdapter uses the same persisted status for its warning indicator.
            assertFalse(e.crypto.getFingerprintTrust(message.getFingerprint()).isTrusted());
        }
    }
    public static class Host extends eu.siacs.conversations.ui.XmppActivity {
        @Override protected void refreshUiReal() {}
        @Override protected void onBackendConnected() {}
    }
    @Test public void actualAdapterStatusBindingShowsWarningAfterTheOtherDeviceIsVerified() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.session(2,first);e.session(3,second);
            Host host=org.robolectric.Robolectric.buildActivity(Host.class).get();host.setTheme(eu.siacs.conversations.R.style.Theme_Conversations3);host.xmppConnectionService=e.service;
            Message message=e.message(second);message.setStatus(Message.STATUS_RECEIVED);
            var adapter=new eu.siacs.conversations.ui.adapter.MessageAdapter(host,new ArrayList<>(List.of(message)));
            Class<?> holder=Class.forName("eu.siacs.conversations.ui.adapter.MessageAdapter$ViewHolder");var constructor=holder.getDeclaredConstructor();constructor.setAccessible(true);Object row=constructor.newInstance();
            android.widget.ImageView indicator=new android.widget.ImageView(host);
            for(String name:new String[]{"indicator","indicatorReceived","edit_indicator","time"}) {
                Field field=holder.getDeclaredField(name);field.setAccessible(true);field.set(row,name.equals("time")?new android.widget.TextView(host):name.equals("indicator")?indicator:new android.widget.ImageView(host));
            }
            var color=eu.siacs.conversations.ui.adapter.MessageAdapter.BubbleColor.SURFACE;
            Method bind=adapter.getClass().getDeclaredMethod("displayStatus",holder,Message.class,int.class,color.getClass(),List.class,boolean.class);bind.setAccessible(true);
            bind.invoke(adapter,row,message,1,color,null,false);assertEquals(android.view.View.GONE,indicator.getVisibility());
            assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
            bind.invoke(adapter,row,message,1,color,null,false);assertEquals(android.view.View.VISIBLE,indicator.getVisibility());assertEquals(host.getString(eu.siacs.conversations.R.string.not_trusted),indicator.getContentDescription());
            adapter.unregisterListenerInAudioPlayer();host.finish();
        }
    }
    @Test public void genericFingerprintVerificationAndRestoredTrustedStatusUseTheSameNormalizer() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.crypto.setFingerprintTrust(fp(first),FingerprintStatus.createActiveVerified(true));
            assertEquals(FingerprintStatus.Trust.UNDECIDED,e.store.getFingerprintStatus(fp(second)).getTrust());
            e.crypto.setFingerprintTrust(fp(second),FingerprintStatus.createActiveTrusted());
            assertEquals(FingerprintStatus.Trust.UNDECIDED,e.store.getFingerprintStatus(fp(second)).getTrust());
            assertEquals(FingerprintStatus.Trust.VERIFIED_X509,e.store.getFingerprintStatus(fp(first)).getTrust());
        }
    }
    @Test public void normalizationFailureRollsBackVerificationInsteadOfLeavingPartialStrictTrust() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.db.beforeNormalize=()->{throw new IllegalStateException("fixed normalization failure");};
            assertThrows(IllegalStateException.class,()->e.store.verifyContactIdentity(new SignalProtocolAddress(PEER,2),first));e.db.beforeNormalize=null;
            assertEquals(FingerprintStatus.Trust.TRUSTED,e.store.getFingerprintStatus(fp(first)).getTrust());assertEquals(FingerprintStatus.Trust.TRUSTED,e.store.getFingerprintStatus(fp(second)).getTrust());assertFalse(e.store.hasVerifiedFingerprint(PEER));
        }
    }
    @Test public void coldStoreRepairsPersistedVerifiedPlusTrustedWithoutOpeningBanner() throws Exception {
        IdentityKey anchor=key(),blind=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,anchor,FingerprintStatus.createInactiveVerified());b.put(a,PEER,blind,FingerprintStatus.createActiveTrusted());})) {
            assertFalse(e.message(blind).isTrusted());assertTrue(e.store.hasVerifiedFingerprint(PEER));
            assertEquals(FingerprintStatus.Trust.UNDECIDED,e.store.getFingerprintStatus(fp(blind)).getTrust());assertTrue(e.service.repaints.get()>0);
        }
    }
    @Test public void restoringOwnIdentityRepairsRetainedRemoteRowsAndPreservesTheirActivation() throws Exception {
        IdentityKey anchor=key(),blind=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,anchor,FingerprintStatus.createInactiveVerified());})) {
            e.db.put(e.account,PEER,blind,FingerprintStatus.createActiveTrusted().toInactive());
            e.store.restoreIdentityKeyPair(pair());
            assertEquals(FingerprintStatus.Trust.UNDECIDED,e.store.getFingerprintStatus(fp(blind)).getTrust());assertFalse(e.store.getFingerprintStatus(fp(blind)).isActive());
            assertTrue(e.store.getFingerprintStatus(fp(anchor)).isVerified());
        }
    }
    @Test public void oldNormalizerCannotOverwriteConcurrentVerificationCompromiseOrReplacement() throws Exception {
        for(String trust:new String[]{"VERIFIED","COMPROMISED"}) {
            IdentityKey anchor=key(),old=key(),replacement=key();
            try(var e=new Env((a,b)->b.put(a,PEER,anchor,FingerprintStatus.createInactiveVerified()))) {
                e.db.put(e.account,PEER,old,FingerprintStatus.createActiveTrusted());e.session(2,old);assertTrue(e.store.getFingerprintStatus(fp(old)).isTrusted());
                e.db.beforeNormalize=()->{
                    e.db.beforeNormalize=null;
                    android.database.MatrixCursor row=new android.database.MatrixCursor(new String[]{SQLiteAxolotlStore.TRUST,SQLiteAxolotlStore.ACTIVE,SQLiteAxolotlStore.LAST_ACTIVATION});
                    row.addRow(new Object[]{trust,1,0L});row.moveToFirst();
                    try { e.crypto.setFingerprintTrust(fp(old),FingerprintStatus.fromCursor(row)); } finally { row.close(); }
                    e.db.put(e.account,PEER,replacement,FingerprintStatus.createActiveVerified(false));
                    try {e.session(2,replacement);} catch(Exception error) {throw new AssertionError(error);}
                };
                Method enforce=AxolotlService.class.getDeclaredMethod("enforceVerifiedContactPolicy",String.class);enforce.setAccessible(true);enforce.invoke(e.crypto,PEER);
                assertEquals(trust,e.store.getFingerprintStatus(fp(old)).getTrust().name());assertTrue(e.store.getFingerprintStatus(fp(replacement)).isVerified());
            }
        }
    }
    @Test public void lateCacheMissCannotRepopulateCurrentCacheAfterVerification() throws Exception {
        IdentityKey identity=key();CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);ExecutorService reads=Executors.newSingleThreadExecutor();
        try(var e=new Env((a,b)->b.put(a,PEER,identity,FingerprintStatus.createActiveTrusted()))) {
            AtomicBoolean once=new AtomicBoolean();e.db.afterStatusRead=(fingerprint,status)->{if(fingerprint.equals(fp(identity))&&once.compareAndSet(false,true)){entered.countDown();await(release);}};
            Future<FingerprintStatus> old=reads.submit(()->e.store.getFingerprintStatus(fp(identity)));await(entered);
            e.crypto.setFingerprintTrust(fp(identity),FingerprintStatus.createActiveVerified(false));release.countDown();
            assertTrue(old.get(5,TimeUnit.SECONDS).isVerified());assertTrue(e.store.getFingerprintStatus(fp(identity)).isVerified());
        } finally {release.countDown();reads.shutdownNow();assertTrue(reads.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void anotherStoreWritingTheSameAccountInvalidatesTheCurrentMessageTrustCache() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            Message message=e.message(second);assertTrue(message.isTrusted());
            SQLiteAxolotlStore oldWriter=new SQLiteAxolotlStore(e.account,e.service);
            assertTrue(oldWriter.verifyContactIdentity(new SignalProtocolAddress(PEER,2),first));
            assertFalse(message.isTrusted());assertEquals(FingerprintStatus.Trust.UNDECIDED,e.crypto.getFingerprintTrust(fp(second)).getTrust());
        }
    }
    @Test public void readOnlyBannerWorkIsBackgroundAndNeverNormalizes() throws Exception {
        IdentityKey identity=key();
        try(var e=new Env((a,b)->b.put(a,PEER,identity,FingerprintStatus.createActiveTrusted()))) {
            e.session(2,identity);int normalizations=e.db.normalizations.get();e.db.beforeIdentityRead=()->assertNotSame(Looper.getMainLooper(),Looper.myLooper());
            Object lease=new Object();var resolver=e.crypto.getUiTrustResolver();assertEquals(OmemoTrustUiResolver.Status.PENDING,resolver.request(PEER,lease,false).status);
            e.drainReader();assertEquals(OmemoTrustUiResolver.Status.READY,resolver.request(PEER,lease,false).status);assertEquals(normalizations,e.db.normalizations.get());
        }
    }
    @Test public void trustRevocationDuringActualStoreReadRejectsOldSnapshot() throws Exception {
        IdentityKey identity=key();CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),second=new CountDownLatch(1);AtomicInteger attempts=new AtomicInteger();
        try(var e=new Env((a,b)->b.put(a,PEER,identity,FingerprintStatus.createActiveVerified(false)))) {
            e.session(2,identity);Object lease=new Object();var resolver=e.crypto.getUiTrustResolver();resolver.request(PEER,lease,false);e.drainReader();var ready=resolver.request(PEER,lease,false);
            resolver.invalidate();e.db.beforeIdentityRead=()->{int n=attempts.incrementAndGet();if(n==1){entered.countDown();await(release);}else second.countDown();};
            resolver.request(PEER,lease,false);await(entered);e.crypto.setFingerprintTrust(fp(identity),FingerprintStatus.createActive(false));assertFalse(resolver.isCurrent(ready,PEER,lease));
            release.countDown();await(second);e.drainReader();var now=resolver.request(PEER,lease,false);assertEquals(OmemoTrustUiResolver.Status.READY,now.status);assertNotEquals(ready.state,now.state);
        } finally {release.countDown();}
    }
    @Test public void duplicateOwnDeviceListReturnsBeforeSqlAndDoesNotInvalidateReadySnapshot() throws Exception {
        try(var e=new Env((a,b)->{})) {
            Set<Integer> duplicate=new HashSet<>(Set.of(e.crypto.getOwnDeviceId()));Field hash=AxolotlService.class.getDeclaredField("lastDeviceListNotificationHash");hash.setAccessible(true);hash.setInt(e.crypto,duplicate.hashCode());
            var resolver=e.crypto.getUiTrustResolver();Object lease=new Object();resolver.request(PEER,lease,false);e.drainReader();var ready=resolver.request(PEER,lease,false);int reads=e.db.reads.get(),writes=e.db.normalizations.get();
            for(int i=0;i<100;i++) e.crypto.registerDevices(e.account.getJid().asBareJid(),duplicate);
            assertTrue(resolver.isCurrent(ready,PEER,lease));assertSame(ready,resolver.request(PEER,lease,false));assertEquals(reads,e.db.reads.get());assertEquals(writes,e.db.normalizations.get());
        }
    }
    @Test public void actualRemoteDeviceListChangeStillInvalidatesReadySnapshot() throws Exception {
        try(var e=new Env((a,b)->{})) {
            var resolver=e.crypto.getUiTrustResolver();Object lease=new Object();resolver.request(PEER,lease,false);e.drainReader();var ready=resolver.request(PEER,lease,false);
            e.crypto.registerDevices(Jid.of(PEER),new HashSet<>(Set.of(2)));assertFalse(resolver.isCurrent(ready,PEER,lease));
        }
    }
    @Test public void realPayloadAndSignalEncryptionExcludeUnverifiedDeviceWithOrWithoutUiSnapshot() throws Exception {
        IdentityKeyPair verified=pair(),blind=pair();
        try(var e=new Env((a,b)->{b.put(a,PEER,verified.getPublicKey(),FingerprintStatus.createActiveVerified(false));b.put(a,PEER,blind.getPublicKey(),FingerprintStatus.createActiveTrusted());})) {
            signalSession(e,2,verified);signalSession(e,3,blind);
            assertRecipients(e.crypto.encrypt(e.message(verified.getPublicKey())),Set.of("2"));
            Object lease=new Object();var resolver=e.crypto.getUiTrustResolver();resolver.request(PEER,lease,false);e.drainReader();assertEquals(OmemoTrustUiResolver.Status.READY,resolver.request(PEER,lease,false).status);
            assertRecipients(e.crypto.encrypt(e.message(verified.getPublicKey())),Set.of("2"));
            e.crypto.setFingerprintTrust(fp(verified.getPublicKey()),FingerprintStatus.createActive(false));assertNull(e.crypto.encrypt(e.message(verified.getPublicKey())));
        }
    }
    static void signalSession(Env e,int id,IdentityKeyPair remote) throws Exception {
        var pre=Curve.generateKeyPair();var signed=Curve.generateKeyPair();byte[] signature=Curve.calculateSignature(remote.getPrivateKey(),signed.getPublicKey().serialize());
        var bundle=new PreKeyBundle(10+id,id,1,pre.getPublicKey(),1,signed.getPublicKey(),signature,remote.getPublicKey());
        new SessionBuilder(e.store,new SignalProtocolAddress(PEER,id)).process(bundle);e.session(id,remote.getPublicKey());
    }
    static void assertRecipients(XmppAxolotlMessage encrypted,Set<String> expected) {
        assertNotNull(encrypted);assertTrue(encrypted.hasPayload());Set<String> actual=new HashSet<>();
        for(var child:encrypted.toElement().findChild("header").getChildren())if("key".equals(child.getName()))actual.add(child.getAttribute("rid"));assertEquals(expected,actual);
    }
}
