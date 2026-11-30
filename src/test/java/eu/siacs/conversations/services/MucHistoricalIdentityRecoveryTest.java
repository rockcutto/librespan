package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.occupant.OccupantId;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucHistoricalIdentityRecoveryTest {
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
        final var h = new MamTestHarness();
        h.join();
        final var stored = live(h, 10);
        stored.setServerMsgId("previous-archive");
        final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        replay.findChild("result", MAM).setAttribute("id", "current-archive");
        h.parser.accept(replay);
        h.finish(0, true, "current-archive", "current-archive");
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals("previous-archive", stored.getServerMsgId());
        assertEquals(1, h.service.writes);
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
        assertEquals(1, persisted.progress(0, MAM).pages());
        assertEquals("archive-1", persisted.progress(0, MAM).after());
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
