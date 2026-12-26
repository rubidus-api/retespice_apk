/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.PopupWindow;

import org.retespice.core.diag.LogRing;

/**
 * Measures the height of the soft keyboard before Android 11: an empty window beside the full screen
 * viewer, which the keyboard makes smaller although it leaves the viewer alone. UI thread.
 */
final class KeyboardProbe implements ViewTreeObserver.OnGlobalLayoutListener {

    interface Host {
        int cutoutTop();
        void onKeyboardHeight();
    }

    private final Activity act;
    private final View root;
    private final LogRing log;
    private final Host host;
    private PopupWindow popup;
    private View view;
    private int maxHeight;
    private volatile int height;

    KeyboardProbe(Activity act, View root, LogRing log, Host host) {
        this.act = act;
        this.root = root;
        this.log = log;
        this.host = host;
    }

    int height() { return height; }

    /** After a change of the screen the largest height so far means nothing. */
    void forgetHeight() { maxHeight = 0; }

    void show() {
        if (act.isFinishing() || popup != null || root.getWindowToken() == null) return;
        try {
            view = new View(act);
            view.setBackgroundColor(Color.TRANSPARENT);
            popup = new PopupWindow(view, 0, ViewGroup.LayoutParams.MATCH_PARENT);
            popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            popup.setFocusable(false);
            popup.setTouchable(false);
            popup.setOutsideTouchable(false);
            popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
            popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            view.getViewTreeObserver().addOnGlobalLayoutListener(this);
            popup.showAtLocation(root, Gravity.NO_GRAVITY, 0, 0);
        } catch (RuntimeException ex) { // without it the keyboard height comes from the insets alone
            log.append("Keyboard probe not shown: " + ex);
            popup = null;
            view = null;
        }
    }

    @Override
    public void onGlobalLayout() {
        if (view == null) return;
        int rootH = root.getHeight();
        int h = view.getHeight();
        Rect r = new Rect();
        view.getWindowVisibleDisplayFrame(r);
        maxHeight = Math.max(maxHeight, Math.max(rootH, Math.max(h, r.bottom)));
        /* The probe window stays below a cutout, the viewer window does not. */
        int diff = Math.max(maxHeight - host.cutoutTop() - h, maxHeight - r.bottom);
        int measured = (maxHeight > 0 && diff > (maxHeight / 6)) ? diff : 0;
        if (measured != height) {
            height = measured;
            host.onKeyboardHeight();
        }
    }

    @SuppressWarnings("deprecation")
    void close() {
        if (view != null) view.getViewTreeObserver().removeGlobalOnLayoutListener(this);
        if (popup != null) {
            try {
                if (popup.isShowing()) popup.dismiss();
            } catch (IllegalArgumentException windowGone) {
                /* then it is off the screen already */
            }
        }
        popup = null;
        view = null;
    }
}
