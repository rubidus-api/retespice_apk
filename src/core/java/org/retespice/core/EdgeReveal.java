/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Brings the Floating Box to a mouse pointer resting on the top edge (R4.5).
 * Times are milliseconds from any monotonic clock, lengths are pixels in the viewer window.
 */
public final class EdgeReveal {
    /** Rest time on the edge, so crossing it on the way to a guest control does not call the box. */
    public static final long DWELL_MS = 150L;
    /** Time away from the box before it returns to its saved place. */
    public static final long RETURN_MS = 1500L;

    private final int edgePx;
    private final int nearPx;
    private final int boxW;
    private final int boxH;

    private int viewW;
    private int pointerX;
    private int boxX;
    private boolean revealed;
    private long edgeSince = -1L;
    private long awaySince = -1L;

    public EdgeReveal(int edgePx, int nearPx, int boxW, int boxH) {
        this.edgePx = edgePx;
        this.nearPx = nearPx;
        this.boxW = boxW;
        this.boxH = boxH;
    }

    public boolean isRevealed() { return revealed; }

    public int boxX() { return Math.max(0, Math.min(boxX, viewW - boxW)); }

    /** Feeds one hover position. Call {@link #tick} afterwards. */
    public void onPointer(int x, int y, boolean buttonDown, int viewWidth, long now) {
        viewW = viewWidth;
        pointerX = x;
        boolean overBox = revealed && x >= boxX() && x < boxX() + boxW;
        if (y <= edgePx && !buttonDown && !overBox) {
            if (edgeSince < 0L) edgeSince = now;
        } else {
            edgeSince = -1L;
        }
        boolean near = x >= boxX() - nearPx && x < boxX() + boxW + nearPx && y < boxH + nearPx;
        if (!revealed || near || edgeSince >= 0L) {
            awaySince = -1L;
        } else if (awaySince < 0L) {
            awaySince = now;
        }
    }

    /**
     * The pointer left the window. Within barPx of the top it went onto a system bar shown there,
     * which counts as the edge.
     */
    public void onPointerLeft(int x, int y, int barPx, int viewWidth, long now) {
        onPointer(x, y <= barPx + edgePx ? 0 : y, false, viewWidth, now);
        if (y > barPx + edgePx) edgeSince = -1L;
    }

    /** A button went down: stop waiting on the edge. */
    public void onPress() { edgeSince = -1L; }

    /** Applies whatever is due. Returns true when the box has to be placed again. */
    public boolean tick(long now) {
        if (edgeSince >= 0L && now - edgeSince >= DWELL_MS) {
            edgeSince = -1L;
            revealed = true;
            // The pointer lands in the middle of the first (menu) cell, not on the divider.
            boxX = pointerX - boxW / 4;
            return true;
        }
        if (awaySince >= 0L && now - awaySince >= RETURN_MS) {
            reset();
            return true;
        }
        return false;
    }

    /** Milliseconds until the next {@link #tick} is needed, or -1 when nothing is pending. */
    public long nextTickIn(long now) {
        if (edgeSince >= 0L) return Math.max(0L, edgeSince + DWELL_MS - now);
        if (awaySince >= 0L) return Math.max(0L, awaySince + RETURN_MS - now);
        return -1L;
    }

    public void reset() {
        revealed = false;
        edgeSince = -1L;
        awaySince = -1L;
    }
}
