package eu.siacs.conversations.entities;

import eu.siacs.conversations.services.ContentPersistenceDiagnostics;
import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;

import static eu.siacs.conversations.entities.Bookmark.printableValue;

import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.database.DataSetObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Build;
import android.telephony.PhoneNumberUtils;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.util.Linkify;
import android.util.DisplayMetrics;
import android.util.Pair;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebMessage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.GridLayout;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.databinding.DataBindingUtil;
import androidx.databinding.ViewDataBinding;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager.widget.PagerAdapter;
import androidx.viewpager.widget.ViewPager;

import com.bumptech.glide.Glide;
import com.caverock.androidsvg.SVG;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.tabs.TabLayout;
import com.google.android.material.textfield.TextInputLayout;
import com.google.common.base.Optional;
import com.google.common.base.Strings;
import com.google.common.collect.ComparisonChain;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.security.interfaces.DSAPublicKey;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.crypto.OmemoSetting;
import eu.siacs.conversations.databinding.CommandButtonGridFieldBinding;
import eu.siacs.conversations.databinding.CommandCheckboxFieldBinding;
import eu.siacs.conversations.databinding.CommandItemCardBinding;
import eu.siacs.conversations.databinding.CommandNoteBinding;
import eu.siacs.conversations.databinding.CommandPageBinding;
import eu.siacs.conversations.databinding.CommandProgressBarBinding;
import eu.siacs.conversations.databinding.CommandRadioEditFieldBinding;
import eu.siacs.conversations.databinding.CommandResultCellBinding;
import eu.siacs.conversations.databinding.CommandResultFieldBinding;
import eu.siacs.conversations.databinding.CommandSearchListFieldBinding;
import eu.siacs.conversations.databinding.CommandSpinnerFieldBinding;
import eu.siacs.conversations.databinding.CommandTextFieldBinding;
import eu.siacs.conversations.databinding.CommandUnknownBinding;
import eu.siacs.conversations.databinding.CommandWebviewBinding;
import eu.siacs.conversations.databinding.DialogQuickeditBinding;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.persistance.FilePathInfo;
import eu.siacs.conversations.services.AvatarService;
import eu.siacs.conversations.services.QuickConversationsService;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.UriHandlerActivity;
import eu.siacs.conversations.ui.text.FixedURLSpan;
import eu.siacs.conversations.ui.util.ShareUtil;
import eu.siacs.conversations.ui.util.SoftKeyboardUtils;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.utils.JidHelper;
import eu.siacs.conversations.utils.MessageUtils;
import eu.siacs.conversations.utils.PhoneNumberUtilWrapper;
import eu.siacs.conversations.utils.UIHelper;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.chatstate.ChatState;
import eu.siacs.conversations.xmpp.forms.Data;
import eu.siacs.conversations.xmpp.forms.Option;
import eu.siacs.conversations.xmpp.mam.MamReference;
import im.conversations.android.xmpp.model.stanza.Iq;
import io.michaelrocks.libphonenumber.android.NumberParseException;
import me.saket.bettermovementmethod.BetterLinkMovementMethod;

import net.java.otr4j.OtrException;
import net.java.otr4j.crypto.OtrCryptoException;
import net.java.otr4j.session.SessionID;
import net.java.otr4j.session.SessionImpl;
import net.java.otr4j.session.SessionStatus;

