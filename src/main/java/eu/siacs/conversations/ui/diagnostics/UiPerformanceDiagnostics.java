package eu.siacs.conversations.ui.diagnostics;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Debug;
import android.os.SystemClock;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.Window;
import android.view.View;
import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicLong;
import eu.siacs.conversations.BuildConfig;
import eu.siacs.conversations.ui.AppUnlockActivity;

/** Observer only. No application work, keys, payloads or persistent IDs may enter this API. */
public final class UiPerformanceDiagnostics implements UiPerformanceSchema {
    private static volatile boolean enabled;
    private static volatile Session session;
    private static volatile UiPerformanceData last;
    private static AtomicLong ids; // Allocated only by explicit enable/reset.
    private static long captures;
    // Main-owned count of explicit formatter/export jobs, including jobs finishing after page destroy.
    private static volatile int reportWork;
    public interface ManagementActivity {}
    private UiPerformanceDiagnostics() {}
    private static boolean excluded(Activity activity) {
        return activity instanceof ManagementActivity || activity instanceof AppUnlockActivity;
    }

    public static boolean isEnabled() { return enabled; }
    private static boolean main() { return Looper.myLooper() == Looper.getMainLooper(); }
    private static long cpu() {
        if (!main()) return -1;
        try { return Debug.threadCpuTimeNanos(); } catch (RuntimeException | LinkageError unavailable) { return -1; }
    }
    public static long begin(int kind) {
        if (!enabled) return 0;
        Session s = session;
        return s == null || !s.collecting || !s.visible ? 0 : s.data.begin(kind, s.source(), main(), System.nanoTime(), cpu());
    }
    public static long begin(int kind, int source) {
        if (!enabled) return 0;
        Session s = session;
        return s == null || !s.collecting || !s.visible ? 0 : s.data.begin(kind, source, main(), System.nanoTime(), cpu());
    }
    public static void point(int kind, int source) {
        if (!enabled) return;
        Session s = session;
        if (s != null && s.collecting && s.visible) s.data.point(kind, source, main(), System.nanoTime());
    }
    public static void scheduled(boolean immediate) {
        if (!enabled) return;
        point(immediate ? (main() ? REFRESH_INLINE : REFRESH_POST_IMMEDIATE) : REFRESH_POST_DELAYED);
    }
    public static void end(long token) {
        if (!enabled) return;
        Session s = session;
        if (s != null && s.collecting && s.visible) s.data.end(token, main(), System.nanoTime(), cpu());
    }
    public static void cancel(long token) {
        if (!enabled) return;
        Session s = session; if (s != null) s.data.cancel(token);
    }
    public static void point(int kind) {
        if (!enabled) return;
        Session s = session;
        if (s != null && s.collecting && s.visible) s.data.point(kind, s.source(), main(), System.nanoTime());
    }
    public static void timelineSizes(int resident, int rows, int visible) {
        if (!enabled) return;
        Session s = session; if (s != null && s.collecting && s.visible && main()) s.data.timelineSizes(resident, rows, visible);
    }
    public static void messageSelectionSize(int count) {
        if (!enabled) return;
        Session s = session;
        if (s != null && s.collecting && s.visible) s.data.messageSelectionSize(count, main());
    }
    public static boolean sampleMessageLink() {
        if (!enabled) return false;
        Session s = session;
        if (s == null || !s.collecting || !s.visible) return false;
        int[] local = s.scope.get(); int ticket = local[2]; local[2] = (ticket + 1) & 31;
        return s.data.sampleMessageLink(main(), ticket);
    }
    /** Called before this page's super.onCreate, so its setup is excluded too. */
    public static void managementEntered(Activity activity) {
        if (!enabled) return;
        Session s = session;
        if (s != null && excluded(activity)) s.onActivityResumed(activity);
    }
    public static void reportWorkStarted() {
        if (!main()) throw new IllegalStateException("diagnostic lifecycle must run on main");
        reportWork++;
        Session s = session; if (s != null) s.publishVisibility();
    }
    public static void reportWorkFinished() {
        if (!main()) throw new IllegalStateException("diagnostic lifecycle must run on main");
        if (reportWork > 0) reportWork--;
        Session s = session; if (s != null) s.publishVisibility();
    }
    public static void reclassify(long token, int kind) {
        if (!enabled) return;
        Session s = session; if (s != null) s.data.reclassify(token, kind);
    }
    public static void refreshRequested(Activity activity) {
        if (!enabled) return;
        Session s = session;
        if (s == null || !s.visible || !s.collecting) return;
        Session.Binding binding = s.binding(activity);
        s.data.point(REFRESH_REQUEST, s.source(), main(), System.nanoTime());
        if (binding == null) return;
        long next = s.data.begin(REFRESH_QUEUE, s.source(), main(), System.nanoTime());
        long old = binding.refreshQueued.getAndSet(next);
        if (old != 0) { s.data.cancel(old); s.data.point(QUEUE_STAMP_REPLACED, s.source(), main(), System.nanoTime()); }
    }
    public static long refreshStarted(Activity activity) {
        if (!enabled) return -1;
        Session s = session;
        if (s == null || !s.visible || !s.collecting) return -1;
        Session.Binding binding = s.binding(activity);
        long token = binding == null ? 0 : binding.refreshQueued.getAndSet(0);
        int source = s.data.sourceOf(token);
        s.data.end(token, main(), System.nanoTime(), cpu());
        return pushSource(source);
    }
    public static boolean inToolbar() {
        if (!enabled) return false;
        Session s = session; return s != null && s.scope.get()[1] != 0;
    }
    public static long enterToolbar() {
        if (!enabled) return -1;
        Session s = session; if (s == null) return -1;
        int old = s.scope.get()[1]; s.scope.get()[1] = 1;
        return (s.capture << 4) | old;
    }
    public static void exitToolbar(long token) {
        if (!enabled || token < 0) return;
        Session s = session;
        if (s != null && (token >>> 4) == s.capture) s.scope.get()[1] = (int) (token & 15);
    }
    public static int currentSource() {
        if (!enabled) return OTHER;
        Session s = session; return s == null ? OTHER : s.source();
    }
    public static long pushSource(int kind) {
        if (!enabled) return -1;
        Session s = session; if (s == null) return -1;
        int[] scope = s.scope.get(); int old = scope[0];
        scope[0] = kind >= 0 && kind <= OTHER ? kind : OTHER;
        return (s.capture << 4) | old;
    }
    public static void popSource(long token) {
        if (!enabled || token < 0) return;
        Session s = session;
        if (s != null && (token >>> 4) == s.capture) s.scope.get()[0] = (int) (token & 15);
    }

