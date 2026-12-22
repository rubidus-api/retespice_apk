/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE QUIC decoder (GRAY, RGB16, RGB24, RGB32, RGBA).
 * Outputs top-down 32-bit ARGB (0xAARRGGBB).
 * Exact port of rubraspice/src/codec/rs_img_quic.c.
 */
public final class QuicDecoder {

    private static final int QUIC_MAGIC_LE = 0x43495551; /* "QUIC" */
    private static final int QUIC_VERSION_0 = 0;
    private static final int MAX_CLEN = 26;
    private static final int WMIMAX = 6;
    private static final int WMINEXT = 2048;
    private static final int MAX_CODES = 8;
    private static final int NUM_BKTS = 8;
    private static final int MEL_STATES = 32;
    private static final int MAX_DIM = 65536;

    private static final int TYPE_GRAY = 1;
    private static final int TYPE_RGB16 = 2;
    private static final int TYPE_RGB24 = 3;
    private static final int TYPE_RGB32 = 4;
    private static final int TYPE_RGBA = 5;

    private static final Family FAM_5 = new Family(5);
    private static final Family FAM_8 = new Family(8);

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

    private static final int[] BESTTRIG_EVOL3 = {
        110, 550, 900, 800, 550, 400, 350, 250, 140, 160, 140,
    };

    private static final int[] J = {
        0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3,
        4, 4, 5, 5, 6, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15,
    };

    private QuicDecoder() {}

    private static final class BitReader {
        final byte[] src;
        final int base;
        final int len;
        int pos;
        long totalBits;
        long bitsConsumed;
        long reg;
        int avail;

        BitReader(byte[] src, int base, int len) {
            this.src = src;
            this.base = base;
            this.len = len;
            this.totalBits = ((long) len) * 8L;
            long w0 = nextWord() & 0xFFFFFFFFL;
            long w1 = nextWord() & 0xFFFFFFFFL;
            this.reg = (w0 << 32) | w1;
            this.avail = 32;
        }

        private int nextWord() {
            if (pos + 4 <= len) {
                int w = SpiceProto.getI32LE(src, base + pos);
                pos += 4;
                return w;
            }
            int w = 0;
            for (int i = 0; i < 4 && pos < len; i++) {
                w |= (src[base + pos++] & 0xFF) << (i * 8);
            }
            return w;
        }

        int peek32() {
            return (int) (reg >>> 32);
        }

        void eat(int n) {
            if (n <= 0 || n >= 32) return;
            bitsConsumed += n;
            reg <<= n;
            avail -= n;
            if (avail <= 0) {
                long nw = nextWord() & 0xFFFFFFFFL;
                int shift = -avail;
                reg |= (shift >= 64) ? 0L : (nw << shift);
                avail += 32;
            }
        }
    }

    private static final class Family {
        final int bpc;
        final int levels;
        final int bpcMask;
        final int[] nGr = new int[MAX_CODES];
        final int[] notGrCwlen = new int[MAX_CODES];
        final int[] notGrSuffixLen = new int[MAX_CODES];
        final long[] notGrPrefixMask = new long[MAX_CODES];
        final int[] xlatL2U = new int[256];
        final int[] bucketMap = new int[256];

        Family(int bpc) {
            this.bpc = bpc;
            this.levels = 1 << bpc;
            this.bpcMask = this.levels - 1;

            for (int l = 0; l < bpc; l++) {
                int altPrefix = MAX_CLEN - bpc;
                int maxAlt = (1 << (bpc - l)) - 1;
                if (altPrefix > maxAlt) altPrefix = maxAlt;
                nGr[l] = altPrefix << l;
                int altCodewords = levels - nGr[l];
                notGrSuffixLen[l] = ceilLog2(altCodewords);
                notGrCwlen[l] = altPrefix + notGrSuffixLen[l];
                notGrPrefixMask[l] = (altPrefix == 0)
                        ? 0xFFFFFFFFL
                        : ((0xFFFFFFFFL >>> altPrefix) & 0xFFFFFFFFL);
            }

            for (int s = 0; s <= bpcMask; s++) {
                xlatL2U[s] = ((s & 1) != 0) ? (bpcMask - (s >>> 1)) : (s >>> 1);
            }

            int bnumber = 0;
            int bsize = 1;
            int repcntr = 2;
            int bend = 0;
            do {
                int bstart = (bnumber > 0) ? (bend + 1) : 0;
                if (--repcntr == 0) {
                    repcntr = 1;
                    bsize *= 2;
                }
                bend = bstart + bsize - 1;
                if (bend + bsize >= levels) {
                    bend = levels - 1;
                }
                for (int i = bstart; i <= bend; i++) {
                    bucketMap[i] = bnumber;
                }
                bnumber++;
            } while (bend < levels - 1 && bnumber < NUM_BKTS);
        }

