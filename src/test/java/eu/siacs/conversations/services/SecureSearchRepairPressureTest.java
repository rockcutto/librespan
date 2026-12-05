package eu.siacs.conversations.services;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class SecureSearchRepairPressureTest {
    @Test public void nestedScopesKeepPressureUntilTheLastClose() {
        assertFalse(SecureSearchRepairPressure.pending());
        try (var outer = SecureSearchRepairPressure.enter()) {
            try (var inner = SecureSearchRepairPressure.enter()) {
                assertTrue(SecureSearchRepairPressure.pending());
            }
            assertTrue(SecureSearchRepairPressure.pending());
        }
        assertFalse(SecureSearchRepairPressure.pending());
    }

    @Test public void failureAndDuplicateCloseDoNotLeakPressure() {
        final var scope = SecureSearchRepairPressure.enter();
        scope.close();
        scope.close();
        final var failure = new IllegalStateException("test");
        try {
            SecureSearchRepairPressure.prioritized(() -> { throw failure; }).run();
            fail("Expected work failure");
        } catch (IllegalStateException expected) {
            assertSame(failure, expected);
        }
        assertFalse(SecureSearchRepairPressure.pending());
        SecureSearchRepairPressure.checkYield();
    }

    @Test public void repairObservesPriorityOnAnotherThreadWithoutWaiting() throws Exception {
        final var worker = Executors.newSingleThreadExecutor();
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try {
            final var task = worker.submit(() -> {
                try (var scope = SecureSearchRepairPressure.enter()) {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release");
                }
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try {
                SecureSearchRepairPressure.checkYield();
                fail("Expected cooperative yield");
            } catch (SecureSearchRepairPressure.Yield expected) {
                assertTrue(SecureSearchRepairPressure.pending());
            } finally {
                release.countDown();
            }
            task.get(5, TimeUnit.SECONDS);
            SecureSearchRepairPressure.checkYield();
            assertFalse(SecureSearchRepairPressure.pending());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }
}
