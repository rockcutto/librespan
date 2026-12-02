package eu.siacs.conversations.ui.attachments;

import android.content.Context;

import androidx.annotation.Nullable;

import com.google.common.base.Strings;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.persistance.AttachmentMessageRecord;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.persistance.FileBackend;
import eu.siacs.conversations.storage.secure.SecureContentObject;
import eu.siacs.conversations.storage.secure.SecureContentStore;
import eu.siacs.conversations.storage.secure.SecureMessageMediaCoordinator;
import eu.siacs.conversations.utils.MimeUtils;
import eu.siacs.conversations.utils.AudioAttachmentPresentation;
import eu.siacs.conversations.storage.secure.SecureAudioPresentation;
import eu.siacs.conversations.xmpp.Jid;

/**
 * Read-only attachment browser repository.
 *
 * Message DB owns ordering and conversation/account scoping. Secure Content owns committed secure
 * media metadata and content availability. Legacy FileBackend is consulted only when no secure
 * media relation exists for the message.
 */
public final class AttachmentBrowserRepository {

    private static final int RAW_BATCH = 80;
    private static final int MAX_RAW_BATCHES_PER_PAGE = 8;

    private final Context context;
    private final DatabaseBackend databaseBackend;
    private final FileBackend fileBackend;
    private final Supplier<SecureContentStore> storeProvider;

    public AttachmentBrowserRepository(
            final Context context,
            final DatabaseBackend databaseBackend,
            final FileBackend fileBackend,
            final Supplier<SecureContentStore> storeProvider) {
        this.context = context.getApplicationContext();
        this.databaseBackend = databaseBackend;
        this.fileBackend = fileBackend;
        this.storeProvider = storeProvider;
    }

    public AttachmentPage loadPage(
            final String accountUuid,
            final Jid jid,
            final AttachmentEntry.Category category,
            @Nullable final AttachmentPage.Cursor cursor,
            final int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("attachment page limit must be positive");
        }

        final SecureContentStore store = storeProvider.get();
        final SecureIndex secureIndex = buildSecureIndex(accountUuid, store);
        final ArrayList<AttachmentEntry> entries = new ArrayList<>(limit);

        AttachmentPage.Cursor scanCursor = cursor;
        boolean hasMore = false;
        int batches = 0;

        while (entries.size() < limit && batches++ < MAX_RAW_BATCHES_PER_PAGE) {
            final List<AttachmentMessageRecord> records =
                    databaseBackend.getAttachmentMessageRecords(
                            accountUuid,
                            jid,
                            scanCursor == null ? Long.MAX_VALUE : scanCursor.timeSent,
                            scanCursor == null ? null : scanCursor.messageUuid,
                            RAW_BATCH);
            if (records.isEmpty()) {
                hasMore = false;
                break;
            }

            int consumed = 0;
            for (final AttachmentMessageRecord record : records) {
                consumed++;
                scanCursor = new AttachmentPage.Cursor(record.timeSent, record.messageUuid);
                final AttachmentEntry entry = resolve(accountUuid, record, secureIndex, store);
                if (entry != null && entry.category == category) {
                    entries.add(entry);
                    if (entries.size() >= limit) {
                        break;
                    }
                }
            }

            hasMore = consumed < records.size() || records.size() == RAW_BATCH;
            if (!hasMore || entries.size() >= limit) {
                break;
            }
        }

