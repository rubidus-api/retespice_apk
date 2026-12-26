/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.SystemClock;

import java.io.IOException;

import org.retespice.core.codec.CodecException;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.display.OverlayRegion;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoMemory;
import org.retespice.core.video.VideoNegotiator;
import org.retespice.core.video.VideoQueue;
import org.retespice.core.video.VideoTimings;

/**
 * Everything between the display channel and the screen: the thread that reads the channel, the
 * thread that decodes MJPEG, the decoders, and the overlay with the newest video frame. The overlay
 * has three bitmaps: one on screen, one being drawn by the viewer, one free for the next frame.
 *
 * The decoders and DisplayState are released once close() was called and both threads are gone, the
 * bitmaps also only after the viewer has let go of the last one.
 */
final class VideoPipeline {

    interface Host {
        Thread spawn(String name, Runnable r);
        void onFrame();
        void onGuestSize(int w, int h);
        /** The channel or a worker failed. Not a reason to end anything when the session has ended already. */
        void onLost(String reason);
    }

    /** One published video frame. It never changes; the bitmap is valid until releaseOverlay(). */
    static final class Overlay {
        final Bitmap bitmap;
        final long sequence, receivedNanos;
        final int streamId, surfaceId, flags, codecType;
        final int w, h, areaW, areaH;
        final DisplayState.Rect dest;
        final DisplayState.Rect[] clipRects;

        Overlay(Bitmap bitmap, long sequence, DisplayState.StreamJob job) {
            this.bitmap = bitmap;
            this.sequence = sequence;
            receivedNanos = job.receivedNanos;
            streamId = job.id;
            surfaceId = job.surfaceId;
            flags = job.flags;
            codecType = job.codecType;
            w = job.w;
            h = job.h;
            areaW = job.areaW;
            areaH = job.areaH;
            dest = job.dest;
            clipRects = job.overlayClips();
        }

        Overlay(Overlay o, DisplayState.Rect[] clipRects) {
            bitmap = o.bitmap;
            sequence = o.sequence;
            receivedNanos = o.receivedNanos;
            streamId = o.streamId;
            surfaceId = o.surfaceId;
            flags = o.flags;
            codecType = o.codecType;
            w = o.w;
            h = o.h;
            areaW = o.areaW;
            areaH = o.areaH;
            dest = o.dest;
            this.clipRects = clipRects;
        }
    }

    private final DisplayState display;
    private final SpiceChannel channel;
    private final DisplayBudget budget;
    private final LogRing log;
    private final Host host;
    private final int decoders;
    private final Object codecCtx;
    private final Object jpegCtx;
    private final boolean overlayEnabled;
    private final VideoQueue queue;
    final VideoMemory memory;
    final VideoTimings timings = new VideoTimings();

    /* The display thread writes these, the statistics read them. */
    private volatile int dropped;
    private volatile VideoNegotiator.Verdict verdict = VideoNegotiator.Verdict.NONE;
    private volatile long reportsSent;

    /* Display thread only. */
    private int preferredFirst;
    private int judgedCodec;
    private int displayErrors;
    private int codecErrors;
    private int lastW, lastH;
    private boolean needsRender, immediate;
    private long receivedNanos;

    /* The MJPEG thread, or the display thread while the queue is idle. */
    private long jpegBytes;
    private int[] scratch;

    /* Guarded by overlayLock. */
    private final Object overlayLock = new Object();
    private final Bitmap[] pool = new Bitmap[3];
    private final long[] slotBytes = new long[pool.length];
    private Overlay front; /* null when no video is on top of the surfaces */
    private int frontIdx = -1;
    private int renderIdx = -1;
    private long sequence;
    private boolean closed;
    private boolean released;
    private volatile boolean noRoomNoted;
    private int users;
    private volatile Thread displayThread, jpegThread;

