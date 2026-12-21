#define _GNU_SOURCE
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "wlr-layer-shell-unstable-v1-client-protocol.h"

struct app {
    struct wl_display *display;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct xdg_wm_base *wm_base;
    struct wl_seat *seat;
    struct wl_keyboard *kbd;
    struct wl_pointer *ptr;
    struct wl_surface *surface;
    struct xdg_surface *xdg_surface;
    struct xdg_toplevel *toplevel;
    struct wl_surface *psurface;
    struct xdg_surface *pxdg;
    struct xdg_popup *popup;
    struct zwlr_layer_shell_v1 *layer_shell;
    struct zwlr_layer_surface_v1 *layer;
    int width, height, extra;
    uint32_t color;
    bool running;
    /* Whether the pointer has entered one of our surfaces and not left, and
       whether this enter's first motion was already reported: motion with
       no enter is the bug class that crashed slurp in a reused slot. */
    bool ptr_in, ptr_moved;
};

static void out(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
#include <stdarg.h>
static void out(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    putchar('\n');
    fflush(stdout);
}

static void buffer_release(void *data, struct wl_buffer *buf) { (void)data; wl_buffer_destroy(buf); }
static const struct wl_buffer_listener buf_listener = { .release = buffer_release };

static void draw(struct app *a, struct wl_surface *s, int w, int h, uint32_t color) {
    if (w <= 0) w = 320;
    if (h <= 0) h = 240;
    int stride = w * 4;
    size_t size = (size_t)stride * (size_t)h;
    int fd = memfd_create("segel-probe", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, (off_t)size) < 0) { if (fd >= 0) close(fd); return; }
    uint32_t *px = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (px == MAP_FAILED) { close(fd); return; }
    for (size_t i = 0; i < (size_t)w * (size_t)h; i++) px[i] = 0xff000000u | (color & 0xffffffu);
    munmap(px, size);
    struct wl_shm_pool *pool = wl_shm_create_pool(a->shm, fd, (int32_t)size);
    struct wl_buffer *buf = wl_shm_pool_create_buffer(pool, 0, w, h, stride, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    wl_buffer_add_listener(buf, &buf_listener, NULL);
    wl_surface_attach(s, buf, 0, 0);
    wl_surface_damage_buffer(s, 0, 0, w, h);
    wl_surface_commit(s);
}

static void ping(void *d, struct xdg_wm_base *b, uint32_t serial) { (void)d; xdg_wm_base_pong(b, serial); }
static const struct xdg_wm_base_listener wm_base_listener = { .ping = ping };

static void surface_configure(void *data, struct xdg_surface *xs, uint32_t serial) {
    struct app *a = data;
    xdg_surface_ack_configure(xs, serial);
    draw(a, a->surface, a->width + a->extra, a->height + a->extra, a->color);
}
static const struct xdg_surface_listener surface_listener = { .configure = surface_configure };

static void tl_configure(void *data, struct xdg_toplevel *tl, int32_t w, int32_t h, struct wl_array *states) {
    (void)tl;
    struct app *a = data;
    if (w > 0) a->width = w;
    if (h > 0) a->height = h;
    char st[64] = "";
    uint32_t *s;
    wl_array_for_each(s, states) {
        if (*s == XDG_TOPLEVEL_STATE_FULLSCREEN) strcat(st, " fullscreen");
        if (*s == XDG_TOPLEVEL_STATE_MAXIMIZED) strcat(st, " maximized");
        if (*s == XDG_TOPLEVEL_STATE_ACTIVATED) strcat(st, " activated");
    }
    out("configure %d %d%s", w, h, st);
}
static void tl_close(void *data, struct xdg_toplevel *tl) { (void)tl; ((struct app *)data)->running = false; out("closed"); }
static void tl_bounds(void *d, struct xdg_toplevel *t, int32_t w, int32_t h) { (void)d; (void)t; (void)w; (void)h; }
static void tl_caps(void *d, struct xdg_toplevel *t, struct wl_array *c) { (void)d; (void)t; (void)c; }
static const struct xdg_toplevel_listener tl_listener = {
    .configure = tl_configure, .close = tl_close, .configure_bounds = tl_bounds, .wm_capabilities = tl_caps,
};

static void popup_xdg_configure(void *data, struct xdg_surface *xs, uint32_t serial) {
    struct app *a = data;
    xdg_surface_ack_configure(xs, serial);
    draw(a, a->psurface, 200, 120, ~a->color);
}
static const struct xdg_surface_listener popup_surface_listener = { .configure = popup_xdg_configure };
static void popup_configure(void *d, struct xdg_popup *p, int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)d; (void)p;
    out("popup configure %d %d %d %d", x, y, w, h);
}
static void popup_destroy(struct app *a) {
    if (a->popup) xdg_popup_destroy(a->popup);
    if (a->pxdg) xdg_surface_destroy(a->pxdg);
    if (a->psurface) wl_surface_destroy(a->psurface);
    a->popup = NULL; a->pxdg = NULL; a->psurface = NULL;
}
static void popup_done(void *d, struct xdg_popup *p) { (void)p; out("popup done"); popup_destroy(d); }
static void popup_repositioned(void *d, struct xdg_popup *p, uint32_t t) { (void)d; (void)p; (void)t; }
static const struct xdg_popup_listener popup_listener = {
    .configure = popup_configure, .popup_done = popup_done, .repositioned = popup_repositioned,
};

