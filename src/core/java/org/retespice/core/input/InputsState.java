/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

import java.io.IOException;

import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Pure-Java SPICE Inputs channel state, wire encoders, and message senders.
 * Matches rubraspice/src/core/rs_inputs.c.
 */
public final class InputsState {

    public boolean initialized;
    public int serverModifiers;
    public int motionsInFlight;

    public static boolean shouldRequestClientMouse(long supportedModes, long currentMode) {
        return currentMode != SpiceProto.MOUSE_MODE_CLIENT
                && (supportedModes & SpiceProto.MOUSE_MODE_CLIENT) != 0L;
    }

    public void handleMsg(int msgType, byte[] body) {
        switch (msgType) {
            case SpiceProto.MSG_INPUTS_INIT:
                if (body == null || body.length < 2) return;
                serverModifiers = (body.length >= 4)
                        ? SpiceProto.getI32LE(body, 0)
                        : SpiceProto.getU16LE(body, 0);
                initialized = true;
                break;
            case SpiceProto.MSG_INPUTS_KEY_MODIFIERS:
                if (body == null || body.length < 2) return;
                serverModifiers = (body.length >= 4)
                        ? SpiceProto.getI32LE(body, 0)
                        : SpiceProto.getU16LE(body, 0);
                break;
            case SpiceProto.MSG_INPUTS_MOUSE_MOTION_ACK:
                motionsInFlight = (motionsInFlight >= 4) ? (motionsInFlight - 4) : 0;
                break;
            default:
                break;
        }
    }

    public static byte[] encodeKeyDown(int makeScancode) {
        byte[] out = new byte[4];
        SpiceProto.putI32LE(out, 0, makeScancode);
        return out;
    }

    public static byte[] encodeKeyUp(int makeScancode) {
        byte[] out = new byte[4];
        SpiceProto.putI32LE(out, 0, XtScancode.makeToBreak(makeScancode));
        return out;
    }

    public static byte[] encodeKeyModifiers(int modifiers) {
        byte[] out = new byte[2];
        SpiceProto.putU16LE(out, 0, modifiers & 0xFFFF);
        return out;
    }

    public static byte[] encodeMouseMotion(int dx, int dy, int buttons) {
        byte[] out = new byte[10];
        SpiceProto.putI32LE(out, 0, dx);
        SpiceProto.putI32LE(out, 4, dy);
        SpiceProto.putU16LE(out, 8, buttons & 0xFFFF);
        return out;
    }

    public static byte[] encodeMousePosition(int x, int y, int buttons, int displayId) {
        byte[] out = new byte[11];
        SpiceProto.putU32LE(out, 0, x & 0xFFFFFFFFL);
        SpiceProto.putU32LE(out, 4, y & 0xFFFFFFFFL);
        SpiceProto.putU16LE(out, 8, buttons & 0xFFFF);
        out[10] = (byte) (displayId & 0xFF);
        return out;
    }

    public static byte[] encodeMouseButton(int button, int buttons) {
        byte[] out = new byte[3];
        out[0] = (byte) (button & 0xFF);
        SpiceProto.putU16LE(out, 1, buttons & 0xFFFF);
        return out;
    }

    public static void sendKeyDown(SpiceChannel ch, int makeScancode) throws IOException {
        if (ch == null || makeScancode == 0) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_KEY_DOWN, encodeKeyDown(makeScancode));
    }

    public static void sendKeyUp(SpiceChannel ch, int makeScancode) throws IOException {
        if (ch == null || makeScancode == 0 || XtScancode.isMakeOnly(makeScancode)) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_KEY_UP, encodeKeyUp(makeScancode));
    }

    public static void sendKeyModifiers(SpiceChannel ch, int modifiers) throws IOException {
        if (ch == null) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_KEY_MODIFIERS, encodeKeyModifiers(modifiers));
    }

    public static void sendMouseMotion(SpiceChannel ch, int dx, int dy, int buttons) throws IOException {
        if (ch == null) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_MOUSE_MOTION, encodeMouseMotion(dx, dy, buttons));
    }

    public static void sendMousePosition(SpiceChannel ch, int x, int y, int buttons, int displayId)
            throws IOException {
        if (ch == null) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_MOUSE_POSITION, encodeMousePosition(x, y, buttons, displayId));
    }

    public static void sendMousePress(SpiceChannel ch, int button, int buttons) throws IOException {
        if (ch == null || button == SpiceProto.MOUSE_BUTTON_INVALID) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_MOUSE_PRESS, encodeMouseButton(button, buttons));
    }

    public static void sendMouseRelease(SpiceChannel ch, int button, int buttons) throws IOException {
        if (ch == null || button == SpiceProto.MOUSE_BUTTON_INVALID) return;
        ch.writeMsg(SpiceProto.MSGC_INPUTS_MOUSE_RELEASE, encodeMouseButton(button, buttons));
    }

    public static void sendCtrlAltDel(SpiceChannel ch) throws IOException {
        if (ch == null) return;
        int[] seq = { XtScancode.LCTRL, XtScancode.LALT, XtScancode.DELETE };
        for (int i = 0; i < seq.length; i++) {
            sendKeyDown(ch, seq[i]);
        }
        for (int i = seq.length - 1; i >= 0; i--) {
            sendKeyUp(ch, seq[i]);
        }
    }
}
