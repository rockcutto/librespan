package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xmpp.Jid;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Legacy XEP-0045 join history (no MAM, no stanza-id, no occupant-id) is replayed by the room on
 * every rejoin. The bounded legacy replay window must suppress a repeated delayed delivery when the
 * sender full JID, timestamp and content all match, even without a client id.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucLegacyJoinReplayTest {

    private static final Jid SENDER = Jid.of("room@conference.example/peer");

    private static MamTestHarness legacyRoom() throws Exception {
        final var h = new MamTestHarness();
        h.service.advertiseMam = false;
        h.service.advertiseSid = false;
        return h;
    }

    /** SCS-protected resident whose stored body can be verified against the replayed body. */
    private static Message resident(MamTestHarness h, String body, Jid sender, long time) {
        final Message m = seed(h, body, sender, time);
        h.service.modelProtectedCorrectionPayloads = true;
        h.service.correctionPayloads.put(m.getUuid(), m);
        h.service.correctionBodies.put(m.getUuid(), body);
        m.setSecureMessagePayloadMode(eu.siacs.conversations.storage.secure.SecureMessagePayloadMode.PROTECTED);
        return m;
    }

    /** Plaintext resident with no SCS mode; content is unverifiable and must pass through. */
    private static Message plaintextResident(MamTestHarness h, String body, Jid sender, long time) {
        return seed(h, body, sender, time);
    }

    private static Message seed(MamTestHarness h, String body, Jid sender, long time) {
        final Message m = new Message(h.f.room, body, Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        m.setTime(time);
        m.setCounterpart(sender);
        h.f.room.add(m);
        h.service.rows.put(m.getUuid(), m);
        h.service.simulatedCommitted.add(m.getUuid());
        return m;
    }

    @Test
    public void rejoinWithoutClientIdSuppressesDuplicate() throws Exception {
        final var h = legacyRoom();
        resident(h, "synthetic 1", SENDER, h.floorTime);
        final int before = h.f.room.countMessages();
        h.join();

        h.parser.accept(h.legacyReplay(1, h.floorTime));
        assertEquals(before, h.f.room.countMessages());
    }

    @Test
    public void rejoinWithoutClientIdSuppressesWithinFloorSkew() throws Exception {
        final var h = legacyRoom();
        resident(h, "synthetic 1", SENDER, h.floorTime);
        final int before = h.f.room.countMessages();
        h.join();

        // The room may stamp the replayed history slightly before the frozen floor (-407 ms).
        h.parser.accept(h.legacyReplay(1, h.floorTime - 407));
        assertEquals(before, h.f.room.countMessages());
    }

    @Test
    public void differentContentOrTimestampPassesThrough() throws Exception {
        final var h = legacyRoom();
        resident(h, "synthetic 1", SENDER, h.floorTime);
        h.join();

        h.parser.accept(h.legacyReplay(2, h.floorTime)); // different body
        assertEquals(2, h.f.room.countMessages());

        h.parser.accept(h.legacyReplay(3, h.floorTime + 5_000)); // different timestamp
        assertEquals(3, h.f.room.countMessages());
    }

    @Test
    public void unavailableScsContentPassesThrough() throws Exception {
        final var h = legacyRoom();
        plaintextResident(h, "synthetic 1", SENDER, h.floorTime);
        final int before = h.f.room.countMessages();
        h.join();

        // A plaintext resident with no SCS mode cannot be verified; the delivery is kept.
        h.parser.accept(h.legacyReplay(1, h.floorTime));
        assertEquals(before + 1, h.f.room.countMessages());
    }
}
