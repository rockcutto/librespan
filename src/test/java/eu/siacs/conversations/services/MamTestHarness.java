package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.content.ContentValues;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.MessageParser;
import eu.siacs.conversations.persistance.DatabaseBackendStub;
import eu.siacs.conversations.persistance.MamCorrectionObligation;
import eu.siacs.conversations.services.MucJoinReliabilityTest.Fixture;
import eu.siacs.conversations.services.MucJoinReliabilityTest.TestService;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadCoordinator;
import eu.siacs.conversations.storage.secure.SecureMessageTextRepository;
import eu.siacs.conversations.storage.secure.SecureContentHandle;
import eu.siacs.conversations.storage.secure.SecureContentMetadata;
import eu.siacs.conversations.storage.secure.SecureContentObject;
import eu.siacs.conversations.storage.secure.SecureContentReadSession;
import eu.siacs.conversations.storage.secure.SecureContentReadState;
import eu.siacs.conversations.storage.secure.SecureContentState;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadContext;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Consumer;

/** Controlled transport and persistence seam. NOT an SQLite/fsync or real Store crash fixture. */
final class MamTestHarness {
    static final String MAM = "urn:xmpp:mam:2", RSM = "http://jabber.org/protocol/rsm";
    final RecordingService service;
    final Fixture f;
    final MessageParser parser;
    final long floorTime;
    MamTestHarness() throws Exception { this(null, null, null); }
    static MamTestHarness initialBootstrap() throws Exception {
        var harness = new MamTestHarness();
        // A fresh room has no recovery marker. A pre-existing zero marker is a real recovery.
        harness.f.room.setMucRecoveryAnchor(null);
        return harness;
    }
    MamTestHarness(ContentValues saved, Account account, Map<String, Message> durable) throws Exception {
        service = new RecordingService();
        Conversation restored = saved == null ? null : restore(saved, account);
        f = account == null ? new Fixture(service) : new Fixture(service, account, restored);
        final var connection = new XmppConnection(f.account, service) {
            @Override public String inboundMucDeliveryUuid() { return service.smSlot; }
        };
        f.account.setXmppConnection(connection);
        var axolotl = Account.class.getDeclaredField("axolotlService");
        axolotl.setAccessible(true); axolotl.set(f.account, new AxolotlService(f.account, service));
        service.databaseBackend = new DatabaseBackendStub() {
            @Override public boolean createMessageForMam(Message message) {
                final var proof = message.getHistoricalDistinctInsert();
                if (proof != null && !proof.admission().getAsBoolean()) return false;
                service.readAtInsert.put(message.getServerMsgId(), message.isRead());
                service.rows.put(message.getServerMsgId(), message);
                service.simulatedCommitted.add(message.getUuid());
                service.writes++;
                return true;
            }
            @Override public void updateConversation(Conversation c) {
                if (service.failConversationWrite) throw new IllegalStateException("injected write failure");
                service.saved = new ContentValues(c.getContentValues());
            }
            @Override public boolean updateConversationForMam(Conversation.AttributeWrite write) {
                if (service.zeroConversationWrite) return false;
                if (write.checksMamCorrectionObligations() && service.pendingCorrections.values().stream()
                        .anyMatch(c -> c.archiveTime() >= write.mamCorrectionPolicyFloor())) return false;
                if (service.failConversationWrite) throw new IllegalStateException("injected write failure");
                String disk = service.saved == null ? write.insertAttributes()
                        : service.saved.getAsString(Conversation.ATTRIBUTES);
                try {
                    String merged = write.merge(disk);
                    if (merged == null) return false;
                    service.saved = new ContentValues(write.row);
                    service.saved.put(Conversation.ATTRIBUTES, merged);
                    return true;
                } catch (org.json.JSONException invalid) {
                    throw new AssertionError(invalid);
                }
            }
            @Override public MamCorrectionObligation.Registration recordMamCorrection(Conversation room, MamCorrectionObligation correction,
                    java.util.function.BooleanSupplier admission) {
                if (!admission.getAsBoolean()) return null;
                final var settled = service.settledCorrections.get(correction.uid());
                if (settled != null) return new MamCorrectionObligation.Registration(settled, true);
                final var stored = service.pendingCorrections.computeIfAbsent(correction.uid(), ignored -> correction);
                return new MamCorrectionObligation.Registration(stored, false);
            }
            @Override public List<MamCorrectionObligation> getPendingMamCorrections(Conversation room, String namespace) {
                return service.pendingCorrections.values().stream().filter(c -> namespace.equals(c.namespace())).toList();
            }
            @Override public List<MamCorrectionObligation> getSettledMamCorrections(Conversation room, String namespace) {
                return service.settledCorrections.values().stream().filter(c -> namespace.equals(c.namespace())).toList();
            }
            @Override public MamCorrectionObligation getWithdrawnMamCorrection(Conversation room, String namespace, String uid) {
                return service.withdrawnCorrections.get(uid);
            }
            @Override public List<MamCorrectionObligation> expireMamCorrections(Conversation room, long floor,
                    java.util.function.BooleanSupplier admission) {
                if (!admission.getAsBoolean()) return List.of();
                final var expired = service.pendingCorrections.values().stream().filter(c -> c.archiveTime() < floor).toList();
                expired.forEach(c -> service.pendingCorrections.remove(c.uid()));
                return expired;
            }
            @Override public Message getMamCorrectionPayload(Conversation room, MamCorrectionObligation correction) {
                return service.correctionPayloads.get(correction.payloadUuid());
            }
            @Override public void deleteMessageInConversation(Conversation room, Message message) {
                service.correctionPayloads.remove(message.getUuid());
            }
            @Override public List<eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction> getUnverifiedMucRetractions(
                    Conversation room, String sid) {
                return service.pendingCorrectionRetractions.getOrDefault(sid, List.of());
            }
            @Override public boolean settleMamCorrection(Conversation room, String namespace, String uid, boolean withdrawn,
                    java.util.function.BooleanSupplier admission) {
                if (!admission.getAsBoolean()) return false;
                final var settled = service.pendingCorrections.remove(uid);
                if (settled == null) return service.settledCorrections.containsKey(uid);
                service.settledCorrections.put(uid, settled);
                if (withdrawn) service.withdrawnCorrections.put(uid, settled);
                return true;
            }
            @Override public ArrayList<Message> getMessagesByLocalUuids(
                    eu.siacs.conversations.entities.Conversational c, Collection<String> ids) {
                ArrayList<Message> found = new ArrayList<>();
                for (Message m : service.rows.values()) {
                    if (c.getUuid().equals(m.getConversationUuid()) && ids.contains(m.getUuid())) found.add(m);
                }
                return found;
            }
            @Override public eu.siacs.conversations.storage.secure.SecureMessagePayloadMode getSecureMessagePayloadMode(
                    String accountUuid, String uuid) {
                if (service.correctionPayloads.containsKey(uuid)) return SecureMessagePayloadMode.PROTECTED;
                return service.rows.values().stream().filter(m -> uuid.equals(m.getUuid()))
                        .findFirst().map(Message::getSecureMessagePayloadMode).orElse(null);
            }
            @Override public SecureMessagePayloadReference findSecureMessagePayloadReference(String accountUuid, String uuid) {
                return service.correctionBodies.containsKey(uuid)
                        ? new SecureMessagePayloadReference(accountUuid, uuid, uuid, SecureMessagePayloadContext.NAMESPACE)
                        : null;
            }
            @Override public boolean updateMessage(Message m, boolean includeBody) {
                service.updates++;
                return !service.failMessageUpdate;
            }
            @Override public boolean canDeferMamArchiveForPeer(Conversation room, Message peer) {
                return room.getUuid().equals(peer.getConversationUuid()) && !peer.isDeleted()
                        && !peer.isModerated() && !peer.isRetracted()
                        && !service.ineligibleDeferredPeers.contains(peer.getUuid())
                        && service.simulatedCommitted.contains(peer.getUuid());
            }
            @Override public DeferredMamArchive findDeferredMamArchive(Conversation room, String uid) {
                return service.deferred.get(uid);
            }
            @Override public List<MamIdentityTarget> getMamIdentityTargets(Conversation room, long floor, String afterUid, int limit) {
                return service.deferred.entrySet().stream()
                        .filter(entry -> entry.getKey().compareTo(afterUid) > 0 && activeDeferred(room, entry.getValue())
                                && entry.getValue().message().getTimeSent() >= floor)
                        .sorted(Map.Entry.comparingByKey())
                        .map(entry -> new MamIdentityTarget(entry.getKey(), entry.getValue().message().getTimeSent()))
                        .limit(limit).toList();
            }
            @Override public Conversation.DeferredMamStats unavailableDeferredMamArchive(Conversation room) {
                final var times = service.deferred.values().stream().filter(row -> activeDeferred(room, row))
                        .mapToLong(row -> row.message().getTimeSent()).summaryStatistics();
                return new Conversation.DeferredMamStats((int) times.getCount(), times.getCount() == 0 ? 0 : times.getMax());
            }
            private boolean activeDeferred(Conversation room, DeferredMamArchive row) {
                final Message message = row.message();
                return row.unresolved() && row.peerUuid() != null && room.getUuid().equals(message.getConversationUuid())
                        && !message.isDeleted() && !message.isModerated() && !message.isRetracted();
            }
            @Override public int countUnavailableDeferredMamArchive(Conversation room) {
                return unavailableDeferredMamArchive(room).count();
            }
            @Override public void expireOldMessages(long timestamp, Map<String, Long> mucCutoffs) {
                service.deferred.values().removeIf(row -> row.message().getTimeSent()
                        < mucCutoffs.getOrDefault(row.message().getConversationUuid(), 0L));
            }
            @Override public boolean resolveDeferredMamArchive(Conversation room, String uid, DeferredMamArchive deferred,
                    Message peer, String verifiedRoomId, String stanzaId, String occupantId, boolean same,
                    java.util.function.BooleanSupplier admission) {
                if (!admission.getAsBoolean() || !same || !peer.getUuid().equals(deferred.peerUuid())
                        || !verifiedRoomId.equals(peer.getRoomStanzaId()) || peer.isDeleted()
                        || peer.isModerated() || peer.isRetracted()) return false;
                if (service.beforeDeferredArchiveResolveCommit != null) {
                    service.beforeDeferredArchiveResolveCommit.run();
                    if (!admission.getAsBoolean()) return false;
                }
                service.deferred.put(uid, new DeferredMamArchive(deferred.message(), deferred.peerUuid(), false));
                return true;
            }
            @Override public Message getOwnMucReflectionBySmSlot(Conversation room, String slot) {
                final Message row = service.ownReflectionReceipts.get(slot);
                return row != null && room.getUuid().equals(row.getConversationUuid()) ? row : null;
            }
            @Override public boolean acknowledgeOwnMucReflection(Conversation room, Message sent, Jid sender,
                    String roomId, String occupantId, String slot, java.util.function.BooleanSupplier admission) {
                if (!admission.getAsBoolean()) return false;
                final var candidates = getMessagesByLocalUuids(room, List.of(sent.getUuid()));
                if (candidates.size() != 1 || !service.simulatedCommitted.contains(sent.getUuid())) return false;
                final Message row = candidates.get(0);
                if (row.isCarbon() || row.isDeleted() || row.isModerated() || row.isRetracted() || row.edited()
                        || !Message.canAcknowledgeOwnMucReflection(row.getStatus())
                        || service.ownReflectionReceipts.containsValue(row)
                        || (roomId == null && slot == null && row.getStatus() >= Message.STATUS_SEND_RECEIVED)
                        || !Objects.equals(row.getCounterpart(), sent.getCounterpart())
                        || row.getRoomStanzaId() != null && !row.getRoomStanzaId().equals(roomId)
                        || row.getServerMsgId() != null && !row.getServerMsgId().equals(roomId)
                        || roomId != null && (hasVerifiedMucRetractionForRoomStanzaId(room, roomId)
                            || getMessageModeration(room, roomId) != null
                            || getHistoricalMamIdentityCandidates(room, roomId, roomId).stream()
                                .anyMatch(other -> !other.getUuid().equals(sent.getUuid())))) return false;
                if (!admission.getAsBoolean()) return false;
                if (roomId == null && slot != null && service.ownReflectionReceipts.putIfAbsent(slot, row) != null) return false;
                service.updates++;
                return true;
            }
            @Override public boolean hasActiveMucRoomObservation(Conversation room, String roomId) {
                final var row = service.roomObservations.get(roomId);
                return row != null && room.getUuid().equals(row.getConversationUuid())
                        && !row.isDeleted() && !row.isModerated() && !row.isRetracted();
            }
            @Override public boolean hasConflictingMucRoomObservation(Conversation room, String first, String second) {
                return service.roomObservations.entrySet().stream().anyMatch(entry ->
                        room.getUuid().equals(entry.getValue().getConversationUuid())
                                && (entry.getKey().equals(first) || entry.getKey().equals(second)));
            }
            @Override public boolean hasVerifiedMucRetractionForRoomStanzaId(Conversation room, String roomId) {
                return service.retractions.contains(roomId);
            }
            @Override public boolean linkMamRoomStanzaId(Conversation c, Message stored, String roomId) {
                return updateMessage(stored, false);
            }
            @Override public boolean linkHistoricalMamIdentity(Conversation c, Message stored, String archiveId, String roomId) {
                return updateMessage(stored, false);
            }
            @Override public List<Message> getHistoricalMamIdentityCandidates(
                    Conversation c, String archive, String roomId) {
                return service.rows.values().stream().filter(m -> {
                    if (!c.getUuid().equals(m.getConversationUuid())) return false;
                    final String verified = m.getMucMamArchiveUid();
                    final boolean legacy = verified == null && !m.hasDeferredMamArchiveUid();
                    return archive.equals(verified) || legacy && archive.equals(m.getServerMsgId())
                            || roomId != null && (roomId.equals(m.getRoomStanzaId())
                                || legacy && (m.getRoomStanzaId() == null || m.getRoomStanzaId().isEmpty())
                                    && roomId.equals(m.getServerMsgId()));
                }).limit(eu.siacs.conversations.xmpp.MamArchiveIdentity.CANDIDATE_LIMIT).toList();
            }
            @Override public List<Message> getMamMucIdentityCandidates(
                    Conversation c, String archiveId, String roomId) {
                return service.rows.values().stream().filter(m -> c.getUuid().equals(m.getConversationUuid())
                        && (archiveId.equals(m.getServerMsgId())
                            || (roomId != null && (roomId.equals(m.getRoomStanzaId())
                                || (m.getRoomStanzaId() == null && roomId.equals(m.getServerMsgId())))))
                ).limit(2).toList();
            }
            @Override public List<Message> getScopedMucClientIdCandidates(
                    Conversation c, String id, String alternate, Jid sender, String occupant, String roomId) {
                return service.rows.values().stream().filter(m -> !m.isPrivateMessage()
                        && c.getUuid().equals(m.getConversationUuid())
                        && ((m.getRemoteMsgId() != null
                                && (m.getRemoteMsgId().equals(id) || m.getRemoteMsgId().equals(alternate)))
                            || (m.getStatus() > Message.STATUS_RECEIVED
                                && (m.getUuid().equals(id) || m.getUuid().equals(alternate))))
                        && (sender.equals(m.getCounterpart()) || (occupant != null && occupant.equals(m.getOccupantId()))))
                        .sorted(java.util.Comparator.comparing(
                                m -> eu.siacs.conversations.xmpp.MamArchiveIdentity.distinctRoomId(roomId, m)))
                        .limit(3).toList();
            }
            @Override public List<Message> getMamCorrectionTargets(Conversation room, String clientId,
                    eu.siacs.conversations.xmpp.MucCorrectionAuthor author) {
                return service.rows.values().stream().filter(message -> !message.isPrivateMessage()
                        && !message.isDeferredArchiveHidden()
                        && room.getUuid().equals(message.getConversationUuid())
                        && (clientId.equals(message.getRemoteMsgId())
                            || message.getStatus() > Message.STATUS_RECEIVED && clientId.equals(message.getUuid()))
                        && author.matches(eu.siacs.conversations.xmpp.MucCorrectionAuthor.of(room, message)))
                        .limit(2).toList();
            }
            @Override public Message getMessageWithRoomStanzaId(Conversation c, String id) {
                final var rows = service.rows.values().stream().filter(m -> id.equals(m.getRoomStanzaId())
                        && c.getUuid().equals(m.getConversationUuid())).limit(2).toList();
                return rows.size() == 1 ? rows.get(0) : null;
            }
            @Override public Moderation getMessageModeration(Conversation c, String roomId) {
                return c.getUuid().equals(f.room.getUuid()) ? service.moderations.get(roomId) : null;
            }
            @Override public ArrayList<Message> getMessages(Conversation c, int limit) {
                service.historyProbeReads++;
                if (service.throwHistoryProbe) throw new IllegalStateException("injected history probe failure");
                if (service.unknownHistoryProbe) return null;
                ArrayList<Message> found = new ArrayList<>();
                for (Message m : service.rows.values()) if (c.getUuid().equals(m.getConversationUuid())) found.add(m);
                found.sort(Comparator.comparingLong(Message::getTimeSent).reversed());
                // The callback models a transition after the database read took its snapshot.
                if (service.duringHistoryProbe != null) service.duringHistoryProbe.run();
                return new ArrayList<>(found.subList(0, Math.min(limit, found.size())));
            }
            @Override public ArrayList<Message> getMessages(Conversation c, int limit, long time, boolean forward) {
                service.historyPageReads++;
                ArrayList<Message> page = new ArrayList<>(service.localHistoryPage);
                service.localHistoryPage.clear();
                return page;
            }
            @Override public boolean createProtectedTextMessage(Message m, String accountUuid) { return !service.dropProtectedMetadata; }
            @Override public Message getMessageWithServerMsgId(Conversation c, String id) {
                return service.rows.values().stream()
                        .filter(m -> id.equals(m.getServerMsgId()) && c.getUuid().equals(m.getConversationUuid()))
                        .findFirst().orElse(null);
            }
            @Override public Message getMessageWithRemoteMsgId(Conversation c, String id) {
                return service.rows.values().stream().filter(m -> c.getUuid().equals(m.getConversationUuid())
                        && id.equals(m.getRemoteMsgId())).findFirst().orElse(null);
            }
        };
        if (durable != null) {
            service.rows.putAll(durable);
            // Only these test-mode successful rows model prior commits. Metadata-only rows do not.
            durable.values().stream().filter(m -> m.getSecureMessagePayloadMode() == null)
                    .forEach(m -> service.simulatedCommitted.add(m.getUuid()));
        }
        if (saved != null) service.saved = new ContentValues(saved);
        floorTime = System.currentTimeMillis() - 60_000;
        if (saved == null) f.room.setMucRecoveryAnchor(new MamReference(floorTime, "floor:opaque:z", MAM));
        parser = parserForCurrentAttempt();
    }
    MessageParser parserForCurrentAttempt() {
        final var connection = f.account.getXmppConnection();
        final long generation = connection.getConnectionAttemptGeneration();
        return new MessageParser(service, f.account, () -> f.account.getXmppConnection() == connection
                && connection.getConnectionAttemptGeneration() == generation);
    }
    static Conversation restore(ContentValues v, Account account) {
        Conversation c = new Conversation(v.getAsString(Conversation.UUID), v.getAsString(Conversation.NAME),
                v.getAsString(Conversation.CONTACT), v.getAsString(Conversation.ACCOUNT),
                Jid.of(v.getAsString(Conversation.CONTACTJID)), v.getAsLong(Conversation.CREATED),
                v.getAsInteger(Conversation.STATUS), v.getAsInteger(Conversation.MODE),
                v.getAsString(Conversation.ATTRIBUTES), null);
        c.setAccount(account); return c;
    }
    void join() {
        if (service.advertiseNonAnonymous) f.room.setAttribute("accept_non_anonymous", true);
        if (service.saved == null && f.room.getMucRecoveryAnchor() != null) {
            service.saved = new ContentValues(f.room.getContentValues());
        }
        service.joinMuc(f.room);
        Iq disco = new Iq(Iq.Type.RESULT);
        var info = disco.addChild("query", Namespace.DISCO_INFO);
        if (service.advertiseMam) info.addChild("feature").setAttribute("var", MAM);
        if (service.advertiseSid) info.addChild("feature").setAttribute("var", Namespace.STANZA_IDS);
        if (service.advertiseOccupantId) info.addChild("feature").setAttribute("var", Namespace.OCCUPANT_ID);
        if (service.advertiseNonAnonymous) info.addChild("feature").setAttribute("var", "muc_nonanonymous");
        if (service.advertiseMamExtended) {
            info.addChild("feature").setAttribute("var", Namespace.MESSAGE_ARCHIVE_MANAGEMENT_EXTENDED);
        }
        service.iqs.get(service.iqs.size() - 1).accept(disco);
        f.selfPresence(); drain();
    }
    void drain() { for (int i = 0; i < 8 && !service.catchups.isEmpty(); i++) service.runCatchups(); }
    String id(int i) { return service.mamRequests.get(i).findChild("query", MAM).getAttribute("queryid"); }
    MessageArchiveService.Query query(int i) { return service.getMessageArchiveService().findQuery(id(i)); }
    String cursor(int i, String direction) {
        return service.mamRequests.get(i).findChild("query", MAM).findChild("set", RSM).findChildContent(direction);
    }
    im.conversations.android.xmpp.model.stanza.Message live(int n, long time) {
        var m = new im.conversations.android.xmpp.model.stanza.Message();
        m.setFrom(Jid.of("room@conference.example/peer")); m.setTo(f.account.getJid());
        m.setAttribute("type", "groupchat"); m.setId("message-" + n); m.setBody("synthetic " + n);
        m.addChild("stanza-id", Namespace.STANZA_IDS).setAttribute("by", f.room.getJid().asBareJid().toString())
                .setAttribute("id", "archive-" + n);
        m.addChild("delay", "urn:xmpp:delay").setAttribute("stamp", java.time.Instant.ofEpochMilli(time).toString());
        return m;
    }

