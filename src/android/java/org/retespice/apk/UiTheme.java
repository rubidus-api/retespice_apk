/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.retespice.core.InanisPalette;

/**
 * Lightweight inanis palette widget helpers (API 9 safe, uses setBackgroundDrawable).
 * Crisp flat borders, >= 40dp visible height, >= 44dp hit target, zero heavy shadows.
 */
final class UiTheme {

    private UiTheme() {}

    static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    @SuppressWarnings("deprecation")
    static void setBg(View view, android.graphics.drawable.Drawable drawable) {
        view.setBackgroundDrawable(drawable);
    }

    static GradientDrawable boxDrawable(Context ctx, int fillColor, int borderColor, int borderDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        if (borderDp > 0) {
            gd.setStroke(Math.max(1, dp(ctx, borderDp)), borderColor);
        }
        return gd;
    }

    static StateListDrawable buttonBg(Context ctx, int normalFill, int pressedFill, int borderColor) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[] { android.R.attr.state_pressed },
                boxDrawable(ctx, pressedFill, borderColor, 1));
        sld.addState(new int[] {},
                boxDrawable(ctx, normalFill, borderColor, 1));
        return sld;
    }

    static Button makeButton(Context ctx, InanisPalette pal, String text, int kind) {
        // kind: 0=normal, 1=accent(primary), 2=danger
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setSingleLine(true);
        b.setMinHeight(dp(ctx, 40));
        b.setMinimumHeight(dp(ctx, 40));
        b.setMinWidth(dp(ctx, 44));
        b.setMinimumWidth(dp(ctx, 44));
        b.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        b.setGravity(Gravity.CENTER);
        if (kind == 1) {
            b.setTextColor(pal.accentFg);
            setBg(b, buttonBg(ctx, pal.accent, pal.bg3, pal.accent));
        } else if (kind == 2) {
            b.setTextColor(pal.danger);
            setBg(b, buttonBg(ctx, pal.bg, pal.bg3, pal.danger));
        } else {
            b.setTextColor(pal.fg);
            setBg(b, buttonBg(ctx, pal.bg, pal.bg3, pal.lineStrong));
        }
        return b;
    }

    static EditText makeEdit(Context ctx, InanisPalette pal, String hint, String value) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        if (value != null) e.setText(value);
        e.setTextColor(pal.fg);
        e.setHintTextColor(pal.muted);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setSingleLine(true);
        e.setMinHeight(dp(ctx, 40));
        e.setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6));
        setBg(e, boxDrawable(ctx, pal.bg, pal.lineStrong, 1));
        return e;
    }

    static TextView makeLabel(Context ctx, InanisPalette pal, String text, boolean muted, int sp, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(muted ? pal.muted : pal.fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) tv.getPaint().setFakeBoldText(true);
        return tv;
    }

    static LinearLayout makeCard(Context ctx, InanisPalette pal) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(ctx, 10);
        card.setPadding(p, p, p, p);
        setBg(card, boxDrawable(ctx, pal.bg2, pal.line, 1));
        return card;
    }
}
