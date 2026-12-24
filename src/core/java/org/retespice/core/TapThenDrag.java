/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Tells a plain drag from a drag that follows a double tap (R4.6). Both forms count: the second
 * press held and dragged, and a finished double tap with the drag after it.
 */
public final class TapThenDrag {
    /** Longest pause between the first tap and the second press. */
    public static final long TAP_MS = 400L;
    /** After a finished double tap, a drag that starts within this time still moves. */
    public static final long ARMED_MS = 3000L;

    private int taps;
    private long lastUp;

    /** Returns true when a drag of this press moves the control itself. */
    public boolean onDown(long now) {
        if (!isArmed(now) && (taps != 1 || now - lastUp > TAP_MS)) taps = 0;
        return taps > 0;
    }

    public void onUp(boolean dragged, long now) {
        taps = dragged ? 0 : Math.min(2, taps + 1);
        lastUp = now;
    }

    public void cancel() { taps = 0; }

    /** True after a finished double tap, while a drag would move the control. */
    public boolean isArmed(long now) { return taps == 2 && now - lastUp <= ARMED_MS; }
}
