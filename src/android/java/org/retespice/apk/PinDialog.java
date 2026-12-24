/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;

import org.retespice.core.AppPalette;
import org.retespice.core.vault.VaultPolicy;

/**
 * Asks for a PIN on its own keypad, so no soft keyboard, autofill or clipboard sees it.
 * Digits live in one array that is cleared when the dialog closes for any reason.
 */
final class PinDialog {
    interface Listener {
        /** Gets its own copy and must clear it. */
        void onPin(char[] pin);
        /** Closed without a PIN; not called after onPin or the neutral button. */
        void onCancel();
    }

    private final Activity act;
    private final char[] digits = new char[VaultPolicy.MAX_PIN];
    private int count;
    private boolean answered;
    private TextView shown;
    private TextView error;
    private AlertDialog dialog;

    private PinDialog(Activity act) { this.act = act; }

    static AlertDialog show(Activity act, AppPalette pal, String title, String message, String problem,
                            String okLabel, String neutralLabel, final Runnable neutral, View extra,
                            final Listener listener) {
        final PinDialog d = new PinDialog(act);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(pal.bg);
        int pad = UiTheme.dp(act, 12);
        box.setPadding(pad, pad, pad, pad);
        if (message != null) box.addView(UiTheme.makeLabel(act, pal, message, false, 13, false), d.row());
        d.error = UiTheme.makeLabel(act, pal, problem == null ? "" : problem, false, 13, false);
        d.error.setTextColor(pal.danger);
        d.error.setVisibility(problem == null ? View.GONE : View.VISIBLE);
        box.addView(d.error, d.row());
        d.shown = UiTheme.makeLabel(act, pal, "", false, 18, true);
        d.shown.setGravity(Gravity.CENTER);
        d.shown.setSingleLine(true);
        d.shown.setMinHeight(UiTheme.dp(act, 32));
        box.addView(d.shown, d.row());
        String[] keys = { "1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "\u232B" };
        LinearLayout line = null;
        for (int i = 0; i < keys.length; i++) {
            if (i % 3 == 0) {
                line = new LinearLayout(act);
                box.addView(line, d.row());
            }
            final String k = keys[i];
            Button b = UiTheme.makeButton(act, pal, k, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiTheme.dp(act, 46), 1f);
            lp.setMargins(UiTheme.dp(act, 2), 0, UiTheme.dp(act, 2), 0);
            if (k.length() == 0) {
                b.setVisibility(View.INVISIBLE);
            } else if (k.charAt(0) >= '0' && k.charAt(0) <= '9') {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { d.type(k.charAt(0)); }
                });
            } else {
                b.setContentDescription(act.getString(R.string.desc_pin_backspace));
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { d.erase(); }
                });
            }
            line.addView(b, lp);
        }
        if (extra != null) box.addView(extra, d.row());
        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(pal.bg);
        sv.addView(box);

        AlertDialog.Builder ab = new AlertDialog.Builder(act)
                .setTitle(title)
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(okLabel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface di, int w) {
                        char[] pin = new char[d.count];
                        System.arraycopy(d.digits, 0, pin, 0, d.count);
                        d.answered = true;
                        listener.onPin(pin);
                    }
                });
        if (neutralLabel != null) {
            ab.setNeutralButton(neutralLabel, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface di, int w) {
                    d.answered = true;
                    neutral.run();
                }
            });
        }
        d.dialog = ab.create();
        d.dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface di) {
                Arrays.fill(d.digits, '\0');
                d.count = 0;
                d.shown.setText("");
                if (!d.answered) {
                    d.answered = true;
                    listener.onCancel();
                }
            }
        });
        d.dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override public boolean onKey(DialogInterface di, int code, KeyEvent ev) {
                int digit = code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9 ? code - KeyEvent.KEYCODE_0
                        : code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9
                                ? code - KeyEvent.KEYCODE_NUMPAD_0 : -1;
                if (digit < 0 && code != KeyEvent.KEYCODE_DEL) return false;
                if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                    if (digit >= 0) d.type((char) ('0' + digit)); else d.erase();
                }
                return true;
            }
        });
        d.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        d.dialog.show();
        d.refresh();
        return d.dialog;
    }

    private LinearLayout.LayoutParams row() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = UiTheme.dp(act, 4);
        return lp;
    }

    private void type(char c) {
        if (count == VaultPolicy.MAX_PIN) {
            // Cutting it off here would silently register a different PIN.
            Arrays.fill(digits, '\0');
            count = 0;
            error.setText(R.string.pin_too_long);
            error.setVisibility(View.VISIBLE);
        } else {
            digits[count++] = c;
        }
        refresh();
    }

    private void erase() {
        if (count > 0) digits[--count] = '\0';
        refresh();
    }

    private void refresh() {
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < count; i++) dots.append('\u2022');
        shown.setText(dots.toString());
        shown.setContentDescription(act.getString(R.string.desc_pin_digits_fmt, count));
        Button ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (ok != null) ok.setEnabled(count >= VaultPolicy.MIN_PIN);
    }
}