    VideoPipeline(DisplayState display, SpiceChannel channel, DisplayBudget budget, int decoders, LogRing log, Host host) {
        this.display = display;
        this.channel = channel;
        this.budget = budget;
        this.decoders = decoders;
        this.log = log;
        this.host = host;
        long heap = Runtime.getRuntime().maxMemory();
        queue = new VideoQueue((int) Math.min(heap / 8, budget.maxSurfaceBytes));
        memory = new VideoMemory(heap / 2);
        overlayEnabled = Build.VERSION.SDK_INT >= 11 && !budget.preferRgb565;
        byte[] order = VideoNegotiator.preferenceOrder(decoders, 0);
        preferredFirst = order.length > 0 ? (order[0] & 0xFF) : SpiceProto.VIDEO_CODEC_MJPEG;
        jpegCtx = Build.VERSION.SDK_INT >= 11 ? JpegModern.createContext() : null;
        display.jpegDecoder = jpegCtx != null ? new ReusingJpegDecoder() : new OldJpegDecoder();
        codecCtx = Build.VERSION.SDK_INT >= 16 && decoders != 0 ? MediaCodecModern.createContext() : null;
        if (codecCtx != null) display.videoDecoder = new CodecDecoder();
    }

    int decoders() { return decoders; }
    int droppedCodecs() { return dropped; }
    VideoNegotiator.Verdict verdict() { return verdict; }
    long droppedFrames() { return queue.dropped(); }
    long reportsSent() { return reportsSent; }
    String decoderName() { return codecCtx != null ? MediaCodecModern.lastDecoderName(codecCtx) : ""; }

    // ------------------------------------------------------------------ lifetime

    void start() {
        if (overlayEnabled) jpegThread = startThread(true);
        displayThread = startThread(false);
    }

    private Thread startThread(final boolean jpeg) {
        synchronized (overlayLock) {
            if (closed) return null;
            users++;
        }
        boolean launched = false;
        try {
            Thread t = host.spawn(jpeg ? "retespice-video-dec" : "retespice-display", new Runnable() {
                @Override public void run() {
                    try {
                        SpiceSession.raisePriority(log);
                        if (jpeg) runJpegLoop();
                        else runDisplayLoop();
                    } finally {
                        queue.close();
                        userGone();
                    }
                }
            });
            launched = true;
            return t;
        } finally {
            if (!launched) userGone();
        }
    }

    private void userGone() {
        synchronized (overlayLock) { users--; }
        releaseIfIdle();
    }

    private boolean isClosed() {
        synchronized (overlayLock) { return closed; }
    }

    /** Never waits. The threads end when their channel is closed. */
    void close() {
        synchronized (overlayLock) {
            closed = true;
            front = null;
        }
        queue.close();
    }

    void interrupt() {
        Thread d = displayThread, j = jpegThread;
        if (d != null) d.interrupt();
        if (j != null) j.interrupt();
    }

    void releaseIfIdle() {
        synchronized (overlayLock) {
            if (!closed || users != 0 || released) return;
            released = true;
            if (scratch != null) memory.release(4L * scratch.length);
            scratch = null;
            memory.release(jpegBytes);
            jpegBytes = 0;
            if (renderIdx < 0) recyclePoolLocked();
        }
        // DisplayState also owns the MediaCodec context.
        synchronized (display.lock) { display.destroy(); }
        if (jpegCtx != null) JpegModern.destroy(jpegCtx);
    }

    private void recyclePoolLocked() {
        for (int i = 0; i < pool.length; i++) {
            if (pool[i] == null) continue;
            pool[i].recycle();
            pool[i] = null;
            memory.release(slotBytes[i]);
            slotBytes[i] = 0;
        }
        frontIdx = -1;
        front = null;
    }

    // ------------------------------------------------------------------ overlay

