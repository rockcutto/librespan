package eu.siacs.conversations.storage.secure

import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.xml.Namespace
import im.conversations.android.xmpp.model.correction.Replace
import im.conversations.android.xmpp.model.occupant.OccupantId
import im.conversations.android.xmpp.model.stanza.Message
import im.conversations.android.xmpp.model.unique.OriginId
import im.conversations.android.xmpp.model.unique.StanzaId

/** Metadata is usable only for matching a locally committed edit; the caller owns stream admission. */
internal class LocalRevisionEcho private constructor(
    val wire: String, val target: String, val archive: String, val body: String,
) {
    companion object {
        /** Limit recognition to the shape of generateChat plus identity and passive room metadata. */
        fun plainCorrection(packet: Message): Boolean = packet.children.all { child ->
            when (child) {
                is im.conversations.android.xmpp.model.jabber.Body, is OccupantId, is Replace,
                is OriginId, is StanzaId -> child.children.isEmpty()
                else -> (child.name == "markable" && child.namespace == "urn:xmpp:chat-markers:0") ||
                    (child.name == "delay" && child.namespace == "urn:xmpp:delay") ||
                    (child.name == "x" && child.namespace == "http://jabber.org/protocol/muc#user")
            }
        }

        fun from(account: Account, room: Conversation, packet: Message, mamArchiveId: String? = null): LocalRevisionEcho? {
            if (room.account !== account || room.accountUuid != account.uuid ||
                room.mode != Conversation.MODE_MULTI || packet.type != Message.Type.GROUPCHAT || !plainCorrection(packet)) return null
            val from = packet.from ?: return null
            val bare = room.jid.asBareJid()
            val muc = room.mucOptions
            if (from.isBareJid || from.asBareJid() != bare || !muc.online() ||
                !muc.hasFeature(Namespace.STANZA_IDS) || (mamArchiveId == null && !muc.isSelf(from))) return null
            val occupant = packet.getOnlyExtension(OccupantId::class.java)?.id ?: return null
            if (!muc.isSelf(muc.acceptedOccupantId(occupant))) return null
            val origins = packet.getExtensions(OriginId::class.java)
            if (origins.size > 1) return null
            val wire = if (origins.isEmpty()) packet.id else origins.single().id
            val target = packet.getOnlyExtension(Replace::class.java)?.id
            val roomIds = packet.getExtensions(StanzaId::class.java).filter { it.by == bare }
            if (roomIds.size > 1) return null
            val roomId = roomIds.singleOrNull()?.id
            if (roomIds.isNotEmpty() && (roomId.isNullOrBlank() || (mamArchiveId != null && roomId != mamArchiveId)))
                return null
            val archive = mamArchiveId ?: roomId
            val body = packet.body ?: return null
            if (wire.isNullOrBlank() || target.isNullOrBlank() || archive.isNullOrBlank() ||
                wire.length > 1024 || target.length > 1024 || archive.length > 1024 || body.count != 1 ||
                body.content.isNullOrEmpty()) return null
            return LocalRevisionEcho(wire, target, archive, body.content)
        }
    }
}
