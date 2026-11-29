package eu.siacs.conversations.services;

import android.app.BroadcastOptions;
import static eu.siacs.conversations.services.PushDeliveryDiagnostics.Event.*;
import static eu.siacs.conversations.services.PushDeliveryDiagnostics.Reason.*;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.receiver.SystemEventReceiver;
import androidx.core.content.ContextCompat;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.PushGatewayProtocol;
import eu.siacs.conversations.xmpp.WebPushCrypto;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;

/** Opt-in receiving side. Existing outbound UnifiedPushDistributor is separate. */
public final class PushManagementService {
    private static final String EMBEDDED = "embedded";
    private static final String EXTERNAL = "external";
    private static final String UP_REGISTER = "org.unifiedpush.android.distributor.REGISTER";
    private static final String UP_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER";
    private static final String EMBEDDED_RECEIVER =
            "eu.siacs.conversations.services.FossEmbeddedDistributor";
    private static final long IQ_TIMEOUT_SECONDS = 12;
    private final XmppConnectionService service;
    private final FossPushStore store;
    private final Map<String, String> inFlight = new HashMap<>();
    private static final class WakePing {
        final String generation, owner;
        final long version, deadline, connectionGeneration, lastPacketReceived;
        final eu.siacs.conversations.xmpp.XmppConnection connection;
        boolean recoveryQueued; // guarded by the PushManagementService monitor
        WakePing(FossPushStore.Record r, eu.siacs.conversations.xmpp.XmppConnection connection) {
            generation = r.generation; owner = r.subscriptionOwner; version = r.lastWake; this.connection = connection;
            connectionGeneration = connection == null ? -1 : connection.getConnectionAttemptGeneration();
            lastPacketReceived = connection == null ? 0 : connection.getLastPacketReceived();
            deadline = SystemClock.elapsedRealtime() + IQ_TIMEOUT_SECONDS * 1000L;
        }

        boolean ownsTransport(Account account) {
            return account.getXmppConnection() == connection && (connection == null
                    || connection.getConnectionAttemptGeneration() == connectionGeneration);
        }
    }
    private final Map<String, WakePing> wakePings = new HashMap<>();
    private final HashSet<String> renewedThisProcess = new HashSet<>();

    private boolean busy(final FossPushStore.Record r) {
        return r.generation.equals(inFlight.get(r.accountUuid));
    }

    private void mark(final FossPushStore.Record r) {
        inFlight.put(r.accountUuid, r.generation);
    }

    private void finish(final String uuid, final String generation) {
        if (generation.equals(inFlight.get(uuid))) inFlight.remove(uuid);
    }

    public PushManagementService(final XmppConnectionService service) {
        this(service, new FossPushStore(service));
    }

    PushManagementService(XmppConnectionService service, FossPushStore store) {
        this.service = service;
        this.store = store;
    }

    // A confirmed subscription informs background ping policy; registration stays in onBound().
    public boolean available(final Account account) {
        final FossPushStore.Record r = account == null ? null : safeRead(account.getUuid());
        return account != null && account.isEnabled() && FossPushStore.deliveryReady(r)
                && !new FossPushEventJournal(service).revoked(r.token);
    }
    public void drainControlEvents() { new FossPushEventJournal(service).drain(this); }
    public boolean isStub() { return false; }
    public void registerPushTokenOnServer(final Account account) {}

    public String status(final Account account) {
        try {
            final FossPushStore.Record r = store.read(account.getUuid());
            if (r == null) return "off";
            if (r.enabled && "error".equals(r.phase) && !r.failureReason.isEmpty()) {
                return r.failureReason;
            }
            // Old token cleanup does not block the user's active subscription.
            return r.pendingDisable || r.pendingUnregister
                    || (r.pendingDistributor && !r.enabled)
                    ? "cancelling" : r.phase;
        } catch (final RuntimeException e) { return "error"; }
    }

