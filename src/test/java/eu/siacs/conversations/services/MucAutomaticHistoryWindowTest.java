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
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("RESULT_OUTSIDE_AUTOMATIC_WINDOW"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void reconnectGapCommitsBeforeOlderCheckpointResumesInItsBoundedWindow() throws Exception {
        final var h = expiredAnchor();
        saveLegacyCheckpoint(h);
        final var older = h.f.room.getMucRecoveryState();
        assertTrue(h.f.room.persistMucReconnectGap(older, new MamReference(h.floorTime, "recent-tail", MAM),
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
                new MamReference(h.floorTime - TimeUnit.DAYS.toMillis(8), "expired-gap", MAM),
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
    public void archiveServiceClockKeepsFreshResultsWithEitherEightDayOffset() throws Exception {
        for (long offset : new long[]{-TimeUnit.DAYS.toMillis(8), TimeUnit.DAYS.toMillis(8)}) {
            final var h = expiredAnchor();
            h.service.archiveTimeOffset = offset;
            final long serverNow = System.currentTimeMillis() + offset;
            h.service.archiveWallTime = () -> serverNow - offset;
            h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
            h.service.archiveRetentionDate = serverNow - offset - TimeUnit.DAYS.toMillis(7);
            h.f.room.setMucRecoveryAnchor(new MamReference(serverNow - TimeUnit.DAYS.toMillis(12), "old", MAM));
            h.join();
            assertEquals(serverNow - eu.siacs.conversations.Config.MAM_MAX_CATCHUP, h.query(0).getStart());

            h.parser.accept(h.envelope(h.id(0), 30, serverNow - 1000));
            h.finishMessages(0, false, 30, 30);
            assertEquals(serverNow - eu.siacs.conversations.Config.MAM_MAX_CATCHUP, h.query(1).getStart());
            h.finish(1, true, null, null);
            assertEquals(serverNow - 1000, h.service.rows.get("archive-30").getTimeSent());
            assertNull(h.f.room.getMucRecoveryState());
            final var deferred = h.f.room.getMucDeferredHistory().get(0);
            assertEquals(serverNow - TimeUnit.DAYS.toMillis(7), deferred.start());
            assertEquals(serverNow - eu.siacs.conversations.Config.MAM_MAX_CATCHUP, deferred.end());
        }
    }

    @Test
    public void wallClockJumpDoesNotChangeTheRetentionOfAnOwnedPage() throws Exception {
        final var h = expiredAnchor();
        final long serverNow = System.currentTimeMillis();
        h.service.archiveWallTime = () -> serverNow;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(2);
        h.service.archiveRetentionDate = serverNow - TimeUnit.DAYS.toMillis(2);
        h.join();
        assertEquals(serverNow - TimeUnit.DAYS.toMillis(2), h.query(0).getStart());
        h.service.archiveRetentionDate += TimeUnit.DAYS.toMillis(16);
        h.parser.accept(h.envelope(h.id(0), 30, serverNow - 1000));
        h.finishMessages(0, true, 30, 30);
        assertTrue(h.service.rows.containsKey("archive-30"));
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void aChangedRetentionSettingCannotConfirmAnInFlightWindow() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(30);
        h.join();
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(2);
        h.result(0, 30);
        h.finish(0, true, null, null);
        assertTrue(h.service.rows.isEmpty());
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(h.f.room.getMucDeferredHistory().isEmpty());
    }

    @Test
    public void accountUtcFallbackRecoversRetainedHistoryWithoutSkippingDeferredPrefix() throws Exception {
        final var h = expiredAnchor();
        final long deviceNow = System.currentTimeMillis();
        final long serverNow = deviceNow + TimeUnit.DAYS.toMillis(8);
        h.service.archiveWallTime = () -> deviceNow;
        h.service.archiveTimeError = true;
        h.service.accountTimeOffset = TimeUnit.DAYS.toMillis(8);
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);

        h.join();
        assertEquals(java.util.List.of(h.f.room.getJid().getDomain(), h.f.account.getDomain()),
                h.service.archiveTimeRequests);
        final long floor = serverNow - eu.siacs.conversations.Config.MAM_MAX_CATCHUP;
        assertEquals(floor, h.query(0).getStart());
        assertEquals(serverNow - TimeUnit.DAYS.toMillis(7), h.query(0).getMucRetentionFloor());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("source=ACCOUNT_TIME"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }

        h.parser.accept(h.envelope(h.id(0), 30, serverNow - 1000));
        h.finishMessages(0, false, 30, 30);
        assertEquals("archive-30", h.cursor(1, "after"));
        assertEquals(floor, h.query(1).getStart());
        assertNotNull(h.f.room.getMucRecoveryState());
        h.finish(1, true, null, null);
        assertTrue(h.service.rows.containsKey("archive-30"));
        assertNull(h.f.room.getMucRecoveryState());
        final var deferred = h.f.room.getMucDeferredHistory().get(0);
        assertEquals(serverNow - TimeUnit.DAYS.toMillis(7), deferred.start());
        assertEquals(floor, deferred.end());
    }

    @Test
    public void accountUtcFallbackDoesNotAdmitExpiredResults() throws Exception {
        final var h = expiredAnchor();
        final long now = System.currentTimeMillis();
        h.service.archiveWallTime = () -> now;
        h.service.archiveTimeError = true;
        h.service.accountTimeOffset = 0L;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(2);
        h.join();
        final long floor = h.query(0).getMucRetentionFloor();
        assertEquals(now - TimeUnit.DAYS.toMillis(2), floor);
        h.parser.accept(h.envelope(h.id(0), 30, floor - 1));
        h.finishMessages(0, true, 30, 30);
        assertTrue(h.service.rows.isEmpty());
        assertNotNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void accountUtcFallbackAllowsManualPagingButNotAnUnverifiedClearBoundary() throws Exception {
        final var h = expiredAnchor();
        final long now = System.currentTimeMillis();
        h.service.archiveWallTime = () -> now;
        h.service.archiveTimeError = true;
        h.service.accountTimeOffset = 0L;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        h.join();
        h.finish(0, true, null, null);

        final var archive = h.service.getMessageArchiveService();
        final var manual = archive.queryHistoryPage(h.f.room, now - 1000, false, null);
        assertNotNull(manual);
        h.drain();
        assertEquals(2, h.service.mamRequests.size());
        assertEquals(now - TimeUnit.DAYS.toMillis(7), manual.getStart());
        assertEquals(2, h.service.archiveTimeRequests.size());
        assertEquals(now - TimeUnit.DAYS.toMillis(7),
                archive.mucExpiryFloor(h.f.room, now - TimeUnit.DAYS.toMillis(6)));

        final var boundary = new java.util.concurrent.atomic.AtomicLong(-1);
        archive.requestMucClearBoundary(h.f.room, boundary::set);
        assertEquals(0, boundary.get());
        assertEquals(h.f.room.getJid().getDomain(), h.service.archiveTimeRequests.get(2));
        assertEquals(3, h.service.archiveTimeRequests.size());
    }

    @Test
    public void accountUtcFallbackRejectsAnUnverifiedSender() throws Exception {
        final var h = expiredAnchor();
        final var before = h.f.room.getMucRecoveryState().encoded();
        h.service.archiveTimeError = true;
        h.service.accountTimeOffset = 0L;
        h.service.accountTimeSender = eu.siacs.conversations.xmpp.Jid.of("other.example");
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        h.join();
        assertTrue(h.service.mamRequests.isEmpty());
        assertEquals(before, h.f.room.getMucRecoveryState().encoded());
    }

    @Test
    public void directArchiveUtcRemainsPreferred() throws Exception {
        final var h = expiredAnchor();
        final long now = System.currentTimeMillis();
        h.service.archiveWallTime = () -> now;
        h.service.accountTimeOffset = TimeUnit.DAYS.toMillis(8);
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        h.join();
        assertEquals(java.util.List.of(h.f.room.getJid().getDomain()), h.service.archiveTimeRequests);
        assertEquals(now - TimeUnit.DAYS.toMillis(7), h.query(0).getMucRetentionFloor());
    }

    @Test
    public void noUtcWithRetentionLeavesEvenACursorOwnedRangeUnmodified() throws Exception {
        final var h = new MamTestHarness();
        final var previous = h.f.room.getMucRecoveryState();
        h.service.archiveTimeOffset = null;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        h.join();

        assertTrue(h.service.mamRequests.isEmpty());
        assertEquals(previous.encoded(), h.f.room.getMucRecoveryState().encoded());
        assertTrue(h.f.room.getMucDeferredHistory().isEmpty());
        final var manual = h.service.getMessageArchiveService().queryHistoryPage(h.f.room, 0, false, null);
        assertNotNull(manual);
        h.drain();
        assertTrue(h.service.mamRequests.isEmpty());
    }

    @Test
    public void retentionWaitAfterClockTimeoutSchedulesAutomaticRetry() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        h.join();
        // Both archive and account clocks timed out: retention can't be computed, so a delayed
        // automatic retry is scheduled instead of leaving the room INCOMPLETE forever.
        assertFalse("a delayed clock retry must be scheduled", h.service.mamRecoveryTasks.isEmpty());
    }

    @Test
    public void durableUnresolvedClearFencesAutomaticAndManualArchiveRequests() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setUnresolvedMucClear("clear-before-restart");
        final var reopened = new MamTestHarness(h.f.room.getContentValues(), h.f.account, h.service.rows);
        assertTrue(reopened.f.room.hasUnresolvedMucClear());
        reopened.join();
        assertEquals(XmppConnectionService.HistoryActionResult.LOCAL_HISTORY_ONLY,
                reopened.service.mucHistoryAvailability(reopened.f.room));
        assertTrue(reopened.service.mamRequests.isEmpty());
    }

    @Test
    public void emptyClearNeedsAFreshSampleFromTheArchiveService() throws Exception {
        final var h = expiredAnchor();
        final long serverNow = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8);
        h.service.archiveWallTime = () -> serverNow;
        h.join();
        final var archive = h.service.getMessageArchiveService();
        final var boundary = new java.util.concurrent.atomic.AtomicLong(-1);
        h.service.archiveTimeOffset = null;
        archive.requestMucClearBoundary(h.f.room, boundary::set);
        assertEquals(0, boundary.get());

        h.service.archiveTimeOffset = 1000L;
        archive.requestMucClearBoundary(h.f.room, boundary::set);
        assertEquals(serverNow + 1001, boundary.get());
    }

    @Test
    public void localExpiryRequiresServerEvidenceAndClampsLegacyTimestamps() throws Exception {
        final var h = expiredAnchor();
        final long serverNow = System.currentTimeMillis();
        final long expiry = serverNow - TimeUnit.DAYS.toMillis(7);
        h.service.archiveWallTime = () -> serverNow;
        h.service.archiveRetentionSeconds = TimeUnit.DAYS.toSeconds(7);
        final var archive = h.service.getMessageArchiveService();
        assertTrue(archive.mucExpiryFloor(h.f.room, expiry) < 0);
        h.join();

        assertEquals(expiry, archive.mucExpiryFloor(h.f.room, expiry + TimeUnit.DAYS.toMillis(8)));
        assertEquals(expiry - TimeUnit.DAYS.toMillis(8),
                archive.mucExpiryFloor(h.f.room, expiry - TimeUnit.DAYS.toMillis(8)));
    }

    @Test
    public void emptyStableFinClosesAnchoredRangeWithoutArchiveClock() throws Exception {
        for (boolean timeout : new boolean[]{true, false}) {
            final var h = expiredAnchor();
            if (timeout) h.service.archiveTimeOffset = null;
            else h.service.archiveTimeSender = eu.siacs.conversations.xmpp.Jid.of("other.example");
            h.join();
            assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
            assertEquals(0, h.query(0).getStart());
            assertEquals("deep-anchor", h.cursor(0, "after"));
            h.finish(0, true, null, null);
            assertNull(h.f.room.getMucRecoveryState());
            assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                    h.service.getMucHistoryRecoveryState(h.f.room));
            assertEquals(1, h.service.mamRequests.size());
        }
    }

    @Test
    public void untrustedWindowCanSaveOneRecentPageWithoutClaimingCoverage() throws Exception {
        final var h = expiredAnchor();
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime));
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(0).getPagingOrder());
        h.parser.accept(h.envelope(h.id(0), 30, h.floorTime - TimeUnit.DAYS.toMillis(8)));
        h.finishMessages(0, true, 30, 30);
        assertTrue(h.service.rows.containsKey("archive-30"));
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(h.f.room.getMucDeferredHistory().isEmpty());
        assertEquals(1, h.service.mamRequests.size());
    }

    @Test
    public void archiveTimeFallbackDiagnosticUsesOnlyAnAnonymousReason() throws Exception {
        org.junit.Assume.assumeTrue(eu.siacs.conversations.BuildConfig.DEBUG);
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        h.finish(0, true, null, null);
        final String report = eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics.report();
        assertTrue(report.contains("event=ARCHIVE_CLOCK source=TIMEOUT fallback=CURSOR_ONLY"));
        assertFalse(report.contains(h.f.room.getJid().toString()));
        assertFalse(report.contains("deep-anchor"));
    }

    @Test
    public void cursorOnlyPassAutoResumesAfterBudgetAndCompletesFromDurableCursor() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        for (int page = 0; page < 3; page++) {
            assertEquals(page == 0 ? "deep-anchor" : "archive-" + page, h.cursor(page, "after"));
            h.result(page, page + 1);
            h.finishMessages(page, false, page + 1, page + 1);
        }
        // Three pages exhaust the pass budget. Confirmed progress resumes automatically from the
        // durable cursor instead of going idle until a reconnect or manual retry.
        assertEquals(4, h.service.mamRequests.size());
        assertEquals("archive-3", h.cursor(3, "after"));
        assertEquals(3, h.service.rows.size());
        assertTrue(h.f.room.getMucDeferredHistory().isEmpty());
        assertNull(h.f.room.getMucRecoveryState().progress(0, MAM));
        final var progress = h.f.room.getMucRecoveryState().progress(0, MAM, true);
        assertEquals("archive-3", progress.after());
        assertTrue(progress.continuousFromAnchor());

        h.result(3, 4);
        h.finishMessages(3, true, 4, 4);
        assertEquals(4, h.service.mamRequests.size());
        assertTrue(h.service.rows.containsKey("archive-4"));
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test
    public void repeatedCursorCycleAcrossAutomaticResumeStops() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        final int[] cycle = {1, 2, 3, 4};
        // A server that replays the same four cursors must be detected as a boundary, not
        // auto-resumed forever. Feed only while the recovery still has an unanswered request; the
        // cap bounds the loop so a regression cannot hang the test.
        for (int page = 0; page < 12 && page < h.service.mamRequests.size(); page++) {
            final int n = cycle[page % cycle.length];
            h.result(page, n);
            h.finishMessages(page, false, n, n);
        }
        // The repeated cursor was rejected as a boundary: the recovery stopped well before the cap
        // and scheduled no further automatic resume.
        assertTrue("recovery must stop on a repeated cursor, saw " + h.service.mamRequests.size()
                + " requests", h.service.mamRequests.size() <= 8);
    }

    @Test
    public void cursorOnlyBudgetIsPerPassAcrossProcessRestart() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        for (int page = 0; page < 3; page++) {
            assertEquals(page == 0 ? "deep-anchor" : "archive-" + page, h.cursor(page, "after"));
            h.result(page, page + 1);
            h.finishMessages(page, false, page + 1, page + 1);
        }
        // The pass budget is exhausted and an automatic resume is in flight. Simulate a process
        // restart before its FIN: the durable cursor survives and a fresh pass gets a fresh budget.
        assertEquals(4, h.service.mamRequests.size());
        assertEquals("archive-3", h.f.room.getMucRecoveryState().progress(0, MAM, true).after());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals("archive-3", reopened.cursor(0, "after"));
        for (int page = 0; page < 3; page++) {
            assertEquals("archive-" + (page + 3), reopened.cursor(page, "after"));
            reopened.result(page, page + 4);
            reopened.finishMessages(page, false, page + 4, page + 4);
        }
        // Three full pages in the fresh pass, then the budget yields again (4th auto-resumed page).
        assertEquals(4, reopened.service.mamRequests.size());
        assertEquals("archive-6", reopened.f.room.getMucRecoveryState().progress(0, MAM, true).after());
    }

    @Test
    public void cursorOnlyLongArchiveAutoResumesAcrossMultiplePassBudgets() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        // Seven pages span three pass budgets (3 + 3 + 1). Each exhausted budget yields and
        // auto-resumes from the durable cursor without any reconnect or manual retry.
        final int total = 7;
        for (int page = 0; page < total; page++) {
            assertEquals(page == 0 ? "deep-anchor" : "archive-" + page, h.cursor(page, "after"));
            h.result(page, page + 1);
            h.finishMessages(page, page == total - 1, page + 1, page + 1);
        }
        assertEquals(total, h.service.mamRequests.size());
        assertEquals(total, h.service.rows.size());
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test
    public void trustedClockDoesNotPromoteCursorOnlyProgressToCoverage() throws Exception {
        final var h = expiredAnchor();
        saveLegacyCheckpoint(h);
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals("deep-anchor", h.cursor(0, "after"));
        h.result(0, 65);
        h.finishMessages(0, false, 65, 65);
        assertEquals("archive-65", h.f.room.getMucRecoveryState().progress(0, MAM, true).after());
        assertEquals("archive-64", h.f.room.getMucRecoveryState().progress(0, MAM).after());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.join();
        assertWindowOnWire(reopened, 0);
        assertEquals("archive-64", reopened.cursor(0, "after"));
    }

    @Test
    public void rejectedCursorWithoutUtcIsRememberedAndNextPassUsesOnlyNewestPreview() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        h.service.mamCallbacks.get(0).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertEquals(1, h.service.mamRequests.size());
        final var progress = h.f.room.getMucRecoveryState().progress(0, MAM, true);
        assertEquals("deep-anchor", progress.after());
        assertTrue(progress.rejectedAfter());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, reopened.query(0).getPagingOrder());
        assertNull(reopened.cursor(0, "after"));
        reopened.finish(0, true, null, null);
        assertNotNull(reopened.f.room.getMucRecoveryState());
    }

    @Test
    public void aClockAppearingDoesNotResurrectARejectedArchiveId() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals("floor:opaque:z", h.cursor(0, "after"));
        h.service.mamCallbacks.get(0).accept(MamTestHarness.itemNotFound());
        h.drain();

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.join();
        assertNull(reopened.cursor(0, "after"));
        assertWindowOnWire(reopened, 0);
        assertTrue(reopened.f.room.getMucRecoveryState().rejectedCursors(MAM).contains("floor:opaque:z"));
    }

    @Test
    public void roomArchiveChangeDoesNotTransmitThePreviousNamespacesAnchor() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime, "old-mam-id",
                MessageArchiveService.Version.MAM_1.namespace));
        h.join();

        assertNull(h.cursor(0, "after"));
        assertEquals("old-mam-id", h.f.room.getMucRecoveryAnchor().getReference());
        assertWindowOnWire(h, 0);
    }

    @Test
    public void clippedDeferredCursorAdvancesAndItsRejectionSurvivesProcessRestart() throws Exception {
        final var h = new MamTestHarness();
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime - TimeUnit.DAYS.toMillis(12)));
        h.join();
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        final var first = h.f.room.getMucDeferredHistory().get(0);
        final long retention = TimeUnit.DAYS.toSeconds(5) + 10;
        final long archiveNow = first.end() + TimeUnit.DAYS.toMillis(5);
        h.service.archiveRetentionSeconds = retention;

        loadGap(h, 1, first);
        h.parser.accept(h.envelope(h.id(1), 2, first.end() - 8_000));
        h.finishMessages(1, false, 2, 2);
        final var checkpoint = h.f.room.getMucDeferredHistory().get(0);
        assertEquals(first.start(), checkpoint.start());
        assertEquals(first.end() - 10_000, checkpoint.cursorFloor());
        loadGap(h, 2, checkpoint);

        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();
        assertNull(h.cursor(3, "after")); // The fallback is in flight when the process dies.
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveRetentionSeconds = retention;
        reopened.service.archiveWallTime = () -> archiveNow + 500;
        reopened.f.room.add(reopened.service.rows.get("archive-10"));
        reopened.join();
        reopened.finish(0, true, null, null);
        final var rejected = reopened.f.room.getMucDeferredHistory().get(0);
        assertTrue(rejected.rejected());
        assertEquals("archive-2", rejected.after());
        assertEquals(first.start(), rejected.start());

        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                reopened.service.loadDeferredMucHistory(reopened.f.room, rejected, (count, room) -> {}));
        reopened.drain();
        assertNull(reopened.cursor(1, "after"));
        reopened.parser.accept(reopened.envelope(reopened.id(1), 3, rejected.end() - 7_000));
        reopened.finishMessages(1, false, 3, 3);
        assertEquals("archive-3", reopened.f.room.getMucDeferredHistory().get(0).after());
        assertFalse(reopened.f.room.getMucDeferredHistory().get(0).rejected());
    }

    @Test
    public void unstableFinWithoutUtcDoesNotSaveCursor() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        h.result(0, 1);
        h.finishUnstable(0, "archive-1", "archive-1");
        assertNotNull(h.f.room.getMucRecoveryState());
        assertNull(h.f.room.getMucRecoveryState().progress(0, MAM, true));
        assertEquals(1, h.service.mamRequests.size());
    }

    @Test
    public void legacyCursorWithoutOriginalBoundaryCannotCompleteTheRange() throws Exception {
        final var h = expiredAnchor();
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime));
        assertTrue(h.f.room.persistMucRecoveryProgress(h.f.room.getMucRecoveryState(), 0, MAM,
                new MucRecoveryProgress("legacy-after", false, 1, 0, false, false, true, false),
                h.service::writeMucRecoveryAnchorRow));
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals("legacy-after", h.cursor(0, "after"));
        h.result(0, 9);
        h.finishMessages(0, true, 9, 9);
        final var checkpoint = h.f.room.getMucRecoveryState().progress(0, MAM, true);
        assertEquals("archive-9", checkpoint.after());
        assertFalse(checkpoint.continuousFromAnchor());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
    }

    @Test
    public void rejectedOriginalAnchorKeepsTheLegacyCursorWithoutPromotingIt() throws Exception {
        final var h = expiredAnchor();
        assertTrue(h.f.room.persistMucRecoveryProgress(h.f.room.getMucRecoveryState(), 0, MAM,
                new MucRecoveryProgress("legacy-after", false, 1, 0, false, false, true, false),
                h.service::writeMucRecoveryAnchorRow));
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals("deep-anchor", h.cursor(0, "after"));
        h.service.mamCallbacks.get(0).accept(MamTestHarness.itemNotFound());
        h.drain();
        final var progress = h.f.room.getMucRecoveryState().progress(0, MAM, true);
        assertEquals("legacy-after", progress.after());
        assertTrue(progress.rejectedAnchor());
        assertFalse(progress.continuousFromAnchor());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.archiveTimeOffset = null;
        reopened.join();
        assertEquals("legacy-after", reopened.cursor(0, "after"));
        reopened.finish(0, true, null, null);
        assertNotNull(reopened.f.room.getMucRecoveryState());
    }

    @Test
    public void unresolvedClassificationUsesLastVerifiedUtcAfterTtlAndFailedRefresh() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = -TimeUnit.DAYS.toMillis(8);
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime + h.service.archiveTimeOffset, "recent-archive-cursor", MAM));
        h.join();
        h.finish(0, true, null, null);
        final long floor = h.service.getMessageArchiveService().currentUnresolvedFloor(h.f.room);
        final long withheld = floor + TimeUnit.DAYS.toMillis(1);
        h.f.room.setUnavailableDeferredMamArchive(new eu.siacs.conversations.entities.Conversation.DeferredMamStats(1, withheld));
        assertTrue(h.service.hasCurrentUnresolvedMamArchive(h.f.room));

        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61));
        assertEquals(floor + TimeUnit.SECONDS.toMillis(61),
                h.service.getMessageArchiveService().currentUnresolvedFloor(h.f.room));
        assertTrue(h.service.hasCurrentUnresolvedMamArchive(h.f.room));
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime, "new-anchor", MAM));
        h.service.archiveTimeOffset = null;
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.finish(1, true, null, null);
        assertTrue(h.service.hasCurrentUnresolvedMamArchive(h.f.room));
    }

    @Test
    public void unresolvedWithoutAnyVerifiedUtcIsConservativelyCurrent() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = null;
        h.join();
        h.finish(0, true, null, null);
        h.f.room.setUnavailableDeferredMamArchive(new eu.siacs.conversations.entities.Conversation.DeferredMamStats(
                1, h.floorTime - TimeUnit.DAYS.toMillis(20)));
        assertEquals(0, h.service.getMessageArchiveService().currentUnresolvedFloor(h.f.room));
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
    }

    @Test
    public void aDeferredInternalGapCanBeLoadedAcrossReopenEvenWhenTheDeviceClockIsAhead() throws Exception {
        final var h = expiredAnchor();
        h.service.archiveTimeOffset = -TimeUnit.DAYS.toMillis(8);
        final long deviceNow = System.currentTimeMillis();
        h.service.archiveWallTime = () -> deviceNow;
        final long serverNow = deviceNow + h.service.archiveTimeOffset;
        final long cutoff = MessageArchiveService.mucAutomaticCutoff(serverNow);
        final var old = new eu.siacs.conversations.entities.Message(h.f.room, "already stored", 0);
        old.setTime(cutoff - TimeUnit.DAYS.toMillis(1));
        old.setServerMsgId("archive-1");
        old.setRoomStanzaId("archive-1");
        assertTrue(h.service.persistIncomingMessage(old));
        h.f.room.add(old);
        h.f.room.setMucRecoveryAnchor(new MamReference(old.getTimeSent(), "archive-1", MAM));
        h.join();
        assertNull(h.cursor(0, "after"));
        assertEquals(cutoff, h.query(0).getStart());
        h.parser.accept(h.envelope(h.id(0), 10, serverNow - 3000));
        h.finishMessages(0, true, 10, 10);
        assertTrue(h.service.rows.containsKey("archive-10"));
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucArchiveCoverage.WINDOW_COVERED_WITH_DEFERRED_HISTORY,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        final var gap = h.f.room.getMucDeferredHistory().get(0);
        assertEquals("archive-1", gap.after());
        h.f.room.setFirstMamReference("ordinary-backward-cursor", MAM);

        h.service.failureAt = h.service.calls + 1;
        loadGap(h, 1, gap);
        h.parser.accept(h.envelope(h.id(1), 2, cutoff - 2000));
        h.finishMessages(1, false, 2, 2);
        assertEquals(gap, h.f.room.getMucDeferredHistory().get(0));
        assertEquals("ordinary-backward-cursor", h.f.room.getFirstMamReference());
        assertFalse(h.service.rows.containsKey("archive-2"));

        loadGap(h, 2, gap);
        h.parser.accept(h.envelope(h.id(2), 2, cutoff - 2000));
        h.finishMessages(2, false, 2, 2);
        assertEquals(3, h.service.mamRequests.size());
        assertTrue(h.service.rows.get("archive-2").isRead());
        assertEquals("archive-2", h.f.room.getMucDeferredHistory().get(0).after());
        assertEquals("ordinary-backward-cursor", h.f.room.getFirstMamReference());

        h.service.getMessageArchiveService().queryHistoryPage(h.f.room, serverNow, true, (count, room) -> {});
        h.parser.accept(h.envelope(h.id(3), 9, serverNow - 10_000));
        h.finishMessages(3, false, 9, 9);
        assertEquals("archive-2", h.f.room.getMucDeferredHistory().get(0).after());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        assertEquals("archive-9", reopened.f.room.readMucManualPage(reopened.f.room.getMucManualPageState(), MAM, 0).cursor());
        reopened.service.archiveTimeOffset = h.service.archiveTimeOffset;
        reopened.service.archiveWallTime = h.service.archiveWallTime;
        reopened.f.room.add(reopened.service.rows.get("archive-10"));
        reopened.join();
        reopened.finish(0, true, null, null);
        final var savedGap = reopened.f.room.getMucDeferredHistory().get(0);
        assertEquals("archive-2", savedGap.after());
        loadGap(reopened, 1, savedGap);
        reopened.parser.accept(reopened.envelope(reopened.id(1), 3, cutoff - 1000));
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
    public void oldWithheldMessageDoesNotKeepAutomaticSyncIncomplete() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.finish(0, true, null, null);
        // A withheld message 20 days old is outside the automatic window. It stays available for
        // manual repair but the proven last 5 days report a successful automatic synchronization.
        h.f.room.setUnavailableDeferredMamArchive(new eu.siacs.conversations.entities.Conversation.DeferredMamStats(
                1, h.floorTime - TimeUnit.DAYS.toMillis(20)));
        assertTrue(h.f.room.hasUnavailableDeferredMamArchive());
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_HISTORICAL_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        // A withheld message inside the window still blocks the automatic indicator.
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
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime - TimeUnit.DAYS.toMillis(12), "deep-anchor", MAM));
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

    @Test public void cursorContinuityAfterClearUsesTheSameNonzeroWireFloor() throws Exception {
        final var h = new MamTestHarness();
        final long clear = h.floorTime - 1000;
        h.f.room.setLastClearHistory(clear, null);
        h.service.archiveTimeOffset = null;
        h.join();
        assertEquals(clear, h.query(0).getStart());
        assertEquals("floor:opaque:z", h.cursor(0, "after"));
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.service.archiveTimeOffset = null;
        restarted.join();
        assertEquals(clear, restarted.query(0).getStart());
        assertEquals("archive-1", restarted.cursor(0, "after"));
        restarted.finish(0, true, null, null);
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(clear, restarted.f.room.getLastClearHistory().getTimestamp());
    }
}
