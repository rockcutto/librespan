package eu.siacs.conversations.services;

import org.junit.Test;
import static org.junit.Assert.*;

public class SecureSearchRepairWakeTest {
    @Test public void unlockDuringBlockedWorkerIsNotLost() {
        final var wake = new SecureSearchRepairWake();
        assertTrue(wake.claim());
        wake.started();
        wake.request();
        assertFalse(wake.claim());
        assertTrue(wake.finished());
        assertTrue(wake.claim());
        wake.started();
        assertFalse(wake.finished());
    }

    @Test public void unlockBeforeTimerRunsIsConsumedByThatTimer() {
        final var wake = new SecureSearchRepairWake();
        assertTrue(wake.claim());
        wake.request();
        assertFalse(wake.claim());
        wake.started();
        assertFalse(wake.finished());
    }

    @Test public void idleWakeAndShutdownResetDoNotKeepPendingWork() {
        final var wake = new SecureSearchRepairWake();
        wake.request();
        assertTrue(wake.claim());
        assertFalse(wake.claim());
        wake.reset();
        assertTrue(wake.claim());
        wake.started();
        assertFalse(wake.finished());
    }
}
