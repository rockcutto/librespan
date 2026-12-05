package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import static eu.siacs.conversations.services.MamTestHarness.*;

import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.correction.Replace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.stanza.Message;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamDurableRecoveryTest {
    @Test public void nextPageIsSentOnlyAfterCheckpointCommit() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.service.holdRecoveryWrites = true;
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        assertEquals(1, h.service.mamRequests.size());
        assertNull(restore(h.service.saved, h.f.account).getMucRecoveryState().progress(System.currentTimeMillis(), MAM));
        assertEquals(1, h.service.heldRecoveryWrites.size());
        h.service.heldRecoveryWrites.remove(0).run(); h.drain();
        assertEquals("archive-1", h.cursor(1, "after"));
        assertEquals(1L, restore(h.service.saved, h.f.account).getMucRecoveryState().progress(System.currentTimeMillis(), MAM).pages());
    }

    @Test public void rejectedWriteAndLateFinCannotAdvanceThePreviousCheckpoint() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.result(1, 2); h.service.zeroConversationWrite = true;
        h.finishMessages(1, false, 2, 2);
        h.finishMessages(1, true, 2, 2);
        assertEquals(2, h.service.mamRequests.size());
        assertEquals("archive-1", restore(h.service.saved, h.f.account).getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        h.service.zeroConversationWrite = false;
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.result(2, 2); h.finishMessages(2, true, 2, 2);
        assertEquals(2, h.service.writes);
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void aContentFailureKeepsTheSavedCursorAndCorrelatesRetryInTheReport() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.service.failureAt = 2;
        h.service.realScsFailure = true;
        h.result(1, 2); h.finishMessages(1, true, 2, 2);
        assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.result(2, 2); h.finishMessages(2, true, 2, 2);
        assertNull(h.f.room.getMucRecoveryAnchor());

        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            var logs = MamDiagnostics.recoveryReport();
            var failure = java.util.regex.Pattern.compile(
                    "(room=\\d+ pass=\\d+) event=RESULT_FAILURE reason=SCS_STORE_BEGIN").matcher(logs);
            var firstPass = failure.results().map(match -> match.group(1)).reduce((older, newer) -> newer).orElse(null);
            assertNotNull(logs, firstPass);
            assertTrue(logs.contains(firstPass + " event=PAGE phase=NEXT results=1 saved_pages=1"));
            assertTrue(logs.contains(firstPass + " event=STOP reason=SCS_STORE_BEGIN complete=false"));
            var room = firstPass.split(" ")[0];
            var nextPass = java.util.regex.Pattern.compile(
                    "(" + room + " pass=\\d+) event=START saved_pages=1").matcher(logs);
            assertTrue(logs, nextPass.find());
            assertNotEquals(firstPass, nextPass.group(1));
            assertTrue(logs.contains(nextPass.group(1) + " event=STOP reason=COMPLETE complete=true"));
            assertFalse(logs.contains(h.f.room.getJid().toString()));
            assertFalse(logs.contains("archive-1"));
            assertFalse(logs.contains("synthetic 2"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test public void idleDeadlineRetriesOnlyTwiceFromTheLastDurableCursor() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        for (int page = 1; page <= 3; page++) {
            assertEquals("archive-1", h.cursor(page, "after"));
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(21));
            h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run();
            h.drain();
            if (page < 3) {
                var old = h.service.mamCallbacks.get(page);
                old.accept(fin(true, null, null)); h.drain();
                assertNotNull(h.f.room.getMucRecoveryAnchor());
                h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run(); h.drain();
            }
        }
        assertEquals(4, h.service.mamRequests.size());
        assertEquals(1L, h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).pages());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=TIMEOUT_NO_RESULT"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test public void activeLocalResultDefersTheIdleDeadlineAndFinStillOwnsCompletion() throws Exception {
        var h = new MamTestHarness(); h.join();
        final var page = h.query(0);
        try (final var writing = page.beginMamResult()) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(91));
            h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run();
            assertEquals(1, h.service.mamRequests.size());
            writing.complete(true);
        } finally {
            page.recoveryResultFinished();
        }
        h.finish(0, true, null, null);
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void transientScsFailureRequiresProofAgainOnASeparatePageAttempt() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.service.failureAt = 2;
        h.query(1).noteRecoveryFailure(MamDiagnostics.Reason.SCS_STORE_UNRESOLVED);
        h.result(1, 2); h.finishMessages(1, true, 2, 2);
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run(); h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.result(2, 2); h.finishMessages(2, true, 2, 2);
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void rejectedSavedCursorSurvivesRestartWithoutReusingItOrLosingProof() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room)); h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.service.mamCallbacks.get(2).accept(itemNotFound()); h.drain();
        final var progress = h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM);
        assertEquals("archive-1", progress.after());
        assertEquals(1, progress.pages());
        assertTrue(progress.rejectedAfter());
        assertEquals("floor:opaque:z", h.cursor(3, "after"));

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        assertEquals("floor:opaque:z", restarted.cursor(0, "after"));
        restarted.result(0, 1);
        restarted.result(0, 2);
        restarted.finishMessages(0, false, 1, 2);
        assertEquals(1, restarted.service.writes);
        assertEquals("archive-2", restarted.cursor(1, "after"));
        assertFalse(restarted.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).rejectedAfter());
        restarted.finish(1, true, null, null);
        assertNull(restarted.f.room.getMucRecoveryAnchor());
    }

    @Test public void replayCannotCommitTheKnownRejectedUidAsItsNextCursor() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.service.mamCallbacks.get(1).accept(itemNotFound());
        h.drain();
        assertEquals("floor:opaque:z", h.cursor(2, "after"));
        h.result(2, 1);
        h.finishMessages(2, false, 1, 1);
        assertEquals(3, h.service.mamRequests.size());
        final var previous = h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM);
        assertEquals("archive-1", previous.after());
        assertTrue(previous.rejectedAfter());
        assertEquals(1, h.service.writes);
    }

    @Test public void losingOwnershipDuringRejectionWriteKeepsThePreviousCheckpoint() throws Exception {
        final var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.service.holdRecoveryWrites = true;
        h.service.mamCallbacks.get(1).accept(itemNotFound()); h.drain();
        assertEquals(1, h.service.heldRecoveryWrites.size());
        h.service.getMessageArchiveService().cancelQueriesForReconnect(h.f.account);
        h.service.heldRecoveryWrites.get(0).run(); h.drain();
        final var saved = restore(h.service.saved, h.f.account);
        assertEquals("archive-1", saved.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        assertFalse(saved.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).rejectedAfter());
        assertEquals(2, h.service.mamRequests.size());
    }

    @Test public void clearOrDisconnectAfterFinFencesPendingCheckpoint() throws Exception {
        for (boolean clear : List.of(false, true)) {
            var h = new MamTestHarness(); h.join(); h.service.holdRecoveryWrites = true;
            h.result(0, 1); h.finishMessages(0, true, 1, 1);
            if (clear) {
                h.f.room.setLastClearHistory(h.floorTime + 2000, "new-policy");
                h.service.databaseBackend.updateConversation(h.f.room);
            } else {
                h.service.getMessageArchiveService().cancelQueriesForReconnect(h.f.account);
            }
            h.service.heldRecoveryWrites.remove(0).run(); h.drain();
            assertNotNull(h.f.room.getMucRecoveryAnchor());
            assertEquals(1, h.service.mamRequests.size());
        }
    }

    @Test public void recoveryWriteDoesNotCommitOrForgetOtherUnpersistedAttributes() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.f.room.setAttribute("test_pending_attribute", "pending");
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        assertNull(restore(h.service.saved, h.f.account).getAttribute("test_pending_attribute"));
        assertEquals("pending", h.f.room.getAttribute("test_pending_attribute"));
        assertTrue(h.f.room.persistAttributes(h.service::writeMucRecoveryAnchorRow));
        assertEquals("pending", restore(h.service.saved, h.f.account).getAttribute("test_pending_attribute"));
    }

    @Test public void previewIsNewestFirstAndNeverAppliesCorrections() throws Exception {
        var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(System.currentTimeMillis() - 2 * 86_400_000L, "old", MamTestHarness.MAM));
        h.join();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(0).getPagingOrder());
        assertEquals(0L, h.query(0).getEnd());
        h.result(0, 20);
        var correction = h.envelope(h.id(0), 21, h.floorTime + 21_000);
        var result = correction.findChild("result", MAM);
        var forwarded = (Forwarded) result.findChild("forwarded", "urn:xmpp:forward:0");
        ((Message) forwarded.findChild("message")).addExtension(new Replace("message-20"));
        h.parser.accept(correction);
        assertEquals(1, h.service.writes);
        assertEquals("synthetic 20", h.f.room.snapshotMessages().get(0).getBody());
        h.finishMessages(0, true, 20, 21);
        assertNotNull(h.f.room.getMucRecoveryAnchor());
        assertEquals("old", h.cursor(1, "after"));
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(1).getPagingOrder());
    }

    @Test public void previewAndChronologicalReplayRespectExistingSuppressionMarkers() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(System.currentTimeMillis() - 2 * 86_400_000L, "old", MamTestHarness.MAM));
        h.service.moderations.put("archive-20",
                new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, 0));
        h.service.retractions.add("archive-21");
        h.join();
        assertTrue(h.query(0).isRecoveryPreview());
        for (int page = 0; page < 2; page++) {
            h.result(page, 20);
            h.result(page, 21);
            assertEquals(0, h.service.writes);
            h.finishMessages(page, true, 20, 21);
            if (page == 0) assertNotNull(h.f.room.getMucRecoveryAnchor());
        }
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void futureLocalAnchorKeepsItsServerCursorWithinTheTrustedWindow() throws Exception {
        var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(System.currentTimeMillis() + 120_000, "opaque-future", MamTestHarness.MAM));
        h.join();
        assertEquals("opaque-future", h.cursor(0, "after"));
        assertTrue(h.query(0).getStart() >= MessageArchiveService.mucAutomaticCutoff(h.floorTime + 60_000));
        assertEquals(0L, h.query(0).getEnd());
        h.result(0, 1); h.finishMessages(0, true, 1, 1);
        assertNull(h.f.room.getMucRecoveryAnchor());
    }

    @Test public void unstableOrForeignResultsCannotProvideAnArchiveProof() throws Exception {
        for (boolean foreign : List.of(false, true)) {
            var h = new MamTestHarness(); h.join();
            var envelope = h.envelope(h.id(0), 1, h.floorTime + 1000);
            if (foreign) {
                var result = envelope.findChild("result", MAM);
                var forwarded = (Forwarded) result.findChild("forwarded", "urn:xmpp:forward:0");
                ((Message) forwarded.findChild("message")).setFrom(Jid.of("elsewhere@conference.example/peer"));
            }
            h.parser.accept(envelope);
            var fin = fin(true, "archive-1", "archive-1");
            if (!foreign) fin.findChild("fin", MAM).setAttribute("stable", "false");
            h.service.mamCallbacks.get(0).accept(fin); h.drain();
            assertNotNull(h.f.room.getMucRecoveryAnchor());
            assertEquals(foreign ? 0 : 1, h.service.writes);
            assertNull(restore(h.service.saved, h.f.account).getMucRecoveryState().progress(System.currentTimeMillis(), MAM));
        }
    }

    @Test public void repeatedCursorStopsAndRetainsLastProvenPrefix() throws Exception {
        var h = new MamTestHarness(); h.join();
        h.result(0, 1); h.finishMessages(0, false, 1, 1);
        h.result(1, 2); h.finishMessages(1, false, 2, 2);
        h.result(2, 1); h.finishMessages(2, false, 1, 1);
        assertEquals(3, h.service.mamRequests.size());
        assertEquals("archive-2", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
    }
}
