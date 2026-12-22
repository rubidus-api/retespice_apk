/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.retespice.core.AppPalette;
import org.retespice.core.config.GlobalSettings;

/**
 * Full-screen document-themed menu overlay:
 * 1-column portrait scroll / 2-3 column dashboard on tablets and Samsung DeX.
 * Swallows every touch event while visible so taps never leak to the guest.
 */
final class ViewerMenuOverlay extends FrameLayout {

    interface Actions {
        void onClose();
        void onToggleKeyboard();
        void onToggleKeyboardMode();
        void onToggleInputMode();
        void onToggleLocalCrosshair();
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
        void onOpenResolutionDialog();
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
            AppPalette pal,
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
        boolean directKb = "direct".equals(session.settings.keyboardMode);
        Button bKbMode = UiTheme.makeButton(act, pal,
                act.getString(directKb ? R.string.menu_kb_direct : R.string.menu_kb_auto),
                directKb ? 1 : 0);
        bKbMode.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onToggleKeyboardMode(); }
        });
        secQuick.addView(bKbMode, matchWrap(0, UiTheme.dp(act, 4)));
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
        String resLbl = session.settings.forceResolution
                ? act.getString(R.string.menu_guest_resolution_fixed_fmt,
                        session.settings.forcedWidth, session.settings.forcedHeight)
                : act.getString(R.string.menu_guest_resolution);
        Button bRes = UiTheme.makeButton(act, pal, resLbl, session.settings.forceResolution ? 1 : 0);
        bRes.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onOpenResolutionDialog(); }
        });
        secDisp.addView(bRes, matchWrap(0, UiTheme.dp(act, 4)));
        Button bMargins = UiTheme.makeButton(act, pal, act.getString(R.string.menu_display_margins), 0);
        bMargins.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onOpenMarginsTuner(); }
        });
        secDisp.addView(bMargins, matchWrap(0, UiTheme.dp(act, 4)));
        boolean localCross = session.settings.localCrosshairCursor;
        Button bCross = UiTheme.makeButton(act, pal,
                act.getString(localCross ? R.string.menu_cursor_crosshair : R.string.menu_cursor_remote),
                localCross ? 1 : 0);
        bCross.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { actions.onToggleLocalCrosshair(); }
        });
        secDisp.addView(bCross, matchWrap(0, 0));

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
            Activity act, AppPalette pal, LinearLayout row, SpiceSession session,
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
            Activity act, AppPalette pal, LinearLayout parent,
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
    static void showGuestSetupHelpDialog(Activity act, AppPalette pal) {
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

    interface ResolutionApplyCallback {
        void onApply(int w, int h, boolean keepFixed);
    }

    /** Custom guest resolution dialog with Width x Height input, swap, presets, and fixed-resolution toggle. */
    static void showResolutionDialog(
            final Activity act,
            final AppPalette pal,
            final SpiceSession session,
            final int curW,
            final int curH,
            final int vpW,
            final int vpH,
            final ResolutionApplyCallback onApply) {
        LinearLayout form = new LinearLayout(act);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(act, 12);
        form.setPadding(p, p, p, p);

        String curText = (curW > 0 && curH > 0)
                ? act.getString(R.string.res_current_fmt, curW, curH)
                : act.getString(R.string.res_current_unknown);
        form.addView(UiTheme.makeLabel(act, pal, curText, false, 13, true),
                matchWrap(0, UiTheme.dp(act, 4)));

        if (!session.isAgentConnected()) {
            form.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.res_agent_warning), true, 12, false),
                    matchWrap(0, UiTheme.dp(act, 6)));
        }

        int initW = session.settings.forceResolution
                ? session.settings.forcedWidth
                : ((curW >= GlobalSettings.FORCED_W_MIN && curH >= GlobalSettings.FORCED_H_MIN) ? curW : 1920);
        int initH = session.settings.forceResolution
                ? session.settings.forcedHeight
                : ((curW >= GlobalSettings.FORCED_W_MIN && curH >= GlobalSettings.FORCED_H_MIN) ? curH : 1080);

        final EditText edtW = UiTheme.makeEdit(act, pal, "1920", String.valueOf(initW));
        final EditText edtH = UiTheme.makeEdit(act, pal, "1080", String.valueOf(initH));
        edtW.setInputType(InputType.TYPE_CLASS_NUMBER);
        edtH.setInputType(InputType.TYPE_CLASS_NUMBER);

        LinearLayout dimRow = new LinearLayout(act);
        dimRow.setOrientation(LinearLayout.HORIZONTAL);
        dimRow.setGravity(Gravity.CENTER_VERTICAL);
        dimRow.addView(edtW, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView xLbl = UiTheme.makeLabel(act, pal, " \u00D7 ", false, 15, true);
        dimRow.addView(xLbl, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dimRow.addView(edtH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button bSwap = UiTheme.makeButton(act, pal, act.getString(R.string.res_swap), 0);
        bSwap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bSwap.setPadding(UiTheme.dp(act, 6), 0, UiTheme.dp(act, 6), 0);
        bSwap.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                String tw = edtW.getText().toString();
                String th = edtH.getText().toString();
                edtW.setText(th);
                edtH.setText(tw);
            }
        });
        LinearLayout.LayoutParams swapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swapLp.leftMargin = UiTheme.dp(act, 6);
        dimRow.addView(bSwap, swapLp);
        form.addView(dimRow, matchWrap(UiTheme.dp(act, 4), UiTheme.dp(act, 8)));

        form.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.res_presets_label), true, 12, false),
                matchWrap(0, UiTheme.dp(act, 4)));

        LinearLayout pRow1 = new LinearLayout(act);
        pRow1.setOrientation(LinearLayout.HORIZONTAL);
        addResPreset(act, pal, pRow1, "1280\u00D7720", 1280, 720, edtW, edtH);
        addResPreset(act, pal, pRow1, "1600\u00D7900", 1600, 900, edtW, edtH);
        addResPreset(act, pal, pRow1, "1920\u00D71080", 1920, 1080, edtW, edtH);
        form.addView(pRow1, matchWrap(0, UiTheme.dp(act, 4)));

        LinearLayout pRow2 = new LinearLayout(act);
        pRow2.setOrientation(LinearLayout.HORIZONTAL);
        addResPreset(act, pal, pRow2, "2560\u00D71440", 2560, 1440, edtW, edtH);
        addResPreset(act, pal, pRow2, "1080\u00D71920", 1080, 1920, edtW, edtH);
        if (vpW >= GlobalSettings.FORCED_W_MIN && vpH >= GlobalSettings.FORCED_H_MIN) {
            addResPreset(act, pal, pRow2,
                    act.getString(R.string.res_preset_viewport_fmt, vpW, vpH), vpW, vpH, edtW, edtH);
        } else {
            addResPreset(act, pal, pRow2, "1366\u00D7768", 1366, 768, edtW, edtH);
        }
        form.addView(pRow2, matchWrap(0, UiTheme.dp(act, 8)));

        final CheckBox chkKeep = new CheckBox(act);
        chkKeep.setText(R.string.res_keep_fixed);
        chkKeep.setTextColor(pal.fg);
        chkKeep.setChecked(session.settings.forceResolution);
        form.addView(chkKeep, matchWrap(0, UiTheme.dp(act, 4)));

        form.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.res_range_hint), true, 11, false),
                matchWrap(0, 0));

        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(pal.bg);
        sv.addView(form);

        final AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle(R.string.dlg_resolution_title)
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.margins_apply, null)
                .create();
        dlg.show();
        Button okBtn = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
        if (okBtn != null) {
            okBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    int w = GlobalSettings.parseResolutionDim(
                            edtW.getText().toString(), GlobalSettings.FORCED_W_MIN, GlobalSettings.FORCED_W_MAX);
                    int h = GlobalSettings.parseResolutionDim(
                            edtH.getText().toString(), GlobalSettings.FORCED_H_MIN, GlobalSettings.FORCED_H_MAX);
                    if (w < 0 || h < 0) {
                        Toast.makeText(act, act.getString(R.string.toast_res_range), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    boolean keep = chkKeep.isChecked();
                    dlg.dismiss();
                    if (onApply != null) {
                        onApply.onApply(w, h, keep);
                    }
                }
            });
        }
    }

    private static void addResPreset(
            Activity act, AppPalette pal, LinearLayout row, String label,
            final int w, final int h, final EditText edtW, final EditText edtH) {
        Button b = UiTheme.makeButton(act, pal, label, 0);
        b.setSingleLine(false);
        b.setMaxLines(2);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setPadding(UiTheme.dp(act, 4), UiTheme.dp(act, 2), UiTheme.dp(act, 4), UiTheme.dp(act, 2));
        b.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                edtW.setText(String.valueOf(w));
                edtH.setText(String.valueOf(h));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = UiTheme.dp(act, 3);
        row.addView(b, lp);
    }

    /** Independent D8 bar-guard tuner dialog with presets and live preview callback. */
    static void showMarginsTunerDialog(
            final Activity act,
            final AppPalette pal,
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
            Activity act, AppPalette pal, LinearLayout row, int labelRes,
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
            Activity act, AppPalette pal, LinearLayout row, String txt,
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
