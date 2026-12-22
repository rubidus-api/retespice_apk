/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Process;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.retespice.core.AppPalette;
import org.retespice.core.ViewportMath;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.display.DisplayState;
import org.retespice.core.input.XtScancode;

/**
 * Full P3 SPICE Display viewer:
 * - SurfaceView rendering DisplayState + SPICE CursorState (and crisp Touchpad pointer fallback)
 * - Direct Touch & Touchpad modes, S Pen stylus, physical mouse (+ API 26+ pointer capture),
 *   XT Set 1 hardware keyboard (+ Hangul/Hanja), IME commit bridge & IME touch exclusion
 * - Draggable edge-snapping Floating Box ([≡]) -> Full-Screen Menu Overlay (never leaks events)
 * - Windows-RDP-style Floating Pan/Scroll Button ([✥]) & menu-triggered Zoom Control Mode
 * - Independent composable Samsung DeX / form-factor margins (D8) with live preview shading
 */
public class ViewerActivity extends Activity implements
        SurfaceHolder.Callback, SpiceSession.SessionListener, ViewerTouchController.Host {

    private static final int CANVAS_BG = 0xFF121418;
    private static final int REQ_UPLOAD_FILE = 3001;
    private static final int MAX_UPLOAD_BYTES = 16 * 1024 * 1024;

    private SpiceSession session;
    private FrameLayout root;
    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private TextView statusBanner;
    private FloatingHudViews.FloatingBoxView floatingBox;
    private FloatingHudViews.PanButtonView panButton;
    private LinearLayout zoomHud;
    private TextView[] zoomPctHolder = new TextView[1];
    private HorizontalScrollView quickKeysScroll;
    private ViewerMenuOverlay menuOverlay;
    private EditText imeBridge;
    private boolean imeGuard;
    private boolean marginPreviewActive;

    private AppPalette pal;
    private ViewerTouchController touchController;
    private final Handler handler = new Handler();
    private final Paint drawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint crispPaint = new Paint();
    private final Paint guardPaint = new Paint();
    private final Paint cursorPaint = new Paint();

    private Bitmap backBitmap;
    private Bitmap cursorBitmap;
    private long cursorBitmapGen = -1;
    private int backW;
    private int backH;
    private volatile int guestW;
    private volatile int guestH;
    private int activeHeadIdx = 0;

    private int uploadedPrimGen = -1;
    private int uploadedHeadsGen = -1;
    private int uploadedHeadIdx = -1;
    private int uploadedSurfId = -1;
    private int uploadedHeadLeft = -1;
    private int uploadedHeadTop = -1;

    private float zoom = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private boolean zoomMode = false;
    private boolean quickKeysVisible = false;
    private volatile ViewportMath.ViewerLayout lastLayout;
    private int[] fabXY = new int[2];
    private volatile boolean fabPlaced;

    private final Object surfaceLock = new Object();
    private final Object renderLock = new Object();
    private Thread renderThread;
    private boolean renderRunning;
    private boolean renderDirty;
    private boolean renderForceFullUpload = true;
    private boolean allowHwCanvas = true;
    private boolean surfaceReady;
    private boolean blankTimerArmed;
    private volatile String lastDisconnect;

    private volatile int cachedImeBottomPx;
    private volatile ViewportMath.Insets cachedEffInsets = new ViewportMath.Insets(0, 0, 0, 0);
    private volatile float rZoom = 1.0f;
    private volatile float rPanX = 0f;
    private volatile float rPanY = 0f;
    private volatile int rActiveHeadIdx = 0;
    private volatile boolean rMarginPreviewActive;
    private volatile String rScaleMode = "fit";
    private volatile boolean rTouchpadMode;

    private final int[] headSurfIdTmp = new int[1];
    private final DisplayState.Rect headRectTmp = new DisplayState.Rect();
    private final Rect srcRectTmp = new Rect();
    private final Rect dstRectTmp = new Rect();

    private DisplayState.HeadState lastUiHeadState;
    private boolean lastUiBlank;
    private boolean lastUiOverflow;
    private boolean lastUiFabPlaced;
    private long fpsWindowStartMs;
    private int fpsFrameCount;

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
            finish();
            return;
        }

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

        touchController = new ViewerTouchController(this);
        buildUi();
        applyImmersiveForCurrentFormFactor();
        syncRenderParams(true);
        startRenderThread();
        session.setListener(this);
        updateStatusOverlay();
    }

    private void syncRenderParams(boolean forceFullUpload) {
        if (session == null) return;
        cachedImeBottomPx = imeBottomPx();
        cachedEffInsets = effectiveInsetsPx();
        rZoom = zoom;
        rPanX = panX;
        rPanY = panY;
        rActiveHeadIdx = activeHeadIdx;
        rMarginPreviewActive = marginPreviewActive;
        rScaleMode = session.settings.scaleMode;
        rTouchpadMode = "touchpad".equals(session.settings.inputMode);
        if (forceFullUpload) {
            synchronized (renderLock) {
                renderForceFullUpload = true;
            }
        }
    }

    private void startRenderThread() {
        synchronized (renderLock) {
            if (renderRunning) return;
            renderRunning = true;
            renderDirty = true;
        }
        renderThread = new Thread(new Runnable() {
            @Override public void run() {
                runRenderLoop();
            }
        }, "retespice-render");
        renderThread.setDaemon(true);
        renderThread.start();
    }

    private void runRenderLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {}
        try {
            while (true) {
                boolean fullUpload;
                synchronized (renderLock) {
                    while (renderRunning && !renderDirty) {
                        try {
                            renderLock.wait();
                        } catch (InterruptedException ignored) {
                            if (!renderRunning) return;
                        }
                    }
                    if (!renderRunning) return;
                    renderDirty = false;
                    fullUpload = renderForceFullUpload;
                    renderForceFullUpload = false;
                }
                renderFrameOnThread(fullUpload);
            }
        } finally {
            if (backBitmap != null) {
                try { backBitmap.recycle(); } catch (Throwable ignored) {}
                backBitmap = null;
            }
            if (cursorBitmap != null) {
                try { cursorBitmap.recycle(); } catch (Throwable ignored) {}
                cursorBitmap = null;
            }
        }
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
        if (menuOverlay != null) {
            closeMenu();
            openMenu();
        }
        positionHudViews();
        syncRenderParams(false);
        scheduleRender();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && session != null) {
            session.releaseAllInputs();
        } else if (hasFocus && session != null) {
            applyImmersiveForCurrentFormFactor();
        }
    }

    @Override
    protected void onPause() {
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

    private void applyImmersiveForCurrentFormFactor() {
        if (Build.VERSION.SDK_INT >= 19) {
            ImmersiveModern.applyImmersive(this, currentLayoutCfg().immersive);
        }
    }

    private ViewportMath.Insets effectiveInsetsPx() {
        GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
        int[] osArr = new int[4];
        if (Build.VERSION.SDK_INT >= 20 && root != null) {
            InsetsModern.readSystemInsets(root, osArr);
        }
        ViewportMath.Insets os = new ViewportMath.Insets(osArr[0], osArr[1], osArr[2], osArr[3]);
        ViewportMath.Insets extra = new ViewportMath.Insets(
                UiTheme.dp(this, fl.guardLeft),
                UiTheme.dp(this, fl.guardTop),
                UiTheme.dp(this, fl.guardRight),
                UiTheme.dp(this, fl.guardBottom));
        return ViewportMath.computeEffectiveInsets(os,
                new ViewportMath.BarGuardConfig(fl.autoInsets, fl.immersive, extra));
    }

    private void buildUi() {
        pal = AppPalette.resolve(session.settings.themeMode, isSystemDark());
        root = new FrameLayout(this);
        root.setBackgroundColor(CANVAS_BG);

        surfaceView = new SurfaceView(this);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(this);
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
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

        // Hidden 1x1 IME text bridge (forwards soft keyboard text commits off UI thread)
        imeBridge = new EditText(this);
        imeBridge.setSingleLine(true);
        imeBridge.setBackgroundColor(Color.TRANSPARENT);
        imeBridge.setTextColor(Color.TRANSPARENT);
        imeBridge.setCursorVisible(false);
        imeBridge.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (imeGuard || session == null) return;
                String txt = s.toString();
                if (txt.length() > 0) {
                    session.sendAsciiText(txt);
                    imeGuard = true;
                    s.clear();
                    imeGuard = false;
                }
            }
        });
        root.addView(imeBridge, new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.LEFT));

        statusBanner = new TextView(this);
        statusBanner.setTextColor(pal.fg);
        statusBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusBanner.setGravity(Gravity.CENTER);
        int bp = UiTheme.dp(this, 12);
        statusBanner.setPadding(bp, bp, bp, bp);
        UiTheme.setBg(statusBanner, UiTheme.boxDrawable(this, pal.bg2, pal.lineStrong, 1));
        root.addView(statusBanner, new FrameLayout.LayoutParams(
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
        });
        int panSz = UiTheme.dp(this, 48);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(panSz, panSz, Gravity.CENTER | Gravity.RIGHT);
        plp.rightMargin = UiTheme.dp(this, 12);
        panButton.setVisibility(View.GONE);
        root.addView(panButton, plp);

        // Draggable edge-snapping Floating Box ([≡])
        final int fabSz = UiTheme.dp(this, 48);
        floatingBox = new FloatingHudViews.FloatingBoxView(this, pal, new FloatingHudViews.FloatingBoxView.Callback() {
            @Override public void onTap() { openMenu(); }
            @Override public void onDragMove(int dx, int dy) {
                fabXY[0] += dx;
                fabXY[1] += dy;
                applyFabMargins();
            }
            @Override public void onDragEnd() {
                ViewportMath.RectI safe = ViewportMath.computeSafeViewport(
                        Math.max(1, root.getWidth()), Math.max(1, root.getHeight()), effectiveInsetsPx());
                ViewportMath.FloatingPlacement fp = ViewportMath.snapFloatingBox(
                        fabXY[0] + fabSz / 2, fabXY[1] + fabSz / 2, safe, fabSz, fabSz);
                GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
                fl.floatingEdge = fp.edge;
                fl.floatingPos = fp.posPermille;
                session.persistSettings();
                positionHudViews();
            }
        });
        root.addView(floatingBox, new FrameLayout.LayoutParams(fabSz, fabSz, Gravity.TOP | Gravity.LEFT));

        if (Build.VERSION.SDK_INT >= 20) {
            InsetsModern.installInsetsListener(root, new Runnable() {
                @Override public void run() {
                    positionHudViews();
                    syncRenderParams(false);
                    scheduleRender();
                }
            });
        }

        setContentView(root);
    }

    private void positionHudViews() {
        if (root == null || floatingBox == null) return;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return;

        int imeB = imeBottomPx();
        ViewportMath.Insets eff = effectiveInsetsPx();
        ViewportMath.RectI safe = ViewportMath.computeSafeViewport(
                rw, Math.max(1, rh - imeB), eff);
        int fabSz = UiTheme.dp(this, 48);
        GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
        ViewportMath.placeFloatingBox(fl.floatingEdge, fl.floatingPos, safe, fabSz, fabSz,
                UiTheme.dp(this, 4), fabXY);
        fabPlaced = true;
        applyFabMargins();

        if (quickKeysScroll != null) {
            FrameLayout.LayoutParams qlp = (FrameLayout.LayoutParams) quickKeysScroll.getLayoutParams();
            qlp.bottomMargin = imeB + eff.bottom;
            quickKeysScroll.setLayoutParams(qlp);
            quickKeysScroll.setVisibility(quickKeysVisible ? View.VISIBLE : View.GONE);
        }
        if (zoomHud != null) {
            FrameLayout.LayoutParams zlp = (FrameLayout.LayoutParams) zoomHud.getLayoutParams();
            zlp.bottomMargin = imeB + eff.bottom + UiTheme.dp(this, quickKeysVisible ? 56 : 16);
            zoomHud.setLayoutParams(zlp);
            zoomHud.setVisibility(zoomMode ? View.VISIBLE : View.GONE);
        }
        if (zoomPctHolder[0] != null) {
            zoomPctHolder[0].setText(getString(R.string.zoom_pct_fmt, Math.round(zoom * 100f)));
        }
        updatePanButtonVisibility();
        syncRenderParams(false);
    }

    private void applyFabMargins() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatingBox.getLayoutParams();
        lp.leftMargin = fabXY[0];
        lp.topMargin = fabXY[1];
        floatingBox.setLayoutParams(lp);
    }

    private void updatePanButtonVisibility() {
        if (panButton == null || session == null) return;
        String policy = session.settings.panButtonVisible;
        boolean overflow = lastLayout != null && (lastLayout.scrollMaxX > 2 || lastLayout.scrollMaxY > 2);
        boolean show = "always".equals(policy) || ("auto".equals(policy) && (overflow || zoom > 1.01f));
        if (menuOverlay != null || zoomMode) show = false;
        panButton.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void setZoomMode(boolean enabled) {
        this.zoomMode = enabled;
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
                quickKeysVisible, activeHeadIdx, heads, new ViewerMenuOverlay.Actions() {
            @Override public void onClose() { closeMenu(); }
            @Override public void onToggleKeyboard() { closeMenu(); toggleSoftKeyboard(); }
            @Override public void onToggleInputMode() {
                session.settings.inputMode = "touchpad".equals(session.settings.inputMode) ? "direct" : "touchpad";
                session.persistSettings();
                closeMenu();
                openMenu();
                syncRenderParams(false);
                scheduleRender();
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
                if (session.redrawGuestScreen(guestW, guestH)) {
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
                pushHostClipboard();
            }
            @Override public void onUploadFile() {
                closeMenu();
                launchFileUploadPicker();
            }
            @Override public void onSetScaleMode(String mode) {
                session.settings.scaleMode = mode;
                if ("auto_resize".equals(mode)) {
                    session.settings.forceResolution = false;
                }
                zoom = 1.0f;
                panX = 0f;
                panY = 0f;
                session.persistSettings();
                closeMenu();
                if ("auto_resize".equals(mode)) scheduleAutoResize();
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
                session.persistSettings();
                closeMenu();
                positionHudViews();
                Toast.makeText(ViewerActivity.this,
                        getString(R.string.toast_fab_reset), Toast.LENGTH_SHORT).show();
            }
            @Override public void onDisconnect() { closeMenu(); confirmDisconnect(); }
        });
        root.addView(menuOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        updatePanButtonVisibility();
        syncRenderParams(false);
    }

    private void closeMenu() {
        if (menuOverlay != null) {
            root.removeView(menuOverlay);
            menuOverlay = null;
        }
        updatePanButtonVisibility();
        syncRenderParams(false);
    }

    private void toggleSoftKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null || imeBridge == null) return;
        imeBridge.requestFocus();
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
        handler.postDelayed(new Runnable() {
            @Override public void run() { positionHudViews(); syncRenderParams(false); scheduleRender(); }
        }, 200L);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (session == null || event == null) return super.dispatchKeyEvent(event);
        int code = event.getKeyCode();
        int action = event.getAction();

        // Hardware shortcut Ctrl+Alt+M or Alt+F10 toggles Full-Screen Menu
        if (action == KeyEvent.ACTION_DOWN) {
            boolean ctrl = (event.getMetaState() & 0x1000) != 0; // META_CTRL_ON
            boolean alt = (event.getMetaState() & 0x02) != 0;    // META_ALT_ON
            if ((ctrl && alt && code == KeyEvent.KEYCODE_M) || (alt && code == 140 /* F10 */)) {
                if (menuOverlay != null) closeMenu();
                else openMenu();
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK || code == 111 /* ESC */) {
                if (menuOverlay != null) {
                    closeMenu();
                    return true;
                }
                if (zoomMode) {
                    setZoomMode(false);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_BACK) {
                    confirmDisconnect();
                    return true;
                }
            }
        }
        // Swallow all keys while menu or zoom mode is active (zero leak to guest!)
        if (menuOverlay != null || zoomMode) {
            return true;
        }

        if (code == KeyEvent.KEYCODE_DEL) {
            if (action == KeyEvent.ACTION_DOWN) session.sendKeyTap(XtScancode.BACKSPACE);
            return true;
        }
        if (code == KeyEvent.KEYCODE_ENTER) {
            if (action == KeyEvent.ACTION_DOWN) session.sendKeyTap(XtScancode.ENTER);
            return true;
        }
        int xt = XtScancode.androidKeyCodeToXt(code);
        if (xt != 0 && (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                session.sendKey(xt, true);
            } else if (action == KeyEvent.ACTION_UP) {
                session.sendKey(xt, false);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (surfaceLock) {
            surfaceReady = true;
        }
        positionHudViews();
        syncRenderParams(true);
        scheduleRender();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        synchronized (surfaceLock) {
            surfaceReady = true;
        }
        positionHudViews();
        syncRenderParams(true);
        scheduleAutoResize();
        scheduleRender();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        synchronized (surfaceLock) {
            surfaceReady = false;
        }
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
            @Override public void run() { updateStatusOverlay(); }
        });
    }

    @Override
    public void onAgentStateChanged(final boolean connected) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (connected && session != null && !session.settings.forceResolution) {
                    scheduleAutoResize();
                }
            }
        });
    }

    @Override
    public void onGuestClipboardText(final String text) {
        handler.post(new Runnable() {
            @Override public void run() {
                writeHostClipboard(text);
            }
        });
    }

    @Override
    public void onIncomingFileOffer(final int xferId, final String safeName, final long sizeBytes) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || session == null) return;
                new AlertDialog.Builder(ViewerActivity.this)
                        .setTitle(R.string.dlg_incoming_file_title)
                        .setMessage(getString(R.string.dlg_incoming_file_msg_fmt, safeName, sizeBytes))
                        .setNegativeButton(R.string.btn_reject, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                if (session != null) session.respondIncomingDownload(xferId, false);
                            }
                        })
                        .setPositiveButton(R.string.btn_accept, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                if (session != null) session.respondIncomingDownload(xferId, true);
                            }
                        })
                        .show();
            }
        });
    }

    @Override
    public void onFileXferNotice(final String message) {
        handler.post(new Runnable() {
            @Override public void run() {
                Toast.makeText(ViewerActivity.this, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void scheduleAutoResize() {
        if (session == null || session.settings.forceResolution
                || !"auto_resize".equals(session.settings.scaleMode)) return;
        handler.removeCallbacks(autoResizeRunnable);
        handler.postDelayed(autoResizeRunnable, 400L);
    }

    private ViewportMath.SizeI computeCurrentViewportTarget() {
        if (root == null) return null;
        int rw = root.getWidth();
        int rh = root.getHeight();
        if (rw < 320 || rh < 200) return null;
        int imeB = imeBottomPx();
        GlobalSettings.FormFactorLayout fl = currentLayoutCfg();
        int[] osArr = new int[4];
        if (Build.VERSION.SDK_INT >= 20) {
            InsetsModern.readSystemInsets(root, osArr);
        }
        ViewportMath.Insets os = new ViewportMath.Insets(osArr[0], osArr[1], osArr[2], osArr[3]);
        ViewportMath.Insets extra = new ViewportMath.Insets(
                UiTheme.dp(this, fl.guardLeft),
                UiTheme.dp(this, fl.guardTop),
                UiTheme.dp(this, fl.guardRight),
                UiTheme.dp(this, fl.guardBottom));
        return ViewportMath.computeAutoResizeTarget(
                rw, Math.max(200, rh - imeB), os,
                new ViewportMath.BarGuardConfig(fl.autoInsets, fl.immersive, extra));
    }

    private void sendAutoResizeNow() {
        if (session == null || !session.isAgentConnected() || root == null) return;
        if (session.settings.forceResolution || !"auto_resize".equals(session.settings.scaleMode)) return;
        ViewportMath.SizeI target = computeCurrentViewportTarget();
        if (target == null) return;
        session.sendMonitorsConfig(target.width, target.height, false);
    }

    @SuppressWarnings("deprecation")
    private String readHostClipboard() {
        if (Build.VERSION.SDK_INT >= 11) {
            return ClipboardModern.getText(this);
        }
        android.text.ClipboardManager cm =
                (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || cm.getText() == null) return null;
        return cm.getText().toString();
    }

    @SuppressWarnings("deprecation")
    private void writeHostClipboard(String text) {
        if (Build.VERSION.SDK_INT >= 11) {
            ClipboardModern.setText(this, text);
            return;
        }
        android.text.ClipboardManager cm =
                (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setText(text == null ? "" : text);
        }
    }

    private void pushHostClipboard() {
        if (session == null || !session.isAgentConnected()) {
            Toast.makeText(this, getString(R.string.toast_agent_required), Toast.LENGTH_SHORT).show();
            return;
        }
        String mode = session.settings.clipboardMode;
        if ("off".equals(mode) || "guest_to_host".equals(mode)) {
            Toast.makeText(this, getString(R.string.toast_clip_blocked), Toast.LENGTH_SHORT).show();
            return;
        }
        String txt = readHostClipboard();
        if (txt == null || txt.length() == 0) {
            Toast.makeText(this, getString(R.string.toast_clip_empty), Toast.LENGTH_SHORT).show();
            return;
        }
        if (session.pushHostClipboardText(txt)) {
            Toast.makeText(this, getString(R.string.toast_clip_sent), Toast.LENGTH_SHORT).show();
        }
    }

    private void launchFileUploadPicker() {
        if (session == null || !session.isAgentConnected() || !session.settings.fileXferEnabled) {
            Toast.makeText(this, getString(R.string.toast_upload_blocked), Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 19) {
            SafModern.launchOpenDocument(this, REQ_UPLOAD_FILE, "*/*");
        } else {
            Toast.makeText(this, getString(R.string.toast_upload_legacy), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_UPLOAD_FILE || resultCode != RESULT_OK || data == null) return;
        if (Build.VERSION.SDK_INT < 19 || session == null) return;
        try {
            String name = SafModern.queryDisplayName(this, data);
            byte[] bytes = SafModern.readUriBytes(this, data, MAX_UPLOAD_BYTES);
            if (session.uploadFile(name, bytes)) {
                Toast.makeText(this, getString(R.string.toast_upload_started_fmt, name),
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, getString(R.string.toast_upload_blocked),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ex) {
            Toast.makeText(this, getString(R.string.toast_file_read_error_fmt, ex.getMessage()),
                    Toast.LENGTH_LONG).show();
        }
    }

    /* ViewerTouchController.Host */
    @Override public SpiceSession session() { return session; }
    @Override public ViewportMath.ViewerLayout currentLayout() { return lastLayout; }
    @Override public int guestWidth() { return guestW; }
    @Override public int guestHeight() { return guestH; }
    @Override public int activeHeadIndex() { return activeHeadIdx; }
    @Override public int imeBottomPx() {
        return (Build.VERSION.SDK_INT >= 20 && root != null)
                ? InsetsModern.readImeBottomInset(root) : 0;
    }
    @Override public int viewHeightPx() { return root != null ? root.getHeight() : 0; }
    @Override public float zoom() { return zoom; }
    @Override public float panX() { return panX; }
    @Override public float panY() { return panY; }
    @Override public boolean isZoomMode() { return zoomMode; }
    @Override public boolean isTouchpadMode() {
        return session != null && "touchpad".equals(session.settings.inputMode);
    }

    @Override
    public void setZoomAndPan(float newZoom, float newPanX, float newPanY) {
        this.zoom = ViewportMath.clampZoom(newZoom);
        this.panX = Math.max(0f, newPanX);
        this.panY = Math.max(0f, newPanY);
        if (zoomPctHolder[0] != null) {
            zoomPctHolder[0].setText(getString(R.string.zoom_pct_fmt, Math.round(zoom * 100f)));
        }
        syncRenderParams(false);
        scheduleRender();
    }

    @Override
    public void onVirtualCursorMoved(int gx, int gy) {
        scheduleRender();
    }

    @Override
    public void onUserInteractionStart() {
        if (floatingBox != null) floatingBox.setOpacityPercent(35);
    }

    @Override
    public void onUserInteractionEnd() {
        if (floatingBox != null) floatingBox.setOpacityPercent(55);
    }

    private void scheduleRender() {
        synchronized (renderLock) {
            renderDirty = true;
            renderLock.notify();
        }
    }

    private void renderFrameOnThread(boolean forceFullUpload) {
        SpiceSession sess = this.session;
        if (sess == null) return;

        int headIdx = this.rActiveHeadIdx;
        int gw = 0, gh = 0;
        boolean shown;
        final DisplayState.HeadState hState;
        final boolean blank;

        // Step A: upload only dirty region from DisplayState under display.lock (never nested with surfaceLock)
        synchronized (sess.display.lock) {
            hState = sess.display.headState(headIdx);
            blank = sess.display.isPrimaryBlank();
            shown = sess.display.getHeadRect(headIdx, headSurfIdTmp, headRectTmp);
            if (shown) {
                DisplayState.Surface surf = sess.display.findSurface(headSurfIdTmp[0]);
                if (surf != null) {
                    gw = headRectTmp.right - headRectTmp.left;
                    gh = headRectTmp.bottom - headRectTmp.top;
                    if (gw > 0 && gh > 0) {
                        int primGen = sess.display.primaryGeneration();
                        int headsGen = sess.display.headsGeneration();
                        boolean needFull = forceFullUpload
                                || backBitmap == null || backBitmap.isRecycled()
                                || backW != gw || backH != gh
                                || uploadedPrimGen != primGen
                                || uploadedHeadsGen != headsGen
                                || uploadedHeadIdx != headIdx
                                || uploadedSurfId != surf.id
                                || uploadedHeadLeft != headRectTmp.left
                                || uploadedHeadTop != headRectTmp.top;
                        if (needFull) {
                            ensureBitmap(gw, gh);
                            backBitmap.setPixels(surf.pixels,
                                    headRectTmp.top * surf.width + headRectTmp.left,
                                    surf.width, 0, 0, gw, gh);
                            uploadedPrimGen = primGen;
                            uploadedHeadsGen = headsGen;
                            uploadedHeadIdx = headIdx;
                            uploadedSurfId = surf.id;
                            uploadedHeadLeft = headRectTmp.left;
                            uploadedHeadTop = headRectTmp.top;
                            sess.display.clearDirty();
                        } else if (sess.display.isDirty()) {
                            DisplayState.Rect dr = sess.display.dirtyRect();
                            int ix0 = Math.max(headRectTmp.left, dr.left);
                            int iy0 = Math.max(headRectTmp.top, dr.top);
                            int ix1 = Math.min(headRectTmp.right, dr.right);
                            int iy1 = Math.min(headRectTmp.bottom, dr.bottom);
                            if (ix1 > ix0 && iy1 > iy0) {
                                backBitmap.setPixels(surf.pixels,
                                        iy0 * surf.width + ix0,
                                        surf.width,
                                        ix0 - headRectTmp.left,
                                        iy0 - headRectTmp.top,
                                        ix1 - ix0,
                                        iy1 - iy0);
                            }
                            sess.display.clearDirty();
                        }
                    } else {
                        shown = false;
                    }
                } else {
                    shown = false;
                }
            }
        }
        this.guestW = gw;
        this.guestH = gh;

        // Step B: lock surface (GPU HW canvas on API 26+, else SW canvas) under surfaceLock only
        boolean overflow = false;
        boolean needHudPlace = false;
        boolean posted = false;
        boolean usedHw = false;
        synchronized (surfaceLock) {
            if (surfaceReady && surfaceHolder != null) {
                Canvas canvas = null;
                try {
                    if (allowHwCanvas && Build.VERSION.SDK_INT >= 26) {
                        canvas = SurfaceModern.lockHardwareCanvas(surfaceHolder);
                        if (canvas != null) {
                            usedHw = true;
                        } else {
                            allowHwCanvas = false;
                        }
                    }
                    if (canvas == null) {
                        canvas = surfaceHolder.lockCanvas();
                    }
                    if (canvas == null) return;
                    int cw = canvas.getWidth();
                    int ch = canvas.getHeight();
                    int imeB = cachedImeBottomPx;
                    ViewportMath.Insets eff = cachedEffInsets;
                    ViewportMath.RectI safe = ViewportMath.computeSafeViewport(cw, Math.max(1, ch - imeB), eff);
                    canvas.drawColor(CANVAS_BG);

                    if (shown && backBitmap != null && !backBitmap.isRecycled() && gw > 0 && gh > 0) {
                        float cz = rZoom;
                        float cpx = rPanX;
                        float cpy = rPanY;
                        ViewportMath.ViewerLayout vl = ViewportMath.computeViewerLayout(
                                rScaleMode, safe, gw, gh, cz, cpx, cpy);
                        lastLayout = vl;
                        float clampedX = ViewportMath.clampPanOffset(cpx,
                                vl.dstRect.width() * ((float) gw / Math.max(1, vl.srcRect.width())), vl.dstRect.width());
                        float clampedY = ViewportMath.clampPanOffset(cpy,
                                vl.dstRect.height() * ((float) gh / Math.max(1, vl.srcRect.height())), vl.dstRect.height());
                        panX = clampedX;
                        panY = clampedY;
                        rPanX = clampedX;
                        rPanY = clampedY;

                        srcRectTmp.set(vl.srcRect.left, vl.srcRect.top, vl.srcRect.right, vl.srcRect.bottom);
                        dstRectTmp.set(vl.dstRect.left, vl.dstRect.top, vl.dstRect.right, vl.dstRect.bottom);
                        canvas.drawBitmap(backBitmap, srcRectTmp, dstRectTmp, vl.crispNearest ? crispPaint : drawPaint);

                        drawCursorOverlay(canvas, vl, sess);
                        overflow = (vl.scrollMaxX > 2 || vl.scrollMaxY > 2);
                        needHudPlace = !fabPlaced;
                    }

                    if (rMarginPreviewActive) {
                        guardPaint.setColor(0x559B1B30);
                        if (eff.top > 0) canvas.drawRect(0, 0, cw, eff.top, guardPaint);
                        if (eff.bottom > 0) canvas.drawRect(0, ch - eff.bottom, cw, ch, guardPaint);
                        if (eff.left > 0) canvas.drawRect(0, 0, eff.left, ch, guardPaint);
                        if (eff.right > 0) canvas.drawRect(cw - eff.right, 0, cw, ch, guardPaint);
                    }
                    posted = true;
                } finally {
                    if (canvas != null) {
                        try { surfaceHolder.unlockCanvasAndPost(canvas); } catch (Exception ignored) {}
                    }
                }
            }
        }

        if (posted) {
            sess.renderHwCanvas = usedHw;
            long nowMs = System.currentTimeMillis();
            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = nowMs;
            }
            fpsFrameCount++;
            long elapsed = nowMs - fpsWindowStartMs;
            if (elapsed >= 1000L) {
                sess.renderFps = (int) Math.round((fpsFrameCount * 1000.0) / elapsed);
                fpsFrameCount = 0;
                fpsWindowStartMs = nowMs;
            }
        }

        // Step C: notify UI thread ONLY when status/blank/HUD placement actually changed
        if (hState != lastUiHeadState || blank != lastUiBlank
                || overflow != lastUiOverflow || needHudPlace != lastUiFabPlaced) {
            lastUiHeadState = hState;
            lastUiBlank = blank;
            lastUiOverflow = overflow;
            lastUiFabPlaced = needHudPlace;
            final boolean doPlace = needHudPlace;
            handler.post(new Runnable() {
                @Override public void run() {
                    if (isFinishing()) return;
                    if (blank && !blankTimerArmed && lastDisconnect == null) {
                        blankTimerArmed = true;
                        handler.postDelayed(blankCheckRunnable, 1500L);
                    } else if (!blank && blankTimerArmed) {
                        blankTimerArmed = false;
                        handler.removeCallbacks(blankCheckRunnable);
                    }
                    applyStatusText(hState, blank);
                    if (doPlace) positionHudViews();
                    else updatePanButtonVisibility();
                }
            });
        }
    }

    private void drawCursorOverlay(Canvas canvas, ViewportMath.ViewerLayout vl, SpiceSession sess) {
        if (sess == null || vl.srcRect.width() <= 0 || vl.srcRect.height() <= 0) return;
        boolean touchpad = rTouchpadMode;
        CursorState.CursorImage curImg = null;
        int cx, cy;
        boolean vis;
        long gen;
        synchronized (sess.cursor.lock) {
            vis = sess.cursor.visible;
            curImg = sess.cursor.hasImage ? sess.cursor.current : null;
            cx = touchpad ? touchController.virtualCursorX() : sess.cursor.x;
            cy = touchpad ? touchController.virtualCursorY() : sess.cursor.y;
            gen = sess.cursor.generation;
        }
        if (!touchpad && (!vis || curImg == null)) return;

        float sx = (float) vl.dstRect.width() / vl.srcRect.width();
        float sy = (float) vl.dstRect.height() / vl.srcRect.height();
        float vx = vl.dstRect.left + (cx - vl.srcRect.left) * sx;
        float vy = vl.dstRect.top + (cy - vl.srcRect.top) * sy;

        if (curImg != null && curImg.pixels != null && curImg.width > 0 && curImg.height > 0) {
            if (cursorBitmap == null || cursorBitmapGen != gen) {
                if (cursorBitmap != null) cursorBitmap.recycle();
                cursorBitmap = Bitmap.createBitmap(curImg.width, curImg.height, Bitmap.Config.ARGB_8888);
                cursorBitmap.setPixels(curImg.pixels, 0, curImg.width, 0, 0, curImg.width, curImg.height);
                cursorBitmapGen = gen;
            }
            canvas.drawBitmap(cursorBitmap, vx - curImg.hotX, vy - curImg.hotY, cursorPaint);
        } else {
            // Crisp fallback pointer for Touchpad Mode when guest cursor shape hasn't arrived
            float r = UiTheme.dp(this, 6);
            cursorPaint.setColor(0xFFFFFFFF);
            cursorPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(vx, vy, r, cursorPaint);
            cursorPaint.setColor(0xFF000000);
            cursorPaint.setStyle(Paint.Style.STROKE);
            cursorPaint.setStrokeWidth(Math.max(1f, UiTheme.dp(this, 2)));
            canvas.drawCircle(vx, vy, r, cursorPaint);
        }
    }

    private void ensureBitmap(int w, int h) {
        if (backBitmap != null && backW == w && backH == h && !backBitmap.isRecycled()) return;
        if (backBitmap != null) {
            backBitmap.recycle();
            backBitmap = null;
        }
        Bitmap.Config cfg = session.budget.preferRgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        backBitmap = Bitmap.createBitmap(w, h, cfg);
        backW = w;
        backH = h;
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
        if (lastDisconnect != null) msg = getString(R.string.viewer_status_disconnected_fmt, lastDisconnect);
        else if (hState == DisplayState.HeadState.NO_SURFACE) msg = getString(R.string.viewer_status_connecting);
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
        final String text = session.buildStatsText();
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(pal.fg);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        int p = UiTheme.dp(this, 12);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(pal.bg);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(R.string.viewer_info_title)
                .setView(sv)
                .setNegativeButton(R.string.btn_copy, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        writeHostClipboard(text);
                        Toast.makeText(ViewerActivity.this,
                                getString(R.string.toast_info_copied), Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    @SuppressWarnings("deprecation")
    private void showLogDialog() {
        final String text = session.logRing.snapshotText();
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
                .setNegativeButton(R.string.btn_copy, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        android.text.ClipboardManager cm =
                                (android.text.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setText(text);
                            Toast.makeText(ViewerActivity.this,
                                    getString(R.string.toast_log_copied), Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setPositiveButton(R.string.btn_close, null)
                .show();
    }

    private void confirmDisconnect() {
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

    private void disconnectAndFinish() {
        if (session != null) {
            session.setListener(null);
            session.close();
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(blankCheckRunnable);
        handler.removeCallbacks(autoResizeRunnable);
        synchronized (surfaceLock) {
            surfaceReady = false;
        }
        synchronized (renderLock) {
            renderRunning = false;
            renderLock.notifyAll();
        }
        if (renderThread != null) {
            try {
                renderThread.join(800L);
            } catch (InterruptedException ignored) {}
            renderThread = null;
        }
        if (session != null) {
            session.setListener(null);
            if (isFinishing()) session.close();
        }
        if (backBitmap != null) { backBitmap.recycle(); backBitmap = null; }
        if (cursorBitmap != null) { cursorBitmap.recycle(); cursorBitmap = null; }
        super.onDestroy();
    }
}
