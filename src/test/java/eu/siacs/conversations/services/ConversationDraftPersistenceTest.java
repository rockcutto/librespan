package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.xmpp.Jid;
import java.util.ArrayDeque;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class ConversationDraftPersistenceTest {
    static final class Service extends XmppConnectionService {
        String vault;
        String disk = "{}";
        boolean rejectWrite, rejectRead;
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        Service() { attachBaseContext(RuntimeEnvironment.getApplication()); }
        @Override String readVaultDraft(Conversation c) {
            if (rejectRead) throw new IllegalStateException("locked");
            return vault;
        }
        @Override boolean writeVaultDraft(Conversation c, String value) {
            if (rejectWrite) return false;
            vault = value;
            return true;
        }
        @Override public void updateConversation(Conversation c) {
            queue.add(() -> c.persistAttributes(write -> {
                try { disk = write.merge(disk); }
                catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
                return true;
            }));
        }
    }

    @Test public void archiveMayExplicitlyDeleteAfterFailedReadWhileAutosaveCannot() {
        Service service = new Service();
        Account account = new Account(Jid.of("owner@example.test"), "");
        Conversation room = new Conversation("chat", account, Jid.of("peer@example.test"),
                Conversation.MODE_SINGLE, null);
        service.vault = "existing";
        service.rejectRead = true;
        service.hydrateConversationSecrets(room);
        assertFalse(service.persistSecureDraft(room, ""));
        assertEquals("existing", service.vault);
        assertTrue(service.persistSecureDraft(room, null));
        assertNull(service.vault);
    }

    @Test public void editClearReloadAndVaultFailure() throws org.json.JSONException {
        Service service = new Service();
        Account account = new Account(Jid.of("owner@example.test"), "");
        Conversation room = new Conversation("chat", account, Jid.of("peer@example.test"),
                Conversation.MODE_SINGLE, null);
        assertTrue(service.persistSecureDraft(room, "first"));
        assertTrue(service.persistSecureDraft(room, "latest"));
        service.rejectWrite = true;
        assertFalse(service.persistSecureDraft(room, null));
        assertEquals("latest", room.getNextMessage());
        assertEquals(2, service.queue.size());
        service.rejectWrite = false;
        service.queue.remove().run();
        assertFalse(service.disk.contains("latest"));
        Conversation reopened = new Conversation(room.getUuid(), "chat", null, account.getUuid(),
                room.getJid(), 1L, Conversation.STATUS_AVAILABLE, Conversation.MODE_SINGLE, service.disk, null);
        reopened.setAccount(account);
        service.hydrateConversationSecrets(reopened);
        assertEquals("latest", reopened.getNextMessage());
        service.rejectRead = true;
        service.hydrateConversationSecrets(reopened);
        assertFalse(service.persistSecureDraft(reopened, ""));
        assertEquals("latest", service.vault);
        service.rejectRead = false;
        service.hydrateConversationSecrets(reopened);
        assertTrue(service.persistSecureDraft(reopened, "  "));
        service.queue.removeLast().run();
        service.queue.remove().run(); // Late persistence from the older object
        service.hydrateConversationSecrets(reopened);
        assertEquals("", reopened.getNextMessage());
        assertNull(service.vault);
        assertEquals("0", new org.json.JSONObject(service.disk).optString("next_message_timestamp"));
        assertFalse(service.disk.contains("first"));
        assertFalse(service.disk.contains("latest"));
        assertEquals(0L, reopened.getLongAttribute("next_message_timestamp", -1L));
    }
}