    /** The newest video frame, or null. After a frame the caller must call releaseOverlay(). */
    Overlay acquireOverlay() {
        synchronized (overlayLock) {
            if (closed || renderIdx >= 0 || front == null || front.bitmap.isRecycled()) return null;
            renderIdx = frontIdx;
            return front;
        }
    }

    void releaseOverlay() {
        synchronized (overlayLock) {
            renderIdx = -1;
            if (released) recyclePoolLocked();
        }
    }

    private int freeSlot() throws IOException {
        synchronized (overlayLock) {
            for (int i = 0; i < pool.length; i++) {
                if (i != frontIdx && i != renderIdx) return i;
            }
        }
        throw new IOException("no free video slot");
    }

    private void publish(int idx, Bitmap bitmap, DisplayState.StreamJob job, boolean reserved) {
        synchronized (overlayLock) {
            Bitmap old = pool[idx];
            if (old != bitmap && old != null) old.recycle();
            if (reserved) {
                memory.release(slotBytes[idx]);
                slotBytes[idx] = 4L * job.w * job.h;
            }
            pool[idx] = bitmap;
            if (closed) return;
            frontIdx = idx;
            front = new Overlay(bitmap, ++sequence, job);
        }
        synchronized (display.lock) { display.recordStreamFrameDrawn(job.codecType); }
    }

    /** Writes the overlay into its surface. Only the MJPEG thread, or the display thread once the queue is idle. */
    private void flushOverlay() throws IOException {
        Overlay o;
        synchronized (overlayLock) {
            if (closed || front == null) return;
            o = front;
        }
        copyToSurface(o, OverlayRegion.visible(o.dest, o.clipRects));
        synchronized (overlayLock) {
            if (front == o) front = null;
        }
    }

    /** Before the frame of job replaces the overlay: keeps the parts that the new frame does not cover. */
    private void keepUncovered(DisplayState.StreamJob job) throws IOException {
        Overlay o;
        synchronized (overlayLock) {
            if (closed || front == null) return;
            o = front;
        }
        DisplayState.Rect[] rest = OverlayRegion.visible(o.dest, o.clipRects);
        if (o.surfaceId == job.surfaceId) {
            rest = OverlayRegion.subtract(rest, OverlayRegion.visible(job.dest, job.overlayClips()),
                    OverlayRegion.MAX_RECTS);
            if (rest == null) rest = OverlayRegion.visible(o.dest, o.clipRects); // the new frame hides the excess
        }
        copyToSurface(o, rest);
    }

    private void copyToSurface(Overlay o, DisplayState.Rect[] parts) throws IOException {
        if (parts.length == 0 || o.w <= 0 || o.h <= 0) return;
        DisplayState.Rect d = o.dest;
        // Unscaled parts are read alone; a scaled frame is needed as a whole.
        boolean alone = d.right - d.left == o.areaW && d.bottom - d.top == o.areaH
                && o.areaW <= o.w && o.areaH <= o.h && parts.length <= OverlayRegion.MAX_RECTS;
        if (!alone) {
            copyPart(o, 0, 0, o.w, o.h, o.areaW, o.areaH, d, parts);
            return;
        }
        boolean topDown = (o.flags & SpiceProto.STREAM_FLAG_TOP_DOWN) != 0;
        for (DisplayState.Rect r : parts) {
            int w = r.right - r.left, h = r.bottom - r.top, y = r.top - d.top;
            copyPart(o, r.left - d.left, topDown ? y : o.h - y - h, w, h, w, h, r, null);
        }
    }

    private void copyPart(Overlay o, int x, int y, int w, int h, int areaW, int areaH,
            DisplayState.Rect dest, DisplayState.Rect[] clips) throws IOException {
        int[] pixels = scratch(w * h);
        if (pixels == null) return; // the guest's next draw there repairs it
        try {
            o.bitmap.getPixels(pixels, 0, w, x, y, w, h);
        } catch (RuntimeException ex) {
            throw new IOException("video readback failed");
        }
        synchronized (display.lock) {
            display.blitRawStreamOverlay(o.surfaceId, o.flags, w, h, areaW, areaH, dest, clips, pixels);
        }
    }