static void popup_open(struct app *a) {
    if (a->popup) return;
    struct xdg_positioner *pos = xdg_wm_base_create_positioner(a->wm_base);
    xdg_positioner_set_size(pos, 200, 120);
    xdg_positioner_set_anchor_rect(pos, 10, 10, 1, 1);
    xdg_positioner_set_anchor(pos, XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT);
    xdg_positioner_set_gravity(pos, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    xdg_positioner_set_constraint_adjustment(pos, XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_Y);
    a->psurface = wl_compositor_create_surface(a->compositor);
    a->pxdg = xdg_wm_base_get_xdg_surface(a->wm_base, a->psurface);
    xdg_surface_add_listener(a->pxdg, &popup_surface_listener, a);
    a->popup = xdg_surface_get_popup(a->pxdg, a->xdg_surface, pos);
    xdg_popup_add_listener(a->popup, &popup_listener, a);
    xdg_positioner_destroy(pos);
    wl_surface_commit(a->psurface);
}

static void layer_configure(void *data, struct zwlr_layer_surface_v1 *ls, uint32_t serial, uint32_t w, uint32_t h) {
    struct app *a = data;
    zwlr_layer_surface_v1_ack_configure(ls, serial);
    if (w > 0) a->width = (int)w;
    if (h > 0) a->height = (int)h;
    out("layer configure %u %u", w, h);
    draw(a, a->surface, a->width, a->height, a->color);
}
static void layer_closed(void *data, struct zwlr_layer_surface_v1 *ls) {
    (void)ls;
    ((struct app *)data)->running = false;
    out("layer closed");
}
static const struct zwlr_layer_surface_v1_listener layer_listener = { .configure = layer_configure, .closed = layer_closed };

/* SPEC is layer:<top|overlay|bottom|background>:<exclusive zone>:<keyboard 0|1>:<all|top>,
   the shapes slurp's picker (overlay, all edges, zone -1, keyboard) and a HUD or
   bar (top edge, a zone, no keyboard) take. */
static const char *mutant(void);

static bool layer_open(struct app *a, const char *spec) {
    char name[16] = "", anchor[8] = "";
    int zone = 0, kbd = 0;
    if (sscanf(spec, "layer:%15[a-z]:%d:%d:%7[a-z]", name, &zone, &kbd, anchor) != 4 || !a->layer_shell) return false;
    uint32_t layer = !strcmp(name, "overlay") ? ZWLR_LAYER_SHELL_V1_LAYER_OVERLAY
                   : !strcmp(name, "bottom") ? ZWLR_LAYER_SHELL_V1_LAYER_BOTTOM
                   : !strcmp(name, "background") ? ZWLR_LAYER_SHELL_V1_LAYER_BACKGROUND
                   : ZWLR_LAYER_SHELL_V1_LAYER_TOP;
    uint32_t edges = ZWLR_LAYER_SURFACE_V1_ANCHOR_TOP | ZWLR_LAYER_SURFACE_V1_ANCHOR_LEFT | ZWLR_LAYER_SURFACE_V1_ANCHOR_RIGHT;
    if (!strcmp(anchor, "all")) edges |= ZWLR_LAYER_SURFACE_V1_ANCHOR_BOTTOM;
    a->surface = wl_compositor_create_surface(a->compositor);
    a->layer = zwlr_layer_shell_v1_get_layer_surface(a->layer_shell, a->surface, NULL, layer, "segel-bombadil");
    zwlr_layer_surface_v1_add_listener(a->layer, &layer_listener, a);
    zwlr_layer_surface_v1_set_anchor(a->layer, edges);
    zwlr_layer_surface_v1_set_size(a->layer, 0, !strcmp(anchor, "all") ? 0 : 40);
    zwlr_layer_surface_v1_set_exclusive_zone(a->layer, zone);
    zwlr_layer_surface_v1_set_keyboard_interactivity(a->layer, strcmp(mutant(), "nokbd") ? (uint32_t)kbd : 0);
    wl_surface_commit(a->surface);
    return true;
}

static void kb_keymap(void *d, struct wl_keyboard *k, uint32_t f, int32_t fd, uint32_t sz) { (void)d; (void)k; (void)f; (void)sz; close(fd); }
static void kb_enter(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *su, struct wl_array *keys) {
    (void)d; (void)k; (void)s; (void)su; (void)keys; out("kbd enter");
}
static void kb_leave(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *su) { (void)d; (void)k; (void)s; (void)su; out("kbd leave"); }
static void kb_key(void *d, struct wl_keyboard *k, uint32_t s, uint32_t t, uint32_t key, uint32_t st) {
    (void)d; (void)k; (void)s; (void)t; out("key %u %u", key, st);
}
static void kb_mods(void *d, struct wl_keyboard *k, uint32_t s, uint32_t a, uint32_t b, uint32_t c, uint32_t g) {
    (void)d; (void)k; (void)s; (void)a; (void)b; (void)c; (void)g;
}
static void kb_repeat(void *d, struct wl_keyboard *k, int32_t r, int32_t de) { (void)d; (void)k; (void)r; (void)de; }
static const struct wl_keyboard_listener kb_listener = {
    .keymap = kb_keymap, .enter = kb_enter, .leave = kb_leave, .key = kb_key, .modifiers = kb_mods, .repeat_info = kb_repeat,
};

/* PROBE_MUTANT plants a client fault to prove the harness sees it: segv dies
   on the first motion as slurp once did; noenter forgets each enter; nokbd
   asks for no keyboard although its spec grabs it, so keys reach the windows
   underneath. */
static const char *mutant(void) { const char *m = getenv("PROBE_MUTANT"); return m ? m : ""; }

static void p_enter(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *su, wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)s; (void)su;
    struct app *a = d;
    a->ptr_in = strcmp(mutant(), "noenter") != 0;
    a->ptr_moved = false;
    out("ptr enter %.1f %.1f", wl_fixed_to_double(x), wl_fixed_to_double(y));
}
static void p_leave(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *su) {
    (void)p; (void)s; (void)su;
    ((struct app *)d)->ptr_in = false;
    out("ptr leave");
}
static void p_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)t;
    struct app *a = d;
    if (!strcmp(mutant(), "segv")) raise(SIGSEGV);
    if (!a->ptr_in) out("ptr motion-no-enter %.1f %.1f", wl_fixed_to_double(x), wl_fixed_to_double(y));
    else if (!a->ptr_moved) { a->ptr_moved = true; out("ptr motion"); }
}
static void p_button(void *d, struct wl_pointer *p, uint32_t s, uint32_t t, uint32_t b, uint32_t st) {
    (void)d; (void)p; (void)s; (void)t; out("ptr button %u %u", b, st);
}
static void p_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t a, wl_fixed_t v) { (void)d; (void)p; (void)t; (void)a; (void)v; }
/* The seat is bound at v5, so the server sends frame and the axis_* events:
   a NULL slot makes libwayland abort the probe on the first one. */
