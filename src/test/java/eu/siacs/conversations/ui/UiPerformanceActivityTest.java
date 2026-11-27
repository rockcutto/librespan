package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import eu.siacs.conversations.R;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class UiPerformanceActivityTest {
    private Object field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(owner);
    }
    @Test public void busyFormatterRetainsReturnedUriAndAcceptedExportDrainsAfterDestroy() throws Exception {
        ActivityController<UiPerformanceActivity> controller = Robolectric.buildActivity(UiPerformanceActivity.class);
        UiPerformanceActivity page = controller.get(); page.setTheme(R.style.Theme_Conversations3); controller.create();
        ExecutorService executor = (ExecutorService) field(page, "reports");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        executor.execute(() -> {
            entered.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Uri destination = Uri.parse("content://diagnostic-test/report");
        Shadows.shadowOf(page.getContentResolver()).registerOutputStream(destination, output);
        Method request = UiPerformanceActivity.class.getDeclaredMethod("requestReport", int.class, Uri.class); request.setAccessible(true);
        boolean destroyed = false;
        try {
            request.invoke(page, 0, null);
            page.onActivityResult(701, Activity.RESULT_OK, new Intent().setData(destination));
            for (int i = 0; i < 100; i++) request.invoke(page, 0, null);
            assertEquals(1, ((Integer) field(page, "reportJobs")).intValue());
            assertEquals(destination, field(page, "pendingExportUri"));
            assertTrue((Boolean) field(page, "exportPending"));
            controller.destroy(); destroyed = true; release.countDown();
            CountDownLatch firstDone = new CountDownLatch(1); executor.execute(firstDone::countDown);
            assertTrue(firstDone.await(5, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle(); // Dispatch the retained URI, even after destroy.
            if (!executor.isShutdown()) {
                CountDownLatch exportDone = new CountDownLatch(1); executor.execute(exportDone::countDown);
                assertTrue(exportDone.await(5, TimeUnit.SECONDS));
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(output.toString(StandardCharsets.UTF_8.name()).contains("schema=" + eu.siacs.conversations.ui.diagnostics.UiPerformanceData.SCHEMA));
            assertEquals(0, ((Integer) field(page, "reportJobs")).intValue());
            assertFalse((Boolean) field(page, "exportPending"));
        } finally {
            release.countDown(); if (!destroyed) controller.destroy();
            if (!executor.isShutdown()) {
                CountDownLatch done = new CountDownLatch(1); executor.execute(done::countDown);
                done.await(5, TimeUnit.SECONDS); Shadows.shadowOf(Looper.getMainLooper()).idle();
            }
            executor.shutdown(); executor.awaitTermination(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
    }
    @Test public void streamCloseFailureIsNeverReportedAsSuccessfulExport() {
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public void close() throws IOException { throw new IOException("fixed test failure"); }
        };
        assertFalse(UiPerformanceActivity.writeReport(output, "fixed report"));
    }
    @Test public void successfulExportClosesStreamAndWritesUtf8() throws Exception {
        final boolean[] closed = {false};
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public void close() throws IOException { closed[0] = true; super.close(); }
        };
        assertTrue(UiPerformanceActivity.writeReport(output, "Отчёт"));
        assertTrue(closed[0]); assertEquals("Отчёт", output.toString(StandardCharsets.UTF_8.name()));
        assertFalse(UiPerformanceActivity.writeReport(null, "fixed report"));
    }
}
