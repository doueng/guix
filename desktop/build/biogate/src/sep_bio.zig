//! Direct Linux /dev/sep-bio and /dev/sep-bio-rearm ioctl ABI v5 driver for
//! Aurora Silicon's apple_sep kernel module on Apple Silicon M1 (J313/T8103).
//!
//! Matches include/uapi/linux/apple-sep.h (SEP_BIO_IFACE_VERSION == 5).
//! Talking directly to /dev/sep-bio lets biogate skip libfprint-aurora,
//! fprintd-aurora, D-Bus, and touchid-rearm.
const std = @import("std");
const linux = std.os.linux;
const cap = @import("cap.zig");

pub const SEP_BIO_IFACE_VERSION: u32 = 5;
pub const SEP_BIO_UUID_LEN: usize = 16;
pub const SEP_BIO_LABEL_LEN: usize = 128;
pub const SEP_BIO_NONCE_LEN: usize = 32;
pub const SEP_BIO_TOKEN_LEN: usize = 32;
pub const SEP_BIO_MAX_IDENTITIES: usize = 32;
pub const SEP_BIO_CHALLENGE_LEN: usize = 32;
pub const SEP_BIO_ATTEST_PUB_LEN: usize = 65;
pub const SEP_BIO_ATTEST_SIG_MAX: usize = 72;
pub const SEP_BIO_REARM_SECRET_MAX: usize = 1024;

pub const SEP_BIO_STATE_IDLE: u32 = 0;
pub const SEP_BIO_STATE_PENDING: u32 = 1;
pub const SEP_BIO_STATE_PROGRESS: u32 = 2;
pub const SEP_BIO_STATE_DONE: u32 = 3;
pub const SEP_BIO_STATE_FAILED: u32 = 4;

pub const SEP_BIO_NO_MATCH: u32 = 0;
pub const SEP_BIO_MATCH: u32 = 1;
pub const SEP_BIO_NOT_COMPARED: u32 = 2;

pub const SEP_BIO_STATUS_LOCKOUT: u32 = 8;

pub const SEP_BIO_LOCKOUT_FLAG_EVERY_PASSWORD: u32 = 1;
pub const SEP_BIO_LOCKOUT_FLAG_AFTER_BOOT: u32 = 2;
pub const SEP_BIO_LOCKOUT_FLAG_FAILED_ATTEMPTS: u32 = 4;

pub const SEP_BIO_GUIDANCE_NONE: u32 = 0;
pub const SEP_BIO_GUIDANCE_PLACE: u32 = 1;
pub const SEP_BIO_GUIDANCE_LIFT_AND_MOVE: u32 = 2;
pub const SEP_BIO_GUIDANCE_HOLD_STILL: u32 = 3;
pub const SEP_BIO_GUIDANCE_LIFT: u32 = 4;
pub const SEP_BIO_GUIDANCE_CENTER: u32 = 5;
pub const SEP_BIO_GUIDANCE_TOO_FAST: u32 = 6;
pub const SEP_BIO_GUIDANCE_CLEAN: u32 = 7;

pub const SepBioIdentity = extern struct {
    uuid: [SEP_BIO_UUID_LEN]u8 = @splat(0),
    label: [SEP_BIO_LABEL_LEN]u8 = @splat(0),
};

pub const SepBioInfo = extern struct {
    version: u32 = 0,
    sensor_present: u32 = 0,
    enrolled: u32 = 0,
    capacity: u32 = 0,
    enroll_stages: u32 = 0,
    reserved: [3]u32 = .{ 0, 0, 0 },
};

pub const SepBioList = extern struct {
    count: u32 = 0,
    reserved: u32 = 0,
    id: [SEP_BIO_MAX_IDENTITIES]SepBioIdentity = @splat(.{}),
};

pub const SepBioEnrolStart = extern struct {
    flags: u32 = 0,
    account_uid: u32 = 0,
    finger: u32 = 7, // FP_FINGER_RIGHT_INDEX default
    reserved: u32 = 0,
    label: [SEP_BIO_LABEL_LEN]u8 = @splat(0),
};

