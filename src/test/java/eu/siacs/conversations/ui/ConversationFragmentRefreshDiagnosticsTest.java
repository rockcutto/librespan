package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

/** Executes the real private refresh path, including the original messageList monitor. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=34)
@LooperMode(LooperMode.Mode.PAUSED)
public class ConversationFragmentRefreshDiagnosticsTest {
    ActivityController<Activity> activity;
    @Before public void start()throws Exception{
        activity=Robolectric.buildActivity(Activity.class).setup();UiPerformanceDiagnostics.setEnabled(activity.get(),true);
        Field session=UiPerformanceDiagnostics.class.getDeclaredField("session");session.setAccessible(true);Object value=session.get(null);
        Field worker=value.getClass().getDeclaredField("worker");worker.setAccessible(true);CountDownLatch done=new CountDownLatch(1);
        ((Handler)worker.get(value)).post(done::countDown);assertTrue(done.await(3,TimeUnit.SECONDS));
    }
    @After public void stop(){UiPerformanceDiagnostics.setEnabled(activity.get(),false);activity.pause().stop().destroy();}
    Method refresh()throws Exception{Method m=ConversationFragment.class.getDeclaredMethod("refresh",boolean.class);m.setAccessible(true);return m;}
    void stagesAreClosed(){
        String report=UiPerformanceDiagnostics.report();assertTrue(report.contains("FRAGMENT_LIST_WAIT M n=1"));
        assertTrue(report.contains("FRAGMENT_LIST_HOLD M n=1"));assertTrue(report.contains("FRAGMENT_REFRESH_BODY M n=1"));
    }
    @Test public void waitingAndHoldingAreSeparateInProductionRefresh()throws Exception{
        refresh().invoke(new ConversationFragment(),false);stagesAreClosed();
    }
    @Test public void refreshExceptionStillFinishesHoldAndOuterSpan()throws Exception{
        RuntimeException original=new IllegalStateException("synthetic-private-value");
        Account account=new Account(Jid.of("fixture@example.test"),"");
        Conversation conversation=new Conversation("fixture",account,Jid.of("peer@example.test"),Conversation.MODE_SINGLE,null){
            @Override public long getTimelineRevision(){throw original;}
        };
        ConversationFragment fragment=new ConversationFragment();Field f=ConversationFragment.class.getDeclaredField("conversation");f.setAccessible(true);f.set(fragment,conversation);
        InvocationTargetException error=assertThrows(InvocationTargetException.class,()->refresh().invoke(fragment,false));assertSame(original,error.getCause());
        stagesAreClosed();assertFalse(UiPerformanceDiagnostics.report().contains("synthetic-private-value"));
    }
}
