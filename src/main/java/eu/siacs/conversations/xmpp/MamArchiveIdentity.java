package eu.siacs.conversations.xmpp;

import com.google.common.base.Strings;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import java.util.Collections;
import java.util.List;

/** Server identity evidence for one result in a chronological MUC archive pass. */
public final class MamArchiveIdentity {
    public static final int CANDIDATE_LIMIT = 5; // The final slot signals saturation.

    private MamArchiveIdentity() {}

    public enum RoomIdStatus {
        ACCEPTED, ABSENT, BY_MISMATCH, INVALID_BY, INVALID_ID, CONFLICT, SUPPORT_UNCONFIRMED, REPEATED
    }

    public record RoomId(String id, RoomIdStatus status, int raw, int roomIssuer, boolean advertised) {
        public RoomId {
            if (status != RoomIdStatus.ACCEPTED) id = null;
        }

        public boolean permitsArchiveUid() {
            // A repeated value is never a wire SID. Existing archive checks still
            // have to prove ownership independently, just as for an omitted SID.
            return advertised && (status == RoomIdStatus.ABSENT
                    || status == RoomIdStatus.BY_MISMATCH || status == RoomIdStatus.REPEATED);
        }
    }

    public static RoomId inspect(Element message, Jid room, boolean advertised) {
        String id = null;
        int raw = 0;
        int issuer = 0;
        boolean invalidBy = false;
        boolean invalidId = false;
        boolean conflict = false;
        for (Element child : message.getChildren()) {
            if (!"stanza-id".equals(child.getName()) || !Namespace.STANZA_IDS.equals(child.getNamespace())) continue;
            raw++;
            final Jid by = Jid.Invalid.getNullForInvalid(child.getAttributeAsJid("by"));
            if (by == null) invalidBy = true;
            if (!room.equals(by)) continue;
            issuer++;
            final String value = child.getAttribute("id");
            if (value == null || value.isBlank()) invalidId = true;
            else if (id != null && !id.equals(value)) conflict = true;
            else id = value;
        }
        // Identical nonblank repeats cannot prove a SID but allow independent
        // archive evidence. Different values or any malformed value among
        // multiple room IDs block fallback, even if all values are blank.
        final RoomIdStatus status = conflict || (issuer > 1 && invalidId) ? RoomIdStatus.CONFLICT
                : issuer > 1 ? RoomIdStatus.REPEATED
                : invalidId ? RoomIdStatus.INVALID_ID
                : id != null ? advertised ? RoomIdStatus.ACCEPTED : RoomIdStatus.SUPPORT_UNCONFIRMED
                : raw == 0 ? RoomIdStatus.ABSENT : invalidBy ? RoomIdStatus.INVALID_BY : RoomIdStatus.BY_MISMATCH;
        return new RoomId(id, status, raw, issuer, advertised);
    }

    public enum Match { ARCHIVE, ROOM, ARCHIVE_AND_ROOM, LEGACY_ROOM, CLIENT, RESIDENT, DISTINCT_ROOM, NONE }

    /** Weak client IDs scope candidate discovery and never authorize a mutation of an existing row. */
    public record DistinctInsert(String alternateClientId, String acceptedOccupantId, boolean live,
                                 java.util.function.BooleanSupplier admission, String deferredArchiveUid,
                                 String deferredPeerUuid, boolean independentArchiveOriginal) {
        public DistinctInsert(String alternateClientId, String acceptedOccupantId, boolean live,
                              java.util.function.BooleanSupplier admission, String deferredArchiveUid, String deferredPeerUuid) {
            this(alternateClientId, acceptedOccupantId, live, admission, deferredArchiveUid, deferredPeerUuid, false);
        }
        public DistinctInsert(String alternateClientId, String acceptedOccupantId, boolean live,
                              java.util.function.BooleanSupplier admission) {
            this(alternateClientId, acceptedOccupantId, live, admission, null, null);
        }
        public DistinctInsert(String alternateClientId, String acceptedOccupantId) {
            this(alternateClientId, acceptedOccupantId, false, () -> true);
        }
    }

    public static Message liveOwner(eu.siacs.conversations.entities.Conversation room, Message incoming, List<Message> candidates) {
        if (incoming.getRoomStanzaId() == null || candidates.size() >= CANDIDATE_LIMIT) return null;
        final var owners = candidates.stream().filter(row -> incoming.getRoomStanzaId().equals(row.getRoomStanzaId())).collect(java.util.stream.Collectors.toList());
        if (owners.size() != 1 || owners.get(0).isPrivateMessage()) return null;
        final Message owner = owners.get(0);
        final var a = room.getMucOptions().acceptedOccupantId(incoming.getOccupantId());
        final var b = room.getMucOptions().acceptedOccupantId(owner.getOccupantId());
        if (a != null && b != null) return a.equals(b) ? owner : null;
        return java.util.Objects.equals(owner.getCounterpart(), incoming.getCounterpart()) ? owner : null;
    }

