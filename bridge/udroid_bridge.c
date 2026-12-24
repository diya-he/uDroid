// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * udroid-bridge: Direct zero-copy mmap display + low-latency input bridge
 * for GNOME Wayland (Mutter ScreenCast PipeWire + Mutter RemoteDesktop D-Bus).
 *
 * Eliminates mutter-devkit (GTK4), Weston, Xtigervnc, TCP framebuffer streaming,
 * and software cursor redraws (uses cursor-mode=2 METADATA + SPA_META_VideoDamage).
 */

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <gio/gio.h>
#include <pipewire/pipewire.h>
#include <spa/buffer/meta.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>

#include "udroid_keyboard.h"

#define UDROID_MAGIC      0x55444642u /* "UDFB" */
#define UDROID_VERSION    1u
#define SHM_HEADER_SIZE   65536u
#define CURSOR_DATA_OFF   4096u
#define CURSOR_MAX_BYTES  (SHM_HEADER_SIZE - CURSOR_DATA_OFF)

/* Bridge -> Android packets (36 bytes fixed) */
#define S2C_FRAME_READY   1
#define S2C_CURSOR_UPDATE 2

/* Android -> Bridge packets (24 bytes fixed) */
#define C2S_POINTER_ABS   1
#define C2S_POINTER_BTN   2
#define C2S_POINTER_AXIS  3
#define C2S_KEY_SYM       4
#define C2S_RESIZE        5
#define C2S_KEY_CODE      6  /* evdev code, pressed, canceled */

typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;      /* 0 = BGRA/BGRX, 1 = RGBA/RGBX */
    uint32_t active_buf;  /* 0 or 1 */
    uint32_t frame_seq;
    uint32_t dirty_x;
    uint32_t dirty_y;
    uint32_t dirty_w;
    uint32_t dirty_h;
    uint32_t buf0_offset;
    uint32_t buf1_offset;
    uint32_t total_size;
    uint32_t reserved0;

    uint32_t cursor_seq;
    uint32_t cursor_visible;
    int32_t  cursor_x;
    int32_t  cursor_y;
    int32_t  cursor_hot_x;
    int32_t  cursor_hot_y;
    uint32_t cursor_w;
    uint32_t cursor_h;
    uint32_t cursor_format; /* 0 = BGRA, 1 = RGBA */
    uint32_t cursor_offset;
} ShmHeader;

typedef struct __attribute__((packed)) {
    uint32_t type;
    uint32_t a;
    uint32_t b;
    uint32_t c;
    uint32_t d;
    uint32_t e;
    uint32_t f;
    uint32_t g;
    uint32_t h;
} S2CPacket;

typedef struct __attribute__((packed)) {
    uint32_t type;
    int32_t  a;
    int32_t  b;
    int32_t  c;
    int32_t  d;
    int32_t  e;
} C2SPacket;

static volatile sig_atomic_t g_running = 1;

typedef struct {
    int port;
    int target_w;
    int target_h;
    char shm_path[256];

    /* Shared memory */
    pthread_mutex_t shm_lock;
    int shm_fd;
    uint8_t *shm_mem;
    size_t shm_size;
    uint32_t cur_w;
    uint32_t cur_h;
    uint32_t cur_format;
    uint32_t buf0_off;
    uint32_t buf1_off;
    uint32_t next_buf;
    uint32_t frame_seq;
    uint32_t cursor_seq;
    bool sent_first_frame;

    /* Socket to Android */
    int listen_fd;
    pthread_mutex_t client_lock;
    int client_fd;
    size_t rxlen;
    UdroidKeyboard keyboard;
    GSettings *input_sources;

    /* GLib / D-Bus */
    GMainLoop *main_loop;
    GDBusConnection *bus;
    char *rd_path;
    char *sc_path;
    char *stream_path;
    char *mapping_id;
    guint pw_added_sub;

    /* PipeWire */
    struct pw_thread_loop *pw_loop;
    struct pw_context *pw_ctx;
    struct pw_core *pw_core;
    struct pw_stream *pw_stream;
    struct spa_hook stream_listener;
    struct spa_video_info_raw video_info;
    bool have_format;
    uint32_t pw_node_id;
} BridgeState;

static BridgeState g_state;

static uint32_t align4k(uint32_t v) {
    return (v + 4095u) & ~4095u;
}

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
    if (g_state.main_loop) {
        g_main_loop_quit(g_state.main_loop);
    }
}

static bool write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    while (len > 0) {
        ssize_t n = send(fd, p, len, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        p += n;
        len -= (size_t)n;
    }
    return true;
}

static void notify_client(const S2CPacket *pkt) {
    pthread_mutex_lock(&g_state.client_lock);
    int fd = g_state.client_fd;
    if (fd >= 0) {
        if (!write_all(fd, pkt, sizeof(*pkt))) {
            /* Let the GLib reader release held keys and close its own fd. */
            shutdown(fd, SHUT_RDWR);
        }
    }
    pthread_mutex_unlock(&g_state.client_lock);
}

