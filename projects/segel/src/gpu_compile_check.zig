//! Compile-only verification anchor for `-Dnative_gpu=true`.
//!
//! Unit tests and `segel_soft` build with `native_gpu = false`, which skips
//! Zig's lazy semantic analysis of `RealGpu`, `GlApi`, `EglApi`, `GbmApi`,
//! and `if (egl.enabled)` branches. Compiling this root as a static library
//! with `native_gpu = true` type-checks and lowers every GPU code path in
//! fast Bazel/Zig tests without requiring Mesa/EGL at link time.

const std = @import("std");
const egl = @import("native/egl_gles.zig");
const compositor = @import("hal/native_compositor.zig");
const adapter = @import("hal/native_adapter.zig");
const drm_dcp = @import("native/drm_dcp.zig");
const drm_probe = @import("native/drm_probe.zig");
const native_main = @import("native_main.zig");

fn refDecls(comptime T: type) void {
    inline for (comptime std.meta.declarations(T)) |name| {
        const val = @field(T, name);
        if (@TypeOf(val) == type) {
            if (@typeInfo(val) == .@"struct") {
                inline for (comptime std.meta.declarations(val)) |sub| {
                    _ = &@field(val, sub);
                }
            }
        } else {
            _ = &@field(T, name);
        }
    }
}

comptime {
    if (!egl.enabled) @compileError("gpu_compile_check must be built with native_gpu = true");
    refDecls(egl);
    refDecls(egl.Gpu);
    refDecls(egl.gl);
    refDecls(compositor);
    refDecls(adapter);
    refDecls(drm_dcp);
    refDecls(drm_probe);
    refDecls(native_main);
}

export fn segel_gpu_compile_check_anchor() void {
    _ = &egl.Gpu.init;
    _ = &egl.Gpu.deinit;
    _ = &egl.Gpu.draw;
    _ = &egl.Gpu.drawCached;
    _ = &egl.Gpu.blitDownscale;
    _ = &egl.Gpu.blitGamut;
    _ = &compositor.OutputRenderer.init;
    _ = &compositor.OutputRenderer.render;
    _ = &compositor.NativeCompositor.initHeadless;
    _ = &compositor.NativeCompositor.initDrm;
    _ = &adapter.Compositor.init;
}
