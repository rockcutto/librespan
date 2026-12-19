package eu.siacs.conversations.ui;

import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.TextView;

import eu.siacs.conversations.R;
import eu.siacs.conversations.storage.secure.SecureColdStartPerfRuntime;
import eu.siacs.conversations.storage.secure.SecureMediaPerfRuntime;
import eu.siacs.conversations.storage.secure.ScsTextDiagnosticsRuntime;

/** In-app Secure Media timing report that does not depend on Android Logcat visibility. */
public final class SecureMediaPerformanceActivity extends DiagnosticsActivity {

    private TextView reportView;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.secure_media_perf_title);
        addSummary(R.string.secure_media_perf_summary);
        reportView = addReport();
        final LinearLayout actions = addActionRow();
        addActionButton(
                actions,
                R.string.secure_media_perf_clear,
                () -> {
                    SecureMediaPerfRuntime.clear(this);
                    SecureColdStartPerfRuntime.clear(this);
                    ScsTextDiagnosticsRuntime.clear(this);
                    refreshReport();
                });
        addActionButton(actions, R.string.secure_media_perf_copy, this::copyReport);
        addActionButton(actions, R.string.secure_media_perf_share, this::shareReport);
        refreshReport();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshReport();
    }

    private void refreshReport() {
        if (reportView != null) {
            reportView.setText(combinedReport());
        }
    }

    private void copyReport() {
        copyToClipboard(
                R.string.secure_media_perf_title,
                combinedReport(),
                R.string.secure_media_perf_copied);
    }

    private void shareReport() {
        shareText(
                R.string.secure_media_perf_title,
                combinedReport(),
                R.string.secure_media_perf_share);
    }

    private String combinedReport() {
        return SecureColdStartPerfRuntime.report(this)
                + "\n\n"
                + SecureMediaPerfRuntime.report(this)
                + "\n\n"
                + ScsTextDiagnosticsRuntime.report(this);
    }
}
