/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Process;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import org.retespice.core.agent.VdAgent;
import org.retespice.core.audio.AudioState;
import org.retespice.core.codec.CodecException;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.input.InputTracker;
import org.retespice.core.input.InputsState;
import org.retespice.core.input.XtScancode;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoNegotiator;
import org.retespice.core.video.StreamReport;
import org.retespice.core.video.VideoQueue;
import org.retespice.core.video.VideoTimings;
import org.retespice.core.video.VideoMemory;
import org.retespice.core.webdav.WebDavServer;

/**
 * Holds a live SPICE session (Main, Display, Inputs, Cursor channels), runs background
 * reader threads, a FIFO input-tx queue, and a separate agent-tx queue for vdagent
 * (auto-resize, clipboard, file transfer) so transfers never stall input.
 * Passwords are never retained here.
 */
final class SpiceSession implements Closeable {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_PENDING_AGENT_CHUNKS = 8192;
    private static final int MAX_INPUT_CMD_QUEUE = 256;
    private static final long RELEASE_KEYS_MS = 300L;
    private static final long MAX_DOWNLOAD_BYTES = 16L * 1024L * 1024L;

    static final class StreamOverlaySnapshot {
        Bitmap bitmap;
        long sequence, receivedNanos;
        int streamId;
        int surfaceId;
        int flags;
        int codecType;
        int w;
        int h;
        int areaW;
        int areaH;
        DisplayState.Rect dest;
        DisplayState.Rect[] clipRects;
    }

    interface SessionListener {
        void onFrameDirty();
        void onCursorChanged();
        void onDisconnected(String reason);
        void onAgentStateChanged(boolean connected);
        void onGuestClipboardText(String text);
        void onIncomingFileOffer(int xferId, String safeName, long sizeBytes);
        void onFileXferNotice(String message);
        /** The guest no longer gets keys, mouse or touch, although the picture goes on. */
        void onInputsLost();
    }

    private static final class OutgoingUpload {
        final int id;
        final String safeName;
        final byte[] data;
        volatile boolean startedSending;

        OutgoingUpload(int id, String safeName, byte[] data) {
            this.id = id;
            this.safeName = safeName;
            this.data = data;
        }
    }

    private static final class IncomingDownload {
        final int id;
        final String safeName;
        final long expectedSize;
        boolean accepted;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();

        IncomingDownload(int id, String safeName, long expectedSize) {
            this.id = id;
            this.safeName = safeName;
            this.expectedSize = expectedSize;
        }
    }

    private static final Object ACTIVE_LOCK = new Object();
    private static SpiceSession activeSession;

    static void setActive(SpiceSession session) {
        SpiceSession prev;
        synchronized (ACTIVE_LOCK) {
            prev = activeSession;
            activeSession = session;
        }
        if (prev != null && prev != session) {
            prev.close();
        }
    }

    static SpiceSession getActive() {
        synchronized (ACTIVE_LOCK) {
            return activeSession;
        }
    }

    static void clearActive(SpiceSession expected) {
        synchronized (ACTIVE_LOCK) {
            if (activeSession == expected) {
                activeSession = null;
            }
        }
    }

    final Profile profile;
    /** True when the server took the connection without a password. */
    volatile boolean openAccess;
    final GlobalSettings settings;
    final LogRing logRing;
    final DisplayBudget budget;
    final DisplayState display;
    final CursorState cursor = new CursorState();
    final InputsState inputs = new InputsState();
    final InputTracker tracker = new InputTracker();
    final SpiceChannel mainCh;
    final SpiceChannel displayCh;
    final SpiceChannel inputsCh;
    final SpiceChannel cursorCh;
    final SpiceChannel playbackCh;
    final SpiceChannel recordCh;
    final SpiceChannel webdavCh;
    final SpiceChannel.MainInit mainInit;
    final SpiceChannel.ChannelId[] channels;
    private final Runnable onPersistSettings;
    private final File receivedDir;
    private final File webdavDir;

    /* Audio & WebDAV state */
    private final AudioState.PlaybackState playbackState = new AudioState.PlaybackState();
    private final AudioState.RecordState recordState = new AudioState.RecordState();
    private final AudioPlaybackEngine playbackEngine = new AudioPlaybackEngine();
    private final AudioRecordEngine recordEngine;
    private volatile WebDavServer webDavServer;
    private final WebDavServer.MuxDemux webDavDemux = new WebDavServer.MuxDemux();
    private volatile boolean webdavPortOpened;

    /* Video negotiation state */
    private final int videoDecMask;
    private final Object videoCtx;
    private final Object jpegCtx;
    private int videoDroppedMask;
    private int videoPreferredFirst;
    private volatile VideoNegotiator.Verdict videoVerdict = VideoNegotiator.Verdict.NONE;
    private volatile int lastJudgedStreamCodec;
    private int displayDecodeErrCount;
    private int cursorDecodeErrCount;
    private int videoDecodeErrCount;
    volatile int renderFps;
    volatile boolean renderHwCanvas;

    private final VideoQueue videoQueue;
    private final StreamReport.Clock mmClock = new StreamReport.Clock();
    private volatile long streamReportsSent;
    final VideoTimings videoTimings = new VideoTimings();
    private long overlaySequence, overlayReceivedNanos;
    final VideoMemory videoMemory;
    private long jpegBytes;
    private int[] videoScratch;
    private int videoUsers;
    private boolean videoReleased;
    private volatile Thread videoDecThread;

    /* Synchronized vdagent Unicode clipboard-paste state */
    private final Object unicodePasteLock = new Object();
    private int unicodePasteSeq;
    private int unicodePasteServedSeq;

    /* Triple-buffered zero-copy video stream overlay */
    private final Object streamOverlayLock = new Object();
    private final boolean streamOverlayEnabled;
    private final Bitmap[] overlayPool = new Bitmap[3];
    private final long[] slotBytes = new long[overlayPool.length];
    private int overlayFrontIdx = -1;
    private int overlayRenderIdx = -1;
    private boolean overlayClosed;
    private boolean overlayActive;
    private int overlayStreamId = -1;
    private int overlaySurfaceId;
    private int overlayFlags;
    private int overlayCodec;
    private int overlayW;
    private int overlayH;
    private int overlayAreaW;
    private int overlayAreaH;
    private DisplayState.Rect overlayDest;
    private DisplayState.Rect[] overlayClipRects;


    /* vdagent state */
    private final Object agentLock = new Object();
    private final VdAgent.RxStream agentRx = new VdAgent.RxStream();
    private final LinkedList<byte[]> agentTxChunks = new LinkedList<byte[]>();
    private final Map<Integer, OutgoingUpload> uploads = new HashMap<Integer, OutgoingUpload>();
    private final Map<Integer, IncomingDownload> downloads = new HashMap<Integer, IncomingDownload>();
    private volatile boolean agentConnected;
    private int agentTxTokens;
    private int agentRxConsumed;
    private int[] guestAgentCaps;
    private int lastSentResizeW;
    private int lastSentResizeH;
    private int lastForcedW;
    private int lastForcedH;
    private int forcedAttempts;
    private long lastForcedMs;
    private volatile String lastHostClipboard = "";
    private int nextXferId = 1;

    volatile long supportedMouseModes;
    volatile long currentMouseMode;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object inputLock = new Object();
    private final LinkedList<Runnable> inputCmdQueue = new LinkedList<Runnable>();
    private final InputsState.MotionCoalescer motionCoalescer = new InputsState.MotionCoalescer();
    private volatile boolean inputsBroken;
    private volatile int activeButtonsMask;

    int activeMouseButtonsMask() {
        return activeButtonsMask;
    }
    private long lastMotionSentMs;
    private final LinkedBlockingQueue<Runnable> agentTxQueue = new LinkedBlockingQueue<Runnable>(256);
    private volatile SessionListener listener;
    private volatile String disconnectReason;
    private volatile boolean started;
    private volatile Thread mainThread;
    private volatile Thread displayThread;
    private volatile Thread inputsThread;
    private volatile Thread cursorThread;
    private volatile Thread playbackThread;
    private volatile Thread recordThread;
    private volatile Thread webdavThread;
    private volatile Thread inputTxThread;
    private volatile Thread agentTxThread;

    SpiceSession(
            Profile profile,
            GlobalSettings settings,
            LogRing logRing,
            DisplayBudget budget,
            SpiceChannel mainCh,
            SpiceChannel displayCh,
            SpiceChannel inputsCh,
            SpiceChannel cursorCh,
            SpiceChannel playbackCh,
            SpiceChannel recordCh,
            SpiceChannel webdavCh,
            File webdavDir,
            SpiceChannel.MainInit mainInit,
            SpiceChannel.ChannelId[] channels,
            Runnable onPersistSettings,
            int videoDecMask,
            File receivedDir) {
        this.profile = profile;
        this.settings = settings;
        this.logRing = logRing;
        this.budget = budget;
        long heap = Runtime.getRuntime().maxMemory();
        this.videoQueue = new VideoQueue((int) Math.min(heap / 8, budget.maxSurfaceBytes));
        this.videoMemory = new VideoMemory(heap / 2);
        this.display = new DisplayState(budget);
        this.streamOverlayEnabled = (Build.VERSION.SDK_INT >= 11 && !budget.preferRgb565);
        if (Build.VERSION.SDK_INT >= 11) {
            final Object jctx = JpegModern.createContext();
            this.jpegCtx = jctx;
            this.display.jpegDecoder = new DisplayState.JpegDecoder() {
                @Override
                public boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb) {
                    long bytes = 4L * expectedW * expectedH;
                    if (!videoMemory.reserve(2 * bytes)) return false;
                    boolean retained = false;
                    try {
                        if (!JpegModern.decode(jctx, data, off, len, expectedW, expectedH, outArgb)) return false;
                        if (JpegModern.retainedBytes(jctx) == bytes) {
                            videoMemory.release(jpegBytes);
                            jpegBytes = bytes;
                            retained = true;
                        }
                        return true;
                    } finally {
                        videoMemory.release(retained ? bytes : 2 * bytes);
                    }
                }
            };
        } else {
            this.jpegCtx = null;
            this.display.jpegDecoder = new AndroidJpegDecoder();
        }
        this.mainCh = mainCh;
        this.displayCh = displayCh;
        this.inputsCh = inputsCh;
        this.cursorCh = cursorCh;
        this.playbackCh = playbackCh;
        this.recordCh = recordCh;
        this.webdavCh = webdavCh;
        this.webdavDir = webdavDir;
        this.mainInit = mainInit;
        if (settings.streamReport && mainInit != null) {
            mmClock.set(mainInit.multiMediaTime, mainInit.multiMediaNanos / 1000000L);
            display.mmClock = mmClock;
        }
        this.channels = channels;
        this.onPersistSettings = onPersistSettings;
        this.videoDecMask = videoDecMask;
        this.receivedDir = receivedDir;
        this.recordEngine = new AudioRecordEngine(recordState, logRing);
        byte[] pref = VideoNegotiator.preferenceOrder(videoDecMask, 0);
        this.videoPreferredFirst = pref.length > 0 ? (pref[0] & 0xFF) : SpiceProto.VIDEO_CODEC_MJPEG;

