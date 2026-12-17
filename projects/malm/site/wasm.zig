//! The wasm32 face of builder.malm: each export is a builder function, with
//! Level and Project as their u8 ranks and a cstr as a pointer to its
//! NUL-terminated bytes in memory. The script in page.html calls these alone:
//! it writes level ranks into `ranks` (ranks_ptr) and asks for their worst.
const b = @import("builder_malm.zig");

var ranks: [64]u8 = undefined;

fn level(r: u8) b.Level {
    return b.level_of(r);
}

export fn ranks_ptr() [*]u8 {
    return &ranks;
}
export fn worst(n: u32) u8 {
    return b.rank(b.worst(ranks[0..@min(n, ranks.len)]));
}
export fn daemon_level(up: bool) u8 {
    return b.rank(b.daemon_level(up));
}
export fn disk_level(free_mb: u32) u8 {
    return b.rank(b.disk_level(free_mb));
}
export fn builds_level(running: u32) u8 {
    return b.rank(b.builds_level(running));
}
export fn load_level(load_centi: u32, cores: u32) u8 {
    return b.rank(b.load_level(load_centi, cores));
}
export fn prebuild_level(code: u8) u8 {
    return b.rank(b.prebuild_level(code));
}
export fn prebuild_label(code: u8) [*:0]const u8 {
    return b.prebuild_label(code).ptr;
}
export fn project_state(has_log: bool, log_age_s: u32, prebuild: u8, named: bool) u8 {
    return @intFromEnum(b.project_state(has_log, log_age_s, prebuild, named));
}
export fn project_rank(p: u8) u8 {
    return b.project_rank(@enumFromInt(p));
}
export fn project_label(p: u8) [*:0]const u8 {
    return b.project_label(@enumFromInt(p)).ptr;
}
export fn project_meaning(p: u8) [*:0]const u8 {
    return b.project_meaning(@enumFromInt(p)).ptr;
}
export fn label(r: u8) [*:0]const u8 {
    return b.label(level(r)).ptr;
}
export fn headline(r: u8) [*:0]const u8 {
    return b.headline(level(r)).ptr;
}
