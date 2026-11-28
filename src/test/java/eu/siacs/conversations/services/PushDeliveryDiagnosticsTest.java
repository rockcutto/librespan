package eu.siacs.conversations.services;

import static org.junit.Assert.*;
import android.app.Application;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=28)
public class PushDeliveryDiagnosticsTest {
    @Test public void journalIsBoundedAndStoresOnlyTypedSchemaAndOpaqueAttempt()throws Exception{
        android.content.Context context=RuntimeEnvironment.getApplication();
        for(int i=0;i<180;i++)PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.WAKE_PERSISTED,PushDeliveryDiagnostics.Reason.NONE,"local-generation",i);
        CountDownLatch ready=new CountDownLatch(1);AtomicReference<String> report=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();
        PushDeliveryDiagnostics.readAsync(context,text->{try{assertNotEquals(android.os.Looper.getMainLooper(),android.os.Looper.myLooper());report.set(text);}catch(Throwable e){failure.set(e);}finally{ready.countDown();}});
        assertTrue(ready.await(3,TimeUnit.SECONDS));assertNull(failure.get());String text=report.get();assertNotNull(text);assertEquals(128,text.trim().split("\n").length);assertFalse(text.contains("local-generation"));assertTrue(text.contains("WAKE_PERSISTED NONE"));
    }
}
