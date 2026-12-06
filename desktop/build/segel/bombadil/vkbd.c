/* A long-lived virtual keyboard for the segel Bombadil harness (T317).
 *
 * wtype makes a keyboard per call with its own keymap, so segel's key router
 * sees made-up keycodes and every call ends in a keyboard leave. This one
 * stays for the run and sends evdev codes under a US keymap, as the laptop's
 * keyboard does. Commands on stdin, one per line:
 *   k CODE 1|0   press or release an evdev key code
 *   m MASK       set the depressed modifier mask (shift 1, ctrl 4, alt 8, logo 64)
 * It prints "ready" once segel has the keyboard, and "sent" after each
 * command once segel has read it.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>
#include "virtual-keyboard-unstable-v1-client-protocol.h"

static struct wl_seat *seat;
static struct zwp_virtual_keyboard_manager_v1 *mgr;

static void global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t ver) {
    (void)d; (void)ver;
    if (!strcmp(iface, wl_seat_interface.name) && !seat) seat = wl_registry_bind(r, name, &wl_seat_interface, 1);
    else if (!strcmp(iface, zwp_virtual_keyboard_manager_v1_interface.name))
        mgr = wl_registry_bind(r, name, &zwp_virtual_keyboard_manager_v1_interface, 1);
}
static void global_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_listener = { .global = global, .global_remove = global_remove };

static uint32_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

int main(void) {
    struct wl_display *dpy = wl_display_connect(NULL);
    if (!dpy) { puts("error connect"); return 2; }
    struct wl_registry *reg = wl_display_get_registry(dpy);
    wl_registry_add_listener(reg, &reg_listener, NULL);
    wl_display_roundtrip(dpy);
    if (!seat || !mgr) { puts("error globals"); return 3; }
    struct zwp_virtual_keyboard_v1 *kb = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(mgr, seat);

    struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    struct xkb_rule_names names = { .rules = "evdev", .model = "pc105", .layout = "us" };
    struct xkb_keymap *km = xkb_keymap_new_from_names(ctx, &names, XKB_KEYMAP_COMPILE_NO_FLAGS);
    if (!km) { puts("error keymap"); return 4; }
    char *s = xkb_keymap_get_as_string(km, XKB_KEYMAP_FORMAT_TEXT_V1);
    size_t size = strlen(s) + 1;
    int fd = memfd_create("segel-vkbd-keymap", MFD_CLOEXEC);
    if (fd < 0 || write(fd, s, size) != (ssize_t)size) { puts("error memfd"); return 5; }
    zwp_virtual_keyboard_v1_keymap(kb, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, (uint32_t)size);
    wl_display_roundtrip(dpy);
    puts("ready");
    fflush(stdout);

    char line[128];
    while (fgets(line, sizeof line, stdin)) {
        unsigned a, b;
        if (sscanf(line, "k %u %u", &a, &b) == 2) zwp_virtual_keyboard_v1_key(kb, now_ms(), a, b);
        else if (sscanf(line, "m %u", &a) == 1) zwp_virtual_keyboard_v1_modifiers(kb, a, 0, 0, 0);
        else continue;
        if (wl_display_roundtrip(dpy) < 0) { puts("error disconnected"); return 6; }
        puts("sent");
        fflush(stdout);
    }
    zwp_virtual_keyboard_v1_destroy(kb);
    wl_display_roundtrip(dpy);
    return 0;
}