public class Conversation extends AbstractEntity
        implements Blockable, Comparable<Conversation>, Conversational, AvatarService.Avatarable {
    public static final String TABLENAME = "conversations";

    public static final int STATUS_AVAILABLE = 0;
    public static final int STATUS_ARCHIVED = 1;

    public static final String NAME = "name";
    public static final String ACCOUNT = "accountUuid";
    public static final String CONTACT = "contactUuid";
    public static final String CONTACTJID = "contactJid";
    public static final String STATUS = "status";
    public static final String CREATED = "created";
    public static final String MODE = "mode";
    public static final String ATTRIBUTES = "attributes";
    public static final String NEXT_COUNTERPART = "next_counterpart";

    public static final String ATTRIBUTE_MUTED_TILL = "muted_till";

    public static final String ATTRIBUTE_NOTIFICATIONS_THROTTLING_PERIOD = "notifications_throlttling_period";
    public static final String ATTRIBUTE_ALWAYS_NOTIFY = "always_notify";
    public static final String ATTRIBUTE_LAST_CLEAR_HISTORY = "last_clear_history";
    public static final String ATTRIBUTE_FORMERLY_PRIVATE_NON_ANONYMOUS =
            "formerly_private_non_anonymous";
    public static final String ATTRIBUTE_PINNED_ON_TOP = "pinned_on_top";
    public static final String ATTRIBUTE_MUC_EXPLICITLY_LEFT = "muc_explicitly_left";
    private static final String ATTRIBUTE_MUC_RECOVERY_ANCHOR = "muc_recovery_anchor";
    private static final String ATTRIBUTE_MUC_MANUAL_PAGE = "muc_manual_page";
    private static final String ATTRIBUTE_MUC_DEFERRED_HISTORY = "muc_deferred_history";
    private static final String ATTRIBUTE_MUC_ARCHIVE_COVERAGE = "muc_archive_coverage";
    private static final String ATTRIBUTE_MUC_RECONNECT_GAP = "muc_reconnect_gap";
    static final String ATTRIBUTE_MUC_PASSWORD = "muc_password";
    private static final String ATTRIBUTE_MUC_IGNORED_OCCUPANTS = "muc_ignored_occupants";
    static final String ATTRIBUTE_MEMBERS_ONLY = "members_only";
    static final String ATTRIBUTE_MODERATED = "moderated";
    static final String ATTRIBUTE_NON_ANONYMOUS = "non_anonymous";
    private static final String ATTRIBUTE_NEXT_MESSAGE_TIMESTAMP = "next_message_timestamp";
    private static final String ATTRIBUTE_CRYPTO_TARGETS = "crypto_targets";
    private static final String ATTRIBUTE_NEXT_ENCRYPTION = "next_encryption";
    public static final String ATTRIBUTE_CORRECTING_MESSAGE = "correcting_message";
    protected final ArrayList<Message> messages = new ArrayList<>();
    protected final ArrayList<Message> historyPartMessages = new ArrayList<>();
    public AtomicBoolean messagesLoaded = new AtomicBoolean(true);
    public AtomicBoolean historyPartLoadedForward = new AtomicBoolean(true);
    private final AtomicLong timelineRevision = new AtomicLong();
    protected Account account = null;
    private String draftMessage;
    private volatile Draft protectedDraft;
    private final String name;
    private final String contactUuid;
    private final String accountUuid;
    private Jid contactJid;
    private int status;
    private final long created;
    private int mode;
    // Published trees are privately owned. Writers replace the root and never mutate its children.
    private volatile JSONObject attributes;
    private final Object attributesLock = new Object();
    private final Object persistenceLock = new Object();
    // A blank composer may delete an existing record only after a successful read or edit.
    private boolean draftReadUnavailable = true;
    private final Object draftLock = new Object();
    // Last local COW root acknowledged by a row writer; owned by persistenceLock.
    private JSONObject persistedAttributes;
    private Jid nextCounterpart;
    private boolean hasPermanentCounterpart;
    private transient SessionImpl otrSession;
    private transient String otrFingerprint = null;
    private Smp mSmp = new Smp();
    private transient volatile MucOptions mucOptions = null;
    private byte[] symmetricKey;
    private boolean messagesLeftOnServer = true;
    private ChatState mOutgoingChatState = Config.DEFAULT_CHAT_STATE;
    private ChatState mIncomingChatState = Config.DEFAULT_CHAT_STATE;
    private String mLastReceivedOtrMessageId = null;
    private volatile MamReference mFirstMamReference = new MamReference(0);
    private String displayState = null;
    protected Message replyTo = null;
    protected int mCurrentTab = -1;
    protected ConversationPagerAdapter pagerAdapter = new ConversationPagerAdapter();

    private WeakReference<Conversation> parentConversation = null;

    public Conversation(
            final String name, final Account account, final Jid contactJid, final int mode, Jid nextCounterpart) {
        this(
                java.util.UUID.randomUUID().toString(),
                name,
                null,
                account.getUuid(),
                contactJid,
                System.currentTimeMillis(),
                STATUS_AVAILABLE,
                mode,
                "", nextCounterpart);
        this.account = account;
    }

    public Conversation(
            final String uuid,
            final String name,
            final String contactUuid,
            final String accountUuid,
            final Jid contactJid,
            final long created,
            final int status,
            final int mode,
            final String attributes,
            Jid nextCounterpart
    ) {
        this.uuid = uuid;
        this.name = name;
        this.contactUuid = contactUuid;
        this.accountUuid = accountUuid;
        this.contactJid = contactJid;
        this.created = created;
        this.status = status;
        this.mode = mode;
        this.attributes = parseAttributes(attributes);
        this.persistedAttributes = this.attributes;

        this.nextCounterpart = nextCounterpart;
        if (nextCounterpart != null) {
            hasPermanentCounterpart = true;
        }
    }

    private static JSONObject parseAttributes(final String attributes) {
        if (Strings.isNullOrEmpty(attributes)) {
            return new JSONObject();
        } else {
            try {
                return new JSONObject(attributes);
            } catch (final JSONException e) {
                return new JSONObject();
            }
        }
    }

    public String getContactUuid() {
        return contactUuid;
    }

    public JSONObject getAttributes() {
        return parseAttributes(serializeAttributes(attributes));
    }

    public Object getDraftLock() {
        return draftLock;
    }

    public Object getAttributesLock() {
        return attributesLock;
    }

    private static String serializeAttributes(JSONObject snapshot) {
        final long span = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_SERIALIZE);
        try {
            return snapshot.toString();
        } finally {
            UiPerformanceDiagnostics.end(span);
        }
    }

    // The caller holds attributesLock. Child objects are shared only between read-only versions.
    private void replaceAttribute(String key, Object value) throws JSONException {
        final long span = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_SNAPSHOT_PUBLISH);
        try {
            JSONObject next = new JSONObject();
            for (java.util.Iterator<String> keys = attributes.keys(); keys.hasNext();) {
                String existing = keys.next();
                next.put(existing, attributes.get(existing));
            }
            if (value == null) next.remove(key);
            else next.put(key, value);
            attributes = next;
        } finally {
            UiPerformanceDiagnostics.end(span);
        }
    }

    public static Conversation fromCursor(final Cursor cursor) {
        String counterpart = cursor.getString(cursor.getColumnIndex(NEXT_COUNTERPART));
        return new Conversation(
                cursor.getString(cursor.getColumnIndexOrThrow(UUID)),
                cursor.getString(cursor.getColumnIndexOrThrow(NAME)),
                cursor.getString(cursor.getColumnIndexOrThrow(CONTACT)),
                cursor.getString(cursor.getColumnIndexOrThrow(ACCOUNT)),
                Jid.ofOrInvalid(cursor.getString(cursor.getColumnIndexOrThrow(CONTACTJID))),
                cursor.getLong(cursor.getColumnIndexOrThrow(CREATED)),
                cursor.getInt(cursor.getColumnIndexOrThrow(STATUS)),
                cursor.getInt(cursor.getColumnIndexOrThrow(MODE)),
                cursor.getString(cursor.getColumnIndexOrThrow(ATTRIBUTES)),
                counterpart == null ? null : Jid.ofOrInvalid(counterpart)
                 );
    }

    public static Message getLatestMarkableMessage(
            final List<Message> messages, boolean isPrivateAndNonAnonymousMuc) {
        for (int i = messages.size() - 1; i >= 0; --i) {
            final Message message = messages.get(i);
            if (message.getStatus() <= Message.STATUS_RECEIVED
                    && (message.markable || isPrivateAndNonAnonymousMuc)
                    && !message.isPrivateMessage()) {
                return message;
            }
        }
        return null;
    }

    private static boolean suitableForOmemoByDefault(final Conversation conversation) {
        if (conversation.getContact().isOwnServer()) {
            return false;
        }
        return conversation.isSingleOrPrivateAndNonAnonymous()
                || conversation.getBooleanAttribute(
                        ATTRIBUTE_FORMERLY_PRIVATE_NON_ANONYMOUS, false);
    }

    public boolean hasMessagesLeftOnServer() {
        return messagesLeftOnServer;
    }

    public void setHasMessagesLeftOnServer(boolean value) {
        if (this.messagesLeftOnServer != value) {
            markTimelineChanged();
        }
        this.messagesLeftOnServer = value;
    }

    /**
     * Generation for changes that affect the rendered message timeline. Draft and composer state
     * deliberately do not participate in this counter.
     */
    public long getTimelineRevision() {
        return timelineRevision.get();
    }

    public void markTimelineChanged() {
        timelineRevision.incrementAndGet();
    }

    public Message getFirstUnreadMessage() {
        Message first = null;
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            for (int i = messages.size() - 1; i >= 0; --i) {
                if (messages.get(i).isRead()) {
                    return first;
                } else {
                    first = messages.get(i);
                }
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        return first;
    }

    public String findMostRecentRemoteDisplayableId() {
        final boolean multi = mode == Conversation.MODE_MULTI;
        synchronized (this.messages) {
            for (final Message message : Lists.reverse(this.messages)) {
                if (message.getStatus() == Message.STATUS_RECEIVED) {
                    final String serverMsgId = message.getServerMsgId();
                    if (serverMsgId != null && multi) {
                        return serverMsgId;
                    }
                    return message.getRemoteMsgId();
                }
            }
        }
        return null;
    }

    public int countFailedDeliveries() {
        int count = 0;
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (message.getStatus() == Message.STATUS_SEND_FAILED) {
                    ++count;
                }
            }
        }
        return count;
    }

    public Message getLastEditableMessage() {
        synchronized (this.messages) {
            for (final Message message : Lists.reverse(this.messages)) {
                if (message.isEditable()) {
                    if (message.isGeoUri() || message.getType() != Message.TYPE_TEXT) {
                        return null;
                    }
                    return message;
                }
            }
        }
        return null;
    }

    public Conversation getParentConversation() {
        if (parentConversation == null) {
            return null;
        }

        return parentConversation.get();
    }

    public void setParentConversation(Conversation c) {
        this.parentConversation = new WeakReference<>(c);
    }

    public Message findUnsentMessageWithUuid(String uuid) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                final int s = message.getStatus();
                if ((s == Message.STATUS_UNSEND || s == Message.STATUS_WAITING)
                        && message.getUuid().equals(uuid)) {
                    return message;
                }
            }
        }
        return null;
    }

    public void findWaitingMessages(OnMessageFound onMessageFound) {
        final ArrayList<Message> results = new ArrayList<>();
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (message.getStatus() == Message.STATUS_WAITING) {
                    results.add(message);
                }
            }
        }
        for (Message result : results) {
            onMessageFound.onMessageFound(result);
        }
    }

    public void findUnreadMessagesAndCalls(OnMessageFound onMessageFound) {
        final ArrayList<Message> results = new ArrayList<>();
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (message.isRead()) {
                    continue;
                }
                results.add(message);
            }
        }
        for (final Message result : results) {
            onMessageFound.onMessageFound(result);
        }
    }

    public Message findMessageWithFileAndUuid(final String uuid) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                final Transferable transferable = message.getTransferable();
                final boolean unInitiatedButKnownSize =
                        MessageUtils.unInitiatedButKnownSize(message);
                if (message.getUuid().equals(uuid)
                        && message.getEncryption() != Message.ENCRYPTION_PGP
                        && (message.isFileOrImage()
                                || message.treatAsDownloadable()
                                || unInitiatedButKnownSize
                                || (transferable != null
                                        && transferable.getStatus()
                                                != Transferable.STATUS_UPLOADING))) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithUuid(final String uuid) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (message.getUuid().equals(uuid)) {
                    return message;
                }
            }
        }
        return null;
    }

    @Nullable
    public Message findResidentMessageWithUuid(final String uuid) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (uuid.equals(message.getUuid())) {
                    return message;
                }
            }
            for (final Message message : this.historyPartMessages) {
                if (uuid.equals(message.getUuid())) {
                    return message;
                }
            }
        }
        return null;
    }

    public boolean markAsDeleted(final List<String> uuids) {
        boolean deleted = false;
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (uuids.contains(message.getUuid()) && !message.isDeleted()) {
                    message.setDeleted(true);
                    deleted = true;
                }
            }
        }
        if (deleted) {
            markTimelineChanged();
        }
        return deleted;
    }

    public boolean markAsChanged(final List<FilePathInfo> files) {
        boolean changed = false;
        synchronized (this.messages) {
            for (Message message : this.messages) {
                for (final FilePathInfo file : files)
                    if (file.uuid.toString().equals(message.getUuid())) {
                        if (message.isDeleted() != file.deleted) {
                            message.setDeleted(file.deleted);
                            changed = true;
                        }
                    }
            }
        }
        if (changed) {
            markTimelineChanged();
        }
        return changed;
    }

    public void deleteLocally(Message message) {
        final boolean removed;
        synchronized (this.messages) {
            final boolean detached = detachedMucUnread.remove(message.getUuid()) != null;
            removed = this.messages.remove(message) || detached;
        }
        if (removed) {
            markTimelineChanged();
        }
    }

    /**
     * Remove an XEP-0425 moderated target from presentation while retaining its durable tombstone.
     *
     * <p>The database row and moderation marker remain available for deduplication, reply
     * resolution and late MAM replay suppression. Only the visible timeline entry disappears.
     */
    public boolean removeModeratedMessageFromTimeline(final Message message) {
        if (message == null || !message.isModerated()) {
            return false;
        }
        final boolean removed;
        synchronized (this.messages) {
            final boolean removedTimeline = this.messages.remove(message);
            final boolean removedHistory = this.historyPartMessages.remove(message);
            if (this.replyTo == message) {
                this.replyTo = null;
            }
            removed = (detachedMucUnread.remove(message.getUuid()) != null) || removedTimeline || removedHistory;
        }
        if (removed) {
            markTimelineChanged();
        }
        return removed;
    }

    /**
     * Hide an author-retracted message while retaining its durable
     * identity for replay suppression and deduplication.
     */
    public boolean removeRetractedMessageFromTimeline(final Message message) {
        if (message == null || !message.isRetracted()) {
            return false;
        }
        final boolean removed;
        synchronized (this.messages) {
            final boolean timeline = this.messages.remove(message);
            final boolean history = this.historyPartMessages.remove(message);
            if (this.replyTo == message) {
                this.replyTo = null;
            }
            removed = (detachedMucUnread.remove(message.getUuid()) != null) || timeline || history;
        }
        if (removed) {
            markTimelineChanged();
        }
        return removed;
    }

    public void clearMessages() {
        final boolean changed;
        synchronized (this.messages) {
            changed = !this.messages.isEmpty() || !detachedMucUnread.isEmpty();
            detachedMucUnread.clear();
            mucReadDuringLoad.clear();
            this.messages.clear();
        }
        if (changed) {
            markTimelineChanged();
        }
    }

    /** Clears only resident message state after durable account-local cleanup succeeds. */
    public void clearLocalMessageState() {
        final boolean changed;
        synchronized (this.messages) {
            changed = !this.messages.isEmpty() || !this.historyPartMessages.isEmpty() || !detachedMucUnread.isEmpty();
            detachedMucUnread.clear();
            mucReadDuringLoad.clear();
            for (final Message message : this.messages) {
                message.clearVerifiedProtectedBody();
            }
            for (final Message message : this.historyPartMessages) {
                message.clearVerifiedProtectedBody();
            }
            this.messages.clear();
            this.historyPartMessages.clear();
            this.replyTo = null;
            setCorrectingMessage(null);
        }
        if (changed) {
            markTimelineChanged();
        }
    }

    public boolean setIncomingChatState(ChatState state) {
        if (this.mIncomingChatState == state) {
            return false;
        }
        this.mIncomingChatState = state;
        return true;
    }

    public ChatState getIncomingChatState() {
        return this.mIncomingChatState;
    }

    public boolean setOutgoingChatState(ChatState state) {
        if (mode == MODE_SINGLE && !getContact().isSelf()
                || (isPrivateAndNonAnonymous() && getNextCounterpart() == null)) {
            if (this.mOutgoingChatState != state) {
                this.mOutgoingChatState = state;
                return true;
            }
        }
        return false;
    }

    public ChatState getOutgoingChatState() {
        return this.mOutgoingChatState;
    }

    public void trim() {
        synchronized (this.messages) {
            final int size = messages.size();
            final int maxsize = Config.PAGE_SIZE * Config.MAX_NUM_PAGES;
            if (size > maxsize) {
                List<Message> discards = this.messages.subList(0, size - maxsize);
                if (tracksMucUnread()) {
                    for (Message message : discards) {
                        if (countsAsMucUnread(message)) detachedMucUnread.put(message.getUuid(), message.getTimeSent());
                    }
                }
                discards.clear();
                untieMessages();
                markTimelineChanged();
            }
        }
    }

    public void findUnsentMessagesWithEncryption(int encryptionType, OnMessageFound onMessageFound) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if ((message.getStatus() == Message.STATUS_UNSEND || message.getStatus() == Message.STATUS_WAITING)
                        && (message.getEncryption() == encryptionType)) {
                    onMessageFound.onMessageFound(message);
                }
            }
        }
    }

    public void findUnsentTextMessages(OnMessageFound onMessageFound) {
        final ArrayList<Message> results = new ArrayList<>();
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if ((message.getType() == Message.TYPE_TEXT || message.hasFileOnRemoteHost())
                        && message.getStatus() == Message.STATUS_UNSEND) {
                    results.add(message);
                }
            }
        }
        for (Message result : results) {
            onMessageFound.onMessageFound(result);
        }
    }

    public Message findSentMessageWithUuidOrRemoteId(String id) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (id.equals(message.getUuid())
                        || (message.getStatus() >= Message.STATUS_SEND
                                && id.equals(message.getRemoteMsgId()))) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithUuidOrRemoteId(final String id) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (id.equals(message.getUuid()) || id.equals(message.getRemoteMsgId())) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithRemoteIdAndCounterpart(String id, Jid counterpart) {
        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message message = messages.get(i);
                final Jid mcp = message.getCounterpart();
                if (mcp == null && counterpart != null) {
                    continue;
                }
                if (counterpart == null || mcp.equals(counterpart) || mcp.asBareJid().equals(counterpart)) {
                    final boolean idMatch = id.equals(message.getUuid()) || id.equals(message.getRemoteMsgId()) || message.remoteMsgIdMatchInEdit(id) || (getMode() == MODE_MULTI && id.equals(message.getServerMsgId()));
                    if (idMatch) return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithRemoteIdAndCounterpart(String id, Jid counterpart, boolean received, boolean carbon) {
        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message message = messages.get(i);
                final Jid mcp = message.getCounterpart();
                if (mcp == null) {
                    continue;
                }
                if (!mcp.equals(counterpart)) {
                    continue;
                }
                if ((message.getStatus() == Message.STATUS_RECEIVED) != received) {
                    continue;
                }
                if (!received && carbon != message.isCarbon()) {
                    continue;
                }
                if (!id.equals(message.getRemoteMsgId())) {
                    continue;
                }
                if (message.isFileOrImage() || message.treatAsDownloadable()) {
                    continue;
                }
                return message;
            }
        }
        return null;
    }

    public Message findSentMessageWithUuid(String id) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (id.equals(message.getUuid())) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithRemoteId(String id, Jid counterpart) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (counterpart.equals(message.getCounterpart())
                        && (id.equals(message.getRemoteMsgId()) || id.equals(message.getUuid()))) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findReceivedWithRemoteId(final String id) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (message.getStatus() == Message.STATUS_RECEIVED
                        && id.equals(message.getRemoteMsgId())) {
                    return message;
                }
            }
        }
        return null;
    }

    public Message findMessageWithRoomStanzaId(final String id) {
        if (id == null) return null;
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (id.equals(message.getRoomStanzaId())) return message;
            }
            for (final Message message : this.historyPartMessages) {
                if (id.equals(message.getRoomStanzaId())) return message;
            }
        }
        return null;
    }

    public Message findMessageForModerationId(final String id) {
        if (id == null) return null;
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                if (id.equals(message.getRoomStanzaId())) return message;
            }
            for (final Message message : this.historyPartMessages) {
                if (id.equals(message.getRoomStanzaId())) return message;
            }
            // Compatibility for rows created before roomStanzaId was persisted on MUC self-echo.
            // In that path the room-issued stanza id lived in serverMsgId instead.
            for (final Message message : this.messages) {
                if (message.getRoomStanzaId() == null && id.equals(message.getServerMsgId())) {
                    return message;
                }
            }
            for (final Message message : this.historyPartMessages) {
                if (message.getRoomStanzaId() == null && id.equals(message.getServerMsgId())) {
                    return message;
                }
            }
        }
        return null;
    }

    /** Replace detached reply previews with the scrubbed target on both timeline pages. */
    public void refreshModeratedReplyReferences(final Message target) {
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                final Message reply = message.getReplyMessage();
                if (reply != null && target.getUuid().equals(reply.getUuid())) {
                    message.setReplyMessage(target, false);
                }
            }
            for (final Message message : this.historyPartMessages) {
                final Message reply = message.getReplyMessage();
                if (reply != null && target.getUuid().equals(reply.getUuid())) {
                    message.setReplyMessage(target, false);
                }
            }
        }
    }

    public Message findMessageWithServerMsgId(String id) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (id != null && id.equals(message.getServerMsgId())) {
                    return message;
                }
            }
        }
        return null;
    }

    public boolean hasMessageWithCounterpart(Jid counterpart) {
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (counterpart.equals(message.getCounterpart())) {
                    return true;
                }
            }
        }
        return false;
    }

    public Message findMessageReactingTo(String id, Jid reactor) {
        if (id == null) return null;

        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message message = messages.get(i);
                if (reactor == null && message.getStatus() < Message.STATUS_SEND) continue;
                if (reactor != null && message.getCounterpart() == null) continue;
                if (reactor != null && !(message.getCounterpart().equals(reactor) || message.getCounterpart().asBareJid().equals(reactor))) continue;

                final Element r = message.getReactions();
                if (r != null && r.getAttribute("id") != null && id.equals(r.getAttribute("id"))) {
                    return message;
                }
            }
        }
        return null;
    }

    public Set<String> findReactionsTo(String id, Jid reactor) {
        Set<String> reactionEmoji = new HashSet<>();
        Message reactM = findMessageReactingTo(id, reactor);
        Element reactions = reactM == null ? null : reactM.getReactions();
        if (reactions != null) {
            for (Element el : reactions.getChildren()) {
                if (el.getName().equals("reaction") && el.getNamespace().equals("urn:xmpp:reactions:0")) {
                    reactionEmoji.add(el.getContent());
                }
            }
        }
        return reactionEmoji;
    }


    public void populateWithMessages(final List<Message> messages) {
        final long __uiPerf = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.POPULATE);
        try {
        if (historyPartMessages.size() > 0) {
            messages.clear();
            messages.addAll(this.historyPartMessages);
            if (UiPerformanceDiagnostics.isEnabled()) UiPerformanceDiagnostics.messageSelectionSize(this.historyPartMessages.size());
        } else {
            {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
                messages.clear();
                messages.addAll(this.messages);
                if (UiPerformanceDiagnostics.isEnabled()) UiPerformanceDiagnostics.messageSelectionSize(this.messages.size());

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        }

        } finally { UiPerformanceDiagnostics.end(__uiPerf); }
    }

    /**
     * Returns an immutable-by-ownership snapshot of the canonical conversation message list.
     *
     * <p>This deliberately ignores history-part presentation state. Service-side lifecycle
     * coordinators need the durable/current message set, not whichever history page the UI is
     * currently showing.</p>
     */
    public List<Message> snapshotMessages() {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            return new ArrayList<>(this.messages);

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    @Override
    public boolean isBlocked() {
        return getContact().isBlocked();
    }

    @Override
    public boolean isDomainBlocked() {
        return getContact().isDomainBlocked();
    }

    @Override
    public Jid getBlockedJid() {
        return getContact().getBlockedJid();
    }

    public String getLastReceivedOtrMessageId() {
        return this.mLastReceivedOtrMessageId;
    }

    public void setLastReceivedOtrMessageId(String id) {
        this.mLastReceivedOtrMessageId = id;
    }

    public int countMessages() {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            return this.messages.size();

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    public String getFirstMamReference() {
        return mFirstMamReference.getReference();
    }

    public String getFirstMamReference(String namespace) {
        final MamReference cursor = mFirstMamReference;
        return namespace.equals(cursor.getArchiveNamespace()) ? cursor.getReference() : null;
    }

    public void setFirstMamReference(String reference) {
        setFirstMamReference(reference, null);
    }

    public void setFirstMamReference(String reference, String namespace) {
        mFirstMamReference = new MamReference(0, reference, namespace);
    }

    public void setLastClearHistory(long time, String reference) {
        setFirstMamReference(null);
        mucCorrectionsWaitingForOriginal = 0;
        if (reference != null) {
            setAttribute(ATTRIBUTE_LAST_CLEAR_HISTORY, time + ":" + reference);
        } else {
            setAttribute(ATTRIBUTE_LAST_CLEAR_HISTORY, time);
        }
    }

    private static final String PENDING_MUC_CLEAR = "pending-muc-clear/";

    public void setUnresolvedMucClear(String operation) {
        setLastClearHistory(getLastClearHistory().getTimestamp(), PENDING_MUC_CLEAR + operation);
    }

    public boolean hasUnresolvedMucClear() {
        final MamReference clear = getLastClearHistory();
        return clear.getReference() != null && clear.getReference().startsWith(PENDING_MUC_CLEAR);
    }

    public MamReference getLastClearHistory() {
        return MamReference.fromAttribute(getAttribute(ATTRIBUTE_LAST_CLEAR_HISTORY));
    }

    public List<Jid> getAcceptedCryptoTargets() {
        if (mode == MODE_SINGLE) {
            return Collections.singletonList(getJid().asBareJid());
        } else {
            return getJidListAttribute(ATTRIBUTE_CRYPTO_TARGETS);
        }
    }

    public void setAcceptedCryptoTargets(List<Jid> acceptedTargets) {
        setAttribute(ATTRIBUTE_CRYPTO_TARGETS, acceptedTargets);
    }

    public boolean setCorrectingMessage(Message correctingMessage) {
        setAttribute(
                ATTRIBUTE_CORRECTING_MESSAGE,
                correctingMessage == null ? null : correctingMessage.getUuid());
        return correctingMessage == null && draftMessage != null;
    }

    public Message getCorrectingMessage() {
        final String uuid = getAttribute(ATTRIBUTE_CORRECTING_MESSAGE);
        if (uuid == null) return null;
        final long lookup = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CORRECTING_MESSAGE_LOOKUP);
        try {
            return findSentMessageWithUuid(uuid);
        } finally {
            UiPerformanceDiagnostics.end(lookup);
        }
    }

    public boolean withSelf() {
        return getContact().isSelf();
    }

    @Override
    public int compareTo(@NonNull Conversation another) {
        return ComparisonChain.start()
                .compareFalseFirst(another.getBooleanAttribute(ATTRIBUTE_PINNED_ON_TOP, false) && another.withSelf(), getBooleanAttribute(ATTRIBUTE_PINNED_ON_TOP, false) && withSelf())
                .compareFalseFirst(another.getBooleanAttribute(ATTRIBUTE_PINNED_ON_TOP, false), getBooleanAttribute(ATTRIBUTE_PINNED_ON_TOP, false))
                .compare(another.getSortableTime(), getSortableTime())
                .result();
    }

    private long getSortableTime() {
        Draft draft = getDraft();
        long messageTime = getLatestVisibleMessage().getTimeSent();
        if (draft == null) {
            return messageTime;
        } else {
            return Math.max(messageTime, draft.getTimestamp());
        }
    }

    public String getDraftMessage() {
        return draftMessage;
    }

    public void setDraftMessage(String draftMessage) {
        this.draftMessage = draftMessage;
    }

    public void setReplyTo(Message m) {
        this.replyTo = m;
    }

    public Message getReplyTo() {
        return this.replyTo;
    }

    private final Map<String, Long> detachedMucUnread = new HashMap<>();
    // Retains explicit read decisions during an in-flight cold/history read.
    private final Set<String> mucReadDuringLoad = new HashSet<>();

    public boolean tracksMucUnread() {
        return mode == MODE_MULTI && nextCounterpart == null;
    }

    public void restoreMucUnread(Map<String, Long> unread) {
        synchronized (messages) {
            unread.forEach((id, time) -> {
                if (!mucReadDuringLoad.contains(id)) detachedMucUnread.put(id, time);
            });
            messages.forEach(this::attachMucUnread);
        }
    }

    private static boolean countsAsMucUnread(Message message) {
        return !message.isRead() && message.getStatus() == Message.STATUS_RECEIVED
                && !message.isPrivateMessage() && !message.isDeleted()
                && !message.isModerated() && !message.isRetracted();
    }

    // Caller holds messages. Explicit reads win over a row returned by an older DB snapshot.
    private void attachMucUnread(Message message) {
        if (!tracksMucUnread()) return;
        if (mucReadDuringLoad.contains(message.getUuid())) message.markRead();
        detachedMucUnread.remove(message.getUuid());
    }

    public boolean forgetDetachedMucUnread(String uuid) {
        final boolean removed;
        synchronized (messages) {
            removed = detachedMucUnread.remove(uuid) != null;
            mucReadDuringLoad.remove(uuid);
        }
        if (removed) markTimelineChanged();
        return removed;
    }

    public void mucReadsPersisted(List<String> uuids) {
        synchronized (messages) {
            mucReadDuringLoad.removeAll(uuids);
        }
    }

    public boolean isRead() {
        if (tracksMucUnread()) return unreadCount() == 0;
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            for (final Message message : Lists.reverse(this.messages)) {
                if (message.isRead() && message.getType() == Message.TYPE_RTP_SESSION) {
                    continue;
                }
                return message.isRead();
            }
            return true;

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    public List<Message> markRead(final String upToUuid) {
        return markRead(upToUuid, new ArrayList<>());
    }

    public List<Message> markRead(final String upToUuid, final List<String> detachedRead) {
        final ImmutableList.Builder<Message> unread = new ImmutableList.Builder<>();
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            if (tracksMucUnread()) {
                final Message boundary = upToUuid == null ? null : findMessageWithUuid(upToUuid);
                if (upToUuid != null && boundary == null) return List.of();
                detachedMucUnread.entrySet().removeIf(entry -> {
                    if (boundary != null && entry.getValue() >= boundary.getTimeSent()) return false;
                    detachedRead.add(entry.getKey());
                    mucReadDuringLoad.add(entry.getKey());
                    return true;
                });
            }
            for (final Message message : this.messages) {
                if (!message.isRead()) {
                    message.markRead();
                    unread.add(message);
                    if (tracksMucUnread()) mucReadDuringLoad.add(message.getUuid());
                }
                if (message.getUuid().equals(upToUuid)) {
                    return unread.build();
                }
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        return unread.build();
    }

    @Nullable
    public Message getMessageWithAnyMatchingId(String uuid) {
        if (uuid == null) {
            return null;
        }

        synchronized (this.messages) {
            for (int i = 0; i < messages.size(); ++i) {
                if (uuid.equals(messages.get(i).getServerMsgId())) {
                    return messages.get(i);
                }

                if (uuid.equals(messages.get(i).getRemoteMsgId())) {
                    return messages.get(i);
                }

                if (uuid.equals(messages.get(i).getUuid())) {
                    return messages.get(i);
                }
            }

            for (int i = 0; i < historyPartMessages.size(); ++i) {
                if (uuid.equals(historyPartMessages.get(i).getServerMsgId())) {
                    return historyPartMessages.get(i);
                }

                if (uuid.equals(historyPartMessages.get(i).getRemoteMsgId())) {
                    return historyPartMessages.get(i);
                }

                if (uuid.equals(historyPartMessages.get(i).getUuid())) {
                    return historyPartMessages.get(i);
                }
            }
        }

        return null;
    }

    public Message getLatestMessage() {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            if (this.messages.size() == 0) {
                Message message = new Message(this, "", Message.ENCRYPTION_NONE);
                message.setType(Message.TYPE_STATUS);
                message.setTime(Math.max(getCreated(), getLastClearHistory().getTimestamp()));
                return message;
            } else {
                return this.messages.get(this.messages.size() - 1);
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    /** Latest message a user should see. For MUC, skips locally ignored occupants so the roster
     *  preview, notifications and ordering do not surface them. UI-only: MAM/SCS/storage/dedup
     *  invariants must keep using {@link #getLatestMessage()}, which is unaffected by local ignore. */
    public Message getLatestVisibleMessage() {
        final List<MucOccupantIgnore> ignored =
                mode == MODE_MULTI ? getIgnoredMucOccupants() : null;
        if (ignored == null || ignored.isEmpty()) {
            return getLatestMessage();
        }
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message candidate = this.messages.get(i);
                final MucOptions.User user = getMucOptions().resolveUser(candidate);
                boolean isIgnored = false;
                for (final MucOccupantIgnore ignore : ignored) {
                    if (ignore.matches(user)) {
                        isIgnored = true;
                        break;
                    }
                }
                if (!isIgnored) {
                    return candidate;
                }
            }
            Message message = new Message(this, "", Message.ENCRYPTION_NONE);
            message.setType(Message.TYPE_STATUS);
            message.setTime(Math.max(getCreated(), getLastClearHistory().getTimestamp()));
            return message;

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    public @NonNull CharSequence getName() {
        if (getMode() == MODE_MULTI) {
            final String roomName = getMucOptions().getName();
            final String subject = getMucOptions().getSubject();
            final Bookmark bookmark = getBookmark();
            final String bookmarkName = bookmark != null ? bookmark.getBookmarkName() : null;
            if (printableValue(roomName)) {
                return roomName;
            } else if (printableValue(subject)) {
                return subject;
            } else if (printableValue(bookmarkName, false)) {
                return bookmarkName;
            } else {
                final String generatedName = getMucOptions().createNameFromParticipants();
                if (printableValue(generatedName)) {
                    return generatedName;
                } else {
                    return contactJid.getLocal() != null ? contactJid.getLocal() : contactJid;
                }
            }
        } else if ((QuickConversationsService.isConversations()
                        || !Config.QUICKSY_DOMAIN.equals(contactJid.getDomain()))
                && isWithStranger()) {
            return contactJid;
        } else {
            return this.getContact().getDisplayName();
        }
    }

    public String getAccountUuid() {
        return this.accountUuid;
    }

    public Jid getContactJid() {
        return contactJid;
    }

    public Account getAccount() {
        return this.account;
    }

    public void setAccount(final Account account) {
        this.account = account;
    }

    public Contact getContact() {
        return this.account.getRoster().getContact(this.contactJid);
    }

    @Override
    public Jid getJid() {
        return this.contactJid;
    }

    public int getStatus() {
        return this.status;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public long getCreated() {
        return this.created;
    }

    public ContentValues getContentValues() {
        ContentValues values = rowValues();
        values.put(ATTRIBUTES, serializeAttributes(attributes));
        return values;
    }

    private ContentValues rowValues() {
        ContentValues values = new ContentValues();
        values.put(UUID, uuid);
        values.put(NAME, name);
        values.put(CONTACT, contactUuid);
        values.put(ACCOUNT, accountUuid);
        values.put(CONTACTJID, contactJid.toString());
        values.put(CREATED, created);
        values.put(STATUS, status);
        values.put(MODE, mode);

        if (nextCounterpart != null && hasPermanentCounterpart) {
            values.put(NEXT_COUNTERPART, nextCounterpart.toString());
        }

        return values;
    }

    /** Immutable attribute roots, captured after writer admission. A driver merges only
     * local changes into the row it reads in its write transaction (including after reopen). */
    public static final class AttributeWrite {
        public final ContentValues row;
        private final JSONObject previous, current;
        private final boolean anchorWrite;
        private final String anchor;
        private final MucRecoveryState recovery;
        private final MucRecoveryState requiredOlder;
        private final AttributeChange[] extra;
        private java.util.function.BooleanSupplier admission = () -> true;
        private boolean checkMamCorrectionObligations;
        private long mamCorrectionPolicyFloor;
        private boolean discardSettledMamCorrections;

        public AttributeWrite requireNoMamCorrectionObligations() {
            return requireNoMamCorrectionObligations(0);
        }

        public AttributeWrite requireNoMamCorrectionObligations(long policyFloor) {
            checkMamCorrectionObligations = true;
            mamCorrectionPolicyFloor = policyFloor;
            return this;
        }

        public boolean checksMamCorrectionObligations() { return checkMamCorrectionObligations; }
        public long mamCorrectionPolicyFloor() { return mamCorrectionPolicyFloor; }

        public AttributeWrite discardSettledMamCorrections() {
            discardSettledMamCorrections = true;
            return this;
        }

        public boolean discardsSettledMamCorrections() { return discardSettledMamCorrections; }

        public AttributeWrite requireAdmission(java.util.function.BooleanSupplier check) {
            admission = check;
            return this;
        }

        public boolean isAdmitted() { return admission.getAsBoolean(); }

        private AttributeWrite(ContentValues row, JSONObject previous, JSONObject current,
                               boolean anchorWrite, String anchor, MucRecoveryState recovery,
                               MucRecoveryState requiredOlder, AttributeChange... extra) {
            this.row = row;
            this.previous = previous;
            this.current = current;
            this.anchorWrite = anchorWrite;
            this.anchor = anchor;
            this.recovery = recovery;
            this.requiredOlder = requiredOlder;
            this.extra = extra;
        }

        public boolean needsAttributes() {
            return anchorWrite || previous != current;
        }

        public boolean isRecoveryProgressWrite() {
            return recovery != null;
        }

        public String insertAttributes() {
            return serializeAttributes(current);
        }

        /** Null rejects a checked write whose durable anchor has changed under another owner. */
        public String merge(String stored) throws JSONException {
            if (!isAdmitted()) return null;
            JSONObject disk = Strings.isNullOrEmpty(stored) ? new JSONObject() : new JSONObject(stored);
            if (anchorWrite && !Objects.equals(
                    disk.optString(ATTRIBUTE_MUC_RECOVERY_ANCHOR, null),
                    current.optString(ATTRIBUTE_MUC_RECOVERY_ANCHOR, null))) {
                return null;
            }
            if (recovery != null) {
                if (!recovery.matches(disk) || (requiredOlder != null && !requiredOlder.matches(disk))) return null;
                for (final var change : extra) {
                    if (change == null) continue;
                    if (!change.matches(disk)) return null;
                    disk.put(change.key(), change.next());
                }
                disk.put(recovery.attribute(), anchor);
                return serializeAttributes(disk);
            }
            for (java.util.Iterator<String> keys = previous.keys(); keys.hasNext();) {
                String key = keys.next();
                if (!current.has(key)) mergeKey(disk, key);
            }
            for (java.util.Iterator<String> keys = current.keys(); keys.hasNext();) {
                String key = keys.next();
                if (current.opt(key) != previous.opt(key)) mergeKey(disk, key);
            }
            if (anchorWrite) disk.put(ATTRIBUTE_MUC_RECOVERY_ANCHOR, anchor);
            return serializeAttributes(disk);
        }

        private void mergeKey(JSONObject disk, String key) throws JSONException {
            if (ATTRIBUTE_MUC_RECOVERY_ANCHOR.equals(key) || ATTRIBUTE_MUC_RECONNECT_GAP.equals(key)
                    || ATTRIBUTE_MUC_DEFERRED_HISTORY.equals(key) || ATTRIBUTE_MUC_MANUAL_PAGE.equals(key)
                    || ATTRIBUTE_MUC_ARCHIVE_COVERAGE.equals(key)) return;
            // A detached owner or account cleanup may have superseded the captured base.
            Object before = previous.opt(key);
            Object found = disk.opt(key);
            if (before == null || found == null) {
                if (before != found) return;
            } else if (before.getClass() != found.getClass() || !before.toString().equals(found.toString())) {
                return;
            }
            disk.put(key, current.opt(key));
        }
    }

    public boolean persistAttributes(Predicate<AttributeWrite> writer) {
        return persistAttributes(writer, false, null, null);
    }

    public boolean persistMucRecoveryAnchor(MamReference start, Predicate<AttributeWrite> writer) {
        return persistAttributes(writer, true, encodeMucRecoveryAnchor(start), null);
    }

    private boolean persistAttributes(Predicate<AttributeWrite> writer,
                                      boolean anchorWrite, String anchor, MucRecoveryState expected) {
        return persistAttributes(writer, anchorWrite, anchor, expected, null);
    }

    private boolean persistAttributes(Predicate<AttributeWrite> writer,
                                      boolean anchorWrite, String anchor, MucRecoveryState expected,
                                      MucRecoveryState requiredOlder) {
        return persistAttributes(writer, anchorWrite, anchor, expected, requiredOlder, new AttributeChange[0]);
    }

    private boolean persistAttributes(Predicate<AttributeWrite> writer,
                                      boolean anchorWrite, String anchor, MucRecoveryState expected,
                                      MucRecoveryState requiredOlder, AttributeChange... extra) {
        long wait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_PERSIST_WAIT);
        final var diagnosticWait = ContentPersistenceDiagnostics.begin(Stage.ATTRIBUTES_WAIT, persistenceLock);
        synchronized (persistenceLock) {
            ContentPersistenceDiagnostics.end(diagnosticWait);
            try (var diagnosticHold = ContentPersistenceDiagnostics.begin(Stage.ATTRIBUTES_HOLD, persistenceLock)) {
                UiPerformanceDiagnostics.end(wait);
                long hold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_PERSIST_HOLD);
                try {
                    JSONObject snapshot = attributes;
                    if ((expected != null && !expected.matches(snapshot))
                            || (requiredOlder != null && !requiredOlder.matches(snapshot))) return false;
                    for (final var change : extra) {
                        if (change != null && !change.matches(snapshot)) return false;
                    }
                    AttributeWrite write = new AttributeWrite(rowValues(), persistedAttributes, snapshot,
                            anchorWrite, anchor, expected, requiredOlder, extra);
                    if (!writer.test(write)) return false;
                    if (expected == null) persistedAttributes = snapshot;
                    for (final var change : extra) {
                        if (change != null) setAttribute(change.key(), change.next());
                    }
                    if (anchorWrite) setAttribute(expected == null ? ATTRIBUTE_MUC_RECOVERY_ANCHOR : expected.attribute(), anchor);
                    return true;
                } finally {
                    UiPerformanceDiagnostics.end(hold);
                }
            }
        }
    }

    public int getMode() {
        return this.mode;
    }

    public void setMode(int mode) {
        this.mode = mode;
    }

    public SessionImpl startOtrSession(String presence, boolean sendStart) {
        if (this.otrSession != null) {
            return this.otrSession;
        } else {
            final SessionID sessionId = new SessionID(this.getJid().asBareJid().toString(),
                    presence,
                    "xmpp");
            this.otrSession = new SessionImpl(sessionId, getAccount().getOtrService());
            try {
                if (sendStart) {
                    this.otrSession.startSession();
                    return this.otrSession;
                }
                return this.otrSession;
            } catch (OtrException e) {
                return null;
            }
        }

    }

    public SessionImpl getOtrSession() {
        return this.otrSession;
    }

    public void resetOtrSession() {
        this.otrFingerprint = null;
        this.otrSession = null;
        this.mSmp.hint = null;
        this.mSmp.secret = null;
        this.mSmp.status = Smp.STATUS_NONE;
    }

    public Smp smp() {
        return mSmp;
    }

    public boolean startOtrIfNeeded() {
        if (this.otrSession != null && this.otrSession.getSessionStatus() != SessionStatus.ENCRYPTED) {
            try {
                this.otrSession.startSession();
                return true;
            } catch (OtrException e) {
                this.resetOtrSession();
                return false;
            }
        } else {
            return true;
        }
    }

    public boolean endOtrIfNeeded() {
        if (this.otrSession != null) {
            if (this.otrSession.getSessionStatus() == SessionStatus.ENCRYPTED) {
                try {
                    this.otrSession.endSession();
                    this.resetOtrSession();
                    return true;
                } catch (OtrException e) {
                    this.resetOtrSession();
                    return false;
                }
            } else {
                this.resetOtrSession();
                return false;
            }
        } else {
            return false;
        }
    }

    public boolean hasValidOtrSession() {
        return this.otrSession != null;
    }

    public synchronized String getOtrFingerprint() {
        if (this.otrFingerprint == null) {
            try {
                if (getOtrSession() == null || getOtrSession().getSessionStatus() != SessionStatus.ENCRYPTED) {
                    return null;
                }
                DSAPublicKey remotePubKey = (DSAPublicKey) getOtrSession().getRemotePublicKey();
                this.otrFingerprint = getAccount().getOtrService().getFingerprint(remotePubKey).toLowerCase(Locale.US);
            } catch (final OtrCryptoException ignored) {
                return null;
            } catch (final UnsupportedOperationException ignored) {
                return null;
            }
        }
        return this.otrFingerprint;
    }

    public boolean verifyOtrFingerprint() {
        final String fingerprint = getOtrFingerprint();
        if (fingerprint != null) {
            getContact().addOtrFingerprint(fingerprint);
            return true;
        } else {
            return false;
        }
    }

    public boolean isOtrFingerprintVerified() {
        return getContact().getOtrFingerprints().contains(getOtrFingerprint());
    }

    public class Smp {
        public static final int STATUS_NONE = 0;
        public static final int STATUS_CONTACT_REQUESTED = 1;
        public static final int STATUS_WE_REQUESTED = 2;
        public static final int STATUS_FAILED = 3;
        public static final int STATUS_VERIFIED = 4;

        public String secret = null;
        public String hint = null;
        public int status = 0;
    }

    /**
     * short for is Private and Non-anonymous
     */
    public boolean isSingleOrPrivateAndNonAnonymous() {
        return mode == MODE_SINGLE || isPrivateAndNonAnonymous();
    }

    public boolean isPrivateAndNonAnonymous() {
        return getMucOptions().isPrivateAndNonAnonymous();
    }

    public synchronized MucOptions getMucOptions() {
        Conversation parent = parentConversation == null ? null : parentConversation.get();

        if (parent != null) {
            this.mucOptions = parent.getMucOptions();
        }

        if (this.mucOptions == null) {
            this.mucOptions = new MucOptions(this);
        }
        return this.mucOptions;
    }

    /** Locally ignored MUC occupants. Persisted in the conversation attributes; UI-only, never
     *  fed back to MAM, SCS, storage or deduplication. */
    public List<MucOccupantIgnore> getIgnoredMucOccupants() {
        return MucOccupantIgnore.fromJson(getAttribute(ATTRIBUTE_MUC_IGNORED_OCCUPANTS));
    }

    public boolean isMucOccupantIgnored(final Message message) {
        return message != null && isMucOccupantIgnored(getMucOptions().resolveUser(message));
    }

    public boolean isMucOccupantIgnored(final MucOptions.User user) {
        if (user == null) {
            return false;
        }
        for (final MucOccupantIgnore ignored : getIgnoredMucOccupants()) {
            if (ignored.matches(user)) {
                return true;
            }
        }
        return false;
    }

    public boolean ignoreMucOccupant(final MucOptions.User user) {
        final MucOccupantIgnore occupant = MucOccupantIgnore.fromUser(user);
        if (occupant == null) {
            return false;
        }
        final List<MucOccupantIgnore> list = new ArrayList<>(getIgnoredMucOccupants());
        if (list.contains(occupant)) {
            return false;
        }
        list.add(occupant);
        return setAttribute(ATTRIBUTE_MUC_IGNORED_OCCUPANTS, MucOccupantIgnore.toJson(list));
    }

    public boolean unignoreMucOccupant(final MucOccupantIgnore occupant) {
        if (occupant == null) {
            return false;
        }
        final List<MucOccupantIgnore> list = new ArrayList<>(getIgnoredMucOccupants());
        if (!list.remove(occupant)) {
            return false;
        }
        return setAttribute(ATTRIBUTE_MUC_IGNORED_OCCUPANTS, MucOccupantIgnore.toJson(list));
    }

    public synchronized void resetMucOptions() {
        if (this.mucOptions != null) this.mucOptions.getJoinAttempt().finish();
        this.mucOptions = null;
    }

    public boolean usesMucOptions(MucOptions options) {
        // Ownership checks may run within a database transaction.
        return mucOptions == options;
    }

    public void setContactJid(final Jid jid) {
        this.contactJid = jid;
    }

    public Jid getNextCounterpart() {
        return this.nextCounterpart;
    }

    public boolean hasPermanentCounterpart() {
        return hasPermanentCounterpart;
    }

    public void setNextCounterpart(Jid jid) {
        this.nextCounterpart = jid;
    }

    public int getNextEncryption() {
        if (!Config.supportOmemo() && !Config.supportOtr()) {
            return Message.ENCRYPTION_NONE;
        }

        if (Config.supportOtr() && nextCounterpart != null && getMode() == MODE_SINGLE && hasPermanentCounterpart) {
            return Message.ENCRYPTION_OTR;
        }

        if (OmemoSetting.isAlways()) {
            return suitableForOmemoByDefault(this)
                    ? Message.ENCRYPTION_AXOLOTL
                    : Message.ENCRYPTION_NONE;
        }
        final int defaultEncryption;
        if (suitableForOmemoByDefault(this)) {
            defaultEncryption = OmemoSetting.getEncryption();
        } else {
            defaultEncryption = Message.ENCRYPTION_NONE;
        }
        int encryption = this.getIntAttribute(ATTRIBUTE_NEXT_ENCRYPTION, defaultEncryption);
        if (encryption < 0) {
            return defaultEncryption;
        }
        // Older databases may still remember a legacy encryption mode. Transparently
        // migrate the chat back to the current encryption choice.
        if (encryption == Message.ENCRYPTION_PGP || encryption == Message.ENCRYPTION_DECRYPTED) {
            return defaultEncryption;
        }
        return encryption;
    }

    public boolean setNextEncryption(int encryption) {
        return this.setAttribute(ATTRIBUTE_NEXT_ENCRYPTION, encryption);
    }

    public String getNextMessage() {
        final Draft draft = protectedDraft;
        return draft == null ? "" : draft.message;
    }

    public boolean hasLegacyMucPassword() {
        return !Strings.isNullOrEmpty(getAttribute(ATTRIBUTE_MUC_PASSWORD));
    }

    public boolean clearLegacyMucPassword() {
        return setAttribute(ATTRIBUTE_MUC_PASSWORD, (String) null);
    }

    public void hydrateProtectedDraft(final String message, final long timestamp) {
        draftReadUnavailable = false;
        protectedDraft = message == null ? null : new Draft(message, Math.max(0L, timestamp));
    }

    public boolean isDraftReadUnavailable() { return draftReadUnavailable; }

    public void hideUnavailableDraft() {
        synchronized (draftLock) {
            hydrateProtectedDraft(null, 0);
            draftReadUnavailable = true;
        }
    }

    public void clearTransientProtectedSecrets() {
        hideUnavailableDraft();
        if (this.mucOptions != null) {
            this.mucOptions.setPassword(null);
        }

        // Verified protected bodies are process-local plaintext presentation state. They must be
        // retired explicitly when High Security suspends crypto, independent of repository/LRU
        // membership, because a live Message owns its verified body until lifecycle invalidation.
        synchronized (this.messages) {
            for (final Message message : this.messages) {
                message.clearVerifiedProtectedBody();
            }
            for (final Message message : this.historyPartMessages) {
                message.clearVerifiedProtectedBody();
            }
        }
    }


    public boolean smpRequested() {
        return smp().status == Smp.STATUS_CONTACT_REQUESTED;
    }

    public @Nullable Draft getDraft() {
        final Draft draft = protectedDraft;
        return draft != null && !TextUtils.isEmpty(draft.message) && draft.timestamp != 0
                && draft.timestamp > getLatestVisibleMessage().getTimeSent() ? draft : null;
    }

    public boolean setNextMessage(final String input) {
        final String message = input == null || input.trim().isEmpty() ? null : input;
        final boolean changed = !java.util.Objects.equals(getNextMessage(), message);
        draftReadUnavailable = false;
        if (changed) {
            final long timestamp = message == null ? 0L : System.currentTimeMillis();
            protectedDraft = message == null ? null : new Draft(message, timestamp);
            setAttribute(ATTRIBUTE_NEXT_MESSAGE_TIMESTAMP, timestamp);
        }
        return changed;
    }

    public void setSymmetricKey(byte[] key) {
        this.symmetricKey = key;
    }

    public byte[] getSymmetricKey() {
        return this.symmetricKey;
    }

    public Bookmark getBookmark() {
        return this.account.getBookmark(this.contactJid);
    }

    public Message findDuplicateMessage(Message message) {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                if (this.messages.get(i).similar(message)) {
                    return this.messages.get(i);
                }
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        return null;
    }

    public boolean hasDuplicateMessage(Message message) {
        return findDuplicateMessage(message) != null;
    }

    public Message findSentMessageWithBody(String body) {
        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                Message message = this.messages.get(i);
                if (message.getStatus() == Message.STATUS_UNSEND
                        || message.getStatus() == Message.STATUS_SEND) {
                    String otherBody;
                    if (message.hasFileOnRemoteHost()) {
                        otherBody = message.getFileParams().url;
                    } else {
                        otherBody = message.body;
                    }
                    if (otherBody != null && otherBody.equals(body)) {
                        return message;
                    }
                }
            }
            return null;
        }
    }

    public Message findRtpSession(final String sessionId, final int s) {
        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message message = this.messages.get(i);
                if ((message.getStatus() == s)
                        && (message.getType() == Message.TYPE_RTP_SESSION)
                        && sessionId.equals(message.getRemoteMsgId())) {
                    return message;
                }
            }
        }
        return null;
    }

    public boolean possibleDuplicate(final String serverMsgId, final String remoteMsgId) {
        if (serverMsgId == null || remoteMsgId == null) {
            return false;
        }
        synchronized (this.messages) {
            for (Message message : this.messages) {
                if (serverMsgId.equals(message.getServerMsgId())
                        || remoteMsgId.equals(message.getRemoteMsgId())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Recovery floor is scoped to this account and bare room; archive IDs are opaque strings. */
    public MamReference getMucRecoveryAnchor() {
        final MucRecoveryState state = getMucRecoveryState();
        return state == null ? null : state.anchor();
    }

    private final java.util.concurrent.atomic.AtomicInteger lastMamIndicator = new java.util.concurrent.atomic.AtomicInteger();

    public boolean changedMamIndicator(int state) {
        return lastMamIndicator.getAndSet(state) != state;
    }

    public record DeferredMamStats(int count, long newest) {}
    private final java.util.concurrent.atomic.AtomicReference<DeferredMamStats> unavailableDeferredMamArchive =
            new java.util.concurrent.atomic.AtomicReference<>(new DeferredMamStats(0, 0));
    public boolean hasUnavailableDeferredMamArchive() { return getUnavailableDeferredMamArchiveCount() != 0; }
    public boolean hasUnavailableDeferredMamArchiveSince(long floor) {
        final var stats = unavailableDeferredMamArchive.get();
        return stats.count() != 0 && stats.newest() >= floor;
    }
    public int getUnavailableDeferredMamArchiveCount() { return unavailableDeferredMamArchive.get().count(); }
    public void setUnavailableDeferredMamArchive(DeferredMamStats stats) { unavailableDeferredMamArchive.set(stats); }

    public boolean refreshUnavailableDeferredMamArchive(java.util.function.Supplier<DeferredMamStats> read,
            java.util.function.BooleanSupplier admission) {
        DeferredMamStats previous;
        DeferredMamStats refreshed;
        do {
            if (!admission.getAsBoolean()) return false;
            previous = unavailableDeferredMamArchive.get();
            refreshed = read.get();
            if (!admission.getAsBoolean()) return false;
            // Another writer may have refreshed while this query was reading.
        } while (!unavailableDeferredMamArchive.compareAndSet(previous, refreshed));
        return true;
    }

    /** The interval is half-open. Its RSM cursor is scoped to the same MUC archive and version. */
    public record MucDeferredHistory(long start, long end, String namespace, String after, String clear,
                                     String origin, long cursorFloor, boolean rejected) {
        public MucDeferredHistory(long start, long end, String namespace, String after, String clear) {
            this(start, end, namespace, after, clear, after, start, false);
        }

        public String usableCursor(String namespace, long floor) {
            return !rejected && this.namespace.equals(namespace) && cursorFloor >= start
                    && cursorFloor < end && floor >= cursorFloor ? after : null;
        }

        public MucDeferredHistory withCursor(String namespace, long floor, String after, boolean rejected) {
            return new MucDeferredHistory(start, end, namespace, after, clear, origin, floor, rejected);
        }
    }

    private record AttributeChange(String key, String before, String next) {
        boolean matches(JSONObject snapshot) {
            return Objects.equals(before, snapshot.optString(key, null));
        }
    }

    public List<MucDeferredHistory> getMucDeferredHistory() {
        return readMucDeferredHistory(attributes);
    }

    private List<MucDeferredHistory> readMucDeferredHistory(JSONObject snapshot) {
        final var result = new ArrayList<MucDeferredHistory>();
        final String encoded = snapshot.optString(ATTRIBUTE_MUC_DEFERRED_HISTORY, null);
        if (encoded == null || account == null || mode != MODE_MULTI || nextCounterpart != null) return result;
        final String clear = snapshot.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null);
        try {
            final var owner = new JSONObject(encoded);
            if (!account.getUuid().equals(owner.getString("account"))
                    || !contactJid.asBareJid().toString().equals(owner.getString("room"))) return result;
            final var ranges = owner.getJSONArray("ranges");
            for (int i = 0; i < ranges.length(); i++) {
                final var range = ranges.getJSONObject(i);
                if (!Objects.equals(clear, range.optString("clear", null))) continue;
                final long start = range.getLong("start");
                final long end = range.getLong("end");
                final String after = range.optString("after", null);
                if (start < 0 || end <= start || (after != null && (after.isBlank() || after.length() > 1024))) continue;
                result.add(new MucDeferredHistory(start, end, range.getString("namespace"), after, clear,
                        range.optString("origin", null), range.optLong("cursorFloor", -1),
                        range.optBoolean("rejected")));
            }
        } catch (JSONException invalid) {
            return new ArrayList<>();
        }
        return result;
    }

    private String encodeMucDeferredHistory(List<MucDeferredHistory> ranges) {
        if (ranges.isEmpty()) return null;
        final var encoded = new org.json.JSONArray();
        try {
            for (final var range : ranges) {
                final var value = new JSONObject();
                value.put("start", range.start());
                value.put("end", range.end());
                value.put("namespace", range.namespace());
                value.put("after", range.after());
                value.put("clear", range.clear());
                value.put("origin", range.origin());
                value.put("cursorFloor", range.cursorFloor());
                if (range.rejected()) value.put("rejected", true);
                encoded.put(value);
            }
            return new JSONObject().put("account", account.getUuid())
                    .put("room", contactJid.asBareJid().toString()).put("ranges", encoded).toString();
        } catch (JSONException invalid) {
            throw new IllegalStateException("Cannot encode deferred MUC history", invalid);
        }
    }

    private AttributeChange appendDeferredHistory(MucDeferredHistory skipped) {
        if (skipped == null) return null;
        final JSONObject snapshot = attributes;
        final var ranges = readMucDeferredHistory(snapshot);
        final int index = java.util.stream.IntStream.range(0, ranges.size()).filter(i -> {
            final var range = ranges.get(i);
            return range.namespace().equals(skipped.namespace())
                    && (range.end() == skipped.start()
                        || range.start() == skipped.start() && Objects.equals(range.origin(), skipped.origin()));
        }).findFirst().orElse(-1);
        if (index >= 0) {
            final var range = ranges.get(index);
            if (range.end() >= skipped.end()) return null;
            ranges.set(index, new MucDeferredHistory(range.start(), skipped.end(), range.namespace(), range.after(),
                    range.clear(), range.origin(), range.cursorFloor(), range.rejected()));
        } else {
            ranges.add(skipped);
        }
        return new AttributeChange(ATTRIBUTE_MUC_DEFERRED_HISTORY,
                snapshot.optString(ATTRIBUTE_MUC_DEFERRED_HISTORY, null),
                encodeMucDeferredHistory(ranges));
    }

    public boolean replaceMucDeferredHistory(MucDeferredHistory expected, MucDeferredHistory replacement,
            Predicate<AttributeWrite> writer) {
        return replaceMucDeferredHistory(expected, replacement, null, writer);
    }

    public boolean replaceMucDeferredHistory(MucDeferredHistory expected, MucDeferredHistory replacement,
            MamArchiveSegment segment, Predicate<AttributeWrite> writer) {
        final JSONObject snapshot = attributes;
        final var ranges = readMucDeferredHistory(snapshot);
        final int index = ranges.indexOf(expected);
        if (index < 0) return false;
        if (replacement == null) ranges.remove(index);
        else ranges.set(index, replacement);
        final var guard = new MucRecoveryState(snapshot.optString(ATTRIBUTE_MUC_DEFERRED_HISTORY, null),
                expected.clear(), null, null, ATTRIBUTE_MUC_DEFERRED_HISTORY);
        try {
            return persistAttributes(writer, true, encodeMucDeferredHistory(ranges), guard, null,
                    appendMucArchiveCoverage(segment));
        } catch (JSONException invalid) {
            return false;
        }
    }

    public int mucArchiveSegmentCount() {
        return readMucArchiveCoverage(attributes).size();
    }

    public boolean hasProvenMamBoundary(String uid, String namespace, long retention) {
        return uid != null && readMucArchiveCoverage(attributes).stream().anyMatch(page ->
                namespace.equals(page.namespace()) && retention == page.retention()
                        && (uid.equals(page.first()) || uid.equals(page.last())));
    }

    public boolean hasMucArchiveProof(String namespace, long retention) {
        try {
            final var proof = readMucArchiveScope(attributes).optJSONObject("completion");
            return proof != null && namespace.equals(proof.getString("namespace"))
                    && retention == proof.getLong("retention");
        } catch (JSONException invalid) {
            return false;
        }
    }

    private JSONObject readMucArchiveScope(JSONObject snapshot) throws JSONException {
        final String encoded = snapshot.optString(ATTRIBUTE_MUC_ARCHIVE_COVERAGE, null);
        if (encoded == null || account == null || mode != MODE_MULTI || nextCounterpart != null) return new JSONObject();
        final var scope = new JSONObject(encoded);
        if (!account.getUuid().equals(scope.getString("account"))
                || !contactJid.asBareJid().toString().equals(scope.getString("room"))
                || !Objects.equals(snapshot.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null),
                        scope.optString("clear", null))) return new JSONObject();
        return scope;
    }

    private List<MamArchiveSegment> readMucArchiveCoverage(JSONObject snapshot) {
        try {
            final var pages = readMucArchiveScope(snapshot).optJSONArray("segments");
            final List<MamArchiveSegment> segments = new ArrayList<>();
            for (int i = 0; pages != null && i < pages.length(); i++) {
                final var page = pages.getJSONObject(i);
                segments.add(new MamArchiveSegment(page.getString("namespace"), page.getLong("retention"),
                        page.getLong("start"), page.getLong("end"), page.optString("after", null),
                        page.getString("first"), page.getString("last"), page.optString("before", null)));
            }
            return segments;
        } catch (JSONException | IllegalArgumentException invalid) {
            return List.of();
        }
    }

    private AttributeChange appendMucArchiveCoverage(MamArchiveSegment page) throws JSONException {
        return appendMucArchiveCoverage(page, null, 0);
    }

    private AttributeChange appendMucArchiveCoverage(MamArchiveSegment page, String completedNamespace,
            long retention) throws JSONException {
        if (page == null && completedNamespace == null) return null;
        final JSONObject snapshot = attributes;
        final var previous = readMucArchiveCoverage(snapshot);
        final var segments = page == null ? previous : MamArchiveSegment.include(previous, page);
        if (segments == previous && completedNamespace == null) return null;
        final var encoded = new JSONArray();
        for (final var segment : segments) {
            encoded.put(new JSONObject().put("namespace", segment.namespace()).put("retention", segment.retention())
                    .put("start", segment.start()).put("end", segment.end()).put("after", segment.after())
                    .put("first", segment.first()).put("last", segment.last()).put("before", segment.before()));
        }
        final var value = new JSONObject().put("account", account.getUuid())
                .put("room", contactJid.asBareJid().toString())
                .put("clear", snapshot.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null)).put("segments", encoded);
        JSONObject completion;
        try {
            completion = readMucArchiveScope(snapshot).optJSONObject("completion");
        } catch (JSONException invalid) {
            completion = null;
        }
        if (completedNamespace != null) {
            completion = new JSONObject().put("namespace", completedNamespace).put("retention", retention);
        }
        value.put("completion", completion);
        return new AttributeChange(ATTRIBUTE_MUC_ARCHIVE_COVERAGE,
                snapshot.optString(ATTRIBUTE_MUC_ARCHIVE_COVERAGE, null), value.toString());
    }

    public record MucManualPage(String cursor, long start, long end, boolean rejected, boolean exhausted,
                                boolean bootstrap) {}

    public MucRecoveryState getMucManualPageState() {
        final JSONObject snapshot = attributes;
        return new MucRecoveryState(snapshot.optString(ATTRIBUTE_MUC_MANUAL_PAGE, null),
                snapshot.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null), null, null, ATTRIBUTE_MUC_MANUAL_PAGE);
    }

    public MucManualPage readMucManualPage(MucRecoveryState state, String namespace, long retention) {
        if (state.encoded() == null) return null;
        try {
            final var data = new JSONObject(state.encoded());
            if (!account.getUuid().equals(data.getString("account"))
                    || !contactJid.asBareJid().toString().equals(data.getString("room"))
                    || !namespace.equals(data.getString("namespace")) || retention != data.getLong("retention")
                    || !Objects.equals(state.clear(), data.optString("clear", null))) return null;
            final boolean exhausted = data.optBoolean("exhausted");
            final boolean rejected = data.optBoolean("rejected");
            final String before = data.optString("before", null);
            final long start = data.getLong("start");
            final long end = data.getLong("end");
            if ((before == null ? !exhausted : before.isBlank() || before.length() > 1024)
                    || start < 0 || end < 0 || (end != 0 && end < start) || (exhausted && rejected)) return null;
            return new MucManualPage(before, start, end, rejected, exhausted, data.optBoolean("bootstrap"));
        } catch (JSONException invalid) {
            return null;
        }
    }

    public boolean writeMucManualPage(MucRecoveryState expected, String namespace, long start, long end,
            long retention, String before, boolean rejected, boolean exhausted, Predicate<AttributeWrite> writer) {
        return writeMucManualPage(expected, namespace, start, end, retention, before, rejected, exhausted,
                null, null, false, writer);
    }

    public boolean writeMucManualPage(MucRecoveryState expected, String namespace, long start, long end,
            long retention, String before, boolean rejected, boolean exhausted, MamArchiveSegment segment,
            MucRecoveryState bootstrap, boolean bootstrapFinished, Predicate<AttributeWrite> writer) {
        try {
            final String encoded = new JSONObject().put("account", account.getUuid())
                    .put("room", contactJid.asBareJid().toString()).put("namespace", namespace)
                    .put("start", start).put("end", end).put("clear", expected.clear())
                    .put("retention", retention).put("before", before).put("rejected", rejected)
                    .put("exhausted", exhausted).put("bootstrap", bootstrap != null && !bootstrapFinished).toString();
            final var coverage = appendMucArchiveCoverage(segment,
                    bootstrapFinished ? namespace : null, retention);
            if (bootstrap == null) return persistAttributes(writer, true, encoded, expected, null, coverage);
            final var previous = readMucManualPage(expected, namespace, retention);
            final var history = previous == null || previous.bootstrap()
                    ? new AttributeChange(expected.attribute(), expected.encoded(), encoded) : null;
            return persistAttributes(writer, true, bootstrapFinished ? null : bootstrap.encoded(),
                    bootstrap, expected, coverage, history);
        } catch (JSONException invalid) {
            throw new IllegalStateException("Cannot encode manual MUC page", invalid);
        }
    }

    public MucRecoveryState getMucRecoveryState() {
        return readMucRecoveryState(ATTRIBUTE_MUC_RECOVERY_ANCHOR);
    }

    public boolean markMucBootstrap(MucRecoveryState expected, Predicate<AttributeWrite> writer) {
        if (expected == null || expected.anchor().getTimestamp() != 0 || expected.anchor().getReference() != null
                || expected.lastClear().getTimestamp() != 0) return false;
        try {
            final var marker = new JSONObject(expected.encoded()).put("bootstrap", true);
            return persistAttributes(writer, true, marker.toString(), expected);
        } catch (JSONException invalid) {
            return false;
        }
    }

    public MucRecoveryState getMucReconnectGap() {
        return readMucRecoveryState(ATTRIBUTE_MUC_RECONNECT_GAP);
    }

    private volatile int mucCorrectionsWaitingForOriginal;

    public int getMucCorrectionsWaitingForOriginal() {
        return mucCorrectionsWaitingForOriginal;
    }

    public void setMucCorrectionsWaitingForOriginal(int count) {
        mucCorrectionsWaitingForOriginal = count;
    }

    private MucRecoveryState readMucRecoveryState(String key) {
        final JSONObject snapshot = attributes;
        final String encoded = snapshot.optString(key, null);
        if (encoded == null || account == null || mode != MODE_MULTI || nextCounterpart != null) return null;
        final String clear = snapshot.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null);
        final MamReference lastClear = MamReference.fromAttribute(clear);
        try {
            final JSONObject value = new JSONObject(encoded);
            if (!account.getUuid().equals(value.getString("account"))
                    || !contactJid.asBareJid().toString().equals(value.getString("room"))) return null;
            final MamReference persisted = new MamReference(value.getLong("time"), value.optString("id", null),
                    value.optString("anchorNamespace", null));
            final MamReference anchor = ATTRIBUTE_MUC_RECONNECT_GAP.equals(key)
                    ? persisted : MamReference.max(persisted, lastClear);
            return new MucRecoveryState(encoded, clear, anchor, lastClear, key);
        } catch (JSONException invalid) {
            // A malformed marker must not silently advance recovery to the latest live message.
            return new MucRecoveryState(encoded, clear, MamReference.max(new MamReference(0), lastClear), lastClear, key);
        }
    }

    public record MucCursorLookup(String before, long floor) {}

    public record MucGapContentRecovery(int gapLookupAttempts, long lastGapCapAt, long floor) {}

    public record MucRecoveryState(String encoded, String clear, MamReference anchor, MamReference lastClear,
                                   String attribute) {
        public boolean isBootstrap() {
            if (!ATTRIBUTE_MUC_RECOVERY_ANCHOR.equals(attribute) || anchor == null
                    || anchor.getTimestamp() != 0 || anchor.getReference() != null
                    || lastClear.getTimestamp() != 0) return false;
            try {
                return new JSONObject(encoded).optBoolean("bootstrap");
            } catch (JSONException invalid) {
                return false;
            }
        }

        public MucCursorLookup lookupCursor(String namespace, long minimumFloor, long retention) {
            try {
                final var lookup = new JSONObject(encoded).getJSONObject("lookup");
                final String before = lookup.getString("before");
                final long floor = lookup.getLong("floor");
                return namespace.equals(lookup.getString("namespace")) && minimumFloor <= floor
                        && retention == lookup.getLong("retention") && !before.isBlank() && before.length() <= 1024
                        && Objects.equals(clear, lookup.optString("clear", null))
                        && !rejectedCursors(namespace).contains(before) ? new MucCursorLookup(before, floor) : null;
            } catch (JSONException invalid) {
                return null;
            }
        }

        public boolean isReconnectGap() {
            return ATTRIBUTE_MUC_RECONNECT_GAP.equals(attribute);
        }

        public MucGapContentRecovery gapContentRecovery(String namespace, long retention) {
            if (!isReconnectGap() || encoded == null) return null;
            try {
                final var state = new JSONObject(encoded).getJSONObject("gapContentRecovery");
                final int attempts = state.getInt("gapLookupAttempts");
                final long lastCapAt = state.getLong("lastGapCapAt");
                final long floor = state.getLong("floor");
                return namespace.equals(state.getString("namespace")) && retention == state.getLong("retention")
                        && Objects.equals(clear, state.optString("clear", null)) && floor >= 0 && attempts >= 0
                        && (attempts == 0 ? lastCapAt == 0 : lastCapAt > 0)
                        ? new MucGapContentRecovery(attempts, lastCapAt, floor) : null;
            } catch (JSONException invalid) {
                return null;
            }
        }

        private boolean matches(JSONObject attributes) {
            return Objects.equals(encoded, attributes.optString(attribute, null))
                    && Objects.equals(clear, attributes.optString(ATTRIBUTE_LAST_CLEAR_HISTORY, null));
        }

        public MucRecoveryProgress progress(long floor, String namespace) {
            return progress(floor, namespace, false);
        }

        public MucRecoveryProgress progress(long floor, String namespace, boolean cursorOnly) {
            try {
                final JSONObject progress = new JSONObject(encoded)
                        .getJSONObject(cursorOnly ? "cursorOnlyProgress" : "progress");
                if (!Objects.equals(clear, progress.optString("clear", null))
                        || !namespace.equals(progress.getString("namespace"))
                        || progress.getLong("floor") < 0 || floor < progress.getLong("floor")) return null;
                final String after = progress.optString("after", null);
                if (after != null && (after.isBlank() || after.length() > 1024)) return null;
                final var pending = pendingPreview(namespace);
                if (pending == null) return null;
                return new MucRecoveryProgress(after, progress.optBoolean("recent"),
                        Math.max(0, progress.getLong("pages")), Math.max(0, progress.optLong("deferredUntil", 0)),
                        progress.optBoolean("rejectedAfter"), progress.optBoolean("rejectedAnchor"), cursorOnly,
                        anchor.getReference() != null
                                && (progress.optBoolean("continuityVerified")
                                    || cursorOnly && namespace.equals(anchor.getArchiveNamespace()))
                                && anchor.getReference().equals(progress.optString("continuityAnchor", null)),
                        cursorOnly && progress.optBoolean("fromRangeFloor") && after != null
                                && floor == progress.getLong("floor"), pending);
            } catch (JSONException invalid) {
                return null;
            }
        }

        /** Null means the replay evidence cannot be interpreted in this archive. */
        public Set<String> pendingPreview(String namespace) {
            if (encoded == null) return Set.of();
            try {
                final var marker = new JSONObject(encoded);
                if (!marker.has("previewReplay")) return Set.of();
                final var record = marker.getJSONObject("previewReplay");
                if (!namespace.equals(record.getString("namespace"))
                        || !Objects.equals(clear, record.optString("clear", null))) return null;
                final var ids = record.getJSONArray("ids");
                if (ids.length() > Config.PAGE_SIZE) return null;
                final Set<String> result = new HashSet<>();
                for (int i = 0; i < ids.length(); i++) {
                    final String id = ids.getString(i);
                    if (id.isBlank() || id.length() > 1024 || !result.add(id)) return null;
                }
                return result;
            } catch (JSONException invalid) {
                return null;
            }
        }

        public Set<String> rejectedCursors(String namespace) {
            final Set<String> ids = new HashSet<>();
            try {
                final var stored = new JSONObject(encoded).optJSONObject("cursorRejections");
                if (stored != null && Objects.equals(clear, stored.optString("clear", null))) {
                    final var values = stored.optJSONArray(namespace);
                    for (int i = 0; values != null && i < values.length(); i++) ids.add(values.getString(i));
                }
            } catch (JSONException invalid) {
                // Older recovery records may contain only progress flags.
            }
            for (boolean cursorOnly : new boolean[]{false, true}) {
                final var old = progress(Long.MAX_VALUE, namespace, cursorOnly);
                if (old == null) continue;
                if (old.rejectedAfter() && old.after() != null) ids.add(old.after());
                if (old.rejectedAnchor() && anchor.getReference() != null
                        && (anchor.getArchiveNamespace() == null || namespace.equals(anchor.getArchiveNamespace()))) {
                    ids.add(anchor.getReference());
                }
            }
            return ids;
        }

        /** Cursors durably checkpointed by a cursor-only forward pass, so a repeated cursor is a boundary. */
        public Set<String> coveredCursors(String namespace) {
            final Set<String> ids = new HashSet<>();
            try {
                final var stored = new JSONObject(encoded).optJSONObject("cursorCoverage");
                if (stored != null && Objects.equals(clear, stored.optString("clear", null))) {
                    final var values = stored.optJSONArray(namespace);
                    for (int i = 0; values != null && i < values.length(); i++) ids.add(values.getString(i));
                }
            } catch (JSONException invalid) {
                // Older recovery records may contain only progress flags.
            }
            return ids;
        }
    }

    public record MucRecoveryProgress(String after, boolean recent, long pages, long deferredUntil,
                                      boolean rejectedAfter, boolean rejectedAnchor, boolean cursorOnly,
                                      boolean continuousFromAnchor, boolean fromRangeFloor, Set<String> pendingPreview) {
        public MucRecoveryProgress(String after, boolean recent, long pages, long deferredUntil,
                                   boolean rejectedAfter, boolean rejectedAnchor, boolean cursorOnly,
                                   boolean continuousFromAnchor) {
            this(after, recent, pages, deferredUntil, rejectedAfter, rejectedAnchor, cursorOnly,
                    continuousFromAnchor, false, Set.of());
        }

        public MucRecoveryProgress(String after, boolean recent, long pages, long deferredUntil,
                                   boolean rejectedAfter, boolean rejectedAnchor) {
            this(after, recent, pages, deferredUntil, rejectedAfter, rejectedAnchor, false, false);
        }

        public MucRecoveryProgress(String after, boolean recent, long pages, long deferredUntil) {
            this(after, recent, pages, deferredUntil, false, false);
        }

        public MucRecoveryProgress(String after, boolean recent, long pages) {
            this(after, recent, pages, 0);
        }
    }

    public boolean persistMucRecoveryLookup(MucRecoveryState expected, String namespace, long floor,
            long retention, String before, Predicate<AttributeWrite> writer) {
        try {
            final var marker = new JSONObject(expected.encoded());
            marker.put("lookup", before == null ? null : new JSONObject().put("namespace", namespace)
                    .put("floor", floor).put("retention", retention).put("clear", expected.clear()).put("before", before));
            return persistAttributes(writer, true, marker.toString(), expected);
        } catch (JSONException invalid) {
            return false;
        }
    }

    public boolean persistMucGapContentRecovery(MucRecoveryState expected, String namespace, long retention,
            MucGapContentRecovery fallback, Predicate<AttributeWrite> writer) {
        if (!expected.isReconnectGap()) return false;
        try {
            final var marker = new JSONObject(expected.encoded());
            marker.put("cursorRejections", encodeCursorRejections(expected, marker, namespace,
                    expected.rejectedCursors(namespace)));
            marker.remove("lookup");
            marker.remove("progress");
            marker.remove("cursorOnlyProgress");
            marker.put("gapContentRecovery", new JSONObject().put("namespace", namespace)
                    .put("retention", retention).put("clear", expected.clear()).put("floor", fallback.floor())
                    .put("gapLookupAttempts", fallback.gapLookupAttempts()).put("lastGapCapAt", fallback.lastGapCapAt()));
            return persistAttributes(writer, true, marker.toString(), expected);
        } catch (JSONException invalid) {
            return false;
        }
    }

    // Gap creation is a checked write on an existing room. It never rewrites the older marker.
    public boolean persistMucReconnectGap(MucRecoveryState older, MamReference start,
                                          Predicate<AttributeWrite> writer) {
        final var empty = new MucRecoveryState(null, older.clear(), start, older.lastClear(),
                ATTRIBUTE_MUC_RECONNECT_GAP);
        return persistAttributes(writer, true, encodeMucRecoveryAnchor(start), empty, older);
    }

    public boolean persistMucRecoveryProgress(MucRecoveryState expected, long floor, String namespace,
            MucRecoveryProgress progress, Predicate<AttributeWrite> writer) {
        return persistMucRecoveryProgress(expected, floor, namespace, progress, null, writer);
    }

    public boolean persistMucRecoveryProgress(MucRecoveryState expected, long floor, String namespace,
            MucRecoveryProgress progress, MucDeferredHistory skipped, Predicate<AttributeWrite> writer) {
        return persistMucRecoveryProgress(expected, floor, namespace, progress, skipped, null, writer);
    }

    public boolean persistMucRecoveryProgress(MucRecoveryState expected, long floor, String namespace,
            MucRecoveryProgress progress, MucDeferredHistory skipped, MamArchiveSegment segment,
            Predicate<AttributeWrite> writer) {
        try {
            final JSONObject value = new JSONObject(encodeMucRecoveryAnchor(expected.anchor()));
            final var previous = new JSONObject(expected.encoded());
            final var rejections = expected.rejectedCursors(namespace);
            value.put("cursorRejections", encodeCursorRejections(expected, previous, namespace, rejections));
            if (progress.cursorOnly() && progress.after() != null && !progress.rejectedAfter()) {
                final var coverage = expected.coveredCursors(namespace);
                if (!coverage.contains(progress.after()) && coverage.size() < 64) {
                    coverage.add(progress.after());
                    value.put("cursorCoverage", encodeCursorCoverage(expected, previous, namespace, coverage));
                }
            }
            value.put("gapContentRecovery", previous.optJSONObject("gapContentRecovery"));
            if (!progress.pendingPreview().isEmpty()) {
                value.put("previewReplay", new JSONObject().put("namespace", namespace)
                        .put("clear", expected.clear()).put("ids", new JSONArray(progress.pendingPreview())));
            }
            final JSONObject data = new JSONObject();
            data.put("after", progress.after());
            data.put("recent", progress.recent());
            data.put("pages", progress.pages());
            data.put("floor", progress.rejectedAfter() && !progress.cursorOnly()
                    ? previous.getJSONObject("progress").getLong("floor") : floor);
            data.put("clear", expected.clear());
            data.put("namespace", namespace);
            if (progress.deferredUntil() > 0) data.put("deferredUntil", progress.deferredUntil());
            if (progress.rejectedAfter()) data.put("rejectedAfter", true);
            if (progress.rejectedAnchor()) data.put("rejectedAnchor", true);
            if (progress.continuousFromAnchor()) {
                data.put("continuityAnchor", expected.anchor().getReference());
                data.put("continuityVerified", true);
            }
            if (progress.fromRangeFloor()) data.put("fromRangeFloor", true);
            if (progress.cursorOnly()) {
                // A server cursor orders results but cannot establish the age of the covered interval.
                value.put("progress", previous.optJSONObject("progress"));
                value.put("cursorOnlyProgress", data);
            } else {
                value.put("progress", data);
            }
            return persistAttributes(writer, true, value.toString(), expected, null,
                    appendDeferredHistory(skipped), appendMucArchiveCoverage(segment));
        } catch (JSONException invalid) {
            throw new IllegalStateException("Cannot encode MUC recovery progress", invalid);
        }
    }

    public boolean rejectMucRecoveryCursor(MucRecoveryState expected, String namespace, String cursor,
                                           Predicate<AttributeWrite> writer) {
        try {
            final var value = new JSONObject(expected.encoded());
            final var ids = expected.rejectedCursors(namespace);
            if (!ids.contains(cursor) && ids.size() >= 64) return false;
            ids.add(cursor);
            value.put("cursorRejections", encodeCursorRejections(expected, value, namespace, ids));
            return persistAttributes(writer, true, value.toString(), expected);
        } catch (JSONException invalid) {
            return false;
        }
    }

    private static JSONObject encodeCursorRejections(MucRecoveryState expected, JSONObject value,
            String namespace, Set<String> ids) throws JSONException {
        var stored = value.optJSONObject("cursorRejections");
        if (stored != null && !Objects.equals(expected.clear(), stored.optString("clear", null))) stored = null;
        if (ids.isEmpty()) return stored;
        if (stored == null) stored = new JSONObject().put("clear", expected.clear());
        return stored.put(namespace, new org.json.JSONArray(ids.stream().sorted().collect(Collectors.toList())));
    }

    private static JSONObject encodeCursorCoverage(MucRecoveryState expected, JSONObject value,
            String namespace, Set<String> ids) throws JSONException {
        var stored = value.optJSONObject("cursorCoverage");
        if (stored != null && !Objects.equals(expected.clear(), stored.optString("clear", null))) stored = null;
        if (ids.isEmpty()) return stored;
        if (stored == null) stored = new JSONObject().put("clear", expected.clear());
        return stored.put(namespace, new org.json.JSONArray(ids.stream().sorted().collect(Collectors.toList())));
    }

    public boolean clearMucRecovery(MucRecoveryState expected, Predicate<AttributeWrite> writer) {
        return clearMucRecovery(expected, null, writer);
    }

    public boolean clearMucRecovery(MucRecoveryState expected, MucDeferredHistory skipped, Predicate<AttributeWrite> writer) {
        return clearMucRecovery(expected, skipped, null, null, 0, writer);
    }

    public boolean clearMucRecovery(MucRecoveryState expected, MucDeferredHistory skipped, MamArchiveSegment segment,
            String namespace, long retention, Predicate<AttributeWrite> writer) {
        try {
            return persistAttributes(writer, true, null, expected, null,
                    appendDeferredHistory(skipped), appendMucArchiveCoverage(segment, namespace, retention));
        } catch (JSONException invalid) {
            return false;
        }
    }

    public void setMucRecoveryAnchor(final MamReference start) {
        setAttribute(ATTRIBUTE_MUC_RECOVERY_ANCHOR, encodeMucRecoveryAnchor(start));
    }

    private String encodeMucRecoveryAnchor(MamReference start) {
        if (start == null) return null;
        try {
            final JSONObject value = new JSONObject();
            value.put("account", account.getUuid());
            value.put("room", contactJid.asBareJid().toString());
            value.put("time", start.getTimestamp());
            if (start.getReference() != null) value.put("id", start.getReference());
            if (start.getArchiveNamespace() != null) value.put("anchorNamespace", start.getArchiveNamespace());
            return value.toString();
        } catch (JSONException invalid) {
            throw new IllegalStateException("Cannot encode MUC recovery anchor", invalid);
        }
    }

    /** Snapshot a room cursor before the next stream starts delivering its live tail. */
    public record MucDisconnectBoundary(String uuid, MamReference cursor) {}

    public MucDisconnectBoundary getMucDisconnectBoundary() {
        synchronized (messages) {
            for (int index = messages.size() - 1; index >= 0; --index) {
                final Message message = messages.get(index);
                final String id = message.getServerMsgId();
                if (id != null && !id.isBlank() && id.length() <= 1024 && !message.isPrivateMessage()
                        && !message.isDeleted() && !message.isRetracted() && !message.isModerated()) {
                    return new MucDisconnectBoundary(message.getUuid(),
                            new MamReference(message.getTimeSent(), id, message.getMamCursorNamespace()));
                }
            }
            return null;
        }
    }

    public MamReference getLastMessageTransmitted() {
        final MamReference lastClear = getLastClearHistory();
        MamReference lastReceived = new MamReference(0);
        synchronized (this.messages) {
            for (int i = this.messages.size() - 1; i >= 0; --i) {
                final Message message = this.messages.get(i);
                if (message.isPrivateMessage()) {
                    continue; // it's unsafe to use private messages as anchor. They could be coming
                    // from user archive
                }
                if (message.getStatus() == Message.STATUS_RECEIVED
                        || message.isCarbon()
                        || message.getServerMsgId() != null) {
                    lastReceived =
                            new MamReference(message.getTimeSent(), message.getServerMsgId(),
                                    message.getMamCursorNamespace());
                    break;
                }
            }
        }
        return MamReference.max(lastClear, lastReceived);
    }

    public void setMutedTill(long value) {
        this.setAttribute(ATTRIBUTE_MUTED_TILL, String.valueOf(value));
    }

    public boolean isMuted() {
        return System.currentTimeMillis() < this.getLongAttribute(ATTRIBUTE_MUTED_TILL, 0);
    }

    public void setNotificationThrottlingPeriod(long value) {
        this.setAttribute(ATTRIBUTE_NOTIFICATIONS_THROTTLING_PERIOD, String.valueOf(value));
    }

    public long getNotificationThrottlingPeriod() {
        return this.getLongAttribute(ATTRIBUTE_NOTIFICATIONS_THROTTLING_PERIOD, -2);
    }

    public boolean alwaysNotify() {
        return mode == MODE_SINGLE
                || getBooleanAttribute(
                        ATTRIBUTE_ALWAYS_NOTIFY,
                        Config.ALWAYS_NOTIFY_BY_DEFAULT || isPrivateAndNonAnonymous());
    }

    public boolean isMucExplicitlyLeft() {
        return mode == MODE_MULTI
                && nextCounterpart == null
                && getBooleanAttribute(ATTRIBUTE_MUC_EXPLICITLY_LEFT, false);
    }

    public boolean setMucExplicitlyLeft(final boolean explicitlyLeft) {
        return setAttribute(ATTRIBUTE_MUC_EXPLICITLY_LEFT, explicitlyLeft);
    }

    public boolean setAttribute(String key, boolean value) {
        return setAttribute(key, String.valueOf(value));
    }

    private boolean setAttribute(String key, long value) {
        return setAttribute(key, Long.toString(value));
    }

    private boolean setAttribute(String key, int value) {
        return setAttribute(key, String.valueOf(value));
    }

    public boolean setAttribute(String key, String value) {
        final long wait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_WAIT);
        synchronized (attributesLock) {
            UiPerformanceDiagnostics.end(wait);
            final long hold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_HOLD);
            try {
                try {
                    if (value == null) {
                        if (this.attributes.has(key)) {
                            replaceAttribute(key, null);
                            return true;
                        } else {
                            return false;
                        }
                    } else {
                        final String prev = this.attributes.optString(key, null);
                        replaceAttribute(key, value);
                        return !value.equals(prev);
                    }
                } catch (JSONException e) {
                    throw new AssertionError(e);
                }
            } finally {
                UiPerformanceDiagnostics.end(hold);
            }
        }
    }

    public boolean setAttribute(String key, List<Jid> jids) {
        JSONArray array = new JSONArray();
        for (Jid jid : jids) {
            array.put(jid.asBareJid().toString());
        }
        final long wait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_WAIT);
        synchronized (attributesLock) {
            UiPerformanceDiagnostics.end(wait);
            final long hold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.ATTRIBUTES_HOLD);
            try {
                try {
                    replaceAttribute(key, array);
                    return true;
                } catch (JSONException e) {
                    return false;
                }
            } finally {
                UiPerformanceDiagnostics.end(hold);
            }
        }
    }

    public String getAttribute(String key) {
        return attributes.optString(key, null);
    }

    private List<Jid> getJidListAttribute(String key) {
        ArrayList<Jid> list = new ArrayList<>();
        final JSONArray array = attributes.optJSONArray(key);
        if (array != null) {
            try {
                for (int i = 0; i < array.length(); ++i) {
                    try {
                        list.add(Jid.of(array.getString(i)));
                    } catch (IllegalArgumentException ignored) { }
                }
            } catch (JSONException ignored) { }
        }
        return list;
    }

    private int getIntAttribute(String key, int defaultValue) {
        String value = this.getAttribute(key);
        if (value == null) {
            return defaultValue;
        } else {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }
    }

    public long getLongAttribute(String key, long defaultValue) {
        String value = this.getAttribute(key);
        if (value == null) {
            return defaultValue;
        } else {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }
    }

    public boolean getBooleanAttribute(String key, boolean defaultValue) {
        String value = this.getAttribute(key);
        if (value == null) {
            return defaultValue;
        } else {
            return Boolean.parseBoolean(value);
        }
    }

    public void add(Message message) {
        String res1 = message.getCounterpart() == null ? null : message.getCounterpart().getResource();
        String res2 = nextCounterpart == null ? null : nextCounterpart.getResource();

        boolean added = false;
        if (nextCounterpart == null) {
            if (!message.isPrivateMessage() && message.encryption != Message.ENCRYPTION_OTR) {
                {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
                    if (!replaceResidentMucInstance(message)) {
                        this.messages.add(message);
                    }
                    attachMucUnread(message);
                    actualizeReplyMessages(this.messages, List.of(message));
                    added = true;

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
            }
        } else {
            if ((message.isPrivateMessage() || message.encryption == Message.ENCRYPTION_OTR) && Objects.equals(res1, res2)) {
                {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
                    this.messages.add(message);
                    attachMucUnread(message);
                    actualizeReplyMessages(this.messages, List.of(message));
                    added = true;

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
            }
        }
        if (added) {
            markTimelineChanged();
        }
    }

    /**
     * A MUC archive catch-up can deliver old messages while newer live messages are present.
     * Keep the canonical timeline ordered at publication time, not only at the next MAM fin.
     * Normal sends, live messages, private chats and reverse history keep their existing paths.
     */
    public void addMucCatchupMessage(final Message message) {
        addMucCatchupMessage(message, null);
    }

    public boolean addMucCatchupMessage(final Message message, final MamReference expectedClear) {
        if (mode != MODE_MULTI || nextCounterpart != null
                || message.isPrivateMessage() || message.encryption == Message.ENCRYPTION_OTR) {
            return false;
        }
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            if (expectedClear != null) {
                final MamReference current = getLastClearHistory();
                if (current.getTimestamp() != expectedClear.getTimestamp()
                        || !Objects.equals(current.getReference(), expectedClear.getReference())) return false;
            }
            // Pages are ordered after fin. Walk backwards only across newer live messages;
            // the common in-order path is an O(1) append. Equal timestamps remain stable.
            if (findMessageWithUuid(message.getUuid()) != null) return false;
            int index = this.messages.size();
            while (index > 0 && this.messages.get(index - 1).getTimeSent() > message.getTimeSent()) {
                --index;
            }
            this.messages.add(index, message);
            attachMucUnread(message);
            actualizeReplyMessages(this.messages, List.of(message));

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        markTimelineChanged();
        return true;
    }

    public void prepend(int offset, Message message) {
        String res1 = message.getCounterpart() == null ? null : message.getCounterpart().getResource();
        String res2 = nextCounterpart == null ? null : nextCounterpart.getResource();

        List<Message> properListToAdd;

        if (!historyPartMessages.isEmpty()) {
            properListToAdd = historyPartMessages;
        } else {
            properListToAdd = this.messages;
        }

        boolean added = false;
        if (nextCounterpart == null) {
            if (!message.isPrivateMessage() && message.encryption != Message.ENCRYPTION_OTR) {
                synchronized (this.messages) {
                    properListToAdd.add(Math.min(offset, properListToAdd.size()), message);
                    if (properListToAdd == this.messages) attachMucUnread(message);
                    actualizeReplyMessages(properListToAdd, List.of(message));
                    added = true;
                }
            }
        } else {
            if ((message.isPrivateMessage() || message.encryption == Message.ENCRYPTION_OTR) && Objects.equals(res1, res2)) {
                synchronized (this.messages) {
                    properListToAdd.add(Math.min(offset, properListToAdd.size()), message);
                    actualizeReplyMessages(properListToAdd, List.of(message));
                    added = true;
                }
            }
        }

        synchronized (this.messages) {
            if (!historyPartMessages.isEmpty() && hasDuplicateMessage(historyPartMessages.get(historyPartMessages.size() - 1))) {
                final List<Message> additions = tracksMucUnread()
                        ? deduplicateMucLoad(historyPartMessages) : historyPartMessages;
                messages.addAll(0, additions);
                additions.forEach(this::attachMucUnread);
                actualizeReplyMessages(messages, List.of(message));
                jumpToLatest();
            }
        }
        if (added) {
            markTimelineChanged();
        }
    }

    public void addAll(int index, List<Message> messages, boolean fromPagination) {
        if (messages.isEmpty()) return;

        List<Message> newM = new ArrayList<>();

        if (nextCounterpart == null) {
            for(Message m : messages) {
                if (!m.isPrivateMessage() && m.encryption != Message.ENCRYPTION_OTR) {
                    newM.add(m);
                }
            }

        } else {
            for(Message m : messages) {
                String res1 = m.getCounterpart() == null ? null : m.getCounterpart().getResource();
                String res2 = nextCounterpart == null ? null : nextCounterpart.getResource();


                if ((m.isPrivateMessage() || m.encryption == Message.ENCRYPTION_OTR) && Objects.equals(res1, res2)) {
                    newM.add(m);
                }
            }

        }

        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            List<Message> properListToAdd;

            if (fromPagination && !historyPartMessages.isEmpty() && checkIsMergeable(newM)) {
                historyPartMessages.addAll(newM);
                newM = filterExisted(historyPartMessages);
                index = 0;
                jumpToLatest();
            }

            if (fromPagination && !historyPartMessages.isEmpty()) {
                properListToAdd = historyPartMessages;
            } else {
                properListToAdd = this.messages;
            }

            if (properListToAdd == this.messages && tracksMucUnread()) newM = deduplicateMucLoad(newM);
            final boolean added;
            if (index == -1) {
                added = properListToAdd.addAll(newM);
            } else {
                properListToAdd.addAll(index, newM);
                added = !newM.isEmpty();
            }

            if (properListToAdd == this.messages) newM.forEach(this::attachMucUnread);
            actualizeReplyMessages(properListToAdd, messages);
            if (added) {
                markTimelineChanged();
            }

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
    }

    // Caller holds messages. The parser persists a row before it publishes it here, so a concurrent
    // database page can already have made the same row resident as a different instance. A uuid is
    // one logical message: keep a single entry and let the live instance own it, because the caller
    // keeps mutating that instance (downloads, unread state, protected body).
    private boolean replaceResidentMucInstance(final Message message) {
        final String uuid = message.getUuid();
        // Rows without a uuid (status rows) have no identity to compare.
        if (!tracksMucUnread() || uuid == null) return false;
        for (int i = messages.size() - 1; i >= 0; --i) {
            final Message resident = messages.get(i);
            if (resident == message) return true;
            if (uuid.equals(resident.getUuid())) {
                messages.set(i, message);
                return true;
            }
        }
        return false;
    }

    // Caller holds messages.
    private List<Message> deduplicateMucLoad(List<Message> additions) {
        final Set<String> residentIds = new HashSet<>();
        for (Message resident : messages) residentIds.add(resident.getUuid());
        final List<Message> unique = new ArrayList<>(additions.size());
        for (Message message : additions) {
            if (residentIds.add(message.getUuid())) unique.add(message);
        }
        return unique;
    }

    private void actualizeReplyMessages(List<Message> mainList, List<Message> messages) {
        for (Message m : mainList) {
            if (m.isReplyRestoredFromDb()) {
                Element reply = m.getReplyOrReaction();

                if (reply == null) {
                    continue;
                }

                String replyId = reply.getAttribute("id");

                for (Message rep : messages) {
                    if (replyId.equals(rep.getServerMsgId())) {
                        m.setReplyMessage(rep, false);
                        break;
                    }

                    if (replyId.equals(rep.getRemoteMsgId())) {
                        m.setReplyMessage(rep, false);
                        break;
                    }

                    if (replyId.equals(rep.getUuid())) {
                        m.setReplyMessage(rep, false);
                        break;
                    }
                }
            }
        }
    }

    public void expireOldMessages(long timestamp) {
        boolean changed;
        synchronized (this.messages) {
            changed = detachedMucUnread.values().removeIf(time -> time < timestamp);
            for (ListIterator<Message> iterator = this.messages.listIterator();
                    iterator.hasNext(); ) {
                if (iterator.next().getTimeSent() < timestamp) {
                    iterator.remove();
                    changed = true;
                }
            }
            untieMessages();
        }
        if (changed) {
            markTimelineChanged();
        }
    }

    public void sort() {
        {
        final long __uiWait = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_WAIT);
        synchronized (this.messages) {
        UiPerformanceDiagnostics.end(__uiWait);
        final long __uiHold = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.MESSAGES_HOLD);
        try {
            Collections.sort(
                    this.messages,
                    (left, right) -> {
                        if (left.getTimeSent() < right.getTimeSent()) {
                            return -1;
                        } else if (left.getTimeSent() > right.getTimeSent()) {
                            return 1;
                        } else {
                            return 0;
                        }
                    });
            untieMessages();

        } finally { UiPerformanceDiagnostics.end(__uiHold); }
        }
        }
        markTimelineChanged();
    }

    public void jumpToHistoryPart(List<Message> messages) {
        final boolean wasInHistoryPart = !historyPartMessages.isEmpty();
        historyPartMessages.clear();

        if (checkIsMergeable(messages)) {
            addAll(0, filterExisted(messages), false);
        } else {
            historyPartMessages.addAll(messages);
        }
        if (wasInHistoryPart || !historyPartMessages.isEmpty()) {
            markTimelineChanged();
        }
    }

    public void jumpToLatest() {
        if (!historyPartMessages.isEmpty()) {
            markTimelineChanged();
        }
        historyPartMessages.clear();
    }

    public boolean isInHistoryPart() {
        return !historyPartMessages.isEmpty();
    }

    private boolean checkIsMergeable(List<Message> messages) {
        if (messages.isEmpty()) return true;
        return findDuplicateMessage(messages.get(messages.size() - 1)) != null;
    }

    private List<Message> filterExisted(List<Message> messages) {
        if (messages.isEmpty()) return Collections.emptyList();

        List<Message> result = new ArrayList<>();

        for (Message m : messages) {
            if (findDuplicateMessage(m) == null) {
                result.add(m);
            }
        }

        return result;
    }

    private void untieMessages() {
        for (Message message : this.messages) {
            message.untie();
        }
    }

    public int unreadCount() {
        synchronized (this.messages) {
            int count = 0;
            if (tracksMucUnread()) {
                count = detachedMucUnread.size();
                for (Message message : messages) {
                    if (countsAsMucUnread(message)) ++count;
                }
                return count;
            }
            for (final Message message : Lists.reverse(this.messages)) {
                if (message.isRead()) {
                    if (message.getType() == Message.TYPE_RTP_SESSION) {
                        continue;
                    }
                    return count;
                }
                ++count;
            }
            return count;
        }
    }

    public int receivedMessagesCount() {
        int count = 0;
        synchronized (this.messages) {
            for (Message message : messages) {
                if (message.getStatus() == Message.STATUS_RECEIVED) {
                    ++count;
                }
            }
        }
        return count;
    }

    public int sentMessagesCount() {
        int count = 0;
        synchronized (this.messages) {
            for (Message message : messages) {
                if (message.getStatus() != Message.STATUS_RECEIVED) {
                    ++count;
                }
            }
        }
        return count;
    }

    public boolean isWithStranger() {
        final Contact contact = getContact();
        return mode == MODE_SINGLE
                && !contact.isOwnServer()
                && !contact.showInContactList()
                && !contact.isSelf()
                && !(contact.getJid().isDomainJid() && JidHelper.isQuicksyDomain(contact.getJid()))
                && sentMessagesCount() == 0;
    }

    public int getReceivedMessagesCountSinceUuid(String uuid) {
        if (uuid == null) {
            return 0;
        }
        int count = 0;
        synchronized (this.messages) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                final Message message = messages.get(i);
                if (uuid.equals(message.getUuid())) {
                    return count;
                }
                if (message.getStatus() <= Message.STATUS_RECEIVED) {
                    ++count;
                }
            }
        }
        return 0;
    }

    @Override
    public int getAvatarBackgroundColor() {
        return UIHelper.getColorForName(getName().toString());
    }

    @Override
    public String getAvatarName() {
        return getName().toString();
    }

    public void setDisplayState(final String stanzaId) {
        this.displayState = stanzaId;
    }

    public String getDisplayState() {
        return this.displayState;
    }

    public void setCurrentTab(int tab) {
        mCurrentTab = tab;
    }

    public int getCurrentTab() {
        if (mCurrentTab >= 0) return mCurrentTab;

        if (!isRead() || getContact().resourceWhichSupport(Namespace.COMMANDS) == null) {
            return 0;
        }

        return 1;
    }

    public void refreshSessions() {
        pagerAdapter.refreshSessions();
    }

    public void startCommand(Element command, XmppConnectionService xmppConnectionService, Context activityContext) {
        pagerAdapter.startCommand(command, xmppConnectionService, activityContext);
    }

    public void setupViewPager(ViewPager pager, TabLayout tabs, Conversation oldConversation) {
        pagerAdapter.setupViewPager(pager, tabs, oldConversation);
    }

    public void showViewPager() {
        pagerAdapter.show();
    }

    public void hideViewPager() {
        pagerAdapter.hide();
    }


    public interface OnMessageFound {
        void onMessageFound(final Message message);
    }

    public static class Draft {
        private final String message;
        private final long timestamp;

        private Draft(String message, long timestamp) {
            this.message = message;
            this.timestamp = timestamp;
        }

        public long getTimestamp() {
            return timestamp;
        }

        public String getMessage() {
            return message;
        }
    }

    public interface ConversationPage {
        public String getTitle();
        public String getNode();
        public View inflateUi(Context context, Consumer<ConversationPage> remover);
        public View getView();
        public void refresh();
    }

    public class ConversationPagerAdapter extends PagerAdapter {
        protected ViewPager mPager = null;
        protected TabLayout mTabs = null;
        ArrayList<ConversationPage> sessions = null;
        protected View page1 = null;
        protected View page2 = null;

        public void setupViewPager(ViewPager pager, TabLayout tabs, Conversation oldConversation) {
            mPager = pager;
            mTabs = tabs;

            if (oldConversation != null) {
                oldConversation.pagerAdapter.mPager = null;
                oldConversation.pagerAdapter.mTabs = null;
            }

            if (mPager == null) {
                page1 = null;
                page2 = null;
                return;
            }
            if (sessions != null) show();

            if (pager.getChildAt(0) != null) page1 = pager.getChildAt(0);
            if (pager.getChildAt(1) != null) page2 = pager.getChildAt(1);
            if (page2 != null && page2.findViewById(R.id.commands_view) == null) {
                page1 = null;
                page2 = null;
            }
            if (page1 == null) page1 = oldConversation.pagerAdapter.page1;
            if (page2 == null) page2 = oldConversation.pagerAdapter.page2;
            if (page1 == null || page2 == null) {
                throw new IllegalStateException("page1 or page2 were not present as child or in model?");
            }
            pager.removeView(page1);
            pager.removeView(page2);
            pager.setAdapter(this);
            tabs.setupWithViewPager(mPager);
            pager.post(() -> pager.setCurrentItem(getCurrentTab()));

            mPager.addOnPageChangeListener(new ViewPager.OnPageChangeListener() {
                public void onPageScrollStateChanged(int state) { }
                public void onPageScrolled(int position, float positionOffset, int positionOffsetPixels) { }

                public void onPageSelected(int position) {
                    setCurrentTab(position);
                }
            });
        }

        public void show() {
            if (sessions == null) {
                sessions = new ArrayList<>();
                notifyDataSetChanged();
            }

            if (mTabs != null) mTabs.setVisibility(View.VISIBLE);
        }

        public void hide() {
            if (sessions != null && !sessions.isEmpty()) return; // Do not hide during active session
            if (mPager != null) mPager.setCurrentItem(0);
            if (mTabs != null) mTabs.setVisibility(View.GONE);

            sessions = null;
            notifyDataSetChanged();
        }

        public void refreshSessions() {
            if (sessions == null) return;

            for (ConversationPage session : sessions) {
                session.refresh();
            }
        }

        public void startCommand(Element command, XmppConnectionService xmppConnectionService, Context activityContext) {
            show();
            CommandSession session = new CommandSession(command.getAttribute("name"), command.getAttribute("node"), xmppConnectionService, activityContext);

            final Iq packet = new Iq(Iq.Type.SET);
            packet.setTo(command.getAttributeAsJid("jid"));
            final Element c = packet.addChild("command", Namespace.COMMANDS);
            c.setAttribute("node", command.getAttribute("node"));
            c.setAttribute("action", "execute");

            final TimerTask task = new TimerTask() {
                @Override
                public void run() {
                    if (session.closed) {
                        return;
                    }
                    if (getAccount().getStatus() != Account.State.ONLINE) {
                        final TimerTask self = this;
                        new Timer().schedule(new TimerTask() {
                            @Override
                            public void run() {
                                self.run();
                            }
                        }, 1000);
                    } else {
                        session.lastRequestPacket = packet;
                        xmppConnectionService.sendIqPacket(
                                getAccount(), packet, session::updateWithResponse, 120L);
                    }
                }
            };

            task.run();

            sessions.add(session);
            notifyDataSetChanged();
            if (mPager != null) mPager.setCurrentItem(getCount() - 1);
        }

        public void removeSession(ConversationPage session) {
            if (session instanceof CommandSession) {
                ((CommandSession) session).closeSession();
            }
            sessions.remove(session);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Object instantiateItem(@NonNull ViewGroup container, int position) {
            if (position == 0) {
                if (page1 != null && page1.getParent() != null) {
                    ((ViewGroup) page1.getParent()).removeView(page1);
                }
                container.addView(page1);
                return page1;
            }
            if (position == 1) {
                if (page2 != null && page2.getParent() != null) {
                    ((ViewGroup) page2.getParent()).removeView(page2);
                }
                container.addView(page2);
                return page2;
            }

            ConversationPage session = sessions.get(position-2);
            View v = session.inflateUi(container.getContext(), (s) -> removeSession(s));
            if (v != null && v.getParent() != null) {
                ((ViewGroup) v.getParent()).removeView(v);
            }
            container.addView(v);
            return session;
        }

        @Override
        public void destroyItem(@NonNull ViewGroup container, int position, Object o) {
            if (position < 2) {
                container.removeView((View) o);
                return;
            }

            container.removeView(((ConversationPage) o).getView());
        }

        @Override
        public int getItemPosition(Object o) {
            if (mPager != null) {
                if (o == page1) return PagerAdapter.POSITION_UNCHANGED;
                if (o == page2) return PagerAdapter.POSITION_UNCHANGED;
            }

            int pos = sessions == null ? -1 : sessions.indexOf(o);
            if (pos < 0) return PagerAdapter.POSITION_NONE;
            return pos + 2;
        }

        @Override
        public int getCount() {
            if (sessions == null) return 1;

            int count = 2 + sessions.size();
            if (mTabs == null) return count;

            if (count > 2) {
                mTabs.setTabMode(TabLayout.MODE_SCROLLABLE);
            } else {
                mTabs.setTabMode(TabLayout.MODE_FIXED);
            }
            return count;
        }

        @Override
        public boolean isViewFromObject(@NonNull View view, @NonNull Object o) {
            if (view == o) return true;

            if (o instanceof ConversationPage) {
                return ((ConversationPage) o).getView() == view;
            }

            return false;
        }

        @Nullable
        @Override
        public CharSequence getPageTitle(int position) {
            final Context context =
                    mPager != null
                            ? mPager.getContext()
                            : (page1 != null ? page1.getContext() : null);
            switch (position) {
                case 0:
                    return context == null
                            ? super.getPageTitle(position)
                            : context.getString(R.string.command_tab_conversation);
                case 1:
                    return context == null
                            ? super.getPageTitle(position)
                            : context.getString(R.string.command_tab_commands);
                default:
                    ConversationPage session = sessions.get(position-2);
                    if (session == null) return super.getPageTitle(position);
                    return session.getTitle();
            }
        }

        class CommandSession extends RecyclerView.Adapter<CommandSession.ViewHolder> implements ConversationPage {
            abstract class ViewHolder<T extends ViewDataBinding> extends RecyclerView.ViewHolder {
                protected T binding;

                public ViewHolder(T binding) {
                    super(binding.getRoot());
                    this.binding = binding;
                }

                abstract public void bind(Item el);

                protected void setTextOrHide(TextView v, Optional<String> s) {
                    if (s == null || !s.isPresent()) {
                        v.setVisibility(View.GONE);
                    } else {
                        v.setVisibility(View.VISIBLE);
                        v.setText(s.get());
                    }
                }

                protected void setupInputType(Element field, TextView textinput, TextInputLayout layout) {
                    int flags = 0;
                    if (layout != null) layout.setEndIconMode(TextInputLayout.END_ICON_NONE);
                    textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT);

                    String type = field.getAttribute("type");
                    if (type != null) {
                        if (type.equals("text-multi") || type.equals("jid-multi")) {
                            flags |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
                        }

                        textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT);

                        if (type.equals("jid-single") || type.equals("jid-multi")) {
                            textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
                        }

                        if (type.equals("text-private")) {
                            textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                            if (layout != null) layout.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
                        }
                    }

                    Element validate = field.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                    if (validate == null) return;
                    String datatype = validate.getAttribute("datatype");
                    if (datatype == null) return;

                    if (datatype.equals("xs:integer") || datatype.equals("xs:int") || datatype.equals("xs:long") || datatype.equals("xs:short") || datatype.equals("xs:byte")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                    }

                    if (datatype.equals("xs:decimal") || datatype.equals("xs:double")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                    }

                    if (datatype.equals("xs:date")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_DATE);
                    }

                    if (datatype.equals("xs:dateTime")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_NORMAL);
                    }

                    if (datatype.equals("xs:time")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
                    }

                    if (datatype.equals("xs:anyURI")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                    }

                    if (datatype.equals("html:tel")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_PHONE);
                    }

                    if (datatype.equals("html:email")) {
                        textinput.setInputType(flags | InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
                    }
                }

                protected String formatValue(String datatype, String value, boolean compact) {
                    if ("xs:dateTime".equals(datatype)) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            ZonedDateTime zonedDateTime = null;
                            try {
                                zonedDateTime = ZonedDateTime.parse(value, DateTimeFormatter.ISO_DATE_TIME);
                            } catch (final DateTimeParseException e) {
                                try {
                                    DateTimeFormatter almostIso = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm[:ss] X");
                                    zonedDateTime = ZonedDateTime.parse(value, almostIso);
                                } catch (final DateTimeParseException e2) {
                                }
                            }
                            if (zonedDateTime == null) return value;
                            ZonedDateTime localZonedDateTime = zonedDateTime.withZoneSameInstant(ZoneId.systemDefault());
                            DateTimeFormatter outputFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);
                            return localZonedDateTime.toLocalDateTime().format(outputFormat);
                        } else {
                            return value;
                        }
                    }

                    if ("html:tel".equals(datatype) && !compact) {
                        return PhoneNumberUtils.formatNumber(value, value, null);
                    }

                    return value;
                }
            }

            class ErrorViewHolder extends ViewHolder<CommandNoteBinding> {
                public ErrorViewHolder(CommandNoteBinding binding) { super(binding); }

                @Override
                public void bind(Item iq) {
                    binding.errorIcon.setVisibility(View.VISIBLE);

                    if (iq.el instanceof Iq
                            && ((Iq) iq.el).getType() == Iq.Type.TIMEOUT) {
                        binding.message.setText(R.string.command_timeout);
                        return;
                    }

                    Element error = iq.el.findChild("error");
                    if (error == null) return;
                    String text = error.findChildContent("text", "urn:ietf:params:xml:ns:xmpp-stanzas");
                    if (text == null || text.equals("")) {
                        text = error.getChildren().get(0).getName();
                    }
                    binding.message.setText(text);
                }
            }

            class NoteViewHolder extends ViewHolder<CommandNoteBinding> {
                public NoteViewHolder(CommandNoteBinding binding) { super(binding); }

                @Override
                public void bind(Item note) {
                    binding.message.setText(note.el.getContent());

                    String type = note.el.getAttribute("type");
                    if (type != null && type.equals("error")) {
                        binding.errorIcon.setVisibility(View.VISIBLE);
                    }
                }
            }

            class ResultFieldViewHolder extends ViewHolder<CommandResultFieldBinding> {
                public ResultFieldViewHolder(CommandResultFieldBinding binding) { super(binding); }

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    setTextOrHide(binding.label, field.getLabel());
                    setTextOrHide(binding.desc, field.getDesc());

                    Element media = field.el.findChild("media", "urn:xmpp:media-element");
                    if (media == null) {
                        binding.mediaImage.setVisibility(View.GONE);
                    } else {
                        for (Element uriEl : media.getChildren()) {
                            if (!"uri".equals(uriEl.getName())) continue;
                            if (!"urn:xmpp:media-element".equals(uriEl.getNamespace())) continue;
                            String mimeType = uriEl.getAttribute("type");
                            String uriS = uriEl.getContent();
                            if (mimeType == null || uriS == null) continue;
                            Uri uri = Uri.parse(uriS);
                            if (mimeType.startsWith("image/") && "https".equals(uri.getScheme())) {
                                binding.mediaImage.setVisibility(View.VISIBLE);

                                Glide.with(binding.getRoot().getContext())
                                        .load(uri)
                                        .centerCrop()
                                        .into(binding.mediaImage);
                            }
                        }
                    }

                    Element validate = field.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                    String datatype = validate == null ? null : validate.getAttribute("datatype");

                    ArrayAdapter<Option> values = new ArrayAdapter<>(binding.getRoot().getContext(), R.layout.simple_list_item);
                    for (Element el : field.el.getChildren()) {
                        if (el.getName().equals("value") && el.getNamespace().equals("jabber:x:data")) {
                            values.add(new Option(el.getContent(), formatValue(datatype, el.getContent(), false)));
                        }
                    }
                    binding.values.setAdapter(values);
                    justifyListViewHeightBasedOnChildren(binding.values);

                    if (field.getType().equals(Optional.of("jid-single")) || field.getType().equals(Optional.of("jid-multi"))) {
                        binding.values.setOnItemClickListener((arg0, arg1, pos, id) -> {
                            new FixedURLSpan("xmpp:" + Jid.of(values.getItem(pos).getValue()).toString(), account).onClick(binding.values);
                        });
                    } else if ("xs:anyURI".equals(datatype)) {
                        binding.values.setOnItemClickListener((arg0, arg1, pos, id) -> {
                            new FixedURLSpan(values.getItem(pos).getValue(), account).onClick(binding.values);
                        });
                    } else if ("html:tel".equals(datatype)) {
                        binding.values.setOnItemClickListener((arg0, arg1, pos, id) -> {
                            try {
                                new FixedURLSpan("tel:" + PhoneNumberUtilWrapper.normalize(binding.getRoot().getContext(), values.getItem(pos).getValue()), account).onClick(binding.values);
                            } catch (final IllegalArgumentException | NumberParseException | NullPointerException e) { }
                        });
                    }

                    binding.values.setOnItemLongClickListener((arg0, arg1, pos, id) -> {
                        if (ShareUtil.copyTextToClipboard(binding.getRoot().getContext(), values.getItem(pos).getValue(), R.string.message)) {
                            Toast.makeText(binding.getRoot().getContext(), R.string.message_copied_to_clipboard, Toast.LENGTH_SHORT).show();
                        }
                        return true;
                    });
                }

                private void justifyListViewHeightBasedOnChildren (ListView listView) {
                    ListAdapter adapter = listView.getAdapter();

                    if (adapter == null) {
                        return;
                    }
                    ViewGroup vg = listView;
                    int totalHeight = 0;
                    for (int i = 0; i < adapter.getCount(); i++) {
                        View listItem = adapter.getView(i, null, vg);
                        listItem.measure(0, 0);
                        totalHeight += listItem.getMeasuredHeight();
                    }

                    ViewGroup.LayoutParams par = listView.getLayoutParams();
                    par.height = totalHeight + (listView.getDividerHeight() * (adapter.getCount() - 1));
                    listView.setLayoutParams(par);
                    listView.requestLayout();
                }
            }

            class ResultCellViewHolder extends ViewHolder<CommandResultCellBinding> {
                public ResultCellViewHolder(CommandResultCellBinding binding) { super(binding); }

                @Override
                public void bind(Item item) {
                    Cell cell = (Cell) item;

                    if (cell.el == null) {
                        binding.text.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
                        setTextOrHide(binding.text, cell.reported.getLabel());
                    } else {
                        Element validate = cell.reported.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                        String datatype = validate == null ? null : validate.getAttribute("datatype");
                        String value = formatValue(datatype, cell.el.findChildContent("value", "jabber:x:data"), true);
                        SpannableStringBuilder text = new SpannableStringBuilder(value == null ? "" : value);
                        if (cell.reported.getType().equals(Optional.of("jid-single"))) {
                            text.setSpan(new FixedURLSpan("xmpp:" + Jid.of(text.toString()).toString(), account), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        } else if ("xs:anyURI".equals(datatype)) {
                            text.setSpan(new FixedURLSpan(text.toString(), account), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        } else if ("html:tel".equals(datatype)) {
                            try {
                                text.setSpan(new FixedURLSpan("tel:" + PhoneNumberUtilWrapper.normalize(binding.getRoot().getContext(), text.toString()), account), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            } catch (final IllegalArgumentException | NumberParseException | NullPointerException e) { }
                        }

                        binding.text.setText(text);

                        BetterLinkMovementMethod method = BetterLinkMovementMethod.newInstance();
                        method.setOnLinkLongClickListener((tv, url) -> {
                            tv.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, 0f, 0f, 0));
                            ShareUtil.copyLinkToClipboard(binding.getRoot().getContext(), url);
                            return true;
                        });
                        binding.text.setMovementMethod(method);
                        Linkify.addLinks(binding.text, Linkify.ALL);
                    }
                }
            }

            class ItemCardViewHolder extends ViewHolder<CommandItemCardBinding> {
                public ItemCardViewHolder(CommandItemCardBinding binding) { super(binding); }

                @Override
                public void bind(Item item) {
                    binding.fields.removeAllViews();

                    for (Field field : reported) {
                        CommandResultFieldBinding row = DataBindingUtil.inflate(LayoutInflater.from(binding.getRoot().getContext()), R.layout.command_result_field, binding.fields, false);
                        GridLayout.LayoutParams param = new GridLayout.LayoutParams();
                        param.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL, 1f);
                        param.width = 0;
                        row.getRoot().setLayoutParams(param);
                        binding.fields.addView(row.getRoot());
                        for (Element el : item.el.getChildren()) {
                            if (el.getName().equals("field") && el.getNamespace().equals("jabber:x:data") && el.getAttribute("var") != null && el.getAttribute("var").equals(field.getVar())) {
                                for (String label : field.getLabel().asSet()) {
                                    el.setAttribute("label", label);
                                }
                                for (String desc : field.getDesc().asSet()) {
                                    el.setAttribute("desc", desc);
                                }
                                for (String type : field.getType().asSet()) {
                                    el.setAttribute("type", type);
                                }
                                Element validate = field.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                                if (validate != null) el.addChild(validate);
                                new ResultFieldViewHolder(row).bind(new Field(eu.siacs.conversations.xmpp.forms.Field.parse(el), -1));
                            }
                        }
                    }
                }
            }

            class CheckboxFieldViewHolder extends ViewHolder<CommandCheckboxFieldBinding> implements CompoundButton.OnCheckedChangeListener {
                public CheckboxFieldViewHolder(CommandCheckboxFieldBinding binding) {
                    super(binding);
                    binding.row.setOnClickListener((v) -> {
                        binding.checkbox.toggle();
                    });
                    binding.checkbox.setOnCheckedChangeListener(this);
                }
                protected Element mValue = null;

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    binding.label.setText(field.getLabel().or(""));
                    setTextOrHide(binding.desc, field.getDesc());
                    mValue = field.getValue();
                    binding.checkbox.setChecked(mValue.getContent() != null && (mValue.getContent().equals("true") || mValue.getContent().equals("1")));
                }

                @Override
                public void onCheckedChanged(CompoundButton checkbox, boolean isChecked) {
                    if (mValue == null) return;

                    mValue.setContent(isChecked ? "true" : "false");
                }
            }

            class SearchListFieldViewHolder extends ViewHolder<CommandSearchListFieldBinding> implements TextWatcher {
                public SearchListFieldViewHolder(CommandSearchListFieldBinding binding) {
                    super(binding);
                    binding.search.addTextChangedListener(this);
                }
                protected Element mValue = null;
                List<Option> options = new ArrayList<>();
                protected ArrayAdapter<Option> adapter;
                protected boolean open;

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    setTextOrHide(binding.label, field.getLabel());
                    setTextOrHide(binding.desc, field.getDesc());

                    if (field.error != null) {
                        binding.desc.setVisibility(View.VISIBLE);
                        binding.desc.setText(field.error);

                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        androidx.appcompat.R.attr.colorError)
                        );
                    } else {
                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        com.google.android.material.R.attr.colorOnSurfaceVariant)
                        );
                    }

                    mValue = field.getValue();

                    Element validate = field.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                    open = validate != null && validate.findChild("open", "http://jabber.org/protocol/xdata-validate") != null;
                    setupInputType(field.el, binding.search, null);

                    options = field.getOptions();
                    binding.list.setOnItemClickListener((parent, view, position, id) -> {
                        mValue.setContent(adapter.getItem(binding.list.getCheckedItemPosition()).getValue());
                        if (open) binding.search.setText(mValue.getContent());
                    });
                    search("");
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (open) mValue.setContent(s.toString());
                    search(s.toString());
                }

                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

                @Override
                public void onTextChanged(CharSequence s, int start, int count, int after) { }

                protected void search(String s) {
                    List<Option> filteredOptions;
                    final String q = s.replaceAll("\\W", "").toLowerCase();
                    if (q == null || q.equals("")) {
                        filteredOptions = options;
                    } else {
                        filteredOptions = options.stream().filter(o -> o.toString().replaceAll("\\W", "").toLowerCase().contains(q)).collect(Collectors.toList());
                    }
                    adapter = new ArrayAdapter(binding.getRoot().getContext(), R.layout.simple_list_item, filteredOptions);
                    binding.list.setAdapter(adapter);

                    int checkedPos = filteredOptions.indexOf(new Option(mValue.getContent(), ""));
                    if (checkedPos >= 0) binding.list.setItemChecked(checkedPos, true);
                }
            }

            class RadioEditFieldViewHolder extends ViewHolder<CommandRadioEditFieldBinding> implements CompoundButton.OnCheckedChangeListener, TextWatcher {
                public RadioEditFieldViewHolder(CommandRadioEditFieldBinding binding) {
                    super(binding);
                    binding.open.addTextChangedListener(this);
                    options = new ArrayAdapter<Option>(binding.getRoot().getContext(), R.layout.radio_grid_item) {
                        @Override
                        public View getView(int position, View convertView, ViewGroup parent) {
                            CompoundButton v = (CompoundButton) super.getView(position, convertView, parent);
                            v.setId(position);
                            v.setChecked(getItem(position).getValue().equals(mValue.getContent()));
                            v.setOnCheckedChangeListener(RadioEditFieldViewHolder.this);
                            return v;
                        }
                    };
                }
                protected Element mValue = null;
                protected ArrayAdapter<Option> options;

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    setTextOrHide(binding.label, field.getLabel());
                    setTextOrHide(binding.desc, field.getDesc());

                    if (field.error != null) {
                        binding.desc.setVisibility(View.VISIBLE);
                        binding.desc.setText(field.error);
                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        androidx.appcompat.R.attr.colorError)
                        );
                    } else {
                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        com.google.android.material.R.attr.colorOnSurfaceVariant)
                        );
                    }

                    mValue = field.getValue();

                    Element validate = field.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                    binding.open.setVisibility((validate != null && validate.findChild("open", "http://jabber.org/protocol/xdata-validate") != null) ? View.VISIBLE : View.GONE);
                    binding.open.setText(mValue.getContent());
                    setupInputType(field.el, binding.open, null);

                    options.clear();
                    List<Option> theOptions = field.getOptions();
                    options.addAll(theOptions);

                    float screenWidth = binding.getRoot().getContext().getResources().getDisplayMetrics().widthPixels;
                    TextPaint paint = ((TextView) LayoutInflater.from(binding.getRoot().getContext()).inflate(R.layout.radio_grid_item, null)).getPaint();
                    float maxColumnWidth = theOptions.stream().map((x) ->
                            StaticLayout.getDesiredWidth(x.toString(), paint)
                    ).max(Float::compare).orElse(new Float(0.0));
                    if (maxColumnWidth * theOptions.size() < 0.90 * screenWidth) {
                        binding.radios.setNumColumns(theOptions.size());
                    } else if (maxColumnWidth * (theOptions.size() / 2) < 0.90 * screenWidth) {
                        binding.radios.setNumColumns(theOptions.size() / 2);
                    } else {
                        binding.radios.setNumColumns(1);
                    }
                    binding.radios.setAdapter(options);
                }

                @Override
                public void onCheckedChanged(CompoundButton radio, boolean isChecked) {
                    if (mValue == null) return;

                    if (isChecked) {
                        mValue.setContent(options.getItem(radio.getId()).getValue());
                        binding.open.setText(mValue.getContent());
                    }
                    options.notifyDataSetChanged();
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (mValue == null) return;

                    mValue.setContent(s.toString());
                    options.notifyDataSetChanged();
                }

                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

                @Override
                public void onTextChanged(CharSequence s, int start, int count, int after) { }
            }

            class SpinnerFieldViewHolder extends ViewHolder<CommandSpinnerFieldBinding> implements AdapterView.OnItemSelectedListener {
                public SpinnerFieldViewHolder(CommandSpinnerFieldBinding binding) {
                    super(binding);
                    binding.spinner.setOnItemSelectedListener(this);
                }
                protected Element mValue = null;

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    setTextOrHide(binding.label, field.getLabel());
                    binding.spinner.setPrompt(field.getLabel().or(""));
                    setTextOrHide(binding.desc, field.getDesc());

                    mValue = field.getValue();

                    ArrayAdapter<Option> options = new ArrayAdapter<Option>(binding.getRoot().getContext(), android.R.layout.simple_spinner_item);
                    options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                    options.addAll(field.getOptions());

                    binding.spinner.setAdapter(options);
                    binding.spinner.setSelection(options.getPosition(new Option(mValue.getContent(), null)));
                }

                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                    Option o = (Option) parent.getItemAtPosition(pos);
                    if (mValue == null) return;

                    mValue.setContent(o == null ? "" : o.getValue());
                }

                @Override
                public void onNothingSelected(AdapterView<?> parent) {
                    mValue.setContent("");
                }
            }

            class ButtonGridFieldViewHolder extends ViewHolder<CommandButtonGridFieldBinding> {
                public ButtonGridFieldViewHolder(CommandButtonGridFieldBinding binding) {
                    super(binding);
                    options = new ArrayAdapter<Option>(binding.getRoot().getContext(), R.layout.button_grid_item) {
                        @Override
                        public View getView(int position, View convertView, ViewGroup parent) {
                            Button v = (Button) super.getView(position, convertView, parent);
                            v.setOnClickListener((view) -> {
                                mValue.setContent(getItem(position).getValue());
                                execute();
                                loading = true;
                            });

                            final SVG icon = getItem(position).getIcon();
                            if (icon != null) {
                                v.post(() -> {
                                    if (v.getHeight() == 0) return;
                                    icon.setDocumentPreserveAspectRatio(com.caverock.androidsvg.PreserveAspectRatio.TOP);
                                    Bitmap bitmap = Bitmap.createBitmap(v.getHeight(), v.getHeight(), Bitmap.Config.ARGB_8888);
                                    Canvas bmcanvas = new Canvas(bitmap);
                                    icon.renderToCanvas(bmcanvas);
                                    v.setCompoundDrawablesRelativeWithIntrinsicBounds(new BitmapDrawable(bitmap), null, null, null);
                                });
                            }

                            return v;
                        }
                    };
                }
                protected Element mValue = null;
                protected ArrayAdapter<Option> options;
                protected Option defaultOption = null;

                @Override
                public void bind(Item item) {
                    Field field = (Field) item;
                    setTextOrHide(binding.label, field.getLabel());
                    setTextOrHide(binding.desc, field.getDesc());

                    if (field.error != null) {
                        binding.desc.setVisibility(View.VISIBLE);
                        binding.desc.setText(field.error);
                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        androidx.appcompat.R.attr.colorError)
                        );
                    } else {
                        binding.desc.setTextColor(
                                MaterialColors.getColor(
                                        binding.desc,
                                        com.google.android.material.R.attr.colorOnSurfaceVariant)
                        );
                    }

                    mValue = field.getValue();

                    Element validate = field.el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                    binding.openButton.setVisibility((validate != null && validate.findChild("open", "http://jabber.org/protocol/xdata-validate") != null) ? View.VISIBLE : View.GONE);
                    binding.openButton.setOnClickListener((view) -> {
                        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(binding.getRoot().getContext());
                        DialogQuickeditBinding dialogBinding = DataBindingUtil.inflate(LayoutInflater.from(binding.getRoot().getContext()), R.layout.dialog_quickedit, null, false);
                        builder.setPositiveButton(R.string.action_execute, null);
                        if (field.getDesc().isPresent()) {
                            dialogBinding.inputEditText.setHint(field.getDesc().get());
                        }
                        dialogBinding.inputEditText.requestFocus();
                        dialogBinding.inputEditText.getText().append(mValue.getContent());
                        builder.setView(dialogBinding.getRoot());
                        builder.setNegativeButton(R.string.cancel, null);
                        final AlertDialog dialog = builder.create();
                        dialog.setOnShowListener(d -> SoftKeyboardUtils.showKeyboard(dialogBinding.inputEditText));
                        dialog.show();
                        View.OnClickListener clickListener = v -> {
                            String value = dialogBinding.inputEditText.getText().toString();
                            mValue.setContent(value);
                            SoftKeyboardUtils.hideSoftKeyboard(dialogBinding.inputEditText);
                            dialog.dismiss();
                            execute();
                            loading = true;
                        };
                        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(clickListener);
                        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener((v -> {
                            SoftKeyboardUtils.hideSoftKeyboard(dialogBinding.inputEditText);
                            dialog.dismiss();
                        }));
                        dialog.setCanceledOnTouchOutside(false);
                        dialog.setOnDismissListener(dialog1 -> {
                            SoftKeyboardUtils.hideSoftKeyboard(dialogBinding.inputEditText);
                        });
                    });

                    options.clear();
                    List<Option> theOptions = field.getType().equals(Optional.of("boolean")) ? new ArrayList<>(List.of(new Option("false", binding.getRoot().getContext().getString(R.string.no)), new Option("true", binding.getRoot().getContext().getString(R.string.yes)))) : field.getOptions();

                    defaultOption = null;
                    for (Option option : theOptions) {
                        if (option.getValue().equals(mValue.getContent())) {
                            defaultOption = option;
                            break;
                        }
                    }
                    if (defaultOption == null && mValue.getContent() != null && !mValue.getContent().equals("")) {
                        // Synthesize default option for custom value
                        defaultOption = new Option(mValue.getContent(), mValue.getContent());
                    }
                    if (defaultOption == null) {
                        binding.defaultButton.setVisibility(View.GONE);
                    } else {
                        theOptions.remove(defaultOption);
                        binding.defaultButton.setVisibility(View.VISIBLE);

                        final SVG defaultIcon = defaultOption.getIcon();
                        if (defaultIcon != null) {
                            defaultIcon.setDocumentPreserveAspectRatio(com.caverock.androidsvg.PreserveAspectRatio.TOP);
                            DisplayMetrics display = mPager.getContext().getResources().getDisplayMetrics();
                            Bitmap bitmap = Bitmap.createBitmap((int)(display.heightPixels*display.density/4), (int)(display.heightPixels*display.density/4), Bitmap.Config.ARGB_8888);
                            bitmap.setDensity(display.densityDpi);
                            Canvas bmcanvas = new Canvas(bitmap);
                            defaultIcon.renderToCanvas(bmcanvas);
                            binding.defaultButton.setCompoundDrawablesRelativeWithIntrinsicBounds(null, new BitmapDrawable(bitmap), null, null);
                        }

                        binding.defaultButton.setText(defaultOption.toString());
                        binding.defaultButton.setOnClickListener((view) -> {
                            mValue.setContent(defaultOption.getValue());
                            execute();
                            loading = true;
                        });
                    }

                    options.addAll(theOptions);
                    binding.buttons.setAdapter(options);
                }
            }

            class TextFieldViewHolder extends ViewHolder<CommandTextFieldBinding> implements TextWatcher {
                public TextFieldViewHolder(CommandTextFieldBinding binding) {
                    super(binding);
                    binding.textinput.addTextChangedListener(this);
                }
                protected Field field = null;

                @Override
                public void bind(Item item) {
                    field = (Field) item;
                    binding.textinputLayout.setHint(field.getLabel().or(""));

                    binding.textinputLayout.setHelperTextEnabled(field.getDesc().isPresent());
                    for (String desc : field.getDesc().asSet()) {
                        binding.textinputLayout.setHelperText(desc);
                    }

                    binding.textinputLayout.setErrorEnabled(field.error != null);
                    if (field.error != null) binding.textinputLayout.setError(field.error);

                    binding.textinput.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);
                    String suffixLabel = field.el.findChildContent("x", "https://ns.cheogram.com/suffix-label");
                    if (suffixLabel == null) {
                        binding.textinputLayout.setSuffixText("");
                    } else {
                        binding.textinputLayout.setSuffixText(suffixLabel);
                        binding.textinput.setTextAlignment(View.TEXT_ALIGNMENT_TEXT_END);
                    }

                    String prefixLabel = field.el.findChildContent("x", "https://ns.cheogram.com/prefix-label");
                    binding.textinputLayout.setPrefixText(prefixLabel == null ? "" : prefixLabel);

                    binding.textinput.setText(String.join("\n", field.getValues()));
                    setupInputType(field.el, binding.textinput, binding.textinputLayout);
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (field == null) return;

                    field.setValues(List.of(s.toString().split("\n")));
                }

                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

                @Override
                public void onTextChanged(CharSequence s, int start, int count, int after) { }
            }

            class WebViewHolder extends ViewHolder<CommandWebviewBinding> {
                public WebViewHolder(CommandWebviewBinding binding) { super(binding); }
                protected String boundUrl = "";

                @Override
                public void bind(Item oob) {
                    setTextOrHide(binding.desc, Optional.fromNullable(oob.el.findChildContent("desc", "jabber:x:oob")));
                    binding.webview.getSettings().setJavaScriptEnabled(true);
                    binding.webview.getSettings().setUserAgentString("Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/83.0.4103.106 Mobile Safari/537.36");
                    binding.webview.getSettings().setDatabaseEnabled(true);
                    binding.webview.getSettings().setDomStorageEnabled(true);
                    binding.webview.setWebChromeClient(new WebChromeClient() {
                        @Override
                        public void onProgressChanged(WebView view, int newProgress) {
                            binding.progressbar.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
                            binding.progressbar.setProgress(newProgress);
                        }
                    });
                    binding.webview.setWebViewClient(new WebViewClient() {
                        @Override
                        public void onPageFinished(WebView view, String url) {
                            super.onPageFinished(view, url);
                            mTitle = view.getTitle();
                            ConversationPagerAdapter.this.notifyDataSetChanged();
                        }
                    });
                    final String url = oob.el.findChildContent("url", "jabber:x:oob");
                    if (!boundUrl.equals(url)) {
                        binding.webview.addJavascriptInterface(new JsObject(), "xmpp_xep0050");
                        binding.webview.loadUrl(url);
                        boundUrl = url;
                    }
                }

                class JsObject {
                    @JavascriptInterface
                    public void execute() { execute("execute"); }

                    @JavascriptInterface
                    public void execute(String action) {
                        getView().post(() -> {
                            actionToWebview = null;
                            if(CommandSession.this.execute(action)) {
                                removeSession(CommandSession.this);
                            }
                        });
                    }

                    @JavascriptInterface
                    public void preventDefault() {
                        actionToWebview = binding.webview;
                    }
                }
            }

            class ProgressBarViewHolder extends ViewHolder<CommandProgressBarBinding> {
                public ProgressBarViewHolder(CommandProgressBarBinding binding) { super(binding); }

                @Override
                public void bind(Item item) {
                    binding.text.setVisibility(loadingHasBeenLong ? View.VISIBLE : View.GONE);
                    binding.text.setText(
                            loadingHasBeenVeryLong
                                    ? R.string.command_loading_slow
                                    : R.string.command_loading);
                    binding.closeButton.setVisibility(
                            loadingHasBeenVeryLong ? View.VISIBLE : View.GONE);
                    binding.closeButton.setOnClickListener(
                            view -> removeSession(CommandSession.this));
                }
            }

            class UnknownViewHolder extends ViewHolder<CommandUnknownBinding> {
                public UnknownViewHolder(CommandUnknownBinding binding) { super(binding); }

                @Override
                public void bind(Item item) {}
            }

            class Item {
                protected Element el;
                protected int viewType;
                protected String error = null;

                Item(Element el, int viewType) {
                    this.el = el;
                    this.viewType = viewType;
                }

                public boolean validate() {
                    error = null;
                    return true;
                }
            }

            class Field extends Item {
                Field(eu.siacs.conversations.xmpp.forms.Field el, int viewType) { super(el, viewType); }

                @Override
                public boolean validate() {
                    if (!super.validate()) return false;
                    if (el.findChild("required", "jabber:x:data") == null) return true;
                    if (getValue().getContent() != null && !getValue().getContent().equals("")) return true;

                    error = "this value is required";
                    return false;
                }

                public String getVar() {
                    return el.getAttribute("var");
                }

                public Optional<String> getType() {
                    return Optional.fromNullable(el.getAttribute("type"));
                }

                public Optional<String> getLabel() {
                    String label = el.getAttribute("label");
                    if (label == null) label = getVar();
                    return Optional.fromNullable(label);
                }

                public Optional<String> getDesc() {
                    return Optional.fromNullable(el.findChildContent("desc", "jabber:x:data"));
                }

                public Element getValue() {
                    Element value = el.findChild("value", "jabber:x:data");
                    if (value == null) {
                        value = el.addChild("value", "jabber:x:data");
                    }
                    return value;
                }

                public void setValues(List<String> values) {
                    for(Element child : el.getChildren()) {
                        if ("value".equals(child.getName()) && "jabber:x:data".equals(child.getNamespace())) {
                            el.removeChild(child);
                        }
                    }

                    for (String value : values) {
                        el.addChild("value", "jabber:x:data").setContent(value);
                    }
                }

                public List<String> getValues() {
                    List<String> values = new ArrayList<>();
                    for(Element child : el.getChildren()) {
                        if ("value".equals(child.getName()) && "jabber:x:data".equals(child.getNamespace())) {
                            values.add(child.getContent());
                        }
                    }
                    return values;
                }

                public List<Option> getOptions() {
                    return Option.forField(el);
                }
            }

            class Cell extends Item {
                protected Field reported;

                Cell(Field reported, Element item) {
                    super(item, TYPE_RESULT_CELL);
                    this.reported = reported;
                }
            }

            protected Field mkField(Element el) {
                int viewType = TYPE_UNKNOWN;

                String formType = responseElement.getAttribute("type");
                if (formType != null) {
                    String fieldType = el.getAttribute("type");
                    if (fieldType == null) fieldType = "text-single";

                    if (formType.equals("result") || fieldType.equals("fixed")) {
                        viewType = TYPE_RESULT_FIELD;
                    } else if (formType.equals("form")) {
                        if (fieldType.equals("boolean")) {
                            if (fillableFieldCount == 1 && actionsAdapter.countExceptCancel() < 1) {
                                viewType = TYPE_BUTTON_GRID_FIELD;
                            } else {
                                viewType = TYPE_CHECKBOX_FIELD;
                            }
                        } else if (fieldType.equals("list-single")) {
                            Element validate = el.findChild("validate", "http://jabber.org/protocol/xdata-validate");
                            if (Option.forField(el).size() > 9) {
                                viewType = TYPE_SEARCH_LIST_FIELD;
                            } else if (fillableFieldCount == 1 && actionsAdapter.countExceptCancel() < 1) {
                                viewType = TYPE_BUTTON_GRID_FIELD;
                            } else if (el.findChild("value", "jabber:x:data") == null || (validate != null && validate.findChild("open", "http://jabber.org/protocol/xdata-validate") != null)) {
                                viewType = TYPE_RADIO_EDIT_FIELD;
                            } else {
                                viewType = TYPE_SPINNER_FIELD;
                            }
                        } else {
                            viewType = TYPE_TEXT_FIELD;
                        }
                    }

                    return new Field(eu.siacs.conversations.xmpp.forms.Field.parse(el), viewType);
                }

                return null;
            }

            protected Item mkItem(Element el, int pos) {
                int viewType = TYPE_UNKNOWN;

                if (response != null && response.getType() == Iq.Type.RESULT) {
                    if (el.getName().equals("note")) {
                        viewType = TYPE_NOTE;
                    } else if (el.getNamespace().equals("jabber:x:oob")) {
                        viewType = TYPE_WEB;
                    } else if (el.getName().equals("instructions") && el.getNamespace().equals("jabber:x:data")) {
                        viewType = TYPE_NOTE;
                    } else if (el.getName().equals("field") && el.getNamespace().equals("jabber:x:data")) {
                        Field field = mkField(el);
                        if (field != null) {
                            items.put(pos, field);
                            return field;
                        }
                    }
                } else if (response != null) {
                    viewType = TYPE_ERROR;
                }

                Item item = new Item(el, viewType);
                items.put(pos, item);
                return item;
            }

            class ActionsAdapter extends ArrayAdapter<Pair<String, String>> {
                protected Context ctx;

                public ActionsAdapter(Context ctx) {
                    super(ctx, R.layout.simple_list_item);
                    this.ctx = ctx;
                }

                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    View v = super.getView(position, convertView, parent);
                    TextView tv = (TextView) v.findViewById(android.R.id.text1);
                    final Pair<String, String> item = getItem(position);
                    final String action = item.first;
                    tv.setGravity(Gravity.CENTER);
                    tv.setText(item.second);
                    final int resId = getActionLabelResource(action);
                    if (resId != 0 && item.second.equals(action)) {
                        tv.setText(ctx.getResources().getString(resId));
                    }

                    final boolean neutralAction =
                            "cancel".equals(action)
                                    || "close".equals(action)
                                    || "prev".equals(action)
                                    || "previous".equals(action)
                                    || "back".equals(action);
                    final int backgroundAttr =
                            neutralAction
                                    ? com.google.android.material.R.attr.colorSurfaceContainerHigh
                                    : com.google.android.material.R.attr.colorPrimaryContainer;
                    final int textAttr =
                            neutralAction
                                    ? com.google.android.material.R.attr.colorOnSurface
                                    : com.google.android.material.R.attr.colorOnPrimaryContainer;
                    tv.setTextColor(MaterialColors.getColor(tv, textAttr));
                    tv.setTextAppearance(
                            com.google.android.material.R.style.TextAppearance_Material3_LabelLarge);
                    tv.setMinHeight(
                            Math.round(52f * ctx.getResources().getDisplayMetrics().density));
                    final int horizontalPadding =
                            Math.round(16f * ctx.getResources().getDisplayMetrics().density);
                    tv.setPadding(horizontalPadding, 0, horizontalPadding, 0);

                    final GradientDrawable background = new GradientDrawable();
                    background.setColor(MaterialColors.getColor(tv, backgroundAttr));
                    background.setCornerRadius(
                            16f * ctx.getResources().getDisplayMetrics().density);
                    final int inset =
                            Math.round(4f * ctx.getResources().getDisplayMetrics().density);
                    tv.setBackground(new InsetDrawable(background, inset));
                    return v;
                }

                private int getActionLabelResource(final String action) {
                    if ("execute".equals(action)) {
                        return R.string.command_action_execute;
                    }
                    if ("next".equals(action)) {
                        return R.string.command_action_next;
                    }
                    if ("prev".equals(action) || "previous".equals(action) || "back".equals(action)) {
                        return R.string.command_action_previous;
                    }
                    if ("complete".equals(action)) {
                        return R.string.command_action_complete;
                    }
                    if ("cancel".equals(action)) {
                        return R.string.command_action_cancel;
                    }
                    if ("close".equals(action)) {
                        return R.string.command_action_close;
                    }
                    if ("retry".equals(action)) {
                        return R.string.command_action_retry;
                    }
                    return ctx.getResources()
                            .getIdentifier("action_" + action, "string", ctx.getPackageName());
                }

                public int getPosition(String s) {
                    for(int i = 0; i < getCount(); i++) {
                        if (getItem(i).first.equals(s)) return i;
                    }
                    return -1;
                }

                public int countExceptCancel() {
                    int count = 0;
                    for(int i = 0; i < getCount(); i++) {
                        if (!getItem(i).first.equals("cancel")) count++;
                    }
                    return count;
                }

                public void clearExceptCancel() {
                    Pair<String,String> cancelItem = null;
                    for(int i = 0; i < getCount(); i++) {
                        if (getItem(i).first.equals("cancel")) cancelItem = getItem(i);
                    }
                    clear();
                    if (cancelItem != null) add(cancelItem);
                }
            }

            final int TYPE_ERROR = 1;
            final int TYPE_NOTE = 2;
            final int TYPE_WEB = 3;
            final int TYPE_RESULT_FIELD = 4;
            final int TYPE_TEXT_FIELD = 5;
            final int TYPE_CHECKBOX_FIELD = 6;
            final int TYPE_SPINNER_FIELD = 7;
            final int TYPE_RADIO_EDIT_FIELD = 8;
            final int TYPE_RESULT_CELL = 9;
            final int TYPE_PROGRESSBAR = 10;
            final int TYPE_SEARCH_LIST_FIELD = 11;
            final int TYPE_ITEM_CARD = 12;
            final int TYPE_BUTTON_GRID_FIELD = 13;

            final int TYPE_UNKNOWN = 100;

            protected boolean executing = false;
            protected boolean loading = false;
            protected boolean loadingHasBeenLong = false;
            protected boolean loadingHasBeenVeryLong = false;
            protected boolean closed = false;
            protected Iq lastRequestPacket = null;
            protected Timer loadingTimer = new Timer();
            protected String mTitle;
            protected String mNode;
            protected CommandPageBinding mBinding = null;
            protected Iq response = null;
            protected Element responseElement = null;
            protected List<Field> reported = null;
            protected SparseArray<Item> items = new SparseArray<>();
            protected XmppConnectionService xmppConnectionService;
            protected ActionsAdapter actionsAdapter;
            protected GridLayoutManager layoutManager;
            protected WebView actionToWebview = null;
            protected int fillableFieldCount = 0;
            protected Iq pendingResponsePacket = null;
            protected boolean waitingForRefresh = false;

            CommandSession(String title, String node, XmppConnectionService xmppConnectionService, Context activityContext) {
                loading();
                mTitle = title;
                mNode = node;
                this.xmppConnectionService = xmppConnectionService;
                if (mPager != null) setupLayoutManager();
                actionsAdapter = new ActionsAdapter(activityContext);
                actionsAdapter.registerDataSetObserver(new DataSetObserver() {
                    @Override
                    public void onChanged() {
                        if (mBinding == null) return;

                        mBinding.actions.setNumColumns(actionsAdapter.getCount() > 1 ? 2 : 1);
                    }

                    @Override
                    public void onInvalidated() {}
                });
            }

            public String getTitle() {
                return mTitle;
            }

            public String getNode() {
                return mNode;
            }

            public void updateWithResponse(final Iq iq) {
                if (closed) {
                    return;
                }
                if (getView() != null && getView().isAttachedToWindow()) {
                    getView().post(() -> updateWithResponseUiThread(iq));
                } else {
                    pendingResponsePacket = iq;
                }
            }

            protected void updateWithResponseUiThread(final Iq iq) {
                this.loadingTimer.cancel();
                this.loadingTimer = new Timer();
                this.executing = false;
                this.loading = false;
                this.loadingHasBeenLong = false;
                this.loadingHasBeenVeryLong = false;
                this.responseElement = null;
                this.fillableFieldCount = 0;
                this.reported = null;
                this.response = iq;
                this.items.clear();
                this.actionsAdapter.clear();
                layoutManager.setSpanCount(1);

                boolean actionsCleared = false;
                Element command = iq.findChild("command", "http://jabber.org/protocol/commands");
                if (iq.getType() == Iq.Type.RESULT && command != null) {
                    if (mNode.equals("jabber:iq:register") && command.getAttribute("status") != null && command.getAttribute("status").equals("completed")) {
                        xmppConnectionService.createContact(getAccount().getRoster().getContact(iq.getFrom()), true);
                    }

                    Element actions = command.findChild("actions", "http://jabber.org/protocol/commands");
                    if (actions != null) {
                        for (Element action : actions.getChildren()) {
                            if (!"http://jabber.org/protocol/commands".equals(action.getNamespace())) continue;
                            if ("execute".equals(action.getName())) continue;

                            actionsAdapter.add(Pair.create(action.getName(), action.getName()));
                        }
                    }

                    for (Element el : command.getChildren()) {
                        if ("x".equals(el.getName()) && "jabber:x:data".equals(el.getNamespace())) {
                            Data form = Data.parse(el);
                            String title = form.getTitle();
                            if (title != null) {
                                mTitle = title;
                                ConversationPagerAdapter.this.notifyDataSetChanged();
                            }

                            if ("result".equals(el.getAttribute("type")) || "form".equals(el.getAttribute("type"))) {
                                this.responseElement = el;
                                setupReported(el.findChild("reported", "jabber:x:data"));
                                if (mBinding != null) mBinding.form.setLayoutManager(setupLayoutManager());
                            }

                            eu.siacs.conversations.xmpp.forms.Field actionList = form.getFieldByName("http://jabber.org/protocol/commands#actions");
                            if (actionList != null) {
                                actionsAdapter.clear();

                                for (Option action : actionList.getOptions()) {
                                    actionsAdapter.add(Pair.create(action.getValue(), action.toString()));
                                }
                            }

                            String fillableFieldType = null;
                            String fillableFieldValue = null;
                            for (eu.siacs.conversations.xmpp.forms.Field field : form.getFields()) {
                                if ((field.getType() == null || (!field.getType().equals("hidden") && !field.getType().equals("fixed"))) && field.getFieldName() != null && !field.getFieldName().equals("http://jabber.org/protocol/commands#actions")) {
                                    fillableFieldType = field.getType();
                                    fillableFieldValue = field.getValue();
                                    fillableFieldCount++;
                                }
                            }

                            if (fillableFieldCount == 1 && actionsAdapter.countExceptCancel() < 2 && fillableFieldType != null && (fillableFieldType.equals("list-single") || (fillableFieldType.equals("boolean") && fillableFieldValue == null))) {
                                actionsCleared = true;
                                actionsAdapter.clearExceptCancel();
                            }
                            break;
                        }
                        if (el.getName().equals("x") && el.getNamespace().equals("jabber:x:oob")) {
                            String url = el.findChildContent("url", "jabber:x:oob");
                            if (url != null) {
                                String scheme = Uri.parse(url).getScheme();
                                if (scheme.equals("http") || scheme.equals("https")) {
                                    this.responseElement = el;
                                    break;
                                }
                                if (scheme.equals("xmpp")) {
                                    final Intent intent = new Intent(getView().getContext(), UriHandlerActivity.class);
                                    intent.setAction(Intent.ACTION_VIEW);
                                    intent.setData(Uri.parse(url));
                                    getView().getContext().startActivity(intent);
                                    break;
                                }
                            }
                        }
                        if (el.getName().equals("note") && el.getNamespace().equals("http://jabber.org/protocol/commands")) {
                            this.responseElement = el;
                            break;
                        }
                    }

                    if (responseElement == null && command.getAttribute("status") != null && (command.getAttribute("status").equals("completed") || command.getAttribute("status").equals("canceled"))) {
                        if ("jabber:iq:register".equals(mNode) && "canceled".equals(command.getAttribute("status"))) {
                            xmppConnectionService.archiveConversation(Conversation.this);
                        }

                        removeSession(this);
                        return;
                    }

                    if ("executing".equals(command.getAttribute("status")) && actionsAdapter.countExceptCancel() < 1 && !actionsCleared) {
                        // No actions have been given, but we are not done?
                        // This is probably a spec violation, but we should do *something*
                        actionsAdapter.add(Pair.create("execute", "execute"));
                    }

                    if (!actionsAdapter.isEmpty() || fillableFieldCount > 0) {
                        if ("completed".equals(command.getAttribute("status")) || "canceled".equals(command.getAttribute("status"))) {
                            actionsAdapter.add(Pair.create("close", "close"));
                        } else if (actionsAdapter.getPosition("cancel") < 0) {
                            actionsAdapter.insert(Pair.create("cancel", "cancel"), 0);
                        }
                    }
                }

                if (iq.getType() == Iq.Type.ERROR
                        && lastRequestPacket != null
                        && actionsAdapter.getPosition("retry") < 0) {
                    actionsAdapter.add(Pair.create("retry", "retry"));
                }
                if (actionsAdapter.isEmpty() || iq.getType() != Iq.Type.RESULT) {
                    if (actionsAdapter.getPosition("close") < 0) {
                        actionsAdapter.add(Pair.create("close", "close"));
                    }
                }

                actionsAdapter.sort((x, y) -> {
                    if (x.first.equals("cancel")) return -1;
                    if (y.first.equals("cancel")) return 1;
                    return 0;
                });

                Data dataForm = null;
                if (responseElement != null && responseElement.getName().equals("x") && responseElement.getNamespace().equals("jabber:x:data")) dataForm = Data.parse(responseElement);
                if (mNode.equals("jabber:iq:register") &&
                        xmppConnectionService.getPreferences().contains("onboarding_action") &&
                        dataForm != null && dataForm.getFieldByName("gateway-jid") != null) {


                    dataForm.put("gateway-jid", xmppConnectionService.getPreferences().getString("onboarding_action", ""));
                    execute();
                }
                xmppConnectionService.getPreferences().edit().remove("onboarding_action").commit();
                notifyDataSetChanged();
            }

            protected void setupReported(Element el) {
                if (el == null) {
                    reported = null;
                    return;
                }

                reported = new ArrayList<>();
                for (Element fieldEl : el.getChildren()) {
                    if (!fieldEl.getName().equals("field") || !fieldEl.getNamespace().equals("jabber:x:data")) continue;
                    reported.add(mkField(fieldEl));
                }
            }

            @Override
            public int getItemCount() {
                if (loading) return 1;
                if (response == null) return 0;
                if (response.getType() == Iq.Type.RESULT && responseElement != null && responseElement.getNamespace().equals("jabber:x:data")) {
                    int i = 0;
                    for (Element el : responseElement.getChildren()) {
                        if (!el.getNamespace().equals("jabber:x:data")) continue;
                        if (el.getName().equals("title")) continue;
                        if (el.getName().equals("field")) {
                            String type = el.getAttribute("type");
                            if (type != null && type.equals("hidden")) continue;
                            if (el.getAttribute("var") != null && el.getAttribute("var").equals("http://jabber.org/protocol/commands#actions")) continue;
                        }

                        if (el.getName().equals("reported") || el.getName().equals("item")) {
                            if ((layoutManager == null ? 1 : layoutManager.getSpanCount()) < reported.size()) {
                                if (el.getName().equals("reported")) continue;
                                i += 1;
                            } else {
                                if (reported != null) i += reported.size();
                            }
                            continue;
                        }

                        i++;
                    }
                    return i;
                }
                return 1;
            }

            public Item getItem(int position) {
                if (loading) return new Item(null, TYPE_PROGRESSBAR);
                if (items.get(position) != null) return items.get(position);
                if (response == null) return null;

                if (response.getType() == Iq.Type.RESULT && responseElement != null) {
                    if (responseElement.getNamespace().equals("jabber:x:data")) {
                        int i = 0;
                        for (Element el : responseElement.getChildren()) {
                            if (!el.getNamespace().equals("jabber:x:data")) continue;
                            if (el.getName().equals("title")) continue;
                            if (el.getName().equals("field")) {
                                String type = el.getAttribute("type");
                                if (type != null && type.equals("hidden")) continue;
                                if (el.getAttribute("var") != null && el.getAttribute("var").equals("http://jabber.org/protocol/commands#actions")) continue;
                            }

                            if (el.getName().equals("reported") || el.getName().equals("item")) {
                                Cell cell = null;

                                if (reported != null) {
                                    if ((layoutManager == null ? 1 : layoutManager.getSpanCount()) < reported.size()) {
                                        if (el.getName().equals("reported")) continue;
                                        if (i == position) {
                                            items.put(position, new Item(el, TYPE_ITEM_CARD));
                                            return items.get(position);
                                        }
                                    } else {
                                        if (reported.size() > position - i) {
                                            Field reportedField = reported.get(position - i);
                                            Element itemField = null;
                                            if (el.getName().equals("item")) {
                                                for (Element subel : el.getChildren()) {
                                                    if (subel.getAttribute("var").equals(reportedField.getVar())) {
                                                        itemField = subel;
                                                        break;
                                                    }
                                                }
                                            }
                                            cell = new Cell(reportedField, itemField);
                                        } else {
                                            i += reported.size();
                                            continue;
                                        }
                                    }
                                }

                                if (cell != null) {
                                    items.put(position, cell);
                                    return cell;
                                }
                            }

                            if (i < position) {
                                i++;
                                continue;
                            }

                            return mkItem(el, position);
                        }
                    }
                }

                return mkItem(responseElement == null ? response : responseElement, position);
            }

            @Override
            public int getItemViewType(int position) {
                return getItem(position).viewType;
            }

            @Override
            public ViewHolder onCreateViewHolder(ViewGroup container, int viewType) {
                switch(viewType) {
                    case TYPE_ERROR: {
                        CommandNoteBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_note, container, false);
                        return new ErrorViewHolder(binding);
                    }
                    case TYPE_NOTE: {
                        CommandNoteBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_note, container, false);
                        return new NoteViewHolder(binding);
                    }
                    case TYPE_WEB: {
                        CommandWebviewBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_webview, container, false);
                        return new WebViewHolder(binding);
                    }
                    case TYPE_RESULT_FIELD: {
                        CommandResultFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_result_field, container, false);
                        return new ResultFieldViewHolder(binding);
                    }
                    case TYPE_RESULT_CELL: {
                        CommandResultCellBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_result_cell, container, false);
                        return new ResultCellViewHolder(binding);
                    }
                    case TYPE_ITEM_CARD: {
                        CommandItemCardBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_item_card, container, false);
                        return new ItemCardViewHolder(binding);
                    }
                    case TYPE_CHECKBOX_FIELD: {
                        CommandCheckboxFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_checkbox_field, container, false);
                        return new CheckboxFieldViewHolder(binding);
                    }
                    case TYPE_SEARCH_LIST_FIELD: {
                        CommandSearchListFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_search_list_field, container, false);
                        return new SearchListFieldViewHolder(binding);
                    }
                    case TYPE_RADIO_EDIT_FIELD: {
                        CommandRadioEditFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_radio_edit_field, container, false);
                        return new RadioEditFieldViewHolder(binding);
                    }
                    case TYPE_SPINNER_FIELD: {
                        CommandSpinnerFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_spinner_field, container, false);
                        return new SpinnerFieldViewHolder(binding);
                    }
                    case TYPE_BUTTON_GRID_FIELD: {
                        CommandButtonGridFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_button_grid_field, container, false);
                        return new ButtonGridFieldViewHolder(binding);
                    }
                    case TYPE_TEXT_FIELD: {
                        CommandTextFieldBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_text_field, container, false);
                        return new TextFieldViewHolder(binding);
                    }
                    case TYPE_PROGRESSBAR: {
                        CommandProgressBarBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_progress_bar, container, false);
                        return new ProgressBarViewHolder(binding);
                    }
                    case TYPE_UNKNOWN: {
                        CommandUnknownBinding binding = DataBindingUtil.inflate(LayoutInflater.from(container.getContext()), R.layout.command_unknown, container, false);
                        return new UnknownViewHolder(binding);
                    }
                    default:
                        throw new IllegalArgumentException("Unknown viewType: " + viewType + " based on: " + response);
                }
            }

            @Override
            public void onBindViewHolder(ViewHolder viewHolder, int position) {
                viewHolder.bind(getItem(position));
            }

            public View getView() {
                if (mBinding == null) return null;
                return mBinding.getRoot();
            }

            public boolean validate() {
                int count = getItemCount();
                boolean isValid = true;
                for (int i = 0; i < count; i++) {
                    boolean oneIsValid = getItem(i).validate();
                    isValid = isValid && oneIsValid;
                }
                notifyDataSetChanged();
                return isValid;
            }

            public boolean execute() {
                return execute("execute");
            }

            public boolean execute(int actionPosition) {
                return execute(actionsAdapter.getItem(actionPosition).first);
            }

            public synchronized boolean execute(String action) {
                if ("close".equals(action)) {
                    return true;
                }
                if ("retry".equals(action)) {
                    if (executing
                            || response == null
                            || response.getType() != Iq.Type.ERROR
                            || lastRequestPacket == null) {
                        return false;
                    }
                    lastRequestPacket.setId(CryptoHelper.random(9));
                    executing = true;
                    response = null;
                    responseElement = null;
                    items.clear();
                    actionsAdapter.clear();
                    loading = true;
                    loadingHasBeenLong = false;
                    loadingHasBeenVeryLong = false;
                    notifyDataSetChanged();
                    xmppConnectionService.sendIqPacket(
                            getAccount(),
                            lastRequestPacket,
                            this::updateWithResponse,
                            120L);
                    loading();
                    return false;
                }
                if (!"cancel".equals(action) && executing) {
                    loadingHasBeenLong = true;
                    notifyDataSetChanged();
                    return false;
                }
                if (!action.equals("cancel") && !action.equals("prev") && !validate()) return false;

                if (response == null) return true;
                Element command = response.findChild("command", "http://jabber.org/protocol/commands");
                if (command == null) return true;
                String status = command.getAttribute("status");
                if (status == null || (!status.equals("executing") && !action.equals("prev"))) return true;

                if (actionToWebview != null && !action.equals("cancel") && Build.VERSION.SDK_INT >= 23) {
                    actionToWebview.postWebMessage(new WebMessage("xmpp_xep0050/" + action), Uri.parse("*"));
                    return false;
                }

                final Iq packet = new Iq(Iq.Type.SET);
                packet.setTo(response.getFrom());
                final Element c = packet.addChild("command", Namespace.COMMANDS);
                c.setAttribute("node", mNode);
                c.setAttribute("sessionid", command.getAttribute("sessionid"));

                String formType = responseElement == null ? null : responseElement.getAttribute("type");
                if (!action.equals("cancel") &&
                        !action.equals("prev") &&
                        responseElement != null &&
                        responseElement.getName().equals("x") &&
                        responseElement.getNamespace().equals("jabber:x:data") &&
                        formType != null && formType.equals("form")) {

                    Data form = Data.parse(responseElement);
                    eu.siacs.conversations.xmpp.forms.Field actionList = form.getFieldByName("http://jabber.org/protocol/commands#actions");
                    if (actionList != null) {
                        actionList.setValue(action);
                        c.setAttribute("action", "execute");
                    }

                    responseElement.setAttribute("type", "submit");
                    Element rsm = responseElement.findChild("set", "http://jabber.org/protocol/rsm");
                    if (rsm != null) {
                        Element max = new Element("max", "http://jabber.org/protocol/rsm");
                        max.setContent("1000");
                        rsm.addChild(max);
                    }

                    c.addChild(responseElement);
                }

                if (c.getAttribute("action") == null) c.setAttribute("action", action);

                executing = true;
                lastRequestPacket = packet;
                xmppConnectionService.sendIqPacket(
                        getAccount(), packet, this::updateWithResponse, 120L);

                loading();
                return false;
            }

            public void refresh() {
                synchronized(this) {
                    if (waitingForRefresh) notifyDataSetChanged();
                }
            }

            protected void loading() {
                View v = getView();
                try {
                    loadingTimer.schedule(new TimerTask() {
                        @Override
                        public void run() {
                            View v2 = getView();
                            loading = true;

                            loadingTimer.schedule(new TimerTask() {
                                @Override
                                public void run() {
                                    loadingHasBeenLong = true;
                                    if (v == null && v2 == null) return;
                                    (v == null ? v2 : v).post(() -> notifyDataSetChanged());
                                }
                            }, 3000);

                            loadingTimer.schedule(new TimerTask() {
                                @Override
                                public void run() {
                                    loadingHasBeenLong = true;
                                    loadingHasBeenVeryLong = true;
                                    if (v == null && v2 == null) return;
                                    (v == null ? v2 : v).post(() -> notifyDataSetChanged());
                                }
                            }, 11500);

                            if (v == null && v2 == null) return;
                            (v == null ? v2 : v).post(() -> notifyDataSetChanged());
                        }
                    }, 500);
                } catch (final IllegalStateException e) { }
            }

            private void closeSession() {
                closed = true;
                executing = false;
                loadingTimer.cancel();
            }

            protected GridLayoutManager setupLayoutManager() {
                int spanCount = 1;

                Context ctx = mPager == null ? getView().getContext() : mPager.getContext();
                if (reported != null) {
                    float screenWidth = ctx.getResources().getDisplayMetrics().widthPixels;
                    TextPaint paint = ((TextView) LayoutInflater.from(mPager.getContext()).inflate(R.layout.command_result_cell, null)).getPaint();
                    float tableHeaderWidth = reported.stream().reduce(
                            0f,
                            (total, field) -> total + StaticLayout.getDesiredWidth(field.getLabel().or("--------") + "\t", paint),
                            (a, b) -> a + b
                    );

                    spanCount = tableHeaderWidth > 0.59 * screenWidth ? 1 : this.reported.size();
                }

                if (layoutManager != null && layoutManager.getSpanCount() != spanCount) {
                    items.clear();
                    notifyDataSetChanged();
                }

                layoutManager = new GridLayoutManager(ctx, spanCount);
                layoutManager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
                    @Override
                    public int getSpanSize(int position) {
                        if (getItemViewType(position) != TYPE_RESULT_CELL) return layoutManager.getSpanCount();
                        return 1;
                    }
                });
                return layoutManager;
            }

            protected void setBinding(CommandPageBinding b) {
                mBinding = b;
                // https://stackoverflow.com/a/32350474/8611
                mBinding.form.addOnItemTouchListener(new RecyclerView.OnItemTouchListener() {
                    @Override
                    public boolean onInterceptTouchEvent(RecyclerView rv, MotionEvent e) {
                        if(rv.getChildCount() > 0) {
                            int[] location = new int[2];
                            rv.getLocationOnScreen(location);
                            View childView = rv.findChildViewUnder(e.getX(), e.getY());
                            if (childView instanceof ViewGroup) {
                                childView = findViewAt((ViewGroup) childView, location[0] + e.getX(), location[1] + e.getY());
                            }
                            int action = e.getAction();
                            switch (action) {
                                case MotionEvent.ACTION_DOWN:
                                    if ((childView instanceof AbsListView && ((AbsListView) childView).canScrollList(1)) || childView instanceof WebView) {
                                        rv.requestDisallowInterceptTouchEvent(true);
                                    }
                                case MotionEvent.ACTION_UP:
                                    if ((childView instanceof AbsListView && ((AbsListView) childView).canScrollList(-11)) || childView instanceof WebView) {
                                        rv.requestDisallowInterceptTouchEvent(true);
                                    }
                            }
                        }

                        return false;
                    }

                    @Override
                    public void onRequestDisallowInterceptTouchEvent(boolean disallow) { }

                    @Override
                    public void onTouchEvent(RecyclerView rv, MotionEvent e) { }
                });
                mBinding.form.setLayoutManager(setupLayoutManager());
                mBinding.form.setAdapter(this);
                mBinding.actions.setAdapter(actionsAdapter);
                mBinding.actions.setOnItemClickListener((parent, v, pos, id) -> {
                    if (execute(pos)) {
                        removeSession(CommandSession.this);
                    }
                });

                actionsAdapter.notifyDataSetChanged();

                if (pendingResponsePacket != null) {
                    final Iq pending = pendingResponsePacket;
                    pendingResponsePacket = null;
                    updateWithResponseUiThread(pending);
                }
            }

            public View inflateUi(Context context, Consumer<ConversationPage> remover) {
                CommandPageBinding binding = DataBindingUtil.inflate(LayoutInflater.from(context), R.layout.command_page, null, false);
                setBinding(binding);
                return binding.getRoot();
            }

            // https://stackoverflow.com/a/36037991/8611
            private View findViewAt(ViewGroup viewGroup, float x, float y) {
                for(int i = 0; i < viewGroup.getChildCount(); i++) {
                    View child = viewGroup.getChildAt(i);
                    if (child instanceof ViewGroup && !(child instanceof AbsListView) && !(child instanceof WebView)) {
                        View foundView = findViewAt((ViewGroup) child, x, y);
                        if (foundView != null && foundView.isShown()) {
                            return foundView;
                        }
                    } else {
                        int[] location = new int[2];
                        child.getLocationOnScreen(location);
                        Rect rect = new Rect(location[0], location[1], location[0] + child.getWidth(), location[1] + child.getHeight());
                        if (rect.contains((int)x, (int)y)) {
                            return child;
                        }
                    }
                }

                return null;
            }
        }
    }
}