static bool ensure_shm(uint32_t w, uint32_t h, uint32_t fmt) {
    if (w == 0 || h == 0 || w > 4096 || h > 4096) return false;
    uint32_t stride = w * 4u;
    uint32_t one_buf = align4k(stride * h);
    uint32_t buf0 = SHM_HEADER_SIZE;
    size_t needed = (size_t)buf0 + (size_t)one_buf;

    if (g_state.shm_mem && g_state.cur_w == w && g_state.cur_h == h && g_state.shm_size >= needed) {
        g_state.cur_format = fmt;
        ShmHeader *hdr = (ShmHeader *)g_state.shm_mem;
        hdr->format = fmt;
        return true;
    }

    if (g_state.shm_mem) {
        munmap(g_state.shm_mem, g_state.shm_size);
        g_state.shm_mem = NULL;
        g_state.shm_size = 0;
    }
    if (g_state.shm_fd < 0) {
        g_state.shm_fd = open(g_state.shm_path, O_RDWR | O_CREAT, 0644);
        if (g_state.shm_fd < 0) {
            fprintf(stderr, "[uDroidBridge] open(%s) failed: %s\n", g_state.shm_path, strerror(errno));
            return false;
        }
    }
    /* Android may still be uploading the last, larger frame when a resize
       arrives. Never truncate pages under its mapping (SIGBUS). */
    struct stat prev;
    if (fstat(g_state.shm_fd, &prev) != 0 ||
        (prev.st_size < (off_t)needed && ftruncate(g_state.shm_fd, (off_t)needed) != 0)) {
        fprintf(stderr, "[uDroidBridge] ftruncate(%zu) failed: %s\n", needed, strerror(errno));
        return false;
    }
    void *mem = mmap(NULL, needed, PROT_READ | PROT_WRITE, MAP_SHARED, g_state.shm_fd, 0);
    if (mem == MAP_FAILED) {
        fprintf(stderr, "[uDroidBridge] mmap(%zu) failed: %s\n", needed, strerror(errno));
        return false;
    }

    g_state.shm_mem = (uint8_t *)mem;
    g_state.shm_size = needed;
    g_state.cur_w = w;
    g_state.cur_h = h;
    g_state.cur_format = fmt;
    g_state.buf0_off = buf0;
    g_state.buf1_off = buf0;
    g_state.sent_first_frame = false;

    ShmHeader *hdr = (ShmHeader *)g_state.shm_mem;
    memset(hdr, 0, sizeof(*hdr));
    hdr->magic = UDROID_MAGIC;
    hdr->version = UDROID_VERSION;
    hdr->width = w;
    hdr->height = h;
    hdr->stride = stride;
    hdr->format = fmt;
    hdr->buf0_offset = buf0;
    hdr->buf1_offset = buf0;
    hdr->total_size = (uint32_t)needed;
    hdr->cursor_offset = CURSOR_DATA_OFF;
    __sync_synchronize();
    fprintf(stderr, "[uDroidBridge] SHM ready: %ux%u fmt=%u size=%zu bytes\n", w, h, fmt, needed);
    return true;
}

static uint32_t spa_fmt_to_udroid(uint32_t spa_fmt) {
    switch (spa_fmt) {
        case SPA_VIDEO_FORMAT_RGBA:
        case SPA_VIDEO_FORMAT_RGBx:
            return 1;
        case SPA_VIDEO_FORMAT_BGRA:
        case SPA_VIDEO_FORMAT_BGRx:
        default:
            return 0;
    }
}

static const struct spa_pod *build_video_format_param(uint8_t *buf, size_t buf_size, int w, int h) {
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, (uint32_t)buf_size);
    struct spa_rectangle size = SPA_RECTANGLE((uint32_t)w, (uint32_t)h);
    struct spa_fraction fps_zero = SPA_FRACTION(0, 1);
    // Mutter throttles capture as well as the virtual monitor. A 120 Hz
    // ceiling leaves room for readback jitter on the verified GPU path.
    // No repaint is requested for an unchanged desktop.
    const char *gpu_session = getenv("UDROID_GPU_SESSION");
    int ceiling = gpu_session && strcmp(gpu_session, "1") == 0 ? 120 : 60;
    struct spa_fraction fps_max_def = SPA_FRACTION(ceiling, 1);
    struct spa_fraction fps_max_min = SPA_FRACTION(1, 1);
    struct spa_fraction fps_max_max = SPA_FRACTION(120, 1);

    return spa_pod_builder_add_object(
        &b,
        SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
        SPA_FORMAT_mediaType,      SPA_POD_Id(SPA_MEDIA_TYPE_video),
        SPA_FORMAT_mediaSubtype,   SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
        SPA_FORMAT_VIDEO_format,   SPA_POD_CHOICE_ENUM_Id(5,
            SPA_VIDEO_FORMAT_BGRx,
            SPA_VIDEO_FORMAT_BGRx,
            SPA_VIDEO_FORMAT_BGRA,
            SPA_VIDEO_FORMAT_RGBx,
            SPA_VIDEO_FORMAT_RGBA),
        SPA_FORMAT_VIDEO_size,     SPA_POD_Rectangle(&size),
        SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&fps_zero),
        SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&fps_max_def, &fps_max_min, &fps_max_max)
    );
}

