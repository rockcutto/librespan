package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.os.Looper;
import eu.siacs.conversations.services.XmppConnectionService.OnConversationUpdate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;

/**
 * Regression coverage for {@link XmppConnectionService#updateConversationUi(boolean)} coalescing.
 * Background-thread bursts (a MAM page) must collapse into one main-thread listener dispatch while
 * main-thread callers keep their previous synchronous behaviour. No data/security invariant is
 * exercised here: only the listener notification fan-out.
 */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 28)
@LooperMode(LooperMode.Mode.PAUSED)
public class ConversationUiCoalescingTest {

    private static class Service extends XmppConnectionService {
        private volatile Runnable flushMidpointHook = () -> { };

        Service() {
            attachBaseContext(RuntimeEnvironment.getApplication());
        }

        void setFlushMidpointHook(Runnable hook) {
            this.flushMidpointHook = hook;
        }

        @Override
        void onConversationUiFlushMidpoint() {
            flushMidpointHook.run();
        }

        @Override
        public boolean checkListeners() {
            return false;
        }

        @Override
        public void updateAccountUi() {
        }
    }

    private static OnConversationUpdate countingListener(
            final AtomicInteger calls, final AtomicBoolean sawCaps) {
        return new OnConversationUpdate() {
            @Override
            public void onConversationUpdate(boolean newCaps) {
                calls.incrementAndGet();
                if (newCaps) {
                    sawCaps.set(true);
                }
            }
        };
    }

    @Test
    public void backgroundBurstCoalescesToSingleDispatch() throws Exception {
        final Service service = new Service();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean sawCaps = new AtomicBoolean();
        final OnConversationUpdate listener = countingListener(calls, sawCaps);
        service.setOnConversationListChangedListener(listener);

        final CountDownLatch done = new CountDownLatch(1);
        final Thread worker = new Thread(() -> {
            for (int i = 0; i < 20; i++) {
                service.updateConversationUi(false);
            }
            service.updateConversationUi(true);
            done.countDown();
        });
        worker.start();
        assertTrue(done.await(5, TimeUnit.SECONDS));

        // Coalesced: the posted dispatch has not run yet under a paused main looper.
        assertEquals(0, calls.get());
        assertEquals(21, service.conversationUiUpdateCount());
        assertEquals(0, service.conversationUiDispatchCount());

        ShadowLooper.idleMainLooper();

        assertEquals(1, calls.get());
        assertTrue(sawCaps.get());
        assertEquals(1, service.conversationUiDispatchCount());
    }

    @Test
    public void mainThreadCallDispatchesSynchronously() {
        final Service service = new Service();
        final AtomicInteger calls = new AtomicInteger();
        final OnConversationUpdate listener = countingListener(calls, new AtomicBoolean());
        service.setOnConversationListChangedListener(listener);

        assertEquals(Looper.myLooper(), Looper.getMainLooper());
        service.updateConversationUi(false);

        assertEquals(1, calls.get());
        // Synchronous main-thread calls are not part of the coalescing counters: those track only
        // background-thread requests and the resulting coalesced dispatches, keeping the two
        // comparable as a coalescing ratio.
        assertEquals(0, service.conversationUiUpdateCount());
        assertEquals(0, service.conversationUiDispatchCount());
    }

    @Test
    public void concurrentCapsArrivingDuringFlushIsNotDropped() throws Exception {
        final Service service = new Service();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean sawCaps = new AtomicBoolean();
        service.setOnConversationListChangedListener(countingListener(calls, sawCaps));

        final CountDownLatch flushMidpoint = new CountDownLatch(1);
        final CountDownLatch concurrentDone = new CountDownLatch(1);

        // The hook runs on the main thread inside flushConversationUi, after
        // mConversationUiUpdatePending has been reset but before mConversationUiCapsPending is
        // consumed. Block here so the worker's newCaps=true lands exactly in that window.
        service.setFlushMidpointHook(() -> {
            flushMidpoint.countDown();
            try {
                if (!concurrentDone.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("concurrent update did not complete");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        final CountDownLatch initialPosted = new CountDownLatch(1);
        final Thread worker = new Thread(() -> {
            service.updateConversationUi(false); // schedules the first flush
            initialPosted.countDown();
            try {
                if (!flushMidpoint.await(5, TimeUnit.SECONDS)) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            service.updateConversationUi(true); // arrives during flush
            concurrentDone.countDown();
        });
        worker.start();
        assertTrue(initialPosted.await(5, TimeUnit.SECONDS));

        // Runs the flush; it blocks at the midpoint until the worker's concurrent update lands.
        ShadowLooper.idleMainLooper();

        // The concurrent newCaps=true must reach a listener, either via this flush (it did) or via
        // the follow-up flush it schedules. With the reverse ordering this signal was dropped.
        assertTrue("newCaps=true was dropped by a concurrent flush", sawCaps.get());
        assertTrue(calls.get() >= 1);

        // The concurrent update also posted a follow-up flush; drain it and let the worker finish.
        ShadowLooper.idleMainLooper();
        worker.join(5000);
        assertFalse(worker.isAlive());
    }
}
