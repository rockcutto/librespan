package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;
import android.database.Cursor;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xmpp.Jid;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.whispersystems.libsignal.IdentityKey;
import org.whispersystems.libsignal.ecc.Curve;

@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE,sdk=28)
public class OmemoTrustNormalizationSqlTest {
    static Account owner() { return new Account(Jid.of("owner@example.test"),"fixture"); }
    static IdentityKey key() { return new IdentityKey(Curve.generateKeyPair().getPublicKey()); }
    @Test public void conditionalUpdatePreservesVerificationCompromiseActivationAndAccountScope() {
        try (var backend=new OmemoNormalizationBackend()) {
            Account a=owner(),other=owner(); String name="peer@example.test";
            IdentityKey anchor=key(),blind=key(),x509=key(),bad=key(),own=key(),foreign=key();
            backend.put(a,name,anchor,FingerprintStatus.createInactiveVerified());
            backend.put(a,name,blind,FingerprintStatus.createActiveTrusted().toInactive());
            backend.put(a,name,x509,FingerprintStatus.createActiveVerified(true));
            backend.put(a,name,bad,FingerprintStatus.createActiveTrusted());
            backend.db.execSQL("UPDATE identities SET trust='COMPROMISED' WHERE fingerprint=?",new Object[]{OmemoNormalizationBackend.fingerprint(bad)});
            backend.put(a,a.getJid().asBareJid().toString(),own,FingerprintStatus.createActiveTrusted());
            backend.put(other,name,foreign,FingerprintStatus.createActiveTrusted());
            backend.db.execSQL("UPDATE identities SET last_activation=123 WHERE fingerprint=?",new Object[]{OmemoNormalizationBackend.fingerprint(blind)});
            assertEquals(1,backend.normalizeVerifiedContactTrust(a,null));
            assertEquals(FingerprintStatus.Trust.UNDECIDED,backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(blind)).getTrust());
            assertFalse(backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(blind)).isActive());
            try(Cursor c=backend.db.rawQuery("SELECT last_activation FROM identities WHERE fingerprint=?",new String[]{OmemoNormalizationBackend.fingerprint(blind)})) {assertTrue(c.moveToFirst());assertEquals(123,c.getLong(0));}
            assertTrue(backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(anchor)).isVerified());
            assertEquals(FingerprintStatus.Trust.VERIFIED_X509,backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(x509)).getTrust());
            assertTrue(backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(bad)).isCompromised());
            assertTrue(backend.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(own)).isTrusted());
            assertTrue(backend.getFingerprintStatus(other,OmemoNormalizationBackend.fingerprint(foreign)).isTrusted());
            assertEquals(0,backend.normalizeVerifiedContactTrust(a,null));
        }
    }
    @Test public void keylessPreverificationAndOtherContactsCannotAnchorNormalization() {
        try(var b=new OmemoNormalizationBackend()) {
            Account a=owner(); IdentityKey blind=key();String name="peer@example.test";
            b.put(a,name,blind,FingerprintStatus.createActiveTrusted());
            b.storePreVerification(a,name,"preverified",FingerprintStatus.createActiveVerified(false));
            b.put(a,"other@example.test",key(),FingerprintStatus.createActiveVerified(false));
            assertEquals(0,b.normalizeVerifiedContactTrust(a,name));
            assertTrue(b.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(blind)).isTrusted());
        }
    }
    @Test public void sharedFingerprintAliasesFollowTheExistingAccountFingerprintTrustScope() {
        try(var b=new OmemoNormalizationBackend()) {
            Account a=owner();IdentityKey same=key();String name="peer@example.test";
            b.put(a,name,key(),FingerprintStatus.createActiveVerified(false));
            b.put(a,name,same,FingerprintStatus.createActiveTrusted());b.put(a,"alias@example.test",same,FingerprintStatus.createActiveTrusted());
            assertEquals(2,b.normalizeVerifiedContactTrust(a,name));
            try(Cursor c=b.db.rawQuery("SELECT trust FROM identities WHERE fingerprint=?",new String[]{OmemoNormalizationBackend.fingerprint(same)})) {
                while(c.moveToNext())assertEquals("UNDECIDED",c.getString(0));
            }
        }
    }
    @Test public void aNewerVerifiedOrCompromisedValueIsNeverOverwrittenByNormalization() {
        for(String status:new String[]{"VERIFIED","VERIFIED_X509","COMPROMISED"}) try(var b=new OmemoNormalizationBackend()) {
            Account a=owner();String name="peer@example.test";IdentityKey old=key();
            b.put(a,name,key(),FingerprintStatus.createInactiveVerified());b.put(a,name,old,FingerprintStatus.createActiveTrusted());
            // A writer wins after an obsolete normalizer would have read TRUSTED, before its UPDATE.
            b.db.execSQL("UPDATE identities SET trust=? WHERE fingerprint=?",new Object[]{status,OmemoNormalizationBackend.fingerprint(old)});
            assertEquals(0,b.normalizeVerifiedContactTrust(a,name));
            assertEquals(status,b.getFingerprintStatus(a,OmemoNormalizationBackend.fingerprint(old)).getTrust().name());
        }
    }
}