        int golombCodeLen(int sym, int l) {
            if (sym < nGr[l]) {
                return (sym >>> l) + l + 1;
            }
            return notGrCwlen[l];
        }
    }

    private static int ceilLog2(int val) {
        if (val <= 1) return 0;
        int result = 1;
        int v = val - 1;
        while ((v >>>= 1) != 0) {
            result++;
        }
        return result;
    }

    private static final class Bucket {
        final int[] pcounters = new int[MAX_CODES];
        int bestcode;
    }

    private static final class State {
        int waitcnt;
        int tabrandSeed;
        int wmTrigger;
        int wmidx;
        int wmileft;
        int melcstate;
        int melclen;
        int melcorder;

        State() {
            waitcnt = 0;
            tabrandSeed = 0xFF;
            wmidx = 0;
            wmileft = WMINEXT;
            setTrigger();
            melcstate = 0;
            melclen = J[0];
            melcorder = 1 << melclen;
        }

        void setTrigger() {
            int wm = wmidx > 10 ? 10 : wmidx;
            wmTrigger = BESTTRIG_EVOL3[wm];
        }

        int tabrand() {
            tabrandSeed++;
            return TABRAND[tabrandSeed & 0xFF];
        }
    }

    private static final class Chan {
        final Bucket[] buckets = new Bucket[NUM_BKTS];
        final State state = new State();
        final int[] corr; /* index shifted by +1 so corr[0] == C corr[-1] */

        Chan(int bpc, int width) {
            for (int b = 0; b < NUM_BKTS; b++) {
                Bucket bk = new Bucket();
                bk.bestcode = bpc - 1;
                buckets[b] = bk;
            }
            this.corr = new int[width + 1];
        }

        Bucket findBucket(Family fam, int corrVal) {
            return buckets[fam.bucketMap[corrVal & fam.bpcMask]];
        }
    }

    private static void updateModel(Family fam, State st, Bucket bkt, int sym) {
        int bpc = fam.bpc;
        int bestcode = bpc - 1;
        bkt.pcounters[bestcode] += fam.golombCodeLen(sym, bestcode);
        int bestcodelen = bkt.pcounters[bestcode];

        for (int l = bpc - 2; l >= 0; l--) {
            bkt.pcounters[l] += fam.golombCodeLen(sym, l);
            if (bkt.pcounters[l] < bestcodelen) {
                bestcode = l;
                bestcodelen = bkt.pcounters[l];
            }
        }
        bkt.bestcode = bestcode;

        if (bestcodelen > st.wmTrigger) {
            for (int l = 0; l < bpc; l++) {
                bkt.pcounters[l] >>>= 1;
            }
        }
    }