    /**
     * True when the message may draw on, read or end what the overlay covers. A new clip is for the
     * frames after it: what is on the screen stays until something is drawn there.
     */
    private static boolean endsOverlay(Overlay o, int type, byte[] body) {
        if (type == SpiceProto.MSG_DISPLAY_STREAM_CLIP && body.length >= 4) return false;
        if (type == SpiceProto.MSG_DISPLAY_STREAM_DESTROY && body.length >= 4) {
            return SpiceProto.getI32LE(body, 0) == o.streamId;
        }
        return type == SpiceProto.MSG_DISPLAY_STREAM_CREATE || DisplayState.mayReadSurface(type, body)
                || DisplayState.messageIntersectsRect(type, body, o.surfaceId, o.dest);
    }

    private void cutOverlay(DisplayState.Rect[] left) {
        synchronized (overlayLock) {
            if (front != null) front = left.length == 0 ? null : new Overlay(front, left);
        }
    }

    /** Null without room for it. Decode and readback are serialized by the queue barrier. */
    private int[] scratch(int pixels) {
        if (scratch != null && scratch.length >= pixels) return scratch;
        long bytes = 4L * pixels;
        if (!memory.reserve(bytes)) {
            noteNoRoom(bytes);
            return null;
        }
        try {
            int[] replacement = new int[pixels];
            if (scratch != null) memory.release(4L * scratch.length);
            scratch = replacement;
            return replacement;
        } catch (OutOfMemoryError oom) {
            memory.release(bytes);
            noteNoRoom(bytes);
            return null;
        }
    }

    // ------------------------------------------------------------------ MJPEG thread

