package eu.siacs.conversations.ui.diagnostics;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.view.View;
import android.view.Display;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class UiPerformanceDiagnosticsTest {
    private ActivityController<Activity> activity;
    private Activity create() { activity = Robolectric.buildActivity(Activity.class).setup(); return activity.get(); }
    @After public void stop() {
        if (activity != null) {
            UiPerformanceDiagnostics.setEnabled(activity.get(), false);
            activity.pause().stop().destroy();
        }
    }
    private Object field(String name) throws Exception {
        Field field = UiPerformanceDiagnostics.class.getDeclaredField(name); field.setAccessible(true); return field.get(null);
    }
    private void drainObserver() throws Exception {
        Object session = field("session"); Field field = session.getClass().getDeclaredField("worker"); field.setAccessible(true);
        CountDownLatch done = new CountDownLatch(1); ((Handler) field.get(session)).post(done::countDown);
        assertTrue(done.await(3, TimeUnit.SECONDS));
    }
    @Test public void disabledHooksDoNotCreateCaptureOrScheduleWork() throws Exception {
        assertFalse(UiPerformanceDiagnostics.isEnabled());
        Object beforeSession = field("session"), beforeLast = field("last");
        for (int i = 0; i < 1000; i++) {
            assertEquals(0, UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.BIND_TEXT));
            UiPerformanceDiagnostics.end(1); UiPerformanceDiagnostics.point(UiPerformanceDiagnostics.REFRESH_REQUEST);
            UiPerformanceDiagnostics.timelineSizes(100, 110, 10); UiPerformanceDiagnostics.scheduled(false);
            assertEquals(-1, UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.MESSAGE));
        }
        assertSame(beforeSession, field("session")); assertSame(beforeLast, field("last"));
    }
    @Test public void backgroundSuspendResetAndReenableUseNewGenerations() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        long stale = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.BIND_TEXT);
        Object previous = field("last");
        activity.pause(); drainObserver();
        assertEquals(0, UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.BIND_TEXT));
        activity.resume(); drainObserver();
        UiPerformanceDiagnostics.end(stale);
        UiPerformanceDiagnostics.reset(a); drainObserver();
        assertNotSame(previous, field("last"));
        UiPerformanceDiagnostics.setEnabled(a, false);
        assertNull(field("session")); assertFalse(UiPerformanceDiagnostics.isEnabled());
        UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        assertTrue(UiPerformanceDiagnostics.isEnabled());
    }
    @Test public void queuedPauseIsNotLostWhenResumeArrivesBeforeObserverRuns() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        Object session = field("session");
        Field workerField = session.getClass().getDeclaredField("worker"); workerField.setAccessible(true);
        UiPerformanceData data = (UiPerformanceData) field("last"); long before = data.epoch();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ((Handler) workerField.get(session)).post(() -> {
            entered.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        activity.pause(); activity.resume(); release.countDown(); drainObserver();
        assertTrue(data.epoch() >= before + 2);
    }
    @Test public void oldSourceScopeCannotEnterNewCapture() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        long old = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.MESSAGE);
        UiPerformanceDiagnostics.reset(a); drainObserver();
        UiPerformanceDiagnostics.popSource(old);
        assertEquals(UiPerformanceDiagnostics.OTHER, UiPerformanceDiagnostics.currentSource());
    }
    public static class ManagementPage extends Activity implements UiPerformanceDiagnostics.ManagementActivity {}
    private Object member(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(owner);
    }
    @Test public void managementPageGetsNoListenerHeartbeatOrOperationSamples() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        long stale = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.POPULATE);
        ActivityController<ManagementPage> page = Robolectric.buildActivity(ManagementPage.class).setup();
        try {
            drainObserver(); UiPerformanceData data = (UiPerformanceData) field("last");
            assertFalse(data.active()); assertEquals(0, data.pendingHeartbeat());
            assertEquals(0, UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.POPULATE));
            assertEquals(1, ((java.util.Map<?, ?>) member(field("session"), "resumed")).values().stream().filter(x -> x != null).count());
            UiPerformanceDiagnostics.end(stale);
            assertFalse(data.report(System.nanoTime()).contains("POPULATE M n="));
        } finally { page.pause().stop().destroy(); }
        drainObserver(); assertTrue(((UiPerformanceData) field("last")).active());
    }
    @Test public void enablingOnManagementPageStartsWithNoFrameListener() throws Exception {
        ActivityController<ManagementPage> page = Robolectric.buildActivity(ManagementPage.class).setup();
        try {
            UiPerformanceDiagnostics.setEnabled(page.get(), true); drainObserver();
            UiPerformanceData data = (UiPerformanceData) field("last");
            assertFalse(data.active()); assertEquals(0, data.pendingHeartbeat());
            assertTrue(data.report(System.nanoTime()).contains("frame_listener_attach_attempts=0"));
        } finally { UiPerformanceDiagnostics.setEnabled(page.get(), false); page.pause().stop().destroy(); }
    }
    @Test public void explicitReportWorkSuspendsAndRebindsMessengerEvenAcrossReset() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        Object original = ((Object[]) member(field("session"), "bindings"))[0];
        UiPerformanceDiagnostics.reportWorkStarted();
        try {
            drainObserver(); assertFalse(((UiPerformanceData) field("last")).active());
            UiPerformanceDiagnostics.reset(a); drainObserver();
            assertFalse(((UiPerformanceData) field("last")).active());
        } finally { UiPerformanceDiagnostics.reportWorkFinished(); }
        drainObserver(); assertTrue(((UiPerformanceData) field("last")).active());
        Object current = ((Object[]) member(field("session"), "bindings"))[0];
        assertNotSame(original, current);
        if ((Boolean) member(current, "attached"))
            assertEquals(((UiPerformanceData) field("last")).epoch(), ((Long) member(current, "expectedEpoch")).longValue());
    }
    @Test public void bindingReResolvesUnknownDisplayWhenDecorAttaches() throws Exception {
        Activity a = create(); activity.visible(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        Object binding = ((Object[]) member(field("session"), "bindings"))[0];
        View decor = a.getWindow().getDecorView(); Display display = decor.getDisplay();
        assertTrue(decor.isAttachedToWindow()); assertNotNull(display); assertTrue(display.getRefreshRate() > 0);
        // Simulate the constructor having observed an unattached decor; test only re-resolution policy.
        for (String name : new String[]{"milliHz", "budget"}) {
            Field f = binding.getClass().getDeclaredField(name); f.setAccessible(true); f.setLong(binding, 0);
        }
        Field attached = binding.getClass().getDeclaredField("attached"); attached.setAccessible(true); attached.setBoolean(binding, true);
        ((View.OnAttachStateChangeListener) binding).onViewAttachedToWindow(decor); drainObserver();
        assertEquals(display.getDisplayId(), ((Integer) member(binding, "displayId")).intValue());
        assertEquals(Math.round(1_000_000_000d / display.getRefreshRate()), ((Long) member(binding, "budget")).longValue());
        assertEquals(Math.round(display.getRefreshRate() * 1000d), ((Long) member(binding, "milliHz")).longValue());
    }
    @Test @Config(sdk = {24, 25}) public void diagnosticThreadLocalWorksOnLegacyApis() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        long previous = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.MESSAGE);
        assertEquals(UiPerformanceDiagnostics.MESSAGE, UiPerformanceDiagnostics.currentSource());
        UiPerformanceDiagnostics.popSource(previous);
        assertEquals(UiPerformanceDiagnostics.OTHER, UiPerformanceDiagnostics.currentSource());
        for (int i = 0; i < 64; i++) UiPerformanceDiagnostics.sampleMessageLink();
        assertTrue(UiPerformanceDiagnostics.report().contains("calls_BG/MAIN=0/64 selected_BG/MAIN=0/2"));
    }

    @Test public void reportWorkBoundaryRetiresOldListenerWithoutResettingCapture() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        Object old = ((Object[]) member(field("session"), "bindings"))[0];
        UiPerformanceData data = (UiPerformanceData) field("last"); long before = data.epoch();
        UiPerformanceDiagnostics.reportWorkStarted();
        try { drainObserver(); assertFalse(data.active()); }
        finally { UiPerformanceDiagnostics.reportWorkFinished(); }
        drainObserver();
        Object next = ((Object[]) member(field("session"), "bindings"))[0];
        assertNotSame(old, next); assertFalse((Boolean) member(old, "attached"));
        assertSame(data, field("last")); assertTrue(data.epoch() >= before + 2);
        ((android.view.Window.OnFrameMetricsAvailableListener) old).onFrameMetricsAvailable(null, null, 0);
    }
    @Test public void managementSetupDestroyedBeforeResumeCannotLeaveCaptureSuspended() throws Exception {
        Activity a = create(); UiPerformanceDiagnostics.setEnabled(a, true); drainObserver();
        ActivityController<ManagementPage> page = Robolectric.buildActivity(ManagementPage.class);
        UiPerformanceDiagnostics.managementEntered(page.get()); drainObserver();
        assertFalse(((UiPerformanceData) field("last")).active());
        page.create().destroy(); drainObserver();
        assertTrue(((UiPerformanceData) field("last")).active());
    }

    @Test public void samplingSharesExistingObserverAndTargetsOnlyMainLooperThread() throws Exception {
        Activity a=create(); UiPerformanceDiagnostics.setEnabled(a,true); drainObserver();
        Object current=field("session");
        assertSame(android.os.Looper.getMainLooper().getThread(),member(current,"mainThread"));
        UiDeepStalls.StackSource source=(UiDeepStalls.StackSource)member(current,"stackSource");
        Handler observer=(Handler)member(current,"worker");
        CountDownLatch done=new CountDownLatch(1); java.util.concurrent.atomic.AtomicBoolean onMain=new java.util.concurrent.atomic.AtomicBoolean(true);
        observer.post(()->{onMain.set(source.onMain());done.countDown();});
        assertTrue(done.await(3,TimeUnit.SECONDS)); assertFalse(onMain.get());
    }
    @Test public void screenOffDisablesSamplingAndCancelsPendingHeartbeat() throws Exception {
        Activity a=create(); UiPerformanceDiagnostics.setEnabled(a,true); drainObserver();
        UiDeepStalls.StackSource source=(UiDeepStalls.StackSource)member(field("session"),"stackSource");
        android.os.PowerManager power=(android.os.PowerManager)a.getSystemService(android.content.Context.POWER_SERVICE);
        org.robolectric.Shadows.shadowOf(power).setIsInteractive(false);
        a.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF)); drainObserver();
        assertFalse(source.allowed());
        UiPerformanceData data=(UiPerformanceData)field("last"); assertFalse(data.active()); assertEquals(0,data.pendingHeartbeat());
        org.robolectric.Shadows.shadowOf(power).setIsInteractive(true);
    }
    @Test public void stoppedSessionNeverAllowsLateStackReadAfterReenable() throws Exception {
        Activity a=create(); UiPerformanceDiagnostics.setEnabled(a,true); drainObserver();
        UiDeepStalls.StackSource old=(UiDeepStalls.StackSource)member(field("session"),"stackSource");
        UiPerformanceDiagnostics.setEnabled(a,false); UiPerformanceDiagnostics.setEnabled(a,true); drainObserver();
        assertFalse(old.allowed());
        assertNotSame(old,member(field("session"),"stackSource"));
    }

    @Test public void unlockSurfaceStopsSamplingWithoutReadingSecurityState() throws Exception {
        Activity a=create(); UiPerformanceDiagnostics.setEnabled(a,true); drainObserver();
        Object current=field("session");
        Activity unlock=Robolectric.buildActivity(eu.siacs.conversations.ui.AppUnlockActivity.class).get();
        android.app.Application.ActivityLifecycleCallbacks callbacks=(android.app.Application.ActivityLifecycleCallbacks)current;
        callbacks.onActivityCreated(unlock,null); drainObserver();
        assertFalse(((UiPerformanceData)field("last")).active());
        assertFalse(((UiDeepStalls.StackSource)member(current,"stackSource")).allowed());
        callbacks.onActivityDestroyed(unlock); drainObserver();
        assertTrue(((UiPerformanceData)field("last")).active());
    }

}