    private static int decodeSymbol(BitReader bs, Family fam, Chan ch, int prevCorr)
            throws CodecException {
        Bucket bkt = ch.findBucket(fam, prevCorr);
        int l = bkt.bestcode;
        if (l >= fam.bpc) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC invalid Golomb parameter");
        }
        int bits = bs.peek32();
        long bitsU = bits & 0xFFFFFFFFL;
        int cwlen;
        int sym;
        if (bitsU > fam.notGrPrefixMask[l]) {
            int q = Integer.numberOfLeadingZeros(bits);
            cwlen = q + 1 + l;
            if (cwlen <= 0 || cwlen >= 32) {
                throw new CodecException(CodecException.INVALID_FORMAT, "QUIC invalid GR codeword len");
            }
            int suffix = (l == 0) ? 0 : ((bits >>> (32 - cwlen)) & ((1 << l) - 1));
            sym = (q << l) | suffix;
        } else {
            cwlen = fam.notGrCwlen[l];
            int sbits = fam.notGrSuffixLen[l];
            if (cwlen <= 0 || cwlen >= 32) {
                throw new CodecException(CodecException.INVALID_FORMAT, "QUIC invalid alt codeword len");
            }
            int suffix = (sbits == 0) ? 0 : ((bits >>> (32 - cwlen)) & ((1 << sbits) - 1));
            sym = fam.nGr[l] + suffix;
        }
        if (sym >= fam.levels) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC decoded symbol out of range");
        }
        bs.eat(cwlen);
        if (bs.bitsConsumed > bs.totalBits) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC bitstream underrun");
        }
        return sym;
    }

    private static int decodeRun(BitReader bs, State st, int maxRun) throws CodecException {
        int runlen = 0;
        for (;;) {
            int ones = Integer.numberOfLeadingZeros(~bs.peek32());
            if (ones > 8) ones = 8;
            for (int hit = 0; hit < ones; hit++) {
                if (st.melcorder > maxRun - runlen) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "QUIC run exceeds row end");
                }
                runlen += st.melcorder;
                if (st.melcstate < MEL_STATES - 1) {
                    st.melclen = J[++st.melcstate];
                    st.melcorder = 1 << st.melclen;
                }
            }
            if (ones != 8) {
                bs.eat(ones + 1);
                if (bs.bitsConsumed > bs.totalBits) {
                    throw new CodecException(CodecException.INVALID_FORMAT, "QUIC run underrun");
                }
                break;
            }
            bs.eat(8);
            if (bs.bitsConsumed > bs.totalBits) {
                throw new CodecException(CodecException.INVALID_FORMAT, "QUIC run underrun");
            }
        }
        if (st.melclen > 0) {
            int shift = 32 - st.melclen;
            int rem = (shift >= 32) ? 0 : (bs.peek32() >>> shift);
            bs.eat(st.melclen);
            if (bs.bitsConsumed > bs.totalBits || rem > maxRun - runlen) {
                throw new CodecException(CodecException.INVALID_FORMAT, "QUIC run remainder invalid");
            }
            runlen += rem;
        }
        if (st.melcstate > 0) {
            st.melclen = J[--st.melcstate];
            st.melcorder = 1 << st.melclen;
        }
        return runlen;
    }

    /* Channel shift inside packed ARGB int: 0=B(0), 1=G(8), 2=R(16), 3=A(24) */
    private static int readSample(int px, int shiftBits, int bpc) {
        int v = (px >>> shiftBits) & 0xFF;
        return (bpc == 5) ? (v >>> 3) : v;
    }

    private static int writeSample(int px, int shiftBits, int val, int bpc) {
        int byteVal;
        if (bpc == 5) {
            int s = val & 0x1F;
            byteVal = (s << 3) | (s >>> 2);
        } else {
            byteVal = val & 0xFF;
        }
        return (px & ~(0xFF << shiftBits)) | (byteVal << shiftBits);
    }

    private static boolean sameRgb(int a, int b) {
        return (a & 0x00FFFFFF) == (b & 0x00FFFFFF);
    }

    private static void uncompressRow0Seg(
            BitReader bs, Family fam, State st, Chan[] chans,
            int cStart, int cCount, int[] chShift, boolean setAlphaFf,
            int i, int end, int[] outArgb, int rowOff) throws CodecException {
        int waitmask = (1 << st.wmidx) - 1;
        int stopidx;

        if (i == 0) {
            int px = outArgb[rowOff];
            for (int k = 0; k < cCount; k++) {
                Chan ch = chans[cStart + k];
                int sym = decodeSymbol(bs, fam, ch, ch.corr[0]);
                ch.corr[1] = sym;
                px = writeSample(px, chShift[cStart + k], fam.xlatL2U[sym], fam.bpc);
            }
            if (setAlphaFf) px |= 0xFF000000;
            outArgb[rowOff] = px;

            if (st.waitcnt > 0) {
                st.waitcnt--;
            } else {
                st.waitcnt = st.tabrand() & waitmask;
                for (int k = 0; k < cCount; k++) {
                    Chan ch = chans[cStart + k];
                    updateModel(fam, st, ch.findBucket(fam, ch.corr[0]), ch.corr[1]);
                }
            }
            stopidx = (++i) + st.waitcnt;
        } else {
            stopidx = i + st.waitcnt;
        }

        while (stopidx < end) {
            for (; i <= stopidx; i++) {
                int px = outArgb[rowOff + i];
                int left = outArgb[rowOff + i - 1];
                for (int k = 0; k < cCount; k++) {
                    Chan ch = chans[cStart + k];
                    int sym = decodeSymbol(bs, fam, ch, ch.corr[i]);
                    ch.corr[i + 1] = sym;
                    int sh = chShift[cStart + k];
                    int pred = readSample(left, sh, fam.bpc);
                    px = writeSample(px, sh, (fam.xlatL2U[sym] + pred) & fam.bpcMask, fam.bpc);
                }
                if (setAlphaFf) px |= 0xFF000000;
                outArgb[rowOff + i] = px;
            }
            for (int k = 0; k < cCount; k++) {
                Chan ch = chans[cStart + k];
                updateModel(fam, st, ch.findBucket(fam, ch.corr[stopidx]), ch.corr[stopidx + 1]);
            }
            stopidx = i + (st.tabrand() & waitmask);
        }

        for (; i < end; i++) {
            int px = outArgb[rowOff + i];
            int left = outArgb[rowOff + i - 1];
            for (int k = 0; k < cCount; k++) {
                Chan ch = chans[cStart + k];
                int sym = decodeSymbol(bs, fam, ch, ch.corr[i]);
                ch.corr[i + 1] = sym;
                int sh = chShift[cStart + k];
                int pred = readSample(left, sh, fam.bpc);
                px = writeSample(px, sh, (fam.xlatL2U[sym] + pred) & fam.bpcMask, fam.bpc);
            }
            if (setAlphaFf) px |= 0xFF000000;
            outArgb[rowOff + i] = px;
        }
        st.waitcnt = stopidx - end;
    }

    private static void uncompressRowSeg(
            BitReader bs, Family fam, State st, Chan[] chans,
            int cStart, int cCount, int[] chShift,
            boolean isRgbPlane, boolean setAlphaFf,
            int[] outArgb, int prevOff, int curOff, int i, int end) throws CodecException {
        int waitmask = (1 << st.wmidx) - 1;
        int runIndex = 0;
        int stopidx;

        if (i == 0) {
            int px = outArgb[curOff];
            int up = outArgb[prevOff];
            for (int k = 0; k < cCount; k++) {
                Chan ch = chans[cStart + k];
                int sym = decodeSymbol(bs, fam, ch, ch.corr[0]);
                ch.corr[1] = sym;
                int sh = chShift[cStart + k];
                int pred = readSample(up, sh, fam.bpc);
                px = writeSample(px, sh, (fam.xlatL2U[sym] + pred) & fam.bpcMask, fam.bpc);
            }
            if (setAlphaFf) px |= 0xFF000000;
            outArgb[curOff] = px;

            if (st.waitcnt > 0) {
                st.waitcnt--;
            } else {
                st.waitcnt = st.tabrand() & waitmask;
                for (int k = 0; k < cCount; k++) {
                    Chan ch = chans[cStart + k];
                    updateModel(fam, st, ch.findBucket(fam, ch.corr[0]), ch.corr[1]);
                }
            }
            stopidx = (++i) + st.waitcnt;
        } else {
            stopidx = i + st.waitcnt;
        }

        int singleShift = chShift[cStart];
        for (;;) {
            boolean triggeredRle = false;

            while (stopidx < end) {
                for (; i <= stopidx; i++) {
                    if (i > 2 && runIndex != i) {
                        boolean prevEq = isRgbPlane
                                ? sameRgb(outArgb[prevOff + i - 1], outArgb[prevOff + i])
                                : (((outArgb[prevOff + i - 1] >>> singleShift) & 0xFF)
                                        == ((outArgb[prevOff + i] >>> singleShift) & 0xFF));
                        boolean curEq = isRgbPlane
                                ? sameRgb(outArgb[curOff + i - 1], outArgb[curOff + i - 2])
                                : (((outArgb[curOff + i - 1] >>> singleShift) & 0xFF)
                                        == ((outArgb[curOff + i - 2] >>> singleShift) & 0xFF));
                        if (prevEq && curEq) {
                            triggeredRle = true;
                            break;
                        }
                    }
                    int px = outArgb[curOff + i];
                    int left = outArgb[curOff + i - 1];
                    int up = outArgb[prevOff + i];
                    for (int k = 0; k < cCount; k++) {
                        Chan ch = chans[cStart + k];
                        int sym = decodeSymbol(bs, fam, ch, ch.corr[i]);
                        ch.corr[i + 1] = sym;
                        int sh = chShift[cStart + k];
                        int a = readSample(left, sh, fam.bpc);
                        int b = readSample(up, sh, fam.bpc);
                        int pred = (a + b) >>> 1;
                        px = writeSample(px, sh, (fam.xlatL2U[sym] + pred) & fam.bpcMask, fam.bpc);
                    }
                    if (setAlphaFf) px |= 0xFF000000;
                    outArgb[curOff + i] = px;
                }
                if (triggeredRle) break;

                for (int k = 0; k < cCount; k++) {
                    Chan ch = chans[cStart + k];
                    updateModel(fam, st, ch.findBucket(fam, ch.corr[stopidx]), ch.corr[stopidx + 1]);
                }
                stopidx = i + (st.tabrand() & waitmask);
            }

            if (!triggeredRle) {
                for (; i < end; i++) {
                    if (i > 2 && runIndex != i) {
                        boolean prevEq = isRgbPlane
                                ? sameRgb(outArgb[prevOff + i - 1], outArgb[prevOff + i])
                                : (((outArgb[prevOff + i - 1] >>> singleShift) & 0xFF)
                                        == ((outArgb[prevOff + i] >>> singleShift) & 0xFF));
                        boolean curEq = isRgbPlane
                                ? sameRgb(outArgb[curOff + i - 1], outArgb[curOff + i - 2])
                                : (((outArgb[curOff + i - 1] >>> singleShift) & 0xFF)
                                        == ((outArgb[curOff + i - 2] >>> singleShift) & 0xFF));
                        if (prevEq && curEq) {
                            triggeredRle = true;
                            break;
                        }
                    }
                    int px = outArgb[curOff + i];
                    int left = outArgb[curOff + i - 1];
                    int up = outArgb[prevOff + i];
                    for (int k = 0; k < cCount; k++) {
                        Chan ch = chans[cStart + k];
                        int sym = decodeSymbol(bs, fam, ch, ch.corr[i]);
                        ch.corr[i + 1] = sym;
                        int sh = chShift[cStart + k];
                        int a = readSample(left, sh, fam.bpc);
                        int b = readSample(up, sh, fam.bpc);
                        int pred = (a + b) >>> 1;
                        px = writeSample(px, sh, (fam.xlatL2U[sym] + pred) & fam.bpcMask, fam.bpc);
                    }
                    if (setAlphaFf) px |= 0xFF000000;
                    outArgb[curOff + i] = px;
                }
            }

            if (!triggeredRle) {
                st.waitcnt = stopidx - end;
                return;
            }

            st.waitcnt = stopidx - i;
            runIndex = i;
            int runLen = decodeRun(bs, st, end - i);
            int runEnd = i + runLen;
            for (; i < runEnd; i++) {
                int src = outArgb[curOff + i - 1];
                if (isRgbPlane) {
                    outArgb[curOff + i] = setAlphaFf ? (src | 0xFF000000)
                            : ((outArgb[curOff + i] & 0xFF000000) | (src & 0x00FFFFFF));
                } else {
                    int val = (src >>> singleShift) & 0xFF;
                    outArgb[curOff + i] = (outArgb[curOff + i] & ~(0xFF << singleShift)) | (val << singleShift);
                }
            }
            if (i == end) {
                return;
            }
            stopidx = i + st.waitcnt;
        }
    }

    private static void uncompressRow0(
            BitReader bs, Family fam, State st, Chan[] chans,
            int cStart, int cCount, int[] chShift, boolean setAlphaFf,
            int width, int[] outArgb, int rowOff) throws CodecException {
        int pos = 0;
        int rem = width;
        while (st.wmidx < WMIMAX && st.wmileft <= rem) {
            if (st.wmileft > 0) {
                uncompressRow0Seg(bs, fam, st, chans, cStart, cCount, chShift, setAlphaFf,
                        pos, pos + st.wmileft, outArgb, rowOff);
                pos += st.wmileft;
                rem -= st.wmileft;
            }
            st.wmidx++;
            st.setTrigger();
            st.wmileft = WMINEXT;
        }
        if (rem > 0) {
            uncompressRow0Seg(bs, fam, st, chans, cStart, cCount, chShift, setAlphaFf,
                    pos, pos + rem, outArgb, rowOff);
            if (st.wmidx < WMIMAX) {
                st.wmileft -= rem;
            }
        }
    }

    private static void uncompressRow(
            BitReader bs, Family fam, State st, Chan[] chans,
            int cStart, int cCount, int[] chShift,
            boolean isRgbPlane, boolean setAlphaFf,
            int width, int[] outArgb, int prevOff, int curOff) throws CodecException {
        int pos = 0;
        int rem = width;
        while (st.wmidx < WMIMAX && st.wmileft <= rem) {
            if (st.wmileft > 0) {
                uncompressRowSeg(bs, fam, st, chans, cStart, cCount, chShift,
                        isRgbPlane, setAlphaFf, outArgb, prevOff, curOff, pos, pos + st.wmileft);
                pos += st.wmileft;
                rem -= st.wmileft;
            }
            st.wmidx++;
            st.setTrigger();
            st.wmileft = WMINEXT;
        }
        if (rem > 0) {
            uncompressRowSeg(bs, fam, st, chans, cStart, cCount, chShift,
                    isRgbPlane, setAlphaFf, outArgb, prevOff, curOff, pos, pos + rem);
            if (st.wmidx < WMIMAX) {
                st.wmileft -= rem;
            }
        }
    }

    public static void decode(
            byte[] blob, int off, int len,
            int expectedW, int expectedH,
            int[] outArgb, boolean[] outHasAlpha) throws CodecException {
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = false;
        }
        if (blob == null || outArgb == null || off < 0 || len < 0 || off + len > blob.length) {
            throw new CodecException(CodecException.INVALID_FORMAT, "invalid QUIC arguments");
        }
        if (expectedW <= 0 || expectedH <= 0 || expectedW > MAX_DIM || expectedH > MAX_DIM
                || expectedW > (Integer.MAX_VALUE / 4)) {
            throw new CodecException(CodecException.OVERFLOW, "QUIC dimensions invalid");
        }
        if (((long) expectedW) * ((long) expectedH) > outArgb.length) {
            throw new CodecException(CodecException.OUT_OF_BOUNDS, "QUIC output buffer too small");
        }
        if (len < 24) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC blob too short");
        }
        int magic = SpiceProto.getI32LE(blob, off);
        int version = SpiceProto.getI32LE(blob, off + 4);
        int qtype = SpiceProto.getI32LE(blob, off + 8);
        long wU = SpiceProto.getU32LE(blob, off + 12);
        long hU = SpiceProto.getU32LE(blob, off + 16);
        if (magic != QUIC_MAGIC_LE || version != QUIC_VERSION_0 || wU != expectedW || hU != expectedH) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC header mismatch");
        }

        int nChannels;
        int bpc = 8;
        switch (qtype) {
            case TYPE_GRAY: nChannels = 1; bpc = 8; break;
            case TYPE_RGB16: nChannels = 3; bpc = 5; break;
            case TYPE_RGB24:
            case TYPE_RGB32: nChannels = 3; bpc = 8; break;
            case TYPE_RGBA: nChannels = 4; bpc = 8; break;
            default:
                throw new CodecException(CodecException.UNSUPPORTED, "unsupported QUIC type: " + qtype);
        }

        Family fam = (bpc == 5) ? FAM_5 : FAM_8;
        Chan[] chans = new Chan[nChannels];
        for (int c = 0; c < nChannels; c++) {
            chans[c] = new Chan(bpc, expectedW);
        }
        State rgbState = new State();
        BitReader bs = new BitReader(blob, off + 20, len - 20);

        /* ARGB bit shifts: B=0, G=8, R=16, A=24 */
        int[] chShift = { (qtype == TYPE_GRAY) ? 0 : 16, 8, 0, 24 };
        int w = expectedW;
        int h = expectedH;

        if (qtype == TYPE_GRAY) {
            chans[0].corr[0] = 0;
            uncompressRow0(bs, fam, chans[0].state, chans, 0, 1, chShift, true, w, outArgb, 0);
            for (int y = 1; y < h; y++) {
                chans[0].corr[0] = chans[0].corr[1];
                uncompressRow(bs, fam, chans[0].state, chans, 0, 1, chShift, false, true, w,
                        outArgb, (y - 1) * w, y * w);
            }
            int total = w * h;
            for (int i = 0; i < total; i++) {
                int g = outArgb[i] & 0xFF;
                outArgb[i] = 0xFF000000 | (g << 16) | (g << 8) | g;
            }
        } else if (qtype == TYPE_RGBA) {
            chans[0].corr[0] = 0;
            chans[1].corr[0] = 0;
            chans[2].corr[0] = 0;
            uncompressRow0(bs, fam, rgbState, chans, 0, 3, chShift, false, w, outArgb, 0);
            chans[3].corr[0] = 0;
            uncompressRow0(bs, fam, chans[3].state, chans, 3, 1, chShift, false, w, outArgb, 0);
            for (int y = 1; y < h; y++) {
                chans[0].corr[0] = chans[0].corr[1];
                chans[1].corr[0] = chans[1].corr[1];
                chans[2].corr[0] = chans[2].corr[1];
                uncompressRow(bs, fam, rgbState, chans, 0, 3, chShift, true, false, w,
                        outArgb, (y - 1) * w, y * w);
                chans[3].corr[0] = chans[3].corr[1];
                uncompressRow(bs, fam, chans[3].state, chans, 3, 1, chShift, false, false, w,
                        outArgb, (y - 1) * w, y * w);
            }
        } else {
            chans[0].corr[0] = 0;
            chans[1].corr[0] = 0;
            chans[2].corr[0] = 0;
            uncompressRow0(bs, fam, rgbState, chans, 0, 3, chShift, true, w, outArgb, 0);
            for (int y = 1; y < h; y++) {
                chans[0].corr[0] = chans[0].corr[1];
                chans[1].corr[0] = chans[1].corr[1];
                chans[2].corr[0] = chans[2].corr[1];
                uncompressRow(bs, fam, rgbState, chans, 0, 3, chShift, true, true, w,
                        outArgb, (y - 1) * w, y * w);
            }
        }

        if (bs.bitsConsumed > bs.totalBits) {
            throw new CodecException(CodecException.INVALID_FORMAT, "QUIC stream overrun");
        }
        if (outHasAlpha != null && outHasAlpha.length > 0) {
            outHasAlpha[0] = (qtype == TYPE_RGBA);
        }
    }
}
