package eu.siacs.conversations.xml;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import im.conversations.android.xmpp.model.stanza.Message;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class GuardedStanzaWriterTest {
    @Test
    public void guardedWriteFailureClosesTheStream() throws Exception {
        final TagWriter writer = new TagWriter();
        final var closed = new CountDownLatch(1);
        writer.setOutputStream(new OutputStream() {
            @Override public void write(int value) throws IOException {
                throw new IOException("injected socket write failure");
            }
        });
        try {
            final var correction = new Message();
            correction.setBody("guarded-body");
            writer.writeStanzaAsync(correction, () -> true, closed::countDown);
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertTrue(writer.await(5, TimeUnit.SECONDS));
        } finally {
            writer.forceClose();
        }
    }

    @Test
    public void revokedCountedStanzaClosesStreamWithoutWritingItOrLaterStanzas() throws Exception {
        final TagWriter writer = new TagWriter();
        final var output = new ByteArrayOutputStream();
        writer.setOutputStream(output);
        final var entered = new CountDownLatch(1);
        final var allowDecision = new CountDownLatch(1);
        final var closed = new CountDownLatch(1);
        final var allowed = new AtomicBoolean(true);
        final var correction = new Message();
        correction.setBody("guarded-body");
        final var later = new Message();
        later.setBody("later-body");
        try {
            writer.writeStanzaAsync(correction, () -> {
                entered.countDown();
                try {
                    return allowDecision.await(5, TimeUnit.SECONDS) && allowed.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }, closed::countDown);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            writer.writeStanzaAsync(later);
            allowed.set(false);
            allowDecision.countDown();
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertTrue(writer.await(5, TimeUnit.SECONDS));
            final String written = output.toString(StandardCharsets.UTF_8.name());
            assertFalse(written.contains("guarded-body"));
            assertFalse(written.contains("later-body"));
        } finally {
            allowDecision.countDown();
            writer.forceClose();
        }
    }
}
