// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <linux/input-event-codes.h>
#include <stdbool.h>

/* Kept on the GLib input thread. A release can only switch sources if
 * the entire gesture was a single, uninterrupted Shift key. */
typedef struct {
    bool held[KEY_CNT];
    unsigned count;
    unsigned other_held;
    int shift_tap;
    bool switch_sources;
} UdroidKeyboard;

typedef void (*UdroidKeySink)(int code, bool down);

/* Shift-click and toolbar modifier chords must not change languages. */
static inline void keyboard_other_input(UdroidKeyboard *kbd, bool down) {
    kbd->shift_tap = 0;
    if (down) kbd->other_held++;
    else if (kbd->other_held) kbd->other_held--;
}

static inline void keyboard_event(UdroidKeyboard *kbd, int code, bool down,
                                  bool canceled, UdroidKeySink send) {
    if (code <= 0 || code > KEY_MAX || kbd->held[code] == down) return;

    bool toggle = !down && !canceled && kbd->shift_tap == code;
    kbd->shift_tap = 0;
    if (down) {
        if (kbd->switch_sources && kbd->count == 0 && kbd->other_held == 0 &&
            (code == KEY_LEFTSHIFT || code == KEY_RIGHTSHIFT))
            kbd->shift_tap = code;
        kbd->count++;
    } else {
        kbd->count--;
    }
    kbd->held[code] = down;
    send(code, down);
    if (toggle) {
        /* uDroid registers Ctrl+Space as GNOME's switch-input-source. */
        send(KEY_LEFTCTRL, true);
        send(KEY_SPACE, true);
        send(KEY_SPACE, false);
        send(KEY_LEFTCTRL, false);
    }
}

static inline void keyboard_reset(UdroidKeyboard *kbd, UdroidKeySink send) {
    kbd->shift_tap = 0;
    kbd->other_held = 0;
    for (int i = 1; i <= KEY_MAX; ++i) {
        if (kbd->held[i]) keyboard_event(kbd, i, false, true, send);
    }
}
