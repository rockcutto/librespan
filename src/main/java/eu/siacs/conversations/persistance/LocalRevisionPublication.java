package eu.siacs.conversations.persistance;

import android.content.ContentValues;
import android.database.Cursor;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadContext;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationRecord;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import java.util.function.BooleanSupplier;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** SQLite operations for locally authored, unformatted groupchat text. No Store I/O here. */
final class LocalRevisionPublication {
    private static final String PUBLICATION = "secure_message_payload_publication";
    private static final String REFERENCE = "secure_message_payload_reference";
    private static final String RECEIPT = "secure_message_edit_receipt";
    private static final String MODE = "secure_message_payload_mode";
    private static final String OWNER = "account_uuid=? AND message_uuid=?";
    private static final String PREFIX = "local-text-v1:";
    private static final String ROOM = "c.accountUuid=? AND c.uuid=? AND"
            + " (c.contactJid=? OR substr(c.contactJid,1,instr(c.contactJid,'/')-1)=?) AND c.mode="
            + Conversation.MODE_MULTI;
    private static final String LOCAL = " AND m.status>0 AND m.carbon=0 AND m.type=" + Message.TYPE_TEXT
            + " AND m.encryption=" + Message.ENCRYPTION_NONE + " AND m.axolotl_fingerprint IS NULL"
            + " AND m.counterpart=? AND (m.remoteMsgId IS NULL OR m.remoteMsgId=m.uuid)"
            + " AND m.body='' AND COALESCE(m.payloads,'')='' AND COALESCE(m.oob,0)=0"
            + " AND m.deleted=0 AND m.retracted=0 AND m.moderated=0";

    private LocalRevisionPublication() {}

    static boolean localIntent(String intent) { return intent != null && intent.startsWith(PREFIX); }

    private static String encode(String conversation, String room, String author, boolean original) {
        return PREFIX + new JSONArray().put(conversation).put(room).put(author).put(original).toString();
    }

    private static boolean exists(SQLiteDatabase db, String sql, String... args) {
        try (Cursor c = db.rawQuery(sql, args)) { return c.moveToFirst(); }
    }

    private static boolean activeAuthor(SQLiteDatabase db, String account, String author) {
        return exists(db, "SELECT 1 FROM accounts WHERE uuid=? AND username || '@' || server=?",
                account, author);
    }

    private static boolean uncontested(SQLiteDatabase db, String a, String m, String publication) {
        return !exists(db, "SELECT 1 FROM " + PUBLICATION + " WHERE " + OWNER
                        + " AND publication_id<>?", a, m, publication)
                && !exists(db, "SELECT 1 FROM secure_message_payload_retirement WHERE " + OWNER, a, m);
    }

    static boolean newCandidateAvailable(SQLiteDatabase db, String account, String content) {
        return !exists(db, "SELECT 1 FROM " + REFERENCE + " WHERE account_uuid=? AND content_id=?",
                        account, content)
                && !exists(db, "SELECT 1 FROM " + PUBLICATION + " WHERE account_uuid=?"
                        + " AND (content_id=? OR previous_content_id=?)", account, content, content)
                && !exists(db, "SELECT 1 FROM secure_message_payload_retirement"
                        + " WHERE account_uuid=? AND content_id=?", account, content);
    }

    static final String NO_TYPED_REPLACEMENT_RESERVATION =
            " AND NOT EXISTS (SELECT 1 FROM " + PUBLICATION
                    + " WHERE account_uuid=? AND edit_intent IS NOT NULL"
                    + " AND (content_id=? OR previous_content_id=?))";

