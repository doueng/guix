/*
 * GLAS optional Wayland frontend: shows an already-rendered DMA-BUF (linear ABGR8888, exported
 * by vk_glyph_runner after the AGX compute dispatch) in an xdg toplevel. Scrolling moves the
 * wp_viewport source rectangle over the tall buffer, so no re-dispatch is needed.
 * Scroll input: wl_pointer axis. `auto_steps` > 0 scrolls that many frames unattended, then exits.
 */
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <wayland-client.h>
#include "glas_wl.h"
#include "xdg-shell-client-protocol.h"
#include "linux-dmabuf-v1-client-protocol.h"
#include "viewporter-client-protocol.h"

#define DRM_FORMAT_ABGR8888 0x34324241u /* fourcc 'AB24' = Vulkan R8G8B8A8_UNORM bytes */

typedef struct {
    struct wl_compositor *comp;
    struct xdg_wm_base *wm;
    struct zwp_linux_dmabuf_v1 *dmabuf;
    struct wp_viewporter *vporter;
    struct wl_seat *seat;
    struct wl_pointer *ptr;
    int closed, configured;
    double scroll, max_scroll;
} Ui;

static void wm_ping(void *d, struct xdg_wm_base *wm, uint32_t s) { (void)d; xdg_wm_base_pong(wm, s); }
static const struct xdg_wm_base_listener wm_l = { wm_ping };

static void surf_cfg(void *d, struct xdg_surface *s, uint32_t serial) {
    ((Ui *)d)->configured = 1;
    xdg_surface_ack_configure(s, serial);
}
static const struct xdg_surface_listener surf_l = { surf_cfg };

static void top_cfg(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *s) {
    (void)d; (void)t; (void)w; (void)h; (void)s;
}
static void top_close(void *d, struct xdg_toplevel *t) { (void)t; ((Ui *)d)->closed = 1; }
static const struct xdg_toplevel_listener top_l = { top_cfg, top_close, NULL, NULL };

static void p_enter(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *f, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)p; (void)s; (void)f; (void)x; (void)y; }
static void p_leave(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *f) { (void)d; (void)p; (void)s; (void)f; }
static void p_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)p; (void)t; (void)x; (void)y; }
static void p_button(void *d, struct wl_pointer *p, uint32_t s, uint32_t t, uint32_t b, uint32_t st) { (void)d; (void)p; (void)s; (void)t; (void)b; (void)st; }
static void p_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t axis, wl_fixed_t v) {
    (void)p; (void)t;
    Ui *ui = d;
    if (axis != WL_POINTER_AXIS_VERTICAL_SCROLL) return;
    ui->scroll += wl_fixed_to_double(v);
    if (ui->scroll < 0) ui->scroll = 0;
    if (ui->scroll > ui->max_scroll) ui->scroll = ui->max_scroll;
}
static void p_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; }
static const struct wl_pointer_listener ptr_l = { p_enter, p_leave, p_motion, p_button, p_axis, p_frame, NULL, NULL, NULL, NULL };

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
    Ui *ui = d;
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !ui->ptr) {
        ui->ptr = wl_seat_get_pointer(s);
        wl_pointer_add_listener(ui->ptr, &ptr_l, ui);
    }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_l = { seat_caps, seat_name };

static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t ver) {
    Ui *ui = d;
    if (!strcmp(iface, "wl_compositor")) ui->comp = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(iface, "xdg_wm_base")) { ui->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1); xdg_wm_base_add_listener(ui->wm, &wm_l, ui); }
    else if (!strcmp(iface, "zwp_linux_dmabuf_v1") && ver >= 3) ui->dmabuf = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, 3);
    else if (!strcmp(iface, "wp_viewporter")) ui->vporter = wl_registry_bind(r, name, &wp_viewporter_interface, 1);
    else if (!strcmp(iface, "wl_seat")) { ui->seat = wl_registry_bind(r, name, &wl_seat_interface, 1); wl_seat_add_listener(ui->seat, &seat_l, ui); }
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = { reg_global, reg_remove };

int glas_wl_show(int fd, uint32_t w, uint32_t h, uint32_t stride, uint32_t win_h, int auto_steps) {
    Ui ui = {0};
    struct wl_display *dpy = wl_display_connect(NULL);
    if (!dpy) { fprintf(stderr, "glas-wl: cannot connect to Wayland display\n"); return 1; }
    struct wl_registry *reg = wl_display_get_registry(dpy);
    wl_registry_add_listener(reg, &reg_l, &ui);
    wl_display_roundtrip(dpy);
    if (!ui.comp || !ui.wm || !ui.dmabuf || !ui.vporter) {
        fprintf(stderr, "glas-wl: compositor lacks wl_compositor, xdg_wm_base, linux-dmabuf v3 or viewporter\n");
        return 1;
    }
    if (win_h > h) win_h = h;
    ui.max_scroll = (double)(h - win_h);

    struct zwp_linux_buffer_params_v1 *bp = zwp_linux_dmabuf_v1_create_params(ui.dmabuf);
    zwp_linux_buffer_params_v1_add(bp, fd, 0, 0, stride, 0, 0); /* modifier 0 == DRM_FORMAT_MOD_LINEAR */
    struct wl_buffer *buf = zwp_linux_buffer_params_v1_create_immed(bp, (int32_t)w, (int32_t)h, DRM_FORMAT_ABGR8888, 0);
    zwp_linux_buffer_params_v1_destroy(bp);

    struct wl_surface *surf = wl_compositor_create_surface(ui.comp);
    struct wp_viewport *vp = wp_viewporter_get_viewport(ui.vporter, surf);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(ui.wm, surf);
    xdg_surface_add_listener(xs, &surf_l, &ui);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(xs);
    xdg_toplevel_add_listener(top, &top_l, &ui);
    xdg_toplevel_set_title(top, "glas docs_reader");
    xdg_toplevel_set_app_id(top, "glas.docs_reader");
    wl_surface_commit(surf);
    while (!ui.configured && wl_display_dispatch(dpy) != -1) {}

    int frames = 0, step = 0;
    while (!ui.closed && (auto_steps == 0 || frames < auto_steps)) {
        if (auto_steps > 0 && ui.max_scroll > 0)
            ui.scroll = ui.max_scroll * (double)step++ / (double)(auto_steps > 1 ? auto_steps - 1 : 1);
        wp_viewport_set_source(vp, wl_fixed_from_int(0), wl_fixed_from_double(ui.scroll), wl_fixed_from_int((int)w), wl_fixed_from_int((int)win_h));
        wp_viewport_set_destination(vp, (int32_t)w, (int32_t)win_h);
        wl_surface_attach(surf, buf, 0, 0);
        wl_surface_damage_buffer(surf, 0, 0, (int32_t)w, (int32_t)h);
        wl_surface_commit(surf);
        frames++;
        if (wl_display_roundtrip(dpy) < 0) { fprintf(stderr, "glas-wl: protocol error\n"); return 1; }
        if (auto_steps == 0 && wl_display_dispatch(dpy) < 0) break;
    }
    printf("[glas-wl] presented %d frames, final scroll=%.0f/%.0f px\n", frames, ui.scroll, ui.max_scroll);
    wl_buffer_destroy(buf);
    wl_display_disconnect(dpy);
    return 0;
}
