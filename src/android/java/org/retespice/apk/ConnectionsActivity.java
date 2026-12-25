/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.ActivityManager;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.reteget.core.tls.CertificatePolicy;
import org.reteget.core.tls.TlsConnection;
import org.reteget.core.tls.X509Cert;
import org.retespice.core.AtomicFiles;
import org.retespice.core.AppPalette;
import org.retespice.core.ThemeMode;
import org.retespice.core.Version;
import org.retespice.core.config.ConfigStore;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.config.TlsPinStore;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.input.InputsState;
import org.retespice.core.proto.PemCerts;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.proto.SpiceTls;
import org.retespice.core.proto.Watchdog;
import org.retespice.core.vault.DeviceKeys;
import org.retespice.core.vault.VaultPolicy;
import org.retespice.core.vault.VaultRecord;
import org.retespice.core.vault.VaultStore;
import org.retespice.core.video.VideoNegotiator;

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
    private static final int MAX_PEM_BYTES = 256 * 1024;

    private final LogRing logRing = new LogRing(512);
    private final List<Profile> profiles = new ArrayList<Profile>();
    private final List<String> keptSections = new ArrayList<String>();
    private final Set<String> droppedKept = new HashSet<String>();
    private GlobalSettings settings = new GlobalSettings();
    private String originalIniText = "";
    private boolean iniLoadFailed = false;
    private TlsPinStore pinStore = new TlsPinStore();
    private boolean pinsLoadFailed;
    private List<X509Cert> bundledRoots = new ArrayList<X509Cert>();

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
        loadBundledRoots();
        loadConfig();
        loadPins();
        vault = VaultKeys.store(this);
        logRing.append(Version.displayTitle() + " started (Android " + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT + ")");
        buildUi();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        buildUi();
    }

    @Override
    protected void onStop() {
        visit++;
        if (secretDialog != null) {
            secretDialog.dismiss();
            secretDialog = null;
        }
        super.onStop();
    }

    private File iniFile() {
        return new File(getFilesDir(), "retespice.ini");
    }

    private File pinsFile() {
        return new File(getFilesDir(), "tls_pins.txt");
    }

    private void loadBundledRoots() {
        InputStream in = null;
        try {
            in = getResources().openRawResource(R.raw.trusted_roots);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            bundledRoots = PemCerts.parsePemCertificates(out.toByteArray());
            logRing.append("Loaded " + bundledRoots.size() + " bundled root CA certificates");
        } catch (Exception e) {
            logRing.append("Failed to load bundled roots: " + e.getMessage());
        } finally {
            closeQuietly(in);
        }
    }

    private void loadConfig() {
        File f = iniFile();
        profiles.clear();
        keptSections.clear();
        droppedKept.clear();
        iniLoadFailed = false;
        if (!f.exists()) {
            settings = new GlobalSettings();
            originalIniText = "";
            return;
        }
        try {
            String text = readFileUtf8(f, ConfigStore.MAX_FILE_BYTES);
            ConfigStore.ParseResult pr = ConfigStore.parseKeep(text);
            profiles.addAll(pr.profiles);
            keptSections.addAll(pr.keptUnreadableSections);
            settings = pr.settings;
            originalIniText = pr.originalText;
            if (!profiles.isEmpty() && selectedName == null) {
                selectedName = profiles.get(0).name;
            }
        } catch (Exception e) {
            iniLoadFailed = true;
            logRing.append("INI load error (file protected from overwrite): " + e.getMessage());
        }
    }

    private boolean saveConfig() {
        if (iniLoadFailed) {
            toast(getString(R.string.toast_ini_protected));
            return false;
        }
        try {
            String updated = originalIniText.length() == 0
                    ? ConfigStore.formatNew(profiles, settings)
                    : ConfigStore.updateInPlace(originalIniText, profiles, settings, droppedKept);
            AtomicFiles.write(iniFile(), updated.getBytes(UTF8), true);
            originalIniText = updated;
            droppedKept.clear();
            return true;
        } catch (Exception e) {
            logRing.append("INI save failed: " + e.getMessage());
            toast(getString(R.string.toast_save_failed_fmt, e.getMessage()));
            return false;
        }
    }

    /** After an edit that reached the disk: drops saved passwords whose connection is gone or changed its server. */
    private void saveEditedProfiles(Profile renamedFrom, Profile renamedTo) {
        if (!saveConfig() || vault == null) return;
        try {
            if (renamedFrom != null) vault.rename(renamedFrom, renamedTo);
        } catch (IOException e) {
            logRing.append("Vault rename failed: " + e.getMessage());
        }
        if (vault.prune(profiles) > 0) toast(getString(R.string.toast_vault_dropped));
    }

    private void loadPins() {
        File f = pinsFile();
        if (!f.exists()) {
            pinStore = new TlsPinStore();
            return;
        }
        try {
            pinStore = TlsPinStore.parse(readFileUtf8(f, 256 * 1024));
        } catch (Exception e) {
            /* Kept on disk: overwriting it would make changed certificates look like new servers. */
            pinsLoadFailed = true;
            pinStore = new TlsPinStore();
            logRing.append("TLS pin store load error (file protected from overwrite): " + e.getMessage());
            toast(getString(R.string.toast_pins_protected));
        }
    }

    private void savePins() {
        if (pinsLoadFailed) {
            toast(getString(R.string.toast_pins_protected));
            return;
        }
        try {
            AtomicFiles.write(pinsFile(), pinStore.format().getBytes(UTF8), true);
        } catch (Exception e) {
            logRing.append("TLS pin store save error: " + e.getMessage());
            toast(getString(R.string.toast_save_failed_fmt, e.getMessage()));
        }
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
                if (p != null) upsertProfile(p, null);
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

        if (profiles.isEmpty() && keptSections.isEmpty()) {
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

        for (int i = 0; i < keptSections.size(); i++) {
            final String k = keptSections.get(i);
            LinearLayout card = UiTheme.makeCard(this, pal);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(UiTheme.makeLabel(this, pal, getString(R.string.unreadable_section_fmt, k), false, 13, false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button btnRm = UiTheme.makeButton(this, pal, getString(R.string.btn_delete), 2);
            btnRm.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    keptSections.remove(k);
                    droppedKept.add(k);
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

        new AlertDialog.Builder(this)
                .setTitle(existing == null ? R.string.dlg_add_title : R.string.dlg_edit_title)
                .setView(sv)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_save, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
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
                        if (err != null) {
                            toast(err);
                            return;
                        }
                        if (existing != null && !existing.name.equals(np.name)) {
                            profiles.remove(existing);
                            upsertProfile(np, existing);
                            return;
                        }
                        upsertProfile(np, null);
                    }
                })
                .show();
    }

    private void upsertProfile(Profile np, Profile renamedFrom) {
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).name.equalsIgnoreCase(np.name)) {
                profiles.set(i, np);
                selectedName = np.name;
                saveEditedProfiles(renamedFrom, np);
                buildUi();
                toast(getString(R.string.toast_saved_fmt, np.name));
                return;
            }
        }
        if (profiles.size() >= Profile.MAX_PROFILES) {
            toast(getString(R.string.toast_max_profiles_fmt, Profile.MAX_PROFILES));
            return;
        }
        profiles.add(np);
        selectedName = np.name;
        saveEditedProfiles(renamedFrom, np);
        buildUi();
        toast(getString(R.string.toast_saved_fmt, np.name));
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

    /** Writes the new order first; the list changes only when the file did. */
    private void moveProfile(Profile p, int dir) {
        if (iniLoadFailed) {
            toast(getString(R.string.toast_ini_protected));
            return;
        }
        try {
            String current = originalIniText.length() == 0
                    ? ConfigStore.formatNew(profiles, settings)
                    : ConfigStore.updateInPlace(originalIniText, profiles, settings, droppedKept);
            String moved = ConfigStore.moveProfile(current, p.name, dir);
            List<Profile> order = ConfigStore.parseKeep(moved).profiles;
            AtomicFiles.write(iniFile(), moved.getBytes(UTF8), true);
            originalIniText = moved;
            droppedKept.clear();
            profiles.clear();
            profiles.addAll(order);
        } catch (Exception e) {
            logRing.append("INI save failed: " + e.getMessage());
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
        Set<String> kept = new HashSet<String>(keptSections);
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
            SafModern.launchOpenDocument(this, REQ_PICK_CA, "*/*");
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
                    SafModern.launchOpenDocument(ConnectionsActivity.this, REQ_IMPORT_INI, "*/*");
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
        try {
            ConfigStore.ParseResult pr = ConfigStore.parseKeep(text);
            int added = 0;
            for (int i = 0; i < pr.profiles.size(); i++) {
                Profile np = pr.profiles.get(i);
                boolean replaced = false;
                for (int j = 0; j < profiles.size(); j++) {
                    if (profiles.get(j).name.equalsIgnoreCase(np.name)) {
                        profiles.set(j, np);
                        replaced = true;
                        break;
                    }
                }
                if (!replaced && profiles.size() < Profile.MAX_PROFILES) {
                    profiles.add(np);
                }
                added++;
            }
            if (originalIniText.length() == 0) {
                originalIniText = text;
            }
            saveEditedProfiles(null, null);
            buildUi();
            logRing.append("Imported " + added + " profile(s) from INI");
            toast(getString(R.string.toast_imported_fmt, added));
        } catch (Exception e) {
            toast(getString(R.string.toast_import_failed_fmt, e.getMessage()));
        }
    }

    @SuppressWarnings("deprecation")
    private void exportIniToClipboard() {
        String text = originalIniText.length() == 0
                ? ConfigStore.formatNew(profiles, settings)
                : ConfigStore.updateInPlace(originalIniText, profiles, settings, droppedKept);
        android.text.ClipboardManager cm =
                (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setText(text);
            toast(getString(R.string.toast_exported));
        } else {
            toast(getString(R.string.toast_clipboard_unavailable));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || Build.VERSION.SDK_INT < 19) return;
        try {
            if (requestCode == REQ_PICK_CA) {
                byte[] pem = SafModern.readUriBytes(this, data, MAX_PEM_BYTES);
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
        if (openAccess) startLinkWorker(p.copy(), "", new char[0], null, null);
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
                            startLinkWorker(p, secret.username, secret.password, null, saved);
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
                            startLinkWorker(p, user, pw, null, null);
                        }
                    }
                })
                .show();
    }

    private void askPinThenConnect(final Profile p, final String user, final char[] pw) {
        askNewPin(p, null, true, new NewPin() {
            @Override public void onPin(char[] pin) { startLinkWorker(p, user, pw, pin, null); }
            @Override public void onSkip() { startLinkWorker(p, user, pw, null, null); }
            @Override public void onCancel() { Arrays.fill(pw, '\0'); }
        });
    }

    /** An optional channel may fail, but not because another server answered. */
    private static void stopIfOtherServer(Exception ex) throws Exception {
        if (SpiceTls.isCertBindingFailure(ex)) throw ex;
    }

    /**
     * Owns pwChars and savePin and clears both.
     * @param savePin saves the password under this PIN once every channel is in; null does not save
     * @param saved   the record the password came from, or null when it was typed
     */
    private void startLinkWorker(final Profile p, final String username, final char[] pwChars,
                                 final char[] savePin, final VaultRecord saved) {
        final SpiceTls.CertBinding certs = !p.useTls || savePin == null && saved == null ? null
                : new SpiceTls.CertBinding(saved == null ? null : saved.fingerprint);
        final ProgressDialog pd = ProgressDialog.show(
                this,
                getString(R.string.dlg_connecting_title),
                getString(R.string.dlg_connecting_msg_fmt, p.host, p.port),
                true, false);
        final ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        final int heapMb = am != null ? am.getMemoryClass() : 64;
        final DisplayBudget budget = DisplayBudget.forHeapMb(heapMb);
        new Thread(new Runnable() {
            @Override public void run() {
                SpiceChannel mainCh = null;
                SpiceChannel dispCh = null;
                SpiceChannel inputsCh = null;
                SpiceChannel cursorCh = null;
                SpiceChannel playbackCh = null;
                SpiceChannel recordCh = null;
                SpiceChannel webdavCh = null;
                boolean handedOff = false;
                try {
                    List<X509Cert> anchors = p.useTls ? loadAnchorsForProfile(p) : null;
                    String pin = p.useTls ? pinStore.get(p.host, p.port) : null;
                    SpiceChannel.SpiceTransport mainTr = p.useTls
                            ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                    SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, true), certs))
                            : SpiceChannel.openTcp(p.host, p.port, 8000);

                    mainCh = new SpiceChannel(mainTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_MAIN));
                    SpiceChannel.HandshakeOptions mainOpts = new SpiceChannel.HandshakeOptions();
                    mainOpts.connectionId = 0;
                    mainOpts.channelType = SpiceProto.CH_MAIN;
                    mainOpts.channelCaps = (1 << SpiceProto.MAIN_CAP_AGENT_CONNECTED_TOKENS);
                    mainOpts.username = username;
                    mainOpts.passwordChars = pwChars;
                    mainOpts.useTls = p.useTls;
                    mainCh.handshake(mainOpts);

                    SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
                    final SpiceChannel.MainInit[] initHolder = new SpiceChannel.MainInit[1];
                    final SpiceChannel.ChannelId[][] chListHolder = new SpiceChannel.ChannelId[1][];
                    boolean attachedSent = false;

                    Watchdog initLimit = new Watchdog(mainCh, SpiceProto.HANDSHAKE_LIMIT_MS);
                    try {
                        for (int step = 0; step < 12 && (initHolder[0] == null || chListHolder[0] == null); step++) {
                            byte[] body = mainCh.readMsg(hdr);
                            mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                                @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                                    if (type == SpiceProto.MSG_MAIN_INIT) {
                                        initHolder[0] = SpiceChannel.parseMainInit(subBody);
                                    } else if (type == SpiceProto.MSG_MAIN_MULTI_MEDIA_TIME
                                            && subBody.length >= 4 && initHolder[0] != null) {
                                        initHolder[0].multiMediaTime = SpiceProto.getU32LE(subBody, 0);
                                        initHolder[0].multiMediaNanos = System.nanoTime();
                                    } else if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) {
                                        chListHolder[0] = SpiceChannel.parseChannelsList(subBody);
                                    }
                                }
                            });
                            if (initHolder[0] != null && !attachedSent) {
                                mainCh.sendAttachChannels();
                                attachedSent = true;
                            }
                        }
                    } finally {
                        initLimit.finish();
                    }
                    if (initHolder[0] == null) {
                        throw new IOException("server did not send MAIN_INIT");
                    }
                    if (!SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_DISPLAY)) {
                        throw new IOException(getString(R.string.toast_no_display_channel));
                    }

                    int videoDecMask = (Build.VERSION.SDK_INT >= 16)
                            ? MediaCodecModern.probeDecodableMask() : 0;
                    logRing.append("[Video] Probed decoders: " + VideoNegotiator.maskText(videoDecMask));

                    SpiceChannel.SpiceTransport dispTr = p.useTls
                            ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                    SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, true), certs))
                            : SpiceChannel.openTcp(p.host, p.port, 8000);
                    dispCh = new SpiceChannel(dispTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_DISPLAY));
                    SpiceChannel.HandshakeOptions dispOpts = new SpiceChannel.HandshakeOptions();
                    dispOpts.connectionId = (int) initHolder[0].sessionId;
                    dispOpts.channelType = SpiceProto.CH_DISPLAY;
                    dispOpts.channelId = 0;
                    dispOpts.channelCaps = VideoNegotiator.displayCaps(videoDecMask, settings.streamReport);
                    dispOpts.username = username;
                    dispOpts.passwordChars = pwChars;
                    dispOpts.useTls = p.useTls;
                    dispCh.handshake(dispOpts);

                    long dCaps = dispCh.channelCaps();
                    logRing.append("[Video] Server display caps=0x" + Long.toHexString(dCaps)
                            + " multi=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_MULTI_CODEC)) != 0L)
                            + " prefVideo=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) != 0L)
                            + " h264=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_CODEC_H264)) != 0L)
                            + " vp9=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_CODEC_VP9)) != 0L)
                            + " vp8=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_CODEC_VP8)) != 0L)
                            + " h265=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_CODEC_H265)) != 0L)
                            + " mjpeg=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_CODEC_MJPEG)) != 0L)
                            + " sized=" + ((dCaps & (1L << SpiceProto.DISPLAY_CAP_SIZED_STREAM)) != 0L));
                    if ((dCaps & (1L << SpiceProto.DISPLAY_CAP_PREF_COMPRESSION)) != 0L) {
                        dispCh.sendPreferredCompression(
                                SpiceProto.imageCompressionFromName(settings.preferredCompression));
                    }
                    if ((dCaps & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) != 0L) {
                        byte[] order = VideoNegotiator.preferenceOrder(videoDecMask, 0);
                        dispCh.sendPreferredVideoCodecs(order);
                        StringBuilder orderSb = new StringBuilder();
                        for (int oi = 0; oi < order.length; oi++) {
                            if (oi > 0) orderSb.append('>');
                            orderSb.append(VideoNegotiator.codecName(order[oi] & 0xFF));
                        }
                        logRing.append("[Video] Preferred codecs, sent once the display starts: " + orderSb.toString());
                    } else {
                        logRing.append("[Video] Server does not advertise PREF_VIDEO_CODEC_TYPE");
                    }
                    dispCh.sendDisplayInit(1, budget.pixmapCachePixels(), 1, budget.glzWindowPixels);

                    if (SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_INPUTS)) {
                        try {
                            SpiceChannel.SpiceTransport inTr = p.useTls
                                    ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                            SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, false), certs))
                                    : SpiceChannel.openTcp(p.host, p.port, 8000);
                            inputsCh = new SpiceChannel(inTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_INPUTS));
                            SpiceChannel.HandshakeOptions inOpts = new SpiceChannel.HandshakeOptions();
                            inOpts.connectionId = (int) initHolder[0].sessionId;
                            inOpts.channelType = SpiceProto.CH_INPUTS;
                            inOpts.channelId = 0;
                            inOpts.username = username;
                            inOpts.passwordChars = pwChars;
                            inOpts.useTls = p.useTls;
                            inputsCh.handshake(inOpts);
                        } catch (Exception ex) {
                            closeQuietly(inputsCh);
                            stopIfOtherServer(ex);
                            inputsCh = null;
                            logRing.append("Inputs channel skipped: " + ex.getMessage());
                        }
                    }

                    if (SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_CURSOR)) {
                        try {
                            SpiceChannel.SpiceTransport cuTr = p.useTls
                                    ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                            SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, false), certs))
                                    : SpiceChannel.openTcp(p.host, p.port, 8000);
                            cursorCh = new SpiceChannel(cuTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_CURSOR));
                            SpiceChannel.HandshakeOptions cuOpts = new SpiceChannel.HandshakeOptions();
                            cuOpts.connectionId = (int) initHolder[0].sessionId;
                            cuOpts.channelType = SpiceProto.CH_CURSOR;
                            cuOpts.channelId = 0;
                            cuOpts.username = username;
                            cuOpts.passwordChars = pwChars;
                            cuOpts.useTls = p.useTls;
                            cursorCh.handshake(cuOpts);
                        } catch (Exception ex) {
                            closeQuietly(cursorCh);
                            stopIfOtherServer(ex);
                            cursorCh = null;
                            logRing.append("Cursor channel skipped: " + ex.getMessage());
                        }
                    }

                    if (settings.audioPlaybackEnabled
                            && SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_PLAYBACK)) {
                        try {
                            int pbCaps = (1 << SpiceProto.PLAYBACK_CAP_VOLUME)
                                    | (1 << SpiceProto.PLAYBACK_CAP_LATENCY);
                            if (Build.VERSION.SDK_INT >= 21 && OpusModern.probeOpusDecoder()) {
                                pbCaps |= (1 << SpiceProto.PLAYBACK_CAP_OPUS);
                            }
                            SpiceChannel.SpiceTransport pbTr = p.useTls
                                    ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                            SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, false), certs))
                                    : SpiceChannel.openTcp(p.host, p.port, 8000);
                            playbackCh = new SpiceChannel(pbTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_PLAYBACK));
                            SpiceChannel.HandshakeOptions pbOpts = new SpiceChannel.HandshakeOptions();
                            pbOpts.connectionId = (int) initHolder[0].sessionId;
                            pbOpts.channelType = SpiceProto.CH_PLAYBACK;
                            pbOpts.channelId = 0;
                            pbOpts.channelCaps = pbCaps;
                            pbOpts.username = username;
                            pbOpts.passwordChars = pwChars;
                            pbOpts.useTls = p.useTls;
                            playbackCh.handshake(pbOpts);
                        } catch (Exception ex) {
                            closeQuietly(playbackCh);
                            stopIfOtherServer(ex);
                            playbackCh = null;
                            logRing.append("Playback channel skipped: " + ex.getMessage());
                        }
                    }

                    boolean canRec = (Build.VERSION.SDK_INT < 23)
                            || PermissionModern.hasRecordAudio(ConnectionsActivity.this);
                    if (settings.audioRecordEnabled && canRec
                            && SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_RECORD)) {
                        try {
                            SpiceChannel.SpiceTransport rcTr = p.useTls
                                    ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                            SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, false), certs))
                                    : SpiceChannel.openTcp(p.host, p.port, 8000);
                            recordCh = new SpiceChannel(rcTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_RECORD));
                            SpiceChannel.HandshakeOptions rcOpts = new SpiceChannel.HandshakeOptions();
                            rcOpts.connectionId = (int) initHolder[0].sessionId;
                            rcOpts.channelType = SpiceProto.CH_RECORD;
                            rcOpts.channelId = 0;
                            rcOpts.channelCaps = (1 << SpiceProto.RECORD_CAP_VOLUME);
                            rcOpts.username = username;
                            rcOpts.passwordChars = pwChars;
                            rcOpts.useTls = p.useTls;
                            recordCh.handshake(rcOpts);
                        } catch (Exception ex) {
                            closeQuietly(recordCh);
                            stopIfOtherServer(ex);
                            recordCh = null;
                            logRing.append("Record channel skipped: " + ex.getMessage());
                        }
                    }

                    File sharedDir = null;
                    if (settings.webdavEnabled
                            && SpiceChannel.channelOffered(chListHolder[0], SpiceProto.CH_WEBDAV)) {
                        try {
                            sharedDir = (settings.webdavDir != null && settings.webdavDir.trim().length() > 0)
                                    ? new File(settings.webdavDir.trim())
                                    : new File(getFilesDir(), "shared");
                            if (!sharedDir.exists()) sharedDir.mkdirs();
                            SpiceChannel.SpiceTransport wdTr = p.useTls
                                    ? SpiceTls.connectTransport(p.host, p.port, 8000,
                                            SpiceTls.bind(SpiceTls.createPolicy(anchors, null, pin, false), certs))
                                    : SpiceChannel.openTcp(p.host, p.port, 8000);
                            webdavCh = new SpiceChannel(wdTr, SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_WEBDAV));
                            SpiceChannel.HandshakeOptions wdOpts = new SpiceChannel.HandshakeOptions();
                            wdOpts.connectionId = (int) initHolder[0].sessionId;
                            wdOpts.channelType = SpiceProto.CH_WEBDAV;
                            wdOpts.channelId = 0;
                            wdOpts.username = username;
                            wdOpts.passwordChars = pwChars;
                            wdOpts.useTls = p.useTls;
                            webdavCh.handshake(wdOpts);
                        } catch (Exception ex) {
                            closeQuietly(webdavCh);
                            stopIfOtherServer(ex);
                            webdavCh = null;
                            logRing.append("WebDAV channel skipped: " + ex.getMessage());
                        }
                    }
                    if (savePin != null) {
                        boolean kept = false;
                        try {
                            vault.save(savePin, p, certs == null ? "" : certs.fingerprint(), username, pwChars);
                            kept = true;
                        } catch (Exception ex) {
                            logRing.append("Password not saved: " + ex.getClass().getSimpleName());
                        }
                        final int note = kept ? R.string.toast_password_saved : R.string.toast_password_not_saved;
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                toast(getString(note));
                                rebuildKeepingDraft();
                            }
                        });
                    }
                    boolean openAccess = pwChars.length == 0 && username.length() == 0;
                    Arrays.fill(pwChars, '\0');

                    boolean sentMouseModeReq = false;
                    if (InputsState.shouldRequestClientMouse(
                            initHolder[0].supportedMouseModes, initHolder[0].currentMouseMode)) {
                        try {
                            mainCh.sendMouseModeRequest(SpiceProto.MOUSE_MODE_CLIENT);
                            sentMouseModeReq = true;
                        } catch (IOException ignored) {}
                    }

                    final Runnable persist = new Runnable() {
                        @Override public void run() {
                            runOnUiThread(new Runnable() {
                                @Override public void run() { saveConfig(); }
                            });
                        }
                    };
                    final SpiceSession session = new SpiceSession(
                            p.copy(), settings, logRing, budget, mainCh, dispCh, inputsCh, cursorCh,
                            playbackCh, recordCh, webdavCh, sharedDir,
                            initHolder[0], chListHolder[0], persist,
                            videoDecMask, new File(getFilesDir(), "received"));
                    if (sentMouseModeReq) session.inputs.clientMouseRequested();
                    session.openAccess = openAccess;
                    handedOff = true;
                    SpiceSession.setActive(session);
                    session.start();
                    logRing.append("Connected " + p.name + " (" + dispCh.tlsSummary()
                            + ", auth=" + mainCh.authMech()
                            + ", inputs=" + (inputsCh != null)
                            + ", cursor=" + (cursorCh != null)
                            + ", playback=" + (playbackCh != null)
                            + ", record=" + (recordCh != null)
                            + ", webdav=" + (webdavCh != null)
                            + ", heap=" + heapMb + "MB)");

                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            dismissQuietly(pd);
                            Intent intent = new Intent(ConnectionsActivity.this, ViewerActivity.class);
                            startActivity(intent);
                        }
                    });
                } catch (final Throwable ex) {
                    final SpiceTls.PinRequiredException pinEx = SpiceTls.findPinException(ex);
                    if (saved != null && (pinEx != null || SpiceTls.isCertBindingFailure(ex))) {
                        logRing.append("Saved password withheld: certificate of " + p.host + ":" + p.port + " changed");
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                dismissQuietly(pd);
                                if (!isFinishing()) offerTyping(p, getString(R.string.vault_cert_changed));
                            }
                        });
                        return;
                    }
                    if (pinEx != null) {
                        final char[] retryPin = savePin == null ? null : savePin.clone();
                        final char[] retryPw = pwChars.clone();
                        Arrays.fill(pwChars, '\0');
                        logRing.append("TLS cert prompt for " + p.host + ":" + p.port + " changed=" + pinEx.changed);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                dismissQuietly(pd);
                                showTlsPinDialog(p, username, retryPw, retryPin, pinEx);
                            }
                        });
                        return;
                    }
                    final boolean openAccess = pwChars.length == 0 && username.length() == 0;
                    Arrays.fill(pwChars, '\0');
                    final String why = ex instanceof OutOfMemoryError ? "out of memory" : String.valueOf(ex.getMessage());
                    logRing.append("Connect failed (" + p.host + ":" + p.port + "): " + why);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            dismissQuietly(pd);
                            new AlertDialog.Builder(ConnectionsActivity.this)
                                    .setTitle(R.string.dlg_connect_failed)
                                    .setMessage(why)
                                    .setNegativeButton(R.string.btn_close, null)
                                    .setPositiveButton(R.string.btn_retry, new DialogInterface.OnClickListener() {
                                        @Override public void onClick(DialogInterface d, int w) {
                                            connectAgain(p, openAccess);
                                        }
                                    })
                                    .show();
                        }
                    });
                } finally {
                    Arrays.fill(pwChars, '\0');
                    if (savePin != null) Arrays.fill(savePin, '\0');
                    if (!handedOff) {
                        closeQuietly(webdavCh);
                        closeQuietly(recordCh);
                        closeQuietly(playbackCh);
                        closeQuietly(cursorCh);
                        closeQuietly(inputsCh);
                        closeQuietly(dispCh);
                        closeQuietly(mainCh);
                    }
                }
            }
        }).start();
    }

    private void showTlsPinDialog(
            final Profile p, final String username, final char[] pwChars, final char[] savePin,
            final SpiceTls.PinRequiredException pinEx) {
        int titleId = pinEx.changed ? R.string.dlg_pin_changed_title : R.string.dlg_pin_unknown_title;
        String msg = pinEx.changed
                ? getString(R.string.dlg_pin_changed_msg_fmt, p.host, p.port, pinEx.fingerprint)
                : getString(R.string.dlg_pin_unknown_msg_fmt, pinEx.reason, p.host, p.port, pinEx.fingerprint);

        AlertDialog.Builder ab = new AlertDialog.Builder(this)
                .setTitle(titleId)
                .setMessage(msg)
                .setNegativeButton(R.string.btn_cancel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        Arrays.fill(pwChars, '\0');
                        if (savePin != null) Arrays.fill(savePin, '\0');
                    }
                })
                .setPositiveButton(R.string.btn_trust_save, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        pinStore.put(p.host, p.port, pinEx.fingerprint);
                        savePins();
                        startLinkWorker(p, username, pwChars, savePin, null);
                    }
                });
        AlertDialog dlg = ab.show();
        TextView tv = (TextView) dlg.findViewById(android.R.id.message);
        if (tv != null) {
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        }
    }

    private String buildSuccessSummary(
            SpiceChannel ch, SpiceChannel.MainInit init, SpiceChannel.ChannelId[] list) {
        StringBuilder sb = new StringBuilder();
        sb.append("전송: ").append(ch.tlsSummary()).append('\n');
        sb.append("인증: ").append(ch.authMech()).append('\n');
        if (init != null) {
            sb.append("Session ID: ").append(init.sessionId).append('\n');
            sb.append("Mouse mode: ").append(init.currentMouseMode)
              .append(" (supported=").append(init.supportedMouseModes).append(")\n");
            sb.append("Agent connected: ").append(init.agentConnected != 0).append('\n');
        }
        if (list != null) {
            sb.append("Channels (").append(list.length).append("): ");
            for (int i = 0; i < list.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(SpiceProto.channelTypeName(list[i].type)).append('#').append(list[i].id);
            }
        }
        return sb.toString();
    }

    private List<X509Cert> loadAnchorsForProfile(Profile p) throws IOException {
        if (p.caPath != null && p.caPath.length() > 0) {
            File f = new File(p.caPath);
            if (!f.exists()) throw new IOException("CA PEM not found: " + p.caPath);
            byte[] bytes = readFileBytes(f, MAX_PEM_BYTES);
            return PemCerts.parsePemCertificates(bytes);
        }
        return bundledRoots;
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

    private static byte[] readFileBytes(File f, int maxBytes) throws IOException {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                total += n;
                if (total > maxBytes) throw new IOException("file exceeds size limit");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            closeQuietly(in);
        }
    }

    private static String readFileUtf8(File f, int maxBytes) throws IOException {
        return new String(readFileBytes(f, maxBytes), UTF8);
    }

    private static void dismissQuietly(ProgressDialog pd) {
        if (pd != null) {
            try { pd.dismiss(); } catch (Exception ignored) {}
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }
}
