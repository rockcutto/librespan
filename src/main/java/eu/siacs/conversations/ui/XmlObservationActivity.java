package eu.siacs.conversations.ui;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.preference.PreferenceManager;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.xmpp.xml.security.XmlObservation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Developer-only counters. Export goes only to a user-selected document. */
public final class XmlObservationActivity extends ActionBarActivity {
    private static final int EXPORT = 735;
    private TextView counters, summary;

    static void configure(SharedPreferences prefs) {
        XmlObservation.setEnabled(!Config.XMPP_XML_SECURITY_LAYER
                && prefs.getBoolean(SettingsActivity.PREFERENCE_DEVELOPER_MODE, false)
                && prefs.getBoolean(XmlObservation.PREFERENCE, true));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        final var prefs = PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.getBoolean(SettingsActivity.PREFERENCE_DEVELOPER_MODE, false)) {
            finish();
            return;
        }
        configure(prefs);
        setContentView(R.layout.activity_ui_performance);
        setSupportActionBar(findViewById(R.id.toolbar));
        configureActionBar(getSupportActionBar());
        setTitle(R.string.xml_observation_title);
        final LinearLayout rows = findViewById(R.id.ui_performance_rows);
        final MaterialSwitch toggle = new MaterialSwitch(this);
        toggle.setText(R.string.xml_observation_enable);
        toggle.setChecked(XmlObservation.isEnabled());
        toggle.setEnabled(!Config.XMPP_XML_SECURITY_LAYER);
        rows.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
        final TextView explanation = new TextView(this);
        explanation.setText(R.string.xml_observation_detail);
        rows.addView(explanation);
        summary = new TextView(this);
        summary.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        rows.addView(summary);
        counters = new TextView(this);
        counters.setTypeface(Typeface.MONOSPACE);
        counters.setTextIsSelectable(true);
        int gap = Math.round(16 * getResources().getDisplayMetrics().density);
        counters.setPadding(0, gap, 0, gap);
        rows.addView(counters);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean(XmlObservation.PREFERENCE, checked).apply();
            configure(prefs);
            refresh();
        });
        button(rows, R.string.ui_perf_refresh, this::refresh);
        button(rows, R.string.ui_perf_export, this::export);
        button(rows, R.string.ui_perf_reset, () -> {
            XmlObservation.resetCounters();
            refresh();
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if (counters != null) refresh();
    }

    private void refresh() {
        final long[] counts = XmlObservation.summary();
        summary.setText(getString(R.string.xml_observation_counts,
                counts[0], counts[1], counts[2], counts[3]));
        counters.setText(XmlObservation.report());
    }

    private void button(LinearLayout rows, int label, Runnable action) {
        MaterialButton button = new MaterialButton(this);
        button.setText(label);
        button.setOnClickListener(v -> action.run());
        rows.addView(button, new LinearLayout.LayoutParams(-1, -2));
    }

    private void export() {
        final Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "LibreSpan_XML_Observation.txt");
        try {
            startActivityForResult(intent, EXPORT);
        } catch (RuntimeException error) {
            Toast.makeText(this, R.string.ui_perf_error, Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != EXPORT || result != RESULT_OK || data == null || data.getData() == null) return;
        final var uri = data.getData();
        if (!"content".equals(uri.getScheme())) return;
        final var app = getApplicationContext();
        final byte[] bytes = XmlObservation.report().getBytes(StandardCharsets.UTF_8);
        new Thread(() -> {
            int message;
            try (var output = app.getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null) throw new IOException();
                output.write(bytes);
                message = R.string.ui_perf_exported;
            } catch (IOException | RuntimeException error) {
                message = R.string.ui_perf_error;
            }
            final int label = message;
            runOnUiThread(() -> Toast.makeText(app, label, Toast.LENGTH_SHORT).show());
        }, "xml-report-export").start();
    }
}
