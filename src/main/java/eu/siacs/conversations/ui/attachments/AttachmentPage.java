package eu.siacs.conversations.ui.attachments;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;

public final class AttachmentPage {

    public final List<AttachmentEntry> entries;
    @Nullable public final Cursor nextCursor;
    public final boolean hasMore;
    public final boolean unavailable;

    static AttachmentPage unavailable(@Nullable final Cursor cursor) {
        return new AttachmentPage(Collections.emptyList(), cursor, true, true);
    }

    public AttachmentPage(
            final List<AttachmentEntry> entries,
            @Nullable final Cursor nextCursor,
            final boolean hasMore) {
        this(entries, nextCursor, hasMore, false);
    }

    private AttachmentPage(final List<AttachmentEntry> entries, @Nullable final Cursor nextCursor,
            final boolean hasMore, final boolean unavailable) {
        this.unavailable = unavailable;
        this.entries = Collections.unmodifiableList(entries);
        this.nextCursor = nextCursor;
        this.hasMore = hasMore;
    }

    public static final class Cursor {
        public final long timeSent;
        public final String messageUuid;

        public Cursor(final long timeSent, final String messageUuid) {
            this.timeSent = timeSent;
            this.messageUuid = messageUuid;
        }
    }
}
