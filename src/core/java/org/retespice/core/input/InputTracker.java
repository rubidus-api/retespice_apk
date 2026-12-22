/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Tracks pressed keyboard scancodes and mouse buttons so focus loss or disconnect
 * cleanly releases every held input (prevents stuck Shift/Ctrl/Alt or mouse buttons).
 * Exact port of rs_input_tracker_t in rubraspice/src/core/rs_inputs.c.
 */
public final class InputTracker {

    private static final int[] BUTTON_LIST = {
        SpiceProto.MOUSE_BUTTON_LEFT,
        SpiceProto.MOUSE_BUTTON_MIDDLE,
        SpiceProto.MOUSE_BUTTON_RIGHT,
        SpiceProto.MOUSE_BUTTON_UP,
        SpiceProto.MOUSE_BUTTON_DOWN,
        SpiceProto.MOUSE_BUTTON_SIDE,
        SpiceProto.MOUSE_BUTTON_EXTRA,
    };

    private final long[] normalBits = new long[4];
    private final long[] extBits = new long[4];
    private boolean pauseDown;
    private int mouseButtonsMask;

    public static int buttonToMask(int button) {
        switch (button) {
            case SpiceProto.MOUSE_BUTTON_LEFT: return SpiceProto.MOUSE_BUTTON_MASK_LEFT;
            case SpiceProto.MOUSE_BUTTON_MIDDLE: return SpiceProto.MOUSE_BUTTON_MASK_MIDDLE;
            case SpiceProto.MOUSE_BUTTON_RIGHT: return SpiceProto.MOUSE_BUTTON_MASK_RIGHT;
            case SpiceProto.MOUSE_BUTTON_UP: return SpiceProto.MOUSE_BUTTON_MASK_UP;
            case SpiceProto.MOUSE_BUTTON_DOWN: return SpiceProto.MOUSE_BUTTON_MASK_DOWN;
            case SpiceProto.MOUSE_BUTTON_SIDE: return SpiceProto.MOUSE_BUTTON_MASK_SIDE;
            case SpiceProto.MOUSE_BUTTON_EXTRA: return SpiceProto.MOUSE_BUTTON_MASK_EXTRA;
            default: return 0;
        }
    }

    public synchronized void clear() {
        for (int i = 0; i < 4; i++) {
            normalBits[i] = 0L;
            extBits[i] = 0L;
        }
        pauseDown = false;
        mouseButtonsMask = 0;
    }

    public synchronized void onKey(int makeScancode, boolean down) {
        if (makeScancode == 0 || XtScancode.isMakeOnly(makeScancode)) return;
        if (makeScancode == XtScancode.PAUSE) {
            pauseDown = down;
            return;
        }
        boolean isExt = (makeScancode & 0xFF) == 0xE0;
        int code = isExt ? ((makeScancode >>> 8) & 0xFF) : (makeScancode & 0xFF);
        if (!isExt && (makeScancode & ~0xFF) != 0) return;
        if (isExt && ((makeScancode & ~0xFFFF) != 0 || code == 0)) return;

        long[] arr = isExt ? extBits : normalBits;
        long mask = 1L << (code & 63);
        if (down) {
            arr[code >>> 6] |= mask;
        } else {
            arr[code >>> 6] &= ~mask;
        }
    }

    public synchronized boolean isKeyDown(int makeScancode) {
        if (makeScancode == 0 || XtScancode.isMakeOnly(makeScancode)) return false;
        if (makeScancode == XtScancode.PAUSE) return pauseDown;
        boolean isExt = (makeScancode & 0xFF) == 0xE0;
        int code = isExt ? ((makeScancode >>> 8) & 0xFF) : (makeScancode & 0xFF);
        if (!isExt && (makeScancode & ~0xFF) != 0) return false;
        if (isExt && ((makeScancode & ~0xFFFF) != 0 || code == 0)) return false;
        long[] arr = isExt ? extBits : normalBits;
        return (arr[code >>> 6] & (1L << (code & 63))) != 0L;
    }

    public synchronized void onMouseButton(int button, boolean down) {
        int mask = buttonToMask(button);
        if (mask == 0) return;
        if (down) {
            mouseButtonsMask |= mask;
        } else {
            mouseButtonsMask &= ~mask;
        }
    }

    public synchronized int buttonsMask() {
        return mouseButtonsMask;
    }

    public synchronized int drainButtonsMask() {
        int m = mouseButtonsMask;
        mouseButtonsMask = 0;
        return m;
    }

    public synchronized int[] drainKeys() {
        List<Integer> out = new ArrayList<Integer>();
        for (int word = 0; word < 4; word++) {
            long nb = normalBits[word];
            for (int bit = 0; nb != 0L && bit < 64; bit++) {
                long bm = 1L << bit;
                if ((nb & bm) != 0L) {
                    out.add(Integer.valueOf((word << 6) | bit));
                    normalBits[word] &= ~bm;
                }
            }
            long eb = extBits[word];
            for (int bit = 0; eb != 0L && bit < 64; bit++) {
                long bm = 1L << bit;
                if ((eb & bm) != 0L) {
                    int code = (word << 6) | bit;
                    out.add(Integer.valueOf(0xE0 | (code << 8)));
                    extBits[word] &= ~bm;
                }
            }
        }
        if (pauseDown) {
            out.add(Integer.valueOf(XtScancode.PAUSE));
            pauseDown = false;
        }
        int[] res = new int[out.size()];
        for (int i = 0; i < out.size(); i++) {
            res[i] = out.get(i).intValue();
        }
        return res;
    }

    public IOException releaseAll(SpiceChannel ch) {
        if (ch == null) {
            clear();
            return null;
        }
        int heldBtns = drainButtonsMask();
        int[] heldKeys = drainKeys();
        IOException firstErr = null;
        int curMask = heldBtns;
        for (int i = 0; i < BUTTON_LIST.length; i++) {
            int btn = BUTTON_LIST[i];
            int m = buttonToMask(btn);
            if ((curMask & m) != 0) {
                curMask &= ~m;
                try {
                    InputsState.sendMouseRelease(ch, btn, curMask);
                } catch (IOException ex) {
                    if (firstErr == null) firstErr = ex;
                }
            }
        }
        for (int i = 0; i < heldKeys.length; i++) {
            try {
                InputsState.sendKeyUp(ch, heldKeys[i]);
            } catch (IOException ex) {
                if (firstErr == null) firstErr = ex;
            }
        }
        return firstErr;
    }
}
