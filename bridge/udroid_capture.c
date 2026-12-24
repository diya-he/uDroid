// SPDX-License-Identifier: GPL-3.0-or-later
// Ubuntu 26.04, Mutter 50 (libmutter-18), ARM64 little endian.
// PipeWire's virtual monitor requests the composed stage again after paint.
// In a single-view headless session the framebuffer already contains that
// view, with cursor overlays inhibited by Mutter's metadata cursor mode.
// Use Clutter/Cogl's exported accessors only. No private object offsets.
#define _GNU_SOURCE
#include <arm_neon.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct { int x, y, w, h; } Rect;
typedef struct List { void *data; struct List *next, *prev; } List;
enum { NO_CURSORS = 1, CLEAR = 4, RGBA_PRE = 147, BGRA_PRE = 179 };
typedef int Paint(void *, const Rect *, float, uint8_t *, int, int, void *, int, void **);
static Paint *paint;
static List *(*views)(void *);
static void (*layout)(void *, Rect *);
static float (*view_scale)(void *);
static void *(*framebuffer)(void *);
static int (*width)(void *);
static int (*height)(void *);
static int (*read_pixels)(void *, int, int, int, int, int, uint8_t *);
static int available;
static Rect (*extents)(const void *);
typedef void PaintView(void *, void *, const void *, void *, void *);
static unsigned long (*connect_signal)(void *, const char *, PaintView *, void *, void *, int);
static void *observed_stage, *observed_view;
static int full_width, full_height;
static uint8_t *scratch;
static size_t scratch_size;

// A MemFd can be several frames old when PipeWire recycles it. Accumulate
// the union for every buffer, including paints skipped by the frame clock.
typedef struct { uint8_t *key; Rect dirty; } Slot;
static Slot slots[4];

static void damage(void *stage, void *view, const void *region, void *frame, void *user) {
    (void)frame;
    (void)user;
    if (stage != observed_stage || view != observed_view || !region) {
        memset(slots, 0, sizeof(slots));
        return;
    }
    Rect r = extents(region);
    if (r.x < 0 || r.y < 0 || r.w <= 0 || r.h <= 0 ||
        r.w > full_width - r.x || r.h > full_height - r.y) {
        memset(slots, 0, sizeof(slots));
        return;
    }
    for (unsigned i = 0; i < 4; i++) {
        if (!slots[i].key) continue;
        Rect *d = &slots[i].dirty;
        if (!d->w) {
            *d = r;
            continue;
        }
        int right = d->x + d->w, bottom = d->y + d->h;
        if (r.x + r.w > right) right = r.x + r.w;
        if (r.y + r.h > bottom) bottom = r.y + r.h;
        if (r.x < d->x) d->x = r.x;
        if (r.y < d->y) d->y = r.y;
        d->w = right - d->x;
        d->h = bottom - d->y;
    }
}

