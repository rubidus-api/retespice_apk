/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Process;
import android.view.SurfaceHolder;

import org.retespice.core.ViewportMath;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoMemory;

/**
 * Draws the guest screen, the video on top of it and the pointer, on a thread of its own. The thread
 * owns the bitmaps and frees them when it ends. It gets what the UI decides as one View object, so a
 * frame never mixes old and new values.
 */
final class ViewerRenderer {

    static final int BACKGROUND = 0xFF121418;
    private static final int MAX_RETRIES = 30;

    /** On the UI thread. */
    interface Host {
        /** The state of the screen changed, or the floating controls have no place yet. */
        void onPicture(DisplayState.HeadState head, boolean blank, boolean placeHud);
        /** A frame could not be shown; call setView() and request() for another one. */
        void onRetry();
    }

    /** What to show and where. */
    static final class View {
        final int imeBottom;
        final ViewportMath.Insets insets;
        final float zoom, panX, panY;
        final int headIdx;
        final boolean marginPreview;
        final String scaleMode;
        final boolean touchpad, crosshair;
        final boolean hudPlaced;

        View(int imeBottom, ViewportMath.Insets insets, float zoom, float panX, float panY, int headIdx,
                boolean marginPreview, String scaleMode, boolean touchpad, boolean crosshair, boolean hudPlaced) {
            this.imeBottom = imeBottom;
            this.insets = insets;
            this.zoom = zoom;
            this.panX = panX;
            this.panY = panY;
            this.headIdx = headIdx;
            this.marginPreview = marginPreview;
            this.scaleMode = scaleMode;
            this.touchpad = touchpad;
            this.crosshair = crosshair;
            this.hudPlaced = hudPlaced;
        }
    }

    private final Context ctx;
    private final SpiceSession session;
    private final DisplayState display;
    private final VideoMemory memory;
    private final SurfaceHolder holder;
    private final ViewerTouchController pointer;
    private final Handler handler;
    private final Host host;

    private volatile View view = new View(0, new ViewportMath.Insets(0, 0, 0, 0), 1f, 0f, 0f, 0, false, "fit", false, false, false);
    private volatile ViewportMath.ViewerLayout layout;
    private volatile int guestW;
    private volatile int guestH;

    /* Guarded by lock. */
    private final Object lock = new Object();
    private Thread thread;
    private boolean running;
    private boolean dirty;
    private boolean fullUpload = true;
    private int retries;

    /** Held while drawing: once setSurfaceReady(false) returns, nothing touches the surface. */
    private final Object surfaceLock = new Object();
    private volatile boolean surfaceReady;

    /* The render thread asks for a nudge, the UI thread gives it. */
    private volatile int nudgePrimGen = -1;
    private volatile boolean nudgeArmed;

    /* Render thread only. */
    private final Paint drawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint crispPaint = new Paint();
    private final Paint guardPaint = new Paint();
    private final Paint cursorPaint = new Paint();
    private boolean allowHwCanvas = true;
    private Bitmap backBitmap;
    private long backBytes;
    private int backW;
    private int backH;
    private Bitmap cursorBitmap;
    private long cursorBitmapGen = -1;
    private int uploadedPrimGen = -1;
    private int uploadedHeadsGen = -1;
    private int uploadedHeadIdx = -1;
    private int uploadedSurfId = -1;
    private int uploadedHeadLeft = -1;
    private int uploadedHeadTop = -1;
    private final int[] headSurfIdTmp = new int[1];
    private final DisplayState.Rect headRectTmp = new DisplayState.Rect();
    private final DisplayState.Rect[] dirtyRectsTmp = new DisplayState.Rect[DisplayState.MAX_DIRTY_RECTS];
    private final Rect srcRectTmp = new Rect();
    private final Rect dstRectTmp = new Rect();
    private final Rect streamSrcTmp = new Rect();
    private final RectF streamDstTmp = new RectF();
    private DisplayState.HeadState lastUiHeadState;
    private boolean lastUiBlank;
    private boolean lastUiOverflow;
    private boolean lastUiFabPlaced;
    private long fpsWindowStartMs;
    private int fpsFrameCount;

    ViewerRenderer(Context ctx, SpiceSession session, SurfaceHolder holder, ViewerTouchController pointer,
            Handler handler, Host host) {
        this.ctx = ctx;
        this.session = session;
        this.display = session.display;
        this.memory = session.video.memory;
        this.holder = holder;
        this.pointer = pointer;
        this.handler = handler;
        this.host = host;
        for (int i = 0; i < dirtyRectsTmp.length; i++) dirtyRectsTmp[i] = new DisplayState.Rect();
    }