static void on_stream_param_changed(void *userdata, uint32_t id, const struct spa_pod *param) {
    (void)userdata;
    if (!param || id != SPA_PARAM_Format) return;

    struct spa_video_info_raw info;
    memset(&info, 0, sizeof(info));
    if (spa_format_video_raw_parse(param, &info) < 0) return;

    g_state.video_info = info;
    g_state.have_format = true;
    uint32_t w = info.size.width;
    uint32_t h = info.size.height;
    uint32_t fmt = spa_fmt_to_udroid(info.format);
    fprintf(stderr, "[uDroidBridge] Virtual display %ux%u rate=%u/%u\n",
            w, h, info.max_framerate.num, info.max_framerate.denom);

    pthread_mutex_lock(&g_state.shm_lock);
    ensure_shm(w, h, fmt);
    pthread_mutex_unlock(&g_state.shm_lock);

    uint8_t pbuf[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(pbuf, sizeof(pbuf));
    const struct spa_pod *params[4];
    uint32_t n_params = 0;

    int32_t stride = (int32_t)(w * 4u);
    int32_t size = stride * (int32_t)h;

    params[n_params++] = spa_pod_builder_add_object(
        &b,
        SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(3, 2, 4),
        SPA_PARAM_BUFFERS_blocks,  SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_size,    SPA_POD_Int(size),
        SPA_PARAM_BUFFERS_stride,  SPA_POD_Int(stride),
        SPA_PARAM_BUFFERS_align,   SPA_POD_Int(16),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_MemPtr))
    );

    params[n_params++] = spa_pod_builder_add_object(
        &b,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoDamage),
        SPA_PARAM_META_size, SPA_POD_CHOICE_RANGE_Int(
            (int32_t)(sizeof(struct spa_meta_region) * 16),
            (int32_t)(sizeof(struct spa_meta_region) * 1),
            (int32_t)(sizeof(struct spa_meta_region) * 32))
    );

    params[n_params++] = spa_pod_builder_add_object(
        &b,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Cursor),
        SPA_PARAM_META_size, SPA_POD_CHOICE_RANGE_Int(
            (int32_t)(sizeof(struct spa_meta_cursor) + sizeof(struct spa_meta_bitmap) + 64 * 64 * 4),
            (int32_t)(sizeof(struct spa_meta_cursor) + sizeof(struct spa_meta_bitmap) + 16 * 16 * 4),
            (int32_t)(sizeof(struct spa_meta_cursor) + sizeof(struct spa_meta_bitmap) + 512 * 512 * 4))
    );

    pw_stream_update_params(g_state.pw_stream, params, n_params);
}

static void update_cursor(struct spa_buffer *buf, ShmHeader *hdr) {
    struct spa_meta_cursor *mc = spa_buffer_find_meta_data(buf, SPA_META_Cursor, sizeof(*mc));
    if (mc && spa_meta_cursor_is_valid(mc)) {
        bool send_cursor = false;
        hdr->cursor_x = mc->position.x;
        hdr->cursor_y = mc->position.y;
        hdr->cursor_hot_x = mc->hotspot.x;
        hdr->cursor_hot_y = mc->hotspot.y;
        if (mc->bitmap_offset != 0) {
            struct spa_meta_bitmap *mb = SPA_PTROFF(mc, mc->bitmap_offset, struct spa_meta_bitmap);
            if (mb && spa_meta_bitmap_is_valid(mb)) {
                uint32_t cw = mb->size.width;
                uint32_t ch = mb->size.height;
                uint32_t cstride = (uint32_t)mb->stride;
                if (cw > 0 && ch > 0 && (uint64_t)cw * ch * 4u <= CURSOR_MAX_BYTES) {
                    const uint8_t *csrc = SPA_PTROFF(mb, mb->offset, const uint8_t);
                    uint8_t *cdst = g_state.shm_mem + CURSOR_DATA_OFF;
                    for (uint32_t row = 0; row < ch; row++) {
                        memcpy(cdst + row * cw * 4u, csrc + row * cstride, cw * 4u);
                    }
                    hdr->cursor_w = cw;
                    hdr->cursor_h = ch;
                    hdr->cursor_format = spa_fmt_to_udroid(mb->format);
                    hdr->cursor_visible = 1;
                    hdr->cursor_seq = ++g_state.cursor_seq;
                    send_cursor = true;
                } else if (cw == 0 || ch == 0) {
                    hdr->cursor_visible = 0;
                    hdr->cursor_w = 0;
                    hdr->cursor_h = 0;
                    hdr->cursor_seq = ++g_state.cursor_seq;
                    send_cursor = true;
                }
            }
        }
        if (send_cursor) {
            __sync_synchronize();
            S2CPacket cpkt = {
                .type = S2C_CURSOR_UPDATE,
                .a = hdr->cursor_seq,
                .b = hdr->cursor_visible,
                .c = (uint32_t)hdr->cursor_x,
                .d = (uint32_t)hdr->cursor_y,
                .e = (uint32_t)hdr->cursor_hot_x,
                .f = (uint32_t)hdr->cursor_hot_y,
                .g = hdr->cursor_w,
                .h = hdr->cursor_h
            };
            notify_client(&cpkt);
        }
    }
}

