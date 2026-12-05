package eu.siacs.conversations.services;

import static eu.siacs.conversations.services.MamTestHarness.MAM;
import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.ServiceDiscoveryResult;
import eu.siacs.conversations.services.MucJoinReliabilityTest.Fixture;
import eu.siacs.conversations.services.MucJoinReliabilityTest.TestService;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.OnStatusChanged;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.stanza.Presence;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class ServiceShutdownMucLifecycleTest {
    @Test
    public void terminatedExecutorRollsBackTheRegisteredJoinBeforeDiscoOrPresence() throws Exception {
        final var service = new TestService() {
            @Override ScheduledFuture<?> scheduleMucJoinTimeout(Runnable task) {
                // This uses the same real submission as the production join watchdog.
                return scheduleMamFinTimeout(task);
            }
        };
        final var f = new Fixture(service);
        executor(service).shutdown();
        service.joinMuc(f.room);

        f.assertTerminal();
        assertTrue(f.options().getJoinAttempt().hasStarted());
        assertFalse(f.options().getJoinAttempt().isPresenceSent());
        assertTrue(service.iqs.isEmpty());
        assertTrue(service.sent.isEmpty());
    }

    @Test
    public void joinAcceptedImmediatelyBeforeShutdownReleasesItsWatchdog() throws Exception {
        final var service = new TestService() {
            @Override ScheduledFuture<?> scheduleMucJoinTimeout(Runnable task) {
                final var accepted = super.scheduleMucJoinTimeout(task);
                stopMucAndMamForShutdown();
                return accepted;
            }
        };
        final var f = new Fixture(service);
        service.joinMuc(f.room);
        f.assertTerminal();
        assertTrue(service.deadlines.get(0).isCancelled());
        assertTrue(service.iqs.isEmpty());
        assertTrue(service.sent.isEmpty());
    }

    @Test
    public void shutdownCancelsDiscoAndPresenceOwnersPlusAnOfflineQueuedJoin() throws Exception {
        final var f = new Fixture();
        f.service.joinMuc(f.room); // Pending disco.
        final var awaitingPresence = new Conversation("presence", f.account,
                Jid.of("second@conference.example"), Conversation.MODE_MULTI, null);
        awaitingPresence.setAccount(f.account);
        f.service.extraRooms.add(awaitingPresence);
        f.service.joinMuc(awaitingPresence);
        f.disco(1); // Presence sent, but self-presence has not arrived.
        assertTrue(awaitingPresence.getMucOptions().getJoinAttempt().isPending());
        final var sentPresence = f.service.sent.get(0);

        final var offline = new Conversation("queued", f.account,
                Jid.of("third@conference.example"), Conversation.MODE_MULTI, null);
        offline.setAccount(f.account);
        f.service.extraRooms.add(offline);
        f.account.setStatus(Account.State.OFFLINE);
        f.service.joinMuc(offline);
        assertTrue(f.account.pendingConferenceJoins.contains(offline));

        f.service.stopMucAndMamForShutdown();
        f.account.setStatus(Account.State.ONLINE);
        final var status = (OnStatusChanged) readField(f.service, "statusListener");
        status.onStatusChanged(f.account);
        f.disco(0); // A disco callback arrives after shutdown.
        final var lateSelfPresence = new Presence();
        lateSelfPresence.setFrom(sentPresence.getTo());
        lateSelfPresence.setId(sentPresence.getId());
        final var muc = lateSelfPresence.addChild("x", Namespace.MUC_USER);
        muc.addChild("status").setAttribute("code", "110");
        muc.addChild("item").setAttribute("affiliation", "member").setAttribute("role", "participant");
        f.parser.parseConferencePresence(lateSelfPresence, f.account);
        f.service.deadlines.forEach(MucJoinReliabilityTest.Deadline::runEvenIfCancelled);
        f.service.joinMuc(offline);

        f.assertTerminal();
        assertFalse(awaitingPresence.getMucOptions().getJoinAttempt().isPending());
        assertFalse(awaitingPresence.getMucOptions().online());
        assertTrue(f.account.pendingConferenceJoins.isEmpty());
        assertTrue(f.account.inProgressConferenceJoins.isEmpty());
        assertTrue(f.service.deadlines.stream().allMatch(ScheduledFuture::isCancelled));
        assertEquals(2, f.service.iqs.size());
        assertEquals(1, f.service.sent.size());
    }

    @Test
    public void rejectedWriteDeadlineAndResponseDeadlineEachReleaseTheirMamQuery() throws Exception {
        for (boolean waitForWrite : new boolean[]{true, false}) {
            final var h = new MamTestHarness();
            h.service.rejectRecoveryTimers = true;
            h.service.holdRecoveryTransportWrite = waitForWrite;
            h.join();
            assertFalse(h.service.getMessageArchiveService().queryInProgress(h.f.room));
            assertNotNull(h.f.room.getMucRecoveryState());
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                assertTrue(MamDiagnostics.recoveryReport().contains("reason=SCHEDULER_REJECTED complete=false"));
            } else {
                assertEquals("", MamDiagnostics.recoveryReport());
            }
        }
    }

    @Test
    public void rejectedRetryAndLateFinCannotAdvanceTheConfirmedCursor() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.service.rejectRecoveryTimers = true;
        ShadowSystemClock.advanceBy(Duration.ofSeconds(21));
        h.service.mamRecoveryTasks.get(h.service.mamRecoveryTasks.size() - 1).run();
        h.drain();
        h.finish(1, true, null, null);
        assertFalse(h.service.getMessageArchiveService().queryInProgress(h.f.room));
        assertEquals(2, h.service.mamRequests.size());

        final var saved = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(saved);
        assertEquals("archive-1", saved.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(1, saved.progress(System.currentTimeMillis(), MAM).pages());
    }

    @Test
    public void shutdownRetiresActiveRecoveryBeforeItsFinAndKeepsTheDurablePage() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.result(1, 2);
        h.service.stopMucAndMamForShutdown();
        final int sends = h.service.mamRequests.size();
        h.finishMessages(1, true, 2, 2);
        h.service.stopMucAndMamForShutdown();

        assertEquals(sends, h.service.mamRequests.size());
        assertFalse(h.service.getMessageArchiveService().queryInProgress(h.f.room));
        final var saved = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(saved);
        assertEquals("archive-1", saved.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(1, saved.progress(System.currentTimeMillis(), MAM).pages());
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            assertTrue(MamDiagnostics.recoveryReport().contains("reason=SERVICE_SHUTDOWN complete=false"));
        } else {
            assertEquals("", MamDiagnostics.recoveryReport());
        }
    }

    @Test
    public void queuedCheckpointCannotClearTheMarkerAfterShutdown() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.result(0, 1);
        h.finishMessages(0, false, 1, 1);
        h.service.holdRecoveryWrites = true;
        h.result(1, 2);
        h.finishMessages(1, true, 2, 2);
        assertEquals(1, h.service.heldRecoveryWrites.size());

        h.service.stopMucAndMamForShutdown();
        h.service.heldRecoveryWrites.get(0).run();
        h.drain();

        final var saved = MamTestHarness.restore(h.service.saved, h.f.account).getMucRecoveryState();
        assertNotNull(saved);
        assertEquals("archive-1", saved.progress(System.currentTimeMillis(), MAM).after());
        assertEquals(1, saved.progress(System.currentTimeMillis(), MAM).pages());
        assertFalse(h.service.getMessageArchiveService().queryInProgress(h.f.room));
    }

    @Test
    public void refusedLegacyFinTimerReleasesManualHistoryCallbackOnce() throws Exception {
        final var h = new MamTestHarness();
        h.join();
        h.finish(0, true, null, null);
        final var disco = new Iq(Iq.Type.RESULT);
        disco.addChild("query", Namespace.DISCO_INFO).addChild("feature")
                .setAttribute("var", MessageArchiveService.Version.MAM_0.namespace);
        h.f.options().updateConfiguration(new ServiceDiscoveryResult(disco));
        h.service.rejectLegacyFinTimer = true;
        final var terminal = new AtomicInteger();
        final var archive = h.service.getMessageArchiveService();
        final var q = archive.queryHistoryPage(h.f.room, 0, false,
                (count, conversation) -> terminal.incrementAndGet());
        assertNotNull(q);

        final var ack = new Iq(Iq.Type.RESULT);
        h.service.mamCallbacks.get(1).accept(ack);
        h.service.mamCallbacks.get(1).accept(ack);
        assertEquals(1, terminal.get());
        assertFalse(archive.queryInProgress(h.f.room));
    }

    private static ScheduledExecutorService executor(XmppConnectionService service) throws Exception {
        return (ScheduledExecutorService) readField(service, "internalPingExecutor");
    }

    private static Object readField(XmppConnectionService service, String name) throws Exception {
        final var field = XmppConnectionService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(service);
    }
}
