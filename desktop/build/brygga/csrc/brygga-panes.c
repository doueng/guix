// brygga-panes: one program that draws every Rex pane as a window of its own
// (T232 step 4, docs/own-compositor.html). It takes the place of the windows
// mode's shared Ghostty process and its brygga-render --relay children: each
// window speaks the relay protocol to the hub (brygga.windows) itself, keeps
// the pane's one libghostty-vt terminal, decoded from Rex's snapshot and fed
// the live bytes, and draws it with FreeType directly into a zero-copy
// zwp_linux_dmabuf_v1 linear DRM dumb buffer (via kernel ioctls, zero Mesa/LLVM
// overhead; falling back to wl_shm when no dumb-buffer DRM card or linear
// dmabuf support is available), with a single shared row-band scratch buffer
// and buffer release while suspended. So on our
// side a pane has one parser and no outer terminal, and a key goes from
// Wayland to the hub's socket without Ghostty or a pty in between.
//
//   brygga-panes --open HUB-SOCKET SLOT   ask the running brygga-panes for a
//                                       window (starting it when none runs)
//   brygga-panes --serve                  run it in the foreground
//
// Threads: the main thread owns Wayland, drawing and input. Each window has
// a reader thread for its hub connection, which decodes the snapshot and
// writes the live bytes into the terminal under the window's mutex, then
// wakes the main thread. Drawing copies the terminal into a render state
// under the mutex and paints the rows libghostty marks dirty outside it.
#define _GNU_SOURCE
#include <ghostty/vt.h>
#include <ft2build.h>
#include FT_FREETYPE_H
#include FT_OUTLINE_H
#include FT_TRUETYPE_TABLES_H
#include <fontconfig/fontconfig.h>
#include <png.h>
#include <wayland-client.h>
#include <wayland-cursor.h>
#include <xkbcommon/xkbcommon.h>
#include <drm/drm.h>
#include <drm/drm_fourcc.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include "xdg-shell-client-protocol.h"
#include "fractional-scale-v1-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "xdg-toplevel-tag-v1-client-protocol.h"
#include "linux-dmabuf-unstable-v1-client-protocol.h"
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/timerfd.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "obs-latency.h"

static long now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000L + t.tv_nsec / 1000000L; }
static double now_us(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e6 + t.tv_nsec / 1e3; }
static FILE *logf_;
static void say(const char *fmt, ...) {
  if (!logf_) return;
  va_list ap; va_start(ap, fmt); vfprintf(logf_, fmt, ap); va_end(ap); fflush(logf_);
}
static bool write_all(int fd, const void *p, size_t n) {
  const uint8_t *b = p;
  while (n) { ssize_t k = write(fd, b, n); if (k < 0) { if (errno == EINTR) continue; return false; } b += k; n -= (size_t)k; }
  return true;
}

// ---- settings: the person's Ghostty config, so a pane looks as it did ----
typedef struct { uint8_t r, g, b; } Rgb;
static struct {
  char family[256];
  double points;
  bool thicken;
  double opacity;
  Rgb bg, fg, cursor, cursor_text, sel_bg, sel_fg; bool has_cursor, has_cursor_text, has_sel, has_sel_fg;
  Rgb palette[256];
  GhosttyCursorStyle cursor_style;
  double pad_x, pad_y;  // points
  char style[4][64];  // font-style, -bold, -italic, -bold-italic: a face's style name, or empty for its weight
  char theme[128];
  uint64_t image_limit;  // bytes of Kitty images per pane (image-storage-limit)
  double scroll_precision, scroll_discrete;  // mouse-scroll-multiplier: touchpad, wheel
} cfg = { "monospace", 12, false, 1.0, {0x28,0x2c,0x34}, {0xff,0xff,0xff}, {0}, {0}, {0}, {0}, false, false, false, false, {{0}},
          GHOSTTY_CURSOR_STYLE_BLOCK, 2, 2, {"", "", "", ""}, "", 320000000, 1, 3 };

static bool parse_rgb(const char *s, Rgb *c) {
  while (*s == ' ') s++;
  if (*s == '#') s++;
  unsigned v; if (strlen(s) < 6 || sscanf(s, "%6x", &v) != 1) return false;
  c->r = (uint8_t)(v >> 16); c->g = (uint8_t)(v >> 8); c->b = (uint8_t)v;
  return true;
}
// Ghostty's mouse-scroll-multiplier: N for both, or precision:N and
// discrete:N, comma-separated; clamped as Ghostty does.
static void parse_scroll(char *v) {
  for (char *s = strtok(v, ","); s; s = strtok(NULL, ",")) {
    while (*s == ' ') s++;
    bool p = !strncmp(s, "precision:", 10), d = !strncmp(s, "discrete:", 9);
    double n = atof(p ? s + 10 : d ? s + 9 : s);
    n = n < 0.01 ? 0.01 : n > 10000 ? 10000 : n;
    if (!d) cfg.scroll_precision = n;
    if (!p) cfg.scroll_discrete = n;
  }
}
static void xterm_palette(void) {
  static const uint8_t base[16][3] = {{0,0,0},{205,0,0},{0,205,0},{205,205,0},{0,0,238},{205,0,205},{0,205,205},{229,229,229},
    {127,127,127},{255,0,0},{0,255,0},{255,255,0},{92,92,255},{255,0,255},{0,255,255},{255,255,255}};
  for (int i = 0; i < 16; i++) cfg.palette[i] = (Rgb){ base[i][0], base[i][1], base[i][2] };
  static const uint8_t steps[6] = { 0, 95, 135, 175, 215, 255 };
  for (int i = 0; i < 216; i++) cfg.palette[16 + i] = (Rgb){ steps[i / 36], steps[(i / 6) % 6], steps[i % 6] };
  for (int i = 0; i < 24; i++) { uint8_t v = (uint8_t)(8 + i * 10); cfg.palette[232 + i] = (Rgb){ v, v, v }; }
}
static void read_config(const char *path, bool theme);
static char config_dir[512];  // the directory of the file being read, for a relative config-file
static void config_line(char *line, bool theme) {
  char *h = strchr(line, '#'); if (h && (h == line || h[-1] == ' ') && !strstr(line, "= #") && !strstr(line, "=#")) *h = 0;
  char *eq = strchr(line, '='); if (!eq) return;
  *eq = 0; char *k = line, *v = eq + 1;
  while (*k == ' ' || *k == '\t') k++;
  for (char *e = k + strlen(k); e > k && (e[-1] == ' ' || e[-1] == '\t'); ) *--e = 0;
  while (*v == ' ' || *v == '\t') v++;
  for (char *e = v + strlen(v); e > v && (e[-1] == ' ' || e[-1] == '\t' || e[-1] == '\n' || e[-1] == '\r'); ) *--e = 0;
  if (*v == '"') { v++; char *q = strrchr(v, '"'); if (q) *q = 0; }
  if (!strcmp(k, "font-family") && !theme) snprintf(cfg.family, sizeof cfg.family, "%s", v);
  else if (!strcmp(k, "font-size") && !theme) cfg.points = atof(v);
  else if (!strcmp(k, "font-thicken") && !theme) cfg.thicken = !strcmp(v, "true");
  else if (!strcmp(k, "font-style") && !theme) snprintf(cfg.style[0], sizeof cfg.style[0], "%s", v);
  else if (!strcmp(k, "font-style-bold") && !theme) snprintf(cfg.style[1], sizeof cfg.style[1], "%s", v);
  else if (!strcmp(k, "font-style-italic") && !theme) snprintf(cfg.style[2], sizeof cfg.style[2], "%s", v);
  else if (!strcmp(k, "font-style-bold-italic") && !theme) snprintf(cfg.style[3], sizeof cfg.style[3], "%s", v);
  else if (!strcmp(k, "background-opacity") && !theme) cfg.opacity = atof(v);
  else if (!strcmp(k, "theme") && !theme) snprintf(cfg.theme, sizeof cfg.theme, "%s", v);
  else if (!strcmp(k, "window-padding-x") && !theme) cfg.pad_x = atof(v);
  else if (!strcmp(k, "window-padding-y") && !theme) cfg.pad_y = atof(v);
  else if (!strcmp(k, "mouse-scroll-multiplier") && !theme) parse_scroll(v);
  else if (!strcmp(k, "image-storage-limit") && !theme) cfg.image_limit = strtoull(v, NULL, 10);
  else if (!strcmp(k, "cursor-style") && !theme) {
    if (!strcmp(v, "underline")) cfg.cursor_style = GHOSTTY_CURSOR_STYLE_UNDERLINE;
    else if (!strcmp(v, "bar")) cfg.cursor_style = GHOSTTY_CURSOR_STYLE_BAR;
    else if (!strcmp(v, "block_hollow")) cfg.cursor_style = GHOSTTY_CURSOR_STYLE_BLOCK_HOLLOW;
    else cfg.cursor_style = GHOSTTY_CURSOR_STYLE_BLOCK;
  }
  else if (!strcmp(k, "background")) parse_rgb(v, &cfg.bg);
  else if (!strcmp(k, "foreground")) parse_rgb(v, &cfg.fg);
  else if (!strcmp(k, "cursor-color")) cfg.has_cursor = parse_rgb(v, &cfg.cursor);
  else if (!strcmp(k, "cursor-text")) cfg.has_cursor_text = parse_rgb(v, &cfg.cursor_text);
  else if (!strcmp(k, "selection-background")) cfg.has_sel = parse_rgb(v, &cfg.sel_bg);
  else if (!strcmp(k, "selection-foreground")) cfg.has_sel_fg = parse_rgb(v, &cfg.sel_fg);
  else if (!strcmp(k, "palette")) {
    int i = atoi(v); char *c = strchr(v, '=');
    if (c && i >= 0 && i < 256) parse_rgb(c + 1, &cfg.palette[i]);
  }
  else if (!strcmp(k, "config-file") && !theme) {
    // As in Ghostty: a relative path is from the including file's directory.
    char *p = v; if (*p == '?') p++;
    char full[1024];
    if (*p != '/' && config_dir[0]) { snprintf(full, sizeof full, "%s/%s", config_dir, p); p = full; }
    read_config(p, false);
  }
}
static void read_config(const char *path, bool theme) {
  FILE *f = fopen(path, "r"); if (!f) return;
  char saved[512]; snprintf(saved, sizeof saved, "%s", config_dir);
  snprintf(config_dir, sizeof config_dir, "%s", path);
  char *slash = strrchr(config_dir, '/'); if (slash) *slash = 0; else config_dir[0] = 0;
  char line[1024];
  while (fgets(line, sizeof line, f)) config_line(line, theme);
  fclose(f);
  snprintf(config_dir, sizeof config_dir, "%s", saved);
}
// Ghostty's themes: a name as written, or with dashes for spaces in any case
// (catppuccin-mocha is Catppuccin Mocha), in its share/ghostty/themes.
static bool theme_name_eq(const char *a, const char *b) {
  for (; *a && *b; a++, b++) {
    char x = (char)tolower((unsigned char)*a), y = (char)tolower((unsigned char)*b);
    if (x == ' ') x = '-'; if (y == ' ') y = '-';
    if (x != y) return false;
  }
  return !*a && !*b;
}
static void load_theme(void) {
  if (!cfg.theme[0]) return;
  char *t = cfg.theme, *dark = strstr(t, "dark:");
  if (dark) { t = dark + 5; char *c = strchr(t, ','); if (c) *c = 0; }
  // Ghostty's order: the config directory's themes, then its own.
  char dirs[9][512]; int nd = 0;
  const char *xch = getenv("XDG_CONFIG_HOME");
  if (xch && *xch) snprintf(dirs[nd++], 512, "%s/ghostty/themes", xch);
  snprintf(dirs[nd++], 512, "%s/.config/ghostty/themes", getenv("HOME") ? getenv("HOME") : "");
  const char *xd = getenv("XDG_DATA_DIRS"); char buf[4096]; snprintf(buf, sizeof buf, "%s", xd && *xd ? xd : "/usr/share");
  for (char *s = strtok(buf, ":"); s && nd < 9; s = strtok(NULL, ":")) snprintf(dirs[nd++], 512, "%s/ghostty/themes", s);
  for (int i = 0; i < nd; i++) {
    DIR *d = opendir(dirs[i]); if (!d) continue;
    struct dirent *e;
    while ((e = readdir(d))) {
      if (!strcmp(e->d_name, t) || theme_name_eq(e->d_name, t)) {
        char p[1100]; snprintf(p, sizeof p, "%s/%s", dirs[i], e->d_name);
        closedir(d); read_config(p, true); say("theme %s\n", p); return;
      }
    }
    closedir(d);
  }
  say("theme %s not found\n", t);
}
static void load_config(void) {
  xterm_palette();
  const char *home = getenv("HOME"); const char *xdg = getenv("XDG_CONFIG_HOME");
  char p[1024];
  if (xdg && *xdg) snprintf(p, sizeof p, "%s/ghostty/config", xdg); else snprintf(p, sizeof p, "%s/.config/ghostty/config", home ? home : "");
  read_config(p, false);
  const char *extra = getenv("BRYGGA_PANES_CONFIG");  // the pane config, as for Ghostty's --config-file
  if (extra && *extra) read_config(extra, false);
  load_theme();
  // The theme sets colors; the person's own lines win over it, as in Ghostty.
  read_config(p, false);
  if (extra && *extra) read_config(extra, false);
}

// ---- fonts: FreeType faces from fontconfig, one glyph cache per size ----
typedef struct { uint32_t cp; uint8_t style; uint8_t color; int16_t w, h, l, t; uint8_t *px; bool used; } Glyph;
#define GCAP 8192
typedef struct Font {
  int px;              // pixel size
  FT_Face face[4];     // regular, bold, italic, bold italic
  FT_Face fb[16]; int nfb;  // fallbacks, found as needed
  int cw, ch, asc, ul_pos, ul_th, st_pos, st_th;  // underline and strikethrough: top row from the cell's top, thickness
  Glyph *cache;
  struct Font *next;
} Font;
static FT_Library ft;
static Font *fonts;
static char face_path[4][1024]; static int face_index[4];
static FcFontSet *fallback_set; static FcCharSet *fallback_cs;

static void find_faces(void) {
  static const char *styles[4] = { "Regular", "Bold", "Italic", "Bold Italic" };
  static const int weights[4] = { FC_WEIGHT_REGULAR, FC_WEIGHT_BOLD, FC_WEIGHT_REGULAR, FC_WEIGHT_BOLD };
  static const int slants[4] = { FC_SLANT_ROMAN, FC_SLANT_ROMAN, FC_SLANT_ITALIC, FC_SLANT_ITALIC };
  FcInit();
  // A family that is not installed gets fontconfig's choice, as in Ghostty.
  const char *family = cfg.family;
  for (int i = 0; i < 4; i++) {
    FcPattern *pat = FcPatternCreate();
    FcPatternAddString(pat, FC_FAMILY, (const FcChar8 *)family);
    // A named style (Ghostty's font-style, as "Bold" for the regular text)
    // picks that face; otherwise the weight and slant do.
    if (cfg.style[i][0]) FcPatternAddString(pat, FC_STYLE, (const FcChar8 *)cfg.style[i]);
    else {
      FcPatternAddInteger(pat, FC_WEIGHT, weights[i]);
      FcPatternAddInteger(pat, FC_SLANT, slants[i]);
    }
    FcPatternAddInteger(pat, FC_SPACING, FC_MONO);
    FcConfigSubstitute(NULL, pat, FcMatchPattern); FcDefaultSubstitute(pat);
    FcResult r; FcPattern *m = FcFontMatch(NULL, pat, &r);
    FcChar8 *file = NULL; int idx = 0;
    if (m && FcPatternGetString(m, FC_FILE, 0, &file) == FcResultMatch) {
      snprintf(face_path[i], sizeof face_path[i], "%s", (const char *)file);
      FcPatternGetInteger(m, FC_INDEX, 0, &idx); face_index[i] = idx;
    }
    say("font %s: %s\n", styles[i], face_path[i]);
    if (i == 0) {
      FcPatternDel(pat, FC_SPACING);
      fallback_set = FcFontSort(NULL, pat, FcFalse, &fallback_cs, &r);
    }
    if (m) FcPatternDestroy(m);
    FcPatternDestroy(pat);
  }
}
static void set_size(FT_Face f, int px) {
  if (FT_IS_SCALABLE(f)) FT_Set_Pixel_Sizes(f, 0, (FT_UInt)px);
  else if (f->num_fixed_sizes) FT_Select_Size(f, 0);
}
static Font *font_for(int px) {
  for (Font *f = fonts; f; f = f->next) if (f->px == px) return f;
  Font *f = calloc(1, sizeof *f);
  f->px = px;
  for (int i = 0; i < 4; i++) {
    if (!face_path[i][0] || FT_New_Face(ft, face_path[i], face_index[i], &f->face[i])) f->face[i] = i ? f->face[0] : NULL;
    else set_size(f->face[i], px);
  }
  FT_Face r = f->face[0];
  if (!r) { fprintf(stderr, "brygga-panes: no font for %s\n", cfg.family); exit(1); }
  f->cw = 0;
  if (FT_Load_Char(r, 'M', FT_LOAD_DEFAULT) == 0) f->cw = (int)((r->glyph->advance.x + 32) >> 6);
  if (f->cw <= 0) f->cw = (int)((r->size->metrics.max_advance + 32) >> 6);
  // Ghostty's cell: the font's unrounded ascent, descent and line gap,
  // rounded once, with the baseline placed from the bottom.
  double a, d, g;
  if (FT_IS_SCALABLE(r)) {
    double ys = r->size->metrics.y_scale / 65536.0 / 64.0;
    a = r->ascender * ys; d = -r->descender * ys; g = r->height * ys - a - d;
    if (g < 0) g = 0;
  } else { a = r->size->metrics.ascender / 64.0; d = -r->size->metrics.descender / 64.0; g = 0; }
  f->ch = (int)lround(a + d + g);
  int from_bottom = (int)lround(d + g / 2 + (f->ch - (a + d + g)) / 2);
  f->asc = f->ch - from_bottom;
  if (FT_IS_SCALABLE(r)) {
    double scale = r->size->metrics.y_scale / 65536.0;
    // The font gives the underline's center; the cell wants its top row.
    double pos = r->underline_position * scale / 64.0, th = r->underline_thickness * scale / 64.0;
    f->ul_pos = (int)lround(f->asc - pos - th / 2);
    f->ul_th = (int)lround(th);
  } else { f->ul_pos = f->asc + 1; f->ul_th = 1; }
  if (f->ul_th < 1) f->ul_th = 1;
  // Strikethrough where the font puts it (OS/2), else a third of the way up
  // from the baseline, as Ghostty does.
  TT_OS2 *os2 = FT_IS_SCALABLE(r) ? FT_Get_Sfnt_Table(r, FT_SFNT_OS2) : NULL;
  if (os2 && os2->yStrikeoutSize > 0) {
    double scale = r->size->metrics.y_scale / 65536.0 / 64.0;
    f->st_th = (int)lround(os2->yStrikeoutSize * scale);
    f->st_pos = f->asc - (int)lround(os2->yStrikeoutPosition * scale);
  } else { f->st_th = f->ul_th; f->st_pos = f->asc - f->asc / 3; }
  if (f->st_th < 1) f->st_th = 1;
  if (f->ul_pos + f->ul_th > f->ch) f->ul_pos = f->ch - f->ul_th;
  f->cache = calloc(GCAP, sizeof(Glyph));
  f->next = fonts; fonts = f;
  say("font px %d cell %dx%d asc %d\n", px, f->cw, f->ch, f->asc);
  return f;
}
static FT_Face fallback_face(Font *f, uint32_t cp) {
  for (int i = 0; i < f->nfb; i++) if (FT_Get_Char_Index(f->fb[i], cp)) return f->fb[i];
  if (!fallback_set || f->nfb >= 16) return NULL;
  for (int i = 0; i < fallback_set->nfont; i++) {
    FcCharSet *cs = NULL;
    if (FcPatternGetCharSet(fallback_set->fonts[i], FC_CHARSET, 0, &cs) != FcResultMatch || !FcCharSetHasChar(cs, cp)) continue;
    FcChar8 *file = NULL; int idx = 0;
    if (FcPatternGetString(fallback_set->fonts[i], FC_FILE, 0, &file) != FcResultMatch) continue;
    FcPatternGetInteger(fallback_set->fonts[i], FC_INDEX, 0, &idx);
    FT_Face face;
    if (FT_New_Face(ft, (const char *)file, idx, &face)) continue;
    set_size(face, f->px);
    f->fb[f->nfb++] = face;
    say("fallback U+%04X: %s\n", cp, (const char *)file);
    return face;
  }
  return NULL;
}
// The glyph for CP in STYLE (0 to 3), its coverage or, for color emoji, its
// premultiplied BGRA pixels, scaled to the cell height.
static Glyph *glyph(Font *f, uint32_t cp, int style) {
  uint32_t hsh = (cp * 2654435761u) ^ (uint32_t)style;
  for (int probe = 0; probe < 8; probe++) {
    Glyph *g = &f->cache[(hsh + (uint32_t)probe) % GCAP];
    if (g->used && g->cp == cp && g->style == style) return g;
    if (!g->used) break;
  }
  Glyph *g = &f->cache[hsh % GCAP];
  for (int probe = 0; probe < 8; probe++) {
    Glyph *c = &f->cache[(hsh + (uint32_t)probe) % GCAP];
    if (!c->used) { g = c; break; }
  }
  free(g->px); memset(g, 0, sizeof *g);
  g->used = true; g->cp = cp; g->style = (uint8_t)style;
  FT_Face face = f->face[style];
  if (!FT_Get_Char_Index(face, cp)) { FT_Face fb = FT_Get_Char_Index(f->face[0], cp) ? f->face[0] : fallback_face(f, cp); if (fb) face = fb; }
  FT_Int32 flags = FT_LOAD_TARGET_LIGHT | FT_LOAD_COLOR;
  if (FT_Load_Char(face, cp, flags)) return g;
  FT_GlyphSlot s = face->glyph;
  static int thicken_px = -1;  // BRYGGA_PANES_THICKEN, in 1/64 px, for tuning against Ghostty
  if (thicken_px < 0) thicken_px = getenv("BRYGGA_PANES_THICKEN") ? atoi(getenv("BRYGGA_PANES_THICKEN")) : 0;
  if (s->format == FT_GLYPH_FORMAT_OUTLINE && cfg.thicken && thicken_px) FT_Outline_EmboldenXY(&s->outline, thicken_px, 0);
  if (FT_Render_Glyph(s, FT_RENDER_MODE_LIGHT)) return g;
  FT_Bitmap *b = &s->bitmap;
  if (b->pixel_mode == FT_PIXEL_MODE_BGRA) {
    // Scale a bitmap emoji to the cell height, two cells wide at most.
    double sc = (double)f->ch / (double)(b->rows ? b->rows : 1);
    int w = (int)lround(b->width * sc), h = (int)lround(b->rows * sc);
    if (w > 2 * f->cw) { sc = (double)(2 * f->cw) / b->width; w = 2 * f->cw; h = (int)lround(b->rows * sc); }
    if (w < 1 || h < 1) return g;
    g->px = malloc((size_t)w * h * 4); g->w = (int16_t)w; g->h = (int16_t)h; g->color = 1;
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
      int sx = (int)(x / sc), sy = (int)(y / sc);
      if (sx >= (int)b->width) sx = b->width - 1; if (sy >= (int)b->rows) sy = b->rows - 1;
      memcpy(g->px + ((size_t)y * w + x) * 4, b->buffer + sy * b->pitch + sx * 4, 4);
    }
    g->l = 0; g->t = (int16_t)(f->asc - (f->ch - h) / 2);
    return g;
  }
  if (b->pixel_mode != FT_PIXEL_MODE_GRAY) return g;
  g->w = (int16_t)b->width; g->h = (int16_t)b->rows; g->l = (int16_t)s->bitmap_left; g->t = (int16_t)s->bitmap_top;
  g->px = malloc((size_t)g->w * g->h + 1);
  for (int y = 0; y < g->h; y++) memcpy(g->px + (size_t)y * g->w, b->buffer + y * b->pitch, (size_t)g->w);
  return g;
}

// ---- Wayland ----
static struct wl_display *dpy;
static struct wl_registry *registry;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct zwp_linux_dmabuf_v1 *dmabuf;
static bool dmabuf_argb_linear, dmabuf_xrgb_linear;
static int drm_fd = -1;
static bool want_dmabuf = true;
static uint32_t *scratch;
static size_t scratch_cap;
static struct xdg_wm_base *wm_base;
static struct wl_seat *seat;
static struct wl_keyboard *keyboard;
static struct wl_pointer *pointer;
static struct wp_fractional_scale_manager_v1 *frac_mgr;
static struct wp_viewporter *viewporter;
static struct wl_data_device_manager *ddm;
static struct xdg_activation_v1 *activation;
static struct xdg_toplevel_tag_manager_v1 *tag_mgr;
static struct wl_data_device *data_device;
static struct wl_data_offer *selection_offer; static bool selection_text;
static const char *app_id = "dev.engstrand.RexPane";  // BRYGGA_PANES_CLASS, the hub's window class
static int wake_fd = -1;  // an eventfd: a reader thread has news
static void wake(void) { uint64_t one = 1; ssize_t r = write(wake_fd, &one, 8); (void)r; }

