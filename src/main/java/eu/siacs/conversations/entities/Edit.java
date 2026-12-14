package eu.siacs.conversations.entities;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class Edit {

    private final String editedId;
    private final String serverMsgId;
    private final long archiveTime;
    private final String deliveryProof;

    Edit(String editedId, String serverMsgId) {
        this(editedId, serverMsgId, 0);
    }

    Edit(String editedId, String serverMsgId, long archiveTime) {
        this(editedId, serverMsgId, archiveTime, null);
    }

    Edit(String editedId, String serverMsgId, long archiveTime, String deliveryProof) {
        this.deliveryProof = deliveryProof;
        this.editedId = editedId;
        this.serverMsgId = serverMsgId;
        this.archiveTime = archiveTime;
    }

    long getArchiveTime() {
        return archiveTime;
    }

    String getDeliveryProof() {
        return deliveryProof;
    }

    static String toJson(List<Edit> edits) throws JSONException {
        JSONArray jsonArray = new JSONArray();
        for (Edit edit : edits) {
            jsonArray.put(edit.toJson());
        }
        return jsonArray.toString();
    }

    static boolean wasPreviouslyEditedRemoteMsgId(List<Edit> edits, String remoteMsgId) {
        for (Edit edit : edits) {
            if (edit.editedId != null && edit.editedId.equals(remoteMsgId)) {
                return true;
            }
        }
        return false;
    }

    boolean hasDeliveryProof(String proof) {
        return proof != null && proof.equals(deliveryProof);
    }

    boolean hasArchiveId(String archiveId) {
        return archiveId != null && archiveId.equals(serverMsgId);
    }

    boolean conflictsWithArchive(String archiveId, long time, String roomProof) {
        return (serverMsgId != null && !serverMsgId.equals(archiveId))
                || (archiveTime > 0 && archiveTime != time)
                || (roomProof != null && deliveryProof != null && deliveryProof.startsWith("room/")
                        && !deliveryProof.equals(roomProof));
    }

    Edit withArchiveEvidence(String archiveId, long time, String roomProof) {
        return new Edit(editedId, archiveId, time, deliveryProof == null ? roomProof : deliveryProof);
    }

    boolean hasSameArchiveEvidence(Edit other) {
        return archiveTime == other.archiveTime && Objects.equals(serverMsgId, other.serverMsgId)
                && Objects.equals(deliveryProof, other.deliveryProof);
    }

    static boolean wasPreviouslyEditedServerMsgId(List<Edit> edits, String serverMsgId) {
        for (Edit edit : edits) {
            if (edit.serverMsgId != null && edit.serverMsgId.equals(serverMsgId)) {
                return true;
            }
        }
        return false;
    }

    private static Edit fromJson(JSONObject jsonObject) throws JSONException {
        String edited = jsonObject.has("edited_id") ? jsonObject.getString("edited_id") : null;
        String serverMsgId = jsonObject.has("server_msg_id") ? jsonObject.getString("server_msg_id") : null;
        return new Edit(edited, serverMsgId, jsonObject.optLong("archive_time", 0),
                jsonObject.optString("delivery_proof", null));
    }

    static List<Edit> fromJson(String input) {
        final ArrayList<Edit> list = new ArrayList<>();
        if (input == null) {
            return list;
        }
        try {
            readJson(input, list);
            return list;
        } catch (JSONException e) {
            return list;
        }
    }

    static boolean hasCompleteHistory(String input) {
        if (input == null) return true;
        try {
            readJson(input, new ArrayList<>());
            return true;
        } catch (JSONException invalid) {
            return false;
        }
    }

    private static void readJson(String input, List<Edit> entries) throws JSONException {
        final JSONArray jsonArray = new JSONArray(input);
        for (int i = 0; i < jsonArray.length(); ++i) {
            entries.add(fromJson(jsonArray.getJSONObject(i)));
        }
    }

    private JSONObject toJson() throws JSONException {
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("edited_id", editedId);
        jsonObject.put("server_msg_id", serverMsgId);
        if (archiveTime > 0) jsonObject.put("archive_time", archiveTime);
        if (deliveryProof != null) jsonObject.put("delivery_proof", deliveryProof);
        return jsonObject;
    }

    String getEditedId() {
        return editedId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Edit edit = (Edit) o;

        if (editedId != null ? !editedId.equals(edit.editedId) : edit.editedId != null)
            return false;
        return java.util.Objects.equals(serverMsgId, edit.serverMsgId)
                && java.util.Objects.equals(deliveryProof, edit.deliveryProof);
    }

    @Override
    public int hashCode() {
        int result = editedId != null ? editedId.hashCode() : 0;
        result = 31 * result + (serverMsgId != null ? serverMsgId.hashCode() : 0);
        return 31 * result + java.util.Objects.hashCode(deliveryProof);
    }
}
