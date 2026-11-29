package eu.siacs.conversations.crypto.axolotl;

import static eu.siacs.conversations.utils.Random.SECURE_RANDOM;

import android.os.Bundle;
import android.security.KeyChain;
import android.util.Log;
import android.util.Pair;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.IdentityKeyPair;
import org.whispersystems.libsignal.InvalidKeyException;
import org.whispersystems.libsignal.InvalidKeyIdException;
import org.whispersystems.libsignal.SessionBuilder;
import org.whispersystems.libsignal.SignalProtocolAddress;
import org.whispersystems.libsignal.UntrustedIdentityException;
import org.whispersystems.libsignal.ecc.ECPublicKey;
import org.whispersystems.libsignal.state.PreKeyBundle;
import org.whispersystems.libsignal.state.PreKeyRecord;
import org.whispersystems.libsignal.state.SignedPreKeyRecord;
import org.whispersystems.libsignal.util.KeyHelper;

import java.security.PrivateKey;
import java.security.Security;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import android.os.Handler;
import android.os.Looper;
import eu.siacs.conversations.ui.OmemoTrustChatState;
import eu.siacs.conversations.ui.OmemoTrustUiResolver;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.parser.IqParser;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.utils.CryptoHelper;
import eu.siacs.conversations.utils.SerialSingleThreadExecutor;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.OnAdvancedStreamFeaturesLoaded;
import eu.siacs.conversations.xmpp.jingle.DescriptionTransport;
import eu.siacs.conversations.xmpp.jingle.OmemoVerification;
import eu.siacs.conversations.xmpp.jingle.OmemoVerifiedRtpContentMap;
import eu.siacs.conversations.xmpp.jingle.RtpContentMap;
import eu.siacs.conversations.xmpp.jingle.stanzas.IceUdpTransportInfo;
import eu.siacs.conversations.xmpp.jingle.stanzas.OmemoVerifiedIceUdpTransportInfo;
import eu.siacs.conversations.xmpp.jingle.stanzas.RtpDescription;
import eu.siacs.conversations.xmpp.pep.PublishOptions;
import im.conversations.android.xmpp.model.stanza.Iq;

public class AxolotlService implements OnAdvancedStreamFeaturesLoaded {

    public static final String PEP_PREFIX = "eu.siacs.conversations.axolotl";
    public static final String PEP_DEVICE_LIST = PEP_PREFIX + ".devicelist";
    public static final String PEP_DEVICE_LIST_NOTIFY = PEP_DEVICE_LIST + "+notify";
    public static final String PEP_BUNDLES = PEP_PREFIX + ".bundles";
    public static final String PEP_VERIFICATION = PEP_PREFIX + ".verification";
    public static final String PEP_OMEMO_WHITELISTED = PEP_PREFIX + ".whitelisted";

    public static final String LOGPREFIX = "AxolotlService";
    private static final long OMEMO_IQ_TIMEOUT_SECONDS = 15L;

    private static final int NUM_KEYS_TO_PUBLISH = 100;
    private static final int publishTriesThreshold = 3;

    private final Account account;
    private final XmppConnectionService mXmppConnectionService;
    private final SQLiteAxolotlStore axolotlStore;
    private final SessionMap sessions;
    private final Map<Jid, Set<Integer>> deviceIds;
    private final Map<String, XmppAxolotlMessage> messageCache;
    private final FetchStatusMap fetchStatusMap;
    private final Map<Jid, Boolean> fetchDeviceListStatus = new HashMap<>();
    private final HashMap<Jid, List<OnDeviceIdsFetched>> fetchDeviceIdsMap = new HashMap<>();
    private final SerialSingleThreadExecutor executor;
    private final OmemoTrustUiResolver uiTrust;
    private final OmemoTrustUiResolver contactUiTrust;
    private static final Runnable UI_TRUST_PRIVACY_INVALIDATION = OmemoTrustUiResolver.processRevision()::invalidatePresentation;
    private final Set<SignalProtocolAddress> healingAttempts = new HashSet<>();
    private final HashSet<Integer> cleanedOwnDeviceIds = new HashSet<>();
    private final Set<Integer> PREVIOUSLY_REMOVED_FROM_ANNOUNCEMENT = new HashSet<>();
    private int numPublishTriesOnEmptyPep = 0;
    private boolean pepBroken = false;
    private int lastDeviceListNotificationHash = 0;
    private final Set<XmppAxolotlSession> postponedSessions = new HashSet<>(); //sessions stored here will receive after mam catchup treatment
    private final Set<SignalProtocolAddress> postponedHealing = new HashSet<>(); //addresses stored here will need a healing notification after mam catchup
    private final AtomicBoolean changeAccessMode = new AtomicBoolean(false);

    public AxolotlService(Account account, XmppConnectionService connectionService) {
        if (account == null || connectionService == null) {
            throw new IllegalArgumentException("account and service cannot be null");
        }
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        this.mXmppConnectionService = connectionService;
        this.account = account;
        final Handler uiHandler = new Handler(Looper.getMainLooper());
        this.uiTrust = new OmemoTrustUiResolver(OmemoTrustUiResolver.processRevision(), command -> connectionService.executeOmemoUiTrustRead(this, command), command -> uiHandler.post(command),
                this::computeUiTrustState, new OmemoTrustUiResolver.Trace() {
                    public long begin(int kind) { return UiPerformanceDiagnostics.begin(kind); }
                    public void end(long token) { UiPerformanceDiagnostics.end(token); }
                    public void point(int kind) { UiPerformanceDiagnostics.point(kind); }
                });
        this.contactUiTrust = new OmemoTrustUiResolver(OmemoTrustUiResolver.processRevision(),
                command -> connectionService.executeOmemoUiTrustRead(this, command),
                command -> uiHandler.post(command), this::loadContactOmemoPresentation,
                OmemoTrustUiResolver.Trace.NONE);
        this.axolotlStore = new SQLiteAxolotlStore(this.account, this.mXmppConnectionService, uiTrust);
        this.deviceIds = new HashMap<>();
        this.messageCache = new HashMap<>();
        this.sessions = new SessionMap(mXmppConnectionService, axolotlStore, account, uiTrust);
        this.fetchStatusMap = new FetchStatusMap(uiTrust);
        this.executor = new SerialSingleThreadExecutor("Axolotl");
        SecureContentCryptoSessionRuntimeV1.addPresentationInvalidationListener(UI_TRUST_PRIVACY_INVALIDATION);
    }

    /** Presentation cache only: encryption and trust decisions must never consult this object. */
    public OmemoTrustUiResolver getUiTrustResolver() { return uiTrust; }

    public void closeUiTrustResolver() {
        uiTrust.close();
        contactUiTrust.close();
        mXmppConnectionService.cancelOmemoUiTrustReads(this);
    }

    boolean isCurrentUiSession(XmppAxolotlSession session, long revision) {
        return account.getAxolotlService() == this && sessions.get(session.getRemoteAddress()) == session
                && uiTrust.isStableRevision(revision);
    }

    boolean isCurrentUiFingerprint(Jid jid, int deviceId, String fingerprint) {
        final XmppAxolotlSession session = sessions.get(new SignalProtocolAddress(jid.asBareJid().toString(), deviceId));
        return account.getAxolotlService() == this && session != null && fingerprint.equals(session.getFingerprint());
    }

    public OmemoTrustUiResolver getContactUiTrustResolver() {
        return contactUiTrust;
    }

    private OmemoTrustUiResolver.Presentation loadContactOmemoPresentation(final String name) {
        final long timing = UiPerformanceDiagnostics.begin(UiPerformanceDiagnostics.CONTACT_OMEMO_WORK);
        try {
            final long revision = contactUiTrust.revisionStamp();
            if (SecureContentCryptoSessionRuntimeV1.requiresAuthentication(mXmppConnectionService)) {
                return new OmemoTrustUiResolver.Presentation(OmemoTrustChatState.PROTECTED,
                        OmemoTrustUiResolver.X509.UNKNOWN);
            }
            final Jid jid = Jid.of(name);
            final boolean verified = axolotlStore.hasVerifiedFingerprintForUi(name);
            final List<ContactOmemoPresentation.Device> devices = new ArrayList<>();
            boolean filterInactive = false;
            for (XmppAxolotlSession session : sessions.snapshotValues(name)) {
                final String fingerprint = session.getFingerprint();
                FingerprintStatus trust = axolotlStore.getFingerprintStatusForUi(fingerprint);
                if (trust == null) trust = FingerprintStatus.createActiveUndecided();
                filterInactive |= trust.isActive();
                if (trust.isCompromised()) continue;
                if (verified && trust.isUnverified()
                        && !jid.equals(account.getJid().asBareJid())
                        && mXmppConnectionService.databaseBackend.wouldNormalizeUiFingerprint(account, name, fingerprint)) {
                    trust = trust.toUndecided();
                }
                devices.add(new ContactOmemoPresentation.Device(
                        session.getRemoteAddress().getDeviceId(), fingerprint, trust, null));
            }
            Collections.sort(devices, (left, right) -> left.trust.compareTo(right.trust));
            final OmemoTrustUxStore ux = new OmemoTrustUxStore(mXmppConnectionService);
            final List<ContactOmemoPresentation.Device> observed = new ArrayList<>(devices.size());
            for (ContactOmemoPresentation.Device device : devices) {
                final OmemoTrustUxStore.State state = ux.observeCurrent(account, jid, device.id,
                        device.fingerprint, device.trust, () -> account.getAxolotlService() == this
                                && contactUiTrust.isStableRevision(revision));
                if (state == null) return null;
                observed.add(new ContactOmemoPresentation.Device(
                        device.id, device.fingerprint, device.trust, state));
            }
            return new OmemoTrustUiResolver.Presentation(OmemoTrustChatState.HIDDEN,
                    OmemoTrustUiResolver.X509.UNKNOWN, new ContactOmemoPresentation(observed, verified, filterInactive));
        } finally {
            UiPerformanceDiagnostics.end(timing);
        }
    }

    /** Read-only public metadata on the existing DatabaseReader; no crypto normalizer or ratchet work. */
    private OmemoTrustUiResolver.Presentation computeUiTrustState(final String name) {
        // Existing read-only protection predicate, on the worker. Never request vault write authority.
        if (SecureContentCryptoSessionRuntimeV1.requiresAuthentication(mXmppConnectionService))
            return new OmemoTrustUiResolver.Presentation(OmemoTrustChatState.PROTECTED, OmemoTrustUiResolver.X509.UNKNOWN);
        final boolean verifiedOnly = axolotlStore.hasVerifiedFingerprintForUi(name);
        final OmemoTrustChatState.Summary summary = new OmemoTrustChatState.Summary(verifiedOnly);
        final ComposerX509Summary hint = new ComposerX509Summary();
        for (XmppAxolotlSession session : sessions.snapshotValues(name)) {
            FingerprintStatus trust = axolotlStore.getFingerprintStatusForUi(session.getFingerprint());
            try {
                boolean normalized = trust != null && trust.isTrustedAndActive() && trust.isUnverified()
                    && verifiedOnly && mXmppConnectionService.databaseBackend.wouldNormalizeUiFingerprint(
                            account, name, session.getFingerprint());
                hint.include(trust, normalized);
            } catch (RuntimeException unavailable) {
                hint.include(null, false);
            }
            if (trust == null) trust = FingerprintStatus.createActiveUndecided();
            summary.include(trust.isActive(), trust.isTrustedAndActive(), trust.isVerified());
        }
        final String own = account.getJid().asBareJid().toString();
        boolean fetching = fetchStatusMap.snapshotValues(own).contains(FetchStatus.PENDING)
                || fetchStatusMap.snapshotValues(name).contains(FetchStatus.PENDING);
        synchronized (fetchDeviceIdsMap) { fetching |= fetchDeviceIdsMap.containsKey(Jid.of(name)); }
        OmemoTrustChatState banner = summary.resolve(fetching);
        try {
            if (!hint.hasCounterexample()) {
                for (XmppAxolotlSession session : sessions.snapshotValues(own)) {
                    hint.include(axolotlStore.getFingerprintStatusForUi(session.getFingerprint()), false);
                    if (hint.hasCounterexample()) break;
                }
            }
            return new OmemoTrustUiResolver.Presentation(banner, hint.result());
        } catch (RuntimeException unavailable) {
            return new OmemoTrustUiResolver.Presentation(banner, OmemoTrustUiResolver.X509.UNKNOWN);
        }
    }

    /** Startup repair may precede Account installing this exact service; repaint after installation. */
    public void onAccountServiceInstalled() {
        if (axolotlStore.normalizedAtStartup()) mXmppConnectionService.updateConversationUi();
    }

    public static String getLogprefix(Account account) {
        return LOGPREFIX + " (" + account.getJid().asBareJid().toString() + "): ";
    }

    private boolean isProtectedOmemoVaultAvailable() {
        return eu.siacs.conversations.storage.secure.ScopedAccountSecretVaultV1.isAvailable(
                mXmppConnectionService.getApplicationContext(), account.getUuid());
    }