typedef struct {
  struct wl_buffer *wb;
  uint32_t gem_handle;
  int dmabuf_fd;
  uint32_t *px;
  uint32_t stride;
  int w, h;
  size_t size;
  bool busy, is_dmabuf, full_stale;
  uint8_t *stale_rows;
  int stale_nrows;
  void *owner;
} Buf;

// ---- SGTG v1: compositor-direct lock-free shared-memory terminal cell grid ----
// Matches segel/src/render/termgrid.zig byte-for-byte.
#define SGTG_MAGIC 0x53475447u
#define SGTG_VERSION 1u
#define SGTG_MAX_CELLS 32768u
#define SGTG_FLAG_READY      (1u << 0)
#define SGTG_FLAG_HAS_IMAGES (1u << 1)
#define SGTG_FLAG_CURSOR_VIS (1u << 2)
#define SGTG_FLAG_FOCUSED    (1u << 3)
#define SGTG_FLAG_OPAQUE     (1u << 4)
#define SGTG_ATTR_BOLD          (1u << 0)
#define SGTG_ATTR_ITALIC        (1u << 1)
#define SGTG_ATTR_WIDE          (1u << 2)
#define SGTG_ATTR_SPACER        (1u << 3)
#define SGTG_ATTR_BG_CUSTOM     (1u << 4)
#define SGTG_ATTR_STRIKETHROUGH (1u << 5)
#define SGTG_ATTR_OVERLINE      (1u << 6)
#define SGTG_ATTR_UNDERLINE_SHIFT 8u
#define SGTG_CURSOR_BLOCK        0u
#define SGTG_CURSOR_BAR          1u
#define SGTG_CURSOR_UNDERLINE    2u
#define SGTG_CURSOR_BLOCK_HOLLOW 3u

typedef struct {
  uint32_t cp;
  uint32_t fg_rgba;
  uint32_t bg_rgba;
  uint32_t attrs;
} TermCell;
_Static_assert(sizeof(TermCell) == 16, "TermCell ABI must be 16 bytes");

typedef struct {
  uint32_t magic;
  uint32_t version;
  _Atomic uint32_t active_buf;
  uint32_t flags;
  _Atomic uint64_t gen;
  uint16_t cols;
  uint16_t rows;
  uint16_t cell_w;
  uint16_t cell_h;
  uint16_t pad_x;
  uint16_t pad_y;
  uint16_t font_px;
  uint16_t asc;
  uint16_t ul_pos;
  uint16_t ul_th;
  uint16_t st_pos;
  uint16_t st_th;
  int16_t cursor_x;
  int16_t cursor_y;
  uint8_t cursor_style;
  uint8_t _pad0[3];
  uint32_t bg_rgba;
  uint32_t fg_rgba;
  uint32_t cursor_rgba;
  uint32_t cursor_text_rgba;
  uint32_t pw;
  uint32_t ph;
  uint16_t buf_cols[2];
  uint16_t buf_rows[2];
  uint32_t buf_flags[2];
  int16_t buf_cursor_x[2];
  int16_t buf_cursor_y[2];
  uint8_t buf_cursor_style[2];
  uint8_t _pad1[22];
} TermGridHeader;
_Static_assert(sizeof(TermGridHeader) == 128, "TermGridHeader ABI must be 128 bytes");

typedef struct {
  TermGridHeader hdr;
  TermCell buf[2][SGTG_MAX_CELLS];
} TermGridShm;
_Static_assert(offsetof(TermGridShm, buf) == 128, "TermGridShm.buf offset must be 128");

// 0 = disabled (BRYGGA_GRID=0), 1 = hybrid (default: export shm + dmabuf),
// 2 = pure zero-dmabuf GPU grid mode (BRYGGA_GRID=1 / "pure").
static int grid_mode(void) {
  static int m = -1;
  if (m < 0) {
    const char *e = getenv("BRYGGA_GRID");
    if (e && !strcmp(e, "0")) m = 0;
    else if (e && (!strcmp(e, "1") || !strcmp(e, "pure"))) m = 2;
    else m = 1;
  }
  return m;
}
static inline uint32_t rgba_pack(GhosttyColorRgb c, uint8_t a) {
  return ((uint32_t)c.r << 24) | ((uint32_t)c.g << 16) | ((uint32_t)c.b << 8) | (uint32_t)a;
}

// One hub connection's frames: a type byte, a 4-byte big-endian length and
// the payload (brygga-render.c --relay has the protocol).
typedef struct { int fd; uint8_t *b; size_t start, end, cap; } Conn;

typedef struct Win {
  struct Win *next;
  char slot[64], sock[512];
  // the hub side, shared with the reader thread under mu
  pthread_mutex_t mu, send_mu;
  pthread_cond_t cv;
  pthread_t th; bool th_started;
  int fd;                    // the hub connection, -1 between connects
  GhosttyTerminal term;      // the pane, from its snapshot on
  bool news;                 // the terminal changed since the last frame
  bool closing;              // q from the hub, or the hub is gone
  char *title; bool title_new;
  bool bell;
  int cols, rows;            // the grid the window shows, 0 until configured
  // the main thread's side
  GhosttyRenderState rs; GhosttyRenderStateRowIterator it; GhosttyRenderStateRowCells cells;
  GhosttyRenderStateImageIterator iit;
  uint64_t img_key;          // the placements and image generations last drawn
  GhosttySelectionGesture gesture;  // the mouse's selection, under mu (it tracks the terminal)
  bool selecting;            // the left button is down on a selection
  struct wl_surface *surf; struct xdg_surface *xsurf; struct xdg_toplevel *top;
  struct wp_fractional_scale_v1 *frac; struct wp_viewport *vp;
  struct wl_callback *frame_cb;
  int scale120;              // the preferred scale in 120ths
  int lw, lh;                // logical size
  int pw, ph;                // buffer size in pixels
  int geom_lw, geom_lh, geom_scale120;  // last geometry applied by layout()
  bool geom_valid;
  bool configured, want_frame, full, suspended, has_committed, suspend_attached;
  bool pending_ack, pending_configure, pending_layout, pending_render;
  bool suspended_exited;
  uint32_t pending_serial;
  Font *font;
  uint32_t *draw_buf;        // active row-band scratch slice for paint_row
  int draw_y0, draw_h;       // scanline range [draw_y0, draw_y0 + draw_h) mapped to draw_buf
  Buf buf[3];
  bool focused, cur_focused_drawn;
  int cur_x, cur_y; bool cur_drawn;  // where the cursor was drawn
  double key_at;             // when the last key went out, for the latency log
  double news_at;            // when the first bytes since the last frame came
  bool vsync;                // this frame waited for the compositor's frame callback
  double resumed_at;         // when the compositor showed it again (a tab switch), until its first frame
  double alloc_ms;           // buffer allocation since then, for the switch log
  uint64_t kept;             // hidden with its last frame kept, in hiding order (T421); 0 when not
  bool prewarm;              // drawing once while hidden, never shown yet
  GhosttyCursorStyle cur_style_drawn; GhosttyColorRgb cur_color_drawn;  // the cursor as last drawn
  // Synchronized output (mode 2026, T468), under mu. libghostty-vt's render
  // state ignores the mode: while a program holds the screen (on_render_hold)
  // the window shows rs_snap, the screen as it was when the hold began, and
  // draws again when the hold ends, the person scrolls or selects, or
  // sync_until (SYNC_HOLD_MS) passes for a program that never lets go.
  GhosttyRenderState rs_snap;
  bool sync_held, snap_fresh;  // snap_fresh: rs_snap has a screen not shown yet
  double sync_until;         // now_us() deadline of the hold
  GhosttyRenderState rs_last;  // the render state that last took the terminal's dirty marks
  // Content-ready first map + SIGWINCH/DEC-2026 resize settle (Phase 3a).
  double opened_at;
  bool resize_waiting, resize_got_bytes, resize_saw_sync;
  double resize_deadline, resize_quiet_until;
  // Compositor-direct SGTG v1 shared-memory cell grid (Phase 3b).
  TermGridShm *grid;
  char grid_path[512];
} Win;
static Win *wins;
static Win *kbd_focus, *ptr_focus;

static int relay_connect(const char *path) {
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  struct sockaddr_un a; memset(&a, 0, sizeof a); a.sun_family = AF_UNIX;
  strncpy(a.sun_path, path, sizeof a.sun_path - 1);
  if (connect(fd, (struct sockaddr *)&a, sizeof a) < 0) { close(fd); return -1; }
  return fd;
}
static void send_frame(Win *w, char type, const void *p, size_t n) {
  pthread_mutex_lock(&w->send_mu);
  int fd = w->fd;
  if (fd >= 0) {
    uint8_t h[5] = { (uint8_t)type, (uint8_t)(n >> 24), (uint8_t)(n >> 16), (uint8_t)(n >> 8), (uint8_t)n };
    struct iovec v[2] = { { h, 5 }, { (void *)p, n } };
    size_t left = 5 + n;
    while (left) {
      ssize_t k = writev(fd, v, 2);
      if (k < 0) { if (errno == EINTR) continue; break; }
      left -= (size_t)k;
      for (int i = 0; i < 2; i++) {
        size_t t = (size_t)k < v[i].iov_len ? (size_t)k : v[i].iov_len;
        v[i].iov_base = (uint8_t *)v[i].iov_base + t; v[i].iov_len -= t; k -= (ssize_t)t;
      }
    }
  }
  pthread_mutex_unlock(&w->send_mu);
}
static bool conn_frame(Conn *c, char *type, uint8_t **p, size_t *n) {
  if (c->end - c->start < 5) return false;
  uint8_t *h = c->b + c->start;
  size_t len = ((size_t)h[1] << 24) | ((size_t)h[2] << 16) | ((size_t)h[3] << 8) | h[4];
  if (c->end - c->start < 5 + len) return false;
  *type = (char)h[0]; *p = h + 5; *n = len;
  c->start += 5 + len;
  return true;
}
// A whole frame is buffered.
static bool conn_ready(Conn *c) {
  if (c->end - c->start < 5) return false;
  uint8_t *h = c->b + c->start;
  size_t len = ((size_t)h[1] << 24) | ((size_t)h[2] << 16) | ((size_t)h[3] << 8) | h[4];
  return c->end - c->start >= 5 + len;
}
static bool fd_readable(int fd) { struct pollfd pf = { fd, POLLIN, 0 }; return poll(&pf, 1, 0) > 0; }
#define DRAIN_MAX ((size_t)4 << 20)
static bool conn_read(Conn *c) {
  if (c->start == c->end) c->start = c->end = 0;
  if (c->cap - c->end < 65536) {
    if (c->start) { memmove(c->b, c->b + c->start, c->end - c->start); c->end -= c->start; c->start = 0; }
    if (c->cap - c->end < 65536) { c->cap = c->cap * 2 + 65536; c->b = realloc(c->b, c->cap); }
  }
  ssize_t n;
  do n = read(c->fd, c->b + c->end, c->cap - c->end); while (n < 0 && errno == EINTR);
  if (n <= 0) return false;
  c->end += (size_t)n;
  return true;
}

// The w frames are bytes for the terminal as they are: a title (OSC 2) the
// hub names the window by, or a bell.
static void hub_w(Win *w, const uint8_t *p, size_t n) {
  for (size_t i = 0; i < n; i++) {
    if (p[i] == 0x07) { w->bell = true; continue; }
    if (p[i] == 0x1b && i + 3 < n && p[i + 1] == ']' && (p[i + 2] == '0' || p[i + 2] == '2') && p[i + 3] == ';') {
      size_t s = i + 4, e = s;
      while (e < n && p[e] != 0x07 && !(p[e] == 0x1b && e + 1 < n && p[e + 1] == '\\')) e++;
      free(w->title); w->title = strndup((const char *)p + s, e - s); w->title_new = true;
      i = e < n && p[e] == 0x1b ? e + 1 : e;
    }
  }
}

// A bell, from the program or from the hub (an agent wants the person),
// asks for attention, as Ghostty's bell-features = attention does. Called
// inside vt_write, under the window's mutex.
static void on_bell(GhosttyTerminal t, void *u) { (void)t; ((Win *)u)->bell = true; }

// Every render state updated from a terminal takes its dirty marks: libghostty
// has one consumer in mind (render.zig), so a state another one updated after
// it would keep rows it never saw change. Such a state starts over, which
// rebuilds every row. Under mu.
static void rs_update(Win *w, GhosttyRenderState *s, GhosttyTerminal t) {
  if (w->rs_last != *s) {
    GhosttyRenderState n = NULL;
    if (ghostty_render_state_new(NULL, &n) == GHOSTTY_SUCCESS) { ghostty_render_state_free(*s); *s = n; }
  }
  ghostty_render_state_update(*s, t);
  w->rs_last = *s;
}
// A hold that lasts past this shows the screen anyway, as Ghostty's
// synchronized output does after its timeout: a program that crashed or
// lost a byte mid-frame never freezes its pane.
#define SYNC_HOLD_MS 1000
// The program set (held) or reset mode 2026, inside vt_write or a resize,
// under mu. The screen at the start of a hold is the last whole frame: keep
// it, so a hold that follows a finished frame in the same read still shows
// that frame, and never the half-drawn one after it.
static void on_render_hold(GhosttyTerminal t, void *u, bool held) {
  Win *w = u;
  if (held) {
    w->sync_held = true; w->sync_until = now_us() + SYNC_HOLD_MS * 1000.0;
    if (w->resize_waiting) {
      w->resize_saw_sync = true;
      double ext = now_us() + 70000.0;
      if (ext > w->resize_deadline) w->resize_deadline = ext;
    }
    rs_update(w, &w->rs_snap, t);
    w->snap_fresh = true;
  } else {
    w->sync_held = false;
    // If a TUI finished a DEC-2026 synchronized resize redraw, release the
    // resize barrier immediately so ack_configure + first post-resize frame
    // commit atomically.
    if (w->resize_waiting) {
      w->resize_waiting = false;
      w->resize_quiet_until = 0;
    }
  }
  w->news = true;
}
// End a hold early, under mu: the mode goes off as if the program had reset
// it, so its next 2026h starts a new hold.
static void sync_release(Win *w) {
  if (!w->sync_held) return;
  GhosttyTerminalModeConfig mc = { GHOSTTY_MODE_SYNCHRONIZED_OUTPUT, false };
  if (w->term) ghostty_terminal_set(w->term, GHOSTTY_TERMINAL_OPT_MODE, &mc);
  w->sync_held = false; w->snap_fresh = false; w->news = true;
}
static void apply_defaults(Win *w, GhosttyTerminal t) {
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_USERDATA, w);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_BELL, (const void *)on_bell);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_RENDER_HOLD, (const void *)on_render_hold);
  GhosttyColorRgb fg = { cfg.fg.r, cfg.fg.g, cfg.fg.b }, bg = { cfg.bg.r, cfg.bg.g, cfg.bg.b };
  GhosttyColorRgb pal[256];
  for (int i = 0; i < 256; i++) pal[i] = (GhosttyColorRgb){ cfg.palette[i].r, cfg.palette[i].g, cfg.palette[i].b };
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &fg);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &bg);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, pal);
  if (cfg.has_cursor) { GhosttyColorRgb c = { cfg.cursor.r, cfg.cursor.g, cfg.cursor.b }; ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &c); }
  GhosttyCursorStyle cs = cfg.cursor_style; ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_STYLE, &cs);
  // Kitty graphics as Ghostty takes them: up to image-storage-limit per
  // pane, and from files as well as inline (Rex runs on this machine).
  uint64_t limit = cfg.image_limit; bool yes = true;
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_STORAGE_LIMIT, &limit);
  ghostty_terminal_set(t, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_FILE, &yes);
}

// A snapshot's bytes come from the hub's d frames; a new p starts over, q or
// a lost hub ends it.
typedef struct { Win *w; Conn *c; uint8_t *fed; size_t len, cap, given; int stop; } Rd;  // stop: 1 restart, 2 quit, 3 lost
static bool rd_fill(Rd *r) {
  for (;;) {
    char t; uint8_t *p; size_t n;
    while (conn_frame(r->c, &t, &p, &n)) {
      if (t == 'd') {
        if (r->cap - r->len < n) { r->cap = r->cap * 2 + n + (1 << 20); r->fed = realloc(r->fed, r->cap); }
        memcpy(r->fed + r->len, p, n); r->len += n; return true;
      }
      if (t == 'w') { pthread_mutex_lock(&r->w->mu); hub_w(r->w, p, n); pthread_mutex_unlock(&r->w->mu); wake(); }
      else if (t == 'p') { r->stop = 1; return false; }
      else if (t == 'q') { r->stop = 2; return false; }
    }
    if (!conn_read(r->c)) { r->stop = 3; return false; }
  }
}
static bool rd_read(void *u, uint8_t *buf, size_t cap, size_t *out) {
  Rd *r = u;
  if (r->given == r->len && !rd_fill(r)) return false;
  size_t k = r->len - r->given < cap ? r->len - r->given : cap;
  memcpy(buf, r->fed + r->given, k); r->given += k;
  *out = k;
  return true;
}
static void set_term(Win *w, GhosttyTerminal t) {
  pthread_mutex_lock(&w->mu);
  // A selection belongs to the terminal it was made in.
  if (w->gesture) { ghostty_selection_gesture_free(w->gesture, w->term); w->gesture = NULL; }
  w->selecting = false;
  if (w->term) ghostty_terminal_free(w->term);
  w->term = t; w->news = true;
  // A new terminal: no render state has its marks, and a hold is its own.
  w->rs_last = NULL; w->snap_fresh = false;
  GhosttyTerminalModeConfig mc = { GHOSTTY_MODE_SYNCHRONIZED_OUTPUT, false };
  bool sync = t && ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_MODE, &mc) == GHOSTTY_SUCCESS && mc.value;
  if (sync && !w->sync_held) w->sync_until = now_us() + SYNC_HOLD_MS * 1000.0;
  w->sync_held = sync;
  pthread_mutex_unlock(&w->mu);
  wake();
}
// Decode one stream's snapshot into a terminal that then gets the live
// bytes: 0 on to live bytes, else Rd.stop. The screen shows as soon as the
// decoder is ready; history pages follow, each under the mutex.
static int paint(Win *w, Conn *c, Rd *r) {
  GhosttySnapshotDecoder dec = NULL; GhosttyTerminal term = NULL;
  GhosttyReader reader = { rd_read, r };
  bool yes = true; uint64_t limit = cfg.image_limit;
  if (ghostty_snapshot_decoder_new(NULL, &dec, reader) != GHOSTTY_SUCCESS ||
      ghostty_snapshot_decoder_set(dec, GHOSTTY_SNAPSHOT_DECODER_OPT_COMPRESS_HISTORY, &yes) != GHOSTTY_SUCCESS ||
      ghostty_snapshot_decoder_set(dec, GHOSTTY_SNAPSHOT_DECODER_OPT_KITTY_IMAGE_STORAGE_LIMIT, &limit) != GHOSTTY_SUCCESS ||
      ghostty_snapshot_decoder_ready(dec, &term) != GHOSTTY_SUCCESS) {
    if (dec) ghostty_snapshot_decoder_free(dec);
    if (r->stop) return r->stop;
    // Not a snapshot: the stream shows as it came, in a fresh terminal.
    say("slot %s: no snapshot, plain VT\n", w->slot);
    if (ghostty_terminal_new(NULL, &term, (uint16_t)(w->cols ? w->cols : 80), (uint16_t)(w->rows ? w->rows : 24)) != GHOSTTY_SUCCESS) return 3;
    apply_defaults(w, term);
    // The cell's size in pixels, which sizes Kitty images given in cells.
    pthread_mutex_lock(&w->mu);
    if (w->cols > 0 && w->font) ghostty_terminal_resize(term, (uint16_t)w->cols, (uint16_t)w->rows, (uint32_t)w->font->cw, (uint32_t)w->font->ch);
    pthread_mutex_unlock(&w->mu);
    // Under mu: a hold in these bytes calls on_render_hold, which keeps its screen in the window.
    pthread_mutex_lock(&w->mu);
    ghostty_terminal_vt_write(term, (const uint8_t *)"\x1b[0 q", 5);
    ghostty_terminal_vt_write(term, r->fed, r->len);
    pthread_mutex_unlock(&w->mu);
    r->given = r->len;
    set_term(w, term);
    return 0;
  }
  apply_defaults(w, term);
  // Rex's terminal starts with a block cursor; a pane no program gave a
  // cursor shape gets the person's (cursor-style), as in Ghostty.
  if (cfg.cursor_style != GHOSTTY_CURSOR_STYLE_BLOCK) {
    GhosttyRenderState s = NULL; GhosttyRenderStateCursor cur = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
    if (ghostty_render_state_new(NULL, &s) == GHOSTTY_SUCCESS) {
      if (ghostty_render_state_update(s, term) == GHOSTTY_SUCCESS &&
          ghostty_render_state_get(s, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cur) == GHOSTTY_SUCCESS &&
          cur.visual_style == GHOSTTY_CURSOR_STYLE_BLOCK)
        ghostty_terminal_vt_write(term, (const uint8_t *)"\x1b[0 q", 5);
      ghostty_render_state_free(s);
    }
  }
  set_term(w, term);
  GhosttyResult res;
  do {
    pthread_mutex_lock(&w->mu);
    res = ghostty_snapshot_decoder_next(dec);
    w->news = true;
    pthread_mutex_unlock(&w->mu);
  } while (res == GHOSTTY_SUCCESS);
  size_t off = 0;
  if (res != GHOSTTY_NO_VALUE || ghostty_snapshot_decoder_get(dec, GHOSTTY_SNAPSHOT_DECODER_DATA_SOURCE_OFFSET, &off) != GHOSTTY_SUCCESS) {
    ghostty_snapshot_decoder_free(dec);
    return r->stop ? r->stop : 3;
  }
  ghostty_snapshot_decoder_free(dec);
  // The snapshot is at the size the hub gave Rex, which is this window's
  // size when it was sent; a resize since then applies now.
  pthread_mutex_lock(&w->mu);
  if (w->cols > 0 && w->font) ghostty_terminal_resize(w->term, (uint16_t)w->cols, (uint16_t)w->rows, (uint32_t)w->font->cw, (uint32_t)w->font->ch);
  if (off < r->len) ghostty_terminal_vt_write(w->term, r->fed + off, r->len - off);
  w->news = true;
  pthread_mutex_unlock(&w->mu);
  wake();
  return 0;
}

static int pad_x(Win *w);
static int pad_y(Win *w);

static void *reader(void *arg) {
  Win *w = arg;
  Conn c = { -1, NULL, 0, 0, 0 };
  long lost = 0;
  // The hello needs the window's grid, known after its first configure.
  pthread_mutex_lock(&w->mu);
  while (!w->cols && !w->closing) pthread_cond_wait(&w->cv, &w->mu);
  pthread_mutex_unlock(&w->mu);
  for (;;) {
    pthread_mutex_lock(&w->mu); bool closing = w->closing; pthread_mutex_unlock(&w->mu);
    if (closing) break;
    if (c.fd < 0) {
      c.fd = relay_connect(w->sock);
      if (c.fd < 0) {
        if (!lost) lost = now_ms();
        if (now_ms() - lost > 20000) break;
        usleep(250000);
        continue;
      }
      lost = 0; c.start = c.end = 0;
      pthread_mutex_lock(&w->send_mu); w->fd = c.fd; pthread_mutex_unlock(&w->send_mu);
      pthread_mutex_lock(&w->mu); int cols = w->cols, rows = w->rows; pthread_mutex_unlock(&w->mu);
      // Then the cell's size and the padding in pixels: the grid need not fill
      // the window, and the hub places tiny fingers' labels on this grid, the
      // one drawn, rather than on a reading of the config of its own (T272).
      char h[192]; int hn = snprintf(h, sizeof h, "%s %d %d %d %d %d %d", w->slot, cols, rows, w->font ? w->font->cw : 0, w->font ? w->font->ch : 0, pad_x(w), pad_y(w));
      send_frame(w, 'h', h, (size_t)hn);
      say("slot %s: hello %dx%d\n", w->slot, cols, rows);
    }
    char t; uint8_t *p; size_t n;
    bool gone = false, quit = false;
    while (!gone && !quit && conn_frame(&c, &t, &p, &n)) {
      if (t == 'd') {
        // A burst, one wake: every d frame already read or waiting on the
        // socket (up to DRAIN_MAX bytes) goes in before the window draws, so
        // a large frame of Tern's never shows half written.
        size_t batch = 0; bool news = false;
        pthread_mutex_lock(&w->mu);
        for (;;) {
          if (w->term) {
            if (!w->news) w->news_at = now_us();
            ghostty_terminal_vt_write(w->term, p, n);
            w->news = news = true;
            if (w->resize_waiting) {
              double tnow = now_us();
              w->resize_got_bytes = true;
              w->resize_quiet_until = tnow + 4000.0;
            }
          }
          batch += n;
          while (!conn_ready(&c) && (c.start == c.end || c.b[c.start] == 'd') && batch < DRAIN_MAX && fd_readable(c.fd)) {
            pthread_mutex_unlock(&w->mu);
            bool ok = conn_read(&c);
            pthread_mutex_lock(&w->mu);
            if (!ok) { gone = true; break; }
          }
          if (gone || !conn_ready(&c) || c.b[c.start] != 'd') break;
          conn_frame(&c, &t, &p, &n);
        }
        pthread_mutex_unlock(&w->mu);
        if (news) wake();
      } else if (t == 'w') { pthread_mutex_lock(&w->mu); hub_w(w, p, n); pthread_mutex_unlock(&w->mu); wake(); }
      else if (t == 'q') quit = true;
      else if (t == 'p') {
        for (;;) {
          Rd r = { w, &c, NULL, 0, 0, 0, 0 };
          long t0 = now_ms();
          int st = paint(w, &c, &r);
          say("slot %s: painted %zu bytes in %ld ms (%d)\n", w->slot, r.len, now_ms() - t0, st);
          free(r.fed);
          if (st == 1) continue;
          if (st == 2) quit = true;
          if (st == 3) gone = true;
          break;
        }
      }
    }
    if (quit) break;
    if (!gone && conn_read(&c)) continue;
    // The hub went away (a reload): connect again for 20 s.
    pthread_mutex_lock(&w->send_mu); w->fd = -1; pthread_mutex_unlock(&w->send_mu);
    close(c.fd); c.fd = -1;
  }
  if (c.fd >= 0) { pthread_mutex_lock(&w->send_mu); w->fd = -1; pthread_mutex_unlock(&w->send_mu); close(c.fd); }
  free(c.b);
  pthread_mutex_lock(&w->mu); w->closing = true; pthread_mutex_unlock(&w->mu);
  wake();
  return NULL;
}

