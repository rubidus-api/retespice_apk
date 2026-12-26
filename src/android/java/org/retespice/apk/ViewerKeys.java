/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.os.Build;
import android.text.InputType;
import android.util.SparseBooleanArray;
import android.util.SparseIntArray;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import org.retespice.core.input.ImeTextBridge;
import org.retespice.core.input.SystemShortcuts;
import org.retespice.core.input.XtScancode;

/** Keys and typed text for the guest, from hardware, the soft keyboard and the key filter service. UI thread. */
final class ViewerKeys {

    interface Host {
        boolean isMenuOpen();
        void toggleMenu();
        void closeMenu();
        boolean isZoomMode();
        void setZoomMode(boolean enabled);
        boolean isImeOpen();
        void confirmDisconnect();
        boolean isDisconnected();
        /** System shortcuts belong to the guest now. */
        boolean wantsSystemKeys();
        /** A shortcut came from the key filter service, which Activity.onUserInteraction() does not see. */
        void onSystemKey();
        /** Text the keyboard has not finished; empty for none. From any thread. */
        void onComposing(String preview);
    }

    private static final int SYN_MOD_CTRL = 1;
    private static final int SYN_MOD_ALT = 2;
    private static final int SYN_MOD_SHIFT = 4;
    private static final int SYN_MOD_META = 8;

    private final SpiceSession session;
    private final Host host;
    /** Modifiers pressed for the guest because the key event alone said so, by scan code. */
    private final SparseIntArray syntheticMods = new SparseIntArray();
    private final SparseBooleanArray systemKeysDown = new SparseBooleanArray();
    private boolean captured;
    private Object systemKeyTarget; /* below API 18 the class does not exist */

    ViewerKeys(SpiceSession session, Host host) {
        this.session = session;
        this.host = host;
    }

    private final ImeTextBridge bridge = new ImeTextBridge(new ImeTextBridge.Sink() {
        @Override public void sendAscii(String ascii) {
            session.sendAsciiText(ascii);
        }
        @Override public void sendNonAscii(String text) {
            if (text == null || text.length() == 0) return;
            if (!"direct".equals(session.settings.keyboardMode) && session.canUnicodeClipboardPaste()) {
                session.sendUnicodeTextViaClipboard(text);
            } else {
                session.sendHangulAs2Beolsik(text);
            }
        }
        @Override public void sendBackspaces(int count) {
            session.sendBackspaces(count);
        }
        @Override public void sendForwardDeletes(int count) {
            session.sendForwardDeletes(count);
        }
        @Override public void sendEnter() {
            session.sendKeyTap(XtScancode.ENTER);
        }
        @Override public void onComposingPreviewChanged(String preview) {
            host.onComposing(preview == null ? "" : preview);
        }
    });

    void resetText() { bridge.reset(); }

    void finishText() { bridge.onFinishComposingText(); }

    void reset() {
        bridge.reset();
        syntheticMods.clear();
    }

    // ------------------------------------------------------------------ system shortcuts

    void takeSystemKeys() {
        if (Build.VERSION.SDK_INT < 18) return;
        systemKeyTarget = new SystemKeyService.Target() {
            @Override public boolean onSystemKey(KeyEvent event) { return takeSystemKey(event); }
        };
        SystemKeys.setTarget((SystemKeyService.Target) systemKeyTarget);
    }

    void close() {
        if (systemKeyTarget != null) SystemKeys.clearTarget((SystemKeyService.Target) systemKeyTarget);
    }

    void capture(Activity window, boolean on) {
        if (Build.VERSION.SDK_INT < 18 || on == captured) return;
        captured = on;
        SystemKeys.setCapture(window, on);
    }

    /** A release follows its press even if the state changed between. */
    private boolean takeSystemKey(KeyEvent ev) {
        int code = ev.getKeyCode();
        if (ev.getAction() == KeyEvent.ACTION_UP) {
            if (!systemKeysDown.get(code)) return false;
            systemKeysDown.delete(code);
            handle(ev);
            return true;
        }
        if (ev.getAction() != KeyEvent.ACTION_DOWN || !host.wantsSystemKeys()
                || !SystemShortcuts.isTaken(code, ev.getMetaState())) return false;
        host.onSystemKey();
        systemKeysDown.put(code, true);
        handle(ev);
        return true;
    }

    // ------------------------------------------------------------------ soft keyboard

    InputConnection connect(View v, EditorInfo outAttrs) {
        boolean direct = "direct".equals(session.settings.keyboardMode);
        if (direct) {
            outAttrs.inputType = InputType.TYPE_NULL;
        } else {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        }
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | 0x02000000 /* IME_FLAG_NO_FULLSCREEN */
                | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                | EditorInfo.IME_ACTION_NONE;
        outAttrs.initialSelStart = -1;
        outAttrs.initialSelEnd = -1;
        return new GuestConnection(v);
    }

    /** Nothing typed into the menu or while zooming may reach the guest. */
    private boolean swallowsText() { return host.isMenuOpen() || host.isZoomMode(); }

    private final class GuestConnection extends BaseInputConnection {
        GuestConnection(View targetView) {
            super(targetView, false);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            if (swallowsText()) return true;
            bridge.onCommitText(text);
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            if (swallowsText()) return true;
            bridge.onSetComposingText(text);
            return true;
        }

        @Override
        public boolean finishComposingText() {
            bridge.onFinishComposingText();
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (swallowsText()) return true;
            bridge.onDeleteSurrounding(beforeLength, afterLength);
            return true;
        }

