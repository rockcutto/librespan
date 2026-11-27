package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.*;
import android.app.Application;
import android.database.MatrixCursor;
import android.os.Handler;
import android.os.Looper;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.persistance.DatabaseBackendStub;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.ui.OmemoTrustChatState;
import eu.siacs.conversations.ui.OmemoTrustUiResolver;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;
import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.SignalProtocolAddress;
import org.whispersystems.libsignal.ecc.Curve;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoUiTrustStoreTest {
    static class Service extends XmppConnectionService {
        Service() { attachBaseContext(RuntimeEnvironment.getApplication()); }
        @Override public void updateAccountUi() {}
    }
    static class Backend extends DatabaseBackendStub {
        final Map<String, FingerprintStatus> statuses = new HashMap<>();
        Set<IdentityKey> identities = Set.of();
        final AtomicInteger reads = new AtomicInteger();
        @Override public Set<IdentityKey> loadIdentityKeys(Account account, String name) { reads.incrementAndGet(); return identities; }
        @Override public FingerprintStatus getFingerprintStatus(Account account, String fingerprint) { reads.incrementAndGet(); return statuses.get(fingerprint); }
        @Override public boolean setIdentityKeyTrust(Account account, String fingerprint, FingerprintStatus status) { statuses.put(fingerprint, status); return true; }
    }
    static Account account() {
        Account account = new Account(Jid.of("owner@example.test"), "fixed-test-password");
        account.setKey(SQLiteAxolotlStore.JSONKEY_REGISTRATION_ID, "1");
        account.setKey(SQLiteAxolotlStore.JSONKEY_CURRENT_PREKEY_ID, "0");
        return account;
    }
    static String fingerprint(IdentityKey key) {
        return eu.siacs.conversations.utils.CryptoHelper.bytesToHex(key.getPublicKey().serialize());
    }
    @Test public void blockedIdentityReadDoesNotBlockMainOrCacheLookup() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), completed = new CountDownLatch(1);
        AtomicInteger queries = new AtomicInteger();
        Service service = new Service();
        service.databaseBackend = new Backend() {
            @Override public Set<IdentityKey> loadIdentityKeys(Account account, String name) {
                assertNotSame(Looper.getMainLooper(), Looper.myLooper());
                queries.incrementAndGet(); entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("fixed interruption"); }
                return Set.of();
            }
        };
        SQLiteAxolotlStore store = new SQLiteAxolotlStore(account(), service);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(worker, command -> new Handler(Looper.getMainLooper()).post(command), name -> {
            assertFalse(store.hasVerifiedFingerprintForUi(name));
            return OmemoTrustChatState.NO_ACTIVE_KEYS;
        }, OmemoTrustUiResolver.Trace.NONE);
        Object lease = new Object();
        try {
            assertEquals(OmemoTrustUiResolver.Status.PENDING, resolver.request("peer@example.test", lease, false).status);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 100; i++) assertEquals(OmemoTrustUiResolver.Status.PENDING, resolver.request("peer@example.test", lease, false).status);
            AtomicInteger mainRuns = new AtomicInteger(); new Handler(Looper.getMainLooper()).post(mainRuns::incrementAndGet);
            ShadowLooper.idleMainLooper(); assertEquals(1, mainRuns.get()); assertEquals(1, queries.get());
            release.countDown(); worker.execute(completed::countDown); assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(OmemoTrustUiResolver.Status.READY, resolver.request("peer@example.test", lease, false).status);
        } finally { release.countDown(); resolver.close(); worker.shutdownNow(); worker.awaitTermination(5, TimeUnit.SECONDS); }
    }
    @Test public void uncachedUiReadCannotReuseAnOldCryptoLruValue() {
        Service service = new Service(); Backend backend = new Backend(); service.databaseBackend = backend;
        SQLiteAxolotlStore store = new SQLiteAxolotlStore(account(), service);
        backend.statuses.put("fixed-fingerprint", FingerprintStatus.createActiveTrusted());
        assertTrue(store.getFingerprintStatus("fixed-fingerprint").isUnverified());
        backend.statuses.put("fixed-fingerprint", FingerprintStatus.createActiveVerified(false));
        assertTrue(store.getFingerprintStatusForUi("fixed-fingerprint").isVerified());
        assertTrue("UI read must not mutate or replace the cryptographic LruCache", store.getFingerprintStatus("fixed-fingerprint").isUnverified());
    }
    @Test public void persistedInactiveVerificationSurvivesFreshStoreInstances() {
        Service service = new Service(); Backend backend = new Backend(); service.databaseBackend = backend;
        IdentityKey verified = new IdentityKey(Curve.generateKeyPair().getPublicKey());
        backend.identities = Set.of(verified); backend.statuses.put(fingerprint(verified), FingerprintStatus.createInactiveVerified());
        Account scope = account();
        assertTrue(new SQLiteAxolotlStore(scope, service).hasVerifiedFingerprintForUi("peer@example.test"));
        assertTrue(new SQLiteAxolotlStore(scope, service).hasVerifiedFingerprint("peer@example.test"));
    }
    @Test public void databaseReadFailurePropagatesToResolverAsUnavailableNotNoVerifiedKeys() {
        Service service = new Service(); service.databaseBackend = new Backend() {
            @Override public Set<IdentityKey> loadIdentityKeys(Account account, String name) { throw new IllegalStateException("fixed SQL read failure"); }
        };
        SQLiteAxolotlStore store = new SQLiteAxolotlStore(account(), service);
        ArrayDeque<Runnable> worker = new ArrayDeque<>();
        OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(worker::add, command -> {}, name -> {
            boolean verified = store.hasVerifiedFingerprintForUi(name);
            return verified ? OmemoTrustChatState.HIDDEN : OmemoTrustChatState.NO_ACTIVE_KEYS;
        }, OmemoTrustUiResolver.Trace.NONE);
        Object lease = new Object(); resolver.request("peer@example.test", lease, false); worker.remove().run();
        OmemoTrustUiResolver.Snapshot result = resolver.request("peer@example.test", lease, false);
        assertEquals(OmemoTrustUiResolver.Status.ERROR, result.status); assertEquals(OmemoTrustChatState.UNAVAILABLE, result.state);
    }
    @Test public void storeMutationInvalidatesUiBeforeDatabaseWriteAndAfterCacheEviction() {
        Service service = new Service(); Object lease = new Object(); ArrayDeque<Runnable> worker = new ArrayDeque<>();
        OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(worker::add, command -> {}, name -> OmemoTrustChatState.HIDDEN, OmemoTrustUiResolver.Trace.NONE);
        resolver.request("peer@example.test", lease, false); worker.remove().run();
        OmemoTrustUiResolver.Snapshot old = resolver.request("peer@example.test", lease, false);
        service.databaseBackend = new Backend() {
            @Override public boolean setIdentityKeyTrust(Account account, String fingerprint, FingerprintStatus status) {
                assertFalse(resolver.isCurrent(old, "peer@example.test", lease));
                return super.setIdentityKeyTrust(account, fingerprint, status);
            }
        };
        new SQLiteAxolotlStore(account(), service, resolver).setFingerprintStatus("fixed-fingerprint", FingerprintStatus.createActive(false));
        assertFalse(resolver.isCurrent(old, "peer@example.test", lease));
        assertEquals(OmemoTrustChatState.CHECKING, resolver.request("peer@example.test", lease, false).state);
    }
    @Test public void uiSummaryMatchesOldNormalizationForEveryTrustAndActivationPair() {
        for (FingerprintStatus.Trust first : FingerprintStatus.Trust.values())
        for (FingerprintStatus.Trust second : FingerprintStatus.Trust.values())
        for (boolean activeFirst : new boolean[]{false, true}) for (boolean activeSecond : new boolean[]{false, true})
        for (boolean verifiedOnly : new boolean[]{false, true}) for (boolean fetching : new boolean[]{false, true}) {
            OmemoTrustChatState.Summary summary = new OmemoTrustChatState.Summary(verifiedOnly);
            boolean usable = false, knownActive = false;
            for (FingerprintStatus raw : new FingerprintStatus[]{trust(first, activeFirst), trust(second, activeSecond)}) {
                summary.include(raw.isActive(), raw.isTrustedAndActive(), raw.isVerified());
                FingerprintStatus normalized = verifiedOnly && raw.getTrust() == FingerprintStatus.Trust.TRUSTED ? raw.toUndecided() : raw;
                if (!normalized.isActive()) continue;
                knownActive = true;
                if (normalized.isTrustedAndActive() && (!verifiedOnly || normalized.isVerified())) usable = true;
            }
            assertEquals(OmemoTrustChatState.resolve(true, usable, knownActive, fetching), summary.resolve(fetching));
        }
    }
    private FingerprintStatus trust(FingerprintStatus.Trust trust, boolean active) {
        MatrixCursor cursor = new MatrixCursor(new String[]{SQLiteAxolotlStore.TRUST, SQLiteAxolotlStore.ACTIVE, SQLiteAxolotlStore.LAST_ACTIVATION});
        cursor.addRow(new Object[]{trust.name(), active ? 1 : 0, 0L}); cursor.moveToFirst();
        try { return FingerprintStatus.fromCursor(cursor); } finally { cursor.close(); }
    }
    @Test public void newUnverifiedDeviceIsExcludedWithoutOpeningOrNormalizingTheBanner() throws Exception {
        Service service = new Service(); Backend backend = new Backend(); service.databaseBackend = backend; Account account = account();
        IdentityKey oldVerified = new IdentityKey(Curve.generateKeyPair().getPublicKey());
        IdentityKey newUnverified = new IdentityKey(Curve.generateKeyPair().getPublicKey());
        backend.identities = Set.of(oldVerified, newUnverified);
        backend.statuses.put(fingerprint(oldVerified), FingerprintStatus.createInactiveVerified());
        backend.statuses.put(fingerprint(newUnverified), FingerprintStatus.createActiveTrusted());
        AxolotlService axolotl = new AxolotlService(account, service);
        try {
            SQLiteAxolotlStore store = new SQLiteAxolotlStore(account, service);
            XmppAxolotlSession session = new XmppAxolotlSession(account, store, new SignalProtocolAddress("peer@example.test", 2), newUnverified);
            assertTrue(session.getTrust().isUnverified());
            assertFalse(mayEncrypt(axolotl, session));
            assertTrue("authoritative guard excludes it even without UI normalization", session.getTrust().isUnverified());
        } finally { axolotl.closeUiTrustResolver(); }
    }
    @Test public void trustRevocationRejectsSendingEvenWhenAnOldUiSnapshotSaysHidden() throws Exception {
        Service service = new Service(); Backend backend = new Backend(); service.databaseBackend = backend; Account account = account();
        IdentityKey verified = new IdentityKey(Curve.generateKeyPair().getPublicKey());
        IdentityKey remote = new IdentityKey(Curve.generateKeyPair().getPublicKey());
        backend.identities = Set.of(verified, remote);
        backend.statuses.put(fingerprint(verified), FingerprintStatus.createInactiveVerified());
        backend.statuses.put(fingerprint(remote), FingerprintStatus.createActiveVerified(false));
        AxolotlService axolotl = new AxolotlService(account, service);
        ArrayDeque<Runnable> worker = new ArrayDeque<>();
        OmemoTrustUiResolver ui = new OmemoTrustUiResolver(worker::add, command -> {}, name -> OmemoTrustChatState.HIDDEN, OmemoTrustUiResolver.Trace.NONE);
        Object lease = new Object(); ui.request("peer@example.test", lease, false); worker.remove().run();
        OmemoTrustUiResolver.Snapshot old = ui.request("peer@example.test", lease, false);
        try {
            SQLiteAxolotlStore store = new SQLiteAxolotlStore(account, service, ui);
            XmppAxolotlSession session = new XmppAxolotlSession(account, store, new SignalProtocolAddress("peer@example.test", 2), remote);
            assertTrue(mayEncrypt(axolotl, session));
            store.setFingerprintStatus(fingerprint(remote), FingerprintStatus.createActive(false));
            assertEquals(OmemoTrustChatState.HIDDEN, old.state); assertFalse(ui.isCurrent(old, "peer@example.test", lease));
            assertFalse(mayEncrypt(axolotl, session));
        } finally { axolotl.closeUiTrustResolver(); ui.close(); }
    }
    private boolean mayEncrypt(AxolotlService service, XmppAxolotlSession session) throws Exception {
        Method method = AxolotlService.class.getDeclaredMethod("mayEncryptToRemoteSession", XmppAxolotlSession.class);
        method.setAccessible(true); return (Boolean) method.invoke(service, session);
    }
}
