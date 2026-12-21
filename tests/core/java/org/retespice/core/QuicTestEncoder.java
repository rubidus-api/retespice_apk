/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.util.Arrays;

/**
 * Clean MIT SPICE QUIC encoder helper used strictly by unit tests to verify lossless
 * round-trips across GRAY, RGB16, RGB24, RGB32, RGBA, and wide (>2048px) streams.
 * Ported from rubraspice/tests/test_p2.c.
 */
final class QuicTestEncoder {

    private static final int[] TABRAND = {
        0x02c57542, 0x35427717, 0x2f5a2153, 0x9244f155, 0x7bd26d07, 0x354c6052, 0x57329b28, 0x2993868e,
        0x6cd8808c, 0x147b46e0, 0x99db66af, 0xe32b4cac, 0x1b671264, 0x9d433486, 0x62a4c192, 0x06089a4b,
        0x9e3dce44, 0xdaabee13, 0x222425ea, 0xa46f331d, 0xcd589250, 0x8bb81d7f, 0xc8b736b9, 0x35948d33,
        0xd7ac7fd0, 0x5fbe2803, 0x2cfbc105, 0x013dbc4e, 0x7a37820f, 0x39f88e9e, 0xedd58794, 0xc5076689,
        0xfcada5a4, 0x64c2f46d, 0xb3ba3243, 0x8974b4f9, 0x5a05aebd, 0x20afcd00, 0x39e2b008, 0x88a18a45,
        0x600bde29, 0xf3971ace, 0xf37b0a6b, 0x7041495b, 0x70b707ab, 0x06beffbb, 0x4206051f, 0xe13c4ee3,
        0xc1a78327, 0x91aa067c, 0x8295f72a, 0x732917a6, 0x1d871b4d, 0x4048f136, 0xf1840e7e, 0x6a6048c1,
        0x696cb71a, 0x7ff501c3, 0x0fc6310b, 0x57e0f83d, 0x8cc26e74, 0x11a525a2, 0x946934c7, 0x7cd888f0,
        0x8f9d8604, 0x4f86e73b, 0x04520316, 0xdeeea20c, 0xf1def496, 0x67687288, 0xf540c5b2, 0x22401484,
        0x3478658a, 0xc2385746, 0x01979c2c, 0x5dad73c8, 0x0321f58b, 0xf0fedbee, 0x92826ddf, 0x284bec73,
        0x5b1a1975, 0x03df1e11, 0x20963e01, 0xa17cf12b, 0x740d776e, 0xa7a6bf3c, 0x01b5cce4, 0x1118aa76,
        0xfc6fac0a, 0xce927e9b, 0x00bf2567, 0x806f216c, 0xbca69056, 0x795bd3e9, 0xc9dc4557, 0x8929b6c2,
        0x789d52ec, 0x3f3fbf40, 0xb9197368, 0xa38c15b5, 0xc3b44fa8, 0xca8333b0, 0xb7e8d590, 0xbe807feb,
        0xbf5f8360, 0xd99e2f5c, 0x372928e1, 0x7c757c4c, 0x0db5b154, 0xc01ede02, 0x1fc86e78, 0x1f3985be,
        0xb4805c77, 0x00c880fa, 0x974c1b12, 0x35ab0214, 0xb2dc840d, 0x5b00ae37, 0xd313b026, 0xb260969d,
        0x7f4c8879, 0x1734c4d3, 0x49068631, 0xb9f6a021, 0x6b863e6f, 0xcee5debf, 0x29f8c9fb, 0x53dd6880,
        0x72b61223, 0x1f67a9fd, 0x0a0f6993, 0x13e59119, 0x11cca12e, 0xfe6b6766, 0x16b6effc, 0x97918fc4,
        0xc2b8a563, 0x94f2f741, 0x0bfa8c9a, 0xd1537ae8, 0xc1da349c, 0x873c60ca, 0x95005b85, 0x9b5c080e,
        0xbc8abbd9, 0xe1eab1d2, 0x6dac9070, 0x4ea9ebf1, 0xe0cf30d4, 0x1ef5bd7b, 0xd161043e, 0x5d2fa2e2,
        0xff5d3cae, 0x86ed9f87, 0x2aa1daa1, 0xbd731a34, 0x9e8f4b22, 0xb1c2c67a, 0xc21758c9, 0xa182215d,
        0xccb01948, 0x8d168df7, 0x04238cfe, 0x368c3dbc, 0x0aeadca5, 0xbad21c24, 0x0a71fee5, 0x9fc5d872,
        0x54c152c6, 0xfc329483, 0x6783384a, 0xeddb3e1c, 0x65f90e30, 0x884ad098, 0xce81675a, 0x4b372f7d,
        0x68bf9a39, 0x43445f1e, 0x40f8d8cb, 0x90d5acb6, 0x4cd07282, 0x349eeb06, 0x0c9d5332, 0x520b24ef,
        0x80020447, 0x67976491, 0x2f931ca3, 0xfe9b0535, 0xfcd30220, 0x61a9e6cc, 0xa487d8d7, 0x3f7c5dd1,
        0x7d0127c5, 0x48f51d15, 0x60dea871, 0xc9a91cb7, 0x58b53bb3, 0x9d5e0b2d, 0x624a78b4, 0x30dbee1b,
        0x9bdf22e7, 0x1df5c299, 0x2d5643a7, 0xf4dd35ff, 0x03ca8fd6, 0x53b47ed8, 0x6f2c19aa, 0xfeb0c1f4,
        0x49e54438, 0x2f2577e6, 0xbf876969, 0x72440ea9, 0xfa0bafb8, 0x74f5b3a0, 0x7dd357cd, 0x89ce1358,
        0x6ef2cdda, 0x1e7767f3, 0xa6be9fdb, 0x4f5f88f8, 0xba994a3a, 0x08ca6b65, 0xe0893818, 0x9e00a16a,
        0xf42bfc8f, 0x9972eedc, 0x749c8b51, 0x32c05f5e, 0xd706805f, 0x6bfbb7cf, 0xd9210a10, 0x31a1db97,
        0x923a9559, 0x37a7a1f6, 0x059f8861, 0xca493e62, 0x65157e81, 0x8f6467dd, 0xab85ff9f, 0x9331aff2,
        0x8616b9f5, 0xedbd5695, 0xee7e29b1, 0x313ac44f, 0xb903112f, 0x432ef649, 0xdc0a36c0, 0x61cf2bba,
        0x81474925, 0xa8b6c7ad, 0xee5931de, 0xb2f8158d, 0x59fb7409, 0x2e3dfaed, 0x9af25a3f, 0xe1fed4d5,
    };
    private static final int[] BESTTRIG = { 110, 550, 900, 800, 550, 400, 350, 250, 140, 160, 140 };
    private static final int[] J = {
        0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3,
        4, 4, 5, 5, 6, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15,
    };