        /** API 24+; intentionally omits @Override because floor compiles against android-19. */
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            if (swallowsText()) return true;
            bridge.onDeleteSurrounding(beforeLength, afterLength);
            return true;
        }

        @Override
        public boolean performEditorAction(int editorAction) {
            if (swallowsText()) return true;
            bridge.onEditorAction();
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return handle(event);
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) {
            return "";
        }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) {
            return "";
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            return null;
        }
    }

    // ------------------------------------------------------------------ hardware keys

    boolean handle(KeyEvent event) {
        if (event == null) return false;
        int code = event.getKeyCode();
        int action = event.getAction();
        int meta = event.getMetaState();

        // Hardware shortcut Ctrl+Alt+M or Alt+F10 toggles Full-Screen Menu
        if (action == KeyEvent.ACTION_DOWN) {
            boolean ctrl = (meta & 0x1000) != 0; // META_CTRL_ON
            boolean alt = (meta & 0x02) != 0;    // META_ALT_ON
            if ((ctrl && alt && code == KeyEvent.KEYCODE_M) || (alt && code == 140 /* F10 */)) {
                host.toggleMenu();
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK) {
                if (host.isMenuOpen()) {
                    host.closeMenu();
                    return true;
                }
                if (host.isZoomMode()) {
                    host.setZoomMode(false);
                    return true;
                }
                if (host.isImeOpen()) {
                    bridge.onFinishComposingText();
                    return false; // let Android dismiss the soft keyboard
                }
                host.confirmDisconnect();
                return true;
            }
            if (code == 111 /* KEYCODE_ESCAPE */) {
                if (host.isMenuOpen()) {
                    host.closeMenu();
                    return true;
                }
                if (host.isZoomMode()) {
                    host.setZoomMode(false);
                    return true;
                }
                // Otherwise forward ESC straight to the guest OS
            }
        }
        // Swallow all keys while menu or zoom mode is active (zero leak to guest!)
        if (host.isMenuOpen()) {
            return false; // no guest input; the menu buttons take arrows and Enter
        }
        if (host.isDisconnected()) return false;
        if (host.isZoomMode()) {
            return true;
        }

        if (action == KeyEvent.ACTION_MULTIPLE) {
            String chars = event.getCharacters();
            if (code == KeyEvent.KEYCODE_UNKNOWN && chars != null && chars.length() > 0) {
                bridge.onCommitText(chars);
                return true;
            }
            int sc = event.getScanCode();
            int xtMul = sc > 0 ? XtScancode.evdevScanCodeToXt(sc) : 0;
            if (xtMul == 0) xtMul = XtScancode.androidKeyCodeToXt(code);
            if (xtMul != 0) {
                int reps = Math.max(1, event.getRepeatCount());
                for (int i = 0; i < reps; i++) {
                    session.sendKeyTap(xtMul);
                }
                return true;
            }
            return false;
        }

        // Prefer real Linux evdev scancode (physical keyboards & ReteKey Remote Desktop Mode)
        int sc = event.getScanCode();
        int xt = sc > 0 ? XtScancode.evdevScanCodeToXt(sc) : 0;
        if (xt == 0) {
            xt = XtScancode.androidKeyCodeToXt(code);
        }
        if (xt == 0) {
            return false;
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (xt == XtScancode.BACKSPACE && bridge.onRawBackspaceDown()) {
                return true;
            }
            if (XtScancode.isModifierXt(xt)) {
                if (event.getRepeatCount() == 0) {
                    session.sendKey(xt, true);
                }
                return true;
            }
            bridge.onBeforeNonModifierRawKey();
            // Its first press has brought the modifiers already.
            boolean repeated = event.getRepeatCount() > 0 && syntheticMods.get(xt, 0) != 0;
            boolean needCtrl = !repeated && ((meta & 0x1000) != 0)
                    && !session.inputs.isPressed(XtScancode.LCTRL)
                    && !session.inputs.isPressed(XtScancode.RCTRL);
            boolean needAlt = !repeated && ((meta & 0x02) != 0)
                    && !session.inputs.isPressed(XtScancode.LALT)
                    && !session.inputs.isPressed(XtScancode.RALT);
            boolean needShift = !repeated && ((meta & 0x01) != 0)
                    && !session.inputs.isPressed(XtScancode.LSHIFT)
                    && !session.inputs.isPressed(XtScancode.RSHIFT);
            boolean needMeta = !repeated && ((meta & 0x10000) != 0)
                    && !session.inputs.isPressed(XtScancode.LWIN)
                    && !session.inputs.isPressed(XtScancode.RWIN);
            if (needCtrl || needAlt || needShift || needMeta) {
                int syn = (needCtrl ? SYN_MOD_CTRL : 0)
                        | (needAlt ? SYN_MOD_ALT : 0)
                        | (needShift ? SYN_MOD_SHIFT : 0)
                        | (needMeta ? SYN_MOD_META : 0);
                syntheticMods.put(xt, syn);
                session.sendKeyWithModifiers(xt, true, needCtrl, needAlt, needShift, needMeta);
            } else if (event.getRepeatCount() == 0) {
                session.sendKey(xt, true);
            } else {
                session.sendKeyRepeatDown(xt);
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            int syn = syntheticMods.get(xt, 0);
            if (syn != 0) {
                syntheticMods.delete(xt);
                session.sendKeyWithModifiers(xt, false,
                        (syn & SYN_MOD_CTRL) != 0,
                        (syn & SYN_MOD_ALT) != 0,
                        (syn & SYN_MOD_SHIFT) != 0,
                        (syn & SYN_MOD_META) != 0);
            } else {
                session.sendKey(xt, false);
            }
            return true;
        }
        return false;
    }
}
