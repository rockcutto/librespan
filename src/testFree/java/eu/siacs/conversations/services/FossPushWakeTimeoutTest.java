package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xmpp.XmppConnection;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Real Push callback ownership and durable store; executor dispatch is controlled. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class, manifest=Config.NONE, sdk=28)
public class FossPushWakeTimeoutTest {
    static final class Service extends FossPushReliabilityFixture.Service {
        int recoveryRequests;
        BooleanSupplier pending;
        Consumer<Boolean> completion;
        @Override void observeFossPushWake(Account account, String owner, long version, boolean pending, boolean ready) {}
        @Override boolean requestFossPushReconnect(Account account, XmppConnection connection,
                long generation, long packetAtProbe, PushDeliveryDiagnostics.WakeTrace trace,
                BooleanSupplier stillPending, Consumer<Boolean> finished) {
            recoveryRequests++; pending = stillPending; completion = finished; return true;
        }
    }
    static final class Setup {
        final FossPushReliabilityFixture f = new FossPushReliabilityFixture();
        final FossPushReliabilityFixture.Online account = new FossPushReliabilityFixture.Online();
        final Service service = new Service();
        final XmppConnection connection = new XmppConnection(account, service);
        final FossPushStore.Record record = f.ready(account.getUuid());
        final PushManagementService manager = new PushManagementService(service, f.store);
        Setup() {
            account.setXmppConnection(connection);
            f.store.acceptWake(record, 100);
            manager.confirmPendingWake(account);
        }
        void expire() throws Exception {
            Field map = PushManagementService.class.getDeclaredField("wakePings"); map.setAccessible(true);
            Object probe = ((Map<?,?>) map.get(manager)).get(account.getUuid());
            Field deadline = probe.getClass().getDeclaredField("deadline"); deadline.setAccessible(true);
            deadline.setLong(probe, 0L);
        }
        void changeTransportGeneration() throws Exception {
            Field field = XmppConnection.class.getDeclaredField("connectionAttemptGeneration");
            field.setAccessible(true); field.setLong(connection, connection.getConnectionAttemptGeneration() + 1);
        }
        void timeout() { service.callbacks.get(0).accept(new Iq(Iq.Type.TIMEOUT)); }
    }
    @Test public void expiredProbeQueuesExactlyOneDecisionAndRetainsDurableWake() throws Exception {
        Setup s = new Setup(); s.expire(); s.timeout();
        assertEquals(1, s.service.recoveryRequests); assertTrue(s.service.pending.getAsBoolean());
        s.manager.confirmPendingWake(s.account); s.timeout();
        assertEquals(1, s.service.requests.size()); assertEquals(1, s.service.recoveryRequests);
        assertTrue(s.f.store.read(s.account.getUuid()).pendingWake);
        s.service.completion.accept(true); // service observed newer packet: probe again, not confirm
        assertEquals(2, s.service.requests.size());
        assertTrue(s.f.store.read(s.account.getUuid()).pendingWake);
        s.service.callbacks.get(1).accept(s.service.result(1));
        assertFalse(s.f.store.read(s.account.getUuid()).pendingWake);
    }
    @Test public void periodicPassDoesNotDiscardExpiredProbeAndLateResultCancelsDecision() throws Exception {
        Setup s = new Setup(); s.expire(); s.manager.confirmPendingWake(s.account);
        assertEquals(1, s.service.requests.size()); assertEquals(1, s.service.recoveryRequests);
        s.service.callbacks.get(0).accept(s.service.result(0));
        assertFalse(s.service.pending.getAsBoolean());
        assertFalse(s.f.store.read(s.account.getUuid()).pendingWake);
        s.service.completion.accept(false);
    }
    @Test public void oldTimeoutOnReusedConnectionObjectDoesNotQueueReconnect() throws Exception {
        Setup s = new Setup(); s.expire(); s.changeTransportGeneration(); s.timeout();
        assertEquals(0, s.service.recoveryRequests);
        assertTrue(s.f.store.read(s.account.getUuid()).pendingWake);
        s.manager.confirmPendingWake(s.account); assertEquals(2, s.service.requests.size());
    }
    @Test public void queuedDecisionIsInvalidatedByTransportChange() throws Exception {
        Setup s = new Setup(); s.expire(); s.timeout(); assertTrue(s.service.pending.getAsBoolean());
        s.changeTransportGeneration(); assertFalse(s.service.pending.getAsBoolean());
        s.manager.confirmPendingWake(s.account); assertEquals(2, s.service.requests.size());
        s.service.completion.accept(false); // old completion must not remove replacement probe
        s.manager.confirmPendingWake(s.account); assertEquals(2, s.service.requests.size());
    }
    @Test public void earlyTimeoutFromRegistryClearDoesNotForceReconnect() {
        Setup s = new Setup(); s.timeout(); assertEquals(0, s.service.recoveryRequests);
        assertTrue(s.f.store.read(s.account.getUuid()).pendingWake);
    }
}
