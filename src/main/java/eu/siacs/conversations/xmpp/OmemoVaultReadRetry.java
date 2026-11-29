package eu.siacs.conversations.xmpp;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** RAM-only budget for exact repeated record-read failures. No account latch. */
final class OmemoVaultReadRetry {
    private static final long WINDOW_MS = 5 * 60_000L;
    private static final int MAX_ENTRIES = 32;
    private static final int RECONNECTS = 2;

    private static final class Entry {
        final long expires;
        long generation;
        int failures = 1;
        Entry(final long generation, final long now) {
            this.generation = generation;
            this.expires = now + WINDOW_MS;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    static boolean isRecordFailure(final String reason) {
        return "READ_ORPHAN_INDEX".equals(reason) || "READ_MISSING_RECORD".equals(reason)
                || "READ_CORRUPT".equals(reason) || "READ_INVALID_RECORD".equals(reason);
    }

    /** true only after two distinct reconnect attempts for exactly this digest. */
    synchronized boolean exhausted(final String digest, final long generation, final long now) {
        if (digest == null) return false;
        prune(now);
        final Entry entry = entries.get(digest);
        if (entry == null) {
            if (entries.size() >= MAX_ENTRIES) {
                final Iterator<String> oldest = entries.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
            entries.put(digest, new Entry(generation, now));
            return false;
        }
        if (entry.generation != generation) {
            entry.generation = generation;
            if (entry.failures <= RECONNECTS) ++entry.failures;
        }
        return entry.failures > RECONNECTS;
    }

    private void prune(final long now) {
        entries.values().removeIf(entry -> entry.expires <= now);
    }
}
