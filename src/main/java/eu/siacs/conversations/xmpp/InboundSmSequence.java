// SPDX-License-Identifier: MPL-2.0
package eu.siacs.conversations.xmpp;

import java.util.ArrayDeque;

/** Called under the connection monitor. Slot numbers are zero-based for replay identity. */
final class InboundSmSequence {
    private final ArrayDeque<Integer> unfinished = new ArrayDeque<>();
    private int received;
    private int requestedThrough = -1;

    void reset(int handled) {
        received = handled;
        unfinished.clear();
        requestedThrough = -1;
    }

    int receive(boolean deferred) {
        final int slot = received;
        received = Math.incrementExact(received);
        if (deferred) unfinished.addLast(slot);
        return slot;
    }

    int complete(int slot) {
        unfinished.removeFirstOccurrence(slot);
        return handled();
    }

    int handled() {
        return unfinished.isEmpty() ? received : unfinished.getFirst();
    }

    int requestAck() {
        final int prefix = handled();
        requestedThrough = prefix == received ? -1 : received;
        return prefix;
    }

    boolean shouldSendDeferredAck() {
        if (requestedThrough < 0 || handled() < requestedThrough) return false;
        requestedThrough = -1;
        return true;
    }

    boolean exhausted() {
        return received == Integer.MAX_VALUE;
    }
}
