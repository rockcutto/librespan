package eu.siacs.conversations.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.StringRes;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;

import eu.siacs.conversations.R;

/**
 * Shared scaffold for the developer diagnostics/report screens. Provides the toolbar, a scrollable
 * content column and the common building blocks (summary, section title, monospace report, switch,
 * action buttons, copy/share helpers) so every diagnostics screen renders consistently.
 */
public abstract class DiagnosticsActivity extends XmppActivity {

    private LinearLayout rows;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostics);
        setSupportActionBar(findViewById(R.id.toolbar));
        configureActionBar(getSupportActionBar());
        rows = findViewById(R.id.diagnostics_rows);
    }

    @Override
    protected void onBackendConnected() {
        // Snapshot-based screens; subclasses override only when a backend action is needed.
    }

    @Override
    protected void refreshUiReal() {
        // Snapshot-based screens; no live service refresh.
    }

    protected final LinearLayout rows() {
        return rows;
    }

    protected TextView addText(@StringRes final int resId, final boolean heading) {
        return addText(getText(resId), heading);
    }

    protected TextView addText(final CharSequence text, final boolean heading) {
        final TextView view = new TextView(this);
        view.setText(text);
        view.setTextAppearance(
                heading
                        ? com.google.android.material.R.style.TextAppearance_Material3_TitleMedium
                        : com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        final int gap = dp(16);
        view.setPadding(0, gap, 0, gap / 2);
        rows.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    protected TextView addSummary(@StringRes final int resId) {
        return addText(resId, false);
    }

    protected TextView addSectionTitle(@StringRes final int resId) {
        return addText(resId, true);
    }

    protected TextView addReport() {
        final TextView view = new TextView(this);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setTextSize(13f);
        final int gap = dp(12);
        view.setPadding(0, gap, 0, gap);
        rows.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    protected MaterialSwitch addSwitch(
            @StringRes final int resId,
            final boolean checked,
            final CompoundButton.OnCheckedChangeListener listener) {
        final MaterialSwitch toggle = new MaterialSwitch(this);
        toggle.setText(resId);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener(listener);
        rows.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
        return toggle;
    }

    protected LinearLayout addActionRow() {
        final LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(12), 0, 0);
        rows.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        return actions;
    }

    protected MaterialButton addButton(@StringRes final int resId, final Runnable action) {
        final MaterialButton button = new MaterialButton(this);
        button.setText(resId);
        button.setOnClickListener(view -> action.run());
        rows.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    protected MaterialButton addActionButton(
            final LinearLayout parent, @StringRes final int resId, final Runnable action) {
        final MaterialButton button = new MaterialButton(this);
        button.setText(resId);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    protected int dp(final int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    protected void copyToClipboard(
            @StringRes final int labelResId, final String text, @StringRes final int toastResId) {
        final ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(labelResId), text));
        Toast.makeText(this, toastResId, Toast.LENGTH_SHORT).show();
    }

    protected void shareText(
            @StringRes final int subjectResId, final String text, @StringRes final int chooserResId) {
        final Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, getString(subjectResId));
        intent.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(intent, getString(chooserResId)));
    }
}
