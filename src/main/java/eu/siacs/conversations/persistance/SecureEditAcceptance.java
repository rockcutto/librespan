package eu.siacs.conversations.persistance;

import android.content.ContentValues;
import android.database.Cursor;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.Reaction;
import java.util.Collection;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadContext;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationRecord;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationPhase;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.json.JSONException;

/**
 * SQLite part of accepting a Store-verified candidate. The caller owns archive admission,
 * terminal Store verification, privacy and finalization. No parser, startup or send path calls
 * this operation until those boundaries are wired together.
 */
final class SecureEditAcceptance {
    private static final String REFERENCE = "secure_message_payload_reference";
    private static final String PUBLICATION = "secure_message_payload_publication";
    private static final String RECEIPT = "secure_message_edit_receipt";
    private static final String OWNER = "account_uuid=? AND message_uuid=?";

    static final String MANAGED_OWNER = "EXISTS (SELECT 1 FROM secure_message_payload_reference r"
            + " WHERE r.account_uuid=(SELECT accountUuid FROM conversations WHERE uuid=messages.conversationUuid)"
            + " AND r.message_uuid=messages.uuid AND r.edit_basis IS NOT NULL)";

    // One action owns one column. A full stale Message cannot express which change was intended.
    static boolean updateRead(SQLiteDatabase db, String account, String room, String uuid, boolean read) {
        ContentValues values = new ContentValues();
        values.put(Message.READ, read ? 1 : 0);
        return updateIndependent(db, account, room, uuid, values, "");
    }

    static boolean updateSentStatus(SQLiteDatabase db, String account, String room, String uuid,
                                    int expectedStatus, int newStatus) {
        if (expectedStatus <= Message.STATUS_RECEIVED || newStatus <= Message.STATUS_RECEIVED) return false;
        ContentValues values = new ContentValues();
        values.put(Message.STATUS, newStatus);
        return updateIndependent(db, account, room, uuid, values, " AND status=" + expectedStatus);
    }

    static boolean updateReactions(SQLiteDatabase db, String account, String room, String uuid,
                                   Collection<Reaction> reactions) {
        ContentValues values = new ContentValues();
        values.put(Message.REACTIONS, Reaction.toString(reactions));
        return updateIndependent(db, account, room, uuid, values, "");
    }

    private static boolean updateIndependent(SQLiteDatabase db, String account, String room, String uuid,
                                             ContentValues values, String condition) {
        return db.update(Message.TABLENAME, values, "uuid=? AND conversationUuid=? AND retracted=0 AND moderated=0"
                + " AND EXISTS (SELECT 1 FROM conversations c WHERE c.uuid=messages.conversationUuid"
                + " AND c.accountUuid=?) AND " + MANAGED_OWNER + condition, new String[] {uuid, room, account}) == 1;
    }

    private SecureEditAcceptance() {}

