package eu.siacs.conversations.services;

import java.util.HashMap;
import java.util.Map;

/**
 * Per-conversation, memory-only wake admission. The monitor never covers Message access,
 * crypto, an executor submission or any database work. A queued pass consumes every request
 * before it starts; a running pass can reserve exactly one further scan.
 */
final class ProtectedTextRehydrateWake {
    private enum State { QUEUED, RUNNING, RUNNING_PENDING }

    private final Map<String, State> states = new HashMap<>();
    private boolean stopped;

    synchronized boolean request(final String key) {
        if (stopped) return false;
        final State state = states.get(key);
        if (state == null) {
            states.put(key, State.QUEUED);
            return true;
        }
        if (state == State.RUNNING) states.put(key, State.RUNNING_PENDING);
        return false;
    }

    synchronized boolean started(final String key) {
        if (stopped || states.get(key) != State.QUEUED) return false;
        states.put(key, State.RUNNING);
        return true;
    }

    synchronized boolean finished(final String key) {
        if (stopped) return false;
        final State state = states.get(key);
        if (state == State.RUNNING_PENDING) {
            states.put(key, State.QUEUED);
            return true;
        }
        if (state == State.RUNNING) states.remove(key);
        return false;
    }

    synchronized void rejected(final String key) {
        if (states.get(key) == State.QUEUED) states.remove(key);
    }

    synchronized void stop() {
        stopped = true;
        states.clear();
    }
}
