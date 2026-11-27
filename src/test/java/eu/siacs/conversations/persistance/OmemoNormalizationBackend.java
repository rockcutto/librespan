package eu.siacs.conversations.persistance;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.utils.CryptoHelper;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.IdentityKeyPair;
import org.whispersystems.libsignal.SignalProtocolAddress;
import org.whispersystems.libsignal.state.SessionRecord;

/** SQLite test driver: executes the exact production normalization selection, args and values.
 * SQLCipher/Keystore are deliberately not emulated. All Store, service and message callers are real.
 */
public class OmemoNormalizationBackend extends DatabaseBackendStub implements AutoCloseable {
    public final SQLiteDatabase db = SQLiteDatabase.create(null);
    public final AtomicInteger reads = new AtomicInteger(), normalizations = new AtomicInteger();
    public Runnable beforeNormalize, beforeIdentityRead;
    public BiConsumer<String, FingerprintStatus> afterStatusRead;
    public IdentityKeyPair ownIdentity;
    private final Map<SignalProtocolAddress, byte[]> ratchets = new HashMap<>();
    public OmemoNormalizationBackend() {
        db.execSQL("CREATE TABLE identities(account TEXT,name TEXT,ownkey INTEGER,fingerprint TEXT,key TEXT,"
                + "trust TEXT,active INTEGER,last_activation INTEGER,UNIQUE(account,name,fingerprint))");
    }
    public static String fingerprint(IdentityKey key) { return CryptoHelper.bytesToHex(key.getPublicKey().serialize()); }
    public void put(Account account, String name, IdentityKey key, FingerprintStatus status) {
        ContentValues values = status.toContentValues();
        values.put("account", account.getUuid()); values.put("name", name); values.put("ownkey", 0);
        values.put("fingerprint", fingerprint(key)); values.put("key", Base64.encodeToString(key.serialize(), Base64.NO_WRAP));
        if (!values.containsKey("last_activation")) values.put("last_activation", 0L);
        db.insertWithOnConflict("identities", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }
    @Override public Set<IdentityKey> loadIdentityKeys(Account account, String name) {
        reads.incrementAndGet(); if (beforeIdentityRead != null) beforeIdentityRead.run(); Set<IdentityKey> keys = new HashSet<>();
        try (Cursor c = db.query("identities", new String[]{"key"}, "account=? AND name=? AND ownkey=0 AND key IS NOT NULL", new String[]{account.getUuid(),name}, null,null,null)) {
            while (c.moveToNext()) try { keys.add(new IdentityKey(Base64.decode(c.getString(0),Base64.DEFAULT),0)); }
            catch (org.whispersystems.libsignal.InvalidKeyException e) { throw new AssertionError(e); }
        }
        return keys;
    }
    @Override public FingerprintStatus getFingerprintStatus(Account account, String fingerprint) {
        reads.incrementAndGet(); FingerprintStatus status;
        try (Cursor c = db.query("identities", null, "account=? AND fingerprint=?", new String[]{account.getUuid(),fingerprint},null,null,null)) {
            status = c.moveToFirst() ? FingerprintStatus.fromCursor(c) : null;
        }
        if (afterStatusRead != null) afterStatusRead.accept(fingerprint,status);
        return status;
    }
    @Override public boolean setIdentityKeyTrust(Account account, String fingerprint, FingerprintStatus status) {
        db.beginTransaction();
        try {
            boolean changed=db.update("identities",status.toContentValues(),"account=? AND fingerprint=?",new String[]{account.getUuid(),fingerprint}) == 1;
            normalizeVerifiedContactTrust(account,null);db.setTransactionSuccessful();return changed;
        } finally {db.endTransaction();}
    }
    @Override public int normalizeVerifiedContactTrust(Account account, String name) {
        normalizations.incrementAndGet(); if (beforeNormalize != null) beforeNormalize.run();
        return db.update("identities", DatabaseBackendImpl.verifiedContactNormalizationValues(),
                DatabaseBackendImpl.verifiedContactNormalizationSelection(name != null), DatabaseBackendImpl.verifiedContactNormalizationArgs(account,name));
    }
    @Override public void storeIdentityKey(Account account, String name, IdentityKey key, FingerprintStatus status) {
        db.beginTransaction();
        try {put(account,name,key,status);normalizeVerifiedContactTrust(account,name);db.setTransactionSuccessful();}
        finally {db.endTransaction();}
    }
    @Override public void storePreVerification(Account account, String name, String fingerprint, FingerprintStatus status) {
        ContentValues v = status.toContentValues(); v.put("account",account.getUuid());v.put("name",name);v.put("ownkey",0);v.put("fingerprint",fingerprint);
        db.insertWithOnConflict("identities",null,v,SQLiteDatabase.CONFLICT_REPLACE);
    }
    @Override public List<Integer> getSubDeviceSessions(Account account, SignalProtocolAddress address) { return List.of(); }
    @Override public List<String> getKnownSignalAddresses(Account account) { return List.of(); }
    @Override public IdentityKeyPair loadOwnIdentityKeyPair(Account account) { return ownIdentity; }
    @Override public void storeOwnIdentityKeyPair(Account account, IdentityKeyPair pair) { ownIdentity = pair; }
    @Override public void storeSession(Account account, SignalProtocolAddress address, SessionRecord record) { ratchets.put(address,record.serialize()); }
    @Override public SessionRecord loadSession(Account account, SignalProtocolAddress address) {
        byte[] bytes=ratchets.get(address); if(bytes==null)return null;
        try { return new SessionRecord(bytes); } catch(java.io.IOException e) { throw new AssertionError(e); }
    }
    @Override public boolean containsSession(Account account, SignalProtocolAddress address) { return ratchets.containsKey(address); }
    @Override public void resetOwnAxolotlStateForRestore(Account account) { ratchets.clear(); }
    public void close() { db.close(); }
}
