package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.PushGatewayProtocol;
import im.conversations.android.xmpp.model.stanza.Iq;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Actual endpoint -> disco -> registration -> XEP-0357 callbacks, with controlled IQ replies. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class FossPushRenewalPathTest {
    void initializeWork(android.content.Context c) {
        try { androidx.work.WorkManager.getInstance(c); }
        catch(IllegalStateException absent) { androidx.work.WorkManager.initialize(c,new androidx.work.Configuration.Builder().build()); }
    }
    @Test public void unchangedEndpointAndRenewalKeepAvailabilityThroughEveryIqStage()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());initializeWork(f.context);

        FossPushReceptionTest.Payload payload=new FossPushReceptionTest.Payload("{\"type\":\"wakeup\",\"v\":1}");payload.install(f,r);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=account;
        PushManagementService manager=new PushManagementService(service,f.store);
        manager.onEndpoint(r.token,r.endpoint);assertEquals("connecting",f.store.read(r.accountUuid).phase);assertTrue(manager.available(account));
        FossPushReceptionTest.ContextSpy context=new FossPushReceptionTest.ContextSpy(f.context);
        assertTrue(PushManagementService.receiveWake(context,r.token,payload.body,f.store).locallyAccepted());assertTrue(manager.consumePendingWake(account));
        Iq disco=service.result(0);disco.setFrom(Jid.of(r.service));disco.addChild("query","http://jabber.org/protocol/disco#info").addChild("feature").setAttribute("var",Namespace.PUSH);
        service.callbacks.get(0).accept(disco);assertEquals(2,service.requests.size());
        Iq registered=service.result(1);registered.setFrom(Jid.of(r.service));registered.addChild("registered",PushGatewayProtocol.NAMESPACE).setAttribute("node","0123456789abcdef");registered.findChild("registered",PushGatewayProtocol.NAMESPACE).setAttribute("secret","fixture-secret");
        service.callbacks.get(1).accept(registered);assertEquals("enabling",f.store.read(r.accountUuid).phase);assertTrue(manager.available(account));assertTrue(manager.consumePendingWake(account));
        assertTrue(PushManagementService.receiveWake(context,r.token,payload.body,f.store).locallyAccepted());
        service.callbacks.get(2).accept(service.result(2));assertEquals("connected",f.store.read(r.accountUuid).phase);assertTrue(manager.available(account));
        manager.onRenewal(r.accountUuid,r.generation);assertEquals("connecting",f.store.read(r.accountUuid).phase);assertTrue(manager.available(account));assertTrue(manager.consumePendingWake(account));
    }
    @Test public void firstRegistrationHasNoProofUntilEnableResult()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());initializeWork(f.context);
        r.confirmedGeneration="";r.phase="connecting";f.store.write(r);
        FossPushReceptionTest.Payload payload=new FossPushReceptionTest.Payload("{\"type\":\"wakeup\",\"v\":1}");payload.install(f,r);
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=account;PushManagementService manager=new PushManagementService(service,f.store);
        manager.onEndpoint(r.token,r.endpoint);assertFalse(manager.available(account));
        Iq disco=service.result(0);disco.setFrom(Jid.of(r.service));disco.addChild("query","http://jabber.org/protocol/disco#info").addChild("feature").setAttribute("var",Namespace.PUSH);service.callbacks.get(0).accept(disco);
        Iq registered=service.result(1);registered.setFrom(Jid.of(r.service));registered.addChild("registered",PushGatewayProtocol.NAMESPACE).setAttribute("node","0123456789abcdef");registered.findChild("registered",PushGatewayProtocol.NAMESPACE).setAttribute("secret","fixture-secret");service.callbacks.get(1).accept(registered);
        assertFalse(manager.available(account));service.callbacks.get(2).accept(service.result(2));assertTrue(manager.available(account));
    }
    @Test public void endpointChangeAndDisableRetireTheConfirmedOwner()throws Exception{
        FossPushReliabilityFixture f=new FossPushReliabilityFixture();FossPushReliabilityFixture.Online account=new FossPushReliabilityFixture.Online();FossPushStore.Record r=f.ready(account.getUuid());initializeWork(f.context);
        account.online=false;
        FossPushReliabilityFixture.Service service=new FossPushReliabilityFixture.Service();service.boundAccount=account;PushManagementService manager=new PushManagementService(service,f.store);
        manager.onEndpoint(r.token,"https://push.example.test/replacement");FossPushStore.Record changed=f.store.read(r.accountUuid);assertNotEquals(r.generation,changed.generation);assertEquals("",changed.confirmedGeneration);assertFalse(manager.available(account));assertNull(f.store.acceptWake(r,100));
        manager.disconnect(account);assertFalse(f.store.read(r.accountUuid).enabled);assertFalse(manager.consumePendingWake(account));assertNull(f.store.acceptWake(changed,101));
    }

}