static void on_stream_process(void *userdata) {
    (void)userdata;
    struct pw_buffer *b, *latest = NULL;
    bool skipped_image = false;
    pthread_mutex_lock(&g_state.shm_lock);
    ShmHeader *hdr = (ShmHeader *)g_state.shm_mem;
    uint32_t w = g_state.cur_w;
    uint32_t h = g_state.cur_h;
    /* Cursor metadata may be the only change. Consume it in order, then upload
       just the most recent valid image. Damage on that image is relative to
       its immediate predecessor, so skipping a video buffer needs a full copy. */
    while ((b = pw_stream_dequeue_buffer(g_state.pw_stream)) != NULL) {
        if (g_state.have_format && hdr && b->buffer) {
            update_cursor(b->buffer, hdr);
            struct spa_data *data = b->buffer->n_datas ? &b->buffer->datas[0] : NULL;
            if (data && data->data && data->chunk && data->chunk->size &&
                !(data->chunk->flags & SPA_CHUNK_FLAG_CORRUPTED)) {
                if (latest) {
                    skipped_image = true;
                    pw_stream_queue_buffer(g_state.pw_stream, latest);
                }
                latest = b;
                continue;
            }
        }
        pw_stream_queue_buffer(g_state.pw_stream, b);
    }
    if (!latest) {
        pthread_mutex_unlock(&g_state.shm_lock);
        return;
    }
    struct spa_buffer *buf = latest->buffer;

    /* Handle video pixels + SPA_META_VideoDamage. */
    struct spa_data *d = &buf->datas[0];
    uint32_t src_stride = d->chunk->stride > 0 ? (uint32_t)d->chunk->stride : w * 4u;
    if (w && h && src_stride >= w * 4u &&
        (uint64_t)d->chunk->offset + (uint64_t)(h - 1) * src_stride + w * 4u <= d->maxsize) {

        uint32_t dx0 = w, dy0 = h, dx1 = 0, dy1 = 0;
        bool has_damage_meta = false;

        struct spa_meta *dmg_meta = spa_buffer_find_meta(buf, SPA_META_VideoDamage);
        if (dmg_meta && g_state.sent_first_frame && !skipped_image) {
            has_damage_meta = true;
            struct spa_meta_region *r;
            spa_meta_for_each(r, dmg_meta) {
                if (!spa_meta_region_is_valid(r)) break;
                int32_t rx0 = r->region.position.x;
                int32_t ry0 = r->region.position.y;
                int32_t rx1 = rx0 + (int32_t)r->region.size.width;
                int32_t ry1 = ry0 + (int32_t)r->region.size.height;
                if (rx0 < 0) rx0 = 0;
                if (ry0 < 0) ry0 = 0;
                if (rx1 > (int32_t)w) rx1 = (int32_t)w;
                if (ry1 > (int32_t)h) ry1 = (int32_t)h;
                if (rx1 > rx0 && ry1 > ry0) {
                    if ((uint32_t)rx0 < dx0) dx0 = (uint32_t)rx0;
                    if ((uint32_t)ry0 < dy0) dy0 = (uint32_t)ry0;
                    if ((uint32_t)rx1 > dx1) dx1 = (uint32_t)rx1;
                    if ((uint32_t)ry1 > dy1) dy1 = (uint32_t)ry1;
                }
            }
        }

        if (!g_state.sent_first_frame || !has_damage_meta) {
            dx0 = 0; dy0 = 0; dx1 = w; dy1 = h;
        }

        if (dx1 > dx0 && dy1 > dy0) {
            uint32_t dw = dx1 - dx0;
            uint32_t dh = dy1 - dy0;
            uint32_t dst_stride = w * 4u;
            const uint8_t *src_base = (const uint8_t *)d->data + d->chunk->offset;
            uint8_t *dst_base = g_state.shm_mem + g_state.buf0_off;

            /* Write dirty pixels into their exact screen coordinates in persistent shadow mmap
               so Android GLES30 can coalesce multiple dirty rects and upload with GL_UNPACK_ROW_LENGTH! */
            if (dx0 == 0 && dw == w && src_stride == dst_stride) {
                memcpy(dst_base + (size_t)dy0 * dst_stride,
                       src_base + (size_t)dy0 * src_stride,
                       (size_t)dh * dst_stride);
            } else {
                size_t row_bytes = (size_t)dw * 4u;
                for (uint32_t row = 0; row < dh; row++) {
                    uint32_t y = dy0 + row;
                    memcpy(dst_base + (size_t)y * dst_stride + (size_t)dx0 * 4u,
                           src_base + (size_t)y * src_stride + (size_t)dx0 * 4u,
                           row_bytes);
                }
            }

            hdr->width = w;
            hdr->height = h;
            hdr->stride = dst_stride;
            hdr->format = g_state.cur_format;
            hdr->dirty_x = dx0;
            hdr->dirty_y = dy0;
            hdr->dirty_w = dw;
            hdr->dirty_h = dh;
            hdr->active_buf = 0;
            __sync_synchronize();
            hdr->frame_seq = ++g_state.frame_seq;
            g_state.sent_first_frame = true;

            S2CPacket fpkt = {
                .type = S2C_FRAME_READY,
                .a = g_state.cur_format,
                .b = hdr->frame_seq,
                .c = w,
                .d = h,
                .e = dx0,
                .f = dy0,
                .g = dw,
                .h = dh
            };
            notify_client(&fpkt);
        }
    }

    pthread_mutex_unlock(&g_state.shm_lock);
    pw_stream_queue_buffer(g_state.pw_stream, latest);
}

static void on_stream_state_changed(void *userdata, enum pw_stream_state old,
                                    enum pw_stream_state state, const char *error) {
    (void)userdata;
    (void)old;
    fprintf(stderr, "[uDroidBridge] PipeWire stream state -> %s%s%s\n",
            pw_stream_state_as_string(state),
            error ? " error=" : "",
            error ? error : "");
}

static const struct pw_stream_events g_stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_stream_state_changed,
    .param_changed = on_stream_param_changed,
    .process = on_stream_process,
};

