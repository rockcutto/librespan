package eu.siacs.conversations.xml;

import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.xmpp.xml.security.TerminalXmlWriteGate;
import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition;
import im.conversations.android.xmpp.model.StreamElement;

public class TagWriter {

    private volatile OutputStreamWriter outputStream;
    private volatile boolean finished = false;

    private final TerminalXmlWriteGate xmlWriteGate;

    private record QueuedStanza(StreamElement stanza, java.util.function.BooleanSupplier admit,
                                Runnable closeStream, Runnable written, Runnable failed) {}
    private final LinkedBlockingQueue<QueuedStanza> writeQueue = new LinkedBlockingQueue<>();
    private volatile CountDownLatch stanzaWriterCountDownLatch = null;

    private final Thread asyncStanzaWriter = new Thread() {

        @Override
        public void run() {
            stanzaWriterCountDownLatch = new CountDownLatch(1);
            while (!isInterrupted()) {
                if (finished && writeQueue.isEmpty()) {
                    break;
                }
                QueuedStanza output = null;
                try {
                    output = writeQueue.take();
                    if (output.admit() != null && !output.admit().getAsBoolean()) {
                        // On a counted stream a skipped stanza would desynchronize every later h.
                        throw new IOException("Counted stanza admission was revoked");
                    }
                    if (xmlWriteGate == null) {
                        outputStream.write(output.stanza().toString());
                        if (output.written() != null || writeQueue.isEmpty()) {
                            outputStream.flush();
                        }
                    } else {
                        xmlWriteGate.write(
                                outputStream,
                                output.stanza().toString(),
                                output.written() != null || writeQueue.isEmpty());
                    }
                    if (output.written() != null) output.written().run();
                } catch (Exception e) {
                    finish();
                    if (output != null && output.failed() != null) output.failed().run();
                    if (output != null && output.closeStream() != null
                            && (xmlWriteGate == null || !xmlWriteGate.isTerminal())) {
                        // A failed guarded write also leaves the peer's handled count uncertain.
                        output.closeStream().run();
                    }
                    break;
                }
            }
            final var abandoned = new java.util.ArrayList<QueuedStanza>();
            synchronized (writeQueue) {
                finished = true;
                writeQueue.drainTo(abandoned);
            }
            try {
                for (final var output : abandoned) {
                    if (output.failed() != null) output.failed().run();
                }
            } finally {
                stanzaWriterCountDownLatch.countDown();
            }
        }

    };

    public TagWriter() {
        this(Config.XMPP_XML_SECURITY_LAYER);
    }

    TagWriter(final boolean xmlSecurityLayer) {
        this.xmlWriteGate = xmlSecurityLayer ? new TerminalXmlWriteGate() : null;
    }

    public synchronized void setOutputStream(OutputStream out) throws IOException {
        if (out == null) {
            throw new IOException();
        }
        this.outputStream = new OutputStreamWriter(
                out,
                StandardCharsets.UTF_8
                        .newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT));
    }

    public void beginDocument() throws IOException {
        if (outputStream == null) {
            throw new IOException("output stream was null");
        }
        if (xmlWriteGate == null) {
            outputStream.write("<?xml version='1.0'?>");
        } else {
            xmlWriteGate.write(
                    outputStream, "<?xml version='1.0'?>", false);
        }
    }

    public void writeTag(final Tag tag) throws IOException {
        writeTag(tag, true);
    }

    public synchronized void writeTag(final Tag tag, final boolean flush) throws IOException {
        if (outputStream == null) {
            throw new IOException("output stream was null");
        }
        if (xmlWriteGate == null) {
            outputStream.write(tag.toString());
            if (flush) {
                outputStream.flush();
            }
        } else {
            xmlWriteGate.write(outputStream, tag.toString(), flush);
        }
    }

    public synchronized void writeElement(final StreamElement element) throws IOException {
        if (outputStream == null) {
            throw new IOException("output stream was null");
        }
        if (xmlWriteGate == null) {
            outputStream.write(element.toString());
            outputStream.flush();
        } else {
            xmlWriteGate.write(outputStream, element.toString(), true);
        }
    }

    public void writeStanzaAsync(StreamElement stanza) {
        writeStanzaAsync(stanza, null, null);
    }

    public void writeStanzaAsync(StreamElement stanza, java.util.function.BooleanSupplier admit,
                                 Runnable closeStream) {
        if (!enqueue(new QueuedStanza(stanza, admit, closeStream, null, null))) {
            Log.d(Config.LOGTAG, "attempting to write stanza to unavailable TagWriter");
        }
    }

    public boolean writeTrackedStanzaAsync(StreamElement stanza, Runnable written, Runnable failed,
                                           Runnable closeStream) {
        return enqueue(new QueuedStanza(stanza, null, closeStream, written, failed));
    }

    private boolean enqueue(QueuedStanza stanza) {
        synchronized (writeQueue) {
            if (finished || outputStream == null
                    || (xmlWriteGate != null && xmlWriteGate.isTerminal())) {
                return false;
            }
            if (asyncStanzaWriter.getState() == Thread.State.NEW) asyncStanzaWriter.start();
            return writeQueue.offer(stanza);
        }
    }

    public boolean writeTerminalXmlError(
            final XmlStreamErrorCondition condition) {
        if (xmlWriteGate == null) return false;
        try {
            return xmlWriteGate.terminate(outputStream, condition);
        } finally {
            finish();
            asyncStanzaWriter.interrupt();
        }
    }

    public void finish() {
        synchronized (writeQueue) {
            this.finished = true;
        }
    }

    public boolean await(long timeout, TimeUnit timeunit) throws InterruptedException {
        if (stanzaWriterCountDownLatch == null) {
            return true;
        } else {
            return stanzaWriterCountDownLatch.await(timeout, timeunit);
        }
    }

    public boolean isActive() {
        return outputStream != null;
    }

    public synchronized void forceClose() {
        finish();
        asyncStanzaWriter.interrupt();
        if (outputStream != null) {
            try {
                outputStream.close();
            } catch (IOException e) {
                //ignoring
            }
        }
        outputStream = null;
    }
}