// ---- drawing ----
// Exact unsigned x / 255 for x in [0, 65025] (255*255), with no division.
static inline unsigned div255(unsigned x) { return (x + 1u + (x >> 8)) >> 8; }
static inline uint32_t argb(GhosttyColorRgb c, uint8_t a) {
  if (a == 255) return 0xff000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | c.b;
  return ((uint32_t)a << 24) | (div255((unsigned)c.r * a) << 16) | (div255((unsigned)c.g * a) << 8) | div255((unsigned)c.b * a);
}
static inline uint32_t blend(uint32_t dst, GhosttyColorRgb c, unsigned a) {
  if (!a) return dst;
  if (a == 255) return 0xff000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | c.b;
  unsigned ia = 255u - a;
  unsigned da = dst >> 24, dr = (dst >> 16) & 255u, dg = (dst >> 8) & 255u, db = dst & 255u;
  return (div255(a * 255u + da * ia) << 24) | (div255(c.r * a + dr * ia) << 16) |
         (div255(c.g * a + dg * ia) << 8) | div255(c.b * a + db * ia);
}
static uint32_t *ensure_scratch(size_t pixels) {
  if (pixels > scratch_cap) {
    size_t cap = pixels + 4096;
    uint32_t *p = realloc(scratch, cap * sizeof(uint32_t));
    if (!p) return NULL;
    scratch = p;
    scratch_cap = cap;
  }
  return scratch;
}
static inline uint32_t *draw_row(Win *w, int py) {
  if (!w->draw_buf || py < w->draw_y0 || py >= w->draw_y0 + w->draw_h) return NULL;
  return w->draw_buf + (size_t)(py - w->draw_y0) * w->pw;
}
static void fill(Win *w, int x0, int y0, int x1, int y1, uint32_t px) {
  if (!w->draw_buf) return;
  if (x0 < 0) x0 = 0;
  if (y0 < w->draw_y0) y0 = w->draw_y0;
  if (x1 > w->pw) x1 = w->pw;
  if (y1 > w->draw_y0 + w->draw_h) y1 = w->draw_y0 + w->draw_h;
  int len = x1 - x0;
  if (len <= 0 || y1 <= y0) return;
  uint32_t *r = w->draw_buf + (size_t)(y0 - w->draw_y0) * w->pw + x0;
  for (int y = y0; y < y1; y++, r += w->pw) {
    for (int x = 0; x < len; x++) r[x] = px;
  }
}
static void fill_blend(Win *w, int x0, int y0, int x1, int y1, GhosttyColorRgb c, unsigned a) {
  if (!w->draw_buf || !a) return;
  if (a == 255) { fill(w, x0, y0, x1, y1, argb(c, 255)); return; }
  if (x0 < 0) x0 = 0;
  if (y0 < w->draw_y0) y0 = w->draw_y0;
  if (x1 > w->pw) x1 = w->pw;
  if (y1 > w->draw_y0 + w->draw_h) y1 = w->draw_y0 + w->draw_h;
  int len = x1 - x0;
  if (len <= 0 || y1 <= y0) return;
  uint32_t *r = w->draw_buf + (size_t)(y0 - w->draw_y0) * w->pw + x0;
  for (int y = y0; y < y1; y++, r += w->pw) {
    for (int x = 0; x < len; x++) r[x] = blend(r[x], c, a);
  }
}
static int pad_x(Win *w) { return (int)lround(cfg.pad_x * 96.0 / 72.0 * w->scale120 / 120.0); }
static int pad_y(Win *w) { return (int)lround(cfg.pad_y * 96.0 / 72.0 * w->scale120 / 120.0); }

// Box drawing and block elements are drawn, not taken from the font, so
// lines meet across cells whatever the font's line gap (as Ghostty does).
static bool draw_box(Win *w, uint32_t cp, int x0, int y0, int cw, int ch, GhosttyColorRgb fg, int ylo, int yhi) {
  int t = w->font->ul_th > 1 ? w->font->ul_th : 1, T = t * 2;
  int cx = x0 + (cw - t) / 2, cy = y0 + (ch - t) / 2, Cx = x0 + (cw - T) / 2, Cy = y0 + (ch - T) / 2;
  int xe = x0 + cw, ye = y0 + ch;
  #define FB(a,b,c,d) do { int _y0 = (b) < ylo ? ylo : (b), _y1 = (d) > yhi ? yhi : (d); fill_blend(w, (a), _y0, (c), _y1, fg, 255); } while (0)
  // up, down, left, right: 0 none, 1 light, 2 heavy
  int u = 0, d = 0, l = 0, r = 0;
  switch (cp) {
  case 0x2500: l = r = 1; break;            case 0x2501: l = r = 2; break;
  case 0x2502: u = d = 1; break;            case 0x2503: u = d = 2; break;
  case 0x250C: d = r = 1; break; case 0x250F: d = r = 2; break;
  case 0x2510: d = l = 1; break; case 0x2513: d = l = 2; break;
  case 0x2514: u = r = 1; break; case 0x2517: u = r = 2; break;
  case 0x2518: u = l = 1; break; case 0x251B: u = l = 2; break;
  case 0x256D: case 0x256E: case 0x256F: case 0x2570: {
    // Rounded corners: a quarter circle from the middle of one edge to the
    // middle of the other, centered on the cell's corner it bends toward.
    double ccx = cp == 0x256D || cp == 0x2570 ? x0 + cw / 2.0 + cw / 2.0 : x0 + cw / 2.0 - cw / 2.0;
    double ccy = cp == 0x256D || cp == 0x256E ? y0 + ch / 2.0 + ch / 2.0 : y0 + ch / 2.0 - ch / 2.0;
    double rx = cw / 2.0, ry = ch / 2.0;
    (void)rx; (void)ry;
    double rr = cw / 2.0;  // radius: half a cell wide; straight lines fill the rest of the height
    double ax = cp == 0x256D || cp == 0x2570 ? x0 + cw / 2.0 + rr : x0 + cw / 2.0 - rr;
    double ay = cp == 0x256D || cp == 0x256E ? y0 + ch / 2.0 + rr : y0 + ch / 2.0 - rr;
    (void)ccx; (void)ccy;
    int yl = y0 < ylo ? ylo : y0, yh = ye > yhi ? yhi : ye;
    for (int py = yl; py < yh; py++) for (int px = x0; px < xe; px++) {
      double fx = px + 0.5, fy = py + 0.5;
      bool inq = (cp == 0x256D || cp == 0x2570 ? fx <= ax : fx >= ax) && (cp == 0x256D || cp == 0x256E ? fy <= ay : fy >= ay);
      double cov = 0;
      if (inq) {
        double dist = fabs(hypot(fx - ax, fy - ay) - rr);
        cov = t / 2.0 + 0.5 - dist; if (cov > 1) cov = 1;
      }
      // the straight run along the vertical edge, beyond the arc
      bool vert = (cp == 0x256D || cp == 0x256E ? fy > ay : fy < ay) && fx >= cx && fx < cx + t;
      if (vert) cov = 1;
      if (cov > 0) { uint32_t *row = draw_row(w, py); if (row && px >= 0 && px < w->pw && py < w->ph) row[px] = blend(row[px], fg, (unsigned)(cov * 255)); }
    }
    return true; }
  case 0x251C: u = d = r = 1; break;        case 0x2523: u = d = r = 2; break;
  case 0x2524: u = d = l = 1; break;        case 0x252B: u = d = l = 2; break;
  case 0x252C: d = l = r = 1; break;        case 0x2533: d = l = r = 2; break;
  case 0x2534: u = l = r = 1; break;        case 0x253B: u = l = r = 2; break;
  case 0x253C: u = d = l = r = 1; break;    case 0x254B: u = d = l = r = 2; break;
  case 0x2574: l = 1; break; case 0x2575: u = 1; break; case 0x2576: r = 1; break; case 0x2577: d = 1; break;
  case 0x2578: l = 2; break; case 0x2579: u = 2; break; case 0x257A: r = 2; break; case 0x257B: d = 2; break;
  case 0x2588: FB(x0, y0, xe, ye); return true;
  case 0x2580: FB(x0, y0, xe, y0 + (ch + 1) / 2); return true;
  case 0x2584: FB(x0, y0 + ch / 2, xe, ye); return true;
  case 0x258C: FB(x0, y0, x0 + cw / 2, ye); return true;
  case 0x2590: FB(x0 + cw / 2, y0, xe, ye); return true;
  case 0x2581: case 0x2582: case 0x2583: case 0x2585: case 0x2586: case 0x2587: {
    int eighths = (int)(cp - 0x2580); FB(x0, ye - ch * eighths / 8, xe, ye); return true; }
  case 0x2589: case 0x258A: case 0x258B: case 0x258D: case 0x258E: case 0x258F: {
    int eighths = 8 - (int)(cp - 0x2588); FB(x0, y0, x0 + cw * eighths / 8, ye); return true; }
  case 0x2591: case 0x2592: case 0x2593: {
    unsigned a = cp == 0x2591 ? 64 : cp == 0x2592 ? 128 : 192;
    int _y0 = y0 < ylo ? ylo : y0, _y1 = ye > yhi ? yhi : ye; fill_blend(w, x0, _y0, xe, _y1, fg, a); return true; }
  default: return false;
  }
  int hx = (u == 2 || d == 2) ? Cx : cx, hxe = (u == 2 || d == 2) ? Cx + T : cx + t;
  int vy = (l == 2 || r == 2) ? Cy : cy, vye = (l == 2 || r == 2) ? Cy + T : cy + t;
  if (l) FB(x0, l == 2 ? Cy : cy, hxe, l == 2 ? Cy + T : cy + t);
  if (r) FB(hx, r == 2 ? Cy : cy, xe, r == 2 ? Cy + T : cy + t);
  if (u) FB(u == 2 ? Cx : cx, y0, u == 2 ? Cx + T : cx + t, vye);
  if (d) FB(d == 2 ? Cx : cx, vy, d == 2 ? Cx + T : cx + t, ye);
  #undef FB
  return true;
}

static void draw_glyph(Win *w, uint32_t cp, int style, int x0, int y0, int cells, GhosttyColorRgb fg, int ylo, int yhi) {
  Font *f = w->font;
  if (draw_box(w, cp, x0, y0, f->cw * cells, f->ch, fg, ylo, yhi)) return;
  Glyph *g = glyph(f, cp, style);
  if (!g->px || !w->draw_buf) return;
  int bx = g->color ? x0 + (f->cw * cells - g->w) / 2 : x0 + g->l;
  int by = y0 + f->asc - g->t;
  int cy0 = ylo; if (cy0 < w->draw_y0) cy0 = w->draw_y0; if (cy0 < 0) cy0 = 0;
  int cy1 = yhi; if (cy1 > w->draw_y0 + w->draw_h) cy1 = w->draw_y0 + w->draw_h; if (cy1 > w->ph) cy1 = w->ph;
  int gy0 = by < cy0 ? cy0 - by : 0;
  int gy1 = by + g->h > cy1 ? cy1 - by : g->h;
  int gx0 = bx < 0 ? -bx : 0;
  int gx1 = bx + g->w > w->pw ? w->pw - bx : g->w;
  if (gy0 >= gy1 || gx0 >= gx1) return;
  uint32_t *drow = w->draw_buf + (size_t)(by + gy0 - w->draw_y0) * w->pw + bx;
  if (g->color) {
    for (int y = gy0; y < gy1; y++, drow += w->pw) {
      const uint8_t *srow = g->px + (size_t)y * g->w * 4;
      for (int x = gx0; x < gx1; x++) {
        const uint8_t *s = srow + (size_t)x * 4;  // premultiplied BGRA
        unsigned a = s[3]; if (!a) continue;
        uint32_t d = drow[x]; unsigned ia = 255u - a;
        drow[x] = (div255(a * 255u + (d >> 24) * ia) << 24) |
                  (div255((unsigned)s[2] * 255u + ((d >> 16) & 255u) * ia) << 16) |
                  (div255((unsigned)s[1] * 255u + ((d >> 8) & 255u) * ia) << 8) |
                  div255((unsigned)s[0] * 255u + (d & 255u) * ia);
      }
    }
  } else {
    uint32_t solid_fg = argb(fg, 255);
    for (int y = gy0; y < gy1; y++, drow += w->pw) {
      const uint8_t *srow = g->px + (size_t)y * g->w;
      for (int x = gx0; x < gx1; x++) {
        unsigned a = srow[x];
        if (!a) continue;
        drow[x] = a == 255u ? solid_fg : blend(drow[x], fg, a);
      }
    }
  }
}

static void draw_underline(Win *w, int kind, int x0, int x1, int y0, GhosttyColorRgb c, int ylo, int yhi) {
  Font *f = w->font; int t = f->ul_th, y = y0 + f->ul_pos;
  #define UL(a,b,cc,d) do { int _b = (b) < ylo ? ylo : (b), _d = (d) > yhi ? yhi : (d); fill_blend(w, (a), _b, (cc), _d, c, 255); } while (0)
  switch (kind) {
  case GHOSTTY_SGR_UNDERLINE_DOUBLE: UL(x0, y - t, x1, y); UL(x0, y + t, x1, y + 2 * t); break;
  case GHOSTTY_SGR_UNDERLINE_CURLY:
    for (int x = x0; x < x1; x++) { int dy = (int)lround(sin((x - x0) * 2 * M_PI / f->cw) * t); UL(x, y + dy, x + 1, y + dy + t); }
    break;
  case GHOSTTY_SGR_UNDERLINE_DOTTED: for (int x = x0; x < x1; x += 2 * t) UL(x, y, x + t, y + t); break;
  case GHOSTTY_SGR_UNDERLINE_DASHED: for (int x = x0; x < x1; x += f->cw / 2 + 1) UL(x, y, x + f->cw / 4 + 1, y + t); break;
  default: UL(x0, y, x1, y + t);
  }
  #undef UL
}

typedef struct { uint32_t cp; GhosttyColorRgb fg, bg; bool bg_default; int style; GhosttyStyle st; int wide; } CellInfo;
// Faint text is the color halfway to the background in linear light, as
// Ghostty draws it at half opacity with linear blending (table-driven: 0 pow calls per frame).
static float lin_lut[256];
static uint8_t srgb_lut[4096];
static bool faint_lut_ready;
static void init_faint_lut(void) {
  for (int i = 0; i < 256; i++) {
    double x = i / 255.0;
    lin_lut[i] = (float)(x <= 0.04045 ? x / 12.92 : pow((x + 0.055) / 1.055, 2.4));
  }
  for (int i = 0; i < 4096; i++) {
    double x = i / 4095.0;
    double y = x <= 0.0031308 ? x * 12.92 : 1.055 * pow(x, 1.0 / 2.4) - 0.055;
    srgb_lut[i] = (uint8_t)lround(y * 255.0);
  }
  faint_lut_ready = true;
}
static inline uint8_t faint_ch(uint8_t f, uint8_t b) {
  int idx = (int)lroundf((lin_lut[f] + lin_lut[b]) * 2047.5f);
  if (idx < 0) idx = 0; else if (idx > 4095) idx = 4095;
  return srgb_lut[idx];
}
static GhosttyColorRgb faint(GhosttyColorRgb f, GhosttyColorRgb b) {
  if (!faint_lut_ready) init_faint_lut();
  return (GhosttyColorRgb){ faint_ch(f.r, b.r), faint_ch(f.g, b.g), faint_ch(f.b, b.b) };
}
static CellInfo *ci; static int ci_cap;

// ---- Kitty graphics images ----
// The placements libghostty lists for the frame, sorted bottom-up, with
// their pixels read in place: render() holds the window's mutex while it
// draws a frame that has any, since the pixels belong to the terminal.
typedef struct {
  int layer, z, col, row;
  uint32_t offx, offy, dw, dh, sx, sy, sw, sh, iw, ih, bpp;
  const uint8_t *px;
} Img;
static Img *imgs; static int nimg, img_cap;
static int img_cmp(const void *a, const void *b) {
  const Img *x = a, *y = b;
  return x->layer != y->layer ? x->layer - y->layer : (x->z > y->z) - (x->z < y->z);
}
// List the placements of W's last render state update; returns a key that
// changes whenever the list or any image's pixels do.
static uint64_t collect_images(Win *w, GhosttyTerminal term) {
  nimg = 0;
  uint64_t key = 0;
  if (ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_IMAGE_PLACEMENTS_GENERATION, &key) != GHOSTTY_SUCCESS) return 0;
  GhosttyKittyGraphics g = NULL;
  if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_KITTY_GRAPHICS, &g) != GHOSTTY_SUCCESS || !g) return key;
  if (ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_IMAGE_ITERATOR, &w->iit) != GHOSTTY_SUCCESS) return key;
  while (ghostty_render_state_image_iterator_next(w->iit)) {
    GhosttyImageProtocol proto = GHOSTTY_IMAGE_PROTOCOL_KITTY;
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_PROTOCOL, &proto);
    if (proto != GHOSTTY_IMAGE_PROTOCOL_KITTY) continue;
    Img m; memset(&m, 0, sizeof m);
    uint32_t id = 0; uint64_t gen = 0; GhosttyImageLayer layer = GHOSTTY_IMAGE_LAYER_ABOVE_TEXT; int32_t z = 0, col = 0, row = 0;
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_ID, &id);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_GENERATION, &gen);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_LAYER, &layer);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_Z, &z);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_COL, &col);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_ROW, &row);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_X, &m.offx);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_Y, &m.offy);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_WIDTH, &m.dw);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_HEIGHT, &m.dh);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_X, &m.sx);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_Y, &m.sy);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_WIDTH, &m.sw);
    ghostty_render_state_image_get(w->iit, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_HEIGHT, &m.sh);
    m.layer = (int)layer; m.z = z; m.col = col; m.row = row;
    key = key * 1000003u ^ gen;
    GhosttyKittyGraphicsImage im = ghostty_kitty_graphics_image(g, id);
    if (!im) continue;
    GhosttyKittyImageFormat fmt = GHOSTTY_KITTY_IMAGE_FORMAT_RGBA; GhosttyString pix = { 0 };
    ghostty_kitty_graphics_image_get(im, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_WIDTH, &m.iw);
    ghostty_kitty_graphics_image_get(im, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_HEIGHT, &m.ih);
    ghostty_kitty_graphics_image_get(im, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_FORMAT, &fmt);
    if (ghostty_kitty_graphics_image_get(im, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_PIXELS, &pix) != GHOSTTY_SUCCESS) continue;
    m.bpp = fmt == GHOSTTY_KITTY_IMAGE_FORMAT_RGB ? 3 : fmt == GHOSTTY_KITTY_IMAGE_FORMAT_GRAY ? 1 : fmt == GHOSTTY_KITTY_IMAGE_FORMAT_GRAY_ALPHA ? 2 : 4;
    m.px = pix.ptr;
    if (!m.px || !m.iw || !m.ih || !m.dw || !m.dh || pix.len < (size_t)m.iw * m.ih * m.bpp) continue;
    if (!m.sw || m.sx + m.sw > m.iw) m.sw = m.iw > m.sx ? m.iw - m.sx : 0;
    if (!m.sh || m.sy + m.sh > m.ih) m.sh = m.ih > m.sy ? m.ih - m.sy : 0;
    if (!m.sw || !m.sh) continue;
    if (nimg >= img_cap) { img_cap = img_cap * 2 + 8; imgs = realloc(imgs, sizeof *imgs * (size_t)img_cap); }
    imgs[nimg++] = m;
  }
  qsort(imgs, (size_t)nimg, sizeof *imgs, img_cmp);
  return key;
}
// One image pixel as premultiplied RGBA.
static inline void texel(const Img *m, uint32_t x, uint32_t y, unsigned o[4]) {
  const uint8_t *p = m->px + ((size_t)y * m->iw + x) * m->bpp;
  unsigned r, g, b, a;
  switch (m->bpp) {
  case 1: r = g = b = p[0]; a = 255; break;
  case 2: r = g = b = p[0]; a = p[1]; break;
  case 3: r = p[0]; g = p[1]; b = p[2]; a = 255; break;
  default: r = p[0]; g = p[1]; b = p[2]; a = p[3]; break;
  }
  o[0] = r * a / 255; o[1] = g * a / 255; o[2] = b * a / 255; o[3] = a;
}
// Draw the images of LAYER over the canvas band YLO..YHI, scaled from their
// source rectangle (bilinear, or 1:1 copies when the sizes match).
static void draw_images(Win *w, int layer, int ylo, int yhi) {
  Font *f = w->font;
  int ox = pad_x(w), oy = pad_y(w);
  for (int i = 0; i < nimg; i++) {
    const Img *m = &imgs[i];
    if (m->layer != layer) continue;
    int dx0 = ox + m->col * f->cw + (int)m->offx, dy0 = oy + m->row * f->ch + (int)m->offy;
    int x0 = dx0 < 0 ? 0 : dx0, x1 = dx0 + (int)m->dw > w->pw ? w->pw : dx0 + (int)m->dw;
    int y0 = dy0 < ylo ? ylo : dy0, y1 = dy0 + (int)m->dh > yhi ? yhi : dy0 + (int)m->dh;
    bool same = m->dw == m->sw && m->dh == m->sh;
    double fx = (double)m->sw / m->dw, fy = (double)m->sh / m->dh;
    for (int y = y0; y < y1; y++) {
      uint32_t *row = draw_row(w, y); if (!row) continue;
      double syf = m->sy + (y - dy0 + 0.5) * fy - 0.5;
      if (syf < m->sy) syf = m->sy;
      uint32_t sy0 = (uint32_t)syf, sy1 = sy0 + 1 < m->sy + m->sh ? sy0 + 1 : sy0;
      unsigned wy = (unsigned)((syf - sy0) * 256);
      for (int x = x0; x < x1; x++) {
        unsigned s[4];
        if (same) texel(m, m->sx + (uint32_t)(x - dx0), m->sy + (uint32_t)(y - dy0), s);
        else {
          double sxf = m->sx + (x - dx0 + 0.5) * fx - 0.5;
          if (sxf < m->sx) sxf = m->sx;
          uint32_t sx0 = (uint32_t)sxf, sx1 = sx0 + 1 < m->sx + m->sw ? sx0 + 1 : sx0;
          unsigned wx = (unsigned)((sxf - sx0) * 256);
          unsigned a[4], b[4], c[4], d[4];
          texel(m, sx0, sy0, a); texel(m, sx1, sy0, b); texel(m, sx0, sy1, c); texel(m, sx1, sy1, d);
          for (int k = 0; k < 4; k++) {
            unsigned top = a[k] * (256 - wx) + b[k] * wx, bot = c[k] * (256 - wx) + d[k] * wx;
            s[k] = (top * (256 - wy) + bot * wy) >> 16;
          }
        }
        if (!s[3]) continue;
        uint32_t dst = row[x];
        unsigned ia = 255 - s[3];
        unsigned da = dst >> 24, dr = (dst >> 16) & 255, dg = (dst >> 8) & 255, db = dst & 255;
        row[x] = (s[3] + da * ia / 255) << 24 | (s[0] + dr * ia / 255) << 16 | (s[1] + dg * ia / 255) << 8 | (s[2] + db * ia / 255);
      }
    }
  }
}
// PNG images (f=100) arrive as file bytes; libghostty asks us for pixels.
static bool decode_png(void *u, const GhosttyAllocator *al, const uint8_t *data, size_t len, GhosttySysImage *out) {
  (void)u;
  png_image im; memset(&im, 0, sizeof im); im.version = PNG_IMAGE_VERSION;
  if (!png_image_begin_read_from_memory(&im, data, len)) return false;
  im.format = PNG_FORMAT_RGBA;
  size_t n = PNG_IMAGE_SIZE(im);
  uint8_t *px = ghostty_alloc(al, n);
  if (!px) { png_image_free(&im); return false; }
  if (!png_image_finish_read(&im, NULL, px, 0, NULL)) { ghostty_free(al, px, n); return false; }
  out->width = im.width; out->height = im.height; out->data = px; out->data_len = n;
  return true;
}

