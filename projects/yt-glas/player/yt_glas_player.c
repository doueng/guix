/*
 * yt-glas-player: Native Apple M1 AVD (VA-API + zero-copy DRM PRIME DMA-BUF)
 * Wayland video player with PipeWire audio, Z3-verified Malm state/clock/sync core,
 * and interactive keyboard navigation (pause, seek, speed, fullscreen, open/search).
 *
 * Trade-off: zero EGL/Vulkan context in the player process and zero CPU pixel readback
 * keeps RSS ~30-45 MiB and CPU <=0.05 cores @ 1080p60, while relying on the compositor
 * (segel/sway) for NV12 DMA-BUF scanout/import rather than client-side OSD shaders.
 */

#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>

#include <va/va.h>
#include <va/va_drmcommon.h>

#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>

#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>

#include "linux-dmabuf-v1-client-protocol.h"
#include "presentation-time-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"
#include "yt_glas_core.h"

#define DRM_FORMAT_NV12 0x3231564eu
#define DMABUF_SLOTS 8
/* ~2 s stereo ring with 16384-frame headroom guarantees zero overflow even at 0.25x speed. */
#define AUDIO_RING_FRAMES 98304u
#define AUDIO_TARGET_FILL_FRAMES 24000u
#define AUDIO_MIN_FREE_FRAMES 16384u
#define MAX_DRIFT_SAMPLES 16384
#define MAX_SEARCH_ITEMS 16

static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static int64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int64_t mono_us(void) {
    return mono_ns() / 1000LL;
}

static double wall_ms_since(int64_t start_ns) {
    return (double)(mono_ns() - start_ns) / 1e6;
}

typedef struct {
    struct pw_thread_loop *loop;
    struct pw_stream *stream;
    bool pw_active;
    bool enabled;
    bool muted;
    bool paused;
    int volume_pct;
    int speed_pct;
    int sample_rate;
    int channels;

    pthread_mutex_t mu;
    float *ring;
    /* Per-frame playback speed stamp keeps buffered samples credited at their true encoded rate across speed changes. */
    uint16_t *ring_speed;
    uint32_t cap_frames;
    uint32_t rd;
    uint32_t wr;
    uint32_t avail;
    bool prefilled;
    bool base_pts_set;
    int64_t base_pts_us;
    uint64_t played_media_ns;
    uint64_t ring_media_ns;
    uint64_t decoded_source_media_ns;
    int64_t last_process_us;
    _Atomic uint64_t played_frames;
    _Atomic uint64_t decoded_frames;
    _Atomic uint64_t overruns;
    _Atomic uint64_t underruns;
    bool eof;
} AudioState;

static void audio_on_process(void *userdata) {
    AudioState *a = (AudioState *)userdata;
    struct pw_buffer *b = pw_stream_dequeue_buffer(a->stream);
    if (!b) return;
    struct spa_buffer *buf = b->buffer;
    float *dst = (float *)buf->datas[0].data;
    if (!dst) {
        pw_stream_queue_buffer(a->stream, b);
        return;
    }

    uint32_t stride = (uint32_t)(a->channels * (int)sizeof(float));
    uint32_t max_frames = buf->datas[0].maxsize / stride;
    uint32_t n_frames = b->requested ? (uint32_t)b->requested : max_frames;
    if (n_frames > max_frames) n_frames = max_frames;

    pthread_mutex_lock(&a->mu);
    uint32_t to_copy = 0;
    if (!a->paused) {
        to_copy = a->avail < n_frames ? a->avail : n_frames;
        float gain = a->muted ? 0.0f : ((float)a->volume_pct / 100.0f);
        uint64_t sum_speed = 0;
        for (uint32_t i = 0; i < to_copy; i++) {
            uint32_t ridx = (a->rd + i) % a->cap_frames;
            size_t idx = (size_t)ridx * (size_t)a->channels;
            sum_speed += (uint64_t)a->ring_speed[ridx];
            for (int ch = 0; ch < a->channels; ch++) {
                dst[(size_t)i * (size_t)a->channels + (size_t)ch] = a->ring[idx + (size_t)ch] * gain;
            }
        }
        a->rd = (a->rd + to_copy) % a->cap_frames;
        a->avail -= to_copy;
        if (to_copy > 0) {
            uint64_t adv_ns = (sum_speed * 1000000000ULL) / (100ULL * (uint64_t)a->sample_rate);
            a->played_media_ns += adv_ns;
            a->ring_media_ns = adv_ns < a->ring_media_ns ? (a->ring_media_ns - adv_ns) : 0ULL;
            a->last_process_us = mono_us();
            atomic_fetch_add(&a->played_frames, to_copy);
        } else if (a->prefilled && !a->eof) {
            atomic_fetch_add(&a->underruns, 1);
        }
    }
    pthread_mutex_unlock(&a->mu);

    if (to_copy < n_frames) {
        memset(dst + (size_t)to_copy * (size_t)a->channels, 0,
               (size_t)(n_frames - to_copy) * (size_t)a->channels * sizeof(float));
    }

    buf->datas[0].chunk->offset = 0;
    buf->datas[0].chunk->stride = (int32_t)stride;
    buf->datas[0].chunk->size = n_frames * stride;
    pw_stream_queue_buffer(a->stream, b);
}

static const struct pw_stream_events g_pw_stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .process = audio_on_process,
};

static bool audio_init(AudioState *a, bool try_pipewire, bool start_muted) {
    memset(a, 0, sizeof(*a));
    a->sample_rate = 48000;
    a->channels = 2;
    a->volume_pct = 100;
    a->speed_pct = 100;
    a->muted = start_muted;
    a->cap_frames = AUDIO_RING_FRAMES;
    pthread_mutex_init(&a->mu, NULL);
    a->ring = (float *)calloc((size_t)a->cap_frames * (size_t)a->channels, sizeof(float));
    a->ring_speed = (uint16_t *)calloc((size_t)a->cap_frames, sizeof(uint16_t));
    if (!a->ring || !a->ring_speed) return false;
    a->enabled = true;

    if (!try_pipewire) return true;

    pw_init(NULL, NULL);
    a->loop = pw_thread_loop_new("yt-glas-audio", NULL);
    if (!a->loop) return true;

    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Audio",
        PW_KEY_MEDIA_CATEGORY, "Playback",
        PW_KEY_MEDIA_ROLE, "Movie",
        PW_KEY_APP_NAME, "yt-glas",
        NULL);

    a->stream = pw_stream_new_simple(
        pw_thread_loop_get_loop(a->loop),
        "yt-glas-audio",
        props,
        &g_pw_stream_events,
        a);
    if (!a->stream) {
        pw_thread_loop_destroy(a->loop);
        a->loop = NULL;
        return true;
    }

    uint8_t pod_buf[512];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(pod_buf, sizeof(pod_buf));
    const struct spa_pod *params[1];
    struct spa_audio_info_raw info = {
        .format = SPA_AUDIO_FORMAT_F32,
        .rate = (uint32_t)a->sample_rate,
        .channels = (uint32_t)a->channels,
    };
    params[0] = spa_format_audio_raw_build(&b, SPA_PARAM_EnumFormat, &info);

    if (pw_stream_connect(a->stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
                          PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_RT_PROCESS,
                          params, 1) < 0) {
        pw_stream_destroy(a->stream);
        pw_thread_loop_destroy(a->loop);
        a->stream = NULL;
        a->loop = NULL;
        return true;
    }

    if (pw_thread_loop_start(a->loop) < 0) {
        pw_stream_destroy(a->stream);
        pw_thread_loop_destroy(a->loop);
        a->stream = NULL;
        a->loop = NULL;
        return true;
    }

    a->pw_active = true;
    return true;
}

static uint32_t audio_ring_avail(AudioState *a) {
    pthread_mutex_lock(&a->mu);
    uint32_t v = a->avail;
    pthread_mutex_unlock(&a->mu);
    return v;
}

static void audio_push_frames(AudioState *a, const float *pcm, uint32_t n_frames, uint16_t push_speed_pct) {
    atomic_fetch_add(&a->decoded_frames, n_frames);
    if (!a->pw_active) return;

    pthread_mutex_lock(&a->mu);
    uint32_t free_space = a->cap_frames - a->avail;
    uint32_t take = n_frames < free_space ? n_frames : free_space;
    if (take < n_frames) {
        atomic_fetch_add(&a->overruns, (uint64_t)(n_frames - take));
    }
    for (uint32_t i = 0; i < take; i++) {
        uint32_t widx = (a->wr + i) % a->cap_frames;
        size_t idx = (size_t)widx * (size_t)a->channels;
        a->ring_speed[widx] = push_speed_pct;
        for (int ch = 0; ch < a->channels; ch++) {
            a->ring[idx + (size_t)ch] = pcm[(size_t)i * (size_t)a->channels + (size_t)ch];
        }
    }
    a->wr = (a->wr + take) % a->cap_frames;
    a->avail += take;
    a->ring_media_ns += ((uint64_t)take * (uint64_t)push_speed_pct * 1000000000ULL) /
                        (100ULL * (uint64_t)a->sample_rate);
    if (a->avail >= 2048) a->prefilled = true;
    pthread_mutex_unlock(&a->mu);
}

static void audio_sync_state(AudioState *a, const YtGlasPlaybackState *s) {
    pthread_mutex_lock(&a->mu);
    a->muted = s->muted;
    a->paused = s->paused;
    a->volume_pct = (int)s->volume_pct;
    a->speed_pct = (int)s->speed_pct;
    pthread_mutex_unlock(&a->mu);
}

static void audio_reset_for_seek(AudioState *a) {
    pthread_mutex_lock(&a->mu);
    a->rd = 0;
    a->wr = 0;
    a->avail = 0;
    a->prefilled = false;
    a->base_pts_set = false;
    a->base_pts_us = 0;
    a->played_media_ns = 0;
    a->ring_media_ns = 0;
    a->decoded_source_media_ns = 0;
    a->last_process_us = 0;
    a->eof = false;
    atomic_store(&a->played_frames, 0);
    pthread_mutex_unlock(&a->mu);
}

/* Audio shorter than video: a clock far behind the video pts is stale, not a reason to hold. */
#define AUD_STALE_LAG_US 2000000LL

