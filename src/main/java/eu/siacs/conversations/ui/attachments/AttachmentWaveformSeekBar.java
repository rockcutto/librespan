package eu.siacs.conversations.ui.attachments;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.util.AttributeSet;

import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatSeekBar;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;

/**
 * SeekBar that renders decoded audio amplitudes instead of an empty track.
 *
 * Progress semantics remain the normal SeekBar semantics; only the track visualization is custom.
 */
public final class AttachmentWaveformSeekBar extends AppCompatSeekBar {

    private static final float[] EMPTY_AMPLITUDES = new float[0];

    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint inactivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] amplitudes = EMPTY_AMPLITUDES;

    // Bar geometry is a pure function of amplitudes plus the current content rectangle and
    // density. It is cached independently of playback progress so that progress updates (which
    // redraw on a timer during playback) only repaint the active/inactive split, never recompute
    // the bar layout. The cache is invalidated lazily: on size change and on amplitude change.
    private float[] geometryBarX = EMPTY_AMPLITUDES;
    private float[] geometryBarHeight = EMPTY_AMPLITUDES;
    private float geometryCenterY;
    private float geometryBarWidth;
    private float geometryRadius;
    private int geometryLeft = Integer.MIN_VALUE;
    private int geometryTop = Integer.MIN_VALUE;
    private int geometryWidth = -1;
    private int geometryHeight = -1;
    private float geometryDensity = -1f;

    public AttachmentWaveformSeekBar(final Context context) {
        super(context);
        init();
    }

    public AttachmentWaveformSeekBar(
            final Context context, @Nullable final AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public AttachmentWaveformSeekBar(
            final Context context,
            @Nullable final AttributeSet attrs,
            final int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setMax(100);
        setSplitTrack(false);
        setProgressDrawable(new ColorDrawable(Color.TRANSPARENT));
    }

    public void setAmplitudes(@Nullable final float[] values) {
        final float[] next = values == null || values.length == 0 ? EMPTY_AMPLITUDES : values;
        if (next == amplitudes) {
            // Idempotent: rebinding re-passes the same cached array reference; do not re-copy or
            // re-invalidate. The amplitude array is treated as immutable by the cache owner.
            return;
        }
        amplitudes = next;
        invalidateGeometry();
        invalidate();
    }

    public void clearAmplitudes() {
        setAmplitudes(null);
    }

    @Override
    protected synchronized void onDraw(final Canvas canvas) {
        drawWaveform(canvas);
        // The progress drawable is transparent; super still provides the normal seek thumb and
        // accessibility/touch behavior.
        super.onDraw(canvas);
    }

    private void drawWaveform(final Canvas canvas) {
        final int left = getPaddingLeft();
        final int right = getWidth() - getPaddingRight();
        final int top = getPaddingTop();
        final int bottom = getHeight() - getPaddingBottom();
        final int width = right - left;
        final int height = bottom - top;
        if (width <= 0 || height <= 0) {
            return;
        }

        final int activeColor =
                getProgressTintList() != null
                        ? getProgressTintList().getDefaultColor()
                        : MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary);
        activePaint.setColor(activeColor);
        inactivePaint.setColor(
                getProgressTintList() != null
                        ? ColorUtils.setAlphaComponent(activeColor, 96)
                        : MaterialColors.getColor(
                                this,
                                com.google.android.material.R.attr.colorOnSurfaceVariant));

        final float density = getResources().getDisplayMetrics().density;
        if (geometryStale(left, top, width, height, density)) {
            rebuildGeometry(left, top, width, height, density);
        }

        final float progressFraction = getMax() <= 0 ? 0f : getProgress() / (float) getMax();
        final float progressX = left + width * progressFraction;

        if (amplitudes.length == 0) {
            inactivePaint.setStrokeWidth(Math.max(1f, density));
            canvas.drawLine(left, geometryCenterY, right, geometryCenterY, inactivePaint);
            return;
        }

        for (int i = 0; i < geometryBarX.length; i++) {
            final Paint paint = geometryBarX[i] <= progressX ? activePaint : inactivePaint;
            canvas.drawRoundRect(
                    geometryBarX[i] - geometryBarWidth / 2f,
                    geometryCenterY - geometryBarHeight[i] / 2f,
                    geometryBarX[i] + geometryBarWidth / 2f,
                    geometryCenterY + geometryBarHeight[i] / 2f,
                    geometryRadius,
                    geometryRadius,
                    paint);
        }
    }

    private boolean geometryStale(
            final int left, final int top, final int width, final int height, final float density) {
        return geometryLeft != left
                || geometryTop != top
                || geometryWidth != width
                || geometryHeight != height
                || geometryDensity != density;
    }

    private void invalidateGeometry() {
        // Any value that cannot match a real width marks the cache stale; drawWaveform rebuilds.
        geometryWidth = -1;
    }

    private void rebuildGeometry(
            final int left, final int top, final int width, final int height, final float density) {
        geometryLeft = left;
        geometryTop = top;
        geometryWidth = width;
        geometryHeight = height;
        geometryDensity = density;
        geometryCenterY = top + height / 2f;
        final int count = amplitudes.length;
        if (count == 0) {
            geometryBarX = EMPTY_AMPLITUDES;
            geometryBarHeight = EMPTY_AMPLITUDES;
            return;
        }
        final float minBarHeight = Math.max(2f * density, height * 0.08f);
        final float maxBarHeight = Math.max(minBarHeight, height * 0.72f);
        final float slotWidth = width / (float) count;
        geometryBarWidth = Math.max(1.5f * density, slotWidth * 0.52f);
        geometryRadius = geometryBarWidth / 2f;
        geometryBarX = new float[count];
        geometryBarHeight = new float[count];
        for (int i = 0; i < count; i++) {
            final float normalized = Math.max(0f, Math.min(1f, amplitudes[i]));
            geometryBarHeight[i] = minBarHeight + normalized * (maxBarHeight - minBarHeight);
            geometryBarX[i] = left + slotWidth * (i + 0.5f);
        }
    }
}
