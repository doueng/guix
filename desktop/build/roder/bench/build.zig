const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.graph.host;
    const virke = b.dependency("virke", .{ .target = target, .optimize = .ReleaseSafe });
    const remap = b.addWriteFiles();
    _ = remap.addCopyFile(b.path("../../../configs/keybindings/remap.edn"), "remap.edn");
    const remap_zig = remap.add("remap.zig", "pub const src = @embedFile(\"remap.edn\");\n");
    const limits_malm = b.createModule(.{ .root_source_file = b.path("../src/limits/limits_malm.zig") });
    const roder_engine_malm = b.createModule(.{ .root_source_file = b.path("../src/roder_engine_malm.zig") });
    roder_engine_malm.addImport("limits/limits_malm.zig", limits_malm);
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
                .imports = &.{
                    .{ .name = "limits_malm", .module = limits_malm },
                    .{ .name = "roder_engine_malm", .module = roder_engine_malm },
                },
            }) },
            .{ .name = "remap", .module = b.createModule(.{ .root_source_file = remap_zig }) },
        },
    });
}
