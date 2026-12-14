package eu.siacs.conversations.services;

import android.os.SystemClock;
import android.util.Log;
import eu.siacs.conversations.BuildConfig;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import java.util.ArrayDeque;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Debug metrics and bounded XML structure for rejected archive extensions. */
public final class MamDiagnostics {

    public enum LocalWork { NONE, RESULT, DUPLICATE_LOOKUP, CONTENT_PERSISTENCE }

    public enum Disposition {
        CONTROL, DUPLICATE, CORRECTION, RETRACTED_OR_MODERATED, POLICY, PREVIEW_FILTERED
    }
    public static final String TAG = "LibreSpanMAM";
    public enum Reason {
        NEXT, COMPLETE, WINDOW_COVERED, TIMEOUT, ERROR, CAP, BOUNDARY, CANCEL, RECONNECT, FALLBACK,
        TIMEOUT_NO_RESULT, TIMEOUT_AWAITING_FIN, TIMEOUT_LOCAL_PROCESSING, SERVER_WAIT, GAP_COVERED, OLDER_RANGE_COVERED,
        GAP_CURSOR_LOOKUP, GAP_CURSOR_RESOLVED, GAP_CURSOR_NOT_FOUND, GAP_DEGRADED_COVERAGE, UNTRUSTED_WINDOW, RETENTION_CHANGED,
        TRANSPORT_NOT_BOUND, TRANSPORT_STALE, TRANSPORT_WRITER_REJECTED, TRANSPORT_WRITE_FAILED,
        TRANSPORT_WRITE_PENDING, RESULT_REJECTED_BY_CLIENT, SCHEDULER_REJECTED, SERVICE_SHUTDOWN,
        RECENT, RECENT_FILTERED, PREVIEW_REPLAY, PREVIEW_REPLAY_MISSING, UNSTABLE, CURSOR_REJECTED, OWNER_CHANGED, CHECKPOINT,
        RESULT_REJECTED, RESULT_UNACKNOWLEDGED, RESULT_IN_FLIGHT, PARSER_FAILURE, RESULT_OUTSIDE_AUTOMATIC_WINDOW,
        SQL_INSERT_REJECTED, SQL_WRITE_FAILED, SQL_DUPLICATE_UPDATE, DUPLICATE_NOT_DURABLE,
        SCS_UNAVAILABLE, SCS_REPLAY_BODY, SCS_METADATA_REJECTED, SCS_METADATA_WRITE,
        SCS_STORE_BEGIN, SCS_STORE_WRITE, SCS_PUBLICATION_COMMIT, SCS_PAYLOAD_VERIFY,
        SCS_RESERVATION_REJECTED, SCS_RESERVATION_WRITE, SCS_JOURNAL_CONFLICT,
        SCS_REPLAY_INELIGIBLE, SCS_ROW_MISSING, SCS_ROW_OWNER, SCS_ROW_ARCHIVE_ID,
        SCS_ROW_REMOTE_ID, SCS_ROW_SENDER, SCS_ROW_CRYPTO, SCS_ROW_EDITED,
        SCS_ROW_RETIRED, SCS_ROW_CLASSIFICATION, SCS_ROW_MODE, SCS_ROW_REFERENCE,
        SCS_ROW_JOURNAL, SCS_ROW_ID_COLLISION, MUC_DUPLICATE_IDENTITY,
        MUC_ID_CLIENT_ONLY, MUC_ID_MULTIPLE_CLIENT_MATCHES, MUC_ID_RESIDENT_ONLY,
        MUC_ID_ROOM_CONFLICT, MUC_ID_ARCHIVE_MAPPING_REQUIRED, MUC_ID_REFLECTION_CONFLICT, MUC_ID_LEGACY_PROOF_MISSING, GAP_IDENTITY_CONFLICT,
        MODERATION_NOT_DURABLE, RETRACTION_NOT_DURABLE, RETRACTION_INVALID,
        RETRACTION_ID_CONFLICT, RETRACTION_TARGET_CONFLICT, RETRACTION_SENDER_CONFLICT,
        RETRACTION_OCCUPANT_CONFLICT, RETRACTION_CAPACITY, RETRACTION_WRITE, REFLECTION_NOT_DURABLE,
        OMEMO_RESULT_UNAVAILABLE, EDIT_NOT_DURABLE, EDIT_TARGET_UNKNOWN, EDIT_ORDER_UNKNOWN,
        EDIT_ARCHIVE_TIME_MISSING, EDIT_STORED_ORDER_UNKNOWN, EDIT_ARCHIVE_TIME_TIED,
        EDIT_DURABLE_REVISION_CHANGED, EDIT_HISTORY_LIMIT, EDIT_EVIDENCE_CONFLICT, EDIT_REPLAY_INCOMPLETE,
        EDIT_DEPENDENCY_NOT_FOUND, EDIT_PAYLOAD_UNSUPPORTED, EDIT_LOOKUP_LIMIT, EDIT_AUTHOR_UNVERIFIED,
        CALL_RECORD_NOT_DURABLE,
        SCS_STORE_UNRESOLVED, SCS_REPLAY_MISMATCH, SCS_JOURNAL_CLEANUP, SCS_JOURNAL_FINALIZE,
        OMEMO_VAULT, OMEMO_PERSISTENCE
    }
    public enum Transport {
        IQ_CREATED, IQ_QUEUED, IQ_WRITTEN, IQ_ERROR, IQ_FIN, IQ_LEGACY_ACK, IQ_UNEXPECTED,
        RESULT_RECEIVED, RESULT_WRAPPER_INVALID, RESULT_ARCHIVE_ID_REJECTED, RESULT_INNER_WRONG_ROOM,
        RESULT_WRONG_ACCOUNT, RESULT_WRONG_SENDER,
        RESULT_MISSING_QUERY_ID, RESULT_WRONG_QUERY_ID, RESULT_WRONG_GENERATION,
        RESULT_MEMBERSHIP_CHANGED, RESULT_PAGE_CLOSED, IQ_WRONG_SENDER, IQ_WRONG_GENERATION,
        TRANSPORT_NOT_BOUND, TRANSPORT_STALE, TRANSPORT_WRITER_REJECTED, TRANSPORT_WRITE_FAILED
    }

