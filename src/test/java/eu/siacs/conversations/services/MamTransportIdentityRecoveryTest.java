package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xml.TagWriter;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MamTransportIdentityRecoveryTest {
    @Test
    public void legacyMessageFinCannotCompleteAModernArchiveQuery() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var modern = h.query(0);
        final var stale = new im.conversations.android.xmpp.model.stanza.Message();
        stale.setFrom(h.f.room.getJid().asBareJid());
        stale.addChild("fin", MessageArchiveService.Version.MAM_0.namespace)
                .setAttribute("queryid", modern.getQueryId()).setAttribute("complete", "true");
        h.parser.accept(stale);
        h.drain();

        assertSame(modern, h.query(0));
        assertNotNull(h.f.room.getMucRecoveryState());
        h.finish(0, true, null, null);
        assertNull(h.f.room.getMucRecoveryState());
    }

    @Test
    public void unboundAndClosedWriterCannotLeaveCallbacksOrAdvanceSm() throws Exception {
        final var h = new MamTestHarness();
        final var socket = new Socket();
        final var connection = configureTransport(h, socket, new TagWriter());
        try {
            final var stages = new java.util.ArrayList<MamDiagnostics.Transport>();
            final long generation = connection.getConnectionAttemptGeneration();
            assertFalse(connection.sendMamRecoveryIq(new Iq(Iq.Type.SET), generation + 1,
                    irrelevant -> fail(), stages::add));
            assertFalse(connection.sendMamRecoveryIq(new Iq(Iq.Type.SET), generation,
                    irrelevant -> fail(), stages::add));
            set(connection, "isBound", true);
            assertFalse(connection.sendMamRecoveryIq(new Iq(Iq.Type.SET), generation,
                    irrelevant -> fail(), stages::add));
            assertEquals(java.util.List.of(MamDiagnostics.Transport.TRANSPORT_STALE,
                    MamDiagnostics.Transport.TRANSPORT_NOT_BOUND,
                    MamDiagnostics.Transport.TRANSPORT_WRITER_REJECTED), stages);
            assertTrue(callbacks(connection).isEmpty());
            assertEquals(0, field("stanzasSent").getInt(connection));
        } finally {
            socket.close();
        }
    }

    @Test
    public void successfulFlushAndFailedWriteAreDifferentTransportEvents() throws Exception {
        final var h = new MamTestHarness();
        final var output = new ByteArrayOutputStream();
        final var writer = new TagWriter();
        final var socket = new Socket();
        final var connection = configureTransport(h, socket, writer);
        final var request = new Iq(Iq.Type.SET);
        final var written = new CountDownLatch(1);
        writer.setOutputStream(output);
        set(connection, "isBound", true);
        try {
            assertTrue(connection.sendMamRecoveryIq(request, connection.getConnectionAttemptGeneration(),
                    irrelevant -> fail(), stage -> {
                        if (stage == MamDiagnostics.Transport.IQ_WRITTEN) written.countDown();
                    }));
            assertTrue(written.await(2, TimeUnit.SECONDS));
            assertTrue(output.toString(StandardCharsets.UTF_8.name()).contains(request.getId()));
            assertTrue(callbacks(connection).containsKey(request.getId()));
            connection.cancelMamRecoveryIq(request);
            assertTrue(callbacks(connection).isEmpty());
        } finally {
            writer.forceClose();
            socket.close();
        }

        final var broken = new TagWriter();
        final var brokenSocket = new Socket();
        configureTransport(h, brokenSocket, broken);
        broken.setOutputStream(new OutputStream() {
            @Override public void write(int ignored) throws IOException {
                throw new IOException("injected write error");
            }
        });
        try {
            final var failed = new CountDownLatch(1);
            final var doomed = new Iq(Iq.Type.SET);
            assertTrue(connection.sendMamRecoveryIq(doomed, connection.getConnectionAttemptGeneration(),
                    irrelevant -> fail(), stage -> {
                        if (stage == MamDiagnostics.Transport.TRANSPORT_WRITE_FAILED) failed.countDown();
                    }));
            assertTrue(failed.await(2, TimeUnit.SECONDS));
            assertFalse(callbacks(connection).containsKey(doomed.getId()));
        } finally {
            broken.forceClose();
            brokenSocket.close();
        }
    }

    @Test
    public void admittedResultReservesPersistenceBeforeFin() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var query = h.query(0);
        final var packet = h.envelope(h.id(0), 1, h.floorTime + 1_000);

        final var reservation = h.parser.reserveMamResult(packet);

        assertTrue(query.persistence.hasInFlightWork());
        h.parser.accept(packet, reservation);
        reservation.close();
        assertFalse(query.persistence.hasInFlightWork());
        assertTrue(query.persistence.canFallback());
    }

    @Test
    public void wrongSenderDoesNotAcquireMamPersistenceReservation() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var query = h.query(0);
        final var packet = h.envelope(h.id(0), 1, h.floorTime + 1_000);
        packet.setFrom(Jid.of("other@conference.example"));

        final var reservation = h.parser.reserveMamResult(packet);

        assertFalse(query.persistence.hasInFlightWork());
        reservation.close();
        assertFalse(query.persistence.hasInFlightWork());
    }

    @Test
    public void obsoleteInboundStreamDoesNotAcquireMamPersistenceReservation() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var query = h.query(0);
        final var packet = h.envelope(h.id(0), 1, h.floorTime + 1_000);
        final var staleParser = new eu.siacs.conversations.parser.MessageParser(
                h.service, h.f.account, () -> false);

        final var reservation = staleParser.reserveMamResult(packet);

        assertFalse(query.persistence.hasInFlightWork());
        reservation.close();
        assertFalse(query.persistence.hasInFlightWork());
    }

    @Test
    public void noResponseDeadlineIsArmedForARejectedRecoveryIq() throws Exception {
        final var h = new MamTestHarness();
        h.service.rejectRecoveryTransport = MamDiagnostics.Transport.TRANSPORT_NOT_BOUND;
        h.join();
        assertTrue(h.service.mamRequests.isEmpty());
        assertTrue(h.service.mamRecoveryTasks.isEmpty());
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=TRANSPORT_NOT_BOUND complete=false"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void pendingWriterKeepsTheMarkerAndNeverReportsServerSilence() throws Exception {
        final var h = new MamTestHarness();
        h.service.holdRecoveryTransportWrite = true;
        h.join();
        assertEquals(1, h.service.mamRecoveryTasks.size());
        h.service.mamRecoveryTasks.get(0).run();
        h.drain();
        assertNotNull(h.f.room.getMucRecoveryState());
        assertNull(h.query(0));
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=TRANSPORT_WRITE_PENDING complete=false"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void rejectedEnvelopeIsVisibleWithZeroAdmittedResults() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var rejected = h.envelope(h.id(0), 1, h.floorTime + 1_000);
        rejected.setFrom(Jid.of("different@conference.example"));
        h.parser.accept(rejected);
        h.timeout(0);
        assertTrue(h.service.rows.isEmpty());
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final var report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("stage=RESULT_WRONG_SENDER io=1"));
            assertTrue(report.contains("reason=RESULT_REJECTED_BY_CLIENT admitted=0"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void resumeDispatchReleasesObsoleteOwnerAndKeepsItsCheckpoint() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        final var connection = h.f.account.getXmppConnection();
        final long generation = connection.getConnectionAttemptGeneration() + 1;
        set(connection, "connectionAttemptGeneration", generation);
        h.service.onMamStreamResumed(h.f.account, connection, generation);
        h.drain();
        assertEquals("archive-1", h.cursor(2, "after"));
        h.finish(1, true, null, null);
        assertNotNull(h.f.room.getMucRecoveryState());
        h.parserForCurrentAttempt().accept(
                h.envelope(h.id(2), 2, h.floorTime + 2_000L));
        h.finishMessages(2, true, 2, 2);
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(2, h.service.writes);
    }

    @Test
    public void resultFromObsoleteTransportDoesNotPublish() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var old = h.envelope(h.id(0), 1, h.floorTime + 1_000);
        set(h.f.account.getXmppConnection(), "connectionAttemptGeneration",
                h.f.account.getXmppConnection().getConnectionAttemptGeneration() + 1);
        h.parser.accept(old);
        h.finishMessages(0, true, 1, 1);
        assertTrue(h.service.rows.isEmpty());
        assertNotNull(h.f.room.getMucRecoveryState());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final var report = MamDiagnostics.recoveryReport();
            assertTrue(report.contains("stage=RESULT_WRONG_GENERATION io=1"));
            assertTrue(report.contains("stage=IQ_WRONG_GENERATION io=1"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void legacyRoomIdReconcilesWithDifferentArchiveIdWithoutRepublishing() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        final var original = h.service.rows.get("archive-10");
        original.setRoomStanzaId(null);
        final boolean read = original.isRead();
        final var replay = h.envelope(h.id(0), 10, h.floorTime + 10_000);
        replay.findChild("result", MAM).setAttribute("id", "different-archive-id");
        inner(replay).findChild("body").setContent("stale copy");
        h.parser.accept(replay);
        h.finish(0, true, "different-archive-id", "different-archive-id");
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals("archive-10", original.getRoomStanzaId());
        assertEquals("synthetic 10", original.getBody());
        assertEquals(read, original.isRead());
        assertEquals(1, h.service.writes);
    }

    @Test
    public void distinctRoomStanzaIdsSurviveClientIdReuse() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.parser.accept(h.live(10, h.floorTime + 10_000));
        final var replay = h.envelope(h.id(0), 11, h.floorTime + 11_000);
        inner(replay).setId("message-10");
        h.parser.accept(replay);
        h.finishMessages(0, true, 11, 11);
        assertNull(h.f.room.getMucRecoveryState());
        assertEquals(2, h.service.writes);
        assertEquals("synthetic 10", h.service.rows.get("archive-10").getBody());
        assertEquals("synthetic 11", h.service.rows.get("archive-11").getBody());
    }

    @Test
    public void conflictingRoomIdsCannotAuthorizePublication() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        final var replay = h.envelope(h.id(0), 11, h.floorTime + 11_000);
        inner(replay).addChild("stanza-id", Namespace.STANZA_IDS)
                .setAttribute("by", h.f.room.getJid().asBareJid().toString()).setAttribute("id", "other");
        h.parser.accept(replay);
        h.finishMessages(0, true, 11, 11);
        assertNotNull(h.f.room.getMucRecoveryState());
        assertTrue(h.service.rows.isEmpty());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=MUC_ID_ROOM_CONFLICT"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    private static im.conversations.android.xmpp.model.stanza.Message inner(
            im.conversations.android.xmpp.model.stanza.Message replay) {
        return ((Forwarded) replay.findChild("result", MAM).findChild("forwarded", Namespace.FORWARD))
                .getMessage();
    }

    private static XmppConnection configureTransport(MamTestHarness h, Socket socket, TagWriter writer)
            throws ReflectiveOperationException {
        final var connection = h.f.account.getXmppConnection();
        h.f.account.setStatus(Account.State.ONLINE);
        set(connection, "socket", socket);
        set(connection, "tagWriter", writer);
        set(connection, "mThread", Thread.currentThread());
        set(connection, "connectionAttemptTerminated", false);
        return connection;
    }

    private static java.lang.reflect.Field field(String name) throws ReflectiveOperationException {
        final var field = XmppConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void set(XmppConnection connection, String name, Object value)
            throws ReflectiveOperationException {
        field(name).set(connection, value);
    }

    private static Map<?, ?> callbacks(XmppConnection connection) throws ReflectiveOperationException {
        return (Map<?, ?>) field("packetCallbacks").get(connection);
    }
}
