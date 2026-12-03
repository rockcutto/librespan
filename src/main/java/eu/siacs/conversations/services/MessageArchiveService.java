package eu.siacs.conversations.services;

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
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversation.MucDeferredHistory;
import eu.siacs.conversations.entities.Conversation.MucRecoveryProgress;
import eu.siacs.conversations.entities.Conversation.MucRecoveryState;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.ReceiptRequest;
import eu.siacs.conversations.generator.AbstractGenerator;
import eu.siacs.conversations.persistance.DatabaseBackend.MamIdentityTarget;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.services.XmppConnectionService.HistoryActionResult;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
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
    private final XmppConnectionService mXmppConnectionService;

    private final HashSet<Query> queries = new HashSet<>();
    private final ArrayList<Query> pendingQueries = new ArrayList<>();
    private final WeakHashMap<Conversation, String> lastIdentityTarget = new WeakHashMap<>();
    private final WeakHashMap<XmppConnection, Map<Jid, ArchiveClock>> archiveClocks = new WeakHashMap<>();
    // Classification can extrapolate a verified sample with elapsed time even after
    // the transport cache expires. Failed refreshes never replace that sample.
    private final WeakHashMap<Account, Map<Jid, ArchiveClock>> unresolvedClocks = new WeakHashMap<>();
    private static final long ARCHIVE_CLOCK_TTL_MS = 60_000;
    private static final long ARCHIVE_CLOCK_TIMEOUT_SECONDS = 3;
    static final String ENTITY_TIME = "urn:xmpp:time";

    private record ArchiveClock(long utc, long elapsed, long generation, String source) {
        long now(long monotonicNow) { return utc == 0 ? 0 : utc + monotonicNow - elapsed; }
    }

    private ArchiveClock cachedArchiveClock(Conversation room) {
        final var connection = room.getAccount().getXmppConnection();
        if (connection == null) return null;
        synchronized (archiveClocks) {
            final var services = archiveClocks.get(connection);
            final var sample = services == null ? null : services.get(room.getJid().getDomain());
            if (sample == null || connection.getConnectionAttemptGeneration() != sample.generation()
                    || SystemClock.elapsedRealtime() - sample.elapsed() > ARCHIVE_CLOCK_TTL_MS) return null;
            return sample;
        }
    }

    private boolean hasTrustedArchiveClock(Conversation room) {
        final var clock = cachedArchiveClock(room);
        return clock != null && clock.utc() != 0;
    }

    long currentUnresolvedFloor(Conversation room) {
        synchronized (archiveClocks) {
            final var services = unresolvedClocks.get(room.getAccount());
            final var clock = services == null ? null : services.get(room.getJid().getDomain());
            // With no verified clock in this process, unresolved rows cannot be aged out.
            return clock == null ? 0 : mucAutomaticCutoff(clock.now(SystemClock.elapsedRealtime()));
        }
    }

    private void resolveArchiveClock(Conversation room, Consumer<ArchiveClock> callback) {
        final var cached = cachedArchiveClock(room);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        final var account = room.getAccount();
        final var connection = account.getXmppConnection();
        final var service = room.getJid().getDomain();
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
                        unresolvedClocks.computeIfAbsent(account, ignored -> new HashMap<>()).put(service, sample);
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
    private static final long RECOVERY_MAX_MS = 90_000;
    private static final int RECOVERY_RETRY_LIMIT = 2;
    private static final int GAP_CURSOR_LOOKUP_MAX_PAGES = 8;

    // The result parser and IQ deadline can run on different threads. Track only admitted
    // results and local work, without changing the connection's stream-reader ordering.
    private static final class RecoveryActivity {
        private long sent, progress, busySince, localMillis;
        private int admitted, processing, rejected;
        private boolean acknowledged;

        synchronized void sent(long now) {
            sent = now;
            progress = Math.max(progress, now);
        }

        synchronized void rejected() { rejected++; }

        synchronized void acknowledged(long now) {
            acknowledged = true;
            progress = now;
        }

        synchronized void start(long now) {
            admitted++;
            if (processing++ == 0) busySince = now;
        }

        synchronized void end(long now) {
            if (--processing == 0) localMillis += now - busySince;
            progress = now;
        }

        synchronized Deadline deadline(long now, boolean transportEnded) {
            final long hardRemaining = RECOVERY_MAX_MS - (now - sent);
            final long idleRemaining = RECOVERY_IDLE_MS - (now - progress);
            final long wait = Math.min(hardRemaining, processing > 0 ? 1_000 : idleRemaining);
            final var reason = processing > 0 ? MamDiagnostics.Reason.TIMEOUT_LOCAL_PROCESSING
                    : admitted == 0 && rejected != 0 ? MamDiagnostics.Reason.RESULT_REJECTED_BY_CLIENT
                    : admitted == 0 && !acknowledged ? MamDiagnostics.Reason.TIMEOUT_NO_RESULT
                    : MamDiagnostics.Reason.TIMEOUT_AWAITING_FIN;
            return new Deadline(transportEnded ? 0 : wait, reason, admitted, processing,
                    localMillis + (processing == 0 ? 0 : now - busySince));
        }

        record Deadline(long waitMillis, MamDiagnostics.Reason reason, int admitted,
                        int processing, long localMillis) {}
    }

    interface RecoveryWriter {
        boolean write(MucRecoveryState expected, long floor, String namespace,
                MucRecoveryProgress progress, MucDeferredHistory skipped, MamDiagnostics.RecoveryTrace trace,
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
        MucDeferredHistory skipped;
        boolean resetCursor;
        int cursorRestarts;
        int cursorOnlyPages;
        int retries;
        final java.util.concurrent.atomic.AtomicLong ioAttempts = new java.util.concurrent.atomic.AtomicLong();
        int gapLookupPages;
        String gapLookupRoomId;
        Jid gapLookupSender;
        final HashSet<String> gapLookupCursors = new HashSet<>();
        final HashSet<String> rejectedGapCursors = new HashSet<>();

        Recovery(Conversation room, MucRecoveryState marker, long floor, long deviceCutoff, String anchorCursor, MucRecoveryProgress saved,
                 boolean clockClipped, long archiveNow, long retentionSeconds, long retentionFloor,
                 MucDeferredHistory skipped, XmppConnection connection, RecoveryWriter writer,
                 java.util.function.Consumer<XmppConnectionService.HistoryActionResult> completed) {
            this.marker = marker;
            this.reconnectGap = marker.isReconnectGap();
            this.trace = MamDiagnostics.recoveryTrace(room, reconnectGap);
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
            if (reconnectGap && progress.rejectedAfter() && progress.after() != null) {
                rejectedGapCursors.add(progress.after());
            }
            this.initialCursor = progress.rejectedAfter() ? alternateCursor() : progress.after();
            if (initialCursor != null) cursors.add(initialCursor);
        }

        String alternateCursor() {
            return progress.rejectedAnchor() || Objects.equals(anchorCursor, progress.after())
                    ? null : anchorCursor;
        }

        boolean needsAnchorProof() {
            return progress.rejectedAfter() && anchorCursor != null && alternateCursor() == null;
        }

        boolean ownsTransport(Account account) {
            return account.getXmppConnection() == connection
                    && connection.getConnectionAttemptGeneration() == connectionGeneration
                    && SecureContentCryptoSessionRuntimeV1.presentationGeneration() == privacyGeneration;
        }
    }

    void catchupMUCRecovery(final Conversation room, final MucRecoveryState marker,
            final RecoveryWriter writer,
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
        resolveArchiveClock(room, clock -> {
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
            startMucRecovery(room, marker, writer, completed, clock);
        });
    }

    boolean canRecoverOlderRange(Conversation room, MucRecoveryState marker) {
        if (hasTrustedArchiveClock(room)) return true;
        final long floor = Math.max(0, Math.max(marker.lastClear().getTimestamp(),
                mXmppConnectionService.getAutomaticMessageDeletionDate()));
        final var progress = untimedRecoveryStart(marker, floor, Version.get(room.getAccount(), room).namespace);
        return progress != null && progress.after() != null && !progress.rejectedAfter();
    }

    private static MucRecoveryProgress untimedRecoveryStart(MucRecoveryState marker, long floor, String namespace) {
        final var cursorOnly = marker.progress(floor, namespace, true);
        if (cursorOnly != null && (cursorOnly.continuousFromAnchor()
                || cursorOnly.rejectedAfter() || cursorOnly.rejectedAnchor())) {
            return cursorOnly;
        }
        final String rawCursor = marker.anchor().getReference();
        final var previous = marker.progress(Long.MAX_VALUE, namespace);
        if (marker.anchor().getTimestamp() >= floor && rawCursor != null && !rawCursor.isBlank()
                && rawCursor.length() <= 1024 && (previous == null || (!previous.rejectedAnchor()
                    && (!previous.rejectedAfter() || !rawCursor.equals(previous.after()))))) {
            // Legacy checkpoints do not prove which lower boundary was used. Revalidate
            // from the original marker when possible; durable rows will deduplicate.
            return new MucRecoveryProgress(rawCursor, false, 0, 0, false, false, true, true);
        }
        return cursorOnly == null ? marker.progress(floor, namespace) : cursorOnly;
    }

    private void startMucRecovery(Conversation room, MucRecoveryState marker, RecoveryWriter writer,
            Consumer<HistoryActionResult> completed, ArchiveClock clock) {
        final long now = clock.now(SystemClock.elapsedRealtime());
        final boolean untrusted = now == 0;
        final long cutoff = untrusted ? 0 : mucAutomaticCutoff(now);
        final long retentionSeconds = mXmppConnectionService.getAutomaticMessageDeletionSeconds();
        final long retentionFloor = mXmppConnectionService.getAutomaticMessageDeletionDate();
        final long policyFloor = Math.max(0, Math.max(marker.lastClear().getTimestamp(), retentionFloor));
        final long anchorTime = marker.anchor().getTimestamp();
        final String rawCursor = marker.anchor().getReference();
        final boolean validCursor = rawCursor != null && !rawCursor.isBlank() && rawCursor.length() <= 1024;
        // A cursor-based pass keeps its server ordering. Wall time determines only when to
        // defer a prefix, never whether that prefix was covered.
        final Query query = new Query(room, new MamReference(policyFloor), 0, true);
        final var previous = marker.progress(Long.MAX_VALUE, query.version.namespace);
        final boolean timestampFallback = previous != null && previous.deferredUntil() > 0;
        final boolean futureAnchor = !untrusted && anchorTime > now;
        final boolean clockClipped = !untrusted && (anchorTime < cutoff || futureAnchor || !validCursor || timestampFallback)
                && cutoff > policyFloor;
        final String anchorCursor = !untrusted && validCursor && (!clockClipped || futureAnchor && !timestampFallback)
                && anchorTime >= policyFloor ? rawCursor : null;
        final long floor = clockClipped ? cutoff : policyFloor;
        query.start = floor;
        final var saved = untrusted ? untimedRecoveryStart(marker, floor, query.version.namespace)
                : marker.progress(floor, query.version.namespace);
        final var original = marker.progress(policyFloor, query.version.namespace);
        final long alreadyDeferred = previous == null ? 0 : previous.deferredUntil();
        final long firstUnrequested = Math.max(policyFloor, alreadyDeferred);
        final String manualCursor = alreadyDeferred != 0 ? null
                : original != null && original.after() != null && !original.rejectedAfter() ? original.after()
                    : validCursor && !futureAnchor && anchorTime >= policyFloor
                            && (previous == null || (!previous.rejectedAnchor()
                                && (!previous.rejectedAfter() || !rawCursor.equals(previous.after()))))
                            ? rawCursor : null;
        final MucDeferredHistory skipped = clockClipped && firstUnrequested < floor
                ? new MucDeferredHistory(firstUnrequested, floor, query.version.namespace, manualCursor, marker.clear())
                : null;
        final var recovery = new Recovery(room, marker, floor, cutoff, anchorCursor, saved, clockClipped, now,
                retentionSeconds, retentionFloor, skipped,
                room.getAccount().getXmppConnection(), writer, completed);
        query.recovery = recovery;
        query.recoveryResults = new MamRecoveryPage();
        // The optional newest preview is useful for a still-current older gap.
        // An expired/zero anchor starts directly in the bounded automatic range.
        query.recoveryPreview = untrusted
                ? recovery.initialCursor == null || recovery.progress.rejectedAfter()
                : !recovery.reconnectGap && !clockClipped && saved == null && anchorTime >= policyFloor
                    && anchorTime > 0 && (anchorCursor == null
                    || anchorTime < now - java.util.concurrent.TimeUnit.DAYS.toMillis(1));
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
        recovery.trace.start(saved == null ? 0 : saved.pages(), query.recoveryPreview);
        recovery.trace.automaticWindow(anchorTime < cutoff, saved != null, query.reference != null);
        recovery.trace.archiveClock(clock.source(),
                untrusted ? (query.recoveryPreview ? "LATEST_PAGE" : "CURSOR_ONLY") : "NONE");
        if (!untrusted && recovery.progress.rejectedAfter()) recovery.cursorRestarts = 1;
        if (!untrusted && recovery.needsAnchorProof()) recoverRejectedAnchor(query);
        else execute(query);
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
        final long floor = Math.max(range.start(), mXmppConnectionService.getAutomaticMessageDeletionDate());
        if (floor >= range.end()) return null;
        final Query page = new Query(room, new MamReference(floor), range.end() - 1, false);
        page.pagingOrder = PagingOrder.NORMAL;
        page.mucHistoryPurpose = MucHistoryPurpose.MANUAL_PAGE;
        page.reference = page.version.namespace.equals(range.namespace()) && floor == range.start() ? range.after() : null;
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

    private void prepareIdentityRepair(Query page) {
        if (!isQueryActive(page)) return;
        if (!page.ownsIdentityRepair()) {
            finishTerminalQuery(page, false);
            return;
        }
        final Conversation room = page.conversation;
        final long floor = Math.max(currentUnresolvedFloor(room),
                Math.max(page.boundedClearAt, mXmppConnectionService.getAutomaticMessageDeletionDate()));
        final boolean extended = room.getMucOptions().hasFeature(Namespace.MESSAGE_ARCHIVE_MANAGEMENT_EXTENDED);
        page.identityById = extended;
        final String afterUid;
        synchronized (queries) {
            afterUid = lastIdentityTarget.getOrDefault(room, "");
        }
        List<MamIdentityTarget> targets;
        try {
            final var database = mXmppConnectionService.databaseBackend;
            targets = database.getMamIdentityTargets(room, floor, afterUid, 1);
            if (targets.isEmpty() && !afterUid.isEmpty()) {
                targets = database.getMamIdentityTargets(room, floor, "", 1);
            }
        } catch (RuntimeException unavailable) {
            finishTerminalQuery(page, false);
            return;
        }
        if (targets.isEmpty() || !page.ownsIdentityRepair()) {
            finishTerminalQuery(page, false);
            return;
        }
        // An extended query for several UIDs can fail in full when just one has expired.
        final MamIdentityTarget target = targets.get(0);
        synchronized (queries) {
            if (!queries.contains(page)) return;
            lastIdentityTarget.put(room, target.uid());
            page.identityTargets = List.of(target.uid());
        }
        page.start = extended ? floor : target.timestamp();
        page.end = extended ? 0 : page.start;
        if (extended) page.pagingOrder = PagingOrder.NORMAL;
        mXmppConnectionService.updateConversationUi();
        execute(page);
    }

    private Query query(Conversation conversation, MamReference start, long end, boolean allowCatchup,
            final MucHistoryPurpose purpose,
            final java.util.function.BiConsumer<Boolean, Boolean> completed,
            final XmppConnectionService.OnMoreMessagesLoaded callback, final boolean hasBoundary) {
        if (conversation.getNextCounterpart() != null) return null;
        final Query query;
        Query reverseCatchup = null;
        final boolean manualMuc = purpose == MucHistoryPurpose.MANUAL_PAGE
                && conversation.getMode() == Conversation.MODE_MULTI;
        final boolean bounded = purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP || manualMuc;
        final long clearAt = bounded ? conversation.getLastClearHistory().getTimestamp() : 0;
        if (end != 0 && start.greaterThan(end)) return null;
        final MamReference startActual = MamReference.max(start, mXmppConnectionService.getAutomaticMessageDeletionDate());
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
                            mXmppConnectionService.getAutomaticMessageDeletionDate()));
            final MamReference recent = MamReference.max(startActual, cutoff);
            final long floor = recent.getTimestamp() <= now ? recent.getTimestamp() : cutoff;
            if (end != 0 && floor > end) return null;
            query = new Query(conversation, recent, end, true);
            query.automaticMucFloor = floor;
            query.start = floor;
        } else if (start.getTimestamp() == 0) {
            query = new Query(conversation, startActual, end, false);
            query.reference = !manualMuc && completed == null && hasBoundary && conversation.countMessages() > 0
                    ? conversation.getFirstMamReference() : null;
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
        final long manualRetention = manualMuc ? mXmppConnectionService.getAutomaticMessageDeletionSeconds() : 0;
        synchronized (this.queries) {
            // Build outside the registry lock: constructors may acquire Conversation.
            if (mXmppConnectionService.isShuttingDown()) return null;
            if (conversation.getMode() == Conversation.MODE_MULTI) {
                for (Query active : queries) if (active.conversation == conversation) return null;
            }
            if (purpose == MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP)
                conversation.setFirstMamReference(null);
            if (manualMuc) {
                query.manualPageState = conversation.getMucManualPageState();
                query.manualRetention = manualRetention;
                final var saved = conversation.readMucManualPage(query.manualPageState, query.version.namespace, manualRetention);
                if (saved != null && (saved.end() == 0 || saved.end() >= query.start)) {
                    query.start = Math.max(query.start, saved.start());
                    query.end = saved.end();
                    query.manualExhausted = saved.exhausted();
                    query.reference = saved.rejected() ? null : saved.cursor();
                    query.rejectedManualCursor = saved.rejected() ? saved.cursor() : null;
                } else if (query.manualPageState.encoded() == null) {
                    query.reference = conversation.getFirstMamReference();
                }
                query.cursorFallbackEnd = query.end;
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
        if (query.manualExhausted) {
            query.diagnosticReason = MamDiagnostics.Reason.COMPLETE;
            finishTerminalQuery(query, true, true);
        } else if (reverseCatchup == null || !query.muc()) {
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

    private void execute(final Query query) {
        if (mXmppConnectionService.isShuttingDown()) return;
        synchronized (this.queries) {
            if (!this.queries.contains(query)) return;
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
                    final boolean running;
                    synchronized (this.queries) {
                        running = this.queries.contains(query);
                    }
                    if (running) {
                        processFin(query, fin);
                    } else {
                        query.diagnostics.event(MamDiagnostics.Event.STALE);
                        if (!query.identityRepair) {
                            Log.d(Config.LOGTAG, account.getJid().asBareJid()
                                    + ": ignoring MAM iq result because query had been killed");
                        }
                    }
                } else if (p.getType() == Iq.Type.RESULT && query.isLegacy()) {
                    // A recovery page already owns its deadline, including legacy fin.
                    if (query.recovery != null) {
                        query.recoveryActivity.acknowledged(android.os.SystemClock.elapsedRealtime());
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
                        && query.canRetryWithoutReference()) {
                    retryQueryWithoutReference(query);
                } else {
                    if (query.recovery != null && !query.recoveryFin.compareAndSet(false, true)) return;
                    final Element error = p.findChild("error");
                    if (query.recovery != null && p.getType() == Iq.Type.ERROR && error != null
                            && "wait".equals(error.getAttribute("type")) && !query.recoveryPreview
                            && !query.isGapCursorLookup()) {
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
                    final var writeDeadline = mXmppConnectionService.scheduleMamRecoveryTask(() -> {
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
        if (!installFinTimeout(page, mXmppConnectionService.scheduleMamRecoveryTask(
                () -> finishRecoveryDeadline(page, false), delayMillis))) {
            stopRecoveryBeforeFin(page, MamDiagnostics.Reason.SCHEDULER_REJECTED);
        }
    }

    private boolean installFinTimeout(Query page, java.util.concurrent.ScheduledFuture<?> future) {
        if (future == null) return false;
        page.finTimeout = future;
        if (!isQueryActive(page)) future.cancel(false);
        return true;
    }

    private void finishRecoveryDeadline(Query page, boolean transportEnded) {
        if (!isQueryActive(page) || page.recoveryFin.get()) return;
        if (transportEnded && !page.recoveryWritten) {
            stopRecoveryBeforeFin(page, page.disconnectReason());
            return;
        }
        final var deadline = page.recoveryActivity.deadline(
                android.os.SystemClock.elapsedRealtime(), transportEnded);
        if (deadline.waitMillis() > 0) {
            scheduleRecoveryDeadline(page, deadline.waitMillis());
            return;
        }
        if (!page.recoveryFin.compareAndSet(false, true) || !isQueryActive(page)) return;
        page.recovery.trace.deadline(deadline.reason(), deadline.admitted(),
                deadline.processing(), deadline.localMillis());
        page.diagnosticReason = transportEnded && (!page.recovery.ownsTransport(page.account)
                || page.account.getStatus() != Account.State.ONLINE)
                ? MamDiagnostics.Reason.RECONNECT : deadline.reason();
        if (!transportEnded && !page.recoveryPreview && !page.isGapCursorLookup() && deadline.processing() == 0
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
        final Recovery recovery = page.recovery;
        if (!isQueryActive(page) || !recovery.ownsTransport(page.account)
                || recovery.retries == RECOVERY_RETRY_LIMIT) return false;
        final boolean durable = page.persistence.finishPage();
        if (!durable && (!retryFailedPage || page.persistence.hasInFlightWork())) return false;
        if (page.finTimeout != null) page.finTimeout.cancel(false);
        cancelRecoveryIq(page);
        final int attempt = ++recovery.retries;
        recovery.trace.retry(page.reportReason(), attempt);
        if (installFinTimeout(page, mXmppConnectionService.scheduleMamRecoveryTask(() -> {
            if (!isQueryActive(page)) return;
            final var current = page.currentRecoveryMarker();
            if (!recovery.ownsTransport(page.account) || current == null
                    || !java.util.Objects.equals(recovery.marker.encoded(), current.encoded())
                    || !java.util.Objects.equals(recovery.marker.clear(), current.clear())) {
                page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
                finishTerminalQuery(page, false);
                return;
            }
            continueRecovery(page, page.reference, true);
        }, 2_000L * attempt))) return true;
        page.diagnosticReason = MamDiagnostics.Reason.SCHEDULER_REJECTED;
        return false;
    }

    private void finishTerminalQuery(final Query query, final boolean done) {
        finishTerminalQuery(query, done, false);
    }

    private void finishTerminalQuery(final Query query, final boolean done, final boolean complete) {
        final boolean identityOwned = query.identityRepair && query.ownsIdentityRepair();
        query.deferredClosed = true;
        final boolean stopping = mXmppConnectionService.isShuttingDown()
                || query.diagnosticReason == MamDiagnostics.Reason.SCHEDULER_REJECTED;
        final boolean locallyDurable = query.persistence.finishPage();
        cancelRecoveryIq(query);
        if (query.recovery != null && !locallyDurable) query.noteBarrierFailure();
        if (!stopping && query.recoveryPreview && !query.recovery.untrustedWindow && query.diagnosticReason != MamDiagnostics.Reason.CANCEL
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
        if (!locallyDurable) query.actionResult = XmppConnectionService.HistoryActionResult.PERSISTENCE_FAILURE;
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
        if (query.identityRepair) {
            final boolean accepted = complete && locallyDurable && !stopping && identityOwned && query.ownsIdentityScope();
            MamDiagnostics.identityRepair(query.identityTargets.size(), query.pageResultCount,
                    query.deferredResolved, accepted);
            query.diagnostics.end(query.reportReason());
            if (!mXmppConnectionService.isShuttingDown()) {
                mXmppConnectionService.updateConversationUi();
                mXmppConnectionService.onMucHistoryQueryFinished(query.conversation);
            }
            if (query.identityCompletion != null) {
                query.identityCompletion.accept(accepted && query.deferredResolved > 0
                        && !mXmppConnectionService.hasCurrentUnresolvedMamArchive(query.conversation)
                        ? HistoryActionResult.RECOVERY_COMPLETED : HistoryActionResult.RECOVERY_INCOMPLETE);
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
                            ? XmppConnectionService.HistoryActionResult.PERSISTENCE_FAILURE
                            : XmppConnectionService.HistoryActionResult.RECOVERY_INCOMPLETE;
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
        if (query.boundedResults != null) {
            retry.boundedResults = new MamRecoveryPage();
            if (query.manualPageState != null) retry.start = query.start;
            retry.deferredHistory = query.deferredHistory;
            retry.deferredConnection = query.deferredConnection;
            retry.deferredGeneration = query.deferredGeneration;
            if (query.deferredHistory != null) retry.start = query.start;
            retry.boundedClearAt = query.boundedClearAt;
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
            if (query.deferredHistory == null) {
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
        if (query != null && query.admitsRecoveryEnvelope(source, from, ownsInboundStream, true)) {
            query.observeTransport(MamDiagnostics.Transport.IQ_FIN);
            processFin(query, fin);
        }
    }

    private void processFin(Query query, Element fin) {
        if (mXmppConnectionService.isShuttingDown()) return;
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
        final boolean unstable = "false".equals(fin.getAttribute("stable"))
                || "0".equals(fin.getAttribute("stable"));
        if (query.identityRepair) {
            query.diagnosticReason = unstable ? MamDiagnostics.Reason.UNSTABLE
                    : query.ownsIdentityRepair() ? MamDiagnostics.Reason.COMPLETE : MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(query, false, complete && query.diagnosticReason == MamDiagnostics.Reason.COMPLETE);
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
            query.getConversation().setFirstMamReference(first == null ? null : first.getContent());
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

    private void processDeferredHistoryFin(Query page, Element fin, boolean complete, Element first, Element last) {
        final String after = last == null ? null : last.getContent();
        final String stable = fin.getAttribute("stable");
        if (!page.ownsDeferredHistory() || "false".equals(stable) || "0".equals(stable)
                || (first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || !page.boundedResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                        first == null ? null : first.getContent(), after, complete, page.reference)) {
            page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(page, false);
            return;
        }
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            boolean written = false;
            if (isQueryActive(page) && page.ownsDeferredHistory()) {
                try {
                    written = page.conversation.advanceMucDeferredHistory(page.deferredHistory, page.version.namespace, after, complete,
                            write -> mXmppConnectionService.writeMucRecoveryAnchorRow(write.requireAdmission(
                                    page::ownsDeferredHistory)));
                } catch (RuntimeException failed) {
                    // The preceding cursor remains authoritative.
                }
            }
            final boolean durable = written;
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) return;
                page.diagnosticReason = durable ? (complete ? MamDiagnostics.Reason.COMPLETE : MamDiagnostics.Reason.CAP)
                        : MamDiagnostics.Reason.CHECKPOINT;
                if (!durable) page.actionResult = XmppConnectionService.HistoryActionResult.PERSISTENCE_FAILURE;
                // The selected interval may be exhausted, but the normal reverse archive is independent.
                finishTerminalQuery(page, false, durable);
            });
        });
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
            writeManualPage(page, boundary, false, complete, () -> advanceBoundedMucPage(page, complete, false, before));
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
        writeManualPage(page, page.reference, true, false, () -> {
            page.rejectedManualCursor = page.reference;
            if (page.canRetryWithoutReference()) {
                retryQueryWithoutReference(page);
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                finishTerminalQuery(page, false);
            }
        });
    }

    private void writeManualPage(Query page, String before, boolean rejected, boolean exhausted, Runnable next) {
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            boolean written = false;
            if (isQueryActive(page) && ownsManualWrite(page)) {
                try {
                    written = page.conversation.writeMucManualPage(page.manualPageState, page.version.namespace,
                            page.start, page.end, page.manualRetention, before, rejected, exhausted, write ->
                                    mXmppConnectionService.writeMucRecoveryAnchorRow(write.requireAdmission(() -> ownsManualWrite(page))));
                } catch (RuntimeException failed) {
                    // The preceding cursor remains authoritative.
                }
            }
            final boolean durable = written;
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) return;
                if (durable && ownsManualWrite(page)) {
                    page.manualPageState = page.conversation.getMucManualPageState();
                    next.run();
                } else {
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

    private void advanceBoundedMucPage(Query page, boolean complete, boolean unstable, String before) {
        if (!page.ownsBoundedWindow()) {
            page.diagnosticReason = MamDiagnostics.Reason.OWNER_CHANGED;
            finishTerminalQuery(page, false);
            return;
        }
        final boolean continueOlder = !complete && page.visibleInThisQuery == 0
                && page.boundedPage < MAX_BOUNDED_MUC_PAGES;
        final Query next = unstable ? page.prev(page.reference) : continueOlder ? page.prev(before) : null;
        if (next != null) {
            next.start = page.start; // Retain the original history/retention window.
            next.cursorFallbackAttempted = page.cursorFallbackAttempted || (!unstable && page.manualPageState == null);
            next.unstableRetry = unstable;
            if (unstable || page.manualPageState != null) next.cursorFallbackEnd = page.cursorFallbackEnd;
            next.boundedResults = new MamRecoveryPage();
            next.boundedClearAt = page.boundedClearAt;
            next.boundedCursors = new HashSet<>(page.boundedCursors);
            if (page.reference != null) next.boundedCursors.add(page.reference);
            next.boundedPage = page.boundedPage + (unstable ? 0 : 1);
            next.mucQueryTrace = page.mucQueryTrace;
            next.ioAttempt = Math.max(1, page.ioAttempt) + 1;
            next.diagnostics = page.diagnostics.next();
        }
        synchronized (queries) {
            if (mXmppConnectionService.isShuttingDown() || !queries.contains(page)) return;
            if (!unstable && before != null) page.conversation.setFirstMamReference(before);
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
        if (!durable) {
            page.noteBarrierFailure();
            if (!page.recoveryPreview && !page.isGapCursorLookup()
                    && (page.resultFailure == MamDiagnostics.Reason.SCS_UNAVAILABLE
                    || page.resultFailure == MamDiagnostics.Reason.SCS_STORE_UNRESOLVED)
                    && retryRecoveryPage(page, true)) return;
            finishTerminalQuery(page, false);
            return;
        }
        final String stable = fin.getAttribute("stable");
        if ("false".equals(stable) || "0".equals(stable)) {
            page.diagnosticReason = MamDiagnostics.Reason.UNSTABLE;
            finishTerminalQuery(page, false);
            return;
        }
        final boolean complete = fin.getAttributeAsBoolean("complete");
        final Element set = fin.findChild("set", "http://jabber.org/protocol/rsm");
        final Element first = set == null ? null : set.findChild("first");
        final Element last = set == null ? null : set.findChild("last");
        if ((finQueryId != null && !page.getQueryId().equals(finQueryId)) || page.end != 0
                || (first != null && isEmptyBoundary(first)) || (last != null && isEmptyBoundary(last))
                || !page.recoveryResults.validBoundary(page.pageResultCount, page.getRequestedPageSize(),
                        first == null ? null : first.getContent(), last == null ? null : last.getContent(),
                        complete, page.reference)
                || (!page.recoveryPreview && page.recoveryResults.containsCursor(page.isGapCursorLookup()
                        ? page.recovery.gapLookupCursors : page.recovery.cursors))) {
            page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
            finishTerminalQuery(page, false);
            return;
        }

        if (page.recovery.untrustedWindow) {
            final var recovery = page.recovery;
            if (complete && page.provesUntimedContinuity()) {
                writeRecoveryPage(page, null, null, recovery.reconnectGap
                        ? MamDiagnostics.Reason.GAP_COVERED : MamDiagnostics.Reason.COMPLETE);
            } else if (page.recoveryPreview || last == null) {
                page.diagnosticReason = MamDiagnostics.Reason.UNTRUSTED_WINDOW;
                finishTerminalQuery(page, false);
            } else {
                final String after = last.getContent();
                final boolean stop = complete || ++recovery.cursorOnlyPages >= MAX_CURSOR_ONLY_RECOVERY_PAGES;
                final var progress = new MucRecoveryProgress(after, false, recovery.progress.pages() + 1,
                        0, false, recovery.progress.rejectedAnchor());
                writeRecoveryPage(page, progress, stop ? null : after, MamDiagnostics.Reason.UNTRUSTED_WINDOW);
            }
            return;
        }
        final MucRecoveryProgress previous = page.recovery.progress;
        if (page.isGapCursorLookup()) {
            if (page.gapMatchedArchiveId != null) {
                writeRecoveryPage(page, new MucRecoveryProgress(page.gapMatchedArchiveId, false, 0),
                        page.gapMatchedArchiveId, MamDiagnostics.Reason.GAP_CURSOR_RESOLVED);
            } else if (!complete && page.recovery.gapLookupPages < GAP_CURSOR_LOOKUP_MAX_PAGES) {
                final String before = first == null ? null : first.getContent();
                if (before == null || !page.recovery.gapLookupCursors.add(before)) {
                    page.diagnosticReason = MamDiagnostics.Reason.BOUNDARY;
                    finishTerminalQuery(page, false);
                    return;
                }
                startGapCursorLookupPage(page, before);
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.GAP_CURSOR_NOT_FOUND;
                finishTerminalQuery(page, false);
            }
        } else if (page.recoveryPreview) {
            writeRecoveryPage(page, new MucRecoveryProgress(previous.after(), true, previous.pages()),
                    previous.after(), MamDiagnostics.Reason.RECENT);
        } else if (complete) {
            final var reason = page.recovery.clockClipped ? MamDiagnostics.Reason.WINDOW_COVERED
                    : page.recovery.reconnectGap ? MamDiagnostics.Reason.GAP_COVERED : MamDiagnostics.Reason.COMPLETE;
            writeRecoveryPage(page, null, null, reason);
        } else {
            final String after = last.getContent();
            if ((previous.rejectedAfter() && after.equals(previous.after()))
                    || (previous.rejectedAnchor() && after.equals(page.recovery.anchorCursor))) {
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
        final MucRecoveryProgress saved = recovery.progress;
        if (recovery.untrustedWindow) {
            if (!page.recoveryPreview && page.reference != null && page.pageResultCount == 0
                    && page.persistence.canFallback() && page.persistence.finishPage()) {
                final boolean rejectedAnchor = page.reference.equals(recovery.marker.anchor().getReference());
                final var legacy = rejectedAnchor ? resumableLegacyCheckpoint(page) : null;
                final var rejected = legacy == null
                        ? new MucRecoveryProgress(page.reference, false, saved.pages(), 0, true,
                                rejectedAnchor || saved.rejectedAnchor())
                        : new MucRecoveryProgress(legacy.after(), false, legacy.pages(), 0, false, true);
                writeRecoveryPage(page, rejected, null, MamDiagnostics.Reason.CURSOR_REJECTED);
            } else {
                page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
                finishTerminalQuery(page, false);
            }
            return;
        }
        // A reverse gap lookup can persist a replacement before any forward page is saved.
        final boolean rejectedRecoveredGapCursor = recovery.reconnectGap && saved.pages() == 0
                && page.reference != null && page.reference.equals(saved.after())
                && recovery.marker.progress(recovery.floor, page.version.namespace) != null;
        if (!page.recoveryPreview && !page.isGapCursorLookup() && page.reference != null
                && page.pageResultCount == 0 && page.persistence.canFallback()
                && (saved.pages() > 0 || saved.rejectedAfter() || rejectedRecoveredGapCursor)
                && (page.reference.equals(saved.after()) || page.reference.equals(recovery.anchorCursor))) {
            if (!page.persistence.finishPage()) {
                finishTerminalQuery(page, false);
                return;
            }
            // Record the rejection alongside the last proof. A restart can skip the dead cursor
            // without treating the restart boundary as newly covered.
            if (rejectedRecoveredGapCursor) recovery.rejectedGapCursors.add(page.reference);
            final boolean rejectedAnchor = rejectedRecoveredGapCursor || page.reference.equals(recovery.anchorCursor);
            final var rejected = new MucRecoveryProgress(saved.after(), saved.recent(), saved.pages(),
                    saved.deferredUntil(), true, saved.rejectedAnchor() || rejectedAnchor);
            writeRecoveryPage(page, rejected, null, MamDiagnostics.Reason.FALLBACK);
            return;
        }
        if (recovery.reconnectGap && !page.isGapCursorLookup() && recovery.gapLookupPages == 0
                && recovery.progress.pages() == 0 && page.pageResultCount == 0
                && page.reference != null && page.reference.equals(recovery.marker.anchor().getReference())
                && page.persistence.finishPage()) {
            recovery.rejectedGapCursors.add(page.reference);
            if (startGapCursorLookup(page)) return;
        }
        if (!page.recoveryPreview && !page.isGapCursorLookup() && !recovery.resetCursor
                && page.reference != null && page.reference.equals(recovery.initialCursor)
                && page.pageResultCount == 0 && recovery.floor > 0
                && recovery.marker.progress(recovery.floor - 1, page.version.namespace) != null
                && page.persistence.canFallback() && page.persistence.finishPage()) {
            recovery.resetCursor = true;
            recovery.cursors.clear();
            page.diagnosticReason = MamDiagnostics.Reason.FALLBACK;
            recovery.trace.page(MamDiagnostics.Reason.FALLBACK, 0, recovery.progress.pages());
            continueRecovery(page, null);
            return;
        }
        if (recovery.reconnectGap || page.recoveryPreview || recovery.resetCursor || recovery.progress.pages() > 0
                || page.reference == null
                || !page.reference.equals(recovery.initialCursor) || page.pageResultCount != 0
                || !page.persistence.canFallback() || !page.persistence.finishPage()) {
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
                && !page.reference.equals(saved.after()) ? saved : null;
    }

    private void recoverRejectedAnchor(Query page) {
        page.reference = page.recovery.anchorCursor;
        final Recovery recovery = page.recovery;
        if (recovery.gapLookupPages == 0
                || (recovery.reconnectGap && recovery.gapLookupPages < GAP_CURSOR_LOOKUP_MAX_PAGES)) {
            recovery.gapLookupCursors.clear(); // New reverse scan, with the original pass-wide page budget.
            if (startGapCursorLookup(page)) return;
        }
        page.diagnosticReason = MamDiagnostics.Reason.CURSOR_REJECTED;
        finishTerminalQuery(page, false);
    }

    private boolean startGapCursorLookup(Query page) {
        if (!page.conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS)) return false;
        final List<eu.siacs.conversations.entities.Message> rows;
        try {
            rows = mXmppConnectionService.databaseBackend.getMamMucIdentityCandidates(
                    page.conversation, page.reference, null);
        } catch (RuntimeException unreadable) {
            return false;
        }
        if (rows.size() != 1) return false;
        final var anchor = rows.get(0);
        if (anchor.getRoomStanzaId() == null || anchor.getCounterpart() == null
                || anchor.isPrivateMessage() || anchor.isDeleted() || anchor.isModerated() || anchor.isRetracted()) return false;
        page.recovery.gapLookupRoomId = anchor.getRoomStanzaId();
        page.recovery.gapLookupSender = anchor.getCounterpart();
        startGapCursorLookupPage(page, null);
        return true;
    }

    private void startGapCursorLookupPage(Query page, String before) {
        final Query next = page.prev(before);
        next.start = Math.max(page.recovery.floor, page.recovery.deviceCutoff);
        next.recovery = page.recovery;
        next.recoveryResults = new MamRecoveryPage();
        next.gapCursorLookup = true;
        next.recovery.gapLookupPages++;
        next.diagnostics = page.diagnostics.next();
        page.diagnosticReason = MamDiagnostics.Reason.GAP_CURSOR_LOOKUP;
        switchRecoveryPage(page, next);
    }

    private boolean ownsRecoveryRetention(Recovery recovery) {
        if (recovery.retentionSeconds != mXmppConnectionService.getAutomaticMessageDeletionSeconds()) return false;
        if (recovery.retentionSeconds == 0) return true;
        final long expected = recovery.retentionFloor + SystemClock.elapsedRealtime() - recovery.startedAt;
        return Math.abs(mXmppConnectionService.getAutomaticMessageDeletionDate() - expected) <= 1500;
    }

    private void writeRecoveryPage(final Query page, final MucRecoveryProgress update,
            final String next, final MamDiagnostics.Reason reason) {
        final Recovery state = page.recovery;
        final boolean rejectionOnly = update != null && update.rejectedAfter();
        final long deferredUntil = state.untrustedWindow ? 0
                : rejectionOnly || state.skipped == null ? state.progress.deferredUntil() : state.skipped.end();
        final MucRecoveryProgress progress = update == null ? null
                : new MucRecoveryProgress(update.after(), update.recent(), update.pages(), deferredUntil,
                        update.rejectedAfter(), update.rejectedAnchor(), state.untrustedWindow,
                        !rejectionOnly && !update.rejectedAnchor() && page.provesUntimedContinuity());
        mXmppConnectionService.dispatchMucRecoveryWrite(() -> {
            if (!isQueryActive(page)) return;
            final Recovery recovery = page.recovery;
            boolean written = false;
            if (recovery.ownsTransport(page.account)
                    && (!recovery.reconnectGap || page.account.getStatus() == Account.State.ONLINE)) {
                try {
                    final var skipped = !rejectionOnly && recovery.skipped != null
                            && recovery.progress.deferredUntil() < recovery.skipped.end() ? recovery.skipped : null;
                    written = recovery.writer.write(recovery.marker, recovery.floor, page.version.namespace,
                            progress, skipped, recovery.trace,
                            () -> !page.deferredClosed && page.ownsRecoveryMembership() && ownsRecoveryRetention(recovery));
                } catch (RuntimeException failed) {
                    // Leave the previous checkpoint authoritative.
                }
            }
            final MucRecoveryState committed = page.currentRecoveryMarker();
            final boolean accepted = written && (progress == null ? committed == null
                    : committed != null && progress.equals(committed.progress(recovery.floor, page.version.namespace, state.untrustedWindow)));
            mXmppConnectionService.dispatchMucJoinCatchup(() -> {
                if (!isQueryActive(page)) return;
                if (!accepted) {
                    page.diagnosticReason = recovery.ownsTransport(page.account)
                            ? MamDiagnostics.Reason.CHECKPOINT : MamDiagnostics.Reason.OWNER_CHANGED;
                    finishTerminalQuery(page, false);
                    return;
                }
                page.diagnosticReason = reason;
                if (progress != null) page.traceMucQueryResult(true);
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
                    finishTerminalQuery(page, false, true);
                    return;
                }
                recovery.progress = progress;
                recovery.marker = committed;
                if (state.untrustedWindow && next == null) {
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

    private static long wholeDaysOld(long now, long timestamp) {
        return java.util.concurrent.TimeUnit.MILLISECONDS.toDays(Math.max(0, now - timestamp));
    }

    private void continueRecovery(final Query page, final String after) {
        continueRecovery(page, after, false);
    }

    private void continueRecovery(final Query page, final String after, boolean retry) {
        final Query next = page.next(after);
        next.start = page.recovery.floor;
        next.recovery = page.recovery;
        next.recoveryResults = new MamRecoveryPage();
        if (page.recoveryPreview || retry) {
            next.persistence = new MamPersistenceBarrier();
            next.totalCount = retry ? page.totalCount - page.pageResultCount : 0;
        }
        if (retry) next.priorAttemptFailure = page.reportContentFailure();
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
        private CatchupCompletion mucCatchupCompleted;
        private Query followingRange;
        private volatile java.util.concurrent.ScheduledFuture<?> finTimeout;
        private long membershipGeneration;
        private Recovery recovery;
        private volatile Iq recoveryIq;
        private volatile long ioAttempt;
        private volatile boolean recoveryWritten;
        private volatile java.util.concurrent.ScheduledFuture<?> writeDeadline;
        private volatile MamDiagnostics.Reason transportFailure = MamDiagnostics.Reason.TRANSPORT_WRITER_REJECTED;
        private final java.util.EnumSet<MamDiagnostics.Transport> observedTransport =
                java.util.EnumSet.noneOf(MamDiagnostics.Transport.class);
        private final RecoveryActivity recoveryActivity = new RecoveryActivity();
        private boolean recoveryPreview;
        private boolean gapCursorLookup;
        private String gapMatchedArchiveId;
        private final java.util.concurrent.atomic.AtomicBoolean recoveryFin = new java.util.concurrent.atomic.AtomicBoolean();
        private MamRecoveryPage recoveryResults;
        private MamRecoveryPage boundedResults;
        private long boundedClearAt;
        private MucRecoveryState manualPageState;
        private long manualRetention;
        private boolean manualExhausted;
        private String rejectedManualCursor;
        private XmppConnection boundedConnection;
        private long boundedGeneration;
        private long boundedPrivacy;
        private String boundedClearReference;
        private boolean unstableRetry;
        private boolean identityRepair;
        private boolean identityById;
        private List<String> identityTargets = List.of();
        private Consumer<HistoryActionResult> identityCompletion;
        private java.util.Set<String> boundedCursors = java.util.Collections.emptySet();
        private int boundedPage = 1;
        private XmppConnectionService.HistoryActionResult actionResult;
        private MucHistoryPurpose mucHistoryPurpose = MucHistoryPurpose.MISSING_RANGE_RECOVERY;
        public MucHistoryPurpose getMucHistoryPurpose() { return mucHistoryPurpose; }
        public boolean isDurableMucRecovery() { return recovery != null; }
        public boolean isBoundedMucPage() { return boundedResults != null; }
        public boolean isIdentityRepair() { return identityRepair; }
        public boolean isIdentityTarget(String uid) { return identityTargets.contains(uid); }

        public boolean ownsIdentityRepair() { return !deferredClosed && ownsIdentityScope(); }

        private boolean ownsIdentityScope() {
            return ownsBoundedWindow() && account.getStatus() == Account.State.ONLINE
                    && conversation.getMucOptions().online()
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(boundedPrivacy)
                    && conversation.getMucRecoveryAnchor() == null && conversation.getMucReconnectGap() == null;
        }

        public List<String> getRequestedArchiveIds() {
            return identityById ? identityTargets : List.of();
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
            if (!eu.siacs.conversations.BuildConfig.DEBUG || recovery == null
                    || (!isHistoricalMucRecovery() && rejection == null)) return;
            final String kind = (wire == null ? "NO_WIRE" : wire.status().name()) + '/' + outcome + '/' + rejection
                    + (candidates == null ? "" : "/" + candidates.collision() + candidates.matches());
            if (archiveIdentityEvents.add(kind)) recovery.trace.archiveIdentity(ioAttempt, version, wire, candidates, outcome, rejection);
        }
        public boolean isRecoveryPreview() { return recoveryPreview; }
        public boolean isGapCursorLookup() { return gapCursorLookup; }

        public boolean acceptGapCursorEvidence(String archiveId, String roomStanzaId, Jid sender) {
            if (!recovery.gapLookupRoomId.equals(roomStanzaId)) return true;
            if (!recovery.gapLookupSender.equals(sender)) return false;
            if (recovery.rejectedGapCursors.contains(archiveId)
                    || recovery.progress.rejectedAfter()
                        && (Objects.equals(archiveId, recovery.progress.after())
                            || recovery.progress.rejectedAnchor() && Objects.equals(archiveId, recovery.anchorCursor))) {
                return true; // Keep looking for a cursor with new server evidence.
            }
            if (gapMatchedArchiveId != null) return false;
            gapMatchedArchiveId = archiveId;
            return true;
        }


        private boolean provesUntimedContinuity() {
            return recovery.untrustedWindow && !recoveryPreview && !isGapCursorLookup()
                    && pagingOrder == PagingOrder.NORMAL && reference != null
                    && reference.equals(recovery.progress.after()) && !recovery.progress.rejectedAfter()
                    && recovery.progress.continuousFromAnchor()
                    && recovery.marker.anchor().getTimestamp() >= recovery.floor;
        }

        public boolean countsAsNewMucMessage(Long archiveTimestamp, String archiveId) {
            if (recovery == null || isGapCursorLookup()) return false;
            final MamReference anchor = recovery.marker.anchor();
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
            if (recovery != null && observedTransport.add(stage)) {
                recovery.trace.transport(stage, ioAttempt);
            }
        }

        private boolean ownsRecoveryMembership() {
            return recovery.ownsTransport(account) && account.getStatus() == Account.State.ONLINE
                    && conversation.getAccount() == account && !conversation.isMucExplicitlyLeft()
                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE
                    && conversation.getMucOptions().online()
                    && (!conversation.getMucOptions().getJoinAttempt().hasStarted()
                        || conversation.getMucOptions().getJoinAttempt().hasConfirmedMembership())
                    && conversation.getMucOptions().getJoinAttempt().getMembershipGeneration() == membershipGeneration;
        }

        private boolean ownsBoundedWindow() {
            final MamReference clear = conversation.getLastClearHistory();
            return clear.getTimestamp() == boundedClearAt && Objects.equals(clear.getReference(), boundedClearReference)
                    && account.getXmppConnection() == boundedConnection
                    && boundedConnection != null && boundedConnection.getConnectionAttemptGeneration() == boundedGeneration
                    && SecureContentCryptoSessionRuntimeV1.presentationGeneration() == boundedPrivacy
                    && conversation.getMucOptions().getJoinAttempt().getMembershipGeneration() == membershipGeneration
                    && conversation.getAccount() == account && !conversation.isMucExplicitlyLeft()
                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE;
        }

        private boolean ownsManualWrite() {
            return !deferredClosed && ownsBoundedWindow() && account.getStatus() == Account.State.ONLINE
                    && conversation.getMucOptions().online();
        }

        public boolean ownsMucResult() {
            if (recovery != null) {
                final var current = currentRecoveryMarker();
                return ownsRecoveryMembership() && current != null
                        && Objects.equals(current.encoded(), recovery.marker.encoded())
                        && Objects.equals(current.clear(), recovery.marker.clear());
            }
            return boundedResults == null || ownsBoundedWindow()
                    && (deferredHistory == null || ownsDeferredHistory())
                    && (!identityRepair || ownsIdentityRepair());
        }

        public boolean admitsRecoveryEnvelope(Account source, Jid sender, boolean ownsInboundStream, boolean fin) {
            if (recovery == null) return source == account && validFrom(sender)
                    && (deferredHistory == null || ownsDeferredHistory())
                    && (!identityRepair || ownsIdentityRepair())
                    && (boundedResults == null || (ownsInboundStream && !recoveryFin.get() && ownsBoundedWindow()));
            if (!fin) observeTransport(MamDiagnostics.Transport.RESULT_RECEIVED);
            final MamDiagnostics.Transport denied;
            if (source != account) denied = MamDiagnostics.Transport.RESULT_WRONG_ACCOUNT;
            else if (!validFrom(sender)) denied = MamDiagnostics.Transport.RESULT_WRONG_SENDER;
            else if (!ownsInboundStream || !recovery.ownsTransport(account)) {
                denied = MamDiagnostics.Transport.RESULT_WRONG_GENERATION;
            } else if (!ownsMucResult()) denied = MamDiagnostics.Transport.RESULT_MEMBERSHIP_CHANGED;
            else if (recoveryIq == null || recoveryFin.get()) denied = MamDiagnostics.Transport.RESULT_PAGE_CLOSED;
            else return true;
            recoveryActivity.rejected();
            observeTransport(denied);
            return false;
        }

        public void recoveryResultStarted() {
            if (recovery != null) recoveryActivity.start(android.os.SystemClock.elapsedRealtime());
        }

        public void recoveryResultFinished() {
            if (recovery != null) recoveryActivity.end(android.os.SystemClock.elapsedRealtime());
        }

        public boolean isDeferredHistoryPage() { return deferredHistory != null; }

        private boolean ownsDeferredHistory() {
            return !deferredClosed && ownsBoundedWindow() && account.getXmppConnection() == deferredConnection
                    && deferredConnection.getConnectionAttemptGeneration() == deferredGeneration
                    && account.getStatus() == Account.State.ONLINE
                    && conversation.getMucDeferredHistory().contains(deferredHistory);
        }

        public boolean acceptsHistoryTimestamp(Long archiveTimestamp) {
            if (deferredHistory != null) return archiveTimestamp != null && start <= archiveTimestamp && archiveTimestamp <= end;
            if (manualPageState != null && (start > 0 || end > 0)) {
                return archiveTimestamp != null && archiveTimestamp >= start && (end == 0 || archiveTimestamp <= end);
            }
            final long floor = recovery == null ? automaticMucFloor : gapCursorLookup || recoveryPreview ? start : recovery.floor;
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

        public synchronized void noteRecoveryFailure(MamDiagnostics.Reason reason) {
            if ((recovery != null || boundedResults != null) && (resultFailure == null
                    || (resultFailure == MamDiagnostics.Reason.RECENT_FILTERED && reason != resultFailure)
                    || (reason == MamDiagnostics.Reason.OMEMO_PERSISTENCE
                        && resultFailure == MamDiagnostics.Reason.PARSER_FAILURE)
                    || (reason == MamDiagnostics.Reason.OMEMO_VAULT && reason != resultFailure))) {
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

        private void traceMucQuery() {
            if (!eu.siacs.conversations.BuildConfig.DEBUG || !muc()) return;
            if (recovery != null && (recovery.reconnectGap || recovery.progress.pages() > 0)) return;
            if (mucQueryTrace == null)
                mucQueryTrace = recovery == null ? MamDiagnostics.recoveryTrace(conversation, false) : recovery.trace;
            mucQueryTrace.mucQuery(this, ioAttempt == 0 ? 1 : ioAttempt);
        }

        private void traceMucQueryResult(boolean durable) {
            final var trace = mucQueryTrace;
            if (trace != null && mucQueryTraced.compareAndSet(false, true)) {
                final String dispositions;
                synchronized (mucDispositions) {
                    dispositions = mucDispositions.isEmpty() ? "UNCLASSIFIED" : mucDispositions.stream()
                            .map(Enum::name).collect(java.util.stream.Collectors.joining(","));
                }
                trace.mucQueryResult(ioAttempt == 0 ? 1 : ioAttempt, pageResultCount, storedInThisQuery,
                        durable, reportReason(), visibleInThisQuery, dispositions);
            }
        }

        public void noteMucResult(MamDiagnostics.Disposition disposition) {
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
            this.membershipGeneration = conversation.getMode() == Conversation.MODE_MULTI
                    ? conversation.getMucOptions().getJoinAttempt().getMembershipGeneration() : 0;
            this.boundedConnection = account.getXmppConnection();
            this.boundedGeneration = boundedConnection == null ? 0 : boundedConnection.getConnectionAttemptGeneration();
            this.boundedPrivacy = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
            this.boundedClearReference = conversation.getLastClearHistory().getReference();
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
            query.membershipGeneration = membershipGeneration;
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
            boundedConnection = previous.boundedConnection;
            boundedGeneration = previous.boundedGeneration;
            boundedPrivacy = previous.boundedPrivacy;
            boundedClearReference = previous.boundedClearReference;
            unstableRetry = previous.unstableRetry;
            manualPageState = previous.manualPageState;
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
            query.membershipGeneration = membershipGeneration;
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
