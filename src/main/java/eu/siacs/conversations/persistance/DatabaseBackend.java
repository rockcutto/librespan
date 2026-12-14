package eu.siacs.conversations.persistance;

import eu.siacs.conversations.storage.secure.IncomingMucEditResult;
import android.database.Cursor;

import androidx.annotation.Nullable;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.IdentityKeyPair;
import org.whispersystems.libsignal.SignalProtocolAddress;
import org.whispersystems.libsignal.state.PreKeyRecord;
import org.whispersystems.libsignal.state.SessionRecord;
import org.whispersystems.libsignal.state.SignedPreKeyRecord;

import java.io.File;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.PresenceTemplate;
import eu.siacs.conversations.entities.Roster;
import eu.siacs.conversations.entities.ServiceDiscoveryResult;
import eu.siacs.conversations.storage.secure.SecureContentMetadataStore;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationRecord;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadRetirementRecord;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.services.ShortcutService;
import eu.siacs.conversations.utils.Resolver;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MucCorrectionAuthor;
import eu.siacs.conversations.xmpp.mam.MamReference;

public interface DatabaseBackend extends SecureContentMetadataStore {
    SQLiteDatabase getWritableDatabase();
    SQLiteDatabase getReadableDatabase();

    boolean requiresMessageIndexRebuild();
    void rebuildMessagesIndex();
    void createConversation(Conversation conversation);
    void createMessage(Message message);

    /** MAM-only checked insert. Unsupported backends fail closed; never infer success from void. */
    default boolean createMessageForMam(Message message) { return false; }

    /** MAM recovery marker write must affect exactly one conversation row. */
    default boolean updateConversationForMam(Conversation.AttributeWrite write) { return false; }

    default MamCorrectionObligation.Registration recordMamCorrection(Conversation room, MamCorrectionObligation correction,
            java.util.function.BooleanSupplier admission) { return null; }
    default boolean createMamCorrectionPayload(Message message, String accountUuid,
            java.util.function.BooleanSupplier admission) { return false; }
    default List<MamCorrectionObligation> getPendingMamCorrections(Conversation room, String namespace) {
        return List.of();
    }
    default List<MamCorrectionObligation> getSettledMamCorrections(Conversation room, String namespace) {
        return List.of();
    }
    default MamCorrectionObligation getWithdrawnMamCorrection(Conversation room, String namespace, String uid) { return null; }
    default List<MamCorrectionObligation> expireMamCorrections(Conversation room, long policyFloor,
            java.util.function.BooleanSupplier admission) { return List.of(); }
    default Message getMamCorrectionPayload(Conversation room, MamCorrectionObligation correction) { return null; }
    default boolean isMamCorrectionPayload(String accountUuid, String uuid) { return false; }
    default boolean resetUnpublishedMamCorrectionPayload(Conversation room, MamCorrectionObligation correction,
            java.util.function.BooleanSupplier admission) { return false; }
    default boolean settleMamCorrection(Conversation room, String namespace, String uid,
            java.util.function.BooleanSupplier admission) {
        return settleMamCorrection(room, namespace, uid, false, admission);
    }
    default boolean settleMamCorrection(Conversation room, String namespace, String uid, boolean withdrawn,
            java.util.function.BooleanSupplier admission) { return false; }

    /** Creates or confirms an owned pending attachment row before transport dispatch. */
    boolean prepareOutgoingAttachmentMessage(Message message, boolean insert);

    /** CAS-publishes only canonical attachment params; never a generic text body. */
    boolean persistOutgoingAttachmentUpload(Message message, String expectedBody, String remoteUrl);

    /**
     * Atomically persists message metadata with an empty body and claims protected PENDING mode.
     */
    boolean createProtectedTextMessage(Message message, String accountUuid);

    /** Only an exact archive replay can retry an unlinked initial protected payload. */
    default boolean reserveMamProtectedOriginal(Message replay, String uuid) { return false; }
    default boolean reserveMamProtectedOriginal(Message replay, String uuid, String smSlot) {
        return smSlot == null && reserveMamProtectedOriginal(replay, uuid);
    }


