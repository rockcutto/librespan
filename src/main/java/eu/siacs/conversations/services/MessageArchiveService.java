package eu.siacs.conversations.services;

import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage;
import static eu.siacs.conversations.utils.Random.SECURE_RANDOM;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.MamArchiveSegment;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversation.MucDeferredHistory;
import eu.siacs.conversations.entities.Conversation.MucGapContentRecovery;
import eu.siacs.conversations.entities.Conversation.MucRecoveryProgress;
import eu.siacs.conversations.entities.Conversation.MucRecoveryState;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.entities.ReceiptRequest;
import eu.siacs.conversations.generator.AbstractGenerator;
import eu.siacs.conversations.persistance.DatabaseBackend.MamIdentityTarget;
import eu.siacs.conversations.persistance.MamCorrectionObligation;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.services.XmppConnectionService.HistoryActionResult;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MucCorrectionAuthor;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import eu.siacs.conversations.xmpp.OnAdvancedStreamFeaturesLoaded;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.stanza.Iq;
import im.conversations.android.xmpp.model.stanza.Message;

public class MessageArchiveService implements OnAdvancedStreamFeaturesLoaded {

    private static final int MAX_BOUNDED_MUC_PAGES = 3;
    private static final int MAX_CURSOR_ONLY_RECOVERY_PAGES = 3;
    private static final int MAX_IDENTITY_PAGE_SIZE = 8;
    private static final int MAX_IDENTITY_PAGES_PER_REPAIR = 3;
    private final XmppConnectionService mXmppConnectionService;

    private final HashSet<Query> queries = new HashSet<>();
    private final ArrayList<Query> pendingQueries = new ArrayList<>();
    private final WeakHashMap<Conversation, String> lastIdentityTarget = new WeakHashMap<>();
    private final WeakHashMap<Conversation, IdentityScan> identityScans = new WeakHashMap<>();
    private final WeakHashMap<XmppConnection, Map<Jid, ArchiveClock>> archiveClocks = new WeakHashMap<>();
    // Local age checks can extrapolate a verified sample with elapsed time even
    // after the transport cache expires. Failed refreshes keep that sample.
    private final WeakHashMap<Account, Map<Jid, ArchiveClock>> verifiedArchiveClocks = new WeakHashMap<>();
    private static final long ARCHIVE_CLOCK_TTL_MS = 60_000;
    private static final long ARCHIVE_CLOCK_TIMEOUT_SECONDS = 3;
    static final String ENTITY_TIME = "urn:xmpp:time";

    private record ArchiveClock(long utc, long elapsed, long generation, String source) {
        long now(long monotonicNow) { return utc == 0 ? 0 : utc + monotonicNow - elapsed; }
    }

    private ArchiveClock cachedArchiveClock(Conversation room) {
        return cachedArchiveClock(room, room.getJid().getDomain());
    }

    private ArchiveClock cachedArchiveClock(Conversation room, Jid service) {
        final var connection = room.getAccount().getXmppConnection();
        if (connection == null) return null;
        synchronized (archiveClocks) {
            final var services = archiveClocks.get(connection);
            final var sample = services == null ? null : services.get(service);
            if (sample == null || connection.getConnectionAttemptGeneration() != sample.generation()
                    || SystemClock.elapsedRealtime() - sample.elapsed() > ARCHIVE_CLOCK_TTL_MS) return null;
            return sample;
        }
    }

    // Retention uses UTC, not an assertion about the ordering of a remote archive.
    // Keep samples keyed by their actual responder; never cache home UTC as room UTC.
    private ArchiveClock cachedPolicyClock(Conversation room) {
        final var clock = cachedArchiveClock(room);
        if (clock != null && clock.utc() != 0) return clock;
        return mXmppConnectionService.getAutomaticMessageDeletionSeconds() > 0
                ? cachedArchiveClock(room, room.getAccount().getDomain()) : clock;
    }

    private boolean hasTrustedPolicyClock(Conversation room) {
        final var clock = cachedPolicyClock(room);
        return clock != null && clock.utc() != 0;
    }

    private record MucRetention(long seconds, long floor) {
        static MucRetention from(long seconds, long archiveNow) {
            return new MucRetention(seconds, seconds == 0 ? 0 : archiveNow == 0 ? -1
                    : Math.max(0, archiveNow - TimeUnit.SECONDS.toMillis(seconds)));
        }

        boolean known() { return floor >= 0; }
    }

    private long verifiedPolicyNow(Conversation room) {
        final var clock = cachedPolicyClock(room);
        return clock == null ? 0 : clock.now(SystemClock.elapsedRealtime());
    }

    public long verifiedMucRetentionFloor(Conversation room) {
        return MucRetention.from(mXmppConnectionService.getAutomaticMessageDeletionSeconds(),
                verifiedPolicyNow(room)).floor();
    }

    long mucExpiryFloor(Conversation room, long legacyCutoff) {
        final var clock = lastVerifiedPolicyClock(room);
        final long serverCutoff = MucRetention.from(mXmppConnectionService.getAutomaticMessageDeletionSeconds(),
                clock == null ? 0 : clock.now(SystemClock.elapsedRealtime())).floor();
        // Existing live rows can have device timestamps with no durable provenance.
        // Never delete those more aggressively than the previous local sweep.
        return Math.min(serverCutoff, legacyCutoff);
    }

    private ArchiveClock lastVerifiedPolicyClock(Conversation room) {
        final var current = cachedPolicyClock(room);
        if (current != null && current.utc() != 0) return current;
        final boolean retention = mXmppConnectionService.getAutomaticMessageDeletionSeconds() > 0;
        synchronized (archiveClocks) {
            final var services = verifiedArchiveClocks.get(room.getAccount());
            if (services == null) return null;
            final var archive = services.get(room.getJid().getDomain());
            return archive != null || !retention ? archive
                    : services.get(room.getAccount().getDomain());
        }
    }

    long currentUnresolvedFloor(Conversation room) {
        final long now = lastVerifiedPolicyNow(room);
        final long retention = MucRetention.from(mXmppConnectionService.getAutomaticMessageDeletionSeconds(), now).floor();
        // Keep unresolved rows eligible for the indicator until a time policy can be evaluated.
        return Math.max(Math.max(room.getLastClearHistory().getTimestamp(), retention),
                now == 0 ? 0 : mucAutomaticCutoff(now));
    }

    private long lastVerifiedPolicyNow(Conversation room) {
        final var clock = lastVerifiedPolicyClock(room);
        return clock == null ? 0 : clock.now(SystemClock.elapsedRealtime());
    }

    boolean hasOlderMucArchive(Conversation room) {
        if (room.hasUnresolvedMucClear() || room.getLastClearHistory().getTimestamp() != 0) return false;
        final var state = room.getMucManualPageState();
        if (state.encoded() == null) return room.hasMessagesLeftOnServer();
        final long seconds = mXmppConnectionService.getAutomaticMessageDeletionSeconds();
        final var retention = MucRetention.from(seconds, lastVerifiedPolicyNow(room));
        final var saved = room.readMucManualPage(state, Version.get(room.getAccount(), room).namespace, seconds);
        // A changed scope must be allowed to start manual paging again.
        return saved == null || !saved.exhausted() || !retention.known()
                || !fitsManualScope(saved, retention.floor());
    }

    private static boolean fitsManualScope(Conversation.MucManualPage saved, long floor) {
        return saved.start() <= floor && (saved.end() == 0 || floor <= saved.end());
    }

    void requestMucClearBoundary(Conversation room, Consumer<Long> callback) {
        // The server must have sampled this boundary after the clear action. A
        // cached estimate could fall just before it due to transport latency.
        resolveArchiveClock(room, true, clock -> callback.accept(clock.utc() == 0 ? 0 : clock.utc() + 1));
    }

    private void resolvePolicyClock(Conversation room, Consumer<ArchiveClock> callback) {
        final var account = room.getAccount();
        final var connection = account.getXmppConnection();
        final long generation = connection == null ? -1 : connection.getConnectionAttemptGeneration();
        final var archive = room.getJid().getDomain();
        final var home = account.getDomain();
        resolveArchiveClock(room, false, archive, clock -> {
            if (clock.utc() != 0 || mXmppConnectionService.getAutomaticMessageDeletionSeconds() <= 0
                    || home.equals(archive) || connection == null || room.hasUnresolvedMucClear()
                    || room.getAccount() != account || account.getXmppConnection() != connection
                    || connection.getConnectionAttemptGeneration() != generation
                    || clock.generation() != generation) {
                callback.accept(clock);
                return;
            }
            // Some MUC components implement MAM but not Entity Time. The authenticated
            // account server can supply policy UTC, without supplying archive coverage.
            // Neither this fallback nor its cache can satisfy requestMucClearBoundary.
            resolveArchiveClock(room, false, home, homeClock -> {
                if (room.getAccount() != account || account.getXmppConnection() != connection
                        || connection.getConnectionAttemptGeneration() != generation
                        || homeClock.generation() != generation) {
                    callback.accept(new ArchiveClock(0, 0, generation, "OWNER_CHANGED"));
                    return;
                }
                callback.accept(new ArchiveClock(homeClock.utc(), homeClock.elapsed(), generation,
                        homeClock.utc() == 0 ? "ACCOUNT_TIME_" + homeClock.source() : "ACCOUNT_TIME"));
            });
        });
    }

    private void resolveArchiveClock(Conversation room, boolean fresh, Consumer<ArchiveClock> callback) {
        resolveArchiveClock(room, fresh, room.getJid().getDomain(), callback);
    }

    private void resolveArchiveClock(Conversation room, boolean fresh, Jid service,
            Consumer<ArchiveClock> callback) {
        final var cached = fresh ? null : cachedArchiveClock(room, service);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        final var account = room.getAccount();
        final var connection = account.getXmppConnection();
        if (connection == null) {
            callback.accept(new ArchiveClock(0, 0, 0, "NO_TRANSPORT"));
            return;
        }
        final long generation = connection.getConnectionAttemptGeneration();
        final var request = new Iq(Iq.Type.GET);
        request.setTo(service);
        request.addChild("time", ENTITY_TIME);
        final var sent = SystemClock.elapsedRealtime();
        mXmppConnectionService.sendMamArchiveTimeIq(account, request, response -> {
            final var received = SystemClock.elapsedRealtime();
            final boolean owned = account.getXmppConnection() == connection
                    && connection.getConnectionAttemptGeneration() == generation;
            final var sender = response.getFrom();
            final var time = response.findChild("time", ENTITY_TIME);
            final var utc = time == null ? null : time.findChildContent("utc");
            long epoch = 0;
            String source = "UNAVAILABLE";
            if (!owned) source = "OWNER_CHANGED";
            else if (response.getType() == Iq.Type.TIMEOUT
                    || received - sent > ARCHIVE_CLOCK_TIMEOUT_SECONDS * 1000) source = "TIMEOUT";
            else if (response.getType() == Iq.Type.RESULT) {
                if (!service.equals(sender) && !(sender == null && service.equals(account.getDomain()))) {
                    source = "WRONG_SENDER";
                } else {
                    try {
                        if (utc != null && utc.endsWith("Z")) epoch = Instant.parse(utc).toEpochMilli();
                    } catch (DateTimeParseException | ArithmeticException invalid) {
                        // An invalid timestamp supplies no archive boundary.
                    }
                    if (epoch <= Config.MAM_MAX_CATCHUP) epoch = 0;
                    source = epoch == 0 ? "INVALID_UTC" : "ENTITY_TIME";
                }
            }
            final var sample = new ArchiveClock(epoch, received, generation, source);
            if (owned) {
                synchronized (archiveClocks) {
                    archiveClocks.computeIfAbsent(connection, ignored -> new HashMap<>()).put(service, sample);
                    if (sample.utc() != 0) {
                        verifiedArchiveClocks.computeIfAbsent(account, ignored -> new HashMap<>()).put(service, sample);
                    }
                }
            }
            callback.accept(sample);
        }, ARCHIVE_CLOCK_TIMEOUT_SECONDS);
    }

    public enum Version {
        MAM_0("urn:xmpp:mam:0", true),
        MAM_1("urn:xmpp:mam:1", false),
        MAM_2("urn:xmpp:mam:2", false);

        public final boolean legacy;
        public final String namespace;

        Version(String namespace, boolean legacy) {
            this.namespace = namespace;
            this.legacy = legacy;
        }

        public static Version get(Account account) {
            return get(account, null);
        }

        public static Version get(Account account, Conversation conversation) {
            if (conversation == null || conversation.getMode() == Conversation.MODE_SINGLE) {
                return get(account.getXmppConnection().getFeatures().getAccountFeatures());
            } else {
                return get(conversation.getMucOptions().getFeatures());
            }
        }

        private static Version get(List<String> features) {
            final Version[] values = values();
            for (int i = values.length - 1; i >= 0; --i) {
                for (String feature : features) {
                    if (values[i].namespace.equals(feature)) {
                        return values[i];
                    }
                }
            }
            return MAM_0;
        }

        public static boolean has(List<String> features) {
            for (String feature : features) {
                for (Version version : values()) {
                    if (version.namespace.equals(feature)) {
                        return true;
                    }
                }
            }
            return false;
        }

        public static Element findResult(Message packet) {
            for (Version version : values()) {
                Element result = packet.findChild("result", version.namespace);
                if (result != null) {
                    return result;
                }
            }
            return null;
        }

    }

    MessageArchiveService(final XmppConnectionService service) {
        this.mXmppConnectionService = service;
    }

    void stopForServiceShutdown() {
        final List<Query> active;
        synchronized (queries) {
            active = new ArrayList<>(queries);
        }
        for (Query query : active) finishTerminalQuery(query, false);
    }

    void cancelQueriesForReconnect(final Account account) {
        final List<Query> interrupted = new ArrayList<>();
        synchronized (this.queries) {
            for (Query query : this.queries) if (query.getAccount() == account) interrupted.add(query);
        }
        synchronized (this.pendingQueries) {
            this.pendingQueries.removeIf(query -> query.getAccount() == account);
        }
        for (Query query : interrupted) {
            query.diagnosticReason = query.disconnectReason();
            finishTerminalQuery(query, false);
        }
    }

    void cancelObsoleteMucRecoveries(final Account account) {
        final List<Query> candidates;
        synchronized (queries) {
            candidates = queries.stream().filter(query -> query.account == account
                            && (query.recovery != null || query.boundedResults != null))
                    .collect(java.util.stream.Collectors.toList());
        }
        for (Query page : candidates) {
            if (page.recovery != null ? !page.recovery.ownsTransport(account) : !page.ownsBoundedWindow()) {
                page.diagnosticReason = page.disconnectReason();
                finishTerminalQuery(page, false);
            }
        }
    }

    private void catchup(final Account account) {
        if (mXmppConnectionService.isShuttingDown()) return;
        cancelQueriesForReconnect(account);
        final MamReference durableReceived = mXmppConnectionService.databaseBackend.getLastMessageReceived(account);
        MamReference mamReference = MamReference.max(
                durableReceived,
                mXmppConnectionService.databaseBackend.getLastClearDate(account)
        );
        mamReference = MamReference.max(mamReference, mXmppConnectionService.getAutomaticMessageDeletionDate());
        long endCatchup = account.getXmppConnection().getLastSessionEstablished();
        final boolean longHistoryRecovery = endCatchup - mamReference.getTimestamp() >= Config.MAM_MAX_CATCHUP;
        final Query query;
        if (mamReference.getTimestamp() == 0) {
            return;
        } else if (longHistoryRecovery) {
            long startCatchup = endCatchup - Config.MAM_MAX_CATCHUP;
            List<Conversation> conversations = mXmppConnectionService.getConversations();
            for (Conversation conversation : conversations) {
                if (conversation.getMode() == Conversation.MODE_SINGLE && conversation.getAccount() == account && startCatchup > conversation.getLastMessageTransmitted().getTimestamp()) {
                    this.query(conversation, startCatchup, true);
                }
            }
            query = new Query(account, new MamReference(startCatchup), 0);
        } else {
            query = new Query(account, mamReference, 0);
        }
        // Only the automatic account reconnect owner can admit unseen forward results. MUC
        // bootstrap/manual/missing-range queries never opt into this notification contract.
        final boolean exactDurableCursor = durableReceived != null && mamReference.getReference() != null
                && !mamReference.getReference().isEmpty()
                && mamReference.getReference().equals(durableReceived.getReference())
                && query.getReference() != null
                && query.getReference().equals(mamReference.getReference());
        query.notificationDelivery = longHistoryRecovery ? MamNotificationDelivery.NONE
                : exactDurableCursor ? MamNotificationDelivery.FORWARD_UNSEEN
                : MamNotificationDelivery.SILENT_UNSEEN;
        query.notificationGeneration = mXmppConnectionService.getNotificationService().notificationGeneration();
        synchronized (this.queries) {
            if (mXmppConnectionService.isShuttingDown()) return;
            this.queries.add(query);
        }
        this.execute(query);
    }

    void catchupMUC(final Conversation conversation) {
        final MamReference start = conversation.getLastMessageTransmitted();
        catchupMUC(conversation,
                start.getTimestamp() < 0 && conversation.countMessages() == 0 ? new MamReference(0) : start);
    }

    void catchupMUC(final Conversation conversation, final MamReference start) {
        query(conversation, start, 0, true);
    }

    void catchupMUC(final Conversation conversation, final MamReference start,
            java.util.function.Consumer<Boolean> completed) {
        query(conversation, start, 0, true, completed);
    }

    // Only the join owner may opt into a bounded initial page; a zero cursor alone never does.
    void catchupMUC(final Conversation conversation, final MamReference start,
            final MucHistoryPurpose purpose,
            final java.util.function.BiConsumer<Boolean, Boolean> completed) {
        if (query(conversation, start, 0, true, purpose, completed) == null && completed != null) {
            completed.accept(false, false);
        }
    }

    static long mucAutomaticCutoff(long now) {
        return Math.max(0, now - Config.MAM_MAX_CATCHUP);
    }

    private static final long RECOVERY_IDLE_MS =
            java.util.concurrent.TimeUnit.SECONDS.toMillis(Config.CONNECT_DISCO_TIMEOUT);
    private static final long RECOVERY_NETWORK_MAX_MS = 90_000;
    private static final long RECOVERY_LOCAL_STALL_MS = 120_000;
    private static final int RECOVERY_RETRY_LIMIT = 2;
    private static final long GAP_CONTENT_MAX_AGE_MS = TimeUnit.DAYS.toMillis(7);
    private static final int GAP_CURSOR_LOOKUP_MAX_PAGES = 3;
    private static final int OLDER_ANCHOR_LOOKUP_MAX_PAGES = 8;
    // Older-anchor reverse lookup must not scan an unbounded archive: bound the total stanzas
    // received across a pass, independently of the page budget, then fall back to bounded recovery.
    private static final int OLDER_ANCHOR_LOOKUP_MAX_MESSAGES = 400;
    private static final int CORRECTION_LOOKUP_MAX_PAGES_PER_DIRECTION = 8;
    private static final int CORRECTION_LOOKUP_MAX_REQUESTS_PER_MANUAL_PASS =
            2 * CORRECTION_LOOKUP_MAX_PAGES_PER_DIRECTION;

    /** One manual action shares the budget across reconnect and older-history ranges. */
    static final class CorrectionLookupBudget {
        private int requests;

        synchronized boolean tryAcquire() {
            if (requests >= CORRECTION_LOOKUP_MAX_REQUESTS_PER_MANUAL_PASS) return false;
            requests++;
            return true;
        }
    }

    interface RecoveryWriter {
        boolean write(MucRecoveryState expected, long floor, long correctionPolicyFloor, String namespace,
                MucRecoveryProgress progress, MucDeferredHistory skipped, MamArchiveSegment segment, String rejected, MamDiagnostics.RecoveryTrace trace,
                BooleanSupplier admission);
    }

    private static final class Recovery {
        MucRecoveryState marker;
        MucRecoveryProgress progress;
        long floor;
        final long deviceCutoff;
        final XmppConnection connection;
        final long connectionGeneration;
        final RecoveryWriter writer;
        final java.util.function.Consumer<XmppConnectionService.HistoryActionResult> completed;
        final HashSet<String> cursors = new HashSet<>();
        final String initialCursor;
        String expectedAfter;
        final String anchorCursor;
        final long privacyGeneration = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        final long retentionSeconds;
        final long retentionFloor;
        final long startedAt = SystemClock.elapsedRealtime();
        final MamDiagnostics.RecoveryTrace trace;
        final boolean reconnectGap;
        final boolean untrustedWindow;
        final long archiveNow;
        boolean clockClipped;
        boolean verifyingUnscopedAnchor;
        boolean scanningFromFloor;
        boolean gapContentRecovery;
        // The floor comes from the anchor row because no cursor is proven and no clock is trusted.
        boolean derivedFloor;
        // The marker carried a range-floor scan that had no time bound.
        boolean healedLegacy;
        Set<String> pendingPreview = Set.of();
        MucDeferredHistory skipped;
        boolean resetCursor;
        int cursorRestarts;
        // Cursor-only pages saved by this pass, independent of the cumulative progress counter.
        // Resets on every automatic resume so a long range yields fairly instead of halting.
        int cursorOnlyPages;
        int retries;
        final java.util.concurrent.atomic.AtomicLong ioAttempts = new java.util.concurrent.atomic.AtomicLong();
        int gapLookupPages;
        int gapLookupMessages;
        long gapLookupFloor;
        String gapLookupRoomId;
        Jid gapLookupSender;
        final HashSet<String> gapLookupCursors = new HashSet<>();
        final java.util.Set<String> rejectedCursors;
        boolean explicitRepair;
        final Map<String, MamCorrectionObligation> pendingCorrections = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<String, CorrectionReplayIdentity> settledCorrections = new java.util.concurrent.ConcurrentHashMap<>();
        final Set<MamCorrectionObligation> searchedCorrections = new HashSet<>();
        final CorrectionLookupBudget correctionLookupBudget;

        Recovery(Conversation room, MucRecoveryState marker, long floor, long deviceCutoff, String anchorCursor, MucRecoveryProgress saved,
                 boolean clockClipped, long archiveNow, long retentionSeconds, long retentionFloor,
                 MucDeferredHistory skipped, java.util.Set<String> rejectedCursors,
                 XmppConnection connection, RecoveryWriter writer, CorrectionLookupBudget correctionLookupBudget,
                 java.util.function.Consumer<XmppConnectionService.HistoryActionResult> completed) {
            this.marker = marker;
            this.correctionLookupBudget = correctionLookupBudget;
            this.reconnectGap = marker.isReconnectGap();
            this.trace = MamDiagnostics.recoveryTrace(room, marker);
            this.floor = floor;
            this.deviceCutoff = deviceCutoff;
            this.clockClipped = clockClipped;
            this.archiveNow = archiveNow;
            this.untrustedWindow = archiveNow == 0;
            this.retentionSeconds = retentionSeconds;
            this.retentionFloor = retentionFloor;
            this.skipped = skipped;
            this.connection = connection;
            this.connectionGeneration = connection.getConnectionAttemptGeneration();
            this.writer = writer;
            this.completed = completed;
            this.progress = saved == null ? new MucRecoveryProgress(anchorCursor, false, 0) : saved;
            this.anchorCursor = anchorCursor;
            this.rejectedCursors = rejectedCursors;
            this.initialCursor = progress.after() != null && !progress.rejectedAfter()
                    && !rejectedCursors.contains(progress.after()) ? progress.after() : alternateCursor();
            expectedAfter = initialCursor;
            if (initialCursor != null) cursors.add(initialCursor);
        }

        String alternateCursor() {
            return anchorCursor == null || rejectedCursors.contains(anchorCursor)
                    || progress.rejectedAnchor() || Objects.equals(anchorCursor, progress.after()) ? null : anchorCursor;
        }

        boolean needsAnchorProof() {
            return !gapContentRecovery && marker.anchor().getReference() != null && marker.anchor().getTimestamp() >= floor
                    && (reconnectGap || progress.rejectedAfter() && (anchorCursor != null || gapLookupPages > 0))
                    && alternateCursor() == null;
        }

        boolean usesRangeFloorProgress() {
            return untrustedWindow || gapContentRecovery;
        }

        boolean ownsTransport(Account account) {
            return account.getXmppConnection() == connection
                    && connection.getConnectionAttemptGeneration() == connectionGeneration
                    && SecureContentCryptoSessionRuntimeV1.presentationGeneration() == privacyGeneration;
        }
    }

    void catchupMUCRecovery(final Conversation room, final MucRecoveryState marker, boolean explicitRepair,
            final CorrectionLookupBudget correctionLookupBudget, final RecoveryWriter writer,
            final java.util.function.Consumer<XmppConnectionService.HistoryActionResult> completed) {
        if (marker == null || room.getAccount().getXmppConnection() == null) {
            completed.accept(XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE);
            return;
        }
        final var account = room.getAccount();
        final var connection = account.getXmppConnection();
        final var options = room.getMucOptions();
        final long membership = options.getJoinAttempt().getMembershipGeneration();
        final long transport = connection.getConnectionAttemptGeneration();
        final long privacy = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        resolvePolicyClock(room, clock -> {
            final var current = marker.isReconnectGap() ? room.getMucReconnectGap() : room.getMucRecoveryState();
            if (mXmppConnectionService.isShuttingDown() || room.getAccount() != account
                    || account.getXmppConnection() != connection || connection.getConnectionAttemptGeneration() != transport
                    || account.getStatus() != Account.State.ONLINE || options != room.getMucOptions()
                    || options.getJoinAttempt().getMembershipGeneration() != membership
                    || SecureContentCryptoSessionRuntimeV1.presentationGeneration() != privacy
                    || current == null || !Objects.equals(current.encoded(), marker.encoded())
                    || !Objects.equals(current.clear(), marker.clear())) {
                completed.accept(HistoryActionResult.RECOVERY_INCOMPLETE);
                return;
            }
            startMucRecovery(room, marker, writer, completed, clock, explicitRepair, correctionLookupBudget);
        });
    }

    boolean canRecoverOlderRange(Conversation room, MucRecoveryState marker) {
        if (hasTrustedPolicyClock(room)) return true;
        if (mXmppConnectionService.getAutomaticMessageDeletionSeconds() > 0) return false;
        final long floor = marker.lastClear().getTimestamp();
        final String namespace = Version.get(room.getAccount(), room).namespace;
        final var rejected = marker.rejectedCursors(namespace);
        // A range-floor checkpoint written while the archive floor was zero is not evidence of a
        // bounded gap. It must not start an older recovery on its own.
        final boolean unbounded = isAnchoredMarker(marker) && floor <= 0;
        final var progress = untimedRecoveryStart(marker, floor, namespace, rejected, unbounded);
        final boolean saved = progress != null && progress.after() != null && !progress.rejectedAfter()
                && !rejected.contains(progress.after())
                && !(unbounded && isUnboundedRangeFloorCheckpoint(marker, floor, namespace)
                    && !progress.continuousFromAnchor());
        return progress != null && (!progress.pendingPreview().isEmpty() || saved);
    }

    /** A marker that names a real local boundary, as opposed to an empty-room bootstrap. */
    /**
     * A newest-page replay in an untrusted window starts at the range floor. When the retained
     * archive has no time bound that floor is the first message of the room, so the replay is
     * bounded by the anchor row and the prefix below that bound is recorded as deferred history.
     */
    private static void boundReplayFloor(Recovery recovery, String namespace) {
        if (!recovery.untrustedWindow || recovery.derivedFloor || recovery.floor > 0
                || !isAnchoredMarker(recovery.marker)) return;
        final long bound = anchoredUntrustedFloor(recovery.marker);
        if (bound <= 0) return;
        recovery.floor = bound;
        recovery.derivedFloor = true;
        recovery.clockClipped = true;
        final long start = Math.max(0, Math.max(recovery.marker.lastClear().getTimestamp(), recovery.retentionFloor));
        recovery.skipped = start < bound
                ? new MucDeferredHistory(start, bound, namespace, null, recovery.marker.clear()) : null;
    }