    /** Explicit UI action only; state changes and Window registration stay on main. */
    public static void setEnabled(Activity activity, boolean value) {
        if (!main()) throw new IllegalStateException("diagnostic lifecycle must run on main");
        if (value == enabled) return;
        if (!value) {
            enabled = false;
            Session old = session; session = null;
            if (old != null) old.close();
            return;
        }
        if (ids == null) ids = new AtomicLong();
        Session next = new Session(activity, ++captures);
        last = next.data; session = next; enabled = true;
        next.start(activity);
    }

    public static void reset(Activity activity) {
        boolean was = enabled;
        if (was) setEnabled(activity, false);
        if (was) setEnabled(activity, true);
        else { if (ids == null) ids = new AtomicLong(); last = new UiPerformanceData(System.nanoTime(), ids); }
    }

    /** Caller must use a worker. No application/user strings are accepted. */
    public static String report() { return report(false); }
    public static String report(boolean extended) {
        UiPerformanceData data = last;
        return "app_version=" + BuildConfig.VERSION_NAME + " version_code=" + BuildConfig.VERSION_CODE
                + " android_api=" + Build.VERSION.SDK_INT + " debug_build=" + BuildConfig.DEBUG + "\n"
                + (data == null ? "LibreSpan UI Performance\nschema=" + UiPerformanceData.SCHEMA + "\ncapture=not-started\n" : data.report(System.nanoTime(),extended))
                + eu.siacs.conversations.services.MamDiagnostics.recoveryReport()
                + eu.siacs.conversations.services.MamDiagnostics.scopeReport()
                + eu.siacs.conversations.services.MucJoinDiagnostics.report()
                + eu.siacs.conversations.services.ContentPersistenceDiagnostics.report();
    }