    /** Delayed XEP-0045 join history without stanza-id or client id (legacy no-MAM/no-SID room). */
    im.conversations.android.xmpp.model.stanza.Message legacyReplay(int n, long time) {
        var m = new im.conversations.android.xmpp.model.stanza.Message();
        m.setFrom(Jid.of("room@conference.example/peer")); m.setTo(f.account.getJid());
        m.setAttribute("type", "groupchat"); m.setBody("synthetic " + n);
        m.addChild("delay", "urn:xmpp:delay").setAttribute("from", f.room.getJid().asBareJid().toString())
                .setAttribute("stamp", java.time.Instant.ofEpochMilli(time).toString());
        return m;
    }
    im.conversations.android.xmpp.model.stanza.Message envelope(String query, int n, long time) {
        var m = new im.conversations.android.xmpp.model.stanza.Message();
        m.setFrom(f.room.getJid().asBareJid()); m.setTo(f.account.getJid());
        var result = m.addChild("result", MAM).setAttribute("queryid", query).setAttribute("id", "archive-" + n);
        var forwarded = new im.conversations.android.xmpp.model.forward.Forwarded(); result.addChild(forwarded);
        forwarded.addChild("delay", "urn:xmpp:delay").setAttribute("stamp", java.time.Instant.ofEpochMilli(time).toString());
        forwarded.addChild(live(n, time)); return m;
    }
    void result(int page, int n) { parser.accept(envelope(id(page), n, floorTime + n * 1000L)); }
    static Iq fin(boolean complete, String first, String last) {
        Iq iq = new Iq(Iq.Type.RESULT);
        var fin = iq.addChild("fin", MAM).setAttribute("complete", String.valueOf(complete));
        var set = fin.addChild("set", RSM);
        if (first != null) set.addChild("first").setContent(first);
        if (last != null) set.addChild("last").setContent(last);
        return iq;
    }
    void finish(int i, boolean complete, String first, String last) {
        service.mamCallbacks.get(i).accept(fin(complete, first, last)); drain();
    }
    void finishMessages(int i, boolean complete, int first, int last) {
        finish(i, complete, "archive-" + first, "archive-" + last);
    }
    void finishUnstable(int i, String first, String last) {
        final Iq response = fin(true, first, last);
        response.findChild("fin", MAM).setAttribute("stable", "false");
        service.mamCallbacks.get(i).accept(response);
        drain();
    }
    void timeout(int i) { service.mamCallbacks.get(i).accept(Iq.TIMEOUT); drain(); }
    static Iq itemNotFound() {
        Iq iq = new Iq(Iq.Type.ERROR);
        var error = new im.conversations.android.xmpp.model.error.Error();
        error.setCondition(new im.conversations.android.xmpp.model.error.Condition.ItemNotFound());
        iq.addExtension(error); return iq;
    }
    static class RecordingService extends TestService {
        final Map<String, MamCorrectionObligation> pendingCorrections = new LinkedHashMap<>();
        final Map<String, MamCorrectionObligation> settledCorrections = new LinkedHashMap<>();
        final Map<String, MamCorrectionObligation> withdrawnCorrections = new LinkedHashMap<>();
        final Map<String, List<eu.siacs.conversations.persistance.DatabaseBackend.PendingRetraction>>
                pendingCorrectionRetractions = new HashMap<>();
        final Map<String, Message> correctionPayloads = new LinkedHashMap<>();
        final Map<String, String> correctionBodies = new HashMap<>();
        boolean modelProtectedCorrectionPayloads;
        boolean failCorrectionRetirement;
        String appliedCorrectionBody;
        final Map<String, Message> rows = new LinkedHashMap<>();
        final Map<String, eu.siacs.conversations.persistance.DatabaseBackend.DeferredMamArchive> deferred = new HashMap<>();
        final Set<String> ineligibleDeferredPeers = new HashSet<>();
        boolean deferredScsAvailable;
        boolean deferredPrivacyAllowed = true;
        Runnable beforeDeferredArchiveResolveCommit;
        @Override public java.util.function.BooleanSupplier deferredMamAdmission(Message message,
                java.util.function.BooleanSupplier ownsStream) {
            return () -> deferredPrivacyAllowed && ownsStream.getAsBoolean();
        }
        @Override void publishMamCorrectionPayload(SecureMessageTextRepository repository, Message message,
                java.util.function.BooleanSupplier admission) throws IOException {
            if (!modelProtectedCorrectionPayloads || !admission.getAsBoolean()) throw new IOException("Store unavailable");
            correctionBodies.put(message.getUuid(), message.getBody());
            message.setBody("");
            message.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
            correctionPayloads.put(message.getUuid(), message);
        }
        Runnable afterCorrectionStaging;
        @Override MamCorrectionObligation.Registration stageMamCorrection(Conversation room,
                MamCorrectionObligation correction, Message edit, java.util.function.BooleanSupplier admission) {
            final var registration = super.stageMamCorrection(room, correction, edit, admission);
            if (registration != null && afterCorrectionStaging != null) afterCorrectionStaging.run();
            return registration;
        }
        @Override public boolean persistDeferredMamArchive(Message message, java.util.function.BooleanSupplier admission,
                Consumer<MamDiagnostics.Reason> failure) {
            if (!deferredScsAvailable) {
                // Older fixtures model the fail-closed result, without configuring a durable Store.
                failure.accept(MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY);
                return false;
            }
            if (!admission.getAsBoolean() || !persistIncomingMessage(message, failure)) return false;
            final var proof = message.getHistoricalDistinctInsert();
            message.setServerMsgId(null);
            deferred.put(proof.deferredArchiveUid(), new eu.siacs.conversations.persistance.DatabaseBackend.DeferredMamArchive(
                    message, proof.deferredPeerUuid(), true));
            return true;
        }
        @Override public boolean verifyDeferredMamArchive(Message replay, Message stored,
                java.util.function.BooleanSupplier admission, boolean retry) {
            return admission.getAsBoolean() && isMamMessagePersisted(stored);
        }
        @Override public void retireMatchedDeferredMamArchive(Conversation room, String uuid,
                java.util.function.BooleanSupplier admission) {}
        final Set<String> simulatedCommitted = new HashSet<>();
        final Map<String, Boolean> readAtInsert = new LinkedHashMap<>();
        final Map<String, eu.siacs.conversations.persistance.DatabaseBackend.Moderation> moderations =
                new HashMap<>();
        @Override public void updateUnreadCountBadge() {}

