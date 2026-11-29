package eu.siacs.conversations.entities;

import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;

/** Short-lived composer input. Only Base goes to the publication worker. */
public final class OwnEditOpening {
    private final String text;
    private final Base base;

    OwnEditOpening(String text, SecureMessagePayloadReference previous, String conversation, String room, String author, long generation) {
        this.text = text;
        this.base = new Base(previous, conversation, room, author, generation);
    }

    /** Same localpart and domain components as the persisted account row, without a resource. */
    public static String authorKey(Account account) {
        final var jid = account.getJid();
        return jid.getLocal() + "@" + jid.getDomain();
    }

    public String text() { return text; }
    public Base base() { return base; }

    /** Issued together with the displayed text by Message under its in-memory monitor. */
    public static final class Base {
        private final SecureMessagePayloadReference previous;
        private final String conversation;
        private final String room;
        private final String author;
        private final long generation;

        private Base(SecureMessagePayloadReference previous, String conversation, String room, String author, long generation) {
            this.previous = previous;
            this.conversation = conversation;
            this.room = room;
            this.author = author;
            this.generation = generation;
        }

        public SecureMessagePayloadReference previous() { return previous; }
        public String conversation() { return conversation; }
        public String room() { return room; }
        public String author() { return author; }
        public long generation() { return generation; }
    }
}
