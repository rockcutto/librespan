package eu.siacs.conversations.services;

import static eu.siacs.conversations.utils.Compatibility.s;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.util.Log;
import androidx.annotation.Nullable;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationCompat.BigPictureStyle;
import androidx.core.app.NotificationCompat.Builder;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.Person;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.graphics.drawable.IconCompat;

import com.google.android.material.color.MaterialColors;
import com.google.common.base.Joiner;
import com.google.common.base.Optional;
import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.primitives.Ints;
import eu.siacs.conversations.AppSettings;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.Conversations;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.persistance.FileBackend;
import eu.siacs.conversations.ui.ConversationsActivity;
import eu.siacs.conversations.ui.EditAccountActivity;
import eu.siacs.conversations.ui.RtpSessionActivity;
import eu.siacs.conversations.utils.AccountUtils;
import eu.siacs.conversations.utils.Compatibility;
import eu.siacs.conversations.utils.GeoHelper;
import eu.siacs.conversations.utils.ThemeHelper;
import eu.siacs.conversations.utils.TorServiceUtils;
import eu.siacs.conversations.utils.UIHelper;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.jingle.AbstractJingleConnection;
import eu.siacs.conversations.xmpp.jingle.Media;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NotificationService {

    public static final Object CATCHUP_LOCK = new Object();

    private static final int LED_COLOR = 0xff0000ff;

    private static final long[] CALL_PATTERN = {0, 500, 300, 600, 3000};

    private static final String MESSAGES_GROUP = "eu.siacs.conversations.messages";
    private static final String MISSED_CALLS_GROUP = "eu.siacs.conversations.missed_calls";
    private static final int NOTIFICATION_ID_MULTIPLIER = 1024 * 1024;
    static final int FOREGROUND_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 4;
    private static final int NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 2;
    private static final int ERROR_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 6;
    private static final int INCOMING_CALL_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 8;
    public static final int ONGOING_CALL_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 10;
    public static final int MISSED_CALL_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 12;
    private static final int DELIVERY_FAILED_NOTIFICATION_ID = NOTIFICATION_ID_MULTIPLIER * 13;
    public static final int ONGOING_VIDEO_TRANSCODING_NOTIFICATION_ID =
            NOTIFICATION_ID_MULTIPLIER * 14;
    private final XmppConnectionService mXmppConnectionService;
    // A detached generation is no longer an authority for presentation. No plaintext is queued.
    private static final java.util.concurrent.atomic.AtomicLong NEXT_PRESENTATION =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.Executor MESSAGE_PRESENTATION_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_MESSAGE_POST =
            new java.util.concurrent.atomic.AtomicLong();
    private static final class PostedMessageOwner {
        final long generation;
        final long revision = NEXT_MESSAGE_POST.incrementAndGet();
        PostedMessageOwner(long generation) { this.generation = generation; }
    }
    private static final java.util.concurrent.ConcurrentHashMap<String, PostedMessageOwner> POSTED_MESSAGE_OWNERS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final class MessagePresentation {
        final long generation = NEXT_PRESENTATION.incrementAndGet();
        final LinkedHashMap<String, ArrayList<Message>> messages = new LinkedHashMap<>();
        final java.util.Map<String, Long> mediaEpochs = new java.util.HashMap<>();
        final HashMap<Conversation, AtomicInteger> backlog = new HashMap<>();
        final java.util.Set<String> presentedMessages = new java.util.HashSet<>();
    }
    private final Object notificationLock = new Object();
    private final Object backlogLock = new Object();
    private final java.util.concurrent.atomic.AtomicReference<MessagePresentation> messagePresentation =
            new java.util.concurrent.atomic.AtomicReference<>(new MessagePresentation());
    private final ThreadLocal<MessagePresentation> scopedPresentation = new ThreadLocal<>();
    private volatile boolean disposed;
    private boolean presentationListenerRegistered;
    private final Object lifecycleLock = new Object();
    private final Runnable retireNotificationPresentation = this::retireNotificationPresentation;

    private MessagePresentation presentation() {
        final MessagePresentation scoped = scopedPresentation.get();
        return scoped == null ? messagePresentation.get() : scoped;
    }

    long notificationGeneration() { return messagePresentation.get().generation; }

    private boolean currentPresentation() {
        return !disposed && presentation() == messagePresentation.get();
    }

    private void inPresentation(final long generation, final Runnable operation) {
        final MessagePresentation state = messagePresentation.get();
        if (disposed || state.generation != generation) return;
        final MessagePresentation previous = scopedPresentation.get();
        scopedPresentation.set(state);
        try { operation.run(); }
        finally {
            if (previous == null) scopedPresentation.remove();
            else scopedPresentation.set(previous);
        }
    }

    private static String notificationKey(final Message message) {
        return message.getConversationUuid() + "/" + message.getUuid();
    }

    // Crypto monitor callback: one atomic swap and metadata-only enqueue. No lock, state query,
    // Binder, file/network access or UI wait. Existing in-flight scopes retain a revoked object.
    private void retireNotificationPresentation() {
        final long retired = messagePresentation.getAndSet(new MessagePresentation()).generation;
        scheduleRetiredNotificationCancellation(retired);
    }

    void executeMessagePublication(final Runnable work) { MESSAGE_PRESENTATION_EXECUTOR.execute(work); }

    void scheduleRetiredNotificationCancellation(final long generation) {
        MESSAGE_PRESENTATION_EXECUTOR.execute(() -> cancelRetiredNotifications(generation));
    }

    void cancelRetiredNotifications(final long generation) {
        // Same serial lane as message posts. Unknown entries belong to the previous process;
        // a newer completed post is registered in this serial lane and is never cancelled here.
        final NotificationManager manager = mXmppConnectionService.getSystemService(NotificationManager.class);
        if (manager == null) return;
        try {
            for (android.service.notification.StatusBarNotification active : manager.getActiveNotifications()) {
                if (active.getId() != NOTIFICATION_ID) continue;
                final String key = active.getTag() == null ? "" : active.getTag();
                final PostedMessageOwner owner = POSTED_MESSAGE_OWNERS.get(key);
                if (owner == null || (owner.generation == generation && POSTED_MESSAGE_OWNERS.remove(key, owner)))
                    cancelMessageInAndroid(active.getTag());
            }
        } catch (RuntimeException e) { Log.d(Config.LOGTAG, "unable to retire message notifications", e); }
        POSTED_MESSAGE_OWNERS.entrySet().removeIf(entry -> entry.getValue().generation == generation);
    }

    void cancelMessageInAndroid(final String tag) {
        final NotificationManager manager = mXmppConnectionService.getSystemService(NotificationManager.class);
        if (manager == null) return;
        try { manager.cancel(tag, NOTIFICATION_ID); }
        catch (RuntimeException e) { Log.d(Config.LOGTAG, "unable to cancel retired notification", e); }
    }

    void dispose() {
        synchronized (lifecycleLock) {
            if (disposed) {
                // Already disposed: never retire twice and never allow a stale re-registration.
                return;
            }
            disposed = true;
            if (presentationListenerRegistered) {
                presentationListenerRegistered = false;
                eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
                        .removePresentationInvalidationListener(retireNotificationPresentation);
            }
        }
        // Retirement must not hold lifecycleLock: the listener also runs under the crypto monitor.
        retireNotificationPresentation();
    }

    long notificationCryptoEpoch() {
        return eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
                .snapshot(mXmppConnectionService.getApplicationContext()).getEpoch();
    }

    boolean notificationAccessAllowed() {
        return !eu.siacs.conversations.security.cryptolock.InactiveDevicePrivacyRuntimeV1
                        .evaluateForService(mXmppConnectionService.getApplicationContext())
                && !eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
                        .requiresAuthentication(mXmppConnectionService.getApplicationContext());
    }

    /** Parser-only publication, after checked persistence, duplicate and crypto validation. */
    public void pushPersistedIncoming(
            final Message message, final boolean freshLive) {
        PushDeliveryDiagnostics.record(mXmppConnectionService,PushDeliveryDiagnostics.Event.NOTIFICATION_CANDIDATE,
                PushDeliveryDiagnostics.Reason.NONE);
        final long generation = notificationGeneration();
        final long epoch = notificationCryptoEpoch();
        if (!notificationAccessAllowed()) {
            PushDeliveryDiagnostics.record(mXmppConnectionService,PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,
                    PushDeliveryDiagnostics.Reason.CRYPTO_LOCKED);
            return;
        }
        inPresentation(generation, () -> {
            // Lock order is CATCHUP -> notifications; crypto calls above never hold either lock.
            synchronized (CATCHUP_LOCK) {
                synchronized (notificationLock) {
                    if (generation != notificationGeneration() || !currentPresentation() || message.isRead()
                            || message.isModerated() || message.isRetracted()) return;
                    if (freshLive) {
                        // Parser already checked durable identity and historical-delivery markers.
                        // Do not register this event with SM/MAM's completion counters.
                        pushNow(message);
                    } else {
                        push(message);
                    }
                    final ArrayList<Message> stack = presentation().messages.get(message.getConversationUuid());
                    final XmppConnection connection = message.getConversation().getAccount().getXmppConnection();
                    if ((freshLive || connection == null || !connection.isWaitingForSmCatchup())
                            && stack != null && stack.stream().anyMatch(
                            row -> notificationKey(row).equals(notificationKey(message)))) {
                        presentation().mediaEpochs.put(notificationKey(message), epoch);
                    }
                }
            }
        });
    }

    android.service.notification.StatusBarNotification postedMessage(final String conversationUuid) {
        final NotificationManager manager = mXmppConnectionService.getSystemService(NotificationManager.class);
        if (manager == null) return null;
        try {
            for (android.service.notification.StatusBarNotification active : manager.getActiveNotifications()) {
                if (active.getId() == NOTIFICATION_ID
                        && (conversationUuid.equals(active.getTag())
                                || (Build.VERSION.SDK_INT < Build.VERSION_CODES.N
                                        && active.getTag() == null && presentation().messages.size() == 1))) {
                    return active;
                }
            }
        } catch (RuntimeException e) { /* Unknown state never authorizes a new notification. */ }
        return null;
    }

    boolean isMessageNotificationPosted(final String conversationUuid) {
        return postedMessage(conversationUuid) != null;
    }

    /** HTTP completion/error only replaces an already admitted row; the queue carries IDs only. */
    public void refreshMediaNotification(final Message message) {
        final long generation = notificationGeneration();
        final long epoch = notificationCryptoEpoch();
        if (!notificationAccessAllowed()) return;
        inPresentation(generation, () -> {
            synchronized (notificationLock) {
                final Long expectedEpoch = presentation().mediaEpochs.get(notificationKey(message));
                if (!currentPresentation() || expectedEpoch == null || expectedEpoch != epoch
                        || message.isRead() || message.isModerated() || message.isRetracted()
                        || !notifyMessage(message)) return;
                final ArrayList<Message> stack = presentation().messages.get(message.getConversationUuid());
                if (stack == null) return;
                for (int i = 0; i < stack.size(); ++i) {
                    final Message current = stack.get(i);
                    if (notificationKey(current).equals(notificationKey(message))) {
                        if (current.isRead() || current.isModerated() || current.isRetracted()) return;
                        stack.set(i, message);
                        final String conversation = message.getConversationUuid();
                        final String uuid = message.getUuid();
                        executeMessagePublication(() -> refreshPostedMedia(generation, epoch, conversation, uuid));
                        return;
                    }
                }
            }
        });
    }

    void refreshPostedMedia(final long generation, final long epoch,
            final String conversationUuid, final String messageUuid) {
        // Crypto/privacy is checked outside notificationLock and rechecked by generation at post.
        if (disposed || notificationGeneration() != generation || notificationCryptoEpoch() != epoch
                || !notificationAccessAllowed()) return;
        inPresentation(generation, () -> {
            synchronized (notificationLock) {
                if (!currentPresentation()) return;
                final ArrayList<Message> stack = presentation().messages.get(conversationUuid);
                if (stack == null) return;
                Message target = null;
                for (Message row : stack) if (row.getUuid().equals(messageUuid)) target = row;
                if (target == null || target.isRead() || target.isModerated() || target.isRetracted()
                        || !notifyMessage(target)) return;
                // Do not rebuild unrelated conversations or the summary: media changes neither
                // group membership nor unread counts. Re-read Android after any queued work.
                final android.service.notification.StatusBarNotification active = postedMessage(conversationUuid);
                if (active == null) return;
                final Notification previous = active.getNotification();
                final String channel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? previous.getChannelId() : MESSAGES_NOTIFICATION_CHANNEL;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && channel == null) return;
                final NotificationManager manager = mXmppConnectionService.getSystemService(NotificationManager.class);
                if (manager == null || !androidx.core.app.NotificationManagerCompat.from(mXmppConnectionService)
                        .areNotificationsEnabled()) return;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    final NotificationChannel existing = manager.getNotificationChannel(channel);
                    if (existing == null || existing.getImportance() == NotificationManager.IMPORTANCE_NONE) return;
                }
                final Builder builder = buildMediaRefreshContent(stack, channel);
                builder.setOnlyAlertOnce(true).setSilent(true)
                        .setSound(null).setVibrate(null).setTicker(null).setWhen(previous.when)
                        .setVisibility(previous.visibility).setPublicVersion(previous.publicVersion)
                        .setCategory(previous.category).setColor(previous.color).setPriority(previous.priority)
                        .setLocalOnly((previous.flags & Notification.FLAG_LOCAL_ONLY) != 0)
                        .setDefaults(0).setLights(0, 0, 0)
                        .setGroup(previous.getGroup())
                        .setGroupSummary((previous.flags & Notification.FLAG_GROUP_SUMMARY) != 0)
                        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY);
                if (!currentPresentation()) return;
                if (active.getTag() == null) notify(NOTIFICATION_ID, builder.build());
                else notify(active.getTag(), NOTIFICATION_ID, builder.build());
            }
        });
    }

    Builder buildMediaRefreshContent(final ArrayList<Message> messages, final String channel) {
        return buildSingleConversations(messages, false, channel);
    }

    private final LinkedHashMap<Conversational, MissedCallsInfo> mMissedCalls =
            new LinkedHashMap<>();
    private Conversation mOpenConversation;
    private boolean mIsInForeground;
    private volatile long mLastNotification;

    private static final String INCOMING_CALLS_NOTIFICATION_CHANNEL = "incoming_calls_channel";
    private static final String INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX =
            "incoming_calls_channel#";
    public static final String MESSAGES_NOTIFICATION_CHANNEL = "messages";

    private SharedPreferences lastNotificationTimeByConversation = null;

    NotificationService(final XmppConnectionService service) {
        this.mXmppConnectionService = service;
    }

    /**
     * Arms the presentation invalidation listener. Called explicitly by
     * {@link XmppConnectionService#onCreate()} once the Android context is attached, so the
     * listener is never registered for a service whose context is unavailable (e.g. test doubles
     * that are never attached). Idempotent: repeated calls register the listener only once.
     */
    void initialize() {
        synchronized (lifecycleLock) {
            if (disposed || presentationListenerRegistered) {
                return;
            }
            presentationListenerRegistered = true;
            eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
                    .addPresentationInvalidationListener(retireNotificationPresentation);
        }
    }

    private boolean allowLegacyNotificationMedia(final Message ignored) {
        // LibreSpan supports fresh SCS-only installations. Until notifications have a verified
        // SCS media consumer, never obtain thumbnails or media URIs through legacy FileBackend.
        return false;
    }

    private static boolean displaySnoozeAction(List<Message> messages) {
        int numberOfMessagesWithoutReply = 0;
        for (Message message : messages) {
            if (message.getStatus() == Message.STATUS_RECEIVED) {
                ++numberOfMessagesWithoutReply;
            } else {
                return false;
            }
        }
        return numberOfMessagesWithoutReply >= 3;
    }

    public static Pattern generateNickHighlightPattern(final String nick) {
        return Pattern.compile("(?<=(^|\\s))" + Pattern.quote(nick) + "(?=\\s|$|\\p{Punct})");
    }

    private static boolean isImageMessage(Message message) {
        return message.getType() != Message.TYPE_TEXT
                && message.getTransferable() == null
                && !message.isDeleted()
                && message.getEncryption() != Message.ENCRYPTION_PGP
                && message.getFileParams().height > 0;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    void initializeChannels() {
        final Context c = mXmppConnectionService;
        final NotificationManager notificationManager =
                c.getSystemService(NotificationManager.class);
        if (notificationManager == null) {
            return;
        }

        notificationManager.deleteNotificationChannel("export");
        notificationManager.deleteNotificationChannel("incoming_calls");
        notificationManager.deleteNotificationChannel(INCOMING_CALLS_NOTIFICATION_CHANNEL);

        notificationManager.createNotificationChannelGroup(
                new NotificationChannelGroup(
                        "status", c.getString(R.string.notification_group_status_information)));
        notificationManager.createNotificationChannelGroup(
                new NotificationChannelGroup(
                        "chats", c.getString(R.string.notification_group_messages)));
        notificationManager.createNotificationChannelGroup(
                new NotificationChannelGroup(
                        "calls", c.getString(R.string.notification_group_calls)));
        final NotificationChannel foregroundServiceChannel =
                new NotificationChannel(
                        "foreground",
                        c.getString(R.string.foreground_service_channel_name),
                        NotificationManager.IMPORTANCE_MIN);
        foregroundServiceChannel.setDescription(
                c.getString(
                        R.string.foreground_service_channel_description,
                        c.getString(R.string.app_name)));
        foregroundServiceChannel.setShowBadge(false);
        foregroundServiceChannel.setGroup("status");
        notificationManager.createNotificationChannel(foregroundServiceChannel);
        final NotificationChannel errorChannel =
                new NotificationChannel(
                        "error",
                        c.getString(R.string.error_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
        errorChannel.setDescription(c.getString(R.string.error_channel_description));
        errorChannel.setShowBadge(false);
        errorChannel.setGroup("status");
        notificationManager.createNotificationChannel(errorChannel);

        final NotificationChannel videoCompressionChannel =
                new NotificationChannel(
                        "compression",
                        c.getString(R.string.video_compression_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
        videoCompressionChannel.setShowBadge(false);
        videoCompressionChannel.setGroup("status");
        notificationManager.createNotificationChannel(videoCompressionChannel);

        final NotificationChannel exportChannel =
                new NotificationChannel(
                        "backup",
                        c.getString(R.string.backup_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
        exportChannel.setShowBadge(false);
        exportChannel.setGroup("status");
        notificationManager.createNotificationChannel(exportChannel);

        createInitialIncomingCallChannelIfNecessary(c);

        final NotificationChannel ongoingCallsChannel =
                new NotificationChannel(
                        "ongoing_calls",
                        c.getString(R.string.ongoing_calls_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
        ongoingCallsChannel.setShowBadge(false);
        ongoingCallsChannel.setGroup("calls");
        notificationManager.createNotificationChannel(ongoingCallsChannel);

        final NotificationChannel missedCallsChannel =
                new NotificationChannel(
                        "missed_calls",
                        c.getString(R.string.missed_calls_channel_name),
                        NotificationManager.IMPORTANCE_HIGH);
        missedCallsChannel.setShowBadge(true);
        missedCallsChannel.setSound(null, null);
        missedCallsChannel.setLightColor(LED_COLOR);
        missedCallsChannel.enableLights(true);
        missedCallsChannel.setGroup("calls");
        notificationManager.createNotificationChannel(missedCallsChannel);

        final var messagesChannel =
                prepareMessagesChannel(mXmppConnectionService, MESSAGES_NOTIFICATION_CHANNEL);
        notificationManager.createNotificationChannel(messagesChannel);
        final NotificationChannel silentMessagesChannel =
                new NotificationChannel(
                        "silent_messages",
                        c.getString(R.string.silent_messages_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
        silentMessagesChannel.setDescription(
                c.getString(R.string.silent_messages_channel_description));
        silentMessagesChannel.setShowBadge(true);
        silentMessagesChannel.setLightColor(LED_COLOR);
        silentMessagesChannel.enableLights(true);
        silentMessagesChannel.setGroup("chats");
        notificationManager.createNotificationChannel(silentMessagesChannel);

        final NotificationChannel deliveryFailedChannel =
                new NotificationChannel(
                        "delivery_failed",
                        c.getString(R.string.delivery_failed_channel_name),
                        NotificationManager.IMPORTANCE_DEFAULT);
        deliveryFailedChannel.setShowBadge(false);
        deliveryFailedChannel.setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build());
        deliveryFailedChannel.setGroup("chats");
        notificationManager.createNotificationChannel(deliveryFailedChannel);
    }

    @RequiresApi(api = Build.VERSION_CODES.R)
    public static void createConversationChannel(
            final Context context, final ShortcutInfoCompat shortcut) {
        final var messagesChannel = prepareMessagesChannel(context, UUID.randomUUID().toString());
        messagesChannel.setName(shortcut.getShortLabel());
        messagesChannel.setConversationId(MESSAGES_NOTIFICATION_CHANNEL, shortcut.getId());
        final var notificationManager = context.getSystemService(NotificationManager.class);
        notificationManager.createNotificationChannel(messagesChannel);
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private static NotificationChannel prepareMessagesChannel(
            final Context context, final String id) {
        final NotificationChannel messagesChannel =
                new NotificationChannel(
                        id,
                        context.getString(R.string.messages_channel_name),
                        NotificationManager.IMPORTANCE_HIGH);
        messagesChannel.setShowBadge(true);
        messagesChannel.setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build());
        messagesChannel.setLightColor(LED_COLOR);
        final int dat = 70;
        final long[] pattern = {0, 3 * dat, dat, dat};
        messagesChannel.setVibrationPattern(pattern);
        messagesChannel.enableVibration(true);
        messagesChannel.enableLights(true);
        messagesChannel.setGroup("chats");
        return messagesChannel;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private static void createInitialIncomingCallChannelIfNecessary(final Context context) {
        final var currentIteration = getCurrentIncomingCallChannelIteration(context);
        if (currentIteration.isPresent()) {
            return;
        }
        createInitialIncomingCallChannel(context);
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    public static Optional<Integer> getCurrentIncomingCallChannelIteration(final Context context) {
        final var notificationManager = context.getSystemService(NotificationManager.class);
        for (final NotificationChannel channel : notificationManager.getNotificationChannels()) {
            final String id = channel.getId();
            if (Strings.isNullOrEmpty(id)) {
                continue;
            }
            if (id.startsWith(INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX)) {
                final var parts = Splitter.on('#').splitToList(id);
                if (parts.size() == 2) {
                    final var iteration = Ints.tryParse(parts.get(1));
                    if (iteration != null) {
                        return Optional.of(iteration);
                    }
                }
            }
        }
        return Optional.absent();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    public static Optional<NotificationChannel> getCurrentIncomingCallChannel(
            final Context context) {
        final var iteration = getCurrentIncomingCallChannelIteration(context);
        return iteration.transform(
                i -> {
                    final var notificationManager =
                            context.getSystemService(NotificationManager.class);
                    return notificationManager.getNotificationChannel(
                            INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX + i);
                });
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private static void createInitialIncomingCallChannel(final Context context) {
        final var appSettings = new AppSettings(context);
        final var ringtoneUri = appSettings.getRingtone();
        createIncomingCallChannel(context, ringtoneUri, 0);
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    public static void recreateIncomingCallChannel(final Context context, final Uri ringtone) {
        final var currentIteration = getCurrentIncomingCallChannelIteration(context);
        final int nextIteration;
        if (currentIteration.isPresent()) {
            final var notificationManager = context.getSystemService(NotificationManager.class);
            notificationManager.deleteNotificationChannel(
                    INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX + currentIteration.get());
            nextIteration = currentIteration.get() + 1;
        } else {
            nextIteration = 0;
        }
        createIncomingCallChannel(context, ringtone, nextIteration);
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private static void createIncomingCallChannel(
            final Context context, final Uri ringtoneUri, final int iteration) {
        final var notificationManager = context.getSystemService(NotificationManager.class);
        final var id = INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX + iteration;
        Log.d(Config.LOGTAG, "creating incoming call channel with id " + id);
        final NotificationChannel incomingCallsChannel =
                new NotificationChannel(
                        id,
                        context.getString(R.string.incoming_calls_channel_name),
                        NotificationManager.IMPORTANCE_HIGH);
        incomingCallsChannel.setSound(
                ringtoneUri,
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        incomingCallsChannel.setShowBadge(false);
        incomingCallsChannel.setLightColor(LED_COLOR);
        incomingCallsChannel.enableLights(true);
        incomingCallsChannel.setGroup("calls");
        incomingCallsChannel.setBypassDnd(true);
        incomingCallsChannel.enableVibration(true);
        incomingCallsChannel.setVibrationPattern(CALL_PATTERN);
        notificationManager.createNotificationChannel(incomingCallsChannel);
    }

    private boolean notifyMessage(final Message message) {
        final Conversation conversation = (Conversation) message.getConversation();
        return message.getStatus() == Message.STATUS_RECEIVED
                && !conversation.isMuted()
                && (conversation.alwaysNotify() || wasHighlightedOrPrivate(message))
                && (!conversation.isWithStranger() || notificationsFromStrangers())
                && message.getType() != Message.TYPE_RTP_SESSION;
    }

    private boolean notifyMissedCall(final Message message) {
        return message.getType() == Message.TYPE_RTP_SESSION
                && message.getStatus() == Message.STATUS_RECEIVED;
    }

    public boolean notificationsFromStrangers() {
        return mXmppConnectionService.getBooleanPreference(
                "notifications_from_strangers", R.bool.notifications_from_strangers);
    }

    public void pushFromBacklog(final Message message) {
        inPresentation(presentation().generation, () -> pushFromBacklogInternal(message));
    }

    private void pushFromBacklogInternal(final Message message) {
        if (notifyMessage(message)) {
            synchronized (notificationLock) {
                if (pushToStack(message)) {
                    getBacklogMessageCounter((Conversation) message.getConversation())
                            .incrementAndGet();
                }
            }
        } else if (notifyMissedCall(message)) {
            synchronized (mMissedCalls) {
                pushMissedCall(message);
            }
        }
    }

    private AtomicInteger getBacklogMessageCounter(Conversation conversation) {
        synchronized (backlogLock) {
            if (!presentation().backlog.containsKey(conversation)) {
                presentation().backlog.put(conversation, new AtomicInteger(0));
            }
            return presentation().backlog.get(conversation);
        }
    }

    void pushFromDirectReply(final Message message) {
        inPresentation(presentation().generation, () -> pushFromDirectReplyInternal(message));
    }

    private void pushFromDirectReplyInternal(final Message message) {
        synchronized (notificationLock) {
            pushToStack(message);
            updateNotification(false);
        }
    }

    /** Only checked terminal MAM completion calls this; pending IDs carry no plaintext. */
    public void publishMamNotifications(
            final java.util.Map<String, java.util.LinkedHashSet<String>> candidates,
            final boolean allowAlert, final long generation) {
        if (generation != notificationGeneration() || !notificationAccessAllowed()) return;
        final long epoch = notificationCryptoEpoch();
        // Resolve and verify durability outside notificationLock: protected hydration may acquire
        // the crypto monitor. Rows read/dismissed while recovery was in progress are never staged.
        final List<Message> accepted = new ArrayList<>();
        for (java.util.Map.Entry<String, java.util.LinkedHashSet<String>> entry : candidates.entrySet()) {
            final Conversation conversation = mXmppConnectionService.findConversationByUuid(entry.getKey());
            if (conversation == null) continue;
            for (String uuid : entry.getValue()) {
                final Message row = conversation.findResidentMessageWithUuid(uuid);
                if (row != null && !row.isRead() && !row.isModerated() && !row.isRetracted()
                        && mXmppConnectionService.isMamMessagePersisted(row)) accepted.add(row);
            }
        }
        inPresentation(generation, () -> {
            synchronized (notificationLock) {
                if (!currentPresentation()) return;
                final List<String> conversations = new ArrayList<>();
                boolean alert = false;
                final boolean locked = mXmppConnectionService.isScreenLocked();
                for (Message row : accepted) {
                    final Conversation conversation = (Conversation) row.getConversation();
                    if (row.isRead() || row.isModerated() || row.isRetracted() || !notifyMessage(row)
                            || (mIsInForeground && !locked && mOpenConversation == conversation)) continue;
                    if (!pushToStack(row)) continue;
                    presentation().mediaEpochs.put(notificationKey(row), epoch);
                    if (!conversations.contains(conversation.getUuid())) conversations.add(conversation.getUuid());
                    final Account account = conversation.getAccount();
                    if (allowAlert && (!(mIsInForeground && mOpenConversation == null) || locked)
                            && !account.inGracePeriod() && !inMiniGracePeriod(account)
                            && !shouldNotificationSoundBeThrottled(conversation.getUuid())) alert = true;
                }
                if (conversations.isEmpty()) return;
                mXmppConnectionService.updateUnreadCountBadge();
                updateNotification(alert, conversations);
                if (alert) markLastNotification();
                for (String conversation : conversations) ensureLastNotificationTimeByConversation()
                        .edit().putLong(conversation, System.currentTimeMillis()).apply();
            }
        });
    }

    /** Archive completion must not flush SM/restored-history counters as new user events. */
    public void finishArchiveBacklog(final Account account) {
        mXmppConnectionService.updateUnreadCountBadge();
        synchronized (mMissedCalls) {
            updateMissedCallNotifications(mMissedCalls.keySet());
        }
    }

    public void finishBacklog(boolean notify, Account account) {
        inPresentation(presentation().generation, () -> finishBacklogInternal(notify, account));
    }

    private void finishBacklogInternal(boolean notify, Account account) {
        synchronized (notificationLock) {
            mXmppConnectionService.updateUnreadCountBadge();
            if (account == null || !notify) {
                // Restored unread rows were published silently; they cannot later acquire a
                // sound merely because an unrelated SM batch finishes.
                synchronized (backlogLock) {
                    if (account == null) presentation().backlog.clear();
                    else getBacklogMessageCount(account);
                }
                updateNotification(notify);
            } else {
                final int count;
                final List<String> conversations;
                synchronized (backlogLock) {
                    conversations = getBacklogConversations(account);
                    count = getBacklogMessageCount(account);
                }

                boolean shouldNotify = count > 0;

                if (shouldNotify) {
                    boolean allConversationsShouldBeThrottled = true;
                    for (String c : conversations) {
                        if (!shouldNotificationSoundBeThrottled(c)) {
                            allConversationsShouldBeThrottled = false;
                            break;
                        }
                    }

                    if (allConversationsShouldBeThrottled) {
                        shouldNotify = false;
                    }
                }

                updateNotification(shouldNotify, conversations);
            }
        }
        synchronized (mMissedCalls) {
            updateMissedCallNotifications(mMissedCalls.keySet());
        }
    }

    private List<String> getBacklogConversations(Account account) {
        final List<String> conversations = new ArrayList<>();
        for (Map.Entry<Conversation, AtomicInteger> entry : presentation().backlog.entrySet()) {
            if (entry.getKey().getAccount() == account) {
                conversations.add(entry.getKey().getUuid());
            }
        }
        return conversations;
    }

    private int getBacklogMessageCount(Account account) {
        int count = 0;
        for (Iterator<Map.Entry<Conversation, AtomicInteger>> it =
             presentation().backlog.entrySet().iterator();
             it.hasNext(); ) {
            Map.Entry<Conversation, AtomicInteger> entry = it.next();
            if (entry.getKey().getAccount() == account) {
                count += entry.getValue().get();
                it.remove();
            }
        }
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": backlog message count=" + count);
        return count;
    }

    void finishBacklog() {
        finishBacklog(false, null);
    }

    private boolean pushToStack(final Message message) {
        if (!currentPresentation()) return false;
        final String conversationUuid = message.getConversationUuid();
        final ArrayList<Message> existing = presentation().messages.get(conversationUuid);
        if (existing != null) {
            for (Message row : existing) {
                if (notificationKey(row).equals(notificationKey(message))) return false;
            }
        }
        if (presentation().messages.containsKey(conversationUuid)) {
            presentation().messages.get(conversationUuid).add(message);
        } else {
            final ArrayList<Message> mList = new ArrayList<>();
            mList.add(message);
            presentation().messages.put(conversationUuid, mList);
        }
        return true;
    }

    public void push(final Message message) {
        inPresentation(presentation().generation, () -> pushInternal(message));
    }

    private void pushInternal(final Message message) {
        synchronized (CATCHUP_LOCK) {
            final XmppConnection connection =
                    message.getConversation().getAccount().getXmppConnection();
            if (connection != null && connection.isWaitingForSmCatchup()) {
                connection.incrementSmCatchupMessageCounter();
                pushFromBacklog(message);
            } else {
                pushNow(message);
            }
        }
    }

    public void pushFailedDelivery(final Message message) {
        final Conversation conversation = (Conversation) message.getConversation();
        final boolean isScreenLocked = !mXmppConnectionService.isScreenLocked();
        if (this.mIsInForeground
                && isScreenLocked
                && this.mOpenConversation == message.getConversation()) {
            Log.d(
                    Config.LOGTAG,
                    message.getConversation().getAccount().getJid().asBareJid()
                            + ": suppressing failed delivery notification because conversation is"
                            + " open");
            return;
        }
        final PendingIntent pendingIntent = createContentIntent(conversation);
        final int notificationId =
                generateRequestCode(conversation, 0) + DELIVERY_FAILED_NOTIFICATION_ID;
        final int failedDeliveries = conversation.countFailedDeliveries();
        final Notification notification =
                new Builder(mXmppConnectionService, "delivery_failed")
                        .setContentTitle(getConversationName(conversation))
                        .setAutoCancel(true)
                        .setSmallIcon(R.drawable.ic_error_24dp)
                        .setContentText(
                                mXmppConnectionService
                                        .getResources()
                                        .getQuantityText(
                                                R.plurals.some_messages_could_not_be_delivered,
                                                failedDeliveries))
                        .setGroup("delivery_failed")
                        .setContentIntent(pendingIntent)
                        .build();
        final Notification summaryNotification =
                new Builder(mXmppConnectionService, "delivery_failed")
                        .setContentTitle(
                                mXmppConnectionService.getString(R.string.failed_deliveries))
                        .setContentText(
                                mXmppConnectionService
                                        .getResources()
                                        .getQuantityText(
                                                R.plurals.some_messages_could_not_be_delivered,
                                                1024))
                        .setSmallIcon(R.drawable.ic_error_24dp)
                        .setGroup("delivery_failed")
                        .setGroupSummary(true)
                        .setAutoCancel(true)
                        .build();
        notify(notificationId, notification);
        notify(DELIVERY_FAILED_NOTIFICATION_ID, summaryNotification);
    }

    public synchronized void startRinging(
            final AbstractJingleConnection.Id id, final Set<Media> media) {
        showIncomingCallNotification(id, media, false);
    }

    private void showIncomingCallNotification(
            final AbstractJingleConnection.Id id,
            final Set<Media> media,
            final boolean onlyAlertOnce) {
        final Intent fullScreenIntent =
                new Intent(mXmppConnectionService, RtpSessionActivity.class);
        fullScreenIntent.putExtra(
                RtpSessionActivity.EXTRA_ACCOUNT, id.account.getJid().asBareJid().toString());
        fullScreenIntent.putExtra(RtpSessionActivity.EXTRA_WITH, id.with.toString());
        fullScreenIntent.putExtra(RtpSessionActivity.EXTRA_SESSION_ID, id.sessionId);
        fullScreenIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        fullScreenIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        final int channelIteration;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            channelIteration = getCurrentIncomingCallChannelIteration(mXmppConnectionService).or(0);
        } else {
            channelIteration = 0;
        }
        final var channelId = INCOMING_CALLS_NOTIFICATION_CHANNEL_PREFIX + channelIteration;
        Log.d(
                Config.LOGTAG,
                "showing incoming call notification on channel "
                        + channelId
                        + ", onlyAlertOnce="
                        + onlyAlertOnce);
        final NotificationCompat.Builder builder =
                new NotificationCompat.Builder(mXmppConnectionService, channelId);
        if (media.contains(Media.VIDEO)) {
            builder.setSmallIcon(R.drawable.ic_videocam_24dp);
            builder.setContentTitle(
                    mXmppConnectionService.getString(R.string.rtp_state_incoming_video_call));
        } else {
            builder.setSmallIcon(R.drawable.ic_call_24dp);
            builder.setContentTitle(
                    mXmppConnectionService.getString(R.string.rtp_state_incoming_call));
        }
        final Contact contact = id.getContact();
        builder.setLargeIcon(
                mXmppConnectionService
                        .getAvatarService()
                        .get(contact, AvatarService.getSystemUiAvatarSize(mXmppConnectionService)));
        final Uri systemAccount = contact.getSystemAccount();
        if (systemAccount != null) {
            builder.addPerson(systemAccount.toString());
        }
        if (!onlyAlertOnce) {
            final var appSettings = new AppSettings(mXmppConnectionService);
            final var ringtone = appSettings.getRingtone();
            if (ringtone != null) {
                builder.setSound(ringtone, AudioManager.STREAM_RING);
            }
            builder.setVibrate(CALL_PATTERN);
        }
        builder.setOnlyAlertOnce(onlyAlertOnce);
        builder.setContentText(id.account.getRoster().getContact(id.with).getDisplayName());
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        builder.setPriority(NotificationCompat.PRIORITY_HIGH);
        builder.setCategory(NotificationCompat.CATEGORY_CALL);
        final PendingIntent pendingIntent = createPendingRtpSession(id, Intent.ACTION_VIEW, 101);
        builder.setFullScreenIntent(pendingIntent, true);
        builder.setContentIntent(pendingIntent); // old androids need this?
        builder.setOngoing(true);
        builder.addAction(
                new NotificationCompat.Action.Builder(
                        R.drawable.ic_call_end_24dp,
                        mXmppConnectionService.getString(R.string.dismiss_call),
                        createCallAction(
                                id.sessionId,
                                XmppConnectionService.ACTION_DISMISS_CALL,
                                102))
                        .build());
        builder.addAction(
                new NotificationCompat.Action.Builder(
                        R.drawable.ic_call_24dp,
                        mXmppConnectionService.getString(R.string.answer_call),
                        createPendingRtpSession(
                                id, RtpSessionActivity.ACTION_ACCEPT_CALL, 103))
                        .build());
        modifyIncomingCall(builder);
        final Notification notification = builder.build();
        notification.audioAttributes =
                new AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .build();
        notification.flags = notification.flags | Notification.FLAG_INSISTENT;

        try {
            PowerManager mPowerManager = (PowerManager) mXmppConnectionService.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock mWakeLock = mPowerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "App:IncomingCall"
            );
            mWakeLock.acquire(1 * 60 * 1000L /*1 minute*/);
        } catch (Exception e) {
            // ignore
        }

        notify(INCOMING_CALL_NOTIFICATION_ID, notification);
    }

    public Notification getOngoingCallNotification(
            final XmppConnectionService.OngoingCall ongoingCall) {
        final AbstractJingleConnection.Id id = ongoingCall.id;
        final NotificationCompat.Builder builder =
                new NotificationCompat.Builder(mXmppConnectionService, "ongoing_calls");
        if (ongoingCall.media.contains(Media.VIDEO)) {
            builder.setSmallIcon(R.drawable.ic_videocam_24dp);
            if (ongoingCall.reconnecting) {
                builder.setContentTitle(
                        mXmppConnectionService.getString(R.string.reconnecting_video_call));
            } else {
                builder.setContentTitle(
                        mXmppConnectionService.getString(R.string.ongoing_video_call));
            }
        } else {
            builder.setSmallIcon(R.drawable.ic_call_24dp);
            if (ongoingCall.reconnecting) {
                builder.setContentTitle(
                        mXmppConnectionService.getString(R.string.reconnecting_call));
            } else {
                builder.setContentTitle(mXmppConnectionService.getString(R.string.ongoing_call));
            }
        }
        builder.setContentText(id.account.getRoster().getContact(id.with).getDisplayName());
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        builder.setPriority(NotificationCompat.PRIORITY_HIGH);
        builder.setCategory(NotificationCompat.CATEGORY_CALL);
        builder.setContentIntent(createPendingRtpSession(id, Intent.ACTION_VIEW, 101));
        builder.setOngoing(true);
        builder.addAction(
                new NotificationCompat.Action.Builder(
                        R.drawable.ic_call_end_24dp,
                        mXmppConnectionService.getString(R.string.hang_up),
                        createCallAction(
                                id.sessionId, XmppConnectionService.ACTION_END_CALL, 104))
                        .build());
        builder.setLocalOnly(true);
        return builder.build();
    }

    private PendingIntent createPendingRtpSession(
            final AbstractJingleConnection.Id id, final String action, final int requestCode) {
        final Intent fullScreenIntent =
                new Intent(mXmppConnectionService, RtpSessionActivity.class);
        fullScreenIntent.setAction(action);
        fullScreenIntent.putExtra(
                RtpSessionActivity.EXTRA_ACCOUNT, id.account.getJid().asBareJid().toString());
        fullScreenIntent.putExtra(RtpSessionActivity.EXTRA_WITH, id.with.toString());
        fullScreenIntent.putExtra(RtpSessionActivity.EXTRA_SESSION_ID, id.sessionId);
        return PendingIntent.getActivity(
                mXmppConnectionService,
                requestCode,
                fullScreenIntent,
                s()
                        ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    public void cancelIncomingCallNotification() {
        cancel(INCOMING_CALL_NOTIFICATION_ID);
    }

    public boolean stopSoundAndVibration() {
        final var jingleRtpConnection =
                mXmppConnectionService.getJingleConnectionManager().getOngoingRtpConnection();
        if (jingleRtpConnection == null) {
            return false;
        }
        final var notificationManager =
                mXmppConnectionService.getSystemService(NotificationManager.class);
        if (Iterables.any(
                Arrays.asList(notificationManager.getActiveNotifications()),
                n -> n.getId() == INCOMING_CALL_NOTIFICATION_ID)) {
            Log.d(Config.LOGTAG, "stopping sound and vibration for incoming call notification");
            showIncomingCallNotification(
                    jingleRtpConnection.getId(), jingleRtpConnection.getMedia(), true);
            return true;
        }
        return false;
    }

    public static void cancelIncomingCallNotification(final Context context) {
        final NotificationManagerCompat notificationManager =
                NotificationManagerCompat.from(context);
        try {
            notificationManager.cancel(INCOMING_CALL_NOTIFICATION_ID);
        } catch (RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to cancel incoming call notification after crash", e);
        }
    }

    private void pushNow(final Message message) {
        mXmppConnectionService.updateUnreadCountBadge();
        if (!notifyMessage(message)) {
            Log.d(
                    Config.LOGTAG,
                    message.getConversation().getAccount().getJid().asBareJid()
                            + ": suppressing notification because turned off");
            return;
        }
        final boolean isScreenLocked = mXmppConnectionService.isScreenLocked();
        if (this.mIsInForeground
                && !isScreenLocked
                && this.mOpenConversation == message.getConversation()) {
            Log.d(
                    Config.LOGTAG,
                    message.getConversation().getAccount().getJid().asBareJid()
                            + ": suppressing notification because conversation is open");
            return;
        }
        synchronized (notificationLock) {
            if (!pushToStack(message)) return;
            final Conversational conversation = message.getConversation();
            final Account account = conversation.getAccount();
            final boolean doNotify =
                    (!(this.mIsInForeground && this.mOpenConversation == null) || isScreenLocked)
                            && !account.inGracePeriod()
                            && !this.inMiniGracePeriod(account) &&
                            !shouldNotificationSoundBeThrottled(conversation.getUuid());

            updateNotification(doNotify, Collections.singletonList(conversation.getUuid()));
            if (doNotify) markLastNotification(); // Reserve grace before another producer can enqueue.

            ensureLastNotificationTimeByConversation()
                    .edit().putLong(conversation.getUuid(), System.currentTimeMillis()).apply();
        }
    }

    private void pushMissedCall(final Message message) {
        final Conversational conversation = message.getConversation();
        final MissedCallsInfo info = mMissedCalls.get(conversation);
        if (info == null) {
            mMissedCalls.put(conversation, new MissedCallsInfo(message.getTimeSent()));
        } else {
            info.newMissedCall(message.getTimeSent());
        }
    }

    public void pushMissedCallNow(final Message message) {
        synchronized (mMissedCalls) {
            pushMissedCall(message);
            updateMissedCallNotifications(Collections.singleton(message.getConversation()));
        }
    }

    public void clear(final Conversation conversation) {
        clearMessages(conversation);
        clearMissedCalls(conversation);
    }

    public void clearMessages() {
        inPresentation(presentation().generation, () -> clearAllMessagesInternal());
    }

    private void clearAllMessagesInternal() {
        synchronized (notificationLock) {
            for (ArrayList<Message> messages : presentation().messages.values()) {
                markAsReadIfHasDirectReply(messages);
            }
            presentation().messages.clear();
            presentation().mediaEpochs.clear();
            presentation().presentedMessages.clear();
            synchronized (backlogLock) { presentation().backlog.clear(); }
            updateNotification(false);
        }
    }

    public void clearMessages(final Conversation conversation) {
        inPresentation(presentation().generation, () -> clearConversationMessagesInternal(conversation));
    }

    private void clearConversationMessagesInternal(final Conversation conversation) {
        synchronized (backlogLock) {
            this.presentation().backlog.remove(conversation);
        }
        synchronized (notificationLock) {
            markAsReadIfHasDirectReply(conversation);
            presentation().mediaEpochs.keySet().removeIf(
                    key -> key.startsWith(conversation.getUuid() + "/"));
            presentation().presentedMessages.removeIf(
                    key -> key.startsWith(conversation.getUuid() + "/"));
            final boolean removed = presentation().messages.remove(conversation.getUuid()) != null;
            // A read/delete intent can arrive before unread rows have been rehydrated after
            // process death. Retire the Android child even when the resident stack is empty.
            cancel(conversation.getUuid(), NOTIFICATION_ID);
            if (removed) updateNotification(false, null, true);
        }
    }

    public void clearMissedCall(final Message message) {
        synchronized (mMissedCalls) {
            final Iterator<Map.Entry<Conversational, MissedCallsInfo>> iterator =
                    mMissedCalls.entrySet().iterator();
            while (iterator.hasNext()) {
                final Map.Entry<Conversational, MissedCallsInfo> entry = iterator.next();
                final Conversational conversational = entry.getKey();
                final MissedCallsInfo missedCallsInfo = entry.getValue();
                if (conversational.getUuid().equals(message.getConversation().getUuid())) {
                    if (missedCallsInfo.removeMissedCall()) {
                        cancel(conversational.getUuid(), MISSED_CALL_NOTIFICATION_ID);
                        Log.d(
                                Config.LOGTAG,
                                conversational.getAccount().getJid().asBareJid()
                                        + ": dismissed missed call because call was picked up on"
                                        + " other device");
                        iterator.remove();
                    }
                }
            }
            updateMissedCallNotifications(null);
        }
    }

    public void clearMissedCalls() {
        synchronized (mMissedCalls) {
            for (final Conversational conversation : mMissedCalls.keySet()) {
                cancel(conversation.getUuid(), MISSED_CALL_NOTIFICATION_ID);
            }
            mMissedCalls.clear();
            updateMissedCallNotifications(null);
        }
    }

    public void clearMissedCalls(final Conversation conversation) {
        synchronized (mMissedCalls) {
            if (mMissedCalls.remove(conversation) != null) {
                cancel(conversation.getUuid(), MISSED_CALL_NOTIFICATION_ID);
                updateMissedCallNotifications(null);
            }
        }
    }

    private void markAsReadIfHasDirectReply(final Conversation conversation) {
        markAsReadIfHasDirectReply(presentation().messages.get(conversation.getUuid()));
    }

    private void markAsReadIfHasDirectReply(final ArrayList<Message> messages) {
        if (messages != null && !messages.isEmpty()) {
            Message last = messages.get(messages.size() - 1);
            if (last.getStatus() != Message.STATUS_RECEIVED) {
                if (mXmppConnectionService.markRead((Conversation) last.getConversation(), false)) {
                    mXmppConnectionService.updateConversationUi();
                }
            }
        }
    }

    private void setNotificationColor(final Builder mBuilder) {
        Integer primaryColorOverride = ThemeHelper.getOverriddenPrimaryColor(mXmppConnectionService);
        mBuilder.setColor(primaryColorOverride == null ? ContextCompat.getColor(mXmppConnectionService, R.color.primary_default) : primaryColorOverride);
    }

    public void updateNotification() {
        synchronized (notificationLock) {
            updateNotification(false);
        }
    }

    private void updateNotification(final boolean notify) {
        updateNotification(notify, null, false);
    }

    private void updateNotification(final boolean notify, final List<String> conversations) {
        updateNotification(notify, conversations, false);
    }

    void updateNotification(
            final boolean notify, final List<String> conversations, final boolean summaryOnly) {
        final long generation = presentation().generation;
        final List<String> targets = conversations == null ? null : new ArrayList<>(conversations);
        final java.util.Set<String> scheduledMessages = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, ArrayList<Message>> entry : presentation().messages.entrySet()) {
            if (targets == null || targets.contains(entry.getKey()))
                for (Message row : entry.getValue()) scheduledMessages.add(notificationKey(row));
        }
        executeMessagePublication(() -> inPresentation(generation, () -> {
            synchronized (notificationLock) {
                if (!currentPresentation()) return;
                boolean hasUnpresented = false;
                for (ArrayList<Message> rows : presentation().messages.values()) {
                    for (Message row : rows) {
                        final String key = notificationKey(row);
                        if (scheduledMessages.contains(key) && !row.isRead()
                                && !presentation().presentedMessages.contains(key)) hasUnpresented = true;
                    }
                }
                renderMessageNotifications(notify && hasUnpresented, targets, summaryOnly);
                if (!summaryOnly) presentation().presentedMessages.addAll(scheduledMessages);
            }
        }));
    }

    void renderMessageNotifications(
            final boolean notify, final List<String> conversations, final boolean summaryOnly) {
        final SharedPreferences preferences =
                PreferenceManager.getDefaultSharedPreferences(mXmppConnectionService);

        final boolean notifyOnlyOneChild =
                notify
                        && conversations != null
                        && conversations.size()
                        == 1; // if this check is changed to > 0 catchup messages will
        // create one notification per conversation

        if (presentation().messages.isEmpty()) {
            cancel(NOTIFICATION_ID);
        } else {
            if (notify) {
                this.markLastNotification();
            }
            final Builder mBuilder;
            if (presentation().messages.size() == 1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                mBuilder =
                        buildSingleConversations(
                                presentation().messages.values().iterator().next(), notify);
                modifyForSoundVibrationAndLight(mBuilder, notify, preferences);
                notify(NOTIFICATION_ID, mBuilder.build());
            } else {
                mBuilder = buildMultipleConversation(notify);
                if (notifyOnlyOneChild) {
                    mBuilder.setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN);
                }
                modifyForSoundVibrationAndLight(mBuilder, notify, preferences);
                if (!summaryOnly) {
                    for (Map.Entry<String, ArrayList<Message>> entry : presentation().messages.entrySet()) {
                        String uuid = entry.getKey();
                        final boolean notifyThis =
                                notifyOnlyOneChild ? conversations.contains(uuid) : notify;
                        Builder singleBuilder =
                                buildSingleConversations(entry.getValue(), notifyThis);
                        if (!notifyOnlyOneChild) {
                            singleBuilder.setGroupAlertBehavior(
                                    NotificationCompat.GROUP_ALERT_SUMMARY);
                        }
                        modifyForSoundVibrationAndLight(
                                singleBuilder, notifyThis, preferences);
                        singleBuilder.setGroup(MESSAGES_GROUP);
                        setNotificationColor(singleBuilder);
                        notify(entry.getKey(), NOTIFICATION_ID, singleBuilder.build());
                    }
                }
                notify(NOTIFICATION_ID, mBuilder.build());
            }
        }
    }

    private void updateMissedCallNotifications(final Set<Conversational> update) {
        if (mMissedCalls.isEmpty()) {
            cancel(MISSED_CALL_NOTIFICATION_ID);
            return;
        }
        if (mMissedCalls.size() == 1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            final Conversational conversation = mMissedCalls.keySet().iterator().next();
            final MissedCallsInfo info = mMissedCalls.values().iterator().next();
            final Notification notification = missedCall(conversation, info);
            notify(MISSED_CALL_NOTIFICATION_ID, notification);
        } else {
            final Notification summary = missedCallsSummary();
            notify(MISSED_CALL_NOTIFICATION_ID, summary);
            if (update != null) {
                for (final Conversational conversation : update) {
                    final MissedCallsInfo info = mMissedCalls.get(conversation);
                    if (info != null) {
                        final Notification notification = missedCall(conversation, info);
                        notify(conversation.getUuid(), MISSED_CALL_NOTIFICATION_ID, notification);
                    }
                }
            }
        }
    }

    private boolean shouldNotificationSoundBeThrottled(@Nullable String conversationUuid) {
        if (conversationUuid == null) {
            return false;
        }

        Conversation c = mXmppConnectionService.findConversationByUuid(conversationUuid);

        if (c == null) {
            return false;
        }

        long throttlingPeriod = c.getNotificationThrottlingPeriod();

        if (throttlingPeriod < -1) {
            throttlingPeriod = mXmppConnectionService.getLongPreference("notification_throttling_period", R.integer.default_notification_throttling_period);
        }

        if (throttlingPeriod <= 0) {
            return false;
        }

        long lastNotificationTimestamp = ensureLastNotificationTimeByConversation().getLong(conversationUuid, -1L);

        if (lastNotificationTimestamp <= 0L) {
            return false;
        }

        return (System.currentTimeMillis() - lastNotificationTimestamp) < throttlingPeriod;
    }

    private SharedPreferences ensureLastNotificationTimeByConversation() {
        if (lastNotificationTimeByConversation == null) {
            lastNotificationTimeByConversation = mXmppConnectionService.getApplicationContext().getSharedPreferences("lastNotificationTimeByConversation", Context.MODE_PRIVATE);

            Map<String, ?> allValues = lastNotificationTimeByConversation.getAll();

            Long now = System.currentTimeMillis();
            SharedPreferences.Editor editor = lastNotificationTimeByConversation.edit();
            allValues.forEach((BiConsumer<String, Object>) (s, o) -> {
                if (o instanceof Long && (now - (Long) o) > 3600000) {
                    editor.remove(s);
                }
            });
            editor.apply();
        }

        return lastNotificationTimeByConversation;
    }

    private void modifyForSoundVibrationAndLight(
            Builder mBuilder, boolean notify, SharedPreferences preferences) {
        final Resources resources = mXmppConnectionService.getResources();
        final String ringtone =
                preferences.getString(
                        "notification_ringtone",
                        resources.getString(R.string.notification_ringtone));
        final boolean vibrate =
                preferences.getBoolean(
                        "vibrate_on_notification",
                        resources.getBoolean(R.bool.vibrate_on_notification));
        final boolean led = preferences.getBoolean("led", resources.getBoolean(R.bool.led));
        final boolean headsup =
                preferences.getBoolean(
                        "notification_headsup", resources.getBoolean(R.bool.headsup_notifications));
        if (notify) {
            if (vibrate) {
                final int dat = 70;
                final long[] pattern = {0, 3 * dat, dat, dat};
                mBuilder.setVibrate(pattern);
            } else {
                mBuilder.setVibrate(new long[] {0});
            }
            Uri uri = Uri.parse(ringtone);
            try {
                mBuilder.setSound(fixRingtoneUri(uri));
            } catch (SecurityException e) {
                Log.d(Config.LOGTAG, "unable to use custom notification sound " + uri.toString());
            }
        } else {
            mBuilder.setLocalOnly(true);
        }
        mBuilder.setCategory(Notification.CATEGORY_MESSAGE);
        mBuilder.setPriority(
                notify
                        ? (headsup
                        ? NotificationCompat.PRIORITY_HIGH
                        : NotificationCompat.PRIORITY_DEFAULT)
                        : NotificationCompat.PRIORITY_LOW);
        setNotificationColor(mBuilder);
        mBuilder.setDefaults(0);
        if (led) {
            mBuilder.setLights(LED_COLOR, 2000, 3000);
        }
    }

    private void modifyIncomingCall(final Builder mBuilder) {
        mBuilder.setPriority(NotificationCompat.PRIORITY_HIGH);
        setNotificationColor(mBuilder);
        mBuilder.setLights(LED_COLOR, 2000, 3000);
    }

    private Uri fixRingtoneUri(Uri uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && "file".equals(uri.getScheme())) {
            return FileBackend.getUriForFile(mXmppConnectionService, new File(uri.getPath()));
        } else {
            return uri;
        }
    }

    private Notification missedCallsSummary() {
        final Builder publicBuilder = buildMissedCallsSummary(true);
        final Builder builder = buildMissedCallsSummary(false);
        builder.setPublicVersion(publicBuilder.build());
        return builder.build();
    }

    private Builder buildMissedCallsSummary(boolean publicVersion) {
        final Builder builder =
                new NotificationCompat.Builder(mXmppConnectionService, "missed_calls");
        int totalCalls = 0;
        final List<String> names = new ArrayList<>();
        long lastTime = 0;
        for (final Map.Entry<Conversational, MissedCallsInfo> entry : mMissedCalls.entrySet()) {
            final Conversational conversation = entry.getKey();
            final MissedCallsInfo missedCallsInfo = entry.getValue();
            names.add(conversation.getContact().getDisplayName());
            totalCalls += missedCallsInfo.getNumberOfCalls();
            lastTime = Math.max(lastTime, missedCallsInfo.getLastTime());
        }
        final String title =
                (totalCalls == 1)
                        ? mXmppConnectionService.getString(R.string.missed_call)
                        : (mMissedCalls.size() == 1)
                        ? mXmppConnectionService
                        .getResources()
                        .getQuantityString(
                                R.plurals.n_missed_calls, totalCalls, totalCalls)
                        : mXmppConnectionService
                        .getResources()
                        .getQuantityString(
                                R.plurals.n_missed_calls_from_m_contacts,
                                mMissedCalls.size(),
                                totalCalls,
                                mMissedCalls.size());
        builder.setContentTitle(title);
        builder.setTicker(title);
        if (!publicVersion) {
            builder.setContentText(Joiner.on(", ").join(names));
        }
        builder.setSmallIcon(R.drawable.ic_call_missed_white_24db);
        builder.setGroupSummary(true);
        builder.setGroup(MISSED_CALLS_GROUP);
        builder.setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN);
        builder.setCategory(NotificationCompat.CATEGORY_CALL);
        builder.setWhen(lastTime);
        if (!mMissedCalls.isEmpty()) {
            final Conversational firstConversation = mMissedCalls.keySet().iterator().next();
            builder.setContentIntent(createContentIntent(firstConversation));
        }
        builder.setDeleteIntent(createMissedCallsDeleteIntent(null));
        modifyMissedCall(builder);
        return builder;
    }

    private Notification missedCall(final Conversational conversation, final MissedCallsInfo info) {
        final Builder publicBuilder = buildMissedCall(conversation, info, true);
        final Builder builder = buildMissedCall(conversation, info, false);
        builder.setPublicVersion(publicBuilder.build());
        return builder.build();
    }

    private Builder buildMissedCall(
            final Conversational conversation, final MissedCallsInfo info, boolean publicVersion) {
        final Builder builder =
                new NotificationCompat.Builder(mXmppConnectionService, "missed_calls");
        final String title =
                (info.getNumberOfCalls() == 1)
                        ? mXmppConnectionService.getString(R.string.missed_call)
                        : mXmppConnectionService
                        .getResources()
                        .getQuantityString(
                                R.plurals.n_missed_calls,
                                info.getNumberOfCalls(),
                                info.getNumberOfCalls());
        builder.setContentTitle(title);
        final String name = conversation.getContact().getDisplayName();
        if (publicVersion) {
            builder.setTicker(title);
        } else {
            builder.setTicker(
                    mXmppConnectionService
                            .getResources()
                            .getQuantityString(
                                    R.plurals.n_missed_calls_from_x,
                                    info.getNumberOfCalls(),
                                    info.getNumberOfCalls(),
                                    name));
            builder.setContentText(name);
        }
        builder.setSmallIcon(R.drawable.ic_call_missed_white_24db);
        builder.setGroup(MISSED_CALLS_GROUP);
        builder.setCategory(NotificationCompat.CATEGORY_CALL);
        builder.setWhen(info.getLastTime());
        builder.setContentIntent(createContentIntent(conversation));
        builder.setDeleteIntent(createMissedCallsDeleteIntent(conversation));
        if (!publicVersion && conversation instanceof Conversation) {
            builder.setLargeIcon(
                    mXmppConnectionService
                            .getAvatarService()
                            .get(
                                    (Conversation) conversation,
                                    AvatarService.getSystemUiAvatarSize(mXmppConnectionService)));
        }
        modifyMissedCall(builder);
        return builder;
    }

    private void modifyMissedCall(final Builder builder) {
        final SharedPreferences preferences =
                PreferenceManager.getDefaultSharedPreferences(mXmppConnectionService);
        final Resources resources = mXmppConnectionService.getResources();
        final boolean led = preferences.getBoolean("led", resources.getBoolean(R.bool.led));
        if (led) {
            builder.setLights(LED_COLOR, 2000, 3000);
        }
        builder.setPriority(NotificationCompat.PRIORITY_HIGH);
        builder.setSound(null);
        setNotificationColor(builder);
    }

    private Builder buildMultipleConversation(final boolean notify) {
        final Builder mBuilder =
                new NotificationCompat.Builder(
                        mXmppConnectionService,
                        notify ? MESSAGES_NOTIFICATION_CHANNEL : "silent_messages");
        final NotificationCompat.InboxStyle style = new NotificationCompat.InboxStyle();
        style.setBigContentTitle(
                mXmppConnectionService
                        .getResources()
                        .getQuantityString(
                                R.plurals.x_unread_conversations,
                                presentation().messages.size(),
                                presentation().messages.size()));
        final List<String> names = new ArrayList<>();
        Conversation conversation = null;
        for (final ArrayList<Message> messages : presentation().messages.values()) {
            if (messages.isEmpty()) {
                continue;
            }
            conversation = (Conversation) messages.get(0).getConversation();
            final String name = getConversationName(conversation);
            SpannableString styledString;
            if (Config.HIDE_MESSAGE_TEXT_IN_NOTIFICATION) {
                int count = messages.size();
                styledString =
                        new SpannableString(
                                name
                                        + ": "
                                        + mXmppConnectionService
                                        .getResources()
                                        .getQuantityString(
                                                R.plurals.x_messages, count, count));
                styledString.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), 0);
                style.addLine(styledString);
            } else {
                styledString =
                        new SpannableString(
                                name
                                        + ": "
                                        + UIHelper.getMessagePreview(
                                        mXmppConnectionService, messages.get(0))
                                        .first);
                styledString.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), 0);
                style.addLine(styledString);
            }
            names.add(name);
        }
        final String contentTitle =
                mXmppConnectionService
                        .getResources()
                        .getQuantityString(
                                R.plurals.x_unread_conversations,
                                presentation().messages.size(),
                                presentation().messages.size());
        mBuilder.setContentTitle(contentTitle);
        mBuilder.setTicker(contentTitle);
        mBuilder.setContentText(Joiner.on(", ").join(names));
        mBuilder.setStyle(style);
        if (conversation != null) {
            mBuilder.setContentIntent(createContentIntent(conversation));
        }
        mBuilder.setGroupSummary(true);
        mBuilder.setGroup(MESSAGES_GROUP);
        mBuilder.setDeleteIntent(createDeleteIntent(null));
        mBuilder.setSmallIcon(R.drawable.ic_app_icon_notification);
        return mBuilder;
    }

    private Builder buildSingleConversations(
            final ArrayList<Message> messages, final boolean notify) {
        return buildSingleConversations(messages, notify,
                notify ? MESSAGES_NOTIFICATION_CHANNEL : "silent_messages");
    }

    private Builder buildSingleConversations(
            final ArrayList<Message> messages, final boolean notify, final String channel) {
        final Builder notificationBuilder =
                new NotificationCompat.Builder(mXmppConnectionService, channel);
        if (messages.isEmpty()) {
            return notificationBuilder;
        }
        final Conversation conversation = (Conversation) messages.get(0).getConversation();
        notificationBuilder.setLargeIcon(
                mXmppConnectionService
                        .getAvatarService()
                        .get(
                                conversation,
                                AvatarService.getSystemUiAvatarSize(mXmppConnectionService)));
        notificationBuilder.setContentTitle(getConversationName(conversation));
        if (Config.HIDE_MESSAGE_TEXT_IN_NOTIFICATION) {
            int count = messages.size();
            notificationBuilder.setContentText(
                    mXmppConnectionService
                            .getResources()
                            .getQuantityString(R.plurals.x_messages, count, count));
        } else {
            final Message message;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P
                    && (message = getImage(messages)) != null) {
                modifyForImage(notificationBuilder, message, messages);
            } else {
                modifyForTextOnly(notificationBuilder, messages);
            }
            RemoteInput remoteInput =
                    new RemoteInput.Builder("text_reply")
                            .setLabel(UIHelper.getMessageHint(mXmppConnectionService, conversation))
                            .build();
            PendingIntent markAsReadPendingIntent = createReadPendingIntent(conversation);
            NotificationCompat.Action markReadAction =
                    new NotificationCompat.Action.Builder(
                                    R.drawable.ic_mark_chat_read_24dp,
                                    mXmppConnectionService.getString(R.string.mark_as_read),
                                    markAsReadPendingIntent)
                            .setSemanticAction(
                                    NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                            .setShowsUserInterface(false)
                            .build();
            final String replyLabel = mXmppConnectionService.getString(R.string.reply);
            final String lastMessageUuid = Iterables.getLast(messages).getUuid();
            final NotificationCompat.Action replyAction =
                    new NotificationCompat.Action.Builder(
                                    R.drawable.ic_send_24dp,
                                    replyLabel,
                                    createReplyIntent(conversation, lastMessageUuid, false))
                            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                            .setShowsUserInterface(false)
                            .addRemoteInput(remoteInput)
                            .build();
            final NotificationCompat.Action wearReplyAction =
                    new NotificationCompat.Action.Builder(
                                    R.drawable.ic_reply_24dp,
                                    replyLabel,
                                    createReplyIntent(conversation, lastMessageUuid, true))
                            .addRemoteInput(remoteInput)
                            .build();
            notificationBuilder.extend(
                    new NotificationCompat.WearableExtender().addAction(wearReplyAction));
            int addedActionsCount = 1;
            notificationBuilder.addAction(markReadAction);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                notificationBuilder.addAction(replyAction);
                ++addedActionsCount;
            }

            if (displaySnoozeAction(messages)) {
                String label = mXmppConnectionService.getString(R.string.snooze);
                PendingIntent pendingSnoozeIntent = createSnoozeIntent(conversation);
                NotificationCompat.Action snoozeAction =
                        new NotificationCompat.Action.Builder(
                                        R.drawable.ic_notifications_paused_24dp,
                                        label,
                                        pendingSnoozeIntent)
                                .build();
                notificationBuilder.addAction(snoozeAction);
                ++addedActionsCount;
            }
            if (addedActionsCount < 3) {
                final Message firstLocationMessage = getFirstLocationMessage(messages);
                if (firstLocationMessage != null) {
                    final PendingIntent pendingShowLocationIntent =
                            createShowLocationIntent(firstLocationMessage);
                    if (pendingShowLocationIntent != null) {
                        final String label =
                                mXmppConnectionService
                                        .getResources()
                                        .getString(R.string.show_location);
                        NotificationCompat.Action locationAction =
                                new NotificationCompat.Action.Builder(
                                                R.drawable.ic_location_pin_24dp,
                                                label,
                                                pendingShowLocationIntent)
                                        .build();
                        notificationBuilder.addAction(locationAction);
                        ++addedActionsCount;
                    }
                }
            }
            if (addedActionsCount < 3) {
                Message firstDownloadableMessage = getFirstDownloadableMessage(messages);
                if (firstDownloadableMessage != null) {
                    String label =
                            mXmppConnectionService
                                    .getResources()
                                    .getString(
                                            R.string.download_x_file,
                                            UIHelper.getFileDescriptionString(
                                                    mXmppConnectionService,
                                                    firstDownloadableMessage));
                    PendingIntent pendingDownloadIntent =
                            createDownloadIntent(firstDownloadableMessage);
                    NotificationCompat.Action downloadAction =
                            new NotificationCompat.Action.Builder(
                                            R.drawable.ic_download_24dp,
                                            label,
                                            pendingDownloadIntent)
                                    .build();
                    notificationBuilder.addAction(downloadAction);
                    ++addedActionsCount;
                }
            }
        }
        final ShortcutInfoCompat info;
        if (conversation.getMode() == Conversation.MODE_SINGLE) {
            final Contact contact = conversation.getContact();
            final Uri systemAccount = contact.getSystemAccount();
            if (systemAccount != null) {
                notificationBuilder.addPerson(systemAccount.toString());
            }
            info =
                    mXmppConnectionService
                            .getShortcutService()
                            .getShortcutInfo(contact, conversation.getUuid());
        } else {
            info =
                    mXmppConnectionService
                            .getShortcutService()
                            .getShortcutInfo(conversation.getMucOptions(), conversation.getNextCounterpart());
        }
        notificationBuilder.setWhen(conversation.getLatestVisibleMessage().getTimeSent());
        notificationBuilder.setSmallIcon(R.drawable.ic_app_icon_notification);
        notificationBuilder.setDeleteIntent(createDeleteIntent(conversation));
        notificationBuilder.setContentIntent(createContentIntent(conversation));
        if (channel.equals(MESSAGES_NOTIFICATION_CHANNEL)) {
            // when do not want 'customized' notifications for silent notifications in their
            // respective channels
            notificationBuilder.setShortcutInfo(info);
            if (Build.VERSION.SDK_INT >= 30) {
                mXmppConnectionService
                        .getSystemService(ShortcutManager.class)
                        .pushDynamicShortcut(info.toShortcutInfo());
            }
        }
        return notificationBuilder;
    }

    private void modifyForImage(
            final Builder builder, final Message message, final ArrayList<Message> messages) {
        if (!allowLegacyNotificationMedia(message)) {
            modifyForTextOnly(builder, messages);
            return;
        }
        try {
            final Bitmap bitmap =
                    mXmppConnectionService
                            .getFileBackend()
                            .getThumbnail(message, getPixel(288), false);
            final ArrayList<Message> tmp = new ArrayList<>();
            for (final Message msg : messages) {
                if (msg.getType() == Message.TYPE_TEXT && msg.getTransferable() == null) {
                    tmp.add(msg);
                }
            }
            final BigPictureStyle bigPictureStyle = new NotificationCompat.BigPictureStyle();
            bigPictureStyle.bigPicture(bitmap);
            if (tmp.isEmpty()) {
                final String description =
                        UIHelper.getFileDescriptionString(mXmppConnectionService, message);
                builder.setContentText(description);
                builder.setTicker(description);
            } else {
                final CharSequence text = getMergedBodies(tmp);
                bigPictureStyle.setSummaryText(text);
                builder.setContentText(text);
                builder.setTicker(text);
            }
            builder.setStyle(bigPictureStyle);
        } catch (final IOException e) {
            modifyForTextOnly(builder, messages);
        }
    }

    private Person getPerson(Message message) {
        final Contact contact = message.getContact();
        final Person.Builder builder = new Person.Builder();
        if (contact != null) {
            builder.setName(contact.getDisplayName());
            final Uri uri = contact.getSystemAccount();
            if (uri != null) {
                builder.setUri(uri.toString());
            }
        } else {
            builder.setName(UIHelper.getMessageDisplayName(message));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIcon(
                    IconCompat.createWithBitmap(
                            mXmppConnectionService
                                    .getAvatarService()
                                    .get(
                                            message,
                                            AvatarService.getSystemUiAvatarSize(
                                                    mXmppConnectionService),
                                            false)));
        }
        return builder.build();
    }

    private void modifyForTextOnly(final Builder builder, final ArrayList<Message> messages) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            final Conversation conversation = (Conversation) messages.get(0).getConversation();
            final Person.Builder meBuilder =
                    new Person.Builder().setName(mXmppConnectionService.getString(R.string.me));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                meBuilder.setIcon(
                        IconCompat.createWithBitmap(
                                mXmppConnectionService
                                        .getAvatarService()
                                        .get(
                                                conversation.getAccount(),
                                                AvatarService.getSystemUiAvatarSize(
                                                        mXmppConnectionService))));
            }
            final Person me = meBuilder.build();
            NotificationCompat.MessagingStyle messagingStyle =
                    new NotificationCompat.MessagingStyle(me);
            final boolean multiple = conversation.getMode() == Conversation.MODE_MULTI;
            if (multiple) {
                messagingStyle.setConversationTitle(getConversationName(conversation));
            }
            for (Message message : messages) {
                final Person sender =
                        message.getStatus() == Message.STATUS_RECEIVED ? getPerson(message) : null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        && isImageMessage(message)
                        && allowLegacyNotificationMedia(message)) {
                    final Uri dataUri =
                            FileBackend.getMediaUri(
                                    mXmppConnectionService,
                                    mXmppConnectionService.getFileBackend().getFile(message));
                    NotificationCompat.MessagingStyle.Message imageMessage =
                            new NotificationCompat.MessagingStyle.Message(
                                    UIHelper.getMessagePreview(mXmppConnectionService, message)
                                            .first,
                                    message.getTimeSent(),
                                    sender);
                    if (dataUri != null) {
                        imageMessage.setData(message.getMimeType(), dataUri);
                    }
                    messagingStyle.addMessage(imageMessage);
                } else {
                    messagingStyle.addMessage(
                            UIHelper.getMessagePreview(mXmppConnectionService, message).first,
                            message.getTimeSent(),
                            sender);
                }
            }
            messagingStyle.setGroupConversation(multiple);
            builder.setStyle(messagingStyle);
        } else {
            if (messages.get(0).getConversation().getMode() == Conversation.MODE_SINGLE) {
                builder.setStyle(
                        new NotificationCompat.BigTextStyle().bigText(getMergedBodies(messages)));
                final CharSequence preview =
                        UIHelper.getMessagePreview(
                                mXmppConnectionService, messages.get(messages.size() - 1))
                                .first;
                builder.setContentText(preview);
                builder.setTicker(preview);
                builder.setNumber(messages.size());
            } else {
                final NotificationCompat.InboxStyle style = new NotificationCompat.InboxStyle();
                SpannableString styledString;
                for (Message message : messages) {
                    final String name = UIHelper.getMessageDisplayName(message);
                    final CharSequence preview =
                            UIHelper.getMessagePreview(mXmppConnectionService, message).first;
                    final SpannableStringBuilder line =
                            new SpannableStringBuilder(name).append(": ").append(preview);
                    line.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), 0);
                    style.addLine(line);
                }
                builder.setStyle(style);
                int count = messages.size();
                if (count == 1) {
                    final Message message = messages.get(0);
                    final String name = UIHelper.getMessageDisplayName(message);
                    final CharSequence preview =
                            UIHelper.getMessagePreview(mXmppConnectionService, message).first;
                    final SpannableStringBuilder line =
                            new SpannableStringBuilder(name).append(": ").append(preview);
                    line.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), 0);
                    builder.setContentText(line);
                    builder.setTicker(line);
                } else {
                    final String text =
                            mXmppConnectionService
                                    .getResources()
                                    .getQuantityString(R.plurals.x_messages, count, count);
                    builder.setContentText(text);
                    builder.setTicker(text);
                }
            }
        }
    }

    private Message getImage(final Iterable<Message> messages) {
        Message image = null;
        for (final Message message : messages) {
            if (message.getStatus() != Message.STATUS_RECEIVED) {
                return null;
            }
            if (isImageMessage(message)) {
                image = message;
            }
        }
        return image;
    }

    private Message getFirstDownloadableMessage(final Iterable<Message> messages) {
        for (final Message message : messages) {
            if (message.getTransferable() != null
                    || (message.getType() == Message.TYPE_TEXT && message.treatAsDownloadable())) {
                return message;
            }
        }
        return null;
    }

    private Message getFirstLocationMessage(final Iterable<Message> messages) {
        for (final Message message : messages) {
            if (message.isGeoUri()) {
                return message;
            }
        }
        return null;
    }

    private CharSequence getMergedBodies(final ArrayList<Message> messages) {
        final StringBuilder text = new StringBuilder();
        for (Message message : messages) {
            if (text.length() != 0) {
                text.append("\n");
            }
            text.append(UIHelper.getMessagePreview(mXmppConnectionService, message).first);
        }
        return text.toString();
    }

    private PendingIntent createShowLocationIntent(final Message message) {
        Iterable<Intent> intents =
                GeoHelper.createGeoIntentsFromMessage(mXmppConnectionService, message);
        for (final Intent intent : intents) {
            if (intent.resolveActivity(mXmppConnectionService.getPackageManager()) != null) {
                return PendingIntent.getActivity(
                        mXmppConnectionService,
                        generateRequestCode(message.getConversation(), 18),
                        intent,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            }
        }
        return null;
    }

    private PendingIntent createContentIntent(
            final String conversationUuid, final String downloadMessageUuid) {
        final Intent viewConversationIntent =
                new Intent(mXmppConnectionService, ConversationsActivity.class);
        viewConversationIntent.setAction(ConversationsActivity.ACTION_VIEW_CONVERSATION);
        viewConversationIntent.putExtra(ConversationsActivity.EXTRA_CONVERSATION, conversationUuid);
        if (downloadMessageUuid != null) {
            viewConversationIntent.putExtra(
                    ConversationsActivity.EXTRA_DOWNLOAD_UUID, downloadMessageUuid);
            return PendingIntent.getActivity(
                    mXmppConnectionService,
                    generateRequestCode(conversationUuid, 8),
                    viewConversationIntent,
                    s()
                            ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                            : PendingIntent.FLAG_UPDATE_CURRENT);
        } else {
            return PendingIntent.getActivity(
                    mXmppConnectionService,
                    generateRequestCode(conversationUuid, 10),
                    viewConversationIntent,
                    s()
                            ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                            : PendingIntent.FLAG_UPDATE_CURRENT);
        }
    }

    private int generateRequestCode(String uuid, int actionId) {
        return (actionId * NOTIFICATION_ID_MULTIPLIER)
                + (uuid.hashCode() % NOTIFICATION_ID_MULTIPLIER);
    }

    private int generateRequestCode(Conversational conversation, int actionId) {
        return generateRequestCode(conversation.getUuid(), actionId);
    }

    private PendingIntent createDownloadIntent(final Message message) {
        return createContentIntent(message.getConversationUuid(), message.getUuid());
    }

    private PendingIntent createContentIntent(final Conversational conversation) {
        return createContentIntent(conversation.getUuid(), null);
    }

    private PendingIntent createDeleteIntent(final Conversation conversation) {
        final Intent intent = new Intent(mXmppConnectionService, XmppConnectionService.class);
        intent.setAction(XmppConnectionService.ACTION_CLEAR_MESSAGE_NOTIFICATION);
        if (conversation != null) {
            intent.putExtra("uuid", conversation.getUuid());
            return PendingIntent.getService(
                    mXmppConnectionService,
                    generateRequestCode(conversation, 20),
                    intent,
                    s()
                            ? PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                            : PendingIntent.FLAG_UPDATE_CURRENT);
        }
        return PendingIntent.getService(
                mXmppConnectionService,
                0,
                intent,
                s()
                        ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent createMissedCallsDeleteIntent(final Conversational conversation) {
        final Intent intent = new Intent(mXmppConnectionService, XmppConnectionService.class);
        intent.setAction(XmppConnectionService.ACTION_CLEAR_MISSED_CALL_NOTIFICATION);
        if (conversation != null) {
            intent.putExtra("uuid", conversation.getUuid());
            return PendingIntent.getService(
                    mXmppConnectionService,
                    generateRequestCode(conversation, 21),
                    intent,
                    s()
                            ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                            : PendingIntent.FLAG_UPDATE_CURRENT);
        }
        return PendingIntent.getService(
                mXmppConnectionService,
                1,
                intent,
                s()
                        ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent createReplyIntent(
            final Conversation conversation,
            final String lastMessageUuid,
            final boolean dismissAfterReply) {
        final Intent intent = new Intent(mXmppConnectionService, XmppConnectionService.class);
        intent.setAction(XmppConnectionService.ACTION_REPLY_TO_CONVERSATION);
        intent.putExtra("uuid", conversation.getUuid());
        intent.putExtra("dismiss_notification", dismissAfterReply);
        intent.putExtra("last_message_uuid", lastMessageUuid);
        final int id = generateRequestCode(conversation, dismissAfterReply ? 12 : 14);
        return PendingIntent.getService(
                mXmppConnectionService,
                id,
                intent,
                s()
                        ? PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent createReadPendingIntent(Conversation conversation) {
        final Intent intent = new Intent(mXmppConnectionService, XmppConnectionService.class);
        intent.setAction(XmppConnectionService.ACTION_MARK_AS_READ);
        intent.putExtra("uuid", conversation.getUuid());
        intent.setPackage(mXmppConnectionService.getPackageName());
        return PendingIntent.getService(
                mXmppConnectionService,
                generateRequestCode(conversation, 16),
                intent,
                s()
                        ? PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent createCallAction(String sessionId, final String action, int requestCode) {
        return pendingServiceIntent(
                mXmppConnectionService,
                action,
                requestCode,
                ImmutableMap.of(RtpSessionActivity.EXTRA_SESSION_ID, sessionId));
    }

    private PendingIntent createSnoozeIntent(final Conversation conversation) {
        return pendingServiceIntent(
                mXmppConnectionService,
                XmppConnectionService.ACTION_SNOOZE,
                generateRequestCode(conversation, 22),
                ImmutableMap.of("uuid", conversation.getUuid()));
    }

    private static PendingIntent pendingServiceIntent(
            final Context context, final String action, final int requestCode) {
        return pendingServiceIntent(context, action, requestCode, ImmutableMap.of());
    }

    private static PendingIntent pendingServiceIntent(
            final Context context,
            final String action,
            final int requestCode,
            final Map<String, String> extras) {
        final Intent intent = new Intent(context, XmppConnectionService.class);
        intent.setAction(action);
        for (final Map.Entry<String, String> entry : extras.entrySet()) {
            intent.putExtra(entry.getKey(), entry.getValue());
        }
        return PendingIntent.getService(
                context,
                requestCode,
                intent,
                s()
                        ? PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private boolean wasHighlightedOrPrivate(final Message message) {
        if (message.getConversation() instanceof Conversation conversation) {
            final String nick = conversation.getMucOptions().getActualNick();
            final Pattern highlight = generateNickHighlightPattern(nick);
            if (message.getBody() == null || nick == null) {
                return false;
            }
            final Matcher m = highlight.matcher(message.getBody());
            return (m.find() || message.isPrivateMessage());
        } else {
            return false;
        }
    }

    public void setOpenConversation(final Conversation conversation) {
        this.mOpenConversation = conversation;
    }

    public void setIsInForeground(final boolean foreground) {
        this.mIsInForeground = foreground;
    }

    private int getPixel(final int dp) {
        final DisplayMetrics metrics = mXmppConnectionService.getResources().getDisplayMetrics();
        return ((int) (dp * metrics.density));
    }

    private void markLastNotification() {
        this.mLastNotification = SystemClock.elapsedRealtime();
    }

    private boolean inMiniGracePeriod(final Account account) {
        final int miniGrace =
                account.getStatus() == Account.State.ONLINE
                        ? Config.MINI_GRACE_PERIOD
                        : Config.MINI_GRACE_PERIOD * 2;
        return SystemClock.elapsedRealtime() < (this.mLastNotification + miniGrace);
    }

    Notification createForegroundNotification() {
        final Notification.Builder mBuilder = new Notification.Builder(mXmppConnectionService);
        mBuilder.setContentTitle(mXmppConnectionService.getString(R.string.app_name));
        final List<Account> accounts = mXmppConnectionService.getAccounts();
        final int enabled;
        final int connected;
        final Account singleEnabledAccount;
        if (accounts == null) {
            enabled = 0;
            connected = 0;
            singleEnabledAccount = null;
        } else {
            int enabledCount = 0;
            int connectedCount = 0;
            Account enabledAccount = null;
            for (final Account account : accounts) {
                if (account.isEnabled()) {
                    enabledCount++;
                    enabledAccount = account;
                }
                if (account.isOnlineAndConnected()) {
                    connectedCount++;
                }
            }
            enabled = enabledCount;
            connected = connectedCount;
            singleEnabledAccount = enabledCount == 1 ? enabledAccount : null;
        }
        if (singleEnabledAccount != null) {
            mBuilder.setContentText(
                    mXmppConnectionService.getString(
                            singleEnabledAccount.getStatus().getReadableId()));
        } else {
            mBuilder.setContentText(
                    mXmppConnectionService.getString(
                            R.string.connected_accounts, connected, enabled));
        }
        final PendingIntent openIntent = createOpenConversationsIntent();
        if (openIntent != null) {
            mBuilder.setContentIntent(openIntent);
        }
        mBuilder.setWhen(0)
                .setPriority(Notification.PRIORITY_MIN)
                .setSmallIcon(
                        connected > 0
                                ? R.drawable.ic_link_24dp
                                : R.drawable.ic_link_off_24dp)
                .setLocalOnly(true);

        if (Compatibility.runsTwentySix()) {
            mBuilder.setChannelId("foreground");
            mBuilder.addAction(
                    R.drawable.ic_logout_white_24dp,
                    mXmppConnectionService.getString(R.string.log_out),
                    pendingServiceIntent(
                            mXmppConnectionService,
                            XmppConnectionService.ACTION_TEMPORARILY_DISABLE,
                            87));
            mBuilder.addAction(
                    R.drawable.ic_notifications_off_24dp,
                    mXmppConnectionService.getString(R.string.hide_notification),
                    pendingNotificationSettingsIntent(mXmppConnectionService));
        }

        return mBuilder.build();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private static PendingIntent pendingNotificationSettingsIntent(final Context context) {
        final Intent intent = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
        intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
        intent.putExtra(Settings.EXTRA_CHANNEL_ID, "foreground");
        return PendingIntent.getActivity(
                context,
                89,
                intent,
                s()
                        ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent createOpenConversationsIntent() {
        try {
            return PendingIntent.getActivity(
                    mXmppConnectionService,
                    0,
                    new Intent(mXmppConnectionService, ConversationsActivity.class),
                    s()
                            ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                            : PendingIntent.FLAG_UPDATE_CURRENT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    void updateErrorNotification() {
        if (Config.SUPPRESS_ERROR_NOTIFICATION) {
            cancel(ERROR_NOTIFICATION_ID);
            return;
        }
        final boolean showAllErrors = QuickConversationsService.isConversations();
        final List<Account> errors = new ArrayList<>();
        boolean torNotAvailable = false;
        for (final Account account : mXmppConnectionService.getAccounts()) {
            if (account.hasErrorStatus()
                    && account.showErrorNotification()
                    && (showAllErrors
                    || account.getLastErrorStatus() == Account.State.UNAUTHORIZED)) {
                errors.add(account);
                torNotAvailable |= account.getStatus() == Account.State.TOR_NOT_AVAILABLE;
            }
        }
        if (mXmppConnectionService.foregroundNotificationNeedsUpdatingWhenErrorStateChanges()) {
            try {
                notify(FOREGROUND_NOTIFICATION_ID, createForegroundNotification());
            } catch (final RuntimeException e) {
                Log.d(
                        Config.LOGTAG,
                        "not refreshing foreground service notification because service has died",
                        e);
            }
        }
        final Notification.Builder mBuilder = new Notification.Builder(mXmppConnectionService);
        if (errors.isEmpty()) {
            cancel(ERROR_NOTIFICATION_ID);
            return;
        } else if (errors.size() == 1) {
            mBuilder.setContentTitle(
                    mXmppConnectionService.getString(R.string.problem_connecting_to_account));
            mBuilder.setContentText(errors.get(0).getJid().asBareJid().toString());
        } else {
            mBuilder.setContentTitle(
                    mXmppConnectionService.getString(R.string.problem_connecting_to_accounts));
            mBuilder.setContentText(mXmppConnectionService.getString(R.string.touch_to_fix));
        }
        try {
            mBuilder.addAction(
                    R.drawable.ic_autorenew_24dp,
                    mXmppConnectionService.getString(R.string.try_again),
                    pendingServiceIntent(
                            mXmppConnectionService, XmppConnectionService.ACTION_TRY_AGAIN, 45));
            mBuilder.setDeleteIntent(
                    pendingServiceIntent(
                            mXmppConnectionService,
                            XmppConnectionService.ACTION_DISMISS_ERROR_NOTIFICATIONS,
                            69));
        } catch (final RuntimeException e) {
            Log.d(
                    Config.LOGTAG,
                    "not including some actions in error notification because service has died",
                    e);
        }
        if (torNotAvailable) {
            if (TorServiceUtils.isOrbotInstalled(mXmppConnectionService)) {
                mBuilder.addAction(
                        R.drawable.ic_play_circle_24dp,
                        mXmppConnectionService.getString(R.string.start_orbot),
                        PendingIntent.getActivity(
                                mXmppConnectionService,
                                147,
                                TorServiceUtils.LAUNCH_INTENT,
                                s()
                                        ? PendingIntent.FLAG_IMMUTABLE
                                        | PendingIntent.FLAG_UPDATE_CURRENT
                                        : PendingIntent.FLAG_UPDATE_CURRENT));
            } else {
                mBuilder.addAction(
                        R.drawable.ic_download_24dp,
                        mXmppConnectionService.getString(R.string.install_orbot),
                        PendingIntent.getActivity(
                                mXmppConnectionService,
                                146,
                                TorServiceUtils.INSTALL_INTENT,
                                s()
                                        ? PendingIntent.FLAG_IMMUTABLE
                                        | PendingIntent.FLAG_UPDATE_CURRENT
                                        : PendingIntent.FLAG_UPDATE_CURRENT));
            }
        }
        mBuilder.setVisibility(Notification.VISIBILITY_PRIVATE);
        mBuilder.setSmallIcon(R.drawable.ic_warning_24dp);
        mBuilder.setLocalOnly(true);
        mBuilder.setPriority(Notification.PRIORITY_LOW);
        final Intent intent;
        if (AccountUtils.MANAGE_ACCOUNT_ACTIVITY != null) {
            intent = new Intent(mXmppConnectionService, AccountUtils.MANAGE_ACCOUNT_ACTIVITY);
        } else {
            intent = new Intent(mXmppConnectionService, EditAccountActivity.class);
            intent.putExtra("jid", errors.get(0).getJid().asBareJid().toString());
            intent.putExtra(EditAccountActivity.EXTRA_OPENED_FROM_NOTIFICATION, true);
        }
        mBuilder.setContentIntent(
                PendingIntent.getActivity(
                        mXmppConnectionService,
                        145,
                        intent,
                        s()
                                ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                                : PendingIntent.FLAG_UPDATE_CURRENT));
        if (Compatibility.runsTwentySix()) {
            mBuilder.setChannelId("error");
        }
        notify(ERROR_NOTIFICATION_ID, mBuilder.build());
    }

    void updateFileAddingNotification(final int current, final Message message) {

        final Notification notification = videoTranscoding(current, message);
        notify(ONGOING_VIDEO_TRANSCODING_NOTIFICATION_ID, notification);
    }

    private Notification videoTranscoding(final int current, @Nullable final Message message) {
        final Notification.Builder builder = new Notification.Builder(mXmppConnectionService);
        builder.setContentTitle(mXmppConnectionService.getString(R.string.transcoding_video));
        if (current >= 0) {
            builder.setProgress(100, current, false);
        } else {
            builder.setProgress(100, 0, true);
        }
        builder.setSmallIcon(R.drawable.ic_hourglass_top_24dp);
        if (message != null) {
            builder.setContentIntent(createContentIntent(message.getConversation()));
        }
        builder.setOngoing(true);
        if (Compatibility.runsTwentySix()) {
            builder.setChannelId("compression");
        }
        return builder.build();
    }

    public Notification getIndeterminateVideoTranscoding() {
        return videoTranscoding(-1, null);
    }

    void notify(final String tag, final int id, final Notification notification) {
        final long postingGeneration = presentation().generation;
        if (id == NOTIFICATION_ID && !currentPresentation()) {
            PushDeliveryDiagnostics.record(mXmppConnectionService,PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,
                    PushDeliveryDiagnostics.Reason.PRESENTATION);
            return;
        }
        if (ActivityCompat.checkSelfPermission(
                        mXmppConnectionService, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,PushDeliveryDiagnostics.Reason.PERMISSION);
            return;
        }
        final var notificationManager =
                mXmppConnectionService.getSystemService(NotificationManager.class);
        try {
            notificationManager.notify(tag, id, notification);
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_PUBLISHED,PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED);
            if (id == NOTIFICATION_ID) POSTED_MESSAGE_OWNERS.put(tag == null ? "" : tag, new PostedMessageOwner(postingGeneration));
        } catch (final RuntimeException e) {
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,PushDeliveryDiagnostics.Reason.ANDROID_RESTRICTION);
            Log.d(Config.LOGTAG, "unable to make notification", e);
        }
    }

    public void notify(final int id, final Notification notification) {
        final long postingGeneration = presentation().generation;
        if (id == NOTIFICATION_ID && !currentPresentation()) {
            PushDeliveryDiagnostics.record(mXmppConnectionService,PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,
                    PushDeliveryDiagnostics.Reason.PRESENTATION);
            return;
        }
        if (ActivityCompat.checkSelfPermission(
                        mXmppConnectionService, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,PushDeliveryDiagnostics.Reason.PERMISSION);
            return;
        }
        final var notificationManager =
                mXmppConnectionService.getSystemService(NotificationManager.class);
        try {
            notificationManager.notify(id, notification);
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_PUBLISHED,PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED);
            if (id == NOTIFICATION_ID) POSTED_MESSAGE_OWNERS.put("", new PostedMessageOwner(postingGeneration));
        } catch (final RuntimeException e) {
            if (id == NOTIFICATION_ID) PushDeliveryDiagnostics.record(mXmppConnectionService,
                    PushDeliveryDiagnostics.Event.NOTIFICATION_SUPPRESSED,PushDeliveryDiagnostics.Reason.ANDROID_RESTRICTION);
            Log.d(Config.LOGTAG, "unable to make notification", e);
        }
    }

    private void cancelMessageNotification(final String tag) {
        final long generation = presentation().generation;
        final String key = tag == null ? "" : tag;
        final PostedMessageOwner expected = POSTED_MESSAGE_OWNERS.get(key);
        executeMessagePublication(() -> {
            final PostedMessageOwner owner = POSTED_MESSAGE_OWNERS.get(key);
            if (expected == null) {
                // Android may retain this tag/id across process death; the in-memory lease map
                // cannot prove absence. A new post in this lane registers an owner before the
                // next task runs, and a retired generation cannot cancel an unowned replacement.
                if (owner == null && !disposed && notificationGeneration() == generation)
                    cancelMessageInAndroid(tag);
            } else if (owner != null && owner.generation == generation
                    && owner.revision == expected.revision && POSTED_MESSAGE_OWNERS.remove(key, owner)) {
                cancelMessageInAndroid(tag);
            }
        });
    }

    public void cancel(final int id) {
        if (id == NOTIFICATION_ID) {
            cancelMessageNotification(null);
            return;
        }
        final NotificationManagerCompat notificationManager =
                NotificationManagerCompat.from(mXmppConnectionService);
        try {
            notificationManager.cancel(id);
        } catch (RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to cancel notification", e);
        }
    }

    private void cancel(String tag, int id) {
        if (id == NOTIFICATION_ID) {
            cancelMessageNotification(tag);
            return;
        }
        final NotificationManagerCompat notificationManager =
                NotificationManagerCompat.from(mXmppConnectionService);
        try {
            notificationManager.cancel(tag, id);
        } catch (RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to cancel notification", e);
        }
    }

    private String getConversationName(Conversation c) {
        if (c.getNextCounterpart() == null) {
            return c.getName().toString();
        } else {
            return mXmppConnectionService.getResources().getString(R.string.muc_private_conversation_title, c.getNextCounterpart().getResource(), c.getName());
        }
    }

    private static class MissedCallsInfo {
        private int numberOfCalls;
        private long lastTime;

        MissedCallsInfo(final long time) {
            numberOfCalls = 1;
            lastTime = time;
        }

        public void newMissedCall(final long time) {
            ++numberOfCalls;
            lastTime = time;
        }

        public boolean removeMissedCall() {
            --numberOfCalls;
            return numberOfCalls <= 0;
        }

        public int getNumberOfCalls() {
            return numberOfCalls;
        }

        public long getLastTime() {
            return lastTime;
        }
    }
}
