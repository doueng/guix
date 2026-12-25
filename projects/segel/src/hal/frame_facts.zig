const std = @import("std");

pub const sample_period_us: i64 = 1_000_000;

pub const Sample = struct { draw_us: u32, miss: bool };

pub fn budgetUs(vrefresh: u32) u32 {
    return 1_000_000 / (if (vrefresh > 0) vrefresh else 60);
}

pub const FrameSampler = struct {
    last_us: i64 = 0,
    reported_any: bool = false,

    pub fn observe(self: *FrameSampler, now_us: i64, draw_us: u32, budget_us: u32) ?Sample {
        const miss = draw_us > budget_us;
        const due = !self.reported_any or now_us - self.last_us >= sample_period_us;
        if (!miss and !due) return null;
        self.last_us = now_us;
        self.reported_any = true;
        return .{ .draw_us = draw_us, .miss = miss };
    }
};

pub const PresentClock = struct {
    pending_ns: ?u64 = null,
    inflight_ns: ?u64 = null,

    pub fn damaged(self: *PresentClock, now_ns: u64) void {
        if (self.pending_ns == null) self.pending_ns = now_ns;
    }

    pub fn committed(self: *PresentClock) void {
        self.inflight_ns = self.pending_ns;
        self.pending_ns = null;
    }

    pub fn presented(self: *PresentClock, now_ns: u64) ?u32 {
        const t = self.inflight_ns orelse return null;
        self.inflight_ns = null;
        return @intCast(@min((now_ns -| t) / 1000, std.math.maxInt(u32)));
    }
};
