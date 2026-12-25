/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.IOException;
import java.util.Arrays;
import java.util.zip.Deflater;

import org.retespice.core.codec.BitmapDecoder;
import org.retespice.core.codec.CodecException;
import org.retespice.core.codec.GlzDict;
import org.retespice.core.codec.LzDecoder;
import org.retespice.core.codec.PaletteCache;
import org.retespice.core.codec.QuicDecoder;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Comprehensive P2 unit & loopback integration tests for lossless codecs, DisplayState,
 * memory budgets, black-screen keptPixels recovery, and live Display channel delivery.
 */
final class DisplayCodecTests {

    interface Checker {
        void check(String name, boolean cond);
        void checkEq(String name, Object expected, Object actual);
    }

    private static boolean appPath;

    private static void send(DisplayState st, int type, byte[] msg) throws CodecException {
        if (appPath) st.handleMsgAsyncDecode(type, msg);
        else st.handleMsg(type, msg);
    }

    static void runAll(Checker c) throws Exception {
        testDisplayBudget(c);
        testBitmapAllFormatsAndCache(c);
        testLzRgbExtGlzZlibAndAlpha(c);
        testGlzRgbaLongOfsAndPltMask(c);
        testLz4MultiBlock(c);
        testQuicRoundTripAllFormats(c);
        /* The app decodes through handleMsgAsyncDecode; both ways must give the same pixels. */
        for (int i = 0; i < 2; i++) {
            appPath = i == 1;
            testDisplaySurfaceLifecycleAndKeptPixels(c);
            testDisplayDrawOpsClipMaskAndCache(c);
            testDisplayMonitorsAndStreams(c);
            testFastBlitFillAndScratchReuse(c);
            testOverlayHelpersAndBudgetPixels(c);
            testLiveMockDisplaySession(c);
        }
    }

