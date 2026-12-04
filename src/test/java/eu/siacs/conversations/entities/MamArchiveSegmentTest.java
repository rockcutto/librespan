package eu.siacs.conversations.entities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.util.List;
import org.junit.Test;

public class MamArchiveSegmentTest {
    private static final String MAM = "urn:xmpp:mam:2";

    @Test public void joinsOnlyServerProvenAdjacencyInEitherDirection() {
        final var middle = new MamArchiveSegment(MAM, 0, 0, 0, "A", "B", "C", null);
        final var newer = new MamArchiveSegment(MAM, 0, 0, 0, "C", "D", "E", null);
        final var older = new MamArchiveSegment(MAM, 0, 0, 0, null, "A", "A", "B");
        final var withGap = List.of(older, newer);
        assertEquals(2, withGap.size());

        assertEquals(List.of(new MamArchiveSegment(MAM, 0, 0, 0, null, "A", "E", null)),
                MamArchiveSegment.include(withGap, middle));
    }

    @Test public void separatesArchivesQueryBoundsAndRetention() {
        final var base = new MamArchiveSegment(MAM, 0, 0, 0, null, "one", "two", null);
        final var covered = List.of(base);
        assertSame(covered, MamArchiveSegment.include(covered, base));
        for (final var next : List.of(
                new MamArchiveSegment("urn:xmpp:mam:1", 0, 0, 0, "two", "three", "four", null),
                new MamArchiveSegment(MAM, 60, 0, 0, "two", "three", "four", null),
                new MamArchiveSegment(MAM, 0, 11, 0, "two", "three", "four", null),
                new MamArchiveSegment(MAM, 0, 0, 9, "two", "three", "four", null),
                new MamArchiveSegment(MAM, 0, 0, 0, "unseen", "three", "four", null))) {
            assertEquals(List.of(base, next), MamArchiveSegment.include(covered, next));
        }
    }

    @Test public void anInconsistentReverseBoundaryCannotProveContinuity() {
        final var older = new MamArchiveSegment(MAM, 0, 0, 0, null, "A", "B", "X");
        final var newer = new MamArchiveSegment(MAM, 0, 0, 0, "B", "C", "D", null);
        assertEquals(List.of(older, newer), MamArchiveSegment.include(List.of(older), newer));
    }
}
