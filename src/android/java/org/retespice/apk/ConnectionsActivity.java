/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.reteget.core.tls.X509Cert;
import org.retespice.core.AtomicFiles;
import org.retespice.core.AppPalette;
import org.retespice.core.ThemeMode;
import org.retespice.core.Version;
import org.retespice.core.config.AppStore;
import org.retespice.core.config.ConfigStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.ImportPlan;
import org.retespice.core.config.Profile;
import org.retespice.core.diag.LogRing;
import org.retespice.core.proto.PemCerts;
import org.retespice.core.proto.SpiceTls;
import org.retespice.core.vault.DeviceKeys;
import org.retespice.core.vault.VaultPolicy;
import org.retespice.core.vault.VaultRecord;
import org.retespice.core.vault.VaultStore;

/**
 * P1 Connections manager, Profile editor, RubraSpice INI import/export (D5/D9),
 * Auth modal, TLS SHA-256 pinning prompt, Settings (theme + independent DeX margins),
 * and Messages & Log viewer.
 */
public class ConnectionsActivity extends Activity {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int REQ_PICK_CA = 1001;
    private static final int REQ_IMPORT_INI = 1002;
    private static final int REQ_PERM_RECORD_AUDIO = 2001;

    /* One per process, see ConnectTask.App. */
    private ConnectTask.App app;
    private AppStore store;
    private LogRing logRing;
    private List<Profile> profiles;
    private GlobalSettings settings;

    private ConnectTask task;
    private ProgressDialog progress;
    /** About the last attempt; goes away with the activity. */
    private AlertDialog connectDialog;

    private String selectedName;
    private EditText wideEdtName;
    private EditText wideEdtHost;
    private EditText wideEdtPort;
    private EditText wideEdtCa;
    private CheckBox wideChkTls;
    private String wideDraftWg = "";

    private AppPalette pal;
    private boolean caPickerTargetWide;
    private EditText activeCaField;

