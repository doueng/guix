#ifndef YT_GLAS_CORE_H
#define YT_GLAS_CORE_H

#include <stdbool.h>
#include <stdint.h>

enum {
    YT_CODEC_UNKNOWN = 0,
    YT_CODEC_AV1 = 1,
    YT_CODEC_H264 = 2,
    YT_CODEC_VP9 = 3,
    YT_CODEC_HEVC = 4,
};

enum {
    YT_SYNC_PRESENT = 0,
    YT_SYNC_HOLD = 1,
    YT_SYNC_DROP = 2,
};

typedef struct {
    bool paused;
    bool fullscreen;
    bool muted;
    uint8_t volume_pct;
    uint16_t speed_pct;
    uint64_t pos_ms;
    uint64_t duration_ms;
} YtGlasPlaybackState;

typedef struct {
    int64_t anchor_wall_us;
    int64_t anchor_media_us;
    uint16_t speed_pct;
} YtGlasSyncClock;

bool yt_glas_avd_hw_eligible(uint8_t codec, uint32_t width, uint32_t height);
YtGlasPlaybackState yt_glas_state_init(uint64_t duration_ms, bool start_fullscreen);
YtGlasPlaybackState yt_glas_state_toggle_pause(YtGlasPlaybackState s);
YtGlasPlaybackState yt_glas_state_toggle_fullscreen(YtGlasPlaybackState s);
YtGlasPlaybackState yt_glas_state_toggle_mute(YtGlasPlaybackState s);
YtGlasPlaybackState yt_glas_state_seek_delta(YtGlasPlaybackState s, bool forward, uint64_t delta_ms);
YtGlasPlaybackState yt_glas_state_step_speed(YtGlasPlaybackState s, bool faster);
YtGlasPlaybackState yt_glas_state_step_volume(YtGlasPlaybackState s, bool louder);
YtGlasSyncClock yt_glas_clock_init(int64_t wall_us, int64_t media_us, uint16_t speed_pct);
int64_t yt_glas_clock_media_us(YtGlasSyncClock c, int64_t now_us);
YtGlasSyncClock yt_glas_clock_set_speed(YtGlasSyncClock c, int64_t now_us, uint16_t new_speed_pct);
bool yt_glas_audio_pump_needed(uint32_t avail_frames, uint32_t cap_frames, uint32_t target_fill, uint32_t min_free);
uint8_t yt_glas_av_sync_action(int64_t drift_us, uint8_t consecutive_drops);

#endif
