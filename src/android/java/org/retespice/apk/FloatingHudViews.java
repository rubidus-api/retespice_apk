/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.TypedValue;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.retespice.core.AppPalette;
import org.retespice.core.TapThenDrag;
import org.retespice.core.input.XtScancode;

/**
 * Lightweight document palette HUD views (API 9 safe, flat lines + L-brackets, zero heavy shadows).
 * All controls always accept direct finger touch even when Touchpad Mode is active (D6/D7).
 */
final class FloatingHudViews {

    private FloatingHudViews() {}

    static int withAlpha(int argb, int alpha0to255) {
        return Color.argb(
                Math.max(0, Math.min(255, alpha0to255)),
                Color.red(argb), Color.green(argb), Color.blue(argb));
    }

    /**
     * Draggable edge-snapping 2-cell Floating Box ([≡ | ⌨] horizontal on top/bottom edges,
     * stacked vertical on left/right edges). Always accepts direct finger touch (D6/D7).
     */
    static final class FloatingBoxView extends LinearLayout {
        interface Callback {
            void onMenuTap();
            void onKeyboardTap();
            void onDragMove(int deltaX, int deltaY);
            void onDragEnd();
        }

        private final class CellView extends View {
            private final boolean isKeyboard;

            CellView(Context ctx, boolean isKeyboard) {
                super(ctx);
                this.isKeyboard = isKeyboard;
                setContentDescription(isKeyboard ? "Keyboard" : "Menu");
            }

            @Override
            protected void onDraw(Canvas c) {
                int w = getWidth();
                int h = getHeight();
                if (w <= 0 || h <= 0) return;

                if (isKeyboard && keyboardActive) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(withAlpha(pal.accent, Math.min(255, alpha255 + 70)));
                    c.drawRect(vertical ? inset("left") : 0, vertical ? 0 : inset("top"),
                            w - inset("right"), h - inset("bottom"), paint);
                }

                int fgColor = (isKeyboard && keyboardActive) ? pal.accentFg : pal.fg;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(strokePx);
                paint.setColor(withAlpha(fgColor, Math.min(255, alpha255 + 65)));

                float cx = w * 0.5f;
                float cy = (h + barPx) * 0.5f;
                float span = Math.min(w, h - barPx) - insetPx * 2f;

                if (!isKeyboard) {
                    // Crisp 3-line menu glyph (≡)
                    float halfW = span * 0.28f;
                    float gap = span * 0.20f;
                    c.drawLine(cx - halfW, cy - gap, cx + halfW, cy - gap, paint);
                    c.drawLine(cx - halfW, cy, cx + halfW, cy, paint);
                    c.drawLine(cx - halfW, cy + gap, cx + halfW, cy + gap, paint);
                } else {
                    // Crisp flat keyboard glyph
                    float kw = span * 0.34f;
                    float kh = span * 0.24f;
                    float kl = cx - kw;
                    float kt = cy - kh;
                    float kr = cx + kw;
                    float kb = cy + kh;
                    paint.setStrokeWidth(Math.max(1f, strokePx * 0.85f));
                    c.drawRect(kl, kt, kr, kb, paint);

                    paint.setStyle(Paint.Style.FILL);
                    float innerW = kr - kl;
                    float innerH = kb - kt;
                    float dotSz = Math.max(2f, innerW * 0.11f);
                    float r1 = kt + innerH * 0.28f;
                    float r2 = kt + innerH * 0.54f;
                    for (int i = 0; i < 4; i++) {
                        float x = kl + innerW * (0.14f + i * 0.20f);
                        c.drawRect(x, r1 - dotSz * 0.4f, x + dotSz, r1 + dotSz * 0.4f, paint);
                        c.drawRect(x, r2 - dotSz * 0.4f, x + dotSz, r2 + dotSz * 0.4f, paint);
                    }
                    // Spacebar
                    float sy = kt + innerH * 0.78f;
                    c.drawRect(kl + innerW * 0.24f, sy - dotSz * 0.35f,
                            kr - innerW * 0.24f, sy + dotSz * 0.35f, paint);
                }
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                return handleCellTouch(ev, isKeyboard);
            }
        }