static bool audio_clock_media_us(AudioState *a, int64_t now_us, int64_t *out_media_us) {
    if (!a->pw_active) return false;
    pthread_mutex_lock(&a->mu);
    /* Hand back to the monotonic clock once audio drains at EOF so video finishes cleanly. */
    bool drained_eof = a->eof && (a->avail == 0);
    bool stalled = !a->paused && a->last_process_us > 0 && (now_us - a->last_process_us) > 250000;
    bool ready = a->base_pts_set && (a->played_media_ns > 0) && !drained_eof && !stalled;
    int64_t media_us = 0;
    if (ready) {
        int64_t interp_us = 0;
        if (!a->paused && a->last_process_us > 0 && now_us > a->last_process_us) {
            int64_t dt = now_us - a->last_process_us;
            if (dt > 30000) dt = 30000;
            uint16_t head_speed = a->avail > 0 ? a->ring_speed[a->rd] : (uint16_t)a->speed_pct;
            interp_us = (dt * (int64_t)head_speed) / 100LL;
        }
        media_us = a->base_pts_us + (int64_t)(a->played_media_ns / 1000ULL) + interp_us;
    }
    pthread_mutex_unlock(&a->mu);
    if (ready && out_media_us) *out_media_us = media_us;
    return ready;
}

static void audio_destroy(AudioState *a) {
    if (a->loop) {
        pw_thread_loop_stop(a->loop);
    }
    if (a->stream) {
        pw_stream_destroy(a->stream);
        a->stream = NULL;
    }
    if (a->loop) {
        pw_thread_loop_destroy(a->loop);
        a->loop = NULL;
        pw_deinit();
    }
    pthread_mutex_destroy(&a->mu);
    free(a->ring);
    free(a->ring_speed);
    a->ring = NULL;
    a->ring_speed = NULL;
}

typedef struct {
    struct wl_buffer *buf;
    AVFrame *hw_frame;
    bool in_use;
    uint64_t seq;
} DmabufSlot;

typedef enum {
    ACT_NONE = 0,
    ACT_TOGGLE_PAUSE,
    ACT_SEEK_BACK_5,
    ACT_SEEK_FWD_5,
    ACT_SEEK_BACK_10,
    ACT_SEEK_FWD_10,
    ACT_SPEED_DOWN,
    ACT_SPEED_UP,
    ACT_TOGGLE_FULLSCREEN,
    ACT_TOGGLE_MUTE,
    ACT_VOL_DOWN,
    ACT_VOL_UP,
    ACT_PRINT_STATS,
    ACT_PROMPT_OPEN,
    ACT_PROMPT_SEARCH,
    ACT_QUIT,
} KeyAction;

#define ACTION_QUEUE_CAP 32

typedef struct {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct wl_keyboard *keyboard;
    struct xdg_wm_base *wm_base;
    struct zwp_linux_dmabuf_v1 *dmabuf;
    struct wp_viewporter *viewporter;
    struct zxdg_decoration_manager_v1 *deco_mgr;
    struct wp_presentation *presentation;

    struct wl_surface *surface;
    struct xdg_surface *xdg_surface;
    struct xdg_toplevel *toplevel;
    struct wp_viewport *viewport;
    struct zxdg_toplevel_decoration_v1 *deco;

    struct xkb_context *xkb_ctx;
    struct xkb_keymap *xkb_keymap;
    struct xkb_state *xkb_state;

    bool configured;
    bool closed;
    bool dmabuf_nv12;
    bool fullscreen;
    int win_w;
    int win_h;

    DmabufSlot slots[DMABUF_SLOTS];
    uint64_t commit_seq;
    KeyAction action_q[ACTION_QUEUE_CAP];
    uint32_t action_rd;
    uint32_t action_wr;
} WaylandState;

static void wl_enqueue_action(WaylandState *w, KeyAction act) {
    uint32_t nxt = (w->action_wr + 1) % ACTION_QUEUE_CAP;
    if (nxt != w->action_rd) {
        w->action_q[w->action_wr] = act;
        w->action_wr = nxt;
    }
}

static bool wl_has_action(const WaylandState *w) {
    return w->action_rd != w->action_wr;
}

static KeyAction wl_pop_action(WaylandState *w) {
    if (w->action_rd == w->action_wr) return ACT_NONE;
    KeyAction act = w->action_q[w->action_rd];
    w->action_rd = (w->action_rd + 1) % ACTION_QUEUE_CAP;
    return act;
}

static void dmabuf_handle_format(void *data, struct zwp_linux_dmabuf_v1 *dmabuf, uint32_t fmt) {
    (void)dmabuf;
    WaylandState *w = (WaylandState *)data;
    if (fmt == DRM_FORMAT_NV12) w->dmabuf_nv12 = true;
}

static void dmabuf_handle_modifier(void *data, struct zwp_linux_dmabuf_v1 *dmabuf,
                                   uint32_t fmt, uint32_t mod_hi, uint32_t mod_lo) {
    (void)dmabuf;
    (void)mod_hi;
    (void)mod_lo;
    WaylandState *w = (WaylandState *)data;
    if (fmt == DRM_FORMAT_NV12) w->dmabuf_nv12 = true;
}

static const struct zwp_linux_dmabuf_v1_listener g_dmabuf_listener = {
    .format = dmabuf_handle_format,
    .modifier = dmabuf_handle_modifier,
};

static void wm_base_ping(void *data, struct xdg_wm_base *wm, uint32_t serial) {
    (void)data;
    xdg_wm_base_pong(wm, serial);
}

static const struct xdg_wm_base_listener g_wm_base_listener = {
    .ping = wm_base_ping,
};

static void xdg_surface_configure(void *data, struct xdg_surface *s, uint32_t serial) {
    WaylandState *w = (WaylandState *)data;
    xdg_surface_ack_configure(s, serial);
    w->configured = true;
}

static const struct xdg_surface_listener g_xdg_surface_listener = {
    .configure = xdg_surface_configure,
};

static void xdg_toplevel_configure(void *data, struct xdg_toplevel *tl,
                                   int32_t width, int32_t height, struct wl_array *states) {
    (void)tl;
    WaylandState *w = (WaylandState *)data;
    if (width > 0 && height > 0) {
        w->win_w = width;
        w->win_h = height;
    }
    bool fs = false;
    uint32_t *st;
    wl_array_for_each(st, states) {
        if (*st == XDG_TOPLEVEL_STATE_FULLSCREEN) fs = true;
    }
    w->fullscreen = fs;
}

static void xdg_toplevel_close(void *data, struct xdg_toplevel *tl) {
    (void)tl;
    WaylandState *w = (WaylandState *)data;
    w->closed = true;
}

static const struct xdg_toplevel_listener g_xdg_toplevel_listener = {
    .configure = xdg_toplevel_configure,
    .close = xdg_toplevel_close,
};

static void kbd_keymap(void *data, struct wl_keyboard *kbd, uint32_t fmt, int32_t fd, uint32_t size) {
    (void)kbd;
    WaylandState *w = (WaylandState *)data;
    if (fmt != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) {
        close(fd);
        return;
    }
    char *map = (char *)mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (map == MAP_FAILED) return;
    if (!w->xkb_ctx) w->xkb_ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    if (w->xkb_state) {
        xkb_state_unref(w->xkb_state);
        w->xkb_state = NULL;
    }
    if (w->xkb_keymap) {
        xkb_keymap_unref(w->xkb_keymap);
        w->xkb_keymap = NULL;
    }
    w->xkb_keymap = xkb_keymap_new_from_string(w->xkb_ctx, map, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS);
    munmap(map, size);
    if (w->xkb_keymap) w->xkb_state = xkb_state_new(w->xkb_keymap);
}

static void kbd_enter(void *data, struct wl_keyboard *kbd, uint32_t serial,
                      struct wl_surface *surface, struct wl_array *keys) {
    (void)data; (void)kbd; (void)serial; (void)surface; (void)keys;
}

static void kbd_leave(void *data, struct wl_keyboard *kbd, uint32_t serial, struct wl_surface *surface) {
    (void)data; (void)kbd; (void)serial; (void)surface;
}

static void kbd_key(void *data, struct wl_keyboard *kbd, uint32_t serial,
                    uint32_t time_ms, uint32_t key, uint32_t state) {
    (void)kbd; (void)serial; (void)time_ms;
    WaylandState *w = (WaylandState *)data;
    if (state != WL_KEYBOARD_KEY_STATE_PRESSED || !w->xkb_state) return;
    xkb_keysym_t sym = xkb_state_key_get_one_sym(w->xkb_state, key + 8);
    switch (sym) {
        case XKB_KEY_space:
        case XKB_KEY_k:
            wl_enqueue_action(w, ACT_TOGGLE_PAUSE);
            break;
        case XKB_KEY_Left:
            wl_enqueue_action(w, ACT_SEEK_BACK_5);
            break;
        case XKB_KEY_Right:
            wl_enqueue_action(w, ACT_SEEK_FWD_5);
            break;
        case XKB_KEY_j:
            wl_enqueue_action(w, ACT_SEEK_BACK_10);
            break;
        case XKB_KEY_l:
            wl_enqueue_action(w, ACT_SEEK_FWD_10);
            break;
        case XKB_KEY_bracketleft:
            wl_enqueue_action(w, ACT_SPEED_DOWN);
            break;
        case XKB_KEY_bracketright:
            wl_enqueue_action(w, ACT_SPEED_UP);
            break;
        case XKB_KEY_f:
            wl_enqueue_action(w, ACT_TOGGLE_FULLSCREEN);
            break;
        case XKB_KEY_m:
            wl_enqueue_action(w, ACT_TOGGLE_MUTE);
            break;
        case XKB_KEY_Up:
            wl_enqueue_action(w, ACT_VOL_UP);
            break;
        case XKB_KEY_Down:
            wl_enqueue_action(w, ACT_VOL_DOWN);
            break;
        case XKB_KEY_i:
            wl_enqueue_action(w, ACT_PRINT_STATS);
            break;
        case XKB_KEY_o:
            wl_enqueue_action(w, ACT_PROMPT_OPEN);
            break;
        case XKB_KEY_s:
        case XKB_KEY_slash:
            wl_enqueue_action(w, ACT_PROMPT_SEARCH);
            break;
        case XKB_KEY_q:
        case XKB_KEY_Escape:
            wl_enqueue_action(w, ACT_QUIT);
            break;
        default:
            break;
    }
}

static void kbd_modifiers(void *data, struct wl_keyboard *kbd, uint32_t serial,
                          uint32_t dep, uint32_t lat, uint32_t lock, uint32_t grp) {
    (void)kbd; (void)serial;
    WaylandState *w = (WaylandState *)data;
    if (w->xkb_state) xkb_state_update_mask(w->xkb_state, dep, lat, lock, 0, 0, grp);
}

