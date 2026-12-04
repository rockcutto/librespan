package eu.siacs.conversations.services;

/** Page-local accounting. Callers serialize admission and deadline decisions with the page. */
final class MamRecoveryActivity {
    enum Phase { LOCAL_PROCESSING, NO_RESULT, AWAITING_FIN, RESULTS_REJECTED }

    record Deadline(long remainingMillis, Phase phase, int admitted, int processing,
                    long localMillis, long networkMillis) {}

    private long sentAt = -1;
    private long lastProgress;
    private long busySince;
    private long localMillis;
    private long localAtSend;
    private int admitted;
    private int processing;
    private boolean rejected;
    private boolean acknowledged;

    void sent(long now) {
        sentAt = now;
        localAtSend = localMillis(now);
        lastProgress = Math.max(lastProgress, now);
    }

    void rejected() { rejected = true; }

    void acknowledged(long now) {
        acknowledged = true;
        lastProgress = Math.max(lastProgress, now);
    }

    void start(long now) {
        admitted++;
        if (processing++ == 0) busySince = now;
    }

    void end(long now) {
        if (--processing == 0) localMillis += Math.max(0, now - busySince);
        lastProgress = Math.max(lastProgress, now);
    }

    private long localMillis(long now) {
        return localMillis + (processing == 0 ? 0 : Math.max(0, now - busySince));
    }

    Deadline deadline(long now, long idleBudget, long networkBudget, long localBudget) {
        final long local = localMillis(now);
        final long network = sentAt < 0 ? 0 : Math.max(0, now - sentAt - (local - localAtSend));
        if (processing > 0) {
            return new Deadline(Math.min(1_000, localBudget - local), Phase.LOCAL_PROCESSING,
                    admitted, processing, local, network);
        }
        final Phase phase = admitted == 0 && rejected ? Phase.RESULTS_REJECTED
                : admitted == 0 && !acknowledged ? Phase.NO_RESULT : Phase.AWAITING_FIN;
        final long wait = Math.min(networkBudget - network, idleBudget - (now - lastProgress));
        return new Deadline(wait, phase, admitted, processing, local, network);
    }
}
