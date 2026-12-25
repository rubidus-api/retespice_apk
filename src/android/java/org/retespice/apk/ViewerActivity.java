/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.retespice.core.AppPalette;
import org.retespice.core.ViewportMath;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.display.DisplayState;

/**
 * The screen of a running session: its views, menu, zoom, margins and dialogs. ViewerRenderer draws
 * the picture, ViewerKeys handles keys and text, ViewerFiles files and the clipboard,
 * ViewerTouchController touch and mouse.
 */
public class ViewerActivity extends Activity implements
        SurfaceHolder.Callback2, SpiceSession.SessionListener, ViewerTouchController.Host,
        ViewerRenderer.Host, ViewerKeys.Host {

    private SpiceSession session;
    private FrameLayout root;
    private SpiceSurfaceView surfaceView;
    private ViewerRenderer renderer;
    private ViewerKeys keys;
    private ViewerFiles files;
    private TextView statusBanner;
    private TextView composingChip;
    private FloatingHudViews.FloatingBoxView floatingBox;
    private FloatingHudViews.PanButtonView panButton;
    private final int[] panXY = new int[2];
    private ViewportMath.RectI panArea;
    private LinearLayout disconnectBar;
    private TextView disconnectText;
    private int pointerLogs;
    private ViewportMath.SizeI lastAutoTarget;
    private LinearLayout zoomHud;
    private TextView[] zoomPctHolder = new TextView[1];
    private HorizontalScrollView quickKeysScroll;
    private ViewerMenuOverlay menuOverlay;
    private boolean marginPreviewActive;

    private AppPalette pal;
    private ViewerTouchController touchController;
    private final WifiBoost wifiBoost = new WifiBoost();
    private final Handler handler = new Handler();

    private int activeHeadIdx = 0;

    private float zoom = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private boolean zoomMode = false;
    private boolean quickKeysVisible = false;
    private int[] fabXY = new int[2];
    private boolean fabPlaced;

    private boolean blankTimerArmed;
    /* Delays between checks for a guest whose display sleeps on connect. Three Shift taps at most:
     * five would open the Windows Sticky Keys prompt. */
    private static final long[] CONNECT_WAKE_DELAYS_MS = { 700L, 1200L, 2000L };
    private static final int XT_LEFT_SHIFT = 0x2A;
    private int connectWakeTry;
    private volatile String lastDisconnect;

    private int lastUiFabW;
    private int lastUiFabH;
    private int lastObservedImeBottomPx;
    private boolean lastObservedImeVisible;
    private ViewTreeObserver.OnGlobalLayoutListener imeLayoutListener;
    private PopupWindow imeProbePopup;
    private View imeProbeView;
    private ViewTreeObserver.OnGlobalLayoutListener imeProbeListener;
    private int imeProbeMaxHeight;
    private volatile int popupImeBottomPx;
    private final Runnable imeRecheckRunnable = new Runnable() {
        @Override public void run() {
            if (Build.VERSION.SDK_INT >= 20 && root != null) {
                InsetsModern.requestApplyInsets(root);
            }
            checkImeStateChanged();
        }
    };

    private final Runnable surfaceSafetyRedrawRunnable = new Runnable() {
        @Override public void run() {
            if (isFinishing() || !renderer.isSurfaceReady()) return;
            syncRenderParams(true);
            scheduleRender();
        }
    };

    private final Runnable connectWakeRunnable = new Runnable() {
        @Override public void run() {
            SpiceSession sess = session;
            if (isFinishing() || sess == null || sess.isClosed()) return;
            boolean dark;
            DisplayState.HeadState head;
            int gw = 0, gh = 0;
            synchronized (sess.display.lock) {
                dark = sess.display.isGuestDark();
                head = sess.display.headState(0);
                DisplayState.Surface prim = sess.display.primarySurface();
                if (prim != null) {
                    gw = prim.width;
                    gh = prim.height;
                }
            }
            if (!dark) return;
            connectWakeTry++;
            sess.logRing.append("[Display] Guest screen is dark after connect (" + head + " " + gw + "x" + gh
                    + "); wake input " + connectWakeTry + "/" + CONNECT_WAKE_DELAYS_MS.length);
            sess.sendKey(XT_LEFT_SHIFT, true);
            sess.sendKey(XT_LEFT_SHIFT, false);
            if (sess.isServerMouseMode()) {
                sess.sendMouseMoveRelative(1, 0);
                sess.sendMouseMoveRelative(-1, 0);
            } else if (gw > 0 && gh > 0) {
                sess.sendMouseMoveAbsolute(gw / 2 + (connectWakeTry & 1), gh / 2, activeHeadIdx);
            }
            if (connectWakeTry < CONNECT_WAKE_DELAYS_MS.length) {
                handler.postDelayed(this, CONNECT_WAKE_DELAYS_MS[connectWakeTry]);
            }
        }
    };

    private final Runnable blankCheckRunnable = new Runnable() {
        @Override public void run() {
            blankTimerArmed = false;
            updateStatusOverlay();
        }
    };

    private final Runnable autoResizeRunnable = new Runnable() {
        @Override public void run() {
            sendAutoResizeNow();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        session = SpiceSession.getActive();
        if (session == null || session.isClosed()) {
            Toast.makeText(this, getString(R.string.toast_no_active_session), Toast.LENGTH_SHORT).show();
            session = null;
            finish();
            return;
        }

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

        touchController = new ViewerTouchController(this);
        keys = new ViewerKeys(session, this);
        files = new ViewerFiles(this, session, handler);
        buildUi();
        renderer = new ViewerRenderer(this, session, surfaceView.getHolder(), touchController, handler, this);
        applyImmersiveForCurrentFormFactor();
        syncRenderParams(true);
        renderer.start();
        session.setListener(this);
        updateStatusOverlay();
        handler.postDelayed(connectWakeRunnable, CONNECT_WAKE_DELAYS_MS[0]);
        keys.takeSystemKeys();
    }

    /** The user's own touch or key wakes the guest; an extra Shift could change what they type. */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        handler.removeCallbacks(connectWakeRunnable);
    }

    private void syncRenderParams(boolean forceFullUpload) {
        if (session == null) return;
        GlobalSettings st = session.settings;
        renderer.setView(new ViewerRenderer.View(imeBottomPx(), effectiveInsetsPx(), zoom, panX, panY,
                activeHeadIdx, marginPreviewActive, st.scaleMode, "touchpad".equals(st.inputMode),
                st.localCrosshairCursor, fabPlaced), forceFullUpload);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (session == null) return;
        pal = AppPalette.resolve(session.settings.themeMode, isSystemDark());
        if (floatingBox != null) floatingBox.setPalette(pal);
        if (panButton != null) panButton.setPalette(pal);
        applyImmersiveForCurrentFormFactor();
        fabPlaced = false;
        imeProbeMaxHeight = 0;
        if (menuOverlay != null) {
            closeMenu();
            openMenu();
        }
        positionHudViews();
        syncRenderParams(false);
        scheduleRender();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (session != null) {
            applyImmersiveForCurrentFormFactor();
            positionHudViews();
            syncRenderParams(true);
            scheduleRender();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateSystemKeys();
        if (!hasFocus && session != null) {
            keys.reset();
            session.releaseAllInputs();
        } else if (hasFocus && session != null) {
            applyImmersiveForCurrentFormFactor();
            positionHudViews();
            syncRenderParams(true);
            scheduleRender();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (session != null) wifiBoost.start(this, session.logRing);
    }

    @Override
    protected void onStop() {
        wifiBoost.stop();
        super.onStop();
    }

    @Override
    protected void onPause() {
        if (keys != null) keys.reset();
        if (session != null) session.releaseAllInputs();
        super.onPause();
    }

    private boolean isSystemDark() {
        Configuration cfg = getResources().getConfiguration();
        if (cfg == null) return false;
        return (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private String currentFormFactor() {
        if (Build.VERSION.SDK_INT >= 17 && PointerModern.isDesktopOrExternalDisplay(this)) {
            return GlobalSettings.FF_DEX_EXTERNAL;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float wDp = dm.density > 0 ? dm.widthPixels / dm.density : dm.widthPixels;
        if (wDp >= 900f) return GlobalSettings.FF_TABLET;
        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
            return GlobalSettings.FF_PHONE_LANDSCAPE;
        }
        return GlobalSettings.FF_PHONE_PORTRAIT;
    }

    private GlobalSettings.FormFactorLayout currentLayoutCfg() {
        return session.settings.layoutFor(currentFormFactor());
    }

    /** While true, system shortcuts belong to the guest: full screen, or the direct keyboard mode (R4.7). */
    @Override
    public boolean wantsSystemKeys() {
        return session != null && lastDisconnect == null && !session.isClosed()
                && menuOverlay == null && !zoomMode && hasWindowFocus()
                && (currentLayoutCfg().immersive || "direct".equals(session.settings.keyboardMode));
    }

    private void updateSystemKeys() {
        if (keys != null) keys.capture(this, wantsSystemKeys());
    }

    /* ViewerKeys.Host */
    @Override public boolean isMenuOpen() { return menuOverlay != null; }
    @Override public boolean isDisconnected() { return lastDisconnect != null; }
    @Override public void onSystemKey() { handler.removeCallbacks(connectWakeRunnable); }

    @Override
    public void toggleMenu() {
        if (menuOverlay != null) closeMenu();
        else openMenu();
    }

    @Override
    public void onComposing(final String preview) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (preview.length() > 0) composingChip.setText(preview);
                composingChip.setVisibility(preview.length() > 0 ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void showSystemKeysDialog() {
        boolean on = SystemKeys.isServiceRunning();
        new AlertDialog.Builder(this)
                .setTitle(R.string.system_keys_label)
                .setMessage(on ? R.string.system_keys_on_msg : R.string.system_keys_off_msg)
                .setNegativeButton(R.string.btn_close, null)
                .setPositiveButton(R.string.btn_open_settings, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        } catch (Exception e) {
                            Toast.makeText(ViewerActivity.this, String.valueOf(e.getMessage()), Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    private void applyImmersiveForCurrentFormFactor() {
        updateSystemKeys();
        if (Build.VERSION.SDK_INT >= 19) {
            ImmersiveModern.applyImmersive(this, currentLayoutCfg().immersive);
        }
    }

    private ViewportMath.Insets effectiveInsetsPx() {
        GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
        int[] osArr = new int[4];
        if (Build.VERSION.SDK_INT >= 20 && root != null) {
            // The guest screen stays out of a display cutout even with automatic insets off.
            if (fl.autoInsets) InsetsModern.readSystemInsets(root, osArr);
            else osArr = cutoutPx();
        }
        ViewportMath.Insets os = new ViewportMath.Insets(osArr[0], osArr[1], osArr[2], osArr[3]);
        ViewportMath.Insets extra = new ViewportMath.Insets(
                UiTheme.dp(this, fl.guardLeft),
                UiTheme.dp(this, fl.guardTop),
                UiTheme.dp(this, fl.guardRight),
                UiTheme.dp(this, fl.guardBottom));
        return ViewportMath.computeEffectiveInsets(os,
                new ViewportMath.BarGuardConfig(true, fl.immersive, extra));
    }

    private final class SpiceSurfaceView extends SurfaceView {
        SpiceSurfaceView(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            return keys.connect(this, outAttrs);
        }
    }

    private void buildUi() {
        pal = AppPalette.resolve(session.settings.themeMode, isSystemDark());
        root = new FrameLayout(this);
        root.setBackgroundColor(ViewerRenderer.BACKGROUND);

        surfaceView = new SpiceSurfaceView(this);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (Build.VERSION.SDK_INT >= 21 && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    PointerModern.unbuffered(v, event);
                }
                return touchController.onTouchEvent(event);
            }
        });
        if (Build.VERSION.SDK_INT >= 14) {
            PointerModern.installHoverAndGenericListeners(surfaceView, touchController);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            PointerModern.installPointerCapture(surfaceView, touchController);
        }
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Compact floating composing preview chip (only visible during non-ASCII IME composition)
        composingChip = new TextView(this);
        composingChip.setTextColor(pal.accentFg);
        composingChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        composingChip.setTypeface(Typeface.DEFAULT_BOLD);
        int cp = UiTheme.dp(this, 8);
        composingChip.setPadding(cp * 2, cp, cp * 2, cp);
        UiTheme.setBg(composingChip, UiTheme.boxDrawable(this, pal.accent, pal.lineStrong, 1));
        composingChip.setVisibility(View.GONE);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        clp.bottomMargin = UiTheme.dp(this, 16);
        root.addView(composingChip, clp);

        statusBanner = new TextView(this);
        statusBanner.setTextColor(pal.fg);
        statusBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusBanner.setGravity(Gravity.CENTER);
        int bp = UiTheme.dp(this, 12);
        statusBanner.setPadding(bp, bp, bp, bp);
        UiTheme.setBg(statusBanner, UiTheme.boxDrawable(this, pal.bg2, pal.lineStrong, 1));
        root.addView(statusBanner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        disconnectBar = new LinearLayout(this);
        disconnectBar.setOrientation(LinearLayout.VERTICAL);
        disconnectBar.setGravity(Gravity.CENTER_HORIZONTAL);
        disconnectBar.setPadding(bp, bp, bp, bp);
        disconnectBar.setClickable(true);
        UiTheme.setBg(disconnectBar, UiTheme.boxDrawable(this, pal.bg2, pal.lineStrong, 1));
        disconnectText = UiTheme.makeLabel(this, pal, "", false, 14, false);
        disconnectText.setGravity(Gravity.CENTER);
        disconnectText.setMaxWidth(UiTheme.dp(this, 280));
        disconnectBar.addView(disconnectText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout choices = new LinearLayout(this);
        choices.setPadding(0, bp, 0, 0);
        Button again = UiTheme.makeButton(this, pal, getString(R.string.btn_reconnect), 1);
        again.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { reconnect(); }
        });
        Button leave = UiTheme.makeButton(this, pal, getString(R.string.btn_leave), 0);
        leave.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { disconnectAndFinish(); }
        });
        choices.addView(again);
        LinearLayout.LayoutParams leaveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        leaveLp.leftMargin = UiTheme.dp(this, 8);
        choices.addView(leave, leaveLp);
        disconnectBar.addView(choices, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        disconnectBar.setVisibility(View.GONE);
        root.addView(disconnectBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // Quick keys strip (above IME)
        quickKeysScroll = new HorizontalScrollView(this);
        quickKeysScroll.setHorizontalScrollBarEnabled(false);
        quickKeysScroll.addView(FloatingHudViews.makeQuickKeysBar(this, pal, session, new Runnable() {
            @Override public void run() { toggleSoftKeyboard(); }
        }));
        quickKeysScroll.setVisibility(View.GONE);
        root.addView(quickKeysScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // Zoom Control HUD (shown only in Zoom Control Mode)
        zoomHud = FloatingHudViews.makeZoomHud(this, pal,
                new Runnable() { @Override public void run() { setZoomAndPan(zoom - 0.25f, panX, panY); } },
                new Runnable() { @Override public void run() { setZoomAndPan(zoom + 0.25f, panX, panY); } },
                new Runnable() { @Override public void run() { session.settings.scaleMode = "1:1"; setZoomAndPan(1.0f, 0f, 0f); } },
                new Runnable() { @Override public void run() { session.settings.scaleMode = "fit"; setZoomAndPan(1.0f, 0f, 0f); } },
                new Runnable() { @Override public void run() { setZoomMode(false); } },
                zoomPctHolder);
        zoomHud.setVisibility(View.GONE);
        FrameLayout.LayoutParams zlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        zlp.bottomMargin = UiTheme.dp(this, 16);
        root.addView(zoomHud, zlp);

        // Windows-RDP-style Floating Pan/Scroll Button ([✥])
        panButton = new FloatingHudViews.PanButtonView(this, pal, new FloatingHudViews.PanButtonView.Callback() {
            @Override public void onPanDelta(float dx, float dy) {
                setZoomAndPan(zoom, panX + dx, panY + dy);
            }
            @Override public void onMoveBy(int dx, int dy) {
                panXY[0] += dx;
                panXY[1] += dy;
                applyPanMargins();
            }
            @Override public void onMoveEnd() {
                if (panArea != null) {
                    int[] pos = new int[2];
                    ViewportMath.positionInArea(panXY[0], panXY[1], panArea,
                            panButton.getWidth(), panButton.getHeight(), pos);
                    GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
                    fl.panX = pos[0];
                    fl.panY = pos[1];
                    session.persistSettings();
                }
                positionHudViews();
            }
        });
        int panSz = UiTheme.dp(this, 48);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(panSz, panSz, Gravity.TOP | Gravity.LEFT);
        panButton.setVisibility(View.GONE);
        root.addView(panButton, plp);

        // Draggable edge-snapping 2-cell Floating Box ([≡ | ⌨])
        final int fabCellSz = UiTheme.dp(this, 48);
        floatingBox = new FloatingHudViews.FloatingBoxView(this, pal, new FloatingHudViews.FloatingBoxView.Callback() {
            @Override public void onMenuTap() { openMenu(); }
            @Override public void onKeyboardTap() { toggleSoftKeyboard(); }
            @Override public void onDragMove(int dx, int dy) {
                fabXY[0] += dx;
                fabXY[1] += dy;
                applyFabMargins();
            }
            @Override public void onDragEnd() {
                ViewportMath.RectI boxArea = boxAreaPx();
                int curW = Math.max(fabCellSz, floatingBox.getWidth());
                int curH = Math.max(fabCellSz, floatingBox.getHeight());
                ViewportMath.FloatingPlacement fp = ViewportMath.snapFloatingBox(
                        fabXY[0] + curW / 2, fabXY[1] + curH / 2, boxArea, curW, curH);
                GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
                fl.floatingEdge = fp.edge;
                fl.floatingPos = fp.posPermille;
                session.persistSettings();
                positionHudViews();
            }
        });
        if (Build.VERSION.SDK_INT >= 14) {
            PointerModern.installHudListeners(floatingBox);
            PointerModern.installHudListeners(panButton);
            PointerModern.installHudListeners(quickKeysScroll);
            PointerModern.installHudListeners(zoomHud);
            PointerModern.installHudListeners(disconnectBar);
        }
        root.addView(floatingBox, new FrameLayout.LayoutParams(
                fabCellSz * 2, fabCellSz, Gravity.TOP | Gravity.LEFT));

        imeLayoutListener = new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                checkImeStateChanged();
            }
        };
        root.getViewTreeObserver().addOnGlobalLayoutListener(imeLayoutListener);

        if (Build.VERSION.SDK_INT >= 20) {
            InsetsModern.installInsetsListener(root, new Runnable() {
                @Override public void run() {
                    checkImeStateChanged();
                    positionHudViews();
                    syncRenderParams(false);
                    scheduleRender();
                }
            });
        }

        setContentView(root);
        if (Build.VERSION.SDK_INT < 30) {
            root.post(new Runnable() {
                @Override public void run() { installImeProbePopup(); }
            });
        }
    }

    private void installImeProbePopup() {
        if (isFinishing() || imeProbePopup != null || root == null || root.getWindowToken() == null) {
            return;
        }
        try {
            imeProbeView = new View(this);
            imeProbeView.setBackgroundColor(Color.TRANSPARENT);
            imeProbePopup = new PopupWindow(imeProbeView, 0, ViewGroup.LayoutParams.MATCH_PARENT);
            imeProbePopup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            imeProbePopup.setFocusable(false);
            imeProbePopup.setTouchable(false);
            imeProbePopup.setOutsideTouchable(false);
            imeProbePopup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
            imeProbePopup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            imeProbeListener = new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() {
                    if (imeProbeView == null || root == null) return;
                    int rootH = root.getHeight();
                    int h = imeProbeView.getHeight();
                    Rect r = new Rect();
                    imeProbeView.getWindowVisibleDisplayFrame(r);
                    int cand = Math.max(rootH, Math.max(h, r.bottom));
                    if (cand > imeProbeMaxHeight) {
                        imeProbeMaxHeight = cand;
                    }
                    int refH = Math.max(imeProbeMaxHeight, rootH);
                    /* The probe window stays below a cutout, the viewer window does not. */
                    int diff = Math.max(refH - cutoutPx()[1] - h, refH - r.bottom);
                    int measured = (refH > 0 && diff > (refH / 6)) ? diff : 0;
                    if (measured != popupImeBottomPx) {
                        popupImeBottomPx = measured;
                        checkImeStateChanged();
                    }
                }
            };
            imeProbeView.getViewTreeObserver().addOnGlobalLayoutListener(imeProbeListener);
            imeProbePopup.showAtLocation(root, Gravity.NO_GRAVITY, 0, 0);
        } catch (RuntimeException ex) { // without it the keyboard height comes from the insets alone
            session.logRing.append("Keyboard probe not shown: " + ex);
            imeProbePopup = null;
            imeProbeView = null;
            imeProbeListener = null;
        }
    }

    @Override
    public boolean isImeOpen() {
        if (imeBottomPx() > 0) return true;
        return Build.VERSION.SDK_INT >= 30 && root != null && InsetsModern.isImeVisible(root);
    }

    private void checkImeStateChanged() {
        if (root == null || session == null) return;
        int curIme = imeBottomPx();
        boolean curVis = isImeOpen();
        if (curIme == lastObservedImeBottomPx && curVis == lastObservedImeVisible) return;
        lastObservedImeBottomPx = curIme;
        lastObservedImeVisible = curVis;
        if (floatingBox != null) {
            floatingBox.setKeyboardActive(curVis);
        }
        if (!curVis && zoom <= 1.01f
                && ("fit".equals(session.settings.scaleMode) || "auto_resize".equals(session.settings.scaleMode))) {
            panY = 0f;
        }
        positionHudViews();
        syncRenderParams(false);
        scheduleRender();
    }

    private void positionHudViews() {
        if (root == null || floatingBox == null) return;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return;

        int imeB = imeBottomPx();
        boolean imeVis = isImeOpen();
        if (imeB != lastObservedImeBottomPx || imeVis != lastObservedImeVisible) {
            lastObservedImeBottomPx = imeB;
            lastObservedImeVisible = imeVis;
            floatingBox.setKeyboardActive(imeVis);
        }
        ViewportMath.Insets eff = effectiveInsetsPx();
        int[] cut = cutoutPx();
        int fabCellSz = UiTheme.dp(this, 48);
        GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
        String fabEdge = fl.floatingEdge;
        boolean fabVert = "left".equals(fabEdge) || "right".equals(fabEdge);
        int fabW = fabVert ? fabCellSz : (fabCellSz * 2);
        int fabH = fabVert ? (fabCellSz * 2) : fabCellSz;
        floatingBox.setEdge(fabEdge);
        if (lastUiFabW != fabW || lastUiFabH != fabH) {
            lastUiFabW = fabW;
            lastUiFabH = fabH;
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) floatingBox.getLayoutParams();
            flp.width = fabW;
            flp.height = fabH;
            floatingBox.setLayoutParams(flp);
        }
        if (!floatingBox.isHeld()) {
            ViewportMath.placeFloatingBox(fabEdge, fl.floatingPos, boxAreaPx(), fabW, fabH, 0, fabXY);
        }
        fabPlaced = true;
        applyFabMargins();

        int dockBottom = imeB > 0 ? Math.max(imeB, eff.bottom) : eff.bottom;
        if (quickKeysScroll != null) {
            FrameLayout.LayoutParams qlp = (FrameLayout.LayoutParams) quickKeysScroll.getLayoutParams();
            qlp.bottomMargin = dockBottom;
            qlp.leftMargin = cut[0];
            qlp.rightMargin = cut[2];
            quickKeysScroll.setLayoutParams(qlp);
            quickKeysScroll.setVisibility(quickKeysVisible ? View.VISIBLE : View.GONE);
        }
        if (menuOverlay != null) menuOverlay.setLayoutParams(menuLayoutParams());
        if (zoomHud != null) {
            FrameLayout.LayoutParams zlp = (FrameLayout.LayoutParams) zoomHud.getLayoutParams();
            zlp.bottomMargin = dockBottom + UiTheme.dp(this, quickKeysVisible ? 56 : 16);
            zoomHud.setLayoutParams(zlp);
            zoomHud.setVisibility(zoomMode ? View.VISIBLE : View.GONE);
        }
        if (composingChip != null) {
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) composingChip.getLayoutParams();
            clp.bottomMargin = dockBottom + UiTheme.dp(this, quickKeysVisible ? 56 : 12);
            composingChip.setLayoutParams(clp);
        }
        if (panButton != null) {
            int panSz = UiTheme.dp(this, 48);
            int qkH = quickKeysVisible ? UiTheme.dp(this, 48) : 0;
            ViewportMath.Insets panEff = imeB > 0
                    ? new ViewportMath.Insets(eff.left, eff.top, eff.right, 0) : eff;
            panArea = ViewportMath.computeSafeViewport(
                    rw, Math.max(1, rh - dockBottom - qkH), panEff);
            if (!panButton.isHeld()) {
                if (fl.panX >= 0 && fl.panY >= 0) {
                    ViewportMath.placeInArea(fl.panX, fl.panY, panArea, panSz, panSz, panXY);
                } else {
                    panXY[0] = imeB > 0
                            ? panArea.left + Math.max(0, (panArea.width() - panSz) / 2)
                            : Math.max(panArea.left, panArea.right - panSz - UiTheme.dp(this, 12));
                    panXY[1] = panArea.top + Math.max(0, (panArea.height() - panSz) / 2);
                }
                applyPanMargins();
            }
        }
        if (zoomPctHolder[0] != null) {
            zoomPctHolder[0].setText(getString(R.string.zoom_pct_fmt, Math.round(zoom * 100f)));
        }
        updatePanButtonVisibility();
        syncRenderParams(false);
        scheduleAutoResize();
    }

    /** Where the Floating Box may be: up to the display edges, whatever the margins are (R4.3). */
    private ViewportMath.RectI boxAreaPx() {
        int[] bars = new int[4];
        if (Build.VERSION.SDK_INT >= 30 && currentLayoutCfg().immersive) {
            InsetsModern.readVisibleBarInsets(root, bars); /* a bar on screen would take the taps */
        }
        return ViewportMath.computeSafeViewport(
                Math.max(1, root.getWidth()), Math.max(1, root.getHeight() - imeBottomPx()),
                new ViewportMath.Insets(bars[0], 0, bars[2], bars[3])); // top: always the display edge
    }

    private int[] cutoutPx() {
        int[] cut = new int[4];
        if (Build.VERSION.SDK_INT >= 28 && root != null) InsetsModern.readCutoutInsets(root, cut);
        return cut;
    }

    private void applyFabMargins() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatingBox.getLayoutParams();
        lp.leftMargin = fabXY[0];
        lp.topMargin = fabXY[1];
        floatingBox.setLayoutParams(lp);
    }

    private void applyPanMargins() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panButton.getLayoutParams();
        lp.leftMargin = panXY[0];
        lp.topMargin = panXY[1];
        panButton.setLayoutParams(lp);
    }

    /** Shows in the app log where presses of a mouse or pen land (coordinates only). */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (Build.VERSION.SDK_INT >= 14 && ev.getActionMasked() == MotionEvent.ACTION_DOWN
                && session != null && floatingBox != null && pointerLogs < 20
                && PointerModern.getToolType(ev, 0) != 1) {
            pointerLogs++;
            session.logRing.append("[Pointer] press tool=" + PointerModern.getToolType(ev, 0)
                    + " source=0x" + Integer.toHexString(ev.getSource())
                    + " at " + (int) ev.getX() + "," + (int) ev.getY()
                    + " box " + fabXY[0] + "," + fabXY[1] + " " + floatingBox.getWidth() + "x"
                    + floatingBox.getHeight() + " window " + root.getWidth() + "x" + root.getHeight());
        }
        return super.dispatchTouchEvent(ev);
    }

    private void updatePanButtonVisibility() {
        if (panButton == null || session == null) return;
        String policy = session.settings.panButtonVisible;
        boolean imeDocked = (lastObservedImeBottomPx > 0 || imeBottomPx() > 0);
        ViewportMath.ViewerLayout lastLayout = renderer.layout();
        boolean overflow = lastLayout != null && (lastLayout.scrollMaxX > 2 || lastLayout.scrollMaxY > 2);
        boolean show = imeDocked || "always".equals(policy)
                || ("auto".equals(policy) && (overflow || zoom > 1.01f));
        if (menuOverlay != null || zoomMode) show = false;
        panButton.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    @Override
    public void setZoomMode(boolean enabled) {
        this.zoomMode = enabled;
        updateSystemKeys();
        if (zoomHud != null) zoomHud.setVisibility(enabled ? View.VISIBLE : View.GONE);
        updatePanButtonVisibility();
        positionHudViews();
        scheduleRender();
    }

    private void openMenu() {
        if (menuOverlay != null || session == null) return;
        session.releaseAllInputs();
        int heads;
        synchronized (session.display.lock) {
            heads = session.display.headCount();
        }
        menuOverlay = new ViewerMenuOverlay(this, pal, session, currentFormFactor(),
                quickKeysVisible, activeHeadIdx, heads, lastDisconnect != null, cutoutPx()[1], new ViewerMenuOverlay.Actions() {
            @Override public void onClose() { closeMenu(); }
            @Override public void onToggleKeyboard() { closeMenu(); toggleSoftKeyboard(); }
            @Override public void onToggleKeyboardMode() {
                session.settings.keyboardMode = "direct".equals(session.settings.keyboardMode) ? "auto" : "direct";
                session.persistSettings();
                keys.resetText();
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null && surfaceView != null) {
                    imm.restartInput(surfaceView);
                }
                closeMenu();
                openMenu();
            }
            @Override public void onToggleInputMode() {
                session.settings.inputMode = "touchpad".equals(session.settings.inputMode) ? "direct" : "touchpad";
                session.persistSettings();
                closeMenu();
                openMenu();
                syncRenderParams(false);
                scheduleRender();
            }
            @Override public void onToggleLocalCrosshair() {
                session.settings.localCrosshairCursor = !session.settings.localCrosshairCursor;
                session.persistSettings();
                syncRenderParams(false);
                scheduleRender();
                closeMenu();
                openMenu();
            }
            @Override public void onEnterZoomMode() { closeMenu(); setZoomMode(true); }
            @Override public void onCyclePanButton() {
                String p = session.settings.panButtonVisible;
                session.settings.panButtonVisible = "auto".equals(p) ? "always" : ("always".equals(p) ? "never" : "auto");
                session.persistSettings();
                closeMenu();
                openMenu();
                updatePanButtonVisibility();
            }
            @Override public void onToggleQuickKeys() {
                quickKeysVisible = !quickKeysVisible;
                closeMenu();
                positionHudViews();
            }
            @Override public void onCtrlAltDel() {
                closeMenu();
                session.sendCtrlAltDel();
            }
            @Override public void onRedrawGuest() {
                closeMenu();
                if (session.redrawGuestScreen(renderer.guestWidth(), renderer.guestHeight())) {
                    Toast.makeText(ViewerActivity.this,
                            getString(R.string.toast_redraw_requested), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(ViewerActivity.this,
                            getString(R.string.toast_agent_required), Toast.LENGTH_SHORT).show();
                }
            }
            @Override public void onCycleClipboardMode() {
                String m = session.settings.clipboardMode;
                if ("bidirectional".equals(m)) m = "host_to_guest";
                else if ("host_to_guest".equals(m)) m = "guest_to_host";
                else if ("guest_to_host".equals(m)) m = "off";
                else m = "bidirectional";
                session.settings.clipboardMode = m;
                session.persistSettings();
                closeMenu();
                openMenu();
            }
            @Override public void onPasteHostClipboard() {
                closeMenu();
                files.pushClipboard();
            }
            @Override public void onUploadFile() {
                closeMenu();
                files.pickUpload();
            }
            @Override public void onSetScaleMode(String mode) {
                session.settings.scaleMode = mode;
                if ("auto_resize".equals(mode)) {
                    session.settings.forceResolution = false;
                    lastAutoTarget = null;
                }
                zoom = 1.0f;
                panX = 0f;
                panY = 0f;
                session.persistSettings();
                closeMenu();
                scheduleAutoResize();
                syncRenderParams(false);
                scheduleRender();
            }
            @Override public void onSwitchMonitor() {
                int hc;
                synchronized (session.display.lock) { hc = session.display.headCount(); }
                if (hc > 1) activeHeadIdx = (activeHeadIdx + 1) % hc;
                closeMenu();
                syncRenderParams(true);
                scheduleRender();
            }
            @Override public void onOpenResolutionDialog() {
                closeMenu();
                int curW = 0;
                int curH = 0;
                synchronized (session.display.lock) {
                    DisplayState.Surface prim = session.display.primarySurface();
                    if (prim != null) {
                        curW = prim.width;
                        curH = prim.height;
                    }
                }
                ViewportMath.SizeI vp = computeCurrentViewportTarget();
                int vpW = vp != null ? vp.width : 0;
                int vpH = vp != null ? vp.height : 0;
                ViewerMenuOverlay.showResolutionDialog(
                        ViewerActivity.this, pal, session, curW, curH, vpW, vpH,
                        new ViewerMenuOverlay.ResolutionApplyCallback() {
                            @Override public void onApply(int w, int h, boolean keepFixed) {
                                boolean sent = session.applyCustomResolution(w, h, keepFixed);
                                String msg;
                                if (sent) {
                                    msg = getString(R.string.toast_res_applied_fmt, w, h);
                                } else if (keepFixed) {
                                    msg = getString(R.string.toast_res_fixed_saved_fmt, w, h);
                                } else {
                                    msg = getString(R.string.toast_agent_required);
                                }
                                Toast.makeText(ViewerActivity.this, msg, Toast.LENGTH_SHORT).show();
                                scheduleRender();
                            }
                        });
            }
            @Override public void onOpenMarginsTuner() {
                closeMenu();
                marginPreviewActive = true;
                syncRenderParams(false);
                scheduleRender();
                ViewerMenuOverlay.showMarginsTunerDialog(
                        ViewerActivity.this, pal, currentFormFactor(), currentLayoutCfg(),
                        new Runnable() { @Override public void run() { positionHudViews(); syncRenderParams(false); scheduleRender(); } },
                        new Runnable() {
                            @Override public void run() {
                                marginPreviewActive = false;
                                applyImmersiveForCurrentFormFactor();
                                session.persistSettings();
                                positionHudViews();
                                scheduleAutoResize();
                                syncRenderParams(false);
                                scheduleRender();
                            }
                        });
            }
            @Override public void onShowInfo() { closeMenu(); showInfoDialog(); }
            @Override public void onShowLog() { closeMenu(); showLogDialog(); }
            @Override public void onToggleAudioMute() {
                session.toggleAudioMute();
                closeMenu();
                openMenu();
            }
            @Override public void onShowHelp() {
                closeMenu();
                ViewerMenuOverlay.showGuestSetupHelpDialog(ViewerActivity.this, pal);
            }
            @Override public void onResetFloatingBox() {
                GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
                fl.floatingEdge = "top";
                fl.floatingPos = 900;
                fl.panX = -1;
                fl.panY = -1;
                session.persistSettings();
                closeMenu();
                positionHudViews();
                Toast.makeText(ViewerActivity.this,
                        getString(R.string.toast_fab_reset), Toast.LENGTH_SHORT).show();
            }
            @Override public void onDisconnect() { closeMenu(); confirmDisconnect(); }
            @Override public void onReconnect() { reconnect(); }
            @Override public void onSystemKeys() { closeMenu(); showSystemKeysDialog(); }
        });
        if (Build.VERSION.SDK_INT >= 14) PointerModern.installHudListeners(menuOverlay);
        root.addView(menuOverlay, menuLayoutParams());
        updateSystemKeys();
        updatePanButtonVisibility();
        syncRenderParams(false);
    }

    private FrameLayout.LayoutParams menuLayoutParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        int[] cut = cutoutPx();
        lp.setMargins(cut[0], 0, cut[2], cut[3]);
        return lp;
    }

    @Override
    public void closeMenu() {
        if (menuOverlay != null) {
            root.removeView(menuOverlay);
            menuOverlay = null;
        }
        updateSystemKeys();
        updatePanButtonVisibility();
        syncRenderParams(false);
    }

    private void toggleSoftKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null || surfaceView == null) return;
        if (isImeOpen()) {
            keys.finishText();
            imm.hideSoftInputFromWindow(surfaceView.getWindowToken(), 0);
        } else {
            surfaceView.requestFocus();
            if (!imm.showSoftInput(surfaceView, InputMethodManager.SHOW_IMPLICIT)) {
                imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
            }
        }
        handler.removeCallbacks(imeRecheckRunnable);
        handler.postDelayed(imeRecheckRunnable, 250L);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (keys != null && keys.handle(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        renderer.surfaceCreated();
        positionHudViews();
        syncRenderParams(true);
        scheduleRender();
        handler.removeCallbacks(surfaceSafetyRedrawRunnable);
        handler.postDelayed(surfaceSafetyRedrawRunnable, 150L);
    }

    @Override
    public void surfaceRedrawNeeded(SurfaceHolder holder) {
        syncRenderParams(true);
        scheduleRender();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        renderer.setSurfaceReady(true);
        positionHudViews();
        syncRenderParams(true);
        scheduleAutoResize();
        scheduleRender();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        renderer.setSurfaceReady(false);
    }

    @Override
    public void onFrameDirty() {
        scheduleRender();
    }

    @Override
    public void onCursorChanged() {
        scheduleRender();
    }

    @Override
    public void onDisconnected(final String reason) {
        lastDisconnect = reason;
        handler.post(new Runnable() {
            @Override public void run() {
                updateStatusOverlay();
                updateSystemKeys();
            }
        });
    }

    @Override
    public void onAgentStateChanged(final boolean connected) {
        handler.post(new Runnable() {
            @Override public void run() {
                lastAutoTarget = null;
                if (connected) scheduleAutoResize();
            }
        });
    }

    @Override
    public void onGuestClipboardText(final String text) {
        handler.post(new Runnable() {
            @Override public void run() {
                files.writeClipboard(text);
            }
        });
    }

    @Override
    public void onIncomingFileOffer(final int xferId, final String safeName, final long sizeBytes) {
        handler.post(new Runnable() {
            @Override public void run() {
                files.offer(xferId, safeName, sizeBytes);
            }
        });
    }

    @Override
    public void onGuestClipboardTooLarge() {
        onFileXferNotice(getString(R.string.toast_guest_clipboard_large));
    }

    @Override
    public void onFileXferNotice(final String message) {
        handler.post(new Runnable() {
            @Override public void run() {
                Toast.makeText(ViewerActivity.this, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    public void onInputsLost() {
        // A server that goes away ends this channel first; then the disconnect screen says enough.
        handler.postDelayed(inputsLostRunnable, 1500L);
    }

    private final Runnable inputsLostRunnable = new Runnable() {
        @Override public void run() {
            if (isFinishing() || lastDisconnect != null || session.isClosed()) return;
            Toast.makeText(ViewerActivity.this, R.string.toast_inputs_lost, Toast.LENGTH_LONG).show();
        }
    };

    /** Auto asks the guest for the size of the area inside the margins, also after a rotation (R5.2). */
    private boolean resizesGuest() {
        return session != null && !session.settings.forceResolution
                && "auto_resize".equals(session.settings.scaleMode);
    }

    private void scheduleAutoResize() {
        if (!resizesGuest()) return;
        handler.removeCallbacks(autoResizeRunnable);
        handler.postDelayed(autoResizeRunnable, 400L);
    }

    private ViewportMath.SizeI computeCurrentViewportTarget() {
        if (root == null) return null;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw < 320 || rh < 200) return null;
        return ViewportMath.computeAutoResizeTarget(rw, rh, effectiveInsetsPx(), null);
    }

    private void sendAutoResizeNow() {
        if (session == null || !session.isAgentConnected() || root == null) return;
        if (!resizesGuest() || lastDisconnect != null) return;
        // A dialog or the soft keyboard can show system bars for a moment. Both end in positionHudViews().
        if (!hasWindowFocus() || isImeOpen() || marginPreviewActive) return;
        synchronized (session.display.lock) {
            if (session.display.headCount() > 1) return; // the request would switch the other monitors off
        }
        ViewportMath.SizeI target = computeCurrentViewportTarget();
        if (target == null) return;
        target = ViewportMath.fitGuestSize(target);
        // Only a changed area sends again, so a resolution picked by hand stays until then.
        if (lastAutoTarget != null && lastAutoTarget.width == target.width
                && lastAutoTarget.height == target.height) return;
        lastAutoTarget = target;
        session.sendMonitorsConfig(target.width, target.height, false);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (files != null && resultCode == RESULT_OK && data != null) files.picked(requestCode, data);
    }

    /* ViewerTouchController.Host */
    @Override public SpiceSession session() { return session; }
    @Override public ViewportMath.ViewerLayout currentLayout() { return renderer.layout(); }
    @Override public int guestWidth() { return renderer.guestWidth(); }
    @Override public int guestHeight() { return renderer.guestHeight(); }
    @Override public int activeHeadIndex() { return activeHeadIdx; }
    @Override public int imeBottomPx() {
        if (Build.VERSION.SDK_INT >= 30 && root != null) {
            return InsetsModern.readImeBottomInset(root);
        }
        if (Build.VERSION.SDK_INT >= 20 && root != null) {
            return Math.max(popupImeBottomPx, InsetsModern.readImeBottomInset(root));
        }
        return popupImeBottomPx;
    }
    @Override public int viewHeightPx() { return root != null ? root.getHeight() : 0; }
    @Override public float zoom() { return zoom; }
    @Override public float panX() { return panX; }
    @Override public float panY() { return panY; }
    @Override public boolean isZoomMode() { return zoomMode; }
    @Override public boolean isPointerTaken() {
        return menuOverlay != null || floatingBox.isHeld() || panButton.isHeld();
    }

    @Override public boolean isTouchpadMode() {
        return session != null && "touchpad".equals(session.settings.inputMode);
    }

    @Override
    public void setZoomAndPan(float newZoom, float newPanX, float newPanY) {
        float prevZoom = this.zoom;
        this.zoom = ViewportMath.clampZoom(newZoom);
        float px = Math.max(0f, newPanX);
        float py = Math.max(0f, newPanY);
        ViewportMath.ViewerLayout vl = renderer.layout();
        if (vl != null && Math.abs(this.zoom - prevZoom) < 0.001f) {
            px = Math.min(vl.scrollMaxX, px);
            py = Math.min(vl.scrollMaxY, py);
        }
        this.panX = px;
        this.panY = py;
        if (zoomPctHolder[0] != null) {
            zoomPctHolder[0].setText(getString(R.string.zoom_pct_fmt, Math.round(zoom * 100f)));
        }
        syncRenderParams(false);
        scheduleRender();
    }

    @Override
    public void onVirtualCursorMoved(int gx, int gy) {
        if (session.settings.localCrosshairCursor || isTouchpadMode()) {
            scheduleRender();
        }
    }

    @Override
    public void onUserInteractionStart() {
        if (floatingBox != null) floatingBox.setOpacityPercent(35);
    }

    @Override
    public void onUserInteractionEnd() {
        if (floatingBox != null) floatingBox.setOpacityPercent(55);
    }

    private void scheduleRender() { renderer.request(); }

    /* ViewerRenderer.Host */
    @Override
    public void onPicture(DisplayState.HeadState head, boolean blank, boolean placeHud) {
        if (isFinishing()) return;
        if (blank && !blankTimerArmed && lastDisconnect == null) {
            blankTimerArmed = true;
            handler.postDelayed(blankCheckRunnable, 1500L);
        } else if (!blank && blankTimerArmed) {
            blankTimerArmed = false;
            handler.removeCallbacks(blankCheckRunnable);
        }
        applyStatusText(head, blank);
        if (placeHud) positionHudViews();
        else updatePanButtonVisibility();
    }

    @Override
    public void onRetry() {
        if (isFinishing()) return;
        syncRenderParams(true);
        scheduleRender();
    }

    private void updateStatusOverlay() {
        if (session == null) return;
        DisplayState.HeadState hState;
        boolean blank;
        synchronized (session.display.lock) {
            hState = session.display.headState(activeHeadIdx);
            blank = session.display.isPrimaryBlank();
        }
        applyStatusText(hState, blank);
    }

    private void applyStatusText(DisplayState.HeadState hState, boolean blank) {
        if (statusBanner == null) return;
        String msg = null;
        if (lastDisconnect != null) {
            if (disconnectBar.getVisibility() != View.VISIBLE) {
                disconnectText.setText(getString(R.string.viewer_status_disconnected_fmt, lastDisconnect));
                disconnectBar.setVisibility(View.VISIBLE);
                disconnectBar.getChildAt(1).requestFocus();
            }
        } else if (hState == DisplayState.HeadState.NO_SURFACE) msg = getString(R.string.viewer_status_connecting);
        else if (hState == DisplayState.HeadState.OFF) msg = getString(R.string.viewer_status_off);
        else if (hState == DisplayState.HeadState.CHANGING) msg = getString(R.string.viewer_status_changing);
        else if (blank && !blankTimerArmed) msg = getString(R.string.viewer_status_blank);
        if (msg == null) {
            statusBanner.setVisibility(View.GONE);
        } else {
            statusBanner.setText(msg);
            statusBanner.setVisibility(View.VISIBLE);
        }
    }

    private void showInfoDialog() {
        showText(R.string.viewer_info_title, session.buildStatsText(), 12, R.string.toast_info_copied);
    }

    private void showLogDialog() {
        showText(R.string.dlg_log_title, session.logRing.snapshotText(), 11, R.string.toast_log_copied);
    }

    private void showText(int title, final String text, int sizeSp, final int copied) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(pal.fg);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        int p = UiTheme.dp(this, 12);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(pal.bg);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setNegativeButton(R.string.btn_copy, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        files.writeClipboard(text);
                        Toast.makeText(ViewerActivity.this, copied, Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    @Override
    public void confirmDisconnect() {
        if (lastDisconnect != null || session == null || session.isClosed()) {
            disconnectAndFinish();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.viewer_disconnect_title)
                .setMessage(R.string.viewer_disconnect_msg)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_disconnect, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { disconnectAndFinish(); }
                })
                .show();
    }

    /** Goes through the connections screen, which asks for the PIN or password: none is kept (R2.3). */
    private void reconnect() {
        if (session == null) return;
        ConnectionsActivity.requestReconnect(session);
        session.removeListener(this);
        session.close();
        startActivity(new Intent(this, ConnectionsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void disconnectAndFinish() {
        if (session != null) {
            session.removeListener(this);
            session.close();
        }
        finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onDestroy() {
        if (keys != null) keys.close();
        handler.removeCallbacks(blankCheckRunnable);
        handler.removeCallbacks(autoResizeRunnable);
        handler.removeCallbacks(imeRecheckRunnable);
        handler.removeCallbacks(surfaceSafetyRedrawRunnable);
        handler.removeCallbacks(connectWakeRunnable);
        handler.removeCallbacks(inputsLostRunnable);
        if (files != null) files.close();
        if (root != null && imeLayoutListener != null) {
            root.getViewTreeObserver().removeGlobalOnLayoutListener(imeLayoutListener);
            imeLayoutListener = null;
        }
        if (imeProbeView != null && imeProbeListener != null) {
            imeProbeView.getViewTreeObserver().removeGlobalOnLayoutListener(imeProbeListener);
            imeProbeListener = null;
        }
        if (imeProbePopup != null) {
            try {
                if (imeProbePopup.isShowing()) imeProbePopup.dismiss();
            } catch (IllegalArgumentException windowGone) {
                /* then it is off the screen already */
            }
            imeProbePopup = null;
        }
        imeProbeView = null;
        if (renderer != null) renderer.stop();
        if (session != null) {
            session.removeListener(this);
            if (isFinishing()) session.close();
        }
        super.onDestroy();
    }
}