    default eu.siacs.conversations.services.MamDiagnostics.Reason mamOriginalReservationFailure(
            Message replay, String uuid) {
        return eu.siacs.conversations.services.MamDiagnostics.Reason.SCS_RESERVATION_REJECTED;
    }

    default List<Message> getMamMucIdentityCandidates(Conversation room, String archiveId, String roomId) {
        final Message archive = getMessageWithServerMsgId(room, archiveId);
        final Message roomStanza = roomId == null ? null : getMessageWithRoomStanzaId(room, roomId);
        final Message legacy = roomId == null || roomStanza != null ? null : getMessageWithServerMsgId(room, roomId);
        final Message live = legacy != null && legacy.getRoomStanzaId() == null ? legacy : roomStanza;
        if (archive == null) return live == null ? List.of() : List.of(live);
        return live == null || archive.getUuid().equals(live.getUuid()) ? List.of(archive) : List.of(archive, live);
    }

    default List<Message> getHistoricalMamIdentityCandidates(Conversation room, String archiveId, String roomId) {
        return getMamMucIdentityCandidates(room, archiveId, roomId);
    }

    default List<Message> getMamMucClientIdCandidates(Conversation room, String clientId, Jid sender) {
        final Message candidate = getMessageWithRemoteMsgId(room, clientId);
        return candidate != null && sender.equals(candidate.getCounterpart()) ? List.of(candidate) : List.of();
    }

    default List<Message> getScopedMucClientIdCandidates(Conversation room, String clientId,
            String alternateId, Jid sender, String occupantId, String roomId) {
        return getMamMucClientIdCandidates(room, clientId, sender);
    }

    default List<Message> getMamCorrectionTargets(Conversation room, String clientId, MucCorrectionAuthor author) {
        return List.of();
    }

    /** Adds missing identity columns after the archive reader proves their relationship. */
    default boolean linkHistoricalMamIdentity(Conversation room, Message stored, String archiveId, String roomId) {
        return false;
    }

    default boolean linkMamRoomStanzaId(Conversation room, Message stored, String roomStanzaId) {
        return false;
    }

    default boolean canResolveMamProtectedOriginalPublication(
            Message replay, SecureMessagePayloadPublicationRecord publication, boolean discard) { return false; }
    default boolean canResolveMamProtectedOriginalPublication(Message replay, SecureMessagePayloadPublicationRecord journal, boolean discard, String smSlot) {
        return smSlot == null && canResolveMamProtectedOriginalPublication(replay, journal, discard);
    }


    /** Apply an exact journal transition while the historical identity and ownership still match. */
    default boolean resolveMamProtectedOriginalPublication(
            Message replay, SecureMessagePayloadPublicationRecord publication, boolean discard) { return false; }
    default boolean resolveMamProtectedOriginalPublication(Message replay, SecureMessagePayloadPublicationRecord journal, boolean discard, String smSlot) {
        return smSlot == null && resolveMamProtectedOriginalPublication(replay, journal, discard);
    }


    /** Applies durable classification metadata without opening or decrypting Store content. */
    void loadSecureMessagePayloadModes(String accountUuid, List<Message> messages);
    void createAccount(Account account);
    void insertDiscoveryResult(ServiceDiscoveryResult result);
    ServiceDiscoveryResult findDiscoveryResult(final String hash, final String ver);
    void saveResolverResult(String domain, Resolver.Result result);
    Resolver.Result findResolverResult(String domain);
    void insertPresenceTemplate(PresenceTemplate template);
    List<PresenceTemplate> getPresenceTemplates();
    CopyOnWriteArrayList<Conversation> getConversations(int status);
    ArrayList<Message> getMessages(Conversation conversations, int limit);

    /** Lightweight cold-start projection. Content and SCS payloads are never loaded here. */
    default Map<String, Long> getMucUnreadRows(Conversation conversation) { return Map.of(); }

