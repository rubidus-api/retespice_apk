/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/**
 * Height of the soft keyboard from the size of a window that it makes smaller, beside a viewer that it
 * leaves alone. When the display turns, the two windows get their new sizes one after the other, in any
 * order; the largest height so far then means nothing. The keyboard changes none of the sizes that tell
 * of a turn.
 */
public final class KeyboardHeight {

    private int viewerW = -1, viewerH = -1, frameW = -1;
    private int maxHeight;

    /** After a change of the screen. */
    public void forget() { maxHeight = 0; }

    /**
     * @param frameW width of the visible display frame, which has frameBottom as its lower edge
     * @param cutoutTop the probe window stays below a cutout, the viewer window does not
     */
    public int measure(int viewerW, int viewerH, int probeH, int frameW, int frameBottom, int cutoutTop) {
        if (viewerW != this.viewerW || viewerH != this.viewerH || frameW != this.frameW) {
            this.viewerW = viewerW;
            this.viewerH = viewerH;
            this.frameW = frameW;
            maxHeight = 0;
        }
        // Not probeH: the probe may still have the height from before the turn.
        maxHeight = Math.max(maxHeight, Math.max(viewerH, frameBottom));
        int covered = Math.max(maxHeight - cutoutTop - probeH, maxHeight - frameBottom);
        return maxHeight > 0 && covered > maxHeight / 6 ? covered : 0;
    }
}
