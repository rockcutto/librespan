package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.MessageParser;
import eu.siacs.conversations.storage.secure.IncomingMucEditResult;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import im.conversations.android.xmpp.model.correction.Replace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.occupant.OccupantId;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucHistoricalIdentityRecoveryTest {
    @Test
    public void firstOwnEchoAndVerifiedRenameAcknowledgeTheLocalRow() throws Exception {
        for (int initialStatus : new int[]{Message.STATUS_UNSEND, Message.STATUS_SEND,
                Message.STATUS_SEND_RECEIVED, Message.STATUS_SEND_DISPLAYED}) {
            firstOwnReflection(initialStatus, false, false);
            firstOwnReflection(initialStatus, true, false);
            firstOwnReflection(initialStatus, true, true);
        }
    }

    private void firstOwnReflection(int initialStatus, boolean rename, boolean useOccupant) throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = useOccupant;
        h.join();
        final var options = h.f.room.getMucOptions();
        final var oldNick = options.getSelf().getFullJid();
        final Jid from = rename ? Jid.of("room@conference.example/new-nick") : oldNick;
        if (useOccupant) options.getSelf().setOccupantId("confirmed-self");
        else if (rename) options.noteServerConfirmedSelfNickChange(oldNick, from);
        final Message sent = new Message(h.f.room, "locally composed", Message.ENCRYPTION_NONE, initialStatus);
        sent.setCounterpart(oldNick);
        final var outgoing = new eu.siacs.conversations.generator.MessageGenerator(h.service).generateChat(sent);
        assertEquals(sent.getWireUuid(), outgoing.getId());
        h.f.room.add(sent);
        h.service.rows.put("local", sent);
        h.service.simulatedCommitted.add(sent.getUuid());
        final var echo = h.live(10, h.floorTime + 10_000);
        echo.removeChild(echo.findChild("delay", "urn:xmpp:delay"));
        echo.setFrom(from);
        echo.setId(rename ? "rewritten-by-room" : outgoing.getId());
        if (rename) echo.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", outgoing.getId());
        if (useOccupant) {
            final var occupant = new OccupantId();
            occupant.setAttribute("id", "confirmed-self");
            echo.addExtension(occupant);
        }
        echo.findChild("body").setContent("reflected body");
        h.parser.accept(echo);
        assertEquals(initialStatus == Message.STATUS_SEND_DISPLAYED
                ? Message.STATUS_SEND_DISPLAYED : Message.STATUS_SEND_RECEIVED, sent.getStatus());
        assertEquals("locally composed", sent.getBody());
        assertEquals("archive-10", sent.getRoomStanzaId());
        assertEquals(from, sent.getCounterpart());
        assertEquals(0, h.service.writes);
    }

    @Test
    public void ownEchoWithoutRoomSidIsIdempotentAcrossSmResume() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var from = h.f.room.getMucOptions().getSelf().getFullJid();
        final Message sent = new Message(h.f.room, "locally composed", Message.ENCRYPTION_NONE, Message.STATUS_UNSEND);
        sent.setCounterpart(from);
        h.f.room.add(sent);
        h.service.rows.put("local", sent);
        h.service.simulatedCommitted.add(sent.getUuid());

        final var echo = new im.conversations.android.xmpp.model.stanza.Message(
                im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT);
        echo.setFrom(from);
        echo.setTo(h.f.account.getJid());
        echo.setId(sent.getWireUuid());
        echo.setBody("reflected body");
        h.service.smSlot = java.util.UUID.randomUUID().toString();
        h.parser.accept(echo);
        assertEquals(Message.STATUS_SEND_RECEIVED, sent.getStatus());
        assertNull(sent.getRoomStanzaId());
        assertNull(sent.getServerMsgId());
        assertEquals(1, h.service.updates);
        assertEquals(0, h.service.writes);

        final var connection = h.f.account.getXmppConnection();
        final var generation = XmppConnection.class.getDeclaredField("connectionAttemptGeneration");
        generation.setAccessible(true);
        generation.setLong(connection, connection.getConnectionAttemptGeneration() + 1);
        // Keep the delivery slot, but force the replay to resolve from durable rows.
        h.f.room.expireOldMessages(Long.MAX_VALUE);
        final var resumedParser = h.parserForCurrentAttempt();
        resumedParser.accept(echo);
        assertEquals(1, h.service.updates);
        assertEquals(0, h.service.writes);
        assertEquals(1, h.service.rows.size());
        assertEquals("locally composed", sent.getBody());

        h.service.smSlot = java.util.UUID.randomUUID().toString();
        resumedParser.accept(echo);
        assertEquals(1, h.service.writes);
        assertEquals(2, h.service.rows.size());
    }

    @Test
    public void smReplayUsesThePendingRowWithoutRoomSid() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.service.smSlot = java.util.UUID.randomUUID().toString();
        final var replay = h.live(10, h.floorTime + 10_000);
        replay.removeChild(replay.findChild("stanza-id", Namespace.STANZA_IDS));
        final Message pending = new Message(h.f.room, "", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        pending.setUuid(h.service.smSlot);
        pending.setCounterpart(replay.getFrom());
        pending.setRemoteMsgId(replay.getId());
        pending.setSecureMessagePayloadMode(SecureMessagePayloadMode.PENDING);
        h.service.rows.put(null, pending);
        h.parser.accept(replay);
        assertEquals(java.util.List.of(h.service.smSlot), h.service.protectedOriginalRetries);
        assertEquals(0, h.service.writes);
        assertNull(pending.getRoomStanzaId());
    }

    @Test
    public void temporaryLiveEditFailureRequiresReplay() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        final var target = live(h, 10);
        target.setOccupantId("occupant");
        target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        final var edit = h.live(11, h.floorTime + 11_000);
        edit.addExtension(new Replace("message-10"));
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "occupant");
        edit.addExtension(occupant);
        h.service.incomingEditOutcome = eu.siacs.conversations.storage.secure.IncomingMucEditResult.RETRYABLE_FAILURE;
        assertThrows(eu.siacs.conversations.xmpp.XmppConnection.InboundPersistenceException.class, () -> h.parser.accept(edit));
        assertEquals(1, h.service.protectedEditCalls);
        assertFalse(target.edited());
        h.service.incomingEditOutcome = eu.siacs.conversations.storage.secure.IncomingMucEditResult.ALREADY_APPLIED;
        h.parser.accept(edit);
        assertEquals(2, h.service.protectedEditCalls);
        assertEquals(1, h.service.writes);
    }

    @Test
    public void liveAndJoinHistoryKeepIndependentRowsWhenClientIdIsReused() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var first = h.live(10, h.floorTime + 10_000);
        first.removeChild(first.findChild("delay", "urn:xmpp:delay"));
        h.parser.accept(first);
        final var second = h.live(11, h.floorTime + 11_000);
        second.setId(first.getId());
        second.findChild("body").setContent("synthetic 10");
        h.parser.accept(second);
        final var original = h.service.rows.get("archive-10");
        final var independent = h.service.rows.get("archive-11");
        assertNotNull(original);
        assertNotNull(independent);
        assertNotEquals(original.getUuid(), independent.getUuid());
        assertEquals("archive-10", original.getRoomStanzaId());
        h.parser.accept(second);
        final var replay = h.envelope(h.id(0), 11, h.floorTime + 11_000);
        inner(replay).setId(first.getId());
        h.parser.accept(replay);
        h.finishMessages(0, true, 11, 11);
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(2, h.service.writes);
    }

    @Test
    public void archiveEvidenceCannotBeInventedForAnOriginalLiveDeliveryWithoutSid() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var packet = h.live(10, h.floorTime + 10_000);
        packet.removeChild(packet.findChild("stanza-id", Namespace.STANZA_IDS));
        h.parser.accept(packet);
        final var stored = h.service.rows.get(null);
        assertNotNull(stored);
        assertNull(stored.getServerMsgId());
        assertNull(stored.getRoomStanzaId());

        // The archive now has its own UID and SID, but there is no shared identifier.
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNull(h.f.room.getMucRecoveryState());
        assertNull(stored.getRoomStanzaId());
        assertNull(stored.getServerMsgId());
        assertNull(stored.getMucMamArchiveUid());
        assertEquals(2, h.service.writes);
        final var archived = h.service.rows.get("archive-10");
        assertNotNull(archived);
        assertNotEquals(stored.getUuid(), archived.getUuid());
        assertEquals("archive-10", archived.getMucMamArchiveUid());
    }

    @Test
    public void liveCollisionDoesNotGiveTheOldRowAnotherRoomId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var original = live(h, 10);
        original.setRoomStanzaId(null);
        original.setServerMsgId(null);
        final var second = h.live(11, h.floorTime + 11_000);
        second.setId(original.getRemoteMsgId());
        h.parser.accept(second);
        assertNull(original.getRoomStanzaId());
        assertNull(original.getServerMsgId());
        assertNotEquals(original.getUuid(), h.service.rows.get("archive-11").getUuid());
    }

    @Test
    public void archiveIdAndOriginalStanzaIdCanAttachMissingRoomIdAfterOriginIdAppears() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        final var uuid = stored.getUuid();
        stored.setRoomStanzaId(null);
        stored.markUnread();
        stored.putEdited("current-edit", "edit-archive");
        stored.setBody("current revision");
        final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        inner(replay).addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "new-origin");
        h.parser.accept(replay);
        h.finishMessages(0, true, 10, 10);

        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(uuid, stored.getUuid());
        assertEquals("archive-10", stored.getRoomStanzaId());
        assertEquals("message-10", stored.getRemoteMsgId());
        assertEquals("current revision", stored.getBody());
        assertTrue(stored.containsArchiveCorrection("edit-archive"));
        assertFalse(stored.isRead());
        assertEquals(1, h.service.writes);
    }

    @Test
    public void boundArchiveIdSurvivesColdReplayWithoutRoomDecoration() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        final var beforeFin = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        beforeFin.findChild("result", MAM).setAttribute("id", "authoritative-archive");
        h.parser.accept(beforeFin);
        assertEquals("authoritative-archive", stored.getServerMsgId());
        assertNotNull(h.f.room.getMucRecoveryState()); // The link is durable before the page checkpoint.

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        final var replay = restarted.envelope(restarted.id(0), 10, restarted.floorTime + 10_000);
        replay.findChild("result", MAM).setAttribute("id", "authoritative-archive");
        final var message = inner(replay);
        message.removeChild(message.findChild("stanza-id", Namespace.STANZA_IDS));
        restarted.parser.accept(replay);
        restarted.finish(0, true, "authoritative-archive", "authoritative-archive");
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(stored.getUuid(), restarted.service.rows.values().iterator().next().getUuid());
        assertEquals(0, restarted.service.writes);
    }

    @Test
    public void sameRoomEvidenceAcrossArchiveIdChangePreservesTheExistingArchiveId() throws Exception {
        for (boolean changedArchive : new boolean[]{false, true}) {
            final var h = new MamTestHarness();
            h.join();
            final var stored = live(h, 10);
            final String uuid = stored.getUuid();
            stored.setServerMsgId("previous-archive");
            stored.putEdited("local-edit", "revision");
            stored.setBody("current revision");
            stored.markUnread();
            final String archive = changedArchive ? "current-archive" : "previous-archive";
            final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
            replay.findChild("result", MAM).setAttribute("id", archive);
            inner(replay).setId("rewritten-client-id");
            h.parser.accept(replay);
            h.finish(0, true, archive, archive);
            assertNull(h.f.room.getMucRecoveryState());
            assertEquals(uuid, stored.getUuid());
            assertEquals("previous-archive", stored.getServerMsgId());
            assertEquals("archive-10", stored.getRoomStanzaId());
            assertEquals("message-10", stored.getRemoteMsgId());
            assertEquals("current revision", stored.getBody());
            assertTrue(stored.containsArchiveCorrection("revision"));
            assertFalse(stored.isRead());
            assertEquals(1, h.service.writes);
            assertEquals(0, h.service.updates);
        }
    }

    @Test
    public void verifiedRoomReplayResumesFromThePersistedCheckpointAfterRestart() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var original = live(h, 10);
        final var uuid = original.getUuid();
        original.setServerMsgId("previous-archive");

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        assertEquals("archive-1", restarted.cursor(0, "after"));
        final var page = restarted.envelope(restarted.id(0), 10, restarted.floorTime + 10_000);
        page.findChild("result", MAM).setAttribute("id", "current-archive");
        inner(page).setId("rewritten-client-id");
        restarted.parser.accept(page);
        restarted.finish(0, true, "current-archive", "current-archive");
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(uuid, restarted.service.rows.get("archive-10").getUuid());
        assertEquals(0, restarted.service.writes);
    }

    @Test
    public void rawLegacyServerIdCannotProvideRoomProofWithoutScopedClientMatch() throws Exception {
        for (String archive : new String[]{"different-archive", "archive-10"}) {
            final var h = new MamTestHarness();
            h.join();
            final var stored = live(h, 10);
            stored.setRoomStanzaId(null);
            final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
            replay.findChild("result", MAM).setAttribute("id", archive);
            inner(replay).setId("private-client-id");
            h.parser.accept(replay);
            h.finish(0, true, archive, archive);
            assertNotNull(h.f.room.getMucRecoveryState());
            assertNull(stored.getRoomStanzaId());
            assertEquals(1, h.service.writes);
            assertEquals(0, h.service.updates);
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                final String report = MamDiagnostics.recoveryReport();
                assertTrue(report.contains("reason=MUC_ID_LEGACY_PROOF_MISSING"));
                assertTrue(report.contains("rejection=LEGACY_SERVER_ID_WITHOUT_CLIENT_MATCH"
                        + " local_room=UNPROVEN server_id_provenance=AMBIGUOUS client_match=false"));
                assertFalse(report.contains("private-client-id"));
            } else {
                assertEquals("", MamDiagnostics.recoveryReport());
            }
        }
    }

    @Test
    public void roomSidCannotOverrideASenderOrOccupantConflict() throws Exception {
        for (boolean sameNick : new boolean[]{false, true}) {
            final var h = new MamTestHarness();
            h.service.advertiseOccupantId = true;
            h.join();
            final var stored = live(h, 10);
            stored.setOccupantId("local-occupant");
            final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
            if (sameNick) {
                final var occupant = new OccupantId();
                occupant.setAttribute("id", "other-occupant");
                inner(replay).addExtension(occupant);
            } else {
                inner(replay).setFrom(Jid.of("room@conference.example/other"));
            }
            h.parser.accept(replay);
            h.finishMessages(0, true, 10, 10);
            assertNotNull(h.f.room.getMucRecoveryState());
            assertEquals(1, h.service.writes);
            assertEquals(0, h.service.updates);
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                assertTrue(MamDiagnostics.recoveryReport().contains(
                        sameNick ? "rejection=OCCUPANT_MISMATCH" : "rejection=SENDER_MISMATCH"));
            } else {
                assertEquals("", MamDiagnostics.recoveryReport());
            }
        }
    }

    @Test
    public void multipleDurableRoomOwnersKeepThePageOpen() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        final var collision = new Message(h.f.room, "collision", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        collision.setCounterpart(stored.getCounterpart());
        collision.setRoomStanzaId(stored.getRoomStanzaId());
        collision.setServerMsgId("other-archive");
        h.service.rows.put("other-archive", collision);

        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertEquals(2, h.service.rows.size());
        assertEquals(0, h.service.updates);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("collision=MULTIPLE_ROOM"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void liveReplayFindsTheVerifiedOwnerAfterTheConflictingObservationIsModerated() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        final var observer = new Message(h.f.room, "retired", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        observer.setCounterpart(Jid.of("room@conference.example/other"));
        observer.markModerated(null, null, h.floorTime);
        h.service.roomObservations.put("archive-10", observer);
        h.service.rows.put("observer", observer);

        final var replay = h.live(10, h.floorTime + 10_000);
        replay.setId("new-client-id");
        h.parser.accept(replay);
        assertEquals(1, h.service.writes);
        assertEquals(2, h.service.rows.size());
        assertEquals("archive-10", stored.getRoomStanzaId());
        assertNull(observer.getRoomStanzaId());
        assertTrue(observer.isModerated());
    }

    @Test
    public void exactOccupantAndClientIdAloneDoNotMergeTheIndependentArchiveRow() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("private-occupant-value");
        final var replay = h.envelope(h.id(1), 11, h.floorTime + 11_000);
        final var original = inner(replay);
        original.setId("message-10");
        original.setFrom(Jid.of("room@conference.example/renamed"));
        original.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "private-origin-value");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "private-occupant-value");
        original.addExtension(occupant);
        h.parser.accept(replay);
        h.finishMessages(1, true, 11, 11);

        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState());
        assertEquals(3, h.service.writes);
        assertNull(stored.getServerMsgId());
        assertNull(stored.getRoomStanzaId());
        assertSame(stored, h.service.rows.get("archive-10"));
        final var archived = h.service.rows.get("archive-11");
        assertNotNull(archived);
        assertNotEquals(stored.getUuid(), archived.getUuid());
        assertTrue(archived.isRead());

        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("outcome=CLIENT_ONLY"));
            assertTrue(report.contains("issue=NO_LOCAL_SERVER_IDS in_archive=true in_room=true in_origin=true"));
            assertTrue(report.contains("nick_match=false in_occupant=true local_occupant=true occupant_match=true"));
            assertFalse(report.contains("private-occupant-value"));
            assertFalse(report.contains("private-origin-value"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void competingClientIdRowsNeverMakeAnArchiveAlias() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var first = live(h, 10);
        final var second = live(h, 11);
        first.setServerMsgId(null);
        first.setRoomStanzaId(null);
        second.setServerMsgId(null);
        second.setRoomStanzaId(null);
        second.setRemoteMsgId(first.getRemoteMsgId());
        final var envelope = reusedClientId(h, 0, 12);
        h.parser.accept(envelope);
        h.finishMessages(0, true, 12, 12);
        assertNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("collision=MULTIPLE_CLIENT"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
        assertEquals(3, h.service.writes);
        assertSame(first, h.service.rows.get("archive-10"));
        assertSame(second, h.service.rows.get("archive-11"));
        final var archived = h.service.rows.get("archive-12");
        assertNotNull(archived);
        assertNotEquals(first.getUuid(), archived.getUuid());
        assertNotEquals(second.getUuid(), archived.getUuid());
        assertNotEquals(first.getUuid(), second.getUuid());
        assertNull(first.getServerMsgId());
        assertNull(second.getServerMsgId());
    }

    @Test
    public void checkedArchiveOriginalCanBePersistedBesideTwoWeakCandidates() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var first = live(h, 10);
        final var second = live(h, 11);
        first.setServerMsgId(null);
        first.setRoomStanzaId(null);
        second.setServerMsgId(null);
        second.setRoomStanzaId(null);
        second.setRemoteMsgId(first.getRemoteMsgId());
        final var envelope = h.envelope(h.id(0), 99, h.floorTime + 99_000);
        final var packet = inner(envelope);
        packet.removeChild(packet.findChild("stanza-id", Namespace.STANZA_IDS));
        packet.setId(first.getRemoteMsgId());

        h.parser.accept(envelope);
        h.finishMessages(0, true, 99, 99);

        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(3, h.service.writes);
        assertNull(first.getServerMsgId());
        assertNull(second.getServerMsgId());
        final var archived = h.service.rows.get("archive-99");
        assertNotNull(archived);
        assertNotEquals(first.getUuid(), archived.getUuid());
        assertNotEquals(second.getUuid(), archived.getUuid());
        assertNull(archived.getRoomStanzaId());
    }

    @Test
    public void fiftyResultsAdvanceWithAWeakPeerAndPassiveStyling() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var peer = live(h, 10);
        peer.setServerMsgId(null);
        peer.setRoomStanzaId(null);
        peer.markUnread();
        final var result = reusedClientId(h, 0, 100);
        inner(result).addChild("unstyled", Namespace.MESSAGE_STYLING);
        h.parser.accept(result);
        for (int n = 101; n <= 149; n++) h.result(0, n);
        h.finishMessages(0, false, 100, 149);

        assertEquals("archive-149", h.cursor(1, "after"));
        assertEquals(51, h.service.writes);
        final var archived = h.service.rows.get("archive-100");
        assertNotNull(archived);
        assertEquals("archive-100", archived.getMucMamArchiveUid());
        assertEquals("archive-100", archived.getRoomStanzaId());
        assertNotEquals(peer.getUuid(), archived.getUuid());
        assertTrue(h.service.readAtInsert.get("archive-100"));
        assertFalse(peer.isRead());
        assertNull(peer.getRoomStanzaId());
        assertNull(peer.getServerMsgId());
    }

    @Test
    public void fiftyResultsAdvanceWithLegacyArchivedMetadataAndWeakClientId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var peer = live(h, 10);
        peer.setServerMsgId(null);
        peer.setRoomStanzaId(null);
        peer.markUnread();
        for (int n = 100; n < 149; n++) h.result(0, n);

        final var result = reusedClientId(h, 0, 149);
        final var packet = inner(result);
        packet.findChild("stanza-id", Namespace.STANZA_IDS).setAttribute("id", "room-sid-149");
        packet.addChild("archived", "urn:xmpp:mam:tmp")
                .setAttribute("by", h.f.room.getJid().asBareJid()).setAttribute("id", "archive-10");
        h.parser.accept(result);
        h.finishMessages(0, false, 100, 149);

        assertEquals(51, h.service.writes);
        assertEquals(0, h.service.updates);
        final var archived = h.service.rows.get("archive-149");
        assertNotNull(archived);
        assertEquals("archive-149", archived.getMucMamArchiveUid());
        assertEquals("room-sid-149", archived.getRoomStanzaId());
        assertNotEquals(peer.getUuid(), archived.getUuid());
        assertSame(peer, h.service.rows.get("archive-10"));
        assertFalse(peer.isRead());
        assertNull(peer.getRoomStanzaId());
        assertNull(peer.getServerMsgId());
        assertEquals("archive-149", h.cursor(1, "after"));
        final var restored = MamTestHarness.restore(h.service.saved, h.f.account);
        assertEquals("archive-149",
                restored.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
    }

    @Test
    public void malformedLegacyArchivedMetadataStillBlocksWeakClientId() throws Exception {
        final var invalidShapes = java.util.List.<java.util.function.Consumer<eu.siacs.conversations.xml.Element>>of(
                element -> element.removeAttribute("by"),
                element -> element.removeAttribute("id"),
                element -> element.setAttribute("id", " "),
                element -> element.setAttribute("by", "@"),
                element -> element.setAttribute("extra", "private-attribute"),
                element -> element.setContent("private-content"),
                element -> element.addChild("unknown"),
                element -> element.setAttribute("xmlns", "urn:example:mam-lookalike"));
        for (final var invalidShape : invalidShapes) {
            final var h = new MamTestHarness();
            h.join();
            final var peer = live(h, 10);
            peer.setServerMsgId(null);
            peer.setRoomStanzaId(null);
            final var result = reusedClientId(h, 0, 11);
            final var archived = inner(result).addChild("archived", "urn:xmpp:mam:tmp")
                    .setAttribute("by", h.f.room.getJid().asBareJid()).setAttribute("id", "archive-10");
            invalidShape.accept(archived);
            h.parser.accept(result);
            h.finishMessages(0, true, 11, 11);

            assertEquals(1, h.service.writes);
            assertNull(h.service.rows.get("archive-11"));
            assertNull(peer.getRoomStanzaId());
            assertNotNull(h.f.room.getMucRecoveryState());
        }
    }

    @Test
    public void rejectedArchiveExtensionExportsOnlyBoundedStructure() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var peer = live(h, 10);
        peer.setServerMsgId(null);
        peer.setRoomStanzaId(null);

        for (int n = 11; n <= 16; n++) {
            final var envelope = reusedClientId(h, 0, n);
            final var packet = inner(envelope);
            packet.findChild("body").setContent("private-message-body");
            final var extension = packet.addChild("archive-structure-" + (n == 12 ? 11 : n),
                    "urn:librespan:diagnostic-test");
            extension.setAttribute("from", "private@example.test/private-nick");
            extension.setAttribute("id", "private-message-id");
            extension.addChild("part", "urn:librespan:diagnostic-parts")
                    .setAttribute("href", "https://example.test/private-attachment")
                    .setContent("private-attachment-content");
            extension.addChild("encrypted", Namespace.AXOLOTL)
                    .addChild("private-crypto-child").setContent("private-crypto-payload");
            h.parser.accept(envelope);
        }
        h.finishMessages(0, true, 11, 16);

        assertNull(h.service.rows.get("archive-11"));
        assertNotNull(h.f.room.getMucRecoveryState());
        final var report = eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics.report();
        final var lines = report.lines()
                .filter(line -> line.startsWith("event=ARCHIVE_PERSISTENCE reason=EXTENSION xml=")
                        && line.contains("urn:librespan:diagnostic-test"))
                .toList();
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertEquals(4, lines.size());
            assertTrue(lines.get(3).contains("archive-structure-15[from,id]"));
            assertTrue(lines.get(0).contains("0:{urn:librespan:diagnostic-test}archive-structure-11[from,id]"
                    + " 1:{urn:librespan:diagnostic-parts}part[href] 1:[redacted]"));
            for (final String line : lines) {
                assertFalse(line.contains("private"));
                assertFalse(line.contains(Namespace.AXOLOTL));
                assertTrue(line.length() <= MamArchiveExtensionDiagnostic.MAX_LINE_BYTES);
            }
        } else {
            assertTrue(lines.isEmpty());
        }
    }

    @Test
    public void verifiedArchiveUidSurvivesRestartWithWeakPeerAndRewrittenClientId() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var peer = live(h, 10);
        peer.setServerMsgId(null);
        peer.setRoomStanzaId(null);
        h.parser.accept(reusedClientId(h, 0, 11));
        final var stored = h.service.rows.get("archive-11");
        assertNotNull(stored);
        assertEquals("archive-11", stored.getMucMamArchiveUid());
        assertNotEquals(peer.getUuid(), stored.getUuid());

        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.join();
        final var envelope = reopened.envelope(reopened.id(0), 11, reopened.floorTime + 11_000);
        final var packet = inner(envelope);
        packet.setId("rewritten-client-id");
        packet.removeChild(packet.findChild("stanza-id", Namespace.STANZA_IDS));
        reopened.parser.accept(envelope);
        reopened.finishMessages(0, true, 11, 11);

        assertEquals(0, reopened.service.writes);
        assertEquals(0, reopened.service.updates);
        assertNull(reopened.f.room.getMucRecoveryState());
        assertSame(stored, reopened.service.rows.get("archive-11"));
        assertNull(peer.getRoomStanzaId());
    }

    @Test
    public void verifiedRoomSidCannotReassignAnExistingVerifiedArchiveUid() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 10);
        final var stored = h.service.rows.get("archive-10");
        assertEquals("archive-10", stored.getMucMamArchiveUid());
        final var envelope = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        envelope.findChild("result", MAM).setAttribute("id", "different-uid");
        h.parser.accept(envelope);
        h.finish(0, true, "archive-10", "different-uid");

        assertEquals(1, h.service.writes);
        assertEquals(0, h.service.updates);
        assertEquals("archive-10", stored.getMucMamArchiveUid());
        assertNotNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void uncommittedIndependentArchiveEventDoesNotAdvanceCheckpoint() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var peer = live(h, 10);
        peer.setServerMsgId(null);
        peer.setRoomStanzaId(null);
        h.service.failureAt = h.service.calls + 1;
        h.parser.accept(reusedClientId(h, 1, 11));
        h.finishMessages(1, true, 11, 11);

        assertNull(h.service.rows.get("archive-11"));
        assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=INDEPENDENT_NOT_DURABLE"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void weakLegacyPeerWithoutRoomSidDoesNotRequireAnScsDeferredPeer() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var peer = live(h, 10);
        h.service.ineligibleDeferredPeers.add(peer.getUuid());
        final var envelope = reusedClientId(h, 0, 11);
        final var packet = inner(envelope);
        packet.removeChild(packet.findChild("stanza-id", Namespace.STANZA_IDS));
        h.parser.accept(envelope);
        h.finishMessages(0, true, 11, 11);

        final var archived = h.service.rows.get("archive-11");
        assertNotNull(archived);
        assertNotEquals(peer.getUuid(), archived.getUuid());
        assertEquals("archive-11", archived.getMucMamArchiveUid());
        assertNull(archived.getRoomStanzaId());
        assertNull(h.f.room.getMucRecoveryState());
        assertTrue(h.service.deferred.isEmpty());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=DEFERRED_PEER_INELIGIBLE"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void chronologicalReplayAcceptsStylingPreviouslyFilteredByPreview() throws Exception {
        final var h = new MamTestHarness();
        final long anchor = h.floorTime - java.util.concurrent.TimeUnit.DAYS.toMillis(2);
        h.f.room.setMucRecoveryAnchor(new eu.siacs.conversations.xmpp.mam.MamReference(anchor, "anchor-uid", MAM));
        h.join();
        assertTrue(h.query(0).isRecoveryPreview());
        var envelope = h.envelope(h.id(0), 11, h.floorTime + 11_000);
        inner(envelope).addChild("unstyled", Namespace.MESSAGE_STYLING);
        h.parser.accept(envelope);
        h.finishMessages(0, true, 11, 11);

        assertFalse(h.service.rows.containsKey("archive-11"));
        assertEquals("anchor-uid", h.cursor(1, "after"));
        assertTrue(h.f.room.getMucRecoveryState().pendingPreview(MAM).contains("archive-11"));
        envelope = h.envelope(h.id(1), 11, h.floorTime + 11_000);
        inner(envelope).addChild("unstyled", Namespace.MESSAGE_STYLING);
        h.parser.accept(envelope);
        h.finishMessages(1, true, 11, 11);
        assertEquals("archive-11", h.service.rows.get("archive-11").getMucMamArchiveUid());
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void rejectedMetadataWriteDoesNotPublishOrAdvance() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        h.service.failMessageUpdate = true;
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNull(stored.getServerMsgId());
        assertNotNull(h.f.room.getMucRecoveryState());
        assertEquals(1, h.service.writes);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=SQL_DUPLICATE_UPDATE"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void reusedClientIdWithThreeDistinctRoomIdsKeepsEachMessageAndAdvances() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        final var first = live(h, 10);
        first.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        for (int n : new int[]{10, 11, 12}) {
            final var row = n == 10 ? first : live(h, n);
            row.setRemoteMsgId("message-10");
            row.setOccupantId("test-occupant");
        }
        h.parser.accept(reusedClientId(h, 0, 13));
        h.finishMessages(0, false, 13, 13);

        final Message added = h.service.rows.get("archive-13");
        assertNotNull(added);
        assertNotEquals(first.getUuid(), added.getUuid());
        assertEquals("synthetic 10", added.getBody());
        assertEquals("archive-10", first.getServerMsgId());
        assertEquals(SecureMessagePayloadMode.PROTECTED, first.getSecureMessagePayloadMode());
        assertEquals("archive-13", h.cursor(1, "after"));
        assertEquals(4, h.service.writes);
        h.result(1, 14);
        h.finishMessages(1, true, 14, 14);
        assertNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("classification=DISTINCT proof=UNEQUAL_ROOM_STANZA_IDS"));
            assertTrue(report.contains("outcome=DISTINCT_PERSISTED"));
            assertFalse(report.contains("test-occupant"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void unresolvedLegacyRowInBoundedCandidatesCannotAbsorbAnArchiveEvent() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        for (int n : new int[]{10, 11, 12, 13}) {
            final var row = live(h, n);
            row.setRemoteMsgId("message-10");
            if (n == 13) row.setRoomStanzaId(null);
        }
        h.parser.accept(reusedClientId(h, 1, 14));
        h.finishMessages(1, true, 14, 14);

        final var archived = h.service.rows.get("archive-14");
        assertNotNull(archived);
        assertEquals("archive-14", archived.getMucMamArchiveUid());
        assertNull(h.service.rows.get("archive-13").getRoomStanzaId());
        assertNotEquals(h.service.rows.get("archive-13").getUuid(), archived.getUuid());
        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("classification=UNRESOLVED proof=NONE"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void differentArchiveUidsWithoutRoomEvidenceStayUnresolved() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        final var stored = live(h, 10);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("test-occupant");
        stored.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        final var replay = reusedClientId(h, 0, 11);
        final var original = inner(replay);
        original.removeChild(original.findChild("stanza-id", Namespace.STANZA_IDS));
        h.parser.accept(replay);
        h.finishMessages(0, true, 11, 11);

        assertNotNull(h.f.room.getMucRecoveryState());
        assertNull(h.service.rows.get("archive-11"));
        assertEquals("archive-10", stored.getServerMsgId());
        assertEquals(SecureMessagePayloadMode.PROTECTED, stored.getSecureMessagePayloadMode());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("issue=MISSING_INCOMING_ROOM_ID"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }

        // Later evidence supplies both room-issued IDs. The previous cursor is reusable.
        stored.setRoomStanzaId("archive-10");
        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.service.advertiseOccupantId = true;
        restarted.join();
        restarted.parser.accept(reusedClientId(restarted, 0, 11));
        restarted.finishMessages(0, true, 11, 11);
        assertNotNull(restarted.service.rows.get("archive-11"));
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void distinctMessageWrittenBeforeFinIsReusedAfterRestartAndReconnect() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        live(h, 10);
        h.parser.accept(reusedClientId(h, 0, 11));
        final var uuid = h.service.rows.get("archive-11").getUuid();
        assertNotNull(h.f.room.getMucRecoveryState());

        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.join();
        restarted.parser.accept(reusedClientId(restarted, 0, 11));
        restarted.finishMessages(0, true, 11, 11);
        assertEquals(uuid, restarted.service.rows.get("archive-11").getUuid());
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(0, restarted.service.writes);
    }

    @Test
    public void oldStreamCannotPublishDistinctMessageAfterLosingOwnership() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        live(h, 10);
        final var connected = new AtomicBoolean(true);
        final var oldStream = new MessageParser(h.service, h.f.account, () -> connected.getAndSet(false));
        oldStream.accept(reusedClientId(h, 0, 11));
        h.finishMessages(0, true, 11, 11);

        assertNull(h.service.rows.get("archive-11"));
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=OWNER_CHANGED"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void guardedArchiveInsertCannotCommitAfterConnectionGenerationChanges() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        live(h, 10);
        final var connection = h.f.account.getXmppConnection();
        final var generation = XmppConnection.class.getDeclaredField("connectionAttemptGeneration");
        generation.setAccessible(true);
        h.service.beforeGuardedInsertCommit = () -> {
            try {
                generation.setLong(connection, connection.getConnectionAttemptGeneration() + 1);
            } catch (IllegalAccessException error) {
                throw new AssertionError(error);
            }
        };
        h.parser.accept(reusedClientId(h, 0, 11));
        h.finishMessages(0, true, 11, 11);
        assertNull(h.service.rows.get("archive-11"));
        assertEquals(1, h.service.writes);
        assertNotNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void protectedCorrectionOutcomeControlsTheDurablePageCheckpoint() throws Exception {
        for (boolean ordered : new boolean[]{true, false}) {
            final var h = new MamTestHarness();
            h.service.advertiseOccupantId = true;
            h.join();
            h.result(0, 1);
            h.finishMessages(0, false, 1, 1);
            assertEquals("archive-1", h.cursor(1, "after"));

            final var target = live(h, 10);
            target.setOccupantId("correction-occupant");
            target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
            assertTrue(target.recordIncomingCorrection("message-11", null, 0, "room/archive-11"));

            h.service.incomingEditOutcome = IncomingMucEditResult.METADATA_CONFIRMED;
            h.parser.accept(archivedCorrection(h, 1, 11));
            h.service.incomingEditOutcome = ordered ? IncomingMucEditResult.ACCEPTED
                    : IncomingMucEditResult.ARCHIVE_TIME_TIED;
            h.parser.accept(archivedCorrection(h, 1, 12));
            assertEquals(2, h.service.protectedEditCalls);
            h.finishMessages(1, false, 11, 12);

            final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
            restarted.join();
            assertEquals(ordered ? "archive-12" : "archive-1", restarted.cursor(0, "after"));
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                if (!ordered) assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_ARCHIVE_TIME_TIED"));
            } else {
                assertEquals("", MamDiagnostics.recoveryReport());
            }
        }
    }

    private static im.conversations.android.xmpp.model.stanza.Message archivedCorrection(
            MamTestHarness h, int page, int n) {
        final var archive = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        final var original = inner(archive);
        original.addExtension(new Replace("message-10"));
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "correction-occupant");
        original.addExtension(occupant);
        return archive;
    }

    @Test
    public void ambiguousCorrectionDoesNotChooseBetweenDistinctMessages() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        final var first = live(h, 10);
        first.setOccupantId("test-occupant");
        first.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        h.parser.accept(reusedClientId(h, 0, 11));
        final var second = h.service.rows.get("archive-11");
        assertNotNull(second);

        final var correction = reusedClientId(h, 0, 12);
        final var original = inner(correction);
        original.setId("edit-12");
        original.findChild("body").setContent("correction");
        original.addExtension(new Replace("message-10"));
        h.parser.accept(correction);
        h.finishMessages(0, true, 11, 12);

        assertFalse(first.edited());
        assertFalse(second.edited());
        assertNull(h.service.rows.get("archive-12"));
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_TARGET_UNKNOWN"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    private static im.conversations.android.xmpp.model.stanza.Message reusedClientId(
            MamTestHarness h, int page, int n) {
        final var replay = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        final var original = inner(replay);
        original.setId("message-10");
        original.findChild("body").setContent("synthetic 10");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "test-occupant");
        original.addExtension(occupant);
        return replay;
    }


    @Test
    public void liveIncomingAndOwnOutgoingRemainSingleAfterRoomReopenAndMamReplay() throws Exception {
        final var h = new MamTestHarness();
        h.join();

        // First live incoming message.
        final var incomingPacket = h.live(10, h.floorTime + 10_000);
        incomingPacket.removeChild(incomingPacket.findChild("delay", "urn:xmpp:delay"));
        incomingPacket.findChild("stanza-id", Namespace.STANZA_IDS)
                .setAttribute("id", "room-sid-in");
        h.parser.accept(incomingPacket);

        final Message incoming = h.service.rows.get("room-sid-in");
        assertNotNull(incoming);

        // Locally composed outgoing message and its own room reflection.
        final Jid self = h.f.room.getMucOptions().getSelf().getFullJid();
        final Message sent = new Message(
                h.f.room, "locally composed", Message.ENCRYPTION_NONE, Message.STATUS_UNSEND);
        sent.setCounterpart(self);

        final var outgoing =
                new eu.siacs.conversations.generator.MessageGenerator(h.service).generateChat(sent);

        h.f.room.add(sent);
        h.service.rows.put("local-outgoing", sent);
        h.service.simulatedCommitted.add(sent.getUuid());

        final var echo = h.live(11, h.floorTime + 11_000);
        echo.removeChild(echo.findChild("delay", "urn:xmpp:delay"));
        echo.setFrom(self);
        echo.setId(outgoing.getId());
        echo.findChild("stanza-id", Namespace.STANZA_IDS)
                .setAttribute("id", "room-sid-out");
        echo.findChild("body").setContent("locally composed");
        h.parser.accept(echo);

        assertEquals(Message.STATUS_SEND_RECEIVED, sent.getStatus());
        assertEquals("room-sid-out", sent.getRoomStanzaId());
        assertEquals("room-sid-out", sent.getServerMsgId());

        final var expectedUuids = h.service.rows.values().stream()
                .map(Message::getUuid)
                .collect(java.util.stream.Collectors.toSet());

        assertEquals(java.util.Set.of(incoming.getUuid(), sent.getUuid()), expectedUuids);
        assertEquals(2, h.service.rows.size());
        assertNotNull(h.service.saved);

        // Recreate the service and room from the persisted conversation state.
        final var reopened = new MamTestHarness(
                h.service.saved, h.f.account, h.service.rows);
        reopened.join();

        // MAM archive UIDs deliberately differ from the room-issued stanza IDs.
        final var incomingReplay = archiveReplay(
                reopened, 0, 10, "mam-archive-in-10",
                "room-sid-in", Jid.of("room@conference.example/peer"), "synthetic 10");

        final var outgoingReplay = archiveReplay(
                reopened, 0, 11, "mam-archive-out-11",
                "room-sid-out", self, "locally composed");
        inner(outgoingReplay).setId(outgoing.getId());

        reopened.parser.accept(incomingReplay);
        reopened.parser.accept(outgoingReplay);
        reopened.finish(0, true, "mam-archive-in-10", "mam-archive-out-11");

        final var actualUuids = reopened.service.rows.values().stream()
                .map(Message::getUuid)
                .collect(java.util.stream.Collectors.toSet());

        assertEquals("MAM replay must not publish additional rows", 0, reopened.service.writes);
        assertEquals("Exactly two logical messages must remain", 2, reopened.service.rows.size());
        assertEquals(expectedUuids, actualUuids);
        assertNull(reopened.f.room.getMucRecoveryState());

        final Message restoredIncoming = reopened.service.rows.values().stream()
                .filter(m -> incoming.getUuid().equals(m.getUuid()))
                .findFirst().orElseThrow();

        final Message restoredOutgoing = reopened.service.rows.values().stream()
                .filter(m -> sent.getUuid().equals(m.getUuid()))
                .findFirst().orElseThrow();

        assertEquals("synthetic 10", restoredIncoming.getBody());
        assertEquals("room-sid-in", restoredIncoming.getRoomStanzaId());
        assertEquals("locally composed", restoredOutgoing.getBody());
        assertEquals("room-sid-out", restoredOutgoing.getRoomStanzaId());
    }

    private static im.conversations.android.xmpp.model.stanza.Message archiveReplay(
            MamTestHarness h, int page, int n, String archiveUid,
            String roomSid, Jid sender, String body) {
        final var replay = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        replay.findChild("result", MAM).setAttribute("id", archiveUid);

        final var original = inner(replay);
        original.setFrom(sender);
        original.findChild("stanza-id", Namespace.STANZA_IDS)
                .setAttribute("id", roomSid);
        original.findChild("body").setContent(body);

        return replay;
    }

    private static Message live(MamTestHarness h, int n) {
        h.parser.accept(h.live(n, h.floorTime + n * 1000L));
        final Message row = h.service.rows.get("archive-" + n);
        assertNotNull(row);
        return row;
    }

    private static im.conversations.android.xmpp.model.stanza.Message inner(
            im.conversations.android.xmpp.model.stanza.Message replay) {
        return ((Forwarded) replay.findChild("result", MAM).findChild("forwarded", Namespace.FORWARD)).getMessage();
    }
}