static void p_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; }
static void p_axis_source(void *d, struct wl_pointer *p, uint32_t s) { (void)d; (void)p; (void)s; }
static void p_axis_stop(void *d, struct wl_pointer *p, uint32_t t, uint32_t a) { (void)d; (void)p; (void)t; (void)a; }
static void p_axis_discrete(void *d, struct wl_pointer *p, uint32_t a, int32_t v) { (void)d; (void)p; (void)a; (void)v; }
static const struct wl_pointer_listener p_listener = {
    .enter = p_enter, .leave = p_leave, .motion = p_motion, .button = p_button, .axis = p_axis,
    .frame = p_frame, .axis_source = p_axis_source, .axis_stop = p_axis_stop, .axis_discrete = p_axis_discrete,
};

static void seat_caps(void *data, struct wl_seat *seat, uint32_t caps) {
    struct app *a = data;
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !a->kbd) {
        a->kbd = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(a->kbd, &kb_listener, a);
    }
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !a->ptr) {
        a->ptr = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(a->ptr, &p_listener, a);
    }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_listener = { .capabilities = seat_caps, .name = seat_name };

static void reg_global(void *data, struct wl_registry *reg, uint32_t name, const char *iface, uint32_t ver) {
    struct app *a = data;
    if (!strcmp(iface, wl_compositor_interface.name))
        a->compositor = wl_registry_bind(reg, name, &wl_compositor_interface, ver < 4 ? ver : 4);
    else if (!strcmp(iface, wl_shm_interface.name))
        a->shm = wl_registry_bind(reg, name, &wl_shm_interface, 1);
    else if (!strcmp(iface, xdg_wm_base_interface.name)) {
        a->wm_base = wl_registry_bind(reg, name, &xdg_wm_base_interface, ver < 3 ? ver : 3);
        xdg_wm_base_add_listener(a->wm_base, &wm_base_listener, a);
    } else if (!strcmp(iface, zwlr_layer_shell_v1_interface.name)) {
        a->layer_shell = wl_registry_bind(reg, name, &zwlr_layer_shell_v1_interface, 1);
    } else if (!strcmp(iface, wl_seat_interface.name) && !a->seat) {
        a->seat = wl_registry_bind(reg, name, &wl_seat_interface, ver < 5 ? ver : 5);
        wl_seat_add_listener(a->seat, &seat_listener, a);
    }
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_listener = { .global = reg_global, .global_remove = reg_remove };

static void command(struct app *a, char *line) {
    line[strcspn(line, "\r\n")] = 0;
    int w, h;
    if (a->layer) {
        if (!strcmp(line, "quit")) a->running = false;
        else if (!strcmp(line, "abort")) abort();
        wl_display_flush(a->display);
        return;
    }
    if (!strcmp(line, "fs")) xdg_toplevel_set_fullscreen(a->toplevel, NULL);
    else if (!strcmp(line, "unfs")) xdg_toplevel_unset_fullscreen(a->toplevel);
    else if (!strcmp(line, "max")) xdg_toplevel_set_maximized(a->toplevel);
    else if (!strcmp(line, "unmax")) xdg_toplevel_unset_maximized(a->toplevel);
    else if (!strcmp(line, "popup")) popup_open(a);
    else if (!strcmp(line, "popdown")) popup_destroy(a);
    else if (!strcmp(line, "grow")) { a->extra += 37; draw(a, a->surface, a->width + a->extra, a->height + a->extra, a->color); }
    else if (sscanf(line, "min %d %d", &w, &h) == 2) { xdg_toplevel_set_min_size(a->toplevel, w, h); wl_surface_commit(a->surface); }
    else if (!strncmp(line, "title ", 6)) xdg_toplevel_set_title(a->toplevel, line + 6);
    else if (!strcmp(line, "quit")) a->running = false;
    else if (!strcmp(line, "abort")) abort();
    wl_display_flush(a->display);
}

int main(int argc, char **argv) {
    struct app a = { .width = 320, .height = 240, .running = true };
    const char *app_id = argc > 1 ? argv[1] : "dev.engstrand.Probe";
    const char *title = argc > 2 ? argv[2] : "probe";
    a.color = argc > 3 ? (uint32_t)strtoul(argv[3], NULL, 16) : 0x89b4fa;
    a.display = wl_display_connect(NULL);
    if (!a.display) { out("error connect"); return 2; }
    struct wl_registry *reg = wl_display_get_registry(a.display);
    wl_registry_add_listener(reg, &reg_listener, &a);
    wl_display_roundtrip(a.display);
    if (!a.compositor || !a.shm || !a.wm_base) { out("error globals"); return 3; }
    wl_display_roundtrip(a.display);
    if (argc > 4 && !strncmp(argv[4], "layer:", 6)) {
        if (!layer_open(&a, argv[4])) { out("error layer"); return 4; }
    } else {
        a.surface = wl_compositor_create_surface(a.compositor);
        a.xdg_surface = xdg_wm_base_get_xdg_surface(a.wm_base, a.surface);
        xdg_surface_add_listener(a.xdg_surface, &surface_listener, &a);
        a.toplevel = xdg_surface_get_toplevel(a.xdg_surface);
        xdg_toplevel_add_listener(a.toplevel, &tl_listener, &a);
        xdg_toplevel_set_app_id(a.toplevel, app_id);
        xdg_toplevel_set_title(a.toplevel, title);
        wl_surface_commit(a.surface);
    }
    out("started %d", (int)getpid());

    char line[256];
    size_t len = 0;
    struct pollfd fds[2] = { { .fd = wl_display_get_fd(a.display), .events = POLLIN }, { .fd = 0, .events = POLLIN } };
    while (a.running) {
        while (wl_display_prepare_read(a.display) != 0) wl_display_dispatch_pending(a.display);
        wl_display_flush(a.display);
        if (poll(fds, 2, -1) < 0) { wl_display_cancel_read(a.display); break; }
        if (fds[0].revents & POLLIN) {
            if (wl_display_read_events(a.display) < 0) break;
        } else {
            wl_display_cancel_read(a.display);
        }
        if (fds[0].revents & (POLLHUP | POLLERR)) break;
        if (wl_display_dispatch_pending(a.display) < 0) break;
        if (fds[1].revents & (POLLIN | POLLHUP)) {
            ssize_t n = read(0, line + len, sizeof line - 1 - len);
            if (n <= 0) { fds[1].fd = -1; continue; }
            len += (size_t)n;
            line[len] = 0;
            char *nl;
            while ((nl = strchr(line, '\n'))) {
                *nl = 0;
                command(&a, line);
                memmove(line, nl + 1, len - (size_t)(nl + 1 - line) + 1);
                len -= (size_t)(nl + 1 - line);
            }
            if (len >= sizeof line - 1) len = 0;
        }
    }
    int err = wl_display_get_error(a.display);
    if (err) out("error protocol %d", err);
    wl_display_disconnect(a.display);
    out("exit");
    return 0;
}