        if (Build.VERSION.SDK_INT >= 16 && videoDecMask != 0) {
            final Object ctx = MediaCodecModern.createContext();
            this.videoCtx = ctx;
            this.display.videoDecoder = new DisplayState.VideoDecoder() {
                @Override
                public int decode(int streamId, int codecType, byte[] data, int off, int len,
                                  int w, int h, int[] outArgb) {
                    return MediaCodecModern.decodeFrame(ctx, streamId, codecType, data, off, len, w, h, outArgb);
                }

                @Override
                public void destroyStream(int streamId) {
                    MediaCodecModern.destroyStream(ctx, streamId);
                }

                @Override
                public void destroyAllStreams() {
                    MediaCodecModern.destroyAll(ctx);
                }
            };
        } else {
            this.videoCtx = null;
        }

        if (mainInit != null) {
            this.supportedMouseModes = mainInit.supportedMouseModes;
            this.currentMouseMode = mainInit.currentMouseMode;
        }
    }

    void persistSettings() {
        if (onPersistSettings != null) {
            try { onPersistSettings.run(); } catch (Throwable ignored) {}
        }
    }

    void setListener(SessionListener l) {
        this.listener = l;
        if (l != null) {
            if (disconnectReason != null) {
                l.onDisconnected(disconnectReason);
            }
            if (agentConnected) {
                l.onAgentStateChanged(true);
            }
            if (inputsBroken && !closed.get()) l.onInputsLost();
            boolean hasPrimary;
            synchronized (display.lock) {
                hasPrimary = (display.primarySurface() != null);
            }
            if (hasPrimary) {
                l.onFrameDirty();
            }
        }
    }

    boolean acquireStreamOverlay(StreamOverlaySnapshot out) {
        if (!streamOverlayEnabled || out == null) return false;
        synchronized (streamOverlayLock) {
            if (overlayClosed || overlayRenderIdx >= 0 || !overlayActive || overlayFrontIdx < 0) {
                return false;
            }
            Bitmap bmp = overlayPool[overlayFrontIdx];
            if (bmp == null || bmp.isRecycled()) {
                return false;
            }
            overlayRenderIdx = overlayFrontIdx;
            out.bitmap = bmp;
            out.sequence = overlaySequence;
            out.receivedNanos = overlayReceivedNanos;
            out.streamId = overlayStreamId;
            out.surfaceId = overlaySurfaceId;
            out.flags = overlayFlags;
            out.codecType = overlayCodec;
            out.w = overlayW;
            out.h = overlayH;
            out.areaW = overlayAreaW;
            out.areaH = overlayAreaH;
            out.dest = overlayDest;
            out.clipRects = overlayClipRects;
            return true;
        }
    }

    void releaseStreamOverlay() {
        synchronized (streamOverlayLock) {
            overlayRenderIdx = -1;
            if (videoReleased) {
                recycleOverlayPoolLocked();
            }
        }
    }

    private void recycleOverlayPoolLocked() {
        for (int i = 0; i < overlayPool.length; i++) {
            Bitmap b = overlayPool[i];
            if (b != null) {
                try {
                    if (!b.isRecycled()) b.recycle();
                } catch (Throwable ignored) {}
                overlayPool[i] = null;
                videoMemory.release(slotBytes[i]);
                slotBytes[i] = 0;
            }
        }
        overlayFrontIdx = -1;
        overlayActive = false;
        overlayStreamId = -1;
        overlayDest = null;
        overlayClipRects = null;
    }

    private int pickFreeOverlaySlot() {
        synchronized (streamOverlayLock) {
            for (int i = 0; i < overlayPool.length; i++) {
                if (i != overlayFrontIdx && i != overlayRenderIdx) {
                    return i;
                }
            }
        }
        return -1;
    }

    // Only the MJPEG consumer or the display producer after awaitIdle can write.
    private void flushStreamOverlayToSurface() throws IOException {
        Bitmap bmp;
        int sId, flags, w, h, areaW, areaH;
        DisplayState.Rect dest;
        DisplayState.Rect[] clipRects;
        synchronized (streamOverlayLock) {
            if (overlayClosed || !overlayActive || overlayFrontIdx < 0) return;
            bmp = overlayPool[overlayFrontIdx];
            if (bmp == null || bmp.isRecycled()) {
                overlayActive = false;
                overlayStreamId = -1;
                overlayDest = null;
                overlayClipRects = null;
                return;
            }
            sId = overlaySurfaceId;
            flags = overlayFlags;
            w = overlayW;
            h = overlayH;
            areaW = overlayAreaW;
            areaH = overlayAreaH;
            dest = overlayDest;
            clipRects = overlayClipRects;
            overlayActive = false;
            overlayStreamId = -1;
            overlayDest = null;
            overlayClipRects = null;
        }
        int need = w * h;
        if (need <= 0 || dest == null || !DisplayState.visibleClip(clipRects)) return;
        int[] pixels = scratch(need);
        try {
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        } catch (RuntimeException ex) {
            throw new IOException("video readback failed");
        }
        synchronized (display.lock) {
            display.blitRawStreamOverlay(sId, flags, w, h, areaW, areaH, dest, clipRects, pixels);
        }
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean isAgentConnected() {
        return agentConnected;
    }

    boolean isServerMouseMode() {
        return currentMouseMode == SpiceProto.MOUSE_MODE_SERVER;
    }

    String disconnectReason() {
        return disconnectReason;
    }

    synchronized void start() {
        if (started || closed.get()) return;
        started = true;
        try {
            startThreads();
        } catch (Throwable t) {
            fail("start", t);
        }
    }

    private void startThreads() {

        try { mainCh.setReadTimeout(0); } catch (IOException ignored) {}
        try { displayCh.setReadTimeout(0); } catch (IOException ignored) {}
        if (inputsCh != null) {
            try { inputsCh.setReadTimeout(0); } catch (IOException ignored) {}
        }
        if (cursorCh != null) {
            try { cursorCh.setReadTimeout(0); } catch (IOException ignored) {}
        }
        if (playbackCh != null) {
            try { playbackCh.setReadTimeout(0); } catch (IOException ignored) {}
        }
        if (recordCh != null) {
            try { recordCh.setReadTimeout(0); } catch (IOException ignored) {}
        }
        if (webdavCh != null) {
            try { webdavCh.setReadTimeout(0); } catch (IOException ignored) {}
        }

        agentTxThread = spawnDaemon("retespice-agent-tx", new Runnable() {
            @Override public void run() { runAgentTxLoop(); }
        });
        mainThread = spawnDaemon("retespice-main", new Runnable() {
            @Override public void run() { runMainLoop(); }
        });
        if (streamOverlayEnabled) videoDecThread = startVideoThread(true);
        displayThread = startVideoThread(false);
        if (inputsCh != null) {
            inputsThread = spawnDaemon("retespice-inputs", new Runnable() {
                @Override public void run() { runInputsLoop(); }
            });
            inputTxThread = spawnDaemon("retespice-input-tx", new Runnable() {
                @Override public void run() { runInputTxLoop(); }
            });
        }
        if (cursorCh != null) {
            cursorThread = spawnDaemon("retespice-cursor", new Runnable() {
                @Override public void run() { runCursorLoop(); }
            });
        }
        if (playbackCh != null) {
            playbackThread = spawnDaemon("retespice-playback", new Runnable() {
                @Override public void run() { runPlaybackLoop(); }
            });
        }
        if (recordCh != null) {
            recordThread = spawnDaemon("retespice-record", new Runnable() {
                @Override public void run() { runRecordLoop(); }
            });
        }
        if (webdavCh != null && webdavDir != null) {
            try {
                WebDavServer.LocalFileBackend backend = new WebDavServer.LocalFileBackend(webdavDir);
                final SpiceChannel wd = webdavCh;
                webDavServer = new WebDavServer(backend, settings.webdavReadonly,
                        new WebDavServer.TxCallback() {
                            @Override public void onTxMuxFrame(byte[] muxFrame) throws IOException {
                                wd.sendSpiceVmcData(muxFrame, 0, muxFrame.length);
                            }
                        });
                webdavThread = spawnDaemon("retespice-webdav", new Runnable() {
                    @Override public void run() { runWebDavLoop(); }
                });
            } catch (IOException ex) {
                logRing.append("[WebDAV] init failed: " + ex.getMessage());
            }
        }
    }

    private Thread startVideoThread(final boolean decoder) {
        synchronized (streamOverlayLock) {
            if (overlayClosed) return null;
            videoUsers++;
        }
        boolean launched = false;
        try {
            Thread t = spawnDaemon(decoder ? "retespice-video-dec" : "retespice-display", new Runnable() {
                @Override public void run() {
                    try {
                        if (decoder) runVideoDecLoop();
                        else runDisplayLoop();
                    } finally {
                        videoQueue.close();
                        finishVideoUser();
                    }
                }
            });
            launched = true;
            return t;
        } finally {
            if (!launched) finishVideoUser();
        }
    }

    private void finishVideoUser() {
        synchronized (streamOverlayLock) { videoUsers--; }
        releaseVideoIfIdle();
    }

    private void releaseVideoIfIdle() {
        synchronized (streamOverlayLock) {
            if (!overlayClosed || videoUsers != 0 || videoReleased) return;
            videoReleased = true;
            if (videoScratch != null) videoMemory.release(4L * videoScratch.length);
            videoScratch = null;
            videoMemory.release(jpegBytes);
            jpegBytes = 0;
            if (overlayRenderIdx < 0) recycleOverlayPoolLocked();
        }
        // DisplayState also owns the MediaCodec context.
        synchronized (display.lock) { display.destroy(); }
        if (Build.VERSION.SDK_INT >= 11 && jpegCtx != null) JpegModern.destroy(jpegCtx);
    }

    /** Every thread of the session starts here: what it does not handle ends this session, not the app. */
    private Thread spawnDaemon(final String name, final Runnable r) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    r.run();
                } catch (Throwable failure) {
                    fail(name, failure);
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Ends the session after a failure that no channel can handle, such as no memory. */
    void fail(String where, Throwable failure) {
        try {
            if (!closed.get()) {
                notifyDisconnected(failure instanceof OutOfMemoryError
                        ? "out of memory (" + where + ")" : where + ": " + failure);
            }
        } catch (Throwable ignored) {
            // Out of memory again: closing below is what frees it.
        } finally {
            close();
        }
    }

    private void offerInputCmdLocked(Runnable r) {
        if (inputCmdQueue.size() >= MAX_INPUT_CMD_QUEUE) {
            inputCmdQueue.removeFirst();
        }
        inputCmdQueue.addLast(r);
    }

    private void markInputsBroken(Exception ex) {
        boolean first;
        synchronized (inputLock) {
            first = !inputsBroken && !closed.get();
            inputsBroken = true;
            inputCmdQueue.clear();
            motionCoalescer.clear();
            inputLock.notifyAll();
        }
        if (first) {
            logRing.append("Inputs channel lost: " + ex.getMessage());
            SessionListener l = listener;
            if (l != null) l.onInputsLost();
        }
    }

    private void enqueueInput(Runnable r) {
        if (closed.get() || inputsBroken || inputsCh == null) return;
        synchronized (inputLock) {
            offerInputCmdLocked(r);
            inputLock.notifyAll();
        }
    }

    private void enqueueAgentTask(Runnable r) {
        if (closed.get()) return;
        if (!agentTxQueue.offer(r)) {
            logRing.append("agent-tx queue full; dropping task");
        }
    }

    void sendMouseMoveAbsolute(final int gx, final int gy, final int displayId) {
        if (closed.get() || inputsBroken || inputsCh == null) return;
        synchronized (inputLock) {
            motionCoalescer.enqueuePosition(gx, gy, displayId);
            inputLock.notifyAll();
        }
    }

    void sendMouseMoveRelative(final int dx, final int dy) {
        if (dx == 0 && dy == 0) return;
        if (closed.get() || inputsBroken || inputsCh == null) return;
        synchronized (inputLock) {
            motionCoalescer.enqueueMotion(dx, dy);
            inputLock.notifyAll();
        }
    }

    void sendMouseButton(final int button, final boolean down) {
        if (closed.get() || inputsBroken || inputsCh == null) return;
        synchronized (inputLock) {
            int bMask = InputTracker.buttonToMask(button);
            if (bMask != 0) {
                activeButtonsMask = down ? (activeButtonsMask | bMask) : (activeButtonsMask & ~bMask);
            }
            final int[] snap = new int[3];
            if (motionCoalescer.takePosition(snap)) {
                offerInputCmdLocked(new Runnable() {
                    @Override public void run() {
                        try {
                            InputsState.sendMousePosition(inputsCh, snap[0], snap[1], tracker.buttonsMask(), snap[2]);
                            synchronized (inputLock) {
                                inputs.motionsInFlight++;
                                lastMotionSentMs = System.currentTimeMillis();
                            }
                        } catch (IOException ex) {
                            markInputsBroken(ex);
                        }
                    }
                });
            }
            offerInputCmdLocked(new Runnable() {
                @Override public void run() {
                    try {
                        tracker.onMouseButton(button, down);
                        int mask = tracker.buttonsMask();
                        if (down) {
                            InputsState.sendMousePress(inputsCh, button, mask);
                        } else {
                            InputsState.sendMouseRelease(inputsCh, button, mask);
                        }
                    } catch (IOException ex) {
                        markInputsBroken(ex);
                    }
                }
            });
            inputLock.notifyAll();
        }
    }

    void sendMouseWheel(final int steps) {
        if (steps == 0) return;
        final int btn = steps > 0 ? SpiceProto.MOUSE_BUTTON_UP : SpiceProto.MOUSE_BUTTON_DOWN;
        final int count = Math.min(8, Math.abs(steps));
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < count; i++) {
                        int mask = tracker.buttonsMask();
                        inputsCh.writeMsgBuffered(SpiceProto.MSGC_INPUTS_MOUSE_PRESS,
                                InputsState.encodeMouseButton(btn, mask | InputTracker.buttonToMask(btn)));
                        inputsCh.writeMsgBuffered(SpiceProto.MSGC_INPUTS_MOUSE_RELEASE,
                                InputsState.encodeMouseButton(btn, mask));
                    }
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendKey(final int xtMake, final boolean down) {
        if (xtMake == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    tracker.onKey(xtMake, down);
                    if (down) {
                        InputsState.sendKeyDown(inputsCh, xtMake);
                    } else {
                        InputsState.sendKeyUp(inputsCh, xtMake);
                    }
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendKeyRepeatDown(final int xtMake) {
        if (xtMake == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    if (!tracker.isKeyDown(xtMake)) {
                        tracker.onKey(xtMake, true);
                    }
                    InputsState.sendKeyDown(inputsCh, xtMake);
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendKeyWithModifiers(
            final int xtMake, final boolean down,
            final boolean needCtrl, final boolean needAlt,
            final boolean needShift, final boolean needMeta) {
        if (xtMake == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    if (down) {
                        if (needCtrl) { tracker.onKey(XtScancode.LCTRL, true); InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LCTRL); }
                        if (needAlt) { tracker.onKey(XtScancode.LALT, true); InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LALT); }
                        if (needShift) { tracker.onKey(XtScancode.LSHIFT, true); InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LSHIFT); }
                        if (needMeta) { tracker.onKey(XtScancode.LWIN, true); InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LWIN); }
                        tracker.onKey(xtMake, true);
                        InputsState.sendKeyDownBuffered(inputsCh, xtMake);
                    } else {
                        tracker.onKey(xtMake, false);
                        InputsState.sendKeyUpBuffered(inputsCh, xtMake);
                        if (needMeta) { tracker.onKey(XtScancode.LWIN, false); InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LWIN); }
                        if (needShift) { tracker.onKey(XtScancode.LSHIFT, false); InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LSHIFT); }
                        if (needAlt) { tracker.onKey(XtScancode.LALT, false); InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LALT); }
                        if (needCtrl) { tracker.onKey(XtScancode.LCTRL, false); InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LCTRL); }
                    }
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendKeyTap(final int xtMake) {
        if (xtMake == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    InputsState.sendKeyDownBuffered(inputsCh, xtMake);
                    InputsState.sendKeyUpBuffered(inputsCh, xtMake);
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendBackspaces(final int count) {
        final int n = Math.min(64, Math.max(0, count));
        if (n == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < n; i++) {
                        InputsState.sendKeyDownBuffered(inputsCh, XtScancode.BACKSPACE);
                        InputsState.sendKeyUpBuffered(inputsCh, XtScancode.BACKSPACE);
                    }
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendForwardDeletes(final int count) {
        final int n = Math.min(64, Math.max(0, count));
        if (n == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < n; i++) {
                        InputsState.sendKeyDownBuffered(inputsCh, XtScancode.DELETE);
                        InputsState.sendKeyUpBuffered(inputsCh, XtScancode.DELETE);
                    }
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendAsciiText(final String text) {
        if (text == null || text.length() == 0) return;
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    sendAsciiTextNow(text);
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    private void sendAsciiTextNow(String text) throws IOException {
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            int packed = XtScancode.asciiToKey(text.charAt(i));
            if (packed == 0) continue;
            boolean shift = (packed & XtScancode.SHIFT_FLAG) != 0;
            int make = packed & ~XtScancode.SHIFT_FLAG;
            if (shift) InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LSHIFT);
            InputsState.sendKeyDownBuffered(inputsCh, make);
            InputsState.sendKeyUpBuffered(inputsCh, make);
            if (shift) InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LSHIFT);
            any = true;
        }
        if (any) {
            inputsCh.flushTx();
        }
    }

    boolean canUnicodeClipboardPaste() {
        String mode = settings.clipboardMode;
        return agentConnected && !"off".equals(mode) && !"guest_to_host".equals(mode);
    }

    void sendHangulAs2Beolsik(String text) {
        String ascii = XtScancode.hangulTo2BeolsikAscii(text);
        if (ascii.length() > 0) sendAsciiText(ascii);
    }

    void sendUnicodeTextViaClipboard(final String text) {
        if (text == null || text.length() == 0) return;
        if (!canUnicodeClipboardPaste()) {
            sendHangulAs2Beolsik(text);
            return;
        }
        enqueueInput(new Runnable() {
            @Override public void run() {
                int mySeq;
                synchronized (unicodePasteLock) {
                    mySeq = ++unicodePasteSeq;
                    unicodePasteServedSeq = 0;
                }
                if (!pushHostClipboardText(text)) {
                    try {
                        String fallback = XtScancode.hangulTo2BeolsikAscii(text);
                        if (fallback.length() > 0) sendAsciiTextNow(fallback);
                    } catch (IOException ex) {
                        markInputsBroken(ex);
                    }
                    return;
                }
                boolean served = false;
                long deadline = System.currentTimeMillis() + 250L;
                synchronized (unicodePasteLock) {
                    while (!closed.get() && unicodePasteServedSeq != mySeq) {
                        long rem = deadline - System.currentTimeMillis();
                        if (rem <= 0L) break;
                        try {
                            unicodePasteLock.wait(rem);
                        } catch (InterruptedException ignored) {
                            return;
                        }
                    }
                    served = (unicodePasteServedSeq == mySeq);
                }
                if (!served || closed.get()) {
                    try {
                        String fallback = XtScancode.hangulTo2BeolsikAscii(text);
                        if (fallback.length() > 0) sendAsciiTextNow(fallback);
                    } catch (IOException ex) {
                        markInputsBroken(ex);
                    }
                    return;
                }
                try {
                    Thread.sleep(15L);
                } catch (InterruptedException ignored) {
                    return;
                }
                try {
                    InputsState.sendKeyDownBuffered(inputsCh, XtScancode.LCTRL);
                    InputsState.sendKeyDownBuffered(inputsCh, 0x2F /* V */);
                    InputsState.sendKeyUpBuffered(inputsCh, 0x2F /* V */);
                    InputsState.sendKeyUpBuffered(inputsCh, XtScancode.LCTRL);
                    inputsCh.flushTx();
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void sendCtrlAltDel() {
        enqueueInput(new Runnable() {
            @Override public void run() {
                try {
                    InputsState.sendCtrlAltDel(inputsCh);
                } catch (IOException ex) {
                    markInputsBroken(ex);
                }
            }
        });
    }

    void releaseAllInputs() {
        activeButtonsMask = 0;
        enqueueInput(new Runnable() {
            @Override public void run() {
                tracker.releaseAll(inputsCh);
            }
        });
    }

    /* ================= vdagent public API ================= */

    boolean sendMonitorsConfig(int width, int height, boolean force) {
        int w = Math.max(GlobalSettings.FORCED_W_MIN, Math.min(GlobalSettings.FORCED_W_MAX, width));
        int h = Math.max(GlobalSettings.FORCED_H_MIN, Math.min(GlobalSettings.FORCED_H_MAX, height));
        synchronized (agentLock) {
            if (!agentConnected) return false;
            if (!force && w == lastSentResizeW && h == lastSentResizeH) return true;
            lastSentResizeW = w;
            lastSentResizeH = h;
        }
        byte[] payload = VdAgent.encodeSingleMonitor(w, h);
        enqueueAgentMessage(VdAgent.MONITORS_CONFIG, payload);
        logRing.append("[vdagent] MONITORS_CONFIG " + w + "x" + h);
        return true;
    }

    boolean applyCustomResolution(int width, int height, boolean keepFixed) {
        settings.forceResolution = keepFixed;
        settings.forcedWidth = width;
        settings.forcedHeight = height;
        settings.normalize();
        persistSettings();
        int tw = settings.forcedWidth;
        int th = settings.forcedHeight;
        synchronized (agentLock) {
            forcedAttempts = 0;
            lastForcedW = tw;
            lastForcedH = th;
            lastForcedMs = System.currentTimeMillis();
        }
        return sendMonitorsConfig(tw, th, true);
    }

    boolean redrawGuestScreen(final int curW, final int curH) {
        if (!agentConnected || curW < 320 || curH < 200) return false;
        final int bounceW = Math.max(320, curW - 8);
        sendMonitorsConfig(bounceW, curH, true);
        spawnDaemon("retespice-redraw-bounce", new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (!closed.get() && agentConnected) {
                    sendMonitorsConfig(curW, curH, true);
                }
            }
        });
        return true;
    }

    boolean pushHostClipboardText(String text) {
        String mode = settings.clipboardMode;
        if (!agentConnected || "off".equals(mode) || "guest_to_host".equals(mode)) {
            return false;
        }
        lastHostClipboard = text == null ? "" : text;
        boolean hasSel = guestHasSelection();
        byte[] payload = VdAgent.encodeClipboardGrab(
                hasSel, VdAgent.CLIPBOARD_SELECTION_CLIPBOARD,
                new int[] { VdAgent.CLIPBOARD_UTF8_TEXT });
        enqueueAgentMessage(VdAgent.CLIPBOARD_GRAB, payload);
        logRing.append("[vdagent] CLIPBOARD_GRAB (" + lastHostClipboard.length() + " chars)");
        return true;
    }

    boolean uploadFile(String filename, byte[] data) {
        if (!agentConnected || !settings.fileXferEnabled || data == null) return false;
        String safe = VdAgent.sanitizeFilename(filename);
        int id;
        synchronized (agentLock) {
            id = nextXferId++;
            uploads.put(Integer.valueOf(id), new OutgoingUpload(id, safe, data));
        }
        byte[] start = VdAgent.encodeFileXferStart(id, safe, data.length);
        enqueueAgentMessage(VdAgent.FILE_XFER_START, start);
        logRing.append("[vdagent] FILE_XFER_START id=" + id + " " + safe + " (" + data.length + " B)");
        return true;
    }

    void respondIncomingDownload(int xferId, boolean accept) {
        IncomingDownload dl;
        synchronized (agentLock) {
            dl = downloads.get(Integer.valueOf(xferId));
            if (dl == null) return;
            if (!accept) {
                downloads.remove(Integer.valueOf(xferId));
            } else {
                dl.accepted = true;
            }
        }
        int status = accept
                ? VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA
                : VdAgent.FILE_XFER_STATUS_CANCELLED;
        enqueueAgentMessage(VdAgent.FILE_XFER_STATUS, VdAgent.encodeFileXferStatus(xferId, status));
        logRing.append("[vdagent] Incoming file id=" + xferId + " -> " + VdAgent.statusName(status));
    }

    private boolean guestHasSelection() {
        synchronized (agentLock) {
            return guestAgentCaps == null
                    || VdAgent.hasCap(guestAgentCaps, VdAgent.CAP_CLIPBOARD_SELECTION);
        }
    }

    private boolean guestWantsCrlf() {
        synchronized (agentLock) {
            return guestAgentCaps != null
                    && VdAgent.hasCap(guestAgentCaps, VdAgent.CAP_GUEST_LINEEND_CRLF)
                    && !VdAgent.hasCap(guestAgentCaps, VdAgent.CAP_GUEST_LINEEND_LF);
        }
    }

    private void enqueueAgentMessage(int type, byte[] payload) {
        List<byte[]> chunks = VdAgent.packAndChunk(type, 0L, payload);
        synchronized (agentLock) {
            if (!agentConnected) return;
            if (agentTxChunks.size() + chunks.size() > MAX_PENDING_AGENT_CHUNKS) {
                logRing.append("[vdagent] TX queue limit reached; dropping msg type=" + type);
                return;
            }
            for (int i = 0; i < chunks.size(); i++) {
                agentTxChunks.addLast(chunks.get(i));
            }
        }
        scheduleAgentFlush();
    }

    private void scheduleAgentFlush() {
        enqueueAgentTask(new Runnable() {
            @Override public void run() { flushAgentChunks(); }
        });
    }

    private void flushAgentChunks() {
        while (!closed.get()) {
            byte[] next;
            synchronized (agentLock) {
                if (!agentConnected || agentTxTokens <= 0 || agentTxChunks.isEmpty()) {
                    return;
                }
                next = agentTxChunks.removeFirst();
                agentTxTokens--;
            }
            try {
                mainCh.sendAgentData(next);
            } catch (IOException ex) {
                logRing.append("[vdagent] AGENT_DATA tx failed: " + ex.getMessage());
                return;
            }
        }
    }

    private void handleAgentConnected(int initialTokens) {
        int tokens = initialTokens > 0 ? initialTokens : VdAgent.DEFAULT_RX_TOKENS;
        synchronized (agentLock) {
            agentRx.reset();
            agentTxChunks.clear();
            uploads.clear();
            downloads.clear();
            agentConnected = true;
            agentTxTokens = tokens;
            agentRxConsumed = 0;
            guestAgentCaps = null;
            lastSentResizeW = 0;
            lastSentResizeH = 0;
            lastForcedW = 0;
            lastForcedH = 0;
            forcedAttempts = 0;
            lastForcedMs = 0L;
        }
        try {
            mainCh.sendAgentStart(VdAgent.DEFAULT_RX_TOKENS);
        } catch (IOException ex) {
            logRing.append("[vdagent] AGENT_START tx failed: " + ex.getMessage());
            return;
        }
        int capsWord = VdAgent.clientCapsWord(settings.fileXferEnabled);
        enqueueAgentMessage(VdAgent.ANNOUNCE_CAPABILITIES,
                VdAgent.encodeAnnounceCaps(true, new int[] { capsWord }));
        enqueueAgentMessage(VdAgent.MAX_CLIPBOARD,
                VdAgent.encodeMaxClipboard(VdAgent.DEFAULT_MAX_CLIPBOARD));
        logRing.append("Main: vdagent connected (tokens=" + tokens + ")");
        if (settings.forceResolution) {
            int fw = settings.forcedWidth;
            int fh = settings.forcedHeight;
            synchronized (agentLock) {
                lastForcedW = fw;
                lastForcedH = fh;
                lastForcedMs = System.currentTimeMillis();
                forcedAttempts = 0;
            }
            sendMonitorsConfig(fw, fh, true);
        }
        SessionListener l = listener;
        if (l != null) l.onAgentStateChanged(true);
    }

    private void handleAgentDisconnected() {
        synchronized (agentLock) {
            agentConnected = false;
            agentRx.reset();
            agentTxChunks.clear();
            uploads.clear();
            downloads.clear();
            agentTxTokens = 0;
            agentRxConsumed = 0;
            guestAgentCaps = null;
            lastSentResizeW = 0;
            lastSentResizeH = 0;
        }
        logRing.append("Main: vdagent disconnected");
        SessionListener l = listener;
        if (l != null) l.onAgentStateChanged(false);
    }

    private final VdAgent.RxStream.MessageHandler agentHandler = new VdAgent.RxStream.MessageHandler() {
        @Override
        public void onMessage(int type, long opaque, byte[] payload) {
            try {
                handleAgentMessage(type, payload);
            } catch (Exception ex) {
                logRing.append("[vdagent] RX msg=" + type + " error: " + ex.getMessage());
            }
        }
    };

    private void handleAgentMessage(int type, byte[] payload) {
        switch (type) {
            case VdAgent.ANNOUNCE_CAPABILITIES: {
                VdAgent.AnnounceCaps ac = VdAgent.parseAnnounceCaps(payload);
                synchronized (agentLock) {
                    guestAgentCaps = ac.caps;
                }
                if (ac.request) {
                    int capsWord = VdAgent.clientCapsWord(settings.fileXferEnabled);
                    enqueueAgentMessage(VdAgent.ANNOUNCE_CAPABILITIES,
                            VdAgent.encodeAnnounceCaps(false, new int[] { capsWord }));
                }
                logRing.append("[vdagent] guest caps received (req=" + ac.request + ")");
                break;
            }
            case VdAgent.CLIPBOARD_GRAB: {
                String mode = settings.clipboardMode;
                if ("off".equals(mode) || "host_to_guest".equals(mode)) break;
                boolean hasSel = guestHasSelection();
                VdAgent.ClipboardGrab grab = VdAgent.parseClipboardGrab(hasSel, payload);
                if (grab.hasType(VdAgent.CLIPBOARD_UTF8_TEXT)) {
                    enqueueAgentMessage(VdAgent.CLIPBOARD_REQUEST,
                            VdAgent.encodeClipboardRequest(hasSel, grab.selection, VdAgent.CLIPBOARD_UTF8_TEXT));
                }
                break;
            }
            case VdAgent.CLIPBOARD: {
                String mode = settings.clipboardMode;
                if ("off".equals(mode) || "host_to_guest".equals(mode)) break;
                boolean hasSel = guestHasSelection();
                VdAgent.ClipboardData cd = VdAgent.parseClipboardData(hasSel, payload);
                if (cd.type == VdAgent.CLIPBOARD_UTF8_TEXT) {
                    String text = VdAgent.decodeUtf8Clipboard(cd.data);
                    SessionListener l = listener;
                    if (l != null) l.onGuestClipboardText(text);
                }
                break;
            }
            case VdAgent.CLIPBOARD_REQUEST: {
                String mode = settings.clipboardMode;
                if ("off".equals(mode) || "guest_to_host".equals(mode)) break;
                boolean hasSel = guestHasSelection();
                VdAgent.ClipboardRequest req = VdAgent.parseClipboardRequest(hasSel, payload);
                if (req.type == VdAgent.CLIPBOARD_UTF8_TEXT) {
                    String norm = VdAgent.normalizeLineEndings(lastHostClipboard, guestWantsCrlf());
                    byte[] bytes = norm.getBytes(UTF8);
                    enqueueAgentMessage(VdAgent.CLIPBOARD,
                            VdAgent.encodeClipboardData(hasSel, req.selection, VdAgent.CLIPBOARD_UTF8_TEXT, bytes));
                    enqueueAgentTask(new Runnable() {
                        @Override public void run() {
                            synchronized (unicodePasteLock) {
                                unicodePasteServedSeq = unicodePasteSeq;
                                unicodePasteLock.notifyAll();
                            }
                        }
                    });
                }
                break;
            }
            case VdAgent.FILE_XFER_STATUS: {
                VdAgent.FileXferStatus st = VdAgent.parseFileXferStatus(payload);
                OutgoingUpload up;
                synchronized (agentLock) {
                    up = uploads.get(Integer.valueOf(st.id));
                }
                if (up == null) break;
                if (st.result == VdAgent.FILE_XFER_STATUS_CAN_SEND_DATA) {
                    if (!up.startedSending) {
                        up.startedSending = true;
                        startUploadPump(up);
                    }
                } else {
                    synchronized (agentLock) {
                        uploads.remove(Integer.valueOf(st.id));
                    }
                    String msg = (st.result == VdAgent.FILE_XFER_STATUS_SUCCESS)
                            ? ("Uploaded: " + up.safeName)
                            : ("Upload failed (" + VdAgent.statusName(st.result) + "): " + up.safeName);
                    logRing.append("[vdagent] " + msg);
                    SessionListener l = listener;
                    if (l != null) l.onFileXferNotice(msg);
                }
                break;
            }
            case VdAgent.FILE_XFER_START: {
                VdAgent.FileXferStart fs = VdAgent.parseFileXferStart(payload);
                if (fs == null) break;
                if (!settings.fileXferEnabled || "off".equals(settings.downloadPolicy)) {
                    enqueueAgentMessage(VdAgent.FILE_XFER_STATUS,
                            VdAgent.encodeFileXferStatus(fs.id, VdAgent.FILE_XFER_STATUS_DISABLED));
                    break;
                }
                if (fs.sizeBytes > MAX_DOWNLOAD_BYTES) {
                    enqueueAgentMessage(VdAgent.FILE_XFER_STATUS,
                            VdAgent.encodeFileXferStatus(fs.id, VdAgent.FILE_XFER_STATUS_NOT_ENOUGH_SPACE));
                    break;
                }
                synchronized (agentLock) {
                    downloads.put(Integer.valueOf(fs.id),
                            new IncomingDownload(fs.id, fs.safeName, fs.sizeBytes));
                }
                if ("auto".equals(settings.downloadPolicy)) {
                    respondIncomingDownload(fs.id, true);
                } else {
                    SessionListener l = listener;
                    if (l != null) l.onIncomingFileOffer(fs.id, fs.safeName, fs.sizeBytes);
                }
                break;
            }
            case VdAgent.FILE_XFER_DATA: {
                VdAgent.FileXferData fd = VdAgent.parseFileXferData(payload);
                IncomingDownload dl;
                boolean complete = false;
                boolean overflow = false;
                synchronized (agentLock) {
                    dl = downloads.get(Integer.valueOf(fd.id));
                    if (dl == null || !dl.accepted) break;
                    if (dl.data.size() + (long) fd.data.length > dl.expectedSize) {
                        overflow = true;
                        downloads.remove(Integer.valueOf(fd.id));
                    } else {
                        if (fd.data.length > 0) {
                            dl.data.write(fd.data, 0, fd.data.length);
                        }
                        if (dl.data.size() >= dl.expectedSize || fd.data.length == 0) {
                            complete = true;
                            downloads.remove(Integer.valueOf(fd.id));
                        }
                    }
                }
                if (overflow) {
                    enqueueAgentMessage(VdAgent.FILE_XFER_STATUS,
                            VdAgent.encodeFileXferStatus(fd.id, VdAgent.FILE_XFER_STATUS_ERROR));
                    break;
                }
                if (complete) {
                    saveReceivedFile(dl);
                }
                break;
            }
            default:
                break;
        }
    }

    private void startUploadPump(final OutgoingUpload up) {
        enqueueAgentTask(new Runnable() {
            @Override public void run() {
                int pos = 0;
                while (pos < up.data.length && !closed.get() && agentConnected) {
                    int n = Math.min(VdAgent.FILE_XFER_DATA_CHUNK, up.data.length - pos);
                    byte[] pkt = VdAgent.encodeFileXferData(up.id, up.data, pos, n);
                    enqueueAgentMessage(VdAgent.FILE_XFER_DATA, pkt);
                    pos += n;
                }
                flushAgentChunks();
            }
        });
    }

    private void saveReceivedFile(IncomingDownload dl) {
        try {
            if (receivedDir == null) {
                throw new IOException("No received directory configured");
            }
            if (!receivedDir.exists() && !receivedDir.mkdirs()) {
                throw new IOException("Cannot create received directory");
            }
            File target = uniqueFile(receivedDir, dl.safeName);
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(target);
                fos.write(dl.data.toByteArray());
                fos.flush();
            } finally {
                closeQuietly(fos);
            }
            enqueueAgentMessage(VdAgent.FILE_XFER_STATUS,
                    VdAgent.encodeFileXferStatus(dl.id, VdAgent.FILE_XFER_STATUS_SUCCESS));
            String msg = "Saved: " + target.getName();
            logRing.append("[vdagent] " + msg);
            SessionListener l = listener;
            if (l != null) l.onFileXferNotice(msg);
        } catch (IOException ex) {
            enqueueAgentMessage(VdAgent.FILE_XFER_STATUS,
                    VdAgent.encodeFileXferStatus(dl.id, VdAgent.FILE_XFER_STATUS_ERROR));
            String msg = "Save failed: " + ex.getMessage();
            logRing.append("[vdagent] " + msg);
            SessionListener l = listener;
            if (l != null) l.onFileXferNotice(msg);
        }
    }

    private static File uniqueFile(File dir, String safeName) {
        File f = new File(dir, safeName);
        if (!f.exists()) return f;
        int dot = safeName.lastIndexOf('.');
        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
        String ext = dot > 0 ? safeName.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File cand = new File(dir, stem + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return new File(dir, stem + "-" + System.currentTimeMillis() + ext);
    }

    private void runInputTxLoop() {
        try { Process.setThreadPriority(-2); } catch (Throwable ignored) {}
        int[] posTmp = new int[3];
        int[] motTmp = new int[2];
        try {
            while (!closed.get() && !inputsBroken) {
                Runnable cmd = null;
                boolean sendPos = false;
                boolean sendMot = false;
                synchronized (inputLock) {
                    while (!closed.get() && !inputsBroken) {
                        if (!inputCmdQueue.isEmpty()) {
                            cmd = inputCmdQueue.removeFirst();
                            break;
                        }
                        if (motionCoalescer.hasPending()) {
                            long now = System.currentTimeMillis();
                            boolean canMove = (inputs.motionsInFlight < InputsState.MOTION_ACK_LIMIT)
                                    || ((now - lastMotionSentMs) > 150L);
                            if (canMove) {
                                if (motionCoalescer.takePosition(posTmp)) {
                                    sendPos = true;
                                    break;
                                }
                                if (motionCoalescer.takeMotion(motTmp)) {
                                    sendMot = true;
                                    break;
                                }
                            }
                            inputLock.wait(20L);
                        } else {
                            inputLock.wait();
                        }
                    }
                }
                if (closed.get() || inputsBroken) break;
                if (cmd != null) {
                    try {
                        cmd.run();
                    } catch (RuntimeException ex) {
                        logRing.append("Input command failed: " + ex);
                    }
                } else if (sendPos) {
                    try {
                        InputsState.sendMousePosition(inputsCh, posTmp[0], posTmp[1], tracker.buttonsMask(), posTmp[2]);
                        synchronized (inputLock) {
                            inputs.motionsInFlight++;
                            lastMotionSentMs = System.currentTimeMillis();
                        }
                    } catch (IOException ex) {
                        markInputsBroken(ex);
                        break;
                    }
                } else if (sendMot) {
                    try {
                        InputsState.sendMouseMotion(inputsCh, motTmp[0], motTmp[1], tracker.buttonsMask());
                        synchronized (inputLock) {
                            inputs.motionsInFlight++;
                            lastMotionSentMs = System.currentTimeMillis();
                        }
                    } catch (IOException ex) {
                        markInputsBroken(ex);
                        break;
                    }
                }
            }
        } catch (InterruptedException ignored) {
            /* exit cleanly */
        } finally {
            // Keys and buttons still down would stay down in the guest. close() waits for this only briefly.
            if (!inputsBroken) tracker.releaseAll(inputsCh);
        }
    }

    private void runAgentTxLoop() {
        try {
            while (!closed.get()) {
                Runnable task = agentTxQueue.take();
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    logRing.append("[vdagent] Task failed: " + ex);
                }
            }
        } catch (InterruptedException ignored) {
            /* exit cleanly */
        }
    }

    private void runMainLoop() {
        if (mainInit != null && mainInit.agentConnected != 0L) {
            int initTok = mainInit.agentTokens > 0L ? (int) mainInit.agentTokens : VdAgent.DEFAULT_RX_TOKENS;
            handleAgentConnected(initTok);
        }
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = mainCh.readMsg(hdr);
                mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_MAIN_MOUSE_MODE && subBody.length >= 4) {
                            long sup;
                            long cur;
                            if (subBody.length >= 8) {
                                sup = SpiceProto.getU32LE(subBody, 0);
                                cur = SpiceProto.getU32LE(subBody, 4);
                            } else {
                                sup = SpiceProto.getU16LE(subBody, 0);
                                cur = SpiceProto.getU16LE(subBody, 2);
                            }
                            boolean changed = (sup != supportedMouseModes || cur != currentMouseMode);
                            supportedMouseModes = sup;
                            currentMouseMode = cur;
                            if (changed) {
                                logRing.append("Mouse mode: cur=" + cur + " sup=" + sup);
                            }
                            boolean req;
                            synchronized (inputLock) {
                                req = inputs.shouldRequestClientMouseOnce(sup, cur);
                            }
                            if (req) {
                                mainCh.sendMouseModeRequest(SpiceProto.MOUSE_MODE_CLIENT);
                            }
                        } else if (type == SpiceProto.MSG_MAIN_MULTI_MEDIA_TIME && subBody.length >= 4) {
                            mmClock.set(SpiceProto.getU32LE(subBody, 0), System.nanoTime() / 1000000L);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED) {
                            handleAgentConnected(VdAgent.DEFAULT_RX_TOKENS);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS) {
                            int tok = (subBody.length >= 4)
                                    ? (int) SpiceProto.getU32LE(subBody, 0) : VdAgent.DEFAULT_RX_TOKENS;
                            handleAgentConnected(tok);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_DISCONNECTED) {
                            handleAgentDisconnected();
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_TOKEN && subBody.length >= 4) {
                            long add = SpiceProto.getU32LE(subBody, 0);
                            synchronized (agentLock) {
                                agentTxTokens = (int) Math.min(Integer.MAX_VALUE, agentTxTokens + add);
                            }
                            scheduleAgentFlush();
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_DATA) {
                            try {
                                synchronized (agentLock) {
                                    agentRx.feed(subBody, 0, subBody.length, agentHandler);
                                    agentRxConsumed++;
                                    if (agentRxConsumed >= 5) {
                                        int refill = agentRxConsumed;
                                        agentRxConsumed = 0;
                                        mainCh.sendAgentTokens(refill);
                                    }
                                }
                            } catch (IllegalArgumentException ex) {
                                logRing.append("[vdagent] Corrupt stream: " + ex.getMessage());
                            }
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                notifyDisconnected("Main channel: " + ex.getMessage());
                close();
            }
        }
    }

    private void checkVideoNegotiation(int codec, int errs) {
        // A stream that was playing at connect does not show yet which codec the server chose for us.
        boolean chosen = displayCh.videoCodecsApplied()
                || (displayCh.channelCaps() & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) == 0L;
        if (chosen && codec != lastJudgedStreamCodec) {
            lastJudgedStreamCodec = codec;
            VideoNegotiator.Verdict v = VideoNegotiator.judgeStream(codec, videoPreferredFirst);
            videoVerdict = v;
            logRing.append("[Video] Stream codec=" + VideoNegotiator.codecName(codec)
                    + " -> " + VideoNegotiator.verdictText(v));
        }
        if (VideoNegotiator.shouldDrop(codec, errs, 0, VideoNegotiator.AUTO_DROP_THRESHOLD)) {
            int cbit = VideoNegotiator.bit(codec);
            if ((videoDroppedMask & cbit) == 0) {
                videoDroppedMask |= cbit;
                byte[] nextOrder = VideoNegotiator.preferenceOrder(videoDecMask, videoDroppedMask);
                videoPreferredFirst = nextOrder.length > 0 ? (nextOrder[0] & 0xFF) : SpiceProto.VIDEO_CODEC_MJPEG;
                logRing.append("[Video] Dropping failing codec " + VideoNegotiator.codecName(codec)
                        + " (consecutive errors=" + errs + "); next=" + VideoNegotiator.codecName(videoPreferredFirst));
                if ((displayCh.channelCaps() & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) != 0L) {
                    try {
                        displayCh.sendPreferredVideoCodecs(nextOrder);
                    } catch (IOException ex) {
                        logRing.append("[Video] Failed to resend preferred codecs: " + ex.getMessage());
                    }
                }
            }
        }
    }

    // Decode and readback are serialized by the queue barrier.
    private int[] scratch(int pixels) throws IOException {
        if (videoScratch != null && videoScratch.length >= pixels) return videoScratch;
        long bytes = 4L * pixels;
        if (!videoMemory.reserve(bytes)) throw new IOException("video scratch budget exhausted");
        try {
            int[] replacement = new int[pixels];
            if (videoScratch != null) videoMemory.release(4L * videoScratch.length);
            videoScratch = replacement;
            return replacement;
        } catch (OutOfMemoryError oom) {
            videoMemory.release(bytes);
            throw new IOException("video frame allocation failed");
        }
    }

    private void flushIfChanged(DisplayState.StreamJob job) throws IOException {
        boolean flush;
        synchronized (streamOverlayLock) {
            DisplayState.Rect a = overlayDest, b = job.dest;
            flush = overlayActive && (overlayStreamId != job.id || a == null ||
                    a.left != b.left || a.right != b.right || a.top != b.top || a.bottom != b.bottom);
        }
        if (flush) flushStreamOverlayToSurface();
    }

    private void publishOverlay(int idx, Bitmap bitmap, DisplayState.StreamJob job, boolean reserved) {
        synchronized (streamOverlayLock) {
            Bitmap old = overlayPool[idx];
            if (old != bitmap && old != null && !old.isRecycled()) old.recycle();
            if (reserved) videoMemory.release(slotBytes[idx]);
            slotBytes[idx] = 4L * job.w * job.h;
            overlayPool[idx] = bitmap;
            if (overlayClosed) return;
            overlayFrontIdx = idx;
            overlaySequence++;
            overlayReceivedNanos = job.receivedNanos;
            overlayActive = true;
            overlayStreamId = job.id;
            overlaySurfaceId = job.surfaceId;
            overlayFlags = job.flags;
            overlayCodec = job.codecType;
            overlayW = job.w;
            overlayH = job.h;
            overlayAreaW = job.areaW;
            overlayAreaH = job.areaH;
            overlayDest = job.dest;
            overlayClipRects = job.overlayClips();
        }
        synchronized (display.lock) { display.recordStreamFrameDrawn(job.codecType); }
    }

    private void runVideoDecLoop() {
        try { Process.setThreadPriority(-2); } catch (RuntimeException ignored) {}
        try {
            while (!closed.get()) {
                VideoQueue.Frame f = videoQueue.take();
                if (f == null) break;
                try {
                    DisplayState.StreamJob job = f.job;
                    flushIfChanged(job);
                    int idx = pickFreeOverlaySlot();
                    if (idx < 0) throw new IOException("no free video slot");
                    long bytes = 4L * job.w * job.h;
                    // Include a temporary bitmap for a padded frame or failed inBitmap reuse.
                    if (!videoMemory.reserve(2 * bytes)) throw new IOException("JPEG budget exhausted");
                    Bitmap decoded = null;
                    try {
                        decoded = JpegModern.decodeToBitmap(f.body, job.dataOff, job.dataLen,
                                job.w, job.h, overlayPool[idx], budget.preferRgb565);
                        if (decoded == null) {
                            synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
                        } else {
                            publishOverlay(idx, decoded, job, true);
                        }
                    } finally {
                        videoMemory.release(decoded == null ? 2 * bytes : bytes);
                    }
                    SessionListener l = listener;
                    if (l != null && !closed.get()) l.onFrameDirty();
                } finally {
                    videoQueue.done();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!closed.get()) {
                notifyDisconnected("Video worker: " + e.getMessage());
                close();
            }
        }
    }

    private void decodeVideo(DisplayState.StreamJob job, byte[] body) throws IOException {
        videoQueue.awaitIdle();
        if (streamOverlayEnabled) flushIfChanged(job);
        int count = job.w * job.h;
        int[] buf = scratch(count);
        int result = display.decodeStreamJob(job, body, buf);
        job.health.record(result);
        if (!streamOverlayEnabled) {
            synchronized (display.lock) { display.commitStreamFrame(job, buf, result); }
        } else if (result == DisplayState.VIDEO_OK) {
            int idx = pickFreeOverlaySlot();
            if (idx < 0) throw new IOException("no free video slot");
            Bitmap old = overlayPool[idx];
            Bitmap target = old;
            long bytes = 4L * count;
            boolean replace = old == null || old.isRecycled() || old.getWidth() != job.w
                    || old.getHeight() != job.h || old.getConfig() != Bitmap.Config.ARGB_8888;
            if (replace && !videoMemory.reserve(bytes)) throw new IOException("bitmap budget exhausted");
            boolean published = false;
            try {
                if (replace) {
                    target = Bitmap.createBitmap(job.w, job.h, Bitmap.Config.ARGB_8888);
                    if (Build.VERSION.SDK_INT >= 12) SurfaceModern.setHasAlphaFalse(target);
                }
                target.setPixels(buf, 0, job.w, 0, 0, job.w, job.h);
                publishOverlay(idx, target, job, replace);
                published = true;
            } catch (OutOfMemoryError oom) {
                throw new IOException("video bitmap allocation failed");
            } finally {
                if (replace && !published) {
                    if (target != old && target != null) target.recycle();
                    videoMemory.release(bytes);
                }
            }
        } else if (result == DisplayState.VIDEO_ERR) {
            synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
        }
        if (result == DisplayState.VIDEO_ERR) logVideoDecodeError(job.codecType);
        checkVideoNegotiation(job.codecType, job.health.errors());
    }

    private void runDisplayLoop() {
        try { Process.setThreadPriority(-2); } catch (Throwable ignored) {}
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        final int[] lastPrim = new int[2];
        final boolean[] immediateArr = new boolean[1];
        final boolean[] needsRender = new boolean[1];
        int batch = 0;
        long batchStart = 0L;
        try {
            while (!closed.get()) {
                immediateArr[0] = false;
                byte[] body = displayCh.readMsg(hdr);
                final long receivedNanos = System.nanoTime();
                displayCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        boolean data = type == SpiceProto.MSG_DISPLAY_STREAM_DATA
                                || type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED;
                        if (!data) {
                            videoQueue.awaitIdle();
                            needsRender[0] = true;
                        }
                        if (type == SpiceProto.MSG_DISPLAY_MARK || type == SpiceProto.MSG_DISPLAY_SURFACE_CREATE)
                            immediateArr[0] = true;
                        try {
                            int cw = 0;
                            int ch = 0;
                            if (data) {
                                DisplayState.StreamJob job = new DisplayState.StreamJob();
                                boolean sized = type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED;
                                boolean ready;
                                byte[] report;
                                synchronized (display.lock) {
                                    ready = display.prepareStreamJob(subBody, sized, job);
                                    report = display.takeStreamReport();
                                }
                                if (report != null) {
                                    displayCh.sendStreamReport(report);
                                    if (streamReportsSent++ == 0L) logRing.append("[Video] First stream report sent");
                                }
                                if (ready) {
                                    if (streamOverlayEnabled && job.useJpeg) {
                                        job.receivedNanos = receivedNanos;
                                        videoQueue.put(job, subBody);
                                    } else {
                                        decodeVideo(job, subBody);
                                        immediateArr[0] = needsRender[0] = true;
                                    }
                                }
                            } else {
                                if (streamOverlayEnabled) {
                                    boolean needFlush = false;
                                    boolean refreshClip = false;
                                    int clipStreamId = -1;
                                    synchronized (streamOverlayLock) {
                                        if (overlayActive) {
                                            if (type == SpiceProto.MSG_DISPLAY_STREAM_CLIP && subBody.length >= 4) {
                                                clipStreamId = SpiceProto.getI32LE(subBody, 0);
                                                if (clipStreamId == overlayStreamId) {
                                                    refreshClip = true;
                                                }
                                            } else if (type == SpiceProto.MSG_DISPLAY_STREAM_DESTROY && subBody.length >= 4) {
                                                if (SpiceProto.getI32LE(subBody, 0) == overlayStreamId) {
                                                    needFlush = true;
                                                }
                                            } else if (type == SpiceProto.MSG_DISPLAY_STREAM_CREATE
                                                    || DisplayState.mayReadSurface(type, subBody)
                                                    || DisplayState.messageIntersectsRect(
                                                    type, subBody, overlaySurfaceId, overlayDest)) {
                                                needFlush = true;
                                            }
                                        }
                                    }
                                    if (needFlush) {
                                        flushStreamOverlayToSurface();
                                    }
                                    display.handleMsgAsyncDecode(type, subBody);
                                    synchronized (display.lock) {
                                        DisplayState.Surface prim = display.primarySurface();
                                        if (prim != null) {
                                            cw = prim.width;
                                            ch = prim.height;
                                        }
                                    }
                                    if (refreshClip) {
                                        DisplayState.Rect[] newClips;
                                        synchronized (display.lock) {
                                            newClips = display.copyStreamClipRects(clipStreamId);
                                        }
                                        synchronized (streamOverlayLock) {
                                            if (overlayActive && overlayStreamId == clipStreamId) {
                                                overlayClipRects = newClips;
                                            }
                                        }
                                    }
                                } else {
                                    display.handleMsgAsyncDecode(type, subBody);
                                    synchronized (display.lock) {
                                        DisplayState.Surface prim = display.primarySurface();
                                        if (prim != null) {
                                            cw = prim.width;
                                            ch = prim.height;
                                        }
                                    }
                                }
                            }
                            if (cw > 0 && ch > 0 && (cw != lastPrim[0] || ch != lastPrim[1])) {
                                lastPrim[0] = cw;
                                lastPrim[1] = ch;
                                if (agentConnected && settings.forceResolution) {
                                    int fw = settings.forcedWidth;
                                    int fh = settings.forcedHeight;
                                    boolean retry = false;
                                    synchronized (agentLock) {
                                        if (cw == fw && ch == fh) {
                                            forcedAttempts = 0;
                                        } else {
                                            if (fw != lastForcedW || fh != lastForcedH) {
                                                lastForcedW = fw;
                                                lastForcedH = fh;
                                                forcedAttempts = 0;
                                            }
                                            long now = System.currentTimeMillis();
                                            if (forcedAttempts < 3 && (now - lastForcedMs) >= 2000L) {
                                                forcedAttempts++;
                                                lastForcedMs = now;
                                                retry = true;
                                            }
                                        }
                                    }
                                    if (retry) {
                                        logRing.append("[vdagent] Re-sending forced resolution " + fw + "x" + fh);
                                        sendMonitorsConfig(fw, fh, true);
                                    }
                                }
                            }
                            if (type == SpiceProto.MSG_DISPLAY_STREAM_CREATE) {
                                checkVideoNegotiation(display.stats.lastStreamCodec, 0);
                            }
                        } catch (CodecException ex) {
                            if (ex.code == CodecException.NOMEM && DisplayState.createsPrimary(type, subBody)) {
                                throw new IOException("not enough memory for the guest screen");
                            }
                            int imgType;
                            synchronized (display.lock) {
                                imgType = display.stats.lastErrorImgType;
                            }
                            displayDecodeErrCount++;
                            if (displayDecodeErrCount <= 16 || (displayDecodeErrCount % 64) == 0) {
                                logRing.append("Display decode error #" + displayDecodeErrCount
                                        + " (" + CodecException.codeName(ex.code) + ") msg=" + type
                                        + (imgType != 0xFF
                                                ? (" img=" + SpiceProto.imageTypeName(imgType) + "(" + imgType + ")")
                                                : "")
                                        + ": " + ex.getMessage());
                            }
                        }
                    }
                });
                long now = android.os.SystemClock.uptimeMillis();
                if (!immediateArr[0] && displayCh.hasBufferedInput() && batch < 32) {
                    if (batch == 0) batchStart = now;
                    if ((now - batchStart) < 12L) {
                        batch++;
                        continue;
                    }
                }
                batch = 0;
                if (!needsRender[0]) continue;
                needsRender[0] = false;
                SessionListener l = listener;
                if (l != null) l.onFrameDirty();
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                notifyDisconnected("Display channel: " + ex.getMessage());
                close();
            }
        }
    }

    private void logVideoDecodeError(int codecType) {
        if (Build.VERSION.SDK_INT < 16 || videoCtx == null) return;
        videoDecodeErrCount++;
        if (videoDecodeErrCount <= 8 || (videoDecodeErrCount & (videoDecodeErrCount - 1)) == 0) {
            String err = MediaCodecModern.lastError(videoCtx);
            if (err != null && err.length() > 0) {
                logRing.append("[Video] Decode error #" + videoDecodeErrCount
                        + " (" + VideoNegotiator.codecName(codecType) + "): " + err);
            }
        }
    }

    private void runInputsLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = inputsCh.readMsg(hdr);
                inputsCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        synchronized (inputLock) {
                            inputs.handleMsg(type, subBody);
                            if (type == SpiceProto.MSG_INPUTS_MOUSE_MOTION_ACK) {
                                inputLock.notifyAll();
                            }
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) markInputsBroken(ex);
        }
    }

    private void runCursorLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = cursorCh.readMsg(hdr);
                cursorCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            synchronized (cursor.lock) {
                                cursor.handleMsg(type, subBody);
                            }
                        } catch (CodecException ex) {
                            cursorDecodeErrCount++;
                            if (cursorDecodeErrCount <= 8 || (cursorDecodeErrCount & (cursorDecodeErrCount - 1)) == 0) {
                                logRing.append("[Cursor] decode error #" + cursorDecodeErrCount
                                        + " msg=" + type + " size=" + (subBody == null ? 0 : subBody.length)
                                        + ": " + ex.getMessage());
                            }
                        }
                    }
                });
                SessionListener l = listener;
                if (l != null) l.onCursorChanged();
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Cursor channel closed: " + ex.getMessage());
            }
        }
    }

    private void runPlaybackLoop() {
        final AudioState.PlaybackCallbacks cbs = new AudioState.PlaybackCallbacks() {
            @Override public void onStart(int channels, int freq, int mode) {
                playbackEngine.start(channels, freq, mode);
                logRing.append("[Audio] Playback start " + freq + "Hz " + channels + "ch " + AudioState.modeName(mode));
            }
            @Override public void onStop() {
                playbackEngine.stop();
                logRing.append("[Audio] Playback stop");
            }
            @Override public void onMode(int mode) {
                logRing.append("[Audio] Playback mode=" + AudioState.modeName(mode));
            }
            @Override public void onData(long timeMs, int mode, byte[] data, int off, int len) {
                playbackEngine.writeData(mode, data, off, len);
            }
            @Override public void onVolume(int nchannels, int[] vol) {
                playbackEngine.setVolume(AudioState.volumeToFloat(nchannels, vol));
            }
            @Override public void onMute(boolean muted) {
                playbackEngine.setServerMute(muted);
            }
        };
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = playbackCh.readMsg(hdr);
                playbackCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            playbackState.handleMsg(type, subBody, cbs);
                        } catch (RuntimeException ex) {
                            logRing.append("[Audio] playback msg=" + type + " error: " + ex.getMessage());
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Playback channel closed: " + ex.getMessage());
            }
        } finally {
            playbackEngine.stop();
        }
    }

    private void runRecordLoop() {
        final AudioState.RecordCallbacks cbs = new AudioState.RecordCallbacks() {
            @Override public void onStart(int channels, int freq) {
                recordEngine.start(recordCh, channels, freq);
                logRing.append("[AudioRec] Start " + freq + "Hz " + channels + "ch");
            }
            @Override public void onStop() {
                recordEngine.stop();
                logRing.append("[AudioRec] Stop");
            }
            @Override public void onVolume(int nchannels, int[] vol) {
                /* hardware mic gain managed by Android */
            }
            @Override public void onMute(boolean muted) {
                recordEngine.setMuted(muted);
            }
        };
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = recordCh.readMsg(hdr);
                recordCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            recordState.handleMsg(type, subBody, cbs);
                        } catch (RuntimeException ex) {
                            logRing.append("[AudioRec] msg=" + type + " error: " + ex.getMessage());
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Record channel closed: " + ex.getMessage());
            }
        } finally {
            recordEngine.stop();
        }
    }

    private void runWebDavLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = webdavCh.readMsg(hdr);
                webdavCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_PORT_INIT) {
                            WebDavServer.PortInit pi = WebDavServer.parsePortInit(subBody);
                            logRing.append("[WebDAV] PORT_INIT name=" + pi.name + " opened=" + pi.opened);
                            if (WebDavServer.PORT_NAME.equals(pi.name)) {
                                webdavPortOpened = pi.opened;
                                webdavCh.sendPortEvent(SpiceProto.PORT_EVENT_OPENED);
                            }
                        } else if (type == SpiceProto.MSG_PORT_EVENT && subBody.length >= 1) {
                            int ev = subBody[0] & 0xFF;
                            if (ev == SpiceProto.PORT_EVENT_OPENED) {
                                webdavPortOpened = true;
                                logRing.append("[WebDAV] Guest opened port");
                            } else if (ev == SpiceProto.PORT_EVENT_CLOSED) {
                                webdavPortOpened = false;
                                webDavDemux.reset();
                                if (webDavServer != null) webDavServer.closeAll();
                                logRing.append("[WebDAV] Guest closed port");
                            }
                        } else if (type == SpiceProto.MSG_SPICEVMC_DATA && webDavServer != null) {
                            webDavDemux.feed(subBody, 0, subBody.length,
                                    new WebDavServer.FrameCallback() {
                                        @Override public void onFrame(long cid, byte[] pl, int len) throws IOException {
                                            webDavServer.onFrame(cid, pl, len);
                                        }
                                    });
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("WebDAV channel closed: " + ex.getMessage());
            }
        } finally {
            if (webDavServer != null) webDavServer.closeAll();
        }
    }

    boolean hasAudioPlayback() {
        return playbackCh != null;
    }

    boolean isAudioMuted() {
        return playbackEngine.isLocalMuted();
    }

    void toggleAudioMute() {
        playbackEngine.setLocalMute(!playbackEngine.isLocalMuted());
    }

    String webdavStatusSummary() {
        WebDavServer.ShareState st = WebDavServer.shareState(
                settings.webdavEnabled,
                webdavDir != null ? webdavDir.getAbsolutePath() : settings.webdavDir,
                webdavCh != null && webdavPortOpened,
                settings.webdavReadonly);
        return st.name();
    }

    private void notifyDisconnected(String reason) {
        if (disconnectReason == null) {
            disconnectReason = reason;
            logRing.append("Disconnected: " + reason);
        }
        SessionListener l = listener;
        if (l != null) {
            l.onDisconnected(reason);
        }
    }

    String shortSummaryLine() {
        int w = 0, h = 0;
        synchronized (display.lock) {
            DisplayState.Surface prim = display.primarySurface();
            if (prim != null) { w = prim.width; h = prim.height; }
        }
        String sec = profile.useTls ? "TLS" : "Plain!";
        String mm = isServerMouseMode() ? "SrvMouse" : "CliMouse";
        String ag = agentConnected ? "Agent:ON" : "Agent:OFF";
        return w + "x" + h + " · " + sec + " · " + mm + " · " + ag;
    }

    String buildStatsText() {
        DisplayState.DisplayStats st;
        int w = 0, h = 0, heads, surfs, cacheN, curCache;
        long cacheB;
        synchronized (display.lock) {
            st = display.stats;
            DisplayState.Surface prim = display.primarySurface();
            if (prim != null) { w = prim.width; h = prim.height; }
            heads = display.headCount();
            surfs = display.surfaceCount();
            cacheN = display.cacheCount();
            cacheB = display.cacheBytes();
        }
        synchronized (cursor.lock) {
            curCache = cursor.cacheSize();
        }
        String decName = (Build.VERSION.SDK_INT >= 16 && videoCtx != null)
                ? MediaCodecModern.lastDecoderName(videoCtx) : "";
        long rx = mainCh.rxBytes() + displayCh.rxBytes()
                + (inputsCh != null ? inputsCh.rxBytes() : 0L)
                + (cursorCh != null ? cursorCh.rxBytes() : 0L);
        long tx = mainCh.txBytes() + displayCh.txBytes()
                + (inputsCh != null ? inputsCh.txBytes() : 0L)
                + (cursorCh != null ? cursorCh.txBytes() : 0L);
        StringBuilder sb = new StringBuilder();
        sb.append("Profile: ").append(profile.name).append(" (").append(profile.host).append(':').append(profile.port).append(")\n");
        sb.append("Transport: ").append(displayCh.tlsSummary()).append('\n');
        sb.append("Auth: ").append(mainCh.authMech()).append('\n');
        sb.append("Channels: main=ok display=ok")
          .append(" inputs=").append(inputsCh != null ? "ok" : "none")
          .append(" cursor=").append(cursorCh != null ? "ok" : "none")
          .append(" pb=").append(playbackCh != null ? "ok" : "none")
          .append(" rec=").append(recordCh != null ? "ok" : "none")
          .append(" webdav=").append(webdavCh != null ? "ok" : "none").append('\n');
        sb.append("Audio: pb=").append(AudioState.modeName(playbackState.mode))
          .append(" pkts=").append(playbackState.packetsRx)
          .append(playbackEngine.isLocalMuted() ? " (muted)" : "")
          .append(" | rec pkts=").append(recordState.packetsTx).append('\n');
        sb.append("WebDAV: ").append(webdavStatusSummary())
          .append(" (reqs=").append(webDavServer != null ? webDavServer.requestCount() : 0L)
          .append(", ro=").append(settings.webdavReadonly).append(")\n");
        sb.append("vdagent: ").append(agentConnected ? "connected" : "disconnected")
          .append(" | clipboard=").append(settings.clipboardMode)
          .append(" | fileXfer=").append(settings.fileXferEnabled ? settings.downloadPolicy : "off").append('\n');
        sb.append("Video probed: ").append(VideoNegotiator.maskText(videoDecMask)).append('\n');
        sb.append("Video dropped: ").append(VideoNegotiator.maskText(videoDroppedMask))
          .append(" | verdict=").append(VideoNegotiator.verdictText(videoVerdict)).append('\n');
        if (decName != null && decName.length() > 0) {
            sb.append("MediaCodec decoder: ").append(decName).append('\n');
        }
        sb.append("Mouse mode: cur=").append(currentMouseMode).append(" sup=").append(supportedMouseModes).append('\n');
        sb.append("Primary: ").append(w).append('x').append(h)
          .append(" (surfaces=").append(surfs).append(", heads=").append(heads).append(")\n");
        sb.append("Pixmap cache: ").append(cacheN).append(" items, ").append(cacheB / 1024L).append(" KB")
          .append(" | Cursor cache: ").append(curCache).append('\n');
        sb.append("Bitmap=").append(st.imgBitmap)
          .append(" LZ=").append(st.imgLz)
          .append(" GLZ=").append(st.imgGlz)
          .append(" LZ4=").append(st.imgLz4)
          .append(" QUIC=").append(st.imgQuic)
          .append(" JPEG=").append(st.imgJpeg)
          .append(" Hit=").append(st.imgCacheHits).append('\n');
        sb.append("Draws: copy=").append(st.drawCopy)
          .append(" fill=").append(st.drawFill)
          .append(" copyBits=").append(st.copyBits)
          .append(" stream=").append(st.streamFrames).append('\n');
        if (st.streamFrames > 0L) {
            sb.append("Stream codecs: MJPEG=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_MJPEG])
              .append(" H264=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_H264])
              .append(" VP9=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_VP9])
              .append(" VP8=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_VP8])
              .append(" H265=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_H265])
              .append('\n');
        }
        sb.append("Render: ").append(renderHwCanvas ? "HW" : "SW")
          .append(" (").append(renderFps).append(" fps)");
        long mjpegDroppedFrames = videoQueue.dropped();
        if (mjpegDroppedFrames > 0L) {
            sb.append(" dropped=").append(mjpegDroppedFrames);
        }
        sb.append('\n');
        sb.append(videoTimings.summary());
        if (settings.streamReport) sb.append("Stream reports: ").append(streamReportsSent).append('\n');
        sb.append("Unhandled: ").append(st.unhandledMsgs)
          .append(" (last=").append(st.lastUnhandledType).append(")\n");
        sb.append("RX: ").append(rx / 1024L).append(" KB | TX: ").append(tx / 1024L).append(" KB");
        if (disconnectReason != null) {
            sb.append("\nState: ").append(disconnectReason);
        }
        return sb.toString();
    }

    /** Marks the session closed and returns. Nothing here waits, so the UI thread may call it. */
    @Override
    public void close() {
        synchronized (streamOverlayLock) {
            if (!closed.compareAndSet(false, true)) return;
            overlayClosed = true;
            overlayActive = false;
        }
        agentConnected = false;
        clearActive(this);
        Runnable rest = new Runnable() {
            @Override public void run() { releaseEverything(); }
        };
        try {
            Thread t = new Thread(rest, "retespice-close");
            t.setDaemon(true);
            t.start();
        } catch (Throwable noThread) {
            rest.run();
        }
    }

    /**
     * The sockets close before anything takes a lock that a thread may hold while it waits for the
     * network. Only the release of held keys comes earlier, and it gets RELEASE_KEYS_MS at most.
     */
    private void releaseEverything() {
        videoQueue.close();
        synchronized (inputLock) {
            inputCmdQueue.clear();
            motionCoalescer.clear();
            inputLock.notifyAll();
        }
        synchronized (unicodePasteLock) {
            unicodePasteLock.notifyAll();
        }
        Thread tx = inputTxThread;
        if (tx != null && tx != Thread.currentThread()) {
            try { tx.join(RELEASE_KEYS_MS); } catch (InterruptedException ignored) {}
        }
        Closeable[] channels = { mainCh, displayCh, inputsCh, cursorCh, playbackCh, recordCh, webdavCh };
        for (int i = 0; i < channels.length; i++) closeQuietly(channels[i]);
        Thread[] threads = { mainThread, displayThread, videoDecThread, inputsThread, inputTxThread,
                agentTxThread, cursorThread, playbackThread, recordThread, webdavThread };
        for (int i = 0; i < threads.length; i++) {
            if (threads[i] != null) threads[i].interrupt();
        }
        recordEngine.close();
        playbackEngine.close();
        if (webDavServer != null) {
            // The files of a request belong to this thread while it runs.
            try {
                if (webdavThread != null) webdavThread.join(1000L);
            } catch (InterruptedException ignored) {}
            webDavServer.closeAll();
        }
        synchronized (agentLock) {
            agentTxChunks.clear();
            uploads.clear();
            downloads.clear();
        }
        releaseVideoIfIdle();
        synchronized (cursor.lock) { cursor.reset(); }
        logRing.append("Session closed (" + profile.name + ")");
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }

    private final class AndroidJpegDecoder implements DisplayState.JpegDecoder {
        @Override
        public boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb) {
            Bitmap bm = null;
            Bitmap scaled = null;
            long peak = 8L * expectedW * expectedH;
            if (!videoMemory.reserve(peak)) return false;
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                if (off < 0 || len <= 0 || off > data.length - len || expectedW <= 0 || expectedH <= 0
                        || (long) expectedW * expectedH > outArgb.length) return false;
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, off, len, opts);
                if (!"image/jpeg".equals(opts.outMimeType) || opts.outWidth <= 0 || opts.outHeight <= 0
                        || opts.outWidth > expectedW || opts.outHeight > expectedH
                        || expectedW - opts.outWidth >= 16 || expectedH - opts.outHeight >= 16) return false;
                opts.inJustDecodeBounds = false;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                bm = BitmapFactory.decodeByteArray(data, off, len, opts);
                if (bm == null) return false;
                Bitmap src = bm;
                if (bm.getWidth() != expectedW || bm.getHeight() != expectedH) {
                    scaled = Bitmap.createScaledBitmap(bm, expectedW, expectedH, true);
                    src = scaled;
                }
                src.getPixels(outArgb, 0, expectedW, 0, 0, expectedW, expectedH);
                return true;
            } catch (RuntimeException | OutOfMemoryError t) {
                return false;
            } finally {
                videoMemory.release(peak);
                if (scaled != null && scaled != bm) scaled.recycle();
                if (bm != null) bm.recycle();
            }
        }
    }
}
