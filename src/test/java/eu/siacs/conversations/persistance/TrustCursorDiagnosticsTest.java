package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Application;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Handler;
import eu.siacs.conversations.crypto.axolotl.FingerprintStatus;
import eu.siacs.conversations.crypto.axolotl.SQLiteAxolotlStore;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

/** Real production cursor wrappers; no SQLCipher-native support or timing sleeps required. */
@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,manifest=Config.NONE,sdk=34)
@LooperMode(LooperMode.Mode.PAUSED)
public class TrustCursorDiagnosticsTest {
    ActivityController<Activity> activity;
    @Before public void start() throws Exception {
        activity=Robolectric.buildActivity(Activity.class).setup(); UiPerformanceDiagnostics.setEnabled(activity.get(),true);
        Field session=UiPerformanceDiagnostics.class.getDeclaredField("session");session.setAccessible(true);Object value=session.get(null);
        Field worker=value.getClass().getDeclaredField("worker");worker.setAccessible(true);CountDownLatch done=new CountDownLatch(1);
        ((Handler)worker.get(value)).post(done::countDown);assertTrue(done.await(3,TimeUnit.SECONDS));
    }
    @After public void stop(){UiPerformanceDiagnostics.setEnabled(activity.get(),false);activity.pause().stop().destroy();}
    @Test public void cursorCallsRetainTheirOrderAndEachStageIsMeasured(){
        List<String> calls=new ArrayList<>();
        Cursor cursor=(Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(p,m,a)->{
            calls.add(m.getName());switch(m.getName()){case "getCount":return 1;case "moveToFirst":return true;case "moveToNext":return false;case "close":return null;default:throw new AssertionError(m.getName());}
        });
        assertEquals(1,DatabaseBackendImpl.diagnosticCount(cursor));assertTrue(DatabaseBackendImpl.diagnosticMove(cursor,true));
        assertFalse(DatabaseBackendImpl.diagnosticMove(cursor,false));DatabaseBackendImpl.diagnosticClose(cursor);
        assertEquals(Arrays.asList("getCount","moveToFirst","moveToNext","close"),calls);
        String report=UiPerformanceDiagnostics.report();assertTrue(report.contains("TRUST_CURSOR_COUNT M n=1"));assertTrue(report.contains("TRUST_CURSOR_MOVE M n=2"));assertTrue(report.contains("TRUST_CURSOR_CLOSE M n=1"));
    }
    @Test public void cursorExceptionPropagatesAndDiagnosticSpanStillCompletes(){
        RuntimeException original=new IllegalStateException("private-error-never-exported");
        Cursor cursor=(Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(p,m,a)->{throw original;});
        assertSame(original,assertThrows(IllegalStateException.class,()->DatabaseBackendImpl.diagnosticCount(cursor)));
        assertSame(original,assertThrows(IllegalStateException.class,()->DatabaseBackendImpl.diagnosticClose(cursor)));
        String report=UiPerformanceDiagnostics.report();assertTrue(report.contains("TRUST_CURSOR_COUNT M n=1"));assertTrue(report.contains("TRUST_CURSOR_CLOSE M n=1"));assertFalse(report.contains("private-error-never-exported"));
    }
    @Test public void resultDecodeUsesUnchangedFingerprintStatusConversion(){
        MatrixCursor cursor=new MatrixCursor(new String[]{SQLiteAxolotlStore.TRUST,SQLiteAxolotlStore.ACTIVE,SQLiteAxolotlStore.LAST_ACTIVATION});
        cursor.addRow(new Object[]{FingerprintStatus.Trust.VERIFIED.name(),1,123L});cursor.moveToFirst();
        FingerprintStatus direct=FingerprintStatus.fromCursor(cursor),measured=DatabaseBackendImpl.diagnosticStatus(cursor);
        assertEquals(direct,measured);assertTrue(UiPerformanceDiagnostics.report().contains("TRUST_RESULT_DECODE M n=1"));cursor.close();
    }
}
