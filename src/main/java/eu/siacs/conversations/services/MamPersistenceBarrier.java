package eu.siacs.conversations.services;

/**
 * One owner per MAM page, with sticky failure shared only by its paging/fallback chain.
 * Split ranges have independent chains; a new explicit retry/reconnect gets a fresh chain.
 * No I/O, retained payload, waiting, automatic retry or durable checkpoint is introduced.
 */
public final class MamPersistenceBarrier {
    enum Failure { REJECTED, UNACKNOWLEDGED, IN_FLIGHT }

    private static final class Chain {
        Failure failure;

        void fail(Failure reason) {
            if (failure == null) failure = reason;
        }
    }

    private final Chain chain;
    private int pending;
    private boolean sealed;

    public MamPersistenceBarrier() {
        this(new Chain());
    }

    private MamPersistenceBarrier(final Chain chain) {
        this.chain = chain;
    }

    public Result beginResult() {
        synchronized (chain) {
            if (sealed) return null; // Stale lookup may not start work after fin/cancel.
            ++pending;
            return new Result();
        }
    }

    public MamPersistenceBarrier nextPage() {
        return new MamPersistenceBarrier(chain);
    }

    /** Fin cannot confirm a page with unresolved work, even if a late writer later succeeds. */
    public boolean finishPage() {
        synchronized (chain) {
            sealed = true;
            if (pending != 0) chain.fail(Failure.IN_FLIGHT);
            return chain.failure == null;
        }
    }

    public boolean canFallback() {
        synchronized (chain) {
            return pending == 0 && chain.failure == null;
        }
    }

    boolean hasInFlightWork() {
        synchronized (chain) {
            return pending != 0;
        }
    }

    Failure failure() {
        synchronized (chain) {
            return chain.failure;
        }
    }

    public final class Result implements AutoCloseable {
        private boolean acknowledged;
        private boolean closed;

        /** true means a checked write, a verified duplicate, or an explicit policy/control skip. */
        public void complete(final boolean durableOrPolicySkip) {
            synchronized (chain) {
                if (closed) return;
                if (!durableOrPolicySkip) chain.fail(Failure.REJECTED);
                acknowledged |= durableOrPolicySkip;
            }
        }

        @Override
        public void close() {
            synchronized (chain) {
                if (closed) return;
                closed = true;
                if (!acknowledged) chain.fail(Failure.UNACKNOWLEDGED);
                --pending;
            }
        }
    }
}
