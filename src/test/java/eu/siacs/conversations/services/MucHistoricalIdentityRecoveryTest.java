package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.MessageParser;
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
        assertNotNull(h.f.room.getMucRecoveryState());
        assertNull(stored.getRoomStanzaId());
        assertEquals(1, h.service.writes);
        assertFalse(h.service.rows.containsKey("archive-10"));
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
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("reason=MUC_ID_LEGACY_PROOF_MISSING"));
            assertTrue(report.contains("rejection=LEGACY_SERVER_ID_WITHOUT_CLIENT_MATCH"
                    + " local_room=UNPROVEN server_id_provenance=AMBIGUOUS client_match=false"));
            assertFalse(report.contains("private-client-id"));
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
            assertTrue(MamDiagnostics.recoveryReport().contains(
                    sameNick ? "rejection=OCCUPANT_MISMATCH" : "rejection=SENDER_MISMATCH"));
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
        assertTrue(MamDiagnostics.recoveryReport().contains("collision=MULTIPLE_ROOM"));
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
    public void exactOccupantAndClientIdAlonePreserveTheLastConfirmedPage() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("private-occupant-value");
        final var replay = h.envelope(h.id(1), 10, h.floorTime + 10_000);
        final var original = inner(replay);
        original.setFrom(Jid.of("room@conference.example/renamed"));
        original.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "private-origin-value");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "private-occupant-value");
        original.addExtension(occupant);
        h.parser.accept(replay);
        h.finishMessages(1, true, 10, 10);

        final var persisted = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(persisted);
        assertEquals(1, persisted.progress(System.currentTimeMillis(), MAM).pages());
        assertEquals("archive-1", persisted.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(2, h.service.writes);
        assertNull(stored.getServerMsgId());
        assertNull(stored.getRoomStanzaId());

        final String report = MamDiagnostics.recoveryReport();
        assertTrue(report.contains("reason=MUC_ID_CLIENT_ONLY"));
        assertTrue(report.contains("issue=NO_LOCAL_SERVER_IDS in_archive=true in_room=true in_origin=true"));
        assertTrue(report.contains("nick_match=false in_occupant=true local_occupant=true occupant_match=true"));
        assertFalse(report.contains("private-occupant-value"));
        assertFalse(report.contains("private-origin-value"));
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
        h.result(0, 10);
        h.finishMessages(0, true, 10, 10);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(MamDiagnostics.recoveryReport().contains("reason=MUC_ID_MULTIPLE_CLIENT_MATCHES"));
        assertEquals(2, h.service.writes);
        assertNotEquals(first.getUuid(), second.getUuid());
        assertNull(first.getServerMsgId());
        assertNull(second.getServerMsgId());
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
        assertTrue(MamDiagnostics.recoveryReport().contains("reason=SQL_DUPLICATE_UPDATE"));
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
        final String report = MamDiagnostics.recoveryReport();
        assertTrue(report.contains("classification=DISTINCT proof=UNEQUAL_ROOM_STANZA_IDS"));
        assertTrue(report.contains("outcome=DISTINCT_PERSISTED"));
        assertFalse(report.contains("test-occupant"));
    }

    @Test
    public void unresolvedLegacyRowBeyondCandidateLimitKeepsCheckpoint() throws Exception {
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

        assertNull(h.service.rows.get("archive-14"));
        final var restored = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(restored);
        assertEquals("archive-1", restored.progress(System.currentTimeMillis(), MAM).after());
        assertTrue(MamDiagnostics.recoveryReport().contains("classification=UNRESOLVED proof=NONE"));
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
        assertTrue(MamDiagnostics.recoveryReport().contains("issue=MISSING_INCOMING_ROOM_ID"));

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
        assertTrue(MamDiagnostics.recoveryReport().contains("reason=OWNER_CHANGED"));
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
        assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_TARGET_UNKNOWN"));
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
