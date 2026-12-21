//! roder's engine: roder_engine.malm's transitions over a compiled remap.edn.
//! Every key, tap-hold, layer, unmod and macro step runs in the Malm code
//! (roder_engine_malm.zig, emitted by `malm emit-module`), the same code
//! RoderMachine checks; this file only binds it to a Config and names the
//! state the daemon, `roder sim` and the tests read.
const std = @import("std");
const config = @import("config.zig");
const malm = @import("roder_engine_malm.zig");
const lim = @import("limits/limits_malm.zig");
const Config = config.Config;

pub const Out = malm.Out;
pub const max_stack = lim.nstack;
pub const max_delayed = lim.ndelayed;
pub const max_out = lim.nout;

pub const Engine = struct {
    cfg: *const Config,
    m: malm.Engine,

    pub fn init(cfg: *const Config) Engine {
        return .{ .cfg = cfg, .m = malm.engine_init() };
    }

    pub fn feed(e: *Engine, code: u16, down: bool, t: u64) void {
        malm.feed(&e.m, &e.cfg.t, code, down, t);
    }

    pub fn tick(e: *Engine, t: u64) void {
        malm.advance(&e.m, &e.cfg.t, t);
    }

    pub fn touch(e: *Engine, t: u64) void {
        malm.touch(&e.m, &e.cfg.t, t);
    }

    pub fn focus(e: *Engine, app: u8) void {
        malm.focus(&e.m, &e.cfg.t, app);
    }

    pub fn releaseAll(e: *Engine) void {
        malm.release_all(&e.m);
    }

    /// The events since the last drain; valid until the next feed.
    pub fn drain(e: *Engine) []const Out {
        const o = e.m.out[0..e.m.out_len];
        malm.clear_out(&e.m);
        return o;
    }

    pub fn idle(e: *const Engine) bool {
        return malm.idle(&e.m);
    }

    pub fn deadline(e: *const Engine) ?u64 {
        return malm.deadline(&e.m);
    }

    pub fn isDown(e: *const Engine, code: u16) bool {
        return code < max_key and e.m.phys[code];
    }

    pub fn physCount(e: *const Engine) u16 {
        return e.m.phys_n;
    }

    /// True once after the escape chord, which already released every key.
    pub fn takeEscaped(e: *Engine) bool {
        const was = e.m.escaped;
        e.m.escaped = false;
        return was;
    }

    /// After an ungrab the keys still down release to the system, not here.
    pub fn forgetPhys(e: *Engine) void {
        malm.forget_phys(&e.m);
    }

    pub fn topLayer(e: *const Engine) ?u8 {
        return if (e.m.stack_len > 0) e.m.stack[e.m.stack_len - 1].layer else null;
    }
};

const max_key = config.max_key;
