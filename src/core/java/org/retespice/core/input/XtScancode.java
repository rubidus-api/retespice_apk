/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

/**
 * Pure-Java XT Set 1 scancode helpers and Android KeyEvent -> XT mappings.
 * Zero android.* imports; matches rubraspice/src/core/rs_inputs.c.
 *
 * Note on Korean Hangul / Hanja keys:
 *   SPICE servers treat bit 7 (0x80) of a single-byte scancode as "key up", so bare
 *   Set 1 0xF2/0xF1 cannot be sent reliably. Following RubraSpice, Hangul/Kana goes
 *   out as Right Alt (0x38E0) and Hanja/Kanji goes out as Right Ctrl (0x1DE0).
 */
public final class XtScancode {

    public static final int SHIFT_FLAG = 0x10000000;

    public static final int ESC = 0x01;
    public static final int BACKSPACE = 0x0E;
    public static final int TAB = 0x0F;
    public static final int ENTER = 0x1C;
    public static final int LCTRL = 0x1D;
    public static final int RCTRL = 0x1DE0;
    public static final int LSHIFT = 0x2A;
    public static final int RSHIFT = 0x36;
    public static final int LALT = 0x38;
    public static final int RALT = 0x38E0;
    public static final int SPACE = 0x39;
    public static final int CAPS_LOCK = 0x3A;
    public static final int NUM_LOCK = 0x45;
    public static final int SCROLL_LOCK = 0x46;
    public static final int PRINTSCR = 0x37E0;
    public static final int PAUSE = 0x451DE1;
    public static final int LWIN = 0x5BE0;
    public static final int RWIN = 0x5CE0;
    public static final int MENU = 0x5DE0;
    public static final int UP = 0x48E0;
    public static final int DOWN = 0x50E0;
    public static final int LEFT = 0x4BE0;
    public static final int RIGHT = 0x4DE0;
    public static final int HOME = 0x47E0;
    public static final int END = 0x4FE0;
    public static final int PAGE_UP = 0x49E0;
    public static final int PAGE_DOWN = 0x51E0;
    public static final int INSERT = 0x52E0;
    public static final int DELETE = 0x53E0;

    private XtScancode() {}

    public static boolean isMakeOnly(int makeScancode) {
        return makeScancode == 0xF2 || makeScancode == 0xF1;
    }

    public static int makeToBreak(int makeScancode) {
        if (makeScancode == 0) return 0;
        if ((makeScancode & 0xFF) == 0xE0) {
            return makeScancode | 0x8000;
        }
        if ((makeScancode & 0xFF) == 0xE1) {
            return makeScancode | 0x808000;
        }
        return (makeScancode & 0xFF) | 0x80;
    }