    private enum IdentityClassification { SAME, DISTINCT, UNRESOLVED }

    public enum ArchivePersistence {
        QUERY_SCOPE, PREVIEW, ROOM_ID, DEPENDENT_EVENT, ENCRYPTION, MESSAGE_TYPE, EXTENSION,
        AUTHORITATIVE_CONFLICT, INDEPENDENT_NOT_DURABLE, DEFERRED_PEER_INELIGIBLE,
        DEFERRED_ADMISSION, DEFERRED_NOT_DURABLE
    }

    public enum ArchiveIdentityOutcome {
        ROOM_ID_CONFLICT, CLIENT_ONLY, COLLISION_BLOCKED, PROOF_REJECTED, ARCHIVE_UID_MATCH, EXACT_MATCH,
        ROOM_ID_DISAMBIGUATED, LINKED, PERSISTED, SCS_RECOVERED, NOT_DURABLE, LINK_REJECTED,
        TOMBSTONE, TOMBSTONE_PROOF_REQUIRED, DISTINCT_ROOM_IDS, DISTINCT_PERSISTED, DISTINCT_NOT_DURABLE;

        IdentityClassification classification() {
            return switch (this) {
                case ROOM_ID_CONFLICT, CLIENT_ONLY, COLLISION_BLOCKED, PROOF_REJECTED, TOMBSTONE_PROOF_REQUIRED ->
                        IdentityClassification.UNRESOLVED;
                case DISTINCT_ROOM_IDS, DISTINCT_PERSISTED, DISTINCT_NOT_DURABLE -> IdentityClassification.DISTINCT;
                default -> IdentityClassification.SAME;
            };
        }

        private IdentityClassification classification(String proof) {
            return "NONE".equals(proof) ? IdentityClassification.UNRESOLVED : classification();
        }

        String proof(MamArchiveIdentity.RoomId wire, MamArchiveIdentity.Selection candidates) {
            return switch (classification()) {
                case DISTINCT -> wire != null && wire.id() != null && candidates != null
                        && candidates.matches().contains(MamArchiveIdentity.Match.DISTINCT_ROOM)
                        ? "UNEQUAL_ROOM_STANZA_IDS" : "NONE";
                case UNRESOLVED -> "NONE";
                case SAME -> {
                    if (candidates == null || candidates.row() == null) yield "NONE";
                    final var match = candidates.matches();
                    if (candidates.row().getMucMamArchiveUid() != null
                            && (match.contains(MamArchiveIdentity.Match.ARCHIVE)
                                || match.contains(MamArchiveIdentity.Match.ARCHIVE_AND_ROOM))) {
                        yield "VERIFIED_MAM_UID";
                    }
                    if (candidates.collision() != MamArchiveIdentity.Collision.NONE) {
                        yield wire != null && wire.id() != null && wire.id().equals(candidates.row().getRoomStanzaId())
                                ? "ROOM_STANZA_ID" : "NONE";
                    }
                    if (match.contains(MamArchiveIdentity.Match.LEGACY_ROOM) && match.size() == 1) {
                        yield wire != null && wire.id() != null ? "LEGACY_SERVER_ROOM_MATCH" : "NONE";
                    }
                    if (match.contains(MamArchiveIdentity.Match.ROOM)
                            || match.contains(MamArchiveIdentity.Match.ARCHIVE_AND_ROOM)) {
                        if (wire != null && wire.id() != null) yield "ROOM_STANZA_ID";
                        if (match.contains(MamArchiveIdentity.Match.ARCHIVE_AND_ROOM)) yield "ARCHIVE_UID_TO_SERVER_ID";
                        yield wire != null && wire.permitsArchiveUid() ? "MAM2_UID_TO_ROOM_STANZA_ID" : "NONE";
                    }
                    yield match.contains(MamArchiveIdentity.Match.ARCHIVE) ? "ARCHIVE_UID_TO_SERVER_ID" : "NONE";
                }
            };
        }
    }

