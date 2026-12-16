#define OBS_LAT_WINDOW_MS 200L
#include "../../csrc/obs-latency.h"

int main(void) {
  double ms[] = {10.0, 20.0, 30.0, 40.0, 5000.0};
  for (int i = 0; i < 5; i++) obs_lat_add(ms[i]);
  usleep(250000);
  obs_lat_add(50.0);
  obs_lat_add(60.0);
  return 0;
}
