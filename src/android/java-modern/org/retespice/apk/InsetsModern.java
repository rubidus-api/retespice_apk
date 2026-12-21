/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Rect;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;

/**
 * Modern WindowInsets reader compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 20.
 */
public final class InsetsModern {

    private InsetsModern() {}

    /** Writes [left, top, right, bottom] OS system-bar and cutout insets in pixels into out4. */
    public static void readSystemInsets(View view, int[] out4) {
        if (out4 == null || out4.length < 4) return;
        out4[0] = 0;
        out4[1] = 0;
        out4[2] = 0;
        out4[3] = 0;
        if (view == null) return;

        WindowInsets wi = view.getRootWindowInsets();
        if (wi == null) return;

        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets sys = wi.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            out4[0] = sys.left;
            out4[1] = sys.top;
            out4[2] = sys.right;
            out4[3] = sys.bottom;
            return;
        }

        int l = wi.getSystemWindowInsetLeft();
        int t = wi.getSystemWindowInsetTop();
        int r = wi.getSystemWindowInsetRight();
        int b = wi.getSystemWindowInsetBottom();

        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cut = wi.getDisplayCutout();
            if (cut != null) {
                if (cut.getSafeInsetLeft() > l) l = cut.getSafeInsetLeft();
                if (cut.getSafeInsetTop() > t) t = cut.getSafeInsetTop();
                if (cut.getSafeInsetRight() > r) r = cut.getSafeInsetRight();
                if (cut.getSafeInsetBottom() > b) b = cut.getSafeInsetBottom();
            }
        }

        out4[0] = l;
        out4[1] = t;
        out4[2] = r;
        out4[3] = b;
    }

    /** Returns bottom height occluded by the soft keyboard (IME) in pixels. */
    public static int readImeBottomInset(View view) {
        if (view == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsets wi = view.getRootWindowInsets();
            if (wi == null) return 0;
            return Math.max(0, wi.getInsets(WindowInsets.Type.ime()).bottom);
        }
        Rect vis = new Rect();
        view.getWindowVisibleDisplayFrame(vis);
        int rootH = view.getRootView() != null ? view.getRootView().getHeight() : view.getHeight();
        int diff = rootH - vis.bottom;
        return diff > (rootH / 6) ? diff : 0;
    }

    /** Registers a WindowInsets change listener on API 20+. */
    public static void installInsetsListener(View view, final Runnable onChanged) {
        if (view == null || onChanged == null) return;
        view.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                onChanged.run();
                return v.onApplyWindowInsets(insets);
            }
        });
    }
}
