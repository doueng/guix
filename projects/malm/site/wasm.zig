//! The wasm32 face of builder.malm: each export is a builder or snapshot
//! function, with State as its u8 rank and a cstr as a pointer to its
//! NUL-terminated bytes in memory. The script in page.html calls these alone.
const b = @import("builder_malm.zig");
const snap = @import("snapshot_malm.zig");

fn state(r: u8) b.State {
    return b.state_of(r);
}

export fn projects() u32 {
    return snap.PROJECTS;
}
export fn modules() u32 {
    return snap.MODULES;
}
export fn taken_at() [*:0]const u8 {
    return snap.taken_at().ptr;
}
export fn malm_commit() [*:0]const u8 {
    return snap.malm_commit().ptr;
}
export fn project_name(p: u32) [*:0]const u8 {
    return snap.project_name(p).ptr;
}
export fn project_state(p: u32) u8 {
    return b.rank(b.project_state(p));
}
export fn project_modules(p: u32) u32 {
    return b.project_modules(p);
}
export fn project_fresh(p: u32) u32 {
    return b.project_fresh(p);
}
export fn module_project(m: u32) u32 {
    return snap.module_project(m);
}
export fn module_path(m: u32) [*:0]const u8 {
    return snap.module_path(m).ptr;
}
export fn module_note(m: u32) [*:0]const u8 {
    return snap.module_note(m).ptr;
}
export fn module_state(m: u32) u8 {
    return b.rank(b.module_state(m));
}
export fn builder_state() u8 {
    return b.rank(b.builder_state());
}
export fn count_in(r: u8) u32 {
    return b.count_in(state(r));
}
export fn label(r: u8) [*:0]const u8 {
    return b.label(state(r)).ptr;
}
export fn meaning(r: u8) [*:0]const u8 {
    return b.meaning(state(r)).ptr;
}
export fn headline(r: u8) [*:0]const u8 {
    return b.headline(state(r)).ptr;
}
