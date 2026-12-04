package eu.siacs.conversations.services;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ProtectedTextRehydrateWakeTest {
    @Test
    public void queuedRequestsAreConsumedByTheFreshScan() {
        final var wake = new ProtectedTextRehydrateWake();
        assertTrue(wake.request("account:room"));
        for (int i = 0; i < 100; i++) assertFalse(wake.request("account:room"));
        assertTrue(wake.started("account:room"));
        assertFalse(wake.finished("account:room"));
        assertTrue(wake.request("account:room"));
    }

    @Test
    public void requestsDuringScanReserveOnlyOneContinuation() {
        final var wake = new ProtectedTextRehydrateWake();
        assertTrue(wake.request("account:room"));
        assertTrue(wake.started("account:room"));
        for (int i = 0; i < 100; i++) assertFalse(wake.request("account:room"));
        assertTrue(wake.finished("account:room"));
        assertFalse(wake.request("account:room"));
        assertTrue(wake.started("account:room"));
        assertFalse(wake.finished("account:room"));
    }

    @Test
    public void racingCompletionHasExactlyOneSubmissionOwner() throws Exception {
        final var workers = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                final var wake = new ProtectedTextRehydrateWake();
                assertTrue(wake.request("account:room"));
                assertTrue(wake.started("account:room"));
                final var start = new CountDownLatch(1);
                final var completion = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.finished("account:room");
                });
                final var request = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.request("account:room");
                });
                start.countDown();
                assertTrue(completion.get(5, TimeUnit.SECONDS) ^ request.get(5, TimeUnit.SECONDS));
                assertTrue(wake.started("account:room"));
                assertFalse(wake.finished("account:room"));
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void keysAreIndependentAndRejectedSubmissionCanBeRetried() {
        final var wake = new ProtectedTextRehydrateWake();
        assertTrue(wake.request("a:room"));
        assertTrue(wake.request("b:room"));
        assertTrue(wake.started("a:room"));
        wake.rejected("b:room");
        assertTrue(wake.request("b:room"));
        assertFalse(wake.finished("a:room"));
        assertTrue(wake.started("b:room"));
        assertFalse(wake.finished("b:room"));
    }

    @Test
    public void shutdownRejectsQueuedAndRunningContinuations() {
        final var wake = new ProtectedTextRehydrateWake();
        assertTrue(wake.request("a:room"));
        assertTrue(wake.started("a:room"));
        assertFalse(wake.request("a:room"));
        assertTrue(wake.request("b:room"));
        wake.stop();
        assertFalse(wake.finished("a:room"));
        assertFalse(wake.started("b:room"));
        assertFalse(wake.request("c:room"));
    }
}
