//! Pure-Zig Wayland wire client + US evdev VT key translator + timerfd key repeat
//! (zero libwayland-client, zero libxkbcommon, zero libc).
//!
//! Creates `dev.engstrand.KajPane` xdg_toplevel windows with 1x1 dummy wl_shm
//! buffers (actual terminal/prose/GPU-image rendering is drawn directly by `segel`
//! from each pane's sealed SGTG v2 slab), binds `xdg_toplevel_tag_manager_v1`
//! ("kaj-pane-<id>") and `wp_fractional_scale_manager_v1`, and routes keyboard &
//! pointer events into Kaj's active pane.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const profile = @import("profile.zig");
const lifecycle = @import("lifecycle_core_malm");

const WL_DISPLAY_ID: u32 = 1;

// Linux evdev modifier & special keycodes (from <linux/input-event-codes.h>)
pub const KEY_ESC: u32 = 1;
pub const KEY_1: u32 = 2;
pub const KEY_2: u32 = 3;
pub const KEY_3: u32 = 4;
pub const KEY_4: u32 = 5;
pub const KEY_5: u32 = 6;
pub const KEY_6: u32 = 7;
pub const KEY_7: u32 = 8;
pub const KEY_8: u32 = 9;
pub const KEY_9: u32 = 10;
pub const KEY_0: u32 = 11;
pub const KEY_MINUS: u32 = 12;
pub const KEY_EQUAL: u32 = 13;
pub const KEY_BACKSPACE: u32 = 14;
pub const KEY_TAB: u32 = 15;
pub const KEY_Q: u32 = 16;
pub const KEY_W: u32 = 17;
pub const KEY_E: u32 = 18;
pub const KEY_R: u32 = 19;
pub const KEY_T: u32 = 20;
pub const KEY_Y: u32 = 21;
pub const KEY_U: u32 = 22;
pub const KEY_I: u32 = 23;
pub const KEY_O: u32 = 24;
pub const KEY_P: u32 = 25;
pub const KEY_LEFTBRACE: u32 = 26;
pub const KEY_RIGHTBRACE: u32 = 27;
pub const KEY_ENTER: u32 = 28;
pub const KEY_LEFTCTRL: u32 = 29;
pub const KEY_A: u32 = 30;
pub const KEY_S: u32 = 31;
pub const KEY_D: u32 = 32;
pub const KEY_F: u32 = 33;
pub const KEY_G: u32 = 34;
pub const KEY_H: u32 = 35;
pub const KEY_J: u32 = 36;
pub const KEY_K: u32 = 37;
pub const KEY_L: u32 = 38;
pub const KEY_SEMICOLON: u32 = 39;
pub const KEY_APOSTROPHE: u32 = 40;
pub const KEY_GRAVE: u32 = 41;
pub const KEY_LEFTSHIFT: u32 = 42;
pub const KEY_BACKSLASH: u32 = 43;
pub const KEY_Z: u32 = 44;
pub const KEY_X: u32 = 45;
pub const KEY_C: u32 = 46;
pub const KEY_V: u32 = 47;
pub const KEY_B: u32 = 48;
pub const KEY_N: u32 = 49;
pub const KEY_M: u32 = 50;
pub const KEY_COMMA: u32 = 51;
pub const KEY_DOT: u32 = 52;
pub const KEY_SLASH: u32 = 53;
pub const KEY_RIGHTSHIFT: u32 = 54;
pub const KEY_LEFTALT: u32 = 56;
pub const KEY_SPACE: u32 = 57;
pub const KEY_CAPSLOCK: u32 = 58;
pub const KEY_F1: u32 = 59;
pub const KEY_F2: u32 = 60;
pub const KEY_F3: u32 = 61;
pub const KEY_F4: u32 = 62;
pub const KEY_F5: u32 = 63;
pub const KEY_F6: u32 = 64;
pub const KEY_F7: u32 = 65;
pub const KEY_F8: u32 = 66;
pub const KEY_F9: u32 = 67;
pub const KEY_F10: u32 = 68;
pub const KEY_F11: u32 = 87;
pub const KEY_F12: u32 = 88;
pub const KEY_KPENTER: u32 = 96;
pub const KEY_RIGHTCTRL: u32 = 97;
pub const KEY_RIGHTALT: u32 = 100;
pub const KEY_HOME: u32 = 102;
pub const KEY_UP: u32 = 103;
pub const KEY_PAGEUP: u32 = 104;
pub const KEY_LEFT: u32 = 105;
pub const KEY_RIGHT: u32 = 106;
pub const KEY_END: u32 = 107;
pub const KEY_DOWN: u32 = 108;
pub const KEY_PAGEDOWN: u32 = 109;
pub const KEY_INSERT: u32 = 110;
pub const KEY_DELETE: u32 = 111;
pub const KEY_LEFTMETA: u32 = 125;
pub const KEY_RIGHTMETA: u32 = 126;

pub const ModState = packed struct(u8) {
    shift: bool = false,
    ctrl: bool = false,
    alt: bool = false,
    super: bool = false,
    caps: bool = false,
    _pad: u3 = 0,
};

pub const MouseSelKind = enum {
    press,
    drag,
    release,
};

pub const UiEvent = union(enum) {
    none,
    configure: struct { pane_id: u32, width: u32, height: u32, scale_120: u32, first_map: bool },
    close: struct { pane_id: u32 },
    focus: struct { pane_id: u32, focused: bool },
    input: struct { pane_id: u32, data: [32]u8, len: u8 },
    scroll: struct { pane_id: u32, lines: i32, x_256: i32 = 0, y_256: i32 = 0 },
    mouse_sel: struct { pane_id: u32, kind: MouseSelKind, x_256: i32, y_256: i32, clicks: u8 },
    action: struct { pane_id: u32, kind: ActionKind },
    /// Segel has applied every tag sent so far: a reconcile now finds them by tag.
    tags_synced,
};

pub const ActionKind = enum {
    copy,
    paste,
    tab_new,
    tab_close,
    tab_prev,
    tab_next,
};

/// Which windows a pane's window belongs with, and so what the compositor calls it.
pub const WindowKind = union(enum) {
    /// Kaj's tab group.
    grouped,
    /// On its own, with this app_id (empty: the group's).
    standalone: []const u8,
};

pub const PaneWin = struct {
    used: bool = false,
    grouped: bool = true,
    pane_id: u32 = 0,
    surface_id: u32 = 0,
    xdg_surface_id: u32 = 0,
    toplevel_id: u32 = 0,
    frac_scale_id: u32 = 0,
    width: u32 = 960,
    height: u32 = 640,
    pending_w: u32 = 0,
    pending_h: u32 = 0,
    scale_120: u32 = 240, // default Retina 2x until compositor sends preferred_scale
    mapped: bool = false,
    kitty_kb_flags: u8 = 0,
    mode_app_cursor: bool = false,
    mode_mouse_track: bool = false,
};

pub const KeyTranslation = union(enum) {
    none,
    bytes: struct { buf: [32]u8 = @splat(0), len: u8 = 0 },
    action: ActionKind,
    scroll: i32,
};

fn isModifierKey(code: u32) bool {
    return switch (code) {
        KEY_LEFTSHIFT, KEY_RIGHTSHIFT, KEY_LEFTCTRL, KEY_RIGHTCTRL, KEY_LEFTALT, KEY_RIGHTALT, KEY_LEFTMETA, KEY_RIGHTMETA, KEY_CAPSLOCK => true,
        else => false,
    };
}

fn csiModParam(mods: ModState) u8 {
    var m: u8 = 1;
    if (mods.shift) m += 1;
    if (mods.alt) m += 2;
    if (mods.ctrl) m += 4;
    return m;
}

fn kittyModParam(mods: ModState) u8 {
    var m: u8 = 1;
    if (mods.shift) m += 1;
    if (mods.alt) m += 2;
    if (mods.ctrl) m += 4;
    if (mods.super) m += 8;
    return m;
}

fn makeBytes(s: []const u8) KeyTranslation {
    var out: [32]u8 = @splat(0);
    const n: u8 = @intCast(@min(s.len, out.len));
    @memcpy(out[0..n], s[0..n]);
    return .{ .bytes = .{ .buf = out, .len = n } };
}

fn makeKittyU(cp: u32, shifted_cp: ?u32, mods: ModState, kitty_kb_flags: u8) KeyTranslation {
    var tmp: [32]u8 = undefined;
    const m = kittyModParam(mods);
    const alt_keys = (kitty_kb_flags & 4) != 0;
    const s = if (alt_keys and mods.shift and shifted_cp != null and shifted_cp.? != cp)
        std.fmt.bufPrint(&tmp, "\x1b[{d}:{d};{d}u", .{ cp, shifted_cp.?, m }) catch return .none
    else if (m > 1)
        std.fmt.bufPrint(&tmp, "\x1b[{d};{d}u", .{ cp, m }) catch return .none
    else
        std.fmt.bufPrint(&tmp, "\x1b[{d}u", .{cp}) catch return .none;
    return makeBytes(s);
}

fn makeArrow(letter: u8, mods: ModState, kitty_kb_flags: u8, mode_app_cursor: bool) KeyTranslation {
    var tmp: [32]u8 = undefined;
    const m = if ((kitty_kb_flags & 1) != 0) kittyModParam(mods) else csiModParam(mods);
    const s = if (m == 1)
        (if (mode_app_cursor and (kitty_kb_flags & 1) == 0)
            std.fmt.bufPrint(&tmp, "\x1bO{c}", .{letter}) catch return .none
        else
            std.fmt.bufPrint(&tmp, "\x1b[{c}", .{letter}) catch return .none)
    else
        std.fmt.bufPrint(&tmp, "\x1b[1;{d}{c}", .{ m, letter }) catch return .none;
    return makeBytes(s);
}

