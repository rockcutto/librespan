package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.ServiceDiscoveryResult;
import eu.siacs.conversations.xml.Namespace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.stanza.Iq;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucArchiveIdentityCollisionTest {
    @Test
    public void sameRoomIssuedUidBindsMissingArchiveIdAndSurvivesColdReplayWithoutDecoration() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        final var before = stored.isRead();
        h.parser.accept(replay(h, 0, 10, "archive-10", false));
        assertEquals("archive-10", stored.getServerMsgId());
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("outcome=ARCHIVE_UID_MATCH"));
            assertTrue(MamDiagnostics.recoveryReport().contains("outcome=LINKED"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        restarted.parser.accept(replay(restarted, 0, 10, "archive-10", false));
        restarted.finishMessages(0, true, 10, 10);
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(stored.getUuid(), restarted.service.rows.values().iterator().next().getUuid());
        assertEquals(before, stored.isRead());
        assertEquals(0, restarted.service.writes);
    }

    @Test
    public void manualAndOrdinaryMamFailClosedOnAmbiguousDispositionsEvenOutsideGroupchat() throws Exception {
        for (boolean manual : new boolean[]{true, false}) {
            for (boolean moderated : new boolean[]{true, false}) {
                for (String type : new String[]{"groupchat", "chat"}) {
                    final var h = new MamTestHarness();
                    h.join();
                    h.finish(0, true, null, null);
                    assertNull(h.f.room.getMucRecoveryState());
                    final var query = startOlderQuery(h, manual);
                    if (moderated) {
                        h.service.moderations.put("archive-10",
                                new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, h.floorTime));
                    } else {
                        h.service.retractions.add("archive-10");
                    }
                    final var packet = replay(h, 1, 10, "archive-10", false);
                    inner(packet).setAttribute("type", type);
                    h.parser.accept(packet);

                    assertFalse(query.persistence.canFallback());
                    assertEquals(0, query.getActualInThisQuery());
                    assertEquals(0, h.service.writes);
                    assertEquals(0, h.f.room.countMessages());
                }
            }
        }
    }

    @Test
    public void manualMamAcceptsAProvenDispositionAndPreservesAnIndependentReplay() throws Exception {
        for (boolean explicitSid : new boolean[]{true, false}) {
            final var h = new MamTestHarness();
            h.join();
            h.finish(0, true, null, null);
            final var stored = live(h, 10);
            // The marker points to a room SID previously obtained from the live stanza.
            h.service.retractions.add("archive-10");
            h.service.moderations.put("unrelated-archive-uid",
                    new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, h.floorTime));
            final var query = startOlderQuery(h, true);
            h.parser.accept(replay(h, 1, 10, "archive-10", explicitSid));
            assertTrue(query.persistence.canFallback());
            assertEquals(1, query.getActualInThisQuery());
            assertEquals(1, h.service.writes);
            assertEquals("archive-10", stored.getRoomStanzaId());

            // Here the incoming, independently verified SID differs from the UID tombstone.
            h.parser.accept(replay(h, 1, 11, "unrelated-archive-uid", true));
            final Message independent = h.service.rows.get("unrelated-archive-uid");
            assertNotNull(independent);
            assertEquals("archive-11", independent.getRoomStanzaId());
            assertFalse(independent.isModerated());
            assertTrue(query.persistence.finishPage());
        }
    }

    @Test
    public void localLegacyServerIdDoesNotProveTheRoomTombstone() throws Exception {
        for (boolean legacyCopiedByModeration : new boolean[]{true, false}) {
            final var h = new MamTestHarness();
            h.join();
            h.finish(0, true, null, null);
            final var stored = live(h, 10);
            if (legacyCopiedByModeration) {
                stored.markModerated(null, null, h.floorTime);
                h.service.moderations.put("archive-10",
                        new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, h.floorTime));
            } else {
                stored.setRoomStanzaId(null);
                h.service.retractions.add("archive-10");
            }
            final var query = startOlderQuery(h, true);
            h.parser.accept(replay(h, 1, 10, "archive-10", false));
            assertFalse(query.persistence.finishPage());
            assertEquals(1, h.service.writes);
            assertEquals(legacyCopiedByModeration ? "archive-10" : null, stored.getRoomStanzaId());
            assertFalse(stored.isRetracted());
        }
    }

    private static MessageArchiveService.Query startOlderQuery(MamTestHarness h, boolean manual) {
        final var archive = h.service.getMessageArchiveService();
        final long end = h.floorTime + 40_000;
        final var query = manual ? archive.queryHistoryPage(h.f.room, end, true, null)
                : archive.query(h.f.room, new eu.siacs.conversations.xmpp.mam.MamReference(0), end, false);
        assertSame(query, h.query(1));
        if (manual) assertEquals(MessageArchiveService.MucHistoryPurpose.MANUAL_PAGE, query.getMucHistoryPurpose());
        return query;
    }

    @Test
    public void differentUidWithoutRoomProofPreservesConfirmedCursorForReusedClientId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        final var frame = replay(h, 1, 10, "different-archive", false);
        inner(frame).addChild("stanza-id", Namespace.STANZA_IDS)
                .setAttribute("by", "another@conference.example").setAttribute("id", "archive-10");
        h.parser.accept(frame);
        h.finish(1, true, "different-archive", "different-archive");
        final var saved = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(saved);
        assertEquals("archive-1", saved.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(1, saved.progress(System.currentTimeMillis(), MAM).pages());
        assertNull(stored.getServerMsgId());
        assertEquals(2, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("room_id=BY_MISMATCH"));
            assertTrue(MamDiagnostics.recoveryReport().contains("matches=[CLIENT]"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void rawRoomIdWithoutDiscoSupportCannotAuthorizeBinding() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        final var disco = new Iq(Iq.Type.RESULT);
        disco.addChild("query", Namespace.DISCO_INFO).addChild("feature").setAttribute("var", MAM);
        h.f.options().updateConfiguration(new ServiceDiscoveryResult(disco));
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);

        assertNotNull(h.f.room.getMucRecoveryState());
        assertNull(stored.getServerMsgId());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("room_id=SUPPORT_UNCONFIRMED raw=1 room_issuer=1"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void explicitTypedRoomDisambiguatesAnUntypedLegacyServerId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var original = live(h, 10);
        final var shadow = live(h, 11);
        original.setServerMsgId(null);
        shadow.setRoomStanzaId(null);
        shadow.setServerMsgId("archive-10");

        h.parser.accept(replay(h, 0, 10, "current-archive", true));
        h.finish(0, true, "current-archive", "current-archive");
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals("current-archive", original.getServerMsgId());
        assertEquals("archive-10", shadow.getServerMsgId());
        assertNull(shadow.getRoomStanzaId());
        assertEquals(2, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("collision=LEGACY_SERVER_ID"));
            assertTrue(report.contains("outcome=ROOM_ID_DISAMBIGUATED"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void knownRoomCopyIsUsedWithoutAssigningAnAlreadyClaimedArchiveKey() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var original = live(h, 10);
        final var other = live(h, 11);
        original.setServerMsgId(null);

        h.parser.accept(replay(h, 0, 10, "archive-11", true));
        h.finishMessages(0, true, 11, 11);
        assertNull(h.f.room.getMucRecoveryState());
        assertNull(original.getServerMsgId());
        assertEquals("archive-11", other.getServerMsgId());
        assertEquals(2, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("collision=ARCHIVE_VS_ROOM archive_claimed_elsewhere=true"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void duplicateAuthorityPairIsReportedWithoutMergingOrPublishing() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var first = live(h, 10);
        final var second = live(h, 11);
        second.setServerMsgId(first.getServerMsgId());
        second.setRoomStanzaId(first.getRoomStanzaId());
        second.setRemoteMsgId(first.getRemoteMsgId());

        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertNotEquals(first.getUuid(), second.getUuid());
        assertEquals(2, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains(
                    "matches=[ARCHIVE_AND_ROOM, ARCHIVE_AND_ROOM] collision=DUPLICATE_ID_PAIR"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void saturatedAuthorityLookupNeverSelectsARepresentative() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        for (int n = 10; n < 16; n++) {
            final var candidate = live(h, n);
            candidate.setServerMsgId("archive-10");
            candidate.setRoomStanzaId(null);
        }
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertEquals(6, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("candidates=5 saturated=true"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void unrelatedRoomTombstoneCannotSuppressAnArchiveResultWithAnotherRoomId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.service.moderations.put("archive-11",
                new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(null, null, h.floorTime));
        h.parser.accept(replay(h, 0, 10, "archive-11", true));
        h.finishMessages(0, true, 11, 11);

        assertNull(h.f.room.getMucRecoveryState());
        final var row = h.service.rows.get("archive-11");
        assertNotNull(row);
        assertEquals("archive-10", row.getRoomStanzaId());
        assertFalse(row.isModerated());
        assertEquals(1, h.service.writes);
    }

    @Test
    public void aMissingOldMappingDoesNotPreventTheNextReconnectGapFromCompleting() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var old = live(h, 10);
        old.setServerMsgId(null);
        h.parser.accept(replay(h, 1, 10, "unmapped", false));
        h.finish(1, true, "unmapped", "unmapped");

        live(h, 20);
        h.f.account.setStatus(Account.State.OFFLINE);
        h.service.freezeMucReconnectGaps(h.f.account);
        h.service.getMessageArchiveService().cancelQueriesForReconnect(h.f.account);
        h.drain();
        h.f.account.setStatus(Account.State.ONLINE);
        h.service.resumeMucRecoveryAfterReconnect(h.f.account);
        h.drain();
        assertEquals("archive-20", h.cursor(2, "after"));
        h.result(2, 21);
        h.finishMessages(2, true, 21, 21);
        assertTrue(h.service.rows.containsKey("archive-21"));
        assertNull(h.f.room.getMucReconnectGap());
        assertEquals("archive-1", h.cursor(3, "after"));
        assertNull(old.getServerMsgId());
    }

    private static Message live(MamTestHarness h, int n) {
        h.parser.accept(h.live(n, h.floorTime + n * 1000L));
        final Message row = h.service.rows.get("archive-" + n);
        assertNotNull(row);
        return row;
    }

    private static im.conversations.android.xmpp.model.stanza.Message replay(
            MamTestHarness h, int page, int n, String archive, boolean includeRoomId) {
        final var envelope = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        envelope.findChild("result", MAM).setAttribute("id", archive);
        if (!includeRoomId) {
            final var message = inner(envelope);
            message.removeChild(message.findChild("stanza-id", Namespace.STANZA_IDS));
        }
        return envelope;
    }

    private static im.conversations.android.xmpp.model.stanza.Message inner(
            im.conversations.android.xmpp.model.stanza.Message envelope) {
        return ((Forwarded) envelope.findChild("result", MAM).findChild("forwarded", Namespace.FORWARD)).getMessage();
    }
}