    // The standard writers are still used by other rows in an opt-in database. Serialize
    // their admission with birth/acceptance, even before the first reference exists.
    static boolean insertUnmanaged(SQLiteDatabase db, String table, ContentValues values) {
        String[] owner = {values.getAsString("account_uuid"), values.getAsString("message_uuid")};
        String content = values.getAsString("content_id");
        db.beginTransaction();
        try {
            if (exists(db, "SELECT 1 FROM " + PUBLICATION + " WHERE " + OWNER
                    + " AND edit_intent IS NOT NULL", owner)
                    || exists(db, "SELECT 1 FROM " + PUBLICATION + " WHERE account_uuid=?"
                        + " AND edit_intent IS NOT NULL AND (content_id=? OR previous_content_id=?)",
                        owner[0], content, content)
                    || exists(db, "SELECT 1 FROM " + REFERENCE + " WHERE " + OWNER
                    + " AND edit_basis IS NOT NULL", owner)) return false;
            if (db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_IGNORE) == -1) return false;
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static boolean currentOwner(SQLiteDatabase db, String a, String m, String conv, String room,
                                        String mode) {
        return exists(db, "SELECT 1 FROM messages m JOIN conversations c ON c.uuid=m.conversationUuid"
                + " JOIN " + MODE + " s ON s.account_uuid=c.accountUuid AND s.message_uuid=m.uuid"
                + " WHERE " + ROOM + " AND m.uuid=?" + LOCAL + " AND s.mode=?",
                a, conv, room, room, m, room, mode);
    }

    static boolean prepare(SQLiteDatabase db, SecureMessagePayloadPublicationRecord p,
                           String conv, String room, String author, Message fresh) {
        String a = p.getAccountUuid(), m = p.getMessageUuid(), id = p.getPublicationId();
        boolean original = fresh != null;
        if (conv == null || conv.isBlank() || conv.length() > 1024 || room == null
                || author == null || author.isBlank() || author.length() > 3071 || room.isBlank() || room.length() > 3071 || !p.getHasEditIntent()
                || !SecureMessagePayloadContext.NAMESPACE.equals(p.getNamespace())
                || !"PREPARED".equals(p.getPhase().name())
                || original != (p.getPreviousContentId() == null)) return false;
        if (db.inTransaction()) throw new IllegalStateException("Preparation owns its transaction");
        db.beginTransaction();
        try {
            if (!activeAuthor(db, a, author) || !uncontested(db, a, m, id)
                    || !newCandidateAvailable(db, a, p.getContentId()) || exists(db, "SELECT 1 FROM " + RECEIPT
                    + " WHERE " + OWNER + " AND wire_id=?", a, m, id)) return false;
            if (original) {
                // Never adopt a pre-existing Message. Birth of the local row and its evidence
                // must be one transaction, including in the crash-before-Store-commit window.
                if (!m.equals(fresh.getUuid()) || !conv.equals(fresh.getConversationUuid())
                        || !a.equals(fresh.getConversation().getAccount().getUuid())
                        || fresh.edited() || !m.equals(fresh.getCorrectionTargetId())
                        || !exists(db, "SELECT 1 FROM conversations c WHERE " + ROOM, a, conv, room, room))
                    return false;
                ContentValues row = fresh.getContentValues();
                row.put(Message.BODY, "");
                row.put(Message.STATUS, Message.STATUS_WAITING);
                db.insertOrThrow(Message.TABLENAME, null, row);
                ContentValues mode = new ContentValues();
                mode.put("account_uuid", a);
                mode.put("message_uuid", m);
                mode.put("mode", "pending");
                mode.put("updated_at", p.getCreatedAt());
                db.insertOrThrow(MODE, null, mode);
            } else if (!predecessor(db, a, m, p.getPreviousContentId(), conv, room, author)
                    || previouslyPublished(db, a, m, p.getContentId())) {
                return false;
            }
            if (!currentOwner(db, a, m, conv, room, original ? "pending" : "protected")) return false;
            ContentValues values = new ContentValues();
            values.put("publication_id", id);
            values.put("account_uuid", a);
            values.put("message_uuid", m);
            values.put("content_id", p.getContentId());
            values.put("previous_content_id", p.getPreviousContentId());
            values.put("namespace", p.getNamespace());
            values.put("phase", p.getPhase().name());
            values.put("created_at", p.getCreatedAt());
            values.put("updated_at", p.getUpdatedAt());
            values.put("edit_intent", encode(conv, room, author, original));
            db.insertOrThrow(PUBLICATION, null, values);
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    private static boolean predecessor(SQLiteDatabase db, String a, String m, String prev,
                                       String conv, String room, String author) {
        return exists(db, "SELECT 1 FROM " + REFERENCE + " r WHERE r.account_uuid=? AND r.message_uuid=?"
                + " AND r.content_id=? AND ((r.edit_basis=? AND EXISTS (SELECT 1 FROM messages m"
                + " WHERE m.uuid=r.message_uuid AND m.roomStanzaId IS NOT NULL AND m.roomStanzaId<>''"
                + " AND m.status IN (" + Message.STATUS_SEND_RECEIVED + "," + Message.STATUS_SEND_DISPLAYED
                + "))) OR (r.edit_basis='edit' AND EXISTS"
                + " (SELECT 1 FROM " + RECEIPT + " e WHERE e.account_uuid=r.account_uuid"
                + " AND e.message_uuid=r.message_uuid AND e.content_id=r.content_id AND e.conversation_uuid=?"
                + " AND e.counterpart=? AND e.target_id=r.message_uuid AND e.author_kind='local'"
                + " AND e.author_id=?)))", a, m, prev, encode(conv, room, author, true), conv, room, author);
    }

    private static boolean previouslyPublished(SQLiteDatabase db, String account, String message,
                                               String candidate) {
        // The original appears as the predecessor of E1. Every accepted edit has its own receipt.
        return exists(db, "SELECT 1 FROM " + RECEIPT + " WHERE " + OWNER
                + " AND (content_id=? OR previous_content_id=?)", account, message, candidate, candidate);
    }

    /** Called inside the same transaction and after the same terminal Store check as archived edits. */
    static boolean accept(SQLiteDatabase db, SecureMessagePayloadReference ref, String id, String prev,
                          String intent, String phase) throws JSONException {
        if (!db.inTransaction()) throw new IllegalStateException("Acceptance requires transaction");
        if (intent.length() > 16384) return false;
        JSONArray fields = new JSONArray(intent.substring(PREFIX.length()));
        String conv = fields.getString(0), room = fields.getString(1), author = fields.getString(2);
        boolean original = fields.getBoolean(3);
        if (!intent.equals(encode(conv, room, author, original)) || original != (prev == null)) return false;
        String a = ref.getAccountUuid(), m = ref.getMessageUuid(), next = ref.getContentId();
        if (!activeAuthor(db, a, author) || !uncontested(db, a, m, id)) return false;
        if ("MESSAGE_LINKED".equals(phase) || "FINALIZED".equals(phase)) {
            if (!currentOwner(db, a, m, conv, room, "protected")
                    || !exists(db, "SELECT 1 FROM " + REFERENCE + " WHERE " + OWNER
                        + " AND content_id=? AND edit_basis=?", a, m, next, original ? intent : "edit"))
                return false;
            if (original) return exists(db, "SELECT 1 FROM messages WHERE uuid=?"
                    + " AND (edited IS NULL OR edited='[]')", m);
            return exists(db, "SELECT 1 FROM " + RECEIPT + " WHERE " + OWNER
                    + " AND content_id=? AND previous_content_id=? AND wire_id=? AND conversation_uuid=?"
                    + " AND counterpart=? AND target_id=? AND author_kind='local' AND author_id=?",
                    a, m, next, prev, id, conv, room, m, author) && originalTargetIsRetained(db, m);
        }
        if (!"PREPARED".equals(phase) && !"STORE_COMMITTED".equals(phase)) return false;
        if (!currentOwner(db, a, m, conv, room, original ? "pending" : "protected")) return false;
        long now = System.currentTimeMillis();
        ContentValues link = new ContentValues();
        link.put("content_id", next);
        link.put("edit_basis", original ? intent : "edit");
        link.put("updated_at", now);
        if (original) {
            if (!exists(db, "SELECT 1 FROM messages WHERE uuid=? AND (edited IS NULL OR edited='[]')", m))
                return false;
            link.put("account_uuid", a);
            link.put("message_uuid", m);
            link.put("created_at", now);
            db.insertOrThrow(REFERENCE, null, link);
            ContentValues mode = new ContentValues();
            mode.put("mode", "protected");
            mode.put("updated_at", now);
            if (db.update(MODE, mode, OWNER + " AND mode='pending'", new String[]{a, m}) != 1) return false;
        } else {
            if (!predecessor(db, a, m, prev, conv, room, author)
                    || previouslyPublished(db, a, m, next) || !retainTarget(db, m)
                    || exists(db, "SELECT 1 FROM " + RECEIPT + " WHERE " + OWNER + " AND wire_id=?", a, m, id))
                return false;
            if (db.update(REFERENCE, link, OWNER + " AND content_id=?",
                    new String[]{a, m, prev}) != 1) return false;
            ContentValues e = new ContentValues();
            e.put("account_uuid", a);
            e.put("conversation_uuid", conv);
            e.put("message_uuid", m);
            e.put("previous_content_id", prev);
            e.put("content_id", next);
            e.put("target_id", m);
            e.put("counterpart", room);
            e.put("author_kind", "local");
            e.put("author_id", author);
            e.put("wire_id", id);
            db.insertOrThrow(RECEIPT, null, e);
        }
        ContentValues linked = new ContentValues();
        linked.put("phase", "MESSAGE_LINKED");
        linked.put("updated_at", now);
        return db.update(PUBLICATION, linked, "publication_id=? AND phase=?", new String[]{id, phase}) == 1;
    }

    private static boolean originalTargetIsRetained(SQLiteDatabase db, String m) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT edited FROM messages WHERE uuid=?", new String[]{m})) {
            if (!c.moveToFirst() || c.isNull(0)) return false;
            JSONArray edits = new JSONArray(c.getString(0));
            return edits.length() > 0 && m.equals(edits.getJSONObject(0).opt("edited_id"));
        }
    }

    // Keep the original archive anchor. Receipts carry the correction identities separately.
    private static boolean retainTarget(SQLiteDatabase db, String m) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT edited,serverMsgId FROM messages WHERE uuid=?", new String[]{m})) {
            if (!c.moveToFirst()) return false;
            JSONArray edits = c.isNull(0) ? new JSONArray() : new JSONArray(c.getString(0));
            if (edits.length() > 128) return false;
            boolean present = false;
            String server = c.getString(1);
            for (int i = 0; i < edits.length(); i++) {
                JSONObject e = edits.getJSONObject(i);
                if (!m.equals(e.opt("edited_id"))) return false;
                if (java.util.Objects.equals(server, e.opt("server_msg_id"))) present = true;
            }
            if (!present && edits.length() < 128)
                edits.put(new JSONObject().put("edited_id", m).put("server_msg_id", server));
            ContentValues values = new ContentValues();
            values.put(Message.EDITED, edits.toString());
            return db.update(Message.TABLENAME, values, "uuid=?", new String[]{m}) == 1;
        }
    }

    /** Accepted current revisions awaiting confirmed room reflection. The queue stores no body. */
    static java.util.List<SecureMessagePayloadReference> pending(
            SQLiteDatabase db, String account, String conversation, String afterMessage) {
        String sql = "SELECT e.message_uuid,e.content_id FROM " + RECEIPT + " e JOIN " + REFERENCE
                + " r ON r.account_uuid=e.account_uuid AND r.message_uuid=e.message_uuid AND r.content_id=e.content_id"
                + " WHERE e.account_uuid=? AND e.conversation_uuid=? AND e.message_uuid>?"
                + " AND r.edit_basis='edit' AND e.author_kind='local' AND e.archive_id IS NULL"
                + " ORDER BY e.message_uuid LIMIT 32";
        var result = new java.util.ArrayList<SecureMessagePayloadReference>();
        try (Cursor c = db.rawQuery(sql, new String[]{account, conversation, afterMessage})) {
            while (c.moveToNext()) {
                result.add(new SecureMessagePayloadReference(account, c.getString(0), c.getString(1),
                        SecureMessagePayloadContext.NAMESPACE));
            }
        }
        return result;
    }

    /** Keep the original's delivery state without writing a resident body or edit snapshot. */
    static boolean updateOriginalDelivery(SQLiteDatabase db, String account, String conversation, String uuid,
                                          int status, String serverId, String roomId) {
        if (status <= Message.STATUS_RECEIVED) return false;
        ContentValues values = new ContentValues();
        values.put(Message.STATUS, status);
        if (serverId != null) values.put(Message.SERVER_MSG_ID, serverId);
        if (roomId != null) values.put(Message.ROOM_STANZA_ID, roomId);
        String selection = "uuid=? AND conversationUuid=? AND retracted=0 AND moderated=0"
                + " AND coalesce(deleted,0)=0 AND EXISTS (SELECT 1 FROM secure_message_payload_reference r"
                + " JOIN conversations c ON c.accountUuid=r.account_uuid WHERE c.uuid=messages.conversationUuid"
                + " AND r.account_uuid=? AND r.message_uuid=messages.uuid AND substr(r.edit_basis,1,?)=?)"
                + " AND NOT EXISTS (SELECT 1 FROM secure_message_payload_retirement t"
                + " WHERE t.account_uuid=? AND t.message_uuid=messages.uuid)"
                + " AND (status NOT IN (" + Message.STATUS_SEND_RECEIVED + "," + Message.STATUS_SEND_DISPLAYED
                + ") OR status<=?)";
        var args = new java.util.ArrayList<>(java.util.List.of(uuid, conversation, account,
                Integer.toString(PREFIX.length()), PREFIX, account, Integer.toString(status)));
        if (serverId != null) {
            selection += " AND (serverMsgId IS NULL OR serverMsgId=?)";
            args.add(serverId);
        }
        if (roomId != null) {
            selection += " AND (roomStanzaId IS NULL OR roomStanzaId=?)"
                    + " AND NOT EXISTS (SELECT 1 FROM messages other WHERE other.conversationUuid=messages.conversationUuid"
                    + " AND other.uuid<>messages.uuid AND other.roomStanzaId=?)";
            args.add(roomId);
            args.add(roomId);
        }
        return db.update(Message.TABLENAME, values, selection, args.toArray(new String[0])) == 1;
    }

    /** Exact committed revision only. This is also the ID for a retry after process death. */
    static String currentWire(SQLiteDatabase db, SecureMessagePayloadReference ref, String conv, String room, String author,
                              boolean pendingOnly) {
        String sql = "SELECT e.wire_id FROM " + RECEIPT + " e JOIN " + REFERENCE
                + " r ON e.account_uuid=r.account_uuid AND e.message_uuid=r.message_uuid AND e.content_id=r.content_id"
                + " JOIN messages m ON m.uuid=r.message_uuid JOIN conversations c ON c.uuid=m.conversationUuid"
                + " JOIN " + MODE + " s ON s.account_uuid=c.accountUuid AND s.message_uuid=m.uuid"
                + " WHERE " + ROOM + " AND m.uuid=?" + LOCAL + " AND s.mode='protected' AND r.edit_basis='edit'"
                + " AND e.account_uuid=c.accountUuid AND e.conversation_uuid=c.uuid AND e.content_id=?"
                + " AND e.target_id=m.uuid AND e.counterpart=m.counterpart AND e.author_kind='local'"
                + " AND e.author_id=? AND e.author_id=(SELECT username || '@' || server FROM accounts WHERE uuid=c.accountUuid) AND NOT EXISTS (SELECT 1 FROM " + PUBLICATION
                + " p WHERE p.account_uuid=e.account_uuid AND p.message_uuid=m.uuid)"
                + " AND NOT EXISTS (SELECT 1 FROM secure_message_payload_retirement t"
                + " WHERE t.account_uuid=e.account_uuid AND t.message_uuid=m.uuid)";
        try (Cursor c = db.rawQuery(sql + (pendingOnly ? " AND e.archive_id IS NULL" : ""), new String[]{ref.getAccountUuid(), conv, room, room,
                ref.getMessageUuid(), room, ref.getContentId(), author})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    /**
     * Classify from one SQLite snapshot. With no verified object this call is read-only, including
     * for duplicate and superseded receipts. The worker must verify the exact body before binding.
     */
    static LocalRevisionReplay.Result inspectEcho(SQLiteDatabase db, String account, String conv, String room,
                                           String author, String target, String wire, String archive,
                                           SecureMessagePayloadReference verified, boolean fromMam,
                                           BooleanSupplier admission) {
        if (!admission.getAsBoolean()) return LocalRevisionReplay.UNAVAILABLE.result();
        if (db.inTransaction()) throw new IllegalStateException("Reflection owns its transaction");
        db.beginTransaction();
        try {
            if (!activeAuthor(db, account, author) || !currentOwner(db, account, target, conv, room, "protected")) {
                return LocalRevisionReplay.INELIGIBLE.result();
            }
            String sql = "SELECT content_id,message_uuid,wire_id,archive_id,author_kind,author_id,target_id,counterpart"
                    + " FROM " + RECEIPT + " WHERE account_uuid=? AND conversation_uuid=?"
                    + " AND (archive_id=? OR (wire_id=? AND author_kind='local' AND author_id=?))";
            String content;
            String boundArchive;
            try (Cursor c = db.rawQuery(sql, new String[]{account, conv, archive, wire, author})) {
                if (!c.moveToFirst()) return LocalRevisionReplay.UNKNOWN.result();
                content = c.getString(0);
                boundArchive = c.getString(3);
                if (!target.equals(c.getString(1)) || !wire.equals(c.getString(2))
                        || (boundArchive != null && !archive.equals(boundArchive))
                        || !"local".equals(c.getString(4)) || !author.equals(c.getString(5))
                        || !target.equals(c.getString(6)) || !room.equals(c.getString(7)) || c.moveToNext()) {
                    return LocalRevisionReplay.CONFLICT.result();
                }
            }
            try (Cursor current = db.rawQuery("SELECT content_id,edit_basis FROM " + REFERENCE
                    + " WHERE " + OWNER, new String[]{account, target})) {
                if (!current.moveToFirst() || !"edit".equals(current.getString(1))) {
                    return LocalRevisionReplay.UNAVAILABLE.result();
                }
                String head = current.getString(0);
                if (!content.equals(head)) {
                    if (!predecessor(db, account, target, head, conv, room, author)) {
                        return LocalRevisionReplay.UNAVAILABLE.result();
                    }
                    if (!fromMam) return LocalRevisionReplay.STALE.result();
                    var currentReference = new SecureMessagePayloadReference(account, target, head,
                            SecureMessagePayloadContext.NAMESPACE);
                    if (currentWire(db, currentReference, conv, room, author, false) == null) {
                        return LocalRevisionReplay.UNAVAILABLE.result();
                    }
                    if (verified == null) {
                        return new LocalRevisionReplay.Result(LocalRevisionReplay.VERIFY_STALE, currentReference);
                    }
                    if (!verified.equals(currentReference)) return LocalRevisionReplay.STALE.result();
                    // The retired body cannot be compared. A trusted archive can establish the
                    // identity of this superseded receipt without modifying the current revision.
                    if (boundArchive == null && !bindArchive(db, account, target, content, archive)) {
                        return LocalRevisionReplay.CONFLICT.result();
                    }
                    if (!admission.getAsBoolean()) return LocalRevisionReplay.UNAVAILABLE.result();
                    db.setTransactionSuccessful();
                    return LocalRevisionReplay.STALE_CONFIRMED.result();
                }
            }
            var reference = new SecureMessagePayloadReference(account, target, content,
                    SecureMessagePayloadContext.NAMESPACE);
            if (!wire.equals(currentWire(db, reference, conv, room, author, false))) {
                return LocalRevisionReplay.UNAVAILABLE.result();
            }
            if (verified == null) {
                return new LocalRevisionReplay.Result(LocalRevisionReplay.VERIFY, reference);
            }
            if (!reference.equals(verified)) return LocalRevisionReplay.CONFLICT.result();
            if (!admission.getAsBoolean()) return LocalRevisionReplay.UNAVAILABLE.result();
            if (boundArchive != null) return LocalRevisionReplay.DUPLICATE.result();
            if (!bindArchive(db, account, target, content, archive)) return LocalRevisionReplay.CONFLICT.result();
            if (!admission.getAsBoolean()) return LocalRevisionReplay.UNAVAILABLE.result();
            db.setTransactionSuccessful();
            return LocalRevisionReplay.BOUND.result();
        } finally {
            db.endTransaction();
        }
    }

    private static boolean bindArchive(SQLiteDatabase db, String account, String target, String content,
                                       String archive) {
        ContentValues values = new ContentValues();
        values.put("archive_id", archive);
        return db.update(RECEIPT, values, OWNER + " AND content_id=? AND archive_id IS NULL",
                new String[]{account, target, content}) == 1;
    }
}