static bool connect_pipewire_node(uint32_t node_id) {
    g_state.pw_node_id = node_id;
    pw_init(NULL, NULL);
    g_state.pw_loop = pw_thread_loop_new("udroid-pw", NULL);
    if (!g_state.pw_loop) return false;
    g_state.pw_ctx = pw_context_new(pw_thread_loop_get_loop(g_state.pw_loop), NULL, 0);
    if (!g_state.pw_ctx) return false;

    pw_thread_loop_start(g_state.pw_loop);
    pw_thread_loop_lock(g_state.pw_loop);

    g_state.pw_core = pw_context_connect(g_state.pw_ctx, NULL, 0);
    if (!g_state.pw_core) {
        pw_thread_loop_unlock(g_state.pw_loop);
        fprintf(stderr, "[uDroidBridge] Failed to connect to PipeWire core\n");
        return false;
    }

    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video",
        PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, "Screen",
        NULL);
    g_state.pw_stream = pw_stream_new(g_state.pw_core, "uDroid Display", props);
    pw_stream_add_listener(g_state.pw_stream, &g_state.stream_listener, &g_stream_events, NULL);

    uint8_t pbuf[1024];
    const struct spa_pod *param = build_video_format_param(pbuf, sizeof(pbuf),
                                                           g_state.target_w, g_state.target_h);
    int rc = pw_stream_connect(g_state.pw_stream,
                               PW_DIRECTION_INPUT,
                               node_id,
                               PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS,
                               &param, 1);
    pw_thread_loop_unlock(g_state.pw_loop);
    fprintf(stderr, "[uDroidBridge] Connected PipeWire node=%u (%dx%d) rc=%d\n",
            node_id, g_state.target_w, g_state.target_h, rc);
    return rc == 0;
}

static void resize_stream(int new_w, int new_h) {
    if (new_w < 320 || new_h < 240 || new_w > 4096 || new_h > 4096) return;
    if (new_w == g_state.target_w && new_h == g_state.target_h) return;
    g_state.target_w = new_w;
    g_state.target_h = new_h;
    if (!g_state.pw_loop || !g_state.pw_stream) return;

    pw_thread_loop_lock(g_state.pw_loop);
    uint8_t pbuf[1024];
    const struct spa_pod *param = build_video_format_param(pbuf, sizeof(pbuf), new_w, new_h);
    pw_stream_update_params(g_state.pw_stream, &param, 1);
    pw_thread_loop_unlock(g_state.pw_loop);
    fprintf(stderr, "[uDroidBridge] Requested virtual monitor resize -> %dx%d\n", new_w, new_h);
}

static void fetch_mapping_id(void) {
    if (!g_state.bus || !g_state.stream_path) return;
    GError *err = NULL;
    GVariant *res = g_dbus_connection_call_sync(
        g_state.bus,
        "org.gnome.Mutter.ScreenCast",
        g_state.stream_path,
        "org.freedesktop.DBus.Properties",
        "Get",
        g_variant_new("(ss)", "org.gnome.Mutter.ScreenCast.Stream", "Parameters"),
        G_VARIANT_TYPE("(v)"),
        G_DBUS_CALL_FLAGS_NONE,
        3000,
        NULL,
        &err);
    if (res) {
        GVariant *inner = NULL;
        g_variant_get(res, "(v)", &inner);
        if (inner) {
            const gchar *mid = NULL;
            if (g_variant_lookup(inner, "mapping-id", "&s", &mid) && mid) {
                g_free(g_state.mapping_id);
                g_state.mapping_id = g_strdup(mid);
                fprintf(stderr, "[uDroidBridge] Stream mapping-id=%s\n", g_state.mapping_id);
            }
            g_variant_unref(inner);
        }
        g_variant_unref(res);
    } else if (err) {
        g_error_free(err);
    }
}

static void on_pw_stream_added(GDBusConnection *conn, const gchar *sender,
                               const gchar *obj_path, const gchar *iface,
                               const gchar *sig, GVariant *params, gpointer user_data) {
    (void)conn; (void)sender; (void)obj_path; (void)iface; (void)sig; (void)user_data;
    uint32_t node_id = 0;
    g_variant_get(params, "(u)", &node_id);
    fprintf(stderr, "[uDroidBridge] PipeWireStreamAdded node_id=%u\n", node_id);
    fetch_mapping_id();
    connect_pipewire_node(node_id);
}

static void on_dbus_input_done(GObject *src, GAsyncResult *res, gpointer user_data) {
    const char *method = (const char *)user_data;
    GError *err = NULL;
    GVariant *v = g_dbus_connection_call_finish((GDBusConnection *)src, res, &err);
    if (v) {
        g_variant_unref(v);
    } else if (err) {
        static int err_count = 0;
        if (err_count++ < 15) {
            fprintf(stderr, "[uDroidBridge] D-Bus %s error: %s\n", method, err->message);
        }
        g_error_free(err);
    }
}

static void send_keycode(int code, bool down) {
    g_dbus_connection_call(
        g_state.bus, "org.gnome.Mutter.RemoteDesktop", g_state.rd_path,
        "org.gnome.Mutter.RemoteDesktop.Session", "NotifyKeyboardKeycode",
        g_variant_new("(ub)", (guint32)code, down),
        NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"Keycode");
}

/* In Intelligent Pinyin the native Shift release preserves uncommitted
 * spelling and switches in-place, without a GNOME engine change. Only
 * request a GNOME switch to get back from the standalone US layout. */
static bool standalone_us_layout(void) {
    if (!g_state.input_sources) return false;
    GVariant *mru = g_settings_get_value(g_state.input_sources, "mru-sources");
    bool us = false;
    if (g_variant_n_children(mru) > 0) {
        const char *kind, *name;
        g_variant_get_child(mru, 0, "(&s&s)", &kind, &name);
        us = strcmp(kind, "xkb") == 0 && strcmp(name, "us") == 0;
    }
    g_variant_unref(mru);
    return us;
}