    default void markMucMessagesRead(Conversation conversation, List<String> messageUuids) {}
    ArrayList<Message> getMessagesNearUuid(Conversation conversation, int limit, String uuid);
    ArrayList<Message> getMessagesByIds(Conversation conversation, Set<String> ids);
    ArrayList<Message> getMessagesByLocalUuids(
            Conversational conversation, Collection<String> uuids);
    ArrayList<Message> getMessages(Conversation conversation, int limit, long timestamp, boolean isForward);
    List<String> markFileAsDeleted(final File file, final boolean internal);
    void markFileAsDeleted(List<String> uuids);
    void markFilesAsChanged(List<FilePathInfo> files);
    List<FilePathInfo> getFilePathInfo();
    List<FilePath> getRelativeFilePaths(String account, Jid jid, int limit);
    List<AttachmentMessageRecord> getAttachmentMessageRecords(
            String account,
            Jid jid,
            long beforeTimeSent,
            String beforeMessageUuid,
            int limit);

    @FunctionalInterface
    interface AttachmentChangeListener {
        /** A null account or JID means the change may affect all values in that dimension. */
        void onAttachmentsChanged(@Nullable String account, @Nullable Jid bareJid);
    }

    default void addAttachmentChangeListener(final AttachmentChangeListener listener) {}
    default void removeAttachmentChangeListener(final AttachmentChangeListener listener) {}
    default void onAttachmentRelationIndexRebuilt() {}

    Map<Integer, FilePath> getRelativeFilePathsForConversationForMonth(String uuid, int year, int month);
    /** Stored even when the target has not yet been loaded from MAM. */
    boolean recordMessageModeration(Conversation conversation, String roomStanzaId,
            String by, String reason, long stamp);
    Moderation getMessageModeration(Conversation conversation, String roomStanzaId);
    List<String[]> getPendingModeratedMessageIds();
    void markMessageModerationRetired(String accountUuid, String messageUuid);
    /** Store an unverified XEP-0424 MUC event; never mutates the target. */
    boolean recordUnverifiedMucRetraction(
            Conversation room, String requestId, String targetRoomStanzaId,
            Jid senderFullJid, String senderOccupantId, long eventTime);

    default boolean recordUnverifiedMucRetraction(
            Conversation room, String requestId, String targetRoomStanzaId,
            Jid senderFullJid, String senderOccupantId, long eventTime,
            java.util.function.Consumer<eu.siacs.conversations.services.MamDiagnostics.Reason> failure) {
        return recordUnverifiedMucRetraction(room, requestId, targetRoomStanzaId, senderFullJid,
                senderOccupantId, eventTime);
    }

    default String recordIncomingMucRetraction(Conversation room, String legacyId, String clientKey, String eventKey,
            boolean authoritativeEvent, String target, Jid sender, String occupant, long eventTime,
            java.util.function.Consumer<eu.siacs.conversations.services.MamDiagnostics.Reason> failure) {
        final String id = legacyId == null || legacyId.isBlank() ? eventKey : legacyId;
        return recordUnverifiedMucRetraction(room, id, target, sender, occupant, eventTime, failure) ? id : null;
    }

    /** Bounded snapshot of events awaiting sender verification. */
    List<PendingRetraction> getUnverifiedMucRetractions(
            Conversation room, String targetRoomStanzaId);

    /**
     * Verify an incoming MUC retraction against exactly one persisted
     * message. Does not scrub content or acknowledge remote deletion.
     */
    boolean verifyUnverifiedMucRetraction(
            Conversation room, String requestId);

    /**
     * Atomically scrub durable message presentation fields and move
     * VERIFIED -> RETIRE_PENDING. Does NOT retire SCS content.
     * Not to be invoked until runtime retirement/recovery is wired.
     */
    boolean beginVerifiedMucRetractionRetirement(
            Conversation room, String requestId);

