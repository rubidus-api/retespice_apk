/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * Modern immersive system-bar controller compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 19.
 */
public final class ImmersiveModern {

    private ImmersiveModern() {}

    @SuppressWarnings("deprecation")
    public static void applyImmersive(Activity act, boolean immersive) {
        if (act == null) return;
        Window win = act.getWindow();
        if (win == null) return;

        if (Build.VERSION.SDK_INT >= 28) {
            // The window reaches the display edge beside a cutout; the viewer keeps the guest
            // screen and menus out of the cutout with InsetsModern.readCutoutInsets.
            WindowManager.LayoutParams lp = win.getAttributes();
            int mode = immersive
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            if (lp.layoutInDisplayCutoutMode != mode) {
                lp.layoutInDisplayCutoutMode = mode;
                win.setAttributes(lp);
            }
        }

        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(!immersive);
            WindowInsetsController ctl = win.getInsetsController();
            if (ctl != null) {
                if (immersive) {
                    ctl.hide(WindowInsets.Type.systemBars());
                    ctl.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    ctl.show(WindowInsets.Type.systemBars());
                }
            }
            return;
        }

        View decor = win.getDecorView();
        if (decor == null) return;
        if (immersive) {
            decor.setSystemUiVisibility(
                    // Without LAYOUT_STABLE: it would report the hidden bars as insets.
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }
}
