package eu.siacs.conversations.entities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import eu.siacs.conversations.xmpp.Jid;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucOccupantIgnoreTest {

    private static Conversation room() {
        final Account account = new Account(Jid.of("me@example.test"), "");
        return new Conversation(
                "room", account, Jid.of("room@conference.example"), Conversation.MODE_MULTI, null);
    }

    private static MucOptions.User user(
            final Conversation room, final String nick, final String realJid, final String occupantId) {
        final MucOptions.User user =
                new MucOptions.User(room.getMucOptions(), room.getJid().withResource(nick));
        if (realJid != null) {
            user.setRealJid(Jid.of(realJid));
        }
        if (occupantId != null) {
            user.setOccupantId(occupantId);
        }
        return user;
    }

    @Test
    public void ignoresByRealJidAcrossNickChange() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "alice", "alice@example.test", "occ-1"));
        assertTrue(room.isMucOccupantIgnored(user(room, "alice-renamed", "alice@example.test", "occ-1")));
    }

    @Test
    public void ignoresByOccupantIdWhenNoRealJid() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "bob", null, "occ-2"));
        assertTrue(room.isMucOccupantIgnored(user(room, "bob-renamed", null, "occ-2")));
        assertFalse(room.isMucOccupantIgnored(user(room, "bob-renamed", null, "occ-other")));
    }

    @Test
    public void ignoresByFullJidAsLastResort() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "carol", null, null));
        assertTrue(room.isMucOccupantIgnored(user(room, "carol", null, null)));
        assertFalse(room.isMucOccupantIgnored(user(room, "carol-renamed", null, null)));
    }

    @Test
    public void unignoreRestores() {
        final Conversation room = room();
        final MucOptions.User alice = user(room, "alice", "alice@example.test", null);
        assertTrue(room.ignoreMucOccupant(alice));
        assertTrue(room.isMucOccupantIgnored(alice));
        assertTrue(room.unignoreMucOccupant(MucOccupantIgnore.fromUser(alice)));
        assertFalse(room.isMucOccupantIgnored(alice));
    }

    @Test
    public void latestVisibleMessageSkipsIgnoredOccupant() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "alice", "alice@example.test", "occ-1"));

        final Message aliceFirst =
                new Message(room, "from alice", Message.ENCRYPTION_NONE);
        aliceFirst.setTrueCounterpart(Jid.of("alice@example.test"));
        room.add(aliceFirst);

        final Message bob = new Message(room, "from bob", Message.ENCRYPTION_NONE);
        bob.setTrueCounterpart(Jid.of("bob@example.test"));
        room.add(bob);

        final Message aliceLatest =
                new Message(room, "from alice again", Message.ENCRYPTION_NONE);
        aliceLatest.setTrueCounterpart(Jid.of("alice@example.test"));
        room.add(aliceLatest);

        assertEquals(bob, room.getLatestVisibleMessage());
    }

    @Test
    public void latestVisibleMessageFallsBackToStatusWhenOnlyIgnoredMessagesRemain() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "alice", "alice@example.test", "occ-1"));

        final Message aliceOnly =
                new Message(room, "from alice", Message.ENCRYPTION_NONE);
        aliceOnly.setTrueCounterpart(Jid.of("alice@example.test"));
        room.add(aliceOnly);

        assertEquals(Message.TYPE_STATUS, room.getLatestVisibleMessage().getType());
    }

    @Test
    public void rawLatestMessageIsUnaffectedByIgnore() {
        final Conversation room = room();
        room.ignoreMucOccupant(user(room, "alice", "alice@example.test", "occ-1"));

        final Message aliceOnly =
                new Message(room, "from alice", Message.ENCRYPTION_NONE);
        aliceOnly.setTrueCounterpart(Jid.of("alice@example.test"));
        room.add(aliceOnly);

        assertEquals(aliceOnly, room.getLatestMessage());
    }

    @Test
    public void jsonRoundTripPreservesAllIdentityFields() {
        final MucOccupantIgnore withRealJid =
                new MucOccupantIgnore(Jid.of("alice@example.test"), Jid.of("room@conf/alice"), "occ-1");
        final MucOccupantIgnore anonymous =
                new MucOccupantIgnore(null, Jid.of("room@conf/bob"), "occ-2");
        final List<MucOccupantIgnore> list = Arrays.asList(withRealJid, anonymous);
        assertEquals(list, MucOccupantIgnore.fromJson(MucOccupantIgnore.toJson(list)));
        assertEquals("", MucOccupantIgnore.toJson(null));
    }
}