    /** An account-scoped, durable SCS retirement job. */
    final class PendingRetractionRetirement {
        public final String accountUuid;
        public final String conversationUuid;
        public final String requestId;
        public final String messageUuid;

        public PendingRetractionRetirement(
                String accountUuid,
                String conversationUuid,
                String requestId,
                String messageUuid) {
            this.accountUuid = accountUuid;
            this.conversationUuid = conversationUuid;
            this.requestId = requestId;
            this.messageUuid = messageUuid;
        }
    }

    /** Returns up to 128 verified, scrubbed retirement jobs. */
    /** Verified events not yet transitioned to RETIRE_PENDING. */
    List<PendingRetractionRetirement>
            getVerifiedMucRetractionsToResume();

    List<PendingRetractionRetirement>
            getPendingMucRetractionRetirements();

    /**
     * Call only AFTER successful SCS retirement and cache invalidation.
     * Changes both durable states atomically.
     */
    boolean completeMucRetractionRetirement(
            PendingRetractionRetirement job);

    final class PendingRetraction {
        public final String requestId;
        public final String targetRoomStanzaId;
        public final String senderFullJid;
        public final String senderOccupantId;
        public final long eventTime;

        public PendingRetraction(
                String requestId, String targetRoomStanzaId,
                String senderFullJid, String senderOccupantId,
                long eventTime) {
            this.requestId = requestId;
            this.targetRoomStanzaId = targetRoomStanzaId;
            this.senderFullJid = senderFullJid;
            this.senderOccupantId = senderOccupantId;
            this.eventTime = eventTime;
        }
    }

    /** Account-scoped durable XEP-0424 retraction check. */
    boolean isMessageRetracted(String accountUuid, String messageUuid);

    /** True only for a verified, durably associated MUC retraction. */
    boolean hasVerifiedMucRetractionForRoomStanzaId(
            Conversation room, String roomStanzaId);

    Message getMessageWithRoomStanzaId(Conversation conversation, String roomStanzaId);

    default boolean hasMessageWithRoomStanzaId(
            final Conversation conversation, final String roomStanzaId) {
        if (conversation == null || roomStanzaId == null || roomStanzaId.isEmpty()) {
            return false;
        }
        final SQLiteDatabase db = getReadableDatabase();
        if (db == null) {
            return false;
        }
        try (final Cursor cursor =
                db.rawQuery(
                        "SELECT 1 FROM "
                                + Message.TABLENAME
                                + " WHERE "
                                + Message.CONVERSATION
                                + "=? AND "
                                + Message.ROOM_STANZA_ID
                                + "=? LIMIT 1",
                        new String[] {conversation.getUuid(), roomStanzaId})) {
            return cursor.moveToFirst();
        }
    }

    final class Moderation {
        public final String by;
        public final String reason;
        public final long stamp;

        public Moderation(String by, String reason, long stamp) {
            this.by = by;
            this.reason = reason;
            this.stamp = stamp;
        }
    }

    Message getMessageWithServerMsgId(
            final Conversation conversation, final String messageId);
    Message getMessageWithUuidOrRemoteId(
            final Conversation conversation, final String messageId);
    Message getMessageWithRemoteMsgId(
            final Conversation conversation, final String remoteMsgId);
    Conversation findConversation(final String uuid);
    Conversation findConversation(final Account account, final Jid contactJid, final Jid counterpart);
    String findConversationUuid(final Jid account, final Jid jid);
    boolean deleteConversation(final Account account, final Jid contactJid, final Jid counterpart);
    void updateConversation(final Conversation conversation);
    List<Account> getAccounts();
    List<Jid> getAccountJids(final boolean enabledOnly);
    boolean updateAccount(Account account);

    /** Checks that the account row contains no legacy authentication secrets. */
    boolean areMigratedAccountSecretsScrubbed(String accountUuid);

    boolean deleteAccount(final Account account);
    boolean updateMessage(final Message message, final boolean includeBody);
    boolean updateMessage(final Message message, final String uuid);