fn makeSs3Fn(letter: u8, mods: ModState, kitty_kb_flags: u8) KeyTranslation {
    var tmp: [32]u8 = undefined;
    const m = if ((kitty_kb_flags & 1) != 0) kittyModParam(mods) else csiModParam(mods);
    const s = if (m == 1)
        std.fmt.bufPrint(&tmp, "\x1bO{c}", .{letter}) catch return .none
    else
        std.fmt.bufPrint(&tmp, "\x1b[1;{d}{c}", .{ m, letter }) catch return .none;
    return makeBytes(s);
}

fn makeTilde(code: u8, mods: ModState, kitty_kb_flags: u8) KeyTranslation {
    var tmp: [32]u8 = undefined;
    const m = if ((kitty_kb_flags & 1) != 0) kittyModParam(mods) else csiModParam(mods);
    const s = if (m == 1)
        std.fmt.bufPrint(&tmp, "\x1b[{d}~", .{code}) catch return .none
    else
        std.fmt.bufPrint(&tmp, "\x1b[{d};{d}~", .{ code, m }) catch return .none;
    return makeBytes(s);
}

/// Pure US-QWERTY Linux evdev keycode + modifier + Kitty keyboard flags + DECCKM -> VT sequence / Kaj UI action.
pub fn translateKey(code: u32, mods: ModState, kitty_kb_flags: u8, mode_app_cursor: bool) KeyTranslation {
    // High-level shortcuts
    if (mods.ctrl and mods.shift) {
        switch (code) {
            KEY_C => return .{ .action = .copy },
            KEY_V => return .{ .action = .paste },
            KEY_T => return .{ .action = .tab_new },
            KEY_W => return .{ .action = .tab_close },
            else => {},
        }
    }
    if (mods.super and !mods.ctrl and !mods.alt) {
        switch (code) {
            KEY_C => return .{ .action = .copy },
            KEY_V => return .{ .action = .paste },
            KEY_LEFT => return makeBytes("\x01"), // Home / Ctrl-A (ghostty/config)
            KEY_RIGHT => return makeBytes("\x05"), // End / Ctrl-E (ghostty/config)
            else => return .none, // Leave other Super chords to compositor
        }
    }
    if (mods.ctrl and !mods.shift and !mods.alt and code == KEY_INSERT) return .{ .action = .copy };
    if (mods.shift and !mods.ctrl and !mods.alt and code == KEY_INSERT) return .{ .action = .paste };
    if (mods.ctrl and !mods.shift and !mods.alt) {
        if (code == KEY_PAGEUP) return .{ .action = .tab_prev };
        if (code == KEY_PAGEDOWN) return .{ .action = .tab_next };
    }
    if (mods.shift and !mods.ctrl and !mods.alt) {
        if (code == KEY_PAGEUP) return .{ .scroll = 10 };
        if (code == KEY_PAGEDOWN) return .{ .scroll = -10 };
    }

    const kitty_disambig = (kitty_kb_flags & 1) != 0;
    const kitty_all = (kitty_kb_flags & 8) != 0;
    const any_mod = mods.shift or mods.ctrl or mods.alt or mods.super;

    // Special / navigation / function keys
    switch (code) {
        KEY_ESC => {
            if (kitty_disambig or kitty_all) return makeKittyU(27, null, mods, kitty_kb_flags);
            return makeBytes("\x1b");
        },
        KEY_ENTER, KEY_KPENTER => {
            if ((kitty_disambig and any_mod) or kitty_all) return makeKittyU(13, null, mods, kitty_kb_flags);
            return makeBytes(if (mods.alt) "\x1b\r" else "\r");
        },
        KEY_BACKSPACE => {
            if ((kitty_disambig and any_mod) or kitty_all) return makeKittyU(127, null, mods, kitty_kb_flags);
            if (mods.ctrl) return makeBytes("\x17");
            if (mods.alt) return makeBytes("\x1b\x7f");
            return makeBytes("\x7f");
        },
        KEY_TAB => {
            if ((kitty_disambig and any_mod) or kitty_all) return makeKittyU(9, null, mods, kitty_kb_flags);
            if (mods.shift) return makeBytes("\x1b[Z");
            if (mods.alt) return makeBytes("\x1b\t");
            return makeBytes("\t");
        },
        KEY_UP => return makeArrow('A', mods, kitty_kb_flags, mode_app_cursor),
        KEY_DOWN => return makeArrow('B', mods, kitty_kb_flags, mode_app_cursor),
        KEY_RIGHT => return makeArrow('C', mods, kitty_kb_flags, mode_app_cursor),
        KEY_LEFT => return makeArrow('D', mods, kitty_kb_flags, mode_app_cursor),
        KEY_HOME => return makeArrow('H', mods, kitty_kb_flags, mode_app_cursor),
        KEY_END => return makeArrow('F', mods, kitty_kb_flags, mode_app_cursor),
        KEY_INSERT => return makeTilde(2, mods, kitty_kb_flags),
        KEY_DELETE => return makeTilde(3, mods, kitty_kb_flags),
        KEY_PAGEUP => return makeTilde(5, mods, kitty_kb_flags),
        KEY_PAGEDOWN => return makeTilde(6, mods, kitty_kb_flags),
        KEY_F1 => return makeSs3Fn('P', mods, kitty_kb_flags),
        KEY_F2 => return makeSs3Fn('Q', mods, kitty_kb_flags),
        KEY_F3 => return makeSs3Fn('R', mods, kitty_kb_flags),
        KEY_F4 => return makeSs3Fn('S', mods, kitty_kb_flags),
        KEY_F5 => return makeTilde(15, mods, kitty_kb_flags),
        KEY_F6 => return makeTilde(17, mods, kitty_kb_flags),
        KEY_F7 => return makeTilde(18, mods, kitty_kb_flags),
        KEY_F8 => return makeTilde(19, mods, kitty_kb_flags),
        KEY_F9 => return makeTilde(20, mods, kitty_kb_flags),
        KEY_F10 => return makeTilde(21, mods, kitty_kb_flags),
        KEY_F11 => return makeTilde(23, mods, kitty_kb_flags),
        KEY_F12 => return makeTilde(24, mods, kitty_kb_flags),
        else => {},
    }

    // Printable US QWERTY base/shift pairs
    const pair: [2]u8 = switch (code) {
        KEY_1 => .{ '1', '!' },
        KEY_2 => .{ '2', '@' },
        KEY_3 => .{ '3', '#' },
        KEY_4 => .{ '4', '$' },
        KEY_5 => .{ '5', '%' },
        KEY_6 => .{ '6', '^' },
        KEY_7 => .{ '7', '&' },
        KEY_8 => .{ '8', '*' },
        KEY_9 => .{ '9', '(' },
        KEY_0 => .{ '0', ')' },
        KEY_MINUS => .{ '-', '_' },
        KEY_EQUAL => .{ '=', '+' },
        KEY_Q => .{ 'q', 'Q' },
        KEY_W => .{ 'w', 'W' },
        KEY_E => .{ 'e', 'E' },
        KEY_R => .{ 'r', 'R' },
        KEY_T => .{ 't', 'T' },
        KEY_Y => .{ 'y', 'Y' },
        KEY_U => .{ 'u', 'U' },
        KEY_I => .{ 'i', 'I' },
        KEY_O => .{ 'o', 'O' },
        KEY_P => .{ 'p', 'P' },
        KEY_LEFTBRACE => .{ '[', '{' },
        KEY_RIGHTBRACE => .{ ']', '}' },
        KEY_A => .{ 'a', 'A' },
        KEY_S => .{ 's', 'S' },
        KEY_D => .{ 'd', 'D' },
        KEY_F => .{ 'f', 'F' },
        KEY_G => .{ 'g', 'G' },
        KEY_H => .{ 'h', 'H' },
        KEY_J => .{ 'j', 'J' },
        KEY_K => .{ 'k', 'K' },
        KEY_L => .{ 'l', 'L' },
        KEY_SEMICOLON => .{ ';', ':' },
        KEY_APOSTROPHE => .{ '\'', '"' },
        KEY_GRAVE => .{ '`', '~' },
        KEY_BACKSLASH => .{ '\\', '|' },
        KEY_Z => .{ 'z', 'Z' },
        KEY_X => .{ 'x', 'X' },
        KEY_C => .{ 'c', 'C' },
        KEY_V => .{ 'v', 'V' },
        KEY_B => .{ 'b', 'B' },
        KEY_N => .{ 'n', 'N' },
        KEY_M => .{ 'm', 'M' },
        KEY_COMMA => .{ ',', '<' },
        KEY_DOT => .{ '.', '>' },
        KEY_SLASH => .{ '/', '?' },
        KEY_SPACE => .{ ' ', ' ' },
        else => return .none,
    };

    if ((kitty_disambig and (mods.ctrl or mods.alt or mods.super)) or kitty_all) {
        const shifted_opt: ?u32 = if (pair[1] != pair[0]) pair[1] else null;
        return makeKittyU(pair[0], shifted_opt, mods, kitty_kb_flags);
    }

    const is_letter = (pair[0] >= 'a' and pair[0] <= 'z');
    const shifted = if (is_letter) (mods.shift != mods.caps) else mods.shift;
    var ch: u8 = if (shifted) pair[1] else pair[0];

    if (mods.ctrl) {
        if (pair[0] >= 'a' and pair[0] <= 'z') {
            ch = pair[0] - 'a' + 1;
        } else switch (code) {
            KEY_SPACE, KEY_2 => ch = 0,
            KEY_LEFTBRACE => ch = 0x1B,
            KEY_BACKSLASH => ch = 0x1C,
            KEY_RIGHTBRACE => ch = 0x1D,
            KEY_6 => ch = 0x1E,
            KEY_MINUS, KEY_SLASH => ch = 0x1F,
            else => {},
        }
    }

    if (mods.alt) {
        const seq = [2]u8{ 0x1B, ch };
        return makeBytes(&seq);
    }
    const one = [1]u8{ch};
    return makeBytes(&one);
}

