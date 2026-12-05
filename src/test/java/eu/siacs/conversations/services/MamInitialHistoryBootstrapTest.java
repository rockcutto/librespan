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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("purpose=INITIAL_RECENT_BOOTSTRAP direction=REVERSE preview=false"
                    + " version=MAM_2 start=false end=false cursor=false"));
            assertTrue(report.contains("event=MUC_MAM_RESULT io=1 received=1 stored_new=1 durable=true"));
            assertFalse(report.contains("archive-1"));
            assertFalse(report.contains("conference.example"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("event=MUC_MAM_DISCOVERED"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("source=BEFORE_DISCOVERY anchor_time=false"
                    + " anchor_cursor=false resident=1"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("source=SAVED_RECOVERY anchor_time=true"
                    + " anchor_cursor=true resident=0"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("source=HISTORY_CLEAR anchor_time=true"
                    + " anchor_cursor=false resident=0"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(1).getMucHistoryPurpose());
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
        h.result(0, 8);
        h.finishMessages(0, false, 8, 8);
        final var saved = restore(h.service.saved, h.f.account);
        final var checkpoint = saved.readMucManualPage(saved.getMucManualPageState(), MAM, 0);
        assertNotNull(checkpoint);
        assertFalse(checkpoint.exhausted());
        assertEquals("archive-8", checkpoint.cursor());
        final int writesBeforeManual = h.service.writes;

        manualPage(h, h.service.rows.get("archive-8").getTimeSent());
        assertEquals(checkpoint.cursor(), h.cursor(1, "before"));
        h.result(1, 1);
        h.finishUnstable(1, "archive-1", "archive-1");

        final var afterUnstable = restore(h.service.saved, h.f.account);
        assertEquals(checkpoint, afterUnstable.readMucManualPage(afterUnstable.getMucManualPageState(), MAM, 0));
        assertEquals(checkpoint.cursor(), h.f.room.getFirstMamReference());
        assertEquals(checkpoint.cursor(), h.cursor(2, "before"));
        assertEquals(checkpoint.start(), h.query(2).getStart());
        assertEquals(checkpoint.end(), h.query(2).getEnd());
        assertTrue(h.service.hasOlderMamHistory(h.f.room));

        h.result(2, 1);
        h.finishMessages(2, true, 1, 1);
        final var afterStable = restore(h.service.saved, h.f.account);
        final var exhausted = afterStable.readMucManualPage(afterStable.getMucManualPageState(), MAM, 0);
        assertNotNull(exhausted);
        assertEquals("archive-1", exhausted.cursor());
        assertTrue(exhausted.exhausted());
        assertEquals("archive-1", h.f.room.getFirstMamReference());
        assertFalse(h.service.hasOlderMamHistory(h.f.room));
        assertFalse(h.f.room.hasMessagesLeftOnServer());
        assertEquals(writesBeforeManual + 1, h.service.writes);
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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("io=1 received=1 stored_new=0 durable=true reason=NEXT visible_new=0 dispositions=CONTROL"));
            assertTrue(report.contains("io=2 received=1 stored_new=0 durable=true reason=NEXT visible_new=0 dispositions=RETRACTED_OR_MODERATED"));
            assertTrue(report.contains("io=3 received=2 stored_new=2 durable=true reason=CAP visible_new=2"));
            assertFalse(report.contains("archive-21"));
            assertFalse(report.contains("synthetic 11"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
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
        final long end = h.f.room.getLastMessageTransmitted().getTimestamp();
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
        final long end = h.f.room.getLastMessageTransmitted().getTimestamp();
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
        final long end = h.f.room.getLastMessageTransmitted().getTimestamp();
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
        final long end = h.f.room.getLastMessageTransmitted().getTimestamp();
        manualPage(h, end);
        h.finish(1, true, null, null);
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        manualPage(reopened, end + 5000);
        assertTrue(reopened.service.mamRequests.isEmpty());
        assertFalse(reopened.f.room.hasMessagesLeftOnServer());
    }

    @Test public void lateForwardRecoveryCannotReopenExhaustedManualHistory() throws Exception {
        final var h = fresh();
        h.join();
        h.result(0, 30);
        h.finishMessages(0, false, 30, 30);
        manualPage(h, h.floorTime + 40_000);
        h.finish(1, true, null, null);
        assertFalse(h.service.hasOlderMamHistory(h.f.room));

        assertTrue(h.f.room.persistMucRecoveryAnchor(new MamReference(h.floorTime, "older-anchor", MAM),
                h.service::writeMucRecoveryAnchorRow));
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.result(2, 35);
        h.finishMessages(2, true, 35, 35);
        assertNull(h.f.room.getMucRecoveryState());
        assertFalse(h.service.hasOlderMamHistory(h.f.room));

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        final var disco = new Iq(Iq.Type.RESULT);
        disco.addChild("query", Namespace.DISCO_INFO).addChild("feature").setAttribute("var", MAM);
        reopened.f.room.getMucOptions().updateConfiguration(new eu.siacs.conversations.entities.ServiceDiscoveryResult(disco));
        assertFalse(reopened.service.hasOlderMamHistory(reopened.f.room));
    }

    @Test public void clearHistoryFencesInFlightManualWriteAndInvalidatesSavedCursor() throws Exception {
        final var h = readyForManualHistory();
        final long end = h.f.room.getLastMessageTransmitted().getTimestamp();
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
        final var h = new MamTestHarness();
        h.join();
        assertEquals(MISSING_RANGE_RECOVERY, h.query(0).getMucHistoryPurpose());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        // A confirmed forward catch-up leaves real local history and an untouched older archive.
        h.result(0, 40);
        h.finishMessages(0, true, 40, 40);
        final var latest = h.service.rows.get("archive-40");
        assertNotNull(latest);
        assertEquals(latest.getTimeSent(), h.f.room.getLastMessageTransmitted().getTimestamp());
        assertNull(h.f.room.getMucRecoveryState());
        assertNull(restore(h.service.saved, h.f.account).getMucManualPageState().encoded());
        assertTrue(h.service.hasOlderMamHistory(h.f.room));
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
    @Test public void explicitRetryOfFailedInitialRequestKeepsBoundedPurpose() throws Exception {
        var h = fresh(); h.join(); h.timeout(0);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(1).getMucHistoryPurpose());
        for (int n = 1; n <= 10; n++) h.result(1, n);
        h.finishMessages(1, false, 1, 10);
        assertNull(h.f.room.getMucRecoveryAnchor());
        assertEquals(2, h.service.mamRequests.size());
    }

    @Test public void bootstrapPurposeAndFirstCoverageSurviveRestart() throws Exception {
        var first = fresh(); first.join();
        assertTrue(restore(first.service.saved, first.f.account).getMucRecoveryState().isBootstrap());
        var restarted = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
        restarted.join(); assertEquals(INITIAL_RECENT_BOOTSTRAP, restarted.query(0).getMucHistoryPurpose());
        recentPage(restarted); finishRecent(restarted);
        assertNull(restarted.f.room.getMucRecoveryAnchor());
        assertEquals(1, restarted.service.mamRequests.size());
        final var saved = restore(restarted.service.saved, restarted.f.account);
        assertTrue(saved.hasMucArchiveProof(MAM, 0));
        assertTrue(saved.hasProvenMamBoundary("archive-1", MAM, 0));
        assertTrue(saved.hasProvenMamBoundary("archive-10", MAM, 0));
        assertEquals("archive-1", saved.readMucManualPage(saved.getMucManualPageState(), MAM, 0).cursor());
    }

    @Test public void clearedHistoryInvalidatesCoverageWithoutReusingItsCursor() throws Exception {
        var h = fresh(); h.join(); recentPage(h); finishRecent(h);
        assertTrue(h.f.room.hasProvenMamBoundary("archive-10", MAM, 0));
        assertFalse(h.f.room.hasProvenMamBoundary("archive-10", "urn:xmpp:mam:1", 0));
        assertFalse(h.f.room.hasProvenMamBoundary("archive-10", MAM, 60));

        h.f.room.setLastClearHistory(h.floorTime, "clear");
        assertFalse(h.f.room.hasMucArchiveProof(MAM, 0));
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
    }

    @Test public void lookupCheckpointSurvivesRestartAndTracksRejectedCursorSeparately() throws Exception {
        var h = fresh(); h.join(); recentPage(h); finishRecent(h);
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime, "legacy", MAM));
        h.service.databaseBackend.updateConversation(h.f.room);
        final long floor = h.floorTime - 60_000;
        final var marker = h.f.room.getMucRecoveryState();
        assertTrue(h.f.room.persistMucRecoveryLookup(marker, MAM, floor, 0, "search-cursor",
                h.service::writeMucRecoveryAnchorRow));
        var restored = restore(h.service.saved, h.f.account);
        final var lookup = restored.getMucRecoveryState().lookupCursor(MAM, 0, 0);
        assertEquals("search-cursor", lookup.before());
        assertEquals(floor, lookup.floor());
        assertNull(restored.getMucRecoveryState().lookupCursor(MAM, floor + 1, 0));
        assertNull(restored.getMucRecoveryState().lookupCursor(MAM, 0, 60));
        assertNull(restored.getMucRecoveryState().progress(floor, MAM));

        assertTrue(h.f.room.rejectMucRecoveryCursor(h.f.room.getMucRecoveryState(), MAM, "search-cursor",
                h.service::writeMucRecoveryAnchorRow));
        restored = restore(h.service.saved, h.f.account);
        assertNull(restored.getMucRecoveryState().lookupCursor(MAM, 0, 0));
        assertTrue(restored.hasProvenMamBoundary("archive-10", MAM, 0));
    }

    @Test public void interruptedEmptyBootstrapCanCompleteAfterProcessRestartWithoutUtc() throws Exception {
        final var first = fresh();
        first.service.archiveTimeOffset = null;
        first.join();
        assertEquals(INITIAL_RECENT_BOOTSTRAP, first.query(0).getMucHistoryPurpose());
        assertNotNull(first.service.saved);

        final var reopened = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals(INITIAL_RECENT_BOOTSTRAP, reopened.query(0).getMucHistoryPurpose());
        assertEquals(0, reopened.query(0).getStart());
        assertEquals(0, reopened.query(0).getEnd());
        assertNull(reopened.cursor(0, "before"));
        reopened.finish(0, true, null, null);

        assertNull(reopened.f.room.getMucRecoveryState());
        assertNull(restore(reopened.service.saved, reopened.f.account).getMucRecoveryState());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                reopened.service.getMucHistoryRecoveryState(reopened.f.room));
    }

    @Test public void resumedBootstrapNeedsStableCheckedDurablePage() throws Exception {
        for (int failure = 0; failure < 3; failure++) {
            final var first = fresh();
            first.join();
            final var reopened = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
            reopened.service.archiveTimeOffset = null;
            reopened.join();

            if (failure == 0) {
                final var before = restore(reopened.service.saved, reopened.f.account);
                reopened.finishUnstable(0, null, null);
                assertEquals(2, reopened.service.mamRequests.size());
                assertEquals(INITIAL_RECENT_BOOTSTRAP, reopened.query(1).getMucHistoryPurpose());
                assertEquals(MessageArchiveService.PagingOrder.REVERSE, reopened.query(1).getPagingOrder());
                assertEquals(0, reopened.query(1).getStart());
                assertEquals(0, reopened.query(1).getEnd());
                assertNull(reopened.cursor(1, "before"));
                assertNotEquals(reopened.id(0), reopened.id(1));
                assertEquals(XmppConnectionService.MucHistoryRecoveryState.SYNCING,
                        reopened.service.getMucHistoryRecoveryState(reopened.f.room));
                final var after = restore(reopened.service.saved, reopened.f.account);
                assertEquals(before.getMucRecoveryState().encoded(), after.getMucRecoveryState().encoded());
                assertEquals(before.getMucManualPageState(), after.getMucManualPageState());
                assertFalse(after.hasMucArchiveProof(MAM, 0));
                reopened.finishUnstable(1, null, null);
                assertEquals(2, reopened.service.mamRequests.size());
            } else if (failure == 1) {
                reopened.result(0, 1);
                reopened.finish(0, false, "wrong", "archive-1");
                assertTrue(reopened.service.rows.containsKey("archive-1"));
            } else {
                reopened.service.zeroConversationWrite = true;
                reopened.finish(0, true, null, null);
            }
            assertIncomplete(reopened);
            assertNotNull(restore(reopened.service.saved, reopened.f.account).getMucRecoveryAnchor());
        }
    }

    @Test public void clearAfterRestartedBootstrapStartedCannotUseItsFin() throws Exception {
        final var first = fresh();
        first.join();
        final var reopened = new MamTestHarness(first.service.saved, first.f.account, first.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        reopened.f.room.setUnresolvedMucClear("new-clear");
        reopened.result(0, 1);
        reopened.finishMessages(0, true, 1, 1);
        assertTrue(reopened.service.rows.isEmpty());
        assertIncomplete(reopened);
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
            assertTrue(h.f.room.persistMucRecoveryAnchor(new MamReference(h.floorTime, "changed-floor", MamTestHarness.MAM), h.service::writeMucRecoveryAnchorRow));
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
        assertNull(h.cursor(0, "after"));
        assertEquals(h.floorTime, h.query(0).getStart());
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
        latest.setMamCursorNamespace(null); // SQL rows from older sessions carry no namespace.
        restarted.f.room.add(latest); restarted.join();
        assertEquals(MISSING_RANGE_RECOVERY, restarted.query(0).getMucHistoryPurpose());
        assertFalse(restarted.query(0).isGapCursorLookup());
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
        assertEquals(INITIAL_RECENT_BOOTSTRAP, h.query(1).getMucHistoryPurpose());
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
        h.f.room.setMucRecoveryAnchor(new MamReference(oldStart, "old", MamTestHarness.MAM)); h.join();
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
    @Test public void olderHistoryWaitsForBootstrapCheckpoint() throws Exception {
        var h = fresh(); h.join(); recentPage(h);
        h.service.holdRecoveryWrites = true;
        h.service.mamCallbacks.get(0).accept(fin(false, "archive-1", "archive-10"));
        assertNull(h.service.getMessageArchiveService().query(
                h.f.room, new MamReference(0), h.floorTime + 1000, false));
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        h.service.holdRecoveryWrites = false;
        h.service.heldRecoveryWrites.remove(0).run();
        h.drain();

        assertNull(h.f.room.getMucRecoveryAnchor());
        assertNotNull(h.service.getMessageArchiveService().query(
                h.f.room, new MamReference(0), h.floorTime + 1000, false));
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

    @Test public void filteredNewestPageReplaysFromFloorAndResumesAfterProcessDeath() throws Exception {
        for (boolean completePreview : new boolean[]{false, true}) {
            final var h = new MamTestHarness();
            h.f.room.setMucRecoveryAnchor(new MamReference(0));
            h.service.archiveTimeOffset = null;
            h.join();
            archivedControl(h, 0, 2, false);
            h.finishMessages(0, completePreview, 2, 2);
            assertNotNull(h.f.room.getMucRecoveryState());
            assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(1).getPagingOrder());
            assertNull(h.query(1).getReference());
            assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                    h.service.getDisplayedMucHistoryRecoveryState(h.f.room));
            archivedControl(h, 1, 1, false);
            h.finishMessages(1, false, 1, 1);
            assertTrue(h.service.rows.isEmpty());
            assertEquals("archive-1", h.cursor(2, "after"));

            final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
            reopened.service.archiveTimeOffset = null;
            reopened.join();
            assertEquals("archive-1", reopened.cursor(0, "after"));
            archivedControl(reopened, 0, 2, false);
            reopened.finishMessages(0, false, 2, 2);
            assertEquals("archive-2", reopened.cursor(1, "after"));
            reopened.finish(1, true, null, null);
            assertNull(restore(reopened.service.saved, reopened.f.account).getMucRecoveryState());
            assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                    reopened.service.getMucHistoryRecoveryState(reopened.f.room));
        }
    }

    @Test public void filteredPreviewWithMismatchedFinNeverStartsFloorReplay() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(0));
        h.service.archiveTimeOffset = null;
        h.join();
        archivedControl(h, 0, 2, false);
        h.finishMessages(0, true, 1, 2);
        assertIncomplete(h);
        assertEquals(1, h.service.mamRequests.size());
    }

    @Test public void unchangedIncompleteStateCannotEvictItsCause() throws Exception {
        org.junit.Assume.assumeTrue(eu.siacs.conversations.BuildConfig.DEBUG);
        final var h = new MamTestHarness();
        h.join();
        h.finish(0, false, null, null);
        assertIncomplete(h);
        final String before = MamDiagnostics.recoveryReport();
        for (int i = 0; i < 300; i++) assertIncomplete(h);
        assertEquals(before, MamDiagnostics.recoveryReport());
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.finish(1, true, null, null);
        h.service.getMucHistoryRecoveryState(h.f.room);
        assertTrue(MamDiagnostics.recoveryReport().contains("history_incomplete range=false unresolved_identity=false"));
    }

    @Test public void emptyCompleteCannotDiscardKnownDeferredEventAfterRestart() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(0));
        h.service.archiveTimeOffset = null;
        h.join();
        archivedControl(h, 0, 7, false);
        h.finishMessages(0, false, 7, 7);
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.join(); // UTC is available again.
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, reopened.query(0).getPagingOrder());
        reopened.finish(0, true, null, null);
        assertIncomplete(reopened);
        assertEquals(java.util.Set.of("archive-7"), reopened.f.room.getMucRecoveryState().pendingPreview(MAM));
        assertTrue(reopened.service.retryMucHistoryRecovery(reopened.f.room));
        reopened.drain();
        archivedControl(reopened, 1, 7, false);
        reopened.finishMessages(1, true, 7, 7);
        assertNull(restore(reopened.service.saved, reopened.f.account).getMucRecoveryState());
    }
}
