// Key latency as obs spans. This keeps a minute of key-to-frame times (a key sent to the hub until the frame showing the
// pane's answer is committed) and appends one span per minute of typing to
// obs's spans file, in desktop/lib/obs/span.clj's format, with the count and
// quantiles. Typing costs a store into an array; nothing is written per key.
#ifndef OBS_LATENCY_H
#define OBS_LATENCY_H
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define OBS_LAT_MAX 2048
#define OBS_LAT_STALE_MS 1000.0   // a key with no frame within a second is dropped
#ifndef OBS_LAT_WINDOW_MS
#define OBS_LAT_WINDOW_MS 60000L
#endif

static double obs_lat_ms[OBS_LAT_MAX];
static int obs_lat_n;
static long obs_lat_start_wall;  // epoch ms the window began
static long obs_lat_start_mono;  // monotonic ms the window began
static const char *obs_lat_name = "ghostty-rex.key-to-frame";

static long obs_wall_ms(void) { struct timespec t; clock_gettime(CLOCK_REALTIME, &t); return t.tv_sec * 1000L + t.tv_nsec / 1000000L; }
static long obs_mono_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000L + t.tv_nsec / 1000000L; }

// The spans file: $OBS_DIR, else $XDG_STATE_HOME/obs, else ~/.local/state/obs.
static int obs_spans_path(char *buf, size_t n) {
  const char *d = getenv("OBS_DIR"), *x = getenv("XDG_STATE_HOME"), *h = getenv("HOME");
  char dir[1024];
  if (d && *d) snprintf(dir, sizeof dir, "%s", d);
  else if (x && *x) snprintf(dir, sizeof dir, "%s/obs", x);
  else if (h && *h) snprintf(dir, sizeof dir, "%s/.local/state/obs", h);
  else return -1;
  // mkdir -p of the last two levels is enough under a real home.
  char parent[1024]; snprintf(parent, sizeof parent, "%s", dir);
  char *slash = strrchr(parent, '/'); if (slash) { *slash = 0; mkdir(parent, 0755); }
  if (mkdir(dir, 0755) < 0 && errno != EEXIST) return -1;
  snprintf(buf, n, "%s/spans.jsonl", dir);
  return 0;
}

static int obs_cmp(const void *a, const void *b) { double x = *(const double *)a, y = *(const double *)b; return x < y ? -1 : x > y; }

static double obs_round1(double v) { return (double)(long)(v * 10.0 + 0.5) / 10.0; }

// Write the window as one span, when it saw any key, and start the next.
static void obs_lat_flush(void) {
  long now_wall = obs_wall_ms(), now_mono = obs_mono_ms();
  if (obs_lat_n > 0 && obs_lat_start_wall > 0) {
    qsort(obs_lat_ms, (size_t)obs_lat_n, sizeof(double), obs_cmp);
    int n = obs_lat_n;
    double p50 = obs_lat_ms[(int)(0.5 * n) < n ? (int)(0.5 * n) : n - 1];
    double p90 = obs_lat_ms[(int)(0.9 * n) < n ? (int)(0.9 * n) : n - 1];
    double max = obs_lat_ms[n - 1];
    char path[1100];
    if (obs_spans_path(path, sizeof path) == 0) {
      struct stat st;
      if (stat(path, &st) == 0 && st.st_size > 5L * 1024 * 1024) {  // span.clj's rotation
        char old[1110]; snprintf(old, sizeof old, "%s.1", path); rename(path, old);
      }
      FILE *f = fopen(path, "a");
      if (f) {
        time_t s = (time_t)(obs_lat_start_wall / 1000); struct tm tm; gmtime_r(&s, &tm);
        char iso[32]; strftime(iso, sizeof iso, "%Y-%m-%dT%H:%M:%S", &tm);
        fprintf(f, "{\"traceId\":\"%08lx%08lx\",\"spanId\":\"%08lx%08lx\",\"name\":\"%s\",\"start\":\"%s.%03ldZ\","
                   "\"ms\":%ld,\"status\":\"ok\",\"attributes\":{\"count\":%d,\"p50-ms\":%.1f,\"p90-ms\":%.1f,\"max-ms\":%.1f}}\n",
                (unsigned long)random(), (unsigned long)random(), (unsigned long)random(), (unsigned long)random(),
                obs_lat_name, iso, obs_lat_start_wall % 1000, now_mono - obs_lat_start_mono, n,
                obs_round1(p50), obs_round1(p90), obs_round1(max));
        fclose(f);
      }
    }
  }
  obs_lat_n = 0;
  obs_lat_start_wall = now_wall;
  obs_lat_start_mono = now_mono;
}

// One key's latency in ms; flushes when the window is a minute old.
static void obs_lat_add(double ms) {
  if (obs_lat_start_wall == 0) {
    srandom((unsigned)(obs_wall_ms() ^ getpid()));
    obs_lat_start_wall = obs_wall_ms(); obs_lat_start_mono = obs_mono_ms();
    atexit(obs_lat_flush);  // the last minute too
  }
  if (ms >= 0 && ms < OBS_LAT_STALE_MS && obs_lat_n < OBS_LAT_MAX) obs_lat_ms[obs_lat_n++] = ms;
  if (obs_mono_ms() - obs_lat_start_mono >= OBS_LAT_WINDOW_MS) obs_lat_flush();
}

#endif
