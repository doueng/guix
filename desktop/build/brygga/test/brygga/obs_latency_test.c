// csrc/obs-latency.h on its own: keys added over a (shortened) window come
// out as one obs span line. Built and run by test/brygga/obs_latency_test.clj.
#define OBS_LAT_WINDOW_MS 200L
#include "../../csrc/obs-latency.h"

int main(void) {
  double ms[] = {10.0, 20.0, 30.0, 40.0, 5000.0 /* stale, dropped */};
  for (int i = 0; i < 5; i++) obs_lat_add(ms[i]);
  usleep(250000);
  obs_lat_add(50.0);  // past the window: joins it, which then flushes
  obs_lat_add(60.0);  // the next window's first
  return 0;           // atexit flushes it
}