static void dispatch_c2s(const C2SPacket *pkt) {
    if (!g_state.bus || !g_state.rd_path) return;
    if (pkt->type == C2S_POINTER_BTN || pkt->type == C2S_KEY_SYM)
        keyboard_other_input(&g_state.keyboard, pkt->b != 0);
    if (pkt->type == C2S_POINTER_AXIS)
        g_state.keyboard.shift_tap = 0;
    switch (pkt->type) {
        case C2S_KEY_CODE:
            if (pkt->b && (pkt->a == KEY_LEFTSHIFT || pkt->a == KEY_RIGHTSHIFT))
                g_state.keyboard.switch_sources = standalone_us_layout();
            keyboard_event(&g_state.keyboard, pkt->a, pkt->b != 0, pkt->c != 0, send_keycode);
            break;
        case C2S_POINTER_ABS: {
            if (!g_state.stream_path) return;
            double x = (double)pkt->a / 16.0;
            double y = (double)pkt->b / 16.0;
            g_dbus_connection_call(
                g_state.bus,
                "org.gnome.Mutter.RemoteDesktop",
                g_state.rd_path,
                "org.gnome.Mutter.RemoteDesktop.Session",
                "NotifyPointerMotionAbsolute",
                g_variant_new("(sdd)", g_state.stream_path, x, y),
                NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"MotionAbs");
            break;
        }
        case C2S_POINTER_BTN: {
            g_dbus_connection_call(
                g_state.bus,
                "org.gnome.Mutter.RemoteDesktop",
                g_state.rd_path,
                "org.gnome.Mutter.RemoteDesktop.Session",
                "NotifyPointerButton",
                g_variant_new("(ib)", pkt->a, pkt->b ? TRUE : FALSE),
                NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"Button");
            break;
        }
        case C2S_POINTER_AXIS: {
            /* a = axis (0=vertical, 1=horizontal), b = discrete steps, c = smooth*16 */
            if (pkt->b != 0) {
                g_dbus_connection_call(
                    g_state.bus,
                    "org.gnome.Mutter.RemoteDesktop",
                    g_state.rd_path,
                    "org.gnome.Mutter.RemoteDesktop.Session",
                    "NotifyPointerAxisDiscrete",
                    g_variant_new("(ui)", (guint32)pkt->a, pkt->b),
                    NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"AxisDiscrete");
            } else {
                double dx = (double)pkt->c / 16.0;
                double dy = (double)pkt->d / 16.0;
                g_dbus_connection_call(
                    g_state.bus,
                    "org.gnome.Mutter.RemoteDesktop",
                    g_state.rd_path,
                    "org.gnome.Mutter.RemoteDesktop.Session",
                    "NotifyPointerAxis",
                    g_variant_new("(ddu)", dx, dy, (guint32)pkt->e),
                    NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"Axis");
            }
            break;
        }
        case C2S_KEY_SYM: {
            g_dbus_connection_call(
                g_state.bus,
                "org.gnome.Mutter.RemoteDesktop",
                g_state.rd_path,
                "org.gnome.Mutter.RemoteDesktop.Session",
                "NotifyKeyboardKeysym",
                g_variant_new("(ub)", (guint32)pkt->a, pkt->b ? TRUE : FALSE),
                NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, on_dbus_input_done, (gpointer)"Keysym");
            break;
        }
        case C2S_RESIZE: {
            resize_stream(pkt->a, pkt->b);
            break;
        }
        default:
            break;
    }
}

static gboolean on_client_readable(GIOChannel *src, GIOCondition cond, gpointer data) {
    (void)data;
    int fd = g_io_channel_unix_get_fd(src);
    if (fd != g_state.client_fd) {
        close(fd);
        return G_SOURCE_REMOVE;
    }
    static uint8_t rxbuf[sizeof(C2SPacket) * 64];
    size_t rxlen = g_state.rxlen;
    ssize_t n = 0;
    if (!(cond & (G_IO_HUP | G_IO_ERR | G_IO_NVAL))) {
        n = recv(fd, rxbuf + rxlen, sizeof(rxbuf) - rxlen, MSG_DONTWAIT);
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR))
            return G_SOURCE_CONTINUE;
    }
    if (n <= 0) {
        keyboard_reset(&g_state.keyboard, send_keycode);
        pthread_mutex_lock(&g_state.client_lock);
        g_state.client_fd = -1;
        pthread_mutex_unlock(&g_state.client_lock);
        close(fd);
        return G_SOURCE_REMOVE;
    }
    rxlen += (size_t)n;
    size_t consumed = 0;
    while (rxlen - consumed >= sizeof(C2SPacket)) {
        C2SPacket pkt;
        memcpy(&pkt, rxbuf + consumed, sizeof(pkt));
        consumed += sizeof(pkt);
        dispatch_c2s(&pkt);
    }
    if (consumed > 0) {
        memmove(rxbuf, rxbuf + consumed, rxlen - consumed);
        rxlen -= consumed;
    }
    g_state.rxlen = rxlen;
    return G_SOURCE_CONTINUE;
}

