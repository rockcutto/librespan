package eu.siacs.conversations.xmpp;

import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xml.Tag;

/** Classifies inbound stanza and stream-management start tags before session checks. */
public enum InboundStanzaRoute {
    IQ,
    MESSAGE,
    PRESENCE,
    SM_ENABLED,
    SM_REQUEST,
    SM_ACK,
    OTHER;

    public static InboundStanzaRoute route(final Tag tag) {
        final String name = tag.getName();
        if (!tag.isStart(name)) {
            return OTHER;
        }
        final String namespace = tag.getAttribute("xmlns");
        if (Namespace.JABBER_CLIENT.equals(namespace)) {
            return switch (name) {
                case "iq" -> IQ;
                case "message" -> MESSAGE;
                case "presence" -> PRESENCE;
                default -> OTHER;
            };
        }
        if (Namespace.STREAM_MANAGEMENT.equals(namespace)) {
            return switch (name) {
                case "enabled" -> SM_ENABLED;
                case "r" -> SM_REQUEST;
                case "a" -> SM_ACK;
                default -> OTHER;
            };
        }
        return OTHER;
    }
}
