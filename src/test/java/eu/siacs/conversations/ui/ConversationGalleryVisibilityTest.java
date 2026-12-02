package eu.siacs.conversations.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
            new ConversationGalleryVisibility(main::add, worker::add);
    private final Backend database = new Backend();
    private final Jid jid = Jid.of("chat@example.test");
    private final Object chat = new Object();
    private Boolean available = false;
    private int renders;
    private int checks;

    @After
    public void stop() {
        visibility.destroy();
    }

    @Test
    public void firstAndLastAttachmentUpdateAfterDurableEventsWithoutTransientHiding() {
        selectChat();
        finishCheck();
        assertFalse(isVisible(chat));

        available = true;
        database.changed("account", jid);
        database.changed("account", jid);
        assertEquals(1, main.size());
        main.remove().run();
        finishCheck();
        assertTrue(isVisible(chat));

        available = false;
        database.changed("account", jid);
        main.remove().run();
        assertTrue(isVisible(chat));
        finishCheck();
        assertFalse(isVisible(chat));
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
        visibility.select(next, database, "account", Jid.of("next@example.test"),
                current -> false, () -> {});
        assertFalse(isVisible(chat));
        main.remove().run();
        assertFalse(visibility.isVisibleFor(next, "account", Jid.of("next@example.test")));
        finishCheck();
        assertFalse(visibility.isVisibleFor(next, "account", Jid.of("next@example.test")));
    }

    @Test
    public void aMutationDuringTheProbePreventsPublishingItsOldResult() {
        available = true;
        selectChat();
        worker.remove().run();
        available = false;
        database.changed("account", jid);
        main.remove().run();
        assertFalse(isVisible(chat));
        main.remove().run();
        finishCheck();
        assertFalse(isVisible(chat));
        assertEquals(2, checks);
    }

    @Test
    public void privacyRevocationInvalidatesConfirmedVisibilityBeforeMainProcessesIt() {
        available = true;
        selectChat();
        finishCheck();
        assertTrue(isVisible(chat));
        try {
            SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
            assertFalse(isVisible(chat));
        } finally {
            ReflectionHelpers.setStaticField(
                    SecureContentCryptoSessionRuntimeV1.class, "publicationPrivacySuspended", false);
        }
    }

    @Test
    public void confirmedAvailabilityIsRenderedImmediatelyForANewFragment() {
        available = true;
        selectChat();
        finishCheck();
        visibility.detach(chat);

        final Object reopened = new Object();
        final int previousRenders = renders;
        select(reopened, "account", jid);
        assertEquals(previousRenders + 1, renders);
        assertTrue(isVisible(reopened));
        assertFalse(isVisible(chat));
        assertTrue(worker.isEmpty());
        assertEquals(1, checks);
        assertEquals(1, database.registrations);

        // A delayed stop from the previous fragment cannot clear the new selection.
        visibility.detach(chat);
        assertTrue(isVisible(reopened));
    }

    @Test
    public void absentAttachmentsAreCachedForTheSameChatAndAccount() {
        selectChat();
        finishCheck();
        visibility.detach(chat);

        final Object reopened = new Object();
        select(reopened, "account", jid);
        assertFalse(isVisible(reopened));
        assertTrue(worker.isEmpty());
        assertEquals(1, checks);
    }

    @Test
    public void attachmentChangeWhileClosedInvalidatesOnlyTheMatchingChat() {
        available = true;
        selectChat();
        finishCheck();
        visibility.detach(chat);

        final Object otherChat = new Object();
        final Jid otherJid = Jid.of("other@example.test");
        select(otherChat, "account", otherJid);
        finishCheck();
        visibility.detach(otherChat);

        available = false;
        database.changed("account", jid);
        assertTrue(main.isEmpty());
        assertTrue(worker.isEmpty());

        select(otherChat, "account", otherJid);
        assertTrue(visibility.isVisibleFor(otherChat, "account", otherJid));
        assertTrue(worker.isEmpty());
        visibility.detach(otherChat);

        selectChat();
        assertFalse(isVisible(chat));
        finishCheck();
        assertFalse(isVisible(chat));
        assertEquals(3, checks);
    }

    @Test
    public void theSameRoomAcrossAccountsKeepsIndependentConfirmations() {
        available = true;
        selectChat();
        finishCheck();
        visibility.detach(chat);
        final Object otherAccount = new Object();
        available = false;
        select(otherAccount, "other-account", jid);
        assertFalse(visibility.isVisibleFor(otherAccount, "account", jid));
        finishCheck();
        assertFalse(visibility.isVisibleFor(otherAccount, "other-account", jid));
        visibility.detach(otherAccount);

        selectChat();
        assertTrue(isVisible(chat));
        assertTrue(worker.isEmpty());
        assertEquals(2, checks);
    }

    @Test
    public void privacyRevocationDiscardsAClosedChatsConfirmation() {
        available = true;
        selectChat();
        finishCheck();
        visibility.detach(chat);
        try {
            SecureContentCryptoSessionRuntimeV1.invalidatePresentationForPrivacy();
            main.remove().run();
            assertTrue(worker.isEmpty());
            final Object reopened = new Object();
            // The generation check must hide the old result even if the chat is reopened
            // before a new background probe can run.
            select(reopened, "account", jid);
            assertFalse(isVisible(reopened));
        } finally {
            ReflectionHelpers.setStaticField(
                    SecureContentCryptoSessionRuntimeV1.class, "publicationPrivacySuspended", false);
        }
    }

    @Test
    public void detachedQueuedProbeCannotReadOrPublish() {
        selectChat();
        final int previousRenders = renders;
        visibility.detach(chat);
        finishCheck();
        assertEquals(previousRenders, renders);
        assertEquals(0, checks);
        assertTrue(worker.isEmpty());
    }

    @Test
    public void unavailableLookupIsRetriedOnReopen() {
        available = null;
        selectChat();
        finishCheck();
        assertFalse(isVisible(chat));
        visibility.detach(chat);

        available = true;
        selectChat();
        finishCheck();
        assertTrue(isVisible(chat));
        assertEquals(2, checks);
    }

    @Test
    public void destroyUnsubscribesAndDiscardsAnInFlightResult() {
        available = true;
        selectChat();
        worker.remove().run();
        final int previousRenders = renders;
        final var listener = database.listener;
        visibility.destroy();
        assertNull(database.listener);
        listener.onAttachmentsChanged("account", jid);
        main.remove().run();
        assertTrue(main.isEmpty());
        assertTrue(worker.isEmpty());
        assertFalse(isVisible(chat));
        assertEquals(previousRenders, renders);
    }

    private boolean isVisible(final Object owner) {
        return visibility.isVisibleFor(owner, "account", jid);
    }

    private void selectChat() {
        select(chat, "account", jid);
    }

    private void select(final Object owner, final String account, final Jid jid) {
        visibility.select(owner, database, account, jid, current -> {
            assertTrue(current.getAsBoolean());
            checks++;
            return available;
        }, () -> renders++);
    }

    private void finishCheck() {
        worker.remove().run();
        main.remove().run();
    }

    private static final class Backend extends DatabaseBackendStub {
        private AttachmentChangeListener listener;
        private int registrations;

        @Override
        public void addAttachmentChangeListener(final AttachmentChangeListener candidate) {
            listener = candidate;
            registrations++;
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