    private static boolean isProtectedOmemoVaultUnavailable(
            final IllegalStateException exception) {
        if (exception instanceof eu.siacs.conversations.storage.secure.OmemoSessionVaultException) return true;
        final String message = exception.getMessage();
        return "OMEMO identity vault unavailable".equals(message)
                || "OMEMO signed prekey vault unavailable".equals(message)
                || "OMEMO prekey vault unavailable".equals(message)
                || "OMEMO session vault unavailable".equals(message);
    }

    @Override
    public void onAdvancedStreamFeaturesAvailable(Account account) {
        if (!isProtectedOmemoVaultAvailable()) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "protected OMEMO vault unavailable; deferring OMEMO initialization");
            return;
        }
        if (Config.supportOmemo()
                && account.getXmppConnection() != null
                && account.getXmppConnection().getFeatures().pep()) {
            try {
                publishBundlesIfNeeded(true, false);
            } catch (final IllegalStateException e) {
                Log.w(
                        Config.LOGTAG,
                        getLogprefix(account)
                                + "protected OMEMO state unavailable; deferring bundle publication");
            }
        } else {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": skipping OMEMO initialization");
        }
    }

    private boolean hasErrorFetchingDeviceList(Jid jid) {
        Boolean status = fetchDeviceListStatus.get(jid);
        return status != null && !status;
    }

    public boolean hasErrorFetchingDeviceList(List<Jid> jids) {
        for (Jid jid : jids) {
            if (hasErrorFetchingDeviceList(jid)) {
                return true;
            }
        }
        return false;
    }

    public boolean fetchMapHasErrors(List<Jid> jids) {
        for (Jid jid : jids) {
            if (deviceIds.get(jid) != null) {
                for (Integer foreignId : this.deviceIds.get(jid)) {
                    SignalProtocolAddress address = new SignalProtocolAddress(jid.toString(), foreignId);
                    if (fetchStatusMap.getAll(address.getName()).containsValue(FetchStatus.ERROR)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public void preVerifyFingerprint(Contact contact, String fingerprint) {
        axolotlStore.preVerifyFingerprint(contact.getAccount(), contact.getJid().asBareJid().toString(), fingerprint);
    }

    public void preVerifyFingerprint(Account account, String fingerprint) {
        axolotlStore.preVerifyFingerprint(account, account.getJid().asBareJid().toString(), fingerprint);
    }

    public boolean hasVerifiedKeys(String name) {
        return axolotlStore.hasVerifiedFingerprint(name);
    }

    /**
     * Strict-after-verification policy: once a contact has an explicitly VERIFIED identity,
     * any different identity that was previously accepted only through blind trust is moved
     * back to UNDECIDED. This is local policy only; no XMPP/OMEMO wire format is changed.
     */
    private void enforceVerifiedContactPolicy(final String name) {
        if (name == null || name.equals(account.getJid().asBareJid().toString())) return;
        axolotlStore.normalizeVerifiedContactTrust(name);
    }

    private boolean mayEncryptToRemoteSession(final XmppAxolotlSession session) {
        if (session == null) {
            return false;
        }
        final String name = session.getRemoteAddress().getName();
        if (name.equals(account.getJid().asBareJid().toString())) {
            return true;
        }
        final FingerprintStatus trust = session.getTrust();
        if (axolotlStore.hasVerifiedFingerprint(name) && !trust.isVerified()) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "strict trust policy: excluding unverified device from encryption "
                            + session.getRemoteAddress());
            return false;
        }
        return true;
    }

    public String getOwnFingerprint() {
        return CryptoHelper.bytesToHex(axolotlStore.getIdentityKeyPair().getPublicKey().serialize());
    }

    /** Returns the serialized long-lived OMEMO identity for a local, encrypted backup. */
    public byte[] exportIdentityKeyPair() {
        return axolotlStore.getIdentityKeyPair().serialize();
    }

    /**
     * Restore the long-lived OMEMO identity while deliberately creating a fresh device id and
     * fresh ratchet/pre-key state for this installation.
     *
     * @return the restored public fingerprint
     */
    public synchronized String restoreIdentityKeyPair(final IdentityKeyPair restoredIdentity) {
        uiTrust.beginMutation();
        try {

        final int previousDeviceId = getOwnDeviceId();
        axolotlStore.restoreIdentityKeyPair(restoredIdentity);
        final int restoredDeviceId = getOwnDeviceId();

        sessions.clear();
        fetchStatusMap.clear();
        synchronized (fetchDeviceIdsMap) { fetchDeviceIdsMap.clear(); }
        fetchDeviceListStatus.clear();
        messageCache.clear();
        resetBrokenness();

        final boolean canPublish =
                account.getStatus() == Account.State.ONLINE
                        && account.getXmppConnection() != null
                        && account.getXmppConnection().getFeatures().pep();
        final Jid ownJid = account.getJid().asBareJid();
        final Set<Integer> announced = deviceIds.get(ownJid);
        if (announced != null && previousDeviceId != restoredDeviceId) {
            final HashSet<Integer> cleaned = new HashSet<>(announced);
            cleaned.remove(previousDeviceId);
            cleaned.remove(restoredDeviceId);
            deviceIds.put(ownJid, cleaned);
            if (canPublish) {
                // Do not announce the fresh device id before its new bundle exists.
                publishDeviceIdsAndRefineAccessModel(cleaned);
            }
        }

        if (canPublish) {
            if (previousDeviceId != restoredDeviceId) {
                mXmppConnectionService.deletePepNode(
                        account, AxolotlService.PEP_BUNDLES + ":" + previousDeviceId);
            }
            publishBundlesIfNeeded(true, false);
        }
        return getOwnFingerprint();

        } finally { uiTrust.endMutation(); }
    }

    public Set<IdentityKey> getKeysWithTrust(FingerprintStatus status) {
        return axolotlStore.getContactKeysWithTrust(account.getJid().asBareJid().toString(), status);
    }

    public Set<IdentityKey> getKeysWithTrust(FingerprintStatus status, Jid jid) {
        final String name = jid.asBareJid().toString();
        enforceVerifiedContactPolicy(name);
        return axolotlStore.getContactKeysWithTrust(name, status);
    }

    public Set<IdentityKey> getKeysWithTrust(FingerprintStatus status, List<Jid> jids) {
        Set<IdentityKey> keys = new HashSet<>();
        for (Jid jid : jids) {
            final String name = jid.toString();
            enforceVerifiedContactPolicy(name);
            keys.addAll(axolotlStore.getContactKeysWithTrust(name, status));
        }
        return keys;
    }

    public Set<Jid> findCounterpartsBySourceId(int sid) {
        return sessions.findCounterpartsForSourceId(sid);
    }

    public long getNumTrustedKeys(Jid jid) {
        return axolotlStore.getContactNumTrustedKeys(jid.asBareJid().toString());
    }

    public boolean anyTargetHasNoTrustedKeys(List<Jid> jids) {
        for (Jid jid : jids) {
            if (axolotlStore.getContactNumTrustedKeys(jid.asBareJid().toString()) == 0) {
                return true;
            }
        }
        return false;
    }

    private SignalProtocolAddress getAddressForJid(Jid jid) {
        return new SignalProtocolAddress(jid.toString(), 0);
    }

    public Collection<XmppAxolotlSession> findOwnSessions() {
        SignalProtocolAddress ownAddress = getAddressForJid(account.getJid().asBareJid());
        ArrayList<XmppAxolotlSession> s = new ArrayList<>(this.sessions.getAll(ownAddress.getName()).values());
        Collections.sort(s);
        return s;
    }

    public Collection<XmppAxolotlSession> findSessionsForContact(Contact contact) {
        SignalProtocolAddress contactAddress = getAddressForJid(contact.getJid());
        enforceVerifiedContactPolicy(contactAddress.getName());
        ArrayList<XmppAxolotlSession> s = new ArrayList<>(this.sessions.getAll(contactAddress.getName()).values());
        Collections.sort(s);
        return s;
    }

    /**
     * Refresh the standard OMEMO device list for a contact and make sure bundles for newly
     * announced devices are loaded into the local session cache. This is a UI convenience only:
     * it does not change trust decisions and does not publish any NeoCont-specific data.
     */
    public void refreshContactDevices(final Contact contact) {
        if (contact == null) {
            return;
        }
        final Jid bareJid = contact.getJid().asBareJid();
        fetchDeviceIds(
                bareJid,
                (jid, ids) -> {
                    if (ids == null) {
                        mXmppConnectionService.keyStatusUpdated(FetchStatus.ERROR);
                        return;
                    }
                    boolean startedFetch = false;
                    for (final Integer deviceId : ids) {
                        final SignalProtocolAddress address =
                                new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
                        XmppAxolotlSession session = sessions.get(address);
                        if (session == null) {
                            final IdentityKey identityKey =
                                    axolotlStore
                                            .loadSession(address)
                                            .getSessionState()
                                            .getRemoteIdentityKey();
                            if (identityKey != null) {
                                session =
                                        new XmppAxolotlSession(
                                                account, axolotlStore, address, identityKey);
                                sessions.put(address, session);
                            } else {
                                final FetchStatus status = fetchStatusMap.get(address);
                                if (status == null || status == FetchStatus.TIMEOUT) {
                                    fetchStatusMap.put(address, FetchStatus.PENDING);
                                    buildSessionFromPEP(address);
                                    startedFetch = true;
                                }
                            }
                        }
                    }
                    if (!startedFetch) {
                        mXmppConnectionService.keyStatusUpdated(null);
                    }
                });
    }

    private Set<XmppAxolotlSession> findSessionsForConversation(Conversation conversation) {
        if (conversation.getContact().isSelf()) {
            //will be added in findOwnSessions()
            return Collections.emptySet();
        }
        HashSet<XmppAxolotlSession> sessions = new HashSet<>();
        for (Jid jid : conversation.getAcceptedCryptoTargets()) {
            final String name = getAddressForJid(jid).getName();
            enforceVerifiedContactPolicy(name);
            sessions.addAll(this.sessions.getAll(name).values());
        }
        return sessions;
    }

    private boolean hasAny(Jid jid) {
        return sessions.hasAny(getAddressForJid(jid));
    }

    public boolean isPepBroken() {
        return this.pepBroken;
    }

    public void resetBrokenness() {
        this.pepBroken = false;
        this.numPublishTriesOnEmptyPep = 0;
        this.lastDeviceListNotificationHash = 0;
        this.healingAttempts.clear();
    }

    public void clearRuntimeSecrets() {
        uiTrust.beginMutation();
        try {

        axolotlStore.clearRuntimeSecrets();
        sessions.clear();
        postponedSessions.clear();
        postponedHealing.clear();
        messageCache.clear();
        healingAttempts.clear();

        } finally { uiTrust.endMutation(); }
    }


    public void clearErrorsInFetchStatusMap(Jid jid) {
        uiTrust.beginMutation();
        try {

        fetchStatusMap.clearErrorFor(jid);
        fetchDeviceListStatus.remove(jid);

        } finally { uiTrust.endMutation(); }
    }

    public void regenerateKeys(boolean wipeOther) {
        uiTrust.beginMutation();
        try {

        axolotlStore.regenerate();
        sessions.clear();
        fetchStatusMap.clear();
        synchronized (fetchDeviceIdsMap) { fetchDeviceIdsMap.clear(); }
        fetchDeviceListStatus.clear();
        publishBundlesIfNeeded(true, wipeOther);

        } finally { uiTrust.endMutation(); }
    }

    public void destroy() {
        uiTrust.beginMutation();
        try {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": destroying old axolotl service. no longer in use");
            mXmppConnectionService.databaseBackend.wipeAxolotlDb(account);
            closeUiTrustResolver();
        } finally { uiTrust.endMutation(); }
    }

    public AxolotlService makeNew() {
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": make new axolotl service");
        return new AxolotlService(this.account, this.mXmppConnectionService);
    }

    public int getOwnDeviceId() {
        return axolotlStore.getLocalRegistrationId();
    }

    public SignalProtocolAddress getOwnAxolotlAddress() {
        return new SignalProtocolAddress(account.getJid().asBareJid().toString(), getOwnDeviceId());
    }

    public Set<Integer> getOwnDeviceIds() {
        return this.deviceIds.get(account.getJid().asBareJid());
    }

    public enum OwnDeviceRemovalResult {
        SUCCESS,
        PARTIAL,
        FAILED
    }

    public interface OnOwnDeviceRemovalResult {
        void onResult(OwnDeviceRemovalResult result);
    }

    private interface OnPepNodeDeleted {
        void onResult(boolean success);
    }

    private interface OnDeviceListPublished {
        void onResult(boolean success);
    }

    /**
     * Remove one retired device belonging to this account from the server-side OMEMO state.
     *
     * <p>The current device can never remove itself through this path. The server device list is
     * fetched immediately before mutation so the UI does not publish a stale cached list. After
     * the announcement is updated, the retired device's bundle and optional verification node are
     * deleted as well. Local fingerprint/trust history is intentionally preserved. After a full
     * cleanup, only the retired device's session record is dropped so the stale device no longer
     * appears in device-management UI; its identity/trust history remains available.
     */
    public void removeOwnPepDevice(
            final int deviceId, final OnOwnDeviceRemovalResult callback) {
        if (deviceId == getOwnDeviceId()) {
            notifyOwnDeviceRemoval(callback, OwnDeviceRemovalResult.FAILED);
            return;
        }
        if (pepBroken
                || account.getStatus() != Account.State.ONLINE
                || account.getXmppConnection() == null
                || !account.getXmppConnection().getFeatures().pep()) {
            Log.d(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "cannot remove OMEMO device "
                            + deviceId
                            + ": account is offline or PEP is unavailable");
            notifyOwnDeviceRemoval(callback, OwnDeviceRemovalResult.FAILED);
            return;
        }

        final Iq retrieve =
                mXmppConnectionService
                        .getIqGenerator()
                        .retrieveDeviceIds(account.getJid().asBareJid());
        mXmppConnectionService.sendIqPacket(
                account,
                retrieve,
                response -> {
                    if (response.getType() != Iq.Type.RESULT) {
                        Log.d(
                                Config.LOGTAG,
                                getLogprefix(account)
                                        + "failed to retrieve fresh OMEMO device list before removing "
                                        + deviceId);
                        notifyOwnDeviceRemoval(callback, OwnDeviceRemovalResult.FAILED);
                        return;
                    }

                    final Element item = IqParser.getItem(response);
                    final Set<Integer> freshDeviceIds =
                            new HashSet<>(IqParser.deviceIds(item));
                    final boolean wasAnnounced = freshDeviceIds.remove(deviceId);
                    freshDeviceIds.add(getOwnDeviceId());

                    final Runnable cleanup =
                            () -> {
                                registerDevices(
                                        account.getJid().asBareJid(),
                                        new HashSet<>(freshDeviceIds));
                                deleteRetiredOwnDevicePepNodes(deviceId, callback);
                            };

                    if (!wasAnnounced) {
                        // A stale bundle can outlive the device-list entry. Still clean it up.
                        cleanup.run();
                        return;
                    }

                    publishDeviceIdsAndRefineAccessModel(
                            freshDeviceIds,
                            true,
                            success -> {
                                if (success) {
                                    cleanup.run();
                                } else {
                                    notifyOwnDeviceRemoval(
                                            callback, OwnDeviceRemovalResult.FAILED);
                                }
                            });
                });
    }

    private void deleteRetiredOwnDevicePepNodes(
            final int deviceId, final OnOwnDeviceRemovalResult callback) {
        final String bundleNode = AxolotlService.PEP_BUNDLES + ":" + deviceId;
        final String verificationNode = AxolotlService.PEP_VERIFICATION + ":" + deviceId;
        deleteRetiredPepNode(
                bundleNode,
                bundleDeleted ->
                        deleteRetiredPepNode(
                                verificationNode,
                                verificationDeleted -> {
                                    final OwnDeviceRemovalResult result =
                                            bundleDeleted && verificationDeleted
                                                    ? OwnDeviceRemovalResult.SUCCESS
                                                    : OwnDeviceRemovalResult.PARTIAL;
                                    if (result == OwnDeviceRemovalResult.SUCCESS) {
                                        forgetRetiredOwnSession(deviceId);
                                    }
                                    notifyOwnDeviceRemoval(callback, result);
                                }));
    }

    private void forgetRetiredOwnSession(final int deviceId) {
        final SignalProtocolAddress address =
                new SignalProtocolAddress(
                        account.getJid().asBareJid().toString(), deviceId);
        sessions.remove(address);
        fetchStatusMap.remove(address);
        postponedHealing.remove(address);
        healingAttempts.remove(address);
        axolotlStore.deleteSession(address);
        cleanedOwnDeviceIds.add(deviceId);
        Log.d(
                Config.LOGTAG,
                getLogprefix(account)
                        + "forgot retired OMEMO session "
                        + deviceId
                        + " after server cleanup");
    }

    private void deleteRetiredPepNode(
            final String node, final OnPepNodeDeleted callback) {
        final Iq request = mXmppConnectionService.getIqGenerator().deleteNode(node);
        mXmppConnectionService.sendIqPacket(
                account,
                request,
                response -> {
                    final Element error =
                            response.getType() == Iq.Type.ERROR
                                    ? response.findChild("error")
                                    : null;
                    final boolean alreadyAbsent =
                            error != null && error.hasChild("item-not-found");
                    final boolean success =
                            response.getType() == Iq.Type.RESULT || alreadyAbsent;
                    Log.d(
                            Config.LOGTAG,
                            getLogprefix(account)
                                    + (success
                                            ? "retired OMEMO PEP node "
                                            : "failed to retire OMEMO PEP node ")
                                    + node);
                    callback.onResult(success);
                });
    }

    private static void notifyOwnDeviceRemoval(
            final OnOwnDeviceRemovalResult callback,
            final OwnDeviceRemovalResult result) {
        if (callback != null) {
            callback.onResult(result);
        }
    }

    public void registerDevices(final Jid jid, @NonNull final Set<Integer> deviceIds) {
        registerDevices(jid, deviceIds, true);
    }

    private void registerDevices(final Jid jid, @NonNull final Set<Integer> deviceIds,
                                 final boolean notifyKeyStatus) {
        final int hash = deviceIds.hashCode();
        final boolean me = jid.asBareJid().equals(account.getJid().asBareJid());
        if (me) {
            if (hash != 0 && hash == this.lastDeviceListNotificationHash) {
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": ignoring duplicate own device id list");
                return;
            }
            this.lastDeviceListNotificationHash = hash;
        }
        uiTrust.beginMutation();
        try {
        boolean needsPublishing = me && !deviceIds.contains(getOwnDeviceId());
        if (me) {
            deviceIds.remove(getOwnDeviceId());
        }
        final Set<Integer> expiredDevices = new HashSet<>(axolotlStore.getSubDeviceSessions(jid.asBareJid().toString()));
        expiredDevices.removeAll(deviceIds);
        for (Integer deviceId : expiredDevices) {
            SignalProtocolAddress address = new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
            XmppAxolotlSession session = sessions.get(address);
            if (session != null && session.getFingerprint() != null) {
                if (session.getTrust().isActive()) {
                    session.setTrust(session.getTrust().toInactive());
                }
            }
        }
        final Set<Integer> newDevices = ImmutableSet.copyOf(deviceIds);
        for (final Integer deviceId : newDevices) {
            SignalProtocolAddress address = new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
            XmppAxolotlSession session = sessions.get(address);
            if (session != null && session.getFingerprint() != null) {
                if (!session.getTrust().isActive()) {
                    Log.d(Config.LOGTAG, "reactivating device with fingerprint " + session.getFingerprint());
                    session.setTrust(session.getTrust().toActive());
                }
            }
        }
        if (me) {
            if (Config.OMEMO_AUTO_EXPIRY != 0) {
                needsPublishing |= deviceIds.removeAll(getExpiredDevices());
            }
            needsPublishing |= this.changeAccessMode.get();
            for (final Integer deviceId : deviceIds) {
                SignalProtocolAddress ownDeviceAddress = new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
                if (sessions.get(ownDeviceAddress) == null) {
                    FetchStatus status = fetchStatusMap.get(ownDeviceAddress);
                    if (status == null || status == FetchStatus.TIMEOUT) {
                        fetchStatusMap.put(ownDeviceAddress, FetchStatus.PENDING);
                        this.buildSessionFromPEP(ownDeviceAddress);
                    }
                }
            }
            if (needsPublishing) {
                // do not run next device list update notification through de-duplication (might get
                // skipped by CSI)
                this.lastDeviceListNotificationHash = 0;
                publishOwnDeviceId(deviceIds);
            }
        }
        final Set<Integer> oldSet = this.deviceIds.get(jid);
        final boolean changed = oldSet == null || oldSet.hashCode() != hash;
        this.deviceIds.put(jid, deviceIds);
        if (changed) {
            mXmppConnectionService.updateConversationUi(); //update the lock icon
            if (notifyKeyStatus) {
                mXmppConnectionService.keyStatusUpdated(null);
            }
            if (me) {
                mXmppConnectionService.updateAccountUi();
            }
        } else {
            Log.d(Config.LOGTAG, "skipped device list update because it hasn't changed");
        }

        } finally { uiTrust.endMutation(); }
    }

    public void wipeOtherPepDevices() {
        if (pepBroken) {
            Log.d(Config.LOGTAG, getLogprefix(account) + "wipeOtherPepDevices called, but PEP is broken. Ignoring... ");
            return;
        }
        Set<Integer> deviceIds = new HashSet<>();
        deviceIds.add(getOwnDeviceId());
        publishDeviceIdsAndRefineAccessModel(deviceIds);
    }

    public void distrustFingerprint(final String fingerprint) {
        final String fp = fingerprint.replaceAll("\\s", "");
        final FingerprintStatus fingerprintStatus = axolotlStore.getFingerprintStatus(fp);
        axolotlStore.setFingerprintStatus(fp, fingerprintStatus.toUntrusted());
    }

    private void publishOwnDeviceIdIfNeeded() {
        if (pepBroken) {
            Log.d(Config.LOGTAG, getLogprefix(account) + "publishOwnDeviceIdIfNeeded called, but PEP is broken. Ignoring... ");
            return;
        }
        Iq packet = mXmppConnectionService.getIqGenerator().retrieveDeviceIds(account.getJid().asBareJid());
        mXmppConnectionService.sendIqPacket(account, packet, response -> {
            if (response.getType() == Iq.Type.TIMEOUT) {
                Log.d(Config.LOGTAG, getLogprefix(account) + "Timeout received while retrieving own Device Ids.");
            } else {
                //TODO consider calling registerDevices only after item-not-found to account for broken PEPs
                final Element item = IqParser.getItem(response);
                final Set<Integer> deviceIds = IqParser.deviceIds(item);
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": retrieved own device list: " + deviceIds);
                registerDevices(account.getJid().asBareJid(), deviceIds);
            }

        });
    }

    private Set<Integer> getExpiredDevices() {
        Set<Integer> devices = new HashSet<>();
        for (XmppAxolotlSession session : findOwnSessions()) {
            if (session.getTrust().isActive()) {
                long diff = System.currentTimeMillis() - session.getTrust().getLastActivation();
                if (diff > Config.OMEMO_AUTO_EXPIRY) {
                    long lastMessageDiff = System.currentTimeMillis() - mXmppConnectionService.databaseBackend.getLastTimeFingerprintUsed(account, session.getFingerprint());
                    long hours = Math.round(lastMessageDiff / (1000 * 60.0 * 60.0));
                    if (lastMessageDiff > Config.OMEMO_AUTO_EXPIRY) {
                        devices.add(session.getRemoteAddress().getDeviceId());
                        session.setTrust(session.getTrust().toInactive());
                        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": added own device " + session.getFingerprint() + " to list of expired devices. Last message received " + hours + " hours ago");
                    } else {
                        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": own device " + session.getFingerprint() + " was active " + hours + " hours ago");
                    }
                } //TODO print last activation diff
            }
        }
        return devices;
    }

    private void publishOwnDeviceId(final Set<Integer> deviceIds) {
        final Set<Integer> deviceIdsCopy = new HashSet<>(deviceIds);
        Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "publishing own device ids");
        if (deviceIdsCopy.isEmpty()) {
            if (numPublishTriesOnEmptyPep >= publishTriesThreshold) {
                Log.w(Config.LOGTAG, getLogprefix(account) + "Own device publish attempt threshold exceeded, aborting...");
                pepBroken = true;
                return;
            } else {
                numPublishTriesOnEmptyPep++;
                Log.w(Config.LOGTAG, getLogprefix(account) + "Own device list empty, attempting to publish (try " + numPublishTriesOnEmptyPep + ")");
            }
        } else {
            numPublishTriesOnEmptyPep = 0;
        }
        deviceIdsCopy.add(getOwnDeviceId());
        publishDeviceIdsAndRefineAccessModel(deviceIdsCopy);
    }

    private void publishDeviceIdsAndRefineAccessModel(Set<Integer> ids) {
        publishDeviceIdsAndRefineAccessModel(ids, true, null);
    }

    private void publishDeviceIdsAndRefineAccessModel(
            final Set<Integer> ids, final boolean firstAttempt) {
        publishDeviceIdsAndRefineAccessModel(ids, firstAttempt, null);
    }

    private void publishDeviceIdsAndRefineAccessModel(
            final Set<Integer> ids,
            final boolean firstAttempt,
            final OnDeviceListPublished callback) {
        final Bundle publishOptions =
                account.getXmppConnection().getFeatures().pepPublishOptions()
                        ? PublishOptions.openAccess()
                        : null;
        final var publish =
                mXmppConnectionService.getIqGenerator().publishDeviceIds(ids, publishOptions);
        mXmppConnectionService.sendIqPacket(
                account,
                publish,
                response -> {
                    final Element error =
                            response.getType() == Iq.Type.ERROR
                                    ? response.findChild("error")
                                    : null;
                    final boolean preConditionNotMet =
                            PublishOptions.preconditionNotMet(response);
                    if (firstAttempt && preConditionNotMet) {
                        if (publishOptions == null) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": device list precondition not met, but server did not provide publish-options; skipping access model change");
                            if (callback != null) {
                                callback.onResult(false);
                            }
                            return;
                        }
                        Log.d(
                                Config.LOGTAG,
                                account.getJid().asBareJid()
                                        + ": precondition wasn't met for device list. pushing node configuration");
                        mXmppConnectionService.pushNodeConfiguration(
                                account,
                                AxolotlService.PEP_DEVICE_LIST,
                                publishOptions,
                                new XmppConnectionService.OnConfigurationPushed() {
                                    @Override
                                    public void onPushSucceeded() {
                                        publishDeviceIdsAndRefineAccessModel(
                                                ids, false, callback);
                                    }

                                    @Override
                                    public void onPushFailed() {
                                        publishDeviceIdsAndRefineAccessModel(
                                                ids, false, callback);
                                    }
                                });
                    } else {
                        if (AxolotlService.this.changeAccessMode.compareAndSet(true, false)) {
                            Log.d(
                                    Config.LOGTAG,
                                    account.getJid().asBareJid()
                                            + ": done changing access mode");
                            account.setOption(
                                    Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE, false);
                            mXmppConnectionService.databaseBackend.updateAccount(account);
                        }
                        final boolean success = response.getType() == Iq.Type.RESULT;
                        if (response.getType() == Iq.Type.ERROR) {
                            if (preConditionNotMet) {
                                Log.d(
                                        Config.LOGTAG,
                                        account.getJid().asBareJid()
                                                + ": device list pre condition still not met on second attempt");
                            } else if (error != null) {
                                pepBroken = true;
                                Log.d(
                                        Config.LOGTAG,
                                        getLogprefix(account)
                                                + "Error received while publishing own device id"
                                                + response.findChild("error"));
                            }
                        } else if (!success) {
                            Log.d(
                                    Config.LOGTAG,
                                    getLogprefix(account)
                                            + "device list publication did not complete: "
                                            + response.getType());
                        }
                        if (callback != null) {
                            callback.onResult(success);
                        }
                    }
                });
    }

    public void publishDeviceVerificationAndBundle(final SignedPreKeyRecord signedPreKeyRecord,
                                                   final Set<PreKeyRecord> preKeyRecords,
                                                   final boolean announceAfter,
                                                   final boolean wipe) {
        try {
            IdentityKey axolotlPublicKey = axolotlStore.getIdentityKeyPair().getPublicKey();
            PrivateKey x509PrivateKey = KeyChain.getPrivateKey(mXmppConnectionService, account.getPrivateKeyAlias());
            X509Certificate[] chain = KeyChain.getCertificateChain(mXmppConnectionService, account.getPrivateKeyAlias());
            Signature verifier = Signature.getInstance("sha256WithRSA");
            verifier.initSign(x509PrivateKey, SECURE_RANDOM);
            verifier.update(axolotlPublicKey.serialize());
            byte[] signature = verifier.sign();
            final Iq packet = mXmppConnectionService.getIqGenerator().publishVerification(signature, chain, getOwnDeviceId());
            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + ": publish verification for device " + getOwnDeviceId());
            mXmppConnectionService.sendIqPacket(account, packet, response -> {
                String node = AxolotlService.PEP_VERIFICATION + ":" + getOwnDeviceId();
                mXmppConnectionService.pushNodeConfiguration(account, node, PublishOptions.openAccess(), new XmppConnectionService.OnConfigurationPushed() {
                    @Override
                    public void onPushSucceeded() {
                        Log.d(Config.LOGTAG, getLogprefix(account) + "configured verification node to be world readable");
                        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe);
                    }

                    @Override
                    public void onPushFailed() {
                        Log.d(Config.LOGTAG, getLogprefix(account) + "unable to set access model on verification node");
                        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe);
                    }
                });
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void publishBundlesIfNeeded(final boolean announce, final boolean wipe) {
        if (pepBroken) {
            Log.d(Config.LOGTAG, getLogprefix(account) + "publishBundlesIfNeeded called, but PEP is broken. Ignoring... ");
            return;
        }
        if (!isProtectedOmemoVaultAvailable()) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "protected OMEMO vault unavailable before bundle refresh; deferring");
            return;
        }

        if (account.getXmppConnection().getFeatures().pepPublishOptions()) {
            this.changeAccessMode.set(account.isOptionSet(Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE));
        } else {
            if (account.setOption(Account.OPTION_REQUIRES_ACCESS_MODE_CHANGE, true)) {
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": server doesn’t support publish-options. setting for later access mode change");
                mXmppConnectionService.databaseBackend.updateAccount(account);
            }
        }
        if (this.changeAccessMode.get()) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": server gained publish-options capabilities. changing access model");
        }
        final Iq packet = mXmppConnectionService.getIqGenerator().retrieveBundlesForDevice(account.getJid().asBareJid(), getOwnDeviceId());
        mXmppConnectionService.sendIqPacket(account, packet, response -> {

            if (!isProtectedOmemoVaultAvailable()) {
                Log.w(
                        Config.LOGTAG,
                        getLogprefix(account)
                                + "protected OMEMO vault became unavailable while waiting for bundle response; deferring");
                return;
            }

            if (response.getType() == Iq.Type.TIMEOUT) {
                return; //ignore timeout. do nothing
            }

            if (response.getType() == Iq.Type.ERROR) {
                Element error = response.findChild("error");
                if (error == null || !error.hasChild("item-not-found")) {
                    pepBroken = true;
                    Log.w(Config.LOGTAG, AxolotlService.getLogprefix(account) + "request for device bundles came back with something other than item-not-found" + response);
                    return;
                }
            }

            PreKeyBundle bundle = IqParser.bundle(response);
            final Map<Integer, ECPublicKey> keys = IqParser.preKeyPublics(response);
            boolean flush = false;
            if (bundle == null) {
                Log.w(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Received invalid bundle:" + response);
                bundle = new PreKeyBundle(-1, -1, -1, null, -1, null, null, null);
                flush = true;
            }
            if (keys == null) {
                Log.w(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Received invalid prekeys:" + response);
            }
            try {
                boolean changed = false;
                // Validate IdentityKey
                IdentityKeyPair identityKeyPair = axolotlStore.getIdentityKeyPair();
                if (flush || !identityKeyPair.getPublicKey().equals(bundle.getIdentityKey())) {
                    Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Adding own IdentityKey " + identityKeyPair.getPublicKey() + " to PEP.");
                    changed = true;
                }

                // Validate signedPreKeyRecord + ID
                SignedPreKeyRecord signedPreKeyRecord;
                int numSignedPreKeys = axolotlStore.getSignedPreKeysCount();
                try {
                    signedPreKeyRecord = axolotlStore.loadSignedPreKey(bundle.getSignedPreKeyId());
                    if (flush
                            || !bundle.getSignedPreKey().equals(signedPreKeyRecord.getKeyPair().getPublicKey())
                            || !Arrays.equals(bundle.getSignedPreKeySignature(), signedPreKeyRecord.getSignature())) {
                        Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Adding new signedPreKey with ID " + (numSignedPreKeys + 1) + " to PEP.");
                        signedPreKeyRecord = KeyHelper.generateSignedPreKey(identityKeyPair, numSignedPreKeys + 1);
                        axolotlStore.storeSignedPreKey(signedPreKeyRecord.getId(), signedPreKeyRecord);
                        changed = true;
                    }
                } catch (InvalidKeyIdException e) {
                    Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Adding new signedPreKey with ID " + (numSignedPreKeys + 1) + " to PEP.");
                    signedPreKeyRecord = KeyHelper.generateSignedPreKey(identityKeyPair, numSignedPreKeys + 1);
                    axolotlStore.storeSignedPreKey(signedPreKeyRecord.getId(), signedPreKeyRecord);
                    changed = true;
                }

                // Validate PreKeys
                Set<PreKeyRecord> preKeyRecords = new HashSet<>();
                if (keys != null) {
                    for (Integer id : keys.keySet()) {
                        try {
                            PreKeyRecord preKeyRecord = axolotlStore.loadPreKey(id);
                            if (preKeyRecord.getKeyPair().getPublicKey().equals(keys.get(id))) {
                                preKeyRecords.add(preKeyRecord);
                            }
                        } catch (InvalidKeyIdException ignored) {
                        }
                    }
                }
                int newKeys = NUM_KEYS_TO_PUBLISH - preKeyRecords.size();
                if (newKeys > 0) {
                    List<PreKeyRecord> newRecords = KeyHelper.generatePreKeys(
                            axolotlStore.getCurrentPreKeyId() + 1, newKeys);
                    preKeyRecords.addAll(newRecords);
                    for (PreKeyRecord record : newRecords) {
                        axolotlStore.storePreKey(record.getId(), record);
                    }
                    changed = true;
                    Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Adding " + newKeys + " new preKeys to PEP.");
                }


                if (changed || changeAccessMode.get()) {
                    if (account.getPrivateKeyAlias() != null && Config.X509_VERIFICATION) {
                        mXmppConnectionService.publishDisplayName(account);
                        publishDeviceVerificationAndBundle(signedPreKeyRecord, preKeyRecords, announce, wipe);
                    } else {
                        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announce, wipe);
                    }
                } else {
                    Log.d(Config.LOGTAG, getLogprefix(account) + "Bundle " + getOwnDeviceId() + " in PEP was current");
                    if (wipe) {
                        wipeOtherPepDevices();
                    } else if (announce) {
                        Log.d(Config.LOGTAG, getLogprefix(account) + "Announcing device " + getOwnDeviceId());
                        publishOwnDeviceIdIfNeeded();
                    }
                }
            } catch (InvalidKeyException e) {
                Log.e(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Failed to publish bundle " + getOwnDeviceId() + ", reason: " + e.getMessage());
            } catch (IllegalStateException e) {
                if (isProtectedOmemoVaultUnavailable(e)) {
                    Log.w(
                            Config.LOGTAG,
                            getLogprefix(account)
                                    + "protected OMEMO vault became unavailable during bundle refresh; deferring: "
                                    + e.getMessage());
                    return;
                }
                throw e;
            }
        });
    }

    private void publishDeviceBundle(SignedPreKeyRecord signedPreKeyRecord,
                                     Set<PreKeyRecord> preKeyRecords,
                                     final boolean announceAfter,
                                     final boolean wipe) {
        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe, true);
    }

    private void publishDeviceBundle(final SignedPreKeyRecord signedPreKeyRecord,
                                     final Set<PreKeyRecord> preKeyRecords,
                                     final boolean announceAfter,
                                     final boolean wipe,
                                     final boolean firstAttempt) {
        final Bundle publishOptions = account.getXmppConnection().getFeatures().pepPublishOptions() ? PublishOptions.openAccess() : null;
        final Iq publish = mXmppConnectionService.getIqGenerator().publishBundles(
                signedPreKeyRecord, axolotlStore.getIdentityKeyPair().getPublicKey(),
                preKeyRecords, getOwnDeviceId(), publishOptions);
        Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + ": Bundle " + getOwnDeviceId() + " in PEP not current. Publishing...");
        mXmppConnectionService.sendIqPacket(account, publish, response -> {
            final boolean preconditionNotMet = PublishOptions.preconditionNotMet(response);
            if (firstAttempt && preconditionNotMet) {
                if (publishOptions == null) {
                    Log.d(
                            Config.LOGTAG,
                            account.getJid().asBareJid()
                                    + ": bundle precondition not met, but server did not provide publish-options; skipping access model change");
                    return;
                }
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": precondition wasn't met for bundle. pushing node configuration");
                final String node = AxolotlService.PEP_BUNDLES + ":" + getOwnDeviceId();
                mXmppConnectionService.pushNodeConfiguration(account, node, publishOptions, new XmppConnectionService.OnConfigurationPushed() {
                    @Override
                    public void onPushSucceeded() {
                        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe, false);
                    }

                    @Override
                    public void onPushFailed() {
                        publishDeviceBundle(signedPreKeyRecord, preKeyRecords, announceAfter, wipe, false);
                    }
                });
            } else if (response.getType() == Iq.Type.RESULT) {
                Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Successfully published bundle. ");
                if (wipe) {
                    wipeOtherPepDevices();
                } else if (announceAfter) {
                    Log.d(Config.LOGTAG, getLogprefix(account) + "Announcing device " + getOwnDeviceId());
                    publishOwnDeviceIdIfNeeded();
                }
            } else if (response.getType() == Iq.Type.ERROR) {
                if (preconditionNotMet) {
                    Log.d(Config.LOGTAG, getLogprefix(account) + "bundle precondition still not met after second attempt");
                } else {
                    Log.d(Config.LOGTAG, getLogprefix(account) + "Error received while publishing bundle: " + response.toString());
                }
                pepBroken = true;
            }
        });
    }

    public void deleteOmemoIdentity() {
        mXmppConnectionService.deletePepNode(
                account, AxolotlService.PEP_BUNDLES + ":" + getOwnDeviceId());
        final Set<Integer> ownDeviceIds = getOwnDeviceIds();
        publishDeviceIdsAndRefineAccessModel(
                ownDeviceIds == null ? Collections.emptySet() : ownDeviceIds);
    }

    public List<Jid> getCryptoTargets(Conversation conversation) {
        final List<Jid> jids;
        if (conversation.getMode() == Conversation.MODE_SINGLE) {
            jids = new ArrayList<>();
            jids.add(conversation.getJid().asBareJid());
        } else {
            jids = conversation.getMucOptions().getMembers(false);
        }
        return jids;
    }

    public FingerprintStatus getFingerprintTrust(String fingerprint) {
        return axolotlStore.getFingerprintStatus(fingerprint);
    }

    public X509Certificate getFingerprintCertificate(String fingerprint) {
        return axolotlStore.getFingerprintCertificate(fingerprint);
    }

    public void setFingerprintTrust(final String fingerprint, final FingerprintStatus status) {
        axolotlStore.setFingerprintStatus(fingerprint, status);
        // TODO we decided to call this after a fingerprint gets toggled to update the 'your contact
        //  is using unverified devices text'; however this means the entire screen gets redrawn
        //  after a toggle which might be annoying or cause other weird UI glitches
        mXmppConnectionService.updateAccountUi();
    }

    /** Verify only the identity currently attached to the requested contact device. */
    public boolean matchesContactFingerprint(final Jid jid, final int deviceId,
                                             final String fingerprint) {
        if (jid == null || deviceId <= 0 || fingerprint == null) {
            return false;
        }
        final SignalProtocolAddress address =
                new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
        final XmppAxolotlSession session = sessions.get(address);
        return session != null && session.getIdentityKey() != null
                && fingerprint.equals(session.getFingerprint())
                && session.getTrust().isActive() && !session.getTrust().isCompromised();
    }

    public boolean verifyContactFingerprint(final Jid jid, final int deviceId,
                                            final String fingerprint) {
        if (jid == null || deviceId <= 0 || fingerprint == null
                || account.getAxolotlService() != this) return false;
        final SignalProtocolAddress address =
                new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
        final XmppAxolotlSession session = sessions.get(address);
        if (session == null) return false;
        final IdentityKey identity = session.getIdentityKey();
        if (identity == null || !fingerprint.equals(CryptoHelper.bytesToHex(identity.getPublicKey().serialize()))) {
            return false;
        }
        final FingerprintStatus trust = session.getTrust();
        if (!trust.isActive() || trust.isCompromised() || sessions.get(address) != session
                || session.getIdentityKey() != identity || account.getAxolotlService() != this) return false;
        if (trust.getTrust() == FingerprintStatus.Trust.VERIFIED_X509) return true;
        // Persist the checked key, even if the device ID is subsequently reused.
        final boolean persisted = axolotlStore.verifyContactIdentity(address, identity);
        if (persisted) {
            mXmppConnectionService.updateAccountUi();
        }
        return persisted;
    }

    /** Resolve the fingerprint of another device belonging to this same account. */
    public void fetchOwnDeviceFingerprint(final int deviceId, final Consumer<String> callback) {
        if (deviceId == getOwnDeviceId()) {
            callback.accept(getOwnFingerprint());
            return;
        }
        final SignalProtocolAddress address =
                new SignalProtocolAddress(account.getJid().asBareJid().toString(), deviceId);
        final XmppAxolotlSession existing = sessions.get(address);
        if (existing != null && existing.getFingerprint() != null) {
            callback.accept(existing.getFingerprint());
            return;
        }
        buildSessionFromPEP(
                address,
                new OnSessionBuildFromPep() {
                    @Override
                    public void onSessionBuildSuccessful() {
                        final XmppAxolotlSession session = sessions.get(address);
                        callback.accept(session == null ? null : session.getFingerprint());
                    }

                    @Override
                    public void onSessionBuildFailed() {
                        callback.accept(null);
                    }
                });
    }

    private ListenableFuture<XmppAxolotlSession> verifySessionWithPEP(final XmppAxolotlSession session) {
        Log.d(Config.LOGTAG, "trying to verify fresh session (" + session.getRemoteAddress().getName() + ") with pep");
        final SignalProtocolAddress address = session.getRemoteAddress();
        final IdentityKey identityKey = session.getIdentityKey();
        final Jid jid;
        try {
            jid = Jid.of(address.getName());
        } catch (final IllegalArgumentException e) {
            fetchStatusMap.put(address, FetchStatus.SUCCESS);
            finishBuildingSessionsFromPEP(address);
            return Futures.immediateFuture(session);
        }
        final SettableFuture<XmppAxolotlSession> future = SettableFuture.create();
        final Iq packet = mXmppConnectionService.getIqGenerator().retrieveVerificationForDevice(jid, address.getDeviceId());
        mXmppConnectionService.sendIqPacket(account, packet, response -> {
            Pair<X509Certificate[], byte[]> verification = IqParser.verification(response);
            if (verification != null) {
                try {
                    Signature verifier = Signature.getInstance("sha256WithRSA");
                    verifier.initVerify(verification.first[0]);
                    verifier.update(identityKey.serialize());
                    if (verifier.verify(verification.second)) {
                        try {
                            mXmppConnectionService.getMemorizingTrustManager().getNonInteractive().checkClientTrusted(verification.first, "RSA");
                            String fingerprint = session.getFingerprint();
                            Log.d(Config.LOGTAG, "verified session with x.509 signature. fingerprint was: " + fingerprint);
                            setFingerprintTrust(fingerprint, FingerprintStatus.createActiveVerified(true));
                            axolotlStore.setFingerprintCertificate(fingerprint, verification.first[0]);
                            fetchStatusMap.put(address, FetchStatus.SUCCESS_VERIFIED);
                            Bundle information = CryptoHelper.extractCertificateInformation(verification.first[0]);
                            try {
                                final String cn = information.getString("subject_cn");
                                final Jid jid1 = Jid.of(address.getName());
                                Log.d(Config.LOGTAG, "setting common name for " + jid1 + " to " + cn);
                                account.getRoster().getContact(jid1).setCommonName(cn);
                            } catch (final IllegalArgumentException ignored) {
                                //ignored
                            }
                            finishBuildingSessionsFromPEP(address);
                            future.set(session);
                            return;
                        } catch (Exception e) {
                            Log.d(Config.LOGTAG, "could not verify certificate");
                        }
                    }
                } catch (Exception e) {
                    Log.d(Config.LOGTAG, "error during verification " + e.getMessage());
                }
            } else {
                Log.d(Config.LOGTAG, "no verification found");
            }
            fetchStatusMap.put(address, FetchStatus.SUCCESS);
            finishBuildingSessionsFromPEP(address);
            future.set(session);
        });
        return future;
    }

    private void finishBuildingSessionsFromPEP(final SignalProtocolAddress address) {
        SignalProtocolAddress ownAddress = new SignalProtocolAddress(account.getJid().asBareJid().toString(), 0);
        Map<Integer, FetchStatus> own = fetchStatusMap.getAll(ownAddress.getName());
        Map<Integer, FetchStatus> remote = fetchStatusMap.getAll(address.getName());
        if (!own.containsValue(FetchStatus.PENDING) && !remote.containsValue(FetchStatus.PENDING)) {
            mXmppConnectionService.keyStatusUpdated(completedFetchReport(own, remote));
        }
        if (Config.REMOVE_BROKEN_DEVICES) {
            Set<Integer> ownDeviceIds = new HashSet<>(getOwnDeviceIds());
            boolean publish = false;
            for (Map.Entry<Integer, FetchStatus> entry : own.entrySet()) {
                int id = entry.getKey();
                if (entry.getValue() == FetchStatus.ERROR && PREVIOUSLY_REMOVED_FROM_ANNOUNCEMENT.add(id) && ownDeviceIds.remove(id)) {
                    publish = true;
                    Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": error fetching own device with id " + id + ". removing from announcement");
                }
            }
            if (publish) {
                publishOwnDeviceId(ownDeviceIds);
            }
        }
    }

    static FetchStatus completedFetchReport(
            final Map<Integer, FetchStatus> own, final Map<Integer, FetchStatus> remote) {
        if (own.containsValue(FetchStatus.PENDING) || remote.containsValue(FetchStatus.PENDING)) {
            return null;
        }
        if (own.containsValue(FetchStatus.ERROR) || remote.containsValue(FetchStatus.ERROR)) {
            return FetchStatus.ERROR;
        }
        if (own.containsValue(FetchStatus.TIMEOUT) || remote.containsValue(FetchStatus.TIMEOUT)) {
            return FetchStatus.TIMEOUT;
        }
        if (own.isEmpty() && remote.isEmpty()) {
            return null;
        }
        if (own.values().stream().allMatch(status -> status == FetchStatus.SUCCESS_VERIFIED)
                && remote.values().stream().allMatch(status -> status == FetchStatus.SUCCESS_VERIFIED)) {
            return FetchStatus.SUCCESS_VERIFIED;
        }
        if (own.values().stream().allMatch(status -> status == FetchStatus.SUCCESS_TRUSTED)
                && remote.values().stream().allMatch(status -> status == FetchStatus.SUCCESS_TRUSTED)) {
            return FetchStatus.SUCCESS_TRUSTED;
        }
        return FetchStatus.SUCCESS;
    }

    static List<OnDeviceIdsFetched> claimDeviceIdsCallbacks(
            final Map<Jid, List<OnDeviceIdsFetched>> pending,
            final Jid jid,
            final List<OnDeviceIdsFetched> requestCallbacks) {
        synchronized (pending) {
            return pending.get(jid) == requestCallbacks ? pending.remove(jid) : null;
        }
    }

    public boolean hasEmptyDeviceList(Jid jid) {
        return !hasAny(jid) && (!deviceIds.containsKey(jid) || deviceIds.get(jid).isEmpty());
    }

    public void fetchDeviceIds(final Jid jid) {
        fetchDeviceIds(jid, null);
    }

    private void fetchDeviceIds(final Jid jid, OnDeviceIdsFetched callback) {
        uiTrust.beginMutation();
        try {

        final Iq packet;
        final List<OnDeviceIdsFetched> requestCallbacks;
        synchronized (this.fetchDeviceIdsMap) {
            List<OnDeviceIdsFetched> callbacks = this.fetchDeviceIdsMap.get(jid);
            if (callbacks != null) {
                if (callback != null) {
                    callbacks.add(callback);
                }
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": fetching device ids for " + jid + " already running. adding callback");
                packet = null;
                requestCallbacks = null;
            } else {
                callbacks = new ArrayList<>();
                if (callback != null) {
                    callbacks.add(callback);
                }
                this.fetchDeviceIdsMap.put(jid, callbacks);
                requestCallbacks = callbacks;
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": fetching device ids for " + jid);
                packet = mXmppConnectionService.getIqGenerator().retrieveDeviceIds(jid);
            }
        }
        if (packet != null) {
            mXmppConnectionService.sendIqPacket(account, packet, response -> executor.execute(() -> {
                uiTrust.beginMutation();
                try {
                // Claim this IQ before registration or listeners can reenter fetchDeviceIds.
                final List<OnDeviceIdsFetched> callbacks =
                        claimDeviceIdsCallbacks(fetchDeviceIdsMap, jid, requestCallbacks);
                if (callbacks == null) {
                    return;
                }
                Set<Integer> ids = null;
                FetchStatus report = response.getType() == Iq.Type.TIMEOUT
                        ? FetchStatus.TIMEOUT : FetchStatus.ERROR;
                try {
                    if (response.getType() == Iq.Type.RESULT) {
                        final Element item = IqParser.getItem(response);
                        if (item == null || item.findChild("list", PEP_PREFIX) == null) {
                            throw new IllegalArgumentException("invalid OMEMO device-list result");
                        }
                        ids = IqParser.deviceIds(item);
                        registerDevices(jid, ids, false);
                        fetchDeviceListStatus.put(jid, true);
                        report = FetchStatus.SUCCESS;
                    } else if (report == FetchStatus.TIMEOUT) {
                        fetchDeviceListStatus.remove(jid);
                    } else {
                        fetchDeviceListStatus.put(jid, false);
                    }
                } catch (RuntimeException e) {
                    Log.e(Config.LOGTAG, getLogprefix(account) + "failed to process device list", e);
                    ids = null;
                    report = FetchStatus.ERROR;
                    fetchDeviceListStatus.put(jid, false);
                }
                // Subscribers start their bundle fetches before the terminal UI notification.
                for (OnDeviceIdsFetched c : callbacks) {
                    try {
                        c.fetched(jid, ids);
                    } catch (RuntimeException e) {
                        Log.e(Config.LOGTAG, getLogprefix(account) + "device-list callback failed", e);
                    }
                }
                mXmppConnectionService.keyStatusUpdated(report);
                } finally { uiTrust.endMutation(); }
            }), OMEMO_IQ_TIMEOUT_SECONDS);
        }

        } finally { uiTrust.endMutation(); }
    }

    private void fetchDeviceIds(List<Jid> jids, final OnMultipleDeviceIdFetched callback) {
        final ArrayList<Jid> unfinishedJids = new ArrayList<>(jids);
        synchronized (unfinishedJids) {
            for (Jid jid : unfinishedJids) {
                fetchDeviceIds(jid, (j, deviceIds) -> {
                    synchronized (unfinishedJids) {
                        unfinishedJids.remove(j);
                        if (unfinishedJids.size() == 0 && callback != null) {
                            callback.fetched();
                        }
                    }
                });
            }
        }
    }

    private ListenableFuture<XmppAxolotlSession> buildSessionFromPEP(final SignalProtocolAddress address) {
        return buildSessionFromPEP(address, null);
    }

    private ListenableFuture<XmppAxolotlSession> buildSessionFromPEP(final SignalProtocolAddress address, OnSessionBuildFromPep callback) {
        final SettableFuture<XmppAxolotlSession> sessionSettableFuture = SettableFuture.create();
        Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Building new session for " + address.toString());
        if (address.equals(getOwnAxolotlAddress())) {
            throw new AssertionError("We should NEVER build a session with ourselves. What happened here?!");
        }
        final Jid jid = Jid.of(address.getName());
        final boolean oneOfOurs = jid.asBareJid().equals(account.getJid().asBareJid());
        final Iq bundlesPacket = mXmppConnectionService.getIqGenerator().retrieveBundlesForDevice(jid, address.getDeviceId());
        mXmppConnectionService.sendIqPacket(account, bundlesPacket, packet -> executor.execute(() -> {
            if (packet.getType() == Iq.Type.TIMEOUT) {
                fetchStatusMap.put(address, FetchStatus.TIMEOUT);
                finishBuildingSessionsFromPEP(address);
                if (callback != null) {
                    callback.onSessionBuildFailed();
                }
                sessionSettableFuture.setException(new CryptoFailedException("Unable to build session. Timeout"));
            } else if (packet.getType() == Iq.Type.RESULT) {
                Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Received preKey IQ packet, processing...");
                final List<PreKeyBundle> preKeyBundleList = IqParser.preKeys(packet);
                final PreKeyBundle bundle = IqParser.bundle(packet);
                if (preKeyBundleList.isEmpty() || bundle == null) {
                    Log.e(Config.LOGTAG, AxolotlService.getLogprefix(account) + "preKey IQ packet invalid: " + packet);
                    fetchStatusMap.put(address, FetchStatus.ERROR);
                    finishBuildingSessionsFromPEP(address);
                    if (callback != null) {
                        callback.onSessionBuildFailed();
                    }
                    sessionSettableFuture.setException(new CryptoFailedException("Unable to build session. IQ Packet Invalid"));
                    return;
                }
                Random random = new Random();
                final PreKeyBundle preKey = preKeyBundleList.get(random.nextInt(preKeyBundleList.size()));
                if (preKey == null) {
                    //should never happen
                    fetchStatusMap.put(address, FetchStatus.ERROR);
                    finishBuildingSessionsFromPEP(address);
                    if (callback != null) {
                        callback.onSessionBuildFailed();
                    }
                    sessionSettableFuture.setException(new CryptoFailedException("Unable to build session. No suitable PreKey found"));
                    return;
                }

                final PreKeyBundle preKeyBundle = new PreKeyBundle(0, address.getDeviceId(),
                        preKey.getPreKeyId(), preKey.getPreKey(),
                        bundle.getSignedPreKeyId(), bundle.getSignedPreKey(),
                        bundle.getSignedPreKeySignature(), bundle.getIdentityKey());

                try {
                    SessionBuilder builder = new SessionBuilder(axolotlStore, address);
                    try {
                        builder.process(preKeyBundle);
                    } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
                        // Local storage failure is not a broken remote device. Permit a later fetch.
                        Log.w(Config.LOGTAG, unavailable.getMessage());
                        fetchStatusMap.put(address, FetchStatus.TIMEOUT);
                        sessionSettableFuture.setException(unavailable);
                        finishBuildingSessionsFromPEP(address);
                        if (callback != null) callback.onSessionBuildFailed();
                        return;
                    }
                    XmppAxolotlSession session = new XmppAxolotlSession(account, axolotlStore, address, bundle.getIdentityKey());
                    sessions.put(address, session);
                    if (Config.X509_VERIFICATION) {
                        sessionSettableFuture.setFuture(verifySessionWithPEP(session)); //TODO; maybe inject callback in here too
                    } else {
                        FingerprintStatus status = getFingerprintTrust(CryptoHelper.bytesToHex(bundle.getIdentityKey().getPublicKey().serialize()));
                        FetchStatus fetchStatus;
                        if (status != null && status.isVerified()) {
                            fetchStatus = FetchStatus.SUCCESS_VERIFIED;
                        } else if (status != null && status.isTrusted()) {
                            fetchStatus = FetchStatus.SUCCESS_TRUSTED;
                        } else {
                            fetchStatus = FetchStatus.SUCCESS;
                        }
                        fetchStatusMap.put(address, fetchStatus);
                        finishBuildingSessionsFromPEP(address);
                        if (callback != null) {
                            callback.onSessionBuildSuccessful();
                        }
                        sessionSettableFuture.set(session);
                    }
                } catch (UntrustedIdentityException | InvalidKeyException e) {
                    Log.e(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Error building session for " + address + ": "
                            + e.getClass().getName() + ", " + e.getMessage());
                    fetchStatusMap.put(address, FetchStatus.ERROR);
                    finishBuildingSessionsFromPEP(address);
                    if (oneOfOurs && cleanedOwnDeviceIds.add(address.getDeviceId())) {
                        removeFromDeviceAnnouncement(address.getDeviceId());
                    }
                    if (callback != null) {
                        callback.onSessionBuildFailed();
                    }
                    sessionSettableFuture.setException(new CryptoFailedException(e));
                }
            } else {
                fetchStatusMap.put(address, FetchStatus.ERROR);
                Element error = packet.findChild("error");
                boolean itemNotFound = error != null && error.hasChild("item-not-found");
                Log.d(Config.LOGTAG, getLogprefix(account) + "Error received while building session:" + packet.findChild("error"));
                finishBuildingSessionsFromPEP(address);
                if (oneOfOurs && itemNotFound && cleanedOwnDeviceIds.add(address.getDeviceId())) {
                    removeFromDeviceAnnouncement(address.getDeviceId());
                }
                if (callback != null) {
                    callback.onSessionBuildFailed();
                }
                sessionSettableFuture.setException(new CryptoFailedException("Unable to build session. IQ Packet Error"));
            }
        }), OMEMO_IQ_TIMEOUT_SECONDS);
        return sessionSettableFuture;
    }

    private void removeFromDeviceAnnouncement(Integer id) {
        HashSet<Integer> temp = new HashSet<>(getOwnDeviceIds());
        if (temp.remove(id)) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + " remove own device id " + id + " from announcement. devices left:" + temp);
            publishOwnDeviceId(temp);
        }
    }

    public Set<SignalProtocolAddress> findDevicesWithoutSession(final Conversation conversation) {
        Set<SignalProtocolAddress> addresses = new HashSet<>();
        for (Jid jid : getCryptoTargets(conversation)) {
            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Finding devices without session for " + jid);
            final Set<Integer> ids = deviceIds.get(jid);
            if (ids != null && !ids.isEmpty()) {
                for (Integer foreignId : ids) {
                    SignalProtocolAddress address = new SignalProtocolAddress(jid.toString(), foreignId);
                    if (sessions.get(address) == null) {
                        IdentityKey identityKey = axolotlStore.loadSession(address).getSessionState().getRemoteIdentityKey();
                        if (identityKey != null) {
                            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Already have session for " + address.toString() + ", adding to cache...");
                            XmppAxolotlSession session = new XmppAxolotlSession(account, axolotlStore, address, identityKey);
                            sessions.put(address, session);
                        } else {
                            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Found device " + jid + ":" + foreignId);
                            if (fetchStatusMap.get(address) != FetchStatus.ERROR) {
                                addresses.add(address);
                            } else {
                                Log.d(Config.LOGTAG, getLogprefix(account) + "skipping over " + address + " because it's broken");
                            }
                        }
                    }
                }
            } else {
                mXmppConnectionService.keyStatusUpdated(FetchStatus.ERROR);
                Log.w(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Have no target devices in PEP!");
            }
        }
        Set<Integer> ownIds = this.deviceIds.get(account.getJid().asBareJid());
        for (Integer ownId : (ownIds != null ? ownIds : new HashSet<Integer>())) {
            SignalProtocolAddress address = new SignalProtocolAddress(account.getJid().asBareJid().toString(), ownId);
            if (sessions.get(address) == null) {
                IdentityKey identityKey = axolotlStore.loadSession(address).getSessionState().getRemoteIdentityKey();
                if (identityKey != null) {
                    Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Already have session for " + address.toString() + ", adding to cache...");
                    XmppAxolotlSession session = new XmppAxolotlSession(account, axolotlStore, address, identityKey);
                    sessions.put(address, session);
                } else {
                    Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Found device " + account.getJid().asBareJid() + ":" + ownId);
                    if (fetchStatusMap.get(address) != FetchStatus.ERROR) {
                        addresses.add(address);
                    } else {
                        Log.d(Config.LOGTAG, getLogprefix(account) + "skipping over " + address + " because it's broken");
                    }
                }
            }
        }

        return addresses;
    }



    public boolean createSessionsIfNeeded(final Conversation conversation) {
        final List<Jid> jidsWithEmptyDeviceList = getCryptoTargets(conversation);
        for (Iterator<Jid> iterator = jidsWithEmptyDeviceList.iterator(); iterator.hasNext(); ) {
            final Jid jid = iterator.next();
            if (!hasEmptyDeviceList(jid)) {
                iterator.remove();
            }
        }
        Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": createSessionsIfNeeded() - jids with empty device list: " + jidsWithEmptyDeviceList);
        if (jidsWithEmptyDeviceList.size() > 0) {
            fetchDeviceIds(jidsWithEmptyDeviceList, () -> createSessionsIfNeededActual(conversation));
            return true;
        } else {
            return createSessionsIfNeededActual(conversation);
        }
    }

    private boolean createSessionsIfNeededActual(final Conversation conversation) {
        Log.i(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Creating axolotl sessions if needed...");
        boolean newSessions = false;
        final Set<SignalProtocolAddress> addresses;
        try {
            addresses = findDevicesWithoutSession(conversation);
        } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
            Log.w(Config.LOGTAG, unavailable.getMessage());
            mXmppConnectionService.keyStatusUpdated(FetchStatus.ERROR);
            return true; // Not ready; do not treat unavailable sessions as absent.
        }
        for (SignalProtocolAddress address : addresses) {
            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Processing device: " + address.toString());
            FetchStatus status = fetchStatusMap.get(address);
            if (status == null || status == FetchStatus.TIMEOUT) {
                fetchStatusMap.put(address, FetchStatus.PENDING);
                this.buildSessionFromPEP(address);
                newSessions = true;
            } else if (status == FetchStatus.PENDING) {
                newSessions = true;
            } else {
                Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Already fetching bundle for " + address.toString());
            }
        }

        return newSessions;
    }

    public boolean trustedSessionVerified(final Conversation conversation) {
        final Set<XmppAxolotlSession> sessions = new HashSet<>();
        sessions.addAll(findSessionsForConversation(conversation));
        sessions.addAll(findOwnSessions());
        boolean verified = false;
        for (XmppAxolotlSession session : sessions) {
            if (session.getTrust().isTrustedAndActive()) {
                if (session.getTrust().getTrust() == FingerprintStatus.Trust.VERIFIED_X509) {
                    verified = true;
                } else {
                    return false;
                }
            }
        }
        return verified;
    }

    public boolean hasPendingKeyFetches(List<Jid> jids) {
        SignalProtocolAddress ownAddress = new SignalProtocolAddress(account.getJid().asBareJid().toString(), 0);
        if (fetchStatusMap.getAll(ownAddress.getName()).containsValue(FetchStatus.PENDING)) {
            return true;
        }
        synchronized (this.fetchDeviceIdsMap) {
            for (Jid jid : jids) {
                SignalProtocolAddress foreignAddress = new SignalProtocolAddress(jid.asBareJid().toString(), 0);
                if (fetchStatusMap.getAll(foreignAddress.getName()).containsValue(FetchStatus.PENDING) || this.fetchDeviceIdsMap.containsKey(jid)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private boolean buildHeader(XmppAxolotlMessage axolotlMessage, Conversation c) {
        Set<XmppAxolotlSession> remoteSessions = findSessionsForConversation(c);
        final boolean acceptEmpty = (c.getMode() == Conversation.MODE_MULTI && c.getMucOptions().getUserCount() == 0) || c.getContact().isSelf();
        Collection<XmppAxolotlSession> ownSessions = findOwnSessions();
        if (remoteSessions.isEmpty() && !acceptEmpty) {
            return false;
        }
        boolean hasRemoteRecipient = false;
        for (XmppAxolotlSession session : remoteSessions) {
            if (mayEncryptToRemoteSession(session) && axolotlMessage.addDevice(session)) {
                hasRemoteRecipient = true;
            }
        }
        if (!hasRemoteRecipient && !acceptEmpty) {
            Log.w(
                    Config.LOGTAG,
                    getLogprefix(account)
                            + "strict trust policy: no verified/trusted remote recipient available");
            return false;
        }
        for (XmppAxolotlSession session : ownSessions) {
            axolotlMessage.addDevice(session);
        }

        return true;
    }

    //this is being used for private muc messages only
    private boolean buildHeader(XmppAxolotlMessage axolotlMessage, Jid jid) {
        if (jid == null) {
            return false;
        }
        final String name = getAddressForJid(jid).getName();
        enforceVerifiedContactPolicy(name);
        final HashSet<XmppAxolotlSession> remoteSessions =
                new HashSet<>(this.sessions.getAll(name).values());
        if (remoteSessions.isEmpty()) {
            return false;
        }
        boolean hasRemoteRecipient = false;
        for (XmppAxolotlSession session : remoteSessions) {
            if (mayEncryptToRemoteSession(session) && axolotlMessage.addDevice(session)) {
                hasRemoteRecipient = true;
            }
        }
        if (!hasRemoteRecipient) {
            return false;
        }
        for (XmppAxolotlSession session : findOwnSessions()) {
            axolotlMessage.addDevice(session);
        }
        return true;
    }

    @Nullable
    public XmppAxolotlMessage encrypt(Message message) {
        final XmppAxolotlMessage axolotlMessage = new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
        final String content;
        if (message.hasFileOnRemoteHost()) {
            content = message.getFileParams().url;
        } else {
            content = message.getBody();
        }
        try {
            axolotlMessage.encrypt(content);
        } catch (CryptoFailedException e) {
            Log.w(Config.LOGTAG, getLogprefix(account) + "Failed to encrypt message: " + e.getMessage());
            return null;
        }

        final boolean success;
        if (message.isPrivateMessage()) {
            success = buildHeader(axolotlMessage, message.getTrueCounterpart());
        } else {
            success = buildHeader(axolotlMessage, (Conversation) message.getConversation());
        }
        return success ? axolotlMessage : null;
    }

    public void preparePayloadMessage(final Message message, final boolean delay) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final XmppAxolotlMessage axolotlMessage;
                try {
                    axolotlMessage = encrypt(message);
                } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
                    Log.w(Config.LOGTAG, unavailable.getMessage());
                    mXmppConnectionService.markMessage(message, Message.STATUS_SEND_FAILED);
                    return;
                }
                if (axolotlMessage == null) {
                    mXmppConnectionService.markMessage(message, Message.STATUS_SEND_FAILED);
                    //mXmppConnectionService.updateConversationUi();
                } else {
                    Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Generated message, caching: " + message.getUuid());
                    messageCache.put(message.getUuid(), axolotlMessage);
                    mXmppConnectionService.resendMessage(message, delay);
                }
            }
        });
    }

    private OmemoVerifiedIceUdpTransportInfo encrypt(final IceUdpTransportInfo element, final XmppAxolotlSession session) throws CryptoFailedException {
        final OmemoVerifiedIceUdpTransportInfo transportInfo = new OmemoVerifiedIceUdpTransportInfo();
        transportInfo.setAttributes(element.getAttributes());
        for (final Element child : element.getChildren()) {
            if ("fingerprint".equals(child.getName()) && Namespace.JINGLE_APPS_DTLS.equals(child.getNamespace())) {
                final Element fingerprint = new Element("fingerprint", Namespace.OMEMO_DTLS_SRTP_VERIFICATION);
                fingerprint.setAttribute("setup", child.getAttribute("setup"));
                fingerprint.setAttribute("hash", child.getAttribute("hash"));
                final XmppAxolotlMessage axolotlMessage = new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
                final String content = child.getContent();
                axolotlMessage.encrypt(content);
                axolotlMessage.addDevice(session, true);
                fingerprint.addChild(axolotlMessage.toElement());
                transportInfo.addChild(fingerprint);
            } else {
                transportInfo.addChild(child);
            }
        }
        return transportInfo;
    }


    public ListenableFuture<OmemoVerifiedPayload<OmemoVerifiedRtpContentMap>> encrypt(final RtpContentMap rtpContentMap, final Jid jid, final int deviceId) {
        return Futures.transformAsync(
                getSession(jid, deviceId),
                session -> encrypt(rtpContentMap, session),
                MoreExecutors.directExecutor()
        );
    }

    private ListenableFuture<OmemoVerifiedPayload<OmemoVerifiedRtpContentMap>> encrypt(final RtpContentMap rtpContentMap, final XmppAxolotlSession session) {
        if (Config.REQUIRE_RTP_VERIFICATION) {
            requireVerification(session);
        }
        final ImmutableMap.Builder<String, DescriptionTransport<RtpDescription,IceUdpTransportInfo>> descriptionTransportBuilder = new ImmutableMap.Builder<>();
        final OmemoVerification omemoVerification = new OmemoVerification();
        omemoVerification.setDeviceId(session.getRemoteAddress().getDeviceId());
        omemoVerification.setSessionFingerprint(session.getFingerprint());
        for (final Map.Entry<String, DescriptionTransport<RtpDescription,IceUdpTransportInfo>> content : rtpContentMap.contents.entrySet()) {
            final DescriptionTransport<RtpDescription,IceUdpTransportInfo> descriptionTransport = content.getValue();
            final OmemoVerifiedIceUdpTransportInfo encryptedTransportInfo;
            try {
                encryptedTransportInfo = encrypt(descriptionTransport.transport, session);
            } catch (final CryptoFailedException | eu.siacs.conversations.storage.secure.OmemoSessionVaultException e) {
                return Futures.immediateFailedFuture(e);
            }
            descriptionTransportBuilder.put(
                    content.getKey(),
                    new DescriptionTransport<>(descriptionTransport.senders, descriptionTransport.description, encryptedTransportInfo)
            );
        }
        return Futures.immediateFuture(
                new OmemoVerifiedPayload<>(
                        omemoVerification,
                        new OmemoVerifiedRtpContentMap(rtpContentMap.group, descriptionTransportBuilder.build())
                ));
    }

    private ListenableFuture<XmppAxolotlSession> getSession(final Jid jid, final int deviceId) {
        final SignalProtocolAddress address = new SignalProtocolAddress(jid.asBareJid().toString(), deviceId);
        final XmppAxolotlSession session = sessions.get(address);
        if (session == null) {
            return buildSessionFromPEP(address);
        }
        return Futures.immediateFuture(session);
    }

    public ListenableFuture<OmemoVerifiedPayload<RtpContentMap>> decrypt(OmemoVerifiedRtpContentMap omemoVerifiedRtpContentMap, final Jid from) {
        final ImmutableMap.Builder<String, DescriptionTransport<RtpDescription,IceUdpTransportInfo>> descriptionTransportBuilder = new ImmutableMap.Builder<>();
        final OmemoVerification omemoVerification = new OmemoVerification();
        final ImmutableList.Builder<ListenableFuture<XmppAxolotlSession>> pepVerificationFutures = new ImmutableList.Builder<>();
        for (final Map.Entry<String, DescriptionTransport<RtpDescription,IceUdpTransportInfo>> content : omemoVerifiedRtpContentMap.contents.entrySet()) {
            final DescriptionTransport<RtpDescription,IceUdpTransportInfo> descriptionTransport = content.getValue();
            final OmemoVerifiedPayload<IceUdpTransportInfo> decryptedTransport;
            try {
                decryptedTransport = decrypt((OmemoVerifiedIceUdpTransportInfo) descriptionTransport.transport, from, pepVerificationFutures);
            } catch (CryptoFailedException | eu.siacs.conversations.storage.secure.OmemoSessionVaultException e) {
                return Futures.immediateFailedFuture(e);
            }
            omemoVerification.setOrEnsureEqual(decryptedTransport);
            descriptionTransportBuilder.put(
                    content.getKey(),
                    new DescriptionTransport<>(descriptionTransport.senders, descriptionTransport.description, decryptedTransport.payload)
            );
        }
        processPostponed();
        final ImmutableList<ListenableFuture<XmppAxolotlSession>> sessionFutures = pepVerificationFutures.build();
        return Futures.transform(
                Futures.allAsList(sessionFutures),
                sessions -> {
                    if (Config.REQUIRE_RTP_VERIFICATION) {
                        for (XmppAxolotlSession session : sessions) {
                            requireVerification(session);
                        }
                    }
                    return new OmemoVerifiedPayload<>(
                            omemoVerification,
                            new RtpContentMap(omemoVerifiedRtpContentMap.group, descriptionTransportBuilder.build())
                    );

                },
                MoreExecutors.directExecutor()
        );
    }

    private OmemoVerifiedPayload<IceUdpTransportInfo> decrypt(final OmemoVerifiedIceUdpTransportInfo verifiedIceUdpTransportInfo, final Jid from, ImmutableList.Builder<ListenableFuture<XmppAxolotlSession>> pepVerificationFutures) throws CryptoFailedException {
        final IceUdpTransportInfo transportInfo = new IceUdpTransportInfo();
        transportInfo.setAttributes(verifiedIceUdpTransportInfo.getAttributes());
        final OmemoVerification omemoVerification = new OmemoVerification();
        for (final Element child : verifiedIceUdpTransportInfo.getChildren()) {
            if ("fingerprint".equals(child.getName()) && Namespace.OMEMO_DTLS_SRTP_VERIFICATION.equals(child.getNamespace())) {
                final Element fingerprint = new Element("fingerprint", Namespace.JINGLE_APPS_DTLS);
                fingerprint.setAttribute("setup", child.getAttribute("setup"));
                fingerprint.setAttribute("hash", child.getAttribute("hash"));
                final Element encrypted = child.findChildEnsureSingle(XmppAxolotlMessage.CONTAINERTAG, AxolotlService.PEP_PREFIX);
                final XmppAxolotlMessage xmppAxolotlMessage = XmppAxolotlMessage.fromElement(encrypted, from.asBareJid());
                final XmppAxolotlSession session = getReceivingSession(xmppAxolotlMessage);
                final XmppAxolotlMessage.XmppAxolotlPlaintextMessage plaintext = xmppAxolotlMessage.decrypt(session, getOwnDeviceId());
                final Integer preKeyId = session.getPreKeyIdAndReset();
                if (preKeyId != null) {
                    postponedSessions.add(session);
                }
                if (session.isFresh()) {
                    pepVerificationFutures.add(putFreshSession(session));
                } else if (Config.REQUIRE_RTP_VERIFICATION) {
                    pepVerificationFutures.add(Futures.immediateFuture(session));
                }
                fingerprint.setContent(plaintext.getPlaintext());
                omemoVerification.setDeviceId(session.getRemoteAddress().getDeviceId());
                omemoVerification.setSessionFingerprint(plaintext.getFingerprint());
                transportInfo.addChild(fingerprint);
            } else {
                transportInfo.addChild(child);
            }
        }
        return new OmemoVerifiedPayload<>(omemoVerification, transportInfo);
    }

    private static void requireVerification(final XmppAxolotlSession session) {
        if (session.getTrust().isVerified()) {
            return;
        }
        throw new NotVerifiedException(String.format(
                "session with %s was not verified",
                session.getFingerprint()
        ));
    }

    public ListenableFuture<XmppAxolotlMessage> prepareKeyTransportMessage(final Conversation conversation) {
        return Futures.submit(()->{
            final XmppAxolotlMessage axolotlMessage = new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
            if (buildHeader(axolotlMessage, conversation)) {
                return axolotlMessage;
            } else {
                throw new IllegalStateException("No session to decrypt to");
            }
        },executor);
    }

    public XmppAxolotlMessage fetchAxolotlMessageFromCache(Message message) {
        XmppAxolotlMessage axolotlMessage = messageCache.get(message.getUuid());
        if (axolotlMessage != null) {
            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Cache hit: " + message.getUuid());
            messageCache.remove(message.getUuid());
        } else {
            Log.d(Config.LOGTAG, AxolotlService.getLogprefix(account) + "Cache miss: " + message.getUuid());
        }
        return axolotlMessage;
    }

    private XmppAxolotlSession recreateUncachedSession(SignalProtocolAddress address) {
        IdentityKey identityKey = axolotlStore.loadSession(address).getSessionState().getRemoteIdentityKey();
        return (identityKey != null)
                ? new XmppAxolotlSession(account, axolotlStore, address, identityKey)
                : null;
    }

    private XmppAxolotlSession getReceivingSession(XmppAxolotlMessage message) {
        SignalProtocolAddress senderAddress = new SignalProtocolAddress(message.getFrom().toString(), message.getSenderDeviceId());
        return getReceivingSession(senderAddress);

    }

    private XmppAxolotlSession getReceivingSession(SignalProtocolAddress senderAddress) {
        XmppAxolotlSession session = sessions.get(senderAddress);
        if (session == null) {
            session = recreateUncachedSession(senderAddress);
            if (session == null) {
                session = new XmppAxolotlSession(account, axolotlStore, senderAddress);
            }
        }
        return session;
    }

    public XmppAxolotlMessage.XmppAxolotlPlaintextMessage processReceivingPayloadMessage(XmppAxolotlMessage message, boolean postponePreKeyMessageHandling) throws NotEncryptedForThisDeviceException, BrokenSessionException, OutdatedSenderException {
        XmppAxolotlMessage.XmppAxolotlPlaintextMessage plaintextMessage = null;

        XmppAxolotlSession session = getReceivingSession(message);
        int ownDeviceId = getOwnDeviceId();
        try {
            plaintextMessage = message.decrypt(session, ownDeviceId);
            Integer preKeyId = session.getPreKeyIdAndReset();
            if (preKeyId != null) {
                postPreKeyMessageHandling(session, postponePreKeyMessageHandling);
            }
        } catch (NotEncryptedForThisDeviceException e) {
            if (account.getJid().asBareJid().equals(message.getFrom().asBareJid()) && message.getSenderDeviceId() == ownDeviceId) {
                Log.w(Config.LOGTAG, getLogprefix(account) + "Reflected omemo message received");
            } else {
                throw e;
            }
        } catch (final BrokenSessionException e) {
            throw e;
        } catch (final OutdatedSenderException e) {
            Log.e(Config.LOGTAG, account.getJid().asBareJid() + ": " + e.getMessage());
            throw e;
        } catch (CryptoFailedException e) {
            Log.w(Config.LOGTAG, getLogprefix(account) + "Failed to decrypt message from " + message.getFrom(), e);
        }

        if (session.isFresh() && plaintextMessage != null) {
            putFreshSession(session);
        }

        return plaintextMessage;
    }

    public void reportBrokenSessionException(BrokenSessionException e, boolean postpone) {
        Log.e(Config.LOGTAG, account.getJid().asBareJid() + ": broken session with " + e.getSignalProtocolAddress().toString() + " detected", e);
        if (postpone) {
            postponedHealing.add(e.getSignalProtocolAddress());
        } else {
            notifyRequiresHealing(e.getSignalProtocolAddress());
        }
    }

    private void notifyRequiresHealing(final SignalProtocolAddress signalProtocolAddress) {
        if (healingAttempts.add(signalProtocolAddress)) {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": attempt to heal " + signalProtocolAddress);
            buildSessionFromPEP(signalProtocolAddress, new OnSessionBuildFromPep() {
                @Override
                public void onSessionBuildSuccessful() {
                    Log.d(Config.LOGTAG, "successfully build new session from pep after detecting broken session");
                    completeSession(getReceivingSession(signalProtocolAddress));
                }

                @Override
                public void onSessionBuildFailed() {
                    Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": unable to build new session from pep after detecting broken session");
                }
            });
        } else {
            Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": do not attempt to heal " + signalProtocolAddress + " again");
        }
    }

    private void postPreKeyMessageHandling(final XmppAxolotlSession session, final boolean postpone) {
        if (postpone) {
            postponedSessions.add(session);
        } else {
            if (axolotlStore.flushPreKeys()) {
                publishBundlesIfNeeded(false, false);
            } else {
                Log.d(Config.LOGTAG, account.getJid().asBareJid() + ": nothing to flush. Not republishing key");
            }
            if (trustedOrPreviouslyResponded(session) && Config.AUTOMATICALLY_COMPLETE_SESSIONS) {
                completeSession(session);
            }
        }
    }

    public void processPostponed() {
        if (postponedSessions.size() > 0) {
            if (axolotlStore.flushPreKeys()) {
                publishBundlesIfNeeded(false, false);
            }
        }
        final Iterator<XmppAxolotlSession> iterator = postponedSessions.iterator();
        while (iterator.hasNext()) {
            final XmppAxolotlSession session = iterator.next();
            if (trustedOrPreviouslyResponded(session) && Config.AUTOMATICALLY_COMPLETE_SESSIONS) {
                completeSession(session);
            }
            iterator.remove();
        }
        final Iterator<SignalProtocolAddress> postponedHealingAttemptsIterator = postponedHealing.iterator();
        while (postponedHealingAttemptsIterator.hasNext()) {
            notifyRequiresHealing(postponedHealingAttemptsIterator.next());
            postponedHealingAttemptsIterator.remove();
        }
    }

    private boolean trustedOrPreviouslyResponded(XmppAxolotlSession session) {
        try {
            return trustedOrPreviouslyResponded(Jid.of(session.getRemoteAddress().getName()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public boolean trustedOrPreviouslyResponded(Jid jid) {
        final Contact contact = account.getRoster().getContact(jid);
        if (contact.showInRoster() || contact.isSelf()) {
            return true;
        }

        Conversation conversation = mXmppConnectionService.find(account, jid, null);
        if (conversation != null && conversation.sentMessagesCount() > 0) {
            return true;
        }

        conversation = mXmppConnectionService.find(account, jid, jid);
        if (conversation != null && conversation.sentMessagesCount() > 0) {
            return true;
        }

        return false;
    }

    private void completeSession(XmppAxolotlSession session) {
        final XmppAxolotlMessage axolotlMessage = new XmppAxolotlMessage(account.getJid().asBareJid(), getOwnDeviceId());
        try {
            if (!axolotlMessage.addDevice(session, true)) return;
        } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
            Log.w(Config.LOGTAG, unavailable.getMessage());
            return;
        }
        try {
            final Jid jid = Jid.of(session.getRemoteAddress().getName());
            final var packet = mXmppConnectionService.getMessageGenerator().generateKeyTransportMessage(jid, axolotlMessage);
            mXmppConnectionService.sendMessagePacket(account, packet);
        } catch (IllegalArgumentException e) {
            throw new Error("Remote addresses are created from jid and should convert back to jid", e);
        }
    }

    public XmppAxolotlMessage.XmppAxolotlKeyTransportMessage processReceivingKeyTransportMessage(XmppAxolotlMessage message, final boolean postponePreKeyMessageHandling) {
        final XmppAxolotlMessage.XmppAxolotlKeyTransportMessage keyTransportMessage;
        final XmppAxolotlSession session = getReceivingSession(message);
        try {
            keyTransportMessage = message.getParameters(session, getOwnDeviceId());
            Integer preKeyId = session.getPreKeyIdAndReset();
            if (preKeyId != null) {
                postPreKeyMessageHandling(session, postponePreKeyMessageHandling);
            }
        } catch (CryptoFailedException e) {
            Log.d(Config.LOGTAG, "could not decrypt keyTransport message " + e.getMessage());
            return null;
        }

        if (session.isFresh() && keyTransportMessage != null) {
            putFreshSession(session);
        }

        return keyTransportMessage;
    }

    private ListenableFuture<XmppAxolotlSession> putFreshSession(XmppAxolotlSession session) {
        sessions.put(session);
        if (Config.X509_VERIFICATION) {
            if (session.getIdentityKey() != null) {
                return verifySessionWithPEP(session);
            } else {
                Log.e(Config.LOGTAG, account.getJid().asBareJid() + ": identity key was empty after reloading for x509 verification");
            }
        }
        return Futures.immediateFuture(session);
    }

    public enum FetchStatus {
        PENDING,
        SUCCESS,
        SUCCESS_VERIFIED,
        TIMEOUT,
        SUCCESS_TRUSTED,
        ERROR
    }

    public interface OnDeviceIdsFetched {
        void fetched(Jid jid, Set<Integer> deviceIds);
    }


    public interface OnMultipleDeviceIdFetched {
        void fetched();
    }

    interface OnSessionBuildFromPep {
        void onSessionBuildSuccessful();

        void onSessionBuildFailed();
    }

    private static class AxolotlAddressMap<T> {
        protected final Object MAP_LOCK = new Object();
        protected Map<String, Map<Integer, T>> map;
        private final OmemoTrustUiResolver uiTrust;

        public AxolotlAddressMap(OmemoTrustUiResolver uiTrust) {
            this.uiTrust = uiTrust;
            this.map = new HashMap<>();
        }

        public List<T> snapshotValues(String name) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(name);
                return devices == null ? new ArrayList<>() : new ArrayList<>(devices.values());
            }
        }

        public void put(SignalProtocolAddress address, T value) {
        uiTrust.beginMutation();
        try {

            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                if (devices == null) {
                    devices = new HashMap<>();
                    map.put(address.getName(), devices);
                }
                devices.put(address.getDeviceId(), value);
            }

        } finally { uiTrust.endMutation(); }
    }

        public T get(SignalProtocolAddress address) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                if (devices == null) {
                    return null;
                }
                return devices.get(address.getDeviceId());
            }
        }

        public Map<Integer, T> getAll(String name) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(name);
                if (devices == null) {
                    return new HashMap<>();
                }
                return devices;
            }
        }

        public T remove(final SignalProtocolAddress address) {
        uiTrust.beginMutation();
        try {

            synchronized (MAP_LOCK) {
                final Map<Integer, T> devices = map.get(address.getName());
                if (devices == null) {
                    return null;
                }
                final T removed = devices.remove(address.getDeviceId());
                if (devices.isEmpty()) {
                    map.remove(address.getName());
                }
                return removed;
            }

        } finally { uiTrust.endMutation(); }
    }

        public boolean hasAny(SignalProtocolAddress address) {
            synchronized (MAP_LOCK) {
                Map<Integer, T> devices = map.get(address.getName());
                return devices != null && !devices.isEmpty();
            }
        }

        public void clear() {
        uiTrust.beginMutation();
        try {

            synchronized (MAP_LOCK) { map.clear(); }

        } finally { uiTrust.endMutation(); }
    }

    }

    private static class SessionMap extends AxolotlAddressMap<XmppAxolotlSession> {
        private final XmppConnectionService xmppConnectionService;
        private final Account account;

        public SessionMap(XmppConnectionService service, SQLiteAxolotlStore store, Account account, OmemoTrustUiResolver uiTrust) {
            super(uiTrust);
            this.xmppConnectionService = service;
            this.account = account;
            this.fillMap(store);
        }

        public Set<Jid> findCounterpartsForSourceId(Integer sid) {
            Set<Jid> candidates = new HashSet<>();
            synchronized (MAP_LOCK) {
                for (Map.Entry<String, Map<Integer, XmppAxolotlSession>> entry : map.entrySet()) {
                    String key = entry.getKey();
                    if (entry.getValue().containsKey(sid)) {
                        candidates.add(Jid.of(key));
                    }
                }
            }
            return candidates;
        }

        private void putDevicesForJid(String bareJid, List<Integer> deviceIds, SQLiteAxolotlStore store) {
            for (Integer deviceId : deviceIds) {
                SignalProtocolAddress axolotlAddress = new SignalProtocolAddress(bareJid, deviceId);
                final IdentityKey identityKey;
                try {
                    identityKey = store.loadSession(axolotlAddress).getSessionState().getRemoteIdentityKey();
                } catch (eu.siacs.conversations.storage.secure.OmemoSessionVaultException unavailable) {
                    // Startup cache population is not permission to create/replace a session.
                    Log.w(Config.LOGTAG, unavailable.getMessage());
                    continue;
                }
                if (Config.X509_VERIFICATION) {
                    X509Certificate certificate = store.getFingerprintCertificate(CryptoHelper.bytesToHex(identityKey.getPublicKey().serialize()));
                    if (certificate != null) {
                        Bundle information = CryptoHelper.extractCertificateInformation(certificate);
                        try {
                            final String cn = information.getString("subject_cn");
                            final Jid jid = Jid.of(bareJid);
                            Log.d(Config.LOGTAG, "setting common name for " + jid + " to " + cn);
                            account.getRoster().getContact(jid).setCommonName(cn);
                        } catch (final IllegalArgumentException ignored) {
                            //ignored
                        }
                    }
                }
                this.put(axolotlAddress, new XmppAxolotlSession(account, store, axolotlAddress, identityKey));
            }
        }

        private void fillMap(SQLiteAxolotlStore store) {
            List<Integer> deviceIds = store.getSubDeviceSessions(account.getJid().asBareJid().toString());
            putDevicesForJid(account.getJid().asBareJid().toString(), deviceIds, store);
            for (String address : store.getKnownAddresses()) {
                deviceIds = store.getSubDeviceSessions(address);
                putDevicesForJid(address, deviceIds, store);
            }
        }

        @Override
        public void put(SignalProtocolAddress address, XmppAxolotlSession value) {
            super.put(address, value);
            value.setNotFresh();
        }

        public void put(XmppAxolotlSession session) {
            this.put(session.getRemoteAddress(), session);
        }
    }

    private static class FetchStatusMap extends AxolotlAddressMap<FetchStatus> {
        private final OmemoTrustUiResolver uiTrust;
        FetchStatusMap(OmemoTrustUiResolver uiTrust) { super(uiTrust); this.uiTrust = uiTrust; }

        public void clearErrorFor(Jid jid) {
        uiTrust.beginMutation();
        try {

            synchronized (MAP_LOCK) {
                Map<Integer, FetchStatus> devices = this.map.get(jid.asBareJid().toString());
                if (devices == null) {
                    return;
                }
                for (Map.Entry<Integer, FetchStatus> entry : devices.entrySet()) {
                    if (entry.getValue() == FetchStatus.ERROR) {
                        Log.d(Config.LOGTAG, "resetting error for " + jid.asBareJid() + "(" + entry.getKey() + ")");
                        entry.setValue(FetchStatus.TIMEOUT);
                    }
                }
            }

        } finally { uiTrust.endMutation(); }
    }
    }

    public static class OmemoVerifiedPayload<T> {
        private final int deviceId;
        private final String fingerprint;
        private final T payload;

        private OmemoVerifiedPayload(OmemoVerification omemoVerification, T payload) {
            this.deviceId = omemoVerification.getDeviceId();
            this.fingerprint = omemoVerification.getFingerprint();
            this.payload = payload;
        }

        public int getDeviceId() {
            return deviceId;
        }

        public String getFingerprint() {
            return fingerprint;
        }

        public T getPayload() {
            return payload;
        }
    }

    public static class NotVerifiedException extends SecurityException {

        public NotVerifiedException(String message) {
            super(message);
        }

    }
}
