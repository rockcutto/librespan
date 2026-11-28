package eu.siacs.conversations.xmpp;

import static org.junit.Assert.*;
import android.app.Application;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.services.XmppConnectionService;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Real callback registry and send path. Timeout firing is explicit, never wall-clock scheduled. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class IqCallbackOwnershipTest {
    static class Service extends XmppConnectionService { Service(){attachBaseContext(RuntimeEnvironment.getApplication());} }
    final Account account=new Account(Jid.of("fixture@example.test/device"),"fixture");
    final XmppConnection connection=new XmppConnection(account,new Service());
    Object registry() throws Exception {Field f=XmppConnection.class.getDeclaredField("packetCallbacks");f.setAccessible(true);return f.get(connection);}
    Object call(String name,Class<?>[] types,Object... args)throws Exception{Method m=XmppConnection.class.getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(connection,args);}
    void timeout(Iq request)throws Exception{call("timeoutIq",new Class<?>[]{Iq.class},request);}
    @SuppressWarnings("unchecked") Consumer<Iq> take(Iq response)throws Exception{return (Consumer<Iq>)call("getIqPacketReceivedCallback",new Class<?>[]{Iq.class},response);}
    Iq request(){Iq q=new Iq(Iq.Type.GET);q.setId(java.util.UUID.randomUUID().toString());return q;}
    Iq response(Iq request){Iq r=new Iq(Iq.Type.RESULT);r.setId(request.getId());return r;}
    @Test public void timeoutRunsOutsideRegistryAndCanSendAnotherIq()throws Exception{
        final Object registry=registry();AtomicInteger calls=new AtomicInteger();Iq q=request();
        connection.sendIqPacket(q,r->{assertFalse(Thread.holdsLock(registry));calls.incrementAndGet();connection.sendIqPacket(request(),ignored->{});});
        timeout(q);timeout(q);assertEquals(1,calls.get());assertNull(take(response(q)));
    }
    @Test public void resultTimeoutAndConnectionClearHaveOneOwner()throws Exception{
        AtomicInteger calls=new AtomicInteger();Iq q=request();connection.sendIqPacket(q,r->calls.incrementAndGet());
        Consumer<Iq> callback=take(response(q));assertNotNull(callback);timeout(q);call("clearIqCallbacks",new Class<?>[0]);callback.accept(response(q));assertEquals(1,calls.get());
        Iq q2=request();connection.sendIqPacket(q2,r->calls.incrementAndGet());timeout(q2);call("clearIqCallbacks",new Class<?>[0]);assertNull(take(response(q2)));assertEquals(2,calls.get());
    }
    @Test public void staleTimeoutCannotRemoveAReusedId()throws Exception{
        Iq old=request(),current=request();current.setId(old.getId());AtomicInteger calls=new AtomicInteger();connection.sendIqPacket(old,r->fail("old callback"));connection.sendIqPacket(current,r->calls.incrementAndGet());timeout(old);Consumer<Iq> callback=take(response(current));assertNotNull(callback);callback.accept(response(current));assertEquals(1,calls.get());
    }
    @Test public void controlledOldLockInversionCompletesWithoutDeadlock()throws Exception{
        Object pushMonitor=new Object(),registry=registry();CountDownLatch held=new CountDownLatch(1),callbackEntered=new CountDownLatch(1);AtomicReference<Throwable> failure=new AtomicReference<>();Iq q=request();
        connection.sendIqPacket(q,r->{callbackEntered.countDown();synchronized(pushMonitor){assertFalse(Thread.holdsLock(registry));}});
        Thread sender=new Thread(()->{try{synchronized(pushMonitor){held.countDown();assertTrue(callbackEntered.await(2,TimeUnit.SECONDS));connection.sendIqPacket(request(),ignored->{});}}catch(Throwable e){failure.set(e);}});
        Thread timer=new Thread(()->{try{assertTrue(held.await(2,TimeUnit.SECONDS));timeout(q);}catch(Throwable e){failure.set(e);}});
        sender.setDaemon(true);timer.setDaemon(true);sender.start();timer.start();sender.join(3000);timer.join(3000);assertFalse(sender.isAlive());assertFalse(timer.isAlive());assertNull(failure.get());
    }
    @Test public void simultaneousResultAndTimeoutCompleteOnce()throws Exception{
        AtomicInteger calls=new AtomicInteger();CountDownLatch gate=new CountDownLatch(1);AtomicReference<Throwable> failure=new AtomicReference<>();Iq q=request();connection.sendIqPacket(q,r->calls.incrementAndGet());
        Thread result=new Thread(()->{try{assertTrue(gate.await(2,TimeUnit.SECONDS));Consumer<Iq> c=take(response(q));if(c!=null)c.accept(response(q));}catch(Throwable e){failure.set(e);}});
        Thread timer=new Thread(()->{try{assertTrue(gate.await(2,TimeUnit.SECONDS));timeout(q);}catch(Throwable e){failure.set(e);}});
        result.start();timer.start();gate.countDown();result.join(3000);timer.join(3000);assertFalse(result.isAlive());assertFalse(timer.isAlive());assertNull(failure.get());assertEquals(1,calls.get());
    }
    @Test public void spoofedSenderKeepsOwnerAndValidResultCancelsTimer()throws Exception{
        Iq q=request();q.setTo(Jid.of("gateway.example.test"));AtomicInteger calls=new AtomicInteger();connection.sendIqPacket(q,r->calls.incrementAndGet(),3600L);
        Object value=((java.util.Map<?,?>)registry()).get(q.getId());android.util.Pair<?,?> entry=(android.util.Pair<?,?>)value;android.util.Pair<?,?> delivery=(android.util.Pair<?,?>)entry.second;java.util.concurrent.ScheduledFuture<?> timer=(java.util.concurrent.ScheduledFuture<?>)delivery.second;
        Iq spoof=response(q);spoof.setFrom(Jid.of("other.example.test"));assertNull(take(spoof));assertFalse(timer.isCancelled());
        Iq valid=response(q);valid.setFrom(Jid.of("gateway.example.test"));Consumer<Iq> callback=take(valid);assertNotNull(callback);assertTrue(timer.isCancelled());callback.accept(valid);timeout(q);assertEquals(1,calls.get());
    }

}
