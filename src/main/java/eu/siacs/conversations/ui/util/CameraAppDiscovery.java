// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0

package eu.siacs.conversations.ui.util;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Fixed allowlist of supported third-party cameras. Presence and photo/video capture support are
 * checked per package via {@code setPackage}, so this never enumerates installed apps and needs no
 * {@code QUERY_ALL_PACKAGES}. The packages are declared in {@code <queries>} in the manifest.
 */
public final class CameraAppDiscovery {

    private static final String[] SUPPORTED_CAMERAS = {
        "net.sourceforge.opencamera", // Open Camera
    };

    public static final class CameraApp {
        public final String label;
        public final String packageName;

        private CameraApp(final String label, final String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    private CameraAppDiscovery() {}

    /** Supported cameras that are currently installed and handle photo capture. */
    public static List<CameraApp> list(final Context context) {
        final PackageManager pm = context.getPackageManager();
        final List<CameraApp> apps = new ArrayList<>();
        for (final String packageName : SUPPORTED_CAMERAS) {
            if (!isAvailable(context, packageName)) {
                continue;
            }
            final String label = label(pm, packageName);
            if (label == null) {
                continue;
            }
            apps.add(new CameraApp(label, packageName));
        }
        Collections.sort(apps, (a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    public static boolean isAvailable(final Context context, final String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        final Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.setPackage(packageName);
        return !context.getPackageManager()
                .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .isEmpty();
    }

    public static boolean resolvesVideo(final Context context, final String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        final Intent intent = new Intent(MediaStore.ACTION_VIDEO_CAPTURE);
        intent.setPackage(packageName);
        return !context.getPackageManager()
                .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .isEmpty();
    }

    private static String label(final PackageManager pm, final String packageName) {
        try {
            final ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
            return String.valueOf(pm.getApplicationLabel(info));
        } catch (final PackageManager.NameNotFoundException e) {
            return null;
        }
    }
}
