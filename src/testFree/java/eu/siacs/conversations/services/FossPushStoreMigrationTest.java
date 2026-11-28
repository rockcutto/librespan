package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushStoreMigrationTest {
    void removeNewProof(FossPushReliabilityFixture f,FossPushStore.Record r)throws Exception{ removeFields(f,r,"confirmedGeneration"); }
    void removeFields(FossPushReliabilityFixture f,FossPushStore.Record r,String... fields)throws Exception{
        byte[] wire=Base64.decode(f.raw.getString(r.accountUuid,null),Base64.NO_WRAP);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,f.keys.get(false),new GCMParameterSpec(128,Arrays.copyOfRange(wire,0,12)));c.updateAAD(r.accountUuid.getBytes(StandardCharsets.UTF_8));
        JSONObject json=new JSONObject(new String(c.doFinal(wire,12,wire.length-12),StandardCharsets.UTF_8));for(String field:fields)json.remove(field);
        c.init(Cipher.ENCRYPT_MODE,f.keys.get(true));c.updateAAD(r.accountUuid.getBytes(StandardCharsets.UTF_8));byte[] encrypted=c.doFinal(json.toString().getBytes(StandardCharsets.UTF_8)),out=new byte[12+encrypted.length];System.arraycopy(c.getIV(),0,out,0,12);System.arraycopy(encrypted,0,out,12,encrypted.length);assertTrue(f.raw.edit().putString(r.accountUuid,Base64.encodeToString(out,Base64.NO_WRAP)).commit());
    }
    @Test public void onlyFullyConnectedLegacyRecordMigratesAsConfirmed()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();removeNewProof(f,r);assertTrue(FossPushStore.deliveryReady(f.other().read(r.accountUuid)));
        for(String phase:new String[]{"connecting","enabling","error"}){r=f.store.read(r.accountUuid);r.phase=phase;f.store.write(r);removeNewProof(f,r);assertFalse(FossPushStore.deliveryReady(f.other().read(r.accountUuid)));}
    }
    @Test public void explicitClearedProofNeverFallsBackToOldRenewalTimestamp()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();r.confirmedGeneration="";r.renewConfirmedAt=100;f.store.write(r);assertFalse(FossPushStore.deliveryReady(f.other().read(r.accountUuid)));
    }
    @Test public void p12RecordWithoutSubscriptionOwnerMigratesAndSurvivesTechnicalGenerationChange()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();removeFields(f,r,"subscriptionOwner");FossPushStore.Record loaded=f.other().read(r.accountUuid);assertEquals(r.generation,loaded.subscriptionOwner);
        loaded.generation="technical-retry";loaded.confirmedGeneration=loaded.generation;f.store.writeLifecycle(loaded);FossPushStore.Record restored=f.other().read(r.accountUuid);assertEquals(r.generation,restored.subscriptionOwner);assertTrue(FossPushStore.deliveryReady(restored));
    }

}
