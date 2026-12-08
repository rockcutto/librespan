package eu.siacs.conversations.services;

import android.util.Log;
import eu.siacs.conversations.BuildConfig;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import eu.siacs.conversations.xmpp.mam.MamReference;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.LongFunction;

/**
 * TEMPORARY, DEBUG-only probe for MUC join-history duplication. It only observes: no decision in the
 * join, parser or database path reads anything from here.
 *
 * <p>Events are exported in the UI Performance report ({@link #report()}), in their own bounded store so
 * unrelated MAM diagnostics cannot evict them. Privacy contract of that report: no JIDs, stanza or message
 * ids, uuids, bodies or payloads. Rooms, joins and messages are process-local counters; times are relative
 * offsets plus the device wall clock at the event ({@code wall_ms}), which is what a clock-skew check needs.
 */
public final class MucJoinDiagnostics {
    private static final int CONTROL_LIMIT = 64;
    private static final int MESSAGE_LIMIT = 256;
    /** Per-message events are only kept for the replay window after a join presence. */
    private static final long REPLAY_WINDOW_MS = 5 * 60_000L;
    private static final String TAG = "LibreSpanMucJoin";
    private static final Set<String> KNOWN_ERRORS = Set.of("item-not-found", "service-unavailable",
            "feature-not-implemented", "forbidden", "not-acceptable", "internal-server-error",
            "recipient-unavailable", "remote-server-not-found", "remote-server-timeout", "bad-request",
            "not-allowed", "policy-violation", "resource-constraint");

    private record Line(long seq, String text) {}

    private static final class Join {
        final long id;
        final long room;
        volatile long floorMs = -1;
        volatile long presenceAt;

        Join(long id, long room) {
            this.id = id;
            this.room = room;
        }
    }

    private static final Object LOCK = new Object();
    private static final ArrayDeque<Line> CONTROL = new ArrayDeque<>();
    private static final ArrayDeque<Line> MESSAGES = new ArrayDeque<>();
    private static final WeakHashMap<Object, Join> JOINS = new WeakHashMap<>();
    private static final WeakHashMap<Conversation, Long> ROOMS = new WeakHashMap<>();
    private static final WeakHashMap<Message, Long> MESSAGE_IDS = new WeakHashMap<>();
    private static long seq;
    private static long ids;
    private static long droppedControl;
    private static long droppedMessages;

    private MucJoinDiagnostics() {}

    // ---- opaque, process-local identifiers -------------------------------------------------------

    private static Join join(final MucOptions options) {
        synchronized (LOCK) {
            final Object key = options.getJoinAttempt();
            Join join = JOINS.get(key);
            if (join == null) {
                join = new Join(++ids, room(options.getConversation()));
                JOINS.put(key, join);
            }
            return join;
        }
    }

    private static long room(final Conversation room) {
        synchronized (LOCK) {
            Long id = ROOMS.get(room);
            if (id == null) {
                id = ++ids;
                ROOMS.put(room, id);
            }
            return id;
        }
    }

    private static long messageId(final Message message) {
        synchronized (LOCK) {
            Long id = MESSAGE_IDS.get(message);
            if (id == null) {
                id = ++ids;
                MESSAGE_IDS.put(message, id);
            }
            return id;
        }
    }

    // ---- bounded store ---------------------------------------------------------------------------

    private static void record(final boolean control, final String event, final LongFunction<String> fields) {
        if (!BuildConfig.DEBUG) return;
        try {
            final long now = System.currentTimeMillis();
            final String body = fields.apply(now);
            if (body == null) return; // not recorded (outside the replay window, or no matching live stanza)
            final String text;
            final long number;
            synchronized (LOCK) {
                number = ++seq;
                text = "seq=" + number + " wall_ms=" + now + " " + event + " " + body;
                final ArrayDeque<Line> store = control ? CONTROL : MESSAGES;
                if (store.size() == (control ? CONTROL_LIMIT : MESSAGE_LIMIT)) {
                    store.removeFirst();
                    if (control) ++droppedControl;
                    else ++droppedMessages;
                }
                store.addLast(new Line(number, text));
            }
            Log.d(TAG, text);
        } catch (RuntimeException ignored) {
            // A diagnostic must never affect the join, parse or persistence path.
        }
    }

    /** The exported report section: both stores merged in event order, or "" if nothing was recorded. */
    public static String report() {
        synchronized (LOCK) {
            if (CONTROL.isEmpty() && MESSAGES.isEmpty()) return "";
            final StringBuilder out = new StringBuilder("\nMUC join\n");
            out.append("limits control=").append(CONTROL_LIMIT).append(" messages=").append(MESSAGE_LIMIT)
                    .append(" replay_window_ms=").append(REPLAY_WINDOW_MS)
                    .append(" dropped_control=").append(droppedControl)
                    .append(" dropped_messages=").append(droppedMessages).append('\n');
            final var control = CONTROL.iterator();
            final var messages = MESSAGES.iterator();
            Line a = control.hasNext() ? control.next() : null;
            Line b = messages.hasNext() ? messages.next() : null;
            while (a != null || b != null) {
                if (b == null || a != null && a.seq() < b.seq()) {
                    out.append(a.text()).append('\n');
                    a = control.hasNext() ? control.next() : null;
                } else {
                    out.append(b.text()).append('\n');
                    b = messages.hasNext() ? messages.next() : null;
                }
            }
            return out.toString();
        }
    }

