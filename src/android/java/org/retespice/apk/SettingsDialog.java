/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.retespice.core.AppPalette;
import org.retespice.core.ThemeMode;
import org.retespice.core.config.GlobalSettings;

/** The settings that hold for every connection. */
final class SettingsDialog {

    private SettingsDialog() {}

    /** @param onSaved after Save has changed the settings, before they are written */
    static void show(
            final Activity act, AppPalette pal, final GlobalSettings settings, final Runnable onSaved) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(act, 12);
        box.setPadding(p, p, p, p);

        final CheckBox chkAuto = new CheckBox(act);
        chkAuto.setText(R.string.chk_dex_auto_insets);
        chkAuto.setTextColor(pal.fg);
        chkAuto.setChecked(settings.dexExternal.autoInsets);
        final CheckBox chkImm = new CheckBox(act);
        chkImm.setText(R.string.chk_dex_immersive);
        chkImm.setTextColor(pal.fg);
        chkImm.setChecked(settings.dexExternal.immersive);
        final EditText edtTop = UiTheme.makeEdit(act, pal, "40", String.valueOf(settings.dexExternal.guardTop));
        final EditText edtBot = UiTheme.makeEdit(act, pal, "52", String.valueOf(settings.dexExternal.guardBottom));
        edtTop.setInputType(InputType.TYPE_CLASS_NUMBER);
        edtBot.setInputType(InputType.TYPE_CLASS_NUMBER);

        final CheckBox chkForceRes = new CheckBox(act);
        chkForceRes.setText(R.string.chk_force_resolution);
        chkForceRes.setTextColor(pal.fg);
        chkForceRes.setChecked(settings.forceResolution);
        final EditText edtForceW = UiTheme.makeEdit(act, pal, "1920", String.valueOf(settings.forcedWidth));
        final EditText edtForceH = UiTheme.makeEdit(act, pal, "1080", String.valueOf(settings.forcedHeight));
        edtForceW.setInputType(InputType.TYPE_CLASS_NUMBER);
        edtForceH.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout resRow = new LinearLayout(act);
        resRow.setOrientation(LinearLayout.HORIZONTAL);
        resRow.setGravity(Gravity.CENTER_VERTICAL);
        resRow.addView(edtForceW, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        resRow.addView(UiTheme.makeLabel(act, pal, " \u00D7 ", false, 14, true),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        resRow.addView(edtForceH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final CheckBox chkTlsDef = new CheckBox(act);
        chkTlsDef.setText(R.string.chk_default_tls);
        chkTlsDef.setTextColor(pal.fg);
        chkTlsDef.setChecked(settings.defaultTls);

        final CheckBox chkCrosshair = new CheckBox(act);
        chkCrosshair.setText(R.string.chk_local_crosshair_cursor);
        chkCrosshair.setTextColor(pal.fg);
        chkCrosshair.setChecked(settings.localCrosshairCursor);

        final CheckBox chkStreamReport = new CheckBox(act);
        chkStreamReport.setText(R.string.chk_stream_report);
        chkStreamReport.setTextColor(pal.fg);
        chkStreamReport.setChecked(settings.streamReport);

        final ThemeMode[] chosenTheme = new ThemeMode[] { settings.themeMode };
        final Button btnTheme = UiTheme.makeButton(act, pal, act.getString(R.string.btn_theme_fmt, chosenTheme[0].key()), 0);
        btnTheme.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (chosenTheme[0] == ThemeMode.SYSTEM) chosenTheme[0] = ThemeMode.LIGHT;
                else if (chosenTheme[0] == ThemeMode.LIGHT) chosenTheme[0] = ThemeMode.DARK;
                else chosenTheme[0] = ThemeMode.SYSTEM;
                btnTheme.setText(act.getString(R.string.btn_theme_fmt, chosenTheme[0].key()));
            }
        });