    public synchronized boolean connect(final Account account, final String mode,
            final String serviceInput, final String vapid, final String distributor) {
        if (account == null || !account.isEnabled()) return false;
        try {
            PushGatewayProtocol.serviceJid(serviceInput);
            WebPushCrypto.decodePublicKey(Base64.decode(vapid, Base64.URL_SAFE | Base64.NO_WRAP));
            if (!EMBEDDED.equals(mode) && (!EXTERNAL.equals(mode) || distributor == null
                    || distributor.isEmpty() || distributor.equals(service.getPackageName()))) return false;
            if (EMBEDDED.equals(mode) && distributor != null && !distributor.isEmpty()) return false;
            FossPushStore.Record previous = store.read(account.getUuid());
            if (previous != null && previous.enabled) {
                disconnect(account);
                previous = store.read(account.getUuid());
            }
            final long activeRevision = previous == null ? 0 : previous.revision;
            final boolean reconnectingRevoked = previous != null && !previous.enabled
                    && "UNREGISTERED".equals(previous.failureReason);
            if (!reconnectingRevoked && previous != null && (previous.pendingDisable || previous.pendingUnregister
                    || previous.pendingDistributor)) {
                // Persist the old cancellation under its own generation before replacing the active record.
                previous.accountUuid = account.getUuid() + "~" + previous.generation;
                store.writeLifecycle(previous);
            }
            final WebPushCrypto.Keys keys = WebPushCrypto.generate();
            final FossPushStore.Record r = new FossPushStore.Record();
            r.accountUuid = account.getUuid();
            r.revision = activeRevision;
            if (reconnectingRevoked) {
                // Keep remote cleanup in front of the new gateway registration. The new consent
                // owns its durable retry chain; callbacks from the revoked generation are stale.
                r.previousService = previous.previousService;
                r.previousNode = previous.previousNode;
                r.previousEndpoint = previous.previousEndpoint;
                r.previousToken = previous.previousToken;
                r.previousMode = previous.previousMode;
                r.previousDistributor = previous.previousDistributor;
                r.pendingDisable = previous.pendingDisable;
                r.pendingUnregister = previous.pendingUnregister;
                r.pendingDistributor = previous.pendingDistributor;
                r.pendingTokens.addAll(previous.pendingTokens);
            }
            r.service = serviceInput;
            r.mode = mode;
            r.distributor = EXTERNAL.equals(mode) ? distributor : "";
            r.vapid = vapid;
            r.token = randomToken();
            r.publicKey = Base64.encodeToString(keys.publicKey, Base64.URL_SAFE | Base64.NO_WRAP);
            r.privateKey = Base64.encodeToString(keys.privateKeyPkcs8, Base64.NO_WRAP);
            r.auth = Base64.encodeToString(keys.auth, Base64.URL_SAFE | Base64.NO_WRAP);
            r.enabled = true;
            r.phase = "connecting";
            r.confirmedGeneration = "";
            r.generation = UUID.randomUUID().toString();
            r.subscriptionOwner = r.generation;
            store.writeLifecycle(r); // Consent and keys are durable before contacting Google or a distributor.
            // A revoked subscription may already have old distributor tokens awaiting cancellation.
            // Retry those on their original distributor without mixing them with the new token.
            for (final String pending : r.pendingTokens) sendDistributor(r, true, pending);
            Arrays.fill(keys.privateKeyPkcs8, (byte) 0);
            Arrays.fill(keys.auth, (byte) 0);
            final boolean sent = sendDistributor(r, false);
            if (!sent) {
                r.phase = "error";
                r.failureReason = "INTERNAL_ERROR";
                store.writeLifecycle(r);
            }
            // One durable retry chain per explicit subscription; a later failure must not reset backoff.
            FossPushAutoRetryWorker.schedule(service, r, true);
            return sent;
        } catch (final RuntimeException | GeneralSecurityException e) { return false; }
    }