    public enum IdentityRejection {
        LEGACY_SERVER_ID_WITHOUT_CLIENT_MATCH, CLIENT_ID_MISMATCH, SENDER_MISMATCH,
        OCCUPANT_MISMATCH, SERVER_ID_CONFLICT, INSUFFICIENT_ARCHIVE_PROOF
    }

    public enum IdentityIssue {
        NO_LOCAL_SERVER_IDS, MISSING_INCOMING_ROOM_ID, MISSING_LOCAL_ROOM_ID, NO_COMMON_SERVER_ID,
        OCCUPANT_CONFLICT, MULTIPLE_CANDIDATES, RESIDENT_ONLY
    }

    public enum HistoricalRow { RECEIVED, OWN, CARBON, RETRACTED, MODERATED, DELETED }
    public enum HistoricalStorage { LEGACY, PENDING, PROTECTED, UNAVAILABLE, UNKNOWN }

    public record HistoricalIdentity(IdentityIssue issue, boolean incomingArchive, boolean incomingRoom,
            boolean incomingOrigin, boolean incomingStanzaId, boolean localServer, boolean localRoom,
            boolean sameArchive, boolean sameRoom, boolean sameNick, boolean incomingOccupant,
            boolean localOccupant, boolean sameOccupant, HistoricalRow row, boolean edited,
            HistoricalStorage storage) {}

    public enum Event { DEFERRED, STALE, UNSOLICITED, SPLIT, RETRY, JOIN_CONFIRMED, RECOVERY_RETRY }
    private static final AtomicLong IDS = new AtomicLong();
    private static final Page OFF = new Page(null, 0, 0, 0);
    private static final int RECOVERY_HISTORY_LIMIT = 256;
    private static final ArrayDeque<String> RECOVERY_HISTORY = new ArrayDeque<>();
    private static final WeakHashMap<Conversation, Long> RECOVERY_ROOMS = new WeakHashMap<>();

    private static final int SCOPE_FLOW_LIMIT = 1024;
    private static final int SCOPE_CRITICAL_LIMIT = 512;
    private static final Object SCOPE_LOCK = new Object();
    private static final ArrayDeque<String> SCOPE_FLOW = new ArrayDeque<>();
    private static final ArrayDeque<String> SCOPE_CRITICAL = new ArrayDeque<>();
    private static long scopeFlowDropped, scopeCriticalDropped, scopeSequence;

    static long nextScopePageId() { return IDS.incrementAndGet(); }

    private static void scopeLine(long room, long pass, long range, long page,
            boolean critical, String event) {
        if (!BuildConfig.DEBUG) return;
        final String line;
        synchronized (SCOPE_LOCK) {
            line = "seq=" + (++scopeSequence) + " t_us=" + now() / 1000 + " room=" + room
                    + " pass=" + pass + " range_id=" + range + " page=" + page + " " + event;
            final var buffer = critical ? SCOPE_CRITICAL : SCOPE_FLOW;
            if (buffer.size() == (critical ? SCOPE_CRITICAL_LIMIT : SCOPE_FLOW_LIMIT)) {
                buffer.removeFirst();
                if (critical) scopeCriticalDropped++; else scopeFlowDropped++;
            }
            buffer.addLast(line);
        }
        Log.d(TAG, line);
    }

    public static String scopeReport() {
        if (!BuildConfig.DEBUG) return "";
        final String[] flow, critical;
        final long flowDropped, criticalDropped;
        synchronized (SCOPE_LOCK) {
            flow = SCOPE_FLOW.toArray(new String[0]);
            critical = SCOPE_CRITICAL.toArray(new String[0]);
            flowDropped = scopeFlowDropped;
            criticalDropped = scopeCriticalDropped;
        }
        return "\nMAM recovery scope v2 flow=" + flow.length + " critical=" + critical.length
                + " flow_dropped=" + flowDropped + " critical_dropped=" + criticalDropped
                + " (merge by seq)\nFlow\n" + String.join("\n", flow)
                + "\nCritical\n" + String.join("\n", critical) + "\n";
    }