    private static final class BitWriter {
        final byte[] buf = new byte[65536];
        int bytePos;
        int ioWord;
        int ioAvail = 32;

        void writeWord() {
            buf[bytePos] = (byte) (ioWord & 0xFF);
            buf[bytePos + 1] = (byte) ((ioWord >>> 8) & 0xFF);
            buf[bytePos + 2] = (byte) ((ioWord >>> 16) & 0xFF);
            buf[bytePos + 3] = (byte) ((ioWord >>> 24) & 0xFF);
            bytePos += 4;
        }

        void put(int word, int len) {
            int delta = ioAvail - len;
            if (delta >= 0) {
                ioAvail = delta;
                ioWord |= (word << ioAvail);
                return;
            }
            int shift = -delta;
            ioWord |= (word >>> shift);
            writeWord();
            ioAvail = 32 - shift;
            ioWord = (word << ioAvail);
        }

        void put32(int word) {
            put(word >>> 16, 16);
            put(word & 0xFFFF, 16);
        }

        byte[] finish() {
            if (ioAvail > 0 && ioAvail != 32) {
                put(0, ioAvail);
            }
            put32(0);
            put(0, 1);
            return Arrays.copyOf(buf, bytePos);
        }
    }

    private static final class Fam {
        final int bpc, levels, mask;
        final int[] nGr = new int[8];
        final int[] notGrCwlen = new int[8];
        final int[][] gcode = new int[256][8];
        final int[][] glen = new int[256][8];
        final int[] xlatU2L = new int[256];
        final int[] bmap = new int[256];