    private void runJpegLoop() {
        try {
            while (!isClosed()) {
                VideoQueue.Frame f = queue.take();
                if (f == null) break;
                try {
                    decodeJpeg(f.job, f.body);
                    host.onFrame();
                } finally {
                    queue.done();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            host.onLost("Video worker: " + e.getMessage());
        }
    }

    private void decodeJpeg(DisplayState.StreamJob job, byte[] body) throws IOException {
        int idx = freeSlot();
        long bytes = 4L * job.w * job.h;
        // Twice, for a temporary bitmap when a frame is padded or the old bitmap is refused; once will mostly do.
        long room = memory.reserve(2 * bytes) ? 2 * bytes : reserveFor(idx, bytes) ? bytes : 0L;
        if (room == 0L && !holds(idx, bytes)) {
            dropFrame(job, bytes);
            return;
        }
        Bitmap decoded = null;
        Bitmap old = pool[idx];
        boolean fresh = false;
        try {
            decoded = JpegModern.decodeToBitmap(body, job.dataOff, job.dataLen, job.w, job.h, old, budget.preferRgb565);
            if (decoded == null) {
                synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
            } else {
                // A reused bitmap keeps its size in memory and so its reservation, also for a smaller frame.
                boolean isNew = decoded != old;
                keepUncovered(job);
                // Without room of its own a new bitmap takes over that of the old one.
                publish(idx, decoded, job, isNew && room > 0L);
                fresh = isNew && room > 0L;
            }
        } finally {
            memory.release(fresh ? room - bytes : room);
        }
    }

    private boolean holds(int idx, long bytes) {
        synchronized (overlayLock) { return pool[idx] != null && slotBytes[idx] >= bytes; }
    }

    /** Gives up the bitmap of a free slot when it is too small and in the way. */
    private boolean reserveFor(int idx, long bytes) {
        if (memory.reserve(bytes)) return true;
        synchronized (overlayLock) {
            if (pool[idx] == null || slotBytes[idx] >= bytes) return false;
            pool[idx].recycle();
            pool[idx] = null;
            memory.release(slotBytes[idx]);
            slotBytes[idx] = 0L;
        }
        return memory.reserve(bytes);
    }

    /** A picture that does not fit costs its frame, not the session. */
    private void dropFrame(DisplayState.StreamJob job, long bytes) {
        synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
        noteNoRoom(bytes);
    }

    private void noteNoRoom(long bytes) {
        if (noRoomNoted) return;
        noRoomNoted = true;
        log.append("[Video] Not enough memory for every frame: " + (bytes >> 20) + " MiB more, "
                + (memory.used() >> 20) + " MiB in use");
    }

    // ------------------------------------------------------------------ display thread

    private void runDisplayLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        SpiceChannel.SubMsgHandler handler = new SpiceChannel.SubMsgHandler() {
            @Override public void onSubMsg(int type, byte[] body) throws IOException { onMessage(type, body); }
        };
        int batch = 0;
        long batchStart = 0L;
        try {
            while (!isClosed()) {
                byte[] body = channel.readMsg(hdr);
                receivedNanos = System.nanoTime();
                immediate = false;
                channel.dispatchMsg(hdr, body, handler);
                if (!immediate && channel.hasBufferedInput() && batch < 32) {
                    long now = SystemClock.uptimeMillis();
                    if (batch == 0) batchStart = now;
                    if (now - batchStart < 12L) {
                        batch++;
                        continue;
                    }
                }
                batch = 0;
                if (!needsRender) continue;
                needsRender = false;
                host.onFrame();
            }
        } catch (Exception ex) {
            host.onLost("Display channel: " + ex.getMessage());
        }
    }

    private void onMessage(int type, byte[] body) throws IOException {
        boolean data = type == SpiceProto.MSG_DISPLAY_STREAM_DATA || type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED;
        if (!data) {
            if (!besideVideo(type, body)) queue.awaitIdle();
            needsRender = true;
        }
        if (type == SpiceProto.MSG_DISPLAY_MARK || type == SpiceProto.MSG_DISPLAY_SURFACE_CREATE) immediate = true;
        try {
            if (data) {
                onStreamData(type == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED, body);
            } else {
                onDisplayMessage(type, body);
            }
            if (type == SpiceProto.MSG_DISPLAY_STREAM_CREATE) checkNegotiation(display.stats.lastStreamCodec, 0);
        } catch (CodecException ex) {
            if (ex.code == CodecException.NOMEM && DisplayState.createsPrimary(type, body)) {
                throw new IOException("not enough memory for the guest screen");
            }
            logDisplayError(type, ex);
        }
    }

    /**
     * True for a draw that neither the frames in the queue nor the one on the screen can notice, in
     * either order. The queue is asked first: a frame that leaves it in between is on the screen then.
     */
    private boolean besideVideo(int type, byte[] body) {
        if (body.length < 4) return false;
        int surfaceId = SpiceProto.getI32LE(body, 0);
        DisplayState.Rect[] area = OverlayRegion.replaced(type, body, surfaceId);
        if (area == null || queue.touches(surfaceId, area)) return false;
        Overlay o;
        synchronized (overlayLock) { o = front; }
        return o == null || o.surfaceId != surfaceId
                || !OverlayRegion.touches(new DisplayState.Rect[] { o.dest }, area);
    }

    private void onDisplayMessage(int type, byte[] body) throws IOException, CodecException {
        Overlay o;
        synchronized (overlayLock) { o = front; }
        DisplayState.Rect[] cut = o == null ? null : OverlayRegion.replaced(type, body, o.surfaceId);
        DisplayState.Rect[] left = null;
        if (cut != null) {
            DisplayState.Rect[] whole = OverlayRegion.visible(o.dest, o.clipRects);
            if (OverlayRegion.touches(whole, cut)) {
                left = OverlayRegion.subtract(whole, cut, OverlayRegion.MAX_RECTS);
                if (left == null) flushOverlay();
            }
        } else if (o != null && endsOverlay(o, type, body)) {
            flushOverlay();
        }
        display.handleMsg(type, body);
        // Only now: until the draw is on the surface, the frame hides that nothing is there yet.
        if (left != null) cutOverlay(left);
        int w = 0, h = 0;
        synchronized (display.lock) {
            DisplayState.Surface prim = display.primarySurface();
            if (prim != null) {
                w = prim.width;
                h = prim.height;
            }
        }
        if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
            lastW = w;
            lastH = h;
            host.onGuestSize(w, h);
        }
    }

