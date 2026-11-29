package eu.siacs.conversations.services;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Process-local, non-renewable CPU budget for one durable pending-Wake cycle/account. */
final class FossPushWakeBudget {
    static final long BUDGET_MS = 120_000L;
    interface Lease { boolean isHeld(); void release(); }
    interface Factory { Lease acquire(long durationMs); }
    enum Decision { IGNORE, PROBE_AGAIN, RECONNECT }

    private static final class Entry {
        final String owner;
        final long firstVersion, deadline;
        long version;
        Lease lease;
        Entry(String owner, long version, long now, Lease lease) {
            this.owner = owner;
            this.firstVersion = this.version = version;
            this.deadline = now + BUDGET_MS;
            this.lease = lease;
        }
    }

    private final Map<String, Entry> entries = new HashMap<>();
    private boolean closed;

    // Observations are serialized by the Push manager and come from its latest durable record.
    synchronized void observe(String uuid, String owner, long version, boolean pending,
            boolean eligible, long now, Factory factory) {
        if (closed) return;
        Entry entry = entries.get(uuid);
        if (entry != null && !Objects.equals(entry.owner, owner)) {
            release(entries.remove(uuid));
            entry = null;
        }
        if (entry != null && version < entry.version) return;
        if (!pending) {
            release(entries.remove(uuid));
            return;
        }
        if (entry != null) {
            entry.version = version;
            if (now >= entry.deadline) release(entry);
            // Keep the exhausted entry until completion. New coalesced versions do not
            // renew the budget, even if Android has already released the WakeLock.
            return;
        }
        if (eligible && owner != null && !owner.isEmpty() && version > 0) {
            Lease lease = null;
            try { lease = factory.acquire(BUDGET_MS); }
            catch (RuntimeException unavailable) { /* durable recovery remains */ }
            entries.put(uuid, new Entry(owner, version, now, lease));
        }
    }

    synchronized boolean active(String uuid, String owner, long version, long now) {
        final Entry entry = entries.get(uuid);
        if (closed || entry == null || !Objects.equals(entry.owner, owner)
                || version < entry.firstVersion || version > entry.version) return false;
        if (now >= entry.deadline) {
            release(entry);
            return false;
        }
        try { return entry.lease != null && entry.lease.isHeld(); }
        catch (RuntimeException unavailable) { return false; }
    }

    synchronized void finish(String uuid, String owner, long version) {
        final Entry entry = entries.get(uuid);
        if (entry != null && Objects.equals(entry.owner, owner) && entry.version == version) {
            release(entries.remove(uuid));
        }
    }

    synchronized void close() {
        closed = true;
        for (Entry entry : entries.values()) release(entry);
        entries.clear();
    }

    private static void release(Entry entry) {
        if (entry == null || entry.lease == null) return;
        final Lease lease = entry.lease;
        entry.lease = null;
        try { lease.release(); }
        catch (RuntimeException alreadyReleased) { /* bounded by Android timeout */ }
    }

    static Decision decide(long expectedGeneration, long currentGeneration,
            long packetAtProbe, long lastPacketReceived) {
        if (expectedGeneration != currentGeneration) return Decision.IGNORE;
        return lastPacketReceived > packetAtProbe ? Decision.PROBE_AGAIN : Decision.RECONNECT;
    }
}
