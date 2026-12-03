package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import static eu.siacs.conversations.services.MamTestHarness.*;
import static eu.siacs.conversations.services.MessageArchiveService.MucHistoryPurpose.*;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.utils.SerialSingleThreadExecutor;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Real join/Query/parser/barrier/completion and loadMoreMessages transitions.
 * The inherited fixture explicitly models successful writes; this is not native SQLite/crash QA. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamInitialHistoryBootstrapTest {
    private MamTestHarness fresh() throws Exception { return MamTestHarness.initialBootstrap(); }
    private void recentPage(MamTestHarness h) { for (int n = 1; n <= 10; n++) h.result(0, n); }
    private void finishRecent(MamTestHarness h) { h.finish(0, false, "archive-1", "archive-10"); }
    private void inlineReader(MamTestHarness h) throws Exception {
        var field = XmppConnectionService.class.getDeclaredField("mDatabaseReaderExecutor");
        field.setAccessible(true);
        field.set(h.service, new SerialSingleThreadExecutor("bootstrap-test") {
            @Override public void execute(Runnable work) { work.run(); }
        });
    }
    private void assertIncomplete(MamTestHarness h) {
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test public void freshRecentPageCompletesBoundedBootstrapWithoutWalkingArchive() throws Exception {
        var h = fresh(); h.join();
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(0).getPagingOrder());
        assertEquals(10, h.query(0).getRequestedPageSize());
        assertEquals(1, h.service.historyProbeReads); assertNotNull(h.service.saved);
        recentPage(h); finishRecent(h);
        assertNull(h.f.room.getMucRecoveryAnchor()); assertTrue(h.f.room.hasMessagesLeftOnServer());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(1, h.service.mamRequests.size()); assertEquals(10, h.service.writes);
        assertFalse(h.service.retryMucHistoryRecovery(h.f.room));
    }
    @Test public void firstPageCanLoadMessagesOlderThanFiveDays() throws Exception {
        final var h = fresh();
        h.join();
        final var query = h.query(0);
        assertEquals(INITIAL_RECENT_BOOTSTRAP, query.getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, query.getPagingOrder());
        assertEquals(0, query.getStart());
        assertEquals(0, query.getEnd());
        assertNull(query.getReference());
        final var form = h.service.mamRequests.get(0).findChild("query", MAM).findChild("x", Namespace.DATA);
        assertFalse(form.getChildren().stream()
                .anyMatch(field -> List.of("start", "end").contains(field.getAttribute("var"))));
        h.parser.accept(h.envelope(h.id(0), 1, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(6)));
        h.finishMessages(0, true, 1, 1);

        assertEquals(1, h.service.writes);
        assertEquals(1, h.f.room.countMessages());
        assertNull(h.f.room.getMucRecoveryAnchor());
        final String report = MamDiagnostics.recoveryReport();
        assertTrue(report.contains("purpose=INITIAL_RECENT_BOOTSTRAP direction=REVERSE preview=false"
                + " version=MAM_2 start=false end=false cursor=false"));
        assertTrue(report.contains("event=MUC_MAM_RESULT io=1 received=1 stored_new=1 durable=true"));
        assertFalse(report.contains("archive-1"));
        assertFalse(report.contains("conference.example"));
    }

    @Test public void discoAfterConfirmedEmptyJoinStartsOnlyOneBootstrap() throws Exception {
        final var h = fresh();
        joinWithoutMam(h);
        h.service.fetchConferenceConfiguration(h.f.room);
        h.service.fetchConferenceConfiguration(h.f.room);
        final Iq disco = mamDisco();
        h.service.iqs.get(1).accept(disco);
        h.service.iqs.get(2).accept(disco);
        h.drain();

        assertEquals(1, h.service.mamRequests.size());
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(0).getMucHistoryPurpose());
        assertEquals(0, h.f.room.getMucRecoveryAnchor().getTimestamp());
        h.finish(0, true, null, null);
        assertTrue(MamDiagnostics.recoveryReport().contains("event=MUC_MAM_DISCOVERED"));
    }

    @Test public void lateDiscoveryKeepsZeroFloorEvenAfterLiveDelivery() throws Exception {
        final var h = fresh();
        joinWithoutMam(h);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        assertEquals(1, h.f.room.countMessages());
        assertTrue(h.f.room.getLastMessageTransmitted().getTimestamp() > 0);
        h.service.fetchConferenceConfiguration(h.f.room);
        h.service.iqs.get(1).accept(mamDisco());
        h.drain();

        assertEquals(1, h.service.mamRequests.size());
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertEquals(0, h.f.room.getMucRecoveryAnchor().getTimestamp());
        assertNull(h.query(0).getReference());
        assertTrue(MamDiagnostics.recoveryReport().contains("source=BEFORE_DISCOVERY anchor_time=false"
                + " anchor_cursor=false resident=1"));
    }

    @Test public void lateDiscoveryKeepsAnExistingArchiveCursorWhenTimelineIsEmpty() throws Exception {
        final var h = new MamTestHarness();
        h.service.joinMuc(h.f.room);
        h.f.disco(0);
        h.f.selfPresence();
        h.drain();
        assertTrue(h.service.mamRequests.isEmpty());

        h.service.fetchConferenceConfiguration(h.f.room);
        h.service.iqs.get(1).accept(mamDisco());
        h.drain();

        assertEquals(1, h.service.mamRequests.size());
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals("floor:opaque:z", h.f.room.getMucRecoveryAnchor().getReference());
        assertEquals("floor:opaque:z", h.query(0).getReference());
        assertTrue(MamDiagnostics.recoveryReport().contains("source=SAVED_RECOVERY anchor_time=true"
                + " anchor_cursor=true resident=0"));
    }

    @Test public void oldDiscoResultCannotStartHistoryAfterOptionsOrConnectionIsReplaced() throws Exception {
        for (boolean replaceConnection : List.of(false, true)) {
            final var h = fresh();
            joinWithoutMam(h);
            h.service.fetchConferenceConfiguration(h.f.room);
            if (replaceConnection) h.f.account.setXmppConnection(new XmppConnection(h.f.account, h.service));
            else h.f.room.resetMucOptions();
            h.service.iqs.get(1).accept(mamDisco());
            h.drain();

            assertTrue(h.service.mamRequests.isEmpty());
            assertNull(h.f.room.getMucRecoveryAnchor());
            assertFalse(h.f.options().mamSupport());
        }
    }

    @Test public void emptyRoomWithDurableClearKeepsItsTimeFloor() throws Exception {
        final var h = fresh();
        h.f.room.setLastClearHistory(h.floorTime, null);
        h.join();

        assertEquals(0, h.f.room.countMessages());
        assertEquals(h.floorTime, h.f.room.getMucRecoveryAnchor().getTimestamp());
        assertEquals(h.floorTime, h.query(0).getStart());
        assertTrue(MamDiagnostics.recoveryReport().contains("source=HISTORY_CLEAR anchor_time=true"
                + " anchor_cursor=false resident=0"));
    }

    private static void joinWithoutMam(MamTestHarness h) {
        h.service.joinMuc(h.f.room);
        h.f.disco(0);
        h.f.selfPresence();
        h.drain();
        assertTrue(h.f.options().getJoinAttempt().hasConfirmedMembership());
        assertTrue(h.service.mamRequests.isEmpty());
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    private static Iq mamDisco() {
        final var iq = new Iq(Iq.Type.RESULT);
        final var features = iq.addChild("query", Namespace.DISCO_INFO);
        features.addChild("feature").setAttribute("var", MAM);
        features.addChild("feature").setAttribute("var", Namespace.STANZA_IDS);
        return iq;
    }

    @Test public void freshBootstrapAndItsFailedRetryCannotReuseStaleScrollCursor() throws Exception {
        var h = fresh(); h.f.room.setFirstMamReference("stale:scroll"); h.join();
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(0).getMucHistoryPurpose());
        assertNull(h.query(0).getReference()); assertNull(h.f.room.getFirstMamReference());
        h.timeout(0); assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(1).getMucHistoryPurpose());
        assertNull(h.query(1).getReference()); h.timeout(1); assertIncomplete(h);
    }
    @Test public void completeRecentArchiveMarksOlderHistoryExhausted() throws Exception {
        var h = fresh(); h.join(); h.result(0, 1); h.result(0, 2);
        h.finish(0, true, "archive-1", "archive-2");
        assertNull(h.f.room.getMucRecoveryAnchor()); assertFalse(h.f.room.hasMessagesLeftOnServer());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void unstableCompleteBootstrapKeepsMessagesAndRetriesTheOriginalBoundaryOnce() throws Exception {
        final var h = fresh(); h.join();
        h.result(0, 1);
        h.finishUnstable(0, "archive-1", "archive-1");
        assertEquals(1, h.f.room.countMessages());
        assertNull(h.f.room.getFirstMamReference());
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        assertTrue(h.f.room.hasMessagesLeftOnServer());
        assertEquals(2, h.service.mamRequests.size());
        assertNull(h.cursor(1, "before"));
        h.result(1, 1);
        h.finishUnstable(1, "archive-1", "archive-1");
        assertEquals(1, h.service.writes);
        assertIncomplete(h);
        assertEquals(2, h.service.mamRequests.size());
        assertTrue(h.f.room.hasMessagesLeftOnServer());
    }

    @Test public void unstableManualPageCannotMoveTheCursorAndStableRetryCan() throws Exception {
        final var h = fresh(); h.join();
        h.finish(0, true, null, null);
        h.f.room.setHasMessagesLeftOnServer(true);
        h.f.room.setFirstMamReference("previous-cursor");
        final var archive = h.service.getMessageArchiveService();
        archive.queryHistoryPage(h.f.room, h.floorTime + 8000, true, (count, room) -> {});
        h.result(1, 1);
        h.finishUnstable(1, "archive-1", "archive-1");
        assertEquals("previous-cursor", h.f.room.getFirstMamReference());
        assertEquals("previous-cursor", h.cursor(2, "before"));
        assertTrue(h.f.room.hasMessagesLeftOnServer());
        h.result(2, 1);
        h.finishMessages(2, true, 1, 1);
        assertEquals("archive-1", h.f.room.getFirstMamReference());
        assertFalse(h.f.room.hasMessagesLeftOnServer());
        assertEquals(1, h.service.writes);
    }

    @Test public void unstableFinFromObsoleteTransportCannotStartRetryOrPublishCursor() throws Exception {
        final var h = fresh(); h.join();
        final var old = h.f.account.getXmppConnection();
        h.f.account.setXmppConnection(new XmppConnection(h.f.account, h.service));
        assertNotSame(old, h.f.account.getXmppConnection());
        h.finishUnstable(0, null, null);
        assertEquals(1, h.service.mamRequests.size());
        assertNull(h.f.room.getFirstMamReference());
        assertNotNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void emptyCompleteArchiveIsAValidBootstrap() throws Exception {
        var h = fresh(); h.join(); h.finish(0, true, null, null);
        assertNull(h.f.room.getMucRecoveryAnchor()); assertFalse(h.f.room.hasMessagesLeftOnServer());
        assertEquals(0, h.f.room.countMessages()); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void shortServerLimitedPageCompletesWithoutAutomaticPaging() throws Exception {
        var h = fresh(); h.join(); h.result(0, 1); h.result(0, 2);
        h.finish(0, false, "archive-1", "archive-2");
        assertNull(h.f.room.getMucRecoveryAnchor()); assertTrue(h.f.room.hasMessagesLeftOnServer());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(2, h.service.writes); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void twoInvisiblePagesLeadToOrdinaryMessagesOnTheThirdPage() throws Exception {
        final var h = fresh();
        h.join();
        archivedControl(h, 0, 31, false);
        h.finishMessages(0, false, 31, 31);
        assertEquals(0, h.f.room.countMessages());
        assertEquals("archive-31", h.cursor(1, "before"));
        assertNotNull(h.f.room.getMucRecoveryAnchor());

        archivedControl(h, 1, 21, true);
        h.finishMessages(1, false, 21, 21);
        assertEquals(0, h.f.room.countMessages());
        assertEquals("archive-21", h.cursor(2, "before"));

        h.result(2, 11);
        h.result(2, 12);
        h.finishMessages(2, false, 11, 12);
        assertEquals(3, h.service.mamRequests.size());
        assertEquals(2, h.f.room.countMessages());
        assertEquals(2, h.service.writes);
        assertEquals("archive-11", h.f.room.getFirstMamReference());
        assertNull(h.f.room.getMucRecoveryAnchor());
        assertTrue(h.f.room.hasMessagesLeftOnServer());
        final String report = MamDiagnostics.recoveryReport();
        assertTrue(report.contains("io=1 received=1 stored_new=0 durable=true reason=NEXT visible_new=0 dispositions=CONTROL"));
        assertTrue(report.contains("io=2 received=1 stored_new=0 durable=true reason=NEXT visible_new=0 dispositions=RETRACTED_OR_MODERATED"));
        assertTrue(report.contains("io=3 received=2 stored_new=2 durable=true reason=CAP visible_new=2"));
        assertFalse(report.contains("archive-21"));
        assertFalse(report.contains("synthetic 11"));
    }

    @Test public void invisiblePageBudgetLeavesManualCursorEvenWithoutATimeline() throws Exception {
        final var h = fresh();
        h.join();
        for (int page = 0; page < 3; page++) {
            final int n = 31 - 10 * page;
            archivedControl(h, page, n, true);
            h.finishMessages(page, false, n, n);
        }
        assertEquals(3, h.service.mamRequests.size());
        assertEquals(0, h.f.room.countMessages());
        assertTrue(h.f.room.hasMessagesLeftOnServer());
        assertEquals("archive-11", h.f.room.getFirstMamReference());

        inlineReader(h);
        final var loaded = new AtomicInteger();
        h.service.loadMoreMessages(h.f.room, 0, false, (count, room) -> loaded.addAndGet(count));
        assertEquals(4, h.service.mamRequests.size());
        assertEquals(MANUAL_PAGE, h.query(3).getMucHistoryPurpose());
        assertEquals("archive-11", h.cursor(3, "before"));
        archivedControl(h, 3, 1, true);
        h.finishMessages(3, false, 1, 1);
        assertEquals(0, loaded.get());
        assertEquals("archive-1", h.cursor(4, "before"));
        h.result(4, 0);
        h.finishMessages(4, true, 0, 0);
        assertEquals(1, loaded.get());
        assertFalse(h.f.room.hasMessagesLeftOnServer());
    }

    @Test public void failedPersistenceOnSecondPageLeavesTheLastProvenCursor() throws Exception {
        final var h = fresh();
        h.join();
        archivedControl(h, 0, 31, false);
        h.finishMessages(0, false, 31, 31);
        h.service.failureAt = 1;
        h.service.realScsFailure = true;
        h.result(1, 21);
        h.finishMessages(1, false, 21, 21);

        assertIncomplete(h);
        assertEquals(2, h.service.mamRequests.size());
        assertEquals("archive-31", h.f.room.getFirstMamReference());
        assertEquals(0, h.f.room.countMessages());
    }

    @Test public void repeatedCursorCannotAuthorizeAnotherEmptyPage() throws Exception {
        final var h = fresh();
        h.join();
        archivedControl(h, 0, 31, false);
        h.finishMessages(0, false, 31, 31);
        archivedControl(h, 1, 21, false);
        h.finishMessages(1, false, 21, 21);
        archivedControl(h, 2, 31, false);
        h.finishMessages(2, true, 31, 31);

        assertIncomplete(h);
        assertEquals("archive-21", h.f.room.getFirstMamReference());
        assertTrue(h.f.room.hasMessagesLeftOnServer());
    }

    @Test public void archiveFinAfterHistoryClearCannotMoveTheCursor() throws Exception {
        final var h = fresh();
        h.join();
        archivedControl(h, 0, 31, false);
        h.f.room.setLastClearHistory(h.floorTime + 60_000, null);
        h.finishMessages(0, false, 31, 31);
        assertNull(h.f.room.getFirstMamReference());
        assertEquals(1, h.service.mamRequests.size());
    }

    @Test public void manualInvisiblePagesResumeFromLastCommittedCursorAfterColdRestore() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.floorTime + 40_000;
        manualPage(h, end);
        archivedControl(h, 1, 30, false);
        h.finishMessages(1, false, 30, 30);
        archivedControl(h, 2, 20, false);
        h.finishMessages(2, false, 20, 20);
        assertEquals("archive-20", h.cursor(3, "before"));
        h.service.holdRecoveryWrites = true;
        archivedControl(h, 3, 10, false);
        h.finishMessages(3, false, 10, 10);

        assertEquals(4, h.service.mamRequests.size());
        final var oldRow = new android.content.ContentValues(h.service.saved);
        h.service.heldRecoveryWrites.remove(0).run();
        h.drain();
        final var committedRow = new android.content.ContentValues(h.service.saved);

        final var beforeCommit = new MamTestHarness(oldRow, h.f.account, h.service.rows);
        manualPage(beforeCommit, end + 1000);
        assertEquals("archive-20", beforeCommit.cursor(0, "before"));
        assertEquals(end, beforeCommit.query(0).getEnd());

        final var afterCommit = new MamTestHarness(committedRow, h.f.account, h.service.rows);
        manualPage(afterCommit, end + 1000);
        assertEquals("archive-10", afterCommit.cursor(0, "before"));
        assertEquals(end, afterCommit.query(0).getEnd());
    }

    @Test public void rejectedManualCursorIsSkippedAfterRestartAndReplaysOriginalBounds() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.floorTime + 40_000;
        manualPage(h, end);
        archivedControl(h, 1, 30, false);
        h.finishMessages(1, false, 30, 30);
        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertNull(h.cursor(3, "before"));
        assertEquals(end, h.query(3).getEnd());

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        manualPage(restarted, end - 5000);
        assertNull(restarted.cursor(0, "before"));
        assertEquals(end, restarted.query(0).getEnd());
        archivedControl(restarted, 0, 30, false);
        restarted.finishMessages(0, false, 30, 30);
        assertEquals(1, restarted.service.mamRequests.size());
    }

    @Test public void secondManualCursorRejectionIsRememberedWithoutAnotherFallback() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.floorTime + 40_000;
        manualPage(h, end);
        archivedControl(h, 1, 30, false);
        h.finishMessages(1, false, 30, 30);
        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();
        archivedControl(h, 3, 29, false);
        h.finishMessages(3, false, 29, 29);
        assertEquals("archive-29", h.cursor(4, "before"));
        h.service.mamCallbacks.get(4).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertEquals(5, h.service.mamRequests.size());
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        final var saved = reopened.f.room.readMucManualPage(reopened.f.room.getMucManualPageState(), MAM, 0);
        assertEquals("archive-29", saved.cursor());
        assertTrue(saved.rejected());
        manualPage(reopened, end - 5000);
        assertNull(reopened.cursor(0, "before"));
        assertEquals(end, reopened.query(0).getEnd());
    }

    @Test public void stableEmptyManualPageStaysExhaustedAfterRestart() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.floorTime + 40_000;
        manualPage(h, end);
        h.finish(1, true, null, null);
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        manualPage(reopened, end + 5000);
        assertTrue(reopened.service.mamRequests.isEmpty());
        assertFalse(reopened.f.room.hasMessagesLeftOnServer());
    }

    @Test public void clearHistoryFencesInFlightManualWriteAndInvalidatesSavedCursor() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.floorTime + 40_000;
        manualPage(h, end);
        archivedControl(h, 1, 30, false);
        h.finishMessages(1, false, 30, 30);
        h.service.holdRecoveryWrites = true;
        archivedControl(h, 2, 20, false);
        h.finishMessages(2, false, 20, 20);
        final var old = h.f.room.getMucManualPageState();
        h.f.room.setLastClearHistory(h.floorTime, "clear-id");
        h.service.heldRecoveryWrites.remove(0).run();
        h.drain();
        assertNull(h.f.room.readMucManualPage(h.f.room.getMucManualPageState(), MAM, 0));
        assertEquals(old.encoded(), h.f.room.getMucManualPageState().encoded());
        assertEquals(3, h.service.mamRequests.size());
    }

    private MamTestHarness readyForManualHistory() throws Exception {
        final var h = fresh();
        h.join();
        h.finish(0, true, null, null);
        return h;
    }

    private static void manualPage(MamTestHarness h, long end) {
        final var opts = h.f.room.getMucOptions();
        opts.setOnline();
        if (!opts.mamSupport()) {
            final var disco = new Iq(Iq.Type.RESULT);
            disco.addChild("query", Namespace.DISCO_INFO).addChild("feature").setAttribute("var", MAM);
            opts.updateConfiguration(new eu.siacs.conversations.entities.ServiceDiscoveryResult(disco));
        }
        h.service.getMessageArchiveService().queryHistoryPage(h.f.room, end, true, (count, room) -> {});
        h.drain();
    }

    private static void archivedControl(MamTestHarness h, int page, int n, boolean tombstone) {
        final var envelope = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        final var forwarded = (Forwarded) envelope.findChild("result", MAM).findChild("forwarded", Namespace.FORWARD);
        final var stanza = forwarded.getMessage();
        stanza.removeChild(stanza.findChild("body"));
        if (tombstone) stanza.addChild("retracted", Namespace.MESSAGE_RETRACT);
        else stanza.addChild("subject").setContent("synthetic historical subject");
        h.parser.accept(envelope);
    }

    @Test public void serverMayReturnFiveDurableResultsForRequestedMaxTen() throws Exception {
        var h = fresh(); h.join(); assertEquals(10, h.query(0).getRequestedPageSize());
        for (int n = 1; n <= 5; n++) h.result(0, n);
        h.finish(0, false, "archive-1", "archive-5");
        assertNull(h.f.room.getMucRecoveryAnchor()); assertTrue(h.f.room.hasMessagesLeftOnServer());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals("archive-1", h.f.room.getFirstMamReference());
        assertEquals(5, h.service.writes); assertEquals(5, h.service.rows.size());
        assertEquals(1, h.service.mamRequests.size()); assertFalse(h.service.retryMucHistoryRecovery(h.f.room));
    }
    @Test public void emptyIncompletePageCannotConfirmBootstrap() throws Exception {
        var h = fresh(); h.join(); h.finish(0, false, "archive-1", "archive-5");
        assertIncomplete(h); assertEquals(0, h.service.writes); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void serverLimitedPageStillRequiresEveryWriteToSucceed() throws Exception {
        for (int failure : new int[]{1, 3, 5}) {
            var h = fresh(); h.join(); h.service.failureAt = failure; h.service.realScsFailure = true;
            for (int n = 1; n <= 5; n++) h.result(0, n);
            h.finish(0, false, "archive-1", "archive-5");
            assertIncomplete(h); assertEquals(4, h.service.rows.size());
            assertEquals(1, h.service.failures); assertEquals(1, h.service.mamRequests.size());
        }
    }
    @Test public void foreignQueryResultsCannotAuthorizeAnEmptyBootstrapPage() throws Exception {
        var h = fresh(); h.join();
        for (int n = 1; n <= 5; n++) h.parser.accept(h.envelope("different-query", n, h.floorTime + n * 1000L));
        h.finish(0, false, "archive-1", "archive-5");
        assertIncomplete(h); assertEquals(0, h.service.writes); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void mismatchedFinQueryIdCannotConfirmServerLimitedPage() throws Exception {
        var h = fresh(); h.join(); for (int n = 1; n <= 5; n++) h.result(0, n);
        var response = fin(false, "archive-1", "archive-5");
        response.findChild("fin", MAM).setAttribute("queryid", "different-query");
        h.service.mamCallbacks.get(0).accept(response); h.drain();
        assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void overLimitPageCannotClaimNormalBoundedCompletion() throws Exception {
        var h = fresh(); h.join(); for (int n = 1; n <= 11; n++) h.result(0, n);
        h.finish(0, false, "archive-1", "archive-11");
        assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void missingOrEmptyBoundariesDoNotConfirmBootstrap() throws Exception {
        for (String[] boundary : new String[][]{{null, "l"}, {"", "l"}, {"f", null}, {"f", ""}}) {
            var h = fresh(); h.join(); recentPage(h); h.finish(0, false, boundary[0], boundary[1]);
            assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
        }
    }
    @Test public void invalidBoundaryCannotConfirmEvenACompleteBootstrap() throws Exception {
        var h = fresh(); h.join(); h.result(0, 1); h.finish(0, true, "archive-1", "");
        assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void invalidBoundaryCannotConfirmAnExistingRecovery() throws Exception {
        var h = new MamTestHarness(); h.join(); h.result(0, 1); h.finish(0, true, "", "archive-1");
        assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void failureAtFirstMiddleOrLastWriteCannotBeHiddenByBoundedSuccess() throws Exception {
        for (int failure : new int[]{1, 5, 10}) {
            var h = fresh(); h.join(); h.service.failureAt = failure; h.service.realScsFailure = true;
            recentPage(h); finishRecent(h); assertIncomplete(h);
            assertEquals(1, h.service.failures); assertEquals(9, h.service.rows.size());
            assertEquals(1, h.service.mamRequests.size());
        }
    }
    @Test public void exceptionBeforeFinKeepsFloorForRecovery() throws Exception {
        var h = fresh(); h.join(); h.service.failureAt = 1; h.service.throwWrite = true;
        assertThrows(IllegalStateException.class, () -> h.result(0, 1));
        h.finish(0, true, "f", "l"); assertIncomplete(h);
    }
    @Test public void timeoutAndIqErrorAreNotNormalPageLimits() throws Exception {
        for (boolean timeout : new boolean[]{false, true}) {
            var h = fresh(); h.join(); h.result(0, 1);
            h.service.mamCallbacks.get(0).accept(timeout ? Iq.TIMEOUT : new Iq(Iq.Type.ERROR)); h.drain();
            assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
        }
    }
    @Test public void explicitRetryOfFailedInitialRequestUsesStrictRecovery() throws Exception {
        var h = fresh(); h.join(); h.timeout(0);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(1).getMucHistoryPurpose());
        for (int n = 1; n <= 10; n++) h.result(1, n);
        h.finishMessages(1, false, 1, 10);
        assertNotNull(h.f.room.getMucRecoveryAnchor()); assertEquals("archive-10", h.cursor(2, "after"));
        assertEquals(3, h.service.mamRequests.size());
    }
    @Test public void serializedZeroAnchorAfterInterruptedBootstrapIsNeverFresh() throws Exception {
        var first = fresh(); first.join();
        var restarted = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
        restarted.join(); assertEquals(MISSING_RANGE_RECOVERY, restarted.query(0).getMucHistoryPurpose());
        recentPage(restarted); finishRecent(restarted);
        assertNotNull(restarted.f.room.getMucRecoveryAnchor()); assertEquals("archive-10", restarted.cursor(1, "after"));
    }
    @Test public void preexistingZeroFloorInSameProcessIsStrictRecovery() throws Exception {
        var h = new MamTestHarness(); h.f.room.setMucRecoveryAnchor(new MamReference(0)); h.join();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        recentPage(h); finishRecent(h);
        assertNotNull(h.f.room.getMucRecoveryAnchor()); assertEquals("archive-10", h.cursor(1, "after"));
    }
    @Test public void existingResidentHistoryAndFrozenFloorKeepForwardRecovery() throws Exception {
        var h = new MamTestHarness(); h.join();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertEquals("floor:opaque:z", h.cursor(0, "after"));
        h.result(0, 1); h.finishMessages(0, true, 1, 1); assertNull(h.f.room.getMucRecoveryAnchor());
    }
    @Test public void unloadedDurableRowsCannotBeMisclassifiedAsNewHistory() throws Exception {
        var h = fresh(); var row = new Message(h.f.room, "previously stored", 0);
        row.setServerMsgId("stored"); row.setTime(h.floorTime - 1000);
        assertTrue(h.service.persistIncomingMessage(row)); assertEquals(0, h.f.room.countMessages());
        h.join(); assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        h.timeout(0); assertIncomplete(h);
    }
    @Test public void unknownHistoryProbeCannotAuthorizeBootstrap() throws Exception {
        var h = fresh(); h.service.unknownHistoryProbe = true; h.join();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        h.timeout(0); assertIncomplete(h);
    }
    @Test public void historyProbeRunsOutsideBothJoinMonitorsAfterFloorIsSaved() throws Exception {
        var h = fresh();
        var field = XmppConnectionService.class.getDeclaredField("pendingMucCatchups"); field.setAccessible(true);
        Object pendingMonitor = field.get(h.service);
        var probes = new AtomicInteger();
        h.service.duringHistoryProbe = () -> {
            assertFalse(Thread.holdsLock(h.f.room)); assertFalse(Thread.holdsLock(pendingMonitor));
            assertNotNull(h.f.room.getMucRecoveryAnchor());
            assertNotNull(restore(h.service.saved, h.f.account).getMucRecoveryAnchor());
            assertEquals(0, h.f.room.getMucRecoveryAnchor().getTimestamp()); probes.incrementAndGet();
        };
        h.join(); assertEquals(1, probes.get());
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(0).getMucHistoryPurpose());
        h.timeout(0); assertIncomplete(h);
    }
    @Test public void databaseProbeExceptionFallsBackToStrictRecoveryWithFrozenZeroFloor() throws Exception {
        var h = fresh(); h.service.throwHistoryProbe = true; h.join();
        assertEquals(1, h.service.historyProbeReads);
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(0, h.f.room.getMucRecoveryAnchor().getTimestamp());
        assertNotNull(restore(h.service.saved, h.f.account).getMucRecoveryAnchor());
        h.timeout(0); assertIncomplete(h); assertEquals(1, h.service.mamRequests.size());
    }
    @Test public void liveArrivalAfterProbeSnapshotKeepsOriginalFloorAndStrictRecovery() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> h.parser.accept(h.live(5, h.floorTime + 5000));
        h.join(); assertEquals(1, h.f.room.countMessages()); assertEquals(1, h.service.writes);
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertEquals(0, h.f.room.getMucRecoveryAnchor().getTimestamp()); assertNull(h.cursor(0, "after"));
        h.timeout(0); assertIncomplete(h);
        assertEquals(0, restore(h.service.saved, h.f.account).getMucRecoveryAnchor().getTimestamp());
    }
    @Test public void residentChangeDuringProbeRemainsStrictEvenIfRoomBecomesEmptyAgain() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> {
            h.f.room.add(new Message(h.f.room, "resident change", 0)); h.f.room.clearMessages();
        };
        h.join(); assertEquals(0, h.f.room.countMessages());
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        h.timeout(0); assertIncomplete(h);
    }
    @Test public void changedMembershipDuringProbeCannotPromoteOldRequest() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> h.f.options().setOffline();
        h.join(); assertTrue(h.service.mamRequests.isEmpty()); assertNotNull(h.f.room.getMucRecoveryAnchor());
        h.service.duringHistoryProbe = null; h.join();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(1, h.service.historyProbeReads); h.timeout(0); assertIncomplete(h);
    }
    @Test public void leaveAccountOrRoomReplacementDuringProbeRejectsStaleWork() throws Exception {
        for (int action = 0; action < 3; action++) {
            var h = fresh(); final int change = action; String[] afterChange = new String[1];
            h.service.duringHistoryProbe = () -> {
                if (change == 0) h.service.leaveMuc(h.f.room);
                else if (change == 1) h.f.room.setAccount(new Account(Jid.of("replacement@example.test"), ""));
                else h.f.room.setContactJid(Jid.of("replacement@conference.example"));
                afterChange[0] = h.f.room.getAttributes().toString();
            };
            h.join(); assertTrue(h.service.mamRequests.isEmpty());
            assertEquals(afterChange[0], h.f.room.getAttributes().toString());
        }
    }
    @Test public void changedRecoveryAnchorDuringProbeCannotBePromotedToInitial() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> {
            assertTrue(h.f.room.persistMucRecoveryAnchor(new MamReference(h.floorTime, "changed-floor"), h.service::writeMucRecoveryAnchorRow));
        };
        h.join(); assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals("changed-floor", h.f.room.getMucRecoveryAnchor().getReference());
        h.timeout(0); assertIncomplete(h);
        assertEquals("changed-floor", restore(h.service.saved, h.f.account).getMucRecoveryAnchor().getReference());
    }
    @Test public void historyClearDuringProbeCannotAuthorizeFreshBootstrap() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> {
            h.f.room.setLastClearHistory(h.floorTime, "cleared-history");
            h.service.databaseBackend.updateConversation(h.f.room);
        };
        h.join(); assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertEquals("cleared-history", h.cursor(0, "after"));
        h.timeout(0); assertIncomplete(h);
    }
    @Test public void concurrentStrictDispatchDuringProbeCannotBeUpgradedOrDuplicated() throws Exception {
        var h = fresh(); h.service.duringHistoryProbe = () -> {
            h.service.onMucJoinConfirmed(h.f.options()); h.drain();
            assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        };
        h.join(); assertEquals(1, h.service.mamRequests.size());
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        h.timeout(0); assertIncomplete(h); assertEquals(1, h.service.historyProbeReads);
    }
    @Test public void successfulBootstrapRestartRestoresLatestRowAndCatchesUpFromIt() throws Exception {
        var first = fresh(); first.join(); recentPage(first); finishRecent(first);
        var restarted = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
        // Production startup restores the latest DB row/page before account connection is released.
        var latest = first.service.rows.get("archive-10");
        var restored = new Message(restarted.f.room, "restored latest", 0);
        restored.setUuid(latest.getUuid()); restored.setServerMsgId(latest.getServerMsgId()); restored.setTime(latest.getTimeSent());
        restarted.f.room.add(restored); restarted.join();
        assertEquals(MISSING_RANGE_RECOVERY, restarted.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, restarted.query(0).getPagingOrder());
        assertEquals("archive-10", restarted.cursor(0, "after"));
        restarted.finish(0, true, null, null);
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, restarted.service.getMucHistoryRecoveryState(restarted.f.room));
        assertEquals(1, restarted.service.mamRequests.size());
    }
    @Test public void repeatedSelfPresenceAfterBootstrapCannotRestartIt() throws Exception {
        var h = fresh(); h.join(); recentPage(h); finishRecent(h);
        h.f.selfPresence(); h.service.onMucJoinConfirmed(h.f.options()); h.drain();
        assertEquals(1, h.service.mamRequests.size()); assertNull(h.f.room.getMucRecoveryAnchor());
    }
    @Test public void changedMembershipKeepsNewRecoveryWhenOldBootstrapFinArrives() throws Exception {
        var h = fresh(); h.join(); recentPage(h); h.f.options().setOffline(); h.join();
        assertEquals(1, h.service.mamRequests.size());
        finishRecent(h); assertEquals(2, h.service.mamRequests.size());
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        assertEquals(MISSING_RANGE_RECOVERY, h.query(1).getMucHistoryPurpose());
        h.timeout(1); assertIncomplete(h);
    }
    @Test public void leaveAndAccountReplacementRejectStaleBootstrapCleanup() throws Exception {
        for (boolean leave : new boolean[]{false, true}) {
            var h = fresh(); h.join(); recentPage(h);
            if (leave) h.service.leaveMuc(h.f.room);
            else h.f.room.setAccount(new Account(Jid.of("replacement@example.test"), ""));
            String before = h.f.room.getAttributes().toString();
            h.service.mamCallbacks.get(0).accept(fin(true, "f", "l")); h.drain();
            assertEquals(before, h.f.room.getAttributes().toString()); assertEquals(1, h.service.mamRequests.size());
        }
    }
    @Test public void liveOverlapAndDeferredCleanupPreserveOrderingAndNoDuplicates() throws Exception {
        var h = fresh(); h.join(); h.parser.accept(h.live(5, h.floorTime + 5000));
        recentPage(h); h.service.mamCallbacks.get(0).accept(fin(false, "archive-1", "archive-10"));
        h.parser.accept(h.live(11, h.floorTime + 11000)); h.drain();
        assertNull(h.f.room.getMucRecoveryAnchor()); assertEquals(11, h.service.writes);
        assertEquals(11, h.f.room.countMessages());
        assertEquals(List.of("archive-1", "archive-2", "archive-3", "archive-4", "archive-5", "archive-6",
                "archive-7", "archive-8", "archive-9", "archive-10", "archive-11"),
                h.f.room.snapshotMessages().stream().map(Message::getServerMsgId).toList());
    }
    @Test public void failedAuthoritativePageStillPreventsRecoveryCompletion() throws Exception {
        var h = new MamTestHarness(); long oldStart = System.currentTimeMillis() - 2 * 86_400_000L;
        h.f.room.setMucRecoveryAnchor(new MamReference(oldStart, "old")); h.join();
        assertEquals(1, h.service.mamRequests.size());
        h.result(0, 10); h.finishMessages(0, true, 10, 10);
        assertEquals(2, h.service.mamRequests.size());
        h.service.failureAt = 2;
        h.result(1, 2); h.finishMessages(1, true, 2, 2); assertIncomplete(h);
    }
    @Test public void lazyScrollReadsLocalPageBeforeOneBoundedServerPage() throws Exception {
        var h = fresh(); h.join(); recentPage(h); finishRecent(h); inlineReader(h);
        var olderLocal = new Message(h.f.room, "https://example.test/old.ogg", 0);
        olderLocal.setType(Message.TYPE_FILE); olderLocal.setTime(h.floorTime - 1000); h.service.localHistoryPage.add(olderLocal);
        var loaded = new AtomicInteger();
        h.service.loadMoreMessages(h.f.room, h.floorTime + 1000, false, (count, room) -> loaded.addAndGet(count));
        assertEquals(1, loaded.get()); assertEquals(1, h.service.mamRequests.size());
        h.service.loadMoreMessages(h.f.room, olderLocal.getTimeSent(), false, (count, room) -> loaded.addAndGet(count));
        assertEquals(2, h.service.historyPageReads); assertEquals(2, h.service.mamRequests.size());
        assertEquals(MANUAL_PAGE, h.query(1).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(1).getPagingOrder());
        assertEquals(10, h.query(1).getRequestedPageSize()); assertEquals("archive-1", h.cursor(1, "before"));
        for (int n = -10; n < 0; n++) h.result(1, n);
        h.finish(1, false, "archive--10", "archive--1");
        assertEquals(2, h.service.mamRequests.size()); assertNull(h.f.room.getMucRecoveryAnchor());
        assertEquals(11, loaded.get());
    }
    @Test public void optionalOlderQueryCannotTurnSuccessfulInitialPageIntoIncompleteRecovery() throws Exception {
        var h = fresh(); h.join(); recentPage(h);
        h.service.mamCallbacks.get(0).accept(fin(false, "archive-1", "archive-10"));
        var older = h.service.getMessageArchiveService().query(h.f.room, new MamReference(0), h.floorTime + 1000, false);
        assertNotNull(older); h.drain();
        assertNull(h.f.room.getMucRecoveryAnchor());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        h.finish(1, true, null, null); assertFalse(h.f.room.hasMessagesLeftOnServer());
    }
    @Test public void lazyArchiveExhaustionStopsFurtherServerPaging() throws Exception {
        var h = fresh(); h.join(); recentPage(h); finishRecent(h); inlineReader(h);
        h.service.loadMoreMessages(h.f.room, h.floorTime + 1000, false, (count, room) -> {});
        h.finish(1, true, null, null); assertFalse(h.f.room.hasMessagesLeftOnServer());
        h.service.loadMoreMessages(h.f.room, h.floorTime, false, (count, room) -> {});
        assertEquals(2, h.service.mamRequests.size()); assertNull(h.f.room.getMucRecoveryAnchor());
    }
    @Test public void failedAnchorCleanupDoesNotTurnBootstrapIntoSuccess() throws Exception {
        var h = fresh(); h.join(); recentPage(h); h.service.zeroConversationWrite = true;
        h.service.mamCallbacks.get(0).accept(fin(false, "archive-1", "archive-10"));
        h.drain();
        assertIncomplete(h); assertNotNull(restore(h.service.saved, h.f.account).getMucRecoveryAnchor());
    }
}