    /** Null until the first frame. */
    ViewportMath.ViewerLayout layout() { return layout; }
    int guestWidth() { return guestW; }
    int guestHeight() { return guestH; }
    boolean isSurfaceReady() { return surfaceReady; }

    void setView(View v, boolean uploadAll) {
        view = v;
        if (uploadAll) {
            synchronized (lock) { fullUpload = true; }
        }
    }

    void request() {
        synchronized (lock) {
            dirty = true;
            lock.notify();
        }
    }

    void setSurfaceReady(boolean ready) {
        synchronized (surfaceLock) { surfaceReady = ready; }
    }

    void surfaceCreated() {
        setSurfaceReady(true);
        synchronized (lock) { retries = 0; }
    }

    void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
            dirty = true;
        }
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "retespice-render");
        thread.setDaemon(true);
        thread.start();
    }

    /** Waits a moment for the frame in progress. The thread frees its bitmaps even if that takes longer. */
    void stop() {
        handler.removeCallbacks(retryRunnable);
        handler.removeCallbacks(nudgeRunnable);
        setSurfaceReady(false);
        synchronized (lock) {
            running = false;
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t == null) return;
        try {
            t.join(800L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean stopped() {
        synchronized (lock) { return !running; }
    }

    private void loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (RuntimeException ex) {
            session.logRing.append("Drawing priority not raised: " + ex.getMessage());
        }
        try {
            while (true) {
                boolean full;
                synchronized (lock) {
                    while (running && !dirty) lock.wait();
                    if (!running) return;
                    dirty = false;
                    full = fullUpload;
                    fullUpload = false;
                }
                try {
                    renderFrame(full);
                } catch (Throwable failure) {
                    failed(failure);
                }
            }
        } catch (InterruptedException ex) {
            session.logRing.append("Drawing interrupted"); // nobody does that
        } finally {
            if (backBitmap != null) {
                backBitmap.recycle();
                backBitmap = null;
                memory.release(backBytes);
                backBytes = 0;
            }
            if (cursorBitmap != null) {
                cursorBitmap.recycle();
                cursorBitmap = null;
            }
        }
    }

    /** One frame may fail for lack of memory; a picture that keeps failing ends the session. */
    private void failed(Throwable failure) {
        int before;
        synchronized (lock) { before = retries; }
        if (before == 0) session.logRing.append("Drawing failed: " + failure);
        if (before >= MAX_RETRIES) session.fail("drawing", failure);
        else retry();
    }

    private void retry() {
        synchronized (lock) {
            fullUpload = true;
            if (retries >= MAX_RETRIES || !surfaceReady) return;
            retries++;
        }
        handler.removeCallbacks(retryRunnable);
        handler.postDelayed(retryRunnable, 32L);
    }

    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() {
            if (surfaceReady) host.onRetry();
        }
    };

    /** A guest that has drawn nothing yet often does so after a move of the mouse. */
    private final Runnable nudgeRunnable = new Runnable() {
        @Override public void run() {
            nudgeArmed = false;
            if (stopped() || session.isClosed()) return;
            int primGen;
            long draws;
            boolean marked;
            int gw, gh;
            synchronized (display.lock) {
                DisplayState.Surface prim = display.primarySurface();
                if (prim == null || prim.width <= 0 || prim.height <= 0) return;
                primGen = display.primaryGeneration();
                draws = display.primaryDraws();
                marked = display.isMarked();
                gw = prim.width;
                gh = prim.height;
            }
            if (draws > 0L || marked || nudgePrimGen == primGen) return;
            nudgePrimGen = primGen;
            if (session.isServerMouseMode()) {
                session.sendMouseMoveRelative(1, 0);
                session.sendMouseMoveRelative(-1, 0);
            } else {
                session.sendMouseMoveAbsolute(gw / 2, gh / 2, view.headIdx);
            }
        }
    };

    /**
     * The video frame is taken before the surface is read: what has been cut out of the frame, or was
     * copied from the frame before it, is then in the surface already.
     */
    private void renderFrame(boolean forceFullUpload) {
        VideoPipeline.Overlay overlay = surfaceReady ? session.video.acquireOverlay() : null;
        try {
            renderFrame(forceFullUpload, overlay);
        } finally {
            if (overlay != null) session.video.releaseOverlay();
        }
    }

    private void renderFrame(boolean forceFullUpload, VideoPipeline.Overlay overlay) {
        View v = view;

        // Avoid consuming dirty state / advancing upload generation before Surface is ready
        if (!surfaceReady) {
            synchronized (lock) {
                fullUpload = true;
            }
            return;
        }

        int headIdx = v.headIdx;
        int gw = 0, gh = 0;
        int headLeft = 0, headTop = 0, headSurfId = -1;
        int primGenSnap = -1;
        long primDrawsSnap = 0L;
        boolean markedSnap = false;
        boolean shown;
        final DisplayState.HeadState hState;
        final boolean blank;

        // Step A: upload only dirty region from DisplayState under display.lock (never nested with surfaceLock)
        synchronized (display.lock) {
            hState = display.headState(headIdx);
            blank = display.isPrimaryBlank();
            primGenSnap = display.primaryGeneration();
            primDrawsSnap = display.primaryDraws();
            markedSnap = display.isMarked();
            shown = display.getHeadRect(headIdx, headSurfIdTmp, headRectTmp);
            if (shown) {
                headSurfId = headSurfIdTmp[0];
                headLeft = headRectTmp.left;
                headTop = headRectTmp.top;
                DisplayState.Surface surf = display.findSurface(headSurfId);
                if (surf != null) {
                    gw = headRectTmp.right - headRectTmp.left;
                    gh = headRectTmp.bottom - headRectTmp.top;
                    if (gw > 0 && gh > 0) {
                        int headsGen = display.headsGeneration();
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
                                failed(new OutOfMemoryError("guest picture " + gw + "x" + gh));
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
                            display.clearDirty();
                        } else if (display.isDirty()) {
                            int nDirty = display.drainDirtyRects(dirtyRectsTmp);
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
            if (surfaceReady) {
                Canvas canvas = null;
                boolean drewVideo = false;
                try {
                    if (allowHwCanvas && Build.VERSION.SDK_INT >= 26) {
                        canvas = SurfaceModern.lockHardwareCanvas(holder);
                        if (canvas != null) {
                            usedHw = true;
                        } else {
                            allowHwCanvas = false;
                        }
                    }
                    if (canvas == null) {
                        canvas = holder.lockCanvas();
                    }
                    if (canvas == null) {
                        needRetry = true;
                    } else {
                        int cw = canvas.getWidth();
                        int ch = canvas.getHeight();
                        int imeB = v.imeBottom;
                        ViewportMath.Insets eff = v.insets;
                        // Never shrink guest viewport when soft keyboard opens; pan instead.
                        ViewportMath.RectI safe = ViewportMath.computeSafeViewport(cw, ch, eff);
                        int occludedBottom = imeB > 0 ? Math.max(0, imeB - eff.bottom) : 0;

                        if (shown && backBitmap != null && !backBitmap.isRecycled() && gw > 0 && gh > 0) {
                            ViewportMath.ViewerLayout vl = ViewportMath.computeViewerLayout(
                                    v.scaleMode, safe, gw, gh, v.zoom, v.panX, v.panY, occludedBottom);
                            layout = vl;

                            guardPaint.setColor(BACKGROUND);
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

                            if (overlay != null && overlay.surfaceId == headSurfId) {
                                drewVideo = drawStreamOverlay(canvas, vl, overlay, headLeft, headTop);
                            }

                            drawCursorOverlay(canvas, vl, v, headLeft, headTop);
                            overflow = (vl.scrollMaxX > 2 || vl.scrollMaxY > 2);
                            needHudPlace = !v.hudPlaced;
                        } else {
                            canvas.drawColor(BACKGROUND);
                        }

                        if (v.marginPreview) {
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
                    if (canvas != null) {
                        try {
                            holder.unlockCanvasAndPost(canvas);
                            posted = !needRetry;
                        } catch (RuntimeException surfaceLost) {
                            needRetry = true;
                        }
                    }
                    if (posted && drewVideo && overlay.codecType == SpiceProto.VIDEO_CODEC_MJPEG) {
                        session.video.timings.posted(overlay.sequence, System.nanoTime() - overlay.receivedNanos);
                    }
                }
            } else {
                needRetry = true;
            }
        }

        if (needRetry) {
            retry();
            return;
        }

        if (posted) {
            synchronized (lock) { retries = 0; }
            session.renderHwCanvas = usedHw;
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = nowMs;
            }
            fpsFrameCount++;
            long elapsed = nowMs - fpsWindowStartMs;
            if (elapsed >= 1000L) {
                session.renderFps = (int) Math.round((fpsFrameCount * 1000.0) / elapsed);
                fpsFrameCount = 0;
                fpsWindowStartMs = nowMs;
            }
            if (shown && primDrawsSnap == 0L && !markedSnap && hState == DisplayState.HeadState.SHOWN
                    && nudgePrimGen != primGenSnap && !nudgeArmed) {
                nudgeArmed = true;
                handler.removeCallbacks(nudgeRunnable);
                handler.postDelayed(nudgeRunnable, 450L);
            }
        }

        // Step C: notify UI thread ONLY when status/blank/HUD placement actually changed
        if (hState != lastUiHeadState || blank != lastUiBlank
                || overflow != lastUiOverflow || needHudPlace != lastUiFabPlaced) {
            lastUiHeadState = hState;
            lastUiBlank = blank;
            lastUiOverflow = overflow;
            lastUiFabPlaced = needHudPlace;
            final boolean place = needHudPlace;
            handler.post(new Runnable() {
                @Override public void run() { host.onPicture(hState, blank, place); }
            });
        }
    }

    private boolean drawStreamOverlay(
            Canvas canvas, ViewportMath.ViewerLayout vl,
            VideoPipeline.Overlay ov, int headLeft, int headTop) {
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

    /** The virtual cursor is relative to the head on screen, that of the server to the whole surface. */
    private void drawCursorOverlay(Canvas canvas, ViewportMath.ViewerLayout vl, View v, int headLeft, int headTop) {
        if (vl.srcRect.width() <= 0 || vl.srcRect.height() <= 0) return;
        boolean touchpad = v.touchpad;
        boolean localCross = v.crosshair;
        boolean hasVirt = pointer.hasVirtualCursor();
        boolean useVirt = hasVirt && (touchpad || (localCross && !session.isServerMouseMode()));
        CursorState.CursorImage curImg = null;
        int cx, cy;
        boolean vis;
        long gen;
        synchronized (session.cursor.lock) {
            vis = session.cursor.visible;
            curImg = session.cursor.hasImage ? session.cursor.current : null;
            cx = useVirt ? pointer.virtualCursorX() : session.cursor.x - headLeft;
            cy = useVirt ? pointer.virtualCursorY() : session.cursor.y - headTop;
            gen = session.cursor.generation;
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
            drawMonPeekCrosshair(canvas, vx, vy, session.activeMouseButtonsMask());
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
            float r = UiTheme.dp(ctx, 6);
            cursorPaint.setColor(0xFFFFFFFF);
            cursorPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(vx, vy, r, cursorPaint);
            cursorPaint.setColor(0xFF000000);
            cursorPaint.setStyle(Paint.Style.STROKE);
            cursorPaint.setStrokeWidth(Math.max(1f, UiTheme.dp(ctx, 2)));
            canvas.drawCircle(vx, vy, r, cursorPaint);
        }
    }

    private void drawMonPeekCrosshair(Canvas canvas, float vx, float vy, int buttonsMask) {
        float d = ctx.getResources().getDisplayMetrics().density;
        float innerW = Math.max(1.5f, d * 1.15f);
        float outerW = innerW * 3.0f;
        float arm = UiTheme.dp(ctx, 11);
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

    private boolean ensureBitmap(int w, int h) {
        if (backBitmap != null && backW == w && backH == h && !backBitmap.isRecycled()) return true;
        Bitmap.Config cfg = session.budget.preferRgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        long bytes = (session.budget.preferRgb565 ? 2L : 4L) * w * h;
        if (!memory.reserve(bytes)) return false;
        Bitmap replacement;
        try {
            replacement = Bitmap.createBitmap(w, h, cfg);
        } catch (IllegalArgumentException | OutOfMemoryError allocationFailure) {
            memory.release(bytes);
            return false;
        }
        if (Build.VERSION.SDK_INT >= 12) SurfaceModern.setHasAlphaFalse(replacement);
        if (backBitmap != null) backBitmap.recycle();
        memory.release(backBytes);
        backBytes = bytes;
        backBitmap = replacement;
        backW = w;
        backH = h;
        return true;
    }
}