    static void clearForTest() {
        synchronized (LOCK) {
            CONTROL.clear();
            MESSAGES.clear();
            JOINS.clear();
            ROOMS.clear();
            MESSAGE_IDS.clear();
            seq = 0;
            ids = 0;
            droppedControl = 0;
            droppedMessages = 0;
        }
    }

    // ---- event formatting (identifier-free) ------------------------------------------------------

    private static String row(final Message m, final long now) {
        return m == null ? "none" : "st=" + m.getStatus() + ",age_ms=" + (now - m.getTimeSent())
                + ",srv_id=" + (m.getServerMsgId() != null) + ",room_id=" + (m.getRoomStanzaId() != null)
                + ",carbon=" + m.isCarbon();
    }

    private static String ageOrNa(final long now, final long time) {
        return time < 0 ? "n/a" : String.valueOf(now - time);
    }

    /** MUC_PRESENCE_SENT: at the moment the join presence is handed to the transport. {@code floor == null}: MAM owns history. */
    public static void presence(final Conversation room, final MucOptions options, final MamReference floor) {
        record(true, "MUC_PRESENCE_SENT", now -> {
            final Join join = join(options);
            join.presenceAt = now;
            join.floorMs = floor == null ? -1 : floor.getTimestamp();
            final List<Message> rows = room.snapshotMessages();
            // Mirrors Conversation.getLastMessageTransmitted(): newest non-private row that is
            // received, a carbon or carries a serverMsgId.
            Message newest = null;
            Message anchor = null;
            int newerThanFloor = 0;
            int newerNonAnchor = 0;
            for (int i = rows.size() - 1; i >= 0; --i) {
                final Message m = rows.get(i);
                if (m.isPrivateMessage()) continue;
                if (newest == null) newest = m;
                final boolean qualifies = m.getStatus() == Message.STATUS_RECEIVED || m.isCarbon()
                        || m.getServerMsgId() != null;
                if (anchor == null && qualifies) anchor = m;
                if (floor != null && m.getTimeSent() > floor.getTimestamp()) {
                    ++newerThanFloor;
                    if (!qualifies) ++newerNonAnchor;
                }
            }
            final String floorSource = floor == null ? "n/a"
                    : floor.getTimestamp() <= 0 ? "ZERO"
                    : anchor != null && anchor.getTimeSent() == floor.getTimestamp() ? "ANCHOR_ROW"
                    : "HISTORY_CLEAR";
            return "join=" + join.id + " room=" + join.room + " history=" + (floor == null ? "maxchars0" : "since")
                    + " floor_age_ms=" + (floor == null ? "n/a" : ageOrNa(now, floor.getTimestamp()))
                    + " floor_source=" + floorSource
                    + " floor_has_ref=" + (floor != null && floor.getReference() != null)
                    + " resident=" + rows.size() + " newest=[" + row(newest, now) + "] anchor=[" + row(anchor, now) + "]"
                    + " rows_newer_than_floor=" + newerThanFloor + " not_anchor_eligible=" + newerNonAnchor
                    + " disco=" + options.hasDiscoveredConfiguration() + " mam=" + options.mamSupport()
                    + " sid=" + options.hasFeature(Namespace.STANZA_IDS) + " occupant=" + options.occupantId()
                    + " unresolved_clear=" + room.hasUnresolvedMucClear();
        });
    }

    /** MUC_DISCO_FAILED_JOIN_ANYWAY: onFetchFailed fell through to join(). The error is reduced to a known class. */
    public static void joinWithoutDisco(final MucOptions options, final String errorCondition) {
        record(true, "MUC_DISCO_FAILED_JOIN_ANYWAY", now -> {
            final Join join = join(options);
            return "join=" + join.id + " room=" + join.room + " error="
                    + (errorCondition == null ? "none" : KNOWN_ERRORS.contains(errorCondition) ? errorCondition : "other")
                    + " disco=" + options.hasDiscoveredConfiguration();
        });
    }

    /** MUC_DISCO_APPLIED: discovery result applied to the options that sent (or will send) the presence. */
    public static void discoApplied(final MucOptions options) {
        record(true, "MUC_DISCO_APPLIED", now -> {
            final Join join = join(options);
            return "join=" + join.id + " room=" + join.room + " presence_sent=" + (join.presenceAt > 0)
                    + " ms_since_presence=" + (join.presenceAt > 0 ? now - join.presenceAt : -1)
                    + " mam=" + options.mamSupport() + " sid=" + options.hasFeature(Namespace.STANZA_IDS)
                    + " occupant=" + options.occupantId();
        });
    }