    private void onStreamData(boolean sized, byte[] body) throws IOException, CodecException {
        DisplayState.StreamJob job = new DisplayState.StreamJob();
        boolean ready;
        byte[] report;
        synchronized (display.lock) {
            ready = display.prepareStreamJob(body, sized, job);
            report = display.takeStreamReport();
        }
        if (report != null) {
            channel.sendStreamReport(report);
            if (reportsSent == 0L) log.append("[Video] First stream report sent");
            reportsSent = reportsSent + 1L;
        }
        if (!ready) return;
        if (overlayEnabled && job.useJpeg) {
            job.receivedNanos = receivedNanos;
            queue.put(job, body);
        } else {
            decodeHere(job, body);
            immediate = needsRender = true;
        }
    }

    /** Everything but MJPEG for the overlay is decoded on the display thread. */
    private void decodeHere(DisplayState.StreamJob job, byte[] body) throws IOException {
        queue.awaitIdle();
        int[] buf = scratch(job.w * job.h);
        if (buf == null) {
            synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
            return;
        }
        int result = display.decodeStreamJob(job, body, buf);
        job.health.record(result);
        if (!overlayEnabled) {
            synchronized (display.lock) { display.commitStreamFrame(job, buf, result); }
        } else if (result == DisplayState.VIDEO_OK) {
            showPixels(job, buf);
        } else if (result == DisplayState.VIDEO_ERR) {
            synchronized (display.lock) { display.recordStreamFrameError(job.codecType); }
        }
        if (result == DisplayState.VIDEO_ERR) logCodecError(job.codecType);
        checkNegotiation(job.codecType, job.health.errors());
    }

    private void showPixels(DisplayState.StreamJob job, int[] pixels) throws IOException {
        int idx = freeSlot();
        Bitmap old = pool[idx];
        Bitmap target = old;
        long bytes = 4L * job.w * job.h;
        boolean replace = old == null || old.isRecycled() || old.getWidth() != job.w
                || old.getHeight() != job.h || old.getConfig() != Bitmap.Config.ARGB_8888;
        if (replace && !reserveFor(idx, bytes)) {
            dropFrame(job, bytes);
            return;
        }
        boolean published = false;
        try {
            if (replace) {
                target = Bitmap.createBitmap(job.w, job.h, Bitmap.Config.ARGB_8888);
                if (Build.VERSION.SDK_INT >= 12) SurfaceModern.setHasAlphaFalse(target);
            }
            target.setPixels(pixels, 0, job.w, 0, 0, job.w, job.h);
            keepUncovered(job); // uses the array of pixels
            publish(idx, target, job, replace);
            published = true;
        } catch (OutOfMemoryError oom) {
            throw new IOException("video bitmap allocation failed");
        } finally {
            if (replace && !published) {
                if (target != old && target != null) target.recycle();
                memory.release(bytes);
            }
        }
    }