        int calls, writes, failureAt = -1, failures, updates;
        boolean zeroConversationWrite, failMessageUpdate, unknownHistoryProbe, throwHistoryProbe;
        boolean advertiseOccupantId, advertiseMamExtended, advertiseNonAnonymous;
        boolean advertiseMam = true, advertiseSid = true;
        String smSlot;
        final Map<String, Message> ownReflectionReceipts = new HashMap<>();
        final Map<String, Message> roomObservations = new HashMap<>();
        Runnable beforeGuardedInsertCommit;
        final Set<String> retractions = new HashSet<>();
        final List<String> protectedOriginalRetries = new ArrayList<>();
        eu.siacs.conversations.storage.secure.IncomingMucEditResult incomingEditOutcome;
        int protectedEditCalls;
        boolean modelArchivedEditConfirmation;
        int archivedEditConfirmations;
        @Override public boolean allowMessageCorrection() { return true; }
        @Override public MamDiagnostics.Reason retryProtectedMucOriginal(Message replay, Message duplicate, String slot,
                java.util.function.BooleanSupplier ownsStream) {
            if (smSlot == null) return super.retryProtectedMucOriginal(replay, duplicate, slot, ownsStream);
            protectedOriginalRetries.add(slot);
            if (!smSlot.equals(slot) || !slot.equals(duplicate.getUuid()) || !ownsStream.getAsBoolean())
                return MamDiagnostics.Reason.SCS_RESERVATION_REJECTED;
            simulatedCommitted.add(duplicate.getUuid());
            return null;
        }
        @Override public eu.siacs.conversations.storage.secure.IncomingMucEditResult replaceIncomingProtectedMucEdit(
                Conversation room, Message resident, Message edit, String clientId, long archiveTime, String archiveId,
                String proof, boolean verifyArchiveOrder, java.util.function.BooleanSupplier ownsStream, Runnable residentMismatch) {
            if (incomingEditOutcome == null)
                return super.replaceIncomingProtectedMucEdit(room, resident, edit, clientId, archiveTime, archiveId,
                        proof, verifyArchiveOrder, ownsStream, residentMismatch);
            protectedEditCalls++;
            if (modelProtectedCorrectionPayloads && incomingEditOutcome.isDurable()) appliedCorrectionBody = edit.getBody();
            return incomingEditOutcome;
        }
        @Override public eu.siacs.conversations.storage.secure.IncomingMucEditResult confirmArchivedMucEdit(
                Conversation room, Message resident, Message edit, String clientId, long archiveTime, String archiveId,
                String proof, java.util.function.BooleanSupplier ownsStream, Runnable residentMismatch) {
            if (!modelArchivedEditConfirmation) {
                return super.confirmArchivedMucEdit(room, resident, edit, clientId, archiveTime, archiveId,
                        proof, ownsStream, residentMismatch);
            }
            archivedEditConfirmations++;
            return resident.prepareIncomingCorrection(edit.getRemoteMsgId(), archiveId, archiveTime, proof, true);
        }
        Runnable duringHistoryProbe;
        Runnable afterPersistedCheck;
        int historyProbeReads, historyPageReads;
        final List<Message> localHistoryPage = new ArrayList<>();
        boolean throwWrite, realScsFailure, failConversationWrite, dropProtectedMetadata;
        ContentValues saved;
        NotificationService notificationOverride;
        Consumer<Consumer<Iq>> duringMamSend;
        MamDiagnostics.Transport rejectRecoveryTransport;
        boolean holdRecoveryTransportWrite;
        boolean rejectRecoveryTimers;
        boolean rejectLegacyFinTimer;
        final List<Runnable> mamFinTimeouts = new ArrayList<>();
        final List<Runnable> mamRecoveryTasks = new ArrayList<>();
        @Override java.util.concurrent.ScheduledFuture<?> scheduleMamRecoveryTask(Runnable task, long delayMillis) {
            if (rejectRecoveryTimers) return null;
            mamRecoveryTasks.add(task);
            return new MucJoinReliabilityTest.Deadline(task);
        }
        final List<Runnable> heldRecoveryWrites = new ArrayList<>();
        boolean holdRecoveryWrites;