    private static void putU32BE(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static void putRect(byte[] b, int off, int top, int left, int bottom, int right) {
        SpiceProto.putI32LE(b, off, top);
        SpiceProto.putI32LE(b, off + 4, left);
        SpiceProto.putI32LE(b, off + 8, bottom);
        SpiceProto.putI32LE(b, off + 12, right);
    }

    private static void testDisplayBudget(Checker c) {
        DisplayBudget low = DisplayBudget.forHeapMb(32);
        c.check("budget 32MB prefers RGB_565", low.preferRgb565 && low.pixmapCacheBytes == 4 * 1024 * 1024);
        DisplayBudget mid = DisplayBudget.forHeapMb(96);
        c.check("budget 96MB ARGB_8888", !mid.preferRgb565 && mid.maxSurfaceBytes == 32 * 1024 * 1024);
        DisplayBudget high = DisplayBudget.forHeapMb(256);
        c.check("budget 256MB high cap", !high.preferRgb565 && high.maxSurfaceBytes == 64 * 1024 * 1024);
    }

    private static void testBitmapAllFormatsAndCache(Checker c) throws Exception {
        PaletteCache pal = new PaletteCache();
        int[] out = new int[4];
        boolean[] alpha = new boolean[1];

        // 2x2 24-bit bottom-up with padded stride=8
        byte[] b24 = new byte[18 + 16];
        b24[0] = SpiceProto.BITMAP_FMT_24BIT;
        b24[1] = 0; // bottom-up
        SpiceProto.putU32LE(b24, 2, 2);
        SpiceProto.putU32LE(b24, 6, 2);
        SpiceProto.putU32LE(b24, 10, 8);
        SpiceProto.putU32LE(b24, 14, 0);
        // bottom row (y=1)
        b24[18] = (byte) 0xFF; b24[19] = 0; b24[20] = 0;
        b24[21] = 0x11; b24[22] = 0x22; b24[23] = 0x33;
        // top row (y=0)
        b24[26] = (byte) 0xAA; b24[27] = (byte) 0xBB; b24[28] = (byte) 0xCC;
        b24[29] = (byte) 0xDD; b24[30] = (byte) 0xEE; b24[31] = (byte) 0xFF;
        BitmapDecoder.decode(b24, 0, 2, 2, pal, out, alpha);
        c.checkEq("BMP 24 top-left", 0xFFCCBBAA, out[0]);
        c.checkEq("BMP 24 bot-right", 0xFF332211, out[3]);
        c.check("BMP 24 no alpha", !alpha[0]);

        // 2x1 8BIT with inline palette + PAL_CACHE_ME, then PAL_FROM_CACHE
        byte[] b8 = new byte[18 + 2 + 10 + 12];
        b8[0] = SpiceProto.BITMAP_FMT_8BIT;
        b8[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN | SpiceProto.BITMAP_FLAG_PAL_CACHE_ME;
        SpiceProto.putU32LE(b8, 2, 2);
        SpiceProto.putU32LE(b8, 6, 1);
        SpiceProto.putU32LE(b8, 10, 2);
        SpiceProto.putU32LE(b8, 14, 20); // pal_off
        b8[18] = 1; b8[19] = 2;
        SpiceProto.putU64LE(b8, 20, 0x1234L);
        SpiceProto.putU16LE(b8, 28, 3);
        SpiceProto.putU32LE(b8, 30, 0);
        SpiceProto.putU32LE(b8, 34, 0x00AABBCC);
        SpiceProto.putU32LE(b8, 38, 0x00112233);
        BitmapDecoder.decode(b8, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 8 inline pal 0", 0xFFAABBCC, out[0]);
        c.checkEq("BMP 8 inline pal 1", 0xFF112233, out[1]);

        byte[] b8c = new byte[22 + 2];
        b8c[0] = SpiceProto.BITMAP_FMT_8BIT;
        b8c[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN | SpiceProto.BITMAP_FLAG_PAL_FROM_CACHE;
        SpiceProto.putU32LE(b8c, 2, 2);
        SpiceProto.putU32LE(b8c, 6, 1);
        SpiceProto.putU32LE(b8c, 10, 2);
        SpiceProto.putU64LE(b8c, 14, 0x1234L);
        b8c[22] = 2; b8c[23] = 1;
        BitmapDecoder.decode(b8c, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 8 cached pal 0", 0xFF112233, out[0]);
        c.checkEq("BMP 8 cached pal 1", 0xFFAABBCC, out[1]);

        // 16BIT LE x1r5g5b5 (pure red 0x7c00, pure blue 0x001f)
        byte[] b16 = new byte[18 + 4];
        b16[0] = SpiceProto.BITMAP_FMT_16BIT;
        b16[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(b16, 2, 2);
        SpiceProto.putU32LE(b16, 6, 1);
        SpiceProto.putU32LE(b16, 10, 4);
        SpiceProto.putU16LE(b16, 18, 0x7C00);
        SpiceProto.putU16LE(b16, 20, 0x001F);
        BitmapDecoder.decode(b16, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 16 red", 0xFFFF0000, out[0]);
        c.checkEq("BMP 16 blue", 0xFF0000FF, out[1]);

        // RGBA & 8BIT_A
        byte[] brgba = new byte[18 + 4];
        brgba[0] = SpiceProto.BITMAP_FMT_RGBA;
        brgba[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(brgba, 2, 1);
        SpiceProto.putU32LE(brgba, 6, 1);
        SpiceProto.putU32LE(brgba, 10, 4);
        SpiceProto.putI32LE(brgba, 18, 0x80112233);
        BitmapDecoder.decode(brgba, 0, 1, 1, pal, out, alpha);
        c.checkEq("BMP RGBA", 0x80112233, out[0]);
        c.check("BMP RGBA hasAlpha", alpha[0]);

        byte[] ba8 = new byte[18 + 2];
        ba8[0] = SpiceProto.BITMAP_FMT_8BIT_A;
        ba8[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(ba8, 2, 2);
        SpiceProto.putU32LE(ba8, 6, 1);
        SpiceProto.putU32LE(ba8, 10, 2);
        ba8[18] = 0x40; ba8[19] = (byte) 0xFF;
        BitmapDecoder.decode(ba8, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 8BIT_A", 0x40404040, out[0]);
        c.check("BMP 8BIT_A hasAlpha", alpha[0]);

        // 4BIT_LE / 4BIT_BE / 1BIT_LE / 1BIT_BE
        byte[] b4 = new byte[18 + 1 + 10 + 8];
        b4[0] = SpiceProto.BITMAP_FMT_4BIT_BE;
        b4[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(b4, 2, 2); SpiceProto.putU32LE(b4, 6, 1);
        SpiceProto.putU32LE(b4, 10, 1); SpiceProto.putU32LE(b4, 14, 19);
        b4[18] = 0x10; // hi=1, lo=0
        SpiceProto.putU16LE(b4, 27, 2);
        SpiceProto.putU32LE(b4, 29, 0x00111111);
        SpiceProto.putU32LE(b4, 33, 0x00222222);
        BitmapDecoder.decode(b4, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 4BIT_BE px0", 0xFF222222, out[0]);
        c.checkEq("BMP 4BIT_BE px1", 0xFF111111, out[1]);
        b4[0] = SpiceProto.BITMAP_FMT_4BIT_LE;
        BitmapDecoder.decode(b4, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 4BIT_LE px0", 0xFF111111, out[0]);
        c.checkEq("BMP 4BIT_LE px1", 0xFF222222, out[1]);

        byte[] b1 = new byte[18 + 1];
        b1[0] = SpiceProto.BITMAP_FMT_1BIT_BE;
        b1[1] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(b1, 2, 2); SpiceProto.putU32LE(b1, 6, 1);
        SpiceProto.putU32LE(b1, 10, 1); SpiceProto.putU32LE(b1, 14, 0);
        b1[18] = (byte) 0x80; // bit0=1, bit1=0
        BitmapDecoder.decode(b1, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 1BIT_BE px0", 0xFFFFFFFF, out[0]);
        c.checkEq("BMP 1BIT_BE px1", 0xFF000000, out[1]);
        b1[0] = SpiceProto.BITMAP_FMT_1BIT_LE;
        b1[18] = 0x02; // bit0=0, bit1=1
        BitmapDecoder.decode(b1, 0, 2, 1, pal, out, alpha);
        c.checkEq("BMP 1BIT_LE px0", 0xFF000000, out[0]);
        c.checkEq("BMP 1BIT_LE px1", 0xFFFFFFFF, out[1]);

        // Truncated rejected
        boolean threw = false;
        try {
            BitmapDecoder.decode(Arrays.copyOf(b24, b24.length - 1), 0, 2, 2, pal, out, alpha);
        } catch (CodecException e) {
            threw = (e.code == CodecException.INVALID_FORMAT);
        }
        c.check("BMP truncated rejected", threw);
    }

    private static void testLzRgbExtGlzZlibAndAlpha(Checker c) throws Exception {
        // 4x1 LZ_RGB top-down: 2 literals + 2-px match (ofs=2)
        int blobLen = 28 + 1 + 6 + 2;
        byte[] lz = new byte[4 + blobLen];
        SpiceProto.putU32LE(lz, 0, blobLen);
        SpiceProto.putU32LE(lz, 4, 0x4C5A2020);
        putU32BE(lz, 8, 0x00010001);
        putU32BE(lz, 12, 8); // RGB32
        putU32BE(lz, 16, 4);
        putU32BE(lz, 20, 1);
        putU32BE(lz, 24, 16);
        putU32BE(lz, 28, 1);
        lz[32] = 1;
        lz[33] = 0x10; lz[34] = 0x20; lz[35] = 0x30;
        lz[36] = 0x40; lz[37] = 0x50; lz[38] = 0x60;
        lz[39] = (byte) (2 << 5);
        lz[40] = 1;
        int[] out = new int[4];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 1L, lz, 0, 4, 1, null, null, out, null);
        c.checkEq("LZ RGB32 px0", 0xFF302010, out[0]);
        c.checkEq("LZ RGB32 px3", 0xFF605040, out[3]);

        // 8201x1 LZ_RGB testing len==7 extra byte and ofs==0x1fff 16-bit BE ext
        int wExt = 8201;
        byte[] big = new byte[4 + 28 + 8193 * 3 + 300 + 16];
        int p = 28;
        int remain = 8193;
        for (int done = 0; remain > 0; ) {
            int run = Math.min(remain, 32);
            big[4 + p++] = (byte) (run - 1);
            for (int i = 0; i < run; i++) {
                big[4 + p++] = (done == 0 && i == 0) ? (byte) 0xAA : 0x11;
                big[4 + p++] = (done == 0 && i == 0) ? (byte) 0xBB : 0x22;
                big[4 + p++] = (done == 0 && i == 0) ? (byte) 0xCC : 0x33;
            }
            done += run;
            remain -= run;
        }
        big[4 + p++] = (byte) ((7 << 5) | 31);
        big[4 + p++] = 1;
        big[4 + p++] = (byte) 255;
        big[4 + p++] = 0;
        big[4 + p++] = 1;
        SpiceProto.putU32LE(big, 0, p);
        SpiceProto.putU32LE(big, 4, 0x4C5A2020);
        putU32BE(big, 8, 0x00010001);
        putU32BE(big, 12, 8);
        putU32BE(big, 16, wExt);
        putU32BE(big, 20, 1);
        putU32BE(big, 24, wExt * 4);
        putU32BE(big, 28, 1);
        int[] outExt = new int[wExt];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 2L, big, 0, wExt, 1, null, null, outExt, null);
        c.checkEq("LZ RGB ext offset 8193", 0xFFCCBBAA, outExt[8193]);

        // LZ_RGB16 big-endian
        byte[] lz16 = new byte[4 + 28 + 5];
        SpiceProto.putU32LE(lz16, 0, 33);
        SpiceProto.putU32LE(lz16, 4, 0x4C5A2020);
        putU32BE(lz16, 8, 0x00010001);
        putU32BE(lz16, 12, 6); // RGB16
        putU32BE(lz16, 16, 2);
        putU32BE(lz16, 20, 1);
        putU32BE(lz16, 24, 4);
        putU32BE(lz16, 28, 1);
        lz16[32] = 1;
        lz16[33] = 0x7C; lz16[34] = 0x00;
        lz16[35] = 0x00; lz16[36] = 0x1F;
        int[] out2 = new int[2];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 3L, lz16, 0, 2, 1, null, null, out2, null);
        c.checkEq("LZ RGB16 BE red", 0xFFFF0000, out2[0]);
        c.checkEq("LZ RGB16 BE blue", 0xFF0000FF, out2[1]);

        // LZ_RGBA with alpha stream
        byte[] rgba = new byte[4 + 28 + 7 + 3];
        SpiceProto.putU32LE(rgba, 0, 38);
        SpiceProto.putU32LE(rgba, 4, 0x4C5A2020);
        putU32BE(rgba, 8, 0x00010001);
        putU32BE(rgba, 12, 9);
        putU32BE(rgba, 16, 2);
        putU32BE(rgba, 20, 1);
        putU32BE(rgba, 24, 8);
        putU32BE(rgba, 28, 1);
        rgba[32] = 1;
        rgba[33] = 0x10; rgba[34] = 0x20; rgba[35] = 0x30;
        rgba[36] = 0x40; rgba[37] = 0x50; rgba[38] = 0x60;
        rgba[39] = 1;
        rgba[40] = 0x40; rgba[41] = (byte) 0x80;
        boolean[] hasA = new boolean[1];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 4L, rgba, 0, 2, 1, null, null, out2, hasA);
        c.checkEq("LZ RGBA px0", 0x40302010, out2[0]);
        c.checkEq("LZ RGBA px1", 0x80605040, out2[1]);
        c.check("LZ RGBA hasAlpha", hasA[0]);

        // GLZ cross-image ref + RGBA->RGB32 alpha=0xFF + >256 dict entries + win_head_dist eviction
        GlzDict dict = new GlzDict(1024 * 1024);
        byte[] glz1 = new byte[4 + 33 + 6];
        SpiceProto.putU32LE(glz1, 0, 39);
        SpiceProto.putU32LE(glz1, 4, 0x4C5A2020);
        putU32BE(glz1, 8, 0x00010001);
        glz1[12] = (byte) ((1 << 4) | 9);
        putU32BE(glz1, 13, 1); putU32BE(glz1, 17, 1); putU32BE(glz1, 21, 4);
        glz1[32] = 1; // id=1
        glz1[37] = 0; glz1[38] = 0x11; glz1[39] = 0x22; glz1[40] = 0x33;
        glz1[41] = 0; glz1[42] = 0x40;
        int[] out1 = new int[1];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 1L, glz1, 0, 1, 1, dict, null, out1, null);
        c.checkEq("GLZ RGBA id=1", 0x40332211, out1[0]);

        byte[] glz2 = new byte[4 + 33 + 3];
        SpiceProto.putU32LE(glz2, 0, 36);
        SpiceProto.putU32LE(glz2, 4, 0x4C5A2020);
        putU32BE(glz2, 8, 0x00010001);
        glz2[12] = (byte) ((1 << 4) | 8);
        putU32BE(glz2, 13, 1); putU32BE(glz2, 17, 1); putU32BE(glz2, 21, 4);
        glz2[32] = 2; // id=2
        glz2[36] = 1; // win_head_dist = 1
        glz2[37] = (byte) (1 << 5);
        glz2[38] = 0;
        glz2[39] = 1; // image_dist=1 -> id=1
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 2L, glz2, 0, 1, 1, dict, null, out1, null);
        c.checkEq("GLZ cross-ref forces alpha=0xFF", 0xFF332211, out1[0]);

        // ZLIB_GLZ_RGB real Deflater round-trip
        byte[] rawGlz1 = Arrays.copyOfRange(glz1, 4, glz1.length);
        Deflater def = new Deflater();
        def.setInput(rawGlz1);
        def.finish();
        byte[] comp = new byte[256];
        int compLen = def.deflate(comp);
        def.end();
        byte[] zglz = new byte[8 + compLen];
        SpiceProto.putU32LE(zglz, 0, rawGlz1.length);
        SpiceProto.putU32LE(zglz, 4, compLen);
        System.arraycopy(comp, 0, zglz, 8, compLen);
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB, 1L, zglz, 0, 1, 1, dict, null, out1, null);
        c.checkEq("ZLIB_GLZ_RGB round-trip", 0x40332211, out1[0]);

        // ZLIB_GLZ_RGB rejects oversized declared glz_size
        byte[] zov = new byte[16];
        SpiceProto.putU32LE(zov, 0, 8192);
        SpiceProto.putU32LE(zov, 4, 2);
        boolean threwZ = false;
        try {
            LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB, 9L, zov, 0, 1, 1, dict, null, out1, null);
        } catch (CodecException e) {
            threwZ = (e.code == CodecException.INVALID_FORMAT);
        }
        c.check("ZLIB_GLZ_RGB zip-bomb rejected", threwZ);

        // GLZ dict > 256 entries
        byte[] g1 = new byte[4 + 33 + 4];
        SpiceProto.putU32LE(g1, 0, 37);
        SpiceProto.putU32LE(g1, 4, 0x4C5A2020);
        putU32BE(g1, 8, 0x00010001);
        g1[12] = (byte) ((1 << 4) | 8);
        putU32BE(g1, 13, 1); putU32BE(g1, 17, 1); putU32BE(g1, 21, 4);
        g1[37] = 0; g1[38] = 1; g1[39] = 2; g1[40] = 3;
        for (int gid = 1; gid <= 260; gid++) {
            g1[31] = (byte) ((gid >>> 8) & 0xFF);
            g1[32] = (byte) (gid & 0xFF);
            putU32BE(g1, 33, gid - 1);
            LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, gid, g1, 0, 1, 1, dict, null, out1, null);
        }
        c.check("GLZ dict holds >256 entries", dict.find(1L) != null && dict.find(260L) != null);

        // win_head_dist eviction (glz_id is 64-bit BE at bytes 25..32 -> low 32 bits at 29)
        byte[] gEv = Arrays.copyOf(g1, g1.length);
        putU32BE(gEv, 25, 0);
        putU32BE(gEv, 29, 300); // glz_id=300
        putU32BE(gEv, 33, 5);   // keep >= 295
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 300L, gEv, 0, 1, 1, dict, null, out1, null);
        c.check("GLZ win_head_dist evicts old", dict.find(1L) == null && dict.find(300L) != null);

        // LZ alpha requires 28-byte header and matching top_down
        byte[] badAlpha = { 3, 0x10, 0x20, 0x30, 0x40 };
        boolean threwA = false;
        try {
            LzDecoder.decodeLzAlpha(badAlpha, 0, badAlpha.length, 2, 2, true, out);
        } catch (CodecException e) {
            threwA = true;
        }
        c.check("LZ alpha rejects missing header", threwA);

        byte[] okAlpha = new byte[28 + 5];
        SpiceProto.putU32LE(okAlpha, 0, 0x4C5A2020);
        putU32BE(okAlpha, 4, 0x00010001);
        putU32BE(okAlpha, 8, 10);
        putU32BE(okAlpha, 12, 2);
        putU32BE(okAlpha, 16, 2);
        putU32BE(okAlpha, 20, 8);
        putU32BE(okAlpha, 24, 1);
        System.arraycopy(badAlpha, 0, okAlpha, 28, 5);
        LzDecoder.decodeLzAlpha(okAlpha, 0, okAlpha.length, 2, 2, true, out);
        c.checkEq("LZ alpha byte 0", 0x10, (out[0] >>> 24) & 0xFF);
        c.checkEq("LZ alpha byte 3", 0x40, (out[3] >>> 24) & 0xFF);
    }

    private static byte[] buildGlzBlob(int lzType, boolean topDown, int w, int h, int stride,
                                       long glzId, long winHeadDist, byte[] stream) {
        int blobLen = 33 + stream.length;
        byte[] msg = new byte[4 + blobLen];
        SpiceProto.putU32LE(msg, 0, blobLen);
        SpiceProto.putU32LE(msg, 4, 0x4C5A2020);
        putU32BE(msg, 8, 0x00010001);
        msg[12] = (byte) ((topDown ? (1 << 4) : 0) | (lzType & 0x0F));
        putU32BE(msg, 13, w);
        putU32BE(msg, 17, h);
        putU32BE(msg, 21, stride);
        putU32BE(msg, 25, (int) (glzId >>> 32));
        putU32BE(msg, 29, (int) glzId);
        putU32BE(msg, 33, (int) winHeadDist);
        System.arraycopy(stream, 0, msg, 37, stream.length);
        return msg;
    }

    private static void testGlzRgbaLongOfsAndPltMask(Checker c) throws Exception {
        // 1. Real QEMU wire vector: 2x20 GLZ_RGB LZ_TYPE_RGBA (glzId=0 ref + exact captured 61B glzId=2)
        GlzDict dict = new GlzDict(4 * 1024 * 1024);
        int px40 = 2 * 20;
        byte[] refStream = new byte[32 * 4 + 24 + 32 + 10];
        int rp = 0;
        refStream[rp++] = 31; // 32 literals
        for (int i = 0; i < 32; i++) {
            refStream[rp++] = (byte) (0x10 + i);
            refStream[rp++] = (byte) (0x20 + i);
            refStream[rp++] = (byte) (0x30 + i);
        }
        refStream[rp++] = 7; // 8 literals
        for (int i = 32; i < 40; i++) {
            refStream[rp++] = (byte) (0x10 + i);
            refStream[rp++] = (byte) (0x20 + i);
            refStream[rp++] = (byte) (0x30 + i);
        }
        // Alpha for glzId=0: 40 x 0xFF (32 + 8)
        refStream[rp++] = 31;
        for (int i = 0; i < 32; i++) refStream[rp++] = (byte) 0xFF;
        refStream[rp++] = 7;
        for (int i = 0; i < 8; i++) refStream[rp++] = (byte) 0xFF;
        byte[] refBlob = buildGlzBlob(9, false, 2, 20, 8, 0L, 0L, Arrays.copyOf(refStream, rp));
        int[] out40 = new int[px40];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 0L, refBlob, 0, 2, 20, dict, null, out40, null);

        byte[] realQemuBlob2 = new byte[] {
            61, 0, 0, 0,
            0x20, 0x20, 0x5a, 0x4c, 0x00, 0x01, 0x00, 0x01, 0x09,
            0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x14, 0x00, 0x00, 0x00, 0x08,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
            0x00, 0x00, 0x00, 0x02,
            0x01, 0x32, 0x38, 0x3f, 0x31, 0x37, 0x3f,
            (byte) 0xe2, 0x1d, 0x00, 0x02,
            0x01, 0x22, 0x2a, 0x33, 0x24, 0x2c, 0x36,
            0x01, (byte) 0xff, (byte) 0xff, (byte) 0xe0, 0x1b, 0x00, 0x00, 0x01, (byte) 0xff, (byte) 0xff
        };
        int[] outQemu = new int[px40];
        boolean[] hasA = new boolean[1];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 2L, realQemuBlob2, 0, 2, 20, dict, null, outQemu, hasA);
        // topDown=false flips 2x20 rows, so wire row 0 -> out rows 38..39, wire row 19 -> out rows 0..1
        c.check("QEMU GLZ RGBA hasAlpha", hasA[0]);
        c.checkEq("QEMU GLZ RGBA wire-px0 flipped", 0xFF3F3832, outQemu[38]);
        c.checkEq("QEMU GLZ RGBA wire-px1 flipped", 0xFF3F3731, outQemu[39]);
        c.checkEq("QEMU GLZ RGBA wire-px2 ref match flipped", 0xFF322212, outQemu[36]);
        c.checkEq("QEMU GLZ RGBA wire-px38 flipped", 0xFF332A22, outQemu[0]);
        c.checkEq("QEMU GLZ RGBA wire-px39 flipped", 0xFF362C24, outQemu[1]);

        // 2. GLZ RGBA cross-image alpha match + RGB32 cross-ref still forcing alpha=0xFF
        GlzDict dict2 = new GlzDict(4 * 1024 * 1024);
        byte[] a1 = buildGlzBlob(9, true, 4, 1, 16, 1L, 0L, new byte[] {
            3, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12,
            3, 0x11, 0x22, 0x33, 0x44
        });
        int[] out4 = new int[4];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 1L, a1, 0, 4, 1, dict2, null, out4, null);
        byte[] a2 = buildGlzBlob(9, true, 4, 1, 16, 2L, 1L, new byte[] {
            3, 0x10, 0x20, 0x30, 0x11, 0x21, 0x31, 0x12, 0x22, 0x32, 0x13, 0x23, 0x33,
            0x40, 0x00, 0x01 // GLZ alpha match: len=2+2=4, pf=0, pixelOfs=0, imageDist=1
        });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 2L, a2, 0, 4, 1, dict2, null, out4, hasA);
        c.checkEq("GLZ RGBA x-ref alpha px0", 0x11302010, out4[0]);
        c.checkEq("GLZ RGBA x-ref alpha px3", 0x44332313, out4[3]);
        byte[] rgbRef = buildGlzBlob(8, true, 4, 1, 16, 3L, 1L, new byte[] {
            (byte) 0x80, 0x00, 0x01 // len=4, pf=0, pixelOfs=0, imageDist=1
        });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 3L, rgbRef, 0, 4, 1, dict2, null, out4, hasA);
        c.checkEq("GLZ RGB32 x-ref forces alpha FF px0", 0xFF302010, out4[0]);
        c.checkEq("GLZ RGB32 x-ref forces alpha FF px3", 0xFF332313, out4[3]);

