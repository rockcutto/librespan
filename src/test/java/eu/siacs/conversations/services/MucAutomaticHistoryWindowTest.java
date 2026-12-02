package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Conversation.MucRecoveryProgress;
import eu.siacs.conversations.generator.AbstractGenerator;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.mam.MamReference;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucAutomaticHistoryWindowTest {
    @Test
    public void expiredAnchorOnlyRecoversTheRecentRangeAndManualHistoryStillGoesDeeper() throws Exception {
        final var h = expiredAnchor();
        h.join();
        final var automatic = h.query(0);
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, automatic.getPagingOrder());
        assertFalse(automatic.isRecoveryPreview());
        assertNull(h.cursor(0, "after"));
        assertWindowOnWire(h, 0);
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertEquals(1, h.service.mamRequests.size());
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        assertTrue(h.f.room.hasMessagesLeftOnServer());

        final var manual = h.service.getMessageArchiveService().queryHistoryPage(
                h.f.room, h.floorTime, true, null);
        assertEquals(MessageArchiveService.MucHistoryPurpose.MANUAL_PAGE, manual.getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, manual.getPagingOrder());
        assertEquals(10, manual.getRequestedPageSize());
        assertEquals(0, manual.getStart());
        h.parser.accept(h.envelope(h.id(1), 1, h.floorTime - TimeUnit.DAYS.toMillis(12)));
        h.finishMessages(1, false, 1, 1);
        assertTrue(h.service.rows.containsKey("archive-1"));
        assertEquals(2, h.service.mamRequests.size());
        assertEquals("archive-1", h.f.room.getFirstMamReference());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test
    public void validLegacyCheckpointSurvivesNarrowingAndRestart() throws Exception {
        final var h = expiredAnchor();
        saveLegacyCheckpoint(h);
        h.join();
        assertEquals("archive-64", h.cursor(0, "after"));
        assertWindowOnWire(h, 0);
        h.result(0, 65);
        h.finishMessages(0, false, 65, 65);
        assertEquals("archive-65", h.cursor(1, "after"));
        assertWindowOnWire(h, 1);
        assertEquals(65, restoredProgress(h).pages());

        final var restored = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restored.join();
        assertEquals("archive-65", restored.cursor(0, "after"));
        assertWindowOnWire(restored, 0);
    }

    @Test
    public void rejectedLegacyCursorLeavesItsCheckpointUntilABoundedPageCommits() throws Exception {
        final var h = expiredAnchor();
        saveLegacyCheckpoint(h);
        h.join();
        h.service.mamCallbacks.get(0).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertNull(h.cursor(1, "after"));
        assertWindowOnWire(h, 1);
        assertEquals("archive-64", restoredProgress(h).after());
        assertEquals(64, restoredProgress(h).pages());
        h.service.failureAt = 1;
        h.result(1, 10);
        h.finishMessages(1, true, 10, 10);
        assertEquals("archive-64", restoredProgress(h).after());
        assertEquals(64, restoredProgress(h).pages());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test
    public void anOutOfWindowArchiveResultCannotPublishOrConfirmThePage() throws Exception {
        final var h = expiredAnchor();
        h.join();
        final long floor = h.query(0).getStart();
        h.parser.accept(h.envelope(h.id(0), 1, floor - 1));
        h.finishMessages(0, true, 1, 1);
        assertEquals(0, h.service.writes);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(MamDiagnostics.recoveryReport().contains("RESULT_OUTSIDE_AUTOMATIC_WINDOW"));
    }

    @Test
    public void reconnectGapCommitsBeforeOlderCheckpointResumesInItsBoundedWindow() throws Exception {
        final var h = expiredAnchor();
        saveLegacyCheckpoint(h);
        final var older = h.f.room.getMucRecoveryState();
        assertTrue(h.f.room.persistMucReconnectGap(older, new MamReference(h.floorTime, "recent-tail"),
                h.service::writeMucRecoveryAnchorRow));
        h.join();
        assertEquals("recent-tail", h.cursor(0, "after"));
        assertEquals(0, h.query(0).getStart());
        h.result(0, 66);
        h.finishMessages(0, true, 66, 66);
        assertTrue(h.service.rows.containsKey("archive-66"));
        assertNull(h.f.room.getMucReconnectGap());
        assertEquals("archive-64", restoredProgress(h).after());
        assertEquals("archive-64", h.cursor(1, "after"));
        assertWindowOnWire(h, 1);
    }

    @Test
    public void expiredReconnectCursorCannotTurnIntoADeepReverseLookup() throws Exception {
        final var h = expiredAnchor();
        final var older = h.f.room.getMucRecoveryState();
        assertTrue(h.f.room.persistMucReconnectGap(older,
                new MamReference(h.floorTime - TimeUnit.DAYS.toMillis(8), "expired-gap"),
                h.service::writeMucRecoveryAnchorRow));
        h.join();
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertNull(h.cursor(0, "after"));
        assertWindowOnWire(h, 0);
        h.result(0, 3);
        h.finishMessages(0, true, 3, 3);
        assertNull(h.f.room.getMucReconnectGap());
        assertTrue(h.service.rows.containsKey("archive-3"));
    }

    @Test
    public void aDeferredInternalGapCanBeLoadedAcrossReopenEvenWhenTheDeviceClockIsAhead() throws Exception {
        final var h = expiredAnchor();
        final long serverNow = h.floorTime - TimeUnit.DAYS.toMillis(8);
        final var old = new eu.siacs.conversations.entities.Message(h.f.room, "already stored", 0);
        old.setTime(serverNow - TimeUnit.DAYS.toMillis(1));
        old.setServerMsgId("archive-1");
        old.setRoomStanzaId("archive-1");
        assertTrue(h.service.persistIncomingMessage(old));
        h.f.room.add(old);
        h.f.room.setMucRecoveryAnchor(new MamReference(old.getTimeSent(), "archive-1"));
        h.join();
        assertNull(h.cursor(0, "after"));
        assertWindowOnWire(h, 0);
        // A later locally stored range brackets the skipped one. An empty FIN proves only the
        // requested timestamp window, even if server time is far behind the device.
        final var recent = new eu.siacs.conversations.entities.Message(h.f.room, "later local range", 0);
        recent.setTime(h.floorTime - 3000);
        recent.setServerMsgId("archive-10");
        recent.setRoomStanzaId("archive-10");
        assertTrue(h.service.persistIncomingMessage(recent));
        h.f.room.add(recent);
        h.finish(0, true, null, null);
        assertNull(h.f.room.getMucRecoveryState());
        assertTrue(MamDiagnostics.recoveryReport().contains("reason=WINDOW_COVERED complete=false"));
        assertEquals(XmppConnectionService.MucArchiveCoverage.WINDOW_COVERED_WITH_DEFERRED_HISTORY,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        final var gap = h.f.room.getMucDeferredHistory().get(0);
        assertEquals("archive-1", gap.after());
        h.f.room.setFirstMamReference("ordinary-backward-cursor");

        h.service.failureAt = h.service.calls + 1;
        loadGap(h, 1, gap);
        h.parser.accept(h.envelope(h.id(1), 2, serverNow - 1000));
        h.finishMessages(1, false, 2, 2);
        assertEquals(gap, h.f.room.getMucDeferredHistory().get(0));
        assertEquals("ordinary-backward-cursor", h.f.room.getFirstMamReference());
        assertFalse(h.service.rows.containsKey("archive-2"));

        loadGap(h, 2, gap);
        h.parser.accept(h.envelope(h.id(2), 2, serverNow - 1000));
        h.finishMessages(2, false, 2, 2);
        assertEquals(3, h.service.mamRequests.size());
        assertTrue(h.service.rows.get("archive-2").isRead());
        assertEquals("archive-2", h.f.room.getMucDeferredHistory().get(0).after());
        assertEquals("ordinary-backward-cursor", h.f.room.getFirstMamReference());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.f.room.add(reopened.service.rows.get("archive-10"));
        reopened.join();
        reopened.finish(0, true, null, null);
        final var savedGap = reopened.f.room.getMucDeferredHistory().get(0);
        assertEquals("archive-2", savedGap.after());
        loadGap(reopened, 1, savedGap);
        reopened.parser.accept(reopened.envelope(reopened.id(1), 3, serverNow));
        reopened.finishMessages(1, true, 3, 3);
        assertTrue(reopened.f.room.getMucDeferredHistory().isEmpty());
        assertTrue(MamTestHarness.restore(reopened.service.saved, reopened.f.account).getMucDeferredHistory().isEmpty());
        assertTrue(reopened.service.rows.containsKey("archive-3"));
        assertTrue(reopened.service.rows.get("archive-3").isRead());
        assertTrue(reopened.f.room.hasMessagesLeftOnServer());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                reopened.service.getMucHistoryRecoveryState(reopened.f.room));
    }

    @Test
    public void anOldWithheldMessageIsReportedSeparatelyFromTheCurrentWindow() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.finish(0, true, null, null);
        h.f.room.setUnavailableDeferredMamArchive(new eu.siacs.conversations.entities.Conversation.DeferredMamStats(
                1, h.floorTime - TimeUnit.DAYS.toMillis(20)));
        assertTrue(h.f.room.hasUnavailableDeferredMamArchive());
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_HISTORICAL_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        h.f.room.setUnavailableDeferredMamArchive(new eu.siacs.conversations.entities.Conversation.DeferredMamStats(
                2, h.floorTime));
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    private static void loadGap(MamTestHarness h, int page,
            eu.siacs.conversations.entities.Conversation.MucDeferredHistory gap) {
        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                h.service.loadDeferredMucHistory(h.f.room, gap, (count, room) -> {}));
        h.drain();
        assertEquals(gap.after(), h.cursor(page, "after"));
        assertEquals(gap.end() - 1, h.query(page).getEnd());
        assertEquals(10, h.query(page).getRequestedPageSize());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(page).getPagingOrder());
    }

    private static MamTestHarness expiredAnchor() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime - TimeUnit.DAYS.toMillis(12), "deep-anchor"));
        return h;
    }

    private static void saveLegacyCheckpoint(MamTestHarness h) {
        assertTrue(h.f.room.persistMucRecoveryProgress(h.f.room.getMucRecoveryState(), 0, MAM,
                new MucRecoveryProgress("archive-64", true, 64), h.service::writeMucRecoveryAnchorRow));
    }

    private static MucRecoveryProgress restoredProgress(MamTestHarness h) {
        return MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState()
                .progress(System.currentTimeMillis(), MAM);
    }

    private static void assertWindowOnWire(MamTestHarness h, int page) {
        final long floor = h.query(page).getStart();
        assertTrue(floor >= MessageArchiveService.mucAutomaticCutoff(h.floorTime + 60_000));
        assertEquals(0, h.query(page).getEnd());
        final var queryElement = h.service.mamRequests.get(page).findChild("query", MAM);
        final var form = queryElement.findChild("x", Namespace.DATA);
        final var start = form.getChildren().stream()
                .filter(field -> "start".equals(field.getAttribute("var"))).findFirst().orElseThrow();
        assertEquals(AbstractGenerator.getTimestamp(floor), start.findChildContent("value"));
    }
}
