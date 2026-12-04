package eu.siacs.conversations.services;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/** RSM page evidence from admitted archive wrappers, in their arrival order. */
final class MamRecoveryPage {
    private final Set<String> ids = new LinkedHashSet<>();
    private String first;
    private String last;
    private boolean invalid;

    boolean record(String id, int maximum) {
        if (id == null || id.isBlank() || id.length() > 1024 || ids.size() >= maximum || !ids.add(id)) {
            invalid = true;
            return false;
        }
        if (first == null) first = id;
        last = id;
        return true;
    }

    boolean validBoundary(int received, int maximum, String rsmFirst, String rsmLast,
                          boolean complete, String requestedCursor) {
        if (invalid || received != ids.size() || received > maximum) return false;
        if (received == 0) return complete && rsmFirst == null && rsmLast == null;
        return Objects.equals(first, rsmFirst) && Objects.equals(last, rsmLast)
                && !ids.contains(requestedCursor);
    }

    Set<String> remaining(Set<String> required) {
        if (required.isEmpty()) return required;
        final var pending = new LinkedHashSet<>(required);
        pending.removeAll(ids);
        return pending;
    }

    boolean containsCursor(Set<String> previous) {
        return ids.stream().anyMatch(previous::contains);
    }
}