pub const ScrollAccumulator = struct {
    /// 0 = WL_POINTER_AXIS_SOURCE_WHEEL, 1 = FINGER, 2 = CONTINUOUS, 3 = WHEEL_TILT
    axis_src: u32 = 1,
    axis_notches: i32 = 0,
    axis_v120: i32 = 0,
    pending_axis_fixed: i32 = 0,
    pending_time_ms: u32 = 0,
    has_pending_axis: bool = false,
    acc: f64 = 0.0,
    /// Finger scroll velocity estimator (logical px/s) for macOS kinetic coasting.
    vel_px_s: f64 = 0.0,
    last_axis_ms: u32 = 0,
    has_last_axis_ms: bool = false,
    coasting: bool = false,

    pub fn onAxisSource(self: *ScrollAccumulator, src: u32) void {
        self.axis_src = src;
    }

    pub fn onAxisDiscrete(self: *ScrollAccumulator, discrete: i32) void {
        self.axis_notches +|= discrete;
    }

    pub fn onAxisValue120(self: *ScrollAccumulator, v120: i32) void {
        self.axis_v120 +|= v120;
    }

    /// Buffer a vertical `wl_pointer.axis` delta until `commitFrame` (Wayland v5+ pointer frame).
    pub fn queueAxis(self: *ScrollAccumulator, val_fixed: i32) void {
        if (val_fixed == 0) return;
        self.pending_axis_fixed +|= val_fixed;
        self.has_pending_axis = true;
    }

    pub fn queueAxisTimed(self: *ScrollAccumulator, time_ms: u32, val_fixed: i32) void {
        if (val_fixed == 0) return;
        self.pending_axis_fixed +|= val_fixed;
        self.pending_time_ms = time_ms;
        self.has_pending_axis = true;
    }

    /// Commit any axis/discrete/v120 events accumulated in this `wl_pointer.frame`.
    pub fn commitFrame(self: *ScrollAccumulator, step_px_logical: f64) i32 {
        const had_axis = self.has_pending_axis;
        const val_fixed = self.pending_axis_fixed;
        const t_ms = self.pending_time_ms;
        self.pending_axis_fixed = 0;
        self.has_pending_axis = false;
        if (!had_axis and self.axis_notches == 0 and self.axis_v120 == 0) {
            return 0;
        }
        self.coasting = false;
        if (had_axis and self.axis_src == 1 and t_ms != 0) {
            self.recordFingerVelocity(t_ms, val_fixed);
        } else if (self.axis_src == 0) {
            self.vel_px_s = 0.0;
            self.has_last_axis_ms = false;
        }
        const effective_val: i32 = if (had_axis) val_fixed else if (self.axis_v120 != 0) self.axis_v120 else self.axis_notches * 256;
        const out = self.onAxis(effective_val, step_px_logical);
        self.axis_notches = 0;
        self.axis_v120 = 0;
        return out;
    }

    fn recordFingerVelocity(self: *ScrollAccumulator, time_ms: u32, val_fixed: i32) void {
        const val_px = @as(f64, @floatFromInt(val_fixed)) / 256.0;
        if (self.has_last_axis_ms) {
            const dt_ms = time_ms -% self.last_axis_ms;
            if (dt_ms >= 2 and dt_ms <= 120) {
                const inst_v = val_px / (@as(f64, @floatFromInt(dt_ms)) / 1000.0);
                // Reset EMA on direction reversal so velocity never lags backwards.
                if ((self.vel_px_s > 0.0 and inst_v < 0.0) or (self.vel_px_s < 0.0 and inst_v > 0.0)) {
                    self.vel_px_s = inst_v;
                } else {
                    self.vel_px_s = self.vel_px_s * 0.55 + inst_v * 0.45;
                }
            } else if (dt_ms > 120) {
                self.vel_px_s = val_px / 0.016;
            }
        } else {
            self.vel_px_s = val_px / 0.016;
        }
        self.last_axis_ms = time_ms;
        self.has_last_axis_ms = true;
    }

    pub fn onFrame(self: *ScrollAccumulator) void {
        self.pending_axis_fixed = 0;
        self.has_pending_axis = false;
        self.axis_notches = 0;
        self.axis_v120 = 0;
    }

    /// Finger lifted (`wl_pointer.axis_stop`): launch kinetic coasting if finger speed exceeds threshold.
    /// Returns true if kinetic coasting started.
    pub fn onFingerStop(self: *ScrollAccumulator) bool {
        self.pending_axis_fixed = 0;
        self.has_pending_axis = false;
        self.axis_notches = 0;
        self.axis_v120 = 0;
        self.has_last_axis_ms = false;
        if (self.axis_src == 1 and @abs(self.vel_px_s) >= 180.0) {
            self.vel_px_s = std.math.clamp(self.vel_px_s, -6000.0, 6000.0);
            self.coasting = true;
            return true;
        }
        self.acc = 0.0;
        self.vel_px_s = 0.0;
        self.coasting = false;
        return false;
    }

    /// Advance kinetic coasting by `dt_s` seconds (e.g. 1/60 s) with macOS exponential decay.
    pub fn tickCoast(self: *ScrollAccumulator, dt_s: f64, cell_h_logical: f64) i32 {
        if (!self.coasting) return 0;
        const step_px: f64 = if (cell_h_logical >= 4.0) cell_h_logical else 12.0;
        const dx_px = self.vel_px_s * dt_s;
        const delta_lines = -(dx_px / step_px);
        self.acc += delta_lines;
        const whole: i32 = @intFromFloat(@trunc(self.acc));
        if (whole != 0) self.acc -= @as(f64, @floatFromInt(whole));
        // macOS NSScrollView-matched exponential decay (0.945 per 16.67ms frame)
        const decay = std.math.pow(f64, 0.945, dt_s / 0.0166667);
        self.vel_px_s *= decay;
        if (@abs(self.vel_px_s) < 24.0) {
            self.vel_px_s = 0.0;
            self.acc = 0.0;
            self.coasting = false;
        }
        return whole;
    }

    pub fn cancelCoast(self: *ScrollAccumulator) void {
        self.coasting = false;
        self.vel_px_s = 0.0;
        self.has_last_axis_ms = false;
        self.acc = 0.0;
    }

    pub fn onStop(self: *ScrollAccumulator) void {
        self.cancelCoast();
        self.pending_axis_fixed = 0;
        self.has_pending_axis = false;
        self.axis_notches = 0;
        self.axis_v120 = 0;
    }

    /// Accumulate a vertical `wl_pointer.axis` event (`val_fixed` in 24.8 logical px,
    /// negative = scroll up into history, positive = scroll down) and return signed
    /// scroll lines (positive = up into history, negative = down toward bottom).
    pub fn onAxis(self: *ScrollAccumulator, val_fixed: i32, cell_h_logical: f64) i32 {
        if (val_fixed == 0) return 0;
        const step_px: f64 = if (cell_h_logical >= 4.0) cell_h_logical else 12.0;
        var delta_lines: f64 = 0.0;
        if (self.axis_src == 0) {
            // Discrete mouse wheel: 3 lines per detent (120 v120 units or 1 discrete notch)
            if (self.axis_v120 != 0) {
                delta_lines = -(@as(f64, @floatFromInt(self.axis_v120)) / 120.0) * 3.0;
                self.axis_v120 = 0;
                self.axis_notches = 0;
            } else if (self.axis_notches != 0) {
                delta_lines = -@as(f64, @floatFromInt(self.axis_notches)) * 3.0;
                self.axis_notches = 0;
            } else {
                const val_px = @as(f64, @floatFromInt(val_fixed)) / 256.0;
                delta_lines = -(val_px / 15.0) * 3.0;
            }
        } else {
            // Touchpad / continuous scroll: smooth fractional line accumulator
            const val_px = @as(f64, @floatFromInt(val_fixed)) / 256.0;
            delta_lines = -(val_px / step_px);
        }

        // Discard stale opposite-direction fractional remainder on direction reversal
        if ((self.acc > 0.0 and delta_lines < 0.0) or (self.acc < 0.0 and delta_lines > 0.0)) {
            self.acc = 0.0;
        }
        self.acc += delta_lines;
        const whole: i32 = @intFromFloat(@trunc(self.acc));
        if (whole == 0) return 0;
        self.acc -= @as(f64, @floatFromInt(whole));
        return whole;
    }
};