        Fam(int bpc) {
            this.bpc = bpc;
            this.levels = 1 << bpc;
            this.mask = levels - 1;
            for (int l = 0; l < bpc; l++) {
                int alt = Math.min(26 - bpc, (1 << (bpc - l)) - 1);
                nGr[l] = alt << l;
                int rem = levels - nGr[l];
                int sbits = 0;
                if (rem > 1) {
                    int v = rem - 1;
                    while (v > 0) { sbits++; v >>>= 1; }
                }
                notGrCwlen[l] = alt + sbits;
                for (int b = 0; b < levels; b++) {
                    if (b < nGr[l]) {
                        gcode[b][l] = (1 << l) | (b & ((1 << l) - 1));
                        glen[b][l] = (b >>> l) + l + 1;
                    } else {
                        gcode[b][l] = b - nGr[l];
                        glen[b][l] = notGrCwlen[l];
                    }
                }
            }
            int half = mask >>> 1;
            for (int s = 0; s <= mask; s++) {
                xlatU2L[s] = (s <= half) ? (s << 1) : (((mask - s) << 1) + 1);
            }
            int bn = 0, bs = 1, rc = 2, bend = 0;
            do {
                int bstart = bn > 0 ? bend + 1 : 0;
                if (--rc == 0) { rc = 1; bs *= 2; }
                bend = Math.min(levels - 1, bstart + bs - 1);
                if (bend + bs >= levels) bend = levels - 1;
                for (int i = bstart; i <= bend; i++) bmap[i] = bn;
                bn++;
            } while (bend < levels - 1);
        }
    }

    private static final class Bkt {
        final int[] pc = new int[8];
        int bestcode;
    }

    private static final class St {
        int waitcnt, seed = 0xFF, trigger = BESTTRIG[0], wmidx, wmileft = 2048;
        int melcstate, melclen = J[0], melcorder = 1 << J[0];
    }

    private static void update(Fam f, St st, Bkt bk, int sym) {
        int best = f.bpc - 1;
        bk.pc[best] += f.glen[sym][best];
        int bestLen = bk.pc[best];
        for (int l = f.bpc - 2; l >= 0; l--) {
            bk.pc[l] += f.glen[sym][l];
            if (bk.pc[l] < bestLen) {
                bestLen = bk.pc[l];
                best = l;
            }
        }
        bk.bestcode = best;
        if (bestLen > st.trigger) {
            for (int l = 0; l < f.bpc; l++) bk.pc[l] >>>= 1;
        }
    }

    private static void encodeRun(BitWriter bw, St st, int runlen) {
        int hits = 0;
        while (runlen >= st.melcorder) {
            hits++;
            runlen -= st.melcorder;
            if (st.melcstate < 31) {
                st.melclen = J[++st.melcstate];
                st.melcorder = 1 << st.melclen;
            }
        }
        for (int q = hits / 16; q > 0; q--) bw.put(0xFFFF, 16);
        if ((hits & 15) != 0) bw.put((1 << (hits & 15)) - 1, hits & 15);
        bw.put(runlen, st.melclen + 1);
        if (st.melcstate > 0) {
            st.melclen = J[--st.melcstate];
            st.melcorder = 1 << st.melclen;
        }
    }

    private static int sample(int px, int shiftBits, int bpc) {
        int v = (px >>> shiftBits) & 0xFF;
        return (bpc == 5) ? (v >>> 3) : v;
    }