    static void scopeRoom(Conversation room, boolean critical, String event) {
        if (!BuildConfig.DEBUG || room == null || room.getMode() != Conversation.MODE_MULTI) return;
        recoveryTrace(room, false).scopeEvent(0, critical, event);
    }

    static String ageDays(long timestamp, long clock) {
        if (timestamp == 0) return "UNBOUNDED";
        if (timestamp < 0 || clock <= 0) return "UNKNOWN";
        if (timestamp > clock) return "FUTURE";
        return Long.toString(java.util.concurrent.TimeUnit.MILLISECONDS.toDays(clock - timestamp));
    }

    static String finFlag(String raw) {
        if (raw == null) return "ABSENT";
        if ("true".equals(raw) || "1".equals(raw)) return "TRUE";
        if ("false".equals(raw) || "0".equals(raw)) return "FALSE";
        return "INVALID";
    }

    private MamDiagnostics() {}

    public static long now() {
        return BuildConfig.DEBUG ? SystemClock.elapsedRealtimeNanos() : 0L;
    }

    public static void action(XmppConnectionService.HistoryActionResult result) {
        if (BuildConfig.DEBUG) Log.d(TAG, "action=" + result + " t_us=" + now() / 1000);
    }

    public static void event(Event event) {
        if (BuildConfig.DEBUG) Log.d(TAG, "event=" + event + " t_us=" + now() / 1000);
    }

    static void archiveCoverage(int segments, boolean recovery, boolean gap, int deferred, int unresolved) {
        if (!BuildConfig.DEBUG) return;
        recordRecoveryLine("t_us=" + now() / 1000 + " event=MUC_MAM_COVERAGE segments=" + segments
                + " recovery=" + recovery + " reconnect_gap=" + gap + " deferred=" + deferred
                + " unresolved_identity=" + unresolved);
    }

    static void incompleteHistory(Conversation room, boolean missingRange, boolean unresolved) {
        if (!BuildConfig.DEBUG) return;
        final int state = (missingRange ? 1 : 0) | (unresolved ? 2 : 0);
        if (!room.changedMamIndicator(state)) return;
        recordRecoveryLine("t_us=" + now() / 1000 + " history_incomplete range=" + missingRange
                + " unresolved_identity=" + unresolved + " room=" + recoveryTrace(room, false).room());
    }

    static void correctionRevisionMismatch(Conversation room) {
        if (BuildConfig.DEBUG) recoveryTrace(room, false).correctionRevisionMismatch();
    }

    static void identityRepair(int requested, int seen, int resolved, boolean accepted) {
        if (BuildConfig.DEBUG) recordRecoveryLine("t_us=" + now() / 1000 + " identity_repair requested=" + requested
                + " seen=" + seen + " resolved=" + resolved + " accepted=" + accepted);
    }

    static RecoveryTrace recoveryTrace(Conversation room, boolean reconnectGap) {
        if (!BuildConfig.DEBUG) return new RecoveryTrace(0, 0, reconnectGap, 0);
        synchronized (RECOVERY_ROOMS) {
            return new RecoveryTrace(RECOVERY_ROOMS.computeIfAbsent(room, ignored -> IDS.incrementAndGet()),
                    IDS.incrementAndGet(), reconnectGap, 0);
        }
    }

    // Opaque, process-local correlation across passes and checkpoint updates.
    private record RangeKey(long time, String anchor, String namespace, String clear) {}
    private record RangeTrace(RangeKey key, long id) {}
    private static final WeakHashMap<Conversation, RangeTrace[]> RANGES = new WeakHashMap<>();

    static RecoveryTrace recoveryTrace(Conversation room, Conversation.MucRecoveryState marker) {
        final var trace = recoveryTrace(room, marker.isReconnectGap());
        if (!BuildConfig.DEBUG) return trace;
        final var anchor = marker.anchor();
        final var key = new RangeKey(anchor.getTimestamp(), anchor.getReference(),
                anchor.getArchiveNamespace(), marker.clear());
        synchronized (RANGES) {
            final var slots = RANGES.computeIfAbsent(room, ignored -> new RangeTrace[2]);
            final int index = marker.isReconnectGap() ? 1 : 0;
            if (slots[index] == null || !slots[index].key().equals(key))
                slots[index] = new RangeTrace(key, IDS.incrementAndGet());
            return new RecoveryTrace(trace.room(), trace.pass(), trace.reconnectGap(), slots[index].id());
        }
    }