    static boolean prepare(SQLiteDatabase db, SecureMessagePayloadPublicationRecord record, FirstArchivedEdit edit) {
        if (!record.getHasEditIntent() || record.getPreviousContentId() == null
                || record.getPhase() != SecureMessagePayloadPublicationPhase.PREPARED
                || !SecureMessagePayloadContext.NAMESPACE.equals(record.getNamespace())) return false;
        String[] owner = {record.getAccountUuid(), record.getMessageUuid()};
        if (db.inTransaction()) throw new IllegalStateException("Edit preparation owns its transaction");
        db.beginTransaction();
        try (Cursor current = db.rawQuery("SELECT 1 FROM " + REFERENCE
                + " WHERE " + OWNER + " AND content_id=? AND edit_basis='original'",
                new String[] {owner[0], owner[1], record.getPreviousContentId()})) {
            if (!current.moveToFirst() || !eligibleOwner(db, owner, record.getPublicationId(), edit)
                    || !LocalRevisionPublication.newCandidateAvailable(db, owner[0], record.getContentId())) return false;
            ContentValues row = new ContentValues();
            row.put("publication_id", record.getPublicationId());
            row.put("account_uuid", owner[0]);
            row.put("message_uuid", owner[1]);
            row.put("previous_content_id", record.getPreviousContentId());
            row.put("content_id", record.getContentId());
            row.put("namespace", record.getNamespace());
            row.put("phase", record.getPhase().name());
            row.put("created_at", record.getCreatedAt());
            row.put("updated_at", record.getUpdatedAt());
            row.put("edit_intent", edit.encode());
            db.insertOrThrow(PUBLICATION, null, row);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    static boolean accept(SQLiteDatabase db, String publicationId, SecureMessagePayloadReference verified) {
        return accept(db, publicationId, verified, () -> true);
    }

    static boolean accept(SQLiteDatabase db, String publicationId, SecureMessagePayloadReference verified,
                          java.util.function.BooleanSupplier admission) {
        if (!admission.getAsBoolean()) return false;
        if (db.inTransaction()) throw new IllegalStateException("Edit acceptance owns its transaction");
        String[] owner = {verified.getAccountUuid(), verified.getMessageUuid()};
        db.beginTransaction();
        try (Cursor pending = db.rawQuery(
                "SELECT previous_content_id,edit_intent,phase FROM " + PUBLICATION
                        + " WHERE publication_id=? AND " + OWNER + " AND content_id=? AND namespace=?",
                new String[] {publicationId, owner[0], owner[1], verified.getContentId(), verified.getNamespace()})) {
            if (!pending.moveToFirst() || pending.isNull(1)) return false;
            String intent = pending.getString(1);
            if (LocalRevisionPublication.localIntent(intent)) {
                if (!LocalRevisionPublication.accept(db, verified, publicationId, pending.getString(0),
                        intent, pending.getString(2))) return false;
                if (!admission.getAsBoolean()) return false;
                db.setTransactionSuccessful();
                return true;
            }
            if (pending.isNull(0)) return false;
            String prev = pending.getString(0);
            if (prev.isBlank() || prev.equals(verified.getContentId())) return false;
            FirstArchivedEdit edit = FirstArchivedEdit.decode(pending.getString(1));
            if (!eligibleOwner(db, owner, publicationId, edit)) return false;
            ContentValues receipt = receipt(verified, prev, edit);
            String phase = pending.getString(2);
            if ("MESSAGE_LINKED".equals(phase) || "FINALIZED".equals(phase)) {
                // No UPDATE on re-entry. Read/status/reaction changes may already be durable.
                if (!exactCommittedState(db, owner, verified.getContentId(), edit, receipt)) return false;
                if (!admission.getAsBoolean()) return false;
                db.setTransactionSuccessful();
                return true;
            }
            if (!"PREPARED".equals(phase) && !"STORE_COMMITTED".equals(phase)) return false;

            ContentValues ref = new ContentValues();
            ref.put("content_id", verified.getContentId());
            ref.put("edit_basis", "edit");
            ref.put("updated_at", System.currentTimeMillis());
            if (db.update(REFERENCE, ref, OWNER + " AND content_id=? AND edit_basis='original'",
                    new String[] {owner[0], owner[1], prev}) != 1) return false;
            ContentValues metadata = new ContentValues();
            metadata.put(Message.EDITED, edit.editedColumn());
            if (db.update(Message.TABLENAME, metadata,
                    "uuid=? AND conversationUuid=? AND (edited IS NULL OR edited='[]')",
                    new String[] {owner[1], edit.conversation()}) != 1) return false;
            // A uniqueness collision or driver error rolls back the reference and message update.
            db.insertOrThrow(RECEIPT, null, receipt);
            ContentValues linked = new ContentValues();
            linked.put("phase", "MESSAGE_LINKED");
            linked.put("updated_at", System.currentTimeMillis());
            if (db.update(PUBLICATION, linked, "publication_id=? AND phase=?",
                    new String[] {publicationId, phase}) != 1) return false;
            if (!admission.getAsBoolean()) return false;
            db.setTransactionSuccessful();
            return true;
        } catch (JSONException | IllegalArgumentException invalid) {
            return false;
        } finally {
            db.endTransaction();
        }
    }

    private static boolean eligibleOwner(SQLiteDatabase db, String[] owner, String publicationId,
                                         FirstArchivedEdit edit) {
        String sql = "SELECT 1 FROM messages m JOIN conversations c ON c.uuid=m.conversationUuid"
                + " JOIN secure_message_payload_mode mode ON mode.message_uuid=m.uuid AND mode.account_uuid=c.accountUuid"
                + " WHERE c.accountUuid=? AND m.uuid=? AND c.uuid=? AND c.mode=" + Conversation.MODE_MULTI
                + " AND mode.mode='protected' AND m.remoteMsgId=? AND m.counterpart=? AND m.trueCounterpart=?"
                + " AND m.status=" + Message.STATUS_RECEIVED + " AND m.type=" + Message.TYPE_TEXT
                + " AND m.encryption=" + Message.ENCRYPTION_NONE + " AND m.axolotl_fingerprint IS NULL"
                + " AND m.body='' AND COALESCE(m.payloads,'')='' AND COALESCE(m.oob,0)=0"
                + " AND m.retracted=0 AND m.moderated=0 AND COALESCE(m.deleted,0)=0"
                + " AND NOT EXISTS (SELECT 1 FROM messages other WHERE other.conversationUuid=c.uuid"
                + " AND other.remoteMsgId=m.remoteMsgId AND other.uuid<>m.uuid)"
                + " AND NOT EXISTS (SELECT 1 FROM secure_message_payload_retirement r"
                + " WHERE r.account_uuid=c.accountUuid AND r.message_uuid=m.uuid)"
                + " AND NOT EXISTS (SELECT 1 FROM " + PUBLICATION
                + " p WHERE p.account_uuid=c.accountUuid AND p.message_uuid=m.uuid AND p.publication_id<>?)";
        try (Cursor c = db.rawQuery(sql, new String[] {owner[0], owner[1], edit.conversation(),
                edit.target(), edit.counterpart(), edit.author(), publicationId})) {
            return c.moveToFirst();
        }
    }

    private static ContentValues receipt(SecureMessagePayloadReference verified, String prev, FirstArchivedEdit edit) {
        ContentValues row = new ContentValues();
        row.put("account_uuid", verified.getAccountUuid());
        row.put("message_uuid", verified.getMessageUuid());
        row.put("conversation_uuid", edit.conversation());
        row.put("previous_content_id", prev);
        row.put("content_id", verified.getContentId());
        row.put("target_id", edit.target());
        row.put("counterpart", edit.counterpart());
        row.put("author_kind", "jid");
        row.put("author_id", edit.author());
        row.put("wire_id", edit.wireId());
        row.put("archive_id", edit.archiveId());
        return row;
    }

    private static boolean exactCommittedState(SQLiteDatabase db, String[] owner, String contentId,
                                               FirstArchivedEdit edit, ContentValues expected) throws JSONException {
        String sql = "SELECT e.*,m.edited FROM " + RECEIPT + " e JOIN " + REFERENCE
                + " r ON r.account_uuid=e.account_uuid AND r.message_uuid=e.message_uuid AND r.content_id=e.content_id"
                + " JOIN messages m ON m.uuid=e.message_uuid"
                + " WHERE r.account_uuid=? AND r.message_uuid=? AND r.content_id=? AND r.edit_basis='edit'";
        try (Cursor c = db.rawQuery(sql, new String[] {owner[0], owner[1], contentId})) {
            if (!c.moveToFirst() || !edit.matchesEditedColumn(c.getString(c.getColumnIndexOrThrow("edited")))) {
                return false;
            }
            for (String column : expected.keySet()) {
                if (!expected.getAsString(column).equals(c.getString(c.getColumnIndexOrThrow(column)))) return false;
            }
            return true;
        }
    }
}
