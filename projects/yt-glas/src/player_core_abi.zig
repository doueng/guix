const core = @import("playback_core_malm");

// C-ABI bridge exposing the Z3-verified Malm playback core directly to yt-glas-player
// so the native C player executes the exact proved state/clock/sync contracts.
pub const YtGlasPlaybackState = extern struct {
    paused: bool,
    fullscreen: bool,
    muted: bool,
    volume_pct: u8,
    speed_pct: u16,
    pos_ms: u64,
    duration_ms: u64,
};

pub const YtGlasSyncClock = extern struct {
    anchor_wall_us: i64,
    anchor_media_us: i64,
    speed_pct: u16,
};

fn toMalmState(s: YtGlasPlaybackState) core.PlaybackState {
    return .{
        .paused = s.paused,
        .fullscreen = s.fullscreen,
        .muted = s.muted,
        .volume_pct = s.volume_pct,
        .speed_pct = s.speed_pct,
        .pos_ms = s.pos_ms,
        .duration_ms = s.duration_ms,
    };
}

fn fromMalmState(s: core.PlaybackState) YtGlasPlaybackState {
    return .{
        .paused = s.paused,
        .fullscreen = s.fullscreen,
        .muted = s.muted,
        .volume_pct = s.volume_pct,
        .speed_pct = s.speed_pct,
        .pos_ms = s.pos_ms,
        .duration_ms = s.duration_ms,
    };
}

fn toMalmClock(c: YtGlasSyncClock) core.SyncClock {
    return .{
        .anchor_wall_us = c.anchor_wall_us,
        .anchor_media_us = c.anchor_media_us,
        .speed_pct = c.speed_pct,
    };
}

fn fromMalmClock(c: core.SyncClock) YtGlasSyncClock {
    return .{
        .anchor_wall_us = c.anchor_wall_us,
        .anchor_media_us = c.anchor_media_us,
        .speed_pct = c.speed_pct,
    };
}

export fn yt_glas_avd_hw_eligible(codec: u8, width: u32, height: u32) bool {
    return core.avd_hw_eligible(codec, width, height);
}

export fn yt_glas_state_init(duration_ms: u64, start_fullscreen: bool) YtGlasPlaybackState {
    return fromMalmState(core.state_init(duration_ms, start_fullscreen));
}

export fn yt_glas_state_toggle_pause(s: YtGlasPlaybackState) YtGlasPlaybackState {
    return fromMalmState(core.state_toggle_pause(toMalmState(s)));
}

export fn yt_glas_state_toggle_fullscreen(s: YtGlasPlaybackState) YtGlasPlaybackState {
    return fromMalmState(core.state_toggle_fullscreen(toMalmState(s)));
}

export fn yt_glas_state_toggle_mute(s: YtGlasPlaybackState) YtGlasPlaybackState {
    return fromMalmState(core.state_toggle_mute(toMalmState(s)));
}

export fn yt_glas_state_seek_delta(s: YtGlasPlaybackState, forward: bool, delta_ms: u64) YtGlasPlaybackState {
    return fromMalmState(core.state_seek_delta(toMalmState(s), forward, delta_ms));
}

export fn yt_glas_state_step_speed(s: YtGlasPlaybackState, faster: bool) YtGlasPlaybackState {
    return fromMalmState(core.state_step_speed(toMalmState(s), faster));
}

export fn yt_glas_state_step_volume(s: YtGlasPlaybackState, louder: bool) YtGlasPlaybackState {
    return fromMalmState(core.state_step_volume(toMalmState(s), louder));
}

export fn yt_glas_clock_init(wall_us: i64, media_us: i64, speed_pct: u16) YtGlasSyncClock {
    return fromMalmClock(core.clock_init(wall_us, media_us, speed_pct));
}

export fn yt_glas_clock_media_us(c: YtGlasSyncClock, now_us: i64) i64 {
    return core.clock_media_us(toMalmClock(c), now_us);
}

export fn yt_glas_clock_set_speed(c: YtGlasSyncClock, now_us: i64, new_speed_pct: u16) YtGlasSyncClock {
    return fromMalmClock(core.clock_set_speed(toMalmClock(c), now_us, new_speed_pct));
}

export fn yt_glas_audio_pump_needed(avail_frames: u32, cap_frames: u32, target_fill: u32, min_free: u32) bool {
    return core.audio_pump_needed(avail_frames, cap_frames, target_fill, min_free);
}

export fn yt_glas_av_sync_action(drift_us: i64, consecutive_drops: u8) u8 {
    return core.av_sync_action(drift_us, consecutive_drops);
}
