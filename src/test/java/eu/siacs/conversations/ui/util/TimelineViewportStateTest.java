package eu.siacs.conversations.ui.util;

import static org.junit.Assert.*;
import org.junit.Test;

public class TimelineViewportStateTest {
    @Test
    public void followingSurvivesRepeatedPassiveUpdatesAndMissingTail() {
        final TimelineViewportState viewport = new TimelineViewportState();
        final long owner = viewport.ownerGeneration();
        for (int i = 0; i < 100; ++i) {
            final long earlier = viewport.requestSettle();
            final long current = viewport.requestSettle();
            assertFalse(viewport.isSettleCurrent(earlier));
            assertTrue(viewport.isSettleCurrent(current));
            assertTrue(viewport.shouldFollow(false, false));
            assertEquals(149, TimelineViewportState.tailToAcquire(150, 49));
            assertTrue(viewport.isOwner(owner));
        }
        assertEquals(-1, TimelineViewportState.tailToAcquire(150, 149));
        assertEquals(-1, TimelineViewportState.tailToAcquire(0, -1));
    }

    @Test
    public void touchTakesOwnershipFromRefreshAndAnchor() {
        final TimelineViewportState viewport = new TimelineViewportState();
        final long owner = viewport.ownerGeneration();
        final long ticket = viewport.requestSettle();
        viewport.beginUserScroll();
        assertTrue(viewport.isUserScrolling());
        assertFalse(viewport.shouldFollow(false, false));
        assertFalse(viewport.isSettleCurrent(ticket));
        assertFalse(viewport.canRestore(owner, false));
        viewport.endUserScroll(false);
        assertFalse(viewport.followsLatest());
        assertTrue(viewport.canRestore(viewport.ownerGeneration(), false));
    }

    @Test
    public void onlyUserActionResumesFollowing() {
        final TimelineViewportState viewport = new TimelineViewportState();
        viewport.navigate(false);
        for (int i = 0; i < 100; ++i) {
            viewport.requestSettle();
            viewport.cancelSettle();
            viewport.endUserScroll(true); // Synthetic idle callback, no preceding gesture.
            assertFalse(viewport.shouldFollow(false, false));
        }
        viewport.beginUserScroll();
        viewport.endUserScroll(true);
        assertTrue(viewport.shouldFollow(false, false));
    }

    @Test
    public void explicitNavigationInvalidatesOldConversationWork() {
        final TimelineViewportState viewport = new TimelineViewportState();
        final long owner = viewport.ownerGeneration();
        final long ticket = viewport.requestSettle();
        viewport.navigate(false);
        assertFalse(viewport.canRestore(owner, false));
        assertFalse(viewport.isSettleCurrent(ticket));
        assertFalse(viewport.canRestore(viewport.ownerGeneration(), true));
        viewport.navigate(true);
        assertTrue(viewport.shouldFollow(false, false));
        assertFalse(viewport.shouldFollow(true, false));
        assertFalse(viewport.shouldFollow(false, true));
    }

    @Test
    public void cancelSettleDoesNotChangeReadingIntentOrOwner() {
        final TimelineViewportState viewport = new TimelineViewportState();
        viewport.navigate(false);
        final long owner = viewport.ownerGeneration();
        final long ticket = viewport.requestSettle();
        viewport.cancelSettle();
        assertFalse(viewport.isSettleCurrent(ticket));
        assertFalse(viewport.followsLatest());
        assertTrue(viewport.canRestore(owner, false));
    }
}
