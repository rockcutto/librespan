package eu.siacs.conversations.xmpp;

import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;

/** Stable sender evidence for comparing a MUC correction with its dependency. */
public record MucCorrectionAuthor(String occupantId, Jid realSender) {
    public MucCorrectionAuthor {
        if (realSender != null) realSender = realSender.asBareJid();
    }

    public static MucCorrectionAuthor of(Conversation room, Message message) {
        return new MucCorrectionAuthor(room.getMucOptions().acceptedOccupantId(message.getOccupantId()),
                message.getTrueCounterpart());
    }

    public boolean isVerified() {
        return occupantId != null || realSender != null;
    }

    public boolean matches(MucCorrectionAuthor other) {
        final boolean occupants = occupantId != null && other.occupantId != null;
        final boolean senders = realSender != null && other.realSender != null;
        return (occupants || senders)
                && (!occupants || occupantId.equals(other.occupantId))
                && (!senders || realSender.equals(other.realSender));
    }
}
