package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import org.junit.Test;

public class FossPushWakeBudgetTest {
    private static final class Lease implements FossPushWakeBudget.Lease {
        boolean held = true;
        int releases;
        @Override public boolean isHeld() { return held; }
        @Override public void release() { held = false; releases++; }
    }
    private static final class Factory implements FossPushWakeBudget.Factory {
        int starts;
        Lease lease;
        @Override public FossPushWakeBudget.Lease acquire(long duration) {
            assertEquals(120_000L, duration);
            starts++;
            return lease = new Lease();
        }
    }
    @Test public void oldCompletionCannotReleaseNewerCoalescedVersion() {
        FossPushWakeBudget b = new FossPushWakeBudget(); Factory f = new Factory();
        b.observe("a", "owner", 10, true, true, 0, f);
        b.observe("a", "owner", 11, true, true, 1, f);
        b.finish("a", "owner", 10);
        assertTrue(f.lease.held); assertEquals(1, f.starts);
        b.finish("a", "owner", 11);
        assertFalse(f.lease.held); assertEquals(1, f.lease.releases);
    }
    @Test public void sameCycleCannotRenewExpiredOrReleasedLease() {
        FossPushWakeBudget b = new FossPushWakeBudget(); Factory f = new Factory();
        b.observe("a", "owner", 10, true, true, 0, f);
        f.lease.held = false; // platform expiration/release
        b.observe("a", "owner", 11, true, true, 10, f);
        b.observe("a", "owner", 12, true, true, 120_001, f);
        assertFalse(b.active("a", "owner", 12, 120_001));
        assertEquals(1, f.starts);
        b.finish("a", "owner", 12);
        b.observe("a", "owner", 13, true, true, 120_002, f);
        assertEquals(2, f.starts);
        assertFalse(b.active("a", "owner", 12, 120_003));
        assertTrue(b.active("a", "owner", 13, 120_003));
    }
    @Test public void deadlineIsMeasuredFromFirstAcquisitionNotLatestPush() {
        FossPushWakeBudget b = new FossPushWakeBudget(); Factory f = new Factory();
        b.observe("a", "owner", 10, true, true, 100, f);
        b.observe("a", "owner", 11, true, true, 120_099, f);
        assertTrue(b.active("a", "owner", 10, 120_099));
        assertFalse(b.active("a", "owner", 11, 120_100));
        assertFalse(f.lease.held); assertEquals(1, f.starts);
        b.observe("a", "owner", 12, true, true, 120_101, f);
        assertEquals(1, f.starts);
    }
    @Test public void replacementOwnerAndShutdownAreIsolated() {
        FossPushWakeBudget b = new FossPushWakeBudget(); Factory f = new Factory();
        b.observe("a", "old", 10, true, true, 0, f); Lease old = f.lease;
        b.observe("a", "new", 11, true, true, 1, f); Lease current = f.lease;
        assertFalse(old.held); b.finish("a", "old", 10); assertTrue(current.held);
        b.observe("a", "new", 10, false, false, 2, f); assertTrue(current.held);
        b.close(); assertFalse(current.held);
        b.observe("a", "new", 12, true, true, 3, f); assertEquals(2, f.starts);
    }
    @Test public void noAdmissionWithoutEligibilityAndNoRenewalAfterAcquireFailure() {
        FossPushWakeBudget b = new FossPushWakeBudget(); Factory f = new Factory();
        b.observe("a", "owner", 10, true, false, 0, f); assertEquals(0, f.starts);
        b.observe("a", "owner", 10, true, true, 1, duration -> null);
        b.observe("a", "owner", 11, true, true, 2, f); assertEquals(0, f.starts);
        b.observe("a", "owner", 11, false, false, 3, f);
        b.observe("a", "owner", 12, true, true, 4, f); assertEquals(1, f.starts);
    }
    @Test public void timeoutDecisionDistinguishesDeadLiveAndReplacedTransport() {
        assertEquals(FossPushWakeBudget.Decision.RECONNECT, FossPushWakeBudget.decide(1, 1, 10, 10));
        assertEquals(FossPushWakeBudget.Decision.PROBE_AGAIN, FossPushWakeBudget.decide(1, 1, 10, 11));
        assertEquals(FossPushWakeBudget.Decision.IGNORE, FossPushWakeBudget.decide(1, 2, 10, 10));
    }
}
