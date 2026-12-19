// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0

package eu.siacs.conversations.entities;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import eu.siacs.conversations.xmpp.Jid;

/**
 * Local, per-conference ignore key for a MUC occupant.
 *
 * <p>Identity is ordered by stability: the real (bare) JID when the room is non-anonymous, then the
 * XEP-0421 occupant id, and only as a last resort the room/nick full JID. A nick is never the sole
 * key when a stronger identity is present, so a rename cannot defeat the ignore in a non-anonymous
 * room.
 */
public final class MucOccupantIgnore {

    public final Jid realJid;       // bare, may be null
    public final Jid fullJid;       // room/nick, may be null
    public final String occupantId; // may be null

    public MucOccupantIgnore(final Jid realJid, final Jid fullJid, final String occupantId) {
        this.realJid = realJid == null ? null : realJid.asBareJid();
        this.fullJid = fullJid;
        this.occupantId = occupantId;
    }

    public static MucOccupantIgnore fromUser(final MucOptions.User user) {
        if (user == null) {
            return null;
        }
        return new MucOccupantIgnore(user.getRealJid(), user.getFullJid(), user.getOccupantId());
    }

    public boolean matches(final MucOptions.User user) {
        if (user == null) {
            return false;
        }
        if (realJid != null && realJid.equals(user.getRealJid())) {
            return true;
        }
        if (occupantId != null && occupantId.equals(user.getOccupantId())) {
            return true;
        }
        return fullJid != null && fullJid.equals(user.getFullJid());
    }

    /** Reconstructs a displayable occupant from this key, for participants who left the room. */
    public MucOptions.User toUser(final MucOptions options) {
        if (fullJid == null) {
            return null;
        }
        final MucOptions.User user = new MucOptions.User(options, fullJid);
        if (realJid != null) {
            user.setRealJid(realJid);
        }
        if (occupantId != null) {
            user.setOccupantId(occupantId);
        }
        return user;
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof MucOccupantIgnore other)) return false;
        return Objects.equals(realJid, other.realJid)
                && Objects.equals(fullJid, other.fullJid)
                && Objects.equals(occupantId, other.occupantId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(realJid, fullJid, occupantId);
    }

    static String toJson(final List<MucOccupantIgnore> occupants) {
        if (occupants == null || occupants.isEmpty()) {
            return "";
        }
        final JSONArray array = new JSONArray();
        for (final MucOccupantIgnore occupant : occupants) {
            final JSONObject object = new JSONObject();
            try {
                object.put("r", occupant.realJid == null ? JSONObject.NULL : occupant.realJid.toString());
                object.put("f", occupant.fullJid == null ? JSONObject.NULL : occupant.fullJid.toString());
                object.put("o", occupant.occupantId == null ? JSONObject.NULL : occupant.occupantId);
                array.put(object);
            } catch (final org.json.JSONException ignored) {
                // A single malformed entry must not poison the whole list.
            }
        }
        return array.toString();
    }

    static List<MucOccupantIgnore> fromJson(final String json) {
        if (json == null || json.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            final JSONArray array = new JSONArray(json);
            final List<MucOccupantIgnore> occupants = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                final MucOccupantIgnore occupant = parse(array.optJSONObject(i));
                if (occupant != null) {
                    occupants.add(occupant);
                }
            }
            return occupants;
        } catch (final org.json.JSONException ignored) {
            return Collections.emptyList();
        }
    }

    private static MucOccupantIgnore parse(final JSONObject object) {
        if (object == null) {
            return null;
        }
        final Jid realJid = parseJid(object.isNull("r") ? null : object.optString("r", null));
        final Jid fullJid = parseJid(object.isNull("f") ? null : object.optString("f", null));
        final String occupantId = object.isNull("o") ? null : object.optString("o", null);
        if (realJid == null && fullJid == null && occupantId == null) {
            return null;
        }
        return new MucOccupantIgnore(realJid, fullJid, occupantId);
    }

    private static Jid parseJid(final String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Jid.of(value);
        } catch (final IllegalArgumentException ignored) {
            return null;
        }
    }
}