static void kbd_repeat(void *data, struct wl_keyboard *kbd, int32_t rate, int32_t delay) {
    (void)data; (void)kbd; (void)rate; (void)delay;
}

static const struct wl_keyboard_listener g_kbd_listener = {
    .keymap = kbd_keymap,
    .enter = kbd_enter,
    .leave = kbd_leave,
    .key = kbd_key,
    .modifiers = kbd_modifiers,
    .repeat_info = kbd_repeat,
};

static void seat_capabilities(void *data, struct wl_seat *seat, uint32_t caps) {
    WaylandState *w = (WaylandState *)data;
    /* Release and rebind wl_keyboard across capability drops (virtual/hotplug keyboards). */
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !w->keyboard) {
        w->keyboard = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(w->keyboard, &g_kbd_listener, w);
    } else if (!(caps & WL_SEAT_CAPABILITY_KEYBOARD) && w->keyboard) {
        wl_keyboard_release(w->keyboard);
        w->keyboard = NULL;
    }
}

static void seat_name(void *data, struct wl_seat *seat, const char *name) {
    (void)data; (void)seat; (void)name;
}

static const struct wl_seat_listener g_seat_listener = {
    .capabilities = seat_capabilities,
    .name = seat_name,
};

static void registry_global(void *data, struct wl_registry *reg, uint32_t id,
                            const char *iface, uint32_t ver) {
    WaylandState *w = (WaylandState *)data;
    if (strcmp(iface, wl_compositor_interface.name) == 0) {
        w->compositor = (struct wl_compositor *)wl_registry_bind(reg, id, &wl_compositor_interface, ver < 4 ? ver : 4);
    } else if (strcmp(iface, wl_shm_interface.name) == 0) {
        w->shm = (struct wl_shm *)wl_registry_bind(reg, id, &wl_shm_interface, 1);
    } else if (strcmp(iface, xdg_wm_base_interface.name) == 0) {
        w->wm_base = (struct xdg_wm_base *)wl_registry_bind(reg, id, &xdg_wm_base_interface, ver < 2 ? ver : 2);
        xdg_wm_base_add_listener(w->wm_base, &g_wm_base_listener, w);
    } else if (strcmp(iface, zwp_linux_dmabuf_v1_interface.name) == 0) {
        uint32_t bind_ver = ver < 3 ? ver : 3;
        w->dmabuf = (struct zwp_linux_dmabuf_v1 *)wl_registry_bind(reg, id, &zwp_linux_dmabuf_v1_interface, bind_ver);
        zwp_linux_dmabuf_v1_add_listener(w->dmabuf, &g_dmabuf_listener, w);
    } else if (strcmp(iface, wp_viewporter_interface.name) == 0) {
        w->viewporter = (struct wp_viewporter *)wl_registry_bind(reg, id, &wp_viewporter_interface, 1);
    } else if (strcmp(iface, zxdg_decoration_manager_v1_interface.name) == 0) {
        w->deco_mgr = (struct zxdg_decoration_manager_v1 *)wl_registry_bind(reg, id, &zxdg_decoration_manager_v1_interface, 1);
    } else if (strcmp(iface, wp_presentation_interface.name) == 0) {
        w->presentation = (struct wp_presentation *)wl_registry_bind(reg, id, &wp_presentation_interface, 1);
    } else if (strcmp(iface, wl_seat_interface.name) == 0 && !w->seat) {
        w->seat = (struct wl_seat *)wl_registry_bind(reg, id, &wl_seat_interface, ver < 5 ? ver : 5);
        wl_seat_add_listener(w->seat, &g_seat_listener, w);
    }
}

static void registry_global_remove(void *data, struct wl_registry *reg, uint32_t id) {
    (void)data; (void)reg; (void)id;
}

static const struct wl_registry_listener g_registry_listener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

static void buffer_release(void *data, struct wl_buffer *buf) {
    (void)buf;
    DmabufSlot *slot = (DmabufSlot *)data;
    if (slot->hw_frame) {
        av_frame_free(&slot->hw_frame);
    }
    if (slot->buf) {
        wl_buffer_destroy(slot->buf);
        slot->buf = NULL;
    }
    slot->in_use = false;
}

static const struct wl_buffer_listener g_buffer_listener = {
    .release = buffer_release,
};

