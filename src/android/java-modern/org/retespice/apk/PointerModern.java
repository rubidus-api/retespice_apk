/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Field;

/**
 * Modern stylus, physical mouse, wheel, pointer capture (API 26+), and DeX/external display helper.
 * Compiled against android-34; floor code must guard calls with Build.VERSION.SDK_INT.
 */
public final class PointerModern {

    private PointerModern() {}

    /** Hover events over a control above the guest screen. */
    public interface HudHover {
        void onHudHover(int toolType, int action, float x, float y, int buttonState);
    }

    public static int getToolType(MotionEvent ev, int idx) {
        if (ev == null || Build.VERSION.SDK_INT < 14) return 1;
        return ev.getToolType(idx);
    }

    public static int getButtonState(MotionEvent ev) {
        if (ev == null || Build.VERSION.SDK_INT < 14) return 0;
        return ev.getButtonState();
    }

    public static float getVScroll(MotionEvent ev) {
        if (ev == null || Build.VERSION.SDK_INT < 12) return 0f;
        return ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
    }

    public static float getHScroll(MotionEvent ev) {
        if (ev == null || Build.VERSION.SDK_INT < 12) return 0f;
        return ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
    }

    /** Hooks hover and wheel listeners (API 14+). */
    public static void installHoverAndGenericListeners(View view, final PointerCallbacks cb) {
        if (view == null || cb == null || Build.VERSION.SDK_INT < 14) return;
        view.setOnHoverListener(new View.OnHoverListener() {
            @Override
            public boolean onHover(View v, MotionEvent ev) {
                int tool = pointerTool(ev);
                cb.onHover(tool, ev.getActionMasked(), ev.getX(), ev.getY(), ev.getButtonState());
                return true;
            }
        });
        view.setOnGenericMotionListener(new View.OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                    cb.onScroll(ev.getAxisValue(MotionEvent.AXIS_VSCROLL),
                            ev.getAxisValue(MotionEvent.AXIS_HSCROLL));
                    return true;
                }
                int tool = ev.getPointerCount() > 0 ? ev.getToolType(0) : 1;
                if (tool == MotionEvent.TOOL_TYPE_MOUSE || tool == MotionEvent.TOOL_TYPE_STYLUS) {
                    cb.onHover(tool, ev.getActionMasked(), ev.getX(), ev.getY(), ev.getButtonState());
                    return true;
                }
                return false;
            }
        });
    }

    /**
     * Keeps mouse events over a control away from the guest screen behind it (API 14+).
     * onHover, when given, receives hover events in the coordinates of the parent view.
     */
    public static void installHudListeners(View view, final HudHover onHover) {
        if (view == null || Build.VERSION.SDK_INT < 14) return;
        view.setOnHoverListener(new View.OnHoverListener() {
            @Override
            public boolean onHover(View v, MotionEvent ev) {
                if (onHover != null) {
                    onHover.onHudHover(pointerTool(ev), ev.getActionMasked(),
                            v.getLeft() + ev.getX(), v.getTop() + ev.getY(), ev.getButtonState());
                }
                return true;
            }
        });
        view.setOnGenericMotionListener(new View.OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent ev) {
                v.onGenericMotionEvent(ev); /* the control's own wheel scrolling */
                return true;
            }
        });
    }

    /** Tool type, with a touchpad that reports fingers but drives a pointer counted as a mouse. */
    private static int pointerTool(MotionEvent ev) {
        int tool = ev.getPointerCount() > 0 ? ev.getToolType(0) : MotionEvent.TOOL_TYPE_FINGER;
        if (tool != MotionEvent.TOOL_TYPE_STYLUS
                && (ev.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            return MotionEvent.TOOL_TYPE_MOUSE;
        }
        return tool;
    }

    /** Hooks captured pointer listener for true Server Mouse relative motion (API 26+). */
    public static void installPointerCapture(View view, final PointerCallbacks cb) {
        if (view == null || cb == null || Build.VERSION.SDK_INT < 26) return;
        view.setOnCapturedPointerListener(new View.OnCapturedPointerListener() {
            @Override
            public boolean onCapturedPointer(View v, MotionEvent ev) {
                cb.onCapturedPointer(
                        ev.getActionMasked(),
                        ev.getX(),
                        ev.getY(),
                        ev.getButtonState(),
                        ev.getAxisValue(MotionEvent.AXIS_VSCROLL));
                return true;
            }
        });
    }

    public static void requestCapture(View view) {
        if (view != null && Build.VERSION.SDK_INT >= 26) {
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.requestFocus();
            view.requestPointerCapture();
        }
    }

    public static void releaseCapture(View view) {
        if (view != null && Build.VERSION.SDK_INT >= 26 && view.hasPointerCapture()) {
            view.releasePointerCapture();
        }
    }

    public static boolean isDesktopOrExternalDisplay(Activity act) {
        if (act == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 17) {
                Display d = act.getWindowManager().getDefaultDisplay();
                if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        try {
            Configuration cfg = act.getResources().getConfiguration();
            Field f = cfg.getClass().getField("semDesktopModeEnabled");
            int val = f.getInt(cfg);
            Field onField = cfg.getClass().getField("SEM_DESKTOP_MODE_ENABLED");
            if (val == onField.getInt(cfg)) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            DisplayMetrics dm = act.getResources().getDisplayMetrics();
            float wDp = dm.density > 0 ? dm.widthPixels / dm.density : dm.widthPixels;
            if (act.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                    && wDp >= 1100f) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
