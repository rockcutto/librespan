package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import org.junit.Test;

public class MamRecoveryActivityTest {
    private static final long IDLE = 20_000;
    private static final long NETWORK = 90_000;
    private static final long LOCAL = 120_000;

    @Test public void locallyBusyPageSurvivesTheFormerOverallDeadline() {
        final var activity = new MamRecoveryActivity();
        activity.sent(1_000);
        activity.start(16_000, 16_000);
        final var busy = deadline(activity, 106_000);
        assertEquals(MamRecoveryActivity.Phase.LOCAL_PROCESSING, busy.phase());
        assertEquals(90_000, busy.localMillis());
        assertEquals(15_000, busy.networkMillis());
        assertEquals(1_000, busy.remainingMillis());

        activity.end(106_000, 106_000);
        final var awaitingFin = deadline(activity, 110_000);
        assertEquals(MamRecoveryActivity.Phase.AWAITING_FIN, awaitingFin.phase());
        assertEquals(19_000, awaitingFin.networkMillis());
        assertEquals(16_000, awaitingFin.remainingMillis());
    }

    @Test public void aProductivePageCanRunBeyondTheTotalLocalBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        activity.start(2_000, 2_000);
        activity.start(3_000, 3_000);
        activity.end(92_000, 92_000);
        final var busy = deadline(activity, 123_000);
        assertEquals(MamRecoveryActivity.Phase.LOCAL_PROCESSING, busy.phase());
        assertEquals(121_000, busy.localMillis());
        assertEquals(2_000, busy.networkMillis());
        assertEquals(1_000, busy.remainingMillis());
        assertEquals(0, deadline(activity, 212_000).remainingMillis());
    }

    @Test public void anEarlierPageCanKeepAQueuedPageLiveWithoutExtendingTheNetworkBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        activity.start(200, 200);
        assertEquals(0, deadline(activity, 120_200).remainingMillis());
        final var queued = activity.deadline(180_000, 180_000, 179_000, IDLE, NETWORK, LOCAL);
        assertEquals(1_000, queued.remainingMillis());
        assertEquals(200, queued.networkMillis());
        assertEquals(0, activity.deadline(299_000, 299_000, 179_000, IDLE, NETWORK, LOCAL).remainingMillis());
    }

    @Test public void deviceSuspendDoesNotConsumeTheLocalStallBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        activity.start(100, 100);
        final var awake = activity.deadline(240_000, 300, 0, IDLE, NETWORK, LOCAL);
        assertEquals(MamRecoveryActivity.Phase.LOCAL_PROCESSING, awake.phase());
        assertEquals(1_000, awake.remainingMillis());
        assertEquals(100, awake.networkMillis());
    }

    @Test public void frequentShortResultsCannotResetTheNetworkBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        for (long start = 18_000; start <= 80_000; start += 20_000) {
            activity.start(start, start);
            activity.end(start + 2_000, start + 2_000);
        }
        activity.start(96_000, 96_000);
        activity.end(98_000, 98_000);
        final var timeout = deadline(activity, 100_000);
        assertEquals(MamRecoveryActivity.Phase.AWAITING_FIN, timeout.phase());
        assertEquals(10_000, timeout.localMillis());
        assertEquals(90_000, timeout.networkMillis());
        assertEquals(0, timeout.remainingMillis());
    }

    @Test public void rejectedTrafficCannotResetTheIdleClock() {
        final var activity = new MamRecoveryActivity();
        activity.sent(5_000);
        activity.rejected();
        final var timeout = deadline(activity, 25_000);
        assertEquals(MamRecoveryActivity.Phase.RESULTS_REJECTED, timeout.phase());
        assertEquals(0, timeout.remainingMillis());
    }

    @Test public void resultBeforeTheWriterCallbackCannotDebitNetworkTimeTwice() {
        final var activity = new MamRecoveryActivity();
        activity.start(1_000, 1_000);
        activity.sent(2_000);
        activity.end(5_000, 5_000);
        final var result = deadline(activity, 6_000);
        assertEquals(4_000, result.localMillis());
        assertEquals(1_000, result.networkMillis());
        assertEquals(19_000, result.remainingMillis());
    }

    private static MamRecoveryActivity.Deadline deadline(MamRecoveryActivity activity, long now) {
        return activity.deadline(now, now, 0, IDLE, NETWORK, LOCAL);
    }
}
