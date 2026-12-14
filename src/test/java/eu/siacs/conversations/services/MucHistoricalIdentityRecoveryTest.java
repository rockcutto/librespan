package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.MessageParser;
import eu.siacs.conversations.security.cryptolock.PublicationPrivacyTestSupport;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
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
import org.robolectric.RuntimeEnvironment;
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
    public void oobMessageWithClientOnlyIdentityDoesNotStopRecovery() throws Exception {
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
        // A file/OOB result is MESSAGE_TYPE, not a hard identity rejection.
        original.removeChild(original.findChild("body"));
        original.addChild("x", Namespace.OOB).addChild("url").setContent("https://example.test/file.dat");
        h.parser.accept(replay);
        h.finishMessages(1, true, 11, 11);
        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState());
    }

    @Test
    public void repeatedOobArchiveUidIsDeduplicatedAfterReconnect() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("private-occupant-value");
        // First OOB archive result is durably inserted, but the recovery stays open.
        h.parser.accept(oobReplay(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        assertNotNull(h.service.rows.get("archive-11"));

        // Reconnect and re-read the same archive UID: it must deduplicate, not insert again.
        final var reopened = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        reopened.service.advertiseOccupantId = true;
        reopened.join();
        final int rows = reopened.service.rows.size();
        reopened.parser.accept(oobReplay(reopened, 0, 11));
        reopened.finishMessages(0, true, 11, 11);
        assertEquals(0, reopened.service.writes);
        assertEquals(rows, reopened.service.rows.size());
    }

    private static im.conversations.android.xmpp.model.stanza.Message oobReplay(
            MamTestHarness h, int page, int n) {
        final var replay = h.envelope(h.id(page), n, h.floorTime + n * 1000L);
        final var original = inner(replay);
        original.setId("message-10");
        original.setFrom(Jid.of("room@conference.example/renamed"));
        original.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "private-origin-value");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "private-occupant-value");
        original.addExtension(occupant);
        original.removeChild(original.findChild("body"));
        original.addChild("x", Namespace.OOB).addChild("url").setContent("https://example.test/file.dat");
        return replay;
    }

    @Test
    public void ownReflectionWithWeakIdentityDoesNotStopRecovery() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var selfNick = h.f.room.getMucOptions().getSelf().getFullJid();
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("private-occupant-value");
        stored.setCounterpart(selfNick);
        h.service.modelProtectedCorrectionPayloads = true;
        h.service.correctionPayloads.put(stored.getUuid(), stored);
        h.service.correctionBodies.put(stored.getUuid(), "synthetic 10");
        stored.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        // Own reflection (MESSAGE_TYPE) with a client-only weak identity must not reject the page.
        final var replay = h.envelope(h.id(1), 11, h.floorTime + 10_000);
        final var original = inner(replay);
        original.setId("message-10");
        original.setFrom(selfNick);
        original.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "private-origin-value");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "private-occupant-value");
        original.addExtension(occupant);
        h.parser.accept(replay);
        h.finishMessages(1, true, 11, 11);
        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState());
    }

    @Test
    public void weakIdentityTextWithLocationPayloadIsLogicalDuplicate() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var stored = live(h, 10);
        stored.setServerMsgId(null);
        stored.setRoomStanzaId(null);
        stored.setOccupantId("private-occupant-value");
        stored.setType(Message.TYPE_TEXT);
        stored.setBody("geo:37.0,-122.0");
        // Model the resident as SCS-protected so its stored content can be verified.
        h.service.modelProtectedCorrectionPayloads = true;
        h.service.correctionPayloads.put(stored.getUuid(), stored);
        h.service.correctionBodies.put(stored.getUuid(), "geo:37.0,-122.0");
        stored.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        // Same sender, content and timestamp, but a client-only (weak) identity.
        final var replay = h.envelope(h.id(1), 11, h.floorTime + 10_000);
        final var original = inner(replay);
        original.setId("message-10");
        original.setFrom(Jid.of("room@conference.example/peer"));
        original.findChild("body").setContent("geo:37.0,-122.0");
        original.addChild("origin-id", Namespace.STANZA_IDS).setAttribute("id", "private-origin-value");
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "private-occupant-value");
        original.addExtension(occupant);
        h.parser.accept(replay);
        h.finishMessages(1, true, 11, 11);
        assertNull(MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState());
        assertNull("the weak duplicate must not be stored", h.service.rows.get("archive-11"));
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

    @Test
    public void latePersistedOriginalRetriesFromThePreviouslyCommittedCursor() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        assertEquals(0, h.service.protectedEditCalls);

        h.parser.accept(archivedEditOriginal(h, 1));
        final var target = h.service.rows.get("archive-10");
        assertNotNull(target);
        final int writes = h.service.writes;

        h.finishMessages(1, true, 11, 10);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);
        assertFalse(target.edited());

        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(archivedCorrection(h, 2, 11));
        h.parser.accept(archivedEditOriginal(h, 2));
        h.finishMessages(2, true, 11, 10);
        assertEquals(1, h.service.protectedEditCalls);
        assertEquals(writes, h.service.writes);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void lateConfirmationOfStoredOrderPermitsOneRetryWithoutClearingTheCursor() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var target = live(h, 10);
        target.setOccupantId("correction-occupant");
        target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        assertTrue(target.recordIncomingCorrection("message-11", null, 0, "room/archive-11"));
        h.service.incomingEditOutcome = IncomingMucEditResult.STORED_ORDER_UNKNOWN;
        h.parser.accept(archivedCorrection(h, 1, 12));

        // The harness substitutes publication. Simulate the durable metadata update made by a later result.
        assertEquals(IncomingMucEditResult.METADATA_CONFIRMED, target.prepareIncomingCorrection(
                "message-11", "archive-11", h.floorTime + 11_000, "room/archive-11", true));
        h.service.incomingEditOutcome = IncomingMucEditResult.METADATA_CONFIRMED;
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, true, 12, 11);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);

        // Even if the retried page still cannot apply the revision, it owns no second correction retry.
        final int scheduled = h.service.mamRecoveryTasks.size();
        h.service.incomingEditOutcome = IncomingMucEditResult.STORED_ORDER_UNKNOWN;
        h.parser.accept(archivedCorrection(h, 2, 12));
        h.finishMessages(2, true, 12, 12);
        assertEquals(scheduled, h.service.mamRecoveryTasks.size());
        assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
    }

    @Test
    public void noCorrectionRetryWithoutTheDependencyOrWithAnUnstableFin() throws Exception {
        for (boolean storedTarget : new boolean[]{false, true}) {
            final var h = correctionRecoveryWithCheckpoint();
            h.parser.accept(archivedCorrection(h, 1, 11));
            if (storedTarget) live(h, 10);
            final int scheduled = h.service.mamRecoveryTasks.size();
            if (storedTarget) {
                h.finishUnstable(1, "archive-11", "archive-11");
            } else {
                h.finishMessages(1, true, 11, 11);
            }
            assertEquals(scheduled, h.service.mamRecoveryTasks.size());
            assertEquals(2, h.service.mamRequests.size());
            assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
        }
    }

    @Test
    public void readyCorrectionDoesNotRetryAPageWithAnUnrelatedWriteFailure() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.parser.accept(archivedEditOriginal(h, 1));
        assertNotNull(h.service.rows.get("archive-10"));
        h.service.failureAt = h.service.calls + 1;
        h.result(1, 12);
        assertEquals(1, h.service.failures);

        final int scheduled = h.service.mamRecoveryTasks.size();
        h.finishMessages(1, true, 11, 12);
        assertEquals(scheduled, h.service.mamRecoveryTasks.size());
        assertEquals(2, h.service.mamRequests.size());
        assertPreviousCorrectionCheckpoint(h);
    }

    @Test
    public void twoLateOriginalsWithTheSameClientIdKeepTheCorrectionBlocked() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.parser.accept(archivedEditOriginal(h, 1));
        final var sameAuthor = reusedClientId(h, 1, 9);
        inner(sameAuthor).getExtension(OccupantId.class).setAttribute("id", "correction-occupant");
        h.parser.accept(sameAuthor);
        final var first = h.service.rows.get("archive-10");
        final var second = h.service.rows.get("archive-9");
        assertNotNull(first);
        assertNotNull(second);
        assertNotEquals(first.getUuid(), second.getUuid());

        final int scheduled = h.service.mamRecoveryTasks.size();
        h.finishMessages(1, true, 11, 9);
        assertEquals(scheduled, h.service.mamRecoveryTasks.size());
        assertEquals(2, h.service.mamRequests.size());
        assertPreviousCorrectionCheckpoint(h);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("event=EDIT_DEPENDENCY_AMBIGUOUS_TARGET"));
        }
    }

    @Test
    public void privacyChangeDuringDependencyReadPreventsCorrectionRetry() throws Exception {
        PublicationPrivacyTestSupport.restoreIfSuspended();
        try {
            final var h = correctionRecoveryWithCheckpoint();
            h.parser.accept(archivedCorrection(h, 1, 11));
            h.parser.accept(archivedEditOriginal(h, 1));
            assertNotNull(h.service.rows.get("archive-10"));
            final long originalGeneration = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
            final var read = new AtomicBoolean();
            h.service.afterPersistedCheck = () -> {
                read.set(true);
                changePublicationGeneration();
            };

            final int scheduled = h.service.mamRecoveryTasks.size();
            h.finishMessages(1, true, 11, 10);
            assertTrue(read.get());
            assertFalse(SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(originalGeneration));
            assertEquals(scheduled, h.service.mamRecoveryTasks.size());
            assertEquals(2, h.service.mamRequests.size());
            assertPreviousCorrectionCheckpoint(h);
        } finally {
            PublicationPrivacyTestSupport.restoreIfSuspended();
        }
    }

    @Test
    public void privacyChangeAfterStagingDoesNotAdoptTheNewGeneration() throws Exception {
        PublicationPrivacyTestSupport.restoreIfSuspended();
        try {
            final var h = correctionRecoveryWithCheckpoint();
            h.service.modelProtectedCorrectionPayloads = true;
            final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
            final var sender = Jid.of("room@conference.example/peer");
            final var edit = new Message(h.f.room, "correction", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
            edit.setCounterpart(sender);
            edit.setOccupantId("correction-occupant");
            final var identity = new MessageArchiveService.CorrectionReplayIdentity(sender, "message-10",
                    h.floorTime + 11_000, "archive-11", edit.getOccupantId(), null);
            h.service.afterCorrectionStaging = () -> changePublicationGeneration();
            final var admission = h.query(1).awaitCorrectionDependency(
                    "archive-11", identity, edit, null, null, () -> true);

            assertFalse(SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation));
            assertEquals(MessageArchiveService.CorrectionAdmission.NOT_DURABLE, admission);
            final var persisted = h.service.pendingCorrections.get("archive-11");
            assertNotNull(persisted);
            assertTrue(h.service.correctionBodies.containsKey(persisted.payloadUuid()));
            h.finish(1, true, null, null);
            assertEquals(2, h.service.mamRequests.size());
            assertPreviousCorrectionCheckpoint(h);
        } finally {
            PublicationPrivacyTestSupport.restoreIfSuspended();
        }
    }

    @Test
    public void correctionLookupCannotImportEvidenceAfterPrivacyChanges() throws Exception {
        PublicationPrivacyTestSupport.restoreIfSuspended();
        try {
            final var h = correctionRecoveryWithCheckpoint();
            retryFromUiAfterBlockedCorrection(h, 11);
            assertEquals("archive-11", h.cursor(3, "before"));
            changePublicationGeneration();
            h.parser.accept(archivedEditOriginal(h, 3));
            h.finishMessages(3, true, 10, 10);

            assertNull(h.service.rows.get("archive-10"));
            assertEquals(4, h.service.mamRequests.size());
            assertPreviousCorrectionCheckpoint(h);
        } finally {
            PublicationPrivacyTestSupport.restoreIfSuspended();
        }
    }

    @Test
    public void privacyChangeAfterCorrectionReplayFinPreventsCheckpointWrite() throws Exception {
        PublicationPrivacyTestSupport.restoreIfSuspended();
        try {
            final var h = correctionRecoveryWithCheckpoint();
            receiveCorrectionBeforeItsOriginal(h, 1);
            assertCorrectionRetryStartsAtPreviousCheckpoint(h);
            h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
            h.parser.accept(archivedCorrection(h, 2, 11));
            assertEquals(1, h.service.protectedEditCalls);
            h.service.holdRecoveryWrites = true;
            h.finishMessages(2, true, 11, 11);
            assertEquals(1, h.service.heldRecoveryWrites.size());

            changePublicationGeneration();
            h.service.heldRecoveryWrites.remove(0).run();
            h.drain();
            assertPreviousCorrectionCheckpoint(h);
        } finally {
            PublicationPrivacyTestSupport.restoreIfSuspended();
        }
    }

    @Test
    public void privacyChangeAndLateFinPreserveRecordedMissingCorrectionDiagnostic() throws Exception {
        PublicationPrivacyTestSupport.restoreIfSuspended();
        try {
            final var h = correctionRecoveryWithCheckpoint();
            receiveCorrectionBeforeItsOriginal(h, 1);
            assertCorrectionRetryStartsAtPreviousCheckpoint(h);
            h.result(2, 13);
            assertNotNull(h.service.rows.get("archive-13"));

            h.finishMessages(2, true, 13, 13);
            changePublicationGeneration();
            // A second FIN from the old generation cannot replace the already reported stop.
            h.finishMessages(2, true, 13, 13);
            assertPreviousCorrectionCheckpoint(h);
            assertEquals(3, h.service.mamRequests.size());
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                final String report = MamDiagnostics.recoveryReport();
                assertTrue(report, report.contains("event=STOP reason=EDIT_REPLAY_INCOMPLETE complete=false"));
            }
        } finally {
            PublicationPrivacyTestSupport.restoreIfSuspended();
        }
    }

    private static void changePublicationGeneration() {
        SecureContentCryptoSessionRuntimeV1.suspendForPrivacy(RuntimeEnvironment.getApplication());
        PublicationPrivacyTestSupport.restoreIfSuspended();
    }

    @Test
    public void omittedCorrectionPreventsBothCursorAdvanceAndRecoveryCompletion() throws Exception {
        for (boolean complete : new boolean[]{false, true}) {
            final var h = correctionRecoveryWithCheckpoint();
            receiveCorrectionBeforeItsOriginal(h, 1);
            assertCorrectionRetryStartsAtPreviousCheckpoint(h);

            h.result(2, 13);
            final var response = MamTestHarness.fin(complete, "archive-13", "archive-13");
            response.findChild("fin", MAM).setAttribute("stable", "true");
            h.service.mamCallbacks.get(2).accept(response);
            h.drain();

            assertEquals(0, h.service.protectedEditCalls);
            assertEquals(3, h.service.mamRequests.size());
            assertPreviousCorrectionCheckpoint(h);
        }
    }

    @Test
    public void persistedCorrectionUidBlocksAFreshFinAfterProcessRestart() throws Exception {
        for (boolean complete : new boolean[]{false, true}) {
            final var h = correctionRecoveryWithCheckpoint();
            h.parser.accept(archivedCorrection(h, 1, 11));
            h.finishMessages(1, false, 11, 11);
            assertTrue(h.service.pendingCorrections.containsKey("archive-11"));
            final var restarted = restoreCorrectionRecovery(h);
            restarted.join();
            assertEquals("archive-1", restarted.cursor(0, "after"));
            restarted.result(0, 13);
            restarted.finishMessages(0, complete, 13, 13);
            assertPreviousCorrectionCheckpoint(restarted);
            assertTrue(restarted.service.pendingCorrections.containsKey("archive-11"));
            assertEquals(1, restarted.service.mamRequests.size());
        }
    }

    @Test
    public void unsupportedOutOfBandCorrectionRejectsThePageWithoutCreatingAnObligation() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var correction = archivedCorrection(h, 1, 11);
        final String url = "https://example.test/file.zip";
        inner(correction).findChild("body").setContent(url);
        final var oob = new im.conversations.android.xmpp.model.oob.OutOfBandData();
        oob.addChild("url").setContent(url);
        inner(correction).addExtension(oob);
        h.parser.accept(correction);
        h.finishMessages(1, true, 11, 11);
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertTrue(h.service.correctionPayloads.isEmpty());
        assertPreviousCorrectionCheckpoint(h);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_PAYLOAD_UNSUPPORTED"));
        }
    }

    @Test
    public void nicknameAloneCannotCreateADurableCorrectionObligation() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var correction = archivedCorrection(h, 1, 11);
        inner(correction).removeChild(inner(correction).getExtension(OccupantId.class));
        h.parser.accept(correction);
        h.finishMessages(1, true, 11, 11);
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertPreviousCorrectionCheckpoint(h);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_AUTHOR_UNVERIFIED"));
        }
    }

    @Test
    public void archivedBareAuthorCanEstablishAnObligationWithoutOccupantId() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var correction = archivedCorrection(h, 1, 11);
        inner(correction).removeChild(inner(correction).getExtension(OccupantId.class));
        inner(correction).addChild("x", Namespace.MUC_USER).addChild("item", Namespace.MUC_USER)
                .setAttribute("jid", "author@example.test/device");
        h.parser.accept(correction);
        h.finishMessages(1, true, 11, 11);
        final var obligation = h.service.pendingCorrections.get("archive-11");
        assertNotNull(obligation);
        assertEquals(Jid.of("author@example.test"), obligation.realSender());
        assertNull(obligation.occupantId());
        assertPreviousCorrectionCheckpoint(h);
    }

    @Test
    public void verifiedReplayAppliesPlaintextCorrectionAfterTheStoreWasUnavailable() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        assertTrue(h.service.pendingCorrections.containsKey("archive-11"));
        assertTrue(h.service.correctionPayloads.isEmpty());
        final var restarted = restoreCorrectionRecovery(h);
        restarted.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        restarted.join();
        restarted.parser.accept(archivedEditOriginal(restarted, 0));
        restarted.parser.accept(archivedCorrection(restarted, 0, 11, h.floorTime + 11_000));
        restarted.finishMessages(0, true, 10, 11);
        assertEquals(1, restarted.service.protectedEditCalls);
        assertTrue(restarted.service.pendingCorrections.isEmpty());
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void obligationSettledAfterTheQueryLoadedItStillAcknowledgesTheSameCorrection() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        final var restarted = restoreCorrectionRecovery(h);
        restarted.join();
        final var pending = restarted.service.pendingCorrections.remove("archive-11");
        assertNotNull(pending);
        restarted.service.settledCorrections.put(pending.uid(), pending);
        restarted.parser.accept(archivedCorrection(restarted, 0, 11, h.floorTime + 11_000));
        restarted.finishMessages(0, true, 11, 11);
        assertEquals(0, restarted.service.protectedEditCalls);
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void lookupNetworkRetryConsumesTheSameBudgetAsBothScanDirections() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var target = live(h, 10);
        target.setOccupantId("correction-occupant");
        target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        assertTrue(target.recordIncomingCorrection("message-15", null, 0, "room/archive-15"));
        h.service.incomingEditOutcome = IncomingMucEditResult.STORED_ORDER_UNKNOWN;
        retryFromUiAfterBlockedCorrection(h, 12);
        assertEquals("archive-12", h.cursor(3, "before"));

        retryAfterNetworkIdle(h);
        assertEquals("archive-12", h.cursor(4, "before"));
        for (int i = 0; i < 8; i++) {
            final int archiveId = 9 - i;
            h.result(4 + i, archiveId);
            h.finishMessages(4 + i, false, archiveId, archiveId);
        }
        assertEquals("archive-12", h.cursor(12, "after"));
        for (int i = 0; i < 7; i++) {
            final int archiveId = 21 + i;
            h.result(12 + i, archiveId);
            h.finishMessages(12 + i, false, archiveId, archiveId);
        }
        assertEquals(19, h.service.mamRequests.size());
        assertPreviousCorrectionCheckpoint(h);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_LOOKUP_LIMIT"));
        }
    }

    @Test
    public void checkpointTransactionRechecksObligationsAfterFin() throws Exception {
        final var blocked = correctionRecoveryWithCheckpoint();
        blocked.parser.accept(archivedCorrection(blocked, 1, 11));
        final var h = correctionRecoveryWithCheckpoint();
        h.service.holdRecoveryWrites = true;
        h.result(1, 13);
        h.finishMessages(1, true, 13, 13);
        assertEquals(1, h.service.heldRecoveryWrites.size());

        h.service.pendingCorrections.putAll(blocked.service.pendingCorrections);
        h.service.heldRecoveryWrites.remove(0).run();
        h.drain();
        assertPreviousCorrectionCheckpoint(h);
        assertEquals(1, h.service.pendingCorrections.size());
    }

    @Test
    public void manualRetryAfterRestartAppliesStagedCorrectionWithoutDownloadingItAgain() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        final var correction = archivedCorrection(h, 1, 11);
        final String body = "stored correction text";
        inner(correction).findChild("body").setContent(body);
        h.parser.accept(correction);
        h.finishMessages(1, false, 11, 11);
        assertEquals(1, h.service.correctionPayloads.size());
        assertNull(h.service.rows.get("archive-11"));

        final var restarted = restoreCorrectionRecovery(h);
        restarted.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        restarted.join();
        restarted.finish(0, true, null, null);
        assertPreviousCorrectionCheckpoint(restarted);

        assertTrue(restarted.service.retryMucHistoryRecovery(restarted.f.room));
        restarted.drain();
        assertEquals("archive-11", restarted.cursor(1, "before"));
        restarted.parser.accept(archivedEditOriginal(restarted, 1));
        restarted.finishMessages(1, true, 10, 10);
        assertEquals(body, restarted.service.appliedCorrectionBody);
        assertTrue(restarted.service.pendingCorrections.isEmpty());
        assertEquals("archive-1", restarted.cursor(2, "after"));
        restarted.result(2, 13);
        restarted.finishMessages(2, true, 13, 13);
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void manualRetryConfirmsStoredOrderAndSettlesStagedOlderCorrection() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final var target = live(h, 10);
        target.setOccupantId("correction-occupant");
        target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        assertTrue(target.recordIncomingCorrection("message-15", null, 0, "room/archive-15"));
        h.service.modelProtectedCorrectionPayloads = true;
        h.service.incomingEditOutcome = IncomingMucEditResult.STORED_ORDER_UNKNOWN;
        h.parser.accept(archivedCorrection(h, 1, 12));
        h.finishMessages(1, true, 12, 12);

        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertEquals("archive-12", h.cursor(2, "before"));
        h.finish(2, true, null, null);
        assertEquals("archive-12", h.cursor(3, "after"));
        h.service.modelArchivedEditConfirmation = true;
        h.service.incomingEditOutcome = IncomingMucEditResult.SUPERSEDED;
        final var conflicting = archivedCorrection(h, 3, 15);
        conflicting.findChild("result", MAM).setAttribute("id", "unrelated-revision-uid");
        inner(conflicting).getExtension(OccupantId.class).setAttribute("id", "different-occupant");
        h.parser.accept(conflicting);
        assertEquals(0, h.service.archivedEditConfirmations);
        assertEquals(0L, target.latestCorrectionArchiveTime());

        h.parser.accept(archivedCorrection(h, 3, 15));
        h.finish(3, true, "unrelated-revision-uid", "archive-15");
        assertEquals(h.floorTime + 15_000, target.latestCorrectionArchiveTime());
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertEquals("archive-1", h.cursor(4, "after"));
        h.result(4, 16);
        h.finishMessages(4, true, 16, 16);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void alreadySettledCorrectionIsRecognizedAfterRestartBeforeCheckpoint() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        receiveCorrectionBeforeItsOriginal(h, 1);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);
        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(archivedCorrection(h, 2, 11));
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertTrue(h.service.settledCorrections.containsKey("archive-11"));

        final var restarted = restoreCorrectionRecovery(h);
        restarted.service.incomingEditOutcome = IncomingMucEditResult.RETRYABLE_FAILURE;
        restarted.join();
        restarted.parser.accept(archivedCorrection(restarted, 0, 11, h.floorTime + 11_000));
        assertEquals(0, restarted.service.protectedEditCalls);
        restarted.finishMessages(0, true, 11, 11);
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void settlementAfterQueryStartedIsAcknowledgedWithoutPersistenceFailure() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        final var restarted = restoreCorrectionRecovery(h);
        restarted.join();
        final var correction = restarted.service.pendingCorrections.remove("archive-11");
        assertNotNull(correction);
        restarted.service.settledCorrections.put(correction.uid(), correction);

        restarted.parser.accept(archivedCorrection(restarted, 0, 11, h.floorTime + 11_000));
        restarted.finishMessages(0, true, 11, 11);
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(0, restarted.service.protectedEditCalls);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertFalse(MamDiagnostics.recoveryReport().contains("reason=EDIT_NOT_DURABLE"));
        }
    }

    @Test
    public void archiveReplayCannotReuseTheSameUidWithDifferentAuthorProof() throws Exception {
        for (boolean changeOccupant : new boolean[]{false, true}) {
            final var h = correctionRecoveryWithCheckpoint();
            final var initial = archivedCorrection(h, 1, 11);
            inner(initial).addChild("x", Namespace.MUC_USER).addChild("item", Namespace.MUC_USER)
                    .setAttribute("jid", "author@example.test");
            h.parser.accept(initial);
            h.finishMessages(1, false, 11, 11);
            final var restarted = restoreCorrectionRecovery(h);
            restarted.join();
            final var replay = archivedCorrection(restarted, 0, 11, h.floorTime + 11_000);
            inner(replay).addChild("x", Namespace.MUC_USER).addChild("item", Namespace.MUC_USER)
                    .setAttribute("jid", changeOccupant ? "author@example.test" : "other@example.test");
            if (changeOccupant) inner(replay).getExtension(OccupantId.class).setAttribute("id", "different");
            restarted.parser.accept(replay);
            restarted.finishMessages(0, true, 11, 11);
            assertPreviousCorrectionCheckpoint(restarted);
            assertEquals(0, restarted.service.protectedEditCalls);
            assertTrue(restarted.service.pendingCorrections.containsKey("archive-11"));
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                assertTrue(MamDiagnostics.recoveryReport().contains("reason=EDIT_EVIDENCE_CONFLICT"));
            }
        }
    }

    @Test
    public void moderationSettlesBeforeContentRetirementAndRetriesAFailedRetirement() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        final var correction = h.service.pendingCorrections.get("archive-11");
        h.service.moderations.put("archive-11", new eu.siacs.conversations.persistance.DatabaseBackend.Moderation(
                "moderator", null, h.floorTime + 12_000));
        h.service.failCorrectionRetirement = true;
        assertTrue(h.service.applyStoredMamCorrection(h.f.room, correction, () -> true));
        assertTrue(h.service.withdrawnCorrections.containsKey(correction.uid()));
        assertTrue(h.service.correctionPayloads.containsKey(correction.payloadUuid()));
        assertEquals(0, h.service.protectedEditCalls);

        final var restarted = restoreCorrectionRecovery(h);
        restarted.join();
        assertFalse(restarted.service.correctionBodies.containsKey(correction.payloadUuid()));
        assertFalse(restarted.service.correctionPayloads.containsKey(correction.payloadUuid()));
        restarted.parser.accept(archivedCorrection(restarted, 0, 11, h.floorTime + 11_000));
        restarted.finishMessages(0, true, 11, 11);
        assertNull(restarted.f.room.getMucRecoveryState());
    }

    @Test
    public void hiddenCorrectionRetractionRequiresTheArchivedOccupantEvidence() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, false, 11, 11);
        final var correction = h.service.pendingCorrections.get("archive-11");
        final var wrong = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "wrong", correction.roomStanzaId(), correction.sender().toString(), "another-occupant", h.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(wrong));
        assertFalse(h.service.applyStoredMamCorrection(h.f.room, correction, () -> true));
        assertTrue(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        final var valid = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "valid", correction.roomStanzaId(), correction.sender().toString(), correction.occupantId(), h.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(wrong, valid));
        assertTrue(h.service.applyStoredMamCorrection(h.f.room, correction, () -> true));
        assertFalse(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        assertFalse(h.service.correctionPayloads.containsKey(correction.payloadUuid()));
        assertTrue(h.service.withdrawnCorrections.containsKey(correction.uid()));
        assertEquals(0, h.service.protectedEditCalls);
    }

    @Test
    public void nonAnonymousRoomWithoutOccupantIdsRetiresHiddenCorrectionByFullJid() throws Exception {
        final var h = stageCorrectionWithArchivedRealAuthor(true);
        final var correction = h.service.pendingCorrections.get("archive-11");
        final var room = h.f.room;
        final var wrong = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "wrong", correction.roomStanzaId(), "room@conference.example/someone",
                null, h.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(wrong));
        assertFalse(h.service.applyStoredMamCorrection(room, correction, () -> true));
        assertTrue(h.service.correctionBodies.containsKey(correction.payloadUuid()));

        final var valid = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "valid", correction.roomStanzaId(), correction.sender().toString(), null, h.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(valid));
        assertTrue(h.service.applyStoredMamCorrection(room, correction, () -> true));
        assertTrue(h.service.withdrawnCorrections.containsKey(correction.uid()));
        assertFalse(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        assertEquals(0, h.service.protectedEditCalls);
    }

    @Test
    public void anonymousRoomWithoutOccupantIdsLeavesFullJidRetractionUnverified() throws Exception {
        final var h = stageCorrectionWithArchivedRealAuthor(false);
        final var correction = h.service.pendingCorrections.get("archive-11");
        final var request = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "unverified", correction.roomStanzaId(), correction.sender().toString(), null, h.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(request));

        assertFalse(h.service.applyStoredMamCorrection(h.f.room, correction, () -> true));
        assertTrue(h.service.pendingCorrections.containsKey(correction.uid()));
        assertFalse(h.service.withdrawnCorrections.containsKey(correction.uid()));
        assertTrue(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        assertEquals(0, h.service.protectedEditCalls);
    }

    @Test
    public void replaySettlesAWithdrawnCorrectionBeforeItCanChangeTheLateOriginal() throws Exception {
        final var staged = stageCorrectionWithArchivedRealAuthor(true);
        final var correction = staged.service.pendingCorrections.get("archive-11");
        final var h = restoreCorrectionRecovery(staged);
        h.service.advertiseOccupantId = false;
        h.service.advertiseNonAnonymous = true;
        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.join();
        final var original = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        setArchiveAuthorJid(original, "author@example.test");
        h.parser.accept(original);
        assertNotNull(h.service.rows.get("archive-10"));

        final var request = new eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction(
                "valid", correction.roomStanzaId(), correction.sender().toString(), null, staged.floorTime + 12_000);
        h.service.pendingCorrectionRetractions.put(correction.roomStanzaId(), java.util.List.of(request));
        final var replay = archivedCorrection(h, 0, 11, correction.archiveTime());
        inner(replay).removeChild(inner(replay).getExtension(OccupantId.class));
        setArchiveAuthorJid(replay, "author@example.test");
        h.parser.accept(replay);
        h.finishMessages(0, true, 10, 11);

        assertEquals(0, h.service.protectedEditCalls);
        assertTrue(h.service.withdrawnCorrections.containsKey(correction.uid()));
        assertFalse(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        assertNull(h.f.room.getMucRecoveryState());
    }

    private static MamTestHarness stageCorrectionWithArchivedRealAuthor(boolean nonAnonymous) throws Exception {
        final var h = correctionRecoveryWithCheckpoint(false, nonAnonymous);
        assertEquals(nonAnonymous, h.f.room.getMucOptions().nonanonymous());
        assertFalse(h.f.room.getMucOptions().occupantId());
        h.service.modelProtectedCorrectionPayloads = true;
        final var envelope = archivedCorrection(h, 1, 11);
        final var original = inner(envelope);
        original.removeChild(original.getExtension(OccupantId.class));
        setArchiveAuthorJid(envelope, "author@example.test");
        h.parser.accept(envelope);
        h.finishMessages(1, false, 11, 11);
        final var correction = h.service.pendingCorrections.get("archive-11");
        assertNotNull(correction);
        assertNull(correction.occupantId());
        assertEquals(Jid.of("author@example.test"), correction.realSender());
        assertTrue(h.service.correctionBodies.containsKey(correction.payloadUuid()));
        return h;
    }

    @Test
    public void emptyAndMissingCorrectionBodiesAreIneligibleForStaging() throws Exception {
        final var h = new MamTestHarness();
        final var empty = new Message(h.f.room, "", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        final var missing = new Message(h.f.room, "", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED) {
            @Override public synchronized String getBody() { return null; }
        };
        assertFalse(XmppConnectionService.canStageMamCorrection(empty));
        assertFalse(XmppConnectionService.canStageMamCorrection(missing));
    }

    @Test
    public void retentionRetiresOnlyCorrectionsStrictlyBelowThePolicyFloor() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.parser.accept(archivedCorrection(h, 1, 12));
        h.finishMessages(1, false, 11, 12);
        final var expired = h.service.pendingCorrections.get("archive-11");
        assertNotNull(expired);
        assertTrue(h.service.correctionBodies.containsKey(expired.payloadUuid()));
        h.service.expireMamCorrectionPayloads(h.f.room, h.floorTime + 12_000, () -> true);
        assertFalse(h.service.correctionBodies.containsKey(expired.payloadUuid()));
        assertFalse(h.service.pendingCorrections.containsKey(expired.uid()));
        assertTrue(h.service.pendingCorrections.containsKey("archive-12"));
        assertFalse(h.service.settledCorrections.containsKey(expired.uid()));
        assertPreviousCorrectionCheckpoint(h);
    }

    @Test
    public void expiredCorrectionStopsBlockingTheFirstRecoveryAfterRestart() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.finishMessages(1, true, 11, 11);
        final var correction = h.service.pendingCorrections.get("archive-11");
        assertNotNull(correction);
        assertEquals(1, h.f.room.getMucCorrectionsWaitingForOriginal());
        assertPreviousCorrectionCheckpoint(h);

        final var reopened = restoreCorrectionRecovery(h);
        reopened.service.archiveRetentionSeconds = 60;
        reopened.service.archiveWallTime = () -> h.floorTime + 80_000;
        reopened.join();
        assertEquals(0, reopened.f.room.getMucCorrectionsWaitingForOriginal());
        assertFalse(reopened.service.pendingCorrections.containsKey(correction.uid()));
        assertFalse(reopened.service.correctionBodies.containsKey(correction.payloadUuid()));
        reopened.parser.accept(reopened.envelope(reopened.id(0), 25, h.floorTime + 25_000));
        reopened.finishMessages(0, true, 25, 25);
        assertNull(reopened.f.room.getMucRecoveryState());
    }

    @Test
    public void correctionBelowPolicyFloorDoesNotChangePersistedOriginal() throws Exception {
        final var h = correctionRecoveryWithRetention();
        final var original = live(h, 10);
        original.setOccupantId("correction-occupant");
        final long floor = h.query(0).getMucRetentionFloor();
        h.parser.accept(archivedCorrection(h, 0, 11, floor - 1));
        h.finishMessages(0, true, 11, 11);

        assertEquals("synthetic 10", original.getBody());
        assertFalse(original.edited());
        assertEquals(0, h.service.protectedEditCalls);
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void correctionBelowPolicyFloorWithoutOriginalDoesNotCreateObligation() throws Exception {
        final var h = correctionRecoveryWithRetention();
        final long floor = h.query(0).getMucRetentionFloor();
        h.parser.accept(archivedCorrection(h, 0, 11, floor - 1));
        h.finishMessages(0, true, 11, 11);

        assertTrue(h.service.pendingCorrections.isEmpty());
        assertTrue(h.service.correctionPayloads.isEmpty());
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void correctionAtPolicyFloorUsesNormalDependencyAdmission() throws Exception {
        final var h = correctionRecoveryWithRetention();
        final long floor = h.query(0).getMucRetentionFloor();
        h.parser.accept(archivedCorrection(h, 0, 11, floor));
        h.finishMessages(0, true, 11, 11);

        assertEquals(floor, h.service.pendingCorrections.get("archive-11").archiveTime());
        assertNotNull(h.f.room.getMucRecoveryState());
    }

    private static MamTestHarness correctionRecoveryWithRetention() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = true;
        h.service.archiveRetentionSeconds = 60;
        h.service.archiveWallTime = () -> h.floorTime + 60_000;
        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.join();
        assertEquals(h.floorTime, h.query(0).getMucRetentionFloor());
        return h;
    }

    @Test
    public void lookupRejectsConflictingAuthorAndFindsRenamedOriginalByMamUid() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.service.modelProtectedCorrectionPayloads = true;
        final var correction = archivedCorrection(h, 1, 11);
        setArchiveAuthorJid(correction, "author@example.test");
        h.parser.accept(correction);
        h.finishMessages(1, false, 11, 11);
        assertTrue(h.service.pendingCorrections.containsKey("archive-11"));
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertEquals("archive-11", h.cursor(2, "before"));

        final var wrong = archivedEditOriginal(h, 2);
        inner(wrong).getExtension(OccupantId.class).setAttribute("id", "impostor");
        setArchiveAuthorJid(wrong, "author@example.test");
        h.parser.accept(wrong);
        assertNull(h.service.rows.get("archive-10"));

        final var wrongBareJid = archivedEditOriginal(h, 2);
        wrongBareJid.findChild("result", MAM).setAttribute("id", "conflicting-bare-jid");
        setArchiveAuthorJid(wrongBareJid, "someone-else@example.test");
        h.parser.accept(wrongBareJid);
        assertNull(h.service.rows.get("conflicting-bare-jid"));

        final var original = archivedEditOriginal(h, 2);
        original.findChild("result", MAM).setAttribute("id", "renamed-original-uid");
        inner(original).setFrom(Jid.of("room@conference.example/previous-nickname"));
        inner(original).removeChild(inner(original).findChild("stanza-id", Namespace.STANZA_IDS));
        setArchiveAuthorJid(original, "author@example.test/previous-device");
        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(original);
        h.finish(2, true, "archive-10", "renamed-original-uid");

        final var stored = h.service.rows.get("renamed-original-uid");
        assertNotNull(stored);
        assertNull(stored.getRoomStanzaId());
        assertEquals("renamed-original-uid", stored.getMucMamArchiveUid());
        assertEquals(1, h.service.protectedEditCalls);
        assertTrue(h.service.pendingCorrections.isEmpty());
        assertEquals("archive-1", h.cursor(3, "after"));
    }

    private static void setArchiveAuthorJid(im.conversations.android.xmpp.model.stanza.Message archive, String author) {
        inner(archive).addChild("x", Namespace.MUC_USER).addChild("item", Namespace.MUC_USER)
                .setAttribute("jid", author);
    }

    private static MamTestHarness restoreCorrectionRecovery(MamTestHarness h) throws Exception {
        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.service.advertiseOccupantId = true;
        restarted.service.pendingCorrections.putAll(h.service.pendingCorrections);
        restarted.service.settledCorrections.putAll(h.service.settledCorrections);
        restarted.service.withdrawnCorrections.putAll(h.service.withdrawnCorrections);
        restarted.service.modelProtectedCorrectionPayloads = h.service.modelProtectedCorrectionPayloads;
        restarted.service.correctionPayloads.putAll(h.service.correctionPayloads);
        restarted.service.correctionBodies.putAll(h.service.correctionBodies);
        return restarted;
    }

    @Test
    public void reusedArchiveUidCannotConfirmADifferentStanza() throws Exception {
        for (boolean correction : new boolean[]{false, true}) {
            final var h = correctionRecoveryWithCheckpoint();
            receiveCorrectionBeforeItsOriginal(h, 1);
            assertCorrectionRetryStartsAtPreviousCheckpoint(h);

            final var replacement = h.envelope(h.id(2), 11, h.floorTime + 11_000);
            if (correction) inner(replacement).addExtension(new Replace("message-1"));
            h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
            h.parser.accept(replacement);
            h.finishMessages(2, true, 11, 11);

            assertEquals(0, h.service.protectedEditCalls);
            assertNull(h.service.rows.get("archive-11"));
            assertPreviousCorrectionCheckpoint(h);
        }
    }

    @Test
    public void confirmingOnlyOneOfTwoBlockedCorrectionsCannotFinishRecovery() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        h.parser.accept(archivedCorrection(h, 1, 11));
        h.parser.accept(archivedCorrection(h, 1, 12));
        h.parser.accept(archivedEditOriginal(h, 1));
        h.finishMessages(1, false, 11, 10);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);

        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(archivedCorrection(h, 2, 11));
        h.finishMessages(2, true, 11, 11);

        assertEquals(1, h.service.protectedEditCalls);
        assertPreviousCorrectionCheckpoint(h);
    }

    @Test
    public void correctionObligationsSurviveATimeoutOfTheReplay() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        receiveCorrectionBeforeItsOriginal(h, 1);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);
        retryAfterNetworkIdle(h);
        assertEquals("archive-1", h.cursor(3, "after"));

        h.result(3, 13);
        h.finishMessages(3, true, 13, 13);

        assertEquals(0, h.service.protectedEditCalls);
        assertPreviousCorrectionCheckpoint(h);
    }

    @Test
    public void rejectedReplayCursorKeepsTheCheckpointAndStopsThePass() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        receiveCorrectionBeforeItsOriginal(h, 1);
        assertCorrectionRetryStartsAtPreviousCheckpoint(h);

        h.service.mamCallbacks.get(2).accept(MamTestHarness.itemNotFound());
        h.drain();

        assertEquals(3, h.service.mamRequests.size());
        assertPreviousCorrectionCheckpoint(h);
        assertFalse(h.f.room.getMucRecoveryState().rejectedCursors(MAM).contains("archive-1"));
    }

    @Test
    public void correctionRetryHasItsOwnAttemptAfterBothNetworkRetries() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        retryAfterNetworkIdle(h);
        retryAfterNetworkIdle(h);
        assertEquals("archive-1", h.cursor(3, "after"));

        receiveCorrectionBeforeItsOriginal(h, 3);
        assertPreviousCorrectionCheckpoint(h);
        assertEquals(4, h.service.mamRequests.size());
        runLastRecoveryTimer(h);
        assertEquals("archive-1", h.cursor(4, "after"));

        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(archivedCorrection(h, 4, 11));
        h.finishMessages(4, true, 11, 11);

        assertEquals(1, h.service.protectedEditCalls);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void manualRecoveryFindsAnOlderOriginalAndReplaysTheBlockedPage() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final int segments = h.f.room.mucArchiveSegmentCount();
        retryFromUiAfterBlockedCorrection(h, 11);
        assertEquals("archive-11", h.cursor(3, "before"));

        h.result(3, 9);
        h.parser.accept(archivedEditOriginal(h, 3));
        h.finishMessages(3, false, 9, 10);

        assertPreviousCorrectionCheckpoint(h);
        assertEquals(segments, h.f.room.mucArchiveSegmentCount());
        assertEquals("archive-1", h.cursor(4, "after"));
        assertNull(h.service.rows.get("archive-9"));
        assertTrue(h.service.rows.get("archive-10").isRead());
        h.service.incomingEditOutcome = IncomingMucEditResult.ACCEPTED;
        h.parser.accept(archivedCorrection(h, 4, 11));
        h.finishMessages(4, true, 11, 11);
        assertEquals(1, h.service.protectedEditCalls);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void manualGapRecoveryFindsTheExactStoredRevisionInLaterHistory() throws Exception {
        final var h = new MamTestHarness();
        final var target = startStoredRevisionLookup(h);
        h.service.modelArchivedEditConfirmation = true;
        h.parser.accept(archivedCorrection(h, 3, 13)); // A different revision is irrelevant to the lookup.
        h.parser.accept(archivedCorrection(h, 3, 15));
        h.finishMessages(3, true, 13, 15);
        assertEquals(1, h.service.archivedEditConfirmations);
        assertEquals(h.floorTime + 15_000, target.latestCorrectionArchiveTime());
        assertEquals("stored revision", target.getBody());
        assertNotNull(h.f.room.getMucReconnectGap());
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
        assertEquals("recent-tail", h.cursor(4, "after"));

        h.service.incomingEditOutcome = IncomingMucEditResult.SUPERSEDED;
        h.parser.accept(archivedCorrection(h, 4, 12));
        h.finishMessages(4, true, 12, 12);
        assertNull(h.f.room.getMucReconnectGap());
    }

    @Test
    public void ambiguousMetadataLookupLeavesTheReconnectGapOpen() throws Exception {
        final var h = new MamTestHarness();
        final var target = startStoredRevisionLookup(h);
        // This fixture supplies the attached target as the only DB row. Metadata confirmation
        // requires a detached durable row and reports AMBIGUOUS_TARGET through the real service.
        h.parser.accept(archivedCorrection(h, 3, 15));
        h.finishMessages(3, true, 15, 15);
        assertEquals(4, h.service.mamRequests.size());
        assertNotNull(h.f.room.getMucReconnectGap());
        assertEquals(0, h.f.room.mucArchiveSegmentCount());
        assertEquals(0L, target.latestCorrectionArchiveTime());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report, report.contains("event=GAP_STOP reason=EDIT_TARGET_UNKNOWN covered=false"));
        }
    }

    private static Message startStoredRevisionLookup(MamTestHarness h) {
        h.service.advertiseOccupantId = true;
        h.service.archiveTimeOffset = null;
        final var anchor = new eu.siacs.conversations.xmpp.mam.MamReference(h.floorTime, "recent-tail", MAM);
        assertTrue(h.f.room.persistMucReconnectGap(h.f.room.getMucRecoveryState(), anchor,
                h.service::writeMucRecoveryAnchorRow));
        assertTrue(h.f.room.clearMucRecovery(h.f.room.getMucRecoveryState(), h.service::writeMucRecoveryAnchorRow));
        h.join();
        assertEquals("recent-tail", h.cursor(0, "after"));
        final var target = live(h, 10);
        target.setOccupantId("correction-occupant");
        target.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        target.setBody("stored revision");
        assertTrue(target.recordIncomingCorrection("message-15", null, 0, "room/archive-15"));
        h.service.incomingEditOutcome = IncomingMucEditResult.STORED_ORDER_UNKNOWN;
        h.parser.accept(archivedCorrection(h, 0, 12));
        h.finishMessages(0, true, 12, 12);

        assertEquals(XmppConnectionService.HistoryActionResult.STARTED,
                h.service.retryMucHistoryRecoveryResult(h.f.room));
        h.drain();
        assertEquals("recent-tail", h.cursor(1, "after"));
        h.parser.accept(archivedCorrection(h, 1, 12));
        h.finishMessages(1, true, 12, 12);
        assertEquals("archive-12", h.cursor(2, "before"));

        h.finish(2, true, null, null);
        assertEquals("archive-12", h.cursor(3, "after"));
        return target;
    }

    @Test
    public void exhaustedEvidenceLookupDoesNotAdvanceCheckpointOrImportUnrelatedHistory() throws Exception {
        final var h = correctionRecoveryWithCheckpoint();
        final int segments = h.f.room.mucArchiveSegmentCount();
        retryFromUiAfterBlockedCorrection(h, 11);
        h.result(3, 8);
        final var wrongAuthor = archivedEditOriginal(h, 3);
        inner(wrongAuthor).getExtension(OccupantId.class).setAttribute("id", "different-occupant");
        h.parser.accept(wrongAuthor);
        h.finishMessages(3, false, 8, 10);
        assertEquals("archive-8", h.cursor(4, "before"));
        h.result(4, 7);
        h.finishMessages(4, true, 7, 7);

        assertEquals(5, h.service.mamRequests.size());
        assertNull(h.service.rows.get("archive-10"));
        assertNull(h.service.rows.get("archive-8"));
        assertNull(h.service.rows.get("archive-7"));
        assertEquals(segments, h.f.room.mucArchiveSegmentCount());
        assertPreviousCorrectionCheckpoint(h);
    }

    private static void retryFromUiAfterBlockedCorrection(MamTestHarness h, int edit) {
        h.parser.accept(archivedCorrection(h, 1, edit));
        h.finishMessages(1, false, edit, edit);
        assertPreviousCorrectionCheckpoint(h);
        assertEquals(2, h.service.mamRequests.size());
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.parser.accept(archivedCorrection(h, 2, edit));
        h.finishMessages(2, false, edit, edit);
    }

    private static MamTestHarness correctionRecoveryWithCheckpoint() throws Exception {
        return correctionRecoveryWithCheckpoint(true, false);
    }

    private static MamTestHarness correctionRecoveryWithCheckpoint(boolean occupantId, boolean nonAnonymous)
            throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseOccupantId = occupantId;
        h.service.advertiseNonAnonymous = nonAnonymous;
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        assertEquals("archive-1", h.cursor(1, "after"));
        return h;
    }

    private static void assertCorrectionRetryStartsAtPreviousCheckpoint(MamTestHarness h) {
        assertPreviousCorrectionCheckpoint(h);
        assertEquals(2, h.service.mamRequests.size());
        runLastRecoveryTimer(h);
        assertEquals("archive-1", h.cursor(2, "after"));
        assertNotEquals(h.id(1), h.id(2));
    }

    private static void receiveCorrectionBeforeItsOriginal(MamTestHarness h, int page) {
        h.parser.accept(archivedCorrection(h, page, 11));
        h.parser.accept(archivedEditOriginal(h, page));
        h.finishMessages(page, false, 11, 10);
    }

    private static void assertPreviousCorrectionCheckpoint(MamTestHarness h) {
        assertNotNull(h.f.room.getMucRecoveryState());
        assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MAM).after());
    }

    private static void retryAfterNetworkIdle(MamTestHarness h) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(21));
        runLastRecoveryTimer(h);
        runLastRecoveryTimer(h);
    }

    private static void runLastRecoveryTimer(MamTestHarness h) {
        h.service.mamRecoveryTasks.remove(h.service.mamRecoveryTasks.size() - 1).run();
        h.drain();
    }

    private static im.conversations.android.xmpp.model.stanza.Message archivedEditOriginal(MamTestHarness h, int page) {
        final var original = h.envelope(h.id(page), 10, h.floorTime + 10_000);
        final var occupant = new OccupantId();
        occupant.setAttribute("id", "correction-occupant");
        inner(original).addExtension(occupant);
        return original;
    }

    private static im.conversations.android.xmpp.model.stanza.Message archivedCorrection(
            MamTestHarness h, int page, int n) {
        return archivedCorrection(h, page, n, h.floorTime + n * 1000L);
    }

    private static im.conversations.android.xmpp.model.stanza.Message archivedCorrection(
            MamTestHarness h, int page, int n, long archiveTime) {
        final var archive = h.envelope(h.id(page), n, archiveTime);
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

    static void setRepeatedRoomSid(eu.siacs.conversations.xml.Element packet,
            MamTestHarness h, String id) {
        while (packet.hasChild("stanza-id", Namespace.STANZA_IDS)) {
            packet.removeChild(packet.findChild("stanza-id", Namespace.STANZA_IDS));
        }
        for (int i = 0; i < 2; i++) {
            packet.addChild("stanza-id", Namespace.STANZA_IDS)
                    .setAttribute("by", h.f.room.getJid().asBareJid()).setAttribute("id", id);
        }
    }

    @Test
    public void repeatedSidDoesNotBecomeRoomProofOrDuplicateAnArchiveRow() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var envelope = h.envelope(h.id(0), 11, h.floorTime + 11_000);
        final var packet = inner(envelope);
        setRepeatedRoomSid(packet, h, "untrusted");
        h.parser.accept(envelope);
        // Restart before FIN, so the same archive page must be replayed.
        final var stored = h.service.rows.get("archive-11");
        assertNotNull(stored);
        assertEquals("archive-11", stored.getMucMamArchiveUid());
        assertNull(stored.getRoomStanzaId());

        final var resumed = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        resumed.join();
        final var replay = resumed.envelope(resumed.id(0), 11, resumed.floorTime + 11_000);
        setRepeatedRoomSid(inner(replay), resumed, "archive-11");
        resumed.parser.accept(replay);
        resumed.finishMessages(0, true, 11, 11);
        assertNull(resumed.f.room.getMucRecoveryState());
        assertSame(stored, resumed.service.rows.get("archive-11"));
        assertNull(stored.getRoomStanzaId());
        assertEquals(0, resumed.service.writes);
    }
}
