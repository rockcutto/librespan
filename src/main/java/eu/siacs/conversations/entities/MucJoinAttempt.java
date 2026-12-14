package eu.siacs.conversations.entities;

import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.mam.MamReference;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;

/** Transient correlation/lifetime of one room join. Contains no password or durable state. */
public final class MucJoinAttempt {
    private static final String PREFIX = "muc-join-";
    public static final long LEGACY_REPLAY_SKEW_MS = 1_000L;
    private static final long LEGACY_REPLAY_WINDOW_MS = 30_000L;
    private static final int LEGACY_REPLAY_TAIL_LIMIT = 50;
    private final String presenceId = PREFIX + UUID.randomUUID();
    private long epoch;
    private long membershipGeneration;
    private long releasedGeneration = -1;
    public synchronized boolean claimQueueRelease() {
        if (!confirmed || releasedGeneration == membershipGeneration) return false;
        releasedGeneration = membershipGeneration;
        return true;
    }
    public synchronized void allowExplicitCatchupRetry() {
        if (confirmed) catchupClaimed = false;
    }

    public synchronized long getMembershipGeneration() { return membershipGeneration; }
    public synchronized long getEpoch() { return epoch; }
    private boolean started;
    private boolean pending;
    private boolean sent;
    private boolean passwordSupplied;
    private boolean confirmed;
    private boolean catchupClaimed;
    private Future<?> timeout;
    private boolean discoRetried;
    private MamReference historyBeforeDisco;
    private LegacyReplayWindow legacyReplayWindow;

    // Only immutable identity metadata; no bodies or payloads survive in this JOIN snapshot.
    public record LegacyReplayKey(String uuid, String clientId, Jid sender, long timestamp) {}
    public record LegacyReplayWindow(long floor, long capturedWallMs, long capturedElapsedMs,
                                     List<LegacyReplayKey> keys) {}

    /** Same client-id semantics on capture and on durable re-read. */
    public static String legacyReplayClientId(final Message row) {
        final String remoteId = row.getRemoteMsgId();
        if (remoteId != null && !remoteId.isEmpty()) return remoteId;
        // Only a confirmed local send can use the generator's outgoing stanza ID.
        // getWireUuid() falls back to uuid for ordinary sends; never use that fallback
        // as wire evidence for an incoming message or a carbon from another device.
        if (row.isCarbon() || (row.getStatus() != Message.STATUS_SEND_RECEIVED
                && row.getStatus() != Message.STATUS_SEND_DISPLAYED)) return null;
        final String wireId = row.getWireUuid();
        return wireId == null || wireId.isEmpty() ? null : wireId;
    }

    public synchronized void rememberLegacyReplayWindow(final MamReference floor,
            final List<Message> residentRows) {
        legacyReplayWindow = null;
        if (!pending || !sent || floor == null || floor.getTimestamp() <= 0) return;
        final long capturedWallMs = System.currentTimeMillis();
        final long capturedElapsedMs = android.os.SystemClock.elapsedRealtime();
        final List<LegacyReplayKey> keys = new ArrayList<>();
        final int lower = Math.max(0, residentRows.size() - LEGACY_REPLAY_TAIL_LIMIT);
        for (int i = residentRows.size() - 1; i >= lower; --i) {
            final Message row = residentRows.get(i);
            final String id = legacyReplayClientId(row);
            // A legacy incoming message may have no client id; it is still a valid replay
            // candidate, keyed by (sender, timestamp, content). Carbon/own rows without a proven
            // wire id remain excluded.
            final boolean incomingLegacy = !row.isCarbon() && row.getStatus() == Message.STATUS_RECEIVED;
            if ((id == null && !incomingLegacy) || row.getUuid() == null || row.getCounterpart() == null
                    || row.isPrivateMessage() || row.getTimeSent() <= 0
                    || row.getTimeSent() < floor.getTimestamp() - LEGACY_REPLAY_SKEW_MS
                    || row.getTimeSent() > capturedWallMs + LEGACY_REPLAY_SKEW_MS) continue;
            keys.add(new LegacyReplayKey(row.getUuid(), id, row.getCounterpart(), row.getTimeSent()));
        }
        legacyReplayWindow = new LegacyReplayWindow(floor.getTimestamp(), capturedWallMs,
                capturedElapsedMs, List.copyOf(keys));
    }

    public synchronized LegacyReplayWindow currentLegacyReplayWindow() {
        if (!sent || !(pending || confirmed) || legacyReplayWindow == null) return null;
        final long age = android.os.SystemClock.elapsedRealtime() - legacyReplayWindow.capturedElapsedMs();
        return age >= 0 && age <= LEGACY_REPLAY_WINDOW_MS ? legacyReplayWindow : null;
    }

    public synchronized void rememberHistoryBeforeDisco(MamReference floor) {
        if (historyBeforeDisco == null) historyBeforeDisco = floor;
    }

    public synchronized MamReference takeHistoryBeforeDisco() {
        final MamReference floor = historyBeforeDisco;
        historyBeforeDisco = null;
        return floor;
    }

    public synchronized boolean claimDiscoRetry() {
        if (!pending || sent || discoRetried) return false;
        discoRetried = true;
        return true;
    }

    /** Only a correlated XEP-0410 membership result may use this after status 333. */
    public synchronized void confirmMembershipCheck() {
        if (!confirmed) ++membershipGeneration;
        confirmed = true;
        catchupClaimed = false;
    }

    public synchronized void begin() {
        started = true;
        pending = true;
        legacyReplayWindow = null;
    }

    public synchronized boolean isPending() { return pending; }
    public synchronized boolean isPresenceSent() { return sent; }
    public synchronized boolean hasStarted() { return started; }
    public synchronized boolean hasConfirmedMembership() { return confirmed; }
    public String getPresenceId() { return presenceId; }

    public synchronized boolean markPresenceSent(final boolean passwordSupplied) {
        if (!pending || sent) return false;
        sent = true;
        this.passwordSupplied = passwordSupplied;
        return true;
    }

    public synchronized boolean acceptsResponse(final String id) {
        return pending && sent && presenceId.equals(id);
    }

    public synchronized boolean wasPasswordSupplied() { return passwordSupplied; }

    public synchronized void setTimeout(final Future<?> timeout) {
        if (pending) this.timeout = timeout;
        else timeout.cancel(false);
    }

    /** Only a server-confirmed self presence can authorize automatic room history. */
    public synchronized void confirm() {
        final boolean accepted = confirmed || (pending && sent);
        if (accepted && !confirmed) ++membershipGeneration;
        final LegacyReplayWindow replay = legacyReplayWindow;
        finish();
        confirmed = accepted;
        // A successful self presence can precede the room's delayed history.
        if (accepted) legacyReplayWindow = replay;
    }

    public synchronized boolean hasClaimedCatchup() { return catchupClaimed; }

    public synchronized boolean claimCatchup() {
        if (!confirmed || catchupClaimed) return false;
        catchupClaimed = true;
        return true;
    }

    public synchronized void finish() {
        ++epoch;
        confirmed = false;
        pending = false;
        legacyReplayWindow = null;
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
    }

    public static boolean isJoinPresenceId(final String id) {
        return id != null && id.startsWith(PREFIX);
    }
}
