package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.*;
import android.app.Application;
import android.database.DataSetObserver;
import android.database.MatrixCursor;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import eu.siacs.conversations.R;
import eu.siacs.conversations.databinding.FragmentConversationBinding;
import eu.siacs.conversations.entities.*;
import eu.siacs.conversations.persistance.OmemoNormalizationBackend;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.*;
import eu.siacs.conversations.ui.adapter.MessageAdapter;
import eu.siacs.conversations.ui.util.TimelineRefreshGate;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.ref.Reference;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;
import org.whispersystems.libsignal.*;

/** Store -> real service publication -> actual Fragment gate/notify -> adapter observer binding.
 * Stops after the real adapter notification to exclude unrelated composer/lifecycle dependencies.
 * The following rendered-presentation assignment is consumed by the fixture, never used to force a bind.
 */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoTrustPresentationTest {
    static final String PEER=OmemoTrustReviewFixTest.PEER;
    static IdentityKey key() {return OmemoTrustReviewFixTest.key();}
    static String fp(IdentityKey key) {return OmemoNormalizationBackend.fingerprint(key);}
    static class Service extends XmppConnectionService {
        Service() {attachBaseContext(RuntimeEnvironment.getApplication());}
        // Keep real conversation registration, revision and updateConversationUi dispatch.
        // Suppress foreground/network admission in this narrowly scoped service fixture only.
        @Override public boolean checkListeners() {return false;}
        @Override public void updateAccountUi() {}
    }
    public static class Host extends ConversationsActivity {
        @Override protected void refreshUiReal() {}
        @Override protected void onBackendConnected() {}
    }
    static class ConversationSpy extends Conversation {
        int rebuilds;
        ConversationSpy(Account account) {super("fixture",account,Jid.of(PEER),Conversation.MODE_SINGLE, null);}
        @Override public void populateWithMessages(List<Message> messages) {rebuilds++;throw new AssertionError("Trust presentation must never rebuild history");}
    }
    static final class StopAfterBind extends RuntimeException {}
    static class Adapter extends MessageAdapter {
        boolean armed;
        int notifications;
        Adapter(Host host,Message message) {super(host,new ArrayList<>(List.of(message)));}
        @Override public void notifyDataSetChanged() {
            super.notifyDataSetChanged();
            if(armed) {notifications++;throw new StopAfterBind();}
        }
    }
    static void set(Object owner,Class<?> type,String name,Object value) throws Exception {Field f=type.getDeclaredField(name);f.setAccessible(true);f.set(owner,value);}
    static Object get(Object owner,Class<?> type,String name) throws Exception {Field f=type.getDeclaredField(name);f.setAccessible(true);return f.get(owner);}
    static class Env implements AutoCloseable {
        final Account account=new Account(Jid.of("owner@example.test"),"fixture");
        final Service service=new Service();final OmemoNormalizationBackend db=new OmemoNormalizationBackend();
        final AxolotlService crypto;final SQLiteAxolotlStore store;final ConversationSpy conversation;
        final AtomicInteger events=new AtomicInteger();
        TimelineRefreshGate.RefreshAction action=TimelineRefreshGate.RefreshAction.NONE;
        Host host;Adapter adapter;ConversationFragment fragment;ImageView indicator;
        XmppConnectionService.OnConversationUpdate listener;
        Method refresh,bind;Object row;Message message;
        long renderedPresentation,structural;
        Env(BiConsumer<Account,OmemoNormalizationBackend> seed) throws Exception {
            account.setKey(SQLiteAxolotlStore.JSONKEY_REGISTRATION_ID,"1");account.setKey(SQLiteAxolotlStore.JSONKEY_CURRENT_PREKEY_ID,"0");
            db.ownIdentity=OmemoTrustReviewFixTest.pair();service.databaseBackend=db;seed.accept(account,db);
            crypto=new AxolotlService(account,service);set(account,Account.class,"axolotlService",crypto);crypto.onAccountServiceInstalled();
            eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1.initialize(service);
            store=(SQLiteAxolotlStore)get(crypto,AxolotlService.class,"axolotlStore");conversation=new ConversationSpy(account);
        }
        void session(int id,IdentityKey key) throws Exception {
            Object map=get(crypto,AxolotlService.class,"sessions");Method put=map.getClass().getDeclaredMethod("put",SignalProtocolAddress.class,XmppAxolotlSession.class);put.setAccessible(true);
            SignalProtocolAddress address=new SignalProtocolAddress(PEER,id);put.invoke(map,address,new XmppAxolotlSession(account,store,address,key));
        }
        @SuppressWarnings("unchecked") void attachVisibleMessage(IdentityKey key) throws Exception {
            host=Robolectric.buildActivity(Host.class).get();host.setTheme(R.style.Theme_Conversations3);host.xmppConnectionService=service;
            message=new Message(conversation,"fixture",Message.ENCRYPTION_AXOLOTL,Message.STATUS_RECEIVED);message.setFingerprint(fp(key));conversation.add(message);
            adapter=new Adapter(host,message);fragment=new ConversationFragment();
            Class<?> holder=Class.forName("eu.siacs.conversations.ui.adapter.MessageAdapter$ViewHolder");Constructor<?> ctor=holder.getDeclaredConstructor();ctor.setAccessible(true);row=ctor.newInstance();indicator=new ImageView(host);
            for(String name:new String[]{"indicator","indicatorReceived","edit_indicator","time"})set(row,holder,name,name.equals("time")?new TextView(host):name.equals("indicator")?indicator:new ImageView(host));
            bind=MessageAdapter.class.getDeclaredMethod("displayStatus",holder,Message.class,int.class,MessageAdapter.BubbleColor.class,List.class,boolean.class);bind.setAccessible(true);
            bindStatus(); // Initial visible row only. All subsequent bindings come from production notify.
            adapter.registerDataSetObserver(new DataSetObserver(){@Override public void onChanged(){bindStatus();}});adapter.armed=true;
            set(fragment,ConversationFragment.class,"activity",host);set(fragment,ConversationFragment.class,"conversation",conversation);
            set(fragment,ConversationFragment.class,"binding",FragmentConversationBinding.inflate(LayoutInflater.from(host)));
            set(fragment,ConversationFragment.class,"messageListAdapter",adapter);
            ((List<Message>)get(fragment,ConversationFragment.class,"messageList")).add(message);
            structural=conversation.getTimelineRevision();renderedPresentation=service.getConversationPresentationRevision();
            set(fragment,ConversationFragment.class,"forceTimelineRebuild",false);
            set(fragment,ConversationFragment.class,"renderedTimelineRevision",structural);
            set(fragment,ConversationFragment.class,"renderedDynamicTimelineSignature",0L);
            set(fragment,ConversationFragment.class,"renderedTimelineConversationUuid",conversation.getUuid());
            set(fragment,ConversationFragment.class,"renderedConversationPresentationRevision",renderedPresentation);
            refresh=ConversationFragment.class.getDeclaredMethod("refresh",boolean.class);refresh.setAccessible(true);
            listener=new XmppConnectionService.OnConversationUpdate(){@Override public void onConversationUpdate(boolean caps){onPublished();}};
            service.setOnConversationListChangedListener(listener);
        }
        void bindStatus() {
            try {bind.invoke(adapter,row,message,1,MessageAdapter.BubbleColor.SURFACE,null,false);}
            catch(ReflectiveOperationException failure) {throw new AssertionError(failure);}
        }
        void onPublished() {
            events.incrementAndGet();assertEquals(structural,conversation.getTimelineRevision());
            action=TimelineRefreshGate.evaluate(false,false,structural,conversation.getTimelineRevision(),0,0,renderedPresentation,service.getConversationPresentationRevision());
            if(action==TimelineRefreshGate.RefreshAction.NONE)return;
            assertEquals(TimelineRefreshGate.RefreshAction.REBIND,action);
            try {refresh.invoke(fragment,false);throw new AssertionError("Expected real Fragment adapter notification");}
            catch(InvocationTargetException invoked) {if(!(invoked.getCause() instanceof StopAfterBind))throw new AssertionError(invoked.getCause());}
            catch(ReflectiveOperationException failure) {throw new AssertionError(failure);}
            // Production refresh assigns this immediately after notifyDataSetChanged. The deliberate
            // stop above leaves unrelated composer code out of this test, without forcing a refresh.
            renderedPresentation=service.getConversationPresentationRevision();
            try {set(fragment,ConversationFragment.class,"renderedConversationPresentationRevision",renderedPresentation);}
            catch(Exception failure) {throw new AssertionError(failure);}
        }
        void drainWorker() {CountDownLatch done=new CountDownLatch(1);service.executeOmemoUiTrustRead(crypto,done::countDown);OmemoTrustReviewFixTest.await(done);}
        public void close() throws Exception {
            if(listener!=null)service.removeOnConversationListChangedListener(listener);
            crypto.closeUiTrustResolver();((AutoCloseable)get(service,XmppConnectionService.class,"mOmemoUiTrustExecutor")).close();
            if(adapter!=null)adapter.unregisterListenerInAudioPlayer();if(host!=null)host.finish();db.close();
        }
    }
    @Test public void normalizationPublishesRevisionAndProductionFragmentRebindsVisibleWarning() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.attachVisibleMessage(second);assertEquals(View.GONE,e.indicator.getVisibility());long before=e.service.getConversationPresentationRevision();
            // Persisted legacy combination; only the actual Store normalization publishes its repair.
            e.db.setIdentityKeyTrust(e.account,fp(first),FingerprintStatus.createActiveVerified(false));
            e.db.put(e.account,PEER,second,FingerprintStatus.createActiveTrusted());
            assertTrue(e.store.normalizeVerifiedContactTrust(PEER));
            assertEquals(before+1,e.service.getConversationPresentationRevision());assertEquals(1,e.events.get());assertEquals(1,e.adapter.notifications);
            assertEquals(TimelineRefreshGate.RefreshAction.REBIND,e.action);assertEquals(0,e.conversation.rebuilds);assertFalse(e.message.isTrusted());
            assertEquals(View.VISIBLE,e.indicator.getVisibility());assertEquals(e.host.getString(R.string.not_trusted),e.indicator.getContentDescription());
        }
    }
    @Test public void verificationRevocationAndCompromiseUseTheSameProductionRebindChain() throws Exception {
        for(String operation:new String[]{"verify","revoke","compromise"}) {
            IdentityKey first=key(),second=key();
            try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
                e.session(2,first);e.session(3,second);e.attachVisibleMessage(second);long before=e.service.getConversationPresentationRevision();
                if(operation.equals("verify"))assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
                else e.crypto.setFingerprintTrust(fp(second),operation.equals("revoke")?FingerprintStatus.createActive(false):compromised());
                assertEquals(operation,before+1,e.service.getConversationPresentationRevision());assertEquals(operation,1,e.adapter.notifications);assertEquals(1,e.events.get());
                assertEquals(TimelineRefreshGate.RefreshAction.REBIND,e.action);assertEquals(0,e.conversation.rebuilds);assertFalse(e.message.isTrusted());assertEquals(View.VISIBLE,e.indicator.getVisibility());
            }
        }
    }
    @Test public void zeroRowNormalizationDoesNotNotifyOrRebindAgain() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.session(2,first);e.attachVisibleMessage(second);assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
            long revision=e.service.getConversationPresentationRevision();int events=e.events.get(),binds=e.adapter.notifications;
            for(int i=0;i<100;i++)assertFalse(e.store.normalizeVerifiedContactTrust(PEER));
            assertEquals(revision,e.service.getConversationPresentationRevision());assertEquals(events,e.events.get());assertEquals(binds,e.adapter.notifications);
            assertEquals(TimelineRefreshGate.RefreshAction.NONE,TimelineRefreshGate.evaluate(false,false,e.structural,e.conversation.getTimelineRevision(),0,0,e.renderedPresentation,revision));
        }
    }
    @Test public void equalVerificationMissingFingerprintAndNormalizedBackWriteDoNotRebind() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.session(2,first);e.attachVisibleMessage(second);assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
            long revision=e.service.getConversationPresentationRevision();int events=e.events.get(),binds=e.adapter.notifications;
            assertTrue(e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));
            e.crypto.setFingerprintTrust(fp(first),FingerprintStatus.createActiveVerified(false));
            e.crypto.setFingerprintTrust(fp(second),FingerprintStatus.createActiveTrusted()); // Normalized straight back to UNDECIDED.
            e.crypto.setFingerprintTrust("missing",FingerprintStatus.createActive(false));
            assertEquals(revision,e.service.getConversationPresentationRevision());assertEquals(events,e.events.get());assertEquals(binds,e.adapter.notifications);
        }
    }
    @Test public void bannerWorkAndReadyPublicationNeverChangeTimelinePresentationRevision() throws Exception {
        IdentityKey first=key();
        try(var e=new Env((a,b)->b.put(a,PEER,first,FingerprintStatus.createActiveTrusted()))) {
            e.session(2,first);e.attachVisibleMessage(first);long revision=e.service.getConversationPresentationRevision();AtomicInteger publications=new AtomicInteger();Object lease=new Object();var resolver=e.crypto.getUiTrustResolver();
            OmemoTrustUiResolver.Listener listener=()->{assertSame(Looper.getMainLooper(),Looper.myLooper());assertEquals(OmemoTrustUiResolver.Status.READY,resolver.request(PEER,lease,false).status);publications.incrementAndGet();};
            resolver.addListener(listener);
            try {
                resolver.request(PEER,lease,false);e.drainWorker();ShadowLooper.idleMainLooper();assertEquals(1,publications.get());
                for(int i=0;i<100;i++)assertEquals(OmemoTrustUiResolver.Status.READY,resolver.request(PEER,lease,false).status);ShadowLooper.idleMainLooper();
                assertEquals(revision,e.service.getConversationPresentationRevision());assertEquals(0,e.events.get());assertEquals(0,e.adapter.notifications);Reference.reachabilityFence(listener);
            } finally {resolver.removeListener(listener);}
        }
    }
    @Test public void rolledBackTrustWriteDoesNotPublishPresentationChange() throws Exception {
        IdentityKey first=key(),second=key();
        try(var e=new Env((a,b)->{b.put(a,PEER,first,FingerprintStatus.createActiveTrusted());b.put(a,PEER,second,FingerprintStatus.createActiveTrusted());})) {
            e.session(2,first);e.attachVisibleMessage(second);long revision=e.service.getConversationPresentationRevision();
            e.db.beforeNormalize=()->{throw new IllegalStateException("fixed rollback");};assertThrows(IllegalStateException.class,()->e.crypto.verifyContactFingerprint(Jid.of(PEER),2,fp(first)));e.db.beforeNormalize=null;
            assertEquals(revision,e.service.getConversationPresentationRevision());assertEquals(0,e.events.get());assertEquals(0,e.adapter.notifications);assertTrue(e.message.isTrusted());
        }
    }
    @Test public void optionalComparisonReadFailureCannotPreventAuthoritativeWriteOrRebind() throws Exception {
        IdentityKey first=key();
        try(var e=new Env((a,b)->b.put(a,PEER,first,FingerprintStatus.createActiveTrusted()))) {
            e.attachVisibleMessage(first);long revision=e.service.getConversationPresentationRevision();AtomicBoolean once=new AtomicBoolean();
            e.db.afterStatusRead=(fingerprint,status)->{if(once.compareAndSet(false,true))throw new IllegalStateException("fixed observer-read failure");};
            e.crypto.setFingerprintTrust(fp(first),compromised());
            assertTrue(e.crypto.getFingerprintTrust(fp(first)).isCompromised());assertEquals(revision+1,e.service.getConversationPresentationRevision());assertEquals(1,e.adapter.notifications);assertEquals(View.VISIBLE,e.indicator.getVisibility());
        }
    }
    static FingerprintStatus compromised() {
        try(MatrixCursor c=new MatrixCursor(new String[]{SQLiteAxolotlStore.TRUST,SQLiteAxolotlStore.ACTIVE,SQLiteAxolotlStore.LAST_ACTIVATION})) {c.addRow(new Object[]{"COMPROMISED",1,0L});c.moveToFirst();return FingerprintStatus.fromCursor(c);}
    }
}
