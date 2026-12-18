package eu.siacs.conversations.parser;

import eu.siacs.conversations.services.ContentPersistenceDiagnostics;
import eu.siacs.conversations.storage.secure.IncomingMucEditResult;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.services.MamDiagnostics;

import android.os.Build;
import android.text.Html;
import android.util.Log;
import android.util.Pair;

import androidx.annotation.Nullable;

import com.google.common.base.Strings;

import net.java.otr4j.session.Session;
import net.java.otr4j.session.SessionStatus;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import eu.siacs.conversations.AppSettings;
import eu.siacs.conversations.BuildConfig;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.crypto.OtrService;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.crypto.axolotl.BrokenSessionException;
import eu.siacs.conversations.crypto.axolotl.NotEncryptedForThisDeviceException;
import eu.siacs.conversations.crypto.axolotl.OutdatedSenderException;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlMessage;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Bookmark;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Conversational;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.entities.Reaction;
import eu.siacs.conversations.entities.Presence;
import eu.siacs.conversations.entities.ReadByMarker;
import eu.siacs.conversations.entities.ReceiptRequest;
import eu.siacs.conversations.entities.RtpSessionStatus;
import eu.siacs.conversations.entities.ServiceDiscoveryResult;
import eu.siacs.conversations.http.HttpConnectionManager;
import eu.siacs.conversations.services.MessageArchiveService;
import eu.siacs.conversations.services.MucJoinDiagnostics;
import eu.siacs.conversations.services.QuickConversationsService;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.LocalizedContent;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.MucCorrectionAuthor;
import eu.siacs.conversations.xmpp.XmppConnection;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import eu.siacs.conversations.xmpp.MucModerationProtocol;
import eu.siacs.conversations.xmpp.MessageRetractionProtocol;
import eu.siacs.conversations.xmpp.chatstate.ChatState;
import eu.siacs.conversations.xmpp.jingle.JingleConnectionManager;
import eu.siacs.conversations.xmpp.jingle.JingleRtpConnection;
import eu.siacs.conversations.xmpp.pep.Avatar;
import im.conversations.android.xmpp.model.Extension;
import im.conversations.android.xmpp.model.axolotl.Encrypted;
import im.conversations.android.xmpp.model.carbons.Received;
import im.conversations.android.xmpp.model.carbons.Sent;
import im.conversations.android.xmpp.model.correction.Replace;
import im.conversations.android.xmpp.model.forward.Forwarded;
import im.conversations.android.xmpp.model.markers.Displayed;
import im.conversations.android.xmpp.model.occupant.OccupantId;
import im.conversations.android.xmpp.model.reactions.Reactions;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public class MessageParser extends AbstractParser
        implements Consumer<im.conversations.android.xmpp.model.stanza.Message> {
    private static final List<String> CLIENTS_SENDING_HTML_IN_OTR = Arrays.asList("Pidgin", "Adium", "Trillian");

    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH);

    private static final List<String> JINGLE_MESSAGE_ELEMENT_NAMES =
            Arrays.asList("accept", "propose", "proceed", "reject", "retract", "ringing", "finish");

    public MessageParser(final XmppConnectionService service, final Account account) {
        this(service, account, () -> true);
    }

    private final java.util.function.BooleanSupplier ownsInboundStream;

    public MessageParser(final XmppConnectionService service, final Account account,
            final java.util.function.BooleanSupplier ownsInboundStream) {
        super(service, account);
        this.ownsInboundStream = ownsInboundStream;
    }

    enum RoomStanzaIdentityDisposition {
        NONE,
        ACCEPT,
        SUPPRESS_MODERATED_REPLAY,
        REJECT_COLLISION
    }

    static boolean shouldExecuteInvite(final boolean forwarded, final boolean mamResult) {
        return !forwarded && !mamResult;
    }

    static RoomStanzaIdentityDisposition classifyRoomStanzaIdentity(
            @Nullable final String candidateRoomStanzaId,
            final boolean hasDurableModerationMarker,
            final boolean alreadyClaimed) {
        if (candidateRoomStanzaId == null || candidateRoomStanzaId.isEmpty()) {
            return RoomStanzaIdentityDisposition.NONE;
        }
        if (hasDurableModerationMarker) {
            return RoomStanzaIdentityDisposition.SUPPRESS_MODERATED_REPLAY;
        }
        return alreadyClaimed
                ? RoomStanzaIdentityDisposition.REJECT_COLLISION
                : RoomStanzaIdentityDisposition.ACCEPT;
    }

    static String applyLegacyRetractionFallback(
            final im.conversations.android.xmpp.model.stanza.Message packet) {
        if (packet == null) {
            return null;
        }
        final Element fasten = packet.findChild("apply-to", "urn:xmpp:fasten:0");
        if (fasten == null
                || fasten.findChild("retract", "urn:xmpp:message-retract:0") == null) {
            return null;
        }
        return fasten.getAttribute("id");
    }

    private static String extractStanzaId(
            Element packet, boolean isTypeGroupChat, Conversation conversation) {
        final Jid by;
        final boolean safeToExtract;
        if (isTypeGroupChat) {
            by = conversation.getJid().asBareJid();
            return conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS)
                    ? MucModerationProtocol.roomStanzaId(packet, by) : null;
        } else {
            Account account = conversation.getAccount();
            by = account.getJid().asBareJid();
            safeToExtract = account.getXmppConnection().getFeatures().stanzaIds();
        }
        return safeToExtract ? extractStanzaId(packet, by) : null;
    }

    private static String extractStanzaId(Account account, Element packet) {
        final boolean safeToExtract = account.getXmppConnection().getFeatures().stanzaIds();
        return safeToExtract ? extractStanzaId(packet, account.getJid().asBareJid()) : null;
    }

    private static String extractStanzaId(Element packet, Jid by) {
        for (Element child : packet.getChildren()) {
            if (child.getName().equals("stanza-id")
                    && Namespace.STANZA_IDS.equals(child.getNamespace())
                    && by.equals(Jid.Invalid.getNullForInvalid(child.getAttributeAsJid("by")))) {
                return child.getAttribute("id");
            }
        }
        return null;
    }

    @Nullable
    private static Element parseMessageAttachment(
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final Conversation conversation,
            final Message message,
            final Jid counterpart,
            final int status,
            final boolean isTypeGroupChat,
            final String replacementId) {
        if (conversation.getMode() != Conversation.MODE_SINGLE
                || isTypeGroupChat
                || message.isPrivateMessage()
                || replacementId != null
                || packet.findChild("reply", "urn:xmpp:reply:0") != null) {
            return null;
        }
        final Element attachTo =
                packet.findChildEnsureSingle("attach-to", Namespace.MESSAGE_ATTACHING);
        if (attachTo == null
                || !attachTo.getChildren().isEmpty()
                || attachTo.getContent() != null) {
            return null;
        }
        final String anchorId = attachTo.getAttribute("id");
        if (Strings.isNullOrEmpty(anchorId) || !anchorId.equals(anchorId.trim())) {
            return null;
        }
        if (!isAttachableMedia(message) && !isPotentialMediaCaption(message)) {
            return null;
        }
        // The anchor can arrive after this stanza (for example while OMEMO/media work is
        // completed asynchronously). Retain only the normalized relation here; the presentation
        // layer validates the anchor, sender, status and relation shape before grouping.
        return new Element("attach-to", Namespace.MESSAGE_ATTACHING).setAttribute("id", anchorId);
    }

    private static boolean isPotentialMediaCaption(final Message message) {
        final String body = message.getBody();
        return message.isTypeText()
                && !message.isFileOrImage()
                && !message.treatAsDownloadable()
                && !message.isOOb()
                && !message.isGeoUri()
                && body != null
                && !body.trim().isEmpty();
    }

    private static boolean hasMessageAttachment(final Message message) {
        for (final Element payload : message.getPayloads()) {
            if ("attach-to".equals(payload.getName())
                    && Namespace.MESSAGE_ATTACHING.equals(payload.getNamespace())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAttachableMedia(final Message message) {
        if (!message.isFileOrImage() && !message.treatAsDownloadable()) {
            return false;
        }
        final String mimeType = message.getMimeType();
        return mimeType != null
                && (mimeType.startsWith("image/") || mimeType.startsWith("video/"));
    }

    private static Jid getTrueCounterpart(Element mucUserElement, Jid fallback) {
        final Element item = mucUserElement == null ? null : mucUserElement.findChildEnsureSingle("item", Namespace.MUC_USER);
        Jid result =
                item == null ? null : Jid.Invalid.getNullForInvalid(item.getAttributeAsJid("jid"));
        return result != null ? result : fallback;
    }

    private static Jid archivedMucAuthor(Element message) {
        // Live presence can belong to a subsequent owner of the nickname.
        final var user = message.findChildEnsureSingle("x", Namespace.MUC_USER);
        final var item = user == null ? null : user.findChildEnsureSingle("item", Namespace.MUC_USER);
        final var jid = item == null ? null : Jid.Invalid.getNullForInvalid(item.getAttributeAsJid("jid"));
        return jid == null ? null : jid.asBareJid();
    }

    private static boolean clientMightSendHtml(Account account, Jid from) {
        String resource = from.getResource();
        if (resource == null) {
            return false;
        }
        Presence presence = account.getRoster().getContact(from).getPresences().getPresencesMap().get(resource);
        ServiceDiscoveryResult disco = presence == null ? null : presence.getServiceDiscoveryResult();
        if (disco == null) {
            return false;
        }
        return hasIdentityKnowForSendingHtml(disco.getIdentities());
    }

    private static boolean hasIdentityKnowForSendingHtml(List<ServiceDiscoveryResult.Identity> identities) {
        for (ServiceDiscoveryResult.Identity identity : identities) {
            if (identity.getName() != null) {
                if (CLIENTS_SENDING_HTML_IN_OTR.contains(identity.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean extractChatState(
            Conversation c,
            final boolean isTypeGroupChat,
            final im.conversations.android.xmpp.model.stanza.Message packet) {
        ChatState state = ChatState.parse(packet);
        if (state != null && c != null) {
            final Account account = c.getAccount();
            final Jid from = packet.getFrom();
            if (from.asBareJid().equals(account.getJid().asBareJid())) {
                c.setOutgoingChatState(state);
                if (state == ChatState.ACTIVE || state == ChatState.COMPOSING) {
                    if (c.getContact().isSelf()) {
                        return false;
                    }
                    mXmppConnectionService.markRead(c);
                    activateGracePeriod(account);
                }
                return false;
            } else {
                if (isTypeGroupChat) {
                    MucOptions.User user = c.getMucOptions().findUserByFullJid(from);
                    if (user != null) {
                        return user.setChatState(state);
                    } else {
                        return false;
                    }
                } else {
                    return c.setIncomingChatState(state);
                }
            }
        }
        return false;
    }

    private Message parseOtrChat(String body, Jid from, String id, Conversation conversation) {
        String presence;
        if (from.isBareJid()) {
            presence = "";
        } else {
            presence = from.getResource();
        }
        if (body.matches("^\\?OTRv\\d{1,2}\\?.*")) {
            conversation.endOtrIfNeeded();
        }
        if (!conversation.hasValidOtrSession()) {
            conversation.startOtrSession(presence, false);
        } else {
            String foreignPresence = conversation.getOtrSession().getSessionID().getUserID();
            if (!foreignPresence.equals(presence)) {
                conversation.endOtrIfNeeded();
                conversation.startOtrSession(presence, false);
            }
        }
        try {
            conversation.setLastReceivedOtrMessageId(id);
            Session otrSession = conversation.getOtrSession();
            body = otrSession.transformReceiving(body);
            SessionStatus status = otrSession.getSessionStatus();
            if (body == null && status == SessionStatus.ENCRYPTED) {
                mXmppConnectionService.onOtrSessionEstablished(conversation);
                return null;
            } else if (body == null && status == SessionStatus.FINISHED) {
                conversation.resetOtrSession();
                mXmppConnectionService.updateConversationUi();
                return null;
            } else if (body == null || (body.isEmpty())) {
                return null;
            }
            if (body.startsWith(CryptoHelper.FILETRANSFER)) {
                String key = body.substring(CryptoHelper.FILETRANSFER.length());
                conversation.setSymmetricKey(CryptoHelper.hexToBytes(key));
                return null;
            }
            if (clientMightSendHtml(conversation.getAccount(), from)) {
                Log.d(Config.LOGTAG, conversation.getAccount().getJid().asBareJid() + ": received OTR message from bad behaving client. escaping HTML…");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    body = Html.fromHtml(body, Html.FROM_HTML_MODE_LEGACY).toString();
                } else {
                    body = Html.fromHtml(body).toString();
                }
            }

            final OtrService otrService = conversation.getAccount().getOtrService();
            Message finishedMessage = new Message(conversation, body, Message.ENCRYPTION_OTR, Message.STATUS_RECEIVED);
            finishedMessage.setFingerprint(otrService.getFingerprint(otrSession.getRemotePublicKey()));
            conversation.setLastReceivedOtrMessageId(null);

            if (body.startsWith("?OTR")) {
                return null;
            }

            return finishedMessage;
        } catch (Exception e) {
            conversation.resetOtrSession();
            return null;
        }
    }

    private Message parseAxolotlChat(
            final Encrypted axolotlMessage,
            final Jid from,
            final Conversation conversation,
            final int status,
            final boolean checkedForDuplicates,
            final boolean postpone) {
        final AxolotlService service = conversation.getAccount().getAxolotlService();
        final XmppAxolotlMessage xmppAxolotlMessage;
        try {
            xmppAxolotlMessage = XmppAxolotlMessage.fromElement(axolotlMessage, from.asBareJid());
        } catch (final Exception e) {
            Log.d(
                    Config.LOGTAG,
                    conversation.getAccount().getJid().asBareJid()
                            + ": invalid omemo message received "
                            + e.getMessage());
            return null;
        }
        if (xmppAxolotlMessage.hasPayload()) {
            final XmppAxolotlMessage.XmppAxolotlPlaintextMessage plaintextMessage;
            try {
                plaintextMessage =
                        service.processReceivingPayloadMessage(xmppAxolotlMessage, postpone);
            } catch (BrokenSessionException e) {
                if (checkedForDuplicates) {
                    if (service.trustedOrPreviouslyResponded(from.asBareJid())) {
                        service.reportBrokenSessionException(e, postpone);
                        return new Message(
                                conversation, "", Message.ENCRYPTION_AXOLOTL_FAILED, status);
                    } else {
                        Log.d(
                                Config.LOGTAG,
                                "ignoring broken session exception because contact was not"
                                        + " trusted");
                        return new Message(
                                conversation, "", Message.ENCRYPTION_AXOLOTL_FAILED, status);
                    }
                } else {
                    Log.d(
                            Config.LOGTAG,
                            "ignoring broken session exception because checkForDuplicates failed");
                    return null;
                }
            } catch (NotEncryptedForThisDeviceException e) {
                return new Message(
                        conversation, "", Message.ENCRYPTION_AXOLOTL_NOT_FOR_THIS_DEVICE, status);
            } catch (OutdatedSenderException e) {
                return new Message(conversation, "", Message.ENCRYPTION_AXOLOTL_FAILED, status);
            }
            if (plaintextMessage != null) {
                eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.expectPayloadOutcome();
                Message finishedMessage =
                        new Message(
                                conversation,
                                plaintextMessage.getPlaintext(),
                                Message.ENCRYPTION_AXOLOTL,
                                status);
                finishedMessage.setFingerprint(plaintextMessage.getFingerprint());
                Log.d(
                        Config.LOGTAG,
                        AxolotlService.getLogprefix(finishedMessage.getConversation().getAccount())
                                + " Received Message with session fingerprint: "
                                + plaintextMessage.getFingerprint());
                return finishedMessage;
            }
        } else {
            Log.d(
                    Config.LOGTAG,
                    conversation.getAccount().getJid().asBareJid()
                            + ": received OMEMO key transport message");
            service.processReceivingKeyTransportMessage(xmppAxolotlMessage, postpone);
        }
        return null;
    }

    private Invite extractInvite(final Element message) {
        final Element mucUser = message.findChildEnsureSingle("x", Namespace.MUC_USER);
        if (mucUser != null) {
            final Element invite = mucUser.findChild("invite");
            if (invite != null) {
                final String password = mucUser.findChildContent("password");
                final Jid from = Jid.Invalid.getNullForInvalid(invite.getAttributeAsJid("from"));
                final Jid to = Jid.Invalid.getNullForInvalid(invite.getAttributeAsJid("to"));
                if (to != null && from == null) {
                    Log.d(Config.LOGTAG, "do not parse outgoing mediated invite");
                    return null;
                }
                final Jid room = Jid.Invalid.getNullForInvalid(message.getAttributeAsJid("from"));
                if (room == null) {
                    return null;
                }
                return new Invite(room, password, false, from);
            }
        }
        final Element conference = message.findChild("x", "jabber:x:conference");
        if (conference != null) {
            Jid from = Jid.Invalid.getNullForInvalid(message.getAttributeAsJid("from"));
            Jid room = Jid.Invalid.getNullForInvalid(conference.getAttributeAsJid("jid"));
            if (room == null) {
                return null;
            }
            return new Invite(room, conference.getAttribute("password"), true, from);
        }
        return null;
    }

    private void parseEvent(final Element event, final Jid from, final Account account) {
        final Element items = event.findChild("items");
        final String node = items == null ? null : items.getAttribute("node");
        if ("urn:xmpp:avatar:metadata".equals(node)) {
            Avatar avatar = Avatar.parseMetadata(items);
            if (avatar != null) {
                avatar.owner = from.asBareJid();
                if (mXmppConnectionService.getFileBackend().isAvatarCached(account, avatar)) {
                    if (account.getJid().asBareJid().equals(from)) {
                        if (account.setAvatar(avatar.getFilename())) {
                            mXmppConnectionService.databaseBackend.updateAccount(account);
                            mXmppConnectionService.notifyAccountAvatarHasChanged(account);
                        }
                        mXmppConnectionService.getAvatarService().clear(account);
                        mXmppConnectionService.updateConversationUi();
                        mXmppConnectionService.updateAccountUi();
                    } else {
                        final Contact contact = account.getRoster().getContact(from);
                        if (contact.setAvatar(avatar)) {
                            mXmppConnectionService.syncRoster(account);
                            mXmppConnectionService.getAvatarService().clear(contact);
                            mXmppConnectionService.updateConversationUi();
                            mXmppConnectionService.updateRosterUi();
                        }
                    }
                } else if (mXmppConnectionService.isDataSaverDisabled()) {
                    mXmppConnectionService.fetchAvatar(account, avatar);
                }
            }
        } else if (Namespace.NICK.equals(node)) {
            final Element i = items.findChild("item");
            final String nick = i == null ? null : i.findChildContent("nick", Namespace.NICK);
            if (nick != null) {
                setNick(account, from, nick);
            }
        } else if (AxolotlService.PEP_DEVICE_LIST.equals(node)) {
            Element item = items.findChild("item");
            final Set<Integer> deviceIds = IqParser.deviceIds(item);
            Log.d(
                    Config.LOGTAG,
                    AxolotlService.getLogprefix(account)
                            + "Received PEP device list "
                            + deviceIds
                            + " update from "
                            + from
                            + ", processing... ");
            final AxolotlService axolotlService = account.getAxolotlService();
            axolotlService.registerDevices(from, deviceIds);
        } else if (Namespace.BOOKMARKS.equals(node) && account.getJid().asBareJid().equals(from)) {
            final var connection = account.getXmppConnection();
            if (connection.getFeatures().bookmarksConversion()) {
                if (connection.getFeatures().bookmarks2()) {
                    Log.w(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": received storage:bookmark notification even though we"
                                    + " opted into bookmarks:1");
                }
                final Element i = items.findChild("item");
                final Element storage =
                        i == null ? null : i.findChild("storage", Namespace.BOOKMARKS);
                final Map<Jid, Bookmark> bookmarks = Bookmark.parseFromStorage(storage, account);
                mXmppConnectionService.processBookmarksInitial(account, bookmarks, true);
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid() + ": processing bookmark PEP event");
            } else {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring bookmark PEP event because bookmark conversion was"
                                + " not detected");
            }
        } else if (Namespace.BOOKMARKS2.equals(node) && account.getJid().asBareJid().equals(from)) {
            final Element item = items.findChild("item");
            final Element retract = items.findChild("retract");
            if (item != null) {
                final Bookmark bookmark = Bookmark.parseFromItem(item, account);
                if (bookmark != null) {
                    account.putBookmark(bookmark);
                    mXmppConnectionService.processModifiedBookmark(bookmark);
                    mXmppConnectionService.updateConversationUi();
                }
            }
            if (retract != null) {
                final Jid id = Jid.Invalid.getNullForInvalid(retract.getAttributeAsJid("id"));
                if (id != null) {
                    account.removeBookmark(id);
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid() + ": deleted bookmark for " + id);
                    mXmppConnectionService.processDeletedBookmark(account, id);
                    mXmppConnectionService.updateConversationUi();
                }
            }
        } else if (Config.MESSAGE_DISPLAYED_SYNCHRONIZATION
                && Namespace.MDS_DISPLAYED.equals(node)
                && account.getJid().asBareJid().equals(from)) {
            final Element item = items.findChild("item");
            mXmppConnectionService.processMdsItem(account, item);
        } else {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + " received pubsub notification for node="
                            + node);
        }
    }

    private void parseDeleteEvent(final Element event, final Jid from, final Account account) {
        final Element delete = event.findChild("delete");
        final String node = delete == null ? null : delete.getAttribute("node");
        if (Namespace.NICK.equals(node)) {
            Log.d(Config.LOGTAG, "parsing nick delete event from " + from);
            setNick(account, from, null);
        } else if (Namespace.BOOKMARKS2.equals(node) && account.getJid().asBareJid().equals(from)) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": deleted bookmarks node");
            deleteAllBookmarks(account);
        } else if (Namespace.AVATAR_METADATA.equals(node)
                && account.getJid().asBareJid().equals(from)) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": deleted avatar metadata node");
        }
    }

    private void parsePurgeEvent(final Element event, final Jid from, final Account account) {
        final Element purge = event.findChild("purge");
        final String node = purge == null ? null : purge.getAttribute("node");
        if (Namespace.BOOKMARKS2.equals(node) && account.getJid().asBareJid().equals(from)) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": purged bookmarks");
            deleteAllBookmarks(account);
        }
    }

    private void deleteAllBookmarks(final Account account) {
        final var previous = account.getBookmarkedJids();
        account.setBookmarks(Collections.emptyMap());
        mXmppConnectionService.processDeletedBookmarks(account, previous);
    }

    private void setNick(final Account account, final Jid user, final String nick) {
        if (user.asBareJid().equals(account.getJid().asBareJid())) {
            account.setDisplayName(nick);
            if (QuickConversationsService.isQuicksy()) {
                mXmppConnectionService.getAvatarService().clear(account);
            }
            mXmppConnectionService.checkMucRequiresRename();
        } else {
            Contact contact = account.getRoster().getContact(user);
            if (contact.setPresenceName(nick)) {
                mXmppConnectionService.syncRoster(account);
                mXmppConnectionService.getAvatarService().clear(contact);
            }
        }
        mXmppConnectionService.updateConversationUi();
        mXmppConnectionService.updateAccountUi();
    }

    private boolean handleErrorMessage(
            final Account account,
            final im.conversations.android.xmpp.model.stanza.Message packet) {
        if (packet.getType() == im.conversations.android.xmpp.model.stanza.Message.Type.ERROR) {
            if (packet.fromServer(account)) {
                final var forwarded =
                        getForwardedMessagePacket(packet, "received", Namespace.CARBONS);
                if (forwarded != null) {
                    return handleErrorMessage(account, forwarded.first);
                }
            }
            final Jid from = packet.getFrom();
            final String id = packet.getId();
            if (from != null && id != null) {
                final Message message = mXmppConnectionService.markMessage(account,
                        from.asBareJid(),
                        packet.getId(),
                        Message.STATUS_SEND_FAILED,
                        extractErrorMessage(packet));
                if (id.startsWith(JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX)) {
                    final String sessionId =
                            id.substring(
                                    JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX.length());
                    mXmppConnectionService
                            .getJingleConnectionManager()
                            .updateProposedSessionDiscovered(
                                    account,
                                    from,
                                    sessionId,
                                    JingleConnectionManager.DeviceDiscoveryState.FAILED);
                    return true;
                }
                if (id.startsWith(JingleRtpConnection.JINGLE_MESSAGE_PROCEED_ID_PREFIX)) {
                    final String sessionId = id.substring(JingleRtpConnection.JINGLE_MESSAGE_PROCEED_ID_PREFIX.length());
                    final String errorMessage = extractErrorMessage(packet);
                    mXmppConnectionService.getJingleConnectionManager().failProceed(account, from, sessionId, errorMessage);
                    return true;
                }
                mXmppConnectionService.markMessage(
                        account,
                        from.asBareJid(),
                        id,
                        Message.STATUS_SEND_FAILED,
                        extractErrorMessage(packet));
                final Element error = packet.findChild("error");
                final boolean pingWorthyError =
                        error != null
                                && (error.hasChild("not-acceptable")
                                        || error.hasChild("remote-server-timeout")
                                        || error.hasChild("remote-server-not-found"));
                if (pingWorthyError) {
                    Conversation conversation = mXmppConnectionService.find(account, from, null);
                    if (conversation != null && conversation.getMode() == Conversational.MODE_MULTI) {
                        if (conversation.getMucOptions().online()) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": received ping worthy error for seemingly online"
                                            + " muc at "
                                            + from);
                            mXmppConnectionService.mucSelfPingAndRejoin(conversation);
                        }
                    }
                }

                if (message != null) {
                    if (message.getEncryption() == Message.ENCRYPTION_OTR) {
                        Conversation conversation = (Conversation) message.getConversation();
                        conversation.endOtrIfNeeded();
                    }
                }
            }
            return true;
        }
        return false;
    }

    public static final class QueuedMamResult implements AutoCloseable {
        private final MessageArchiveService.Query query;
        private final eu.siacs.conversations.services.MamPersistenceBarrier.Result result;

        private QueuedMamResult(MessageArchiveService.Query query,
                eu.siacs.conversations.services.MamPersistenceBarrier.Result result) {
            this.query = query;
            this.result = result;
        }

        public boolean checksProtectedIdentity() {
            return result != null && query.isIdentityRepair();
        }

        @Override
        public void close() {
            if (result != null) {
                result.close();
                query.recoveryResultFinished();
            }
        }
    }

    /** Reserve page work before the stream is allowed to deliver the matching FIN. */
    public QueuedMamResult reserveMamResult(final im.conversations.android.xmpp.model.stanza.Message packet) {
        final Element wrapper = MessageArchiveService.Version.findResult(packet);
        if (wrapper == null) return null;
        final var query = mXmppConnectionService.getMessageArchiveService().findQuery(wrapper.getAttribute("queryid"));
        if (query == null || query.getAccount() != account
                || !query.canReserveMamResult(account, packet.getFrom(), ownsInboundStream.getAsBoolean())) {
            return new QueuedMamResult(query, null);
        }
        return new QueuedMamResult(query, query.beginMamResult());
    }

    @Override
    public void accept(final im.conversations.android.xmpp.model.stanza.Message original) {
        accept(original, null);
    }

    public void accept(final im.conversations.android.xmpp.model.stanza.Message original,
            QueuedMamResult queued) {
        final long __uiSource = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.MESSAGE);
        try {
        if (handleErrorMessage(account, original)) {
            return;
        }
        final im.conversations.android.xmpp.model.stanza.Message packet;
        Long timestamp = null;
        final boolean isForwarded;
        boolean isCarbon = false;
        String serverMsgId = null;
        final Element fin =
                original.findChild("fin", MessageArchiveService.Version.MAM_0.namespace);
        if (fin != null) {
            mXmppConnectionService
                    .getMessageArchiveService()
                    .processFinLegacy(fin, account, original.getFrom(), ownsInboundStream.getAsBoolean());
            return;
        }
        final Element result = MessageArchiveService.Version.findResult(original);
        final String queryId = result == null ? null : result.getAttribute("queryid");
        final MessageArchiveService.Query query =
                queued != null ? queued.query : queryId == null ? null
                        : mXmppConnectionService.getMessageArchiveService().findQuery(queryId);
        if (result != null && query == null) {
            mXmppConnectionService.getMessageArchiveService().observeUnmatchedRecoveryResult(
                    account, original.getFrom(), queryId == null);
            eu.siacs.conversations.services.MamDiagnostics.event(
                    eu.siacs.conversations.services.MamDiagnostics.Event.UNSOLICITED);
            Log.w(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": ignoring unsolicited or stale MAM result"
                            + (queryId == null ? " without queryid" : " for queryid=" + queryId));
            return;
        }
        // A forged cross-account/sender result must not acquire work in another Query.
        if (query != null && !query.admitsRecoveryEnvelope(account, original.getFrom(), ownsInboundStream.getAsBoolean(), false)) return;
        final var mamResult = queued != null ? queued.result : query == null ? null : query.beginMamResult();
        if (query != null && (mamResult == null || !mamResult.isOpen())) {
            query.observeTransport(MamDiagnostics.Transport.RESULT_PAGE_CLOSED);
            return;
        }
        final var persistenceTrace = query == null ? null : query.beginPersistenceDiagnostic();
        long mamParseStarted = 0;
        Long archiveTimestamp = null;
        MamArchiveIdentity.RoomId historicalRoomId = null;
        MessageArchiveService.CorrectionReplayIdentity correctionReplay = null;
        DatabaseBackend.DeferredMamArchive deferredArchive = null;
        try {
        mamParseStarted = query == null ? 0 : query.diagnostics.resultStarted();
        final boolean offlineMessagesRetrieved =
                account.getXmppConnection().isOfflineMessagesRetrieved();
        if (query != null && query.validFrom(original.getFrom())) {
            final var f = getForwardedMessagePacket(original, "result", query.version.namespace);
            if (f == null) {
                query.observeTransport(MamDiagnostics.Transport.RESULT_WRAPPER_INVALID);
                return;
            }
            timestamp = f.second;
            packet = f.first;
            final var archiveReplace = packet.getExtension(Replace.class);
            final boolean mam2RoomCorrection = query.muc() && query.version == MessageArchiveService.Version.MAM_2
                    && packet.getType() == im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT
                    && archiveReplace != null;
            if (query.muc()) {
                archiveTimestamp = mam2RoomCorrection && !hasUniqueArchiveDelay(result) ? null : archiveDelayTime(result);
                if (archiveTimestamp != null) timestamp = archiveTimestamp;
            }
            isForwarded = true;
            serverMsgId = result.getAttribute("id");

            query.incrementMessageCount();
            if (query.isBoundedMucPage()) {
                if (packet.getFrom() == null || !query.getWith().equals(packet.getFrom().asBareJid())) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.BOUNDARY);
                    return;
                }
                if (MucModerationProtocol.hasConflictingRoomStanzaIds(packet, query.getWith())) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT);
                    return;
                }
            }
            if (query.isIdentityRepair() && query.identityUsesArchiveId() && !query.noteIdentityTarget(serverMsgId)) {
                mamOutcome(mamResult, true);
                return;
            }
            if ((query.muc() && Strings.isNullOrEmpty(serverMsgId)) || !query.recordRecoveryResult(serverMsgId)) {
                query.observeTransport(MamDiagnostics.Transport.RESULT_ARCHIVE_ID_REJECTED);
                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.BOUNDARY);
                return;
            }
            if (query.muc()
                    && (packet.getFrom() == null || !query.getWith().equals(packet.getFrom().asBareJid()))) {
                query.observeTransport(MamDiagnostics.Transport.RESULT_INNER_WRONG_ROOM);
                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.BOUNDARY);
                return;
            }
            final boolean correctionPolicySkip = mam2RoomCorrection && !Strings.isNullOrEmpty(archiveReplace.getId())
                    && !query.isGapCursorLookup() && !query.isIdentityRepair()
                    && archiveTimestamp != null && query.excludesArchivedCorrection(archiveTimestamp);
            if (!correctionPolicySkip && !query.acceptsHistoryTimestamp(archiveTimestamp)) {
                final boolean correctionTimeMissing = mam2RoomCorrection && (archiveTimestamp == null || archiveTimestamp <= 0);
                mamOutcome(query, mamResult, false, correctionTimeMissing ? MamDiagnostics.Reason.EDIT_ARCHIVE_TIME_MISSING
                        : query.isDeferredHistoryPage() ? MamDiagnostics.Reason.BOUNDARY
                        : MamDiagnostics.Reason.RESULT_OUTSIDE_AUTOMATIC_WINDOW);
                return;
            }
            if (query.isIdentityRepair() && !query.identityUsesArchiveId() && !query.noteIdentityTarget(serverMsgId)) {
                mamOutcome(mamResult, true); // Exact-time pagination still needs the wrappers as RSM evidence.
                return;
            }
            if (query.muc() && !query.isGapCursorLookup()
                    && packet.getType() == im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT) {
                historicalRoomId = MamArchiveIdentity.inspect(packet, query.getWith(),
                        query.getConversation().getMucOptions().hasFeature(Namespace.STANZA_IDS));
                if (historicalRoomId.status() == MamArchiveIdentity.RoomIdStatus.CONFLICT) {
                    query.observeArchiveIdentity(historicalRoomId, null, MamDiagnostics.ArchiveIdentityOutcome.ROOM_ID_CONFLICT);
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT);
                    return;
                }
            }
            if (historicalRoomId == null && query.isDurableMucRecovery()
                    && MucModerationProtocol.hasConflictingRoomStanzaIds(packet, query.getWith())) {
                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT);
                return;
            }
            if (correctionPolicySkip) {
                // The admitted archive UID still participates in FIN validation. Retention excludes its payload.
                skipMamCorrectionByPolicy(query, mamResult);
                return;
            }
            if (mam2RoomCorrection && archiveReplace.getId() != null
                    && archiveTimestamp != null && archiveTimestamp > 0) {
                final var authorOccupant = packet.getOnlyExtension(OccupantId.class);
                final var options = query.getConversation().getMucOptions();
                correctionReplay = new MessageArchiveService.CorrectionReplayIdentity(
                        packet.getFrom(), archiveReplace.getId(), archiveTimestamp,
                        historicalRoomId == null ? null : historicalRoomId.id(),
                        authorOccupant == null ? null : options.acceptedOccupantId(authorOccupant.getId()),
                        archivedMucAuthor(packet));
            }
            final var withdrawnCorrection = correctionReplay == null ? null : query.withdrawnCorrectionIdentity(serverMsgId);
            if (!query.acceptsCorrectionReplay(serverMsgId, correctionReplay)
                    || withdrawnCorrection != null && !withdrawnCorrection.equals(correctionReplay)) {
                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_EVIDENCE_CONFLICT);
                return;
            }
            if (withdrawnCorrection != null
                    || !query.isCorrectionLookup() && query.isSettledCorrection(serverMsgId, correctionReplay)) {
                query.acknowledgeSettledCorrection(serverMsgId, correctionReplay);
                mamOutcome(mamResult, true);
                return;
            }
            if (query.isCorrectionLookup() && !isCorrectionLookupEvidence(query, packet,
                    archiveReplace, historicalRoomId, archiveTimestamp)) {
                mamOutcome(mamResult, true); // An evidence query does not import unrelated history.
                return;
            }
            if (query.isGapCursorLookup()) {
                final String roomId = MucModerationProtocol.roomStanzaId(packet, query.getWith());
                mamOutcome(query, mamResult, query.acceptGapCursorEvidence(serverMsgId, roomId, packet.getFrom()),
                        MamDiagnostics.Reason.GAP_IDENTITY_CONFLICT);
                return; // Boundary lookup has no content, receipt or OMEMO side effects.
            }
            if (query.isIdentityRepair()) {
                repairDeferredMamIdentity(query, mamResult, packet, historicalRoomId, serverMsgId, archiveTimestamp);
                return;
            }
            if (query.muc() && query.version == MessageArchiveService.Version.MAM_2) {
                deferredArchive = mXmppConnectionService.databaseBackend.findDeferredMamArchive(query.getConversation(), serverMsgId);
                if (deferredArchive != null && !isDeferredArchiveStanza(query.getConversation(), packet)) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                    return;
                }
            }
            if (query.isRecoveryPreview() && !isSafeRecentRecoveryOriginal(query.getConversation(), packet)) {
                // Apply corrections, receipts, retractions and OMEMO only in the chronological pass.
                deferMamPreview(query, mamResult, serverMsgId);
                return;
            }
            if (correctionReplay != null && finishCorrectionStaging(query, mamResult,
                    query.retireWithdrawnCorrectionReplay(serverMsgId,
                            () -> ownsInboundStream.getAsBoolean() && query.ownsMucResult() && mamResult.isOpen()))) {
                return;
            }
            if (handleErrorMessage(account, packet)) {
                query.noteMucResult(mamResult, MamDiagnostics.Disposition.CONTROL);
                mamOutcome(mamResult, true); // Error/control stanza has no timeline payload.
                return;
            }
        } else if (query != null) {
            Log.d(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": received mam result with invalid from ("
                            + original.getFrom()
                            + ") or queryId ("
                            + queryId
                            + ")");
            return;
        } else if (original.fromServer(account)
                && original.getType()
                        != im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT) {
            Pair<im.conversations.android.xmpp.model.stanza.Message, Long> f;
            f = getForwardedMessagePacket(original, Received.class);
            f = f == null ? getForwardedMessagePacket(original, Sent.class) : f;
            packet = f != null ? f.first : original;
            if (handleErrorMessage(account, packet)) {
                return;
            }
            timestamp = f != null ? f.second : null;
            isCarbon = f != null;
            isForwarded = isCarbon;
        } else {
            packet = original;
            isForwarded = false;
        }

        if (timestamp == null) {
            timestamp =
                    AbstractParser.parseTimestamp(original, AbstractParser.parseTimestamp(packet));
        }
        if (query != null) {
            query.recordResultTimestamp(timestamp);
            final Conversation owner = query.getConversation();
            if (owner != null && (owner.hasUnresolvedMucClear() || timestamp < owner.getLastClearHistory().getTimestamp())) {
                query.noteMucResult(mamResult, MamDiagnostics.Disposition.POLICY);
                mamOutcome(mamResult, true); // Explicit local history-clear policy, not a write.
                return;
            }
        }

        LocalizedContent body = packet.getBody();
        // Ambiguous metadata must not turn a MUC private message into direct traffic.
        final boolean hasMucUser = packet.hasChild("x", Namespace.MUC_USER);
        final Element mucUserElement = packet.findChildEnsureSingle("x", Namespace.MUC_USER);
        final boolean isTypeGroupChat =
                packet.getType()
                        == im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT;
        final String pgpEncrypted = packet.findChildContent("x", "jabber:x:encrypted");

        final Element oob = packet.findChild("x", Namespace.OOB);
        final String oobUrl = oob != null ? oob.findChildContent("url") : null;
        final var replace = packet.getExtension(Replace.class);
        final boolean hasMessageCorrection = replace != null;
        if (query != null && hasMessageCorrection) query.noteMucResult(mamResult, MamDiagnostics.Disposition.CORRECTION);
        var replacementId = replace == null ? null : replace.getId();
        if (replacementId == null) {
            replacementId = applyLegacyRetractionFallback(packet);
            if (replacementId != null) {
                // Legacy XEP-0424 fallback text is for clients that do not understand retraction.
                // Do not append another <body/> to the stanza: setBody("") would create a
                // duplicate default-language body, while the LocalizedContent captured above
                // would still contain the fallback text.
                body =
                        new LocalizedContent(
                                "",
                                body == null ? LocalizedContent.STREAM_LANGUAGE : body.language,
                                body == null ? 1 : body.count);
            }
        }
        final var axolotlEncrypted = packet.getOnlyExtension(Encrypted.class);
        int status;
        final Jid counterpart;
        final Jid to = packet.getTo();
        final Jid from = packet.getFrom();
        final Element originId = packet.findChild("origin-id", Namespace.STANZA_IDS);
        final String remoteMsgId;
        if (originId != null && originId.getAttribute("id") != null) {
            remoteMsgId = originId.getAttribute("id");
        } else {
            remoteMsgId = packet.getId();
        }
        boolean notify = false;

        if (from == null || !Jid.Invalid.isValid(from) || !Jid.Invalid.isValid(to)) {
            Log.e(Config.LOGTAG, "encountered invalid message from='" + from + "' to='" + to + "'");
            mamOutcome(mamResult, true); // Invalid-address policy rejection.
            return;
        }
        final MucModerationProtocol.ModerationTombstone archivedModerationTombstone =
                query != null && query.muc() && isTypeGroupChat
                        ? MucModerationProtocol.archivedTombstone(
                                packet, from, query.getWith())
                        : null;
        // XEP-0425 events are authoritative only when emitted by the bare MUC service.
        // Always consume their fallback body, including forged or unresolved events.
        final Element moderatedRetraction = MucModerationProtocol.moderatedRetraction(packet);
        if (moderatedRetraction != null) {
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.RETRACTED_OR_MODERATED);
            mamOutcome(mamResult, true); // Rejected/forged control events are intentionally consumed.
            if (isTypeGroupChat && from.isBareJid() && (query == null || query.muc())) {
                final Conversation room = mXmppConnectionService.find(account, from, null);
                final MucModerationProtocol.ModerationEvent event =
                        room == null || room.getMode() != Conversation.MODE_MULTI
                                ? null
                                : MucModerationProtocol.authoritativeLiveEvent(
                                        packet, from, room.getJid());
                if (event != null) {
                    mXmppConnectionService.applyMessageModeration(
                            room, event.targetId, event.by, event.reason, timestamp);
                    if (mamResult != null) {
                        mamOutcome(query, mamResult, mXmppConnectionService.databaseBackend
                                .getMessageModeration(room, event.targetId) != null,
                                MamDiagnostics.Reason.MODERATION_NOT_DURABLE);
                    }
                }
            } else {
                Log.d(Config.LOGTAG, "ignoring non-service MUC moderation event");
            }
            return;
        }

        // An archive tombstone is not a user-visible message.
        // Its id refers to the retraction request, NOT the target.
        // Never retire content based on a tombstone alone.
        if (MessageRetractionProtocol.isPlainRetractionTombstone(packet)) {
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.RETRACTED_OR_MODERATED);
            mamOutcome(mamResult, true); // Tombstone contains no recoverable user payload.
            if (query != null) {
                query.incrementActualMessageCount();
            }
            return;
        }

        if (MessageRetractionProtocol.isPlainRetractionMessage(packet)) {
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.RETRACTED_OR_MODERATED);
            mamOutcome(mamResult, true); // Invalid control is an explicit skip; valid work checked below.
            // Always consume fallback, including malformed or rejected events.
            // The MAM wrapper has already been validated above.
            final boolean trustedMucTransport =
                    MessageRetractionProtocol.isTrustedMucDelivery(
                            isTypeGroupChat,
                            from,
                            query != null && query.muc()
                                    ? query.getWith() : null,
                            isForwarded,
                            query != null && query.muc());

            if (trustedMucTransport) {
                final Conversation room =
                        mXmppConnectionService.find(
                                account, from.asBareJid(), null);

                if (room != null
                        && room.getMode() == Conversation.MODE_MULTI
                        && room.getJid().asBareJid()
                                .equals(from.asBareJid())) {
                    final OccupantId occupant =
                            packet.getOnlyExtension(OccupantId.class);
                    final String occupantId = occupant == null
                            ? null
                            : room.getMucOptions().acceptedOccupantId(
                                    occupant.getId());

                    final String targetId =
                            MessageRetractionProtocol
                                    .plainRetractionTarget(packet);

                    final boolean archived = query != null && query.muc();
                    final boolean trustedRoomId = room.getMucOptions().hasFeature(Namespace.STANZA_IDS);
                    if (trustedRoomId && MucModerationProtocol.hasConflictingRoomStanzaIds(packet, room.getJid())) {
                        mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT);
                        return;
                    }
                    final String eventId = trustedRoomId ? MucModerationProtocol.roomStanzaId(packet, room.getJid()) : null;
                    final String clientKey = MessageRetractionProtocol.journalKey(null, null, packet.getId(), targetId, from);
                    final String eventKey = MessageRetractionProtocol.journalKey(eventId,
                            archived ? serverMsgId : null, packet.getId(), targetId, from);
                    final boolean authoritativeEvent = eventId != null
                            || (archived && Strings.isNullOrEmpty(packet.getId()));
                    final String legacyId = archived && Strings.isNullOrEmpty(packet.getId())
                            && !Strings.isNullOrEmpty(serverMsgId)
                            ? "mam:" + com.google.common.hash.Hashing.sha256().hashUnencodedChars(serverMsgId)
                            : packet.getId();
                    final String requestId = mXmppConnectionService.databaseBackend.recordIncomingMucRetraction(
                            room, legacyId, clientKey, eventKey, authoritativeEvent, targetId, from, occupantId,
                            System.currentTimeMillis(), reason -> {
                                if (query != null) query.noteRecoveryFailure(reason);
                            });

                    mamOutcome(query, mamResult, requestId != null, MamDiagnostics.Reason.RETRACTION_NOT_DURABLE);
                    if (requestId != null) {
                        // Only a verified author retraction may retire content.
                        final boolean verified =
                                mXmppConnectionService.databaseBackend
                                        .verifyUnverifiedMucRetraction(
                                                room, requestId);
                        if (verified) {
                            mXmppConnectionService.applyVerifiedMucRetraction(
                                    room, requestId);
                        }
                    }
                }
            }
            return;
        }

        if (query != null && !query.muc() && isTypeGroupChat) {
            Log.e(
                    Config.LOGTAG,
                    account.getJid().asBareJid()
                            + ": received groupchat ("
                            + from
                            + ") message on regular MAM request. skipping");
            mamOutcome(mamResult, true); // Wrong archive/type policy rejection.
            return;
        }
        final Jid mucTrueCounterPart;
        final OccupantId occupant;
        if (isTypeGroupChat) {
            final Conversation conversation =
                    mXmppConnectionService.find(account, from.asBareJid(), null);
            final Jid mucTrueCounterPartByPresence;
            if (conversation != null) {
                final var mucOptions = conversation.getMucOptions();
                final OccupantId candidateOccupant = packet.getOnlyExtension(OccupantId.class);
                occupant =
                        candidateOccupant != null
                                        && mucOptions.acceptedOccupantId(candidateOccupant.getId())
                                                != null
                                ? candidateOccupant
                                : null;
                final var user =
                        occupant == null ? null : mucOptions.findUserByOccupantId(occupant.getId());
                mucTrueCounterPartByPresence = user == null ? null : user.getRealJid();
            } else {
                occupant = null;
                mucTrueCounterPartByPresence = null;
            }
            mucTrueCounterPart =
                    getTrueCounterpart(
                            (query != null && query.safeToExtractTrueCounterpart())
                                    ? mucUserElement
                                    : null,
                            mucTrueCounterPartByPresence);
        } else if (mucUserElement != null) {
            final Conversation conversation =
                    mXmppConnectionService.find(account, from.asBareJid(), null);
            if (conversation != null) {
                final var mucOptions = conversation.getMucOptions();
                final OccupantId candidateOccupant = packet.getOnlyExtension(OccupantId.class);
                occupant =
                        candidateOccupant != null
                                        && mucOptions.acceptedOccupantId(candidateOccupant.getId())
                                                != null
                                ? candidateOccupant
                                : null;
            } else {
                occupant = null;
            }
            mucTrueCounterPart = null;
        } else {
            mucTrueCounterPart = null;
            occupant = null;
        }
        boolean isProperlyAddressed = (to != null) && (!to.isBareJid() || account.countPresences() == 0);
        boolean isMucStatusMessage =
                Jid.Invalid.hasValidFrom(packet)
                        && from.isBareJid()
                        && mucUserElement != null
                        && mucUserElement.hasChild("status");
        boolean selfAddressed;
        if (packet.fromAccount(account)) {
            status = Message.STATUS_SEND;
            selfAddressed = to == null || account.getJid().asBareJid().equals(to.asBareJid());
            if (selfAddressed) {
                counterpart = from;
            } else {
                counterpart = to;
            }
        } else {
            status = Message.STATUS_RECEIVED;
            counterpart = from;
            selfAddressed = false;
        }

        final Invite invite = extractInvite(packet);
        if (invite != null) {
            if (!shouldExecuteInvite(isForwarded, query != null)) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring historical/forwarded MUC invite to "
                                + invite.jid);
                mamOutcome(mamResult, true); // Historical invites do not execute or create messages.
                return;
            }
            if (invite.jid.asBareJid().equals(account.getJid().asBareJid())) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignore invite to "
                                + invite.jid
                                + " because it matches account");
            } else if (isTypeGroupChat) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring invite to "
                                + invite.jid
                                + " because it was received as group chat");
            } else if (invite.direct
                    && (hasMucUser
                            || invite.inviter == null
                            || mXmppConnectionService.isMuc(account, invite.inviter))) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring direct invite to "
                                + invite.jid
                                + " because it was received in MUC");
            } else {
                invite.execute(account);
                return;
            }
        }

        Jid nextCounterpart = null;

        final boolean conversationIsProbablyMuc = isTypeGroupChat || hasMucUser || account.getXmppConnection().getMucServersWithholdAccount().contains(counterpart.getDomain().toString());

        final boolean isOTR = body != null && body.content.startsWith("?OTR") && Config.supportOtr();
        final boolean correctOTR = !isForwarded && !isTypeGroupChat && isProperlyAddressed;

        if ((conversationIsProbablyMuc && !isTypeGroupChat) || (!Strings.isNullOrEmpty(counterpart.getResource()) && isOTR && correctOTR)) {
            nextCounterpart = counterpart;
        }

        final Element reactions = packet.findChild("reactions", "urn:xmpp:reactions:0");
        /*if (body == null) {
            if (reactions != null && reactions.getAttribute("id") != null) {
                final Conversation conversation = mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart);
                if (conversation != null) {
                    final Message reactionTo = conversation.findMessageWithRemoteIdAndCounterpart(reactions.getAttribute("id"), null);
                    if (reactionTo != null) {
                        String bodyS = reactionTo.reply().getBody();
                        for (Element el : reactions.getChildren()) {
                            if (el.getName().equals("reaction") && el.getNamespace().equals("urn:xmpp:reactions:0")) {
                                bodyS += el.getContent();
                            }
                        }
                        body = new LocalizedContent(bodyS, "en", 1);
                        final Message previousReaction = conversation.findMessageReactingTo(reactions.getAttribute("id"), counterpart);
                        if (previousReaction != null) replacementId = previousReaction.replyId();
                    }
                }
            }
        } */

        if (nextCounterpart == null && conversationIsProbablyMuc && mXmppConnectionService.checkIsArchived(account, counterpart.asBareJid(), nextCounterpart)) {
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.POLICY);
            mamOutcome(mamResult, true); // Explicitly archived local conversation.
            return;
        }

        if ((body != null || pgpEncrypted != null || (axolotlEncrypted != null && axolotlEncrypted.hasChild("payload")) || oobUrl != null || archivedModerationTombstone != null) && !isMucStatusMessage) {
            if (query != null && (query.isDurableMucRecovery() || query.isBoundedMucPage())
                    && timestamp < query.getMucRetentionFloor()) {
                query.noteMucResult(mamResult, MamDiagnostics.Disposition.POLICY);
                mamOutcome(mamResult, true); // Retention also fences mutation by old originals and edits.
                return;
            }

            if (query != null && query.muc()) {
                final Conversation archiveRoom = query.getConversation();
                final String wireSid = historicalRoomId == null ? null : historicalRoomId.id();
                final String dispositionCandidate = wireSid == null ? serverMsgId : wireSid;
                if (hasMucRoomTombstone(archiveRoom, dispositionCandidate)) {
                    final String provenSid = wireSid != null ? wireSid
                            : verifiedMucMamTombstoneRoomId(query, historicalRoomId, serverMsgId, from,
                                    occupant == null ? null : occupant.getId(), deferredArchive);
                    if (provenSid == null) {
                        query.observeArchiveIdentity(historicalRoomId, null,
                                MamDiagnostics.ArchiveIdentityOutcome.TOMBSTONE_PROOF_REQUIRED);
                        mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ARCHIVE_MAPPING_REQUIRED);
                        return;
                    }
                    if (provenSid.equals(dispositionCandidate) || hasMucRoomTombstone(archiveRoom, provenSid)) {
                        query.noteMucResult(mamResult, MamDiagnostics.Disposition.RETRACTED_OR_MODERATED);
                        query.incrementActualMessageCount();
                        mamOutcome(mamResult, true);
                        return;
                    }
                    // A stored archive UID with a verified, different room SID is an independent replay.
                }
            }

            final Conversation conversation = mXmppConnectionService.findOrCreateConversation(account, counterpart.asBareJid(), null, conversationIsProbablyMuc, nextCounterpart != null, false, nextCounterpart);
            final boolean conversationMultiMode = conversation.getMode() == Conversation.MODE_MULTI;
            final boolean rootMuc = conversationMultiMode && nextCounterpart == null;
            final Long legacyRoomStamp = rootMuc && query == null ? delayTime(packet) : null;
            if (legacyRoomStamp != null && (conversation.hasUnresolvedMucClear()
                    || legacyRoomStamp < conversation.getLastClearHistory().getTimestamp()
                    || legacyRoomStamp < mXmppConnectionService.getMessageArchiveService()
                            .verifiedMucRetentionFloor(conversation))) return;

            if (serverMsgId == null) {
                serverMsgId = extractStanzaId(packet, isTypeGroupChat, conversation);
            }

            if (selfAddressed) {
                // don’t store serverMsgId on reflections for edits
                final var reflectedServerMsgId =
                        Strings.isNullOrEmpty(replacementId) ? serverMsgId : null;
                if (mXmppConnectionService.markMessage(
                        conversation,
                        remoteMsgId,
                        Message.STATUS_SEND_RECEIVED,
                        reflectedServerMsgId)) {
                    acknowledgeMamReflection(query, mamResult, conversation.findSentMessageWithUuid(remoteMsgId));
                    return;
                }
                status = Message.STATUS_RECEIVED;
                if (remoteMsgId != null
                        && conversation.findMessageWithRemoteId(remoteMsgId, counterpart) != null) {
                    if (mamResult != null) {
                        mamOutcome(query, mamResult, mXmppConnectionService.isMamMessagePersisted(
                                conversation.findMessageWithRemoteId(remoteMsgId, counterpart)),
                                MamDiagnostics.Reason.REFLECTION_NOT_DURABLE);
                    }
                    return;
                }
            }

            if (isTypeGroupChat) {
                final var mucOptions = conversation.getMucOptions();
                if (query != null && query.muc() && replace != null && replace.getId() != null) {
                    final Boolean persisted = mXmppConnectionService.persistOwnArchivedEdit(
                            account, conversation, packet, replace.getId(),
                            query.getConversation() == conversation ? result.getAttribute("id") : null,
                            ownsInboundStream);
                    if (persisted != null) {
                        mamOutcome(query, mamResult, persisted, MamDiagnostics.Reason.EDIT_NOT_DURABLE);
                        return;
                    }
                }
                final boolean currentSelf = mucOptions.isSelf(counterpart);
                if (query == null && !isForwarded && replace != null
                        && replace.getId() != null && mXmppConnectionService.consumeOwnMucEditReflection(
                            account, conversation, packet, replace.getId(), ownsInboundStream)) {
                    return;
                }
                final boolean verifiedRenameEcho = !currentSelf
                        && mucOptions.isVerifiedPendingSelfNickEcho(
                                counterpart, remoteMsgId,
                                id -> conversation.findSentMessageWithUuid(id) != null);
                if (Config.SCS_OWN_MUC_EDIT_WRITER && replacementId == null && body != null) {
                    final boolean currentRoomEcho = !isForwarded && (currentSelf || verifiedRenameEcho);
                    final String archiveId = query != null && query.muc() && query.getConversation() == conversation
                            ? result.getAttribute("id") : null;
                    final boolean ownArchive = archiveId != null && !archiveId.isBlank()
                            && occupant != null && mucOptions.isSelf(occupant.getId());
                    if (currentRoomEcho || ownArchive) {
                        final String roomId = MucModerationProtocol.roomStanzaId(packet, conversation.getJid());
                        final Boolean persisted = mXmppConnectionService.consumeManagedOriginalReflection(
                                conversation, remoteMsgId, serverMsgId,
                                roomId, ownArchive, ownsInboundStream);
                        if (persisted != null) {
                            mamOutcome(query, mamResult, persisted, MamDiagnostics.Reason.REFLECTION_NOT_DURABLE);
                            return;
                        }
                    }
                }
                final String reflectedOccupant = occupant == null ? null : mucOptions.acceptedOccupantId(occupant.getId());
                final boolean verifiedSelfOccupant = reflectedOccupant != null && mucOptions.isSelf(reflectedOccupant);
                if (currentSelf || verifiedRenameEcho || verifiedSelfOccupant) {
                    status = Message.STATUS_SEND_RECEIVED;
                    isCarbon = true; // not really carbon but received from another resource
                    final String reflectedRoomId = MamArchiveIdentity.inspect(packet, conversation.getJid().asBareJid(),
                            mucOptions.hasFeature(Namespace.STANZA_IDS)).id();
                    final Message sent = remoteMsgId == null ? null : conversation.findSentMessageWithUuid(remoteMsgId);
                    if (mucOptions.online() && sent != null && !sent.isCarbon() && !sent.isPrivateMessage()
                            && Message.canAcknowledgeOwnMucReflection(sent.getStatus())
                            && sent.getCounterpart() != null
                            && (sent.getCounterpart().equals(counterpart) || verifiedRenameEcho || verifiedSelfOccupant)
                            && replacementId == null && !hasMessageCorrection
                            && !isForwarded && !packet.hasChild("delay", "urn:xmpp:delay")
                            && sent.getWireUuid().equals(remoteMsgId)
                            && (originId != null || Objects.equals(remoteMsgId, packet.getId()))
                            && !sent.isDeleted() && !sent.isModerated() && !sent.isRetracted()
                            && (occupant == null || sent.getOccupantId() == null || sent.getOccupantId().equals(occupant.getId()))) {
                        if (!ownsInboundStream.getAsBoolean() || !mXmppConnectionService.isMamMessagePersisted(sent)) {
                            throw new XmppConnection.InboundPersistenceException();
                        }
                        if (mXmppConnectionService.databaseBackend.acknowledgeOwnMucReflection(
                                conversation, sent, counterpart, reflectedRoomId, reflectedOccupant,
                                reflectedRoomId == null ? account.getXmppConnection().inboundMucDeliveryUuid() : null,
                                ownsInboundStream)) {
                            synchronized (sent) {
                                try (var hold = ContentPersistenceDiagnostics.begin(
                                        ContentPersistenceDiagnostics.Stage.MESSAGE_MONITOR_HOLD, sent)) {
                                    if (sent.getStatus() == Message.STATUS_UNSEND || sent.getStatus() == Message.STATUS_SEND)
                                        sent.setStatus(status);
                                    sent.setCounterpart(counterpart);
                                    if (reflectedOccupant != null) sent.setOccupantId(reflectedOccupant);
                                    if (reflectedRoomId != null) {
                                        sent.setRoomStanzaId(reflectedRoomId);
                                        sent.setServerMsgId(reflectedRoomId);
                                    }
                                }
                            }
                            conversation.markTimelineChanged();
                            mXmppConnectionService.updateConversationUi();
                            mamOutcome(mamResult, true);
                            return;
                        }
                    }
                    // Without a confirmed target the reflection follows the same original-message
                    // identity checks as a delivery from another device.
                } else {
                    status = Message.STATUS_RECEIVED;
                }
            }
            final Message message;
            if (archivedModerationTombstone != null) {
                message = new Message(conversation, "", Message.ENCRYPTION_NONE, status);
            } else if (isOTR) {
                if (correctOTR && !conversationMultiMode) {
                    message = parseOtrChat(body.content, from, remoteMsgId, conversation);
                    if (message == null) {
                        return;
                    }
                } else {
                    Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": ignoring OTR message from " + from + " isForwarded=" + Boolean.toString(isForwarded) + ", isProperlyAddressed=" + Boolean.valueOf(isProperlyAddressed));
                    mamOutcome(mamResult, true);
                    return;
                }
            } else if (pgpEncrypted != null) {
                message = new Message(conversation, pgpEncrypted, Message.ENCRYPTION_PGP, status);
            } else if (axolotlEncrypted != null && Config.supportOmemo()) {
                Jid origin;
                Set<Jid> fallbacksBySourceId = Collections.emptySet();
                if (conversationMultiMode) {
                    final Jid fallback =
                            conversation.getMucOptions().getTrueCounterpart(counterpart);
                    origin = getTrueCounterpart(query != null ? mucUserElement : null, fallback);
                    if (origin == null) {
                        try {
                            fallbacksBySourceId =
                                    account.getAxolotlService()
                                            .findCounterpartsBySourceId(
                                                    XmppAxolotlMessage.parseSourceId(
                                                            axolotlEncrypted));
                        } catch (IllegalArgumentException e) {
                            // ignoring
                        }
                    }
                    if (origin == null && fallbacksBySourceId.isEmpty()) {
                        Log.d(
                                Config.LOGTAG,
                                "axolotl message in anonymous conference received and no possible"
                                        + " fallbacks");
                        return;
                    }
                } else {
                    fallbacksBySourceId = Collections.emptySet();
                    origin = from;
                }

                final boolean liveMessage =
                        query == null && !isTypeGroupChat && !hasMucUser;
                final boolean checkedForDuplicates =
                        liveMessage
                                || (serverMsgId != null
                                        && remoteMsgId != null
                                        && !conversation.possibleDuplicate(
                                                serverMsgId, remoteMsgId));

                if (origin != null) {
                    message =
                            parseAxolotlChat(
                                    axolotlEncrypted,
                                    origin,
                                    conversation,
                                    status,
                                    checkedForDuplicates,
                                    query != null);
                } else {
                    Message trial = null;
                    for (Jid fallback : fallbacksBySourceId) {
                        trial =
                                parseAxolotlChat(
                                        axolotlEncrypted,
                                        fallback,
                                        conversation,
                                        status,
                                        checkedForDuplicates && fallbacksBySourceId.size() == 1,
                                        query != null);
                        if (trial != null) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": decoded muc message using fallback");
                            origin = fallback;
                            break;
                        }
                    }
                    message = trial;
                }
                if (message == null) {
                    if (query == null && extractChatState(mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart), isTypeGroupChat, packet)) {
                        final long __uiTyping = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.TYPING);
                    try { mXmppConnectionService.updateConversationUi(); } finally { UiPerformanceDiagnostics.popSource(__uiTyping); }
                    }
                    if (query != null && status == Message.STATUS_SEND && remoteMsgId != null) {
                        Message previouslySent = conversation.findSentMessageWithUuid(remoteMsgId);
                        if (previouslySent != null
                                && previouslySent.getServerMsgId() == null
                                && serverMsgId != null) {
                            previouslySent.setServerMsgId(serverMsgId);
                            mamOutcome(query, mamResult,
                                    mXmppConnectionService.updateMamMessage(previouslySent, false)
                                            && mXmppConnectionService.isMamMessagePersisted(previouslySent),
                                    MamDiagnostics.Reason.REFLECTION_NOT_DURABLE);
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": encountered previously sent OMEMO message without"
                                            + " serverId. updating...");
                            return;
                        }
                    }
                    if (mamResult != null) {
                        final boolean scopedArchive = historicalRoomId != null && query.supportsDeferredIdentity();
                        final Message archived = serverMsgId == null ? null
                                : scopedArchive ? verifiedOmemoArchiveReplay(conversation, historicalRoomId, serverMsgId,
                                        counterpart, occupant == null ? null : occupant.getId())
                                    : mXmppConnectionService.databaseBackend.getMessageWithServerMsgId(conversation, serverMsgId);
                        final boolean durable = mXmppConnectionService.isMamMessagePersisted(archived);
                        mamOutcome(query, mamResult, durable && (!scopedArchive
                                        || query.ownsMucResult() && ownsInboundStream.getAsBoolean()),
                                MamDiagnostics.Reason.OMEMO_RESULT_UNAVAILABLE);
                    }
                    return;
                }
                if (conversationMultiMode) {
                    message.setTrueCounterpart(origin);
                }
            } else if (body == null && oobUrl != null) {
                message = new Message(conversation, oobUrl, Message.ENCRYPTION_NONE, status);
                message.setOob(true);
            } else {
                message = new Message(conversation, body.content, Message.ENCRYPTION_NONE, status);
                if (body.count > 1) {
                    message.setBodyLanguage(body.language);
                }
            }

            message.setCounterpart(counterpart);
            message.setRemoteMsgId(remoteMsgId);
            message.setServerMsgId(serverMsgId);
            if (query != null && query.muc() && isTypeGroupChat && !message.isPrivateMessage()) {
                message.setMamCursorNamespace(query.version.namespace);
            }
            if (conversationMultiMode && isTypeGroupChat) {
                // A room stanza ID is useful only while it remains unambiguous inside this
                // conversation. Do not let a forwarded client-supplied collision become a
                // moderation identity even if the server preserved a matching by=room attribute.
                final String candidateRoomStanzaId = historicalRoomId == null
                        ? MucModerationProtocol.roomStanzaId(packet, conversation.getJid())
                        : historicalRoomId.id();

                if (candidateRoomStanzaId != null
                        && mXmppConnectionService.databaseBackend
                                .hasVerifiedMucRetractionForRoomStanzaId(
                                        conversation, candidateRoomStanzaId)) {
                    message.markRetracted();
                    if (query != null) {
                        query.incrementActualMessageCount();
                    }
                    Log.d(Config.LOGTAG,
                            "suppressing durably retracted MUC original");
                    mamOutcome(mamResult, true);
                    return;
                }

                final var knownModeration =
                        candidateRoomStanzaId == null
                                ? null
                                : mXmppConnectionService.databaseBackend.getMessageModeration(
                                        conversation, candidateRoomStanzaId);
                final boolean roomStanzaIdClaimed =
                        candidateRoomStanzaId != null
                                && knownModeration == null
                                && (conversation.findMessageWithRoomStanzaId(candidateRoomStanzaId)
                                                != null
                                        || mXmppConnectionService.databaseBackend
                                                .hasMessageWithRoomStanzaId(
                                                        conversation, candidateRoomStanzaId));

                switch (classifyRoomStanzaIdentity(
                        candidateRoomStanzaId,
                        knownModeration != null,
                        roomStanzaIdClaimed)) {
                    case SUPPRESS_MODERATED_REPLAY:
                        // A durable moderation marker is an immutable local tombstone. MAM can
                        // legitimately replay the original stanza after the live moderation event;
                        // do not let the collision guard strip its identity and resurrect content.
                        // Scrub transient plaintext now and consume the stanza without persisting a
                        // second row for the same room-issued ID.
                        message.setRoomStanzaId(candidateRoomStanzaId);
                        message.markModerated(
                                knownModeration.by,
                                knownModeration.reason,
                                knownModeration.stamp);
                        if (query != null) {
                            query.incrementActualMessageCount();
                        }
                        Log.d(
                                Config.LOGTAG,
                                "suppressing replay of durably moderated MUC message");
                        mamOutcome(mamResult, true);
                        return;
                    case ACCEPT:
                        message.setRoomStanzaId(candidateRoomStanzaId);
                        break;
                    case REJECT_COLLISION:
                        Log.w(
                                Config.LOGTAG,
                                "ignoring duplicate MUC room stanza-id in conversation");
                        break;
                    case NONE:
                    default:
                        break;
                }
            }
            message.setCarbon(isCarbon);
            message.setTime(timestamp);
            if (archivedModerationTombstone != null) {
                long moderatedAt = timestamp;
                if (archivedModerationTombstone.stamp != null) {
                    try {
                        moderatedAt =
                                AbstractParser.parseTimestamp(
                                        archivedModerationTombstone.stamp);
                    } catch (java.text.ParseException ignored) {
                        // Preserve archive timestamp if the optional stamp is invalid.
                    }
                }
                message.markModerated(
                        archivedModerationTombstone.by,
                        archivedModerationTombstone.reason,
                        moderatedAt);
            }
            if (body != null && body.content != null && body.content.equals(oobUrl)) {
                message.setOob(true);
            }
            message.markable = packet.hasChild("markable", "urn:xmpp:chat-markers:0");
            final Element attachment =
                    parseMessageAttachment(
                            packet,
                            conversation,
                            message,
                            counterpart,
                            status,
                            isTypeGroupChat,
                            replacementId);
            if (attachment != null) {
                message.addPayload(attachment);
            }
            if (reactions != null) message.addPayload(reactions);
            for (Element el : packet.getChildren()) {
                String name = el.getName();
                String ns = el.getNamespace();
                if (
                    ("reply".equals(name) && "urn:xmpp:reply:0".equals(ns)) ||
                    ("fallback".equals(name) && "urn:xmpp:fallback:0".equals(ns))
                ) {
                    message.addPayload(el);
                } else if ("unstyled".equals(name) && Namespace.MESSAGE_STYLING.equals(ns)) {
                    message.setStylingDisabled(true);
                } else if ("markup".equals(name) && Namespace.MESSAGE_MARKUP.equals(ns)) {
                    message.setMessageMarkup(el);
                }
            }

            if (conversationMultiMode) {
                final var mucOptions = conversation.getMucOptions();
                if (occupant != null) {
                    message.setOccupantId(occupant.getId());
                }
                final Jid fallback = mucOptions.getTrueCounterpart(counterpart);
                Jid trueCounterpart;
                if (correctionReplay != null) {
                    message.setOccupantId(correctionReplay.occupantId());
                    trueCounterpart = correctionReplay.realSender();
                } else if (message.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                    trueCounterpart = message.getTrueCounterpart();
                } else if (query != null && query.muc() && isTypeGroupChat
                        && query.version == MessageArchiveService.Version.MAM_2) {
                    trueCounterpart = archivedMucAuthor(packet);
                } else if (query != null && query.safeToExtractTrueCounterpart()) {
                    trueCounterpart = getTrueCounterpart(mucUserElement, fallback);
                } else {
                    trueCounterpart = fallback;
                }
                if (trueCounterpart != null && isTypeGroupChat) {
                    if (trueCounterpart.asBareJid().equals(account.getJid().asBareJid())) {
                        status =
                                isTypeGroupChat
                                        ? Message.STATUS_SEND_RECEIVED
                                        : Message.STATUS_SEND;
                    } else {
                        status = Message.STATUS_RECEIVED;
                        message.setCarbon(false);
                    }
                }
                message.setStatus(status);
                message.setTrueCounterpart(trueCounterpart);
                message.setMucUser(mucOptions.resolveUser(message));
                if (!isTypeGroupChat) {
                    message.setType(Message.TYPE_PRIVATE);
                }
            } else {
                updateLastseen(account, from);
            }

            if (archivedModerationTombstone != null) {
                // Archived tombstones must not retain reply, media or fallback payloads.
                message.markModerated(
                        message.getModeratedBy(),
                        message.getModerationReason(),
                        message.getModeratedAt());
            }

            boolean replacedMamEditTargetMissing = true;
            if (replacementId != null && mXmppConnectionService.allowMessageCorrection()) {
                final boolean verifyArchiveCorrection = conversationMultiMode && isTypeGroupChat
                        && replace != null && replace.getId() != null && query != null && query.muc()
                        && query.version == MessageArchiveService.Version.MAM_2
                        && query.getConversation() == conversation;
                if (verifyArchiveCorrection && correctionReplay == null) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_ARCHIVE_TIME_MISSING);
                    return;
                }
                if (verifyArchiveCorrection && !correctionReplay.author().isVerified()) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_AUTHOR_UNVERIFIED);
                    return;
                }
                final List<Message> scopedTargets = verifyArchiveCorrection
                        ? mXmppConnectionService.databaseBackend.getMamCorrectionTargets(
                                conversation, replacementId, correctionReplay.author())
                        : conversationMultiMode && isTypeGroupChat
                        ? mXmppConnectionService.databaseBackend.getScopedMucClientIdCandidates(
                                conversation, replacementId, null, counterpart,
                                conversation.getMucOptions().acceptedOccupantId(message.getOccupantId()), null)
                        : List.of();
                if (scopedTargets.size() > 1) {
                    finishIncomingMucEdit(query, mamResult, IncomingMucEditResult.AMBIGUOUS_TARGET);
                    return;
                }
                Message replacedMessage =
                        verifyArchiveCorrection ? null : conversation.findMessageWithRemoteIdAndCounterpart(
                                replacementId,
                                counterpart,
                                message.getStatus() == Message.STATUS_RECEIVED,
                                message.isCarbon());
                if (verifyArchiveCorrection && scopedTargets.size() == 1) {
                    final Message durableTarget = scopedTargets.get(0);
                    final Message attached = conversation.findMessageWithUuid(durableTarget.getUuid());
                    replacedMessage = attached == null ? durableTarget : attached;
                }
                if (replacedMessage == null && !verifyArchiveCorrection) {
                    // Archive corrections must not depend on the current in-memory timeline page.
                    // This is an exact conversation-scoped identity lookup, never a body/time scan.
                    final Message archived =
                            mXmppConnectionService.databaseBackend.getMessageWithRemoteMsgId(
                                    conversation, replacementId);
                    final boolean receivedCorrection =
                            message.getStatus() == Message.STATUS_RECEIVED;
                    if (archived != null
                            && archived.getCounterpart() != null
                            && archived.getCounterpart().equals(counterpart)
                            && ((archived.getStatus() == Message.STATUS_RECEIVED)
                                    == receivedCorrection)
                            && (receivedCorrection
                                    || archived.isCarbon() == message.isCarbon())
                            && replacementId.equals(archived.getRemoteMsgId())
                            && !archived.isFileOrImage()
                            && !archived.treatAsDownloadable()) {
                        replacedMessage = archived;
                        mXmppConnectionService.databaseBackend.loadSecureMessagePayloadModes(
                                account.getUuid(), List.of(replacedMessage));
                    }
                }
                if (verifyArchiveCorrection && replacedMessage == null && correctionReplay != null
                        && !replacementId.isBlank()) {
                    final var staged = query.awaitCorrectionDependency(serverMsgId, correctionReplay, message,
                            null, null, () -> ownsInboundStream.getAsBoolean() && query.ownsMucResult() && mamResult.isOpen());
                    if (finishCorrectionStaging(query, mamResult, staged)) {
                        return;
                    }
                }
                if (replacedMessage != null) {
                    replacedMamEditTargetMissing = false;
                    final boolean fingerprintsMatch =
                            replacedMessage.getFingerprint() == null
                                    || replacedMessage
                                            .getFingerprint()
                                            .equals(message.getFingerprint());
                    final boolean trueCountersMatch =
                            replacedMessage.getTrueCounterpart() != null
                                    && message.getTrueCounterpart() != null
                                    && replacedMessage
                                            .getTrueCounterpart()
                                            .asBareJid()
                                            .equals(message.getTrueCounterpart().asBareJid());
                    final boolean occupantIdMatch =
                            replacedMessage.getOccupantId() != null
                                    && replacedMessage
                                            .getOccupantId()
                                            .equals(message.getOccupantId());
                    final boolean authorMatches = verifyArchiveCorrection
                            ? correctionReplay.author().matches(MucCorrectionAuthor.of(
                                    conversation, scopedTargets.get(0)))
                            : trueCountersMatch || occupantIdMatch;
                    final boolean mucUserMatches =
                            query == null
                                    && replacedMessage.sameMucUser(
                                            message); // can not be checked when using mam
                    final String roomEditId = conversationMultiMode && isTypeGroupChat
                            ? MamArchiveIdentity.inspect(packet, conversation.getJid().asBareJid(),
                                    conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS)).id()
                            : null;
                    final String roomEditProof = roomEditId == null ? null : "room/" + roomEditId;
                    if (verifyArchiveCorrection) {
                        if (!query.acceptsCorrectionTarget(serverMsgId, message, replacedMessage)) {
                            finishIncomingMucEdit(query, mamResult, IncomingMucEditResult.EVIDENCE_CONFLICT);
                            return;
                        }
                        final String archiveRoomSid = historicalRoomId == null ? null : historicalRoomId.id();
                        if (archiveRoomSid != null && !archiveRoomSid.equals(message.getRoomStanzaId())) {
                            finishIncomingMucEdit(query, mamResult, IncomingMucEditResult.EVIDENCE_CONFLICT);
                            return;
                        }
                        final long editTime = archiveTimestamp == null ? 0 : archiveTimestamp;
                        final String editProof = archiveRoomSid == null ? null : "room/" + archiveRoomSid;
                        final java.util.function.BooleanSupplier admission = () ->
                                ownsInboundStream.getAsBoolean() && query.ownsMucResult() && mamResult.isOpen();
                        if (query.isCorrectionLookup()) {
                            final var confirmation = mXmppConnectionService.confirmArchivedMucEdit(
                                    conversation, replacedMessage, message, replacementId, editTime, serverMsgId,
                                    editProof, admission, query::observeCorrectionRevisionMismatch);
                            finishIncomingMucEdit(query, mamResult, confirmation == null
                                    ? IncomingMucEditResult.RETRYABLE_FAILURE : confirmation);
                            return;
                        }
                        final var outcome = mXmppConnectionService.replaceIncomingProtectedMucEdit(conversation,
                                replacedMessage, message, replacementId, editTime, serverMsgId, editProof, true,
                                admission, query::observeCorrectionRevisionMismatch);
                        if (outcome != null) {
                            if (outcome.isDurable()) {
                                if (!query.confirmCorrectionReplay(serverMsgId)) {
                                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_NOT_DURABLE);
                                    return;
                                }
                                if (!query.isDurableMucRecovery()) {
                                    mXmppConnectionService.retryStoredCorrectionsFor(conversation, replacedMessage);
                                }
                            } else if (outcome == IncomingMucEditResult.STORED_ORDER_UNKNOWN && correctionReplay != null) {
                                final String targetUuid = replacedMessage.getUuid();
                                final String storedSid = unconfirmedMucEditRoomId(conversation, targetUuid);
                                final var staged = query.awaitCorrectionDependency(serverMsgId, correctionReplay,
                                        message, targetUuid, storedSid, admission);
                                if (finishCorrectionStaging(query, mamResult, staged)) {
                                    return;
                                }
                            }
                            finishIncomingMucEdit(query, mamResult, outcome);
                            return;
                        }
                    }
                    if (query != null && query.muc() && isTypeGroupChat
                            && fingerprintsMatch && authorMatches) {
                        final var rows = mXmppConnectionService.databaseBackend.getMessagesByLocalUuids(
                                conversation, List.of(replacedMessage.getUuid()));
                        if (rows == null || rows.size() != 1) {
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_TARGET_UNKNOWN);
                            return;
                        }
                        final Message head = rows.get(0);
                        if (head.containsIncomingCorrection(message.getServerMsgId(), roomEditProof)
                                || head.isModerated() || head.isRetracted()) {
                            mamCorrectionOutcome(query, mamResult, serverMsgId,
                                    mXmppConnectionService.isMamMessagePersisted(head));
                            return;
                        }
                        if (head.edited() || replacedMessage.edited()) {
                            final long knownTime = head.latestCorrectionArchiveTime();
                            if (archiveTimestamp == null || knownTime == 0 || archiveTimestamp == knownTime
                                    || replacedMessage.latestCorrectionArchiveTime() != knownTime) {
                                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.EDIT_ORDER_UNKNOWN);
                                return;
                            }
                            if (archiveTimestamp < knownTime) {
                                mamCorrectionOutcome(query, mamResult, serverMsgId,
                                        mXmppConnectionService.isMamMessagePersisted(head));
                                return;
                            }
                        }
                    }
                    final boolean authorizedTarget = fingerprintsMatch
                            && (authorMatches || !conversationMultiMode || mucUserMatches);
                    if (authorizedTarget && conversationMultiMode && isTypeGroupChat && !verifyArchiveCorrection) {
                        final String smSlot = query == null && roomEditProof == null
                                ? account.getXmppConnection().inboundMucDeliveryUuid() : null;
                        final String proof = smSlot == null ? roomEditProof : "sm/" + smSlot;
                        final var outcome = mXmppConnectionService.replaceIncomingProtectedMucEdit(
                                conversation, replacedMessage, message, replacementId, archiveTimestamp == null ? 0 : archiveTimestamp,
                                query == null ? null : message.getServerMsgId(), proof, false, ownsInboundStream, () -> {});
                        if (outcome != null) {
                            finishIncomingMucEdit(query, mamResult, outcome);
                            return;
                        }
                    }
                    final boolean duplicate = conversation.hasDuplicateMessage(message);
                    if (authorizedTarget && !duplicate) {
                        // MAM corrections may target a message whose resident object predates
                        // background SCS promotion. Serialize every MAM mode refresh with publication.
                        final var repository = mamResult != null
                                || replacedMessage.hasProtectedTextPayload()
                                || XmppConnectionService.isProtectedTextCandidate(replacedMessage)
                                ? mXmppConnectionService.getSecureMessageTextRepository() : null;
                        try (var publication = repository == null ? null
                                : repository.lockPublication(account.getUuid(), replacedMessage.getUuid())) {
                            if (mamResult != null) {
                                // Load the durable mode only after owning the publication lock.
                                mXmppConnectionService.databaseBackend.loadSecureMessagePayloadModes(
                                        account.getUuid(), List.of(replacedMessage));
                            }
                            synchronized (replacedMessage) {
                                final var monitorHold = ContentPersistenceDiagnostics.begin(
                                        ContentPersistenceDiagnostics.Stage.MESSAGE_MONITOR_HOLD, replacedMessage);
                                final long correctionHold = UiPerformanceDiagnostics.begin(
                                        UiPerformanceDiagnostics.MESSAGE_CORRECTION_HOLD);
                                try {
                                    final String uuid = replacedMessage.getUuid();
                                    final boolean protectedReplacement =
                                            replacedMessage.hasProtectedTextPayload();
                                    if (protectedReplacement && conversationMultiMode && isTypeGroupChat) {
                                        finishIncomingMucEdit(query, mamResult, IncomingMucEditResult.RETRYABLE_FAILURE);
                                        return;
                                    }
                                    if (!protectedReplacement && !conversation.tracksMucUnread()) {
                                        replacedMessage.setUuid(UUID.randomUUID().toString());
                                    }
                                    replacedMessage.setBody(message.getBody());
                                    replacedMessage.setStylingDisabled(message.isStylingDisabled());
                                    replacedMessage.setMessageMarkup(message.getMessageMarkup());
                                    // we store the IDs of the replacing message. This is essentially unused
                                    // today (only the fact that there are _some_ edits causes the edit icon
                                    // to appear)
                                    replacedMessage.putEdited(message.getRemoteMsgId(), message.getServerMsgId(),
                                            query != null && query.muc() && archiveTimestamp != null
                                                    ? archiveTimestamp : 0);

                                    // we used to call
                                    // `replacedMessage.setServerMsgId(message.getServerMsgId());` so during
                                    // catchup we could start from the edit; not the original message
                                    // however this caused problems for things like reactions that refer to
                                    // the serverMsgId

                                    replacedMessage.setEncryption(message.getEncryption());
                                    if (replacedMessage.getStatus() == Message.STATUS_RECEIVED
                                            && !conversation.tracksMucUnread()) {
                                        replacedMessage.markUnread();
                                    }
                                    extractChatState(mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart), isTypeGroupChat, packet);
                                    if (protectedReplacement) {
                                        final boolean saved = mXmppConnectionService.replaceIncomingProtectedMessage(
                                                replacedMessage, uuid);
                                        mamOutcome(query, mamResult, saved, MamDiagnostics.Reason.EDIT_NOT_DURABLE);
                                        if (!saved) {
                                            replacedMessage.clearVerifiedProtectedBody();
                                            if (query == null && !eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                                                throw new XmppConnection.InboundPersistenceException();
                                            }
                                            notify = false;
                                        }
                                    } else if (mamResult != null ||
                                            eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                                        final boolean saved = mXmppConnectionService.updateMamMessage(replacedMessage, uuid);
                                        if (!saved) replacedMessage.setUuid(uuid);
                                        mamCorrectionOutcome(query, mamResult, serverMsgId, saved);
                                    } else {
                                        mXmppConnectionService.updateMessage(replacedMessage, uuid);
                                    }
                                    if (mXmppConnectionService.confirmMessages()
                                            && replacedMessage.getStatus() == Message.STATUS_RECEIVED
                                            && (replacedMessage.trusted()
                                                    || replacedMessage
                                                            .isPrivateMessage()) // TODO do we really want
                                            // to send receipts for all
                                            // PMs?
                                            && remoteMsgId != null
                                            && !selfAddressed
                                            && !isTypeGroupChat) {
                                        processMessageReceipts(account, packet, remoteMsgId, query);
                                    }
                                } finally {
                                    UiPerformanceDiagnostics.end(correctionHold);
                                    ContentPersistenceDiagnostics.end(monitorHold);
                                }
                            }
                        }
                        mXmppConnectionService.getNotificationService().updateNotification();
                        return;
                    } else {
                        if (mamResult != null ||
                                eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                            final boolean rejectedByIdentity = !fingerprintsMatch
                                    || !(authorMatches || !conversationMultiMode || mucUserMatches);
                            mamOutcome(query, mamResult, rejectedByIdentity
                                    || (duplicate && mXmppConnectionService.isMamMessagePersisted(
                                            conversation.findDuplicateMessage(message))),
                                    MamDiagnostics.Reason.EDIT_NOT_DURABLE);
                        }
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": received message correction but verification didn't"
                                        + " check out");
                    }
                }
            }

            if (hasMessageCorrection) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring unresolved or invalid message correction");
                // A proven identity rejection was acknowledged above. An unresolved edit or
                // an unverified duplicate remains unknown and must not confirm recovery.
                // Existing parser policy deliberately discards this edit; this does NOT advance MAM.
                // A preceding checked storage failure remains sticky for this stanza only.
                if (query != null && replacedMamEditTargetMissing) {
                    query.noteRecoveryFailure(MamDiagnostics.Reason.EDIT_TARGET_UNKNOWN);
                }
                eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.noteOutcome(true);
                return;
            }

            final long deletionDate = query != null && query.muc() ? query.getMucRetentionFloor()
                    : rootMuc ? 0 : mXmppConnectionService.getAutomaticMessageDeletionDate();
            if (deletionDate != 0 && message.getTimeSent() < deletionDate) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": skipping message from "
                                + message.getCounterpart().toString()
                                + " because it was sent prior to our deletion date");
                if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.POLICY);
                mamOutcome(mamResult, true); // Retention policy deliberately excludes this result.
                return;
            }

            MamArchiveIdentity.Selection distinctHistoricalSelection = null;
            boolean checkForDuplicates =
                    (conversationMultiMode && isTypeGroupChat) || query != null
                            || message.getRemoteMsgId() != null
                            || account.getXmppConnection().isWaitingForSmCatchup()
                            || (isTypeGroupChat
                                    && (packet.hasChild("delay", "urn:xmpp:delay")
                                            || message.getRemoteMsgId() != null
                                            || message.getServerMsgId() != null))
                            || message.isPrivateMessage()
                            || message.getServerMsgId() != null
                            || (query == null
                                    && mXmppConnectionService
                                            .getMessageArchiveService()
                                            .isCatchupInProgress(conversation));
            if (message.getRoomStanzaId() != null) {
                final var moderation = mXmppConnectionService.databaseBackend.getMessageModeration(
                        conversation, message.getRoomStanzaId());
                if (moderation != null) {
                    message.markModerated(moderation.by, moderation.reason, moderation.stamp);
                }
            }
            boolean archiveWeakMatch = false;
            if (checkForDuplicates) {
                final long mamDuplicateStarted = query == null ? 0 : query.diagnostics.begin();
                if (query != null) query.noteMamLocalWork(MamDiagnostics.LocalWork.DUPLICATE_LOOKUP);
                try {
                Message duplicate = conversation.findDuplicateMessage(message);
                // A resident miss is insufficient during SM replay or live/MAM overlap. Check
                // durable, conversation-owned identifiers before assigning a new local UUID.
                final boolean needsDurableIdentityCheck =
                        query != null || message.getServerMsgId() != null
                                || message.getRemoteMsgId() != null
                                || account.getXmppConnection().isWaitingForSmCatchup();
                final boolean recoverMucIdentity = query != null && (query.isDurableMucRecovery() || historicalRoomId != null)
                        && isTypeGroupChat && message.getServerMsgId() != null;
                final boolean historicalIdentity = recoverMucIdentity && historicalRoomId != null;
                MamArchiveIdentity.Selection historicalSelection = null;
                final boolean liveOriginal = query == null && isTypeGroupChat && conversationMultiMode
                        && !message.isPrivateMessage();
                String provenSmSlot = null;
                final Message residentCandidate = duplicate; // diagnostic only (MucJoinDiagnostics)
                if (liveOriginal) {
                    final var db = mXmppConnectionService.databaseBackend;
                    final var wire = MamArchiveIdentity.inspect(packet, conversation.getJid().asBareJid(),
                            conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS));
                    final String slot = account.getXmppConnection().inboundMucDeliveryUuid();
                    if (slot != null) message.setUuid(slot);
                    final var bySlot = slot == null ? List.<Message>of() : db.getMessagesByLocalUuids(conversation, List.of(slot));
                    duplicate = bySlot.size() == 1 ? bySlot.get(0) : null;
                    MucJoinDiagnostics.liveStanza(conversation, message, packet, residentCandidate, duplicate,
                            slot != null, bySlot.size(), wire, account.getXmppConnection().isWaitingForSmCatchup());
                    if (duplicate != null) {
                        provenSmSlot = slot;
                    } else if (slot != null) {
                        final Message ownReflection = db.getOwnMucReflectionBySmSlot(conversation, slot);
                        if (ownReflection != null) {
                            if (!ownsInboundStream.getAsBoolean()
                                    || !mXmppConnectionService.isMamMessagePersisted(ownReflection)) {
                                throw new XmppConnection.InboundPersistenceException();
                            }
                            // The reflected body cannot recover or replace the local outgoing original.
                            mamOutcome(mamResult, true);
                            return;
                        }
                    }
                    message.setRoomStanzaId(wire.id());
                    message.setServerMsgId(wire.id());
                    if (wire.id() != null && conversation.getMucOptions()
                            .hasFeature(MessageArchiveService.Version.MAM_2.namespace)) {
                        message.setMamCursorNamespace(MessageArchiveService.Version.MAM_2.namespace);
                    }
                    if (duplicate == null) duplicate = db.findVerifiedLiveMucOwner(conversation, message);
                    // Only a delayed XEP-0045 JOIN replay may use the bounded legacy fallback.
                    // Strong SM/SID owners above retain precedence; ordinary live traffic is unchanged.
                    if (duplicate == null && bySlot.isEmpty()
                            && wire.status() == MamArchiveIdentity.RoomIdStatus.ABSENT
                            && !account.getXmppConnection().isWaitingForSmCatchup()
                            && ownsInboundStream.getAsBoolean()
                            && conversation.getMucOptions().getJoinAttempt()
                                    .currentLegacyReplayWindow() != null
                            && suppressLegacyJoinReplay(conversation, message, packet,
                                    replacementId, hasMessageCorrection, isForwarded)) {
                        // liveOriginal has no MAM result; retain per-stanza outcome settlement.
                        mamOutcome(mamResult, true);
                        return;
                    }
                    // Weak archive candidates cannot absorb a live delivery or reuse its unread state.
                    if (duplicate == null) message.setHistoricalDistinctInsert(new MamArchiveIdentity.DistinctInsert(
                            packet.getId(), conversation.getMucOptions().acceptedOccupantId(message.getOccupantId()),
                            true, ownsInboundStream));
                } else if (recoverMucIdentity) {
                    final var database = mXmppConnectionService.databaseBackend;
                    final String wireRoomId = historicalIdentity ? historicalRoomId.id()
                            : conversation.getMucOptions().hasFeature(Namespace.STANZA_IDS)
                                ? MucModerationProtocol.roomStanzaId(packet, conversation.getJid()) : null;
                    final String archiveId = message.getServerMsgId();
                    final boolean archiveUidLookup = canLookupRoomArchiveUid(query, historicalRoomId);
                    final boolean deferredSupported = historicalIdentity
                            && query.version == MessageArchiveService.Version.MAM_2
                            && deferredArchiveText(message, replacementId, hasMessageCorrection);
                    if (deferredArchive != null) {
                        if (deferredSupported && acceptsArchiveRoomId(historicalRoomId)) {
                            String provenRoomId = wireRoomId;
                            if (deferredArchive.unresolved() && archiveUidLookup) {
                                final var owners = database.getHistoricalMamIdentityCandidates(conversation, archiveId, archiveId);
                                if (owners.size() == 1 && owners.get(0).getUuid().equals(deferredArchive.peerUuid())
                                        && archiveId.equals(owners.get(0).getRoomStanzaId())
                                        && !owners.get(0).isModerated()) provenRoomId = archiveId;
                            }
                            query.noteMamLocalWork(MamDiagnostics.LocalWork.CONTENT_PERSISTENCE);
                            processDeferredMamReplay(query, mamResult, conversation, message,
                                    deferredArchive, provenRoomId, packet.getId());
                        } else {
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                        }
                        return;
                    }
                    final Message exact;
                    final String roomId;
                    if (historicalIdentity) {
                        final String lookupRoomId = archiveUidLookup ? archiveId : wireRoomId;
                        final var candidates = database.getHistoricalMamIdentityCandidates(conversation, archiveId, lookupRoomId);
                        historicalSelection = MamArchiveIdentity.select(candidates, archiveId, lookupRoomId, wireRoomId != null);
                        exact = historicalSelection.row();
                        if (exact == null && historicalSelection.collision() != MamArchiveIdentity.Collision.NONE) {
                            query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                    MamDiagnostics.ArchiveIdentityOutcome.COLLISION_BLOCKED);
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                            return;
                        }
                        // XEP-0313 §3.5 relates an archive UID to a room-issued stanza ID.
                        // Do not invent a room ID for a new row or an untyped legacy row.
                        roomId = archiveUidLookup && exact != null && archiveId.equals(exact.getRoomStanzaId())
                                ? archiveId : wireRoomId;
                    } else {
                        final var candidates = database.getMamMucIdentityCandidates(conversation, archiveId, wireRoomId);
                        if (candidates.size() > 1) {
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                            return;
                        }
                        exact = candidates.isEmpty() ? null : candidates.get(0);
                        roomId = wireRoomId;
                    }

                    final boolean provenRoomOwner = exact != null && roomId != null
                            && roomId.equals(exact.getRoomStanzaId());
                    final String observedRoom = roomId != null ? roomId
                            : archiveUidLookup && (exact == null || Strings.isNullOrEmpty(exact.getRoomStanzaId()))
                                ? archiveId : null;
                    // An active dispute needs independent archive evidence in addition to the SID.
                    // A retired observation can never establish ownership of an otherwise unclaimed SID.
                    final boolean independentArchiveMatch = provenRoomOwner
                            && !archiveId.equals(observedRoom) && archiveId.equals(exact.getServerMsgId());
                    if (historicalIdentity && observedRoom != null
                            && database.hasConflictingMucRoomObservation(conversation, observedRoom, null)
                            && (!provenRoomOwner || (!independentArchiveMatch
                                && database.hasActiveMucRoomObservation(conversation, observedRoom)))) {
                        mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT);
                        return;
                    }
                    if (exact != null) {
                        final boolean provenArchiveOriginal = query.version == MessageArchiveService.Version.MAM_2
                                && archiveId.equals(exact.getMucMamArchiveUid());
                        if (!provenArchiveOriginal && historicalIdentity && !provenRoomOwner
                                && (exact.getMucMamArchiveUid() != null
                                    || roomId == null && archiveId.equals(exact.getRoomStanzaId())
                                        && archiveId.equals(exact.getServerMsgId()))) {
                            // Live rows may mirror the SID in serverMsgId. Without the scoped
                            // archive proof this second field cannot make the fingerprint independent.
                            query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                    MamDiagnostics.ArchiveIdentityOutcome.PROOF_REJECTED,
                                    MamDiagnostics.IdentityRejection.INSUFFICIENT_ARCHIVE_PROOF);
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_ARCHIVE_MAPPING_REQUIRED);
                            return;
                        }
                        if (!provenRoomOwner && !provenArchiveOriginal && database.hasUnresolvedMucPeer(conversation, exact, message.getRemoteMsgId(), packet.getId(),
                                conversation.getMucOptions().acceptedOccupantId(message.getOccupantId()))) {
                            // A weak identity whose sender, verified content and time match the
                            // existing original is a logical duplicate, not a rejection.
                            if (weakIdentityDuplicate(conversation, message, exact)) {
                                query.noteMucResult(mamResult, MamDiagnostics.Disposition.DUPLICATE);
                                mamOutcome(query, mamResult, true, null);
                                return;
                            }
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY);
                            return;
                        }
                        final var conflict = exactMucIdentityConflict(conversation, message, exact, roomId,
                                historicalIdentity ? packet.getId() : null, historicalIdentity);
                        if (conflict != null) {
                            if (historicalIdentity) query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                    MamDiagnostics.ArchiveIdentityOutcome.PROOF_REJECTED, conflict.detail());
                            mamOutcome(query, mamResult, false, conflict.reason());
                            return;
                        }
                        duplicate = exact;
                        message.setRoomStanzaId(roomId);
                        if (historicalIdentity) {
                            query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                    historicalSelection.collision() != MamArchiveIdentity.Collision.NONE
                                        ? MamDiagnostics.ArchiveIdentityOutcome.ROOM_ID_DISAMBIGUATED
                                        : wireRoomId == null && roomId != null
                                            ? MamDiagnostics.ArchiveIdentityOutcome.ARCHIVE_UID_MATCH
                                            : MamDiagnostics.ArchiveIdentityOutcome.EXACT_MATCH);
                        }
                    } else {
                        final var weak = historicalIdentity
                                ? historicalClientMatches(query, conversation, message, roomId, duplicate,
                                        originId == null ? null : originId.getAttribute("id"), packet.getId(), historicalRoomId)
                                : null;
                        final var conflict = weak == null ? unresolvedMucIdentity(conversation, message, roomId, duplicate)
                                : weak.failure();
                        final var restriction = independentArchiveRestriction(query, message, packet,
                                historicalRoomId, roomId, replacementId, hasMessageCorrection, conflict != null);
                        if (restriction == MamDiagnostics.ArchivePersistence.AUTHORITATIVE_CONFLICT) {
                            query.observeArchivePersistence(restriction);
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                            return;
                        }
                        if (conflict != null) {
                            if (restriction == MamDiagnostics.ArchivePersistence.PREVIEW) {
                                deferMamPreview(query, mamResult, archiveId);
                                return;
                            }
                            // A weak identity whose sender, verified content and time match an
                            // existing original is a logical duplicate, not a rejection: it must
                            // not block the page checkpoint.
                            if (weak != null && weak.peer() != null
                                    && weakIdentityDuplicate(conversation, message, weak.peer())) {
                                query.noteMucResult(mamResult, MamDiagnostics.Disposition.DUPLICATE);
                                mamOutcome(query, mamResult, true, null);
                                return;
                            }
                            if (restriction != null) {
                                query.observeArchivePersistence(restriction);
                                if (restriction != MamDiagnostics.ArchivePersistence.MESSAGE_TYPE
                                        || weak == null) {
                                    mamOutcome(query, mamResult, false, conflict);
                                    return;
                                }
                            }
                            if (weak != null && weak.peer() != null && roomId == null && deferredSupported
                                    && XmppConnectionService.isProtectedTextCandidate(message)) {
                                if (!weak.peer().isDeferredArchiveHidden()
                                        && database.canDeferMamArchiveForPeer(conversation, weak.peer())) {
                                    query.noteMamLocalWork(MamDiagnostics.LocalWork.CONTENT_PERSISTENCE);
                                    persistDeferredMamResult(query, mamResult, conversation, message, weak.peer(), packet.getId());
                                    return;
                                }
                                query.observeArchivePersistence(MamDiagnostics.ArchivePersistence.DEFERRED_PEER_INELIGIBLE);
                            }
                            archiveWeakMatch = true;
                        }
                        if (restriction == null) {
                            // A checked UID owns this insert only. Weak candidates authorize no mutation.
                            message.setMucMamArchiveUid(archiveId);
                            message.setHistoricalDistinctInsert(new MamArchiveIdentity.DistinctInsert(packet.getId(),
                                    conversation.getMucOptions().acceptedOccupantId(message.getOccupantId()),
                                    false, () -> ownsInboundStream.getAsBoolean()
                                            && query.ownsDeferredPublication(mamResult),
                                    null, null, true));
                        }
                        if (weak != null) distinctHistoricalSelection = weak.distinct();
                        duplicate = null;
                    }
                } else if (duplicate == null && needsDurableIdentityCheck) {
                    if (message.getServerMsgId() != null) {
                        duplicate = mXmppConnectionService.databaseBackend.getMessageWithServerMsgId(
                                conversation, message.getServerMsgId());
                    }
                    if (duplicate == null && message.getRemoteMsgId() != null) {
                        final Message archivedCandidate =
                                mXmppConnectionService.databaseBackend.getMessageWithRemoteMsgId(
                                        conversation, message.getRemoteMsgId());
                        if (archivedCandidate != null
                                && Objects.equals(archivedCandidate.getCounterpart(), message.getCounterpart())) {
                            duplicate = archivedCandidate;
                        }
                    }
                }
                if (duplicate != null) {
                    if (query != null) {
                        query.diagnostics.duplicate();
                        query.noteMucResult(mamResult, MamDiagnostics.Disposition.DUPLICATE);
                    }
                    if (message.isModerated() && !duplicate.isModerated()) {
                        mXmppConnectionService.applyArchivedMessageModeration(conversation,
                                duplicate, message.getRoomStanzaId(),
                                message.getModeratedBy(), message.getModerationReason(),
                                message.getModeratedAt());
                        if (mamResult != null) {
                            mamOutcome(query, mamResult, duplicate.isModerated()
                                    && mXmppConnectionService.updateMamMessage(duplicate, true),
                                    MamDiagnostics.Reason.MODERATION_NOT_DURABLE);
                        }
                    }
                    if (historicalIdentity) {
                        final boolean canLink = !historicalSelection.archiveClaimedElsewhere()
                                && !duplicate.hasDeferredMamArchiveUid() && duplicate.getMucMamArchiveUid() == null
                                && !duplicate.isDeleted() && !duplicate.isModerated() && !duplicate.isRetracted()
                                && message.getRoomStanzaId() != null
                                && (Strings.isNullOrEmpty(duplicate.getServerMsgId())
                                    || Strings.isNullOrEmpty(duplicate.getRoomStanzaId())
                                    || (message.getRoomStanzaId().equals(duplicate.getRoomStanzaId())
                                        && !mXmppConnectionService.databaseBackend.hasActiveMucRoomObservation(
                                            conversation, message.getRoomStanzaId())
                                        && mXmppConnectionService.databaseBackend.hasUnresolvedMucIdentity(
                                            conversation, duplicate.getUuid())));
                        if (canLink && !persistHistoricalIdentity(conversation, duplicate, message)) {
                            query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                    MamDiagnostics.ArchiveIdentityOutcome.LINK_REJECTED);
                            mamOutcome(query, mamResult, false, MamDiagnostics.Reason.SQL_DUPLICATE_UPDATE);
                            return;
                        }
                        if (canLink) query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                MamDiagnostics.ArchiveIdentityOutcome.LINKED);
                        final String verifiedRoomId = duplicate.getRoomStanzaId();
                        if (!Strings.isNullOrEmpty(verifiedRoomId) && !duplicate.isDeleted()
                                && !duplicate.isModerated() && !duplicate.isRetracted()) {
                            // Also finish a journal left after a crash between the SQL link and
                            // verification, even if this replay omitted its room stanza ID.
                            if (verifyWaitingMucRetractions(conversation, verifiedRoomId)) {
                                mamOutcome(mamResult, true);
                                return;
                            }
                        }
                    } else if (!liveOriginal && duplicate.getRoomStanzaId() == null
                            && message.getRoomStanzaId() != null) {
                        final boolean roomIdSaved;
                        if (recoverMucIdentity) {
                            roomIdSaved = mXmppConnectionService.databaseBackend.linkMamRoomStanzaId(
                                    conversation, duplicate, message.getRoomStanzaId());
                            if (roomIdSaved) {
                                duplicate.setRoomStanzaId(message.getRoomStanzaId());
                                verifyWaitingMucRetractions(conversation, duplicate.getRoomStanzaId());
                                if (mXmppConnectionService.databaseBackend.hasVerifiedMucRetractionForRoomStanzaId(
                                        conversation, duplicate.getRoomStanzaId())) {
                                    mamOutcome(mamResult, true);
                                    return;
                                }
                            }
                        } else {
                            duplicate.setRoomStanzaId(message.getRoomStanzaId());
                            roomIdSaved = mXmppConnectionService.databaseBackend.updateMessage(duplicate, false);
                        }
                        if (!roomIdSaved && (mamResult != null ||
                                eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation())) {
                            duplicate.setRoomStanzaId(null); // Retry must not trust an unsaved resident mutation.
                            if (query != null) query.noteRecoveryFailure(MamDiagnostics.Reason.SQL_DUPLICATE_UPDATE);
                            mamOutcome(mamResult, false);
                            return;
                        }
                    }
                    final boolean serverMsgIdUpdated;
                    if (!historicalIdentity && !liveOriginal && duplicate.getStatus() != Message.STATUS_RECEIVED
                            && duplicate.getUuid().equals(message.getRemoteMsgId())
                            && duplicate.getServerMsgId() == null
                            && message.getServerMsgId() != null) {
                        duplicate.setServerMsgId(message.getServerMsgId());
                        if (mXmppConnectionService.databaseBackend.updateMessage(
                                duplicate, false)) {
                            serverMsgIdUpdated = true;
                        } else {
                            serverMsgIdUpdated = false;
                            if (mamResult != null) duplicate.setServerMsgId(null);
                            if (query != null) query.noteRecoveryFailure(MamDiagnostics.Reason.SQL_DUPLICATE_UPDATE);
                            mamOutcome(mamResult, false);
                            Log.e(Config.LOGTAG, "failed to update message");
                        }
                    } else {
                        serverMsgIdUpdated = false;
                    }
                    Log.d(
                            Config.LOGTAG,
                            "skipping duplicate message with "
                                    + message.getCounterpart()
                                    + ". serverMsgIdUpdated="
                                    + serverMsgIdUpdated);
                    final boolean protectedLiveDuplicate = query == null && !liveOriginal
                            && XmppConnectionService.isProtectedTextCandidate(message)
                            && mXmppConnectionService.databaseBackend.getSecureMessagePayloadMode(
                                    account.getUuid(), duplicate.getUuid()) != null;
                    if (liveOriginal || mamResult != null || protectedLiveDuplicate
                            || eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                        boolean durable = mXmppConnectionService.isMamMessagePersisted(duplicate);
                        final boolean alreadyDurable = durable;
                        if (!durable && protectedLiveDuplicate
                                && !eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                            throw new XmppConnection.InboundPersistenceException();
                        }
                        if (!durable && liveOriginal) {
                            if ((provenSmSlot == null && message.getRoomStanzaId() == null)
                                    || mXmppConnectionService.retryProtectedMucOriginal(
                                            message, duplicate, provenSmSlot, ownsInboundStream) != null)
                                throw new XmppConnection.InboundPersistenceException();
                            durable = true;
                        }
                        if (!durable && query != null && (query.isDurableMucRecovery() || query.isDeferredHistoryPage())) {
                            query.noteMamLocalWork(MamDiagnostics.LocalWork.CONTENT_PERSISTENCE);
                            final MamDiagnostics.Reason failure;
                            if (query.isRecoveryPreview()) {
                                failure = MamDiagnostics.Reason.DUPLICATE_NOT_DURABLE;
                            } else if (historicalIdentity && historicalSelection.archiveClaimedElsewhere()) {
                                failure = MamDiagnostics.Reason.SCS_ROW_ID_COLLISION;
                            } else if (duplicate.getMucMamArchiveUid() != null) {
                                failure = mXmppConnectionService.retryProtectedMucOriginal(message, duplicate, null,
                                        () -> ownsInboundStream.getAsBoolean() && query.ownsDeferredPublication(mamResult));
                            } else {
                                failure = mXmppConnectionService.retryMamProtectedOriginal(message, duplicate);
                            }
                            durable = failure == null;
                            if (!durable) query.noteRecoveryFailure(failure);
                        }
                        if (historicalIdentity) query.observeArchiveIdentity(historicalRoomId, historicalSelection,
                                !durable ? MamDiagnostics.ArchiveIdentityOutcome.NOT_DURABLE
                                    : alreadyDurable ? MamDiagnostics.ArchiveIdentityOutcome.PERSISTED
                                        : MamDiagnostics.ArchiveIdentityOutcome.SCS_RECOVERED);
                        mamOutcome(mamResult, durable);
                    }
                    return;
                }
                } finally {
                    if (query != null) {
                        query.noteMamLocalWork(MamDiagnostics.LocalWork.RESULT);
                        query.diagnostics.duplicateLookup(mamDuplicateStarted);
                    }
                }
            }

            final boolean rootMucDelivery = isTypeGroupChat && conversation.tracksMucUnread();
            final boolean newMucUnread = !archiveWeakMatch && rootMucDelivery && message.getStatus() == Message.STATUS_RECEIVED
                    && !message.isModerated() && !message.isRetracted()
                    && (query == null || query.countsAsNewMucMessage(archiveTimestamp, message.getServerMsgId()));
            if (archiveWeakMatch) message.markRead();
            else if (newMucUnread) message.markUnread(); // READ belongs to the original checked SQL insert.

            if (distinctHistoricalSelection != null) {
                query.observeArchiveIdentity(historicalRoomId, distinctHistoricalSelection,
                        MamDiagnostics.ArchiveIdentityOutcome.DISTINCT_ROOM_IDS);
                if (!ownsInboundStream.getAsBoolean()) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.OWNER_CHANGED);
                    return;
                }
            }
            if (historicalRoomId != null && message.getHistoricalDistinctInsert() == null) {
                message.setHistoricalDistinctInsert(new MamArchiveIdentity.DistinctInsert(packet.getId(),
                        conversation.getMucOptions().acceptedOccupantId(message.getOccupantId()), false, ownsInboundStream));
            }
            // Persist protected incoming text before it becomes resident or visible.
            // publishInitial() switches the Message into protected mode before terminal
            // verification hydrates verifiedProtectedBody. Publishing the row to the live
            // conversation first creates a race where the UI can bind an empty protected body
            // and only show the text on a later refresh.
            final long mamPersistStarted = query == null ? 0 : query.diagnostics.begin();
            if (query != null) query.noteMamLocalWork(MamDiagnostics.LocalWork.CONTENT_PERSISTENCE);
            boolean mamPersisted = false;
            try {
                if (query != null && query.muc()
                        && (!ownsInboundStream.getAsBoolean() || !query.ownsMucResult())) {
                    mamOutcome(query, mamResult, false, MamDiagnostics.Reason.OWNER_CHANGED);
                    return;
                }
                if (query == null) {
                    if (!ownsInboundStream.getAsBoolean()) throw new XmppConnection.InboundPersistenceException();
                    mamPersisted = mXmppConnectionService.persistIncomingMessage(message);
                    if (!mamPersisted && message.getHistoricalDistinctInsert() != null) {
                        final Message winner = mXmppConnectionService.databaseBackend
                                .findVerifiedLiveMucOwner(conversation, message);
                        if (winner != null && mXmppConnectionService.isMamMessagePersisted(winner)) {
                            mamOutcome(mamResult, true);
                            return;
                        }
                        throw new XmppConnection.InboundPersistenceException();
                    }
                } else if (query.isDurableMucRecovery() || query.isDeferredHistoryPage()) {
                    mamPersisted = mXmppConnectionService.persistIncomingMamMessage(message, query::noteRecoveryFailure);
                } else {
                    mamPersisted = mXmppConnectionService.persistIncomingMamMessage(message);
                }
            } finally {
                if (query != null) {
                    query.noteMamLocalWork(MamDiagnostics.LocalWork.RESULT);
                    query.diagnostics.persisted(mamPersistStarted, mamPersisted);
                    if (message.getMucMamArchiveUid() != null && !mamPersisted) {
                        query.observeArchivePersistence(MamDiagnostics.ArchivePersistence.INDEPENDENT_NOT_DURABLE);
                    }
                }
                message.setHistoricalDistinctInsert(null);
                if (distinctHistoricalSelection != null) {
                    query.observeArchiveIdentity(historicalRoomId, distinctHistoricalSelection,
                            mamPersisted ? MamDiagnostics.ArchiveIdentityOutcome.DISTINCT_PERSISTED
                                    : MamDiagnostics.ArchiveIdentityOutcome.DISTINCT_NOT_DURABLE);
                }
            }
            if (mamPersisted && (!ownsInboundStream.getAsBoolean()
                    || query != null && query.muc() && !query.ownsMucResult())) {
                message.clearVerifiedProtectedBody();
                mamOutcome(query, mamResult, false, MamDiagnostics.Reason.OWNER_CHANGED);
                return;
            }
            if (mamPersisted && query != null) query.noteStoredMessage();
            mamOutcome(mamResult, mamPersisted);
            if (!mamPersisted) {
                if (query == null && XmppConnectionService.isProtectedTextCandidate(message)
                        && !eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundMutation()) {
                    throw new XmppConnection.InboundPersistenceException();
                }
                return;
            }
            if (conversationMultiMode && isTypeGroupChat && (query == null || !query.isDurableMucRecovery())) {
                mXmppConnectionService.retryStoredCorrectionsFor(conversation, message);
            }

            // The original may arrive after its retraction (MAM/live).
            // Verify author identity before suppressing presentation.
            boolean verifiedMucRetraction = false;
            if (conversationMultiMode
                    && isTypeGroupChat
                    && !message.isModerated()
                    && message.getRoomStanzaId() != null) {
                for (final var pending :
                        mXmppConnectionService.databaseBackend
                                .getUnverifiedMucRetractions(
                                        conversation, message.getRoomStanzaId())) {
                    if (mXmppConnectionService.databaseBackend
                            .verifyUnverifiedMucRetraction(
                                    conversation, pending.requestId)) {
                        verifiedMucRetraction = true;
                        mXmppConnectionService.applyVerifiedMucRetraction(
                                conversation, pending.requestId);
                    }
                }
            }

            if (message.isModerated() || verifiedMucRetraction) {
                // Keep the scrubbed row/tombstone durable for deduplication and late MAM replay,
                // but never publish a residual moderation bubble into the visible timeline.
                if (query != null) {
                    query.noteMucResult(mamResult, MamDiagnostics.Disposition.RETRACTED_OR_MODERATED);
                    query.incrementActualMessageCount();
                }
                return;
            }

            mXmppConnectionService.restoreReplyForMessage(conversation, message);
            if (query != null && query.getPagingOrder() == MessageArchiveService.PagingOrder.REVERSE
                    && !query.isDurableMucRecovery()) {
                conversation.prepend(query.isBoundedMucPage()
                        ? query.getVisibleInThisQuery() : query.getActualInThisQuery(), message);
            } else if (query != null && (query.isCatchup() || query.isDeferredHistoryPage()) && isTypeGroupChat
                    && conversation.getMode() == Conversation.MODE_MULTI) {
                // Archived MUC rows can arrive after newer live rows during MAM catch-up.
                conversation.addMucCatchupMessage(message);
            } else {
                conversation.add(message);
            }
            if (query != null) {
                query.incrementActualMessageCount();
                query.noteVisibleMessage();
            }

            if (rootMucDelivery) {
                if (query == null && (status == Message.STATUS_SEND || status == Message.STATUS_SEND_RECEIVED)) {
                    mXmppConnectionService.markRead(conversation);
                    activateGracePeriod(account);
                }
                notify = query == null && newMucUnread;
            } else if (!archiveWeakMatch && (query == null || query.isCatchup())) { // either no mam or catchup
                if (status == Message.STATUS_SEND || status == Message.STATUS_SEND_RECEIVED) {
                    mXmppConnectionService.markRead(conversation);
                    if (query == null) {
                        activateGracePeriod(account);
                    }
                } else {
                    message.markUnread();
                    notify = true;
                }
            }
            if (message.isModerated()) {
                notify = false;
            }
            if (message.getEncryption() == Message.ENCRYPTION_AXOLOTL_NOT_FOR_THIS_DEVICE
                    || message.getEncryption() == Message.ENCRYPTION_AXOLOTL_FAILED) {
                notify = false;
            }

            if (query == null) {
                if (newMucUnread) mXmppConnectionService.updateUnreadCountBadge();
                extractChatState(mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart), isTypeGroupChat, packet);
                final long __uiTyping = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.TYPING);
                    try { mXmppConnectionService.updateConversationUi(); } finally { UiPerformanceDiagnostics.popSource(__uiTyping); }
            }

            if (mXmppConnectionService.confirmMessages()
                    && message.getStatus() == Message.STATUS_RECEIVED
                    && (message.trusted() || message.isPrivateMessage())
                    && remoteMsgId != null
                    && !selfAddressed
                    && !isTypeGroupChat) {
                processMessageReceipts(account, packet, remoteMsgId, query);
            }

            if (message.getStatus() == Message.STATUS_RECEIVED
                    && conversation.getOtrSession() != null
                    && !conversation.getOtrSession().getSessionID().getUserID()
                    .equals(message.getCounterpart().getResource())) {
                conversation.endOtrIfNeeded();
            }

            final HttpConnectionManager manager =
                    this.mXmppConnectionService.getHttpConnectionManager();
            final Message.FileParams remoteFileParams =
                    message.isOOb() ? message.getFileParams() : null;
            final boolean hasKnownRemoteAttachment =
                    remoteFileParams != null
                            && remoteFileParams.url != null
                            && remoteFileParams.size != null;
            // Explicit historical-delivery markers, never phone/server clock comparisons.
            // An archive query (including every MUC purpose) cannot establish novelty. Even an
            // unseen archive row may be years old after restart, deletion or partial recovery.
            final boolean delayedDelivery = packet.hasChild("delay", "urn:xmpp:delay")
                    || original.hasChild("delay", "urn:xmpp:delay")
                    || packet.hasChild("x", "jabber:x:delay")
                    || original.hasChild("x", "jabber:x:delay");
            final boolean freshLive = query == null && !isForwarded && !delayedDelivery
                    && (message.getServerMsgId() != null || message.getRemoteMsgId() != null);
            if (notify && query != null) {
                // The automatic account catch-up owner, not isCatchup() alone, decides whether
                // a first successful result belongs to a forward notification range.
                query.stageNotification(message);
            } else if (notify && !(isTypeGroupChat && delayedDelivery)) {
                mXmppConnectionService.getNotificationService().pushPersistedIncoming(
                        message, freshLive);
            }
            if (!message.isModerated()
                    && (message.trusted()
                            || (conversationMultiMode
                                    && isTypeGroupChat
                                    && conversation.getStatus() == Conversation.STATUS_AVAILABLE
                                    && !conversation.isMucExplicitlyLeft()))
                    && (message.treatAsDownloadable() || hasKnownRemoteAttachment)
                    && manager.getAutoAcceptFileSize() > 0) {
                // Classification is presentation-only. An eligible remote attachment enters the
                // same metadata/size policy even when an earlier pass already rewrote the body to
                // the canonical "url|size" form and treatAsDownloadable() no longer sees a bare URL.
                manager.createNewDownloadConnection(message);
            }
        } else if (!packet.hasChild("body")) { // no body
            // Pure receipt, chat-state, subject, key transport and roster stanzas do not own a
            // timeline payload. JMI writes below can still latch failure, including exceptions.
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.CONTROL);
            mamOutcome(mamResult, true);
            final Conversation conversation = mXmppConnectionService.find(account, from.asBareJid(), nextCounterpart);
            if (axolotlEncrypted != null) {
                Jid origin;
                if (conversation != null && conversation.getMode() == Conversation.MODE_MULTI) {
                    final Jid fallback =
                            conversation.getMucOptions().getTrueCounterpart(counterpart);
                    origin = getTrueCounterpart(query != null ? mucUserElement : null, fallback);
                    if (origin == null) {
                        Log.d(
                                Config.LOGTAG,
                                "omemo key transport message in anonymous conference received");
                        return;
                    }
                } else if (isTypeGroupChat) {
                    return;
                } else {
                    origin = from;
                }
                try {
                    final XmppAxolotlMessage xmppAxolotlMessage =
                            XmppAxolotlMessage.fromElement(axolotlEncrypted, origin.asBareJid());
                    account.getAxolotlService()
                            .processReceivingKeyTransportMessage(xmppAxolotlMessage, query != null);
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": omemo key transport message received from "
                                    + origin);
                } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
                    throw unavailable;
                } catch (Exception e) {
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": invalid omemo key transport message received "
                                    + e.getMessage());
                    return;
                }
            }

            if (query == null && extractChatState(mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart), isTypeGroupChat, packet)) {
                final long __uiTyping = UiPerformanceDiagnostics.pushSource(UiPerformanceDiagnostics.TYPING);
                    try { mXmppConnectionService.updateConversationUi(); } finally { UiPerformanceDiagnostics.popSource(__uiTyping); }
            }

            if (isTypeGroupChat) {
                if (packet.hasChild("subject")
                        && !packet.hasChild("thread")) { // We already know it has no body per above
                    // Backward pages contain old subject changes. The confirmation of the page
                    // owns the availability of more history, and live delivery owns the subject.
                    if (query != null && query.isBoundedMucPage()) return;
                    if (conversation != null && conversation.getMode() == Conversation.MODE_MULTI) {
                        conversation.setHasMessagesLeftOnServer(conversation.countMessages() > 0);
                        final LocalizedContent subject =
                                packet.findInternationalizedChildContentInDefaultNamespace(
                                        "subject");
                        if (subject != null
                                && conversation.getMucOptions().setSubject(subject.content)) {
                            mXmppConnectionService.updateConversation(conversation);
                        }
                        mXmppConnectionService.updateConversationUi();
                        return;
                    }
                }
            }
            if (conversation != null
                    && mucUserElement != null
                    && Jid.Invalid.hasValidFrom(packet)
                    && from.isBareJid()) {
                for (Element child : mucUserElement.getChildren()) {
                    if ("status".equals(child.getName())) {
                        try {
                            int code = Integer.parseInt(child.getAttribute("code"));
                            if ((code >= 170 && code <= 174) || (code >= 102 && code <= 104)) {
                                mXmppConnectionService.fetchConferenceConfiguration(conversation);
                                break;
                            }
                        } catch (Exception e) {
                            // ignored
                        }
                    } else if ("item".equals(child.getName())) {
                        final var user = AbstractParser.parseItem(conversation, child);
                        Log.d(
                                Config.LOGTAG,
                                account.getJid()
                                        + ": changing affiliation for "
                                        + user.getRealJid()
                                        + " to "
                                        + user.getAffiliation()
                                        + " in "
                                        + conversation.getJid().asBareJid());
                        if (!user.realJidMatchesAccount()) {
                            final var mucOptions = conversation.getMucOptions();
                            final boolean isNew = mucOptions.updateUser(user);
                            final var avatarService = mXmppConnectionService.getAvatarService();
                            if (Strings.isNullOrEmpty(mucOptions.getAvatar())) {
                                avatarService.clear(mucOptions);
                            }
                            avatarService.clear(user);
                            mXmppConnectionService.updateMucRosterUi();
                            mXmppConnectionService.updateConversationUi();
                            Contact contact = user.getContact();
                            if (!user.getAffiliation().ranks(MucOptions.Affiliation.MEMBER)) {
                                Jid jid = user.getRealJid();
                                List<Jid> cryptoTargets = conversation.getAcceptedCryptoTargets();
                                if (cryptoTargets.remove(user.getRealJid())) {
                                    Log.d(
                                            Config.LOGTAG,
                                            account.getJid().asBareJid()
                                                    + ": removed "
                                                    + jid
                                                    + " from crypto targets of "
                                                    + conversation.getName());
                                    conversation.setAcceptedCryptoTargets(cryptoTargets);
                                    mXmppConnectionService.updateConversation(conversation);
                                }
                            } else if (isNew
                                    && user.getRealJid() != null
                                    && conversation.getMucOptions().isPrivateAndNonAnonymous()
                                    && (contact == null || !contact.mutualPresenceSubscription())
                                    && account.getAxolotlService()
                                            .hasEmptyDeviceList(user.getRealJid())) {
                                account.getAxolotlService().fetchDeviceIds(user.getRealJid());
                            }
                        }
                    }
                }
            }
            if (!isTypeGroupChat) {
                for (Element child : packet.getChildren()) {
                    if (Namespace.JINGLE_MESSAGE.equals(child.getNamespace())
                            && JINGLE_MESSAGE_ELEMENT_NAMES.contains(child.getName())) {
                        final String action = child.getName();
                        final String sessionId = child.getAttribute("id");
                        if (sessionId == null) {
                            break;
                        }
                        if (query == null && offlineMessagesRetrieved) {
                            if (serverMsgId == null) {
                                serverMsgId = extractStanzaId(account, packet);
                            }
                            mXmppConnectionService
                                    .getJingleConnectionManager()
                                    .deliverMessage(
                                            account,
                                            packet.getTo(),
                                            packet.getFrom(),
                                            child,
                                            remoteMsgId,
                                            serverMsgId,
                                            timestamp);
                            final Contact contact = account.getRoster().getContact(from);
                            // this is the same condition that is found in JingleRtpConnection for
                            // the 'ringing' response. Responding with delivery receipts predates
                            // the 'ringing' spec'd
                            final boolean sendReceipts =
                                    contact.showInContactList()
                                            || Config.JINGLE_MESSAGE_INIT_STRICT_OFFLINE_CHECK;
                            if (remoteMsgId != null && !contact.isSelf() && sendReceipts) {
                                processMessageReceipts(account, packet, remoteMsgId, null);
                            }
                        } else if ((query != null && query.isCatchup())
                                || !offlineMessagesRetrieved) {
                            if ("propose".equals(action)) {
                                final Element description = child.findChild("description");
                                final String namespace =
                                        description == null ? null : description.getNamespace();
                                if (Namespace.JINGLE_APPS_RTP.equals(namespace)) {
                                    final Conversation c = mXmppConnectionService.findOrCreateConversation(account, counterpart.asBareJid(), null, false, false, false, nextCounterpart);
                                    final Message preExistingMessage = c.findRtpSession(sessionId, status);
                                    if (preExistingMessage != null) {
                                        preExistingMessage.setServerMsgId(serverMsgId);
                                        if (mamResult != null) {
                                            mamOutcome(query, mamResult, mXmppConnectionService.updateMamMessage(preExistingMessage, true),
                                                    MamDiagnostics.Reason.CALL_RECORD_NOT_DURABLE);
                                        } else {
                                            mXmppConnectionService.updateMessage(preExistingMessage);
                                        }
                                        break;
                                    }
                                    final Message message =
                                            new Message(
                                                    c, status, Message.TYPE_RTP_SESSION, sessionId);
                                    message.setServerMsgId(serverMsgId);
                                    message.setTime(timestamp);
                                    message.setBody(new RtpSessionStatus(false, 0).toString());
                                    mXmppConnectionService.restoreReplyForMessage(conversation, message);
                                    if (mamResult != null && !mXmppConnectionService.persistIncomingMamMessage(message)) {
                                        mamOutcome(query, mamResult, false, MamDiagnostics.Reason.CALL_RECORD_NOT_DURABLE);
                                        break;
                                    }
                                    c.add(message);
                                    if (mamResult == null) mXmppConnectionService.databaseBackend.createMessage(message);
                                }
                            } else if ("proceed".equals(action)) {
                                //status needs to be flipped to find the original propose
                                final Conversation c = mXmppConnectionService.findOrCreateConversation(account, counterpart.asBareJid(), null, false, false, false, nextCounterpart);
                                final int s = packet.fromAccount(account) ? Message.STATUS_RECEIVED : Message.STATUS_SEND;
                                final Message message = c.findRtpSession(sessionId, s);
                                if (message != null) {
                                    message.setBody(new RtpSessionStatus(true, 0).toString());
                                    if (serverMsgId != null) {
                                        message.setServerMsgId(serverMsgId);
                                    }
                                    message.setTime(timestamp);
                                    if (mamResult != null) {
                                        mamOutcome(query, mamResult, mXmppConnectionService.updateMamMessage(message, true),
                                                MamDiagnostics.Reason.CALL_RECORD_NOT_DURABLE);
                                    } else {
                                        mXmppConnectionService.updateMessage(message, true);
                                    }
                                } else {
                                    Log.d(
                                            Config.LOGTAG,
                                            "unable to find original rtp session message for"
                                                    + " received propose");
                                }

                            } else if ("finish".equals(action)) {
                                Log.d(
                                        Config.LOGTAG,
                                        "received JMI 'finish' during MAM catch-up. Can be used to"
                                                + " update success/failure and duration");
                            }
                        } else {
                            // MAM reloads (non catchups
                            if ("propose".equals(action)) {
                                final Element description = child.findChild("description");
                                final String namespace =
                                        description == null ? null : description.getNamespace();
                                if (Namespace.JINGLE_APPS_RTP.equals(namespace)) {
                                    final Conversation c = mXmppConnectionService.findOrCreateConversation(account, counterpart.asBareJid(), null, false, false, false, nextCounterpart);
                                    final Message preExistingMessage = c.findRtpSession(sessionId, status);
                                    if (preExistingMessage != null) {
                                        preExistingMessage.setServerMsgId(serverMsgId);
                                        if (mamResult != null) {
                                            mamOutcome(query, mamResult, mXmppConnectionService.updateMamMessage(preExistingMessage, true),
                                                    MamDiagnostics.Reason.CALL_RECORD_NOT_DURABLE);
                                        } else {
                                            mXmppConnectionService.updateMessage(preExistingMessage);
                                        }
                                        break;
                                    }
                                    final Message message =
                                            new Message(
                                                    c, status, Message.TYPE_RTP_SESSION, sessionId);
                                    message.setServerMsgId(serverMsgId);
                                    message.setTime(timestamp);
                                    message.setBody(new RtpSessionStatus(true, 0).toString());
                                    mXmppConnectionService.restoreReplyForMessage(conversation, message);
                                    if (mamResult != null && !mXmppConnectionService.persistIncomingMamMessage(message)) {
                                        mamOutcome(query, mamResult, false, MamDiagnostics.Reason.CALL_RECORD_NOT_DURABLE);
                                        break;
                                    }
                                    if (query.getPagingOrder() == MessageArchiveService.PagingOrder.REVERSE) {
                                        c.prepend(query.getActualInThisQuery(), message);
                                    } else {
                                        c.add(message);
                                    }
                                    query.incrementActualMessageCount();
                                    if (mamResult == null) mXmppConnectionService.databaseBackend.createMessage(message);
                                }
                            }
                        }
                        break;
                    }
                }
            }

            final var received =
                    packet.getExtension(
                            im.conversations.android.xmpp.model.receipts.Received.class);
            if (received != null) {
                processReceived(received, packet, query, from);
            }
            final var displayed = packet.getExtension(Displayed.class);
            if (displayed != null) {
                processDisplayed(
                        displayed,
                        packet,
                        selfAddressed,
                        counterpart,
                        query,
                        isTypeGroupChat,
                        conversation,
                        mucUserElement,
                        occupant,
                        from);
            }
            final Reactions reactionsNew = packet.getExtension(Reactions.class);
            if (reactionsNew != null) {
                processReactions(
                        reactionsNew,
                        conversation,
                        isTypeGroupChat,
                        occupant,
                        counterpart,
                        mucTrueCounterPart,
                        packet);
            }

            // end no body
        }

        if (isMucStatusMessage) {
            if (query != null) query.noteMucResult(mamResult, MamDiagnostics.Disposition.CONTROL);
            mamOutcome(mamResult, true); // Explicit non-timeline MUC status.
        }
        final Element event =
                original.findChild("event", "http://jabber.org/protocol/pubsub#event");
        if (event != null && Jid.Invalid.hasValidFrom(original) && original.getFrom().isBareJid()) {
            if (event.hasChild("items")) {
                parseEvent(event, original.getFrom(), account);
            } else if (event.hasChild("delete")) {
                parseDeleteEvent(event, original.getFrom(), account);
            } else if (event.hasChild("purge")) {
                parsePurgeEvent(event, original.getFrom(), account);
            }
        }

        final String nick = packet.findChildContent("nick", Namespace.NICK);
        if (nick != null && Jid.Invalid.hasValidFrom(original)) {
            if (mXmppConnectionService.isMuc(account, from)) {
                return;
            }
            final Contact contact = account.getRoster().getContact(from);
            if (contact.setPresenceName(nick)) {
                mXmppConnectionService.syncRoster(account);
                mXmppConnectionService.getAvatarService().clear(contact);
            }
        }
        } catch (RuntimeException | Error failure) {
            if (query != null) {
                query.noteRecoveryFailure(failure instanceof eu.siacs.conversations.storage.secure.OmemoSessionVaultException
                        ? MamDiagnostics.Reason.OMEMO_VAULT : MamDiagnostics.Reason.PARSER_FAILURE);
            }
            mamOutcome(mamResult, false); // Latch before transport can process a subsequent fin.
            throw failure;
        } finally {
            try {
                // Accounting precedes closing the persistence diagnostic.
                if (mamResult != null) {
                    if (eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.hasInboundFailure()) {
                        query.noteRecoveryFailure(MamDiagnostics.Reason.OMEMO_PERSISTENCE);
                        mamResult.complete(false);
                    }
                    if (queued == null) mamResult.close();
                }
                if (query != null) {
                    if (queued == null) query.recoveryResultFinished();
                    query.diagnostics.parsed(mamParseStarted);
                }
            } finally {
                ContentPersistenceDiagnostics.end(persistenceTrace);
            }
        }

        } finally { UiPerformanceDiagnostics.popSource(__uiSource); }
    }

    private static boolean hasUniqueArchiveDelay(Element result) {
        final var forwards = result.getChildren().stream()
                .filter(child -> "forwarded".equals(child.getName()) && Namespace.FORWARD.equals(child.getNamespace()))
                .limit(2).collect(java.util.stream.Collectors.toList());
        return forwards.size() == 1 && forwards.get(0).getChildren().stream()
                .filter(child -> "delay".equals(child.getName()) && "urn:xmpp:delay".equals(child.getNamespace()))
                .limit(2).count() == 1;
    }

    private static Long archiveDelayTime(Element result) {
        return delayTime(result.findChild("forwarded", Namespace.FORWARD));
    }

    private static Long delayTime(Element parent) {
        final Element delay = parent == null ? null : parent.findChild("delay", "urn:xmpp:delay");
        final String stamp = delay == null ? null : delay.getAttribute("stamp");
        if (stamp == null) return null;
        try {
            return AbstractParser.getTimestamp(stamp);
        } catch (java.text.ParseException | RuntimeException invalid) {
            return null;
        }
    }

    private boolean verifyWaitingMucRetractions(Conversation room, String roomId) {
        final var database = mXmppConnectionService.databaseBackend;
        boolean verified = false;
        for (final var pending : database.getUnverifiedMucRetractions(room, roomId)) {
            if (database.verifyUnverifiedMucRetraction(room, pending.requestId)) {
                verified = true;
                mXmppConnectionService.applyVerifiedMucRetraction(room, pending.requestId);
            }
        }
        return verified;
    }

    private record MucIdentityRejection(MamDiagnostics.Reason reason, MamDiagnostics.IdentityRejection detail) {}

    @Nullable
    private static MucIdentityRejection exactMucIdentityConflict(Conversation room, Message replay,
            Message stored, String roomId, String alternateId, boolean historical) {
        final boolean hasLocalRoom = historical ? !Strings.isNullOrEmpty(stored.getRoomStanzaId())
                : stored.getRoomStanzaId() != null;
        final boolean sameRoom = roomId != null && roomId.equals(stored.getRoomStanzaId());
        final String verifiedUid = stored.getMucMamArchiveUid();
        final boolean sameVerifiedArchive = replay.getServerMsgId().equals(verifiedUid);
        final boolean sameArchive = sameVerifiedArchive
                || verifiedUid == null && replay.getServerMsgId().equals(stored.getServerMsgId());
        final boolean legacyRoom = verifiedUid == null && roomId != null && !hasLocalRoom
                && roomId.equals(stored.getServerMsgId());
        final boolean sameClientId = !Strings.isNullOrEmpty(stored.getRemoteMsgId())
                && (stored.getRemoteMsgId().equals(replay.getRemoteMsgId())
                    || stored.getRemoteMsgId().equals(alternateId));
        if ((verifiedUid != null && !sameVerifiedArchive)
                || (roomId != null && hasLocalRoom && !sameRoom)) {
            return new MucIdentityRejection(MamDiagnostics.Reason.MUC_ID_ROOM_CONFLICT,
                    MamDiagnostics.IdentityRejection.SERVER_ID_CONFLICT);
        }

        final String localOccupant = historical ? room.getMucOptions().acceptedOccupantId(stored.getOccupantId()) : null;
        final String incomingOccupant = historical ? room.getMucOptions().acceptedOccupantId(replay.getOccupantId()) : null;
        final boolean sameOccupant = incomingOccupant != null && incomingOccupant.equals(localOccupant);
        if (localOccupant != null && incomingOccupant != null && !sameOccupant) {
            return new MucIdentityRejection(MamDiagnostics.Reason.SCS_ROW_SENDER,
                    MamDiagnostics.IdentityRejection.OCCUPANT_MISMATCH);
        }
        if ((!Objects.equals(stored.getCounterpart(), replay.getCounterpart())
                && !(sameOccupant && (sameRoom || sameArchive))) || (historical && stored.isPrivateMessage())) {
            return new MucIdentityRejection(MamDiagnostics.Reason.SCS_ROW_SENDER,
                    MamDiagnostics.IdentityRejection.SENDER_MISMATCH);
        }
        // The room-issued SID already identifies the stanza in this room. The scoped
        // client ID is corroboration only for a legacy serverMsgId used as a room alias.
        if (legacyRoom && !sameClientId) {
            return new MucIdentityRejection(MamDiagnostics.Reason.MUC_ID_LEGACY_PROOF_MISSING,
                    MamDiagnostics.IdentityRejection.LEGACY_SERVER_ID_WITHOUT_CLIENT_MATCH);
        }
        final boolean liveBridge = (sameRoom || legacyRoom)
                && (Strings.isNullOrEmpty(stored.getServerMsgId()) || roomId.equals(stored.getServerMsgId()));
        if (!sameArchive && !liveBridge && !(historical && sameRoom)) {
            return new MucIdentityRejection(MamDiagnostics.Reason.SCS_ROW_ARCHIVE_ID,
                    MamDiagnostics.IdentityRejection.INSUFFICIENT_ARCHIVE_PROOF);
        }
        if (!Strings.isNullOrEmpty(stored.getRemoteMsgId()) && !Strings.isNullOrEmpty(replay.getRemoteMsgId())
                && !sameClientId && !sameRoom && !legacyRoom && !sameVerifiedArchive) {
            return new MucIdentityRejection(MamDiagnostics.Reason.SCS_ROW_REMOTE_ID,
                    MamDiagnostics.IdentityRejection.CLIENT_ID_MISMATCH);
        }
        return null;
    }

    private boolean persistHistoricalIdentity(Conversation room, Message stored, Message replay) {
        final String roomId = replay.getRoomStanzaId();
        final boolean fillArchive = Strings.isNullOrEmpty(stored.getServerMsgId());
        final boolean fillRoom = Strings.isNullOrEmpty(stored.getRoomStanzaId());
        final boolean saved = mXmppConnectionService.databaseBackend.linkHistoricalMamIdentity(
                room, stored, replay.getServerMsgId(), roomId);
        if (!saved) return false;
        final Message resident = room.findMessageWithUuid(stored.getUuid());
        if (fillArchive) stored.setServerMsgId(replay.getServerMsgId());
        if (fillRoom) stored.setRoomStanzaId(roomId);
        if (resident != null && resident != stored) {
            synchronized (resident) {
                try (var hold = ContentPersistenceDiagnostics.begin(
                        ContentPersistenceDiagnostics.Stage.MESSAGE_MONITOR_HOLD, resident)) {
                    if (fillArchive && Strings.isNullOrEmpty(resident.getServerMsgId())) {
                        resident.setServerMsgId(replay.getServerMsgId());
                    }
                    if (fillRoom && Strings.isNullOrEmpty(resident.getRoomStanzaId())) resident.setRoomStanzaId(roomId);
                }
            }
        }
        return true;
    }

    private static boolean canLookupRoomArchiveUid(MessageArchiveService.Query query,
            @Nullable MamArchiveIdentity.RoomId wire) {
        return wire != null && wire.permitsArchiveUid()
                && query.version == MessageArchiveService.Version.MAM_2
                && query.getConversation().getMucOptions().hasFeature(query.version.namespace);
    }

    private boolean hasMucRoomTombstone(Conversation room, @Nullable String sid) {
        final var db = mXmppConnectionService.databaseBackend;
        return sid != null && (db.getMessageModeration(room, sid) != null
                || db.hasVerifiedMucRetractionForRoomStanzaId(room, sid));
    }

    @Nullable
    private String verifiedMucMamTombstoneRoomId(MessageArchiveService.Query query,
            @Nullable MamArchiveIdentity.RoomId wire, String uid, Jid sender, @Nullable String occupant,
            @Nullable DatabaseBackend.DeferredMamArchive deferred) {
        final var room = query.getConversation();
        if (deferred != null && !deferred.unresolved() && wire != null
                && sameArchivedMucSender(room, deferred.message(), sender, occupant)) {
            final String knownSid = deferred.message().getRoomStanzaId();
            if (knownSid != null && wire.permitsArchiveUid()) return knownSid;
        }
        if (!canLookupRoomArchiveUid(query, wire)) return null;
        final var db = mXmppConnectionService.databaseBackend;
        final var candidates = db.getHistoricalMamIdentityCandidates(room, uid, uid);
        if (candidates.size() != 1 || db.hasConflictingMucRoomObservation(room, uid, null)) return null;
        final Message row = candidates.get(0);
        // Legacy moderation could copy a matching serverMsgId into the SID of its target.
        final boolean possibleLegacyCopy = row.isModerated() && uid.equals(row.getServerMsgId());
        return uid.equals(row.getRoomStanzaId()) && !row.isPrivateMessage() && !possibleLegacyCopy
                && sameArchivedMucSender(room, row, sender, occupant) ? row.getRoomStanzaId() : null;
    }

    @Nullable
    private Message verifiedOmemoArchiveReplay(Conversation room, MamArchiveIdentity.RoomId wire,
            String uid, Jid sender, @Nullable String occupant) {
        if (!acceptsArchiveRoomId(wire)) return null;
        final String sid = wire.id();
        final var database = mXmppConnectionService.databaseBackend;
        final var candidates = database.getHistoricalMamIdentityCandidates(room, uid, sid);
        if (candidates.size() != 1 || database.hasConflictingMucRoomObservation(room, sid, uid)) return null;
        final Message stored = candidates.get(0);
        if (!uid.equals(stored.getMucMamArchiveUid()) || stored.isPrivateMessage()
                || stored.getEncryption() != Message.ENCRYPTION_AXOLOTL
                || (sid != null && !sid.equals(stored.getRoomStanzaId()))
                || !sameArchivedMucSender(room, stored, sender, room.getMucOptions().acceptedOccupantId(occupant))) {
            return null;
        }
        return stored;
    }

    private static boolean sameArchivedMucSender(Conversation room, Message stored, Jid sender,
            @Nullable String occupant) {
        final String localOccupant = room.getMucOptions().acceptedOccupantId(stored.getOccupantId());
        return localOccupant != null && occupant != null
                ? localOccupant.equals(occupant) : sender.equals(stored.getCounterpart());
    }

    private static boolean deferredArchiveText(Message message, String replacementId, boolean correction) {
        return replacementId == null && !correction && message.getStatus() == Message.STATUS_RECEIVED
                && message.getType() == Message.TYPE_TEXT && message.getEncryption() == Message.ENCRYPTION_NONE
                && message.getCounterpart() != null && !message.isCarbon() && !message.isOOb()
                && message.getPayloads().isEmpty() && !message.isRetracted() && !message.isModerated();
    }

    private void persistDeferredMamResult(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            Conversation room, Message message, Message peer, String stanzaId) {
        final var admission = mXmppConnectionService.deferredMamAdmission(message,
                () -> ownsInboundStream.getAsBoolean() && query.ownsDeferredPublication(result));
        if (!admission.getAsBoolean()) {
            query.observeArchivePersistence(MamDiagnostics.ArchivePersistence.DEFERRED_ADMISSION);
            mamOutcome(query, result, false, MamDiagnostics.Reason.OWNER_CHANGED);
            return;
        }
        message.markRead();
        message.setRoomStanzaId(null);
        message.setHistoricalDistinctInsert(new MamArchiveIdentity.DistinctInsert(stanzaId,
                room.getMucOptions().acceptedOccupantId(message.getOccupantId()), false,
                admission, message.getServerMsgId(), peer.getUuid()));
        try {
            final boolean durable = mXmppConnectionService.persistDeferredMamArchive(
                    message, admission, query::noteRecoveryFailure);
            // A failed SCS attempt may still have committed the withheld metadata.
            if (!mXmppConnectionService.refreshUnavailableDeferredMamArchive(room, admission)) {
                mamOutcome(query, result, false, MamDiagnostics.Reason.OWNER_CHANGED);
                return;
            }
            if (durable) {
                query.noteDeferredArchive(false, false);
                query.noteStoredMessage();
                query.incrementActualMessageCount();
            }
            if (!durable) query.observeArchivePersistence(MamDiagnostics.ArchivePersistence.DEFERRED_NOT_DURABLE);
            mamOutcome(query, result, durable, MamDiagnostics.Reason.DUPLICATE_NOT_DURABLE);
        } finally {
            message.setHistoricalDistinctInsert(null);
            message.clearVerifiedProtectedBody();
        }
    }

    private void repairDeferredMamIdentity(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            im.conversations.android.xmpp.model.stanza.Message packet, MamArchiveIdentity.RoomId wire,
            String uid, Long timestamp) {
        final Conversation room = query.getConversation();
        if (!query.ownsIdentityRepair() || timestamp == null || wire == null
                || !isDeferredArchiveStanza(room, packet)) {
            mamOutcome(result, true);
            return;
        }
        final var database = mXmppConnectionService.databaseBackend;
        final var deferred = database.findDeferredMamArchive(room, uid);
        if (deferred == null || !deferred.unresolved()) {
            mamOutcome(result, true);
            return;
        }
        final long floor = Math.max(room.getLastClearHistory().getTimestamp(),
                query.getMucRetentionFloor());
        if (deferred.message().getTimeSent() < floor || timestamp < floor
                || deferred.message().isDeleted() || deferred.message().isRetracted() || deferred.message().isModerated()) {
            mamOutcome(result, true);
            return;
        }
        String sid = wire.id();
        if (canLookupRoomArchiveUid(query, wire)) {
            final var owners = database.getHistoricalMamIdentityCandidates(room, uid, uid);
            if (owners.size() == 1 && owners.get(0).getUuid().equals(deferred.peerUuid())
                    && uid.equals(owners.get(0).getRoomStanzaId()) && !owners.get(0).isModerated()) sid = uid;
        }
        if (sid == null) {
            mamOutcome(result, true);
            return;
        }
        final var replay = new Message(room, packet.getBody().content, Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED);
        replay.setCounterpart(packet.getFrom());
        replay.setTrueCounterpart(getTrueCounterpart(packet.findChildEnsureSingle("x", Namespace.MUC_USER),
                room.getMucOptions().getTrueCounterpart(packet.getFrom())));
        replay.setRemoteMsgId(packet.getId());
        replay.setServerMsgId(uid);
        replay.setTime(timestamp);
        final var occupant = packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID);
        if (occupant != null) replay.setOccupantId(occupant.getAttribute("id"));
        replay.markRead();
        processDeferredMamReplay(query, result, room, replay, deferred, sid, packet.getId());
    }

    private void processDeferredMamReplay(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            Conversation room, Message replay, DatabaseBackend.DeferredMamArchive deferred,
            String wireRoomId, String stanzaId) {
        final Message saved = deferred.message();
        final var database = mXmppConnectionService.databaseBackend;
        final String uid = replay.getServerMsgId();
        final String localOccupant = room.getMucOptions().acceptedOccupantId(saved.getOccupantId());
        final String occupant = room.getMucOptions().acceptedOccupantId(replay.getOccupantId());
        if (!Objects.equals(saved.getCounterpart(), replay.getCounterpart())
                || localOccupant != null && occupant != null && !localOccupant.equals(occupant)
                || (saved.getRoomStanzaId() != null && wireRoomId != null && !wireRoomId.equals(saved.getRoomStanzaId()))) {
            mamOutcome(query, result, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
            return;
        }
        final String verifiedSid = wireRoomId != null ? wireRoomId : saved.getRoomStanzaId();
        final String dispositionCandidate = verifiedSid != null ? verifiedSid : uid;
        if (database.hasConflictingMucRoomObservation(room, dispositionCandidate, null)
                || hasMucRoomTombstone(room, dispositionCandidate)) {
            mamOutcome(query, result, false, MamDiagnostics.Reason.MUC_ID_ARCHIVE_MAPPING_REQUIRED);
            return;
        }
        final boolean matchedReceipt = !deferred.unresolved() && deferred.peerUuid() != null;
        final var peers = wireRoomId != null && deferred.peerUuid() != null
                ? database.getMessagesByLocalUuids(room, List.of(deferred.peerUuid())) : List.<Message>of();
        if (wireRoomId != null) {
            final var owners = database.getHistoricalMamIdentityCandidates(room, uid, wireRoomId);
            final String expectedOwner = deferred.peerUuid() == null ? saved.getUuid() : deferred.peerUuid();
            if (owners.size() > 1 || owners.stream().anyMatch(owner -> !expectedOwner.equals(owner.getUuid()))
                    || (matchedReceipt && (peers.size() != 1 || !wireRoomId.equals(peers.get(0).getRoomStanzaId())))) {
                mamOutcome(query, result, false, MamDiagnostics.Reason.SCS_ROW_ID_COLLISION);
                return;
            }
        }
        final var admission = mXmppConnectionService.deferredMamAdmission(replay,
                () -> ownsInboundStream.getAsBoolean() && query.ownsDeferredPublication(result));
        replay.setRoomStanzaId(null);
        replay.setDeferredArchiveReplayUid(uid);
        final boolean durable;
        try {
            durable = matchedReceipt
                    ? admission.getAsBoolean()
                    : mXmppConnectionService.verifyDeferredMamArchive(replay, saved, admission,
                            deferred.unresolved() && query.supportsDeferredIdentity());
        } finally {
            replay.clearVerifiedProtectedBody();
            replay.setDeferredArchiveReplayUid(null);
        }
        if (!admission.getAsBoolean()) {
            mamOutcome(query, result, false, MamDiagnostics.Reason.OWNER_CHANGED);
            return;
        }
        if (!durable) {
            mamOutcome(query, result, false, MamDiagnostics.Reason.DUPLICATE_NOT_DURABLE);
            return;
        }
        boolean resolved = false;
        boolean matched = matchedReceipt;
        if (deferred.unresolved() && !query.isRecoveryPreview() && peers.size() == 1) {
            final Message peer = peers.get(0);
            final boolean same = wireRoomId.equals(peer.getRoomStanzaId());
            if ((!same || exactMucIdentityConflict(room, replay, peer, wireRoomId, stanzaId, true) == null)
                    && mXmppConnectionService.isMamMessagePersisted(peer)) {
                resolved = database.resolveDeferredMamArchive(room, uid, deferred, peer, wireRoomId,
                        stanzaId, occupant, same, admission);
                if (resolved && !same) {
                    mXmppConnectionService.presentResolvedDeferredMamArchive(room, saved.getUuid(), admission);
                }
                matched = resolved && same;
            }
        }
        if (matched) {
            mXmppConnectionService.retireMatchedDeferredMamArchive(room, saved.getUuid(), admission);
        }
        if (!mXmppConnectionService.refreshUnavailableDeferredMamArchive(room, admission)) {
            mamOutcome(query, result, false, MamDiagnostics.Reason.OWNER_CHANGED);
            return;
        }
        query.noteDeferredArchive(true, resolved);
        query.incrementActualMessageCount();
        mamOutcome(result, true);
    }

    private record HistoricalClientMatch(MamDiagnostics.Reason failure, MamArchiveIdentity.Selection distinct, Message peer) {
        HistoricalClientMatch(MamDiagnostics.Reason failure, MamArchiveIdentity.Selection distinct) {
            this(failure, distinct, null);
        }
    }

    private HistoricalClientMatch historicalClientMatches(MessageArchiveService.Query query, Conversation room,
            Message replay, String roomId, Message resident, String originId, String stanzaId,
            MamArchiveIdentity.RoomId wire) {
        final String fromOccupant = room.getMucOptions().acceptedOccupantId(replay.getOccupantId());
        int distinct = 0;
        if ((!Strings.isNullOrEmpty(replay.getRemoteMsgId()) || !Strings.isNullOrEmpty(stanzaId))
                && replay.getCounterpart() != null) {
            final var candidates = mXmppConnectionService.databaseBackend.getScopedMucClientIdCandidates(
                    room, replay.getRemoteMsgId(), stanzaId, replay.getCounterpart(), fromOccupant, roomId);
            final var unresolved = candidates.stream()
                    .filter(candidate -> !MamArchiveIdentity.distinctRoomId(roomId, candidate)).collect(java.util.stream.Collectors.toList());
            if (!unresolved.isEmpty()) {
                query.observeArchiveIdentity(wire, MamArchiveIdentity.weakCandidates(unresolved.size(),
                        unresolved.size() > 1, unresolved.size() >= 3, MamArchiveIdentity.Match.CLIENT),
                        MamDiagnostics.ArchiveIdentityOutcome.CLIENT_ONLY);
                final boolean multiple = unresolved.size() > 1;
                observeHistoricalConflict(query, room, replay, roomId, originId, stanzaId, unresolved.get(0),
                        multiple ? MamDiagnostics.IdentityIssue.MULTIPLE_CANDIDATES : null);
                return new HistoricalClientMatch(multiple ? MamDiagnostics.Reason.MUC_ID_MULTIPLE_CLIENT_MATCHES
                        : MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY, null, multiple ? null : unresolved.get(0));
            }
            distinct = candidates.size();
        }
        if (resident != null && !MamArchiveIdentity.distinctRoomId(roomId, resident)) {
            query.observeArchiveIdentity(wire, MamArchiveIdentity.weakCandidates(1, false, false,
                    MamArchiveIdentity.Match.RESIDENT), MamDiagnostics.ArchiveIdentityOutcome.CLIENT_ONLY);
            observeHistoricalConflict(query, room, replay, roomId, originId, stanzaId,
                    resident, MamDiagnostics.IdentityIssue.RESIDENT_ONLY);
            return new HistoricalClientMatch(MamDiagnostics.Reason.MUC_ID_RESIDENT_ONLY, null);
        }
        if (distinct == 0 && resident != null) distinct = 1;
        return new HistoricalClientMatch(null, distinct == 0 ? null
                : MamArchiveIdentity.weakCandidates(distinct, false, false, MamArchiveIdentity.Match.DISTINCT_ROOM));
    }

    private static boolean legacyReplayPlainText(final Message message) {
        return message.getType() == Message.TYPE_TEXT
                && message.getEncryption() == Message.ENCRYPTION_NONE
                && !message.isPrivateMessage() && !message.isOOb()
                && !message.edited() && message.getPayloads().isEmpty()
                && !message.isDeleted() && !message.isModerated() && !message.isRetracted()
                && !message.isDeferredArchiveHidden() && !message.hasDeferredMamArchiveUid()
                && message.getMucMamArchiveUid() == null
                && message.getRoomStanzaId() == null && message.getServerMsgId() == null
                && message.getOccupantId() == null;
    }

    /** Read-only, pre-JOIN tail lookup; intentionally not a general weak-ID deduplicator. */
    private boolean suppressLegacyJoinReplay(final Conversation room, final Message replay,
            final Element packet, final String replacementId, final boolean correction,
            final boolean forwarded) {
        final var options = room.getMucOptions();
        if (!options.hasDiscoveredConfiguration() || options.mamSupport()
                || options.hasFeature(Namespace.STANZA_IDS) || options.occupantId()
                || room.hasUnresolvedMucClear()) return false;
        final Element delay = packet.findChild("delay", "urn:xmpp:delay");
        if (delay == null) return false;
        final Jid delayFrom = Jid.Invalid.getNullForInvalid(delay.getAttributeAsJid("from"));
        if (delayFrom == null || !delayFrom.equals(room.getJid().asBareJid())) return false;
        final var attempt = options.getJoinAttempt();
        final var window = attempt.currentLegacyReplayWindow();
        final long time = replay.getTimeSent();
        final Long stamp = delayTime(packet);
        if (window == null) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.NO_WINDOW, "missing-or-expired", null, 0);
        }
        final long skew = eu.siacs.conversations.entities.MucJoinAttempt.LEGACY_REPLAY_SKEW_MS;
        if (stamp == null) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "invalid-stamp", null, 0);
        }
        if (stamp.longValue() != time) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "stamp-mismatch", null, 0);
        }
        if (time <= 0) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "invalid-time", null, 0);
        }
        if (packet.getChildren().stream().filter(child -> "delay".equals(child.getName())
                && "urn:xmpp:delay".equals(child.getNamespace())).limit(2).count() != 1) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "delay-count", null, 0);
        }
        if (time < window.floor() - skew) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "time-too-old", null, 0);
        }
        if (time > window.capturedWallMs() + skew) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "time-future", null, 0);
        }
        if (time <= room.getLastClearHistory().getTimestamp()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.TIME, "clear-floor", null, 0);
        }
        final Jid sender = replay.getCounterpart();
        final String clientId = Strings.isNullOrEmpty(replay.getRemoteMsgId()) ? null : replay.getRemoteMsgId();
        final String body = replay.getBody();
        if (sender == null) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "no-counterpart", null, 0);
        }
        if (sender.equals(sender.asBareJid())) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "bare-counterpart", null, 0);
        }
        if (!sender.asBareJid().equals(room.getJid().asBareJid())) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "wrong-room", null, 0);
        }
        if (clientId != null && clientId.length() > 1024) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "client-id-too-long", null, 0);
        }
        if (Strings.isNullOrEmpty(body)) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "no-body", null, 0);
        }
        if (replacementId != null) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "replacement-id", null, 0);
        }
        if (correction) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "correction", null, 0);
        }
        if (forwarded) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "forwarded", null, 0);
        }
        if (!legacyReplayPlainText(replay)) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "replay-not-plaintext", null, 0);
        }
        if (replay.hasProtectedTextPayload()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "replay-protected-payload", null, 0);
        }
        if (replay.isGeoUri()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "geo-uri", null, 0);
        }
        if (replay.treatAsDownloadable()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "downloadable", null, 0);
        }
        final boolean self = options.isSelf(sender);
        final boolean incoming = !self && !replay.isCarbon() && replay.getStatus() == Message.STATUS_RECEIVED;
        final boolean own = self && replay.isCarbon() && replay.getStatus() == Message.STATUS_SEND_RECEIVED;
        if (!incoming && !own) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.KIND, "status-carbon-self", null, 0);
        }
        final String branch = incoming ? "incoming" : "own";
        final Jid expectedSelf = room.getAccount().getJid().asBareJid();
        final Jid replayTrue = replay.getTrueCounterpart();
        if (own && replayTrue != null && !expectedSelf.equals(replayTrue)) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "replay-true-counterpart", branch, 0);
        }
        final var ids = new java.util.LinkedHashSet<String>();
        boolean clientIdSeen = false;
        boolean counterpartSeen = false;
        for (final var key : window.keys()) {
            if (!Objects.equals(clientId, key.clientId())) continue;
            clientIdSeen = true;
            if (!sender.equals(key.sender())) continue;
            counterpartSeen = true;
            if (Math.abs(key.timestamp() - time) <= skew) ids.add(key.uuid());
        }
        if (ids.isEmpty()) {
            final String detail = !clientIdSeen ? "no-client-id-match"
                    : !counterpartSeen ? "no-counterpart-match" : "no-time-match";
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.NO_CANDIDATE, detail, branch, 0);
        }
        // A large or ambiguous collision set must not turn into a wide storage/decryption scan.
        if (ids.size() > 16) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.CANDIDATE_LIMIT, "too-many-candidates", branch, ids.size());
        }
        final List<Message> rows;
        try {
            rows = mXmppConnectionService.databaseBackend.getMessagesByLocalUuids(room, ids);
        } catch (RuntimeException unavailable) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.UNAVAILABLE, "db-read", branch, ids.size());
        }
        if (rows == null) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.UNAVAILABLE, "null-rows", branch, ids.size());
        }
        if (rows.size() != ids.size()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.UNAVAILABLE, "row-count", branch, ids.size());
        }
        final var remaining = new java.util.HashSet<>(ids);
        for (final Message row : rows) {
            final boolean rowIncoming = !row.isCarbon() && row.getStatus() == Message.STATUS_RECEIVED;
            // Original local sends may be non-carbon; a confirmed self echo is also eligible.
            final boolean rowOwn = row.getStatus() == Message.STATUS_SEND_RECEIVED
                    || row.getStatus() == Message.STATUS_SEND_DISPLAYED;
            final Jid rowTrue = row.getTrueCounterpart();
            final boolean trueMatches = own
                    ? (rowTrue == null || expectedSelf.equals(rowTrue))
                            && (replayTrue == null || expectedSelf.equals(replayTrue))
                    : Objects.equals(rowTrue, replayTrue);
            final boolean frozen = window.keys().stream().anyMatch(key -> row.getUuid().equals(key.uuid())
                    && row.getTimeSent() == key.timestamp() && Objects.equals(clientId, key.clientId())
                    && sender.equals(key.sender()));
            if (!remaining.remove(row.getUuid())) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "row-uuid", branch, ids.size());
            }
            if (!room.getUuid().equals(row.getConversationUuid())) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "row-room", branch, ids.size());
            }
            if (!legacyReplayPlainText(row)) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.SHAPE, "anchor-not-plaintext", branch, ids.size());
            }
            if ((incoming ? !rowIncoming : !rowOwn)) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "anchor-kind", branch, ids.size());
            }
            if (!sender.equals(row.getCounterpart())) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "counterpart", branch, ids.size());
            }
            if (!trueMatches) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "true-counterpart", branch, ids.size());
            }
            if (!frozen) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "frozen-key", branch, ids.size());
            }
            if (!Objects.equals(clientId, eu.siacs.conversations.entities.MucJoinAttempt.legacyReplayClientId(row))) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "client-id", branch, ids.size());
            }
            if (Math.abs(row.getTimeSent() - time) > skew) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.TIME, "anchor-time", branch, ids.size());
            }
            if (row.getTimeSent() <= room.getLastClearHistory().getTimestamp()) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.TIME, "anchor-clear-floor", branch, ids.size());
            }
            if (!Objects.equals(row.getBodyLanguage(), replay.getBodyLanguage())) {
                return legacyReplayDecision(room, replay,
                        MucJoinDiagnostics.LegacyReplayDecision.IDENTITY, "body-language", branch, ids.size());
            }
        }
        // All frozen same-id/time candidates must agree. Never pick an arbitrary owner or
        // modify a candidate, link IDs, copy unread state, or skip the SCS verification.
        final var content = mXmppConnectionService.verifyLegacyReplayContent(room, rows, body);
        if (content != XmppConnectionService.LegacyReplayContent.MATCH) {
            return legacyReplayDecision(room, replay,
                    content == XmppConnectionService.LegacyReplayContent.DIFFERENT
                            ? MucJoinDiagnostics.LegacyReplayDecision.CONTENT
                            : MucJoinDiagnostics.LegacyReplayDecision.UNAVAILABLE,
                    content == XmppConnectionService.LegacyReplayContent.DIFFERENT
                            ? "body" : "content-unavailable", branch, ids.size());
        }
        if (!ownsInboundStream.getAsBoolean()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "inbound-stream", branch, ids.size());
        }
        if (room.getMucOptions() != options) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "muc-options", branch, ids.size());
        }
        if (attempt.currentLegacyReplayWindow() != window) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "join-window", branch, ids.size());
        }
        if (room.hasUnresolvedMucClear()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "clear-unresolved", branch, ids.size());
        }
        if (options.mamSupport()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "mam-enabled", branch, ids.size());
        }
        if (options.hasFeature(Namespace.STANZA_IDS)) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "stanza-id-enabled", branch, ids.size());
        }
        if (options.occupantId()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "occupant-id-enabled", branch, ids.size());
        }
        if (time <= room.getLastClearHistory().getTimestamp()) {
            return legacyReplayDecision(room, replay,
                    MucJoinDiagnostics.LegacyReplayDecision.STALE, "clear-floor", branch, ids.size());
        }
        return legacyReplayDecision(room, replay,
                MucJoinDiagnostics.LegacyReplayDecision.SUPPRESSED, null, branch, ids.size());
    }

    private boolean legacyReplayDecision(final Conversation room, final Message replay,
            final MucJoinDiagnostics.LegacyReplayDecision decision, final String detail,
            final String branch, final int count) {
        MucJoinDiagnostics.legacyReplayDecision(room, replay, decision, detail, branch, count);
        return decision == MucJoinDiagnostics.LegacyReplayDecision.SUPPRESSED;
    }

    private void observeHistoricalConflict(MessageArchiveService.Query query, Conversation room, Message replay,
            String roomId, String originId, String stanzaId, Message stored, MamDiagnostics.IdentityIssue issue) {
        if (!BuildConfig.DEBUG) return;
        final String localOccupant = room.getMucOptions().acceptedOccupantId(stored.getOccupantId());
        final String incomingOccupant = room.getMucOptions().acceptedOccupantId(replay.getOccupantId());
        final boolean sameOccupant = incomingOccupant != null && incomingOccupant.equals(localOccupant);
        final boolean localServer = !Strings.isNullOrEmpty(stored.getServerMsgId());
        final boolean localRoom = !Strings.isNullOrEmpty(stored.getRoomStanzaId());
        if (issue == null) {
            if (localOccupant != null && incomingOccupant != null && !sameOccupant) {
                issue = MamDiagnostics.IdentityIssue.OCCUPANT_CONFLICT;
            } else if (!localServer && !localRoom) {
                issue = MamDiagnostics.IdentityIssue.NO_LOCAL_SERVER_IDS;
            } else if (roomId == null) {
                issue = MamDiagnostics.IdentityIssue.MISSING_INCOMING_ROOM_ID;
            } else if (!localRoom) {
                issue = MamDiagnostics.IdentityIssue.MISSING_LOCAL_ROOM_ID;
            } else {
                issue = MamDiagnostics.IdentityIssue.NO_COMMON_SERVER_ID;
            }
        }
        final var row = stored.isDeleted() ? MamDiagnostics.HistoricalRow.DELETED
                : stored.isRetracted() ? MamDiagnostics.HistoricalRow.RETRACTED
                : stored.isModerated() ? MamDiagnostics.HistoricalRow.MODERATED
                : stored.isCarbon() ? MamDiagnostics.HistoricalRow.CARBON
                : stored.getStatus() == Message.STATUS_RECEIVED ? MamDiagnostics.HistoricalRow.RECEIVED
                : MamDiagnostics.HistoricalRow.OWN;
        var storage = MamDiagnostics.HistoricalStorage.UNKNOWN;
        try {
            final var mode = mXmppConnectionService.databaseBackend.getSecureMessagePayloadMode(
                    room.getAccount().getUuid(), stored.getUuid());
            storage = mode == null ? MamDiagnostics.HistoricalStorage.LEGACY
                    : MamDiagnostics.HistoricalStorage.valueOf(mode.name());
        } catch (RuntimeException ignored) {
            // Optional debug metadata cannot turn a classification into a storage failure.
        }
        query.observeHistoricalIdentity(new MamDiagnostics.HistoricalIdentity(issue,
                !Strings.isNullOrEmpty(replay.getServerMsgId()), roomId != null,
                !Strings.isNullOrEmpty(originId), !Strings.isNullOrEmpty(stanzaId), localServer, localRoom,
                localServer && Objects.equals(replay.getServerMsgId(), stored.getServerMsgId()),
                roomId != null && roomId.equals(stored.getRoomStanzaId()),
                Objects.equals(replay.getCounterpart(), stored.getCounterpart()),
                incomingOccupant != null, localOccupant != null, sameOccupant, row, stored.edited(), storage));
    }

    private MamDiagnostics.Reason unresolvedMucIdentity(Conversation room, Message replay,
            String roomId, Message resident) {
        final String clientId = replay.getRemoteMsgId();
        if (clientId != null && replay.getCounterpart() != null) {
            final var candidates = mXmppConnectionService.databaseBackend.getMamMucClientIdCandidates(
                    room, clientId, replay.getCounterpart());
            // Saturation leaves the result ambiguous. A matching client ID never authorizes a write
            // to an existing row, even if its sender or body matches.
            if (candidates.size() >= 3) return MamDiagnostics.Reason.MUC_ID_MULTIPLE_CLIENT_MATCHES;
            final long unresolved = candidates.stream().filter(candidate -> !hasDistinctRoomId(roomId, candidate)).count();
            if (unresolved > 1) return MamDiagnostics.Reason.MUC_ID_MULTIPLE_CLIENT_MATCHES;
            if (unresolved == 1) return MamDiagnostics.Reason.MUC_ID_CLIENT_ONLY;
        }
        return resident != null && !hasDistinctRoomId(roomId, resident)
                ? MamDiagnostics.Reason.MUC_ID_RESIDENT_ONLY : null;
    }

    private static boolean hasDistinctRoomId(String roomId, Message candidate) {
        return roomId != null && candidate.getRoomStanzaId() != null
                && !roomId.equals(candidate.getRoomStanzaId());
    }

    /**
     * A weakly-identified MAM result is a logical duplicate only when the sender full JID, the
     * verified stored content and the timestamp all agree. Client id is optional. Never matches on
     * a conflicting authoritative id, and never authorizes a mutation of the existing row.
     */
    private boolean weakIdentityDuplicate(Conversation room, Message replay, Message peer) {
        if (peer == null || replay.getCounterpart() == null || peer.getCounterpart() == null) return false;
        if (!MamArchiveIdentity.isOriginalText(replay) || !MamArchiveIdentity.isOriginalText(peer)) return false;
        if (replay.getTimeSent() <= 0 || peer.getTimeSent() <= 0) return false;
        if (!replay.getCounterpart().equals(peer.getCounterpart())) return false;
        if (Math.abs(replay.getTimeSent() - peer.getTimeSent()) > 1_000L) return false;
        final String body = replay.getBody();
        if (Strings.isNullOrEmpty(body)) return false;
        return mXmppConnectionService.verifyLegacyReplayContent(room, List.of(peer), body)
                == XmppConnectionService.LegacyReplayContent.MATCH;
    }

    private String unconfirmedMucEditRoomId(Conversation room, String targetUuid) {
        final var rows = mXmppConnectionService.databaseBackend.getMessagesByLocalUuids(room, List.of(targetUuid));
        return rows.size() == 1 ? rows.get(0).latestUnconfirmedRoomEditId() : null;
    }

    private static boolean finishCorrectionStaging(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            MessageArchiveService.CorrectionAdmission staged) {
        if (staged == MessageArchiveService.CorrectionAdmission.DEFERRED) return false;
        switch (staged) {
            case ALREADY_SETTLED -> mamOutcome(result, true);
            case POLICY_SKIP -> skipMamCorrectionByPolicy(query, result);
            case UNSUPPORTED -> mamOutcome(query, result, false, MamDiagnostics.Reason.EDIT_PAYLOAD_UNSUPPORTED);
            case AUTHOR_UNVERIFIED -> mamOutcome(query, result, false, MamDiagnostics.Reason.EDIT_AUTHOR_UNVERIFIED);
            case NOT_DURABLE -> mamOutcome(query, result, false, MamDiagnostics.Reason.EDIT_NOT_DURABLE);
            case DEFERRED -> throw new AssertionError(staged);
        }
        return true;
    }

    private static void skipMamCorrectionByPolicy(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result) {
        query.noteMucResult(result, MamDiagnostics.Disposition.POLICY);
        mamOutcome(result, true);
    }

    private static void finishIncomingMucEdit(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result, IncomingMucEditResult outcome) {
        if (query == null && outcome.requiresLiveReplay()) throw new XmppConnection.InboundPersistenceException();
        mamOutcome(query, result, outcome.isDurable() || query == null, switch (outcome) {
            case AMBIGUOUS_TARGET -> MamDiagnostics.Reason.EDIT_TARGET_UNKNOWN;
            case ARCHIVE_TIME_MISSING -> MamDiagnostics.Reason.EDIT_ARCHIVE_TIME_MISSING;
            case STORED_ORDER_UNKNOWN -> MamDiagnostics.Reason.EDIT_STORED_ORDER_UNKNOWN;
            case ARCHIVE_TIME_TIED -> MamDiagnostics.Reason.EDIT_ARCHIVE_TIME_TIED;
            case REVISION_CHANGED -> MamDiagnostics.Reason.EDIT_DURABLE_REVISION_CHANGED;
            case HISTORY_LIMIT -> MamDiagnostics.Reason.EDIT_HISTORY_LIMIT;
            case EVIDENCE_CONFLICT -> MamDiagnostics.Reason.EDIT_EVIDENCE_CONFLICT;
            default -> MamDiagnostics.Reason.EDIT_NOT_DURABLE;
        });
    }

    private static void mamCorrectionOutcome(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result, String archiveUid, boolean durable) {
        mamOutcome(query, result, durable && (query == null || query.confirmCorrectionReplay(archiveUid)),
                MamDiagnostics.Reason.EDIT_NOT_DURABLE);
    }

    private static void mamOutcome(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            boolean durable, MamDiagnostics.Reason failure) {
        if (!durable && query != null) query.noteRecoveryFailure(failure);
        mamOutcome(result, durable);
    }

    private static void mamOutcome(
            final eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            final boolean durableOrPolicySkip) {
        eu.siacs.conversations.storage.secure.OmemoSessionWriteGuard.noteOutcome(durableOrPolicySkip);
        if (result != null) result.complete(durableOrPolicySkip);
    }

    private static void deferMamPreview(MessageArchiveService.Query query,
            eu.siacs.conversations.services.MamPersistenceBarrier.Result result, String uid) {
        query.noteMucResult(result, MamDiagnostics.Disposition.PREVIEW_FILTERED);
        query.deferPreviewResult(uid);
        mamOutcome(result, false);
    }

    private MamDiagnostics.ArchivePersistence independentArchiveRestriction(MessageArchiveService.Query query,
            Message message, im.conversations.android.xmpp.model.stanza.Message packet,
            @Nullable MamArchiveIdentity.RoomId wire, String roomId, String replacement, boolean correction,
            boolean reportExtensionRejection) {
        if (wire == null || !query.supportsDeferredIdentity()) return MamDiagnostics.ArchivePersistence.QUERY_SCOPE;
        if (query.isRecoveryPreview()) return MamDiagnostics.ArchivePersistence.PREVIEW;
        if (!acceptsArchiveRoomId(wire) || !Objects.equals(roomId, message.getRoomStanzaId())) {
            return MamDiagnostics.ArchivePersistence.ROOM_ID;
        }
        if (replacement != null || correction) return MamDiagnostics.ArchivePersistence.DEPENDENT_EVENT;
        if (message.getEncryption() != Message.ENCRYPTION_NONE && message.getEncryption() != Message.ENCRYPTION_AXOLOTL) {
            return MamDiagnostics.ArchivePersistence.ENCRYPTION;
        }
        final var room = query.getConversation();
        if (!MamArchiveIdentity.isOriginalText(message) || !isOtherMucSender(room, packet)
                || !message.getPayloads().stream().allMatch(MessageParser::isPassiveArchiveStyling)) {
            return MamDiagnostics.ArchivePersistence.MESSAGE_TYPE;
        }
        for (final Element child : packet.getChildren()) {
            if (isPreviewMetadata(packet, child) || isPassiveArchiveMetadata(child)
                    || child instanceof Encrypted && message.getEncryption() == Message.ENCRYPTION_AXOLOTL) {
                continue;
            }
            if (reportExtensionRejection) query.observeArchiveExtensionRejection(child);
            return MamDiagnostics.ArchivePersistence.EXTENSION;
        }
        final String uid = message.getServerMsgId();
        if (mXmppConnectionService.databaseBackend.hasConflictingMucRoomObservation(room, roomId, uid)
                || hasMucRoomTombstone(room, roomId == null ? uid : roomId)) {
            return MamDiagnostics.ArchivePersistence.AUTHORITATIVE_CONFLICT;
        }
        return null;
    }

    private static boolean acceptsArchiveRoomId(MamArchiveIdentity.RoomId wire) {
        return switch (wire.status()) {
            case ABSENT, ACCEPTED, BY_MISMATCH -> true;
            case REPEATED -> wire.permitsArchiveUid();
            default -> false;
        };
    }

    private static boolean isOtherMucSender(Conversation room,
            im.conversations.android.xmpp.model.stanza.Message packet) {
        final Jid from = packet.getFrom();
        if (packet.getType() != im.conversations.android.xmpp.model.stanza.Message.Type.GROUPCHAT
                || from == null || from.isBareJid() || !room.getJid().asBareJid().equals(from.asBareJid())
                || room.getMucOptions().isSelf(from)) return false;
        final Element occupant = packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID);
        final Element user = packet.findChildEnsureSingle("x", Namespace.MUC_USER);
        final Jid real = getTrueCounterpart(user, room.getMucOptions().getTrueCounterpart(from));
        return (occupant == null || !room.getMucOptions().isSelf(
                    room.getMucOptions().acceptedOccupantId(occupant.getAttribute("id"))))
                && (real == null || !real.asBareJid().equals(room.getAccount().getJid().asBareJid()));
    }

    private static boolean isPreviewMetadata(im.conversations.android.xmpp.model.stanza.Message packet,
            Element child) {
        final String name = child.getName();
        final String namespace = child.getNamespace();
        return child instanceof im.conversations.android.xmpp.model.jabber.Body
                || (("origin-id".equals(name) || "stanza-id".equals(name)) && Namespace.STANZA_IDS.equals(namespace))
                || child == packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID)
                || (child == packet.findChildEnsureSingle("x", Namespace.MUC_USER) && child.getChildren().size() == 1
                    && child.hasChild("item"))
                || ("delay".equals(name) && "urn:xmpp:delay".equals(namespace))
                || ("markable".equals(name) && "urn:xmpp:chat-markers:0".equals(namespace));
    }

    private static boolean isPassiveArchiveStyling(Element child) {
        return ("unstyled".equals(child.getName()) && Namespace.MESSAGE_STYLING.equals(child.getNamespace()))
                || ("markup".equals(child.getName()) && Namespace.MESSAGE_MARKUP.equals(child.getNamespace()));
    }

    private static boolean isPassiveArchiveMetadata(Element child) {
        final String name = child.getName();
        final String namespace = child.getNamespace();
        return isPassiveArchiveStyling(child)
                || ("request".equals(name) && Namespace.DELIVERY_RECEIPTS.equals(namespace))
                || (Namespace.HINTS.equals(namespace)
                    && ("store".equals(name) || "no-copy".equals(name)))
                || isLegacyArchivedMetadata(child);
    }

    private static boolean isLegacyArchivedMetadata(Element child) {
        if (!"archived".equals(child.getName()) || !"urn:xmpp:mam:tmp".equals(child.getNamespace())
                || !child.getChildren().isEmpty() || child.getAttributes().size() != 3) {
            return false;
        }
        // XmlReader stores the namespace as xmlns; the only wire attributes allowed are by and id.
        // Validate their shape and discard them. Archive identity comes from the MAM 2 result and SID checks.
        final String text = child.getContent();
        final String id = child.getAttribute("id");
        return (text == null || text.isBlank()) && id != null && !id.isBlank()
                && Jid.Invalid.getNullForInvalid(child.getAttributeAsJid("by")) != null;
    }

    private static boolean isSafeRecentRecoveryOriginal(Conversation room,
            im.conversations.android.xmpp.model.stanza.Message packet) {
        return isOtherMucSender(room, packet) && packet.getBody() != null && packet.getBody().count == 1
                && packet.getChildren().stream().allMatch(child -> isPreviewMetadata(packet, child));
    }

    private static boolean isCorrectionLookupEvidence(MessageArchiveService.Query query,
            im.conversations.android.xmpp.model.stanza.Message packet, Replace correction,
            MamArchiveIdentity.RoomId roomSid, long archiveTime) {
        final Conversation room = query.getConversation();
        // Keep own messages on the existing outgoing reflection path. This lookup cannot recreate a lost sent row.
        // An inspected ABSENT SID is valid for an original admitted by its MAM UID.
        if (!isOtherMucSender(room, packet) || roomSid == null) return false;
        final var origin = packet.findChild("origin-id", Namespace.STANZA_IDS);
        final String originId = origin == null ? null : origin.getAttribute("id");
        final var occupant = packet.getOnlyExtension(OccupantId.class);
        final var candidate = new MessageArchiveService.CorrectionLookupCandidate(
                originId == null ? packet.getId() : originId,
                correction == null ? null : correction.getId(), archiveTime, roomSid.id(),
                new MucCorrectionAuthor(
                        occupant == null ? null : room.getMucOptions().acceptedOccupantId(occupant.getId()),
                        archivedMucAuthor(packet)));
        if (correction != null && candidate.target() == null || !query.acceptsCorrectionLookupCandidate(candidate)) return false;
        final var encrypted = packet.getOnlyExtension(Encrypted.class);
        return (packet.getBody() != null || encrypted != null && encrypted.hasChild("payload"))
                && packet.getChildren().stream().allMatch(child -> child == correction || child == encrypted
                        || isPreviewMetadata(packet, child) || isPassiveArchiveMetadata(child));
    }

    private static boolean isDeferredArchiveStanza(Conversation room,
            im.conversations.android.xmpp.model.stanza.Message packet) {
        return isOtherMucSender(room, packet) && packet.getBody() != null
                && packet.getChildren().stream().allMatch(child ->
                        isPreviewMetadata(packet, child) || isPassiveArchiveMetadata(child));
    }

    private void acknowledgeMamReflection(final MessageArchiveService.Query query,
            final eu.siacs.conversations.services.MamPersistenceBarrier.Result result,
            final Message message) {
        if (result == null) return;
        // Legacy markMessage is void internally. A checked retry of the update plus a durable
        // row/payload check prevents an unsaved echo being accepted as a complete duplicate.
        mamOutcome(query, result, message != null
                && mXmppConnectionService.updateMamMessage(message, false)
                && mXmppConnectionService.isMamMessagePersisted(message),
                MamDiagnostics.Reason.REFLECTION_NOT_DURABLE);
    }

    private void processReceived(
            final im.conversations.android.xmpp.model.receipts.Received received,
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final MessageArchiveService.Query query,
            final Jid from) {
        final var id = received.getId();
        if (packet.fromAccount(account)) {
            if (query != null && id != null && packet.getTo() != null) {
                query.removePendingReceiptRequest(new ReceiptRequest(packet.getTo(), id));
            }
        } else if (id != null) {
            if (id.startsWith(JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX)) {
                final String sessionId =
                        id.substring(JingleRtpConnection.JINGLE_MESSAGE_PROPOSE_ID_PREFIX.length());
                mXmppConnectionService
                        .getJingleConnectionManager()
                        .updateProposedSessionDiscovered(
                                account,
                                from,
                                sessionId,
                                JingleConnectionManager.DeviceDiscoveryState.DISCOVERED);
            } else {
                mXmppConnectionService.markMessage(
                        account, from.asBareJid(), id, Message.STATUS_SEND_RECEIVED);
            }
        }
    }

    private void processDisplayed(
            final Displayed displayed,
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final boolean selfAddressed,
            final Jid counterpart,
            final MessageArchiveService.Query query,
            final boolean isTypeGroupChat,
            Conversation conversation,
            Element mucUserElement,
            final OccupantId occupant,
            Jid from) {
        final var id = displayed.getId();
        // TODO we don’t even use 'sender' any more. Remove this!
        final Jid sender = Jid.Invalid.getNullForInvalid(displayed.getAttributeAsJid("sender"));

        Jid nextCounterpart = null;

        if (conversation != null) {
            nextCounterpart = conversation.getNextCounterpart();
        }

        if (packet.fromAccount(account) && !selfAddressed) {
            final Conversation c = mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart);
            final Message message =
                    (c == null || id == null) ? null : c.findReceivedWithRemoteId(id);
            if (message != null && (query == null || query.isCatchup())) {
                mXmppConnectionService.markReadUpTo(c, message);
            }
            if (query == null) {
                activateGracePeriod(account);
            }
        } else if (isTypeGroupChat) {
            final Message message;
            if (conversation != null && id != null) {
                if (sender != null) {
                    message = conversation.findMessageWithRemoteId(id, sender);
                } else {
                    message = conversation.findMessageWithServerMsgId(id);
                }
            } else {
                message = null;
            }
            if (message != null) {
                final var mucOptions = conversation.getMucOptions();
                final String occupantId =
                        occupant == null
                                ? null
                                : mucOptions.acceptedOccupantId(occupant.getId());
                final var occupantUser =
                        occupantId == null ? null : mucOptions.findUserByOccupantId(occupantId);
                final Jid fallback =
                        occupantUser != null && occupantUser.getRealJid() != null
                                ? occupantUser.getRealJid()
                                : mucOptions.getTrueCounterpart(counterpart);
                final Jid trueJid =
                        getTrueCounterpart(
                                (query != null && query.safeToExtractTrueCounterpart())
                                        ? mucUserElement
                                        : null,
                                fallback);
                final boolean trueJidMatchesAccount =
                        account.getJid()
                                .asBareJid()
                                .equals(trueJid == null ? null : trueJid.asBareJid());
                if (trueJidMatchesAccount
                        || (occupantId != null && mucOptions.isSelf(occupantId))
                        || mucOptions.isSelf(counterpart)) {
                    if (!message.isRead()
                            && (query == null || query.isCatchup())) { // checking if message is
                        // unread fixes race conditions
                        // with reflections
                        mXmppConnectionService.markReadUpTo(conversation, message);
                    }
                } else if (!counterpart.isBareJid()
                        && (trueJid != null || occupantId != null)) {
                    final ReadByMarker readByMarker =
                            ReadByMarker.from(counterpart, trueJid, occupantId);
                    if (message.addReadByMarker(readByMarker)) {
                        final var everyone = ImmutableSet.copyOf(mucOptions.getMembers(false));
                        final var readyBy = message.getReadyByTrue();
                        final var mStatus = message.getStatus();
                        if (mucOptions.isPrivateAndNonAnonymous()
                                && (mStatus == Message.STATUS_SEND_RECEIVED
                                        || mStatus == Message.STATUS_SEND)
                                && readyBy.containsAll(everyone)) {
                            message.setStatus(Message.STATUS_SEND_DISPLAYED);
                        }
                        mXmppConnectionService.updateMessage(message, false);
                    }
                }
            }
        } else {
            final Message displayedMessage =
                    mXmppConnectionService.markMessage(
                            account, from.asBareJid(), id, Message.STATUS_SEND_DISPLAYED);
            Message message = displayedMessage == null ? null : displayedMessage.prev();
            while (message != null
                    && message.getStatus() == Message.STATUS_SEND_RECEIVED
                    && message.getTimeSent() < displayedMessage.getTimeSent()) {
                mXmppConnectionService.markMessage(message, Message.STATUS_SEND_DISPLAYED);
                message = message.prev();
            }
            if (displayedMessage != null && selfAddressed) {
                dismissNotification(account, counterpart, query, id, null);
            }
        }
    }

    private void processReactions(
            final Reactions reactions,
            final Conversation conversation,
            final boolean isTypeGroupChat,
            final OccupantId occupant,
            final Jid counterpart,
            final Jid mucTrueCounterPart,
            final im.conversations.android.xmpp.model.stanza.Message packet) {
        final String reactingTo = reactions.getId();
        if (conversation != null && reactingTo != null) {
            if (isTypeGroupChat && conversation.getMode() == Conversational.MODE_MULTI) {
                final var mucOptions = conversation.getMucOptions();
                final var occupantId = occupant == null ? null : occupant.getId();
                if (occupantId != null) {
                    final boolean isReceived = !mucOptions.isSelf(occupantId);
                    final Message message;
                    final var inMemoryMessage = conversation.findMessageWithServerMsgId(reactingTo);
                    if (inMemoryMessage != null) {
                        message = inMemoryMessage;
                    } else {
                        message =
                                mXmppConnectionService.databaseBackend.getMessageWithServerMsgId(
                                        conversation, reactingTo);
                    }
                    if (message != null) {
                        final var combinedReactions =
                                Reaction.withOccupantId(
                                        message.getReactionsNew(),
                                        reactions.getReactions(),
                                        isReceived,
                                        counterpart,
                                        mucTrueCounterPart,
                                        occupantId);
                        message.setReactions(combinedReactions);
                        mXmppConnectionService.updateMessage(message, false);
                    } else {
                        Log.d(Config.LOGTAG, "message with id " + reactingTo + " not found");
                    }
                } else {
                    Log.d(Config.LOGTAG, "received reaction in channel w/o occupant ids. ignoring");
                }
            } else {
                final Message message;
                final var inMemoryMessage = conversation.findMessageWithUuidOrRemoteId(reactingTo);
                if (inMemoryMessage != null) {
                    message = inMemoryMessage;
                } else {
                    message =
                            mXmppConnectionService.databaseBackend.getMessageWithUuidOrRemoteId(
                                    conversation, reactingTo);
                }
                if (message == null) {
                    Log.d(Config.LOGTAG, "message with id " + reactingTo + " not found");
                    return;
                }
                final boolean isReceived;
                final Jid reactionFrom;
                if (conversation.getMode() == Conversational.MODE_MULTI) {
                    Log.d(Config.LOGTAG, "received reaction as MUC PM. triggering validation");
                    final var mucOptions = conversation.getMucOptions();
                    final var occupantId = occupant == null ? null : occupant.getId();
                    if (occupantId == null) {
                        Log.d(
                                Config.LOGTAG,
                                "received reaction via PM channel w/o occupant ids. ignoring");
                        return;
                    }
                    isReceived = !mucOptions.isSelf(occupantId);
                    if (isReceived) {
                        reactionFrom = counterpart;
                    } else {
                        if (!occupantId.equals(message.getOccupantId())) {
                            Log.d(
                                    Config.LOGTAG,
                                    "reaction received via MUC PM did not pass validation");
                            return;
                        }
                        reactionFrom = account.getJid().asBareJid();
                    }
                } else {
                    if (packet.fromAccount(account)) {
                        isReceived = false;
                        reactionFrom = account.getJid().asBareJid();
                    } else {
                        isReceived = true;
                        reactionFrom = counterpart;
                    }
                }
                final var combinedReactions =
                        Reaction.withFrom(
                                message.getReactionsNew(),
                                reactions.getReactions(),
                                isReceived,
                                reactionFrom);
                message.setReactions(combinedReactions);
                mXmppConnectionService.updateMessage(message, false);
            }
        }
    }

    private static Pair<im.conversations.android.xmpp.model.stanza.Message, Long>
            getForwardedMessagePacket(
                    final im.conversations.android.xmpp.model.stanza.Message original,
                    Class<? extends Extension> clazz) {
        final var extension = original.getExtension(clazz);
        final var forwarded = extension == null ? null : extension.getExtension(Forwarded.class);
        if (forwarded == null) {
            return null;
        }
        final Long timestamp = AbstractParser.parseTimestamp(forwarded, null);
        final var forwardedMessage = forwarded.getMessage();
        if (forwardedMessage == null) {
            return null;
        }
        return new Pair<>(forwardedMessage, timestamp);
    }

    private static Pair<im.conversations.android.xmpp.model.stanza.Message, Long>
            getForwardedMessagePacket(
                    final im.conversations.android.xmpp.model.stanza.Message original,
                    final String name,
                    final String namespace) {
        final Element wrapper = original.findChild(name, namespace);
        final var forwardedElement =
                wrapper == null ? null : wrapper.findChild("forwarded", Namespace.FORWARD);
        if (forwardedElement instanceof Forwarded forwarded) {
            final Long timestamp = AbstractParser.parseTimestamp(forwarded, null);
            final var forwardedMessage = forwarded.getMessage();
            if (forwardedMessage == null) {
                return null;
            }
            return new Pair<>(forwardedMessage, timestamp);
        }
        return null;
    }

    private void dismissNotification(
            Account account, Jid counterpart, MessageArchiveService.Query query, final String id, Jid nextCounterpart) {
        final Conversation conversation =
                mXmppConnectionService.find(account, counterpart.asBareJid(), nextCounterpart);
        if (conversation != null && (query == null || query.isCatchup())) {
            final String displayableId = conversation.findMostRecentRemoteDisplayableId();
            if (displayableId != null && displayableId.equals(id)) {
                mXmppConnectionService.markRead(conversation);
            } else {
                Log.w(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": received dismissing display marker that did not match our last"
                                + " id in that conversation");
            }
        }
    }

    private void processMessageReceipts(
            final Account account,
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final String remoteMsgId,
            MessageArchiveService.Query query) {
        final boolean markable = packet.hasChild("markable", "urn:xmpp:chat-markers:0");
        final boolean request = packet.hasChild("request", "urn:xmpp:receipts");
        if (query == null) {
            final ArrayList<String> receiptsNamespaces = new ArrayList<>();
            if (markable) {
                receiptsNamespaces.add("urn:xmpp:chat-markers:0");
            }
            if (request) {
                receiptsNamespaces.add("urn:xmpp:receipts");
            }
            if (receiptsNamespaces.size() > 0) {
                final var receipt =
                        mXmppConnectionService
                                .getMessageGenerator()
                                .received(
                                        account,
                                        packet.getFrom(),
                                        remoteMsgId,
                                        receiptsNamespaces,
                                        packet.getType());
                mXmppConnectionService.sendMessagePacket(account, receipt);
            }
        } else if (query.isCatchup()) {
            if (request) {
                query.addPendingReceiptRequest(new ReceiptRequest(packet.getFrom(), remoteMsgId));
            }
        }
    }

    private void activateGracePeriod(Account account) {
        long duration =
                mXmppConnectionService.getLongPreference(
                                "grace_period_length", R.integer.grace_period)
                        * 1000;
        Log.d(
                Config.LOGTAG,
                account.getJid().asBareJid()
                        + ": activating grace period till "
                        + TIME_FORMAT.format(new Date(System.currentTimeMillis() + duration)));
        account.activateGracePeriod(duration);
    }

    private class Invite {
        final Jid jid;
        final String password;
        final boolean direct;
        final Jid inviter;

        Invite(Jid jid, String password, boolean direct, Jid inviter) {
            this.jid = jid;
            this.password = password;
            this.direct = direct;
            this.inviter = inviter;
        }

        public boolean execute(final Account account) {
            if (this.jid == null) {
                return false;
            }
            if (mXmppConnectionService.isMucExplicitlyLeft(account, this.jid)) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring MUC invite after explicit leave; waiting for user join "
                                + this.jid.asBareJid());
                return false;
            }
            final Contact contact =
                    this.inviter != null ? account.getRoster().getContact(this.inviter) : null;
            if (contact != null && contact.isBlocked()) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignore invite from "
                                + contact.getJid()
                                + " because contact is blocked");
                return false;
            }
            final AppSettings appSettings = new AppSettings(mXmppConnectionService);
            if ((contact != null && contact.showInContactList())
                    || appSettings.isAcceptInvitesFromStrangers()) {
                final Conversation conversation =
                        mXmppConnectionService.findOrCreateConversation(account, jid, null, true, false, false, null);
                if (conversation.getMucOptions().online()) {
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": received invite to "
                                    + jid
                                    + " but muc is considered to be online");
                    mXmppConnectionService.mucSelfPingAndRejoin(conversation);
                } else {
                    mXmppConnectionService.rememberMucPassword(conversation, password);
                    mXmppConnectionService.joinMuc(
                            conversation, contact != null && contact.showInContactList());
                    mXmppConnectionService.updateConversationUi();
                }
                return true;
            } else {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring invite from "
                                + this.inviter
                                + " because we are not accepting invites from strangers. direct="
                                + direct);
                return false;
            }
        }
    }
}
