package eu.siacs.conversations.services;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cooperative priority for optional search repair. Main/message writers never wait on this gate.
 * It signals selected messaging work, not SQLCipher connection ownership. A native call already
 * in progress cannot be interrupted by this gate.
 */
public final class SecureSearchRepairPressure {
    private static final AtomicInteger active = new AtomicInteger();

    private SecureSearchRepairPressure() {}

    public static boolean pending() {
        return active.get() != 0;
    }

    public static Scope enter() {
        final var scope = new Scope();
        active.incrementAndGet();
        return scope;
    }

    public static Runnable prioritized(Runnable work) {
        return () -> {
            try (var scope = enter()) {
                work.run();
            }
        };
    }

    public static void checkYield() {
        if (pending()) throw new Yield();
    }

    // Not a privacy cancellation or a failed message publication. Retain the current repair
    // cursor and retry after backoff; the SQL transaction is rolled back by its existing finally.
    public static final class Yield extends RuntimeException {
        private Yield() {
            super("Secure search repair yielded to messaging", null, false, false);
        }
    }

    /** Each scope is acquired and closed on the same thread. */
    public static final class Scope implements AutoCloseable {
        private boolean closed;
        private Scope() {}

        @Override public void close() {
            if (!closed) {
                closed = true;
                active.decrementAndGet();
            }
        }
    }
}
