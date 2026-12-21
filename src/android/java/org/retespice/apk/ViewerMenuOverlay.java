/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.retespice.core.InanisPalette;
import org.retespice.core.config.GlobalSettings;

/**
 * Full-screen inanis-themed menu overlay:
 * 1-column portrait scroll / 2-3 column dashboard on tablets and Samsung DeX.
 * Swallows every touch event while visible so taps never leak to the guest.
 */
final class ViewerMenuOverlay extends FrameLayout {

    interface Actions {
        void onClose();
        void onToggleKeyboard();
        void onToggleInputMode();
        void onEnterZoomMode();
        void onCyclePanButton();
        void onToggleQuickKeys();
        void onCtrlAltDel();
        void onRedrawGuest();
        void onCycleClipboardMode();
        void onPasteHostClipboard();
        void onUploadFile();
        void onSetScaleMode(String mode);
        void onSwitchMonitor();
        void onOpenMarginsTuner();
        void onShowInfo();
        void onShowLog();
        void onToggleAudioMute();
        void onShowHelp();
        void onResetFloatingBox();
        void onDisconnect();
    }

    ViewerMenuOverlay(
            Activity act,
            InanisPalette pal,
            SpiceSession session,
            String formFactor,
            boolean quickKeysVisible,
            int activeHead,
            int headCount,
            final Actions actions) {
        super(act);
        setBackgroundColor(FloatingHudViews.withAlpha(pal.bg, 244));
        setClickable(true);
        setFocusable(true);

        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        float wDp = dm.density > 0 ? dm.widthPixels / dm.density : dm.widthPixels;
        boolean wide = wDp >= 720f;
        int pad = UiTheme.dp(act, 14);
        int gap = UiTheme.dp(act, 8);

        LinearLayout outer = new LinearLayout(act);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(pad, pad, pad, pad);

        // Header
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleBox = new LinearLayout(act);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.addView(UiTheme.makeLabel(act, pal, session.profile.name, false, 18, true));
        titleBox.addView(UiTheme.makeLabel(act, pal,
                session.shortSummaryLine() + " · " + formFactor, true, 12, false));
        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button btnClose = UiTheme.makeButton(act, pal, "\u2715", 0);
        btnClose.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onClose(); }
        });
        header.addView(btnClose);
        outer.addView(header, matchWrap(0, gap));

        View div = new View(act);
        div.setBackgroundColor(pal.line);
        outer.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiTheme.dp(act, 1))));

        // Section 1: Quick Actions
        LinearLayout secQuick = UiTheme.makeCard(act, pal);
        secQuick.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.menu_section_quick), false, 14, true),
                matchWrap(0, UiTheme.dp(act, 6)));
        boolean isPad = "touchpad".equals(session.settings.inputMode);
        addBtnPair(act, pal, secQuick,
                act.getString(R.string.menu_keyboard), 1, new Runnable() { @Override public void run() { actions.onToggleKeyboard(); } },
                act.getString(isPad ? R.string.menu_input_touchpad : R.string.menu_input_direct), 0,
                new Runnable() { @Override public void run() { actions.onToggleInputMode(); } });
        addBtnPair(act, pal, secQuick,
                act.getString(R.string.menu_zoom_control), 0, new Runnable() { @Override public void run() { actions.onEnterZoomMode(); } },
                act.getString(R.string.menu_redraw), 0, new Runnable() { @Override public void run() { actions.onRedrawGuest(); } });
        addBtnPair(act, pal, secQuick,
                act.getString(R.string.menu_cad), 0, new Runnable() { @Override public void run() { actions.onCtrlAltDel(); } },
                act.getString(R.string.menu_pan_btn_fmt, session.settings.panButtonVisible), 0,
                new Runnable() { @Override public void run() { actions.onCyclePanButton(); } });
        Button bQuickKeys = UiTheme.makeButton(act, pal,
                act.getString(R.string.menu_quick_keys_fmt,
                        act.getString(quickKeysVisible ? R.string.menu_on : R.string.menu_off)), 0);
        bQuickKeys.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onToggleQuickKeys(); }
        });
        secQuick.addView(bQuickKeys, matchWrap(UiTheme.dp(act, 4), UiTheme.dp(act, 4)));
        Button bClipMode = UiTheme.makeButton(act, pal,
                act.getString(R.string.menu_clipboard_fmt, session.settings.clipboardMode), 0);
        bClipMode.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onCycleClipboardMode(); }
        });
        secQuick.addView(bClipMode, matchWrap(0, UiTheme.dp(act, 4)));
        addBtnPair(act, pal, secQuick,
                act.getString(R.string.menu_paste_guest), 0, new Runnable() { @Override public void run() { actions.onPasteHostClipboard(); } },
                act.getString(R.string.menu_upload_file), 0, new Runnable() { @Override public void run() { actions.onUploadFile(); } });

        // Section 2: Display & Scale
        LinearLayout secDisp = UiTheme.makeCard(act, pal);
        secDisp.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.menu_section_display), false, 14, true),
                matchWrap(0, UiTheme.dp(act, 6)));
        LinearLayout scaleRow = new LinearLayout(act);
        scaleRow.setOrientation(LinearLayout.HORIZONTAL);
        addScaleBtn(act, pal, scaleRow, session, "fit", R.string.scale_fit, actions);
        addScaleBtn(act, pal, scaleRow, session, "1:1", R.string.scale_one_to_one, actions);
        addScaleBtn(act, pal, scaleRow, session, "stretch", R.string.scale_stretch, actions);
        addScaleBtn(act, pal, scaleRow, session, "integer", R.string.scale_integer, actions);
        addScaleBtn(act, pal, scaleRow, session, "auto_resize", R.string.scale_auto, actions);
        secDisp.addView(scaleRow, matchWrap(0, UiTheme.dp(act, 6)));

        if (headCount > 1) {
            Button bMon = UiTheme.makeButton(act, pal,
                    act.getString(R.string.viewer_menu_monitor_fmt, activeHead + 1, headCount), 0);
            bMon.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { actions.onSwitchMonitor(); }
            });
            secDisp.addView(bMon, matchWrap(0, UiTheme.dp(act, 4)));
        }
        Button bMargins = UiTheme.makeButton(act, pal, act.getString(R.string.menu_display_margins), 0);
        bMargins.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onOpenMarginsTuner(); }
        });
        secDisp.addView(bMargins, matchWrap(0, 0));

        // Section 3: Diagnostics & Session
        LinearLayout secDiag = UiTheme.makeCard(act, pal);
        secDiag.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.menu_section_diag), false, 14, true),
                matchWrap(0, UiTheme.dp(act, 6)));
        addBtnPair(act, pal, secDiag,
                act.getString(R.string.viewer_menu_info), 0, new Runnable() { @Override public void run() { actions.onShowInfo(); } },
                act.getString(R.string.viewer_menu_log), 0, new Runnable() { @Override public void run() { actions.onShowLog(); } });
        String audioLbl = !session.hasAudioPlayback()
                ? act.getString(R.string.menu_audio_off)
                : act.getString(session.isAudioMuted() ? R.string.menu_audio_muted : R.string.menu_audio_on);
        addBtnPair(act, pal, secDiag,
                audioLbl, 0, new Runnable() { @Override public void run() { actions.onToggleAudioMute(); } },
                act.getString(R.string.menu_guest_help), 0, new Runnable() { @Override public void run() { actions.onShowHelp(); } });
        Button bResetFab = UiTheme.makeButton(act, pal, act.getString(R.string.menu_reset_fab), 0);
        bResetFab.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onResetFloatingBox(); }
        });
        secDiag.addView(bResetFab, matchWrap(0, UiTheme.dp(act, 8)));

        Button bDisc = UiTheme.makeButton(act, pal, act.getString(R.string.viewer_menu_disconnect), 2);
        bDisc.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onDisconnect(); }
        });
        secDiag.addView(bDisc, matchWrap(0, 0));

        if (wide) {
            LinearLayout cols = new LinearLayout(act);
            cols.setOrientation(LinearLayout.HORIZONTAL);
            cols.addView(secQuick, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cols.addView(spacer(act, gap), new LinearLayout.LayoutParams(gap, 1));
            cols.addView(secDisp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cols.addView(spacer(act, gap), new LinearLayout.LayoutParams(gap, 1));
            cols.addView(secDiag, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            outer.addView(cols, matchWrap(gap, 0));
        } else {
            outer.addView(secQuick, matchWrap(gap, gap));
            outer.addView(secDisp, matchWrap(0, gap));
            outer.addView(secDiag, matchWrap(0, 0));
        }

        ScrollView sv = new ScrollView(act);
        sv.addView(outer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return true; // swallow all touches while overlay is open
    }

    private static void addScaleBtn(
            Activity act, InanisPalette pal, LinearLayout row, SpiceSession session,
            final String mode, int labelRes, final Actions actions) {
        boolean active = mode.equals(session.settings.scaleMode);
        Button b = UiTheme.makeButton(act, pal, act.getString(labelRes), active ? 1 : 0);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(UiTheme.dp(act, 6), 0, UiTheme.dp(act, 6), 0);
        b.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onSetScaleMode(mode); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = UiTheme.dp(act, 3);
        row.addView(b, lp);
    }

    private static void addBtnPair(
            Activity act, InanisPalette pal, LinearLayout parent,
            String l1, int k1, final Runnable r1,
            String l2, int k2, final Runnable r2) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button b1 = UiTheme.makeButton(act, pal, l1, k1);
        b1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b1.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { r1.run(); }
        });
        Button b2 = UiTheme.makeButton(act, pal, l2, k2);
        b2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b2.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { r2.run(); }
        });
        row.addView(b1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(spacer(act, UiTheme.dp(act, 4)), new LinearLayout.LayoutParams(UiTheme.dp(act, 4), 1));
        row.addView(b2, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row, matchWrap(0, UiTheme.dp(act, 4)));
    }

    private static View spacer(Activity act, int px) {
        return new View(act);
    }

    private static LinearLayout.LayoutParams matchWrap(int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        lp.bottomMargin = bottom;
        return lp;
    }

    /** Shared Guest Setup Help (?) dialog callable from ConnectionsActivity and ViewerActivity. */
    static void showGuestSetupHelpDialog(Activity act, InanisPalette pal) {
        TextView tv = UiTheme.makeLabel(act, pal, act.getString(R.string.guest_help_body), false, 13, false);
        tv.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(act, 14);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(pal.bg);
        sv.addView(tv);
        new AlertDialog.Builder(act)
                .setTitle(R.string.dlg_guest_help_title)
                .setView(sv)
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    /** Independent D8 bar-guard tuner dialog with presets and live preview callback. */
    static void showMarginsTunerDialog(
            final Activity act,
            final InanisPalette pal,
            final String formFactor,
            final GlobalSettings.FormFactorLayout fl,
            final Runnable onPreviewChanged,
            final Runnable onApplyAndSave) {
        final int[] vals = new int[] { fl.guardTop, fl.guardBottom, fl.guardLeft, fl.guardRight };
        final boolean[] autoOn = new boolean[] { fl.autoInsets };
        final boolean[] immOn = new boolean[] { fl.immersive };

        LinearLayout form = new LinearLayout(act);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(act, 12);
        form.setPadding(p, p, p, p);

        final CheckBox chkAuto = new CheckBox(act);
        chkAuto.setText(R.string.margins_auto_insets);
        chkAuto.setTextColor(pal.fg);
        chkAuto.setChecked(autoOn[0]);
        final CheckBox chkImm = new CheckBox(act);
        chkImm.setText(R.string.margins_immersive);
        chkImm.setTextColor(pal.fg);
        chkImm.setChecked(immOn[0]);
        form.addView(chkAuto);
        form.addView(chkImm, matchWrap(0, UiTheme.dp(act, 6)));

        final TextView[] lbls = new TextView[4];
        final Runnable refreshLabels = new Runnable() {
            @Override public void run() {
                lbls[0].setText(act.getString(R.string.margins_top_fmt, vals[0]));
                lbls[1].setText(act.getString(R.string.margins_bottom_fmt, vals[1]));
                lbls[2].setText(act.getString(R.string.margins_left_fmt, vals[2]));
                lbls[3].setText(act.getString(R.string.margins_right_fmt, vals[3]));
                fl.autoInsets = chkAuto.isChecked();
                fl.immersive = chkImm.isChecked();
                fl.guardTop = vals[0];
                fl.guardBottom = vals[1];
                fl.guardLeft = vals[2];
                fl.guardRight = vals[3];
                if (onPreviewChanged != null) onPreviewChanged.run();
            }
        };

        LinearLayout presets = new LinearLayout(act);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        addPreset(act, pal, presets, R.string.margins_preset_dex, 40, 52, vals, refreshLabels);
        addPreset(act, pal, presets, R.string.margins_preset_bottom, 0, 56, vals, refreshLabels);
        addPreset(act, pal, presets, R.string.margins_preset_compact, 28, 44, vals, refreshLabels);
        addPreset(act, pal, presets, R.string.margins_preset_none, 0, 0, vals, refreshLabels);
        form.addView(presets, matchWrap(0, UiTheme.dp(act, 8)));

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            lbls[i] = UiTheme.makeLabel(act, pal, "", false, 13, false);
            row.addView(lbls[i], new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            addStepper(act, pal, row, "-8", idx, -8, vals, refreshLabels);
            addStepper(act, pal, row, "-4", idx, -4, vals, refreshLabels);
            addStepper(act, pal, row, "+4", idx, 4, vals, refreshLabels);
            addStepper(act, pal, row, "+8", idx, 8, vals, refreshLabels);
            form.addView(row, matchWrap(0, UiTheme.dp(act, 4)));
        }
        chkAuto.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { refreshLabels.run(); } });
        chkImm.setOnClickListener(new OnClickListener() { @Override public void onClick(View v) { refreshLabels.run(); } });
        refreshLabels.run();

        final int origT = vals[0], origB = vals[1], origL = vals[2], origR = vals[3];
        final boolean origAuto = autoOn[0], origImm = immOn[0];

        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(pal.bg);
        sv.addView(form);

        new AlertDialog.Builder(act)
                .setTitle(act.getString(R.string.dlg_margins_title_fmt, formFactor))
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        fl.autoInsets = origAuto;
                        fl.immersive = origImm;
                        fl.guardTop = origT;
                        fl.guardBottom = origB;
                        fl.guardLeft = origL;
                        fl.guardRight = origR;
                        if (onPreviewChanged != null) onPreviewChanged.run();
                    }
                })
                .setPositiveButton(R.string.margins_apply, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        fl.autoInsets = chkAuto.isChecked();
                        fl.immersive = chkImm.isChecked();
                        fl.guardTop = vals[0];
                        fl.guardBottom = vals[1];
                        fl.guardLeft = vals[2];
                        fl.guardRight = vals[3];
                        if (onApplyAndSave != null) onApplyAndSave.run();
                    }
                })
                .show();
    }

    private static void addPreset(
            Activity act, InanisPalette pal, LinearLayout row, int labelRes,
            final int top, final int bot, final int[] vals, final Runnable refresh) {
        Button b = UiTheme.makeButton(act, pal, act.getString(labelRes), 0);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setPadding(UiTheme.dp(act, 4), 0, UiTheme.dp(act, 4), 0);
        b.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                vals[0] = top;
                vals[1] = bot;
                vals[2] = 0;
                vals[3] = 0;
                refresh.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = UiTheme.dp(act, 3);
        row.addView(b, lp);
    }

    private static void addStepper(
            Activity act, InanisPalette pal, LinearLayout row, String txt,
            final int idx, final int delta, final int[] vals, final Runnable refresh) {
        Button b = UiTheme.makeButton(act, pal, txt, 0);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setMinWidth(UiTheme.dp(act, 36));
        b.setMinimumWidth(UiTheme.dp(act, 36));
        b.setPadding(UiTheme.dp(act, 4), 0, UiTheme.dp(act, 4), 0);
        b.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                vals[idx] = Math.max(0, Math.min(500, vals[idx] + delta));
                refresh.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = UiTheme.dp(act, 2);
        row.addView(b, lp);
    }
}