    private void checkNegotiation(int codec, int errs) {
        // A stream that was playing at connect does not show yet which codec the server chose for us.
        boolean chosen = channel.videoCodecsApplied()
                || (channel.channelCaps() & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) == 0L;
        if (chosen && codec != judgedCodec) {
            judgedCodec = codec;
            VideoNegotiator.Verdict v = VideoNegotiator.judgeStream(codec, preferredFirst);
            verdict = v;
            log.append("[Video] Stream codec=" + VideoNegotiator.codecName(codec)
                    + " -> " + VideoNegotiator.verdictText(v));
        }
        if (VideoNegotiator.shouldDrop(codec, errs, 0, VideoNegotiator.AUTO_DROP_THRESHOLD)) {
            int cbit = VideoNegotiator.bit(codec);
            if ((dropped & cbit) == 0) {
                dropped |= cbit;
                byte[] nextOrder = VideoNegotiator.preferenceOrder(decoders, dropped);
                preferredFirst = nextOrder.length > 0 ? (nextOrder[0] & 0xFF) : SpiceProto.VIDEO_CODEC_MJPEG;
                log.append("[Video] Dropping failing codec " + VideoNegotiator.codecName(codec)
                        + " (consecutive errors=" + errs + "); next=" + VideoNegotiator.codecName(preferredFirst));
                if ((channel.channelCaps() & (1L << SpiceProto.DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE)) != 0L) {
                    try {
                        channel.sendPreferredVideoCodecs(nextOrder);
                    } catch (IOException ex) {
                        log.append("[Video] Failed to resend preferred codecs: " + ex.getMessage());
                    }
                }
            }
        }
    }

    private void logDisplayError(int type, CodecException ex) {
        int img;
        synchronized (display.lock) { img = display.stats.lastErrorImgType; }
        displayErrors++;
        if (displayErrors > 16 && displayErrors % 64 != 0) return;
        log.append("Display decode error #" + displayErrors + " (" + CodecException.codeName(ex.code) + ") msg=" + type
                + (img != 0xFF ? " img=" + SpiceProto.imageTypeName(img) + "(" + img + ")" : "") + ": " + ex.getMessage());
    }

    private void logCodecError(int codecType) {
        if (codecCtx == null) return;
        codecErrors++;
        if (codecErrors > 8 && (codecErrors & (codecErrors - 1)) != 0) return;
        String err = MediaCodecModern.lastError(codecCtx);
        if (err != null && err.length() > 0) {
            log.append("[Video] Decode error #" + codecErrors + " (" + VideoNegotiator.codecName(codecType) + "): " + err);
        }
    }

    // ------------------------------------------------------------------ decoders

    private final class CodecDecoder implements DisplayState.VideoDecoder {
        @Override public int decode(int streamId, int codecType, byte[] data, int off, int len, int w, int h, int[] argb) {
            return MediaCodecModern.decodeFrame(codecCtx, streamId, codecType, data, off, len, w, h, argb);
        }
        @Override public void destroyStream(int streamId) { MediaCodecModern.destroyStream(codecCtx, streamId); }
        @Override public void destroyAllStreams() { MediaCodecModern.destroyAll(codecCtx); }
    }

    private final class ReusingJpegDecoder implements DisplayState.JpegDecoder {
        @Override public boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb) {
            long bytes = 4L * expectedW * expectedH;
            if (!memory.reserve(2 * bytes)) return false;
            boolean retained = false;
            try {
                if (!JpegModern.decode(jpegCtx, data, off, len, expectedW, expectedH, outArgb)) return false;
                if (JpegModern.retainedBytes(jpegCtx) == bytes) {
                    memory.release(jpegBytes);
                    jpegBytes = bytes;
                    retained = true;
                }
                return true;
            } finally {
                memory.release(retained ? bytes : 2 * bytes);
            }
        }
    }

    /** For Android below 3.0, where a bitmap cannot be reused. */
    private final class OldJpegDecoder implements DisplayState.JpegDecoder {
        @Override
        public boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb) {
            Bitmap bm = null;
            Bitmap scaled = null;
            long peak = 8L * expectedW * expectedH;
            if (!memory.reserve(peak)) return false;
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
                memory.release(peak);
                if (scaled != null && scaled != bm) scaled.recycle();
                if (bm != null) bm.recycle();
            }
        }
    }
}
