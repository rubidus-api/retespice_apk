/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import java.util.LinkedHashMap;
import java.util.LinkedList;

import org.retespice.core.codec.CodecException;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.StreamReport;
import org.retespice.core.video.VideoNegotiator;

/**
 * State of the display channel: surfaces, monitors, damage, video streams and counters. DrawParser
 * reads draw messages, ImageDecoder their images, Blitter draws them. Surfaces hold top-down 32-bit
 * ARGB (0xAARRGGBB). Behavior follows rubraspice/src/core/rs_display*.c.
 */
public final class DisplayState {

    public static final int MAX_SURFACES = 512;
    public static final int MAX_CACHE_ITEMS = 16384;
    /** Protocol maximum; spice-server opens up to 50 per Display channel. */
    public static final int MAX_STREAMS = 64;
    public static final int MAX_CLIP_RECTS = 4096;
    public static final int MAX_HEADS = 4;
    public static final int MAX_DIRTY_RECTS = 16;

    public static final int VIDEO_OK = 0;
    public static final int VIDEO_AGAIN = 1;
    public static final int VIDEO_ERR = -1;

    public interface JpegDecoder {
        boolean decode(byte[] data, int off, int len, int expectedW, int expectedH, int[] outArgb);
    }

    public interface VideoDecoder {
        int decode(int streamId, int codecType, byte[] data, int off, int len, int w, int h, int[] outArgb);
        void destroyStream(int streamId);
        void destroyAllStreams();
    }

    public static final class StreamJob {
        public int id;
        public int surfaceId;
        public int flags;
        public int codecType;
        public int w;
        public int h;
        public int areaW;
        public int areaH;
        public int dataOff;
        public int dataLen;
        public boolean useJpeg;
        public long receivedNanos;
        public Rect dest;
        DrawParser.ClipList clip;
        public VideoNegotiator.Health health;
        // Clip lists are replaced, never edited. Consumers only read this snapshot.
        public Rect[] overlayClips() {
            return clip == null || !clip.hasClip ? null : clip.rects;
        }
    }

    public static boolean visibleClip(Rect[] clips) {
        return clips == null || clips.length != 0;
    }

    public static final class Rect {
        public int top;
        public int left;
        public int bottom;
        public int right;

        public Rect() {}

        public Rect(int top, int left, int bottom, int right) {
            this.top = top;
            this.left = left;
            this.bottom = bottom;
            this.right = right;
        }

        public boolean isEmpty() {
            return left >= right || top >= bottom;
        }

        public Rect intersect(Rect other) {
            return new Rect(
                    Math.max(top, other.top),
                    Math.max(left, other.left),
                    Math.min(bottom, other.bottom),
                    Math.min(right, other.right));
        }
    }

    public static final class Surface {
        public final int id;
        public final int width;
        public final int height;
        public final int format;
        public final int flags;
        public final int[] pixels;

        Surface(int id, int width, int height, int format, int flags, int[] pixels) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.format = format;
            this.flags = flags;
            this.pixels = pixels;
        }