        // 3. GLZ pixelFlag=1, longPix=1, imageFlag=1 (pixelOfs=157023, imageDist=1)
        //    and pixelFlag=1, longPix=0, imageFlag=1 (pixelOfs=26607, imageDist=1)
        //    and pixelFlag=1, longPix=1, imageFlag=2 (pixelOfs=157023, imageDist=260)
        int bigW = 158000;
        int[] bigArr = new int[bigW];
        bigArr[26607] = 0xFF112233;
        bigArr[26608] = 0xFF445566;
        bigArr[26609] = 0xFF778899;
        bigArr[157023] = 0xFFAA5533;
        bigArr[157024] = 0xFFBB6644;
        bigArr[157025] = 0xFFCC7755;
        GlzDict bigDict = new GlzDict(4 * 1024 * 1024);
        bigDict.put(1L, bigArr, bigW, 1);

        int[] out3 = new int[3];
        byte[] gLong1 = buildGlzBlob(8, true, 3, 1, 12, 2L, 1L, new byte[] {
            0x7F, 0x55, 0x66, 0x01, 0x01
        });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 2L, gLong1, 0, 3, 1, bigDict, null, out3, null);
        c.checkEq("GLZ pf1 lp1 if1 px0", 0xFFAA5533, out3[0]);
        c.checkEq("GLZ pf1 lp1 if1 px2", 0xFFCC7755, out3[2]);

        byte[] gShort1 = buildGlzBlob(8, true, 3, 1, 12, 3L, 2L, new byte[] {
            0x7F, 0x7E, 0x46, 0x02
        });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 3L, gShort1, 0, 3, 1, bigDict, null, out3, null);
        c.checkEq("GLZ pf1 lp0 if1 px0", 0xFF112233, out3[0]);
        c.checkEq("GLZ pf1 lp0 if1 px2", 0xFF778899, out3[2]);

        for (int id = 4; id <= 260; id++) {
            bigDict.put(id, new int[] { 0xFF000000 | id }, 1, 1);
        }
        byte[] gLong2 = buildGlzBlob(8, true, 3, 1, 12, 261L, 260L, new byte[] {
            0x7F, 0x55, (byte) 0xA6, 0x04, 0x01, 0x01
        });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 261L, gLong2, 0, 3, 1, bigDict, null, out3, null);
        c.checkEq("GLZ pf1 lp1 if2 px0", 0xFFAA5533, out3[0]);
        c.checkEq("GLZ pf1 lp1 if2 px2", 0xFFCC7755, out3[2]);

        // 4. GLZ pixelFlag=1, longPix=1, imageFlag=0 (intra-image pixelOfs=135000)
        int intraW = 135005;
        byte[] intraStream = new byte[10 + (135001 - 4) + 4];
        int ip = 0;
        intraStream[ip++] = 0; intraStream[ip++] = 0x33; intraStream[ip++] = 0x55; intraStream[ip++] = (byte) 0xAA;
        intraStream[ip++] = (byte) 0xE0; // matchLen=7
        int remLit = 135001 - 1 - 7;
        while (remLit >= 255) {
            intraStream[ip++] = (byte) 255;
            remLit -= 255;
        }
        intraStream[ip++] = (byte) remLit;
        intraStream[ip++] = 0x00; // code1: pixelOfs[4..11] = 0
        intraStream[ip++] = 0x00; // code2: imageFlag=0, imageDist=0 (intra-image ofs=1)
        // pixelOfs=135000 (0x20F58), matchLen=4 -> ctrl=0x98, code1=0xF5, code2=0x20, byte3=0x01
        intraStream[ip++] = (byte) 0x98;
        intraStream[ip++] = (byte) 0xF5;
        intraStream[ip++] = 0x20;
        intraStream[ip++] = 0x01;
        byte[] intraBlob = buildGlzBlob(8, true, intraW, 1, intraW * 4, 1L, 0L, Arrays.copyOf(intraStream, ip));
        int[] intraOut = new int[intraW];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 1L, intraBlob, 0, intraW, 1, null, null, intraOut, null);
        c.checkEq("GLZ pf1 lp1 if0 intra px135001", 0xFFAA5533, intraOut[135001]);
        c.checkEq("GLZ pf1 lp1 if0 intra px135004", 0xFFAA5533, intraOut[135004]);

        // 5. Plain LZ_RGB LZ_TYPE_RGBA uses plain LZ ONE_BYTE alpha match
        byte[] plainRgba = new byte[4 + 28 + 13 + 4];
        SpiceProto.putU32LE(plainRgba, 0, 28 + 13 + 4);
        SpiceProto.putU32LE(plainRgba, 4, 0x4C5A2020);
        putU32BE(plainRgba, 8, 0x00010001);
        putU32BE(plainRgba, 12, 9);
        putU32BE(plainRgba, 16, 4);
        putU32BE(plainRgba, 20, 1);
        putU32BE(plainRgba, 24, 16);
        putU32BE(plainRgba, 28, 1);
        plainRgba[32] = 3;
        for (int i = 0; i < 4; i++) {
            plainRgba[33 + i * 3] = (byte) (0x10 + i);
            plainRgba[34 + i * 3] = (byte) (0x20 + i);
            plainRgba[35 + i * 3] = (byte) (0x30 + i);
        }
        plainRgba[45] = 0x00;
        plainRgba[46] = 0x5A;
        plainRgba[47] = 0x20;
        plainRgba[48] = 0x00;
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 1L, plainRgba, 0, 4, 1, null, null, out4, hasA);
        c.check("LZ RGBA plain alpha hasAlpha", hasA[0]);
        c.checkEq("LZ RGBA plain alpha px0", 0x5A302010, out4[0]);
        c.checkEq("LZ RGBA plain alpha px3", 0x5A332313, out4[3]);

        // 6. LZ_PLT PLT1_BE and PLT1_LE with palOff == 0 fallback to black/white
        int[] out2 = new int[2];
        byte[] plt1 = new byte[9 + 28 + 2];
        plt1[0] = 0;
        SpiceProto.putU32LE(plt1, 1, 30);
        SpiceProto.putU32LE(plt1, 5, 0);
        SpiceProto.putU32LE(plt1, 9, 0x4C5A2020);
        putU32BE(plt1, 13, 0x00010001);
        putU32BE(plt1, 17, 2); // PLT1_BE
        putU32BE(plt1, 21, 2);
        putU32BE(plt1, 25, 1);
        putU32BE(plt1, 29, 1);
        putU32BE(plt1, 33, 1);
        plt1[37] = 0;
        plt1[38] = (byte) 0x80;
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_PLT, 1L, plt1, 0, 2, 1, null, null, out2, null);
        c.checkEq("LZ_PLT1_BE no-pal px0", 0xFFFFFFFF, out2[0]);
        c.checkEq("LZ_PLT1_BE no-pal px1", 0xFF000000, out2[1]);
        putU32BE(plt1, 17, 1); // PLT1_LE
        plt1[38] = 0x02;
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_PLT, 2L, plt1, 0, 2, 1, null, null, out2, null);
        c.checkEq("LZ_PLT1_LE no-pal px0", 0xFF000000, out2[0]);
        c.checkEq("LZ_PLT1_LE no-pal px1", 0xFFFFFFFF, out2[1]);

        // 7. GlzDict evictOlderThan before put + DisplayBudget 1.5x headroom
        GlzDict tiny = new GlzDict(8);
        int[] one = new int[1];
        byte[] g1 = buildGlzBlob(8, true, 1, 1, 4, 1L, 0L, new byte[] { 0, 1, 2, 3 });
        byte[] g2 = buildGlzBlob(8, true, 1, 1, 4, 2L, 1L, new byte[] { 0, 4, 5, 6 });
        byte[] g3 = buildGlzBlob(8, true, 1, 1, 4, 3L, 1L, new byte[] { 0, 7, 8, 9 });
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 1L, g1, 0, 1, 1, tiny, null, one, null);
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 2L, g2, 0, 1, 1, tiny, null, one, null);
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_GLZ_RGB, 3L, g3, 0, 1, 1, tiny, null, one, null);
        c.check("GlzDict evict-before-put keeps 2 & 3", tiny.find(1L) == null && tiny.find(2L) != null && tiny.find(3L) != null);

        for (int heap : new int[] { 32, 96, 256 }) {
            DisplayBudget b = DisplayBudget.forHeapMb(heap);
            c.check("DisplayBudget 1.5x headroom heap=" + heap,
                    b.glzDictBytes >= b.glzWindowPixels * 4L * 3L / 2L);
        }

        // 8. SpiceProto.imageTypeName
        c.checkEq("imageTypeName GLZ_RGB", "GLZ_RGB", SpiceProto.imageTypeName(SpiceProto.IMAGE_TYPE_GLZ_RGB));
        c.checkEq("imageTypeName LZ_RGB", "LZ_RGB", SpiceProto.imageTypeName(SpiceProto.IMAGE_TYPE_LZ_RGB));
        c.checkEq("imageTypeName LZ_PLT", "LZ_PLT", SpiceProto.imageTypeName(SpiceProto.IMAGE_TYPE_LZ_PLT));
        c.checkEq("imageTypeName ZLIB_GLZ_RGB", "ZLIB_GLZ_RGB", SpiceProto.imageTypeName(SpiceProto.IMAGE_TYPE_ZLIB_GLZ_RGB));
        c.checkEq("imageTypeName unknown", "IMG(250)", SpiceProto.imageTypeName(250));
    }

    private static void testLz4MultiBlock(Checker c) throws Exception {
        byte[] lz4Multi16 = {
            0, SpiceProto.BITMAP_FMT_16BIT,
            0, 0, 0, 9,
            (byte) 0x80,
            0x00, 0x7C, (byte) 0xE0, 0x03, 0x1F, 0x00, (byte) 0xFF, 0x7F,
            0, 0, 0, 4,
            0x04, 0x08, 0x00, 0x00,
        };
        int[] out8 = new int[8];
        LzDecoder.decodeLz4(lz4Multi16, 0, lz4Multi16.length, 4, 2, out8, null);
        c.checkEq("LZ4 multi16 red", 0xFFFF0000, out8[0]);
        c.checkEq("LZ4 multi16 green", 0xFF00FF00, out8[1]);
        c.checkEq("LZ4 multi16 blue", 0xFF0000FF, out8[2]);
        c.checkEq("LZ4 multi16 white", 0xFFFFFFFF, out8[3]);
        c.checkEq("LZ4 multi16 cross-blk", 0xFFFF0000, out8[4]);

        byte[] lz4_24 = { 1, SpiceProto.BITMAP_FMT_24BIT, 0, 0, 0, 7, 0x60, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66 };
        int[] out2 = new int[2];
        LzDecoder.decodeLz4(lz4_24, 0, lz4_24.length, 2, 1, out2, null);
        c.checkEq("LZ4 24BIT px0", 0xFF332211, out2[0]);
        c.checkEq("LZ4 24BIT px1", 0xFF665544, out2[1]);

        byte[] lz4Rgba = {
            1, SpiceProto.BITMAP_FMT_RGBA,
            0, 0, 0, 9,
            (byte) 0x80, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, (byte) 0x80,
        };
        boolean[] hasA = new boolean[1];
        LzDecoder.decodeLz4(lz4Rgba, 0, lz4Rgba.length, 2, 1, out2, hasA);
        c.checkEq("LZ4 RGBA px0", 0x40302010, out2[0]);
        c.check("LZ4 RGBA hasAlpha", hasA[0]);

        boolean threwFmt = false;
        try {
            LzDecoder.decodeLz4(new byte[] { 1, SpiceProto.BITMAP_FMT_8BIT, 0, 0, 0, 1, 0 }, 0, 7, 1, 1, out2, null);
        } catch (CodecException e) {
            threwFmt = (e.code == CodecException.UNSUPPORTED);
        }
        c.check("LZ4 unsupported fmt rejected", threwFmt);
    }

    private static void testQuicRoundTripAllFormats(Checker c) throws Exception {
        // 1. GRAY 6x4 with RLE
        int[] gray = new int[6 * 4];
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 6; x++) {
                int g = (x >= 1 && x <= 4 && y >= 1 && y <= 2) ? 0x42 : ((y * 17 + x * 9) & 0xFF);
                gray[y * 6 + x] = 0xFF000000 | (g << 16) | (g << 8) | g;
            }
        }
        byte[] blob = QuicTestEncoder.encode(1, 6, 4, gray);
        int[] dst = new int[gray.length];
        QuicDecoder.decode(blob, 0, blob.length, 6, 4, dst, null);
        c.check("QUIC GRAY round-trip", Arrays.equals(gray, dst));

        // 2. RGB16 5x3
        int[] rgb16 = new int[5 * 3];
        for (int y = 0; y < 3; y++) {
            for (int x = 0; x < 5; x++) {
                int r5 = (x * 7 + y * 3) & 0x1F;
                int g5 = (x * 5 + y * 11) & 0x1F;
                int b5 = (x * 3 + y * 13) & 0x1F;
                int r = (r5 << 3) | (r5 >>> 2);
                int g = (g5 << 3) | (g5 >>> 2);
                int b = (b5 << 3) | (b5 >>> 2);
                rgb16[y * 5 + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        blob = QuicTestEncoder.encode(2, 5, 3, rgb16);
        dst = new int[rgb16.length];
        QuicDecoder.decode(blob, 0, blob.length, 5, 3, dst, null);
        c.check("QUIC RGB16 round-trip", Arrays.equals(rgb16, dst));

        // 3. RGB24 & RGB32 4x3
        int[] rgb = new int[4 * 3];
        for (int y = 0; y < 3; y++) {
            for (int x = 0; x < 4; x++) {
                int b = (0x10 + x * 31) & 0xFF;
                int g = (0x80 - y * 29) & 0xFF;
                int r = (0x05 + x * 13 + y * 7) & 0xFF;
                rgb[y * 4 + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        blob = QuicTestEncoder.encode(3, 4, 3, rgb);
        dst = new int[rgb.length];
        QuicDecoder.decode(blob, 0, blob.length, 4, 3, dst, null);
        c.check("QUIC RGB24 round-trip", Arrays.equals(rgb, dst));
        blob = QuicTestEncoder.encode(4, 4, 3, rgb);
        QuicDecoder.decode(blob, 0, blob.length, 4, 3, dst, null);
        c.check("QUIC RGB32 round-trip", Arrays.equals(rgb, dst));

        // 4. RGBA 6x4 with RLE in both planes
        int[] rgba = new int[6 * 4];
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 6; x++) {
                boolean flat = (x >= 1 && x <= 4 && y >= 1 && y <= 2);
                int b = flat ? 0x33 : ((0x20 + x * 19 + y * 5) & 0xFF);
                int g = flat ? 0x77 : ((0x50 + x * 7 + y * 23) & 0xFF);
                int r = flat ? 0xBB : ((0xE0 - x * 11) & 0xFF);
                int a = flat ? 0x99 : ((0x40 + x * 21 + y * 13) & 0xFF);
                rgba[y * 6 + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        boolean[] hasA = new boolean[1];
        blob = QuicTestEncoder.encode(5, 6, 4, rgba);
        dst = new int[rgba.length];
        QuicDecoder.decode(blob, 0, blob.length, 6, 4, dst, hasA);
        c.check("QUIC RGBA round-trip", Arrays.equals(rgba, dst) && hasA[0]);

        // 5. Wide GRAY 2100x2 crossing wmileft=2048 segment boundary
        int[] wide = new int[2100 * 2];
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2100; x++) {
                int g = (x >= 2050 && x < 2090) ? 0x7A : ((x * 37 + y * 53) & 0xFF);
                wide[y * 2100 + x] = 0xFF000000 | (g << 16) | (g << 8) | g;
            }
        }
        blob = QuicTestEncoder.encode(1, 2100, 2, wide);
        dst = new int[wide.length];
        QuicDecoder.decode(blob, 0, blob.length, 2100, 2, dst, null);
        c.check("QUIC wide 2100x2 round-trip", Arrays.equals(wide, dst));

        // Bad magic rejected
        boolean bad = false;
        try {
            QuicDecoder.decode(new byte[24], 0, 24, 2, 1, new int[2], null);
        } catch (CodecException e) {
            bad = (e.code == CodecException.INVALID_FORMAT);
        }
        c.check("QUIC bad magic rejected", bad);
    }

    private static void testDisplaySurfaceLifecycleAndKeptPixels(Checker c) throws Exception {
        DisplayState st = new DisplayState(new DisplayBudget(1024 * 1024, 1024 * 1024, 1024 * 1024, 256 * 1024, false));

        // Oversized rejected
        byte[] scBad = new byte[20];
        SpiceProto.putU32LE(scBad, 4, 2048);
        SpiceProto.putU32LE(scBad, 8, 2048);
        SpiceProto.putU32LE(scBad, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(scBad, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        boolean ov = false;
        try {
            send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, scBad);
        } catch (CodecException e) {
            ov = (e.code == CodecException.OVERFLOW);
        }
        c.check("Display oversized surface rejected", ov && st.primarySurface() == null);

        // Create 8x6 primary surface
        byte[] scOk = new byte[20];
        SpiceProto.putU32LE(scOk, 4, 8);
        SpiceProto.putU32LE(scOk, 8, 6);
        SpiceProto.putU32LE(scOk, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(scOk, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, scOk);
        c.checkEq("primary generation 1", 1, st.primaryGeneration());

        // Solid DRAW_FILL
        byte[] fill = new byte[41];
        putRect(fill, 4, 1, 2, 4, 6);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(fill, 22, 0x00112233);
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
        c.checkEq("DRAW_FILL pixel", 0xFF112233, st.primarySurface().pixels[2 * 8 + 3]);

        // Destroy primary -> keeps pixels; recreate same size -> restores kept pixels!
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_DESTROY, new byte[4]);
        c.check("primary null after destroy", st.primarySurface() == null);
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, scOk);
        c.check("keptPixels restored on same-size recreate", st.isPrimaryKept() && st.primaryKeeps() == 1);
        c.checkEq("keptPixels pixel intact", 0xFF112233, st.primarySurface().pixels[2 * 8 + 3]);
        c.check("not primaryBlank when kept", !st.isPrimaryBlank());

        // Recreate DIFFERENT size -> new black surface -> primaryBlank is true until draw or MARK
        byte[] scDiff = Arrays.copyOf(scOk, scOk.length);
        SpiceProto.putU32LE(scDiff, 4, 10);
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, scDiff);
        c.check("primaryBlank true after size change", st.isPrimaryBlank());
        send(st, SpiceProto.MSG_DISPLAY_MARK, new byte[0]);
        c.check("primaryBlank false after MARK", !st.isPrimaryBlank());

        st.destroy();
    }

    private static void testDisplayDrawOpsClipMaskAndCache(Checker c) throws Exception {
        DisplayState st = new DisplayState(new DisplayBudget(4 * 1024 * 1024, 4 * 1024 * 1024, 4 * 1024 * 1024, 1024 * 1024, false));

        // 24 surfaces (> 16)
        for (int sid = 0; sid < 24; sid++) {
            byte[] sc = new byte[20];
            SpiceProto.putU32LE(sc, 0, sid);
            SpiceProto.putU32LE(sc, 4, 8);
            SpiceProto.putU32LE(sc, 8, 8);
            SpiceProto.putU32LE(sc, 12, sid == 1 ? SpiceProto.SURFACE_FMT_32_ARGB : SpiceProto.SURFACE_FMT_32_xRGB);
            SpiceProto.putU32LE(sc, 16, sid == 0 ? SpiceProto.SURFACE_FLAG_PRIMARY : 0);
            send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        }
        c.check("24 surfaces created", st.findSurface(23) != null);
        DisplayState.Surface prim = st.primarySurface();

        // MSG_LIST: DRAW_FILL + MARK
        byte[] fill = new byte[41];
        putRect(fill, 4, 0, 0, 2, 4);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(fill, 22, 0x00102030);
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
        byte[] list = new byte[2 + 8 + (6 + fill.length) + 6];
        SpiceProto.putU16LE(list, 0, 2);
        SpiceProto.putU32LE(list, 2, 10);
        SpiceProto.putU32LE(list, 6, 10 + 6 + fill.length);
        SpiceProto.putU16LE(list, 10, SpiceProto.MSG_DISPLAY_DRAW_FILL);
        SpiceProto.putU32LE(list, 12, fill.length);
        System.arraycopy(fill, 0, list, 16, fill.length);
        SpiceProto.putU16LE(list, 16 + fill.length, SpiceProto.MSG_DISPLAY_MARK);
        send(st, SpiceProto.MSG_LIST, list);
        c.check("MSG_LIST marked", st.isMarked() && prim.pixels[0] == 0xFF102030);

        // DRAW_OPAQUE with INVERS_BRUSH + XOR
        byte[] opq = new byte[62 + 18 + 18 + 8];
        putRect(opq, 4, 0, 0, 1, 2);
        opq[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(opq, 21, 62);
        putRect(opq, 25, 0, 0, 1, 2);
        opq[41] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(opq, 42, 0x0000FFFF);
        SpiceProto.putU16LE(opq, 46, SpiceProto.ROPD_OP_XOR | SpiceProto.ROPD_INVERS_BRUSH);
        SpiceProto.putU64LE(opq, 62, 100L);
        opq[70] = SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(opq, 72, 2);
        SpiceProto.putU32LE(opq, 76, 1);
        opq[80] = SpiceProto.BITMAP_FMT_32BIT;
        opq[81] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(opq, 82, 2); SpiceProto.putU32LE(opq, 86, 1); SpiceProto.putU32LE(opq, 90, 8);
        SpiceProto.putU32LE(opq, 98, 0x000F0F0F);
        SpiceProto.putU32LE(opq, 102, 0x00FFFFFF);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_OPAQUE, opq);
        c.checkEq("DRAW_OPAQUE px0", 0xFFF00F0F, prim.pixels[0]);
        c.checkEq("DRAW_OPAQUE px1", 0xFF00FFFF, prim.pixels[1]);

        // DRAW_TRANSPARENT colorkey
        byte[] tr = new byte[21 + 28 + 18 + 18 + 8];
        putRect(tr, 4, 0, 0, 1, 2);
        tr[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(tr, 21, 49);
        putRect(tr, 25, 0, 0, 1, 2);
        SpiceProto.putU32LE(tr, 45, 0x00FF00FF);
        tr[49 + 8] = SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(tr, 59, 2); SpiceProto.putU32LE(tr, 63, 1);
        tr[67] = SpiceProto.BITMAP_FMT_32BIT; tr[68] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(tr, 69, 2); SpiceProto.putU32LE(tr, 73, 1); SpiceProto.putU32LE(tr, 77, 8);
        SpiceProto.putU32LE(tr, 85, 0x00FF00FF);
        SpiceProto.putU32LE(tr, 89, 0x00ABCDEF);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_TRANSPARENT, tr);
        c.checkEq("DRAW_TRANSPARENT keeps colorkey dst", 0xFFF00F0F, prim.pixels[0]);
        c.checkEq("DRAW_TRANSPARENT copies opaque", 0xFFABCDEF, prim.pixels[1]);

        // DRAW_ALPHA_BLEND with SRC_SURFACE_HAS_ALPHA=0 ignores A=0
        st.findSurface(1).pixels[0] = 0x00604020;
        byte[] ab = new byte[43 + 22];
        putRect(ab, 4, 4, 0, 5, 1);
        ab[20] = SpiceProto.CLIP_NONE;
        ab[21] = 0; // SRC_SURFACE_HAS_ALPHA=0
        ab[22] = (byte) 255;
        SpiceProto.putU32LE(ab, 23, 43);
        putRect(ab, 27, 0, 0, 1, 1);
        ab[43 + 8] = SpiceProto.IMAGE_TYPE_SURFACE;
        SpiceProto.putU32LE(ab, 43 + 18, 1);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_ALPHA_BLEND, ab);
        c.checkEq("DRAW_ALPHA_BLEND ignores alpha when flag=0", 0xFF604020, prim.pixels[4 * 8]);

        // DRAW_WHITENESS with INVERS QMask
        byte[] wm = new byte[34 + 18 + 18 + 1];
        putRect(wm, 4, 6, 0, 7, 2);
        wm[20] = SpiceProto.CLIP_NONE;
        wm[21] = SpiceProto.MASK_FLAG_INVERS;
        SpiceProto.putU32LE(wm, 30, 34);
        wm[34 + 8] = SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(wm, 44, 2); SpiceProto.putU32LE(wm, 48, 1);
        wm[52] = SpiceProto.BITMAP_FMT_1BIT_BE; wm[53] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(wm, 54, 2); SpiceProto.putU32LE(wm, 58, 1); SpiceProto.putU32LE(wm, 62, 1);
        wm[70] = 0x40;
        send(st, SpiceProto.MSG_DISPLAY_DRAW_WHITENESS, wm);
        c.checkEq("QMask INVERS allows bit0=0", 0xFFFFFFFF, prim.pixels[6 * 8]);
        c.checkEq("QMask INVERS blocks bit1=1", 0, prim.pixels[6 * 8 + 1]);

        // COPY_BITS with 2 overlapping clip rects (snapshot required)
        putRect(fill, 4, 0, 0, 1, 2); SpiceProto.putU32LE(fill, 22, 0x00AABBCC);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
        putRect(fill, 4, 1, 0, 2, 2); SpiceProto.putU32LE(fill, 22, 0x00112233);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
        byte[] cb2 = new byte[20 + 5 + 32 + 8];
        putRect(cb2, 4, 1, 0, 3, 2);
        cb2[20] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(cb2, 21, 2);
        putRect(cb2, 25, 1, 0, 2, 2);
        putRect(cb2, 41, 2, 0, 3, 2);
        SpiceProto.putI32LE(cb2, 57, 0);
        SpiceProto.putI32LE(cb2, 61, 0);
        send(st, SpiceProto.MSG_DISPLAY_COPY_BITS, cb2);
        c.checkEq("COPY_BITS multi-clip row1", 0xFFAABBCC, prim.pixels[1 * 8]);
        c.checkEq("COPY_BITS multi-clip row2", 0xFF112233, prim.pixels[2 * 8]);

        // Dynamic clip list > 256 (300 rects)
        byte[] bigClip = new byte[20 + 5 + 300 * 16 + 8];
        putRect(bigClip, 4, 0, 0, 1, 1);
        bigClip[20] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(bigClip, 21, 300);
        putRect(bigClip, 25, 0, 0, 1, 1);
        send(st, SpiceProto.MSG_DISPLAY_COPY_BITS, bigClip);
        c.check("300 clip rects accepted", true);

        // Cache put + FROM_CACHE + INVAL_LIST
        byte[] dcCache = new byte[57 + 18 + 18 + 4];
        putRect(dcCache, 4, 5, 5, 6, 6);
        dcCache[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcCache, 21, 57);
        putRect(dcCache, 25, 0, 0, 1, 1);
        SpiceProto.putU16LE(dcCache, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dcCache, 57, 42L);
        dcCache[65] = SpiceProto.IMAGE_TYPE_BITMAP;
        dcCache[66] = SpiceProto.IMAGE_FLAG_CACHE_ME;
        SpiceProto.putU32LE(dcCache, 67, 1); SpiceProto.putU32LE(dcCache, 71, 1);
        dcCache[75] = SpiceProto.BITMAP_FMT_32BIT; dcCache[76] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(dcCache, 77, 1); SpiceProto.putU32LE(dcCache, 81, 1); SpiceProto.putU32LE(dcCache, 85, 4);
        SpiceProto.putU32LE(dcCache, 93, 0x00778899);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcCache);
        c.checkEq("cache stored 1 item", 1, st.cacheCount());

        byte[] dcHit = new byte[57 + 18];
        putRect(dcHit, 4, 5, 6, 6, 7);
        dcHit[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcHit, 21, 57);
        putRect(dcHit, 25, 0, 0, 1, 1);
        SpiceProto.putU16LE(dcHit, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dcHit, 57, 42L);
        dcHit[65] = SpiceProto.IMAGE_TYPE_FROM_CACHE;
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcHit);
        c.checkEq("FROM_CACHE hit", 0xFF778899, prim.pixels[5 * 8 + 6]);
        c.checkEq("cache hits stat", 1L, st.stats.imgCacheHits);

        byte[] inval = new byte[2 + 9];
        SpiceProto.putU16LE(inval, 0, 1);
        inval[2] = 1; // pixmap
        SpiceProto.putU64LE(inval, 3, 42L);
        send(st, SpiceProto.MSG_DISPLAY_INVAL_LIST, inval);
        c.checkEq("INVAL_LIST removed item", 0, st.cacheCount());

        st.destroy();
    }

    private static void testDisplayMonitorsAndStreams(Checker c) throws Exception {
        DisplayState st = new DisplayState(new DisplayBudget(1024 * 1024, 1024 * 1024, 1024 * 1024, 256 * 1024, false));
        st.videoDecoder = new DisplayState.VideoDecoder() {
            @Override public int decode(int id, int codec, byte[] data, int off, int len, int w, int h, int[] out) {
                if (codec != SpiceProto.VIDEO_CODEC_H264 || len < 1) return DisplayState.VIDEO_ERR;
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        out[y * w + x] = 0xFF550000 | ((y + 1) << 8) | (x + 1);
                    }
                }
                return DisplayState.VIDEO_OK;
            }
            @Override public void destroyStream(int id) {}
            @Override public void destroyAllStreams() {}
        };

        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 4); SpiceProto.putU32LE(sc, 8, 4);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);

        // MONITORS_CONFIG with 2 heads (head 0 shown, head 1 off)
        byte[] mc = new byte[4 + 56];
        SpiceProto.putU16LE(mc, 0, 2);
        SpiceProto.putU16LE(mc, 2, 2);
        SpiceProto.putU32LE(mc, 4 + 8, 4);
        SpiceProto.putU32LE(mc, 4 + 12, 4);
        send(st, SpiceProto.MSG_DISPLAY_MONITORS_CONFIG, mc);
        c.checkEq("head 0 SHOWN", DisplayState.HeadState.SHOWN, st.headState(0));
        c.checkEq("head 1 OFF", DisplayState.HeadState.OFF, st.headState(1));

        // Bottom-up H.264 stream with inline clip [0,0,3,4)
        byte[] stc = new byte[71];
        SpiceProto.putU32LE(stc, 4, 9);
        stc[8] = 0; // bottom-up
        stc[9] = SpiceProto.VIDEO_CODEC_H264;
        SpiceProto.putU32LE(stc, 18, 4); SpiceProto.putU32LE(stc, 22, 4);
        SpiceProto.putU32LE(stc, 26, 4); SpiceProto.putU32LE(stc, 30, 4);
        putRect(stc, 34, 0, 0, 4, 4);
        stc[50] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(stc, 51, 1);
        putRect(stc, 55, 0, 0, 3, 4);
        send(st, SpiceProto.MSG_DISPLAY_STREAM_CREATE, stc);

        byte[] sdata = new byte[13];
        SpiceProto.putU32LE(sdata, 0, 9);
        SpiceProto.putU32LE(sdata, 8, 1);
        sdata[12] = 0x01;
        send(st, SpiceProto.MSG_DISPLAY_STREAM_DATA, sdata);
        c.checkEq("stream frames 1", 1L, st.stats.streamFrames);
        DisplayState.Surface prim = st.primarySurface();
        c.checkEq("bottom-up row 0 gets G=4", 4, (prim.pixels[0] >>> 8) & 0xFF);
        c.checkEq("bottom-up row 2 gets G=2", 2, (prim.pixels[2 * 4] >>> 8) & 0xFF);
        c.checkEq("row 3 outside clip", 0, prim.pixels[3 * 4]);

        // Empty payload counts as error
        byte[] sbad = new byte[12];
        SpiceProto.putU32LE(sbad, 0, 9);
        send(st, SpiceProto.MSG_DISPLAY_STREAM_DATA, sbad);
        c.checkEq("stream error counted", 1L, st.stats.streamErrorsByCodec[SpiceProto.VIDEO_CODEC_H264]);

        st.destroy();
    }

    private static void testFastBlitFillAndScratchReuse(Checker c) throws Exception {
        DisplayBudget budget = new DisplayBudget(
                16 * 1024 * 1024, 4 * 1024 * 1024, 4 * 1024 * 1024, 1024 * 1024, false);
        DisplayState st = new DisplayState(budget);

        // 16x16 primary surface
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 16);
        SpiceProto.putU32LE(sc, 8, 16);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        send(st, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        DisplayState.Surface prim = st.primarySurface();

        // Fast fill: PUT, BLACKNESS, WHITENESS
        byte[] fill = new byte[41];
        putRect(fill, 4, 0, 0, 16, 16);
        fill[20] = SpiceProto.CLIP_NONE;
        fill[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putU32LE(fill, 22, 0x00112233);
        SpiceProto.putU16LE(fill, 26, SpiceProto.ROPD_OP_PUT);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_FILL, fill);
        c.checkEq("fast fill PUT corner", 0xFF112233, prim.pixels[0]);
        c.checkEq("fast fill PUT end", 0xFF112233, prim.pixels[255]);

        byte[] ropOnly = new byte[34];
        putRect(ropOnly, 4, 1, 1, 3, 3);
        ropOnly[20] = SpiceProto.CLIP_NONE;
        send(st, SpiceProto.MSG_DISPLAY_DRAW_BLACKNESS, ropOnly);
        c.checkEq("fast fill BLACKNESS inside", 0xFF000000, prim.pixels[1 * 16 + 1]);
        c.checkEq("fast fill BLACKNESS outside", 0xFF112233, prim.pixels[0]);
        putRect(ropOnly, 4, 4, 4, 6, 6);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_WHITENESS, ropOnly);
        c.checkEq("fast fill WHITENESS inside", 0xFFFFFFFF, prim.pixels[4 * 16 + 4]);

        // 1:1 RGBA DRAW_COPY forces alpha 0xFF (fast RGBA loop)
        byte[] dcRgba = new byte[57 + 18 + 18 + 16];
        putRect(dcRgba, 4, 0, 0, 2, 2);
        dcRgba[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcRgba, 21, 57);
        putRect(dcRgba, 25, 0, 0, 2, 2);
        SpiceProto.putU16LE(dcRgba, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dcRgba, 57, 701L);
        dcRgba[65] = SpiceProto.IMAGE_TYPE_BITMAP;
        dcRgba[66] = SpiceProto.IMAGE_FLAG_CACHE_ME;
        SpiceProto.putU32LE(dcRgba, 67, 2);
        SpiceProto.putU32LE(dcRgba, 71, 2);
        dcRgba[75] = SpiceProto.BITMAP_FMT_RGBA;
        dcRgba[76] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(dcRgba, 77, 2);
        SpiceProto.putU32LE(dcRgba, 81, 2);
        SpiceProto.putU32LE(dcRgba, 85, 8);
        SpiceProto.putU32LE(dcRgba, 93, 0x12445566);
        SpiceProto.putU32LE(dcRgba, 97, 0x00AABBCC);
        SpiceProto.putU32LE(dcRgba, 101, 0x80102030);
        SpiceProto.putU32LE(dcRgba, 105, 0xFF998877);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcRgba);
        c.checkEq("fast 1:1 RGBA forces alpha px0", 0xFF445566, prim.pixels[0]);
        c.checkEq("fast 1:1 RGBA forces alpha px1", 0xFFAABBCC, prim.pixels[1]);
        c.checkEq("fast 1:1 RGBA forces alpha row1", 0xFF102030, prim.pixels[16]);

        // 1:1 opaque DRAW_COPY with multi-clip and non-zero srcArea offset
        // DisplayBase(20 + 5 + 32 = 57), srcOff(4)+srcArea(16)+rop(2)+scale(1)+qmask(13)=36 -> 93
        byte[] dcMulti = new byte[93 + 18 + 18 + 25 * 4];
        putRect(dcMulti, 4, 8, 8, 12, 12);
        dcMulti[20] = SpiceProto.CLIP_RECTS;
        SpiceProto.putU32LE(dcMulti, 21, 2);
        putRect(dcMulti, 25, 8, 8, 9, 10);  // row 8, cols 8..9
        putRect(dcMulti, 41, 9, 10, 10, 12); // row 9, cols 10..11
        SpiceProto.putU32LE(dcMulti, 57, 93);
        putRect(dcMulti, 61, 1, 1, 5, 5);
        SpiceProto.putU16LE(dcMulti, 77, SpiceProto.ROPD_OP_PUT);
        dcMulti[93 + 8] = SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(dcMulti, 93 + 10, 5);
        SpiceProto.putU32LE(dcMulti, 93 + 14, 5);
        dcMulti[111] = SpiceProto.BITMAP_FMT_32BIT;
        dcMulti[112] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(dcMulti, 113, 5);
        SpiceProto.putU32LE(dcMulti, 117, 5);
        SpiceProto.putU32LE(dcMulti, 121, 20);
        for (int i = 0; i < 25; i++) {
            SpiceProto.putU32LE(dcMulti, 129 + i * 4, 0x00100000 + i);
        }
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcMulti);
        c.checkEq("1:1 multi-clip offset clip0", 0xFF100006, prim.pixels[8 * 16 + 8]); // (1,1) -> idx 6
        c.checkEq("1:1 multi-clip offset clip1", 0xFF10000D, prim.pixels[9 * 16 + 10]); // (3,2) -> idx 13
        c.checkEq("1:1 multi-clip outside untouched", 0xFF112233, prim.pixels[8 * 16 + 10]);

        // Self-overlap IMAGE_TYPE_SURFACE copy (src == dst): row 0..1, cols 0..1 -> row 0..1, cols 1..2
        byte[] dcSelf = new byte[57 + 18 + 4];
        putRect(dcSelf, 4, 0, 1, 2, 3);
        dcSelf[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcSelf, 21, 57);
        putRect(dcSelf, 25, 0, 0, 2, 2);
        SpiceProto.putU16LE(dcSelf, 41, SpiceProto.ROPD_OP_PUT);
        dcSelf[57 + 8] = SpiceProto.IMAGE_TYPE_SURFACE;
        SpiceProto.putU32LE(dcSelf, 57 + 18, 0);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcSelf);
        c.checkEq("self-overlap px(1,0)", 0xFF445566, prim.pixels[1]);
        c.checkEq("self-overlap px(2,0)", 0xFFAABBCC, prim.pixels[2]);

        // Scaled DRAW_COPY fallback (2x2 -> 4x4)
        byte[] dcScale = new byte[57 + 18 + 18 + 16];
        putRect(dcScale, 4, 12, 12, 16, 16);
        dcScale[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcScale, 21, 57);
        putRect(dcScale, 25, 0, 0, 2, 2);
        SpiceProto.putU16LE(dcScale, 41, SpiceProto.ROPD_OP_PUT);
        dcScale[57 + 8] = SpiceProto.IMAGE_TYPE_BITMAP;
        SpiceProto.putU32LE(dcScale, 57 + 10, 2);
        SpiceProto.putU32LE(dcScale, 57 + 14, 2);
        dcScale[75] = SpiceProto.BITMAP_FMT_32BIT;
        dcScale[76] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
        SpiceProto.putU32LE(dcScale, 77, 2);
        SpiceProto.putU32LE(dcScale, 81, 2);
        SpiceProto.putU32LE(dcScale, 85, 8);
        SpiceProto.putU32LE(dcScale, 93, 0x00FF0000);
        SpiceProto.putU32LE(dcScale, 97, 0x0000FF00);
        SpiceProto.putU32LE(dcScale, 101, 0x000000FF);
        SpiceProto.putU32LE(dcScale, 105, 0x00FFFF00);
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcScale);
        c.checkEq("scaled fallback top-left", 0xFFFF0000, prim.pixels[12 * 16 + 12]);
        c.checkEq("scaled fallback top-right", 0xFF00FF00, prim.pixels[12 * 16 + 15]);
        c.checkEq("scaled fallback bot-right", 0xFFFFFF00, prim.pixels[15 * 16 + 15]);

        // Verify cached RGBA item wasn't clobbered by subsequent uncached DRAW_COPY (scratch reuse)
        byte[] dcHit = new byte[57 + 18];
        putRect(dcHit, 4, 14, 0, 16, 2); // rows 14..15, cols 0..1
        dcHit[20] = SpiceProto.CLIP_NONE;
        SpiceProto.putU32LE(dcHit, 21, 57);
        putRect(dcHit, 25, 0, 0, 2, 2);
        SpiceProto.putU16LE(dcHit, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(dcHit, 57, 701L);
        dcHit[65] = SpiceProto.IMAGE_TYPE_FROM_CACHE;
        send(st, SpiceProto.MSG_DISPLAY_DRAW_COPY, dcHit);
        c.checkEq("cached item intact after scratch reuse", 0xFF445566, prim.pixels[14 * 16]);
        c.checkEq("cached item intact row1", 0xFF998877, prim.pixels[15 * 16 + 1]);

        st.destroy();

        // Microbenchmark: 1920x1080 x 30 frames through DisplayState STREAM_DATA (opaque 1:1 arraycopy + scratch)
        DisplayState bench = new DisplayState(DisplayBudget.forHeapMb(256));
        final int bw = 1920;
        final int bh = 1080;
        bench.videoDecoder = new DisplayState.VideoDecoder() {
            @Override public int decode(int id, int codec, byte[] data, int off, int len, int w, int h, int[] out) {
                int v = 0xFF000000 | ((data[off] & 0xFF) << 16) | 0x004080;
                Arrays.fill(out, 0, w * h, v);
                return DisplayState.VIDEO_OK;
            }
            @Override public void destroyStream(int id) {}
            @Override public void destroyAllStreams() {}
        };
        byte[] bsc = new byte[20];
        SpiceProto.putU32LE(bsc, 4, bw);
        SpiceProto.putU32LE(bsc, 8, bh);
        SpiceProto.putU32LE(bsc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(bsc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        send(bench, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, bsc);

        byte[] bstc = new byte[51];
        SpiceProto.putU32LE(bstc, 4, 1);
        bstc[8] = SpiceProto.STREAM_FLAG_TOP_DOWN;
        bstc[9] = SpiceProto.VIDEO_CODEC_H264;
        SpiceProto.putU32LE(bstc, 18, bw);
        SpiceProto.putU32LE(bstc, 22, bh);
        SpiceProto.putU32LE(bstc, 26, bw);
        SpiceProto.putU32LE(bstc, 30, bh);
        putRect(bstc, 34, 0, 0, bw, bh);
        bstc[50] = SpiceProto.CLIP_NONE;
        send(bench, SpiceProto.MSG_DISPLAY_STREAM_CREATE, bstc);

        byte[] bdata = new byte[13];
        SpiceProto.putU32LE(bdata, 0, 1);
        SpiceProto.putU32LE(bdata, 8, 1);
        long t0 = System.nanoTime();
        for (int f = 0; f < 30; f++) {
            bdata[12] = (byte) f;
            send(bench, SpiceProto.MSG_DISPLAY_STREAM_DATA, bdata);
            bench.clearDirty();
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.println("Bench 1920x1080 x30 STREAM_DATA blit: " + elapsedMs + " ms");
        c.checkEq("bench 30 frames delivered", 30L, bench.stats.streamFrames);
        c.checkEq("bench last frame pixel", 0xFF1D4080, bench.primarySurface().pixels[0]);

        // Split stream decode path (prepare -> decode outside lock -> commit)
        bench.clearDirty();
        bdata[12] = 0x55;
        DisplayState.StreamJob job = new DisplayState.StreamJob();
        boolean ready = bench.prepareStreamJob(bdata, false, job);
        c.check("split stream prepare ready", ready);
        int[] extBuf = new int[job.w * job.h];
        int res = bench.decodeStreamJob(job, bdata, extBuf);
        c.checkEq("split stream decode VIDEO_OK", DisplayState.VIDEO_OK, res);
        bench.commitStreamFrame(job, extBuf, res);
        c.checkEq("split stream frame count 31", 31L, bench.stats.streamFrames);
        c.checkEq("split stream pixel", 0xFF554080, bench.primarySurface().pixels[0]);
        c.check("split stream marks dirty", bench.isDirty());
        c.check("split stream clears blank", !bench.isPrimaryBlank());
        bench.destroy();
    }

    private static void testOverlayHelpersAndBudgetPixels(Checker c) throws Exception {
        // pixmapCachePixels() must return pixels (bytes / 4) for SPICE MSGC_DISPLAY_INIT
        int[] heaps = new int[] { 48, 128, 256 };
        for (int h : heaps) {
            DisplayBudget b = DisplayBudget.forHeapMb(h);
            c.checkEq("pixmapCachePixels heap=" + h, Long.valueOf(b.pixmapCacheBytes / 4L), Long.valueOf(b.pixmapCachePixels()));
        }

        // messageIntersectsRect
        DisplayState.Rect target = new DisplayState.Rect(100, 100, 300, 400);
        byte[] overlap = new byte[20];
        SpiceProto.putI32LE(overlap, 0, 0);
        putRect(overlap, 4, 250, 350, 500, 600);
        c.check("overlay intersects overlapping DRAW_COPY",
                DisplayState.messageIntersectsRect(SpiceProto.MSG_DISPLAY_DRAW_COPY, overlap, 0, target));

        byte[] taskbar = new byte[20];
        SpiceProto.putI32LE(taskbar, 0, 0);
        putRect(taskbar, 4, 700, 0, 720, 1280);
        c.check("overlay ignores non-overlapping taskbar DRAW_FILL",
                !DisplayState.messageIntersectsRect(SpiceProto.MSG_DISPLAY_DRAW_FILL, taskbar, 0, target));

        c.check("overlay ignores other surface DRAW_COPY",
                !DisplayState.messageIntersectsRect(SpiceProto.MSG_DISPLAY_DRAW_COPY, overlap, 1, target));
        c.check("overlay flushes on COPY_BITS",
                DisplayState.messageIntersectsRect(SpiceProto.MSG_DISPLAY_COPY_BITS, new byte[0], 0, target));

        // recordStreamFrameDrawn / recordStreamFrameError / blitRawStreamOverlay (no double-count)
        DisplayState ds = new DisplayState(DisplayBudget.forHeapMb(128));
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, 8);
        SpiceProto.putU32LE(sc, 8, 8);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        send(ds, SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        ds.recordStreamFrameDrawn(SpiceProto.VIDEO_CODEC_MJPEG);
        ds.recordStreamFrameError(SpiceProto.VIDEO_CODEC_H264);
        c.checkEq("overlay drawn count", 1L, ds.stats.streamFrames);
        c.checkEq("overlay MJPEG count", 1L, ds.stats.streamFramesByCodec[SpiceProto.VIDEO_CODEC_MJPEG]);
        c.checkEq("overlay H264 error count", 1L, ds.stats.streamErrorsByCodec[SpiceProto.VIDEO_CODEC_H264]);
        c.checkEq("overlay primaryDraws", 1L, ds.primaryDraws());

        int[] argb = new int[] { 0xFF112233, 0xFF445566, 0xFF778899, 0xFFAABBCC };
        ds.blitRawStreamOverlay(0, SpiceProto.STREAM_FLAG_TOP_DOWN, 2, 2, 2, 2,
                new DisplayState.Rect(1, 2, 3, 4), null, argb);
        c.checkEq("overlay blit raw px0", 0xFF112233, ds.primarySurface().pixels[1 * 8 + 2]);
        c.checkEq("overlay blit raw px3", 0xFFAABBCC, ds.primarySurface().pixels[2 * 8 + 3]);
        c.checkEq("overlay blit raw no double-count", 1L, ds.stats.streamFrames);
        ds.destroy();

        // Multi-rect dirty tracking keeps disjoint rects separate, merges nearby, and collapses >16
        DisplayState dm = new DisplayState(DisplayBudget.forHeapMb(64));
        byte[] sc2 = new byte[20];
        SpiceProto.putI32LE(sc2, 0, 0);
        SpiceProto.putU32LE(sc2, 4, 200);
        SpiceProto.putU32LE(sc2, 8, 200);
        SpiceProto.putI32LE(sc2, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putI32LE(sc2, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc2);
        dm.clearDirty();

        byte[] fillTL = buildSolidFill(0, 0, 0, 10, 10, 0xFF111111);
        byte[] fillBR = buildSolidFill(0, 180, 180, 190, 190, 0xFF222222);
        dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_FILL, fillTL);
        dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_FILL, fillBR);
        DisplayState.Rect[] outRects = new DisplayState.Rect[DisplayState.MAX_DIRTY_RECTS];
        int nd = dm.drainDirtyRects(outRects);
        c.checkEq("dirty disjoint count", 2, nd);
        c.check("dirty rect 0 TL", outRects[0].left == 0 && outRects[0].right == 10 && outRects[0].top == 0);
        c.check("dirty rect 1 BR", outRects[1].left == 180 && outRects[1].right == 190 && outRects[1].top == 180);

        // Collapse when >16 disjoint rects
        for (int i = 0; i < 18; i++) {
            int y = i * 22;
            if (y + 2 <= 200) {
                dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_FILL, buildSolidFill(0, 0, y, 2, y + 2, 0xFF333333));
            }
        }
        for (int i = 0; i < 18; i++) {
            int x = i * 22;
            if (x + 2 <= 200) {
                dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_FILL, buildSolidFill(0, x, 100, x + 2, 102, 0xFF444444));
            }
        }
        int ndCollapse = dm.drainDirtyRects(outRects);
        c.check("dirty collapse <= MAX_DIRTY_RECTS", ndCollapse >= 1 && ndCollapse <= DisplayState.MAX_DIRTY_RECTS);

        // Async decode pixel parity for DRAW_FILL + LZ_RGB (ofs==1 solid run & ofs>=len copy)
        dm.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_FILL, buildSolidFill(0, 4, 4, 12, 12, 0xFFABCDEF));
        c.checkEq("async DRAW_FILL px", 0xFFABCDEF, dm.primarySurface().pixels[6 * 200 + 6]);
        dm.destroy();

        // LzDecoder fast-path round-trip (solid run ofs==1 + non-overlapping copy ofs>=len)
        byte[] lzFast = new byte[4 + 28 + 13];
        SpiceProto.putU32LE(lzFast, 0, 28 + 13);
        SpiceProto.putU32LE(lzFast, 4, 0x4C5A2020);
        putU32BE(lzFast, 8, 0x00010001);
        putU32BE(lzFast, 12, 8); // RGB32
        putU32BE(lzFast, 16, 8); // w=8
        putU32BE(lzFast, 20, 1); // h=1
        putU32BE(lzFast, 24, 32);
        putU32BE(lzFast, 28, 1); // top-down
        // literal 2 px: (0x11,0x22,0x33) and (0x44,0x55,0x66)
        lzFast[32] = 1; // run=2
        lzFast[33] = 0x33; lzFast[34] = 0x22; lzFast[35] = 0x11;
        lzFast[36] = 0x66; lzFast[37] = 0x55; lzFast[38] = 0x44;
        // match len=4, ofs=1 (repeat px1) -> ctrl=(4<<5)|0=0x80, ofsLow=0
        lzFast[39] = (byte) 0x80; lzFast[40] = 0x00;
        // match len=2, ofs=6 (copy px0, px1) -> ctrl=(2<<5)|0=0x40, ofsLow=5
        lzFast[41] = 0x40; lzFast[42] = 0x05;
        int[] lzOut = new int[8];
        LzDecoder.decodeLz(SpiceProto.IMAGE_TYPE_LZ_RGB, 1L, lzFast, 0, 8, 1, null, null, lzOut, null);
        c.checkEq("LZ fast ofs=1 px2", 0xFF445566, lzOut[2]);
        c.checkEq("LZ fast ofs=1 px5", 0xFF445566, lzOut[5]);
        c.checkEq("LZ fast copy px6", 0xFF112233, lzOut[6]);
        c.checkEq("LZ fast copy px7", 0xFF445566, lzOut[7]);
    }

    private static byte[] buildSolidFill(int surfId, int l, int t, int r, int b, int color) {
        byte[] m = new byte[20 + 1 + 1 + 4 + 2 + 13];
        SpiceProto.putI32LE(m, 0, surfId);
        SpiceProto.putI32LE(m, 4, t);
        SpiceProto.putI32LE(m, 8, l);
        SpiceProto.putI32LE(m, 12, b);
        SpiceProto.putI32LE(m, 16, r);
        m[20] = SpiceProto.CLIP_NONE;
        m[21] = SpiceProto.BRUSH_SOLID;
        SpiceProto.putI32LE(m, 22, color);
        SpiceProto.putU16LE(m, 26, SpiceProto.ROPD_OP_PUT);
        // QMask empty (13 zero bytes)
        return m;
    }

    private static void testLiveMockDisplaySession(Checker c) throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        srv.expectedPassword = "pw-p2";
        srv.enableDisplayChannel = true;
        srv.startSession();

        SpiceChannel mainCh = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000), 0);
        SpiceChannel dispCh = null;
        try {
            SpiceChannel.HandshakeOptions mo = new SpiceChannel.HandshakeOptions();
            mo.passwordChars = "pw-p2".toCharArray();
            mo.channelType = SpiceProto.CH_MAIN;
            mainCh.handshake(mo);

            final SpiceChannel.MainInit[] init = new SpiceChannel.MainInit[1];
            SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
            byte[] body = mainCh.readMsg(hdr);
            mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                    if (type == SpiceProto.MSG_MAIN_INIT) init[0] = SpiceChannel.parseMainInit(subBody);
                }
            });
            mainCh.sendAttachChannels();
            body = mainCh.readMsg(hdr);
            final SpiceChannel.ChannelId[][] list = new SpiceChannel.ChannelId[1][];
            mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                    if (type == SpiceProto.MSG_MAIN_CHANNELS_LIST) list[0] = SpiceChannel.parseChannelsList(subBody);
                }
            });
            c.check("live mock offers CH_DISPLAY", SpiceChannel.channelOffered(list[0], SpiceProto.CH_DISPLAY));

            dispCh = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000),
                    SpiceProto.defaultMaxMsgBytes(SpiceProto.CH_DISPLAY));
            SpiceChannel.HandshakeOptions dopt = new SpiceChannel.HandshakeOptions();
            dopt.connectionId = (int) init[0].sessionId;
            dopt.channelType = SpiceProto.CH_DISPLAY;
            dopt.passwordChars = "pw-p2".toCharArray();
            dopt.channelCaps = (1 << SpiceProto.DISPLAY_CAP_PREF_COMPRESSION);
            dispCh.handshake(dopt);
            dispCh.sendDisplayInit(1, 4 * 1024 * 1024, 1, 1024 * 1024);

            final DisplayState ds = new DisplayState(DisplayBudget.forHeapMb(64));
            for (int i = 0; i < 8 && !ds.isMarked(); i++) {
                byte[] db = dispCh.readMsg(hdr);
                dispCh.dispatchMsg(hdr, db, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        try {
                            send(ds, type, subBody);
                        } catch (CodecException e) {
                            throw new IOException(e);
                        }
                    }
                });
            }
            srv.join(3000);
            c.check("live mock server ok", srv.serverFailure == null);
            c.check("live mock gotDisplayInit", srv.gotDisplayInit);
            c.check("live mock frame marked", ds.isMarked());
            c.checkEq("live mock primary 16x12", 16, ds.primarySurface().width);
            c.checkEq("live mock fill pixel", 0xFF123456, ds.primarySurface().pixels[0]);
            c.checkEq("live mock LZ pixel", 0xFFCCBBAA, ds.primarySurface().pixels[2 * 16 + 2]);
            ds.destroy();
        } finally {
            if (dispCh != null) dispCh.close();
            mainCh.close();
            srv.close();
        }
    }
}