// Paint row Y of the render state the iterator points at into the shared L1
// scratch band, then stream-write the completed scanlines once into DST.
static void paint_row(Win *w, int y, const GhosttyRenderStateColors *col, int cur_x, bool cur_here, GhosttyCursorStyle cur_style, GhosttyColorRgb cur_color,
                      uint8_t *dst_base, uint32_t dst_stride) {
  Font *f = w->font;
  int ox = pad_x(w), oy = pad_y(w), y0 = oy + y * f->ch, y1 = y0 + f->ch;
  if (y0 >= w->ph) return;
  if (y1 > w->ph) y1 = w->ph;
  int band_h = y1 - y0;
  if (band_h <= 0) return;
  if (!ensure_scratch((size_t)w->pw * (size_t)band_h)) return;
  w->draw_buf = scratch;
  w->draw_y0 = y0;
  w->draw_h = band_h;
  if (ghostty_render_state_row_get(w->it, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &w->cells) != GHOSTTY_SUCCESS) {
    w->draw_buf = NULL;
    return;
  }
  int n = 0;
  uint8_t alpha = (uint8_t)lround(cfg.opacity * 255);
  while (ghostty_render_state_row_cells_next(w->cells)) {
    if (n >= ci_cap) { ci_cap = ci_cap * 2 + 256; ci = realloc(ci, sizeof *ci * (size_t)ci_cap); }
    CellInfo *c = &ci[n++];
    memset(c, 0, sizeof *c);
    ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &c->st);
    uint32_t len = 0; ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &len);
    if (len) { uint32_t cps[16] = {0}; GhosttyCodepointBuffer gb = { .ptr = cps, .cap = 16 };
      ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &gb); c->cp = cps[0]; }
    GhosttyCell raw = 0;
    if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw) == GHOSTTY_SUCCESS) {
      GhosttyCellWide wd = GHOSTTY_CELL_WIDE_NARROW; ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wd); c->wide = (int)wd;
    }
    if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &c->fg) != GHOSTTY_SUCCESS) c->fg = col->foreground;
    if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &c->bg) != GHOSTTY_SUCCESS) { c->bg = col->background; c->bg_default = true; }
    if (c->st.flags & GHOSTTY_STYLE_FLAG_INVERSE) { GhosttyColorRgb t = c->fg; c->fg = c->bg; c->bg = t; c->bg_default = false; }
    if (c->st.flags & GHOSTTY_STYLE_FLAG_FAINT) c->fg = faint(c->fg, c->bg);
    c->style = ((c->st.flags & GHOSTTY_STYLE_FLAG_BOLD) ? 1 : 0) | ((c->st.flags & GHOSTTY_STYLE_FLAG_ITALIC) ? 2 : 0);
  }
  // Selected cells in selection-background and -foreground, else swapped, as in Ghostty.
  GhosttyRenderStateRowSelection sel = GHOSTTY_INIT_SIZED(GhosttyRenderStateRowSelection);
  if (ghostty_render_state_row_get(w->it, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &sel) == GHOSTTY_SUCCESS)
    for (int x = sel.start_x; x <= sel.end_x && x < n; x++) {
      CellInfo *c = &ci[x];
      GhosttyColorRgb f = c->fg, b = c->bg;
      c->bg = cfg.has_sel ? (GhosttyColorRgb){ cfg.sel_bg.r, cfg.sel_bg.g, cfg.sel_bg.b } : f;
      c->fg = cfg.has_sel_fg ? (GhosttyColorRgb){ cfg.sel_fg.r, cfg.sel_fg.g, cfg.sel_fg.b } : cfg.has_sel ? f : b;
      c->bg_default = false;
    }
  bool block = cur_here && (cur_style == GHOSTTY_CURSOR_STYLE_BLOCK) && w->focused;
  // Backgrounds: the whole band, then each cell's own.
  uint32_t defbg = argb(col->background, alpha);
  fill(w, 0, y0, w->pw, y1, defbg);
  if (nimg) draw_images(w, GHOSTTY_IMAGE_LAYER_BELOW_BACKGROUND, y0, y1);
  for (int x = 0; x < n; x++) {
    CellInfo *c = &ci[x];
    if (!c->bg_default) fill(w, ox + x * f->cw, y0, ox + (x + 1) * f->cw, y1, argb(c->bg, 255));
  }
  if (block) {
    int cells = cur_x < n && ci[cur_x].wide == GHOSTTY_CELL_WIDE_WIDE ? 2 : 1;
    fill(w, ox + cur_x * f->cw, y0, ox + (cur_x + cells) * f->cw, y1, argb(cur_color, 255));
  }
  if (nimg) draw_images(w, GHOSTTY_IMAGE_LAYER_BELOW_TEXT, y0, y1);
  // Text, decorations.
  for (int x = 0; x < n; x++) {
    CellInfo *c = &ci[x];
    if (c->wide == GHOSTTY_CELL_WIDE_SPACER_TAIL || c->wide == GHOSTTY_CELL_WIDE_SPACER_HEAD) continue;
    int cells = c->wide == GHOSTTY_CELL_WIDE_WIDE ? 2 : 1;
    GhosttyColorRgb fg = c->fg;
    if (block && x == cur_x) fg = cfg.has_cursor_text ? (GhosttyColorRgb){ cfg.cursor_text.r, cfg.cursor_text.g, cfg.cursor_text.b } : col->background;
    // U+10EEEE marks a cell of a Kitty image's virtual placement: the image, not a glyph.
    if (c->cp && c->cp != ' ' && c->cp != 0x10EEEE && !(c->st.flags & GHOSTTY_STYLE_FLAG_INVISIBLE))
      draw_glyph(w, c->cp, c->style, ox + x * f->cw, y0, cells, fg, y0, y1);
    int ul = GHOSTTY_STYLE_UNDERLINE(c->st);
    if (ul) {
      GhosttyColorRgb uc = fg;
      if (c->st.underline_color.tag == GHOSTTY_STYLE_COLOR_RGB) uc = (GhosttyColorRgb){ c->st.underline_color.value.rgb.r, c->st.underline_color.value.rgb.g, c->st.underline_color.value.rgb.b };
      else if (c->st.underline_color.tag == GHOSTTY_STYLE_COLOR_PALETTE) uc = col->palette[c->st.underline_color.value.palette];
      draw_underline(w, ul, ox + x * f->cw, ox + (x + cells) * f->cw, y0, uc, y0, y1);
    }
    if (c->st.flags & GHOSTTY_STYLE_FLAG_STRIKETHROUGH) fill_blend(w, ox + x * f->cw, y0 + f->st_pos, ox + (x + cells) * f->cw, y0 + f->st_pos + f->st_th, fg, 255);
    if (c->st.flags & GHOSTTY_STYLE_FLAG_OVERLINE) fill_blend(w, ox + x * f->cw, y0, ox + (x + cells) * f->cw, y0 + f->ul_th, fg, 255);
  }
  if (nimg) draw_images(w, GHOSTTY_IMAGE_LAYER_ABOVE_TEXT, y0, y1);
  if (cur_here && !block) {
    int cx0 = ox + cur_x * f->cw, cx1 = cx0 + f->cw;
    int th = f->ul_th;  // Ghostty's bar and underline cursors are as thick as an underline
    // Unfocused, a block cursor turns hollow; a bar or an underline stays (as in Ghostty).
    if (cur_style == GHOSTTY_CURSOR_STYLE_BLOCK_HOLLOW || cur_style == GHOSTTY_CURSOR_STYLE_BLOCK) {
      int b = th / 2 > 1 ? th / 2 : 1;
      fill(w, cx0, y0, cx1, y0 + b, argb(cur_color, 255)); fill(w, cx0, y1 - b, cx1, y1, argb(cur_color, 255));
      fill(w, cx0, y0, cx0 + b, y1, argb(cur_color, 255)); fill(w, cx1 - b, y0, cx1, y1, argb(cur_color, 255));
    } else if (cur_style == GHOSTTY_CURSOR_STYLE_BAR) fill(w, cx0, y0, cx0 + th, y1, argb(cur_color, 255));
    else fill(w, cx0, y0 + f->ul_pos, cx1, y0 + f->ul_pos + th, argb(cur_color, 255));
  }
  // Stream-write the finished band sequentially into the destination buffer
  // (important on Apple AGX write-combined BOs: zero readback from GPU memory).
  for (int dy = 0; dy < band_h; dy++) {
    memcpy(dst_base + (size_t)(y0 + dy) * dst_stride, scratch + (size_t)dy * w->pw, (size_t)w->pw * 4);
  }
  w->draw_buf = NULL;
}

static bool is_opaque(void);
static void grid_open(Win *w) {
  if (grid_mode() == 0) return;
  const char *rt = getenv("XDG_RUNTIME_DIR");
  const char *wd = getenv("WAYLAND_DISPLAY");
  const char *rt_use = (rt && *rt) ? rt : "/tmp";
  const char *wd_use = (wd && *wd) ? wd : "wayland-0";
  // Resolve symlinked Wayland sockets (e.g. nested test-display setups) so the
  // shm grid lands in segel's exact runtime directory under its real socket name.
  char sock_path[512], resolved[PATH_MAX];
  char dir_base[400], d[256];
  if (wd_use[0] == '/') snprintf(sock_path, sizeof sock_path, "%s", wd_use);
  else snprintf(sock_path, sizeof sock_path, "%s/%s", rt_use, wd_use);
  if (realpath(sock_path, resolved)) {
    char *slash = strrchr(resolved, '/');
    if (slash && slash > resolved) {
      size_t dn = (size_t)(slash - resolved);
      if (dn >= sizeof dir_base) dn = sizeof dir_base - 1;
      memcpy(dir_base, resolved, dn);
      dir_base[dn] = 0;
      snprintf(d, sizeof d, "%s", slash + 1);
    } else {
      snprintf(dir_base, sizeof dir_base, "%s", rt_use);
      snprintf(d, sizeof d, "%s", wd_use);
    }
  } else {
    snprintf(dir_base, sizeof dir_base, "%s", rt_use);
    snprintf(d, sizeof d, "%s", wd_use);
  }
  for (char *c = d; *c; c++) if (*c == '/') *c = '_';
  char dir[512]; snprintf(dir, sizeof dir, "%s/segel-grid-%s", dir_base, d);
  mkdir(dir, 0700);
  snprintf(w->grid_path, sizeof w->grid_path, "%s/slot-%s.shm", dir, w->slot);
  int fd = open(w->grid_path, O_CREAT | O_RDWR | O_CLOEXEC, 0600);
  if (fd < 0) { w->grid_path[0] = 0; return; }
  if (ftruncate(fd, (off_t)sizeof(TermGridShm)) < 0) { close(fd); unlink(w->grid_path); w->grid_path[0] = 0; return; }
  void *p = mmap(NULL, sizeof(TermGridShm), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  close(fd);
  if (p == MAP_FAILED) { unlink(w->grid_path); w->grid_path[0] = 0; return; }
  w->grid = p;
  w->grid->hdr.magic = SGTG_MAGIC;
  w->grid->hdr.version = SGTG_VERSION;
  atomic_store_explicit(&w->grid->hdr.active_buf, 0u, memory_order_relaxed);
  atomic_store_explicit(&w->grid->hdr.gen, 0ull, memory_order_release);
}
static void grid_close(Win *w) {
  if (w->grid) { munmap(w->grid, sizeof(TermGridShm)); w->grid = NULL; }
  if (w->grid_path[0]) { unlink(w->grid_path); w->grid_path[0] = 0; }
}
static void export_termgrid(Win *w, const GhosttyRenderStateColors *col, int cx, int cy,
                            GhosttyCursorStyle cur_style, GhosttyColorRgb cur_color, bool has_images) {
  TermGridShm *g = w->grid;
  if (!g || !w->font || w->cols <= 0 || w->rows <= 0) return;
  uint32_t idx = 1u - (atomic_load_explicit(&g->hdr.active_buf, memory_order_relaxed) & 1u);
  int cols = w->cols, rows = w->rows;
  if ((size_t)cols * (size_t)rows > SGTG_MAX_CELLS) {
    rows = (int)(SGTG_MAX_CELLS / (size_t)cols);
    if (rows < 1) return;
  }
  TermCell *dst = g->buf[idx];
  uint8_t alpha = is_opaque() ? 255u : (uint8_t)lround(cfg.opacity * 255.0);
  uint32_t def_bg = rgba_pack(col->background, alpha);
  uint32_t def_fg = rgba_pack(col->foreground, 255u);
  GhosttyColorRgb cur_txt_rgb = cfg.has_cursor_text
      ? (GhosttyColorRgb){ cfg.cursor_text.r, cfg.cursor_text.g, cfg.cursor_text.b }
      : col->background;

  ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &w->it);
  int y = 0;
  while (y < rows && ghostty_render_state_row_iterator_next(w->it)) {
    TermCell *row_dst = dst + (size_t)y * (size_t)cols;
    GhosttyRenderStateRowSelection sel = GHOSTTY_INIT_SIZED(GhosttyRenderStateRowSelection);
    bool has_sel = ghostty_render_state_row_get(w->it, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &sel) == GHOSTTY_SUCCESS;
    ghostty_render_state_row_get(w->it, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &w->cells);
    int x = 0;
    while (x < cols && ghostty_render_state_row_cells_next(w->cells)) {
      GhosttyStyle st; memset(&st, 0, sizeof st);
      ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &st);
      uint32_t cp = 0, len = 0;
      ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &len);
      if (len) {
        uint32_t cps[16] = {0};
        GhosttyCodepointBuffer gb = { .ptr = cps, .cap = 16 };
        ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &gb);
        cp = cps[0];
      }
      int wide = 0;
      GhosttyCell raw = 0;
      if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw) == GHOSTTY_SUCCESS) {
        GhosttyCellWide wd = GHOSTTY_CELL_WIDE_NARROW;
        ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wd);
        wide = (int)wd;
      }
      GhosttyColorRgb fg = col->foreground, bg = col->background;
      bool bg_def = false;
      if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &fg) != GHOSTTY_SUCCESS) fg = col->foreground;
      if (ghostty_render_state_row_cells_get(w->cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &bg) != GHOSTTY_SUCCESS) { bg = col->background; bg_def = true; }
      if (st.flags & GHOSTTY_STYLE_FLAG_INVERSE) { GhosttyColorRgb t = fg; fg = bg; bg = t; bg_def = false; }
      if (st.flags & GHOSTTY_STYLE_FLAG_FAINT) fg = faint(fg, bg);
      if (has_sel && x >= (int)sel.start_x && x <= (int)sel.end_x) {
        GhosttyColorRgb f0 = fg, b0 = bg;
        bg = cfg.has_sel ? (GhosttyColorRgb){ cfg.sel_bg.r, cfg.sel_bg.g, cfg.sel_bg.b } : f0;
        fg = cfg.has_sel_fg ? (GhosttyColorRgb){ cfg.sel_fg.r, cfg.sel_fg.g, cfg.sel_fg.b } : cfg.has_sel ? f0 : b0;
        bg_def = false;
      }
      uint32_t attrs = 0;
      if (st.flags & GHOSTTY_STYLE_FLAG_BOLD) attrs |= SGTG_ATTR_BOLD;
      if (st.flags & GHOSTTY_STYLE_FLAG_ITALIC) attrs |= SGTG_ATTR_ITALIC;
      if (wide == GHOSTTY_CELL_WIDE_WIDE) attrs |= SGTG_ATTR_WIDE;
      if (wide == GHOSTTY_CELL_WIDE_SPACER_TAIL || wide == GHOSTTY_CELL_WIDE_SPACER_HEAD) attrs |= SGTG_ATTR_SPACER;
      if (!bg_def) attrs |= SGTG_ATTR_BG_CUSTOM;
      if (st.flags & GHOSTTY_STYLE_FLAG_STRIKETHROUGH) attrs |= SGTG_ATTR_STRIKETHROUGH;
      if (st.flags & GHOSTTY_STYLE_FLAG_OVERLINE) attrs |= SGTG_ATTR_OVERLINE;
      uint32_t ul = (uint32_t)(GHOSTTY_STYLE_UNDERLINE(st) & 7);
      attrs |= (ul << SGTG_ATTR_UNDERLINE_SHIFT);
      if (st.flags & GHOSTTY_STYLE_FLAG_INVISIBLE) cp = 0;
      row_dst[x].cp = cp;
      row_dst[x].fg_rgba = rgba_pack(fg, 255u);
      row_dst[x].bg_rgba = rgba_pack(bg, 255u);
      row_dst[x].attrs = attrs;
      x++;
    }
    while (x < cols) {
      row_dst[x].cp = 0;
      row_dst[x].fg_rgba = def_fg;
      row_dst[x].bg_rgba = def_bg;
      row_dst[x].attrs = 0;
      x++;
    }
    y++;
  }
  while (y < rows) {
    TermCell *row_dst = dst + (size_t)y * (size_t)cols;
    for (int x = 0; x < cols; x++) {
      row_dst[x].cp = 0; row_dst[x].fg_rgba = def_fg; row_dst[x].bg_rgba = def_bg; row_dst[x].attrs = 0;
    }
    y++;
  }

  uint8_t cs = SGTG_CURSOR_BLOCK;
  if (cur_style == GHOSTTY_CURSOR_STYLE_BAR) cs = SGTG_CURSOR_BAR;
  else if (cur_style == GHOSTTY_CURSOR_STYLE_UNDERLINE) cs = SGTG_CURSOR_UNDERLINE;
  else if (cur_style == GHOSTTY_CURSOR_STYLE_BLOCK_HOLLOW) cs = SGTG_CURSOR_BLOCK_HOLLOW;

  uint32_t flags = SGTG_FLAG_READY;
  if (has_images) flags |= SGTG_FLAG_HAS_IMAGES;
  if (cx >= 0 && cy >= 0) flags |= SGTG_FLAG_CURSOR_VIS;
  if (w->focused) flags |= SGTG_FLAG_FOCUSED;
  if (is_opaque()) flags |= SGTG_FLAG_OPAQUE;

  Font *f = w->font;
  g->hdr.cols = (uint16_t)cols;
  g->hdr.rows = (uint16_t)rows;
  g->hdr.cell_w = (uint16_t)f->cw;
  g->hdr.cell_h = (uint16_t)f->ch;
  g->hdr.pad_x = (uint16_t)pad_x(w);
  g->hdr.pad_y = (uint16_t)pad_y(w);
  g->hdr.font_px = (uint16_t)f->px;
  g->hdr.asc = (uint16_t)f->asc;
  g->hdr.ul_pos = (uint16_t)f->ul_pos;
  g->hdr.ul_th = (uint16_t)f->ul_th;
  g->hdr.st_pos = (uint16_t)f->st_pos;
  g->hdr.st_th = (uint16_t)f->st_th;
  g->hdr.cursor_x = (int16_t)cx;
  g->hdr.cursor_y = (int16_t)cy;
  g->hdr.cursor_style = cs;
  g->hdr.bg_rgba = def_bg;
  g->hdr.fg_rgba = def_fg;
  g->hdr.cursor_rgba = rgba_pack(cur_color, 255u);
  g->hdr.cursor_text_rgba = rgba_pack(cur_txt_rgb, 255u);
  g->hdr.pw = (uint32_t)w->pw;
  g->hdr.ph = (uint32_t)w->ph;
  g->hdr.flags = flags;
  g->hdr.buf_cols[idx] = (uint16_t)cols;
  g->hdr.buf_rows[idx] = (uint16_t)rows;
  g->hdr.buf_flags[idx] = flags;
  g->hdr.buf_cursor_x[idx] = (int16_t)cx;
  g->hdr.buf_cursor_y[idx] = (int16_t)cy;
  g->hdr.buf_cursor_style[idx] = cs;

  atomic_store_explicit(&g->hdr.active_buf, idx, memory_order_release);
  uint64_t next_gen = atomic_load_explicit(&g->hdr.gen, memory_order_relaxed) + 1ull;
  atomic_store_explicit(&g->hdr.gen, next_gen, memory_order_release);
}