        return new AttachmentPage(entries, scanCursor, hasMore);
    }

    /** Checks all browser categories. Null indicates cancellation or an unavailable lookup. */
    @Nullable
    public Boolean getAttachmentAvailability(
            final String accountUuid, final Jid jid, final BooleanSupplier isCurrent) {
        AttachmentPage.Cursor cursor = null;
        boolean incomplete = false;
        while (isCurrent.getAsBoolean()) {
            final List<AttachmentMessageRecord> records =
                    databaseBackend.getAttachmentMessageRecords(
                            accountUuid,
                            jid,
                            cursor == null ? Long.MAX_VALUE : cursor.timeSent,
                            cursor == null ? null : cursor.messageUuid,
                            RAW_BATCH);
            for (final AttachmentMessageRecord record : records) {
                if (!isCurrent.getAsBoolean()) {
                    return null;
                }
                final Boolean available = isAvailable(accountUuid, record);
                if (Boolean.TRUE.equals(available)) {
                    return true;
                }
                incomplete |= available == null;
            }
            if (records.size() < RAW_BATCH) {
                return incomplete ? null : false;
            }
            final AttachmentMessageRecord last = records.get(records.size() - 1);
            cursor = new AttachmentPage.Cursor(last.timeSent, last.messageUuid);
        }
        return null;
    }

    @Nullable
    private Boolean isAvailable(final String accountUuid, final AttachmentMessageRecord record) {
        try {
            UUID.fromString(record.messageUuid);
            if (!Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
                return findAvailableLegacyFile(accountUuid, record.relativeFilePath) != null;
            }
            SecureContentObject match = null;
            for (final SecureContentObject candidate :
                    storeProvider.get().findByMessage(accountUuid, record.messageUuid)) {
                if (!isSecureMediaObject(candidate)) {
                    continue;
                }
                if (match != null
                        || !candidate.isReaderVisible()
                        || !accountUuid.equals(candidate.getAccountUuid())
                        || !record.messageUuid.equals(candidate.getMessageUuid())) {
                    return false;
                }
                match = candidate;
            }
            return match != null;
        } catch (final Exception unreadable) {
            // A failed lookup cannot confirm the presence or absence of this attachment.
            return null;
        }
    }

    private static boolean isSecureMediaObject(final SecureContentObject object) {
        return SecureMessageMediaCoordinator.NAMESPACE.equals(object.getNamespace())
                && object.getMessageUuid() != null;
    }

    private SecureIndex buildSecureIndex(final String accountUuid, final SecureContentStore store) {
        final Map<String, SecureContentObject> byMessage = new HashMap<>();
        final Set<String> blocked = new HashSet<>();
        if (!Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
            return new SecureIndex(byMessage, blocked);
        }
        try {
            for (final SecureContentObject object : store.findByAccount(accountUuid)) {
                if (!isSecureMediaObject(object)) {
                    continue;
                }
                final String messageUuid = object.getMessageUuid();
                if (!object.isReaderVisible()
                        || blocked.contains(messageUuid)
                        || byMessage.containsKey(messageUuid)) {
                    byMessage.remove(messageUuid);
                    blocked.add(messageUuid);
                    continue;
                }
                byMessage.put(messageUuid, object);
            }
        } catch (final RuntimeException error) {
            // Store enumeration failure must never authorize legacy fallback for messages that may
            // already have secure media. Fail the page closed instead.
            blocked.add("*");
            byMessage.clear();
        }
        return new SecureIndex(byMessage, blocked);
    }

    @Nullable
    private AttachmentEntry resolve(
            final String accountUuid,
            final AttachmentMessageRecord record,
            final SecureIndex secureIndex,
            final SecureContentStore store) {
        if (secureIndex.blocked.contains("*") || secureIndex.blocked.contains(record.messageUuid)) {
            return null;
        }

        final FileParams params = parseFileParams(record.body);
        final SecureContentObject secure = secureIndex.byMessage.get(record.messageUuid);
        if (secure != null) {
            final String storedMime = secure.getMetadata().getMimeType();
            final String storedName = secure.getMetadata().getFileName();
            final String name = MimeUtils.resolvePresentationFileName(storedName, record.body);
            final String resolvedMime = MimeUtils.resolvePresentationMime(storedMime, name);
            final AudioAttachmentPresentation.Metadata audio =
                    "application/ogg".equals(resolvedMime)
                            ? SecureAudioPresentation.load(context, store, accountUuid,
                                    record.messageUuid, resolvedMime)
                            : SecureAudioPresentation.peek(context, accountUuid, record.messageUuid);
            final String mime = "application/ogg".equals(resolvedMime) && audio != null
                    && audio.tracks == AudioAttachmentPresentation.Tracks.AUDIO
                    ? "audio/ogg" : resolvedMime;
            final Long secureSize = secure.getMetadata().getSizeBytes();
            final AttachmentEntry.Category category =
                    audio != null && audio.tracks == AudioAttachmentPresentation.Tracks.VIDEO
                            ? AttachmentEntry.Category.FILE : AttachmentEntry.classify(
                            mime,
                            record.type,
                            params.width,
                            params.height,
                            params.durationMillis);
            return new AttachmentEntry(
                    accountUuid,
                    record.conversationUuid,
                    record.messageUuid,
                    category,
                    AttachmentEntry.Source.SECURE,
                    mime,
                    name,
                    null,
                    secureSize == null ? params.sizeBytes : secureSize,
                    params.durationMillis,
                    params.width,
                    params.height,
                    record.timeSent);
        }

        // Fresh-install SCS-only: an absent/unpublished object is not a legacy file.
        if (Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
            return null;
        }
        final File file = findAvailableLegacyFile(accountUuid, record.relativeFilePath);
        if (file == null) {
            return null;
        }
        final String visibleName =
                FileBackend.userVisiblePlaintextFileName(record.messageUuid, file.getName());
        final String physicalMime =
                MimeUtils.guessMimeTypeFromExtension(
                        MimeUtils.extractRelevantExtension(record.relativeFilePath));
        final String mime = AttachmentEntry.resolvePresentationMime(physicalMime, visibleName);
        final AttachmentEntry.Category category =
                AttachmentEntry.classify(
                        mime,
                        record.type,
                        params.width,
                        params.height,
                        params.durationMillis);
        return new AttachmentEntry(
                accountUuid,
                record.conversationUuid,
                record.messageUuid,
                category,
                AttachmentEntry.Source.LEGACY,
                mime,
                visibleName,
                record.relativeFilePath,
                file.length() > 0 ? file.length() : params.sizeBytes,
                params.durationMillis,
                params.width,
                params.height,
                record.timeSent);
    }

    @Nullable
    private File findAvailableLegacyFile(final String accountUuid, @Nullable final String path) {
        if (Strings.isNullOrEmpty(path)) {
            return null;
        }
        final File file = fileBackend.getFileForPath(path);
        if (fileBackend.isInsidePlaintextMediaNamespace(file)
                && !fileBackend.isAccountScopedPlaintextMediaFile(accountUuid, file)) {
            return null;
        }
        return file.isFile() ? file : null;
    }

    private static FileParams parseFileParams(@Nullable final String body) {
        final FileParams params = new FileParams();
        final String[] parts = body == null ? new String[0] : body.split("\\|");
        try {
            switch (parts.length) {
                case 5:
                    params.durationMillis = parseInt(parts[4]);
                    // fall through
                case 4:
                    params.width = parseInt(parts[2]);
                    params.height = parseInt(parts[3]);
                    // fall through
                case 2:
                    params.sizeBytes = parseLong(parts[1]);
                    break;
                case 3:
                    params.sizeBytes = parseLong(parts[0]);
                    params.width = parseInt(parts[1]);
                    params.height = parseInt(parts[2]);
                    break;
                case 1:
                    params.sizeBytes = parseLong(parts[0]);
                    break;
                default:
                    break;
            }
        } catch (final RuntimeException ignored) {
            return new FileParams();
        }
        return params;
    }

    private static int parseInt(final String value) {
        try {
            return Integer.parseInt(value);
        } catch (final Exception ignored) {
            return 0;
        }
    }

    private static long parseLong(final String value) {
        try {
            return Long.parseLong(value);
        } catch (final Exception ignored) {
            return 0L;
        }
    }

    private static final class FileParams {
        private long sizeBytes;
        private int width;
        private int height;
        private int durationMillis;
    }

    private static final class SecureIndex {
        private final Map<String, SecureContentObject> byMessage;
        private final Set<String> blocked;

        private SecureIndex(
                final Map<String, SecureContentObject> byMessage,
                final Set<String> blocked) {
            this.byMessage = byMessage;
            this.blocked = blocked;
        }
    }
}
