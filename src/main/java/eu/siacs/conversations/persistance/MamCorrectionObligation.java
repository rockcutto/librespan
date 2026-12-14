package eu.siacs.conversations.persistance;

import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MucCorrectionAuthor;

/** Archive-scoped evidence for an incoming correction that could not yet be applied. */
public record MamCorrectionObligation(
        String namespace, String uid, Jid sender, String target, long archiveTime, String roomStanzaId,
        String occupantId, Jid realSender, String targetUuid, String storedEditSid, String payloadUuid) {

    public boolean waitsForOriginal() {
        return targetUuid == null;
    }

    public MucCorrectionAuthor author() {
        return new MucCorrectionAuthor(occupantId, realSender);
    }

    /** A matching settled row is successful evidence, separately from a write rejection. */
    public record Registration(MamCorrectionObligation obligation, boolean alreadySettled) {}
}