// ---- buffers and frames ----
static bool render(Win *w);
static bool is_opaque(void) { return cfg.opacity >= 0.999; }
static bool dmabuf_ready(bool opaque) {
  if (!want_dmabuf || !dmabuf || drm_fd < 0) return false;
  return opaque ? dmabuf_xrgb_linear : dmabuf_argb_linear;
}
static void buf_free(Buf *b) {
  if (b->wb) wl_buffer_destroy(b->wb);
  if (b->px) munmap(b->px, b->size);
  if (b->dmabuf_fd >= 0) close(b->dmabuf_fd);
  if (b->gem_handle && drm_fd >= 0) {
    struct drm_mode_destroy_dumb d = { .handle = b->gem_handle };
    ioctl(drm_fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
  }
  free(b->stale_rows);
  memset(b, 0, sizeof *b);
  b->dmabuf_fd = -1;
}
// A frame that found every buffer busy waits for one; a suspended window or
// a buffer whose dimensions no longer match the window drops as soon as the
// compositor releases it so hidden panes pin 0 RAM and resize never frees a busy buffer.
static void buf_release(void *data, struct wl_buffer *wb) {
  (void)wb; Buf *b = data; b->busy = false;
  Win *w = b->owner;
  if (w && (w->suspended || b->w != w->pw || b->h != w->ph)) {
    buf_free(b);
    return;
  }
  if (w && w->want_frame && !w->frame_cb) render(w);
}
static const struct wl_buffer_listener buf_listener = { buf_release };

static bool buf_make_dmabuf(Buf *b, int w, int h, bool opaque) {
  uint32_t fmt = opaque ? DRM_FORMAT_XRGB8888 : DRM_FORMAT_ARGB8888;
  uint32_t alloc_w = ((uint32_t)w + 15u) & ~15u;  // >= 64-byte pitch alignment for AGX GLES2 & DCP
  struct drm_mode_create_dumb creq = { .width = alloc_w, .height = (uint32_t)h, .bpp = 32 };
  if (ioctl(drm_fd, DRM_IOCTL_MODE_CREATE_DUMB, &creq) < 0) return false;
  struct drm_mode_map_dumb mreq = { .handle = creq.handle };
  if (ioctl(drm_fd, DRM_IOCTL_MODE_MAP_DUMB, &mreq) < 0) {
    struct drm_mode_destroy_dumb d = { .handle = creq.handle };
    ioctl(drm_fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
    return false;
  }
  void *px = mmap(NULL, creq.size, PROT_READ | PROT_WRITE, MAP_SHARED, drm_fd, (off_t)mreq.offset);
  if (px == MAP_FAILED) {
    struct drm_mode_destroy_dumb d = { .handle = creq.handle };
    ioctl(drm_fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
    return false;
  }
  struct drm_prime_handle preq = { .handle = creq.handle, .flags = DRM_CLOEXEC | DRM_RDWR, .fd = -1 };
  if (ioctl(drm_fd, DRM_IOCTL_PRIME_HANDLE_TO_FD, &preq) < 0 || preq.fd < 0) {
    munmap(px, creq.size);
    struct drm_mode_destroy_dumb d = { .handle = creq.handle };
    ioctl(drm_fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
    return false;
  }
  uint64_t mod = DRM_FORMAT_MOD_LINEAR;
  struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(dmabuf);
  zwp_linux_buffer_params_v1_add(params, preq.fd, 0, 0, creq.pitch, (uint32_t)(mod >> 32), (uint32_t)(mod & 0xffffffffu));
  struct wl_buffer *wb = zwp_linux_buffer_params_v1_create_immed(params, w, h, fmt, 0);
  zwp_linux_buffer_params_v1_destroy(params);
  if (!wb) {
    close(preq.fd);
    munmap(px, creq.size);
    struct drm_mode_destroy_dumb d = { .handle = creq.handle };
    ioctl(drm_fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
    return false;
  }
  wl_buffer_add_listener(wb, &buf_listener, b);
  b->wb = wb; b->gem_handle = creq.handle; b->dmabuf_fd = preq.fd; b->px = px;
  b->stride = creq.pitch; b->w = w; b->h = h; b->size = (size_t)creq.size;
  b->busy = false; b->is_dmabuf = true; b->full_stale = true;
  return true;
}

// A single shared 1x1 solid-background wl_shm buffer attached when a window is
// suspended (with wp_viewport keeping its logical size), so the compositor
// immediately releases the window's full-size pinned dma-buf GPU allocation.
static struct wl_buffer *suspend_buf;
static struct wl_buffer *ensure_suspend_buf(void) {
  if (suspend_buf || !shm) return suspend_buf;
  int fd = memfd_create("brygga-idle", MFD_CLOEXEC);
  if (fd < 0 || ftruncate(fd, 4) < 0) { if (fd >= 0) close(fd); return NULL; }
  uint32_t *px = mmap(NULL, 4, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (px == MAP_FAILED) { close(fd); return NULL; }
  bool opaque = is_opaque();
  uint8_t alpha = opaque ? 255 : (uint8_t)lround(cfg.opacity * 255);
  px[0] = argb((GhosttyColorRgb){ cfg.bg.r, cfg.bg.g, cfg.bg.b }, alpha);
  munmap(px, 4);
  struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, 4);
  suspend_buf = wl_shm_pool_create_buffer(pool, 0, 1, 1, 4, opaque ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_ARGB8888);
  wl_shm_pool_destroy(pool);
  close(fd);
  return suspend_buf;
}

static bool buf_make(Buf *b, int w, int h, int nrows) {
  b->dmabuf_fd = -1;
  bool opaque = is_opaque();
  if (dmabuf_ready(opaque) && buf_make_dmabuf(b, w, h, opaque)) {
    b->stale_nrows = nrows > 0 ? nrows : 1;
    b->stale_rows = malloc((size_t)b->stale_nrows);
    memset(b->stale_rows, 1, (size_t)b->stale_nrows);
    return true;
  }
  size_t size = (size_t)w * (size_t)h * 4;
  int fd = memfd_create("brygga-panes", MFD_CLOEXEC);
  if (fd < 0 || ftruncate(fd, (off_t)size) < 0) { if (fd >= 0) close(fd); return false; }
  void *px = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (px == MAP_FAILED) { close(fd); return false; }
  struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, (int32_t)size);
  b->wb = wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, opaque ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_ARGB8888);
  wl_shm_pool_destroy(pool); close(fd);
  wl_buffer_add_listener(b->wb, &buf_listener, b);
  b->gem_handle = 0; b->dmabuf_fd = -1; b->px = px;
  b->stride = (uint32_t)(w * 4); b->w = w; b->h = h; b->size = size;
  b->busy = false; b->is_dmabuf = false; b->full_stale = true;
  b->stale_nrows = nrows > 0 ? nrows : 1;
  b->stale_rows = malloc((size_t)b->stale_nrows);
  memset(b->stale_rows, 1, (size_t)b->stale_nrows);
  return true;
}

static uint8_t *buf_map_write(Buf *b, void **map_data, uint32_t *out_stride) {
  if (b->is_dmabuf && b->dmabuf_fd >= 0) {
    struct dma_buf_sync s = { .flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE };
    ioctl(b->dmabuf_fd, DMA_BUF_IOCTL_SYNC, &s);
  }
  *map_data = NULL;
  *out_stride = b->stride;
  return (uint8_t *)b->px;
}

static void buf_unmap_write(Buf *b, void *map_data) {
  (void)map_data;
  if (b->is_dmabuf && b->dmabuf_fd >= 0) {
    struct dma_buf_sync s = { .flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE };
    ioctl(b->dmabuf_fd, DMA_BUF_IOCTL_SYNC, &s);
  }
}

static void fill_solid_lines(uint8_t *dst_base, uint32_t dst_stride, int pw, int y0, int y1, uint32_t px) {
  if (y0 < 0) y0 = 0;
  if (y1 <= y0) return;
  if (!ensure_scratch((size_t)pw)) return;
  for (int x = 0; x < pw; x++) scratch[x] = px;
  for (int y = y0; y < y1; y++) memcpy(dst_base + (size_t)y * dst_stride, scratch, (size_t)pw * 4);
}

static void frame_done(void *data, struct wl_callback *cb, uint32_t t);
static const struct wl_callback_listener frame_listener = { frame_done };

static int font_px(int scale120) { return (int)lround(cfg.points * 96.0 / 72.0 * scale120 / 120.0); }

static bool map_blank_mode(void) {
  static int v = -1;
  if (v < 0) { const char *e = getenv("BRYGGA_PANES_MAP_BLANK"); v = (e && !strcmp(e, "1")) ? 1 : 0; }
  return v == 1;
}

// Size the canvas and grid for the window's logical size and scale. Returns
// true only when geometry or font actually changed: a pure state configure
// (ACTIVATED / SUSPENDED) keeps existing buffers and dirty state intact so
// switching to an unchanged tab commits zero-copy with zero redraws.
static bool layout(Win *w, bool *out_grid_changed) {
  if (out_grid_changed) *out_grid_changed = false;
  Font *nf = font_for(font_px(w->scale120));
  int pw = (int)lround(w->lw * w->scale120 / 120.0), ph = (int)lround(w->lh * w->scale120 / 120.0);
  if (pw < 1) pw = 1;
  if (ph < 1) ph = 1;
  bool geom_changed = !w->geom_valid || pw != w->pw || ph != w->ph ||
                      w->lw != w->geom_lw || w->lh != w->geom_lh ||
                      w->scale120 != w->geom_scale120 || nf != w->font;
  w->font = nf;
  if (!geom_changed) return false;
  if (pw != w->pw || ph != w->ph) {
    // Only free non-busy buffers; busy mismatched buffers free in buf_release.
    for (int i = 0; i < 3; i++) if (w->buf[i].wb && !w->buf[i].busy) buf_free(&w->buf[i]);
    w->pw = pw; w->ph = ph;
  }
  w->geom_lw = w->lw; w->geom_lh = w->lh; w->geom_scale120 = w->scale120; w->geom_valid = true;
  int cols = (pw - 2 * pad_x(w)) / w->font->cw, rows = (ph - 2 * pad_y(w)) / w->font->ch;
  if (cols < 1) cols = 1;
  if (rows < 1) rows = 1;
  w->full = true;
  for (int i = 0; i < 3; i++) {
    if (w->buf[i].wb && w->buf[i].w == pw && w->buf[i].h == ph) {
      w->buf[i].full_stale = true;
      if (w->buf[i].stale_nrows != rows) {
        free(w->buf[i].stale_rows);
        w->buf[i].stale_nrows = rows;
        w->buf[i].stale_rows = malloc((size_t)rows);
      }
      if (w->buf[i].stale_rows) memset(w->buf[i].stale_rows, 1, (size_t)rows);
    }
  }
  if (is_opaque()) {
    struct wl_region *reg = wl_compositor_create_region(compositor);
    wl_region_add(reg, 0, 0, w->lw, w->lh);
    wl_surface_set_opaque_region(w->surf, reg);
    wl_region_destroy(reg);
  }
  if (w->vp) wp_viewport_set_destination(w->vp, w->lw, w->lh);
  pthread_mutex_lock(&w->mu);
  bool changed = cols != w->cols || rows != w->rows, first = !w->cols;
  if (changed) {
    w->cols = cols; w->rows = rows;
    if (w->term) ghostty_terminal_resize(w->term, (uint16_t)cols, (uint16_t)rows, (uint32_t)w->font->cw, (uint32_t)w->font->ch);
    pthread_cond_broadcast(&w->cv);
  }
  pthread_mutex_unlock(&w->mu);
  if (out_grid_changed) *out_grid_changed = (!first && changed);
  // A new scale moves the cells and the padding even when the grid stays.
  if (!first) {
    char s[64]; int n = snprintf(s, sizeof s, "%d %d %d %d %d %d", cols, rows, w->font->cw, w->font->ch, pad_x(w), pad_y(w));
    send_frame(w, 's', s, (size_t)n);
  }
  say("slot %s: %dx%d logical, %dx%d px, scale %d/120, grid %dx%d\n", w->slot, w->lw, w->lh, pw, ph, w->scale120, cols, rows);
  return true;
}

static bool render(Win *w) {
  if (!w->configured) return false;
  if (w->suspended && !w->prewarm) { w->want_frame = true; return false; }
  if (w->frame_cb) { w->want_frame = true; return false; }
  w->want_frame = false;
  double news_at = 0, t_start = now_us();
  pthread_mutex_lock(&w->mu);
  // Content-ready first map: hold back the first buffer commit until the hub's
  // snapshot arrives (with a 1500 ms fallback so a stalled hub never hangs).
  if (!w->term && !w->has_committed && !map_blank_mode() && (t_start - w->opened_at) < 1500000.0) {
    pthread_mutex_unlock(&w->mu);
    w->want_frame = true;
    return false;
  }
  // Synchronized resize settle: hold rendering while waiting for SIGWINCH /
  // DEC-2026 redraw to complete.
  if (w->resize_waiting && !w->suspended) {
    pthread_mutex_unlock(&w->mu);
    w->want_frame = true;
    return false;
  }
  GhosttyTerminal term = w->term;
  bool had_news = w->news;
  news_at = w->news_at;
  w->news = false;
  nimg = 0;
  if (term) {
    // A hold ends early for a selection, which must follow the pointer, or
    // after SYNC_HOLD_MS. While it lasts the window shows the screen from
    // the hold's start once, then nothing new.
    if (w->sync_held && (w->selecting || now_us() >= w->sync_until)) sync_release(w);
    if (w->sync_held) {
      if (w->snap_fresh) {
        GhosttyRenderState s = w->rs; w->rs = w->rs_snap; w->rs_snap = s;
        w->snap_fresh = false; w->full = true;
      }
    } else {
      w->snap_fresh = false;
      rs_update(w, &w->rs, term);
    }
    // A new image, a moved one or new pixels repaint the whole window.
    uint64_t key = collect_images(w, term);
    if (key != w->img_key) { w->img_key = key; w->full = true; }
  }
  // Image pixels belong to the terminal: the reader waits while they are drawn.
  bool held = nimg > 0;
  if (!held) pthread_mutex_unlock(&w->mu);
  Font *f = w->font;
  uint8_t alpha = (uint8_t)lround(cfg.opacity * 255);
  GhosttyRenderStateColors col = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
  bool any = false;
  bool full = w->full || w->suspend_attached || !w->has_committed;
  int cx = -1, cy = -1;
  GhosttyCursorStyle cur_style = GHOSTTY_CURSOR_STYLE_BLOCK;
  GhosttyColorRgb cur_color = { cfg.fg.r, cfg.fg.g, cfg.fg.b };

  if (!term) {
    if (full) {
      for (int i = 0; i < 3; i++) if (w->buf[i].wb) w->buf[i].full_stale = true;
      any = true;
    }
  } else {
    ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_COLORS, &col);
    GhosttyRenderStateDirty dirty = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
    ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty);
    GhosttyRenderStateCursor cur = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
    ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_CURSOR, &cur);
    full = full || dirty == GHOSTTY_RENDER_STATE_DIRTY_FULL;
    if (full) {
      for (int i = 0; i < 3; i++) if (w->buf[i].wb) w->buf[i].full_stale = true;
      any = true;
    }
    bool show = cur.visible && cur.viewport_has_value;
    cx = show ? cur.viewport_x - (cur.wide_tail ? 1 : 0) : -1;
    cy = show ? cur.viewport_y : -1;
    cur_style = cur.visual_style;
    cur_color = col.cursor_has_value ? col.cursor : cfg.has_cursor ? (GhosttyColorRgb){ cfg.cursor.r, cfg.cursor.g, cfg.cursor.b } : col.foreground;
    // A block cursor changes between solid and hollow on focus; bar/underline stay identical.
    bool focus_vis_changed = show && cur_style == GHOSTTY_CURSOR_STYLE_BLOCK && w->focused != w->cur_focused_drawn;
    // A cursor that only changed shape, colour or block-focus redraws its row only.
    bool cur_new = cur_style != w->cur_style_drawn || memcmp(&cur_color, &w->cur_color_drawn, sizeof cur_color) || focus_vis_changed;
    if (dirty != GHOSTTY_RENDER_STATE_DIRTY_FALSE || full || cx != w->cur_x || cy != w->cur_y || cur_new) {
      ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &w->it);
      int y = 0;
      while (ghostty_render_state_row_iterator_next(w->it)) {
        bool rd = false; ghostty_render_state_row_get(w->it, GHOSTTY_RENDER_STATE_ROW_DATA_DIRTY, &rd);
        if (full || rd || y == cy || y == w->cur_y) {
          for (int i = 0; i < 3; i++)
            if (w->buf[i].wb && w->buf[i].stale_rows && y < w->buf[i].stale_nrows) w->buf[i].stale_rows[y] = 1;
          bool no = false; ghostty_render_state_row_set(w->it, GHOSTTY_RENDER_STATE_ROW_OPT_DIRTY, &no);
          any = true;
        }
        y++;
      }
      GhosttyRenderStateDirty clean = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
      ghostty_render_state_set(w->rs, GHOSTTY_RENDER_STATE_OPT_DIRTY, &clean);
    }
    w->cur_x = cx; w->cur_y = cy; w->cur_style_drawn = cur_style; w->cur_color_drawn = cur_color; w->cur_focused_drawn = w->focused;
  }
  w->full = false;

  // Export lock-free SGTG v1 shared-memory cell grid for compositor-direct AGX
  // GPU rendering. In pure Grid Mode (BRYGGA_GRID=1) without Kitty images, commit
  // a 1x1 dummy buffer with wp_viewport and skip 16+ MB dma-buf allocation completely!
  if (term && w->grid && (any || !w->has_committed || w->suspend_attached)) {
    export_termgrid(w, &col, cx, cy, cur_style, cur_color, nimg > 0);
    if (grid_mode() == 2 && nimg == 0 && w->vp) {
      if (held) pthread_mutex_unlock(&w->mu);
      nimg = 0;
      struct wl_buffer *gb = ensure_suspend_buf();
      if (gb) {
        wl_surface_attach(w->surf, gb, 0, 0);
        wl_surface_damage_buffer(w->surf, 0, 0, 1, 1);
        w->has_committed = true;
        w->suspend_attached = false;
        if (!w->suspended) {
          w->frame_cb = wl_surface_frame(w->surf);
          wl_callback_add_listener(w->frame_cb, &frame_listener, w);
        }
        wl_surface_commit(w->surf);
        wl_display_flush(dpy);
        if (w->resumed_at > 0) {
          say("slot %s: switch frame %.3f ms after resume (grid 0-alloc)\n", w->slot,
              (now_us() - w->resumed_at) / 1000.0);
          w->resumed_at = 0; w->alloc_ms = 0;
        }
        return true;
      }
      return false;
    }
  }

  // Pick a free matching-size buffer, or allocate one on demand only when something changed.
  Buf *b = NULL;
  for (int i = 0; i < 3; i++)
    if (!w->buf[i].busy && w->buf[i].wb && w->buf[i].w == w->pw && w->buf[i].h == w->ph) { b = &w->buf[i]; break; }
  if (!b && any) {
    for (int i = 0; i < 3; i++) if (!w->buf[i].wb) {
      double t_alloc = now_us();
      if (buf_make(&w->buf[i], w->pw, w->ph, w->rows)) { b = &w->buf[i]; b->owner = w; }
      if (w->resumed_at > 0) w->alloc_ms += (now_us() - t_alloc) / 1000.0;
      break;
    }
  }
  if (!b) {
    if (held) pthread_mutex_unlock(&w->mu);
    nimg = 0;
    if (any) w->want_frame = true;
    return false;
  }
  bool need_paint = any || b->full_stale;
  if (!need_paint && b->stale_rows) {
    for (int y = 0; y < b->stale_nrows; y++) if (b->stale_rows[y]) { need_paint = true; break; }
  }
  if (!need_paint) {
    if (held) pthread_mutex_unlock(&w->mu);
    nimg = 0;
    return false;
  }

  void *map_data = NULL;
  uint32_t dst_stride = 0;
  uint8_t *dst = buf_map_write(b, &map_data, &dst_stride);
  if (!dst) {
    if (held) pthread_mutex_unlock(&w->mu);
    nimg = 0;
    return false;
  }

  int lo = w->ph, hi = -1;
  int oy = pad_y(w);
  if (!term) {
    GhosttyColorRgb bg = { cfg.bg.r, cfg.bg.g, cfg.bg.b };
    fill_solid_lines(dst, dst_stride, w->pw, 0, w->ph, argb(bg, alpha));
    lo = 0; hi = w->ph - 1;
  } else {
    uint32_t defbg = argb(col.background, alpha);
    if (b->full_stale) {
      fill_solid_lines(dst, dst_stride, w->pw, 0, oy < w->ph ? oy : w->ph, defbg);
      lo = 0; hi = w->ph - 1;
    }
    ghostty_render_state_get(w->rs, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &w->it);
    int y = 0;
    while (ghostty_render_state_row_iterator_next(w->it)) {
      bool stale = b->full_stale || (b->stale_rows && y < b->stale_nrows && b->stale_rows[y]);
      if (stale) {
        paint_row(w, y, &col, cx, y == cy, cur_style, cur_color, dst, dst_stride);
        if (b->stale_rows && y < b->stale_nrows) b->stale_rows[y] = 0;
        int ry0 = oy + y * f->ch;
        int ry1 = ry0 + f->ch - 1;
        if (ry0 < lo) lo = ry0;
        if (ry1 > hi) hi = ry1;
      }
      y++;
    }
    if (b->full_stale) {
      int bot = oy + y * f->ch;
      if (bot < w->ph) fill_solid_lines(dst, dst_stride, w->pw, bot, w->ph, defbg);
    }
  }
  b->full_stale = false;
  buf_unmap_write(b, map_data);
  if (held) pthread_mutex_unlock(&w->mu);
  nimg = 0;

  if (lo < 0) lo = 0;
  if (hi >= w->ph) hi = w->ph - 1;
  wl_surface_attach(w->surf, b->wb, 0, 0);
  w->has_committed = true;
  w->suspend_attached = false;
  if (hi >= lo) wl_surface_damage_buffer(w->surf, 0, lo, w->pw, hi - lo + 1);
  b->busy = true;
  // A hidden surface gets no frame callback: the next frame waits for none.
  if (!w->suspended) {
    w->frame_cb = wl_surface_frame(w->surf);
    wl_callback_add_listener(w->frame_cb, &frame_listener, w);
  }
  wl_surface_commit(w->surf);
  wl_display_flush(dpy);
  // A shown tab's first frame (T421): how long it showed only its background.
  if (w->resumed_at > 0) {
    say("slot %s: switch frame %.3f ms after resume (alloc %.3f, draw %.3f)\n", w->slot,
        (now_us() - w->resumed_at) / 1000.0, w->alloc_ms, (now_us() - t_start) / 1000.0);
    w->resumed_at = 0; w->alloc_ms = 0;
  }
  // Our part of the way out: bytes read to drawing started (the wake), and
  // drawing to commit; a frame that waited for the compositor's callback
  // shows that wait in the first number, marked vsync 1.
  if (had_news && news_at > 0) say("lat out wait %.3f draw %.3f vsync %d\n", (t_start - news_at) / 1000.0, (now_us() - t_start) / 1000.0, w->vsync ? 1 : 0);
  if (had_news && w->key_at > 0) {
    double ms = (now_us() - w->key_at) / 1000.0;
    say("lat key-to-frame %.3f ms\n", ms);
    obs_lat_add(ms);
    w->key_at = 0;
  }
  return true;
}
static void frame_done(void *data, struct wl_callback *cb, uint32_t t) {
  (void)t; Win *w = data;
  wl_callback_destroy(cb); w->frame_cb = NULL;
  if (w->want_frame) { w->vsync = true; render(w); w->vsync = false; }
}

// ---- windows ----
static void destroy_win(Win *w);
// Replace the compositor's pinned full-size dma-buf with a 1x1 shared
// background pixel (wp_viewport preserves lw x lh), causing wl_buffer.release
// to fire immediately and free 100% of the hidden window's GPU buffer RAM.
static void drop_frame(Win *w) {
  w->kept = 0;
  if (w->vp && w->has_committed && !w->suspend_attached) {
    struct wl_buffer *sb = ensure_suspend_buf();
    if (sb) {
      wl_surface_attach(w->surf, sb, 0, 0);
      wl_surface_commit(w->surf);
      wl_display_flush(dpy);
      w->suspend_attached = true;
    }
  }
}
// While a pane window shows, the most recently hidden ones keep their last
// frame (T421), so a tab switched back to shows at once instead of its
// background until it draws again: BRYGGA_PANES_KEEP_HIDDEN of them (default
// 16, enough for every tab + split/pair in a session); older ones drop to the
// 1x1 pixel, and when no pane shows (e.g. switched to Chrome) ALL drop to 0 RAM.
static int keep_hidden(void) {
  static int n = -1;
  if (n < 0) { const char *e = getenv("BRYGGA_PANES_KEEP_HIDDEN"); n = e && *e ? atoi(e) : 16; if (n < 0) n = 0; }
  return n;
}
static uint64_t kept_seq;
static bool kept_over;  // a window was hidden: trim to keep_hidden() once the events are in
static void keep_frame(Win *w) { w->kept = ++kept_seq; kept_over = true; }
// Run after a batch of events: a switch hides the old tab before it shows the
// new one, so trimming at once would drop the very frame about to show.
// With no pane window showing (Rex's workspace is hidden) none keeps one:
// hidden panes pin no GPU RAM then (verify:unified-mem).
static void trim_kept(void) {
  kept_over = false;
  bool shown = false;
  for (Win *o = wins; o; o = o->next) if (o->configured && !o->suspended) shown = true;
  int limit = shown ? keep_hidden() : 0;
  for (;;) {
    int n = 0; Win *oldest = NULL;
    for (Win *o = wins; o; o = o->next)
      if (o->kept) { n++; if (!oldest || o->kept < oldest->kept) oldest = o; }
    if (n <= limit) break;
    drop_frame(oldest);
  }
}
static void flush_wayland_batch(void) {
  bool need_flush = false;
  bool any_shown = false;
  for (Win *o = wins; o; o = o->next) if (o->configured && !o->suspended) { any_shown = true; break; }
  for (Win *w = wins; w; w = w->next) {
    if (!w->pending_configure && !w->pending_layout && !w->pending_render) continue;
    if (w->pending_configure || w->pending_layout) {
      bool grid_changed = false;
      bool geom_changed = layout(w, &grid_changed);
      w->pending_configure = false;
      w->pending_layout = false;
      bool exited_susp = w->suspended_exited;
      w->suspended_exited = false;
      w->pending_render = false;

      // Defer the very first ack+commit until the hub's snapshot populates w->term
      // so the window maps directly with real terminal content (zero blank frame).
      pthread_mutex_lock(&w->mu);
      bool wait_initial = !w->has_committed && !w->term && !map_blank_mode() &&
                          (now_us() - w->opened_at) < 1500000.0;
      bool arm_settle = false;
      if (!wait_initial && !w->suspended && w->has_committed && w->term && grid_changed && w->pending_ack) {
        double now = now_us();
        w->resize_waiting = true;
        w->resize_got_bytes = false;
        w->resize_saw_sync = false;
        w->resize_deadline = now + 35000.0;  // 35 ms idle cap; extended to 70 ms on DEC-2026
        w->resize_quiet_until = 0;
        arm_settle = true;
      }
      bool still_settling = w->resize_waiting && !w->suspended;
      pthread_mutex_unlock(&w->mu);
      if (wait_initial || arm_settle || still_settling) continue;

      bool had_ack = w->pending_ack;
      if (had_ack) {
        xdg_surface_ack_configure(w->xsurf, w->pending_serial);
        w->pending_ack = false;
      }
      if (w->suspended) {
        bool want_keep = any_shown && keep_hidden() > 0 && !w->suspend_attached;
        if (want_keep && (!w->has_committed || geom_changed)) {
          if (!w->kept) keep_frame(w);
          w->prewarm = true;
          bool committed = render(w);
          w->prewarm = false;
          if (!committed && had_ack) { wl_surface_commit(w->surf); need_flush = true; }
        } else if (!w->kept && !w->suspend_attached) {
          if (w->has_committed && any_shown && keep_hidden() > 0) {
            keep_frame(w);
            if (had_ack) { wl_surface_commit(w->surf); need_flush = true; }
          } else {
            drop_frame(w);
            // drop_frame already committed if it attached suspend_buf; else ack now.
            if (had_ack && !w->suspend_attached) { wl_surface_commit(w->surf); need_flush = true; }
          }
        } else if (had_ack) {
          // Already kept or suspend_attached: commit the configure ack (and updated viewport).
          wl_surface_commit(w->surf);
          need_flush = true;
        }
      } else {
        // Never let a stale frame_cb deadlock a resize or resume configure barrier.
        if (had_ack && (geom_changed || exited_susp) && w->frame_cb) {
          wl_callback_destroy(w->frame_cb);
          w->frame_cb = NULL;
        }
        bool committed = render(w);
        if (!committed && had_ack) {
          // Clean kept resume or no-op configure: reuse the compositor's existing buffer
          // and commit the configure ack immediately (0 allocs, 0 pixels drawn).
          wl_surface_commit(w->surf);
          need_flush = true;
          if (w->resumed_at > 0) {
            say("slot %s: switch frame %.3f ms after resume (alloc 0.000, draw 0.000)\n", w->slot,
                (now_us() - w->resumed_at) / 1000.0);
            w->resumed_at = 0; w->alloc_ms = 0;
          }
        }
      }
    } else if (w->pending_render) {
      w->pending_render = false;
      if (!w->suspended) render(w);
    }
  }
  if (kept_over || !any_shown) trim_kept();
  if (need_flush) wl_display_flush(dpy);
}
static void xs_configure(void *data, struct xdg_surface *xs, uint32_t serial) {
  (void)xs; Win *w = data;
  w->configured = true;
  w->pending_ack = true;
  w->pending_serial = serial;
  w->pending_configure = true;
}
static const struct xdg_surface_listener xs_listener = { xs_configure };
static void top_configure(void *data, struct xdg_toplevel *t, int32_t width, int32_t height, struct wl_array *states) {
  (void)t; Win *w = data;
  bool susp = false;
  if (states) {
    uint32_t *st;
    wl_array_for_each(st, states) {
      if (*st == XDG_TOPLEVEL_STATE_SUSPENDED) susp = true;
    }
  }
  if (susp != w->suspended) {
    w->suspended = susp;
    if (susp) {
      w->suspended_exited = false;
      pthread_mutex_lock(&w->mu);
      w->resize_waiting = false;
      w->resize_quiet_until = 0;
      pthread_mutex_unlock(&w->mu);
      if (w->frame_cb) { wl_callback_destroy(w->frame_cb); w->frame_cb = NULL; }
      for (int i = 0; i < 3; i++) if (w->buf[i].wb && !w->buf[i].busy) buf_free(&w->buf[i]);
      say("slot %s: suspended (releasing buffers)\n", w->slot);
    } else {
      w->suspended_exited = true;
      if (w->suspend_attached || !w->has_committed) w->full = true;
      // Until it draws again the compositor shows its kept frame, else the
      // background: what the bench counts as a blank switch.
      say("slot %s: resumed %s\n", w->slot, w->kept ? "showing its kept frame" : (w->has_committed && !w->suspend_attached) ? "showing its last frame" : "blank");
      w->kept = 0;
      w->resumed_at = now_us(); w->alloc_ms = 0;
    }
  }
  if (width > 0 && height > 0) { w->lw = width; w->lh = height; }
  else if (!w->lw) {
    Font *f = font_for(font_px(w->scale120));
    w->lw = (int)lround((80 * f->cw + 2 * pad_x(w)) * 120.0 / w->scale120);
    w->lh = (int)lround((24 * f->ch + 2 * pad_y(w)) * 120.0 / w->scale120);
  }
}
static void top_close(void *data, struct xdg_toplevel *t) {
  (void)t; Win *w = data;
  // The person closed the window: the x frame tells the hub to close its Rex
  // tab (T482); then it sees the connection end. A window lost any other way
  // sends none, and the hub opens it again.
  send_frame(w, 'x', NULL, 0);
  pthread_mutex_lock(&w->mu); w->closing = true; pthread_cond_broadcast(&w->cv); pthread_mutex_unlock(&w->mu);
  wake();
}
static void top_bounds(void *d, struct xdg_toplevel *t, int32_t w, int32_t h) { (void)d; (void)t; (void)w; (void)h; }
static void top_caps(void *d, struct xdg_toplevel *t, struct wl_array *a) { (void)d; (void)t; (void)a; }
static const struct xdg_toplevel_listener top_listener = { top_configure, top_close, top_bounds, top_caps };
static void frac_preferred(void *data, struct wp_fractional_scale_v1 *f, uint32_t scale) {
  (void)f; Win *w = data;
  if ((int)scale == w->scale120) return;
  w->scale120 = (int)scale;
  if (w->configured) { w->pending_layout = true; w->pending_render = true; }
}
static const struct wp_fractional_scale_v1_listener frac_listener = { frac_preferred };
static void surf_enter(void *d, struct wl_surface *s, struct wl_output *o) { (void)d; (void)s; (void)o; }
static void surf_leave(void *d, struct wl_surface *s, struct wl_output *o) { (void)d; (void)s; (void)o; }
static void surf_scale(void *data, struct wl_surface *s, int32_t factor) {
  (void)s; Win *w = data;
  if (w->frac || factor * 120 == w->scale120) return;  // fractional scale wins
  w->scale120 = factor * 120;
  wl_surface_set_buffer_scale(w->surf, 1);
  if (w->configured) { w->pending_layout = true; w->pending_render = true; }
}
static void surf_transform(void *d, struct wl_surface *s, uint32_t t) { (void)d; (void)s; (void)t; }
static const struct wl_surface_listener surf_listener = { surf_enter, surf_leave, surf_scale, surf_transform };

