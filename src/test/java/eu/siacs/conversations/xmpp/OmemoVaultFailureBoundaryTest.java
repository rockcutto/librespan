package eu.siacs.conversations.xmpp;

import static org.junit.Assert.*;

import android.app.Application;
import android.os.SystemClock;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.storage.secure.OmemoSessionVaultException;
import java.lang.reflect.Field;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 28)
public class OmemoVaultFailureBoundaryTest {
    static class Service extends XmppConnectionService {
        Service() { attachBaseContext(RuntimeEnvironment.getApplication()); }
    }

    private final Account account = new Account(Jid.of("fixture@example.test/device"), "fixture");
    private boolean vaultAvailable = true;
    private final XmppConnection connection = new XmppConnection(account, new Service()) {
        @Override boolean isOmemoVaultAvailable() { return vaultAvailable; }
    };

    private Field field(String name) throws Exception {
        Field field = XmppConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    @Before public void ownAttempt() throws Exception {
        account.setXmppConnection(connection);
        field("mThread").set(connection, Thread.currentThread());
        field("connectionAttemptGeneration").setLong(connection, 7L);
        ((ThreadLocal<Long>) field("runningAttemptGeneration").get(connection)).set(7L);
        field("connectionAttemptTerminated").setBoolean(connection, false);
        field("inSmacksSession").setBoolean(connection, true);
        field("stanzasReceived").setInt(connection, 3);
    }

    private int handled() throws Exception { return field("stanzasReceived").getInt(connection); }
    private long retryAt() throws Exception {
        return ((AtomicLong) field("omemoVaultRetryAt").get(connection)).get();
    }

    @Test public void successfulHandlerAdvancesOnlyAfterItReturns() throws Exception {
        connection.handleInboundMessage(() -> {
            try { assertEquals(3, handled()); }
            catch (Exception failure) { throw new AssertionError(failure); }
        });
        assertEquals(4, handled());
    }

    @Test public void sessionWriteFailureLeavesMessageUnacknowledged() throws Exception {
        OmemoSessionVaultException failure = new OmemoSessionVaultException("WRITE_UNAVAILABLE");
        try {
            connection.handleInboundMessage(() -> { throw failure; });
            fail("must abort processing");
        } catch (OmemoSessionVaultException observed) { assertSame(failure, observed); }
        assertEquals(3, handled());
    }

    @Test public void refusedMucPersistenceLeavesTheSameSlotForResume() throws Exception {
        field("inboundSmEpoch").set(connection, java.util.UUID.randomUUID().toString());
        final String slot = connection.inboundMucDeliveryUuid();
        assertNotNull(slot);
        assertThrows(XmppConnection.InboundPersistenceException.class, () ->
                connection.handleInboundMessage(() -> { throw new XmppConnection.InboundPersistenceException(); }));
        assertEquals(3, handled());
        // TCP reconnect with a successful SM resume retains the epoch and inbound counter.
        field("connectionAttemptGeneration").setLong(connection, 8L);
        ((ThreadLocal<Long>) field("runningAttemptGeneration").get(connection)).set(8L);
        assertEquals(slot, connection.inboundMucDeliveryUuid());
        connection.handleInboundMessage(() -> assertEquals(slot, connection.inboundMucDeliveryUuid()));
        assertEquals(4, handled());
        assertNotEquals(slot, connection.inboundMucDeliveryUuid());
    }

    @Test public void persistentInboundFailuresBackOffWithoutConsumingTheSlot() throws Exception {
        field("inboundSmEpoch").set(connection, java.util.UUID.randomUUID().toString());
        final String slot = connection.inboundMucDeliveryUuid();
        for (long expected : new long[]{2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000}) {
            assertThrows(XmppConnection.InboundPersistenceException.class, () ->
                    connection.handleInboundMessage(() -> { throw new XmppConnection.InboundPersistenceException(); }));
            assertEquals(expected, connection.getInboundPersistenceRetryDelayMillis());
            assertEquals(slot, connection.inboundMucDeliveryUuid());
            assertEquals(3, handled());
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(expected));
        }
        final long previousDeadline = field("inboundPersistenceRetryAt").getLong(connection);
        assertThrows(XmppConnection.InboundPersistenceException.class, () ->
                connection.handleInboundMessage(() -> {
                    try {
                        field("connectionAttemptGeneration").setLong(connection, 8L);
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                    throw new XmppConnection.InboundPersistenceException();
                }));
        assertEquals(previousDeadline, field("inboundPersistenceRetryAt").getLong(connection));
        assertEquals(3, handled());
        ((ThreadLocal<Long>) field("runningAttemptGeneration").get(connection)).set(8L);
        connection.handleInboundMessage(() -> assertEquals(slot, connection.inboundMucDeliveryUuid()));
        assertEquals(4, handled());
        assertEquals(0, connection.getInboundPersistenceRetryDelayMillis());
        assertEquals(0, field("inboundPersistenceDelay").getLong(connection));
    }

    @Test public void supersededHandlerCannotAdvanceNewAttemptCounter() throws Exception {
        connection.handleInboundMessage(() -> {
            try { field("connectionAttemptGeneration").setLong(connection, 8L); }
            catch (Exception failure) { throw new AssertionError(failure); }
        });
        assertEquals(3, handled());
        connection.deferOmemoVaultRetry();
        assertEquals(0L, retryAt());
    }

    @Test public void noStreamManagementMeansNoCounterAdvance() throws Exception {
        field("inSmacksSession").setBoolean(connection, false);
        connection.handleInboundMessage(() -> {});
        assertEquals(3, handled());
    }

    @Test public void failedVaultWaitsAndRechecksBeforeReconnecting() throws Exception {
        connection.deferOmemoVaultRetry();
        final long deadline = retryAt();
        assertTrue(deadline > SystemClock.elapsedRealtime());
        assertEquals(1L, connection.omemoVaultRetryDelayMillis(() -> deadline - 1L,
                () -> { fail("no vault check before deadline"); return false; }));
        assertEquals(30_000L, connection.omemoVaultRetryDelayMillis(() -> deadline, () -> false));
        assertEquals(deadline + 30_000L, retryAt());
        assertEquals(0L, connection.omemoVaultRetryDelayMillis(() -> deadline + 30_000L, () -> true));
        assertEquals(0L, retryAt());
        assertEquals(0L, connection.omemoVaultRetryDelayMillis(() -> deadline + 30_001L,
                () -> { fail("healthy path must not check the vault"); return false; }));
    }

    private static im.conversations.android.xmpp.model.stanza.Message encrypted(final String id) {
        final var packet = new im.conversations.android.xmpp.model.stanza.Message();
        packet.setFrom(Jid.of("peer@example.test/device"));
        packet.setId(id);
        packet.addChild("encrypted", AxolotlService.PEP_PREFIX).setContent("fixture-ciphertext");
        return packet;
    }

    private void generation(final long value) throws Exception {
        field("connectionAttemptGeneration").setLong(connection, value);
        @SuppressWarnings("unchecked") final ThreadLocal<Long> owner =
                (ThreadLocal<Long>) field("runningAttemptGeneration").get(connection);
        owner.set(value);
    }

    private void hardReadFailure(final im.conversations.android.xmpp.model.stanza.Message packet,
            final long generation, final boolean isolate) throws Exception {
        generation(generation);
        final int before = handled();
        final OmemoSessionVaultException failure = new OmemoSessionVaultException("READ_ORPHAN_INDEX");
        try {
            connection.handleOmemoAwareInbound(packet, () -> { throw failure; });
            assertTrue("first failures must request normal reconnect", isolate);
        } catch (OmemoSessionVaultException observed) {
            assertFalse("repeated known record failure should be isolated", isolate);
            assertSame(failure, observed);
        }
        assertEquals(before + (isolate ? 1 : 0), handled());
    }

    @Test public void repeatedHardReadFailureCannotTrapExactStanzaForever() throws Exception {
        final var packet = encrypted("same");
        hardReadFailure(packet, 7, false);
        hardReadFailure(packet, 8, false);
        hardReadFailure(encrypted("another"), 9, false);
        hardReadFailure(packet, 9, true);
        connection.handleOmemoAwareInbound(encrypted("healthy"), () -> {});
        assertEquals(5, handled());
    }

    @Test public void lockedVaultNeverAuthorizesIsolation() throws Exception {
        final var packet = encrypted("same");
        hardReadFailure(packet, 7, false);
        hardReadFailure(packet, 8, false);
        vaultAvailable = false;
        hardReadFailure(packet, 9, false);
        vaultAvailable = true;
        hardReadFailure(packet, 10, true);
    }

    @Test public void uncertainWriteAlwaysRequestsReconnect() throws Exception {
        final var packet = encrypted("same");
        for (long generation = 7; generation < 12; ++generation) {
            generation(generation);
            try {
                connection.handleOmemoAwareInbound(packet, () -> {
                    throw new OmemoSessionVaultException("VERIFY_MISMATCH");
                });
                fail("uncertain write cannot be discarded");
            } catch (OmemoSessionVaultException expected) { }
        }
        assertEquals(3, handled());
    }

    @Test public void mamDigestIgnoresQueryIdButNotArchiveIdentity() {
        final var outer = new im.conversations.android.xmpp.model.stanza.Message();
        outer.setFrom(Jid.of("room@example.test"));
        final Element result = outer.addChild("result", "urn:xmpp:mam:2");
        result.setAttribute("id", "archive-id").setAttribute("queryid", "query-1");
        result.addChild("forwarded", Namespace.FORWARD).addChild(encrypted("inner"));
        final String digest = XmppConnection.omemoFailureDigest(outer);
        assertNotNull(digest);
        result.setAttribute("queryid", "query-2");
        assertEquals(digest, XmppConnection.omemoFailureDigest(outer));
        result.setAttribute("id", "another-archive-id");
        assertNotEquals(digest, XmppConnection.omemoFailureDigest(outer));
        assertNull(XmppConnection.omemoFailureDigest(new im.conversations.android.xmpp.model.stanza.Message()));
    }

    @Test public void regularReceiptsAndKeyTransportStayOnReaderWhileIdle() {
        final var bare = new im.conversations.android.xmpp.model.stanza.Message();
        bare.addChild("received", "urn:xmpp:receipts").setAttribute("id", "receipt");
        assertFalse(XmppConnection.requiresScsWorker(bare));

        final var keysOnly = encrypted("key-transport");
        assertFalse(XmppConnection.requiresScsWorker(keysOnly));
        keysOnly.findChild("encrypted", AxolotlService.PEP_PREFIX).addChild("payload");
        assertTrue(XmppConnection.requiresScsWorker(keysOnly));

        final var archive = new im.conversations.android.xmpp.model.stanza.Message();
        final var original = archive.addChild("result", "urn:xmpp:mam:2")
                .addChild("forwarded", Namespace.FORWARD).addChild("message");
        original.addChild("body").setContent("archived text");
        assertTrue(XmppConnection.requiresScsWorker(archive));
    }

    @Test public void delayedOmemoWorkCannotConfirmAfterReconnectAndReplayKeepsTheSlot() throws Exception {
        field("inboundSmEpoch").set(connection, "fixture-epoch");
        ((InboundSmSequence) field("inboundSequence").get(connection)).reset(3);
        final var register = XmppConnection.class.getDeclaredMethod("registerInboundStanza", boolean.class);
        register.setAccessible(true);
        final var enqueue = XmppConnection.class.getDeclaredMethod("queueScsInbound", int.class,
                Runnable.class, Runnable.class);
        enqueue.setAccessible(true);
        final var packet = encrypted("stable");
        final var working = new java.util.concurrent.CountDownLatch(1);
        final var finish = new java.util.concurrent.CountDownLatch(1);
        final var released = new java.util.concurrent.CountDownLatch(1);
        final var oldId = new java.util.concurrent.atomic.AtomicReference<String>();
        final int slot = (Integer) register.invoke(connection, true);
        final Runnable oldWork = () ->
                connection.handleOmemoAwareInbound(packet, () -> {
                    oldId.set(connection.inboundMucDeliveryUuid());
                    working.countDown();
                    await(finish);
                });
        enqueue.invoke(connection, slot, oldWork,
                (Runnable) released::countDown);
        try {
            await(working);
            assertNotNull(oldId.get());
            // The reader can handle another control stanza while the publication is stalled.
            assertEquals(slot + 1, register.invoke(connection, false));
            assertEquals(3, handled());
            connection.prepareNewConnection();
            generation(8L);
            assertEquals(slot, register.invoke(connection, true));
        } finally {
            finish.countDown();
        }
        await(released);
        assertEquals(3, handled());

        final var replayId = new java.util.concurrent.atomic.AtomicReference<String>();
        final var confirmed = new java.util.concurrent.CountDownLatch(1);
        final Runnable replay = () -> connection.handleOmemoAwareInbound(
                packet, () -> replayId.set(connection.inboundMucDeliveryUuid()));
        enqueue.invoke(connection, slot, replay,
                (Runnable) confirmed::countDown);
        await(confirmed);
        assertEquals(oldId.get(), replayId.get());
        assertEquals(4, handled());
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

}
