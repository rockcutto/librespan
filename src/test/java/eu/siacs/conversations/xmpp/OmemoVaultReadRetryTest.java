package eu.siacs.conversations.xmpp;

import static org.junit.Assert.*;
import org.junit.Test;

public class OmemoVaultReadRetryTest {
    @Test public void twoReconnectsBeforeIsolatingExactFailure() {
        OmemoVaultReadRetry retry = new OmemoVaultReadRetry();
        assertFalse(retry.exhausted("a", 1, 0));
        assertFalse(retry.exhausted("a", 1, 1));
        assertFalse(retry.exhausted("a", 2, 30_000));
        assertFalse(retry.exhausted("b", 3, 60_000));
        assertTrue(retry.exhausted("a", 3, 60_000));
    }
    @Test public void noIdentityNoDiscardAuthority() {
        OmemoVaultReadRetry retry = new OmemoVaultReadRetry();
        for (int i = 0; i < 10; ++i) assertFalse(retry.exhausted(null, i, 0));
    }
    @Test public void expiryResetsBudget() {
        OmemoVaultReadRetry retry = new OmemoVaultReadRetry();
        retry.exhausted("a", 1, 0);
        retry.exhausted("a", 2, 30_000);
        assertTrue(retry.exhausted("a", 3, 60_000));
        assertFalse(retry.exhausted("a", 4, 400_000));
    }
    @Test public void boundedMemoryDoesNotBlockAnotherStanza() {
        OmemoVaultReadRetry retry = new OmemoVaultReadRetry();
        retry.exhausted("old", 1, 0);
        retry.exhausted("old", 2, 30_000);
        for (int i = 0; i < 32; ++i) assertFalse(retry.exhausted("new"+i, 3, 60_000));
        assertFalse(retry.exhausted("old", 4, 90_000));
    }
    @Test public void uncertainWriteAndTemporaryKeyFailuresAlwaysUseOrdinaryRetry() {
        for (String reason : new String[]{"WRITE_UNAVAILABLE", "WRITE_PERSISTENCE_FAILURE",
                "VERIFY_CORRUPT", "VERIFY_MISMATCH", "INDEX_WRITE_FAILED", "READ_UNAVAILABLE",
                "READ_INVALID_OR_STORAGE", "INBOUND_OUTCOME_UNCERTAIN", "INBOUND_SUPERSEDED"}) {
            assertFalse(reason, OmemoVaultReadRetry.isRecordFailure(reason));
        }
        for (String reason : new String[]{"READ_ORPHAN_INDEX", "READ_MISSING_RECORD", "READ_CORRUPT", "READ_INVALID_RECORD"}) {
            assertTrue(reason, OmemoVaultReadRetry.isRecordFailure(reason));
        }
    }
}