        final CheckBox chkAudioPb = new CheckBox(act);
        chkAudioPb.setText(R.string.chk_audio_playback);
        chkAudioPb.setTextColor(pal.fg);
        chkAudioPb.setChecked(settings.audioPlaybackEnabled);
        final CheckBox chkAudioRec = new CheckBox(act);
        chkAudioRec.setText(R.string.chk_audio_record);
        chkAudioRec.setTextColor(pal.fg);
        chkAudioRec.setChecked(settings.audioRecordEnabled);
        chkAudioRec.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (chkAudioRec.isChecked() && Build.VERSION.SDK_INT >= 23
                        && !PermissionModern.hasRecordAudio(act)) {
                    PermissionModern.requestRecordAudio(act, ConnectionsActivity.REQ_PERM_RECORD_AUDIO);
                }
            }
        });
        final CheckBox chkWebDav = new CheckBox(act);
        chkWebDav.setText(R.string.chk_webdav_enabled);
        chkWebDav.setTextColor(pal.fg);
        chkWebDav.setChecked(settings.webdavEnabled);
        final CheckBox chkWebDavRo = new CheckBox(act);
        chkWebDavRo.setText(R.string.chk_webdav_readonly);
        chkWebDavRo.setTextColor(pal.fg);
        chkWebDavRo.setChecked(settings.webdavReadonly);
        final EditText edtWebDavDir = UiTheme.makeEdit(
                act, pal, act.getString(R.string.hint_webdav_dir),
                settings.webdavDir == null ? "" : settings.webdavDir);

        final String[] compChoices = new String[] { "auto_glz", "auto_lz", "lz4", "quic", "glz", "lz", "off" };
        final int[] compIdx = new int[] { 0 };
        for (int i = 0; i < compChoices.length; i++) {
            if (compChoices[i].equals(settings.preferredCompression)) {
                compIdx[0] = i;
                break;
            }
        }
        final Button btnComp = UiTheme.makeButton(
                act, pal, act.getString(R.string.btn_pref_comp_fmt, compChoices[compIdx[0]]), 0);
        btnComp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                compIdx[0] = (compIdx[0] + 1) % compChoices.length;
                btnComp.setText(act.getString(R.string.btn_pref_comp_fmt, compChoices[compIdx[0]]));
            }
        });

        final String[] kbChoices = new String[] { "auto", "direct" };
        final int[] kbIdx = new int[] { "direct".equals(settings.keyboardMode) ? 1 : 0 };
        final Button btnKbMode = UiTheme.makeButton(
                act, pal, act.getString(R.string.btn_kb_mode_fmt, kbChoices[kbIdx[0]]), 0);
        btnKbMode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                kbIdx[0] = (kbIdx[0] + 1) % kbChoices.length;
                btnKbMode.setText(act.getString(R.string.btn_kb_mode_fmt, kbChoices[kbIdx[0]]));
            }
        });

        final CheckBox chkFileXfer = new CheckBox(act);
        chkFileXfer.setText(R.string.chk_file_xfer_enabled);
        chkFileXfer.setTextColor(pal.fg);
        chkFileXfer.setChecked(settings.fileXferEnabled);

        final String[] dlChoices = new String[] { "ask", "auto", "off" };
        final int[] dlIdx = new int[] { 0 };
        for (int i = 0; i < dlChoices.length; i++) {
            if (dlChoices[i].equals(settings.downloadPolicy)) {
                dlIdx[0] = i;
                break;
            }
        }
        final Button btnDlPolicy = UiTheme.makeButton(
                act, pal, act.getString(R.string.btn_dl_policy_fmt, dlChoices[dlIdx[0]]), 0);
        btnDlPolicy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlIdx[0] = (dlIdx[0] + 1) % dlChoices.length;
                btnDlPolicy.setText(act.getString(R.string.btn_dl_policy_fmt, dlChoices[dlIdx[0]]));
            }
        });

        box.addView(btnTheme, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 6)));
        box.addView(btnComp, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 6)));
        box.addView(btnKbMode, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 6)));
        box.addView(chkTlsDef, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkCrosshair, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkStreamReport, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkFileXfer, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(btnDlPolicy, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 8)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.guest_resolution_heading), false, 14, true),
                ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkForceRes, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(UiTheme.makeLabel(act, pal,
                act.getString(R.string.label_res_width) + " \u00D7 " + act.getString(R.string.label_res_height),
                true, 12, false));
        box.addView(resRow, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 8)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.dex_margins_heading), false, 14, true),
                ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkAuto, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 2)));
        box.addView(chkImm, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.label_guard_top), true, 12, false));
        box.addView(edtTop, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.label_guard_bottom), true, 12, false));
        box.addView(edtBot, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 8)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.audio_webdav_heading), false, 14, true),
                ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(chkAudioPb, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 2)));
        box.addView(chkAudioRec, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 2)));
        box.addView(chkWebDav, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 2)));
        box.addView(chkWebDavRo, ConnectionsActivity.matchWrap(0, UiTheme.dp(act, 4)));
        box.addView(UiTheme.makeLabel(act, pal, act.getString(R.string.label_webdav_dir), true, 12, false));
        box.addView(edtWebDavDir, ConnectionsActivity.matchWrap(0, 0));

        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(pal.bg);
        sv.addView(box);

        new AlertDialog.Builder(act)
                .setTitle(R.string.dlg_settings_title)
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_save, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        settings.themeMode = chosenTheme[0];
                        settings.preferredCompression = compChoices[compIdx[0]];
                        settings.keyboardMode = kbChoices[kbIdx[0]];
                        settings.defaultTls = chkTlsDef.isChecked();
                        settings.localCrosshairCursor = chkCrosshair.isChecked();
                        settings.streamReport = chkStreamReport.isChecked();
                        settings.fileXferEnabled = chkFileXfer.isChecked();
                        settings.downloadPolicy = dlChoices[dlIdx[0]];
                        settings.audioPlaybackEnabled = chkAudioPb.isChecked();
                        settings.audioRecordEnabled = chkAudioRec.isChecked();
                        settings.webdavEnabled = chkWebDav.isChecked();
                        settings.webdavReadonly = chkWebDavRo.isChecked();
                        settings.webdavDir = edtWebDavDir.getText().toString().trim();
                        settings.forceResolution = chkForceRes.isChecked();
                        settings.forcedWidth = parseIntSafe(edtForceW.getText().toString(), settings.forcedWidth);
                        settings.forcedHeight = parseIntSafe(edtForceH.getText().toString(), settings.forcedHeight);
                        settings.dexExternal.autoInsets = chkAuto.isChecked();
                        settings.dexExternal.immersive = chkImm.isChecked();
                        settings.dexExternal.guardTop = parseIntSafe(edtTop.getText().toString(), 40);
                        settings.dexExternal.guardBottom = parseIntSafe(edtBot.getText().toString(), 52);
                        settings.normalize();
                        onSaved.run();
                    }
                })
                .show();
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }
}
