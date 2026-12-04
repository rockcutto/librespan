package eu.siacs.conversations.services;

import java.util.concurrent.atomic.AtomicBoolean;

/** Coalesces availability notifications while a timer or single repair worker is active. */
final class SecureSearchRepairWake {
    private final AtomicBoolean scheduled = new AtomicBoolean(false);
    private final AtomicBoolean requested = new AtomicBoolean(false);

    void request() { requested.set(true); }
    boolean claim() { return scheduled.compareAndSet(false, true); }
    void started() { requested.set(false); }
    boolean finished() {
        // Release ownership before consuming the wake. A concurrent signal can claim
        // the next timer itself, or be consumed here; neither ordering loses the wake.
        scheduled.set(false);
        return requested.getAndSet(false);
    }
    void reset() {
        scheduled.set(false);
        requested.set(false);
    }
}
