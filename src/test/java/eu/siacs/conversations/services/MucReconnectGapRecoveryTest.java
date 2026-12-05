package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.forward.Forwarded;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucReconnectGapRecoveryTest {
    @Test
    public void rejectedGapCursorCanBeProvenAgainWithoutServerUtc() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        final var anchor = new Message(h.f.room, "anchor", Message.ENCRYPTION_NONE);
        anchor.setTime(h.floorTime + 10_000);
        anchor.setCounterpart(eu.siacs.conversations.xmpp.Jid.of("room@conference.example/peer"));
        anchor.setServerMsgId("archive-10");
        anchor.setRoomStanzaId("archive-10");
        h.service.rows.put("archive-10", anchor);
        assertTrue(h.f.room.persistMucReconnectGap(h.f.room.getMucRecoveryState(),
                new MamReference(anchor.getTimeSent(), "archive-10", MAM), h.service::writeMucRecoveryAnchorRow));

        h.join();
        assertEquals("archive-10", h.cursor(0, "after"));
        h.service.mamCallbacks.get(0).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertTrue(h.query(1).isGapCursorLookup());
        gapEvidence(h, 1, "archive-10");
        gapEvidence(h, 1, "new-archive-uid");
        h.finish(1, true, "archive-10", "new-archive-uid");

        assertEquals("new-archive-uid", h.cursor(2, "after"));
        assertTrue(h.f.room.getMucReconnectGap().progress(0, MAM, true).continuousFromAnchor());
        h.result(2, 11);
        h.finishMessages(2, true, 11, 11);
        assertNull(h.f.room.getMucReconnectGap());
        assertFalse(h.service.rows.get("archive-11").isRead());
    }

    @Test
    public void filteredGapPreviewPersistsObligationAndResumesReplayAfterRestart() throws Exception {
        final var h = gapWithoutUsableCursor();
        assertTrue(h.query(0).isRecoveryPreview());
        archivedSubject(h, 0, 2);
        h.finishMessages(0, false, 2, 2);
        assertEquals(Set.of("archive-2"), h.f.room.getMucReconnectGap().pendingPreview(MAM));
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(1).getPagingOrder());
        assertNull(h.cursor(1, "after"));

        archivedSubject(h, 1, 1);
        h.finishMessages(1, false, 1, 1);
        assertEquals("archive-1", h.cursor(2, "after"));
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals("archive-1", reopened.cursor(0, "after"));
        assertFalse(reopened.query(0).isRecoveryPreview());

        archivedSubject(reopened, 0, 2);
        reopened.finishMessages(0, true, 2, 2);
        assertNull(reopened.f.room.getMucReconnectGap());
        assertNotNull(reopened.f.room.getMucRecoveryState());
        assertEquals(0, reopened.service.writes);
    }

    @Test
    public void completeGapReplayWithoutRequiredEventKeepsItsObligation() throws Exception {
        final var h = gapWithoutUsableCursor();
        archivedSubject(h, 0, 2);
        h.finishMessages(0, true, 2, 2);
        h.finish(1, true, null, null);
        assertNotNull(h.f.room.getMucReconnectGap());
        assertEquals(Set.of("archive-2"), h.f.room.getMucReconnectGap().pendingPreview(MAM));
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
    }

    @Test
    public void mismatchedGapPreviewFinCannotStartReplayOrCreateCoverage() throws Exception {
        final var h = gapWithoutUsableCursor();
        archivedSubject(h, 0, 2);
        h.finish(0, false, "wrong-boundary", "archive-2");
        assertEquals(1, h.service.mamRequests.size());
        assertNotNull(h.f.room.getMucReconnectGap());
        assertTrue(h.f.room.getMucReconnectGap().pendingPreview(MAM).isEmpty());
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
    }

    @Test
    public void reverseLookupTimeoutRetriesTheSameDurableBeforeOnTheCurrentStream() throws Exception {
        final var h = gapWithoutUsableCursor();
        final int writes = h.service.writes;
        final var anchor = new Message(h.f.room, "anchor", Message.ENCRYPTION_NONE);
        anchor.setCounterpart(eu.siacs.conversations.xmpp.Jid.of("room@conference.example/peer"));
        anchor.setTime(h.floorTime);
        anchor.setServerMsgId("missing-anchor");
        anchor.setRoomStanzaId("archive-10");
        h.service.rows.put("missing-anchor", anchor);
        h.timeout(0);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertTrue(h.query(1).isGapCursorLookup());
        h.result(1, 20); // This page has no match for the local anchor.
        h.finishMessages(1, false, 20, 20);
        assertEquals("archive-20", h.cursor(2, "before"));
        final String checkpoint = h.f.room.getMucReconnectGap().encoded();
        final long floor = h.query(2).getStart();

        ShadowSystemClock.advanceBy(Duration.ofSeconds(eu.siacs.conversations.Config.CONNECT_DISCO_TIMEOUT + 1));
        h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run();
        h.drain();
        h.finish(2, true, null, null); // Former IQ cannot disown the scheduled retry.
        assertEquals(checkpoint, h.f.room.getMucReconnectGap().encoded());
        assertEquals(3, h.service.mamRequests.size());
        h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run();
        h.drain();

        assertTrue(h.query(3).isGapCursorLookup());
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(3).getPagingOrder());
        assertNotEquals(h.id(2), h.id(3));
        assertEquals(floor, h.query(3).getStart());
        assertEquals("archive-20", h.cursor(3, "before"));
        assertEquals(checkpoint, h.f.room.getMucReconnectGap().encoded());
        gapEvidence(h, 3, "translated-10");
        h.finish(3, true, "translated-10", "translated-10");
        assertEquals("translated-10", h.cursor(4, "after"));
        assertEquals(writes, h.service.writes);
    }

    private static MamTestHarness gapWithoutUsableCursor() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        h.f.room.setMucRecoveryAnchor(new MamReference(0));
        assertTrue(h.f.room.persistMucReconnectGap(h.f.room.getMucRecoveryState(),
                new MamReference(h.floorTime, "missing-anchor"), h.service::writeMucRecoveryAnchorRow));
        h.join();
        return h;
    }

    private static void archivedSubject(MamTestHarness h, int page, int event) {
        final var envelope = h.envelope(h.id(page), event, h.floorTime + event * 1000L);
        final var forwarded = (Forwarded) envelope.findChild("result", MAM).findChild("forwarded", Namespace.FORWARD);
        final var stanza = forwarded.getMessage();
        stanza.removeChild(stanza.findChild("body"));
        stanza.addChild("subject").setContent("historical subject");
        h.parser.accept(envelope);
    }

    @Test
    public void reconnectGapWithoutUtcResumesAfterRestartAndMarksOnlyNewMessagesUnread() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        assertTrue(h.f.room.persistMucReconnectGap(h.f.room.getMucRecoveryState(),
                new MamReference(h.floorTime, "recent-tail", MAM), h.service::writeMucRecoveryAnchorRow));
        h.join();
        assertEquals("recent-tail", h.cursor(0, "after"));
        h.parser.accept(h.envelope(h.id(0), 11, h.floorTime - 1000));
        h.finishMessages(0, false, 11, 11);
        assertFalse(h.service.rows.get("archive-11").isRead());
        final var progress = h.f.room.getMucReconnectGap().progress(0, MAM, true);
        assertEquals("archive-11", progress.after());
        assertTrue(progress.continuousFromAnchor());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals("archive-11", reopened.cursor(0, "after"));
        reopened.parser.accept(reopened.live(13, h.floorTime + 1_000));
        final var duplicate = reopened.service.rows.get("archive-13");
        duplicate.markRead();
        reopened.parser.accept(reopened.envelope(reopened.id(0), 12, h.floorTime - 500));
        reopened.parser.accept(reopened.envelope(reopened.id(0), 13, h.floorTime + 1_000));
        reopened.finishMessages(0, true, 12, 13);

        assertNull(reopened.f.room.getMucReconnectGap());
        assertFalse(reopened.service.rows.get("archive-12").isRead());
        assertTrue(reopened.service.rows.get("archive-13").isRead());
        assertEquals("floor:opaque:z", reopened.cursor(1, "after"));
        reopened.finish(1, true, null, null);
        assertNull(reopened.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                reopened.service.getMucHistoryRecoveryState(reopened.f.room));
    }

    @Test
    public void twoDisconnectsFillTheNewGapWhileAnOlderPageStillFails() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        failNextPublication(h);
        h.result(1, 2);
        h.timeout(1);
        assertOldCursor(h);

        h.parser.accept(h.live(10, h.floorTime + 10_000));
        disconnect(h);
        h.parser.accept(h.live(13, h.floorTime + 13_000));
        resume(h);
        assertEquals("archive-10", h.cursor(2, "after"));
        h.result(2, 11);
        h.finishMessages(2, false, 11, 11);
        assertEquals("archive-11", h.cursor(3, "after"));

        disconnect(h);
        h.parser.accept(h.live(16, h.floorTime + 16_000));
        resume(h);
        assertEquals("archive-11", h.cursor(4, "after"));
        final var gap = MamTestHarness.restore(h.service.saved, h.f.account).getMucReconnectGap();
        assertNotNull(gap);
        assertEquals("archive-10", gap.anchor().getReference());
        assertEquals("archive-11", gap.progress(System.currentTimeMillis(), MAM).after());

        h.result(4, 12);
        h.result(4, 13); // Present already through live delivery.
        h.result(4, 14);
        h.result(4, 15);
        h.finishMessages(4, true, 12, 15);

        assertEquals(List.of("archive-1", "archive-10", "archive-11", "archive-12", "archive-13",
                "archive-14", "archive-15", "archive-16"),
                h.f.room.snapshotMessages().stream().map(Message::getServerMsgId).toList());
        assertEquals(8, h.service.rows.size());
        assertEquals(8, h.service.writes);
        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucReconnectGap());
        assertEquals("archive-1", h.cursor(5, "after"));

        failNextPublication(h);
        h.result(5, 2);
        h.finishMessages(5, true, 2, 2);
        assertOldCursor(h);
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("event=GAP_STOP reason=GAP_COVERED covered=true range=gap"));
            assertTrue(report.contains("event=STOP reason=SCS_STORE_BEGIN complete=false terminal=TIMEOUT_AWAITING_FIN"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void staleGapFinCannotClearItsMarkerAcrossReconnectAndColdRestore() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        disconnect(h);
        resume(h);
        h.result(2, 11);
        h.finishMessages(2, false, 11, 11);
        disconnect(h);

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        assertEquals("archive-11", restarted.cursor(0, "after"));
        h.finish(3, true, null, null); // Former owner, after restart.
        assertNotNull(restarted.f.room.getMucReconnectGap());
        assertOldCursor(restarted);
        restarted.result(0, 12);
        restarted.finishMessages(0, true, 12, 12);
        assertEquals("archive-1", restarted.cursor(1, "after"));
        assertTrue(restarted.service.rows.containsKey("archive-12"));
        assertNull(restarted.f.room.getMucReconnectGap());
    }

    @Test
    public void rejectedGapCursorLeavesBothMarkersAndLetsTheOlderPassRun() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        disconnect(h);
        resume(h);
        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(3).getPagingOrder());
        gapEvidence(h, 3, "archive-10");
        h.finish(3, true, "archive-10", "archive-10");
        assertEquals("archive-1", h.cursor(4, "after"));
        assertEquals("archive-10", h.f.room.getMucReconnectGap().anchor().getReference());
        assertOldCursor(h);
    }

    @Test
    public void resolvesSeparateRoomAndArchiveIdsWithoutPublishingDuringReverseLookup() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        disconnect(h);
        resume(h);
        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();

        final var lookup = h.envelope(h.id(3), 10, h.floorTime + 10_000);
        lookup.findChild("result", MAM).setAttribute("id", "translated-10");
        h.parser.accept(lookup);
        h.service.retractions.add("archive-12");
        h.service.moderations.put("archive-13",
                new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, 0));
        h.result(3, 11);
        h.result(3, 12);
        h.result(3, 13);
        assertFalse(h.service.rows.containsKey("archive-11"));
        assertFalse(h.service.rows.containsKey("archive-12"));
        assertFalse(h.service.rows.containsKey("archive-13"));
        h.finish(3, true, "translated-10", "archive-13");

        assertEquals("translated-10", h.cursor(4, "after"));
        assertEquals("translated-10", MamTestHarness.restore(h.service.saved, h.f.account)
                .getMucReconnectGap().progress(System.currentTimeMillis(), MAM).after());
        h.result(4, 11);
        h.result(4, 12);
        h.result(4, 13);
        h.finishMessages(4, true, 11, 13);
        assertTrue(h.service.rows.containsKey("archive-11"));
        assertFalse(h.service.rows.containsKey("archive-12"));
        assertFalse(h.service.rows.containsKey("archive-13"));
        assertEquals("archive-1", h.cursor(5, "after"));
        assertOldCursor(h);
    }

    @Test
    public void rejectingRecoveredCursorLooksAgainAndOnlyNewProofCanCloseTheGap() throws Exception {
        final var h = gapWithRecoveredCursor();
        final int writes = h.service.writes;
        h.service.mamCallbacks.get(4).accept(MamTestHarness.itemNotFound());
        h.drain();

        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(5).getPagingOrder());
        final var rejected = MamTestHarness.restore(h.service.saved, h.f.account)
                .getMucReconnectGap().progress(System.currentTimeMillis(), MAM);
        assertEquals("translated-10", rejected.after());
        assertEquals(0, rejected.pages());
        assertTrue(rejected.rejectedAfter());
        assertTrue(rejected.rejectedAnchor());

        gapEvidence(h, 5, "archive-10"); // The original anchor had already been rejected.
        gapEvidence(h, 5, "translated-10");
        gapEvidence(h, 5, "fresh-10");
        h.finish(5, true, "archive-10", "fresh-10");
        assertEquals(writes, h.service.writes);
        assertEquals("fresh-10", h.cursor(6, "after"));
        assertNotNull(h.f.room.getMucReconnectGap());

        h.result(6, 11);
        h.finishMessages(6, true, 11, 11);
        assertNull(h.f.room.getMucReconnectGap());
        assertOldCursor(h);
        assertEquals(writes + 1, h.service.writes);
    }

    @Test
    public void restartNeverSendsEitherRejectedCursorAndKeepsGapWithoutNewProof() throws Exception {
        final var h = gapWithRecoveredCursor();
        h.service.mamCallbacks.get(4).accept(MamTestHarness.itemNotFound());
        h.drain();

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, restarted.query(0).getPagingOrder());
        assertNull(restarted.cursor(0, "after"));
        gapEvidence(restarted, 0, "archive-10");
        gapEvidence(restarted, 0, "translated-10");
        restarted.finish(0, true, "archive-10", "translated-10");

        assertEquals("archive-1", restarted.cursor(1, "after"));
        final var rejected = restarted.f.room.getMucReconnectGap().progress(System.currentTimeMillis(), MAM);
        assertEquals("translated-10", rejected.after());
        assertTrue(rejected.rejectedAfter());
        assertEquals(0, restarted.service.writes);
        assertOldCursor(restarted);
    }

    private static MamTestHarness gapWithRecoveredCursor() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        disconnect(h);
        resume(h);
        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();
        gapEvidence(h, 3, "translated-10");
        h.finish(3, true, "translated-10", "translated-10");
        assertEquals("translated-10", h.cursor(4, "after"));
        return h;
    }

    private static void gapEvidence(MamTestHarness h, int page, String uid) {
        final var lookup = h.envelope(h.id(page), 10, h.floorTime + 10_000);
        lookup.findChild("result", MAM).setAttribute("id", uid);
        h.parser.accept(lookup);
    }

    private static void disconnect(MamTestHarness h) {
        h.f.account.setStatus(Account.State.OFFLINE);
        h.service.freezeMucReconnectGaps(h.f.account);
        h.service.getMessageArchiveService().cancelQueriesForReconnect(h.f.account);
        h.drain();
        h.f.account.setStatus(Account.State.ONLINE);
    }

    private static void resume(MamTestHarness h) {
        h.service.resumeMucRecoveryAfterReconnect(h.f.account);
        h.drain();
    }

    private static void failNextPublication(MamTestHarness h) {
        h.service.failureAt = h.service.calls + 1;
        h.service.realScsFailure = true;
    }

    private static void assertOldCursor(MamTestHarness h) {
        final var marker = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(marker);
        assertEquals("archive-1", marker.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(1, marker.progress(System.currentTimeMillis(), MAM).pages());
    }
}
