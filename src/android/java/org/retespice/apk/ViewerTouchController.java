/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.MotionEvent;

import org.retespice.core.ViewportMath;
import org.retespice.core.input.ScrollSteps;
import org.retespice.core.proto.SpiceProto;

/**
 * Unified input controller for Direct Touch, Touchpad (relative cursor), Zoom Control (pinch/pan),
 * S Pen stylus hover & side-button right-click, physical mouse, and IME-area exclusion (D7).
 * Floating HUD controls are siblings rendered above the SurfaceView and always receive direct
 * finger touch before events reach this controller.
 */
final class ViewerTouchController implements PointerCallbacks {

    interface Host {
        SpiceSession session();
        ViewportMath.ViewerLayout currentLayout();
        int guestWidth();
        int guestHeight();
        int activeHeadIndex();
        int imeBottomPx();
        int viewHeightPx();
        float zoom();
        void setZoomAndPan(float newZoom, float newPanX, float newPanY);
        float panX();
        float panY();
        boolean isZoomMode();
        boolean isTouchpadMode();
        /** True while the menu is open or a floating control is held: the guest gets no pointer events. */
        boolean isPointerTaken();
        void onVirtualCursorMoved(int gx, int gy);
        void onUserInteractionStart();
        void onUserInteractionEnd();
    }

    private static final int TOOL_STYLUS = 2;
    private static final int TOOL_MOUSE = 3;
    private static final int BTN_PRIMARY = 1;
    private static final int BTN_SECONDARY = 2;
    private static final int BTN_TERTIARY = 4;
    private static final int BTN_BACK = 8;
    private static final int BTN_FORWARD = 16;
    private static final int BTN_STYLUS_PRIMARY = 32;

    private static final float TAP_SLOP_PX = 14f;
    private static final long TAP_TIMEOUT_MS = 260L;
    private static final long LONG_PRESS_MS = 450L;
    private static final long DOUBLE_TAP_MS = 320L;

    private final Host host;
    private final Handler handler = new Handler();

    /* The render thread reads these. */
    private volatile int virtX;
    private volatile int virtY;
    private volatile boolean virtInitialized;

    private float downX, downY, lastX, lastY;
    private long downTimeMs;
    private long lastTapTimeMs;
    private boolean movedPastSlop;
    private boolean multiTouchSeen;
    private boolean longPressFired;
    private boolean doubleTapDragging;
    private boolean directDragging;
    private float subDx, subDy;
    private float scrollAccum;
    private float capturedDx, capturedDy;
    private final ScrollSteps wheel = new ScrollSteps();
    private float lastPinchDist;
    private float lastMidX, lastMidY;
    private int lastMouseButtons;
    private boolean ignoreGesture;
    private int activeStylusBtn;