    record RecoveryTrace(long room, long pass, boolean reconnectGap, long rangeId) {
        void mucQuery(MessageArchiveService.Query query, long attempt) {
            if (!BuildConfig.DEBUG) return;
            final long deviceNow = System.currentTimeMillis();
            log("event=MUC_MAM_QUERY io=" + attempt + " purpose=" + query.getMucHistoryPurpose()
                    + " direction=" + query.getPagingOrder() + " preview=" + query.isRecoveryPreview()
                    + " version=" + query.version + " start=" + (query.getStart() != 0)
                    + " end=" + (query.getEnd() != 0) + " cursor=" + (query.getReference() != null)
                    + " max=" + query.getRequestedPageSize() + " " + mucCapabilities(query.getConversation())
                    + " cursor_source=" + query.diagnosticCursorSource()
                    + " deferred=" + query.isDeferredHistoryPage() + " identity_repair=" + query.isIdentityRepair()
                    + " device_start_age_days=" + scopeAgeDays(query.getStart(), deviceNow)
                    + " device_end_age_days=" + scopeAgeDays(query.getEnd(), deviceNow));
        }

        // Only day-level relative ages; never log an archive UID, JID, body or exact timestamp.
        private static String scopeAgeDays(long timestamp, long now) {
            if (timestamp == 0) return "UNBOUNDED";
            if (timestamp < 0 || now <= 0) return "UNKNOWN";
            if (timestamp > now) return "FUTURE";
            return Long.toString(java.util.concurrent.TimeUnit.MILLISECONDS.toDays(now - timestamp));
        }

        void scopeEvent(long page, boolean critical, String event) {
            scopeLine(room, pass, rangeId, page, critical, event);
        }

        void scopePlan(long page, long now, long anchor, long policyFloor, long cutoff, long selectedFloor,
                long deferredUntil, long firstUnrequested, boolean bootstrap, boolean validCursor,
                boolean provenWindowAnchor, boolean ledgerAnchor, boolean clockClipped,
                boolean untrusted, boolean futureAnchor, boolean createsDeferred, boolean deferredCursor) {
            if (!BuildConfig.DEBUG) return;
            scopeEvent(page, createsDeferred, "event=MAM_SCOPE_PLAN bootstrap=" + bootstrap + " valid_cursor=" + validCursor
                    + " proven_window_anchor=" + provenWindowAnchor + " ledger_anchor=" + ledgerAnchor
                    + " clock_clipped=" + clockClipped + " untrusted_clock=" + untrusted
                    + " future_anchor=" + futureAnchor + " creates_deferred=" + createsDeferred
                    + " deferred_cursor=" + deferredCursor + " anchor_age_days=" + scopeAgeDays(anchor, now)
                    + " policy_floor_age_days=" + scopeAgeDays(policyFloor, now)
                    + " cutoff_age_days=" + scopeAgeDays(cutoff, now)
                    + " selected_floor_age_days=" + scopeAgeDays(selectedFloor, now)
                    + " previous_deferred_until_age_days=" + scopeAgeDays(deferredUntil, now)
                    + " first_unrequested_age_days=" + scopeAgeDays(firstUnrequested, now));
        }

        void scopeFailure(long page, long attempt, XmppConnectionService.HistoryActionResult action,
                Reason reportedReason, Reason terminalReason, String barrier, boolean durable,
                boolean deferred, boolean identityRepair) {
            scopeEvent(page, true, "event=MAM_SCOPE_FAILURE io=" + attempt + " action=" + action
                    + " reason=" + reportedReason + " terminal=" + terminalReason
                    + " barrier=" + barrier + " durable=" + durable + " deferred=" + deferred
                    + " identity_repair=" + identityRepair);
        }

        void scopeCheckpoint(long page, long attempt, String kind, String state, boolean accepted) {
            scopeEvent(page, !accepted, "event=MAM_SCOPE_CHECKPOINT io=" + attempt + " kind=" + kind
                    + " write=" + state + " accepted=" + accepted);
        }

        void mucQueryResult(long attempt, int received, int stored, boolean durable, Reason reason,
                            int visible, String dispositions, int filtered, int rejected) {
            log("event=MUC_MAM_RESULT io=" + attempt + " received=" + received + " stored_new=" + stored
                    + " durable=" + durable + " reason=" + reason + " visible_new=" + visible
                    + (received > 0 && stored == 0 ? " dispositions=" + dispositions : "")
                    + " filtered=" + filtered + " rejected=" + rejected);
        }

        void start(long savedPages, boolean recent) {
            log("event=START saved_pages=" + savedPages + " recent_first=" + recent);
        }

        void automaticWindow(boolean expiredAnchor, boolean resumedCheckpoint, boolean cursor) {
            final long days = java.util.concurrent.TimeUnit.MILLISECONDS.toDays(eu.siacs.conversations.Config.MAM_MAX_CATCHUP);
            log("event=AUTO_WINDOW max_days=" + days + " expired_anchor=" + expiredAnchor
                    + " checkpoint_reused=" + resumedCheckpoint + " cursor=" + cursor);
        }

