package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import eu.siacs.conversations.security.cryptolock.PublicationPrivacyTestSupport;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Regression tests for the NotificationService presentation-invalidation listener lifecycle.
 *
 * <p>The listener is armed only by {@link NotificationService#initialize()}, which
 * {@link XmppConnectionService#onCreate()} calls after the Android context is attached. Retirements
 * are observed through the real {@link SecureContentCryptoSessionRuntimeV1#invalidatePresentationForPrivacy()}
 * path and the package-private {@code scheduleRetiredNotificationCancellation} seam — no reflection.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class NotificationServiceLifecycleTest {

    private XmppConnectionService service;
    private RecordingNotificationService notifications;

    @Before
    public void setUp() {
        service = new MucJoinReliabilityTest.TestService();
        notifications = new RecordingNotificationService(service);
    }

    @After
    public void tearDown() {
        notifications.dispose();
        // invalidatePresentationForPrivacy() suspends the publication fence (a global singleton
        // shared across test classes); restore admission so later tests are unaffected.
        PublicationPrivacyTestSupport.restoreIfSuspended();
    }

    @Test
    public void notSubscribedBeforeInitialize() {
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(0, notifications.retirements.get());
    }

    @Test
    public void subscribedAfterInitialize() {
        notifications.initialize();
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void repeatedInitializeRegistersOnce() {
        notifications.initialize();
        notifications.initialize();
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void concurrentInitializeRegistersOnce() throws Exception {
        runConcurrently(8, notifications::initialize);
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void disposeStopsFurtherCallbacks() {
        notifications.initialize();
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(1, notifications.retirements.get());

        notifications.dispose();
        // dispose() itself retires the current presentation once, but the listener is removed.
        assertEquals(2, notifications.retirements.get());

        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(2, notifications.retirements.get());
    }

    @Test
    public void repeatedDisposeRetiresOnce() {
        notifications.initialize();
        notifications.dispose(); // retire once
        notifications.dispose(); // no-op for an already disposed instance
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void concurrentDisposeRetiresOnce() throws Exception {
        notifications.initialize();
        runConcurrently(8, notifications::dispose);
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void concurrentInitializeAndDisposeCannotLeakListener() throws Exception {
        // Exercise the initialize/dispose race repeatedly. The lifecycle lock serializes the
        // transitions, so regardless of ordering dispose() leaves no listener registered and
        // invalidatePresentationForPrivacy() must not fire a stale retirement.
        for (int round = 0; round < 64; round++) {
            final RecordingNotificationService candidate = new RecordingNotificationService(service);
            runConcurrently(candidate::initialize, candidate::dispose);
            SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
            assertEquals(
                    "concurrent initialize/dispose leaked a listener (round " + round + ")",
                    1,
                    candidate.retirements.get());
        }
    }

    @Test
    public void disposedInstanceCannotReRegister() {
        notifications.initialize();
        notifications.dispose(); // retire once (count 1), then the instance is destroyed
        assertEquals(1, notifications.retirements.get());

        notifications.initialize(); // must be a no-op for a disposed instance
        SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
        assertEquals(1, notifications.retirements.get());
    }

    @Test
    public void onCreateArmsListener() {
        try {
            service.onCreate();
        } catch (final RuntimeException e) {
            if (!isAndroidKeyStoreUnavailable(e)) {
                throw e; // unexpected failure — never suppress
            }
            // onCreate() continues past mNotificationService.initialize() and only fails later at
            // the AndroidKeyStore-backed database backend, which Robolectric does not provide.
        }
        try {
            final long before = service.getNotificationService().notificationGeneration();
            SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
            final long after = service.getNotificationService().notificationGeneration();
            assertNotEquals(
                    "onCreate() must call initialize() so privacy invalidation retires the presentation",
                    before,
                    after);
        } finally {
            service.getNotificationService().dispose();
        }
    }

    private static void runConcurrently(final int threads, final Runnable action) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        final List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            workers.add(new Thread(() -> {
                try {
                    start.await();
                } catch (final InterruptedException e) {
                    return;
                }
                action.run();
            }));
        }
        workers.forEach(Thread::start);
        start.countDown();
        for (final Thread worker : workers) {
            worker.join(10_000);
        }
    }

    private static void runConcurrently(final Runnable first, final Runnable second) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        final Thread a = new Thread(() -> {
            try {
                start.await();
            } catch (final InterruptedException e) {
                return;
            }
            first.run();
        });
        final Thread b = new Thread(() -> {
            try {
                start.await();
            } catch (final InterruptedException e) {
                return;
            }
            second.run();
        });
        a.start();
        b.start();
        start.countDown();
        a.join(10_000);
        b.join(10_000);
    }

    private static boolean isAndroidKeyStoreUnavailable(final Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.security.KeyStoreException
                    || cause instanceof java.security.NoSuchAlgorithmException) {
                return true;
            }
        }
        return false;
    }

    /** Overrides the async cancellation seam to record retirements synchronously, without the executor. */
    private static final class RecordingNotificationService extends NotificationService {
        final AtomicInteger retirements = new AtomicInteger();

        RecordingNotificationService(final XmppConnectionService service) {
            super(service);
        }

        @Override
        void scheduleRetiredNotificationCancellation(final long generation) {
            retirements.incrementAndGet();
        }
    }
}
