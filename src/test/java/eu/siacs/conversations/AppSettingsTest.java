package eu.siacs.conversations;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class AppSettingsTest {

    private Context context;
    private SharedPreferences preferences;
    private AppSettings settings;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        preferences = PreferenceManager.getDefaultSharedPreferences(context);
        preferences.edit().remove(AppSettings.CLEAN_TRACKING_PARAMS).commit();
        settings = new AppSettings(context);
    }

    @Test
    public void cleanTrackingParamsDefaultsToTrue() {
        assertTrue(settings.isCleanTrackingParams());
    }

    @Test
    public void cleanTrackingParamsAppliesImmediatelyWithoutRestart() {
        preferences.edit().putBoolean(AppSettings.CLEAN_TRACKING_PARAMS, false).commit();
        assertFalse(settings.isCleanTrackingParams());
        preferences.edit().putBoolean(AppSettings.CLEAN_TRACKING_PARAMS, true).commit();
        assertTrue(settings.isCleanTrackingParams());
    }
}
