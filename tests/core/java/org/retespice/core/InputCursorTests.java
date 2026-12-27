/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.IOException;
import java.util.Arrays;

import org.retespice.core.codec.CodecException;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.input.ImeTextBridge;
import org.retespice.core.input.SystemShortcuts;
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
        testSystemShortcuts(c);
        testTapThenDrag(c);
        testFitFillsMargins(c);
        testFreePlacement(c);
        testBoxOnDisplayEdge(c);
        testKeyboardHeightAfterTurn(c);
        testViewportLayoutAndSnap(c);
        testCursorLargeCacheAndInputPacing(c);
        testEvdevHangulAndImeTextBridge(c);
        testFourChannelMockSession(c);
    }

    /** 480x800 turned to 800x480 and back; the viewer window and the probe window follow in any order. */
    private static void testKeyboardHeightAfterTurn(DisplayCodecTests.Checker c) {
        for (int first = 0; first < 2; first++) {
            String order = first == 0 ? "probe first: " : "viewer first: ";
            KeyboardHeight k = new KeyboardHeight();
            c.checkEq(order + "no keyboard", 0, k.measure(480, 800, 800, 480, 800, 0));
            c.checkEq(order + "keyboard", 300, k.measure(480, 800, 500, 480, 500, 0));
            c.checkEq(order + "keyboard closed", 0, k.measure(480, 800, 800, 480, 800, 0));
            k.forget();
            if (first == 0) k.measure(480, 800, 480, 800, 480, 0);
            else k.measure(800, 480, 800, 480, 800, 0);
            c.checkEq(order + "no keyboard after the turn", 0, k.measure(800, 480, 480, 800, 480, 0));
            c.checkEq(order + "keyboard after the turn", 200, k.measure(800, 480, 280, 800, 280, 0));
            k.forget();
            if (first == 0) k.measure(800, 480, 500, 480, 500, 0);
            else k.measure(480, 800, 280, 800, 280, 0);
            c.checkEq(order + "keyboard open while turning back", 300, k.measure(480, 800, 500, 480, 500, 0));
        }
        // As seen on Android 10: only the probe is late.
        KeyboardHeight late = new KeyboardHeight();
        late.measure(480, 800, 800, 480, 800, 0);
        late.forget();
        late.measure(800, 480, 800, 800, 480, 0);
        c.checkEq("probe late: no keyboard after the turn", 0, late.measure(800, 480, 480, 800, 480, 0));
        late.forget();
        late.measure(480, 800, 480, 480, 800, 0);
        c.checkEq("probe late: no keyboard after turning back", 0, late.measure(480, 800, 800, 480, 800, 0));
        c.checkEq("below a cutout", 0, new KeyboardHeight().measure(480, 800, 760, 480, 800, 40));
        c.checkEq("a navigation bar is no keyboard", 0, new KeyboardHeight().measure(480, 800, 728, 480, 728, 0));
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

    private static void testSystemShortcuts(DisplayCodecTests.Checker c) {
        int alt = 0x12, ctrl = 0x3000, shift = 0x41, meta = 0x30000;
        c.check("system: Alt+Tab", SystemShortcuts.isTaken(61, alt) && SystemShortcuts.isTaken(61, alt | shift));
        c.check("system: Tab alone stays", !SystemShortcuts.isTaken(61, 0) && !SystemShortcuts.isTaken(61, shift));
        c.check("system: Windows key", SystemShortcuts.isTaken(117, 0) && SystemShortcuts.isTaken(118, 0));
        c.check("system: Windows key with a letter", SystemShortcuts.isTaken(32, meta));
        c.check("system: Alt+F4, Alt+Esc, Ctrl+Esc, Ctrl+Alt+Del", SystemShortcuts.isTaken(134, alt)
                && SystemShortcuts.isTaken(111, alt) && SystemShortcuts.isTaken(111, ctrl)
                && SystemShortcuts.isTaken(112, alt | ctrl));
        c.check("system: Ctrl+Space", SystemShortcuts.isTaken(62, ctrl));
        c.check("system: Print Screen", SystemShortcuts.isTaken(120, 0));
        c.check("system: typing stays with the input method", !SystemShortcuts.isTaken(29, 0)
                && !SystemShortcuts.isTaken(29, shift) && !SystemShortcuts.isTaken(62, shift)
                && !SystemShortcuts.isTaken(31, ctrl) && !SystemShortcuts.isTaken(57, alt));
        c.check("system: Home, Back, volume and power stay", !SystemShortcuts.isTaken(3, 0)
                && !SystemShortcuts.isTaken(4, 0) && !SystemShortcuts.isTaken(24, 0) && !SystemShortcuts.isTaken(26, 0));
    }

    /** Auto inside margins: the guest gets the size of the area, and the picture leaves no bars. */
    private static void testFitFillsMargins(DisplayCodecTests.Checker c) {
        ViewportMath.Insets margins = new ViewportMath.Insets(30, 60, 30, 78);
        int[][] windows = { { 1920, 1080 }, { 1080, 1920 }, { 1366, 768 } };
        for (int[] w : windows) {
            ViewportMath.RectI safe = ViewportMath.computeSafeViewport(w[0], w[1], margins);
            ViewportMath.SizeI want = ViewportMath.computeAutoResizeTarget(w[0], w[1], margins, null);
            c.check("auto: request is the area inside the margins " + w[0], want.width == w[0] - 60 && want.height == w[1] - 138);
            ViewportMath.RectI dst = ViewportMath.computeViewerLayout(
                    "auto_resize", safe, want.width & ~7, want.height & ~7, 1f, 0f, 0f).dstRect;
            c.check("auto: a size rounded by the guest still fills the area " + w[0], dst.left == safe.left
                    && dst.top == safe.top && dst.right == safe.right && dst.bottom == safe.bottom);
        }
        ViewportMath.RectI safe = ViewportMath.computeSafeViewport(1920, 1080, margins);
        ViewportMath.RectI dst = ViewportMath.computeViewerLayout("fit", safe, 1024, 768, 1f, 0f, 0f).dstRect;
        c.check("fit: a guest that keeps its size keeps its shape", dst.height() == safe.height()
                && Math.abs(dst.width() - safe.height() * 4 / 3) <= 1);
        ViewportMath.SizeI small = ViewportMath.fitGuestSize(new ViewportMath.SizeI(320, 480));
        c.check("auto: a very small display gets a usable desktop of its shape", small.width == 600 && small.height == 900);
        ViewportMath.SizeI same = ViewportMath.fitGuestSize(new ViewportMath.SizeI(974, 1678));
        c.check("auto: other displays get their exact size", same.width == 974 && same.height == 1678);
        org.retespice.core.config.GlobalSettings s = new org.retespice.core.config.GlobalSettings();
        s.scaleMode = "auto_resize";
        s.normalize();
        c.check("auto: the saved mode is kept", "auto_resize".equals(s.scaleMode));
    }

    private static void testTapThenDrag(DisplayCodecTests.Checker c) {
        TapThenDrag t = new TapThenDrag();
        c.check("tap-drag: first press pans", !t.onDown(1000L));
        t.onUp(true, 1100L);
        c.check("tap-drag: a drag is not a tap", !t.onDown(1200L));
        t.onUp(false, 1250L);
        c.check("tap-drag: second press moves", t.onDown(1250L + TapThenDrag.TAP_MS));
        t.onUp(true, 2000L);
        c.check("tap-drag: only once", !t.onDown(2100L));
        t.onUp(false, 2150L);
        c.check("tap-drag: too slow for a double tap", !t.onDown(2151L + TapThenDrag.TAP_MS));
        t.onUp(false, 2600L);
        t.onDown(2700L);
        c.check("tap-drag: not armed before the second tap ends", !t.isArmed(2700L));
        t.onUp(false, 2750L);
        c.check("tap-drag: armed after a double tap", t.isArmed(2750L));
        c.check("tap-drag: a later press moves", t.onDown(2750L + TapThenDrag.ARMED_MS));
        t.onUp(false, 6000L);
        c.check("tap-drag: armed time ends", !t.isArmed(9001L) && !t.onDown(9001L));
        t.onUp(false, 9050L);
        t.cancel();
        c.check("tap-drag: cancel forgets the tap", !t.onDown(9100L));
    }

    private static void testFreePlacement(DisplayCodecTests.Checker c) {
        ViewportMath.RectI area = new ViewportMath.RectI(100, 50, 1100, 650);
        int[] at = new int[2];
        int[] saved = new int[2];
        ViewportMath.placeInArea(0, 1000, area, 48, 48, at);
        c.checkEq("place in area left", 100, at[0]);
        c.checkEq("place in area bottom", 602, at[1]);
        ViewportMath.positionInArea(576, 326, area, 48, 48, saved);
        c.checkEq("position in area x", 500, saved[0]);
        c.checkEq("position in area y", 500, saved[1]);
        ViewportMath.positionInArea(-40, 9000, area, 48, 48, saved);
        c.checkEq("position clamped x", 0, saved[0]);
        c.checkEq("position clamped y", 1000, saved[1]);
        ViewportMath.placeInArea(1000, 1000, new ViewportMath.RectI(0, 0, 30, 20), 48, 48, at);
        c.check("area smaller than the button", at[0] == 0 && at[1] == 0);
    }

    private static void testBoxOnDisplayEdge(DisplayCodecTests.Checker c) {
        // Guard bands move the guest screen, never the box.
        ViewportMath.RectI display = new ViewportMath.RectI(0, 0, 1000, 600);
        int[] xy = new int[2];
        ViewportMath.placeFloatingBox("top", 900, display, 96, 48, 0, xy);
        c.checkEq("box top flush", 0, xy[1]);
        ViewportMath.placeFloatingBox("bottom", 1000, display, 96, 48, 0, xy);
        c.checkEq("box bottom flush", 552, xy[1]);
        c.checkEq("box bottom right corner", 904, xy[0]);
        ViewportMath.placeFloatingBox("left", 500, display, 48, 96, 0, xy);
        c.checkEq("box left flush", 0, xy[0]);
        ViewportMath.placeFloatingBox("right", 500, display, 48, 96, 0, xy);
        c.checkEq("box right flush", 952, xy[0]);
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

        // 2-cell Floating Box (96x48 horizontal on top, 48x96 vertical on right)
        ViewportMath.FloatingPlacement fpTop2 = ViewportMath.snapFloatingBox(500, 60, safe, 96, 48);
        c.checkEq("2-cell snap top", "top", fpTop2.edge);
        ViewportMath.placeFloatingBox("top", 1000, safe, 96, 48, 4, fxy);
        c.checkEq("2-cell top right X", 900, fxy[0]);
        ViewportMath.placeFloatingBox("right", 500, safe, 48, 96, 4, fxy);
        c.checkEq("2-cell right X", 948, fxy[0]);

        // Non-shrinking IME pan: portrait guest 1080x2308 on 1080x2308 with 850px IME
        ViewportMath.RectI portVp = new ViewportMath.RectI(0, 0, 1080, 2308);
        ViewportMath.ViewerLayout portClosed = ViewportMath.computeViewerLayout("fit", portVp, 1080, 2308, 1.0f, 0f, 0f, 0);
        ViewportMath.ViewerLayout portIme0 = ViewportMath.computeViewerLayout("fit", portVp, 1080, 2308, 1.0f, 0f, 0f, 850);
        c.checkEq("IME portrait no shrink W", portClosed.dstRect.width(), portIme0.dstRect.width());
        c.checkEq("IME portrait pan0 srcT", 0, portIme0.srcRect.top);
        c.checkEq("IME portrait scrollMaxY", 850, portIme0.scrollMaxY);
        ViewportMath.ViewerLayout portImeMax = ViewportMath.computeViewerLayout("fit", portVp, 1080, 2308, 1.0f, 0f, 850f, 850);
        c.checkEq("IME portrait max dstB", 1458, portImeMax.dstRect.bottom);
        c.checkEq("IME portrait max srcB", 2308, portImeMax.srcRect.bottom);
        int[] pxy = new int[2];
        c.check("mapViewToGuest IME bottom row", ViewportMath.mapViewToGuest(540, 1457, portImeMax, 1080, 2308, pxy));
        c.check("mapViewToGuest IME gy near bottom", pxy[1] >= 2306);

        // Non-shrinking IME pan: landscape guest 1920x1080 on 1080x2308 with 850px IME
        ViewportMath.ViewerLayout landClosed = ViewportMath.computeViewerLayout("fit", portVp, 1920, 1080, 1.0f, 0f, 0f, 0);
        ViewportMath.ViewerLayout landIme0 = ViewportMath.computeViewerLayout("fit", portVp, 1920, 1080, 1.0f, 0f, 0f, 850);
        c.checkEq("IME landscape no shrink W", landClosed.dstRect.width(), landIme0.dstRect.width());
        c.checkEq("IME landscape no shrink H", landClosed.dstRect.height(), landIme0.dstRect.height());
        c.checkEq("IME landscape pan0 no jump T", landClosed.dstRect.top, landIme0.dstRect.top);
        c.checkEq("IME landscape scrollMaxY", 850, landIme0.scrollMaxY);
        ViewportMath.ViewerLayout landImeMax = ViewportMath.computeViewerLayout("fit", portVp, 1920, 1080, 1.0f, 0f, 850f, 850);
        c.checkEq("IME landscape max dstT", 0, landImeMax.dstRect.top);
        c.checkEq("IME landscape max dstH unchanged", landClosed.dstRect.height(), landImeMax.dstRect.height());
    }

    private static void testCursorLargeCacheAndInputPacing(DisplayCodecTests.Checker c) throws Exception {
        // Cache 200 distinct cursors and ensure cursor #1 is still cached (MAX_CACHE_SLOTS >= 2048)
        CursorState cs = new CursorState();
        for (int i = 1; i <= 200; i++) {
            byte[] set = new byte[5 + 19 + 4];
            set[4] = 1; // visible
            SpiceProto.putU16LE(set, 5, SpiceProto.CURSOR_FLAG_CACHE_ME);
            SpiceProto.putU64LE(set, 7, (long) i);
            set[15] = SpiceProto.CURSOR_TYPE_ALPHA;
            SpiceProto.putU16LE(set, 16, 1);
            SpiceProto.putU16LE(set, 18, 1);
            SpiceProto.putI32LE(set, 24, 0xFF000000 | i);
            cs.handleMsg(SpiceProto.MSG_CURSOR_SET, set);
        }
        c.checkEq("cursor cache holds 200 entries", 200, cs.cacheSize());
        byte[] ref = new byte[5 + 19];
        ref[4] = 1;
        SpiceProto.putU16LE(ref, 5, SpiceProto.CURSOR_FLAG_FROM_CACHE);
        SpiceProto.putU64LE(ref, 7, 1L);
        cs.handleMsg(SpiceProto.MSG_CURSOR_SET, ref);
        c.checkEq("cursor #1 still found from cache", 0xFF000001, cs.current.pixels[0]);

        // InputsState.shouldRequestClientMouseOnce deduplication
        InputsState ist = new InputsState();
        long both = SpiceProto.MOUSE_MODE_SERVER | SpiceProto.MOUSE_MODE_CLIENT;
        c.check("request client mouse once first true", ist.shouldRequestClientMouseOnce(both, SpiceProto.MOUSE_MODE_SERVER));
        c.check("request client mouse once second false", !ist.shouldRequestClientMouseOnce(both, SpiceProto.MOUSE_MODE_SERVER));
        c.check("request client mouse resets when already client", !ist.shouldRequestClientMouseOnce(both, SpiceProto.MOUSE_MODE_CLIENT));
        c.check("request client mouse true again after mode change back to server",
                ist.shouldRequestClientMouseOnce(both, SpiceProto.MOUSE_MODE_SERVER));

        // MotionCoalescer: position overwrite, relative delta accumulation
        InputsState.MotionCoalescer mc = new InputsState.MotionCoalescer();
        c.check("coalescer initially empty", !mc.hasPending());
        mc.enqueuePosition(10, 20, 0);
        mc.enqueuePosition(150, 250, 1);
        mc.enqueueMotion(3, -4);
        mc.enqueueMotion(-1, 10);
        c.check("coalescer has pending", mc.hasPending());
        int[] p3 = new int[3];
        int[] m2 = new int[2];
        c.check("coalescer takePosition", mc.takePosition(p3));
        c.checkEq("coalescer latest posX", 150, p3[0]);
        c.checkEq("coalescer latest posY", 250, p3[1]);
        c.checkEq("coalescer latest displayId", 1, p3[2]);
        c.check("coalescer takeMotion", mc.takeMotion(m2));
        c.checkEq("coalescer sum dx", 2, m2[0]);
        c.checkEq("coalescer sum dy", 6, m2[1]);
        c.check("coalescer empty after drain", !mc.hasPending());

        // Floating transparent keyboard (occludedBottom == 0) draws full screen unobstructed
        ViewportMath.RectI safe = new ViewportMath.RectI(0, 0, 1080, 1920);
        ViewportMath.ViewerLayout vlFloat = ViewportMath.computeViewerLayout("fit", safe, 1920, 1080, 1.0f, 0f, 0f, 0);
        c.checkEq("floating kb full dstW", 1080, vlFloat.dstRect.width());
        c.checkEq("floating kb full srcH", 1080, vlFloat.srcRect.height());
        c.checkEq("floating kb no scrollY", 0, vlFloat.scrollMaxY);

        // Semi-transparent bottom keyboard (occludedBottom = 700, panY = 0) still draws full screen behind keyboard
        ViewportMath.ViewerLayout vlSemi = ViewportMath.computeViewerLayout("fit", safe, 1080, 1920, 1.0f, 0f, 0f, 700);
        c.checkEq("semi-transparent kb dst bottom full", 1920, vlSemi.dstRect.bottom);
        c.checkEq("semi-transparent kb dst top 0", 0, vlSemi.dstRect.top);
        c.checkEq("semi-transparent kb src full height", 1920, vlSemi.srcRect.height());
        c.checkEq("semi-transparent kb scrollable", 700, vlSemi.scrollMaxY);

        // MonPeek-style local crosshair cursor color precedence: middle > right > left > idle
        c.checkEq("crosshair idle -> red",
                CursorState.CROSSHAIR_COLOR_IDLE, CursorState.crosshairColorForButtons(0));
        c.checkEq("crosshair left -> green",
                CursorState.CROSSHAIR_COLOR_LEFT,
                CursorState.crosshairColorForButtons(SpiceProto.MOUSE_BUTTON_MASK_LEFT));
        c.checkEq("crosshair right beats left -> blue",
                CursorState.CROSSHAIR_COLOR_RIGHT,
                CursorState.crosshairColorForButtons(
                        SpiceProto.MOUSE_BUTTON_MASK_LEFT | SpiceProto.MOUSE_BUTTON_MASK_RIGHT));
        c.checkEq("crosshair middle beats right+left -> yellow",
                CursorState.CROSSHAIR_COLOR_MIDDLE,
                CursorState.crosshairColorForButtons(
                        SpiceProto.MOUSE_BUTTON_MASK_LEFT
                                | SpiceProto.MOUSE_BUTTON_MASK_RIGHT
                                | SpiceProto.MOUSE_BUTTON_MASK_MIDDLE));
    }

    private static void testEvdevHangulAndImeTextBridge(DisplayCodecTests.Checker c) {
        // evdev scancodes -> XT Set 1 (physical keyboards & ReteKey Remote Desktop Mode)
        c.checkEq("evdev ESC", XtScancode.ESC, XtScancode.evdevScanCodeToXt(1));
        c.checkEq("evdev A", 0x1E, XtScancode.evdevScanCodeToXt(30));
        c.checkEq("evdev F12", 0x58, XtScancode.evdevScanCodeToXt(88));
        c.checkEq("evdev LCTRL", XtScancode.LCTRL, XtScancode.evdevScanCodeToXt(29));
        c.checkEq("evdev LSHIFT", XtScancode.LSHIFT, XtScancode.evdevScanCodeToXt(42));
        c.checkEq("evdev LALT", XtScancode.LALT, XtScancode.evdevScanCodeToXt(56));
        c.checkEq("evdev RCTRL (ReteKey Hanja)", XtScancode.RCTRL, XtScancode.evdevScanCodeToXt(97));
        c.checkEq("evdev RALT (ReteKey Hangul)", XtScancode.RALT, XtScancode.evdevScanCodeToXt(100));
        c.checkEq("evdev HANGEUL", XtScancode.RALT, XtScancode.evdevScanCodeToXt(122));
        c.checkEq("evdev HANJA", XtScancode.RCTRL, XtScancode.evdevScanCodeToXt(123));
        c.checkEq("evdev UP", XtScancode.UP, XtScancode.evdevScanCodeToXt(103));
        c.checkEq("evdev DOWN", XtScancode.DOWN, XtScancode.evdevScanCodeToXt(108));
        c.checkEq("evdev LEFT", XtScancode.LEFT, XtScancode.evdevScanCodeToXt(105));
        c.checkEq("evdev RIGHT", XtScancode.RIGHT, XtScancode.evdevScanCodeToXt(106));
        c.checkEq("evdev DELETE", XtScancode.DELETE, XtScancode.evdevScanCodeToXt(111));
        c.checkEq("evdev LWIN", XtScancode.LWIN, XtScancode.evdevScanCodeToXt(125));
        c.checkEq("evdev MENU", XtScancode.MENU, XtScancode.evdevScanCodeToXt(127));
        c.checkEq("evdev PAUSE", XtScancode.PAUSE, XtScancode.evdevScanCodeToXt(119));
        c.checkEq("evdev unknown 0", 0, XtScancode.evdevScanCodeToXt(0));
        c.check("isModifierXt LCTRL", XtScancode.isModifierXt(XtScancode.LCTRL));
        c.check("isModifierXt RALT", XtScancode.isModifierXt(XtScancode.RALT));
        c.check("isModifierXt not A", !XtScancode.isModifierXt(0x1E));

        // 2-Beolsik Hangul decomposition
        c.checkEq("2B 한글", "gksrmf", XtScancode.hangulTo2BeolsikAscii("\uD55C\uAE00"));
        c.checkEq("2B 쌍", "Tkd", XtScancode.hangulTo2BeolsikAscii("\uC30D"));
        c.checkEq("2B 과", "rhk", XtScancode.hangulTo2BeolsikAscii("\uACFC"));
        c.checkEq("2B 닭", "ekfr", XtScancode.hangulTo2BeolsikAscii("\uB2ED"));
        c.checkEq("2B compat ㄱㅏ", "rk", XtScancode.hangulTo2BeolsikAscii("\u3131\u314F"));
        c.checkEq("2B mixed 안녕 hi", "dkssud hi", XtScancode.hangulTo2BeolsikAscii("\uC548\uB155 hi"));

        // InputTracker.isKeyDown
        InputTracker tr = new InputTracker();
        tr.onKey(0x1E, true);
        tr.onKey(XtScancode.RALT, true);
        tr.onKey(XtScancode.PAUSE, true);
        c.check("tracker isKeyDown A", tr.isKeyDown(0x1E));
        c.check("tracker isKeyDown RALT", tr.isKeyDown(XtScancode.RALT));
        c.check("tracker isKeyDown PAUSE", tr.isKeyDown(XtScancode.PAUSE));
        c.check("tracker not down LCTRL", !tr.isKeyDown(XtScancode.LCTRL));
        tr.onKey(XtScancode.RALT, false);
        c.check("tracker RALT released", !tr.isKeyDown(XtScancode.RALT));

        // ImeTextBridge state machine tests
        final StringBuilder log = new StringBuilder();
        final String[] preview = new String[] { "" };
        ImeTextBridge bridge = new ImeTextBridge(new ImeTextBridge.Sink() {
            @Override public void sendAscii(String ascii) { log.append("A[").append(ascii).append(']'); }
            @Override public void sendNonAscii(String text) { log.append("U[").append(text).append(']'); }
            @Override public void sendBackspaces(int count) { log.append("BS(").append(count).append(')'); }
            @Override public void sendForwardDeletes(int count) { log.append("DEL(").append(count).append(')'); }
            @Override public void sendEnter() { log.append("ENT"); }
            @Override public void onComposingPreviewChanged(String p) { preview[0] = p; }
        });

        // 1. Live ASCII composition minimal diff
        bridge.onSetComposingText("h");
        bridge.onSetComposingText("he");
        bridge.onSetComposingText("hel");
        bridge.onCommitText("hello ");
        c.checkEq("IME live ASCII diff", "A[h]A[e]A[l]A[lo ]", log.toString());
        log.setLength(0);

        // 2. ASCII autocorrect: teh -> the (2 backspaces + "he")
        bridge.onSetComposingText("teh");
        bridge.onCommitText("the");
        c.checkEq("IME ASCII autocorrect", "A[teh]BS(2)A[he]", log.toString());
        log.setLength(0);

        // 3. Korean composing -> commit -> finishComposing (no dropped last syllable)
        bridge.onSetComposingText("\u3147");
        bridge.onSetComposingText("\uC544");
        bridge.onSetComposingText("\uC548");
        c.checkEq("IME preview 안", "\uC548", preview[0]);
        bridge.onCommitText("\uC548");
        c.checkEq("IME preview cleared after commit", "", preview[0]);
        bridge.onSetComposingText("\u3134");
        bridge.onSetComposingText("\uB155");
        bridge.onFinishComposingText();
        c.checkEq("IME Korean compose+finish", "U[\uC548]U[\uB155]", log.toString());
        log.setLength(0);

        // 4. Mixed commit preserves exact order
        bridge.onCommitText("\uC548\uB155 world\n");
        c.checkEq("IME mixed order", "U[\uC548\uB155]A[ world\n]", log.toString());
        log.setLength(0);

        // 5. deleteSurrounding on empty buffer vs non-ASCII composing
        bridge.onDeleteSurrounding(1, 0);
        c.checkEq("IME delete empty -> BS(1)", "BS(1)", log.toString());
        log.setLength(0);
        bridge.onSetComposingText("\uC548");
        bridge.onDeleteSurrounding(1, 0);
        c.checkEq("IME delete composing no remote BS", "", log.toString());
        c.checkEq("IME delete composing cleared preview", "", preview[0]);

        // 6. Raw backspace consumes non-ASCII composing locally, passes through when empty
        bridge.onSetComposingText("\uC548");
        c.check("IME raw BS consumes composing", bridge.onRawBackspaceDown());
        c.check("IME raw BS empty passes through", !bridge.onRawBackspaceDown());

        // 7. EditorAction flushes composing then sends Enter
        bridge.onSetComposingText("\uC548");
        bridge.onEditorAction();
        c.checkEq("IME action flush+enter", "U[\uC548]ENT", log.toString());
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
