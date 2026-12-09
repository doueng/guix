//! roder's microbenchmarks (main.zig), a package of their own so roder's
//! build and its Guix package need no dependency: virke's benchSteps give
//!
//!   zig build bench [-- --long --save-baseline]   zig build perf
//!   zig build check-allocations                   zig build profile
//!
//! run from this directory; baseline.json is the gate's baseline.
const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.graph.host;
    const virke = b.dependency("virke", .{ .target = target, .optimize = .ReleaseSafe });
    const remap = b.addWriteFiles();
    _ = remap.addCopyFile(b.path("../../../configs/keybindings/remap.edn"), "remap.edn");
    const remap_zig = remap.add("remap.zig", "pub const src = @embedFile(\"remap.edn\");\n");
    @import("virke").benchSteps(b, virke, .{
        .project = "roder",
        .root_source_file = b.path("main.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .baseline = "baseline.json",
        .imports = &.{
            .{ .name = "roder", .module = b.createModule(.{
                .root_source_file = b.path("../src/bench_api.zig"),
                .target = target,
                .optimize = .ReleaseSafe,
                .strip = false,
                .omit_frame_pointer = false,
            }) },
            .{ .name = "remap", .module = b.createModule(.{ .root_source_file = remap_zig }) },
        },
    });
}
