/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.IOException;
import java.util.Arrays;

import org.retespice.core.codec.CodecException;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.input.InputTracker;
import org.retespice.core.input.InputsState;
import org.retespice.core.input.XtScancode;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Comprehensive P3 unit & loopback integration tests for XtScancode, InputTracker,
 * InputsState, CursorState (all 7 formats + cache), ViewportMath P3 layout/snap helpers,
 * and a 4-channel (Main + Display + Inputs + Cursor) MockSpiceServer session.
 */
final class InputCursorTests {

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        testXtScancode(c);
        testInputTracker(c);
        testInputsEncodersAndState(c);
        testCursorAllFormatsAndCache(c);
        testViewportLayoutAndSnap(c);
        testFourChannelMockSession(c);
    }

    private static void testXtScancode(DisplayCodecTests.Checker c) {
        c.checkEq("XT make->break normal", 0x9E, XtScancode.makeToBreak(0x1E));
        c.checkEq("XT make->break E0", 0xD3E0, XtScancode.makeToBreak(XtScancode.DELETE));
        c.checkEq("XT make->break Pause", 0xC59DE1, XtScancode.makeToBreak(XtScancode.PAUSE));
        c.check("XT make-only 0xF2", XtScancode.isMakeOnly(0xF2));
        c.check("XT not make-only RALT", !XtScancode.isMakeOnly(XtScancode.RALT));

        // Korean Hangul / Hanja MUST map to RALT (0x38E0) / RCTRL (0x1DE0), NOT 0xF2/0xF1
        c.checkEq("Hangul (218) -> RALT", XtScancode.RALT, XtScancode.androidKeyCodeToXt(218));
        c.checkEq("Kana (214) -> RALT", XtScancode.RALT, XtScancode.androidKeyCodeToXt(214));
        c.checkEq("Language switch (204) -> RALT", XtScancode.RALT, XtScancode.androidKeyCodeToXt(204));
        c.checkEq("Hanja (215) -> RCTRL", XtScancode.RCTRL, XtScancode.androidKeyCodeToXt(215));
        c.checkEq("Zenkaku (211) -> RCTRL", XtScancode.RCTRL, XtScancode.androidKeyCodeToXt(211));

        c.checkEq("Esc (111)", XtScancode.ESC, XtScancode.androidKeyCodeToXt(111));
        c.checkEq("Arrow Up (19)", XtScancode.UP, XtScancode.androidKeyCodeToXt(19));
        c.checkEq("F10 (140)", 0x44, XtScancode.androidKeyCodeToXt(140));
        c.checkEq("A (29)", 0x1E, XtScancode.androidKeyCodeToXt(29));
        c.checkEq("ascii 'a'", 0x1E, XtScancode.asciiToKey('a'));
        c.checkEq("ascii 'A'", XtScancode.SHIFT_FLAG | 0x1E, XtScancode.asciiToKey('A'));
        c.checkEq("ascii '!'", XtScancode.SHIFT_FLAG | 0x02, XtScancode.asciiToKey('!'));
        c.checkEq("ascii '\\n'", XtScancode.ENTER, XtScancode.asciiToKey('\n'));
        c.checkEq("ascii non-ascii -> 0", 0, XtScancode.asciiToKey('\uAC00'));
    }

    private static void testInputTracker(DisplayCodecTests.Checker c) {
        InputTracker t = new InputTracker();
        t.onKey(0x1E, true);
        t.onKey(0x1E, true); // duplicate press idempotent
        t.onKey(XtScancode.DELETE, true);
        t.onKey(XtScancode.PAUSE, true);
        t.onKey(0xF2, true); // make-only ignored
        t.onMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
        t.onMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, true);
        t.onMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, false);

        c.checkEq("tracker buttons mask", SpiceProto.MOUSE_BUTTON_MASK_RIGHT, t.drainButtonsMask());
        c.checkEq("tracker buttons drained", 0, t.buttonsMask());

        int[] keys = t.drainKeys();
        c.checkEq("tracker drained 3 keys", 3, keys.length);
        Arrays.sort(keys);
        c.check("tracker has normal + ext + pause",
                keys[0] == 0x1E && keys[1] == XtScancode.DELETE && keys[2] == XtScancode.PAUSE);
        c.checkEq("tracker empty after drain", 0, t.drainKeys().length);
    }

    private static void testInputsEncodersAndState(DisplayCodecTests.Checker c) {
        byte[] kd = InputsState.encodeKeyDown(0x1E);
        c.checkEq("encodeKeyDown len", 4, kd.length);
        c.checkEq("encodeKeyDown val", 0x1E, SpiceProto.getI32LE(kd, 0));

        byte[] ku = InputsState.encodeKeyUp(XtScancode.DELETE);
        c.checkEq("encodeKeyUp E0 break", 0xD3E0, SpiceProto.getI32LE(ku, 0));

        byte[] mm = InputsState.encodeMouseMotion(-5, 12, SpiceProto.MOUSE_BUTTON_MASK_LEFT);
        c.checkEq("motion len", 10, mm.length);
        c.checkEq("motion dx", -5, SpiceProto.getI32LE(mm, 0));
        c.checkEq("motion dy", 12, SpiceProto.getI32LE(mm, 4));
        c.checkEq("motion btns", 1, SpiceProto.getU16LE(mm, 8));

        byte[] mp = InputsState.encodeMousePosition(320, 240, 2, 1);
        c.checkEq("position len", 11, mp.length);
        c.checkEq("position x", 320, SpiceProto.getI32LE(mp, 0));
        c.checkEq("position y", 240, SpiceProto.getI32LE(mp, 4));
        c.checkEq("position btns", 2, SpiceProto.getU16LE(mp, 8));
        c.checkEq("position displayId", 1, mp[10] & 0xFF);

        byte[] mb = InputsState.encodeMouseButton(SpiceProto.MOUSE_BUTTON_RIGHT, SpiceProto.MOUSE_BUTTON_MASK_RIGHT);
        c.checkEq("button len", 3, mb.length);
        c.checkEq("button code", SpiceProto.MOUSE_BUTTON_RIGHT, mb[0] & 0xFF);

        InputsState st = new InputsState();
        st.handleMsg(SpiceProto.MSG_INPUTS_INIT, new byte[] { 0x02, 0x00 });
        c.check("inputs init", st.initialized && st.serverModifiers == 2);
        st.motionsInFlight = 6;
        st.handleMsg(SpiceProto.MSG_INPUTS_MOUSE_MOTION_ACK, new byte[0]);
        c.checkEq("motion ack -4", 2, st.motionsInFlight);
        st.handleMsg(SpiceProto.MSG_INPUTS_MOUSE_MOTION_ACK, new byte[0]);
        c.checkEq("motion ack clamp 0", 0, st.motionsInFlight);

        c.check("req client mouse when server",
                InputsState.shouldRequestClientMouse(
                        SpiceProto.MOUSE_MODE_SERVER | SpiceProto.MOUSE_MODE_CLIENT, SpiceProto.MOUSE_MODE_SERVER));
        c.check("no req when already client",
                !InputsState.shouldRequestClientMouse(
                        SpiceProto.MOUSE_MODE_SERVER | SpiceProto.MOUSE_MODE_CLIENT, SpiceProto.MOUSE_MODE_CLIENT));
    }

    private static byte[] cursorMsg(int type, int w, int h, int hotX, int hotY, int flags, long unique, byte[] payload) {
        byte[] m = new byte[7 + 19 + payload.length];
        SpiceProto.putU16LE(m, 0, 10); // x
        SpiceProto.putU16LE(m, 2, 20); // y
        m[4] = 1; // visible
        SpiceProto.putU16LE(m, 5, flags);
        SpiceProto.putU64LE(m, 7, unique);
        m[15] = (byte) type;
        SpiceProto.putU16LE(m, 16, w);
        SpiceProto.putU16LE(m, 18, h);
        SpiceProto.putU16LE(m, 20, hotX);
        SpiceProto.putU16LE(m, 22, hotY);
        System.arraycopy(payload, 0, m, 24, payload.length);
        return m;
    }

    private static void testCursorAllFormatsAndCache(DisplayCodecTests.Checker c) throws Exception {
        CursorState st = new CursorState();

        // ALPHA 2x1 + CACHE_ME
        byte[] alpha = new byte[8];
        SpiceProto.putI32LE(alpha, 0, 0x80112233);
        SpiceProto.putI32LE(alpha, 4, 0xFFAABBCC);
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_ALPHA, 2, 1, 1, 0,
                SpiceProto.CURSOR_FLAG_CACHE_ME, 77L, alpha));
        c.check("ALPHA cursor decoded", st.visible && st.hasImage && st.current.pixels[0] == 0x80112233);
        c.checkEq("ALPHA cursor cached", 1, st.cacheSize());

        // MONO 2x1: px0 (and=0,xor=1)->white, px1 (and=1,xor=0)->transparent
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_MONO, 2, 1, 0, 0, 0, 2L,
                new byte[] { 0x40, (byte) 0x80 }));
        c.checkEq("MONO px0 white", 0xFFFFFFFF, st.current.pixels[0]);
        c.checkEq("MONO px1 transparent", 0, st.current.pixels[1]);

        // COLOR4 2x1
        byte[] c4 = new byte[1 + 64 + 1];
        c4[0] = 0x10; // px0=1, px1=0
        SpiceProto.putI32LE(c4, 1 + 4, 0x00123456);
        c4[65] = 0x40; // px1 transparent
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_COLOR4, 2, 1, 0, 0, 0, 3L, c4));
        c.checkEq("COLOR4 px0", 0xFF123456, st.current.pixels[0]);
        c.checkEq("COLOR4 px1 transp", 0, st.current.pixels[1]);

        // COLOR8 1x1
        byte[] c8 = new byte[1 + 1024 + 1];
        c8[0] = 5;
        SpiceProto.putI32LE(c8, 1 + 5 * 4, 0x00ABCDEF);
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_COLOR8, 1, 1, 0, 0, 0, 4L, c8));
        c.checkEq("COLOR8 px0", 0xFFABCDEF, st.current.pixels[0]);

        // COLOR16 1x1 (pure red 0x7C00)
        byte[] c16 = new byte[2 + 1];
        SpiceProto.putU16LE(c16, 0, 0x7C00);
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_COLOR16, 1, 1, 0, 0, 0, 5L, c16));
        c.checkEq("COLOR16 red", 0xFFFF0000, st.current.pixels[0]);

        // COLOR24 1x1
        byte[] c24 = new byte[] { 0x11, 0x22, 0x33, 0x00 };
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_COLOR24, 1, 1, 0, 0, 0, 6L, c24));
        c.checkEq("COLOR24 px0", 0xFF332211, st.current.pixels[0]);

        // COLOR32 1x1
        byte[] c32 = new byte[5];
        SpiceProto.putI32LE(c32, 0, 0x00445566);
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_COLOR32, 1, 1, 0, 0, 0, 7L, c32));
        c.checkEq("COLOR32 px0", 0xFF445566, st.current.pixels[0]);

        // FROM_CACHE hit
        st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(0, 0, 0, 0, 0,
                SpiceProto.CURSOR_FLAG_FROM_CACHE, 77L, new byte[0]));
        c.checkEq("FROM_CACHE restored ALPHA", 0x80112233, st.current.pixels[0]);

        // MOVE / HIDE / INVAL_ONE / INVAL_ALL / >256 reject
        st.handleMsg(SpiceProto.MSG_CURSOR_MOVE, new byte[] { 50, 0, 60, 0 });
        c.check("CURSOR_MOVE", st.visible && st.x == 50 && st.y == 60);
        st.handleMsg(SpiceProto.MSG_CURSOR_HIDE, new byte[0]);
        c.check("CURSOR_HIDE", !st.visible);

        byte[] inv1 = new byte[8];
        SpiceProto.putU64LE(inv1, 0, 77L);
        st.handleMsg(SpiceProto.MSG_CURSOR_INVAL_ONE, inv1);
        c.checkEq("CURSOR_INVAL_ONE", 0, st.cacheSize());

        boolean threw = false;
        try {
            st.handleMsg(SpiceProto.MSG_CURSOR_SET, cursorMsg(SpiceProto.CURSOR_TYPE_ALPHA, 300, 1, 0, 0, 0, 9L, new byte[0]));
        } catch (CodecException e) {
            threw = true;
        }
        c.check("CURSOR dim > 256 rejected", threw);
    }

    private static void testViewportLayoutAndSnap(DisplayCodecTests.Checker c) {
        ViewportMath.RectI safe = new ViewportMath.RectI(0, 40, 1000, 540); // 1000x500
        ViewportMath.ViewerLayout fit = ViewportMath.computeViewerLayout("fit", safe, 1000, 1000, 1.0f, 0f, 0f);
        c.checkEq("fit centered W", 500, fit.dstRect.width());
        c.checkEq("fit centered L", 250, fit.dstRect.left);

        ViewportMath.ViewerLayout zoomed = ViewportMath.computeViewerLayout("fit", safe, 1000, 500, 2.0f, 1000f, 500f);
        c.checkEq("zoom 2x scrollMaxX", 1000, zoomed.scrollMaxX);
        c.checkEq("zoom 2x scrollMaxY", 500, zoomed.scrollMaxY);
        c.checkEq("zoom 2x srcL", 500, zoomed.srcRect.left);
        c.checkEq("zoom 2x srcT", 250, zoomed.srcRect.top);

        int[] xy = new int[2];
        c.check("mapViewToGuest inside", ViewportMath.mapViewToGuest(500, 290, zoomed, 1000, 500, xy));
        c.checkEq("mapViewToGuest gx", 750, xy[0]);
        c.checkEq("mapViewToGuest gy", 375, xy[1]);
        c.check("mapViewToGuest outside", !ViewportMath.mapViewToGuest(0, 10, zoomed, 1000, 500, xy));

        ViewportMath.ViewerLayout one = ViewportMath.computeViewerLayout("1:1", safe, 1600, 800, 1.0f, 0f, 0f);
        c.checkEq("1:1 scrollMaxX", 600, one.scrollMaxX);
        c.checkEq("1:1 scrollMaxY", 300, one.scrollMaxY);

        ViewportMath.FloatingPlacement fpR = ViewportMath.snapFloatingBox(990, 290, safe, 48, 48);
        c.checkEq("snap right edge", "right", fpR.edge);
        int[] fxy = new int[2];
        ViewportMath.placeFloatingBox(fpR.edge, fpR.posPermille, safe, 48, 48, 4, fxy);
        c.checkEq("place right edge X", 948, fxy[0]);
    }

    private static void testFourChannelMockSession(DisplayCodecTests.Checker c) throws Exception {
        MockSpiceServer srv = new MockSpiceServer();
        srv.expectedPassword = "pw-p3";
        srv.enableDisplayChannel = true;
        srv.enableInputsAndCursor = true;
        srv.startFourChannelSession();

        SpiceChannel mainCh = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", srv.port(), 5000), 0);
        SpiceChannel dispCh = null;
        SpiceChannel inCh = null;
        SpiceChannel curCh = null;
        try {
            SpiceChannel.HandshakeOptions mo = new SpiceChannel.HandshakeOptions();
            mo.passwordChars = "pw-p3".toCharArray();
            mo.channelType = SpiceProto.CH_MAIN;
            mainCh.handshake(mo);
            SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
            byte[] body = mainCh.readMsg(hdr);
            final SpiceChannel.MainInit[] init = new SpiceChannel.MainInit[1];
            mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                    if (type == SpiceProto.MSG_MAIN_INIT) init[0] = SpiceChannel.parseMainInit(subBody);
                }
            });
            mainCh.sendAttachChannels();
            body = mainCh.readMsg(hdr);

            dispCh = openChannel(srv.port(), (int) init[0].sessionId, SpiceProto.CH_DISPLAY, "pw-p3");
            dispCh.sendDisplayInit(1, 1024 * 1024, 1, 256 * 1024);

            inCh = openChannel(srv.port(), (int) init[0].sessionId, SpiceProto.CH_INPUTS, "pw-p3");
            curCh = openChannel(srv.port(), (int) init[0].sessionId, SpiceProto.CH_CURSOR, "pw-p3");

            // Read INPUTS_INIT
            final InputsState ist = new InputsState();
            byte[] ib = inCh.readMsg(hdr);
            inCh.dispatchMsg(hdr, ib, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] subBody) { ist.handleMsg(type, subBody); }
            });
            c.check("live inputs init", ist.initialized && ist.serverModifiers == SpiceProto.MOD_NUM_LOCK);

            // Read CURSOR_INIT
            final CursorState cst = new CursorState();
            byte[] cb = curCh.readMsg(hdr);
            curCh.dispatchMsg(hdr, cb, new SpiceChannel.SubMsgHandler() {
                @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                    try { cst.handleMsg(type, subBody); } catch (CodecException e) { throw new IOException(e); }
                }
            });
            c.check("live cursor init", cst.visible && cst.hasImage && cst.current.width == 2);

            // Send key + mouse + releaseAll
            InputTracker tracker = new InputTracker();
            tracker.onKey(XtScancode.RALT, true);
            InputsState.sendKeyDown(inCh, XtScancode.RALT);
            InputsState.sendMousePosition(inCh, 100, 200, 0, 0);
            InputsState.sendMousePress(inCh, SpiceProto.MOUSE_BUTTON_LEFT, SpiceProto.MOUSE_BUTTON_MASK_LEFT);
            tracker.onMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
            tracker.releaseAll(inCh);

            srv.join(4000);
            c.check("4ch server ok", srv.serverFailure == null);
            c.checkEq("4ch server got RALT down", XtScancode.RALT, srv.lastKeyDown);
            c.checkEq("4ch server got RALT up via releaseAll", XtScancode.makeToBreak(XtScancode.RALT), srv.lastKeyUp);
            c.check("4ch server got mouse pos", srv.gotMousePos);
            c.check("4ch server got mouse press & release", srv.gotMousePress && srv.gotMouseRelease);
        } finally {
            if (curCh != null) curCh.close();
            if (inCh != null) inCh.close();
            if (dispCh != null) dispCh.close();
            mainCh.close();
            srv.close();
        }
    }

    private static SpiceChannel openChannel(int port, int sessionId, int chType, String pw) throws IOException {
        SpiceChannel ch = new SpiceChannel(SpiceChannel.openTcp("127.0.0.1", port, 5000),
                SpiceProto.defaultMaxMsgBytes(chType));
        SpiceChannel.HandshakeOptions o = new SpiceChannel.HandshakeOptions();
        o.connectionId = sessionId;
        o.channelType = chType;
        o.passwordChars = pw.toCharArray();
        o.useTls = false;
        ch.handshake(o);
        return ch;
    }
}
