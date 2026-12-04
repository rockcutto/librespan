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
    private int rejected;
    private int deferredPreview;
    private int filtered;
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

    boolean onlyDeferredPreview() {
        synchronized (chain) {
            return sealed && pending == 0 && rejected > 0 && rejected == deferredPreview
                    && chain.failure == Failure.REJECTED;
        }
    }

    int rejectedCount() { synchronized (chain) { return rejected; } }
    int filteredCount() { synchronized (chain) { return filtered; } }

    Failure failure() {
        synchronized (chain) {
            return chain.failure;
        }
    }

    public final class Result implements AutoCloseable {
        private boolean acknowledged;
        private boolean refused;
        private boolean preview;
        private boolean policySkip;

        public void markFiltered(boolean previewOnly) {
            synchronized (chain) {
                policySkip = true;
                preview |= previewOnly;
            }
        }
        private boolean closed;

        public boolean isOpen() {
            synchronized (chain) {
                return !sealed && !closed;
            }
        }

        /** true means a checked write, a verified duplicate, or an explicit policy/control skip. */
        public void complete(final boolean durableOrPolicySkip) {
            synchronized (chain) {
                if (closed) return;
                if (!durableOrPolicySkip) {
                    refused = true;
                    chain.fail(Failure.REJECTED);
                }
                acknowledged |= durableOrPolicySkip;
            }
        }

        @Override
        public void close() {
            synchronized (chain) {
                if (closed) return;
                closed = true;
                if (!acknowledged) chain.fail(Failure.UNACKNOWLEDGED);
                if (refused || !acknowledged) {
                    rejected++;
                    if (preview && refused) deferredPreview++;
                } else if (policySkip) {
                    filtered++;
                }
                --pending;
            }
        }
    }
}