    /** Account-scoped persistence boundary for future protected message payload references. */
    boolean hasMessageForAccount(String accountUuid, String messageUuid);

    /**
     * Captures message ownership identities for crypto-first conversation retirement.
     *
     * This returns identifiers only, never message bodies or storage paths. It deliberately joins
     * through the owning conversation account so a caller cannot retire another account's media
     * by supplying only a conversation UUID.
     */
    default List<String> getMessageUuidsForConversation(
            final String accountUuid, final String conversationUuid) {
        final ArrayList<String> result = new ArrayList<>();
        if (accountUuid == null || conversationUuid == null) {
            return result;
        }
        final String sql =
                "SELECT "
                        + Message.TABLENAME
                        + "."
                        + Message.UUID
                        + " FROM "
                        + Message.TABLENAME
                        + " JOIN "
                        + Conversation.TABLENAME
                        + " ON "
                        + Message.TABLENAME
                        + "."
                        + Message.CONVERSATION
                        + "="
                        + Conversation.TABLENAME
                        + "."
                        + Conversation.UUID
                        + " WHERE "
                        + Message.TABLENAME
                        + "."
                        + Message.CONVERSATION
                        + "=? AND "
                        + Conversation.TABLENAME
                        + "."
                        + Conversation.ACCOUNT
                        + "=?";
        try (final Cursor cursor =
                getReadableDatabase().rawQuery(sql, new String[] {conversationUuid, accountUuid})) {
            while (cursor.moveToNext()) {
                result.add(cursor.getString(0));
            }
        }
        return result;
    }

    /**
     * Narrow classification boundary for the U4 opt-in protected outgoing text producer.
     * This is not a reader authorization capability.
     */
    boolean isOutgoingTextMessageForAccount(String accountUuid, String messageUuid);

    /** Account-scoped classification for incoming or outgoing text/private messages. */
    boolean isTextMessageForAccount(String accountUuid, String messageUuid);

    /** Durable fail-closed classification for an explicitly selected protected outgoing text. */
    SecureMessagePayloadMode getSecureMessagePayloadMode(String accountUuid, String messageUuid);
    boolean claimSecureMessagePayloadMode(
            String accountUuid, String messageUuid, SecureMessagePayloadMode mode);
    boolean updateSecureMessagePayloadMode(
            String accountUuid, String messageUuid, SecureMessagePayloadMode mode);

    SecureMessagePayloadReference findSecureMessagePayloadReference(
            String accountUuid, String messageUuid);

    /**
     * Bounded read-plan lookup for protected text.
     *
     * Implementations return only exact account-owned text/private messages whose durable mode is
     * PROTECTED and whose current account/message relation exists. The default preserves
     * compatibility for non-production backends; production overrides it with one joined query.
     */
    default List<SecureMessagePayloadReference> getValidatedProtectedTextPayloadReferences(
            final String accountUuid, final Collection<String> messageUuids) {
        final ArrayList<SecureMessagePayloadReference> references = new ArrayList<>();
        if (accountUuid == null || messageUuids == null || messageUuids.isEmpty()) {
            return references;
        }
        for (final String messageUuid : new java.util.LinkedHashSet<>(messageUuids)) {
            if (messageUuid == null
                    || !isTextMessageForAccount(accountUuid, messageUuid)
                    || getSecureMessagePayloadMode(accountUuid, messageUuid)
                            != SecureMessagePayloadMode.PROTECTED) {
                continue;
            }
            final SecureMessagePayloadReference reference =
                    findSecureMessagePayloadReference(accountUuid, messageUuid);
            if (reference != null) {
                references.add(reference);
            }
        }
        return references;
    }
    boolean linkSecureMessagePayloadReference(SecureMessagePayloadReference reference);
    boolean replaceSecureMessagePayloadReference(
            SecureMessagePayloadReference expected,
            SecureMessagePayloadReference replacement);
    boolean deleteSecureMessagePayloadReference(String accountUuid, String messageUuid);
    List<SecureMessagePayloadReference> getSecureMessagePayloadReferencesForConversation(
            String accountUuid, String conversationUuid);