static Win *open_win(const char *sock, const char *slot) {
  for (Win *o = wins; o; o = o->next) if (!strcmp(o->slot, slot) && !strcmp(o->sock, sock)) return o;
  Win *w = calloc(1, sizeof *w);
  snprintf(w->sock, sizeof w->sock, "%s", sock);
  snprintf(w->slot, sizeof w->slot, "%s", slot);
  pthread_mutex_init(&w->mu, NULL); pthread_mutex_init(&w->send_mu, NULL); pthread_cond_init(&w->cv, NULL);
  w->fd = -1; w->scale120 = 120; w->cur_x = w->cur_y = -1;
  w->opened_at = now_us();
  for (int i = 0; i < 3; i++) w->buf[i].dmabuf_fd = -1;
  ghostty_render_state_new(NULL, &w->rs); ghostty_render_state_new(NULL, &w->rs_snap);
  ghostty_render_state_row_iterator_new(NULL, &w->it);
  ghostty_render_state_row_cells_new(NULL, &w->cells);
  ghostty_render_state_image_iterator_new(NULL, &w->iit);
  w->surf = wl_compositor_create_surface(compositor);
  grid_open(w);
  wl_surface_add_listener(w->surf, &surf_listener, w);
  if (frac_mgr && viewporter) {
    w->frac = wp_fractional_scale_manager_v1_get_fractional_scale(frac_mgr, w->surf);
    wp_fractional_scale_v1_add_listener(w->frac, &frac_listener, w);
    w->vp = wp_viewporter_get_viewport(viewporter, w->surf);
  }
  w->xsurf = xdg_wm_base_get_xdg_surface(wm_base, w->surf);
  xdg_surface_add_listener(w->xsurf, &xs_listener, w);
  w->top = xdg_surface_get_toplevel(w->xsurf);
  xdg_toplevel_add_listener(w->top, &top_listener, w);
  xdg_toplevel_set_app_id(w->top, app_id);
  // The hub finds a window it did not open by this tag or title, until it names it.
  char t[96]; snprintf(t, sizeof t, "brygga-slot %s", slot);
  xdg_toplevel_set_title(w->top, t);
  if (tag_mgr) xdg_toplevel_tag_manager_v1_set_toplevel_tag(tag_mgr, w->top, t);
  wl_surface_commit(w->surf);
  w->next = wins; wins = w;
  pthread_create(&w->th, NULL, reader, w); w->th_started = true;
  say("open slot %s on %s\n", slot, sock);
  return w;
}
static void destroy_win(Win *w) {
  pthread_mutex_lock(&w->mu); w->closing = true; pthread_cond_broadcast(&w->cv); pthread_mutex_unlock(&w->mu);
  pthread_mutex_lock(&w->send_mu); if (w->fd >= 0) shutdown(w->fd, SHUT_RDWR); pthread_mutex_unlock(&w->send_mu);
  if (w->th_started) pthread_join(w->th, NULL);
  for (Win **p = &wins; *p; p = &(*p)->next) if (*p == w) { *p = w->next; break; }
  if (kbd_focus == w) kbd_focus = NULL;
  if (ptr_focus == w) ptr_focus = NULL;
  if (w->frame_cb) wl_callback_destroy(w->frame_cb);
  for (int i = 0; i < 3; i++) buf_free(&w->buf[i]);
  if (w->vp) wp_viewport_destroy(w->vp);
  if (w->frac) wp_fractional_scale_v1_destroy(w->frac);
  xdg_toplevel_destroy(w->top); xdg_surface_destroy(w->xsurf); wl_surface_destroy(w->surf);
  ghostty_render_state_row_cells_free(w->cells); ghostty_render_state_image_iterator_free(w->iit); ghostty_render_state_row_iterator_free(w->it); ghostty_render_state_free(w->rs);
  if (w->rs_snap) ghostty_render_state_free(w->rs_snap);
  if (w->gesture) ghostty_selection_gesture_free(w->gesture, w->term);
  if (w->term) ghostty_terminal_free(w->term);
  free(w->title);
  grid_close(w);
  say("closed slot %s\n", w->slot);
  free(w);
  wl_display_flush(dpy);
}
static Win *win_of(struct wl_surface *s) { for (Win *w = wins; w; w = w->next) if (w->surf == s) return w; return NULL; }

// ---- keys ----
static struct xkb_context *xkb;
static struct xkb_keymap *keymap;
static struct xkb_state *xkb_st;
static int repeat_rate = 25, repeat_delay = 600;
static int repeat_fd = -1; static uint32_t repeat_key; static Win *repeat_win;
static uint32_t input_serial;  // the last key or button, which a clipboard offer names
static bool copy_selection(Win *w);
static void clear_selection(Win *w);
static GhosttyKeyEncoder kenc; static GhosttyKeyEvent kev;

static GhosttyKey key_of(uint32_t k) {
  static const struct { uint16_t ev; uint16_t gk; } map[] = {
    {KEY_GRAVE, GHOSTTY_KEY_BACKQUOTE}, {KEY_BACKSLASH, GHOSTTY_KEY_BACKSLASH}, {KEY_LEFTBRACE, GHOSTTY_KEY_BRACKET_LEFT},
    {KEY_RIGHTBRACE, GHOSTTY_KEY_BRACKET_RIGHT}, {KEY_COMMA, GHOSTTY_KEY_COMMA}, {KEY_EQUAL, GHOSTTY_KEY_EQUAL},
    {KEY_102ND, GHOSTTY_KEY_INTL_BACKSLASH}, {KEY_MINUS, GHOSTTY_KEY_MINUS}, {KEY_DOT, GHOSTTY_KEY_PERIOD},
    {KEY_APOSTROPHE, GHOSTTY_KEY_QUOTE}, {KEY_SEMICOLON, GHOSTTY_KEY_SEMICOLON}, {KEY_SLASH, GHOSTTY_KEY_SLASH},
    {KEY_LEFTALT, GHOSTTY_KEY_ALT_LEFT}, {KEY_RIGHTALT, GHOSTTY_KEY_ALT_RIGHT}, {KEY_BACKSPACE, GHOSTTY_KEY_BACKSPACE},
    {KEY_CAPSLOCK, GHOSTTY_KEY_CAPS_LOCK}, {KEY_COMPOSE, GHOSTTY_KEY_CONTEXT_MENU}, {KEY_LEFTCTRL, GHOSTTY_KEY_CONTROL_LEFT},
    {KEY_RIGHTCTRL, GHOSTTY_KEY_CONTROL_RIGHT}, {KEY_ENTER, GHOSTTY_KEY_ENTER}, {KEY_LEFTMETA, GHOSTTY_KEY_META_LEFT},
    {KEY_RIGHTMETA, GHOSTTY_KEY_META_RIGHT}, {KEY_LEFTSHIFT, GHOSTTY_KEY_SHIFT_LEFT}, {KEY_RIGHTSHIFT, GHOSTTY_KEY_SHIFT_RIGHT},
    {KEY_SPACE, GHOSTTY_KEY_SPACE}, {KEY_TAB, GHOSTTY_KEY_TAB}, {KEY_DELETE, GHOSTTY_KEY_DELETE}, {KEY_END, GHOSTTY_KEY_END},
    {KEY_HOME, GHOSTTY_KEY_HOME}, {KEY_INSERT, GHOSTTY_KEY_INSERT}, {KEY_PAGEDOWN, GHOSTTY_KEY_PAGE_DOWN},
    {KEY_PAGEUP, GHOSTTY_KEY_PAGE_UP}, {KEY_DOWN, GHOSTTY_KEY_ARROW_DOWN}, {KEY_LEFT, GHOSTTY_KEY_ARROW_LEFT},
    {KEY_RIGHT, GHOSTTY_KEY_ARROW_RIGHT}, {KEY_UP, GHOSTTY_KEY_ARROW_UP}, {KEY_NUMLOCK, GHOSTTY_KEY_NUM_LOCK},
    {KEY_KPPLUS, GHOSTTY_KEY_NUMPAD_ADD}, {KEY_KPDOT, GHOSTTY_KEY_NUMPAD_DECIMAL}, {KEY_KPSLASH, GHOSTTY_KEY_NUMPAD_DIVIDE},
    {KEY_KPENTER, GHOSTTY_KEY_NUMPAD_ENTER}, {KEY_KPEQUAL, GHOSTTY_KEY_NUMPAD_EQUAL}, {KEY_KPASTERISK, GHOSTTY_KEY_NUMPAD_MULTIPLY},
    {KEY_KPMINUS, GHOSTTY_KEY_NUMPAD_SUBTRACT}, {KEY_KPCOMMA, GHOSTTY_KEY_NUMPAD_COMMA}, {KEY_ESC, GHOSTTY_KEY_ESCAPE},
  };
  if (k >= KEY_1 && k <= KEY_9) return (GhosttyKey)(GHOSTTY_KEY_DIGIT_1 + (int)(k - KEY_1));
  if (k == KEY_0) return GHOSTTY_KEY_DIGIT_0;
  static const uint16_t letters[26] = { KEY_A, KEY_B, KEY_C, KEY_D, KEY_E, KEY_F, KEY_G, KEY_H, KEY_I, KEY_J, KEY_K, KEY_L, KEY_M,
    KEY_N, KEY_O, KEY_P, KEY_Q, KEY_R, KEY_S, KEY_T, KEY_U, KEY_V, KEY_W, KEY_X, KEY_Y, KEY_Z };
  for (int i = 0; i < 26; i++) if (letters[i] == k) return (GhosttyKey)(GHOSTTY_KEY_A + i);
  if (k >= KEY_F1 && k <= KEY_F10) return (GhosttyKey)(GHOSTTY_KEY_F1 + (int)(k - KEY_F1));
  if (k == KEY_F11) return GHOSTTY_KEY_F11; if (k == KEY_F12) return GHOSTTY_KEY_F12;
  if (k >= KEY_F13 && k <= KEY_F24) return (GhosttyKey)(GHOSTTY_KEY_F13 + (int)(k - KEY_F13));
  static const uint16_t kp[10] = { KEY_KP0, KEY_KP1, KEY_KP2, KEY_KP3, KEY_KP4, KEY_KP5, KEY_KP6, KEY_KP7, KEY_KP8, KEY_KP9 };
  for (int i = 0; i < 10; i++) if (kp[i] == k) return (GhosttyKey)(GHOSTTY_KEY_NUMPAD_0 + i);
  for (size_t i = 0; i < sizeof map / sizeof *map; i++) if (map[i].ev == k) return (GhosttyKey)map[i].gk;
  return GHOSTTY_KEY_UNIDENTIFIED;
}
// The key a keysym names: function keys by keysym, letters and digits by
// the unshifted keysym, so a layout or a virtual keyboard's own keymap
// (wtype's) gives the right key whatever the keycode.
static GhosttyKey key_of_sym(xkb_keysym_t s) {
  if (s >= XKB_KEY_a && s <= XKB_KEY_z) return (GhosttyKey)(GHOSTTY_KEY_A + (int)(s - XKB_KEY_a));
  if (s >= XKB_KEY_A && s <= XKB_KEY_Z) return (GhosttyKey)(GHOSTTY_KEY_A + (int)(s - XKB_KEY_A));
  if (s >= XKB_KEY_0 && s <= XKB_KEY_9) return (GhosttyKey)(GHOSTTY_KEY_DIGIT_0 + (int)(s - XKB_KEY_0));
  if (s >= XKB_KEY_F1 && s <= XKB_KEY_F12) return (GhosttyKey)(GHOSTTY_KEY_F1 + (int)(s - XKB_KEY_F1));
  if (s >= XKB_KEY_KP_0 && s <= XKB_KEY_KP_9) return (GhosttyKey)(GHOSTTY_KEY_NUMPAD_0 + (int)(s - XKB_KEY_KP_0));
  switch (s) {
  case XKB_KEY_Return: return GHOSTTY_KEY_ENTER;          case XKB_KEY_KP_Enter: return GHOSTTY_KEY_NUMPAD_ENTER;
  case XKB_KEY_BackSpace: return GHOSTTY_KEY_BACKSPACE;   case XKB_KEY_Tab: case XKB_KEY_ISO_Left_Tab: return GHOSTTY_KEY_TAB;
  case XKB_KEY_Escape: return GHOSTTY_KEY_ESCAPE;         case XKB_KEY_space: return GHOSTTY_KEY_SPACE;
  case XKB_KEY_Up: return GHOSTTY_KEY_ARROW_UP;           case XKB_KEY_Down: return GHOSTTY_KEY_ARROW_DOWN;
  case XKB_KEY_Left: return GHOSTTY_KEY_ARROW_LEFT;       case XKB_KEY_Right: return GHOSTTY_KEY_ARROW_RIGHT;
  case XKB_KEY_Home: return GHOSTTY_KEY_HOME;             case XKB_KEY_End: return GHOSTTY_KEY_END;
  case XKB_KEY_Page_Up: return GHOSTTY_KEY_PAGE_UP;       case XKB_KEY_Page_Down: return GHOSTTY_KEY_PAGE_DOWN;
  case XKB_KEY_Insert: return GHOSTTY_KEY_INSERT;         case XKB_KEY_Delete: return GHOSTTY_KEY_DELETE;
  case XKB_KEY_minus: return GHOSTTY_KEY_MINUS;           case XKB_KEY_equal: return GHOSTTY_KEY_EQUAL;
  case XKB_KEY_bracketleft: return GHOSTTY_KEY_BRACKET_LEFT; case XKB_KEY_bracketright: return GHOSTTY_KEY_BRACKET_RIGHT;
  case XKB_KEY_backslash: return GHOSTTY_KEY_BACKSLASH;   case XKB_KEY_semicolon: return GHOSTTY_KEY_SEMICOLON;
  case XKB_KEY_apostrophe: return GHOSTTY_KEY_QUOTE;      case XKB_KEY_grave: return GHOSTTY_KEY_BACKQUOTE;
  case XKB_KEY_comma: return GHOSTTY_KEY_COMMA;           case XKB_KEY_period: return GHOSTTY_KEY_PERIOD;
  case XKB_KEY_slash: return GHOSTTY_KEY_SLASH;
  case XKB_KEY_Shift_L: return GHOSTTY_KEY_SHIFT_LEFT;    case XKB_KEY_Shift_R: return GHOSTTY_KEY_SHIFT_RIGHT;
  case XKB_KEY_Control_L: return GHOSTTY_KEY_CONTROL_LEFT; case XKB_KEY_Control_R: return GHOSTTY_KEY_CONTROL_RIGHT;
  case XKB_KEY_Alt_L: return GHOSTTY_KEY_ALT_LEFT;        case XKB_KEY_Alt_R: return GHOSTTY_KEY_ALT_RIGHT;
  case XKB_KEY_Super_L: return GHOSTTY_KEY_META_LEFT;     case XKB_KEY_Super_R: return GHOSTTY_KEY_META_RIGHT;
  default: return GHOSTTY_KEY_UNIDENTIFIED;
  }
}
static GhosttyMods mods_now(void) {
  GhosttyMods m = 0;
  if (!xkb_st) return m;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_SHIFT, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_SHIFT;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_CTRL, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_CTRL;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_ALT, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_ALT;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_LOGO, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_SUPER;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_CAPS, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_CAPS_LOCK;
  if (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_NUM, XKB_STATE_MODS_EFFECTIVE) > 0) m |= GHOSTTY_MODS_NUM_LOCK;
  return m;
}
static void scroll_view(Win *w, GhosttyTerminalScrollViewportTag tag, intptr_t delta) {
  pthread_mutex_lock(&w->mu);
  if (w->term) {
    GhosttyTerminalScrollViewport b = { .tag = tag };
    if (tag == GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA_PROMPT) b.value.delta_prompt = delta; else b.value.delta = delta;
    ghostty_terminal_scroll_viewport(w->term, b);
    sync_release(w);  // the person scrolls: the screen follows at once
    w->news = true;
  }
  pthread_mutex_unlock(&w->mu);
  render(w);
}
static bool mode_on(Win *w, GhosttyMode m) {
  GhosttyTerminalModeConfig mc = { .mode = m, .value = false };
  return w->term && ghostty_terminal_get(w->term, GHOSTTY_TERMINAL_DATA_MODE, &mc) == GHOSTTY_SUCCESS && mc.value;
}
static void paste(Win *w);
static void send_keys(Win *w, const void *b, size_t n) {
  if (!n) return;
  w->key_at = now_us();
  send_frame(w, 'k', b, n);
}
// Ctrl+1 to Ctrl+9 (Cmd+N through roder) are Rex keymap chords, tab N and
// the last tab (T225): the hub, not the program, gets them, as a 'c' frame
// naming the chord, and runs what the keymap binds to it.
static bool tab_chord(GhosttyKey key, GhosttyMods m) {
  GhosttyMods mm = m & (GHOSTTY_MODS_SHIFT | GHOSTTY_MODS_CTRL | GHOSTTY_MODS_ALT | GHOSTTY_MODS_SUPER);
  return mm == GHOSTTY_MODS_CTRL && key >= GHOSTTY_KEY_DIGIT_1 && key <= GHOSTTY_KEY_DIGIT_9;
}
// The person's Ghostty keybinds that act in the window, not the program.
static bool binding(Win *w, GhosttyKey key, GhosttyMods m) {
  GhosttyMods mm = m & (GHOSTTY_MODS_SHIFT | GHOSTTY_MODS_CTRL | GHOSTTY_MODS_ALT | GHOSTTY_MODS_SUPER);
  if (tab_chord(key, m)) {
    char ch[16]; int n = snprintf(ch, sizeof ch, "ctrl+%d", 1 + (int)(key - GHOSTTY_KEY_DIGIT_1));
    say("slot %s: chord %s\n", w->slot, ch);
    send_frame(w, 'c', ch, (size_t)n);
    return true;
  }
  if ((key == GHOSTTY_KEY_INSERT && mm == GHOSTTY_MODS_SHIFT) || (key == GHOSTTY_KEY_V && mm == (GHOSTTY_MODS_CTRL | GHOSTTY_MODS_SHIFT))) { paste(w); return true; }
  // Cmd+C (roder sends Ctrl+Insert) copies the selection; with none, the
  // program gets the key (Ghostty's performable:), so Emacs copies its own.
  if ((key == GHOSTTY_KEY_INSERT && mm == GHOSTTY_MODS_CTRL) || (key == GHOSTTY_KEY_C && mm == (GHOSTTY_MODS_CTRL | GHOSTTY_MODS_SHIFT)))
    { bool c = copy_selection(w); say("slot %s: copy key, %s\n", w->slot, c ? "copied" : "no selection"); return c; }
  if (key == GHOSTTY_KEY_ARROW_LEFT && mm == GHOSTTY_MODS_SUPER) { send_keys(w, "\x01", 1); return true; }
  if (key == GHOSTTY_KEY_ARROW_RIGHT && mm == GHOSTTY_MODS_SUPER) { send_keys(w, "\x05", 1); return true; }
  if ((key == GHOSTTY_KEY_ARROW_UP || key == GHOSTTY_KEY_ARROW_DOWN) && (mm == GHOSTTY_MODS_SUPER || mm == (GHOSTTY_MODS_SUPER | GHOSTTY_MODS_SHIFT))) {
    scroll_view(w, GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA_PROMPT, key == GHOSTTY_KEY_ARROW_UP ? -1 : 1); return true; }
  if (mm == GHOSTTY_MODS_SHIFT && (key == GHOSTTY_KEY_PAGE_UP || key == GHOSTTY_KEY_PAGE_DOWN)) {
    scroll_view(w, GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA, (key == GHOSTTY_KEY_PAGE_UP ? -1 : 1) * (intptr_t)(w->rows > 1 ? w->rows - 1 : 1)); return true; }
  if (mm == GHOSTTY_MODS_SHIFT && key == GHOSTTY_KEY_HOME) { scroll_view(w, GHOSTTY_TERMINAL_SCROLL_VIEWPORT_TOP, 0); return true; }
  if (mm == GHOSTTY_MODS_SHIFT && key == GHOSTTY_KEY_END) { scroll_view(w, GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM, 0); return true; }
  return false;
}
static void key_event(Win *w, uint32_t key, GhosttyKeyAction action) {
  if (!w || !xkb_st) return;
  double t0 = now_us();
  GhosttyMods m = mods_now();
  xkb_keycode_t kc = key + 8;
  char utf8[64] = {0};
  if (action != GHOSTTY_KEY_ACTION_RELEASE) xkb_state_key_get_utf8(xkb_st, kc, utf8, sizeof utf8);
  // Control characters are the encoder's to make from the key and mods.
  if ((unsigned char)utf8[0] < 0x20 || (unsigned char)utf8[0] == 0x7f) utf8[0] = 0;
  GhosttyMods consumed = 0;
  xkb_mod_mask_t cm = xkb_state_key_get_consumed_mods2(xkb_st, kc, XKB_CONSUMED_MODE_GTK);
  if (cm & (1u << xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_SHIFT))) consumed |= GHOSTTY_MODS_SHIFT;
  if (cm & (1u << xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_ALT))) consumed |= GHOSTTY_MODS_ALT;
  if (cm & (1u << xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_CTRL))) consumed |= GHOSTTY_MODS_CTRL;
  const xkb_keysym_t *syms = NULL;
  uint32_t unshifted = 0;
  xkb_keysym_t sym0 = XKB_KEY_NoSymbol;
  if (xkb_keymap_key_get_syms_by_level(keymap, kc, xkb_state_key_get_layout(xkb_st, kc), 0, &syms) > 0) { sym0 = syms[0]; unshifted = xkb_keysym_to_utf32(sym0); }
  GhosttyKey gk = key_of_sym(xkb_state_key_get_one_sym(xkb_st, kc));
  if (gk == GHOSTTY_KEY_UNIDENTIFIED) gk = key_of_sym(sym0);
  if (gk == GHOSTTY_KEY_UNIDENTIFIED) gk = key_of(key);
  if (action != GHOSTTY_KEY_ACTION_RELEASE && binding(w, gk, m)) return;
  if (action == GHOSTTY_KEY_ACTION_RELEASE && tab_chord(gk, m)) return;
  ghostty_key_event_set_action(kev, action);
  ghostty_key_event_set_key(kev, gk);
  ghostty_key_event_set_mods(kev, m);
  ghostty_key_event_set_consumed_mods(kev, consumed);
  ghostty_key_event_set_composing(kev, false);
  ghostty_key_event_set_utf8(kev, (GhosttyString){ .ptr = (const uint8_t *)utf8, .len = strlen(utf8) });
  ghostty_key_event_set_unshifted_codepoint(kev, unshifted);
  uint8_t out[128]; size_t n = 0;
  pthread_mutex_lock(&w->mu);
  bool ok = false;
  if (w->term) {
    ghostty_key_encoder_set_from_terminal(kenc, w->term);
    ok = ghostty_key_encoder_encode(kenc, kev, out, sizeof out, &n) == GHOSTTY_SUCCESS;
  }
  pthread_mutex_unlock(&w->mu);
  if (ok && n) {
    send_keys(w, out, n);
    if (action == GHOSTTY_KEY_ACTION_PRESS) clear_selection(w);  // as Ghostty's selection-clear-on-typing
    say("lat key-in %.3f ms\n", (now_us() - t0) / 1000.0);
    // A key scrolls a pane back to the bottom, as in Ghostty.
    pthread_mutex_lock(&w->mu);
    bool scrolled = false;
    if (w->term) {
      bool active = true; ghostty_terminal_get(w->term, GHOSTTY_TERMINAL_DATA_VIEWPORT_ACTIVE, &active);
      if (!active) { GhosttyTerminalScrollViewport b = { .tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM }; ghostty_terminal_scroll_viewport(w->term, b); sync_release(w); w->news = scrolled = true; }
    }
    pthread_mutex_unlock(&w->mu);
    if (scrolled) render(w);
  }
}
static void arm_repeat(uint32_t key, Win *w) {
  struct itimerspec its = {0};
  if (key && repeat_rate > 0) {
    its.it_value.tv_sec = repeat_delay / 1000; its.it_value.tv_nsec = (long)(repeat_delay % 1000) * 1000000L;
    long iv = 1000000000L / repeat_rate; its.it_interval.tv_sec = iv / 1000000000L; its.it_interval.tv_nsec = iv % 1000000000L;
  }
  repeat_key = key; repeat_win = w;
  timerfd_settime(repeat_fd, 0, &its, NULL);
}
static void kb_keymap(void *d, struct wl_keyboard *k, uint32_t format, int32_t fd, uint32_t size) {
  (void)d; (void)k;
  if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) { close(fd); return; }
  char *s = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
  close(fd);
  if (s == MAP_FAILED) return;
  struct xkb_keymap *km = xkb_keymap_new_from_string(xkb, s, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS);
  munmap(s, size);
  if (!km) return;
  if (xkb_st) xkb_state_unref(xkb_st);
  if (keymap) xkb_keymap_unref(keymap);
  keymap = km; xkb_st = xkb_state_new(km);
}
static void kb_enter(void *d, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s, struct wl_array *keys) {
  (void)d; (void)k; (void)serial; (void)keys;
  Win *w = win_of(s); kbd_focus = w;
  say("keyboard enter %s\n", w ? w->slot : "?");
  if (w) {
    bool was = w->focused;
    w->focused = true;
    // Only a block cursor changes appearance on focus; render() updates its row alone.
    if (!was && w->cur_style_drawn == GHOSTTY_CURSOR_STYLE_BLOCK) w->pending_render = true;
  }
}
static void kb_leave(void *d, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s) {
  (void)d; (void)k; (void)serial;
  Win *w = win_of(s);
  say("keyboard leave %s\n", w ? w->slot : "?");
  if (w) {
    bool was = w->focused;
    w->focused = false;
    if (was && w->cur_style_drawn == GHOSTTY_CURSOR_STYLE_BLOCK) w->pending_render = true;
  }
  if (kbd_focus == w) kbd_focus = NULL;
  arm_repeat(0, NULL);
}
static void kb_key(void *d, struct wl_keyboard *k, uint32_t serial, uint32_t time, uint32_t key, uint32_t state) {
  (void)d; (void)k; (void)time;
  input_serial = serial;
  if (!kbd_focus) return;
  if (state == WL_KEYBOARD_KEY_STATE_PRESSED) {
    key_event(kbd_focus, key, GHOSTTY_KEY_ACTION_PRESS);
    if (keymap && xkb_keymap_key_repeats(keymap, key + 8)) arm_repeat(key, kbd_focus);
  } else {
    key_event(kbd_focus, key, GHOSTTY_KEY_ACTION_RELEASE);
    if (repeat_key == key) arm_repeat(0, NULL);
  }
}
static void kb_mods(void *d, struct wl_keyboard *k, uint32_t serial, uint32_t dep, uint32_t lat, uint32_t lock, uint32_t group) {
  (void)d; (void)k; (void)serial;
  if (xkb_st) xkb_state_update_mask(xkb_st, dep, lat, lock, 0, 0, group);
}
static void kb_repeat(void *d, struct wl_keyboard *k, int32_t rate, int32_t delay) { (void)d; (void)k; repeat_rate = rate; repeat_delay = delay; }
static const struct wl_keyboard_listener kb_listener = { kb_keymap, kb_enter, kb_leave, kb_key, kb_mods, kb_repeat };

