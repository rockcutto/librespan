package eu.siacs.conversations.entities;

import static org.junit.Assert.*;

import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.ui.util.TimelineRefreshGate;
import eu.siacs.conversations.xmpp.Jid;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class MessageRetractionPresentationTest {

    private Message message() {
        final Account account =
                new Account(Jid.of("me@example.test"), "");
        final Conversation room = new Conversation(
                "Room",
                account,
                Jid.of("room@conference.example"),
                Conversation.MODE_MULTI,
                null);

        return new Message(
                room, "sensitive text",
                Message.ENCRYPTION_NONE,
                Message.STATUS_RECEIVED);
    }

    @Test
    public void retractionClearsResidentPlaintext() {
        final Message message = message();

        message.markRetracted();

        assertTrue(message.isRetracted());
        assertFalse(message.isModerated());
        assertEquals("", message.getBody());
        assertEquals("", message.getBodyForDisplaying().toString());
        assertEquals("", message.getBodyForSecurePublication());
    }

    @Test
    public void staleSettersCannotRestoreText() {
        final Message message = message();

        message.markRetracted();
        message.setBody("restored secret");
        message.appendBody("another secret");

        assertEquals("", message.getBody());
        assertEquals("", message.getBodyForSecurePublication());
        assertEquals("", message.getContentValues()
                .getAsString(Message.BODY));
    }

    @Test
    public void retractionIsIdempotent() {
        final Message message = message();

        message.markRetracted();
        message.markRetracted();

        assertTrue(message.isRetracted());
        assertFalse(message.isRetractionRetired());
        assertEquals("", message.getBody());
    }

    @Test
    public void ordinaryMessagesRemainWritable() {
        final Message message = message();

        message.setBody("updated");

        assertFalse(message.isRetracted());
        assertEquals("updated", message.getBody());
    }

    @Test
    public void timelinePolicyDoesNotWaitForMessageMonitorAndStillHonorsRetraction() throws Exception {
        final Message message = message();
        message.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
        message.setVerifiedProtectedBody("verified secret");
        final var executor = Executors.newFixedThreadPool(2);
        final var entered = new CountDownLatch(1);
        final var retire = new CountDownLatch(1);
        final var retired = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try {
            final var owner = executor.submit(() -> {
                synchronized (message) {
                    entered.countDown();
                    retire.await();
                    message.markRetracted();
                    retired.countDown();
                    release.await();
                }
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            final java.util.concurrent.Callable<Boolean> mayDefer = () ->
                    TimelineRefreshGate.shouldDeferRebuild(
                            TimelineRefreshGate.RefreshAction.REBUILD, false, false,
                            () -> true, message::isRetractedForTimelinePolicy);
            assertTrue(executor.submit(mayDefer).get(5, TimeUnit.SECONDS));
            retire.countDown();
            assertTrue(retired.await(5, TimeUnit.SECONDS));
            assertFalse(executor.submit(mayDefer).get(5, TimeUnit.SECONDS));
            assertFalse("monitor must still be held", owner.isDone());
            release.countDown();
            owner.get(5, TimeUnit.SECONDS);

            // The hint does not replace the authoritative, synchronized SCS checks.
            assertTrue(message.isRetracted());
            assertEquals("", message.getBody());
            assertNull(message.getVerifiedProtectedBodyOrNull());
            message.setVerifiedProtectedBody("late publication");
            assertNull(message.getVerifiedProtectedBodyOrNull());
        } finally {
            retire.countDown();
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
