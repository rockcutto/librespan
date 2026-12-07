package eu.siacs.conversations.entities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import eu.siacs.conversations.xmpp.Jid;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The parser persists a MUC row before it publishes it with {@link Conversation#add}, so a
 * database page can make the same row resident first. One uuid must never be resident twice.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class ConversationMucUuidUniquenessTest {
    private final Account account = new Account(Jid.of("sender@example.test"), "");

    private Conversation room() {
        return new Conversation("room", account,
                Jid.of("room@conference.example"), Conversation.MODE_MULTI, null);
    }

    private static Message message(Conversation room, String uuid, String body, long time) {
        final Message message = new Message(room, body, Message.ENCRYPTION_NONE);
        message.setUuid(uuid);
        message.setTime(time);
        return message;
    }

    @Test
    public void livePublicationAfterDatabasePageKeepsOneEntryOwnedByTheLiveInstance() {
        final Conversation room = room();
        final Message older = message(room, "older", "older", 1_000L);
        final Message loaded = message(room, "arrived", "hello", 2_000L);
        final Message live = message(room, "arrived", "hello", 2_000L);

        room.addAll(-1, List.of(older, loaded), true);
        room.add(live);

        final List<Message> snapshot = room.snapshotMessages();
        assertEquals(2, snapshot.size());
        assertSame(older, snapshot.get(0));
        assertSame(live, snapshot.get(1));
        final List<Message> rendered = new ArrayList<>();
        room.populateWithMessages(rendered);
        assertEquals(2, rendered.size());
    }

    @Test
    public void databasePageAfterLivePublicationKeepsTheLiveInstance() {
        final Conversation room = room();
        final Message live = message(room, "arrived", "hello", 2_000L);
        final Message loaded = message(room, "arrived", "hello", 2_000L);

        room.add(live);
        room.addAll(-1, List.of(loaded), true);

        final List<Message> snapshot = room.snapshotMessages();
        assertEquals(1, snapshot.size());
        assertSame(live, snapshot.get(0));
    }

    @Test
    public void publishingTheSameInstanceTwiceKeepsOneEntry() {
        final Conversation room = room();
        final Message live = message(room, "arrived", "hello", 2_000L);

        room.add(live);
        room.add(live);

        assertEquals(1, room.snapshotMessages().size());
    }

    @Test
    public void rowsWithoutAUuidHaveNoIdentityAndAreNeverMergedOrRejected() {
        final Conversation room = room();
        final Message statusA = message(room, null, "status", 1_000L);
        final Message statusB = message(room, null, "status", 1_000L);
        final Message live = message(room, "arrived", "hello", 2_000L);

        room.add(statusA);
        room.add(statusB);
        room.add(live);

        final List<Message> snapshot = room.snapshotMessages();
        assertEquals(3, snapshot.size());
        assertSame(statusA, snapshot.get(0));
        assertSame(statusB, snapshot.get(1));
        assertSame(live, snapshot.get(2));
    }

    @Test
    public void distinctUuidsWithIdenticalContentAreNeverMerged() {
        final Conversation room = room();
        final Message first = message(room, "first", "same", 2_000L);
        final Message second = message(room, "second", "same", 2_000L);

        room.add(first);
        room.add(second);

        final List<Message> snapshot = room.snapshotMessages();
        assertEquals(2, snapshot.size());
        assertSame(first, snapshot.get(0));
        assertSame(second, snapshot.get(1));
    }
}
