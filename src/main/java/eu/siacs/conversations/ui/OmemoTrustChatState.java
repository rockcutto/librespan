package eu.siacs.conversations.ui;

/**
 * Presentation state for OMEMO trust guidance in a one-to-one chat. Never changes encryption or
 * trust decisions.
 */
public enum OmemoTrustChatState {
    HIDDEN,
    FETCHING,
    TRUST_REQUIRED,
    NO_ACTIVE_KEYS,
    CHECKING,
    UNAVAILABLE,
    PROTECTED;

    public static final class Summary {
        private final boolean verifiedOnly;
        private boolean usable, active;
        public Summary(boolean verifiedOnly) { this.verifiedOnly = verifiedOnly; }
        public void include(boolean active, boolean trustedAndActive, boolean verified) {
            if (!active) return;
            this.active = true;
            if (trustedAndActive && (!verifiedOnly || verified)) usable = true;
        }
        public OmemoTrustChatState resolve(boolean fetching) {
            return OmemoTrustChatState.resolve(true, usable, active, fetching);
        }
    }

    public static OmemoTrustChatState resolve(
            final boolean omemoDirectChat,
            final boolean hasUsableRemoteSession,
            final boolean hasKnownActiveRemoteSession,
            final boolean fetchInProgress) {
        if (!omemoDirectChat || hasUsableRemoteSession) {
            return HIDDEN;
        }
        if (fetchInProgress) {
            return FETCHING;
        }
        if (hasKnownActiveRemoteSession) {
            return TRUST_REQUIRED;
        }
        return NO_ACTIVE_KEYS;
    }
}
