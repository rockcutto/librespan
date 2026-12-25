package eu.siacs.conversations.services;

import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage;
import eu.siacs.conversations.storage.secure.IncomingMucEditResult;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;

import static eu.siacs.conversations.utils.Compatibility.s;
import static eu.siacs.conversations.utils.Random.SECURE_RANDOM;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.PowerManager.WakeLock;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.provider.ContactsContract;
import android.security.KeyChain;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.Pair;
import androidx.annotation.BoolRes;
import androidx.annotation.IntegerRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;
import com.google.common.base.Objects;
import com.google.common.base.Optional;
import com.google.common.base.Strings;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import eu.siacs.conversations.AppSettings;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.storage.secure.ScsTextDiagnosticsRuntime;
import eu.siacs.conversations.Conversations;
import eu.siacs.conversations.R;
import eu.siacs.conversations.android.JabberIdContact;
import eu.siacs.conversations.crypto.OmemoSetting;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlMessage;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Blockable;
import eu.siacs.conversations.entities.Bookmark;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.MamArchiveSegment;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.DownloadableFile;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.OwnEditOpening;
import eu.siacs.conversations.persistance.LocalRevisionReplay;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import im.conversations.android.xmpp.model.unique.OriginId;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.entities.MucOptions.OnRenameListener;
import eu.siacs.conversations.entities.Presence;
import eu.siacs.conversations.entities.PresenceTemplate;
import eu.siacs.conversations.entities.Reaction;
import eu.siacs.conversations.entities.Roster;
import eu.siacs.conversations.entities.ServiceDiscoveryResult;
import eu.siacs.conversations.entities.media.MediaCaptionResolver;
import eu.siacs.conversations.generator.AbstractGenerator;
import eu.siacs.conversations.generator.IqGenerator;
import eu.siacs.conversations.generator.MessageGenerator;
import eu.siacs.conversations.generator.PresenceGenerator;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.parser.AbstractParser;
import eu.siacs.conversations.parser.IqParser;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.persistance.DatabaseBackendProvider;
import eu.siacs.conversations.persistance.FileBackend;
import eu.siacs.conversations.persistance.FilePathInfo;
import eu.siacs.conversations.persistance.LocalAccountDataSnapshot;
import eu.siacs.conversations.persistance.MamCorrectionObligation;
import eu.siacs.conversations.persistance.UnifiedPushDatabase;
import eu.siacs.conversations.receiver.SystemEventReceiver;
import eu.siacs.conversations.security.cryptolock.InactiveDeviceActivationRecoveryCoordinatorV1;
import eu.siacs.conversations.security.cryptolock.InactiveDeviceDeactivationRecoveryCoordinatorV1;
import eu.siacs.conversations.security.cryptolock.InactiveDevicePrivacyRuntimeV1;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionStateV1;
import eu.siacs.conversations.services.media.OutgoingMediaCaptionCoordinator;
import eu.siacs.conversations.storage.secure.AccountSecretConnectionPolicyV1;
import eu.siacs.conversations.storage.secure.AccountSecretMigrationCoordinatorV1;
import eu.siacs.conversations.storage.secure.AccountSecretMigrationOutcomeV1;
import eu.siacs.conversations.storage.secure.AccountSecretRetirementV1;
import eu.siacs.conversations.storage.secure.AccountSecretRuntimePersistenceV1;
import eu.siacs.conversations.storage.secure.AndroidSecureMessageMediaReadCache;
import eu.siacs.conversations.storage.secure.AndroidSecureMessageMediaSaver;
import eu.siacs.conversations.storage.secure.DatabaseSecureMessagePayloadCoordinator;
import eu.siacs.conversations.storage.secure.PersistentSecureContentKeyMaterialStore;
import eu.siacs.conversations.storage.secure.ScopedAccountSecretVaultV1;
import eu.siacs.conversations.storage.secure.SecureColdStartPerfTrace;
import eu.siacs.conversations.storage.secure.SecureContentStore;
import eu.siacs.conversations.storage.secure.SecureContentTransferGateway;
import eu.siacs.conversations.storage.secure.SecureMessageMediaCoordinator;
import eu.siacs.conversations.storage.secure.SecureMessageMediaLifecyclePolicy;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadCoordinator;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode;
import eu.siacs.conversations.storage.secure.SecureMessageRetirementBoundary;
import eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator;
import eu.siacs.conversations.storage.secure.SecureMessageSearchRepairResult;
import eu.siacs.conversations.storage.secure.SecureMessageSearchRuntime;
import eu.siacs.conversations.storage.secure.SecureMessageTextRepository;
import eu.siacs.conversations.storage.secure.SecureOutgoingAttachmentStagingRetirer;
import eu.siacs.conversations.storage.secure.SecureOutgoingTextPayloadPublisher;
import eu.siacs.conversations.storage.secure.SecureOutgoingTextPayloadReader;
import eu.siacs.conversations.storage.secure.SecureOutgoingVoiceStagingRetirer;
import eu.siacs.conversations.storage.secure.SecureTextPayload;
import eu.siacs.conversations.storage.secure.SecureTextPayloadTooLargeException;
import eu.siacs.conversations.ui.ChooseAccountForProfilePictureActivity;
import eu.siacs.conversations.ui.ConversationsActivity;
import eu.siacs.conversations.ui.RtpSessionActivity;
import eu.siacs.conversations.ui.UiCallback;
import eu.siacs.conversations.ui.attachments.AttachmentBrowserRepository;
import eu.siacs.conversations.ui.attachments.AttachmentEntry;
import eu.siacs.conversations.ui.attachments.AttachmentPage;
import eu.siacs.conversations.ui.interfaces.OnAttachmentPageLoaded;
import eu.siacs.conversations.ui.interfaces.OnAvatarPublication;
import eu.siacs.conversations.ui.interfaces.OnMediaLoaded;
import eu.siacs.conversations.ui.interfaces.OnSearchResultsAvailable;
import eu.siacs.conversations.ui.util.Attachment;
import eu.siacs.conversations.ui.util.ImageAttachmentStaging;
import eu.siacs.conversations.ui.util.ShareUtil;
import eu.siacs.conversations.ui.util.VideoAttachmentStaging;
import eu.siacs.conversations.utils.Compatibility;
import eu.siacs.conversations.utils.ConversationsFileObserver;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.utils.EasyOnboardingInvite;
import eu.siacs.conversations.utils.Emoticons;
import eu.siacs.conversations.utils.MimeUtils;
import eu.siacs.conversations.utils.PhoneHelper;
import eu.siacs.conversations.utils.QuickLoader;
import eu.siacs.conversations.utils.ReplacingSerialSingleThreadExecutor;
import eu.siacs.conversations.utils.ReplacingTaskManager;
import eu.siacs.conversations.utils.Resolver;
import eu.siacs.conversations.utils.SerialSingleThreadExecutor;
import eu.siacs.conversations.utils.StringUtils;
import eu.siacs.conversations.utils.TorServiceUtils;
import eu.siacs.conversations.utils.WakeLockHelper;
import eu.siacs.conversations.utils.XmppUri;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.LocalizedContent;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MucCorrectionAuthor;
import eu.siacs.conversations.xmpp.MucModerationPolicy;
import eu.siacs.conversations.xmpp.MucModerationProtocol;
import eu.siacs.conversations.xmpp.MessageRetractionPolicy;
import eu.siacs.conversations.xmpp.OnContactStatusChanged;
import eu.siacs.conversations.xmpp.OnGatewayResult;
import eu.siacs.conversations.xmpp.OnIqPacketReceived;
import eu.siacs.conversations.xmpp.OnKeyStatusUpdated;
import eu.siacs.conversations.xmpp.OnMessageAcknowledged;
import eu.siacs.conversations.xmpp.OnStatusChanged;
import eu.siacs.conversations.xmpp.OnUpdateBlocklist;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.chatstate.ChatState;
import eu.siacs.conversations.xmpp.forms.Data;
import eu.siacs.conversations.xmpp.forms.Field;
import eu.siacs.conversations.xmpp.jid.OtrJidHelper;
import eu.siacs.conversations.xmpp.jingle.AbstractJingleConnection;
import eu.siacs.conversations.xmpp.jingle.JingleConnectionManager;
import eu.siacs.conversations.xmpp.jingle.JingleRtpConnection;
import eu.siacs.conversations.xmpp.jingle.Media;
import eu.siacs.conversations.xmpp.jingle.RtpEndUserState;
import eu.siacs.conversations.xmpp.mam.MamReference;
import eu.siacs.conversations.xmpp.pep.Avatar;
import eu.siacs.conversations.xmpp.pep.PublishOptions;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.io.File;
import java.io.IOException;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import me.leolin.shortcutbadger.ShortcutBadger;
import net.java.otr4j.session.Session;
import net.java.otr4j.session.SessionID;
import net.java.otr4j.session.SessionImpl;
import net.java.otr4j.session.SessionStatus;
import org.conscrypt.Conscrypt;
import org.jxmpp.stringprep.libidn.LibIdnXmppStringprep;

public class XmppConnectionService extends Service {

    public static final String ACTION_REPLY_TO_CONVERSATION = "reply_to_conversations";
    public static final String ACTION_MARK_AS_READ = "mark_as_read";
    public static final String ACTION_SNOOZE = "snooze";
    public static final String ACTION_CLEAR_MESSAGE_NOTIFICATION = "clear_message_notification";
    public static final String ACTION_CLEAR_MISSED_CALL_NOTIFICATION =
            "clear_missed_call_notification";
    public static final String ACTION_DISMISS_ERROR_NOTIFICATIONS = "dismiss_error";
    public static final String ACTION_TRY_AGAIN = "try_again";

    public static final String ACTION_TEMPORARILY_DISABLE = "temporarily_disable";
    public static final String ACTION_PING = "ping";
    public static final String ACTION_IDLE_PING = "idle_ping";
    public static final String ACTION_INTERNAL_PING = "internal_ping";
    public static final String ACTION_SECURE_CONTENT_UNLOCKED = "secure_content_unlocked";
    public static final String ACTION_FCM_TOKEN_REFRESH = "fcm_token_refresh";
    public static final String ACTION_FCM_MESSAGE_RECEIVED = "fcm_message_received";
    public static final String ACTION_FOSS_PUSH_ENDPOINT = "foss_push_endpoint";
    public static final String ACTION_FOSS_PUSH_FAILED = "foss_push_failed";
    public static final String ACTION_FOSS_PUSH_DRAIN = "foss_push_drain";
    public static final String ACTION_FOSS_PUSH_RENEW = "foss_push_renew";
    public static final String ACTION_FOSS_PUSH_AUTO_RETRY = "foss_push_auto_retry";
    public static final String ACTION_FOSS_PUSH_UNREGISTERED = "foss_push_unregistered";
    public static final String ACTION_FOSS_PUSH_REVOKED = "foss_push_revoked";
    public static final String ACTION_FOSS_PUSH_UNAVAILABLE = "foss_push_unavailable";
    public static final String ACTION_FOSS_PUSH_WAKE = "foss_push_wake";
    public static final String ACTION_DISMISS_CALL = "dismiss_call";
    public static final String ACTION_END_CALL = "end_call";
    public static final String ACTION_PROVISION_ACCOUNT = "provision_account";
    public static final String ACTION_CALL_INTEGRATION_SERVICE_STARTED =
            "call_integration_service_started";
    private static final String ACTION_POST_CONNECTIVITY_CHANGE =
            "eu.siacs.conversations.POST_CONNECTIVITY_CHANGE";
    public static final String ACTION_RENEW_UNIFIED_PUSH_ENDPOINTS =
            "eu.siacs.conversations.UNIFIED_PUSH_RENEW";
    public static final String ACTION_QUICK_LOG = "eu.siacs.conversations.QUICK_LOG";

    private static final String SETTING_LAST_ACTIVITY_TS = "last_activity_timestamp";
    private static final String MUC_EXPLICIT_LEAVE_PREF_PREFIX = "muc_explicit_leave_v1:";
    private static final String MUC_FORGOTTEN_PREF_PREFIX = "muc_forgotten_v1:";
    private static final long SECURE_SEARCH_REPAIR_STARTUP_GRACE_MS = 30_000L;

    public final CountDownLatch restoredFromDatabaseLatch = new CountDownLatch(1);
    private static final Executor FILE_OBSERVER_EXECUTOR = Executors.newSingleThreadExecutor();
    public static final Executor FILE_ATTACHMENT_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Executor COPY_TO_DOWNLOAD_EXECUTOR = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService internalPingExecutor =
            Executors.newSingleThreadScheduledExecutor();
    private final Object serviceWorkAdmission = new Object();

    private final AtomicReference<Network> mActiveNetwork = new AtomicReference<>();
    private final AtomicReference<Network> mRecoveredNetwork = new AtomicReference<>();
    private final AtomicLong mNetworkTransitionGeneration = new AtomicLong(0L);
    private final AtomicLong mNetworkLossGraceUntil = new AtomicLong(0L);
    private final ConnectivityManager.NetworkCallback mNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull final Network network) {
                    handleActiveNetworkChange(network, "available");
                }

                @Override
                public void onLost(@NonNull final Network network) {
                    if (Objects.equal(mActiveNetwork.get(), network)) {
                        handleActiveNetworkChange(null, "lost");
                    }
                }

                @Override
                public void onCapabilitiesChanged(
                        @NonNull final Network network,
                        @NonNull final NetworkCapabilities capabilities) {
                    if (Objects.equal(mActiveNetwork.get(), network)
                            && capabilities.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            && capabilities.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            && !Objects.equal(mRecoveredNetwork.get(), network)) {
                        handleValidatedActiveNetwork(network);
                    }
                }

                @Override
                public void onLinkPropertiesChanged(
                        @NonNull final Network network,
                        @NonNull final LinkProperties linkProperties) {
                    if (Objects.equal(mActiveNetwork.get(), network)) {
                        Resolver.clearCache();
                    }
                }
            };
    private static final SerialSingleThreadExecutor VIDEO_COMPRESSION_EXECUTOR =
            new SerialSingleThreadExecutor("VideoCompression");
    private final SerialSingleThreadExecutor mDatabaseWriterExecutor =
            new SerialSingleThreadExecutor("DatabaseWriter");
    private final SerialSingleThreadExecutor mDatabaseReaderExecutor =
            new SerialSingleThreadExecutor("DatabaseReader");
    private final eu.siacs.conversations.utils.OmemoUiTrustExecutor mOmemoUiTrustExecutor =
            new eu.siacs.conversations.utils.OmemoUiTrustExecutor();
    private final SerialSingleThreadExecutor mNotificationExecutor =
            new SerialSingleThreadExecutor("NotificationExecutor");
    private final ReplacingTaskManager mRosterSyncTaskManager = new ReplacingTaskManager();
    private final IBinder mBinder = new XmppConnectionBinder();
    private final List<Conversation> conversations = new CopyOnWriteArrayList<>();
    private final MucExplicitLeaveGuard mucExplicitLeaveGuard = new MucExplicitLeaveGuard();
    private final IqGenerator mIqGenerator = new IqGenerator(this);
    private final Set<String> mInProgressAvatarFetches = new HashSet<>();
    private final Set<String> mOmittedPepAvatarFetches = new HashSet<>();
    private final HashSet<Jid> mLowPingTimeoutMode = new HashSet<>();
    private final Consumer<Iq> mDefaultIqHandler =
            (packet) -> {
                if (packet.getType() != Iq.Type.RESULT) {
                    final var error = packet.getError();
                    String text = error != null ? error.findChildContent("text") : null;
                    if (text != null) {
                        Log.d(Config.LOGTAG, "received iq error: " + text);
                    }
                }
            };
    public DatabaseBackend databaseBackend;
    @Nullable private volatile SecureMessagePayloadCoordinator secureMessagePayloadCoordinator;
    @Nullable private volatile SecureMessageTextRepository secureMessageTextRepository;
    private final Executor secureTextSendExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService secureSearchRepairExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Executor secureContentMaintenanceExecutor = Executors.newSingleThreadExecutor();
    private final Set<String> secureContentAccountCleanupInProgress = ConcurrentHashMap.newKeySet();
    private final Object secureSearchRepairLock = new Object();
    // Account removal drains preparation as well. Retraction never waits for this lock.
    private final Object secureSearchRepairPreparationLock = new Object();
    private final Object secureContentMediaMutationLock = new Object();
    private final SecureSearchRepairWake secureSearchRepairWake = new SecureSearchRepairWake();
    private final Runnable secureSearchRepairAvailabilityListener = this::requestSecureSearchRepairAfterUnlock;
    private final AtomicBoolean secureContentRelationBackfillInFlight = new AtomicBoolean(false);
    private final AtomicLong secureSearchRepairAccountCursor = new AtomicLong(0L);
    private final AtomicLong messageRestoreCompletedAt = new AtomicLong(0L);
    private final AtomicLong protectedTextRehydrateCryptoEpoch = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong conversationPresentationRevision = new AtomicLong(0L);
    private final ProtectedTextRehydrateWake protectedTextConversationRehydrateWake =
            new ProtectedTextRehydrateWake();
    private static final long PROTECTED_TEXT_VISIBLE_RETRY_DELAY_MS = 750L;
    private final Set<String> protectedTextVisibleMessageRehydrateInFlight =
            ConcurrentHashMap.newKeySet();
    private final ReplacingSerialSingleThreadExecutor mContactMergerExecutor =
            new ReplacingSerialSingleThreadExecutor("ContactMerger");
    private long mLastActivity = 0;

    private final AppSettings appSettings = new AppSettings(this);
    private final FileBackend fileBackend = new FileBackend(this);
    private MemorizingTrustManager mMemorizingTrustManager;
    private final NotificationService mNotificationService = new NotificationService(this);
    private final UnifiedPushBroker unifiedPushBroker = new UnifiedPushBroker(this);
    private final ChannelDiscoveryService mChannelDiscoveryService =
            new ChannelDiscoveryService(this);
    private final ShortcutService mShortcutService = new ShortcutService(this);
    private final AtomicBoolean mInitialAddressbookSyncCompleted = new AtomicBoolean(false);
    private final AtomicBoolean mOngoingVideoTranscoding = new AtomicBoolean(false);
    private final AtomicBoolean mForceDuringOnCreate = new AtomicBoolean(false);
    private final AtomicReference<OngoingCall> ongoingCall = new AtomicReference<>();
    private final MessageGenerator mMessageGenerator = new MessageGenerator(this);
    private final Map<String, MediaSendBatch> mediaSendBatches = new ConcurrentHashMap<>();
    private final Set<String> releasedDeferredMediaCaptions = ConcurrentHashMap.newKeySet();
    private final OutgoingMediaCaptionCoordinator outgoingMediaCaptionCoordinator =
            new OutgoingMediaCaptionCoordinator();
    private final ThreadLocal<Integer> suppressedConversationUiUpdates =
            ThreadLocal.withInitial(() -> 0);
    public OnContactStatusChanged onContactStatusChanged =
            (contact, online) -> {
                final var conversation = find(contact);
                if (conversation == null) {
                    return;
                }
                if (online) {
                    conversation.endOtrIfNeeded();
                    if (contact.getPresences().size() == 1) {
                        sendUnsentMessages(conversation);
                    }
                } else {
                    // check if the resource we are haveing a conversation with is still online
                    if (conversation.hasValidOtrSession()) {
                        String otrResource =
                                conversation.getOtrSession().getSessionID().getUserID();
                        if (!(Arrays.asList(contact.getPresences().toResourceArray())
                                .contains(otrResource))) {
                            conversation.endOtrIfNeeded();
                        }
                    }
                }
            };
    private final PresenceGenerator mPresenceGenerator = new PresenceGenerator(this);
    private List<Account> accounts;
    private final JingleConnectionManager mJingleConnectionManager =
            new JingleConnectionManager(this);
    private final HttpConnectionManager mHttpConnectionManager = new HttpConnectionManager(this);
    private final AvatarService mAvatarService = new AvatarService(this);
    private final MucInvitationCoordinator mucInvitationCoordinator = new MucInvitationCoordinator(this);
    private final MucMembershipAdmission mucMembershipAdmission = new MucMembershipAdmission(this);
    private final MucBootstrapCoordinator mucBootstrapCoordinator = new MucBootstrapCoordinator(this);
    private final MessageArchiveService mMessageArchiveService = new MessageArchiveService(this);
    private PushManagementService mPushManagementService;
    private final QuickConversationsService mQuickConversationsService =
            new QuickConversationsService(this);
    private final ConversationsFileObserver fileObserver =
            new ConversationsFileObserver(
                    Environment.getExternalStorageDirectory().getAbsolutePath()) {
                @Override
                public void onEvent(final int event, final File file) {
                    markFileDeleted(file);
                }
            };
    private final OnMessageAcknowledged mOnMessageAcknowledgedListener =
            new OnMessageAcknowledged() {

                @Override
                public boolean onMessageAcknowledged(
                        final Account account, final Jid to, final String id) {
                    if (id.startsWith(JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX)) {
                        final String sessionId =
                                id.substring(
                                        JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX
                                                .length());
                        mJingleConnectionManager.updateProposedSessionDiscovered(
                                account,
                                to,
                                sessionId,
                                JingleConnectionManager.DeviceDiscoveryState
                                        .SEARCHING_ACKNOWLEDGED);
                    }

                    final Jid bare = to.asBareJid();

                    for (final Conversation conversation : getConversations()) {
                        if (conversation.getAccount() == account
                                && conversation.getJid().asBareJid().equals(bare)) {
                            final Message message = conversation.findUnsentMessageWithUuid(id);
                            if (message != null) {
                                message.setStatus(Message.STATUS_SEND);
                                message.setErrorMessage(null);
                                if (!persistManagedOriginalDelivery(message)) databaseBackend.updateMessage(message, false);
                                markTimelineChanged(message);
                                return true;
                            }
                        }
                    }
                    return false;
                }
            };

    private volatile boolean destroyed = false;

    private int unreadCount = -1;

    // Ui callback listeners
    private final Set<OnConversationUpdate> mOnConversationUpdates =
            Collections.newSetFromMap(new WeakHashMap<OnConversationUpdate, Boolean>());

    // Coalesce bursts of background-thread UI updates (e.g. a MAM page) into a single main-thread
    // dispatch. Main-thread callers keep synchronous dispatch. Counters are performance diagnostics.
    private final Handler mConversationUiHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean mConversationUiUpdatePending = new AtomicBoolean();
    private final AtomicBoolean mConversationUiCapsPending = new AtomicBoolean();
    private final AtomicLong mConversationUiUpdateCount = new AtomicLong();
    private final AtomicLong mConversationUiDispatchCount = new AtomicLong();
    private final Set<OnShowErrorToast> mOnShowErrorToasts =
            Collections.newSetFromMap(new WeakHashMap<OnShowErrorToast, Boolean>());
    private final Set<OnAccountUpdate> mOnAccountUpdates =
            Collections.newSetFromMap(new WeakHashMap<OnAccountUpdate, Boolean>());
    private final Set<OnCaptchaRequested> mOnCaptchaRequested =
            Collections.newSetFromMap(new WeakHashMap<OnCaptchaRequested, Boolean>());
    private final Set<OnRosterUpdate> mOnRosterUpdates =
            Collections.newSetFromMap(new WeakHashMap<OnRosterUpdate, Boolean>());
    private final Set<OnUpdateBlocklist> mOnUpdateBlocklist =
            Collections.newSetFromMap(new WeakHashMap<OnUpdateBlocklist, Boolean>());
    private final Set<OnMucRosterUpdate> mOnMucRosterUpdate =
            Collections.newSetFromMap(new WeakHashMap<OnMucRosterUpdate, Boolean>());
    private final Set<OnKeyStatusUpdated> mOnKeyStatusUpdated =
            Collections.newSetFromMap(new WeakHashMap<OnKeyStatusUpdated, Boolean>());
    private final Set<OnJingleRtpConnectionUpdate> onJingleRtpConnectionUpdate =
            Collections.newSetFromMap(new WeakHashMap<OnJingleRtpConnectionUpdate, Boolean>());

    private final Object LISTENER_LOCK = new Object();
    private final Conversations.UiStateListener mUiStateListener = this::onUiForegroundChanged;

    public final Set<String> FILENAMES_TO_IGNORE_DELETION = new HashSet<>();

    private final AtomicLong mLastExpiryRun = new AtomicLong(0);
    private final LruCache<Pair<String, String>, ServiceDiscoveryResult> discoCache =
            new LruCache<>(20);
    // Only joins interrupted by transport loss; key identity invalidates reset/replaced attempts.
    private final Map<MucOptions, Account> interruptedMucJoins = new HashMap<>();
    private final Map<Conversation, PendingMucCatchup> pendingMucCatchups = new HashMap<>();
    // Same lock as pendingMucCatchups. Conversation.attributes also stores the durable floor.
    private static final class FrozenMucAnchor {
        final Account account;
        final Jid room;
        final MamReference start;
        FrozenMucAnchor(Conversation conversation, MamReference start) {
            this.account = conversation.getAccount();
            this.room = conversation.getJid().asBareJid();
            this.start = start;
        }
    }
    private final Map<Conversation, FrozenMucAnchor> unfinishedMucAnchors = new HashMap<>();
    // Guarded by pendingMucCatchups. Only explicit older-history requests from an empty MUC wait.
    private final Map<Conversation, OnMoreMessagesLoaded> waitingMucHistoryPages = new HashMap<>();
    private final Map<Conversation, PendingMucCatchup> dispatchedMucCatchups = new HashMap<>();
    private final Map<Conversation, FrozenMucAnchor> pendingMucGapWrites = new java.util.concurrent.ConcurrentHashMap<>();
    private static final class PendingMucCatchup {
        final MucOptions options;
        final Account account;
        final long generation;
        final Jid room;
        final MamReference start;
        final MessageArchiveService.MucHistoryPurpose purpose;
        final MessageArchiveService.CorrectionLookupBudget correctionLookupBudget =
                new MessageArchiveService.CorrectionLookupBudget();
        boolean explicitRepair;
        private java.util.function.Consumer<HistoryActionResult> manualCompletion;
        synchronized void setManualCompletion(java.util.function.Consumer<HistoryActionResult> completion) {
            this.manualCompletion = completion;
        }
        synchronized java.util.function.Consumer<HistoryActionResult> manualCompletion() {
            return manualCompletion;
        }
        void completeManual(HistoryActionResult result) {
            final java.util.function.Consumer<HistoryActionResult> completion;
            synchronized (this) { completion = manualCompletion; manualCompletion = null; }
            if (completion != null) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> completion.accept(result));
            }
        }
        PendingMucCatchup(MucOptions options, MamReference start, MessageArchiveService.MucHistoryPurpose purpose) {
            this.options = options;
            this.account = options.getConversation().getAccount();
            this.generation = options.getJoinAttempt().getMembershipGeneration();
            this.room = options.getConversation().getJid().asBareJid();
            this.start = start;
            this.purpose = purpose;
        }
    }
    private final Set<String> pendingMucPrivateReleases = new HashSet<>();
    private final Map<Conversation, RoomRecovery> mucRoomRecoveries = new HashMap<>();
    private static final int[] MUC_RECOVERY_DELAYS = {30, 120, 300};
    private static final class RoomRecovery {
        final Account account;
        MucOptions options;
        int rounds;
        long epoch;
        Future<?> task;
        RoomRecovery(MucOptions options) {
            this.options = options;
            this.account = options.getConversation().getAccount();
        }
    }
    private final Map<Conversation, MembershipCheck> mucMembershipChecks = new HashMap<>();

    private static final class MembershipCheck {
        final Account account;
        final MucOptions options;
        final Jid self;
        final long epoch;
        int remaining = 1;
        int sequence;
        Future<?> retry;
        MembershipCheck(Account account, MucOptions options) {
            this.account = account;
            this.options = options;
            this.self = options.getSelf().getFullJid();
            this.epoch = options.getJoinAttempt().getEpoch();
        }
    }
    private final OnStatusChanged statusListener =
            new OnStatusChanged() {

                @Override
                public void onStatusChanged(final Account account) {
                    if (destroyed) return;
                    XmppConnection connection = account.getXmppConnection();
                    if (account.getStatus() != Account.State.ONLINE) {
                        freezeMucReconnectGaps(account);
                        invalidateMucBootstraps(account);
                        invalidateMucMembershipAdmissions(account);
                        cancelMembershipChecks(account);
                        cancelPendingMucJoins(account);
                    }
                    updateAccountUi();

                    if (account.getStatus() == Account.State.ONLINE
                            || account.getStatus().isError()) {
                        mQuickConversationsService.signalAccountStateChange();
                    }

                    if (account.getStatus() == Account.State.ONLINE) {
                        dispatchMucJoinCatchup(() -> resumeMucRecoveryAfterReconnect(account));
                        synchronized (mLowPingTimeoutMode) {
                            if (mLowPingTimeoutMode.remove(account.getJid().asBareJid())) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": leaving low ping timeout mode");
                            }
                        }
                        if (account.setShowErrorNotification(true)) {
                            databaseBackend.updateAccount(account);
                        }
                        mMessageArchiveService.executePendingQueries(account);
                        mJingleConnectionManager.prefetchCallDependencies(account);
                        if (connection != null) {
                            applyDesiredClientStateIndication(connection);
                        }
                        recoverInterruptedMucJoins(account);
                        for (Conversation room : getConversations()) {
                            if (room.getAccount() == account && isRootMucConversation(room)
                                    && room.getMucOptions().getError() == MucOptions.Error.TECHNICAL_PROBLEMS) {
                                mucSelfPingAndRejoin(room);
                            }
                            if (room.getAccount() == account && isRootMucConversation(room)) {
                                synchronized (room) { scheduleRoomRecovery(room, room.getMucOptions()); }
                            }
                        }
                        List<Conversation> conversations = getConversations();
                        for (Conversation conversation : conversations) {
                            final boolean inProgressJoin;
                            synchronized (account.inProgressConferenceJoins) {
                                inProgressJoin =
                                        account.inProgressConferenceJoins.contains(conversation);
                            }
                            final boolean pendingJoin;
                            synchronized (account.pendingConferenceJoins) {
                                pendingJoin = account.pendingConferenceJoins.contains(conversation);
                            }
                            if (conversation.getAccount() == account
                                    && !pendingJoin
                                    && !inProgressJoin) {
                                if (!conversation.startOtrIfNeeded()) {
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": couldn't start OTR with "
                                                    + conversation.getContact().getJid()
                                                    + " when needed");
                                }
                                sendUnsentMessages(conversation);
                            }
                        }
                        final List<Conversation> pendingLeaves;
                        synchronized (account.pendingConferenceLeaves) {
                            pendingLeaves = new ArrayList<>(account.pendingConferenceLeaves);
                            account.pendingConferenceLeaves.clear();
                        }
                        for (Conversation conversation : pendingLeaves) {
                            leaveMuc(conversation);
                        }
                        final List<Conversation> pendingJoins;
                        synchronized (account.pendingConferenceJoins) {
                            pendingJoins = new ArrayList<>(account.pendingConferenceJoins);
                            account.pendingConferenceJoins.clear();
                        }
                        for (Conversation conversation : pendingJoins) {
                            joinMuc(conversation);
                        }
                        scheduleWakeUpCall(
                                getPingIntervalMillis(account, false),
                                account.getUuid().hashCode());
                    } else if (account.getStatus() == Account.State.OFFLINE
                            || account.getStatus() == Account.State.DISABLED
                            || account.getStatus() == Account.State.LOGGED_OUT) {
                        resetSendingToWaiting(account);
                        if (account.isConnectionEnabled() && isInLowPingTimeoutMode(account)) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": went into offline state during low ping mode."
                                            + " reconnecting now");
                            reconnectAccount(account, true, false);
                        } else {
                            final int timeToReconnect = SECURE_RANDOM.nextInt(10) + 2;
                            scheduleWakeUpCall(timeToReconnect, account.getUuid().hashCode());
                        }
                    } else if (account.getStatus() == Account.State.REGISTRATION_SUCCESSFUL) {
                        databaseBackend.updateAccount(account);
                        reconnectAccount(account, true, false);
                    } else if (account.getStatus() != Account.State.CONNECTING
                            && account.getStatus() != Account.State.NO_INTERNET) {
                        resetSendingToWaiting(account);
                        if (connection != null && account.getStatus().isAttemptReconnect()) {
                            final boolean aggressive =
                                    account.getStatus() == Account.State.SEE_OTHER_HOST
                                            || hasJingleRtpConnection(account);
                            final int next = connection.getTimeToNextAttempt(aggressive);
                            final boolean lowPingTimeoutMode = isInLowPingTimeoutMode(account);
                            if (next <= 0) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": error connecting account. reconnecting now."
                                                + " lowPingTimeout="
                                                + lowPingTimeoutMode);
                                reconnectAccount(account, true, false);
                            } else {
                                final int attempt = connection.getAttempt() + 1;
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": error connecting account. try again in "
                                                + next
                                                + "s for the "
                                                + attempt
                                                + " time. lowPingTimeout="
                                                + lowPingTimeoutMode
                                                + ", aggressive="
                                                + aggressive);
                                scheduleWakeUpCall(next, account.getUuid().hashCode());
                                if (aggressive) {
                                    scheduleServiceTask(
                                            XmppConnectionService.this
                                                    ::manageAccountConnectionStatesInternal,
                                            (next * 1000L) + 50,
                                            TimeUnit.MILLISECONDS);
                                }
                            }
                        }
                    }
                    getNotificationService().updateErrorNotification();
                }
            };
    private WakeLock wakeLock;
    private final FossPushWakeBudget fossPushWakeBudget = new FossPushWakeBudget();
    private LruCache<String, Bitmap> mBitmapCache;
    private LruCache<String, Drawable> mDrawableCache;
    private final BroadcastReceiver mInternalEventReceiver = new InternalEventReceiver();
    private final BroadcastReceiver mInternalRestrictedEventReceiver =
            new RestrictedEventReceiver(Arrays.asList(TorServiceUtils.ACTION_STATUS));
    private final BroadcastReceiver mInternalScreenEventReceiver = new InternalEventReceiver();

    private static String generateFetchKey(Account account, final Avatar avatar) {
        return account.getJid().asBareJid() + "_" + avatar.owner + "_" + avatar.sha1sum;
    }

    private boolean isInLowPingTimeoutMode(Account account) {
        synchronized (mLowPingTimeoutMode) {
            return mLowPingTimeoutMode.contains(account.getJid().asBareJid());
        }
    }

    public void startOngoingVideoTranscodingForegroundNotification() {
        mOngoingVideoTranscoding.set(true);
        toggleForegroundService();
    }

    public void stopOngoingVideoTranscodingForegroundNotification() {
        mOngoingVideoTranscoding.set(false);
        toggleForegroundService();
    }

    public boolean areMessagesInitialized() {
        return this.restoredFromDatabaseLatch.getCount() == 0;
    }

    public void copyAttachmentToDownloadsFolder(Message m, final UiCallback<Integer> callback) {
        COPY_TO_DOWNLOAD_EXECUTOR.execute(
                () -> {
                    try {
                        if (!(getApplication() instanceof Conversations)) {
                            throw new IOException("Secure content store is unavailable");
                        }
                        final Conversations application = (Conversations) getApplication();
                        final AndroidSecureMessageMediaSaver saver =
                                new AndroidSecureMessageMediaSaver(
                                        this, application.getSecureContentStoreProvider().get());
                        if (!saver.save(m)) {
                            throw new IOException("Secure media is not available for export");
                        }
                        callback.success(-1);
                    } catch (final Exception e) {
                        Log.w(Config.LOGTAG, "unable to save secure media to Downloads", e);
                        callback.error(-1, R.string.error_io_exception);
                    }
                });
    }

    public void copyMediaToGallery(Message m, final UiCallback<Integer> callback) {
        COPY_TO_DOWNLOAD_EXECUTOR.execute(
                () -> {
                    try {
                        if (!(getApplication() instanceof Conversations)) {
                            throw new IOException("Secure content store is unavailable");
                        }
                        final Conversations application = (Conversations) getApplication();
                        final AndroidSecureMessageMediaSaver saver =
                                new AndroidSecureMessageMediaSaver(
                                        this, application.getSecureContentStoreProvider().get());
                        if (!saver.saveToGallery(m)) {
                            throw new IOException("Secure media is not available for gallery export");
                        }
                        callback.success(-1);
                    } catch (final Exception e) {
                        Log.w(Config.LOGTAG, "unable to export secure media to gallery", e);
                        callback.error(-1, R.string.error_io_exception);
                    }
                });
    }

    public AppSettings getAppSettings() {
        return this.appSettings;
    }

    public FileBackend getFileBackend() {
        return this.fileBackend;
    }

    /**
     * Returns the disabled-by-default protected message payload composition point.
     *
     * <p>The first caller performs Store and publication recovery and must therefore be a
     * background repository/worker, never a UI render path. Legacy message code receives null while
     * the rollout gate remains disabled.
     */
    @Nullable
    public SecureMessagePayloadCoordinator getSecureMessagePayloadCoordinator() {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT
                || databaseBackend == null
                || !(getApplication() instanceof Conversations)) {
            return null;
        }
        final SecureMessagePayloadCoordinator current = secureMessagePayloadCoordinator;
        if (current != null) {
            return current;
        }
        final var diagnosticWait = ContentPersistenceDiagnostics.begin(Stage.SERVICE_INIT_WAIT, this);
        synchronized (this) {
            ContentPersistenceDiagnostics.end(diagnosticWait);
            try (var diagnosticHold = ContentPersistenceDiagnostics.begin(Stage.SERVICE_INIT_HOLD, this)) {
                if (secureMessagePayloadCoordinator == null) {
                    final long coordinatorStarted = System.nanoTime();
                    final Conversations application = (Conversations) getApplication();
                    final DatabaseSecureMessagePayloadCoordinator coordinator =
                            new DatabaseSecureMessagePayloadCoordinator(
                                    application.getSecureContentStoreProvider().get(),
                                    databaseBackend,
                                    SecureMessageSearchRuntime.INSTANCE.create(databaseBackend),
                                    this::requestSecureSearchRepairAfterPublication);
                    final long publicationRecoveryStarted = System.nanoTime();
                    coordinator.recoverInterruptedPublications();
                    SecureColdStartPerfTrace.stage(
                            "secure_text_publication_recovery",
                            System.nanoTime() - publicationRecoveryStarted);
                    final long retirementRecoveryStarted = System.nanoTime();
                    coordinator.recoverInterruptedRetirements();
                    SecureColdStartPerfTrace.stage(
                            "secure_text_retirement_recovery",
                            System.nanoTime() - retirementRecoveryStarted);
                    secureMessagePayloadCoordinator = coordinator;
                    mDatabaseWriterExecutor.execute(this::recoverModeratedMessageRetirements);
                    mDatabaseWriterExecutor.execute(this::recoverMucRetractionRetirements);
                    mDatabaseWriterExecutor.execute(this::recoverVerifiedMucRetractions);
                    SecureColdStartPerfTrace.stage(
                            "secure_text_coordinator_init", System.nanoTime() - coordinatorStarted);
                }
                return secureMessagePayloadCoordinator;
            }
        }
    }

    /**
     * Returns the opt-in U4 protected outgoing-text producer only while the message-payload rollout
     * remains enabled. This composition point is for a future background repository; no legacy
     * send, renderer, parser or XMPP wire path calls it.
     */
    @Nullable
    public SecureOutgoingTextPayloadPublisher getSecureOutgoingTextPayloadPublisher() {
        final SecureMessagePayloadCoordinator coordinator = getSecureMessagePayloadCoordinator();
        return coordinator == null ? null : new SecureOutgoingTextPayloadPublisher(coordinator);
    }

    /**
     * Returns the U4.2 full-verification reader for the selected protected outgoing-text class. It
     * is deliberately not connected to any legacy Message.body renderer.
     */
    @Nullable
    public SecureOutgoingTextPayloadReader getSecureOutgoingTextPayloadReader() {
        final SecureMessagePayloadCoordinator coordinator = getSecureMessagePayloadCoordinator();
        return coordinator == null ? null : new SecureOutgoingTextPayloadReader(coordinator);
    }

    /** Background-only protected text repository. It is never consulted from adapter binding. */
    @Nullable
    public SecureMessageTextRepository getSecureMessageTextRepository() {
        final SecureMessagePayloadCoordinator coordinator = getSecureMessagePayloadCoordinator();
        if (coordinator == null) {
            return null;
        }
        final SecureMessageTextRepository current = secureMessageTextRepository;
        if (current != null) {
            return current;
        }
        final var diagnosticWait = ContentPersistenceDiagnostics.begin(Stage.SERVICE_INIT_WAIT, this);
        synchronized (this) {
            ContentPersistenceDiagnostics.end(diagnosticWait);
            try (var diagnosticHold = ContentPersistenceDiagnostics.begin(Stage.SERVICE_INIT_HOLD, this)) {
                if (secureMessageTextRepository == null) {
                    secureMessageTextRepository =
                            new SecureMessageTextRepository(coordinator, databaseBackend, Config.SCS_OWN_MUC_EDIT_WRITER);
                }
                return secureMessageTextRepository;
            }
        }
    }

    private boolean isSecureContentAccountAvailableForMutation(final Account account) {
        return account != null
                && !secureContentAccountCleanupInProgress.contains(account.getUuid())
                && findAccountByUuid(account.getUuid()) == account;
    }

    boolean isSecureContentAccountAvailableForMutation(final Message message) {
        return message != null
                && message.getConversation() != null
                && isSecureContentAccountAvailableForMutation(
                        message.getConversation().getAccount());
    }

    Object secureContentMediaMutationLock() {
        return secureContentMediaMutationLock;
    }

    private void beginSecureContentAccountCleanup(final Account account) {
        secureContentAccountCleanupInProgress.add(account.getUuid());
        mHttpConnectionManager.beginAccountCleanup(account);
        mJingleConnectionManager.beginAccountCleanup(account);
    }

    private void endSecureContentAccountCleanup(final Account account) {
        mHttpConnectionManager.endAccountCleanup(account);
        mJingleConnectionManager.endAccountCleanup(account);
        secureContentAccountCleanupInProgress.remove(account.getUuid());
    }

    @FunctionalInterface
    private interface SecureContentCleanupOperation {
        void run() throws Exception;
    }

    // Only account cleanup drains the expensive read/HMAC phase. Its account gate is closed first.
    private void runWithSecureContentAccountMutationsQuiesced(
            final SecureContentCleanupOperation operation) throws Exception {
        synchronized (secureSearchRepairPreparationLock) {
            runWithSecureContentMutationsQuiesced(operation);
        }
    }

    /**
     * Serializes destructive service mutations with secure-text producers. Background index
     * repair uses a durable SQL predicate; it holds this gate only for a memory-only check.
     * Account-wide cleanup additionally drains its preparation lock before deleting tokens.
     */
    private void runWithSecureContentMutationsQuiesced(
            final SecureContentCleanupOperation operation) throws Exception {
        synchronized (secureSearchRepairLock) {
            final SecureMessageTextRepository repository = secureMessageTextRepository;
            if (repository == null) {
                synchronized (secureContentMediaMutationLock) {
                    operation.run();
                }
                return;
            }
            try (var publication = repository.lockMutationsForCleanup()) {
                synchronized (secureContentMediaMutationLock) {
                    operation.run();
                }
            }
        }
    }

    /**
     * Persists incoming plain text through the Store while the explicit rollout is enabled.
     * Publication failures remain unavailable and never fall back to Message.body persistence.
     */
    public boolean persistIncomingMessage(final Message message) {
        return persistIncomingMessage(message, ignored -> {});
    }

    protected boolean persistIncomingMessage(final Message message,
            final java.util.function.Consumer<MamDiagnostics.Reason> failure) {
        if (!isProtectedTextCandidate(message)) {
            // A void insert cannot authorize visible publication after an SQLite failure.
            try {
                return databaseBackend.createMessageForMam(message);
            } catch (RuntimeException e) {
                Log.w(Config.LOGTAG, "unable to persist incoming message", e);
                return false;
            }
        }
        if (!isSecureContentAccountAvailableForMutation(message)) {
            failure.accept(MamDiagnostics.Reason.SCS_UNAVAILABLE);
            return false;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository == null) {
            failure.accept(MamDiagnostics.Reason.SCS_UNAVAILABLE);
            return false;
        }
        try (var publication = repository.lockPublication(message.getConversation().getAccount().getUuid(), message.getUuid())) {
            if (!isSecureContentAccountAvailableForMutation(message)) {
                failure.accept(MamDiagnostics.Reason.SCS_UNAVAILABLE);
                return false;
            }
            try {
                repository.publishInitial(message, failure);
                return true;
            } catch (IOException | RuntimeException e) {
                Log.w(Config.LOGTAG, "unable to publish incoming protected text", e);
                return false;
            }
        }
    }

    /** Checked MAM writes do not change the legacy void insert contract for other producers. */
    public boolean persistIncomingMamMessage(final Message message) {
        return isProtectedTextCandidate(message)
                ? persistIncomingMessage(message)
                : databaseBackend.createMessageForMam(message);
    }

    private boolean mamSecureStorageAvailable() {
        return !(getApplication() instanceof Conversations)
                || SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(getApplicationContext());
    }

    public boolean persistIncomingMamMessage(final Message message,
            final java.util.function.Consumer<MamDiagnostics.Reason> failure) {
        if (isProtectedTextCandidate(message)) {
            if (!mamSecureStorageAvailable()) {
                failure.accept(MamDiagnostics.Reason.SCS_UNAVAILABLE);
                return false;
            }
            return persistIncomingMessage(message, failure);
        }
        try {
            final boolean written = databaseBackend.createMessageForMam(message);
            if (!written) failure.accept(MamDiagnostics.Reason.SQL_INSERT_REJECTED);
            return written;
        } catch (RuntimeException error) {
            failure.accept(MamDiagnostics.Reason.SQL_WRITE_FAILED);
            throw error;
        }
    }

    public java.util.function.BooleanSupplier deferredMamAdmission(Message message,
            java.util.function.BooleanSupplier ownsResult) {
        final long privacy = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        return () -> ownsResult.getAsBoolean() && isSecureContentAccountAvailableForMutation(message)
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(privacy);
    }

    public boolean persistDeferredMamArchive(Message message, java.util.function.BooleanSupplier admission,
            java.util.function.Consumer<MamDiagnostics.Reason> failure) {
        if (!isProtectedTextCandidate(message) || !admission.getAsBoolean()) return false;
        try {
            return persistIncomingMamMessage(message, failure) && admission.getAsBoolean();
        } finally {
            final var repository = getSecureMessageTextRepository();
            if (repository != null) repository.invalidate(
                    message.getConversation().getAccount().getUuid(), message.getUuid());
        }
    }

    public boolean verifyDeferredMamArchive(Message replay, Message stored,
            java.util.function.BooleanSupplier admission, boolean retry) {
        if (!admission.getAsBoolean() || !mamSecureStorageAvailable()) return false;
        final var repository = getSecureMessageTextRepository();
        if (repository == null) return false;
        try (var publication = repository.lockPublication(stored.getConversation().getAccount().getUuid(), stored.getUuid())) {
            try {
                databaseBackend.loadSecureMessagePayloadModes(stored.getConversation().getAccount().getUuid(), List.of(stored));
                if (stored.getSecureMessagePayloadMode() == SecureMessagePayloadMode.PROTECTED) {
                    return repository.hydrate(stored) && admission.getAsBoolean();
                }
                return retry && repository.retryInitialFromMam(replay, stored.getUuid(), null, admission) == null
                        && admission.getAsBoolean();
            } catch (IOException | RuntimeException unavailable) {
                return false;
            } finally {
                repository.invalidate(stored.getConversation().getAccount().getUuid(), stored.getUuid());
                stored.clearVerifiedProtectedBody();
            }
        }
    }

    /** The obligation is committed even when the content store is temporarily unavailable. */
    MamCorrectionObligation.Registration stageMamCorrection(Conversation room, MamCorrectionObligation correction,
            Message edit, BooleanSupplier ownsResult) {
        final var registration = databaseBackend.recordMamCorrection(room, correction, ownsResult);
        if (registration == null || registration.alreadySettled() || !ownsResult.getAsBoolean()
                || !mamSecureStorageAvailable()) return registration;
        final var stored = registration.obligation();
        final var payload = copyMamCorrection(room, edit, edit.getBody());
        payload.setUuid(stored.payloadUuid());
        payload.setOccupantId(stored.occupantId());
        payload.setTrueCounterpart(stored.realSender());
        payload.setTime(stored.archiveTime());
        payload.markRead();
        final var admission = deferredMamAdmission(payload, ownsResult);
        final var repository = getSecureMessageTextRepository();
        if (repository == null || !admission.getAsBoolean()) return registration;
        try (var publication = repository.lockPublication(room.getAccount().getUuid(), payload.getUuid())) {
            if (databaseBackend.getMamCorrectionPayload(room, stored) == null
                    || databaseBackend.resetUnpublishedMamCorrectionPayload(room, stored, admission)) {
                publishMamCorrectionPayload(repository, payload, admission);
            }
        } catch (IOException | RuntimeException unavailable) {
            // The UID and evidence were committed before the SCS write.
        } finally {
            repository.invalidate(room.getAccount().getUuid(), payload.getUuid());
        }
        return registration;
    }

    static boolean canStageMamCorrection(Message edit) {
        final String body = edit.getBody();
        return edit.getStatus() == Message.STATUS_RECEIVED && !edit.isPrivateMessage() && !edit.isRetracted()
                && body != null && !body.isEmpty() && isProtectedTextCandidate(edit)
                && edit.getEncryption() != Message.ENCRYPTION_AXOLOTL_FAILED
                && edit.getEncryption() != Message.ENCRYPTION_AXOLOTL_NOT_FOR_THIS_DEVICE;
    }

    void publishMamCorrectionPayload(SecureMessageTextRepository repository, Message payload,
            BooleanSupplier admission) throws IOException {
        repository.publishMamCorrection(payload, admission);
    }

    private static Message copyMamCorrection(Conversation room, Message source, String body) {
        final var edit = new Message(room, body, source.getEncryption(), source.getStatus());
        edit.setCounterpart(source.getCounterpart());
        edit.setTrueCounterpart(source.getTrueCounterpart());
        edit.setOccupantId(source.getOccupantId());
        edit.setRemoteMsgId(source.getRemoteMsgId());
        edit.setFingerprint(source.getFingerprint());
        edit.setStylingDisabled(source.isStylingDisabled());
        edit.setMessageMarkup(source.getMessageMarkup());
        return edit;
    }

    boolean isMamCorrectionWithdrawn(Conversation room, MamCorrectionObligation correction) {
        final String sid = correction.roomStanzaId();
        if (sid == null) return false;
        if (databaseBackend.getMessageModeration(room, sid) != null
                || databaseBackend.hasVerifiedMucRetractionForRoomStanzaId(room, sid)) return true;
        // A hidden payload deliberately has no public SID. Verify the author against the admitted
        // archive metadata, without linking the author-retraction journal to a fake timeline row.
        final var requests = databaseBackend.getUnverifiedMucRetractions(room, sid);
        if (requests.isEmpty()) return false;
        final var evidence = new Message(room, "", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        evidence.setCounterpart(correction.sender());
        evidence.setRoomStanzaId(sid);
        evidence.setOccupantId(correction.occupantId());
        for (final var request : requests) {
            if (!sid.equals(request.targetRoomStanzaId) || request.eventTime <= 0
                    || (correction.occupantId() != null
                            && !correction.occupantId().equals(request.senderOccupantId))) continue;
            final Jid sender;
            try {
                sender = Jid.of(request.senderFullJid);
            } catch (RuntimeException invalid) {
                continue;
            }
            if (eu.siacs.conversations.xmpp.MessageRetractionPolicy.isAuthorizedIncomingMucRetraction(
                    room, evidence, sid, sender, request.senderOccupantId)) return true;
        }
        return false;
    }

    /** Called after ordinary result writes have settled, under the current MUC and privacy owner. */
    boolean applyStoredMamCorrection(Conversation room, MamCorrectionObligation correction, BooleanSupplier ownsRecovery) {
        if (!ownsRecovery.getAsBoolean()) return false;
        if (isMamCorrectionWithdrawn(room, correction)) {
            return settleWithdrawnMamCorrection(room, correction, ownsRecovery);
        }
        if (!allowMessageCorrection()) return false;
        final var repository = getSecureMessageTextRepository();
        final var stored = databaseBackend.getMamCorrectionPayload(room, correction);
        if (stored == null || repository == null || stored.isDeleted() || stored.isRetracted()
                || !isSecureContentAccountAvailableForMutation(stored)) return false;
        final var admission = deferredMamAdmission(stored,
                () -> ownsRecovery.getAsBoolean() && !isMamCorrectionWithdrawn(room, correction));
        final var candidates = databaseBackend.getMamCorrectionTargets(room, correction.target(), correction.author());
        if (candidates.size() != 1) return false;
        final var target = candidates.get(0);
        if (!correction.sender().equals(stored.getCounterpart())
                || !java.util.Objects.equals(correction.occupantId(), stored.getOccupantId())
                || !java.util.Objects.equals(correction.realSender(), stored.getTrueCounterpart())
                || target.isDeleted() || target.isDeferredArchiveHidden()
                || !correction.author().matches(MucCorrectionAuthor.of(room, target))
                || (correction.targetUuid() != null && !correction.targetUuid().equals(target.getUuid()))
                || (correction.waitsForOriginal() && (target.getTimeSent() <= 0
                        || target.getTimeSent() >= correction.archiveTime()
                        || target.getRoomStanzaId() == null && target.getMucMamArchiveUid() == null))) return false;

        final Message edit;
        try {
            databaseBackend.loadSecureMessagePayloadModes(room.getAccount().getUuid(), List.of(stored));
            if (!admission.getAsBoolean() || !repository.hydrate(stored)) return false;
            final String verified = stored.getVerifiedProtectedBodyOrNull();
            if (verified == null || !admission.getAsBoolean()) return false;
            edit = copyMamCorrection(room, stored, verified);
        } catch (IOException | RuntimeException unavailable) {
            return false;
        } finally {
            repository.invalidate(room.getAccount().getUuid(), stored.getUuid());
            stored.clearVerifiedProtectedBody();
        }
        final var attached = room.findMessageWithUuid(target.getUuid());
        final String sid = correction.roomStanzaId();
        final var outcome = replaceIncomingProtectedMucEdit(room, attached == null ? target : attached, edit,
                correction.target(), correction.archiveTime(), correction.uid(), sid == null ? null : "room/" + sid,
                true, admission, () -> {});
        if (outcome == IncomingMucEditResult.STORED_ORDER_UNKNOWN && admission.getAsBoolean()) {
            final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(target.getUuid()));
            final String editSid = rows.size() == 1 ? rows.get(0).latestUnconfirmedRoomEditId() : null;
            databaseBackend.recordMamCorrection(room, new MamCorrectionObligation(correction.namespace(),
                    correction.uid(), correction.sender(), correction.target(), correction.archiveTime(), sid,
                    correction.occupantId(), correction.realSender(), target.getUuid(), editSid, correction.payloadUuid()),
                    admission);
        }
        return outcome != null && outcome.isDurable() && finishMamCorrection(room, correction, admission);
    }

    boolean settleWithdrawnMamCorrection(Conversation room, MamCorrectionObligation correction, BooleanSupplier admission) {
        if (!databaseBackend.settleMamCorrection(room, correction.namespace(), correction.uid(), true,
                () -> admission.getAsBoolean() && isMamCorrectionWithdrawn(room, correction))) return false;
        retireSettledMamCorrection(room, correction, admission);
        return true;
    }

    boolean finishMamCorrection(Conversation room, MamCorrectionObligation correction, BooleanSupplier admission) {
        if (!databaseBackend.settleMamCorrection(room, correction.namespace(), correction.uid(), admission)) return false;
        retireSettledMamCorrection(room, correction, admission);
        return true;
    }

    void retireSettledMamCorrection(Conversation room, MamCorrectionObligation correction, BooleanSupplier admission) {
        if (!admission.getAsBoolean()) return;
        try {
            final var payload = databaseBackend.getMamCorrectionPayload(room, correction);
            if (payload != null) {
                final String account = room.getAccount().getUuid();
                final var coordinator = getSecureMessagePayloadCoordinator();
                final var repository = getSecureMessageTextRepository();
                if (coordinator == null || repository == null) return;
                try (var publication = repository.lockPublication(account, payload.getUuid())) {
                    // An interrupted publication may own an SCS object even before a reference exists.
                    if (!admission.getAsBoolean()
                            || !databaseBackend.getSecureMessagePayloadPublications(account, payload.getUuid()).isEmpty()) return;
                    coordinator.retire(account, payload.getUuid());
                    repository.invalidate(account, payload.getUuid());
                    if (!admission.getAsBoolean()
                            || databaseBackend.findSecureMessagePayloadReference(account, payload.getUuid()) != null) return;
                    databaseBackend.deleteMessageInConversation(room, payload);
                }
            }
        } catch (Exception unavailable) {
            // The settled row is retried at the next recovery; the backing message stays hidden.
            Log.w(Config.LOGTAG, "retirement of settled MAM correction deferred");
        }
    }

    void expireMamCorrectionPayloads(Conversation room, long floor, BooleanSupplier admission) {
        for (final var correction : databaseBackend.expireMamCorrections(room, floor, admission)) {
            retireSettledMamCorrection(room, correction, admission);
        }
    }

    public void retryStoredCorrectionsFor(Conversation room, Message target) {
        if (target.getRemoteMsgId() == null
                || (room.getMucRecoveryState() == null && room.getMucReconnectGap() == null)) return;
        getMessageArchiveService().retryStoredCorrectionsFor(room, target.getRemoteMsgId(), target.getUuid());
    }

    public void retireMatchedDeferredMamArchive(Conversation room, String uuid,
            java.util.function.BooleanSupplier admission) {
        if (!admission.getAsBoolean()) return;
        try {
            final var coordinator = getSecureMessagePayloadCoordinator();
            if (coordinator != null) coordinator.retire(room.getAccount().getUuid(), uuid);
        } catch (RuntimeException unavailable) {
            // The receipt stays hidden. The ordinary Store retirement journal handles interruption.
            Log.w(Config.LOGTAG, "deferred archive retirement pending");
        }
    }

    public void presentResolvedDeferredMamArchive(Conversation room, String uuid,
            java.util.function.BooleanSupplier admission) {
        final MamReference expectedClear = room.getLastClearHistory();
        if (!admission.getAsBoolean() || room.findMessageWithUuid(uuid) != null) return;
        final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(uuid));
        if (rows.size() != 1) return;
        final Message row = rows.get(0);
        boolean presented = false;
        try {
            final var repository = getSecureMessageTextRepository();
            databaseBackend.loadSecureMessagePayloadModes(room.getAccount().getUuid(), rows);
            if (repository != null && !row.isDeferredArchiveHidden() && !row.isDeleted()
                    && !row.isModerated() && !row.isRetracted() && admission.getAsBoolean()
                    && repository.hydrate(row) && admission.getAsBoolean()) {
                presented = room.addMucCatchupMessage(row, expectedClear);
            }
        } catch (IOException | RuntimeException ignored) {
            // The committed row is loaded through ordinary history after the Store recovers.
        } finally {
            if (!presented) row.clearVerifiedProtectedBody();
        }
    }

    public MamDiagnostics.Reason retryMamProtectedOriginal(Message replay, Message duplicate) {
        return retryProtectedMucOriginal(replay, duplicate, null, () -> true);
    }

    public MamDiagnostics.Reason retryProtectedMucOriginal(Message replay, Message duplicate, String smSlot,
            java.util.function.BooleanSupplier ownsStream) {
        if (!isProtectedTextCandidate(replay) || !(replay.getConversation() instanceof Conversation room)
                || !room.getUuid().equals(duplicate.getConversationUuid())) {
            return MamDiagnostics.Reason.DUPLICATE_NOT_DURABLE;
        }
        if (!mamSecureStorageAvailable() || !isSecureContentAccountAvailableForMutation(replay)) {
            return MamDiagnostics.Reason.SCS_UNAVAILABLE;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository == null) return MamDiagnostics.Reason.SCS_UNAVAILABLE;
        try (var publication = repository.lockPublication(replay.getConversation().getAccount().getUuid(), duplicate.getUuid())) {
            if (!isSecureContentAccountAvailableForMutation(replay)) return MamDiagnostics.Reason.SCS_UNAVAILABLE;
            final var failure = repository.retryInitialFromMam(replay, duplicate.getUuid(), smSlot, ownsStream);
            if (failure != null) return failure;
            final Message resident = room.findMessageWithUuid(replay.getUuid());
            if (resident == null) {
                final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(replay.getUuid()));
                if (rows == null || rows.size() != 1) return MamDiagnostics.Reason.DUPLICATE_NOT_DURABLE;
                final Message persisted = rows.get(0);
                if (persisted.isRetracted() || persisted.isModerated() || persisted.isDeleted()) return null;
                if (!persisted.isRead()) replay.markUnread();
                restoreReplyForMessage(room, replay);
                room.addMucCatchupMessage(replay);
            } else if (!resident.isDeleted() && !resident.isRetracted() && !resident.isModerated()) {
                // The retry already verified the durable payload. A transient presentation
                // failure cannot revoke that proof or keep the recovery cursor on this page.
                resident.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
                try {
                    repository.hydrate(resident);
                } catch (IOException | RuntimeException unavailable) {
                    resident.clearVerifiedProtectedBody();
                }
                markTimelineChanged(resident);
            }
            return null;
        }
    }

    /**
     * Re-read the exact conversation-owned row. Neither a resident body nor an ID match proves
     * protected publication. Existing SCS hydration verifies the current relation/terminal read;
     * PENDING/UNAVAILABLE never become successful duplicates or plaintext fallbacks here.
     */
    public boolean isMamMessagePersisted(final Message candidate) {
        if (candidate == null || !(candidate.getConversation() instanceof Conversation)) return false;
        final Conversation conversation = (Conversation) candidate.getConversation();
        if (conversation.getAccount() == null) return false;
        final List<Message> rows = databaseBackend.getMessagesByLocalUuids(
                conversation, java.util.Collections.singletonList(candidate.getUuid()));
        if (rows == null || rows.size() != 1) return false;
        final Message persisted = rows.get(0);
        if (!candidate.getUuid().equals(persisted.getUuid())
                || !conversation.getUuid().equals(persisted.getConversationUuid())) return false;
        // These flags come from the durable row, not the resident candidate. Retirement remains
        // owned by the existing moderation/retraction recovery machinery, without resurrecting text.
        if (persisted.isModerated() || persisted.isRetracted()) return true;
        final String accountUuid = conversation.getAccount().getUuid();
        final var mode = databaseBackend.getSecureMessagePayloadMode(accountUuid, persisted.getUuid());
        if (mode == null) return !isProtectedTextCandidate(persisted);
        if (mode != eu.siacs.conversations.storage.secure.SecureMessagePayloadMode.PROTECTED) return false;
        if (!isSecureContentAccountAvailableForMutation(persisted)) return false;
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository == null) return false;
        persisted.setSecureMessagePayloadMode(mode);
        try {
            return repository.hydrate(persisted);
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /** Result of read-only comparison of already reloaded, room-owned legacy replay candidates. */
    public enum LegacyReplayContent { MATCH, DIFFERENT, UNAVAILABLE }

    public LegacyReplayContent verifyLegacyReplayContent(final Conversation room,
            final List<Message> rows, final String replayBody) {
        final Account account = room.getAccount();
        if (rows.isEmpty() || Strings.isNullOrEmpty(replayBody)
                || !isSecureContentAccountAvailableForMutation(account)) {
            return LegacyReplayContent.UNAVAILABLE;
        }
        final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        boolean protectedRead = false;
        try {
            for (final Message row : rows) {
                if (!room.getUuid().equals(row.getConversationUuid())
                        || row.isDeleted() || row.isModerated() || row.isRetracted()) {
                    return LegacyReplayContent.UNAVAILABLE;
                }
                final var mode = databaseBackend.getSecureMessagePayloadMode(account.getUuid(), row.getUuid());
                final String storedBody;
                if (mode == null) {
                    // Never interpret an unclassified or missing SCS payload as plaintext.
                    if (isProtectedTextCandidate(row) || row.hasProtectedTextPayload()
                            || databaseBackend.findSecureMessagePayloadReference(account.getUuid(), row.getUuid()) != null) {
                        return LegacyReplayContent.UNAVAILABLE;
                    }
                    storedBody = row.getBody();
                } else {
                    protectedRead = true;
                    if (mode != eu.siacs.conversations.storage.secure.SecureMessagePayloadMode.PROTECTED
                            || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
                        return LegacyReplayContent.UNAVAILABLE;
                    }
                    final SecureMessageTextRepository repository = getSecureMessageTextRepository();
                    if (repository == null) return LegacyReplayContent.UNAVAILABLE;
                    row.setSecureMessagePayloadMode(mode);
                    // Existing SCS read path checks the reference, terminal authentication and retirement.
                    if (!repository.hydrate(row)) return LegacyReplayContent.UNAVAILABLE;
                    storedBody = row.getVerifiedProtectedBodyOrNull();
                    if (storedBody == null) return LegacyReplayContent.UNAVAILABLE;
                }
                if (row.isRetracted() || row.isModerated() || row.isDeleted()) {
                    return LegacyReplayContent.UNAVAILABLE;
                }
                if (!replayBody.equals(storedBody)) return LegacyReplayContent.DIFFERENT;
            }
            return isSecureContentAccountAvailableForMutation(account)
                    && (!protectedRead || SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation))
                    ? LegacyReplayContent.MATCH : LegacyReplayContent.UNAVAILABLE;
        } catch (IOException | RuntimeException unavailable) {
            return LegacyReplayContent.UNAVAILABLE;
        } finally {
            // These are detached DB rows, not the conversation's displayed Message instances.
            for (final Message row : rows) row.clearVerifiedProtectedBody();
        }
    }

    public boolean updateMamMessage(final Message message, final boolean includeBody) {
        final boolean updated = databaseBackend.updateMessage(message, includeBody);
        if (updated) markTimelineChanged(message);
        updateConversationUi();
        return updated;
    }

    public boolean updateMamMessage(final Message message, final String previousUuid) {
        final boolean updated = databaseBackend.updateMessage(message, previousUuid);
        if (updated) markTimelineChanged(message);
        updateConversationUi();
        return updated;
    }

    /** Null denotes an unprotected target. All protected outcomes are handled by the parser. */
    public IncomingMucEditResult replaceIncomingProtectedMucEdit(Conversation room, Message resident, Message edit,
            String clientId, long archiveTime, String archiveId, String deliveryProof,
            boolean verifyArchiveOrder, java.util.function.BooleanSupplier ownsStream, Runnable residentMismatch) {
        return persistIncomingProtectedMucEdit(room, resident, edit, clientId, archiveTime, archiveId,
                deliveryProof, verifyArchiveOrder, false, ownsStream, residentMismatch);
    }

    public IncomingMucEditResult confirmArchivedMucEdit(Conversation room, Message resident, Message edit,
            String clientId, long archiveTime, String archiveId, String deliveryProof,
            java.util.function.BooleanSupplier ownsStream, Runnable residentMismatch) {
        return persistIncomingProtectedMucEdit(room, resident, edit, clientId, archiveTime, archiveId,
                deliveryProof, true, true, ownsStream, residentMismatch);
    }

    private IncomingMucEditResult persistIncomingProtectedMucEdit(Conversation room, Message resident, Message edit,
            String clientId, long archiveTime, String archiveId, String deliveryProof, boolean verifyArchiveOrder,
            boolean metadataOnly, java.util.function.BooleanSupplier ownsStream, Runnable residentMismatch) {
        final String account = room.getAccount().getUuid();
        final String uuid = resident.getUuid();
        try {
            if (databaseBackend.getSecureMessagePayloadMode(account, uuid) == null
                    && databaseBackend.findSecureMessagePayloadReference(account, uuid) == null) {
                return resident.hasProtectedTextPayload() || (verifyArchiveOrder && isProtectedTextCandidate(resident))
                        ? IncomingMucEditResult.RETRYABLE_FAILURE : null;
            }
            if (!ownsStream.getAsBoolean()) return IncomingMucEditResult.STALE_GENERATION;
            final var repository = getSecureMessageTextRepository();
            if (repository == null || !isSecureContentAccountAvailableForMutation(edit)) {
                return IncomingMucEditResult.RETRYABLE_FAILURE;
            }
            final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
            final var archiveAuthor = verifyArchiveOrder
                    ? MucCorrectionAuthor.of(room, edit) : null;
            final java.util.function.BooleanSupplier admission = () -> ownsStream.getAsBoolean()
                    && isSecureContentAccountAvailableForMutation(edit)
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
                    && (archiveAuthor == null || ownsUniqueMamCorrectionTarget(room, clientId, archiveAuthor, uuid));
            try (var publication = repository.lockPublication(room.getAccount().getUuid(), uuid)) {
                final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(uuid));
                if (rows.size() != 1) return IncomingMucEditResult.AMBIGUOUS_TARGET;
                final Message candidate = rows.get(0);
                if (candidate == resident || candidate.isDeleted()
                        || (!verifyArchiveOrder && !java.util.Objects.equals(candidate.getCounterpart(), edit.getCounterpart()))) {
                    return IncomingMucEditResult.AMBIGUOUS_TARGET;
                }
                final String occupantId = room.getMucOptions().acceptedOccupantId(edit.getOccupantId());
                if (verifyArchiveOrder) {
                    if (!ownsArchivedCorrectionTarget(room, candidate, edit, archiveAuthor)) {
                        return IncomingMucEditResult.EVIDENCE_CONFLICT;
                    }
                } else if (!java.util.Objects.equals(candidate.getFingerprint(), resident.getFingerprint())
                        || !java.util.Objects.equals(candidate.getOccupantId(), resident.getOccupantId())
                        || !java.util.Objects.equals(candidate.getTrueCounterpart(), resident.getTrueCounterpart())) {
                    return IncomingMucEditResult.AMBIGUOUS_TARGET;
                }
                if (candidate.isModerated() || candidate.isRetracted()) {
                    return verifyArchiveOrder && admission.getAsBoolean() && isMamMessagePersisted(candidate)
                            && admission.getAsBoolean() ? IncomingMucEditResult.SUPERSEDED : IncomingMucEditResult.AMBIGUOUS_TARGET;
                }
                if (verifyArchiveOrder && (edit.getEncryption() == Message.ENCRYPTION_AXOLOTL_FAILED
                        || edit.getEncryption() == Message.ENCRYPTION_AXOLOTL_NOT_FOR_THIS_DEVICE)) {
                    return IncomingMucEditResult.RETRYABLE_FAILURE;
                }
                if (!admission.getAsBoolean()) return IncomingMucEditResult.STALE_GENERATION;
                repository.recoverIncomingMucEdit(candidate);
                final var reference = databaseBackend.findSecureMessagePayloadReference(account, uuid);
                if (reference == null || databaseBackend.getSecureMessagePayloadMode(account, uuid)
                        != SecureMessagePayloadMode.PROTECTED) return IncomingMucEditResult.RETRYABLE_FAILURE;
                candidate.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
                final boolean sameResidentHistory = java.util.Objects.equals(candidate.getEditHistory(), resident.getEditHistory());
                if (verifyArchiveOrder && !sameResidentHistory) residentMismatch.run();

                final var decision = candidate.prepareIncomingCorrection(edit.getRemoteMsgId(), archiveId,
                        archiveTime, deliveryProof, verifyArchiveOrder);
                if (!decision.isDurable()) return decision;
                // Lookup can verify an already newer durable revision, but cannot replace its body.
                if (metadataOnly && decision == IncomingMucEditResult.ACCEPTED) {
                    return IncomingMucEditResult.EVIDENCE_CONFLICT;
                }
                final eu.siacs.conversations.storage.secure.SecureMessagePayloadReference accepted;
                if (decision == IncomingMucEditResult.ACCEPTED) {
                    if (!verifyArchiveOrder && !sameResidentHistory) return IncomingMucEditResult.AMBIGUOUS_TARGET;
                    candidate.setBody(edit.getBody());
                    candidate.setStylingDisabled(edit.isStylingDisabled());
                    candidate.setMessageMarkup(edit.getMessageMarkup());
                    candidate.setEncryption(edit.getEncryption());
                    accepted = repository.replaceIncomingMuc(candidate, reference, clientId, occupantId, admission);
                } else {
                    if (!repository.hydrate(candidate)) return IncomingMucEditResult.RETRYABLE_FAILURE;
                    final var verified = databaseBackend.verifyIncomingMucEdit(candidate, clientId, occupantId,
                            reference, decision == IncomingMucEditResult.METADATA_CONFIRMED, admission);
                    if (verified != IncomingMucEditResult.ACCEPTED) return verified;
                    accepted = reference;
                }
                if (!admission.getAsBoolean()) return IncomingMucEditResult.STALE_GENERATION;
                synchronized (resident) {
                    try (var hold = ContentPersistenceDiagnostics.begin(Stage.MESSAGE_MONITOR_HOLD, resident)) {
                        resident.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
                        if (resident.adoptManagedEditPresentation(candidate, candidate.getBody(), accepted, generation)) {
                            resident.setStylingDisabled(candidate.isStylingDisabled());
                            resident.setMessageMarkup(candidate.getMessageMarkup());
                            resident.setEncryption(candidate.getEncryption());
                        }
                    }
                }
                if (decision == IncomingMucEditResult.ACCEPTED || !sameResidentHistory) {
                    room.markTimelineChanged();
                    updateConversationUi();
                    getNotificationService().updateNotification();
                }
                return decision;
            }
        } catch (IncomingMucEditResult.Rejected rejected) {
            return rejected.result;
        } catch (IOException | RuntimeException unavailable) {
            return ownsStream.getAsBoolean() ? IncomingMucEditResult.RETRYABLE_FAILURE : IncomingMucEditResult.STALE_GENERATION;
        }
    }

    private boolean ownsUniqueMamCorrectionTarget(Conversation room, String clientId,
            MucCorrectionAuthor author, String uuid) {
        final var rows = databaseBackend.getMamCorrectionTargets(room, clientId, author);
        return rows.size() == 1 && uuid.equals(rows.get(0).getUuid());
    }

    private static boolean ownsArchivedCorrectionTarget(Conversation room, Message target, Message edit,
            MucCorrectionAuthor author) {
        final boolean received = edit.getStatus() == Message.STATUS_RECEIVED;
        if ((target.getStatus() == Message.STATUS_RECEIVED) != received
                || (!received && target.isCarbon() != edit.isCarbon())
                || target.isPrivateMessage() || target.isFileOrImage() || target.treatAsDownloadable()
                || (target.getFingerprint() != null && !target.getFingerprint().equals(edit.getFingerprint()))) {
            return false;
        }
        return author.matches(MucCorrectionAuthor.of(room, target));
    }

    public boolean replaceIncomingProtectedMessage(
            final Message message, final String expectedMessageUuid) {
        if (!isSecureContentAccountAvailableForMutation(message)) {
            return false;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository == null || !message.hasProtectedTextPayload()) {
            return false;
        }
        try (var publication = repository.lockPublication(message.getConversation().getAccount().getUuid(), message.getUuid())) {
            if (!isSecureContentAccountAvailableForMutation(message)) {
                return false;
            }
            try {
                repository.replace(message);
                final boolean updated = databaseBackend.updateMessage(message, expectedMessageUuid);
                if (updated) {
                    markTimelineChanged(message);
                }
                return updated;
            } catch (IOException | RuntimeException e) {
                Log.w(Config.LOGTAG, "unable to replace incoming protected text", e);
                return false;
            }
        }
    }

    public static boolean isProtectedTextCandidate(final Message message) {
        return !message.isModerated()
                && Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT
                && message.isProtectedTextKind();
    }

    private static boolean shouldPublishManagedOriginal(Message message, boolean resend) {
        return Config.SCS_OWN_MUC_EDIT_WRITER && !resend && !message.edited()
                && !message.hasProtectedTextPayload() && !message.isCarbon()
                && message.getEncryption() == Message.ENCRYPTION_NONE && message.getType() == Message.TYPE_TEXT
                && message.getPayloads().isEmpty() && message.getRemoteMsgId() == null
                && message.getUuid().equals(message.getWireUuid())
                && message.getConversation() instanceof Conversation room && isRootMucConversation(room)
                && room.getJid().asBareJid().equals(message.getCounterpart());
    }

    private boolean persistManagedOriginalDelivery(Message message) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER || !message.hasProtectedTextPayload()
                || !(message.getConversation() instanceof Conversation room)
                || !isRootMucConversation(room) || message.edited()
                || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false;
        return databaseBackend.updateManagedOriginalDelivery(room.getAccount().getUuid(), room.getUuid(),
                message.getUuid(), message.getStatus(), message.getServerMsgId(), message.getRoomStanzaId());
    }

    /** Resolve an original by its durable local UUID even after it left the resident page. */
    @Nullable
    public Boolean consumeManagedOriginalReflection(Conversation room, String wire, String serverId,
            String roomId, boolean fromMam, java.util.function.BooleanSupplier ownsStream) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER || !isRootMucConversation(room) || wire == null) return null;
        if (!ownsStream.getAsBoolean()) return false;
        final Account account = room.getAccount();
        if (!databaseBackend.isManagedEditTarget(account.getUuid(), room.getUuid(), wire)) return null;
        final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(wire));
        if (rows.size() != 1 || !ownsStream.getAsBoolean()) return false;
        final Message persisted = rows.get(0);
        if (!persisted.edited()) {
            final int status = persisted.getStatus() == Message.STATUS_SEND_DISPLAYED
                    ? Message.STATUS_SEND_DISPLAYED : Message.STATUS_SEND_RECEIVED;
            if (!databaseBackend.updateManagedOriginalDelivery(account.getUuid(), room.getUuid(),
                    wire, status, serverId, roomId)) return false;
            final Message resident = room.findSentMessageWithUuid(wire);
            if (resident != null && !resident.edited() && ownsStream.getAsBoolean()) {
                resident.setStatus(status);
                resident.setErrorMessage(null);
                if (resident.getServerMsgId() == null) resident.setServerMsgId(serverId);
                if (resident.getRoomStanzaId() == null) resident.setRoomStanzaId(roomId);
                markTimelineChanged(resident);
                updateConversationUi();
            }
        }
        return !fromMam || (isMamMessagePersisted(persisted) && ownsStream.getAsBoolean());
    }

    private boolean prepareProtectedTextForSend(final Message message, final boolean resend)
            throws DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization {
        if (!isProtectedTextCandidate(message)) {
            return true;
        }
        if (!isSecureContentAccountAvailableForMutation(message)) {
            return false;
        }
        if (Config.SCS_OWN_MUC_EDIT_WRITER && message.edited() && message.hasProtectedTextPayload()
                && message.getConversation() instanceof Conversation room && isRootMucConversation(room)
                && message.getType() == Message.TYPE_TEXT && message.getStatus() > Message.STATUS_RECEIVED) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false;
            final String account = room.getAccount().getUuid();
            if ((routesOwnMucEdit(message) || databaseBackend.isManagedEditTarget(account, room.getUuid(), message.getUuid()))
                    && !databaseBackend.allowsHistoricEdit(account, room.getUuid(), message.getUuid())) return false;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository == null) {
            return false;
        }
        try (var publication = repository.lockPublication(message.getConversation().getAccount().getUuid(), message.getUuid())) {
            if (!isSecureContentAccountAvailableForMutation(message)) {
                return false;
            }
            try {
                boolean publishedInThisCall = false;
                if (message.hasProtectedTextPayload()) {
                    if (message.edited() && !resend) {
                        repository.replace(message);
                        publishedInThisCall = true;
                    }
                } else if (!resend) {
                    if (shouldPublishManagedOriginal(message, false)) {
                        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                                || !(getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator managed)) {
                            return false;
                        }
                        try {
                            managed.publishOwnOriginal(message);
                        } catch (DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization accepted) {
                            message.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
                            throw accepted;
                        } catch (IOException | RuntimeException failure) {
                            final var mode = databaseBackend.getSecureMessagePayloadMode(
                                    message.getConversation().getAccount().getUuid(), message.getUuid());
                            message.setSecureMessagePayloadMode(
                                    mode == null ? SecureMessagePayloadMode.UNAVAILABLE : mode);
                            throw failure;
                        }
                        message.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED);
                        try {
                            if (!repository.hydrate(message)) {
                                throw new IOException("Accepted original is unavailable for transport");
                            }
                        } catch (IOException | RuntimeException unavailable) {
                            throw new DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization(unavailable);
                        }
                    } else {
                        repository.publishInitial(message);
                    }
                    publishedInThisCall = true;
                } else {
                    // Historical unclassified messages retain their legacy retry semantics.
                    return true;
                }
                // Publication completed a verified Store read and hydrated Message.body. Reading
                // the
                // same large payload again here used to duplicate the entire post-commit hot path.
                return publishedInThisCall
                        || !message.hasProtectedTextPayload()
                        || repository.resolveForTransport(message) != null;
            } catch (DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization accepted) {
                throw accepted;
            } catch (IOException | RuntimeException e) {
                Log.w(Config.LOGTAG, "unable to prepare protected outgoing text", e);
                return false;
            }
        }
    }

    public enum OwnEditOutcome { HISTORIC, REJECTED, ACCEPTED_PENDING, SUBMITTED }

    public static boolean routesOwnMucEdit(final Message message) {
        return Config.SCS_OWN_MUC_EDIT_WRITER && isProtectedTextCandidate(message)
                && message.hasProtectedTextPayload()
                && message.getStatus() > Message.STATUS_RECEIVED
                && !message.isCarbon()
                && message.getConversation() instanceof Conversation room && isRootMucConversation(room)
                && message.getType() == Message.TYPE_TEXT;
    }

    private static final class QueuedOwnEdit {
        final Conversation room;
        final XmppConnection connection;
        final long attempt;
        final String wire;

        QueuedOwnEdit(Conversation room, XmppConnection connection, long attempt, String wire) {
            this.room = room;
            this.connection = connection;
            this.attempt = attempt;
            this.wire = wire;
        }
    }

    private final Map<String, QueuedOwnEdit> queuedOwnEdits = new ConcurrentHashMap<>();
    private final Set<String> scheduledOwnEditRooms = ConcurrentHashMap.newKeySet();

    private boolean sendAcceptedOwnEdit(DatabaseSecureMessagePayloadCoordinator coordinator,
            Conversation room, SecureMessagePayloadReference reference, XmppConnection connection,
            long generation) throws IOException {
        if (!canSendOwnMucEdit(room, connection, generation)) return false;
        final long attempt = connection.getConnectionAttemptGeneration();
        final String text = coordinator.readPendingOwnRevision(room, reference, generation);
        if (text == null) return false;
        final String target = reference.getMessageUuid();
        final Message transport = new Message(room, text, Message.ENCRYPTION_NONE);
        transport.putEdited(target, null);
        final var packet = mMessageGenerator.generateChat(transport);
        return coordinator.submitOwnTransmission(room, reference, packet, generation, () -> {
            if (!canSendOwnMucEdit(room, connection, generation)) return false;
            final String wire = packet.getId();
            final var token = new QueuedOwnEdit(room, connection, attempt, wire);
            final var owner = queuedOwnEdits.compute(target, (key, previous) ->
                    previous != null && previous.connection == connection && previous.attempt == attempt
                            ? previous : token);
            if (owner != token) return false;
            final boolean submitted = connection.sendDurableEdit(packet, target, attempt,
                    () -> admitQueuedOwnEdit(token, reference, generation));
            if (!submitted) queuedOwnEdits.remove(target, token);
            return submitted;
        });
    }

    /** TagWriter worker. Recheck durable ownership after the stanza has waited in memory. */
    private boolean admitQueuedOwnEdit(QueuedOwnEdit token, SecureMessagePayloadReference reference,
                                       long generation) {
        final Conversation room = token.room;
        final String target = reference.getMessageUuid();
        try {
            if (queuedOwnEdits.get(target) != token || !canSendOwnMucEdit(room, token.connection, generation)
                    || !token.connection.ownsDurableEditTransport(token.attempt)
                    || !token.wire.equals(databaseBackend.pendingLocalEditWireId(reference, room.getUuid(),
                            room.getJid().asBareJid().toString(), OwnEditOpening.authorKey(room.getAccount())))
                    || !canSendOwnMucEdit(room, token.connection, generation)
                    || !token.connection.ownsDurableEditTransport(token.attempt)) return false;
            if (token.connection.shouldRetryDurableEdit(target, token.wire, token.attempt)) {
                internalPingExecutor.schedule(ContentPersistenceDiagnostics.worker(Stage.SERVICE_OWN_EDIT_RETRY, () -> {
                    if (canSendOwnMucEdit(room, token.connection, generation)
                            && token.connection.ownsDurableEditTransport(token.attempt)
                            && token.connection.shouldRetryDurableEdit(target, token.wire, token.attempt)) {
                        scheduleOwnEditDelivery(room);
                    }
                }), XmppConnection.DURABLE_EDIT_REFLECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            return token.connection.ownsDurableEditTransport(token.attempt)
                    && canSendOwnMucEdit(room, token.connection, generation)
                    && queuedOwnEdits.remove(target, token)
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation);
        } catch (RuntimeException unavailable) {
            return false;
        } finally {
            queuedOwnEdits.remove(target, token);
        }
    }

    public void scheduleOwnEditDeliveryAfterResume(final Account account) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER) return;
        for (final Conversation room : getConversations()) {
            if (room.getAccount() == account) scheduleOwnEditDelivery(room);
        }
    }

    private void scheduleOwnEditDelivery(final Conversation room) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER || !isRootMucConversation(room)
                || !scheduledOwnEditRooms.add(room.getUuid())) return;
        secureTextSendExecutor.execute(() -> {
            // Release before the pass so a later transport transition can request another pass.
            scheduledOwnEditRooms.remove(room.getUuid());
            deliverPendingOwnEdits(room);
        });
    }

    private void deliverPendingOwnEdits(final Conversation room) {
        final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        final var connection = room.getAccount().getXmppConnection();
        if (!canSendOwnMucEdit(room, connection, generation)) return;
        try {
            if (!(getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator coordinator)) return;
            final long attempt = connection.getConnectionAttemptGeneration();
            coordinator.recoverInterruptedEditPublications();
            String after = "";
            while (attempt == connection.getConnectionAttemptGeneration() && canSendOwnMucEdit(room, connection, generation)) {
                final var page = databaseBackend.getPendingLocalEdits(
                        room.getAccount().getUuid(), room.getUuid(), after);
                if (page.isEmpty()) return;
                for (final var reference : page) {
                    if (attempt != connection.getConnectionAttemptGeneration()
                            || !canSendOwnMucEdit(room, connection, generation)) return;
                    after = reference.getMessageUuid();
                    try {
                        refreshOwnManagedEdit(coordinator, room, reference, generation);
                        sendAcceptedOwnEdit(coordinator, room, reference, connection, generation);
                    } catch (IOException | RuntimeException unavailable) {
                        // Keep the receipt pending. One unavailable object must not block its room.
                    }
                }
            }
        } catch (RuntimeException unavailable) {
            // The next eligible lifecycle event can retry the unchanged durable queue.
        }
    }

    public void submitOwnMucEdit(final Conversation room, final Message displayed,
            @Nullable final OwnEditOpening.Base base, final String text, final boolean plainImmediate,
            final long generation, final java.util.function.Consumer<OwnEditOutcome> callback) {
        secureTextSendExecutor.execute(() -> callback.accept(
                submitOwnMucEditOnWorker(room, displayed, base, text, plainImmediate, generation)));
    }

    private OwnEditOutcome submitOwnMucEditOnWorker(final Conversation room, final Message displayed,
            @Nullable final OwnEditOpening.Base base, final String text, final boolean plainImmediate,
            final long generation) {
        final Account account = room.getAccount();
        boolean accepted = false;
        boolean submitted = false;
        try {
            if (!routesOwnMucEdit(displayed) || displayed.getConversation() != room
                    || !isSecureContentAccountAvailableForMutation(account)
                    || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
                return OwnEditOutcome.REJECTED;
            }
            if (databaseBackend.allowsHistoricEdit(account.getUuid(), room.getUuid(), displayed.getUuid())) {
                return OwnEditOutcome.HISTORIC;
            }
            final var connection = account.getXmppConnection();
            if (!plainImmediate || base == null || base.generation() != generation
                    || !base.previous().getMessageUuid().equals(displayed.getUuid())
                    || !base.conversation().equals(room.getUuid())
                    || !canSendOwnMucEdit(room, connection, generation)
                    || !(getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator coordinator)) {
                return OwnEditOutcome.REJECTED;
            }
            final var repository = getSecureMessageTextRepository();
            if (repository == null) return OwnEditOutcome.REJECTED;
            final SecureMessagePayloadReference reference;
            try (var publication = repository.lockPublication(account.getUuid(), displayed.getUuid())) {
                if (!canSendOwnMucEdit(room, connection, generation)) return OwnEditOutcome.REJECTED;
                // Account cleanup drains this same producer lock before enumerating Store objects.
                queuedOwnEdits.remove(displayed.getUuid());
                reference = coordinator.publishOwnRevision(base, text);
            }
            accepted = true;
            refreshOwnManagedEdit(coordinator, room, reference, generation);
            if (!sendAcceptedOwnEdit(coordinator, room, reference, connection, generation)) {
                scheduleOwnEditDelivery(room);
                return OwnEditOutcome.ACCEPTED_PENDING;
            }
            submitted = true;
            return OwnEditOutcome.SUBMITTED;
        } catch (DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization ex) {
            scheduleOwnEditDelivery(room);
            return OwnEditOutcome.ACCEPTED_PENDING;
        } catch (IOException | RuntimeException ex) {
            scheduleOwnEditDelivery(room);
            return submitted ? OwnEditOutcome.SUBMITTED
                    : accepted ? OwnEditOutcome.ACCEPTED_PENDING : OwnEditOutcome.REJECTED;
        }
    }

    private boolean canSendOwnMucEdit(final Conversation room, final XmppConnection connection, final long generation) {
        final Account account = room.getAccount();
        return !destroyed && connection != null && account.getXmppConnection() == connection
                && account.isConnectionEnabled() && account.isOnlineAndConnected()
                && !hasPendingOwnEditRoomLeave(account, room)
                && isSecureContentAccountAvailableForMutation(account)
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
                && room.getStatus() == Conversation.STATUS_AVAILABLE
                && findConversationByUuid(room.getUuid()) == room
                && confirmedRootMembership(room.getMucOptions()) && !isJoinInProgress(room)
                && room.getMucOptions().occupantId() && room.getMucOptions().hasFeature(Namespace.STANZA_IDS);
    }

    private static boolean hasPendingOwnEditRoomLeave(Account account, Conversation room) {
        synchronized (account.pendingConferenceLeaves) {
            return account.pendingConferenceLeaves.contains(room);
        }
    }

    private void refreshOwnManagedEdit(DatabaseSecureMessagePayloadCoordinator coordinator, Conversation room,
            SecureMessagePayloadReference reference, long generation) {
        final String target = reference.getMessageUuid();
        final Message resident = room.findMessageWithUuid(target);
        if (resident == null || resident.isDeleted()
                || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) return;
        try {
            final var rows = databaseBackend.getMessagesByLocalUuids(room, List.of(target));
            if (rows.size() != 1) return;
            final String body = coordinator.readCurrentOwnRevision(room, reference, generation);
            if (body != null && room.findMessageWithUuid(target) == resident
                    && reference.equals(databaseBackend.findSecureMessagePayloadReference(reference.getAccountUuid(), target))
                    && resident.adoptManagedEditPresentation(rows.get(0), body, reference, generation)) {
                markTimelineChanged(resident);
                updateConversationUi();
            }
        } catch (IOException | RuntimeException unavailable) {
            // A later recovery or regular history load can restore the accepted row.
        }
    }

    /** Null delegates to historical MAM. Managed outcomes are synchronous on the parser worker. */
    @Nullable
    public Boolean persistOwnArchivedEdit(final Account account, final Conversation room,
            final im.conversations.android.xmpp.model.stanza.Message packet, final String target,
            final String archiveId, final java.util.function.BooleanSupplier ownsStream) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER || !isRootMucConversation(room)) return null;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false;
        try {
            if (!databaseBackend.isManagedEditTarget(account.getUuid(), room.getUuid(), target)) return null;
            if (archiveId == null || archiveId.isBlank()
                    || !(getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator managed)) {
                return false;
            }
            final var outcome = managed.bindOwnReflection(account, room, packet, archiveId, ownsStream);
            if (outcome == LocalRevisionReplay.BOUND || outcome == LocalRevisionReplay.DUPLICATE) {
                completeOwnEditReflection(account, room, packet, target, outcome == LocalRevisionReplay.BOUND);
                return true;
            }
            return outcome == LocalRevisionReplay.STALE_CONFIRMED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Intercept a direct correction targeting a managed row before legacy body mutation. */
    public boolean consumeOwnMucEditReflection(final Account account, final Conversation room,
            final im.conversations.android.xmpp.model.stanza.Message packet, final String target,
            final java.util.function.BooleanSupplier ownsStream) {
        if (!Config.SCS_OWN_MUC_EDIT_WRITER || !isRootMucConversation(room)) return false;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return true;
        try {
            if (!databaseBackend.isManagedEditTarget(account.getUuid(), room.getUuid(), target)) return false;
            final var coordinator = getSecureMessagePayloadCoordinator();
            if (coordinator instanceof DatabaseSecureMessagePayloadCoordinator managed) {
                final var outcome = managed.bindOwnReflection(account, room, packet, null, ownsStream);
                if (outcome == LocalRevisionReplay.BOUND || outcome == LocalRevisionReplay.DUPLICATE) {
                    completeOwnEditReflection(account, room, packet, target, outcome == LocalRevisionReplay.BOUND);
                }
            }
            return true;
        } catch (RuntimeException unavailable) {
            return true;
        }
    }

    private void completeOwnEditReflection(Account account, Conversation room,
            im.conversations.android.xmpp.model.stanza.Message packet, String target, boolean newlyBound) {
        final var origin = packet.getOnlyExtension(OriginId.class);
        final String wire = origin == null ? packet.getId() : origin.getId();
        final var connection = account.getXmppConnection();
        if (wire != null && connection != null) {
            queuedOwnEdits.computeIfPresent(target, (key, pending) ->
                    pending.room == room && pending.wire.equals(wire) ? null : pending);
            connection.acknowledgeDurableEdit(target, wire);
        }
        if (!newlyBound) return;
        secureTextSendExecutor.execute(() -> {
            if (getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator managed) {
                final var reference = databaseBackend.findSecureMessagePayloadReference(account.getUuid(), target);
                if (reference != null) {
                    refreshOwnManagedEdit(managed, room, reference,
                            SecureContentCryptoSessionRuntimeV1.presentationGeneration());
                }
            }
        });
    }

    /**
     * Keeps Store write/commit and verification off the composer thread for protected text. The
     * single executor preserves send order and calls the failure callback at most once.
     */
    public boolean sendMessageWithSecureTextPreparation(
            final Message message, @Nullable final Runnable failureCallback) {
        if (!isProtectedTextCandidate(message)) {
            return false;
        }
        final AtomicBoolean failureDelivered = new AtomicBoolean(false);
        if (!isSecureContentAccountAvailableForMutation(message)) {
            if (failureCallback != null && failureDelivered.compareAndSet(false, true)) {
                failureCallback.run();
            }
            return true;
        }
        secureTextSendExecutor.execute(
                () -> {
                    if (!isSecureContentAccountAvailableForMutation(message)) {
                        if (failureCallback != null
                                && failureDelivered.compareAndSet(false, true)) {
                            failureCallback.run();
                        }
                        return;
                    }
                    final long startedAt = SystemClock.elapsedRealtime();
                    final int payloadBytes = secureTextPayloadBytes(message);
                    sendMessage(message);
                    final boolean failed = message.getStatus() == Message.STATUS_SEND_FAILED;
                    SecureTextPayload.logStage(
                            payloadBytes, "send_path", startedAt, failed ? "send_failed" : null);
                    if (failed
                            && failureCallback != null
                            && failureDelivered.compareAndSet(false, true)) {
                        failureCallback.run();
                    }
                });
        return true;
    }

    private static int secureTextPayloadBytes(final Message message) {
        try {
            return SecureTextPayload.utf8ByteCount(
                    message.getBody(), SecureTextPayload.MAXIMUM_BYTES);
        } catch (final SecureTextPayloadTooLargeException e) {
            return e.getObservedBytes();
        } catch (final IOException e) {
            return 0;
        }
    }

    public AvatarService getAvatarService() {
        return this.mAvatarService;
    }

    public void attachLocationToConversation(
            final Conversation conversation, final Uri uri, final UiCallback<Message> callback) {
        final Message message =
                new Message(conversation, uri.toString(), conversation.getNextEncryption());
        Message.configurePrivateMessage(message);
        sendMessage(message);
        callback.success(message);
    }

    public void attachFileToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback) {
        attachFileToConversation(conversation, uri, type, callback, null);
    }

    public void attachFileToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId) {
        attachFileToConversation(conversation, uri, type, callback, mediaGroupId, null);
    }

    public void attachFileToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId) {
        attachFileToConversation(
                conversation, uri, type, callback, mediaGroupId, mediaSendBatchId, null);
    }

    public void attachFileToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId,
            @Nullable final String mediaCaptionId) {
        attachFileToConversation(
                conversation,
                uri,
                type,
                callback,
                mediaGroupId,
                mediaSendBatchId,
                mediaCaptionId,
                null);
    }

    public void attachVoiceRecordingToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final SecureOutgoingVoiceStagingRetirer stagingRetirer) {
        attachVoiceRecordingToConversation(
                conversation, uri, type, callback, null, null, null, stagingRetirer);
    }

    public void attachVoiceRecordingToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId,
            @Nullable final String mediaCaptionId,
            @Nullable final SecureOutgoingVoiceStagingRetirer stagingRetirer) {
        attachFileToConversation(
                conversation,
                uri,
                type,
                callback,
                mediaGroupId,
                mediaSendBatchId,
                mediaCaptionId,
                stagingRetirer);
    }

    private void attachFileToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId,
            @Nullable final String mediaCaptionId,
            @Nullable final SecureOutgoingAttachmentStagingRetirer stagingRetirer) {
        final Message message;
        if (conversation.getReplyTo() == null) {
            message = new Message(conversation, "", conversation.getNextEncryption());
        } else {
            message = conversation.getReplyTo().reply();
            message.setEncryption(conversation.getNextEncryption());
        }

        if (!Message.configurePrivateFileMessage(message)) {
            message.setCounterpart(conversation.getNextCounterpart());
            message.setType(Message.TYPE_FILE);
        }
        configureLocalMediaGroup(message, mediaGroupId);
        registerMediaSendBatchMember(
                mediaSendBatchId,
                message,
                isMediaSendBatchMime(MimeUtils.guessMimeTypeFromUriAndMime(this, uri, type)));
        final SecureOutgoingAttachmentStagingRetirer effectiveStagingRetirer =
                stagingRetirer != null
                        ? stagingRetirer
                        : VideoAttachmentStaging.retirerForUri(this, uri);
        final AttachFileToConversationRunnable runnable =
                new AttachFileToConversationRunnable(
                        this,
                        uri,
                        type,
                        message,
                        callback,
                        mediaSendBatchId,
                        mediaCaptionId,
                        effectiveStagingRetirer);
        if (runnable.isVideoMessage()) {
            VIDEO_COMPRESSION_EXECUTOR.execute(runnable);
        } else {
            FILE_ATTACHMENT_EXECUTOR.execute(runnable);
        }
    }

    public void attachImageToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback) {
        attachImageToConversation(conversation, uri, type, callback, null);
    }

    public void attachImageToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId) {
        attachImageToConversation(conversation, uri, type, callback, mediaGroupId, null);
    }

    public void attachImageToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId) {
        attachImageToConversation(
                conversation, uri, type, callback, mediaGroupId, mediaSendBatchId, null);
    }

    public void attachImageToConversation(
            final Conversation conversation,
            final Uri uri,
            final String type,
            final UiCallback<Message> callback,
            @Nullable final String mediaGroupId,
            @Nullable final String mediaSendBatchId,
            @Nullable final String mediaCaptionId) {
        final String mimeType = MimeUtils.guessMimeTypeFromUriAndMime(this, uri, type);
        final String compressPictures = getCompressPicturesPreference();
        final SecureOutgoingAttachmentStagingRetirer sourceStagingRetirer =
                Config.SECURE_CONTENT_MEDIA_ROLLOUT
                        ? ImageAttachmentStaging.retirerForUri(this, uri)
                        : null;

        if ("never".equals(compressPictures)
                || ("auto".equals(compressPictures) && getFileBackend().useImageAsIs(uri))
                || (mimeType != null && mimeType.endsWith("/gif"))
                || getFileBackend().unusualBounds(uri)) {
            attachFileToConversation(
                    conversation,
                    uri,
                    mimeType,
                    callback,
                    mediaGroupId,
                    mediaSendBatchId,
                    mediaCaptionId,
                    sourceStagingRetirer);
            return;
        }
        final Message message;
        if (conversation.getReplyTo() == null) {
            message = new Message(conversation, "", conversation.getNextEncryption());
        } else {
            message = conversation.getReplyTo().reply();
            message.setEncryption(conversation.getNextEncryption());
        }
        if (!Message.configurePrivateFileMessage(message)) {
            message.setCounterpart(conversation.getNextCounterpart());
            message.setType(Message.TYPE_IMAGE);
        }
        configureLocalMediaGroup(message, mediaGroupId);
        registerMediaSendBatchMember(mediaSendBatchId, message, true);
        FILE_ATTACHMENT_EXECUTOR.execute(
                () -> {
                    File secureImageStaging = null;
                    try {
                        if (Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
                            secureImageStaging =
                                    ImageAttachmentStaging.createTransformedFile(
                                            this, message.getUuid(), compressedImageExtension());
                            getFileBackend().copyImageToPrivateStorage(secureImageStaging, uri);
                            final File committedSource = secureImageStaging;
                            final SecureOutgoingAttachmentStagingRetirer stagingRetirer =
                                    ImageAttachmentStaging.combine(
                                            () ->
                                                    ImageAttachmentStaging.retire(
                                                            this, committedSource),
                                            sourceStagingRetirer);
                            new AttachFileToConversationRunnable(
                                            this,
                                            FileBackend.getUriForFile(this, committedSource),
                                            compressedImageMimeType(),
                                            message,
                                            withImageStagingFailureCleanup(
                                                    committedSource, callback),
                                            mediaSendBatchId,
                                            mediaCaptionId,
                                            stagingRetirer)
                                    .run();
                            return;
                        }
                        getFileBackend().copyImageToPrivateStorage(message, uri);
                    } catch (FileBackend.ImageCompressionException e) {
                        if (secureImageStaging != null) {
                            ImageAttachmentStaging.retire(this, secureImageStaging);
                        }
                        if (!Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
                            message.setType(Message.TYPE_FILE);
                        }
                        final AttachFileToConversationRunnable runnable =
                                new AttachFileToConversationRunnable(
                                        this,
                                        uri,
                                        mimeType,
                                        message,
                                        callback,
                                        mediaSendBatchId,
                                        mediaCaptionId,
                                        sourceStagingRetirer);
                        runnable.run();
                        return;
                    } catch (final FileBackend.FileCopyException e) {
                        if (secureImageStaging != null) {
                            ImageAttachmentStaging.retire(this, secureImageStaging);
                        }
                        failMediaSendBatchMessage(message, mediaSendBatchId, mediaCaptionId);
                        callback.error(e.getResId(), message);
                        return;
                    }
                    sendPreparedMediaMessage(message, mediaSendBatchId, mediaCaptionId);
                    callback.success(message);
                });
    }

    private UiCallback<Message> withImageStagingFailureCleanup(
            final File staging, final UiCallback<Message> delegate) {
        return new UiCallback<Message>() {
            @Override
            public void userInputRequired(
                    final PendingIntent pendingIntent, final Message message) {
                retireFailedImageStaging(staging);
                delegate.userInputRequired(pendingIntent, message);
            }

            @Override
            public void success(final Message message) {
                delegate.success(message);
            }

            @Override
            public void error(final int errorCode, final Message message) {
                retireFailedImageStaging(staging);
                delegate.error(errorCode, message);
            }
        };
    }

    private void retireFailedImageStaging(final File staging) {
        if (!ImageAttachmentStaging.retire(this, staging)) {
            Log.w(Config.LOGTAG, "unable to retire failed outgoing image staging");
        }
    }

    private static String compressedImageExtension() {
        switch (Config.IMAGE_FORMAT) {
            case JPEG:
                return "jpg";
            case PNG:
                return "png";
            case WEBP:
                return "webp";
            default:
                throw new IllegalStateException("Unknown image format");
        }
    }

    private static String compressedImageMimeType() {
        return "image/"
                + ("jpg".equals(compressedImageExtension()) ? "jpeg" : compressedImageExtension());
    }

    public boolean supportsMessageAttaching(final Conversation conversation) {
        // XEP-0367 attachment relations are additive metadata on otherwise ordinary direct-chat
        // messages. Do not make album/caption semantics depend on transient presence/disco state:
        // a second resource may be offline, stale, or not have completed disco yet, which used to
        // make the same user-initiated gallery nondeterministically fall back to unrelated media
        // messages. Peers that do not understand the relation still receive the normal media/text
        // messages and simply ignore the unknown attach-to payload.
        return conversation != null
                && conversation.getMode() == Conversation.MODE_SINGLE
                && conversation.getReplyTo() == null;
    }

    /**
     * Registers a non-empty draft caption as ephemeral send state. The token is never persisted or
     * serialized; the coordinator releases the ordinary text only after media dispatch.
     */
    @Nullable
    public String beginOutgoingMediaCaption(final Conversation conversation, final String body) {
        return outgoingMediaCaptionCoordinator.register(
                conversation, body, supportsMessageAttaching(conversation));
    }

    /** Starts a local batch; the token is neither stored nor sent over XMPP. */
    @Nullable
    public String beginMediaSendBatch(
            final Conversation conversation, final int expectedMediaMessages) {
        if (expectedMediaMessages < 2) {
            return null;
        }
        final String batchId = UUID.randomUUID().toString();
        mediaSendBatches.put(
                batchId,
                new MediaSendBatch(
                        batchId, expectedMediaMessages, supportsMessageAttaching(conversation)));
        return batchId;
    }

    private void registerMediaSendBatchMember(
            @Nullable final String batchId, final Message message, final boolean eligibleMedia) {
        if (batchId == null) {
            return;
        }
        final MediaSendBatch batch = mediaSendBatches.get(batchId);
        if (batch != null) {
            batch.register(message, eligibleMedia);
        }
    }

    void sendPreparedMediaMessage(final Message message, @Nullable final String batchId) {
        sendPreparedMediaMessage(message, batchId, null);
    }

    void sendPreparedMediaMessage(
            final Message message,
            @Nullable final String batchId,
            @Nullable final String mediaCaptionId) {
        if (batchId == null) {
            sendPreparedMediaMessagesAtomically(
                    Collections.singletonList(message),
                    takeMediaCaption(
                            mediaCaptionId, message, isMediaSendBatchMime(message.getMimeType())));
            return;
        }
        final MediaSendBatch batch = mediaSendBatches.get(batchId);
        if (batch == null) {
            sendPreparedMediaMessagesAtomically(
                    Collections.singletonList(message),
                    takeMediaCaption(mediaCaptionId, message, false));
            return;
        }
        final List<Message> readyMessages = batch.onReady(message);
        if (!readyMessages.isEmpty()) {
            final Message anchor = batch.getAnchorMessage();
            sendPreparedMediaMessagesAtomically(
                    readyMessages, takeMediaCaption(mediaCaptionId, anchor, anchor != null));
        } else if (batch.isComplete()) {
            failMediaCaption(mediaCaptionId);
        }
        removeCompletedMediaSendBatch(batchId, batch);
    }

    void failMediaSendBatchMessage(final Message message, @Nullable final String batchId) {
        failMediaSendBatchMessage(message, batchId, null);
    }

    void failMediaSendBatchMessage(
            final Message message,
            @Nullable final String batchId,
            @Nullable final String mediaCaptionId) {
        if (batchId == null) {
            failMediaCaption(mediaCaptionId);
            return;
        }
        final MediaSendBatch batch = mediaSendBatches.get(batchId);
        if (batch == null) {
            failMediaCaption(mediaCaptionId);
            return;
        }
        final List<Message> readyMessages = batch.onFailed(message);
        if (!readyMessages.isEmpty()) {
            final Message anchor = batch.getAnchorMessage();
            sendPreparedMediaMessagesAtomically(
                    readyMessages, takeMediaCaption(mediaCaptionId, anchor, anchor != null));
        } else if (batch.isComplete()) {
            failMediaCaption(mediaCaptionId);
        }
        removeCompletedMediaSendBatch(batchId, batch);
    }

    @Nullable
    private Message takeMediaCaption(
            @Nullable final String mediaCaptionId,
            @Nullable final Message anchor,
            final boolean relationReleased) {
        return outgoingMediaCaptionCoordinator.onMediaReleased(
                mediaCaptionId, anchor, relationReleased);
    }

    private void failMediaCaption(@Nullable final String mediaCaptionId) {
        outgoingMediaCaptionCoordinator.discard(mediaCaptionId);
    }

    private void sendPreparedMediaMessagesAtomically(
            final List<Message> mediaMessages, @Nullable final Message caption) {
        if (mediaMessages.isEmpty() && caption == null) {
            return;
        }
        boolean deferCaption = false;
        if (caption != null) {
            for (final Message mediaMessage : mediaMessages) {
                if (mediaMessage.needsUploading()) {
                    deferCaption = true;
                    break;
                }
            }
        }
        final int previousSuppression = suppressedConversationUiUpdates.get();
        suppressedConversationUiUpdates.set(previousSuppression + 1);
        try {
            for (final Message mediaMessage : mediaMessages) {
                sendMessage(mediaMessage);
            }
            if (caption != null) {
                if (deferCaption) {
                    // Without a wire attach-to relation (MUC, reply), preserve the media
                    // dependency locally so the held text is released after upload.
                    LocalDeferredMediaCaption.rememberWithoutXepRelation(
                            caption, mediaMessages.get(0));
                    // Publish/persist through the normal text pipeline, including protected-text
                    // SCS handling, but keep the stanza local until every related media transport
                    // has actually been released.
                    sendMessage(caption, false, false, false, true);
                    // A very small upload can theoretically finish on another executor before the
                    // held caption has been inserted into the conversation. Reconcile once after
                    // registration so that an already-completed single media transfer cannot leave
                    // its caption stuck in STATUS_WAITING forever. This is also safe for albums:
                    // releaseDeferredMediaCaptions() checks the whole local media transaction.
                    for (final Message mediaMessage : mediaMessages) {
                        releaseDeferredMediaCaptions(mediaMessage);
                    }
                } else {
                    sendMessage(caption);
                }
            }
        } finally {
            if (previousSuppression == 0) {
                suppressedConversationUiUpdates.remove();
                updateConversationUi();
            } else {
                suppressedConversationUiUpdates.set(previousSuppression);
            }
        }
    }

    private void removeCompletedMediaSendBatch(final String batchId, final MediaSendBatch batch) {
        if (batch.isComplete()) {
            mediaSendBatches.remove(batchId, batch);
        }
    }

    private static boolean isMediaSendBatchMime(@Nullable final String mimeType) {
        return mimeType != null && (mimeType.startsWith("image/") || mimeType.startsWith("video/"));
    }

    private static void configureLocalMediaGroup(
            final Message message, @Nullable final String mediaGroupId) {
        message.setMediaGroupId(mediaGroupId);
    }

    public Conversation find(final Account account, final Jid jid, final Jid counterpart) {
        return find(getConversations(), account, jid, counterpart);
    }

    public List<Conversation> findAll(final Account account, final Jid jid) {
        return findAll(getConversations(), account, jid);
    }

    public boolean isMuc(final Account account, final Jid jid) {
        final Conversation c = find(account, jid, null);
        return c != null && c.getMode() == Conversational.MODE_MULTI;
    }

    public void search(
            final List<String> term,
            final String uuid,
            final OnSearchResultsAvailable onSearchResultsAvailable) {
        MessageSearchTask.search(this, term, uuid, onSearchResultsAvailable);
    }

    @Override
    public int onStartCommand(final Intent intent, int flags, int startId) {
        final String action = Strings.nullToEmpty(intent == null ? null : intent.getAction());
        final PushDeliveryDiagnostics.WakeTrace foregroundWake=ACTION_FOSS_PUSH_WAKE.equals(action)
                ?PushDeliveryDiagnostics.wakeTrace(intent.getExtras()):null;
        if (ACTION_FOSS_PUSH_WAKE.equals(action)) PushDeliveryDiagnostics.record(this,
                PushDeliveryDiagnostics.Event.WAKE_SERVICE_ENTERED,PushDeliveryDiagnostics.Reason.NONE,foregroundWake);
        final boolean needsForegroundService =
                intent != null
                        && intent.getBooleanExtra(
                                SystemEventReceiver.EXTRA_NEEDS_FOREGROUND_SERVICE, false);
        if (needsForegroundService) {
            Log.d(
                    Config.LOGTAG,
                    "toggle forced foreground service after receiving event (action="
                            + action
                            + ")");
            toggleForegroundService(true,foregroundWake);
        }
        final String uuid = intent == null ? null : intent.getStringExtra("uuid");
        switch (action) {
            case QuickConversationsService.SMS_RETRIEVED_ACTION:
                mQuickConversationsService.handleSmsReceived(intent);
                break;
            case ConnectivityManager.CONNECTIVITY_ACTION:
                {
                    final ConnectivityManager connectivityManager =
                            ContextCompat.getSystemService(this, ConnectivityManager.class);
                    final Network activeNetwork =
                            connectivityManager == null
                                    ? null
                                    : connectivityManager.getActiveNetwork();
                    handleActiveNetworkChange(activeNetwork, "broadcast");
                    break;
                }
            case Intent.ACTION_SHUTDOWN:
                logoutAndSave(true);
                return START_NOT_STICKY;
            case ACTION_CLEAR_MESSAGE_NOTIFICATION:
                mNotificationExecutor.execute(
                        () -> {
                            try {
                                final Conversation c = findConversationByUuid(uuid);
                                if (c != null) {
                                    mNotificationService.clearMessages(c);
                                } else {
                                    mNotificationService.clearMessages();
                                }
                                restoredFromDatabaseLatch.await();

                            } catch (InterruptedException e) {
                                Log.d(
                                        Config.LOGTAG,
                                        "unable to process clear message notification");
                            }
                        });
                break;
            case ACTION_CLEAR_MISSED_CALL_NOTIFICATION:
                mNotificationExecutor.execute(
                        () -> {
                            try {
                                final Conversation c = findConversationByUuid(uuid);
                                if (c != null) {
                                    mNotificationService.clearMissedCalls(c);
                                } else {
                                    mNotificationService.clearMissedCalls();
                                }
                                restoredFromDatabaseLatch.await();

                            } catch (InterruptedException e) {
                                Log.d(
                                        Config.LOGTAG,
                                        "unable to process clear missed call notification");
                            }
                        });
                break;
            case ACTION_DISMISS_CALL:
                {
                    if (intent == null) {
                        break;
                    }
                    final String sessionId =
                            intent.getStringExtra(RtpSessionActivity.EXTRA_SESSION_ID);
                    Log.d(
                            Config.LOGTAG,
                            "received intent to dismiss call with session id " + sessionId);
                    mJingleConnectionManager.rejectRtpSession(sessionId);
                    break;
                }
            case TorServiceUtils.ACTION_STATUS:
                final String status =
                        intent == null ? null : intent.getStringExtra(TorServiceUtils.EXTRA_STATUS);
                // TODO port and host are in 'extras' - but this may not be a reliable source?
                if ("ON".equals(status)) {
                    handleOrbotStartedEvent();
                    return START_STICKY;
                }
                break;
            case ACTION_END_CALL:
                {
                    if (intent == null) {
                        break;
                    }
                    final String sessionId =
                            intent.getStringExtra(RtpSessionActivity.EXTRA_SESSION_ID);
                    Log.d(
                            Config.LOGTAG,
                            "received intent to end call with session id " + sessionId);
                    mJingleConnectionManager.endRtpSession(sessionId);
                }
                break;
            case ACTION_PROVISION_ACCOUNT:
                {
                    if (intent == null) {
                        break;
                    }
                    final String address = intent.getStringExtra("address");
                    final String password = intent.getStringExtra("password");
                    if (QuickConversationsService.isQuicksy()
                            || Strings.isNullOrEmpty(address)
                            || Strings.isNullOrEmpty(password)) {
                        break;
                    }
                    provisionAccount(address, password);
                    break;
                }
            case ACTION_DISMISS_ERROR_NOTIFICATIONS:
                dismissErrorNotifications();
                break;
            case ACTION_TRY_AGAIN:
                resetAllAttemptCounts(false, true);
                break;
            case ACTION_REPLY_TO_CONVERSATION:
                final Bundle remoteInput =
                        intent == null ? null : RemoteInput.getResultsFromIntent(intent);
                if (remoteInput == null) {
                    break;
                }
                final CharSequence body = remoteInput.getCharSequence("text_reply");
                final boolean dismissNotification =
                        intent.getBooleanExtra("dismiss_notification", false);
                final String lastMessageUuid = intent.getStringExtra("last_message_uuid");
                if (body == null || body.length() <= 0) {
                    break;
                }
                mNotificationExecutor.execute(
                        () -> {
                            try {
                                restoredFromDatabaseLatch.await();
                                final Conversation c = findConversationByUuid(uuid);
                                if (c != null) {
                                    directReply(
                                            c,
                                            body.toString(),
                                            lastMessageUuid,
                                            dismissNotification);
                                }
                            } catch (InterruptedException e) {
                                Log.d(Config.LOGTAG, "unable to process direct reply");
                            }
                        });
                break;
            case ACTION_MARK_AS_READ:
                mNotificationExecutor.execute(
                        () -> {
                            final Conversation c = findConversationByUuid(uuid);
                            if (c == null) {
                                Log.d(
                                        Config.LOGTAG,
                                        "received mark read intent for unknown conversation ("
                                                + uuid
                                                + ")");
                                return;
                            }
                            try {
                                restoredFromDatabaseLatch.await();
                                sendReadMarker(c, null);
                            } catch (InterruptedException e) {
                                Log.d(
                                        Config.LOGTAG,
                                        "unable to process notification read marker for"
                                                + " conversation "
                                                + c.getName());
                            }
                        });
                break;
            case ACTION_SNOOZE:
                mNotificationExecutor.execute(
                        () -> {
                            final Conversation c = findConversationByUuid(uuid);
                            if (c == null) {
                                Log.d(
                                        Config.LOGTAG,
                                        "received snooze intent for unknown conversation ("
                                                + uuid
                                                + ")");
                                return;
                            }
                            c.setMutedTill(System.currentTimeMillis() + 30 * 60 * 1000);
                            mNotificationService.clearMessages(c);
                            updateConversation(c);
                        });
            case AudioManager.RINGER_MODE_CHANGED_ACTION:
            case NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED:
                break;
            case Intent.ACTION_SCREEN_ON:
                deactivateGracePeriod();
                break;
            case Intent.ACTION_USER_PRESENT:
            case Intent.ACTION_SCREEN_OFF:
                break;
            case ACTION_FCM_TOKEN_REFRESH:
                refreshAllFcmTokens();
                break;
            case ACTION_RENEW_UNIFIED_PUSH_ENDPOINTS:
                if (intent == null) {
                    break;
                }
                final String instance = intent.getStringExtra("instance");
                final String application = intent.getStringExtra("application");
                final Messenger messenger = intent.getParcelableExtra("messenger");
                final UnifiedPushBroker.PushTargetMessenger pushTargetMessenger;
                if (messenger != null && application != null && instance != null) {
                    pushTargetMessenger =
                            new UnifiedPushBroker.PushTargetMessenger(
                                    new UnifiedPushDatabase.PushTarget(application, instance),
                                    messenger);
                    Log.d(Config.LOGTAG, "found push target messenger");
                } else {
                    pushTargetMessenger = null;
                }
                final Optional<UnifiedPushBroker.Transport> transport =
                        renewUnifiedPushEndpoints(pushTargetMessenger);
                if (instance != null && transport.isPresent()) {
                    unifiedPushBroker.rebroadcastEndpoint(messenger, instance, transport.get());
                }
                break;
            case ACTION_IDLE_PING:
                scheduleNextIdlePing();
                break;
            case ACTION_SECURE_CONTENT_UNLOCKED:
                scheduleResidentProtectedTextRehydrateAfterCryptoUnlock();
                scheduleSecureContentRelationBackfill();
                break;
            case ACTION_FCM_MESSAGE_RECEIVED:
                Log.d(Config.LOGTAG, "push message arrived in service. account");
                break;
            case ACTION_FOSS_PUSH_ENDPOINT:
                if (intent != null) {
                    mPushManagementService.onEndpoint(
                            intent.getStringExtra("token"), intent.getStringExtra("endpoint"));
                }
                break;
            case ACTION_FOSS_PUSH_FAILED:
                if (intent != null) mPushManagementService.onFailed(
                        intent.getStringExtra("token"), intent.getStringExtra("reason"));
                break;
            case ACTION_FOSS_PUSH_RENEW:
                if (intent != null) mPushManagementService.onRenewal(
                        intent.getStringExtra("push_account_uuid"), intent.getStringExtra("generation"));
                break;
            case ACTION_FOSS_PUSH_AUTO_RETRY:
                if (intent != null) mPushManagementService.onAutoRetry(
                        intent.getStringExtra("push_account_uuid"), intent.getStringExtra("push_retry_owner"));
                break;
            case ACTION_FOSS_PUSH_REVOKED:
                if (intent != null) mPushManagementService.onActiveUnregistered(
                        intent.getStringExtra("token"));
                break;
            case ACTION_FOSS_PUSH_UNAVAILABLE:
                if (intent != null) mPushManagementService.onUnavailable(
                        intent.getStringExtra("token"));
                break;
            case ACTION_FOSS_PUSH_UNREGISTERED:
                if (intent != null) {
                    mPushManagementService.onDistributorUnregistered(intent.getStringExtra("token"));
                }
                break;
            case ACTION_QUICK_LOG:
                final String message = intent == null ? null : intent.getStringExtra("message");
                if (message != null && Config.QUICK_LOG) {
                    quickLog(message);
                }
                break;
            case Intent.ACTION_SEND:
                final Uri uri = intent == null ? null : intent.getData();
                if (uri != null) {
                    Log.d(Config.LOGTAG, "received uri permission for " + uri);
                }
                return START_STICKY;
            case ACTION_TEMPORARILY_DISABLE:
                toggleSoftDisabled(true);
                if (checkListeners()) {
                    stopSelf();
                }
                return START_NOT_STICKY;
        }
        final var extras = intent == null ? null : intent.getExtras();
        try {
            internalPingExecutor.execute(ContentPersistenceDiagnostics.worker(
                    Stage.SERVICE_ACCOUNT_STATE, () -> manageAccountConnectionStates(action, extras)));
        } catch (final RejectedExecutionException e) {
            Log.e(Config.LOGTAG, "can not schedule connection states manager");
        }
        if (SystemClock.elapsedRealtime() - mLastExpiryRun.get() >= Config.EXPIRY_INTERVAL) {
            expireOldMessages();
        }
        return START_STICKY;
    }

    private void quickLog(final String message) {
        if (Strings.isNullOrEmpty(message)) {
            return;
        }
        ShareUtil.share(getApplication(), message);
    }

    private void manageAccountConnectionStatesInternal() {
        manageAccountConnectionStates(ACTION_INTERNAL_PING, null);
    }

    private synchronized void manageAccountConnectionStates(
            final String action, final Bundle extras) {
        final PushDeliveryDiagnostics.WakeTrace wakeTrace=ACTION_FOSS_PUSH_WAKE.equals(action)
                ?PushDeliveryDiagnostics.wakeTrace(extras):null;
        if (isSecureConnectivityBlocked()) {
            if (ACTION_FOSS_PUSH_WAKE.equals(action)) PushDeliveryDiagnostics.record(this,
                    PushDeliveryDiagnostics.Event.WAKE_DEFERRED,PushDeliveryDiagnostics.Reason.CRYPTO_LOCKED,wakeTrace);
            enforceSecureConnectivityBlocked();
            return;
        }
        scheduleResidentProtectedTextRehydrateAfterCryptoUnlock();
        final var accountSecretHydration =
                new AccountSecretMigrationCoordinatorV1(getApplicationContext(), databaseBackend);
        final HashSet<Account> accountsWithUnavailableSecrets = new HashSet<>();
        for (final Account account : accounts) {
            if (!account.isSecretVaultHydrated()) {
                try {
                    final var outcome = accountSecretHydration.hydrate(account);
                    if (outcome == AccountSecretMigrationOutcomeV1.LOCKED_OR_UNAVAILABLE
                            || outcome == AccountSecretMigrationOutcomeV1.FAILED) {
                        accountsWithUnavailableSecrets.add(account);
                        Log.w(
                                Config.LOGTAG,
                                "protected account secrets unavailable; deferring one account");
                    }
                } catch (final RuntimeException | AssertionError e) {
                    accountsWithUnavailableSecrets.add(account);
                    Log.e(
                            Config.LOGTAG,
                            "protected account secret hydration failed; deferring one account",
                            e);
                }
            }
        }
        mPushManagementService.drainControlEvents();
        final String pushedAccountHash = extras == null ? null : extras.getString("account");
        final String fossPushAccountUuid = ACTION_FOSS_PUSH_WAKE.equals(action) && extras != null
                ? extras.getString("push_account_uuid") : null;
        final boolean interactive = java.util.Objects.equals(ACTION_TRY_AGAIN, action);
        WakeLockHelper.acquire(wakeLock);
        boolean pingNow =
                ConnectivityManager.CONNECTIVITY_ACTION.equals(action)
                        || (Config.POST_CONNECTIVITY_CHANGE_PING_INTERVAL > 0
                                && ACTION_POST_CONNECTIVITY_CHANGE.equals(action));
        final HashSet<Account> pingCandidates = new HashSet<>();
        final String androidId = pushedAccountHash == null ? null : PhoneHelper.getAndroidId(this);
        for (final Account account : accounts) {
            if (accountsWithUnavailableSecrets.contains(account)) {
                if (ACTION_FOSS_PUSH_WAKE.equals(action)) PushDeliveryDiagnostics.record(this,
                        PushDeliveryDiagnostics.Event.WAKE_DEFERRED,PushDeliveryDiagnostics.Reason.SECRETS_UNAVAILABLE,wakeTrace);
                enforceSecureConnectivityBlocked(account);
                continue;
            }
            try {
                final boolean pendingFossWake=mPushManagementService.consumePendingWake(account);
                final boolean deferredFossWake = pendingFossWake && hasInternetConnection();
                if (pendingFossWake && !deferredFossWake) PushDeliveryDiagnostics.record(this,
                        PushDeliveryDiagnostics.Event.WAKE_DEFERRED,PushDeliveryDiagnostics.Reason.NO_NETWORK,wakeTrace);
                else if (pendingFossWake && account.getStatus()==Account.State.CONNECTING)
                    PushDeliveryDiagnostics.record(this,PushDeliveryDiagnostics.Event.WAKE_DEFERRED,
                            PushDeliveryDiagnostics.Reason.CONNECTING,wakeTrace);
                final boolean pushWasMeantForThisAccount =
                        (fossPushAccountUuid != null
                                && fossPushAccountUuid.equals(account.getUuid()))
                        || deferredFossWake
                        || androidId != null
                                && CryptoHelper.getAccountFingerprint(account, androidId)
                                        .equals(pushedAccountHash);
                pingNow |=
                        processAccountState(
                                account,
                                interactive,
                                "ui".equals(action),
                                pushWasMeantForThisAccount,
                                pingCandidates,fossPushAccountUuid!=null && fossPushAccountUuid.equals(account.getUuid())
                                        ?wakeTrace:null);
                mPushManagementService.confirmPendingWake(account);
            } catch (final RuntimeException | AssertionError e) {
                Log.e(
                        Config.LOGTAG,
                        "account connection processing failed; keeping other accounts alive",
                        e);
                enforceSecureConnectivityBlocked(account);
            }
        }
        if (pingNow) {
            for (final Account account : pingCandidates) {
                final var connection = account.getXmppConnection();
                final boolean lowTimeout = isInLowPingTimeoutMode(account);
                final var delta =
                        (SystemClock.elapsedRealtime() - connection.getLastPacketReceived())
                                / 1000L;
                connection.sendPing();
                Log.d(
                        Config.LOGTAG,
                        String.format(
                                "%s: send ping (action=%s,lowTimeout=%s,interval=%s)",
                                account.getJid().asBareJid(), action, lowTimeout, delta));
                scheduleWakeUpCall(
                        lowTimeout ? Config.LOW_PING_TIMEOUT : Config.PING_TIMEOUT,
                        account.getUuid().hashCode());
            }
        }
        WakeLockHelper.release(wakeLock);
        scheduleSecureSearchRepair();
    }

    private void scheduleSecureSearchRepair() {
        requestSecureSearchRepair(0L, false);
    }

    // Called by the crypto runtime after activation/unlock. Memory-only: no crypto or DB call.
    private void requestSecureSearchRepairAfterUnlock() {
        requestSecureSearchRepair(0L, true);
    }

    // Called after a durable initial publication. No message, plaintext, crypto or DB access.
    private void requestSecureSearchRepairAfterPublication() {
        if (Config.SCS_ASYNC_INITIAL_SEARCH_INDEX) {
            requestSecureSearchRepair(SecureSearchRepairWake.SLICE_DELAY_MS, true);
        }
    }

    private void requestSecureSearchRepair(final long minimumDelayMs, final boolean wake) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT || destroyed
                || restoredFromDatabaseLatch.getCount() != 0) return;
        final long restored = messageRestoreCompletedAt.get();
        if (restored <= 0L) return; // startup restore independently schedules the initial scan
        final long now = SystemClock.elapsedRealtime();
        final long delay = Math.max(minimumDelayMs,
                SECURE_SEARCH_REPAIR_STARTUP_GRACE_MS - (now - restored));
        enqueueSecureSearchRepair(secureSearchRepairWake.request(now, delay, wake));
    }

    /** Only the state machine can reserve a timer. Completion retains ownership of continuations. */
    private void enqueueSecureSearchRepair(final long delayMs) {
        if (delayMs == SecureSearchRepairWake.NO_SCHEDULE || destroyed) return;
        try {
            secureSearchRepairExecutor.schedule(() -> {
                if (!secureSearchRepairWake.started(SystemClock.elapsedRealtime())) return;
                SecureSearchRepairWake.Next next = SecureSearchRepairWake.Next.BACKOFF;
                final var repairTrace = ContentPersistenceDiagnostics.beginSearchRepairRun(this::isUiInForeground);
                final long started = SystemClock.elapsedRealtime();
                try {
                    next = runSecureSearchRepairBatch();
                    // Slow optional work must not immediately start another writer slice.
                    // This is a cooldown, not a deadline or cancellation of a native call.
                    if (next != SecureSearchRepairWake.Next.IDLE && SystemClock.elapsedRealtime() - started >= 2_000L) {
                        ContentPersistenceDiagnostics.searchCount(
                                ContentPersistenceDiagnostics.SearchStage.REPAIR_SLOW_SLICE_BACKOFF, 1);
                        next = SecureSearchRepairWake.Next.BACKOFF;
                    }
                } catch (final RuntimeException unavailable) {
                    Log.w(Config.LOGTAG, "background secure search repair failed");
                } finally {
                    try {
                        ContentPersistenceDiagnostics.endSearchRepairRun(repairTrace, this::isUiInForeground);
                    } finally {
                        enqueueSecureSearchRepair(secureSearchRepairWake.finished(
                                next, SystemClock.elapsedRealtime()));
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (final RejectedExecutionException stopped) {
            // This executor has no bounded rejection queue; rejection means shutdown.
            secureSearchRepairWake.stop();
        }
    }

    // The autonomous worker must not bypass the existing durable inactivity policy.
    private boolean secureSearchRepairCryptoAvailable() {
        return !destroyed && !InactiveDevicePrivacyRuntimeV1.evaluateForService(getApplicationContext())
                && SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(getApplicationContext());
    }

    // P1.2 search debt belongs to retained local accounts, even when XMPP is disabled.
    // Keep the old repair-only account policy when the feature flag is disabled.
    static boolean permitsSecureSearchRepairAccount(final Account account,
            final boolean locallyAvailable, final boolean asyncInitial) {
        return locallyAvailable && account != null && (asyncInitial || account.isConnectionEnabled());
    }

    private boolean isSecureSearchRepairAccountEligible(final Account account) {
        return permitsSecureSearchRepairAccount(account, isSecureContentAccountAvailableForMutation(account),
                Config.SCS_ASYNC_INITIAL_SEARCH_INDEX);
    }

    private SecureSearchRepairWake.Next runSecureSearchRepairBatch() {
        if (SecureSearchRepairPressure.pending()) {
            ContentPersistenceDiagnostics.searchCount(
                    ContentPersistenceDiagnostics.SearchStage.REPAIR_PRIORITY_BACKOFF, 1);
            return SecureSearchRepairWake.Next.BACKOFF;
        }
        if (!secureSearchRepairCryptoAvailable()) return SecureSearchRepairWake.Next.IDLE;
        final SecureMessagePayloadCoordinator coordinator;
        synchronized (secureSearchRepairPreparationLock) {
            if (destroyed) return SecureSearchRepairWake.Next.IDLE;
            coordinator = getSecureMessagePayloadCoordinator();
        }
        if (!(coordinator instanceof DatabaseSecureMessagePayloadCoordinator repairCoordinator)) {
            return SecureSearchRepairWake.Next.BACKOFF;
        }
        if (accounts == null || accounts.isEmpty()) return SecureSearchRepairWake.Next.IDLE;

        final List<Account> eligibleAccounts = new ArrayList<>();
        for (final Account account : accounts) {
            if (isSecureSearchRepairAccountEligible(account)) {
                eligibleAccounts.add(account);
            }
        }
        if (eligibleAccounts.isEmpty()) return SecureSearchRepairWake.Next.IDLE;
        final long cursor = secureSearchRepairAccountCursor.getAndIncrement();
        final int start = (int) Math.floorMod(cursor, (long) eligibleAccounts.size());
        boolean retry = false;
        for (int offset = 0; offset < eligibleAccounts.size(); ++offset) {
            if (SecureSearchRepairPressure.pending()) {
                ContentPersistenceDiagnostics.searchCount(
                        ContentPersistenceDiagnostics.SearchStage.REPAIR_PRIORITY_BACKOFF, 1);
                return SecureSearchRepairWake.Next.BACKOFF;
            }
            if (!secureSearchRepairCryptoAvailable()) return SecureSearchRepairWake.Next.IDLE;
            final Account account = eligibleAccounts.get((start + offset) % eligibleAccounts.size());
            // No crypto-monitor or database calls in the per-token admission supplier.
            final BooleanSupplier admission = () -> !destroyed && isSecureSearchRepairAccountEligible(account);
            final SecureMessageSearchRepairResult repair;
            synchronized (secureSearchRepairPreparationLock) {
                if (!admission.getAsBoolean()) continue;
                // One atomic message per slice. The existing wake state machine retains
                // durable debt, pacing, account rotation and cooldown ownership.
                repair = repairCoordinator.repairSearchIndexBatch(
                        account.getUuid(), 1, admission, secureSearchRepairLock);
            }
            if (repair.getSelected() > 0) {
                Log.d(Config.LOGTAG, "secure search repair selected=" + repair.getSelected()
                        + " repaired=" + repair.getRepaired() + " rejected=" + repair.getRejected()
                        + " failed=" + repair.getFailed());
            }
            // The final cursor page can be empty even when earlier candidates failed.
            retry |= repair.getRetry() || repair.getFailed() > 0;
            if (retry && repair.getRepaired() == 0) return SecureSearchRepairWake.Next.BACKOFF;
            if (repair.getMore() || repair.getRepaired() > 0) return SecureSearchRepairWake.Next.CONTINUE;
        }
        return retry ? SecureSearchRepairWake.Next.BACKOFF : SecureSearchRepairWake.Next.IDLE;
    }

    private void handleOrbotStartedEvent() {
        for (final Account account : accounts) {
            if (account.getStatus() == Account.State.TOR_NOT_AVAILABLE) {
                reconnectAccount(account, true, false);
            }
        }
    }

    private boolean processAccountState(
            final Account account,
            final boolean interactive,
            final boolean isUiAction,
            final boolean isAccountPushed,
            final HashSet<Account> pingCandidates,final PushDeliveryDiagnostics.WakeTrace wake) {
        if (!account.getStatus().isAttemptReconnect()) {
            return false;
        }
        if (isNetworkTransitionGraceActive()) {
            if(wake!=null)PushDeliveryDiagnostics.record(this,PushDeliveryDiagnostics.Event.WAKE_DEFERRED,
                    PushDeliveryDiagnostics.Reason.NETWORK_TRANSITION,wake);
            return false;
        }
        final var requestCode = account.getUuid().hashCode();
        if (!hasInternetConnection()) {
            account.setStatus(Account.State.NO_INTERNET);
            statusListener.onStatusChanged(account);
        } else {
            if (account.getStatus() == Account.State.NO_INTERNET) {
                account.setStatus(Account.State.OFFLINE);
                statusListener.onStatusChanged(account);
            }
            if (account.getStatus() == Account.State.ONLINE) {
                synchronized (mLowPingTimeoutMode) {
                    long lastReceived = account.getXmppConnection().getLastPacketReceived();
                    long lastSent = account.getXmppConnection().getLastPingSent();
                    long pingInterval = getPingIntervalMillis(account, isUiAction);
                    long msToNextPing =
                            (Math.max(lastReceived, lastSent) + pingInterval)
                                    - SystemClock.elapsedRealtime();
                    int pingTimeout =
                            mLowPingTimeoutMode.contains(account.getJid().asBareJid())
                                    ? Config.LOW_PING_TIMEOUT * 1000
                                    : Config.PING_TIMEOUT * 1000;
                    long pingTimeoutIn = (lastSent + pingTimeout) - SystemClock.elapsedRealtime();
                    if (lastSent > lastReceived) {
                        if (pingTimeoutIn < 0) {
                            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": ping timeout");
                            if(wake!=null)PushDeliveryDiagnostics.record(this,PushDeliveryDiagnostics.Event.XMPP_RECONNECT_REQUESTED,
                                    PushDeliveryDiagnostics.Reason.PING_DEADLINE,wake);
                            this.reconnectAccount(account, true, interactive);
                        } else {
                            if(wake!=null)PushDeliveryDiagnostics.record(this,PushDeliveryDiagnostics.Event.WAKE_DEFERRED,
                                    PushDeliveryDiagnostics.Reason.WAITING_FOR_PING,wake);
                            this.scheduleWakeUpCall(pingTimeoutIn, requestCode);
                        }
                    } else {
                        pingCandidates.add(account);
                        if (isAccountPushed) {
                            if (mLowPingTimeoutMode.add(account.getJid().asBareJid())) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": entering low ping timeout mode");
                            }
                            return true;
                        } else if (msToNextPing <= 0) {
                            return true;
                        } else {
                            this.scheduleWakeUpCall(msToNextPing, requestCode);
                            if (mLowPingTimeoutMode.remove(account.getJid().asBareJid())) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": leaving low ping timeout mode");
                            }
                        }
                    }
                }
            } else if (account.getStatus() == Account.State.OFFLINE) {
                if(wake!=null)PushDeliveryDiagnostics.record(this,PushDeliveryDiagnostics.Event.XMPP_RECONNECT_REQUESTED,
                        PushDeliveryDiagnostics.Reason.OFFLINE,wake);
                reconnectAccount(account, true, interactive);
            } else if (account.getStatus() == Account.State.CONNECTING) {
                final var connection = account.getXmppConnection();
                final var connectionTimeout = connection.getConnectionDeadlineRemaining();
                final var discoDuration = connection.getDiscoDuration();
                final var discoTimeout = Config.CONNECT_DISCO_TIMEOUT * 1000L - discoDuration;
                if (connectionTimeout <= 0) {
                    connection.triggerConnectionTimeout();
                } else if (discoTimeout < 0) {
                    connection.sendDiscoTimeout();
                    scheduleWakeUpCall(discoTimeout, requestCode);
                } else {
                    scheduleWakeUpCall(Math.min(connectionTimeout, discoTimeout), requestCode);
                }
            } else {
                final boolean aggressive =
                        account.getStatus() == Account.State.SEE_OTHER_HOST
                                || hasJingleRtpConnection(account);
                if (account.getXmppConnection().getTimeToNextAttempt(aggressive) <= 0) {
                    reconnectAccount(account, true, interactive);
                }
            }
        }
        return false;
    }

    private void toggleSoftDisabled(final boolean softDisabled) {
        for (final Account account : this.accounts) {
            if (account.isEnabled()) {
                if (account.setOption(Account.OPTION_SOFT_DISABLED, softDisabled)) {
                    updateAccount(account);
                }
            }
        }
    }

    public boolean processUnifiedPushMessage(
            final Account account, final Jid transport, final Element push) {
        return unifiedPushBroker.processPushMessage(account, transport, push);
    }

    public void reinitializeMuclumbusService() {
        mChannelDiscoveryService.initializeMuclumbusService();
    }

    public void discoverChannels(
            String query,
            ChannelDiscoveryService.Method method,
            ChannelDiscoveryService.OnChannelSearchResultsFound onChannelSearchResultsFound) {
        mChannelDiscoveryService.discover(
                Strings.nullToEmpty(query).trim(), method, onChannelSearchResultsFound);
    }

    public boolean isDataSaverDisabled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return true;
        }
        final ConnectivityManager connectivityManager = getSystemService(ConnectivityManager.class);
        return !Compatibility.isActiveNetworkMetered(connectivityManager)
                || Compatibility.getRestrictBackgroundStatus(connectivityManager)
                        == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED;
    }

    public Map<Integer, Integer> getMessagesCountGroupByDay(
            String conversationUuid, int year, int month) {
        return databaseBackend.getMessagesCountGroupByDay(conversationUuid, year, month);
    }

    private void directReply(
            final Conversation conversation,
            final String body,
            final String lastMessageUuid,
            final boolean dismissAfterReply) {
        final Message inReplyTo =
                lastMessageUuid == null ? null : conversation.findMessageWithUuid(lastMessageUuid);
        Message message = new Message(conversation, body, conversation.getNextEncryption());
        if (inReplyTo != null) {
            if (Emoticons.isEmoji(body.toString().replaceAll("\\s", ""))) {
                message = conversation.getReplyTo().react(body.toString().replaceAll("\\s", ""));
            } else {
                message = inReplyTo.reply();
            }
            message.clearFallbacks("urn:xmpp:reply:0");
            message.setBody(body);
            message.setEncryption(conversation.getNextEncryption());
        }
        if (inReplyTo != null && inReplyTo.isPrivateMessage()) {
            Message.configurePrivateMessage(message, inReplyTo.getCounterpart());
        }
        message.markUnread();
        sendMessage(message);
        if (dismissAfterReply) {
            markRead(conversation, true);
        } else {
            mNotificationService.pushFromDirectReply(message);
        }
    }

    private boolean dndOnSilentMode() {
        return getBooleanPreference(AppSettings.DND_ON_SILENT_MODE, R.bool.dnd_on_silent_mode);
    }

    private boolean manuallyChangePresence() {
        return getBooleanPreference(
                AppSettings.MANUALLY_CHANGE_PRESENCE, R.bool.manually_change_presence);
    }

    private boolean treatVibrateAsSilent() {
        return getBooleanPreference(
                AppSettings.TREAT_VIBRATE_AS_SILENT, R.bool.treat_vibrate_as_silent);
    }

    private boolean awayWhenScreenLocked() {
        return getBooleanPreference(
                AppSettings.AWAY_WHEN_SCREEN_IS_OFF, R.bool.away_when_screen_off);
    }

    private String getCompressPicturesPreference() {
        return getPreferences()
                .getString(
                        "picture_compression",
                        getResources().getString(R.string.picture_compression));
    }

    private Presence.Status getTargetPresence() {
        if (dndOnSilentMode() && isPhoneSilenced()) {
            return Presence.Status.DND;
        } else if (awayWhenScreenLocked() && isScreenLocked()) {
            return Presence.Status.AWAY;
        } else {
            return Presence.Status.ONLINE;
        }
    }

    public boolean isScreenLocked() {
        final KeyguardManager keyguardManager = getSystemService(KeyguardManager.class);
        final PowerManager powerManager = getSystemService(PowerManager.class);
        final boolean locked = keyguardManager != null && keyguardManager.isKeyguardLocked();
        final boolean interactive;
        try {
            interactive = powerManager != null && powerManager.isInteractive();
        } catch (final Exception e) {
            return false;
        }
        return locked || !interactive;
    }

    private boolean isPhoneSilenced() {
        final NotificationManager notificationManager = getSystemService(NotificationManager.class);
        final int filter =
                notificationManager == null
                        ? NotificationManager.INTERRUPTION_FILTER_UNKNOWN
                        : notificationManager.getCurrentInterruptionFilter();
        final boolean notificationDnd = filter >= NotificationManager.INTERRUPTION_FILTER_PRIORITY;
        final AudioManager audioManager = getSystemService(AudioManager.class);
        final int ringerMode =
                audioManager == null
                        ? AudioManager.RINGER_MODE_NORMAL
                        : audioManager.getRingerMode();
        try {
            if (treatVibrateAsSilent()) {
                return notificationDnd || ringerMode != AudioManager.RINGER_MODE_NORMAL;
            } else {
                return notificationDnd || ringerMode == AudioManager.RINGER_MODE_SILENT;
            }
        } catch (final Throwable throwable) {
            Log.d(
                    Config.LOGTAG,
                    "platform bug in isPhoneSilenced (" + throwable.getMessage() + ")");
            return notificationDnd;
        }
    }

    private void resetAllAttemptCounts(boolean reallyAll, boolean retryImmediately) {
        Log.d(Config.LOGTAG, "resetting all attempt counts");
        for (Account account : accounts) {
            if (account.hasErrorStatus() || reallyAll) {
                final XmppConnection connection = account.getXmppConnection();
                if (connection != null) {
                    connection.resetAttemptCount(retryImmediately);
                }
            }
            if (account.setShowErrorNotification(true)) {
                mDatabaseWriterExecutor.execute(() -> databaseBackend.updateAccount(account));
            }
        }
        mNotificationService.updateErrorNotification();
    }

    private void dismissErrorNotifications() {
        for (final Account account : this.accounts) {
            if (account.hasErrorStatus()) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid() + ": dismissing error notification");
                if (account.setShowErrorNotification(false)) {
                    mDatabaseWriterExecutor.execute(() -> databaseBackend.updateAccount(account));
                }
            }
        }
    }

    private void expireOldMessages() {
        expireOldMessages(false);
    }

    public void expireOldMessages(final boolean resetHasMessagesLeftOnServer) {
        mLastExpiryRun.set(SystemClock.elapsedRealtime());
        mDatabaseWriterExecutor.execute(
                () -> {
                    final long retentionSeconds = getAutomaticMessageDeletionSeconds();
                    long timestamp = getAutomaticMessageDeletionDate();
                    if (timestamp > 0) {
                        final List<Conversation> conversations = List.copyOf(getConversations());
                        final Map<String, Long> mucCutoffs = new HashMap<>();
                        for (final Conversation room : conversations) {
                            if (!isRootMucConversation(room)) continue;
                            final long cutoff = getMessageArchiveService().mucExpiryFloor(room, timestamp);
                            if (cutoff > 0) {
                                mucCutoffs.put(room.getUuid(), cutoff);
                                final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
                                try {
                                    expireMamCorrectionPayloads(room, cutoff, () -> !destroyed
                                            && retentionSeconds == getAutomaticMessageDeletionSeconds()
                                            && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation));
                                } catch (RuntimeException unavailable) {
                                    Log.w(Config.LOGTAG, "expiration of MAM corrections deferred");
                                }
                            }
                        }
                        databaseBackend.expireOldMessages(timestamp, mucCutoffs);
                        for (final Conversation conversation : conversations) {
                            final long cutoff = isRootMucConversation(conversation)
                                    ? mucCutoffs.getOrDefault(conversation.getUuid(), 0L) : timestamp;
                            if (cutoff > 0) {
                                conversation.expireOldMessages(cutoff);
                                if (isRootMucConversation(conversation) && conversation.hasUnavailableDeferredMamArchive()) {
                                    refreshUnavailableDeferredMamArchive(conversation, () -> !destroyed);
                                }
                            }
                            if (resetHasMessagesLeftOnServer && !conversation.hasUnresolvedMucClear()) {
                                conversation.messagesLoaded.set(true);
                                conversation.setHasMessagesLeftOnServer(true);
                            }
                        }
                        updateConversationUi();
                    }
                });
    }

    private void handleActiveNetworkChange(
            @Nullable final Network activeNetwork, final String reason) {
        final Network previousNetwork = mActiveNetwork.getAndSet(activeNetwork);
        if (Objects.equal(previousNetwork, activeNetwork)) {
            return;
        }
        final long generation = mNetworkTransitionGeneration.incrementAndGet();
        Log.d(
                Config.LOGTAG,
                "active network changed ("
                        + reason
                        + "): "
                        + previousNetwork
                        + " -> "
                        + activeNetwork);
        Resolver.clearCache();
        mRecoveredNetwork.set(null);
        if (activeNetwork == null) {
            mNetworkLossGraceUntil.set(
                    SystemClock.elapsedRealtime() + Config.NETWORK_TRANSITION_GRACE_MS);
            scheduleNetworkTask(
                    () -> finalizeNetworkLoss(generation), Config.NETWORK_TRANSITION_GRACE_MS);
            return;
        }

        mNetworkLossGraceUntil.set(0L);
        final long delay =
                isNetworkValidated(activeNetwork) ? 0L : Config.NETWORK_PROVISIONAL_READY_GRACE_MS;
        scheduleActiveNetworkRecovery(activeNetwork, generation, reason, delay);
    }

    private void handleValidatedActiveNetwork(@NonNull final Network network) {
        final long generation = mNetworkTransitionGeneration.incrementAndGet();
        mNetworkLossGraceUntil.set(0L);
        scheduleActiveNetworkRecovery(network, generation, "validated", 0L);
    }

    private void scheduleActiveNetworkRecovery(
            @NonNull final Network network,
            final long generation,
            @NonNull final String reason,
            final long delayMs) {
        scheduleNetworkTask(
                () -> recoverOnActiveNetwork(network, generation, reason), Math.max(0L, delayMs));
    }

    private void scheduleNetworkTask(final Runnable task, final long delayMs) {
        try {
            internalPingExecutor.schedule(ContentPersistenceDiagnostics.worker(Stage.SERVICE_NETWORK_RECOVERY, task),
                    delayMs, TimeUnit.MILLISECONDS);
        } catch (final RejectedExecutionException e) {
            Log.d(Config.LOGTAG, "network transition ignored while service is shutting down");
        }
    }

    private void recoverOnActiveNetwork(
            @NonNull final Network network, final long generation, @NonNull final String reason) {
        if (generation != mNetworkTransitionGeneration.get()
                || !Objects.equal(mActiveNetwork.get(), network)) {
            Log.d(Config.LOGTAG, "ignoring superseded network recovery for " + network);
            return;
        }
        if (!hasInternetCapability(network)) {
            Log.d(
                    Config.LOGTAG,
                    "active network "
                            + network
                            + " has no INTERNET capability yet; waiting for capabilities");
            return;
        }

        mRecoveredNetwork.set(network);
        mNetworkLossGraceUntil.set(0L);
        if (Config.RESET_ATTEMPT_COUNT_ON_NETWORK_CHANGE) {
            // A newly selected Android default network is a new transport opportunity. Give it one
            // immediate attempt instead of inheriting backoff accumulated on the old path.
            resetAllAttemptCounts(true, true);
        }
        for (final Account account : accounts) {
            final Account.State state = account.getStatus();
            if (state == Account.State.ONLINE || state == Account.State.CONNECTING) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": reconnecting on active network "
                                + network
                                + " ("
                                + reason
                                + ")");
                // Forced socket close intentionally preserves XEP-0198 streamId and stanza queue.
                reconnectAccount(account, true, false);
            }
        }
        manageAccountConnectionStatesInternal();
        if (Config.POST_CONNECTIVITY_CHANGE_PING_INTERVAL > 0) {
            schedulePostConnectivityChange();
        }
    }

    private void finalizeNetworkLoss(final long generation) {
        if (generation != mNetworkTransitionGeneration.get() || mActiveNetwork.get() != null) {
            return;
        }
        mNetworkLossGraceUntil.set(0L);
        if (hasInternetConnection()) {
            manageAccountConnectionStatesInternal();
            return;
        }
        for (final Account account : accounts) {
            final Account.State state = account.getStatus();
            if (state == Account.State.ONLINE || state == Account.State.CONNECTING) {
                synchronized (account) {
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": network transition grace expired; closing stale socket");
                    disconnect(account, true);
                    account.getRoster().clearPresences();
                    account.setStatus(Account.State.NO_INTERNET);
                    statusListener.onStatusChanged(account);
                }
            }
        }
    }

    private boolean isNetworkTransitionGraceActive() {
        return SystemClock.elapsedRealtime() < mNetworkLossGraceUntil.get();
    }

    private boolean hasInternetCapability(@NonNull final Network network) {
        final ConnectivityManager cm =
                ContextCompat.getSystemService(this, ConnectivityManager.class);
        if (cm == null) {
            return true;
        }
        try {
            final NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
            return capabilities != null
                    && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (final RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to inspect active network capabilities", e);
            return true;
        }
    }

    private boolean isNetworkValidated(@NonNull final Network network) {
        final ConnectivityManager cm =
                ContextCompat.getSystemService(this, ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        try {
            final NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
            return capabilities != null
                    && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (final RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to inspect network validation", e);
            return false;
        }
    }

    public boolean hasInternetConnection() {
        final ConnectivityManager cm =
                ContextCompat.getSystemService(this, ConnectivityManager.class);
        if (cm == null) {
            return true; // if internet connection can not be checked it is probably best to just
            // try
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                final Network activeNetwork = cm.getActiveNetwork();
                final NetworkCapabilities capabilities =
                        activeNetwork == null ? null : cm.getNetworkCapabilities(activeNetwork);
                return capabilities != null
                        && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                final NetworkInfo networkInfo = cm.getActiveNetworkInfo();
                return networkInfo != null
                        && (networkInfo.isConnected()
                                || networkInfo.getType() == ConnectivityManager.TYPE_ETHERNET);
            }
        } catch (final RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to check for internet connection", e);
            return true; // if internet connection can not be checked it is probably best to just
            // try
        }
    }

    @SuppressLint("TrulyRandom")
    @Override
    public void onCreate() {
        mPushManagementService = new PushManagementService(this);
        mNotificationService.initialize();
        SecureContentCryptoSessionRuntimeV1.addPublicationAvailabilityListener(secureSearchRepairAvailabilityListener);
        final android.app.Application application = getApplication();
        if (application instanceof Conversations) {
            ((Conversations) application).addUiStateListener(mUiStateListener);
        }
        LibIdnXmppStringprep.setup();
        if (Compatibility.runsTwentySix()) {
            mNotificationService.initializeChannels();
        }
        mChannelDiscoveryService.initializeMuclumbusService();
        mForceDuringOnCreate.set(Compatibility.runsAndTargetsTwentySix(this));
        toggleForegroundService();
        OmemoSetting.load(this);
        try {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        } catch (Throwable throwable) {
            Log.e(Config.LOGTAG, "unable to initialize security provider", throwable);
        }
        updateMemorizingTrustManager();
        final int maxMemory = (int) (Runtime.getRuntime().maxMemory() / 1024);
        final int cacheSize = maxMemory / 8;
        this.mBitmapCache =
                new LruCache<String, Bitmap>(cacheSize) {
                    @Override
                    protected int sizeOf(final String key, final Bitmap bitmap) {
                        return bitmap.getByteCount() / 1024;
                    }
                };

        this.mDrawableCache =
                new LruCache<String, Drawable>(cacheSize) {
                    @Override
                    protected int sizeOf(final String key, final Drawable drawable) {
                        if (drawable instanceof BitmapDrawable) {
                            Bitmap bitmap = ((BitmapDrawable) drawable).getBitmap();
                            if (bitmap == null) return 1024;

                            return bitmap.getByteCount() / 1024;
                        } else {
                            return drawable.getIntrinsicWidth()
                                    * drawable.getIntrinsicHeight()
                                    * 40
                                    / 1024;
                        }
                    }
                };
        if (mLastActivity == 0) {
            mLastActivity =
                    getPreferences().getLong(SETTING_LAST_ACTIVITY_TS, System.currentTimeMillis());
        }

        Log.d(Config.LOGTAG, "initializing database...");
        this.databaseBackend = DatabaseBackendProvider.getInstance(getApplicationContext());
        Log.d(Config.LOGTAG, "restoring accounts...");
        this.accounts = databaseBackend.getAccounts();
        retireLegacyDeviceConfirmationState();
        // Do not migrate/hydrate Account Secret Vault state from Service.onCreate().
        // Startup must first recover the durable High Security transaction state and bring the UI
        // up without performing protected writes on the main service thread. Account secrets are
        // hydrated transactionally in manageAccountConnectionStates(), immediately before an
        // account is allowed to connect.
        if (!InactiveDeviceDeactivationRecoveryCoordinatorV1.recoverIfNeeded(
                getApplicationContext(), databaseBackend)) {
            Log.w(Config.LOGTAG, "inactive-device deactivation recovery remains unresolved");
        }
        if (!InactiveDeviceActivationRecoveryCoordinatorV1.recoverIfNeeded(
                getApplicationContext(), databaseBackend)) {
            Log.w(Config.LOGTAG, "inactive-device activation recovery remains unresolved");
        }
        synchronizeSecureContentAccountRegistry();
        final SharedPreferences.Editor editor = getPreferences().edit();
        final boolean hasEnabledAccounts = hasEnabledAccounts();
        editor.putBoolean(SystemEventReceiver.SETTING_ENABLED_ACCOUNTS, hasEnabledAccounts).apply();
        editor.apply();
        toggleSetProfilePictureActivity(hasEnabledAccounts);
        reconfigurePushDistributor();

        if (CallIntegration.hasSystemFeature(this)) {
            CallIntegrationConnectionService.togglePhoneAccountsAsync(this, this.accounts);
        }

        restoreFromDatabase();
        mDatabaseWriterExecutor.execute(this::recoverModeratedMessageRetirements);
                mDatabaseWriterExecutor.execute(this::recoverMucRetractionRetirements);
                mDatabaseWriterExecutor.execute(this::recoverVerifiedMucRetractions);

        if (QuickConversationsService.isContactListIntegration(this)
                && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
                        == PackageManager.PERMISSION_GRANTED) {
            startContactObserver();
        }
        FILE_OBSERVER_EXECUTOR.execute(fileBackend::deleteHistoricAvatarPath);
        if (Compatibility.hasStoragePermission(this)) {
            Log.d(Config.LOGTAG, "starting file observer");
            FILE_OBSERVER_EXECUTOR.execute(this.fileObserver::startWatching);
            FILE_OBSERVER_EXECUTOR.execute(this::checkForDeletedFiles);
        }

        final PowerManager powerManager = getSystemService(PowerManager.class);
        if (powerManager != null) {
            this.wakeLock =
                    powerManager.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, "Conversations:Service");
        }

        toggleForegroundService();
        updateUnreadCountBadge();
        toggleScreenEventReceiver();
        final IntentFilter systemBroadcastFilter = new IntentFilter();
        scheduleNextIdlePing();
        final ConnectivityManager connectivityManager =
                ContextCompat.getSystemService(this, ConnectivityManager.class);
        if (connectivityManager != null) {
            final Network initialNetwork = connectivityManager.getActiveNetwork();
            mActiveNetwork.set(initialNetwork);
            mRecoveredNetwork.set(initialNetwork);
            try {
                connectivityManager.registerDefaultNetworkCallback(mNetworkCallback);
            } catch (final RuntimeException e) {
                Log.d(Config.LOGTAG, "unable to register default network callback", e);
                systemBroadcastFilter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
            }
        } else {
            systemBroadcastFilter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        }
        systemBroadcastFilter.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        ContextCompat.registerReceiver(
                this,
                this.mInternalEventReceiver,
                systemBroadcastFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
        final IntentFilter exportedBroadcastFilter = new IntentFilter();
        exportedBroadcastFilter.addAction(TorServiceUtils.ACTION_STATUS);
        ContextCompat.registerReceiver(
                this,
                this.mInternalRestrictedEventReceiver,
                exportedBroadcastFilter,
                ContextCompat.RECEIVER_EXPORTED);
        mForceDuringOnCreate.set(false);
        toggleForegroundService();
        internalPingExecutor.scheduleWithFixedDelay(
                ContentPersistenceDiagnostics.worker(Stage.SERVICE_ACCOUNT_STATE, this::manageAccountConnectionStatesInternal),
                10, 10, TimeUnit.SECONDS);
        final SharedPreferences sharedPreferences =
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this);
        sharedPreferences.registerOnSharedPreferenceChangeListener(
                new SharedPreferences.OnSharedPreferenceChangeListener() {
                    @Override
                    public void onSharedPreferenceChanged(
                            SharedPreferences sharedPreferences, @Nullable String key) {
                        Log.d(Config.LOGTAG, "preference '" + key + "' has changed");
                        if (AppSettings.KEEP_FOREGROUND_SERVICE.equals(key)) {
                            toggleForegroundService();
                        }
                    }
                });
    }

    private void checkForDeletedFiles() {
        if (destroyed) {
            Log.d(
                    Config.LOGTAG,
                    "Do not check for deleted files because service has been destroyed");
            return;
        }
        final long start = SystemClock.elapsedRealtime();
        final List<FilePathInfo> relativeFilePaths = databaseBackend.getFilePathInfo();
        final List<FilePathInfo> changed = new ArrayList<>();
        for (final FilePathInfo filePath : relativeFilePaths) {
            if (destroyed) {
                Log.d(
                        Config.LOGTAG,
                        "Stop checking for deleted files because service has been destroyed");
                return;
            }
            final File file = fileBackend.getFileForPath(filePath.path);
            if (filePath.setDeleted(!file.exists())) {
                changed.add(filePath);
            }
        }
        final long duration = SystemClock.elapsedRealtime() - start;
        Log.d(
                Config.LOGTAG,
                "found "
                        + changed.size()
                        + " changed files on start up. total="
                        + relativeFilePaths.size()
                        + ". ("
                        + duration
                        + "ms)");
        if (changed.size() > 0) {
            databaseBackend.markFilesAsChanged(changed);
            markChangedFiles(changed);
        }
    }

    public void startContactObserver() {
        getContentResolver()
                .registerContentObserver(
                        ContactsContract.Contacts.CONTENT_URI,
                        true,
                        new ContentObserver(null) {
                            @Override
                            public void onChange(boolean selfChange) {
                                super.onChange(selfChange);
                                if (restoredFromDatabaseLatch.getCount() == 0) {
                                    loadPhoneContacts();
                                }
                            }
                        });
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_COMPLETE) {
            Log.d(Config.LOGTAG, "clear cache due to low memory");
            getBitmapCache().evictAll();
        }
    }

    boolean isShuttingDown() {
        return destroyed;
    }

    // Hold the same lock as submission only while closing admission, never during room cleanup.
    void stopMucAndMamForShutdown() {
        synchronized (serviceWorkAdmission) {
            if (destroyed) return;
            destroyed = true;
        }
        protectedTextConversationRehydrateWake.stop();
        SecureContentCryptoSessionRuntimeV1.removePublicationAvailabilityListener(secureSearchRepairAvailabilityListener);
        secureSearchRepairWake.stop();
        secureSearchRepairExecutor.shutdownNow();
        synchronized (interruptedMucJoins) {
            interruptedMucJoins.clear();
        }
        final List<PendingMucCatchup> interrupted = new ArrayList<>();
        final Map<Conversation, OnMoreMessagesLoaded> waitingPages;
        synchronized (pendingMucCatchups) {
            waitingPages = new HashMap<>(waitingMucHistoryPages);
            waitingMucHistoryPages.clear();
            interrupted.addAll(pendingMucCatchups.values());
            interrupted.addAll(dispatchedMucCatchups.values());
            pendingMucCatchups.clear();
            unfinishedMucAnchors.clear();
            dispatchedMucCatchups.clear();
        }
        for (Conversation room : getConversations()) {
            if (room.getMode() != Conversation.MODE_MULTI) continue;
            synchronized (room) {
                cancelMembershipCheck(room);
                cancelRoomRecovery(room);
                cancelMucJoin(room);
            }
        }
        mMessageArchiveService.stopForServiceShutdown();
        mucBootstrapCoordinator.stopForServiceShutdown();
        for (PendingMucCatchup request : interrupted) {
            request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
        }
        waitingPages.forEach((room, callback) -> finishHistoryAction(room, callback, HistoryActionResult.OFFLINE));
    }

    @Override
    public void onDestroy() {
        stopMucAndMamForShutdown();
        fossPushWakeBudget.close();
        final List<Account> uiOwners = accounts == null ? Collections.emptyList() : new ArrayList<>(accounts);
        for (Account account : uiOwners) {
            if (account != null && account.getAxolotlService() != null) account.getAxolotlService().closeUiTrustResolver();
        }
        mOmemoUiTrustExecutor.close();
        mNotificationService.dispose();
        final android.app.Application application = getApplication();
        if (application instanceof Conversations) {
            ((Conversations) application).removeUiStateListener(mUiStateListener);
        }
        final ConnectivityManager connectivityManager =
                ContextCompat.getSystemService(this, ConnectivityManager.class);
        if (connectivityManager != null) {
            try {
                connectivityManager.unregisterNetworkCallback(mNetworkCallback);
            } catch (final IllegalArgumentException ignored) {
                // callback was not registered
            }
        }
        try {
            unregisterReceiver(this.mInternalEventReceiver);
            unregisterReceiver(this.mInternalRestrictedEventReceiver);
            unregisterReceiver(this.mInternalScreenEventReceiver);
        } catch (final IllegalArgumentException e) {
            // ignored
        }
        fileObserver.stopWatching();
        internalPingExecutor.shutdown();
        super.onDestroy();
    }

    public void restartFileObserver() {
        Log.d(Config.LOGTAG, "restarting file observer");
        FILE_OBSERVER_EXECUTOR.execute(this.fileObserver::restartWatching);
        FILE_OBSERVER_EXECUTOR.execute(this::checkForDeletedFiles);
    }

    public void toggleScreenEventReceiver() {
        // NeoCont no longer derives XMPP availability from lock-screen state. Keep this method as
        // a compatibility seam for callers while ensuring an older saved preference cannot
        // silently re-enable the legacy presence behavior after upgrade.
        try {
            unregisterReceiver(this.mInternalScreenEventReceiver);
        } catch (IllegalArgumentException e) {
            // ignored
        }
    }

    public void toggleForegroundService() {
        toggleForegroundService(false);
    }

    public void setOngoingCall(
            AbstractJingleConnection.Id id, Set<Media> media, final boolean reconnecting) {
        ongoingCall.set(new OngoingCall(id, media, reconnecting));
        toggleForegroundService(false);
    }

    public void removeOngoingCall() {
        ongoingCall.set(null);
        toggleForegroundService(false);
    }

    private void toggleForegroundService(final boolean force) { toggleForegroundService(force,null); }

    private void toggleForegroundService(final boolean force,final PushDeliveryDiagnostics.WakeTrace wake) {
        final String state;
        final OngoingCall ongoing = ongoingCall.get();
        final boolean ongoingVideoTranscoding = mOngoingVideoTranscoding.get();
        final int id;
        if (force
                || mForceDuringOnCreate.get()
                || ongoingVideoTranscoding
                || ongoing != null
                || (Compatibility.keepForegroundService(this) && hasEnabledAccounts())) {
            final Notification notification;
            if (ongoing != null) {
                notification = this.mNotificationService.getOngoingCallNotification(ongoing);
                id = NotificationService.ONGOING_CALL_NOTIFICATION_ID;
                state =
                        startForegroundObserved(
                                        id, notification, true, ongoing.media.contains(Media.VIDEO),wake)
                                ? "started"
                                : "start failed";
            } else if (ongoingVideoTranscoding) {
                notification = this.mNotificationService.getIndeterminateVideoTranscoding();
                id = NotificationService.ONGOING_VIDEO_TRANSCODING_NOTIFICATION_ID;
                state =
                        startForegroundObserved(id, notification, false, false,wake)
                                ? "started"
                                : "start failed";
            } else {
                notification = this.mNotificationService.createForegroundNotification();
                id = NotificationService.FOREGROUND_NOTIFICATION_ID;
                state =
                        startForegroundObserved(id, notification, false, false,wake)
                                ? "started"
                                : "start failed";
            }
            mNotificationService.notify(id, notification);
        } else {
            id = 0;
            stopForeground(true);
            state = "stopped";
        }

        for (final int toBeRemoved :
                Collections2.filter(
                        Arrays.asList(
                                NotificationService.FOREGROUND_NOTIFICATION_ID,
                                NotificationService.ONGOING_CALL_NOTIFICATION_ID,
                                NotificationService.ONGOING_VIDEO_TRANSCODING_NOTIFICATION_ID),
                        i -> i != id)) {
            mNotificationService.cancel(toBeRemoved);
        }
        Log.d(
                Config.LOGTAG,
                "ForegroundService: " + state + ", notification: " + id);
    }

    // Android 14+ while-in-use permissions must not double as a type for idle XMPP work.
    // The microphone/camera types remain available only for an actual ongoing call.
    static int selectForegroundServiceType(
            final boolean callRequiresMicrophone,
            final boolean callRequiresCamera,
            final boolean microphoneGranted,
            final boolean cameraGranted,
            final boolean batteryOptimizationExempt) {
        int type = 0;
        if (callRequiresMicrophone && microphoneGranted) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        if (callRequiresCamera && cameraGranted) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        }
        if (type != 0) {
            return type;
        }
        return batteryOptimizationExempt
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
    }

    private boolean startForegroundObserved(int id,Notification notification,boolean microphone,boolean camera,
            PushDeliveryDiagnostics.WakeTrace wake) {
        final boolean promoted=startForegroundOrCatch(id,notification,microphone,camera);
        if(wake!=null)PushDeliveryDiagnostics.record(this,promoted?PushDeliveryDiagnostics.Event.FGS_PROMOTED
                :PushDeliveryDiagnostics.Event.FGS_PROMOTION_FAILED,promoted?PushDeliveryDiagnostics.Reason.NONE
                :PushDeliveryDiagnostics.Reason.ANDROID_RESTRICTION,wake);
        return promoted;
    }

    boolean startForegroundOrCatch(
            final int id,
            final Notification notification,
            final boolean requireMicrophone,
            final boolean requireCamera) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                final int foregroundServiceType =
                        selectForegroundServiceType(
                                requireMicrophone,
                                requireCamera,
                                ContextCompat.checkSelfPermission(
                                                this, Manifest.permission.RECORD_AUDIO)
                                        == PackageManager.PERMISSION_GRANTED,
                                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                                        == PackageManager.PERMISSION_GRANTED,
                                getSystemService(PowerManager.class)
                                        .isIgnoringBatteryOptimizations(getPackageName()));
                startForeground(id, notification, foregroundServiceType);
            } else {
                startForeground(id, notification);
            }
            return true;
        } catch (final IllegalStateException | SecurityException e) {
            Log.e(Config.LOGTAG, "Could not start foreground service", e);
            return false;
        }
    }

    public boolean foregroundNotificationNeedsUpdatingWhenErrorStateChanges() {
        return !mOngoingVideoTranscoding.get()
                && ongoingCall.get() == null
                && Compatibility.keepForegroundService(this)
                && hasEnabledAccounts();
    }

    @Override
    public void onTaskRemoved(final Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if ((Compatibility.keepForegroundService(this) && hasEnabledAccounts())
                || mOngoingVideoTranscoding.get()
                || ongoingCall.get() != null) {
            Log.d(Config.LOGTAG, "ignoring onTaskRemoved because foreground service is activated");
        } else {
            this.logoutAndSave(false);
        }
    }

    private void logoutAndSave(boolean stop) {
        int activeAccounts = 0;
        for (final Account account : accounts) {
            if (account.isConnectionEnabled()) {
                databaseBackend.writeRoster(account.getRoster());
                activeAccounts++;
            }
            if (account.getXmppConnection() != null) {
                new Thread(() -> disconnect(account, false)).start();
            }
        }
        if (stop || activeAccounts == 0) {
            Log.d(Config.LOGTAG, "good bye");
            stopSelf();
        }
    }

    private void schedulePostConnectivityChange() {
        final AlarmManager alarmManager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }
        final long triggerAtMillis =
                SystemClock.elapsedRealtime()
                        + (Config.POST_CONNECTIVITY_CHANGE_PING_INTERVAL * 1000);
        final Intent intent = new Intent(this, SystemEventReceiver.class);
        intent.setAction(ACTION_POST_CONNECTIVITY_CHANGE);
        try {
            final PendingIntent pendingIntent =
                    PendingIntent.getBroadcast(
                            this,
                            1,
                            intent,
                            s()
                                    ? PendingIntent.FLAG_IMMUTABLE
                                            | PendingIntent.FLAG_UPDATE_CURRENT
                                    : PendingIntent.FLAG_UPDATE_CURRENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent);
            } else {
                alarmManager.set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent);
            }
        } catch (RuntimeException e) {
            Log.e(Config.LOGTAG, "unable to schedule alarm for post connectivity change", e);
        }
    }

    public void scheduleSmResumeAckWatchdog(
            final Account account, final XmppConnection connection) {
        try {
            internalPingExecutor.schedule(
                    ContentPersistenceDiagnostics.worker(Stage.SERVICE_SM_TIMEOUT, () -> {
                        if (destroyed
                                || account.getXmppConnection() != connection
                                || !connection.isWaitingForSmCatchup()) {
                            return;
                        }
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": no XEP-0198 ack after resume; reconnecting");
                        reconnectAccount(account, true, false);
                    }),
                    Config.SM_RESUME_ACK_TIMEOUT,
                    TimeUnit.SECONDS);
        } catch (final RejectedExecutionException e) {
            Log.d(Config.LOGTAG, "SM resume watchdog ignored while service is shutting down");
        }
    }

    /** An in-process deadline for the current transport attempt; the normal alarm still wakes a
     * suspended process, and every subsequent state pass checks the same monotonic deadline. */
    protected void scheduleConnectionAttemptDeadline(
            final Account account, final XmppConnection connection, final long generation) {
        try {
            internalPingExecutor.schedule(
                    ContentPersistenceDiagnostics.worker(Stage.SERVICE_CONNECT_TIMEOUT, () -> {
                        if (!destroyed && account.getXmppConnection() == connection) {
                            connection.triggerConnectionTimeout(generation);
                        }
                    }),
                    Math.max(0L, connection.getConnectionDeadlineRemaining()),
                    TimeUnit.MILLISECONDS);
        } catch (final RejectedExecutionException e) {
            Log.d(Config.LOGTAG, "connection deadline ignored while service is shutting down");
        }
    }

    public void scheduleWakeUpCall(final int seconds, final int requestCode) {
        scheduleWakeUpCall((seconds < 0 ? 1 : seconds + 1) * 1000L, requestCode);
    }

    public void scheduleWakeUpCall(final long milliSeconds, final int requestCode) {
        final var timeToWake = SystemClock.elapsedRealtime() + milliSeconds;
        final var alarmManager = getSystemService(AlarmManager.class);
        final Intent intent = new Intent(this, SystemEventReceiver.class);
        intent.setAction(ACTION_PING);
        try {
            final PendingIntent pendingIntent =
                    PendingIntent.getBroadcast(
                            this, requestCode, intent, PendingIntent.FLAG_IMMUTABLE);
            alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, timeToWake, pendingIntent);
        } catch (final RuntimeException e) {
            Log.e(Config.LOGTAG, "unable to schedule alarm for ping", e);
        }
    }

    private void scheduleNextIdlePing() {
        final long timeToWake = SystemClock.elapsedRealtime() + (Config.IDLE_PING_INTERVAL * 1000);
        final AlarmManager alarmManager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }
        final Intent intent = new Intent(this, SystemEventReceiver.class);
        intent.setAction(ACTION_IDLE_PING);
        try {
            final PendingIntent pendingIntent =
                    PendingIntent.getBroadcast(
                            this,
                            0,
                            intent,
                            s()
                                    ? PendingIntent.FLAG_IMMUTABLE
                                            | PendingIntent.FLAG_UPDATE_CURRENT
                                    : PendingIntent.FLAG_UPDATE_CURRENT);
            alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, timeToWake, pendingIntent);
        } catch (RuntimeException e) {
            Log.d(Config.LOGTAG, "unable to schedule alarm for idle ping", e);
        }
    }

    public XmppConnection createConnection(final Account account) {
        final XmppConnection connection = new XmppConnection(account, this);
        connection.setOnStatusChangedListener(this.statusListener);
        connection.setOnJinglePacketReceivedListener((mJingleConnectionManager::deliverPacket));
        connection.setOnMessageAcknowledgeListener(this.mOnMessageAcknowledgedListener);
        connection.addOnAdvancedStreamFeaturesAvailableListener(this.mMessageArchiveService);
        connection.addOnAdvancedStreamFeaturesAvailableListener(this.mAvatarService);
        AxolotlService axolotlService = account.getAxolotlService();
        if (axolotlService != null) {
            connection.addOnAdvancedStreamFeaturesAvailableListener(axolotlService);
        }
        return connection;
    }

    public void sendChatState(Conversation conversation) {
        if (sendChatStates()) {
            final var packet = mMessageGenerator.generateChatState(conversation);
            sendMessagePacket(conversation.getAccount(), packet);
        }
    }


    public boolean retractOwnMucMessage(
            final Conversation room, final Message original) {
        if (!MessageRetractionPolicy.canRetractOwnMucMessage(room, original)
                || room.getAccount().getXmppConnection() == null) {
            return false;
        }

        final var packet =
                mMessageGenerator.generateMucRetraction(
                        room, original.getRoomStanzaId());
        sendMessagePacket(room.getAccount(), packet);
        return true;
    }

    private void sendFileMessage(
            final Message message, final boolean delay, final boolean forceP2P) {
        final var account = message.getConversation().getAccount();
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid() + ": send file message. forceP2P=" + forceP2P);
        final DownloadableFile uploadFile = fileBackend.getFile(message, false);
        final long preparedSize = message.getFileParams().getSize();
        final long uploadPayloadSize =
                (preparedSize > 0 ? preparedSize : uploadFile.getSize())
                        + ((Config.ENCRYPT_ON_HTTP_UPLOADED
                                        || message.getEncryption() == Message.ENCRYPTION_AXOLOTL)
                                ? 16
                                : 0);
        if ((account.httpUploadAvailable(uploadPayloadSize)
                        || message.getConversation().getMode() == Conversation.MODE_MULTI)
                && !forceP2P) {
            mHttpConnectionManager.createNewUploadConnection(message, delay);
        } else {
            mJingleConnectionManager.startJingleFileTransfer(message);
        }
    }

    /** Writes only a completed outgoing attachment locator, never a general message body. */
    public boolean persistOutgoingAttachmentUpload(
            final Message message, final String expectedBody, final String remoteUrl)
            throws IOException {
        synchronized (secureContentMediaMutationLock) {
            if (!isSecureContentAccountAvailableForMutation(message)
                    || !message.isFileOrImage() || message.isModerated() || message.isRetracted()) {
                return false;
            }
            if (Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
                final Conversations application = (Conversations) getApplication();
                final SecureContentStore store = application.getSecureContentStoreProvider().get();
                if (new SecureMessageMediaCoordinator(
                                store, new SecureContentTransferGateway(store))
                        .resolve(message.getConversation().getAccount().getUuid(), message.getUuid())
                        == null) {
                    return false;
                }
            }
            return databaseBackend.persistOutgoingAttachmentUpload(message, expectedBody, remoteUrl);
        }
    }

    public void sendMessage(final Message message) {
        sendMessage(message, false, false, false);
    }

    private void sendMessage(
            final Message message,
            final boolean resend,
            final boolean delay,
            final boolean forceP2P) {
        sendMessage(message, resend, delay, forceP2P, false);
    }

    private void sendMessage(
            final Message message,
            final boolean resend,
            final boolean delay,
            final boolean forceP2P,
            final boolean holdForMediaTransport) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                && (routesOwnMucEdit(message)
                    || (shouldPublishManagedOriginal(message, resend) && isProtectedTextCandidate(message)))) {
            secureTextSendExecutor.execute(() -> sendMessage(message, resend, delay, forceP2P, holdForMediaTransport));
            return;
        }
        try (var pressure = SecureSearchRepairPressure.enter()) {
            sendMessagePrioritized(message, resend, delay, forceP2P, holdForMediaTransport);
        }
    }

    private void sendMessagePrioritized(final Message message, final boolean resend,
            final boolean delay, final boolean forceP2P, final boolean holdForMediaTransport) {
        final Account account = message.getConversation().getAccount();
        if (account.setShowErrorNotification(true)) {
            databaseBackend.updateAccount(account);
            mNotificationService.updateErrorNotification();
        }
        final Conversation conversation = (Conversation) message.getConversation();
        account.deactivateGracePeriod();

        if (QuickConversationsService.isQuicksy()
                && conversation.getMode() == Conversation.MODE_SINGLE) {
            final Contact contact = conversation.getContact();
            if (!contact.showInRoster() && contact.getOption(Contact.Options.SYNCED_VIA_OTHER)) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": adding "
                                + contact.getJid()
                                + " on sending message");
                createContact(contact, true);
            }
        }

        im.conversations.android.xmpp.model.stanza.Message packet = null;
        final boolean secureText = isProtectedTextCandidate(message);
        final long stanzaPreparationStartedAt = secureText ? SystemClock.elapsedRealtime() : 0;
        final boolean addToConversation = !message.edited();
        boolean saveInDb = addToConversation;
        final boolean managedResend = resend && routesOwnMucEdit(message)
                && databaseBackend.isManagedEditTarget(account.getUuid(), conversation.getUuid(), message.getUuid());
        if (managedResend && message.edited()) {
            scheduleOwnEditDelivery(conversation);
            return;
        }
        final boolean ready;
        try {
            ready = prepareProtectedTextForSend(message, resend);
        } catch (DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization accepted) {
            // The original already has a durable WAITING row. Do not restore a duplicate draft.
            message.setStatus(Message.STATUS_WAITING);
            conversation.add(message);
            updateConversationUi();
            secureTextSendExecutor.execute(() -> {
                if (getSecureMessagePayloadCoordinator() instanceof DatabaseSecureMessagePayloadCoordinator managed) {
                    managed.recoverInterruptedEditPublications();
                    if (message.getStatus() == Message.STATUS_WAITING
                            && conversation.findMessageWithUuid(message.getUuid()) == message
                            && databaseBackend.isManagedEditTarget(account.getUuid(), conversation.getUuid(), message.getUuid())) {
                        resendMessage(message, true);
                    }
                }
            });
            return;
        }
        if (!ready) {
            if (managedResend) return; // The accepted original remains in the normal waiting queue.
            message.setStatus(Message.STATUS_SEND_FAILED);
            if (!resend && addToConversation) {
                restoreReplyForMessage(conversation, message);
                conversation.add(message);
            }
            updateConversationUi();
            return;
        }
        if (message.hasProtectedTextPayload()) {
            // publishInitial() created metadata with an empty body before the Store commit.
            saveInDb = false;
        }
        message.setStatus(Message.STATUS_WAITING);

        if (message.getEncryption() != Message.ENCRYPTION_NONE
                && conversation.getMode() == Conversation.MODE_MULTI
                && conversation.isPrivateAndNonAnonymous()) {
            if (conversation.setAttribute(
                    Conversation.ATTRIBUTE_FORMERLY_PRIVATE_NON_ANONYMOUS, true)) {
                databaseBackend.updateConversation(conversation);
            }
        }

        if (!resend && message.getEncryption() != Message.ENCRYPTION_OTR) {
            conversation.endOtrIfNeeded();
            conversation.findUnsentMessagesWithEncryption(
                    Message.ENCRYPTION_OTR,
                    message1 -> markMessage(message1, Message.STATUS_SEND_FAILED));
        }

        // Transport may complete on another executor. Publish/confirm its row first. A retry
        // must never recreate a removed row or start HTTP with an unpersisted source message.
        if ((resend || saveInDb) && message.isFileOrImage() && message.needsUploading()
                && !forceP2P
                && (message.getEncryption() == Message.ENCRYPTION_NONE
                        || message.getEncryption() == Message.ENCRYPTION_AXOLOTL)) {
            boolean created = false;
            try {
                synchronized (secureContentMediaMutationLock) {
                    if (isSecureContentAccountAvailableForMutation(message)) {
                        if (!resend && conversation.getMode() == Conversation.MODE_MULTI
                                && !message.isPrivateMessage()) {
                            message.setCounterpart(conversation.getMucOptions().getSelf().getFullJid());
                        }
                        created = databaseBackend.prepareOutgoingAttachmentMessage(message, !resend);
                    }
                }
            } catch (final RuntimeException error) {
                Log.w(Config.LOGTAG, "unable to persist outgoing attachment before transport");
            }
            if (!created) {
                message.setStatus(Message.STATUS_SEND_FAILED);
                if (!resend && addToConversation) {
                    restoreReplyForMessage(conversation, message);
                    conversation.add(message);
                }
                updateConversationUi();
                return;
            }
            saveInDb = false;
        }

        final boolean inProgressJoin = isJoinInProgress(conversation);

        if (!holdForMediaTransport && account.isOnlineAndConnected() && !inProgressJoin
                && eligiblePrivateMucMessage(message)) {
            switch (message.getEncryption()) {
                case Message.ENCRYPTION_NONE:
                    if (message.needsUploading()) {
                        if (account.httpUploadAvailable(
                                        fileBackend.getFile(message, false).getSize())
                                || conversation.getMode() == Conversation.MODE_MULTI
                                || message.fixCounterpart()) {
                            this.sendFileMessage(message, delay, forceP2P);
                        } else {
                            break;
                        }
                    } else {
                        packet = mMessageGenerator.generateChat(message);
                    }
                    break;
                case Message.ENCRYPTION_PGP:
                case Message.ENCRYPTION_DECRYPTED:
                    // Legacy OpenPGP messages are kept in the database for history compatibility,
                    // but NeoCont no longer creates or sends OpenPGP messages.
                    message.setStatus(Message.STATUS_SEND_FAILED);
                    break;
                case Message.ENCRYPTION_OTR:
                    SessionImpl otrSession = conversation.getOtrSession();
                    if (otrSession != null
                            && otrSession.getSessionStatus() == SessionStatus.ENCRYPTED) {
                        try {
                            message.setCounterpart(
                                    OtrJidHelper.fromSessionID(otrSession.getSessionID()));
                        } catch (IllegalArgumentException e) {
                            break;
                        }
                        if (message.needsUploading()) {
                            mJingleConnectionManager.startJingleFileTransfer(message);
                        } else {
                            packet = mMessageGenerator.generateOtrChat(message);
                        }
                    } else if (otrSession == null) {
                        if (message.fixCounterpart()) {
                            conversation.startOtrSession(
                                    message.getCounterpart().getResource(), true);
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": could not fix counterpart for OTR message to"
                                            + " contact "
                                            + message.getCounterpart());
                            break;
                        }
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + " OTR session with "
                                        + message.getContact()
                                        + " is in wrong state: "
                                        + otrSession.getSessionStatus().toString());
                    }
                    break;
                case Message.ENCRYPTION_AXOLOTL:
                    message.setFingerprint(account.getAxolotlService().getOwnFingerprint());
                    if (message.needsUploading()) {
                        if (account.httpUploadAvailable(
                                        fileBackend.getFile(message, false).getSize())
                                || conversation.getMode() == Conversation.MODE_MULTI
                                || message.fixCounterpart()) {
                            this.sendFileMessage(message, delay, forceP2P);
                        } else {
                            break;
                        }
                    } else {
                        XmppAxolotlMessage axolotlMessage =
                                account.getAxolotlService().fetchAxolotlMessageFromCache(message);
                        if (axolotlMessage == null) {
                            account.getAxolotlService().preparePayloadMessage(message, delay);
                        } else {
                            packet = mMessageGenerator.generateAxolotlChat(message, axolotlMessage);
                        }
                    }
                    break;
            }
            if (secureText) {
                SecureTextPayload.logStage(
                        secureTextPayloadBytes(message),
                        "stanza_encryption_prepare",
                        stanzaPreparationStartedAt,
                        null);
            }
            if (packet != null) {
                if (account.getXmppConnection().getFeatures().sm()
                        || (conversation.getMode() == Conversation.MODE_MULTI
                                && message.getCounterpart().isBareJid())) {
                    message.setStatus(Message.STATUS_UNSEND);
                } else {
                    message.setStatus(Message.STATUS_SEND);
                }
            }
        } else {
            switch (message.getEncryption()) {
                case Message.ENCRYPTION_PGP:
                case Message.ENCRYPTION_DECRYPTED:
                    message.setStatus(Message.STATUS_SEND_FAILED);
                    break;
                case Message.ENCRYPTION_OTR:
                    if (!conversation.hasValidOtrSession() && message.getCounterpart() != null) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": create otr session without starting for "
                                        + message.getContact().getJid());
                        conversation.startOtrSession(message.getCounterpart().getResource(), false);
                    }
                    break;
                case Message.ENCRYPTION_AXOLOTL:
                    message.setFingerprint(account.getAxolotlService().getOwnFingerprint());
                    break;
            }
        }

        boolean mucMessage =
                conversation.getMode() == Conversation.MODE_MULTI && !message.isPrivateMessage();
        if (mucMessage) {
            message.setCounterpart(conversation.getMucOptions().getSelf().getFullJid());
        }

        if (!resend && packet != null) persistManagedOriginalDelivery(message);

        if (resend) {
            if (packet != null && addToConversation) {
                if (account.getXmppConnection().getFeatures().sm() || mucMessage) {
                    markMessage(message, Message.STATUS_UNSEND);
                } else {
                    markMessage(message, Message.STATUS_SEND);
                }
            }
        } else {
            if (addToConversation) {
                restoreReplyForMessage(conversation, message);
                conversation.add(message);
            }
            if (saveInDb) {
                databaseBackend.createMessage(message);
            } else if (message.edited()) {
                if (!databaseBackend.updateMessage(message, message.getEditedId())) {
                    Log.e(Config.LOGTAG, "error updated message in DB after edit");
                } else {
                    markTimelineChanged(message);
                }
            }
            if (suppressedConversationUiUpdates.get() == 0) {
                updateConversationUi();
            }
        }
        if (packet != null) {
            if (delay) {
                mMessageGenerator.addDelay(packet, message.getTimeSent());
            }
            if (conversation.setOutgoingChatState(Config.DEFAULT_CHAT_STATE)) {
                if (this.sendChatStates()) {
                    packet.addChild(ChatState.toElement(conversation.getOutgoingChatState()));
                }
            }
            final long connectionSendStartedAt = secureText ? SystemClock.elapsedRealtime() : 0;
            sendMessagePacket(account, packet);
            if (secureText) {
                SecureTextPayload.logStage(
                        secureTextPayloadBytes(message),
                        "connection_send",
                        connectionSendStartedAt,
                        null);
            }
        }
    }

    private boolean isJoinInProgress(final Conversation conversation) {
        final Account account = conversation.getAccount();
        final MucOptions roomOptions = conversation.getMode() == Conversational.MODE_MULTI
                ? conversation.getMucOptions() : null;
        final boolean roomOffline = roomOptions != null && (!confirmedRootMembership(roomOptions)
                || (conversation.getNextCounterpart() != null
                    && !eligiblePrivateMucQueue(conversation, roomOptions)));
        synchronized (account.inProgressConferenceJoins) {
            if (conversation.getMode() == Conversational.MODE_MULTI) {
                final boolean inProgress = account.inProgressConferenceJoins.contains(conversation);
                final boolean pending = account.pendingConferenceJoins.contains(conversation);
                final boolean inProgressJoin = inProgress || pending
                        || roomOffline;
                if (inProgressJoin) {
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": holding back message to group. inProgress="
                                    + inProgress
                                    + ", pending="
                                    + pending);
                }
                return inProgressJoin;
            } else {
                return false;
            }
        }
    }

    private void sendUnsentMessages(final Conversation conversation) {
        scheduleOwnEditDelivery(conversation);
        conversation.findWaitingMessages(
                message -> {
                    if (!isDeferredMediaCaptionBlocked(conversation, message)) {
                        resendMessage(message, true);
                    }
                });
    }

    private boolean isDeferredMediaCaptionBlocked(
            final Conversation conversation, final Message candidate) {
        final List<Message> snapshot = conversation.snapshotMessages();
        final Message anchor = resolveDeferredMediaCaptionAnchor(conversation, candidate, snapshot);
        return (anchor == null && LocalDeferredMediaCaption.isManaged(candidate))
                || (anchor != null && !isMediaTransactionTransportReady(anchor, snapshot));
    }

    @Nullable
    private static Message resolveDeferredMediaCaptionAnchor(
            final Conversation conversation, final Message candidate, final List<Message> snapshot) {
        final Message related = MediaCaptionResolver.resolveAnchor(candidate, snapshot);
        return related != null ? related
                : LocalDeferredMediaCaption.findAnchor(conversation, candidate, snapshot);
    }

    public void releaseDeferredMediaCaptions(final Message completedMedia) {
        if (!(completedMedia.getConversation() instanceof Conversation conversation)) {
            return;
        }
        final List<Message> snapshot = conversation.snapshotMessages();
        for (final Message candidate : snapshot) {
            if (candidate.getStatus() != Message.STATUS_WAITING) {
                continue;
            }
            final Message anchor = resolveDeferredMediaCaptionAnchor(conversation, candidate, snapshot);
            if (anchor == null
                    || !sameLocalMediaTransaction(anchor, completedMedia)
                    || !isMediaTransactionTransportReady(anchor, snapshot)) {
                continue;
            }
            // Several album members may finish almost simultaneously on different transfer
            // executors. Claim the logical caption once so two completion callbacks cannot race
            // through STATUS_WAITING and emit the same stanza twice. The claim is process-local:
            // after a process restart the normal WAITING-message recovery remains authoritative.
            if (releasedDeferredMediaCaptions.add(candidate.getUuid())) {
                resendMessage(candidate, false);
            }
        }
    }

    private static boolean sameLocalMediaTransaction(
            final Message anchor, final Message completedMedia) {
        if (anchor == completedMedia) {
            return true;
        }
        final String anchorGroupId = anchor.getMediaGroupId();
        final String completedGroupId = completedMedia.getMediaGroupId();
        return anchorGroupId != null
                && !anchorGroupId.isEmpty()
                && anchorGroupId.equals(completedGroupId);
    }

    static boolean isMediaTransactionTransportReady(
            final Message anchor, final List<Message> snapshot) {
        final String mediaGroupId = anchor.getMediaGroupId();
        for (final Message member : snapshot) {
            if (!member.isFileOrImage()) {
                continue;
            }
            final boolean sameMember =
                    mediaGroupId == null || mediaGroupId.isEmpty()
                            ? member == anchor
                            : mediaGroupId.equals(member.getMediaGroupId());
            if (!sameMember) {
                continue;
            }
            if (member.getTransferable() != null
                    || member.getStatus() == Message.STATUS_WAITING
                    || member.getStatus() == Message.STATUS_SEND_FAILED) {
                return false;
            }
            if (member.needsUploading() && member.getStatus() < Message.STATUS_SEND_RECEIVED) {
                return false;
            }
        }
        return true;
    }

    public void resendMessage(final Message message, final boolean delay) {
        sendMessage(message, true, delay, false);
        if (message.isFileOrImage()) {
            // HTTP upload may hand an OMEMO media message to an asynchronous payload-encryption
            // pass. The first resend can therefore leave it STATUS_WAITING; the second resend is
            // the first point where the stanza is actually ready. Reconcile deferred captions
            // after every media resend so they are released immediately at that point instead of
            // waiting for an unrelated reconnect/status event.
            releaseDeferredMediaCaptions(message);
        }
    }

    public void requestEasyOnboardingInvite(
            final Account account, final EasyOnboardingInvite.OnInviteRequested callback) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            callback.inviteRequestFailed(
                    getString(R.string.server_does_not_support_easy_onboarding_invites));
            return;
        }

        // Account-creation invites use XEP-0401 when the connected server advertises it.
        // Do not switch this action to urn:xmpp:invite#invite: the generated token must
        // authorize creation of a new account on the selected server.
        final String commandNode = Namespace.EASY_ONBOARDING_INVITE;
        final Jid jid = connection.getJidForCommand(commandNode);
        if (jid == null) {
            callback.inviteRequestFailed(
                    getString(R.string.server_does_not_support_easy_onboarding_invites));
            return;
        }

        final Iq request = new Iq(Iq.Type.SET);
        request.setTo(jid);
        final Element command = request.addChild("command", Namespace.COMMANDS);
        command.setAttribute("node", commandNode);
        command.setAttribute("action", "execute");
        sendIqPacket(
                account,
                request,
                response ->
                        handleEasyOnboardingInviteResponse(
                                account, jid, commandNode, response, callback, false));
    }

    private void handleEasyOnboardingInviteResponse(
            final Account account,
            final Jid commandJid,
            final String commandNode,
            final Iq response,
            final EasyOnboardingInvite.OnInviteRequested callback,
            final boolean formAlreadySubmitted) {
        if (response.getType() == Iq.Type.ERROR) {
            callback.inviteRequestFailed(IqParser.errorMessage(response));
            return;
        }
        if (response.getType() != Iq.Type.RESULT) {
            callback.inviteRequestFailed(getString(R.string.remote_server_timeout));
            return;
        }

        final EasyOnboardingInvite invite = parseEasyOnboardingInviteResponse(account, response);
        if (invite != null) {
            callback.inviteRequested(invite);
            return;
        }

        final Element resultCommand = response.findChild("command", Namespace.COMMANDS);
        final String status = resultCommand == null ? null : resultCommand.getAttribute("status");

        // XEP-0401#create-account is a two-step ad-hoc command. A compliant server may first
        // return status='executing' with a data form and only return the invite URI after the
        // client completes that form. The old NeoCont code tried to parse an URI immediately,
        // which produced "Unable to parse invitation" on standard ejabberd mod_invites.
        if (!formAlreadySubmitted && resultCommand != null && "executing".equals(status)) {
            final Element formElement = resultCommand.findChild("x", Namespace.DATA);
            final String sessionId = resultCommand.getAttribute("sessionid");
            if (formElement != null && !Strings.isNullOrEmpty(sessionId)) {
                final Data form = Data.parse(formElement);
                final Field username = form.getFieldByName("username");
                if (username != null && username.isRequired()) {
                    // NeoCont creates generic invitation links; it deliberately does not reserve
                    // a username. If a custom server requires one, do not send an invalid form.
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": create-account invite requires a username");
                    callback.inviteRequestFailed(getString(R.string.unable_to_parse_invite));
                    return;
                }

                final Data submit = new Data();
                submit.setAttribute("type", "submit");
                // Ask the server to establish the inviter/invitee roster relationship when the
                // server exposes that optional field. No username means the invitee chooses it.
                if (form.getFieldByName("roster-subscription") != null) {
                    submit.put("roster-subscription", "1");
                }

                final Iq complete = new Iq(Iq.Type.SET);
                complete.setTo(commandJid);
                final Element command = complete.addChild("command", Namespace.COMMANDS);
                command.setAttribute("node", commandNode);
                command.setAttribute("sessionid", sessionId);
                command.setAttribute("action", "complete");
                command.addChild(submit);
                sendIqPacket(
                        account,
                        complete,
                        nextResponse ->
                                handleEasyOnboardingInviteResponse(
                                        account,
                                        commandJid,
                                        commandNode,
                                        nextResponse,
                                        callback,
                                        true));
                return;
            }
        }

        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": invite command returned no URI. node="
                        + commandNode
                        + ", status="
                        + status);
        callback.inviteRequestFailed(getString(R.string.unable_to_parse_invite));
    }

    private EasyOnboardingInvite parseEasyOnboardingInviteResponse(
            final Account account, final Iq response) {
        final Element resultCommand = response.findChild("command", Namespace.COMMANDS);
        final Element x =
                resultCommand == null ? null : resultCommand.findChild("x", Namespace.DATA);
        if (x == null) {
            return null;
        }

        // XEP-0401 0.6 uses fields directly under <x/>. Older server modules based on
        // XEP-0401 0.4/0.5 commonly wrap result fields in <item/>. Accept both shapes.
        EasyOnboardingInvite invite = parseEasyOnboardingInviteData(account, Data.parse(x));
        if (invite != null) {
            return invite;
        }
        final Element item = x.findChild("item");
        return item == null ? null : parseEasyOnboardingInviteData(account, Data.parse(item));
    }

    private EasyOnboardingInvite parseEasyOnboardingInviteData(
            final Account account, final Data data) {
        final String uri = data.getValue("uri");
        if (Strings.isNullOrEmpty(uri)) {
            return null;
        }
        final String landingUrl = data.getValue("landing-url");
        return new EasyOnboardingInvite(account.getDomain().toString(), uri, landingUrl);
    }

    public void fetchBookmarks(final Account account) {
        final Iq iqPacket = new Iq(Iq.Type.GET);
        final Element query = iqPacket.query("jabber:iq:private");
        query.addChild("storage", Namespace.BOOKMARKS);
        final Consumer<Iq> callback =
                (response) -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        final Element query1 = response.query();
                        final Element storage = query1.findChild("storage", "storage:bookmarks");
                        Map<Jid, Bookmark> bookmarks = Bookmark.parseFromStorage(storage, account);
                        processBookmarksInitial(account, bookmarks, false);
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid() + ": could not fetch bookmarks");
                    }
                };
        sendIqPacket(account, iqPacket, callback);
    }

    public void fetchBookmarks2(final Account account) {
        final Iq retrieve = mIqGenerator.retrieveBookmarks();
        sendIqPacket(
                account,
                retrieve,
                (response) -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        final Element pubsub = response.findChild("pubsub", Namespace.PUBSUB);
                        final Map<Jid, Bookmark> bookmarks =
                                Bookmark.parseFromPubSub(pubsub, account);
                        processBookmarksInitial(account, bookmarks, true);
                    }
                });
    }

    public void fetchMessageDisplayedSynchronization(final Account account) {
        Log.d(Config.LOGTAG, account.getJid() + ": retrieve mds");
        final var retrieve = mIqGenerator.retrieveMds();
        sendIqPacket(
                account,
                retrieve,
                (response) -> {
                    if (response.getType() != Iq.Type.RESULT) {
                        return;
                    }
                    final var pubSub = response.findChild("pubsub", Namespace.PUBSUB);
                    final Element items = pubSub == null ? null : pubSub.findChild("items");
                    if (items == null
                            || !Namespace.MDS_DISPLAYED.equals(items.getAttribute("node"))) {
                        return;
                    }
                    for (final Element child : items.getChildren()) {
                        if ("item".equals(child.getName())) {
                            processMdsItem(account, child);
                        }
                    }
                });
    }

    public void processMdsItem(final Account account, final Element item) {
        final Jid jid =
                item == null ? null : Jid.Invalid.getNullForInvalid(item.getAttributeAsJid("id"));
        if (jid == null) {
            return;
        }
        final Element displayed = item.findChild("displayed", Namespace.MDS_DISPLAYED);
        final Element stanzaId =
                displayed == null ? null : displayed.findChild("stanza-id", Namespace.STANZA_IDS);
        final String id = stanzaId == null ? null : stanzaId.getAttribute("id");
        final Conversation conversation = find(account, jid, null);
        if (id != null && conversation != null) {
            conversation.setDisplayState(id);
            markReadUpToStanzaId(conversation, id);
        }
    }

    public void markReadUpToStanzaId(final Conversation conversation, final String stanzaId) {
        final Message message = conversation.findMessageWithServerMsgId(stanzaId);
        if (message == null) { // do we want to check if isRead?
            return;
        }
        markReadUpTo(conversation, message);
    }

    public void markReadUpTo(final Conversation conversation, final Message message) {
        final boolean isDismissNotification = isDismissNotification(message);
        final var uuid = message.getUuid();
        Log.d(
                Config.LOGTAG,
                conversation.getAccount().getJid().asBareJid()
                        + ": mark "
                        + conversation.getJid().asBareJid()
                        + " as read up to "
                        + uuid);
        markRead(conversation, uuid, isDismissNotification);
    }

    private static boolean isDismissNotification(final Message message) {
        Message next = message.next();
        while (next != null) {
            if (message.getStatus() == Message.STATUS_RECEIVED) {
                return false;
            }
            next = next.next();
        }
        return true;
    }

    public void processBookmarksInitial(
            final Account account, final Map<Jid, Bookmark> bookmarks, final boolean pep) {
        final Set<Jid> previousBookmarks = account.getBookmarkedJids();
        final List<Bookmark> passwordBearingBookmarks = new ArrayList<>();
        for (final Bookmark bookmark : bookmarks.values()) {
            previousBookmarks.remove(bookmark.getJid().asBareJid());
            final String bookmarkPassword = bookmark.getPassword();
            if (bookmarkPassword != null) {
                if (ScopedAccountSecretVaultV1.storeString(
                        getApplicationContext(),
                        account.getUuid(),
                        "BOOKMARK_PASSWORD",
                        bookmark.getJid().asBareJid().toString(),
                        bookmarkPassword)) {
                    bookmark.setPassword(null);
                    passwordBearingBookmarks.add(bookmark);
                } else {
                    Log.w(Config.LOGTAG, "unable to protect bookmark password from server");
                }
            }
            processModifiedBookmark(bookmark, pep);
        }
        if (pep) {
            processDeletedBookmarks(account, previousBookmarks);
        }
        account.setBookmarks(bookmarks);
        // Retire pre-existing server-side password copies after the local protected copy is
        // verified.
        for (final Bookmark bookmark : passwordBearingBookmarks) {
            createBookmark(account, bookmark);
        }
    }

    public void processDeletedBookmarks(final Account account, final Collection<Jid> bookmarks) {
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": "
                        + bookmarks.size()
                        + " bookmarks have been removed");
        for (final Jid bookmark : bookmarks) {
            processDeletedBookmark(account, bookmark);
        }
    }

    public void processDeletedBookmark(final Account account, final Jid jid) {
        final Conversation conversation = find(account, jid, null);
        if (conversation == null) {
            return;
        }
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid() + ": archiving MUC " + jid + " after PEP update");
        archiveConversation(conversation, false);
    }

    private void processModifiedBookmark(final Bookmark bookmark, final boolean pep) {
        final Account account = bookmark.getAccount();
        if (isMucForgotten(account, bookmark.getJid())) {
            bookmark.setConversation(null);
            deleteBookmark(account, bookmark);
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": retracting stale bookmark for forgotten MUC "
                            + bookmark.getJid().asBareJid());
            return;
        }
        if (isMucExplicitlyLeft(account, bookmark.getJid())) {
            bookmark.setConversation(null);
            if (bookmark.autojoin()) {
                bookmark.setAutojoin(false);
                createBookmark(account, bookmark);
            }
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": keeping bookmark with autojoin disabled for explicitly left MUC "
                            + bookmark.getJid().asBareJid());
            return;
        }
        Conversation conversation = find(bookmark.getAccount(), bookmark.getJid(), null);
        if (conversation == null) {
            final Conversation archived =
                    databaseBackend.findConversation(account, bookmark.getJid().asBareJid(), null);
            if (archived != null && archived.isMucExplicitlyLeft()) {
                rememberMucExplicitLeave(account, bookmark.getJid());
                bookmark.setConversation(null);
                if (bookmark.autojoin()) {
                    bookmark.setAutojoin(false);
                    createBookmark(account, bookmark);
                }
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": preserving bookmark for legacy explicitly left MUC "
                                + bookmark.getJid().asBareJid());
                return;
            }
        }
        if (conversation != null && conversation.isMucExplicitlyLeft()) {
            bookmark.setConversation(null);
            if (bookmark.autojoin()) {
                bookmark.setAutojoin(false);
                createBookmark(account, bookmark);
            }
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": keeping explicitly left MUC archived despite bookmark sync "
                            + bookmark.getJid().asBareJid());
            return;
        }
        if (conversation != null) {
            if (conversation.getMode() != Conversation.MODE_MULTI) {
                return;
            }
            bookmark.setConversation(conversation);
            hydrateBookmarkPassword(conversation, bookmark);
            if (pep && !bookmark.autojoin()) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": archiving conference ("
                                + conversation.getJid()
                                + ") after receiving pep");
                archiveConversation(conversation, false);
            } else {
                final MucOptions mucOptions = conversation.getMucOptions();
                if (mucOptions.getError() == MucOptions.Error.NICK_IN_USE) {
                    final String current = mucOptions.getActualNick();
                    final String proposed = mucOptions.getProposedNickPure();
                    if (current != null && !current.equals(proposed)) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": proposed nick changed after bookmark push "
                                        + current
                                        + "->"
                                        + proposed);
                        joinMuc(conversation);
                    }
                } else {
                    checkMucRequiresRename(conversation);
                }
            }
        } else if (bookmark.autojoin()) {
            // Do not auto-join inside creation: the protected bookmark password must be hydrated
            // before the first presence stanza is generated.
            conversation =
                    findOrCreateConversation(
                            account, bookmark.getFullJid(), null, true, false, false, null);
            bookmark.setConversation(conversation);
            hydrateBookmarkPassword(conversation, bookmark);
            joinMuc(conversation);
        }
    }

    private void hydrateBookmarkPassword(final Conversation conversation, final Bookmark bookmark) {
        if (conversation == null || bookmark == null) {
            return;
        }
        if (hydrateOwnerPasswordState(conversation)) return;
        final String password =
                ScopedAccountSecretVaultV1.readString(
                        getApplicationContext(),
                        bookmark.getAccount().getUuid(),
                        "BOOKMARK_PASSWORD",
                        bookmark.getJid().asBareJid().toString());
        if (password != null) {
            conversation.getMucOptions().setPassword(password);
            ScopedAccountSecretVaultV1.storeString(
                    getApplicationContext(),
                    bookmark.getAccount().getUuid(),
                    "MUC_PASSWORD",
                    conversation.getUuid(),
                    password);
        }
    }

    public void processModifiedBookmark(final Bookmark bookmark) {
        processModifiedBookmark(bookmark, true);
    }

    public void ensureBookmarkIsAutoJoin(final Conversation conversation) {
        clearMucExplicitLeave(conversation.getAccount(), conversation.getJid());
        if (conversation.setMucExplicitlyLeft(false)) {
            updateConversation(conversation);
        }
        final var account = conversation.getAccount();
        final var existingBookmark = conversation.getBookmark();
        if (existingBookmark == null) {
            final var bookmark = new Bookmark(account, conversation.getJid().asBareJid());
            bookmark.setAutojoin(true);
            createBookmark(account, bookmark);
        } else {
            if (existingBookmark.autojoin()) {
                return;
            }
            existingBookmark.setAutojoin(true);
            createBookmark(account, existingBookmark);
        }
    }

    public void createBookmark(final Account account, final Bookmark bookmark) {
        final String bookmarkPassword = bookmark.getPassword();
        if (bookmarkPassword != null) {
            if (!ScopedAccountSecretVaultV1.storeString(
                    getApplicationContext(),
                    account.getUuid(),
                    "BOOKMARK_PASSWORD",
                    bookmark.getJid().asBareJid().toString(),
                    bookmarkPassword)) {
                Log.w(Config.LOGTAG, "bookmark password vault unavailable; refusing server update");
                return;
            }
            // Passwords are local protected secrets. Never publish them in XMPP bookmarks.
            bookmark.setPassword(null);
        }
        account.putBookmark(bookmark);
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid() + ": no connection. ignoring bookmark creation");
        } else if (connection.getFeatures().bookmarks2()) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid() + ": pushing bookmark via Bookmarks 2");
            final Element item = mIqGenerator.publishBookmarkItem(bookmark);
            pushNodeAndEnforcePublishOptions(
                    account,
                    Namespace.BOOKMARKS2,
                    item,
                    bookmark.getJid().asBareJid().toString(),
                    PublishOptions.persistentWhitelistAccessMaxItems());
        } else if (connection.getFeatures().bookmarksConversion()) {
            pushBookmarksPep(account);
        } else {
            pushBookmarksPrivateXml(account);
        }
    }

    public void deleteBookmark(final Account account, final Bookmark bookmark) {
        account.removeBookmark(bookmark);
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": bookmark removed locally; server retract deferred until"
                            + " reconnect");
            return;
        }
        if (connection.getFeatures().bookmarks2()) {
            final Iq request =
                    mIqGenerator.deleteItem(
                            Namespace.BOOKMARKS2, bookmark.getJid().asBareJid().toString());
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid() + ": removing bookmark via Bookmarks 2");
            sendIqPacket(
                    account,
                    request,
                    (response) -> {
                        if (response.getType() == Iq.Type.ERROR) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": unable to delete bookmark "
                                            + response.getErrorCondition());
                        }
                    });
        } else if (connection.getFeatures().bookmarksConversion()) {
            pushBookmarksPep(account);
        } else {
            pushBookmarksPrivateXml(account);
        }
    }

    private void pushBookmarksPrivateXml(Account account) {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": pushing bookmarks via private xml");
        final Iq iqPacket = new Iq(Iq.Type.SET);
        Element query = iqPacket.query("jabber:iq:private");
        Element storage = query.addChild("storage", "storage:bookmarks");
        for (final Bookmark bookmark : account.getBookmarks()) {
            storage.addChild(bookmark.forPublication());
        }
        sendIqPacket(account, iqPacket, mDefaultIqHandler);
    }

    private void pushBookmarksPep(Account account) {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": pushing bookmarks via pep");
        final Element storage = new Element("storage", "storage:bookmarks");
        for (final Bookmark bookmark : account.getBookmarks()) {
            storage.addChild(bookmark.forPublication());
        }
        pushNodeAndEnforcePublishOptions(
                account,
                Namespace.BOOKMARKS,
                storage,
                "current",
                PublishOptions.persistentWhitelistAccess());
    }

    private void pushNodeAndEnforcePublishOptions(
            final Account account,
            final String node,
            final Element element,
            final String id,
            final Bundle options) {
        pushNodeAndEnforcePublishOptions(account, node, element, id, options, true);
    }

    private void pushNodeAndEnforcePublishOptions(
            final Account account,
            final String node,
            final Element element,
            final String id,
            final Bundle options,
            final boolean retry) {
        final Iq packet = mIqGenerator.publishElement(node, element, id, options);
        sendIqPacket(
                account,
                packet,
                (response) -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        return;
                    }
                    if (retry && PublishOptions.preconditionNotMet(response)) {
                        pushNodeConfiguration(
                                account,
                                node,
                                options,
                                new OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        pushNodeAndEnforcePublishOptions(
                                                account, node, element, id, options, false);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": unable to push node configuration ("
                                                        + node
                                                        + ")");
                                    }
                                });
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": error publishing "
                                        + node
                                        + " (retry="
                                        + retry
                                        + ") "
                                        + response);
                    }
                });
    }

    private Map<String, Conversation> computeBareIdConversationsMap() {
        Map<String, Conversation> res = new HashMap<>();
        for (Conversation c : this.conversations) {
            if (c.getNextCounterpart() == null) {
                res.put(c.getJid().asBareJid().toString(), c);
            }
        }

        return res;
    }

    private void restoreFromDatabase() {
        SecureColdStartPerfTrace.milestone("service_restore_started");
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_WAIT);
        synchronized (this.conversations) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_HOLD);
        try {
            final Map<String, Account> accountLookupTable =
                    ImmutableMap.copyOf(Maps.uniqueIndex(this.accounts, Account::getUuid));
            Log.d(Config.LOGTAG, "restoring conversations...");
            final long startTimeConversationsRestore = SystemClock.elapsedRealtime();
            final long coldStartConversationsRestore = System.nanoTime();
            this.conversations.addAll(
                    databaseBackend.getConversations(Conversation.STATUS_AVAILABLE));

            Map<String, Conversation> map = null;

            for (Conversation c : this.conversations) {
                if (c.getNextCounterpart() != null) {
                    if (map == null) {
                        map = computeBareIdConversationsMap();
                    }

                    Conversation parent = map.get(c.getJid().asBareJid().toString());

                    if (parent != null) {
                        c.setParentConversation(parent);
                    }
                }
            }

            for (Iterator<Conversation> iterator = conversations.listIterator();
                    iterator.hasNext(); ) {
                Conversation conversation = iterator.next();
                Account account = accountLookupTable.get(conversation.getAccountUuid());
                if (account != null) {
                    conversation.setAccount(account);
                } else {
                    Log.e(
                            Config.LOGTAG,
                            "unable to restore Conversations with " + conversation.getJid());
                    iterator.remove();
                }
            }
            long diffConversationsRestore =
                    SystemClock.elapsedRealtime() - startTimeConversationsRestore;
            Log.d(
                    Config.LOGTAG,
                    "finished restoring conversations in " + diffConversationsRestore + "ms");
            SecureColdStartPerfTrace.stage(
                    "conversations_restore", System.nanoTime() - coldStartConversationsRestore);
            SecureColdStartPerfTrace.increment("conversations_loaded", this.conversations.size());
            Runnable runnable =
                    () -> {
                        try {
                            final long restorePrepStarted = System.nanoTime();
                            DatabaseBackend backend = DatabaseBackendProvider.getInstance(this);
                            if (backend.requiresMessageIndexRebuild()) {
                                backend.rebuildMessagesIndex();
                            }
                            final long deletionDate = getAutomaticMessageDeletionDate();
                            mLastExpiryRun.set(SystemClock.elapsedRealtime());
                            if (deletionDate > 0) {
                                Log.d(
                                        Config.LOGTAG,
                                        "deleting messages that are older than "
                                                + AbstractGenerator.getTimestamp(deletionDate));
                                databaseBackend.expireOldMessages(deletionDate, Map.of());
                            }
                            Log.d(Config.LOGTAG, "restoring roster...");
                            for (final Account account : accounts) {
                                try {
                                    databaseBackend.readRoster(account.getRoster());
                                } catch (final RuntimeException | AssertionError e) {
                                    Log.e(
                                            Config.LOGTAG,
                                            "roster restore failed for one account; continuing"
                                                    + " startup",
                                            e);
                                }
                                try {
                                    account.initAccountServices(
                                            XmppConnectionService
                                                    .this); // roster needs to be loaded at this
                                    // stage
                                } catch (final RuntimeException | AssertionError e) {
                                    Log.e(
                                            Config.LOGTAG,
                                            "crypto service init failed for one account; continuing"
                                                    + " message restore",
                                            e);
                                }
                            }
                            getBitmapCache().evictAll();
                            loadPhoneContacts();
                            SecureColdStartPerfTrace.stage(
                                    "restore_pre_messages", System.nanoTime() - restorePrepStarted);
                            Log.d(Config.LOGTAG, "restoring messages...");
                            final long startMessageRestore = SystemClock.elapsedRealtime();
                            final long coldStartMessageRestore = System.nanoTime();

                            // Restore only the latest row for every conversation first. The
                            // overview
                            // adapter uses getLatestVisibleMessage() for text/media preview,
                            // timestamp and ordering, so this makes the visible chat list useful
                            // before full
                            // pages
                            // (and their protected text payloads) are hydrated.
                            final long previewRestoreStarted = System.nanoTime();
                            final Map<Conversation, Message> previewsByConversation =
                                    new HashMap<>();
                            final List<Message> previewMessages = new ArrayList<>();
                            for (final Conversation conversation : this.conversations) {
                                try {
                                    if (conversation.tracksMucUnread()) {
                                        conversation.restoreMucUnread(databaseBackend.getMucUnreadRows(conversation));
                                    }
                                    final Message preview = loadConversationPreview(conversation);
                                    if (preview != null) {
                                        previewsByConversation.put(conversation, preview);
                                        previewMessages.add(preview);
                                    }
                                } catch (final RuntimeException | AssertionError e) {
                                    Log.e(
                                            Config.LOGTAG,
                                            "conversation preview restore failed; continuing with"
                                                    + " remaining previews",
                                            e);
                                }
                            }

                            final long previewHydrateStarted = System.nanoTime();
                            hydrateProtectedTextConversationPreviews(previewMessages);
                            SecureColdStartPerfTrace.stage(
                                    "conversation_preview_hydrate",
                                    System.nanoTime() - previewHydrateStarted);

                            int previewsLoaded = 0;
                            for (final Map.Entry<Conversation, Message> entry :
                                    previewsByConversation.entrySet()) {
                                final Conversation conversation = entry.getKey();
                                conversation.addAll(0, List.of(entry.getValue()), false);
                                if (conversation.countMessages() > 0) {
                                    previewsLoaded++;
                                }
                            }

                            SecureColdStartPerfTrace.stage(
                                    "conversation_previews_total",
                                    System.nanoTime() - previewRestoreStarted);
                            SecureColdStartPerfTrace.increment(
                                    "conversation_previews_loaded", previewsLoaded);
                            updateConversationUi();
                            SecureColdStartPerfTrace.milestone(
                                    "conversation_list_previews_visible");

                            final boolean quickLoadWasInMemory = QuickLoader.hasInMemoryTarget();
                            final Conversation quickLoad =
                                    QuickLoader.get(getApplicationContext(), this.conversations);
                            if (quickLoad != null) {
                                SecureColdStartPerfTrace.increment("quick_loader_hits", 1);
                                SecureColdStartPerfTrace.increment(
                                        quickLoadWasInMemory
                                                ? "quick_loader_in_memory_hits"
                                                : "quick_loader_persisted_hits",
                                        1);
                                final long quickRestoreStarted = System.nanoTime();
                                try {
                                    restoreMessages(quickLoad, true);
                                    SecureColdStartPerfTrace.stage(
                                            "quick_loader_restore",
                                            System.nanoTime() - quickRestoreStarted);
                                    updateConversationUi();
                                    SecureColdStartPerfTrace.milestone(
                                            "first_message_batch_visible");
                                    final long diffMessageRestore =
                                            SystemClock.elapsedRealtime() - startMessageRestore;
                                    Log.d(
                                            Config.LOGTAG,
                                            "quickly restored "
                                                    + quickLoad.getName()
                                                    + " after "
                                                    + diffMessageRestore
                                                    + "ms");
                                } catch (final RuntimeException | AssertionError e) {
                                    SecureColdStartPerfTrace.stage(
                                            "quick_loader_restore",
                                            System.nanoTime() - quickRestoreStarted);
                                    Log.e(
                                            Config.LOGTAG,
                                            "quick conversation restore failed; continuing with"
                                                    + " remaining history",
                                            e);
                                }
                            } else {
                                SecureColdStartPerfTrace.increment("quick_loader_misses", 1);
                            }
                            for (Conversation conversation : this.conversations) {
                                if (quickLoad != conversation) {
                                    try {
                                        restoreMessages(conversation, false);
                                    } catch (final RuntimeException | AssertionError e) {
                                        Log.e(
                                                Config.LOGTAG,
                                                "conversation restore failed; continuing with"
                                                        + " remaining history",
                                                e);
                                    }
                                }
                            }
                            mNotificationService.finishBacklog();
                            restoredFromDatabaseLatch.countDown();
                            messageRestoreCompletedAt.compareAndSet(
                                    0L, SystemClock.elapsedRealtime());
                            scheduleSecureSearchRepair();
                            final long diffMessageRestore =
                                    SystemClock.elapsedRealtime() - startMessageRestore;
                            SecureColdStartPerfTrace.stage(
                                    "message_restore_total",
                                    System.nanoTime() - coldStartMessageRestore);
                            SecureColdStartPerfTrace.milestone("messages_restore_complete");
                            Log.d(
                                    Config.LOGTAG,
                                    "finished restoring messages in " + diffMessageRestore + "ms");
                            updateConversationUi();
                            SecureColdStartPerfTrace.milestone("first_message_batch_visible");
                            SecureColdStartPerfTrace.finish();
                            scheduleSecureContentRelationBackfill();
                        } finally {
                            // Keep coordination correct even if an unexpected restore defect is
                            // allowed to surface through the executor's uncaught-exception path.
                            restoredFromDatabaseLatch.countDown();
                        }
                    };
            mDatabaseReaderExecutor.execute(
                    runnable); // will contain one write command (expiry) but that's fine

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    @Nullable
    private Message loadConversationPreview(final Conversation conversation) {
        final long readStarted = System.nanoTime();
        final List<Message> messages = databaseBackend.getMessages(conversation, 1);
        SecureColdStartPerfTrace.stage(
                "conversation_preview_db_read", System.nanoTime() - readStarted);
        return messages.isEmpty() ? null : messages.get(0);
    }

    private void restoreMessages(
            final Conversation conversation, final boolean hydrateWholeProtectedPage) {
        final long pageReadStarted = System.nanoTime();
        final List<Message> loaded = databaseBackend.getMessages(conversation, Config.PAGE_SIZE);
        SecureColdStartPerfTrace.stage("message_db_read", System.nanoTime() - pageReadStarted);
        SecureColdStartPerfTrace.increment("message_pages", 1);
        SecureColdStartPerfTrace.increment("messages_loaded", loaded.size());

        // A preview row may already be resident from the first-pass overview restore. Reuse that
        // exact Message instance so its verified protected body and presentation state survive,
        // while older page rows are inserted around it without creating a duplicate.
        final List<Message> messages = new ArrayList<>(loaded.size());
        for (final Message loadedMessage : loaded) {
            final Message resident = conversation.findMessageWithUuid(loadedMessage.getUuid());
            messages.add(resident == null ? loadedMessage : resident);
        }

        final long textHydrateStarted = System.nanoTime();
        if (hydrateWholeProtectedPage) {
            hydrateProtectedTextMessages(messages);
        } else {
            hydrateProtectedTextRequiredForClosedConversation(messages);
        }
        SecureColdStartPerfTrace.stage(
                "secure_text_hydrate", System.nanoTime() - textHydrateStarted);

        final long replyRestoreStarted = System.nanoTime();
        restoreRepliesForMessages(conversation, messages);
        SecureColdStartPerfTrace.stage("reply_restore", System.nanoTime() - replyRestoreStarted);

        final List<Message> additions = new ArrayList<>(messages.size());
        for (final Message message : messages) {
            if (conversation.findMessageWithUuid(message.getUuid()) == null) {
                additions.add(message);
            }
        }

        final long pageApplyStarted = System.nanoTime();
        conversation.addAll(0, additions, false);
        conversation.findUnsentTextMessages(
                message -> markMessage(message, Message.STATUS_WAITING));
        conversation.findUnreadMessagesAndCalls(mNotificationService::pushFromBacklog);
        SecureColdStartPerfTrace.stage("message_page_apply", System.nanoTime() - pageApplyStarted);
    }

    /**
     * Closed conversations need durable classification and notification/resend plaintext, but they
     * do not need every historical protected body materialized during process start.
     *
     * <p>Modes are loaded for the whole resident page so opening the conversation can immediately
     * render the protected placeholder and schedule bounded rehydrate. Only unread rows
     * (notification text / MUC highlight) and unsent outgoing rows are decrypted on cold start.
     */
    private void hydrateProtectedTextRequiredForClosedConversation(final List<Message> messages) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT || messages.isEmpty()) {
            return;
        }
        final String accountUuid = messages.get(0).getConversation().getAccount().getUuid();
        try {
            databaseBackend.loadSecureMessagePayloadModes(accountUuid, messages);
        } catch (final RuntimeException | AssertionError e) {
            Log.w(
                    Config.LOGTAG,
                    "protected text mode load failed for deferred startup page; hydrating page",
                    e);
            hydrateProtectedTextMessages(messages);
            return;
        }

        final List<Message> required = new ArrayList<>();
        long deferred = 0L;
        for (final Message message : messages) {
            if (message.getSecureMessagePayloadMode() != SecureMessagePayloadMode.PROTECTED
                    || message.hasVerifiedProtectedBody()) {
                continue;
            }
            if (!message.isRead()
                    || message.getStatus() == Message.STATUS_UNSEND
                    || message.getStatus() == Message.STATUS_WAITING) {
                required.add(message);
            } else {
                deferred++;
            }
        }
        if (deferred > 0L) {
            SecureColdStartPerfTrace.increment("secure_text_reads_deferred", deferred);
        }
        if (!required.isEmpty()) {
            hydrateProtectedTextMessages(required);
        }
    }

    private void hydrateProtectedTextMessages(final List<Message> messages) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT || messages == null || messages.isEmpty()) {
            return;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository != null) {
            try {
                repository.hydrateLoadedPage(messages);
            } catch (final Exception | AssertionError e) {
                // History rows are still useful even if one protected batch cannot be decrypted
                // yet. Keep startup/history available and leave affected protected bodies empty
                // until secure storage becomes readable again.
                Log.e(
                        Config.LOGTAG,
                        "protected text hydration failed for loaded page; continuing history"
                                + " restore",
                        e);
            }
        }
    }

    private void hydrateProtectedTextConversationPreviews(final List<Message> messages) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT || messages.isEmpty()) {
            return;
        }
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository != null) {
            try {
                repository.hydrateConversationPreviews(messages);
            } catch (final Exception | AssertionError e) {
                // Kotlin read-plan setup can throw a checked security exception while HS is
                // locked. Defer protected bodies until unlock, as with loaded history pages.
                Log.e(
                        Config.LOGTAG,
                        "protected text preview hydration failed; continuing conversation restore",
                        e);
            }
        }
    }

    /**
     * Builds only the non-authoritative message -> content routing accelerator for stores that
     * predate it. This is intentionally off the serial database restore path and runs at most once
     * at a time. Exact AEAD metadata remains authoritative after the candidate is resolved.
     */
    private void scheduleSecureContentRelationBackfill() {
        if (!Config.SECURE_CONTENT_MEDIA_ROLLOUT
                || destroyed
                || !(getApplication() instanceof Conversations)
                || !secureContentRelationBackfillInFlight.compareAndSet(false, true)) {
            return;
        }
        secureContentMaintenanceExecutor.execute(
                () -> {
                    boolean rebuilt = false;
                    try {
                        final Conversations application = (Conversations) getApplication();
                        rebuilt =
                                application
                                        .getSecureContentStoreProvider()
                                        .backfillMessageRelationIndexIfNeeded();
                    } catch (final Exception | AssertionError e) {
                        Log.w(Config.LOGTAG, "secure content relation backfill deferred", e);
                    } finally {
                        secureContentRelationBackfillInFlight.set(false);
                    }
                    if (rebuilt && !destroyed) {
                        databaseBackend.onAttachmentRelationIndexRebuilt();
                        updateConversationPresentationUi();
                    }
                });
    }

    /**
     * Rehydrates protected text only for the currently presented conversation page.
     *
     * <p>Normal read-cache eviction does not invalidate a verified live Message. This repair path
     * remains for genuine transient misses (for example a page restored while crypto was
     * unavailable) and is kept off RecyclerView binding because UI binding must never open the
     * Store.
     */
    public void scheduleProtectedTextRehydrateForConversation(final Conversation conversation) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT
                || conversation == null
                || destroyed
                || !SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(
                        getApplicationContext())) {
            return;
        }

        // MAIN only reserves a wake. Even a mode/body getter may wait on a Message
        // monitor held by an inbound correction or a media metadata operation.
        final String key = conversation.getAccount().getUuid() + ":" + conversation.getUuid();
        if (protectedTextConversationRehydrateWake.request(key)) {
            enqueueProtectedTextConversationRehydrate(conversation, key);
        }
    }

    private boolean canRehydrateConversation(final Conversation conversation) {
        return !destroyed
                && isConversationStillOpen(conversation)
                && SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(
                        getApplicationContext());
    }

    private void enqueueProtectedTextConversationRehydrate(
            final Conversation conversation, final String key) {
        try {
            mDatabaseReaderExecutor.execute(
                    () -> {
                        if (!protectedTextConversationRehydrateWake.started(key)) {
                            return;
                        }
                        int restored = 0;
                        try {
                            if (!canRehydrateConversation(conversation)) {
                                return;
                            }

                            // One fresh bounded scan, on the reader only. No plaintext or
                            // Message snapshots are captured by the queued admission.
                            final List<Message> candidates;
                            final long scan = UiPerformanceDiagnostics.begin(
                                    UiPerformanceDiagnostics.SCS_REHYDRATE_SCAN);
                            try {
                                final List<Message> latest = new ArrayList<>();
                                conversation.populateWithMessages(latest);
                                candidates = missingProtectedTextCandidates(latest);
                            } finally {
                                UiPerformanceDiagnostics.end(scan);
                            }
                            if (candidates.isEmpty() || !canRehydrateConversation(conversation)) {
                                return;
                            }

                            // Keep repository verification, retirement and privacy checks intact.
                            hydrateProtectedTextMessages(candidates);
                            for (final Message message : candidates) {
                                if (message.hasVerifiedProtectedBody()) {
                                    restored++;
                                }
                            }
                        } catch (final RuntimeException | AssertionError e) {
                            Log.w(Config.LOGTAG, "visible protected text rehydrate failed", e);
                        } finally {
                            if (protectedTextConversationRehydrateWake.finished(key)) {
                                // Retain the reservation across handoff; do not rescan on MAIN
                                // or allow two workers for the same conversation.
                                enqueueProtectedTextConversationRehydrate(conversation, key);
                            }
                        }

                        // A failed/no-op scan does not request another refresh.
                        if (restored > 0 && canRehydrateConversation(conversation)) {
                            updateConversationPresentationUi();
                        }
                    });
        } catch (final RejectedExecutionException e) {
            protectedTextConversationRehydrateWake.rejected(key);
            if (!destroyed) {
                Log.w(Config.LOGTAG, "protected text rehydrate scheduling rejected", e);
            }
        }
    }

    /**
     * Repairs a protected-text miss for a Message that is actually being bound on screen.
     *
     * <p>This is a fallback for a genuine missing verified presentation, not normal cache eviction.
     * Adapter binding must not open secure storage, so it only schedules this per-message
     * background repair. Requests are coalesced by message identity and remain fail-closed.
     */
    public void scheduleProtectedTextRehydrateForVisibleMessage(final Message message) {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT
                || message == null
                || destroyed
                || message.getSecureMessagePayloadMode() != SecureMessagePayloadMode.PROTECTED
                || message.hasVerifiedProtectedBody()
                || !SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(
                        getApplicationContext())) {
            return;
        }

        final Conversational conversational = message.getConversation();
        if (!(conversational instanceof Conversation conversation)
                || !isConversationStillOpen(conversation)) {
            return;
        }

        final var snapshot =
                SecureContentCryptoSessionRuntimeV1.snapshot(getApplicationContext());
        final String key = conversation.getAccount().getUuid() + ":" + message.getUuid();
        if (!protectedTextVisibleMessageRehydrateInFlight.add(key)) {
            return;
        }

        ScsTextDiagnosticsRuntime.record(this, "SCS_DIAG enqueue obj="
                + System.identityHashCode(message) + " epoch=" + snapshot.getEpoch());
        enqueueVisibleProtectedTextRead(
                message, conversation, key, snapshot.getState(), snapshot.getEpoch(), false);
    }

    private void enqueueVisibleProtectedTextRead(
            final Message message,
            final Conversation conversation,
            final String key,
            final SecureContentCryptoSessionStateV1 expectedState,
            final long expectedEpoch,
            final boolean retry) {
        final long queuedAtMs = SystemClock.elapsedRealtime();
        try {
            mDatabaseReaderExecutor.execute(
                    () -> {
                        final long startedAtMs = SystemClock.elapsedRealtime();
                        boolean restored = false;
                        boolean scheduleRetry = false;
                        try {
                            final var snapshot =
                                    SecureContentCryptoSessionRuntimeV1.snapshot(
                                            getApplicationContext());
                            if (destroyed
                                    || snapshot.getState() != expectedState
                                    || snapshot.getEpoch() != expectedEpoch
                                    || !SecureContentCryptoSessionRuntimeV1
                                            .isBackgroundCryptoAvailable(getApplicationContext())
                                    || message.getSecureMessagePayloadMode()
                                            != SecureMessagePayloadMode.PROTECTED
                                    || message.hasVerifiedProtectedBody()
                                    || !isConversationStillOpen(conversation)) {
                                return;
                            }

                            final SecureMessageTextRepository repository =
                                    getSecureMessageTextRepository();
                            if (repository == null) {
                                return;
                            }

                            restored = repository.hydrate(message);
                        } catch (final IOException e) {
                            Log.w(
                                    Config.LOGTAG,
                                    "visible protected text targeted rehydrate failed",
                                    e);
                            scheduleRetry = !retry;
                        } catch (final RuntimeException | AssertionError e) {
                            Log.w(
                                    Config.LOGTAG,
                                    "visible protected text targeted rehydrate failed",
                                    e);
                        } finally {
                            if (!scheduleRetry) {
                                protectedTextVisibleMessageRehydrateInFlight.remove(key);
                            }
                            ScsTextDiagnosticsRuntime.record(this, "SCS_DIAG result obj="
                                    + System.identityHashCode(message)
                                    + " retry=" + retry
                                    + " restored=" + restored
                                    + " verified=" + message.hasVerifiedProtectedBody()
                                    + " retryPending=" + scheduleRetry
                                    + " queueMs=" + (startedAtMs - queuedAtMs)
                                    + " runMs=" + (SystemClock.elapsedRealtime() - startedAtMs));
                        }

                        if (restored && message.hasVerifiedProtectedBody() && !destroyed) {
                            updateConversationPresentationUi();
                        }

                        if (scheduleRetry) {
                            try {
                                internalPingExecutor.schedule(
                                        ContentPersistenceDiagnostics.worker(Stage.SERVICE_VISIBLE_TEXT_RETRY, () -> {
                                            if (destroyed) {
                                                protectedTextVisibleMessageRehydrateInFlight
                                                        .remove(key);
                                                return;
                                            }
                                            enqueueVisibleProtectedTextRead(
                                                    message,
                                                    conversation,
                                                    key,
                                                    expectedState,
                                                    expectedEpoch,
                                                    true);
                                        }),
                                        PROTECTED_TEXT_VISIBLE_RETRY_DELAY_MS,
                                        TimeUnit.MILLISECONDS);
                            } catch (final RejectedExecutionException e) {
                                protectedTextVisibleMessageRehydrateInFlight.remove(key);
                            }
                        }
                    });
        } catch (final RejectedExecutionException e) {
            protectedTextVisibleMessageRehydrateInFlight.remove(key);
        }
    }

    private static List<Message> missingProtectedTextCandidates(final List<Message> messages) {
        final int start = Math.max(0, messages.size() - Config.PAGE_SIZE * Config.MAX_NUM_PAGES);
        final List<Message> candidates = new ArrayList<>();
        for (int i = start; i < messages.size(); i++) {
            final Message message = messages.get(i);
            if (message == null) continue;
            // This scan is already on the database reader. Measure only monitor acquisition,
            // not crypto or repository work, and only while explicit UI capture is enabled.
            final var wait = UiPerformanceDiagnostics.isEnabled()
                    ? ContentPersistenceDiagnostics.begin(Stage.MESSAGE_MONITOR_WAIT, message)
                    : null;
            final boolean missing;
            synchronized (message) {
                ContentPersistenceDiagnostics.end(wait);
                missing = message.getSecureMessagePayloadMode() == SecureMessagePayloadMode.PROTECTED
                        && !message.hasVerifiedProtectedBody();
            }
            if (missing) {
                candidates.add(message);
            }
        }
        return candidates;
    }

    /**
     * Cold start may restore Message rows while High Security is still LOCKED. Those protected rows
     * intentionally remain body-less because the AMK is unavailable at that point. After a
     * successful crypto unlock, rehydrate only Message objects already resident in conversations.
     *
     * <p>This runs on the same serial database reader as cold-start restore. If unlock wins the
     * race, the task naturally executes after restore without a second DB page read or duplicate
     * Message objects.
     */
    private void scheduleResidentProtectedTextRehydrateAfterCryptoUnlock() {
        if (!Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT) {
            return;
        }
        final var snapshot = SecureContentCryptoSessionRuntimeV1.snapshot(getApplicationContext());
        if (snapshot.getState() != SecureContentCryptoSessionStateV1.ACTIVE) {
            return;
        }
        final long epoch = snapshot.getEpoch();
        if (protectedTextRehydrateCryptoEpoch.getAndSet(epoch) == epoch) {
            return;
        }

        mDatabaseReaderExecutor.execute(
                () -> {
                    if (!SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(
                            getApplicationContext())) {
                        protectedTextRehydrateCryptoEpoch.compareAndSet(epoch, Long.MIN_VALUE);
                        return;
                    }

                    if (databaseBackend != null && databaseBackend.supportsLocalRevisions()) {
                        final var coordinator = getSecureMessagePayloadCoordinator();
                        if (coordinator instanceof DatabaseSecureMessagePayloadCoordinator databaseCoordinator) {
                            databaseCoordinator.recoverInterruptedRetirements();
                            databaseCoordinator.recoverInterruptedEditPublications();
                        }
                    }

                    // Keep the same bounded unit as normal history hydration. Combining every
                    // resident conversation into one account batch can exceed the protected-text
                    // read-plan bound and makes one failed batch suppress hydration everywhere.
                    boolean hadResidentMessages = false;
                    for (final Conversation conversation : getConversations()) {
                        if (!SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(
                                getApplicationContext())) {
                            protectedTextRehydrateCryptoEpoch.compareAndSet(epoch, Long.MIN_VALUE);
                            return;
                        }
                        scheduleOwnEditDelivery(conversation);
                        if (conversation.getMucRecoveryAnchor() != null) {
                            dispatchMucJoinCatchup(() -> retryMucHistoryRecoveryInternal(conversation, null, false));
                        }
                        final List<Message> resident = new ArrayList<>();
                        conversation.populateWithMessages(resident);
                        if (resident.isEmpty()) {
                            continue;
                        }
                        hadResidentMessages = true;
                        hydrateProtectedTextMessages(resident);
                    }
                    if (hadResidentMessages) {
                        updateConversationPresentationUi();
                    }
                });
    }

    public void loadPhoneContacts() {
        mContactMergerExecutor.execute(
                () -> {
                    final Map<Jid, JabberIdContact> contacts = JabberIdContact.load(this);
                    Log.d(Config.LOGTAG, "start merging phone contacts with roster");
                    for (final Account account : accounts) {
                        final List<Contact> withSystemAccounts =
                                account.getRoster().getWithSystemAccounts(JabberIdContact.class);
                        for (final JabberIdContact jidContact : contacts.values()) {
                            final Contact contact =
                                    account.getRoster().getContact(jidContact.getJid());
                            boolean needsCacheClean = contact.setPhoneContact(jidContact);
                            if (needsCacheClean) {
                                getAvatarService().clear(contact);
                            }
                            withSystemAccounts.remove(contact);
                        }
                        for (final Contact contact : withSystemAccounts) {
                            boolean needsCacheClean =
                                    contact.unsetPhoneContact(JabberIdContact.class);
                            if (needsCacheClean) {
                                getAvatarService().clear(contact);
                            }
                        }
                    }
                    Log.d(Config.LOGTAG, "finished merging phone contacts");
                    mShortcutService.refresh(
                            mInitialAddressbookSyncCompleted.compareAndSet(false, true));
                    updateRosterUi();
                    mQuickConversationsService.considerSync();
                });
    }

    public void syncRoster(final Account account) {
        mRosterSyncTaskManager.execute(
                account, () -> databaseBackend.writeRoster(account.getRoster()));
    }

    public List<Conversation> getConversations() {
        return this.conversations;
    }

    private void markFileDeleted(final File file) {
        synchronized (FILENAMES_TO_IGNORE_DELETION) {
            if (FILENAMES_TO_IGNORE_DELETION.remove(file.getAbsolutePath())) {
                Log.d(Config.LOGTAG, "ignored deletion of " + file.getAbsolutePath());
                return;
            }
        }
        final boolean isInternalFile = fileBackend.isInternalFile(file);
        final List<String> uuids = databaseBackend.markFileAsDeleted(file, isInternalFile);
        Log.d(
                Config.LOGTAG,
                "deleted file "
                        + file.getAbsolutePath()
                        + " internal="
                        + isInternalFile
                        + ", database hits="
                        + uuids.size());
        markUuidsAsDeletedFiles(uuids);
    }

    private void markUuidsAsDeletedFiles(List<String> uuids) {
        boolean deleted = false;
        for (Conversation conversation : getConversations()) {
            deleted |= conversation.markAsDeleted(uuids);
        }
        for (final String uuid : uuids) {
            evictPreview(uuid);
        }
        if (deleted) {
            updateConversationUi();
        }
    }

    private void markChangedFiles(List<FilePathInfo> infos) {
        boolean changed = false;
        for (Conversation conversation : getConversations()) {
            changed |= conversation.markAsChanged(infos);
        }
        if (changed) {
            updateConversationUi();
        }
    }

    public void populateWithOrderedConversations(final List<Conversation> list) {
        populateWithOrderedConversations(list, true, true);
    }

    public void populateWithOrderedConversations(
            final List<Conversation> list, final boolean includeNoFileUpload) {
        populateWithOrderedConversations(list, includeNoFileUpload, true);
    }

    public void populateWithOrderedConversations(
            final List<Conversation> list, final boolean includeNoFileUpload, final boolean sort) {
        final List<String> orderedUuids;
        if (sort) {
            orderedUuids = null;
        } else {
            orderedUuids = new ArrayList<>();
            for (Conversation conversation : list) {
                orderedUuids.add(conversation.getUuid());
            }
        }
        list.clear();
        if (includeNoFileUpload) {
            list.addAll(getConversations());
        } else {
            for (Conversation conversation : getConversations()) {
                if (conversation.getMode() == Conversation.MODE_SINGLE
                        || (conversation.getAccount().httpUploadAvailable()
                                && conversation.getMucOptions().participating())) {
                    list.add(conversation);
                }
            }
        }
        try {
            if (orderedUuids != null) {
                Collections.sort(
                        list,
                        (a, b) -> {
                            final int indexA = orderedUuids.indexOf(a.getUuid());
                            final int indexB = orderedUuids.indexOf(b.getUuid());
                            if (indexA == -1 || indexB == -1 || indexA == indexB) {
                                return a.compareTo(b);
                            }
                            return indexA - indexB;
                        });
            } else {
                Collections.sort(list);
            }
        } catch (IllegalArgumentException e) {
            // ignore
        }
    }

    public void jumpToMessage(
            final Conversation conversation, final String uuid, JumpToMessageListener listener) {
        final Runnable runnable =
                () -> {
                    final List<Message> messages =
                            databaseBackend.getMessagesNearUuid(conversation, 30, uuid);

                    if (messages == null || messages.isEmpty()) {
                        listener.onNotFound();
                        return;
                    }

                    hydrateProtectedTextMessages(messages);
                    restoreRepliesForMessages(conversation, messages);

                    conversation.jumpToHistoryPart(messages);
                    listener.onSuccess();
                };

        mDatabaseReaderExecutor.execute(runnable);
    }

    public void restoreReplyForMessage(final Conversation conversation, Message message) {
        restoreRepliesForMessages(conversation, List.of(message));
    }

    public void restoreRepliesForMessages(final Conversation conversation, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }

        Map<String, ArrayList<Message>> notFoundReplies = null;

        for (Message m : messages) {
            Element reply = m.getReplyOrReaction();

            if (reply == null) {
                continue;
            }

            String replyId = reply.getAttribute("id");

            if (replyId == null) {
                continue;
            }

            Message replyMessage = null;

            for (Message rep : messages) {
                if (StringUtils.equals(replyId, rep.getServerMsgId())) {
                    replyMessage = rep;
                    break;
                }

                if (StringUtils.equals(replyId, rep.getRemoteMsgId())) {
                    replyMessage = rep;
                    break;
                }

                if (StringUtils.equals(replyId, rep.getUuid())) {
                    replyMessage = rep;
                    break;
                }
            }

            if (replyMessage == null) {
                replyMessage = conversation.getMessageWithAnyMatchingId(replyId);
            }

            if (replyMessage != null) {
                m.setReplyMessage(replyMessage, false);
            } else {
                if (notFoundReplies == null) {
                    notFoundReplies = new HashMap<>();
                }

                ArrayList<Message> list =
                        notFoundReplies.computeIfAbsent(replyId, id -> new ArrayList<>());
                list.add(m);
            }
        }

        if (notFoundReplies != null) {
            List<Message> restored =
                    databaseBackend.getMessagesByIds(conversation, notFoundReplies.keySet());
            hydrateProtectedTextMessages(restored);

            for (String id : notFoundReplies.keySet()) {
                ArrayList<Message> notFoundRepliesMessages = notFoundReplies.get(id);
                if (notFoundRepliesMessages == null) continue;

                for (Message m : restored) {
                    if (StringUtils.equals(id, m.getServerMsgId())) {
                        for (Message rm : notFoundRepliesMessages) {
                            rm.setReplyMessage(m, true);
                        }
                        break;
                    }

                    if (StringUtils.equals(id, m.getRemoteMsgId())) {
                        for (Message rm : notFoundRepliesMessages) {
                            rm.setReplyMessage(m, true);
                        }
                        break;
                    }

                    if (StringUtils.equals(id, m.getUuid())) {
                        for (Message rm : notFoundRepliesMessages) {
                            rm.setReplyMessage(m, true);
                        }
                        break;
                    }
                }
            }
        }
    }

    public enum HistoryActionResult {
        STARTED, RECOVERY_COMPLETED, RECOVERY_WINDOW_COVERED, RECOVERY_ADVANCED, RECOVERY_INCOMPLETE, QUERY_IN_PROGRESS, NO_ANCHOR, MUC_NOT_JOINED, MAM_UNSUPPORTED,
        NO_LOCAL_BOUNDARY, SERVER_ERROR, PERSISTENCE_FAILURE, HISTORY_EXHAUSTED,
        OFFLINE, LOCAL_HISTORY_ONLY, IDENTITY_CONFLICT
    }

    HistoryActionResult mucHistoryAvailability(final Conversation room) {
        if (destroyed || room.getAccount().getStatus() != Account.State.ONLINE) return HistoryActionResult.OFFLINE;
        if (!confirmedRootMembership(room.getMucOptions())) return HistoryActionResult.MUC_NOT_JOINED;
        if (!room.getMucOptions().mamSupport()) return HistoryActionResult.MAM_UNSUPPORTED;
        if (room.hasUnresolvedMucClear()) return HistoryActionResult.LOCAL_HISTORY_ONLY;
        return HistoryActionResult.STARTED;
    }

    private void finishHistoryAction(final Conversation conversation,
            final OnMoreMessagesLoaded callback, final HistoryActionResult result) {
        MamDiagnostics.action(result);
        if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(conversation, result == HistoryActionResult.PERSISTENCE_FAILURE,
                "event=MAM_ACTION_RESULT source=LOCAL_OR_ADMISSION result=" + result);
        callback.onHistoryActionResult(result, conversation);
        callback.onMoreMessagesLoaded(0, conversation);
    }

    public void loadMoreMessages(
            final Conversation conversation,
            final long timestamp,
            boolean isForward,
            final OnMoreMessagesLoaded callback) {
        loadMoreMessages(conversation, timestamp, isForward, callback, false);
    }

    public HistoryActionResult loadDeferredMucHistory(Conversation room, Conversation.MucDeferredHistory range,
            OnMoreMessagesLoaded callback) {
        if (room == null || !isRootMucConversation(room)) return HistoryActionResult.MUC_NOT_JOINED;
        if (eu.siacs.conversations.BuildConfig.DEBUG) {
            final long clock = System.currentTimeMillis();
            MamDiagnostics.scopeRoom(room, false, "event=MAM_SCOPE_TRANSITION kind=MANUAL_DEFERRED_REQUEST"
                    + " start_age_days=" + MamDiagnostics.ageDays(range.start(), clock)
                    + " end_age_days=" + MamDiagnostics.ageDays(range.end(), clock));
        }
        final HistoryActionResult availability = mucHistoryAvailability(room);
        if (availability != HistoryActionResult.STARTED) return availability;
        if (!room.getMucDeferredHistory().contains(range)) return HistoryActionResult.NO_ANCHOR;
        if (getMessageArchiveService().queryInProgress(room)) return HistoryActionResult.QUERY_IN_PROGRESS;
        dispatchMucJoinCatchup(() -> {
            if (!room.getMucDeferredHistory().contains(range)) {
                finishHistoryAction(room, callback, HistoryActionResult.NO_ANCHOR);
            } else if (getMessageArchiveService().queryDeferredMucHistory(room, range, callback) == null) {
                finishHistoryAction(room, callback, HistoryActionResult.QUERY_IN_PROGRESS);
            }
        });
        return HistoryActionResult.STARTED;
    }

    public void loadMoreMessagesFromButton(Conversation conversation, long timestamp, OnMoreMessagesLoaded callback) {
        loadMoreMessages(conversation, timestamp, false, callback,
                timestamp <= 0 && isRootMucConversation(conversation));
    }

    private void loadMoreMessages(Conversation conversation, long timestamp, boolean isForward,
            OnMoreMessagesLoaded callback, boolean mayWaitForRecovery) {
        if (timestamp <= 0 && isForward) {
            finishHistoryAction(conversation, callback, HistoryActionResult.NO_LOCAL_BOUNDARY);
            return;
        }
        final Runnable runnable = () -> {
            if (destroyed) {
                finishHistoryAction(conversation, callback, HistoryActionResult.OFFLINE);
                return;
            }
            final List<Message> messages;
            String scopeReadStage = "DB_READ";
            try {
                // An empty timeline has no paging boundary. Read the latest local page first.
                messages = timestamp <= 0
                        ? databaseBackend.getMessages(conversation, Config.PAGE_SIZE)
                        : databaseBackend.getMessages(conversation, Config.PAGE_SIZE, timestamp, isForward);
                if (messages == null) throw new IllegalStateException("Missing history result");
                scopeReadStage = "SCS_HYDRATE";
                hydrateProtectedTextMessages(messages);
                if (!messages.isEmpty()) {
                    scopeReadStage = "REPLY_RESTORE";
                    restoreRepliesForMessages(conversation, messages);
                    scopeReadStage = "RESIDENT_ADD";
                    conversation.addAll(isForward ? -1 : 0, messages, true);
                }
            } catch (RuntimeException failed) {
                if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(conversation, true,
                        "event=MAM_LOCAL_READ_FAILURE stage=" + scopeReadStage + " exception=" + failed.getClass().getSimpleName());
                finishHistoryAction(conversation, callback, HistoryActionResult.PERSISTENCE_FAILURE);
                return;
            }
            if (eu.siacs.conversations.BuildConfig.DEBUG && conversation.getMode() == Conversation.MODE_MULTI) {
                final long clock = System.currentTimeMillis();
                long oldest = Long.MAX_VALUE, newest = 0;
                for (final Message row : messages) {
                    if (row.getTimeSent() > 0) {
                        oldest = Math.min(oldest, row.getTimeSent());
                        newest = Math.max(newest, row.getTimeSent());
                    }
                }
                MamDiagnostics.scopeRoom(conversation, false, "event=MAM_LOCAL_READ_RESULT rows=" + messages.size()
                        + " forward=" + isForward + " boundary_age_days=" + MamDiagnostics.ageDays(timestamp, clock)
                        + " oldest_age_days=" + MamDiagnostics.ageDays(oldest == Long.MAX_VALUE ? -1 : oldest, clock)
                        + " youngest_age_days=" + MamDiagnostics.ageDays(newest == 0 ? -1 : newest, clock));
            }
            if (!messages.isEmpty()) {
                UiPerformanceDiagnostics.point(UiPerformanceDiagnostics.MAM_READY, UiPerformanceDiagnostics.MAM_PAGE);
                callback.onMoreMessagesLoaded(messages.size(), conversation);
                return;
            }
            // Local pagination is independent; only the network request needs admission.
            if (getMessageArchiveService().queryInProgress(conversation)) {
                finishOrWaitForRecovery(conversation, callback, mayWaitForRecovery);
                return;
            }
            final Account account = conversation.getAccount();
            HistoryActionResult blocked = null;
            if (isForward || conversation.hasUnresolvedMucClear()
                    || conversation.getLastClearHistory().getTimestamp() != 0) {
                blocked = HistoryActionResult.LOCAL_HISTORY_ONLY;
            } else if (!hasOlderMamHistory(conversation)) {
                blocked = HistoryActionResult.HISTORY_EXHAUSTED;
            } else if (conversation.getMode() == Conversation.MODE_MULTI) {
                blocked = mucHistoryAvailability(conversation);
                if (blocked == HistoryActionResult.STARTED) blocked = null;
                if (blocked == null && getMucHistoryRecoveryState(conversation) == MucHistoryRecoveryState.SYNCING)
                    blocked = HistoryActionResult.QUERY_IN_PROGRESS;
            } else if (!account.isOnlineAndConnected()) {
                blocked = HistoryActionResult.OFFLINE;
            } else if (!account.getXmppConnection().getFeatures().mam() || conversation.getContact().isBlocked()) {
                blocked = HistoryActionResult.MAM_UNSUPPORTED;
            }
            if (blocked != null) {
                if (blocked == HistoryActionResult.QUERY_IN_PROGRESS) {
                    finishOrWaitForRecovery(conversation, callback, mayWaitForRecovery);
                } else {
                    finishHistoryAction(conversation, callback, blocked);
                }
                return;
            }
            // With no displayed MUC message, ask the archive for its latest page.
            final long end = timestamp > 0 ? timestamp
                    : (conversation.getMode() == Conversation.MODE_MULTI ? 0 : System.currentTimeMillis());
            final MessageArchiveService.Query query = getMessageArchiveService().queryHistoryPage(
                    conversation, end, timestamp > 0, callback);
            if (query == null) {
                // A null query can also mean invalid bounds; do not endlessly retry it as busy.
                final boolean recovering = mayWaitForRecovery
                        && getMucHistoryRecoveryState(conversation) == MucHistoryRecoveryState.SYNCING;
                finishOrWaitForRecovery(conversation, callback, recovering);
            }
        };
        try {
            mDatabaseReaderExecutor.execute(runnable);
        } catch (RejectedExecutionException closed) {
            finishHistoryAction(conversation, callback, HistoryActionResult.OFFLINE);
        }
    }

    private void finishOrWaitForRecovery(Conversation room, OnMoreMessagesLoaded callback, boolean mayWait) {
        if (mayWait && (getMucHistoryRecoveryState(room) == MucHistoryRecoveryState.SYNCING
                || !getMessageArchiveService().queryInProgress(room))) {
            final boolean queued;
            synchronized (pendingMucCatchups) {
                queued = !destroyed && waitingMucHistoryPages.putIfAbsent(room, callback) == null;
            }
            if (queued) {
                MamDiagnostics.action(HistoryActionResult.QUERY_IN_PROGRESS);
                callback.onHistoryActionResult(HistoryActionResult.QUERY_IN_PROGRESS, room);
                // Recovery may have released ownership between the check and registration.
                onMucHistoryQueryFinished(room);
                return;
            }
        }
        finishHistoryAction(room, callback, destroyed ? HistoryActionResult.OFFLINE : HistoryActionResult.QUERY_IN_PROGRESS);
    }

    public List<Account> getAccounts() {
        return this.accounts;
    }

    /**
     * Retires the removed LibreSpan-to-LibreSpan device-confirmation experiment.
     *
     * <p>Old builds may have left an ongoing notification, a notification channel, and
     * account-scoped preference markers. They no longer influence OMEMO trust; normal device-list
     * and QR/manual verification remain authoritative.
     */
    private void retireLegacyDeviceConfirmationState() {
        final SharedPreferences preferences = getPreferences();
        final Map<String, ?> snapshot = preferences.getAll();
        final NotificationManager notificationManager = getSystemService(NotificationManager.class);

        if (accounts != null && notificationManager != null) {
            for (final Account account : accounts) {
                final int accountHash = account.getUuid().hashCode();
                final int waitingId = 0x4e440000 ^ accountHash;
                notificationManager.cancel(waitingId);
                notificationManager.cancel(waitingId + 17);

                final Object rawKnown =
                        snapshot.get("device_approval_known_devices_" + account.getUuid());
                if (rawKnown instanceof String) {
                    for (final String part : ((String) rawKnown).split(",")) {
                        try {
                            final int deviceId = Integer.parseInt(part.trim());
                            notificationManager.cancel(0x4e430000 ^ accountHash ^ deviceId);
                        } catch (final NumberFormatException ignored) {
                        }
                    }
                }
            }
        }

        final SharedPreferences.Editor editor = preferences.edit();
        boolean changed = false;
        for (final String key : snapshot.keySet()) {
            if (key.startsWith("device_approval_") || key.startsWith("device_recovery_prompt_")) {
                editor.remove(key);
                changed = true;
            }
        }
        if (changed) {
            editor.apply();
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            notificationManager.deleteNotificationChannel("device_security");
        }
    }

    private void synchronizeSecureContentAccountRegistry() {
        final Set<String> registeredAccountUuids = new HashSet<>();
        if (this.accounts != null) {
            for (final Account account : this.accounts) {
                // Secure Content ownership follows retained local account identity, not whether the
                // account is currently allowed to connect. Disabled and soft-logged-out accounts
                // still own their encrypted metadata/blobs until the local account is deleted.
                registeredAccountUuids.add(account.getUuid());
            }
        }
        if (getApplication() instanceof Conversations) {
            ((Conversations) getApplication())
                    .getSecureContentAccountRegistry()
                    .replaceRegisteredAccountUuids(registeredAccountUuids);
        }
    }

    /**
     * This will find all conferences with the contact as member and also the conference that is the
     * contact (that 'fake' contact is used to store the avatar)
     */
    public List<Conversation> findAllConferencesWith(Contact contact) {
        final ArrayList<Conversation> results = new ArrayList<>();
        for (final Conversation c : conversations) {
            if (c.getMode() != Conversation.MODE_MULTI) {
                continue;
            }
            final MucOptions mucOptions = c.getMucOptions();
            if (c.getJid().asBareJid().equals(contact.getJid().asBareJid())
                    || (mucOptions != null && mucOptions.isContactInRoom(contact))) {
                results.add(c);
            }
        }
        return results;
    }

    public Conversation find(final Contact contact) {
        for (final Conversation conversation : this.conversations) {
            if (conversation.getContact() == contact) {
                return conversation;
            }
        }
        return null;
    }

    private Conversation find(
            final Iterable<Conversation> haystack,
            final Account account,
            final Jid jid,
            final Jid counterpart) {
        if (jid == null) {
            return null;
        }

        if (counterpart != null) {
            for (final Conversation conversation : haystack) {
                if ((account == null || conversation.getAccount() == account)
                        && (conversation.getJid().asBareJid().equals(jid.asBareJid()))
                        && Objects.equal(conversation.getNextCounterpart(), counterpart)
                        && conversation.hasPermanentCounterpart()) {
                    return conversation;
                }
            }
        } else {
            for (final Conversation conversation : haystack) {
                if ((account == null || conversation.getAccount() == account)
                        && (conversation.getJid().asBareJid().equals(jid.asBareJid()))
                        && (conversation.getNextCounterpart() == null
                                || !conversation.hasPermanentCounterpart())) {
                    return conversation;
                }
            }
        }

        return null;
    }

    private List<Conversation> findAll(
            final Iterable<Conversation> haystack, final Account account, final Jid jid) {
        if (jid == null) {
            return null;
        }

        List<Conversation> res = new ArrayList<>();

        for (final Conversation conversation : haystack) {
            if ((account == null || conversation.getAccount() == account)
                    && (conversation.getJid().asBareJid().equals(jid.asBareJid()))) {
                res.add(conversation);
            }
        }

        return res;
    }

    public boolean isConversationsListEmpty(final Conversation ignore) {
        synchronized (this.conversations) {
            final int size = this.conversations.size();
            return size == 0 || size == 1 && this.conversations.get(0) == ignore;
        }
    }

    public boolean isConversationStillOpen(final Conversation conversation) {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_WAIT);
        synchronized (this.conversations) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_HOLD);
        try {
            for (Conversation current : this.conversations) {
                if (current == conversation) {
                    return true;
                }
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        return false;
    }

    private String mucExplicitLeavePreferenceKey(final Account account, final Jid jid) {
        return MUC_EXPLICIT_LEAVE_PREF_PREFIX + account.getUuid() + "|" + jid.asBareJid();
    }

    private String mucForgottenPreferenceKey(final Account account, final Jid jid) {
        return MUC_FORGOTTEN_PREF_PREFIX + account.getUuid() + "|" + jid.asBareJid();
    }

    public boolean isMucForgotten(final Account account, final Jid jid) {
        if (account == null || jid == null) {
            return false;
        }
        return getPreferences().getBoolean(mucForgottenPreferenceKey(account, jid), false);
    }

    public boolean isMucExplicitlyLeft(final Account account, final Jid jid) {
        if (account == null || jid == null) {
            return false;
        }
        return mucExplicitLeaveGuard.contains(account.getUuid(), jid)
                || getPreferences().getBoolean(mucExplicitLeavePreferenceKey(account, jid), false)
                || isMucForgotten(account, jid);
    }

    private void rememberMucExplicitLeave(final Account account, final Jid jid) {
        mucExplicitLeaveGuard.suppress(account.getUuid(), jid);
        if (!getPreferences()
                .edit()
                .putBoolean(mucExplicitLeavePreferenceKey(account, jid), true)
                .commit()) {
            Log.w(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": unable to persist explicit MUC leave marker for "
                            + jid.asBareJid());
        }
    }

    private void rememberMucForgotten(final Account account, final Jid jid) {
        rememberMucExplicitLeave(account, jid);
        if (!getPreferences()
                .edit()
                .putBoolean(mucForgottenPreferenceKey(account, jid), true)
                .commit()) {
            Log.w(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": unable to persist forgotten MUC marker for "
                            + jid.asBareJid());
        }
    }

    private void clearMucExplicitLeave(final Account account, final Jid jid) {
        mucExplicitLeaveGuard.allow(account.getUuid(), jid);
        if (!getPreferences()
                .edit()
                .remove(mucExplicitLeavePreferenceKey(account, jid))
                .remove(mucForgottenPreferenceKey(account, jid))
                .commit()) {
            Log.w(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": unable to clear explicit MUC leave markers for "
                            + jid.asBareJid());
        }
    }

    public boolean checkIsArchived(Account account, Jid jid, Jid counterpart) {
        if (counterpart == null && isMucExplicitlyLeft(account, jid)) {
            return true;
        }
        Conversation conversation = find(account, jid, counterpart);
        if (conversation != null) {
            return conversation.getStatus() == Conversation.STATUS_ARCHIVED;
        }
        conversation = databaseBackend.findConversation(account, jid, counterpart);

        return conversation != null && conversation.getStatus() == Conversation.STATUS_ARCHIVED;
    }

    public Conversation findOrCreateConversation(
            final Account account,
            final Jid jid,
            final MessageArchiveService.Query query,
            final boolean muc,
            final boolean joinAfterCreate,
            final boolean async,
            Jid counterpart) {
        if (muc && counterpart == null && joinAfterCreate) {
            // joinAfterCreate is reserved for an explicit user action (Join / Return to channel).
            // Only that intent may clear a durable explicit-leave marker.
            clearMucExplicitLeave(account, jid);
        }
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_WAIT);
        synchronized (this.conversations) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONVERSATIONS_HOLD);
        try {
            final var cached = find(account, jid, counterpart);
            if (cached != null) {
                if (muc
                        && counterpart == null
                        && joinAfterCreate
                        && !cached.getMucOptions().online()) {
                    joinMucExplicitly(cached);
                }
                return cached;
            }

            final var existing = databaseBackend.findConversation(account, jid, counterpart);
            final Conversation conversation;
            final boolean loadMessagesFromDb;
            if (existing != null) {
                conversation = existing;
                loadMessagesFromDb = restoreFromArchive(conversation, jid, muc);
            } else {
                String conversationName;
                final Contact contact = account.getRoster().getContact(jid);
                if (contact != null) {
                    conversationName = contact.getDisplayName();
                } else {
                    conversationName = jid.getLocal();
                }

                if (muc) {
                    conversation =
                            new Conversation(
                                    conversationName,
                                    account,
                                    jid,
                                    Conversation.MODE_MULTI,
                                    counterpart);
                } else {
                    conversation =
                            new Conversation(
                                    conversationName,
                                    account,
                                    jid.asBareJid(),
                                    Conversation.MODE_SINGLE,
                                    counterpart);
                }
                this.databaseBackend.createConversation(conversation);
                loadMessagesFromDb = false;
            }
            if (muc
                    && counterpart == null
                    && joinAfterCreate
                    && conversation.setMucExplicitlyLeft(false)) {
                updateConversation(conversation);
            }
            if (async) {
                mDatabaseReaderExecutor.execute(
                        () ->
                                postProcessConversation(
                                        conversation, loadMessagesFromDb, joinAfterCreate, query));
            } else {
                postProcessConversation(conversation, loadMessagesFromDb, joinAfterCreate, query);
            }
            this.conversations.add(conversation);

            if (counterpart != null) {
                Conversation parent = find(account, jid, null);
                if (parent != null) {
                    conversation.setParentConversation(parent);
                }
            }

            updateConversationUi();
            return conversation;

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    public Conversation findConversationByUuidReliable(final String uuid) {
        final var cached = findConversationByUuid(uuid);
        if (cached != null) {
            return cached;
        }
        final var existing = databaseBackend.findConversation(uuid);
        if (existing == null) {
            return null;
        }
        Log.d(
                Config.LOGTAG,
                existing.getJid().asBareJid()
                        + ": restoring conversation with "
                        + existing.getJid()
                        + " from DB");
        final Map<String, Account> accounts =
                ImmutableMap.copyOf(Maps.uniqueIndex(this.accounts, Account::getUuid));
        existing.setAccount(accounts.get(existing.getAccountUuid()));
        final boolean keepArchived =
                existing.getMode() == Conversational.MODE_MULTI
                        && existing.getNextCounterpart() == null
                        && existing.isMucExplicitlyLeft()
                        && existing.getStatus() == Conversation.STATUS_ARCHIVED;
        final boolean loadMessagesFromDb =
                keepArchived
                        ? existing.messagesLoaded.compareAndSet(true, false)
                        : restoreFromArchive(existing);
        final boolean joinAfterRestore =
                existing.getMode() == Conversational.MODE_MULTI && !keepArchived;
        mDatabaseReaderExecutor.execute(
                () ->
                        postProcessConversation(
                                existing, loadMessagesFromDb, joinAfterRestore, null));
        this.conversations.add(existing);

        Jid counterpart = existing.getNextCounterpart();
        if (counterpart != null) {
            Conversation parent = find(existing.getAccount(), existing.getJid(), null);
            if (parent != null) {
                existing.setParentConversation(parent);
            }
        }

        updateConversationUi();
        return existing;
    }

    private boolean restoreFromArchive(
            final Conversation conversation, final Jid jid, final boolean muc) {
        if (muc) {
            conversation.setMode(Conversation.MODE_MULTI);
            conversation.setContactJid(jid);
        } else {
            conversation.setMode(Conversation.MODE_SINGLE);
            conversation.setContactJid(jid.asBareJid());
        }
        return restoreFromArchive(conversation);
    }

    private boolean restoreFromArchive(final Conversation conversation) {
        conversation.setStatus(Conversation.STATUS_AVAILABLE);
        databaseBackend.updateConversation(conversation);
        return conversation.messagesLoaded.compareAndSet(true, false);
    }

    private void postProcessConversation(
            final Conversation c,
            final boolean loadMessagesFromDb,
            final boolean joinAfterCreate,
            final MessageArchiveService.Query query) {
        final var singleMode = c.getMode() == Conversational.MODE_SINGLE;
        final var account = c.getAccount();
        if (loadMessagesFromDb) {
            List<Message> messages = databaseBackend.getMessages(c, Config.PAGE_SIZE);
            hydrateProtectedTextMessages(messages);
            restoreRepliesForMessages(c, messages);
            c.addAll(0, messages, false);
            updateConversationUi();
            c.messagesLoaded.set(true);
        }
        if (account.getXmppConnection() != null
                && !c.getContact().isBlocked()
                && account.getXmppConnection().getFeatures().mam()
                && singleMode) {
            if (query == null) {
                mMessageArchiveService.query(c);
            } else {
                if (query.getConversation() == null) {
                    mMessageArchiveService.query(c, query.getStart(), query.isCatchup());
                }
            }
        }
        if (joinAfterCreate) {
            joinMuc(c);
        }
    }

    public void archiveConversation(Conversation conversation) {
        if (conversation != null
                && conversation.getMode() == Conversation.MODE_MULTI
                && conversation.getNextCounterpart() == null) {
            // Persist explicit leave before the async DB writer is involved. This keeps reconnect,
            // MAM and invitations from reviving the room while preserving its local history.
            rememberMucExplicitLeave(conversation.getAccount(), conversation.getJid());
            if (conversation.setMucExplicitlyLeft(true)) {
                updateConversation(conversation);
            }
        }
        archiveConversation(conversation, true);
    }

    public void leaveMucAndForget(final Conversation conversation) {
        if (conversation == null
                || conversation.getMode() != Conversation.MODE_MULTI
                || conversation.getNextCounterpart() != null) {
            return;
        }
        final Account account = conversation.getAccount();
        rememberMucForgotten(account, conversation.getJid());

        final Bookmark bookmark = conversation.getBookmark();
        if (bookmark != null) {
            bookmark.setConversation(null);
            deleteBookmark(account, bookmark);
        }

        // First perform the protocol leave and remove the live conversation, then retire local
        // message/media content and delete the archived conversation row.
        destroyConversation(conversation);
    }

    public void destroyConversation(Conversation conversation) {
        archiveConversation(conversation);
        final Runnable runnable =
                () -> {
                    if (!retireAndDeleteSecureConversationMessages(conversation)) {
                        return;
                    }
                    ScopedAccountSecretVaultV1.storeString(
                            getApplicationContext(),
                            conversation.getAccount().getUuid(),
                            "DRAFT_TEXT",
                            conversation.getUuid(),
                            null);
                    ScopedAccountSecretVaultV1.storeString(
                            getApplicationContext(),
                            conversation.getAccount().getUuid(),
                            "MUC_PASSWORD",
                            conversation.getUuid(),
                            null);

                    if (!databaseBackend.deleteConversation(
                            conversation.getAccount(),
                            conversation.getContactJid().asBareJid(),
                            conversation.getNextCounterpart())) {
                        Log.d(
                                Config.LOGTAG,
                                conversation.getJid().asBareJid()
                                        + ": unable to delete conversation");
                    }
                };
        mDatabaseWriterExecutor.execute(runnable);
    }

    private void archiveConversation(
            Conversation conversation, final boolean maySynchronizeWithBookmarks) {
        getNotificationService().clear(conversation);
        conversation.setStatus(Conversation.STATUS_ARCHIVED);
        persistSecureDraft(conversation, null);
        synchronized (this.conversations) {
            getMessageArchiveService().kill(conversation);
            if (conversation.getMode() == Conversation.MODE_MULTI) {
                if (conversation.getNextCounterpart() == null) {
                    final Bookmark bookmark = conversation.getBookmark();
                    if (maySynchronizeWithBookmarks && bookmark != null) {
                        if (conversation.getMucOptions().getError() == MucOptions.Error.DESTROYED
                                && conversation.getAccount().getStatus() == Account.State.ONLINE) {
                            Account account = bookmark.getAccount();
                            bookmark.setConversation(null);
                            deleteBookmark(account, bookmark);
                        } else if (bookmark.autojoin()) {
                            bookmark.setAutojoin(false);
                            createBookmark(bookmark.getAccount(), bookmark);
                        }
                    }
                    leaveMuc(conversation);
                }
            } else {
                if (conversation
                        .getContact()
                        .getOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST)) {
                    stopPresenceUpdatesTo(conversation.getContact());
                }
            }
            conversation.endOtrIfNeeded();
            updateConversation(conversation);
            this.conversations.remove(conversation);
            updateConversationUi();
        }
    }

    public void stopPresenceUpdatesTo(Contact contact) {
        Log.d(Config.LOGTAG, "Canceling presence request from " + contact.getJid().toString());
        sendPresencePacket(contact.getAccount(), mPresenceGenerator.stopPresenceUpdatesTo(contact));
        contact.resetOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST);
    }

    public boolean createAccount(final Account account) {
        account.initAccountServices(this);

        // New authentication secrets must become durable in Account Secret Vault before the
        // account row exists. This removes the crash/WAL window where a freshly entered password
        // could briefly exist as durable plaintext in SQLite.
        if (!AccountSecretRuntimePersistenceV1.persistIfHydrated(
                getApplicationContext(), account)) {
            Log.w(Config.LOGTAG, "new account secret vault commit failed");
            return false;
        }

        databaseBackend.createAccount(account);

        final var secretOutcome =
                new AccountSecretMigrationCoordinatorV1(getApplicationContext(), databaseBackend)
                        .hydrate(account);
        if (!AccountSecretConnectionPolicyV1.permitsConnection(secretOutcome)) {
            Log.w(Config.LOGTAG, "protected new account secrets unavailable; blocking reconnect");
            return false;
        }

        if (CallIntegration.hasSystemFeature(this)) {
            CallIntegrationConnectionService.togglePhoneAccountAsync(this, account);
        }
        this.accounts.add(account);
        synchronizeSecureContentAccountRegistry();
        this.reconnectAccountInBackground(account);
        updateAccountUi();
        syncEnabledAccountSetting();
        toggleForegroundService();
        return true;
    }

    private void syncEnabledAccountSetting() {
        final boolean hasEnabledAccounts = hasEnabledAccounts();
        getPreferences()
                .edit()
                .putBoolean(SystemEventReceiver.SETTING_ENABLED_ACCOUNTS, hasEnabledAccounts)
                .apply();
        toggleSetProfilePictureActivity(hasEnabledAccounts);
    }

    private void toggleSetProfilePictureActivity(final boolean enabled) {
        try {
            final ComponentName name =
                    new ComponentName(this, ChooseAccountForProfilePictureActivity.class);
            final int targetState =
                    enabled
                            ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            getPackageManager()
                    .setComponentEnabledSetting(name, targetState, PackageManager.DONT_KILL_APP);
        } catch (IllegalStateException e) {
            Log.d(Config.LOGTAG, "unable to toggle profile picture activity");
        }
    }

    public boolean reconfigurePushDistributor() {
        return this.unifiedPushBroker.reconfigurePushDistributor();
    }

    private Optional<UnifiedPushBroker.Transport> renewUnifiedPushEndpoints(
            final UnifiedPushBroker.PushTargetMessenger pushTargetMessenger) {
        return this.unifiedPushBroker.renewUnifiedPushEndpoints(pushTargetMessenger);
    }

    public Optional<UnifiedPushBroker.Transport> renewUnifiedPushEndpoints() {
        return this.unifiedPushBroker.renewUnifiedPushEndpoints(null);
    }

    public UnifiedPushBroker getUnifiedPushBroker() {
        return this.unifiedPushBroker;
    }

    private void provisionAccount(final String address, final String password) {
        final Jid jid = Jid.of(address);
        final Account account = new Account(jid, password);
        account.setOption(Account.OPTION_DISABLED, true);
        Log.d(Config.LOGTAG, jid.asBareJid().toString() + ": provisioning account");
        createAccount(account);
    }

    public void createAccountFromKey(final String alias, final OnAccountCreated callback) {
        new Thread(
                        () -> {
                            try {
                                final X509Certificate[] chain =
                                        KeyChain.getCertificateChain(this, alias);
                                final X509Certificate cert =
                                        chain != null && chain.length > 0 ? chain[0] : null;
                                if (cert == null) {
                                    callback.informUser(R.string.unable_to_parse_certificate);
                                    return;
                                }
                                Pair<Jid, String> info = CryptoHelper.extractJidAndName(cert);
                                if (info == null) {
                                    callback.informUser(R.string.certificate_does_not_contain_jid);
                                    return;
                                }
                                if (findAccountByJid(info.first) == null) {
                                    final Account account = new Account(info.first, "");
                                    account.setPrivateKeyAlias(alias);
                                    account.setOption(Account.OPTION_DISABLED, true);
                                    account.setOption(Account.OPTION_FIXED_USERNAME, true);
                                    account.setDisplayName(info.second);
                                    createAccount(account);
                                    callback.onAccountCreated(account);
                                    if (Config.X509_VERIFICATION) {
                                        try {
                                            getMemorizingTrustManager()
                                                    .getNonInteractive(account.getServer())
                                                    .checkClientTrusted(chain, "RSA");
                                        } catch (CertificateException e) {
                                            callback.informUser(
                                                    R.string.certificate_chain_is_not_trusted);
                                        }
                                    }
                                } else {
                                    callback.informUser(R.string.account_already_exists);
                                }
                            } catch (Exception e) {
                                callback.informUser(R.string.unable_to_parse_certificate);
                            }
                        })
                .start();
    }

    public void updateKeyInAccount(final Account account, final String alias) {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": update key in account " + alias);
        try {
            X509Certificate[] chain =
                    KeyChain.getCertificateChain(XmppConnectionService.this, alias);
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + " loaded certificate chain");
            Pair<Jid, String> info = CryptoHelper.extractJidAndName(chain[0]);
            if (info == null) {
                showErrorToastInUi(R.string.certificate_does_not_contain_jid);
                return;
            }
            if (account.getJid().asBareJid().equals(info.first)) {
                account.setPrivateKeyAlias(alias);
                account.setDisplayName(info.second);
                databaseBackend.updateAccount(account);
                if (Config.X509_VERIFICATION) {
                    try {
                        getMemorizingTrustManager()
                                .getNonInteractive()
                                .checkClientTrusted(chain, "RSA");
                    } catch (CertificateException e) {
                        showErrorToastInUi(R.string.certificate_chain_is_not_trusted);
                    }
                    account.getAxolotlService().regenerateKeys(true);
                }
            } else {
                showErrorToastInUi(R.string.jid_does_not_match_certificate);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public boolean updateAccount(final Account account) {
        if (databaseBackend.updateAccount(account)) {
            synchronizeSecureContentAccountRegistry();
            account.setShowErrorNotification(true);
            this.statusListener.onStatusChanged(account);
            databaseBackend.updateAccount(account);
            reconnectAccountInBackground(account);
            updateAccountUi();
            getNotificationService().updateErrorNotification();
            toggleForegroundService();
            syncEnabledAccountSetting();
            mChannelDiscoveryService.cleanCache();
            if (CallIntegration.hasSystemFeature(this)) {
                CallIntegrationConnectionService.togglePhoneAccountAsync(this, account);
            }
            return true;
        } else {
            return false;
        }
    }

    public void updateAccountPasswordOnServer(
            final Account account,
            final String newPassword,
            final OnAccountPasswordChanged callback) {
        final Iq iq = getIqGenerator().generateSetPassword(account, newPassword);
        sendIqPacket(
                account,
                iq,
                (packet) -> {
                    if (packet.getType() == Iq.Type.RESULT) {
                        account.setPassword(newPassword);
                        account.setOption(Account.OPTION_MAGIC_CREATE, false);
                        databaseBackend.updateAccount(account);
                        callback.onPasswordChangeSucceeded();
                    } else {
                        callback.onPasswordChangeFailed();
                    }
                });
    }

    public enum AccountRemovalResult {
        SUCCESS,
        FAILED
    }

    public interface OnAccountRemoved {
        void onComplete(AccountRemovalResult result);
    }

    public enum ServerAccountRemovalResult {
        SUCCESS,
        SERVER_FAILED,
        LOCAL_FAILED
    }

    public interface OnServerAccountRemoved {
        void onComplete(ServerAccountRemovalResult result);
    }

    /**
     * Established accounts may own protected text/media. Their removal must retire those objects
     * while the account is still registered with Secure Content.
     */
    private boolean requiresSecureContentRetirementForAccountRemoval(final Account account) {
        return (Config.SECURE_CONTENT_MEDIA_ROLLOUT || Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT)
                && account != null
                && account.isOptionSet(Account.OPTION_LOGGED_IN_SUCCESSFULLY);
    }

    public void unregisterAccount(final Account account, final Consumer<Boolean> callback) {
        unregisterAccountForRemoval(
                account, result -> callback.accept(result == ServerAccountRemovalResult.SUCCESS));
    }

    public void unregisterAccountForRemoval(
            final Account account, final OnServerAccountRemoved callback) {
        final Iq iqPacket = new Iq(Iq.Type.SET);
        final Element query = iqPacket.addChild("query", Namespace.REGISTER);
        query.addChild("remove");
        sendIqPacket(
                account,
                iqPacket,
                (response) -> {
                    if (response.getType() != Iq.Type.RESULT) {
                        callback.onComplete(ServerAccountRemovalResult.SERVER_FAILED);
                        return;
                    }
                    deleteAccount(
                            account,
                            result ->
                                    callback.onComplete(
                                            result == AccountRemovalResult.SUCCESS
                                                    ? ServerAccountRemovalResult.SUCCESS
                                                    : ServerAccountRemovalResult.LOCAL_FAILED));
                });
    }

    public void deleteAccount(final Account account) {
        deleteAccount(account, null);
    }

    /**
     * Removes one local account without exposing a false-success UI.
     *
     * <p>With Secure Content enabled, crypto-first local-data retirement runs while the account is
     * still registered and account-owned media writers are gated. The Account row and runtime
     * registry are removed only after that retirement succeeds.
     */
    public void deleteAccount(final Account account, @Nullable final OnAccountRemoved callback) {
        if (account == null) {
            completeAccountRemoval(callback, AccountRemovalResult.FAILED);
            return;
        }
        final AxolotlService uiOwner = account.getAxolotlService();
        final var uiTrust = uiOwner == null ? null : uiOwner.getUiTrustResolver();
        if (uiTrust != null) uiTrust.beginMutation();
        final AtomicBoolean uiFinished = new AtomicBoolean();
        final OnAccountRemoved observed = result -> {
            if (uiFinished.compareAndSet(false, true) && uiTrust != null) {
                if (result == AccountRemovalResult.SUCCESS) uiOwner.closeUiTrustResolver();
                uiTrust.endMutation();
            }
            completeAccountRemoval(callback, result);
        };
        try {
        mPushManagementService.disconnect(account);
        if (requiresSecureContentRetirementForAccountRemoval(account)) {
            deleteAccountWithSecureRetirement(account, observed);
        } else {
            deleteAccountAfterProtectedContentRetired(account, observed);
        }
        } catch (RuntimeException error) {
            if (uiFinished.compareAndSet(false, true) && uiTrust != null) uiTrust.endMutation();
            throw error;
        }
    }

    private void deleteAccountWithSecureRetirement(
            final Account account, @Nullable final OnAccountRemoved callback) {
        final String accountUuid = account.getUuid();
        mDatabaseWriterExecutor.execute(
                () -> {
                    AccountRemovalResult result = AccountRemovalResult.FAILED;
                    beginSecureContentAccountCleanup(account);
                    try {
                        if (findAccountByUuid(accountUuid) != account) {
                            throw new IllegalStateException("Account is no longer available");
                        }
                        runWithSecureContentAccountMutationsQuiesced(
                                () -> {
                                    clearLocalAccountDataUnderCleanupGate(account, false);
                                    if (!retireAndDeleteAccountPersistence(account)) {
                                        throw new IllegalStateException(
                                                "Unable to retire account persistence");
                                    }
                                    prepareAccountRuntimeForRemoval(account);
                                    releaseDeletedAccountRuntime(account);
                                });
                        result = AccountRemovalResult.SUCCESS;
                    } catch (final Exception exception) {
                        Log.e(Config.LOGTAG, "unable to remove account safely", exception);
                    } finally {
                        endSecureContentAccountCleanup(account);
                    }
                    completeAccountRemoval(callback, result);
                });
    }

    private void deleteAccountAfterProtectedContentRetired(
            final Account account, @Nullable final OnAccountRemoved callback) {
        mDatabaseWriterExecutor.execute(
                () -> {
                    AccountRemovalResult result = AccountRemovalResult.FAILED;
                    try {
                        if (findAccountByUuid(account.getUuid()) != account) {
                            throw new IllegalStateException("Account is no longer available");
                        }
                        if (!account.isOptionSet(Account.OPTION_LOGGED_IN_SUCCESSFULLY)) {
                            // An unfinished registration must stop owning a live connection before
                            // its protected account state is retired. Otherwise registration or
                            // post-connect callbacks can race the vault/database deletion.
                            account.setOption(Account.OPTION_DISABLED, true);
                            if (account.getXmppConnection() != null) {
                                disconnect(account, true);
                            }
                        }
                        if (!retireAndDeleteAccountPersistence(account)) {
                            throw new IllegalStateException("Unable to retire account persistence");
                        }
                        prepareAccountRuntimeForRemoval(account);
                        releaseDeletedAccountRuntime(account);
                        result = AccountRemovalResult.SUCCESS;
                    } catch (final Exception exception) {
                        Log.e(Config.LOGTAG, "unable to remove account", exception);
                    }
                    completeAccountRemoval(callback, result);
                });
    }

    private boolean retireAndDeleteAccountPersistence(final Account account) {
        for (final Bookmark bookmark : account.getBookmarks()) {
            if (!ScopedAccountSecretVaultV1.storeString(
                    getApplicationContext(),
                    account.getUuid(),
                    "BOOKMARK_PASSWORD",
                    bookmark.getJid().asBareJid().toString(),
                    null)) {
                Log.w(Config.LOGTAG, "unable to retire protected bookmark secret");
                return false;
            }
        }
        if (!databaseBackend.retireProtectedAccountScopedSecrets(account)) {
            Log.w(Config.LOGTAG, "unable to retire protected account scoped secrets");
            return false;
        }
        if (!AccountSecretRetirementV1.retireDeletedAccount(
                getApplicationContext(), account.getUuid())) {
            Log.w(Config.LOGTAG, "unable to retire account authentication secrets");
            return false;
        }
        if (!new PersistentSecureContentKeyMaterialStore(getApplicationContext())
                .retireAccountKeyMaterialForRemoval(account.getUuid())) {
            Log.w(Config.LOGTAG, "unable to retire account key material");
            return false;
        }
        if (!databaseBackend.deleteAccount(account)) {
            Log.w(Config.LOGTAG, "unable to delete account database row");
            return false;
        }
        return true;
    }

    private void prepareAccountRuntimeForRemoval(final Account account) {
        if (account.getStatus() != Account.State.ONLINE) {
            return;
        }
        account.getAxolotlService().deleteOmemoIdentity();
        for (final Conversation conversation : new ArrayList<>(conversations)) {
            if (conversation.getAccount() == account
                    && conversation.getMode() == Conversation.MODE_MULTI) {
                leaveMuc(conversation);
            }
        }
    }

    private void releaseDeletedAccountRuntime(final Account account) {
        if (account.getAxolotlService() != null) account.getAxolotlService().closeUiTrustResolver();
        final boolean connected = account.getStatus() == Account.State.ONLINE;
        synchronized (this.conversations) {
            for (final Conversation conversation : new ArrayList<>(conversations)) {
                if (conversation.getAccount() != account) {
                    continue;
                }
                conversations.remove(conversation);
                mNotificationService.clear(conversation);
            }
            if (account.getXmppConnection() != null) {
                new Thread(() -> disconnect(account, !connected)).start();
            }
            this.accounts.remove(account);
            synchronizeSecureContentAccountRegistry();
            if (CallIntegration.hasSystemFeature(this)) {
                CallIntegrationConnectionService.unregisterPhoneAccount(this, account);
            }
            this.mRosterSyncTaskManager.clear(account);
            updateAccountUi();
            updateConversationUi();
            updateUnreadCountBadge();
            mNotificationService.updateErrorNotification();
            syncEnabledAccountSetting();
            toggleForegroundService();
        }
    }

    private void completeAccountRemoval(
            @Nullable final OnAccountRemoved callback, final AccountRemovalResult result) {
        if (callback != null) {
            callback.onComplete(result);
        }
    }

    public void setOnConversationListChangedListener(OnConversationUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnConversationUpdates.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as ConversationListChangedListener");
            }
            this.mNotificationService.setIsInForeground(this.mOnConversationUpdates.size() > 0);
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnConversationListChangedListener(OnConversationUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnConversationUpdates.remove(listener);
            this.mNotificationService.setIsInForeground(this.mOnConversationUpdates.size() > 0);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnShowErrorToastListener(OnShowErrorToast listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnShowErrorToasts.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnShowErrorToastListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnShowErrorToastListener(OnShowErrorToast onShowErrorToast) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnShowErrorToasts.remove(onShowErrorToast);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnAccountListChangedListener(OnAccountUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnAccountUpdates.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnAccountListChangedtListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnAccountListChangedListener(OnAccountUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnAccountUpdates.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnCaptchaRequestedListener(OnCaptchaRequested listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnCaptchaRequested.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnCaptchaRequestListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnCaptchaRequestedListener(OnCaptchaRequested listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnCaptchaRequested.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnRosterUpdateListener(final OnRosterUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnRosterUpdates.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnRosterUpdateListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnRosterUpdateListener(final OnRosterUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnRosterUpdates.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnUpdateBlocklistListener(final OnUpdateBlocklist listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnUpdateBlocklist.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnUpdateBlocklistListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnUpdateBlocklistListener(final OnUpdateBlocklist listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnUpdateBlocklist.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnKeyStatusUpdatedListener(final OnKeyStatusUpdated listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnKeyStatusUpdated.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnKeyStatusUpdateListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnNewKeysAvailableListener(final OnKeyStatusUpdated listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnKeyStatusUpdated.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnRtpConnectionUpdateListener(final OnJingleRtpConnectionUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.onJingleRtpConnectionUpdate.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnJingleRtpConnectionUpdate");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeRtpConnectionUpdateListener(final OnJingleRtpConnectionUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.onJingleRtpConnectionUpdate.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    public void setOnMucRosterUpdateListener(OnMucRosterUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            remainingListeners = checkListeners();
            if (!this.mOnMucRosterUpdate.add(listener)) {
                Log.w(
                        Config.LOGTAG,
                        listener.getClass().getName()
                                + " is already registered as OnMucRosterListener");
            }
        }
        if (remainingListeners) {
            switchToForeground();
        }
    }

    public void removeOnMucRosterUpdateListener(final OnMucRosterUpdate listener) {
        final boolean remainingListeners;
        synchronized (LISTENER_LOCK) {
            this.mOnMucRosterUpdate.remove(listener);
            remainingListeners = checkListeners();
        }
        if (remainingListeners) {
            switchToBackground();
        }
    }

    private boolean isUiInForeground() {
        final android.app.Application application = getApplication();
        return application instanceof Conversations
                && ((Conversations) application).isUiInForeground();
    }

    private void onUiForegroundChanged(final boolean foreground) {
        Log.d(
                Config.LOGTAG,
                "UI lifecycle switched to " + (foreground ? "foreground" : "background"));
        for (final Account account : getAccounts()) {
            final XmppConnection connection = account.getXmppConnection();
            if (connection == null || account.getStatus() != Account.State.ONLINE) {
                continue;
            }
            applyDesiredClientStateIndication(connection);
            if (!foreground) {
                // Replace any shorter foreground alarm with the background cadence.
                final long backgroundPingInterval = getPingIntervalMillis(account, false);
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": background ping interval="
                                + (backgroundPingInterval / 1000L)
                                + "s");
                scheduleWakeUpCall(backgroundPingInterval, account.getUuid().hashCode());
            }
        }
    }

    private void applyDesiredClientStateIndication(final XmppConnection connection) {
        if (connection == null || !connection.getFeatures().csi()) {
            return;
        }
        if (isUiInForeground()) {
            connection.sendActive();
        } else {
            connection.sendInactive();
        }
    }

    public void restoreClientStateAfterStreamResume(final Account account) {
        if (account == null) {
            return;
        }
        final XmppConnection connection = account.getXmppConnection();
        if (connection != null) {
            applyDesiredClientStateIndication(connection);
        }
    }

    private long getPingIntervalMillis(final Account account, final boolean isUiAction) {
        if (isUiAction) {
            return Config.PING_MIN_INTERVAL * 1000L;
        }
        final XmppConnection connection = account == null ? null : account.getXmppConnection();
        final boolean pushBackedBackground =
                !isUiInForeground()
                        && connection != null
                        && connection.getFeatures().csi()
                        && connection.getFeatures().sm()
                        && mPushManagementService.available(account);
        return (pushBackedBackground
                        ? Config.PUSH_BACKGROUND_PING_INTERVAL
                        : Config.PING_MAX_INTERVAL)
                * 1000L;
    }

    public boolean checkListeners() {
        return (this.mOnAccountUpdates.isEmpty()
                && this.mOnConversationUpdates.isEmpty()
                && this.mOnRosterUpdates.isEmpty()
                && this.mOnCaptchaRequested.isEmpty()
                && this.mOnMucRosterUpdate.isEmpty()
                && this.mOnUpdateBlocklist.isEmpty()
                && this.mOnShowErrorToasts.isEmpty()
                && this.onJingleRtpConnectionUpdate.isEmpty()
                && this.mOnKeyStatusUpdated.isEmpty());
    }

    private void switchToForeground() {
        toggleSoftDisabled(false);
        if (isSecureConnectivityBlocked()) {
            enforceSecureConnectivityBlocked();
            this.mNotificationService.setIsInForeground(true);
            Log.d(Config.LOGTAG, "foreground entered while secure connectivity is blocked");
            return;
        }
        final boolean broadcastLastActivity = broadcastLastActivity();
        for (Conversation conversation : getConversations()) {
            if (conversation.getMode() == Conversation.MODE_MULTI) {
                conversation.getMucOptions().resetChatState();
            } else {
                conversation.setIncomingChatState(Config.DEFAULT_CHAT_STATE);
            }
        }
        for (Account account : getAccounts()) {
            if (account.getStatus() == Account.State.ONLINE) {
                account.deactivateGracePeriod();
                final XmppConnection connection = account.getXmppConnection();
                if (connection != null) {
                    if (broadcastLastActivity) {
                        sendPresence(
                                account,
                                false); // send new presence but don't include idle because we are
                        // not
                    }
                }
            }
        }
        Log.d(Config.LOGTAG, "app switched into foreground");
    }

    private void switchToBackground() {
        final boolean broadcastLastActivity = broadcastLastActivity();
        if (broadcastLastActivity) {
            mLastActivity = System.currentTimeMillis();
            final SharedPreferences.Editor editor = getPreferences().edit();
            editor.putLong(SETTING_LAST_ACTIVITY_TS, mLastActivity);
            editor.apply();
        }
        for (Account account : getAccounts()) {
            if (account.getStatus() == Account.State.ONLINE) {
                XmppConnection connection = account.getXmppConnection();
                if (connection != null) {
                    if (broadcastLastActivity) {
                        sendPresence(account, true);
                    }
                }
            }
        }
        this.mNotificationService.setIsInForeground(false);
        Log.d(Config.LOGTAG, "app switched into background");
    }

    private static boolean isRootMucConversation(Conversation conversation) {
        return conversation.getMode() == Conversation.MODE_MULTI
                && conversation.getNextCounterpart() == null;
    }

    public void connectMultiModeConversations(Account account) {
        List<Conversation> conversations = getConversations();
        for (Conversation conversation : conversations) {
            if (isRootMucConversation(conversation)
                    && conversation.getAccount() == account
                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE
                    && !conversation.isMucExplicitlyLeft()) {
                joinMuc(conversation);
            }
        }
    }

    public void mucSelfPingAndRejoin(final Conversation conversation) {
        if (!isRootMucConversation(conversation)) return;
        synchronized (conversation) {
            if (!canCheckMembership(conversation, conversation.getAccount(), conversation.getMucOptions())) return;
            final MembershipCheck check = new MembershipCheck(conversation.getAccount(), conversation.getMucOptions());
            synchronized (mucMembershipChecks) {
                if (mucMembershipChecks.containsKey(conversation)) return;
                mucMembershipChecks.put(conversation, check);
            }
            synchronized (check.account.inProgressConferencePings) {
                check.account.inProgressConferencePings.add(conversation);
            }
            sendMembershipPing(conversation, check);
        }
    }

    private boolean canCheckMembership(Conversation room, Account account, MucOptions options) {
        return !destroyed && isRootMucConversation(room) && room.getAccount() == account
                && options.getConversation() == room
                && account.getStatus() == Account.State.ONLINE
                && room.getStatus() == Conversation.STATUS_AVAILABLE
                && getConversations().contains(room) && room.getMucOptions() == options
                && !room.isMucExplicitlyLeft() && !isMucExplicitlyLeft(account, room.getJid())
                && !options.getJoinAttempt().isPending() && options.onRenameListener == null
                && (options.online() || options.getError() == MucOptions.Error.TECHNICAL_PROBLEMS);
    }

    private void sendMembershipPing(Conversation room, MembershipCheck check) {
        final int sequence = ++check.sequence;
        final Iq ping = new Iq(Iq.Type.GET);
        ping.setTo(check.self);
        ping.addChild("ping", Namespace.PING);
        sendIqPacket(check.account, ping, response -> dispatchMucJoinTimeout(() -> {
            boolean confirmed = false;
            synchronized (room) {
                synchronized (mucMembershipChecks) {
                    if (mucMembershipChecks.get(room) != check || check.sequence != sequence) return;
                }
                ++check.sequence; // a transport callback may complete this probe only once
                if (!canCheckMembership(room, check.account, check.options)
                        || !check.self.equals(check.options.getSelf().getFullJid())) {
                    cancelMembershipCheck(room);
                    return;
                }
                if (check.epoch != check.options.getJoinAttempt().getEpoch()) {
                    cancelMembershipCheck(room);
                    if (check.options.getError() == MucOptions.Error.TECHNICAL_PROBLEMS) mucSelfPingAndRejoin(room);
                    return;
                }
                final String error = response.getErrorCondition();
                final boolean membership = response.getType() == Iq.Type.RESULT
                        || (response.getType() == Iq.Type.ERROR
                            && ("service-unavailable".equals(error) || "feature-not-implemented".equals(error)));
                final boolean uncertain = response.getType() == Iq.Type.TIMEOUT
                        || error == null || "item-not-found".equals(error)
                        || "remote-server-not-found".equals(error) || "remote-server-timeout".equals(error);
                if (membership) {
                    cancelMembershipCheck(room);
                    if (!check.options.online()) {
                        check.options.setError(MucOptions.Error.NONE);
                        check.options.setOnline();
                        check.options.getJoinAttempt().confirmMembershipCheck();
                        confirmed = true;
                        updateConversationUi();
                    }
                } else if (uncertain) {
                    if (check.remaining-- > 0) {
                        check.retry = scheduleMucMembershipRetry(() -> {
                            synchronized (room) {
                                synchronized (mucMembershipChecks) {
                                    if (mucMembershipChecks.get(room) != check) return;
                                }
                                if (canCheckMembership(room, check.account, check.options)) sendMembershipPing(room, check);
                                else cancelMembershipCheck(room);
                            }
                        });
                        if (check.retry == null) cancelMembershipCheck(room);
                    } else cancelMembershipCheck(room);
                } else {
                    cancelMembershipCheck(room);
                    final RoomRecovery recovery;
                    synchronized (mucRoomRecoveries) {
                        recovery = mucRoomRecoveries.get(room);
                        if (recovery != null && recovery.task != null) {
                            recovery.task.cancel(false);
                            recovery.task = null;
                        }
                    }
                    joinMuc(room, null, false, recovery);
                }
            }
            if (confirmed) onMucJoinConfirmed(check.options);
        }), (long) Config.CONNECT_DISCO_TIMEOUT);
    }

    ScheduledFuture<?> scheduleMucMembershipRetry(Runnable retry) {
        return scheduleServiceTask(retry, Config.CONNECT_DISCO_TIMEOUT, TimeUnit.SECONDS);
    }

    private void cancelMembershipCheck(Conversation room) {
        final MembershipCheck check;
        synchronized (mucMembershipChecks) { check = mucMembershipChecks.remove(room); }
        if (check != null) {
            if (check.retry != null) check.retry.cancel(false);
            synchronized (check.account.inProgressConferencePings) {
                check.account.inProgressConferencePings.remove(room);
            }
        }
    }

    private void cancelMembershipChecks(Account account) {
        for (Conversation room : getConversations()) {
            synchronized (room) {
                if (room.getAccount() == account && account.getStatus() != Account.State.ONLINE) {
                    cancelMembershipCheck(room);
                    cancelRoomRecovery(room);
                    synchronized (pendingMucCatchups) {
                        PendingMucCatchup removed = pendingMucCatchups.remove(room);
                        if (removed != null) removed.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                    }
                }
            }
        }
    }

    private boolean interruptMucJoinIfOffline(Conversation room, MucOptions options) {
        final Account account = room.getAccount();
        if (!destroyed && room.getMucOptions() == options
                && options.getJoinAttempt().isPending() && options.autoPushConfiguration()
                && room.getStatus() == Conversation.STATUS_AVAILABLE
                && account.getStatus() != Account.State.ONLINE
                && account.getStatus() != Account.State.DISABLED
                && account.getStatus() != Account.State.LOGGED_OUT) {
            options.setOffline();
            onMucJoinStateChanged(options);
            synchronized (interruptedMucJoins) {
                if (!destroyed) interruptedMucJoins.put(options, account);
            }
            dispatchMucJoinTimeout(() -> {
                if (account.getStatus() == Account.State.ONLINE) recoverInterruptedMucJoins(account);
            });
            return true;
        }
        return false;
    }

    private boolean isCurrentMucJoin(final Conversation conversation, final MucOptions options) {
        return !destroyed && conversation.getMucOptions() == options
                && conversation.getStatus() != Conversation.STATUS_ARCHIVED
                && conversation.getAccount().getStatus() == Account.State.ONLINE
                && (options.getJoinAttempt().isPending() || options.online());
    }

    private ScheduledFuture<?> scheduleServiceTask(Runnable work, long delay, TimeUnit unit) {
        synchronized (serviceWorkAdmission) {
            if (destroyed) return null;
            try {
                return internalPingExecutor.schedule(ContentPersistenceDiagnostics.worker(Stage.SERVICE_TIMER, () -> {
                    if (!destroyed) work.run();
                }), delay, unit);
            } catch (RejectedExecutionException closed) {
                return null;
            }
        }
    }

    ScheduledFuture<?> scheduleMucJoinTimeout(final Runnable timeout) {
        // Use the existing connection budget, not a short authentication-specific delay.
        return scheduleServiceTask(timeout, Config.CONNECT_TIMEOUT, TimeUnit.SECONDS);
    }

    void dispatchMucJoinTimeout(final Runnable timeout) {
        // Never process an IQ timeout inline: a UI join acquires its room monitor before the
        // transport callback table. Shutdown owns cleanup if this dispatch is refused.
        scheduleServiceTask(timeout, 0, TimeUnit.MILLISECONDS);
    }

    void timeoutMucJoin(final Conversation conversation, final MucOptions options) {
        synchronized (conversation) {
            if (conversation.getMucOptions() != options || !options.getJoinAttempt().isPending()) {
                return;
            }
            if (destroyed || conversation.getStatus() == Conversation.STATUS_ARCHIVED
                    || conversation.getAccount().getStatus() != Account.State.ONLINE) {
                if (!interruptMucJoinIfOffline(conversation, options)) {
                    options.getJoinAttempt().finish();
                    onMucJoinStateChanged(options);
                }
                return;
            }
            options.setError(MucOptions.Error.REMOTE_SERVER_TIMEOUT);
            onMucJoinStateChanged(options);
            updateConversationUi();
        }
    }

    private boolean confirmedRootMembership(MucOptions options) {
        final Conversation root = options.getConversation();
        return isRootMucConversation(root) && isCurrentMucJoin(root, options)
                && root.getStatus() == Conversation.STATUS_AVAILABLE
                && getConversations().contains(root) && options.online()
                && !root.isMucExplicitlyLeft() && !isMucExplicitlyLeft(root.getAccount(), root.getJid())
                && (!options.getJoinAttempt().hasStarted()
                    || options.getJoinAttempt().hasConfirmedMembership());
    }

    private boolean eligiblePrivateMucQueue(Conversation pm, MucOptions options) {
        final Conversation root = options.getConversation();
        final Jid target = pm.getNextCounterpart();
        final MucOptions.User recipient = target == null ? null : options.findUserByFullJid(target);
        return pm.getMode() == Conversation.MODE_MULTI && target != null
                && pm.getAccount() == root.getAccount()
                && pm.getStatus() == Conversation.STATUS_AVAILABLE
                && !pm.isMucExplicitlyLeft() && !isMucExplicitlyLeft(pm.getAccount(), pm.getJid())
                && pm.getParentConversation() == root && pm.getMucOptions() == options && options.allowPm()
                && target.asBareJid().equals(root.getJid().asBareJid())
                && recipient != null && recipient.getRole() != MucOptions.Role.NONE;
    }

    private boolean eligiblePrivateMucMessage(Message message) {
        final Conversation conversation = (Conversation) message.getConversation();
        if (conversation.getMode() != Conversation.MODE_MULTI) return true;
        if (conversation.getNextCounterpart() != null && !message.isPrivateMessage()) return false;
        if (!message.isPrivateMessage()) return true;
        final MucOptions options = conversation.getMucOptions();
        final Jid target = message.getCounterpart();
        if (target == null || !target.asBareJid().equals(options.getConversation().getJid().asBareJid())) return false;
        final MucOptions.User recipient = options.findUserByFullJid(target);
        if (!options.allowPm() || recipient == null || recipient.getRole() == MucOptions.Role.NONE) return false;
        if (!sameMucPrivateRecipient(message, recipient)) return false;
        return conversation.getNextCounterpart() == null
                || (target.equals(conversation.getNextCounterpart()) && eligiblePrivateMucQueue(conversation, options));
    }

    private boolean sameMucPrivateRecipient(Message message, MucOptions.User recipient) {
        final Jid real = message.getTrueCounterpart();
        final String occupant = message.getOccupantId();
        return (real == null || (recipient.getRealJid() != null
                    && real.asBareJid().equals(recipient.getRealJid().asBareJid())))
                && (occupant == null || occupant.equals(recipient.getOccupantId()));
    }

    private void releaseConfirmedMucQueue(Conversation conversation, MucOptions options, Jid onlyTarget) {
        if (!confirmedRootMembership(options)) return;
        if (conversation != options.getConversation() && !eligiblePrivateMucQueue(conversation, options)) return;
        conversation.findWaitingMessages(message -> {
            if (conversation.getNextCounterpart() != null && !message.isPrivateMessage()) return;
            if (onlyTarget != null && (!message.isPrivateMessage()
                    || !onlyTarget.equals(message.getCounterpart()))) return;
            if (message.isPrivateMessage()) {
                final Jid target = message.getCounterpart();
                if (target == null || (conversation.getNextCounterpart() != null
                        && !target.equals(conversation.getNextCounterpart()))) return;
                final MucOptions.User recipient = options.findUserByFullJid(target);
                if (recipient == null || !options.allowPm() || recipient.getRole() == MucOptions.Role.NONE) return;
                if (!sameMucPrivateRecipient(message, recipient)) {
                    markMessage(message, Message.STATUS_SEND_FAILED, Message.ERROR_MESSAGE_MUC_RECIPIENT_UNVERIFIED);
                    return;
                }
            }
            if (!isDeferredMediaCaptionBlocked(conversation, message)) resendMessage(message, true);
        });
    }

    /** Available presence resumes only the exact recipient's queue; no join or timer is needed. */
    public void onMucPrivateRecipientAvailable(final MucOptions options, final Jid target) {
        final Conversation root = options.getConversation();
        final long generation;
        final Account account = root.getAccount();
        synchronized (root) {
            if (!confirmedRootMembership(options) || target == null || target.isBareJid()
                    || !target.asBareJid().equals(root.getJid().asBareJid())) return;
            if (target.equals(options.getSelf().getFullJid()) || options.findUserByFullJid(target) == null) return;
            generation = options.getJoinAttempt().getMembershipGeneration();
        }
        final String key = root.getUuid() + ":" + generation + ":" + target;
        synchronized (pendingMucPrivateReleases) {
            if (!pendingMucPrivateReleases.add(key)) return;
        }
        dispatchMucJoinCatchup(() -> {
            try {
                synchronized (root) {
                    if (root.getAccount() != account || !confirmedRootMembership(options)
                            || options.getJoinAttempt().getMembershipGeneration() != generation) return;
                }
                final MucOptions.User recipient = options.findUserByFullJid(target);
                if (recipient == null || recipient.getRole() == MucOptions.Role.NONE || !options.allowPm()) return;
                for (Conversation conversation : getConversations()) {
                    if (conversation != root && !eligiblePrivateMucQueue(conversation, options)) continue;
                    if (conversation != root && !target.equals(conversation.getNextCounterpart())) continue;
                    releaseConfirmedMucQueue(conversation, options, target);
                }
            } finally {
                synchronized (pendingMucPrivateReleases) { pendingMucPrivateReleases.remove(key); }
            }
        });
    }

    // Overridden only by controlled test services that model conversation persistence.
    boolean writeMucRecoveryAnchorRow(Conversation.AttributeWrite write) {
        return databaseBackend.updateConversationForMam(write);
    }

    private void persistMucRecoveryAnchor(Conversation room, MamReference start) {
        final boolean written;
        try {
            written = room.persistMucRecoveryAnchor(start, this::writeMucRecoveryAnchorRow);
        } catch (RuntimeException failed) {
            if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(room, true,
                    "event=MAM_SCOPE_CHECKPOINT kind=INITIAL_ANCHOR write=EXCEPTION:" + failed.getClass().getSimpleName());
            throw failed;
        }
        if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(room, !written,
                "event=MAM_SCOPE_CHECKPOINT kind=INITIAL_ANCHOR accepted=" + written);
        if (!written) {
            throw new IllegalStateException("MAM recovery anchor row was not updated");
        }
    }

    /**
     * Capture IDs before the next stream can admit live messages. Verification and persistence
     * run on the database writer. An existing gap always retains its earlier lower bound.
     */
    void freezeMucReconnectGaps(Account account) {
        if (destroyed || databaseBackend == null) return;
        for (Conversation room : getConversations()) {
            if (room.getAccount() != account || !isRootMucConversation(room)
                    || room.getStatus() != Conversation.STATUS_AVAILABLE || room.isMucExplicitlyLeft()) continue;
            final var older = room.getMucRecoveryState();
            if (older == null) continue;
            final var boundary = room.getMucDisconnectBoundary();
            if (boundary == null || boundary.cursor().getReference().equals(older.anchor().getReference())) continue;
            final MamReference cutoff = recoverProvenMamBoundary(room, boundary.cursor());
            final String id = cutoff.getReference();
            final var frozen = new FrozenMucAnchor(room, cutoff);
            if (pendingMucGapWrites.putIfAbsent(room, frozen) != null) continue;
            dispatchMucRecoveryWrite(() -> {
                try {
                    if (destroyed || room.getAccount() != frozen.account || !isRootMucConversation(room)
                            || !frozen.room.equals(room.getJid().asBareJid())
                            || room.getStatus() != Conversation.STATUS_AVAILABLE || room.isMucExplicitlyLeft()
                            || room.getMucReconnectGap() != null) return;
                    final var current = room.getMucRecoveryState();
                    if (current == null || !sameRecoveryFloor(older.anchor(), current.anchor())
                            || !java.util.Objects.equals(older.clear(), current.clear())) return;
                    final var rows = databaseBackend.getMamMucIdentityCandidates(room, id, null);
                    if (rows.size() != 1 || !boundary.uuid().equals(rows.get(0).getUuid())) return;
                    final Message row = rows.get(0);
                    if (!room.getUuid().equals(row.getConversationUuid()) || row.isPrivateMessage()
                            || row.isDeleted() || row.isRetracted() || row.isModerated()) return;
                    final boolean written = room.persistMucReconnectGap(current, cutoff, this::writeMucRecoveryAnchorRow);
                    if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(room, !written,
                            "event=MAM_SCOPE_CHECKPOINT kind=RECONNECT_GAP accepted=" + written
                            + " anchor_age_days=" + MamDiagnostics.ageDays(cutoff.getTimestamp(), System.currentTimeMillis()));
                    if (!written) {
                        MamDiagnostics.recoveryTrace(room, true).checkpointRejected();
                    }
                } catch (RuntimeException failure) {
                    if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(room, true,
                            "event=MAM_SCOPE_CHECKPOINT kind=RECONNECT_GAP write=EXCEPTION:" + failure.getClass().getSimpleName());
                    MamDiagnostics.recoveryTrace(room, true).stop(MamDiagnostics.Reason.CHECKPOINT, false, null);
                } finally {
                    pendingMucGapWrites.remove(room, frozen);
                    onMucHistoryQueryFinished(room);
                }
            });
        }
    }

    private static MamReference mucRecoveryStart(Conversation room) {
        final MamReference older = room.getMucRecoveryAnchor();
        final var gap = room.getMucReconnectGap();
        return older != null ? older : gap == null ? null : gap.anchor();
    }

    private MamReference recoverProvenMamBoundary(Conversation room, MamReference reference) {
        if (reference.getReference() == null || reference.getArchiveNamespace() != null) return reference;
        final String namespace = MessageArchiveService.Version.get(room.getAccount(), room).namespace;
        return room.hasProvenMamBoundary(reference.getReference(), namespace, getAutomaticMessageDeletionSeconds())
                ? new MamReference(reference.getTimestamp(), reference.getReference(), namespace) : reference;
    }

    private static MessageArchiveService.MucHistoryPurpose mucRecoveryPurpose(Conversation room) {
        final var marker = room.getMucRecoveryState();
        return marker != null && marker.isBootstrap()
                ? MessageArchiveService.MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP
                : MessageArchiveService.MucHistoryPurpose.MISSING_RANGE_RECOVERY;
    }

    public void onMucJoinConfirmed(final MucOptions options) {
        MamDiagnostics.event(MamDiagnostics.Event.JOIN_CONFIRMED);
        onMucJoinConfirmed(options, options.getJoinAttempt().getMembershipGeneration());
    }

    private void onMucJoinConfirmed(final MucOptions options, long expectedGeneration) {
        final Conversation root = options.getConversation();
        final long generation;
        final Account account;
        final Jid roomJid;
        PendingMucCatchup historyProbe = null;
        FrozenMucAnchor probeAnchor = null;
        long probeTimelineRevision = 0;
        synchronized (root) {
            if (!confirmedRootMembership(options)
                    || options.getJoinAttempt().getMembershipGeneration() != expectedGeneration) return;
            cancelRoomRecovery(root);
            account = root.getAccount();
            roomJid = root.getJid().asBareJid();
            generation = expectedGeneration;
            final var attempt = options.getJoinAttempt();
            if (!options.mamSupport()) {
                final MamReference floor = root.getLastMessageTransmitted();
                attempt.rememberHistoryBeforeDisco(floor);
                MamDiagnostics.mucHistoryJoin(root, MamDiagnostics.AnchorSource.DISCOVERY_WAIT,
                        floor.getTimestamp() > 0, floor.getReference() != null);
                if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, false, "event=MAM_SCOPE_ANCHOR source=DISCOVERY_WAIT"
                        + " age_days=" + MamDiagnostics.ageDays(floor.getTimestamp(), System.currentTimeMillis())
                        + " cursor=" + (floor.getReference() != null));
            } else if (!attempt.hasClaimedCatchup()) {
                synchronized (pendingMucCatchups) {
                    if (destroyed) return;
                    PendingMucCatchup previous = pendingMucCatchups.get(root);
                    if (previous == null || previous.options != options || previous.generation != generation
                            || previous.account != account || !previous.room.equals(roomJid)) {
                        // Snapshot before outbound release or a deferred callback can admit live D.
                        FrozenMucAnchor anchor = unfinishedMucAnchors.get(root);
                        boolean probeFreshHistory = false;
                        final MamReference savedFloor = mucRecoveryStart(root);
                        if (anchor == null || anchor.account != account
                                || !anchor.room.equals(roomJid) || savedFloor == null) {
                            final MamReference beforeDisco = attempt.takeHistoryBeforeDisco();
                            final MamReference lastClear = root.getLastClearHistory();
                            final MamReference startAtJoin = beforeDisco == null
                                    ? root.getLastMessageTransmitted() : MamReference.max(beforeDisco, lastClear);
                            MamReference start = savedFloor == null
                                    ? recoverProvenMamBoundary(root, startAtJoin) : savedFloor;
                            final MamDiagnostics.AnchorSource source;
                            if (savedFloor != null) {
                                source = root.getMucRecoveryAnchor() == null
                                        ? MamDiagnostics.AnchorSource.SAVED_GAP : MamDiagnostics.AnchorSource.SAVED_RECOVERY;
                            } else if (lastClear.getTimestamp() > 0 && sameRecoveryFloor(startAtJoin, lastClear)) {
                                source = MamDiagnostics.AnchorSource.HISTORY_CLEAR;
                            } else if (beforeDisco != null) {
                                source = MamDiagnostics.AnchorSource.BEFORE_DISCOVERY;
                            } else {
                                source = start.getTimestamp() <= 0 ? MamDiagnostics.AnchorSource.EMPTY
                                        : MamDiagnostics.AnchorSource.LOCAL_TAIL;
                            }
                            MamDiagnostics.mucHistoryJoin(root, source, start.getTimestamp() > 0, start.getReference() != null);
                            if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, false, "event=MAM_SCOPE_ANCHOR source=" + source
                                    + " age_days=" + MamDiagnostics.ageDays(start.getTimestamp(), System.currentTimeMillis())
                                    + " cursor=" + (start.getReference() != null) + " scoped=" + (start.getArchiveNamespace() != null)
                                    + " saved=" + (savedFloor != null) + " resident=" + root.countMessages());
                            if (start.getTimestamp() < 0 && root.countMessages() == 0) start = new MamReference(0);
                            probeFreshHistory = savedFloor == null && start.getTimestamp() == 0
                                    && root.countMessages() == 0 && root.getLastClearHistory().getTimestamp() == 0;
                            // Freeze the floor before releasing live processing. An empty local
                            // database probe below is required to persist the bootstrap purpose.
                            if (savedFloor == null) persistMucRecoveryAnchor(root, start);
                            anchor = new FrozenMucAnchor(root, start);
                            unfinishedMucAnchors.put(root, anchor);
                        }
                        final PendingMucCatchup request = new PendingMucCatchup(options, anchor.start, mucRecoveryPurpose(root));
                        if (previous != null) previous.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                        pendingMucCatchups.put(root, request);
                        if (probeFreshHistory) {
                            historyProbe = request;
                            probeAnchor = anchor;
                            probeTimelineRevision = root.getTimelineRevision();
                        }
                    }
                }
            }
        }
        if (historyProbe != null) {
            // The conservative floor and request already exist before any live message can
            // race this unlocked read. A concurrent dispatcher may only claim strict recovery.
            var localProbe = MamDiagnostics.LocalHistoryProbe.UNAVAILABLE;
            try {
                final List<Message> previousRows = databaseBackend.getMessages(root, 1);
                if (previousRows != null) localProbe = previousRows.isEmpty()
                        ? MamDiagnostics.LocalHistoryProbe.EMPTY : MamDiagnostics.LocalHistoryProbe.NONEMPTY;
            } catch (RuntimeException failed) {
                Log.w(Config.LOGTAG, "MAM initial history probe failed; keeping strict recovery");
            }
            MamDiagnostics.mucHistoryProbe(root, localProbe);
            if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, false, "event=MAM_SCOPE_TRANSITION kind=BOOTSTRAP_PROBE local=" + localProbe);
            synchronized (root) {
                if (root.getAccount() != account || !root.getJid().asBareJid().equals(roomJid)
                        || !confirmedRootMembership(options)
                        || options.getJoinAttempt().getMembershipGeneration() != generation) return;
                synchronized (pendingMucCatchups) {
                    final MamReference currentFloor = root.getMucRecoveryAnchor();
                    // Only the unchanged, unclaimed request that froze an empty room may be
                    // promoted. Live/resident changes, a new floor or a new owner stay strict.
                    if (localProbe == MamDiagnostics.LocalHistoryProbe.EMPTY
                            && pendingMucCatchups.get(root) == historyProbe
                            && unfinishedMucAnchors.get(root) == probeAnchor
                            && !dispatchedMucCatchups.containsKey(root)
                            && !options.getJoinAttempt().hasClaimedCatchup()
                            && currentFloor != null
                            && currentFloor.getTimestamp() == historyProbe.start.getTimestamp()
                            && java.util.Objects.equals(currentFloor.getReference(), historyProbe.start.getReference())
                            && root.countMessages() == 0 && root.getLastMessageTransmitted().getTimestamp() == 0
                            && root.getLastClearHistory().getTimestamp() == 0
                            && root.getTimelineRevision() == probeTimelineRevision) {
                        try {
                            if (root.markMucBootstrap(root.getMucRecoveryState(), this::writeMucRecoveryAnchorRow)) {
                                pendingMucCatchups.put(root, new PendingMucCatchup(options, historyProbe.start,
                                        MessageArchiveService.MucHistoryPurpose.INITIAL_RECENT_BOOTSTRAP));
                                if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, false,
                                        "event=MAM_SCOPE_TRANSITION kind=BOOTSTRAP_PROMOTED");
                            } else if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, true,
                                    "event=MAM_SCOPE_TRANSITION kind=BOOTSTRAP_WRITE_REJECTED");
                        } catch (RuntimeException failure) {
                            if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(root, true,
                                    "event=MAM_SCOPE_TRANSITION kind=BOOTSTRAP_WRITE_EXCEPTION exception=" + failure.getClass().getSimpleName());
                            MamDiagnostics.recoveryTrace(root, false).checkpointRejected();
                        }
                    }
                }
            }
        }
        dispatchMucJoinCatchup(() -> {
            // Eligibility is checked under the room lock; DB/crypto/transport run outside it.
            final boolean release;
            synchronized (root) {
                if (root.getAccount() != account || !root.getJid().asBareJid().equals(roomJid)
                        || !confirmedRootMembership(options)
                        || options.getJoinAttempt().getMembershipGeneration() != generation) return;
                release = options.getJoinAttempt().claimQueueRelease();
            }
            if (release) releaseConfirmedMucQueue(root, options, null);
            for (Conversation pm : release ? getConversations() : java.util.Collections.<Conversation>emptyList()) {
                synchronized (root) {
                    if (root.getAccount() != account || !root.getJid().asBareJid().equals(roomJid)
                        || !confirmedRootMembership(options)
                        || options.getJoinAttempt().getMembershipGeneration() != generation) return;
                }
                if (eligiblePrivateMucQueue(pm, options)) releaseConfirmedMucQueue(pm, options, null);
            }
            drainPendingMucCatchup(root);
        });
    }

    private void drainPendingMucCatchup(Conversation room) {
        final PendingMucCatchup request;
        synchronized (pendingMucCatchups) { request = pendingMucCatchups.get(room); }
        if (request == null) return;
        final MessageArchiveService archive = getMessageArchiveService();
        // Never acquire MAM query locks while holding Conversation.
        final boolean running = archive.queryInProgress(room);
        synchronized (room) {
            synchronized (pendingMucCatchups) {
                if (pendingMucCatchups.get(room) != request) return;
                if (room.getAccount() != request.account || !room.getJid().asBareJid().equals(request.room)
                        || !confirmedRootMembership(request.options)
                        || request.options.getJoinAttempt().getMembershipGeneration() != request.generation) {
                    pendingMucCatchups.remove(room);
                    request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                    return;
                }
                if (running || pendingMucGapWrites.containsKey(room)) return; // leave the claim for completion
                pendingMucCatchups.remove(room);
                if (!request.options.getJoinAttempt().claimCatchup()) {
                    request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                    return;
                }
                dispatchedMucCatchups.put(room, request);
            }
        }
        try {
        if (request.purpose == MessageArchiveService.MucHistoryPurpose.MISSING_RANGE_RECOVERY) {
            final XmppConnection connection = request.account.getXmppConnection();
            if (connection == null) {
                finishDurableMucRecovery(room, request, HistoryActionResult.RECOVERY_INCOMPLETE);
                return;
            }
            final long transport = connection.getConnectionAttemptGeneration();
            final var gap = room.getMucReconnectGap();
            if (gap == null) {
                startOlderMucRecovery(room, request);
            } else {
                archive.catchupMUCRecovery(room, gap, request.explicitRepair, request.correctionLookupBudget,
                                (expected, floor, correctionPolicyFloor, namespace, progress, skipped, segment, rejected, trace, admission) ->
                                writeMucRecoveryPage(room, request, expected, floor, correctionPolicyFloor, namespace, progress, skipped,
                                        segment, rejected, trace, admission),
                        outcome -> dispatchMucJoinCatchup(() -> {
                            if (request.account.getXmppConnection() != connection
                                    || connection.getConnectionAttemptGeneration() != transport
                                    || request.account.getStatus() != Account.State.ONLINE
                                    || room.getMucOptions() != request.options
                                    || !confirmedRootMembership(request.options)
                                    || request.options.getJoinAttempt().getMembershipGeneration() != request.generation) {
                                finishDurableMucRecovery(room, request, HistoryActionResult.RECOVERY_INCOMPLETE);
                                return;
                            }
                            synchronized (pendingMucCatchups) {
                                if (destroyed || dispatchedMucCatchups.get(room) != request) return;
                            }
                            final var older = room.getMucRecoveryState();
                            if (outcome == HistoryActionResult.RECOVERY_ADVANCED || older == null
                                    || !request.explicitRepair && !archive.canRecoverOlderRange(room, older)) {
                                finishDurableMucRecovery(room, request, outcome);
                            } else {
                                startOlderMucRecovery(room, request, outcome);
                            }
                        }));
            }
            return;
        }
        archive.catchupMUC(room, MamReference.max(request.start, room.getLastClearHistory()), request.purpose,
                (complete, historyExhausted) -> dispatchMucJoinCatchup(() -> {
            final boolean bootstrapCommitted;
            synchronized (room) {
                synchronized (pendingMucCatchups) {
                    if (dispatchedMucCatchups.get(room) != request) {
                        request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                        return;
                    }
                    dispatchedMucCatchups.remove(room);
                    final FrozenMucAnchor anchor = unfinishedMucAnchors.get(room);
                    // The bounded query clears its own marker in the same transaction as the
                    // last page cursor. A stale callback cannot clear an obligation for a new owner.
                    bootstrapCommitted = complete && room.getMucRecoveryState() == null
                            && room.getAccount() == request.account && confirmedRootMembership(request.options)
                            && request.options.getJoinAttempt().getMembershipGeneration() == request.generation
                            && anchor != null && anchor.account == request.account
                            && anchor.room.equals(request.room) && room.getJid().asBareJid().equals(request.room)
                            && anchor.start == request.start;
                    if (bootstrapCommitted) {
                        unfinishedMucAnchors.remove(room);
                        if (historyExhausted) room.setHasMessagesLeftOnServer(false);
                    }
                }
            }
            updateConversationUi();
            if (bootstrapCommitted && room.getMucReconnectGap() != null) {
                final var outcome = retryMucHistoryRecoveryInternal(room, request::completeManual, false);
                if (outcome == HistoryActionResult.STARTED) return;
            }
            request.completeManual(bootstrapCommitted && room.getMucReconnectGap() == null
                    && !hasUnresolvedMamIdentity(room) ? HistoryActionResult.RECOVERY_COMPLETED
                    : HistoryActionResult.RECOVERY_INCOMPLETE);
            drainWaitingMucHistoryPage(room);
        }));
        } catch (RuntimeException failure) {
            archive.kill(room);
            synchronized (pendingMucCatchups) {
                if (dispatchedMucCatchups.get(room) == request) dispatchedMucCatchups.remove(room);
            }
            request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
            updateConversationUi();
        }
    }

    private void startOlderMucRecovery(Conversation room, PendingMucCatchup request) {
        startOlderMucRecovery(room, request, null);
    }

    private void startOlderMucRecovery(Conversation room, PendingMucCatchup request, HistoryActionResult gapOutcome) {
        final var marker = room.getMucRecoveryState();
        if (marker == null || !sameRecoveryFloor(request.start, marker.anchor())) {
            finishDurableMucRecovery(room, request, HistoryActionResult.RECOVERY_INCOMPLETE);
            if (marker != null) retryMucHistoryRecoveryInternal(room, null, false);
            return;
        }
        getMessageArchiveService().catchupMUCRecovery(room, marker, request.explicitRepair, request.correctionLookupBudget,
                (expected, floor, correctionPolicyFloor, namespace, progress, skipped, segment, rejected, trace, admission) ->
                        writeMucRecoveryPage(room, request, expected, floor, correctionPolicyFloor, namespace, progress, skipped,
                                segment, rejected, trace, admission),
                outcome -> dispatchMucJoinCatchup(() -> finishDurableMucRecovery(room, request,
                        gapOutcome == HistoryActionResult.RECOVERY_WINDOW_COVERED
                                && outcome == HistoryActionResult.RECOVERY_COMPLETED ? gapOutcome : outcome)));
    }

    private static boolean sameRecoveryFloor(MamReference first, MamReference second) {
        return first.getTimestamp() == second.getTimestamp()
                && java.util.Objects.equals(first.getReference(), second.getReference())
                && java.util.Objects.equals(first.getArchiveNamespace(), second.getArchiveNamespace());
    }

    private boolean writeMucRecoveryPage(Conversation room, PendingMucCatchup request,
            Conversation.MucRecoveryState expected, long floor, long correctionPolicyFloor, String namespace,
            Conversation.MucRecoveryProgress progress, Conversation.MucDeferredHistory skipped,
            MamArchiveSegment segment, String rejected, MamDiagnostics.RecoveryTrace trace, java.util.function.BooleanSupplier admission) {
        synchronized (room) {
            synchronized (pendingMucCatchups) {
                final FrozenMucAnchor anchor = unfinishedMucAnchors.get(room);
                if (destroyed || dispatchedMucCatchups.get(room) != request
                        || pendingMucCatchups.containsKey(room) || room.getAccount() != request.account
                        || !room.getJid().asBareJid().equals(request.room)
                        || !confirmedRootMembership(request.options)
                        || request.options.getJoinAttempt().getMembershipGeneration() != request.generation
                        || (!expected.isReconnectGap() && (anchor == null || anchor.start != request.start
                            || !sameRecoveryFloor(request.start, expected.anchor())))) {
                    trace.checkpointRejected();
                    return false;
                }
            }
        }
        // The attributes transaction compares the old marker and history-clear value again.
        // No room/query lock is held across SQLite.
        final java.util.function.Predicate<Conversation.AttributeWrite> writer = write -> {
            if (rejected == null) write.requireNoMamCorrectionObligations(correctionPolicyFloor);
            if (rejected == null && progress == null) write.discardSettledMamCorrections();
            return writeMucRecoveryAnchorRow(write.requireAdmission(admission));
        };
        if (rejected != null) return room.rejectMucRecoveryCursor(expected, namespace, rejected, writer);
        return progress == null ? room.clearMucRecovery(expected, skipped, segment,
                        expected.gapContentRecovery(namespace, getAutomaticMessageDeletionSeconds()) == null ? namespace : null,
                        getAutomaticMessageDeletionSeconds(), writer)
                : room.persistMucRecoveryProgress(expected, floor, namespace, progress, skipped, segment, writer);
    }

    private void finishDurableMucRecovery(Conversation room, PendingMucCatchup request, HistoryActionResult outcome) {
        final boolean cleared;
        synchronized (room) {
            synchronized (pendingMucCatchups) {
                final boolean ownsRequest = dispatchedMucCatchups.get(room) == request;
                if (ownsRequest) dispatchedMucCatchups.remove(room);
                cleared = ownsRequest && (outcome == HistoryActionResult.RECOVERY_COMPLETED
                        || outcome == HistoryActionResult.RECOVERY_WINDOW_COVERED) && mucRecoveryStart(room) == null;
                final FrozenMucAnchor anchor = unfinishedMucAnchors.get(room);
                if (cleared && anchor != null && anchor.start == request.start) {
                    unfinishedMucAnchors.remove(room);
                }
            }
        }
        updateConversationUi();
        if (outcome == HistoryActionResult.RECOVERY_ADVANCED) {
            // A cursor-only pass exhausted its budget with confirmed progress. Yield to the
            // catchup queue and resume the same range from the saved cursor so a long archive
            // keeps recovering without a reconnect or manual retry, while other rooms interleave.
            // Preserve the manual completion and repair mode: the resumed pass must still deliver
            // its terminal outcome to the original caller.
            retryMucHistoryRecoveryInternal(room, request.manualCompletion(), request.explicitRepair);
            return;
        }
        request.completeManual(cleared && !hasUnresolvedMamIdentity(room)
                ? room.getMucDeferredHistory().isEmpty() ? outcome : HistoryActionResult.RECOVERY_WINDOW_COVERED
                : outcome == HistoryActionResult.PERSISTENCE_FAILURE
                    || outcome == HistoryActionResult.IDENTITY_CONFLICT ? outcome : HistoryActionResult.RECOVERY_INCOMPLETE);
        drainWaitingMucHistoryPage(room);
    }

    void resumeMucRecoveryAfterReconnect(Account account) {
        getMessageArchiveService().cancelObsoleteMucRecoveries(account);
        // Terminal callbacks above release old dispatched owners on this same executor.
        dispatchMucJoinCatchup(() -> {
            for (Conversation room : getConversations()) {
                if (room.getAccount() == account && mucRecoveryStart(room) != null) {
                    retryMucHistoryRecoveryInternal(room, null, false);
                }
            }
        });
    }

    public enum MucHistoryRecoveryState { NONE, SYNCING, INCOMPLETE }
    public enum MucArchiveCoverage {
        UNCOVERED, COVERED_WITH_UNRESOLVED, WINDOW_COVERED_WITH_DEFERRED_HISTORY,
        COVERED_WITH_HISTORICAL_UNRESOLVED, COVERED_CONSISTENT
    }

    public boolean hasOlderMamHistory(Conversation conversation) {
        return isRootMucConversation(conversation) ? getMessageArchiveService().hasOlderMucArchive(conversation)
                : conversation.hasMessagesLeftOnServer();
    }

    boolean hasCurrentUnresolvedMamArchive(Conversation room) {
        return !room.hasUnresolvedMucClear()
                && room.hasUnavailableDeferredMamArchiveSince(getMessageArchiveService().currentUnresolvedFloor(room));
    }

    boolean hasUnresolvedMamIdentity(Conversation room) {
        return !room.hasUnresolvedMucClear()
                && room.hasUnavailableDeferredMamArchiveSince(room.getLastClearHistory().getTimestamp());
    }

    public boolean refreshUnavailableDeferredMamArchive(Conversation room, java.util.function.BooleanSupplier admission) {
        return room.refreshUnavailableDeferredMamArchive(() -> databaseBackend.unavailableDeferredMamArchive(room), admission);
    }

    /** Coverage of the requested automatic recovery window. Older history is loaded on demand. */
    public MucArchiveCoverage getMucArchiveCoverage(Conversation room) {
        if (room == null || !isRootMucConversation(room) || !confirmedRootMembership(room.getMucOptions())
                || !room.getMucOptions().mamSupport() || room.hasUnresolvedMucClear()
                || mucRecoveryStart(room) != null || room.getMucReconnectGap() != null)
            return MucArchiveCoverage.UNCOVERED;
        final String namespace = MessageArchiveService.Version.get(room.getAccount(), room).namespace;
        if (!room.hasMucArchiveProof(namespace, getAutomaticMessageDeletionSeconds())) return MucArchiveCoverage.UNCOVERED;
        if (hasCurrentUnresolvedMamArchive(room)) return MucArchiveCoverage.COVERED_WITH_UNRESOLVED;
        if (!room.getMucDeferredHistory().isEmpty()) return MucArchiveCoverage.WINDOW_COVERED_WITH_DEFERRED_HISTORY;
        return room.hasUnavailableDeferredMamArchive() ? MucArchiveCoverage.COVERED_WITH_HISTORICAL_UNRESOLVED
                : MucArchiveCoverage.COVERED_CONSISTENT;
    }

    /** A running repair still has an incomplete history until its durable proof commits. */
    public MucHistoryRecoveryState getDisplayedMucHistoryRecoveryState(Conversation room) {
        return mucHistoryRecoveryState(room, true);
    }

    public MucHistoryRecoveryState getMucHistoryRecoveryState(Conversation room) {
        return mucHistoryRecoveryState(room, false);
    }

    private MucHistoryRecoveryState mucHistoryRecoveryState(Conversation room, boolean display) {
        if (room == null || !isRootMucConversation(room)) return MucHistoryRecoveryState.NONE;
        final boolean missingRange = mucRecoveryStart(room) != null;
        // Automatic synchronization is complete when the last automatic window is proven. Unresolved
        // evidence older than the window remains available for manual repair but must not keep the
        // automatic indicator incomplete. Without a verified clock the floor is unbounded, so the
        // check stays conservative (fails closed) exactly like the coverage classification.
        final boolean unresolved = hasCurrentUnresolvedMamArchive(room);
        MamDiagnostics.incompleteHistory(room, missingRange, unresolved || hasUnresolvedMamIdentity(room));
        if (display && (missingRange || unresolved)) return MucHistoryRecoveryState.INCOMPLETE;
        if (!confirmedRootMembership(room.getMucOptions())) return MucHistoryRecoveryState.NONE;
        synchronized (pendingMucCatchups) {
            if (pendingMucCatchups.containsKey(room) || dispatchedMucCatchups.containsKey(room))
                return MucHistoryRecoveryState.SYNCING;
            if (getMessageArchiveService().isRepairingIdentity(room)) return MucHistoryRecoveryState.SYNCING;
        }
        return missingRange || unresolved ? MucHistoryRecoveryState.INCOMPLETE : MucHistoryRecoveryState.NONE;
    }

    /** Explicit retry of history only, with the same durable floor and membership. */
    public boolean retryMucHistoryRecovery(Conversation room) {
        return retryMucHistoryRecoveryResult(room) == HistoryActionResult.STARTED;
    }

    public HistoryActionResult retryMucHistoryRecoveryResult(Conversation room) {
        return retryMucHistoryRecoveryResult(room, null);
    }

    public HistoryActionResult retryMucHistoryRecoveryResult(Conversation room,
            java.util.function.Consumer<HistoryActionResult> completion) {
        final HistoryActionResult result = retryMucHistoryRecoveryInternal(room, completion, true);
        if (eu.siacs.conversations.BuildConfig.DEBUG) MamDiagnostics.scopeRoom(room, result == HistoryActionResult.PERSISTENCE_FAILURE,
                "event=MAM_ACTION_RESULT source=EXPLICIT_RETRY_DISPATCH result=" + result);
        MamDiagnostics.action(result);
        return result;
    }

    private HistoryActionResult retryMucHistoryRecoveryInternal(Conversation room,
            java.util.function.Consumer<HistoryActionResult> completion, boolean explicitRepair) {
        if (room == null || !isRootMucConversation(room)) return HistoryActionResult.MUC_NOT_JOINED;
        if (destroyed) return HistoryActionResult.OFFLINE;
        if (getMessageArchiveService().queryInProgress(room)) return HistoryActionResult.QUERY_IN_PROGRESS;
        MamDiagnostics.event(MamDiagnostics.Event.RECOVERY_RETRY);
        synchronized (room) {
            final MucOptions options = room.getMucOptions();
            final HistoryActionResult availability = mucHistoryAvailability(room);
            if (availability != HistoryActionResult.STARTED) return availability;
            synchronized (pendingMucCatchups) {
                if (destroyed) return HistoryActionResult.OFFLINE;
                if (pendingMucCatchups.containsKey(room) || dispatchedMucCatchups.containsKey(room)) return HistoryActionResult.QUERY_IN_PROGRESS;
                final MamReference start = mucRecoveryStart(room);
                if (start == null) {
                    if (!hasUnresolvedMamIdentity(room)) return HistoryActionResult.NO_ANCHOR;
                    return getMessageArchiveService().retryUnresolvedIdentity(room, completion);
                }
                FrozenMucAnchor anchor = unfinishedMucAnchors.get(room);
                if (anchor == null || anchor.account != room.getAccount()
                        || !anchor.room.equals(room.getJid().asBareJid())
                        || anchor.start.getTimestamp() != start.getTimestamp()
                        || !java.util.Objects.equals(anchor.start.getReference(), start.getReference())) {
                    anchor = new FrozenMucAnchor(room, start);
                    unfinishedMucAnchors.put(room, anchor);
                }
                options.getJoinAttempt().allowExplicitCatchupRetry();
                final PendingMucCatchup request = new PendingMucCatchup(options, anchor.start, mucRecoveryPurpose(room));
                request.explicitRepair = explicitRepair;
                request.setManualCompletion(completion);
                pendingMucCatchups.put(room, request);
            }
        }
        try {
            onMucHistoryQueryFinished(room);
        } catch (RejectedExecutionException closed) {
            synchronized (pendingMucCatchups) {
                PendingMucCatchup request = pendingMucCatchups.remove(room);
                if (request != null) request.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
            }
        }
        updateConversationUi();
        return HistoryActionResult.STARTED;
    }

    public boolean hasPendingMucCatchup(Conversation room) {
        synchronized (pendingMucCatchups) {
            return pendingMucCatchups.containsKey(room) || mucRecoveryStart(room) != null;
        }
    }

    public void onMucHistoryQueryFinished(Conversation room) {
        // IQ completion can hold the transport callback lock: acquire no room monitor here.
        dispatchMucJoinCatchup(() -> {
            drainPendingMucCatchup(room);
            drainWaitingMucHistoryPage(room);
        });
    }

    private void drainWaitingMucHistoryPage(Conversation room) {
        synchronized (pendingMucCatchups) {
            if (!waitingMucHistoryPages.containsKey(room)
                    || pendingMucCatchups.containsKey(room) || dispatchedMucCatchups.containsKey(room)) return;
        }
        // Do not acquire the archive registry lock while holding pendingMucCatchups.
        if (getMessageArchiveService().queryInProgress(room)) return;
        final OnMoreMessagesLoaded callback;
        synchronized (pendingMucCatchups) {
            if (pendingMucCatchups.containsKey(room) || dispatchedMucCatchups.containsKey(room)) return;
            callback = waitingMucHistoryPages.remove(room);
        }
        if (callback != null) {
            final long oldest = eu.siacs.conversations.entities.HistoryPageBoundary.timestamp(room, false);
            loadMoreMessages(room, oldest, false, callback, true);
        }
    }

    ScheduledFuture<?> scheduleMamFinTimeout(final Runnable timeout) {
        final long delay = TimeUnit.SECONDS.toMillis(Config.CONNECT_DISCO_TIMEOUT);
        final var ticket = ContentPersistenceDiagnostics.ticket(Stage.MAM_FIN_TIMEOUT, delay, 0, 0);
        final var future = scheduleServiceTask(ContentPersistenceDiagnostics.timed(ticket, timeout),
                Config.CONNECT_DISCO_TIMEOUT, TimeUnit.SECONDS);
        ContentPersistenceDiagnostics.scheduled(ticket, future);
        return future;
    }

    void dispatchMucJoinCatchup(final Runnable catchup) {
        final var ticket = ContentPersistenceDiagnostics.ticket(Stage.MAM_DISPATCH, 0, 0, 0);
        final var future = scheduleServiceTask(ContentPersistenceDiagnostics.timed(ticket, catchup), 0, TimeUnit.MILLISECONDS);
        ContentPersistenceDiagnostics.scheduled(ticket, future);
    }

    void dispatchMucRecoveryWrite(final Runnable write) {
        if (!destroyed) mDatabaseWriterExecutor.execute(SecureSearchRepairPressure.prioritized(
                ContentPersistenceDiagnostics.worker(Stage.MAM_CHECKPOINT, write)));
    }

    ScheduledFuture<?> scheduleMamRecoveryTask(Runnable task, long delayMillis) {
        return scheduleServiceTask(task, delayMillis, TimeUnit.MILLISECONDS);
    }

    void sendMamArchiveTimeIq(Account account, Iq packet, java.util.function.Consumer<Iq> callback, long seconds) {
        sendIqPacket(account, packet, response -> dispatchMucJoinCatchup(() -> callback.accept(response)), seconds);
    }

    boolean sendMucRecoveryIq(XmppConnection connection, long generation, Iq packet,
            java.util.function.Consumer<Iq> callback,
            java.util.function.Consumer<MamDiagnostics.Transport> trace) {
        return !destroyed && connection.sendMamRecoveryIq(packet, generation, callback, trace);
    }

    public void onMamStreamResumed(Account account, XmppConnection connection, long generation) {
        dispatchMucJoinCatchup(() -> {
            if (account.getXmppConnection() == connection && connection.getConnectionAttemptGeneration() == generation
                    && account.getStatus() == Account.State.ONLINE) {
                resumeMucRecoveryAfterReconnect(account);
            }
        });
    }

    public void onMucJoinStateChanged(final MucOptions options) {
        final Conversation conversation = options.getConversation();
        synchronized (conversation) {
            if (conversation.getMucOptions() != options || options.getJoinAttempt().isPending()) {
                return;
            }
            final Account account = conversation.getAccount();
            synchronized (account.inProgressConferenceJoins) {
                account.inProgressConferenceJoins.remove(conversation);
            }
            synchronized (account.pendingConferenceJoins) {
                account.pendingConferenceJoins.remove(conversation);
            }
        }
        mucBootstrapCoordinator.joinTerminated(options);
        synchronized (conversation) {
            if (!options.online()) {
                synchronized (pendingMucCatchups) {
                    PendingMucCatchup pending = pendingMucCatchups.get(conversation);
                    if (pending != null && pending.options == options) {
                        pendingMucCatchups.remove(conversation);
                        pending.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                    }
                }
            }
            scheduleRoomRecovery(conversation, options);
        }
    }

    private boolean isTechnicalMucFailure(MucOptions options) {
        return options.getError() == MucOptions.Error.REMOTE_SERVER_TIMEOUT
                || options.getError() == MucOptions.Error.SHUTDOWN
                || options.getError() == MucOptions.Error.TECHNICAL_PROBLEMS;
    }

    private boolean eligibleRoomRecovery(Conversation room, MucOptions options) {
        return !destroyed && room.getMucOptions() == options
                && room.getStatus() == Conversation.STATUS_AVAILABLE
                && room.getMode() == Conversation.MODE_MULTI && getConversations().contains(room)
                && room.getAccount().getStatus() == Account.State.ONLINE
                && !room.isMucExplicitlyLeft() && !isMucExplicitlyLeft(room.getAccount(), room.getJid())
                && room.getNextCounterpart() == null
                && options.autoPushConfiguration() && !options.online()
                && !options.getJoinAttempt().isPending() && isTechnicalMucFailure(options);
    }

    // Called with Conversation held. Each cycle owns at most three room-only timers.
    private void scheduleRoomRecovery(Conversation room, MucOptions options) {
        if (!eligibleRoomRecovery(room, options)) {
            cancelRoomRecovery(room);
            return;
        }
        synchronized (mucRoomRecoveries) {
            RoomRecovery cycle = mucRoomRecoveries.get(room);
            if (cycle == null) {
                cycle = new RoomRecovery(options);
                mucRoomRecoveries.put(room, cycle);
            }
            if (cycle.account != room.getAccount() || cycle.options != options) {
                cancelRoomRecovery(room);
                return;
            }
            // A repeated technical event advances the attempt epoch, but must keep the
            // existing deadline and budget. Only this current options/account may refresh it.
            cycle.epoch = options.getJoinAttempt().getEpoch();
            if (cycle.task != null || cycle.rounds == MUC_RECOVERY_DELAYS.length) return;
            final RoomRecovery current = cycle;
            final int delay = MUC_RECOVERY_DELAYS[cycle.rounds++];
            cycle.task = scheduleMucRoomRecovery(() -> {
                synchronized (room) {
                    synchronized (mucRoomRecoveries) {
                        if (mucRoomRecoveries.get(room) != current || current.options != options) return;
                        current.task = null;
                    }
                    if (current.account != room.getAccount() || !eligibleRoomRecovery(room, options)
                            || options.getJoinAttempt().getEpoch() != current.epoch) {
                        cancelRoomRecovery(room);
                        return;
                    }
                    if (options.getError() == MucOptions.Error.TECHNICAL_PROBLEMS) {
                        mucSelfPingAndRejoin(room);
                        if (eligibleRoomRecovery(room, options)) scheduleRoomRecovery(room, options);
                    } else {
                        joinMuc(room, null, false, current);
                    }
                }
            }, delay);
            if (cycle.task == null) cancelRoomRecovery(room);
        }
    }

    ScheduledFuture<?> scheduleMucRoomRecovery(Runnable work, int seconds) {
        return scheduleServiceTask(work, seconds, TimeUnit.SECONDS);
    }

    private void cancelRoomRecovery(Conversation room) {
        synchronized (mucRoomRecoveries) {
            final RoomRecovery cycle = mucRoomRecoveries.remove(room);
            if (cycle != null && cycle.task != null) cycle.task.cancel(false);
        }
    }

    private void cancelPendingMucJoins(final Account account) {
        for (final Conversation conversation : getConversations()) {
            if (conversation.getAccount() != account || conversation.getMode() != Conversation.MODE_MULTI) {
                continue;
            }
            synchronized (conversation) {
                final MucOptions options = conversation.getMucOptions();
                if (account.getStatus() != Account.State.ONLINE
                        && options.getJoinAttempt().isPending()) {
                    options.setOffline();
                    onMucJoinStateChanged(options);
                    // Creation/bootstrap callbacks are cancelled, never replayed as plain joins.
                    if (options.autoPushConfiguration()) {
                        synchronized (interruptedMucJoins) {
                            if (!destroyed) interruptedMucJoins.put(options, account);
                        }
                    }
                }
            }
        }
        // ONLINE may have passed the map before the last marker was published.
        if (account.getStatus() == Account.State.ONLINE) recoverInterruptedMucJoins(account);
        if (account.getStatus() == Account.State.DISABLED
                || account.getStatus() == Account.State.LOGGED_OUT) {
            synchronized (interruptedMucJoins) {
                interruptedMucJoins.values().removeIf(owner -> owner == account);
            }
        }
    }

    private void recoverInterruptedMucJoins(final Account account) {
        final List<MucOptions> interrupted = new ArrayList<>();
        synchronized (interruptedMucJoins) {
            for (final var entry : interruptedMucJoins.entrySet()) {
                if (entry.getValue() == account) interrupted.add(entry.getKey());
            }
        }
        final List<Conversation> active = getConversations();
        for (final MucOptions options : interrupted) {
            final Conversation conversation = options.getConversation();
            synchronized (conversation) {
                if (account.getStatus() != Account.State.ONLINE) return;
                synchronized (interruptedMucJoins) {
                    if (interruptedMucJoins.get(options) != account) continue;
                    interruptedMucJoins.remove(options);
                }
                if (destroyed || conversation.getAccount() != account
                        || !active.contains(conversation)
                        || conversation.getStatus() != Conversation.STATUS_AVAILABLE
                        || conversation.getMode() != Conversation.MODE_MULTI
                        || conversation.getMucOptions() != options
                        || options.online() || options.getJoinAttempt().isPending()) {
                    continue;
                }
                // Reuse normal leave/password/access guards. A new attempt has a new stanza ID.
                joinMuc(conversation);
            }
        }
    }

    public void joinMuc(Conversation conversation) {
        if (destroyed || conversation == null) return;
        if (conversation.getNextCounterpart() == null
                && (conversation.isMucExplicitlyLeft()
                        || isMucExplicitlyLeft(conversation.getAccount(), conversation.getJid()))) {
            Log.d(
                    Config.LOGTAG,
                    conversation.getAccount().getJid().asBareJid()
                            + ": suppressing automatic MUC join after explicit leave "
                            + conversation.getJid().asBareJid());
            return;
        }
        if (conversation.getMucOptions().getError() == MucOptions.Error.PASSWORD_REQUIRED
                        || conversation.getMucOptions().getError() == MucOptions.Error.PASSWORD_INCORRECT
                        || conversation.getMucOptions().getError() == MucOptions.Error.MEMBERS_ONLY
                        || conversation.getMucOptions().getError() == MucOptions.Error.BANNED
                        || conversation.getMucOptions().getError() == MucOptions.Error.KICKED
                        || conversation.getMucOptions().getError() == MucOptions.Error.DESTROYED) {
            return;
        }
        joinMuc(conversation, null, false);
    }

    public void joinMucExplicitly(final Conversation conversation) {
        if (destroyed || conversation == null) {
            return;
        }
        clearMucExplicitLeave(conversation.getAccount(), conversation.getJid());
        boolean changed = conversation.setMucExplicitlyLeft(false);
        if (conversation.getStatus() == Conversation.STATUS_ARCHIVED) {
            conversation.setStatus(Conversation.STATUS_AVAILABLE);
            changed = true;
        }
        if (changed) {
            updateConversation(conversation);
        }
        joinMuc(conversation, null, false);
    }

    public void joinMuc(Conversation conversation, boolean followedInvite) {
        if (destroyed || conversation == null) {
            return;
        }
        // Receiving an invitation is not user intent. A room left explicitly may only be revived
        // by Join / Return to channel, which goes through joinMucExplicitly() or joinAfterCreate.
        if (conversation.getNextCounterpart() == null
                && (conversation.isMucExplicitlyLeft()
                        || isMucExplicitlyLeft(conversation.getAccount(), conversation.getJid()))) {
            Log.d(
                    Config.LOGTAG,
                    conversation.getAccount().getJid().asBareJid()
                            + ": ignoring invite auto-rejoin for explicitly left MUC "
                            + conversation.getJid().asBareJid());
            return;
        }
        boolean changed = false;
        if (conversation.getStatus() == Conversation.STATUS_ARCHIVED) {
            conversation.setStatus(Conversation.STATUS_AVAILABLE);
            changed = true;
        }
        if (changed) {
            updateConversation(conversation);
        }
        joinMuc(conversation, null, followedInvite);
    }

    private void joinMuc(Conversation conversation, final OnConferenceJoined onConferenceJoined) {
        joinMuc(conversation, onConferenceJoined, false);
    }

    private void joinMuc(
            Conversation conversation,
            final OnConferenceJoined onConferenceJoined,
            final boolean followedInvite) {
        joinMuc(conversation, onConferenceJoined, followedInvite, null);
    }

    private void joinMuc(
            Conversation conversation,
            final OnConferenceJoined onConferenceJoined,
            final boolean followedInvite,
            final RoomRecovery recovery) {
        if (destroyed || conversation == null) return;
        if (conversation.getNextCounterpart() == null
                && (conversation.isMucExplicitlyLeft()
                        || isMucExplicitlyLeft(conversation.getAccount(), conversation.getJid()))) {
            Log.d(
                    Config.LOGTAG,
                    conversation.getAccount().getJid().asBareJid()
                            + ": suppressing MUC join after explicit leave "
                            + conversation.getJid().asBareJid());
            return;
        }
        final Account account = conversation.getAccount();
        synchronized (conversation) {
            if (destroyed) return;
            cancelMembershipCheck(conversation);
            if (recovery == null) cancelRoomRecovery(conversation);
            synchronized (interruptedMucJoins) {
                interruptedMucJoins.remove(conversation.getMucOptions());
            }
        }
        synchronized (account.pendingConferenceJoins) {
            account.pendingConferenceJoins.remove(conversation);
        }
        synchronized (account.pendingConferenceLeaves) {
            account.pendingConferenceLeaves.remove(conversation);
        }
        if (account.getStatus() == Account.State.ONLINE) {
            synchronized (conversation) {
                final MucOptions previous = conversation.getMucOptions();
                if (destroyed || previous.getJoinAttempt().isPending()) return;
                synchronized (account.inProgressConferenceJoins) {
                    account.inProgressConferenceJoins.add(conversation);
                }
                conversation.resetMucOptions();
                hydrateConversationSecrets(conversation);
                final MucOptions joiningOptions = conversation.getMucOptions();
                if (recovery != null) recovery.options = joiningOptions;
                joiningOptions.getJoinAttempt().begin();
                final var timeout = scheduleMucJoinTimeout(() -> timeoutMucJoin(conversation, joiningOptions));
                if (timeout == null || destroyed) {
                    if (timeout != null) timeout.cancel(false);
                    cancelMucJoin(conversation);
                    cancelRoomRecovery(conversation);
                    if (!destroyed) {
                        mucBootstrapCoordinator.joinNotAdmitted(conversation);
                        updateConversationUi();
                    }
                    return;
                }
                joiningOptions.getJoinAttempt().setTimeout(timeout);
                if (Config.MUC_LEAVE_BEFORE_JOIN) {
                    sendPresencePacket(account, mPresenceGenerator.leave(previous));
                }
                mucBootstrapCoordinator.joinStarted(conversation, joiningOptions);
                if (onConferenceJoined != null) {
                    conversation.getMucOptions().flagNoAutoPushConfiguration();
                }
                fetchConferenceConfiguration(
                        conversation,
                        new OnConferenceConfigurationFetched() {

                            private void join(Conversation conversation) {
                                synchronized (conversation) {
                                    if (!isCurrentMucJoin(conversation, joiningOptions)
                                            || !joiningOptions.getJoinAttempt().isPending()) {
                                        return;
                                    }
                                    Account account = conversation.getAccount();
                                    final MucOptions mucOptions = joiningOptions;

                                    if (mucOptions.nonanonymous()
                                            && !mucOptions.membersOnly()
                                            && !conversation.getBooleanAttribute(
                                                    "accept_non_anonymous", false)) {
                                        synchronized (account.inProgressConferenceJoins) {
                                            account.inProgressConferenceJoins.remove(conversation);
                                        }
                                        mucOptions.setError(MucOptions.Error.NON_ANONYMOUS);
                                        onMucJoinStateChanged(mucOptions);
                                        updateConversationUi();
                                        if (onConferenceJoined != null) {
                                            onConferenceJoined.onConferenceJoined(conversation);
                                        }
                                        return;
                                    }

                                    final Jid joinJid = mucOptions.getSelf().getFullJid();
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid().toString()
                                                    + ": joining conversation "
                                                    + joinJid.toString());
                                    final var packet =
                                            mPresenceGenerator.selfPresence(
                                                    account,
                                                    Presence.Status.ONLINE,
                                                    mucOptions.nonanonymous()
                                                            || onConferenceJoined != null);
                                    packet.setTo(joinJid);
                                    Element x = packet.addChild("x", "http://jabber.org/protocol/muc");
                                    final String password = mucOptions.getPassword();
                                    if (!mucOptions.getJoinAttempt().markPresenceSent(password != null)) {
                                        return;
                                    }
                                    packet.setId(mucOptions.getJoinAttempt().getPresenceId());
                                    if (password != null) {
                                        x.addChild("password").setContent(password);
                                    }

                                    if (mucOptions.mamSupport() || conversation.hasUnresolvedMucClear()) {
                                        // Suppress presence history while MAM owns retrieval or clear is unresolved.
                                        x.addChild("history").setAttribute("maxchars", "0");
                                        MucJoinDiagnostics.presence(conversation, mucOptions, null);
                                    } else {
                                        // Freeze the floor before fallback history can be delivered.
                                        final MamReference floor = conversation.getLastMessageTransmitted();
                                        mucOptions.getJoinAttempt().rememberHistoryBeforeDisco(floor);
                                        // This branch already excludes MAM and unresolved clear.
                                        if (mucOptions.hasDiscoveredConfiguration()
                                                && !mucOptions.hasFeature(Namespace.STANZA_IDS)
                                                && !mucOptions.occupantId()) {
                                            mucOptions.getJoinAttempt().rememberLegacyReplayWindow(
                                                    floor, conversation.snapshotMessages());
                                        }
                                        x.addChild("history").setAttribute("since",
                                                PresenceGenerator.getTimestamp(floor.getTimestamp()));
                                        MucJoinDiagnostics.presence(conversation, mucOptions, floor);
                                    }
                                    sendPresencePacket(account, packet);
                                    if (onConferenceJoined != null) {
                                        onConferenceJoined.onConferenceJoined(conversation);
                                    }
                                    if (!joinJid.equals(conversation.getJid())) {
                                        conversation.setContactJid(joinJid);
                                        databaseBackend.updateConversation(conversation);
                                    }

                                    if (mucOptions.isPrivateAndNonAnonymous()) {
                                        fetchConferenceMembers(conversation);

                                        if (followedInvite) {
                                            final Bookmark bookmark = conversation.getBookmark();
                                            if (bookmark != null) {
                                                if (!bookmark.autojoin()) {
                                                    bookmark.setAutojoin(true);
                                                    createBookmark(account, bookmark);
                                                }
                                            } else {
                                                saveConversationAsBookmark(conversation, null);
                                            }
                                        }
                                    }
                                    synchronized (account.inProgressConferenceJoins) {
                                        account.inProgressConferenceJoins.remove(conversation);
                                    }
                                    sendUnsentMessages(conversation);
                                }
                            }

                            @Override
                            public void onConferenceConfigurationFetched(Conversation conversation) {
                                if (!joiningOptions.getJoinAttempt().isPending()) {
                                    return;
                                }
                                if (!isCurrentMucJoin(conversation, joiningOptions)) {
                                    if (!interruptMucJoinIfOffline(conversation, joiningOptions)) {
                                        joiningOptions.getJoinAttempt().finish();
                                        onMucJoinStateChanged(joiningOptions);
                                    }
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": conversation ("
                                                    + conversation.getJid()
                                                    + ") got archived before IQ result");
                                    return;
                                }
                                join(conversation);
                            }

                            @Override
                            public void onFetchFailed(
                                    final Conversation conversation, final String errorCondition) {
                                if (!joiningOptions.getJoinAttempt().isPending()) {
                                    return;
                                }
                                if (!isCurrentMucJoin(conversation, joiningOptions)) {
                                    if (!interruptMucJoinIfOffline(conversation, joiningOptions)) {
                                        joiningOptions.getJoinAttempt().finish();
                                        onMucJoinStateChanged(joiningOptions);
                                    }
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": conversation ("
                                                    + conversation.getJid()
                                                    + ") got archived before IQ result");
                                    return;
                                }
                                if ("remote-server-not-found".equals(errorCondition)
                                        || "remote-server-timeout".equals(errorCondition)) {
                                    synchronized (account.inProgressConferenceJoins) {
                                        account.inProgressConferenceJoins.remove(conversation);
                                    }
                                    conversation
                                            .getMucOptions()
                                            .setError("remote-server-not-found".equals(errorCondition)
                                                    ? MucOptions.Error.SERVER_NOT_FOUND
                                                    : MucOptions.Error.REMOTE_SERVER_TIMEOUT);
                                    onMucJoinStateChanged(joiningOptions);
                                    updateConversationUi();
                                } else {
                                    MucJoinDiagnostics.joinWithoutDisco(joiningOptions, errorCondition);
                                    join(conversation);
                                    fetchConferenceConfiguration(conversation, null, joiningOptions);
                                }
                            }
                        }, joiningOptions);
                updateConversationUi();
            }
        } else {
            synchronized (conversation) {
                if (destroyed) return;
                synchronized (account.inProgressConferenceJoins) {
                    account.inProgressConferenceJoins.remove(conversation);
                }
                synchronized (account.pendingConferenceJoins) {
                    account.pendingConferenceJoins.add(conversation);
                }
                conversation.resetMucOptions();
                updateConversationUi();
            }
        }
    }

    // Caller owns the room monitor. This only releases transient join ownership.
    private void cancelMucJoin(Conversation room) {
        final MucOptions options = room.getMucOptions();
        if (options.getJoinAttempt().isPending()) options.setOffline();
        final Account account = room.getAccount();
        synchronized (account.inProgressConferenceJoins) {
            account.inProgressConferenceJoins.remove(room);
        }
        synchronized (account.pendingConferenceJoins) {
            account.pendingConferenceJoins.remove(room);
        }
    }

    private void fetchConferenceMembers(final Conversation conversation) {
        final Account account = conversation.getAccount();
        final AxolotlService axolotlService = account.getAxolotlService();
        final String[] affiliations = {"member", "admin", "owner"};
        final Consumer<Iq> callback =
                new Consumer<Iq>() {

                    private int i = 0;
                    private boolean success = true;

                    @Override
                    public void accept(Iq response) {
                        final boolean omemoEnabled =
                                conversation.getNextEncryption() == Message.ENCRYPTION_AXOLOTL;
                        final Element query = response.findChild("query", Namespace.MUC_ADMIN);
                        if (response.getType() == Iq.Type.RESULT && query != null) {
                            for (Element child : query.getChildren()) {
                                if ("item".equals(child.getName())) {
                                    MucOptions.User user =
                                            AbstractParser.parseItem(conversation, child);
                                    if (!user.realJidMatchesAccount()) {
                                        boolean isNew =
                                                conversation.getMucOptions().updateUser(user);
                                        Contact contact = user.getContact();
                                        if (omemoEnabled
                                                && isNew
                                                && user.getRealJid() != null
                                                && (contact == null
                                                        || !contact.mutualPresenceSubscription())
                                                && axolotlService.hasEmptyDeviceList(
                                                        user.getRealJid())) {
                                            axolotlService.fetchDeviceIds(user.getRealJid());
                                        }
                                    }
                                }
                            }
                        } else {
                            success = false;
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": could not request affiliation "
                                            + affiliations[i]
                                            + " in "
                                            + conversation.getJid().asBareJid());
                        }
                        ++i;
                        if (i >= affiliations.length) {
                            final var mucOptions = conversation.getMucOptions();
                            final var members = mucOptions.getMembers(true);
                            if (success) {
                                List<Jid> cryptoTargets = conversation.getAcceptedCryptoTargets();
                                boolean changed = false;
                                for (ListIterator<Jid> iterator = cryptoTargets.listIterator();
                                        iterator.hasNext(); ) {
                                    Jid jid = iterator.next();
                                    if (!members.contains(jid)
                                            && !members.contains(jid.getDomain())) {
                                        iterator.remove();
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": removed "
                                                        + jid
                                                        + " from crypto targets of "
                                                        + conversation.getName());
                                        changed = true;
                                    }
                                }
                                if (changed) {
                                    conversation.setAcceptedCryptoTargets(cryptoTargets);
                                    updateConversation(conversation);
                                }
                            }
                            getAvatarService().clear(mucOptions);
                            updateMucRosterUi();
                            updateConversationUi();
                        }
                    }
                };
        for (String affiliation : affiliations) {
            sendIqPacket(
                    account, mIqGenerator.queryAffiliation(conversation, affiliation), callback);
        }
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid() + ": fetching members for " + conversation.getName());
    }

    private final MucPasswordController mucPasswordController = new MucPasswordController(this);

    public MucPasswordController getMucPasswordController() { return mucPasswordController; }

    private boolean hydrateOwnerPasswordState(final Conversation conversation) {
        if (conversation.getMode() != Conversation.MODE_MULTI) return false;
        try {
            return new eu.siacs.conversations.storage.secure.MucPasswordVault(this, conversation).hydrate();
        } catch (Exception unavailable) {
            // Never fall back to unprotected persistence if the protected state cannot be read.
            conversation.getMucOptions().setPassword(null);
            return true;
        }
    }

    public boolean rememberMucPassword(final Conversation conversation, final String password) {
        if (conversation == null || conversation.getMode() != Conversation.MODE_MULTI) {
            return false;
        }
        final String accountUuid = conversation.getAccount().getUuid();
        if (!ScopedAccountSecretVaultV1.storeString(
                getApplicationContext(),
                accountUuid,
                "MUC_PASSWORD",
                conversation.getUuid(),
                password)) {
            return false;
        }
        try {
            if (!new eu.siacs.conversations.storage.secure.MucPasswordVault(this, conversation)
                    .acceptProvidedPassword()) return false;
        } catch (Exception unavailable) { return false; }
        conversation.getMucOptions().setPassword(password);
        if (conversation.clearLegacyMucPassword()) {
            updateConversation(conversation);
        }
        return true;
    }

    public boolean hydrateConversationSecrets(final Conversation conversation) {
        final long __uiPerf = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.DRAFT_LOAD);
        try {
        if (conversation == null || conversation.getAccount() == null) {
            return false;
        }
        final String accountUuid = conversation.getAccount().getUuid();

        if (conversation.getMode() == Conversation.MODE_MULTI) {
            String password =
                    ScopedAccountSecretVaultV1.readString(
                            getApplicationContext(),
                            accountUuid,
                            "MUC_PASSWORD",
                            conversation.getUuid());
            final Bookmark bookmark = conversation.getBookmark();
            if (password == null && bookmark != null) {
                password =
                        ScopedAccountSecretVaultV1.readString(
                                getApplicationContext(),
                                accountUuid,
                                "BOOKMARK_PASSWORD",
                                bookmark.getJid().asBareJid().toString());
            }
            if (password == null && bookmark != null && bookmark.getPassword() != null) {
                password = bookmark.getPassword();
                ScopedAccountSecretVaultV1.storeString(
                        getApplicationContext(),
                        accountUuid,
                        "BOOKMARK_PASSWORD",
                        bookmark.getJid().asBareJid().toString(),
                        password);
                ScopedAccountSecretVaultV1.storeString(
                        getApplicationContext(),
                        accountUuid,
                        "MUC_PASSWORD",
                        conversation.getUuid(),
                        password);
            }
            if (password != null) {
                conversation.getMucOptions().setPassword(password);
            } else if (conversation.hasLegacyMucPassword()) {
                Log.w(Config.LOGTAG, "Unexpected stored MUC password ignored");
            }
        }

        if (conversation.getMode() == Conversation.MODE_MULTI) hydrateOwnerPasswordState(conversation);

        synchronized (conversation.getDraftLock()) {
            try {
                final String draft = readVaultDraft(conversation);
                conversation.hydrateProtectedDraft(draft, conversation.getLongAttribute("next_message_timestamp", 0L));
                return true;
            } catch (IllegalStateException unavailable) {
                conversation.hideUnavailableDraft();
                return false;
            }
        }

        } finally { UiPerformanceDiagnostics.end(__uiPerf); }
    }

    public boolean persistSecureDraft(final Conversation conversation, final String value) {
        final long __uiPerf = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.DRAFT_SAVE);
        try {
        if (conversation == null || conversation.getAccount() == null) {
            return false;
        }
        final String normalized = value == null || value.trim().isEmpty() ? null : value;
        synchronized (conversation.getDraftLock()) {
            // The archive path explicitly requests deletion with null. Lifecycle autosave
            // supplies composer text and cannot infer deletion from an unreadable draft.
            if (value != null && normalized == null && conversation.isDraftReadUnavailable()) {
                return false;
            }
            if (!writeVaultDraft(conversation, normalized)) return false;
            conversation.setNextMessage(normalized);
        }
        updateConversation(conversation);
        return true;

        } finally { UiPerformanceDiagnostics.end(__uiPerf); }
    }

    boolean writeVaultDraft(Conversation conversation, String value) {
        return ScopedAccountSecretVaultV1.storeString(getApplicationContext(),
                conversation.getAccount().getUuid(), "DRAFT_TEXT", conversation.getUuid(), value);
    }

    String readVaultDraft(Conversation conversation) {
        return ScopedAccountSecretVaultV1.readDraft(getApplicationContext(),
                conversation.getAccount().getUuid(), conversation.getUuid());
    }

    public void providePasswordForMuc(final Conversation conversation, final String password) {
        if (conversation.getMode() == Conversation.MODE_MULTI
                && rememberMucPassword(conversation, password)) {
            if (conversation.getBookmark() != null) {
                final Bookmark bookmark = conversation.getBookmark();
                bookmark.setAutojoin(true);
                ScopedAccountSecretVaultV1.storeString(
                        getApplicationContext(),
                        conversation.getAccount().getUuid(),
                        "BOOKMARK_PASSWORD",
                        bookmark.getJid().asBareJid().toString(),
                        password);
                createBookmark(conversation.getAccount(), bookmark);
            }
            updateConversation(conversation);
            joinMucExplicitly(conversation);
        }
    }

    private boolean retireAndDeleteSecureConversationMessages(final Conversation conversation) {
        final var repository = getSecureMessageTextRepository();
        try (var cleanup = repository == null ? null : repository.lockMutationsForCleanup()) {
            if (!retireSecureMessageContentForConversation(conversation)) return false;
            databaseBackend.deleteMessagesInConversation(conversation);
            return true;
        }
    }

    /**
     * Runs only on the database writer for gated bulk deletion. A failed retirement deliberately
     * leaves the Message DB rows intact so recovery retains their exact account/message relation.
     * Media retirement is required independently of the separate protected-text rollout.
     */
    private boolean retireSecureMessageContentForConversation(final Conversation conversation) {
        if (!SecureMessageMediaLifecyclePolicy.requiresRetirement(
                Config.SECURE_CONTENT_MEDIA_ROLLOUT, Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT)) {
            return true;
        }
        try {
            final String accountUuid = conversation.getAccount().getUuid();
            if (Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT) {
                final SecureMessagePayloadCoordinator coordinator =
                        getSecureMessagePayloadCoordinator();
                if (coordinator == null) {
                    Log.e(
                            Config.LOGTAG,
                            "secure message payload coordinator is unavailable during conversation"
                                    + " delete");
                    return false;
                }
                final List<String> messageUuids =
                        databaseBackend.getMessageUuidsForConversation(
                                accountUuid, conversation.getUuid());
                coordinator.retireAllForConversation(accountUuid, conversation.getUuid());
                final SecureMessageTextRepository repository = getSecureMessageTextRepository();
                if (repository != null) {
                    repository.invalidateConversation(accountUuid, messageUuids);
                }
                return true;
            }
            if (!(getApplication() instanceof Conversations)) {
                Log.e(
                        Config.LOGTAG,
                        "secure media store is unavailable during conversation delete");
                return false;
            }
            final Conversations application = (Conversations) getApplication();
            final SecureMessageRetirementBoundary boundary =
                    new SecureMessageRetirementBoundary(
                            null, application.getSecureContentStoreProvider().get());
            boundary.retireConversation(
                    accountUuid,
                    conversation.getUuid(),
                    databaseBackend.getMessageUuidsForConversation(
                            accountUuid, conversation.getUuid()));
            return true;
        } catch (final Exception exception) {
            Log.e(
                    Config.LOGTAG,
                    "unable to retire secure message content before conversation delete",
                    exception);
            return false;
        }
    }

    public boolean canModerateMessage(final Conversation conversation, final Message message) {
        return MucModerationPolicy.canModerate(conversation, message);
    }

    /** The IQ result only acknowledges the request; only the room event changes the timeline. */
    public void moderateMessage(
            final Conversation conversation,
            final Message message,
            final java.util.function.Consumer<Boolean> callback) {
        if (!canModerateMessage(conversation, message)) {
            callback.accept(false);
            return;
        }
        final Iq request =
                mIqGenerator.moderateMessage(conversation, message.getRoomStanzaId(), null);
        sendIqPacket(
                conversation.getAccount(),
                request,
                response -> {
                    final boolean accepted = MucModerationProtocol.requestAccepted(response);
                    if (!accepted) {
                        Log.w(Config.LOGTAG, "MUC moderation request rejected");
                    }
                    callback.accept(accepted);
                });
    }

    /** Called only after the parser has verified the bare-room service sender. */
    public void applyMessageModeration(
            final Conversation conversation,
            final String roomStanzaId,
            final String by,
            final String reason,
            final long stamp) {
        if (conversation == null
                || conversation.getMode() != Conversation.MODE_MULTI
                || roomStanzaId == null
                || roomStanzaId.isEmpty()) return;
        final Message resident = conversation.findMessageForModerationId(roomStanzaId);
        Message target = resident;
        if (target == null) {
            target = databaseBackend.getMessageWithRoomStanzaId(conversation, roomStanzaId);
        }
        if (target == null) {
            final Message legacy =
                    databaseBackend.getMessageWithServerMsgId(conversation, roomStanzaId);
            if (legacy != null && legacy.getRoomStanzaId() == null) {
                target = legacy;
            }
        }
        if (!databaseBackend.recordMessageModeration(
                conversation, roomStanzaId, by, reason, stamp)) {
            Log.w(Config.LOGTAG, "unable to persist MUC moderation marker");
            return;
        }
        if (target != null) {
            if (target.getRoomStanzaId() == null) {
                target.setRoomStanzaId(roomStanzaId);
            }
            retireModeratedMessage(conversation, target, resident != null, by, reason, stamp);
        }
    }

    /** An archived tombstone can replace an existing row by archive identity. */
    public void applyArchivedMessageModeration(
            final Conversation conversation,
            final Message target,
            final String roomStanzaId,
            final String by,
            final String reason,
            final long stamp) {
        if (conversation == null
                || target == null
                || conversation.getMode() != Conversation.MODE_MULTI) return;
        if (roomStanzaId != null
                && !roomStanzaId.isEmpty()
                && !databaseBackend.recordMessageModeration(
                        conversation, roomStanzaId, by, reason, stamp)) {
            Log.w(Config.LOGTAG, "unable to persist archived moderation marker");
            return;
        }
        retireModeratedMessage(
                conversation,
                target,
                conversation.findMessageWithRoomStanzaId(target.getRoomStanzaId()) == target,
                by,
                reason,
                stamp);
    }

    private void retireModeratedMessage(
            final Conversation conversation,
            final Message target,
            final boolean resident,
            final String by,
            final String reason,
            final long stamp) {
        final boolean changed = !target.isModerated();
        final String accountUuid = conversation.getAccount().getUuid();
        final boolean retired =
                MucModerationRetirement.retireNow(
                        accountUuid,
                        target.getUuid(),
                        this::retireModeratedContent,
                        this::invalidateModeratedMessageCache);
        if (!retired) {
            Log.w(Config.LOGTAG, "MUC moderation content retirement deferred");
        }
        target.markModerated(by, reason, stamp);
        target.setModerationRetired(retired);
        databaseBackend.updateMessage(target, true);
        if (retired) databaseBackend.markMessageModerationRetired(accountUuid, target.getUuid());
        conversation.refreshModeratedReplyReferences(target);
        final boolean removedFromTimeline = conversation.removeModeratedMessageFromTimeline(target);
        mBitmapCache.evictAll();
        if ((resident && changed) || removedFromTimeline) {
            // The moderation tombstone stays durable, but Conversations-style presentation has no
            // standalone "deleted by moderator" bubble.
            if (changed && !removedFromTimeline) {
                conversation.markTimelineChanged();
            }
            updateConversationUi();
        }
        getNotificationService().updateNotification();
    }

    private void retireModeratedContent(final String accountUuid, final String messageUuid) {
        if (Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT) {
            final SecureMessagePayloadCoordinator coordinator =
                    getSecureMessagePayloadCoordinator();
            if (coordinator == null)
                throw new IllegalStateException("payload coordinator unavailable");
            coordinator.retire(accountUuid, messageUuid);
        } else if (Config.SECURE_CONTENT_MEDIA_ROLLOUT) {
            if (!(getApplication() instanceof Conversations)) {
                throw new IllegalStateException("secure media store unavailable");
            }
            final Conversations application = (Conversations) getApplication();
            new SecureMessageRetirementBoundary(
                            null, application.getSecureContentStoreProvider().get())
                    .retireMessage(accountUuid, messageUuid);
        }
    }

    private void recoverModeratedMessageRetirements() {
        if (databaseBackend == null) return;
        final List<String[]> pending = databaseBackend.getPendingModeratedMessageIds();
        final int recovered =
                MucModerationRetirement.recoverPending(
                        pending,
                        this::retireModeratedContent,
                        this::invalidateModeratedMessageCache,
                        databaseBackend::markMessageModerationRetired);
        if (recovered < pending.size()) {
            Log.w(Config.LOGTAG, "MUC moderation retirement recovery deferred");
        }
    }

    /**
     * Retry durable XEP-0424 retirement jobs after startup or
     * protected-content coordinator initialization.
     * A failure leaves SQLCipher state at RETIRE_PENDING.
     */
    /**
     * Apply only an already verified XEP-0424 event.
     * The SQLCipher transaction must succeed before resident
     * plaintext is retired or the message is removed from the UI.
     */
    public void applyVerifiedMucRetraction(
            final Conversation room, final String requestId) {
        if (room == null
                || room.getMode() != Conversation.MODE_MULTI
                || room.getAccount() == null
                || requestId == null
                || requestId.isBlank()) {
            return;
        }

        mDatabaseWriterExecutor.execute(() -> {
            final boolean[] applied = {false};

            try {
                runWithSecureContentMutationsQuiesced(() -> {
                    if (!databaseBackend
                            .beginVerifiedMucRetractionRetirement(
                                    room, requestId)) {
                        return;
                    }

                    applied[0] = true;

                    final String accountUuid =
                            room.getAccount().getUuid();
                    final String roomUuid = room.getUuid();

                    for (final DatabaseBackend.PendingRetractionRetirement job :
                            databaseBackend.getPendingMucRetractionRetirements()) {
                        if (!accountUuid.equals(job.accountUuid)
                                || !roomUuid.equals(job.conversationUuid)
                                || !requestId.equals(job.requestId)) {
                            continue;
                        }

                        final Message resident =
                                room.findResidentMessageWithUuid(
                                        job.messageUuid);

                        if (resident != null) {
                            resident.markRetracted();
                            room.refreshModeratedReplyReferences(resident);
                            room.removeRetractedMessageFromTimeline(resident);
                        } else {
                            room.forgetDetachedMucUnread(job.messageUuid);
                        }
                    }
                });
            } catch (final Exception | AssertionError e) {
                Log.w(
                        Config.LOGTAG,
                        "XEP-0424 verified retirement deferred",
                        e);
            }

            if (applied[0]) {
                // Publish a verified content retirement even if the
                // resident message was already absent from the model.
                room.markTimelineChanged();
                mBitmapCache.evictAll();
                updateConversationUi();
                getNotificationService().updateNotification();
                recoverMucRetractionRetirements();
            }
        });
    }

    /**
     * Replay verified author retractions that were interrupted
     * before their SQLCipher RETIRE_PENDING transition.
     */
    private void recoverVerifiedMucRetractions() {
        if (databaseBackend == null) return;

        final List<DatabaseBackend.PendingRetractionRetirement> jobs =
                databaseBackend.getVerifiedMucRetractionsToResume();

        int scheduled = 0;

        for (final DatabaseBackend.PendingRetractionRetirement job : jobs) {
            if (job == null) continue;

            Conversation room = null;

            for (final Conversation candidate : conversations) {
                if (job.conversationUuid.equals(candidate.getUuid())
                        && candidate.getAccount() != null
                        && job.accountUuid.equals(
                                candidate.getAccount().getUuid())) {
                    room = candidate;
                    break;
                }
            }

            if (room == null) {
                final Conversation stored =
                        databaseBackend.findConversation(job.conversationUuid);

                if (stored != null
                        && job.accountUuid.equals(stored.getAccountUuid())) {
                    for (final Account account : accounts) {
                        if (job.accountUuid.equals(account.getUuid())) {
                            stored.setAccount(account);
                            room = stored;
                            break;
                        }
                    }
                }
            }

            if (room != null
                    && room.getMode() == Conversation.MODE_MULTI
                    && job.requestId != null
                    && !job.requestId.isBlank()) {
                applyVerifiedMucRetraction(room, job.requestId);
                scheduled++;
            }
        }

        if (scheduled < jobs.size()) {
            Log.w(
                    Config.LOGTAG,
                    "XEP-0424 VERIFIED recovery partially deferred");
        }

        // All scheduled jobs are queued on the same serial writer.
        // Rescan after they have had a chance to transition.
        if (jobs.size() == 128
                && scheduled == jobs.size()
                && !destroyed) {
            mDatabaseWriterExecutor.execute(
                    this::recoverVerifiedMucRetractions);
        }
    }

    private void recoverMucRetractionRetirements() {
        if (databaseBackend == null) return;

        final List<DatabaseBackend.PendingRetractionRetirement> pending =
                databaseBackend.getPendingMucRetractionRetirements();

        if (pending.isEmpty()) return;

        final int[] completed = {0};
        try {
            runWithSecureContentMutationsQuiesced(
                    () -> completed[0] =
                            MucRetractionRetirement.recoverPending(
                                    pending,
                                    this::retireModeratedContent,
                                    this::invalidateModeratedMessageCache,
                                    databaseBackend::completeMucRetractionRetirement));
        } catch (final Exception | AssertionError e) {
            Log.w(
                    Config.LOGTAG,
                    "XEP-0424 SCS retirement recovery deferred",
                    e);
            return;
        }

        if (completed[0] < pending.size()) {
            Log.w(
                    Config.LOGTAG,
                    "XEP-0424 content retirement recovery deferred");
            return;
        }

        // The DB returns at most 128 jobs. Drain further batches
        // without blocking this worker indefinitely.
        if (pending.size() == 128 && !destroyed) {
            mDatabaseWriterExecutor.execute(
                    this::recoverMucRetractionRetirements);
        }
    }

    private void invalidateModeratedMessageCache(
            final String accountUuid, final String messageUuid) {
        final SecureMessageTextRepository repository = getSecureMessageTextRepository();
        if (repository != null) {
            repository.invalidate(accountUuid, messageUuid);
        }
    }

    public void deleteMessageLocally(final Conversation conversation, final Message message) {
        deleteMessagesLocally(conversation, Collections.singletonList(message));
    }

    public void deleteMessagesLocally(
            final Conversation conversation, final Collection<Message> messages) {
        final List<Message> targets = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        for (final Message message : messages) {
            if (message == null
                    || message.getConversation() != conversation
                    || !seen.add(message.getUuid())) {
                continue;
            }
            targets.add(message);
            if (Config.SCS_OWN_MUC_EDIT_WRITER) queuedOwnEdits.remove(message.getUuid());
            releasedDeferredMediaCaptions.remove(message.getUuid());
        }
        if (targets.isEmpty()) {
            return;
        }

        if (!SecureMessageMediaLifecyclePolicy.requiresRetirement(
                Config.SECURE_CONTENT_MEDIA_ROLLOUT, Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT)) {
            for (final Message target : targets) {
                databaseBackend.deleteMessageInConversation(conversation, target);
            }
            return;
        }

        final String accountUuid = conversation.getAccount().getUuid();
        mDatabaseWriterExecutor.execute(
                () -> {
                    try {
                        if (Config.SECURE_MESSAGE_PAYLOAD_ROLLOUT) {
                            final SecureMessagePayloadCoordinator coordinator =
                                    getSecureMessagePayloadCoordinator();
                            if (coordinator == null) {
                                Log.e(
                                        Config.LOGTAG,
                                        "secure message payload coordinator is unavailable during"
                                                + " local delete");
                                return;
                            }
                            final SecureMessageTextRepository repository =
                                    getSecureMessageTextRepository();
                            for (final Message target : targets) {
                                coordinator.retire(accountUuid, target.getUuid());
                                if (repository != null) {
                                    repository.invalidate(accountUuid, target.getUuid());
                                }
                            }
                        } else {
                            if (!(getApplication() instanceof Conversations)) {
                                Log.e(
                                        Config.LOGTAG,
                                        "secure media store is unavailable during local delete");
                                return;
                            }
                            final Conversations application = (Conversations) getApplication();
                            final SecureMessageRetirementBoundary boundary =
                                    new SecureMessageRetirementBoundary(
                                            null,
                                            application.getSecureContentStoreProvider().get());
                            for (final Message target : targets) {
                                boundary.retireMessage(accountUuid, target.getUuid());
                            }
                        }

                        for (final Message target : targets) {
                            databaseBackend.deleteMessageInConversation(conversation, target);
                        }
                    } catch (final Exception exception) {
                        Log.e(
                                Config.LOGTAG,
                                "unable to retire secure message content before local delete",
                                exception);
                    }
                });
    }

    public void deleteAvatar(final Account account) {
        final AtomicBoolean executed = new AtomicBoolean(false);
        final Runnable onDeleted =
                () -> {
                    if (executed.compareAndSet(false, true)) {
                        account.setAvatar(null);
                        databaseBackend.updateAccount(account);
                        getAvatarService().clear(account);
                        updateAccountUi();
                    }
                };
        deleteVcardAvatar(account, onDeleted);
        deletePepNode(account, Namespace.AVATAR_DATA);
        deletePepNode(account, Namespace.AVATAR_METADATA, onDeleted);
    }

    public void deletePepNode(final Account account, final String node) {
        deletePepNode(account, node, null);
    }

    private void deletePepNode(final Account account, final String node, final Runnable runnable) {
        final Iq request = mIqGenerator.deleteNode(node);
        sendIqPacket(
                account,
                request,
                (packet) -> {
                    if (packet.getType() == Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": successfully deleted pep node "
                                        + node);
                        if (runnable != null) {
                            runnable.run();
                        }
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid() + ": failed to delete " + packet);
                    }
                });
    }

    private void deleteVcardAvatar(final Account account, @NonNull final Runnable runnable) {
        final Iq retrieveVcard = mIqGenerator.retrieveVcardAvatar(account.getJid().asBareJid());
        sendIqPacket(
                account,
                retrieveVcard,
                (response) -> {
                    if (response.getType() != Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid() + ": no vCard set. nothing to do");
                        return;
                    }
                    final Element vcard = response.findChild("vCard", "vcard-temp");
                    if (vcard == null) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid() + ": no vCard set. nothing to do");
                        return;
                    }
                    Element photo = vcard.findChild("PHOTO");
                    if (photo == null) {
                        photo = vcard.addChild("PHOTO");
                    }
                    photo.clearChildren();
                    final Iq publication = new Iq(Iq.Type.SET);
                    publication.setTo(account.getJid().asBareJid());
                    publication.addChild(vcard);
                    sendIqPacket(
                            account,
                            publication,
                            (publicationResponse) -> {
                                if (publicationResponse.getType() == Iq.Type.RESULT) {
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": successfully deleted vcard avatar");
                                    runnable.run();
                                } else {
                                    Log.d(
                                            Config.LOGTAG,
                                            "failed to publish vcard "
                                                    + publicationResponse.getErrorCondition());
                                }
                            });
                });
    }

    private boolean hasEnabledAccounts() {
        if (this.accounts == null) {
            return false;
        }
        for (final Account account : this.accounts) {
            if (account.isConnectionEnabled()) {
                return true;
            }
        }
        return false;
    }

    public void loadAttachmentMessage(
            final String conversationUuid,
            final String messageUuid,
            final Consumer<Message> callback) {
        mDatabaseReaderExecutor.execute(
                () -> {
                    final Conversation conversation =
                            findConversationByUuidReliable(conversationUuid);
                    if (conversation == null) {
                        callback.accept(null);
                        return;
                    }
                    Message message = conversation.findMessageWithFileAndUuid(messageUuid);
                    if (message == null) {
                        message = conversation.findMessageWithUuid(messageUuid);
                    }
                    if (message == null) {
                        final ArrayList<Message> loaded =
                                databaseBackend.getMessagesByLocalUuids(
                                        conversation, Collections.singleton(messageUuid));
                        message = loaded.isEmpty() ? null : loaded.get(0);
                    }
                    callback.accept(message);
                });
    }

    /** Background-only contextual gallery probe. Null means availability could not be confirmed. */
    @Nullable
    public Boolean getChatAttachmentAvailability(
            final String accountUuid, final Jid jid, final BooleanSupplier isCurrent) {
        try {
            if (!SecureContentCryptoSessionRuntimeV1.isBackgroundCryptoAvailable(this)
                    || !isCurrent.getAsBoolean()) {
                return null;
            }
            return attachmentBrowserRepository().getAttachmentAvailability(accountUuid, jid, isCurrent);
        } catch (final Exception unavailable) {
            return null;
        }
    }

    private AttachmentBrowserRepository attachmentBrowserRepository() {
        final Conversations application = (Conversations) getApplication();
        return new AttachmentBrowserRepository(
                getApplicationContext(), databaseBackend, fileBackend,
                application.getSecureContentStoreProvider()::get);
    }

    public void getAttachmentPage(
            final String accountUuid,
            final Jid jid,
            final AttachmentEntry.Category category,
            final AttachmentPage.Cursor cursor,
            final int limit,
            final OnAttachmentPageLoaded callback) {
        new Thread(
                        () -> {
                            callback.onAttachmentPageLoaded(
                                    attachmentBrowserRepository().loadPage(
                                            accountUuid, jid.asBareJid(), category, cursor, limit));
                        },
                        "attachment-browser")
                .start();
    }

    public void getAttachments(
            final Conversation conversation, int limit, final OnMediaLoaded onMediaLoaded) {
        getAttachments(
                conversation.getAccount(), conversation.getJid().asBareJid(), limit, onMediaLoaded);
    }

    public void getAttachments(
            final Account account,
            final Jid jid,
            final int limit,
            final OnMediaLoaded onMediaLoaded) {
        getAttachments(account.getUuid(), jid.asBareJid(), limit, onMediaLoaded);
    }

    public void getAttachments(
            final String account,
            final Jid jid,
            final int limit,
            final OnMediaLoaded onMediaLoaded) {
        final int pageLimit = limit > 0 ? limit : 60;
        getAttachmentPage(
                account,
                jid.asBareJid(),
                AttachmentEntry.Category.MEDIA,
                null,
                pageLimit,
                page -> onMediaLoaded.onMediaLoaded(toMediaAttachments(page.entries)));
    }

    private List<Attachment> toMediaAttachments(final List<AttachmentEntry> entries) {
        final ArrayList<Attachment> result = new ArrayList<>(entries.size());
        for (final AttachmentEntry entry : entries) {
            final UUID uuid;
            try {
                uuid = UUID.fromString(entry.messageUuid);
            } catch (final IllegalArgumentException ignored) {
                continue;
            }
            if (entry.isSecure()) {
                result.add(Attachment.secure(uuid, entry.mimeType));
                continue;
            }
            if (entry.legacyPath == null) {
                continue;
            }
            final File file = fileBackend.getFileForPath(entry.legacyPath);
            if (file.isFile()) {
                result.add(Attachment.of(uuid, file, entry.mimeType));
            }
        }
        return result;
    }

    public void persistSelfNick(final MucOptions.User self, final boolean modified) {
        final Conversation conversation = self.getConversation();
        final Account account = conversation.getAccount();
        final Jid full = self.getFullJid();
        if (!full.equals(conversation.getJid())) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": persisting full jid " + full);
            conversation.setContactJid(full);
            databaseBackend.updateConversation(conversation);
        }

        final Bookmark bookmark = conversation.getBookmark();
        if (bookmark == null || !modified) {
            return;
        }
        final var nick = full.getResource();
        final String defaultNick = MucOptions.defaultNick(account);
        if (nick.equals(defaultNick) || nick.equals(bookmark.getNick())) {
            return;
        }
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": persist nick '"
                        + full.getResource()
                        + "' into bookmark for "
                        + conversation.getJid().asBareJid());
        bookmark.setNick(nick);
        createBookmark(bookmark.getAccount(), bookmark);
    }

    public boolean renameInMuc(
            final Conversation conversation,
            final String nick,
            final UiCallback<Conversation> callback) {
        final Account account = conversation.getAccount();
        final Bookmark bookmark = conversation.getBookmark();
        final MucOptions options = conversation.getMucOptions();
        final Jid joinJid = options.createJoinJid(nick);
        if (joinJid == null) {
            return false;
        }
        if (options.online()) {
            options.setOnRenameListener(
                    new OnRenameListener() {

                        @Override
                        public void onSuccess() {
                            callback.success(conversation);
                        }

                        @Override
                        public void onFailure() {
                            callback.error(R.string.nick_in_use, conversation);
                        }
                    });

            final var packet =
                    mPresenceGenerator.selfPresence(
                            account, Presence.Status.ONLINE, options.nonanonymous());
            packet.setTo(joinJid);
            sendPresencePacket(account, packet);
            if (nick.equals(MucOptions.defaultNick(account))
                    && bookmark != null
                    && bookmark.getNick() != null) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": removing nick from bookmark for "
                                + bookmark.getJid());
                bookmark.setNick(null);
                createBookmark(account, bookmark);
            }
        } else {
            conversation.setContactJid(joinJid);
            databaseBackend.updateConversation(conversation);
            if (account.getStatus() == Account.State.ONLINE) {
                if (bookmark != null) {
                    bookmark.setNick(nick);
                    createBookmark(account, bookmark);
                }
                joinMuc(conversation);
            }
        }
        return true;
    }

    public void checkMucRequiresRename() {
        synchronized (this.conversations) {
            for (final Conversation conversation : this.conversations) {
                if (conversation.getMode() == Conversational.MODE_MULTI) {
                    checkMucRequiresRename(conversation);
                }
            }
        }
    }

    private void checkMucRequiresRename(final Conversation conversation) {
        final var options = conversation.getMucOptions();
        if (!options.online()) {
            return;
        }
        final var account = conversation.getAccount();
        final String current = options.getActualNick();
        final String proposed = options.getProposedNickPure();
        if (current == null || current.equals(proposed)) {
            return;
        }
        final Jid joinJid = options.createJoinJid(proposed);
        Log.d(
                Config.LOGTAG,
                String.format(
                        "%s: muc rename required %s (was: %s)",
                        account.getJid().asBareJid(), joinJid, current));
        final var packet =
                mPresenceGenerator.selfPresence(
                        account, Presence.Status.ONLINE, options.nonanonymous());
        packet.setTo(joinJid);
        sendPresencePacket(account, packet);
    }

    public void leaveMuc(Conversation conversation) {
        leaveMuc(conversation, false);
    }

    private void leaveMuc(Conversation conversation, boolean now) {
        if (Config.SCS_OWN_MUC_EDIT_WRITER) {
            queuedOwnEdits.entrySet().removeIf(entry -> entry.getValue().room == conversation);
        }
        synchronized (conversation) {
            synchronized (pendingMucCatchups) {
                PendingMucCatchup pending = pendingMucCatchups.remove(conversation);
                PendingMucCatchup dispatched = dispatchedMucCatchups.remove(conversation);
                if (pending != null) pending.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                if (dispatched != null) dispatched.completeManual(HistoryActionResult.RECOVERY_INCOMPLETE);
                unfinishedMucAnchors.remove(conversation);
            }
            cancelMembershipCheck(conversation);
            cancelRoomRecovery(conversation);
            synchronized (interruptedMucJoins) {
                interruptedMucJoins.remove(conversation.getMucOptions());
            }
            conversation.getMucOptions().getJoinAttempt().finish();
            onMucJoinStateChanged(conversation.getMucOptions());
            final Account account = conversation.getAccount();
            synchronized (account.pendingConferenceJoins) {
                account.pendingConferenceJoins.remove(conversation);
            }
            synchronized (account.pendingConferenceLeaves) {
                account.pendingConferenceLeaves.remove(conversation);
            }
            if (account.getStatus() == Account.State.ONLINE || now) {
                sendPresencePacket(
                        conversation.getAccount(),
                        mPresenceGenerator.leave(conversation.getMucOptions()));
                conversation.getMucOptions().setOffline();
                Bookmark bookmark = conversation.getBookmark();
                if (bookmark != null) {
                    bookmark.setConversation(null);
                }
                Log.d(
                        Config.LOGTAG,
                        conversation.getAccount().getJid().asBareJid()
                                + ": leaving muc "
                                + conversation.getJid());
            } else {
                synchronized (account.pendingConferenceLeaves) {
                    account.pendingConferenceLeaves.add(conversation);
                }
            }
        }
    }

    public String findConferenceServer(final Account account) {
        return findConferenceServer(account, false);
    }

    public String findConferenceServer(final Account account, boolean onlyMainAccount) {
        String server;
        if (account.getXmppConnection() != null) {
            server = account.getXmppConnection().getMucServer();
            if (server != null) {
                return server;
            }
        }

        if (!onlyMainAccount) {
            for (Account other : getAccounts()) {
                if (other != account && other.getXmppConnection() != null) {
                    server = other.getXmppConnection().getMucServer();
                    if (server != null) {
                        return server;
                    }
                }
            }
        }
        return null;
    }

    public void createPublicChannel(
            final Account account,
            final String name,
            final Jid address,
            final UiCallback<Conversation> callback) {
        joinMuc(
                findOrCreateConversation(account, address, null, true, false, true, null),
                conversation -> {
                    final Bundle configuration = IqGenerator.defaultChannelConfiguration();
                    if (!TextUtils.isEmpty(name)) {
                        configuration.putString("muc#roomconfig_roomname", name);
                    }
                    pushConferenceConfiguration(
                            conversation,
                            configuration,
                            new OnConfigurationPushed() {
                                @Override
                                public void onPushSucceeded() {
                                    saveConversationAsBookmark(conversation, name);
                                    callback.success(conversation);
                                }

                                @Override
                                public void onPushFailed() {
                                    if (conversation
                                            .getMucOptions()
                                            .getSelf()
                                            .getAffiliation()
                                            .ranks(MucOptions.Affiliation.OWNER)) {
                                        callback.error(
                                                R.string.unable_to_set_channel_configuration,
                                                conversation);
                                    } else {
                                        callback.error(
                                                R.string.joined_an_existing_channel, conversation);
                                    }
                                }
                            });
                });
    }

    public boolean createAdhocConference(
            final Account account,
            final String name,
            final Iterable<Jid> jids,
            final UiCallback<Conversation> callback) {
        if (destroyed || account.getStatus() != Account.State.ONLINE) {
            if (callback != null) callback.error(R.string.not_connected_try_again, null);
            return false;
        }
        String server = findConferenceServer(account, true);
        if (server == null) server = findConferenceServer(account, false);
        if (server == null) {
            if (callback != null) callback.error(R.string.no_conference_server_found, null);
            return false;
        }
        MucBootstrapCoordinator.Request request = null;
        try {
            final Jid jid = Jid.of(CryptoHelper.pronounceable(), server, null);
            final Conversation conversation =
                    findOrCreateConversation(account, jid, null, true, false, true, null);
            request = startMucBootstrap(conversation, name, jids, result -> {
                if (result.roomState == MucBootstrapCoordinator.RoomState.CONFIGURED
                        && findConversationByUuid(conversation.getUuid()) == conversation
                        && findAccountByUuid(account.getUuid()) == account
                        && conversation.getAccount() == account
                        && conversation.getJid().asBareJid().equals(jid)
                        && conversation.getNextCounterpart() == null
                        && conversation.getStatus() != Conversation.STATUS_ARCHIVED) {
                    if (result.current) saveConversationAsBookmark(conversation, name);
                    if (callback != null) callback.success(conversation);
                } else if (callback != null) {
                    callback.error(result.roomState == MucBootstrapCoordinator.RoomState.UNKNOWN
                            ? R.string.muc_bootstrap_unknown : R.string.conference_creation_failed, conversation);
                }
                showMucBootstrapResult(result);
            });
            if (request.isDone()) return false;
            // Retain the existing callback contract and suppress automatic channel config.
            // This early callback deliberately authorizes no bootstrap action.
            joinMuc(conversation, ignored -> {});
            return true;
        } catch (IllegalArgumentException invalid) {
            if (request != null) request.cancel();
            else if (callback != null) callback.error(R.string.conference_creation_failed, null);
            return false;
        }
    }

    MucBootstrapCoordinator.Request startMucBootstrap(
            final Conversation room, final String name, final Iterable<Jid> jids,
            final Consumer<MucBootstrapCoordinator.Result> callback) {
        return mucBootstrapCoordinator.start(room, name, jids, callback);
    }

    public void onMucBootstrapPresence(final MucOptions options,
            final im.conversations.android.xmpp.model.stanza.Presence packet, final boolean correlated) {
        mucBootstrapCoordinator.selfPresence(options, packet, correlated);
    }

    void invalidateMucBootstraps(final Account account) {
        mucBootstrapCoordinator.unavailable(account);
    }

    List<Jid> mucBootstrapOwnResources(final Account account) {
        final List<Jid> resources = new ArrayList<>();
        for (String resource : account.getSelfContact().getPresences().toResourceArray()) {
            resources.add(account.getJid().withResource(resource));
        }
        return resources;
    }

    void showMucBootstrapResult(final MucBootstrapCoordinator.Result result) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(this, result.describe(this), android.widget.Toast.LENGTH_LONG).show());
    }

    public void fetchConferenceConfiguration(final Conversation conversation) {
        fetchConferenceConfiguration(conversation, null);
    }

    public void checkIfMuc(
            final Account account,
            final Jid jid,
            eu.siacs.conversations.utils.Consumer<Boolean> cb) {
        if (jid.isDomainJid()) {
            // Spec basically says MUC needs to have a node
            // And also specifies that MUC and MUC service should have the same identity...
            cb.accept(false);
            return;
        }

        Iq request = mIqGenerator.queryDiscoInfo(jid.asBareJid());
        sendIqPacket(
                account,
                request,
                (reply) -> {
                    ServiceDiscoveryResult result = new ServiceDiscoveryResult(reply);
                    cb.accept(
                            result.getFeatures().contains("http://jabber.org/protocol/muc")
                                    && result.hasIdentity("conference", null));
                });
    }

    public void fetchConferenceConfiguration(
            final Conversation conversation, final OnConferenceConfigurationFetched callback) {
        fetchConferenceConfiguration(conversation, callback, null);
    }

    private void fetchConferenceConfiguration(
            final Conversation conversation, final OnConferenceConfigurationFetched callback,
            final MucOptions expected) {
        if (destroyed) return;
        final Jid roomJid = conversation.getJid().asBareJid();
        final Iq request = mIqGenerator.queryDiscoInfo(roomJid);
        final var account = conversation.getAccount();
        final var owner = expected == null ? conversation.getMucOptions() : expected;
        final var connection = account.getXmppConnection();
        final long transport = connection == null ? -1 : connection.getConnectionAttemptGeneration();
        sendIqPacket(
                account,
                request,
                response -> {
                    if (destroyed || conversation.getAccount() != account
                            || account.getXmppConnection() != connection
                            || (connection != null && connection.getConnectionAttemptGeneration() != transport)
                            || !roomJid.equals(conversation.getJid().asBareJid())) return;
                    if (response.getType() == Iq.Type.TIMEOUT) {
                        Log.d(Config.LOGTAG, "MUC configuration request timed out");
                        if (expected != null && callback != null) {
                            dispatchMucJoinTimeout(() -> {
                                synchronized (conversation) {
                                    if (isCurrentMucJoin(conversation, expected)
                                            && expected.getJoinAttempt().isPending()
                                            && expected.autoPushConfiguration()
                                            && expected.getJoinAttempt().claimDiscoRetry()) {
                                        fetchConferenceConfiguration(conversation, callback, expected);
                                    } else timeoutMucJoin(conversation, expected);
                                }
                            });
                        }
                        return;
                    }
                    long discoveredMamAt = -1;
                    synchronized (conversation) {
                        if (conversation.getMucOptions() != owner) return;
                        if (expected != null && !isCurrentMucJoin(conversation, expected)) {
                            if (!interruptMucJoinIfOffline(conversation, expected)) {
                                expected.getJoinAttempt().finish();
                                onMucJoinStateChanged(expected);
                            }
                            return;
                        }
                        if (response.getType() == Iq.Type.RESULT) {
                            final MucOptions mucOptions = conversation.getMucOptions();
                            final Bookmark bookmark = conversation.getBookmark();
                            final boolean sameBefore =
                                    StringUtils.equals(
                                            bookmark == null ? null : bookmark.getBookmarkName(),
                                            mucOptions.getName());

                            final boolean hadMam = mucOptions.mamSupport();
                            if (mucOptions.updateConfiguration(new ServiceDiscoveryResult(response))) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": muc configuration changed for "
                                                + conversation.getJid().asBareJid());
                                updateConversation(conversation);
                            }

                            if (bookmark != null
                                    && (sameBefore || bookmark.getBookmarkName() == null)) {
                                if (bookmark.setBookmarkName(
                                        StringUtils.nullOnEmpty(mucOptions.getName()))) {
                                    createBookmark(account, bookmark);
                                }
                            }

                            if (!hadMam && mucOptions.mamSupport()
                                    && mucOptions.getJoinAttempt().hasConfirmedMembership()) {
                                discoveredMamAt = mucOptions.getJoinAttempt().getMembershipGeneration();
                            }
                            if (callback != null) {
                                callback.onConferenceConfigurationFetched(conversation);
                            }

                            updateConversationUi();
                        } else {
                            if (callback != null) {
                                callback.onFetchFailed(conversation, response.getErrorCondition());
                            }
                        }
                    }
                    if (discoveredMamAt >= 0) {
                        onMucMamDiscovered(owner, discoveredMamAt, connection, transport);
                    }
                }, expected == null ? null : (long) Config.CONNECT_DISCO_TIMEOUT);
    }

    void onMucMamDiscovered(MucOptions options, long membership, XmppConnection connection, long transport) {
        dispatchMucJoinCatchup(() -> {
            final Conversation room = options.getConversation();
            if (room.getAccount().getXmppConnection() != connection
                    || (connection != null && connection.getConnectionAttemptGeneration() != transport)) return;
            synchronized (room) {
                if (!confirmedRootMembership(options) || !options.mamSupport()
                        || !options.getJoinAttempt().hasConfirmedMembership()
                        || options.getJoinAttempt().getMembershipGeneration() != membership) return;
            }
            MamDiagnostics.mucMamDiscovered(room);
            onMucJoinConfirmed(options, membership);
        });
    }

    public void pushNodeConfiguration(
            Account account,
            final String node,
            final Bundle options,
            final OnConfigurationPushed callback) {
        pushNodeConfiguration(account, account.getJid().asBareJid(), node, options, callback);
    }

    public void pushNodeConfiguration(
            Account account,
            final Jid jid,
            final String node,
            final Bundle options,
            final OnConfigurationPushed callback) {
        Log.d(Config.LOGTAG, "pushing node configuration");
        sendIqPacket(
                account,
                mIqGenerator.requestPubsubConfiguration(jid, node),
                responseToRequest -> {
                    if (responseToRequest.getType() == Iq.Type.RESULT) {
                        Element pubsub =
                                responseToRequest.findChild(
                                        "pubsub", "http://jabber.org/protocol/pubsub#owner");
                        Element configuration =
                                pubsub == null ? null : pubsub.findChild("configure");
                        Element x =
                                configuration == null
                                        ? null
                                        : configuration.findChild("x", Namespace.DATA);
                        if (x != null) {
                            final Data data = Data.parse(x);
                            data.submit(options);
                            sendIqPacket(
                                    account,
                                    mIqGenerator.publishPubsubConfiguration(jid, node, data),
                                    responseToPublish -> {
                                        if (responseToPublish.getType() == Iq.Type.RESULT
                                                && callback != null) {
                                            Log.d(
                                                    Config.LOGTAG,
                                                    account.getJid().asBareJid()
                                                            + ": successfully changed node"
                                                            + " configuration for node "
                                                            + node);
                                            callback.onPushSucceeded();
                                        } else if (responseToPublish.getType() == Iq.Type.ERROR
                                                && callback != null) {
                                            callback.onPushFailed();
                                        }
                                    });
                        } else if (callback != null) {
                            callback.onPushFailed();
                        }
                    } else if (responseToRequest.getType() == Iq.Type.ERROR && callback != null) {
                        callback.onPushFailed();
                    }
                });
    }

    public void pushConferenceConfiguration(
            final Conversation conversation,
            final Bundle options,
            final OnConfigurationPushed callback) {
        if (options.getString("muc#roomconfig_whois", "moderators").equals("anyone")) {
            conversation.setAttribute("accept_non_anonymous", true);
            updateConversation(conversation);
        }
        if (options.containsKey("muc#roomconfig_moderatedroom")) {
            final boolean moderated = "1".equals(options.getString("muc#roomconfig_moderatedroom"));
            options.putString("members_by_default", moderated ? "0" : "1");
        }
        if (options.containsKey("muc#roomconfig_allowpm")) {
            // ejabberd :-/
            final boolean allow = "anyone".equals(options.getString("muc#roomconfig_allowpm"));
            options.putString("allow_private_messages", allow ? "1" : "0");
            options.putString("allow_private_messages_from_visitors", allow ? "anyone" : "nobody");
        }
        final var account = conversation.getAccount();
        final Iq request = new Iq(Iq.Type.GET);
        request.setTo(conversation.getJid().asBareJid());
        request.query("http://jabber.org/protocol/muc#owner");
        sendIqPacket(
                account,
                request,
                response -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        final Data data =
                                Data.parse(response.query().findChild("x", Namespace.DATA));
                        data.submit(options);
                        final Iq set = new Iq(Iq.Type.SET);
                        set.setTo(conversation.getJid().asBareJid());
                        set.query("http://jabber.org/protocol/muc#owner").addChild(data);
                        sendIqPacket(
                                account,
                                set,
                                packet -> {
                                    if (callback != null) {
                                        if (packet.getType() == Iq.Type.RESULT) {
                                            callback.onPushSucceeded();
                                        } else {
                                            Log.d(Config.LOGTAG, "failed: " + eu.siacs.conversations.xml.SecretStanzaLog.forLog(packet));
                                            callback.onPushFailed();
                                        }
                                    }
                                });
                    } else {
                        if (callback != null) {
                            callback.onPushFailed();
                        }
                    }
                });
    }

    public void pushSubjectToConference(final Conversation conference, final String subject) {
        final var packet =
                this.getMessageGenerator()
                        .conferenceSubject(conference, StringUtils.nullOnEmpty(subject));
        this.sendMessagePacket(conference.getAccount(), packet);
    }

    public boolean requestVoiceInConference(final Conversation conference) {
        if (conference == null || conference.getMode() != Conversational.MODE_MULTI) {
            return false;
        }
        final Account account = conference.getAccount();
        final MucOptions mucOptions = conference.getMucOptions();
        if (account.getStatus() != Account.State.ONLINE
                || !mucOptions.online()
                || !mucOptions.moderated()
                || mucOptions.participating()
                || mucOptions.isVoiceRequestPending()
                || mucOptions.getSelf().getRole() != MucOptions.Role.VISITOR) {
            return false;
        }
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            return false;
        }
        final var packet = this.getMessageGenerator().requestVoice(conference);
        mucOptions.setVoiceRequestPending(true);
        this.sendMessagePacket(account, packet);
        updateConversationUi();
        updateMucRosterUi();
        return true;
    }

    public void refreshMucOwnerAdminAffiliations(final Conversation conference) {
        if (conference == null || conference.getMode() != Conversation.MODE_MULTI) {
            return;
        }
        final MucOptions mucOptions = conference.getMucOptions();
        if (mucOptions.getSelf().getAffiliation() != MucOptions.Affiliation.OWNER) {
            return;
        }
        mucOptions.beginOwnerAdminAffiliationRefresh();
        queryMucAffiliationList(conference, MucOptions.Affiliation.OWNER);
        queryMucAffiliationList(conference, MucOptions.Affiliation.ADMIN);
    }

    /** Read-only affiliation observation; does not grant membership or send an invitation. */
    public MucAffiliationPreflight preflightMucAffiliation(
            final Account account, final Conversation room, final Jid bareJid,
            final Consumer<MucAffiliationPreflight.Result> callback) {
        final var request = new MucAffiliationPreflight(this, account, room, bareJid, callback);
        request.start();
        return request;
    }

    /** Controlled membership only; never sends an invitation or updates the local roster. */
    public MucMembershipAdmission.Request admitMucMembership(
            final Account account, final Conversation room, final Jid bareJid,
            final Consumer<MucMembershipAdmission.Result> callback) {
        return mucMembershipAdmission.admit(account, room, bareJid, callback);
    }

    void invalidateMucMembershipAdmissions(final Account account) {
        mucMembershipAdmission.onAccountUnavailable(account);
    }

    boolean isCurrentMucAffiliationPreflight(
            final Account account, final Conversation room, final MucOptions options,
            final XmppConnection connection) {
        return !destroyed && room.getAccount() == account
                && findAccountByUuid(account.getUuid()) == account
                && findConversationByUuid(room.getUuid()) == room
                && room.getMode() == Conversation.MODE_MULTI && room.getNextCounterpart() == null
                && room.getStatus() != Conversation.STATUS_ARCHIVED
                && room.getMucOptions() == options && options.online()
                && account.getStatus() == Account.State.ONLINE
                && connection != null && account.getXmppConnection() == connection;
    }

    void executeMucAffiliationPreflight(final Runnable work) {
        internalPingExecutor.execute(ContentPersistenceDiagnostics.worker(Stage.SERVICE_MUC_PREFLIGHT, work));
    }

    ScheduledFuture<?> scheduleMucAffiliationPreflight(final Runnable timeout, final long seconds) {
        return internalPingExecutor.schedule(ContentPersistenceDiagnostics.worker(Stage.SERVICE_MUC_PREFLIGHT, timeout),
                seconds, TimeUnit.SECONDS);
    }

    private void queryMucAffiliationList(
            final Conversation conference, final MucOptions.Affiliation affiliation) {
        final Iq request = mIqGenerator.queryAffiliation(conference, affiliation.toString());
        sendIqPacket(
                conference.getAccount(),
                request,
                response -> {
                    if (response.getType() != Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                "unable to query MUC " + affiliation + " affiliation list");
                        return;
                    }
                    final Element query = response.findChild("query", Namespace.MUC_ADMIN);
                    if (query == null) {
                        Log.w(Config.LOGTAG, "MUC affiliation result missing muc#admin query");
                        return;
                    }
                    final List<MucOptions.User> snapshot = new ArrayList<>();
                    for (final Element child : query.getChildren()) {
                        if (!"item".equals(child.getName())) {
                            continue;
                        }
                        final MucOptions.User user = AbstractParser.parseItem(conference, child);
                        if (user.getRealJid() != null && user.getAffiliation() == affiliation) {
                            snapshot.add(user);
                        }
                    }
                    conference.getMucOptions().applyAffiliationListSnapshot(affiliation, snapshot);
                    getAvatarService().clear(conference.getMucOptions());
                    updateMucRosterUi();
                });
    }

    public void changeAffiliationInConference(
            final Conversation conference,
            Jid user,
            final MucOptions.Affiliation affiliation,
            final OnAffiliationChanged callback) {
        final Jid jid = user.asBareJid();
        final Iq request =
                this.mIqGenerator.changeAffiliation(conference, jid, affiliation.toString());
        sendIqPacket(
                conference.getAccount(),
                request,
                (response) -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        final var mucOptions = conference.getMucOptions();
                        mucOptions.changeAffiliation(jid, affiliation);
                        getAvatarService().clear(mucOptions);
                        if (mucOptions.getSelf().getAffiliation() == MucOptions.Affiliation.OWNER) {
                            refreshMucOwnerAdminAffiliations(conference);
                        }
                        if (callback != null) {
                            callback.onAffiliationChangedSuccessful(jid);
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    "changed affiliation of " + user + " to " + affiliation);
                        }
                    } else if (callback != null) {
                        callback.onAffiliationChangeFailed(
                                jid, R.string.could_not_change_affiliation);
                    } else {
                        Log.d(Config.LOGTAG, "unable to change affiliation");
                    }
                });
    }

    public void changeRoleInConference(
            final Conversation conference, final String nick, MucOptions.Role role) {
        final var account = conference.getAccount();
        final Iq request = this.mIqGenerator.changeRole(conference, nick, role.toString());
        sendIqPacket(
                account,
                request,
                (packet) -> {
                    if (packet.getType() != Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid() + " unable to change role of " + nick);
                    }
                });
    }

    public void destroyRoom(final Conversation conversation, final OnRoomDestroy callback) {
        final Iq request = new Iq(Iq.Type.SET);
        request.setTo(conversation.getJid().asBareJid());
        request.query("http://jabber.org/protocol/muc#owner").addChild("destroy");
        sendIqPacket(
                conversation.getAccount(),
                request,
                response -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        if (callback != null) {
                            callback.onRoomDestroySucceeded();
                        }
                    } else if (response.getType() == Iq.Type.ERROR) {
                        if (callback != null) {
                            callback.onRoomDestroyFailed();
                        }
                    }
                });
    }

    private boolean isSecureConnectivityBlocked() {
        return InactiveDevicePrivacyRuntimeV1.evaluateForService(getApplicationContext())
                || SecureContentCryptoSessionRuntimeV1.requiresAuthentication(
                        getApplicationContext());
    }

    private void enforceSecureConnectivityBlocked() {
        // Stop network activity before retiring in-memory authentication/private crypto state.
        // OMEMO/OTR callbacks can still be running while an XMPP connection is alive; clearing
        // their keys/sessions first creates a race where those callbacks observe half-retired
        // runtime state. The secure boundary is therefore: disconnect first, then retire the AMK,
        // then wipe remaining transient state.
        for (final Account account : getAccounts()) {
            enforceSecureConnectivityBlocked(account);
        }
        // Search hydration deliberately owns short-lived Message instances outside the resident
        // conversation graph. Stop it before invalidating the crypto epoch so no result callback
        // can republish presentation plaintext while High Security is retiring process state.
        MessageSearchTask.cancelRunningTasks();
        SecureContentCryptoSessionRuntimeV1.suspendForPrivacy(getApplicationContext());
        // File deletion alone cannot stop media playing through an open file descriptor.
        eu.siacs.conversations.ui.service.AudioPlayer.suspendForPrivacy();
        // The gallery waveform cache is in-memory but shared across gallery opens; retire it too.
        eu.siacs.conversations.ui.attachments.AttachmentAudioPlayer.suspendForPrivacy();
        // The FileProvider plaintext cache is not protected by the Store after export.
        // Revoke scoped temporary files as part of the lock boundary. Never remove a user SAVE.
        AndroidSecureMessageMediaReadCache.clearAllTemporaryFiles(getApplicationContext());
        eu.siacs.conversations.storage.secure.AndroidSecureMessageMediaExporter
                .clearAllTemporaryFiles(getApplicationContext());

        // High Security suspension retires not only key material but also every process-owned
        // plaintext presentation accelerator. SecureMessageTextRepository keeps strong String
        // references in its LRUs, and decoded secure-media previews live in the bitmap cache.
        final SecureMessageTextRepository textRepository = secureMessageTextRepository;
        if (textRepository != null) {
            textRepository.clearTransientPlaintext();
        }
        if (mBitmapCache != null) {
            mBitmapCache.evictAll();
        }

        for (final Account account : accounts) {
            account.clearTransientAuthenticationSecrets();
            account.clearTransientCryptoSecrets();
        }
        for (final Conversation conversation : getConversations()) {
            conversation.clearTransientProtectedSecrets();
        }

        // Force currently attached conversation/search surfaces to drop already-bound TextViews,
        // Drawables and reply/composer presentation after their backing plaintext has been retired.
        updateConversationPresentationUi();
    }

    private void enforceSecureConnectivityBlocked(final Account account) {
        synchronized (account) {
            final XmppConnection connection = account.getXmppConnection();
            if (connection != null) {
                disconnect(account, true);
            }
            account.getRoster().clearPresences();
            if (account.getStatus() != Account.State.DISABLED
                    && account.getStatus() != Account.State.LOGGED_OUT
                    && account.getStatus() != Account.State.OFFLINE) {
                account.setStatus(Account.State.OFFLINE);
                statusListener.onStatusChanged(account);
            }
        }
    }

    private void disconnect(final Account account, boolean force) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            return;
        }
        if (!force) {
            final List<Conversation> conversations = getConversations();
            for (Conversation conversation : conversations) {
                if (conversation.getAccount() == account) {
                    if (conversation.getMode() == Conversation.MODE_MULTI) {
                        leaveMuc(conversation, true);
                    } else {
                        if (conversation.endOtrIfNeeded()) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": ended otr session with "
                                            + conversation.getJid());
                        }
                    }
                }
            }
            sendOfflinePresence(account);
        }
        connection.disconnect(force);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    public void updateMessage(Message message) {
        updateMessage(message, true);
    }

    private static void markTimelineChanged(final Message message) {
        if (message != null && message.getConversation() instanceof Conversation) {
            ((Conversation) message.getConversation()).markTimelineChanged();
        }
    }

    public void updateMessage(Message message, boolean includeBody) {
        final long __uiSql = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGE_SQL_UPDATE);
        try { databaseBackend.updateMessage(message, includeBody); }
        finally { UiPerformanceDiagnostics.end(__uiSql); }
        markTimelineChanged(message);
        updateConversationUi();
    }

    public void createMessageAsync(final Message message) {
        mDatabaseWriterExecutor.execute(() -> databaseBackend.createMessage(message));
    }

    public void updateMessage(Message message, String uuid) {
        if (!databaseBackend.updateMessage(message, uuid)) {
            Log.e(Config.LOGTAG, "error updated message in DB after edit");
        } else {
            markTimelineChanged(message);
        }
        updateConversationUi();
    }

    public void syncDirtyContacts(Account account) {
        for (Contact contact : account.getRoster().getContacts()) {
            if (contact.getOption(Contact.Options.DIRTY_PUSH)) {
                pushContactToServer(contact);
            }
            if (contact.getOption(Contact.Options.DIRTY_DELETE)) {
                deleteContactOnServer(contact);
            }
        }
    }

    public void createContact(final Contact contact, final boolean autoGrant) {
        createContact(contact, autoGrant, null);
    }

    public void createContact(
            final Contact contact, final boolean autoGrant, final String preAuth) {
        if (autoGrant) {
            contact.setOption(Contact.Options.PREEMPTIVE_GRANT);
            contact.setOption(Contact.Options.ASKING);
        }
        pushContactToServer(contact, preAuth);
    }

    public void onOtrSessionEstablished(Conversation conversation) {
        final Account account = conversation.getAccount();
        final Session otrSession = conversation.getOtrSession();
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + " otr session established with "
                        + conversation.getJid()
                        + "/"
                        + otrSession.getSessionID().getUserID());
        conversation.findUnsentMessagesWithEncryption(
                Message.ENCRYPTION_OTR,
                new Conversation.OnMessageFound() {

                    @Override
                    public void onMessageFound(Message message) {
                        SessionID id = otrSession.getSessionID();
                        try {
                            message.setCounterpart(
                                    Jid.of(id.getAccountID() + "/" + id.getUserID()));
                        } catch (IllegalArgumentException e) {
                            return;
                        }
                        if (message.needsUploading()) {
                            mJingleConnectionManager.startJingleFileTransfer(message);
                        } else {
                            im.conversations.android.xmpp.model.stanza.Message outPacket =
                                    mMessageGenerator.generateOtrChat(message);
                            if (outPacket != null) {
                                mMessageGenerator.addDelay(outPacket, message.getTimeSent());
                                message.setStatus(Message.STATUS_SEND);
                                databaseBackend.updateMessage(message, false);
                                markTimelineChanged(message);
                                sendMessagePacket(account, outPacket);
                            }
                        }
                        updateConversationUi();
                    }
                });
    }

    public void pushContactToServer(final Contact contact) {
        pushContactToServer(contact, null);
    }

    private void pushContactToServer(final Contact contact, final String preAuth) {
        contact.resetOption(Contact.Options.DIRTY_DELETE);
        contact.setOption(Contact.Options.DIRTY_PUSH);
        final Account account = contact.getAccount();
        if (account.getStatus() == Account.State.ONLINE) {
            final boolean ask = contact.getOption(Contact.Options.ASKING);
            final boolean sendUpdates =
                    contact.getOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST)
                            && contact.getOption(Contact.Options.PREEMPTIVE_GRANT);
            final Iq iq = new Iq(Iq.Type.SET);
            iq.query(Namespace.ROSTER).addChild(contact.asElement());
            account.getXmppConnection().sendIqPacket(iq, mDefaultIqHandler);
            if (sendUpdates) {
                sendPresencePacket(account, mPresenceGenerator.sendPresenceUpdatesTo(contact));
            }
            if (ask) {
                sendPresencePacket(
                        account, mPresenceGenerator.requestPresenceUpdatesFrom(contact, preAuth));
            }
        } else {
            syncRoster(contact.getAccount());
        }
    }

    public void publishMucAvatar(
            final Conversation conversation, final Uri image, final OnAvatarPublication callback) {
        new Thread(
                        () -> {
                            final Bitmap.CompressFormat format = Config.AVATAR_FORMAT;
                            final int size = Config.AVATAR_SIZE;
                            final Avatar avatar =
                                    getFileBackend().getPepAvatar(image, size, format);
                            if (avatar != null) {
                                if (!getFileBackend().save(conversation.getAccount(), avatar)) {
                                    callback.onAvatarPublicationFailed(
                                            R.string.error_saving_avatar);
                                    return;
                                }
                                avatar.owner = conversation.getJid().asBareJid();
                                publishMucAvatar(conversation, avatar, callback);
                            } else {
                                callback.onAvatarPublicationFailed(
                                        R.string.error_publish_avatar_converting);
                            }
                        })
                .start();
    }

    public void publishAvatarAsync(
            final Account account,
            final Uri image,
            final boolean open,
            final OnAvatarPublication callback) {
        new Thread(() -> publishAvatar(account, image, open, callback)).start();
    }

    private void publishAvatar(
            final Account account,
            final Uri image,
            final boolean open,
            final OnAvatarPublication callback) {
        final Bitmap.CompressFormat format = Config.AVATAR_FORMAT;
        final int size = Config.AVATAR_SIZE;
        final Avatar avatar = getFileBackend().getPepAvatar(image, size, format);
        if (avatar != null) {
            if (!getFileBackend().save(account, avatar)) {
                Log.d(Config.LOGTAG, "unable to save vcard");
                callback.onAvatarPublicationFailed(R.string.error_saving_avatar);
                return;
            }
            publishAvatar(account, avatar, open, callback);
        } else {
            callback.onAvatarPublicationFailed(R.string.error_publish_avatar_converting);
        }
    }

    private void publishMucAvatar(
            Conversation conversation, Avatar avatar, OnAvatarPublication callback) {
        final var account = conversation.getAccount();
        final Iq retrieve = mIqGenerator.retrieveVcardAvatar(avatar);
        sendIqPacket(
                account,
                retrieve,
                (response) -> {
                    boolean itemNotFound =
                            response.getType() == Iq.Type.ERROR
                                    && response.hasChild("error")
                                    && response.findChild("error").hasChild("item-not-found");
                    if (response.getType() == Iq.Type.RESULT || itemNotFound) {
                        Element vcard = response.findChild("vCard", "vcard-temp");
                        if (vcard == null) {
                            vcard = new Element("vCard", "vcard-temp");
                        }
                        Element photo = vcard.findChild("PHOTO");
                        if (photo == null) {
                            photo = vcard.addChild("PHOTO");
                        }
                        photo.clearChildren();
                        photo.addChild("TYPE").setContent(avatar.type);
                        photo.addChild("BINVAL").setContent(avatar.image);
                        final Iq publication = new Iq(Iq.Type.SET);
                        publication.setTo(conversation.getJid().asBareJid());
                        publication.addChild(vcard);
                        sendIqPacket(
                                account,
                                publication,
                                (publicationResponse) -> {
                                    if (publicationResponse.getType() == Iq.Type.RESULT) {
                                        callback.onAvatarPublicationSucceeded();
                                    } else {
                                        Log.d(
                                                Config.LOGTAG,
                                                "failed to publish vcard "
                                                        + publicationResponse.getErrorCondition());
                                        callback.onAvatarPublicationFailed(
                                                R.string.error_publish_avatar_server_reject);
                                    }
                                });
                    } else {
                        Log.d(Config.LOGTAG, "failed to request vcard " + response);
                        callback.onAvatarPublicationFailed(
                                R.string.error_publish_avatar_no_server_support);
                    }
                });
    }

    public void publishAvatar(
            final Account account,
            final Avatar avatar,
            final boolean open,
            final OnAvatarPublication callback) {
        final Bundle options;
        if (account.getXmppConnection().getFeatures().pepPublishOptions()) {
            options = open ? PublishOptions.openAccess() : PublishOptions.presenceAccess();
        } else {
            options = null;
        }
        publishAvatar(account, avatar, options, true, callback);
    }

    public void publishAvatar(
            Account account,
            final Avatar avatar,
            final Bundle options,
            final boolean retry,
            final OnAvatarPublication callback) {
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid() + ": publishing avatar. options=" + options);
        final Iq packet = this.mIqGenerator.publishAvatar(avatar, options);
        this.sendIqPacket(
                account,
                packet,
                result -> {
                    if (result.getType() == Iq.Type.RESULT) {
                        publishAvatarMetadata(account, avatar, options, true, callback);
                    } else if (retry && PublishOptions.preconditionNotMet(result)) {
                        pushNodeConfiguration(
                                account,
                                Namespace.AVATAR_DATA,
                                options,
                                new OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": changed node configuration for avatar"
                                                        + " node");
                                        publishAvatar(account, avatar, options, false, callback);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": unable to change node configuration"
                                                        + " for avatar node");
                                        publishAvatar(account, avatar, null, false, callback);
                                    }
                                });
                    } else {
                        Element error = result.findChild("error");
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": server rejected avatar "
                                        + (avatar.size / 1024)
                                        + "KiB "
                                        + (error != null ? error.toString() : ""));
                        if (callback != null) {
                            callback.onAvatarPublicationFailed(
                                    R.string.error_publish_avatar_server_reject);
                        }
                    }
                });
    }

    public void publishAvatarMetadata(
            Account account,
            final Avatar avatar,
            final Bundle options,
            final boolean retry,
            final OnAvatarPublication callback) {
        final Iq packet =
                XmppConnectionService.this.mIqGenerator.publishAvatarMetadata(avatar, options);
        sendIqPacket(
                account,
                packet,
                result -> {
                    if (result.getType() == Iq.Type.RESULT) {
                        if (account.setAvatar(avatar.getFilename())) {
                            getAvatarService().clear(account);
                            databaseBackend.updateAccount(account);
                            notifyAccountAvatarHasChanged(account);
                        }
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": published avatar "
                                        + (avatar.size / 1024)
                                        + "KiB");
                        if (callback != null) {
                            callback.onAvatarPublicationSucceeded();
                        }
                    } else if (retry && PublishOptions.preconditionNotMet(result)) {
                        pushNodeConfiguration(
                                account,
                                Namespace.AVATAR_METADATA,
                                options,
                                new OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": changed node configuration for avatar"
                                                        + " meta data node");
                                        publishAvatarMetadata(
                                                account, avatar, options, false, callback);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": unable to change node configuration"
                                                        + " for avatar meta data node");
                                        publishAvatarMetadata(
                                                account, avatar, null, false, callback);
                                    }
                                });
                    } else {
                        if (callback != null) {
                            callback.onAvatarPublicationFailed(
                                    R.string.error_publish_avatar_server_reject);
                        }
                    }
                });
    }

    public void republishAvatarIfNeeded(final Account account) {
        if (account.getAxolotlService().isPepBroken()) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": skipping republication of avatar because pep is broken");
            return;
        }
        final Iq packet = this.mIqGenerator.retrieveAvatarMetaData(null);
        this.sendIqPacket(
                account,
                packet,
                new Consumer<Iq>() {

                    private Avatar parseAvatar(Iq packet) {
                        Element pubsub =
                                packet.findChild("pubsub", "http://jabber.org/protocol/pubsub");
                        if (pubsub != null) {
                            Element items = pubsub.findChild("items");
                            if (items != null) {
                                return Avatar.parseMetadata(items);
                            }
                        }
                        return null;
                    }

                    private boolean errorIsItemNotFound(Iq packet) {
                        Element error = packet.findChild("error");
                        return packet.getType() == Iq.Type.ERROR
                                && error != null
                                && error.hasChild("item-not-found");
                    }

                    @Override
                    public void accept(final Iq packet) {
                        if (packet.getType() == Iq.Type.RESULT || errorIsItemNotFound(packet)) {
                            final Avatar serverAvatar = parseAvatar(packet);
                            if (serverAvatar == null && account.getAvatar() != null) {
                                final Avatar avatar =
                                        fileBackend.getStoredPepAvatar(
                                                account, account.getAvatar());
                                if (avatar != null) {
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": avatar on server was null. republishing");
                                    // publishing as 'open' - old server (that requires
                                    // republication) likely doesn't support access models anyway
                                    publishAvatar(
                                            account,
                                            fileBackend.getStoredPepAvatar(
                                                    account, account.getAvatar()),
                                            true,
                                            null);
                                } else {
                                    Log.e(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": error rereading avatar");
                                }
                            }
                        }
                    }
                });
    }

    public void cancelAvatarFetches(final Account account) {
        synchronized (mInProgressAvatarFetches) {
            for (final Iterator<String> iterator = mInProgressAvatarFetches.iterator();
                    iterator.hasNext(); ) {
                final String KEY = iterator.next();
                if (KEY.startsWith(account.getJid().asBareJid() + "_")) {
                    iterator.remove();
                }
            }
        }
    }

    public void fetchAvatar(Account account, Avatar avatar) {
        fetchAvatar(account, avatar, null);
    }

    public void fetchAvatar(
            Account account, final Avatar avatar, final UiCallback<Avatar> callback) {
        final String KEY = generateFetchKey(account, avatar);
        synchronized (this.mInProgressAvatarFetches) {
            if (mInProgressAvatarFetches.add(KEY)) {
                switch (avatar.origin) {
                    case PEP:
                        this.mInProgressAvatarFetches.add(KEY);
                        fetchAvatarPep(account, avatar, callback);
                        break;
                    case VCARD:
                        this.mInProgressAvatarFetches.add(KEY);
                        fetchAvatarVcard(account, avatar, callback);
                        break;
                }
            } else if (avatar.origin == Avatar.Origin.PEP) {
                mOmittedPepAvatarFetches.add(KEY);
            } else {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": already fetching "
                                + avatar.origin
                                + " avatar for "
                                + avatar.owner);
            }
        }
    }

    private void fetchAvatarPep(
            final Account account, final Avatar avatar, final UiCallback<Avatar> callback) {
        final Iq packet = this.mIqGenerator.retrievePepAvatar(avatar);
        sendIqPacket(
                account,
                packet,
                (result) -> {
                    synchronized (mInProgressAvatarFetches) {
                        mInProgressAvatarFetches.remove(generateFetchKey(account, avatar));
                    }
                    final String ERROR =
                            account.getJid().asBareJid()
                                    + ": fetching avatar for "
                                    + avatar.owner
                                    + " failed ";
                    if (result.getType() == Iq.Type.RESULT) {
                        avatar.image = IqParser.avatarData(result);
                        if (avatar.image != null) {
                            if (getFileBackend().save(account, avatar)) {
                                if (account.getJid().asBareJid().equals(avatar.owner)) {
                                    if (account.setAvatar(avatar.getFilename())) {
                                        databaseBackend.updateAccount(account);
                                    }
                                    getAvatarService().clear(account);
                                    updateConversationUi();
                                    updateAccountUi();
                                } else {
                                    final Contact contact =
                                            account.getRoster().getContact(avatar.owner);
                                    contact.setAvatar(avatar);
                                    syncRoster(account);
                                    getAvatarService().clear(contact);
                                    updateConversationUi();
                                    updateRosterUi();
                                }
                                if (callback != null) {
                                    callback.success(avatar);
                                }
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": successfully fetched pep avatar for "
                                                + avatar.owner);
                                return;
                            }
                        } else {

                            Log.d(Config.LOGTAG, ERROR + "(parsing error)");
                        }
                    } else {
                        Element error = result.findChild("error");
                        if (error == null) {
                            Log.d(Config.LOGTAG, ERROR + "(server error)");
                        } else {
                            Log.d(Config.LOGTAG, ERROR + error.toString());
                        }
                    }
                    if (callback != null) {
                        callback.error(0, null);
                    }
                });
    }

    private void fetchAvatarVcard(
            final Account account, final Avatar avatar, final UiCallback<Avatar> callback) {
        final Iq packet = this.mIqGenerator.retrieveVcardAvatar(avatar);
        this.sendIqPacket(
                account,
                packet,
                response -> {
                    final boolean previouslyOmittedPepFetch;
                    synchronized (mInProgressAvatarFetches) {
                        final String KEY = generateFetchKey(account, avatar);
                        mInProgressAvatarFetches.remove(KEY);
                        previouslyOmittedPepFetch = mOmittedPepAvatarFetches.remove(KEY);
                    }
                    if (response.getType() == Iq.Type.RESULT) {
                        Element vCard = response.findChild("vCard", "vcard-temp");
                        Element photo = vCard != null ? vCard.findChild("PHOTO") : null;
                        String image = photo != null ? photo.findChildContent("BINVAL") : null;
                        if (image != null) {
                            avatar.image = image;
                            if (getFileBackend().save(account, avatar)) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": successfully fetched vCard avatar for "
                                                + avatar.owner
                                                + " omittedPep="
                                                + previouslyOmittedPepFetch);
                                if (avatar.owner.isBareJid()) {
                                    if (account.getJid().asBareJid().equals(avatar.owner)
                                            && account.getAvatar() == null) {
                                        Log.d(
                                                Config.LOGTAG,
                                                account.getJid().asBareJid()
                                                        + ": had no avatar. replacing with vcard");
                                        account.setAvatar(avatar.getFilename());
                                        databaseBackend.updateAccount(account);
                                        getAvatarService().clear(account);
                                        updateAccountUi();
                                    } else {
                                        final Contact contact =
                                                account.getRoster().getContact(avatar.owner);
                                        contact.setAvatar(avatar, previouslyOmittedPepFetch);
                                        syncRoster(account);
                                        getAvatarService().clear(contact);
                                        updateRosterUi();
                                    }
                                    updateConversationUi();
                                } else {
                                    Conversation conversation =
                                            find(account, avatar.owner.asBareJid(), null);
                                    if (conversation != null
                                            && conversation.getMode() == Conversation.MODE_MULTI) {
                                        MucOptions.User user =
                                                conversation
                                                        .getMucOptions()
                                                        .findUserByFullJid(avatar.owner);
                                        if (user != null) {
                                            if (user.setAvatar(avatar)) {
                                                getAvatarService().clear(user);
                                                updateConversationUi();
                                                updateMucRosterUi();
                                            }
                                            if (user.getRealJid() != null) {
                                                Contact contact =
                                                        account.getRoster()
                                                                .getContact(user.getRealJid());
                                                contact.setAvatar(avatar);
                                                syncRoster(account);
                                                getAvatarService().clear(contact);
                                                updateRosterUi();
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                });
    }

    public void checkForAvatar(final Account account, final UiCallback<Avatar> callback) {
        final Iq packet = this.mIqGenerator.retrieveAvatarMetaData(null);
        this.sendIqPacket(
                account,
                packet,
                response -> {
                    if (response.getType() == Iq.Type.RESULT) {
                        Element pubsub =
                                response.findChild("pubsub", "http://jabber.org/protocol/pubsub");
                        if (pubsub != null) {
                            Element items = pubsub.findChild("items");
                            if (items != null) {
                                Avatar avatar = Avatar.parseMetadata(items);
                                if (avatar != null) {
                                    avatar.owner = account.getJid().asBareJid();
                                    if (fileBackend.isAvatarCached(account, avatar)) {
                                        if (account.setAvatar(avatar.getFilename())) {
                                            databaseBackend.updateAccount(account);
                                        }
                                        getAvatarService().clear(account);
                                        callback.success(avatar);
                                    } else {
                                        fetchAvatarPep(account, avatar, callback);
                                    }
                                    return;
                                }
                            }
                        }
                    }
                    callback.error(0, null);
                });
    }

    public void notifyAccountAvatarHasChanged(final Account account) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection != null && connection.getFeatures().bookmarksConversion()) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": avatar changed. resending presence to online group chats");
            for (Conversation conversation : conversations) {
                if (conversation.getAccount() == account
                        && conversation.getMode() == Conversational.MODE_MULTI) {
                    final MucOptions mucOptions = conversation.getMucOptions();
                    if (mucOptions.online()) {
                        final var packet =
                                mPresenceGenerator.selfPresence(
                                        account, Presence.Status.ONLINE, mucOptions.nonanonymous());
                        packet.setTo(mucOptions.getSelf().getFullJid());
                        connection.sendPresencePacket(packet);
                    }
                }
            }
        }
    }

    public void deleteContactOnServer(Contact contact) {
        contact.resetOption(Contact.Options.PREEMPTIVE_GRANT);
        contact.resetOption(Contact.Options.DIRTY_PUSH);
        contact.setOption(Contact.Options.DIRTY_DELETE);
        Account account = contact.getAccount();
        if (account.getStatus() == Account.State.ONLINE) {
            final Iq iq = new Iq(Iq.Type.SET);
            Element item = iq.query(Namespace.ROSTER).addChild("item");
            item.setAttribute("jid", contact.getJid());
            item.setAttribute("subscription", "remove");
            account.getXmppConnection().sendIqPacket(iq, mDefaultIqHandler);
        }
    }

    public void updateConversation(final Conversation conversation) {
        mDatabaseWriterExecutor.execute(() -> databaseBackend.updateConversation(conversation));
    }

    private void reconnectAccount(
            final Account account, final boolean force, final boolean interactive) {
        if (isSecureConnectivityBlocked()) {
            enforceSecureConnectivityBlocked(account);
            return;
        }
        if (!account.isSecretVaultHydrated()) {
            final var secretOutcome =
                    new AccountSecretMigrationCoordinatorV1(
                                    getApplicationContext(), databaseBackend)
                            .hydrate(account);
            if (!AccountSecretConnectionPolicyV1.permitsConnection(secretOutcome)) {
                Log.w(
                        Config.LOGTAG,
                        "protected account secrets unavailable; blocking direct reconnect");
                enforceSecureConnectivityBlocked(account);
                return;
            }
        }
        synchronized (account) {
            final XmppConnection existingConnection = account.getXmppConnection();
            final XmppConnection connection;
            if (existingConnection != null) {
                connection = existingConnection;
            } else if (account.isConnectionEnabled()) {
                connection = createConnection(account);
                account.setXmppConnection(connection);
            } else {
                return;
            }
            final boolean hasInternet = hasInternetConnection();
            if (account.isConnectionEnabled() && hasInternet) {
                final long persistenceRetryDelay = connection.getInboundPersistenceRetryDelayMillis();
                if (persistenceRetryDelay > 0L) {
                    scheduleWakeUpCall(persistenceRetryDelay, account.getUuid().hashCode());
                    return;
                }
                // Covers Push timeout, normal ping, network recovery and manual reconnect.
                // A vault failure must not create a tight OFFLINE/reconnect loop.
                final long vaultRetryDelay = connection.getOmemoVaultRetryDelayMillis();
                if (vaultRetryDelay > 0L) {
                    scheduleWakeUpCall(vaultRetryDelay, account.getUuid().hashCode());
                    return;
                }
                if (existingConnection != null) {
                    disconnect(account, force);
                }
                connection.setInteractive(interactive);
                connection.prepareNewConnection();
                final Thread thread = connection.prepareConnectionThread();
                final long generation = connection.getConnectionAttemptGeneration();
                thread.start();
                scheduleConnectionAttemptDeadline(account, connection, generation);
                scheduleWakeUpCall(Config.CONNECT_DISCO_TIMEOUT, account.getUuid().hashCode());
            } else {
                disconnect(account, force || account.getTrueStatus().isError() || !hasInternet);
                account.getRoster().clearPresences();
                connection.resetEverything();
                final AxolotlService axolotlService = account.getAxolotlService();
                if (axolotlService != null) {
                    axolotlService.resetBrokenness();
                }
                if (!hasInternet) {
                    account.setStatus(Account.State.NO_INTERNET);
                }
            }
        }
    }

    // Called only for an authoritative FOSS record observed under the Push manager monitor.
    // No account or service monitor is taken by the budget itself.
    void observeFossPushWake(final Account account, final String owner, final long version,
            final boolean pending, final boolean ready) {
        final boolean enabled = account.isConnectionEnabled();
        final boolean eligible = !destroyed && enabled && pending && ready
                && hasInternetConnection() && !isNetworkTransitionGraceActive();
        fossPushWakeBudget.observe(account.getUuid(), owner, version, pending && enabled,
                eligible, SystemClock.elapsedRealtime(), this::acquireFossPushWakeLease);
    }

    private FossPushWakeBudget.Lease acquireFossPushWakeLease(final long durationMs) {
        try {
            final PowerManager pm = getSystemService(PowerManager.class);
            if (pm == null) return null;
            final WakeLock lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Conversations:FossPushWake");
            lock.setReferenceCounted(false);
            lock.acquire(durationMs);
            return new FossPushWakeBudget.Lease() {
                @Override public boolean isHeld() { return lock.isHeld(); }
                @Override public void release() {
                    // The platform timeout may release the lock concurrently.
                    if (lock.isHeld()) lock.release();
                }
            };
        } catch (RuntimeException unavailable) {
            Log.w(Config.LOGTAG, "unable to acquire FOSS wake lease", unavailable);
            return null;
        }
    }

    void finishFossPushWake(final String uuid, final String owner, final long version) {
        fossPushWakeBudget.finish(uuid, owner, version);
    }

    /** Execute the expired probe's decision off the IQ callback/Push monitor. */
    boolean requestFossPushReconnect(final Account account, final XmppConnection connection,
            final long generation, final long packetAtProbe, final PushDeliveryDiagnostics.WakeTrace trace,
            final java.util.function.BooleanSupplier stillPending, final Consumer<Boolean> completion) {
        try {
            internalPingExecutor.execute(ContentPersistenceDiagnostics.worker(Stage.SERVICE_PUSH_RECONNECT, () -> {
                boolean retry = false;
                try {
                    if (destroyed || findAccountByUuid(account.getUuid()) != account
                            || !stillPending.getAsBoolean()
                            || !fossPushWakeBudget.active(account.getUuid(), trace.owner, trace.version,
                                    SystemClock.elapsedRealtime())) return;
                    synchronized (account) {
                        if (destroyed || !account.isConnectionEnabled() || !account.isOnlineAndConnected()
                                || account.getXmppConnection() != connection
                                || !hasInternetConnection() || isNetworkTransitionGraceActive()
                                || isSecureConnectivityBlocked()) return;
                        final var decision = FossPushWakeBudget.decide(generation,
                                connection.getConnectionAttemptGeneration(), packetAtProbe,
                                connection.getLastPacketReceived());
                        if (decision == FossPushWakeBudget.Decision.IGNORE) return;
                        if (decision == FossPushWakeBudget.Decision.PROBE_AGAIN) {
                            retry = true; // Traffic proves activity, not this Wake's confirmation.
                        } else {
                            PushDeliveryDiagnostics.record(this, PushDeliveryDiagnostics.Event.XMPP_RECONNECT_REQUESTED,
                                    PushDeliveryDiagnostics.Reason.IQ_TIMEOUT, trace);
                            reconnectAccount(account, true, false);
                        }
                    }
                } finally {
                    // The completion may acquire the Push monitor; the account monitor is released.
                    completion.accept(retry && !destroyed && fossPushWakeBudget.active(
                            account.getUuid(), trace.owner, trace.version, SystemClock.elapsedRealtime()));
                }
            }));
            return true;
        } catch (RejectedExecutionException ignored) {
            // Durable pendingWake and WorkManager retain the recovery path.
            return false;
        }
    }

    public void reconnectAccountInBackground(final Account account) {
        new Thread(() -> reconnectAccount(account, false, true)).start();
    }

    /** Safe existing-room path. Adhoc admission remains a separate, blocked P1-F2C task. */
    public MucInvitationCoordinator.Ticket inviteMucSafely(
            final Conversation room, final Collection<Jid> recipients,
            final Consumer<MucInvitationCoordinator.Summary> callback) {
        return mucInvitationCoordinator.invite(room, recipients, callback);
    }

    public boolean invite(final Conversation conversation, final Jid contact) {
        Log.d(
                Config.LOGTAG,
                conversation.getAccount().getJid().asBareJid()
                        + ": inviting "
                        + contact
                        + " to "
                        + conversation.getJid().asBareJid());
        final MucOptions.User user =
                conversation.getMucOptions().findUserByRealJid(contact.asBareJid());
        // Inviting is not an implicit unban or affiliation reset. An absent local user may
        // already be a member/admin/owner. The room authorizes the mediated invitation.
        if (user != null && user.getAffiliation() == MucOptions.Affiliation.OUTCAST) {
            showErrorToastInUi(R.string.muc_invite_banned);
            return false;
        }
        final var packet = mMessageGenerator.invite(conversation, contact);
        sendMessagePacket(conversation.getAccount(), packet);
        return true; // Locally sent, not a server acknowledgement of delivery or membership.
    }

    public void directInvite(Conversation conversation, Jid jid) {
        final var packet = mMessageGenerator.directInvite(conversation, jid);
        sendMessagePacket(conversation.getAccount(), packet);
    }

    public void resetSendingToWaiting(Account account) {
        for (Conversation conversation : getConversations()) {
            if (conversation.getAccount() == account) {
                conversation.findUnsentTextMessages(
                        message -> markMessage(message, Message.STATUS_WAITING));
            }
        }
    }

    public Message markMessage(
            final Account account, final Jid recipient, final String uuid, final int status) {
        return markMessage(account, recipient, uuid, status, null);
    }

    public Message markMessage(
            final Account account,
            final Jid recipient,
            final String uuid,
            final int status,
            String errorMessage) {
        if (uuid == null) {
            return null;
        }
        for (Conversation conversation : getConversations()) {
            if (conversation.getJid().asBareJid().equals(recipient)
                    && conversation.getAccount() == account) {
                final Message message = conversation.findSentMessageWithUuidOrRemoteId(uuid);
                if (message != null) {
                    markMessage(message, status, errorMessage);
                    return message;
                }
            }
        }
        return null;
    }

    public boolean markMessage(
            final Conversation conversation,
            final String uuid,
            final int status,
            final String serverMessageId) {
        return markMessage(conversation, uuid, status, serverMessageId, null);
    }

    public boolean markMessage(
            final Conversation conversation,
            final String uuid,
            final int status,
            final String serverMessageId,
            final LocalizedContent body) {
        if (uuid == null) {
            return false;
        } else {
            final Message message = conversation.findSentMessageWithUuid(uuid);

            if (message != null) {
                if (Config.SCS_OWN_MUC_EDIT_WRITER && isRootMucConversation(conversation)
                        && message.hasProtectedTextPayload()
                        && databaseBackend.isManagedEditTarget(conversation.getAccount().getUuid(),
                                conversation.getUuid(), message.getUuid())) {
                    if (message.edited()) return true;
                    if (message.getServerMsgId() == null) message.setServerMsgId(serverMessageId);
                    markMessage(message, status);
                    return true;
                }
                if (message.getServerMsgId() == null) {
                    message.setServerMsgId(serverMessageId);
                }
                if (message.getEncryption() == Message.ENCRYPTION_NONE
                        && message.isTypeText()
                        && isBodyModified(message, body)) {
                    message.setBody(body.content);
                    if (body.count > 1) {
                        message.setBodyLanguage(body.language);
                    }
                    markMessage(message, status, null, true);
                } else {
                    markMessage(message, status);
                }
                return true;
            } else {
                return false;
            }
        }
    }

    private static boolean isBodyModified(final Message message, final LocalizedContent body) {
        if (body == null || body.content == null) {
            return false;
        }
        return !body.content.equals(message.getBody());
    }

    public void markMessage(Message message, int status) {
        markMessage(message, status, null);
    }

    public void markMessage(final Message message, final int status, final String errorMessage) {
        markMessage(message, status, errorMessage, false);
    }

    public void markMessage(
            final Message message,
            final int status,
            final String errorMessage,
            final boolean includeBody) {
        if (routesOwnMucEdit(message) && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            secureTextSendExecutor.execute(() -> markMessage(message, status, errorMessage, includeBody));
            return;
        }
        final int oldStatus = message.getStatus();
        if (status == Message.STATUS_SEND_FAILED
                && (oldStatus == Message.STATUS_SEND_RECEIVED
                        || oldStatus == Message.STATUS_SEND_DISPLAYED)) {
            return;
        }
        if (status == Message.STATUS_SEND_RECEIVED && oldStatus == Message.STATUS_SEND_DISPLAYED) {
            return;
        }
        message.setErrorMessage(errorMessage);
        message.setStatus(status);
        if (status != Message.STATUS_WAITING) {
            releasedDeferredMediaCaptions.remove(message.getUuid());
        }
        final long __uiSql = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGE_SQL_UPDATE);
        try { if (!persistManagedOriginalDelivery(message)) databaseBackend.updateMessage(message, includeBody); }
        finally { UiPerformanceDiagnostics.end(__uiSql); }
        markTimelineChanged(message);
        updateConversationUi();
        if (oldStatus != status && status == Message.STATUS_SEND_FAILED) {
            mNotificationService.pushFailedDelivery(message);
        }
    }

    public SharedPreferences getPreferences() {
        return PreferenceManager.getDefaultSharedPreferences(getApplicationContext());
    }

    long getAutomaticMessageDeletionSeconds() {
        return getLongPreference(AppSettings.AUTOMATIC_MESSAGE_DELETION, R.integer.automatic_message_deletion);
    }

    public long getAutomaticMessageDeletionDate() {
        final long timeout = getAutomaticMessageDeletionSeconds();
        return timeout == 0 ? timeout : (System.currentTimeMillis() - (timeout * 1000));
    }

    public long getLongPreference(String name, @IntegerRes int res) {
        long defaultValue = getResources().getInteger(res);
        try {
            return Long.parseLong(getPreferences().getString(name, String.valueOf(defaultValue)));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public boolean getBooleanPreference(String name, @BoolRes int res) {
        return getPreferences().getBoolean(name, getResources().getBoolean(res));
    }

    public boolean confirmMessages() {
        return getBooleanPreference("confirm_messages", R.bool.confirm_messages);
    }

    public boolean allowMessageCorrection() {
        return getBooleanPreference("allow_message_correction", R.bool.allow_message_correction);
    }

    public boolean sendChatStates() {
        return getBooleanPreference("chat_states", R.bool.chat_states);
    }

    public boolean useTorToConnect() {
        return QuickConversationsService.isConversations()
                && getBooleanPreference("use_tor", R.bool.use_tor);
    }

    public boolean showExtendedConnectionOptions() {
        return QuickConversationsService.isConversations()
                && getBooleanPreference(
                        AppSettings.SHOW_CONNECTION_OPTIONS, R.bool.show_connection_options);
    }

    public boolean broadcastLastActivity() {
        return getBooleanPreference(AppSettings.BROADCAST_LAST_ACTIVITY, R.bool.last_activity);
    }

    public int unreadCount() {
        int count = 0;
        for (Conversation conversation : getConversations()) {
            count += conversation.unreadCount();
        }
        return count;
    }

    private <T> List<T> threadSafeList(Set<T> set) {
        synchronized (LISTENER_LOCK) {
            return set.isEmpty() ? Collections.emptyList() : new ArrayList<>(set);
        }
    }

    public void showErrorToastInUi(int resId) {
        for (OnShowErrorToast listener : threadSafeList(this.mOnShowErrorToasts)) {
            listener.onShowErrorToast(resId);
        }
    }

    public long getConversationPresentationRevision() {
        return conversationPresentationRevision.get();
    }

    public void updateConversationPresentationUi() {
        final long __uiSource = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.SCS_TEXT);
        try {
        final long revision = conversationPresentationRevision.incrementAndGet();
        ScsTextDiagnosticsRuntime.record(this, "SCS_DIAG publish presentationRev=" + revision);
        updateConversationUi(false);

        } finally { UiPerformanceDiagnostics.popSource(__uiSource); }
    }

    public void markConversationPresentationChanged() {
        conversationPresentationRevision.incrementAndGet();
    }

    public void updateConversationUi() {
        updateConversationUi(false);
    }

    public void updateConversationUi(boolean newCaps) {
        // Main-thread callers dispatch synchronously so listeners already on the UI thread observe
        // the change immediately. Background threads (the MAM/SCS persistence worker) coalesce into
        // one main-thread dispatch per burst instead of one listener round per message.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchConversationUi(newCaps);
            return;
        }
        mConversationUiUpdateCount.incrementAndGet();
        if (newCaps) {
            mConversationUiCapsPending.set(true);
        }
        if (mConversationUiUpdatePending.compareAndSet(false, true)) {
            mConversationUiHandler.post(this::flushConversationUi);
        }
    }

    private void flushConversationUi() {
        // Reset the update flag before consuming the caps flag. A producer that sets
        // mConversationUiCapsPending after this point observes mConversationUiUpdatePending == false
        // and posts a fresh flush, so a concurrent newCaps=true is never dropped. The reverse order
        // lost the signal when newCaps=true landed between the caps read and the pending reset.
        mConversationUiUpdatePending.set(false);
        onConversationUiFlushMidpoint();
        final boolean newCaps = mConversationUiCapsPending.getAndSet(false);
        dispatchConversationUi(newCaps);
        mConversationUiDispatchCount.incrementAndGet();
    }

    /** Test seam invoked between the pending reset and caps consumption. No-op in production. */
    void onConversationUiFlushMidpoint() {
    }

    private void dispatchConversationUi(final boolean newCaps) {
        for (OnConversationUpdate listener : threadSafeList(this.mOnConversationUpdates)) {
            listener.onConversationUpdate(newCaps);
        }
    }

    /** Performance diagnostics: coalesced background-thread UI update requests. */
    long conversationUiUpdateCount() {
        return mConversationUiUpdateCount.get();
    }

    /** Performance diagnostics: coalesced dispatches (excludes synchronous main-thread calls). */
    long conversationUiDispatchCount() {
        return mConversationUiDispatchCount.get();
    }

    public void notifyJingleRtpConnectionUpdate(
            final Account account,
            final Jid with,
            final String sessionId,
            final RtpEndUserState state) {
        for (OnJingleRtpConnectionUpdate listener :
                threadSafeList(this.onJingleRtpConnectionUpdate)) {
            listener.onJingleRtpConnectionUpdate(account, with, sessionId, state);
        }
    }

    public void notifyJingleRtpConnectionUpdate(
            CallIntegration.AudioDevice selectedAudioDevice,
            Set<CallIntegration.AudioDevice> availableAudioDevices) {
        for (OnJingleRtpConnectionUpdate listener :
                threadSafeList(this.onJingleRtpConnectionUpdate)) {
            listener.onAudioDeviceChanged(selectedAudioDevice, availableAudioDevices);
        }
    }

    public void updateAccountUi() {
        for (final OnAccountUpdate listener : threadSafeList(this.mOnAccountUpdates)) {
            listener.onAccountUpdate();
        }
    }

    public void updateRosterUi() {
        for (OnRosterUpdate listener : threadSafeList(this.mOnRosterUpdates)) {
            listener.onRosterUpdate();
        }
    }

    public boolean displayCaptchaRequest(Account account, String id, Data data, Bitmap captcha) {
        if (mOnCaptchaRequested.size() > 0) {
            DisplayMetrics metrics = getApplicationContext().getResources().getDisplayMetrics();
            Bitmap scaled =
                    Bitmap.createScaledBitmap(
                            captcha,
                            (int) (captcha.getWidth() * metrics.scaledDensity),
                            (int) (captcha.getHeight() * metrics.scaledDensity),
                            false);
            for (OnCaptchaRequested listener : threadSafeList(this.mOnCaptchaRequested)) {
                listener.onCaptchaRequested(account, id, data, scaled);
            }
            return true;
        }
        return false;
    }

    public void updateBlocklistUi(final OnUpdateBlocklist.Status status) {
        for (OnUpdateBlocklist listener : threadSafeList(this.mOnUpdateBlocklist)) {
            listener.OnUpdateBlocklist(status);
        }
    }

    public void updateMucRosterUi() {
        for (OnMucRosterUpdate listener : threadSafeList(this.mOnMucRosterUpdate)) {
            listener.onMucRosterUpdate();
        }
    }

    /** Bounded by each UI resolver before admission. Never runs UI or mutating crypto getters. */
    public void executeOmemoUiTrustRead(final Object owner, final Runnable task) {
        mOmemoUiTrustExecutor.execute(owner, task);
    }

    public void cancelOmemoUiTrustReads(final Object owner) {
        mOmemoUiTrustExecutor.cancel(owner);
    }

    public void keyStatusUpdated(AxolotlService.FetchStatus report) {
        for (OnKeyStatusUpdated listener : threadSafeList(this.mOnKeyStatusUpdated)) {
            listener.onKeyStatusUpdated(report);
        }
    }

    public Account findAccountByJid(final Jid jid) {
        for (final Account account : this.accounts) {
            if (account.getJid().asBareJid().equals(jid.asBareJid())) {
                return account;
            }
        }
        return null;
    }

    public Account findAccountByUuid(final String uuid) {
        for (Account account : this.accounts) {
            if (account.getUuid().equals(uuid)) {
                return account;
            }
        }
        return null;
    }

    public Conversation findConversationByUuid(String uuid) {
        for (Conversation conversation : getConversations()) {
            if (conversation.getUuid().equals(uuid)) {
                return conversation;
            }
        }
        return null;
    }

    public Conversation findUniqueConversationByJid(XmppUri xmppUri) {
        List<Conversation> findings = new ArrayList<>();
        for (Conversation c : getConversations()) {
            if (c.getAccount().isEnabled()
                    && c.getJid().asBareJid().equals(xmppUri.getJid())
                    && c.getNextCounterpart() == null
                    && ((c.getMode() == Conversational.MODE_MULTI)
                            == xmppUri.isAction(XmppUri.ACTION_JOIN))) {
                findings.add(c);
            }
        }
        return findings.size() == 1 ? findings.get(0) : null;
    }

    public boolean markRead(final Conversation conversation, boolean dismiss) {
        return markReadRows(conversation, null, dismiss).changed();
    }

    public void markRead(final Conversation conversation) {
        markRead(conversation, null, true);
    }

    public List<Message> markRead(final Conversation conversation, String upToUuid, boolean dismiss) {
        return markReadRows(conversation, upToUuid, dismiss).resident();
    }

    private record ReadRows(List<Message> resident, List<String> detached) {
        boolean changed() { return !resident.isEmpty() || !detached.isEmpty(); }
    }

    private ReadRows markReadRows(Conversation conversation, String upToUuid, boolean dismiss) {
        if (dismiss) mNotificationService.clear(conversation);
        final List<String> detached = new ArrayList<>();
        final var read = new ReadRows(conversation.markRead(upToUuid, detached), detached);
        if (!read.changed()) return read;
        if (conversation.tracksMucUnread()) {
            final List<String> uuids = new ArrayList<>(detached);
            for (Message message : read.resident()) uuids.add(message.getUuid());
            mDatabaseWriterExecutor.execute(() -> {
                databaseBackend.markMucMessagesRead(conversation, uuids);
                // Any older reader snapshot already queued must see the memory override.
                mDatabaseReaderExecutor.execute(() -> conversation.mucReadsPersisted(uuids));
            });
        } else {
            mDatabaseWriterExecutor.execute(() -> {
                for (Message message : read.resident()) databaseBackend.updateMessage(message, false);
            });
        }
        updateConversationUi();
        updateUnreadCountBadge();
        return read;
    }

    public synchronized void updateUnreadCountBadge() {
        int count = unreadCount();
        if (unreadCount != count) {
            Log.d(Config.LOGTAG, "update unread count to " + count);
            if (count > 0) {
                ShortcutBadger.applyCount(getApplicationContext(), count);
            } else {
                ShortcutBadger.removeCount(getApplicationContext());
            }
            unreadCount = count;
        }
    }

    public void sendReadMarker(final Conversation conversation, final String upToUuid) {
        final boolean isPrivateAndNonAnonymousMuc =
                conversation.getMode() == Conversation.MODE_MULTI
                        && conversation.isPrivateAndNonAnonymous();
        final List<Message> readMessages = this.markRead(conversation, upToUuid, true);
        if (readMessages.isEmpty()) {
            return;
        }
        final var account = conversation.getAccount();
        final var connection = account.getXmppConnection();
        updateConversationUi();
        final var last =
                Iterables.getLast(
                        Collections2.filter(
                                readMessages,
                                m ->
                                        !m.isPrivateMessage()
                                                && m.getStatus() == Message.STATUS_RECEIVED),
                        null);
        if (last == null) {
            return;
        }

        final boolean sendDisplayedMarker =
                confirmMessages()
                        && (last.trusted() || isPrivateAndNonAnonymousMuc)
                        && last.getRemoteMsgId() != null
                        && (last.markable || isPrivateAndNonAnonymousMuc);
        final boolean serverAssist =
                connection != null && connection.getFeatures().mdsServerAssist();

        final String stanzaId = last.getServerMsgId();

        if (sendDisplayedMarker && serverAssist) {
            final var mdsDisplayed = mIqGenerator.mdsDisplayed(stanzaId, conversation);
            final var packet = mMessageGenerator.confirm(last);
            packet.addChild(mdsDisplayed);
            if (!last.isPrivateMessage()) {
                packet.setTo(packet.getTo().asBareJid());
            }
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": server assisted " + packet);
            this.sendMessagePacket(account, packet);
        } else {
            publishMds(last);
            // read markers will be sent after MDS to flush the CSI stanza queue
            if (sendDisplayedMarker) {
                Log.d(
                        Config.LOGTAG,
                        conversation.getAccount().getJid().asBareJid()
                                + ": sending displayed marker to "
                                + last.getCounterpart().toString());
                final var packet = mMessageGenerator.confirm(last);
                this.sendMessagePacket(account, packet);
            }
        }
    }

    private void publishMds(@Nullable final Message message) {
        final String stanzaId = message == null ? null : message.getServerMsgId();
        if (Strings.isNullOrEmpty(stanzaId)) {
            return;
        }
        final Conversation conversation;
        final var conversational = message.getConversation();
        if (conversational instanceof Conversation c) {
            conversation = c;
        } else {
            return;
        }
        final var account = conversation.getAccount();
        final var connection = account.getXmppConnection();
        if (connection == null || !connection.getFeatures().mds()) {
            return;
        }
        final Jid itemId;
        if (message.isPrivateMessage()) {
            itemId = message.getCounterpart();
        } else {
            itemId = conversation.getJid().asBareJid();
        }
        Log.d(Config.LOGTAG, "publishing mds for " + itemId + "/" + stanzaId);
        publishMds(account, itemId, stanzaId, conversation);
    }

    private void publishMds(
            final Account account,
            final Jid itemId,
            final String stanzaId,
            final Conversation conversation) {
        final var item = mIqGenerator.mdsDisplayed(stanzaId, conversation);
        pushNodeAndEnforcePublishOptions(
                account,
                Namespace.MDS_DISPLAYED,
                item,
                itemId.toString(),
                PublishOptions.persistentWhitelistAccessMaxItems());
    }

    public boolean sendReactions(final Message message, final Collection<String> reactions) {
        if (message.getConversation() instanceof Conversation conversation) {
            final var isPrivateMessage = message.isPrivateMessage();
            final Jid reactTo;
            final boolean typeGroupChat;
            final String reactToId;
            final Collection<Reaction> combinedReactions;
            if (conversation.getMode() == Conversational.MODE_MULTI && !isPrivateMessage) {
                final var mucOptions = conversation.getMucOptions();
                if (!mucOptions.participating()) {
                    Log.d(Config.LOGTAG, "not participating in MUC");
                    return false;
                }
                final var self = mucOptions.getSelf();
                final String occupantId = self.getOccupantId();
                if (Strings.isNullOrEmpty(occupantId)) {
                    Log.d(Config.LOGTAG, "occupant id not found for reaction in MUC");
                    return false;
                }
                final var existingRaw =
                        ImmutableSet.copyOf(
                                Collections2.transform(message.getReactionsNew(), r -> r.reaction));
                final var reactionsAsExistingVariants =
                        ImmutableSet.copyOf(
                                Collections2.transform(
                                        reactions, r -> Emoticons.existingVariant(r, existingRaw)));
                if (!reactions.equals(reactionsAsExistingVariants)) {
                    Log.d(Config.LOGTAG, "modified reactions to existing variants");
                }
                reactToId = message.getServerMsgId();
                reactTo = conversation.getJid().asBareJid();
                typeGroupChat = true;
                combinedReactions =
                        Reaction.withOccupantId(
                                message.getReactionsNew(),
                                reactionsAsExistingVariants,
                                false,
                                self.getFullJid(),
                                conversation.getAccount().getJid(),
                                occupantId);
            } else {
                if (message.isCarbon() || message.getStatus() == Message.STATUS_RECEIVED) {
                    reactToId = message.getRemoteMsgId();
                } else {
                    reactToId = message.getUuid();
                }
                typeGroupChat = false;
                if (isPrivateMessage) {
                    reactTo = message.getCounterpart();
                } else {
                    reactTo = conversation.getJid().asBareJid();
                }
                combinedReactions =
                        Reaction.withFrom(
                                message.getReactionsNew(),
                                reactions,
                                false,
                                conversation.getAccount().getJid());
            }
            if (reactTo == null || Strings.isNullOrEmpty(reactToId)) {
                return false;
            }
            final var reactionMessage =
                    mMessageGenerator.reaction(reactTo, typeGroupChat, reactToId, reactions);
            sendMessagePacket(conversation.getAccount(), reactionMessage);
            message.setReactions(combinedReactions);
            final long __uiReaction = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.REACTION_PERSIST);
            try { updateMessage(message, false); }
            finally { UiPerformanceDiagnostics.end(__uiReaction); }
            return true;
        } else {
            return false;
        }
    }

    public MemorizingTrustManager getMemorizingTrustManager() {
        return this.mMemorizingTrustManager;
    }

    public void setMemorizingTrustManager(MemorizingTrustManager trustManager) {
        this.mMemorizingTrustManager = trustManager;
    }

    public void updateMemorizingTrustManager() {
        final MemorizingTrustManager trustManager;
        if (appSettings.isTrustSystemCAStore()) {
            trustManager = new MemorizingTrustManager(getApplicationContext());
        } else {
            trustManager = new MemorizingTrustManager(getApplicationContext(), null);
        }
        setMemorizingTrustManager(trustManager);
    }

    public void syncRosterToDisk(final Account account) {
        Runnable runnable = () -> databaseBackend.writeRoster(account.getRoster());
        mDatabaseWriterExecutor.execute(runnable);
    }

    public LruCache<String, Bitmap> getBitmapCache() {
        return this.mBitmapCache;
    }

    public static String bitmapCacheKey(
            final String accountUuid,
            final String messageUuid,
            final int size,
            final String variant) {
        if (accountUuid == null
                || messageUuid == null
                || size <= 0
                || variant == null
                || variant.isEmpty()) {
            throw new IllegalArgumentException("invalid bitmap cache identity");
        }
        return "message:" + accountUuid + ":" + messageUuid + ":" + size + ":" + variant;
    }

    public Bitmap getCachedMessageBitmap(
            final Message message, final int size, final String variant) {
        return mBitmapCache.get(
                bitmapCacheKey(
                        message.getConversation().getAccount().getUuid(),
                        message.getUuid(),
                        size,
                        variant));
    }

    public void cacheMessageBitmap(
            final Message message, final int size, final String variant, final Bitmap bitmap) {
        if (bitmap == null) {
            return;
        }
        mBitmapCache.put(
                bitmapCacheKey(
                        message.getConversation().getAccount().getUuid(),
                        message.getUuid(),
                        size,
                        variant),
                bitmap);
    }

    public LruCache<String, Drawable> getDrawableCache() {
        return this.mDrawableCache;
    }

    public Collection<String> getKnownHosts() {
        final Set<String> hosts = new HashSet<>();
        for (final Account account : getAccounts()) {
            hosts.add(account.getServer());
            for (final Contact contact : account.getRoster().getContacts()) {
                if (contact.showInRoster()) {
                    final String server = contact.getServer();
                    if (server != null) {
                        hosts.add(server);
                    }
                }
            }
        }
        if (Config.QUICKSY_DOMAIN != null) {
            hosts.remove(
                    Config.QUICKSY_DOMAIN
                            .toString()); // we only want to show this when we type a e164
            // number
        }
        if (Config.MAGIC_CREATE_DOMAIN != null) {
            hosts.add(Config.MAGIC_CREATE_DOMAIN);
        }
        return hosts;
    }

    public Collection<String> getKnownConferenceHosts() {
        final Set<String> mucServers = new HashSet<>();
        for (final Account account : accounts) {
            if (account.getXmppConnection() != null) {
                mucServers.addAll(account.getXmppConnection().getMucServers());
                for (final Bookmark bookmark : account.getBookmarks()) {
                    final Jid jid = bookmark.getJid();
                    final String s = jid == null ? null : jid.getDomain().toString();
                    if (s != null) {
                        mucServers.add(s);
                    }
                }
            }
        }
        return mucServers;
    }

    public void sendMessagePacket(
            final Account account,
            final im.conversations.android.xmpp.model.stanza.Message packet) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection != null) {
            connection.sendMessagePacket(packet);
        }
    }

    public void sendPresencePacket(
            final Account account,
            final im.conversations.android.xmpp.model.stanza.Presence packet) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection != null) {
            connection.sendPresencePacket(packet);
        }
    }

    public void sendCreateAccountWithCaptchaPacket(Account account, String id, Data data) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection == null) {
            return;
        }
        connection.sendCreateAccountWithCaptchaPacket(id, data);
    }

    public void sendIqPacket(final Account account, final Iq packet, final Consumer<Iq> callback) {
        sendIqPacket(account, packet, callback, null);
    }

    public void sendIqPacket(
            final Account account, final Iq packet, final Consumer<Iq> callback, Long timeout) {
        final XmppConnection connection = account.getXmppConnection();
        if (connection != null) {
            connection.sendIqPacket(packet, callback, timeout);
        } else if (callback != null) {
            callback.accept(Iq.TIMEOUT);
        }
    }

    public void sendPresence(final Account account) {
        sendPresence(account, checkListeners() && broadcastLastActivity());
    }

    private void sendPresence(final Account account, final boolean includeIdleTimestamp) {
        // Product presence is intentionally simple: connected accounts advertise Online, while
        // the user's free-form status message and optional XEP-0319 idle timestamp remain.
        final Presence.Status status = Presence.Status.ONLINE;
        account.setPresenceStatus(status);
        final var packet = mPresenceGenerator.selfPresence(account, status);
        if (mLastActivity > 0 && includeIdleTimestamp) {
            long since =
                    Math.min(mLastActivity, System.currentTimeMillis()); // don't send future dates
            packet.addChild("idle", Namespace.IDLE)
                    .setAttribute("since", AbstractGenerator.getTimestamp(since));
        }
        sendPresencePacket(account, packet);
    }

    private void deactivateGracePeriod() {
        for (Account account : getAccounts()) {
            account.deactivateGracePeriod();
        }
    }

    public void refreshAllPresences() {
        boolean includeIdleTimestamp = checkListeners() && broadcastLastActivity();
        for (Account account : getAccounts()) {
            if (account.isConnectionEnabled()) {
                sendPresence(account, includeIdleTimestamp);
            }
        }
    }

    private void refreshAllFcmTokens() {
        for (Account account : getAccounts()) {
            if (account.isOnlineAndConnected() && mPushManagementService.available(account)) {
                mPushManagementService.registerPushTokenOnServer(account);
            }
        }
    }

    private void sendOfflinePresence(final Account account) {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": sending offline presence");
        sendPresencePacket(account, mPresenceGenerator.sendOfflinePresence(account));
    }

    public MessageGenerator getMessageGenerator() {
        return this.mMessageGenerator;
    }

    public PresenceGenerator getPresenceGenerator() {
        return this.mPresenceGenerator;
    }

    public IqGenerator getIqGenerator() {
        return this.mIqGenerator;
    }

    public JingleConnectionManager getJingleConnectionManager() {
        return this.mJingleConnectionManager;
    }

    private boolean hasJingleRtpConnection(final Account account) {
        return this.mJingleConnectionManager.hasJingleRtpConnection(account);
    }

    public MessageArchiveService getMessageArchiveService() {
        return this.mMessageArchiveService;
    }

    public QuickConversationsService getQuickConversationsService() {
        return this.mQuickConversationsService;
    }

    public List<Contact> findContacts(Jid jid, String accountJid) {
        ArrayList<Contact> contacts = new ArrayList<>();
        for (Account account : getAccounts()) {
            if ((account.isEnabled() || accountJid != null)
                    && (accountJid == null
                            || accountJid.equals(account.getJid().asBareJid().toString()))) {
                Contact contact = account.getRoster().getContactFromContactList(jid);
                if (contact != null) {
                    contacts.add(contact);
                }
            }
        }
        return contacts;
    }

    public void remapMucPrivateMessageCounterpart(
            final Conversation parent,
            final Jid previousCounterpart,
            final Jid replacementCounterpart) {
        if (parent == null
                || previousCounterpart == null
                || replacementCounterpart == null
                || previousCounterpart.equals(replacementCounterpart)) {
            return;
        }
        final Conversation root =
                parent.getNextCounterpart() == null ? parent : parent.getParentConversation();
        if (root == null) {
            return;
        }
        boolean changed = false;
        synchronized (this.conversations) {
            for (final Conversation candidate : this.conversations) {
                if (candidate.getMode() != Conversation.MODE_MULTI
                        || candidate.getAccount() != root.getAccount()
                        || !candidate.getJid().asBareJid().equals(root.getJid().asBareJid())
                        || !previousCounterpart.equals(candidate.getNextCounterpart())) {
                    continue;
                }
                candidate.setNextCounterpart(replacementCounterpart);
                candidate.setParentConversation(root);
                updateConversation(candidate);
                changed = true;
            }
        }
        if (changed) {
            updateConversationUi();
        }
    }

    public Conversation findFirstMuc(Jid jid) {
        for (Conversation conversation : getConversations()) {
            if (conversation.getAccount().isEnabled()
                    && conversation.getJid().asBareJid().equals(jid.asBareJid())
                    && conversation.getNextCounterpart() == null
                    && conversation.getMode() == Conversation.MODE_MULTI) {
                return conversation;
            }
        }
        return null;
    }

    public NotificationService getNotificationService() {
        return this.mNotificationService;
    }

    public HttpConnectionManager getHttpConnectionManager() {
        return this.mHttpConnectionManager;
    }

    public void resendFailedMessages(final Message message, final boolean forceP2P) {
        if (routesOwnMucEdit(message) && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            secureTextSendExecutor.execute(() -> resendFailedMessages(message, forceP2P));
            return;
        }
        message.setTime(System.currentTimeMillis());
        markMessage(message, Message.STATUS_WAITING);
        this.sendMessage(message, true, false, forceP2P);
        if (message.getConversation() instanceof Conversation c) {
            c.sort();
        }
        updateConversationUi();
    }

    public interface OnLocalAccountDataCleared {
        void onComplete(boolean success);
    }

    /** Clears retained-account message data locally without issuing any server command. */
    public void clearLocalAccountData(
            final Account account, @Nullable final OnLocalAccountDataCleared callback) {
        final String accountUuid = account.getUuid();
        mDatabaseWriterExecutor.execute(
                () -> {
                    boolean success = false;
                    beginSecureContentAccountCleanup(account);
                    try {
                        if (findAccountByUuid(accountUuid) != account) {
                            throw new IllegalStateException("Account is no longer available");
                        }
                        runWithSecureContentAccountMutationsQuiesced(
                                () -> clearLocalAccountDataUnderCleanupGate(account, true));
                        success = true;
                    } catch (final Exception exception) {
                        // Fail closed: Message rows remain when secure retirement or cleanup fails.
                        Log.e(Config.LOGTAG, "unable to clear local account data", exception);
                    } finally {
                        endSecureContentAccountCleanup(account);
                    }
                    if (callback != null) {
                        callback.onComplete(success);
                    }
                });
    }

    /**
     * Crypto-first account data cleanup. Caller must hold both account cleanup gates for the full
     * operation so no HTTP/Jingle writer can repopulate protected state between retirement and DB
     * deletion.
     */
    private void clearLocalAccountDataUnderCleanupGate(
            final Account account, final boolean updateRetainedAccountState) throws Exception {
        final String accountUuid = account.getUuid();
        final LocalAccountDataSnapshot snapshot =
                databaseBackend.snapshotLocalAccountData(accountUuid);

        if (!(getApplication() instanceof Conversations)) {
            throw new IllegalStateException("Secure Content Store is unavailable");
        }
        final Conversations application = (Conversations) getApplication();
        final var store = application.getSecureContentStoreProvider().get();
        final SecureMessageRetirementBoundary retirement =
                new SecureMessageRetirementBoundary(getSecureMessagePayloadCoordinator(), store);
        retirement.retireAccount(accountUuid);

        for (final String path : snapshot.getLegacyMediaPaths()) {
            if (!fileBackend.deleteAppOwnedLegacyMedia(accountUuid, path)) {
                throw new IOException("Unable to delete app-owned legacy media");
            }
        }
        if (!fileBackend.deleteAccountPlaintextMedia(accountUuid)) {
            throw new IOException("Unable to delete account plaintext media");
        }
        if (!fileBackend.deleteAccountAvatarCache(account)) {
            throw new IOException("Unable to delete account avatar cache");
        }
        // Avatar bitmaps are not message media. Retire the in-memory view after their files.
        getBitmapCache().evictAll();

        final SecureMessageSearchCoordinator search =
                SecureMessageSearchRuntime.INSTANCE.create(databaseBackend);
        if (search == null) {
            throw new IllegalStateException("Secure search cleanup is unavailable");
        }
        search.deleteAccount(accountUuid);
        final SecureMessageTextRepository repository = secureMessageTextRepository;
        if (repository != null) {
            repository.invalidateAccount(accountUuid);
        }
        new AndroidSecureMessageMediaReadCache(this, store).clearAccount(accountUuid);
        for (final String messageUuid : snapshot.getMessageUuids()) {
            evictPreview(messageUuid);
        }

        databaseBackend.deleteLocalAccountMessageData(snapshot);

        if (!updateRetainedAccountState) {
            return;
        }
        final Map<String, LocalAccountDataSnapshot.ConversationClearMarker> markers =
                new HashMap<>();
        for (final LocalAccountDataSnapshot.ConversationClearMarker marker :
                snapshot.getConversations()) {
            markers.put(marker.getConversationUuid(), marker);
        }
        for (final Conversation conversation : getConversations()) {
            if (!accountUuid.equals(conversation.getAccount().getUuid())) {
                continue;
            }
            final LocalAccountDataSnapshot.ConversationClearMarker marker =
                    markers.get(conversation.getUuid());
            conversation.clearLocalMessageState();
            conversation.setHasMessagesLeftOnServer(false);
            if (marker != null) {
                conversation.setLastClearHistory(
                        marker.getClearTimestamp(), marker.getServerMessageId());
            }
            mNotificationService.clear(conversation);
        }
        updateConversationUi();
        updateUnreadCountBadge();
    }

    public void clearConversationHistory(final Conversation conversation) {
        final MamReference pendingClear;
        synchronized (conversation) {
            // Invalidate admitted archive work before clearing the resident timeline.
            if (isRootMucConversation(conversation)
                    && (conversation.countMessages() == 0 || conversation.hasUnresolvedMucClear())) {
                conversation.setUnresolvedMucClear(UUID.randomUUID().toString());
                pendingClear = conversation.getLastClearHistory();
            } else {
                if (conversation.countMessages() > 0) {
                    final Message latestMessage = conversation.getLatestMessage();
                    conversation.setLastClearHistory(latestMessage.getTimeSent() + 1000, latestMessage.getServerMsgId());
                } else {
                    conversation.setLastClearHistory(System.currentTimeMillis(), null);
                }
                pendingClear = null;
            }
        }
        conversation.clearMessages();
        conversation.setHasMessagesLeftOnServer(false); // avoid messages getting loaded through mam
        Runnable runnable =
                () -> {
                    if (pendingClear != null && !conversation.persistAttributes(databaseBackend::updateConversationForMam)) {
                        return;
                    }
                    if (!retireAndDeleteSecureConversationMessages(conversation)) {
                        return;
                    }
                    if (pendingClear == null) databaseBackend.updateConversation(conversation);
                    if (pendingClear != null && conversation.getAccount().getStatus() == Account.State.ONLINE) {
                        getMessageArchiveService().requestMucClearBoundary(conversation, boundary -> {
                            if (boundary > 0) mDatabaseWriterExecutor.execute(
                                    () -> resolveMucClearBoundary(conversation, pendingClear, boundary));
                        });
                    }
                };
        mDatabaseWriterExecutor.execute(runnable);
    }

    private void resolveMucClearBoundary(Conversation room, MamReference pending, long boundary) {
        final long confirmed = Math.max(pending.getTimestamp(), boundary);
        synchronized (room) {
            if (destroyed) return;
            final MamReference clear = room.getLastClearHistory();
            if (!room.hasUnresolvedMucClear() || !java.util.Objects.equals(clear.getReference(), pending.getReference())) return;
            room.setLastClearHistory(confirmed, null);
        }
        try {
            if (room.persistAttributes(write -> databaseBackend.updateConversationForMam(
                    write.requireAdmission(() -> !destroyed && isConfirmedMucClear(room, confirmed))))) return;
        } catch (RuntimeException failed) {
            Log.w(Config.LOGTAG, "Unable to persist MUC clear boundary");
        }
        synchronized (room) {
            if (isConfirmedMucClear(room, confirmed)) {
                room.setLastClearHistory(pending.getTimestamp(), pending.getReference());
            }
        }
    }

    private static boolean isConfirmedMucClear(Conversation room, long timestamp) {
        final MamReference clear = room.getLastClearHistory();
        return clear.getTimestamp() == timestamp && clear.getReference() == null;
    }

    public boolean sendBlockRequest(
            final Blockable blockable, final boolean reportSpam, final String serverMsgId) {
        if (blockable != null && blockable.getBlockedJid() != null) {
            final var account = blockable.getAccount();
            final Jid jid = blockable.getBlockedJid();
            this.sendIqPacket(
                    account,
                    getIqGenerator().generateSetBlockRequest(jid, reportSpam, serverMsgId),
                    (response) -> {
                        if (response.getType() == Iq.Type.RESULT) {
                            account.getBlocklist().add(jid);
                            updateBlocklistUi(OnUpdateBlocklist.Status.BLOCKED);
                        }
                    });
            if (blockable.getBlockedJid().isFullJid()) {
                return false;
            } else if (removeBlockedConversations(blockable.getAccount(), jid)) {
                updateConversationUi();
                return true;
            } else {
                return false;
            }
        } else {
            return false;
        }
    }

    public boolean removeBlockedConversations(final Account account, final Jid blockedJid) {
        boolean removed = false;
        synchronized (this.conversations) {
            boolean domainJid = blockedJid.getLocal() == null;
            for (Conversation conversation : this.conversations) {
                boolean jidMatches =
                        (domainJid
                                        && blockedJid
                                                .getDomain()
                                                .equals(conversation.getJid().getDomain()))
                                || blockedJid.equals(conversation.getJid().asBareJid());
                if (conversation.getAccount() == account
                        && conversation.getMode() == Conversation.MODE_SINGLE
                        && jidMatches) {
                    this.conversations.remove(conversation);
                    markRead(conversation);
                    conversation.setStatus(Conversation.STATUS_ARCHIVED);
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": archiving conversation "
                                    + conversation.getJid().asBareJid()
                                    + " because jid was blocked");
                    updateConversation(conversation);
                    removed = true;
                }
            }
        }
        return removed;
    }

    public void sendUnblockRequest(final Blockable blockable) {
        if (blockable != null && blockable.getJid() != null) {
            final var account = blockable.getAccount();
            final Jid jid = blockable.getBlockedJid();
            this.sendIqPacket(
                    account,
                    getIqGenerator().generateSetUnblockRequest(jid),
                    response -> {
                        if (response.getType() == Iq.Type.RESULT) {
                            account.getBlocklist().remove(jid);
                            updateBlocklistUi(OnUpdateBlocklist.Status.UNBLOCKED);
                        }
                    });
        }
    }

    public void publishDisplayName(final Account account) {
        String displayName = account.getDisplayName();
        final Iq request;
        if (TextUtils.isEmpty(displayName)) {
            request = mIqGenerator.deleteNode(Namespace.NICK);
        } else {
            request = mIqGenerator.publishNick(displayName);
        }
        mAvatarService.clear(account);
        sendIqPacket(
                account,
                request,
                (packet) -> {
                    if (packet.getType() == Iq.Type.ERROR) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": unable to modify nick name "
                                        + packet);
                    }
                });
    }

    public ServiceDiscoveryResult getCachedServiceDiscoveryResult(Pair<String, String> key) {
        ServiceDiscoveryResult result = discoCache.get(key);
        if (result != null) {
            return result;
        } else {
            if (key.first == null || key.second == null) return null;
            result = databaseBackend.findDiscoveryResult(key.first, key.second);
            if (result != null) {
                discoCache.put(key, result);
            }
            return result;
        }
    }

    public void fetchFromGateway(
            Account account, final Jid jid, final String input, final OnGatewayResult callback) {
        Iq request = new Iq(input == null ? Iq.Type.GET : Iq.Type.SET);
        request.setTo(jid);
        Element query = request.query("jabber:iq:gateway");
        if (input != null) {
            Element prompt = query.addChild("prompt");
            prompt.setContent(input);
        }
        sendIqPacket(
                account,
                request,
                (Iq packet) -> {
                    if (packet.getType() == Iq.Type.RESULT) {
                        callback.onGatewayResult(
                                packet.query().findChildContent(input == null ? "prompt" : "jid"),
                                null);
                    } else {
                        Element error = packet.findChild("error");
                        callback.onGatewayResult(
                                null, error == null ? null : error.findChildContent("text"));
                    }
                });
    }

    public void fetchCaps(final Account account, final Jid jid, final Presence presence) {
        fetchCaps(account, jid, presence, null);
    }

    public void fetchCaps(Account account, final Jid jid, final Presence presence, Runnable cb) {
        final Pair<String, String> key =
                presence == null ? null : new Pair<>(presence.getHash(), presence.getVer());
        final ServiceDiscoveryResult disco =
                key == null ? null : getCachedServiceDiscoveryResult(key);
        if (disco != null) {
            presence.setServiceDiscoveryResult(disco);
            final Contact contact = account.getRoster().getContact(jid);
            if (contact.refreshRtpCapability()) {
                syncRoster(account);
            }

            updateConversationUi(true);
        } else {
            final Iq request = new Iq(Iq.Type.GET);
            request.setTo(jid);
            final String node = presence == null ? null : presence.getNode();
            final String ver = presence == null ? null : presence.getVer();
            final Element query = request.query(Namespace.DISCO_INFO);
            if (node != null && ver != null) {
                query.setAttribute("node", node + "#" + ver);
            }
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": making disco request for "
                            + (key == null ? "" : key.second)
                            + " to "
                            + jid);
            sendIqPacket(
                    account,
                    request,
                    (response) -> {
                        if (response.getType() == Iq.Type.RESULT) {
                            final ServiceDiscoveryResult discoveryResult =
                                    new ServiceDiscoveryResult(response);
                            if (presence == null
                                    || presence.getVer() == null
                                    || presence.getVer().equals(discoveryResult.getVer())) {
                                databaseBackend.insertDiscoveryResult(discoveryResult);
                                injectServiceDiscoveryResult(
                                        account.getRoster(),
                                        presence == null ? null : presence.getHash(),
                                        presence == null ? null : presence.getVer(),
                                        jid.getResource(),
                                        discoveryResult);

                                updateConversationUi(true);
                                if (cb != null) cb.run();
                            } else {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": mismatch in caps for contact "
                                                + jid
                                                + " "
                                                + presence.getVer()
                                                + " vs "
                                                + discoveryResult.getVer());
                            }
                        } else {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": unable to fetch caps from "
                                            + jid);
                        }
                    });
        }
    }

    public void fetchCommands(Account account, final Jid jid, OnIqPacketReceived callback) {
        final Iq request = mIqGenerator.queryDiscoItems(jid, "http://jabber.org/protocol/commands");
        sendIqPacket(account, request, iq -> callback.onIqPacketReceived(iq), 5L);
    }

    private void injectServiceDiscoveryResult(
            Roster roster, String hash, String ver, String resource, ServiceDiscoveryResult disco) {
        boolean rosterNeedsSync = false;
        for (final Contact contact : roster.getContacts()) {
            boolean serviceDiscoverySet = false;
            Presence onePresence = contact.getPresences().get(resource == null ? "" : resource);
            if (onePresence != null) {
                onePresence.setServiceDiscoveryResult(disco);
                serviceDiscoverySet = true;
            } else if (resource == null && hash == null && ver == null) {
                Presence p = new Presence(Presence.Status.OFFLINE, null, null, null, "");
                p.setServiceDiscoveryResult(disco);
                contact.updatePresence("", p);
                serviceDiscoverySet = true;
            }
            if (hash != null && ver != null) {
                for (final Presence presence : contact.getPresences().getPresences()) {
                    if (hash.equals(presence.getHash()) && ver.equals(presence.getVer())) {
                        presence.setServiceDiscoveryResult(disco);
                        serviceDiscoverySet = true;
                    }
                }
            }
            if (serviceDiscoverySet) {
                rosterNeedsSync |= contact.refreshRtpCapability();
            }
        }
        if (rosterNeedsSync) {
            syncRoster(roster.getAccount());
        }
    }

    public void fetchMamPreferences(final Account account, final OnMamPreferencesFetched callback) {
        final MessageArchiveService.Version version = MessageArchiveService.Version.get(account);
        final Iq request = new Iq(Iq.Type.GET);
        request.addChild("prefs", version.namespace);
        sendIqPacket(
                account,
                request,
                (packet) -> {
                    final Element prefs = packet.findChild("prefs", version.namespace);
                    if (packet.getType() == Iq.Type.RESULT && prefs != null) {
                        callback.onPreferencesFetched(prefs);
                    } else {
                        callback.onPreferencesFetchFailed();
                    }
                });
    }

    public PushManagementService getPushManagementService() {
        return mPushManagementService;
    }

    public void changeStatus(Account account, PresenceTemplate template, String signature) {
        if (!template.getStatusMessage().isEmpty()) {
            databaseBackend.insertPresenceTemplate(template);
        }
        account.clearLegacyEncryptionSignature();
        account.setPresenceStatus(template.getStatus());
        account.setPresenceStatusMessage(template.getStatusMessage());
        databaseBackend.updateAccount(account);
        sendPresence(account);
    }

    public List<PresenceTemplate> getPresenceTemplates(Account account) {
        List<PresenceTemplate> templates = databaseBackend.getPresenceTemplates();
        for (PresenceTemplate template : account.getSelfContact().getPresences().asTemplates()) {
            if (!templates.contains(template)) {
                templates.add(0, template);
            }
        }
        return templates;
    }

    public void saveConversationAsBookmark(final Conversation conversation, final String name) {
        final Account account = conversation.getAccount();
        final Bookmark bookmark = new Bookmark(account, conversation.getJid().asBareJid());
        final String nick = conversation.getJid().getResource();
        if (nick != null && !nick.isEmpty() && !nick.equals(MucOptions.defaultNick(account))) {
            bookmark.setNick(nick);
        }
        if (!TextUtils.isEmpty(name)) {
            bookmark.setBookmarkName(name);
        }
        bookmark.setAutojoin(true);
        createBookmark(account, bookmark);
        bookmark.setConversation(conversation);
    }

    public boolean verifyFingerprints(Contact contact, List<XmppUri.Fingerprint> fingerprints) {
        boolean needsRosterWrite = false;
        boolean performedVerification = false;
        final AxolotlService axolotlService = contact.getAccount().getAxolotlService();
        for (XmppUri.Fingerprint fp : fingerprints) {
            if (fp.type == XmppUri.FingerprintType.OTR) {
                performedVerification |= contact.addOtrFingerprint(fp.fingerprint);
                needsRosterWrite |= performedVerification;
            } else if (fp.type == XmppUri.FingerprintType.OMEMO) {
                String fingerprint = "05" + fp.fingerprint.replaceAll("\\s", "");
                FingerprintStatus fingerprintStatus =
                        axolotlService.getFingerprintTrust(fingerprint);
                if (fingerprintStatus != null) {
                    if (!fingerprintStatus.isVerified()) {
                        performedVerification = true;
                        axolotlService.setFingerprintTrust(
                                fingerprint, fingerprintStatus.toVerified());
                    }
                } else {
                    axolotlService.preVerifyFingerprint(contact, fingerprint);
                }
            }
        }

        if (needsRosterWrite) {
            syncRosterToDisk(contact.getAccount());
        }

        return performedVerification;
    }

    public boolean verifyFingerprints(Account account, List<XmppUri.Fingerprint> fingerprints) {
        final AxolotlService axolotlService = account.getAxolotlService();
        boolean verifiedSomething = false;
        for (XmppUri.Fingerprint fp : fingerprints) {
            if (fp.type == XmppUri.FingerprintType.OMEMO) {
                String fingerprint = "05" + fp.fingerprint.replaceAll("\\s", "");
                Log.d(Config.LOGTAG, "trying to verify own fp=" + fingerprint);
                FingerprintStatus fingerprintStatus =
                        axolotlService.getFingerprintTrust(fingerprint);
                if (fingerprintStatus != null) {
                    if (!fingerprintStatus.isVerified()) {
                        axolotlService.setFingerprintTrust(
                                fingerprint, fingerprintStatus.toVerified());
                        verifiedSomething = true;
                    }
                } else {
                    axolotlService.preVerifyFingerprint(account, fingerprint);
                    verifiedSomething = true;
                }
            }
        }
        return verifiedSomething;
    }

    public boolean blindTrustBeforeVerification() {
        return getBooleanPreference(AppSettings.BLIND_TRUST_BEFORE_VERIFICATION, R.bool.btbv);
    }

    public ShortcutService getShortcutService() {
        return mShortcutService;
    }

    public void pushMamPreferences(Account account, Element prefs) {
        final Iq set = new Iq(Iq.Type.SET);
        set.addChild(prefs);
        sendIqPacket(account, set, null);
    }

    public void evictPreview(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return;
        }
        boolean removed = mBitmapCache.remove(uuid) != null;
        final String messageMarker = ":" + uuid + ":";
        for (final String key : new ArrayList<>(mBitmapCache.snapshot().keySet())) {
            if (key.contains(messageMarker) && mBitmapCache.remove(key) != null) {
                removed = true;
            }
        }
        if (removed) {
            Log.d(Config.LOGTAG, "deleted cached preview variants");
        }
    }

    public interface OnMamPreferencesFetched {
        void onPreferencesFetched(Element prefs);

        void onPreferencesFetchFailed();
    }

    public interface OnAccountCreated {
        void onAccountCreated(Account account);

        void informUser(int r);
    }

    public interface JumpToMessageListener {
        void onSuccess();

        void onNotFound();
    }

    public interface OnMoreMessagesLoaded {
        void onMoreMessagesLoaded(int count, Conversation conversation);

        // terminal describes callback ownership, not archive exhaustion or query success.
        // Keep the two-argument method abstract so existing implementations/lambdas still work.
        default void onMoreMessagesLoaded(int count, Conversation conversation, boolean terminal) {
            onMoreMessagesLoaded(count, conversation);
        }

        default void onHistoryActionResult(HistoryActionResult result, Conversation conversation) {}
    }

    public interface OnAccountPasswordChanged {
        void onPasswordChangeSucceeded();

        void onPasswordChangeFailed();
    }

    public interface OnRoomDestroy {
        void onRoomDestroySucceeded();

        void onRoomDestroyFailed();
    }

    public interface OnAffiliationChanged {
        void onAffiliationChangedSuccessful(Jid jid);

        void onAffiliationChangeFailed(Jid jid, int resId);
    }

    public interface OnConversationUpdate {
        default void onConversationUpdate() {
            onConversationUpdate(false);
        }

        default void onConversationUpdate(boolean newCaps) {
            onConversationUpdate();
        }
    }

    public interface OnJingleRtpConnectionUpdate {
        void onJingleRtpConnectionUpdate(
                final Account account,
                final Jid with,
                final String sessionId,
                final RtpEndUserState state);

        void onAudioDeviceChanged(
                CallIntegration.AudioDevice selectedAudioDevice,
                Set<CallIntegration.AudioDevice> availableAudioDevices);
    }

    public interface OnAccountUpdate {
        void onAccountUpdate();
    }

    public interface OnCaptchaRequested {
        void onCaptchaRequested(Account account, String id, Data data, Bitmap captcha);
    }

    public interface OnRosterUpdate {
        void onRosterUpdate();
    }

    public interface OnMucRosterUpdate {
        void onMucRosterUpdate();
    }

    public interface OnConferenceConfigurationFetched {
        void onConferenceConfigurationFetched(Conversation conversation);

        void onFetchFailed(Conversation conversation, String errorCondition);
    }

    public interface OnConferenceJoined {
        void onConferenceJoined(Conversation conversation);
    }

    public interface OnConfigurationPushed {
        void onPushSucceeded();

        void onPushFailed();
    }

    public interface OnShowErrorToast {
        void onShowErrorToast(int resId);
    }

    public class XmppConnectionBinder extends Binder {
        public XmppConnectionService getService() {
            return XmppConnectionService.this;
        }
    }

    private class InternalEventReceiver extends BroadcastReceiver {

        @Override
        public void onReceive(final Context context, final Intent intent) {
            onStartCommand(intent, 0, 0);
        }
    }

    private class RestrictedEventReceiver extends BroadcastReceiver {

        private final Collection<String> allowedActions;

        private RestrictedEventReceiver(final Collection<String> allowedActions) {
            this.allowedActions = allowedActions;
        }

        @Override
        public void onReceive(final Context context, final Intent intent) {
            final String action = intent == null ? null : intent.getAction();
            if (allowedActions.contains(action)) {
                onStartCommand(intent, 0, 0);
            } else {
                Log.e(Config.LOGTAG, "restricting broadcast of event " + action);
            }
        }
    }

    public static class OngoingCall {
        public final AbstractJingleConnection.Id id;
        public final Set<Media> media;
        public final boolean reconnecting;

        public OngoingCall(
                AbstractJingleConnection.Id id, Set<Media> media, final boolean reconnecting) {
            this.id = id;
            this.media = media;
            this.reconnecting = reconnecting;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            OngoingCall that = (OngoingCall) o;
            return reconnecting == that.reconnecting
                    && Objects.equal(id, that.id)
                    && Objects.equal(media, that.media);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(id, media, reconnecting);
        }
    }

    public static void toggleForegroundService(final XmppConnectionService service) {
        if (service == null) {
            return;
        }
        service.toggleForegroundService();
    }

    public static void toggleForegroundService(final ConversationsActivity activity) {
        if (activity == null) {
            return;
        }
        toggleForegroundService(activity.xmppConnectionService);
    }
}
