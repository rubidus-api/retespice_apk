/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.content.ComponentName;
import android.os.Build;
import android.util.Log;
import android.view.WindowManager;

/** Asks the system to leave its keyboard shortcuts to the viewer (R4.7). */
public final class SystemKeys {

    private SystemKeys() {}

    /** Android 17 and later have a window flag for this; no user step is needed. */
    public static boolean hasWindowCapture() { return Build.VERSION.SDK_INT >= 37; }

    public static boolean isServiceRunning() { return SystemKeyService.isRunning(); }

    public static void setTarget(SystemKeyService.Target t) { SystemKeyService.setTarget(t); }

    public static void clearTarget(SystemKeyService.Target t) { SystemKeyService.clearTarget(t); }

    public static void setCapture(Activity act, boolean on) {
        if (hasWindowCapture()) {
            try {
                WindowManager.LayoutParams lp = act.getWindow().getAttributes();
                WindowManager.LayoutParams.class.getMethod("setKeyboardCaptureEnabled", boolean.class).invoke(lp, on);
                act.getWindow().setAttributes(lp);
            } catch (Exception ex) {
                Log.w("ReteSpice", "keys not captured by the window: " + ex); // the service still works
            }
        }
        try { // Samsung: the Windows/Command key alone
            Class<?> c = Class.forName("com.samsung.android.view.SemWindowManager");
            Object wm = c.getMethod("getInstance").invoke(null);
            c.getMethod("requestMetaKeyEvent", ComponentName.class, boolean.class)
                    .invoke(wm, act.getComponentName(), on);
        } catch (ClassNotFoundException notSamsung) {
            /* only Samsung has it */
        } catch (Exception ex) {
            Log.w("ReteSpice", "Windows key not captured: " + ex);
        }
    }
}
