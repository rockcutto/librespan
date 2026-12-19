package eu.siacs.conversations.ui;

import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.TextView;

import eu.siacs.conversations.R;
import eu.siacs.conversations.xmpp.jingle.CallDiagnosticsRuntime;

/** In-app sanitized call lifecycle log that does not depend on Logcat visibility. */
public final class CallDiagnosticsActivity extends DiagnosticsActivity {

    private TextView reportView;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.call_diagnostics_title);
        addSummary(R.string.call_diagnostics_summary);
        reportView = addReport();
        final LinearLayout actions = addActionRow();
        addActionButton(
                actions,
                R.string.secure_media_perf_clear,
                () -> {
                    CallDiagnosticsRuntime.clear(this);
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
            reportView.setText(CallDiagnosticsRuntime.report(this));
        }
    }

    private void copyReport() {
        copyToClipboard(
                R.string.call_diagnostics_title,
                CallDiagnosticsRuntime.report(this),
                R.string.call_diagnostics_copied);
    }

    private void shareReport() {
        shareText(
                R.string.call_diagnostics_title,
                CallDiagnosticsRuntime.report(this),
                R.string.secure_media_perf_share);
    }
}