        @Override void dispatchMucRecoveryWrite(Runnable work) {
            if (holdRecoveryWrites) heldRecoveryWrites.add(work);
            else super.dispatchMucRecoveryWrite(work);
        }
        @Override java.util.concurrent.ScheduledFuture<?> scheduleMamFinTimeout(Runnable timeout) {
            if (rejectLegacyFinTimer) return null;
            mamFinTimeouts.add(timeout);
            return new MucJoinReliabilityTest.Deadline(timeout);
        }
        SecureMessageTextRepository failingRepository;
        @Override boolean writeMucRecoveryAnchorRow(Conversation.AttributeWrite c) {
            return databaseBackend.updateConversationForMam(c);
        }
        @Override public boolean isMamMessagePersisted(Message m) {
            // Successful storage is deliberately simulated in this transport fixture. Unknown,
            // pending and unavailable rows go through the actual production validation method.
            if (m != null && simulatedCommitted.contains(m.getUuid())) {
                if (afterPersistedCheck != null) afterPersistedCheck.run();
                return true;
            }
            return super.isMamMessagePersisted(m);
        }
        @Override boolean isSecureContentAccountAvailableForMutation(Message m) { return true; }
        @Override public SecureMessagePayloadCoordinator getSecureMessagePayloadCoordinator() {
            if (!modelProtectedCorrectionPayloads) return super.getSecureMessagePayloadCoordinator();
            return (SecureMessagePayloadCoordinator) Proxy.newProxyInstance(
                    SecureMessagePayloadCoordinator.class.getClassLoader(), new Class<?>[]{SecureMessagePayloadCoordinator.class},
                    (p, method, args) -> {
                        if (!method.getName().equals("retire") || args.length != 2) throw new AssertionError(method.getName());
                        if (failCorrectionRetirement) throw new IOException("injected correction retirement failure");
                        correctionBodies.remove((String) args[1]);
                        return null;
                    });
        }
        @Override public SecureMessageTextRepository getSecureMessageTextRepository() {
            if (failingRepository == null) {
                SecureMessagePayloadCoordinator coordinator = (SecureMessagePayloadCoordinator) Proxy.newProxyInstance(
                        SecureMessagePayloadCoordinator.class.getClassLoader(), new Class<?>[]{SecureMessagePayloadCoordinator.class},
                        (p, method, args) -> {
                            if (method.getName().equals("openProtectedTextPayload") && modelProtectedCorrectionPayloads) {
                                return openCorrectionPayload((SecureMessagePayloadContext) args[0]);
                            }
                            throw new IOException("injected SCS failure");
                        });
                failingRepository = new SecureMessageTextRepository(coordinator, databaseBackend);
            }
            return failingRepository;
        }
        private SecureContentReadSession openCorrectionPayload(SecureMessagePayloadContext context) throws IOException {
            final String body = correctionBodies.get(context.getMessageUuid());
            if (body == null) throw new IOException("missing correction object");
            final var stored = new SecureContentObject(new SecureContentMetadata(context.getAccountUuid(),
                    context.getMessageUuid(), SecureMessagePayloadContext.NAMESPACE, context.getMessageUuid(),
                    null, null, null, SecureContentState.COMMITTED, null, 0));
            return new SecureContentReadSession() {
                @Override public SecureContentHandle getHandle() { return stored.getHandle(); }
                @Override public SecureContentReadState getState() { return SecureContentReadState.OPEN; }
                @Override public InputStream openPlaintextInputStream() {
                    return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                }
                @Override public SecureContentObject verifyTerminal() { return stored; }
                @Override public void close() {}
            };
        }
        @Override public boolean persistIncomingMessage(Message m) {
            return persistIncomingMessage(m, ignored -> {});
        }
        @Override protected boolean persistIncomingMessage(Message m,
                Consumer<MamDiagnostics.Reason> reason) {
            calls++;
            if (calls == failureAt) {
                failures++;
                if (realScsFailure) return super.persistIncomingMessage(m, reason);
                if (throwWrite) throw new IllegalStateException("injected DB exception");
                return false;
            }
            final var proof = m.getHistoricalDistinctInsert();
            if (proof != null) {
                if (!proof.admission().getAsBoolean()) return false;
                if (beforeGuardedInsertCommit != null) beforeGuardedInsertCommit.run();
                if (!proof.admission().getAsBoolean()) return false;
            }
            readAtInsert.put(m.getServerMsgId(), m.isRead());
            rows.put(m.getServerMsgId(), m); simulatedCommitted.add(m.getUuid()); writes++; return true;
        }
        @Override public Account findAccountByUuid(String uuid) {
            return room.getAccount().getUuid().equals(uuid) ? room.getAccount() : null;
        }
        @Override public Conversation find(Account a, Jid j, Jid counterpart) { return room; }
        @Override public boolean checkIsArchived(Account a, Jid j, Jid counterpart) { return false; }
        @Override public Conversation findOrCreateConversation(Account a, Jid j, MessageArchiveService.Query q,
                boolean muc, boolean join, boolean async, Jid counterpart) { return room; }
        @Override public boolean confirmMessages() { return false; }
        @Override public boolean sendChatStates() { return false; }
        @Override boolean sendMucRecoveryIq(XmppConnection connection, long generation, Iq packet,
                Consumer<Iq> callback, Consumer<MamDiagnostics.Transport> trace) {
            if (rejectRecoveryTransport != null) {
                trace.accept(rejectRecoveryTransport);
                return false;
            }
            if (holdRecoveryTransportWrite) {
                trace.accept(MamDiagnostics.Transport.IQ_QUEUED);
                sendIqPacket(room.getAccount(), packet, callback);
                return true;
            }
            return super.sendMucRecoveryIq(connection, generation, packet, callback, trace);
        }
        @Override public void sendIqPacket(Account a, Iq iq, Consumer<Iq> callback) {
            super.sendIqPacket(a, iq, callback);
            if (duringMamSend != null) duringMamSend.accept(callback);
        }
        @Override public NotificationService getNotificationService() {
            if (notificationOverride != null) return notificationOverride;
            return new NotificationService(this) {
                @Override void updateErrorNotification() {}
                @Override public void pushPersistedIncoming(Message m, boolean freshLive) {}
                @Override public void push(Message m) {}
                @Override public void pushFromBacklog(Message m) {}
                @Override public void finishBacklog(boolean notify, Account a) {}
            };
        }
    }
}
