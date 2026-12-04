package eu.siacs.conversations.storage.secure;

public enum IncomingMucEditResult {
    ACCEPTED, ALREADY_APPLIED, METADATA_CONFIRMED, SUPERSEDED,
    AMBIGUOUS_TARGET, RETRYABLE_FAILURE, STALE_GENERATION, REVISION_CHANGED,
    ARCHIVE_TIME_MISSING, STORED_ORDER_UNKNOWN, ARCHIVE_TIME_TIED, HISTORY_LIMIT, EVIDENCE_CONFLICT;

    public boolean isDurable() {
        return this == ACCEPTED || this == ALREADY_APPLIED || this == METADATA_CONFIRMED || this == SUPERSEDED;
    }

    public boolean requiresLiveReplay() {
        return this == RETRYABLE_FAILURE || this == STALE_GENERATION || this == REVISION_CHANGED;
    }

    public static final class Rejected extends RuntimeException {
        public final IncomingMucEditResult result;

        public Rejected(IncomingMucEditResult result) {
            super(result.name());
            this.result = result;
        }
    }
}
