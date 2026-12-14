package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Conversation.MucRecoveryProgress;
import eu.siacs.conversations.xmpp.mam.MamReference;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Without a trusted archive clock the automatic window has no time bound of its own. A saved
 * range-floor checkpoint written while the floor was zero used to make recovery walk the archive
 * from its first message. These tests pin the bounded behavior and the handling of saved state.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucUnboundedRangeFloorTest {
    private static final long FIVE_DAYS = TimeUnit.DAYS.toMillis(5);

    private static MamTestHarness anchored(String cursor, String namespace, long anchorTime) throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        h.f.room.setMucRecoveryAnchor(new MamReference(anchorTime, cursor, namespace));
        return h;
    }

    private static void saveRangeFloorCheckpoint(MamTestHarness h, Set<String> pending) {
        assertTrue(h.f.room.persistMucRecoveryProgress(h.f.room.getMucRecoveryState(), 0, MAM,
                new MucRecoveryProgress(pending.isEmpty() ? "archive-64" : null, !pending.isEmpty(), 4, 0,
                        false, false, true, false, true, pending),
                h.service::writeMucRecoveryAnchorRow));
    }

    @Test
    public void savedRangeFloorCheckpointWithoutTimeBoundIsNotResumed() throws Exception {
        final long anchor = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        final var h = anchored("legacy-anchor", null, anchor);
        saveRangeFloorCheckpoint(h, Set.of());
        h.join();

        // The cursor of the old scan points into the archive's past and is never sent.
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(0).getPagingOrder());
        assertNull(h.cursor(0, "after"));
        h.parser.accept(h.envelope(h.id(0), 30, anchor + 1000));
        h.finishMessages(0, true, 30, 30);
        assertTrue(h.service.rows.containsKey("archive-30"));
        assertEquals(1, h.service.mamRequests.size());
        // Nothing proves the range, so no coverage is claimed.
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(h.f.room.getMucDeferredHistory().isEmpty());
    }

    @Test
    public void aReplayFromTheRangeFloorIsBoundedByTheAnchor() throws Exception {
        final long anchor = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        final var h = anchored("legacy-anchor", null, anchor);
        h.join();
        assertEquals(MessageArchiveService.PagingOrder.REVERSE, h.query(0).getPagingOrder());
        archivedSubject(h, 0, 2, anchor + 1000);
        h.finishMessages(0, false, 2, 2);

        assertEquals(2, h.service.mamRequests.size());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(1).getPagingOrder());
        assertNull(h.cursor(1, "after"));
        assertEquals(anchor - FIVE_DAYS, h.query(1).getStart());
        assertEquals(Set.of("archive-2"), h.f.room.getMucRecoveryState().pendingPreview(MAM));
        assertNotNull(h.f.room.getMucRecoveryState().progress(anchor - FIVE_DAYS, MAM, true));

        archivedSubject(h, 1, 2, anchor + 1000);
        h.finishMessages(1, true, 2, 2);
        assertNull(h.f.room.getMucRecoveryState());
        // The prefix below the bound is deferred, not claimed as covered.
        assertEquals(1, h.f.room.getMucDeferredHistory().size());
        assertEquals(anchor - FIVE_DAYS, h.f.room.getMucDeferredHistory().get(0).end());
    }

    @Test
    public void anExplicitRepairWithoutAProvenCursorIsBoundedByTheAnchor() throws Exception {
        final long anchor = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        final var h = anchored("legacy-anchor", null, anchor);
        h.join();
        h.finish(0, true, null, null);
        assertNotNull(h.f.room.getMucRecoveryState());

        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                h.service.retryMucHistoryRecoveryResult(h.f.room));
        h.drain();
        assertEquals(2, h.service.mamRequests.size());
        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(1).getPagingOrder());
        assertNull(h.cursor(1, "after"));
        assertEquals(anchor - FIVE_DAYS, h.query(1).getStart());
    }

    @Test
    public void aProvenAnchorCursorStillOrdersTheMissedRangeAndOutranksTheSavedScan() throws Exception {
        final long anchor = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        final var h = anchored("deep-anchor", MAM, anchor);
        saveRangeFloorCheckpoint(h, Set.of());
        h.join();

        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertEquals("deep-anchor", h.cursor(0, "after"));
        assertEquals(0, h.query(0).getStart());
        h.finish(0, true, null, null);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void aSavedUnboundedReplayObligationIsBoundedAndSettlesWhenTheIdPredatesTheBound() throws Exception {
        final long anchor = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        final var h = anchored("legacy-anchor", null, anchor);
        saveRangeFloorCheckpoint(h, Set.of("archive-7"));
        assertEquals(Set.of("archive-7"), h.f.room.getMucRecoveryState().pendingPreview(MAM));
        h.join();

        assertEquals(MessageArchiveService.PagingOrder.NORMAL, h.query(0).getPagingOrder());
        assertNull(h.cursor(0, "after"));
        assertEquals(anchor - FIVE_DAYS, h.query(0).getStart());
        h.parser.accept(h.envelope(h.id(0), 30, anchor + 1000));
        h.finishMessages(0, true, 30, 30);
        // The id predates the bound: the recorded prefix covers it instead of an endless rescan.
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(1, h.f.room.getMucDeferredHistory().size());
    }

    @Test
    public void aBootstrapMarkerKeepsItsUnboundedSemantics() throws Exception {
        final var h = new MamTestHarness();
        h.service.archiveTimeOffset = null;
        h.f.room.setMucRecoveryAnchor(new MamReference(0));
        h.join();
        assertEquals(0, h.query(0).getStart());
    }

    private static void archivedSubject(MamTestHarness h, int page, int event, long time) {
        final var envelope = h.envelope(h.id(page), event, time);
        final var forwarded = (im.conversations.android.xmpp.model.forward.Forwarded)
                envelope.findChild("result", MAM).findChild("forwarded", eu.siacs.conversations.xml.Namespace.FORWARD);
        final var stanza = forwarded.getMessage();
        stanza.removeChild(stanza.findChild("body"));
        stanza.addChild("subject").setContent("historical subject");
        h.parser.accept(envelope);
    }

    @Test
    public void identityRejectionsAreNotReportedAsStorageFailures() {
        for (var reason : new MamDiagnostics.Reason[]{MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY,
                MamDiagnostics.Reason.MUC_ID_MULTIPLE_CLIENT_MATCHES, MamDiagnostics.Reason.EDIT_EVIDENCE_CONFLICT,
                MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT, MamDiagnostics.Reason.GAP_IDENTITY_CONFLICT}) {
            assertTrue(reason.name(), MessageArchiveService.isIdentityRejection(reason));
        }
        for (var reason : new MamDiagnostics.Reason[]{MamDiagnostics.Reason.SQL_WRITE_FAILED,
                MamDiagnostics.Reason.CHECKPOINT, MamDiagnostics.Reason.SQL_INSERT_REJECTED,
                MamDiagnostics.Reason.SCS_UNAVAILABLE, MamDiagnostics.Reason.OMEMO_PERSISTENCE}) {
            assertFalse(reason.name(), MessageArchiveService.isIdentityRejection(reason));
        }
        assertFalse(MessageArchiveService.isIdentityRejection(null));
    }

    @Test
    public void persistenceFailuresAreDistinctFromIdentityRejections() {
        for (var reason : new MamDiagnostics.Reason[]{MamDiagnostics.Reason.SQL_WRITE_FAILED,
                MamDiagnostics.Reason.SQL_INSERT_REJECTED, MamDiagnostics.Reason.SCS_UNAVAILABLE,
                MamDiagnostics.Reason.SCS_STORE_UNRESOLVED, MamDiagnostics.Reason.OMEMO_PERSISTENCE,
                MamDiagnostics.Reason.MODERATION_NOT_DURABLE, MamDiagnostics.Reason.RETRACTION_WRITE,
                MamDiagnostics.Reason.EDIT_NOT_DURABLE}) {
            assertTrue(reason.name(), MessageArchiveService.isPersistenceFailure(reason));
            assertFalse(reason.name(), MessageArchiveService.isIdentityRejection(reason));
        }
        for (var reason : new MamDiagnostics.Reason[]{MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY,
                MamDiagnostics.Reason.MUC_ID_MULTIPLE_CLIENT_MATCHES, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT,
                MamDiagnostics.Reason.GAP_IDENTITY_CONFLICT, MamDiagnostics.Reason.CHECKPOINT,
                MamDiagnostics.Reason.BOUNDARY, MamDiagnostics.Reason.CURSOR_REJECTED}) {
            assertFalse(reason.name(), MessageArchiveService.isPersistenceFailure(reason));
        }
        assertFalse(MessageArchiveService.isPersistenceFailure(null));
    }
}
