package eu.siacs.conversations.services;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import org.json.JSONArray;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Install-bound per-account push records. Failure to unwrap never enables push. */
final class FossPushStore {
    static final String FILE = "foss_push_client_v1";
    private static final String ALIAS = "librespan.foss-push-client.v1";
    private static final Object WRITE_LOCK = new Object();
    private final SharedPreferences preferences;
    interface KeySource { SecretKey get(boolean create) throws Exception; }
    private final KeySource keys;
    // A failed commit can update SharedPreferences' memory. Fence that value until a
    // synchronous commit succeeds. Entries are per preference object, shared by instances.
    private static final java.util.WeakHashMap<SharedPreferences, java.util.Set<String>> UNCERTAIN =
            new java.util.WeakHashMap<>();
    static final class StorageException extends IllegalStateException {
        StorageException(Throwable cause) { this("persist",cause); }
        StorageException(String operation, Throwable cause) { super("Unable to "+operation+" push state",cause); }
    }

    FossPushStore(final Context context) {
        this(context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE),
                FossPushStore::key);
    }

    FossPushStore(SharedPreferences preferences, KeySource keys) {
        this.preferences = preferences;
        this.keys = keys;
    }

    static final class Record {
        String accountUuid;
        String service = "";
        String mode = "";
        String distributor = "";
        String vapid = "";
        String token = "";
        String endpoint = "";
        String publicKey = "";
        String privateKey = "";
        String auth = "";
        String node = "";
        String secret = "";
        String previousService = "";
        String previousNode = "";
        String previousEndpoint = "";
        String previousToken = "";
        String previousMode = "";
        String previousDistributor = "";
        boolean pendingDisable;
        boolean pendingUnregister;
        boolean pendingDistributor;
        ArrayList<String> pendingTokens = new ArrayList<>();
        boolean pendingWake;
        boolean enabled;
        String phase;
        String failureReason = "";
        String generation;
        String confirmedGeneration = "";
        // Actual subscription incarnation; technical IQ generations do not change it.
        String subscriptionOwner = "";
        // Read provenance is in memory only. Lifecycle writes may merge ONLY concurrent
        // wake-bit/version changes when all other persisted fields are unchanged.
        String sourceState;
        boolean sourcePendingWake;
        long sourceLastWake;
        long lastWake;
        long expiresAtMillis;
        long revision;
        long renewConfirmedAt;
        boolean renewPending;
        int attempts;
    }

    Record read(final String uuid) {
        synchronized (WRITE_LOCK) {
            ensureDurable(uuid);
            final String value = preferences.getString(uuid, null);
            if (value == null) return null;
            try {
                final byte[] wire = Base64.decode(value, Base64.NO_WRAP);
                if (wire.length < 13) throw new IllegalStateException("Invalid push record");
                final byte[] iv = java.util.Arrays.copyOfRange(wire, 0, 12);
                final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keys.get(false), new GCMParameterSpec(128, iv));
                cipher.updateAAD(uuid.getBytes(StandardCharsets.UTF_8));
                final JSONObject j = new JSONObject(new String(
                        cipher.doFinal(wire, 12, wire.length - 12), StandardCharsets.UTF_8));
                final Record r = new Record();
                r.accountUuid = uuid;
                r.service = j.optString("service", "");
                r.mode = j.optString("mode", "");
                r.distributor = j.optString("distributor", "");
                r.vapid = j.optString("vapid", "");
                r.token = j.optString("token", "");
                r.endpoint = j.optString("endpoint", "");
                r.publicKey = j.optString("publicKey", "");
                r.privateKey = j.optString("privateKey", "");
                r.auth = j.optString("auth", "");
                r.node = j.optString("node", "");
                r.secret = j.optString("secret", "");
                r.previousService = j.optString("previousService", "");
                r.previousNode = j.optString("previousNode", "");
                r.previousEndpoint = j.optString("previousEndpoint", "");
                r.previousToken = j.optString("previousToken", "");
                r.previousMode = j.optString("previousMode", "");
                r.previousDistributor = j.optString("previousDistributor", "");
                r.pendingDisable = j.optBoolean("pendingDisable");
                r.pendingUnregister = j.optBoolean("pendingUnregister");
                r.pendingDistributor = j.optBoolean("pendingDistributor");
                final JSONArray tokens = j.optJSONArray("pendingTokens");
                if (tokens != null) {
                    for (int i = 0; i < tokens.length(); i++) {
                        final String token = tokens.optString(i, "");
                        if (!token.isEmpty()) r.pendingTokens.add(token);
                    }
                } else if (r.pendingDistributor && !r.previousToken.isEmpty()) {
                    r.pendingTokens.add(r.previousToken);
                }
                r.pendingWake = j.optBoolean("pendingWake");
                r.enabled = j.optBoolean("enabled");
                r.phase = j.optString("phase", "off");
                r.failureReason = j.optString("failureReason", "");
                r.generation = j.optString("generation", "");
                r.lastWake = j.optLong("lastWake");
                r.expiresAtMillis = j.optLong("expiresAtMillis");
                r.revision = j.optLong("revision");
                r.renewConfirmedAt = j.optLong("renewConfirmedAt");
                r.renewPending = j.optBoolean("renewPending");
                r.attempts = j.optInt("attempts");
                // Conservative migration: only a fully connected old record earns proof.
                r.confirmedGeneration = j.optString("confirmedGeneration",
                        "connected".equals(r.phase) && r.renewConfirmedAt > 0 ? r.generation : "");
                // Existing records derive one stable incarnation from their current generation.
                r.subscriptionOwner = j.optString("subscriptionOwner", r.generation);
                r.sourceState = lifecycleState(r);
                r.sourcePendingWake = r.pendingWake;
                r.sourceLastWake = r.lastWake;
                return r;
            } catch (final Exception e) {
                throw new StorageException("read",e);
            }
        }
    }

    Record findByToken(final String token) {
        synchronized (WRITE_LOCK) {
            if (token == null || token.length() < 20) return null;
            for (final String uuid : preferences.getAll().keySet()) {
                final Record record = read(uuid);
                if (record != null && MessageDigest.isEqual(
                        token.getBytes(StandardCharsets.UTF_8),
                        record.token.getBytes(StandardCharsets.UTF_8))) {
                    return record;
                }
            }
            return null;
        }
    }

    Record findByPreviousToken(final String token) {
        synchronized (WRITE_LOCK) {
            if (token == null || token.length() < 20) return null;
            for (final String uuid : preferences.getAll().keySet()) {
                final Record record = read(uuid);
                if (record != null && record.pendingDistributor) {
                    for (final String pending : record.pendingTokens) {
                        if (MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                                pending.getBytes(StandardCharsets.UTF_8))) return record;
                    }
                }
            }
            return null;
        }
    }

    ArrayList<Record> cancellationRecords(final String accountUuid) {
        synchronized (WRITE_LOCK) {
            final ArrayList<Record> records = new ArrayList<>();
            for (final String key : preferences.getAll().keySet()) {
                if (!key.startsWith(accountUuid + "~")) continue;
                final Record r = read(key);
                if (r != null && (r.pendingDisable || r.pendingUnregister || r.pendingDistributor))
                    records.add(r);
            }
            return records;
        }
    }

    void write(final Record r) {
        if (r == null || r.accountUuid == null) throw new IllegalArgumentException("Missing account");
        synchronized (WRITE_LOCK) {
        try {
            final Record persisted = read(r.accountUuid);
            if (persisted != null && persisted.revision != r.revision)
                throw new IllegalStateException("Concurrent push state update");
            final long nextRevision = r.revision + 1;
            final JSONObject j = encode(r, nextRevision);
            final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(true));
            cipher.updateAAD(r.accountUuid.getBytes(StandardCharsets.UTF_8));
            final byte[] ciphertext = cipher.doFinal(j.toString().getBytes(StandardCharsets.UTF_8));
            final byte[] iv = cipher.getIV();
            final byte[] wire = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, wire, 0, iv.length);
            System.arraycopy(ciphertext, 0, wire, iv.length, ciphertext.length);
            final String before = preferences.getString(r.accountUuid, null);
            boolean committed;
            try {
                committed = preferences.edit().putString(r.accountUuid,
                        Base64.encodeToString(wire, Base64.NO_WRAP)).commit();
            } catch (RuntimeException failedCommit) { committed = false; }
            if (!committed) {
                // Still under WRITE_LOCK: no newer revision can exist. Restore the prior
                // encrypted value before releasing the lock; never overwrite another writer.
                UNCERTAIN.computeIfAbsent(preferences, ignored -> new java.util.HashSet<>()).add(r.accountUuid);
                try {
                    final SharedPreferences.Editor restore = preferences.edit();
                    if (before == null) restore.remove(r.accountUuid); else restore.putString(r.accountUuid, before);
                    if (restore.commit()) UNCERTAIN.get(preferences).remove(r.accountUuid);
                } catch (RuntimeException ignored) { /* read() retains the durability fence */ }
                throw new IllegalStateException("Push commit failed");
            }
            r.revision = nextRevision;
            r.sourceState = lifecycleState(r);
            r.sourcePendingWake = r.pendingWake;
            r.sourceLastWake = r.lastWake;
        } catch (final Exception e) {
            throw new StorageException(e);
        }
        }
    }


    private void ensureDurable(String uuid) {
        final java.util.Set<String> dirty = UNCERTAIN.get(preferences);
        if (dirty == null || !dirty.contains(uuid)) return;
        final String value = preferences.getString(uuid, null);
        final SharedPreferences.Editor edit = preferences.edit();
        if (value == null) edit.remove(uuid); else edit.putString(uuid, value);
        if (!edit.commit()) throw new StorageException(new IllegalStateException("Uncertain push commit"));
        dirty.remove(uuid);
    }

    private static JSONObject encode(Record r, long revision) throws Exception {
        final JSONObject j = new JSONObject();
        j.put("service", r.service).put("mode", r.mode).put("distributor", r.distributor)
                .put("vapid", r.vapid).put("token", r.token).put("endpoint", r.endpoint)
                .put("publicKey", r.publicKey).put("privateKey", r.privateKey).put("auth", r.auth)
                .put("node", r.node).put("secret", r.secret)
                .put("previousService", r.previousService).put("previousNode", r.previousNode)
                .put("previousEndpoint", r.previousEndpoint)
                .put("previousToken", r.previousToken).put("previousMode", r.previousMode)
                .put("previousDistributor", r.previousDistributor)
                .put("pendingDisable", r.pendingDisable).put("pendingUnregister", r.pendingUnregister)
                .put("pendingDistributor", r.pendingDistributor)
                .put("pendingTokens", new JSONArray(r.pendingTokens))
                .put("pendingWake", r.pendingWake)
                .put("enabled", r.enabled).put("phase", r.phase)
                .put("failureReason", r.failureReason)
                .put("generation", r.generation).put("lastWake", r.lastWake)
                .put("expiresAtMillis", r.expiresAtMillis)
                .put("revision", revision)
                .put("renewConfirmedAt", r.renewConfirmedAt).put("renewPending", r.renewPending)
                .put("attempts", r.attempts);

        j.put("confirmedGeneration", r.confirmedGeneration).put("subscriptionOwner", r.subscriptionOwner);
        return j;
    }

    private static String lifecycleState(Record r) throws Exception {
        JSONObject j = encode(r, 0);
        j.remove("pendingWake"); j.remove("lastWake"); j.remove("revision");
        return j.toString();
    }

    /** Strict write() remains CAS. Only this named lifecycle operation merges a
     * concurrent wake change, after checking the complete non-wake read provenance. */
    void writeLifecycle(Record r) {
        synchronized (WRITE_LOCK) {
            try {
                Record latest = read(r.accountUuid);
                if (latest != null && latest.revision != r.revision) {
                    if (r.sourceState == null || !r.sourceState.equals(lifecycleState(latest)))
                        throw new IllegalStateException("Concurrent push lifecycle update");
                    if (r.enabled && r.pendingWake == r.sourcePendingWake
                            && r.lastWake == r.sourceLastWake) {
                        r.pendingWake = latest.pendingWake;
                        r.lastWake = latest.lastWake;
                    }
                    r.revision = latest.revision;
                }
                write(r);
            } catch (StorageException e) { throw e; }
            catch (Exception e) { throw new StorageException(e); }
        }
    }

    static boolean deliveryReady(Record r) {
        return r != null && r.enabled && r.generation != null && !r.generation.isEmpty()
                && r.generation.equals(r.confirmedGeneration) && !r.subscriptionOwner.isEmpty()
                && !r.token.isEmpty() && !r.endpoint.isEmpty() && !r.node.isEmpty()
                && !r.publicKey.isEmpty() && !r.privateKey.isEmpty() && !r.auth.isEmpty()
                && !r.pendingDisable && !r.pendingUnregister
                && !"NETWORK".equals(r.failureReason) && !"UNREGISTERED".equals(r.failureReason);
    }

    private static boolean sameOwner(Record a, Record b) {
        return a != null && b != null && deliveryReady(a)
                && a.accountUuid.equals(b.accountUuid)
                && !a.subscriptionOwner.isEmpty() && a.subscriptionOwner.equals(b.subscriptionOwner)
                && a.token.equals(b.token) && a.publicKey.equals(b.publicKey)
                && a.privateKey.equals(b.privateKey) && a.auth.equals(b.auth)
                && a.mode.equals(b.mode) && a.distributor.equals(b.distributor)
                && a.endpoint.equals(b.endpoint) && a.service.equals(b.service) && a.vapid.equals(b.vapid);
    }

    static final class WakeReceipt {
        final String uuid, generation, owner;
        final long version;
        final boolean wasPending;
        WakeReceipt(Record r, boolean wasPending) {
            uuid = r.accountUuid; generation = r.generation; owner = r.subscriptionOwner; version = r.lastWake;
            this.wasPending = wasPending;
        }
    }

    WakeReceipt acceptWake(Record authenticated, long now) {
        synchronized (WRITE_LOCK) {
            Record latest = read(authenticated.accountUuid);
            if (!sameOwner(authenticated, latest) || !deliveryReady(latest)) return null;
            boolean pending = latest.pendingWake;
            latest.lastWake = Math.max(now, latest.lastWake + 1);
            latest.pendingWake = true;
            write(latest);
            return new WakeReceipt(latest, pending);
        }
    }

    enum WakeConfirmation { CONFIRMED, ALREADY_CONFIRMED, NEWER_WAKE_PENDING, STALE, STORAGE_ERROR }

    WakeConfirmation confirmWake(String uuid, String generation, long version) {
        return finishWake(uuid,generation,version);
    }

    // A disabled account discards its own observed wake without claiming XMPP liveness.
    WakeConfirmation discardWake(String uuid, String generation, long version) {
        return finishWake(uuid,generation,version);
    }

    private WakeConfirmation finishWake(String uuid, String generation, long version) {
        synchronized (WRITE_LOCK) {
            try {
                Record latest = read(uuid);
                if (latest == null || !latest.enabled || !generation.equals(latest.generation))
                    return WakeConfirmation.STALE;
                if (latest.lastWake != version)
                    return latest.pendingWake && latest.lastWake > version
                            ? WakeConfirmation.NEWER_WAKE_PENDING : WakeConfirmation.STALE;
                if (!latest.pendingWake) return WakeConfirmation.ALREADY_CONFIRMED;
                latest.pendingWake = false;
                write(latest);
                return WakeConfirmation.CONFIRMED;
            } catch (RuntimeException failure) {
                return WakeConfirmation.STORAGE_ERROR;
            }
        }
    }

    static SecretKey key(final boolean create) throws Exception {
        final KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) {
            return ((KeyStore.SecretKeyEntry) store.getEntry(ALIAS, null)).getSecretKey();
        }
        if (!create) throw new IllegalStateException("Push key unavailable");
        final KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }
}
