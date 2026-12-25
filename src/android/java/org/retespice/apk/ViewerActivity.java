/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Process;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.SparseBooleanArray;
import android.util.SparseIntArray;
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
import android.view.inputmethod.BaseInputConnection;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedList;

import org.retespice.core.AppPalette;
import org.retespice.core.ViewportMath;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.display.DisplayState;
import org.retespice.core.input.ImeTextBridge;
import org.retespice.core.input.SystemShortcuts;
import org.retespice.core.input.XtScancode;
import org.retespice.core.proto.SpiceProto;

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
        SurfaceHolder.Callback2, SpiceSession.SessionListener, ViewerTouchController.Host {

    private static final int CANVAS_BG = 0xFF121418;
    private static final int REQ_UPLOAD_FILE = 3001;
    private static final int MAX_UPLOAD_BYTES = 16 * 1024 * 1024;

    private static final int SYN_MOD_CTRL = 1;
    private static final int SYN_MOD_ALT = 2;
    private static final int SYN_MOD_SHIFT = 4;
    private static final int SYN_MOD_META = 8;

    private SpiceSession session;
    private FrameLayout root;
    private SpiceSurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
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
    private boolean systemKeysOn;
    private Object systemKeyTarget;
    private final SparseBooleanArray systemKeysDown = new SparseBooleanArray();
    private LinearLayout zoomHud;
    private TextView[] zoomPctHolder = new TextView[1];
    private HorizontalScrollView quickKeysScroll;
    private ViewerMenuOverlay menuOverlay;
    private ImeTextBridge imeBridgeCore;
    private final SparseIntArray syntheticModsByXt = new SparseIntArray();
    private boolean marginPreviewActive;

    private AppPalette pal;
    private ViewerTouchController touchController;
    private final Handler handler = new Handler();
    private final Paint drawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint crispPaint = new Paint();
    private final Paint guardPaint = new Paint();
    private final Paint cursorPaint = new Paint();

    private Bitmap backBitmap;
    private long backBytes;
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
    private static final int MAX_RENDER_RETRIES = 30;
    private Thread renderThread;
    private boolean renderRunning;
    private boolean renderDirty;
    private boolean renderForceFullUpload = true;
    private boolean allowHwCanvas = true;
    private volatile boolean surfaceReady;
    private boolean blankTimerArmed;
    private int renderRetryCount;
    private int wakeNudgePrimGen = -1;
    private boolean wakeNudgeArmed;
    /* Delays between checks for a guest whose display sleeps on connect. Three Shift taps at most:
     * five would open the Windows Sticky Keys prompt. */
    private static final long[] CONNECT_WAKE_DELAYS_MS = { 700L, 1200L, 2000L };
    private static final int XT_LEFT_SHIFT = 0x2A;
    private int connectWakeTry;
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
    private volatile boolean rLocalCrosshairCursor;

    private final int[] headSurfIdTmp = new int[1];
    private final DisplayState.Rect headRectTmp = new DisplayState.Rect();
    private final DisplayState.Rect[] dirtyRectsTmp = new DisplayState.Rect[DisplayState.MAX_DIRTY_RECTS];
    private final Rect srcRectTmp = new Rect();
    private final Rect dstRectTmp = new Rect();
    private final Rect streamSrcTmp = new Rect();
    private final RectF streamDstTmp = new RectF();
    private final SpiceSession.StreamOverlaySnapshot overlaySnap = new SpiceSession.StreamOverlaySnapshot();

    private DisplayState.HeadState lastUiHeadState;
    private boolean lastUiBlank;
    private boolean lastUiOverflow;
    private boolean lastUiFabPlaced;
    private long fpsWindowStartMs;
    private int fpsFrameCount;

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

    private final Runnable renderRetryRunnable = new Runnable() {
        @Override public void run() {
            if (isFinishing() || !surfaceReady) return;
            syncRenderParams(true);
            scheduleRender();
        }
    };

    private final Runnable surfaceSafetyRedrawRunnable = new Runnable() {
        @Override public void run() {
            if (isFinishing() || !surfaceReady) return;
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

    private final Runnable wakeNudgeRunnable = new Runnable() {
        @Override public void run() {
            wakeNudgeArmed = false;
            SpiceSession sess = session;
            if (isFinishing() || sess == null || sess.isClosed()) return;
            int primGen;
            long draws;
            boolean marked;
            int gw, gh;
            synchronized (sess.display.lock) {
                DisplayState.Surface prim = sess.display.primarySurface();
                if (prim == null || prim.width <= 0 || prim.height <= 0) return;
                primGen = sess.display.primaryGeneration();
                draws = sess.display.primaryDraws();
                marked = sess.display.isMarked();
                gw = prim.width;
                gh = prim.height;
            }
            if (draws > 0L || marked || wakeNudgePrimGen == primGen) return;
            wakeNudgePrimGen = primGen;
            if (sess.isServerMouseMode()) {
                sess.sendMouseMoveRelative(1, 0);
                sess.sendMouseMoveRelative(-1, 0);
            } else {
                sess.sendMouseMoveAbsolute(gw / 2, gh / 2, activeHeadIdx);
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
        handler.postDelayed(connectWakeRunnable, CONNECT_WAKE_DELAYS_MS[0]);
        if (Build.VERSION.SDK_INT >= 18) {
            systemKeyTarget = makeSystemKeyTarget();
            SystemKeys.setTarget((SystemKeyService.Target) systemKeyTarget);
        }
    }

    /** The user's own touch or key wakes the guest; an extra Shift could change what they type. */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        handler.removeCallbacks(connectWakeRunnable);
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
        rLocalCrosshairCursor = session.settings.localCrosshairCursor;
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
                try {
                    renderFrameOnThread(fullUpload);
                } catch (Throwable failure) {
                    renderFailed(failure);
                }
            }
        } finally {
            if (backBitmap != null) {
                try { backBitmap.recycle(); } catch (Throwable ignored) {}
                backBitmap = null;
                session.videoMemory.release(backBytes);
                backBytes = 0;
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
            if (imeBridgeCore != null) imeBridgeCore.reset();
            syntheticModsByXt.clear();
            session.releaseAllInputs();
        } else if (hasFocus && session != null) {
            applyImmersiveForCurrentFormFactor();
            positionHudViews();
            syncRenderParams(true);
            scheduleRender();
        }
    }

    @Override
    protected void onPause() {
        if (imeBridgeCore != null) imeBridgeCore.reset();
        syntheticModsByXt.clear();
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
    private boolean wantsSystemKeys() {
        return session != null && lastDisconnect == null && !session.isClosed()
                && menuOverlay == null && !zoomMode && hasWindowFocus()
                && (currentLayoutCfg().immersive || "direct".equals(session.settings.keyboardMode));
    }

    private void updateSystemKeys() {
        if (Build.VERSION.SDK_INT < 18) return;
        boolean on = wantsSystemKeys();
        if (on == systemKeysOn) return;
        systemKeysOn = on;
        SystemKeys.setCapture(this, on);
    }

    /** From the key filter service. A release follows its press even if the state changed between. */
    private boolean takeSystemKey(KeyEvent ev) {
        int code = ev.getKeyCode();
        if (ev.getAction() == KeyEvent.ACTION_UP) {
            if (!systemKeysDown.get(code)) return false;
            systemKeysDown.delete(code);
            handleKeyEvent(ev);
            return true;
        }
        if (ev.getAction() != KeyEvent.ACTION_DOWN || !wantsSystemKeys()
                || !SystemShortcuts.isTaken(code, ev.getMetaState())) return false;
        handler.removeCallbacks(connectWakeRunnable);
        systemKeysDown.put(code, true);
        handleKeyEvent(ev);
        return true;
    }

    private Object makeSystemKeyTarget() {
        return new SystemKeyService.Target() {
            @Override public boolean onSystemKey(KeyEvent event) { return takeSystemKey(event); }
        };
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

    private final class SpiceInputConnection extends BaseInputConnection {
        SpiceInputConnection(View targetView) {
            super(targetView, false);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            if (menuOverlay != null || zoomMode || imeBridgeCore == null) return true;
            imeBridgeCore.onCommitText(text);
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            if (menuOverlay != null || zoomMode || imeBridgeCore == null) return true;
            imeBridgeCore.onSetComposingText(text);
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (imeBridgeCore != null) imeBridgeCore.onFinishComposingText();
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (menuOverlay != null || zoomMode || imeBridgeCore == null) return true;
            imeBridgeCore.onDeleteSurrounding(beforeLength, afterLength);
            return true;
        }

        /** API 24+; intentionally omits @Override because floor compiles against android-19. */
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            if (menuOverlay != null || zoomMode || imeBridgeCore == null) return true;
            imeBridgeCore.onDeleteSurrounding(beforeLength, afterLength);
            return true;
        }

        @Override
        public boolean performEditorAction(int editorAction) {
            if (menuOverlay != null || zoomMode || imeBridgeCore == null) return true;
            imeBridgeCore.onEditorAction();
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return handleKeyEvent(event);
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) {
            return "";
        }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) {
            return "";
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            return null;
        }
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
            boolean direct = session != null && "direct".equals(session.settings.keyboardMode);
            if (direct) {
                outAttrs.inputType = InputType.TYPE_NULL;
            } else {
                outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            }
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | 0x02000000 /* IME_FLAG_NO_FULLSCREEN */
                    | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                    | EditorInfo.IME_ACTION_NONE;
            outAttrs.initialSelStart = -1;
            outAttrs.initialSelEnd = -1;
            return new SpiceInputConnection(this);
        }
    }

    private void buildUi() {
        for (int i = 0; i < dirtyRectsTmp.length; i++) {
            dirtyRectsTmp[i] = new DisplayState.Rect();
        }
        imeBridgeCore = new ImeTextBridge(new ImeTextBridge.Sink() {
            @Override public void sendAscii(String ascii) {
                if (session != null) session.sendAsciiText(ascii);
            }
            @Override public void sendNonAscii(String text) {
                if (session == null || text == null || text.length() == 0) return;
                if (!"direct".equals(session.settings.keyboardMode) && session.canUnicodeClipboardPaste()) {
                    session.sendUnicodeTextViaClipboard(text);
                } else {
                    session.sendHangulAs2Beolsik(text);
                }
            }
            @Override public void sendBackspaces(int count) {
                if (session != null) session.sendBackspaces(count);
            }
            @Override public void sendForwardDeletes(int count) {
                if (session != null) session.sendForwardDeletes(count);
            }
            @Override public void sendEnter() {
                if (session != null) session.sendKeyTap(XtScancode.ENTER);
            }
            @Override public void onComposingPreviewChanged(final String preview) {
                if (composingChip == null) return;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (composingChip == null) return;
                        if (preview == null || preview.length() == 0) {
                            composingChip.setVisibility(View.GONE);
                        } else {
                            composingChip.setText(preview);
                            composingChip.setVisibility(View.VISIBLE);
                        }
                    }
                });
            }
        });

        pal = AppPalette.resolve(session.settings.themeMode, isSystemDark());
        root = new FrameLayout(this);
        root.setBackgroundColor(CANVAS_BG);

        surfaceView = new SpiceSurfaceView(this);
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
        } catch (Throwable ignored) {
            imeProbePopup = null;
            imeProbeView = null;
            imeProbeListener = null;
        }
    }

    private boolean isImeOpen() {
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
        boolean imeDocked = (lastObservedImeBottomPx > 0 || cachedImeBottomPx > 0);
        boolean overflow = lastLayout != null && (lastLayout.scrollMaxX > 2 || lastLayout.scrollMaxY > 2);
        boolean show = imeDocked || "always".equals(policy)
                || ("auto".equals(policy) && (overflow || zoom > 1.01f));
        if (menuOverlay != null || zoomMode) show = false;
        panButton.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void setZoomMode(boolean enabled) {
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
                if (imeBridgeCore != null) imeBridgeCore.reset();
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

    private void closeMenu() {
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
            if (imeBridgeCore != null) imeBridgeCore.onFinishComposingText();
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
        if (handleKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    private boolean handleKeyEvent(KeyEvent event) {
        if (session == null || event == null) return false;
        int code = event.getKeyCode();
        int action = event.getAction();
        int meta = event.getMetaState();

        // Hardware shortcut Ctrl+Alt+M or Alt+F10 toggles Full-Screen Menu
        if (action == KeyEvent.ACTION_DOWN) {
            boolean ctrl = (meta & 0x1000) != 0; // META_CTRL_ON
            boolean alt = (meta & 0x02) != 0;    // META_ALT_ON
            if ((ctrl && alt && code == KeyEvent.KEYCODE_M) || (alt && code == 140 /* F10 */)) {
                if (menuOverlay != null) closeMenu();
                else openMenu();
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK) {
                if (menuOverlay != null) {
                    closeMenu();
                    return true;
                }
                if (zoomMode) {
                    setZoomMode(false);
                    return true;
                }
                if (isImeOpen()) {
                    if (imeBridgeCore != null) imeBridgeCore.onFinishComposingText();
                    return false; // let Android dismiss the soft keyboard
                }
                confirmDisconnect();
                return true;
            }
            if (code == 111 /* KEYCODE_ESCAPE */) {
                if (menuOverlay != null) {
                    closeMenu();
                    return true;
                }
                if (zoomMode) {
                    setZoomMode(false);
                    return true;
                }
                // Otherwise forward ESC straight to the guest OS
            }
        }
        // Swallow all keys while menu or zoom mode is active (zero leak to guest!)
        if (menuOverlay != null) {
            return false; // no guest input; the menu buttons take arrows and Enter
        }
        if (lastDisconnect != null) return false;
        if (zoomMode) {
            return true;
        }

        if (action == KeyEvent.ACTION_MULTIPLE) {
            String chars = event.getCharacters();
            if (code == KeyEvent.KEYCODE_UNKNOWN && chars != null && chars.length() > 0) {
                if (imeBridgeCore != null) imeBridgeCore.onCommitText(chars);
                return true;
            }
            int sc = event.getScanCode();
            int xtMul = sc > 0 ? XtScancode.evdevScanCodeToXt(sc) : 0;
            if (xtMul == 0) xtMul = XtScancode.androidKeyCodeToXt(code);
            if (xtMul != 0) {
                int reps = Math.max(1, event.getRepeatCount());
                for (int i = 0; i < reps; i++) {
                    session.sendKeyTap(xtMul);
                }
                return true;
            }
            return false;
        }

        // Prefer real Linux evdev scancode (physical keyboards & ReteKey Remote Desktop Mode)
        int sc = event.getScanCode();
        int xt = sc > 0 ? XtScancode.evdevScanCodeToXt(sc) : 0;
        if (xt == 0) {
            xt = XtScancode.androidKeyCodeToXt(code);
        }
        if (xt == 0) {
            return false;
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (xt == XtScancode.BACKSPACE && imeBridgeCore != null && imeBridgeCore.onRawBackspaceDown()) {
                return true;
            }
            if (XtScancode.isModifierXt(xt)) {
                if (event.getRepeatCount() == 0) {
                    session.sendKey(xt, true);
                }
                return true;
            }
            if (imeBridgeCore != null) imeBridgeCore.onBeforeNonModifierRawKey();
            boolean needCtrl = ((meta & 0x1000) != 0)
                    && !session.tracker.isKeyDown(XtScancode.LCTRL)
                    && !session.tracker.isKeyDown(XtScancode.RCTRL);
            boolean needAlt = ((meta & 0x02) != 0)
                    && !session.tracker.isKeyDown(XtScancode.LALT)
                    && !session.tracker.isKeyDown(XtScancode.RALT);
            boolean needShift = ((meta & 0x01) != 0)
                    && !session.tracker.isKeyDown(XtScancode.LSHIFT)
                    && !session.tracker.isKeyDown(XtScancode.RSHIFT);
            boolean needMeta = ((meta & 0x10000) != 0)
                    && !session.tracker.isKeyDown(XtScancode.LWIN)
                    && !session.tracker.isKeyDown(XtScancode.RWIN);
            if (needCtrl || needAlt || needShift || needMeta) {
                int syn = (needCtrl ? SYN_MOD_CTRL : 0)
                        | (needAlt ? SYN_MOD_ALT : 0)
                        | (needShift ? SYN_MOD_SHIFT : 0)
                        | (needMeta ? SYN_MOD_META : 0);
                syntheticModsByXt.put(xt, syn);
                session.sendKeyWithModifiers(xt, true, needCtrl, needAlt, needShift, needMeta);
            } else if (event.getRepeatCount() == 0) {
                session.sendKey(xt, true);
            } else {
                session.sendKeyRepeatDown(xt);
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            int syn = syntheticModsByXt.get(xt, 0);
            if (syn != 0) {
                syntheticModsByXt.delete(xt);
                session.sendKeyWithModifiers(xt, false,
                        (syn & SYN_MOD_CTRL) != 0,
                        (syn & SYN_MOD_ALT) != 0,
                        (syn & SYN_MOD_SHIFT) != 0,
                        (syn & SYN_MOD_META) != 0);
            } else {
                session.sendKey(xt, false);
            }
            return true;
        }
        return false;
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (surfaceLock) {
            surfaceReady = true;
        }
        renderRetryCount = 0;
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
                writeHostClipboard(text);
            }
        });
    }

    private static final class FileOffer {
        final int id;
        final String name;
        final long size;
        FileOffer(int id, String name, long size) { this.id = id; this.name = name; this.size = size; }
    }

    /* UI thread */
    private final LinkedList<FileOffer> fileOffers = new LinkedList<FileOffer>();
    private AlertDialog fileOfferDialog;

    @Override
    public void onIncomingFileOffer(final int xferId, final String safeName, final long sizeBytes) {
        handler.post(new Runnable() {
            @Override public void run() {
                fileOffers.addLast(new FileOffer(xferId, safeName, sizeBytes));
                showNextFileOffer();
            }
        });
    }

    /** One question at a time; leaving it with Back refuses the file. */
    private void showNextFileOffer() {
        if (fileOfferDialog != null || fileOffers.isEmpty() || isFinishing()) return;
        final FileOffer o = fileOffers.removeFirst();
        final boolean[] accepted = new boolean[1];
        fileOfferDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_incoming_file_title)
                .setMessage(getString(R.string.dlg_incoming_file_msg_fmt, o.name, o.size))
                .setNegativeButton(R.string.btn_reject, null)
                .setPositiveButton(R.string.btn_accept, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { accepted[0] = true; }
                })
                .create();
        fileOfferDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                if (fileOfferDialog == null) return; // the screen goes away; the next one asks again
                fileOfferDialog = null;
                session.respondIncomingDownload(o.id, accepted[0]);
                showNextFileOffer();
            }
        });
        fileOfferDialog.show();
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
        session.uploadFile(new DocumentUpload(data));
    }

    /** The document the user picked. All of it but the messages runs on the upload thread. */
    private final class DocumentUpload implements SpiceSession.UploadSource {
        private final Intent data;
        private byte[] whole; /* only when the provider does not tell the size */

        DocumentUpload(Intent data) { this.data = data; }

        @Override public String name() { return SafModern.queryDisplayName(ViewerActivity.this, data); }

        @Override public long size() throws IOException {
            long size = SafModern.querySize(ViewerActivity.this, data);
            if (size < 0L) {
                whole = SafModern.readUriBytes(ViewerActivity.this, data, MAX_UPLOAD_BYTES);
                size = whole.length;
            }
            if (size > MAX_UPLOAD_BYTES) {
                throw new IOException(getString(R.string.upload_too_large_fmt, MAX_UPLOAD_BYTES >> 20));
            }
            return size;
        }

        @Override public InputStream open() throws IOException {
            return whole != null ? new ByteArrayInputStream(whole) : SafModern.open(ViewerActivity.this, data);
        }

        @Override public void onStarted(String name) {
            say(getString(R.string.toast_upload_started_fmt, name));
        }

        @Override public void onRefused(Exception cause) {
            say(cause == null ? getString(R.string.toast_upload_blocked)
                    : getString(R.string.toast_file_read_error_fmt, cause.getMessage()));
        }

        private void say(final String text) {
            handler.post(new Runnable() {
                @Override public void run() {
                    Toast.makeText(ViewerActivity.this, text, Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    /* ViewerTouchController.Host */
    @Override public SpiceSession session() { return session; }
    @Override public ViewportMath.ViewerLayout currentLayout() { return lastLayout; }
    @Override public int guestWidth() { return guestW; }
    @Override public int guestHeight() { return guestH; }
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
        ViewportMath.ViewerLayout vl = lastLayout;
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
        if (rLocalCrosshairCursor || rTouchpadMode) {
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

    private void scheduleRender() {
        synchronized (renderLock) {
            renderDirty = true;
            renderLock.notify();
        }
    }

    private void renderFrameOnThread(boolean forceFullUpload) {
        SpiceSession sess = this.session;
        if (sess == null) return;

        // Avoid consuming dirty state / advancing upload generation before Surface is ready
        if (!surfaceReady || surfaceHolder == null) {
            synchronized (renderLock) {
                renderForceFullUpload = true;
            }
            return;
        }

        int headIdx = this.rActiveHeadIdx;
        int gw = 0, gh = 0;
        int headLeft = 0, headTop = 0, headSurfId = -1;
        int primGenSnap = -1;
        long primDrawsSnap = 0L;
        boolean markedSnap = false;
        boolean shown;
        final DisplayState.HeadState hState;
        final boolean blank;

        // Step A: upload only dirty region from DisplayState under display.lock (never nested with surfaceLock)
        synchronized (sess.display.lock) {
            hState = sess.display.headState(headIdx);
            blank = sess.display.isPrimaryBlank();
            primGenSnap = sess.display.primaryGeneration();
            primDrawsSnap = sess.display.primaryDraws();
            markedSnap = sess.display.isMarked();
            shown = sess.display.getHeadRect(headIdx, headSurfIdTmp, headRectTmp);
            if (shown) {
                headSurfId = headSurfIdTmp[0];
                headLeft = headRectTmp.left;
                headTop = headRectTmp.top;
                DisplayState.Surface surf = sess.display.findSurface(headSurfId);
                if (surf != null) {
                    gw = headRectTmp.right - headRectTmp.left;
                    gh = headRectTmp.bottom - headRectTmp.top;
                    if (gw > 0 && gh > 0) {
                        int headsGen = sess.display.headsGeneration();
                        boolean needFull = forceFullUpload
                                || backBitmap == null || backBitmap.isRecycled()
                                || backW != gw || backH != gh
                                || uploadedPrimGen != primGenSnap
                                || uploadedHeadsGen != headsGen
                                || uploadedHeadIdx != headIdx
                                || uploadedSurfId != surf.id
                                || uploadedHeadLeft != headLeft
                                || uploadedHeadTop != headTop;
                        if (needFull) {
                            if (!ensureBitmap(gw, gh)) {
                                requestRenderRetry();
                                return;
                            }
                            backBitmap.setPixels(surf.pixels,
                                    headTop * surf.width + headLeft,
                                    surf.width, 0, 0, gw, gh);
                            uploadedPrimGen = primGenSnap;
                            uploadedHeadsGen = headsGen;
                            uploadedHeadIdx = headIdx;
                            uploadedSurfId = surf.id;
                            uploadedHeadLeft = headLeft;
                            uploadedHeadTop = headTop;
                            sess.display.clearDirty();
                        } else if (sess.display.isDirty()) {
                            int nDirty = sess.display.drainDirtyRects(dirtyRectsTmp);
                            for (int di = 0; di < nDirty; di++) {
                                DisplayState.Rect dr = dirtyRectsTmp[di];
                                int ix0 = Math.max(headLeft, dr.left);
                                int iy0 = Math.max(headTop, dr.top);
                                int ix1 = Math.min(headRectTmp.right, dr.right);
                                int iy1 = Math.min(headRectTmp.bottom, dr.bottom);
                                if (ix1 > ix0 && iy1 > iy0) {
                                    backBitmap.setPixels(surf.pixels,
                                            iy0 * surf.width + ix0,
                                            surf.width,
                                            ix0 - headLeft,
                                            iy0 - headTop,
                                            ix1 - ix0,
                                            iy1 - iy0);
                                }
                            }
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
        boolean needRetry = false;
        synchronized (surfaceLock) {
            if (surfaceReady && surfaceHolder != null) {
                Canvas canvas = null;
                boolean hasOv = false;
                boolean drewVideo = false;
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
                    if (canvas == null) {
                        needRetry = true;
                    } else {
                        int cw = canvas.getWidth();
                        int ch = canvas.getHeight();
                        int imeB = cachedImeBottomPx;
                        ViewportMath.Insets eff = cachedEffInsets;
                        // Never shrink guest viewport when soft keyboard opens; pan instead.
                        ViewportMath.RectI safe = ViewportMath.computeSafeViewport(cw, ch, eff);
                        int occludedBottom = imeB > 0 ? Math.max(0, imeB - eff.bottom) : 0;

                        if (shown && backBitmap != null && !backBitmap.isRecycled() && gw > 0 && gh > 0) {
                            float cz = rZoom;
                            float cpx = rPanX;
                            float cpy = rPanY;
                            ViewportMath.ViewerLayout vl = ViewportMath.computeViewerLayout(
                                    rScaleMode, safe, gw, gh, cz, cpx, cpy, occludedBottom);
                            lastLayout = vl;

                            guardPaint.setColor(CANVAS_BG);
                            int dl = vl.dstRect.left;
                            int dt = vl.dstRect.top;
                            int dr = vl.dstRect.right;
                            int db = vl.dstRect.bottom;
                            if (dt > 0) canvas.drawRect(0, 0, cw, dt, guardPaint);
                            if (db < ch) canvas.drawRect(0, db, cw, ch, guardPaint);
                            if (dl > 0) canvas.drawRect(0, Math.max(0, dt), dl, Math.min(ch, db), guardPaint);
                            if (dr < cw) canvas.drawRect(dr, Math.max(0, dt), cw, Math.min(ch, db), guardPaint);

                            srcRectTmp.set(vl.srcRect.left, vl.srcRect.top, vl.srcRect.right, vl.srcRect.bottom);
                            dstRectTmp.set(dl, dt, dr, db);
                            canvas.drawBitmap(backBitmap, srcRectTmp, dstRectTmp, vl.crispNearest ? crispPaint : drawPaint);

                            hasOv = sess.acquireStreamOverlay(overlaySnap);
                            if (hasOv && overlaySnap.surfaceId == headSurfId) {
                                drewVideo = drawStreamOverlay(canvas, vl, overlaySnap, headLeft, headTop);
                            }

                            drawCursorOverlay(canvas, vl, sess);
                            overflow = (vl.scrollMaxX > 2 || vl.scrollMaxY > 2);
                            needHudPlace = !fabPlaced;
                        } else {
                            canvas.drawColor(CANVAS_BG);
                        }

                        if (rMarginPreviewActive) {
                            guardPaint.setColor(0x559B1B30);
                            if (eff.top > 0) canvas.drawRect(0, 0, cw, eff.top, guardPaint);
                            if (eff.bottom > 0) canvas.drawRect(0, ch - eff.bottom, cw, ch, guardPaint);
                            if (eff.left > 0) canvas.drawRect(0, 0, eff.left, ch, guardPaint);
                            if (eff.right > 0) canvas.drawRect(cw - eff.right, 0, cw, ch, guardPaint);
                        }
                    }
                } catch (RuntimeException surfaceFailure) {
                    needRetry = true;
                } finally {
                    try {
                        if (canvas != null) {
                            try {
                                surfaceHolder.unlockCanvasAndPost(canvas);
                                posted = !needRetry;
                            } catch (RuntimeException surfaceLost) {
                                needRetry = true;
                            }
                        }
                    } finally {
                        if (hasOv) {
                            if (posted && drewVideo && overlaySnap.codecType == SpiceProto.VIDEO_CODEC_MJPEG) {
                                sess.videoTimings.posted(overlaySnap.sequence,
                                        System.nanoTime() - overlaySnap.receivedNanos);
                            }
                            overlaySnap.bitmap = null;
                            overlaySnap.dest = null;
                            overlaySnap.clipRects = null;
                            sess.releaseStreamOverlay();
                        }
                    }
                }
            } else {
                needRetry = true;
            }
        }

        if (needRetry) {
            requestRenderRetry();
            return;
        }

        if (posted) {
            renderRetryCount = 0;
            sess.renderHwCanvas = usedHw;
            long nowMs = android.os.SystemClock.uptimeMillis();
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
            if (shown && primDrawsSnap == 0L && !markedSnap && hState == DisplayState.HeadState.SHOWN
                    && wakeNudgePrimGen != primGenSnap && !wakeNudgeArmed) {
                wakeNudgeArmed = true;
                handler.removeCallbacks(wakeNudgeRunnable);
                handler.postDelayed(wakeNudgeRunnable, 450L);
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

    private boolean drawStreamOverlay(
            Canvas canvas, ViewportMath.ViewerLayout vl,
            SpiceSession.StreamOverlaySnapshot ov, int headLeft, int headTop) {
        if (!DisplayState.visibleClip(ov.clipRects) || ov.bitmap == null || ov.bitmap.isRecycled()
                || ov.dest == null || ov.w <= 0 || ov.h <= 0
                || ov.areaW <= 0 || ov.areaH <= 0
                || vl.srcRect.width() <= 0 || vl.srcRect.height() <= 0) {
            return false;
        }
        float sx = (float) vl.dstRect.width() / vl.srcRect.width();
        float sy = (float) vl.dstRect.height() / vl.srcRect.height();
        float dl = vl.dstRect.left + (ov.dest.left - headLeft - vl.srcRect.left) * sx;
        float dt = vl.dstRect.top + (ov.dest.top - headTop - vl.srcRect.top) * sy;
        float dr = vl.dstRect.left + (ov.dest.right - headLeft - vl.srcRect.left) * sx;
        float db = vl.dstRect.top + (ov.dest.bottom - headTop - vl.srcRect.top) * sy;
        streamDstTmp.set(dl, dt, dr, db);

        boolean topDown = (ov.flags & SpiceProto.STREAM_FLAG_TOP_DOWN) != 0;
        if (topDown) {
            streamSrcTmp.set(0, 0, Math.min(ov.w, ov.areaW), Math.min(ov.h, ov.areaH));
        } else {
            int srcTop = Math.max(0, ov.h - ov.areaH);
            streamSrcTmp.set(0, srcTop, Math.min(ov.w, ov.areaW), ov.h);
        }

        boolean drawn = false;
        if (ov.clipRects != null) {
            for (int i = 0; i < ov.clipRects.length; i++) {
                DisplayState.Rect cr = ov.clipRects[i];
                if (cr == null || cr.isEmpty()) continue;
                float cl = vl.dstRect.left + (cr.left - headLeft - vl.srcRect.left) * sx;
                float ct = vl.dstRect.top + (cr.top - headTop - vl.srcRect.top) * sy;
                float crR = vl.dstRect.left + (cr.right - headLeft - vl.srcRect.left) * sx;
                float cb = vl.dstRect.top + (cr.bottom - headTop - vl.srcRect.top) * sy;
                float il = Math.max(vl.dstRect.left, cl);
                float it = Math.max(vl.dstRect.top, ct);
                float ir = Math.min(vl.dstRect.right, crR);
                float ib = Math.min(vl.dstRect.bottom, cb);
                if (ir <= il || ib <= it) continue;
                canvas.save();
                canvas.clipRect(il, it, ir, ib);
                if (!topDown) {
                    canvas.scale(1f, -1f, (dl + dr) * 0.5f, (dt + db) * 0.5f);
                }
                canvas.drawBitmap(ov.bitmap, streamSrcTmp, streamDstTmp, drawPaint);
                canvas.restore();
                drawn = true;
            }
        } else {
            canvas.save();
            canvas.clipRect(vl.dstRect.left, vl.dstRect.top, vl.dstRect.right, vl.dstRect.bottom);
            if (!topDown) {
                canvas.scale(1f, -1f, (dl + dr) * 0.5f, (dt + db) * 0.5f);
            }
            canvas.drawBitmap(ov.bitmap, streamSrcTmp, streamDstTmp, drawPaint);
            canvas.restore();
            drawn = true;
        }
        return drawn;
    }

    private void drawCursorOverlay(Canvas canvas, ViewportMath.ViewerLayout vl, SpiceSession sess) {
        if (sess == null || vl.srcRect.width() <= 0 || vl.srcRect.height() <= 0) return;
        boolean touchpad = rTouchpadMode;
        boolean localCross = rLocalCrosshairCursor;
        boolean hasVirt = touchController.hasVirtualCursor();
        boolean useVirt = hasVirt && (touchpad || (localCross && !sess.isServerMouseMode()));
        CursorState.CursorImage curImg = null;
        int cx, cy;
        boolean vis;
        long gen;
        synchronized (sess.cursor.lock) {
            vis = sess.cursor.visible;
            curImg = sess.cursor.hasImage ? sess.cursor.current : null;
            cx = useVirt ? touchController.virtualCursorX() : sess.cursor.x;
            cy = useVirt ? touchController.virtualCursorY() : sess.cursor.y;
            gen = sess.cursor.generation;
        }
        if (localCross) {
            if (!useVirt && !vis) return;
        } else if (!touchpad && (!vis || curImg == null)) {
            return;
        }

        float sx = (float) vl.dstRect.width() / vl.srcRect.width();
        float sy = (float) vl.dstRect.height() / vl.srcRect.height();
        float vx = vl.dstRect.left + (cx - vl.srcRect.left) * sx;
        float vy = vl.dstRect.top + (cy - vl.srcRect.top) * sy;

        if (localCross) {
            drawMonPeekCrosshair(canvas, vx, vy, sess.activeMouseButtonsMask());
            return;
        }

        if (curImg != null && curImg.pixels != null && curImg.width > 0 && curImg.height > 0) {
            if (cursorBitmap == null || cursorBitmapGen != gen) {
                Bitmap next;
                try {
                    next = Bitmap.createBitmap(curImg.width, curImg.height, Bitmap.Config.ARGB_8888);
                } catch (OutOfMemoryError oom) {
                    return; // the next frame tries again
                }
                if (cursorBitmap != null) cursorBitmap.recycle();
                cursorBitmap = next;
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

    private void drawMonPeekCrosshair(Canvas canvas, float vx, float vy, int buttonsMask) {
        float d = getResources().getDisplayMetrics().density;
        float innerW = Math.max(1.5f, d * 1.15f);
        float outerW = innerW * 3.0f;
        float arm = UiTheme.dp(this, 11);
        float x0 = vx - arm;
        float x1 = vx + arm;
        float y0 = vy - arm;
        float y1 = vy + arm;

        boolean prevAa = cursorPaint.isAntiAlias();
        Paint.Cap prevCap = cursorPaint.getStrokeCap();
        cursorPaint.setAntiAlias(false);
        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeCap(Paint.Cap.SQUARE);

        // Exact 3:1 black outline + vivid inner cross (MonPeek style)
        cursorPaint.setColor(CursorState.CROSSHAIR_COLOR_OUTLINE);
        cursorPaint.setStrokeWidth(outerW);
        canvas.drawLine(x0, vy, x1, vy, cursorPaint);
        canvas.drawLine(vx, y0, vx, y1, cursorPaint);

        cursorPaint.setColor(CursorState.crosshairColorForButtons(buttonsMask));
        cursorPaint.setStrokeWidth(innerW);
        canvas.drawLine(x0, vy, x1, vy, cursorPaint);
        canvas.drawLine(vx, y0, vx, y1, cursorPaint);

        cursorPaint.setStrokeCap(prevCap);
        cursorPaint.setAntiAlias(prevAa);
    }

    /** One frame may fail for lack of memory; a picture that keeps failing ends the session. */
    private void renderFailed(Throwable failure) {
        SpiceSession sess = session;
        if (renderRetryCount == 0) sess.logRing.append("Drawing failed: " + failure);
        if (renderRetryCount >= MAX_RENDER_RETRIES) {
            sess.fail("drawing", failure);
        } else {
            requestRenderRetry();
        }
    }

    private void requestRenderRetry() {
        synchronized (renderLock) {
            renderForceFullUpload = true;
        }
        if (renderRetryCount < MAX_RENDER_RETRIES && surfaceReady) {
            renderRetryCount++;
            handler.removeCallbacks(renderRetryRunnable);
            handler.postDelayed(renderRetryRunnable, 32L);
        }
    }

    private boolean ensureBitmap(int w, int h) {
        if (backBitmap != null && backW == w && backH == h && !backBitmap.isRecycled()) return true;
        Bitmap.Config cfg = session.budget.preferRgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        long bytes = (session.budget.preferRgb565 ? 2L : 4L) * w * h;
        if (!session.videoMemory.reserve(bytes)) return false;
        Bitmap replacement;
        try {
            replacement = Bitmap.createBitmap(w, h, cfg);
        } catch (IllegalArgumentException | OutOfMemoryError allocationFailure) {
            session.videoMemory.release(bytes);
            return false;
        }
        if (Build.VERSION.SDK_INT >= 12) SurfaceModern.setHasAlphaFalse(replacement);
        if (backBitmap != null) backBitmap.recycle();
        session.videoMemory.release(backBytes);
        backBytes = bytes;
        backBitmap = replacement;
        backW = w;
        backH = h;
        return true;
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
        if (systemKeyTarget != null) SystemKeys.clearTarget((SystemKeyService.Target) systemKeyTarget);
        handler.removeCallbacks(blankCheckRunnable);
        handler.removeCallbacks(autoResizeRunnable);
        handler.removeCallbacks(imeRecheckRunnable);
        handler.removeCallbacks(renderRetryRunnable);
        handler.removeCallbacks(surfaceSafetyRedrawRunnable);
        handler.removeCallbacks(wakeNudgeRunnable);
        handler.removeCallbacks(connectWakeRunnable);
        handler.removeCallbacks(inputsLostRunnable);
        if (fileOfferDialog != null) {
            AlertDialog open = fileOfferDialog;
            fileOfferDialog = null;
            open.dismiss();
        }
        if (root != null && imeLayoutListener != null) {
            try {
                root.getViewTreeObserver().removeGlobalOnLayoutListener(imeLayoutListener);
            } catch (Throwable ignored) {}
            imeLayoutListener = null;
        }
        if (imeProbeView != null && imeProbeListener != null) {
            try {
                imeProbeView.getViewTreeObserver().removeGlobalOnLayoutListener(imeProbeListener);
            } catch (Throwable ignored) {}
            imeProbeListener = null;
        }
        if (imeProbePopup != null) {
            try {
                if (imeProbePopup.isShowing()) imeProbePopup.dismiss();
            } catch (Throwable ignored) {}
            imeProbePopup = null;
        }
        imeProbeView = null;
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
            session.removeListener(this);
            if (isFinishing()) session.close();
        }
        // The render loop owns both bitmaps, including after a timed-out join.
        super.onDestroy();
    }
}
