package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import eu.siacs.conversations.xmpp.MamArchiveIdentity.Collision;
import eu.siacs.conversations.xmpp.MamArchiveIdentity.Match;
import eu.siacs.conversations.xmpp.MamArchiveIdentity.RoomId;
import eu.siacs.conversations.xmpp.MamArchiveIdentity.RoomIdStatus;
import eu.siacs.conversations.xmpp.MamArchiveIdentity.Selection;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamIdentityProofDiagnosticsTest {
    @Test public void proofReportsOnlyEvidenceAvailableToTheOutcome() throws Exception {
        final var harness = new MamTestHarness();
        final var row = new Message(harness.f.room, "private message text", Message.ENCRYPTION_NONE);
        row.setOccupantId("private-occupant");
        final var roomWire = new RoomId("private-room-id", RoomIdStatus.ACCEPTED, 1, 1, true);
        final var bridge = new RoomId(null, RoomIdStatus.ABSENT, 0, 0, true);
        final var exact = MamDiagnostics.ArchiveIdentityOutcome.EXACT_MATCH;
        for (final var match : Match.values()) {
            final var selection = new Selection(row, Collision.NONE, List.of(match), false);
            final String withoutWire = match == Match.ARCHIVE || match == Match.ARCHIVE_AND_ROOM
                    ? "ARCHIVE_UID_TO_SERVER_ID" : "NONE";
            final String withWire = switch (match) {
                case ARCHIVE -> "ARCHIVE_UID_TO_SERVER_ID";
                case ROOM, ARCHIVE_AND_ROOM -> "ROOM_STANZA_ID";
                case LEGACY_ROOM -> "LEGACY_SERVER_ROOM_MATCH";
                default -> "NONE";
            };
            assertEquals(match.name(), withoutWire, exact.proof(null, selection));
            assertEquals(match.name(), withWire, exact.proof(roomWire, selection));
        }
        final var room = new Selection(row, Collision.NONE, List.of(Match.ROOM), false);
        assertEquals("MAM2_UID_TO_ROOM_STANZA_ID", exact.proof(bridge, room));
        assertEquals("NONE", exact.proof(roomWire, null));
        final var conflict = new Selection(null, Collision.MULTIPLE_ROOM, List.of(Match.ROOM, Match.ROOM), false);
        assertEquals("NONE", MamDiagnostics.ArchiveIdentityOutcome.COLLISION_BLOCKED.proof(roomWire, conflict));
        final var distinct = MamArchiveIdentity.weakCandidates(1, false, false, Match.DISTINCT_ROOM);
        assertEquals("NONE", MamDiagnostics.ArchiveIdentityOutcome.DISTINCT_ROOM_IDS.proof(null, distinct));
        assertEquals("UNEQUAL_ROOM_STANZA_IDS",
                MamDiagnostics.ArchiveIdentityOutcome.DISTINCT_ROOM_IDS.proof(roomWire, distinct));

        final var trace = new MamDiagnostics.RecoveryTrace(111, 112, false, 0);
        trace.archiveIdentity(113, MessageArchiveService.Version.MAM_2, null, room, exact);
        trace.archiveIdentity(114, MessageArchiveService.Version.MAM_2, roomWire, conflict,
                MamDiagnostics.ArchiveIdentityOutcome.COLLISION_BLOCKED);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final String report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("classification=UNRESOLVED proof=NONE"));
            assertFalse(report.contains("private message text"));
            assertFalse(report.contains("private-room-id"));
            assertFalse(report.contains("private-occupant"));
            assertFalse(report.contains(harness.f.room.getJid().toString()));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }
}
