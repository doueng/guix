const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });

    const malm_imports: []const std.Build.Module.Import = &.{
        .{ .name = "cap_policy_malm", .module = b.createModule(.{ .root_source_file = b.path("src/cap_policy_malm.zig") }) },
        .{ .name = "sao_session_malm", .module = b.createModule(.{ .root_source_file = b.path("src/sao_session_malm.zig") }) },
    };

    const bins = [_]struct { name: []const u8, root: []const u8 }{
        .{ .name = "biogate", .root = "src/main.zig" },
        .{ .name = "cap-execd", .root = "src/cap_execd.zig" },
        .{ .name = "bio-ssh-agent", .root = "src/bio_ssh_agent.zig" },
    };

    const test_step = b.step("test", "Run biogate, cap-execd, and bio-ssh-agent unit tests");
    for (bins) |spec| {
        const exe = b.addExecutable(.{
            .name = spec.name,
            .root_module = b.createModule(.{
                .root_source_file = b.path(spec.root),
                .target = target,
                .optimize = optimize,
                .strip = optimize != .debug,
                .imports = malm_imports,
            }),
        });
        b.installArtifact(exe);

        const tests = b.addTest(.{
            .root_module = b.createModule(.{
                .root_source_file = b.path(spec.root),
                .target = b.graph.host,
                .optimize = .debug,
                .imports = malm_imports,
            }),
        });
        test_step.dependOn(&b.addRunArtifact(tests).step);
    }
}
