// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.view.KeyEvent;

/**
 * Translates Android KeyEvents and Unicode code points to X11 KeySyms for RFB/VNC.
 */
final class X11KeyMap {
    static final int XK_BACKSPACE = 0xFF08;
    static final int XK_TAB = 0xFF09;
    static final int XK_RETURN = 0xFF0D;
    static final int XK_PAUSE = 0xFF13;
    static final int XK_SCROLL_LOCK = 0xFF14;
    static final int XK_ESCAPE = 0xFF1B;
    static final int XK_HOME = 0xFF50;
    static final int XK_LEFT = 0xFF51;
    static final int XK_UP = 0xFF52;
    static final int XK_RIGHT = 0xFF53;
    static final int XK_DOWN = 0xFF54;
    static final int XK_PAGE_UP = 0xFF55;
    static final int XK_PAGE_DOWN = 0xFF56;
    static final int XK_END = 0xFF57;
    static final int XK_PRINT = 0xFF61;
    static final int XK_INSERT = 0xFF63;
    static final int XK_MENU = 0xFF67;
    static final int XK_NUM_LOCK = 0xFF7F;
    static final int XK_F1 = 0xFFBE;
    static final int XK_SHIFT_L = 0xFFE1;
    static final int XK_SHIFT_R = 0xFFE2;
    static final int XK_CONTROL_L = 0xFFE3;
    static final int XK_CONTROL_R = 0xFFE4;
    static final int XK_CAPS_LOCK = 0xFFE5;
    static final int XK_ALT_L = 0xFFE9;
    static final int XK_ALT_R = 0xFFEA;
    static final int XK_SUPER_L = 0xFFEB;
    static final int XK_SUPER_R = 0xFFEC;
    static final int XK_DELETE = 0xFFFF;

    private X11KeyMap() {}

    static int unicodeToKeySym(int codePoint) {
        if (codePoint == '\n' || codePoint == '\r') return XK_RETURN;
        if (codePoint == '\t') return XK_TAB;
        if (codePoint >= 0x20 && codePoint <= 0x7E) return codePoint;
        if (codePoint >= 0xA0 && codePoint <= 0xFF) return codePoint;
        if (codePoint > 0xFF) return 0x01000000 | codePoint;
        return 0;
    }

    static int fromKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        switch (code) {
            case KeyEvent.KEYCODE_DEL: return XK_BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL: return XK_DELETE;
            case KeyEvent.KEYCODE_TAB: return XK_TAB;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return XK_RETURN;
            case KeyEvent.KEYCODE_ESCAPE: return XK_ESCAPE;
            case KeyEvent.KEYCODE_DPAD_LEFT: return XK_LEFT;
            case KeyEvent.KEYCODE_DPAD_UP: return XK_UP;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return XK_RIGHT;
            case KeyEvent.KEYCODE_DPAD_DOWN: return XK_DOWN;
            case KeyEvent.KEYCODE_MOVE_HOME: return XK_HOME;
            case KeyEvent.KEYCODE_MOVE_END: return XK_END;
            case KeyEvent.KEYCODE_PAGE_UP: return XK_PAGE_UP;
            case KeyEvent.KEYCODE_PAGE_DOWN: return XK_PAGE_DOWN;
            case KeyEvent.KEYCODE_INSERT: return XK_INSERT;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return XK_SHIFT_L;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return XK_SHIFT_R;
            case KeyEvent.KEYCODE_CTRL_LEFT: return XK_CONTROL_L;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return XK_CONTROL_R;
            case KeyEvent.KEYCODE_ALT_LEFT: return XK_ALT_L;
            case KeyEvent.KEYCODE_ALT_RIGHT: return XK_ALT_R;
            case KeyEvent.KEYCODE_META_LEFT: return XK_SUPER_L;
            case KeyEvent.KEYCODE_META_RIGHT: return XK_SUPER_R;
            case KeyEvent.KEYCODE_CAPS_LOCK: return XK_CAPS_LOCK;
            case KeyEvent.KEYCODE_NUM_LOCK: return XK_NUM_LOCK;
            case KeyEvent.KEYCODE_SCROLL_LOCK: return XK_SCROLL_LOCK;
            case KeyEvent.KEYCODE_SYSRQ: return XK_PRINT;
            case KeyEvent.KEYCODE_BREAK: return XK_PAUSE;
            case KeyEvent.KEYCODE_MENU: return XK_MENU;
            case KeyEvent.KEYCODE_SPACE: return ' ';
            default:
                break;
        }
        if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) {
            return XK_F1 + (code - KeyEvent.KEYCODE_F1);
        }
        // When Ctrl/Alt/Meta is held, getUnicodeChar(meta) may return 0 or control codes;
        // query with only Shift/CapsLock so Ctrl+C sends 'c' (not 0x03).
        int cleanMeta = e.getMetaState() & (KeyEvent.META_SHIFT_MASK | KeyEvent.META_CAPS_LOCK_ON);
        int ch = e.getUnicodeChar(cleanMeta);
        if (ch != 0) {
            return unicodeToKeySym(ch);
        }
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
            boolean upper = (cleanMeta & KeyEvent.META_SHIFT_ON) != 0;
            return (upper ? 'A' : 'a') + (code - KeyEvent.KEYCODE_A);
        }
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
            return '0' + (code - KeyEvent.KEYCODE_0);
        }
        return 0;
    }
}