        void automaticWindowPage(int results, int stored, int visible, long youngestDays, long oldestDays) {
            log("event=AUTO_WINDOW_PAGE results=" + results + " stored_new=" + stored
                    + " visible_new=" + visible + " youngest_days=" + youngestDays
                    + " oldest_days=" + oldestDays);
        }

        void commit(MessageArchiveService.PagingOrder direction, boolean advanced, String coverage, int pending) {
            log("event=RANGE_COMMIT direction=" + direction + " cursor_advanced=" + advanced
                    + " proof=" + coverage + " pending_replay=" + pending);
        }

        void gapContentRecovery(String trigger, int attempts, boolean resumedCursor) {
            log("event=GAP_CONTENT_RECOVERY trigger=" + trigger + " gap_lookup_attempts=" + attempts
                    + " resumed_cursor=" + resumedCursor);
        }

        void page(Reason reason, int results, long savedPages) {
            log("event=PAGE phase=" + reason + " results=" + results + " saved_pages=" + savedPages);
        }

        void stop(Reason reason, boolean complete, Reason terminalReason) {
            final String event = reconnectGap ? "GAP_STOP" : "STOP";
            final String status = reconnectGap ? " covered=" : " complete=";
            log("event=" + event + " reason=" + reason + status + complete
                    + (terminalReason == null ? "" : " terminal=" + terminalReason));
        }

        void transport(Transport stage, long attempt) {
            log("event=TRANSPORT stage=" + stage + " io=" + attempt);
        }

        void archiveIdentity(long attempt, MessageArchiveService.Version version, MamArchiveIdentity.RoomId wire,
                MamArchiveIdentity.Selection candidates, ArchiveIdentityOutcome outcome) {
            archiveIdentity(attempt, version, wire, candidates, outcome, null);
        }

        void archiveIdentity(long attempt, MessageArchiveService.Version version, MamArchiveIdentity.RoomId wire,
                MamArchiveIdentity.Selection candidates, ArchiveIdentityOutcome outcome, IdentityRejection rejection) {
            final String proof = outcome.proof(wire, candidates);
            log("event=ARCHIVE_IDENTITY io=" + attempt + " mam=" + version
                    + (wire == null ? " room_id=ABSENT raw=0 room_issuer=0 sid_support=false"
                        : " room_id=" + wire.status() + " raw=" + wire.raw()
                            + " room_issuer=" + wire.roomIssuer() + " sid_support=" + wire.advertised())
                    + (candidates == null ? "" : " candidates=" + candidates.matches().size()
                        + " saturated=" + (candidates.collision() == MamArchiveIdentity.Collision.SATURATED)
                        + " matches=" + candidates.matches() + " collision=" + candidates.collision()
                        + " archive_claimed_elsewhere=" + candidates.archiveClaimedElsewhere())
                    + " classification=" + outcome.classification(proof) + " proof=" + proof
                    + " incoming_uid_scope=ROOM_ARCHIVE local_server_scope=ARCHIVE_OR_STANZA"
                    + (candidates != null && candidates.row() != null && candidates.row().getMucMamArchiveUid() != null
                        ? " local_uid_provenance=VERIFIED_MAM" : "")
                    + " room_stanza_scope=ROOM_ISSUER outcome=" + outcome
                    + (rejection == null ? "" : " rejection=" + rejection)
                    + (rejection == IdentityRejection.LEGACY_SERVER_ID_WITHOUT_CLIENT_MATCH
                        ? " local_room=UNPROVEN server_id_provenance=AMBIGUOUS client_match=false" : ""));
        }

        void deferredArchive(int stored, int replayed, int resolved, int unavailable,
                boolean checkpointed, boolean covered) {
            if (stored == 0 && replayed == 0 && resolved == 0 && unavailable == 0) return;
            log("event=DEFERRED_ARCHIVE stored_unresolved=" + stored + " replayed=" + replayed
                    + " resolved=" + resolved + " display_unavailable=" + unavailable
                    + " checkpointed=" + checkpointed + " archive_coverage=" + (covered ? "COVERED" : "UNCOVERED")
                    + " identity_consistency=" + (unavailable != 0 ? "UNRESOLVED" : "CONSISTENT"));
        }

        void historicalIdentity(long attempt, HistoricalIdentity facts) {
            log("event=HISTORICAL_IDENTITY io=" + attempt + " issue=" + facts.issue()
                    + " in_archive=" + facts.incomingArchive() + " in_room=" + facts.incomingRoom()
                    + " in_origin=" + facts.incomingOrigin() + " in_stanza=" + facts.incomingStanzaId()
                    + " local_server=" + facts.localServer() + " local_room=" + facts.localRoom()
                    + " archive_match=" + facts.sameArchive() + " room_match=" + facts.sameRoom()
                    + " nick_match=" + facts.sameNick() + " in_occupant=" + facts.incomingOccupant()
                    + " local_occupant=" + facts.localOccupant() + " occupant_match=" + facts.sameOccupant()
                    + " row=" + facts.row() + " edited=" + facts.edited() + " scs=" + facts.storage());
        }

