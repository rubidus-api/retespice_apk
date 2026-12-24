/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

/** Key presses that Android or Samsung DeX acts on before the app in front sees them (R4.7). */
public final class SystemShortcuts {
    private static final int ALT = 0x02;
    private static final int CTRL = 0x1000;
    private static final int META = 0x10000;

    private static final int TAB = 61, SPACE = 62, ESCAPE = 111, FORWARD_DEL = 112;
    private static final int META_LEFT = 117, META_RIGHT = 118, SYSRQ = 120, F4 = 134;

    private SystemShortcuts() {}

    /** True for a key press, in Android key codes and meta state, that belongs to the guest instead. */
    public static boolean isTaken(int keyCode, int metaState) {
        if (keyCode == META_LEFT || keyCode == META_RIGHT || keyCode == SYSRQ) return true;
        if ((metaState & META) != 0) return true;
        boolean alt = (metaState & ALT) != 0;
        boolean ctrl = (metaState & CTRL) != 0;
        switch (keyCode) {
            case TAB: case F4: return alt;
            case ESCAPE: case SPACE: return alt || ctrl;
            case FORWARD_DEL: return alt && ctrl;
            default: return false;
        }
    }
}
