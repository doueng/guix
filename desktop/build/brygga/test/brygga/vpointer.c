// vpointer: a virtual mouse for tests on the hidden display, whose sway
// seat has no pointer of its own (swaymsg's cursor commands reach no
// client then). It makes a pointer with wlr-virtual-pointer and runs its
// arguments in order:
//   at X Y        move to X,Y in the output's pixels
//   click N       N clicks of the left button, 60 ms apart
//   down / up     press or release the left button
//   wait MS       sleep
// e.g. vpointer at 25 10 click 2. bb build compiles it into target/.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <linux/input-event-codes.h>
#include <wayland-client.h>
#include "wlr-virtual-pointer-unstable-v1-client-protocol.h"

static struct wl_seat *seat;
static struct wl_output *output;
static int32_t out_w, out_h;
static struct zwlr_virtual_pointer_manager_v1 *mgr;

static void mode(void *d, struct wl_output *o, uint32_t f, int32_t w, int32_t h, int32_t r) {
  (void)d; (void)o; (void)r;
  if (f & WL_OUTPUT_MODE_CURRENT) { out_w = w; out_h = h; }
}
static void geom(void *d, struct wl_output *o, int32_t x, int32_t y, int32_t pw, int32_t ph, int32_t s, const char *m, const char *mo, int32_t t) {
  (void)d; (void)o; (void)x; (void)y; (void)pw; (void)ph; (void)s; (void)m; (void)mo; (void)t;
}
static void done(void *d, struct wl_output *o) { (void)d; (void)o; }
static void scale(void *d, struct wl_output *o, int32_t f) { (void)d; (void)o; (void)f; }
static void name(void *d, struct wl_output *o, const char *n) { (void)d; (void)o; (void)n; }
static const struct wl_output_listener out_listener = { geom, mode, done, scale, name, name };

static void global(void *d, struct wl_registry *r, uint32_t id, const char *iface, uint32_t v) {
  (void)d;
  if (!strcmp(iface, wl_seat_interface.name) && !seat) seat = wl_registry_bind(r, id, &wl_seat_interface, 1);
  else if (!strcmp(iface, wl_output_interface.name) && !output) {
    output = wl_registry_bind(r, id, &wl_output_interface, v < 4 ? v : 4);
    wl_output_add_listener(output, &out_listener, NULL);
  } else if (!strcmp(iface, zwlr_virtual_pointer_manager_v1_interface.name))
    mgr = wl_registry_bind(r, id, &zwlr_virtual_pointer_manager_v1_interface, 1);
}
static void global_remove(void *d, struct wl_registry *r, uint32_t id) { (void)d; (void)r; (void)id; }
static const struct wl_registry_listener reg_listener = { global, global_remove };

static uint32_t now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (uint32_t)(t.tv_sec * 1000 + t.tv_nsec / 1000000); }

int main(int argc, char **argv) {
  struct wl_display *dpy = wl_display_connect(NULL);
  if (!dpy) { fprintf(stderr, "vpointer: no display\n"); return 1; }
  struct wl_registry *reg = wl_display_get_registry(dpy);
  wl_registry_add_listener(reg, &reg_listener, NULL);
  wl_display_roundtrip(dpy); wl_display_roundtrip(dpy);
  if (!mgr || !seat || !out_w) { fprintf(stderr, "vpointer: no virtual pointer, seat or output\n"); return 1; }
  struct zwlr_virtual_pointer_v1 *p = zwlr_virtual_pointer_manager_v1_create_virtual_pointer(mgr, seat);
  wl_display_roundtrip(dpy);
  usleep(200000);  // clients bind the new pointer
  for (int i = 1; i < argc; i++) {
    if (!strcmp(argv[i], "at") && i + 2 < argc) {
      zwlr_virtual_pointer_v1_motion_absolute(p, now_ms(), (uint32_t)atoi(argv[i + 1]), (uint32_t)atoi(argv[i + 2]), (uint32_t)out_w, (uint32_t)out_h);
      zwlr_virtual_pointer_v1_frame(p); i += 2;
    } else if (!strcmp(argv[i], "click") && i + 1 < argc) {
      for (int n = atoi(argv[++i]); n > 0; n--) {
        zwlr_virtual_pointer_v1_button(p, now_ms(), BTN_LEFT, WL_POINTER_BUTTON_STATE_PRESSED); zwlr_virtual_pointer_v1_frame(p);
        wl_display_flush(dpy); usleep(20000);
        zwlr_virtual_pointer_v1_button(p, now_ms(), BTN_LEFT, WL_POINTER_BUTTON_STATE_RELEASED); zwlr_virtual_pointer_v1_frame(p);
        wl_display_flush(dpy); usleep(60000);
      }
    } else if (!strcmp(argv[i], "down") || !strcmp(argv[i], "up")) {
      zwlr_virtual_pointer_v1_button(p, now_ms(), BTN_LEFT, !strcmp(argv[i], "down") ? WL_POINTER_BUTTON_STATE_PRESSED : WL_POINTER_BUTTON_STATE_RELEASED);
      zwlr_virtual_pointer_v1_frame(p);
    } else if (!strcmp(argv[i], "wait") && i + 1 < argc) {
      wl_display_flush(dpy); usleep((useconds_t)atoi(argv[++i]) * 1000);
    }
    wl_display_roundtrip(dpy);
  }
  usleep(100000);
  zwlr_virtual_pointer_v1_destroy(p);
  wl_display_roundtrip(dpy);
  return 0;
}
