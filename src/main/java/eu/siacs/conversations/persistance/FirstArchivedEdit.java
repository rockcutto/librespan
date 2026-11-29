package eu.siacs.conversations.persistance;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Versioned, body-free intent for the first unformatted incoming edit to a proven original. */
public record FirstArchivedEdit(String conversation, String target, String counterpart, String author,
                         String wireId, String archiveId) {
    private static final String KIND = "first-plain-muc";

    public FirstArchivedEdit {
        for (String id : new String[] {conversation, target, counterpart, author, wireId, archiveId}) {
            if (id == null || id.isBlank() || id.length() > 1024 || id.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Invalid edit identity");
            }
        }
    }

    String encode() {
        return new JSONArray().put(1).put(KIND).put(conversation).put(target).put(counterpart)
                .put(author).put(wireId).put(archiveId).toString();
    }

    static FirstArchivedEdit decode(String encoded) throws JSONException {
        if (encoded == null || encoded.length() > 65536) throw invalid();
        JSONArray fields = new JSONArray(encoded);
        if (fields.length() != 8 || !Integer.valueOf(1).equals(fields.get(0))
                || !KIND.equals(fields.get(1))) throw invalid();
        for (int i = 2; i < fields.length(); i++) {
            if (!(fields.get(i) instanceof String)) throw invalid();
        }
        FirstArchivedEdit edit = new FirstArchivedEdit(fields.getString(2), fields.getString(3),
                fields.getString(4), fields.getString(5), fields.getString(6), fields.getString(7));
        if (!encoded.equals(edit.encode())) throw invalid();
        return edit;
    }

    String editedColumn() throws JSONException {
        return new JSONArray().put(new JSONObject()
                .put("edited_id", wireId).put("server_msg_id", archiveId)).toString();
    }

    boolean matchesEditedColumn(String json) throws JSONException {
        if (json == null) return false;
        JSONArray edits = new JSONArray(json);
        if (edits.length() != 1) return false;
        JSONObject entry = edits.getJSONObject(0);
        return entry.length() == 2 && wireId.equals(entry.opt("edited_id"))
                && archiveId.equals(entry.opt("server_msg_id"));
    }

    private static JSONException invalid() {
        return new JSONException("Unsupported edit intent");
    }

    @Override public String toString() {
        return KIND;
    }
}