        private AppPalette pal;
        private final Callback cb;
        private final CellView menuCell;
        private final CellView kbCell;
        private final Paint paint = new Paint();
        private final int insetPx;
        private final int bracketLenPx;
        private final int strokePx;
        private final int dragSlopPx;
        private int alpha255 = 140; /* ~55% idle */
        private String edge = "top";
        private int barPx;
        private boolean vertical;
        private boolean keyboardActive;
        private float downRawX, downRawY, lastRawX, lastRawY;
        private boolean dragging;
        private boolean held;

        FloatingBoxView(Context ctx, AppPalette pal, Callback cb) {
            super(ctx);
            this.pal = pal;
            this.cb = cb;
            this.insetPx = UiTheme.dp(ctx, 4);
            this.bracketLenPx = UiTheme.dp(ctx, 6);
            this.strokePx = Math.max(1, UiTheme.dp(ctx, 2));
            this.dragSlopPx = Math.max(8, UiTheme.dp(ctx, 8));
            setWillNotDraw(false);
            setOrientation(LinearLayout.HORIZONTAL);
            setGravity(Gravity.CENTER);

            this.menuCell = new CellView(ctx, false);
            this.kbCell = new CellView(ctx, true);
            addView(menuCell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            addView(kbCell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }

        /** The frame touches the display on the side the box is attached to. */
        private int inset(String side) { return side.equals(edge) ? strokePx / 2 : insetPx; }

        void setEdge(String newEdge) {
            if (newEdge.equals(edge)) return;
            this.edge = newEdge;
            setVertical("left".equals(newEdge) || "right".equals(newEdge));
            invalidate();
            menuCell.invalidate();
            kbCell.invalidate();
        }

        /** Height at the top that a system bar may cover; the glyphs are drawn below it. */
        void setBarPx(int px) {
            if (px == barPx) return;
            this.barPx = px;
            menuCell.invalidate();
            kbCell.invalidate();
        }

        private void setVertical(boolean vert) {
            if (this.vertical == vert) return;
            this.vertical = vert;
            setOrientation(vert ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mp = vert
                    ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            LinearLayout.LayoutParams kp = vert
                    ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            menuCell.setLayoutParams(mp);
            kbCell.setLayoutParams(kp);
            invalidate();
            menuCell.invalidate();
            kbCell.invalidate();
        }

        boolean isHeld() { return held; }

        void setKeyboardActive(boolean active) {
            if (this.keyboardActive == active) return;
            this.keyboardActive = active;
            kbCell.invalidate();
            invalidate();
        }

        void setPalette(AppPalette p) {
            this.pal = p;
            invalidate();
            menuCell.invalidate();
            kbCell.invalidate();
        }

        void setOpacityPercent(int pct) {
            this.alpha255 = Math.round(Math.max(15, Math.min(100, pct)) * 2.55f);
            invalidate();
            menuCell.invalidate();
            kbCell.invalidate();
        }

        private boolean handleCellTouch(MotionEvent ev, boolean isKeyboard) {
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = lastRawX = ev.getRawX();
                    downRawY = lastRawY = ev.getRawY();
                    dragging = false;
                    held = true;
                    setOpacityPercent(95);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float rx = ev.getRawX();
                    float ry = ev.getRawY();
                    if (!dragging && Math.hypot(rx - downRawX, ry - downRawY) > dragSlopPx) {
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
                    held = false;
                    setOpacityPercent(55);
                    if (cb != null) {
                        if (dragging) cb.onDragEnd();
                        else if (isKeyboard) cb.onKeyboardTap();
                        else cb.onMenuTap();
                    }
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    held = false;
                    setOpacityPercent(55);
                    if (dragging) cb.onDragEnd();
                    dragging = false;
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            int l = inset("left");
            int t = inset("top");
            int r = w - inset("right");
            int b = h - inset("bottom");
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(pal.bg2, alpha255));
            c.drawRect(l, t, r, b, paint);
        }

        @Override
        protected void dispatchDraw(Canvas c) {
            super.dispatchDraw(c);
            int w = getWidth();
            int h = getHeight();
            int l = inset("left");
            int t = inset("top");
            int r = w - inset("right");
            int b = h - inset("bottom");

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, strokePx / 2f));
            paint.setColor(withAlpha(pal.lineStrong, alpha255));
            c.drawRect(l, t, r, b, paint);

            // Center divider between Menu and Keyboard cells
            if (vertical) {
                float my = h * 0.5f;
                c.drawLine(l, my, r, my, paint);
            } else {
                float mx = w * 0.5f;
                c.drawLine(mx, t, mx, b, paint);
            }

            // Corner L-brackets framing the 2-cell Floating Box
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
        }
    }