pub const SepBioEnrolPoll = extern struct {
    state: u32 = 0,
    stage: u32 = 0,
    stages_total: u32 = 0,
    status: u32 = 0,
    uuid: [SEP_BIO_UUID_LEN]u8 = @splat(0),
    guidance: u32 = 0,
    progress_percent: u32 = 0,
};

pub const SepBioVerifyStart = extern struct {
    flags: u32 = 0,
    reserved: u32 = 0,
    nonce: [SEP_BIO_NONCE_LEN]u8 = @splat(0),
};

pub const SepBioVerifyPoll = extern struct {
    state: u32 = 0,
    result: u32 = 0,
    status: u32 = 0,
    guidance: u32 = 0,
    uuid: [SEP_BIO_UUID_LEN]u8 = @splat(0),
    token: [SEP_BIO_TOKEN_LEN]u8 = @splat(0),
    deadline_ns: u64 = 0,
};

pub const SepBioDelete = extern struct {
    uuid: [SEP_BIO_UUID_LEN]u8 = @splat(0),
};

pub const SepBioAttest = extern struct {
    sig_len: u32 = 0,
    challenge: [SEP_BIO_CHALLENGE_LEN]u8 = @splat(0),
    public_key: [SEP_BIO_ATTEST_PUB_LEN]u8 = @splat(0),
    signature: [SEP_BIO_ATTEST_SIG_MAX]u8 = @splat(0),
    reserved: [3]u8 = .{ 0, 0, 0 },
};

pub const SepBioLockout = extern struct {
    locked: u32 = 0,
    failures: u32 = 0,
    reserved: u32 = 0,
    flags: u32 = 0,
};

pub const SepBioRearm = extern struct {
    secret_len: u32 = 0,
    reserved: u32 = 0,
    secret: [SEP_BIO_REARM_SECRET_MAX]u8 = @splat(0),
};

const IOC_NONE: u32 = 0;
const IOC_WRITE: u32 = 1;
const IOC_READ: u32 = 2;
const SEP_BIO_IOC_MAGIC: u32 = 0xB1;

fn ioc(dir: u32, magic: u32, nr: u32, comptime T: type) u32 {
    const size: u32 = if (T == void) 0 else @sizeOf(T);
    return (dir << 30) | (size << 16) | (magic << 8) | nr;
}

pub const IOCTL_GET_INFO = ioc(IOC_READ, SEP_BIO_IOC_MAGIC, 0x01, SepBioInfo);
pub const IOCTL_LIST = ioc(IOC_READ, SEP_BIO_IOC_MAGIC, 0x02, SepBioList);
pub const IOCTL_ENROL_START = ioc(IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x03, SepBioEnrolStart);
pub const IOCTL_ENROL_POLL = ioc(IOC_READ, SEP_BIO_IOC_MAGIC, 0x04, SepBioEnrolPoll);
pub const IOCTL_VERIFY_START = ioc(IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x05, SepBioVerifyStart);
pub const IOCTL_VERIFY_POLL = ioc(IOC_READ, SEP_BIO_IOC_MAGIC, 0x06, SepBioVerifyPoll);
pub const IOCTL_CANCEL = ioc(IOC_NONE, SEP_BIO_IOC_MAGIC, 0x07, void);
pub const IOCTL_DELETE = ioc(IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x08, SepBioDelete);
pub const IOCTL_DELETE_ALL = ioc(IOC_NONE, SEP_BIO_IOC_MAGIC, 0x09, void);
pub const IOCTL_ATTEST = ioc(IOC_READ | IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x0a, SepBioAttest);
pub const IOCTL_PREPARE_ENROL = ioc(IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x0d, SepBioEnrolStart);
pub const IOCTL_LOCKOUT_STATE = ioc(IOC_READ, SEP_BIO_IOC_MAGIC, 0x0e, SepBioLockout);
pub const IOCTL_REARM = ioc(IOC_WRITE, SEP_BIO_IOC_MAGIC, 0x0f, SepBioRearm);
pub const IOCTL_REQUIRE_PASSWORD = ioc(IOC_NONE, SEP_BIO_IOC_MAGIC, 0x10, void);

