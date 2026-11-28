package eu.siacs.conversations.crypto.axolotl;

import eu.siacs.conversations.ui.OmemoTrustUiResolver.X509;

/** Presentation metadata only. Own sessions are included without contact normalization. */
final class ComposerX509Summary {
    private boolean seenX509, counterexample, missing;
    void include(FingerprintStatus status, boolean wouldNormalize) {
        if (status == null) {
            missing = true;
        } else if (status.isTrustedAndActive() && !wouldNormalize) {
            if (status.getTrust() == FingerprintStatus.Trust.VERIFIED_X509) seenX509 = true;
            else counterexample = true;
        }
    }
    boolean hasCounterexample() { return counterexample; }
    X509 result() {
        if (counterexample) return X509.NO;
        if (missing) return X509.UNKNOWN;
        return seenX509 ? X509.YES : X509.NO;
    }
}