    private static String randomToken() {
        final byte[] data = new byte[24];
        new SecureRandom().nextBytes(data);
        return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private boolean sendDistributor(final FossPushStore.Record r, final boolean unregister) {
        return sendDistributor(r, unregister, unregister ? r.previousToken : r.token);
    }

    private boolean sendDistributor(final FossPushStore.Record r, final boolean unregister,
            final String token) {
        final String mode = unregister ? r.previousMode : r.mode;
        final String target = unregister ? r.previousDistributor : r.distributor;
        if (token == null || token.isEmpty()) return false;
        final Intent intent = new Intent(unregister ? UP_UNREGISTER : UP_REGISTER);
        intent.putExtra("token", token);
        if (!unregister) intent.putExtra("vapid", r.vapid);
        if (EMBEDDED.equals(mode)) {
            intent.setComponent(new ComponentName(service.getPackageName(), EMBEDDED_RECEIVER));
        } else if (EXTERNAL.equals(mode)) {
            intent.setPackage(target);
        } else return false;
        final PendingIntent proof = PendingIntent.getBroadcast(service, 0,
                new Intent().setPackage("org.unifiedpush.dummy_app"), PendingIntent.FLAG_IMMUTABLE);
        intent.putExtra("pi", proof);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                final BroadcastOptions options = BroadcastOptions.makeBasic();
                options.setShareIdentityEnabled(true);
                service.sendBroadcast(intent, null, options.toBundle());
            } else service.sendBroadcast(intent);
            return true;
        } catch (final RuntimeException e) { return false; }
    }

    public synchronized void onBound(final Account account) {
        try { onBoundInternal(account); }
        catch (FossPushStore.StorageException unavailable) {
            PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,STORAGE);
            inFlight.remove(account.getUuid());
            scheduleSubscriptionRecovery(account.getUuid());
            scheduleWakeRecovery(account.getUuid());
        }
    }

    private void onBoundInternal(final Account account) {
        confirmPendingWake(account);
        for (final FossPushStore.Record old : store.cancellationRecords(account.getUuid())) {
            for (final String token : old.pendingTokens) sendDistributor(old, true, token);
            if (old.pendingDisable || old.pendingUnregister) revoke(account, old);
        }
        final FossPushStore.Record r = safeRead(account.getUuid());
        if (r == null || !account.isEnabled()) return;
        for (final String pending : r.pendingTokens) sendDistributor(r, true, pending);
        if (FossPushPolicy.shouldAutoRetry(r.enabled, r.phase, r.failureReason)) {
            FossPushAutoRetryWorker.schedule(service, r, false);
        }
        if (r.enabled && r.renewConfirmedAt > 0)
            FossPushRenewWorker.schedule(service, r.accountUuid, r.generation, r.expiresAtMillis);
        if (r.pendingDisable || r.pendingUnregister) revoke(account, r);
        else if (r.enabled && "connected".equals(r.phase)
                && renewedThisProcess.add(r.accountUuid)) {
            if (!sendDistributor(r, false)) renewedThisProcess.remove(r.accountUuid);
        }
        else if (r.enabled && !r.endpoint.isEmpty() && !"connected".equals(r.phase)) {
            // A temporary distributor outage needs endpoint re-registration first.
            if (!"NETWORK".equals(r.failureReason)) registerGateway(account, r);
        }
    }

    public synchronized void onEndpoint(final String token, final String endpoint) {
        final FossPushStore.Record r = safeFind(token);
        if (r == null || !r.enabled || endpoint == null || !endpoint.startsWith("https://")
                || endpoint.length() > 1000) return;
        if (endpoint.equals(r.endpoint)) {
            if ("error".equals(r.phase) || "NETWORK".equals(r.failureReason)) {
                r.phase = "connecting";
                r.failureReason = "";
                r.attempts = 0;
                store.writeLifecycle(r);
                FossPushAutoRetryWorker.schedule(service, r, false);
            }
            final Account account = service.findAccountByUuid(r.accountUuid);
            if (account != null && account.isOnlineAndConnected()
                    && !r.pendingDisable && !r.pendingUnregister) registerGateway(account, r);
            return;
        }
        if (!r.node.isEmpty() && !r.pendingDisable && !r.pendingUnregister) {
            savePrevious(r);
            r.node = "";
            r.secret = "";
        }
        r.endpoint = endpoint;
        r.phase = "connecting";
        r.failureReason = "";
        r.confirmedGeneration = "";
        r.generation = UUID.randomUUID().toString();
        r.subscriptionOwner = r.generation;
        inFlight.remove(r.accountUuid);
        wakePings.remove(r.accountUuid);
        renewedThisProcess.remove(r.accountUuid);
        r.attempts = 0;
        store.writeLifecycle(r);
        if (r.pendingWake) scheduleWakeRecovery(r.accountUuid);
        FossPushAutoRetryWorker.schedule(service, r, false);
        final Account account = service.findAccountByUuid(r.accountUuid);
        if (account != null && account.isOnlineAndConnected()) onBound(account);
    }

    public synchronized void onFailed(final String token, final String reason) {
        final FossPushStore.Record r = safeFind(token);
        // A failure following NEW_ENDPOINT is stale under AND_3.1.0.
        if (!FossPushPolicy.acceptRegistrationFailure(
                r != null && r.enabled, r == null ? null : r.endpoint, r != null)) return;
        final String oldToken = r.token;
        r.token = randomToken();
        r.failureReason = FossPushPolicy.failureReason(reason);
        r.phase = "error";
        r.confirmedGeneration = "";
        r.generation = UUID.randomUUID().toString();
        r.subscriptionOwner = r.generation;
        inFlight.remove(r.accountUuid);
        wakePings.remove(r.accountUuid);
        final FossPushStore.Record cancellation = queueDistributorCancellation(r, oldToken);
        store.writeLifecycle(r);
        sendDistributor(cancellation, true, oldToken);
        if (FossPushPolicy.shouldAutoRetry(r.enabled, r.phase, r.failureReason)) {
            FossPushAutoRetryWorker.schedule(service, r, false);
        } else {
            FossPushAutoRetryWorker.cancel(service, r.accountUuid);
        }
    }

    public synchronized void onUnavailable(final String token) {
        final FossPushStore.Record r = safeFind(token);
        if (r != null && r.enabled) {
            r.phase = "error";
            r.failureReason = "NETWORK";
            // A late IQ must not confirm a distributor that has just become unavailable.
            r.confirmedGeneration = "";
            r.generation = UUID.randomUUID().toString();
            inFlight.remove(r.accountUuid);
            wakePings.remove(r.accountUuid);
            store.writeLifecycle(r);
            FossPushAutoRetryWorker.schedule(service, r, false);
        }
    }

    public synchronized void onActiveUnregistered(final String token) {
        final FossPushStore.Record r = safeFind(token);
        if (r == null || !r.enabled) return;
        r.enabled = false;
        r.pendingWake = false;
        r.phase = "error";
        r.failureReason = "UNREGISTERED";
        r.confirmedGeneration = "";
        r.generation = UUID.randomUUID().toString();
        r.subscriptionOwner = r.generation;
        inFlight.remove(r.accountUuid);
        wakePings.remove(r.accountUuid);
        savePrevious(r);
        r.pendingDistributor = !r.pendingTokens.isEmpty();
        r.token = r.endpoint = r.node = r.secret = "";
        store.writeLifecycle(r);
        FossPushAutoRetryWorker.cancel(service, r.accountUuid);
        final Account account = service.findAccountByUuid(r.accountUuid);
        if (account != null && account.isOnlineAndConnected()) revoke(account, r);
    }

    public synchronized void disconnect(final Account account) {
        FossPushRenewWorker.cancel(service, account.getUuid());
        FossPushAutoRetryWorker.cancel(service, account.getUuid());
        final FossPushStore.Record r = safeRead(account.getUuid());
        if (r == null) return;
        r.enabled = false;
        r.pendingWake = false;
        r.phase = "off";
        r.confirmedGeneration = "";
        r.generation = UUID.randomUUID().toString();
        r.subscriptionOwner = r.generation;
        inFlight.remove(r.accountUuid);
        wakePings.remove(r.accountUuid);
        r.attempts = 0;
        if (!r.pendingDisable && !r.pendingUnregister) {
            // Keep gateway cleanup separate from distributor-token routing.
            r.previousService = r.service;
            r.previousNode = r.node;
            r.previousEndpoint = r.endpoint;
            r.pendingDisable = !r.node.isEmpty();
            r.pendingUnregister = !r.endpoint.isEmpty();
        }
        renewedThisProcess.remove(r.accountUuid);
        final String token = r.token;
        final FossPushStore.Record cancellation = queueDistributorCancellation(r, token);
        r.node = "";
        r.secret = "";
        r.token = "";
        r.endpoint = "";
        store.writeLifecycle(r); // Close local channel before asynchronous remote cancellation.
        service.observeFossPushWake(account, r.subscriptionOwner, r.lastWake, false, false);
        for (final String pending : r.pendingTokens) sendDistributor(r, true, pending);
        if (cancellation != null && cancellation != r) sendDistributor(cancellation, true, token);
        if (account.isOnlineAndConnected()) revoke(account, r);
    }

    /** Route a token to its original distributor, never to a replacement provider. */
    private FossPushStore.Record queueDistributorCancellation(
            final FossPushStore.Record r, final String token) {
        if (token == null || token.isEmpty()) return null;
        if (!r.pendingTokens.isEmpty()
                && (!r.mode.equals(r.previousMode)
                        || !r.distributor.equals(r.previousDistributor))) {
            // Existing pending tokens belong to a different distributor. An isolated
            // cancellation record keeps both routes durable without altering the gateway barrier.
            final FossPushStore.Record old = new FossPushStore.Record();
            old.accountUuid = r.accountUuid + "~" + UUID.randomUUID();
            old.generation = UUID.randomUUID().toString();
            old.previousToken = token;
            old.previousMode = r.mode;
            old.previousDistributor = r.distributor;
            old.pendingTokens.add(token);
            old.pendingDistributor = true;
            store.writeLifecycle(old);
            return old;
        }
        r.previousToken = token;
        r.previousMode = r.mode;
        r.previousDistributor = r.distributor;
        FossPushPolicy.queueCancellation(r.pendingTokens, token);
        r.pendingDistributor = true;
        return r;
    }

    private static void savePrevious(final FossPushStore.Record r) {
        r.previousService = r.service;
        r.previousNode = r.node;
        r.previousEndpoint = r.endpoint;
        r.previousToken = r.token;
        r.previousMode = r.mode;
        r.previousDistributor = r.distributor;
        r.pendingDisable = !r.node.isEmpty();
        // The gateway may have committed a registration whose IQ reply was lost.
        r.pendingUnregister = !r.endpoint.isEmpty();
    }

    private static void clearPrevious(final FossPushStore.Record r) {
        r.previousService = r.previousNode = r.previousEndpoint = "";
        if (!r.pendingDistributor) {
            r.previousToken = r.previousMode = r.previousDistributor = "";
        }
    }

    public synchronized void onDistributorUnregistered(final String token) {
            final FossPushStore.Record r = store.findByPreviousToken(token);
            if (r == null) return;
            r.pendingTokens.remove(token);
            r.pendingDistributor = !r.pendingTokens.isEmpty();
            if (!r.pendingDisable && !r.pendingUnregister) clearPrevious(r);
            store.writeLifecycle(r);
    }

    private FossPushStore.Record safeRead(final String uuid) {
        try { return store.read(uuid); }
        catch (final RuntimeException e) {
            PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,READ);return null;
        }
    }

    private FossPushStore.Record safeFind(final String token) {
        try { return store.findByToken(token); }
        catch (final RuntimeException e) {
            PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,READ);return null;
        }
    }

    private FossPushStore.Record current(final String uuid, final String generation) {
        final FossPushStore.Record r = safeRead(uuid);
        return r != null && generation.equals(r.generation) ? r : null;
    }

    private void fail(final FossPushStore.Record r) {
        finish(r.accountUuid, r.generation);
        r.phase = "error";
        // A failed local broadcast must not bypass the distributor recovery barrier.
        if (!"NETWORK".equals(r.failureReason)
                && !(!r.enabled && "UNREGISTERED".equals(r.failureReason))) {
            r.failureReason = "INTERNAL_ERROR";
        }
        store.writeLifecycle(r);
        if (FossPushPolicy.shouldAutoRetry(r.enabled, r.phase, r.failureReason)) {
            FossPushAutoRetryWorker.schedule(service, r, false);
        }
    }

    private static boolean accepted(final Iq response, final Iq request) {
        return response != null && response.getType() == Iq.Type.RESULT
                && request.getId().equals(response.getId());
    }

    private synchronized void revoke(final Account account, final FossPushStore.Record r) {
        if (!account.isOnlineAndConnected() || r.attempts >= 3
                || busy(r)) return;
        final String generation = r.generation;
        if (r.pendingDisable) {
            mark(r);
            r.attempts++;
            store.writeLifecycle(r);
            final Iq iq = service.getIqGenerator().disablePush(
                    Jid.of(r.previousService), r.previousNode);
            iq.setId(UUID.randomUUID().toString());
            sendPushIq(account, r, iq, response -> {
                synchronized (PushManagementService.this) {
                    finish(r.accountUuid, generation);
                    final FossPushStore.Record active = current(r.accountUuid, generation);
                    if (active == null || !active.pendingDisable) return;
                    if (!accepted(response, iq)) { fail(active); return; }
                    active.pendingDisable = false;
                    active.attempts = 0;
                    store.writeLifecycle(active);
                    revoke(account, active);
                }
            }, IQ_TIMEOUT_SECONDS);
        } else if (r.pendingUnregister) {
            mark(r);
            r.attempts++;
            store.writeLifecycle(r);
            final Jid gateway = Jid.of(r.previousService);
            final Iq iq = r.previousNode.isEmpty()
                    ? PushGatewayProtocol.unregisterEndpoint(gateway, service.getPackageName(),
                            r.previousEndpoint)
                    : PushGatewayProtocol.unregister(gateway, service.getPackageName(), r.previousNode);
            iq.setId(UUID.randomUUID().toString());
            sendPushIq(account, r, iq, response -> {
                synchronized (PushManagementService.this) {
                    finish(r.accountUuid, generation);
                    final FossPushStore.Record active = current(r.accountUuid, generation);
                    if (active == null || !active.pendingUnregister) return;
                    if (!PushGatewayProtocol.confirmedUnregistration(
                            response, gateway, iq.getId())) { fail(active); return; }
                    active.pendingUnregister = false;
                    active.attempts = 0;
                    clearPrevious(active);
                    store.writeLifecycle(active);
                    if (active.enabled) registerGateway(account, active);
                }
            }, IQ_TIMEOUT_SECONDS);
        } else if (r.enabled && !r.endpoint.isEmpty()) registerGateway(account, r);
    }

    private synchronized void registerGateway(final Account account, final FossPushStore.Record r) {
        if (!r.enabled || !account.isOnlineAndConnected() || r.endpoint.isEmpty()
                || "NETWORK".equals(r.failureReason)
                || r.pendingDisable || r.pendingUnregister || r.attempts >= 3
                || busy(r)) return;
        mark(r);
        final Jid gateway = Jid.of(r.service);
        final String generation = r.generation;
        r.attempts++;
        r.phase = "connecting";
        store.writeLifecycle(r);
        final Iq disco = new Iq(Iq.Type.GET);
        disco.setTo(gateway);
        disco.setId(UUID.randomUUID().toString());
        disco.addChild("query", "http://jabber.org/protocol/disco#info");
        sendPushIq(account, r, disco, response -> {
            synchronized (PushManagementService.this) {
                finish(r.accountUuid, generation);
                final FossPushStore.Record active = current(r.accountUuid, generation);
                if (active == null || !active.enabled) return;
                if (!accepted(response, disco) || !gateway.equals(response.getFrom())
                        || !supportsPush(response)) { fail(active); return; }
                sendGatewayRegistration(account, active, gateway);
            }
        }, IQ_TIMEOUT_SECONDS);
    }

    private static boolean supportsPush(final Iq response) {
        final Element query = response.findChild("query", "http://jabber.org/protocol/disco#info");
        if (query == null) return false;
        for (final Element child : query.getChildren()) {
            if ("feature".equals(child.getName())
                    && Namespace.PUSH.equals(child.getAttribute("var"))) return true;
        }
        return false;
    }

    private void sendGatewayRegistration(
            final Account account, final FossPushStore.Record r, final Jid gateway) {
        mark(r);
        final String generation = r.generation;
        final Iq iq;
        try {
            iq = PushGatewayProtocol.register(gateway, service.getPackageName(), r.endpoint,
                    r.publicKey, r.auth);
        } catch (final IllegalArgumentException e) { fail(r); return; }
        iq.setId(UUID.randomUUID().toString());
        sendPushIq(account, r, iq, response -> {
            synchronized (PushManagementService.this) {
                finish(r.accountUuid, generation);
                final PushGatewayProtocol.Registration confirmed =
                        PushGatewayProtocol.confirmedRegistration(response, gateway, iq.getId());
                final FossPushStore.Record active = current(r.accountUuid, generation);
                if (active == null || !active.enabled) {
                    // A late success is never allowed to re-enable push.
                    final FossPushStore.Record latest = safeRead(r.accountUuid);
                    final boolean sameSubscription = latest != null && latest.enabled
                            && latest.publicKey.equals(r.publicKey)
                            && latest.endpoint.equals(r.endpoint)
                            && latest.service.equals(r.service);
                    if (confirmed != null && account.isOnlineAndConnected() && !sameSubscription) {
                        // Pending endpoint cancellation was persisted before this callback.
                        final Iq undo = PushGatewayProtocol.unregister(
                                gateway, service.getPackageName(), confirmed.node);
                        sendPushIq(account, r, undo, ignored -> {}, IQ_TIMEOUT_SECONDS);
                    }
                    return;
                }
                if (confirmed == null) { fail(active); return; }
                active.node = confirmed.node;
                active.secret = confirmed.secret;
                active.expiresAtMillis = confirmed.expiresAtMillis;
                active.phase = "enabling";
                store.writeLifecycle(active); // Never lose a confirmed node before XEP-0357 enable.
                final Iq enable = service.getIqGenerator().enablePush(
                        gateway, confirmed.node, confirmed.secret);
                enable.setId(UUID.randomUUID().toString());
                mark(r);
                sendPushIq(account, active, enable, result -> {
                    synchronized (PushManagementService.this) {
                        finish(r.accountUuid, generation);
                        final FossPushStore.Record current = current(r.accountUuid, generation);
                        if (current == null || !current.enabled) return;
                        if (accepted(result, enable)) {
                            current.phase = "connected";
                            current.confirmedGeneration = current.generation;
                            current.attempts = 0;
                            current.renewPending = false;
                            current.renewConfirmedAt = System.currentTimeMillis();
                            current.failureReason = "";
                            store.writeLifecycle(current);
                            FossPushAutoRetryWorker.cancel(service, current.accountUuid);
                            FossPushRenewWorker.schedule(service, current.accountUuid,
                                    current.generation, current.expiresAtMillis);
                        } else fail(current);
                    }
                }, IQ_TIMEOUT_SECONDS);
            }
        }, IQ_TIMEOUT_SECONDS);
    }

    public synchronized void retry(final Account account) {
        final FossPushStore.Record r = safeRead(account.getUuid());
        if (r == null) return;
        retryRecord(account,r);
    }

    private void retryRecord(Account account,FossPushStore.Record r) {
        // Preserve explicit cancellation retries, including disabled push records.
        if (!r.pendingDisable && !r.pendingUnregister
                && (!account.isEnabled() || !FossPushPolicy.shouldAutoRetry(
                        r.enabled, r.phase, r.failureReason))) return;
        final boolean distributorUnavailable = "NETWORK".equals(r.failureReason);
        final boolean keepConfirmation = FossPushStore.deliveryReady(r);
        r.attempts = 0;
        r.generation = UUID.randomUUID().toString();
        r.confirmedGeneration = keepConfirmation ? r.generation : "";
        inFlight.remove(r.accountUuid);
        wakePings.remove(r.accountUuid);
        store.writeLifecycle(r);
        for (final String pending : r.pendingTokens) sendDistributor(r, true, pending);
        if (r.pendingDisable || r.pendingUnregister) revoke(account, r);
        else if (r.endpoint.isEmpty() || distributorUnavailable) {
            r.phase = "connecting";
            store.writeLifecycle(r);
            if (!sendDistributor(r, false)) fail(r);
        } else if (account.isOnlineAndConnected()) registerGateway(account, r);
    }

    public synchronized void onAutoRetry(final String uuid, final String owner) {
        if (uuid == null || owner == null) return;
        FossPushStore.Record r=null;
        final String markerBefore=inFlight.get(uuid);
        try {
            r=store.read(uuid);
            if (r == null || !owner.equals(r.publicKey)
                    || !FossPushPolicy.shouldAutoRetry(r.enabled,r.phase,r.failureReason)) return;
            final Account account=service.findAccountByUuid(uuid);
            if (account==null || !account.isEnabled()) {
                FossPushAutoRetryWorker.cancel(service,uuid);
                return;
            }
            if (!busy(r)) retryRecord(account,r);
        } catch (FossPushStore.StorageException failure) {
            lifecycleStorageFailure(uuid,r,markerBefore);
        }
    }

    public synchronized void onRenewal(final String uuid, final String generation) {
        if (uuid==null || generation==null) return;
        FossPushStore.Record r=null;
        final String markerBefore=inFlight.get(uuid);
        try {
            r=store.read(uuid);
            final Account account=service.findAccountByUuid(uuid);
            if (r==null || !generation.equals(r.generation) || !r.enabled || account==null) return;
            r.attempts=0;
            r.renewPending=true;
            store.writeLifecycle(r);
            if (account.isOnlineAndConnected()) registerGateway(account,r);
        } catch (FossPushStore.StorageException failure) {
            lifecycleStorageFailure(uuid,r,markerBefore);
        }
    }

    private void lifecycleStorageFailure(String uuid,FossPushStore.Record r,String markerBefore) {
        // All calls hold the manager monitor. registerGateway cannot mark over a busy
        // same-generation IQ; preserve such an existing owner's marker on failure.
        if (r!=null && !java.util.Objects.equals(markerBefore,r.generation)) finish(uuid,r.generation);
        PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,STORAGE);
        scheduleSubscriptionRecovery(uuid);
        scheduleWakeRecovery(uuid);
    }

    public synchronized boolean consumePendingWake(final Account account) {
        if (account == null) return false;
        final FossPushStore.Record r = safeRead(account.getUuid());
        if (!account.isEnabled()) {
            if (r!=null) service.observeFossPushWake(account, r.subscriptionOwner, r.lastWake, false, false);
            if (r!=null && r.pendingWake) {
                final FossPushStore.WakeConfirmation result=store.discardWake(r.accountUuid,r.generation,r.lastWake);
                PushDeliveryDiagnostics.record(service,WAKE_DEFERRED,ACCOUNT_DISABLED,r.subscriptionOwner,r.lastWake);
                if(result==FossPushStore.WakeConfirmation.STORAGE_ERROR)
                    PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,STORAGE,r.subscriptionOwner,r.lastWake);
            }
            return false;
        }
        final boolean ready = FossPushStore.deliveryReady(r) && r.pendingWake
                && !new FossPushEventJournal(service).revoked(r.token);
        if (r != null) service.observeFossPushWake(account, r.subscriptionOwner, r.lastWake,
                r.enabled && r.pendingWake, ready);
        return ready;
    }

    /** A reply proves stream liveness, never receipt/persistence of a chat message. */
    public synchronized void confirmPendingWake(final Account account) {
        if (account == null || !account.isEnabled() || !account.isOnlineAndConnected()) return;
        final FossPushStore.Record r = safeRead(account.getUuid());
        if (!FossPushStore.deliveryReady(r) || !r.pendingWake
                || new FossPushEventJournal(service).revoked(r.token)) return;
        final var connection = account.getXmppConnection();
        if (connection != null) service.observeFossPushWake(account, r.subscriptionOwner, r.lastWake, true, true);
        final WakePing previous = wakePings.get(r.accountUuid);
        if (previous != null && previous.generation.equals(r.generation)
                && previous.owner.equals(r.subscriptionOwner) && previous.ownsTransport(account)) {
            if (previous.recoveryQueued || previous.deadline > SystemClock.elapsedRealtime()) return;
            // A periodic state pass can see the expired deadline before the IQ scheduler does.
            // Do not replace a real expired probe and thereby discard its recovery decision.
            if (connection != null) {
                handleWakeTimeout(account, previous);
                return;
            }
        }
        final WakePing owner = new WakePing(r, connection);
        wakePings.put(r.accountUuid, owner);
        final Iq ping = new Iq(Iq.Type.GET);
        ping.setId(UUID.randomUUID().toString());
        ping.addChild("ping", "urn:xmpp:ping");
        try {
            service.sendIqPacket(account, ping, response -> {
                synchronized (PushManagementService.this) {
                    if (wakePings.get(r.accountUuid) != owner) {
                        PushDeliveryDiagnostics.record(service,WAKE_CONFIRM_STALE,OLD_OWNER,owner.owner,owner.version);
                        return;
                    }
                    if (!account.isEnabled() || !owner.ownsTransport(account)) {
                        wakePings.remove(r.accountUuid, owner);
                        PushDeliveryDiagnostics.record(service,WAKE_CONFIRM_STALE,OLD_OWNER,owner.owner,owner.version);
                        return;
                    }
                    if (response != null && response.getType() == Iq.Type.TIMEOUT) {
                        handleWakeTimeout(account, owner);
                        return;
                    }
                    if (response == null || !ping.getId().equals(response.getId())
                            || (response.getType() != Iq.Type.RESULT && response.getType() != Iq.Type.ERROR)) {
                        // Invalid input must not cancel a recovery decision already queued.
                        if (!owner.recoveryQueued) wakePings.remove(r.accountUuid, owner);
                        PushDeliveryDiagnostics.record(service,WAKE_DEFERRED,IQ_ID,owner.owner,owner.version);
                        return;
                    }
                    wakePings.remove(r.accountUuid, owner);
                    final FossPushStore.WakeConfirmation result =
                            store.confirmWake(r.accountUuid, owner.generation, owner.version);
                    if (result == FossPushStore.WakeConfirmation.CONFIRMED
                            || result == FossPushStore.WakeConfirmation.ALREADY_CONFIRMED) {
                        PushDeliveryDiagnostics.record(service,XMPP_WAKE_CONFIRMED,NONE,owner.owner,owner.version);
                        service.finishFossPushWake(account.getUuid(), owner.owner, owner.version);
                    } else if (result == FossPushStore.WakeConfirmation.NEWER_WAKE_PENDING) {
                        PushDeliveryDiagnostics.record(service,WAKE_CONFIRM_STALE,NEWER_WAKE,owner.owner,owner.version);
                        confirmPendingWake(account);
                    } else if (result == FossPushStore.WakeConfirmation.STORAGE_ERROR) {
                        PushDeliveryDiagnostics.record(service,WAKE_CONFIRM_STORAGE_ERROR,STORAGE,owner.owner,owner.version);
                        scheduleWakeRecovery(r.accountUuid);
                    } else PushDeliveryDiagnostics.record(service,WAKE_CONFIRM_STALE,OLD_OWNER,owner.owner,owner.version);
                }
            }, IQ_TIMEOUT_SECONDS);
        } catch (RuntimeException sendFailure) {
            PushDeliveryDiagnostics.record(service,WAKE_DEFERRED,SEND_FAILED,owner.owner,owner.version);
            wakePings.remove(r.accountUuid, owner);
            scheduleWakeRecovery(r.accountUuid);
        }
    }

    // Called with the manager monitor held. Never reconnect synchronously here.
    private void handleWakeTimeout(Account account, WakePing owner) {
        final String uuid = account.getUuid();
        if (wakePings.get(uuid) != owner || owner.recoveryQueued) return;
        PushDeliveryDiagnostics.record(service,WAKE_DEFERRED,IQ_TIMEOUT,owner.owner,owner.version);
        if (owner.connection == null || !owner.ownsTransport(account)
                || SystemClock.elapsedRealtime() < owner.deadline) {
            // A disconnect/registry clear may deliver TIMEOUT before the real deadline.
            wakePings.remove(uuid, owner);
        } else {
            owner.recoveryQueued = true;
            if (!service.requestFossPushReconnect(account, owner.connection, owner.connectionGeneration,
                    owner.lastPacketReceived, new PushDeliveryDiagnostics.WakeTrace(owner.owner, owner.version),
                    () -> isCurrentPendingWake(account, owner),
                    retry -> finishWakeRecovery(account, owner, retry))) {
                wakePings.remove(uuid, owner);
            }
        }
        scheduleWakeRecovery(uuid);
    }

    // The service calls this outside its account monitor. Subscription renewal, revocation,
    // a valid response or a replacement probe can invalidate a queued timeout.
    private synchronized boolean isCurrentPendingWake(Account account, WakePing owner) {
        if (wakePings.get(account.getUuid()) != owner || !owner.recoveryQueued
                || !account.isConnectionEnabled() || !owner.ownsTransport(account)) return false;
        final FossPushStore.Record latest = safeRead(account.getUuid());
        return FossPushStore.deliveryReady(latest) && latest.pendingWake
                && owner.generation.equals(latest.generation) && owner.owner.equals(latest.subscriptionOwner)
                && latest.lastWake >= owner.version && !new FossPushEventJournal(service).revoked(latest.token);
    }

    private synchronized void finishWakeRecovery(Account account, WakePing owner, boolean retry) {
        if (wakePings.remove(account.getUuid(), owner) && retry && owner.ownsTransport(account)) {
            confirmPendingWake(account);
        }
    }

    private void scheduleWakeRecovery(String uuid) {
        try { FossPushRecoveryWorker.schedule(service, uuid); }
        catch (RuntimeException unavailable) { /* pendingWake remains durable for normal startup. */ }
    }

    /** Contain storage failures at the Push callback boundary, not at processIq(). */
    private void sendPushIq(Account account, FossPushStore.Record owner, Iq packet,
            java.util.function.Consumer<Iq> callback, long timeout) {
        try {
            service.sendIqPacket(account, packet, response -> {
                try { callback.accept(response); }
                catch (FossPushStore.StorageException storageFailure) {
                    PushDeliveryDiagnostics.record(service,WAKE_STORAGE_ERROR,STORAGE);
                    synchronized (PushManagementService.this) {
                        finish(owner.accountUuid, owner.generation);
                        scheduleSubscriptionRecovery(owner.accountUuid);
                    }
                }
            }, timeout);
        } catch (RuntimeException sendFailure) {
            finish(owner.accountUuid, owner.generation);
            scheduleSubscriptionRecovery(owner.accountUuid);
        }
    }

    private void scheduleSubscriptionRecovery(String uuid) {
        final FossPushStore.Record latest = safeRead(uuid);
        if (latest == null || !latest.enabled) return;
        try { FossPushAutoRetryWorker.schedule(service, latest, false); }
        catch (RuntimeException unavailable) { /* onBound retains the existing recovery path. */ }
    }

    enum WakeResult {
        ACCEPTED, ACCEPTED_DEFERRED, COALESCED, INVALID, STALE, STORAGE_ERROR;
        boolean locallyAccepted() { return this==ACCEPTED || this==ACCEPTED_DEFERRED || this==COALESCED; }
    }

    public static boolean wake(final Context context, final String token, final byte[] body) {
        return receiveWake(context,token,body).locallyAccepted();
    }

    static WakeResult receiveWake(Context context, String token, byte[] body) {
        try { return receiveWake(context, token, body, new FossPushStore(context)); }
        catch (RuntimeException storageFailure) {
            PushDeliveryDiagnostics.record(context,WAKE_STORAGE_ERROR,READ);return WakeResult.STORAGE_ERROR;
        }
    }

    static WakeResult receiveWake(Context context, String token, byte[] body, FossPushStore store) {
        final FossPushStore.Record r;
        try { r=store.findByToken(token); }
        catch (RuntimeException storageFailure) {
            PushDeliveryDiagnostics.record(context,WAKE_STORAGE_ERROR,READ);return WakeResult.STORAGE_ERROR;
        }
        if (!FossPushStore.deliveryReady(r)) {
            PushDeliveryDiagnostics.record(context,PUSH_REJECTED,NOT_READY);return WakeResult.STALE;
        }
        final FossPushEventJournal.Revocation revocation=new FossPushEventJournal(context).revocation(token);
        if(revocation==FossPushEventJournal.Revocation.STORAGE_ERROR){
            PushDeliveryDiagnostics.record(context,WAKE_STORAGE_ERROR,READ);return WakeResult.STORAGE_ERROR;
        }
        if(revocation==FossPushEventJournal.Revocation.REVOKED){
            PushDeliveryDiagnostics.record(context,PUSH_REJECTED,REVOKED);return WakeResult.STALE;
        }
        if (body==null || body.length<1 || body.length>4096) {
            PushDeliveryDiagnostics.record(context,PUSH_REJECTED,PAYLOAD);return WakeResult.INVALID;
        }
        try {
            final byte[] clear=WebPushCrypto.decrypt(body,
                    Base64.decode(r.privateKey,Base64.NO_WRAP),
                    Base64.decode(r.publicKey,Base64.URL_SAFE|Base64.NO_WRAP),
                    Base64.decode(r.auth,Base64.URL_SAFE|Base64.NO_WRAP));
            final boolean valid;
            try { valid="{\"type\":\"wakeup\",\"v\":1}".equals(new String(clear,StandardCharsets.UTF_8)); }
            finally { Arrays.fill(clear,(byte)0); }
            if (!valid) {
                PushDeliveryDiagnostics.record(context,PUSH_REJECTED,PAYLOAD);return WakeResult.INVALID;
            }
        } catch (RuntimeException | GeneralSecurityException invalid) {
            PushDeliveryDiagnostics.record(context,PUSH_REJECTED,PAYLOAD);return WakeResult.INVALID;
        }
        PushDeliveryDiagnostics.record(context,PUSH_ACCEPTED,NONE,r.subscriptionOwner,0);
        final FossPushStore.WakeReceipt receipt;
        try { receipt=store.acceptWake(r,System.currentTimeMillis()); }
        catch (RuntimeException storageFailure) {
            PushDeliveryDiagnostics.record(context,WAKE_STORAGE_ERROR,COMMIT,r.subscriptionOwner,0);return WakeResult.STORAGE_ERROR;
        }
        if (receipt==null) {
            PushDeliveryDiagnostics.record(context,PUSH_REJECTED,OLD_OWNER,r.subscriptionOwner,0);return WakeResult.STALE;
        }
        PushDeliveryDiagnostics.record(context,WAKE_PERSISTED,NONE,receipt.owner,receipt.version);
        // Request FGS during the distributor's temporary foreground allowance, before
        // waiting for WorkManager admission on this receiving executor.
        final FossPushWakeStarter.Start start=FossPushWakeStarter.request(context,receipt);
        try { FossPushRecoveryWorker.scheduleWake(context,receipt); }
        catch (java.util.concurrent.RejectedExecutionException unavailable) {
            PushDeliveryDiagnostics.record(context,WAKE_DEFERRED,WORK_UNAVAILABLE,receipt.owner,receipt.version);
        }
        if (start==FossPushWakeStarter.Start.DENIED) return WakeResult.ACCEPTED_DEFERRED;
        return start==FossPushWakeStarter.Start.COALESCED ? WakeResult.COALESCED : WakeResult.ACCEPTED;
    }
}
