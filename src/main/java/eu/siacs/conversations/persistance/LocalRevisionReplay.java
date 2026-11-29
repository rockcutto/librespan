package eu.siacs.conversations.persistance;

import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;

/** Result for a local MUC reflection. None of these results authorizes a MAM outcome. */
public enum LocalRevisionReplay {
    INELIGIBLE,
    UNKNOWN,
    CONFLICT,
    STALE,
    STALE_CONFIRMED,
    UNAVAILABLE,
    DUPLICATE,
    BOUND,
    VERIFY,
    VERIFY_STALE;

    /** VERIFY carries the exact object to verify after SQLite releases its transaction. */
    public record Result(LocalRevisionReplay outcome, SecureMessagePayloadReference reference) {}

    Result result() { return new Result(this, null); }
}
