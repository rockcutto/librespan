package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Message;
import im.conversations.android.xmpp.model.forward.Forwarded;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucUnreadConsistencyTest {
    @Test public void liveAndMissedNewRowsAreUnreadAtInsertAndReplayDoesNotChargeAgain() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.parser.accept(h.live(90, h.floorTime + 50_000));
        assertEquals(Boolean.FALSE, h.service.readAtInsert.get("archive-90"));
        h.f.room.markRead(null);
        h.parser.accept(h.envelope(h.id(0), 1, h.floorTime - 10_000));
        h.result(0, 2);
        h.timeout(0);
        assertTrue(h.service.retryMucHistoryRecovery(h.f.room));
        h.drain();
        h.result(1, 2);
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-1"));
        assertEquals(Boolean.FALSE, h.service.readAtInsert.get("archive-2"));
        assertEquals(3, h.service.writes);
        assertEquals(1, h.f.room.unreadCount());
        assertFalse(h.f.room.isRead());
    }

    @Test public void ownArchiveMessageDoesNotClearAnExistingUnread() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        final var own = h.envelope(h.id(0), 2, h.floorTime + 2000);
        final var forwarded = (Forwarded) own.findChild("result", MAM).findChild("forwarded", "urn:xmpp:forward:0");
        forwarded.getMessage().setFrom(h.f.options().getSelf().getFullJid());
        h.parser.accept(own);
        assertEquals(Boolean.FALSE, h.service.readAtInsert.get("archive-1"));
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-2"));
        assertEquals(1, h.f.room.unreadCount());
    }

    @Test public void verifiedReconnectCursorCountsMissingMessagesWhenServerClockIsBehind() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.timeout(1);
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        h.f.room.markRead(null);

        h.f.account.setStatus(Account.State.OFFLINE);
        h.service.freezeMucReconnectGaps(h.f.account);
        h.drain();
        h.f.account.setStatus(Account.State.ONLINE);
        h.service.resumeMucRecoveryAfterReconnect(h.f.account);
        h.drain();

        assertEquals("archive-10", h.cursor(2, "after"));
        h.parser.accept(h.envelope(h.id(2), 11, h.floorTime + 9_000));
        h.finishMessages(2, true, 11, 11);
        assertEquals(Boolean.FALSE, h.service.readAtInsert.get("archive-11"));
        assertEquals(1, h.f.room.unreadCount());
    }

    @Test public void coldUnreadProjectionSurvivesPagingAndDropsOnlyRowsUpToTheReadBoundary() throws Exception {
        final var h = new MamTestHarness();
        final var room = h.f.room;
        room.restoreMucUnread(Map.of("old-gap", 100L, "current-gap", 200L, "later-gap", 400L));
        final Message current = new Message(room, "current", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        current.setUuid("current-gap");
        current.setTime(200);
        current.markUnread();
        final Message latest = new Message(room, "read", Message.ENCRYPTION_NONE, Message.STATUS_SEND_RECEIVED);
        latest.setTime(500);
        room.addAll(0, List.of(current, latest), false);
        room.addAll(0, List.of(current), false);
        assertEquals(3, room.unreadCount());

        final var detached = new ArrayList<String>();
        assertEquals(List.of(current), room.markRead(current.getUuid(), detached));
        assertEquals(List.of("old-gap"), detached);
        assertEquals(1, room.unreadCount());
        assertFalse(room.isRead());
        room.expireOldMessages(450);
        assertEquals(0, room.unreadCount());
        assertTrue(room.isRead());
    }
}
