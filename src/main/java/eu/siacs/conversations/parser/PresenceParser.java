package eu.siacs.conversations.parser;

import android.util.Log;
import com.google.common.base.Strings;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.crypto.axolotl.AxolotlService;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.entities.MucOptions;
import eu.siacs.conversations.entities.MucJoinAttempt;
import eu.siacs.conversations.entities.Presence;
import eu.siacs.conversations.generator.IqGenerator;
import eu.siacs.conversations.generator.PresenceGenerator;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.utils.XmppUri;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.pep.Avatar;
import im.conversations.android.xmpp.model.occupant.OccupantId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class PresenceParser extends AbstractParser
        implements Consumer<im.conversations.android.xmpp.model.stanza.Presence> {

    public PresenceParser(final XmppConnectionService service, final Account account) {
        super(service, account);
    }

    public void parseConferencePresence(
            final im.conversations.android.xmpp.model.stanza.Presence packet, Account account) {
        // Missing occupant IDs are valid on legacy servers. Reject ambiguous
        // identity before either join confirmation or live roster updates.
        if (packet.hasChild("occupant-id", Namespace.OCCUPANT_ID)
                && (packet.findChildEnsureSingle("occupant-id", Namespace.OCCUPANT_ID) == null
                    || packet.getOnlyExtension(OccupantId.class) == null)) return;
        final Element mucUser = packet.findChildEnsureSingle("x", Namespace.MUC_USER);
        if (mucUser == null && packet.hasChild("x", Namespace.MUC_USER)) return;
        final Element mucItem = mucUser == null ? null
                : mucUser.findChildEnsureSingle("item", Namespace.MUC_USER);
        if (mucUser != null && mucItem == null && mucUser.hasChild("item", Namespace.MUC_USER)) return;
        final List<Conversation> res =
                packet.getFrom() == null
                        ? null
                        : mXmppConnectionService.findAll(account, packet.getFrom().asBareJid());
        if (res == null) {
            return;
        }

        for (Conversation conversation : res) {
            // MUC PMs share their parent's options; apply each room event only to its owner.
            if (conversation.getMode() != Conversation.MODE_MULTI
                    || conversation.getNextCounterpart() != null) continue;
            MucOptions joined = null;
            MucOptions bootstrapOptions = null;
            boolean bootstrapCorrelated = false;
            synchronized (conversation) {
                final MucOptions mucOptions = conversation.getMucOptions();
                final MucJoinAttempt attempt = mucOptions.getJoinAttempt();
                final boolean errorPresence = "error".equals(packet.getAttribute("type"));
                // A previous session can replay ID-less self presence while Disco is pending.
                // Only an attempt whose join presence was sent may consume available presence.
                if (packet.getAttribute("type") == null
                        && attempt.isPending() && !attempt.isPresenceSent()) {
                    continue;
                }
                if ("unavailable".equals(packet.getAttribute("type"))
                        && attempt.isPending() && !attempt.isPresenceSent()) {
                    final var codes = getStatusCodes(mucUser);
                    if ((codes.contains(MucOptions.STATUS_CODE_SHUTDOWN)
                                || codes.contains(MucOptions.STATUS_CODE_TECHNICAL_REASONS))
                            // XEP-0045: 333 is technical even when accompanied by 307.
                            && (!codes.contains(MucOptions.STATUS_CODE_KICKED)
                                || codes.contains(MucOptions.STATUS_CODE_TECHNICAL_REASONS))
                            && !codes.contains(MucOptions.STATUS_CODE_BANNED)
                            && !codes.contains(MucOptions.STATUS_CODE_LOST_MEMBERSHIP)
                            && !codes.contains(MucOptions.STATUS_CODE_AFFILIATION_CHANGE)) {
                        continue;
                    }
                }
                final boolean liveSelfUpdate = isLiveSelfUpdate(packet, mucOptions);
                if (packet.getAttribute("type") == null
                        && (packet.hasChild("delay", "urn:xmpp:delay")
                                || packet.hasChild("x", "jabber:x:delay"))
                        && getStatusCodes(mucUser)
                                .contains(MucOptions.STATUS_CODE_SELF_PRESENCE)) {
                    continue;
                }
                // RFC 6120 8.3.1: errors must mirror the ID supplied on our join presence.
                // An uncorrelated response must not reject a newer password attempt.
                if ((errorPresence && attempt.hasStarted()
                                && !attempt.acceptsResponse(packet.getId())
                                && !(mucOptions.online() && mucOptions.onRenameListener != null))
                        || (MucJoinAttempt.isJoinPresenceId(packet.getId())
                                && !attempt.acceptsResponse(packet.getId())
                                && !(liveSelfUpdate
                                        && attempt.getPresenceId().equals(packet.getId())))) {
                    continue;
                }
                if (errorPresence && attempt.isPending()
                        && !packet.getFrom().equals(mucOptions.getSelf().getFullJid())
                        && !packet.getFrom().equals(conversation.getJid().asBareJid())) {
                    continue;
                }
                if (packet.getAttribute("type") == null && attempt.hasStarted()
                        && !attempt.isPending() && !mucOptions.online()) {
                    continue;
                }
                // Cached presence can retain the current join ID. It is not a join reply.
                // Never use delayed or contradictory self data to change live permissions.
                if (mucOptions.online()
                        && packet.getAttribute("type") == null
                        && packet.getFrom().equals(mucOptions.getSelf().getFullJid())
                        && !liveSelfUpdate) {
                    continue;
                }
                boolean before = mucOptions.online();
                final MucOptions.Error errorBefore = mucOptions.getError();
                int count = mucOptions.getUserCount();
                final MucOptions.Role selfRoleBefore = mucOptions.getSelf().getRole();
                final MucOptions.Affiliation selfAffiliationBefore =
                        mucOptions.getSelf().getAffiliation();
                final boolean voiceRequestPendingBefore = mucOptions.isVoiceRequestPending();
                final List<MucOptions.User> tileUserBefore = mucOptions.getUsers(5);
                final boolean matchedPendingJoin = attempt.acceptsResponse(packet.getId());
                processConferencePresence(packet, conversation);
                if (matchedPendingJoin && mucOptions.online()) {
                    bootstrapOptions = mucOptions;
                    bootstrapCorrelated = true;
                }
                if (!before && mucOptions.online()) {
                    joined = mucOptions;
                }
                if (attempt.hasStarted() && !attempt.isPending()) {
                    mXmppConnectionService.onMucJoinStateChanged(mucOptions);
                }
                final boolean selfStateChanged =
                        selfRoleBefore != mucOptions.getSelf().getRole()
                                || selfAffiliationBefore != mucOptions.getSelf().getAffiliation()
                                || voiceRequestPendingBefore != mucOptions.isVoiceRequestPending();
                final List<MucOptions.User> tileUserAfter = mucOptions.getUsers(5);
                if (Strings.isNullOrEmpty(mucOptions.getAvatar())
                        && !tileUserAfter.equals(tileUserBefore)) {
                    mXmppConnectionService.getAvatarService().clear(mucOptions);
                }
                if (before != mucOptions.online()
                        || errorBefore != mucOptions.getError()
                        || selfStateChanged
                        || (mucOptions.online() && count != mucOptions.getUserCount())) {
                    mXmppConnectionService.updateConversationUi();
                }
                if (mucOptions.online()) {
                    mXmppConnectionService.updateMucRosterUi();
                }
            }
            if (bootstrapOptions != null) {
                mXmppConnectionService.onMucBootstrapPresence(bootstrapOptions, packet, bootstrapCorrelated);
            }
            if (joined != null) {
                mXmppConnectionService.onMucJoinConfirmed(joined);
            }
            if (packet.getAttribute("type") == null
                    && !packet.hasChild("delay", "urn:xmpp:delay")
                    && !packet.hasChild("x", "jabber:x:delay")
                    && mucItem != null) {
                mXmppConnectionService.onMucPrivateRecipientAvailable(
                        conversation.getMucOptions(), packet.getFrom());
            }
        }
    }

    private static boolean isLiveSelfUpdate(
            final im.conversations.android.xmpp.model.stanza.Presence packet,
            final MucOptions options) {
        if (!options.online() || options.getJoinAttempt().isPending()
                || packet.getAttribute("type") != null
                || !packet.getFrom().equals(options.getSelf().getFullJid())
                || packet.hasChild("delay", "urn:xmpp:delay")
                || packet.hasChild("x", "jabber:x:delay")) {
            return false;
        }
        final Element x = packet.findChildEnsureSingle("x", Namespace.MUC_USER);
        final Element item = x == null ? null : x.findChildEnsureSingle("item", Namespace.MUC_USER);
        if (item == null
                || !List.of("owner", "admin", "member", "none")
                        .contains(Strings.nullToEmpty(item.getAttribute("affiliation")))
                || !List.of("moderator", "participant", "visitor")
                        .contains(Strings.nullToEmpty(item.getAttribute("role")))) {
            return false;
        }
        final Jid realJid = item.getAttributeAsJid("jid");
        final boolean matchingRealJid = realJid != null
                && Jid.Invalid.isValid(realJid)
                && options.getAccount().getJid().asBareJid()
                        .equals(realJid.asBareJid());
        // An explicit but conflicting JID is never a valid self update.
        // Without status 110 require the server to identify our own real JID.
        if ((item.getAttribute("jid") != null && !matchingRealJid)
                || (!getStatusCodes(x).contains(MucOptions.STATUS_CODE_SELF_PRESENCE)
                        && !matchingRealJid)) {
            return false;
        }
        final var occupant = packet.getOnlyExtension(OccupantId.class);
        final String currentOccupantId = options.getSelf().getOccupantId();
        return occupant == null || currentOccupantId == null
                || currentOccupantId.equals(occupant.getId());
    }

    private void processConferencePresence(
            final im.conversations.android.xmpp.model.stanza.Presence packet,
            Conversation conversation) {
        final Account account = conversation.getAccount();
        final MucOptions mucOptions = conversation.getMucOptions();
        final Jid jid = conversation.getAccount().getJid();
        final Jid from = packet.getFrom();
        if (!from.isBareJid()
                || ("error".equals(packet.getAttribute("type"))
                        && mucOptions.getJoinAttempt().acceptsResponse(packet.getId()))) {
            final String type = packet.getAttribute("type");
            final Element x = packet.findChildEnsureSingle("x", Namespace.MUC_USER);
            Avatar avatar = Avatar.parsePresence(packet.findChild("x", "vcard-temp:x:update"));
            final List<String> codes = getStatusCodes(x);
            if (type == null) {
                if (x != null) {
                    Element item = x.findChildEnsureSingle("item", Namespace.MUC_USER);
                    if (item != null && !from.isBareJid()) {
                        final MucOptions.User user = parseItem(conversation, item, from);
                        final var occupant = packet.getOnlyExtension(OccupantId.class);
                        final String occupantId =
                                occupant == null
                                        ? null
                                        : mucOptions.acceptedOccupantId(occupant.getId());
                        user.setOccupantId(occupantId);
                        if (codes.contains(MucOptions.STATUS_CODE_SELF_PRESENCE)
                                || isLiveSelfUpdate(packet, mucOptions)
                                || (codes.contains(MucOptions.STATUS_CODE_ROOM_CREATED)
                                        && jid.equals(
                                                Jid.Invalid.getNullForInvalid(
                                                        item.getAttributeAsJid("jid"))))) {
                            mucOptions.setError(MucOptions.Error.NONE);
                            if (mucOptions.setOnline()) {
                                mXmppConnectionService.getAvatarService().clear(mucOptions);
                            }
                            final var current = mucOptions.getSelf().getFullJid();
                            if (mucOptions.setSelf(user)) {
                                Log.d(Config.LOGTAG, "role or affiliation changed");
                                mXmppConnectionService.databaseBackend.updateConversation(
                                        conversation);
                            }
                            final var modified =
                                    current == null || !current.equals(user.getFullJid());
                            mXmppConnectionService.persistSelfNick(user, modified);
                            invokeRenameListener(mucOptions, true);
                        }
                        boolean isNew = mucOptions.updateUser(user);
                        final AxolotlService axolotlService =
                                conversation.getAccount().getAxolotlService();
                        Contact contact = user.getContact();
                        if (isNew
                                && user.getRealJid() != null
                                && mucOptions.isPrivateAndNonAnonymous()
                                && (contact == null || !contact.mutualPresenceSubscription())
                                && axolotlService.hasEmptyDeviceList(user.getRealJid())) {
                            axolotlService.fetchDeviceIds(user.getRealJid());
                        }
                        if (codes.contains(MucOptions.STATUS_CODE_ROOM_CREATED)
                                && mucOptions.autoPushConfiguration()) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": room '"
                                            + mucOptions.getConversation().getJid().asBareJid()
                                            + "' created. pushing default configuration");
                            mXmppConnectionService.pushConferenceConfiguration(
                                    mucOptions.getConversation(),
                                    IqGenerator.defaultChannelConfiguration(),
                                    null);
                        }
                        if (avatar != null) {
                            avatar.owner = from;
                            if (mXmppConnectionService.getFileBackend().isAvatarCached(account, avatar)) {
                                if (user.setAvatar(avatar)) {
                                    mXmppConnectionService.getAvatarService().clear(user);
                                }
                                if (user.getRealJid() != null) {
                                    final Contact c =
                                            conversation
                                                    .getAccount()
                                                    .getRoster()
                                                    .getContact(user.getRealJid());
                                    if (c.setAvatar(avatar)) {
                                        mXmppConnectionService.syncRoster(
                                                conversation.getAccount());
                                        mXmppConnectionService.getAvatarService().clear(c);
                                    }
                                    mXmppConnectionService.updateRosterUi();
                                }
                            } else if (mXmppConnectionService.isDataSaverDisabled()) {
                                mXmppConnectionService.fetchAvatar(mucOptions.getAccount(), avatar);
                            }
                        }
                    }
                }
            } else if (type.equals("unavailable")) {
                final boolean fullJidMatches = from.equals(mucOptions.getSelf().getFullJid());
                if (x.hasChild("destroy") && fullJidMatches) {
                    Element destroy = x.findChild("destroy");
                    final Jid alternate =
                            destroy == null
                                    ? null
                                    : Jid.Invalid.getNullForInvalid(
                                            destroy.getAttributeAsJid("jid"));
                    mucOptions.setError(MucOptions.Error.DESTROYED);
                    if (alternate != null) {
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": muc destroyed. alternate location "
                                        + alternate);
                    }
                } else if (codes.contains(MucOptions.STATUS_CODE_SHUTDOWN) && fullJidMatches
                        && !codes.contains(MucOptions.STATUS_CODE_KICKED)
                        && !codes.contains(MucOptions.STATUS_CODE_BANNED)
                        && !codes.contains(MucOptions.STATUS_CODE_LOST_MEMBERSHIP)
                        && !codes.contains(MucOptions.STATUS_CODE_AFFILIATION_CHANGE)) {
                    mucOptions.setError(MucOptions.Error.SHUTDOWN);
                } else if (codes.contains(MucOptions.STATUS_CODE_SELF_PRESENCE)
                        || (fullJidMatches && (codes.contains(MucOptions.STATUS_CODE_BANNED)
                            || codes.contains(MucOptions.STATUS_CODE_LOST_MEMBERSHIP)
                            || codes.contains(MucOptions.STATUS_CODE_AFFILIATION_CHANGE)))) {
                    if (codes.contains(MucOptions.STATUS_CODE_TECHNICAL_REASONS)
                            && !codes.contains(MucOptions.STATUS_CODE_BANNED)
                            && !codes.contains(MucOptions.STATUS_CODE_LOST_MEMBERSHIP)
                            && !codes.contains(MucOptions.STATUS_CODE_AFFILIATION_CHANGE)) {
                        final boolean wasOnline = mucOptions.online();
                        mucOptions.setError(MucOptions.Error.TECHNICAL_PROBLEMS);
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": received status code 333 in room "
                                        + mucOptions.getConversation().getJid().asBareJid()
                                        + " online="
                                        + wasOnline);
                        if (wasOnline) {
                            mXmppConnectionService.mucSelfPingAndRejoin(conversation);
                        }
                    } else if (codes.contains(MucOptions.STATUS_CODE_KICKED)) {
                        mucOptions.setError(MucOptions.Error.KICKED);
                    } else if (codes.contains(MucOptions.STATUS_CODE_BANNED)) {
                        mucOptions.setError(MucOptions.Error.BANNED);
                    } else if (codes.contains(MucOptions.STATUS_CODE_LOST_MEMBERSHIP)) {
                        mucOptions.setError(MucOptions.Error.MEMBERS_ONLY);
                    } else if (codes.contains(MucOptions.STATUS_CODE_AFFILIATION_CHANGE)) {
                        mucOptions.setError(MucOptions.Error.MEMBERS_ONLY);
                    } else if (codes.contains(MucOptions.STATUS_CODE_SHUTDOWN)) {
                        mucOptions.setError(MucOptions.Error.SHUTDOWN);
                    } else if (codes.contains(MucOptions.STATUS_CODE_CHANGED_NICK)) {
                        // This branch is reached only with status 110. A server-confirmed 303
                        // from our *current* occupant can precede the new self-presence.
                        // Preserve the announced nick solely for exact outgoing-message echo IDs.
                        if (fullJidMatches) {
                            final Element item = x.findChildEnsureSingle("item", Namespace.MUC_USER);
                            final String newNick = item == null ? null : item.getAttribute("nick");
                            if (!Strings.isNullOrEmpty(newNick)) {
                                final Jid newFullJid = mucOptions.createJoinJid(newNick);
                                if (newFullJid != null) {
                                    mucOptions.noteServerConfirmedSelfNickChange(from, newFullJid);
                                }
                            }
                        }
                    } else {
                        mucOptions.setError(MucOptions.Error.UNKNOWN);
                        Log.d(Config.LOGTAG, "unknown error in conference: " + eu.siacs.conversations.xml.SecretStanzaLog.forLog(packet));
                    }
                } else if (!from.isBareJid()) {
                    Element item = x.findChildEnsureSingle("item", Namespace.MUC_USER);
                    if (item != null) {
                        if (codes.contains(MucOptions.STATUS_CODE_CHANGED_NICK)) {
                            final MucOptions.User renamed = parseItem(conversation, item);
                            if (renamed.getFullJid() != null) {
                                mXmppConnectionService.remapMucPrivateMessageCounterpart(
                                        conversation, from, renamed.getFullJid());
                            }
                        }
                        mucOptions.updateUser(parseItem(conversation, item, from));
                    }
                    MucOptions.User user = mucOptions.deleteUser(from);
                    if (user != null) {
                        mXmppConnectionService.getAvatarService().clear(user);
                    }
                }
            } else if (type.equals("error")) {
                final Element error = packet.findChild("error");
                if (error == null) {
                    return;
                }
                if (error.hasChild("conflict")) {
                    if (mucOptions.online()) {
                        invokeRenameListener(mucOptions, false);
                    } else {
                        mucOptions.setError(MucOptions.Error.NICK_IN_USE);
                    }
                } else if (error.hasChild("not-authorized")) {
                    mucOptions.setError(mucOptions.getJoinAttempt().wasPasswordSupplied()
                            ? MucOptions.Error.PASSWORD_INCORRECT
                            : MucOptions.Error.PASSWORD_REQUIRED);
                } else if (error.hasChild("forbidden")) {
                    mucOptions.setError(MucOptions.Error.BANNED);
                } else if (error.hasChild("registration-required")) {
                    mucOptions.setError(MucOptions.Error.MEMBERS_ONLY);
                } else if (error.hasChild("resource-constraint")) {
                    mucOptions.setError(MucOptions.Error.RESOURCE_CONSTRAINT);
                } else if (error.hasChild("remote-server-timeout")) {
                    mucOptions.setError(MucOptions.Error.REMOTE_SERVER_TIMEOUT);
                } else if (error.hasChild("gone")) {
                    final String gone = error.findChildContent("gone");
                    final Jid alternate;
                    if (gone != null) {
                        final XmppUri xmppUri = new XmppUri(gone);
                        if (xmppUri.isValidJid()) {
                            alternate = xmppUri.getJid();
                        } else {
                            alternate = null;
                        }
                    } else {
                        alternate = null;
                    }
                    mucOptions.setError(MucOptions.Error.DESTROYED);
                    if (alternate != null) {
                        Log.d(
                                Config.LOGTAG,
                                conversation.getAccount().getJid().asBareJid()
                                        + ": muc destroyed. alternate location "
                                        + alternate);
                    }
                } else {
                    final String text = error.findChildContent("text");
                    if (text != null && text.contains("attribute 'to'")) {
                        if (mucOptions.online()) {
                            invokeRenameListener(mucOptions, false);
                        } else {
                            mucOptions.setError(MucOptions.Error.INVALID_NICK);
                        }
                    } else {
                        mucOptions.setError(MucOptions.Error.UNKNOWN);
                        Log.d(Config.LOGTAG, "unknown error in conference: " + eu.siacs.conversations.xml.SecretStanzaLog.forLog(packet));
                    }
                }
            }
        }
    }

    private static void invokeRenameListener(final MucOptions options, boolean success) {
        if (options.onRenameListener != null) {
            if (success) {
                options.onRenameListener.onSuccess();
            } else {
                options.onRenameListener.onFailure();
            }
            options.onRenameListener = null;
        }
    }

    private static List<String> getStatusCodes(Element x) {
        List<String> codes = new ArrayList<>();
        if (x != null) {
            for (Element child : x.getChildren()) {
                if (child.getName().equals("status")) {
                    String code = child.getAttribute("code");
                    if (code != null) {
                        codes.add(code);
                    }
                }
            }
        }
        return codes;
    }

    private void parseContactPresence(
            final im.conversations.android.xmpp.model.stanza.Presence packet,
            final Account account) {
        final PresenceGenerator mPresenceGenerator = mXmppConnectionService.getPresenceGenerator();
        final Jid from = packet.getFrom();
        if (from == null || from.equals(account.getJid())) {
            return;
        }
        final String type = packet.getAttribute("type");
        final Contact contact = account.getRoster().getContact(from);
        if (type == null) {
            final String resource = from.isBareJid() ? "" : from.getResource();
            final Avatar avatar =
                    Avatar.parsePresence(packet.findChild("x", "vcard-temp:x:update"));
            if (avatar != null && (!contact.isSelf() || account.getAvatar() == null)) {
                avatar.owner = from.asBareJid();
                if (mXmppConnectionService.getFileBackend().isAvatarCached(account, avatar)) {
                    if (avatar.owner.equals(account.getJid().asBareJid())) {
                        account.setAvatar(avatar.getFilename());
                        mXmppConnectionService.databaseBackend.updateAccount(account);
                        mXmppConnectionService.getAvatarService().clear(account);
                        mXmppConnectionService.updateConversationUi();
                        mXmppConnectionService.updateAccountUi();
                    } else {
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

            if (mXmppConnectionService.isMuc(account, from)) {
                return;
            }

            final int sizeBefore = contact.getPresences().size();

            final String show = packet.findChildContent("show");
            final Element caps = packet.findChild("c", "http://jabber.org/protocol/caps");
            final String message = packet.findChildContent("status");
            final Presence presence = Presence.parse(show, caps, message);
            contact.updatePresence(resource, presence);
            if (presence.hasCaps()) {
                mXmppConnectionService.fetchCaps(account, from, presence);
            }

            final Element idle = packet.findChild("idle", Namespace.IDLE);
            if (idle != null) {
                try {
                    final String since = idle.getAttribute("since");
                    contact.setLastseen(AbstractParser.parseTimestamp(since));
                    contact.flagInactive();
                } catch (Throwable throwable) {
                    if (contact.setLastseen(AbstractParser.parseTimestamp(packet))) {
                        contact.flagActive();
                    }
                }
            } else {
                if (contact.setLastseen(AbstractParser.parseTimestamp(packet))) {
                    contact.flagActive();
                }
            }

            boolean online = sizeBefore < contact.getPresences().size();
            mXmppConnectionService.onContactStatusChanged.onContactStatusChanged(contact, online);
        } else if (type.equals("unavailable")) {
            if (contact.setLastseen(AbstractParser.parseTimestamp(packet, 0L, true))) {
                contact.flagInactive();
            }
            if (from.isBareJid()) {
                contact.clearPresences();
            } else {
                contact.removePresence(from.getResource());
            }
            if (contact.getShownStatus() == Presence.Status.OFFLINE) {
                contact.flagInactive();
            }
            mXmppConnectionService.onContactStatusChanged.onContactStatusChanged(contact, false);
        } else if (type.equals("subscribe")) {
            if (contact.isBlocked()) {
                Log.d(
                        Config.LOGTAG,
                        account.getJid().asBareJid()
                                + ": ignoring 'subscribe' presence from blocked "
                                + from);
                return;
            }
            if (contact.setPresenceName(packet.findChildContent("nick", Namespace.NICK))) {
                mXmppConnectionService.syncRoster(account);
                mXmppConnectionService.getAvatarService().clear(contact);
            }
            if (contact.getOption(Contact.Options.PREEMPTIVE_GRANT)) {
                mXmppConnectionService.sendPresencePacket(
                        account, mPresenceGenerator.sendPresenceUpdatesTo(contact));
            } else {
                contact.setOption(Contact.Options.PENDING_SUBSCRIPTION_REQUEST);
                final Conversation conversation = mXmppConnectionService.findOrCreateConversation(
                        account, contact.getJid().asBareJid(), null, false, false, false, null);
                final String statusMessage = packet.findChildContent("status");
                if (statusMessage != null
                        && !statusMessage.isEmpty()
                        && conversation.countMessages() == 0) {
                    conversation.add(
                            new Message(
                                    conversation,
                                    statusMessage,
                                    Message.ENCRYPTION_NONE,
                                    Message.STATUS_RECEIVED));
                }
            }
        }
        mXmppConnectionService.updateRosterUi();
    }

    @Override
    public void accept(final im.conversations.android.xmpp.model.stanza.Presence packet) {
        if (packet.hasChild("x", Namespace.MUC_USER)) {
            this.parseConferencePresence(packet, account);
        } else if (packet.hasChild("x", "http://jabber.org/protocol/muc")) {
            this.parseConferencePresence(packet, account);
        } else if ("error".equals(packet.getAttribute("type"))
                && mXmppConnectionService.isMuc(account, packet.getFrom())) {
            this.parseConferencePresence(packet, account);
        } else {
            this.parseContactPresence(packet, account);
        }
    }
}
