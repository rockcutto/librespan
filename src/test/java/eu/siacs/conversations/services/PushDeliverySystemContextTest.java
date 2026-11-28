package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.ActivityManager;
import android.app.Application;
import android.app.Notification;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;
import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class PushDeliverySystemContextTest {
    static class Scoped extends ContextWrapper {
        final String prefix="diag-"+UUID.randomUUID();boolean noSystems,denySystems,failStorage;int systemReads;
        Scoped(){super(RuntimeEnvironment.getApplication());}
        @Override public Context getApplicationContext(){return this;}
        @Override public Object getSystemService(String name){systemReads++;if(denySystems)throw new SecurityException("controlled");return noSystems?null:super.getSystemService(name);}
        @Override public SharedPreferences getSharedPreferences(String name,int mode){if(failStorage)throw new IllegalStateException("controlled");return super.getSharedPreferences(prefix+name,mode);}
    }
    static String read(Context c)throws Exception{AtomicReference<String> out=new AtomicReference<>();CountDownLatch ready=new CountDownLatch(1);PushDeliveryDiagnostics.readAsync(c,text->{out.set(text);ready.countDown();});assertTrue(ready.await(3,TimeUnit.SECONDS));return out.get();}
    static void flush(Context c)throws Exception{ExecutorService bg=Executors.newSingleThreadExecutor();try{bg.submit(()->{try{Method m=PushDeliveryDiagnostics.class.getDeclaredMethod("flush",Context.class);m.setAccessible(true);m.invoke(null,c);}catch(Exception e){throw new AssertionError(e);}}).get(3,TimeUnit.SECONDS);}finally{bg.shutdownNow();}}
    @Test public void eventContextIsCapturedBeforeScreenChangesAndFlushDoesNotQuerySystems()throws Exception{
        Scoped c=new Scoped();PowerManager pm=(PowerManager)c.getSystemService(Context.POWER_SERVICE);ActivityManager am=(ActivityManager)c.getSystemService(Context.ACTIVITY_SERVICE);
        Shadows.shadowOf(pm).setIsDeviceIdleMode(true);Shadows.shadowOf(pm).setIsInteractive(false);Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(c.getPackageName(),true);Shadows.shadowOf(am).setBackgroundRestricted(true);
        String owner="capture-"+UUID.randomUUID();PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_PERSISTED,PushDeliveryDiagnostics.Reason.NONE,owner,100);
        Shadows.shadowOf(pm).setIsDeviceIdleMode(false);Shadows.shadowOf(pm).setIsInteractive(true);Shadows.shadowOf(am).setBackgroundRestricted(false);int reads=c.systemReads;
        flush(c);String report=read(c);assertEquals(reads,c.systemReads);String attempt=Integer.toHexString(owner.hashCode())+"_64";
        boolean found=false;for(String line:report.split("\n"))if(line.contains(attempt)){assertTrue(line,line.endsWith("ctx=1011"));found=true;}assertTrue(found);
    }
    @Test public void missingAndDeniedSystemServicesStayUnknownAndDoNotCrashPushObservation()throws Exception{
        Scoped c=new Scoped();c.noSystems=true;assertEquals("ctx=????",PushDeliveryDiagnostics.systemContext(c));c.noSystems=false;c.denySystems=true;assertEquals("ctx=????",PushDeliveryDiagnostics.systemContext(c));
        PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.PUSH_RECEIVED,PushDeliveryDiagnostics.Reason.NONE);assertTrue(read(c).contains("ctx=????"));
    }
    @Test @Config(sdk=26) public void unsupportedBackgroundRestrictionApiIsUnknown(){
        Scoped c=new Scoped();String context=PushDeliveryDiagnostics.systemContext(c);assertEquals(8,context.length());assertEquals('?',context.charAt(7));
    }
    @Test public void legacyRowsGainUnknownContextAndMalformedExtensionsAreRejected(){
        String old="1795850000000 +12000 abcdef01 WAKE_PERSISTED NONE a1_64";
        assertEquals(old+" ctx=????",PushDeliveryDiagnostics.normalizedRow(old));assertEquals(old+" ctx=010?",PushDeliveryDiagnostics.normalizedRow(old+" ctx=010?"));
        assertNull(PushDeliveryDiagnostics.normalizedRow(old+" ctx=maybe"));assertNull(PushDeliveryDiagnostics.normalizedRow(old+" endpoint=https://private.example"));
    }
    @Test public void diagnosticPersistenceFailureDoesNotPreventLaterEventsAndIsReported()throws Exception{
        Scoped c=new Scoped();c.failStorage=true;String owner="storage-"+UUID.randomUUID();
        PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.PUSH_RECEIVED,PushDeliveryDiagnostics.Reason.NONE,owner,100);flush(c);String text=read(c);assertTrue(text.contains("DIAGNOSTIC_STORAGE_UNAVAILABLE"));
        PushDeliveryDiagnostics.record(c,PushDeliveryDiagnostics.Event.WAKE_START_ACCEPTED,PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED,owner,101);assertTrue(read(c).contains("WAKE_START_ACCEPTED"));c.failStorage=false;
    }
    static class PromotionService extends XmppConnectionService {
        boolean result;int promotions;
        PromotionService(){attachBaseContext(RuntimeEnvironment.getApplication());}
        @Override boolean startForegroundOrCatch(int id,Notification n,boolean microphone,boolean camera){promotions++;return result;}
    }
    @Test public void requestServiceEntryAndForegroundPromotionRemainDifferentStages()throws Exception{
        PromotionService service=new PromotionService();String owner="promotion-"+UUID.randomUUID();Intent intent=new Intent();PushDeliveryDiagnostics.putWakeTrace(intent,owner,100);PushDeliveryDiagnostics.WakeTrace trace=PushDeliveryDiagnostics.wakeTrace(intent.getExtras());assertNotNull(trace);
        PushDeliveryDiagnostics.record(service,PushDeliveryDiagnostics.Event.WAKE_START_ACCEPTED,PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED,trace);
        PushDeliveryDiagnostics.record(service,PushDeliveryDiagnostics.Event.WAKE_SERVICE_ENTERED,PushDeliveryDiagnostics.Reason.NONE,trace);
        Method promotion=XmppConnectionService.class.getDeclaredMethod("startForegroundObserved",int.class,Notification.class,boolean.class,boolean.class,PushDeliveryDiagnostics.WakeTrace.class);promotion.setAccessible(true);
        service.result=false;assertEquals(false,promotion.invoke(service,1,new Notification(),false,false,trace));service.result=true;assertEquals(true,promotion.invoke(service,1,new Notification(),false,false,trace));assertEquals(2,service.promotions);
        String text=read(service);assertTrue(text.contains("WAKE_START_ACCEPTED"));assertTrue(text.contains("WAKE_SERVICE_ENTERED"));assertTrue(text.contains("FGS_PROMOTION_FAILED"));assertTrue(text.contains("FGS_PROMOTED"));assertFalse(text.contains(owner));
    }
}