    static byte[] encode(int qtype, int width, int height, int[] argb) {
        int bpc = (qtype == 2) ? 5 : 8;
        int nch = (qtype == 1) ? 1 : (qtype == 5 ? 4 : 3);
        int[] chShift = { (qtype == 1) ? 0 : 16, 8, 0, 24 };
        Fam fam = new Fam(bpc);

        Bkt[][] bkts = new Bkt[4][8];
        int[][] corr = new int[4][width + 1];
        St rgbSt = new St();
        St[] chSt = new St[4];
        for (int c = 0; c < nch; c++) {
            for (int b = 0; b < 8; b++) {
                bkts[c][b] = new Bkt();
                bkts[c][b].bestcode = bpc - 1;
            }
            chSt[c] = new St();
        }

        BitWriter bw = new BitWriter();
        bw.put32(0x43495551);
        bw.put32(0);
        bw.put32(qtype);
        bw.put32(width);
        bw.put32(height);

        for (int y = 0; y < height; y++) {
            int curOff = y * width;
            int prevOff = (y - 1) * width;
            int passCnt = (qtype == 5) ? 2 : 1;
            for (int pass = 0; pass < passCnt; pass++) {
                int cs = (pass == 0) ? 0 : 3;
                int cc = (pass == 0) ? ((qtype == 1) ? 1 : 3) : 1;
                St st = (qtype == 1 || pass == 1) ? chSt[cs] : rgbSt;
                boolean isRgb = (qtype != 1 && pass == 0);

                for (int k = 0; k < cc; k++) {
                    corr[cs + k][0] = (y == 0) ? 0 : corr[cs + k][1];
                }

                int pos = 0, rem = width;
                while (pos < width) {
                    int segW = rem;
                    boolean advWm = (st.wmidx < 6 && st.wmileft <= rem);
                    if (advWm) segW = st.wmileft;
                    int end = pos + segW;
                    if (segW > 0) {
                        int wmask = (1 << st.wmidx) - 1;
                        int i = pos;
                        int runIdx = 0;
                        int stopidx;
                        if (i == 0) {
                            for (int k = 0; k < cc; k++) {
                                int sh = chShift[cs + k];
                                int v = sample(argb[curOff], sh, bpc);
                                int pr = (y == 0) ? 0 : sample(argb[prevOff], sh, bpc);
                                int sym = fam.xlatU2L[(v - pr) & fam.mask];
                                corr[cs + k][1] = sym;
                                int l = bkts[cs + k][fam.bmap[corr[cs + k][0] & fam.mask]].bestcode;
                                bw.put(fam.gcode[sym][l], fam.glen[sym][l]);
                            }
                            if (st.waitcnt > 0) st.waitcnt--;
                            else {
                                st.waitcnt = TABRAND[(++st.seed) & 0xFF] & wmask;
                                for (int k = 0; k < cc; k++) {
                                    update(fam, st, bkts[cs + k][fam.bmap[corr[cs + k][0] & fam.mask]], corr[cs + k][1]);
                                }
                            }
                            stopidx = (++i) + st.waitcnt;
                        } else {
                            stopidx = i + st.waitcnt;
                        }

                        for (;;) {
                            boolean didRle = false;
                            while (stopidx < end) {
                                for (; i <= stopidx; i++) {
                                    if (y > 0 && i > 2 && runIdx != i) {
                                        boolean peq = isRgb
                                                ? ((argb[prevOff + i - 1] & 0x00FFFFFF) == (argb[prevOff + i] & 0x00FFFFFF))
                                                : (((argb[prevOff + i - 1] >>> chShift[cs]) & 0xFF) == ((argb[prevOff + i] >>> chShift[cs]) & 0xFF));
                                        boolean ceq = isRgb
                                                ? ((argb[curOff + i - 1] & 0x00FFFFFF) == (argb[curOff + i - 2] & 0x00FFFFFF))
                                                : (((argb[curOff + i - 1] >>> chShift[cs]) & 0xFF) == ((argb[curOff + i - 2] >>> chShift[cs]) & 0xFF));
                                        if (peq && ceq) { didRle = true; break; }
                                    }
                                    for (int k = 0; k < cc; k++) {
                                        int sh = chShift[cs + k];
                                        int v = sample(argb[curOff + i], sh, bpc);
                                        int a = sample(argb[curOff + i - 1], sh, bpc);
                                        int pr = (y == 0) ? a : ((a + sample(argb[prevOff + i], sh, bpc)) >>> 1);
                                        int sym = fam.xlatU2L[(v - pr) & fam.mask];
                                        corr[cs + k][i + 1] = sym;
                                        int l = bkts[cs + k][fam.bmap[corr[cs + k][i] & fam.mask]].bestcode;
                                        bw.put(fam.gcode[sym][l], fam.glen[sym][l]);
                                    }
                                }
                                if (didRle) break;
                                for (int k = 0; k < cc; k++) {
                                    update(fam, st, bkts[cs + k][fam.bmap[corr[cs + k][stopidx] & fam.mask]], corr[cs + k][stopidx + 1]);
                                }
                                stopidx = i + (TABRAND[(++st.seed) & 0xFF] & wmask);
                            }
                            if (!didRle) {
                                for (; i < end; i++) {
                                    if (y > 0 && i > 2 && runIdx != i) {
                                        boolean peq = isRgb
                                                ? ((argb[prevOff + i - 1] & 0x00FFFFFF) == (argb[prevOff + i] & 0x00FFFFFF))
                                                : (((argb[prevOff + i - 1] >>> chShift[cs]) & 0xFF) == ((argb[prevOff + i] >>> chShift[cs]) & 0xFF));
                                        boolean ceq = isRgb
                                                ? ((argb[curOff + i - 1] & 0x00FFFFFF) == (argb[curOff + i - 2] & 0x00FFFFFF))
                                                : (((argb[curOff + i - 1] >>> chShift[cs]) & 0xFF) == ((argb[curOff + i - 2] >>> chShift[cs]) & 0xFF));
                                        if (peq && ceq) { didRle = true; break; }
                                    }
                                    for (int k = 0; k < cc; k++) {
                                        int sh = chShift[cs + k];
                                        int v = sample(argb[curOff + i], sh, bpc);
                                        int a = sample(argb[curOff + i - 1], sh, bpc);
                                        int pr = (y == 0) ? a : ((a + sample(argb[prevOff + i], sh, bpc)) >>> 1);
                                        int sym = fam.xlatU2L[(v - pr) & fam.mask];
                                        corr[cs + k][i + 1] = sym;
                                        int l = bkts[cs + k][fam.bmap[corr[cs + k][i] & fam.mask]].bestcode;
                                        bw.put(fam.gcode[sym][l], fam.glen[sym][l]);
                                    }
                                }
                            }
                            if (!didRle) {
                                st.waitcnt = stopidx - end;
                                break;
                            }
                            runIdx = i;
                            st.waitcnt = stopidx - i;
                            int runLen = 0;
                            while (i < end) {
                                boolean seq = isRgb
                                        ? ((argb[curOff + i] & 0x00FFFFFF) == (argb[curOff + i - 1] & 0x00FFFFFF))
                                        : (((argb[curOff + i] >>> chShift[cs]) & 0xFF) == ((argb[curOff + i - 1] >>> chShift[cs]) & 0xFF));
                                if (!seq) break;
                                runLen++;
                                i++;
                            }
                            encodeRun(bw, st, runLen);
                            if (i == end) break;
                            stopidx = i + st.waitcnt;
                        }
                    }
                    pos = end;
                    rem -= segW;
                    if (advWm) {
                        st.wmidx++;
                        st.trigger = BESTTRIG[st.wmidx];
                        st.wmileft = 2048;
                    } else if (st.wmidx < 6) {
                        st.wmileft -= segW;
                    }
                }
            }
        }
        return bw.finish();
    }
}
