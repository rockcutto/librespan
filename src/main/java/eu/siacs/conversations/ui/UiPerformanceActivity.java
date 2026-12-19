package eu.siacs.conversations.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import eu.siacs.conversations.R;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;

/** Explicit diagnostic management. Report formatting and user-requested export stay off main. */
public final class UiPerformanceActivity extends DiagnosticsActivity implements UiPerformanceDiagnostics.ManagementActivity {
    private static final int EXPORT = 701;
    private final ExecutorService reports = Executors.newSingleThreadExecutor();
    private final TextView[] values = new TextView[9];
    private MaterialSwitch toggle;
    private boolean extended;
    private boolean pendingRefresh, exportPending, exportPickerOpen;
    private int reportJobs;
    private Uri pendingExportUri;
    private int revision;
    private volatile boolean destroyed;

    @Override protected void onCreate(Bundle state) {
        UiPerformanceDiagnostics.managementEntered(this);
        super.onCreate(state);
        exportPickerOpen = state != null && state.getBoolean("ui_perf_export_picker", false);
        setTitle(R.string.ui_perf_title);
        addSummary(R.string.ui_perf_summary);
        toggle = addSwitch(R.string.ui_perf_enable, UiPerformanceDiagnostics.isEnabled(), (button, checked) -> {
            UiPerformanceDiagnostics.setEnabled(this, checked);
            revision++; requestReport(0, null);
        });
        final MaterialSwitch details = addSwitch(
                R.string.ui_perf_extended,
                state != null && state.getBoolean("ui_perf_extended", false),
                (button, checked) -> { extended = checked; revision++; requestReport(0, null); });
        extended = details.isChecked();
        addButton(R.string.ui_perf_refresh, () -> requestReport(0, null));
        addButton(R.string.ui_perf_reset, () -> {
            UiPerformanceDiagnostics.reset(this); revision++; requestReport(0, null);
        });
        addButton(R.string.ui_perf_copy, () -> requestReport(1, null));
        addButton(R.string.ui_perf_export, () -> {
            if (exportPickerOpen || exportPending) { toast(R.string.ui_perf_busy); return; }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, "LibreSpan_UI_Performance.txt");
            try { exportPickerOpen = true; startActivityForResult(intent, EXPORT); }
            catch (RuntimeException error) { exportPickerOpen = false; toast(R.string.ui_perf_error); }
        });
        int[] labels = {R.string.ui_perf_capture, R.string.ui_perf_main, R.string.ui_perf_frames,
                R.string.ui_perf_refresh_stats, R.string.ui_perf_slow, R.string.ui_perf_hitches,
                R.string.ui_perf_locks, R.string.ui_perf_coverage, R.string.ui_perf_worst};
        for (int i = 0; i < labels.length; i++) {
            addSectionTitle(labels[i]);
            values[i] = addReport();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (toggle != null) toggle.setChecked(UiPerformanceDiagnostics.isEnabled());
        requestReport(0, null);
    }
    @Override protected void onDestroy() {
        destroyed = true;
        if (reportJobs == 0) reports.shutdown();
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("ui_perf_export_picker", exportPickerOpen);
        state.putBoolean("ui_perf_extended",extended);
        super.onSaveInstanceState(state);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == EXPORT) {
            exportPickerOpen = false;
            if (result == RESULT_OK && data != null && data.getData() != null) requestReport(2, data.getData());
        }
    }

    // One in-flight formatter, one pending export URI, one coalesced automatic refresh bit.
    // Destroy defers shutdown until the already accepted export is drained; no new UI actions enter.
    private void requestReport(int action, Uri destination) {
        if (destroyed) return;
        if (action == 2) {
            if (exportPending) { toast(R.string.ui_perf_busy); return; }
            exportPending = true;
            if (reportJobs != 0) { pendingExportUri = destination; return; }
        } else if (reportJobs != 0) {
            if (action == 0) pendingRefresh = true;
            else toast(R.string.ui_perf_busy);
            return;
        }
        startReport(action, destination);
    }
    private void startReport(int action, Uri destination) {
        reportJobs++;
        UiPerformanceDiagnostics.reportWorkStarted();
        final int expected = revision;
        final boolean detailed=extended;
        try { reports.execute(() -> buildReport(action, destination, expected,detailed)); }
        catch (RuntimeException ignored) { completeReport(action, expected, null, null, false); }
    }
    private void buildReport(int action, Uri destination, int expected,boolean detailed) {
        String report = null; String[] rendered = null; boolean saved = false;
        try {
            report = UiPerformanceDiagnostics.report(detailed);
            rendered = sections(detailed?UiPerformanceDiagnostics.report():report);
            if(detailed) rendered[8]=between(report,"Worst Stalls\n","Diagnostic Coverage and Limitations\n");
            if (action == 2) saved = writeReport(getContentResolver().openOutputStream(destination, "wt"), report);
        } catch (Exception ignored) { /* No exception/provider text enters the report or UI. */ }
        finally {
            final String result = report; final String[] display = rendered; final boolean exported = saved;
            runOnUiThread(() -> completeReport(action, expected, result, display, exported));
        }
    }
    // Success is returned only after writer.close(), including encoder flush and stream.close().
    static boolean writeReport(OutputStream output, String report) {
        if (output == null) return false;
        try (OutputStreamWriter writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
            writer.write(report);
        } catch (IOException | RuntimeException ignored) { return false; }
        return true;
    }
    private void completeReport(int action, int expected, String report, String[] display, boolean exported) {
        try {
            if (destroyed) return;
            if (expected == revision && display != null) {
                for (int i = 0; i < values.length; i++) values[i].setText(display[i]);
                if (action == 1) {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.ui_perf_title), report));
                    toast(R.string.ui_perf_copied);
                }
            }
            if (action == 2) toast(exported ? R.string.ui_perf_exported : R.string.ui_perf_error);
        } finally {
            reportJobs--;
            if (action == 2) exportPending = false;
            UiPerformanceDiagnostics.reportWorkFinished();
            if (pendingExportUri != null) {
                Uri accepted = pendingExportUri; pendingExportUri = null;
                startReport(2, accepted);
            } else if (!destroyed && (pendingRefresh || expected != revision)) {
                pendingRefresh = false; requestReport(0, null);
            }
            if (destroyed && reportJobs == 0) reports.shutdown();
        }
    }
    private static String[] sections(String report) {
        String capture = line(report, "app_version=") + "\n" + line(report, "capture_active_ms=");
        String samples = between(report, "Main / Frame Samples\n", "Refresh Pipeline Samples\n");
        String main = between(report, "Main Thread Responsiveness\n", "Worst Stalls\n")
                + line(samples, "HEARTBEAT M");
        String frames = between(report, "Frame Performance\n", "Refresh Pipeline\n")
                + line(samples, "FRAME_NON_FIRST B") + "\n" + line(samples, "FRAME_OVERRUN B");
        String refresh = between(report, "Refresh Pipeline\n", "Main / Frame Samples\n")
                + between(report, "Refresh Pipeline Samples\n", "Timeline Preparation\n");
        String slow = between(report, "Slow Operations\n", "Recent Main Thread Delays\n");
        String hitches = between(report, "Recent Main Thread Delays\n", "Slow Events\n");
        String locks = between(report, "Lock Contention\n", "Worker Queues\n");
        String coverage = line(report, "coverage=") + "\n" + line(report, "storage=");
        return new String[]{capture, main, frames, refresh, slow, hitches, locks, coverage,
                between(report,"Worst Stalls\n","Frame Performance\n")};
    }
    private static String line(String text, String key) {
        int start = text.indexOf(key); if (start < 0) return "—";
        int end = text.indexOf('\n', start); return text.substring(start, end < 0 ? text.length() : end);
    }
    private static String between(String text, String start, String end) {
        int from = text.indexOf(start); if (from < 0) return "—";
        from += start.length(); int to = text.indexOf(end, from);
        return to < 0 ? text.substring(from) : text.substring(from, to);
    }
    private void toast(int label) { Toast.makeText(this, label, Toast.LENGTH_SHORT).show(); }
}