    private static boolean isAnchoredMarker(MucRecoveryState marker) {
        return !marker.isBootstrap() && marker.anchor().getTimestamp() > 0;
    }

    /**
     * Lower bound for an untrusted automatic window whose anchor cannot provide a cursor.
     * It is relative to the anchor row, never to the device clock, and only widens the range
     * that was actually missed. Zero means that no bound applies.
     */
    private static long anchoredUntrustedFloor(MucRecoveryState marker) {
        return isAnchoredMarker(marker)
                ? Math.max(0, marker.anchor().getTimestamp() - Config.MAM_MAX_CATCHUP) : 0;
    }

    /** True when the marker carries a cursor whose continuity from the anchor is established. */
    private static boolean hasProvenUntimedCursor(MucRecoveryState marker, long floor, String namespace,
            java.util.Set<String> rejected) {
        final var cursorOnly = scopedProgress(marker, floor, namespace, true);
        if (cursorOnly != null && cursorOnly.continuousFromAnchor() && cursorOnly.after() != null
                && !cursorOnly.rejectedAfter() && !rejected.contains(cursorOnly.after())) {
            return true;
        }
        final String rawCursor = scopedCursor(marker.anchor(), namespace);
        return marker.anchor().getTimestamp() >= floor && rawCursor != null && !rejected.contains(rawCursor);
    }

    /**
     * A persisted range-floor scan with no time bound is a scan of the whole archive. Such a
     * checkpoint can only come from a marker that has a real anchor, and it never certified
     * coverage of the recent gap.
     */
    private static boolean isUnboundedRangeFloorCheckpoint(MucRecoveryState marker, long floor, String namespace) {
        if (floor > 0 || !isAnchoredMarker(marker)) return false;
        final var cursorOnly = marker.progress(floor, namespace, true);
        return cursorOnly != null && cursorOnly.fromRangeFloor();
    }

    private static String scopedCursor(MamReference reference, String namespace) {
        final String id = reference.getReference();
        return namespace.equals(reference.getArchiveNamespace()) && id != null && !id.isBlank()
                && id.length() <= 1024 ? id : null;
    }

    private static MucRecoveryProgress scopedProgress(MucRecoveryState marker, long floor,
            String namespace, boolean untimed) {
        final var progress = marker.progress(floor, namespace, untimed);
        // A legacy preview could checkpoint the raw anchor without validating it on the wire.
        if (progress != null && progress.after() != null && progress.pages() == 0
                && progress.after().equals(marker.anchor().getReference())
                && scopedCursor(marker.anchor(), namespace) == null && !progress.continuousFromAnchor()) return null;
        return progress;
    }

    private static MucRecoveryProgress untimedRecoveryStart(MucRecoveryState marker, long floor, String namespace,
            java.util.Set<String> rejected) {
        return untimedRecoveryStart(marker, floor, namespace, rejected, false);
    }

    private static MucRecoveryProgress untimedRecoveryStart(MucRecoveryState marker, long floor, String namespace,
            java.util.Set<String> rejected, boolean unboundedAnchor) {
        return untimedRecoveryStart(marker, floor, namespace, rejected, unboundedAnchor, false);
    }

    /**
     * @param unboundedAnchor the floor is zero although the marker names a real anchor; a
     *        range-floor checkpoint would then walk the archive from its first message
     * @param derivedFloor the floor was derived from the anchor because no cursor is proven; a cursor
     *        without proven continuity has an unknown position and is never resumed
     */
    private static MucRecoveryProgress untimedRecoveryStart(MucRecoveryState marker, long floor, String namespace,
            java.util.Set<String> rejected, boolean unboundedAnchor, boolean derivedFloor) {
        final var cursorOnly = scopedProgress(marker, floor, namespace, true);
        if (cursorOnly != null && (cursorOnly.continuousFromAnchor()
                    || cursorOnly.fromRangeFloor() && !unboundedAnchor)
                && !cursorOnly.rejectedAfter() && !rejected.contains(cursorOnly.after())) {
            return cursorOnly;
        }
        final String rawCursor = scopedCursor(marker.anchor(), namespace);
        final boolean rawUsable = marker.anchor().getTimestamp() >= floor && rawCursor != null
                && !rejected.contains(rawCursor);
        if (cursorOnly != null && !cursorOnly.pendingPreview().isEmpty()) {
            // Lost cursor provenance does not release the replay obligation or allow a
            // later anchor to skip it. Recheck the retained prefix on the next pass.
            return new MucRecoveryProgress(null, cursorOnly.recent(), cursorOnly.pages(), 0, false,
                    cursorOnly.rejectedAnchor(), true, false, false, cursorOnly.pendingPreview());
        }
        if (rawUsable) {
            // Legacy checkpoints do not prove which lower boundary was used. Revalidate
            // from the original marker when possible; durable rows will deduplicate.
            return new MucRecoveryProgress(rawCursor, false, 0, 0, false, false, true, true);
        }
        if (cursorOnly != null && cursorOnly.after() != null
                && (derivedFloor || unboundedAnchor && cursorOnly.fromRangeFloor())) {
            return new MucRecoveryProgress(null, cursorOnly.recent(), 0, 0, false,
                    cursorOnly.rejectedAnchor(), true, false, false, cursorOnly.pendingPreview());
        }
        return cursorOnly == null ? scopedProgress(marker, floor, namespace, false) : cursorOnly;
    }

