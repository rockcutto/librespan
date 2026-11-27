package eu.siacs.conversations.ui.diagnostics;

import static org.junit.Assert.*;
import static eu.siacs.conversations.ui.diagnostics.UiPerformanceSchema.*;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/** Deterministic model tests. These files are supplied for local execution, not run during patch preparation. */
public class UiPerformanceDataTest {
    private UiPerformanceData capture() {
        UiPerformanceData data = new UiPerformanceData(0, new AtomicLong());
        data.foreground(true, 0); return data;
    }
    @Test public void histogramUsesCeilBoundsAndReportsSampleCount() {
        UiPerformanceData data = capture();
        for (long ns : new long[]{1000, 2000, 4000, 8000}) {
            long id = data.begin(BIND_TEXT, MESSAGE, true, 10);
            data.end(id, true, 10 + ns);
        }
        String report = data.report(10000);
        assertTrue(report.contains("BIND_TEXT M n=4 ns=15000/8000"));
        assertTrue(report.contains("q~=2000/8000/8000"));
    }
    @Test public void negativeDurationsAreRejected() {
        UiPerformanceData data = capture();
        long id = data.begin(CRYPTO_AVAILABLE, OTHER, true, 100);
        data.end(id, true, 99);
        assertFalse(data.report(200).contains("CRYPTO_AVAILABLE M n="));
        assertTrue(data.report(200).contains("rejected_stale_or_invalid=1"));
    }
    @Test public void heartbeatNeverAccumulatesAndThresholdsAreStrict() {
        UiPerformanceData data = capture();
        long id = data.offerHeartbeat(1);
        assertNotEquals(0, id);
        for (int i = 0; i < 10000; i++) assertEquals(0, data.offerHeartbeat(2));
        data.heartbeat(id, 50_000_001);
        assertEquals(0, data.pendingHeartbeat());
        assertTrue(data.report(60_000_000).contains("counts=0,0,0,0,0"));
        id = data.offerHeartbeat(100_000_000);
        data.heartbeat(id, 1_100_000_001);
        assertTrue(data.report(1_200_000_000).contains("counts=1,1,1,1,1"));
    }
    @Test public void backgroundTimeAndOldHeartbeatAreExcluded() {
        UiPerformanceData data = capture();
        long heartbeat = data.offerHeartbeat(10);
        long work = data.begin(POPULATE, MAM_PAGE, true, 11);
        data.foreground(false, 100);
        data.foreground(true, 10_000_000_000L);
        data.heartbeat(heartbeat, 10_000_000_100L);
        data.end(work, true, 10_000_000_100L);
        assertEquals(200, data.activeDuration(10_000_000_100L));
        assertFalse(data.report(10_000_000_100L).contains("POPULATE M n="));
        assertFalse(data.report(10_000_000_100L).contains("HEARTBEAT M n="));
    }
    @Test public void reenableResetAndStaleCompletionCannotTouchNewCapture() {
        AtomicLong ids = new AtomicLong();
        UiPerformanceData old = new UiPerformanceData(0, ids); old.foreground(true, 0);
        long stale = old.begin(VAULT_WRITE, OTHER, true, 0);
        old.foreground(false, 10);
        UiPerformanceData next = new UiPerformanceData(20, ids); next.foreground(true, 20);
        long current = next.begin(VAULT_WRITE, OTHER, true, 21);
        next.end(stale, true, 100); next.end(current, true, 31);
        assertTrue(next.report(100).contains("VAULT_WRITE M n=1 ns=10/10"));
    }
    @Test public void ringsAndReportRemainBoundedAfterManyEvents() {
        UiPerformanceData data = capture();
        for (int i = 0; i < 20000; i++) data.point(REFRESH_REQUEST, MESSAGE, true, i);
        String report = data.report(20000);
        assertTrue(report.contains("REFRESH_REQUEST M n=20000"));
        assertTrue(report.length() <= 20000);
        String recent = report.substring(report.indexOf("Recent Context"));
        assertFalse(recent.contains("\n1 REFRESH_REQUEST "));
        assertTrue(recent.split("\n").length <= UiPerformanceData.EVENTS + UiPerformanceData.ACTIVE + 5);
    }
    @Test public void concurrentProducersKeepExactAggregatesWithoutSharedMonitor() throws Exception {
        UiPerformanceData data = capture();
        CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(8);
        for (int i = 0; i < 8; i++) new Thread(() -> {
            try { start.await(); for (int n = 0; n < 1000; n++) data.point(REFRESH_REQUEST, MESSAGE, false, n); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { done.countDown(); }
        }).start();
        start.countDown(); assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(data.report(10000).contains("REFRESH_REQUEST B n=8000"));
    }
    @Test public void frameBudgetUsesDisplayRateOrDeadlineAndSeparatesFirstDrawAndDrops() {
        UiPerformanceData data = capture(); long epoch = data.epoch();
        data.frame(epoch, 12_000_000, 8_333_333, false, 3, 120000, 20_000_000);
        data.frame(epoch, 12_000_000, 16_666_667, false, 0, 60000, 40_000_000);
        data.frame(epoch, 50_000_000, 8_333_333, true, 2, 120000, 60_000_000);
        String report = data.report(70_000_000);
        assertTrue(report.contains("frames=3 first_draw=1 over_budget_non_first=1 listener_reports_lost=5"));
        assertTrue(report.contains("FRAME_NON_FIRST B n=2"));
        assertTrue(report.contains("max_all_ns=50000000"));
        data.foreground(false, 80_000_000); data.foreground(true, 90_000_000);
        data.frame(epoch, 1_000_000_000, 1, false, 99, 120000, 100_000_000);
        assertTrue(data.report(110_000_000).contains("listener_reports_lost=5"));
    }
    @Test public void aCancelledQueueStampAndReclassifiedBindAreIndependent() {
        UiPerformanceData data = capture();
        long cancelled = data.begin(REFRESH_QUEUE, MESSAGE, false, 1); data.cancel(cancelled);
        data.end(cancelled, true, 10);
        long bind = data.begin(BIND_OTHER, MESSAGE, true, 11); data.reclassify(bind, BIND_AUDIO); data.end(bind, true, 21);
        String report = data.report(30);
        assertFalse(report.contains("REFRESH_LATEST_REQUEST_TO_RUN B n="));
        assertTrue(report.contains("BIND_AUDIO M n=1 ns=10/10"));
    }
    @Test public void recordingApiCannotAcceptPayloadOrIdentityStrings() {
        for (Method method : UiPerformanceData.class.getMethods()) {
            if (method.getDeclaringClass() != UiPerformanceData.class) continue;
            for (Class<?> parameter : method.getParameterTypes()) assertTrue(parameter.isPrimitive());
        }
        UiPerformanceData data = capture(); data.point(REFRESH_REQUEST, Integer.MAX_VALUE, true, 1);
        String report = data.report(2);
        assertTrue(report.contains("OTHER:"));
        assertFalse(report.contains("@example.org"));
        assertFalse(report.contains("https://"));
    }
    @Test public void slowWorkersCannotOverwriteTheMainHitchDiary() {
        UiPerformanceData data = capture();
        long heartbeat = data.offerHeartbeat(1); data.heartbeat(heartbeat, 100_000_001);
        for (int i = 0; i < 100; i++) {
            long worker = data.begin(MEDIA_WORK, MEDIA_METADATA, false, 200_000_000);
            data.end(worker, false, 300_000_000);
        }
        String report = data.report(400_000_000);
        String diary = report.substring(report.indexOf("Recent Main Thread Delays"), report.indexOf("Slow Events"));
        assertTrue(diary.contains("HEARTBEAT"));
    }
    @Test public void busyCaptureKeepsRequiredSectionsAndLatestHitch() {
        UiPerformanceData data = capture();
        for (int kind = 0; kind < UiPerformanceData.OPS; kind++) for (int lane = 0; lane < 2; lane++) {
            long span = data.begin(kind, OTHER, lane != 0, 1);
            data.end(span, lane != 0, 100_000_001);
        }
        long heartbeat = data.offerHeartbeat(200_000_000);
        data.heartbeat(heartbeat, 1_300_000_001);
        String report = data.report(1_400_000_000);
        for (String section : new String[]{"Main Thread Responsiveness", "Frame Performance", "Refresh Pipeline",
                "Timeline Preparation", "Message Bind", "SCS / Keystore", "SQLite / OMEMO", "Lock Contention",
                "Worker Queues", "MAM Publication", "Slow Events"}) assertTrue(section, report.contains(section));
        assertTrue(report.substring(report.indexOf("Slow Events")).contains("HEARTBEAT"));
        assertTrue(report.length() <= 20000);
    }
    @Test public void numericStorageAndFormatterHaveAnExplicitBudget() {
        long numeric = (UiPerformanceData.OPS * 2L * (UiPerformanceData.BINS + 4) + 64
                + UiPerformanceData.ACTIVE * 6L + (UiPerformanceData.EVENTS + UiPerformanceData.SLOW_EVENTS + UiPerformanceData.HITCH_EVENTS) * 9L) * 8;
        assertTrue(numeric < 80 * 1024);
        assertTrue(numeric + 4L * 20000 * 2 < 256 * 1024);
    }
    @Test public void heartbeatWorksWhenEveryActiveSpanSlotIsOccupied() {
        UiPerformanceData data = capture();
        long[] spans = new long[UiPerformanceData.ACTIVE];
        for (int i = 0; i < spans.length; i++) {
            spans[i] = data.begin(MEDIA_QUEUE, MEDIA_METADATA, false, 1);
            assertNotEquals(0, spans[i]);
        }
        long first = data.offerHeartbeat(2); assertNotEquals(0, first);
        assertEquals(0, data.offerHeartbeat(3)); data.heartbeat(first, 100_000_003);
        long next = data.offerHeartbeat(110_000_000); assertNotEquals(0, next);
        data.heartbeat(next, 110_000_001);
        for (long id : spans) data.end(id, false, 120_000_000);
        String report = data.report(120_000_001);
        assertTrue(report.contains("HEARTBEAT M n=2"));
        assertTrue(report.contains("MEDIA_QUEUE B n=128"));
        assertTrue(report.contains("counts=1,1,0,0,0"));
    }
    @Test public void staleHeartbeatCannotCompleteOrCancelTheNewDedicatedHeartbeat() {
        UiPerformanceData data = capture(); long old = data.offerHeartbeat(1);
        data.foreground(false, 2); data.foreground(true, 100);
        long current = data.offerHeartbeat(101); assertNotEquals(0, current);
        data.cancelHeartbeat(old); data.heartbeat(old, 200);
        assertEquals(current, data.pendingHeartbeat());
        data.heartbeat(current, 201);
        assertTrue(data.report(300).contains("HEARTBEAT M n=1 ns=100/100"));
    }
    @Test public void backgroundMessageSelectionsNeverOverwriteDisplayedTimeline() {
        UiPerformanceData data = capture(); data.timelineSizes(100, 110, 9);
        data.messageSelectionSize(5000, false); data.messageSelectionSize(20, true);
        String report = data.report(1);
        assertTrue(report.contains("displayed_resident_last=100 displayed_resident_max=100 adapter_rows=110 visible_rows=9"));
        assertTrue(report.contains("message_selection_main_last/max/n=20/20/1 background_last/max/n=5000/5000/1"));
    }
    @Test public void messageLinkSamplingReportsActualCoverageAndSeparateTimings() {
        UiPerformanceData data = capture();
        for (int i = 0; i < 64; i++) if (data.sampleMessageLink(true, i & 31)) {
            long id = data.begin(MESSAGE_LINK_WAIT, OTHER, true, i);
            data.end(id, true, i + 10);
        }
        for (int i = 0; i < 32; i++) data.sampleMessageLink(false, i);
        String report = data.report(100);
        assertTrue(report.contains("calls_BG/MAIN=32/64 selected_BG/MAIN=1/2"));
        assertTrue(report.contains("MESSAGE_LINK_WAIT_SAMPLED M n=2"));
        assertFalse(report.contains("MESSAGES_WAIT M n="));
    }

}