static gboolean on_server_accept(GIOChannel *src, GIOCondition cond, gpointer data) {
    (void)src; (void)cond; (void)data;
    int cfd = accept(g_state.listen_fd, NULL, NULL);
    if (cfd < 0) return G_SOURCE_CONTINUE;
    int one = 1;
    setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    keyboard_reset(&g_state.keyboard, send_keycode);
    g_state.rxlen = 0;
    pthread_mutex_lock(&g_state.client_lock);
    if (g_state.client_fd >= 0) shutdown(g_state.client_fd, SHUT_RDWR);
    g_state.client_fd = cfd;
    pthread_mutex_unlock(&g_state.client_lock);

    GIOChannel *ch = g_io_channel_unix_new(cfd);
    g_io_add_watch(ch, G_IO_IN | G_IO_HUP | G_IO_ERR, on_client_readable, NULL);
    g_io_channel_unref(ch);

    /* Immediately push full existing framebuffer & cursor to newly attached Android client */
    pthread_mutex_lock(&g_state.shm_lock);
    if (g_state.shm_mem && g_state.cur_w > 0 && g_state.cur_h > 0) {
        ShmHeader *hdr = (ShmHeader *)g_state.shm_mem;
        if (g_state.sent_first_frame) {
            S2CPacket fpkt = {
                .type = S2C_FRAME_READY,
                .a = g_state.cur_format,
                .b = hdr->frame_seq,
                .c = g_state.cur_w,
                .d = g_state.cur_h,
                .e = 0,
                .f = 0,
                .g = g_state.cur_w,
                .h = g_state.cur_h
            };
            notify_client(&fpkt);
        }
        if (hdr->cursor_w > 0 && hdr->cursor_h > 0) {
            S2CPacket cpkt = {
                .type = S2C_CURSOR_UPDATE,
                .a = hdr->cursor_seq,
                .b = hdr->cursor_visible,
                .c = (uint32_t)hdr->cursor_x,
                .d = (uint32_t)hdr->cursor_y,
                .e = (uint32_t)hdr->cursor_hot_x,
                .f = (uint32_t)hdr->cursor_hot_y,
                .g = hdr->cursor_w,
                .h = hdr->cursor_h
            };
            notify_client(&cpkt);
        }
    }
    pthread_mutex_unlock(&g_state.shm_lock);
    fprintf(stderr, "[uDroidBridge] Android client connected\n");
    return G_SOURCE_CONTINUE;
}

static bool setup_tcp_server(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        fprintf(stderr, "[uDroidBridge] bind(:%d) failed: %s\n", port, strerror(errno));
        close(fd);
        return false;
    }
    if (listen(fd, 4) < 0) {
        close(fd);
        return false;
    }
    g_state.listen_fd = fd;
    GIOChannel *ch = g_io_channel_unix_new(fd);
    g_io_add_watch(ch, G_IO_IN, on_server_accept, NULL);
    g_io_channel_unref(ch);
    fprintf(stderr, "[uDroidBridge] Listening on 127.0.0.1:%d (shm=%s)\n", port, g_state.shm_path);
    return true;
}

