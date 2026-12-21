/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.retespice.core.InanisPalette;
import org.retespice.core.input.XtScancode;

/**
 * Lightweight inanis palette HUD views (API 9 safe, flat lines + L-brackets, zero heavy shadows).
 * All controls always accept direct finger touch even when Touchpad Mode is active (D6/D7).
 */
final class FloatingHudViews {

    private FloatingHudViews() {}

    static int withAlpha(int argb, int alpha0to255) {
        return Color.argb(
                Math.max(0, Math.min(255, alpha0to255)),
                Color.red(argb), Color.green(argb), Color.blue(argb));
    }

    /** Draggable edge-snapping Floating Box ([≡]) with 40x40dp visual inside 48x48dp hit box. */
    static final class FloatingBoxView extends View {
        interface Callback {
            void onTap();
            void onDragMove(int deltaX, int deltaY);
            void onDragEnd();
        }

        private InanisPalette pal;
        private final Callback cb;
        private final Paint paint = new Paint();
        private final int insetPx;
        private final int bracketLenPx;
        private final int strokePx;
        private int alpha255 = 140; /* ~55% idle */
        private float downRawX, downRawY, lastRawX, lastRawY;
        private boolean dragging;

        FloatingBoxView(Context ctx, InanisPalette pal, Callback cb) {
            super(ctx);
            this.pal = pal;
            this.cb = cb;
            this.insetPx = UiTheme.dp(ctx, 4);
            this.bracketLenPx = UiTheme.dp(ctx, 6);
            this.strokePx = Math.max(1, UiTheme.dp(ctx, 2));
            setContentDescription("Menu");
        }

        void setPalette(InanisPalette p) {
            this.pal = p;
            invalidate();
        }

        void setOpacityPercent(int pct) {
            this.alpha255 = Math.round(Math.max(15, Math.min(100, pct)) * 2.55f);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            int l = insetPx;
            int t = insetPx;
            int r = w - insetPx;
            int b = h - insetPx;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(pal.bg2, alpha255));
            c.drawRect(l, t, r, b, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1, strokePx / 2f));
            paint.setColor(withAlpha(pal.lineStrong, alpha255));
            c.drawRect(l, t, r, b, paint);

            // Corner L-brackets
            paint.setStrokeWidth(strokePx);
            paint.setColor(withAlpha(pal.accent, Math.min(255, alpha255 + 45)));
            int bl = bracketLenPx;
            c.drawLine(l, t, l + bl, t, paint);
            c.drawLine(l, t, l, t + bl, paint);
            c.drawLine(r, t, r - bl, t, paint);
            c.drawLine(r, t, r, t + bl, paint);
            c.drawLine(l, b, l + bl, b, paint);
            c.drawLine(l, b, l, b - bl, paint);
            c.drawLine(r, b, r - bl, b, paint);
            c.drawLine(r, b, r, b - bl, paint);

