package eu.siacs.conversations.xml;

import static org.junit.Assert.*;
import eu.siacs.conversations.xmpp.xml.security.XmlObservation;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class XmlObservationTest {
    private static final String HEADER = "<stream:stream xmlns='jabber:client' "
            + "xmlns:stream='http://etherx.jabber.org/streams'>";
    private static final String END = "</stream:stream>";

    @Before public void start() {
        XmlObservation.resetCounters();
        XmlObservation.setEnabled(true);
    }

    @After public void stop() throws Exception {
        XmlObservation.setEnabled(false);
        awaitWorkers();
        XmlObservation.resetCounters();
    }

    private static String awaitWorkers() throws Exception {
        for (int i = 0; i < 500; i++) {
            String report = XmlObservation.report();
            if (report.contains("workers_active=0\n")) return report;
            Thread.sleep(10);
        }
        throw new AssertionError("XML observer failed to stop");
    }

    private static ByteArrayInputStream bytes(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void wouldRejectDoesNotInterruptLegacyDispatchOrExposeContent() throws Exception {
        try (XmlReader reader = XmlReader.forObservationStream()) {
            reader.setInputStream(bytes(HEADER + "<presence/><!-- private-marker -->"
                    + "<message from='private@example.org'><body>secret-text</body></message>" + END));
            assertTrue(reader.readTag().isStart("stream"));
            assertTrue(reader.readTag().isStart("presence"));
            assertTrue(reader.readTag().isEnd("presence"));
            assertTrue(reader.readTag().isStart("message"));
            assertTrue(reader.readTag().isStart("body"));
            assertEquals("secret-text", reader.readTag().getName());
        }
        String report = awaitWorkers();
        assertTrue(report, report.contains("would_reject.restricted-xml=1"));
        assertTrue(report.contains("rule.COMMENT=1"));
        assertTrue(report.contains("top_level_elements_completed=1"));
        assertFalse(report.contains("private"));
        assertFalse(report.contains("secret-text"));
    }

    @Test public void streamRestartDoesNotInventMalformedXml() throws Exception {
        try (XmlReader reader = XmlReader.forObservationStream()) {
            reader.setInputStream(bytes(HEADER + "<iq/>"));
            reader.readTag();
            reader.setInputStream(bytes(HEADER + "<message/>" + END));
            while (reader.readTag() != null) { }
        }
        String report = awaitWorkers();
        assertTrue(report, report.contains("streams_started=2"));
        assertTrue(report, report.contains("would_reject.not-well-formed=0"));
        assertTrue(report, report.contains("observer_errors=0"));
    }

    @Test public void depthWarningDoesNotReplaceTheProductionLimit() throws Exception {
        // maxDepth is 64: 65 nested <x> below the stream exceeds it. Consume tags without the
        // lenient readElement recursion so the observation side-channel reports the DEPTH warning.
        String xml = HEADER + "<x>".repeat(65) + "</x>".repeat(65) + END;
        try (XmlReader reader = XmlReader.forObservationStream()) {
            reader.setInputStream(bytes(xml));
            reader.readTag();
            while (reader.readTag() != null) { }
        }
        String report = awaitWorkers();
        assertTrue(report, report.contains("rule.DEPTH=1"));
        assertTrue(report.contains("would_reject.resource-constraint=1"));
    }

    @Test public void storedFragmentsAndDisabledStreamsAreNotObserved() throws Exception {
        try (XmlReader fragment = new XmlReader()) {
            fragment.setInputStream(bytes("<x/>"));
            fragment.readTag();
        }
        XmlObservation.setEnabled(false);
        try (XmlReader network = XmlReader.forObservationStream()) {
            network.setInputStream(bytes(HEADER + END));
            network.readTag();
        }
        assertTrue(awaitWorkers().contains("streams_started=0"));
    }

    @Test public void overloadAndDisableDoNotCloseTheSource() throws Exception {
        byte[] input = new byte[300000];
        XmlObservation observer = XmlObservation.open(new ByteArrayInputStream(input));
        assertNotNull(observer);
        assertEquals(input.length, observer.read(new byte[input.length]));
        assertTrue(awaitWorkers().contains("streams_stopped_backlog=1"));
        XmlObservation next = XmlObservation.open(bytes("ok"));
        XmlObservation.setEnabled(false);
        assertEquals('o', next.read());
        assertEquals('k', next.read());
        awaitWorkers();
        XmlObservation.resetCounters();
        assertTrue(XmlObservation.report().contains("streams_stopped_backlog=0"));
    }
}