    /** Windows-RDP-style Floating Pan/Scroll Button ([✥]): direct drag pans screen only. */
    static final class PanButtonView extends View {
        interface Callback {
            void onPanDelta(float dx, float dy);
            void onMoveBy(int dx, int dy);
            void onMoveEnd();
        }

        private AppPalette pal;
        private final Callback cb;
        private final Paint paint = new Paint();
        private final int insetPx;
        private final int strokePx;
        private final int slopPx;
        private final TapThenDrag taps = new TapThenDrag();
        private boolean pressed;
        private boolean moving;
        private boolean dragged;
        private float downRawX, downRawY, lastRawX, lastRawY;

        PanButtonView(Context ctx, AppPalette pal, Callback cb) {
            super(ctx);
            this.pal = pal;
            this.cb = cb;
            this.insetPx = UiTheme.dp(ctx, 2);
            this.strokePx = Math.max(1, UiTheme.dp(ctx, 2));
            this.slopPx = Math.max(8, UiTheme.dp(ctx, 8));
            setContentDescription("Pan");
        }

        boolean isHeld() { return pressed; }

        void setPalette(AppPalette p) {
            this.pal = p;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            int a = pressed ? 240 : 155;
            int l = insetPx, t = insetPx, r = w - insetPx, b = h - insetPx;

            boolean move = pressed ? moving : taps.isArmed(SystemClock.uptimeMillis());
            if (move) a = 240;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(move ? pal.accent : pressed ? pal.bg3 : pal.bg2, a));
            c.drawRect(l, t, r, b, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokePx);
            paint.setColor(withAlpha(pressed ? pal.accent : pal.lineStrong, a));
            c.drawRect(l, t, r, b, paint);

            // 4-way arrow crosshair (✥)
            paint.setColor(withAlpha(move ? pal.accentFg : pal.fg, Math.min(255, a + 40)));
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
                    dragged = false;
                    moving = taps.onDown(ev.getEventTime());
                    downRawX = lastRawX = ev.getRawX();
                    downRawY = lastRawY = ev.getRawY();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float rx = ev.getRawX();
                    float ry = ev.getRawY();
                    if (!dragged && Math.hypot(rx - downRawX, ry - downRawY) <= slopPx) return true;
                    dragged = true;
                    if (moving) cb.onMoveBy(Math.round(rx - lastRawX), Math.round(ry - lastRawY));
                    else cb.onPanDelta(lastRawX - rx, lastRawY - ry);
                    lastRawX = rx;
                    lastRawY = ry;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressed = false;
                    if (action == MotionEvent.ACTION_UP) taps.onUp(dragged, ev.getEventTime());
                    else taps.cancel();
                    if (moving && dragged) cb.onMoveEnd();
                    invalidate();
                    postInvalidateDelayed(TapThenDrag.ARMED_MS + 50L);
                    return true;
                default:
                    return true;
            }
        }
    }

    /** Zoom Control HUD bar: [-] 150% [+] [1:1] [Fit] [Done]. */
    static LinearLayout makeZoomHud(
            Context ctx, AppPalette pal,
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
            final Context ctx, final AppPalette pal,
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
        addTapKey(ctx, bar, pal, "\uD55C/\uC601", XtScancode.RALT, session);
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
            Context ctx, LinearLayout bar, AppPalette pal, String label, final int xt,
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
            final Context ctx, LinearLayout bar, final AppPalette pal, String label,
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

    private static Button hudBtn(Context ctx, AppPalette pal, String text, int kind, final Runnable r) {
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
