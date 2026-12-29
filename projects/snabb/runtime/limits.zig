pub const heap_bytes_max: usize = 4 << 30;

pub const code_bytes_max: usize = 1 << 30;

pub const heap_bytes_min: usize = 160 << 20;
pub const heap_block_bytes: usize = 32 << 10;
pub const mark_stack_bytes_per_slot: usize = 64;
pub const code_bytes_min: usize = 32 << 20;
pub const eval_stack_bytes_min: usize = 16 << 20;
pub const fiber_stack_bytes_min: usize = 4 << 20;
pub const stack_guard_bytes: usize = 1 << 20;
pub const as_overhead_bytes: usize = 48 << 20;
pub const as_fiber_share: usize = 3;
pub const as_fiber_stack_part: usize = 512;
pub const cgroup_depth_max: u32 = 64;

pub const call_depth_max: u32 = 20_000;

pub const eval_stack_bytes: usize = 1 << 30;

pub const gc_budget_bytes_min: usize = 32 << 20;

pub const idle_gc_wait_ms: i32 = 100;
pub const idle_gc_bytes_min: usize = 8 << 20;

pub const gc_stack_margin_slots: u32 = 64;

pub const gc_segments_max: u32 = 16;

pub const retired_mappings_max: usize = 4096;

pub const fibers_max: usize = 256;
pub const fiber_slice_ms: i64 = 10;
pub const ffi_callbacks_max: usize = 64;
pub const ffi_waitpid_poll_ms: i64 = 20;
pub const ffi_stack_args_max: usize = 4;
pub const monitors_max: usize = 1024;
pub const fiber_stack_bytes: usize = 256 << 20;

pub const value_stack_slots: u32 = 1 << 20;

pub const binding_stack_max: u32 = 4096;

pub const reader_depth_max: u32 = 1024;
pub const procs_max: u32 = 256;
pub const pumps_max: usize = 3 * procs_max;
pub const pump_wait_ms: i64 = 60_000;
pub const watch_fds_max: usize = 256;
pub const uring_sq_entries: u16 = 256;
pub const uring_cq_entries: u32 = 1024;
/// Failures in a row, a millisecond apart, before a refused wait is an error.
pub const uring_refusals_max: u32 = 1000;
pub const capture_bytes_max: usize = 1 << 30;
pub const proc_args_max: usize = 1 << 16;
pub const classpath_added_bytes_max: usize = 16 << 10;
pub const reader_cond_pairs_max: u32 = 256;

pub const printer_depth_max: u32 = 4096;

pub const macroexpand_steps_max: u32 = 10_000;

pub const intern_slots: u32 = 1 << 17;

pub const frame_locals_max: u32 = 4096;

pub const call_args_max: u32 = 1 << 16;

pub const method_args_max: u32 = 64;

pub const regex_jit_stack_bytes: usize = 1 << 20;

pub const regex_match_steps_max: u32 = 10_000_000;

pub const regex_groups_max: u32 = 255;

pub const regex_interned_max: u32 = 65_536;

pub const regex_split_inline: u32 = 256;

pub const update_in_depth_max: u32 = 256;

pub const fs_walk_depth_max: u32 = 4096;

pub const recur_args_max: u32 = 64;

pub const host_args_max: u32 = 255;
pub const host_args_inline: u32 = 16;

pub const host_classes_max: u32 = 1024;

pub const array_len_max: usize = 1 << 28;

pub const array_dims_max: usize = 8;

pub const http_headers_max: u32 = 256;

pub const http_body_max: usize = 256 << 20;