    /** Durable non-plaintext evidence for coordinator publication/recovery. */
    boolean createSecureMessagePayloadPublication(
            SecureMessagePayloadPublicationRecord record);
    /** Exact owned row on the historical writer path. A missing or reserved row fails closed. */
    default boolean allowsHistoricEdit(String account, String conversation, String message) { return false; }
    default boolean isManagedEditTarget(String account, String conversation, String message) { return false; }
    default boolean updateManagedOriginalDelivery(String account, String conversation, String message,
            int status, String serverId, String roomId) { return false; }
    default boolean supportsLocalRevisions() { return false; }
    default boolean prepareLocalRevision(SecureMessagePayloadPublicationRecord record, String conversation,
                                         String room, String author, Message fresh) { return false; }
    default List<SecureMessagePayloadReference> getPendingLocalEdits(
            String account, String conversation, String afterMessage) { return java.util.List.of(); }
    default String pendingLocalEditWireId(SecureMessagePayloadReference ref, String conversation,
                                         String room, String author) { return null; }
    default String currentLocalWireId(SecureMessagePayloadReference ref, String conversation,
                                      String room, String author) { return null; }
    default LocalRevisionReplay.Result inspectLocalEcho(
            String account, String conversation, String room, String author, String target,
            String wire, String archive, SecureMessagePayloadReference verified,
            boolean fromMam, java.util.function.BooleanSupplier admission) {
        return LocalRevisionReplay.INELIGIBLE.result();
    }

    default boolean hasUnresolvedMucPeer(Conversation room, Message row, String remoteId, String alternateId, String occupantId) {
        return false;
    }

    /** Exact receipt for an own reflection acknowledged without a room stanza-id. */
    default Message getOwnMucReflectionBySmSlot(Conversation room, String smSlot) { return null; }

    default boolean acknowledgeOwnMucReflection(Conversation room, Message sent, Jid sender, String roomId,
            String occupantId, String smSlot, java.util.function.BooleanSupplier admission) {
        return false;
    }

    default boolean hasConflictingMucRoomObservation(Conversation room, String first, String second) {
        return false;
    }

    default boolean hasActiveMucRoomObservation(Conversation room, String roomId) {
        return hasConflictingMucRoomObservation(room, roomId, null);
    }

    default boolean hasUnresolvedMucIdentity(Conversation room, String uuid) { return false; }

    record DeferredMamArchive(Message message, String peerUuid, boolean unresolved) {}
    record MamIdentityTarget(String uid, long timestamp) {}
    default List<MamIdentityTarget> getMamIdentityTargets(Conversation room, long floor, String afterUid, int limit) {
        return List.of();
    }
    default boolean canDeferMamArchiveForPeer(Conversation room, Message peer) { return false; }
    default DeferredMamArchive findDeferredMamArchive(Conversation room, String archiveUid) { return null; }
    default int countUnavailableDeferredMamArchive(Conversation room) { return 0; }
    default Conversation.DeferredMamStats unavailableDeferredMamArchive(Conversation room) {
        // Implementations without a timestamp must keep their unavailable rows visible to the status path.
        return new Conversation.DeferredMamStats(countUnavailableDeferredMamArchive(room), Long.MAX_VALUE);
    }
    default boolean resolveDeferredMamArchive(Conversation room, String uid, DeferredMamArchive deferred,
            Message peer, String verifiedRoomId, String clientId, String occupantId, boolean same,
            java.util.function.BooleanSupplier admission) { return false; }

    /** The wire SID has already been checked against the room issuer and its advertised support. */
    default Message findVerifiedLiveMucOwner(Conversation room, Message incoming) {
        final String roomId = incoming.getRoomStanzaId();
        if (roomId == null || hasActiveMucRoomObservation(room, roomId)) return null;
        return liveMucOwner(room, incoming, getHistoricalMamIdentityCandidates(room, roomId, roomId));
    }

