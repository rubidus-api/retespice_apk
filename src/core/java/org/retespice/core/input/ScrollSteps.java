/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

/**
 * Turns wheel movement into whole wheel steps. The first movement counts at once, also a small one;
 * after that the steps add up to the distance, so a fast wheel is not slowed down and a touchpad with
 * many small movements does not flood the guest.
 */
public final class ScrollSteps {

    private static final long PAUSE_MS = 250L;

    private float rest;
    private long lastMs;
    private int direction;

    /** @return steps to send, positive is up */
    public int add(float amount, long nowMs) {
        if (amount == 0f || amount != amount) return 0;
        int dir = amount > 0f ? 1 : -1;
        boolean first = dir != direction || nowMs - lastMs > PAUSE_MS;
        direction = dir;
        lastMs = nowMs;
        if (first) {
            rest = 0f;
            if (Math.abs(amount) < 1f) {
                rest = amount - dir;
                return dir;
            }
        }
        rest += amount;
        int steps = (int) rest;
        // Only the way back to zero after an early first step has the other sign.
        if (steps * dir <= 0) return 0;
        rest -= steps;
        return steps;
    }
}
