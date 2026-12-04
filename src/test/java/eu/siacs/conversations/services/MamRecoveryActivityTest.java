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
        activity.start(16_000);
        final var busy = deadline(activity, 106_000);
        assertEquals(MamRecoveryActivity.Phase.LOCAL_PROCESSING, busy.phase());
        assertEquals(90_000, busy.localMillis());
        assertEquals(15_000, busy.networkMillis());
        assertEquals(1_000, busy.remainingMillis());

        activity.end(106_000);
        final var awaitingFin = deadline(activity, 110_000);
        assertEquals(MamRecoveryActivity.Phase.AWAITING_FIN, awaitingFin.phase());
        assertEquals(19_000, awaitingFin.networkMillis());
        assertEquals(16_000, awaitingFin.remainingMillis());
    }

    @Test public void completedWritesCountTowardOnlyTheLocalBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        activity.start(2_000);
        activity.end(92_000);
        activity.start(93_000);
        final var timeout = deadline(activity, 123_000);
        assertEquals(MamRecoveryActivity.Phase.LOCAL_PROCESSING, timeout.phase());
        assertEquals(120_000, timeout.localMillis());
        assertEquals(3_000, timeout.networkMillis());
        assertEquals(0, timeout.remainingMillis());
    }

    @Test public void frequentShortResultsCannotResetTheNetworkBudget() {
        final var activity = new MamRecoveryActivity();
        activity.sent(0);
        for (long start = 18_000; start <= 80_000; start += 20_000) {
            activity.start(start);
            activity.end(start + 2_000);
        }
        activity.start(96_000);
        activity.end(98_000);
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
        activity.start(1_000);
        activity.sent(2_000);
        activity.end(5_000);
        final var result = deadline(activity, 6_000);
        assertEquals(4_000, result.localMillis());
        assertEquals(1_000, result.networkMillis());
        assertEquals(19_000, result.remainingMillis());
    }

    private static MamRecoveryActivity.Deadline deadline(MamRecoveryActivity activity, long now) {
        return activity.deadline(now, IDLE, NETWORK, LOCAL);
    }
}
