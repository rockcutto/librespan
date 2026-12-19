package eu.siacs.conversations.ui.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.content.Context;
import androidx.preference.PreferenceManager;
import eu.siacs.conversations.AppSettings;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class CameraAppDiscoveryTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void cameraPackageDefaultsToSystem() {
        assertNull(new AppSettings(context).getCameraPackage());
    }

    @Test
    public void cameraPackageReturnsStoredValue() {
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit().putString(AppSettings.CAMERA_APP, "net.sourceforge.opencamera").commit();
        assertEquals("net.sourceforge.opencamera", new AppSettings(context).getCameraPackage());
    }

    @Test
    public void emptyCameraPackageMeansSystem() {
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit().putString(AppSettings.CAMERA_APP, "").commit();
        assertNull(new AppSettings(context).getCameraPackage());
    }
}