    private void startMucRecovery(Conversation room, MucRecoveryState marker, RecoveryWriter writer,
            Consumer<HistoryActionResult> completed, ArchiveClock clock, boolean explicitRepair,
            CorrectionLookupBudget correctionLookupBudget) {
        final long now = clock.now(SystemClock.elapsedRealtime());
        final long retentionSeconds = mXmppConnectionService.getAutomaticMessageDeletionSeconds();
        final var retention = MucRetention.from(retentionSeconds, now);
        if (!retention.known() || room.hasUnresolvedMucClear()
                || (now != 0 && marker.lastClear().getTimestamp() > now)) {
            final var trace = MamDiagnostics.recoveryTrace(room, marker.isReconnectGap());
            trace.archiveClock(clock.source(), retention.known() ? "CLEAR_BOUNDARY" : "RETENTION_WAIT");
            trace.stop(MamDiagnostics.Reason.UNTRUSTED_WINDOW, false, null);
            if (!retention.known() && clock.source().contains("TIMEOUT")) {
                // A transient clock timeout must not leave the room INCOMPLETE until a manual
                // retry. Re-resolve the policy clock once its cache entry expires.
                mXmppConnectionService.scheduleMamRecoveryTask(
                        () -> mXmppConnectionService.retryMucHistoryRecovery(room),
                        ARCHIVE_CLOCK_TTL_MS + 1_000);
            }
            completed.accept(HistoryActionResult.RECOVERY_INCOMPLETE);
            return;
        }
        final long retentionFloor = retention.floor();
        final long policyFloor = Math.max(0, Math.max(marker.lastClear().getTimestamp(), retentionFloor));
        final long anchorTime = marker.anchor().getTimestamp();
        // A cursor-based pass keeps its server ordering. Wall time determines only when to
        // defer a prefix, never whether that prefix was covered.
        final Query query = new Query(room, new MamReference(policyFloor), 0, true);
        final String namespace = query.version.namespace;
        final var gapContent = marker.gapContentRecovery(namespace, retentionSeconds);
        final var pendingPreview = marker.pendingPreview(namespace);
        if (pendingPreview == null) {
            MamDiagnostics.recoveryTrace(room, marker).stop(MamDiagnostics.Reason.PREVIEW_REPLAY_MISSING, false, null);
            completed.accept(HistoryActionResult.RECOVERY_INCOMPLETE);
            return;
        }
        final var persistedFloor = marker.progress(policyFloor, namespace, true);
        // A range-floor scan without any time bound walks the whole archive. It is not a frozen
        // replay of a bounded gap, so a returning clock must not keep it alive.
        final boolean unboundedRangeFloor = persistedFloor != null && persistedFloor.fromRangeFloor()
                && isUnboundedRangeFloorCheckpoint(marker, policyFloor, namespace);
        // Reconnect may bring back UTC. Finish the already frozen replay without
        // moving its lower bound; a changed retention policy still takes precedence.
        final boolean untrusted = now == 0 || retentionSeconds == 0 && persistedFloor != null
                && ((persistedFloor.fromRangeFloor() && !unboundedRangeFloor) || !pendingPreview.isEmpty());
        final long cutoff = untrusted ? 0 : mucAutomaticCutoff(now);
        final String rawCursor = scopedCursor(marker.anchor(), namespace);
        final boolean validCursor = rawCursor != null;
        final var rejected = marker.rejectedCursors(namespace);
        final var previous = scopedProgress(marker, Long.MAX_VALUE, namespace, false);
        final boolean timestampFallback = previous != null && previous.deferredUntil() > 0;
        final boolean futureAnchor = !untrusted && anchorTime > now;
        final boolean rejectedHistoricalAnchor = !marker.isReconnectGap() && rejected.contains(rawCursor)
                && (previous == null || previous.after() == null || rejected.contains(previous.after()));
        final boolean provenWindowAnchor = previous != null && previous.continuousFromAnchor()
                && !previous.rejectedAfter() && !rejected.contains(previous.after());
        final boolean ledgerAnchor = validCursor && room.hasProvenMamBoundary(rawCursor, namespace, retentionSeconds);
        final boolean clockClipped = !untrusted
                && (anchorTime < cutoff && !ledgerAnchor && !provenWindowAnchor || futureAnchor
                    || !validCursor && !provenWindowAnchor || timestampFallback || rejectedHistoricalAnchor)
                && cutoff > policyFloor;
        final String anchorCursor = !untrusted && validCursor && (!clockClipped || futureAnchor && !timestampFallback)
                && anchorTime >= policyFloor ? rawCursor : null;
        final long baseFloor = clockClipped ? cutoff : policyFloor;
        // An untrusted automatic window has no time bound of its own. A proven cursor still orders
        // the missed range. A replay or repair that must start from the range floor has none, and a
        // floor of zero would walk the archive from its first message. Bound that scan by the anchor
        // row, and record the part below the bound as deferred history rather than as covered.
        final boolean unboundedAnchor = untrusted && isAnchoredMarker(marker) && baseFloor <= 0;
        final boolean provenCursor = unboundedAnchor && hasProvenUntimedCursor(marker, baseFloor, namespace, rejected);
        final var unbounded = unboundedAnchor
                ? untimedRecoveryStart(marker, baseFloor, namespace, rejected, true, false) : null;
        final boolean repairUnbounded = untrusted && explicitRepair && !marker.isReconnectGap()
                && (unbounded == null || unbounded.rejectedAfter() || rejected.contains(unbounded.after())
                    || !unbounded.continuousFromAnchor() && !unbounded.fromRangeFloor());
        final long anchoredFloor = unboundedAnchor ? anchoredUntrustedFloor(marker) : 0;
        final var boundedCheckpoint = anchoredFloor > 0 ? marker.progress(anchoredFloor, namespace, true) : null;
        final boolean derivedFloor = anchoredFloor > baseFloor
                && (!pendingPreview.isEmpty() || !provenCursor && (repairUnbounded
                    || boundedCheckpoint != null && boundedCheckpoint.fromRangeFloor()));
        final var savedAtZero = unboundedAnchor ? marker.progress(baseFloor, namespace, true) : null;
        // A scan or replay saved before the bound existed: its floor is zero and so is its evidence.
        final boolean healedLegacy = savedAtZero != null && baseFloor <= 0
                && (savedAtZero.fromRangeFloor() || !savedAtZero.pendingPreview().isEmpty());
        // Rebound legacy checkpoints too. The MAM form sends start alongside RSM after.
        final long floor = gapContent != null
                ? gapContentFloor(policyFloor, anchorTime, now, gapContent.floor())
                : derivedFloor ? anchoredFloor : baseFloor;
        query.start = floor;
        final var checkpoint = gapContent != null ? marker.progress(floor, namespace, true) : derivedFloor
                ? untimedRecoveryStart(marker, floor, namespace, rejected, false, true)
                : untrusted ? untimedRecoveryStart(marker, floor, namespace, rejected, unboundedAnchor, false)
                : scopedProgress(marker, floor, namespace, false);
        // An explicit full repair can safely restart at the retained archive floor when
        // an old cursor lacks continuity. Such a cursor cannot certify the missing prefix.
        final boolean repairFromFloor = untrusted && explicitRepair && !marker.isReconnectGap()
                && (checkpoint == null || checkpoint.rejectedAfter() || rejected.contains(checkpoint.after())
                    || !checkpoint.continuousFromAnchor() && !checkpoint.fromRangeFloor());
        final var saved = repairFromFloor || gapContent != null && (checkpoint == null
                || !checkpoint.fromRangeFloor() || checkpoint.rejectedAfter() || rejected.contains(checkpoint.after()))
                ? null : checkpoint;
        final var original = scopedProgress(marker, policyFloor, namespace, false);
        final long alreadyDeferred = previous == null ? 0 : previous.deferredUntil();
        final long firstUnrequested = Math.max(policyFloor, alreadyDeferred);
        final String manualCursor = alreadyDeferred != 0 ? null
                : original != null && original.after() != null && !original.rejectedAfter()
                        && !rejected.contains(original.after()) ? original.after()
                    : validCursor && !rejected.contains(rawCursor) && !futureAnchor && anchorTime >= policyFloor
                            && (previous == null || (!previous.rejectedAnchor()
                                && (!previous.rejectedAfter() || !rawCursor.equals(previous.after()))))
                            ? rawCursor : null;
        final MucDeferredHistory skipped = gapContent == null && (clockClipped || derivedFloor) && firstUnrequested < floor
                ? new MucDeferredHistory(firstUnrequested, floor, query.version.namespace, manualCursor, marker.clear())
                : null;
        final boolean replayFromFloor = !pendingPreview.isEmpty() && saved != null && saved.after() == null;
        final var recovery = new Recovery(room, marker, floor, cutoff,
                gapContent != null || replayFromFloor ? null : anchorCursor,
                saved, gapContent != null || clockClipped || derivedFloor, untrusted ? 0 : now,
                retentionSeconds, retentionFloor, skipped, rejected,
                room.getAccount().getXmppConnection(), writer, correctionLookupBudget, completed);
        recovery.pendingPreview = pendingPreview;
        recovery.gapContentRecovery = gapContent != null;
        recovery.explicitRepair = explicitRepair;
        recovery.derivedFloor = derivedFloor;
        recovery.healedLegacy = healedLegacy;
        // Seed the pass with the cursors already durably covered, so a server that cycles back to a
        // previously checkpointed cursor is rejected as a boundary instead of auto-resuming forever.
        recovery.cursors.addAll(marker.coveredCursors(namespace));
        query.recovery = recovery;
        query.recoveryResults = new MamRecoveryPage();
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            if (derivedFloor || healedLegacy) {
                query.scopeEvent(false, "event=MAM_SCOPE_TRANSITION kind=ANCHORED_UNTRUSTED_FLOOR derived=" + derivedFloor
                        + " discarded_unbounded_checkpoint=" + healedLegacy
                        + " anchor_age_days=" + MamDiagnostics.ageDays(anchorTime, System.currentTimeMillis())
                        + " floor_age_days=" + MamDiagnostics.ageDays(floor, System.currentTimeMillis()));
            }
            recovery.trace.scopePlan(query.scopePageId, now, anchorTime, policyFloor, cutoff, floor, alreadyDeferred,
                    firstUnrequested, marker.isBootstrap(), validCursor, provenWindowAnchor, ledgerAnchor,
                    clockClipped, untrusted, futureAnchor, skipped != null, manualCursor != null);
        }
        final String anchorId = marker.anchor().getReference();
        recovery.verifyingUnscopedAnchor = gapContent == null && !repairFromFloor && !validCursor && !timestampFallback
                && anchorId != null && !anchorId.isBlank() && anchorId.length() <= 1024
                && anchorTime >= Math.max(policyFloor, cutoff) && !futureAnchor;
        // The optional newest preview is useful for a still-current older gap.
        // An expired/zero anchor starts directly in the bounded automatic range.
        // Resume a checked forward prefix, or honor an explicit repair from the floor.
        recovery.scanningFromFloor = gapContent != null || untrusted
                && (saved != null && saved.fromRangeFloor() && recovery.initialCursor != null
                        && recovery.initialCursor.equals(saved.after())
                    || repairFromFloor || !pendingPreview.isEmpty() && recovery.initialCursor == null);
        query.recoveryPreview = gapContent == null && (untrusted
                ? recovery.initialCursor == null && !recovery.scanningFromFloor
                : pendingPreview.isEmpty() && !recovery.reconnectGap && !clockClipped && saved == null && anchorTime >= policyFloor
                    && anchorCursor != null && anchorTime > 0
                    && anchorTime < now - java.util.concurrent.TimeUnit.DAYS.toMillis(1));
        if (query.recoveryPreview) {
            query.start = Math.max(floor, cutoff);
            query.pagingOrder = PagingOrder.REVERSE;
        }
        else query.reference = recovery.initialCursor;
        synchronized (queries) {
            if (!mXmppConnectionService.isShuttingDown()
                    && queries.stream().noneMatch(active -> active.conversation == room)) queries.add(query);
        }
        if (!isQueryActive(query)) {
            completed.accept(XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE);
            return;
        }
        try {
            mXmppConnectionService.expireMamCorrectionPayloads(room, query.correctionPolicyFloor(),
                    query::ownsCorrectionRecovery);
            readStoredCorrections(query);
            for (final var correction : mXmppConnectionService.databaseBackend.getSettledMamCorrections(
                    query.conversation, query.version.namespace)) {
                recovery.settledCorrections.put(correction.uid(), query.correctionIdentity(correction));
                mXmppConnectionService.retireSettledMamCorrection(room, correction, query::ownsCorrectionRecovery);
            }
        } catch (RuntimeException unavailable) {
            query.diagnosticReason = MamDiagnostics.Reason.EDIT_NOT_DURABLE;
            finishTerminalQuery(query, false);
            return;
        }
        if (query.recoveryPreview && !recovery.pendingCorrections.isEmpty()) {
            query.recoveryPreview = false;
            query.start = recovery.floor;
            query.pagingOrder = PagingOrder.NORMAL;
            query.reference = recovery.initialCursor;
            recovery.scanningFromFloor |= untrusted && query.reference == null && !recovery.needsAnchorProof();
        }
        recovery.trace.start(saved == null ? 0 : saved.pages(), query.recoveryPreview);
        recovery.trace.automaticWindow(anchorTime < cutoff, saved != null, query.reference != null);
        recovery.trace.archiveClock(clock.source(),
                untrusted ? (query.recoveryPreview ? "LATEST_PAGE" : recovery.scanningFromFloor ? "RANGE_FLOOR" : "CURSOR_ONLY") : "NONE");
        if (gapContent != null) {
            recovery.trace.gapContentRecovery("RESUME", gapContent.gapLookupAttempts(), query.reference != null);
        }
        if (!untrusted && recovery.progress.rejectedAfter()) recovery.cursorRestarts = 1;
        if (!replayFromFloor && !recovery.scanningFromFloor && recovery.initialCursor == null
                && (recovery.needsAnchorProof() || recovery.verifyingUnscopedAnchor)) {
            if (startGapCursorLookup(query)) return;
            if (recovery.reconnectGap && !untrusted && !clockClipped) {
                startGapContentRecovery(query, MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND);
                return;
            }
        }
        if (!query.recoveryPreview && prepareStoredCorrections(query)) return;
        execute(query);
    }

    private boolean prepareStoredCorrections(Query page) {
        try {
            applyStoredCorrections(page);
            if (page.recovery.explicitRepair && page.recovery.pendingCorrections.values().stream().anyMatch(correction ->
                    mXmppConnectionService.databaseBackend.getSecureMessagePayloadMode(page.account.getUuid(),
                            correction.payloadUuid()) == eu.siacs.conversations.storage.secure.SecureMessagePayloadMode.PROTECTED)) {
                return startStoredCorrectionLookup(page);
            }
            return false;
        } catch (RuntimeException unavailable) {
            page.diagnosticReason = MamDiagnostics.Reason.EDIT_NOT_DURABLE;
            finishTerminalQuery(page, false);
            return true;
        }
    }

    private void applyStoredCorrections(Query page) {
        if (page.recovery.pendingCorrections.isEmpty()) return;
        final BooleanSupplier admission = () -> page.ownsCorrectionRecovery();
        final long floor = page.correctionPolicyFloor();
        final var pending = new ArrayList<>(page.recovery.pendingCorrections.values());
        pending.sort(java.util.Comparator.comparingLong(MamCorrectionObligation::archiveTime));
        for (final var correction : pending) {
            if (!admission.getAsBoolean()) return;
            if (correction.archiveTime() < floor) {
                // Retention removes the replay requirement, without confirming an applied edit.
                page.forgetCorrectionRequirement(correction.uid());
                continue;
            }
            if (mXmppConnectionService.applyStoredMamCorrection(page.conversation, correction, admission)) {
                page.removeCorrectionObligation(correction);
            }
        }
        // Applying an edit may have found the original and established a new order dependency.
        readStoredCorrections(page);
    }

    private void readStoredCorrections(Query page) {
        final long floor = page.correctionPolicyFloor();
        for (final var correction : mXmppConnectionService.databaseBackend.getPendingMamCorrections(
                page.conversation, page.version.namespace)) {
            if (correction.archiveTime() >= floor) page.recovery.pendingCorrections.put(correction.uid(), correction);
        }
        page.updateCorrectionsWaitingForOriginal();
    }

    void retryStoredCorrectionsFor(Conversation room, String clientId, String uuid) {
        final Account account = room.getAccount();
        final var connection = account.getXmppConnection();
        if (connection == null) return;
        final var options = room.getMucOptions();
        final long transport = connection.getConnectionAttemptGeneration();
        final long membership = options.getJoinAttempt().getMembershipGeneration();
        final long privacy = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        final long retentionSeconds = mXmppConnectionService.getAutomaticMessageDeletionSeconds();
        final var clear = room.getLastClearHistory();
        final BooleanSupplier admission = () -> !mXmppConnectionService.isShuttingDown()
                && !queryInProgress(room) && room.getAccount() == account && account.getXmppConnection() == connection
                && connection.getConnectionAttemptGeneration() == transport && account.getStatus() == Account.State.ONLINE
                && room.usesMucOptions(options) && options.online()
                && options.getJoinAttempt().getMembershipGeneration() == membership
                && (!options.getJoinAttempt().hasStarted() || options.getJoinAttempt().hasConfirmedMembership())
                && !room.isMucExplicitlyLeft() && room.getStatus() == Conversation.STATUS_AVAILABLE
                && !room.hasUnresolvedMucClear() && sameHistoryClear(room.getLastClearHistory(), clear)
                && retentionSeconds == mXmppConnectionService.getAutomaticMessageDeletionSeconds()
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(privacy);
        mXmppConnectionService.dispatchMucJoinCatchup(() -> {
            if (!admission.getAsBoolean()) return;
            final var retention = MucRetention.from(retentionSeconds, verifiedPolicyNow(room));
            if (!retention.known()) return;
            final long floor = Math.max(clear.getTimestamp(), retention.floor());
            try {
                for (final var correction : mXmppConnectionService.databaseBackend.getPendingMamCorrections(
                        room, Version.get(account, room).namespace)) {
                    if (correction.archiveTime() >= floor && (clientId.equals(correction.target())
                            || uuid.equals(correction.targetUuid()))) {
                        mXmppConnectionService.applyStoredMamCorrection(room, correction, admission);
                    }
                }
            } catch (RuntimeException unavailable) {
                // The next recovery reads the same durable obligations.
            }
        });
    }

    private static boolean sameHistoryClear(MamReference current, MamReference expected) {
        return current.getTimestamp() == expected.getTimestamp()
                && Objects.equals(current.getReference(), expected.getReference());
    }

    private boolean startStoredCorrectionLookup(Query page) {
        final var dependencies = new CorrectionDependencies(page.recovery.privacyGeneration);
        final var candidates = page.recovery.pendingCorrections.values().stream()
                .filter(correction -> !page.recovery.searchedCorrections.contains(correction))
                .sorted(java.util.Comparator.comparingLong(MamCorrectionObligation::archiveTime))
                .toList();
        candidates.forEach(correction -> page.addCorrectionDependency(dependencies, correction));
        if (!page.recovery.explicitRepair || !dependencies.canLookUp() || dependencies.ready()) return false;
        page.recovery.searchedCorrections.addAll(candidates);
        final var search = new CorrectionLookup(page, dependencies);
        queryCorrectionEvidence(page, search, PagingOrder.REVERSE, search.before, false);
        return true;
    }

    private boolean isQueryActive(Query query) {
        synchronized (queries) { return queries.contains(query); }
    }

    public Query query(final Conversation conversation) {
        if (conversation.getLastMessageTransmitted().getTimestamp() < 0 && conversation.countMessages() == 0) {
            return query(conversation,
                    new MamReference(0),
                    System.currentTimeMillis(),
                    false);
        } else {
            return query(conversation,
                    conversation.getLastMessageTransmitted(),
                    conversation.getAccount().getXmppConnection().getLastSessionEstablished(),
                    false);
        }
    }

    public boolean isCatchingUp(Conversation conversation) {
        final Account account = conversation.getAccount();
        if (account.getXmppConnection().isWaitingForSmCatchup()) {
            return true;
        } else {
            synchronized (this.queries) {
                for (Query query : this.queries) {
                    if (query.getAccount() == account && query.isCatchup() && ((conversation.getMode() == Conversation.MODE_SINGLE && query.getWith() == null) || query.getConversation() == conversation)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public Query query(final Conversation conversation, long end, boolean allowCatchup) {
        return this.query(conversation, conversation.getLastMessageTransmitted(), end, allowCatchup);
    }

    public Query query(Conversation conversation, MamReference start, long end, boolean allowCatchup) {
        return query(conversation, start, end, allowCatchup, null);
    }

    private Query query(Conversation conversation, MamReference start, long end, boolean allowCatchup,
            java.util.function.Consumer<Boolean> completed) {
        return query(conversation, start, end, allowCatchup, MucHistoryPurpose.MISSING_RANGE_RECOVERY,
                completed == null ? null : (success, exhausted) -> completed.accept(success));
    }

    private Query query(Conversation conversation, MamReference start, long end, boolean allowCatchup,
            final MucHistoryPurpose purpose,
            final java.util.function.BiConsumer<Boolean, Boolean> completed) {
        return query(conversation, start, end, allowCatchup, purpose, completed, null, true);
    }

    Query queryHistoryPage(final Conversation conversation, final long end, final boolean hasBoundary,
            final XmppConnectionService.OnMoreMessagesLoaded callback) {
        final long clear = conversation.getMode() == Conversation.MODE_MULTI
                ? conversation.getLastClearHistory().getTimestamp() : 0;
        return query(conversation, new MamReference(clear), end, false,
                MucHistoryPurpose.MANUAL_PAGE, null, callback, hasBoundary);
    }

    Query queryDeferredMucHistory(Conversation room, MucDeferredHistory range,
            XmppConnectionService.OnMoreMessagesLoaded callback) {
        final var connection = room.getAccount().getXmppConnection();
        if (connection == null) return null;
        if (range.start() >= range.end()) return null;
        final Query page = new Query(room, new MamReference(range.start()), range.end() - 1, false);
        page.pagingOrder = PagingOrder.NORMAL;
        page.mucHistoryPurpose = MucHistoryPurpose.MANUAL_PAGE;
        page.deferredHistory = range;
        page.deferredConnection = connection;
        page.deferredGeneration = connection.getConnectionAttemptGeneration();
        page.boundedResults = new MamRecoveryPage();
        page.boundedClearAt = room.getLastClearHistory().getTimestamp();
        page.callback = callback;
        synchronized (queries) {
            if (mXmppConnectionService.isShuttingDown() || queries.stream().anyMatch(active -> active.conversation == room))
                return null;
            queries.add(page);
        }
        execute(page);
        return page;
    }

    HistoryActionResult retryUnresolvedIdentity(Conversation room, Consumer<HistoryActionResult> completion) {
        final Query page = new Query(room, new MamReference(0), 0, false);
        if (page.version != Version.MAM_2) return HistoryActionResult.MAM_UNSUPPORTED;
        page.identityRepair = true;
        page.identityCompletion = completion;
        page.boundedResults = new MamRecoveryPage();
        page.boundedClearAt = room.getLastClearHistory().getTimestamp();
        synchronized (queries) {
            if (mXmppConnectionService.isShuttingDown()) return HistoryActionResult.OFFLINE;
            if (queries.stream().anyMatch(active -> active.conversation == room)) {
                return HistoryActionResult.QUERY_IN_PROGRESS;
            }
            queries.add(page);
        }
        mXmppConnectionService.dispatchMucJoinCatchup(() -> prepareIdentityRepair(page));
        return HistoryActionResult.STARTED;
    }

    boolean isRepairingIdentity(Conversation room) {
        synchronized (queries) {
            return queries.stream().anyMatch(query -> query.conversation == room && query.identityRepair);
        }
    }

    private record IdentityScan(MamIdentityTarget target, String before, XmppConnection connection,
                                long transport, long membership, long privacy, long clearAt, String clearId) {
        boolean matches(Query page) {
            return connection == page.boundedConnection && transport == page.boundedGeneration
                    && membership == page.membershipGeneration && privacy == page.boundedPrivacy
                    && clearAt == page.boundedClearAt && Objects.equals(clearId, page.boundedClearReference);
        }
    }

    private void prepareIdentityRepair(Query page) {
        if (!isQueryActive(page)) return;
        if (!page.ownsIdentityRepair()) {
            finishTerminalQuery(page, false);
            return;
        }
        if (page.mucRetention == null) {
            resolveMucRetention(page, () -> prepareIdentityRepair(page));
            return;
        }
        final Conversation room = page.conversation;
        final long floor = Math.max(page.boundedClearAt, page.mucRetention.floor());
        final boolean extended = room.getMucOptions().hasFeature(Namespace.MESSAGE_ARCHIVE_MANAGEMENT_EXTENDED);
        page.identityById = extended;
        final MamIdentityTarget target;
        try {
            target = selectIdentityTarget(page, floor);
            if (target == null) {
                if (mXmppConnectionService.refreshUnavailableDeferredMamArchive(room, page::ownsIdentityRepair)
                        && !mXmppConnectionService.hasUnresolvedMamIdentity(room)) {
                    page.actionResult = HistoryActionResult.NO_ANCHOR;
                }
            }
        } catch (RuntimeException unavailable) {
            finishTerminalQuery(page, false);
            return;
        }
        if (target == null || !page.ownsIdentityRepair()) {
            finishTerminalQuery(page, false);
            return;
        }
        // Keep one UID per repair; a stale UID can reject an extended request in full.
        synchronized (queries) {
            if (!queries.contains(page)) return;
            lastIdentityTarget.put(room, target.uid());
            page.identityTarget = target;
        }
        page.identityFloor = floor;
        page.start = extended ? floor : target.timestamp();
        page.end = extended ? 0 : page.start;
        if (extended) page.pagingOrder = PagingOrder.NORMAL;
        mXmppConnectionService.updateConversationUi();
        execute(page);
    }

    private MamIdentityTarget selectIdentityTarget(Query page, long floor) {
        final Conversation room = page.conversation;
        final var database = mXmppConnectionService.databaseBackend;
        final IdentityScan scan;
        final String afterUid;
        synchronized (queries) {
            scan = identityScans.get(room);
            afterUid = lastIdentityTarget.getOrDefault(room, "");
        }
        if (scan != null && !page.identityById && scan.matches(page) && scan.target().timestamp() >= floor) {
            final var row = database.findDeferredMamArchive(room, scan.target().uid());
            if (row != null && row.unresolved() && row.peerUuid() != null
                    && row.message().getTimeSent() == scan.target().timestamp()
                    && !row.message().isDeleted() && !row.message().isModerated() && !row.message().isRetracted()) {
                page.reference = scan.before();
                page.boundedCursors = Set.of(scan.before());
                return scan.target();
            }
        }
        synchronized (queries) {
            identityScans.remove(room, scan);
        }
        var targets = database.getMamIdentityTargets(room, floor, afterUid, 1);
        if (targets.isEmpty() && !afterUid.isEmpty()) {
            targets = database.getMamIdentityTargets(room, floor, "", 1);
        }
        return targets.isEmpty() ? null : targets.get(0);
    }

    private Query query(Conversation conversation, MamReference start, long end, boolean allowCatchup,
            final MucHistoryPurpose purpose,
            final java.util.function.BiConsumer<Boolean, Boolean> completed,
            final XmppConnectionService.OnMoreMessagesLoaded callback, final boolean hasBoundary) {
        if (conversation.getNextCounterpart() != null) return null;
        final Query query;
        Query reverseCatchup = null;
        final boolean bootstrap = purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP;
        final boolean manualMuc = purpose == MucHistoryPurpose.MANUAL_PAGE
                && conversation.getMode() == Conversation.MODE_MULTI;
        final boolean bounded = purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP || manualMuc;
        final long clearAt = bounded ? conversation.getLastClearHistory().getTimestamp() : 0;
        if (end != 0 && start.greaterThan(end)) return null;
        final MamReference startActual = conversation.getMode() == Conversation.MODE_MULTI ? start
                : MamReference.max(start, mXmppConnectionService.getAutomaticMessageDeletionDate());
        if (purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP) {
            // Start at the newest page, never at an old in-memory scroll cursor.
            // A failed initial attempt must not hand that stale cursor to its strict retry.
            query = new Query(conversation, startActual, end, false);
        } else if (allowCatchup && conversation.getMode() == Conversation.MODE_MULTI) {
            // Production joins use the owned recovery path. An ad hoc forward query cannot
            // claim a five-day scope without a sample from the same archive service.
            final var clock = cachedArchiveClock(conversation);
            if (clock == null || clock.utc() == 0) return null;
            final long now = clock.now(SystemClock.elapsedRealtime());
            final long cutoff = Math.max(mucAutomaticCutoff(now),
                    Math.max(conversation.getLastClearHistory().getTimestamp(),
                            MucRetention.from(mXmppConnectionService.getAutomaticMessageDeletionSeconds(), now).floor()));
            final MamReference recent = MamReference.max(startActual, cutoff);
            final long floor = recent.getTimestamp() <= now ? recent.getTimestamp() : cutoff;
            if (end != 0 && floor > end) return null;
            query = new Query(conversation, recent, end, true);
            query.automaticMucFloor = floor;
            query.start = floor;
            query.reference = scopedCursor(recent, query.version.namespace);
        } else if (start.getTimestamp() == 0) {
            query = new Query(conversation, startActual, end, false);
            query.reference = !manualMuc && completed == null && hasBoundary && conversation.countMessages() > 0
                    ? (query.muc() ? conversation.getFirstMamReference(query.version.namespace)
                        : conversation.getFirstMamReference()) : null;
            if (query.reference != null) {
                query.cursorFallbackEnd = purpose == MucHistoryPurpose.MANUAL_PAGE && end > 0
                        ? end : oldestLoadedMessageTimestamp(conversation);
            }
        } else {
            if (allowCatchup) {
                MamReference maxCatchup = MamReference.max(startActual, System.currentTimeMillis() - Config.MAM_MAX_CATCHUP);
                if (maxCatchup.greaterThan(startActual)) {
                    reverseCatchup = new Query(conversation, startActual, maxCatchup.getTimestamp(), false);
                }
                query = new Query(conversation, maxCatchup, end, true);
            } else {
                query = new Query(conversation, startActual, end, false);
            }
        }
        final long manualRetention = manualMuc || bootstrap ? mXmppConnectionService.getAutomaticMessageDeletionSeconds() : 0;
        synchronized (this.queries) {
            // Build outside the registry lock: constructors may acquire Conversation.
            if (mXmppConnectionService.isShuttingDown()) return null;
            if (conversation.getMode() == Conversation.MODE_MULTI) {
                for (Query active : queries) if (active.conversation == conversation) return null;
            }
            if (purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP)
                conversation.setFirstMamReference(null);
            if (bootstrap) {
                final var marker = conversation.getMucRecoveryState();
                if (marker == null || !marker.isBootstrap()) return null;
                query.bootstrapMarker = marker;
            }
            if (manualMuc || bootstrap) {
                query.manualPageState = conversation.getMucManualPageState();
                query.manualRetention = manualRetention;
            }
            query.mucHistoryPurpose = purpose;
            if (bounded) {
                query.boundedResults = new MamRecoveryPage();
                query.boundedClearAt = clearAt;
            }
            final CatchupCompletion completion = completed == null ? null
                    : new CatchupCompletion(reverseCatchup == null ? 1 : 2, completed);
            query.mucCatchupCompleted = completion;
            query.callback = callback; // Install before transport can complete synchronously.
            this.queries.add(query);
            if (reverseCatchup != null) {
                reverseCatchup.diagnostics = query.diagnostics.split();
                reverseCatchup.mucCatchupCompleted = completion;
                this.queries.add(reverseCatchup);
                // Reserve both ranges, but send only one MUC range at a time.
                if (query.muc()) reverseCatchup.followingRange = query;
            }
        }
        // Transport and callbacks must never run under the query registry monitor.
        if (reverseCatchup != null) this.execute(reverseCatchup);
        if (reverseCatchup == null || !query.muc()) {
            this.execute(query);
        }
        return query;
    }

    private static long oldestLoadedMessageTimestamp(final Conversation conversation) {
        long oldest = Long.MAX_VALUE;
        for (final eu.siacs.conversations.entities.Message message :
                conversation.snapshotMessages()) {
            if (message.isPrivateMessage()) {
                continue;
            }
            final long timestamp = message.getTimeSent();
            if (timestamp > 0 && timestamp < oldest) {
                oldest = timestamp;
            }
        }
        return oldest == Long.MAX_VALUE ? 0L : oldest;
    }

    void executePendingQueries(final Account account) {
        final List<Query> pending = new ArrayList<>();
        synchronized (this.pendingQueries) {
            for (Iterator<Query> iterator = this.pendingQueries.iterator(); iterator.hasNext(); ) {
                Query query = iterator.next();
                if (query.getAccount() == account) {
                    pending.add(query);
                    iterator.remove();
                }
            }
        }
        for (Query query : pending) {
            this.execute(query);
        }
    }

    private void resolveMucRetention(Query query, Runnable ready) {
        final long seconds = mXmppConnectionService.getAutomaticMessageDeletionSeconds();
        if (seconds == 0) {
            applyMucRetention(query, MucRetention.from(0, 0), ready);
        } else {
            resolvePolicyClock(query.conversation, clock -> mXmppConnectionService.dispatchMucJoinCatchup(
                    () -> applyMucRetention(query, MucRetention.from(seconds,
                            clock.now(SystemClock.elapsedRealtime())), ready)));
        }
    }

    private void applyMucRetention(Query query, MucRetention retention, Runnable ready) {
        if (!isQueryActive(query)) return;
        if (!query.ownsBoundedWindow()) {
            query.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
        } else if (retention.seconds() != mXmppConnectionService.getAutomaticMessageDeletionSeconds()) {
            query.diagnosticReason = MamDiagnostics.Reason.RETENTION_CHANGED;
        } else if (!retention.known()) {
            query.diagnosticReason = MamDiagnostics.Reason.UNTRUSTED_WINDOW;
            query.actionResult = HistoryActionResult.LOCAL_HISTORY_ONLY;
        } else {
            query.mucRetention = retention;
            query.start = Math.max(query.start, retention.floor());
            if (query.deferredHistory != null) {
                query.reference = query.deferredHistory.usableCursor(query.version.namespace, query.start);
            } else if (query.manualPageState != null) {
                restoreManualCursor(query);
            }
            ready.run();
            return;
        }
        finishTerminalQuery(query, false);
    }

    private void restoreManualCursor(Query query) {
        final var saved = query.conversation.readMucManualPage(
                query.manualPageState, query.version.namespace, query.manualRetention);
        if (saved != null && fitsManualScope(saved, query.start)
                && (query.bootstrapMarker == null || saved.bootstrap() && !saved.exhausted())) {
            query.end = saved.end();
            query.manualExhausted = saved.exhausted();
            query.reference = saved.rejected() ? null : saved.cursor();
            query.rejectedManualCursor = saved.rejected() ? saved.cursor() : null;
        } else if (query.bootstrapMarker == null && query.manualPageState.encoded() == null
                && query.start == query.boundedClearAt) {
            query.reference = query.conversation.getFirstMamReference(query.version.namespace);
        }
        query.cursorFallbackEnd = query.end;
    }

    private void execute(final Query query) {
        if (mXmppConnectionService.isShuttingDown()) return;
        synchronized (this.queries) {
            if (!this.queries.contains(query)) return;
        }
        if (!query.ownsCorrectionReplayPrivacy()) {
            query.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(query, false);
            return;
        }
        if (query.muc()) {
            final XmppConnectionService.HistoryActionResult availability =
                    mXmppConnectionService.mucHistoryAvailability(query.conversation);
            if (availability != XmppConnectionService.HistoryActionResult.STARTED
                    || query.account != query.conversation.getAccount()
                    || query.membershipGeneration != query.conversation.getMucOptions().getJoinAttempt().getMembershipGeneration()
                    || (query.boundedResults != null && !query.ownsBoundedWindow())
                    || (query.identityRepair && !query.ownsIdentityRepair())
                    || (query.deferredHistory != null && !query.ownsDeferredHistory())
                    || (query.recovery != null && !query.recovery.ownsTransport(query.account))) {
                if (query.recovery != null || query.boundedResults != null)
                    query.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
                query.actionResult = availability == XmppConnectionService.HistoryActionResult.STARTED
                        ? XmppConnectionService.HistoryActionResult.MUC_NOT_JOINED : availability;
                finishTerminalQuery(query, false);
                return;
            }
        }
        if (query.boundedResults != null && query.mucRetention == null) {
            resolveMucRetention(query, () -> execute(query));
            return;
        }
        if (query.boundedResults != null && query.end != 0 && query.end < query.start) {
            query.actionResult = HistoryActionResult.LOCAL_HISTORY_ONLY;
            finishTerminalQuery(query, false);
            return;
        }
        if (query.manualExhausted) {
            query.diagnosticReason = MamDiagnostics.Reason.COMPLETE;
            finishTerminalQuery(query, true, true);
            return;
        }
        final Account account = query.getAccount();
        if (account.getStatus() == Account.State.ONLINE) {
            final Conversation conversation = query.getConversation();
            if (conversation != null && conversation.getStatus() == Conversation.STATUS_ARCHIVED) {
                throw new IllegalStateException("Attempted to run MAM query for archived conversation");
            }
            if (!query.identityRepair) {
                Log.d(Config.LOGTAG, account.getJid().asBareJid().toString() + ": running mam query " + query);
            }
            final Iq packet = this.mXmppConnectionService.getIqGenerator().queryMessageArchiveManagement(query);
            query.diagnostics.sent(query.getPagingOrder() == PagingOrder.REVERSE, query.getRequestedPageSize());
            final java.util.function.Consumer<Iq> callback = p -> {
                if (mXmppConnectionService.isShuttingDown()) return;
                if (query.recovery != null && !query.recovery.ownsTransport(account)) {
                    query.observeTransport(MamDiagnostics.Transport.IQ_WRONG_GENERATION);
                    return;
                }
                final Element fin = p.findChild("fin", query.version.namespace);
                if (query.recovery != null && p.getType() != Iq.Type.TIMEOUT) {
                    if (!query.ownsRecoveryMembership()) {
                        stopRecoveryBeforeFin(query, MamDiagnostics.Reason.OWNER_CHANGED);
                        return;
                    }
                    query.observeTransport(p.getType() == Iq.Type.ERROR ? MamDiagnostics.Transport.IQ_ERROR
                            : fin != null ? MamDiagnostics.Transport.IQ_FIN
                            : query.isLegacy() ? MamDiagnostics.Transport.IQ_LEGACY_ACK
                            : MamDiagnostics.Transport.IQ_UNEXPECTED);
                }
                if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) {
                    query.scopeEvent(p.getType() == Iq.Type.ERROR || p.getType() == Iq.Type.TIMEOUT,
                            "event=MAM_SCOPE_IQ_RESPONSE type=" + p.getType() + " fin=" + (fin != null));
                }
                if (p.getType() == Iq.Type.TIMEOUT) {
                    if (query.recovery != null) {
                        finishRecoveryDeadline(query, true);
                        return;
                    }
                    if (!query.identityRepair) {
                        Log.d(Config.LOGTAG, account.getJid().asBareJid()
                                + ": MAM query timed out; keeping server-history state open");
                    }
                    query.diagnosticReason = MamDiagnostics.Reason.TIMEOUT;
                    finishTerminalQuery(query, false);
                } else if (p.getType() == Iq.Type.RESULT && fin != null) {
                    // The FIN only waits for its own page's durable work, not the whole shared
                    // SCS worker. When the page still has open results, the FIN wakes as soon as the
                    // last one closes instead of draining unrelated archive queries.
                    query.diagnostics.finReceived();
                    XmppConnection.afterPendingScsWrites(() -> {
                        if (mXmppConnectionService.isShuttingDown()) return;
                        if (isQueryActive(query)) {
                            processFin(query, fin);
                        } else {
                            query.diagnostics.event(MamDiagnostics.Event.STALE);
                            if (!query.identityRepair) {
                                Log.d(Config.LOGTAG, account.getJid().asBareJid()
                                        + ": ignoring MAM iq result because query had been killed");
                            }
                        }
                    }, query::hasInFlightPersistenceWork, query::pendingPersistenceCount,
                            action -> query.persistence.onDrained(action));
                } else if (p.getType() == Iq.Type.RESULT && query.isLegacy()) {
                    // A recovery page already owns its deadline, including legacy fin.
                    if (query.recovery != null) {
                        synchronized (query) {
                            query.recoveryActivity.acknowledged(SystemClock.elapsedRealtime());
                        }
                        return;
                    }
                    if (!isQueryActive(query)) return;
                    if (!installFinTimeout(query, mXmppConnectionService.scheduleMamFinTimeout(() -> {
                        query.diagnosticReason = MamDiagnostics.Reason.TIMEOUT;
                        finishTerminalQuery(query, false);
                    }))) {
                        query.diagnosticReason = MamDiagnostics.Reason.SCHEDULER_REJECTED;
                        finishTerminalQuery(query, false);
                    }
                } else if (query.identityRepair && query.reference != null && p.getType() == Iq.Type.ERROR
                        && "item-not-found".equals(p.getErrorCondition())) {
                    if (query.ownsIdentityRepair()) clearIdentityScan(query);
                    query.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                    finishTerminalQuery(query, false);
                } else if (p.getType() == Iq.Type.ERROR && query.recovery != null
                        && "item-not-found".equals(p.getErrorCondition())) {
                    rejectRecoveryCursor(query);
                } else if (p.getType() == Iq.Type.ERROR
                        && "item-not-found".equals(p.getErrorCondition())
                        && query.manualPageState != null && query.reference != null
                        && query.pageResultCount == 0 && query.persistence.canFallback()) {
                    rejectManualCursor(query);
                } else if (p.getType() == Iq.Type.ERROR
                        && "item-not-found".equals(p.getErrorCondition())
                        && query.deferredHistory != null && query.canRetryWithoutReference()) {
                    rejectDeferredCursor(query);
                } else if (p.getType() == Iq.Type.ERROR
                        && "item-not-found".equals(p.getErrorCondition())
                        && query.canRetryWithoutReference()) {
                    retryQueryWithoutReference(query);
                } else {
                    if (query.recovery != null && !query.recoveryFin.compareAndSet(false, true)) return;
                    final Element error = p.findChild("error");
                    if (query.recovery != null && p.getType() == Iq.Type.ERROR && error != null
                            && "wait".equals(error.getAttribute("type")) && !query.recoveryPreview) {
                        query.diagnosticReason = MamDiagnostics.Reason.SERVER_WAIT;
                        if (retryRecoveryPage(query, false)) return;
                    }
                    if (!query.identityRepair) {
                        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": error executing mam: " + p);
                    }
                    // An error proves neither archive exhaustion nor history completeness.
                    finishTerminalQuery(query, false);
                }
            };
            if (mXmppConnectionService.isShuttingDown()) return;
            if (query.recovery == null) {
                query.traceMucQuery();
                mXmppConnectionService.sendIqPacket(account, packet, callback);
            } else {
                query.recoveryIq = packet;
                query.ioAttempt = query.recovery.ioAttempts.incrementAndGet();
                query.traceMucQuery();
                query.observeTransport(MamDiagnostics.Transport.IQ_CREATED);
                final boolean queued = mXmppConnectionService.sendMucRecoveryIq(query.recovery.connection,
                        query.recovery.connectionGeneration, packet, callback,
                        stage -> onRecoveryTransport(query, stage));
                if (!queued) {
                    stopRecoveryBeforeFin(query, query.transportFailure);
                } else if (!query.recoveryWritten && !query.recoveryFin.get() && isQueryActive(query)) {
                    final var writeDeadline = scheduleTracedDeadline(query, Stage.MAM_WRITE_DEADLINE, () -> {
                        synchronized (query) {
                            if (query.recoveryWritten || !query.recoveryFin.compareAndSet(false, true)) return;
                            query.diagnosticReason = MamDiagnostics.Reason.TRANSPORT_WRITE_PENDING;
                        }
                        if (isQueryActive(query)) finishTerminalQuery(query, false);
                    }, RECOVERY_IDLE_MS);
                    query.writeDeadline = writeDeadline;
                    if (query.recoveryWritten || query.recoveryFin.get() || !isQueryActive(query)) {
                        if (writeDeadline != null) writeDeadline.cancel(false);
                    } else if (writeDeadline == null) {
                        stopRecoveryBeforeFin(query, MamDiagnostics.Reason.SCHEDULER_REJECTED);
                    }
                }
                if (!isQueryActive(query) || query.recoveryFin.get()) cancelRecoveryIq(query);
            }
        } else {
            query.diagnostics.event(MamDiagnostics.Event.DEFERRED);
            synchronized (this.pendingQueries) {
                if (!mXmppConnectionService.isShuttingDown()) this.pendingQueries.add(query);
            }
        }
    }

    private void onRecoveryTransport(Query page, MamDiagnostics.Transport stage) {
        page.observeTransport(stage);
        switch (stage) {
            case TRANSPORT_STALE -> page.transportFailure = MamDiagnostics.Reason.TRANSPORT_STALE;
            case TRANSPORT_NOT_BOUND -> page.transportFailure = MamDiagnostics.Reason.TRANSPORT_NOT_BOUND;
            case TRANSPORT_WRITER_REJECTED -> page.transportFailure = MamDiagnostics.Reason.TRANSPORT_WRITER_REJECTED;
            case TRANSPORT_WRITE_FAILED -> {
                page.transportFailure = MamDiagnostics.Reason.TRANSPORT_WRITE_FAILED;
                if (mXmppConnectionService.scheduleMamRecoveryTask(
                        () -> stopRecoveryBeforeFin(page, MamDiagnostics.Reason.TRANSPORT_WRITE_FAILED), 0) == null) {
                    if (!mXmppConnectionService.isShuttingDown()) {
                        stopRecoveryBeforeFin(page, MamDiagnostics.Reason.SCHEDULER_REJECTED);
                    }
                }
            }
            case IQ_WRITTEN -> {
                synchronized (page) {
                    page.recoveryActivity.sent(android.os.SystemClock.elapsedRealtime());
                    page.recoveryWritten = true;
                    if (page.writeDeadline != null) page.writeDeadline.cancel(false);
                }
                scheduleRecoveryDeadline(page, RECOVERY_IDLE_MS);
            }
            default -> { }
        }
    }

    private void stopRecoveryBeforeFin(Query page, MamDiagnostics.Reason reason) {
        if (!isQueryActive(page) || !page.recoveryFin.compareAndSet(false, true)) return;
        page.diagnosticReason = reason;
        finishTerminalQuery(page, false);
    }

    private void scheduleRecoveryDeadline(Query page, long delayMillis) {
        if (!isQueryActive(page) || page.recoveryFin.get()) return;
        if (!installFinTimeout(page, scheduleTracedDeadline(page, Stage.MAM_DEADLINE,
                () -> finishRecoveryDeadline(page, false), delayMillis))) {
            stopRecoveryBeforeFin(page, MamDiagnostics.Reason.SCHEDULER_REJECTED);
        }
    }

    private java.util.concurrent.ScheduledFuture<?> scheduleTracedDeadline(
            Query page, Stage stage, Runnable task, long delayMillis) {
        final var ticket = ContentPersistenceDiagnostics.ticket(stage, delayMillis,
                page.recovery.trace.pass(), Math.max(1, page.ioAttempt));
        final var future = mXmppConnectionService.scheduleMamRecoveryTask(
                ContentPersistenceDiagnostics.timed(ticket, task), delayMillis);
        ContentPersistenceDiagnostics.scheduled(ticket, future);
        return future;
    }

    private boolean installFinTimeout(Query page, java.util.concurrent.ScheduledFuture<?> future) {
        if (future == null) return false;
        page.finTimeout = future;
        if (!isQueryActive(page)) future.cancel(false);
        return true;
    }

    private void finishRecoveryDeadline(Query page, boolean transportEnded) {
        if (!isQueryActive(page)) return;
        final MamRecoveryActivity.Deadline deadline;
        synchronized (page) {
            if (page.recoveryFin.get()) return;
            deadline = page.recoveryActivity.deadline(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis(),
                    page.recovery.connection.getLastScsInboundProgressUptime(),
                    RECOVERY_IDLE_MS, RECOVERY_NETWORK_MAX_MS, RECOVERY_LOCAL_STALL_MS);
            if (transportEnded || deadline.remainingMillis() <= 0) {
                if (!page.recoveryFin.compareAndSet(false, true)) return;
            }
        }
        if (!transportEnded && deadline.remainingMillis() > 0) {
            scheduleRecoveryDeadline(page, deadline.remainingMillis());
            return;
        }
        if (!isQueryActive(page)) return;
        final boolean disconnected = transportEnded && (!page.recoveryWritten
                || !page.recovery.ownsTransport(page.account) || page.account.getStatus() != Account.State.ONLINE);
        page.diagnosticReason = disconnected ? page.disconnectReason() : switch (deadline.phase()) {
            case LOCAL_PROCESSING -> MamDiagnostics.Reason.TIMEOUT_LOCAL_PROCESSING;
            case NO_RESULT -> MamDiagnostics.Reason.TIMEOUT_NO_RESULT;
            case AWAITING_FIN -> MamDiagnostics.Reason.TIMEOUT_AWAITING_FIN;
            case RESULTS_REJECTED -> MamDiagnostics.Reason.RESULT_REJECTED_BY_CLIENT;
        };
        page.recovery.trace.deadline(page.diagnosticReason, Math.max(1, page.ioAttempt), deadline.admitted(),
                deadline.processing(), deadline.localMillis(), deadline.networkMillis(),
                deadline.processing() > 0 ? page.localWork : MamDiagnostics.LocalWork.NONE);
        if (!transportEnded && !page.recoveryPreview && deadline.processing() == 0
                && retryRecoveryPage(page, false)) return;
        finishTerminalQuery(page, false);
    }

    private void cancelRecoveryIq(Query page) {
        if (page.recovery != null && page.recoveryIq != null) {
            if (page.writeDeadline != null) page.writeDeadline.cancel(false);
            page.recovery.connection.cancelMamRecoveryIq(page.recoveryIq);
        }
    }

    private boolean retryRecoveryPage(Query page, boolean retryFailedPage) {
        return retryRecoveryPage(page, retryFailedPage, false);
    }

    private boolean retryRecoveryPage(Query page, boolean retryFailedPage, boolean correctionRetry) {
        final Recovery recovery = page.recovery;
        if (!isQueryActive(page) || !page.ownsRecoveryMembership() || !ownsRecoveryRetention(recovery)
                || !page.ownsCorrectionReplayPrivacy()
                || (!correctionRetry && recovery.retries >= RECOVERY_RETRY_LIMIT)) return false;
        final boolean durable = page.persistence.finishPage();
        if (!durable && (!retryFailedPage || page.persistence.hasInFlightWork())) return false;
        if (page.finTimeout != null) page.finTimeout.cancel(false);
        cancelRecoveryIq(page);
        final long delayMillis;
        if (correctionRetry) {
            recovery.trace.correctionRetry(page.reportReason());
            delayMillis = 2_000L;
        } else {
            final int attempt = ++recovery.retries;
            recovery.trace.retry(page.reportReason(), attempt);
            delayMillis = 2_000L * attempt;
        }
        if (installFinTimeout(page, mXmppConnectionService.scheduleMamRecoveryTask(() -> {
            if (!isQueryActive(page)) return;
            final var current = page.currentRecoveryMarker();
            if (!page.ownsRecoveryMembership() || !ownsRecoveryRetention(recovery) || current == null
                    || !page.ownsCorrectionReplayPrivacy()
                    || !java.util.Objects.equals(recovery.marker.encoded(), current.encoded())
                    || !java.util.Objects.equals(recovery.marker.clear(), current.clear())) {
                page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
                finishTerminalQuery(page, false);
                return;
            }
            if (page.isGapCursorLookup()) {
                startGapCursorLookupPage(page, page.reference, true);
            } else if (page.corrections instanceof CorrectionLookup lookup) {
                queryCorrectionEvidence(page, lookup, page.pagingOrder, page.reference, true);
            } else {
                continueRecovery(page, page.reference, true);
            }
        }, delayMillis))) return true;
        page.diagnosticReason = MamDiagnostics.Reason.SCHEDULER_REJECTED;
        return false;
    }

    private void finishTerminalQuery(final Query query, final boolean done) {
        finishTerminalQuery(query, done, false);
    }

    private void finishTerminalQuery(final Query query, final boolean done, final boolean complete) {
        final boolean identityOwned = query.identityRepair && query.ownsIdentityRepair();
        if (query.recovery != null && !complete) query.updateCorrectionsWaitingForOriginal();
        query.deferredClosed = true;
        final boolean stopping = mXmppConnectionService.isShuttingDown()
                || query.diagnosticReason == MamDiagnostics.Reason.SCHEDULER_REJECTED;
        final boolean locallyDurable = query.persistence.finishPage();
        cancelRecoveryIq(query);
        if (query.recovery != null && !locallyDurable) query.noteBarrierFailure();
        if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) {
            query.scopeSummary("TERMINAL", locallyDurable);
        }
        if (!stopping && query.recoveryPreview && !query.recovery.untrustedWindow
                && !query.persistence.hasInFlightWork() && query.deferredPreviewIds.isEmpty()
                && query.diagnosticReason != MamDiagnostics.Reason.CANCEL
                && query.diagnosticReason != MamDiagnostics.Reason.RECONNECT
                && query.diagnosticReason != MamDiagnostics.Reason.CHECKPOINT
                && query.diagnosticReason != MamDiagnostics.Reason.OWNER_CHANGED
                && query.diagnosticReason != MamDiagnostics.Reason.RETENTION_CHANGED
                && (query.recoveryWritten || query.recoveryIq == null)
                && query.reportReason() != MamDiagnostics.Reason.OMEMO_VAULT
                && query.reportReason() != MamDiagnostics.Reason.OMEMO_PERSISTENCE
                && query.reportReason() != MamDiagnostics.Reason.SCS_UNAVAILABLE) {
            // A speculative newest page can contain an edit whose original is still missing.
            // Its barrier never becomes the barrier of the chronological recovery.
            query.traceMucQueryResult(locallyDurable);
            query.recovery.trace.previewStop(query.reportReason());
            mXmppConnectionService.dispatchMucJoinCatchup(() -> continueRecovery(query, query.recovery.progress.after()));
            return;
        }
        if (locallyDurable) UiPerformanceDiagnostics.point(UiPerformanceDiagnostics.MAM_READY, UiPerformanceDiagnostics.MAM_PAGE);
        if (!locallyDurable) query.actionResult = nonDurableAction(query);
        else if (query.actionResult == null && !complete
                && query.diagnosticReason != MamDiagnostics.Reason.CAP)
            query.actionResult = XmppConnectionService.HistoryActionResult.SERVER_ERROR;
        else if (query.actionResult == null && done)
            query.actionResult = XmppConnectionService.HistoryActionResult.HISTORY_EXHAUSTED;
        synchronized (this.queries) {
            if (!this.queries.remove(query)) return; // stale timeout/error owns no completion
        }
        if (query.finTimeout != null) query.finTimeout.cancel(false);
        synchronized (this.pendingQueries) { this.pendingQueries.remove(query); }
        if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()
                && (query.actionResult == HistoryActionResult.PERSISTENCE_FAILURE
                    || query.diagnosticReason == MamDiagnostics.Reason.CHECKPOINT)) {
            query.scopeTrace().scopeFailure(query.scopePageId, query.ioAttempt == 0 ? 1 : query.ioAttempt,
                    query.actionResult, query.reportReason(), query.diagnosticReason,
                    String.valueOf(query.persistence.failure()), locallyDurable,
                    query.isDeferredHistoryPage(), query.identityRepair);
        }
        if (query.identityRepair) {
            final boolean accepted = complete && locallyDurable && !stopping && identityOwned && query.ownsIdentityScope();
            MamDiagnostics.identityRepair(query.identityTarget == null ? 0 : 1, query.pageResultCount,
                    query.deferredResolved, accepted);
            query.diagnostics.end(query.reportReason());
            if (!mXmppConnectionService.isShuttingDown()) {
                mXmppConnectionService.updateConversationUi();
                mXmppConnectionService.onMucHistoryQueryFinished(query.conversation);
            }
            if (query.identityCompletion != null) {
                final var outcome = accepted && query.deferredResolved > 0
                        && !mXmppConnectionService.hasUnresolvedMamIdentity(query.conversation)
                        ? HistoryActionResult.RECOVERY_COMPLETED
                        : identityOwned && query.actionResult == HistoryActionResult.NO_ANCHOR
                            ? HistoryActionResult.NO_ANCHOR : HistoryActionResult.RECOVERY_INCOMPLETE;
                query.identityCompletion.accept(outcome);
            }
            return;
        }
        if (stopping || mXmppConnectionService.isShuttingDown()) {
            finishStoppedQuery(query);
            return;
        }
        query.traceMucQueryResult(locallyDurable);
        if (query.recovery != null) {
            final boolean blockedByGap = complete && !query.recovery.reconnectGap
                    && query.conversation.getMucReconnectGap() != null;
            final var reason = blockedByGap ? MamDiagnostics.Reason.OLDER_RANGE_COVERED : query.reportReason();
            query.traceDeferredArchive(false, complete && locallyDurable && !blockedByGap && !query.recovery.clockClipped);
            query.recovery.trace.stop(reason, complete && locallyDurable && !blockedByGap && !query.recovery.clockClipped,
                    blockedByGap || reason == query.diagnosticReason || query.diagnosticReason == MamDiagnostics.Reason.ERROR
                            ? null : query.diagnosticReason);
        }
        try {
            if (query.boundedResults == null || query.ownsBoundedWindow()) {
                publishQuery(query, done && locallyDurable, true);
            } else {
                query.actionResult = HistoryActionResult.RECOVERY_INCOMPLETE;
                query.callback(false, true);
            }
        } finally {
            query.diagnostics.end(query.reportReason());
            final var notificationBatch = query.takeNotificationCandidates();
            if (complete && locallyDurable && query.diagnosticReason == MamDiagnostics.Reason.COMPLETE) {
                mXmppConnectionService.getNotificationService().publishMamNotifications(
                        notificationBatch, query.notificationDelivery == MamNotificationDelivery.FORWARD_UNSEEN,
                        query.notificationGeneration);
            }
            if (query.isCatchup() && !query.isGapCursorLookup() && query.getActualMessageCount() > 0) {
                mXmppConnectionService
                        .getNotificationService()
                        .finishArchiveBacklog(query.getAccount());
            }
            final CatchupCompletion completed = query.mucCatchupCompleted;
            query.mucCatchupCompleted = null;
            if (completed != null) completed.accept(complete && locallyDurable,
                    complete && done && query.getPagingOrder() == PagingOrder.REVERSE);
            if (query.recovery != null) {
                final var result = complete && locallyDurable
                        ? query.recovery.clockClipped
                            ? XmppConnectionService.HistoryActionResult.RECOVERY_WINDOW_COVERED
                            : XmppConnectionService.HistoryActionResult.RECOVERY_COMPLETED
                        : (!locallyDurable || query.diagnosticReason == MamDiagnostics.Reason.CHECKPOINT)
                            ? nonDurableAction(query)
                            : query.advancedCursorStop && locallyDurable
                                ? XmppConnectionService.HistoryActionResult.RECOVERY_ADVANCED
                                : XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE;
                if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) {
                    query.scopeEvent(result == HistoryActionResult.PERSISTENCE_FAILURE,
                            "event=MAM_ACTION_RESULT source=RECOVERY_COMPLETION result=" + result);
                }
                query.recovery.completed.accept(result);
            }
            final Conversation conversation = query.getConversation();
            if (conversation != null && conversation.getMode() == Conversation.MODE_MULTI) {
                mXmppConnectionService.onMucHistoryQueryFinished(conversation);
            }
            final Query following = query.followingRange;
            query.followingRange = null;
            if (following != null) {
                if (query.diagnosticReason == MamDiagnostics.Reason.CANCEL
                        || query.diagnosticReason == MamDiagnostics.Reason.RECONNECT) {
                    following.diagnosticReason = query.diagnosticReason;
                    finishTerminalQuery(following, false);
                } else {
                    execute(following);
                }
            }
            processPostponed(query);
        }
    }

    private void finishStoppedQuery(final Query query) {
        if (mXmppConnectionService.isShuttingDown()) query.diagnosticReason = MamDiagnostics.Reason.SERVICE_SHUTDOWN;
        query.recoveryFin.set(true);
        query.traceMucQueryResult(false);
        query.actionResult = XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE;
        query.takeNotificationCandidates();
        final var reason = query.reportReason();
        query.diagnostics.end(reason);
        if (query.recovery != null) query.recovery.trace.stop(reason, false,
                reason == query.diagnosticReason ? null : query.diagnosticReason);
        try {
            query.callback(false, true);
        } finally {
            final CatchupCompletion completed = query.mucCatchupCompleted;
            query.mucCatchupCompleted = null;
            if (completed != null) completed.accept(false, false);
            if (query.recovery != null) {
                query.recovery.completed.accept(XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE);
            }
            final Query following = query.followingRange;
            query.followingRange = null;
            if (following != null) {
                following.diagnosticReason = query.diagnosticReason;
                finishTerminalQuery(following, false);
            }
        }
    }

    private void retryQueryWithoutReference(final Query query) {
        if (!query.persistence.finishPage()) {
            finishTerminalQuery(query, false);
            return;
        }
        final Query retry = query.retryWithoutReference();
        if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) {
            query.scopeEvent(true, "event=MAM_SCOPE_TRANSITION kind=CURSOR_FALLBACK next_page=" + retry.scopePageId);
        }
        if (query.boundedResults != null) {
            retry.boundedResults = new MamRecoveryPage();
            retry.start = query.start;
            retry.deferredHistory = query.deferredHistory;
            retry.deferredConnection = query.deferredConnection;
            retry.deferredGeneration = query.deferredGeneration;
            retry.boundedCursors = query.boundedCursors;
            retry.boundedPage = query.boundedPage;
            retry.mucQueryTrace = query.mucQueryTrace;
            retry.ioAttempt = Math.max(1, query.ioAttempt) + 1;
        }
        retry.diagnostics = query.diagnostics.retry();
        synchronized (this.queries) {
            if (mXmppConnectionService.isShuttingDown() || !this.queries.remove(query)) return;
            retry.mucCatchupCompleted = query.mucCatchupCompleted;
            query.mucCatchupCompleted = null;
            retry.followingRange = query.followingRange;
            query.followingRange = null;
            this.queries.add(retry);
        }
        query.diagnostics.end(MamDiagnostics.Reason.FALLBACK);
        retry.diagnostics.event(MamDiagnostics.Event.RETRY);
        Log.d(
                Config.LOGTAG,
                query.getAccount().getJid().asBareJid()
                        + ": MAM RSM cursor was not found; retrying from timestamp "
                        + AbstractGenerator.getTimestamp(retry.getFallbackStart()));
        this.execute(retry);
    }

    private void publishQuery(final Query query, final boolean done, final boolean terminal) {
        final long __uiSource = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.MAM_PAGE);
        try {
        final long publicationStarted = query.diagnostics.begin();
        try {
        final Conversation conversation = query.getConversation();
        if (conversation != null) {
            if ((query.recovery == null ? query.getActualMessageCount() : query.getActualInThisQuery()) > 0) {
                conversation.sort();
            }
            if (query.deferredHistory == null && (query.recovery == null || done)) {
                conversation.setHasMessagesLeftOnServer(!done
                        || mXmppConnectionService.hasPendingMucCatchup(conversation));
            }
            final var displayState = conversation.getDisplayState();
            if (displayState != null) {
                mXmppConnectionService.markReadUpToStanzaId(conversation, displayState);
            }
            if (query.isDurableMucRecovery()) mXmppConnectionService.updateUnreadCountBadge();
        } else {
            for (final Conversation tmp : this.mXmppConnectionService.getConversations()) {
                if (tmp.getAccount() == query.getAccount()) {
                    if (query.getActualMessageCount() > 0) {
                        tmp.sort();
                    }
                    final var displayState = tmp.getDisplayState();
                    if (displayState != null) {
                        mXmppConnectionService.markReadUpToStanzaId(tmp, displayState);
                    }
                }
            }
        }
        if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) {
            query.scopeEvent(false, "event=MAM_UI_PUBLICATION terminal=" + terminal + " done=" + done
                    + " visible_new=" + query.visibleInThisQuery + " callback=" + query.hasCallback());
        }
        if (query.hasCallback()) {
            query.callback(done, terminal);
        } else {
            this.mXmppConnectionService.updateConversationUi();
        }
        } finally {
            query.diagnostics.dispatched(publicationStarted);
        }

        } finally { UiPerformanceDiagnostics.popSource(__uiSource); }
    }

    public boolean inCatchup(Account account) {
        synchronized (this.queries) {
            for (Query query : queries) {
                if (query.account == account && query.isCatchup() && query.getWith() == null) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isCatchupInProgress(Conversation conversation) {
        synchronized (this.queries) {
            for (Query query : queries) {
                if (query.account == conversation.getAccount() && query.isCatchup()) {
                    final Jid with = query.getWith() == null ? null : query.getWith().asBareJid();
                    if ((conversation.getMode() == Conversational.MODE_SINGLE && with == null) || (conversation.getJid().asBareJid().equals(with))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    boolean queryInProgress(Conversation conversation, XmppConnectionService.OnMoreMessagesLoaded callback) {
        synchronized (this.queries) {
            for (Query query : queries) {
                if (query.conversation == conversation) {
                    if (!query.hasCallback() && callback != null) {
                        query.setCallback(callback);
                    }
                    return true;
                }
            }
            return false;
        }
    }

    public boolean queryInProgress(Conversation conversation) {
        return queryInProgress(conversation, null);
    }

    public void processFinLegacy(Element fin, Account source, Jid from, boolean ownsInboundStream) {
        Query query = findQuery(fin.getAttribute("queryid"));
        if (query != null && query.isLegacy() && query.admitsRecoveryEnvelope(source, from, ownsInboundStream, true)) {
            query.observeTransport(MamDiagnostics.Transport.IQ_FIN);
            processFin(query, fin);
        }
    }

    private void processFin(Query query, Element fin) {
        if (mXmppConnectionService.isShuttingDown()) return;
        if (eu.siacs.conversations.BuildConfig.DEBUG && query.muc()) query.scopeFin(fin);
        query.diagnostics.fin();
        if (query.recovery != null) {
            processRecoveryFin(query, fin);
            return;
        }
        if (query.boundedResults != null && !query.recoveryFin.compareAndSet(false, true)) return;
        final String finQueryId = fin.getAttribute("queryid");
        if (finQueryId != null && !query.getQueryId().equals(finQueryId)) {
            query.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(query, false);
            return;
        }
        if (!query.persistence.finishPage()) {
            if (query.boundedResults != null) query.noteBarrierFailure();
            finishTerminalQuery(query, false);
            return;
        }
        boolean complete = fin.getAttributeAsBoolean("complete");
        if (query.boundedResults != null && (!validFinBoolean(fin.getAttribute("complete"))
                || !validFinBoolean(fin.getAttribute("stable")))) {
            query.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(query, false);
            return;
        }
        final boolean unstable = "false".equals(fin.getAttribute("stable"))
                || "0".equals(fin.getAttribute("stable"));
        if (query.identityRepair) {
            processIdentityRepairFin(query, fin, complete, unstable);
            return;
        }
        if (!complete && query.pageResultCount == 0 && !(unstable && query.boundedResults != null)) {
            query.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(query, false);
            return;
        }
        Element set = fin.findChild("set", "http://jabber.org/protocol/rsm");
        Element last = set == null ? null : set.findChild("last");
        String count = set == null ? null : set.findChildContent("count");
        Element first = set == null ? null : set.findChild("first");
        if (query.deferredHistory != null) {
            processDeferredHistoryFin(query, fin, complete, first, last);
            return;
        }
        if (query.boundedResults != null) {
            processBoundedMucFin(query, complete, unstable, first, last);
            return;
        }
        Element relevant = query.getPagingOrder() == PagingOrder.NORMAL ? last : first;
        if ((first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || (!complete && relevant != null && relevant.getContent().equals(query.getReference()))) {
            finishTerminalQuery(query, false);
            return;
        }
        boolean abort =
                (!query.isCatchup()
                                && query.getTotalCount() >= query.getRequestedPageSize())
                        || query.getTotalCount() >= Config.MAM_MAX_MESSAGES;
        if (query.getConversation() != null && query.getPagingOrder() == PagingOrder.REVERSE) {
            query.getConversation().setFirstMamReference(first == null ? null : first.getContent(), query.version.namespace);
        }
        if (complete || relevant == null || abort) {
            boolean done;
            if (query.isCatchup()) {
                // A forward catch-up being complete says nothing about older archive history.
                done = false;
            } else if (complete) {
                // XEP-0313: complete='true' is authoritative. RSM <count/> is optional and must
                // not be required to decide that paging has reached the end of this query.
                done = true;
            } else {
                done = false; // Only authoritative complete proves exhaustion of this range.
            }
            query.diagnosticReason = complete ? MamDiagnostics.Reason.COMPLETE
                    : abort ? MamDiagnostics.Reason.CAP : MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(query, done, complete);

            Log.d(
                    Config.LOGTAG,
                    query.getAccount().getJid().asBareJid()
                            + ": finished mam after "
                            + query.getTotalCount()
                            + "("
                            + query.getActualMessageCount()
                            + ") messages. messages left="
                            + !done
                            + " count="
                            + count);
        } else {
            final Query nextQuery;
            if (query.getPagingOrder() == PagingOrder.NORMAL) {
                nextQuery = query.next(last == null ? null : last.getContent());
            } else {
                nextQuery = query.prev(first == null ? null : first.getContent());
            }
            nextQuery.diagnostics = query.diagnostics.next();
            synchronized (this.queries) {
                if (mXmppConnectionService.isShuttingDown() || !this.queries.remove(query)) return;
                nextQuery.mucCatchupCompleted = query.mucCatchupCompleted;
                query.mucCatchupCompleted = null;
                nextQuery.followingRange = query.followingRange;
                query.followingRange = null;
                this.queries.add(nextQuery);
            }
            if (query.finTimeout != null) query.finTimeout.cancel(false);
            // Ownership transfers before callbacks/transport; no external call holds the registry
            // lock, and a reentrant response can never find an unregistered next page.
            try {
                UiPerformanceDiagnostics.point(UiPerformanceDiagnostics.MAM_READY, UiPerformanceDiagnostics.MAM_PAGE);
                this.publishQuery(query, false, false);
                query.diagnostics.end(MamDiagnostics.Reason.NEXT);
            } finally {
                this.execute(nextQuery);
            }
        }
    }

    private void processIdentityRepairFin(Query page, Element fin, boolean complete, boolean unstable) {
        if (unstable || !page.ownsIdentityRepair()) {
            page.diagnosticReason = unstable ? MamDiagnostics.Reason.UNSTABLE : MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        if (!page.identityById) {
            final Element set = fin.findChild("set", "http://jabber.org/protocol/rsm");
            final String before = set == null ? null : set.findChildContent("first");
            final String last = set == null ? null : set.findChildContent("last");
            if (!page.boundedResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                    before, last, complete, page.reference) || page.boundedResults.containsCursor(page.boundedCursors)) {
                page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
                finishTerminalQuery(page, false);
                return;
            }
            if (!complete && !page.identityTargetSeen) {
                advanceIdentityScan(page, before);
                return;
            }
        }
        clearIdentityScan(page);
        page.diagnosticReason = MamDiagnostics.Reason.COMPLETE;
        finishTerminalQuery(page, false, !page.identityById || complete);
    }

    private void clearIdentityScan(Query page) {
        synchronized (queries) {
            if (queries.contains(page)) identityScans.remove(page.conversation);
        }
    }

    private void advanceIdentityScan(Query page, String before) {
        final boolean capped = page.boundedPage >= MAX_IDENTITY_PAGES_PER_REPAIR;
        final Query next = capped ? null : page.prev(before);
        if (next != null) {
            next.identityRepair = true;
            next.identityCompletion = page.identityCompletion;
            next.identityTarget = page.identityTarget;
            next.identityFloor = page.identityFloor;
            next.start = page.start;
            next.boundedResults = new MamRecoveryPage();
            next.boundedCursors = new HashSet<>(page.boundedCursors);
            next.boundedCursors.add(before);
            next.boundedPage = page.boundedPage + 1;
            next.diagnostics = page.diagnostics.next();
        }
        final boolean ownsPage;
        synchronized (queries) {
            if (!queries.contains(page)) return;
            ownsPage = page.ownsIdentityRepair();
            if (ownsPage) {
                identityScans.put(page.conversation, new IdentityScan(page.identityTarget, before, page.boundedConnection,
                        page.boundedGeneration, page.membershipGeneration, page.boundedPrivacy, page.boundedClearAt,
                        page.boundedClearReference));
                if (next != null) {
                    queries.remove(page);
                    queries.add(next);
                }
            }
        }
        if (!ownsPage) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
        } else if (next == null) {
            page.diagnosticReason = MamDiagnostics.Reason.CAP;
            finishTerminalQuery(page, false);
        } else {
            page.deferredClosed = true;
            page.diagnostics.end(MamDiagnostics.Reason.NEXT);
            execute(next);
        }
    }

    private void processDeferredHistoryFin(Query page, Element fin, boolean complete, Element first, Element last) {
        final String after = last == null ? null : last.getContent();
        final String stable = fin.getAttribute("stable");
        if (!page.ownsDeferredHistory() || "false".equals(stable) || "0".equals(stable)
                || (first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || !page.boundedResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                        first == null ? null : first.getContent(), after, complete, page.reference)
                || (!complete && page.deferredHistory.rejected()
                        && page.version.namespace.equals(page.deferredHistory.namespace())
                        && Objects.equals(after, page.deferredHistory.after()))) {
            page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(page, false);
            return;
        }
        final var replacement = complete ? null
                : page.deferredHistory.withCursor(page.version.namespace, page.start, after, false);
        final var segment = archiveSegment(page, first == null ? null : first.getContent(), after,
                page.mucRetention.seconds());
        writeDeferredHistory(page, replacement, segment, () -> {
            page.diagnosticReason = complete ? MamDiagnostics.Reason.COMPLETE : MamDiagnostics.Reason.CAP;
            // Exhaustion of the selected interval leaves the normal reverse archive open.
            finishTerminalQuery(page, false, true);
        });
    }

    private void rejectDeferredCursor(Query page) {
        if (!page.recoveryFin.compareAndSet(false, true)) return;
        if (!page.persistence.finishPage()) {
            finishTerminalQuery(page, false);
            return;
        }
        final var rejected = page.deferredHistory.withCursor(page.version.namespace,
                page.deferredHistory.cursorFloor(), page.reference, true);
        writeDeferredHistory(page, rejected, null, () -> {
            page.deferredHistory = rejected;
            retryQueryWithoutReference(page);
        });
    }

    private void writeDeferredHistory(Query page, MucDeferredHistory replacement, MamArchiveSegment segment,
            Runnable onDurable) {
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            boolean written = false;
            String writeState = "NOT_ATTEMPTED";
            if (isQueryActive(page) && page.ownsDeferredHistory()) {
                try {
                    written = page.conversation.replaceMucDeferredHistory(page.deferredHistory, replacement, segment,
                            write -> mXmppConnectionService.writeMucRecoveryAnchorRow(write.requireAdmission(
                                    page::ownsDeferredHistory)));
                    writeState = written ? "COMMITTED" : "REJECTED";
                } catch (RuntimeException failed) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) writeState = "EXCEPTION:" + failed.getClass().getSimpleName();
                    // The preceding cursor remains authoritative.
                }
            }
            final boolean durable = written;
            final String checkpointState = writeState;
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("DEFERRED", checkpointState + ":STALE", false);
                    return;
                }
                if (durable && page.ownsBoundedWindow()) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("DEFERRED", checkpointState, true);
                    if (segment != null) logArchiveCoverage(page);
                    onDurable.run();
                } else {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("DEFERRED", checkpointState, false);
                    page.diagnosticReason = MamDiagnostics.Reason.CHECKPOINT;
                    page.actionResult = XmppConnectionService.HistoryActionResult.PERSISTENCE_FAILURE;
                    finishTerminalQuery(page, false);
                }
            });
        });
    }

    private static boolean validFinBoolean(String value) {
        return value == null || Set.of("true", "false", "1", "0").contains(value);
    }

    private static MamArchiveSegment archiveSegment(Query page, String first, String last, long retention) {
        if (first == null || last == null) return null;
        final boolean reverse = page.pagingOrder == PagingOrder.REVERSE;
        return new MamArchiveSegment(page.version.namespace, retention, page.start, page.end,
                reverse ? null : page.reference, first, last, reverse ? page.reference : null);
    }

    private void processBoundedMucFin(final Query page, final boolean complete, final boolean unstable,
                                     final Element first, final Element last) {
        if (!page.ownsBoundedWindow()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        final String before = first == null ? null : first.getContent();
        final String end = last == null ? null : last.getContent();
        if (!unstable && ((first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || !page.boundedResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                        before, end, complete, page.reference)
                || page.boundedResults.containsCursor(page.boundedCursors)
                || (before != null && before.equals(page.rejectedManualCursor)))) {
            page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(page, false);
            return;
        }
        if (unstable && page.unstableRetry) {
            page.diagnosticReason = MamDiagnostics.Reason.UNSTABLE;
            finishTerminalQuery(page, false);
            return;
        }
        if (!unstable && page.manualPageState != null) {
            final String boundary = before == null ? page.reference : before;
            final var segment = archiveSegment(page, before, end, page.manualRetention);
            final boolean finishBootstrap = page.bootstrapMarker != null && !continueBoundedHistory(page, complete);
            writeManualPage(page, boundary, false, complete, segment, finishBootstrap,
                    () -> advanceBoundedMucPage(page, complete, false, before));
        } else {
            advanceBoundedMucPage(page, complete, unstable, before);
        }
    }

    private void rejectManualCursor(Query page) {
        if (!page.recoveryFin.compareAndSet(false, true)) return;
        if (!page.persistence.finishPage()) {
            finishTerminalQuery(page, false);
            return;
        }
        writeManualPage(page, page.reference, true, false, null, false, () -> {
            page.rejectedManualCursor = page.reference;
            if (page.canRetryWithoutReference()) {
                retryQueryWithoutReference(page);
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                finishTerminalQuery(page, false);
            }
        });
    }

    private void writeManualPage(Query page, String before, boolean rejected, boolean exhausted,
            MamArchiveSegment segment, boolean finishBootstrap, Runnable next) {
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            boolean written = false;
            String writeState = "NOT_ATTEMPTED";
            if (isQueryActive(page) && ownsManualWrite(page)) {
                try {
                    written = page.conversation.writeMucManualPage(page.manualPageState, page.version.namespace,
                            page.start, page.end, page.manualRetention, before, rejected, exhausted,
                            segment, page.bootstrapMarker, finishBootstrap, write ->
                                    mXmppConnectionService.writeMucRecoveryAnchorRow((segment != null || finishBootstrap
                                            ? write.requireNoMamCorrectionObligations(Math.max(
                                                    page.boundedClearAt, page.getMucRetentionFloor())) : write)
                                            .requireAdmission(() -> ownsManualWrite(page))));
                    writeState = written ? "COMMITTED" : "REJECTED";
                } catch (RuntimeException failed) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) writeState = "EXCEPTION:" + failed.getClass().getSimpleName();
                    // The preceding cursor remains authoritative.
                }
            }
            final boolean durable = written;
            final String checkpointState = writeState;
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("MANUAL", checkpointState + ":STALE", false);
                    return;
                }
                if (durable && ownsManualWrite(page)) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("MANUAL", checkpointState, true);
                    page.manualPageState = page.conversation.getMucManualPageState();
                    if (segment != null || finishBootstrap) logArchiveCoverage(page);
                    next.run();
                } else {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("MANUAL", checkpointState, false);
                    page.diagnosticReason = MamDiagnostics.Reason.CHECKPOINT;
                    page.actionResult = HistoryActionResult.PERSISTENCE_FAILURE;
                    finishTerminalQuery(page, false);
                }
            });
        });
    }

    private boolean ownsManualWrite(Query page) {
        return page.ownsManualWrite()
                && page.manualRetention == mXmppConnectionService.getAutomaticMessageDeletionSeconds();
    }

    private static boolean continueBoundedHistory(Query page, boolean complete) {
        return !complete && page.visibleInThisQuery == 0 && page.boundedPage < MAX_BOUNDED_MUC_PAGES;
    }

    private void logArchiveCoverage(Query page) {
        if (!eu.siacs.conversations.BuildConfig.DEBUG) return;
        MamDiagnostics.archiveCoverage(page.conversation.mucArchiveSegmentCount(),
                page.conversation.getMucRecoveryState() != null, page.conversation.getMucReconnectGap() != null,
                page.conversation.getMucDeferredHistory().size(), page.conversation.getUnavailableDeferredMamArchiveCount());
    }

    private void advanceBoundedMucPage(Query page, boolean complete, boolean unstable, String before) {
        if (!page.ownsBoundedWindow()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        final boolean continueOlder = continueBoundedHistory(page, complete);
        final Query next = unstable ? page.prev(page.reference) : continueOlder ? page.prev(before) : null;
        if (next != null) {
            next.start = page.start; // Retain the original history/retention window.
            next.cursorFallbackAttempted = page.cursorFallbackAttempted || (!unstable && page.manualPageState == null);
            next.unstableRetry = unstable;
            if (unstable || page.manualPageState != null) next.cursorFallbackEnd = page.cursorFallbackEnd;
            next.boundedResults = new MamRecoveryPage();
            next.boundedCursors = new HashSet<>(page.boundedCursors);
            if (page.reference != null) next.boundedCursors.add(page.reference);
            next.boundedPage = page.boundedPage + (unstable ? 0 : 1);
            next.mucQueryTrace = page.mucQueryTrace;
            next.ioAttempt = Math.max(1, page.ioAttempt) + 1;
            next.diagnostics = page.diagnostics.next();
        }
        synchronized (queries) {
            if (mXmppConnectionService.isShuttingDown() || !queries.contains(page)) return;
            if (!unstable && before != null) page.conversation.setFirstMamReference(before, page.version.namespace);
            if (next != null) {
                queries.remove(page);
                next.callback = page.callback;
                next.mucCatchupCompleted = page.mucCatchupCompleted;
                page.mucCatchupCompleted = null;
                queries.add(next);
            }
        }
        if (next == null) {
            page.diagnosticReason = complete ? MamDiagnostics.Reason.COMPLETE : MamDiagnostics.Reason.CAP;
            finishTerminalQuery(page, complete, true);
        } else {
            if (page.finTimeout != null) page.finTimeout.cancel(false);
            page.diagnosticReason = unstable ? MamDiagnostics.Reason.UNSTABLE : MamDiagnostics.Reason.NEXT;
            page.traceMucQueryResult(true);
            page.diagnostics.end(page.diagnosticReason);
            try {
                if (unstable && page.ownsBoundedWindow()) publishQuery(page, false, false);
            } finally {
                execute(next);
            }
        }
    }

    private void processRecoveryFin(final Query page, final Element fin) {
        if (!page.ownsRecoveryMembership()) {
            stopRecoveryBeforeFin(page, MamDiagnostics.Reason.OWNER_CHANGED);
            return;
        }
        if (!page.recoveryFin.compareAndSet(false, true) || !isQueryActive(page)) return;
        if (!ownsRecoveryRetention(page.recovery)) {
            page.diagnosticReason = MamDiagnostics.Reason.RETENTION_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        if (page.finTimeout != null) page.finTimeout.cancel(false);
        final String finQueryId = fin.getAttribute("queryid");
        final boolean durable = page.persistence.finishPage();
        // Both gap and ordinary previews can persist replay obligations, after validating FIN.
        // The preview never supplies a pagination cursor or evidence of covered contents.
        final boolean replayFiltered = !durable && page.recoveryPreview && !page.isGapCursorLookup()
                && page.resultFailure == MamDiagnostics.Reason.RECENT_FILTERED
                && page.persistence.onlyDeferredPreview();
        final var dependencies = page.retryableCorrectionDependencies();
        final var lookup = page.corrections instanceof CorrectionLookup value ? value : null;
        final boolean retryCorrection = !durable && dependencies != null;
        if (!durable && !replayFiltered && !retryCorrection) {
            page.noteBarrierFailure();
            if (!page.recoveryPreview && !page.isGapCursorLookup()
                    && (page.resultFailure == MamDiagnostics.Reason.SCS_UNAVAILABLE
                    || page.resultFailure == MamDiagnostics.Reason.SCS_STORE_UNRESOLVED)
                    && retryRecoveryPage(page, true)) return;
            finishTerminalQuery(page, false);
            return;
        }
        final String stable = fin.getAttribute("stable");
        if (stable != null && !"true".equals(stable) && !"1".equals(stable)) {
            page.diagnosticReason = MamDiagnostics.Reason.UNSTABLE;
            finishTerminalQuery(page, false);
            return;
        }
        final String completion = fin.getAttribute("complete");
        final boolean complete = "true".equals(completion) || "1".equals(completion);
        final Element set = fin.findChild("set", "http://jabber.org/protocol/rsm");
        final Element first = set == null ? null : set.findChild("first");
        final Element last = set == null ? null : set.findChild("last");
        if ((!complete && completion != null && !"false".equals(completion) && !"0".equals(completion))
                || (finQueryId != null && !page.getQueryId().equals(finQueryId)) || page.end != 0
                || (page.recoveryPreview && (page.pagingOrder != PagingOrder.REVERSE || page.reference != null
                    || page.start != Math.max(page.recovery.floor, page.recovery.deviceCutoff)))
                || (page.isGapCursorLookup() && (page.pagingOrder != PagingOrder.REVERSE
                    || page.start != page.recovery.gapLookupFloor))
                || (lookup != null && page.start != lookup.floor)
                || (!page.recoveryPreview && !page.isGapCursorLookup() && lookup == null
                    && (page.pagingOrder != PagingOrder.NORMAL || page.start != page.recovery.floor
                        || !Objects.equals(page.reference, page.recovery.expectedAfter)))
                || (first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || !page.recoveryResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                        first == null ? null : first.getContent(), last == null ? null : last.getContent(),
                        complete, page.reference)
                || (!page.recoveryPreview && page.recoveryResults.containsCursor(
                        lookup != null ? lookup.cursors
                                : page.isGapCursorLookup() ? page.recovery.gapLookupCursors : page.recovery.cursors))) {
            page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(page, false);
            return;
        }

        if (!page.recoveryPreview && !page.isGapCursorLookup()) {
            try {
                applyStoredCorrections(page);
            } catch (RuntimeException unavailable) {
                page.diagnosticReason = MamDiagnostics.Reason.EDIT_NOT_DURABLE;
                finishTerminalQuery(page, false);
                return;
            }
        }
        if (retryCorrection) {
            // Check the failed page's FIN before issuing a retry. Its barrier and cursor proof
            // are never reused, even if a later result has now supplied the dependency.
            if (dependencies.ready()) {
                page.corrections = page.replayCorrections(dependencies.replayPlan());
                if (retryRecoveryPage(page, true, true)) return;
            } else if (page.recovery.explicitRepair && dependencies.canLookUp()) {
                page.recovery.searchedCorrections.addAll(page.recovery.pendingCorrections.values());
                final var search = new CorrectionLookup(page, dependencies);
                queryCorrectionEvidence(page, search, PagingOrder.REVERSE, search.before, false);
                return;
            }
            finishTerminalQuery(page, false);
            return;
        }

        // Preserve evidence of an omitted UID on a valid FIN even if privacy changed after receipt.
        if (page.corrections instanceof CorrectionReplay replay && !replay.missing.isEmpty()) {
            if (page.recovery.explicitRepair && startStoredCorrectionLookup(page)) return;
            page.diagnosticReason = MamDiagnostics.Reason.EDIT_REPLAY_INCOMPLETE;
            page.noteRecoveryFailure(page.diagnosticReason);
            page.actionResult = HistoryActionResult.RECOVERY_INCOMPLETE;
            finishTerminalQuery(page, false);
            return;
        }
        if (!page.ownsCorrectionReplayPrivacy()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        if (lookup != null) {
            finishCorrectionLookupPage(page, lookup, complete, first, last);
            return;
        }
        if (!page.recoveryPreview && !page.isGapCursorLookup() && !page.recovery.pendingCorrections.isEmpty()) {
            if (page.recovery.explicitRepair && startStoredCorrectionLookup(page)) return;
            page.diagnosticReason = MamDiagnostics.Reason.EDIT_REPLAY_INCOMPLETE;
            page.noteRecoveryFailure(page.diagnosticReason);
            page.actionResult = HistoryActionResult.RECOVERY_INCOMPLETE;
            finishTerminalQuery(page, false);
            return;
        }

        if (replayFiltered) {
            final Recovery recovery = page.recovery;
            page.traceMucQueryResult(false);
            recovery.trace.previewStop(page.resultFailure);
            recovery.pendingPreview = Set.copyOf(page.deferredPreviewIds);
            boundReplayFloor(recovery, page.version.namespace);
            recovery.scanningFromFloor = recovery.untrustedWindow;
            final var previous = recovery.progress;
            // The previous forward cursor, if usable, is the start of the replay.
            // In cursor-only mode this preview has no usable anchor and the retained
            // archive floor is the only lower bound that can prove the whole gap.
            final String after = recovery.initialCursor;
            final var replay = new MucRecoveryProgress(after, true, previous.pages());
            writeRecoveryPage(page, replay, after, MamDiagnostics.Reason.PREVIEW_REPLAY);
            return;
        }

        if (page.isGapCursorLookup()) {
            if (page.gapMatchedArchiveId != null) {
                final Recovery recovery = page.recovery;
                if (recovery.verifyingUnscopedAnchor) {
                    recovery.verifyingUnscopedAnchor = false;
                    recovery.clockClipped = false;
                    recovery.derivedFloor = false;
                    recovery.skipped = null;
                    recovery.floor = Math.max(0,
                            Math.max(recovery.marker.lastClear().getTimestamp(), recovery.retentionFloor));
                }
                writeRecoveryPage(page, new MucRecoveryProgress(page.gapMatchedArchiveId, false, 0),
                        page.gapMatchedArchiveId, MamDiagnostics.Reason.GAP_CURSOR_RESOLVED);
            } else if (!complete) {
                final String before = first == null ? null : first.getContent();
                if (before == null || page.recovery.rejectedCursors.contains(before)
                        || !page.recovery.gapLookupCursors.add(before)) {
                    page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
                    finishTerminalQuery(page, false);
                    return;
                }
                final int lookupLimit = page.recovery.reconnectGap
                        ? GAP_CURSOR_LOOKUP_MAX_PAGES : OLDER_ANCHOR_LOOKUP_MAX_PAGES;
                final boolean messageBudgetExhausted = !page.recovery.reconnectGap
                        && page.recovery.gapLookupMessages >= OLDER_ANCHOR_LOOKUP_MAX_MESSAGES;
                if (page.recovery.gapLookupPages < lookupLimit && !messageBudgetExhausted) {
                    writeGapCursorLookup(page, before, () -> startGapCursorLookupPage(page, before));
                } else if (page.recovery.reconnectGap) {
                    startGapContentRecovery(page, MamDiagnostics.Reason.CAP);
                } else {
                    // Older-anchor search budget exhausted: stop the reverse scan and recover the
                    // recent range forward instead of discarding the budget with no result. Bound
                    // the fallback to the automatic window using the device clock, so an unproven
                    // anchor can never walk the whole archive.
                    writeGapCursorLookup(page, null, () -> {
                        page.recovery.verifyingUnscopedAnchor = false;
                        page.recovery.floor = Math.max(page.recovery.floor,
                                mucAutomaticCutoff(System.currentTimeMillis()));
                        continueRecovery(page, null);
                    });
                }
            } else if (page.recovery.reconnectGap) {
                startGapContentRecovery(page, MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND);
            } else if (page.recovery.verifyingUnscopedAnchor && !page.recovery.untrustedWindow) {
                // Finishing a search is distinct from proving continuity from its missing anchor.
                writeGapCursorLookup(page, null, () -> {
                    page.recovery.verifyingUnscopedAnchor = false;
                    continueRecovery(page, null);
                });
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND;
                finishTerminalQuery(page, false);
            }
            return;
        }

        if (!page.recoveryPreview && !page.recovery.pendingPreview.isEmpty()) {
            page.recovery.pendingPreview = page.recoveryResults.remaining(page.recovery.pendingPreview);
            if (complete && !page.recovery.pendingPreview.isEmpty()) {
                if (page.recovery.healedLegacy && page.recovery.derivedFloor && page.recovery.scanningFromFloor) {
                    // A saved scan without any time bound recorded ids that this bounded scan may never
                    // see: they are older than the floor, which the deferred prefix already records, or
                    // no longer archived. Neither can be replayed by scanning further.
                    page.recovery.pendingPreview = Set.of();
                } else {
                    if (page.reference != null) {
                        // The suffix did not contain a known event. Keep the obligation
                        // and let a later pass recheck the prefix with a fresh cursor.
                        writeRecoveryPage(page, new MucRecoveryProgress(null, false, 0),
                                null, MamDiagnostics.Reason.PREVIEW_REPLAY_MISSING);
                    } else {
                        page.diagnosticReason = MamDiagnostics.Reason.PREVIEW_REPLAY_MISSING;
                        finishTerminalQuery(page, false);
                    }
                    return;
                }
            }
        }
        if (!page.recoveryPreview) {
            page.coveredSegment = archiveSegment(page, first == null ? null : first.getContent(),
                    last == null ? null : last.getContent(), page.recovery.retentionSeconds);
        }
        if (page.recovery.usesRangeFloorProgress()) {
            final var recovery = page.recovery;
            if (complete && recovery.pendingPreview.isEmpty() && (page.provesUntimedBootstrap()
                    || page.provesUntimedContinuity() || page.provesRangeFloor())) {
                writeRecoveryPage(page, null, null, recovery.gapContentRecovery
                        ? MamDiagnostics.Reason.GAP_DEGRADED_COVERAGE
                        : recovery.reconnectGap ? MamDiagnostics.Reason.GAP_COVERED : MamDiagnostics.Reason.COMPLETE);
            } else if (page.recoveryPreview || last == null) {
                page.diagnosticReason = MamDiagnostics.Reason.UNTRUSTED_WINDOW;
                finishTerminalQuery(page, false);
            } else {
                final String after = last.getContent();
                if (recovery.rejectedCursors.contains(after)) {
                    page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                    finishTerminalQuery(page, false);
                    return;
                }
                // The budget bounds this pass only; the cumulative pages() counter is durable proof,
                // not a budget. Yielding after confirmed progress resumes automatically with the
                // saved cursor instead of requiring a reconnect or manual retry.
                final boolean budgetYield = !complete && !recovery.gapContentRecovery
                        && recovery.cursorOnlyPages >= MAX_CURSOR_ONLY_RECOVERY_PAGES - 1;
                final boolean stop = complete || budgetYield;
                final var progress = new MucRecoveryProgress(after, false, recovery.progress.pages() + 1,
                        0, false, recovery.progress.rejectedAnchor());
                recovery.cursorOnlyPages++;
                page.advancedCursorStop = budgetYield;
                writeRecoveryPage(page, progress, stop ? null : after, MamDiagnostics.Reason.UNTRUSTED_WINDOW);
            }
            return;
        }
        final MucRecoveryProgress previous = page.recovery.progress;
        if (page.recoveryPreview) {
            writeRecoveryPage(page, new MucRecoveryProgress(previous.after(), true, previous.pages()),
                    previous.after(), MamDiagnostics.Reason.RECENT);
        } else if (complete) {
            final var reason = page.recovery.clockClipped ? MamDiagnostics.Reason.WINDOW_COVERED
                    : page.recovery.reconnectGap ? MamDiagnostics.Reason.GAP_COVERED : MamDiagnostics.Reason.COMPLETE;
            writeRecoveryPage(page, null, null, reason);
        } else {
            final String after = last.getContent();
            if (page.recovery.rejectedCursors.contains(after)) {
                page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                finishTerminalQuery(page, false);
                return;
            }
            writeRecoveryPage(page, new MucRecoveryProgress(after, previous.recent(), previous.pages() + 1),
                    after, MamDiagnostics.Reason.NEXT);
        }
    }

    private void rejectRecoveryCursor(final Query page) {
        final Recovery recovery = page.recovery;
        if (!isQueryActive(page) || !page.recoveryFin.compareAndSet(false, true)) return;
        if (page.recoveryPreview || page.reference == null
                || page.correctionReplayPlan() != null
                || page.pageResultCount != 0 || !page.persistence.canFallback() || !page.persistence.finishPage()) {
            page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
            finishTerminalQuery(page, false);
            return;
        }
        if (page.finTimeout != null) page.finTimeout.cancel(false);
        final String rejected = page.reference;
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            final BooleanSupplier ownsPage = () -> !page.deferredClosed
                    && page.ownsRecoveryMembership() && ownsRecoveryRetention(recovery);
            boolean written = false;
            try {
                if (isQueryActive(page) && ownsPage.getAsBoolean()) {
                    written = recovery.writer.write(recovery.marker, recovery.floor, page.correctionPolicyFloor(), page.version.namespace,
                            null, null, null, rejected, recovery.trace, ownsPage);
                }
            } catch (RuntimeException failed) {
                // The preceding checkpoint remains authoritative.
            }
            final var committed = page.currentRecoveryMarker();
            final boolean durable = written && committed != null
                    && committed.rejectedCursors(page.version.namespace).contains(rejected);
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) return;
                final var current = page.currentRecoveryMarker();
                if (!durable || !ownsPage.getAsBoolean() || current == null
                        || !Objects.equals(committed.encoded(), current.encoded())
                        || !Objects.equals(committed.clear(), current.clear())) {
                    page.diagnosticReason = MamDiagnostics.Reason.CHECKPOINT;
                    finishTerminalQuery(page, false);
                    return;
                }
                recovery.marker = committed;
                recovery.rejectedCursors.add(rejected);
                if (page.isGapCursorLookup()) {
                    final int lookupLimit = recovery.reconnectGap
                            ? GAP_CURSOR_LOOKUP_MAX_PAGES : OLDER_ANCHOR_LOOKUP_MAX_PAGES;
                    if (recovery.gapLookupPages < lookupLimit) startGapCursorLookupPage(page, null);
                    else if (recovery.reconnectGap) startGapContentRecovery(page, MamDiagnostics.Reason.CAP);
                    else finishTerminalQuery(page, false);
                } else {
                    resumeAfterRejectedRecoveryCursor(page);
                }
            });
        });
    }

    private void resumeAfterRejectedRecoveryCursor(Query page) {
        final Recovery recovery = page.recovery;
        final MucRecoveryProgress saved = recovery.progress;
        if (recovery.gapContentRecovery) {
            // A rejected forward cursor never sends this gap back to reverse discovery.
            recovery.cursors.clear();
            if (++recovery.cursorRestarts <= 1) {
                recovery.progress = new MucRecoveryProgress(null, false, 0);
                page.diagnosticReason = MamDiagnostics.Reason.FALLBACK;
                continueRecovery(page, null);
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                finishTerminalQuery(page, false);
            }
            return;
        }
        if (recovery.untrustedWindow) {
            final boolean rejectedAnchor = page.reference.equals(recovery.marker.anchor().getReference());
            final String alternate = recovery.reconnectGap
                    ? scopedCursor(recovery.marker.anchor(), page.version.namespace) : null;
            if (alternate != null && recovery.marker.anchor().getTimestamp() >= recovery.floor
                    && !recovery.rejectedCursors.contains(alternate) && ++recovery.cursorRestarts <= 2) {
                recovery.cursors.clear();
                writeRecoveryPage(page, new MucRecoveryProgress(alternate, false, saved.pages()),
                        alternate, MamDiagnostics.Reason.FALLBACK);
                return;
            }
            final var legacy = rejectedAnchor && !recovery.reconnectGap ? resumableLegacyCheckpoint(page) : null;
            final var rejected = legacy == null
                    ? new MucRecoveryProgress(page.reference, false, saved.pages(), 0, true,
                            rejectedAnchor || saved.rejectedAnchor())
                    : new MucRecoveryProgress(legacy.after(), false, legacy.pages(), 0, false, true);
            writeRecoveryPage(page, rejected, null, MamDiagnostics.Reason.CURSOR_REJECTED);
            return;
        }
        // A reverse gap lookup can persist a replacement before any forward page is saved.
        final boolean rejectedRecoveredGapCursor = recovery.reconnectGap && saved.pages() == 0
                && page.reference != null && page.reference.equals(saved.after())
                && recovery.marker.progress(recovery.floor, page.version.namespace) != null;
        if ((saved.pages() > 0 || saved.rejectedAfter() || rejectedRecoveredGapCursor)
                && (page.reference.equals(saved.after()) || page.reference.equals(recovery.anchorCursor))) {
            // Record the rejection alongside the last proof. A restart can skip the dead cursor
            // without treating the restart boundary as newly covered.
            final boolean rejectedAnchor = rejectedRecoveredGapCursor || page.reference.equals(recovery.anchorCursor);
            final var rejected = new MucRecoveryProgress(saved.after(), saved.recent(), saved.pages(),
                    saved.deferredUntil(), true, saved.rejectedAnchor() || rejectedAnchor);
            writeRecoveryPage(page, rejected, null, MamDiagnostics.Reason.FALLBACK);
            return;
        }
        if (recovery.reconnectGap && recovery.gapLookupPages == 0 && recovery.progress.pages() == 0
                && page.reference.equals(recovery.marker.anchor().getReference())) {
            if (startGapCursorLookup(page)) return;
            startGapContentRecovery(page, MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND);
            return;
        }
        if (!recovery.resetCursor && page.reference.equals(recovery.initialCursor) && recovery.floor > 0
                && recovery.marker.progress(recovery.floor - 1, page.version.namespace) != null) {
            recovery.resetCursor = true;
            recovery.cursors.clear();
            page.diagnosticReason = MamDiagnostics.Reason.FALLBACK;
            recovery.trace.page(MamDiagnostics.Reason.FALLBACK, 0, recovery.progress.pages());
            continueRecovery(page, null);
            return;
        }
        if (recovery.reconnectGap || recovery.resetCursor || recovery.progress.pages() > 0
                || !page.reference.equals(recovery.initialCursor)) {
            page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
            finishTerminalQuery(page, false);
            return;
        }
        recovery.resetCursor = true;
        recovery.cursors.clear();
        if (!recovery.clockClipped && recovery.deviceCutoff > recovery.floor) {
            // The archive rejected the only continuity proof. Retain the excluded prefix for
            // manual recovery before making the bounded timestamp fallback authoritative.
            recovery.skipped = new MucDeferredHistory(recovery.floor, recovery.deviceCutoff,
                    page.version.namespace, null, recovery.marker.clear());
            if (eu.siacs.conversations.BuildConfig.DEBUG) {
                final long clock = recovery.archiveNow + SystemClock.elapsedRealtime() - recovery.startedAt;
                page.scopeEvent(true, "event=MAM_SCOPE_TRANSITION kind=DEFERRED_PREFIX_ON_CURSOR_REJECTION"
                        + " old_floor_age_days=" + MamDiagnostics.ageDays(recovery.floor, clock)
                        + " new_floor_age_days=" + MamDiagnostics.ageDays(recovery.deviceCutoff, clock));
            }
            recovery.floor = recovery.deviceCutoff;
            recovery.clockClipped = true;
        }
        // Persist the reset so a cold restart will not reuse the dead ID.
        writeRecoveryPage(page, new MucRecoveryProgress(null, recovery.progress.recent(), 0),
                null, MamDiagnostics.Reason.FALLBACK);
    }

    private static MucRecoveryProgress resumableLegacyCheckpoint(Query page) {
        final var marker = page.recovery.marker;
        final long floor = page.recovery.floor;
        final String namespace = page.version.namespace;
        final var cursorOnly = marker.progress(floor, namespace, true);
        final var saved = cursorOnly == null ? marker.progress(floor, namespace) : cursorOnly;
        return saved != null && saved.after() != null && !saved.rejectedAfter()
                && !page.recovery.rejectedCursors.contains(saved.after()) ? saved : null;
    }

    private void recoverRejectedAnchor(Query page) {
        final Recovery recovery = page.recovery;
        if (recovery.gapLookupPages == 0
                || (recovery.reconnectGap && recovery.gapLookupPages < GAP_CURSOR_LOOKUP_MAX_PAGES)) {
            recovery.gapLookupCursors.clear(); // New reverse scan, with the original pass-wide page budget.
            if (startGapCursorLookup(page)) return;
        }
        if (recovery.reconnectGap) {
            startGapContentRecovery(page, recovery.gapLookupPages >= GAP_CURSOR_LOOKUP_MAX_PAGES
                    ? MamDiagnostics.Reason.CAP : MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND);
            return;
        }
        page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
        finishTerminalQuery(page, false);
    }

    private boolean startGapCursorLookup(Query page) {
        final String anchorId = page.recovery.marker.anchor().getReference();
        if (anchorId == null || anchorId.isBlank() || anchorId.length() > 1024
                || !page.conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS)) return false;
        final List<eu.siacs.conversations.entities.Message> rows;
        try {
            rows = mXmppConnectionService.databaseBackend.getMamMucIdentityCandidates(
                    page.conversation, anchorId, null);
        } catch (RuntimeException unreadable) {
            return false;
        }
        if (rows.size() != 1) return false;
        final var anchor = rows.get(0);
        if (anchor.getRoomStanzaId() == null || anchor.getCounterpart() == null
                || anchor.isPrivateMessage() || anchor.isDeleted() || anchor.isModerated() || anchor.isRetracted()) return false;
        page.recovery.gapLookupRoomId = anchor.getRoomStanzaId();
        page.recovery.gapLookupSender = anchor.getCounterpart();
        final var recovery = page.recovery;
        final long minimumFloor = Math.max(recovery.retentionFloor, recovery.marker.lastClear().getTimestamp());
        final var saved = recovery.marker.lookupCursor(page.version.namespace, minimumFloor, recovery.retentionSeconds);
        final String before = saved == null ? null : saved.before();
        recovery.gapLookupFloor = saved == null ? Math.max(recovery.floor, recovery.deviceCutoff) : saved.floor();
        if (before != null) recovery.gapLookupCursors.add(before);
        startGapCursorLookupPage(page, before);
        return true;
    }

    private void writeGapCursorLookup(Query page, String before, Runnable next) {
        writeGapCursorLookup(page, before, null, next);
    }

    // This window only limits automatic work. It never expires data or proves coverage.
    static long gapContentFloor(long policyFloor, long anchor, long archiveNow, long savedFloor) {
        final long now = archiveNow > 0 ? archiveNow : System.currentTimeMillis();
        final long ageFloor = Math.max(1L, now - GAP_CONTENT_MAX_AGE_MS);
        final long validAnchor = anchor > 0 && anchor <= now ? anchor : 0;
        final long validSaved = savedFloor <= now ? savedFloor : 0;
        return Math.max(Math.max(policyFloor, ageFloor), Math.max(validAnchor, validSaved));
    }

    private void startGapContentRecovery(Query page, MamDiagnostics.Reason reason) {
        final var recovery = page.recovery;
        final long policyFloor = Math.max(0, page.correctionPolicyFloor());
        final long anchorTime = recovery.marker.anchor().getTimestamp();
        final long archiveNow = recovery.untrustedWindow ? 0
                : recovery.archiveNow + (SystemClock.elapsedRealtime() - recovery.startedAt);
        final long floor = gapContentFloor(policyFloor, anchorTime, archiveNow, 0);
        final var previous = recovery.marker.gapContentRecovery(page.version.namespace, recovery.retentionSeconds);
        final int attempts = previous == null ? 0 : previous.gapLookupAttempts();
        final boolean capped = reason == MamDiagnostics.Reason.CAP;
        final var fallback = new MucGapContentRecovery(
                capped && attempts < Integer.MAX_VALUE ? attempts + 1 : attempts,
                capped ? System.currentTimeMillis() : previous == null ? 0 : previous.lastGapCapAt(), floor);
        writeGapCursorLookup(page, null, fallback, () -> {
            recovery.gapContentRecovery = true;
            recovery.verifyingUnscopedAnchor = false;
            recovery.scanningFromFloor = true;
            recovery.clockClipped = true;
            recovery.skipped = null;
            recovery.floor = floor;
            recovery.progress = new MucRecoveryProgress(null, false, 0);
            recovery.cursors.clear();
            page.diagnosticReason = reason;
            if (page.isGapCursorLookup()) page.traceMucQueryResult(true);
            recovery.trace.gapContentRecovery(reason.name(), fallback.gapLookupAttempts(), false);
            continueRecovery(page, null);
        });
    }

    private void writeGapCursorLookup(Query page, String before, MucGapContentRecovery fallback, Runnable next) {
        final var recovery = page.recovery;
        final BooleanSupplier admission = () -> !page.deferredClosed && page.ownsRecoveryMembership()
                && ownsRecoveryRetention(recovery) && page.ownsCorrectionReplayPrivacy();
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            boolean written = false;
            String scopeWrite = "NOT_ATTEMPTED";
            try {
                if (isQueryActive(page) && admission.getAsBoolean()) {
                    final Predicate<Conversation.AttributeWrite> writer = write ->
                            mXmppConnectionService.writeMucRecoveryAnchorRow(write.requireAdmission(admission));
                    written = fallback == null
                            ? page.conversation.persistMucRecoveryLookup(recovery.marker, page.version.namespace,
                                    page.start, recovery.retentionSeconds, before, writer)
                            : page.conversation.persistMucGapContentRecovery(recovery.marker, page.version.namespace,
                                    recovery.retentionSeconds, fallback, writer);
                    scopeWrite = written ? "COMMITTED" : "REJECTED";
                }
            } catch (RuntimeException failed) {
                if (eu.siacs.conversations.BuildConfig.DEBUG) scopeWrite = "EXCEPTION:" + failed.getClass().getSimpleName();
                // The old lookup cursor can still be retried.
            }
            final String scopeCheckpoint = scopeWrite;
            final var committed = page.currentRecoveryMarker();
            final boolean durable = written && committed != null;
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("GAP_LOOKUP", scopeCheckpoint + ":STALE", false);
                    return;
                }
                final var current = page.currentRecoveryMarker();
                if (!durable || !admission.getAsBoolean() || current == null
                        || !Objects.equals(current.encoded(), committed.encoded())
                        || !Objects.equals(current.clear(), committed.clear())) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("GAP_LOOKUP", scopeCheckpoint, false);
                    page.diagnosticReason = MamDiagnostics.Reason.CHECKPOINT;
                    finishTerminalQuery(page, false);
                    return;
                }
                if (eu.siacs.conversations.BuildConfig.DEBUG)
                    page.scopeCheckpoint(fallback == null ? "GAP_LOOKUP" : "GAP_CONTENT", scopeCheckpoint, true);
                recovery.marker = committed;
                if (fallback == null) recovery.trace.commit(PagingOrder.REVERSE, before != null, "LOOKUP_ONLY", recovery.pendingPreview.size());
                next.run();
            });
        });
    }

    private void startGapCursorLookupPage(Query page, String before) {
        startGapCursorLookupPage(page, before, false);
    }

    private void startGapCursorLookupPage(Query page, String before, boolean retry) {
        final Query next = page.prev(before);
        next.start = page.recovery.gapLookupFloor;
        next.recovery = page.recovery;
        next.recoveryResults = new MamRecoveryPage();
        next.gapCursorLookup = true;
        if (retry) {
            next.persistence = new MamPersistenceBarrier();
            next.totalCount = page.totalCount - page.pageResultCount;
            next.diagnostics = page.diagnostics.retry();
        } else {
            next.recovery.gapLookupPages++;
            next.diagnostics = page.diagnostics.next();
            page.diagnosticReason = MamDiagnostics.Reason.GAP_CURSOR_LOOKUP;
        }
        switchRecoveryPage(page, next);
    }

    private void queryCorrectionEvidence(Query page, CorrectionLookup lookup, PagingOrder direction,
            String cursor, boolean retry) {
        if (!page.ownsCorrectionReplayPrivacy()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        // A user-initiated pass owns this budget across both directions, retries and changes of dependency.
        if (!page.recovery.correctionLookupBudget.tryAcquire()) {
            page.diagnosticReason = MamDiagnostics.Reason.EDIT_LOOKUP_LIMIT;
            page.actionResult = HistoryActionResult.RECOVERY_INCOMPLETE;
            finishTerminalQuery(page, false);
            return;
        }
        final Query next = direction == PagingOrder.REVERSE ? page.prev(cursor) : page.next(cursor);
        next.start = lookup.floor;
        next.recovery = page.recovery;
        next.recoveryResults = new MamRecoveryPage();
        next.corrections = lookup;
        next.persistence = new MamPersistenceBarrier();
        next.totalCount = Math.max(0, page.totalCount - page.pageResultCount);
        next.diagnostics = retry ? page.diagnostics.retry() : page.diagnostics.next();
        if (!retry) {
            lookup.cursors.add(cursor);
            lookup.pages++;
        }
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            next.scopeEvent(false, "event=EDIT_DEPENDENCY_LOOKUP direction=" + direction + " page=" + lookup.pages);
        }
        switchRecoveryPage(page, next);
    }

    private void finishCorrectionLookupPage(Query page, CorrectionLookup lookup, boolean complete,
            Element first, Element last) {
        final boolean ready = lookup.dependencies.ready();
        if (!page.ownsCorrectionReplayPrivacy()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        if (ready) {
            if (page.recovery.explicitRepair && startStoredCorrectionLookup(page)) return;
            // The lookup's cursor and FIN prove only the lookup. Reopen the failed recovery page.
            page.recovery.trace.correctionRetry(lookup.blockedReason);
            continueRecovery(page, lookup.blockedCursor, true);
            return;
        }
        if (!complete && lookup.pages < CORRECTION_LOOKUP_MAX_PAGES_PER_DIRECTION) {
            final String next = (page.pagingOrder == PagingOrder.REVERSE ? first : last).getContent();
            queryCorrectionEvidence(page, lookup, page.pagingOrder, next, false);
            return;
        }
        if (page.pagingOrder == PagingOrder.REVERSE && lookup.dependencies.needsNewerEvidence()) {
            lookup.pages = 0;
            lookup.cursors.clear();
            queryCorrectionEvidence(page, lookup, PagingOrder.NORMAL, lookup.after, false);
            return;
        }
        page.noteRecoveryFailure(MamDiagnostics.Reason.EDIT_DEPENDENCY_NOT_FOUND);
        page.actionResult = HistoryActionResult.RECOVERY_INCOMPLETE;
        finishTerminalQuery(page, false);
    }

    private boolean ownsRecoveryRetention(Recovery recovery) {
        return recovery.retentionSeconds == mXmppConnectionService.getAutomaticMessageDeletionSeconds();
    }

    private void writeRecoveryPage(final Query page, final MucRecoveryProgress update,
            final String next, final MamDiagnostics.Reason reason) {
        final Recovery state = page.recovery;
        final boolean rejectionOnly = update != null && update.rejectedAfter();
        final boolean restoredContinuity = update != null
                && (reason == MamDiagnostics.Reason.GAP_CURSOR_RESOLVED
                    || state.untrustedWindow && reason == MamDiagnostics.Reason.FALLBACK
                        && Objects.equals(update.after(), scopedCursor(state.marker.anchor(), page.version.namespace)))
                && state.marker.anchor().getTimestamp() >= state.floor;
        final boolean continuedProof = !page.recoveryPreview && !page.isGapCursorLookup()
                && page.reference != null && page.reference.equals(state.progress.after())
                && (state.progress.continuousFromAnchor()
                    || page.coveredSegment != null
                        && page.reference.equals(scopedCursor(state.marker.anchor(), page.version.namespace)))
                && !state.rejectedCursors.contains(page.reference);
        final long deferredUntil = state.untrustedWindow ? 0
                : rejectionOnly || state.skipped == null ? state.progress.deferredUntil() : state.skipped.end();
        final MucRecoveryProgress progress = update == null ? null
                : new MucRecoveryProgress(update.after(), update.recent(), update.pages(), deferredUntil,
                        update.rejectedAfter(), update.rejectedAnchor(), state.usesRangeFloorProgress(),
                        !rejectionOnly && !update.rejectedAnchor()
                            && (restoredContinuity || continuedProof),
                        !rejectionOnly && reason == MamDiagnostics.Reason.UNTRUSTED_WINDOW
                                && page.provesRangeFloor(), state.pendingPreview);
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            if (!isQueryActive(page)) return;
            final Recovery recovery = page.recovery;
            boolean written = false;
            String scopeWrite = "NOT_ATTEMPTED";
            if (recovery.ownsTransport(page.account) && page.ownsCorrectionReplayPrivacy()
                    && (!recovery.reconnectGap || page.account.getStatus() == Account.State.ONLINE)) {
                try {
                    final var skipped = !rejectionOnly && recovery.skipped != null
                            && recovery.progress.deferredUntil() < recovery.skipped.end() ? recovery.skipped : null;
                    written = recovery.writer.write(recovery.marker, recovery.floor, page.correctionPolicyFloor(), page.version.namespace,
                            progress, skipped, page.coveredSegment, null, recovery.trace,
                            () -> !page.deferredClosed && page.ownsRecoveryMembership()
                                    && ownsRecoveryRetention(recovery) && page.ownsCorrectionReplayPrivacy());
                    scopeWrite = written ? "COMMITTED" : "REJECTED";
                } catch (RuntimeException failed) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) scopeWrite = "EXCEPTION:" + failed.getClass().getSimpleName();
                    // Leave the previous checkpoint authoritative.
                }
            }
            final String scopeCheckpoint = scopeWrite;
            final MucRecoveryState committed = page.currentRecoveryMarker();
            final boolean accepted = written && (progress == null ? committed == null
                    : committed != null && progress.equals(committed.progress(
                            recovery.floor, page.version.namespace, state.usesRangeFloorProgress())));
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("RECOVERY", scopeCheckpoint + ":STALE", false);
                    return;
                }
                if (eu.siacs.conversations.BuildConfig.DEBUG) page.scopeCheckpoint("RECOVERY", scopeCheckpoint, accepted);
                if (!accepted) {
                    page.diagnosticReason = recovery.ownsTransport(page.account)
                            ? MamDiagnostics.Reason.CHECKPOINT : MamDiagnostics.Reason.OWNER_CHANGED;
                    finishTerminalQuery(page, false);
                    return;
                }
                page.diagnosticReason = reason;
                if (page.coveredSegment != null || progress == null) logArchiveCoverage(page);
                if (progress != null) page.traceMucQueryResult(reason != MamDiagnostics.Reason.PREVIEW_REPLAY);
                if (eu.siacs.conversations.BuildConfig.DEBUG) {
                    final boolean advanced = progress != null && progress.after() != null && !rejectionOnly
                            && !Objects.equals(page.reference, progress.after()) && !page.recoveryPreview;
                    final String proof;
                    if (progress == null) proof = page.recoveryPreview ? "WHOLE_REVERSE_FIN" : "FORWARD_RANGE_FIN";
                    else if (advanced && !page.isGapCursorLookup()) proof = "FORWARD_PREFIX";
                    else proof = "NONE";
                    recovery.trace.commit(page.getPagingOrder(), advanced, proof, recovery.pendingPreview.size());
                }
                recovery.trace.page(reason, page.pageResultCount, progress == null
                        ? recovery.progress.pages() + (page.pageResultCount == 0 ? 0 : 1) : progress.pages());
                if (!recovery.untrustedWindow && page.oldestWindowTimestamp != Long.MAX_VALUE) {
                    final long now = recovery.archiveNow + SystemClock.elapsedRealtime() - recovery.startedAt;
                    recovery.trace.automaticWindowPage(page.pageResultCount, page.storedInThisQuery,
                            page.visibleInThisQuery, wholeDaysOld(now, page.newestWindowTimestamp),
                            wholeDaysOld(now, page.oldestWindowTimestamp));
                }
                page.traceDeferredArchive(!rejectionOnly, progress == null && !recovery.clockClipped
                        && page.conversation.getMucReconnectGap() == null);
                if (progress == null) {
                    page.conversation.setMucCorrectionsWaitingForOriginal(0);
                    finishTerminalQuery(page, page.provesUntimedBootstrap(), true);
                    return;
                }
                recovery.progress = progress;
                recovery.marker = committed;
                if (reason == MamDiagnostics.Reason.PREVIEW_REPLAY_MISSING) {
                    finishTerminalQuery(page, false);
                } else if (reason == MamDiagnostics.Reason.PREVIEW_REPLAY) {
                    continueRecovery(page, next);
                } else if (state.untrustedWindow && next == null && progress.rejectedAfter() && recovery.reconnectGap) {
                    recoverRejectedAnchor(page);
                } else if (state.untrustedWindow && next == null) {
                    finishTerminalQuery(page, false);
                } else if (progress.rejectedAfter()) {
                    recovery.cursors.clear();
                    if (++recovery.cursorRestarts > 2) {
                        page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                        finishTerminalQuery(page, false);
                    } else if (recovery.needsAnchorProof()) {
                        recoverRejectedAnchor(page);
                    } else {
                        final String alternate = recovery.alternateCursor();
                        if (alternate != null) recovery.cursors.add(alternate);
                        continueRecovery(page, alternate);
                    }
                } else {
                    if (next != null) recovery.cursors.add(next);
                    continueRecovery(page, next);
                }
            });
        });
    }

    /**
     * A page is rejected either because local storage failed or because the archive's identity
     * evidence cannot be reconciled with existing rows. Only the former is a storage problem.
     */
    private static XmppConnectionService.HistoryActionResult nonDurableAction(Query query) {
        return query.diagnosticReason != MamDiagnostics.Reason.CHECKPOINT
                && isIdentityRejection(query.reportContentFailure())
                ? XmppConnectionService.HistoryActionResult.IDENTITY_CONFLICT
                : XmppConnectionService.HistoryActionResult.PERSISTENCE_FAILURE;
    }

    static boolean isIdentityRejection(MamDiagnostics.Reason reason) {
        if (reason == null) return false;
        switch (reason) {
            case MUC_ID_CLIENT_ONLY:
            case MUC_ID_MULTIPLE_CLIENT_MATCHES:
            case MUC_ID_RESIDENT_ONLY:
            case MUC_ID_ROOM_CONFLICT:
            case MUC_ID_ARCHIVE_MAPPING_REQUIRED:
            case MUC_ID_REFLECTION_CONFLICT:
            case MUC_ID_LEGACY_PROOF_MISSING:
            case MUC_DUPLICATE_IDENTITY:
            case GAP_IDENTITY_CONFLICT:
            case EDIT_EVIDENCE_CONFLICT:
                return true;
            default:
                return false;
        }
    }

    /**
     * A storage/durability failure, as opposed to identity uncertainty. When one page mixes both,
     * the persistence failure is the authoritative outcome: identity uncertainty is deferrable, a
     * failed write never is.
     */
    static boolean isPersistenceFailure(MamDiagnostics.Reason reason) {
        if (reason == null) return false;
        return switch (reason) {
            case SQL_INSERT_REJECTED, SQL_WRITE_FAILED, SQL_DUPLICATE_UPDATE, DUPLICATE_NOT_DURABLE,
                    SCS_UNAVAILABLE, SCS_STORE_UNRESOLVED, SCS_REPLAY_BODY, SCS_METADATA_REJECTED,
                    SCS_METADATA_WRITE, SCS_STORE_BEGIN, SCS_STORE_WRITE, SCS_PUBLICATION_COMMIT,
                    SCS_PAYLOAD_VERIFY, SCS_RESERVATION_REJECTED, SCS_RESERVATION_WRITE, SCS_JOURNAL_CONFLICT,
                    SCS_REPLAY_INELIGIBLE, SCS_ROW_MISSING, SCS_ROW_OWNER, SCS_ROW_ARCHIVE_ID,
                    SCS_ROW_REMOTE_ID, SCS_ROW_SENDER, SCS_ROW_CRYPTO, SCS_ROW_EDITED, SCS_ROW_RETIRED,
                    SCS_ROW_CLASSIFICATION, SCS_ROW_MODE, SCS_ROW_REFERENCE, SCS_ROW_JOURNAL, SCS_ROW_ID_COLLISION,
                    SCS_REPLAY_MISMATCH, SCS_JOURNAL_CLEANUP, SCS_JOURNAL_FINALIZE,
                    MODERATION_NOT_DURABLE, RETRACTION_NOT_DURABLE, RETRACTION_WRITE, REFLECTION_NOT_DURABLE,
                    CALL_RECORD_NOT_DURABLE, EDIT_NOT_DURABLE, EDIT_PAYLOAD_UNSUPPORTED,
                    OMEMO_RESULT_UNAVAILABLE, OMEMO_VAULT, OMEMO_PERSISTENCE,
                    PARSER_FAILURE, RESULT_UNACKNOWLEDGED, RESULT_IN_FLIGHT -> true;
            default -> false;
        };
    }

    private static long wholeDaysOld(long now, long timestamp) {
        return java.util.concurrent.TimeUnit.MILLISECONDS.toDays(Math.max(0, now - timestamp));
    }

    private void continueRecovery(final Query page, final String after) {
        continueRecovery(page, after, false);
    }

    private void continueRecovery(final Query page, final String after, boolean retry) {
        final Query next = page.next(after);
        page.recovery.expectedAfter = after;
        next.start = page.recovery.floor;
        next.recovery = page.recovery;
        next.recoveryResults = new MamRecoveryPage();
        if (page.recoveryPreview || retry) {
            next.persistence = new MamPersistenceBarrier();
            next.totalCount = retry ? Math.max(0, page.totalCount - page.pageResultCount) : 0;
        }
        if (retry) {
            next.priorAttemptFailure = page.reportContentFailure();
            final var plan = page.correctionReplayPlan();
            if (plan != null) next.corrections = next.replayCorrections(plan);
        }
        next.diagnostics = retry ? page.diagnostics.retry() : page.diagnostics.next();
        switchRecoveryPage(page, next);
    }

    private void switchRecoveryPage(Query page, Query next) {
        synchronized (queries) {
            if (mXmppConnectionService.isShuttingDown() || !queries.remove(page)) return;
            next.mucCatchupCompleted = page.mucCatchupCompleted;
            page.mucCatchupCompleted = null;
            queries.add(next);
        }
        if (page.finTimeout != null) page.finTimeout.cancel(false);
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            page.scopeEvent(false, "event=MAM_SCOPE_TRANSITION kind=RECOVERY_NEXT next_page=" + next.scopePageId
                    + " next_preview=" + next.recoveryPreview + " next_lookup=" + next.isGapCursorLookup());
        }
        try {
            publishQuery(page, false, false);
        } finally {
            page.diagnostics.end(page.reportReason());
            execute(next);
        }
    }

    private static boolean isEmptyBoundary(final Element boundary) {
        return boundary.getContent() == null || boundary.getContent().isEmpty();
    }

    void kill(final Conversation conversation) {
        final ArrayList<Query> toBeKilled = new ArrayList<>();
        synchronized (this.pendingQueries) {
            for (final Iterator<Query> iterator = this.pendingQueries.iterator(); iterator.hasNext(); ) {
                final Query query = iterator.next();
                if (query.getConversation() == conversation) {
                    iterator.remove();
                    Log.d(Config.LOGTAG, conversation.getAccount().getJid().asBareJid() + ": killed pending MAM query for archived conversation");
                }
            }
        }
        synchronized (this.queries) {
            for (final Query q : queries) {
                if (q.conversation == conversation) {
                    toBeKilled.add(q);
                }
            }
        }
        for (final Query q : toBeKilled) {
            kill(q);
        }
    }

    private void kill(Query query) {
        Log.d(
                Config.LOGTAG,
                query.getAccount().getJid().asBareJid()
                        + ": killing mam query prematurely");
        query.diagnosticReason = MamDiagnostics.Reason.CANCEL;
        finishTerminalQuery(query, false);
    }

    private void processPostponed(Query query) {
        query.account.getAxolotlService().processPostponed();
        query.pendingReceiptRequests.removeAll(query.receiptRequests);
        Log.d(Config.LOGTAG, query.getAccount().getJid().asBareJid() + ": found " + query.pendingReceiptRequests.size() + " pending receipt requests");
        Iterator<ReceiptRequest> iterator = query.pendingReceiptRequests.iterator();
        while (iterator.hasNext()) {
            ReceiptRequest rr = iterator.next();
            mXmppConnectionService.sendMessagePacket(query.account, mXmppConnectionService.getMessageGenerator().received(query.account, rr.getJid(), rr.getId()));
            iterator.remove();
        }
    }

    public Query findQuery(String id) {
        if (id == null || mXmppConnectionService.isShuttingDown()) return null;
        synchronized (this.queries) {
            for (Query query : this.queries) {
                if (query.getQueryId().equals(id)) {
                    return query;
                }
            }
            return null;
        }
    }

    public void observeUnmatchedRecoveryResult(Account account, Jid sender, boolean missingId) {
        final Query owner;
        synchronized (queries) {
            owner = queries.stream().filter(query -> query.recovery != null && query.account == account
                    && query.validFrom(sender)).findFirst().orElse(null);
        }
        // The matching room can diagnose an unmatched wrapper, but its page does not own it.
        if (owner != null) owner.observeTransport(missingId ? MamDiagnostics.Transport.RESULT_MISSING_QUERY_ID
                : MamDiagnostics.Transport.RESULT_WRONG_QUERY_ID);
    }

    @Override
    public void onAdvancedStreamFeaturesAvailable(Account account) {
        if (account.getXmppConnection() != null && account.getXmppConnection().getFeatures().mam()) {
            this.catchup(account);
        }
    }

    public enum PagingOrder {
        NORMAL,
        REVERSE
    }

    public enum MucHistoryPurpose {
        INITIAL_RECENT_BOOTSTRAP,
        MANUAL_PAGE,
        MISSING_RANGE_RECOVERY
    }

    static int requestedPageSize(
            final boolean muc,
            final boolean secureMessagePayloadRollout,
            final boolean catchup) {
        // Catch-up is latency-sensitive: a room that accumulated 100+ messages while the client
        // was away must become current in a few large RSM pages, matching the upstream
        // Conversations behaviour. Keep the smaller secure-MUC page only for user-driven reverse
        // history loading, where limiting one burst still protects the synchronous SCS write path.
        if (catchup) {
            return Config.PAGE_SIZE;
        }
        return muc && secureMessagePayloadRollout
                ? Math.min(Config.PAGE_SIZE, Config.SECURE_MUC_MAM_PAGE_SIZE)
                : Config.PAGE_SIZE;
    }

    /** One terminal result per query chain, including all split ranges and cursor retries. */
    private static final class CatchupCompletion implements java.util.function.Consumer<Boolean> {
        private int remaining;
        private boolean successful = true;
        private boolean historyExhausted = true;
        private final java.util.function.BiConsumer<Boolean, Boolean> completed;
        CatchupCompletion(int parts, java.util.function.BiConsumer<Boolean, Boolean> completed) {
            remaining = parts;
            this.completed = completed;
        }
        @Override public void accept(Boolean complete) { accept(Boolean.TRUE.equals(complete), false); }
        void accept(final boolean complete, final boolean exhausted) {
            final boolean result;
            final boolean allHistoryExhausted;
            synchronized (this) {
                if (remaining == 0) return;
                successful &= complete;
                historyExhausted &= exhausted;
                if (--remaining != 0) return;
                result = successful;
                allHistoryExhausted = historyExhausted;
            }
            completed.accept(result, allHistoryExhausted);
        }
    }

    enum MamNotificationDelivery { NONE, SILENT_UNSEEN, FORWARD_UNSEEN }

    public record CorrectionReplayIdentity(Jid sender, String target, long archiveTime, String roomStanzaId,
            String occupantId, Jid realSender) {
        public MucCorrectionAuthor author() {
            return new MucCorrectionAuthor(occupantId, realSender);
        }
    }

    public enum CorrectionAdmission { DEFERRED, ALREADY_SETTLED, POLICY_SKIP, UNSUPPORTED, AUTHOR_UNVERIFIED, NOT_DURABLE }

    public record CorrectionLookupCandidate(String clientId, String target, long archiveTime,
            String roomStanzaId, MucCorrectionAuthor author) {}

    private record CorrectionDependency(CorrectionReplayIdentity identity, BooleanSupplier ready,
            Predicate<CorrectionLookupCandidate> matches, boolean mayBeNewer) {}

    private sealed interface CorrectionRecovery permits CorrectionDependencies, CorrectionLookup, CorrectionReplay {}

    private record CorrectionReplayPlan(Map<String, CorrectionReplayIdentity> expected, long privacyGeneration) {}

    private static final class CorrectionDependencies implements CorrectionRecovery {
        final Map<String, CorrectionDependency> byUid = new LinkedHashMap<>();
        final long privacyGeneration;

        CorrectionDependencies(long privacyGeneration) {
            // Staging may have crossed a privacy transition. The recovery still owns its original generation.
            this.privacyGeneration = privacyGeneration;
        }

        boolean ready() {
            try {
                // A DB read can span a privacy transition. Check the original generation on both sides.
                return ownsPrivacy() && byUid.values().stream().allMatch(dependency -> dependency.ready().getAsBoolean())
                        && ownsPrivacy();
            } catch (RuntimeException unavailable) {
                return false;
            }
        }

        boolean canLookUp() {
            return ownsPrivacy() && byUid.values().stream().anyMatch(dependency -> dependency.matches() != null);
        }

        boolean needsNewerEvidence() {
            return byUid.values().stream().anyMatch(CorrectionDependency::mayBeNewer);
        }

        private boolean ownsPrivacy() {
            return SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(privacyGeneration);
        }

        CorrectionReplayPlan replayPlan() {
            final Map<String, CorrectionReplayIdentity> expected = new HashMap<>();
            byUid.forEach((uid, dependency) -> expected.put(uid, dependency.identity()));
            return new CorrectionReplayPlan(Map.copyOf(expected), privacyGeneration);
        }
    }

    private static final class CorrectionLookup implements CorrectionRecovery {
        final CorrectionDependencies dependencies;
        final CorrectionReplayPlan plan;
        final String blockedCursor;
        final MamDiagnostics.Reason blockedReason;
        final long floor;
        final String before;
        final String after;
        final Set<String> cursors = new HashSet<>();
        int pages;

        CorrectionLookup(Query blocked, CorrectionDependencies dependencies) {
            this.dependencies = dependencies;
            plan = dependencies.replayPlan();
            blockedCursor = blocked.corrections instanceof CorrectionLookup previous
                    ? previous.blockedCursor : blocked.reference;
            blockedReason = blocked.reportReason();
            floor = Math.max(0, Math.max(blocked.recovery.marker.lastClear().getTimestamp(), blocked.recovery.retentionFloor));
            final var ids = new ArrayList<>(dependencies.byUid.keySet());
            before = ids.get(ids.size() - 1);
            after = ids.get(0);
        }
    }

    private static final class CorrectionReplay implements CorrectionRecovery {
        final CorrectionReplayPlan plan;
        final Set<String> missing;

        CorrectionReplay(CorrectionReplayPlan plan) {
            this.plan = plan;
            // Only the plan survives a retry. Each response must settle every UID independently.
            missing = new HashSet<>(plan.expected().keySet());
        }
    }

    public class Query {
        private MamNotificationDelivery notificationDelivery = MamNotificationDelivery.NONE;
        private long notificationGeneration = -1;
        private java.util.Map<String, java.util.LinkedHashSet<String>> notificationCandidates =
                new java.util.LinkedHashMap<>();

        public void stageNotification(final eu.siacs.conversations.entities.Message message) {
            if (notificationDelivery == MamNotificationDelivery.NONE) return;
            if (message.getServerMsgId() == null || message.getServerMsgId().isEmpty())
                notificationDelivery = MamNotificationDelivery.SILENT_UNSEEN;
            synchronized (notificationCandidates) {
                notificationCandidates.computeIfAbsent(message.getConversationUuid(),
                        ignored -> new java.util.LinkedHashSet<>()).add(message.getUuid());
            }
        }

        private java.util.Map<String, java.util.LinkedHashSet<String>> takeNotificationCandidates() {
            final java.util.Map<String, java.util.LinkedHashSet<String>> batch = new java.util.LinkedHashMap<>();
            synchronized (notificationCandidates) {
                notificationCandidates.forEach((conversation, uuids) ->
                        batch.put(conversation, new java.util.LinkedHashSet<>(uuids)));
                notificationCandidates.clear();
            }
            return batch;
        }
        public MamPersistenceBarrier persistence = new MamPersistenceBarrier();
        public MamDiagnostics.Page diagnostics = MamDiagnostics.page();
        private volatile MamDiagnostics.Reason diagnosticReason = MamDiagnostics.Reason.ERROR;
        private volatile MamDiagnostics.Reason resultFailure;
        private MamDiagnostics.Reason priorAttemptFailure;
        // A page either collects dependencies, looks for evidence, or settles the required UIDs.
        private CorrectionRecovery corrections;
        private CatchupCompletion mucCatchupCompleted;
        private Query followingRange;
        private volatile java.util.concurrent.ScheduledFuture<?> finTimeout;
        private MucOptions membershipOptions;
        private long membershipGeneration;
        private Recovery recovery;
        private volatile Iq recoveryIq;
        private volatile long ioAttempt;
        private volatile boolean recoveryWritten;
        private volatile java.util.concurrent.ScheduledFuture<?> writeDeadline;
        private volatile MamDiagnostics.Reason transportFailure = MamDiagnostics.Reason.TRANSPORT_WRITER_REJECTED;
        private final java.util.EnumSet<MamDiagnostics.Transport> observedTransport =
                java.util.EnumSet.noneOf(MamDiagnostics.Transport.class);
        private final MamRecoveryActivity recoveryActivity = new MamRecoveryActivity();
        private volatile MamDiagnostics.LocalWork localWork = MamDiagnostics.LocalWork.RESULT;
        private boolean recoveryPreview;
        private boolean gapCursorLookup;
        private String gapMatchedArchiveId;
        // Set when a cursor-only untrusted-window page exhausted its pass budget with confirmed
        // progress. Signals the completion path to resume automatically instead of going idle.
        private boolean advancedCursorStop;
        private final java.util.concurrent.atomic.AtomicBoolean recoveryFin = new java.util.concurrent.atomic.AtomicBoolean();
        private MamRecoveryPage recoveryResults;
        private MamArchiveSegment coveredSegment;
        private MamRecoveryPage boundedResults;
        private long boundedClearAt;
        private MucRecoveryState manualPageState;
        private MucRecoveryState bootstrapMarker;
        private long manualRetention;
        private boolean manualExhausted;
        private MucRetention mucRetention;
        private String rejectedManualCursor;
        private XmppConnection boundedConnection;
        private long boundedGeneration;
        private long boundedPrivacy;
        private String boundedClearReference;
        private boolean unstableRetry;
        private boolean identityRepair;
        private boolean identityById;
        private MamIdentityTarget identityTarget;
        private long identityFloor;
        private boolean identityTargetSeen;
        private Consumer<HistoryActionResult> identityCompletion;
        private java.util.Set<String> boundedCursors = java.util.Collections.emptySet();
        private int boundedPage = 1;
        private XmppConnectionService.HistoryActionResult actionResult;
        private MucHistoryPurpose mucHistoryPurpose = MucHistoryPurpose.MISSING_RANGE_RECOVERY;
        public MucHistoryPurpose getMucHistoryPurpose() { return mucHistoryPurpose; }
        public boolean isDurableMucRecovery() { return recovery != null; }
        public boolean isBoundedMucPage() { return boundedResults != null; }
        public long getMucRetentionFloor() {
            if (recovery != null) return recovery.retentionFloor;
            return mucRetention == null ? 0 : mucRetention.floor();
        }
        public boolean isIdentityRepair() { return identityRepair; }

        public boolean supportsDeferredIdentity() {
            return muc() && version == Version.MAM_2 && (recovery != null || boundedResults != null)
                    && !isGapCursorLookup();
        }
        public boolean identityUsesArchiveId() { return identityById; }

        public boolean noteIdentityTarget(String uid) {
            final boolean target = identityTarget != null && identityTarget.uid().equals(uid);
            if (target) identityTargetSeen = true;
            return target;
        }

        public boolean ownsIdentityRepair() { return !deferredClosed && ownsIdentityScope(); }

        private boolean ownsIdentityScope() {
            return ownsBoundedWindow() && account.getStatus() == Account.State.ONLINE
                    && membershipOptions.online()
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(boundedPrivacy)
                    && conversation.getMucRecoveryAnchor() == null && conversation.getMucReconnectGap() == null;
        }

        public List<String> getRequestedArchiveIds() {
            return identityById && identityTarget != null ? List.of(identityTarget.uid()) : List.of();
        }
        public boolean isHistoricalMucRecovery() {
            return recovery != null && !recovery.reconnectGap && !recoveryPreview;
        }
        public void observeHistoricalIdentity(MamDiagnostics.HistoricalIdentity facts) {
            if (isHistoricalMucRecovery()) recovery.trace.historicalIdentity(ioAttempt, facts);
        }
        private final java.util.Set<String> archiveIdentityEvents = new HashSet<>();
        public synchronized void observeArchiveIdentity(MamArchiveIdentity.RoomId wire,
                MamArchiveIdentity.Selection candidates, MamDiagnostics.ArchiveIdentityOutcome outcome) {
            observeArchiveIdentity(wire, candidates, outcome, null);
        }

        public synchronized void observeArchiveIdentity(MamArchiveIdentity.RoomId wire,
                MamArchiveIdentity.Selection candidates, MamDiagnostics.ArchiveIdentityOutcome outcome,
                MamDiagnostics.IdentityRejection rejection) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc() && outcome != null && scopeIdentityOutcomes.add(outcome)) {
                scopeEvent(rejection != null, "event=MAM_SCOPE_IDENTITY wire=" + (wire == null ? "NONE" : wire.status())
                        + " outcome=" + outcome + " rejection=" + rejection
                        + " collision=" + (candidates == null ? "NONE" : String.valueOf(candidates.collision())));
            }
            if (!eu.siacs.conversations.BuildConfig.DEBUG || recovery == null
                    || (!isHistoricalMucRecovery() && rejection == null)) return;
            final String kind = (wire == null ? "NO_WIRE" : wire.status().name()) + '/' + outcome + '/' + rejection
                    + (candidates == null ? "" : "/" + candidates.collision() + candidates.matches());
            if (archiveIdentityEvents.add(kind)) recovery.trace.archiveIdentity(ioAttempt, version, wire, candidates, outcome, rejection);
        }
        private final java.util.EnumSet<MamDiagnostics.ArchivePersistence> archivePersistenceEvents =
                java.util.EnumSet.noneOf(MamDiagnostics.ArchivePersistence.class);

        private static final int MAX_ARCHIVE_EXTENSION_SAMPLES = 4;
        private final Set<String> archiveExtensionSamples = new HashSet<>();

        public synchronized void observeArchivePersistence(MamDiagnostics.ArchivePersistence reason) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc() && scopeArchiveReasons.add(reason)) {
                scopeEvent(true, "event=MAM_SCOPE_ARCHIVE_PERSISTENCE reason=" + reason);
            }
            if (mucQueryTrace != null && archivePersistenceEvents.add(reason)) {
                mucQueryTrace.archivePersistence(Math.max(1, ioAttempt), reason);
            }
        }

        public synchronized void observeArchiveExtensionRejection(Element extension) {
            if (!eu.siacs.conversations.BuildConfig.DEBUG || mucQueryTrace == null
                    || archiveExtensionSamples.size() >= MAX_ARCHIVE_EXTENSION_SAMPLES) return;
            final String line = MamArchiveExtensionDiagnostic.describe(extension);
            if (archiveExtensionSamples.add(line)) MamDiagnostics.archiveExtensionRejection(line);
        }

        String diagnosticCursorSource() {
            if (recovery == null) return reference == null ? "NONE" : "HISTORY_PAGE";
            if (gapCursorLookup) return reference == null ? "LOOKUP_TAIL" : "LOOKUP_RSM";
            if (recoveryPreview) return "LATEST";
            if (reference == null) return "RANGE_FLOOR";
            return recovery.progress.pages() > 0 && reference.equals(recovery.progress.after())
                    ? "CHECKPOINT" : "ANCHOR";
        }

        private final Set<String> deferredPreviewIds = new HashSet<>();

        public void deferPreviewResult(String archiveId) {
            deferredPreviewIds.add(archiveId);
            noteRecoveryFailure(MamDiagnostics.Reason.RECENT_FILTERED);
        }

        public boolean isRecoveryPreview() { return recoveryPreview; }
        public boolean isGapCursorLookup() { return gapCursorLookup; }

        public boolean acceptGapCursorEvidence(String archiveId, String roomStanzaId, Jid sender) {
            recovery.gapLookupMessages++;
            if (!recovery.gapLookupRoomId.equals(roomStanzaId)) return true;
            if (!recovery.gapLookupSender.equals(sender)) return false;
            if (recovery.rejectedCursors.contains(archiveId)) {
                return true; // Keep looking for a cursor with new server evidence.
            }
            if (gapMatchedArchiveId != null) return false;
            gapMatchedArchiveId = archiveId;
            return true;
        }


        private boolean provesUntimedBootstrap() {
            // A stable complete newest page proves the whole archive only when the
            // resumed zero marker supplied no cursor, gap, or time/privacy restriction.
            return recoveryPreview && !recovery.reconnectGap && recovery.marker.anchor().getTimestamp() == 0
                    && recovery.marker.anchor().getReference() == null && recovery.marker.lastClear().getTimestamp() == 0
                    && recovery.retentionSeconds == 0 && start == 0 && end == 0
                    && reference == null && pagingOrder == PagingOrder.REVERSE;
        }

        private boolean provesRangeFloor() {
            return recovery.usesRangeFloorProgress() && recovery.scanningFromFloor && !recoveryPreview
                    && !isGapCursorLookup() && pagingOrder == PagingOrder.NORMAL
                    && start == recovery.floor && end == 0
                    && (reference == null || recovery.progress.fromRangeFloor()
                        && reference.equals(recovery.progress.after()) && !recovery.progress.rejectedAfter());
        }

        private boolean provesUntimedContinuity() {
            return recovery.untrustedWindow && !recoveryPreview && !isGapCursorLookup()
                    && pagingOrder == PagingOrder.NORMAL && reference != null
                    && start == recovery.floor && end == 0 && reference.equals(recovery.progress.after())
                    && !recovery.progress.rejectedAfter() && recovery.progress.continuousFromAnchor()
                    && recovery.marker.anchor().getTimestamp() >= recovery.floor;
        }

        public boolean countsAsNewMucMessage(Long archiveTimestamp, String archiveId) {
            if (recovery == null || isGapCursorLookup() || isCorrectionLookup()) return false;
            final MamReference anchor = recovery.marker.anchor();
            if (recovery.gapContentRecovery) {
                // A content scan can include messages before the missed interval.
                return archiveTimestamp != null && archiveTimestamp > anchor.getTimestamp()
                        && !Objects.equals(anchor.getReference(), archiveId);
            }
            if (recovery.reconnectGap && reference != null) {
                // The server's forward cursor orders this range even when the handset clock differs.
                return (!recovery.untrustedWindow || provesUntimedContinuity())
                        && archiveId != null && !java.util.Objects.equals(anchor.getReference(), archiveId);
            }
            if (recovery.untrustedWindow || archiveTimestamp == null) return false;
            // A zero floor is bootstrap/history. An archive timestamp at the anchor is ambiguous.
            return anchor.getTimestamp() > 0 && archiveTimestamp > anchor.getTimestamp()
                    && !java.util.Objects.equals(anchor.getReference(), archiveId);
        }

        public synchronized void observeTransport(MamDiagnostics.Transport stage) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc() && scopeTransport.add(stage)) {
                final String name = stage.name();
                final boolean rejected = name.startsWith("RESULT_") && stage != MamDiagnostics.Transport.RESULT_RECEIVED
                        || name.startsWith("TRANSPORT_") || stage == MamDiagnostics.Transport.IQ_ERROR
                        || stage == MamDiagnostics.Transport.IQ_UNEXPECTED;
                scopeEvent(rejected, "event=MAM_SCOPE_TRANSPORT stage=" + stage);
            }
            if (recovery != null && observedTransport.add(stage)) {
                recovery.trace.transport(stage, ioAttempt);
            }
        }

        private boolean ownsRecoveryMembership() {
            return recovery.ownsTransport(account) && account.getStatus() == Account.State.ONLINE
                    && conversation.getAccount() == account && !conversation.isMucExplicitlyLeft()
                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE
                    && ownsMembershipGeneration() && hasCurrentMembership();
        }

        private boolean ownsMembershipGeneration() {
            return membershipOptions != null && conversation.usesMucOptions(membershipOptions)
                    && membershipOptions.getJoinAttempt().getMembershipGeneration() == membershipGeneration;
        }

        private boolean hasCurrentMembership() {
            final var attempt = membershipOptions.getJoinAttempt();
            return membershipOptions.online() && (!attempt.hasStarted() || attempt.hasConfirmedMembership());
        }

        private boolean ownsBoundedWindow() {
            final MamReference clear = conversation.getLastClearHistory();
            return !conversation.hasUnresolvedMucClear()
                    && (mucRetention == null || mucRetention.seconds() == mXmppConnectionService.getAutomaticMessageDeletionSeconds())
                    && clear.getTimestamp() == boundedClearAt && Objects.equals(clear.getReference(), boundedClearReference)
                    && account.getXmppConnection() == boundedConnection
                    && boundedConnection != null && boundedConnection.getConnectionAttemptGeneration() == boundedGeneration
                    && SecureContentCryptoSessionRuntimeV1.presentationGeneration() == boundedPrivacy
                    && ownsMembershipGeneration()
                    && conversation.getAccount() == account && !conversation.isMucExplicitlyLeft()
                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE;
        }

        private boolean ownsManualWrite() {
            return !deferredClosed && ownsBoundedWindow() && account.getStatus() == Account.State.ONLINE
                    && membershipOptions.online();
        }

        public boolean ownsMucResult() {
            if (recovery != null) {
                final var current = currentRecoveryMarker();
                return !deferredClosed && !recoveryFin.get() && ownsRecoveryMembership()
                        && ownsRecoveryRetention(recovery) && ownsCorrectionReplayPrivacy() && current != null
                        && Objects.equals(current.encoded(), recovery.marker.encoded())
                        && Objects.equals(current.clear(), recovery.marker.clear());
            }
            return boundedResults == null || ownsBoundedWindow()
                    && (deferredHistory == null || ownsDeferredHistory())
                    && (!identityRepair || ownsIdentityRepair());
        }

        public boolean ownsDeferredPublication(MamPersistenceBarrier.Result result) {
            if (deferredClosed || recoveryFin.get() || mXmppConnectionService.isShuttingDown()
                    || !muc() || conversation.getNextCounterpart() != null) return false;
            // The Result also fences page handoffs that seal the barrier without setting recoveryFin.
            return (recovery == null
                    ? ownsManualWrite() && hasCurrentMembership()
                        && (deferredHistory == null || ownsDeferredHistory()) && (!identityRepair || ownsIdentityRepair())
                    : ownsMucResult()) && result.isOpen();
        }

        /** Pure admission check used before a MAM result acquires a persistence reservation. */
        public boolean canReserveMamResult(Account source, Jid sender, boolean ownsInboundStream) {
            if (recovery == null) return source == account && validFrom(sender)
                    && (deferredHistory == null || ownsDeferredHistory())
                    && (!identityRepair || ownsIdentityRepair())
                    && (boundedResults == null || (ownsInboundStream && !recoveryFin.get() && ownsBoundedWindow()));
            return recoveryEnvelopeRejection(source, sender, ownsInboundStream) == null;
        }

        public boolean admitsRecoveryEnvelope(Account source, Jid sender, boolean ownsInboundStream, boolean fin) {
            if (recovery == null) return canReserveMamResult(source, sender, ownsInboundStream);
            if (!fin) observeTransport(MamDiagnostics.Transport.RESULT_RECEIVED);
            final MamDiagnostics.Transport denied =
                    recoveryEnvelopeRejection(source, sender, ownsInboundStream);
            if (denied == null) return true;
            synchronized (this) {
                recoveryActivity.rejected();
            }
            observeTransport(denied);
            return false;
        }

        private MamDiagnostics.Transport recoveryEnvelopeRejection(
                Account source, Jid sender, boolean ownsInboundStream) {
            if (source != account) return MamDiagnostics.Transport.RESULT_WRONG_ACCOUNT;
            if (!validFrom(sender)) return MamDiagnostics.Transport.RESULT_WRONG_SENDER;
            if (!ownsInboundStream || !recovery.ownsTransport(account)) {
                return MamDiagnostics.Transport.RESULT_WRONG_GENERATION;
            }
            if (!ownsMucResult()) return MamDiagnostics.Transport.RESULT_MEMBERSHIP_CHANGED;
            if (recoveryIq == null || recoveryFin.get()) return MamDiagnostics.Transport.RESULT_PAGE_CLOSED;
            return null;
        }

        public ContentPersistenceDiagnostics.Span beginPersistenceDiagnostic() {
            final var trace = mucQueryTrace;
            return trace == null ? null : ContentPersistenceDiagnostics.mamResult(trace.pass(), Math.max(1, ioAttempt));
        }

        public MamPersistenceBarrier.Result beginMamResult() {
            if (recovery == null) return persistence.beginResult();
            synchronized (this) {
                if (recoveryFin.get()) return null;
                final var result = persistence.beginResult();
                if (result != null) recoveryActivity.start(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                return result;
            }
        }

        /** True while this page still has results being durably persisted; the FIN's only wait gate. */
        public boolean hasInFlightPersistenceWork() {
            return persistence.hasInFlightWork();
        }

        /** Number of results of this page still awaiting durable persistence (diagnostics). */
        public int pendingPersistenceCount() {
            return persistence.pendingCount();
        }

        public void noteMamLocalWork(MamDiagnostics.LocalWork work) {
            if (recovery != null && eu.siacs.conversations.BuildConfig.DEBUG) localWork = work;
        }

        public void recoveryResultFinished() {
            if (recovery == null) return;
            synchronized (this) {
                recoveryActivity.end(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
            }
        }

        public boolean isDeferredHistoryPage() { return deferredHistory != null; }

        private boolean ownsDeferredHistory() {
            return !deferredClosed && ownsBoundedWindow() && account.getXmppConnection() == deferredConnection
                    && deferredConnection.getConnectionAttemptGeneration() == deferredGeneration
                    && account.getStatus() == Account.State.ONLINE
                    && conversation.getMucDeferredHistory().contains(deferredHistory);
        }

        public boolean acceptsHistoryTimestamp(Long archiveTimestamp) {
            final boolean accepted = acceptsHistoryTimestampInternal(archiveTimestamp);
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc()) scopeTimestamp(archiveTimestamp, accepted);
            return accepted;
        }

        private boolean acceptsHistoryTimestampInternal(Long archiveTimestamp) {
            if (isCorrectionLookup()) return archiveTimestamp != null && archiveTimestamp > 0 && archiveTimestamp >= start;
            if (identityRepair) {
                return archiveTimestamp != null && archiveTimestamp >= identityFloor
                        && (identityById || archiveTimestamp == start);
            }
            if (deferredHistory != null) return archiveTimestamp != null && start <= archiveTimestamp && archiveTimestamp <= end;
            if (manualPageState != null && (start > 0 || end > 0)) {
                return archiveTimestamp != null && archiveTimestamp >= start && (end == 0 || archiveTimestamp <= end);
            }
            final long floor = recovery == null ? Math.max(automaticMucFloor, getMucRetentionFloor())
                    : gapCursorLookup || recoveryPreview ? start : recovery.floor;
            if (floor <= 0) return true;
            if (archiveTimestamp == null || archiveTimestamp < floor) return false;
            oldestWindowTimestamp = Math.min(oldestWindowTimestamp, archiveTimestamp);
            newestWindowTimestamp = Math.max(newestWindowTimestamp, archiveTimestamp);
            return true;
        }

        public boolean recordRecoveryResult(String id) {
            final MamRecoveryPage results = recovery == null ? boundedResults : recoveryResults;
            return results == null || results.record(id, getRequestedPageSize());
        }

        private MucRecoveryState currentRecoveryMarker() {
            return recovery.reconnectGap ? conversation.getMucReconnectGap() : conversation.getMucRecoveryState();
        }

        private MamDiagnostics.Reason disconnectReason() {
            return transportFailure == MamDiagnostics.Reason.TRANSPORT_WRITE_FAILED
                    ? transportFailure : MamDiagnostics.Reason.RECONNECT;
        }

        private MamDiagnostics.Reason reportContentFailure() {
            return resultFailure == null ? priorAttemptFailure : resultFailure;
        }

        private MamDiagnostics.Reason reportReason() {
            final var failure = reportContentFailure();
            return switch (diagnosticReason) {
                case COMPLETE, WINDOW_COVERED, GAP_COVERED, NEXT, RECENT, FALLBACK -> diagnosticReason;
                default -> failure == null ? diagnosticReason : failure;
            };
        }

        private void noteBarrierFailure() {
            if (resultFailure != null || priorAttemptFailure != null) return;
            final var failure = persistence.failure();
            if (failure == null) return;
            noteRecoveryFailure(switch (failure) {
                case REJECTED -> MamDiagnostics.Reason.RESULT_REJECTED;
                case UNACKNOWLEDGED -> MamDiagnostics.Reason.RESULT_UNACKNOWLEDGED;
                case IN_FLIGHT -> MamDiagnostics.Reason.RESULT_IN_FLIGHT;
            });
        }

        public void observeCorrectionRevisionMismatch() {
            if (recovery != null) recovery.trace.correctionRevisionMismatch();
            else if (boundedResults != null) MamDiagnostics.correctionRevisionMismatch(conversation);
        }

        public void observeAmbiguousCorrectionDependency() {
            if (recovery != null) recovery.trace.ambiguousCorrectionDependency();
        }

        public CorrectionAdmission awaitCorrectionDependency(String archiveUid, CorrectionReplayIdentity identity,
                eu.siacs.conversations.entities.Message edit, String targetUuid, String storedEditSid,
                BooleanSupplier ownsResult) {
            if (excludesArchivedCorrection(identity.archiveTime())) return CorrectionAdmission.POLICY_SKIP;
            if (recovery == null || recoveryPreview || gapCursorLookup) return CorrectionAdmission.DEFERRED;
            // Unsupported stanzas retain the ordinary page rejection, without creating durable replay debt.
            if (!XmppConnectionService.canStageMamCorrection(edit)) return CorrectionAdmission.UNSUPPORTED;
            if (!identity.author().isVerified()) return CorrectionAdmission.AUTHOR_UNVERIFIED;
            final var obligation = new MamCorrectionObligation(version.namespace, archiveUid,
                    identity.sender(), identity.target(), identity.archiveTime(), identity.roomStanzaId(),
                    identity.occupantId(), identity.realSender(), targetUuid, storedEditSid, UUID.randomUUID().toString());
            final MamCorrectionObligation.Registration registration;
            try {
                registration = mXmppConnectionService.stageMamCorrection(conversation, obligation, edit,
                        () -> ownsResult.getAsBoolean() && ownsCorrectionRecovery());
            } catch (RuntimeException unavailable) {
                return CorrectionAdmission.NOT_DURABLE;
            }
            if (registration == null || !ownsResult.getAsBoolean() || !ownsCorrectionRecovery()) {
                return CorrectionAdmission.NOT_DURABLE;
            }
            final var stored = registration.obligation();
            if (registration.alreadySettled()) {
                removeCorrectionObligation(stored);
                return CorrectionAdmission.ALREADY_SETTLED;
            }
            recovery.pendingCorrections.put(archiveUid, stored);
            if (corrections == null) corrections = new CorrectionDependencies(recovery.privacyGeneration);
            if (corrections instanceof CorrectionDependencies dependencies) {
                addCorrectionDependency(dependencies, stored);
            }
            return CorrectionAdmission.DEFERRED;
        }

        private void addCorrectionDependency(CorrectionDependencies dependencies, MamCorrectionObligation correction) {
            final Predicate<CorrectionLookupCandidate> matches;
            final var author = correction.author();
            if (correction.waitsForOriginal()) {
                matches = !author.isVerified() ? null : candidate ->
                        candidate.target() == null && correction.target().equals(candidate.clientId())
                                && candidate.archiveTime() < correction.archiveTime()
                                && author.matches(candidate.author());
            } else {
                matches = correction.storedEditSid() == null || !author.isVerified() ? null : candidate ->
                        correction.storedEditSid().equals(candidate.roomStanzaId())
                                && correction.target().equals(candidate.target())
                                && author.matches(candidate.author());
            }
            dependencies.byUid.put(correction.uid(), new CorrectionDependency(correctionIdentity(correction),
                    () -> recovery.settledCorrections.containsKey(correction.uid()) || correctionDependencyReady(correction),
                    matches, correction.storedEditSid() != null));
        }

        private boolean correctionDependencyReady(MamCorrectionObligation correction) {
            final var database = mXmppConnectionService.databaseBackend;
            final var rows = database.getMamCorrectionTargets(conversation, correction.target(), correction.author());
            if (rows.size() > 1) observeAmbiguousCorrectionDependency();
            if (rows.size() != 1) return false;
            final var target = rows.get(0);
            if (target.isDeleted() || target.isDeferredArchiveHidden()) return false;
            final boolean dependencyPresent = correction.waitsForOriginal()
                    ? (target.getRoomStanzaId() != null || target.getMucMamArchiveUid() != null)
                            && target.getTimeSent() > 0 && target.getTimeSent() < correction.archiveTime()
                    : correction.targetUuid().equals(target.getUuid()) && target.latestCorrectionArchiveTime() > 0;
            return dependencyPresent && mXmppConnectionService.isMamMessagePersisted(target);
        }

        private boolean ownsCorrectionRecovery() {
            final var marker = currentRecoveryMarker();
            return !deferredClosed && isQueryActive(this) && ownsRecoveryMembership()
                    && ownsRecoveryRetention(recovery) && ownsCorrectionReplayPrivacy()
                    && marker != null && Objects.equals(marker.encoded(), recovery.marker.encoded())
                    && Objects.equals(marker.clear(), recovery.marker.clear());
        }

        private long correctionPolicyFloor() {
            return Math.max(recovery.retentionFloor, recovery.marker.lastClear().getTimestamp());
        }

        public boolean excludesArchivedCorrection(long archiveTime) {
            if (archiveTime <= 0) return false;
            final long floor = recovery == null
                    ? Math.max(getMucRetentionFloor(), boundedResults == null
                            ? conversation.getLastClearHistory().getTimestamp() : boundedClearAt)
                    : correctionPolicyFloor();
            return archiveTime < floor;
        }

        private CorrectionReplay replayCorrections(CorrectionReplayPlan plan) {
            final var replay = new CorrectionReplay(plan);
            replay.missing.removeAll(recovery.settledCorrections.keySet());
            return replay;
        }

        private CorrectionReplayIdentity correctionIdentity(MamCorrectionObligation correction) {
            return new CorrectionReplayIdentity(correction.sender(), correction.target(),
                    correction.archiveTime(), correction.roomStanzaId(), correction.occupantId(), correction.realSender());
        }

        public boolean isCorrectionLookup() { return corrections instanceof CorrectionLookup; }

        public boolean acceptsCorrectionLookupCandidate(CorrectionLookupCandidate candidate) {
            return corrections instanceof CorrectionLookup lookup
                    && ownsCorrectionReplayPrivacy()
                    && lookup.dependencies.byUid.values().stream().anyMatch(dependency ->
                            dependency.matches() != null && dependency.matches().test(candidate));
        }

        private CorrectionDependencies retryableCorrectionDependencies() {
            // Each failed result must be one of the recorded dependencies. The barrier counts
            // both rejected and unacknowledged results; mixed failures must keep the page blocked.
            return corrections instanceof CorrectionDependencies dependencies
                    && (resultFailure == MamDiagnostics.Reason.EDIT_TARGET_UNKNOWN
                        || resultFailure == MamDiagnostics.Reason.EDIT_STORED_ORDER_UNKNOWN)
                    && dependencies.byUid.size() == persistence.rejectedCount()
                    && !persistence.hasInFlightWork() ? dependencies : null;
        }

        private boolean ownsCorrectionReplayPrivacy() {
            if (recovery == null) return true;
            final long owner = recovery.privacyGeneration;
            if (!SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(owner)) return false;
            if (corrections instanceof CorrectionDependencies dependencies) {
                return dependencies.privacyGeneration == owner;
            }
            final var plan = correctionReplayPlan();
            return plan == null || plan.privacyGeneration() == owner;
        }

        private CorrectionReplayPlan correctionReplayPlan() {
            if (corrections instanceof CorrectionLookup lookup) return lookup.plan;
            if (corrections instanceof CorrectionReplay replay) return replay.plan;
            return null;
        }

        public boolean acceptsCorrectionReplay(String archiveUid, CorrectionReplayIdentity identity) {
            final var obligation = recovery == null || archiveUid == null
                    ? null : recovery.pendingCorrections.get(archiveUid);
            if (obligation != null && !correctionIdentity(obligation).equals(identity)) return false;
            final var settled = recovery == null || archiveUid == null ? null : recovery.settledCorrections.get(archiveUid);
            if (settled != null && !settled.equals(identity)) return false;
            final var plan = correctionReplayPlan();
            if (plan == null) return true;
            final var expected = plan.expected().get(archiveUid);
            return expected == null || expected.equals(identity);
        }

        public boolean isSettledCorrection(String archiveUid, CorrectionReplayIdentity identity) {
            return recovery != null && archiveUid != null && identity != null
                    && identity.equals(recovery.settledCorrections.get(archiveUid));
        }

        public void acknowledgeSettledCorrection(String archiveUid, CorrectionReplayIdentity identity) {
            if (recovery == null) return;
            recovery.settledCorrections.put(archiveUid, identity);
            forgetCorrectionRequirement(archiveUid);
        }

        public CorrectionReplayIdentity withdrawnCorrectionIdentity(String archiveUid) {
            final var stored = mXmppConnectionService.databaseBackend.getWithdrawnMamCorrection(
                    conversation, version.namespace, archiveUid);
            return stored == null ? null : correctionIdentity(stored);
        }

        public CorrectionAdmission retireWithdrawnCorrectionReplay(String archiveUid, BooleanSupplier ownsResult) {
            final var correction = recovery == null || archiveUid == null ? null : recovery.pendingCorrections.get(archiveUid);
            if (correction == null) return CorrectionAdmission.DEFERRED;
            try {
                if (!mXmppConnectionService.isMamCorrectionWithdrawn(conversation, correction)) {
                    return CorrectionAdmission.DEFERRED;
                }
                if (!mXmppConnectionService.settleWithdrawnMamCorrection(conversation, correction,
                        () -> ownsResult.getAsBoolean() && ownsCorrectionRecovery())) {
                    return CorrectionAdmission.NOT_DURABLE;
                }
                removeCorrectionObligation(correction);
                return CorrectionAdmission.ALREADY_SETTLED;
            } catch (RuntimeException unavailable) {
                return CorrectionAdmission.NOT_DURABLE;
            }
        }

        public boolean acceptsCorrectionTarget(String archiveUid, eu.siacs.conversations.entities.Message edit,
                eu.siacs.conversations.entities.Message target) {
            final var stored = recovery == null || archiveUid == null ? null : recovery.pendingCorrections.get(archiveUid);
            if (stored == null) return true;
            return (stored.targetUuid() == null || stored.targetUuid().equals(target.getUuid()))
                    && stored.author().matches(MucCorrectionAuthor.of(conversation, edit));
        }

        public boolean confirmCorrectionReplay(String archiveUid) {
            final var correction = recovery == null || archiveUid == null ? null : recovery.pendingCorrections.get(archiveUid);
            if (correction != null) {
                try {
                    if (!mXmppConnectionService.finishMamCorrection(conversation, correction, this::ownsCorrectionRecovery)) {
                        return false;
                    }
                } catch (RuntimeException unavailable) {
                    return false;
                }
                removeCorrectionObligation(correction);
            }
            if (corrections instanceof CorrectionReplay replay) replay.missing.remove(archiveUid);
            return true;
        }

        private void removeCorrectionObligation(MamCorrectionObligation correction) {
            acknowledgeSettledCorrection(correction.uid(), correctionIdentity(correction));
        }

        private void forgetCorrectionRequirement(String archiveUid) {
            recovery.pendingCorrections.remove(archiveUid);
            if (corrections instanceof CorrectionReplay replay) replay.missing.remove(archiveUid);
        }

        private void updateCorrectionsWaitingForOriginal() {
            if (!ownsCorrectionRecovery()) return;
            final long waiting = recovery.pendingCorrections.values().stream()
                    .filter(MamCorrectionObligation::waitsForOriginal).count();
            conversation.setMucCorrectionsWaitingForOriginal((int) waiting);
        }

        public synchronized void noteRecoveryFailure(MamDiagnostics.Reason reason) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc() && reason != null && scopeReasons.add(reason)) {
                scopeEvent(true, "event=MAM_RESULT_FAILURE reason=" + reason + " received_so_far=" + pageResultCount);
            }
            if ((recovery != null || boundedResults != null) && (resultFailure == null
                    || (resultFailure == MamDiagnostics.Reason.RECENT_FILTERED && reason != resultFailure)
                    || (reason == MamDiagnostics.Reason.OMEMO_PERSISTENCE
                        && resultFailure == MamDiagnostics.Reason.PARSER_FAILURE)
                    || (reason == MamDiagnostics.Reason.OMEMO_VAULT && reason != resultFailure)
                    || (isPersistenceFailure(reason) && isIdentityRejection(resultFailure)))) {
                resultFailure = reason;
                if (recovery != null) recovery.trace.contentFailure(reason);
            }
        }
        private HashSet<ReceiptRequest> pendingReceiptRequests = new HashSet<>();
        private HashSet<ReceiptRequest> receiptRequests = new HashSet<>();
        private int totalCount = 0;
        private volatile int pageResultCount;
        private volatile int storedInThisQuery;
        private int visibleInThisQuery;
        private final java.util.EnumSet<MamDiagnostics.Disposition> mucDispositions =
                java.util.EnumSet.noneOf(MamDiagnostics.Disposition.class);
        private volatile MamDiagnostics.RecoveryTrace mucQueryTrace;
        private final java.util.concurrent.atomic.AtomicBoolean mucQueryTraced = new java.util.concurrent.atomic.AtomicBoolean();

        private final long scopePageId = eu.siacs.conversations.BuildConfig.DEBUG ? MamDiagnostics.nextScopePageId() : 0;
        private MamDiagnostics.RecoveryTrace scopeOnlyTrace;
        private final java.util.EnumSet<MamDiagnostics.Reason> scopeReasons = java.util.EnumSet.noneOf(MamDiagnostics.Reason.class);
        private final java.util.EnumSet<MamDiagnostics.Transport> scopeTransport = java.util.EnumSet.noneOf(MamDiagnostics.Transport.class);
        private final java.util.EnumSet<MamDiagnostics.ArchiveIdentityOutcome> scopeIdentityOutcomes = java.util.EnumSet.noneOf(MamDiagnostics.ArchiveIdentityOutcome.class);
        private final java.util.EnumSet<MamDiagnostics.ArchivePersistence> scopeArchiveReasons = java.util.EnumSet.noneOf(MamDiagnostics.ArchivePersistence.class);
        private long scopeMinTime = Long.MAX_VALUE, scopeMaxTime;
        private int scopeTimeCount, scopeTimeMissing, scopeTimeRejected, scopeTimeBelow, scopeTimeAbove;

        // Debug-only trace, without changing the ownership or production trace admission.
        private synchronized MamDiagnostics.RecoveryTrace scopeTrace() {
            if (recovery != null) return recovery.trace;
            if (mucQueryTrace != null) return mucQueryTrace;
            if (scopeOnlyTrace == null) scopeOnlyTrace = MamDiagnostics.recoveryTrace(conversation, false);
            return scopeOnlyTrace;
        }

        private void scopeEvent(boolean critical, String event) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc()) {
                scopeTrace().scopeEvent(scopePageId, critical, event + " io=" + Math.max(1, ioAttempt));
            }
        }

        private void scopeCheckpoint(String kind, String state, boolean accepted) {
            if (eu.siacs.conversations.BuildConfig.DEBUG && muc()) {
                scopeTrace().scopeCheckpoint(scopePageId, Math.max(1, ioAttempt), kind, state, accepted);
            }
        }

        private synchronized void scopeTimestamp(Long stamp, boolean accepted) {
            scopeTimeCount++;
            if (!accepted) scopeTimeRejected++;
            if (stamp == null || stamp <= 0) scopeTimeMissing++;
            else {
                scopeMinTime = Math.min(scopeMinTime, stamp);
                scopeMaxTime = Math.max(scopeMaxTime, stamp);
                if (start > 0 && stamp < start) scopeTimeBelow++;
                if (end > 0 && stamp > end) scopeTimeAbove++;
            }
            if (!accepted && scopeTimeRejected == 1) {
                scopeEvent(true, "event=MAM_SCOPE_TIMESTAMP accepted=false age_days="
                        + MamDiagnostics.ageDays(stamp == null ? -1 : stamp, System.currentTimeMillis())
                        + " missing=" + (stamp == null || stamp <= 0));
            }
        }

        private synchronized void scopeSummary(String stage, boolean durable) {
            if (!eu.siacs.conversations.BuildConfig.DEBUG || !muc()) return;
            final long clock = System.currentTimeMillis();
            scopeEvent(!durable || diagnosticReason == MamDiagnostics.Reason.CHECKPOINT,
                    "event=MAM_SCOPE_RESULT stage=" + stage + " purpose=" + getMucHistoryPurpose()
                    + " deferred=" + isDeferredHistoryPage() + " preview=" + recoveryPreview
                    + " cursor_source=" + diagnosticCursorSource()
                    + " device_start_age_days=" + MamDiagnostics.ageDays(start, clock)
                    + " device_end_age_days=" + MamDiagnostics.ageDays(end, clock)
                    + " received=" + pageResultCount + " stored_new=" + storedInThisQuery + " visible_new=" + visibleInThisQuery
                    + " filtered=" + persistence.filteredCount() + " rejected=" + persistence.rejectedCount()
                    + " durable=" + durable + " barrier=" + persistence.failure() + " reason=" + reportReason()
                    + " terminal_reason=" + diagnosticReason + " result_failure=" + resultFailure
                    + " ts_checked=" + scopeTimeCount + " ts_missing=" + scopeTimeMissing
                    + " ts_rejected=" + scopeTimeRejected + " ts_below_start=" + scopeTimeBelow
                    + " ts_above_end=" + scopeTimeAbove + " device_oldest_age_days="
                    + MamDiagnostics.ageDays(scopeMinTime == Long.MAX_VALUE ? -1 : scopeMinTime, clock)
                    + " device_youngest_age_days=" + MamDiagnostics.ageDays(scopeMaxTime == 0 ? -1 : scopeMaxTime, clock));
        }

        private void scopeFin(Element fin) {
            final Element rsm = fin.findChild("set", "http://jabber.org/protocol/rsm");
            final String finId = fin.getAttribute("queryid");
            scopeEvent(false, "event=MAM_SCOPE_FIN complete=" + MamDiagnostics.finFlag(fin.getAttribute("complete"))
                    + " stable=" + MamDiagnostics.finFlag(fin.getAttribute("stable"))
                    + " query_id=" + (finId == null ? "ABSENT" : getQueryId().equals(finId) ? "MATCH" : "MISMATCH")
                    + " rsm=" + (rsm != null) + " first=" + (rsm != null && rsm.findChild("first") != null)
                    + " last=" + (rsm != null && rsm.findChild("last") != null)
                    + " received=" + pageResultCount + " pending=" + persistence.hasInFlightWork()
                    + " barrier=" + persistence.failure());
        }

        private void traceMucQuery() {
            if (!eu.siacs.conversations.BuildConfig.DEBUG || !muc()) return;
            if (mucQueryTrace == null)
                mucQueryTrace = scopeTrace();
            mucQueryTrace.mucQuery(this, ioAttempt == 0 ? 1 : ioAttempt);
            final long clock = System.currentTimeMillis();
            scopeEvent(false, "event=MAM_SCOPE_QUERY purpose=" + getMucHistoryPurpose() + " direction=" + pagingOrder
                    + " preview=" + recoveryPreview + " deferred=" + isDeferredHistoryPage() + " identity_repair=" + identityRepair
                    + " cursor_source=" + diagnosticCursorSource() + " max=" + getRequestedPageSize()
                    + " device_start_age_days=" + MamDiagnostics.ageDays(start, clock)
                    + " device_end_age_days=" + MamDiagnostics.ageDays(end, clock)
                    + (deferredHistory == null ? "" : " deferred_start_age_days=" + MamDiagnostics.ageDays(deferredHistory.start(), clock)
                        + " deferred_end_age_days=" + MamDiagnostics.ageDays(deferredHistory.end(), clock)
                        + " deferred_cursor_floor_age_days=" + MamDiagnostics.ageDays(deferredHistory.cursorFloor(), clock)
                        + " deferred_rejected=" + deferredHistory.rejected()));
        }

        private void traceMucQueryResult(boolean durable) {
            final var trace = mucQueryTrace;
            if (trace != null && mucQueryTraced.compareAndSet(false, true)) {
                scopeSummary("PAGE", durable);
                final String dispositions;
                synchronized (mucDispositions) {
                    dispositions = mucDispositions.isEmpty() ? "UNCLASSIFIED" : mucDispositions.stream()
                            .map(Enum::name).collect(java.util.stream.Collectors.joining(","));
                }
                trace.mucQueryResult(ioAttempt == 0 ? 1 : ioAttempt, pageResultCount, storedInThisQuery,
                        durable, reportReason(), visibleInThisQuery, dispositions, persistence.filteredCount(),
                        persistence.rejectedCount());
            }
        }

        public void noteMucResult(MamPersistenceBarrier.Result result, MamDiagnostics.Disposition disposition) {
            if (result != null && (disposition == MamDiagnostics.Disposition.CONTROL
                    || disposition == MamDiagnostics.Disposition.POLICY
                    || disposition == MamDiagnostics.Disposition.PREVIEW_FILTERED)) {
                result.markFiltered(disposition == MamDiagnostics.Disposition.PREVIEW_FILTERED);
            }
            if (mucQueryTrace != null) {
                synchronized (mucDispositions) { mucDispositions.add(disposition); }
            }
        }

        public void noteVisibleMessage() {
            visibleInThisQuery++;
        }

        public int getVisibleInThisQuery() {
            return visibleInThisQuery;
        }

        private int deferredStored;
        private int deferredReplayed;
        private int deferredResolved;

        public synchronized void noteDeferredArchive(boolean replay, boolean resolved) {
            if (replay) deferredReplayed++;
            else deferredStored++;
            if (resolved) deferredResolved++;
        }

        private synchronized void traceDeferredArchive(boolean checkpointed, boolean covered) {
            if (recovery == null) return;
            recovery.trace.deferredArchive(deferredStored, deferredReplayed, deferredResolved,
                    conversation.getUnavailableDeferredMamArchiveCount(), checkpointed, covered);
        }

        public void noteStoredMessage() {
            if (mucQueryTrace != null || recovery != null) storedInThisQuery++;
        }
        private int actualCount = 0;
        private int actualInThisQuery = 0;
        private long start;
        private final long fallbackStart;
        private long end;
        private final String queryId;
        private String reference = null;
        private boolean cursorFallbackAttempted = false;
        private long cursorFallbackEnd = 0L;
        private long earliestResultTimestamp = Long.MAX_VALUE;
        private long automaticMucFloor;
        private MucDeferredHistory deferredHistory;
        private XmppConnection deferredConnection;
        private long deferredGeneration;
        private volatile boolean deferredClosed;
        private long oldestWindowTimestamp = Long.MAX_VALUE;
        private long newestWindowTimestamp = Long.MIN_VALUE;
        private final Account account;
        private Conversation conversation;
        private PagingOrder pagingOrder = PagingOrder.NORMAL;
        private XmppConnectionService.OnMoreMessagesLoaded callback = null;
        private boolean catchup = true;
        public final Version version;


        Query(Conversation conversation, MamReference start, long end, boolean catchup) {
            this(conversation.getAccount(), Version.get(conversation.getAccount(), conversation), catchup ? start : start.timeOnly(), end);
            this.conversation = conversation;
            if (conversation.getMode() == Conversation.MODE_MULTI) {
                this.membershipOptions = conversation.getMucOptions();
                this.membershipGeneration = membershipOptions.getJoinAttempt().getMembershipGeneration();
            }
            this.boundedConnection = account.getXmppConnection();
            this.boundedGeneration = boundedConnection == null ? 0 : boundedConnection.getConnectionAttemptGeneration();
            this.boundedPrivacy = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
            final MamReference clear = conversation.getLastClearHistory();
            this.boundedClearAt = clear.getTimestamp();
            this.boundedClearReference = clear.getReference();
            this.pagingOrder = catchup ? PagingOrder.NORMAL : PagingOrder.REVERSE;
            this.catchup = catchup;
        }

        Query(Account account, MamReference start, long end) {
            this(account, Version.get(account), start, end);
        }

        Query(Account account, Version version, MamReference start, long end) {
            this.account = account;
            this.fallbackStart = start.getTimestamp();
            if (start.getReference() != null) {
                this.reference = start.getReference();
            } else {
                this.start = start.getTimestamp();
            }
            this.end = end;
            this.queryId = new BigInteger(50, SECURE_RANDOM).toString(32);
            this.version = version;
        }

        private Query page(String reference) {
            Query query =
                    new Query(
                            this.account,
                            this.version,
                            new MamReference(this.fallbackStart, reference),
                            this.end);
            query.conversation = conversation;
            query.copyBoundedOwner(this);
            query.mucHistoryPurpose = mucHistoryPurpose;
            query.automaticMucFloor = automaticMucFloor;
            if (automaticMucFloor > 0) query.start = automaticMucFloor;
            query.persistence = persistence.nextPage();
            query.notificationDelivery = notificationDelivery;
            query.notificationGeneration = notificationGeneration;
            query.notificationCandidates = notificationCandidates;
            query.totalCount = totalCount;
            query.actualCount = actualCount;
            query.pendingReceiptRequests = pendingReceiptRequests;
            query.receiptRequests = receiptRequests;
            query.callback = callback;
            query.catchup = catchup;
            query.cursorFallbackAttempted = cursorFallbackAttempted;
            query.cursorFallbackEnd = cursorFallbackEnd;
            return query;
        }

        private void copyBoundedOwner(Query previous) {
            membershipOptions = previous.membershipOptions;
            membershipGeneration = previous.membershipGeneration;
            boundedConnection = previous.boundedConnection;
            boundedGeneration = previous.boundedGeneration;
            boundedPrivacy = previous.boundedPrivacy;
            boundedClearAt = previous.boundedClearAt;
            boundedClearReference = previous.boundedClearReference;
            mucRetention = previous.mucRetention;
            unstableRetry = previous.unstableRetry;
            manualPageState = previous.manualPageState;
            bootstrapMarker = previous.bootstrapMarker;
            manualRetention = previous.manualRetention;
            rejectedManualCursor = previous.rejectedManualCursor;
        }

        private Query retryWithoutReference() {
            final long retryEnd =
                    pagingOrder == PagingOrder.REVERSE && cursorFallbackEnd > 0
                            ? cursorFallbackEnd
                            : this.end;
            final Query query =
                    new Query(
                            this.account,
                            this.version,
                            new MamReference(this.fallbackStart),
                            retryEnd);
            query.conversation = conversation;
            query.copyBoundedOwner(this);
            query.mucHistoryPurpose = mucHistoryPurpose;
            query.automaticMucFloor = automaticMucFloor;
            if (automaticMucFloor > 0) query.start = automaticMucFloor;
            query.persistence = persistence.nextPage();
            query.notificationDelivery = notificationDelivery;
            query.notificationGeneration = notificationGeneration;
            query.notificationCandidates = notificationCandidates;
            query.pagingOrder = pagingOrder;
            query.actualCount = actualCount;
            query.pendingReceiptRequests = pendingReceiptRequests;
            query.receiptRequests = receiptRequests;
            query.callback = callback;
            query.catchup = catchup;
            if (query.notificationDelivery == MamNotificationDelivery.FORWARD_UNSEEN)
                query.notificationDelivery = MamNotificationDelivery.SILENT_UNSEEN;
            query.cursorFallbackAttempted = true;
            query.cursorFallbackEnd = cursorFallbackEnd;
            return query;
        }

        boolean canRetryWithoutReference() {
            if (reference == null || cursorFallbackAttempted || !persistence.canFallback()
                    || (boundedResults != null && pageResultCount > 0)) {
                return false;
            }
            return pagingOrder == PagingOrder.NORMAL
                    ? deferredHistory != null || fallbackStart > 0
                    : manualPageState != null || cursorFallbackEnd > 0;
        }

        long getFallbackStart() {
            return fallbackStart;
        }

        public void recordResultTimestamp(final long timestamp) {
            if (timestamp > 0 && timestamp < earliestResultTimestamp) {
                earliestResultTimestamp = timestamp;
            }
        }

        public void removePendingReceiptRequest(ReceiptRequest receiptRequest) {
            if (!this.pendingReceiptRequests.remove(receiptRequest)) {
                this.receiptRequests.add(receiptRequest);
            }
        }

        public void addPendingReceiptRequest(ReceiptRequest receiptRequest) {
            this.pendingReceiptRequests.add(receiptRequest);
        }

        public boolean isLegacy() {
            return version.legacy;
        }

        public boolean safeToExtractTrueCounterpart() {
            return muc() && !isLegacy();
        }

        public Query next(String reference) {
            Query query = page(reference);
            query.pagingOrder = PagingOrder.NORMAL;
            return query;
        }

        Query prev(String reference) {
            Query query = page(reference);
            query.pagingOrder = PagingOrder.REVERSE;
            if (earliestResultTimestamp != Long.MAX_VALUE) {
                query.cursorFallbackEnd = earliestResultTimestamp;
            }
            return query;
        }

        public String getReference() {
            return reference;
        }

        public PagingOrder getPagingOrder() {
            return this.pagingOrder;
        }

        public String getQueryId() {
            return queryId;
        }

        public Jid getWith() {
            return conversation == null ? null : conversation.getJid().asBareJid();
        }

        public boolean muc() {
            return conversation != null && conversation.getMode() == Conversation.MODE_MULTI;
        }

        public int getRequestedPageSize() {
            if (identityRepair) return MAX_IDENTITY_PAGE_SIZE;
            if (recoveryPreview)
                return requestedPageSize(true, Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT, false);
            return requestedPageSize(
                    muc(),
                    Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT,
                    catchup);
        }

        public long getStart() {
            return start;
        }

        public boolean isCatchup() {
            return catchup;
        }

        public void setCallback(XmppConnectionService.OnMoreMessagesLoaded callback) {
            this.callback = callback;
        }

        public void callback(boolean done) {
            callback(done, true);
        }

        public void callback(boolean done, boolean terminal) {
            if (this.callback != null) {
                if (actionResult != null) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG && muc()) {
                        scopeEvent(actionResult == HistoryActionResult.PERSISTENCE_FAILURE,
                                "event=MAM_ACTION_RESULT source=QUERY_CALLBACK result=" + actionResult);
                    }
                    MamDiagnostics.action(actionResult);
                    this.callback.onHistoryActionResult(actionResult, conversation);
                }
                this.callback.onMoreMessagesLoaded(boundedResults == null ? actualCount : visibleInThisQuery,
                        conversation, terminal);
            }
        }

        public long getEnd() {
            return end;
        }

        public Conversation getConversation() {
            return conversation;
        }

        public Account getAccount() {
            return this.account;
        }

        public void incrementMessageCount() {
            this.totalCount++;
            this.pageResultCount++;
            this.diagnostics.received();
        }

        public void incrementActualMessageCount() {
            this.actualInThisQuery++;
            this.actualCount++;
        }

        int getTotalCount() {
            return this.totalCount;
        }

        int getActualMessageCount() {
            return this.actualCount;
        }

        public int getActualInThisQuery() {
            return this.actualInThisQuery;
        }

        public boolean validFrom(Jid from) {
            if (muc()) {
                return getWith().equals(from);
            } else {
                return (from == null) || account.getJid().asBareJid().equals(from.asBareJid());
            }
        }

        @NonNull
        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            if (this.muc()) {
                builder.append("to=");
                builder.append(this.getWith().toString());
            } else {
                builder.append("with=");
                if (this.getWith() == null) {
                    builder.append("*");
                } else {
                    builder.append(getWith().toString());
                }
            }
            if (this.start != 0) {
                builder.append(", start=");
                builder.append(AbstractGenerator.getTimestamp(this.start));
            }
            if (this.end != 0) {
                builder.append(", end=");
                builder.append(AbstractGenerator.getTimestamp(this.end));
            }
            builder.append(", order=").append(pagingOrder.toString());
            if (this.reference != null) {
                if (this.pagingOrder == PagingOrder.NORMAL) {
                    builder.append(", after=");
                } else {
                    builder.append(", before=");
                }
                builder.append(this.reference);
            }
            builder.append(", catchup=").append(catchup);
            builder.append(", ns=").append(version.namespace);
            return builder.toString();
        }

        boolean hasCallback() {
            return this.callback != null;
        }
    }
}
