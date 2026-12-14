package eu.siacs.conversations.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.ContextThemeWrapper;
import android.view.View;

import eu.siacs.conversations.R;
import eu.siacs.conversations.ui.attachments.AttachmentWaveformSeekBar;

import java.lang.reflect.Field;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class AttachmentWaveformSeekBarTest {

    private static AttachmentWaveformSeekBar newBar() {
        final Context themed =
                new ContextThemeWrapper(
                        RuntimeEnvironment.getApplication(), R.style.Theme_Conversations3);
        return new AttachmentWaveformSeekBar(themed);
    }

    private static Object field(final AttachmentWaveformSeekBar bar, final String name)
            throws Exception {
        final Field f = AttachmentWaveformSeekBar.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bar);
    }

    private static void layout(
            final AttachmentWaveformSeekBar bar, final int width, final int height) {
        bar.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        bar.layout(0, 0, width, height);
    }

    private static void draw(final AttachmentWaveformSeekBar bar) {
        final Bitmap bitmap =
                Bitmap.createBitmap(
                        bar.getWidth(), bar.getHeight(), Bitmap.Config.ARGB_8888);
        bar.draw(new Canvas(bitmap));
    }

    @Test
    public void setAmplitudesAliasesTheArrayWithoutCopying() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        final float[] values = {0.2f, 0.8f, 0.5f};
        bar.setAmplitudes(values);
        assertSame(values, field(bar, "amplitudes"));
    }

    @Test
    public void setAmplitudesIsIdempotentForTheSameArrayReference() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        final float[] values = {0.2f, 0.8f, 0.5f};
        bar.setAmplitudes(values);
        bar.setAmplitudes(values);
        assertSame(values, field(bar, "amplitudes"));
    }

    @Test
    public void nullAndEmptyAmplitudesShareOneEmptyState() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        final Object empty = field(bar, "amplitudes");
        bar.setAmplitudes(new float[0]);
        assertSame(empty, field(bar, "amplitudes"));
        bar.setAmplitudes(null);
        assertSame(empty, field(bar, "amplitudes"));
        bar.clearAmplitudes();
        assertSame(empty, field(bar, "amplitudes"));
    }

    @Test
    public void progressChangeDoesNotRebuildGeometry() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        bar.setAmplitudes(new float[] {0.1f, 0.9f, 0.4f, 0.6f});
        layout(bar, 720, 96);
        draw(bar);
        final Object x1 = field(bar, "geometryBarX");
        final Object h1 = field(bar, "geometryBarHeight");
        bar.setProgress(50);
        draw(bar);
        assertSame(x1, field(bar, "geometryBarX"));
        assertSame(h1, field(bar, "geometryBarHeight"));
    }

    @Test
    public void amplitudeChangeRebuildsGeometry() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        bar.setAmplitudes(new float[] {0.1f, 0.9f});
        layout(bar, 720, 96);
        draw(bar);
        final Object x1 = field(bar, "geometryBarX");
        bar.setAmplitudes(new float[] {0.1f, 0.9f, 0.5f});
        draw(bar);
        assertNotSame(x1, field(bar, "geometryBarX"));
    }

    @Test
    public void geometryMatchesAmplitudeCountAndClampsHeights() throws Exception {
        final AttachmentWaveformSeekBar bar = newBar();
        final float[] values = {-1f, 0.5f, 2f};
        bar.setAmplitudes(values);
        layout(bar, 720, 96);
        draw(bar);
        final float[] xs = (float[]) field(bar, "geometryBarX");
        final float[] hs = (float[]) field(bar, "geometryBarHeight");
        assertEquals(values.length, xs.length);
        assertEquals(values.length, hs.length);
        for (final float h : hs) {
            assertTrue(h >= 0f);
        }
    }
}
