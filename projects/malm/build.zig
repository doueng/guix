const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.standardOptimizeOption(.{});

    const malm_rt = b.addModule("malm_rt", .{
        .root_source_file = b.path("lib/malm_rt.zig"),
        .target = target,
        .optimize = optimize,
    });

    const alg_modules = [_][]const u8{
        "search",
        "prefix_index",
        "ring_grid",
        "dirty_clip",
        "fuzzy_core",
        "containers",
        "fenwick",
        "diff_core",
        "syntax_core",
    };
    for (alg_modules) |name| {
        _ = b.addModule(b.fmt("malm_{s}", .{name}), .{
            .root_source_file = b.path(b.fmt("lib/alg/{s}_malm.zig", .{name})),
            .target = target,
            .optimize = optimize,
            .imports = &.{.{ .name = "malm_rt", .module = malm_rt }},
        });
    }

    const ds_modules = [_][]const u8{
        "static_int_map",
        "byte_ring",
        "diff_screen",
        "neon_q8",
        "soa_tree",
        "radix_sort",
        "lru",
        "fuzzy",
        "simd_ascii",
    };
    for (ds_modules) |name| {
        _ = b.addModule(b.fmt("malm_{s}", .{name}), .{
            .root_source_file = b.path(b.fmt("lib/ds/{s}.zig", .{name})),
            .target = target,
            .optimize = optimize,
        });
    }
}
