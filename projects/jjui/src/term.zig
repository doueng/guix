//! Raw TTY, SIGWINCH eventfd, key/mouse/focus decoding, and zero-idle-wakeup epoll loop.
const std = @import("std");
const linux = std.os.linux;
const posix = std.posix;
const sys = @import("sys");
const keymap_core = @import("keymap_core_malm");

pub const InputEvent = union(enum) {
    key: KeyEvent,
    resize: Size,
    focus: bool,
    wheel: i8, // -1 up, +1 down
    eof,
};

pub const KeyEvent = struct {
    kind: keymap_core.KeyKind,
    ch: u32 = 0,
    ctrl: bool = false,
    alt: bool = false,
};

pub const Size = struct {
    cols: u16,
    rows: u16,
};

var winch_efd: i32 = -1;

fn onWinch(_: posix.SIG) callconv(.c) void {
    if (winch_efd >= 0) {
        const one: u64 = 1;
        _ = linux.write(winch_efd, std.mem.asBytes(&one), @sizeOf(u64));
    }
}

pub const Term = struct {
    in_fd: posix.fd_t = posix.STDIN_FILENO,
    out_fd: posix.fd_t = posix.STDOUT_FILENO,
    orig_termios: ?posix.termios = null,
    ep_fd: i32 = -1,
    efd: i32 = -1,
    raw_active: bool = false,
    in_buf: [4096]u8 = undefined,
    in_len: usize = 0,
    /// Diagnostic counter for wakeups (exposed to perf tests).
    epoll_wakeups: u64 = 0,

    pub fn enter(self: *Term) !void {
        if (posix.tcgetattr(self.in_fd)) |t| {
            self.orig_termios = t;
            var raw = t;
            raw.iflag.BRKINT = false;
            raw.iflag.ICRNL = false;
            raw.iflag.INPCK = false;
            raw.iflag.ISTRIP = false;
            raw.iflag.IXON = false;
            raw.oflag.OPOST = false;
            raw.cflag.CSIZE = .CS8;
            raw.lflag.ECHO = false;
            raw.lflag.ICANON = false;
            raw.lflag.IEXTEN = false;
            raw.lflag.ISIG = false;
            raw.cc[@backingInt(posix.V.MIN)] = 0;
            raw.cc[@backingInt(posix.V.TIME)] = 0;
            try posix.tcsetattr(self.in_fd, .FLUSH, raw);
            self.raw_active = true;
        } else |_| {}

        const efd_rc: isize = @bitCast(linux.eventfd(0, linux.EFD.NONBLOCK | linux.EFD.CLOEXEC));
        if (efd_rc >= 0) {
            self.efd = @intCast(efd_rc);
            winch_efd = self.efd;
        }
        const ep_rc: isize = @bitCast(linux.epoll_create1(linux.EPOLL.CLOEXEC));
        if (ep_rc >= 0) {
            self.ep_fd = @intCast(ep_rc);
            var ev_in: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .fd = self.in_fd } };
            _ = linux.epoll_ctl(self.ep_fd, linux.EPOLL.CTL_ADD, self.in_fd, &ev_in);
            if (self.efd >= 0) {
                var ev_w: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .fd = self.efd } };
                _ = linux.epoll_ctl(self.ep_fd, linux.EPOLL.CTL_ADD, self.efd, &ev_w);
            }
        }

        const act = posix.Sigaction{
            .handler = .{ .handler = onWinch },
            .mask = posix.sigemptyset(),
            .flags = 0,
        };
        posix.sigaction(posix.SIG.WINCH, &act, null);

        // Alt-screen, hide cursor, enable focus events (?1004h) so background tabs sleep infinitely.
        // Crucially: NO OSC 11 queries or background polling timers.
        self.writeAll("\x1b[?1049h\x1b[?25l\x1b[?1004h");
    }

    pub fn suspendForChild(self: *Term) void {
        self.writeAll("\x1b[0m\x1b[?1004l\x1b[?25h\x1b[?1049l");
        if (self.orig_termios) |t| {
            posix.tcsetattr(self.in_fd, .FLUSH, t) catch {};
            self.raw_active = false;
        }
    }

    pub fn resumeFromChild(self: *Term) void {
        if (self.orig_termios) |t| {
            var raw = t;
            raw.iflag.BRKINT = false;
            raw.iflag.ICRNL = false;
            raw.iflag.INPCK = false;
            raw.iflag.ISTRIP = false;
            raw.iflag.IXON = false;
            raw.oflag.OPOST = false;
            raw.cflag.CSIZE = .CS8;
            raw.lflag.ECHO = false;
            raw.lflag.ICANON = false;
            raw.lflag.IEXTEN = false;
            raw.lflag.ISIG = false;
            raw.cc[@backingInt(posix.V.MIN)] = 0;
            raw.cc[@backingInt(posix.V.TIME)] = 0;
            posix.tcsetattr(self.in_fd, .FLUSH, raw) catch {};
            self.raw_active = true;
        }
        self.writeAll("\x1b[?1049h\x1b[?25l\x1b[?1004h");
    }

    pub fn leave(self: *Term) void {
        self.writeAll("\x1b[0m\x1b[?1004l\x1b[?25h\x1b[?1049l");
        if (self.orig_termios) |t| {
            posix.tcsetattr(self.in_fd, .FLUSH, t) catch {};
            self.orig_termios = null;
            self.raw_active = false;
        }
        if (self.ep_fd >= 0) {
            _ = linux.close(self.ep_fd);
            self.ep_fd = -1;
        }
        if (self.efd >= 0) {
            winch_efd = -1;
            _ = linux.close(self.efd);
            self.efd = -1;
        }
    }

    pub fn size(self: *const Term) Size {
        var ws: posix.winsize = .{ .row = 30, .col = 100, .xpixel = 0, .ypixel = 0 };
        const rc = linux.ioctl(self.out_fd, linux.T.IOCGWINSZ, @intFromPtr(&ws));
        if (linux.errno(rc) == .SUCCESS and ws.col > 0 and ws.row > 0) {
            return .{ .cols = ws.col, .rows = ws.row };
        }
        return .{ .cols = 100, .rows = 30 };
    }

    pub fn writeAll(self: *const Term, bytes: []const u8) void {
        var off: usize = 0;
        while (off < bytes.len) {
            const w = sys.write(self.out_fd, bytes[off..]) catch return;
            if (w == 0) return;
            off += w;
        }
    }

    /// Block in epoll_wait for `timeout_ms` (-1 = infinite zero-wakeup sleep).
    /// Returns true if an event (stdin or SIGWINCH) arrived.
    pub fn wait(self: *Term, timeout_ms: i32) enum { ready, timeout, winch } {
        if (self.in_len > 0) return .ready;
        if (self.ep_fd < 0) return .timeout;
        var evs: [4]linux.epoll_event = undefined;
        while (true) {
            const rc: isize = @bitCast(linux.epoll_wait(self.ep_fd, &evs, evs.len, timeout_ms));
            if (rc < 0) {
                if (linux.errno(@as(usize, @bitCast(rc))) == .INTR) continue;
                return .timeout;
            }
            if (rc == 0) return .timeout;
            self.epoll_wakeups += 1;
            var got_winch = false;
            var got_in = false;
            for (evs[0..@intCast(rc)]) |ev| {
                if (ev.data.fd == self.efd) {
                    var cnt: u64 = 0;
                    _ = linux.read(self.efd, std.mem.asBytes(&cnt), @sizeOf(u64));
                    got_winch = true;
                } else if (ev.data.fd == self.in_fd) {
                    got_in = true;
                }
            }
            if (got_in) return .ready;
            if (got_winch) return .winch;
            return .timeout;
        }
    }

    pub fn readMore(self: *Term) bool {
        if (self.in_len >= self.in_buf.len) return true;
        const n = sys.read(self.in_fd, self.in_buf[self.in_len..]) catch |e| switch (e) {
            error.WouldBlock => return true,
            else => return false,
        };
        if (n == 0) return false;
        self.in_len += n;
        return true;
    }

    fn consume(self: *Term, n: usize) void {
        if (n >= self.in_len) {
            self.in_len = 0;
            return;
        }
        std.mem.copyForwards(u8, self.in_buf[0 .. self.in_len - n], self.in_buf[n..self.in_len]);
        self.in_len -= n;
    }

    /// Pop next decoded InputEvent from buffered bytes, or null if buffer empty.
    pub fn nextEvent(self: *Term) ?InputEvent {
        if (self.in_len == 0) return null;
        const buf = self.in_buf[0..self.in_len];
        const b0 = buf[0];

        if (b0 == 0x1b) {
            // Atomic escape sequences (CSI/SS3/Alt+key) arrive together in a single PTY read.
            // A lone 0x1b byte is a bare Esc press (0ms latency, never coalesces next keystroke).
            const cur = self.in_buf[0..self.in_len];
            if (cur.len == 1) {
                self.consume(1);
                return .{ .key = .{ .kind = .esc } };
            }
            if (cur[1] == '[') {
                return self.parseCsi();
            }
            if (cur[1] == 'O' and cur.len >= 3) {
                const c = cur[2];
                self.consume(3);
                return switch (c) {
                    'P' => .{ .key = .{ .kind = .f1 } },
                    'A' => .{ .key = .{ .kind = .up } },
                    'B' => .{ .key = .{ .kind = .down } },
                    'C' => .{ .key = .{ .kind = .right } },
                    'D' => .{ .key = .{ .kind = .left } },
                    'H' => .{ .key = .{ .kind = .home } },
                    'F' => .{ .key = .{ .kind = .end } },
                    else => .{ .key = .{ .kind = .none } },
                };
            }
            // Alt + Enter or Alt + printable ASCII (never swallow Esc before control bytes like Ctrl+N or another Esc)
            if (cur[1] == '\r' or cur[1] == '\n') {
                self.consume(2);
                return .{ .key = .{ .kind = .enter, .alt = true } };
            }
            const ch = cur[1];
            if (ch >= 0x20 and ch < 0x7f) {
                self.consume(2);
                return .{ .key = .{ .kind = .char, .ch = ch, .alt = true } };
            }
            self.consume(1);
            return .{ .key = .{ .kind = .esc } };
        }

        if (b0 == '\r' or b0 == '\n') {
            self.consume(1);
            return .{ .key = .{ .kind = .enter } };
        }
        if (b0 == '\t') {
            self.consume(1);
            return .{ .key = .{ .kind = .tab } };
        }
        if (b0 == 0x7f or b0 == 0x08) {
            self.consume(1);
            return .{ .key = .{ .kind = .backspace } };
        }
        if (b0 >= 1 and b0 <= 26) {
            self.consume(1);
            return .{ .key = .{ .kind = .char, .ch = @as(u32, b0) + 96, .ctrl = true } };
        }

        // UTF-8 decode
        const seq_len = std.unicode.utf8ByteSequenceLength(b0) catch 1;
        if (buf.len < seq_len) {
            self.consume(1);
            return .{ .key = .{ .kind = .char, .ch = b0 } };
        }
        const cp = std.unicode.utf8Decode(buf[0..seq_len]) catch b0;
        self.consume(seq_len);
        return .{ .key = .{ .kind = .char, .ch = cp } };
    }

    fn parseCsi(self: *Term) InputEvent {
        const cur = self.in_buf[0..self.in_len];
        var end: usize = 2;
        while (end < cur.len) : (end += 1) {
            const c = cur[end];
            if (c >= 0x40 and c <= 0x7e) {
                const params = cur[2..end];
                const final = c;
                self.consume(end + 1);

                // Focus reporting: CSI I (in), CSI O (out)
                if (params.len == 0 and final == 'I') return .{ .focus = true };
                if (params.len == 0 and final == 'O') return .{ .focus = false };

                // SGR mouse: CSI < btn ; x ; y M/m
                if (params.len > 0 and params[0] == '<' and (final == 'M' or final == 'm')) {
                    const semi = std.mem.indexOfScalar(u8, params[1..], ';') orelse return .{ .key = .{ .kind = .none } };
                    const btn = std.fmt.parseInt(u32, params[1 .. 1 + semi], 10) catch return .{ .key = .{ .kind = .none } };
                    if (final == 'M' and btn == 64) return .{ .wheel = -1 };
                    if (final == 'M' and btn == 65) return .{ .wheel = 1 };
                    return .{ .key = .{ .kind = .none } };
                }

                // Kitty/CSI-u: CSI code ; mods u (e.g. 13;3u = Alt+Enter)
                if (final == 'u') {
                    var pit = std.mem.splitScalar(u8, params, ';');
                    const code_s = pit.next() orelse return .{ .key = .{ .kind = .none } };
                    const mod_s = pit.next() orelse "1";
                    const code = std.fmt.parseInt(u32, code_s, 10) catch return .{ .key = .{ .kind = .none } };
                    const mods = (std.fmt.parseInt(u32, mod_s, 10) catch 1) -| 1;
                    const alt = (mods & 2) != 0;
                    const ctrl = (mods & 4) != 0;
                    if (code == 13) return .{ .key = .{ .kind = .enter, .alt = alt, .ctrl = ctrl } };
                    if (code == 27) return .{ .key = .{ .kind = .esc, .alt = alt, .ctrl = ctrl } };
                    if (code == 9) return .{ .key = .{ .kind = if ((mods & 1) != 0) .backtab else .tab, .alt = alt, .ctrl = ctrl } };
                    if (code == 127) return .{ .key = .{ .kind = .backspace, .alt = alt, .ctrl = ctrl } };
                    return .{ .key = .{ .kind = .char, .ch = code, .alt = alt, .ctrl = ctrl } };
                }

                // Standard CSI keys
                return switch (final) {
                    'A' => .{ .key = .{ .kind = .up } },
                    'B' => .{ .key = .{ .kind = .down } },
                    'C' => .{ .key = .{ .kind = .right } },
                    'D' => .{ .key = .{ .kind = .left } },
                    'H' => .{ .key = .{ .kind = .home } },
                    'F' => .{ .key = .{ .kind = .end } },
                    'Z' => .{ .key = .{ .kind = .backtab } },
                    'P' => .{ .key = .{ .kind = .f1 } },
                    '~' => blk: {
                        const first_semi = std.mem.indexOfScalar(u8, params, ';') orelse params.len;
                        const num = std.fmt.parseInt(u32, params[0..first_semi], 10) catch 0;
                        break :blk switch (num) {
                            1, 7 => .{ .key = .{ .kind = .home } },
                            3 => .{ .key = .{ .kind = .delete } },
                            4, 8 => .{ .key = .{ .kind = .end } },
                            5 => .{ .key = .{ .kind = .pgup } },
                            6 => .{ .key = .{ .kind = .pgdown } },
                            11 => .{ .key = .{ .kind = .f1 } },
                            24 => .{ .key = .{ .kind = .f12 } },
                            else => .{ .key = .{ .kind = .none } },
                        };
                    },
                    else => .{ .key = .{ .kind = .none } },
                };
            }
        }
        // Incomplete CSI: consume ESC
        self.consume(1);
        return .{ .key = .{ .kind = .esc } };
    }
};
