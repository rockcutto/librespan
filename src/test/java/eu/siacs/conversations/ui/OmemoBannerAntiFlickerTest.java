package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import android.app.Application;
import android.app.Fragment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.LayoutInflater;
import android.view.View;
import eu.siacs.conversations.R;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.SQLiteAxolotlStore;
import eu.siacs.conversations.databinding.FragmentConversationBinding;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.persistance.DatabaseBackendStub;
import eu.siacs.conversations.security.applock.AppLockController;
import eu.siacs.conversations.security.applock.AppLockReason;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.adapter.MessageAdapter;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;
import org.whispersystems.libsignal.IdentityKey;

/** Real Fragment update/resolve/painter and real banner Views. Only worker admission, network state
 * and framework resumed flag are controlled. The production resolver and MAIN Handler still run.
 * No SQL, wall-clock sleeps, Activity startup, or application lock bypass is added to production.
 */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoBannerAntiFlickerTest {
    static class Queue implements Executor {
        final ArrayDeque<Runnable> tasks=new ArrayDeque<>();int admitted,reads;
        OmemoTrustChatState result=OmemoTrustChatState.HIDDEN;boolean fail;
        public void execute(Runnable task){admitted++;tasks.add(task);}
        void drain(){int budget=32;while(!tasks.isEmpty()){assertTrue("unbounded worker loop",budget-- > 0);tasks.remove().run();}}
    }
    static class CountingHandler extends Handler {
        int posts;long deadline;
        CountingHandler(){super(Looper.getMainLooper());}
        @Override public boolean sendMessageAtTime(Message message,long uptime){if(message.getCallback()!=null){posts++;deadline=uptime;}return super.sendMessageAtTime(message,uptime);}
    }
    static class OnlineAccount extends Account {
        boolean online=true;
        OnlineAccount(){super(Jid.of("owner@example.test"),"fixture");setKey(SQLiteAxolotlStore.JSONKEY_REGISTRATION_ID,"1");setKey(SQLiteAxolotlStore.JSONKEY_CURRENT_PREKEY_ID,"0");}
        @Override public boolean isOnlineAndConnected(){return online;}
    }
    static class Service extends XmppConnectionService {
        int uiEvents,historyLoads;
        Service(){attachBaseContext(RuntimeEnvironment.getApplication());databaseBackend=new DatabaseBackendStub(){
            @Override public Set<IdentityKey> loadIdentityKeys(Account a,String name){throw new AssertionError("SQL in banner test");}
            @Override public FingerprintStatus getFingerprintStatus(Account a,String fingerprint){throw new AssertionError("SQL in banner test");}
        };}
        @Override public void updateConversationUi(){uiEvents++;}
        @Override public void updateAccountUi(){}
        @Override public void loadMoreMessages(Conversation c,long timestamp,boolean forward,OnMoreMessagesLoaded callback){historyLoads++;throw new AssertionError("banner requested history");}
    }
    static class Crypto extends AxolotlService {
        final OmemoTrustUiResolver controlled;
        Crypto(Account account,Service service,Queue queue){
            super(account,service);Handler main=new Handler(Looper.getMainLooper());
            controlled=new OmemoTrustUiResolver(queue,command->main.post(command),name->{queue.reads++;if(queue.fail)throw new IllegalStateException("fixed read failure");return queue.result;},OmemoTrustUiResolver.Trace.NONE);
        }
        @Override public OmemoTrustUiResolver getUiTrustResolver(){return controlled;}
        @Override public void closeUiTrustResolver(){controlled.close();super.closeUiTrustResolver();}
    }
    public static class Host extends ConversationsActivity {
        @Override protected void refreshUiReal(){}
        @Override protected void onBackendConnected(){}
        @Override public View getFragmentHostView(){return null;}
    }
    static class BannerFragment extends ConversationFragment {
        @Override public void updateSendButton(){} // Unrelated voice/composer cleanup on destroyView.
    }
    static class ConversationSpy extends Conversation {
        int populates;
        ConversationSpy(Account account,String contact){super("fixture",account,Jid.of(contact),Conversation.MODE_SINGLE,null);setNextEncryption(eu.siacs.conversations.entities.Message.ENCRYPTION_AXOLOTL);}
        @Override public void populateWithMessages(List<eu.siacs.conversations.entities.Message> rows){populates++;throw new AssertionError("banner rebuilt timeline");}
    }
    static class Adapter extends MessageAdapter {
        int notifications;boolean observe;
        Adapter(Host host){super(host,new ArrayList<>());observe=true;}
        @Override public void notifyDataSetChanged(){if(observe)notifications++;super.notifyDataSetChanged();}
    }
    static void set(Object owner,Class<?> type,String name,Object value)throws Exception{Field f=type.getDeclaredField(name);f.setAccessible(true);f.set(owner,value);}
    static Object get(Object owner,Class<?> type,String name)throws Exception{Field f=type.getDeclaredField(name);f.setAccessible(true);return f.get(owner);}
    static Object call(Object owner,String name,Class<?>[] types,Object... args)throws Exception{
        Method m=ConversationFragment.class.getDeclaredMethod(name,types);m.setAccessible(true);
        try{return m.invoke(owner,args);}catch(InvocationTargetException failure){throw new AssertionError(failure.getCause());}
    }
    static class Env implements AutoCloseable {
        final Service service=new Service();final OnlineAccount account=new OnlineAccount();final Queue worker=new Queue();
        final Host host=Robolectric.buildActivity(Host.class).get();final BannerFragment fragment=new BannerFragment();
        final CountingHandler timer=new CountingHandler();final List<Crypto> owners=new ArrayList<>();final Adapter adapter;
        FragmentConversationBinding binding;ConversationSpy conversation;Crypto crypto;
        Env()throws Exception{
            host.setTheme(R.style.Theme_Conversations3);host.xmppConnectionService=service;AppLockController.setEnabledAfterAuthentication(host,false);
            crypto=newCrypto();conversation=new ConversationSpy(account,"a@example.test");binding=FragmentConversationBinding.inflate(LayoutInflater.from(host));
            binding.composerBlockingState.setVisibility(View.GONE);adapter=new Adapter(host);
            set(fragment,ConversationFragment.class,"activity",host);set(fragment,ConversationFragment.class,"binding",binding);
            set(fragment,ConversationFragment.class,"messageListAdapter",adapter);set(fragment,ConversationFragment.class,"conversation",conversation);
            set(fragment,ConversationFragment.class,"omemoUiViewOwner",new Object());set(fragment,ConversationFragment.class,"omemoUiForeground",true);
            set(fragment,ConversationFragment.class,"omemoUiHandler",timer);
            Field resumed=Fragment.class.getDeclaredField("RESUMED");resumed.setAccessible(true);set(fragment,Fragment.class,"mState",resumed.getInt(null));assertTrue(fragment.isResumed());
        }
        Crypto newCrypto()throws Exception{Crypto next=new Crypto(account,service,worker);owners.add(next);set(account,Account.class,"axolotlService",next);return next;}
        void update()throws Exception{call(fragment,"updateOmemoTrustBanner",new Class<?>[]{Conversation.class},conversation);}
        void invalidate()throws Exception{crypto.controlled.invalidate();update();}
        void complete(OmemoTrustChatState result)throws Exception{worker.result=result;worker.drain();advance(0);}
        void advance(long ms){org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms,TimeUnit.MILLISECONDS);}
        Runnable pending()throws Exception{return (Runnable)get(fragment,ConversationFragment.class,"omemoUiCheckingPublish");}
        void switchTo(ConversationSpy next)throws Exception{conversation=next;set(fragment,ConversationFragment.class,"conversation",next);update();}
        void visible(int text){assertEquals(View.VISIBLE,binding.omemoTrustBanner.getVisibility());assertEquals(host.getString(text),binding.omemoTrustMessage.getText().toString());}
        void hidden(){assertEquals(View.GONE,binding.omemoTrustBanner.getVisibility());}
        int composerTop(){View parent=(View)binding.composerIsland.getParent();parent.measure(View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));parent.layout(0,0,800,parent.getMeasuredHeight());return binding.composerIsland.getTop();}
        public void close()throws Exception{
            call(fragment,"releaseOmemoUiTrustTarget",new Class<?>[0]);for(Crypto owner:owners)owner.closeUiTrustResolver();
            Field q=XmppConnectionService.class.getDeclaredField("mOmemoUiTrustExecutor");q.setAccessible(true);((AutoCloseable)q.get(service)).close();
            AppLockController.setEnabledAfterAuthentication(host,false);adapter.unregisterListenerInAudioPlayer();host.finish();
        }
    }
    @Test public void tenMillisecondCheckNeverShowsCheckingOrMovesComposer()throws Exception{
        try(Env e=new Env()){e.update();int top=e.composerTop();e.advance(10);e.hidden();e.complete(OmemoTrustChatState.HIDDEN);e.advance(500);e.hidden();assertEquals(top,e.composerTop());assertNull(e.pending());}
    }
    @Test public void twoHundredFortyNineMillisecondCheckNeverShowsChecking()throws Exception{
        try(Env e=new Env()){e.update();e.advance(249);e.hidden();e.complete(OmemoTrustChatState.HIDDEN);e.advance(1);e.hidden();assertNull(e.pending());}
    }
    @Test public void pendingAtTwoHundredFiftyMillisecondsShowsCheckingOnce()throws Exception{
        try(Env e=new Env()){e.update();e.advance(249);e.hidden();e.advance(1);e.visible(R.string.omemo_chat_checking_trust);assertNull(e.pending());int reads=e.worker.reads,admitted=e.worker.admitted;for(int i=0;i<100;i++)e.update();assertEquals(1,e.timer.posts);assertEquals(reads,e.worker.reads);assertEquals(admitted,e.worker.admitted);}
    }
    @Test public void repeatedFastInvalidationsNeverToggleBannerVisibility()throws Exception{
        try(Env e=new Env()){e.update();e.complete(OmemoTrustChatState.HIDDEN);int top=e.composerTop();for(int i=0;i<30;i++){e.invalidate();e.advance(10);e.hidden();e.complete(OmemoTrustChatState.HIDDEN);e.hidden();assertEquals(top,e.composerTop());}e.advance(500);e.hidden();assertEquals(31,e.worker.reads);}
    }
    @Test public void oneHundredRefreshesKeepOneTimerAndItsOriginalDeadline()throws Exception{
        try(Env e=new Env()){e.update();Runnable first=e.pending();long deadline=e.timer.deadline;e.advance(200);for(int i=0;i<100;i++)e.update();assertSame(first,e.pending());assertEquals(deadline,e.timer.deadline);assertEquals(1,e.timer.posts);assertEquals(1,e.worker.admitted);e.advance(50);e.visible(R.string.omemo_chat_checking_trust);}
    }
    @Test public void warningsSurviveRecheckingForTheSameOwnerEvenOffline()throws Exception{
        for(OmemoTrustChatState warning:new OmemoTrustChatState[]{OmemoTrustChatState.TRUST_REQUIRED,OmemoTrustChatState.NO_ACTIVE_KEYS})try(Env e=new Env()){
            e.update();e.complete(warning);int label=warning==OmemoTrustChatState.TRUST_REQUIRED?R.string.omemo_chat_trust_required:R.string.omemo_chat_no_active_keys;e.visible(label);int posts=e.timer.posts;
            e.invalidate();e.account.online=false;e.update();e.advance(500);e.visible(label);assertNull(e.pending());assertEquals(posts,e.timer.posts);
            e.complete(OmemoTrustChatState.HIDDEN);e.hidden();
        }
    }
    @Test public void freshWarningsPublishImmediatelyWithoutDebounce()throws Exception{
        for(OmemoTrustChatState warning:new OmemoTrustChatState[]{OmemoTrustChatState.TRUST_REQUIRED,OmemoTrustChatState.NO_ACTIVE_KEYS})try(Env e=new Env()){
            e.update();e.advance(10);e.complete(warning);e.visible(warning==OmemoTrustChatState.TRUST_REQUIRED?R.string.omemo_chat_trust_required:R.string.omemo_chat_no_active_keys);assertNull(e.pending());
        }
    }
    @Test public void readErrorPublishesUnavailableImmediately()throws Exception{
        try(Env e=new Env()){e.update();e.worker.fail=true;e.worker.drain();e.advance(0);e.visible(R.string.omemo_chat_trust_unavailable);assertNull(e.pending());}
    }
    @Test public void oldChatCallbackCannotAffectNewChatOrKeepOldWarning()throws Exception{
        try(Env e=new Env()){e.update();Runnable old=e.pending();e.complete(OmemoTrustChatState.TRUST_REQUIRED);e.visible(R.string.omemo_chat_trust_required);e.switchTo(new ConversationSpy(e.account,"b@example.test"));Runnable current=e.pending();e.hidden();old.run();e.hidden();assertSame(current,e.pending());e.advance(250);e.visible(R.string.omemo_chat_checking_trust);}
    }
    @Test public void aToBToAUsesNewLeaseAndRejectsBothOldCallbacks()throws Exception{
        try(Env e=new Env()){ConversationSpy a=e.conversation;e.update();Runnable oldA=e.pending();Object leaseA=((OmemoTrustUiResolver.Target)get(e.fragment,ConversationFragment.class,"omemoUiTrustTarget")).lease;e.advance(100);e.switchTo(new ConversationSpy(e.account,"b@example.test"));Runnable oldB=e.pending();e.advance(100);e.switchTo(a);Runnable current=e.pending();assertNotSame(leaseA,((OmemoTrustUiResolver.Target)get(e.fragment,ConversationFragment.class,"omemoUiTrustTarget")).lease);oldA.run();oldB.run();e.advance(50);e.hidden();assertSame(current,e.pending());e.advance(200);e.visible(R.string.omemo_chat_checking_trust);}
    }
    @Test public void readyResultCancelsQueuedCallbackAndItsManualLateDelivery()throws Exception{
        try(Env e=new Env()){e.update();Runnable old=e.pending();e.advance(10);e.complete(OmemoTrustChatState.HIDDEN);assertNull(e.pending());old.run();e.advance(500);e.hidden();}
    }
    @Test public void cachedReadyResultPreventsCheckingBeforeMainCompletionDelivery()throws Exception{
        try(Env e=new Env()){e.update();Runnable old=e.pending();e.worker.result=OmemoTrustChatState.HIDDEN;e.worker.drain();old.run();e.hidden();e.advance(0);e.hidden();assertNull(e.pending());}
    }
    @Test public void lockBetweenSchedulingAndDeliverySuppressesChecking()throws Exception{
        try(Env e=new Env()){e.update();AppLockController.setEnabledAfterAuthentication(e.host,true);AppLockController.forceLock(e.host,AppLockReason.MANUAL);e.advance(250);e.hidden();assertNull(e.pending());}
    }
    @Test public void destroyViewCancelsCallbackAndRecreationCannotReceiveIt()throws Exception{
        try(Env e=new Env()){e.update();Runnable old=e.pending();FragmentConversationBinding retired=e.binding;e.fragment.onDestroyView();assertNull(e.pending());old.run();e.advance(250);assertEquals(View.GONE,retired.omemoTrustBanner.getVisibility());
            e.binding=FragmentConversationBinding.inflate(LayoutInflater.from(e.host));e.binding.composerBlockingState.setVisibility(View.GONE);set(e.fragment,ConversationFragment.class,"binding",e.binding);set(e.fragment,ConversationFragment.class,"omemoUiViewOwner",new Object());set(e.fragment,ConversationFragment.class,"omemoUiForeground",true);set(e.fragment,ConversationFragment.class,"omemoUiRenderedState",null);e.update();old.run();e.advance(249);e.hidden();e.advance(1);e.visible(R.string.omemo_chat_checking_trust);
        }
    }
    @Test public void pauseRemovesPendingCallbackWithoutLatePublication()throws Exception{
        try(Env e=new Env()){e.update();Runnable old=e.pending();e.fragment.onPause();assertNull(e.pending());old.run();e.advance(500);e.hidden();}
    }
    @Test public void delayedPublicationRechecksAllHidingAndOwnerConditions()throws Exception{
        for(String gate:new String[]{"voice","composer","offline","encryption","privacy","notResumed","finishing","view","backend","crypto","account","resolver","lease"})try(Env e=new Env()){
            e.update();
            if(gate.equals("voice"))set(e.fragment,ConversationFragment.class,"voiceRecordingActive",true);
            if(gate.equals("composer"))e.binding.composerBlockingState.setVisibility(View.VISIBLE);
            if(gate.equals("offline"))e.account.online=false;
            if(gate.equals("encryption"))e.conversation.setNextEncryption(eu.siacs.conversations.entities.Message.ENCRYPTION_NONE);
            if(gate.equals("privacy"))set(e.fragment,ConversationFragment.class,"omemoUiPrivacyBlocked",true);
            if(gate.equals("notResumed"))set(e.fragment,Fragment.class,"mState",0);
            if(gate.equals("finishing"))e.host.finish();
            if(gate.equals("view"))set(e.fragment,ConversationFragment.class,"omemoUiViewOwner",new Object());
            if(gate.equals("backend"))e.host.xmppConnectionService=new Service();
            if(gate.equals("crypto"))e.crypto=e.newCrypto();
            if(gate.equals("account"))set(e.conversation,Conversation.class,"account",new OnlineAccount());
            if(gate.equals("resolver"))set(e.fragment,ConversationFragment.class,"omemoUiTrustResolver",new OmemoTrustUiResolver(e.worker,command->{},name->OmemoTrustChatState.HIDDEN,OmemoTrustUiResolver.Trace.NONE));
            if(gate.equals("lease"))set(e.fragment,ConversationFragment.class,"omemoUiTrustTarget",new OmemoTrustUiResolver.Target(e.conversation,e.account,e.crypto,e.service,get(e.fragment,ConversationFragment.class,"omemoUiViewOwner"),e.conversation.getJid().asBareJid().toString()));
            e.advance(250);e.hidden();assertNull(gate,e.pending());
        }
    }
    @Test public void fetchingAndProtectedKeepImmediateExistingSemantics()throws Exception{
        try(Env e=new Env()){e.update();e.complete(OmemoTrustChatState.FETCHING);e.visible(R.string.omemo_chat_fetching_keys);assertNull(e.pending());e.invalidate();e.complete(OmemoTrustChatState.PROTECTED);e.hidden();assertNull(e.pending());}
        try(Env e=new Env()){e.account.online=false;e.update();e.complete(OmemoTrustChatState.FETCHING);e.hidden();assertNull(e.pending());}
    }
    @Test public void publicationNeverRefreshesHistoryTimelineOrPresentationRevision()throws Exception{
        try(Env e=new Env()){long revision=e.service.getConversationPresentationRevision();e.update();int admitted=e.worker.admitted;e.advance(250);e.visible(R.string.omemo_chat_checking_trust);assertEquals(admitted,e.worker.admitted);e.complete(OmemoTrustChatState.NO_ACTIVE_KEYS);e.visible(R.string.omemo_chat_no_active_keys);assertEquals(0,e.service.uiEvents);assertEquals(0,e.service.historyLoads);assertEquals(0,e.conversation.populates);assertEquals(0,e.adapter.notifications);assertEquals(revision,e.service.getConversationPresentationRevision());}
    }
}
