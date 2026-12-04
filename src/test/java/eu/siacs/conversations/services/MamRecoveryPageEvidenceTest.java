package eu.siacs.conversations.services;

import java.util.Set;
import org.junit.Test;

import static org.junit.Assert.*;

public class MamRecoveryPageEvidenceTest {
    @Test public void emptyPageRequiresTerminalFinAndCannotSatisfyAnOutstandingReplay() {
        var page = new MamRecoveryPage();
        assertFalse(page.validBoundary(0, 10, null, null, false, "anchor"));
        assertTrue(page.validBoundary(0, 10, null, null, true, "anchor"));
        assertFalse(page.validBoundary(0, 10, "stray", null, true, "anchor"));
        assertEquals(Set.of("deferred"), page.remaining(Set.of("deferred")));
    }

    @Test public void replayConsumesOnlyAdmittedIdsAndRejectsRepeatedBoundaries() {
        var page = new MamRecoveryPage();
        assertTrue(page.record("one", 10));
        assertTrue(page.record("two", 10));
        assertTrue(page.validBoundary(2, 10, "one", "two", false, "anchor"));
        assertFalse(page.validBoundary(2, 10, "two", "one", true, "anchor"));
        assertFalse(page.validBoundary(2, 10, "one", "two", true, "two"));
        assertTrue(page.containsCursor(Set.of("one")));
        assertEquals(Set.of("three"), page.remaining(Set.of("two", "three")));
        assertFalse(page.record("two", 10));
        assertFalse(page.validBoundary(2, 10, "one", "two", true, "anchor"));
    }
}
