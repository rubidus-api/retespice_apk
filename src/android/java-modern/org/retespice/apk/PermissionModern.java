/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * Runtime permission helper compiled against android-34.
 * Floor code must call only behind Build.VERSION.SDK_INT >= 23.
 */
public final class PermissionModern {

    private PermissionModern() {}

    public static boolean hasRecordAudio(Context act) {
        if (act == null) return false;
        return act.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static void requestRecordAudio(Activity act, int requestCode) {
        if (act == null) return;
        act.requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, requestCode);
    }
}