    /**
     * MUC_LIVE_STANZA: in MessageParser, right after the live-original lookup replaced the resident candidate.
     * {@code resident} is what findDuplicateMessage returned before it was replaced. Only recorded inside the
     * replay window after a join presence.
     */
    public static void liveStanza(final Conversation room, final Message message,
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final Message resident, final Message ownerBySlot, final boolean slotPresent, final int slotRows,
            final MamArchiveIdentity.RoomId wire, final boolean smCatchup) {
        if (!BuildConfig.DEBUG) return;
        record(false, "MUC_LIVE_STANZA", now -> {
            final MucOptions options = room.getMucOptions();
            final Join join = join(options);
            if (join.presenceAt <= 0 || now - join.presenceAt > REPLAY_WINDOW_MS) return null;
            final Element delay = packet.findChild("delay", "urn:xmpp:delay");
            final Jid delayFrom = delay == null ? null : Jid.Invalid.getNullForInvalid(delay.getAttributeAsJid("from"));
            return "join=" + join.id + " room=" + join.room + " m=" + messageId(message)
                    + " delay=" + (delay != null) + " delay_from_room=" + (delayFrom != null
                            && delayFrom.asBareJid().equals(room.getJid().asBareJid()))
                    + " time_sent_minus_floor_ms=" + (join.floorMs < 0 ? "n/a" : String.valueOf(message.getTimeSent() - join.floorMs))
                    + " now_minus_time_sent_ms=" + (now - message.getTimeSent())
                    + " ms_since_presence=" + (now - join.presenceAt)
                    + " resident_candidate=[" + row(resident, now) + "] slot=" + slotPresent + " slot_rows=" + slotRows
                    + " slot_owner=" + (ownerBySlot != null) + " sm_catchup=" + smCatchup
                    + " wire_status=" + wire.status() + " wire_id=" + (wire.id() != null) + " wire_raw=" + wire.raw()
                    + " wire_advertised=" + wire.advertised() + " occupant_id=" + (message.getOccupantId() != null)
                    + " client_id=" + (message.getRemoteMsgId() != null)
                    + " disco=" + options.hasDiscoveredConfiguration() + " mam=" + options.mamSupport()
                    + " sid=" + options.hasFeature(Namespace.STANZA_IDS);
        });
    }

    public enum LegacyReplayDecision {
        NO_WINDOW, TIME, SHAPE, KIND, NO_CANDIDATE, CANDIDATE_LIMIT,
        IDENTITY, CONTENT, UNAVAILABLE, STALE, SUPPRESSED
    }

    /** Bounded, redacted decision; detail and branch are fixed internal codes, not stanza data. */
    public static void legacyReplayDecision(final Conversation room, final Message message,
            final LegacyReplayDecision decision, final String detail, final String branch, final int count) {
        if (!BuildConfig.DEBUG) return;
        record(false, "MUC_LEGACY_REPLAY", now -> {
            final Join join = join(room.getMucOptions());
            if (join.presenceAt <= 0 || now - join.presenceAt > REPLAY_WINDOW_MS) return null;
            return "join=" + join.id + " room=" + join.room + " m=" + messageId(message)
                    + " outcome=" + (decision == LegacyReplayDecision.SUPPRESSED ? "SUPPRESSED" : "PASSTHROUGH")
                    + " reason=" + decision.name() + " detail=" + (detail == null ? "-" : detail)
                    + " branch=" + (branch == null ? "-" : branch) + " candidates=" + count
                    + " status=" + message.getStatus() + " carbon=" + message.isCarbon()
                    + " ms_since_presence=" + (now - join.presenceAt)
                    + " time_sent_minus_floor_ms=" + (join.floorMs < 0 ? "n/a"
                            : String.valueOf(message.getTimeSent() - join.floorMs));
        });
    }

    /**
     * MUC_DUPLICATE_ADMISSION: in the SQL admission check for a live delivery with no verified room id. The check
     * runs no owner lookup there, so this records what weak local candidates existed and were not trusted. Only
     * recorded for a message whose MUC_LIVE_STANZA was recorded.
     */
    public static void admittedWithoutRoomId(final Conversation room, final Message message,
            final List<Message> weakCandidates) {
        if (!BuildConfig.DEBUG) return;
        record(false, "MUC_DUPLICATE_ADMISSION", now -> {
            final Join join = join(room.getMucOptions());
            synchronized (LOCK) {
                if (!MESSAGE_IDS.containsKey(message)) return null;
            }
            final StringBuilder candidates = new StringBuilder();
            for (int i = 0; i < Math.min(3, weakCandidates.size()); ++i) {
                final Message c = weakCandidates.get(i);
                candidates.append(" cand").append(i).append("=[").append(row(c, now))
                        .append(",d_ms=").append(c.getTimeSent() - message.getTimeSent()).append(']');
            }
            return "join=" + join.id + " room=" + join.room + " m=" + messageId(message) + " reason=room_id_null"
                    + " ms_since_presence=" + (join.presenceAt > 0 ? now - join.presenceAt : -1)
                    + " time_sent_minus_floor_ms=" + (join.floorMs < 0 ? "n/a" : String.valueOf(message.getTimeSent() - join.floorMs))
                    + " weak_candidates=" + weakCandidates.size() + candidates;
        });
    }
}