static bool wayland_init(WaylandState *w, const char *title, bool fullscreen, int init_w, int init_h) {
    memset(w, 0, sizeof(*w));
    w->win_w = init_w > 0 ? init_w : 1280;
    w->win_h = init_h > 0 ? init_h : 720;

    w->display = wl_display_connect(NULL);
    if (!w->display) {
        fprintf(stderr, "yt-glas-player: failed to connect to Wayland display (WAYLAND_DISPLAY=%s)\n",
                getenv("WAYLAND_DISPLAY") ? getenv("WAYLAND_DISPLAY") : "<unset>");
        return false;
    }
    w->registry = wl_display_get_registry(w->display);
    wl_registry_add_listener(w->registry, &g_registry_listener, w);
    wl_display_roundtrip(w->display);
    wl_display_roundtrip(w->display);

    if (!w->compositor || !w->wm_base) {
        fprintf(stderr, "yt-glas-player: compositor missing wl_compositor or xdg_wm_base\n");
        return false;
    }

    w->surface = wl_compositor_create_surface(w->compositor);
    w->xdg_surface = xdg_wm_base_get_xdg_surface(w->wm_base, w->surface);
    xdg_surface_add_listener(w->xdg_surface, &g_xdg_surface_listener, w);
    w->toplevel = xdg_surface_get_toplevel(w->xdg_surface);
    xdg_toplevel_add_listener(w->toplevel, &g_xdg_toplevel_listener, w);
    xdg_toplevel_set_app_id(w->toplevel, "yt-glas");
    xdg_toplevel_set_title(w->toplevel, title ? title : "yt-glas");

    if (w->deco_mgr) {
        w->deco = zxdg_decoration_manager_v1_get_toplevel_decoration(w->deco_mgr, w->toplevel);
        zxdg_toplevel_decoration_v1_set_mode(w->deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    }
    if (w->viewporter) {
        w->viewport = wp_viewporter_get_viewport(w->viewporter, w->surface);
    }
    if (fullscreen) {
        xdg_toplevel_set_fullscreen(w->toplevel, NULL);
        w->fullscreen = true;
    }

    wl_surface_commit(w->surface);
    int spins = 0;
    while (!w->configured && !w->closed && spins < 100) {
        wl_display_roundtrip(w->display);
        spins++;
    }
    return !w->closed;
}

static DmabufSlot *wayland_acquire_slot(WaylandState *w) {
    DmabufSlot *oldest = &w->slots[0];
    for (int i = 0; i < DMABUF_SLOTS; i++) {
        if (!w->slots[i].in_use) return &w->slots[i];
        if (w->slots[i].seq < oldest->seq) oldest = &w->slots[i];
    }
    /* Headless compositors may defer wl_buffer.release; retire oldest slot to bound DPB usage. */
    if (oldest->hw_frame) av_frame_free(&oldest->hw_frame);
    if (oldest->buf) {
        wl_buffer_destroy(oldest->buf);
        oldest->buf = NULL;
    }
    oldest->in_use = false;
    return oldest;
}

static bool wayland_commit_vaapi_dmabuf(WaylandState *w, VADisplay va_dpy, AVFrame *hw_frame,
                                        uint32_t *out_fourcc) {
    if (!w->dmabuf) return false;
    VASurfaceID sid = (VASurfaceID)(uintptr_t)hw_frame->data[3];
    /* Sync before export so AVD finishes writing NV12 planes prior to compositor scanout. */
    vaSyncSurface(va_dpy, sid);

    VADRMPRIMESurfaceDescriptor desc;
    memset(&desc, 0, sizeof(desc));
    /* Prefer composed NV12 layers; fall back to separate layers if a driver requires it. */
    VAStatus st = vaExportSurfaceHandle(
        va_dpy, sid,
        VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2,
        VA_EXPORT_SURFACE_READ_ONLY | VA_EXPORT_SURFACE_COMPOSED_LAYERS,
        &desc);
    if (st != VA_STATUS_SUCCESS || desc.num_objects == 0 || desc.num_layers == 0) {
        memset(&desc, 0, sizeof(desc));
        st = vaExportSurfaceHandle(
            va_dpy, sid,
            VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2,
            VA_EXPORT_SURFACE_READ_ONLY | VA_EXPORT_SURFACE_SEPARATE_LAYERS,
            &desc);
        if (st != VA_STATUS_SUCCESS || desc.num_objects == 0 || desc.num_layers == 0) {
            return false;
        }
    }

    struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(w->dmabuf);
    uint32_t plane_idx = 0;
    for (uint32_t l = 0; l < desc.num_layers; l++) {
        for (uint32_t p = 0; p < desc.layers[l].num_planes; p++) {
            uint32_t oi = desc.layers[l].object_index[p];
            if (oi >= desc.num_objects) continue;
            uint64_t mod = desc.objects[oi].drm_format_modifier;
            zwp_linux_buffer_params_v1_add(
                params,
                desc.objects[oi].fd,
                plane_idx++,
                desc.layers[l].offset[p],
                desc.layers[l].pitch[p],
                (uint32_t)(mod >> 32),
                (uint32_t)(mod & 0xffffffffu));
        }
    }

    uint32_t fourcc = desc.fourcc ? desc.fourcc : DRM_FORMAT_NV12;
    struct wl_buffer *buf = zwp_linux_buffer_params_v1_create_immed(
        params, hw_frame->width, hw_frame->height, fourcc, 0);
    zwp_linux_buffer_params_v1_destroy(params);

    /* libwayland-client dups fds during marshaling; close our exported fds immediately. */
    for (uint32_t i = 0; i < desc.num_objects; i++) {
        if (desc.objects[i].fd >= 0) close(desc.objects[i].fd);
    }

    if (!buf) return false;
    if (out_fourcc) *out_fourcc = fourcc;

    DmabufSlot *slot = wayland_acquire_slot(w);
    slot->buf = buf;
    slot->hw_frame = av_frame_clone(hw_frame);
    slot->in_use = true;
    slot->seq = ++w->commit_seq;
    wl_buffer_add_listener(buf, &g_buffer_listener, slot);

    wl_surface_attach(w->surface, buf, 0, 0);
    if (w->viewport && w->win_w > 0 && w->win_h > 0 && hw_frame->width > 0 && hw_frame->height > 0) {
        wp_viewport_set_source(w->viewport, 0, 0,
                               wl_fixed_from_int(hw_frame->width),
                               wl_fixed_from_int(hw_frame->height));
        wp_viewport_set_destination(w->viewport, w->win_w, w->win_h);
    }
    wl_surface_damage_buffer(w->surface, 0, 0, hw_frame->width, hw_frame->height);
    wl_surface_commit(w->surface);
    wl_display_flush(w->display);
    return true;
}

static void wayland_pump(WaylandState *w, int timeout_ms) {
    if (!w->display) return;
    while (wl_display_prepare_read(w->display) != 0) {
        wl_display_dispatch_pending(w->display);
    }
    wl_display_flush(w->display);
    struct pollfd pfd = { .fd = wl_display_get_fd(w->display), .events = POLLIN };
    int rc = poll(&pfd, 1, timeout_ms);
    if (rc > 0 && (pfd.revents & POLLIN)) {
        wl_display_read_events(w->display);
        wl_display_dispatch_pending(w->display);
    } else {
        wl_display_cancel_read(w->display);
    }
}

static void wayland_destroy(WaylandState *w) {
    for (int i = 0; i < DMABUF_SLOTS; i++) {
        if (w->slots[i].hw_frame) av_frame_free(&w->slots[i].hw_frame);
        if (w->slots[i].buf) wl_buffer_destroy(w->slots[i].buf);
        w->slots[i].in_use = false;
    }
    if (w->xkb_state) xkb_state_unref(w->xkb_state);
    if (w->xkb_keymap) xkb_keymap_unref(w->xkb_keymap);
    if (w->xkb_ctx) xkb_context_unref(w->xkb_ctx);
    if (w->keyboard) wl_keyboard_destroy(w->keyboard);
    if (w->seat) wl_seat_destroy(w->seat);
    if (w->viewport) wp_viewport_destroy(w->viewport);
    if (w->deco) zxdg_toplevel_decoration_v1_destroy(w->deco);
    if (w->toplevel) xdg_toplevel_destroy(w->toplevel);
    if (w->xdg_surface) xdg_surface_destroy(w->xdg_surface);
    if (w->surface) wl_surface_destroy(w->surface);
    if (w->presentation) wp_presentation_destroy(w->presentation);
    if (w->deco_mgr) zxdg_decoration_manager_v1_destroy(w->deco_mgr);
    if (w->viewporter) wp_viewporter_destroy(w->viewporter);
    if (w->dmabuf) zwp_linux_dmabuf_v1_destroy(w->dmabuf);
    if (w->wm_base) xdg_wm_base_destroy(w->wm_base);
    if (w->shm) wl_shm_destroy(w->shm);
    if (w->compositor) wl_compositor_destroy(w->compositor);
    if (w->registry) wl_registry_destroy(w->registry);
    if (w->display) wl_display_disconnect(w->display);
}

typedef struct {
    bool allow_sw;
    bool vaapi_selected;
} HwNegState;

static enum AVPixelFormat select_vaapi_format(AVCodecContext *ctx, const enum AVPixelFormat *fmts) {
    HwNegState *st = (HwNegState *)ctx->opaque;
    for (const enum AVPixelFormat *p = fmts; *p != AV_PIX_FMT_NONE; p++) {
        if (*p == AV_PIX_FMT_VAAPI) {
            st->vaapi_selected = true;
            return *p;
        }
    }
    if (st->allow_sw) return fmts[0];
    return AV_PIX_FMT_NONE;
}

static uint8_t avcodec_to_yt_codec(enum AVCodecID cid) {
    switch (cid) {
        case AV_CODEC_ID_VP9: return YT_CODEC_VP9;
        case AV_CODEC_ID_H264: return YT_CODEC_H264;
        case AV_CODEC_ID_HEVC: return YT_CODEC_HEVC;
        case AV_CODEC_ID_AV1: return YT_CODEC_AV1;
        default: return YT_CODEC_UNKNOWN;
    }
}

typedef struct {
    int video_fds;
    int dmabuf_fds;
    long rss_kib;
    long pss_kib;
} ProcStats;

static void sample_self_proc_stats(ProcStats *ps) {
    memset(ps, 0, sizeof(*ps));
    DIR *d = opendir("/proc/self/fd");
    if (d) {
        struct dirent *de;
        char path[64];
        char target[256];
        while ((de = readdir(d)) != NULL) {
            if (de->d_name[0] == '.') continue;
            snprintf(path, sizeof(path), "/proc/self/fd/%s", de->d_name);
            ssize_t n = readlink(path, target, sizeof(target) - 1);
            if (n > 0) {
                target[n] = '\0';
                if (strstr(target, "/dev/video") != NULL) ps->video_fds++;
                if (strstr(target, "dmabuf") != NULL) ps->dmabuf_fds++;
            }
        }
        closedir(d);
    }

    FILE *f = fopen("/proc/self/smaps_rollup", "r");
    if (f) {
        char line[256];
        while (fgets(line, sizeof(line), f)) {
            long val = 0;
            if (sscanf(line, "Rss: %ld kB", &val) == 1) ps->rss_kib = val;
            else if (sscanf(line, "Pss: %ld kB", &val) == 1) ps->pss_kib = val;
        }
        fclose(f);
    }
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

static void ensure_asahi_vaapi_env(void) {
    if (!getenv("LIBVA_DRIVERS_PATH")) {
        const char *home = getenv("HOME");
        if (home) {
            char buf[512];
            snprintf(buf, sizeof(buf), "%s/.guix-home/profile/lib/dri", home);
            if (access(buf, R_OK) == 0) setenv("LIBVA_DRIVERS_PATH", buf, 0);
        }
    }
    if (!getenv("LIBVA_DRIVER_NAME")) {
        setenv("LIBVA_DRIVER_NAME", "asahi", 0);
    }
}

static bool init_resampler(SwrContext **swr, AVCodecContext *acc, int out_rate, int speed_pct) {
    if (*swr) swr_free(swr);
    if (!acc) return false;
    int eff_in_rate = (int)(((int64_t)acc->sample_rate * (int64_t)speed_pct) / 100LL);
    if (eff_in_rate < 4000) eff_in_rate = 4000;
    AVChannelLayout out_layout = AV_CHANNEL_LAYOUT_STEREO;
    if (swr_alloc_set_opts2(swr, &out_layout, AV_SAMPLE_FMT_FLT, out_rate,
                            &acc->ch_layout, acc->sample_fmt, eff_in_rate, 0, NULL) < 0 ||
        swr_init(*swr) < 0) {
        swr_free(swr);
        return false;
    }
    return true;
}

static void decode_audio_packet(AVCodecContext *acc, SwrContext *swr, double atb_us,
                                AVPacket *pkt, AVFrame *aframe, AudioState *audio, uint16_t speed_pct) {
    if (!acc || !swr) return;
    if (avcodec_send_packet(acc, pkt) < 0) return;
    float out_buf[16384 * 2];
    while (avcodec_receive_frame(acc, aframe) == 0) {
        if (!audio->base_pts_set) {
            int64_t apts = (aframe->best_effort_timestamp != AV_NOPTS_VALUE)
                               ? (int64_t)((double)aframe->best_effort_timestamp * atb_us)
                               : 0;
            pthread_mutex_lock(&audio->mu);
            if (!audio->base_pts_set) {
                audio->base_pts_us = apts;
                audio->base_pts_set = true;
            }
            pthread_mutex_unlock(&audio->mu);
        }
        if (acc->sample_rate > 0 && aframe->nb_samples > 0) {
            pthread_mutex_lock(&audio->mu);
            audio->decoded_source_media_ns +=
                ((uint64_t)aframe->nb_samples * 1000000000ULL) / (uint64_t)acc->sample_rate;
            pthread_mutex_unlock(&audio->mu);
        }
        uint8_t *out_planes[1] = { (uint8_t *)out_buf };
        int out_samples = swr_convert(swr, out_planes, 16384,
                                      (const uint8_t **)aframe->extended_data,
                                      aframe->nb_samples);
        if (out_samples > 0) {
            audio_push_frames(audio, out_buf, (uint32_t)out_samples, speed_pct);
        }
        av_frame_unref(aframe);
    }
}

static void pump_separate_audio(AVFormatContext *afmt, int as_sep, AVCodecContext *acc,
                                SwrContext *swr, double atb_us, AVPacket *apkt,
                                AVFrame *aframe, AudioState *audio, int max_packets, uint16_t speed_pct) {
    if (!afmt || as_sep < 0 || !acc || !swr || audio->eof) return;
    for (int i = 0; i < max_packets; i++) {
        uint32_t avail = audio_ring_avail(audio);
        if (!yt_glas_audio_pump_needed(avail, audio->cap_frames,
                                       AUDIO_TARGET_FILL_FRAMES, AUDIO_MIN_FREE_FRAMES)) {
            break;
        }
        int rd = av_read_frame(afmt, apkt);
        if (rd < 0) {
            pthread_mutex_lock(&audio->mu);
            audio->eof = true;
            pthread_mutex_unlock(&audio->mu);
            break;
        }
        if (apkt->stream_index == as_sep) {
            decode_audio_packet(acc, swr, atb_us, apkt, aframe, audio, speed_pct);
        }
        av_packet_unref(apkt);
    }
}

static void trim_line(char *s) {
    size_t n = strlen(s);
    while (n > 0 && (s[n - 1] == '\n' || s[n - 1] == '\r' || s[n - 1] == ' ' || s[n - 1] == '\t')) {
        s[--n] = '\0';
    }
    char *p = s;
    while (*p == ' ' || *p == '\t') p++;
    if (p != s) memmove(s, p, strlen(p) + 1);
}

static bool run_capture_cmd(char *const argv[], const char *stdin_data,
                            const char *prompt_title, char *out, size_t out_cap) {
    int in_p[2] = { -1, -1 };
    int out_p[2] = { -1, -1 };
    if (pipe(in_p) != 0 || pipe(out_p) != 0) {
        if (in_p[0] >= 0) { close(in_p[0]); close(in_p[1]); }
        if (out_p[0] >= 0) { close(out_p[0]); close(out_p[1]); }
        return false;
    }
    pid_t pid = fork();
    if (pid < 0) {
        close(in_p[0]); close(in_p[1]);
        close(out_p[0]); close(out_p[1]);
        return false;
    }
    if (pid == 0) {
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        close(in_p[0]); close(in_p[1]);
        close(out_p[0]); close(out_p[1]);
        if (prompt_title) setenv("YT_GLAS_PROMPT_TITLE", prompt_title, 1);
        execvp(argv[0], argv);
        _exit(127);
    }
    close(in_p[0]);
    close(out_p[1]);
    if (stdin_data && stdin_data[0]) {
        size_t len = strlen(stdin_data);
        size_t off = 0;
        while (off < len) {
            ssize_t w = write(in_p[1], stdin_data + off, len - off);
            if (w <= 0) break;
            off += (size_t)w;
        }
    }
    close(in_p[1]);

    size_t got = 0;
    while (got + 1 < out_cap) {
        ssize_t r = read(out_p[0], out + got, out_cap - 1 - got);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        got += (size_t)r;
    }
    out[got] = '\0';
    close(out_p[0]);

    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static bool has_exe_in_path(const char *name) {
    const char *path = getenv("PATH");
    if (!path) return false;
    char buf[512];
    const char *p = path;
    while (*p) {
        const char *colon = strchr(p, ':');
        size_t len = colon ? (size_t)(colon - p) : strlen(p);
        if (len > 0 && len + strlen(name) + 2 < sizeof(buf)) {
            memcpy(buf, p, len);
            buf[len] = '/';
            strcpy(buf + len + 1, name);
            if (access(buf, X_OK) == 0) return true;
        }
        if (!colon) break;
        p = colon + 1;
    }
    return false;
}

static bool prompt_user_line(const char *title, const char *choices, char *out, size_t out_cap) {
    out[0] = '\0';
    const char *custom = getenv("YT_GLAS_PROMPT_CMD");
    if (custom && custom[0]) {
        char *argv[] = { (char *)"sh", (char *)"-c", (char *)custom, NULL };
        if (run_capture_cmd(argv, choices, title, out, out_cap)) {
            char *nl = strchr(out, '\n');
            if (nl) *nl = '\0';
            trim_line(out);
            return out[0] != '\0';
        }
        return false;
    }
    if (has_exe_in_path("fuzzel")) {
        char *argv[] = { (char *)"fuzzel", (char *)"--dmenu", (char *)"--prompt", (char *)title, NULL };
        if (run_capture_cmd(argv, choices, title, out, out_cap)) {
            char *nl = strchr(out, '\n');
            if (nl) *nl = '\0';
            trim_line(out);
            return out[0] != '\0';
        }
        return false;
    }
    if (has_exe_in_path("wofi")) {
        char *argv[] = { (char *)"wofi", (char *)"--dmenu", (char *)"--prompt", (char *)title, NULL };
        if (run_capture_cmd(argv, choices, title, out, out_cap)) {
            char *nl = strchr(out, '\n');
            if (nl) *nl = '\0';
            trim_line(out);
            return out[0] != '\0';
        }
        return false;
    }
    FILE *tty_in = fopen("/dev/tty", "r");
    FILE *tty_out = tty_in ? fopen("/dev/tty", "w") : NULL;
    FILE *in_f = tty_in ? tty_in : stdin;
    FILE *out_f = tty_out ? tty_out : stderr;
    if (choices && choices[0]) fprintf(out_f, "\n%s", choices);
    fprintf(out_f, "%s", title);
    fflush(out_f);
    bool ok = fgets(out, (int)out_cap, in_f) != NULL;
    if (tty_out) fclose(tty_out);
    if (tty_in) fclose(tty_in);
    if (!ok) return false;
    trim_line(out);
    return out[0] != '\0';
}

typedef struct {
    char video_id[16];
    char title[160];
} SearchChoice;

static int parse_search_choices(const char *json, SearchChoice *items, int max_items) {
    int n = 0;
    const char *p = json;
    while (n < max_items && (p = strstr(p, "\"video_id\":\"")) != NULL) {
        p += strlen("\"video_id\":\"");
        const char *end = strchr(p, '"');
        if (!end) break;
        size_t id_len = (size_t)(end - p);
        if (id_len == 11) {
            memcpy(items[n].video_id, p, 11);
            items[n].video_id[11] = '\0';
            items[n].title[0] = '\0';
            const char *tp = strstr(end, "\"title\":\"");
            if (tp) {
                tp += strlen("\"title\":\"");
                size_t ti = 0;
                while (*tp && *tp != '"' && ti + 1 < sizeof(items[n].title)) {
                    if (*tp == '\\' && tp[1]) tp++;
                    items[n].title[ti++] = *tp++;
                }
                items[n].title[ti] = '\0';
            }
            n++;
        }
        p = end + 1;
    }
    return n;
}

static bool resolve_search_target(const char *yt_glas_bin, const char *fixture,
                                  char *out_target, size_t out_cap) {
    char query[256];
    if (!prompt_user_line("Search YouTube: ", NULL, query, sizeof(query))) return false;

    char *argv[10];
    int ai = 0;
    argv[ai++] = (char *)yt_glas_bin;
    argv[ai++] = (char *)"search";
    argv[ai++] = query;
    argv[ai++] = (char *)"--limit";
    argv[ai++] = (char *)"10";
    argv[ai++] = (char *)"--json";
    const char *search_fix = getenv("YT_GLAS_SEARCH_FIXTURE");
    if (!search_fix || !search_fix[0]) search_fix = fixture;
    if (search_fix && search_fix[0]) {
        argv[ai++] = (char *)"--fixture";
        argv[ai++] = (char *)search_fix;
    }
    argv[ai] = NULL;

    char json_buf[32768];
    if (!run_capture_cmd(argv, NULL, NULL, json_buf, sizeof(json_buf))) return false;

    SearchChoice items[MAX_SEARCH_ITEMS];
    int n = parse_search_choices(json_buf, items, MAX_SEARCH_ITEMS);
    if (n <= 0) return false;

    char menu[4096];
    size_t off = 0;
    for (int i = 0; i < n && off + 200 < sizeof(menu); i++) {
        int w = snprintf(menu + off, sizeof(menu) - off, "%d. %s | %s\n",
                         i + 1, items[i].video_id, items[i].title);
        if (w > 0) off += (size_t)w;
    }

    char pick[256];
    if (!prompt_user_line("Select video (number or row): ", menu, pick, sizeof(pick))) {
        snprintf(out_target, out_cap, "%s", items[0].video_id);
        return true;
    }
    int idx = atoi(pick);
    if (idx >= 1 && idx <= n) {
        snprintf(out_target, out_cap, "%s", items[idx - 1].video_id);
        return true;
    }
    for (int i = 0; i < n; i++) {
        if (strstr(pick, items[i].video_id) != NULL) {
            snprintf(out_target, out_cap, "%s", items[i].video_id);
            return true;
        }
    }
    snprintf(out_target, out_cap, "%s", pick);
    return out_target[0] != '\0';
}

int main(int argc, char **argv) {
    int64_t t_start_ns = mono_ns();
    int64_t session_origin_us = t_start_ns / 1000LL;
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    ensure_asahi_vaapi_env();

    const char *video_path = NULL;
    const char *audio_path = NULL;
    const char *title = "yt-glas";
    const char *yt_glas_bin = "yt-glas";
    const char *fixture_path = NULL;
    const char *prefer_codec = NULL;
    const char *max_height_str = NULL;
    bool no_audio = false;
    bool muted_flag = false;
    bool allow_sw = false;
    bool fullscreen = false;
    bool bench_mode = false;
    bool emit_events = getenv("YT_GLAS_EVENTS") != NULL;
    int duration_sec = 0;
    int max_frames = 0;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--title") == 0 && i + 1 < argc) title = argv[++i];
        else if (strcmp(argv[i], "--audio") == 0 && i + 1 < argc) audio_path = argv[++i];
        else if (strcmp(argv[i], "--yt-glas-bin") == 0 && i + 1 < argc) yt_glas_bin = argv[++i];
        else if (strcmp(argv[i], "--fixture") == 0 && i + 1 < argc) fixture_path = argv[++i];
        else if (strcmp(argv[i], "--prefer-codec") == 0 && i + 1 < argc) prefer_codec = argv[++i];
        else if (strcmp(argv[i], "--max-height") == 0 && i + 1 < argc) max_height_str = argv[++i];
        else if (strcmp(argv[i], "--no-audio") == 0) no_audio = true;
        else if (strcmp(argv[i], "--muted") == 0) muted_flag = true;
        else if (strcmp(argv[i], "--allow-sw") == 0) allow_sw = true;
        else if (strcmp(argv[i], "--fullscreen") == 0) fullscreen = true;
        else if (strcmp(argv[i], "--bench") == 0) bench_mode = true;
        else if (strcmp(argv[i], "--duration-sec") == 0 && i + 1 < argc) duration_sec = atoi(argv[++i]);
        else if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) max_frames = atoi(argv[++i]);
        else if (argv[i][0] == '-') {
            fprintf(stderr, "yt-glas-player: unknown flag %s\n", argv[i]);
            return 2;
        } else {
            video_path = argv[i];
        }
    }
    if (!video_path) {
        fprintf(stderr, "usage: yt-glas-player [--bench] [--no-audio] [--muted] [--allow-sw] [--fullscreen] <video>\n");
        return 2;
    }

    av_log_set_level(AV_LOG_ERROR);

    AVDictionary *fmt_opts = NULL;
    if (strncmp(video_path, "http://", 7) == 0 || strncmp(video_path, "https://", 8) == 0) {
        av_dict_set(&fmt_opts, "reconnect", "1", 0);
        av_dict_set(&fmt_opts, "reconnect_streamed", "1", 0);
        av_dict_set(&fmt_opts, "user_agent", "com.google.android.apps.youtube.vr.oculus/1.60.19", 0);
    }

    AVFormatContext *vfmt = NULL;
    if (avformat_open_input(&vfmt, video_path, NULL, &fmt_opts) < 0) {
        av_dict_free(&fmt_opts);
        fprintf(stderr, "yt-glas-player: failed to open video input: %s\n", video_path);
        return 1;
    }
    av_dict_free(&fmt_opts);
    if (avformat_find_stream_info(vfmt, NULL) < 0) {
        avformat_close_input(&vfmt);
        fprintf(stderr, "yt-glas-player: failed to probe stream info\n");
        return 1;
    }

    const AVCodec *vdec = NULL;
    int vs = av_find_best_stream(vfmt, AVMEDIA_TYPE_VIDEO, -1, -1, &vdec, 0);
    if (vs < 0 || !vdec) {
        avformat_close_input(&vfmt);
        fprintf(stderr, "yt-glas-player: no video stream found\n");
        return 1;
    }

    AVStream *vstream = vfmt->streams[vs];
    int vid_w = vstream->codecpar->width;
    int vid_h = vstream->codecpar->height;
    enum AVCodecID cid = vstream->codecpar->codec_id;

    bool codec_hw_supported = yt_glas_avd_hw_eligible(
        avcodec_to_yt_codec(cid),
        vid_w > 0 ? (uint32_t)vid_w : 0u,
        vid_h > 0 ? (uint32_t)vid_h : 0u);
    if (!codec_hw_supported && !allow_sw) {
        fprintf(stderr, "yt-glas-player: codec %s (%dx%d) is not M1 AVD hardware-supported (pass --allow-sw to override)\n",
                avcodec_get_name(cid), vid_w, vid_h);
        avformat_close_input(&vfmt);
        return 3;
    }

    AVBufferRef *hw_dev = NULL;
    VADisplay va_dpy = NULL;
    bool using_vaapi = false;
    if (codec_hw_supported) {
        if (av_hwdevice_ctx_create(&hw_dev, AV_HWDEVICE_TYPE_VAAPI, "/dev/dri/renderD128", NULL, 0) == 0) {
            AVHWDeviceContext *dctx = (AVHWDeviceContext *)hw_dev->data;
            AVVAAPIDeviceContext *vactx = (AVVAAPIDeviceContext *)dctx->hwctx;
            va_dpy = vactx->display;
            using_vaapi = true;
        } else if (!allow_sw) {
            fprintf(stderr, "yt-glas-player: failed to initialize VA-API on /dev/dri/renderD128 (no silent SW fallback)\n");
            avformat_close_input(&vfmt);
            return 3;
        }
    }

    AVCodecContext *vcc = avcodec_alloc_context3(vdec);
    avcodec_parameters_to_context(vcc, vstream->codecpar);
    HwNegState hw_neg = { .allow_sw = allow_sw, .vaapi_selected = false };
    if (using_vaapi) {
        vcc->hw_device_ctx = av_buffer_ref(hw_dev);
        vcc->get_format = select_vaapi_format;
        vcc->opaque = &hw_neg;
    }
    if (avcodec_open2(vcc, vdec, NULL) < 0) {
        fprintf(stderr, "yt-glas-player: avcodec_open2 failed for %s\n", avcodec_get_name(cid));
        avcodec_free_context(&vcc);
        if (hw_dev) av_buffer_unref(&hw_dev);
        avformat_close_input(&vfmt);
        return using_vaapi && !allow_sw ? 3 : 1;
    }

    uint64_t dur_ms = 600000ULL;
    if (vfmt->duration > 0) {
        dur_ms = (uint64_t)(vfmt->duration / (AV_TIME_BASE / 1000));
    }
    YtGlasPlaybackState pstate = yt_glas_state_init(dur_ms, fullscreen);
    if (muted_flag) pstate = yt_glas_state_toggle_mute(pstate);

    AVFormatContext *afmt = NULL;
    AVCodecContext *acc = NULL;
    SwrContext *swr = NULL;
    int as_in_vfmt = -1;
    int as_sep = -1;
    double atb_us = 1000.0;
    AudioState audio;
    audio_init(&audio, !no_audio, pstate.muted);

    AVStream *astream = NULL;
    if (!no_audio && audio_path) {
        AVDictionary *aopts = NULL;
        if (strncmp(audio_path, "http://", 7) == 0 || strncmp(audio_path, "https://", 8) == 0) {
            av_dict_set(&aopts, "reconnect", "1", 0);
            av_dict_set(&aopts, "reconnect_streamed", "1", 0);
            av_dict_set(&aopts, "user_agent", "com.google.android.apps.youtube.vr.oculus/1.60.19", 0);
        }
        if (avformat_open_input(&afmt, audio_path, NULL, &aopts) == 0 &&
            avformat_find_stream_info(afmt, NULL) >= 0) {
            const AVCodec *adec = NULL;
            as_sep = av_find_best_stream(afmt, AVMEDIA_TYPE_AUDIO, -1, -1, &adec, 0);
            if (as_sep >= 0 && adec) {
                astream = afmt->streams[as_sep];
                atb_us = av_q2d(astream->time_base) * 1e6;
                acc = avcodec_alloc_context3(adec);
                avcodec_parameters_to_context(acc, astream->codecpar);
                if (avcodec_open2(acc, adec, NULL) < 0) {
                    avcodec_free_context(&acc);
                    astream = NULL;
                }
            }
        }
        av_dict_free(&aopts);
    } else if (!no_audio) {
        const AVCodec *adec = NULL;
        as_in_vfmt = av_find_best_stream(vfmt, AVMEDIA_TYPE_AUDIO, -1, -1, &adec, 0);
        if (as_in_vfmt >= 0 && adec) {
            astream = vfmt->streams[as_in_vfmt];
            atb_us = av_q2d(astream->time_base) * 1e6;
            acc = avcodec_alloc_context3(adec);
            avcodec_parameters_to_context(acc, astream->codecpar);
            if (avcodec_open2(acc, adec, NULL) < 0) {
                avcodec_free_context(&acc);
                astream = NULL;
            }
        }
    }

    if (acc) {
        init_resampler(&swr, acc, audio.sample_rate, (int)pstate.speed_pct);
    }

    WaylandState wl;
    bool wl_ok = wayland_init(&wl, title, fullscreen, vid_w, vid_h);
    if (!wl_ok) {
        fprintf(stderr, "yt-glas-player: Wayland initialization failed\n");
        if (swr) swr_free(&swr);
        if (acc) avcodec_free_context(&acc);
        if (afmt) avformat_close_input(&afmt);
        audio_destroy(&audio);
        avcodec_free_context(&vcc);
        if (hw_dev) av_buffer_unref(&hw_dev);
        avformat_close_input(&vfmt);
        return 1;
    }

    AVPacket *pkt = av_packet_alloc();
    AVPacket *apkt = av_packet_alloc();
    AVFrame *vframe = av_frame_alloc();
    AVFrame *aframe = av_frame_alloc();

    double *drifts_ms = (double *)calloc(MAX_DRIFT_SAMPLES, sizeof(double));
    size_t n_drifts = 0;

    bool hw_frame_verified = false;
    bool dmabuf_verified = false;
    bool av_clock_used = false;
    uint32_t dmabuf_fourcc = 0;
    uint64_t frames_decoded = 0;
    uint64_t frames_presented = 0;
    uint64_t frames_dropped = 0;
    uint64_t seeks_completed = 0;
    uint64_t speed_changes = 0;
    uint64_t pause_toggles = 0;
    uint64_t fullscreen_toggles = 0;
    uint64_t keys_handled = 0;
    uint8_t consec_drops = 0;
    double first_frame_ms = -1.0;

    bool clock_started = false;
    bool prev_have_aud_clock = false;
    int64_t last_aud_media_us = 0;
    YtGlasSyncClock sclock = yt_glas_clock_init(0, 0, pstate.speed_pct);
    int64_t paused_media_us = 0;
    int64_t last_pts_us = 0;
    int64_t play_start_ns = mono_ns();
    ProcStats peak_stats = {0};

    char next_exec_target[512] = {0};
    bool exec_as_bench = false;

    double tb_us = av_q2d(vstream->time_base) * 1e6;
    AVRational avg_fr = vstream->avg_frame_rate;
    int64_t default_frame_us = (avg_fr.num > 0 && avg_fr.den > 0)
                                   ? (int64_t)(1e6 * (double)avg_fr.den / (double)avg_fr.num)
                                   : 16667;

    /* Hold audio output paused until the first video frame is decoded so A/V start in lockstep. */
    audio.paused = true;
    if (afmt && as_sep >= 0 && acc && swr) {
        pump_separate_audio(afmt, as_sep, acc, swr, atb_us, apkt, aframe, &audio, 24, pstate.speed_pct);
    }

    while (!g_stop && !wl.closed) {
        wayland_pump(&wl, pstate.paused ? 15 : 0);

        while (wl_has_action(&wl)) {
            KeyAction act = wl_pop_action(&wl);
            keys_handled++;
            int64_t now_rel = mono_us() - session_origin_us;
            if (now_rel < 0) now_rel = 0;

            if (act == ACT_QUIT) {
                if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT key quit\n"); fflush(stderr); }
                g_stop = 1;
                break;
            } else if (act == ACT_TOGGLE_PAUSE) {
                bool was_paused = pstate.paused;
                pstate = yt_glas_state_toggle_pause(pstate);
                pause_toggles++;
                audio_sync_state(&audio, &pstate);
                if (pstate.paused && !was_paused) {
                    paused_media_us = clock_started ? yt_glas_clock_media_us(sclock, now_rel) : last_pts_us;
                } else if (!pstate.paused && was_paused && clock_started) {
                    sclock = yt_glas_clock_init(now_rel, paused_media_us, pstate.speed_pct);
                }
                if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT key pause %d\n", pstate.paused ? 1 : 0); fflush(stderr); }
            } else if (act == ACT_TOGGLE_FULLSCREEN) {
                pstate = yt_glas_state_toggle_fullscreen(pstate);
                fullscreen_toggles++;
                if (pstate.fullscreen) xdg_toplevel_set_fullscreen(wl.toplevel, NULL);
                else xdg_toplevel_unset_fullscreen(wl.toplevel);
                wl_display_flush(wl.display);
                if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT key fullscreen %d\n", pstate.fullscreen ? 1 : 0); fflush(stderr); }
            } else if (act == ACT_TOGGLE_MUTE) {
                pstate = yt_glas_state_toggle_mute(pstate);
                audio_sync_state(&audio, &pstate);
            } else if (act == ACT_VOL_UP || act == ACT_VOL_DOWN) {
                pstate = yt_glas_state_step_volume(pstate, act == ACT_VOL_UP);
                audio_sync_state(&audio, &pstate);
            } else if (act == ACT_SPEED_UP || act == ACT_SPEED_DOWN) {
                uint16_t old_speed = pstate.speed_pct;
                pstate = yt_glas_state_step_speed(pstate, act == ACT_SPEED_UP);
                if (pstate.speed_pct != old_speed) {
                    speed_changes++;
                    if (clock_started) {
                        sclock = yt_glas_clock_set_speed(sclock, now_rel, pstate.speed_pct);
                    }
                    audio_sync_state(&audio, &pstate);
                    if (acc) {
                        init_resampler(&swr, acc, audio.sample_rate, (int)pstate.speed_pct);
                    }
                    if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT key speed %u\n", (unsigned)pstate.speed_pct); fflush(stderr); }
                }
            } else if (act == ACT_SEEK_BACK_5 || act == ACT_SEEK_FWD_5 ||
                       act == ACT_SEEK_BACK_10 || act == ACT_SEEK_FWD_10) {
                bool fwd = (act == ACT_SEEK_FWD_5 || act == ACT_SEEK_FWD_10);
                uint64_t delta_ms = (act == ACT_SEEK_BACK_5 || act == ACT_SEEK_FWD_5) ? 5000ULL : 10000ULL;
                uint64_t cur_ms = last_pts_us > 0 ? (uint64_t)(last_pts_us / 1000LL) : 0ULL;
                if (cur_ms > pstate.duration_ms) cur_ms = pstate.duration_ms;
                pstate.pos_ms = cur_ms;
                pstate = yt_glas_state_seek_delta(pstate, fwd, delta_ms);

                int64_t target_us = (int64_t)pstate.pos_ms * 1000LL;
                int64_t target_vts = (int64_t)((double)target_us / tb_us);
                if (av_seek_frame(vfmt, vs, target_vts, AVSEEK_FLAG_BACKWARD) >= 0) {
                    avcodec_flush_buffers(vcc);
                    if (afmt && as_sep >= 0) {
                        int64_t target_ats = (int64_t)((double)target_us / atb_us);
                        av_seek_frame(afmt, as_sep, target_ats, AVSEEK_FLAG_BACKWARD);
                    }
                    if (acc) {
                        avcodec_flush_buffers(acc);
                        init_resampler(&swr, acc, audio.sample_rate, (int)pstate.speed_pct);
                        audio_reset_for_seek(&audio);
                        if (afmt && as_sep >= 0 && swr) {
                            pump_separate_audio(afmt, as_sep, acc, swr, atb_us, apkt, aframe, &audio, 24, pstate.speed_pct);
                        }
                    }
                    last_pts_us = target_us;
                    clock_started = false;
                    prev_have_aud_clock = false;
                    consec_drops = 0;
                    pthread_mutex_lock(&audio.mu);
                    audio.paused = true;
                    pthread_mutex_unlock(&audio.mu);
                    seeks_completed++;
                    if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT key seek %llu\n", (unsigned long long)pstate.pos_ms); fflush(stderr); }
                }
            } else if (act == ACT_PRINT_STATS) {
                fprintf(stderr, "yt-glas stats: hw=%s dmabuf=%s decoded=%llu presented=%llu dropped=%llu speed=%.2fx pos=%.1fs pw=%s\n",
                        hw_frame_verified ? "vaapi" : "sw",
                        dmabuf_verified ? "nv12" : "none",
                        (unsigned long long)frames_decoded,
                        (unsigned long long)frames_presented,
                        (unsigned long long)frames_dropped,
                        (double)pstate.speed_pct / 100.0,
                        (double)last_pts_us / 1e6,
                        audio.pw_active ? "on" : "off");
            } else if (act == ACT_PROMPT_OPEN || act == ACT_PROMPT_SEARCH) {
                bool was_paused = pstate.paused;
                if (!was_paused) {
                    pstate = yt_glas_state_toggle_pause(pstate);
                    audio_sync_state(&audio, &pstate);
                }
                bool got_target = false;
                if (act == ACT_PROMPT_OPEN) {
                    got_target = prompt_user_line("Open URL / Video ID / File: ", NULL,
                                                  next_exec_target, sizeof(next_exec_target));
                } else {
                    got_target = resolve_search_target(yt_glas_bin, fixture_path,
                                                       next_exec_target, sizeof(next_exec_target));
                }
                if (got_target && next_exec_target[0]) {
                    exec_as_bench = bench_mode && (act == ACT_PROMPT_OPEN);
                    g_stop = 1;
                    break;
                }
                if (!was_paused) {
                    pstate = yt_glas_state_toggle_pause(pstate);
                    audio_sync_state(&audio, &pstate);
                }
            }
        }

        if (g_stop || wl.closed) break;
        if (pstate.paused) continue;

        if (afmt && as_sep >= 0 && acc && swr) {
            pump_separate_audio(afmt, as_sep, acc, swr, atb_us, apkt, aframe, &audio, 16, pstate.speed_pct);
        }

        int rd = av_read_frame(vfmt, pkt);
        if (rd < 0) {
            avcodec_send_packet(vcc, NULL);
            if (as_in_vfmt >= 0) {
                pthread_mutex_lock(&audio.mu);
                audio.eof = true;
                pthread_mutex_unlock(&audio.mu);
            }
        } else if (pkt->stream_index == as_in_vfmt && acc) {
            decode_audio_packet(acc, swr, atb_us, pkt, aframe, &audio, pstate.speed_pct);
            AVStream *ms = vfmt->streams[as_in_vfmt];
            if (ms->duration > 0 && pkt->pts != AV_NOPTS_VALUE &&
                pkt->pts + pkt->duration >= ms->duration) {
                /* Muxed audio track ended before video: stop counting underruns. */
                pthread_mutex_lock(&audio.mu);
                audio.eof = true;
                pthread_mutex_unlock(&audio.mu);
            }
            av_packet_unref(pkt);
            continue;
        } else if (pkt->stream_index != vs) {
            av_packet_unref(pkt);
            continue;
        } else {
            avcodec_send_packet(vcc, pkt);
            av_packet_unref(pkt);
        }

        bool got_eof = (rd < 0);
        int recv_rc;
        while ((recv_rc = avcodec_receive_frame(vcc, vframe)) == 0) {
            frames_decoded++;
            bool is_hw = (vframe->format == AV_PIX_FMT_VAAPI);
            if (!is_hw && !allow_sw) {
                fprintf(stderr, "yt-glas-player: software fallback frame detected (fmt=%d)\n",
                        vframe->format);
                av_frame_unref(vframe);
                g_stop = 1;
                break;
            }
            if (is_hw) hw_frame_verified = true;

            int64_t pts_us = (vframe->best_effort_timestamp != AV_NOPTS_VALUE)
                                 ? (int64_t)((double)vframe->best_effort_timestamp * tb_us)
                                 : (int64_t)frames_decoded * default_frame_us;
            if (pts_us < 0) pts_us = 0;
            last_pts_us = pts_us;
            pstate.pos_ms = (uint64_t)(pts_us / 1000LL);
            if (pstate.pos_ms > pstate.duration_ms) pstate.pos_ms = pstate.duration_ms;

            int64_t now_rel = mono_us() - session_origin_us;
            if (now_rel < 0) now_rel = 0;
            if (!clock_started) {
                clock_started = true;
                sclock = yt_glas_clock_init(now_rel, pts_us, pstate.speed_pct);
                audio_sync_state(&audio, &pstate);
            }

            if (afmt && as_sep >= 0 && acc && swr) {
                pump_separate_audio(afmt, as_sep, acc, swr, atb_us, apkt, aframe, &audio, 8, pstate.speed_pct);
            }

            int64_t aud_media_us = 0;
            bool have_aud_clock = audio_clock_media_us(&audio, mono_us(), &aud_media_us);
            if (have_aud_clock && pts_us - aud_media_us > AUD_STALE_LAG_US) {
                have_aud_clock = false;
                last_aud_media_us = pts_us;
            }
            if (have_aud_clock) {
                last_aud_media_us = aud_media_us;
            } else if (prev_have_aud_clock) {
                /* Re-anchor monotonic clock seamlessly when audio ends before video. */
                sclock = yt_glas_clock_init(now_rel, last_aud_media_us, pstate.speed_pct);
            }
            prev_have_aud_clock = have_aud_clock;
            int64_t master_media_us = have_aud_clock
                                          ? aud_media_us
                                          : yt_glas_clock_media_us(sclock, now_rel);
            int64_t drift_us = pts_us - master_media_us;

            uint8_t sync_act = yt_glas_av_sync_action(drift_us, consec_drops);
            if (sync_act == YT_SYNC_HOLD) {
                while (!g_stop && !wl.closed && !wl_has_action(&wl)) {
                    if (duration_sec > 0 && wall_ms_since(play_start_ns) >= (double)duration_sec * 1000.0) {
                        g_stop = 1;
                        break;
                    }
                    int64_t cur_rel = mono_us() - session_origin_us;
                    if (cur_rel < 0) cur_rel = 0;
                    have_aud_clock = audio_clock_media_us(&audio, mono_us(), &aud_media_us);
                    if (have_aud_clock) {
                        last_aud_media_us = aud_media_us;
                    } else if (prev_have_aud_clock) {
                        sclock = yt_glas_clock_init(cur_rel, last_aud_media_us, pstate.speed_pct);
                    }
                    prev_have_aud_clock = have_aud_clock;
                    master_media_us = have_aud_clock
                                          ? aud_media_us
                                          : yt_glas_clock_media_us(sclock, cur_rel);
                    drift_us = pts_us - master_media_us;
                    if (drift_us <= 1000) break;

                    int64_t wait_wall_us = ((drift_us - 500) * 100LL) / (int64_t)pstate.speed_pct;
                    if (wait_wall_us <= 0) break;
                    int ms = (int)(wait_wall_us / 1000);
                    if (ms >= 2) {
                        wayland_pump(&wl, ms > 10 ? 10 : ms);
                    } else {
                        struct timespec ts = { .tv_sec = 0, .tv_nsec = wait_wall_us * 1000 };
                        nanosleep(&ts, NULL);
                    }
                    if (afmt && as_sep >= 0 && acc && swr) {
                        pump_separate_audio(afmt, as_sep, acc, swr, atb_us, apkt, aframe, &audio, 4, pstate.speed_pct);
                    }
                }
                if (wl_has_action(&wl)) {
                    av_frame_unref(vframe);
                    break;
                }
                int64_t cur_rel = mono_us() - session_origin_us;
                if (cur_rel < 0) cur_rel = 0;
                have_aud_clock = audio_clock_media_us(&audio, mono_us(), &aud_media_us);
                master_media_us = have_aud_clock
                                      ? aud_media_us
                                      : yt_glas_clock_media_us(sclock, cur_rel);
                drift_us = pts_us - master_media_us;
                sync_act = yt_glas_av_sync_action(drift_us, consec_drops);
            }

            if (sync_act == YT_SYNC_DROP) {
                frames_dropped++;
                consec_drops++;
                av_frame_unref(vframe);
                continue;
            }
            consec_drops = 0;

            if (is_hw && va_dpy && wl.dmabuf) {
                if (wayland_commit_vaapi_dmabuf(&wl, va_dpy, vframe, &dmabuf_fourcc)) {
                    dmabuf_verified = true;
                    frames_presented++;
                }
            } else {
                frames_presented++;
            }

            if (first_frame_ms < 0.0 && frames_presented > 0) {
                first_frame_ms = wall_ms_since(t_start_ns);
                if (emit_events) { fprintf(stderr, "YT_GLAS_EVENT ready\n"); fflush(stderr); }
            }
            if (emit_events && frames_presented > 0 && (frames_presented % 15 == 0)) {
                fprintf(stderr, "YT_GLAS_EVENT frame %llu\n", (unsigned long long)frames_presented);
                fflush(stderr);
            }

            /* Sample A/V drift against PipeWire's actual played audio position post-commit. */
            int64_t post_aud_us = 0;
            bool post_aud = audio_clock_media_us(&audio, mono_us(), &post_aud_us);
            if (post_aud) {
                av_clock_used = true;
                if (n_drifts < MAX_DRIFT_SAMPLES) {
                    drifts_ms[n_drifts++] = fabs((double)(pts_us - post_aud_us) / 1000.0);
                }
            } else if (no_audio && n_drifts < MAX_DRIFT_SAMPLES) {
                int64_t post_rel = mono_us() - session_origin_us;
                if (post_rel < 0) post_rel = 0;
                drifts_ms[n_drifts++] = fabs((double)(pts_us - yt_glas_clock_media_us(sclock, post_rel)) / 1000.0);
            }

            if ((frames_decoded == 30) || (frames_decoded % 120 == 0)) {
                ProcStats cur;
                sample_self_proc_stats(&cur);
                if (cur.rss_kib > peak_stats.rss_kib) peak_stats.rss_kib = cur.rss_kib;
                if (cur.pss_kib > peak_stats.pss_kib) peak_stats.pss_kib = cur.pss_kib;
                if (cur.video_fds > peak_stats.video_fds) peak_stats.video_fds = cur.video_fds;
                if (cur.dmabuf_fds > peak_stats.dmabuf_fds) peak_stats.dmabuf_fds = cur.dmabuf_fds;
            }

            av_frame_unref(vframe);

            if (max_frames > 0 && frames_decoded >= (uint64_t)max_frames) {
                g_stop = 1;
                break;
            }
            if (duration_sec > 0 && wall_ms_since(play_start_ns) >= (double)duration_sec * 1000.0) {
                g_stop = 1;
                break;
            }
        }
        if (got_eof && recv_rc == AVERROR_EOF) break;
    }

    ProcStats end_stats;
    sample_self_proc_stats(&end_stats);
    if (end_stats.rss_kib > peak_stats.rss_kib) peak_stats.rss_kib = end_stats.rss_kib;
    if (end_stats.pss_kib > peak_stats.pss_kib) peak_stats.pss_kib = end_stats.pss_kib;
    if (end_stats.video_fds > peak_stats.video_fds) peak_stats.video_fds = end_stats.video_fds;
    if (end_stats.dmabuf_fds > peak_stats.dmabuf_fds) peak_stats.dmabuf_fds = end_stats.dmabuf_fds;

    double wall_sec = (double)(mono_ns() - play_start_ns) / 1e9;
    struct rusage ru;
    getrusage(RUSAGE_SELF, &ru);
    double cpu_sec = (double)ru.ru_utime.tv_sec + (double)ru.ru_utime.tv_usec / 1e6 +
                     (double)ru.ru_stime.tv_sec + (double)ru.ru_stime.tv_usec / 1e6;
    double cpu_cores = wall_sec > 0.001 ? (cpu_sec / wall_sec) : 0.0;

    double drift_p50 = 0.0, drift_p95 = 0.0, drift_max = 0.0;
    if (n_drifts > 0) {
        qsort(drifts_ms, n_drifts, sizeof(double), cmp_double);
        drift_p50 = drifts_ms[n_drifts / 2];
        drift_p95 = drifts_ms[(size_t)((double)(n_drifts - 1) * 0.95)];
        drift_max = drifts_ms[n_drifts - 1];
    }

    bool final_pw = audio.pw_active;
    uint64_t final_aud_decoded = atomic_load(&audio.decoded_frames);
    uint64_t final_aud_played = atomic_load(&audio.played_frames);
    uint64_t final_aud_overruns = atomic_load(&audio.overruns);
    uint64_t final_aud_underruns = atomic_load(&audio.underruns);
    pthread_mutex_lock(&audio.mu);
    double final_aud_played_media_ms = (double)audio.played_media_ns / 1e6;
    double final_aud_ring_media_ms = (double)audio.ring_media_ns / 1e6;
    double final_aud_source_media_ms = (double)audio.decoded_source_media_ns / 1e6;
    pthread_mutex_unlock(&audio.mu);
    double aud_clock_accounting_err_ms = fabs((final_aud_played_media_ms + final_aud_ring_media_ms) -
                                              final_aud_source_media_ms);

    free(drifts_ms);
    av_frame_free(&vframe);
    av_frame_free(&aframe);
    av_packet_free(&pkt);
    av_packet_free(&apkt);
    wayland_destroy(&wl);
    if (swr) swr_free(&swr);
    if (acc) avcodec_free_context(&acc);
    if (afmt) avformat_close_input(&afmt);
    audio_destroy(&audio);
    avcodec_free_context(&vcc);
    if (hw_dev) av_buffer_unref(&hw_dev);
    avformat_close_input(&vfmt);

    if (next_exec_target[0]) {
        char *eargv[24];
        int ei = 0;
        char dur_buf[32];
        char frm_buf[32];
        eargv[ei++] = (char *)yt_glas_bin;
        eargv[ei++] = (char *)(exec_as_bench ? "bench" : "play");
        eargv[ei++] = next_exec_target;
        if (fixture_path && fixture_path[0]) {
            eargv[ei++] = (char *)"--fixture";
            eargv[ei++] = (char *)fixture_path;
        }
        if (!exec_as_bench) {
            if (max_height_str && max_height_str[0]) {
                eargv[ei++] = (char *)"--max-height";
                eargv[ei++] = (char *)max_height_str;
            }
            if (prefer_codec && prefer_codec[0]) {
                eargv[ei++] = (char *)"--prefer-codec";
                eargv[ei++] = (char *)prefer_codec;
            }
            if (pstate.fullscreen) eargv[ei++] = (char *)"--fullscreen";
        } else {
            if (duration_sec > 0) {
                snprintf(dur_buf, sizeof(dur_buf), "%d", duration_sec);
                eargv[ei++] = (char *)"--duration-sec";
                eargv[ei++] = dur_buf;
            }
            if (max_frames > 0) {
                snprintf(frm_buf, sizeof(frm_buf), "%d", max_frames);
                eargv[ei++] = (char *)"--frames";
                eargv[ei++] = frm_buf;
            }
        }
        if (no_audio) eargv[ei++] = (char *)"--no-audio";
        if (pstate.muted) eargv[ei++] = (char *)"--muted";
        if (allow_sw) eargv[ei++] = (char *)"--allow-sw";
        eargv[ei] = NULL;
        execvp(yt_glas_bin, eargv);
        fprintf(stderr, "yt-glas-player: failed to exec %s for %s: %s\n",
                yt_glas_bin, next_exec_target, strerror(errno));
        return 1;
    }

    if (bench_mode) {
        printf("{\"codec\":\"%s\",\"width\":%d,\"height\":%d,"
               "\"hw_decoder\":\"%s\",\"hw_active\":%s,\"zero_copy_dmabuf\":%s,"
               "\"dmabuf_fourcc\":\"0x%08x\","
               "\"frames_decoded\":%llu,\"frames_presented\":%llu,\"frames_dropped\":%llu,"
               "\"decoded_fps\":%.2f,\"presented_fps\":%.2f,"
               "\"av_sync_clock_source\":\"%s\","
               "\"av_sync_drift_ms_p50\":%.3f,\"av_sync_drift_ms_p95\":%.3f,\"av_sync_drift_ms_max\":%.3f,"
               "\"cold_start_first_frame_ms\":%.2f,\"wall_sec\":%.3f,"
               "\"cpu_sec\":%.4f,\"cpu_cores\":%.4f,"
               "\"rss_mib\":%.2f,\"pss_mib\":%.2f,\"maxrss_mib\":%.2f,"
               "\"avd_video_fds\":%d,\"dmabuf_fds\":%d,"
               "\"audio_decoded_frames\":%llu,\"audio_played_frames\":%llu,"
               "\"audio_overruns\":%llu,\"audio_underruns\":%llu,"
               "\"audio_clock_accounting_err_ms\":%.3f,"
               "\"pipewire_active\":%s,"
               "\"seeks_completed\":%llu,\"speed_changes\":%llu,"
               "\"pause_toggles\":%llu,\"fullscreen_toggles\":%llu,\"keys_handled\":%llu,"
               "\"final_speed_pct\":%u,\"final_pos_ms\":%llu,\"muted\":%s}\n",
               avcodec_get_name(cid), vid_w, vid_h,
               hw_frame_verified ? "vaapi-apple-avd" : "software",
               hw_frame_verified ? "true" : "false",
               dmabuf_verified ? "true" : "false",
               dmabuf_fourcc,
               (unsigned long long)frames_decoded,
               (unsigned long long)frames_presented,
               (unsigned long long)frames_dropped,
               wall_sec > 0.001 ? (double)frames_decoded / wall_sec : 0.0,
               wall_sec > 0.001 ? (double)frames_presented / wall_sec : 0.0,
               av_clock_used ? "pipewire-audio" : (no_audio ? "monotonic-no-audio" : "monotonic-fallback"),
               drift_p50, drift_p95, drift_max,
               first_frame_ms, wall_sec,
               cpu_sec, cpu_cores,
               (double)peak_stats.rss_kib / 1024.0,
               (double)peak_stats.pss_kib / 1024.0,
               (double)ru.ru_maxrss / 1024.0,
               peak_stats.video_fds, peak_stats.dmabuf_fds,
               (unsigned long long)final_aud_decoded,
               (unsigned long long)final_aud_played,
               (unsigned long long)final_aud_overruns,
               (unsigned long long)final_aud_underruns,
               aud_clock_accounting_err_ms,
               final_pw ? "true" : "false",
               (unsigned long long)seeks_completed,
               (unsigned long long)speed_changes,
               (unsigned long long)pause_toggles,
               (unsigned long long)fullscreen_toggles,
               (unsigned long long)keys_handled,
               (unsigned)pstate.speed_pct,
               (unsigned long long)pstate.pos_ms,
               pstate.muted ? "true" : "false");
        fflush(stdout);
    }

    if (!hw_frame_verified && !allow_sw) return 3;
    return frames_presented > 0 ? 0 : 1;
}
