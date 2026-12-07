package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * A row stored before roomStanzaId existed holds the room-issued SID only in serverMsgId. A live
 * redelivery that proves the same SID must not add a second row, but only with the corroboration
 * the MAM path already demands, and never at the price of dropping a delivery that is not proven.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucLegacyAliasLiveRedeliveryTest {
    private static final String ALIAS = "archive-80";

    private MamTestHarness room() throws Exception {
        final var h = new MamTestHarness();
        h.service.deferredScsAvailable = true;
        h.join();
        return h;
    }

    /** Stores one live delivery, then rewrites it into the pre-roomStanzaId shape. */
    private static Message legacyRow(MamTestHarness h) {
        h.parser.accept(h.live(80, h.floorTime + 80_000L));
        final Message row = h.service.rows.get(ALIAS);
        assertNotNull(row);
        row.setRoomStanzaId(null);
        return row;
    }

    private static void redeliver(MamTestHarness h) {
        h.parser.accept(h.live(80, h.floorTime + 80_000L));
    }

    @Test
    public void protectedLegacyAliasAbsorbsAVerifiedRedeliveryWithoutASecondRow() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        legacy.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        final int writes = h.service.writes;

        redeliver(h);

        assertEquals(writes, h.service.writes);
        assertSame(legacy, h.service.rows.get(ALIAS));
    }

    @Test
    public void unmigratedLegacyRowStillStoresTheDeliveryInsteadOfLosingIt() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        final int writes = h.service.writes;

        redeliver(h);

        assertEquals(writes + 1, h.service.writes);
        assertNotSame(legacy, h.service.rows.get(ALIAS));
    }

    @Test
    public void aDifferentClientIdIsNotProofOfTheSameMessage() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        legacy.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        legacy.setRemoteMsgId("another-client-id");
        final int writes = h.service.writes;

        redeliver(h);

        assertEquals(writes + 1, h.service.writes);
        assertNotSame(legacy, h.service.rows.get(ALIAS));
    }

    @Test
    public void aDifferentSenderIsNotProofOfTheSameMessage() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        legacy.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        legacy.setCounterpart(Jid.of("room@conference.example/someone-else"));
        final int writes = h.service.writes;

        redeliver(h);

        assertEquals(writes + 1, h.service.writes);
        assertNotSame(legacy, h.service.rows.get(ALIAS));
    }

    @Test
    public void aLegacyAliasWithAnotherCandidateIsAmbiguous() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        final Message incoming = new Message(h.f.room, "synthetic 80", Message.ENCRYPTION_NONE);
        incoming.setRoomStanzaId(ALIAS);
        incoming.setRemoteMsgId(legacy.getRemoteMsgId());
        incoming.setCounterpart(legacy.getCounterpart());

        assertSame(legacy, MamArchiveIdentity.liveLegacyAlias(h.f.room, incoming, List.of(legacy)));
        final Message other = new Message(h.f.room, "other", Message.ENCRYPTION_NONE);
        assertNull(MamArchiveIdentity.liveLegacyAlias(h.f.room, incoming, List.of(legacy, other)));
    }

    @Test
    public void aVerifiedArchiveUidOrExistingRoomIdIsNeverTreatedAsALegacyAlias() throws Exception {
        final var h = room();
        final Message legacy = legacyRow(h);
        final Message incoming = new Message(h.f.room, "synthetic 80", Message.ENCRYPTION_NONE);
        incoming.setRoomStanzaId(ALIAS);
        incoming.setRemoteMsgId(legacy.getRemoteMsgId());
        incoming.setCounterpart(legacy.getCounterpart());

        legacy.setRoomStanzaId("a-different-room-id");
        assertNull(MamArchiveIdentity.liveLegacyAlias(h.f.room, incoming, List.of(legacy)));
        legacy.setRoomStanzaId(null);
        legacy.setMucMamArchiveUid(ALIAS);
        assertNull(MamArchiveIdentity.liveLegacyAlias(h.f.room, incoming, List.of(legacy)));
    }
}
