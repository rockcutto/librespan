package eu.siacs.conversations.services;

import static org.junit.Assert.*;

import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.generator.PresenceGenerator;
import eu.siacs.conversations.parser.PresenceParser;
import eu.siacs.conversations.persistance.DatabaseBackendStub;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.occupant.OccupantId;
import im.conversations.android.xmpp.model.stanza.Presence;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Actual service join/disco callbacks + PresenceParser; only transport, vault and clock are controlled. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucJoinReliabilityTest {
    private static Presence selfUpdate(Fixture f, String... ids) {
        final Presence packet = new Presence();
        packet.setFrom(f.options().getSelf().getFullJid());
        final var x = packet.addChild("x", Namespace.MUC_USER);
        x.addChild("status", Namespace.MUC_USER).setAttribute("code", "110");
        x.addChild("item", Namespace.MUC_USER).setAttribute("affiliation", "member")
                .setAttribute("role", "moderator").setAttribute("jid", f.account.getJid().asBareJid());
        for (String id : ids) {
            final var occupant = new OccupantId();
            occupant.setAttribute("id", id);
            packet.addExtension(occupant);
        }
        return packet;
    }

    @Test public void duplicateOccupantCannotConfirmJoinOrChangeSelf() throws Exception {
        final Fixture f = new Fixture();
        f.join();
        f.parser.parseConferencePresence(selfUpdate(f, "one", "one"), f.account);
        assertTrue(f.options().getJoinAttempt().isPending());
        f.selfPresence();
        assertTrue(f.options().online());
        final var self = f.options().getSelf();
        self.setOccupantId("self");
        for (String[] ids : new String[][]{{"other"}, {"self", "self"},
                {"self", "other"}, {"other", "self"}}) {
            f.parser.parseConferencePresence(selfUpdate(f, ids), f.account);
            assertSame(self, f.options().getSelf());
            assertEquals("self", self.getOccupantId());
        }
        f.parser.parseConferencePresence(selfUpdate(f, "self"), f.account);
        assertNotSame(self, f.options().getSelf());
    }

    @Test public void occupantLookupsReturnOnlyUniqueChildren() {
        final Presence packet = new Presence();
        assertNull(packet.getOnlyExtension(OccupantId.class));
        assertNull(packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID));
        final var first = new OccupantId();
        packet.addExtension(first);
        assertSame(first, packet.getOnlyExtension(OccupantId.class));
        assertSame(first, packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID));
        packet.addExtension(new OccupantId());
        assertTrue(packet.hasChild("occupant-id", Namespace.OCCUPANT_ID));
        assertNull(packet.getOnlyExtension(OccupantId.class));
        assertNull(packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID));
    }

    @Test public void onlyOneItemInTheInheritedMucNamespaceIdentifiesSelf() throws Exception {
        final Fixture f = new Fixture();
        f.join();
        final String item = "<item affiliation='member' role='participant'/>";
        for (String children : new String[]{item.replace("<item", "<item xmlns=''"),
                item.replace("<item", "<item xmlns='urn:other'"), item + item, item}) {
            final String xml = "<presence xmlns='jabber:client' from='" + f.options().getSelf().getFullJid()
                    + "'><x xmlns='" + Namespace.MUC_USER + "'><status code='110'/>"
                    + children + "</x></presence>";
            try (var reader = new eu.siacs.conversations.xml.XmlReader()) {
                reader.setInputStream(new java.io.ByteArrayInputStream(
                        xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                final Presence packet = reader.readElement(reader.readTag(), Presence.class);
                f.parser.parseConferencePresence(packet, f.account);
                assertEquals(item.equals(children), f.options().online());
            }
        }
    }

    @Test public void offlineErrorChangeRefreshesUiWithoutParticipantChanges() throws Exception {
        Fixture f = new Fixture();
        int before = f.service.ui;
        f.parser.parseConferencePresence(f.error(null, "not-authorized"), f.account);
        assertEquals(MucOptions.Error.PASSWORD_REQUIRED, f.options().getError());
        assertFalse(f.options().online());
        assertEquals(before + 1, f.service.ui);
        f.parser.parseConferencePresence(f.error(null, "not-authorized"), f.account);
        assertEquals(before + 1, f.service.ui);
    }

    @Test public void missingPasswordGetsPromptAndReleasesJoinState() throws Exception {
        Fixture f = new Fixture();
        f.join();
        Presence sent = f.lastPresence();
        assertFalse(sent.findChild("x", Namespace.MUC).hasChild("password"));
        int ui = f.service.ui;
        f.reject(sent, "not-authorized");
        assertEquals(MucOptions.Error.PASSWORD_REQUIRED, f.options().getError());
        assertEquals(ui + 1, f.service.ui);
        f.assertTerminal();
        assertTrue(f.service.deadlines.get(0).isCancelled());
    }

    @Test public void providedWrongPasswordIsRetryableWithoutRestartOrAutomaticRetry() throws Exception {
        Fixture f = new Fixture();
        f.service.providePasswordForMuc(f.room, "wrong-one");
        f.disco(0);
        Presence first = f.lastPresence();
        assertEquals("wrong-one", first.findChild("x", Namespace.MUC).findChildContent("password"));
        f.reject(first, "not-authorized");
        assertEquals(MucOptions.Error.PASSWORD_INCORRECT, f.options().getError());
        f.assertTerminal();
        f.service.joinMuc(f.room); // automatic join must not guess with rejected credentials
        assertEquals(1, f.service.iqs.size());
        f.service.providePasswordForMuc(f.room, "wrong-two");
        assertEquals(2, f.service.iqs.size());
        f.disco(1);
        Presence second = f.lastPresence();
        assertNotEquals(first.getId(), second.getId());
        int ui = f.service.ui;
        f.reject(second, "not-authorized");
        assertEquals(MucOptions.Error.PASSWORD_INCORRECT, f.options().getError());
        assertEquals(ui + 1, f.service.ui);
        f.reject(second, "not-authorized");
        assertEquals(ui + 1, f.service.ui); // duplicate rejection does not rebuild the UI
    }

    @Test public void membershipAndBanRemainAuthoritativeEvenWithPassword() throws Exception {
        for (String condition : List.of("registration-required", "forbidden")) {
            Fixture f = new Fixture();
            f.service.password = "provided";
            f.join();
            f.reject(f.lastPresence(), condition);
            assertEquals(condition.equals("forbidden") ? MucOptions.Error.BANNED : MucOptions.Error.MEMBERS_ONLY,
                    f.options().getError());
            f.assertTerminal();
            f.service.joinMuc(f.room);
            assertEquals(1, f.service.iqs.size());
        }
    }

    @Test public void successfulSelfPresenceEndsJoiningAndCancelsDeadline() throws Exception {
        Fixture f = new Fixture();
        f.service.password = "correct";
        f.join();
        assertTrue(f.options().getJoinAttempt().isPending());
        f.selfPresence();
        assertTrue(f.options().online());
        assertEquals(MucOptions.Error.NONE, f.options().getError());
        f.assertTerminal();
        assertTrue(f.service.deadlines.get(0).isCancelled());
        f.service.deadlines.get(0).runEvenIfCancelled();
        assertTrue(f.options().online());
    }

    @Test public void staleJoinErrorCannotRejectNewerPendingOrSuccessfulAttempt() throws Exception {
        Fixture f = new Fixture();
        f.join();
        Presence old = f.lastPresence();
        f.service.deadlines.get(0).runEvenIfCancelled();
        f.service.joinMucExplicitly(f.room);
        MucOptions newer = f.options();
        int ui = f.service.ui;
        f.reject(old, "not-authorized");
        assertSame(newer, f.options());
        assertEquals(MucOptions.Error.NONE, newer.getError());
        assertEquals(ui, f.service.ui);
        f.disco(1);
        f.selfPresence();
        f.reject(old, "forbidden");
        f.parser.parseConferencePresence(f.error(null, "not-authorized"), f.account);
        assertTrue(f.options().online());
        assertEquals(MucOptions.Error.NONE, f.options().getError());
    }

    @Test public void staleDiscoAndDeadlineCannotMutateNewAttemptOrSendAnotherJoin() throws Exception {
        Fixture f = new Fixture();
        f.service.joinMuc(f.room);
        f.service.deadlines.get(0).runEvenIfCancelled();
        f.service.joinMucExplicitly(f.room);
        MucOptions newer = f.options();
        f.disco(0);
        assertSame(newer, f.options());
        assertEquals(0, f.service.sent.size());
        f.disco(1);
        assertEquals(1, f.service.sent.size());
        f.service.deadlines.get(0).runEvenIfCancelled();
        assertEquals(MucOptions.Error.NONE, newer.getError());
        assertTrue(newer.getJoinAttempt().isPending());
        f.service.iqs.get(0).accept(new Iq(Iq.Type.ERROR));
        assertEquals(1, f.service.sent.size());
    }

    @Test public void configurationTimeoutIsTerminalInsteadOfLogOnly() throws Exception {
        Fixture f = new Fixture();
        f.service.joinMuc(f.room);
        assertEquals(Long.valueOf(eu.siacs.conversations.Config.CONNECT_DISCO_TIMEOUT), f.service.iqTimeouts.get(0));
        f.service.iqs.get(0).accept(Iq.TIMEOUT);
        assertTrue(f.options().getJoinAttempt().isPending());
        assertEquals(2, f.service.iqs.size());
        f.service.iqs.get(1).accept(Iq.TIMEOUT);
        assertEquals(MucOptions.Error.REMOTE_SERVER_TIMEOUT, f.options().getError());
        f.assertTerminal();
        assertEquals(0, f.service.sent.size());
        f.disco(0);
        assertEquals(0, f.service.sent.size());
    }

    @Test public void missingSelfPresenceHasFiniteExplicitlyRetryableState() throws Exception {
        Fixture f = new Fixture();
        f.join();
        f.service.deadlines.get(0).runEvenIfCancelled();
        assertEquals(MucOptions.Error.REMOTE_SERVER_TIMEOUT, f.options().getError());
        f.assertTerminal();
        assertEquals(1, f.service.iqs.size());
        f.service.joinMucExplicitly(f.room);
        f.disco(1);
        assertEquals(2, f.service.sent.size());
    }

    @Test public void concurrentJoinRequestsAreCoalescedThroughPresencePhase() throws Exception {
        Fixture f = new Fixture();
        f.service.joinMuc(f.room);
        f.service.joinMucExplicitly(f.room);
        assertEquals(1, f.service.iqs.size());
        f.disco(0);
        f.service.joinMucExplicitly(f.room);
        assertEquals(1, f.service.iqs.size());
        f.disco(0); // duplicate callback
        assertEquals(1, f.service.sent.size());
    }

    @Test public void archivedOrLeftRoomCannotBeRejoinedByLateConfiguration() throws Exception {
        for (boolean archive : new boolean[] {false, true}) {
            Fixture f = new Fixture();
            f.service.joinMuc(f.room);
            if (archive) f.room.setStatus(Conversation.STATUS_ARCHIVED);
            else f.service.leaveMuc(f.room);
            int before = f.service.sent.size();
            f.disco(0);
            assertEquals(before, f.service.sent.size());
            f.assertTerminal();
        }
    }

    @Test public void normalPublicRoomReconnectKeepsSuccessfulBehavior() throws Exception {
        Fixture f = new Fixture();
        f.join();
        f.selfPresence();
        f.service.leaveMuc(f.room);
        f.service.joinMuc(f.room);
        f.disco(1);
        f.selfPresence();
        assertEquals(MucOptions.Error.NONE, f.options().getError());
        assertTrue(f.options().online());
    }

    @Test public void bareRoomErrorWithMatchingIdIsAlsoHandled() throws Exception {
        Fixture f = new Fixture();
        f.service.password = "wrong";
        f.join();
        Presence error = f.error(f.lastPresence().getId(), "not-authorized");
        error.setFrom(f.room.getJid().asBareJid());
        f.parser.parseConferencePresence(error, f.account);
        assertEquals(MucOptions.Error.PASSWORD_INCORRECT, f.options().getError());
        f.assertTerminal();
    }

    @Test public void uncorrelatedIdlessJoinErrorCannotOverrideCurrentAttempt() throws Exception {
        Fixture f = new Fixture();
        f.join();
        f.parser.parseConferencePresence(f.error(null, "not-authorized"), f.account);
        assertTrue(f.options().getJoinAttempt().isPending());
        assertEquals(MucOptions.Error.NONE, f.options().getError());
        f.service.deadlines.get(0).runEvenIfCancelled();
        assertEquals(MucOptions.Error.REMOTE_SERVER_TIMEOUT, f.options().getError());
    }

    @Test public void participantPresenceCannotClearRejectedOfflineRoomError() throws Exception {
        Fixture f = new Fixture();
        f.parser.parseConferencePresence(f.error(null, "not-authorized"), f.account);
        Presence peer = new Presence();
        peer.setFrom(Jid.of("room@conference.example/peer"));
        peer.addChild("x", Namespace.MUC_USER).addChild("item", Namespace.MUC_USER)
                .setAttribute("role", "participant").setAttribute("affiliation", "member");
        f.parser.parseConferencePresence(peer, f.account);
        assertEquals(MucOptions.Error.PASSWORD_REQUIRED, f.options().getError());
        assertFalse(f.options().online());
    }

    @Test public void failedVaultWriteCannotStartPasswordRetry() throws Exception {
        Fixture f = new Fixture();
        f.service.acceptPassword = false;
        f.service.providePasswordForMuc(f.room, "not-stored");
        assertTrue(f.service.iqs.isEmpty());
        assertTrue(f.service.sent.isEmpty());
    }

    @Test public void freeFormErrorTextDoesNotClassifyIncorrectPassword() throws Exception {
        Fixture f = new Fixture();
        f.service.password = "provided";
        f.join();
        Presence error = f.error(f.lastPresence().getId(), "undefined-condition");
        error.findChild("error").addChild("text", Namespace.STANZAS).setContent("wrong password");
        f.parser.parseConferencePresence(error, f.account);
        assertEquals(MucOptions.Error.UNKNOWN, f.options().getError());
    }

    @Test public void offlineTransitionCancelsOldJoinAndAllowsFreshReconnect() throws Exception {
        Fixture f = new Fixture();
        f.service.joinMuc(f.room);
        f.account.setStatus(Account.State.OFFLINE);
        var method = XmppConnectionService.class.getDeclaredMethod("cancelPendingMucJoins", Account.class);
        method.setAccessible(true);
        method.invoke(f.service, f.account);
        f.disco(0);
        assertEquals(0, f.service.sent.size());
        f.assertTerminal();
        f.account.setStatus(Account.State.ONLINE);
        f.service.joinMuc(f.room);
        f.disco(1);
        f.selfPresence();
        assertTrue(f.options().online());
    }

    @Test public void onlineRosterAndRenameErrorsKeepTheirExistingCallbacks() throws Exception {
        Fixture f = new Fixture();
        f.join(); f.selfPresence();
        int roster = f.service.roster;
        f.selfPresence();
        assertEquals(roster + 1, f.service.roster);
        final boolean[] rejected = {false};
        f.options().setOnRenameListener(new MucOptions.OnRenameListener() {
            @Override public void onSuccess() { fail("rename conflict must fail"); }
            @Override public void onFailure() { rejected[0] = true; }
        });
        f.parser.parseConferencePresence(f.error(null, "conflict"), f.account);
        assertTrue(rejected[0]);
        assertTrue(f.options().online());
    }

    @Test public void fallbackDiscoCannotClearALaterAuthenticationRejection() throws Exception {
        Fixture f = new Fixture();
        f.service.password = "wrong";
        f.service.joinMuc(f.room);
        Iq deniedDisco = new Iq(Iq.Type.ERROR);
        deniedDisco.addChild("error").addChild("service-unavailable", Namespace.STANZAS);
        f.service.iqs.get(0).accept(deniedDisco);
        assertEquals(1, f.service.sent.size());
        assertEquals(2, f.service.iqs.size());
        f.reject(f.lastPresence(), "not-authorized");
        f.disco(1);
        assertEquals(MucOptions.Error.PASSWORD_INCORRECT, f.options().getError());
        f.assertTerminal();
    }

    @Test public void twoThreadsCannotStartParallelRoomJoins() throws Exception {
        Fixture f = new Fixture();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Runnable join = () -> {
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                f.service.joinMucExplicitly(f.room);
            } catch (Throwable error) { failure.set(error); }
        };
        Thread first = new Thread(join);
        Thread second = new Thread(join);
        first.start(); second.start(); start.countDown();
        first.join(5000); second.join(5000);
        assertFalse(first.isAlive()); assertFalse(second.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertEquals(1, f.service.iqs.size());
        assertEquals(1, f.service.deadlines.size());
    }

    static final class Fixture {
        final TestService service;
        final Account account;
        final Conversation room;
        final PresenceParser parser;
        Fixture() throws Exception { this(new TestService()); }
        Fixture(TestService service) throws Exception {
            this(service, new Account(Jid.of("guest@example.test/device"), ""), null);
        }
        Fixture(TestService service, Account account, Conversation restored) throws Exception {
            this.service = service;
            this.account = account;
            this.room = restored == null
                    ? new Conversation("room", account, Jid.of("room@conference.example"), Conversation.MODE_MULTI, null)
                    : restored;
            this.room.setAccount(account);
            this.parser = new PresenceParser(service, account);
            account.setStatus(Account.State.ONLINE);
            service.room = room;
            service.databaseBackend = new DatabaseBackendStub();
            Field generator = XmppConnectionService.class.getDeclaredField("mPresenceGenerator");
            generator.setAccessible(true);
            generator.set(service, new PresenceGenerator(service) {
                @Override public Presence selfPresence(Account account, eu.siacs.conversations.entities.Presence.Status status, boolean personal) {
                    return new Presence();
                }
            });
        }
        MucOptions options() { return room.getMucOptions(); }
        void join() { service.joinMuc(room); disco(service.iqs.size() - 1); }
        void disco(int i) {
            Iq result = new Iq(Iq.Type.RESULT);
            result.addChild("query", Namespace.DISCO_INFO);
            service.iqs.get(i).accept(result);
        }
        Presence lastPresence() { return service.sent.get(service.sent.size() - 1); }
        Presence error(String id, String condition) {
            Presence packet = new Presence();
            packet.setFrom(options().getSelf().getFullJid());
            packet.setAttribute("type", "error");
            if (id != null) packet.setId(id);
            packet.addChild("error").addChild(condition, Namespace.STANZAS);
            return packet;
        }
        void reject(Presence sent, String condition) {
            Presence packet = error(sent.getId(), condition);
            packet.setFrom(sent.getTo());
            parser.parseConferencePresence(packet, account);
        }
        void selfPresence() {
            Presence packet = new Presence();
            packet.setFrom(options().getSelf().getFullJid());
            var x = packet.addChild("x", Namespace.MUC_USER);
            x.addChild("status").setAttribute("code", "110");
            x.addChild("item", Namespace.MUC_USER).setAttribute("affiliation", "member").setAttribute("role", "participant")
                    .setAttribute("jid", account.getJid().asBareJid().toString());
            parser.parseConferencePresence(packet, account);
        }
        void assertTerminal() {
            assertFalse(options().getJoinAttempt().isPending());
            assertFalse(account.inProgressConferenceJoins.contains(room));
            assertFalse(account.pendingConferenceJoins.contains(room));
        }
    }

    static class TestService extends XmppConnectionService {
        TestService() { attachBaseContext(RuntimeEnvironment.getApplication()); }
        // This fixture has no SQLite. Model success explicitly; failure tests override the
        // checked seam or use the real service with a rejecting backend.
        @Override boolean writeMucRecoveryAnchorRow(Conversation.AttributeWrite write) {
            android.content.ContentValues row = new android.content.ContentValues(write.row);
            try {
                row.put(Conversation.ATTRIBUTES, write.merge(write.insertAttributes()));
            } catch (org.json.JSONException invalid) {
                throw new AssertionError(invalid);
            }
            databaseBackend.updateConversation(MamTestHarness.restore(row, room.getAccount()));
            return true;
        }
        Conversation room;
        final List<Conversation> extraRooms = new ArrayList<>();
        String password;
        boolean acceptPassword = true;
        int ui;
        int roster;
        Runnable duringJoinSend;
        Runnable afterJoinTerminated;
        Runnable conversationsHook;
        final List<Runnable> membershipRetries = new ArrayList<>();
        final List<Runnable> roomRecoveries = new ArrayList<>();
        final List<Integer> roomRecoveryDelays = new ArrayList<>();
        final List<Conversation> secretHydrations = new ArrayList<>();
        ScheduledFuture<?> scheduleMucRoomRecovery(Runnable retry, int seconds) {
            roomRecoveries.add(retry);
            roomRecoveryDelays.add(seconds);
            return new Deadline(retry);
        }
        @Override public void onMucJoinStateChanged(MucOptions options) {
            super.onMucJoinStateChanged(options);
            if (afterJoinTerminated != null) afterJoinTerminated.run();
        }
        @Override ScheduledFuture<?> scheduleMucMembershipRetry(Runnable retry) {
            membershipRetries.add(retry);
            return new Deadline(retry);
        }
        final List<Consumer<Iq>> iqs = new ArrayList<>();
        final List<Long> iqTimeouts = new ArrayList<>();
        final List<Presence> sent = new ArrayList<>();
        final List<Deadline> deadlines = new ArrayList<>();
        final List<Runnable> catchups = new ArrayList<>();
        final List<Iq> mamRequests = new ArrayList<>();
        final List<Consumer<Iq>> mamCallbacks = new ArrayList<>();
        final AvatarService avatars = new AvatarService(this) {
            @Override public void clear(MucOptions options) {}
            @Override public void clear(MucOptions.User user) {}
        };
        @Override public List<Conversation> findAll(Account account, Jid jid) {
            List<Conversation> matches = new ArrayList<>();
            for (Conversation candidate : getConversations()) {
                if (candidate.getAccount() == account && candidate.getJid().asBareJid().equals(jid.asBareJid())) matches.add(candidate);
            }
            return matches;
        }
        @Override public List<Conversation> getConversations() {
            if (conversationsHook != null) conversationsHook.run();
            List<Conversation> rooms = new ArrayList<>();
            rooms.add(room);
            rooms.addAll(extraRooms);
            return rooms;
        }
        @Override public AvatarService getAvatarService() { return avatars; }
        long archiveRetentionSeconds;
        long archiveRetentionDate;

        @Override long getAutomaticMessageDeletionSeconds() { return archiveRetentionSeconds; }
        @Override public long getAutomaticMessageDeletionDate() { return archiveRetentionDate; }
        @Override public void updateAccountUi() {}
        @Override public void scheduleWakeUpCall(long millis, int requestCode) {}
        @Override public boolean useTorToConnect() { return true; }
        @Override public NotificationService getNotificationService() {
            return new NotificationService(this) {
                @Override void updateErrorNotification() {}
            };
        }
        @Override public void updateConversationUi() { ui++; }
        @Override public void updateMucRosterUi() { roster++; }
        @Override public void updateConversation(Conversation conversation) {}
        @Override public void persistSelfNick(MucOptions.User self, boolean modified) {}
        @Override public boolean hydrateConversationSecrets(Conversation conversation) {
            secretHydrations.add(conversation);
            conversation.getMucOptions().setPassword(password);
            return true;
        }
        @Override public boolean rememberMucPassword(Conversation conversation, String value) {
            if (!acceptPassword) return false;
            password = value;
            conversation.getMucOptions().setPassword(value);
            return true;
        }
        Long archiveTimeOffset = 0L;
        Long accountTimeOffset;
        boolean archiveTimeError;
        java.util.function.LongSupplier archiveWallTime = System::currentTimeMillis;
        Jid archiveTimeSender;
        Jid accountTimeSender;
        final List<Jid> archiveTimeRequests = new ArrayList<>();

        @Override void sendMamArchiveTimeIq(Account account, Iq iq, Consumer<Iq> callback, long seconds) {
            sendIqPacket(account, iq, callback, seconds);
        }

        @Override public void sendIqPacket(Account account, Iq iq, Consumer<Iq> callback, Long timeout) {
            if (iq.hasChild("time", MessageArchiveService.ENTITY_TIME)) {
                archiveTimeRequests.add(iq.getTo());
                final boolean home = account.getDomain().equals(iq.getTo())
                        && !room.getJid().getDomain().equals(iq.getTo());
                final Long offset = home ? accountTimeOffset : archiveTimeOffset;
                final Jid sender = home ? accountTimeSender : archiveTimeSender;
                if (!home && archiveTimeError) {
                    callback.accept(new Iq(Iq.Type.ERROR));
                } else if (offset == null) {
                    callback.accept(Iq.TIMEOUT);
                } else {
                    final var response = new Iq(Iq.Type.RESULT);
                    response.setFrom(sender == null ? iq.getTo() : sender);
                    response.addChild("time", MessageArchiveService.ENTITY_TIME).addChild("utc")
                            .setContent(java.time.Instant.ofEpochMilli(archiveWallTime.getAsLong() + offset).toString());
                    callback.accept(response);
                }
                return;
            }
            iqs.add(callback); iqTimeouts.add(timeout);
        }
        @Override public void sendPresencePacket(Account account, Presence packet) {
            sent.add(packet);
            if (duringJoinSend != null && packet.hasChild("x", Namespace.MUC)) duringJoinSend.run();
        }
        @Override public void sendIqPacket(Account account, Iq iq, Consumer<Iq> callback) {
            if (!iq.hasChild("ping", Namespace.PING)) {
                assertFalse("MAM must not run under Conversation", Thread.holdsLock(room));
            }
            mamRequests.add(iq);
            mamCallbacks.add(callback);
        }
        @Override void dispatchMucJoinCatchup(Runnable task) { catchups.add(task); }
        @Override void dispatchMucRecoveryWrite(Runnable task) { catchups.add(task); }
        @Override ScheduledFuture<?> scheduleMamRecoveryTask(Runnable task, long delayMillis) {
            return new Deadline(task);
        }
        @Override boolean sendMucRecoveryIq(XmppConnection connection, long generation, Iq packet,
                Consumer<Iq> callback, Consumer<MamDiagnostics.Transport> trace) {
            trace.accept(MamDiagnostics.Transport.IQ_QUEUED);
            trace.accept(MamDiagnostics.Transport.IQ_WRITTEN);
            sendIqPacket(room.getAccount(), packet, callback);
            return true;
        }
        void runCatchups() {
            List<Runnable> tasks = new ArrayList<>(catchups);
            catchups.clear();
            for (Runnable task : tasks) task.run();
        }
        @Override void dispatchMucJoinTimeout(Runnable task) { task.run(); }
        @Override ScheduledFuture<?> scheduleMucJoinTimeout(Runnable task) {
            Deadline deadline = new Deadline(task);
            deadlines.add(deadline);
            return deadline;
        }
    }
    static final class Deadline implements ScheduledFuture<Object> {
        final Runnable task;
        boolean cancelled;
        Deadline(Runnable task) { this.task = task; }
        void runEvenIfCancelled() { task.run(); }
        @Override public boolean cancel(boolean interrupt) { cancelled = true; return true; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public boolean isDone() { return cancelled; }
        @Override public Object get() { return null; }
        @Override public Object get(long timeout, TimeUnit unit) { return null; }
        @Override public long getDelay(TimeUnit unit) { return unit.convert(eu.siacs.conversations.Config.CONNECT_TIMEOUT, TimeUnit.SECONDS); }
        @Override public int compareTo(Delayed other) { return 0; }
    }
}