    /**
     * A row stored before {@code roomStanzaId} existed carries the room-issued SID only in an untyped
     * {@code serverMsgId}. The archive path already treats such a lone alias as the same stanza, and only
     * with the same corroboration used here: the scoped client ID, plus the sender checks of
     * {@link #liveOwner}. This never matches on the SID alone, and any other candidate makes it ambiguous.
     * The caller must additionally prove that the row is durable before it may absorb a delivery.
     */
    public static Message liveLegacyAlias(eu.siacs.conversations.entities.Conversation room, Message incoming,
            List<Message> candidates) {
        final String roomId = incoming.getRoomStanzaId();
        if (Strings.isNullOrEmpty(roomId) || candidates.size() != 1 || Strings.isNullOrEmpty(incoming.getRemoteMsgId())) {
            return null;
        }
        final Message row = candidates.get(0);
        if (row.getMucMamArchiveUid() != null || row.hasDeferredMamArchiveUid()
                || !Strings.isNullOrEmpty(row.getRoomStanzaId()) || !roomId.equals(row.getServerMsgId())
                || row.getStatus() != Message.STATUS_RECEIVED || row.isPrivateMessage()
                || !incoming.getRemoteMsgId().equals(row.getRemoteMsgId())) {
            return null;
        }
        final var a = room.getMucOptions().acceptedOccupantId(incoming.getOccupantId());
        final var b = room.getMucOptions().acceptedOccupantId(row.getOccupantId());
        if (a != null && b != null) return a.equals(b) ? row : null;
        return java.util.Objects.equals(row.getCounterpart(), incoming.getCounterpart()) ? row : null;
    }

    public static boolean isOriginalText(Message message) {
        return message.getStatus() == Message.STATUS_RECEIVED && message.getType() == Message.TYPE_TEXT
                && !message.isCarbon() && !message.isOOb() && !message.isDeleted()
                && !message.isRetracted() && !message.isModerated() && !message.edited()
                && (message.getEncryption() == Message.ENCRYPTION_NONE
                    || message.getEncryption() == Message.ENCRYPTION_AXOLOTL);
    }

    public static boolean distinctRoomId(String incomingRoomId, Message stored) {
        return !Strings.isNullOrEmpty(incomingRoomId) && !Strings.isNullOrEmpty(stored.getRoomStanzaId())
                && !incomingRoomId.equals(stored.getRoomStanzaId());
    }

    public enum Collision {
        NONE, SATURATED, DUPLICATE_ID_PAIR, MULTIPLE_ARCHIVE, MULTIPLE_ROOM,
        ARCHIVE_VS_ROOM, LEGACY_SERVER_ID, MULTIPLE_CLIENT
    }

    public record Selection(Message row, Collision collision, List<Match> matches,
                            boolean archiveClaimedElsewhere) {}

    public static Selection weakCandidates(int count, boolean multiple, boolean saturated, Match match) {
        final Collision collision = saturated ? Collision.SATURATED : multiple ? Collision.MULTIPLE_CLIENT : Collision.NONE;
        return new Selection(null, collision, Collections.nCopies(count, match), false);
    }

    public static Selection select(List<Message> candidates, String archive, String room, boolean explicitRoom) {
        final List<Match> matches = candidates.stream().map(row -> match(row, archive, room)).collect(java.util.stream.Collectors.toList());
        if (matches.size() >= CANDIDATE_LIMIT) return new Selection(null, Collision.SATURATED, matches, false);
        if (matches.isEmpty()) return new Selection(null, Collision.NONE, matches, false);
        if (matches.size() == 1) {
            final Message candidate = matches.get(0) == Match.NONE ? null : candidates.get(0);
            return new Selection(candidate, Collision.NONE, matches, false);
        }
        int archives = 0;
        int rooms = 0;
        int pairs = 0;
        Message roomOwner = null;
        for (int i = 0; i < matches.size(); ++i) {
            final Match match = matches.get(i);
            if (match == Match.ARCHIVE || match == Match.ARCHIVE_AND_ROOM) archives++;
            if (match == Match.ROOM || match == Match.ARCHIVE_AND_ROOM) {
                rooms++;
                roomOwner = candidates.get(i);
            }
            if (match == Match.ARCHIVE_AND_ROOM) pairs++;
        }
        final Collision collision = pairs > 1 ? Collision.DUPLICATE_ID_PAIR
                : rooms > 1 ? Collision.MULTIPLE_ROOM
                : archives > 1 ? Collision.MULTIPLE_ARCHIVE
                : archives > 0 && rooms > 0 && pairs == 0 ? Collision.ARCHIVE_VS_ROOM
                : Collision.LEGACY_SERVER_ID;

        if (explicitRoom && rooms == 1) {
            boolean archiveClaim = false;
            for (int i = 0; i < matches.size(); ++i) {
                final Message other = candidates.get(i);
                if (other == roomOwner) continue;
                final Match match = matches.get(i);
                final boolean historicalAlias = match == Match.ARCHIVE && other.getMucMamArchiveUid() == null
                        && archive.equals(other.getRoomStanzaId());
                // A retired shadow can require additional disposition evidence. Keep all rows intact.
                if ((match != Match.LEGACY_ROOM && !historicalAlias)
                        || other.isDeleted() || other.isRetracted() || other.isModerated()) {
                    return new Selection(null, collision, matches, false);
                }
                archiveClaim |= historicalAlias;
            }
            return new Selection(roomOwner, collision, matches, archiveClaim);
        }
        return new Selection(null, collision, matches, false);
    }

    private static Match match(Message row, String archive, String room) {
        final String verified = row.getMucMamArchiveUid();
        final boolean legacy = verified == null && !row.hasDeferredMamArchiveUid();
        final boolean sameArchive = archive.equals(verified) || legacy && archive.equals(row.getServerMsgId());
        if (room != null && room.equals(row.getRoomStanzaId())) {
            return sameArchive ? Match.ARCHIVE_AND_ROOM : Match.ROOM;
        }
        if (sameArchive) return Match.ARCHIVE;
        if (room != null && legacy && Strings.isNullOrEmpty(row.getRoomStanzaId()) && room.equals(row.getServerMsgId())) {
            return Match.LEGACY_ROOM;
        }
        return Match.NONE;
    }
}
