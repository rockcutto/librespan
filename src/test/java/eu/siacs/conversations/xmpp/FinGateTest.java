package eu.siacs.conversations.xmpp;

import static org.junit.Assert.*;
import org.junit.Test;

/**
 * Regression coverage for the narrowed FIN gate: a MAM FIN must wait only for its own page's
 * in-flight durable work, never for the whole shared SCS worker, and completing the FIN's SM slot
 * ahead of an unrelated lower slot must not advance the stream-management acknowledgement.
 */
public class FinGateTest {

    @Test public void finDefersOnlyWhenItsOwnPageHasInFlightWork() {
        // The FIN carries an SM slot (registeredInboundIq) but the page has no in-flight result.
        // This is the previously-slow "empty/filtered page" case: do not defer onto the shared worker.
        assertFalse(XmppConnection.shouldDeferFin(true, false));
        // No inbound IQ registered (e.g. legacy path): never defer.
        assertFalse(XmppConnection.shouldDeferFin(false, true));
        assertFalse(XmppConnection.shouldDeferFin(false, false));
        // A registered FIN whose own page still has results being durably written: defer.
        assertTrue(XmppConnection.shouldDeferFin(true, true));
    }

    @Test public void completingFinSlotOutOfOrderNeverAdvancesAckAcrossUnfinishedResult() {
        var sm = new InboundSmSequence();
        sm.reset(0);
        int otherResult = sm.receive(true); // unrelated page result, still in-flight (lower slot)
        int fin = sm.receive(true);         // this page's FIN, whose own work is already durable

        // Immediate path: the FIN slot completes while the lower slot is unfinished.
        assertEquals(0, sm.complete(fin));
        assertFalse(sm.shouldSendDeferredAck());
        assertEquals(0, sm.requestAck()); // ACK still held at the unfinished lower slot

        // Once the unrelated result finishes, the prefix (including the FIN) advances.
        assertEquals(2, sm.complete(otherResult));
        assertTrue(sm.shouldSendDeferredAck());
    }
}
