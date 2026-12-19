package eu.siacs.conversations.xmpp.xml.security;

import android.util.Xml;
import eu.siacs.conversations.xml.Tag;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Inbound only. A worker owns its parser and a bounded copy, never the socket or dispatcher. */
public final class XmlObservation extends FilterInputStream {
    public static final String PREFERENCE = "xml_observation_enabled";
    private static final int MAX_WORKERS = 4;
    private static final Set<Mirror> workers = new HashSet<>();
    private static final AtomicLong frames = new AtomicLong();
    private static final long[] rejected = new long[XmlStreamErrorCondition.values().length];
    private static final long[] rules = new long[XmlRule.values().length];
    private static long streams, skipped, overflow, failures;
    private static volatile boolean enabled;

    private final Mirror mirror;

    private XmlObservation(InputStream source, Mirror mirror) {
        super(source);
        this.mirror = mirror;
    }

    public static synchronized void setEnabled(boolean value) {
        enabled = value;
        if (!value) for (Mirror worker : workers) worker.cancel();
    }

    public static boolean isEnabled() { return enabled; }

    public static synchronized void resetCounters() {
        streams = skipped = overflow = failures = 0;
        frames.set(0);
        Arrays.fill(rejected, 0);
        Arrays.fill(rules, 0);
    }

    public static synchronized long[] summary() {
        long total = 0;
        for (long value : rejected) total += value;
        return new long[]{streams, frames.get(), total, skipped + overflow + failures};
    }

    public static synchronized String report() {
        final StringBuilder out = new StringBuilder("LibreSpan XML observation v1\n")
                .append("enforcement=").append(eu.siacs.conversations.Config.XMPP_XML_SECURITY_LAYER)
                .append("\nobservation=").append(enabled)
                .append("\nstreams_started=").append(streams)
                .append("\nworkers_active=").append(workers.size())
                .append("\ntop_level_elements_completed=").append(frames.get())
                .append("\nstreams_skipped_capacity=").append(skipped)
                .append("\nstreams_stopped_backlog=").append(overflow)
                .append("\nobserver_errors=").append(failures).append('\n');
        for (XmlStreamErrorCondition condition : XmlStreamErrorCondition.values()) {
            out.append("would_reject.").append(condition.getWireName())
                    .append('=').append(rejected[condition.ordinal()]).append('\n');
        }
        for (XmlRule rule : XmlRule.values()) {
            if (rules[rule.ordinal()] != 0) {
                out.append("rule.").append(rule.name()).append('=').append(rules[rule.ordinal()]).append('\n');
            }
        }
        return out.append("First strict rejection per observed stream, including restarts.\n")
                .append("Counters only. Truncated observations are not proof of acceptance.\n").toString();
    }

    public static synchronized XmlObservation open(InputStream source) {
        if (!enabled) return null;
        if (workers.size() >= MAX_WORKERS) {
            skipped++;
            return null;
        }
        Mirror worker = null;
        try {
            worker = new Mirror();
            workers.add(worker);
            final XmlObservation tap = new XmlObservation(source, worker);
            final Thread thread = new Thread(worker, "xmpp-xml-observer");
            thread.setDaemon(true);
            thread.start();
            streams++;
            return tap;
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            workers.remove(worker);
            failures++;
            return null;
        }
    }

    @Override public int read() throws IOException {
        final int b = in.read();
        if (b == -1) finish();
        else if (!mirror.done) offer(new byte[]{(byte)b}, 0, 1);
        return b;
    }

    @Override public int read(byte[] buffer, int offset, int count) throws IOException {
        final int n = in.read(buffer, offset, count);
        if (n == -1) finish();
        else if (n > 0 && !mirror.done) offer(buffer, offset, n);
        return n;
    }

    private void offer(byte[] data, int offset, int count) {
        if (!mirror.offer(data, offset, count)) {
            synchronized (XmlObservation.class) { overflow++; }
        }
    }

    /** Stream restart, socket close or EOF. Never close the transport. */
    public void finish() { mirror.finish(); }

    private static final class Mirror extends InputStream implements Runnable {
        private byte[] ring = new byte[256 * 1024];
        private int head, size;
        private volatile boolean done;
        private volatile boolean cancelled;

        // Only bounded copies under this monitor. Never wait for space on the XMPP thread.
        synchronized boolean offer(byte[] bytes, int off, int len) {
            if (done) return true;
            if (len > ring.length - size) {
                cancel();
                return false;
            }
            int tail = (head + size) % ring.length;
            int first = Math.min(len, ring.length - tail);
            System.arraycopy(bytes, off, ring, tail, first);
            System.arraycopy(bytes, off + first, ring, 0, len - first);
            size += len;
            notifyAll();
            return true;
        }

        synchronized void finish() {
            done = true;
            notifyAll();
        }

        synchronized void cancel() {
            cancelled = true;
            size = 0;
            ring = null;
            finish();
        }

        @Override public synchronized int read(byte[] target, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (size == 0 && !done) {
                try { wait(); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            // An XMPP restart does not necessarily end with a closing XML tag.
            // Do not feed a synthetic EOF into the parser and count a false rejection.
            if (size == 0) throw new InterruptedIOException();
            int n = Math.min(len, Math.min(size, ring.length - head));
            System.arraycopy(ring, head, target, off, n);
            Arrays.fill(ring, head, head + n, (byte)0);
            head = (head + n) % ring.length;
            size -= n;
            return n;
        }

        @Override public int read() throws IOException {
            final byte[] one = new byte[1];
            read(one, 0, 1);
            return one[0] & 255;
        }

        @Override public void run() {
            try {
                final StrictXmlTokenReader parser = new StrictXmlTokenReader(Xml.newPullParser());
                parser.setInput(new InputStreamReader(this, StandardCharsets.UTF_8.newDecoder()));
                int depth = 0;
                while (!cancelled) {
                    final Tag tag = parser.readTag();
                    if (tag == null) break;
                    if (tag.isNo()) continue;
                    if (tag.isStart(tag.getName())) depth++;
                    else if (--depth == 1) frames.incrementAndGet();
                    if (depth == 0) break;
                }
            } catch (XmlProtocolException rejection) {
                synchronized (XmlObservation.class) {
                    if (!cancelled) {
                        rejected[rejection.getCondition().ordinal()]++;
                        if (rejection.getRule() != null) rules[rejection.getRule().ordinal()]++;
                    }
                }
            } catch (InterruptedIOException finished) {
                // Observation ended without a protocol verdict.
            } catch (Exception | StackOverflowError unavailable) {
                synchronized (XmlObservation.class) { if (!cancelled) failures++; }
            } finally {
                cancel();
                synchronized (XmlObservation.class) { workers.remove(this); }
            }
        }
    }
}
