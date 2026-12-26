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
import android.os.SystemClock;
import android.view.SurfaceHolder;

import org.retespice.core.ViewportMath;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoMemory;

/**
 * Draws the guest screen, the video on top of it and the pointer, on a thread of its own. The thread
 * owns the painter and the pointer image and frees them when it ends. It gets what the UI decides as one View object, so a
 * frame never mixes old and new values.
 */
final class ViewerRenderer {

    static final int BACKGROUND = 0xFF121418;
    private static final int MAX_RETRIES = 30;
    /** After as many failures in a row OpenGL is given up for this viewer. */
    private static final int MAX_GL_FAILURES = 3;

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
    private boolean detach;
    private int retries;

    /** Held while drawing: once setSurfaceReady(false) returns, nothing touches the surface. */
    private final Object surfaceLock = new Object();
    private volatile boolean surfaceReady;
    private volatile int surfaceGen;

    /* The render thread asks for a nudge, the UI thread gives it. */
    private volatile int nudgePrimGen = -1;
    private volatile boolean nudgeArmed;

    /* Render thread only. */
    private ScreenPainter painter;
    private boolean allowGl;
    private int glFailures;
    private int paintedSurfaceGen;
    private long backBytes;
    private int backW;
    private int backH;
    private Bitmap cursorBitmap;
    private long cursorBitmapGen = -1;
    private static final long FALLBACK_GEN = -2L;
    private Bitmap fallbackPointer;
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
        allowGl = Build.VERSION.SDK_INT >= GlPainter.MIN_SDK && !session.budget.preferRgb565
                && !"canvas".equals(session.settings.renderer);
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
            lock.notifyAll();
        }
    }

    void setSurfaceReady(boolean ready) {
        synchronized (surfaceLock) { surfaceReady = ready; }
        if (!ready) detachSurface();
    }

    /** OpenGL holds the surface between two frames too; it has to let go before the surface ends. */
    private void detachSurface() {
        synchronized (lock) {
            if (!running) return;
            detach = true;
            lock.notifyAll();
            long end = SystemClock.uptimeMillis() + 800L;
            try {
                while (detach) {
                    long left = end - SystemClock.uptimeMillis();
                    if (left <= 0L) return;
                    lock.wait(left);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A new surface or a new size. */
    void surfaceChanged() {
        surfaceGen++; // UI thread only
        setSurfaceReady(true);
    }

    void surfaceCreated() {
        surfaceChanged();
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
                boolean full = false;
                boolean leave;
                synchronized (lock) {
                    while (running && !dirty && !detach) lock.wait();
                    if (!running) return;
                    leave = detach;
                    if (!leave) {
                        dirty = false;
                        full = fullUpload;
                        fullUpload = false;
                    }
                }
                if (leave) {
                    if (painter != null) painter.releaseSurface();
                    synchronized (lock) {
                        detach = false;
                        lock.notifyAll();
                    }
                    continue;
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
            dropPainter();
            synchronized (lock) {
                detach = false;
                lock.notifyAll();
            }
            if (cursorBitmap != null) {
                cursorBitmap.recycle();
                cursorBitmap = null;
            }
            if (fallbackPointer != null) fallbackPointer.recycle();
            fallbackPointer = null;
        }
    }

    private ScreenPainter painter() {
        if (painter == null) {
            painter = allowGl ? new GlPainter(holder) : new CanvasPainter(holder, session.budget.preferRgb565);
        }
        return painter;
    }

    /** The next frame starts with a new painter and the whole picture. */
    private void dropPainter() {
        if (painter != null) painter.release();
        painter = null;
        memory.release(backBytes);
        backBytes = 0L;
        backW = backH = 0;
    }

    private void glFailed(String why, boolean forGood) {
        dropPainter();
        if (forGood || ++glFailures >= MAX_GL_FAILURES) allowGl = false;
        session.logRing.append("OpenGL drawing failed: " + why + (allowGl ? "" : "; using Canvas"));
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
                                || backW != gw || backH != gh
                                || uploadedPrimGen != primGenSnap
                                || uploadedHeadsGen != headsGen
                                || uploadedHeadIdx != headIdx
                                || uploadedSurfId != surf.id
                                || uploadedHeadLeft != headLeft
                                || uploadedHeadTop != headTop;
                        if (needFull) {
                            if (!ensurePicture(gw, gh)) {
                                failed(new OutOfMemoryError("guest picture " + gw + "x" + gh));
                                return;
                            }
                            painter.putPixels(surf.pixels, headTop * surf.width + headLeft, surf.width, 0, 0, gw, gh);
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
                                    if (!painter.putPixels(surf.pixels, iy0 * surf.width + ix0, surf.width,
                                            ix0 - headLeft, iy0 - headTop, ix1 - ix0, iy1 - iy0)) {
                                        painter.putPixels(surf.pixels, headTop * surf.width + headLeft,
                                                surf.width, 0, 0, gw, gh);
                                        break;
                                    }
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

        // Step B: draw on the surface, under surfaceLock only
        boolean overflow = false;
        boolean needHudPlace = false;
        boolean posted = false;
        boolean needRetry = false;
        synchronized (surfaceLock) {
            if (surfaceReady) {
                ScreenPainter p = painter();
                boolean drewVideo = false;
                boolean begun = false;
                String glProblem = null;
                if (paintedSurfaceGen != surfaceGen) {
                    paintedSurfaceGen = surfaceGen;
                    p.surfaceChanged();
                }
                try {
                    begun = p.begin();
                    if (!begun) {
                        needRetry = true;
                    } else {
                        int cw = p.width();
                        int ch = p.height();
                        int imeB = v.imeBottom;
                        ViewportMath.Insets eff = v.insets;
                        // Never shrink guest viewport when soft keyboard opens; pan instead.
                        ViewportMath.RectI safe = ViewportMath.computeSafeViewport(cw, ch, eff);
                        int occludedBottom = imeB > 0 ? Math.max(0, imeB - eff.bottom) : 0;

                        if (shown && gw > 0 && gh > 0) {
                            ViewportMath.ViewerLayout vl = ViewportMath.computeViewerLayout(
                                    v.scaleMode, safe, gw, gh, v.zoom, v.panX, v.panY, occludedBottom);
                            layout = vl;

                            int dl = vl.dstRect.left;
                            int dt = vl.dstRect.top;
                            int dr = vl.dstRect.right;
                            int db = vl.dstRect.bottom;
                            if (dt > 0) p.fill(0, 0, cw, dt, BACKGROUND);
                            if (db < ch) p.fill(0, db, cw, ch, BACKGROUND);
                            if (dl > 0) p.fill(0, Math.max(0, dt), dl, Math.min(ch, db), BACKGROUND);
                            if (dr < cw) p.fill(dr, Math.max(0, dt), cw, Math.min(ch, db), BACKGROUND);

                            srcRectTmp.set(vl.srcRect.left, vl.srcRect.top, vl.srcRect.right, vl.srcRect.bottom);
                            dstRectTmp.set(dl, dt, dr, db);
                            p.drawPicture(srcRectTmp, dstRectTmp, vl.crispNearest);

                            if (overlay != null && overlay.surfaceId == headSurfId) {
                                drewVideo = drawStreamOverlay(p, vl, overlay, headLeft, headTop);
                            }

                            drawCursorOverlay(p, vl, v, headLeft, headTop);
                            overflow = (vl.scrollMaxX > 2 || vl.scrollMaxY > 2);
                            needHudPlace = !v.hudPlaced;
                        } else {
                            p.fill(0, 0, cw, ch, BACKGROUND);
                        }

                        if (v.marginPreview) {
                            int red = 0x559B1B30;
                            if (eff.top > 0) p.fill(0, 0, cw, eff.top, red);
                            if (eff.bottom > 0) p.fill(0, ch - eff.bottom, cw, ch, red);
                            if (eff.left > 0) p.fill(0, 0, eff.left, ch, red);
                            if (eff.right > 0) p.fill(cw - eff.right, 0, cw, ch, red);
                        }
                    }
                } catch (RuntimeException surfaceFailure) {
                    needRetry = true;
                    glProblem = surfaceFailure.getMessage();
                } finally {
                    if (begun) {
                        try {
                            p.end();
                            posted = !needRetry;
                        } catch (RuntimeException surfaceLost) {
                            needRetry = true;
                            glProblem = surfaceLost.getMessage();
                        }
                    }
                    if (posted && drewVideo && overlay.codecType == SpiceProto.VIDEO_CODEC_MJPEG) {
                        session.video.timings.posted(overlay.sequence, System.nanoTime() - overlay.receivedNanos);
                    }
                }
                if (glProblem != null && p instanceof GlPainter) glFailed(glProblem, false);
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
            glFailures = 0;
            session.renderPath = painter.name();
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
            ScreenPainter p, ViewportMath.ViewerLayout vl,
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
                p.drawVideo(ov.bitmap, ov.sequence, streamSrcTmp, streamDstTmp, !topDown, il, it, ir, ib);
                drawn = true;
            }
        } else {
            p.drawVideo(ov.bitmap, ov.sequence, streamSrcTmp, streamDstTmp, !topDown,
                    vl.dstRect.left, vl.dstRect.top, vl.dstRect.right, vl.dstRect.bottom);
            drawn = true;
        }
        return drawn;
    }

    /** The virtual cursor is relative to the head on screen, that of the server to the whole surface. */
    private void drawCursorOverlay(ScreenPainter p, ViewportMath.ViewerLayout vl, View v, int headLeft, int headTop) {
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
            drawMonPeekCrosshair(p, vx, vy, session.activeMouseButtonsMask());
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
            // On whole pixels: between them its edges would blur.
            p.drawPointer(cursorBitmap, gen, Math.round(vx - curImg.hotX), Math.round(vy - curImg.hotY));
        } else {
            // Fallback pointer for Touchpad Mode while the guest has not sent one
            if (fallbackPointer == null) fallbackPointer = ring(UiTheme.dp(ctx, 6), Math.max(1f, UiTheme.dp(ctx, 2)));
            float half = fallbackPointer.getWidth() * 0.5f;
            p.drawPointer(fallbackPointer, FALLBACK_GEN, vx - half, vy - half);
        }
    }

    private static Bitmap ring(float r, float stroke) {
        int size = 2 * (int) Math.ceil(r + stroke);
        Bitmap image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(image);
        Paint paint = new Paint();
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(size * 0.5f, size * 0.5f, r, paint);
        paint.setColor(0xFF000000);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        canvas.drawCircle(size * 0.5f, size * 0.5f, r, paint);
        return image;
    }

    /** Black outline around a vivid cross, 3 to 1 (MonPeek style). */
    private void drawMonPeekCrosshair(ScreenPainter p, float vx, float vy, int buttonsMask) {
        float d = ctx.getResources().getDisplayMetrics().density;
        int line = Math.max(1, Math.round(Math.max(1.5f, d * 1.15f)));
        int arm = UiTheme.dp(ctx, 11);
        int left = Math.round(vx - line * 0.5f), top = Math.round(vy - line * 0.5f);
        cross(p, left - line, top - line, 3 * line, arm, CursorState.CROSSHAIR_COLOR_OUTLINE);
        cross(p, left, top, line, arm, CursorState.crosshairColorForButtons(buttonsMask));
    }

    /** On whole pixels, so that every line is equally wide. */
    private static void cross(ScreenPainter p, int left, int top, int line, int arm, int argb) {
        p.fill(left - arm, top, left + line + arm, top + line, argb);
        p.fill(left, top - arm, left + line, top + line + arm, argb);
    }

    /** Room for the guest picture. Without room for a texture the Canvas may still do. */
    private boolean ensurePicture(int w, int h) {
        for (;;) {
            ScreenPainter p = painter();
            if (backW == w && backH == h) return true;
            long bytes = p.pictureBytes(w, h);
            memory.release(backBytes);
            backBytes = 0L;
            backW = backH = 0;
            if (memory.reserve(bytes)) {
                if (p.setPicture(w, h)) {
                    backBytes = bytes;
                    backW = w;
                    backH = h;
                    return true;
                }
                memory.release(bytes);
            }
            if (!(p instanceof GlPainter)) return false;
            glFailed("no picture of " + w + "x" + h, true);
        }
    }
}
