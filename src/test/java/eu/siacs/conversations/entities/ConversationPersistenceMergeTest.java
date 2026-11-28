package eu.siacs.conversations.entities;

import static org.junit.Assert.*;

import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.mam.MamReference;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class ConversationPersistenceMergeTest {
    private final Conversation room = new Conversation("room",
            new Account(Jid.of("me@example.test"), ""), Jid.of("room@example.test"),
            Conversation.MODE_MULTI, null);
    private final AtomicReference<String> disk = new AtomicReference<>("{}");

    private boolean store(Conversation.AttributeWrite write) {
        try {
            String merged = write.merge(disk.get());
            if (merged == null) return false;
            disk.set(merged);
            return true;
        } catch (JSONException invalid) {
            throw new AssertionError(invalid);
        }
    }

    private static void await(CountDownLatch release) {
        try {
            assertTrue("Setter blocked", release.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test public void checkedAnchorPublishesOnlyAfterSuccessAndPreservesConcurrentSetters() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch enteredSet = new CountDownLatch(1), releaseSet = new CountDownLatch(1);
            Future<Boolean> set = worker.submit(() -> room.persistMucRecoveryAnchor(
                    new MamReference(1, "a"), write -> {
                        enteredSet.countDown();
                        await(releaseSet);
                        return store(write);
                    }));
            try {
                assertTrue(enteredSet.await(5, TimeUnit.SECONDS));
                assertNull(room.getMucRecoveryAnchor());
                room.setAttribute("duringSet", "keep");
            } finally { releaseSet.countDown(); }
            assertTrue(set.get(5, TimeUnit.SECONDS));
            assertEquals("keep", room.getAttribute("duringSet"));
            for (boolean accept : new boolean[]{false, true}) {
                CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
                Future<Boolean> clear = worker.submit(() -> room.persistMucRecoveryAnchor(null, write -> {
                    entered.countDown();
                    await(release);
                    return accept && store(write);
                }));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    room.setAttribute("parallel", Boolean.toString(accept));
                    assertEquals("a", room.getMucRecoveryAnchor().getReference());
                    assertTrue(room.getAttributes().has("muc_recovery_anchor"));
                } finally { release.countDown(); }
                assertEquals(accept, clear.get(5, TimeUnit.SECONDS));
                assertEquals(accept, room.getMucRecoveryAnchor() == null);
                assertTrue(room.persistAttributes(this::store));
                JSONObject saved = new JSONObject(disk.get());
                assertEquals("keep", saved.getString("duringSet"));
                assertEquals(!accept, saved.has("muc_recovery_anchor"));
                assertEquals(Boolean.toString(accept), saved.getString("parallel"));
            }
        } finally { worker.shutdownNow(); }
    }

    @Test public void lateWriterKeepsAccountCleanupMarkerAndRemoval() throws Exception {
        String marker = Conversation.ATTRIBUTE_LAST_CLEAR_HISTORY;
        String correcting = Conversation.ATTRIBUTE_CORRECTING_MESSAGE;
        room.setAttribute(marker, "100");
        room.setAttribute(correcting, "old");
        assertTrue(room.persistAttributes(this::store));

        room.setAttribute(marker, "150");
        room.setAttribute(correcting, "queued");
        room.setAttribute("independent", "pending");
        JSONObject cleaned = new JSONObject(disk.get());
        cleaned.put(marker, "200");
        cleaned.remove(correcting);
        disk.set(cleaned.toString());

        assertTrue(room.persistAttributes(this::store));
        JSONObject saved = new JSONObject(disk.get());
        assertEquals("200", saved.getString(marker));
        assertFalse(saved.has(correcting));
        assertEquals("pending", saved.getString("independent"));
    }

    @Test public void ordinaryWritesMergeIndependentKeysAndCannotRestoreClearedAnchor() throws Exception {
        assertTrue(room.persistMucRecoveryAnchor(new MamReference(2, "floor"), this::store));
        Conversation stale = new Conversation(room.getUuid(), "room", null, room.getAccount().getUuid(),
                room.getJid(), 1L, Conversation.STATUS_AVAILABLE, Conversation.MODE_MULTI, disk.get(), null);
        stale.setAccount(room.getAccount());
        stale.setAttribute("late", "value");
        room.setAttribute("live", "new");
        assertTrue(room.persistMucRecoveryAnchor(null, this::store));
        assertFalse(stale.persistMucRecoveryAnchor(new MamReference(3, "obsolete"), this::store));
        assertTrue(stale.persistAttributes(this::store));
        JSONObject saved = new JSONObject(disk.get());
        assertFalse(saved.has("muc_recovery_anchor"));
        assertEquals("new", saved.getString("live"));
        assertEquals("value", saved.getString("late"));
    }
}
