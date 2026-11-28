package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ComponentName;
import android.util.Base64;
import eu.siacs.conversations.xmpp.WebPushCrypto;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushReceptionTest {
    static class ContextSpy extends ContextWrapper {
        int starts,acks;boolean deny;Intent lastAck;
        ContextSpy(Context c){super(c);}
        @Override public Context getApplicationContext(){return this;}
        @Override public ComponentName startForegroundService(Intent intent){starts++;if(deny)throw new IllegalStateException("controlled platform denial");return intent.getComponent();}
        @Override public void sendBroadcast(Intent intent){acks++;lastAck=intent;}
    }
    static byte[] concat(byte[]...parts){java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();for(byte[] p:parts)out.write(p,0,p.length);return out.toByteArray();}
    static byte[] hmac(byte[] key,byte[] data)throws Exception{Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(data);}
    static class Payload {
        final WebPushCrypto.Keys client=WebPushCrypto.generate();final byte[] body;
        Payload(String text)throws Exception{
            KeyPairGenerator g=KeyPairGenerator.getInstance("EC");g.initialize(new ECGenParameterSpec("secp256r1"));KeyPair sender=g.generateKeyPair();
            byte[] senderKey=WebPushCrypto.encodePublicKey((ECPublicKey)sender.getPublic()),salt=new byte[16];Arrays.fill(salt,(byte)7);
            KeyAgreement ecdh=KeyAgreement.getInstance("ECDH");ecdh.init(sender.getPrivate());ecdh.doPhase(WebPushCrypto.decodePublicKey(client.publicKey),true);
            byte[] info=concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII),client.publicKey,senderKey);
            byte[] ikm=hmac(hmac(client.auth,ecdh.generateSecret()),concat(info,new byte[]{1})),prk=hmac(salt,ikm);
            byte[] cek=Arrays.copyOf(hmac(prk,concat("Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII),new byte[]{1})),16);
            byte[] nonce=Arrays.copyOf(hmac(prk,concat("Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII),new byte[]{1})),12);
            Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(cek,"AES"),new GCMParameterSpec(128,nonce));
            byte[] encrypted=c.doFinal(concat(text.getBytes(StandardCharsets.UTF_8),new byte[]{2}));
            body=ByteBuffer.allocate(86+encrypted.length).put(salt).putInt(4096).put((byte)65).put(senderKey).put(encrypted).array();
        }
        void install(FossPushReliabilityFixture f,FossPushStore.Record r){
            r.privateKey=Base64.encodeToString(client.privateKeyPkcs8,Base64.NO_WRAP);r.publicKey=Base64.encodeToString(client.publicKey,Base64.URL_SAFE|Base64.NO_WRAP);r.auth=Base64.encodeToString(client.auth,Base64.URL_SAFE|Base64.NO_WRAP);f.store.write(r);
        }
    }
    Intent message(FossPushStore.Record r,byte[] body){return new Intent("org.unifiedpush.android.connector.MESSAGE").putExtra("token",r.token).putExtra("id","fixture-id").putExtra("bytesMessage",body);}
    @Test public void sameConfirmedOwnerAcceptsRealEncryptedPayloadWhileRenewing()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("{\"type\":\"wakeup\",\"v\":1}");p.install(f,r);ContextSpy c=new ContextSpy(f.context);
        for(String phase:new String[]{"connecting","enabling"}){r=f.store.read(r.accountUuid);r.phase=phase;f.store.write(r);assertTrue(PushManagementService.receiveWake(c,r.token,p.body,f.store).locallyAccepted());assertTrue(f.other().read(r.accountUuid).pendingWake);}
    }
    @Test public void deniedStartIsStillAcceptedDurablyAndExternalAckIsReceipt()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("{\"type\":\"wakeup\",\"v\":1}");p.install(f,r);ContextSpy c=new ContextSpy(f.context);c.deny=true;
        assertEquals(PushManagementService.WakeResult.ACCEPTED_DEFERRED,FossPushConnectorReceiver.handleMessage(c,r,message(r,p.body),f.store));
        assertTrue(f.other().read(r.accountUuid).pendingWake);assertEquals(1,c.acks);assertEquals("fixture-id",c.lastAck.getStringExtra("id"));assertEquals(r.distributor,c.lastAck.getPackage());
    }
    @Test public void storageFailureIsNotAcceptedEvenThoughProtocolRequiresReceiptAck()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("{\"type\":\"wakeup\",\"v\":1}");p.install(f,r);ContextSpy c=new ContextSpy(f.context);f.failures.set(1);
        PushManagementService.WakeResult result=FossPushConnectorReceiver.handleMessage(c,r,message(r,p.body),f.store);
        assertEquals(PushManagementService.WakeResult.STORAGE_ERROR,result);assertFalse(result.locallyAccepted());assertFalse(f.other().read(r.accountUuid).pendingWake);assertEquals(0,c.starts);assertEquals(1,c.acks);
    }
    @Test public void invalidPayloadDoesNotStartServiceButKnownRouteIsAcknowledged()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("invalid-payload");p.install(f,r);ContextSpy c=new ContextSpy(f.context);
        assertEquals(PushManagementService.WakeResult.INVALID,FossPushConnectorReceiver.handleMessage(c,r,message(r,p.body),f.store));assertEquals(1,c.acks);assertEquals(0,c.starts);assertFalse(f.store.read(r.accountUuid).pendingWake);
    }
    @Test public void initialRevokedAndOldTokenDoNotAcquireReadiness()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("{\"type\":\"wakeup\",\"v\":1}");p.install(f,r);ContextSpy c=new ContextSpy(f.context);
        r=f.store.read(r.accountUuid);r.confirmedGeneration="";f.store.write(r);assertEquals(PushManagementService.WakeResult.STALE,PushManagementService.receiveWake(c,r.token,p.body,f.store));
        r=f.store.read(r.accountUuid);r.confirmedGeneration=r.generation;r.enabled=false;f.store.write(r);assertEquals(PushManagementService.WakeResult.STALE,PushManagementService.receiveWake(c,r.token,p.body,f.store));
        assertEquals(PushManagementService.WakeResult.STALE,PushManagementService.receiveWake(c,"obsolete-token-with-more-than-twenty-characters",p.body,f.store));assertEquals(0,c.starts);
    }
    @Test public void embeddedHasNoExternalAckAndOversizedUtf8IdIsNotAcknowledged()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload p=new Payload("{\"type\":\"wakeup\",\"v\":1}");p.install(f,r);r.mode="embedded";r.distributor="";f.store.write(r);ContextSpy c=new ContextSpy(f.context);
        FossPushConnectorReceiver.handleMessage(c,r,message(r,p.body),f.store);assertEquals(0,c.acks);
        r=f.store.read(r.accountUuid);r.mode="external";r.distributor="test.distributor";f.store.write(r);StringBuilder id=new StringBuilder();for(int i=0;i<51;i++)id.append('я');
        FossPushConnectorReceiver.handleMessage(c,r,message(r,p.body).putExtra("id",id.toString()),f.store);assertEquals(0,c.acks);
    }
    @Test public void admissionUsesSuccessfulStartAndMonotonicTimeOnly() {
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();long[] elapsed={10};int[] calls={0};boolean[] deny={true};
        FossPushWakeStarter starter=new FossPushWakeStarter(()->elapsed[0],(context,intent)->{calls[0]++;if(deny[0])throw new IllegalStateException("controlled");});
        assertEquals(FossPushWakeStarter.Start.DENIED,starter.start(f.context,f.store.acceptWake(r,100)));
        deny[0]=false;assertEquals(FossPushWakeStarter.Start.REQUESTED,starter.start(f.context,f.store.acceptWake(r,101)));
        for(int i=0;i<50;i++)assertEquals(FossPushWakeStarter.Start.COALESCED,starter.start(f.context,f.store.acceptWake(r,1))); // wall clock jumped backwards
        assertEquals(2,calls[0]);elapsed[0]+=5000;assertEquals(FossPushWakeStarter.Start.REQUESTED,starter.start(f.context,f.store.acceptWake(r,1)));assertEquals(3,calls[0]);
        FossPushStore.Record fresh=f.store.read(r.accountUuid);f.store.confirmWake(r.accountUuid,r.generation,fresh.lastWake);
        assertEquals(FossPushWakeStarter.Start.REQUESTED,starter.start(f.context,f.store.acceptWake(r,2)));assertEquals(4,calls[0]);
    }
    @Test public void unavailableDiagnosticStorageDoesNotPreventRealAuthenticatedReception()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushStore.Record r=f.ready();Payload payload=new Payload("{\"type\":\"wakeup\",\"v\":1}");payload.install(f,r);
        ContextSpy c=new ContextSpy(f.context){@Override public android.content.SharedPreferences getSharedPreferences(String name,int mode){if(name.equals("push_delivery_diagnostics_v1"))throw new IllegalStateException("controlled");return super.getSharedPreferences(name,mode);}};
        assertTrue(PushManagementService.receiveWake(c,r.token,payload.body,f.store).locallyAccepted());assertTrue(f.other().read(r.accountUuid).pendingWake);assertEquals(1,c.starts);
    }

}