pub const VerifyOutcome = union(enum) {
    matched: struct { uuid: [SEP_BIO_UUID_LEN]u8, token: [SEP_BIO_TOKEN_LEN]u8 },
    no_match,
    locked_out: SepBioLockout,
    timeout,
    cancelled,
    device_error: linux.E,
};

pub const AppleSepDevice = struct {
    bio_fd: i32 = -1,
    rearm_fd: i32 = -1,

    pub fn open(bio_path: [*:0]const u8, rearm_path: [*:0]const u8) !AppleSepDevice {
        const rc = linux.open(bio_path, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        // Callers such as `biogate status` must tell a missing node from a root-only one.
        switch (linux.errno(rc)) {
            .SUCCESS => {},
            .NOENT, .NODEV, .NXIO => return error.DeviceAbsent,
            .ACCES, .PERM => return error.PermissionDenied,
            else => return error.DeviceUnavailable,
        }
        const bfd: i32 = @intCast(rc);
        var rfd: i32 = -1;
        const rrc = linux.open(rearm_path, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        if (cap.ok(rrc)) rfd = @intCast(rrc);
        return .{ .bio_fd = bfd, .rearm_fd = rfd };
    }

    pub fn close(self: *AppleSepDevice) void {
        if (self.bio_fd >= 0) {
            _ = linux.close(self.bio_fd);
            self.bio_fd = -1;
        }
        if (self.rearm_fd >= 0) {
            _ = linux.close(self.rearm_fd);
            self.rearm_fd = -1;
        }
    }

    pub fn getInfo(self: *const AppleSepDevice) !SepBioInfo {
        var info: SepBioInfo = .{};
        const rc = linux.ioctl(self.bio_fd, IOCTL_GET_INFO, @intFromPtr(&info));
        if (!cap.ok(rc)) return error.IoctlFailed;
        return info;
    }

    pub fn lockoutState(self: *const AppleSepDevice) !SepBioLockout {
        var st: SepBioLockout = .{};
        const fd = if (self.rearm_fd >= 0) self.rearm_fd else self.bio_fd;
        const rc = linux.ioctl(fd, IOCTL_LOCKOUT_STATE, @intFromPtr(&st));
        if (!cap.ok(rc)) return error.IoctlFailed;
        return st;
    }

    pub fn cancel(self: *const AppleSepDevice) void {
        if (self.bio_fd >= 0) _ = linux.ioctl(self.bio_fd, IOCTL_CANCEL, 0);
    }

    pub fn requirePassword(self: *const AppleSepDevice) !void {
        const fd = if (self.rearm_fd >= 0) self.rearm_fd else self.bio_fd;
        const rc = linux.ioctl(fd, IOCTL_REQUIRE_PASSWORD, 0);
        if (!cap.ok(rc)) return error.IoctlFailed;
    }

    pub fn rearm(self: *const AppleSepDevice, password: []const u8) !void {
        if (password.len == 0 or password.len > SEP_BIO_REARM_SECRET_MAX) return error.InvalidSecret;
        var req: SepBioRearm = .{ .secret_len = @intCast(password.len) };
        @memcpy(req.secret[0..password.len], password);
        defer std.crypto.secureZero(u8, &req.secret);
        const fd = if (self.rearm_fd >= 0) self.rearm_fd else self.bio_fd;
        const rc = linux.ioctl(fd, IOCTL_REARM, @intFromPtr(&req));
        if (!cap.ok(rc)) return error.IoctlFailed;
    }

    pub fn attest(self: *const AppleSepDevice, challenge: [SEP_BIO_CHALLENGE_LEN]u8) !SepBioAttest {
        var att: SepBioAttest = .{ .challenge = challenge };
        const rc = linux.ioctl(self.bio_fd, IOCTL_ATTEST, @intFromPtr(&att));
        if (!cap.ok(rc)) return error.IoctlFailed;
        return att;
    }

    /// Arm /dev/sep-bio verification (non-blocking). Caller must enforce the 500ms
    /// settle-before-arm guard before calling startVerify.
    pub fn startVerify(self: *const AppleSepDevice, nonce: [SEP_BIO_NONCE_LEN]u8) !void {
        if (self.lockoutState()) |lo| {
            if (lo.locked != 0) return error.LockedOut;
        } else |_| {}
        var start: SepBioVerifyStart = .{ .nonce = nonce };
        const src = linux.ioctl(self.bio_fd, IOCTL_VERIFY_START, @intFromPtr(&start));
        if (!cap.ok(src)) return error.VerifyStartFailed;
    }

    /// Single non-blocking poll of an armed /dev/sep-bio verification.
    /// Returns null while still waiting for a finger press.
    pub fn pollVerify(self: *const AppleSepDevice) ?VerifyOutcome {
        var poll: SepBioVerifyPoll = .{};
        const prc = linux.ioctl(self.bio_fd, IOCTL_VERIFY_POLL, @intFromPtr(&poll));
        if (!cap.ok(prc)) {
            self.cancel();
            return .{ .device_error = linux.errno(prc) };
        }
        if (poll.state == SEP_BIO_STATE_DONE) {
            if (poll.result == SEP_BIO_MATCH) {
                return .{ .matched = .{ .uuid = poll.uuid, .token = poll.token } };
            }
            return .no_match;
        }
        if (poll.state == SEP_BIO_STATE_FAILED) {
            if (poll.status == SEP_BIO_STATUS_LOCKOUT) {
                const lo = self.lockoutState() catch SepBioLockout{ .locked = 1 };
                return .{ .locked_out = lo };
            }
            return .no_match;
        }
        return null;
    }

    /// Arm /dev/sep-bio verification after enforcing the 500ms tap-ambush settle
    /// guard, then poll until match, lockout, failure, or timeout.
    pub fn verifyWithSettleGuard(
        self: *const AppleSepDevice,
        nonce: [SEP_BIO_NONCE_LEN]u8,
        shown_at_ns: u64,
        timeout_ms: u64,
    ) VerifyOutcome {
        // Enforce 500ms settle-before-arm guard before arming the physical sensor.
        while (true) {
            const now = cap.boottimeNs();
            if (now >= shown_at_ns + cap.settle_guard_ns) break;
            const rem_ns = (shown_at_ns + cap.settle_guard_ns) - now;
            const ts = linux.timespec{
                .sec = @intCast(rem_ns / std.time.ns_per_s),
                .nsec = @intCast(rem_ns % std.time.ns_per_s),
            };
            _ = linux.nanosleep(&ts, null);
        }

        self.startVerify(nonce) catch |e| switch (e) {
            error.LockedOut => return .{ .locked_out = self.lockoutState() catch SepBioLockout{ .locked = 1 } },
            else => return .{ .device_error = .IO },
        };

        const deadline_ns = cap.boottimeNs() + timeout_ms * std.time.ns_per_ms;
        while (cap.boottimeNs() < deadline_ns) {
            if (self.pollVerify()) |out| return out;
            const ts = linux.timespec{ .sec = 0, .nsec = 25 * std.time.ns_per_ms };
            _ = linux.nanosleep(&ts, null);
        }
        self.cancel();
        return .timeout;
    }
};

/// Safe lid-closed check: reads ONLY /proc/acpi/button/lid/LID0/state or
/// /sys/class/input/event*/device/name == "Apple SMC power/lid events" SW_LID.
/// Never opens keyboard evdev nodes (fixing libfprint-aurora patch 0003's widening).
pub fn isLidClosed() bool {
    const paths = [_][*:0]const u8{
        "/proc/acpi/button/lid/LID0/state",
        "/proc/acpi/button/lid/LID/state",
    };
    for (paths) |p| {
        const rc = linux.open(p, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
        if (!cap.ok(rc)) continue;
        const fd: i32 = @intCast(rc);
        defer _ = linux.close(fd);
        var buf: [64]u8 = undefined;
        const n = linux.read(fd, &buf, buf.len);
        if (cap.ok(n) and n > 0) {
            if (std.mem.indexOf(u8, buf[0..n], "closed") != null) return true;
            if (std.mem.indexOf(u8, buf[0..n], "open") != null) return false;
        }
    }
    return false;
}

/// Format a label satisfying Aurora's bio::validate_enrol_request() ABI:
/// `FP1-<8chars>-<finger 1..9|A>-<8hex>-<name>\0` (passes already-valid FP1- labels verbatim).
pub fn formatEnrolLabel(finger: u32, raw_label: []const u8, out: *[SEP_BIO_LABEL_LEN]u8) !void {
    @memset(out, 0);
    if (finger < 1 or finger > 10) return error.InvalidFinger;
    const finger_ch = "123456789A"[finger - 1];
    if (raw_label.len >= 25 and std.mem.startsWith(u8, raw_label, "FP1-") and
        raw_label[12] == '-' and raw_label[13] == finger_ch and
        raw_label[14] == '-' and raw_label[23] == '-')
    {
        const n = @min(raw_label.len, SEP_BIO_LABEL_LEN - 1);
        @memcpy(out[0..n], raw_label[0..n]);
        return;
    }
    var rnd: [4]u8 = .{ 0x12, 0x34, 0x56, 0x78 };
    cap.fillRandom(&rnd) catch {};
    var rhex: [8]u8 = undefined;
    _ = cap.encodeHex(&rnd, &rhex);
    const suffix = if (raw_label.len > 0) raw_label else "user";
    const max_suf = SEP_BIO_LABEL_LEN - 1 - 24;
    const s = try std.fmt.bufPrint(out[0 .. SEP_BIO_LABEL_LEN - 1], "FP1-20261218-{c}-{s}-{s}", .{
        finger_ch, rhex, suffix[0..@min(suffix.len, max_suf)],
    });
    out[s.len] = 0;
}

pub fn guidanceText(g: u32) ?[]const u8 {
    return switch (g) {
        SEP_BIO_GUIDANCE_PLACE => "place finger on sensor",
        SEP_BIO_GUIDANCE_LIFT_AND_MOVE => "lift and move finger slightly",
        SEP_BIO_GUIDANCE_HOLD_STILL => "hold still",
        SEP_BIO_GUIDANCE_LIFT => "lift finger",
        SEP_BIO_GUIDANCE_CENTER => "center finger on sensor",
        SEP_BIO_GUIDANCE_TOO_FAST => "moved too fast",
        SEP_BIO_GUIDANCE_CLEAN => "clean sensor or dry finger",
        else => null,
    };
}

test "sep_bio UAPI struct sizes and ioctl numbers match apple-sep.h ABI v5" {
    const t = std.testing;
    try t.expectEqual(@as(usize, 144), @sizeOf(SepBioIdentity));
    try t.expectEqual(@as(usize, 32), @sizeOf(SepBioInfo));
    try t.expectEqual(@as(usize, 144), @sizeOf(SepBioEnrolStart));
    try t.expectEqual(@as(usize, 40), @sizeOf(SepBioVerifyStart));
    try t.expectEqual(@as(usize, 72), @sizeOf(SepBioVerifyPoll));
    try t.expectEqual(@as(usize, 16), @sizeOf(SepBioLockout));
    try t.expectEqual(@as(usize, 1032), @sizeOf(SepBioRearm));
    try t.expectEqual(@as(usize, 176), @sizeOf(SepBioAttest));
    try t.expectEqual(@as(u32, 0x0000B107), IOCTL_CANCEL);
    try t.expectEqual(@as(u32, 0x0000B110), IOCTL_REQUIRE_PASSWORD);

    // Verify formatEnrolLabel satisfies every Aurora bio.rs validate_enrol_request check.
    var lbl: [SEP_BIO_LABEL_LEN]u8 = undefined;
    try formatEnrolLabel(7, "primary", &lbl);
    try t.expect(std.mem.startsWith(u8, &lbl, "FP1-"));
    try t.expectEqual(@as(u8, '-'), lbl[12]);
    try t.expectEqual(@as(u8, '7'), lbl[13]);
    try t.expectEqual(@as(u8, '-'), lbl[14]);
    try t.expectEqual(@as(u8, '-'), lbl[23]);
    try t.expect(lbl[24] != 0);
    try t.expect(std.mem.indexOfScalar(u8, &lbl, 0) != null);
}