// ---- paste: the clipboard's text, framed as the program asked (mode 2004) ----
static struct wl_data_source *copy_src; static char *copy_text; static size_t copy_len;  // what we copied, while it is the clipboard
static void offer_mime(void *d, struct wl_data_offer *o, const char *mime) {
  (void)d;
  if (!strcmp(mime, "text/plain;charset=utf-8") || !strcmp(mime, "text/plain") || !strcmp(mime, "UTF8_STRING"))
    wl_data_offer_set_user_data(o, (void *)1);
}
static void offer_actions(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static void offer_action(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static const struct wl_data_offer_listener offer_listener = { offer_mime, offer_actions, offer_action };
static void dd_offer(void *d, struct wl_data_device *dd, struct wl_data_offer *o) { (void)d; (void)dd; wl_data_offer_add_listener(o, &offer_listener, NULL); }
static void dd_enter(void *d, struct wl_data_device *dd, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *o) {
  (void)d; (void)dd; (void)s; (void)sf; (void)x; (void)y; if (o) wl_data_offer_destroy(o); }
static void dd_leave(void *d, struct wl_data_device *dd) { (void)d; (void)dd; }
static void dd_motion(void *d, struct wl_data_device *dd, uint32_t t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)dd; (void)t; (void)x; (void)y; }
static void dd_drop(void *d, struct wl_data_device *dd) { (void)d; (void)dd; }
static void dd_selection(void *d, struct wl_data_device *dd, struct wl_data_offer *o) {
  (void)d; (void)dd;
  if (selection_offer && selection_offer != o) wl_data_offer_destroy(selection_offer);
  selection_offer = o; selection_text = o && wl_data_offer_get_user_data(o);
}
static const struct wl_data_device_listener dd_listener = { dd_offer, dd_enter, dd_leave, dd_motion, dd_drop, dd_selection };
static void paste(Win *w) {
  char *data = NULL; size_t len = 0, cap = 0;
  if (copy_src && copy_text) {
    // The clipboard is ours: reading it through the compositor would wait
    // on this very loop to answer.
    len = copy_len; data = malloc(len + 1); memcpy(data, copy_text, len);
    goto encode;
  }
  if (!selection_offer || !selection_text) return;
  int p[2]; if (pipe2(p, O_CLOEXEC) < 0) return;
  wl_data_offer_receive(selection_offer, "text/plain;charset=utf-8", p[1]);
  close(p[1]);
  wl_display_flush(dpy);
  for (;;) {
    struct pollfd pf = { p[0], POLLIN, 0 };
    if (poll(&pf, 1, 2000) <= 0) break;
    if (cap - len < 65536) { cap = cap * 2 + 65536; data = realloc(data, cap); }
    ssize_t n = read(p[0], data + len, cap - len);
    if (n <= 0) break;
    len += (size_t)n;
  }
  close(p[0]);
encode:
  say("slot %s: paste %zu bytes%s\n", w->slot, len, copy_src ? " (ours)" : "");
  if (!len) { free(data); return; }
  pthread_mutex_lock(&w->mu);
  bool bracketed = mode_on(w, GHOSTTY_MODE_BRACKETED_PASTE);
  pthread_mutex_unlock(&w->mu);
  size_t need = 0;
  ghostty_paste_encode(data, len, bracketed, NULL, 0, &need);
  uint8_t *out = malloc(need + 1); size_t n = 0;
  if (ghostty_paste_encode(data, len, bracketed, out, need, &n) == GHOSTTY_SUCCESS) send_keys(w, out, n);
  free(out); free(data);
}

// ---- the pointer: the wheel scrolls, or goes to a program that asked for the mouse ----
static void set_cursor(struct wl_pointer *p, uint32_t serial, Win *w);
static GhosttyMouseEncoder menc; static GhosttyMouseEvent mev;
static double ptr_x, ptr_y, wheel_acc; static uint32_t ptr_buttons;
// This frame's axis source and wheel notches (wl_pointer v5 sends both before the axis).
static uint32_t axis_src = WL_POINTER_AXIS_SOURCE_FINGER; static int32_t axis_notches;
static void mouse_send(Win *w, GhosttyMouseAction a, GhosttyMouseButton b) {
  uint8_t out[64]; size_t n = 0; bool ok = false;
  pthread_mutex_lock(&w->mu);
  if (w->term) {
    ghostty_mouse_encoder_set_from_terminal(menc, w->term);
    GhosttyMouseEncoderSize sz = GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
    sz.screen_width = (uint32_t)w->pw; sz.screen_height = (uint32_t)w->ph;
    sz.cell_width = (uint32_t)w->font->cw; sz.cell_height = (uint32_t)w->font->ch;
    sz.padding_left = sz.padding_right = (uint32_t)pad_x(w); sz.padding_top = sz.padding_bottom = (uint32_t)pad_y(w);
    ghostty_mouse_encoder_set(menc, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &sz);
    bool any = ptr_buttons != 0; ghostty_mouse_encoder_set(menc, GHOSTTY_MOUSE_ENCODER_OPT_ANY_BUTTON_PRESSED, &any);
    ghostty_mouse_event_set_action(mev, a);
    if (b) ghostty_mouse_event_set_button(mev, b); else ghostty_mouse_event_clear_button(mev);
    ghostty_mouse_event_set_mods(mev, mods_now());
    ghostty_mouse_event_set_position(mev, (GhosttyMousePosition){ (float)(ptr_x * w->scale120 / 120.0), (float)(ptr_y * w->scale120 / 120.0) });
    ok = ghostty_mouse_encoder_encode(menc, mev, out, sizeof out, &n) == GHOSTTY_SUCCESS;
  }
  pthread_mutex_unlock(&w->mu);
  if (ok && n) send_frame(w, 'k', out, n);
}
static bool tracking(Win *w) {
  pthread_mutex_lock(&w->mu);
  bool t = mode_on(w, GHOSTTY_MODE_MOUSE_EVENT_NORMAL) || mode_on(w, GHOSTTY_MODE_MOUSE_EVENT_BUTTON) ||
           mode_on(w, GHOSTTY_MODE_MOUSE_EVENT_ANY) || mode_on(w, GHOSTTY_MODE_MOUSE_EVENT_X10);
  pthread_mutex_unlock(&w->mu);
  return t;
}

// ---- selecting with the mouse, and copying it ----
// The left button selects (a click a cell, two a word, three a line), unless
// the program asked for the mouse; Shift selects even then, as in Ghostty.
// libghostty's gesture turns the presses and drags into a selection, which
// the terminal keeps and the render state reports row by row.
static GhosttySelectionGestureEvent sev_press, sev_drag, sev_release;
// The cell under the pointer, clamped to the grid. Under w->mu.
static bool pointer_ref(Win *w, GhosttyGridRef *ref, GhosttySurfacePosition *pos) {
  if (!w->term || !w->font || w->cols < 1) return false;
  double px = ptr_x * w->scale120 / 120.0, py = ptr_y * w->scale120 / 120.0;
  int cx = (int)floor((px - pad_x(w)) / w->font->cw), cy = (int)floor((py - pad_y(w)) / w->font->ch);
  if (cx < 0) cx = 0; if (cx >= w->cols) cx = w->cols - 1;
  if (cy < 0) cy = 0; if (cy >= w->rows) cy = w->rows - 1;
  GhosttyPoint pt = { .tag = GHOSTTY_POINT_TAG_VIEWPORT, .value = { .coordinate = { .x = (uint16_t)cx, .y = (uint32_t)cy } } };
  memset(ref, 0, sizeof *ref);
  if (ghostty_terminal_grid_ref(w->term, pt, ref) != GHOSTTY_SUCCESS) return false;
  pos->x = px; pos->y = py;
  return true;
}
static bool has_selection(Win *w) {
  GhosttySelection s = { 0 };
  return w->term && ghostty_terminal_get(w->term, GHOSTTY_TERMINAL_DATA_SELECTION, &s) == GHOSTTY_SUCCESS;
}
// Make SEL the terminal's selection, or clear it. Under w->mu.
static void set_selection(Win *w, GhosttyResult r, GhosttySelection *sel) {
  ghostty_terminal_set(w->term, GHOSTTY_TERMINAL_OPT_SELECTION, r == GHOSTTY_SUCCESS ? (const void *)sel : NULL);
  w->news = true; w->full = true;
}
static void select_event(Win *w, GhosttySelectionGestureEvent ev, uint64_t time_ms) {
  pthread_mutex_lock(&w->mu);
  GhosttyGridRef ref; GhosttySurfacePosition pos;
  if (!w->gesture) ghostty_selection_gesture_new(NULL, &w->gesture);
  if (w->gesture && pointer_ref(w, &ref, &pos)) {
    ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_REF, &ref);
    if (ev != sev_release) ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_POSITION, &pos);
    if (ev == sev_press) {
      uint64_t ns = time_ms * 1000000ull, iv = 500000000ull; double dist = w->font->cw;
      ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_TIME_NS, &ns);
      ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_REPEAT_INTERVAL_NS, &iv);
      ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_REPEAT_DISTANCE, &dist);
    }
    if (ev == sev_drag) {
      GhosttySelectionGestureGeometry g = { (uint32_t)w->cols, (uint32_t)w->font->cw, (uint32_t)pad_x(w), (uint32_t)w->ph };
      ghostty_selection_gesture_event_set(ev, GHOSTTY_SELECTION_GESTURE_EVENT_OPT_GEOMETRY, &g);
    }
    GhosttySelection sel = { 0 };
    GhosttyResult r = ghostty_selection_gesture_event(w->gesture, w->term, ev, &sel);
    if (ev != sev_release && r != GHOSTTY_INVALID_VALUE) set_selection(w, r, &sel);
  }
  pthread_mutex_unlock(&w->mu);
  render(w);
}
static void clear_selection(Win *w) {
  pthread_mutex_lock(&w->mu);
  bool had = has_selection(w);
  if (had) set_selection(w, GHOSTTY_NO_VALUE, NULL);
  pthread_mutex_unlock(&w->mu);
  if (had) render(w);
}
static void src_target(void *d, struct wl_data_source *s, const char *m) { (void)d; (void)s; (void)m; }
static void src_send(void *d, struct wl_data_source *s, const char *mime, int32_t fd) {
  (void)d; (void)s; (void)mime;
  if (copy_text) { int fl = fcntl(fd, F_GETFL); if (fl >= 0) fcntl(fd, F_SETFL, fl & ~O_NONBLOCK); write_all(fd, copy_text, copy_len); }
  close(fd);
}
static void src_cancelled(void *d, struct wl_data_source *s) { (void)d; wl_data_source_destroy(s); if (copy_src == s) copy_src = NULL; }
static void src_dnd(void *d, struct wl_data_source *s) { (void)d; (void)s; }
static void src_action(void *d, struct wl_data_source *s, uint32_t a) { (void)d; (void)s; (void)a; }
static const struct wl_data_source_listener src_listener = { src_target, src_send, src_cancelled, src_dnd, src_dnd, src_action };
// Copy the selection to the clipboard, as Ghostty does (unwrapped, trailing
// spaces trimmed): false when there is none, so the key goes to the program.
static bool copy_selection(Win *w) {
  if (!ddm || !data_device) return false;
  uint8_t *text = NULL; size_t len = 0;
  pthread_mutex_lock(&w->mu);
  GhosttySelection s = { 0 };
  if (w->term && ghostty_terminal_get(w->term, GHOSTTY_TERMINAL_DATA_SELECTION, &s) == GHOSTTY_SUCCESS) {
    GhosttyFormatter f = NULL;
    if (ghostty_formatter_terminal_new(NULL, &f, w->term) == GHOSTTY_SUCCESS) {
      bool yes = true;
      ghostty_formatter_set(f, GHOSTTY_FORMATTER_OPT_UNWRAP, &yes);
      ghostty_formatter_set(f, GHOSTTY_FORMATTER_OPT_TRIM, &yes);
      ghostty_formatter_set(f, GHOSTTY_FORMATTER_OPT_SELECTION, &s);
      if (ghostty_formatter_format_alloc(f, NULL, &text, &len) != GHOSTTY_SUCCESS) { text = NULL; len = 0; }
      ghostty_formatter_free(f);
    }
  }
  pthread_mutex_unlock(&w->mu);
  if (!text) return false;
  free(copy_text); copy_text = malloc(len + 1); memcpy(copy_text, text, len); copy_text[len] = 0; copy_len = len;
  ghostty_free(NULL, text, len);
  if (copy_src) wl_data_source_destroy(copy_src);
  copy_src = wl_data_device_manager_create_data_source(ddm);
  wl_data_source_add_listener(copy_src, &src_listener, NULL);
  wl_data_source_offer(copy_src, "text/plain;charset=utf-8");
  wl_data_source_offer(copy_src, "text/plain");
  wl_data_source_offer(copy_src, "UTF8_STRING");
  wl_data_device_set_selection(data_device, copy_src, input_serial);
  wl_display_flush(dpy);
  say("slot %s: copied %zu bytes\n", w->slot, len);
  return true;
}
static void pt_enter(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
  (void)d; (void)p; (void)serial;
  ptr_focus = win_of(s); ptr_x = wl_fixed_to_double(x); ptr_y = wl_fixed_to_double(y);
  set_cursor(p, serial, ptr_focus);
}
static void pt_leave(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) { (void)d; (void)p; (void)serial; (void)s; ptr_focus = NULL; }
static void pt_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
  (void)d; (void)p; (void)t;
  ptr_x = wl_fixed_to_double(x); ptr_y = wl_fixed_to_double(y);
  if (ptr_focus && ptr_focus->selecting) select_event(ptr_focus, sev_drag, t);
  else if (ptr_focus && tracking(ptr_focus)) mouse_send(ptr_focus, GHOSTTY_MOUSE_ACTION_MOTION, 0);
}
static void pt_button(void *d, struct wl_pointer *p, uint32_t serial, uint32_t t, uint32_t button, uint32_t state) {
  (void)d; (void)p;
  input_serial = serial;
  GhosttyMouseButton b = button == BTN_LEFT ? GHOSTTY_MOUSE_BUTTON_LEFT : button == BTN_RIGHT ? GHOSTTY_MOUSE_BUTTON_RIGHT :
                         button == BTN_MIDDLE ? GHOSTTY_MOUSE_BUTTON_MIDDLE : GHOSTTY_MOUSE_BUTTON_UNKNOWN;
  uint32_t bit = 1u << (button & 31);
  if (state == WL_POINTER_BUTTON_STATE_PRESSED) ptr_buttons |= bit; else ptr_buttons &= ~bit;
  Win *w = ptr_focus;
  if (w && b == GHOSTTY_MOUSE_BUTTON_LEFT && state != WL_POINTER_BUTTON_STATE_PRESSED && w->selecting) {
    w->selecting = false; select_event(w, sev_release, t); return;
  }
  if (w && b == GHOSTTY_MOUSE_BUTTON_LEFT && state == WL_POINTER_BUTTON_STATE_PRESSED && (!tracking(w) || (mods_now() & GHOSTTY_MODS_SHIFT))) {
    w->selecting = true; select_event(w, sev_press, t); return;
  }
  if (ptr_focus && b != GHOSTTY_MOUSE_BUTTON_UNKNOWN && tracking(ptr_focus))
    mouse_send(ptr_focus, state == WL_POINTER_BUTTON_STATE_PRESSED ? GHOSTTY_MOUSE_ACTION_PRESS : GHOSTTY_MOUSE_ACTION_RELEASE, b);
}
static void pt_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t axis, wl_fixed_t value) {
  (void)d; (void)p; (void)t;
  Win *w = ptr_focus;
  if (!w || axis != WL_POINTER_AXIS_VERTICAL_SCROLL || !w->font) return;
  // As Ghostty's GTK runtime: a wheel scrolls its notches (axis_discrete)
  // times the discrete multiplier and ignores the in-between values of a
  // high-resolution wheel; a touchpad its distance times 10, in cells, times
  // the precision multiplier (verify:scroll checks the two agree).
  if (axis_src == WL_POINTER_AXIS_SOURCE_WHEEL) { wheel_acc += axis_notches * cfg.scroll_discrete; axis_notches = 0; }
  else wheel_acc += wl_fixed_to_double(value) * 10.0 * w->scale120 / 120.0 / w->font->ch * cfg.scroll_precision;
  int lines = (int)wheel_acc;
  if (!lines) return;
  // Ghostty drops the rest of a line once it scrolls; so do we, so a swipe
  // scrolls the same lines in a pane window as in Ghostty.
  wheel_acc = 0;
  if (tracking(w)) {
    for (int i = 0; i < abs(lines); i++) {
      mouse_send(w, GHOSTTY_MOUSE_ACTION_PRESS, lines < 0 ? GHOSTTY_MOUSE_BUTTON_FOUR : GHOSTTY_MOUSE_BUTTON_FIVE);
    }
    return;
  }
  pthread_mutex_lock(&w->mu);
  bool alt = mode_on(w, GHOSTTY_MODE_ALT_SCREEN) && mode_on(w, GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL);
  bool app = mode_on(w, GHOSTTY_MODE_CURSOR_KEYS);
  pthread_mutex_unlock(&w->mu);
  if (alt) {
    // Alternate scroll: the wheel is arrow keys, for less and the like.
    for (int i = 0; i < abs(lines); i++) send_frame(w, 'k', lines < 0 ? (app ? "\x1bOA" : "\x1b[A") : (app ? "\x1bOB" : "\x1b[B"), 3);
    return;
  }
  scroll_view(w, GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA, lines);
}
static void pt_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; axis_notches = 0; }
static void pt_axis_source(void *d, struct wl_pointer *p, uint32_t s) { (void)d; (void)p; axis_src = s; }
static void pt_axis_stop(void *d, struct wl_pointer *p, uint32_t t, uint32_t a) { (void)d; (void)p; (void)t; (void)a; }
static void pt_axis_discrete(void *d, struct wl_pointer *p, uint32_t a, int32_t v) { (void)d; (void)p; if (a == WL_POINTER_AXIS_VERTICAL_SCROLL) axis_notches += v; }
static const struct wl_pointer_listener pt_listener = { pt_enter, pt_leave, pt_motion, pt_button, pt_axis, pt_frame, pt_axis_source, pt_axis_stop, pt_axis_discrete };

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
  (void)d;
  // A seat can lose its keyboard and get one back (a virtual keyboard such
  // as wtype's comes and goes): the old object then hears nothing more.
  if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !keyboard) { keyboard = wl_seat_get_keyboard(s); wl_keyboard_add_listener(keyboard, &kb_listener, NULL); }
  else if (!(caps & WL_SEAT_CAPABILITY_KEYBOARD) && keyboard) { wl_keyboard_release(keyboard); keyboard = NULL; kbd_focus = NULL; arm_repeat(0, NULL); }
  if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer) { pointer = wl_seat_get_pointer(s); wl_pointer_add_listener(pointer, &pt_listener, NULL); }
  else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && pointer) { wl_pointer_release(pointer); pointer = NULL; ptr_focus = NULL; }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_listener = { seat_caps, seat_name };