        void archiveClock(String source, String fallback) {
            log("event=ARCHIVE_CLOCK source=" + source + " fallback=" + fallback);
        }

        void deadline(Reason reason, long attempt, int admitted, int processing, long localMillis, long networkMillis,
                LocalWork localWork) {
            log("event=DEADLINE reason=" + reason + " admitted=" + admitted
                    + " processing=" + processing + " local_ms=" + localMillis + " network_ms=" + networkMillis
                    + " local_stage=" + localWork + " io=" + attempt);
        }

        void retry(Reason reason, int attempt) {
            log("event=RETRY reason=" + reason + " attempt=" + attempt);
        }

        void correctionRetry(Reason reason) {
            log("event=RETRY kind=CORRECTION reason=" + reason);
        }

        void ambiguousCorrectionDependency() {
            log("event=EDIT_DEPENDENCY_AMBIGUOUS_TARGET");
        }

        void previewStop(Reason reason) {
            log("event=PREVIEW_STOP reason=" + reason);
        }

        void checkpointRejected() {
            log("event=CHECKPOINT_REJECTED reason=" + Reason.OWNER_CHANGED);
        }

        void correctionRevisionMismatch() {
            log("event=EDIT_RESIDENT_REVISION_MISMATCH");
        }

        void contentFailure(Reason reason) {
            log("event=RESULT_FAILURE reason=" + reason);
        }

        void archivePersistence(long attempt, ArchivePersistence reason) {
            log("event=ARCHIVE_PERSISTENCE io=" + attempt + " reason=" + reason);
        }

        private void log(String event) {
            if (!BuildConfig.DEBUG) return;
            final String line = "t_us=" + now() / 1000 + " room=" + room + " pass=" + pass + " " + event
                    + (reconnectGap ? " range=gap" : "") + (rangeId == 0 ? "" : " range_id=" + rangeId);
            recordRecoveryLine(line);
        }
    }

    static void archiveExtensionRejection(String line) {
        if (BuildConfig.DEBUG) addRecoveryLine(line);
    }

    private static void recordRecoveryLine(String line) {
        addRecoveryLine(line);
        Log.d(TAG, line);
    }

    private static void addRecoveryLine(String line) {
        synchronized (RECOVERY_HISTORY) {
            if (RECOVERY_HISTORY.size() == RECOVERY_HISTORY_LIMIT) RECOVERY_HISTORY.removeFirst();
            RECOVERY_HISTORY.addLast(line);
        }
    }

    public static String recoveryReport() {
        synchronized (RECOVERY_HISTORY) {
            if (RECOVERY_HISTORY.isEmpty()) return "";
            return "\nMAM recovery\n" + String.join("\n", RECOVERY_HISTORY) + "\n";
        }
    }

    enum AnchorSource { DISCOVERY_WAIT, EMPTY, LOCAL_TAIL, HISTORY_CLEAR, BEFORE_DISCOVERY, SAVED_RECOVERY, SAVED_GAP }

    static void mucHistoryJoin(Conversation room, AnchorSource source, boolean hasTime, boolean hasCursor) {
        if (!BuildConfig.DEBUG) return;
        recoveryTrace(room, false).log("event=MUC_HISTORY_JOIN source=" + source
                + " anchor_time=" + hasTime + " anchor_cursor=" + hasCursor
                + " resident=" + room.countMessages() + " " + mucCapabilities(room));
    }

    enum LocalHistoryProbe { EMPTY, NONEMPTY, UNAVAILABLE }

    static void mucHistoryProbe(Conversation room, LocalHistoryProbe result) {
        if (BuildConfig.DEBUG) recoveryTrace(room, false).log("event=MUC_HISTORY_PROBE local=" + result);
    }

    static void mucMamDiscovered(Conversation room) {
        if (BuildConfig.DEBUG) recoveryTrace(room, false).log("event=MUC_MAM_DISCOVERED " + mucCapabilities(room));
    }

    private static String mucCapabilities(Conversation room) {
        final var options = room.getMucOptions();
        return "disco=" + options.hasDiscoveredConfiguration() + " mam=" + options.mamSupport()
                + " sid=" + options.hasFeature(eu.siacs.conversations.xml.Namespace.STANZA_IDS) + " occupant=" + options.occupantId();
    }

