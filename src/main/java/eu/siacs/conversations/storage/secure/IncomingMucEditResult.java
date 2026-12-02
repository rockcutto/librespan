package eu.siacs.conversations.storage.secure;

public enum IncomingMucEditResult {
    ACCEPTED, ALREADY_APPLIED, AMBIGUOUS_TARGET, RETRYABLE_FAILURE, STALE_GENERATION;

    public boolean isDurable() {
        return this == ACCEPTED || this == ALREADY_APPLIED;
    }

    public boolean requiresLiveReplay() {
        return this == RETRYABLE_FAILURE || this == STALE_GENERATION;
    }

    public static final class Rejected extends RuntimeException {
        public final IncomingMucEditResult result;

        public Rejected(IncomingMucEditResult result) {
            super(result.name());
            this.result = result;
        }
    }
}