    /** Maps Android KeyEvent integer keyCodes without importing android.view.KeyEvent. */
    public static int androidKeyCodeToXt(int keyCode) {
        switch (keyCode) {
            /* Digits 0-9 (KEYCODE_0=7 .. KEYCODE_9=16) */
            case 7: return 0x0B;
            case 8: return 0x02;
            case 9: return 0x03;
            case 10: return 0x04;
            case 11: return 0x05;
            case 12: return 0x06;
            case 13: return 0x07;
            case 14: return 0x08;
            case 15: return 0x09;
            case 16: return 0x0A;

            /* D-pad / arrows */
            case 19: return UP;
            case 20: return DOWN;
            case 21: return LEFT;
            case 22: return RIGHT;

            /* Letters A-Z (KEYCODE_A=29 .. KEYCODE_Z=54) */
            case 29: return 0x1E; // A
            case 30: return 0x30; // B
            case 31: return 0x2E; // C
            case 32: return 0x20; // D
            case 33: return 0x12; // E
            case 34: return 0x21; // F
            case 35: return 0x22; // G
            case 36: return 0x23; // H
            case 37: return 0x17; // I
            case 38: return 0x24; // J
            case 39: return 0x25; // K
            case 40: return 0x26; // L
            case 41: return 0x32; // M
            case 42: return 0x31; // N
            case 43: return 0x18; // O
            case 44: return 0x19; // P
            case 45: return 0x10; // Q
            case 46: return 0x13; // R
            case 47: return 0x1F; // S
            case 48: return 0x14; // T
            case 49: return 0x16; // U
            case 50: return 0x2F; // V
            case 51: return 0x11; // W
            case 52: return 0x2D; // X
            case 53: return 0x15; // Y
            case 54: return 0x2C; // Z

            /* Punctuation & editing */
            case 55: return 0x33; // ,
            case 56: return 0x34; // .
            case 57: return LALT;
            case 58: return RALT;
            case 59: return LSHIFT;
            case 60: return RSHIFT;
            case 61: return TAB;
            case 62: return SPACE;
            case 66: return ENTER;
            case 67: return BACKSPACE;
            case 68: return 0x29; // `
            case 69: return 0x0C; // -
            case 70: return 0x0D; // =
            case 71: return 0x1A; // [
            case 72: return 0x1B; // ]
            case 73: return 0x2B; // \
            case 74: return 0x27; // ;
            case 75: return 0x28; // '
            case 76: return 0x35; // /
            case 82: return MENU;

            /* Nav & modifiers */
            case 92: return PAGE_UP;
            case 93: return PAGE_DOWN;
            case 111: return ESC;
            case 112: return DELETE;
            case 113: return LCTRL;
            case 114: return RCTRL;
            case 115: return CAPS_LOCK;
            case 116: return SCROLL_LOCK;
            case 117: return LWIN;
            case 118: return RWIN;
            case 120: return PRINTSCR;
            case 121: return PAUSE;
            case 122: return HOME;
            case 123: return END;
            case 124: return INSERT;

            /* Function keys F1-F12 (131..142) */
            case 131: return 0x3B;
            case 132: return 0x3C;
            case 133: return 0x3D;
            case 134: return 0x3E;
            case 135: return 0x3F;
            case 136: return 0x40;
            case 137: return 0x41;
            case 138: return 0x42;
            case 139: return 0x43;
            case 140: return 0x44;
            case 141: return 0x57;
            case 142: return 0x58;

            /* Numpad (143..160) */
            case 143: return NUM_LOCK;
            case 144: return 0x52; // 0
            case 145: return 0x4F; // 1
            case 146: return 0x50; // 2
            case 147: return 0x51; // 3
            case 148: return 0x4B; // 4
            case 149: return 0x4C; // 5
            case 150: return 0x4D; // 6
            case 151: return 0x47; // 7
            case 152: return 0x48; // 8
            case 153: return 0x49; // 9
            case 154: return 0x35E0; // /
            case 155: return 0x37; // *
            case 156: return 0x4A; // -
            case 157: return 0x4E; // +
            case 158: return 0x53; // .
            case 160: return 0x1CE0; // Numpad Enter

            /* Korean Hangul / Kana / Language Switch -> Right Alt (0x38E0) */
            case 204: // KEYCODE_LANGUAGE_SWITCH
            case 212: // KEYCODE_EISU (alt fallback)
            case 213: // KEYCODE_RO / LANG
            case 214: // KEYCODE_KANA
            case 218: // KEYCODE_KANA_MODE / Hangul
                return RALT;

            /* Korean Hanja / Kanji / Zenkaku -> Right Ctrl (0x1DE0) */
            case 211: // KEYCODE_ZENKAKU_HANKAKU
            case 215: // KEYCODE_YEN / Hanja variant
            case 216: // KEYCODE_RO
            case 217: // KEYCODE_KATAKANA_HIRAGANA
                return RCTRL;

            default:
                return 0;
        }
    }

    /**
     * Maps printable ASCII (0x20..0x7E) and control (\n, \t, \b) to XT Set 1 make code,
     * optionally OR'd with SHIFT_FLAG when Left Shift must be held. Returns 0 if unmapped.
     */
    public static int asciiToKey(char ch) {
        if (ch == '\n' || ch == '\r') return ENTER;
        if (ch == '\t') return TAB;
        if (ch == '\b') return BACKSPACE;
        if (ch == ' ') return SPACE;
        if (ch >= 'a' && ch <= 'z') {
            return androidKeyCodeToXt(29 + (ch - 'a'));
        }
        if (ch >= 'A' && ch <= 'Z') {
            return SHIFT_FLAG | androidKeyCodeToXt(29 + (ch - 'A'));
        }
        if (ch >= '0' && ch <= '9') {
            return androidKeyCodeToXt(7 + (ch - '0'));
        }
        switch (ch) {
            case '-': return 0x0C;
            case '_': return SHIFT_FLAG | 0x0C;
            case '=': return 0x0D;
            case '+': return SHIFT_FLAG | 0x0D;
            case '[': return 0x1A;
            case '{': return SHIFT_FLAG | 0x1A;
            case ']': return 0x1B;
            case '}': return SHIFT_FLAG | 0x1B;
            case '\\': return 0x2B;
            case '|': return SHIFT_FLAG | 0x2B;
            case ';': return 0x27;
            case ':': return SHIFT_FLAG | 0x27;
            case '\'': return 0x28;
            case '"': return SHIFT_FLAG | 0x28;
            case '`': return 0x29;
            case '~': return SHIFT_FLAG | 0x29;
            case ',': return 0x33;
            case '<': return SHIFT_FLAG | 0x33;
            case '.': return 0x34;
            case '>': return SHIFT_FLAG | 0x34;
            case '/': return 0x35;
            case '?': return SHIFT_FLAG | 0x35;
            case '!': return SHIFT_FLAG | 0x02;
            case '@': return SHIFT_FLAG | 0x03;
            case '#': return SHIFT_FLAG | 0x04;
            case '$': return SHIFT_FLAG | 0x05;
            case '%': return SHIFT_FLAG | 0x06;
            case '^': return SHIFT_FLAG | 0x07;
            case '&': return SHIFT_FLAG | 0x08;
            case '*': return SHIFT_FLAG | 0x09;
            case '(': return SHIFT_FLAG | 0x0A;
            case ')': return SHIFT_FLAG | 0x0B;
            default: return 0;
        }
    }
}