    /**
     * The owner of a live delivery's room SID: a row that already carries that SID or, for rows stored
     * before {@code roomStanzaId} existed, a lone corroborated legacy alias. A legacy alias only absorbs
     * the delivery once its text is durably PROTECTED, because the parser then treats it like any other
     * owner; an unmigrated row keeps today's behavior and the delivery is stored, never dropped.
     */
    default Message liveMucOwner(Conversation room, Message incoming, List<Message> candidates) {
        final Message owner = eu.siacs.conversations.xmpp.MamArchiveIdentity.liveOwner(room, incoming, candidates);
        if (owner != null) return owner;
        final Message legacy = eu.siacs.conversations.xmpp.MamArchiveIdentity.liveLegacyAlias(room, incoming, candidates);
        return legacy != null && getSecureMessagePayloadMode(room.getAccount().getUuid(), legacy.getUuid())
                == eu.siacs.conversations.storage.secure.SecureMessagePayloadMode.PROTECTED ? legacy : null;
    }

    default IncomingMucEditResult acceptIncomingMucEdit(Message target, String clientId, String occupantId,
            SecureMessagePayloadReference expected, SecureMessagePayloadReference replacement,
            java.util.function.BooleanSupplier admission) { return IncomingMucEditResult.RETRYABLE_FAILURE; }

    default IncomingMucEditResult verifyIncomingMucEdit(Message target, String clientId, String occupantId,
            SecureMessagePayloadReference expected, boolean confirmMetadata,
            java.util.function.BooleanSupplier admission) { return IncomingMucEditResult.RETRYABLE_FAILURE; }

    default boolean prepareFirstArchivedEdit(SecureMessagePayloadPublicationRecord record, FirstArchivedEdit edit) {
        return false;
    }
    default boolean acceptCommittedEdit(String publicationId, SecureMessagePayloadReference verified,
                                        java.util.function.BooleanSupplier admission) {
        return false;
    }
    default void cancelUnlinkedEditPublication(String account, String message) {}
    default boolean acceptCommittedEdit(String publicationId, SecureMessagePayloadReference verified) {
        return false;
    }
    List<SecureMessagePayloadPublicationRecord> getSecureMessagePayloadPublications();
    default List<SecureMessagePayloadPublicationRecord> getSecureMessagePayloadPublications(
            String account, String message) {
        return getSecureMessagePayloadPublications().stream()
                .filter(row -> account.equals(row.getAccountUuid()) && message.equals(row.getMessageUuid()))
                .collect(java.util.stream.Collectors.toList());
    }
    boolean updateSecureMessagePayloadPublication(
            String publicationId,
            eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationPhase phase);
    default boolean canRetirePublicationObject(SecureMessagePayloadPublicationRecord publication,
                                               String contentId) { return false; }
    default boolean discardFailedEditPublication(SecureMessagePayloadPublicationRecord publication) {
        return false;
    }
    boolean deleteSecureMessagePayloadPublication(String publicationId);

    /** Durable non-plaintext evidence for protected message payload retirement/recovery. */
    boolean createSecureMessagePayloadRetirement(
            SecureMessagePayloadRetirementRecord record);
    List<SecureMessagePayloadRetirementRecord> getSecureMessagePayloadRetirements();
    boolean updateSecureMessagePayloadRetirement(
            String retirementId,
            eu.siacs.conversations.storage.secure.SecureMessagePayloadRetirementPhase phase);
    boolean deleteSecureMessagePayloadRetirement(String retirementId);
    void readRoster(Roster roster);
    void writeRoster(final Roster roster);
    void deleteMessageInConversation(Conversation conversation, Message message);
    void deleteMessagesInConversation(Conversation conversation);
    LocalAccountDataSnapshot snapshotLocalAccountData(String accountUuid);