    private static final class Session implements Application.ActivityLifecycleCallbacks {
        final Application application;
        final UiPerformanceData data;
        final long capture;
        final ThreadLocal<int[]> scope = new ThreadLocal<int[]>() {
            @Override protected int[] initialValue() { return new int[]{OTHER, 0, 0}; }
        };
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final HandlerThread thread = new HandlerThread("UiPerformanceDiagnostics", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        final Handler worker;
        final PowerManager power;
        final DisplayManager displays;
        // Main-owned; capped at eight activities. Null values mark excluded management pages.
        final IdentityHashMap<Activity, Binding> resumed = new IdentityHashMap<>();
        volatile Binding[] bindings = new Binding[0];
        volatile boolean visible, collecting, closed;
        volatile Runnable heartbeatDelivery;
        boolean receiverRegistered, displayRegistered, refreshBindings;
        final UiDeepStalls.Clock clock = new UiDeepStalls.Clock() {
            public long nano() { return System.nanoTime(); }
            public long elapsed() { return SystemClock.elapsedRealtimeNanos(); }
            public long uptime() { return SystemClock.uptimeMillis(); }
        };
        final Thread mainThread = Looper.getMainLooper().getThread();
        final UiDeepStalls.StackSource stackSource = new UiDeepStalls.StackSource() {
            public boolean allowed() { return current() && visible && collecting && reportWork==0 && interactive(); }
            public boolean onMain() { return main(); }
            public Thread.State state() { return mainThread.getState(); }
            public StackTraceElement[] stack() { return mainThread.getStackTrace(); }
        };
        final Runnable tick = this::tick;
        final BroadcastReceiver screen = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!current()) return;
                boolean screenOn = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
                updateActive(System.nanoTime(), visible && screenOn);
                if (screenOn) mainHandler.post(() -> renewBindings());
            }
        };
        final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { updateDisplay(id); }
            @Override public void onDisplayRemoved(int id) { updateDisplay(id); }
            @Override public void onDisplayChanged(int id) { updateDisplay(id); }
        };
        Session(Activity activity, long capture) {
            this.capture = capture;
            application = activity.getApplication();
            power = (PowerManager) application.getSystemService(Context.POWER_SERVICE);
            displays = (DisplayManager) application.getSystemService(Context.DISPLAY_SERVICE);
            data = new UiPerformanceData(System.nanoTime(), ids);
            thread.start(); worker = new Handler(thread.getLooper());
        }
        int source() { return scope.get()[0]; }
        boolean interactive() { return power != null && power.isInteractive(); }
        boolean current() { return !closed && enabled && session == this; }
        void start(Activity activity) {
            application.registerActivityLifecycleCallbacks(this);
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON); filter.addAction(Intent.ACTION_SCREEN_OFF);
            try {
                if (Build.VERSION.SDK_INT >= 33)
                    application.registerReceiver(screen, filter, null, worker, Context.RECEIVER_NOT_EXPORTED);
                else application.registerReceiver(screen, filter, null, worker);
                receiverRegistered = true;
            } catch (RuntimeException ignored) { /* Frame/tick interactive checks still fail closed. */ }
            if (displays != null) { displays.registerDisplayListener(displayListener, worker); displayRegistered = true; }
            onActivityResumed(activity);
        }
        void publishVisibility() {
            int count = 0; boolean management = false;
            for (Binding b : resumed.values()) { if (b == null) management = true; else count++; }
            boolean nextVisible = count > 0 && !management && reportWork == 0;
            if (!nextVisible && count > 0) refreshBindings = true;
            if (nextVisible && refreshBindings) {
                for (Activity a : resumed.keySet()) {
                    Binding old = resumed.get(a);
                    if (old != null) { old.detach(); resumed.put(a, new Binding(a)); }
                }
                refreshBindings = false;
            }
            Binding[] next = new Binding[count]; int i = 0;
            for (Binding b : resumed.values()) if (b != null) next[i++] = b;
            bindings = next; visible = nextVisible;
            if (!visible) collecting = false;
            final boolean requestedVisible = visible;
            long now = System.nanoTime();
            worker.post(() -> {
                updateActive(now, requestedVisible);
                if (collecting) for (Binding b : next) if (b.attached) b.expectedEpoch = data.epoch();
            });
        }
        void updateActive(long transitionTime) { updateActive(transitionTime, visible); }
        void updateActive(long transitionTime, boolean requestedVisible) {
            boolean active = current() && requestedVisible && reportWork == 0 && interactive();
            data.foreground(active, transitionTime, interactive()?UiDeepStalls.PAUSE:UiDeepStalls.SCREEN); collecting = active;
            if (!active) {
                worker.removeCallbacks(tick);
                Runnable pending = heartbeatDelivery;
                if (pending != null) mainHandler.removeCallbacks(pending);
            } else if (data.pendingHeartbeat() == 0) {
                worker.removeCallbacks(tick); worker.post(tick);
            }
        }
        void tick() {
            if (!current() || !visible || !interactive()) { updateActive(System.nanoTime()); return; }
            if (!collecting) updateActive(System.nanoTime());
            // Sampling uses the SAME observer HandlerThread as frames. Lateness/misses are exported.
            try { data.deep.tick(clock,stackSource); }
            catch (RuntimeException | LinkageError ignored) { data.observationFailed(); }
            long token = data.offerHeartbeat(clock.nano(),clock.elapsed(),clock.uptime());
            if (token != 0) {
                long epoch = data.epoch();
                Runnable delivery = () -> {
                    if (current() && visible && collecting && interactive() && data.epoch() == epoch)
                        data.heartbeat(token,clock.nano(),clock.elapsed(),clock.uptime());
                    else data.cancelHeartbeat(token);
                };
                heartbeatDelivery = delivery;
                if (!mainHandler.post(delivery)) { data.deep.stop(System.nanoTime(),UiDeepStalls.POST_FAILED); data.cancelHeartbeat(token); }
            }
            // A blocked main has exactly one pending delivery; ticks do not post more.
            worker.removeCallbacks(tick); worker.postDelayed(tick, 250L);
        }
        void updateDisplay(int id) {
            if (!current()) return;
            // Re-resolve the window's display on main, including display migration.
            mainHandler.post(() -> {
                if (current()) for (Binding b : bindings) b.refreshDisplay();
            });
        }
        Binding binding(Activity activity) {
            for (Binding b : bindings) if (b.owner == activity) return b;
            return null;
        }
        void renewBindings() {
            if (!current() || !visible) return;
            // Retire the old listener objects: callbacks queued before a screen transition cannot enter a new epoch.
            Activity[] activities = resumed.keySet().toArray(new Activity[0]);
            for (Activity a : activities) { Binding old = resumed.remove(a); if (old != null) old.detach(); }
            for (Activity a : activities) resumed.put(a, excluded(a) ? null : new Binding(a));
            publishVisibility();
            for (Binding b : bindings) worker.post(() -> { if (b.attached) b.expectedEpoch = data.epoch(); });
        }
        @Override public void onActivityResumed(Activity activity) {
            if (!current() || resumed.containsKey(activity) || resumed.size() >= 8) return;
            Binding binding = excluded(activity) ? null : new Binding(activity);
            resumed.put(activity, binding); publishVisibility();
            if (binding != null) worker.post(() -> { if (binding.attached) binding.expectedEpoch = data.epoch(); });
        }
        @Override public void onActivityPaused(Activity activity) {
            if (!current()) return;
            Binding old = resumed.remove(activity); if (old != null) old.detach(); publishVisibility();
        }
        @Override public void onActivityDestroyed(Activity activity) {
            if (!current()) return;
            boolean known = resumed.containsKey(activity);
            Binding old = resumed.remove(activity);
            if (old != null) old.detach();
            if (known) publishVisibility();
        }
        @Override public void onActivityCreated(Activity a, Bundle b) { if(excluded(a)) onActivityResumed(a); }
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityStopped(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        void close() {
            closed = true; visible = false; collecting = false;
            application.unregisterActivityLifecycleCallbacks(this);
            for (Binding b : bindings) b.detach(); resumed.clear(); bindings = new Binding[0];
            if (receiverRegistered) application.unregisterReceiver(screen);
            if (displayRegistered) displays.unregisterDisplayListener(displayListener);
            Runnable pending = heartbeatDelivery; if (pending != null) mainHandler.removeCallbacks(pending);
            worker.removeCallbacksAndMessages(null);
            long now = System.nanoTime();
            worker.post(() -> { data.foreground(false, now,UiDeepStalls.STOP); thread.quitSafely(); });
        }
        final class Binding implements Window.OnFrameMetricsAvailableListener, View.OnAttachStateChangeListener {
            final Activity owner;
            final Window window;
            final AtomicLong refreshQueued = new AtomicLong();
            final View decor;
            volatile int displayId = -1;
            volatile long milliHz, budget, expectedEpoch;
            volatile boolean attached;
            Binding(Activity activity) {
                owner = activity;
                this.window = activity.getWindow();
                Window window = this.window;
                decor = window.getDecorView();
                decor.addOnAttachStateChangeListener(this);
                refreshDisplay();
                try { window.addOnFrameMetricsAvailableListener(this, worker); attached = true; }
                catch (RuntimeException ignored) { /* Coverage is reported, not an application failure. */ }
                data.listenerAttached(attached);
            }
            void refreshDisplay() {
                Display display = decor.isAttachedToWindow() ? decor.getDisplay() : null;
                displayId = display == null ? -1 : display.getDisplayId();
                setRate(display == null ? 0f : display.getRefreshRate());
                final long rate = milliHz;
                worker.post(() -> { if (attached && current() && visible && collecting) data.displayRate(rate); });
            }
            @Override public void onViewAttachedToWindow(View view) { if (attached && current()) refreshDisplay(); }
            @Override public void onViewDetachedFromWindow(View view) { displayId = -1; setRate(0f); }
            void setRate(float hz) {
                milliHz = hz > 0 ? Math.round(hz * 1000d) : 0;
                budget = hz > 0 ? Math.round(1_000_000_000d / hz) : 0;
            }
            @Override public void onFrameMetricsAvailable(Window window, FrameMetrics frame, int dropCount) {
                if (!attached || !current() || !visible || !collecting || !interactive()) return;
                long deadline = Build.VERSION.SDK_INT >= 31 ? frame.getMetric(FrameMetrics.DEADLINE) : -1;
                long duration = frame.getMetric(FrameMetrics.TOTAL_DURATION);
                // Read numeric values synchronously; FrameMetrics object belongs to Android and is reused.
                long completed = System.nanoTime();
                if (Build.VERSION.SDK_INT >= 26) {
                    long vsync = frame.getMetric(FrameMetrics.VSYNC_TIMESTAMP);
                    if (vsync > 0 && duration >= 0) completed = vsync + duration;
                }
                data.frame(expectedEpoch, duration, deadline > 0 ? deadline : budget,
                        frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1, dropCount, milliHz, completed);
            }
            void detach() {
                attached = false;
                decor.removeOnAttachStateChangeListener(this);
                data.cancel(refreshQueued.getAndSet(0));
                try { window.removeOnFrameMetricsAvailableListener(this); } catch (RuntimeException ignored) { }
            }
        }
    }
}
