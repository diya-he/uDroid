// SPDX-License-Identifier: GPL-3.0-or-later
// ARM64 regression test for the production NEON copy and damage history.
// aarch64-linux-gnu-gcc -O2 -Wall -Wextra -static tests/capture.c -o capture-test -ldl
#include "../bridge/udroid_capture.c"
#include <assert.h>

enum { W = 83, H = 49, N = W*H*4 };
static uint8_t image[N], outputs[5][N];
static int stage, view;
static Rect last;

static Rect mock_extents(const void *region) { return *(const Rect *)region; }

static int mock_read(void *fb, int x, int y, int w, int h, int fmt, uint8_t *out) {
    assert(fb == image && fmt == RGBA_PRE);
    assert(x >= 0 && y >= 0 && w > 0 && h > 0 && x+w <= W && y+h <= H);
    last = (Rect){x, y, w, h};
    for (int row = y; row < y+h; row++) {
        for (int col = x; col < x+w; col++) {
            uint8_t *in = image + 4 * (row*W + col);
            *out++ = in[2]; *out++ = in[1]; *out++ = in[0]; *out++ = in[3];
        }
    }
    return 1;
}

static void render(int index) {
    assert(read_view(&stage, &view, image, (Rect){0, 0, W, H}, outputs[index]));
    assert(!memcmp(image, outputs[index], N));
}

int main(void) {
    observed_stage = &stage;
    extents = mock_extents;
    read_pixels = mock_read;
    for (int i = 0; i < N; i++) image[i] = (uint8_t)(i*37);
    for (int i = 0; i < 4; i++) render(i);
    int partial = 0;
    for (int frame = 0; frame < 1500; frame++) {
        Rect r = {(frame * 3) % 64, (frame * 5) % 32, 1 + frame % 19, 1 + frame % 17};
        for (int y = r.y; y < r.y+r.h; y++) {
            for (int x = r.x; x < r.x+r.w; x++) {
                uint8_t *p = &image[4 * (y*W+x)];
                p[0] ^= 0xf0; p[2] ^= 0x2b; p[3] = (uint8_t)frame;
            }
        }
        damage(&stage, &view, &r, NULL, NULL);
        if (frame % 7 == 0) continue; // no PipeWire buffer on this paint
        render(frame % 4);
        if (last.w * last.h < W*H) partial++;
    }
    assert(partial > 1000);
    damage(&stage, &view, NULL, NULL, NULL);
    render(0);
    assert(last.w == W && last.h == H);
    for (int i = 1; i < 5; i++) render(i); // replacement pool
    assert(last.w == W && last.h == H);
    Rect invalid = {-1, 0, W, H};
    damage(&stage, &view, &invalid, NULL, NULL);
    render(4);
    assert(last.w == W && last.h == H);
    free(scratch);
    printf("Capture OK, %d partial readbacks, all pixels match\n", partial);
    return 0;
}
