package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xml.Namespace;
import im.conversations.android.xmpp.model.correction.Replace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamDeferredArchiveRecoveryTest {
    private MamTestHarness room() throws Exception {
        final var h = new MamTestHarness();
        h.service.deferredScsAvailable = true;
        h.join();
        return h;
    }

    private static void seedLive(MamTestHarness h, int index) {
        h.parser.accept(h.live(index, h.floorTime + index * 1000L));
    }

    private static im.conversations.android.xmpp.model.stanza.Message conflict(
            MamTestHarness h, int page, int index, int original, String sid) {
        final var packet = h.envelope(h.id(page), index, h.floorTime + index * 1000L);
        final var forwarded = (Forwarded) packet.findChild("result", MamTestHarness.MAM)
                .findChild("forwarded", Namespace.FORWARD);
        final var inner = forwarded.getMessage();
        inner.setId("message-" + original);
        final var roomId = inner.findChild("stanza-id", Namespace.STANZA_IDS);
        if (sid == null) inner.removeChild(roomId);
        else roomId.setAttribute("id", sid);
        return packet;
    }

    @Test public void checkpointsAFullPageWithTwoWithheldResultsThenContinues() throws Exception {
        final var h = room();
        seedLive(h, 80);
        seedLive(h, 81);
        final Message first = h.service.rows.get("archive-80");
        final boolean firstRead = first.isRead();
        for (int i = 1; i <= 50; i++) {
            if (i == 25 || i == 33) h.parser.accept(conflict(h, 0, i, i == 25 ? 80 : 81, null));
            else h.result(0, i);
        }
        h.finishMessages(0, false, 1, 50);
        assertEquals(2, h.service.deferred.size());
        assertEquals("archive-50", h.cursor(1, "after"));
        assertEquals(firstRead, first.isRead());
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-25"));
        assertEquals(Boolean.TRUE, h.service.readAtInsert.get("archive-33"));
        for (var held : h.service.deferred.values()) {
            assertTrue(held.unresolved());
            assertTrue(held.message().isRead());
            assertNull(held.message().getRoomStanzaId());
            assertNull(h.f.room.findMessageWithUuid(held.message().getUuid()));
        }
        h.result(1, 51);
        h.finishMessages(1, true, 51, 51);
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(XmppConnectionService.MucArchiveCoverage.COVERED_WITH_UNRESOLVED,
                h.service.getMucArchiveCoverage(h.f.room));
        assertEquals(XmppConnectionService.MucHistoryRecoveryState.INCOMPLETE,
                h.service.getMucHistoryRecoveryState(h.f.room));
        assertTrue(MamDiagnostics.recoveryReport().contains("stored_unresolved=2"));
    }

    @Test public void repeatsTheCommittedUidAfterRestartWithoutAnotherInsert() throws Exception {
        final var h = room();
        seedLive(h, 80);
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var stored = h.service.deferred.get("archive-25");
        assertNotNull(stored);
        assertNotNull(h.f.room.getMucRecoveryState()); // No fin was received before restart.
        final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        restarted.service.deferred.putAll(h.service.deferred);
        restarted.join();
        restarted.parser.accept(conflict(restarted, 0, 25, 80, null));
        restarted.finishMessages(0, true, 25, 25);
        assertNull(restarted.f.room.getMucRecoveryState());
        assertEquals(stored.message().getUuid(), restarted.service.deferred.get("archive-25").message().getUuid());
        assertEquals(0, restarted.service.writes);
    }

    @Test public void equalUidResolvesOnlyWithARoomIssuedSid() throws Exception {
        for (boolean verifiedSid : new boolean[]{true, false}) {
            final var h = room();
            seedLive(h, 80);
            final var peer = h.service.rows.get("archive-80");
            peer.setRoomStanzaId(null);
            peer.setServerMsgId(null);
            h.parser.accept(conflict(h, 0, 25, 80, null));
            final var withheld = h.service.deferred.get("archive-25");
            assertNotNull(withheld);

            if (verifiedSid) peer.setRoomStanzaId("archive-25");
            else peer.setServerMsgId("archive-25"); // Mixed legacy field, no room issuer proof.

            final var restarted = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
            restarted.service.deferred.putAll(h.service.deferred);
            restarted.join();
            restarted.parser.accept(conflict(restarted, 0, 25, 80, null));
            restarted.finishMessages(0, true, 25, 25);

            final var replayed = restarted.service.deferred.get("archive-25");
            assertEquals(!verifiedSid, replayed.unresolved());
            assertEquals(withheld.message().getUuid(), replayed.message().getUuid());
            assertNull(replayed.message().getRoomStanzaId());
            assertEquals(0, restarted.service.writes);
            assertNull(restarted.f.room.getMucRecoveryState());
        }
    }

    @Test public void storeOrPrivacyFailureCannotMoveTheCursor() throws Exception {
        for (boolean revoke : new boolean[]{false, true}) {
            final var h = room();
            seedLive(h, 80);
            h.result(0, 1);
            h.finishMessages(0, false, 1, 1);
            if (revoke) h.service.deferredPrivacyAllowed = false;
            else h.service.failureAt = h.service.calls + 1;
            h.parser.accept(conflict(h, 1, 25, 80, null));
            h.finishMessages(1, true, 25, 25);
            assertEquals("archive-1", h.f.room.getMucRecoveryState().progress(System.currentTimeMillis(), MamTestHarness.MAM).after());
            assertTrue(h.service.deferred.isEmpty());
        }
    }

    @Test public void laterSidResolvesOnlyTheVerifiedOriginalAndNeverOverwritesItsRevision() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final Message original = h.service.rows.get("archive-80");
        original.setBody("current revision");
        original.putEdited("edit-id", "current-revision");
        original.markUnread();
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var freshPage = new MamTestHarness(h.service.saved, h.f.account, h.service.rows);
        freshPage.service.deferred.putAll(h.service.deferred);
        freshPage.join();
        freshPage.parser.accept(conflict(freshPage, 0, 25, 80, "archive-80"));
        assertFalse(freshPage.service.deferred.get("archive-25").unresolved());
        assertEquals("current revision", original.getBody());
        assertTrue(original.containsArchiveCorrection("current-revision"));
        assertFalse(original.isRead());
        assertEquals(0, freshPage.service.writes);
    }

    @Test public void replayOfWithheldHistoryCannotRenderAnUnreadNotification() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var original = h.service.rows.get("archive-80");
        final boolean wasRead = original.isRead();
        final var renders = new java.util.concurrent.atomic.AtomicInteger();
        final var notifications = new NotificationService(h.service) {
            @Override void updateErrorNotification() {}
            @Override void executeMessagePublication(Runnable work) { work.run(); }
            @Override void scheduleRetiredNotificationCancellation(long generation) {}
            @Override long notificationCryptoEpoch() { return 1; }
            @Override boolean notificationAccessAllowed() { return true; }
            @Override void renderMessageNotifications(boolean alert, java.util.List<String> rooms, boolean summary) {
                renders.incrementAndGet();
            }
        };
        try {
            h.service.notificationOverride = notifications;
            h.parser.accept(conflict(h, 0, 25, 80, null));
            h.finishMessages(0, false, 25, 25);
            h.parser.accept(conflict(h, 1, 25, 80, null));
            assertEquals(1, h.service.deferred.size());
            assertEquals(0, renders.get());
            assertEquals(wasRead, original.isRead());
        } finally {
            notifications.dispose();
        }
    }

    @Test public void unverifiedControlAndRetiredPeerCannotPublishTheHeldRow() throws Exception {
        final var h = room();
        seedLive(h, 80);
        final var original = h.service.rows.get("archive-80");
        h.parser.accept(conflict(h, 0, 25, 80, null));
        final var edit = conflict(h, 0, 26, 81, null);
        ((Forwarded) edit.findChild("result", MamTestHarness.MAM).findChild("forwarded", Namespace.FORWARD))
                .getMessage().addExtension(new Replace("message-80"));
        h.parser.accept(edit);
        assertFalse(original.edited());
        assertEquals(1, h.service.deferred.size());
        assertTrue(h.service.deferred.get("archive-25").unresolved());
        original.markModerated(null, null, h.floorTime);
        assertNull(h.f.room.findMessageWithUuid(h.service.deferred.get("archive-25").message().getUuid()));
        h.finishMessages(0, true, 25, 26);
        assertNotNull(h.f.room.getMucRecoveryState());
    }
}
