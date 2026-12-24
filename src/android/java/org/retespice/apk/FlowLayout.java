/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** Lays children out left to right at their own width and starts a new row when one does not fit. */
final class FlowLayout extends ViewGroup {
    private final int gap;

    FlowLayout(Context ctx, int gapPx) {
        super(ctx);
        this.gap = gapPx;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int max = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec);
        int child = max == Integer.MAX_VALUE ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                : MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST);
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(child, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        int[] size = arrange(max, false);
        setMeasuredDimension(resolveSize(size[0], widthSpec), resolveSize(size[1], heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        arrange(r - l, true);
    }

    private int[] arrange(int max, boolean place) {
        int x = 0, y = 0, rowH = 0, widest = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            int w = c.getMeasuredWidth();
            int h = c.getMeasuredHeight();
            if (x > 0 && x + w > max) {
                x = 0;
                y += rowH + gap;
                rowH = 0;
            }
            if (place) c.layout(x, y, x + w, y + h);
            widest = Math.max(widest, x + w);
            rowH = Math.max(rowH, h);
            x += w + gap;
        }
        return new int[] { widest, y + rowH };
    }
}
