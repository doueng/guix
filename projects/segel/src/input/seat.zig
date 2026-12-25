const std = @import("std");

pub const Level = enum(u8) {
    none,
    window,
    on_demand,
    exclusive,
    popup,
    overlay,
    sao,
    lock,
};

pub const Source = enum(u8) {
    evdev,
    roder,
    virtual,
};

pub const Route = enum(u8) {
    drop,
    focus,
    sao,
    router,
};

pub const Transition = struct {
    release: bool = false,
    leave: u64 = 0,
    enter: u64 = 0,
};

pub const Seat = struct {
    locked: bool = false,
    sao: bool = false,
    overlay: bool = false,
    lock_surface: u64 = 0,
    popup: u64 = 0,
    exclusive: u64 = 0,
    on_demand: u64 = 0,
    window: u64 = 0,
    focus: u64 = 0,

    pub const Batch = struct {
        seat: *Seat,
        was_blocking: bool,

        pub fn setLocked(b: *Batch, on: bool) void {
            b.seat.locked = on;
        }

        pub fn setSao(b: *Batch, on: bool) void {
            b.seat.sao = on;
        }

        pub fn setOverlay(b: *Batch, on: bool) void {
            b.seat.overlay = on;
        }

        pub fn setClaim(b: *Batch, level: Level, surface: u64) void {
            b.seat.assignClaim(level, surface);
        }

        pub fn clearSurface(b: *Batch, surface: u64) void {
            b.seat.clearClaim(surface);
        }

        pub fn commit(b: *Batch) Transition {
            return b.seat.refocus(b.was_blocking);
        }
    };

    pub fn beginBatch(self: *Seat) Batch {
        return .{ .seat = self, .was_blocking = self.isBlocking() };
    }

    pub fn isBlocking(self: Seat) bool {
        return self.locked or self.sao;
    }

    pub fn top(self: Seat) Level {
        if (self.locked) return .lock;
        if (self.sao) return .sao;
        if (self.overlay) return .overlay;
        if (self.popup != 0) return .popup;
        if (self.exclusive != 0) return .exclusive;
        if (self.on_demand != 0) return .on_demand;
        if (self.window != 0) return .window;
        return .none;
    }

    pub fn target(self: Seat) u64 {
        if (self.locked) return self.lock_surface;
        if (self.sao) return 0;
        if (self.popup != 0) return self.popup;
        if (self.exclusive != 0) return self.exclusive;
        if (self.on_demand != 0) return self.on_demand;
        return self.window;
    }

    pub fn route(self: Seat, source: Source) Route {
        if (self.locked) return if (source == .virtual) .drop else .focus;
        if (self.sao) return if (source == .evdev) .sao else .drop;
        if (source == .virtual and !self.overlay) return .focus;
        return .router;
    }

    pub fn setLocked(self: *Seat, on: bool) Transition {
        var b = self.beginBatch();
        b.setLocked(on);
        return b.commit();
    }

    pub fn setSao(self: *Seat, on: bool) Transition {
        var b = self.beginBatch();
        b.setSao(on);
        return b.commit();
    }

    pub fn setOverlay(self: *Seat, on: bool) Transition {
        var b = self.beginBatch();
        b.setOverlay(on);
        return b.commit();
    }

    pub fn claim(self: *Seat, level: Level, surface: u64) Transition {
        var b = self.beginBatch();
        b.setClaim(level, surface);
        return b.commit();
    }

    pub fn syncClaims(self: *Seat, exclusive: u64, on_demand: u64, window: u64) Transition {
        var b = self.beginBatch();
        b.setClaim(.exclusive, exclusive);
        b.setClaim(.on_demand, on_demand);
        b.setClaim(.window, window);
        return b.commit();
    }

    pub fn forget(self: *Seat, surface: u64) Transition {
        var b = self.beginBatch();
        b.clearSurface(surface);
        return b.commit();
    }

    fn assignClaim(self: *Seat, level: Level, surface: u64) void {
        switch (level) {
            .lock => self.lock_surface = surface,
            .popup => self.popup = surface,
            .exclusive => self.exclusive = surface,
            .on_demand => self.on_demand = surface,
            .window => self.window = surface,
            .none, .overlay, .sao => {},
        }
    }

    fn clearClaim(self: *Seat, surface: u64) void {
        if (surface == 0) return;
        if (self.lock_surface == surface) self.lock_surface = 0;
        if (self.popup == surface) self.popup = 0;
        if (self.exclusive == surface) self.exclusive = 0;
        if (self.on_demand == surface) self.on_demand = 0;
        if (self.window == surface) self.window = 0;
    }

    fn refocus(self: *Seat, was_blocking: bool) Transition {
        const from = self.focus;
        const to = self.target();
        self.focus = to;
        const release = !was_blocking and self.isBlocking();
        if (from == to) return .{ .release = release, .leave = 0, .enter = 0 };
        return .{ .release = release, .leave = from, .enter = to };
    }
};

test "Seat: batched syncClaims, release edge transitions, and consistent locked+sao routing" {
    var s: Seat = .{};

    const t0 = s.syncClaims(0, 0, 10);
    try std.testing.expect(!t0.release);
    try std.testing.expectEqual(@as(u64, 0), t0.leave);
    try std.testing.expectEqual(@as(u64, 10), t0.enter);
    const t1 = s.syncClaims(30, 20, 11);
    try std.testing.expect(!t1.release);
    try std.testing.expectEqual(@as(u64, 10), t1.leave);
    try std.testing.expectEqual(@as(u64, 30), t1.enter);
    try std.testing.expectEqual(@as(u64, 30), s.focus);

    var s2: Seat = .{};
    const lock_empty = s2.setLocked(true);
    try std.testing.expect(lock_empty.release);
    try std.testing.expectEqual(@as(u64, 0), lock_empty.leave);
    try std.testing.expectEqual(@as(u64, 0), lock_empty.enter);
    const map_lock = s2.claim(.lock, 99);
    try std.testing.expect(!map_lock.release);
    try std.testing.expectEqual(@as(u64, 0), map_lock.leave);
    try std.testing.expectEqual(@as(u64, 99), map_lock.enter);

    var s3: Seat = .{};
    const sao_empty = s3.setSao(true);
    try std.testing.expect(sao_empty.release);
    try std.testing.expectEqual(@as(u64, 0), sao_empty.leave);
    try std.testing.expectEqual(@as(u64, 0), sao_empty.enter);
    const lock_while_sao = s3.setLocked(true);
    try std.testing.expect(!lock_while_sao.release);

    try std.testing.expectEqual(Level.lock, s3.top());
    try std.testing.expectEqual(Route.focus, s3.route(.evdev));
    try std.testing.expectEqual(Route.focus, s3.route(.roder));
    try std.testing.expectEqual(Route.drop, s3.route(.virtual));

    _ = s3.setLocked(false);
    try std.testing.expectEqual(Level.sao, s3.top());
    try std.testing.expectEqual(Route.sao, s3.route(.evdev));
    try std.testing.expectEqual(Route.drop, s3.route(.roder));
    try std.testing.expectEqual(Route.drop, s3.route(.virtual));
}