        public boolean isPrimary() {
            return id == 0 || (flags & SpiceProto.SURFACE_FLAG_PRIMARY) != 0;
        }
    }

    public static final class Head {
        public boolean active;
        public int id;
        public int surfaceId;
        public int width;
        public int height;
        public int x;
        public int y;
        public int flags;
    }

    public enum HeadState {
        NO_SURFACE,
        OFF,
        CHANGING,
        SHOWN
    }

    public static final class DisplayStats {
        public long msgsTotal;
        public long surfaceCreates;
        public long drawCopy;
        public long drawFill;
        public long copyBits;
        public long streamFrames;
        public long streamsCreated;
        public int lastStreamCodec;
        public int lastStreamW;
        public int lastStreamH;
        public final long[] streamFramesByCodec = new long[8];
        public final long[] streamErrorsByCodec = new long[8];
        public long imgBitmap;
        public long imgQuic;
        public long imgLz;
        public long imgGlz;
        public long imgLz4;
        public long imgJpeg;
        public long imgCacheHits;
        public long unhandledMsgs;
        public int lastUnhandledType;
        public int lastErrorMsgType;
        public int lastErrorImgType = 0xFF;
        public int lastErrorCode;

        /** Call under DisplayState.lock; the copy can then be read without it. */
        public DisplayStats copy() {
            DisplayStats c = new DisplayStats();
            c.msgsTotal = msgsTotal;
            c.surfaceCreates = surfaceCreates;
            c.drawCopy = drawCopy;
            c.drawFill = drawFill;
            c.copyBits = copyBits;
            c.streamFrames = streamFrames;
            c.streamsCreated = streamsCreated;
            c.lastStreamCodec = lastStreamCodec;
            c.lastStreamW = lastStreamW;
            c.lastStreamH = lastStreamH;
            System.arraycopy(streamFramesByCodec, 0, c.streamFramesByCodec, 0, streamFramesByCodec.length);
            System.arraycopy(streamErrorsByCodec, 0, c.streamErrorsByCodec, 0, streamErrorsByCodec.length);
            c.imgBitmap = imgBitmap;
            c.imgQuic = imgQuic;
            c.imgLz = imgLz;
            c.imgGlz = imgGlz;
            c.imgLz4 = imgLz4;
            c.imgJpeg = imgJpeg;
            c.imgCacheHits = imgCacheHits;
            c.unhandledMsgs = unhandledMsgs;
            c.lastUnhandledType = lastUnhandledType;
            c.lastErrorMsgType = lastErrorMsgType;
            c.lastErrorImgType = lastErrorImgType;
            c.lastErrorCode = lastErrorCode;
            return c;
        }

        void countImage(int type) {
            switch (type) {
                case SpiceProto.IMAGE_TYPE_BITMAP: imgBitmap++; break;
                case SpiceProto.IMAGE_TYPE_QUIC: imgQuic++; break;
                case SpiceProto.IMAGE_TYPE_LZ_RGB:
                case SpiceProto.IMAGE_TYPE_LZ_PLT: imgLz++; break;
                case SpiceProto.IMAGE_TYPE_GLZ_RGB:
                case SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB: imgGlz++; break;
                case SpiceProto.IMAGE_TYPE_LZ4: imgLz4++; break;
                case SpiceProto.IMAGE_TYPE_JPEG:
                case SpiceProto.IMAGE_TYPE_JPEG_ALPHA: imgJpeg++; break;
                case SpiceProto.IMAGE_TYPE_FROM_CACHE:
                case SpiceProto.IMAGE_TYPE_FROM_CACHE_LOSSLESS: imgCacheHits++; break;
                default: break;
            }
        }
    }

    private static final class VideoStream {
        VideoNegotiator.Health health;
        boolean active;
        int id;
        int surfaceId;
        int flags;
        int codecType;
        int streamWidth;
        int streamHeight;
        int srcWidth;
        int srcHeight;
        Rect dest;
        DrawParser.ClipList clip;
        StreamReport report;
    }

    public final Object lock = new Object();

    private final DisplayBudget budget;
    private final LinkedHashMap<Integer, Surface> surfaces = new LinkedHashMap<Integer, Surface>(16);
    private final VideoStream[] streams = new VideoStream[MAX_STREAMS];
    private final Head[] heads = new Head[MAX_HEADS];
    /** Guarded by lock. */
    public final DisplayStats stats = new DisplayStats();

    public JpegDecoder jpegDecoder;
    public VideoDecoder videoDecoder;
    /** Set before the first message to answer STREAM_ACTIVATE_REPORT; null ignores it. */
    public StreamReport.Clock mmClock;
    private final LinkedList<byte[]> dueReports = new LinkedList<byte[]>();

    private int primaryGeneration;
    private boolean dirtyValid;
    private final Rect dirtyRect = new Rect();
    private final Rect[] dirtyRects = new Rect[MAX_DIRTY_RECTS];
    private int dirtyCount;
    private boolean marked;
    private int headCount;
    private int maxHeads;
    private int headsGeneration;
    private long primaryDraws;
    private boolean everDrawn;

    private int[] keptPixels;
    private int keptW;
    private int keptH;
    private int keptFmt;
    private boolean primaryKept;
    private int primaryKeeps;

    private final ImageDecoder images;
    private final Blitter blitter = new Blitter(new Blitter.Damage() {
        @Override public void add(Surface dst, Rect r) { markDirty(dst, r); }
    });

    public DisplayState() {
        this(DisplayBudget.forHeapMb(128));
    }

    public DisplayState(DisplayBudget budget) {
        this.budget = budget != null ? budget : DisplayBudget.forHeapMb(128);
        this.images = new ImageDecoder(this, this.budget);
        for (int i = 0; i < MAX_STREAMS; i++) {
            streams[i] = new VideoStream();
        }
        for (int i = 0; i < MAX_HEADS; i++) {
            heads[i] = new Head();
        }
        for (int i = 0; i < MAX_DIRTY_RECTS; i++) {
            dirtyRects[i] = new Rect();
        }
    }

    public DisplayBudget budget() { return budget; }
    public int primaryGeneration() { return primaryGeneration; }
    public int headsGeneration() { return headsGeneration; }
    public int headCount() { return headCount; }
    public int maxHeads() { return maxHeads; }
    public boolean isMarked() { return marked; }
    public boolean isDirty() { return dirtyValid; }
    public Rect dirtyRect() { return new Rect(dirtyRect.top, dirtyRect.left, dirtyRect.bottom, dirtyRect.right); }
    public boolean isPrimaryKept() { return primaryKept; }
    public int primaryKeeps() { return primaryKeeps; }
    public long cacheBytes() { return images.cache.bytes(); }
    public int cacheCount() { return images.cache.count(); }
    public int glzCount() { return images.glzCount(); }
    public int surfaceCount() { return surfaces.size(); }

    public int drainDirtyRects(Rect[] out) {
        if (!dirtyValid || dirtyCount <= 0 || out == null || out.length == 0) {
            clearDirty();
            return 0;
        }
        int n = dirtyCount;
        if (n > out.length) {
            Rect dst = out[0];
            if (dst == null) { dst = new Rect(); out[0] = dst; }
            dst.top = dirtyRect.top;
            dst.left = dirtyRect.left;
            dst.bottom = dirtyRect.bottom;
            dst.right = dirtyRect.right;
            clearDirty();
            return 1;
        }
        for (int i = 0; i < n; i++) {
            Rect src = dirtyRects[i];
            Rect dst = out[i];
            if (dst == null) { dst = new Rect(); out[i] = dst; }
            dst.top = src.top;
            dst.left = src.left;
            dst.bottom = src.bottom;
            dst.right = src.right;
        }
        clearDirty();
        return n;
    }

    public void clearDirty() {
        dirtyValid = false;
        dirtyCount = 0;
        dirtyRect.top = 0;
        dirtyRect.left = 0;
        dirtyRect.bottom = 0;
        dirtyRect.right = 0;
    }

    public void destroy() {
        if (videoDecoder != null) {
            videoDecoder.destroyAllStreams();
        }
        for (int i = 0; i < MAX_STREAMS; i++) {
            streams[i].active = false;
            streams[i].clip = null;
        }
        surfaces.clear();
        keptPixels = null;
        keptW = keptH = keptFmt = 0;
        images.dropScratch();
        images.clear();
        clearDirty();
        marked = false;
        primaryDraws = 0L;
        headCount = 0;
        maxHeads = 0;
    }

    public Surface primarySurface() {
        for (Surface s : surfaces.values()) {
            if (s.isPrimary()) return s;
        }
        return null;
    }

    public Surface findSurface(int surfaceId) {
        return surfaces.get(Integer.valueOf(surfaceId));
    }

    public boolean isPrimaryBlank() {
        if (!everDrawn || marked || primaryKept || primaryDraws > 0L) {
            return false;
        }
        Surface prim = primarySurface();
        return prim != null && prim.pixels != null && prim.width > 0 && prim.height > 0;
    }

    /** Nothing visible on the first head: display asleep or off, or a primary that is still all black. */
    public boolean isGuestDark() {
        HeadState hs = headState(0);
        if (hs == HeadState.NO_SURFACE || hs == HeadState.OFF) return true;
        if (hs != HeadState.SHOWN || stats.streamFrames > 0) return false;
        Surface prim = primarySurface();
        if (prim == null) return false;
        for (int i = 0; i < prim.pixels.length; i++) {
            if ((prim.pixels[i] & 0x00FFFFFF) != 0) return false;
        }
        return true;
    }

    public HeadState headState(int headIdx) {
        if (getHeadRect(headIdx, null, null)) {
            return HeadState.SHOWN;
        }
        Surface prim = primarySurface();
        if (prim == null || prim.pixels == null || prim.width <= 0 || prim.height <= 0) {
            return HeadState.NO_SURFACE;
        }
        if (headCount == 0) {
            return headIdx == 0 ? HeadState.CHANGING : HeadState.OFF;
        }
        if (headIdx < 0 || headIdx >= headCount || headIdx >= MAX_HEADS) {
            return HeadState.OFF;
        }
        Head h = heads[headIdx];
        if (!h.active || h.width <= 0 || h.height <= 0) {
            return HeadState.OFF;
        }
        return HeadState.CHANGING;
    }

    public boolean getHeadRect(int headIdx, int[] outSurfaceId, Rect outRect) {
        if (headCount > 0) {
            if (headIdx < 0 || headIdx >= headCount || headIdx >= MAX_HEADS) {
                return false;
            }
            Head h = heads[headIdx];
            if (!h.active || h.width <= 0 || h.height <= 0) {
                return false;
            }
            Surface surf = findSurface(h.surfaceId);
            if (surf == null) return false;
            long rx = (h.x & 0xFFFFFFFFL) + (h.width & 0xFFFFFFFFL);
            long by = (h.y & 0xFFFFFFFFL) + (h.height & 0xFFFFFFFFL);
            if (rx > surf.width || by > surf.height || rx > Integer.MAX_VALUE || by > Integer.MAX_VALUE) {
                return false;
            }
            if (outSurfaceId != null && outSurfaceId.length > 0) outSurfaceId[0] = h.surfaceId;
            if (outRect != null) {
                outRect.top = h.y;
                outRect.left = h.x;
                outRect.bottom = (int) by;
                outRect.right = (int) rx;
            }
            return true;
        }
        if (headIdx != 0) return false;
        Surface prim = primarySurface();
        if (prim == null || prim.width <= 0 || prim.height <= 0) {
            return false;
        }
        if (outSurfaceId != null && outSurfaceId.length > 0) outSurfaceId[0] = prim.id;
        if (outRect != null) {
            outRect.top = 0;
            outRect.left = 0;
            outRect.bottom = prim.height;
            outRect.right = prim.width;
        }
        return true;
    }

    private void markDirty(Surface dst, Rect r) {
        if (r == null || r.isEmpty()) return;
        if (dst != null && !dst.isPrimary()) {
            boolean isHeadSurf = false;
            for (int i = 0; i < headCount && i < MAX_HEADS; i++) {
                if (heads[i].active && heads[i].surfaceId == dst.id) {
                    isHeadSurf = true;
                    break;
                }
            }
            if (!isHeadSurf) return;
        }
        if (!dirtyValid) {
            dirtyValid = true;
            dirtyRect.top = r.top;
            dirtyRect.left = r.left;
            dirtyRect.bottom = r.bottom;
            dirtyRect.right = r.right;
            Rect slot = dirtyRects[0];
            slot.top = r.top;
            slot.left = r.left;
            slot.bottom = r.bottom;
            slot.right = r.right;
            dirtyCount = 1;
        } else {
            if (r.top < dirtyRect.top) dirtyRect.top = r.top;
            if (r.left < dirtyRect.left) dirtyRect.left = r.left;
            if (r.bottom > dirtyRect.bottom) dirtyRect.bottom = r.bottom;
            if (r.right > dirtyRect.right) dirtyRect.right = r.right;

            boolean merged = false;
            int pad = 16;
            for (int i = 0; i < dirtyCount; i++) {
                Rect d = dirtyRects[i];
                if (r.left <= d.right + pad && r.right >= d.left - pad
                        && r.top <= d.bottom + pad && r.bottom >= d.top - pad) {
                    if (r.top < d.top) d.top = r.top;
                    if (r.left < d.left) d.left = r.left;
                    if (r.bottom > d.bottom) d.bottom = r.bottom;
                    if (r.right > d.right) d.right = r.right;
                    merged = true;
                    break;
                }
            }
            if (!merged) {
                if (dirtyCount < MAX_DIRTY_RECTS) {
                    Rect slot = dirtyRects[dirtyCount++];
                    slot.top = r.top;
                    slot.left = r.left;
                    slot.bottom = r.bottom;
                    slot.right = r.right;
                } else {
                    Rect slot = dirtyRects[0];
                    slot.top = dirtyRect.top;
                    slot.left = dirtyRect.left;
                    slot.bottom = dirtyRect.bottom;
                    slot.right = dirtyRect.right;
                    dirtyCount = 1;
                }
            }
        }
    }

    private void destroySurface(int sid) {
        Surface s = surfaces.remove(Integer.valueOf(sid));
        if (s == null) return;
        boolean wasPrimary = s.isPrimary();
        if (wasPrimary && s.pixels != null && everDrawn) {
            keptPixels = s.pixels;
            keptW = s.width;
            keptH = s.height;
            keptFmt = s.format;
        }
        if (wasPrimary) {
            primaryGeneration++;
            dirtyValid = false;
            dirtyCount = 0;
            marked = false;
            primaryDraws = 0L;
        }
    }

    public static boolean createsPrimary(int msgType, byte[] msg) {
        return msgType == SpiceProto.MSG_DISPLAY_SURFACE_CREATE && msg.length >= 20
                && (SpiceProto.getI32LE(msg, 0) == 0
                || (SpiceProto.getI32LE(msg, 16) & SpiceProto.SURFACE_FLAG_PRIMARY) != 0);
    }

    /** All surfaces, the kept picture and the reused buffers share twice the budget of one surface. */
    private int[] allocateSurface(int px, Surface prev) throws CodecException {
        long others = 0L;
        for (Surface s : surfaces.values()) {
            if (s != prev) others += 4L * s.pixels.length;
        }
        long limit = 2L * budget.maxSurfaceBytes;
        if (others + 4L * px > limit) {
            throw new CodecException(CodecException.NOMEM, "surfaces exceed budget: " + (others + 4L * px));
        }
        long spare = 4L * ((keptPixels == null ? 0L : keptPixels.length) + images.scratchPixels());
        if (others + spare + 4L * px > limit) dropSpareBuffers();
        try {
            return new int[px];
        } catch (OutOfMemoryError oom) {
            dropSpareBuffers();
        }
        try {
            return new int[px];
        } catch (OutOfMemoryError oom) {
            // A new screen is worth more than the old one; anything else is not.
            if (prev == null || !prev.isPrimary()) throw oom;
        }
        destroySurface(prev.id);
        dropSpareBuffers();
        return new int[px];
    }

    private void dropSpareBuffers() {
        keptPixels = null;
        keptW = keptH = keptFmt = 0;
        images.dropScratch();
    }

    private void createSurface(int sid, long wU, long hU, int fmt, int flags) throws CodecException {
        if (fmt != SpiceProto.SURFACE_FMT_32_xRGB
                && fmt != SpiceProto.SURFACE_FMT_32_ARGB
                && fmt != SpiceProto.SURFACE_FMT_16_555
                && fmt != SpiceProto.SURFACE_FMT_16_565) {
            throw new CodecException(CodecException.UNSUPPORTED, "unsupported surface format: " + fmt);
        }
        if (wU <= 0L || hU <= 0L || wU > (Integer.MAX_VALUE / 4) || hU > Integer.MAX_VALUE) {
            throw new CodecException(CodecException.OVERFLOW, "invalid surface dimensions");
        }
        long pxCount = wU * hU;
        long pxBytes = pxCount * 4L;
        if (pxBytes > budget.maxSurfaceBytes || pxCount > Integer.MAX_VALUE) {
            throw new CodecException(CodecException.OVERFLOW, "surface exceeds budget: " + pxBytes);
        }
        int w = (int) wU;
        int h = (int) hU;

        Surface prev = surfaces.get(Integer.valueOf(sid));
        if (prev == null && surfaces.size() >= MAX_SURFACES) {
            throw new CodecException(CodecException.OUT_OF_BOUNDS, "max surfaces reached");
        }

        boolean primary = (sid == 0 || (flags & SpiceProto.SURFACE_FLAG_PRIMARY) != 0);
        int[] pixels = null;
        if (primary) {
            // The picture stays on screen when the server only restarts a surface of the same size.
            if (prev != null && prev.isPrimary() && everDrawn) {
                if (prev.width == w && prev.height == h && prev.format == fmt) pixels = prev.pixels;
            } else if (keptPixels != null && keptPixels.length == (int) pxCount
                    && keptW == w && keptH == h && keptFmt == fmt) {
                pixels = keptPixels;
            }
        }
        boolean kept = pixels != null;
        // Until here nothing changed, so a surface that does not fit leaves the old one in place.
        if (!kept) pixels = allocateSurface((int) pxCount, prev);
        destroySurface(sid);
        if (primary) {
            keptPixels = null;
            keptW = keptH = keptFmt = 0;
        }

        Surface surf = new Surface(sid, w, h, fmt, flags, pixels);
        surfaces.put(Integer.valueOf(sid), surf);
        stats.surfaceCreates++;
        if (primary) {
            primaryGeneration++;
            marked = false;
            primaryDraws = 0L;
            primaryKept = kept;
            if (kept) primaryKeeps++;
            markDirty(surf, new Rect(0, 0, h, w));
        }
    }

    /** One message that does not fit in memory fails alone; the caller keeps the session. */
    private CodecException noMemory(int msgType) {
        synchronized (this.lock) {
            stats.lastErrorMsgType = msgType;
            stats.lastErrorCode = CodecException.NOMEM;
        }
        return new CodecException(CodecException.NOMEM, "not enough memory");
    }

    /**
     * The one way in for messages, called by the display thread alone. Images are decoded outside
     * the lock, which is held only to draw and to change state. Stream data has its own way:
     * prepareStreamJob, decodeStreamJob, commitStreamFrame. SpiceChannel unpacks MSG_LIST.
     */
    public void handleMsg(int msgType, byte[] msg) throws CodecException {
        byte[] body = msg != null ? msg : new byte[0];
        synchronized (this.lock) {
            stats.lastErrorImgType = 0xFF;
            stats.msgsTotal++;
        }
        try {
            if (DrawParser.isDraw(msgType)) {
                draw(msgType, body);
            } else {
                synchronized (this.lock) { change(msgType, body); }
            }
        } catch (OutOfMemoryError oom) {
            throw noMemory(msgType);
        } catch (CodecException ex) {
            synchronized (this.lock) {
                stats.lastErrorMsgType = msgType;
                stats.lastErrorCode = ex.code;
            }
            throw ex;
        }
    }

    private void draw(int msgType, byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DrawParser.DisplayBase base = DrawParser.parseDisplayBase(msg, pos);
        synchronized (this.lock) {
            if (findSurface(base.surfaceId) == null) {
                throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
            }
        }
        DrawParser.Draw d = DrawParser.parseDraw(msgType, base, msg, pos);
        Blitter.Mask mask = null;
        ImageDecoder.Image src = null;
        ImageDecoder.Image pat = null;
        boolean drawable = true;
        try {
            mask = images.decodeMask(msg, d.mask);
            // Only one image of a draw can use the scratch buffer.
            if (d.srcOff != 0L) src = images.decode(msg, d.srcOff, mask == null && d.brush == null);
            if (d.patternOff() != 0L) pat = images.decode(msg, d.patternOff(), false);
        } catch (CodecException ex) {
            if (ex.code != CodecException.UNSUPPORTED) throw ex;
            drawable = false;
        }
        synchronized (this.lock) {
            if (drawable) {
                Surface dst = findSurface(base.surfaceId);
                if (dst != null) blitter.draw(d, dst, mask, src, pat);
                if (msgType == SpiceProto.MSG_DISPLAY_DRAW_COPY || msgType == SpiceProto.MSG_DISPLAY_DRAW_OPAQUE) {
                    stats.drawCopy++;
                } else if (msgType == SpiceProto.MSG_DISPLAY_DRAW_FILL) {
                    stats.drawFill++;
                } else if (msgType == SpiceProto.MSG_DISPLAY_COPY_BITS) {
                    stats.copyBits++;
                }
            } else {
                stats.unhandledMsgs++;
            }
            primaryDraws++;
            everDrawn = true;
        }
    }

    /** Every message that changes state instead of drawing. */
    private void change(int msgType, byte[] msg) throws CodecException {
        switch (msgType) {
            case SpiceProto.MSG_DISPLAY_MODE:
                handleDisplayMode(msg);
                break;
            case SpiceProto.MSG_DISPLAY_MARK:
                marked = true;
                break;
            case SpiceProto.MSG_DISPLAY_RESET:
                handleReset();
                break;
            case SpiceProto.MSG_DISPLAY_SURFACE_CREATE:
                if (msg.length < 20) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "SURFACE_CREATE too short");
                }
                createSurface(
                        SpiceProto.getI32LE(msg, 0),
                        SpiceProto.getU32LE(msg, 4),
                        SpiceProto.getU32LE(msg, 8),
                        SpiceProto.getI32LE(msg, 12),
                        SpiceProto.getI32LE(msg, 16));
                break;
            case SpiceProto.MSG_DISPLAY_SURFACE_DESTROY:
                if (msg.length < 4) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "SURFACE_DESTROY too short");
                }
                destroySurface(SpiceProto.getI32LE(msg, 0));
                break;
            case SpiceProto.MSG_DISPLAY_INVAL_ALL_PIXMAPS:
                images.cache.clear();
                break;
            case SpiceProto.MSG_DISPLAY_INVAL_LIST:
                handleInvalList(msg);
                break;
            case SpiceProto.MSG_DISPLAY_INVAL_PALETTE:
                if (msg.length < 8) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "INVAL_PALETTE too short");
                }
                images.palCache.remove(SpiceProto.getU64LE(msg, 0));
                break;
            case SpiceProto.MSG_DISPLAY_INVAL_ALL_PALETTES:
                images.palCache.clear();
                break;
            case SpiceProto.MSG_DISPLAY_MONITORS_CONFIG:
                handleMonitorsConfig(msg);
                break;
            case SpiceProto.MSG_DISPLAY_STREAM_CREATE:
                handleStreamCreate(msg);
                break;
            case SpiceProto.MSG_DISPLAY_STREAM_CLIP:
                handleStreamClip(msg);
                break;
            case SpiceProto.MSG_DISPLAY_STREAM_ACTIVATE_REPORT:
                handleStreamActivateReport(msg);
                break;
            case SpiceProto.MSG_DISPLAY_STREAM_DESTROY:
                if (msg.length < 4) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_DESTROY too short");
                }
                destroyStreamById(SpiceProto.getI32LE(msg, 0));
                break;
            case SpiceProto.MSG_DISPLAY_STREAM_DESTROY_ALL:
                for (int i = 0; i < MAX_STREAMS; i++) {
                    streams[i].active = false;
                    streams[i].clip = null;
                }
                if (videoDecoder != null) videoDecoder.destroyAllStreams();
                break;
            default:
                stats.unhandledMsgs++;
                stats.lastUnhandledType = msgType;
                break;
        }
    }

    private void handleDisplayMode(byte[] msg) throws CodecException {
        if (msg.length < 12) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DISPLAY_MODE too short");
        }
        long w = SpiceProto.getU32LE(msg, 0);
        long h = SpiceProto.getU32LE(msg, 4);
        long bits = SpiceProto.getU32LE(msg, 8);
        int fmt;
        if (bits == 16L) fmt = SpiceProto.SURFACE_FMT_16_565;
        else if (bits == 24L || bits == 32L) fmt = SpiceProto.SURFACE_FMT_32_xRGB;
        else throw new CodecException(CodecException.UNSUPPORTED, "unsupported mode bpp: " + bits);
        createSurface(0, w, h, fmt, SpiceProto.SURFACE_FLAG_PRIMARY);
    }

    private void handleReset() {
        if (videoDecoder != null) {
            videoDecoder.destroyAllStreams();
        }
        Integer[] keys = surfaces.keySet().toArray(new Integer[0]);
        for (int i = 0; i < keys.length; i++) {
            destroySurface(keys[i].intValue());
        }
        images.clear();
        for (int i = 0; i < MAX_STREAMS; i++) {
            streams[i].active = false;
            streams[i].clip = null;
        }
        for (int i = 0; i < MAX_HEADS; i++) {
            heads[i] = new Head();
        }
        headCount = 0;
        maxHeads = 0;
        headsGeneration++;
    }

    private void handleInvalList(byte[] msg) throws CodecException {
        if (msg.length < 2) {
            throw new CodecException(CodecException.INVALID_FORMAT, "INVAL_LIST too short");
        }
        int cnt = SpiceProto.getU16LE(msg, 0);
        long need = ((long) cnt) * 9L;
        if (msg.length - 2 < need) {
            throw new CodecException(CodecException.INVALID_FORMAT, "INVAL_LIST truncated");
        }
        for (int i = 0; i < cnt; i++) {
            int pos = 2 + i * 9;
            int rtype = msg[pos] & 0xFF;
            long id = SpiceProto.getU64LE(msg, pos + 1);
            if (rtype == 1) {
                images.cache.remove(id);
            } else if (rtype == 2) {
                images.palCache.remove(id);
            }
        }
    }

    private void handleMonitorsConfig(byte[] msg) throws CodecException {
        if (msg.length < 4) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MONITORS_CONFIG too short");
        }
        int count = SpiceProto.getU16LE(msg, 0);
        int maxAllowed = SpiceProto.getU16LE(msg, 2);
        long need = ((long) count) * 28L;
        if (msg.length - 4 < need) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MONITORS_CONFIG truncated");
        }
        for (int i = 0; i < MAX_HEADS; i++) {
            heads[i] = new Head();
        }
        int storeN = Math.min(count, MAX_HEADS);
        for (int i = 0; i < storeN; i++) {
            int hp = 4 + i * 28;
            int hw = SpiceProto.getI32LE(msg, hp + 8);
            int hh = SpiceProto.getI32LE(msg, hp + 12);
            heads[i].id = SpiceProto.getI32LE(msg, hp);
            heads[i].surfaceId = SpiceProto.getI32LE(msg, hp + 4);
            heads[i].width = hw;
            heads[i].height = hh;
            heads[i].x = SpiceProto.getI32LE(msg, hp + 16);
            heads[i].y = SpiceProto.getI32LE(msg, hp + 20);
            heads[i].flags = SpiceProto.getI32LE(msg, hp + 24);
            heads[i].active = (hw > 0 && hh > 0);
        }
        headCount = storeN;
        int mh = Math.min(maxAllowed, MAX_HEADS);
        maxHeads = Math.max(mh, storeN);
        headsGeneration++;
        Surface prim = primarySurface();
        if (prim != null) {
            markDirty(prim, new Rect(0, 0, prim.height, prim.width));
        } else {
            dirtyValid = true;
        }
    }

    private void handleStreamCreate(byte[] msg) throws CodecException {
        if (msg.length < 51) {
            throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_CREATE too short");
        }
        int surfaceId = SpiceProto.getI32LE(msg, 0);
        int id = SpiceProto.getI32LE(msg, 4);
        int flags = msg[8] & 0xFF;
        int codecType = msg[9] & 0xFF;
        /* stamp at 10..17 */
        int streamW = SpiceProto.getI32LE(msg, 18);
        int streamH = SpiceProto.getI32LE(msg, 22);
        int srcW = SpiceProto.getI32LE(msg, 26);
        int srcH = SpiceProto.getI32LE(msg, 30);
        Rect dest = DrawParser.readRect(msg, 34);
        int[] pos = new int[] { 50 };
        DrawParser.ClipList clip = DrawParser.parseClip(msg, pos);

        VideoStream slot = null;
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                if (videoDecoder != null) videoDecoder.destroyStream(id);
                slot = streams[i];
                break;
            }
            if (slot == null && !streams[i].active) {
                slot = streams[i];
            }
        }
        if (slot == null) {
            throw new CodecException(CodecException.OUT_OF_BOUNDS, "max video streams reached");
        }
        slot.health = new VideoNegotiator.Health();
        slot.report = null;
        slot.active = true;
        slot.id = id;
        slot.surfaceId = surfaceId;
        slot.flags = flags;
        slot.codecType = codecType;
        slot.streamWidth = streamW;
        slot.streamHeight = streamH;
        slot.srcWidth = srcW;
        slot.srcHeight = srcH;
        slot.dest = dest;
        slot.clip = clip;
        stats.streamsCreated++;
        stats.lastStreamCodec = codecType;
        stats.lastStreamW = streamW;
        stats.lastStreamH = streamH;
    }

    private void handleStreamActivateReport(byte[] msg) throws CodecException {
        if (msg.length < 16) {
            throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_ACTIVATE_REPORT too short");
        }
        if (mmClock == null) return;
        int id = SpiceProto.getI32LE(msg, 0);
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                streams[i].report = new StreamReport(id, SpiceProto.getI32LE(msg, 4),
                        SpiceProto.getU32LE(msg, 8), SpiceProto.getU32LE(msg, 12));
                break;
            }
        }
    }

    /** Next STREAM_REPORT body to send, or null. Call under lock, send outside it. */
    public byte[] takeStreamReport() {
        return dueReports.isEmpty() ? null : dueReports.removeFirst();
    }

    private void handleStreamClip(byte[] msg) throws CodecException {
        if (msg.length < 5) {
            throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_CLIP too short");
        }
        int id = SpiceProto.getI32LE(msg, 0);
        int[] pos = new int[] { 4 };
        DrawParser.ClipList clip = DrawParser.parseClip(msg, pos);
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                streams[i].clip = clip;
                break;
            }
        }
    }

    /**
     * Parses and validates a STREAM_DATA or STREAM_DATA_SIZED message under display.lock,
     * populating out so decodeStreamJob can execute outside the lock without stalling rendering.
     */
    public boolean prepareStreamJob(byte[] msg, boolean sized, StreamJob out) throws CodecException {
        byte[] data = msg != null ? msg : new byte[0];
        stats.lastErrorImgType = 0xFF;
        stats.msgsTotal++;
        try {
            return prepareStreamJobInternal(data, sized, out);
        } catch (CodecException ex) {
            stats.lastErrorMsgType = sized
                    ? SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED
                    : SpiceProto.MSG_DISPLAY_STREAM_DATA;
            stats.lastErrorCode = ex.code;
            throw ex;
        }
    }

    private boolean prepareStreamJobInternal(byte[] msg, boolean sized, StreamJob out) throws CodecException {
        int hdrLen = sized ? 36 : 12;
        if (msg.length < hdrLen) {
            throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_DATA too short");
        }
        int id = SpiceProto.getI32LE(msg, 0);
        int w = 0, h = 0;
        Rect dest = null;
        long dataSize;
        if (sized) {
            w = SpiceProto.getI32LE(msg, 8);
            h = SpiceProto.getI32LE(msg, 12);
            dest = DrawParser.readRect(msg, 16);
            dataSize = SpiceProto.getU32LE(msg, 32);
        } else {
            dataSize = SpiceProto.getU32LE(msg, 8);
        }
        if (msg.length - hdrLen < dataSize) {
            throw new CodecException(CodecException.INVALID_FORMAT, "STREAM_DATA truncated");
        }

        VideoStream vs = null;
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                vs = streams[i];
                break;
            }
        }
        if (vs == null) return false;
        if (vs.report != null) {
            // Counted on arrival: frames the video queue later replaces show a slow device, not a slow link.
            byte[] due = vs.report.frame(SpiceProto.getI32LE(msg, 4), System.nanoTime() / 1000000L, mmClock);
            if (due != null) {
                if (dueReports.size() >= MAX_STREAMS) dueReports.removeFirst();
                dueReports.addLast(due);
            }
        }
        if (!sized) {
            w = vs.streamWidth;
            h = vs.streamHeight;
            dest = vs.dest;
        }
        Surface dst = findSurface(vs.surfaceId);
        if (dst == null || w <= 0 || h <= 0) return false;

        int ci = (vs.codecType >= 0 && vs.codecType < 8) ? vs.codecType : 0;
        boolean useJpeg = (vs.codecType == SpiceProto.VIDEO_CODEC_MJPEG && jpegDecoder != null);
        if (videoDecoder == null && !useJpeg) {
            stats.unhandledMsgs++;
            stats.streamErrorsByCodec[ci]++;
            return false;
        }

        long pxBytes = ((long) w) * ((long) h) * 4L;
        if (w > (Integer.MAX_VALUE / 4) || pxBytes > budget.maxSurfaceBytes) {
            throw new CodecException(CodecException.OVERFLOW, "stream frame exceeds budget");
        }

        int areaW = w;
        int areaH = h;
        if (!sized) {
            if (vs.srcWidth > 0 && vs.srcWidth <= w) areaW = vs.srcWidth;
            if (vs.srcHeight > 0 && vs.srcHeight <= h) areaH = vs.srcHeight;
        }
        out.id = id;
        out.surfaceId = vs.surfaceId;
        out.flags = vs.flags;
        out.codecType = vs.codecType;
        out.w = w;
        out.h = h;
        out.areaW = areaW;
        out.areaH = areaH;
        out.dataOff = hdrLen;
        out.dataLen = (int) dataSize;
        out.useJpeg = useJpeg;
        out.dest = dest;
        out.clip = vs.clip;
        out.health = vs.health;
        return true;
    }

    /**
     * Decodes a prepared stream frame into outArgb without mutating DisplayState fields.
     * Safe to invoke outside display.lock.
     */
    public int decodeStreamJob(StreamJob job, byte[] msg, int[] outArgb) {
        if (job.useJpeg) {
            JpegDecoder jd = jpegDecoder;
            if (jd == null) return VIDEO_ERR;
            return jd.decode(msg, job.dataOff, job.dataLen, job.w, job.h, outArgb) ? VIDEO_OK : VIDEO_ERR;
        }
        VideoDecoder vd = videoDecoder;
        if (vd == null) return VIDEO_ERR;
        return vd.decode(job.id, job.codecType, msg, job.dataOff, job.dataLen, job.w, job.h, outArgb);
    }

    public long primaryDraws() { return primaryDraws; }

    /** Records a decoded video stream frame drawn directly via zero-copy overlay. */
    public void recordStreamFrameDrawn(int codecType) {
        int ci = (codecType >= 0 && codecType < 8) ? codecType : 0;
        stats.streamFrames++;
        stats.streamFramesByCodec[ci]++;
        primaryDraws++;
        everDrawn = true;
    }

    /** Records a failed video stream decode attempt without altering surfaces. */
    public void recordStreamFrameError(int codecType) {
        int ci = (codecType >= 0 && codecType < 8) ? codecType : 0;
        stats.unhandledMsgs++;
        stats.streamErrorsByCodec[ci]++;
    }

    /** Returns a defensive copy of a stream's clip rects, or null when unclipped. */
    public Rect[] copyStreamClipRects(int streamId) {
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == streamId) {
                return copyClipRects(streams[i].clip);
            }
        }
        return null;
    }

    /** Returns a defensive copy of a prepared StreamJob's clip rects, or null when unclipped. */
    public Rect[] copyJobClipRects(StreamJob job) {
        return job == null ? null : copyClipRects(job.clip);
    }

    private static Rect[] copyClipRects(DrawParser.ClipList clip) {
        if (clip == null || !clip.hasClip || clip.rects == null) return null;
        Rect[] copy = new Rect[clip.rects.length];
        for (int i = 0; i < clip.rects.length; i++) {
            Rect r = clip.rects[i];
            copy[i] = new Rect(r.top, r.left, r.bottom, r.right);
        }
        return copy;
    }

    /** An image or mask may reference the overlay even if the destination is elsewhere. */
    public static boolean mayReadSurface(int type, byte[] msg) {
        if (type == SpiceProto.MSG_DISPLAY_DRAW_COMPOSITE) return true;
        if (type < SpiceProto.MSG_DISPLAY_DRAW_FILL || type > SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND)
            return false;
        // Common solid fill: 20-byte base, no clip, solid brush, ROP, empty QMask.
        return type != SpiceProto.MSG_DISPLAY_DRAW_FILL || msg.length < 41
                || msg[20] != SpiceProto.CLIP_NONE || msg[21] != SpiceProto.BRUSH_SOLID
                || SpiceProto.getU32LE(msg, 37) != 0L;
    }

    /**
     * Checks whether a Display channel message may overwrite target on targetSurfaceId,
     * used to flush an active zero-copy stream overlay for pixel-exact Z-order.
     */
    public static boolean messageIntersectsRect(int msgType, byte[] msg, int targetSurfaceId, Rect target) {
        switch (msgType) {
            case SpiceProto.MSG_DISPLAY_COPY_BITS:
            case SpiceProto.MSG_DISPLAY_SURFACE_CREATE:
            case SpiceProto.MSG_DISPLAY_SURFACE_DESTROY:
            case SpiceProto.MSG_DISPLAY_RESET:
            case SpiceProto.MSG_DISPLAY_MODE:
            case SpiceProto.MSG_DISPLAY_MONITORS_CONFIG:
            case SpiceProto.MSG_DISPLAY_STREAM_DESTROY_ALL:
                return true;
            default:
                break;
        }
        if ((msgType >= SpiceProto.MSG_DISPLAY_DRAW_FILL && msgType <= SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND)
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_COMPOSITE) {
            if (msg != null && msg.length >= 20 && target != null) {
                int sid = SpiceProto.getI32LE(msg, 0);
                Rect box = DrawParser.readRect(msg, 4);
                return sid == targetSurfaceId && !box.intersect(target).isEmpty();
            }
        }
        return false;
    }

    /** Blits a flushed zero-copy overlay frame into its target surface without double-counting stats. */
    public void blitRawStreamOverlay(
            int surfaceId, int flags, int w, int h, int areaW, int areaH,
            Rect dest, Rect[] clipRects, int[] argb) {
        if (argb == null || dest == null || w <= 0 || h <= 0 || areaW <= 0 || areaH <= 0) return;
        Surface dst = findSurface(surfaceId);
        if (dst == null) return;
        if ((flags & SpiceProto.STREAM_FLAG_TOP_DOWN) == 0 && h > 1) {
            blitter.flipArrayTopDown(argb, w, h);
        }
        DrawParser.ClipList clip = null;
        if (clipRects != null) {
            clip = new DrawParser.ClipList();
            clip.hasClip = true;
            clip.rects = clipRects;
        }
        Rect srcArea = new Rect(0, 0, Math.min(h, areaH), Math.min(w, areaW));
        blitter.frame(dst, dest, clip, argb, w, h, srcArea);
    }

    /** Commits a decoded stream frame onto its target surface. Must be called under display.lock. */
    public void commitStreamFrame(StreamJob job, int[] frame, int res) {
        int ci = (job.codecType >= 0 && job.codecType < 8) ? job.codecType : 0;
        if (res == VIDEO_OK) {
            Surface dst = findSurface(job.surfaceId);
            if (dst == null) return;
            if ((job.flags & SpiceProto.STREAM_FLAG_TOP_DOWN) == 0 && job.h > 1) {
                blitter.flipArrayTopDown(frame, job.w, job.h);
            }
            Rect srcArea = new Rect(0, 0, job.areaH, job.areaW);
            blitter.frame(dst, job.dest, job.clip, frame, job.w, job.h, srcArea);
            stats.streamFrames++;
            stats.streamFramesByCodec[ci]++;
            primaryDraws++;
            everDrawn = true;
        } else if (res != VIDEO_AGAIN) {
            stats.unhandledMsgs++;
            stats.streamErrorsByCodec[ci]++;
        }
    }

    private void destroyStreamById(int id) {
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                streams[i].active = false;
                streams[i].clip = null;
                if (videoDecoder != null) videoDecoder.destroyStream(id);
                break;
            }
        }
    }
}
