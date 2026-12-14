package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import org.junit.Test;

/** Tests the production accounting primitive, not a separately implemented checkpoint model. */
public class MamPersistenceBarrierTest {
    @Test public void allSuccessfulResultsAllowFin() {
        var page = new MamPersistenceBarrier();
        for (int n = 0; n < 3; n++) try (var result = page.beginResult()) { result.complete(true); }
        assertTrue(page.finishPage());
    }
    @Test public void firstMiddleAndLastFailureRemainSticky() {
        for (int failed = 0; failed < 3; failed++) {
            var page = new MamPersistenceBarrier();
            for (int n = 0; n < 3; n++) try (var r = page.beginResult()) { r.complete(n != failed); }
            assertFalse(page.finishPage());
        }
    }
    @Test public void unresolvedEarlyReturnOrExceptionFailsClosed() {
        var page = new MamPersistenceBarrier();
        page.beginResult().close();
        assertFalse(page.finishPage());
    }
    @Test public void finWhileWriterIsPendingCannotBeRepairedByItsLateSuccess() {
        var page = new MamPersistenceBarrier(); var result = page.beginResult();
        assertFalse(page.finishPage()); result.complete(true); result.close();
        assertFalse(page.finishPage());
    }
    @Test public void successfulMessageCannotEraseAnEarlierFailure() {
        var page = new MamPersistenceBarrier();
        try (var result = page.beginResult()) { result.complete(false); result.complete(true); }
        assertFalse(page.finishPage());
    }
    @Test public void pagesAndCursorFallbackShareFailureButIndependentChainsDoNot() {
        var page = new MamPersistenceBarrier();
        try (var r = page.beginResult()) { r.complete(false); }
        assertFalse(page.finishPage()); assertFalse(page.nextPage().finishPage());
        assertFalse(page.canFallback()); assertTrue(new MamPersistenceBarrier().finishPage());
    }
    @Test public void nextSuccessfulPageHasItsOwnPendingCounter() {
        var page = new MamPersistenceBarrier();
        try (var r = page.beginResult()) { r.complete(true); }
        assertTrue(page.finishPage()); var next = page.nextPage();
        try (var r = next.beginResult()) { r.complete(true); }
        assertTrue(next.finishPage());
    }
    @Test public void freshExplicitRetryDoesNotInheritFailedChain() {
        var old = new MamPersistenceBarrier(); old.beginResult().close(); assertFalse(old.finishPage());
        var retry = new MamPersistenceBarrier();
        try (var r = retry.beginResult()) { r.complete(true); }
        assertTrue(retry.finishPage());
    }
    @Test public void doubleCloseCannotUnderflowPendingOrPoisonADifferentResult() {
        var page = new MamPersistenceBarrier(); var a = page.beginResult(); var b = page.beginResult();
        a.complete(true); a.close(); a.close();
        assertFalse(page.canFallback()); b.complete(true); b.close(); assertTrue(page.finishPage());
    }
    @Test public void sealedPageRejectsLateWorkAndCompletionIsIdempotent() {
        var page = new MamPersistenceBarrier(); assertTrue(page.finishPage());
        assertNull(page.beginResult()); assertTrue(page.finishPage());
    }

    @Test public void inFlightWorkTracksOpenResultsForTheFinGate() {
        var page = new MamPersistenceBarrier();
        assertFalse(page.hasInFlightWork());
        var open = page.beginResult();
        assertTrue(page.hasInFlightWork());
        open.complete(true);
        assertTrue(page.hasInFlightWork()); // still open: FIN must wait for close()
        open.close();
        assertFalse(page.hasInFlightWork());
        assertTrue(page.finishPage());
    }

    @Test public void twoSimultaneousPagesKeepIndependentInFlightGates() {
        // Two MAM pages of one account: the completed page's FIN must not wait on the other page.
        var waiting = new MamPersistenceBarrier();
        var completed = new MamPersistenceBarrier();
        var waitingResult = waiting.beginResult();
        try (var done = completed.beginResult()) { done.complete(true); }

        assertTrue(waiting.hasInFlightWork());
        assertFalse(completed.hasInFlightWork());
        assertTrue(completed.finishPage()); // completed page may finish immediately
        assertFalse(waiting.finishPage());  // waiting page fails closed: its result is still open

        waitingResult.complete(true); waitingResult.close();
        assertFalse(waiting.hasInFlightWork());
    }

