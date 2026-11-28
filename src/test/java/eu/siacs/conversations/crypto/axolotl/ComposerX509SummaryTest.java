package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.*;
import eu.siacs.conversations.ui.OmemoTrustUiResolver.X509;
import org.junit.Test;

public class ComposerX509SummaryTest {
    @Test public void onlyActiveTrustedSessionsContributeAndOneIsRequired() {
        ComposerX509Summary summary = new ComposerX509Summary();
        summary.include(FingerprintStatus.createActiveUndecided(), false);
        summary.include(FingerprintStatus.createActive(false), false);
        summary.include(FingerprintStatus.createActiveVerified(true).toInactive(), false);
        assertEquals(X509.NO, summary.result());
        summary.include(FingerprintStatus.createActiveVerified(true), false);
        assertEquals(X509.YES, summary.result());
        summary.include(FingerprintStatus.createActiveVerified(false), false);
        assertEquals(X509.NO, summary.result());
    }

    @Test public void normalizedRemoteBlindTrustIsExcludedButOwnBlindTrustCounts() {
        ComposerX509Summary summary = new ComposerX509Summary();
        summary.include(FingerprintStatus.createActiveVerified(true), false);
        summary.include(FingerprintStatus.createActiveTrusted(), true);
        assertEquals(X509.YES, summary.result());
        summary.include(FingerprintStatus.createActiveTrusted(), false);
        assertEquals(X509.NO, summary.result());
    }

    @Test public void missingMetadataPreventsPositiveResultInEitherOrder() {
        ComposerX509Summary summary = new ComposerX509Summary();
        summary.include(null, false);
        summary.include(FingerprintStatus.createActiveVerified(true), false);
        assertEquals(X509.UNKNOWN, summary.result());
    }
}