            // Crisp 3-line menu glyph (≡)
            paint.setColor(withAlpha(pal.fg, Math.min(255, alpha255 + 60)));
            float gx1 = l + (r - l) * 0.28f;
            float gx2 = r - (r - l) * 0.28f;
            float cy = (t + b) * 0.5f;
            float gap = (b - t) * 0.18f;
            c.drawLine(gx1, cy - gap, gx2, cy - gap, paint);
            c.drawLine(gx1, cy, gx2, cy, paint);
            c.drawLine(gx1, cy + gap, gx2, cy + gap, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = lastRawX = ev.getRawX();
                    downRawY = lastRawY = ev.getRawY();
                    dragging = false;
                    setOpacityPercent(95);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float rx = ev.getRawX();
                    float ry = ev.getRawY();
                    if (!dragging && Math.hypot(rx - downRawX, ry - downRawY) > 10.0) {
                        dragging = true;
                    }
                    if (dragging && cb != null) {
                        cb.onDragMove(Math.round(rx - lastRawX), Math.round(ry - lastRawY));
                    }
                    lastRawX = rx;
                    lastRawY = ry;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    setOpacityPercent(55);
                    if (cb != null) {
                        if (dragging) cb.onDragEnd();
                        else cb.onTap();
                    }
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    setOpacityPercent(55);
                    dragging = false;
                    return true;
                default:
                    return true;
            }
        }
    }

    /** Windows-RDP-style Floating Pan/Scroll Button ([✥]): direct drag pans screen only. */
    static final class PanButtonView extends View {
        interface Callback {
            void onPanDelta(float dx, float dy);
        }

        private InanisPalette pal;
        private final Callback cb;
        private final Paint paint = new Paint();
        private final int insetPx;
        private final int strokePx;
        private boolean pressed;
        private float lastRawX, lastRawY;

        PanButtonView(Context ctx, InanisPalette pal, Callback cb) {
            super(ctx);
            this.pal = pal;
            this.cb = cb;
            this.insetPx = UiTheme.dp(ctx, 2);
            this.strokePx = Math.max(1, UiTheme.dp(ctx, 2));
            setContentDescription("Pan");
        }

        void setPalette(InanisPalette p) {
            this.pal = p;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            int a = pressed ? 240 : 155;
            int l = insetPx, t = insetPx, r = w - insetPx, b = h - insetPx;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(pressed ? pal.bg3 : pal.bg2, a));
            c.drawRect(l, t, r, b, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokePx);
            paint.setColor(withAlpha(pressed ? pal.accent : pal.lineStrong, a));
            c.drawRect(l, t, r, b, paint);

            // 4-way arrow crosshair (✥)
            paint.setColor(withAlpha(pal.fg, Math.min(255, a + 40)));
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float arm = Math.min(w, h) * 0.28f;
            float tip = arm * 0.35f;
            c.drawLine(cx - arm, cy, cx + arm, cy, paint);
            c.drawLine(cx, cy - arm, cx, cy + arm, paint);
            // Arrowheads
            c.drawLine(cx, cy - arm, cx - tip, cy - arm + tip, paint);
            c.drawLine(cx, cy - arm, cx + tip, cy - arm + tip, paint);
            c.drawLine(cx, cy + arm, cx - tip, cy + arm - tip, paint);
            c.drawLine(cx, cy + arm, cx + tip, cy + arm - tip, paint);
            c.drawLine(cx - arm, cy, cx - arm + tip, cy - tip, paint);
            c.drawLine(cx - arm, cy, cx - arm + tip, cy + tip, paint);
            c.drawLine(cx + arm, cy, cx + arm - tip, cy - tip, paint);
            c.drawLine(cx + arm, cy, cx + arm - tip, cy + tip, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    pressed = true;
                    lastRawX = ev.getRawX();
                    lastRawY = ev.getRawY();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float rx = ev.getRawX();
                    float ry = ev.getRawY();
                    if (cb != null) cb.onPanDelta(lastRawX - rx, lastRawY - ry);
                    lastRawX = rx;
                    lastRawY = ry;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressed = false;
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }
    }

    /** Zoom Control HUD bar: [-] 150% [+] [1:1] [Fit] [Done]. */
    static LinearLayout makeZoomHud(
            Context ctx, InanisPalette pal,
            final Runnable onMinus, final Runnable onPlus,
            final Runnable onOneToOne, final Runnable onFit, final Runnable onDone,
            TextView[] outPctLabel) {
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int p = UiTheme.dp(ctx, 6);
        bar.setPadding(p, p, p, p);
        UiTheme.setBg(bar, UiTheme.boxDrawable(ctx, withAlpha(pal.bg2, 235), pal.lineStrong, 1));

        Button bMinus = hudBtn(ctx, pal, "-", 0, onMinus);
        TextView pct = UiTheme.makeLabel(ctx, pal, "100%", false, 13, true);
        pct.setGravity(Gravity.CENTER);
        pct.setMinWidth(UiTheme.dp(ctx, 50));
        if (outPctLabel != null && outPctLabel.length > 0) outPctLabel[0] = pct;
        Button bPlus = hudBtn(ctx, pal, "+", 0, onPlus);
        Button b11 = hudBtn(ctx, pal, ctx.getString(R.string.scale_one_to_one), 0, onOneToOne);
        Button bFit = hudBtn(ctx, pal, ctx.getString(R.string.scale_fit), 0, onFit);
        Button bDone = hudBtn(ctx, pal, ctx.getString(R.string.zoom_done), 1, onDone);

        bar.addView(bMinus);
        bar.addView(pct);
        bar.addView(bPlus);
        bar.addView(gap(ctx, 4));
        bar.addView(b11);
        bar.addView(gap(ctx, 4));
        bar.addView(bFit);
        bar.addView(gap(ctx, 4));
        bar.addView(bDone);
        return bar;
    }

    /** Optional compact Quick Keys strip (Esc / Tab / Ctrl / Alt / Win / Arrows / Keyboard). */
    static LinearLayout makeQuickKeysBar(
            final Context ctx, final InanisPalette pal,
            final SpiceSession session, final Runnable onToggleKeyboard) {
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int p = UiTheme.dp(ctx, 4);
        bar.setPadding(p, p, p, p);
        UiTheme.setBg(bar, UiTheme.boxDrawable(ctx, withAlpha(pal.bg2, 235), pal.line, 1));

        final boolean[] sticky = new boolean[3]; // ctrl, alt, win
        addTapKey(ctx, bar, pal, "Esc", XtScancode.ESC, session);
        addTapKey(ctx, bar, pal, "Tab", XtScancode.TAB, session);
        addStickyKey(ctx, bar, pal, "Ctrl", XtScancode.LCTRL, sticky, 0, session);
        addStickyKey(ctx, bar, pal, "Alt", XtScancode.LALT, sticky, 1, session);
        addStickyKey(ctx, bar, pal, "Win", XtScancode.LWIN, sticky, 2, session);
        addTapKey(ctx, bar, pal, "\u2190", XtScancode.LEFT, session);
        addTapKey(ctx, bar, pal, "\u2191", XtScancode.UP, session);
        addTapKey(ctx, bar, pal, "\u2193", XtScancode.DOWN, session);
        addTapKey(ctx, bar, pal, "\u2192", XtScancode.RIGHT, session);

        Button kb = hudBtn(ctx, pal, "KB", 1, onToggleKeyboard);
        bar.addView(kb);
        return bar;
    }

    private static void addTapKey(
            Context ctx, LinearLayout bar, InanisPalette pal, String label, final int xt,
            final SpiceSession session) {
        Button b = hudBtn(ctx, pal, label, 0, new Runnable() {
            @Override public void run() {
                if (session != null) session.sendKeyTap(xt);
            }
        });
        bar.addView(b);
        bar.addView(gap(ctx, 4));
    }

    private static void addStickyKey(
            final Context ctx, LinearLayout bar, final InanisPalette pal, String label,
            final int xt, final boolean[] state, final int idx, final SpiceSession session) {
        final Button b = UiTheme.makeButton(ctx, pal, label, 0);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(UiTheme.dp(ctx, 8), 0, UiTheme.dp(ctx, 8), 0);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                state[idx] = !state[idx];
                if (session != null) session.sendKey(xt, state[idx]);
                if (state[idx]) {
                    b.setTextColor(pal.accentFg);
                    UiTheme.setBg(b, UiTheme.boxDrawable(ctx, pal.accent, pal.accent, 1));
                } else {
                    b.setTextColor(pal.fg);
                    UiTheme.setBg(b, UiTheme.boxDrawable(ctx, pal.bg, pal.lineStrong, 1));
                }
            }
        });
        bar.addView(b);
        bar.addView(gap(ctx, 4));
    }

    private static Button hudBtn(Context ctx, InanisPalette pal, String text, int kind, final Runnable r) {
        Button b = UiTheme.makeButton(ctx, pal, text, kind);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(UiTheme.dp(ctx, 8), 0, UiTheme.dp(ctx, 8), 0);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (r != null) r.run();
            }
        });
        return b;
    }

    private static View gap(Context ctx, int dp) {
        View v = new View(ctx);
        v.setLayoutParams(new ViewGroup.LayoutParams(UiTheme.dp(ctx, dp), 1));
        return v;
    }
}
