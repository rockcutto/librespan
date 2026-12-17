package eu.siacs.conversations.xml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition;
import im.conversations.android.xmpp.model.stanza.Message;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** Verifies the terminal stream-error path of {@link TagWriter} with the XML layer enabled. */
@RunWith(RobolectricTestRunner.class)
public class TagWriterTerminalXmlErrorTest {
    private static final String RESTRICTED =
            "<stream:error><restricted-xml xmlns='urn:ietf:params:xml:ns:xmpp-streams'/>"
                    + "</stream:error></stream:stream>";

    private static Message message(final String body) {
        final Message message = new Message();
        message.setBody(body);
        return message;
    }

    @Test
    public void terminalErrorIsWrittenOnceAfterTheLastCompleteStanza() throws Exception {
        final TagWriter writer = new TagWriter(true);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        writer.setOutputStream(output);

        writer.writeElement(message("before"));
        assertTrue(writer.writeTerminalXmlError(XmlStreamErrorCondition.RESTRICTED_XML));
        assertFalse(writer.writeTerminalXmlError(XmlStreamErrorCondition.NOT_WELL_FORMED));

        final String written = output.toString(StandardCharsets.UTF_8.name());
        assertTrue(written, written.endsWith("</message>" + RESTRICTED));
        assertEquals(1, written.split("<stream:error>", -1).length - 1);
    }

    @Test
    public void nothingIsWrittenAfterTheTerminalError() throws Exception {
        final TagWriter writer = new TagWriter(true);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        writer.setOutputStream(output);
        assertTrue(writer.writeTerminalXmlError(XmlStreamErrorCondition.NOT_WELL_FORMED));
        final int size = output.size();

        try {
            writer.writeElement(message("late"));
            fail("synchronous write after terminal error");
        } catch (final IOException expected) {
            // fail closed
        }
        try {
            writer.writeTag(Tag.end("stream:stream"));
            fail("closing tag after terminal error");
        } catch (final IOException expected) {
            // The error frame already closed the stream.
        }
        final AtomicInteger failed = new AtomicInteger();
        assertFalse(
                writer.writeTrackedStanzaAsync(message("queued"), null, failed::incrementAndGet, null));
        writer.writeStanzaAsync(message("async"));

        assertEquals(size, output.size());
        assertEquals(0, failed.get());
    }

    @Test
    public void disabledLayerNeverWritesATerminalError() throws Exception {
        final TagWriter writer = new TagWriter(false);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        writer.setOutputStream(output);

        assertFalse(writer.writeTerminalXmlError(XmlStreamErrorCondition.RESTRICTED_XML));
        writer.writeElement(message("still-open"));

        assertTrue(output.toString(StandardCharsets.UTF_8.name()).contains("still-open"));
    }

    @Test
    public void terminalErrorWithoutAnOutputStreamIsHarmless() {
        final TagWriter writer = new TagWriter(true);
        assertFalse(writer.writeTerminalXmlError(XmlStreamErrorCondition.RESTRICTED_XML));
        assertFalse(writer.isActive());
    }

    /** A write that was already in flight when the stream was rejected must finish intact. */
    @Test
    public void queuedStanzaAfterTerminalErrorFailsWithoutRunningCloseStream() throws Exception {
        final TagWriter writer = new TagWriter(true);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        writer.setOutputStream(
                new OutputStream() {
                    @Override
                    public void write(final int value) {
                        sink.write(value);
                    }

                    @Override
                    public void write(final byte[] b, final int off, final int len) {
                        entered.countDown();
                        while (true) {
                            try {
                                if (release.await(50, TimeUnit.MILLISECONDS)) break;
                            } catch (final InterruptedException ignored) {
                                // Model a socket write that does not react to interruption.
                            }
                        }
                        sink.write(b, off, len);
                    }
                });

        final AtomicInteger firstWritten = new AtomicInteger();
        final AtomicInteger secondFailed = new AtomicInteger();
        final AtomicInteger closeStream = new AtomicInteger();
        try {
            assertTrue(
                    writer.writeTrackedStanzaAsync(
                            message("first"), firstWritten::incrementAndGet, null, closeStream::incrementAndGet));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(
                    writer.writeTrackedStanzaAsync(
                            message("second"), null, secondFailed::incrementAndGet, closeStream::incrementAndGet));

            // The blocked write holds the gate, so the frame times out instead of interleaving.
            assertFalse(writer.writeTerminalXmlError(XmlStreamErrorCondition.RESOURCE_CONSTRAINT));
            release.countDown();
            assertTrue(writer.await(5, TimeUnit.SECONDS));

            final String written = sink.toString(StandardCharsets.UTF_8.name());
            assertTrue(written.contains("first"));
            assertFalse(written.contains("second"));
            assertFalse(written.contains("stream:error"));
            assertEquals(1, secondFailed.get());
            assertEquals("closeStream would send a second </stream:stream>", 0, closeStream.get());
        } finally {
            release.countDown();
            writer.forceClose();
        }
    }
}