    private final Runnable longPressTask = new Runnable() {
        @Override public void run() {
            if (multiTouchSeen || movedPastSlop || host.isZoomMode()) return;
            longPressFired = true;
            if (!host.isTouchpadMode()) {
                // Direct touch long press -> right click at touch location
                SpiceSession s = host.session();
                if (s != null) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, true);
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, false);
                }
            }
        }
    };

    ViewerTouchController(Host host) {
        this.host = host;
    }

    int virtualCursorX() { return virtX; }
    int virtualCursorY() { return virtY; }
    boolean hasVirtualCursor() { return virtInitialized; }

    void syncVirtualCursor(int gx, int gy) {
        int gw = host.guestWidth();
        int gh = host.guestHeight();
        if (gw <= 0 || gh <= 0) return;
        virtX = Math.max(0, Math.min(gw - 1, gx));
        virtY = Math.max(0, Math.min(gh - 1, gy));
        virtInitialized = true;
    }

    private void ensureVirtualInit() {
        if (!virtInitialized) {
            int gw = host.guestWidth();
            int gh = host.guestHeight();
            if (gw > 0 && gh > 0) {
                virtX = gw / 2;
                virtY = gh / 2;
                virtInitialized = true;
            }
        }
    }

    boolean onTouchEvent(MotionEvent ev) {
        SpiceSession s = host.session();
        if (s == null || ev == null) return false;

        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            ignoreGesture = false;
            host.onUserInteractionStart();
        }
        if (ignoreGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ignoreGesture = false;
            }
            return false;
        }

        if (host.isZoomMode()) {
            return handleZoomTouch(ev, action);
        }

        int tool = (Build.VERSION.SDK_INT >= 14 && ev.getPointerCount() > 0)
                ? PointerModern.getToolType(ev, 0) : 1;
        int btnState = (Build.VERSION.SDK_INT >= 14) ? PointerModern.getButtonState(ev) : 0;

        if (tool == TOOL_STYLUS) {
            return handleStylusTouch(ev, action, btnState, s);
        }
        if (tool == TOOL_MOUSE) {
            return handlePhysicalMouseTouch(ev, action, btnState, s);
        }
        if (host.isTouchpadMode()) {
            return handleTouchpadTouch(ev, action, s);
        }
        return handleDirectTouch(ev, action, s);
    }

    private boolean handleZoomTouch(MotionEvent ev, int action) {
        int count = ev.getPointerCount();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                lastX = ev.getX();
                lastY = ev.getY();
                lastPinchDist = 0f;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (count >= 2) {
                    lastPinchDist = spacing(ev);
                    lastMidX = (ev.getX(0) + ev.getX(1)) * 0.5f;
                    lastMidY = (ev.getY(0) + ev.getY(1)) * 0.5f;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (count >= 2) {
                    float dist = spacing(ev);
                    float midX = (ev.getX(0) + ev.getX(1)) * 0.5f;
                    float midY = (ev.getY(0) + ev.getY(1)) * 0.5f;
                    float newZ = host.zoom();
                    if (lastPinchDist > 10f && dist > 10f) {
                        newZ = ViewportMath.clampZoom(newZ * (dist / lastPinchDist));
                    }
                    float dx = lastMidX - midX;
                    float dy = lastMidY - midY;
                    lastPinchDist = dist;
                    lastMidX = midX;
                    lastMidY = midY;
                    host.setZoomAndPan(newZ, host.panX() + dx, host.panY() + dy);
                } else {
                    float dx = lastX - ev.getX();
                    float dy = lastY - ev.getY();
                    lastX = ev.getX();
                    lastY = ev.getY();
                    host.setZoomAndPan(host.zoom(), host.panX() + dx, host.panY() + dy);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP: {
                int rest = ev.getActionIndex() == 0 ? 1 : 0; // go on from the finger that stays
                lastX = ev.getX(rest);
                lastY = ev.getY(rest);
                lastPinchDist = 0f;
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                lastPinchDist = 0f;
                host.onUserInteractionEnd();
                return true;
            default:
                return true;
        }
    }

    private boolean handleStylusTouch(MotionEvent ev, int action, int btnState, SpiceSession s) {
        int[] gxy = new int[2];
        boolean mapped = ViewportMath.mapViewToGuest(
                ev.getX(), ev.getY(), host.currentLayout(), host.guestWidth(), host.guestHeight(), gxy);
        if (mapped) {
            syncVirtualCursor(gxy[0], gxy[1]);
            s.sendMouseMoveAbsolute(gxy[0], gxy[1], host.activeHeadIndex());
            host.onVirtualCursorMoved(gxy[0], gxy[1]);
        }
        if (action == MotionEvent.ACTION_DOWN) {
            activeStylusBtn = (btnState & (BTN_STYLUS_PRIMARY | BTN_SECONDARY)) != 0
                    ? SpiceProto.MOUSE_BUTTON_RIGHT : SpiceProto.MOUSE_BUTTON_LEFT;
            s.sendMouseButton(activeStylusBtn, true);
            host.onVirtualCursorMoved(virtX, virtY);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (activeStylusBtn != 0) {
                s.sendMouseButton(activeStylusBtn, false);
                activeStylusBtn = 0;
                host.onVirtualCursorMoved(virtX, virtY);
            }
            host.onUserInteractionEnd();
        }
        return true;
    }

    private boolean handlePhysicalMouseTouch(MotionEvent ev, int action, int btnState, SpiceSession s) {
        if (!s.isServerMouseMode()) {
            int[] gxy = new int[2];
            if (ViewportMath.mapViewToGuest(
                    ev.getX(), ev.getY(), host.currentLayout(), host.guestWidth(), host.guestHeight(), gxy)) {
                syncVirtualCursor(gxy[0], gxy[1]);
                s.sendMouseMoveAbsolute(gxy[0], gxy[1], host.activeHeadIndex());
                host.onVirtualCursorMoved(gxy[0], gxy[1]);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            int dx = Math.round(ev.getX() - lastX);
            int dy = Math.round(ev.getY() - lastY);
            if (dx != 0 || dy != 0) s.sendMouseMoveRelative(dx, dy);
        }
        lastX = ev.getX();
        lastY = ev.getY();
        syncMouseButtons(btnState, s);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (btnState == 0) syncMouseButtons(0, s);
            host.onUserInteractionEnd();
        }
        return true;
    }

    private boolean handleDirectTouch(MotionEvent ev, int action, SpiceSession s) {
        int[] gxy = new int[2];
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = ev.getX();
                downY = lastY = ev.getY();
                downTimeMs = ev.getEventTime();
                movedPastSlop = false;
                multiTouchSeen = false;
                longPressFired = false;
                directDragging = false;
                scrollAccum = 0f;
                if (ViewportMath.mapViewToGuest(downX, downY, host.currentLayout(),
                        host.guestWidth(), host.guestHeight(), gxy)) {
                    syncVirtualCursor(gxy[0], gxy[1]);
                    s.sendMouseMoveAbsolute(gxy[0], gxy[1], host.activeHeadIndex());
                    host.onVirtualCursorMoved(gxy[0], gxy[1]);
                }
                handler.postDelayed(longPressTask, LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                multiTouchSeen = true;
                handler.removeCallbacks(longPressTask);
                if (directDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    directDragging = false;
                }
                lastMidY = (ev.getY(0) + ev.getY(1)) * 0.5f;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (multiTouchSeen && ev.getPointerCount() >= 2) {
                    float my = (ev.getY(0) + ev.getY(1)) * 0.5f;
                    scrollAccum += (my - lastMidY);
                    lastMidY = my;
                    int steps = (int) (scrollAccum / 24f);
                    if (steps != 0) {
                        scrollAccum -= steps * 24f;
                        s.sendMouseWheel(steps);
                    }
                    return true;
                }
                if (multiTouchSeen) return true; // the finger left over from a scroll does not drag
                if (!movedPastSlop && dist(ev.getX() - downX, ev.getY() - downY) > TAP_SLOP_PX) {
                    movedPastSlop = true;
                    handler.removeCallbacks(longPressTask);
                    if (!longPressFired) {
                        directDragging = true;
                        s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
                    }
                }
                if (movedPastSlop && ViewportMath.mapViewToGuest(ev.getX(), ev.getY(),
                        host.currentLayout(), host.guestWidth(), host.guestHeight(), gxy)) {
                    syncVirtualCursor(gxy[0], gxy[1]);
                    s.sendMouseMoveAbsolute(gxy[0], gxy[1], host.activeHeadIndex());
                    host.onVirtualCursorMoved(gxy[0], gxy[1]);
                }
                lastX = ev.getX();
                lastY = ev.getY();
                return true;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(longPressTask);
                if (directDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    directDragging = false;
                    host.onVirtualCursorMoved(virtX, virtY);
                } else if (!multiTouchSeen && !longPressFired && !movedPastSlop
                        && (ev.getEventTime() - downTimeMs) <= LONG_PRESS_MS) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                }
                host.onUserInteractionEnd();
                return true;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(longPressTask);
                if (directDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    directDragging = false;
                }
                host.onUserInteractionEnd();
                return true;
            default:
                return true;
        }
    }

    private boolean handleTouchpadTouch(MotionEvent ev, int action, SpiceSession s) {
        ensureVirtualInit();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = ev.getX();
                downY = lastY = ev.getY();
                downTimeMs = ev.getEventTime();
                movedPastSlop = false;
                multiTouchSeen = false;
                scrollAccum = 0f;
                subDx = 0f;
                subDy = 0f;
                if ((downTimeMs - lastTapTimeMs) <= DOUBLE_TAP_MS) {
                    doubleTapDragging = true;
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
                    host.onVirtualCursorMoved(virtX, virtY);
                }
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                multiTouchSeen = true;
                if (doubleTapDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    doubleTapDragging = false;
                }
                if (ev.getPointerCount() >= 2) {
                    lastMidY = (ev.getY(0) + ev.getY(1)) * 0.5f;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (multiTouchSeen && ev.getPointerCount() >= 2) {
                    float my = (ev.getY(0) + ev.getY(1)) * 0.5f;
                    scrollAccum += (my - lastMidY);
                    lastMidY = my;
                    int steps = (int) (scrollAccum / 24f);
                    if (steps != 0) {
                        scrollAccum -= steps * 24f;
                        movedPastSlop = true;
                        s.sendMouseWheel(steps);
                    }
                    return true;
                }
                if (multiTouchSeen) return true; // the finger left over from a scroll does not move the cursor
                float rdx = ev.getX() - lastX;
                float rdy = ev.getY() - lastY;
                lastX = ev.getX();
                lastY = ev.getY();
                if (!movedPastSlop && dist(lastX - downX, lastY - downY) > TAP_SLOP_PX) {
                    movedPastSlop = true;
                }
                float speed = dist(rdx, rdy);
                float gain = 1.15f + Math.min(1.6f, speed / 22f);
                subDx += rdx * gain;
                subDy += rdy * gain;
                int ix = (int) subDx;
                int iy = (int) subDy;
                subDx -= ix;
                subDy -= iy;
                if (ix != 0 || iy != 0) {
                    if (s.isServerMouseMode()) {
                        s.sendMouseMoveRelative(ix, iy);
                    } else {
                        int gw = host.guestWidth();
                        int gh = host.guestHeight();
                        if (gw > 0 && gh > 0) {
                            virtX = Math.max(0, Math.min(gw - 1, virtX + ix));
                            virtY = Math.max(0, Math.min(gh - 1, virtY + iy));
                            s.sendMouseMoveAbsolute(virtX, virtY, host.activeHeadIndex());
                            host.onVirtualCursorMoved(virtX, virtY);
                        }
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                long dur = ev.getEventTime() - downTimeMs;
                if (doubleTapDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    doubleTapDragging = false;
                    lastTapTimeMs = 0L;
                    host.onVirtualCursorMoved(virtX, virtY);
                } else if (multiTouchSeen && !movedPastSlop && dur <= TAP_TIMEOUT_MS + 100L) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, true);
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, false);
                } else if (!multiTouchSeen && !movedPastSlop && dur <= TAP_TIMEOUT_MS) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    lastTapTimeMs = ev.getEventTime();
                }
                host.onUserInteractionEnd();
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (doubleTapDragging) {
                    s.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);
                    doubleTapDragging = false;
                }
                host.onUserInteractionEnd();
                return true;
            default:
                return true;
        }
    }

    @Override
    public void onHover(int toolType, int action, float x, float y, int buttonState) {
        SpiceSession s = host.session();
        if (s == null || host.isPointerTaken() || host.isZoomMode()) return;
        // Sent when a button goes down, already with that button in it, also for a press on a
        // floating control. A press on the guest screen arrives as its own touch event.
        if (action == MotionEvent.ACTION_HOVER_EXIT) return;
        if (!s.isServerMouseMode()) {
            int[] gxy = new int[2];
            if (ViewportMath.mapViewToGuest(x, y, host.currentLayout(),
                    host.guestWidth(), host.guestHeight(), gxy)) {
                syncVirtualCursor(gxy[0], gxy[1]);
                s.sendMouseMoveAbsolute(gxy[0], gxy[1], host.activeHeadIndex());
                host.onVirtualCursorMoved(gxy[0], gxy[1]);
            }
        }
        syncMouseButtons(buttonState, s);
    }

    @Override
    public void onScroll(float vScroll, float hScroll) {
        SpiceSession s = host.session();
        if (s == null || host.isPointerTaken() || host.isZoomMode()) return;
        int steps = wheel.add(vScroll, SystemClock.uptimeMillis());
        if (steps != 0) s.sendMouseWheel(steps);
    }

    @Override
    public void onCapturedPointer(int action, float dx, float dy, int buttonState, float vScroll) {
        SpiceSession s = host.session();
        if (s == null || host.isZoomMode()) return;
        if (dx != 0f || dy != 0f) {
            capturedDx += dx;
            capturedDy += dy;
            int ix = (int) capturedDx;
            int iy = (int) capturedDy;
            capturedDx -= ix;
            capturedDy -= iy;
            if (ix != 0 || iy != 0) s.sendMouseMoveRelative(ix, iy);
        }
        int steps = wheel.add(vScroll, SystemClock.uptimeMillis());
        if (steps != 0) s.sendMouseWheel(steps);
        syncMouseButtons(buttonState, s);
    }

    private void syncMouseButtons(int newMask, SpiceSession s) {
        int changed = newMask ^ lastMouseButtons;
        if (changed == 0) return;
        syncOne(changed, newMask, BTN_PRIMARY, SpiceProto.MOUSE_BUTTON_LEFT, s);
        syncOne(changed, newMask, BTN_SECONDARY, SpiceProto.MOUSE_BUTTON_RIGHT, s);
        syncOne(changed, newMask, BTN_TERTIARY, SpiceProto.MOUSE_BUTTON_MIDDLE, s);
        syncOne(changed, newMask, BTN_BACK, SpiceProto.MOUSE_BUTTON_SIDE, s);
        syncOne(changed, newMask, BTN_FORWARD, SpiceProto.MOUSE_BUTTON_EXTRA, s);
        lastMouseButtons = newMask;
        host.onVirtualCursorMoved(virtX, virtY);
    }

    private static void syncOne(int changed, int newMask, int androidBit, int spiceBtn, SpiceSession s) {
        if ((changed & androidBit) != 0) {
            s.sendMouseButton(spiceBtn, (newMask & androidBit) != 0);
        }
    }

    private static float dist(float dx, float dy) {
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float spacing(MotionEvent ev) {
        float dx = ev.getX(0) - ev.getX(1);
        float dy = ev.getY(0) - ev.getY(1);
        return dist(dx, dy);
    }
}
