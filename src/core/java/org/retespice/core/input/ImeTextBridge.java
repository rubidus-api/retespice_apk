/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

/**
 * Pure-Java IME composition/commit/delete state machine backing SpiceInputConnection.
 * Zero android.* imports so every IME composition edge case is JVM unit-tested.
 */
public final class ImeTextBridge {

    public interface Sink {
        void sendAscii(String ascii);
        void sendNonAscii(String text);
        void sendBackspaces(int count);
        void sendForwardDeletes(int count);
        void sendEnter();
        void onComposingPreviewChanged(String composingOrEmpty);
    }

    private static final int MAX_DELETE_BURST = 64;

    private final Sink sink;
    private String composing = "";
    private boolean composingSentLive;

    public ImeTextBridge(Sink sink) {
        this.sink = sink;
    }

    public static boolean isAllSupportedAscii(CharSequence s) {
        if (s == null || s.length() == 0) return true;
        for (int i = 0; i < s.length(); i++) {
            if (XtScancode.asciiToKey(s.charAt(i)) == 0) return false;
        }
        return true;
    }

    private static int commonPrefixLen(String a, String b) {
        int n = Math.min(a.length(), b.length());
        int i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return i;
    }

    private static String dropTrailingCodePoints(String s, int count, int[] outDropped) {
        int end = s.length();
        int dropped = 0;
        while (end > 0 && dropped < count) {
            char c = s.charAt(end - 1);
            if (Character.isLowSurrogate(c) && end >= 2 && Character.isHighSurrogate(s.charAt(end - 2))) {
                end -= 2;
            } else {
                end -= 1;
            }
            dropped++;
        }
        if (outDropped != null && outDropped.length > 0) {
            outDropped[0] = dropped;
        }
        return s.substring(0, end);
    }

    private void emitText(String text) {
        if (text == null || text.length() == 0) return;
        int n = text.length();
        int start = 0;
        boolean curAscii = XtScancode.asciiToKey(text.charAt(0)) != 0;
        for (int i = 1; i < n; i++) {
            boolean isAscii = XtScancode.asciiToKey(text.charAt(i)) != 0;
            if (isAscii != curAscii) {
                String run = text.substring(start, i);
                if (curAscii) sink.sendAscii(run);
                else sink.sendNonAscii(run);
                start = i;
                curAscii = isAscii;
            }
        }
        String tail = text.substring(start, n);
        if (curAscii) sink.sendAscii(tail);
        else sink.sendNonAscii(tail);
    }

    public String composingPreview() {
        return composingSentLive ? "" : composing;
    }

    public void onSetComposingText(CharSequence text) {
        String s = text == null ? "" : text.toString();
        if (s.length() == 0) {
            if (composingSentLive && composing.length() > 0) {
                sink.sendBackspaces(Math.min(MAX_DELETE_BURST, composing.length()));
            }
            composing = "";
            composingSentLive = false;
            sink.onComposingPreviewChanged("");
            return;
        }
        if (isAllSupportedAscii(s)) {
            if (composingSentLive) {
                int pref = commonPrefixLen(composing, s);
                int del = composing.length() - pref;
                if (del > 0) sink.sendBackspaces(Math.min(MAX_DELETE_BURST, del));
                if (pref < s.length()) sink.sendAscii(s.substring(pref));
            } else {
                if (composing.length() > 0) sink.onComposingPreviewChanged("");
                sink.sendAscii(s);
            }
            composing = s;
            composingSentLive = true;
        } else {
            if (composingSentLive && composing.length() > 0) {
                sink.sendBackspaces(Math.min(MAX_DELETE_BURST, composing.length()));
            }
            composing = s;
            composingSentLive = false;
            sink.onComposingPreviewChanged(s);
        }
    }

    public void onCommitText(CharSequence text) {
        String s = text == null ? "" : text.toString();
        if (composingSentLive) {
            int pref = commonPrefixLen(composing, s);
            int del = composing.length() - pref;
            composing = "";
            composingSentLive = false;
            if (del > 0) sink.sendBackspaces(Math.min(MAX_DELETE_BURST, del));
            if (pref < s.length()) emitText(s.substring(pref));
        } else {
            if (composing.length() > 0) {
                composing = "";
                sink.onComposingPreviewChanged("");
            }
            if (s.length() > 0) emitText(s);
        }
    }

    public void onFinishComposingText() {
        if (composing.length() == 0) return;
        if (composingSentLive) {
            composing = "";
            composingSentLive = false;
        } else {
            String pending = composing;
            composing = "";
            sink.onComposingPreviewChanged("");
            emitText(pending);
        }
    }

    public void onDeleteSurrounding(int before, int after) {
        int b = before;
        if (b > 0 && !composingSentLive && composing.length() > 0) {
            int[] dropped = new int[1];
            composing = dropTrailingCodePoints(composing, b, dropped);
            sink.onComposingPreviewChanged(composing);
            b -= dropped[0];
        }
        if (b > 0) {
            if (composingSentLive) {
                composing = "";
                composingSentLive = false;
            }
            sink.sendBackspaces(Math.min(MAX_DELETE_BURST, b));
        }
        if (after > 0) {
            sink.sendForwardDeletes(Math.min(MAX_DELETE_BURST, after));
        }
    }

    public boolean onRawBackspaceDown() {
        if (!composingSentLive && composing.length() > 0) {
            composing = dropTrailingCodePoints(composing, 1, null);
            sink.onComposingPreviewChanged(composing);
            return true;
        }
        if (composingSentLive && composing.length() > 0) {
            composing = dropTrailingCodePoints(composing, 1, null);
            if (composing.length() == 0) {
                composingSentLive = false;
            }
            return false;
        }
        return false;
    }

    public void onBeforeNonModifierRawKey() {
        if (!composingSentLive && composing.length() > 0) {
            onFinishComposingText();
        } else if (composingSentLive) {
            composing = "";
            composingSentLive = false;
        }
    }

    public void onEditorAction() {
        onFinishComposingText();
        sink.sendEnter();
    }

    public void reset() {
        composing = "";
        composingSentLive = false;
        sink.onComposingPreviewChanged("");
    }
}
