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

import org.retespice.core.KeyboardHeight;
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
    private final KeyboardHeight keyboard = new KeyboardHeight();
    private volatile int height;

    KeyboardProbe(Activity act, View root, LogRing log, Host host) {
        this.act = act;
        this.root = root;
        this.log = log;
        this.host = host;
    }

    int height() { return height; }

    /** After a change of the screen the largest height so far means nothing. */
    void forgetHeight() { keyboard.forget(); }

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

    /** Also for the viewer to call when its own window was laid out: after a turn that may come last. */
    @Override
    public void onGlobalLayout() {
        if (view == null || view.getHeight() == 0) return; // not laid out yet
        Rect r = new Rect();
        view.getWindowVisibleDisplayFrame(r);
        int measured = keyboard.measure(root.getWidth(), root.getHeight(), view.getHeight(),
                r.width(), r.bottom, host.cutoutTop());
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
