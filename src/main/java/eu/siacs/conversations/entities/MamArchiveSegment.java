package eu.siacs.conversations.entities;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A stable, durably processed run of archive events in one query scope. */
public record MamArchiveSegment(String namespace, long retention, long start, long end,
                                String after, String first, String last, String before) {
    public MamArchiveSegment {
        if (namespace == null || namespace.isBlank() || retention < 0 || start < 0
                || end < 0 || (end != 0 && end < start) || !valid(first) || !valid(last)
                || (after != null && (!valid(after) || after.equals(first) || after.equals(last)))
                || (before != null && (!valid(before) || before.equals(first) || before.equals(last)))) {
            throw new IllegalArgumentException("Invalid MAM segment");
        }
    }

    private static boolean valid(String uid) {
        return uid != null && !uid.isBlank() && uid.length() <= 1024;
    }

    private boolean sameScope(MamArchiveSegment other) {
        return namespace.equals(other.namespace) && retention == other.retention
                && start == other.start && end == other.end;
    }

    private MamArchiveSegment followedBy(MamArchiveSegment right) {
        if (!sameScope(right) || first.equals(right.last) || last.equals(right.last)
                || first.equals(right.first)) return null;
        final boolean forward = last.equals(right.after);
        final boolean reverse = right.first.equals(before);
        if ((!forward && !reverse) || (forward && before != null && !reverse)
                || (reverse && right.after != null && !forward)
                || Objects.equals(after, right.last) || Objects.equals(right.before, first)
                || (after != null && after.equals(right.before))) return null;
        return new MamArchiveSegment(namespace, retention, start, end, after, first, right.last, right.before);
    }

    public static List<MamArchiveSegment> include(List<MamArchiveSegment> covered, MamArchiveSegment page) {
        final var result = new ArrayList<>(covered);
        for (int i = 0; i < result.size();) {
            final var previous = result.get(i);
            if (previous.equals(page)) return covered;
            var joined = previous.followedBy(page);
            if (joined == null) joined = page.followedBy(previous);
            if (joined == null) {
                i++;
            } else {
                result.remove(i);
                page = joined;
                i = 0;
            }
        }
        result.add(page);
        return result;
    }
}
