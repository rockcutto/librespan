package eu.siacs.conversations.ui.attachments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import eu.siacs.conversations.security.cryptolock.AppMasterKey;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionStateV1;

import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class AttachmentAudioPlayerWaveformCacheTest {

    private Context context;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        cache().clear();
        resetRuntime(context);
    }

    @After
    public void tearDown() throws Exception {
        cache().clear();
        resetRuntime(context);
    }

    @Test
    public void cacheIsBoundedLruAndEvictsOldest() throws Exception {
        final Map<String, float[]> cache = cache();
        final int max = maxEntries();
        assertEquals(96, max);
        for (int i = 0; i < max + 10; i++) {
            cache.put("key" + i, new float[] {i});
        }
        assertEquals(max, cache.size());
        assertFalse(cache.containsKey("key0"));
        assertTrue(cache.containsKey("key" + (max + 9)));
    }

    @Test
    public void accessRecencyKeepsRecentlyReadEntries() throws Exception {
        final Map<String, float[]> cache = cache();
        final int max = maxEntries();
        cache.put("a", new float[] {1});
        cache.put("b", new float[] {2});
        cache.get("a");
        for (int i = 0; i < max - 1; i++) {
            cache.put("fill" + i, new float[] {i});
        }
        assertTrue(cache.containsKey("a"));
        assertFalse(cache.containsKey("b"));
        assertEquals(max, cache.size());
    }

    @Test
    public void cacheIsSharedAndSurvivesPlayerRelease() throws Exception {
        final Map<String, float[]> cache = cache();
        cache.put("account:uuid", new float[] {0.5f});
        // Activity teardown must free the player/executors but keep the shared in-memory cache so
        // that reopening the gallery reuses the amplitudes instead of re-decoding.
        new AttachmentAudioPlayer(null).release();
        assertTrue(cache.containsKey("account:uuid"));
    }

    @Test
    public void suspendForPrivacyClearsCache() throws Exception {
        final Map<String, float[]> cache = cache();
        cache.put("account:uuid", new float[] {0.5f});
        AttachmentAudioPlayer.suspendForPrivacy();
        assertTrue(cache.isEmpty());
    }

    @Test
    public void cryptoEpochChangeInvalidatesSecureWaveform() {
        resetRuntime(context);
        final long before = SecureContentCryptoSessionRuntimeV1.snapshot(context).getEpoch();
        // A real key-retirement transition bumps the crypto epoch.
        ReflectionHelpers.setStaticField(
                SecureContentCryptoSessionRuntimeV1.class,
                "activeMasterKey",
                AppMasterKey.Companion.generate(new SecureRandom()));
        ReflectionHelpers.setStaticField(
                SecureContentCryptoSessionRuntimeV1.class,
                "state",
                SecureContentCryptoSessionStateV1.ACTIVE);
        SecureContentCryptoSessionRuntimeV1.markRecoveryRequired(context);
        final long after = SecureContentCryptoSessionRuntimeV1.snapshot(context).getEpoch();
        assertTrue(after > before);
        assertTrue(AttachmentAudioPlayer.isWaveformCryptoInvalidated(context, true, before));
    }

    @Test
    public void cryptoUnavailableInvalidatesSecureWaveformOnly() {
        resetRuntime(context);
        final long epoch = SecureContentCryptoSessionRuntimeV1.snapshot(context).getEpoch();
        ReflectionHelpers.setStaticField(
                SecureContentCryptoSessionRuntimeV1.class,
                "state",
                SecureContentCryptoSessionStateV1.LOCKED);
        assertTrue(AttachmentAudioPlayer.isWaveformCryptoInvalidated(context, true, epoch));
        // Plaintext waveforms are not gated by the crypto session.
        assertFalse(AttachmentAudioPlayer.isWaveformCryptoInvalidated(context, false, epoch));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, float[]> cache() throws Exception {
        final Field f = AttachmentAudioPlayer.class.getDeclaredField("WAVEFORM_CACHE");
        f.setAccessible(true);
        return (Map<String, float[]>) f.get(null);
    }

    private static int maxEntries() throws Exception {
        final Field f = AttachmentAudioPlayer.class.getDeclaredField("MAX_WAVEFORM_CACHE_ENTRIES");
        f.setAccessible(true);
        return f.getInt(null);
    }

    // Test isolation only: no production reset/unlock bypass is added. Mirrors JpegPrivacyTest.
    private static void resetRuntime(final Context context) {
        final Class<?> runtime = SecureContentCryptoSessionRuntimeV1.class;
        final AppMasterKey key = ReflectionHelpers.getStaticField(runtime, "activeMasterKey");
        if (key != null) {
            key.close();
        }
        ReflectionHelpers.setStaticField(runtime, "activeMasterKey", null);
        ReflectionHelpers.setStaticField(runtime, "initialized", false);
        ReflectionHelpers.setStaticField(runtime, "activationStore", null);
        ReflectionHelpers.setStaticField(runtime, "activationTransactionId", null);
        ReflectionHelpers.setStaticField(
                runtime, "state", SecureContentCryptoSessionStateV1.INACTIVE);
        ReflectionHelpers.setStaticField(runtime, "epoch", 1L);
        context.getSharedPreferences("inactive_device_activation_v1", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit();
    }
}