static void ping(void *d, struct xdg_wm_base *b, uint32_t serial) { (void)d; xdg_wm_base_pong(b, serial); }
static const struct xdg_wm_base_listener wm_listener = { ping };
static void dmabuf_format(void *d, struct zwp_linux_dmabuf_v1 *z, uint32_t fmt) {
  (void)d; (void)z;
  if (fmt == DRM_FORMAT_ARGB8888) dmabuf_argb_linear = true;
  if (fmt == DRM_FORMAT_XRGB8888) dmabuf_xrgb_linear = true;
}
static void dmabuf_modifier(void *d, struct zwp_linux_dmabuf_v1 *z, uint32_t fmt, uint32_t hi, uint32_t lo) {
  (void)d; (void)z;
  uint64_t mod = ((uint64_t)hi << 32) | lo;
  if (mod != DRM_FORMAT_MOD_LINEAR && mod != DRM_FORMAT_MOD_INVALID) return;
  if (fmt == DRM_FORMAT_ARGB8888) dmabuf_argb_linear = true;
  if (fmt == DRM_FORMAT_XRGB8888) dmabuf_xrgb_linear = true;
}
static const struct zwp_linux_dmabuf_v1_listener dmabuf_listener = { dmabuf_format, dmabuf_modifier };
static int try_drm_dumb(const char *path) {
  int fd = open(path, O_RDWR | O_CLOEXEC);
  if (fd < 0) return -1;
  struct drm_mode_create_dumb creq = { .width = 16, .height = 16, .bpp = 32 };
  if (ioctl(fd, DRM_IOCTL_MODE_CREATE_DUMB, &creq) < 0) { close(fd); return -1; }
  struct drm_mode_map_dumb mreq = { .handle = creq.handle };
  struct drm_prime_handle preq = { .handle = creq.handle, .flags = DRM_CLOEXEC | DRM_RDWR, .fd = -1 };
  bool ok = ioctl(fd, DRM_IOCTL_MODE_MAP_DUMB, &mreq) == 0 &&
            ioctl(fd, DRM_IOCTL_PRIME_HANDLE_TO_FD, &preq) == 0 && preq.fd >= 0;
  if (preq.fd >= 0) close(preq.fd);
  struct drm_mode_destroy_dumb d = { .handle = creq.handle };
  ioctl(fd, DRM_IOCTL_MODE_DESTROY_DUMB, &d);
  if (!ok) { close(fd); return -1; }
  return fd;
}
static void init_drm_dumb(void) {
  const char *mode = getenv("BRYGGA_PANES_BUFFER");
  if (mode && !strcmp(mode, "shm")) { want_dmabuf = false; return; }
  if (!dmabuf) return;
  const char *node = getenv("BRYGGA_PANES_DRM_NODE");
  if (node && *node) {
    drm_fd = try_drm_dumb(node);
    return;
  }
  for (int i = 0; i < 8; i++) {
    char p[32]; snprintf(p, sizeof p, "/dev/dri/card%d", i);
    drm_fd = try_drm_dumb(p);
    if (drm_fd >= 0) return;
  }
}
static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t ver) {
  (void)d;
  if (!strcmp(iface, wl_compositor_interface.name)) compositor = wl_registry_bind(r, name, &wl_compositor_interface, ver < 4 ? ver : 4);
  else if (!strcmp(iface, wl_shm_interface.name)) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
  else if (!strcmp(iface, zwp_linux_dmabuf_v1_interface.name) && ver >= 3) {
    dmabuf = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, 3);
    zwp_linux_dmabuf_v1_add_listener(dmabuf, &dmabuf_listener, NULL);
  }
  else if (!strcmp(iface, xdg_wm_base_interface.name)) { wm_base = wl_registry_bind(r, name, &xdg_wm_base_interface, ver < 6 ? ver : 6); xdg_wm_base_add_listener(wm_base, &wm_listener, NULL); }
  else if (!strcmp(iface, wl_seat_interface.name) && !seat) { seat = wl_registry_bind(r, name, &wl_seat_interface, ver < 5 ? ver : 5); wl_seat_add_listener(seat, &seat_listener, NULL); }
  else if (!strcmp(iface, wp_fractional_scale_manager_v1_interface.name)) frac_mgr = wl_registry_bind(r, name, &wp_fractional_scale_manager_v1_interface, 1);
  else if (!strcmp(iface, wp_viewporter_interface.name)) viewporter = wl_registry_bind(r, name, &wp_viewporter_interface, 1);
  else if (!strcmp(iface, xdg_activation_v1_interface.name)) activation = wl_registry_bind(r, name, &xdg_activation_v1_interface, 1);
  else if (!strcmp(iface, xdg_toplevel_tag_manager_v1_interface.name)) tag_mgr = wl_registry_bind(r, name, &xdg_toplevel_tag_manager_v1_interface, 1);
  else if (!strcmp(iface, wl_data_device_manager_interface.name)) ddm = wl_registry_bind(r, name, &wl_data_device_manager_interface, ver < 3 ? ver : 3);
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t name) { (void)d; (void)r; (void)name; }
static const struct wl_registry_listener reg_listener = { reg_global, reg_remove };

// ---- the pointer's image ----
static struct wl_cursor_theme *cursor_theme; static struct wl_surface *cursor_surf; static int cursor_scale;
static void set_cursor(struct wl_pointer *p, uint32_t serial, Win *w) {
  int sc = w ? (w->scale120 + 119) / 120 : 1;
  if (!cursor_theme || cursor_scale != sc) {
    if (cursor_theme) wl_cursor_theme_destroy(cursor_theme);
    const char *sz = getenv("XCURSOR_SIZE");
    cursor_theme = wl_cursor_theme_load(getenv("XCURSOR_THEME"), (sz ? atoi(sz) : 24) * sc, shm);
    cursor_scale = sc;
  }
  if (!cursor_theme) return;
  struct wl_cursor *c = wl_cursor_theme_get_cursor(cursor_theme, "text");
  if (!c) c = wl_cursor_theme_get_cursor(cursor_theme, "xterm");
  if (!c) c = wl_cursor_theme_get_cursor(cursor_theme, "left_ptr");
  if (!c || !c->image_count) return;
  struct wl_cursor_image *img = c->images[0];
  if (!cursor_surf) cursor_surf = wl_compositor_create_surface(compositor);
  wl_surface_set_buffer_scale(cursor_surf, sc);
  wl_surface_attach(cursor_surf, wl_cursor_image_get_buffer(img), 0, 0);
  wl_surface_damage_buffer(cursor_surf, 0, 0, (int32_t)img->width, (int32_t)img->height);
  wl_surface_commit(cursor_surf);
  wl_pointer_set_cursor(p, serial, cursor_surf, (int32_t)img->hotspot_x / sc, (int32_t)img->hotspot_y / sc);
}

// ---- the control socket: brygga-panes --open asks the running one ----
static void control_path(char *out, size_t n) {
  const char *rt = getenv("XDG_RUNTIME_DIR"); const char *wd = getenv("WAYLAND_DISPLAY");
  char d[256]; snprintf(d, sizeof d, "%s", wd && *wd ? wd : "wayland-0");
  for (char *c = d; *c; c++) if (*c == '/') *c = '_';  // a display named by its full path
  snprintf(out, n, "%s/brygga-panes-%s.sock", rt && *rt ? rt : "/tmp", d);
}
// The control socket's file as bound, so this process removes only its own:
// a retired one (make refresh's handover) leaves the path to its successor.
static dev_t ctl_dev; static ino_t ctl_ino;
static bool retired;
static void unlink_own_control(void) {
  char path[512]; control_path(path, sizeof path);
  struct stat st;
  if (ctl_ino && stat(path, &st) == 0 && st.st_dev == ctl_dev && st.st_ino == ctl_ino) unlink(path);
  ctl_ino = 0;
}
static int control_listen(void) {
  char path[512]; control_path(path, sizeof path);
  // Starters take turns (W377): several --open at once after a restart found
  // the last run's stale file, and one removed the socket another had just
  // bound, so its first window was never opened.
  char lpath[530]; snprintf(lpath, sizeof lpath, "%s.lock", path);
  int lk = open(lpath, O_CREAT | O_RDWR | O_CLOEXEC, 0600);
  if (lk >= 0) flock(lk, LOCK_EX);
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a; memset(&a, 0, sizeof a); a.sun_family = AF_UNIX; strncpy(a.sun_path, path, sizeof a.sun_path - 1);
  if (bind(fd, (struct sockaddr *)&a, sizeof a) < 0) {
    // One already answers there: this process is not needed. A stale file goes.
    int c = relay_connect(path);
    if (c >= 0) { close(c); close(fd); if (lk >= 0) close(lk); return -2; }
    unlink(path);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) < 0) { close(fd); if (lk >= 0) close(lk); return -1; }
  }
  listen(fd, 16);
  struct stat st; if (stat(path, &st) == 0) { ctl_dev = st.st_dev; ctl_ino = st.st_ino; }
  if (lk >= 0) close(lk);
  return fd;
}
static bool ask_open(const char *sock, const char *slot) {
  char path[512]; control_path(path, sizeof path);
  int c = relay_connect(path);
  if (c < 0) return false;
  char line[700]; int n = snprintf(line, sizeof line, "open %s %s\n", sock, slot);
  bool ok = write_all(c, line, (size_t)n);
  char r[8]; struct pollfd pf = { c, POLLIN, 0 };
  if (ok && poll(&pf, 1, 3000) > 0) ok = read(c, r, sizeof r) > 0;
  close(c);
  return ok;
}
static void put_utf8(char *o, size_t *k, uint32_t cp) {
  if (cp < 0x80) o[(*k)++] = (char)cp;
  else if (cp < 0x800) { o[(*k)++] = (char)(0xC0 | cp >> 6); o[(*k)++] = (char)(0x80 | (cp & 0x3F)); }
  else if (cp < 0x10000) { o[(*k)++] = (char)(0xE0 | cp >> 12); o[(*k)++] = (char)(0x80 | (cp >> 6 & 0x3F)); o[(*k)++] = (char)(0x80 | (cp & 0x3F)); }
  else { o[(*k)++] = (char)(0xF0 | cp >> 18); o[(*k)++] = (char)(0x80 | (cp >> 12 & 0x3F)); o[(*k)++] = (char)(0x80 | (cp >> 6 & 0x3F)); o[(*k)++] = (char)(0x80 | (cp & 0x3F)); }
}
static void screen_text(Win *w, int fd) {
  GhosttyRenderState s = NULL; GhosttyRenderStateRowIterator it = NULL; GhosttyRenderStateRowCells cells = NULL;
  if (ghostty_render_state_new(NULL, &s) != GHOSTTY_SUCCESS) return;
  ghostty_render_state_row_iterator_new(NULL, &it);
  ghostty_render_state_row_cells_new(NULL, &cells);
  pthread_mutex_lock(&w->mu);
  bool ok = w->term && ghostty_render_state_update(s, w->term) == GHOSTTY_SUCCESS;
  w->rs_last = NULL;  // s took the dirty marks: the window's state starts over
  pthread_mutex_unlock(&w->mu);
  if (ok && ghostty_render_state_get(s, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &it) == GHOSTTY_SUCCESS)
    while (ghostty_render_state_row_iterator_next(it)) {
      char o[4096]; size_t k = 0;
      if (ghostty_render_state_row_get(it, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &cells) == GHOSTTY_SUCCESS)
        while (ghostty_render_state_row_cells_next(cells) && k < sizeof o - 8) {
          GhosttyCell raw = 0; GhosttyCellWide wd = GHOSTTY_CELL_WIDE_NARROW;
          if (ghostty_render_state_row_cells_get(cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw) == GHOSTTY_SUCCESS)
            ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wd);
          if (wd == GHOSTTY_CELL_WIDE_SPACER_TAIL) continue;
          uint32_t len = 0, cps[16] = {0}; GhosttyCodepointBuffer gb = { .ptr = cps, .cap = 16 };
          ghostty_render_state_row_cells_get(cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &len);
          if (len) ghostty_render_state_row_cells_get(cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &gb);
          put_utf8(o, &k, len && cps[0] ? cps[0] : ' ');
        }
      while (k && o[k - 1] == ' ') k--;
      o[k++] = '\n';
      write_all(fd, o, k);
    }
  ghostty_render_state_row_cells_free(cells); ghostty_render_state_row_iterator_free(it); ghostty_render_state_free(s);
}
static void control_accept(int *lfd) {
  int c = accept4(*lfd, NULL, NULL, SOCK_CLOEXEC);
  if (c < 0) return;
  char line[700]; size_t k = 0;
  struct pollfd pf = { c, POLLIN, 0 };
  while (k < sizeof line - 1 && poll(&pf, 1, 1000) > 0) {
    ssize_t n = read(c, line + k, sizeof line - 1 - k);
    if (n <= 0) break;
    k += (size_t)n;
    if (memchr(line, '\n', k)) break;
  }
  line[k] = 0;
  char sock[512], slot[64];
  if (sscanf(line, "open %511s %63s", sock, slot) == 2) { open_win(sock, slot); write_all(c, "ok\n", 3); }
  else if (!strncmp(line, "retire", 6)) {
    // make refresh hands the windows to a new build (brygga.windows' handover):
    // stop taking windows, free the path for the next --open, and exit once
    // the hub has closed the last one.
    unlink_own_control(); close(*lfd); *lfd = -1; retired = true;
    char o[64]; int n = snprintf(o, sizeof o, "ok %d\n", (int)getpid()); write_all(c, o, (size_t)n);
    say("retired\n");
  }
  else if (!strncmp(line, "list", 4)) {
    for (Win *w = wins; w; w = w->next) { char o[700]; int n = snprintf(o, sizeof o, "%s %s %dx%d\n", w->slot, w->sock, w->cols, w->rows); write_all(c, o, (size_t)n); }
  }
  else if (sscanf(line, "screen %63s", slot) == 1) {
    // What SLOT's window shows, a line per row, read from its terminal by a
    // render state of its own: tests compare it with Rex's screen (T272).
    for (Win *w = wins; w; w = w->next) if (!strcmp(w->slot, slot)) { screen_text(w, c); break; }
  }
  else if (!strncmp(line, "stats", 5)) {
    int gm = grid_mode();
    char h[160];
    int hn = snprintf(h, sizeof h, "backend %s grid=%s\n",
                      dmabuf_ready(is_opaque()) ? "dmabuf" : "shm",
                      gm == 2 ? "pure" : gm == 1 ? "hybrid" : "off");
    write_all(c, h, (size_t)hn);
    for (Win *w = wins; w; w = w->next) {
      int nb = 0, nbusy = 0, ndma = 0;
      for (int i = 0; i < 3; i++) if (w->buf[i].wb) { nb++; if (w->buf[i].busy) nbusy++; if (w->buf[i].is_dmabuf) ndma++; }
      uint64_t ggen = w->grid ? atomic_load_explicit(&w->grid->hdr.gen, memory_order_relaxed) : 0;
      char o[256];
      int n = snprintf(o, sizeof o, "win %s bufs=%d busy=%d dmabuf=%d grid_gen=%llu suspended=%d %dx%d\n",
                       w->slot, nb, nbusy, ndma, (unsigned long long)ggen, w->suspended ? 1 : 0, w->pw, w->ph);
      write_all(c, o, (size_t)n);
    }
  }
  close(c);
}

// A bell asks for attention: an activation request with a token no input
// event backs, which the compositor shows as an urgent window, not a focus
// change (sway does so).
static void token_done(void *data, struct xdg_activation_token_v1 *t, const char *token) {
  Win *w = data;
  for (Win *o = wins; o; o = o->next) if (o == w) { xdg_activation_v1_activate(activation, token, w->surf); break; }
  xdg_activation_token_v1_destroy(t);
}
static const struct xdg_activation_token_v1_listener token_listener = { token_done };
static void ring(Win *w) {
  if (!activation || w->focused) return;
  struct xdg_activation_token_v1 *t = xdg_activation_v1_get_activation_token(activation);
  xdg_activation_token_v1_add_listener(t, &token_listener, w);
  xdg_activation_token_v1_set_surface(t, w->surf);
  xdg_activation_token_v1_commit(t);
  say("slot %s: bell\n", w->slot);
}

// Commit a deferred configure ack (from wait-for-snapshot or resize settle)
// atomically with the fresh rendered frame.
static void commit_deferred_ack_and_render(Win *w) {
  if (w->pending_ack) {
    xdg_surface_ack_configure(w->xsurf, w->pending_serial);
    w->pending_ack = false;
    if (w->frame_cb) { wl_callback_destroy(w->frame_cb); w->frame_cb = NULL; }
  }
  if (!render(w) && !w->suspended && w->has_committed) {
    wl_surface_commit(w->surf);
  }
}

// The news from reader threads: new bytes, titles, bells, closed windows.
static void on_wake(void) {
  uint64_t v; ssize_t r = read(wake_fd, &v, 8); (void)r;
  for (Win *w = wins, *next; w; w = next) {
    next = w->next;
    pthread_mutex_lock(&w->mu);
    bool closing = w->closing, news = w->news, tnew = w->title_new, bell = w->bell;
    bool has_term = w->term != NULL;
    bool waiting_resize = w->resize_waiting;
    char *title = tnew ? strdup(w->title ? w->title : "") : NULL;
    w->title_new = false; w->bell = false;
    pthread_mutex_unlock(&w->mu);
    if (closing) { free(title); destroy_win(w); continue; }
    if (title) { xdg_toplevel_set_title(w->top, title); free(title); }
    if (bell) ring(w);
    if (w->configured && !waiting_resize && w->pending_ack && has_term) {
      if (w->suspended) {
        // Hidden window got its initial snapshot: prewarm or ack cleanly.
        w->pending_configure = true;
        flush_wayland_batch();
      } else {
        commit_deferred_ack_and_render(w);
      }
    } else if (news && !waiting_resize) {
      render(w);
    }
  }
  wl_display_flush(dpy);
}

// A hold past its deadline ends, and its window draws what the program
// left: serve()'s poll wakes for the soonest one (sync_wait), so a program
// that crashed mid-frame never leaves its pane frozen. Also wakes for
// initial snapshot fallback and SIGWINCH resize-settle deadlines.
static int sync_wait(void) {
  int ms = -1; double now = now_us();
  for (Win *w = wins; w; w = w->next) {
    pthread_mutex_lock(&w->mu);
    if (w->sync_held) {
      double left = (w->sync_until - now) / 1000.0;
      int m = left <= 0 ? 0 : (int)ceil(left);
      if (ms < 0 || m < ms) ms = m;
    }
    if (w->resize_waiting && !w->suspended) {
      double dl = w->resize_deadline;
      if (!w->sync_held && w->resize_got_bytes && w->resize_quiet_until > 0 && w->resize_quiet_until < dl)
        dl = w->resize_quiet_until;
      double left = (dl - now) / 1000.0;
      int m = left <= 0 ? 0 : (int)ceil(left);
      if (ms < 0 || m < ms) ms = m;
    }
    if (w->configured && !w->has_committed && !w->term && !map_blank_mode()) {
      double left = (w->opened_at + 1500000.0 - now) / 1000.0;
      int m = left <= 0 ? 0 : (int)ceil(left);
      if (ms < 0 || m < ms) ms = m;
    }
    pthread_mutex_unlock(&w->mu);
  }
  return ms;
}
static void sync_expire(void) {
  double now = now_us();
  bool any_commit = false;
  for (Win *w = wins; w; w = w->next) {
    pthread_mutex_lock(&w->mu);
    bool due = w->sync_held && now >= w->sync_until;
    if (due) { sync_release(w); say("slot %s: hold timed out\n", w->slot); }
    bool settle_done = false;
    if (w->resize_waiting && !w->suspended) {
      double dl = w->resize_deadline;
      if (!w->sync_held && w->resize_got_bytes && w->resize_quiet_until > 0 && w->resize_quiet_until < dl)
        dl = w->resize_quiet_until;
      if (now >= dl) {
        w->resize_waiting = false;
        w->resize_quiet_until = 0;
        settle_done = true;
      }
    }
    bool init_fallback = w->configured && !w->has_committed && !w->term && !map_blank_mode() &&
                         (now - w->opened_at) >= 1500000.0;
    pthread_mutex_unlock(&w->mu);
    if (settle_done) {
      commit_deferred_ack_and_render(w);
      any_commit = true;
    } else if (init_fallback) {
      w->pending_configure = true;
      flush_wayland_batch();
      any_commit = true;
    } else if (due) {
      render(w);
      any_commit = true;
    }
  }
  if (any_commit) wl_display_flush(dpy);
}

static int serve(const char *first_sock, const char *first_slot) {
  signal(SIGPIPE, SIG_IGN);
  const char *lp = getenv("BRYGGA_PANES_LOG");
  if (lp && *lp) logf_ = fopen(lp, "a");
  if (getenv("BRYGGA_PANES_CLASS") && *getenv("BRYGGA_PANES_CLASS")) app_id = getenv("BRYGGA_PANES_CLASS");
  int lfd = control_listen();
  if (lfd == -2) {
    // Another brygga-panes runs: hand it the window.
    if (first_sock) return ask_open(first_sock, first_slot) ? 0 : 1;
    return 0;
  }
  if (lfd < 0) { fprintf(stderr, "brygga-panes: no control socket\n"); return 1; }
  dpy = wl_display_connect(NULL);
  if (!dpy) { fprintf(stderr, "brygga-panes: no Wayland display\n"); return 1; }
  load_config();
  ghostty_sys_set(GHOSTTY_SYS_OPT_DECODE_PNG, (const void *)decode_png);
  if (FT_Init_FreeType(&ft)) return 1;
  find_faces();
  xkb = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
  ghostty_key_encoder_new(NULL, &kenc); ghostty_key_event_new(NULL, &kev);
  ghostty_mouse_encoder_new(NULL, &menc); ghostty_mouse_event_new(NULL, &mev);
  ghostty_selection_gesture_event_new(NULL, &sev_press, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_PRESS);
  ghostty_selection_gesture_event_new(NULL, &sev_drag, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_DRAG);
  ghostty_selection_gesture_event_new(NULL, &sev_release, GHOSTTY_SELECTION_GESTURE_EVENT_TYPE_RELEASE);
  wake_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
  repeat_fd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
  registry = wl_display_get_registry(dpy);
  wl_registry_add_listener(registry, &reg_listener, NULL);
  wl_display_roundtrip(dpy);
  if (!compositor || !shm || !wm_base) { fprintf(stderr, "brygga-panes: the compositor lacks xdg-shell or shm\n"); return 1; }
  if (ddm && seat) { data_device = wl_data_device_manager_get_data_device(ddm, seat); wl_data_device_add_listener(data_device, &dd_listener, NULL); }
  wl_display_roundtrip(dpy);
  init_drm_dumb();
  say("serving: fractional-scale %s, viewporter %s, buffer %s\n",
      frac_mgr ? "yes" : "no", viewporter ? "yes" : "no",
      dmabuf_ready(is_opaque()) ? "dmabuf" : "shm");
  if (first_sock) open_win(first_sock, first_slot);
  for (;;) {
    while (wl_display_prepare_read(dpy) != 0) {
      wl_display_dispatch_pending(dpy);
      flush_wayland_batch();
    }
    if (wl_display_flush(dpy) < 0 && errno != EAGAIN) { wl_display_cancel_read(dpy); break; }
    struct pollfd pf[4] = { { wl_display_get_fd(dpy), POLLIN, 0 }, { wake_fd, POLLIN, 0 }, { lfd, POLLIN, 0 }, { repeat_fd, POLLIN, 0 } };
    if (poll(pf, 4, sync_wait()) < 0) { wl_display_cancel_read(dpy); if (errno == EINTR) continue; break; }
    if (pf[0].revents & POLLIN) { if (wl_display_read_events(dpy) < 0) break; }
    else wl_display_cancel_read(dpy);
    if (pf[0].revents & (POLLERR | POLLHUP)) break;
    if (wl_display_dispatch_pending(dpy) < 0) break;
    flush_wayland_batch();
    if (pf[1].revents & POLLIN) on_wake();
    sync_expire();
    if (lfd >= 0 && (pf[2].revents & POLLIN)) control_accept(&lfd);
    if (retired && !wins) break;
    if (pf[3].revents & POLLIN) {
      uint64_t n; if (read(repeat_fd, &n, 8) == 8 && repeat_key && repeat_win == kbd_focus && kbd_focus)
        for (uint64_t i = 0; i < n && i < 4; i++) key_event(kbd_focus, repeat_key, GHOSTTY_KEY_ACTION_REPEAT);
    }
  }
  // The display went away (the session ended), or a retired process closed
  // its last window: the panes stay in Rex.
  unlink_own_control();
  return 0;
}

int main(int argc, char **argv) {
  if (argc > 3 && !strcmp(argv[1], "--open")) {
    if (ask_open(argv[2], argv[3])) return 0;
    // None runs: become it, in the background, so the caller returns.
    pid_t pid = fork();
    if (pid < 0) return 1;
    if (pid > 0) {
      // Wait until it answers, so a second --open right after finds it.
      char path[512]; control_path(path, sizeof path);
      for (int i = 0; i < 60; i++) { int c = relay_connect(path); if (c >= 0) { close(c); return 0; } usleep(50000); }
      return 0;
    }
    setsid();
    int dn = open("/dev/null", O_RDWR); if (dn >= 0) { dup2(dn, 0); dup2(dn, 1); if (!getenv("BRYGGA_PANES_STDERR")) dup2(dn, 2); }
    return serve(argv[2], argv[3]);
  }
  if (argc > 1 && !strcmp(argv[1], "--serve")) return serve(argc > 3 ? argv[2] : NULL, argc > 3 ? argv[3] : NULL);
  fprintf(stderr, "usage: brygga-panes --open HUB-SOCKET SLOT | --serve [HUB-SOCKET SLOT]\n");
  return 2;
}