pub const WaylandClient = struct {
    fd: i32 = -1,
    repeat_tfd: i32 = -1,
    coast_tfd: i32 = -1,
    next_id: u32 = 2,

    registry_id: u32 = 0,
    sync_cb_id: u32 = 0,
    sync_done: bool = false,
    /// The last tag request's wl_display.sync; its done means segel applied the tag.
    tag_sync_cb_id: u32 = 0,

    compositor_id: u32 = 0,
    shm_id: u32 = 0,
    xdg_wm_base_id: u32 = 0,
    tag_mgr_id: u32 = 0,
    frac_mgr_id: u32 = 0,
    cursor_shape_mgr_id: u32 = 0,
    cursor_shape_dev_id: u32 = 0,
    ptr_gestures_id: u32 = 0,
    gesture_hold_id: u32 = 0,
    ptr_enter_serial: u32 = 0,
    last_cursor_shape: u32 = 0,
    seat_id: u32 = 0,
    seat_ver: u32 = 1,
    keyboard_id: u32 = 0,
    pointer_id: u32 = 0,

    // Shared 1x1 dummy wl_shm buffer
    shm_fd: i32 = -1,
    shm_pool_id: u32 = 0,
    shm_buf_id: u32 = 0,

    // Active pane windows
    wins: [limits.panes_max]PaneWin = @splat(.{}),

    // Input focus & keyboard state
    kb_focus_pane: u32 = 0,
    ptr_focus_pane: u32 = 0,
    ptr_x_256: i32 = 0,
    ptr_y_256: i32 = 0,
    ptr_scroll: ScrollAccumulator = .{},
    ptr_selecting: bool = false,
    ptr_select_pane: u32 = 0,
    last_click_ms: u32 = 0,
    last_click_x_256: i32 = 0,
    last_click_y_256: i32 = 0,
    click_count: u8 = 0,
    mods: ModState = .{},
    phys_lshift: bool = false,
    phys_rshift: bool = false,
    phys_lctrl: bool = false,
    phys_rctrl: bool = false,
    phys_lalt: bool = false,
    phys_ralt: bool = false,
    phys_lsuper: bool = false,
    phys_rsuper: bool = false,
    repeat_rate: i32 = 30,
    repeat_delay_ms: i32 = 250,
    repeat_key: u32 = 0,
    repeat_pane: u32 = 0,

    // RX framing buffer
    rx_buf: [16384]u8 = undefined,
    rx_len: usize = 0,

    // Pending UI events ring. Never drops: configure/drag coalesce in place, and
    // `processRxBuffer`/`dispatch` stop decoding while fewer than `ev_reserve` slots are
    // free, leaving the rest in `rx_buf` or the socket until `popEvent` drains the ring.
    ev_queue: [ev_capacity]UiEvent = @splat(.none),
    ev_head: usize = 0,
    ev_len: usize = 0,

    pub fn connect() ?WaylandClient {
        const wl_disp = sys.getenv("WAYLAND_DISPLAY") orelse return null;
        if (wl_disp.len == 0) return null;
        var path_buf: [256]u8 = @splat(0);
        const path = if (wl_disp[0] == '/')
            wl_disp
        else blk: {
            const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse return null;
            break :blk std.fmt.bufPrint(&path_buf, "{s}/{s}", .{ xdg, wl_disp }) catch return null;
        };

        const fd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(fd_rc)) < 0) return null;
        const fd: i32 = @intCast(fd_rc);

        var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
        if (path.len >= addr.path.len) {
            _ = linux.close(fd);
            return null;
        }
        @memcpy(addr.path[0..path.len], path);
        if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
            _ = linux.close(fd);
            return null;
        }

        var self: WaylandClient = .{ .fd = fd };
        const tfd_rc = linux.timerfd_create(.MONOTONIC, .{ .NONBLOCK = true, .CLOEXEC = true });
        if (@as(isize, @bitCast(tfd_rc)) >= 0) {
            self.repeat_tfd = @intCast(tfd_rc);
        }
        const cfd_rc = linux.timerfd_create(.MONOTONIC, .{ .NONBLOCK = true, .CLOEXEC = true });
        if (@as(isize, @bitCast(cfd_rc)) >= 0) {
            self.coast_tfd = @intCast(cfd_rc);
        }

        // Request registry + initial roundtrip sync
        self.registry_id = self.allocId();
        self.sendWords(WL_DISPLAY_ID, 1, &.{self.registry_id}); // get_registry
        self.sync_cb_id = self.allocId();
        self.sendWords(WL_DISPLAY_ID, 0, &.{self.sync_cb_id}); // sync

        // Pump for up to 500ms waiting for globals
        var tries: usize = 0;
        while (!self.sync_done and tries < 50) : (tries += 1) {
            var pfd = [_]linux.pollfd{.{ .fd = self.fd, .events = linux.POLL.IN, .revents = 0 }};
            const prc = linux.poll(&pfd, 1, 10);
            if (@as(isize, @bitCast(prc)) > 0) {
                self.dispatch();
            }
        }

        if (self.compositor_id == 0 or self.shm_id == 0 or self.xdg_wm_base_id == 0) {
            self.deinit();
            return null;
        }

        // Second short sync so wl_seat.capabilities arrives before window creation
        self.sync_done = false;
        self.sync_cb_id = self.allocId();
        self.sendWords(WL_DISPLAY_ID, 0, &.{self.sync_cb_id});
        tries = 0;
        while (!self.sync_done and tries < 20) : (tries += 1) {
            var pfd = [_]linux.pollfd{.{ .fd = self.fd, .events = linux.POLL.IN, .revents = 0 }};
            if (@as(isize, @bitCast(linux.poll(&pfd, 1, 5))) > 0) self.dispatch();
        }

        self.initDummyShmBuffer();
        return self;
    }

    pub fn deinit(self: *WaylandClient) void {
        if (self.repeat_tfd >= 0) _ = linux.close(self.repeat_tfd);
        if (self.coast_tfd >= 0) _ = linux.close(self.coast_tfd);
        if (self.shm_fd >= 0) _ = linux.close(self.shm_fd);
        if (self.fd >= 0) _ = linux.close(self.fd);
        self.fd = -1;
        self.repeat_tfd = -1;
        self.coast_tfd = -1;
        self.shm_fd = -1;
    }

    fn allocId(self: *WaylandClient) u32 {
        const id = self.next_id;
        self.next_id += 1;
        return id;
    }

    pub const ev_capacity = 1024;
    /// Most events one Wayland message can queue (wl_keyboard.enter: leave + focus).
    const ev_reserve = 8;

    fn evSlot(self: *WaylandClient, i: usize) *UiEvent {
        return &self.ev_queue[(self.ev_head + i) % ev_capacity];
    }

    pub fn pendingEvents(self: *const WaylandClient) usize {
        return self.ev_len;
    }

    fn evRoom(self: *const WaylandClient) bool {
        return ev_capacity - self.ev_len >= ev_reserve;
    }

    fn pushEvent(self: *WaylandClient, ev: UiEvent) void {
        // Coalesce: a pane's newer size supersedes its queued one (keeping first_map);
        // consecutive drags on one pane merge to the latest point.
        switch (ev) {
            .configure => |c| {
                for (0..self.ev_len) |i| {
                    const slot = self.evSlot(i);
                    if (slot.* == .configure and slot.configure.pane_id == c.pane_id) {
                        const first = slot.configure.first_map or c.first_map;
                        slot.configure = c;
                        slot.configure.first_map = first;
                        return;
                    }
                }
            },
            .mouse_sel => |m| if (m.kind == .drag and self.ev_len > 0) {
                const last = self.evSlot(self.ev_len - 1);
                if (last.* == .mouse_sel and last.mouse_sel.kind == .drag and last.mouse_sel.pane_id == m.pane_id) {
                    last.mouse_sel = m;
                    return;
                }
            },
            else => {},
        }
        // Backpressure keeps `ev_reserve` slots free, so this only trips if one message
        // queues more than that; never overwrite a queued event.
        if (self.ev_len >= ev_capacity) return;
        self.evSlot(self.ev_len).* = ev;
        self.ev_len += 1;
    }

    pub fn popEvent(self: *WaylandClient) ?UiEvent {
        // Decode messages held back by backpressure once the ring has drained.
        if (self.ev_len == 0 and self.rx_len > 0) self.processRxBuffer();
        if (self.ev_len == 0) return null;
        const ev = self.ev_queue[self.ev_head];
        self.ev_head = (self.ev_head + 1) % ev_capacity;
        self.ev_len -= 1;
        return ev;
    }

    fn writeRaw(self: *WaylandClient, bytes: []const u8, opt_fd: ?i32) void {
        if (self.fd < 0 or bytes.len == 0) return;
        if (opt_fd) |pass_fd| {
            var iov = [_]std.posix.iovec_const{.{ .base = bytes.ptr, .len = bytes.len }};
            var cmsg_buf: [24]u8 align(@alignOf(usize)) = @splat(0);
            const hdr_len = @sizeOf(usize) + 2 * @sizeOf(c_int);
            const data_len = @sizeOf(i32);
            const cmsg_len = hdr_len + data_len;
            const len_field: usize = cmsg_len;
            const level_field: c_int = 1; // SOL_SOCKET
            const type_field: c_int = 1; // SCM_RIGHTS
            @memcpy(cmsg_buf[0..@sizeOf(usize)], std.mem.asBytes(&len_field));
            @memcpy(cmsg_buf[@sizeOf(usize) .. @sizeOf(usize) + @sizeOf(c_int)], std.mem.asBytes(&level_field));
            @memcpy(cmsg_buf[@sizeOf(usize) + @sizeOf(c_int) .. hdr_len], std.mem.asBytes(&type_field));
            @memcpy(cmsg_buf[hdr_len .. hdr_len + 4], std.mem.asBytes(&pass_fd));

            const msg: linux.msghdr_const = .{
                .name = null,
                .namelen = 0,
                .iov = &iov,
                .iovlen = 1,
                .control = &cmsg_buf,
                .controllen = cmsg_len,
                .flags = 0,
            };
            _ = linux.sendmsg(self.fd, &msg, linux.MSG.NOSIGNAL);
            return;
        }
        var off: usize = 0;
        var tries: usize = 0;
        while (off < bytes.len and tries < 32) : (tries += 1) {
            const rc = linux.sendto(self.fd, bytes[off..].ptr, bytes.len - off, linux.MSG.NOSIGNAL, null, 0);
            const s: isize = @bitCast(rc);
            if (s > 0) {
                off += @intCast(s);
            } else if (linux.errno(rc) == .AGAIN) {
                var pfd = [_]linux.pollfd{.{ .fd = self.fd, .events = linux.POLL.OUT, .revents = 0 }};
                _ = linux.poll(&pfd, 1, 5);
            } else {
                break;
            }
        }
    }

    fn sendWords(self: *WaylandClient, obj: u32, opcode: u16, words: []const u32) void {
        var buf: [256]u32 = undefined;
        const total_words = 2 + words.len;
        if (total_words > buf.len) return;
        const total_bytes: u32 = @intCast(total_words * 4);
        buf[0] = obj;
        buf[1] = (total_bytes << 16) | opcode;
        for (words, 0..) |w, i| buf[2 + i] = w;
        self.writeRaw(std.mem.sliceAsBytes(buf[0..total_words]), null);
    }

    fn sendWordsWithFd(self: *WaylandClient, obj: u32, opcode: u16, words: []const u32, fd: i32) void {
        var buf: [64]u32 = undefined;
        const total_words = 2 + words.len;
        const total_bytes: u32 = @intCast(total_words * 4);
        buf[0] = obj;
        buf[1] = (total_bytes << 16) | opcode;
        for (words, 0..) |w, i| buf[2 + i] = w;
        self.writeRaw(std.mem.sliceAsBytes(buf[0..total_words]), fd);
    }

    fn appendWlString(out: []u8, pos: *usize, s: []const u8) bool {
        const slen: u32 = @intCast(s.len + 1);
        const padded = (slen + 3) & ~@as(u32, 3);
        if (pos.* + 4 + padded > out.len) return false;
        @memcpy(out[pos.* .. pos.* + 4], std.mem.asBytes(&slen));
        pos.* += 4;
        @memcpy(out[pos.* .. pos.* + s.len], s);
        @memset(out[pos.* + s.len .. pos.* + padded], 0);
        pos.* += padded;
        return true;
    }

    fn sendBind(self: *WaylandClient, name: u32, iface: []const u8, version: u32, new_id: u32) void {
        var buf: [256]u8 = @splat(0);
        var pos: usize = 8;
        @memcpy(buf[pos .. pos + 4], std.mem.asBytes(&name));
        pos += 4;
        if (!appendWlString(&buf, &pos, iface)) return;
        @memcpy(buf[pos .. pos + 4], std.mem.asBytes(&version));
        pos += 4;
        @memcpy(buf[pos .. pos + 4], std.mem.asBytes(&new_id));
        pos += 4;
        const hdr_w1: u32 = (@as(u32, @intCast(pos)) << 16) | 0; // wl_registry.bind = 0
        @memcpy(buf[0..4], std.mem.asBytes(&self.registry_id));
        @memcpy(buf[4..8], std.mem.asBytes(&hdr_w1));
        self.writeRaw(buf[0..pos], null);
    }

    fn sendObjString(self: *WaylandClient, obj: u32, opcode: u16, s: []const u8) void {
        var buf: [512]u8 = @splat(0);
        var pos: usize = 8;
        if (!appendWlString(&buf, &pos, s)) return;
        const hdr_w1: u32 = (@as(u32, @intCast(pos)) << 16) | opcode;
        @memcpy(buf[0..4], std.mem.asBytes(&obj));
        @memcpy(buf[4..8], std.mem.asBytes(&hdr_w1));
        self.writeRaw(buf[0..pos], null);
    }

    fn sendObjU32String(self: *WaylandClient, obj: u32, opcode: u16, arg_obj: u32, s: []const u8) void {
        var buf: [512]u8 = @splat(0);
        var pos: usize = 8;
        @memcpy(buf[pos .. pos + 4], std.mem.asBytes(&arg_obj));
        pos += 4;
        if (!appendWlString(&buf, &pos, s)) return;
        const hdr_w1: u32 = (@as(u32, @intCast(pos)) << 16) | opcode;
        @memcpy(buf[0..4], std.mem.asBytes(&obj));
        @memcpy(buf[4..8], std.mem.asBytes(&hdr_w1));
        self.writeRaw(buf[0..pos], null);
    }

    fn initDummyShmBuffer(self: *WaylandClient) void {
        const fd_rc = linux.memfd_create("kaj-shm-1x1", linux.MFD.CLOEXEC);
        if (@as(isize, @bitCast(fd_rc)) < 0) return;
        self.shm_fd = @intCast(fd_rc);
        _ = linux.ftruncate(self.shm_fd, 4);
        const px: u32 = 0x8C1E1E2E; // ARGB8888 Catppuccin Mocha 55% alpha
        _ = linux.pwrite(self.shm_fd, std.mem.asBytes(&px).ptr, 4, 0);

        self.shm_pool_id = self.allocId();
        self.sendWordsWithFd(self.shm_id, 0, &.{ self.shm_pool_id, 4 }, self.shm_fd); // wl_shm.create_pool
        self.shm_buf_id = self.allocId();
        // wl_shm_pool.create_buffer(id, offset=0, width=1, height=1, stride=4, format=ARGB8888(0))
        self.sendWords(self.shm_pool_id, 0, &.{ self.shm_buf_id, 0, 1, 1, 4, 0 });
    }

    pub fn createWindow(self: *WaylandClient, pane_id: u32, title: []const u8, kind: WindowKind) ?u32 {
        if (self.fd < 0 or self.compositor_id == 0 or self.xdg_wm_base_id == 0) return null;
        for (&self.wins) |*w| {
            if (!w.used) {
                const surf_id = self.allocId();
                const xdg_surf_id = self.allocId();
                const top_id = self.allocId();
                const frac_id: u32 = if (self.frac_mgr_id != 0) self.allocId() else 0;

                w.* = .{
                    .used = true,
                    .grouped = kind == .grouped,
                    .pane_id = pane_id,
                    .surface_id = surf_id,
                    .xdg_surface_id = xdg_surf_id,
                    .toplevel_id = top_id,
                    .frac_scale_id = frac_id,
                };

                self.sendWords(self.compositor_id, 0, &.{surf_id}); // create_surface
                self.sendWords(self.xdg_wm_base_id, 2, &.{ xdg_surf_id, surf_id }); // get_xdg_surface
                self.sendWords(xdg_surf_id, 1, &.{top_id}); // get_toplevel
                if (frac_id != 0) {
                    self.sendWords(self.frac_mgr_id, 1, &.{ frac_id, surf_id }); // get_fractional_scale
                }
                var app_buf: [48]u8 = undefined;
                const own_app_id = switch (kind) {
                    .grouped => "",
                    .standalone => |app_id| app_id,
                };
                self.sendObjString(top_id, 3, if (own_app_id.len > 0) own_app_id else profile.appId(&app_buf, profile.name()));
                self.sendObjString(top_id, 2, if (title.len > 0) title else "kaj"); // set_title

                if (self.tag_mgr_id != 0) {
                    var tag_buf: [32]u8 = undefined;
                    const tag = std.fmt.bufPrint(&tag_buf, "kaj-pane-{d}", .{pane_id}) catch "kaj-pane-0";
                    self.sendObjU32String(self.tag_mgr_id, 1, top_id, tag); // set_toplevel_tag
                }
                self.sendWords(surf_id, 6, &.{}); // wl_surface.commit (initial empty commit)
                return surf_id;
            }
        }
        return null;
    }

    pub fn reassertTag(self: *WaylandClient, pane_id: u32) void {
        if (self.fd < 0) return;
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                var tag_buf: [32]u8 = undefined;
                const tag = std.fmt.bufPrint(&tag_buf, "kaj-pane-{d}", .{pane_id}) catch return;
                if (self.tag_mgr_id != 0) {
                    self.sendObjU32String(self.tag_mgr_id, 1, w.toplevel_id, tag);
                } else {
                    self.sendObjString(w.toplevel_id, 2, tag);
                }
                self.sendWords(w.surface_id, 6, &.{});
                // The sync only tells Kaj when to reconcile the tab group.
                if (!w.grouped) return;
                // The reconcile goes over segel's ctl socket, unordered with this
                // connection: without the sync a pair mapped under load was tiled beside.
                self.tag_sync_cb_id = self.allocId();
                self.sendWords(WL_DISPLAY_ID, 0, &.{self.tag_sync_cb_id});
                return;
            }
        }
    }

    pub fn setTitle(self: *WaylandClient, pane_id: u32, title: []const u8) void {
        if (self.fd < 0 or title.len == 0) return;
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                self.sendObjString(w.toplevel_id, 2, title);
                return;
            }
        }
    }

    pub fn destroyWindow(self: *WaylandClient, pane_id: u32) void {
        if (self.fd < 0) return;
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                if (w.frac_scale_id != 0) self.sendWords(w.frac_scale_id, 0, &.{});
                self.sendWords(w.toplevel_id, 0, &.{}); // destroy
                self.sendWords(w.xdg_surface_id, 0, &.{}); // destroy
                self.sendWords(w.surface_id, 0, &.{}); // destroy
                if (self.kb_focus_pane == pane_id) {
                    self.kb_focus_pane = 0;
                    self.disarmRepeat();
                }
                if (self.ptr_focus_pane == pane_id) self.ptr_focus_pane = 0;
                if (self.ptr_select_pane == pane_id) {
                    self.ptr_select_pane = 0;
                    self.ptr_selecting = false;
                }
                w.* = .{};
                return;
            }
        }
    }

    fn armRepeat(self: *WaylandClient, pane_id: u32, keycode: u32) void {
        if (self.repeat_tfd < 0 or self.repeat_rate <= 0) return;
        self.repeat_pane = pane_id;
        self.repeat_key = keycode;
        const delay_ms: i64 = @max(self.repeat_delay_ms, 50);
        const interval_ns: i64 = @divTrunc(1_000_000_000, @max(self.repeat_rate, 1));
        const its: linux.itimerspec = .{
            .it_value = .{ .sec = @divTrunc(delay_ms, 1000), .nsec = @rem(delay_ms, 1000) * 1_000_000 },
            .it_interval = .{ .sec = @divTrunc(interval_ns, 1_000_000_000), .nsec = @rem(interval_ns, 1_000_000_000) },
        };
        _ = linux.timerfd_settime(self.repeat_tfd, .{}, &its, null);
    }

    fn disarmRepeat(self: *WaylandClient) void {
        self.repeat_key = 0;
        if (self.repeat_tfd < 0) return;
        const zero: linux.itimerspec = .{
            .it_value = .{ .sec = 0, .nsec = 0 },
            .it_interval = .{ .sec = 0, .nsec = 0 },
        };
        _ = linux.timerfd_settime(self.repeat_tfd, .{}, &zero, null);
    }

    pub fn handleRepeatTimer(self: *WaylandClient) void {
        if (self.repeat_tfd < 0) return;
        var expirations: u64 = 0;
        const rc = linux.read(self.repeat_tfd, std.mem.asBytes(&expirations), 8);
        if (@as(isize, @bitCast(rc)) <= 0 or self.repeat_key == 0 or self.repeat_pane == 0) return;
        if (self.kb_focus_pane != self.repeat_pane) {
            self.disarmRepeat();
            return;
        }
        self.emitKey(self.repeat_pane, self.repeat_key);
    }

    fn armCoast(self: *WaylandClient) void {
        if (self.coast_tfd < 0) return;
        // 60 Hz kinetic coast tick (~16.67 ms)
        const its: linux.itimerspec = .{
            .it_value = .{ .sec = 0, .nsec = 16_666_667 },
            .it_interval = .{ .sec = 0, .nsec = 16_666_667 },
        };
        _ = linux.timerfd_settime(self.coast_tfd, .{}, &its, null);
    }

    fn disarmCoast(self: *WaylandClient) void {
        self.ptr_scroll.cancelCoast();
        if (self.coast_tfd < 0) return;
        const zero: linux.itimerspec = .{
            .it_value = .{ .sec = 0, .nsec = 0 },
            .it_interval = .{ .sec = 0, .nsec = 0 },
        };
        _ = linux.timerfd_settime(self.coast_tfd, .{}, &zero, null);
    }

    pub fn handleCoastTimer(self: *WaylandClient) void {
        if (self.coast_tfd < 0) return;
        var expirations: u64 = 0;
        const rc = linux.read(self.coast_tfd, std.mem.asBytes(&expirations), 8);
        if (@as(isize, @bitCast(rc)) <= 0 or !self.ptr_scroll.coasting or self.ptr_focus_pane == 0) {
            self.disarmCoast();
            return;
        }
        const steps = @min(expirations, 4);
        var total_lines: i32 = 0;
        var i: u64 = 0;
        while (i < steps and self.ptr_scroll.coasting) : (i += 1) {
            total_lines +|= self.ptr_scroll.tickCoast(0.0166667, 12.0);
        }
        if (total_lines != 0) {
            self.pushEvent(.{ .scroll = .{
                .pane_id = self.ptr_focus_pane,
                .lines = total_lines,
                .x_256 = self.ptr_x_256,
                .y_256 = self.ptr_y_256,
            } });
        }
        if (!self.ptr_scroll.coasting) self.disarmCoast();
    }

    pub fn syncPaneKeyMode(self: *WaylandClient, pane_id: u32, kitty_kb_flags: u8, mode_app_cursor: bool) void {
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                w.kitty_kb_flags = kitty_kb_flags;
                w.mode_app_cursor = mode_app_cursor;
                return;
            }
        }
    }

    /// Sync TUI mouse-tracking state so the macOS cursor switches cleanly between
    /// I-beam (`text` = 9) over terminal text and default arrow (`default` = 1) in mouse-reporting TUIs.
    pub fn syncPaneMouseMode(self: *WaylandClient, pane_id: u32, mouse_track: bool) void {
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                if (w.mode_mouse_track != mouse_track) {
                    w.mode_mouse_track = mouse_track;
                    if (self.ptr_focus_pane == pane_id) self.applyCursorShape(mouse_track);
                }
                return;
            }
        }
    }

    fn ensurePointerExtensions(self: *WaylandClient) void {
        if (self.pointer_id == 0) return;
        if (self.cursor_shape_mgr_id != 0 and self.cursor_shape_dev_id == 0) {
            self.cursor_shape_dev_id = self.allocId();
            // wp_cursor_shape_manager_v1.get_pointer(cursor_shape_device, pointer) = opcode 1
            self.sendWords(self.cursor_shape_mgr_id, 1, &.{ self.cursor_shape_dev_id, self.pointer_id });
        }
        if (self.ptr_gestures_id != 0 and self.gesture_hold_id == 0) {
            self.gesture_hold_id = self.allocId();
            // zwp_pointer_gestures_v1.get_hold_gesture(id, pointer) = opcode 3
            self.sendWords(self.ptr_gestures_id, 3, &.{ self.gesture_hold_id, self.pointer_id });
        }
    }

    fn applyCursorShape(self: *WaylandClient, mouse_track: bool) void {
        if (self.cursor_shape_dev_id == 0 or self.ptr_enter_serial == 0) return;
        const shape: u32 = if (mouse_track) 1 else 9; // 1=default arrow, 9=text I-beam
        if (shape == self.last_cursor_shape) return;
        self.last_cursor_shape = shape;
        // wp_cursor_shape_device_v1.set_shape(serial, shape) = opcode 1
        self.sendWords(self.cursor_shape_dev_id, 1, &.{ self.ptr_enter_serial, shape });
    }

    fn emitKey(self: *WaylandClient, pane_id: u32, keycode: u32) void {
        var kflags: u8 = 0;
        var app_cur = false;
        for (&self.wins) |*w| {
            if (w.used and w.pane_id == pane_id) {
                kflags = w.kitty_kb_flags;
                app_cur = w.mode_app_cursor;
                break;
            }
        }
        switch (translateKey(keycode, self.mods, kflags, app_cur)) {
            .none => {},
            .bytes => |b| {
                if (b.len > 0) self.pushEvent(.{ .input = .{ .pane_id = pane_id, .data = b.buf, .len = b.len } });
            },
            .action => |kind| self.pushEvent(.{ .action = .{ .pane_id = pane_id, .kind = kind } }),
            .scroll => |lines| self.pushEvent(.{ .scroll = .{ .pane_id = pane_id, .lines = lines } }),
        }
    }

    /// Non-blocking read & dispatch of all queued Wayland events (safely closing any SCM_RIGHTS fds).
    pub fn dispatch(self: *WaylandClient) void {
        if (self.fd < 0) return;
        var rounds: usize = 0;
        while (rounds < 16) : (rounds += 1) {
            // Decode what is already buffered first; leave the rest in the socket while the
            // ring is nearly full (poll stays readable, so the next loop picks it up).
            self.processRxBuffer();
            if (!self.evRoom()) break;
            if (self.rx_len >= self.rx_buf.len) break;
            var iov = [_]std.posix.iovec{.{ .base = self.rx_buf[self.rx_len..].ptr, .len = self.rx_buf.len - self.rx_len }};
            var cmsg_buf: [256]u8 align(@alignOf(usize)) = @splat(0);
            var msg: linux.msghdr = .{
                .name = null,
                .namelen = 0,
                .iov = &iov,
                .iovlen = 1,
                .control = &cmsg_buf,
                .controllen = cmsg_buf.len,
                .flags = 0,
            };
            const rc = linux.recvmsg(self.fd, &msg, linux.MSG.DONTWAIT | linux.MSG.CMSG_CLOEXEC);
            const s: isize = @bitCast(rc);
            if (s <= 0) {
                if (s == 0 or (s < 0 and linux.errno(rc) != .AGAIN and linux.errno(rc) != .INTR)) {
                    // Compositor disconnected
                    self.deinit();
                }
                break;
            }
            // Close any received fds (e.g. wl_keyboard.keymap fd) so we never leak descriptors
            self.closeReceivedFds(&cmsg_buf, msg.controllen);
            self.rx_len += @intCast(s);
            self.processRxBuffer();
        }
    }

    fn closeReceivedFds(_: *WaylandClient, cmsg_buf: []const u8, controllen: usize) void {
        const hdr_len = @sizeOf(usize) + 2 * @sizeOf(c_int);
        const align_sz: usize = @sizeOf(usize);
        var off: usize = 0;
        while (off + hdr_len <= controllen and off + hdr_len <= cmsg_buf.len) {
            var cmsg_len: usize = 0;
            var level: c_int = 0;
            var typ: c_int = 0;
            @memcpy(std.mem.asBytes(&cmsg_len), cmsg_buf[off .. off + @sizeOf(usize)]);
            @memcpy(std.mem.asBytes(&level), cmsg_buf[off + @sizeOf(usize) .. off + @sizeOf(usize) + @sizeOf(c_int)]);
            @memcpy(std.mem.asBytes(&typ), cmsg_buf[off + @sizeOf(usize) + @sizeOf(c_int) .. off + hdr_len]);
            if (cmsg_len < hdr_len) break;
            if (level == 1 and typ == 1) { // SOL_SOCKET, SCM_RIGHTS
                var p = off + hdr_len;
                const end = @min(off + cmsg_len, controllen);
                while (p + 4 <= end) : (p += 4) {
                    var fd: i32 = -1;
                    @memcpy(std.mem.asBytes(&fd), cmsg_buf[p .. p + 4]);
                    if (fd >= 0) _ = linux.close(fd);
                }
            }
            const step = (cmsg_len + align_sz - 1) & ~(align_sz - 1);
            if (step == 0) break;
            off += step;
        }
    }

    fn readU32(bytes: []const u8, off: usize) u32 {
        var v: u32 = 0;
        @memcpy(std.mem.asBytes(&v), bytes[off .. off + 4]);
        return v;
    }

    fn readI32(bytes: []const u8, off: usize) i32 {
        return @bitCast(readU32(bytes, off));
    }

    fn processRxBuffer(self: *WaylandClient) void {
        var off: usize = 0;
        while (off + 8 <= self.rx_len and self.evRoom()) {
            const obj = readU32(&self.rx_buf, off);
            const w1 = readU32(&self.rx_buf, off + 4);
            const size: usize = w1 >> 16;
            const opcode: u16 = @truncate(w1 & 0xFFFF);
            if (size < 8) {
                self.rx_len = 0;
                return;
            }
            if (off + size > self.rx_len) break;
            self.handleEvent(obj, opcode, self.rx_buf[off + 8 .. off + size]);
            off += size;
        }
        if (off > 0) {
            const rem = self.rx_len - off;
            if (rem > 0) std.mem.copyForwards(u8, self.rx_buf[0..rem], self.rx_buf[off..self.rx_len]);
            self.rx_len = rem;
        }
    }

    /// Forget keyboard focus, held modifiers and key repeat (wl_keyboard.leave, or the
    /// keyboard itself going away).
    fn dropKeyboardFocus(self: *WaylandClient) void {
        self.mods = .{};
        self.phys_lshift = false;
        self.phys_rshift = false;
        self.phys_lctrl = false;
        self.phys_rctrl = false;
        self.phys_lalt = false;
        self.phys_ralt = false;
        self.phys_lsuper = false;
        self.phys_rsuper = false;
        if (self.kb_focus_pane != 0) {
            const prev = self.kb_focus_pane;
            self.kb_focus_pane = 0;
            self.disarmRepeat();
            self.pushEvent(.{ .focus = .{ .pane_id = prev, .focused = false } });
        }
    }

    fn findWinBySurface(self: *WaylandClient, surf_id: u32) ?*PaneWin {
        for (&self.wins) |*w| if (w.used and w.surface_id == surf_id) return w;
        return null;
    }

    fn handleEvent(self: *WaylandClient, obj: u32, opcode: u16, body: []const u8) void {
        if (obj == self.sync_cb_id and opcode == 0) {
            self.sync_done = true;
            self.sync_cb_id = 0;
            return;
        }
        if (obj != 0 and obj == self.tag_sync_cb_id and opcode == 0) {
            self.tag_sync_cb_id = 0;
            self.pushEvent(.tags_synced);
            return;
        }
        if (obj == self.registry_id and opcode == 0 and body.len >= 12) {
            // wl_registry.global(name, interface_str, version)
            const name = readU32(body, 0);
            const slen = readU32(body, 4);
            const padded = (slen + 3) & ~@as(u32, 3);
            if (slen == 0 or 8 + padded + 4 > body.len) return;
            const iface = body[8 .. 8 + slen - 1];
            const ver = readU32(body, 8 + padded);

            if (std.mem.eql(u8, iface, "wl_compositor") and self.compositor_id == 0) {
                self.compositor_id = self.allocId();
                self.sendBind(name, iface, @min(ver, 4), self.compositor_id);
            } else if (std.mem.eql(u8, iface, "wl_shm") and self.shm_id == 0) {
                self.shm_id = self.allocId();
                self.sendBind(name, iface, 1, self.shm_id);
            } else if (std.mem.eql(u8, iface, "xdg_wm_base") and self.xdg_wm_base_id == 0) {
                self.xdg_wm_base_id = self.allocId();
                self.sendBind(name, iface, @min(ver, 2), self.xdg_wm_base_id);
            } else if (std.mem.eql(u8, iface, "xdg_toplevel_tag_manager_v1") and self.tag_mgr_id == 0) {
                self.tag_mgr_id = self.allocId();
                self.sendBind(name, iface, 1, self.tag_mgr_id);
            } else if (std.mem.eql(u8, iface, "wp_fractional_scale_manager_v1") and self.frac_mgr_id == 0) {
                self.frac_mgr_id = self.allocId();
                self.sendBind(name, iface, 1, self.frac_mgr_id);
            } else if (std.mem.eql(u8, iface, "wp_cursor_shape_manager_v1") and self.cursor_shape_mgr_id == 0) {
                self.cursor_shape_mgr_id = self.allocId();
                self.sendBind(name, iface, 1, self.cursor_shape_mgr_id);
                self.ensurePointerExtensions();
            } else if (std.mem.eql(u8, iface, "zwp_pointer_gestures_v1") and self.ptr_gestures_id == 0 and ver >= 3) {
                self.ptr_gestures_id = self.allocId();
                self.sendBind(name, iface, 3, self.ptr_gestures_id);
                self.ensurePointerExtensions();
            } else if (std.mem.eql(u8, iface, "wl_seat") and self.seat_id == 0) {
                self.seat_id = self.allocId();
                self.seat_ver = @min(ver, 9);
                self.sendBind(name, iface, self.seat_ver, self.seat_id);
            }
            return;
        }
        if (obj == self.xdg_wm_base_id and opcode == 0 and body.len >= 4) {
            // xdg_wm_base.ping(serial) -> pong(serial)
            const serial = readU32(body, 0);
            self.sendWords(self.xdg_wm_base_id, 3, &.{serial});
            return;
        }
        if (obj == self.seat_id and opcode == 0 and body.len >= 4) {
            // wl_seat.capabilities(caps)
            // A capability that goes away takes its object with it: wlroots destroys our
            // wl_keyboard when segel drops the last keyboard (e.g. across a VT switch), so
            // release it and ask for a fresh one when the capability returns.
            // lifecycle_core.malm's seat-plan decides; LifecycleMachine proves a
            // returning capability always ends with a bound object.
            const plan = lifecycle.seat_plan(self.keyboard_id != 0, self.pointer_id != 0, readU32(body, 0) & 3);
            if ((plan & lifecycle.seat_get_keyboard) != 0) {
                self.keyboard_id = self.allocId();
                self.sendWords(self.seat_id, 1, &.{self.keyboard_id}); // get_keyboard
            }
            if ((plan & lifecycle.seat_release_keyboard) != 0) {
                if (self.seat_ver >= 3) self.sendWords(self.keyboard_id, 0, &.{}); // wl_keyboard.release
                self.keyboard_id = 0;
                self.dropKeyboardFocus();
            }
            if ((plan & lifecycle.seat_get_pointer) != 0) {
                self.pointer_id = self.allocId();
                self.sendWords(self.seat_id, 0, &.{self.pointer_id}); // get_pointer
                self.ensurePointerExtensions();
            }
            if ((plan & lifecycle.seat_release_pointer) != 0) {
                if (self.cursor_shape_dev_id != 0) {
                    self.sendWords(self.cursor_shape_dev_id, 0, &.{}); // destroy
                    self.cursor_shape_dev_id = 0;
                }
                if (self.gesture_hold_id != 0) {
                    self.sendWords(self.gesture_hold_id, 0, &.{}); // destroy
                    self.gesture_hold_id = 0;
                }
                if (self.seat_ver >= 3) self.sendWords(self.pointer_id, 1, &.{}); // wl_pointer.release
                self.pointer_id = 0;
                self.ptr_enter_serial = 0;
                self.last_cursor_shape = 0;
                self.ptr_focus_pane = 0;
                self.ptr_selecting = false;
                self.ptr_select_pane = 0;
                self.ptr_scroll.onStop();
            }
            return;
        }
        if (obj == self.keyboard_id) {
            switch (opcode) {
                1 => { // enter(serial, surface, keys)
                    if (body.len >= 8) {
                        const surf = readU32(body, 4);
                        if (self.findWinBySurface(surf)) |w| {
                            self.kb_focus_pane = w.pane_id;
                            self.pushEvent(.{ .focus = .{ .pane_id = w.pane_id, .focused = true } });
                        }
                    }
                },
                2 => self.dropKeyboardFocus(), // leave(serial, surface)
                3 => { // key(serial, time, key, state)
                    if (body.len >= 16) {
                        const keycode = readU32(body, 8);
                        const state = readU32(body, 12); // 0=released, 1=pressed
                        const pressed = (state == 1);
                        self.updatePhysicalMod(keycode, pressed);
                        if (pressed) {
                            self.disarmCoast();
                            if (self.kb_focus_pane != 0 and !isModifierKey(keycode)) {
                                self.emitKey(self.kb_focus_pane, keycode);
                                self.armRepeat(self.kb_focus_pane, keycode);
                            }
                        } else if (keycode == self.repeat_key) {
                            self.disarmRepeat();
                        }
                    }
                },
                4 => { // modifiers(serial, depressed, latched, locked, group)
                    if (body.len >= 16) {
                        const dep = readU32(body, 4);
                        const lock = readU32(body, 12);
                        // Standard XKB mod bits: bit 0=Shift, 1=Lock/Caps, 2=Ctrl, 3=Alt/Mod1, 6=Super/Mod4
                        self.mods.shift = ((dep & 1) != 0) or self.phys_lshift or self.phys_rshift;
                        self.mods.caps = (lock & 2) != 0;
                        self.mods.ctrl = ((dep & 4) != 0) or self.phys_lctrl or self.phys_rctrl;
                        self.mods.alt = ((dep & 8) != 0) or self.phys_lalt or self.phys_ralt;
                        self.mods.super = ((dep & 64) != 0) or self.phys_lsuper or self.phys_rsuper;
                    }
                },
                5 => { // repeat_info(rate, delay)
                    if (body.len >= 8) {
                        self.repeat_rate = readI32(body, 0);
                        self.repeat_delay_ms = readI32(body, 4);
                    }
                },
                else => {},
            }
            return;
        }
        if (obj == self.gesture_hold_id and self.gesture_hold_id != 0) {
            // zwp_pointer_gesture_hold_v1.begin (opcode 0): fingers landed on trackpad -> cancel coast immediately!
            if (opcode == 0) self.disarmCoast();
            return;
        }
        if (obj == self.pointer_id) {
            switch (opcode) {
                0 => { // enter(serial, surface, sx, sy)
                    if (body.len >= 8) {
                        self.ptr_enter_serial = readU32(body, 0);
                        self.last_cursor_shape = 0;
                        if (self.findWinBySurface(readU32(body, 4))) |w| {
                            self.ptr_focus_pane = w.pane_id;
                            self.applyCursorShape(w.mode_mouse_track);
                        }
                        if (body.len >= 16) {
                            self.ptr_x_256 = readI32(body, 8);
                            self.ptr_y_256 = readI32(body, 12);
                        }
                    }
                },
                1 => { // leave
                    self.ptr_focus_pane = 0;
                    self.ptr_enter_serial = 0;
                    self.last_cursor_shape = 0;
                    self.disarmCoast();
                    self.ptr_scroll.onStop();
                },
                2 => { // motion(time, sx, sy)
                    if (body.len >= 12) {
                        self.ptr_x_256 = readI32(body, 4);
                        self.ptr_y_256 = readI32(body, 8);
                        if (self.ptr_selecting and self.ptr_select_pane != 0) {
                            self.pushEvent(.{ .mouse_sel = .{
                                .pane_id = self.ptr_select_pane,
                                .kind = .drag,
                                .x_256 = self.ptr_x_256,
                                .y_256 = self.ptr_y_256,
                                .clicks = self.click_count,
                            } });
                        }
                    }
                },
                3 => { // button(serial, time, button, state)
                    if (body.len >= 16) {
                        const time_ms = readU32(body, 4);
                        const button = readU32(body, 8);
                        const state = readU32(body, 12);
                        const BTN_LEFT: u32 = 0x110;
                        if (button == BTN_LEFT) {
                            if (state == 1 and self.ptr_focus_pane != 0) {
                                const dt = time_ms -% self.last_click_ms;
                                const dx = @abs(self.ptr_x_256 - self.last_click_x_256);
                                const dy = @abs(self.ptr_y_256 - self.last_click_y_256);
                                if (self.click_count > 0 and dt <= 500 and dx <= 8 * 256 and dy <= 8 * 256) {
                                    self.click_count = (self.click_count % 3) + 1;
                                } else {
                                    self.click_count = 1;
                                }
                                self.last_click_ms = time_ms;
                                self.last_click_x_256 = self.ptr_x_256;
                                self.last_click_y_256 = self.ptr_y_256;
                                self.ptr_selecting = true;
                                self.ptr_select_pane = self.ptr_focus_pane;
                                self.pushEvent(.{ .mouse_sel = .{
                                    .pane_id = self.ptr_focus_pane,
                                    .kind = .press,
                                    .x_256 = self.ptr_x_256,
                                    .y_256 = self.ptr_y_256,
                                    .clicks = self.click_count,
                                } });
                            } else if (state == 0 and self.ptr_selecting) {
                                const pid = self.ptr_select_pane;
                                self.ptr_selecting = false;
                                self.ptr_select_pane = 0;
                                self.pushEvent(.{ .mouse_sel = .{
                                    .pane_id = pid,
                                    .kind = .release,
                                    .x_256 = self.ptr_x_256,
                                    .y_256 = self.ptr_y_256,
                                    .clicks = self.click_count,
                                } });
                            }
                        }
                    }
                },
                4 => { // axis(time, axis, value_fixed)
                    if (body.len >= 12 and self.ptr_focus_pane != 0) {
                        const axis = readU32(body, 4);
                        const val_fixed = readI32(body, 8);
                        if (axis == 0 and val_fixed != 0) { // vertical scroll
                            if (self.ptr_scroll.coasting) self.disarmCoast();
                            const time_ms = readU32(body, 0);
                            if (self.seat_ver >= 5) {
                                self.ptr_scroll.queueAxisTimed(time_ms, val_fixed);
                            } else {
                                const lines = self.ptr_scroll.onAxis(val_fixed, 12.0);
                                if (lines != 0) {
                                    self.pushEvent(.{ .scroll = .{
                                        .pane_id = self.ptr_focus_pane,
                                        .lines = lines,
                                        .x_256 = self.ptr_x_256,
                                        .y_256 = self.ptr_y_256,
                                    } });
                                }
                            }
                        }
                    }
                },
                5 => { // frame: commit axis + axis_source + axis_discrete/value120 atomically
                    const lines = self.ptr_scroll.commitFrame(12.0);
                    if (lines != 0 and self.ptr_focus_pane != 0) {
                        self.pushEvent(.{ .scroll = .{
                            .pane_id = self.ptr_focus_pane,
                            .lines = lines,
                            .x_256 = self.ptr_x_256,
                            .y_256 = self.ptr_y_256,
                        } });
                    }
                },
                6 => { // axis_source(source)
                    if (body.len >= 4) self.ptr_scroll.onAxisSource(readU32(body, 0));
                },
                7 => { // axis_stop(time, axis)
                    if (body.len >= 8 and readU32(body, 4) == 0) {
                        if (self.ptr_focus_pane != 0 and self.ptr_scroll.onFingerStop()) {
                            self.armCoast();
                        } else {
                            self.disarmCoast();
                        }
                    }
                },
                8 => { // axis_discrete(axis, discrete)
                    if (body.len >= 8 and readU32(body, 0) == 0) self.ptr_scroll.onAxisDiscrete(readI32(body, 4));
                },
                9 => { // axis_value120(axis, value120)
                    if (body.len >= 8 and readU32(body, 0) == 0) self.ptr_scroll.onAxisValue120(readI32(body, 4));
                },
                else => {},
            }
            return;
        }

        // Per-window events
        for (&self.wins) |*w| {
            if (!w.used) continue;
            if (obj == w.toplevel_id) {
                if (opcode == 0 and body.len >= 8) { // xdg_toplevel.configure(w, h, states)
                    const cw = readI32(body, 0);
                    const ch = readI32(body, 4);
                    if (cw > 0) w.pending_w = @intCast(cw);
                    if (ch > 0) w.pending_h = @intCast(ch);
                } else if (opcode == 1) { // xdg_toplevel.close
                    self.pushEvent(.{ .close = .{ .pane_id = w.pane_id } });
                }
                return;
            }
            if (obj == w.xdg_surface_id and opcode == 0 and body.len >= 4) {
                // xdg_surface.configure(serial)
                const serial = readU32(body, 0);
                self.sendWords(w.xdg_surface_id, 4, &.{serial}); // ack_configure
                const was_mapped = w.mapped;
                const prev_w = w.width;
                const prev_h = w.height;
                if (w.pending_w > 0) w.width = w.pending_w;
                if (w.pending_h > 0) w.height = w.pending_h;
                // Attach the 1x1 dummy wl_shm buffer on initial map only; subsequent
                // state-only configures (suspend/unsuspend/activate) keep the mapped
                // buffer and commit the ack without redundant surface damage.
                if (!was_mapped and self.shm_buf_id != 0) {
                    self.sendWords(w.surface_id, 1, &.{ self.shm_buf_id, 0, 0 }); // attach
                    self.sendWords(w.surface_id, 2, &.{ 0, 0, 1, 1 }); // damage
                }
                self.sendWords(w.surface_id, 6, &.{}); // commit
                w.mapped = true;
                if (!was_mapped or w.width != prev_w or w.height != prev_h) {
                    self.pushEvent(.{ .configure = .{
                        .pane_id = w.pane_id,
                        .width = w.width,
                        .height = w.height,
                        .scale_120 = w.scale_120,
                        .first_map = !was_mapped,
                    } });
                }
                return;
            }
            if (obj == w.frac_scale_id and opcode == 0 and body.len >= 4) {
                const sc = readU32(body, 0);
                if (sc >= 60 and sc <= 600 and sc != w.scale_120) {
                    w.scale_120 = sc;
                    if (w.mapped) {
                        self.pushEvent(.{ .configure = .{
                            .pane_id = w.pane_id,
                            .width = w.width,
                            .height = w.height,
                            .scale_120 = w.scale_120,
                            .first_map = false,
                        } });
                    }
                }
                return;
            }
        }
    }

    fn updatePhysicalMod(self: *WaylandClient, code: u32, pressed: bool) void {
        switch (code) {
            KEY_LEFTSHIFT => self.phys_lshift = pressed,
            KEY_RIGHTSHIFT => self.phys_rshift = pressed,
            KEY_LEFTCTRL => self.phys_lctrl = pressed,
            KEY_RIGHTCTRL => self.phys_rctrl = pressed,
            KEY_LEFTALT => self.phys_lalt = pressed,
            KEY_RIGHTALT => self.phys_ralt = pressed,
            KEY_LEFTMETA => self.phys_lsuper = pressed,
            KEY_RIGHTMETA => self.phys_rsuper = pressed,
            else => return,
        }
        self.mods.shift = self.phys_lshift or self.phys_rshift;
        self.mods.ctrl = self.phys_lctrl or self.phys_rctrl;
        self.mods.alt = self.phys_lalt or self.phys_ralt;
        self.mods.super = self.phys_lsuper or self.phys_rsuper;
    }
};
