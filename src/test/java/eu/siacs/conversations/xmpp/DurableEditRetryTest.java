package eu.siacs.conversations.xmpp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class DurableEditRetryTest {
    @Test
    public void onlyOneRetryForSameWireAfterReflectionDeadline() {
        long deadline = XmppConnection.DURABLE_EDIT_REFLECTION_TIMEOUT_MS;
        assertFalse(XmppConnection.mayQueueDurableEdit("E1", "E1", 1, deadline - 1));
        assertTrue(XmppConnection.mayQueueDurableEdit("E1", "E1", 1, deadline));
        assertFalse(XmppConnection.mayQueueDurableEdit("E1", "E1", 2, Long.MAX_VALUE));
        assertTrue(XmppConnection.mayQueueDurableEdit("E2", "E1", 2, 0));
    }
}
