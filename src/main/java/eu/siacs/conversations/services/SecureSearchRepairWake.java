package eu.siacs.conversations.services;

/** Memory-only scheduling state. No executor, crypto, database or callback under this monitor. */
final class SecureSearchRepairWake {
    static final long NO_SCHEDULE = -1L;
    static final long SLICE_DELAY_MS = 750L;
    static final long CADENCE_MS = 60_000L;
    static final int MAX_SLICES = 8;

    enum Next { IDLE, CONTINUE, BACKOFF }
    private enum State { IDLE, RESERVED, RUNNING, STOPPED }

    private State state = State.IDLE;
    private boolean requested;
    private int remainingSlices = MAX_SLICES;
    private long lastFinishedAt = -1L;
    private long notBefore;

    /** Return a delay only to the caller that owns the next timer reservation. */
    synchronized long request(final long now, final long minimumDelay, final boolean wake) {
        if (state == State.STOPPED) return NO_SCHEDULE;
        if (state == State.RUNNING) {
            // The current slice may already have scanned before the durable publication.
            if (wake) requested = true;
            return NO_SCHEDULE;
        }
        // A reserved timer will scan durable debt, including any publications before it starts.
        if (state == State.RESERVED) return NO_SCHEDULE;
        if (!wake && lastFinishedAt >= 0L && now - lastFinishedAt < CADENCE_MS) {
            return NO_SCHEDULE;
        }
        state = State.RESERVED;
        return Math.max(Math.max(0L, minimumDelay), notBefore - now);
    }

    synchronized boolean started(final long now) {
        if (state != State.RESERVED) return false;
        // Delays are scheduled from elapsedRealtime and cannot expire before notBefore.
        // Reset the burst only after a full quiet/cooldown interval, never on a new wake.
        if (lastFinishedAt < 0L || now - lastFinishedAt >= CADENCE_MS) {
            remainingSlices = MAX_SLICES;
        }
        state = State.RUNNING;
        requested = false;
        return true;
    }

    synchronized long finished(final Next next, final long now) {
        if (state != State.RUNNING) return NO_SCHEDULE;
        lastFinishedAt = now;
        remainingSlices = Math.max(0, remainingSlices - 1);
        final long delay = next == Next.BACKOFF || remainingSlices == 0
                ? CADENCE_MS : SLICE_DELAY_MS;
        notBefore = now + delay;
        final boolean again = requested || next != Next.IDLE;
        requested = false;
        // Keep ownership across completion and scheduling. A producer racing this handoff
        // can neither reserve a duplicate timer nor reset the remaining burst budget.
        // If idle, keep notBefore and the remaining budget for the next publication.
        state = again ? State.RESERVED : State.IDLE;
        return again ? delay : NO_SCHEDULE;
    }

    synchronized void stop() {
        state = State.STOPPED;
        requested = false;
    }
}
