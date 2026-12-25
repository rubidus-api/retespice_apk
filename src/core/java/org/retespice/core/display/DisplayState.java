/* SPDX-License-Identifier: MIT */
package org.retespice.core.display;

import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;

import org.retespice.core.codec.BitmapDecoder;
import org.retespice.core.codec.CodecException;
import org.retespice.core.codec.GlzDict;
import org.retespice.core.codec.LzDecoder;
import org.retespice.core.codec.PaletteCache;
import org.retespice.core.codec.QuicDecoder;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.StreamReport;
import org.retespice.core.video.VideoNegotiator;

/**
 * Pure-Java SPICE Display channel state machine, surfaces, LRU pixmap cache,
 * multi-head MONITORS_CONFIG, draw ops, QMask, ROPs, and video stream dispatch.
 * Zero android.* imports; surfaces hold top-down 32-bit ARGB (0xAARRGGBB).
 * Exact port of rubraspice/src/core/rs_display*.c.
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
        ClipList clip;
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
    }

    private static final class PixmapEntry {
        final long id;
        final int width;
        final int height;
        final int[] pixels;
        final int bytes;
        final boolean hasAlpha;

        PixmapEntry(long id, int width, int height, int[] pixels, boolean hasAlpha) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.bytes = pixels.length * 4;
            this.hasAlpha = hasAlpha;
        }
    }

    private static final class ClipList {
        boolean hasClip;
        Rect[] rects;
    }

    private static final class DisplayBase {
        int surfaceId;
        Rect box;
        ClipList clip;
    }

    private static final class Brush {
        int type;
        int color;
        long patOff;
        int patX;
        int patY;
    }

    private static final class QMask {
        int flags;
        int posX;
        int posY;
        long bitmapOff;
    }

    private static final class DecodedMask {
        boolean active;
        boolean invers;
        int posX;
        int posY;
        int[] pixels;
        int w;
        int h;
    }

    private static final class DecodedImage {
        int[] pixels;
        int w;
        int h;
        boolean hasAlpha;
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
        ClipList clip;
        StreamReport report;
    }

    public final Object lock = new Object();

    private final DisplayBudget budget;
    private final LinkedHashMap<Integer, Surface> surfaces = new LinkedHashMap<Integer, Surface>(16);
    private final LinkedHashMap<Long, PixmapEntry> cache = new LinkedHashMap<Long, PixmapEntry>(128, 0.75f, true);
    private long cacheTotalBytes;
    private volatile int cacheCountSnap;
    private volatile long cacheBytesSnap;
    private volatile int glzCountSnap;
    private final PaletteCache palCache = new PaletteCache();
    private final GlzDict glzDict;
    private final VideoStream[] streams = new VideoStream[MAX_STREAMS];
    private final Head[] heads = new Head[MAX_HEADS];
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

    private int[] streamScratch;
    private int[] imageScratch;
    private int[] flipRowScratch;
    private int[] sxMapScratch;

    public DisplayState() {
        this(DisplayBudget.forHeapMb(128));
    }

    public DisplayState(DisplayBudget budget) {
        this.budget = budget != null ? budget : DisplayBudget.forHeapMb(128);
        this.glzDict = new GlzDict(this.budget.glzDictBytes);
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
    public long cacheBytes() { return cacheBytesSnap; }
    public int cacheCount() { return cacheCountSnap; }
    public int glzCount() { return glzCountSnap; }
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
        streamScratch = null;
        imageScratch = null;
        flipRowScratch = null;
        sxMapScratch = null;
        cache.clear();
        cacheTotalBytes = 0L;
        cacheCountSnap = 0;
        cacheBytesSnap = 0L;
        palCache.clear();
        glzDict.reset();
        glzCountSnap = 0;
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
        long spare = 4L * (length(keptPixels) + length(imageScratch) + length(streamScratch));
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

    private static long length(int[] a) { return a == null ? 0L : a.length; }

    private void dropSpareBuffers() {
        keptPixels = null;
        keptW = keptH = keptFmt = 0;
        imageScratch = null;
        streamScratch = null;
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

    private void cachePut(long id, int w, int h, int[] argb, boolean hasAlpha) {
        if (argb == null || argb.length == 0) return;
        int n = w * h; /* argb can be the longer scratch array */
        long bytes = n * 4L;
        if (bytes > budget.pixmapCacheBytes) return;

        Long key = Long.valueOf(id);
        PixmapEntry prev = cache.remove(key);
        if (prev != null) {
            cacheTotalBytes -= prev.bytes;
        }
        while (!cache.isEmpty() && (cacheTotalBytes + bytes > budget.pixmapCacheBytes || cache.size() >= MAX_CACHE_ITEMS)) {
            Iterator<Map.Entry<Long, PixmapEntry>> it = cache.entrySet().iterator();
            if (!it.hasNext()) break;
            PixmapEntry oldest = it.next().getValue();
            cacheTotalBytes -= oldest.bytes;
            it.remove();
        }
        int[] copy = new int[n];
        System.arraycopy(argb, 0, copy, 0, n);
        cache.put(key, new PixmapEntry(id, w, h, copy, hasAlpha));
        cacheTotalBytes += bytes;
        cacheCountSnap = cache.size();
        cacheBytesSnap = cacheTotalBytes;
    }

    private void cacheRemove(long id) {
        PixmapEntry prev = cache.remove(Long.valueOf(id));
        if (prev != null) {
            cacheTotalBytes -= prev.bytes;
            cacheCountSnap = cache.size();
            cacheBytesSnap = cacheTotalBytes;
        }
    }

    private void cacheClear() {
        cache.clear();
        cacheTotalBytes = 0L;
        cacheCountSnap = 0;
        cacheBytesSnap = 0L;
    }

    public void handleMsg(int msgType, byte[] msg) throws CodecException {
        try {
            handleMsgDepth(msgType, msg != null ? msg : new byte[0], 0);
        } catch (OutOfMemoryError oom) {
            throw noMemory(msgType);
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
     * Single-writer display-thread entrypoint that decodes heavy draw images (QUIC/GLZ/LZ/JPEG/BITMAP)
     * outside DisplayState.lock and acquires DisplayState.lock only for the fast blit/state commit.
     */
    public void handleMsgAsyncDecode(int msgType, byte[] msg) throws CodecException {
        try {
            handleMsgAsyncDecodeDepth(msgType, msg != null ? msg : new byte[0], 0);
        } catch (OutOfMemoryError oom) {
            throw noMemory(msgType);
        }
    }

    private void handleMsgAsyncDecodeDepth(int msgType, byte[] msg, int depth) throws CodecException {
        if (msgType == SpiceProto.MSG_LIST) {
            if (depth > 0) {
                throw new CodecException(CodecException.INVALID_FORMAT, "nested MSG_LIST rejected");
            }
            if (msg.length < 2) {
                throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST too short");
            }
            int count = SpiceProto.getU16LE(msg, 0);
            if (count > 256) {
                throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST count too large");
            }
            int minOff = 2 + count * 4;
            if (msg.length < minOff) {
                throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST offsets truncated");
            }
            synchronized (this.lock) {
                stats.lastErrorImgType = 0xFF;
                stats.msgsTotal++;
            }
            for (int i = 0; i < count; i++) {
                long offU = SpiceProto.getU32LE(msg, 2 + i * 4);
                if (offU < minOff || offU + 6 > msg.length) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST invalid sub offset");
                }
                int off = (int) offU;
                int subType = SpiceProto.getU16LE(msg, off);
                long subSizeU = SpiceProto.getU32LE(msg, off + 2);
                long subEnd = offU + 6 + subSizeU;
                if (subEnd > msg.length) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST sub body truncated");
                }
                byte[] subBody = subSizeU > 0
                        ? Arrays.copyOfRange(msg, off + 6, (int) subEnd)
                        : new byte[0];
                minOff = (int) subEnd;
                handleMsgAsyncDecodeDepth(subType, subBody, 1);
            }
            return;
        }

        if (msgType == SpiceProto.MSG_DISPLAY_DRAW_COPY
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_BLEND
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_OPAQUE
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_FILL) {
            if (depth == 0) {
                synchronized (this.lock) { stats.lastErrorImgType = 0xFF; }
            }
            synchronized (this.lock) { stats.msgsTotal++; }
            try {
                handleHeavyDrawAsync(msgType, msg);
                synchronized (this.lock) {
                    primaryDraws++;
                    everDrawn = true;
                }
            } catch (CodecException ex) {
                synchronized (this.lock) {
                    stats.lastErrorMsgType = msgType;
                    stats.lastErrorCode = ex.code;
                }
                throw ex;
            }
            return;
        }

        synchronized (this.lock) {
            handleMsgDepth(msgType, msg, depth);
        }
    }

    private void handleHeavyDrawAsync(int msgType, byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dstCheck;
        synchronized (this.lock) {
            dstCheck = findSurface(base.surfaceId);
        }
        if (dstCheck == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }

        switch (msgType) {
            case SpiceProto.MSG_DISPLAY_DRAW_COPY:
            case SpiceProto.MSG_DISPLAY_DRAW_BLEND: {
                if (msg.length - pos[0] < 23) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_COPY truncated");
                }
                long srcOff = SpiceProto.getU32LE(msg, pos[0]);
                pos[0] += 4;
                Rect srcArea = readRect(msg, pos[0]);
                pos[0] += 16;
                int rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 3;
                QMask qmask = parseQMask(msg, pos);
                if (srcOff == 0L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_COPY null src_bitmap");
                }
                DecodedMask mask;
                DecodedImage src;
                try {
                    mask = decodeQMaskAsync(msg, qmask, dstCheck.pixels);
                    src = decodeSpiceImageAsync(msg, srcOff, !mask.active);
                } catch (CodecException ex) {
                    if (ex.code == CodecException.UNSUPPORTED) {
                        synchronized (this.lock) { stats.unhandledMsgs++; }
                        return;
                    }
                    throw ex;
                }
                synchronized (this.lock) {
                    Surface dst = findSurface(base.surfaceId);
                    if (dst != null) {
                        blitClipped(dst, base.box, base.clip, mask, src.pixels, src.w, src.h, srcArea,
                                rop, false, src.hasAlpha, false, 255, false, 0);
                    }
                    if (msgType == SpiceProto.MSG_DISPLAY_DRAW_COPY) stats.drawCopy++;
                }
                break;
            }
            case SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND: {
                if (msg.length - pos[0] < 22) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_ALPHA_BLEND truncated");
                }
                int alphaFlags = msg[pos[0]] & 0xFF;
                int alpha = msg[pos[0] + 1] & 0xFF;
                long srcOff = SpiceProto.getU32LE(msg, pos[0] + 2);
                Rect srcArea = readRect(msg, pos[0] + 6);
                if (srcOff == 0L || srcOff + 18L > msg.length) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_ALPHA_BLEND bad src_bitmap");
                }
                int imgType = msg[(int) srcOff + 8] & 0xFF;
                DecodedImage src;
                try {
                    src = decodeSpiceImageAsync(msg, srcOff, true);
                } catch (CodecException ex) {
                    if (ex.code == CodecException.UNSUPPORTED) {
                        synchronized (this.lock) { stats.unhandledMsgs++; }
                        return;
                    }
                    throw ex;
                }
                if (alpha > 0) {
                    synchronized (this.lock) {
                        Surface dst = findSurface(base.surfaceId);
                        if (dst != null) {
                            boolean srcHasAlpha = (imgType == SpiceProto.IMAGE_TYPE_SURFACE)
                                    ? ((alphaFlags & SpiceProto.ALPHA_FLAG_SRC_SURFACE_HAS_ALPHA) != 0)
                                    : src.hasAlpha;
                            boolean destHasAlpha = ((alphaFlags & SpiceProto.ALPHA_FLAG_DEST_HAS_ALPHA) != 0)
                                    && (dst.format == SpiceProto.SURFACE_FMT_32_ARGB);
                            blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, srcArea,
                                    0, true, srcHasAlpha, destHasAlpha, alpha, false, 0);
                        }
                    }
                }
                break;
            }
            case SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT: {
                if (msg.length - pos[0] < 28) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_TRANSPARENT truncated");
                }
                long srcOff = SpiceProto.getU32LE(msg, pos[0]);
                Rect srcArea = readRect(msg, pos[0] + 4);
                int trueColor = SpiceProto.getI32LE(msg, pos[0] + 24);
                if (srcOff == 0L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_TRANSPARENT null src_bitmap");
                }
                DecodedImage src;
                try {
                    src = decodeSpiceImageAsync(msg, srcOff, true);
                } catch (CodecException ex) {
                    if (ex.code == CodecException.UNSUPPORTED) {
                        synchronized (this.lock) { stats.unhandledMsgs++; }
                        return;
                    }
                    throw ex;
                }
                synchronized (this.lock) {
                    Surface dst = findSurface(base.surfaceId);
                    if (dst != null) {
                        blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, srcArea,
                                SpiceProto.ROPD_OP_PUT, false, false, false, 255, true, trueColor);
                    }
                }
                break;
            }
            case SpiceProto.MSG_DISPLAY_DRAW_OPAQUE: {
                if (msg.length - pos[0] < 20) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE truncated");
                }
                long srcOff = SpiceProto.getU32LE(msg, pos[0]);
                pos[0] += 4;
                Rect srcArea = readRect(msg, pos[0]);
                pos[0] += 16;
                Brush brush = parseBrush(msg, pos);
                if (msg.length - pos[0] < 3) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE rop truncated");
                }
                int rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 3;
                QMask qmask = parseQMask(msg, pos);
                if (srcOff == 0L) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE null src_bitmap");
                }
                DecodedMask mask;
                DecodedImage src;
                DecodedImage pat = null;
                try {
                    mask = decodeQMaskAsync(msg, qmask, dstCheck.pixels);
                    src = decodeSpiceImageAsync(msg, srcOff, false);
                    if (brush.type == SpiceProto.BRUSH_PATTERN && brush.patOff != 0L) {
                        pat = decodeSpiceImageAsync(msg, brush.patOff, false);
                    }
                } catch (CodecException ex) {
                    if (ex.code == CodecException.UNSUPPORTED) {
                        synchronized (this.lock) { stats.unhandledMsgs++; }
                        return;
                    }
                    throw ex;
                }
                synchronized (this.lock) {
                    Surface dst = findSurface(base.surfaceId);
                    if (dst != null) {
                        applyDrawOpaque(dst, base, srcArea, brush, rop, mask, src, pat);
                    }
                    stats.drawCopy++;
                }
                break;
            }
            case SpiceProto.MSG_DISPLAY_DRAW_FILL: {
                Brush brush = parseBrush(msg, pos);
                if (msg.length - pos[0] < 2) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_FILL rop truncated");
                }
                int rop = SpiceProto.getU16LE(msg, pos[0]);
                pos[0] += 2;
                QMask qmask = parseQMask(msg, pos);
                DecodedMask mask;
                DecodedImage pat = null;
                try {
                    mask = decodeQMaskAsync(msg, qmask, dstCheck.pixels);
                    if (brush.type == SpiceProto.BRUSH_PATTERN && brush.patOff != 0L) {
                        pat = decodeSpiceImageAsync(msg, brush.patOff, false);
                    }
                } catch (CodecException ex) {
                    if (ex.code == CodecException.UNSUPPORTED) {
                        synchronized (this.lock) { stats.unhandledMsgs++; }
                        return;
                    }
                    throw ex;
                }
                synchronized (this.lock) {
                    Surface dst = findSurface(base.surfaceId);
                    if (dst != null) {
                        applyDrawFill(dst, base, brush, rop, mask, pat);
                    }
                    stats.drawFill++;
                }
                break;
            }
            default:
                break;
        }
    }

    private DecodedMask decodeQMaskAsync(byte[] msg, QMask qm, int[] dstPixels) throws CodecException {
        DecodedMask out = new DecodedMask();
        if (qm == null || qm.bitmapOff == 0L) return out;
        DecodedImage img = decodeSpiceImageAsync(msg, qm.bitmapOff, false);
        int[] mpx = (img.pixels == dstPixels) ? img.pixels.clone() : img.pixels;
        out.active = true;
        out.invers = (qm.flags & SpiceProto.MASK_FLAG_INVERS) != 0;
        out.posX = qm.posX;
        out.posY = qm.posY;
        out.pixels = mpx;
        out.w = img.w;
        out.h = img.h;
        return out;
    }

    private DecodedImage decodeSpiceImageAsync(byte[] msg, long imgOffL, boolean allowScratch) throws CodecException {
        if (imgOffL >= 0L && imgOffL <= msg.length && msg.length - imgOffL >= 22L) {
            int imgOff = (int) imgOffL;
            int imgType = msg[imgOff + 8] & 0xFF;
            if (imgType == SpiceProto.IMAGE_TYPE_SURFACE) {
                int sid = SpiceProto.getI32LE(msg, imgOff + 18);
                Surface s;
                synchronized (this.lock) {
                    s = findSurface(sid);
                }
                if (s == null || s.pixels == null) {
                    throw new CodecException(CodecException.NOT_FOUND, "source surface not found: " + sid);
                }
                DecodedImage di = new DecodedImage();
                di.pixels = s.pixels;
                di.w = s.width;
                di.h = s.height;
                di.hasAlpha = (s.format == SpiceProto.SURFACE_FMT_32_ARGB);
                return di;
            }
        }
        DecodedImage di = decodeSpiceImage(msg, imgOffL, allowScratch);
        glzCountSnap = glzDict.size();
        return di;
    }

    private void applyDrawOpaque(
            Surface dst, DisplayBase base, Rect srcArea, Brush brush, int rop,
            DecodedMask mask, DecodedImage src, DecodedImage pat) {
        int[] srcView = (src.pixels == dst.pixels) ? src.pixels.clone() : src.pixels;
        int[] patView = (pat != null && pat.pixels == dst.pixels) ? pat.pixels.clone() : (pat != null ? pat.pixels : null);

        long boxW = (long) base.box.right - base.box.left;
        long boxH = (long) base.box.bottom - base.box.top;
        long saW = (long) srcArea.right - srcArea.left;
        long saH = (long) srcArea.bottom - srcArea.top;
        if (boxW <= 0L || boxH <= 0L || saW <= 0L || saH <= 0L || src.w <= 0 || src.h <= 0) {
            return;
        }
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = base.box.intersect(surfR);
        int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            for (int y = cr.top; y < cr.bottom; y++) {
                long dy = (long) y - base.box.top;
                if (dy < 0L) continue;
                long sy = srcArea.top + (dy * saH) / boxH;
                if (sy < 0L || sy >= src.h) continue;
                int drow = y * dst.width;
                int srow = ((int) sy) * src.w;
                int prow = 0;
                if (patView != null && pat.w > 0 && pat.h > 0) {
                    long pyS = ((long) y - brush.patY) % pat.h;
                    if (pyS < 0L) pyS += pat.h;
                    prow = ((int) pyS) * pat.w;
                }
                for (int x = cr.left; x < cr.right; x++) {
                    if (!maskAllows(mask, base.box, x, y)) continue;
                    long dx = (long) x - base.box.left;
                    if (dx < 0L) continue;
                    long sx = srcArea.left + (dx * saW) / boxW;
                    if (sx < 0L || sx >= src.w) continue;
                    int spx = srcView[srow + (int) sx];
                    int bpx = 0;
                    if (brush.type == SpiceProto.BRUSH_SOLID) {
                        bpx = brush.color;
                    } else if (patView != null) {
                        long pxS = ((long) x - brush.patX) % pat.w;
                        if (pxS < 0L) pxS += pat.w;
                        bpx = patView[prow + (int) pxS];
                    }
                    dst.pixels[drow + x] = applyOpaqueRopPx(spx, bpx, rop);
                }
            }
            markDirty(dst, cr);
        }
    }

    private void applyDrawFill(
            Surface dst, DisplayBase base, Brush brush, int rop, DecodedMask mask, DecodedImage pat) {
        if (brush.type == SpiceProto.BRUSH_SOLID || brush.type == SpiceProto.BRUSH_NONE) {
            int col = (brush.type == SpiceProto.BRUSH_SOLID) ? brush.color : 0;
            fillRectClipped(dst, base.box, base.clip, mask, col, rop, true);
        } else if (brush.type == SpiceProto.BRUSH_PATTERN && pat != null && pat.w > 0 && pat.h > 0) {
            int[] patView = (pat.pixels == dst.pixels) ? pat.pixels.clone() : pat.pixels;
            Rect surfR = new Rect(0, 0, dst.height, dst.width);
            Rect baseR = base.box.intersect(surfR);
            int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
            for (int ci = 0; ci < nClips; ci++) {
                Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
                if (cr.isEmpty()) continue;
                for (int y = cr.top; y < cr.bottom; y++) {
                    long pyS = ((long) y - brush.patY) % pat.h;
                    if (pyS < 0L) pyS += pat.h;
                    int drow = y * dst.width;
                    int prow = ((int) pyS) * pat.w;
                    for (int x = cr.left; x < cr.right; x++) {
                        if (!maskAllows(mask, base.box, x, y)) continue;
                        long pxS = ((long) x - brush.patX) % pat.w;
                        if (pxS < 0L) pxS += pat.w;
                        int c = patView[prow + (int) pxS];
                        dst.pixels[drow + x] = applyRopPx(dst.pixels[drow + x], c, rop, true);
                    }
                }
                markDirty(dst, cr);
            }
        }
    }

    private void handleMsgDepth(int msgType, byte[] msg, int depth) throws CodecException {
        if (depth == 0) {
            stats.lastErrorImgType = 0xFF;
        }
        stats.msgsTotal++;

        try {
            switch (msgType) {
                case SpiceProto.MSG_LIST:
                    if (depth > 0) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "nested MSG_LIST rejected");
                    }
                    handleMsgList(msg);
                    break;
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
                    cacheClear();
                    break;
                case SpiceProto.MSG_DISPLAY_INVAL_LIST:
                    handleInvalList(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_INVAL_PALETTE:
                    if (msg.length < 8) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "INVAL_PALETTE too short");
                    }
                    palCache.remove(SpiceProto.getU64LE(msg, 0));
                    break;
                case SpiceProto.MSG_DISPLAY_INVAL_ALL_PALETTES:
                    palCache.clear();
                    break;
                case SpiceProto.MSG_DISPLAY_MONITORS_CONFIG:
                    handleMonitorsConfig(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_COPY:
                    handleDrawCopy(msg);
                    stats.drawCopy++;
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_OPAQUE:
                    handleDrawOpaque(msg);
                    stats.drawCopy++;
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_BLEND:
                    handleDrawCopy(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT:
                    handleDrawTransparent(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND:
                    handleDrawAlphaBlend(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_FILL:
                    handleDrawFill(msg);
                    stats.drawFill++;
                    break;
                case SpiceProto.MSG_DISPLAY_DRAW_BLACKNESS:
                case SpiceProto.MSG_DISPLAY_DRAW_WHITENESS:
                case SpiceProto.MSG_DISPLAY_DRAW_INVERS:
                    handleDrawRopOnly(msg, msgType);
                    break;
                case SpiceProto.MSG_DISPLAY_COPY_BITS:
                    handleCopyBits(msg);
                    stats.copyBits++;
                    break;
                case SpiceProto.MSG_DISPLAY_STREAM_CREATE:
                    handleStreamCreate(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_STREAM_CLIP:
                    handleStreamClip(msg);
                    break;
                case SpiceProto.MSG_DISPLAY_STREAM_DATA:
                    handleStreamData(msg, false);
                    break;
                case SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED:
                    handleStreamData(msg, true);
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
                    return;
            }
        } catch (CodecException ex) {
            stats.lastErrorMsgType = msgType;
            stats.lastErrorCode = ex.code;
            throw ex;
        }

        if ((msgType >= SpiceProto.MSG_DISPLAY_DRAW_FILL && msgType <= SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND)
                || msgType == SpiceProto.MSG_DISPLAY_DRAW_COMPOSITE
                || msgType == SpiceProto.MSG_DISPLAY_COPY_BITS
                || msgType == SpiceProto.MSG_DISPLAY_STREAM_DATA
                || msgType == SpiceProto.MSG_DISPLAY_STREAM_DATA_SIZED) {
            primaryDraws++;
            everDrawn = true;
        }
    }

    private void handleMsgList(byte[] body) throws CodecException {
        if (body.length < 2) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST too short");
        }
        int count = SpiceProto.getU16LE(body, 0);
        if (count > 256) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST count too large");
        }
        int minOff = 2 + count * 4;
        if (body.length < minOff) {
            throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST offsets truncated");
        }
        for (int i = 0; i < count; i++) {
            long offU = SpiceProto.getU32LE(body, 2 + i * 4);
            if (offU < minOff || offU + 6 > body.length) {
                throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST invalid sub offset");
            }
            int off = (int) offU;
            int subType = SpiceProto.getU16LE(body, off);
            long subSizeU = SpiceProto.getU32LE(body, off + 2);
            long subEnd = offU + 6 + subSizeU;
            if (subEnd > body.length) {
                throw new CodecException(CodecException.INVALID_FORMAT, "MSG_LIST sub body truncated");
            }
            byte[] subBody = subSizeU > 0
                    ? Arrays.copyOfRange(body, off + 6, (int) subEnd)
                    : new byte[0];
            minOff = (int) subEnd;
            handleMsgDepth(subType, subBody, 1);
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
        cacheClear();
        palCache.clear();
        glzDict.reset();
        glzCountSnap = 0;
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
                cacheRemove(id);
            } else if (rtype == 2) {
                palCache.remove(id);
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

    private static Rect readRect(byte[] b, int off) {
        return new Rect(
                SpiceProto.getI32LE(b, off),
                SpiceProto.getI32LE(b, off + 4),
                SpiceProto.getI32LE(b, off + 8),
                SpiceProto.getI32LE(b, off + 12));
    }

    private static ClipList parseClip(byte[] msg, int[] ioPos) throws CodecException {
        ClipList out = new ClipList();
        if (ioPos[0] >= msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip type");
        }
        int ctype = msg[ioPos[0]++] & 0xFF;
        if (ctype == SpiceProto.CLIP_NONE) {
            return out;
        }
        if (ctype != SpiceProto.CLIP_RECTS) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid clip type: " + ctype);
        }
        if (msg.length - ioPos[0] < 4) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip count");
        }
        long numU = SpiceProto.getU32LE(msg, ioPos[0]);
        int rectsPos = ioPos[0] + 4;
        if (numU > MAX_CLIP_RECTS) {
            throw new CodecException(CodecException.OVERFLOW, "too many clip rects: " + numU);
        }
        long need = numU * 16L;
        if (msg.length - rectsPos < need) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated clip rects");
        }
        int num = (int) numU;
        out.hasClip = true;
        out.rects = new Rect[num];
        for (int i = 0; i < num; i++) {
            out.rects[i] = readRect(msg, rectsPos + i * 16);
        }
        ioPos[0] = rectsPos + (int) need;
        return out;
    }

    private static DisplayBase parseDisplayBase(byte[] msg, int[] ioPos) throws CodecException {
        if (msg.length - ioPos[0] < 20) {
            throw new CodecException(CodecException.INVALID_FORMAT, "display base too short");
        }
        DisplayBase base = new DisplayBase();
        base.surfaceId = SpiceProto.getI32LE(msg, ioPos[0]);
        base.box = readRect(msg, ioPos[0] + 4);
        ioPos[0] += 20;
        base.clip = parseClip(msg, ioPos);
        return base;
    }

    private static Brush parseBrush(byte[] msg, int[] ioPos) throws CodecException {
        if (ioPos[0] >= msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated brush type");
        }
        Brush br = new Brush();
        br.type = msg[ioPos[0]++] & 0xFF;
        if (br.type == SpiceProto.BRUSH_NONE) return br;
        if (br.type == SpiceProto.BRUSH_SOLID) {
            if (msg.length - ioPos[0] < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated solid brush");
            }
            br.color = SpiceProto.getI32LE(msg, ioPos[0]);
            ioPos[0] += 4;
            return br;
        }
        if (br.type == SpiceProto.BRUSH_PATTERN) {
            if (msg.length - ioPos[0] < 12) {
                throw new CodecException(CodecException.INVALID_FORMAT, "truncated pattern brush");
            }
            br.patOff = SpiceProto.getU32LE(msg, ioPos[0]);
            br.patX = SpiceProto.getI32LE(msg, ioPos[0] + 4);
            br.patY = SpiceProto.getI32LE(msg, ioPos[0] + 8);
            ioPos[0] += 12;
            return br;
        }
        throw new CodecException(CodecException.INVALID_FORMAT, "invalid brush type: " + br.type);
    }

    private static QMask parseQMask(byte[] msg, int[] ioPos) throws CodecException {
        if (msg.length - ioPos[0] < 13) {
            throw new CodecException(CodecException.INVALID_FORMAT, "truncated qmask");
        }
        QMask qm = new QMask();
        qm.flags = msg[ioPos[0]] & 0xFF;
        qm.posX = SpiceProto.getI32LE(msg, ioPos[0] + 1);
        qm.posY = SpiceProto.getI32LE(msg, ioPos[0] + 5);
        qm.bitmapOff = SpiceProto.getU32LE(msg, ioPos[0] + 9);
        ioPos[0] += 13;
        return qm;
    }

    private DecodedMask decodeQMask(byte[] msg, QMask qm, int[] dstPixels) throws CodecException {
        DecodedMask out = new DecodedMask();
        if (qm == null || qm.bitmapOff == 0L) return out;
        DecodedImage img = decodeSpiceImage(msg, qm.bitmapOff);
        int[] mpx = (img.pixels == dstPixels) ? img.pixels.clone() : img.pixels;
        out.active = true;
        out.invers = (qm.flags & SpiceProto.MASK_FLAG_INVERS) != 0;
        out.posX = qm.posX;
        out.posY = qm.posY;
        out.pixels = mpx;
        out.w = img.w;
        out.h = img.h;
        return out;
    }

    private static boolean maskAllows(DecodedMask m, Rect box, int x, int y) {
        if (m == null || !m.active || m.pixels == null) return true;
        long mx = ((long) x - box.left) + m.posX;
        long my = ((long) y - box.top) + m.posY;
        if (mx < 0L || my < 0L || mx >= m.w || my >= m.h) return false;
        int px = m.pixels[(int) (my * m.w + mx)];
        boolean bit = (px & 0x00FFFFFF) != 0;
        return m.invers ? !bit : bit;
    }

    private static int applyRopPx(int dstPx, int srcPx, int rop, boolean srcIsBrush) {
        int invFlag = srcIsBrush ? SpiceProto.ROPD_INVERS_BRUSH : SpiceProto.ROPD_INVERS_SRC;
        int s = ((rop & invFlag) != 0) ? ~srcPx : srcPx;
        int d = ((rop & SpiceProto.ROPD_INVERS_DEST) != 0) ? ~dstPx : dstPx;
        int res = s;

        if ((rop & SpiceProto.ROPD_OP_BLACKNESS) != 0) res = 0x00000000;
        else if ((rop & SpiceProto.ROPD_OP_WHITENESS) != 0) res = 0x00FFFFFF;
        else if ((rop & SpiceProto.ROPD_OP_INVERS) != 0) res = ~d;
        else if ((rop & SpiceProto.ROPD_OP_OR) != 0) res = s | d;
        else if ((rop & SpiceProto.ROPD_OP_AND) != 0) res = s & d;
        else if ((rop & SpiceProto.ROPD_OP_XOR) != 0) res = s ^ d;

        if ((rop & SpiceProto.ROPD_INVERS_RES) != 0) res = ~res;
        return (res & 0x00FFFFFF) | 0xFF000000;
    }

    private static int applyOpaqueRopPx(int srcPx, int brushPx, int rop) {
        int s = ((rop & SpiceProto.ROPD_INVERS_SRC) != 0) ? ~srcPx : srcPx;
        int b = ((rop & SpiceProto.ROPD_INVERS_BRUSH) != 0) ? ~brushPx : brushPx;
        int res = s;

        if ((rop & SpiceProto.ROPD_OP_BLACKNESS) != 0) res = 0x00000000;
        else if ((rop & SpiceProto.ROPD_OP_WHITENESS) != 0) res = 0x00FFFFFF;
        else if ((rop & SpiceProto.ROPD_OP_INVERS) != 0) res = ~b;
        else if ((rop & SpiceProto.ROPD_OP_OR) != 0) res = s | b;
        else if ((rop & SpiceProto.ROPD_OP_AND) != 0) res = s & b;
        else if ((rop & SpiceProto.ROPD_OP_XOR) != 0) res = s ^ b;

        if ((rop & SpiceProto.ROPD_INVERS_RES) != 0) res = ~res;
        return (res & 0x00FFFFFF) | 0xFF000000;
    }

    private DecodedImage decodeSpiceImage(byte[] msg, long imgOffL) throws CodecException {
        return decodeSpiceImage(msg, imgOffL, false);
    }

    private DecodedImage decodeSpiceImage(byte[] msg, long imgOffL, boolean allowScratch) throws CodecException {
        if (imgOffL < 0L || imgOffL > msg.length || msg.length - imgOffL < 18L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "image descriptor out of bounds");
        }
        int imgOff = (int) imgOffL;
        long imgId = SpiceProto.getU64LE(msg, imgOff);
        int imgType = msg[imgOff + 8] & 0xFF;
        int imgFlags = msg[imgOff + 9] & 0xFF;
        long wU = SpiceProto.getU32LE(msg, imgOff + 10);
        long hU = SpiceProto.getU32LE(msg, imgOff + 14);
        int payloadOff = imgOff + 18;

        if (imgType == SpiceProto.IMAGE_TYPE_FROM_CACHE
                || imgType == SpiceProto.IMAGE_TYPE_FROM_CACHE_LOSSLESS) {
            PixmapEntry ent = cache.get(Long.valueOf(imgId));
            if (ent == null) {
                throw new CodecException(CodecException.NOT_FOUND, "pixmap cache miss id=" + imgId);
            }
            stats.imgCacheHits++;
            DecodedImage di = new DecodedImage();
            di.pixels = ent.pixels;
            di.w = ent.width;
            di.h = ent.height;
            di.hasAlpha = ent.hasAlpha;
            return di;
        }

        if (imgType == SpiceProto.IMAGE_TYPE_SURFACE) {
            if (msg.length - payloadOff < 4) {
                throw new CodecException(CodecException.INVALID_FORMAT, "IMAGE_TYPE_SURFACE truncated");
            }
            int sid = SpiceProto.getI32LE(msg, payloadOff);
            Surface s = findSurface(sid);
            if (s == null || s.pixels == null) {
                throw new CodecException(CodecException.NOT_FOUND, "source surface not found: " + sid);
            }
            DecodedImage di = new DecodedImage();
            di.pixels = s.pixels;
            di.w = s.width;
            di.h = s.height;
            di.hasAlpha = (s.format == SpiceProto.SURFACE_FMT_32_ARGB);
            return di;
        }

        if (wU <= 0L || hU <= 0L || wU > (Integer.MAX_VALUE / 4) || hU > Integer.MAX_VALUE) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid image dimensions");
        }
        long pxBytes = wU * hU * 4L;
        if (pxBytes > budget.maxSurfaceBytes) {
            throw new CodecException(CodecException.OVERFLOW, "image exceeds surface budget");
        }
        int w = (int) wU;
        int h = (int) hU;
        int needPx = w * h;
        int[] pixels;
        if (allowScratch) {
            if (imageScratch == null || imageScratch.length < needPx) {
                imageScratch = new int[needPx];
            }
            pixels = imageScratch;
        } else {
            pixels = new int[needPx];
        }
        boolean[] hasAlpha = new boolean[1];

        try {
            switch (imgType) {
                case SpiceProto.IMAGE_TYPE_BITMAP:
                    stats.imgBitmap++;
                    BitmapDecoder.decode(msg, payloadOff, w, h, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_QUIC: {
                    stats.imgQuic++;
                    if (msg.length - payloadOff < 4) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated QUIC size");
                    }
                    long qsize = SpiceProto.getU32LE(msg, payloadOff);
                    if (msg.length - payloadOff - 4 < qsize) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated QUIC payload");
                    }
                    QuicDecoder.decode(msg, payloadOff + 4, (int) qsize, w, h, pixels, hasAlpha);
                    break;
                }
                case SpiceProto.IMAGE_TYPE_LZ_RGB:
                case SpiceProto.IMAGE_TYPE_LZ_PLT:
                    stats.imgLz++;
                    LzDecoder.decodeLz(imgType, imgId, msg, payloadOff, w, h, null, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_GLZ_RGB:
                case SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB:
                    stats.imgGlz++;
                    LzDecoder.decodeLz(imgType, imgId, msg, payloadOff, w, h, glzDict, palCache, pixels, hasAlpha);
                    break;
                case SpiceProto.IMAGE_TYPE_LZ4: {
                    stats.imgLz4++;
                    if (msg.length - payloadOff < 4) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 size");
                    }
                    long dsize = SpiceProto.getU32LE(msg, payloadOff);
                    if (msg.length - payloadOff - 4 < dsize) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated LZ4 payload");
                    }
                    LzDecoder.decodeLz4(msg, payloadOff + 4, (int) dsize, w, h, pixels, hasAlpha);
                    break;
                }
                case SpiceProto.IMAGE_TYPE_JPEG:
                case SpiceProto.IMAGE_TYPE_JPEG_ALPHA: {
                    stats.imgJpeg++;
                    int hdrBytes = (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) ? 9 : 4;
                    if (msg.length - payloadOff < hdrBytes) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "truncated JPEG header");
                    }
                    int jflags = 0;
                    long jsize;
                    long dataSize = 0L;
                    int joff = payloadOff + hdrBytes;
                    if (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) {
                        jflags = msg[payloadOff] & 0xFF;
                        jsize = SpiceProto.getU32LE(msg, payloadOff + 1);
                        dataSize = SpiceProto.getU32LE(msg, payloadOff + 5);
                        if (msg.length - joff < dataSize || dataSize <= jsize) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "invalid JPEG_ALPHA sizes");
                        }
                    } else {
                        jsize = SpiceProto.getU32LE(msg, payloadOff);
                        if (msg.length - joff < jsize) {
                            throw new CodecException(CodecException.INVALID_FORMAT, "truncated JPEG data");
                        }
                    }
                    if (jpegDecoder == null) {
                        throw new CodecException(CodecException.UNSUPPORTED, "no JPEG decoder installed");
                    }
                    if (!jpegDecoder.decode(msg, joff, (int) jsize, w, h, pixels)) {
                        throw new CodecException(CodecException.INVALID_FORMAT, "JPEG decode failed");
                    }
                    if (imgType == SpiceProto.IMAGE_TYPE_JPEG_ALPHA) {
                        LzDecoder.decodeLzAlpha(
                                msg, joff + (int) jsize, (int) (dataSize - jsize),
                                w, h, (jflags & 1) != 0, pixels);
                        hasAlpha[0] = true;
                    }
                    break;
                }
                default:
                    throw new CodecException(CodecException.UNSUPPORTED, "unsupported image type: " + imgType);
            }
        } catch (CodecException ex) {
            stats.lastErrorImgType = imgType;
            throw ex;
        }

        if ((imgFlags & (SpiceProto.IMAGE_FLAG_CACHE_ME | SpiceProto.IMAGE_FLAG_CACHE_REPLACE_ME)) != 0) {
            cachePut(imgId, w, h, pixels, hasAlpha[0]);
        }
        glzCountSnap = glzDict.size();

        DecodedImage di = new DecodedImage();
        di.pixels = pixels;
        di.w = w;
        di.h = h;
        di.hasAlpha = hasAlpha[0];
        return di;
    }

    private void fillRectClipped(
            Surface dst, Rect box, ClipList clip, DecodedMask mask,
            int color, int rop, boolean srcIsBrush) {
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = box.intersect(surfR);
        if (baseR.isEmpty()) return;

        boolean noMask = (mask == null || !mask.active);
        int invFlags = SpiceProto.ROPD_INVERS_DEST | SpiceProto.ROPD_INVERS_SRC
                | SpiceProto.ROPD_INVERS_BRUSH | SpiceProto.ROPD_INVERS_RES;
        boolean fastFill = noMask && ((rop & invFlags) == 0)
                && (rop == SpiceProto.ROPD_OP_PUT
                    || rop == SpiceProto.ROPD_OP_BLACKNESS
                    || rop == SpiceProto.ROPD_OP_WHITENESS);
        int fillPx = fastFill ? applyRopPx(0, color, rop, srcIsBrush) : 0;

        int nClips = (clip != null && clip.hasClip) ? clip.rects.length : 1;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            if (fastFill) {
                for (int y = cr.top; y < cr.bottom; y++) {
                    int row = y * dst.width;
                    Arrays.fill(dst.pixels, row + cr.left, row + cr.right, fillPx);
                }
            } else {
                for (int y = cr.top; y < cr.bottom; y++) {
                    int row = y * dst.width;
                    for (int x = cr.left; x < cr.right; x++) {
                        if (!maskAllows(mask, box, x, y)) continue;
                        dst.pixels[row + x] = applyRopPx(dst.pixels[row + x], color, rop, srcIsBrush);
                    }
                }
            }
            markDirty(dst, cr);
        }
    }

    private void blitClipped(
            Surface dst, Rect box, ClipList clip, DecodedMask mask,
            int[] srcArgb, int srcW, int srcH, Rect srcArea,
            int rop, boolean alphaBlend, boolean srcHasAlpha, boolean destHasAlpha,
            int globalAlpha, boolean hasColorKey, int transparentRgb) {
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = box.intersect(surfR);
        if (baseR.isEmpty()) return;

        long boxW = (long) box.right - box.left;
        long boxH = (long) box.bottom - box.top;
        long saW = (long) srcArea.right - srcArea.left;
        long saH = (long) srcArea.bottom - srcArea.top;
        if (boxW <= 0L || boxH <= 0L || saW <= 0L || saH <= 0L) return;

        int[] srcView = (srcArgb == dst.pixels) ? srcArgb.clone() : srcArgb;
        int[] dstPixels = dst.pixels;
        int dstW = dst.width;
        boolean noMask = (mask == null || !mask.active);
        boolean oneToOne = (boxW == saW && boxH == saH);
        int nClips = (clip != null && clip.hasClip) ? clip.rects.length : 1;

        if (!hasColorKey && !alphaBlend && rop == SpiceProto.ROPD_OP_PUT && noMask && oneToOne) {
            for (int ci = 0; ci < nClips; ci++) {
                Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
                if (cr.isEmpty()) continue;
                /* Server coordinates: the shift and the sums need more than 32 bits. */
                long dy = (long) srcArea.top - box.top;
                long dx = (long) srcArea.left - box.left;
                long ys = Math.max(cr.top, -dy);
                long xs = Math.max(cr.left, -dx);
                long ye = Math.min(cr.bottom, srcH - dy);
                long xe = Math.min(cr.right, srcW - dx);
                if (xs >= xe || ys >= ye) continue;
                int copyW = (int) (xe - xs);
                int rows = (int) (ye - ys);
                int sOff = (int) ((ys + dy) * srcW + xs + dx);
                int dOff = (int) (ys * dstW + xs);
                for (int r = 0; r < rows; r++, sOff += srcW, dOff += dstW) {
                    if (!srcHasAlpha) {
                        System.arraycopy(srcView, sOff, dstPixels, dOff, copyW);
                    } else {
                        for (int i = 0; i < copyW; i++) {
                            dstPixels[dOff + i] = srcView[sOff + i] | 0xFF000000;
                        }
                    }
                }
                markDirty(dst, cr);
            }
            return;
        }

        int keyRgb = transparentRgb & 0x00FFFFFF;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = (clip != null && clip.hasClip) ? baseR.intersect(clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            int cw = cr.right - cr.left;
            int[] sxMap = null;
            if (!oneToOne) {
                if (sxMapScratch == null || sxMapScratch.length < cw) {
                    sxMapScratch = new int[cw];
                }
                sxMap = sxMapScratch;
                for (int i = 0; i < cw; i++) {
                    long dx = (long) (cr.left + i) - box.left;
                    if (dx < 0L) {
                        sxMap[i] = -1;
                    } else {
                        long sx = srcArea.left + (dx * saW) / boxW;
                        sxMap[i] = (sx < 0L || sx >= srcW) ? -1 : (int) sx;
                    }
                }
            }
            for (int y = cr.top; y < cr.bottom; y++) {
                long dy = (long) y - box.top;
                if (dy < 0L) continue;
                long sy = oneToOne ? (srcArea.top + dy) : (srcArea.top + (dy * saH) / boxH);
                if (sy < 0L || sy >= srcH) continue;
                int drow = y * dstW;
                int srow = ((int) sy) * srcW;

                for (int i = 0; i < cw; i++) {
                    int x = cr.left + i;
                    if (!noMask && !maskAllows(mask, box, x, y)) continue;
                    int sx;
                    if (oneToOne) {
                        long dx = (long) x - box.left;
                        if (dx < 0L) continue;
                        long sxL = srcArea.left + dx;
                        if (sxL < 0L || sxL >= srcW) continue;
                        sx = (int) sxL;
                    } else {
                        sx = sxMap[i];
                        if (sx < 0) continue;
                    }
                    int spx = srcView[srow + sx];

                    if (hasColorKey) {
                        if ((spx & 0x00FFFFFF) == keyRgb) continue;
                        dstPixels[drow + x] = spx | 0xFF000000;
                    } else if (alphaBlend) {
                        int dpx = dstPixels[drow + x];
                        int sa = (spx >>> 24) & 0xFF;
                        int sr = (spx >>> 16) & 0xFF;
                        int sg = (spx >>> 8) & 0xFF;
                        int sb = spx & 0xFF;
                        int da = (dpx >>> 24) & 0xFF;
                        int dr = (dpx >>> 16) & 0xFF;
                        int dg = (dpx >>> 8) & 0xFF;
                        int db = dpx & 0xFF;
                        int outA, outR, outG, outB;
                        if (srcHasAlpha) {
                            int effA = (sa * globalAlpha) / 255;
                            int inv = 255 - effA;
                            outR = Math.min(255, (sr * globalAlpha) / 255 + (dr * inv) / 255);
                            outG = Math.min(255, (sg * globalAlpha) / 255 + (dg * inv) / 255);
                            outB = Math.min(255, (sb * globalAlpha) / 255 + (db * inv) / 255);
                            outA = destHasAlpha ? Math.min(255, effA + (da * inv) / 255) : 0xFF;
                        } else {
                            int inv = 255 - globalAlpha;
                            outR = (sr * globalAlpha + dr * inv) / 255;
                            outG = (sg * globalAlpha + dg * inv) / 255;
                            outB = (sb * globalAlpha + db * inv) / 255;
                            outA = destHasAlpha ? Math.min(255, globalAlpha + (da * inv) / 255) : 0xFF;
                        }
                        dstPixels[drow + x] = (outA << 24) | (outR << 16) | (outG << 8) | outB;
                    } else if (rop == SpiceProto.ROPD_OP_PUT) {
                        dstPixels[drow + x] = spx | 0xFF000000;
                    } else {
                        dstPixels[drow + x] = applyRopPx(dstPixels[drow + x], spx, rop, false);
                    }
                }
            }
            markDirty(dst, cr);
        }
    }

    private void handleDrawCopy(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        if (msg.length - pos[0] < 23) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_COPY truncated");
        }
        long srcOff = SpiceProto.getU32LE(msg, pos[0]);
        pos[0] += 4;
        Rect srcArea = readRect(msg, pos[0]);
        pos[0] += 16;
        int rop = SpiceProto.getU16LE(msg, pos[0]);
        pos[0] += 3; /* rop(2) + scale_mode(1) */
        QMask qmask = parseQMask(msg, pos);
        if (srcOff == 0L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_COPY null src_bitmap");
        }
        DecodedMask mask;
        DecodedImage src;
        try {
            mask = decodeQMask(msg, qmask, dst.pixels);
            src = decodeSpiceImage(msg, srcOff, !mask.active);
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }
        blitClipped(dst, base.box, base.clip, mask, src.pixels, src.w, src.h, srcArea,
                rop, false, src.hasAlpha, false, 255, false, 0);
    }

    private void handleDrawOpaque(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        if (msg.length - pos[0] < 20) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE truncated");
        }
        long srcOff = SpiceProto.getU32LE(msg, pos[0]);
        pos[0] += 4;
        Rect srcArea = readRect(msg, pos[0]);
        pos[0] += 16;
        Brush brush = parseBrush(msg, pos);
        if (msg.length - pos[0] < 3) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE rop truncated");
        }
        int rop = SpiceProto.getU16LE(msg, pos[0]);
        pos[0] += 3;
        QMask qmask = parseQMask(msg, pos);
        if (srcOff == 0L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_OPAQUE null src_bitmap");
        }
        DecodedMask mask;
        DecodedImage src;
        DecodedImage pat = null;
        try {
            mask = decodeQMask(msg, qmask, dst.pixels);
            src = decodeSpiceImage(msg, srcOff);
            if (brush.type == SpiceProto.BRUSH_PATTERN && brush.patOff != 0L) {
                pat = decodeSpiceImage(msg, brush.patOff);
            }
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }
        int[] srcView = (src.pixels == dst.pixels) ? src.pixels.clone() : src.pixels;
        int[] patView = (pat != null && pat.pixels == dst.pixels) ? pat.pixels.clone() : (pat != null ? pat.pixels : null);

        long boxW = (long) base.box.right - base.box.left;
        long boxH = (long) base.box.bottom - base.box.top;
        long saW = (long) srcArea.right - srcArea.left;
        long saH = (long) srcArea.bottom - srcArea.top;
        if (boxW <= 0L || boxH <= 0L || saW <= 0L || saH <= 0L || src.w <= 0 || src.h <= 0) {
            return;
        }
        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect baseR = base.box.intersect(surfR);
        int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
            if (cr.isEmpty()) continue;
            for (int y = cr.top; y < cr.bottom; y++) {
                long dy = (long) y - base.box.top;
                if (dy < 0L) continue;
                long sy = srcArea.top + (dy * saH) / boxH;
                if (sy < 0L || sy >= src.h) continue;
                int drow = y * dst.width;
                int srow = ((int) sy) * src.w;
                int prow = 0;
                if (patView != null && pat.w > 0 && pat.h > 0) {
                    long pyS = ((long) y - brush.patY) % pat.h;
                    if (pyS < 0L) pyS += pat.h;
                    prow = ((int) pyS) * pat.w;
                }
                for (int x = cr.left; x < cr.right; x++) {
                    if (!maskAllows(mask, base.box, x, y)) continue;
                    long dx = (long) x - base.box.left;
                    if (dx < 0L) continue;
                    long sx = srcArea.left + (dx * saW) / boxW;
                    if (sx < 0L || sx >= src.w) continue;
                    int spx = srcView[srow + (int) sx];
                    int bpx = 0;
                    if (brush.type == SpiceProto.BRUSH_SOLID) {
                        bpx = brush.color;
                    } else if (patView != null) {
                        long pxS = ((long) x - brush.patX) % pat.w;
                        if (pxS < 0L) pxS += pat.w;
                        bpx = patView[prow + (int) pxS];
                    }
                    dst.pixels[drow + x] = applyOpaqueRopPx(spx, bpx, rop);
                }
            }
            markDirty(dst, cr);
        }
    }

    private void handleDrawAlphaBlend(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        if (msg.length - pos[0] < 22) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_ALPHA_BLEND truncated");
        }
        int alphaFlags = msg[pos[0]] & 0xFF;
        int alpha = msg[pos[0] + 1] & 0xFF;
        long srcOff = SpiceProto.getU32LE(msg, pos[0] + 2);
        Rect srcArea = readRect(msg, pos[0] + 6);
        if (srcOff == 0L || srcOff + 18L > msg.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_ALPHA_BLEND bad src_bitmap");
        }
        int imgType = msg[(int) srcOff + 8] & 0xFF;
        DecodedImage src;
        try {
            src = decodeSpiceImage(msg, srcOff, true);
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }
        if (alpha > 0) {
            boolean srcHasAlpha = (imgType == SpiceProto.IMAGE_TYPE_SURFACE)
                    ? ((alphaFlags & SpiceProto.ALPHA_FLAG_SRC_SURFACE_HAS_ALPHA) != 0)
                    : src.hasAlpha;
            boolean destHasAlpha = ((alphaFlags & SpiceProto.ALPHA_FLAG_DEST_HAS_ALPHA) != 0)
                    && (dst.format == SpiceProto.SURFACE_FMT_32_ARGB);
            blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, srcArea,
                    0, true, srcHasAlpha, destHasAlpha, alpha, false, 0);
        }
    }

    private void handleDrawTransparent(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        if (msg.length - pos[0] < 28) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_TRANSPARENT truncated");
        }
        long srcOff = SpiceProto.getU32LE(msg, pos[0]);
        Rect srcArea = readRect(msg, pos[0] + 4);
        int trueColor = SpiceProto.getI32LE(msg, pos[0] + 24);
        if (srcOff == 0L) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_TRANSPARENT null src_bitmap");
        }
        DecodedImage src;
        try {
            src = decodeSpiceImage(msg, srcOff, true);
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }
        blitClipped(dst, base.box, base.clip, null, src.pixels, src.w, src.h, srcArea,
                SpiceProto.ROPD_OP_PUT, false, false, false, 255, true, trueColor);
    }

    private void handleDrawFill(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        Brush brush = parseBrush(msg, pos);
        if (msg.length - pos[0] < 2) {
            throw new CodecException(CodecException.INVALID_FORMAT, "DRAW_FILL rop truncated");
        }
        int rop = SpiceProto.getU16LE(msg, pos[0]);
        pos[0] += 2;
        QMask qmask = parseQMask(msg, pos);
        DecodedMask mask;
        try {
            mask = decodeQMask(msg, qmask, dst.pixels);
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }

        if (brush.type == SpiceProto.BRUSH_SOLID || brush.type == SpiceProto.BRUSH_NONE) {
            int col = (brush.type == SpiceProto.BRUSH_SOLID) ? brush.color : 0;
            fillRectClipped(dst, base.box, base.clip, mask, col, rop, true);
        } else if (brush.type == SpiceProto.BRUSH_PATTERN && brush.patOff != 0L) {
            DecodedImage pat;
            try {
                pat = decodeSpiceImage(msg, brush.patOff);
            } catch (CodecException ex) {
                if (ex.code == CodecException.UNSUPPORTED) {
                    stats.unhandledMsgs++;
                    return;
                }
                throw ex;
            }
            int[] patView = (pat.pixels == dst.pixels) ? pat.pixels.clone() : pat.pixels;
            if (pat.w > 0 && pat.h > 0) {
                Rect surfR = new Rect(0, 0, dst.height, dst.width);
                Rect baseR = base.box.intersect(surfR);
                int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
                for (int ci = 0; ci < nClips; ci++) {
                    Rect cr = base.clip.hasClip ? baseR.intersect(base.clip.rects[ci]) : baseR;
                    if (cr.isEmpty()) continue;
                    for (int y = cr.top; y < cr.bottom; y++) {
                        long pyS = ((long) y - brush.patY) % pat.h;
                        if (pyS < 0L) pyS += pat.h;
                        int drow = y * dst.width;
                        int prow = ((int) pyS) * pat.w;
                        for (int x = cr.left; x < cr.right; x++) {
                            if (!maskAllows(mask, base.box, x, y)) continue;
                            long pxS = ((long) x - brush.patX) % pat.w;
                            if (pxS < 0L) pxS += pat.w;
                            int c = patView[prow + (int) pxS];
                            dst.pixels[drow + x] = applyRopPx(dst.pixels[drow + x], c, rop, true);
                        }
                    }
                    markDirty(dst, cr);
                }
            }
        }
    }

    private void handleDrawRopOnly(byte[] msg, int msgType) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        QMask qmask = parseQMask(msg, pos);
        DecodedMask mask;
        try {
            mask = decodeQMask(msg, qmask, dst.pixels);
        } catch (CodecException ex) {
            if (ex.code == CodecException.UNSUPPORTED) {
                stats.unhandledMsgs++;
                return;
            }
            throw ex;
        }
        int rop = SpiceProto.ROPD_OP_BLACKNESS;
        if (msgType == SpiceProto.MSG_DISPLAY_DRAW_WHITENESS) rop = SpiceProto.ROPD_OP_WHITENESS;
        else if (msgType == SpiceProto.MSG_DISPLAY_DRAW_INVERS) rop = SpiceProto.ROPD_OP_INVERS;
        fillRectClipped(dst, base.box, base.clip, mask, 0, rop, false);
    }

    private void handleCopyBits(byte[] msg) throws CodecException {
        int[] pos = new int[1];
        DisplayBase base = parseDisplayBase(msg, pos);
        Surface dst = findSurface(base.surfaceId);
        if (dst == null) {
            throw new CodecException(CodecException.NOT_FOUND, "target surface missing: " + base.surfaceId);
        }
        if (msg.length - pos[0] < 8) {
            throw new CodecException(CodecException.INVALID_FORMAT, "COPY_BITS truncated");
        }
        int srcX = SpiceProto.getI32LE(msg, pos[0]);
        int srcY = SpiceProto.getI32LE(msg, pos[0] + 4);

        Rect surfR = new Rect(0, 0, dst.height, dst.width);
        Rect r = base.box.intersect(surfR);
        if (r.isEmpty()) return;

        long dx = (long) base.box.left - srcX;
        long dy = (long) base.box.top - srcY;
        long dl = r.left;
        long dt = r.top;
        long dr = r.right;
        long db = r.bottom;

        if (dl - dx < 0L) dl = dx;
        if (dt - dy < 0L) dt = dy;
        long srcLimR = dx + dst.width;
        long srcLimB = dy + dst.height;
        if (dr > srcLimR) dr = srcLimR;
        if (db > srcLimB) db = srcLimB;
        if (dl < 0L) dl = 0L;
        if (dt < 0L) dt = 0L;
        if (dr > dst.width) dr = dst.width;
        if (db > dst.height) db = dst.height;
        if (dl >= dr || dt >= db) return;

        Rect clamped = new Rect((int) dt, (int) dl, (int) db, (int) dr);
        boolean topToBottom = (dy <= 0L);
        int nClips = base.clip.hasClip ? base.clip.rects.length : 1;
        int[] srcBase = (base.clip.hasClip && nClips > 1 && (dx != 0L || dy != 0L))
                ? dst.pixels.clone() : dst.pixels;

        for (int ci = 0; ci < nClips; ci++) {
            Rect cr = base.clip.hasClip ? clamped.intersect(base.clip.rects[ci]) : clamped;
            if (cr.isEmpty()) continue;
            int w = cr.right - cr.left;
            int h = cr.bottom - cr.top;
            for (int i = 0; i < h; i++) {
                int y = topToBottom ? (cr.top + i) : (cr.bottom - 1 - i);
                int sy = (int) (y - dy);
                int dstOff = y * dst.width + cr.left;
                int srcOff = sy * dst.width + (int) (cr.left - dx);
                System.arraycopy(srcBase, srcOff, dst.pixels, dstOff, w);
            }
            markDirty(dst, cr);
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
        Rect dest = readRect(msg, 34);
        int[] pos = new int[] { 50 };
        ClipList clip = parseClip(msg, pos);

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
        ClipList clip = parseClip(msg, pos);
        for (int i = 0; i < MAX_STREAMS; i++) {
            if (streams[i].active && streams[i].id == id) {
                streams[i].clip = clip;
                break;
            }
        }
    }

    private void handleStreamData(byte[] msg, boolean sized) throws CodecException {
        StreamJob job = new StreamJob();
        if (!prepareStreamJobInternal(msg, sized, job)) {
            return;
        }
        int needPx = job.w * job.h;
        if (streamScratch == null || streamScratch.length < needPx) {
            streamScratch = new int[needPx];
        }
        int res = decodeStreamJob(job, msg, streamScratch);
        commitStreamFrame(job, streamScratch, res);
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
            dest = readRect(msg, 16);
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

    private static Rect[] copyClipRects(ClipList clip) {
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
                Rect box = readRect(msg, 4);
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
            flipArrayTopDown(argb, w, h);
        }
        ClipList clip = null;
        if (clipRects != null) {
            clip = new ClipList();
            clip.hasClip = true;
            clip.rects = clipRects;
        }
        Rect srcArea = new Rect(0, 0, Math.min(h, areaH), Math.min(w, areaW));
        blitClipped(dst, dest, clip, null, argb, w, h, srcArea,
                SpiceProto.ROPD_OP_PUT, false, false, false, 255, false, 0);
    }

    /** Commits a decoded stream frame onto its target surface. Must be called under display.lock. */
    public void commitStreamFrame(StreamJob job, int[] frame, int res) {
        int ci = (job.codecType >= 0 && job.codecType < 8) ? job.codecType : 0;
        if (res == VIDEO_OK) {
            Surface dst = findSurface(job.surfaceId);
            if (dst == null) return;
            if ((job.flags & SpiceProto.STREAM_FLAG_TOP_DOWN) == 0 && job.h > 1) {
                flipArrayTopDown(frame, job.w, job.h);
            }
            Rect srcArea = new Rect(0, 0, job.areaH, job.areaW);
            blitClipped(dst, job.dest, job.clip, null, frame, job.w, job.h, srcArea,
                    SpiceProto.ROPD_OP_PUT, false, false, false, 255, false, 0);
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

    private void flipArrayTopDown(int[] argb, int w, int h) {
        if (flipRowScratch == null || flipRowScratch.length < w) {
            flipRowScratch = new int[w];
        }
        int half = h / 2;
        for (int y = 0; y < half; y++) {
            int top = y * w;
            int bot = (h - 1 - y) * w;
            System.arraycopy(argb, top, flipRowScratch, 0, w);
            System.arraycopy(argb, bot, argb, top, w);
            System.arraycopy(flipRowScratch, 0, argb, bot, w);
        }
    }
}
