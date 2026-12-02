package eu.siacs.conversations.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayDeque;
import java.util.Queue;

import eu.siacs.conversations.persistance.DatabaseBackendStub;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.xmpp.Jid;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 34)
public class ConversationGalleryVisibilityTest {
    private final Queue<Runnable> main = new ArrayDeque<>();
    private final Queue<Runnable> worker = new ArrayDeque<>();
    private final ConversationGalleryVisibility visibility =
            new ConversationGalleryVisibility(main::add, worker::add, () -> {});
    private final Backend database = new Backend();
    private final Jid jid = Jid.of("chat@example.test");
    private final Object chat = new Object();
    private boolean available;
    private int checks;

    @After
    public void stop() {
        visibility.clear();
    }

    @Test
    public void firstAndLastAttachmentUpdateAfterDurableEventsWithoutTransientHiding() {
        selectChat();
        finishCheck();
        assertFalse(visibility.isVisibleFor(chat));

        available = true;
        database.changed("account", jid);
        database.changed("account", jid);
        assertEquals(1, main.size());
        main.remove().run();
        finishCheck();
        assertTrue(visibility.isVisibleFor(chat));

        available = false;
        database.changed("account", jid);
        main.remove().run();
        assertTrue(visibility.isVisibleFor(chat));
        finishCheck();
        assertFalse(visibility.isVisibleFor(chat));
        assertEquals(3, checks);
    }

    @Test
    public void unchangedSelectionAndOtherChatOrAccountDoNotRepeatTheProbe() {
        selectChat();
        finishCheck();
        selectChat();
        database.changed("other-account", jid);
        database.changed("account", Jid.of("other@example.test"));
        assertTrue(main.isEmpty());
        assertTrue(worker.isEmpty());
        assertEquals(1, checks);
    }

    @Test
    public void resultFromPreviousChatIsDiscardedEvenIfItFinishedBeforeSwitch() {
        available = true;
        selectChat();
        worker.remove().run();
        final Object next = new Object();
        visibility.select(next, database, "account", Jid.of("next@example.test"), current -> false);
        assertFalse(visibility.isVisibleFor(chat));
        main.remove().run();
        assertFalse(visibility.isVisibleFor(next));
        finishCheck();
        assertFalse(visibility.isVisibleFor(next));
    }

    @Test
    public void aMutationDuringTheProbePreventsPublishingItsOldResult() {
        available = true;
        selectChat();
        worker.remove().run();
        available = false;
        database.changed("account", jid);
        main.remove().run();
        assertFalse(visibility.isVisibleFor(chat));
        main.remove().run();
        finishCheck();
        assertFalse(visibility.isVisibleFor(chat));
        assertEquals(2, checks);
    }

    @Test
    public void privacyRevocationInvalidatesConfirmedVisibilityBeforeMainProcessesIt() {
        available = true;
        selectChat();
        finishCheck();
        assertTrue(visibility.isVisibleFor(chat));
        try {
            SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
            assertFalse(visibility.isVisibleFor(chat));
        } finally {
            ReflectionHelpers.setStaticField(
                    SecureContentCryptoSessionRuntimeV1.class, "publicationPrivacySuspended", false);
        }
    }

    private void selectChat() {
        visibility.select(chat, database, "account", jid, current -> {
            assertTrue(current.getAsBoolean());
            checks++;
            return available;
        });
    }

    private void finishCheck() {
        worker.remove().run();
        main.remove().run();
    }

    private static final class Backend extends DatabaseBackendStub {
        private AttachmentChangeListener listener;

        @Override
        public void addAttachmentChangeListener(final AttachmentChangeListener candidate) {
            listener = candidate;
        }

        @Override
        public void removeAttachmentChangeListener(final AttachmentChangeListener candidate) {
            if (listener == candidate) {
                listener = null;
            }
        }

        private void changed(final String account, final Jid jid) {
            listener.onAttachmentsChanged(account, jid);
        }
    }
}
