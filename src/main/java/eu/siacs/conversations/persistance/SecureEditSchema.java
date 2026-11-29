package eu.siacs.conversations.persistance;

import java.util.List;

/** Used by both fresh installs and upgrades after the v64 tables have been created. */
final class SecureEditSchema {
    private SecureEditSchema() {}

    static List<String> migrationStatements() {
        return List.of(
                "ALTER TABLE secure_message_payload_publication ADD COLUMN edit_intent TEXT",
                // No CHECK on the existing reference table: upgrading must not validate every
                // historical row. Acceptance explicitly requires a recognized non-null basis.
                "ALTER TABLE secure_message_payload_reference ADD COLUMN edit_basis TEXT",
                "CREATE TABLE secure_message_edit_receipt ("
                        + "account_uuid TEXT NOT NULL, conversation_uuid TEXT NOT NULL,"
                        + "message_uuid TEXT NOT NULL, previous_content_id TEXT NOT NULL,"
                        + "content_id TEXT NOT NULL CHECK(content_id <> previous_content_id),"
                        + "target_id TEXT NOT NULL, counterpart TEXT NOT NULL,"
                        + "author_kind TEXT NOT NULL, author_id TEXT NOT NULL,"
                        + "wire_id TEXT, archive_id TEXT, CHECK(wire_id IS NOT NULL OR archive_id IS NOT NULL),"
                        + "PRIMARY KEY(account_uuid,content_id),"
                        + "UNIQUE(account_uuid,conversation_uuid,archive_id),"
                        + "FOREIGN KEY(account_uuid,message_uuid) REFERENCES"
                        + " secure_message_payload_reference(account_uuid,message_uuid) ON DELETE CASCADE,"
                        + "FOREIGN KEY(conversation_uuid) REFERENCES conversations(uuid) ON DELETE CASCADE)",
                "CREATE INDEX secure_message_edit_owner"
                        + " ON secure_message_edit_receipt(account_uuid,message_uuid)");
    }
}