    /** Null where the device cannot keep passwords (below API 26). */
    private VaultStore vault;
    private boolean vaultProbed;
    private AlertDialog secretDialog;
    /** Changes when the activity leaves the screen; work started before that must not connect. */
    private int visit;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = ConnectTask.App.get(this);
        store = app.store;
        logRing = app.log;
        profiles = store.profiles;
        settings = store.settings;
        vault = app.vault;
        if (!profiles.isEmpty()) selectedName = profiles.get(0).name;
        if (store.pinsProtected()) toast(getString(R.string.toast_pins_protected));
        buildUi();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        buildUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (task != null) task.setInFront(true);
    }

    @Override
    protected void onStop() {
        visit++;
        if (task != null) task.setInFront(false);
        if (secretDialog != null) {
            secretDialog.dismiss();
            secretDialog = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        endAttempt();
        if (connectDialog != null) connectDialog.dismiss();
        super.onDestroy();
    }

    private boolean saveConfig() {
        if (store.iniProtected()) {
            toast(getString(R.string.toast_ini_protected));
            return false;
        }
        try {
            store.save();
            SpiceSession live = SpiceSession.getActive();
            if (live != null) live.settingsChanged();
            return true;
        } catch (IOException e) {
            toast(getString(R.string.toast_save_failed_fmt, e.getMessage()));
            return false;
        }
    }

    /** After an edit that reached the disk: drops saved passwords whose connection is gone or changed its server. */
    private boolean saveEditedProfiles(Profile renamedFrom, Profile renamedTo) {
        if (!saveConfig()) return false;
        if (vault == null) return true;
        try {
            if (renamedFrom != null) vault.rename(renamedFrom, renamedTo);
        } catch (IOException e) {
            logRing.append("Vault rename failed: " + e.getMessage());
        }
        if (vault.prune(profiles) > 0) toast(getString(R.string.toast_vault_dropped));
        return true;
    }

    private boolean isSystemDark() {
        Configuration cfg = getResources().getConfiguration();
        if (cfg == null) return false;
        return (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean isWideLayout() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float wDp = dm.density > 0 ? dm.widthPixels / dm.density : dm.widthPixels;
        return wDp > 600f;
    }

    private void buildUi() {
        pal = AppPalette.resolve(settings.themeMode, isSystemDark());
        int pad = UiTheme.dp(this, 10);
        int gap = UiTheme.dp(this, 8);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pal.bg);
        root.setPadding(pad, pad, pad, pad);

        // Compact header bar (48dp)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(UiTheme.dp(this, 44));

        TextView title = UiTheme.makeLabel(this, pal, Version.displayTitle(), false, 16, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = UiTheme.dp(this, 4);
        header.addView(title, tlp);

        int hPad = UiTheme.dp(this, 6);
        int hMin = UiTheme.dp(this, 36);
        Button btnNew = UiTheme.makeButton(this, pal, getString(R.string.btn_add_short), 0);
        btnNew.setPadding(hPad, 0, hPad, 0);
        btnNew.setMinWidth(hMin);
        btnNew.setMinimumWidth(hMin);
        btnNew.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showProfileEditorDialog(null); }
        });
        Button btnSet = UiTheme.makeButton(this, pal, getString(R.string.btn_settings), 0);
        btnSet.setPadding(hPad, 0, hPad, 0);
        btnSet.setMinWidth(hMin);
        btnSet.setMinimumWidth(hMin);
        btnSet.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettingsDialog(); }
        });
        Button btnLog = UiTheme.makeButton(this, pal, getString(R.string.btn_log), 0);
        btnLog.setPadding(hPad, 0, hPad, 0);
        btnLog.setMinWidth(hMin);
        btnLog.setMinimumWidth(hMin);
        btnLog.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showLogDialog(); }
        });
        Button btnHelp = UiTheme.makeButton(this, pal, getString(R.string.btn_help_short), 0);
        btnHelp.setPadding(hPad, 0, hPad, 0);
        btnHelp.setMinWidth(hMin);
        btnHelp.setMinimumWidth(hMin);
        btnHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { ViewerMenuOverlay.showGuestSetupHelpDialog(ConnectionsActivity.this, pal); }
        });
        addWithMargin(header, btnNew, 0, 0, UiTheme.dp(this, 3), 0);
        addWithMargin(header, btnSet, 0, 0, UiTheme.dp(this, 3), 0);
        addWithMargin(header, btnLog, 0, 0, UiTheme.dp(this, 3), 0);
        header.addView(btnHelp);
        root.addView(header, matchWrap(0, gap));

        View divider = new View(this);
        divider.setBackgroundColor(pal.line);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiTheme.dp(this, 1))));

        if (isWideLayout()) {
            LinearLayout twoPane = new LinearLayout(this);
            twoPane.setOrientation(LinearLayout.HORIZONTAL);
            twoPane.addView(buildWideEditorPane(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            View spacer = new View(this);
            twoPane.addView(spacer, new LinearLayout.LayoutParams(UiTheme.dp(this, 12), 1));
            twoPane.addView(buildListPane(false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            root.addView(twoPane, matchWrap(gap, gap));
        } else {
            root.addView(buildListPane(true), matchWrap(gap, gap));
            Button addBig = UiTheme.makeButton(this, pal, getString(R.string.btn_add_connection), 1);
            addBig.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showProfileEditorDialog(null); }
            });
            root.addView(addBig, matchWrap(UiTheme.dp(this, 4), gap));
        }

        // Import / Export row
        LinearLayout ioRow = new LinearLayout(this);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnImp = UiTheme.makeButton(this, pal, getString(R.string.btn_import_ini), 0);
        btnImp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showImportDialog(); }
        });
        Button btnExp = UiTheme.makeButton(this, pal, getString(R.string.btn_export_ini), 0);
        btnExp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportIniToClipboard(); }
        });
        ioRow.addView(btnImp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View ioGap = new View(this);
        ioRow.addView(ioGap, new LinearLayout.LayoutParams(gap, 1));
        ioRow.addView(btnExp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(ioRow, matchWrap(0, gap));

        TextView foot = UiTheme.makeLabel(this, pal,
                getString(R.string.footer_fmt, settings.themeMode.key()),
                true, 12, false);
        root.addView(foot, matchWrap(0, 0));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(pal.bg);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    private View buildWideEditorPane() {
        LinearLayout card = UiTheme.makeCard(this, pal);
        card.addView(UiTheme.makeLabel(this, pal, getString(R.string.profile_details), false, 15, true),
                matchWrap(0, UiTheme.dp(this, 6)));

        Profile sel = findProfile(selectedName);
        wideDraftWg = sel == null ? "" : sel.wgConfSealed;

        wideEdtName = UiTheme.makeEdit(this, pal, getString(R.string.hint_name), sel == null ? "" : sel.name);
        wideEdtHost = UiTheme.makeEdit(this, pal, getString(R.string.hint_host), sel == null ? "" : sel.host);
        wideEdtPort = UiTheme.makeEdit(this, pal, getString(R.string.hint_port), sel == null ? "5900" : String.valueOf(sel.port));
        wideEdtPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        wideEdtCa = UiTheme.makeEdit(this, pal, getString(R.string.hint_ca_path), sel == null ? "" : sel.caPath);
        wideChkTls = new CheckBox(this);
        wideChkTls.setText(R.string.chk_verify_tls);
        wideChkTls.setTextColor(pal.fg);
        wideChkTls.setChecked(sel == null ? settings.defaultTls : sel.useTls);

        card.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_name), true, 12, false));
        card.addView(wideEdtName, matchWrap(0, UiTheme.dp(this, 6)));
        card.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_host), true, 12, false));
        card.addView(wideEdtHost, matchWrap(0, UiTheme.dp(this, 6)));
        card.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_port), true, 12, false));
        card.addView(wideEdtPort, matchWrap(0, UiTheme.dp(this, 6)));
        card.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_ca_pem), true, 12, false));

        LinearLayout caRow = new LinearLayout(this);
        caRow.setOrientation(LinearLayout.HORIZONTAL);
        caRow.addView(wideEdtCa, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button btnPick = UiTheme.makeButton(this, pal, getString(R.string.btn_select), 0);
        btnPick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startCaPicker(wideEdtCa, true); }
        });
        addWithMargin(caRow, btnPick, UiTheme.dp(this, 4), 0, 0, 0);
        card.addView(caRow, matchWrap(0, UiTheme.dp(this, 6)));
        card.addView(wideChkTls, matchWrap(0, UiTheme.dp(this, 6)));

        if (sel != null && sel.hasWireGuardTunnel()) {
            card.addView(UiTheme.makeLabel(this, pal,
                    getString(R.string.wg_inline_note), false, 12, false),
                    matchWrap(0, UiTheme.dp(this, 6)));
        }

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button btnConnect = UiTheme.makeButton(this, pal, getString(R.string.btn_connect), 1);
        btnConnect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Profile p = readWideDraft();
                if (p != null) beginConnectFlow(p);
            }
        });
        Button btnSave = UiTheme.makeButton(this, pal, getString(R.string.btn_save), 0);
        btnSave.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Profile p = readWideDraft();
                if (p == null) return;
                Profile sel = findProfile(selectedName);
                upsertProfile(p, sel != null && sel.name.equalsIgnoreCase(p.name) ? sel : null);
            }
        });
        addWithMargin(btns, btnConnect, 0, 0, UiTheme.dp(this, 6), 0);
        btns.addView(btnSave);
        card.addView(btns, matchWrap(UiTheme.dp(this, 4), 0));
        return card;
    }

    private Profile readWideDraft() {
        Profile p = new Profile();
        p.name = wideEdtName.getText().toString().trim();
        p.host = wideEdtHost.getText().toString().trim();
        p.caPath = wideEdtCa.getText().toString().trim();
        p.useTls = wideChkTls.isChecked();
        p.wgConfSealed = wideDraftWg == null ? "" : wideDraftWg;
        try {
            p.port = Integer.parseInt(wideEdtPort.getText().toString().trim());
        } catch (NumberFormatException e) {
            toast(getString(R.string.toast_port_range));
            return null;
        }
        String err = p.validate();
        if (err != null) {
            toast(err);
            return null;
        }
        return p;
    }

    private View buildListPane(boolean showActionsInline) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        list.addView(UiTheme.makeLabel(this, pal, getString(R.string.saved_connections_fmt, profiles.size()), false, 15, true),
                matchWrap(0, UiTheme.dp(this, 6)));

        if (profiles.isEmpty() && store.unreadable.isEmpty()) {
            LinearLayout empty = UiTheme.makeCard(this, pal);
            empty.addView(UiTheme.makeLabel(this, pal,
                    getString(R.string.empty_profiles),
                    false, 14, false));
            list.addView(empty, matchWrap(0, UiTheme.dp(this, 6)));
            return list;
        }

        for (int i = 0; i < profiles.size(); i++) {
            final Profile p = profiles.get(i);
            LinearLayout card = UiTheme.makeCard(this, pal);
            if (p.name.equals(selectedName)) {
                UiTheme.setBg(card, UiTheme.boxDrawable(this, pal.bg2, pal.accent, 2));
            }

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selectedName = p.name;
                    buildUi();
                }
            });
            info.addView(UiTheme.makeLabel(this, pal, p.name, false, 15, true));
            String modeTag = p.useTls ? getString(R.string.tag_tls) : getString(R.string.tag_plain);
            if (p.hasWireGuardTunnel()) modeTag += " · " + getString(R.string.tag_wg_unsupported);
            if (vault != null && vault.find(p) != null) modeTag += " · " + getString(R.string.tag_saved_password);
            TextView sub = UiTheme.makeLabel(this, pal, p.host + ":" + p.port + " · " + modeTag, false, 12, false);
            if (!p.useTls) sub.setTextColor(pal.danger);
            info.addView(sub);
            top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button btnConn = UiTheme.makeButton(this, pal, getString(R.string.btn_connect), 1);
            btnConn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { beginConnectFlow(p); }
            });
            top.addView(btnConn);
            card.addView(top, matchWrap(0, UiTheme.dp(this, 4)));

            LinearLayout rowBtns = new LinearLayout(this);
            rowBtns.setOrientation(LinearLayout.HORIZONTAL);
            if (showActionsInline) {
                Button btnEdit = UiTheme.makeButton(this, pal, getString(R.string.btn_edit), 0);
                btnEdit.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { showProfileEditorDialog(p); }
                });
                addWithMargin(rowBtns, btnEdit, 0, 0, UiTheme.dp(this, 4), 0);
            }
            Button btnDup = UiTheme.makeButton(this, pal, getString(R.string.btn_duplicate), 0);
            btnDup.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { duplicateProfile(p); }
            });
            Button btnDel = UiTheme.makeButton(this, pal, getString(R.string.btn_delete), 2);
            btnDel.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDeleteProfile(p); }
            });
            addWithMargin(rowBtns, btnDup, 0, 0, UiTheme.dp(this, 4), 0);
            rowBtns.addView(btnDel);
            if (profiles.size() > 1) {
                rowBtns.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
                addMoveButton(rowBtns, p, -1, i > 0);
                addMoveButton(rowBtns, p, 1, i < profiles.size() - 1);
            }
            card.addView(rowBtns, matchWrap(0, 0));

            list.addView(card, matchWrap(0, UiTheme.dp(this, 6)));
        }

        for (int i = 0; i < store.unreadable.size(); i++) {
            final String k = store.unreadable.get(i);
            LinearLayout card = UiTheme.makeCard(this, pal);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(UiTheme.makeLabel(this, pal, getString(R.string.unreadable_section_fmt, k), false, 13, false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button btnRm = UiTheme.makeButton(this, pal, getString(R.string.btn_delete), 2);
            btnRm.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    store.dropUnreadable(k);
                    saveConfig();
                    buildUi();
                }
            });
            row.addView(btnRm);
            card.addView(row);
            list.addView(card, matchWrap(0, UiTheme.dp(this, 6)));
        }

        return list;
    }

    private void showProfileEditorDialog(final Profile existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(this, 12);
        form.setPadding(p, p, p, p);

        final EditText edtName = UiTheme.makeEdit(this, pal, getString(R.string.hint_name_short), existing == null ? "" : existing.name);
        final EditText edtHost = UiTheme.makeEdit(this, pal, getString(R.string.hint_host), existing == null ? "" : existing.host);
        final EditText edtPort = UiTheme.makeEdit(this, pal, getString(R.string.hint_port), existing == null ? "5900" : String.valueOf(existing.port));
        edtPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText edtCa = UiTheme.makeEdit(this, pal, getString(R.string.hint_ca_path), existing == null ? "" : existing.caPath);
        final CheckBox chkTls = new CheckBox(this);
        chkTls.setText(R.string.chk_verify_tls);
        chkTls.setTextColor(pal.fg);
        chkTls.setChecked(existing == null ? settings.defaultTls : existing.useTls);

        form.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_name), true, 12, false));
        form.addView(edtName, matchWrap(0, UiTheme.dp(this, 6)));
        form.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_host), true, 12, false));
        form.addView(edtHost, matchWrap(0, UiTheme.dp(this, 6)));
        form.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_port), true, 12, false));
        form.addView(edtPort, matchWrap(0, UiTheme.dp(this, 6)));
        form.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_ca_pem), true, 12, false));
        LinearLayout caRow = new LinearLayout(this);
        caRow.setOrientation(LinearLayout.HORIZONTAL);
        caRow.addView(edtCa, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button pick = UiTheme.makeButton(this, pal, getString(R.string.btn_file), 0);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startCaPicker(edtCa, false); }
        });
        addWithMargin(caRow, pick, UiTheme.dp(this, 4), 0, 0, 0);
        form.addView(caRow, matchWrap(0, UiTheme.dp(this, 6)));
        form.addView(chkTls);
        if (existing != null && existing.hasWireGuardTunnel()) {
            form.addView(UiTheme.makeLabel(this, pal,
                    getString(R.string.wg_editor_note), false, 12, false),
                    matchWrap(UiTheme.dp(this, 6), 0));
        }

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(pal.bg);
        sv.addView(form);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(existing == null ? R.string.dlg_add_title : R.string.dlg_edit_title)
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_save, null)
                .show();
        // Set afterwards, so that the dialog and what was typed stay when something is wrong.
        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Profile np = new Profile();
                np.name = edtName.getText().toString().trim();
                np.host = edtHost.getText().toString().trim();
                np.caPath = edtCa.getText().toString().trim();
                np.useTls = chkTls.isChecked();
                np.wgConfSealed = existing == null ? "" : existing.wgConfSealed;
                try {
                    np.port = Integer.parseInt(edtPort.getText().toString().trim());
                } catch (NumberFormatException e) {
                    toast(getString(R.string.toast_port_number));
                    return;
                }
                String err = np.validate();
                if (err != null) toast(err);
                else if (upsertProfile(np, existing)) dlg.dismiss();
            }
        });
    }

    /** @param edited the entry np takes the place of, or null for a new one */
    private boolean upsertProfile(Profile np, Profile edited) {
        AppStore.Put put = store.put(np, edited);
        if (put != AppStore.Put.SAVED) {
            toast(put == AppStore.Put.FULL ? getString(R.string.toast_max_profiles_fmt, Profile.MAX_PROFILES)
                    : getString(R.string.toast_name_taken_fmt, np.name));
            return false;
        }
        selectedName = np.name;
        boolean renamed = edited != null && !edited.name.equals(np.name);
        boolean saved = saveEditedProfiles(renamed ? edited : null, renamed ? np : null);
        buildUi();
        if (saved) toast(getString(R.string.toast_saved_fmt, np.name));
        return true;
    }

    private void addMoveButton(LinearLayout row, final Profile p, final int dir, boolean enabled) {
        Button b = UiTheme.makeButton(this, pal, dir < 0 ? "\u25B2" : "\u25BC", 0);
        b.setPadding(0, 0, 0, 0);
        // 40dp: the whole row must fit a 320dp screen
        b.setMinWidth(UiTheme.dp(this, 40));
        b.setMinimumWidth(UiTheme.dp(this, 40));
        b.setContentDescription(getString(dir < 0 ? R.string.desc_move_up_fmt : R.string.desc_move_down_fmt, p.name));
        b.setEnabled(enabled);
        if (!enabled) b.setTextColor(pal.line);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { moveProfile(p, dir); }
        });
        addWithMargin(row, b, UiTheme.dp(this, 4), 0, 0, 0);
    }

    private void moveProfile(Profile p, int dir) {
        if (store.iniProtected()) {
            toast(getString(R.string.toast_ini_protected));
            return;
        }
        try {
            store.move(p, dir);
        } catch (IOException e) {
            toast(getString(R.string.toast_save_failed_fmt, e.getMessage()));
            return;
        }
        rebuildKeepingDraft();
    }

    /** Rebuilds the screen without losing unsaved text in the wide-layout editor. */
    private void rebuildKeepingDraft() {
        if (!isWideLayout() || wideEdtName == null) {
            buildUi();
            return;
        }
        String name = wideEdtName.getText().toString();
        String host = wideEdtHost.getText().toString();
        String port = wideEdtPort.getText().toString();
        String ca = wideEdtCa.getText().toString();
        boolean tls = wideChkTls.isChecked();
        buildUi();
        wideEdtName.setText(name);
        wideEdtHost.setText(host);
        wideEdtPort.setText(port);
        wideEdtCa.setText(ca);
        wideChkTls.setChecked(tls);
    }

    private void duplicateProfile(Profile src) {
        Set<String> kept = new HashSet<String>(store.unreadable);
        String copyName = Profile.copyName(profiles, kept, src.name);
        if (copyName == null) {
            toast(getString(R.string.toast_dup_failed));
            return;
        }
        Profile dup = src.copy();
        dup.name = copyName;
        upsertProfile(dup, null);
    }

    private void confirmDeleteProfile(final Profile p) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_delete_title)
                .setMessage(getString(R.string.dlg_delete_msg_fmt, p.name))
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_delete, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        profiles.remove(p);
                        if (p.name.equals(selectedName)) {
                            selectedName = profiles.isEmpty() ? null : profiles.get(0).name;
                        }
                        saveEditedProfiles(null, null);
                        buildUi();
                    }
                })
                .show();
    }

    private void startCaPicker(EditText target, boolean wide) {
        activeCaField = target;
        caPickerTargetWide = wide;
        if (Build.VERSION.SDK_INT >= 19) {
            SafModern.launchOpenDocument(this, REQ_PICK_CA, "*/*", getString(R.string.toast_no_file_picker));
        } else {
            toast(getString(R.string.toast_saf_legacy));
        }
    }

    private void showImportDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(this, 12);
        box.setPadding(p, p, p, p);

        if (Build.VERSION.SDK_INT >= 19) {
            Button btnFile = UiTheme.makeButton(this, pal, getString(R.string.btn_pick_ini), 0);
            btnFile.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    SafModern.launchOpenDocument(ConnectionsActivity.this, REQ_IMPORT_INI, "*/*",
                            getString(R.string.toast_no_file_picker));
                }
            });
            box.addView(btnFile, matchWrap(0, UiTheme.dp(this, 8)));
        }

        final EditText edt = new EditText(this);
        edt.setHint(R.string.hint_paste_ini);
        edt.setSingleLine(false);
        edt.setMinLines(5);
        edt.setGravity(Gravity.TOP | Gravity.LEFT);
        edt.setTextColor(pal.fg);
        edt.setHintTextColor(pal.muted);
        UiTheme.setBg(edt, UiTheme.boxDrawable(this, pal.bg, pal.lineStrong, 1));
        box.addView(edt, matchWrap(0, 0));

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_import_title)
                .setView(box)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_import_ini, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        importIniText(edt.getText().toString());
                    }
                })
                .show();
    }

    private void importIniText(String text) {
        final ImportPlan plan;
        try {
            plan = store.planImport(text);
        } catch (IllegalArgumentException e) {
            toast(getString(R.string.toast_import_failed_fmt, e.getMessage()));
            return;
        }
        if (!plan.needsConsent()) {
            applyImport(plan);
            return;
        }
        AlertDialog.Builder ask = new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_import_check_title)
                .setMessage(describe(plan))
                .setNegativeButton(R.string.btn_cancel, null);
        if (plan.count() > 0) {
            ask.setPositiveButton(R.string.btn_import_ini, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { applyImport(plan); }
            });
        }
        ask.show();
    }

    private String describe(ImportPlan plan) {
        StringBuilder sb = new StringBuilder();
        if (!plan.changed.isEmpty()) {
            sb.append(getString(R.string.import_changes)).append('\n');
            for (ImportPlan.Change c : plan.changed) {
                sb.append("\n").append(c.before.name).append("\n  ").append(address(c.before))
                        .append("\n  \u2192 ").append(address(c.after)).append('\n');
                if (c.turnsTlsOff()) sb.append("  ").append(getString(R.string.import_tls_off)).append('\n');
            }
        }
        if (!plan.added.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(getString(R.string.import_adds_fmt, plan.added.size())).append('\n');
        }
        if (!plan.skipped.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(getString(R.string.import_skips_fmt, Profile.MAX_PROFILES));
            for (String name : plan.skipped) sb.append("\n  ").append(name);
        }
        return sb.toString();
    }

    private String address(Profile p) {
        String s = p.host + ":" + p.port + " \u00B7 "
                + getString(p.useTls ? R.string.tag_tls : R.string.tag_plain);
        return p.caPath.length() == 0 ? s : s + " \u00B7 CA " + new File(p.caPath).getName();
    }

    private void applyImport(ImportPlan plan) {
        store.apply(plan);
        boolean saved = saveEditedProfiles(null, null);
        buildUi();
        logRing.append("Imported " + plan.count() + " profile(s) from INI");
        if (saved) toast(getString(R.string.toast_imported_fmt, plan.count()));
    }

    private void exportIniToClipboard() {
        final String text = store.text();
        final boolean secret = ConfigStore.hasSecrets(text);
        if (!secret) {
            copyIni(text, false);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_export_secret_title)
                .setMessage(R.string.dlg_export_secret_msg)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_copy, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { copyIni(text, true); }
                })
                .show();
    }

    @SuppressWarnings("deprecation")
    private void copyIni(String text, boolean secret) {
        boolean ok;
        if (Build.VERSION.SDK_INT >= 11) {
            ok = ClipboardModern.setText(this, text, secret);
        } else {
            android.text.ClipboardManager cm =
                    (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            ok = cm != null;
            if (ok) cm.setText(text);
        }
        toast(getString(ok ? R.string.toast_exported : R.string.toast_clipboard_unavailable));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || Build.VERSION.SDK_INT < 19) return;
        try {
            if (requestCode == REQ_PICK_CA) {
                byte[] pem = SafModern.readUriBytes(this, data, ConnectTask.MAX_PEM_BYTES);
                List<X509Cert> parsed = PemCerts.parsePemCertificates(pem);
                if (parsed.isEmpty()) {
                    toast(getString(R.string.toast_invalid_pem));
                    return;
                }
                File caDir = new File(getFilesDir(), "ca");
                if (!caDir.exists()) caDir.mkdirs();
                File dst = new File(caDir, "ca-" + System.currentTimeMillis() + ".pem");
                AtomicFiles.write(dst, pem, true);
                if (activeCaField != null) {
                    activeCaField.setText(dst.getAbsolutePath());
                } else if (caPickerTargetWide && wideEdtCa != null) {
                    wideEdtCa.setText(dst.getAbsolutePath());
                }
                toast(getString(R.string.toast_ca_saved_fmt, parsed.size()));
            } else if (requestCode == REQ_IMPORT_INI) {
                byte[] raw = SafModern.readUriBytes(this, data, ConfigStore.MAX_FILE_BYTES);
                importIniText(new String(raw, UTF8));
            }
        } catch (Exception e) {
            toast(getString(R.string.toast_file_read_error_fmt, e.getMessage()));
        }
    }

    /* D5: Warn about unsupported WireGuard tunnel, ignore it, preserve INI keys untouched. */
    private void beginConnectFlow(final Profile p) {
        if (p.hasWireGuardTunnel()) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.dlg_wg_title)
                    .setMessage(getString(R.string.dlg_wg_msg_fmt, p.host, p.port))
                    .setNegativeButton(R.string.btn_cancel, null)
                    .setPositiveButton(R.string.btn_connect_direct, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            showAuthDialog(p);
                        }
                    })
                    .show();
            return;
        }
        showAuthDialog(p);
    }

    /** Set by the viewer. Not an Intent extra: this activity is exported and other apps can start it. */
    private static Profile againProfile;
    private static boolean againOpenAccess;

    static void requestReconnect(SpiceSession lost) {
        againProfile = lost.profile;
        againOpenAccess = lost.openAccess;
    }

    @Override
    protected void onResume() {
        super.onResume();
        Profile p = againProfile;
        againProfile = null;
        if (p != null) connectAgain(p, againOpenAccess);
    }

    private void connectAgain(Profile p, boolean openAccess) {
        if (openAccess) startConnect(p, "", new char[0], null, null);
        else showAuthDialog(p);
    }

    private void showAuthDialog(Profile chosen) {
        Profile p = chosen.copy();
        VaultRecord saved = vault == null ? null : vault.find(p);
        if (saved != null) showPinDialog(p, saved, null); else showPasswordDialog(p);
    }

    private String describe(Profile p) {
        return p.name + "\n" + p.host + ":" + p.port + " · "
                + getString(p.useTls ? R.string.auth_tls_badge : R.string.auth_plain_badge);
    }

    private void showPinDialog(final Profile p, final VaultRecord saved, String problem) {
        LinearLayout manage = new LinearLayout(this);
        Button change = UiTheme.makeButton(this, pal, getString(R.string.btn_change_pin), 0);
        Button forget = UiTheme.makeButton(this, pal, getString(R.string.btn_forget_password), 2);
        manage.addView(change, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        addWithMargin(manage, forget, UiTheme.dp(this, 4), 0, 0, 0);
        final AlertDialog dlg = PinDialog.show(this, pal, getString(R.string.dlg_pin_title), describe(p), problem,
                getString(R.string.btn_connect), getString(R.string.btn_type_password), new Runnable() {
                    @Override public void run() { showPasswordDialog(p); }
                }, manage, new PinDialog.Listener() {
                    @Override public void onPin(char[] pin) { openSaved(p, saved, pin, false); }
                    @Override public void onCancel() {}
                });
        secretDialog = dlg;
        change.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                askCurrentPin(p, saved);
            }
        });
        forget.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                new AlertDialog.Builder(ConnectionsActivity.this)
                        .setTitle(R.string.btn_forget_password)
                        .setMessage(getString(R.string.dlg_forget_msg_fmt, p.name))
                        .setNegativeButton(R.string.btn_cancel, null)
                        .setPositiveButton(R.string.btn_delete, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                vault.delete(p);
                                rebuildKeepingDraft();
                            }
                        })
                        .show();
            }
        });
    }

    private void askCurrentPin(final Profile p, final VaultRecord saved) {
        secretDialog = PinDialog.show(this, pal, getString(R.string.dlg_pin_current_title), describe(p), null,
                getString(R.string.btn_ok), null, null, null, new PinDialog.Listener() {
                    @Override public void onPin(char[] pin) { openSaved(p, saved, pin, true); }
                    @Override public void onCancel() {}
                });
    }

    /** Opens the saved password off the UI thread, then connects or, for a PIN change, asks for the new PIN. */
    private void openSaved(final Profile p, final VaultRecord saved, final char[] pin, final boolean changePin) {
        final ProgressDialog pd = ProgressDialog.show(this, null, getString(R.string.pin_checking), true, false);
        final int started = visit;
        new Thread(new Runnable() {
            @Override public void run() {
                VaultRecord.Secret opened = null;
                Exception failure = null;
                long t0 = System.nanoTime();
                try {
                    opened = vault.open(pin, p, System.currentTimeMillis());
                } catch (Exception e) {
                    failure = e;
                } finally {
                    Arrays.fill(pin, '\0');
                }
                logRing.append("PIN check took " + (System.nanoTime() - t0) / 1000000L + " ms");
                final VaultRecord.Secret secret = opened;
                final Exception ex = failure;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        dismissQuietly(pd);
                        if (started != visit || isFinishing()) {
                            if (secret != null) secret.wipe();
                        } else if (secret == null) {
                            showOpenFailure(p, saved, ex);
                        } else if (changePin) {
                            askNewPin(p, null, false, new NewPin() {
                                @Override public void onPin(char[] fresh) { changePin(p, saved, secret, fresh); }
                                @Override public void onSkip() { secret.wipe(); }
                                @Override public void onCancel() { secret.wipe(); }
                            });
                        } else {
                            startConnect(p, secret.username, secret.password, null, saved);
                        }
                    }
                });
            }
        }).start();
    }

    private void showOpenFailure(final Profile p, VaultRecord saved, Exception ex) {
        if (ex instanceof VaultRecord.WrongPinException) {
            long wait = vault.waitMs(p, System.currentTimeMillis());
            showPinDialog(p, saved, wait > 0L ? waitText(wait) : getString(R.string.pin_wrong));
        } else if (ex instanceof VaultStore.DelayException) {
            showPinDialog(p, saved, waitText(((VaultStore.DelayException) ex).waitMs));
        } else {
            boolean lost = ex instanceof DeviceKeys.KeyLostException;
            logRing.append("Saved password not opened: " + ex.getClass().getSimpleName());
            offerTyping(p, getString(lost ? R.string.vault_key_lost : R.string.vault_open_failed));
        }
    }

    private String waitText(long ms) {
        return getString(R.string.pin_wait_fmt, (int) ((ms + 999L) / 1000L));
    }

    private void offerTyping(final Profile p, String why) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_saved_unusable_title)
                .setMessage(why)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_type_password, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showPasswordDialog(p); }
                })
                .show();
    }

    private void changePin(final Profile p, final VaultRecord saved, final VaultRecord.Secret secret, final char[] fresh) {
        final ProgressDialog pd = ProgressDialog.show(this, null, getString(R.string.pin_checking), true, false);
        new Thread(new Runnable() {
            @Override public void run() {
                boolean done = false;
                try {
                    vault.save(fresh, p, saved.fingerprint, secret.username, secret.password);
                    done = true;
                } catch (Exception e) {
                    logRing.append("PIN change failed: " + e.getClass().getSimpleName());
                } finally {
                    Arrays.fill(fresh, '\0');
                    secret.wipe();
                }
                final int msg = done ? R.string.toast_pin_changed : R.string.toast_password_not_saved;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        dismissQuietly(pd);
                        toast(getString(msg));
                    }
                });
            }
        }).start();
    }

    private interface NewPin {
        void onPin(char[] pin);
        void onSkip();
        void onCancel();
    }

    /** Asks for a new PIN twice. */
    private void askNewPin(final Profile p, String problem, final boolean canSkip, final NewPin then) {
        String msg = describe(p) + "\n\n" + getString(R.string.pin_new_msg)
                + (p.useTls ? "" : "\n\n" + getString(R.string.pin_plain_warning));
        final Runnable skip = new Runnable() {
            @Override public void run() { then.onSkip(); }
        };
        final String skipLabel = canSkip ? getString(R.string.btn_connect_without_saving) : null;
        secretDialog = PinDialog.show(this, pal, getString(R.string.dlg_pin_new_title), msg, problem,
                getString(R.string.btn_next), skipLabel, skip, null, new PinDialog.Listener() {
                    @Override public void onPin(final char[] first) {
                        secretDialog = PinDialog.show(ConnectionsActivity.this, pal,
                                getString(R.string.dlg_pin_repeat_title), describe(p), null,
                                getString(R.string.btn_ok), null, null, null, new PinDialog.Listener() {
                                    @Override public void onPin(char[] second) {
                                        boolean same = Arrays.equals(first, second);
                                        Arrays.fill(second, '\0');
                                        if (same) {
                                            then.onPin(first);
                                        } else {
                                            Arrays.fill(first, '\0');
                                            askNewPin(p, getString(R.string.pin_mismatch), canSkip, then);
                                        }
                                    }
                                    @Override public void onCancel() {
                                        Arrays.fill(first, '\0');
                                        then.onCancel();
                                    }
                                });
                    }
                    @Override public void onCancel() { then.onCancel(); }
                });
    }

    /** The checkbox that saves the typed password, or a line that says why this connection has none. */
    private CheckBox addSaveOption(LinearLayout box, Profile p) {
        if (vault == null) return null;
        Profile listed = findProfile(p.name);
        boolean isListed = listed != null && listed.host.equalsIgnoreCase(p.host)
                && listed.port == p.port && listed.useTls == p.useTls;
        if (!VaultPolicy.canStore(p) || !isListed) {
            box.addView(UiTheme.makeLabel(this, pal, getString(VaultPolicy.canStore(p)
                    ? R.string.save_needs_profile : R.string.save_needs_tls), true, 12, false), matchWrap(0, 0));
            return null;
        }
        final CheckBox chk = new CheckBox(this);
        chk.setText(vault.find(p) == null ? R.string.chk_save_password : R.string.chk_replace_password);
        chk.setTextColor(pal.fg);
        chk.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!chk.isChecked()) return;
                if (!VaultKeysModern.hasScreenLock(ConnectionsActivity.this)) {
                    chk.setChecked(false);
                    toast(getString(R.string.save_needs_screen_lock));
                    return;
                }
                if (vaultProbed) return;
                chk.setEnabled(false);
                new Thread(new Runnable() {
                    @Override public void run() {
                        final boolean ok = VaultKeys.deviceCanProtect();
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                vaultProbed = ok;
                                chk.setEnabled(true);
                                if (!ok) {
                                    chk.setChecked(false);
                                    toast(getString(R.string.save_needs_hardware));
                                }
                            }
                        });
                    }
                }).start();
            }
        });
        box.addView(chk, matchWrap(0, 0));
        return chk;
    }

    private void showPasswordDialog(final Profile p) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(pal.bg);
        int pad = UiTheme.dp(this, 12);
        box.setPadding(pad, pad, pad, pad);

        String badge = p.useTls ? getString(R.string.auth_tls_badge) : getString(R.string.auth_plain_badge);
        TextView hdr = UiTheme.makeLabel(this, pal, p.host + ":" + p.port + " · " + badge, false, 13, false);
        if (!p.useTls) hdr.setTextColor(pal.danger);
        box.addView(hdr, matchWrap(0, UiTheme.dp(this, 8)));

        final EditText edtPw = UiTheme.makeEdit(this, pal, getString(R.string.hint_password), "");
        edtPw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(edtPw, matchWrap(0, UiTheme.dp(this, 8)));

        final CheckBox chkSasl = new CheckBox(this);
        chkSasl.setText(R.string.chk_sasl_plain);
        chkSasl.setTextColor(pal.fg);
        chkSasl.setEnabled(p.useTls);
        final EditText edtUser = UiTheme.makeEdit(this, pal, getString(R.string.hint_username), "");
        edtUser.setVisibility(View.GONE);
        chkSasl.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                edtUser.setVisibility(chkSasl.isChecked() ? View.VISIBLE : View.GONE);
            }
        });
        box.addView(chkSasl, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(edtUser, matchWrap(0, 0));
        final CheckBox chkSave = addSaveOption(box, p);

        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dlg_auth_title_fmt, p.name))
                .setView(box)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_connect, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        int len = edtPw.getText().length();
                        char[] pw = new char[len];
                        edtPw.getText().getChars(0, len, pw, 0);
                        edtPw.setText("");
                        String user = (chkSasl.isChecked() && p.useTls)
                                ? edtUser.getText().toString().trim() : "";
                        if (chkSave != null && chkSave.isChecked() && vaultProbed && len > 0) {
                            askPinThenConnect(p, user, pw);
                        } else {
                            if (chkSave != null && chkSave.isChecked()) toast(getString(R.string.toast_password_not_saved));
                            startConnect(p, user, pw, null, null);
                        }
                    }
                })
                .show();
    }

    private void askPinThenConnect(final Profile p, final String user, final char[] pw) {
        askNewPin(p, null, true, new NewPin() {
            @Override public void onPin(char[] pin) { startConnect(p, user, pw, pin, null); }
            @Override public void onSkip() { startConnect(p, user, pw, null, null); }
            @Override public void onCancel() { Arrays.fill(pw, '\0'); }
        });
    }

    /**
     * The attempt owns pwChars and savePin and wipes both.
     * @param savePin saves the password under this PIN once every channel is in; null does not save
     * @param saved   the record the password came from, or null when it was typed
     */
    private void startConnect(Profile p, String username, char[] pwChars, char[] savePin, VaultRecord saved) {
        endAttempt();
        progress = new ProgressDialog(this);
        progress.setTitle(R.string.dlg_connecting_title);
        progress.setMessage(getString(R.string.dlg_connecting_msg_fmt, p.host, p.port));
        progress.setIndeterminate(true);
        progress.setCanceledOnTouchOutside(false);
        progress.setButton(DialogInterface.BUTTON_NEGATIVE, getString(R.string.btn_cancel),
                new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { endAttempt(); }
                });
        progress.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override public void onCancel(DialogInterface d) { endAttempt(); }
        });
        progress.show();
        task = new ConnectTask(app, connectHost, p, username, pwChars, savePin, saved);
        task.start();
    }

    /** Cancels an attempt that still runs. */
    private void endAttempt() {
        if (task != null) task.cancel();
        task = null;
        dismissQuietly(progress);
        progress = null;
    }

    private final ConnectTask.Host connectHost = new ConnectTask.Host() {
        @Override public void onConnected() {
            endAttempt();
            startActivity(new Intent(ConnectionsActivity.this, ViewerActivity.class));
        }

        @Override public void onFailed(final Profile p, String why, final boolean openAccess) {
            endAttempt();
            connectDialog = new AlertDialog.Builder(ConnectionsActivity.this)
                    .setTitle(R.string.dlg_connect_failed)
                    .setMessage(why)
                    .setNegativeButton(R.string.btn_close, null)
                    .setPositiveButton(R.string.btn_retry, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { connectAgain(p, openAccess); }
                    })
                    .show();
        }

        @Override public void onSavedPasswordWithheld(Profile p) {
            endAttempt();
            offerTyping(p, getString(R.string.vault_cert_changed));
        }

        @Override public void onCertificateQuestion(
                Profile p, SpiceTls.PinRequiredException question, ConnectTask.Trust trust) {
            endAttempt();
            showTlsPinDialog(p, question, trust);
        }

        @Override public void onPasswordSaved(boolean saved) {
            toast(getString(saved ? R.string.toast_password_saved : R.string.toast_password_not_saved));
            rebuildKeepingDraft();
        }

        @Override public void connect(Profile p, String username, char[] password, char[] savePin) {
            startConnect(p, username, password, savePin, null);
        }
    };

    private void showTlsPinDialog(
            final Profile p, final SpiceTls.PinRequiredException pinEx, final ConnectTask.Trust trust) {
        int titleId = pinEx.changed ? R.string.dlg_pin_changed_title : R.string.dlg_pin_unknown_title;
        String msg = pinEx.changed
                ? getString(R.string.dlg_pin_changed_msg_fmt, p.host, p.port, pinEx.fingerprint)
                : getString(R.string.dlg_pin_unknown_msg_fmt, pinEx.reason, p.host, p.port, pinEx.fingerprint);
        final boolean[] trusted = new boolean[1];
        connectDialog = new AlertDialog.Builder(this)
                .setTitle(titleId)
                .setMessage(msg)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_trust_save, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { trusted[0] = true; }
                })
                .create();
        // Whatever closes the dialog, the password is used once more or wiped.
        connectDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                if (!trusted[0]) {
                    trust.no();
                    return;
                }
                if (!store.trust(p, pinEx.fingerprint)) toast(getString(R.string.toast_pins_protected));
                trust.yes();
            }
        });
        connectDialog.show();
        TextView tv = (TextView) connectDialog.findViewById(android.R.id.message);
        if (tv != null) {
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        }
    }

    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(pal.bg);
        int p = UiTheme.dp(this, 12);
        box.setPadding(p, p, p, p);

        final CheckBox chkAuto = new CheckBox(this);
        chkAuto.setText(R.string.chk_dex_auto_insets);
        chkAuto.setTextColor(pal.fg);
        chkAuto.setChecked(settings.dexExternal.autoInsets);
        final CheckBox chkImm = new CheckBox(this);
        chkImm.setText(R.string.chk_dex_immersive);
        chkImm.setTextColor(pal.fg);
        chkImm.setChecked(settings.dexExternal.immersive);
        final EditText edtTop = UiTheme.makeEdit(this, pal, "40", String.valueOf(settings.dexExternal.guardTop));
        final EditText edtBot = UiTheme.makeEdit(this, pal, "52", String.valueOf(settings.dexExternal.guardBottom));
        edtTop.setInputType(InputType.TYPE_CLASS_NUMBER);
        edtBot.setInputType(InputType.TYPE_CLASS_NUMBER);

        final CheckBox chkForceRes = new CheckBox(this);
        chkForceRes.setText(R.string.chk_force_resolution);
        chkForceRes.setTextColor(pal.fg);
        chkForceRes.setChecked(settings.forceResolution);
        final EditText edtForceW = UiTheme.makeEdit(this, pal, "1920", String.valueOf(settings.forcedWidth));
        final EditText edtForceH = UiTheme.makeEdit(this, pal, "1080", String.valueOf(settings.forcedHeight));
        edtForceW.setInputType(InputType.TYPE_CLASS_NUMBER);
        edtForceH.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout resRow = new LinearLayout(this);
        resRow.setOrientation(LinearLayout.HORIZONTAL);
        resRow.setGravity(Gravity.CENTER_VERTICAL);
        resRow.addView(edtForceW, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        resRow.addView(UiTheme.makeLabel(this, pal, " \u00D7 ", false, 14, true),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        resRow.addView(edtForceH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final CheckBox chkTlsDef = new CheckBox(this);
        chkTlsDef.setText(R.string.chk_default_tls);
        chkTlsDef.setTextColor(pal.fg);
        chkTlsDef.setChecked(settings.defaultTls);

        final CheckBox chkCrosshair = new CheckBox(this);
        chkCrosshair.setText(R.string.chk_local_crosshair_cursor);
        chkCrosshair.setTextColor(pal.fg);
        chkCrosshair.setChecked(settings.localCrosshairCursor);

        final CheckBox chkStreamReport = new CheckBox(this);
        chkStreamReport.setText(R.string.chk_stream_report);
        chkStreamReport.setTextColor(pal.fg);
        chkStreamReport.setChecked(settings.streamReport);

        final ThemeMode[] chosenTheme = new ThemeMode[] { settings.themeMode };
        final Button btnTheme = UiTheme.makeButton(this, pal, getString(R.string.btn_theme_fmt, chosenTheme[0].key()), 0);
        btnTheme.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (chosenTheme[0] == ThemeMode.SYSTEM) chosenTheme[0] = ThemeMode.LIGHT;
                else if (chosenTheme[0] == ThemeMode.LIGHT) chosenTheme[0] = ThemeMode.DARK;
                else chosenTheme[0] = ThemeMode.SYSTEM;
                btnTheme.setText(getString(R.string.btn_theme_fmt, chosenTheme[0].key()));
            }
        });

        final CheckBox chkAudioPb = new CheckBox(this);
        chkAudioPb.setText(R.string.chk_audio_playback);
        chkAudioPb.setTextColor(pal.fg);
        chkAudioPb.setChecked(settings.audioPlaybackEnabled);
        final CheckBox chkAudioRec = new CheckBox(this);
        chkAudioRec.setText(R.string.chk_audio_record);
        chkAudioRec.setTextColor(pal.fg);
        chkAudioRec.setChecked(settings.audioRecordEnabled);
        chkAudioRec.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (chkAudioRec.isChecked() && Build.VERSION.SDK_INT >= 23
                        && !PermissionModern.hasRecordAudio(ConnectionsActivity.this)) {
                    PermissionModern.requestRecordAudio(ConnectionsActivity.this, REQ_PERM_RECORD_AUDIO);
                }
            }
        });
        final CheckBox chkWebDav = new CheckBox(this);
        chkWebDav.setText(R.string.chk_webdav_enabled);
        chkWebDav.setTextColor(pal.fg);
        chkWebDav.setChecked(settings.webdavEnabled);
        final CheckBox chkWebDavRo = new CheckBox(this);
        chkWebDavRo.setText(R.string.chk_webdav_readonly);
        chkWebDavRo.setTextColor(pal.fg);
        chkWebDavRo.setChecked(settings.webdavReadonly);
        final EditText edtWebDavDir = UiTheme.makeEdit(
                this, pal, getString(R.string.hint_webdav_dir),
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
                this, pal, getString(R.string.btn_pref_comp_fmt, compChoices[compIdx[0]]), 0);
        btnComp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                compIdx[0] = (compIdx[0] + 1) % compChoices.length;
                btnComp.setText(getString(R.string.btn_pref_comp_fmt, compChoices[compIdx[0]]));
            }
        });

        final String[] kbChoices = new String[] { "auto", "direct" };
        final int[] kbIdx = new int[] { "direct".equals(settings.keyboardMode) ? 1 : 0 };
        final Button btnKbMode = UiTheme.makeButton(
                this, pal, getString(R.string.btn_kb_mode_fmt, kbChoices[kbIdx[0]]), 0);
        btnKbMode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                kbIdx[0] = (kbIdx[0] + 1) % kbChoices.length;
                btnKbMode.setText(getString(R.string.btn_kb_mode_fmt, kbChoices[kbIdx[0]]));
            }
        });

        final CheckBox chkFileXfer = new CheckBox(this);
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
                this, pal, getString(R.string.btn_dl_policy_fmt, dlChoices[dlIdx[0]]), 0);
        btnDlPolicy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlIdx[0] = (dlIdx[0] + 1) % dlChoices.length;
                btnDlPolicy.setText(getString(R.string.btn_dl_policy_fmt, dlChoices[dlIdx[0]]));
            }
        });

        box.addView(btnTheme, matchWrap(0, UiTheme.dp(this, 6)));
        box.addView(btnComp, matchWrap(0, UiTheme.dp(this, 6)));
        box.addView(btnKbMode, matchWrap(0, UiTheme.dp(this, 6)));
        box.addView(chkTlsDef, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkCrosshair, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkStreamReport, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkFileXfer, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(btnDlPolicy, matchWrap(0, UiTheme.dp(this, 8)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.guest_resolution_heading), false, 14, true),
                matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkForceRes, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(UiTheme.makeLabel(this, pal,
                getString(R.string.label_res_width) + " \u00D7 " + getString(R.string.label_res_height),
                true, 12, false));
        box.addView(resRow, matchWrap(0, UiTheme.dp(this, 8)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.dex_margins_heading), false, 14, true),
                matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkAuto, matchWrap(0, UiTheme.dp(this, 2)));
        box.addView(chkImm, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_guard_top), true, 12, false));
        box.addView(edtTop, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_guard_bottom), true, 12, false));
        box.addView(edtBot, matchWrap(0, UiTheme.dp(this, 8)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.audio_webdav_heading), false, 14, true),
                matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(chkAudioPb, matchWrap(0, UiTheme.dp(this, 2)));
        box.addView(chkAudioRec, matchWrap(0, UiTheme.dp(this, 2)));
        box.addView(chkWebDav, matchWrap(0, UiTheme.dp(this, 2)));
        box.addView(chkWebDavRo, matchWrap(0, UiTheme.dp(this, 4)));
        box.addView(UiTheme.makeLabel(this, pal, getString(R.string.label_webdav_dir), true, 12, false));
        box.addView(edtWebDavDir, matchWrap(0, 0));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(pal.bg);
        sv.addView(box);

        new AlertDialog.Builder(this)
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
                        saveConfig();
                        buildUi();
                    }
                })
                .show();
    }

    /** Invoked by Android 6.0+ (API 23+); no @Override/super since floor compiles vs android-19. */
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERM_RECORD_AUDIO) {
            boolean ok = grantResults != null && grantResults.length > 0 && grantResults[0] == 0;
            if (!ok) {
                settings.audioRecordEnabled = false;
                saveConfig();
                toast(getString(R.string.toast_mic_perm_denied));
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void showLogDialog() {
        final String text = logRing.snapshotText();
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(pal.fg);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        int p = UiTheme.dp(this, 10);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(pal.bg);
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_log_title)
                .setView(sv)
                .setNeutralButton(R.string.btn_clear, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { logRing.clear(); }
                })
                .setNegativeButton(R.string.btn_copy, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        android.text.ClipboardManager cm =
                                (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setText(text);
                            toast(getString(R.string.toast_log_copied));
                        }
                    }
                })
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    private Profile findProfile(String name) {
        if (name == null) return null;
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).name.equals(name)) return profiles.get(i);
        }
        return null;
    }

    private LinearLayout.LayoutParams matchWrap(int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        lp.bottomMargin = bottom;
        return lp;
    }

    private void addWithMargin(LinearLayout parent, View child, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        parent.addView(child, lp);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static void dismissQuietly(ProgressDialog pd) {
        if (pd != null) {
            try {
                pd.dismiss();
            } catch (IllegalArgumentException windowGone) {
                /* the screen it belonged to is gone */
            }
        }
    }
}
