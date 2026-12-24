// SPDX-License-Identifier: GPL-3.0-or-later
// cc -std=c11 -Wall -Wextra -Werror tests/keyboard.c -o build/test-keyboard && build/test-keyboard
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "../bridge/udroid_keyboard.h"

static UdroidKeyboard kbd = { .switch_sources = true };
static int events[40];
static size_t used;

static void record(int code, bool down) {
    assert(used < sizeof(events) / sizeof(events[0]));
    events[used++] = down ? code : -code;
}

static void press(int code) { keyboard_event(&kbd, code, true, false, record); }
static void release(int code) { keyboard_event(&kbd, code, false, false, record); }

#define EXPECT(...) do { \
    const int expected[] = { __VA_ARGS__ }; \
    assert(used == sizeof(expected) / sizeof(expected[0])); \
    assert(memcmp(events, expected, sizeof(expected)) == 0); \
    assert(!kbd.count && !kbd.shift_tap && !kbd.other_held); \
    used = 0; \
} while (0)

static void check_shift(int shift) {
    press(shift);
    press(shift);  // Android auto-repeat
    release(shift);
    release(shift);
    EXPECT(shift, -shift, KEY_LEFTCTRL, KEY_SPACE, -KEY_SPACE, -KEY_LEFTCTRL);

    press(shift);
    press(KEY_H);
    release(KEY_H);
    press(KEY_I);
    release(shift);  // release Shift before the letter
    release(KEY_I);
    press(KEY_J);
    release(KEY_J);
    EXPECT(shift, KEY_H, -KEY_H, KEY_I, -shift, -KEY_I, KEY_J, -KEY_J);

    press(KEY_LEFTCTRL);
    press(shift);
    release(shift);
    release(KEY_LEFTCTRL);
    EXPECT(KEY_LEFTCTRL, shift, -shift, -KEY_LEFTCTRL);

    press(shift);
    keyboard_other_input(&kbd, true);
    keyboard_other_input(&kbd, false);
    release(shift);
    EXPECT(shift, -shift);

    keyboard_other_input(&kbd, true);
    press(shift);
    release(shift);
    keyboard_other_input(&kbd, false);
    EXPECT(shift, -shift);

    press(shift);
    keyboard_event(&kbd, shift, false, true, record);
    EXPECT(shift, -shift);

    press(shift);
    keyboard_reset(&kbd, record);
    release(shift);
    EXPECT(shift, -shift);
}

int main(void) {
    check_shift(KEY_LEFTSHIFT);
    check_shift(KEY_RIGHTSHIFT);
    press(KEY_CAPSLOCK);
    press(KEY_CAPSLOCK);
    release(KEY_CAPSLOCK);
    EXPECT(KEY_CAPSLOCK, -KEY_CAPSLOCK);

    press(KEY_LEFTSHIFT);
    press(KEY_RIGHTSHIFT);
    release(KEY_LEFTSHIFT);
    release(KEY_RIGHTSHIFT);
    EXPECT(KEY_LEFTSHIFT, KEY_RIGHTSHIFT, -KEY_LEFTSHIFT, -KEY_RIGHTSHIFT);

    kbd.switch_sources = false;
    press(-1);
    press(KEY_MAX + 1);
    press(KEY_LEFTSHIFT);
    release(KEY_LEFTSHIFT);
    EXPECT(KEY_LEFTSHIFT, -KEY_LEFTSHIFT);
    puts("keyboard tests passed");
    return 0;
}