// Cogl reads tightly packed RGBA. Convert while scattering rows into the
// requested BGRA PipeWire buffer. No conversion of pixels outside the clip.
static int read_view(void *stage, void *view, void *fb, Rect bounds, uint8_t *data) {
    if (!observed_stage && connect_signal && extents &&
        connect_signal(stage, "paint-view", damage, NULL, NULL, 0))
        observed_stage = stage;
    if (view != observed_view || full_width != bounds.w || full_height != bounds.h) {
        memset(slots, 0, sizeof(slots));
        observed_view = view;
        full_width = bounds.w;
        full_height = bounds.h;
    }
    // Invalidate the history when the stream replaces its whole buffer pool.
    // Never dereference an old key. It belongs to PipeWire between calls.
    Slot *slot = NULL;
    for (unsigned i = 0; i < 4; i++) {
        if (slots[i].key == data) { slot = &slots[i]; break; }
        if (!slots[i].key) slot = &slots[i];
    }
    if (!slot) {
        memset(slots, 0, sizeof(slots));
        slot = &slots[0];
    }
    Rect r = bounds;
    if (stage == observed_stage && slot->key == data && slot->dirty.w)
        r = slot->dirty;
    size_t bytes = (size_t)r.w * r.h * 4;
    if (bytes > scratch_size) {
        uint8_t *buf = realloc(scratch, bytes);
        if (!buf) return 0;
        scratch = buf;
        scratch_size = bytes;
    }
    if (!read_pixels(fb, r.x, r.y, r.w, r.h, RGBA_PRE, scratch)) return 0;
    const uint8x16_t swap = {2,1,0,3,6,5,4,7,10,9,8,11,14,13,12,15};
    for (int y = 0; y < r.h; y++) {
        uint8_t *dst = data + ((y + r.y) * bounds.w + r.x) * 4;
        const uint8_t *src = scratch + y * r.w * 4;
        int x = 0;
        for (; x + 4 <= r.w; x += 4)
            vst1q_u8(dst + x * 4, vqtbl1q_u8(vld1q_u8(src + x * 4), swap));
        for (; x < r.w; x++) {
            dst[4*x] = src[4*x+2];
            dst[4*x+1] = src[4*x+1];
            dst[4*x+2] = src[4*x];
            dst[4*x+3] = src[4*x+3];
        }
    }
    *slot = (Slot){ .key = data };
    return 1;
}

__attribute__((constructor))
static void init_capture(void) {
    // Do not pass this library to applications started by GNOME Shell.
    unsetenv("LD_PRELOAD");
    paint = dlsym(RTLD_NEXT, "clutter_stage_paint_to_buffer");
    if (!paint) return;
    Dl_info info;
    if (!dladdr((void *)paint, &info) || !info.dli_fname ||
        !strstr(info.dli_fname, "/libmutter-clutter-18.so.")) return;
    views = dlsym(RTLD_NEXT, "clutter_stage_peek_stage_views");
    layout = dlsym(RTLD_NEXT, "clutter_stage_view_get_layout");
    view_scale = dlsym(RTLD_NEXT, "clutter_stage_view_get_scale");
    framebuffer = dlsym(RTLD_NEXT, "clutter_stage_view_get_framebuffer");
    width = dlsym(RTLD_NEXT, "cogl_framebuffer_get_width");
    height = dlsym(RTLD_NEXT, "cogl_framebuffer_get_height");
    read_pixels = dlsym(RTLD_NEXT, "cogl_framebuffer_read_pixels");
    connect_signal = dlsym(RTLD_NEXT, "g_signal_connect_data");
    extents = dlsym(RTLD_NEXT, "mtk_region_get_extents");
    available = views && layout && view_scale && framebuffer && width && height && read_pixels;
}

int clutter_stage_paint_to_buffer(void *stage, const Rect *rect, float scale,
                                  uint8_t *data, int stride, int format, void *color,
                                  int flags, void **error) {
    static int reported;
    if (available && stage && rect && data && !color && scale == 1.0f &&
        flags == (CLEAR | NO_CURSORS) && format == BGRA_PRE &&
        rect->x == 0 && rect->y == 0 && rect->w > 0 && rect->h > 0 &&
        rect->w <= 4096 && rect->h <= 4096 && stride == rect->w * 4) {
        List *list = views(stage);
        if (list && !list->next && view_scale(list->data) == 1.0f) {
            Rect r;
            layout(list->data, &r);
            void *fb = framebuffer(list->data);
            if (fb && !memcmp(rect, &r, sizeof(r)) &&
                width(fb) == r.w && height(fb) == r.h &&
                read_view(stage, list->data, fb, r, data)) {
                if (!reported) {
                    fprintf(stderr, "[uDroidGPU] Capturing composed GNOME view %dx%d\n", r.w, r.h);
                    reported = 1;
                }
                return 1;
            }
        }
    }
    memset(slots, 0, sizeof(slots));
    return paint ? paint(stage, rect, scale, data, stride, format, color, flags, error) : 0;
}
