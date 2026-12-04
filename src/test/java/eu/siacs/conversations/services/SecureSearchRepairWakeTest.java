package eu.siacs.conversations.services;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;
import static eu.siacs.conversations.services.SecureSearchRepairWake.*;

public class SecureSearchRepairWakeTest {
    @Test public void unlockDuringBlockedWorkerIsNotLost() {
        final var wake = new SecureSearchRepairWake();
        assertEquals(0L, wake.request(100L, 0L, true));
        assertTrue(wake.started(100L));
        assertEquals(NO_SCHEDULE, wake.request(101L, 0L, true));
        assertEquals(SLICE_DELAY_MS, wake.finished(Next.IDLE, 102L));
        assertEquals(NO_SCHEDULE, wake.request(103L, 0L, true));
        assertTrue(wake.started(102L + SLICE_DELAY_MS));
        assertEquals(NO_SCHEDULE, wake.finished(Next.IDLE, 103L + SLICE_DELAY_MS));
    }

    @Test public void unlockBeforeTimerRunsIsConsumedByThatTimer() {
        final var wake = new SecureSearchRepairWake();
        assertEquals(30_000L, wake.request(100L, 30_000L, false));
        assertEquals(NO_SCHEDULE, wake.request(101L, 0L, true));
        assertTrue(wake.started(30_100L));
        assertEquals(NO_SCHEDULE, wake.finished(Next.IDLE, 30_101L));
    }

    @Test public void publicationRacingCompletionCannotStealContinuationOrResetBudget() throws Exception {
        final var workers = Executors.newFixedThreadPool(2);
        try {
            final var wake = new SecureSearchRepairWake();
            long now = 100L;
            assertEquals(0L, wake.request(now, 0L, true));
            // Repeatedly exercise the actual concurrent handoff, including the eighth slice.
            for (int i = 1; i <= 25 * MAX_SLICES; i++) {
                final long time = now;
                final var start = new CountDownLatch(1);
                assertTrue(wake.started(time));
                final var completion = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.finished(Next.CONTINUE, time);
                });
                final var publication = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.request(time, 0L, true);
                });
                start.countDown();
                final long expected = i % MAX_SLICES == 0 ? CADENCE_MS : SLICE_DELAY_MS;
                assertEquals(expected, completion.get(5, TimeUnit.SECONDS).longValue());
                assertEquals(NO_SCHEDULE, publication.get(5, TimeUnit.SECONDS).longValue());
                assertEquals(NO_SCHEDULE, wake.request(time, 0L, true));
                now += expected;
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test public void wakeRacingIdleCompletionHasExactlyOneOwner() throws Exception {
        final var workers = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                final var wake = new SecureSearchRepairWake();
                assertEquals(0L, wake.request(100L, 0L, true));
                assertTrue(wake.started(100L));
                final var start = new CountDownLatch(1);
                final var completion = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.finished(Next.IDLE, 101L);
                });
                final var publication = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return wake.request(101L, 0L, true);
                });
                start.countDown();
                final long a = completion.get(5, TimeUnit.SECONDS);
                final long b = publication.get(5, TimeUnit.SECONDS);
                assertTrue((a == SLICE_DELAY_MS && b == NO_SCHEDULE)
                        || (a == NO_SCHEDULE && b == SLICE_DELAY_MS));
                assertEquals(NO_SCHEDULE, wake.request(102L, 0L, true));
                assertTrue(wake.started(101L + SLICE_DELAY_MS));
                assertEquals(NO_SCHEDULE, wake.finished(Next.IDLE, 101L + SLICE_DELAY_MS));
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test public void shortIdleGapsCannotResetBurstOrBypassCooldown() {
        final var wake = new SecureSearchRepairWake();
        long now = 100L;
        for (int i = 0; i < MAX_SLICES; i++) {
            final long delay = wake.request(now, 0L, true);
            assertEquals(i == 0 ? 0L : SLICE_DELAY_MS, delay);
            now += delay;
            assertTrue(wake.started(now));
            assertEquals(NO_SCHEDULE, wake.finished(Next.IDLE, now));
        }
        assertEquals(CADENCE_MS, wake.request(now, 0L, true));
        assertEquals(NO_SCHEDULE, wake.request(now + 1L, 0L, true));
        now += CADENCE_MS;
        assertTrue(wake.started(now));
        assertEquals(SLICE_DELAY_MS, wake.finished(Next.CONTINUE, now));
    }

    @Test public void pendingWakeCannotBypassErrorBackoff() {
        final var wake = new SecureSearchRepairWake();
        assertEquals(0L, wake.request(100L, 0L, true));
        assertTrue(wake.started(100L));
        assertEquals(NO_SCHEDULE, wake.request(101L, 0L, true));
        assertEquals(CADENCE_MS, wake.finished(Next.BACKOFF, 102L));
        assertEquals(NO_SCHEDULE, wake.request(103L, 0L, true));
        assertTrue(wake.started(102L + CADENCE_MS));
        assertEquals(SLICE_DELAY_MS, wake.finished(Next.CONTINUE, 102L + CADENCE_MS));
    }

    @Test public void periodicTickDoesNotReplenishWorkAndIdleBudgetRecoversAfterCadence() {
        final var wake = new SecureSearchRepairWake();
        assertEquals(0L, wake.request(100L, 0L, false));
        assertTrue(wake.started(100L));
        assertEquals(NO_SCHEDULE, wake.request(101L, 0L, false));
        assertEquals(NO_SCHEDULE, wake.finished(Next.IDLE, 102L));
        assertEquals(NO_SCHEDULE, wake.request(102L + CADENCE_MS - 1L, 0L, false));
        assertEquals(0L, wake.request(102L + CADENCE_MS, 0L, false));
        assertTrue(wake.started(102L + CADENCE_MS));
        assertEquals(SLICE_DELAY_MS, wake.finished(Next.CONTINUE, 102L + CADENCE_MS));
    }

    @Test public void shutdownIsTerminalForReservedAndInFlightWork() {
        final var reserved = new SecureSearchRepairWake();
        assertEquals(0L, reserved.request(100L, 0L, true));
        reserved.stop();
        assertFalse(reserved.started(100L));
        assertEquals(NO_SCHEDULE, reserved.request(101L, 0L, true));
        final var running = new SecureSearchRepairWake();
        assertEquals(0L, running.request(100L, 0L, true));
        assertTrue(running.started(100L));
        running.stop();
        assertEquals(NO_SCHEDULE, running.finished(Next.CONTINUE, 102L));
        assertEquals(NO_SCHEDULE, running.request(103L, 0L, false));
    }
}
