package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.correction.Replace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamDeferredArchiveRecoveryTest {
    private MamTestHarness room() throws Exception {
        final var h = new MamTestHarness();
        h.service.deferredScsAvailable = true;
        h.join();
        return h;
    }

    private static void seedLive(MamTestHarness h, int index) {
        h.parser.accept(h.live(index, h.floorTime + index * 1000L));
    }

    private static im.conversations.android.xmpp.model.stanza.Message conflict(
            MamTestHarness h, int page, int index, int original, String sid) {
        final var packet = h.envelope(h.id(page), index, h.floorTime + index * 1000L);
        final var forwarded = (Forwarded) packet.findChild("result", MamTestHarness.MAM)
                .findChild("forwarded", Namespace.FORWARD);
        final var inner = forwarded.getMessage();
        inner.setId("message-" + original);
        final var roomId = inner.findChild("stanza-id", Namespace.STANZA_IDS);
        if (sid == null) inner.removeChild(roomId);
        else roomId.setAttribute("id", sid);
        return packet;
    }

    @Test public void manualRepairWithoutMarkerUsesArchiveIdsAndRequiresRoomProof() throws Exception {
        final var h = new MamTestHarness();
        h.service.deferredScsAvailable = true;
        h.service.advertiseMamExtended = true;
        h.join();
        seedLive(h, 80);
        final Message peer = h.service.rows.get("archive-80");
        peer.markUnread();
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertNull(h.f.room.getMucRecoveryState());
        final var withheld = h.service.deferred.get("archive-25").message();
        final int writes = h.service.writes;

        final var results = new java.util.ArrayList<XmppConnectionService.HistoryActionResult>();
        assertTrue(h.service.retryMucHistoryRecoveryResult(h.f.room, results::add)
                == XmppConnectionService.HistoryActionResult.STARTED);
        h.drain();
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.SYNCING,
                h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(java.util.List.of("archive-25"), h.query(1).getRequestedArchiveIds());
        final var queryElement = h.service.mamRequests.get(1).findChild("query", MamTestHarness.MAM);
        final var form = eu.siacs.conversations.xmpp.forms.Data.parse(queryElement.findChild("x", "jabber:x:data"));
        assertEquals("archive-25", form.getValue("ids"));
        h.result(1, 26); // Unrelated result must never reach normal MAM insertion.
        h.parser.accept(conflict(h, 1, 25, 80, null));
        h.finishMessages(1, true, 25, 25);
        assertEquals(java.util.List.of(XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE), results);
        assertTrue(h.service.deferred.get("archive-25").unresolved());
        assertNull(h.f.room.findMessageWithUuid(withheld.getUuid()));
        assertEquals(2, h.service.mamRequests.size());

        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.parser.accept(conflict(h, 2, 25, 80, "archive-80"));
        h.finishMessages(2, true, 25, 25);
        assertFalse(h.service.deferred.get("archive-25").unresolved());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(writes, h.service.writes);
        assertFalse(peer.isRead());
        assertNull(h.f.room.findMessageWithUuid(withheld.getUuid()));
    }

    @Test public void exportedReportContainsOnlyAnonymizedIncompleteAndRepairEvents() throws Exception {
        org.junit.Assume.assumeTrue(eu.siacs.conversations.BuildConfig.DEBUG);
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.parser.accept(conflict(h, 1, 25, 80, "archive-80"));
        h.finishMessages(1, true, 25, 25);

        final var report = eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics.report();
        assertTrue(report.contains("history_incomplete range=false unresolved_identity=true"));
        assertTrue(report.contains("identity_repair requested=1 seen=1 resolved=1 accepted=true"));
        assertFalse(report.contains(h.f.room.getJid().toString()));
        assertFalse(report.contains(h.f.account.getJid().asBareJid().toString()));
        assertFalse(report.contains("archive-25"));
        assertFalse(report.contains("synthetic 25"));
    }

    @Test public void repairWithoutExtendedMamIsTimeBoundAndOldTransportCannotResolve() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertTrue(h.query(1).getRequestedArchiveIds().isEmpty());
        assertEquals(h.floorTime + 25000L, h.query(1).getStart());
        assertEquals(h.query(1).getStart(), h.query(1).getEnd());
        h.f.account.setXmppConnection(new eu.siacs.conversations.xmpp.XmppConnection(h.f.account, h.service));
        h.parser.accept(conflict(h, 1, 25, 80, "archive-80"));
        h.finishMessages(1, true, 25, 25);
        assertTrue(h.service.deferred.get("archive-25").unresolved());
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test public void repairCannotPublishProofAfterHistoryClearChanges() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        final var withheld = h.service.deferred.get("archive-25").message();
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.f.room.setLastClearHistory(h.floorTime + 25000L, "new-clear");
        h.parser.accept(conflict(h, 1, 25, 80, "archive-80"));
        h.finishMessages(1, true, 25, 25);
        assertTrue(h.service.deferred.get("archive-25").unresolved());
        assertNull(h.f.room.findMessageWithUuid(withheld.getUuid()));
        assertEquals(2, h.service.mamRequests.size());
    }

    @Test public void exactTimeRepairCanFindItsUidBeyondTheFirstPage() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var peer = h.service.rows.get("archive-80");
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        final var outcomes = new java.util.ArrayList<XmppConnectionService.HistoryActionResult>();
        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                h.service.retryMucHistoryRecoveryResult(h.f.room, outcomes::add));
        h.drain();

        final long time = h.query(1).getStart();
        h.parser.accept(h.envelope(h.id(1), 28, time));
        h.parser.accept(h.envelope(h.id(1), 29, time));
        h.finishMessages(1, false, 28, 29);

        assertEquals("archive-28", h.cursor(2, "before"));
        assertEquals(time, h.query(2).getStart());
        assertEquals(time, h.query(2).getEnd());
        assertTrue(outcomes.isEmpty());
        assertFalse(h.service.rows.containsKey("archive-28"));
        assertFalse(h.service.rows.containsKey("archive-29"));
        h.parser.accept(conflict(h, 2, 25, 80, "archive-80"));
        h.finishMessages(2, false, 25, 25);
        assertEquals(java.util.List.of(XmppConnectionService.HistoryActionResult.RECOVERY_COMPLETED), outcomes);
        assertFalse(h.service.deferred.get("archive-25").unresolved());
        assertSame(peer, h.f.room.findMessageWithUuid(peer.getUuid()));
        assertEquals(3, h.service.mamRequests.size());
    }

    @Test public void exactTimeRepairResumesFromLastStablePageAndRejectsBadProgress() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        final long time = h.query(1).getStart();

        for (int page = 1; page <= 3; page++) {
            final int row = 33 - page;
            h.parser.accept(h.envelope(h.id(page), row, time));
            h.finishMessages(page, false, row, row);
        }
        assertEquals(4, h.service.mamRequests.size());
        assertTrue(h.service.deferred.get("archive-25").unresolved());

        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertEquals("archive-30", h.cursor(4, "before"));
        h.parser.accept(h.envelope(h.id(4), 29, time));
        h.finish(4, false, "wrong-first", "archive-29");
        assertEquals(5, h.service.mamRequests.size());

        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertEquals("archive-30", h.cursor(5, "before"));
        h.parser.accept(h.envelope(h.id(5), 29, time + 1));
        h.finishMessages(5, false, 29, 29);
        assertEquals(6, h.service.mamRequests.size());
        assertTrue(h.service.deferred.get("archive-25").unresolved());
    }

    @Test public void identityRepairRefreshesAnEmptySelectionAfterDeletion() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE, h.service.getMucHistoryRecoveryState(h.f.room));

        h.service.deferred.remove("archive-25"); // DB deletion wins before the UI observes its new snapshot.
        final var outcomes = new java.util.ArrayList<XmppConnectionService.HistoryActionResult>();
        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                h.service.retryMucHistoryRecoveryResult(h.f.room, outcomes::add));
        h.drain();
        assertEquals(java.util.List.of(XmppConnectionService.HistoryActionResult.NO_ANCHOR), outcomes);
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE, h.service.getMucHistoryRecoveryState(h.f.room));
        assertEquals(1, h.service.mamRequests.size());
    }

    @Test public void expiryRefreshesStoredUnresolvedCountsInTheRunningService() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        assertEquals(1, h.f.room.getUnavailableDeferredMamArchiveCount());
        assertTrue(h.f.room.hasMucArchiveProof(MamTestHarness.MAM, 0));
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));

        final var field = XmppConnectionService.class.getDeclaredField("mDatabaseWriterExecutor");
        field.setAccessible(true);
        field.set(h.service, new eu.siacs.conversations.utils.SerialSingleThreadExecutor("mam-expiry-test") {
            @Override public void execute(Runnable work) { work.run(); }
        });
        h.service.archiveRetentionSeconds = 1;
        h.service.archiveRetentionDate = System.currentTimeMillis() - 1000;
        assertEquals(XmppConnectionService.MucArchiveCoverage.UNCOVERED, h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(1, h.f.room.getUnavailableDeferredMamArchiveCount());

        h.service.expireOldMessages(false);
        assertNull(h.service.deferred.get("archive-25"));
        assertEquals(0, h.f.room.getUnavailableDeferredMamArchiveCount());
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.NONE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        // Expiring the last unresolved row updates identity stats. The FIN was recorded under
        // retention=0 and does not create a proof for the new retention scope.
        assertTrue(h.f.room.hasMucArchiveProof(MamTestHarness.MAM, 0));
        assertFalse(h.f.room.hasMucArchiveProof(MamTestHarness.MAM, 1));
        assertEquals(XmppConnectionService.MucArchiveCoverage.UNCOVERED, h.service.getMucArchiveCoverage(h.f.room));
    }

    @Test public void bootstrapManualAndGapUseTheSameHiddenIdentityPolicy() throws Exception {
        for (final var purpose : MessageArchiveService.MucHistoryPurpose.values()) {
            final var h = MamTestHarness.initialBootstrap();
            h.service.deferredScsAvailable = true;
            h.join();
            if (purpose == MessageArchiveService.MucHistoryPurpose.MANUAL_PAGE) {
                h.result(0, 40);
                h.finishMessages(0, false, 40, 40);
                final var saved = MamTestHarness.restore(h.service.saved, h.f.account);
                final var history = saved.readMucManualPage(saved.getMucManualPageState(), MamTestHarness.MAM, 0);
                assertNotNull(history);
                assertFalse(history.exhausted());
                assertEquals("archive-40", history.cursor());
                assertTrue(h.service.hasOlderMamHistory(h.f.room));

                final var query = h.service.getMessageArchiveService().queryHistoryPage(
                        h.f.room, h.service.rows.get("archive-40").getTimeSent(), true, null);
                assertNotNull(query);
                assertEquals(history.cursor(), h.cursor(1, "before"));
                assertEquals(history.start(), query.getStart());
                assertEquals(history.end(), query.getEnd());
            } else if (purpose == MessageArchiveService.MucHistoryPurpose.MISSING_RANGE_RECOVERY) {
                h.finish(0, true, null, null);
                assertTrue(h.f.room.persistMucRecoveryAnchor(
                        new MamReference(h.floorTime - 1000, "older-tail", MamTestHarness.MAM),
                        h.service::writeMucRecoveryAnchorRow));
                assertTrue(h.f.room.persistMucReconnectGap(h.f.room.getMucRecoveryState(),
                        new MamReference(h.floorTime, "recent-tail", MamTestHarness.MAM),
                        h.service::writeMucRecoveryAnchorRow));
                assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
                h.drain();
                assertEquals("recent-tail", h.cursor(1, "after"));
            }

            final int page = h.service.mamRequests.size() - 1;
            assertEquals(purpose, h.query(page).getMucHistoryPurpose());
            seedLive(h, 80);
            final var peer = h.service.rows.get("archive-80");
            final var renders = new java.util.concurrent.atomic.AtomicInteger();
            final var notifications = new NotificationService(h.service) {
                @Override public void pushPersistedIncoming(Message message, boolean freshLive) { renders.incrementAndGet(); }
                @Override public void push(Message message) { renders.incrementAndGet(); }
            };
            h.service.notificationOverride = notifications;
            try {
                peer.markUnread();
                h.parser.accept(conflict(h, page, 25, 80, null));
                h.finishMessages(page, true, 25, 25);
                if (purpose == MessageArchiveService.MucHistoryPurpose.MISSING_RANGE_RECOVERY) {
                    assertNull(h.f.room.getMucReconnectGap());
                    assertEquals("older-tail", h.cursor(page + 1, "after"));
                    h.finish(page + 1, true, null, null);
                }
            } finally {
                notifications.dispose();
                h.service.notificationOverride = null;
            }

            final var hidden = h.service.deferred.get("archive-25");
            assertNotNull(hidden);
            assertEquals(peer.getUuid(), hidden.peerUuid());
            assertTrue(hidden.unresolved());
            assertTrue(hidden.message().isRead());
            assertNull(h.f.room.findMessageWithUuid(hidden.message().getUuid()));
            assertFalse(peer.isRead());
            assertEquals(0, renders.get());
            assertNull(h.f.room.getMucReconnectGap());
            assertNull(h.f.room.getMucRecoveryState());
            assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                    h.service.getMucHistoryRecoveryState(h.f.room));
        }
    }

    @Test public void archiveFirstStillPreservesASeparateLiveSlotWithoutServerIdentity() throws Exception {
        final var h = room();
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        final var archived = h.service.rows.get("archive-25");
        assertNotNull(archived);

        h.service.smSlot = java.util.UUID.randomUUID().toString();
        final var live = h.live(80, h.floorTime + 40_000);
        live.removeChild(live.findChild("stanza-id", Namespace.STANZA_IDS));
        live.removeChild(live.findChild("delay", "urn:xmpp:delay"));
        h.parser.accept(live);
        h.parser.accept(live);
        final var received = h.f.room.findMessageWithUuid(h.service.smSlot);
        assertNotNull(received);
        assertNotEquals(archived.getUuid(), received.getUuid());
        assertEquals(2, h.service.writes);
        assertSame(archived, h.f.room.findMessageWithUuid(archived.getUuid()));
    }

    @Test public void manualReplayCannotResolveAfterClearChangesDuringTheWrite() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        final var withheld = h.service.deferred.get("archive-25");
        final var manualState = h.f.room.getMucManualPageState();
        assertTrue(withheld.unresolved());
        assertNotNull(h.service.getMessageArchiveService().queryHistoryPage(
                h.f.room, h.floorTime + 80_000, true, (count, conversation) -> {}));

        h.service.beforeDeferredArchiveResolveCommit = () -> {
            h.service.beforeDeferredArchiveResolveCommit = null;
            h.f.room.setLastClearHistory(h.floorTime + 80_001, "cleared");
            h.f.room.clearMessages();
        };
        h.parser.accept(conflict(h, 1, 25, 80, "archive-80"));
        assertNull(h.service.beforeDeferredArchiveResolveCommit);
        h.finishMessages(1, true, 25, 25);

        assertSame(withheld, h.service.deferred.get("archive-25"));
        assertNull(h.f.room.findMessageWithUuid(withheld.message().getUuid()));
        assertEquals(manualState.encoded(), h.f.room.getMucManualPageState().encoded());
    }

    @Test public void historicalReplayCannotResolveAfterItsPageClosesDuringTheWrite() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        h.finishMessages(0, true, 25, 25);
        final var withheld = h.service.deferred.get("archive-25");
        h.f.room.setMucRecoveryAnchor(new MamReference(h.floorTime, "floor:opaque:z", MamTestHarness.MAM));
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        final var marker = h.f.room.getMucRecoveryState();
        assertTrue(h.query(1).isHistoricalMucRecovery());

        h.service.beforeDeferredArchiveResolveCommit = () -> {
            h.service.beforeDeferredArchiveResolveCommit = null;
            h.service.getMessageArchiveService().kill(h.f.room);
        };
        h.parser.accept(conflict(h, 1, 25, 80, "archive-80"));
        assertNull(h.service.beforeDeferredArchiveResolveCommit);
        h.finishMessages(1, true, 25, 25);

        assertSame(withheld, h.service.deferred.get("archive-25"));
        assertEquals(marker.encoded(), h.f.room.getMucRecoveryState().encoded());
        assertNull(h.f.room.findMessageWithUuid(withheld.message().getUuid()));
    }

    @Test public void hiddenInsertCannotCommitAfterTheRecoveryMarkerChanges() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var replacement = new MamReference(h.floorTime, "replacement", MamTestHarness.MAM);
        h.service.beforeGuardedInsertCommit = () -> {
            h.service.beforeGuardedInsertCommit = null;
            h.f.room.setMucRecoveryAnchor(replacement);
        };

        h.parser.accept(conflict(h, 0, 25, 80, null));
        assertNull(h.service.beforeGuardedInsertCommit);
        h.finishMessages(0, true, 25, 25);

        assertTrue(h.service.deferred.isEmpty());
        assertFalse(h.service.rows.containsKey("archive-25"));
        assertEquals(replacement.getReference(), h.f.room.getMucRecoveryAnchor().getReference());
    }

    @Test public void checkpointsAFullPageWithTwoWithheldResultsThenContinues() throws Exception {
        final var h = room();
        seedLive(h, 80);
        seedLive(h, 81);
        final Message first = h.service.rows.get("archive-80");
        final boolean firstRead = first.isRead();
        for (int i = 1; i <= 50; i++) {
            if (i == 25 || i == 33) h.parser.accept(conflict(h, 0, i, i == 25 ? 80 : 81, null));
            else h.result(0, i);
        }
        h.finishMessages(0, false, 1, 50);
        assertEquals(2, h.service.deferred.size());
        assertEquals("archive-50", h.cursor(1, "after"));
        assertEquals(firstRead, first.isRead());
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-25"));
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-33"));
        for (var held : h.service.deferred.values()) {
            assertTrue(held.unresolved());
            assertTrue(held.message().isRead());
            assertNull(held.message().getRoomStanzaId());
            assertNull(h.f.room.findMessageWithUuid(held.message().getUuid()));
        }
        h.result(1, 51);
        h.finishMessages(1, true, 51, 51);
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("stored_unresolved=2"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test public void repeatsTheCommittedUidAfterRestartWithoutAnotherInsert() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var stored = h.service.deferred.get("archive-25");
        assertNotNull(stored);
        assertNotNull(h.f.room.getMucRecoveryState()); // No fin was received before restart.
        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.service.deferred.putAll(h.service.deferred);
        restarted.join();
        restarted.parser.accept(conflict(restarted, 0, 25, 80, null));
        restarted.finishMessages(0, true, 25, 25);
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(stored.message().getUuid(), restarted.service.deferred.get("archive-25").message().getUuid());
        assertEquals(0, restarted.service.writes);
    }

    @Test public void equalUidResolvesOnlyWithARoomIssuedSid() throws Exception {
        for (boolean verifiedSid : new boolean[]{true, false}) {
            final var h = room();
            seedLive(h, 80);
            final var peer = h.service.rows.get("archive-80");
            peer.setRoomStanzaId(null);
            peer.setServerMsgId(null);
            h.parser.accept(conflict(h, 0, 25, 80, null));
            final var withheld = h.service.deferred.get("archive-25");
            assertNotNull(withheld);

            if (verifiedSid) peer.setRoomStanzaId("archive-25");
            else peer.setServerMsgId("archive-25"); // Mixed legacy field, no room issuer proof.

            final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
            restarted.service.deferred.putAll(h.service.deferred);
            restarted.join();
            restarted.parser.accept(conflict(restarted, 0, 25, 80, null));
            restarted.finishMessages(0, true, 25, 25);

            final var replayed = restarted.service.deferred.get("archive-25");
            assertEquals(!verifiedSid, replayed.unresolved());
            assertEquals(withheld.message().getUuid(), replayed.message().getUuid());
            assertNull(replayed.message().getRoomStanzaId());
            assertEquals(0, restarted.service.writes);
            assertNull(restarted.f.room.getMucRecoveryState());
        }
    }

    @Test public void archiveRoomSidDoesNotPublishASecondVisibleRowForAWeakPeer() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final Message peer = h.service.rows.get("archive-80");
        peer.setRoomStanzaId(null);
        peer.setServerMsgId(null);

        h.parser.accept(conflict(h, 0, 25, 80, "room-sid-25"));
        h.finishMessages(0, true, 25, 25);

        final var withheld = h.service.deferred.get("archive-25");
        assertNotNull(withheld);
        assertTrue(withheld.unresolved());
        assertTrue(withheld.message().isRead());
        assertNull(withheld.message().getRoomStanzaId());
        assertNull(h.f.room.findMessageWithUuid(withheld.message().getUuid()));
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));

        // A later authoritative replay can retire the hidden archive copy when the live row
        // acquires the same room-issued SID. Until then, neither identity is guessed.
        peer.setRoomStanzaId("room-sid-25");
        final var repaired = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        repaired.service.deferred.putAll(h.service.deferred);
        repaired.join();
        repaired.parser.accept(conflict(repaired, 0, 25, 80, "room-sid-25"));
        repaired.finishMessages(0, true, 25, 25);

        final var resolved = repaired.service.deferred.get("archive-25");
        assertNotNull(resolved);
        assertFalse(resolved.unresolved());
        assertEquals(withheld.message().getUuid(), resolved.message().getUuid());
        assertNull(repaired.f.room.findMessageWithUuid(resolved.message().getUuid()));
        assertEquals(0, repaired.service.writes);
    }

    @Test public void storeOrPrivacyFailureCannotMoveTheCursor() throws Exception {
        for (boolean revoke : new boolean[]{false, true}) {
            final var h = room();
            seedLive(h, 80);
            h.result(0, 1);
            h.finishMessages(0, false, 1, 1);
            if (revoke) h.service.deferredPrivacyAllowed = false;
            else h.service.failureAt = h.service.calls + 1;
            h.parser.accept(conflict(h, 1, 25, 80, null));
            h.finishMessages(1, true, 25, 25);
            assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MamTestHarness.MAM).after());
            assertTrue(h.service.deferred.isEmpty());
        }
    }

    @Test public void laterSidResolvesOnlyTheVerifiedOriginalAndNeverOverwritesItsRevision() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final Message original = h.service.rows.get("archive-80");
        original.setBody("current revision");
        original.putEdited("edit-id", "current-revision");
        original.markUnread();
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var freshPage = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        freshPage.service.deferred.putAll(h.service.deferred);
        freshPage.join();
        freshPage.parser.accept(conflict(freshPage, 0, 25, 80, "archive-80"));
        assertFalse(freshPage.service.deferred.get("archive-25").unresolved());
        assertEquals("current revision", original.getBody());
        assertTrue(original.containsArchiveCorrection("current-revision"));
        assertFalse(original.isRead());
        assertEquals(0, freshPage.service.writes);
    }

    @Test public void replayOfWithheldHistoryCannotRenderAnUnreadNotification() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var original = h.service.rows.get("archive-80");
        final boolean wasRead = original.isRead();
        final var renders = new java.util.concurrent.atomic.AtomicInteger();
        final var notifications = new NotificationService(h.service) {
            @Override void updateErrorNotification() {}
            @Override void executeMessagePublication(Runnable work) { work.run(); }
            @Override void scheduleRetiredNotificationCancellation(long generation) {}
            @Override long notificationCryptoEpoch() { return 1; }
            @Override boolean notificationAccessAllowed() { return true; }
            @Override void renderMessageNotifications(boolean alert, java.util.List<String> rooms, boolean summary) {
                renders.incrementAndGet();
            }
        };
        try {
            h.service.notificationOverride = notifications;
            h.parser.accept(conflict(h, 0, 25, 80, null));
            h.finishMessages(0, false, 25, 25);
            h.parser.accept(conflict(h, 1, 25, 80, null));
            assertEquals(1, h.service.deferred.size());
            assertEquals(0, renders.get());
            assertEquals(wasRead, original.isRead());
        } finally {
            notifications.dispose();
        }
    }

    @Test public void unverifiedControlAndRetiredPeerCannotPublishTheHeldRow() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var original = h.service.rows.get("archive-80");
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var edit = conflict(h, 0, 26, 81, null);
        ((Forwarded) edit.findChild("result", MamTestHarness.MAM).findChild("forwarded", Namespace.FORWARD))
                .getMessage().addExtension(new Replace("message-80"));
        h.parser.accept(edit);
        assertFalse(original.edited());
        assertEquals(1, h.service.deferred.size());
        assertTrue(h.service.deferred.get("archive-25").unresolved());
        original.markModerated(null, null, h.floorTime);
        assertNull(h.f.room.findMessageWithUuid(h.service.deferred.get("archive-25").message().getUuid()));
        h.finishMessages(0, true, 25, 26);
        assertNotNull(h.f.room.getMucRecoveryState());
    }
}
