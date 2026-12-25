pub const windows_max: usize = 1024;

pub const popups_max: usize = 64;

pub const subsurfaces_max: usize = 128;

pub const subsurfaces_draw_max: usize = 32;

pub const layers_max: usize = 32;

pub const idle_inhibitors_max: usize = 32;

pub const workspaces_max: usize = 10;

pub const outputs_max: usize = 4;

pub const layout_rects_max: usize = 256;

pub const barrier_slots_max: usize = 32;

pub const barrier_timeout_ms: i64 = 80;

pub const initial_configure_ms: i64 = 100;

pub const bindings_max: usize = 512;

pub const active_holds_max: usize = 8;

pub const leader_nodes_max: usize = 256;

pub const leader_depth_max: usize = 8;

pub const app_routes_max: usize = 64;

pub const ui_quads_max: usize = 2048;

pub const ui_glyphs_max: usize = 16384;

pub const ui_nodes_max: usize = 1024;

pub const own_damage_max: usize = 8;

pub const glass_live_max: usize = 8;

pub const atlas_width: u32 = 2048;
pub const atlas_height: u32 = 2048;

pub const glyph_cache_max: usize = 8192;

pub const sgtg2_surfaces_max: usize = 64;
pub const sgtg2_images_max: usize = 256;
pub const sgtg2_image_bytes_max: usize = 320 * 1024 * 1024;

pub const ipc_clients_max: usize = 32;

pub const ipc_listen_backlog: u31 = 64;

pub const ipc_evict_idle_ms: i64 = 100;

pub const ipc_reply_out_bytes_max: usize = 64 * 1024 * 1024;

pub const ipc_read_pause_bytes: usize = 1024 * 1024;

pub const ipc_subscriber_out_bytes_max: usize = 256 * 1024;

pub const ipc_out_keep_bytes: usize = 64 * 1024;

pub const ipc_events_max: usize = 128;

pub const event_queue_initial: usize = 256;
pub const event_queue_max: usize = 16384;

pub const step_events_max: usize = 256;

pub const clipboard_bytes_max: usize = 1024 * 1024;

pub const m1_phys_width: i32 = 2560;
pub const m1_phys_height: i32 = 1600;
pub const m1_scale: f32 = 1.6;
pub const m1_scale_num: u32 = 8;
pub const m1_scale_den: u32 = 5;
pub const m1_logical_width: i32 = 1600;
pub const m1_logical_height: i32 = 1000;

pub const annotations_max: usize = 64;

pub const annotation_label_bytes_max: usize = 128;

pub const cursor_hide_ms: i64 = 2000;

pub const perf_ring_max: usize = 256;