    /**
     * Approximate logical SCS payload size for one account.
     *
     * Production overrides this with a single aggregate query. The default keeps test/stub
     * implementations source-compatible and counts only COMMITTED records with known size.
     */
    default long getCommittedSecureContentSizeBytes(final String accountUuid) {
        long total = 0L;
        for (final eu.siacs.conversations.storage.secure.SecureContentMetadataRecord record
                : findByAccount(accountUuid)) {
            final eu.siacs.conversations.storage.secure.SecureContentMetadata metadata =
                    record.getMetadata();
            if (metadata.getState()
                            != eu.siacs.conversations.storage.secure.SecureContentState.COMMITTED
                    || metadata.getSizeBytes() == null) {
                continue;
            }
            final long size = metadata.getSizeBytes();
            total = Long.MAX_VALUE - total < size ? Long.MAX_VALUE : total + size;
        }
        return total;
    }

    void deleteLocalAccountMessageData(LocalAccountDataSnapshot snapshot);
    void expireOldMessages(long timestamp, Map<String, Long> mucCutoffs);
    MamReference getLastMessageReceived(Account account);
    long getLastTimeFingerprintUsed(Account account, String fingerprint);
    MamReference getLastClearDate(Account account);
    SessionRecord loadSession(Account account, SignalProtocolAddress contact);
    List<Integer> getSubDeviceSessions(Account account, SignalProtocolAddress contact);
    List<String> getKnownSignalAddresses(Account account);
    boolean containsSession(Account account, SignalProtocolAddress contact);
    void storeSession(
            Account account, SignalProtocolAddress contact, SessionRecord session);
    void deleteSession(Account account, SignalProtocolAddress contact);
    void deleteAllSessions(Account account, SignalProtocolAddress contact);
    PreKeyRecord loadPreKey(Account account, int preKeyId);
    boolean containsPreKey(Account account, int preKeyId);
    void storePreKey(Account account, PreKeyRecord record);
    int deletePreKey(Account account, int preKeyId);
    SignedPreKeyRecord loadSignedPreKey(Account account, int signedPreKeyId);
    List<SignedPreKeyRecord> loadSignedPreKeys(Account account);
    int getSignedPreKeysCount(Account account);
    boolean containsSignedPreKey(Account account, int signedPreKeyId);
    void storeSignedPreKey(Account account, SignedPreKeyRecord record);
    void deleteSignedPreKey(Account account, int signedPreKeyId);
    IdentityKeyPair loadOwnIdentityKeyPair(Account account);
    Set<IdentityKey> loadIdentityKeys(Account account, String name);
    Set<IdentityKey> loadIdentityKeys(
            Account account, String name, FingerprintStatus status);
    long numTrustedKeys(Account account, String name);
    void storePreVerification(
            Account account, String name, String fingerprint, FingerprintStatus status);
    FingerprintStatus getFingerprintStatus(Account account, String fingerprint);
    /** Commit a trust write and its strict-contact normalization atomically. */
    boolean setIdentityKeyTrust(
            Account account, String fingerprint, FingerprintStatus fingerprintStatus);
    /** Atomically demote only currently TRUSTED remote identities with a persisted verified peer. */
    default boolean wouldNormalizeUiFingerprint(Account account, String name, String fingerprint) {
        return false;
    }

    int normalizeVerifiedContactTrust(Account account, String name);
    boolean setIdentityKeyCertificate(
            Account account, String fingerprint, X509Certificate x509Certificate);
    X509Certificate getIdentityKeyCertifcate(Account account, String fingerprint);
    /** Commit the identity and its strict-contact normalization atomically. */
    void storeIdentityKey(
            Account account, String name, IdentityKey identityKey, FingerprintStatus status);
    void storeOwnIdentityKeyPair(Account account, IdentityKeyPair identityKeyPair);
    boolean retireProtectedAccountScopedSecrets(Account account);
    void resetOwnAxolotlStateForRestore(Account account);
    void wipeAxolotlDb(Account account);
    List<ShortcutService.FrequentContact> getFrequentContacts(final int days);
    Map<Integer, Integer> getMessagesCountGroupByDay(String conversationUuid, int year, int month);
}