    @Test public void writeFailureStickyAcrossReconnectAndPendingAlwaysReachesZero() {
        var page = new MamPersistenceBarrier();
        var failed = page.beginResult();
        failed.complete(false); // durable write rejected
        failed.close();         // pending -> 0, failure is sticky
        assertFalse(page.hasInFlightWork());
        assertFalse(page.finishPage());

        // A reconnect/retry reuses a fresh barrier, never the failed chain.
        var retry = new MamPersistenceBarrier();
        assertFalse(retry.hasInFlightWork());
        try (var r = retry.beginResult()) { r.complete(true); }
        assertTrue(retry.finishPage());
    }

    @Test public void unclosedResultNeverUnderflowsPendingWhenRepeatedlyClosed() {
        var page = new MamPersistenceBarrier();
        var open = page.beginResult();
        open.close();
        open.close(); // double close: idempotent, pending stays at 0
        assertFalse(page.hasInFlightWork());
        assertFalse(page.finishPage()); // UNACKNOWLEDGED sticky, but pending is 0
    }

    @Test public void onDrainedFiresWhenLastResultClosesAndNotBefore() {
        var page = new MamPersistenceBarrier();
        final int[] fired = {0};
        var first = page.beginResult();
        var second = page.beginResult();
        page.onDrained(() -> fired[0]++);
        assertEquals(0, fired[0]);
        first.complete(true); first.close();
        assertEquals(0, fired[0]); // one of two still open: no wake yet
        second.complete(true); second.close();
        assertEquals(1, fired[0]); // last result closed: wake
    }

    @Test public void onDrainedFiresExactlyOnceAfterFinalClose() {
        var page = new MamPersistenceBarrier();
        final int[] fired = {0};
        var result = page.beginResult();
        page.onDrained(() -> fired[0]++);
        assertEquals(0, fired[0]);
        result.complete(true); result.close();
        assertEquals(1, fired[0]);
        result.close(); // idempotent close must not fire again
        assertEquals(1, fired[0]);
    }

    @Test public void onDrainedRegisteredAfterDrainFiresImmediately() {
        // The FIN gate race: the last result closes before the FIN registers its wake-up.
        var page = new MamPersistenceBarrier();
        final int[] fired = {0};
        try (var result = page.beginResult()) { result.complete(true); }
        assertFalse(page.hasInFlightWork());
        page.onDrained(() -> fired[0]++);
        assertEquals(1, fired[0]); // registered on an already-drained page: fire now, no lost wake
    }

    @Test public void onDrainedAcrossTwoPagesDoesNotCrossWake() {
        var waiting = new MamPersistenceBarrier();
        var done = new MamPersistenceBarrier();
        final int[] waitingFired = {0}, doneFired = {0};
        var waitingResult = waiting.beginResult();
        done.onDrained(() -> doneFired[0]++);
        assertEquals(1, doneFired[0]); // done page already drained -> immediate
        waiting.onDrained(() -> waitingFired[0]++);
        assertEquals(0, waitingFired[0]); // waiting page still has an open result
        waitingResult.complete(true); waitingResult.close();
        assertEquals(1, waitingFired[0]);
    }

    @Test public void onlyExplicitPreviewDeferralsCanRequestReplayAndNeverCertifyAPage() {
        var page = new MamPersistenceBarrier();
        try (var deferred = page.beginResult()) {
            deferred.markFiltered(true);
            deferred.complete(false);
        }
        try (var control = page.beginResult()) {
            control.markFiltered(false);
            control.complete(true);
        }
        assertFalse(page.finishPage());
        assertTrue(page.onlyDeferredPreview());
        assertEquals(1, page.filteredCount());
        assertEquals(1, page.rejectedCount());
    }

    @Test public void mixedWriteFailureAndDeferredPreviewCannotRequestReplay() {
        var page = new MamPersistenceBarrier();
        try (var deferred = page.beginResult()) {
            deferred.markFiltered(true);
            deferred.complete(false);
        }
        page.beginResult().close();
        assertFalse(page.finishPage());
        assertFalse(page.onlyDeferredPreview());
        assertEquals(2, page.rejectedCount());
    }
}