static bool setup_mutter_session(void) {
    GError *err = NULL;
    g_state.bus = g_bus_get_sync(G_BUS_TYPE_SESSION, NULL, &err);
    if (!g_state.bus) {
        fprintf(stderr, "[uDroidBridge] g_bus_get_sync failed: %s\n", err ? err->message : "?");
        if (err) g_error_free(err);
        return false;
    }

    /* Wait for gnome-shell to publish org.gnome.Mutter.RemoteDesktop */
    GVariant *rd_res = NULL;
    for (int attempt = 0; attempt < 100 && g_running; attempt++) {
        err = NULL;
        rd_res = g_dbus_connection_call_sync(
            g_state.bus,
            "org.gnome.Mutter.RemoteDesktop",
            "/org/gnome/Mutter/RemoteDesktop",
            "org.gnome.Mutter.RemoteDesktop",
            "CreateSession",
            NULL,
            G_VARIANT_TYPE("(o)"),
            G_DBUS_CALL_FLAGS_NONE,
            2000,
            NULL,
            &err);
        if (rd_res) break;
        if (err) g_error_free(err);
        usleep(100000);
    }
    if (!rd_res) {
        fprintf(stderr, "[uDroidBridge] Timed out waiting for org.gnome.Mutter.RemoteDesktop\n");
        return false;
    }

    const gchar *rd_p = NULL;
    g_variant_get(rd_res, "(&o)", &rd_p);
    g_state.rd_path = g_strdup(rd_p);
    g_variant_unref(rd_res);

    /* Get SessionId */
    GVariant *sid_res = g_dbus_connection_call_sync(
        g_state.bus,
        "org.gnome.Mutter.RemoteDesktop",
        g_state.rd_path,
        "org.freedesktop.DBus.Properties",
        "Get",
        g_variant_new("(ss)", "org.gnome.Mutter.RemoteDesktop.Session", "SessionId"),
        G_VARIANT_TYPE("(v)"),
        G_DBUS_CALL_FLAGS_NONE,
        3000,
        NULL,
        &err);
    if (!sid_res) {
        fprintf(stderr, "[uDroidBridge] Get SessionId failed: %s\n", err ? err->message : "?");
        if (err) g_error_free(err);
        return false;
    }
    GVariant *sid_v = NULL;
    g_variant_get(sid_res, "(v)", &sid_v);
    gchar *session_id = g_strdup(g_variant_get_string(sid_v, NULL));
    g_variant_unref(sid_v);
    g_variant_unref(sid_res);

    /* Create paired ScreenCast session */
    GVariantBuilder sc_props;
    g_variant_builder_init(&sc_props, G_VARIANT_TYPE("a{sv}"));
    g_variant_builder_add(&sc_props, "{sv}", "remote-desktop-session-id", g_variant_new_string(session_id));
    g_free(session_id);

    GVariant *sc_res = g_dbus_connection_call_sync(
        g_state.bus,
        "org.gnome.Mutter.ScreenCast",
        "/org/gnome/Mutter/ScreenCast",
        "org.gnome.Mutter.ScreenCast",
        "CreateSession",
        g_variant_new("(a{sv})", &sc_props),
        G_VARIANT_TYPE("(o)"),
        G_DBUS_CALL_FLAGS_NONE,
        3000,
        NULL,
        &err);
    if (!sc_res) {
        fprintf(stderr, "[uDroidBridge] ScreenCast.CreateSession failed: %s\n", err ? err->message : "?");
        if (err) g_error_free(err);
        return false;
    }
    const gchar *sc_p = NULL;
    g_variant_get(sc_res, "(&o)", &sc_p);
    g_state.sc_path = g_strdup(sc_p);
    g_variant_unref(sc_res);

    /* RecordVirtual with cursor-mode=2 (METADATA -> zero software redraw on mouse move!) */
    GVariantBuilder rv_props;
    g_variant_builder_init(&rv_props, G_VARIANT_TYPE("a{sv}"));
    g_variant_builder_add(&rv_props, "{sv}", "cursor-mode", g_variant_new_uint32(2));
    g_variant_builder_add(&rv_props, "{sv}", "is-standalone", g_variant_new_boolean(TRUE));

    GVariant *st_res = g_dbus_connection_call_sync(
        g_state.bus,
        "org.gnome.Mutter.ScreenCast",
        g_state.sc_path,
        "org.gnome.Mutter.ScreenCast.Session",
        "RecordVirtual",
        g_variant_new("(a{sv})", &rv_props),
        G_VARIANT_TYPE("(o)"),
        G_DBUS_CALL_FLAGS_NONE,
        3000,
        NULL,
        &err);
    if (!st_res) {
        fprintf(stderr, "[uDroidBridge] RecordVirtual failed: %s\n", err ? err->message : "?");
        if (err) g_error_free(err);
        return false;
    }
    const gchar *st_p = NULL;
    g_variant_get(st_res, "(&o)", &st_p);
    g_state.stream_path = g_strdup(st_p);
    g_variant_unref(st_res);

    g_state.pw_added_sub = g_dbus_connection_signal_subscribe(
        g_state.bus,
        "org.gnome.Mutter.ScreenCast",
        "org.gnome.Mutter.ScreenCast.Stream",
        "PipeWireStreamAdded",
        g_state.stream_path,
        NULL,
        G_DBUS_SIGNAL_FLAGS_NONE,
        on_pw_stream_added,
        NULL,
        NULL);

    /* Start RemoteDesktop session (automatically starts paired ScreenCast session) */
    GVariant *start_res = g_dbus_connection_call_sync(
        g_state.bus,
        "org.gnome.Mutter.RemoteDesktop",
        g_state.rd_path,
        "org.gnome.Mutter.RemoteDesktop.Session",
        "Start",
        NULL,
        NULL,
        G_DBUS_CALL_FLAGS_NONE,
        5000,
        NULL,
        &err);
    if (!start_res) {
        fprintf(stderr, "[uDroidBridge] RemoteDesktop.Start failed: %s\n", err ? err->message : "?");
        if (err) g_error_free(err);
        return false;
    }
    g_variant_unref(start_res);

    /* Mutter creates the virtual keyboard on the first press. Attach it
     * before any editor waits for focus, using an unbound modifier pair. */
    send_keycode(KEY_LEFTCTRL, true);
    send_keycode(KEY_LEFTCTRL, false);

    fetch_mapping_id();
    fprintf(stderr, "[uDroidBridge] Mutter headless RemoteDesktop+ScreenCast started!\n");
    return true;
}

int main(int argc, char **argv) {
    memset(&g_state, 0, sizeof(g_state));
    pthread_mutex_init(&g_state.shm_lock, NULL);
    pthread_mutex_init(&g_state.client_lock, NULL);
    g_state.shm_fd = -1;
    g_state.listen_fd = -1;
    g_state.client_fd = -1;
    const char *toggle = getenv("UDROID_SHIFT_TOGGLE");
    if (toggle && strcmp(toggle, "1") == 0)
        g_state.input_sources = g_settings_new("org.gnome.desktop.input-sources");
    g_state.port = 15902;
    g_state.target_w = 1480;
    g_state.target_h = 924;
    snprintf(g_state.shm_path, sizeof(g_state.shm_path), "/tmp/.udroid_fb");

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            g_state.port = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
            g_state.target_w = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
            g_state.target_h = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--shm") == 0 && i + 1 < argc) {
            snprintf(g_state.shm_path, sizeof(g_state.shm_path), "%s", argv[++i]);
        }
    }

    signal(SIGINT, handle_signal);
    signal(SIGTERM, handle_signal);
    signal(SIGPIPE, SIG_IGN);

    g_state.main_loop = g_main_loop_new(NULL, FALSE);
    if (!setup_tcp_server(g_state.port)) return 1;
    if (!setup_mutter_session()) return 2;

    g_main_loop_run(g_state.main_loop);

    if (g_state.pw_loop) {
        pw_thread_loop_stop(g_state.pw_loop);
        if (g_state.pw_stream) pw_stream_destroy(g_state.pw_stream);
        if (g_state.pw_core) pw_core_disconnect(g_state.pw_core);
        if (g_state.pw_ctx) pw_context_destroy(g_state.pw_ctx);
        pw_thread_loop_destroy(g_state.pw_loop);
    }
    if (g_state.shm_mem) munmap(g_state.shm_mem, g_state.shm_size);
    if (g_state.shm_fd >= 0) close(g_state.shm_fd);
    if (g_state.listen_fd >= 0) close(g_state.listen_fd);
    return 0;
}