    /** Measures synchronous adapter notification only, not layout, draw or frame time. */
    public static void adapter(long started) {
        if (BuildConfig.DEBUG) Log.d(TAG, "event=UI_ADAPTER duration_us=" + (now() - started) / 1000);
    }

    static Page page() {
        return BuildConfig.DEBUG
                ? new Page(new Chain(SystemClock::elapsedRealtimeNanos, line -> Log.d(TAG, line)), 0, 1, 1)
                : OFF;
    }

    // Injectable only for deterministic JVM tests; no runtime switches or retained message data.
    static Page testing(LongSupplier clock, Consumer<String> sink) {
        return new Page(new Chain(clock, sink), 0, 1, 1);
    }

    private static final class Chain {
        final long id = IDS.incrementAndGet();
        final AtomicLong ranges = new AtomicLong();
        final LongSupplier clock;
        final Consumer<String> sink;
        Chain(LongSupplier clock, Consumer<String> sink) { this.clock = clock; this.sink = sink; }
    }

    public static final class Page {
        private final Chain chain;
        private final long range;
        private final int page, attempt;
        private long sent, finReceived = -1, iqToFin = -1, finWait = -1, parse, persist, dispatch, duplicateLookup;
        private int received, duplicates, writes, failedWrites, sends, processing;
        private boolean reverse, ended;
        private int requested;
        private Page(Chain chain, long range, int page, int attempt) {
            this.chain = chain; this.range = range; this.page = page; this.attempt = attempt;
        }
        Page next() { return chain == null ? this : new Page(chain, range, page + 1, 1); }
        Page retry() { return chain == null ? this : new Page(chain, range, page, attempt + 1); }
        Page split() {
            if (chain == null) return this;
            event(Event.SPLIT);
            return new Page(chain, chain.ranges.incrementAndGet(), 1, 1);
        }
        public long begin() { return chain == null ? 0 : chain.clock.getAsLong(); }
        public void sent(boolean reverse, int requested) {
            if (chain == null) return;
            synchronized (this) {
                this.reverse = reverse;
                this.requested = requested;
                sent = begin();
                sends++;
                chain.sink.accept(prefix() + " event=SEND requested=" + requested + " sends=" + sends);
            }
        }
        public long resultStarted() {
            if (chain == null) return 0L;
            synchronized (this) {
                processing++;
                return begin();
            }
        }
        public void received() {
            if (chain == null) return;
            synchronized (this) { received++; }
        }
        public void duplicate() {
            if (chain == null) return;
            synchronized (this) { duplicates++; }
        }
        public void parsed(long started) {
            if (chain == null) return;
            synchronized (this) {
                parse += begin() - started;
                processing--;
            }
        }
        public void persisted(long started, boolean success) {
            if (chain == null) return;
            synchronized (this) {
                persist += begin() - started;
                writes++;
                if (!success) failedWrites++;
            }
        }
        public void duplicateLookup(long started) {
            if (chain == null) return;
            synchronized (this) { duplicateLookup += begin() - started; }
        }
        public void dispatched(long started) {
            if (chain == null) return;
            synchronized (this) { dispatch += begin() - started; }
        }
        void fin() {
            if (chain == null) return;
            synchronized (this) {
                iqToFin = begin() - sent;
                if (finReceived >= 0) finWait = begin() - finReceived;
            }
        }

        /** Marks the moment the FIN IQ was received, before any shared-queue wait begins. */
        void finReceived() {
            if (chain == null) return;
            synchronized (this) { if (finReceived < 0) finReceived = begin(); }
        }
        public void event(Event event) {
            if (chain == null) return;
            synchronized (this) { chain.sink.accept(prefix() + " event=" + event); }
        }
        void end(Reason reason) {
            if (chain == null) return;
            synchronized (this) {
                if (ended) return;
                ended = true;
                chain.sink.accept(prefix() + " event=END reason=" + reason
                        + " requested=" + requested + " received=" + received
                        + " duplicates=" + duplicates + " processing=" + processing
                        + " writes=" + writes + " failed_writes=" + failedWrites
                        + " iq_to_fin_us=" + (iqToFin < 0 ? -1 : iqToFin / 1000)
                        + " fin_wait_us=" + (finWait < 0 ? -1 : finWait / 1000)
                        + " elapsed_us=" + (sends == 0 ? -1 : (begin() - sent) / 1000)
                        + " parse_us=" + parse / 1000 + " persist_us=" + persist / 1000
                        + " duplicate_lookup_us=" + duplicateLookup / 1000
                        + " publish_dispatch_us=" + dispatch / 1000);
            }
        }
        private String prefix() {
            return "chain=" + chain.id + " range=" + range + " page=" + page + " attempt=" + attempt
                    + " direction=" + (reverse ? "reverse" : "forward") + " t_us=" + begin() / 1000;
        }
    }
}
