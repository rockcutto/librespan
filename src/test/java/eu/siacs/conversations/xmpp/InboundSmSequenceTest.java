package eu.siacs.conversations.xmpp;

import static org.junit.Assert.*;
import org.junit.Test;

public class InboundSmSequenceTest {
    @Test public void acknowledgementNeverCrossesAnUnfinishedSlot() {
        var sm = new InboundSmSequence();
        sm.reset(4);
        int archive = sm.receive(true);
        int live = sm.receive(true);
        sm.receive(false); // Synchronous IQ follows both messages.
        assertEquals(4, sm.requestAck());
        assertEquals(4, sm.complete(live));
        assertFalse(sm.shouldSendDeferredAck());
        assertEquals(7, sm.complete(archive));
        assertTrue(sm.shouldSendDeferredAck());
        assertFalse(sm.shouldSendDeferredAck());
    }

    @Test public void successiveRequestsSeeEachAvailablePrefix() {
        var sm = new InboundSmSequence();
        int first = sm.receive(true);
        int second = sm.receive(true);
        assertEquals(0, sm.requestAck());
        assertEquals(1, sm.complete(first));
        assertEquals(1, sm.requestAck());
        assertEquals(2, sm.complete(second));
        assertTrue(sm.shouldSendDeferredAck());
    }

    @Test public void resumeReusesTheUnacknowledgedDeliverySlot() {
        var sm = new InboundSmSequence();
        int settled = sm.receive(true);
        int interrupted = sm.receive(true);
        int alreadyWritten = sm.receive(true);
        assertEquals(1, sm.complete(settled));
        assertEquals(1, sm.complete(alreadyWritten));
        assertEquals(1, sm.requestAck());

        sm.reset(sm.handled());
        assertFalse(sm.shouldSendDeferredAck());
        assertEquals(interrupted, sm.receive(true));
        assertEquals(alreadyWritten, sm.receive(true));
        assertEquals(1, sm.complete(alreadyWritten));
        assertEquals(3, sm.complete(interrupted));
    }
}
