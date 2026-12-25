const std = @import("std");

pub const BTN_LEFT: u32 = 0x110;
pub const BTN_RIGHT: u32 = 0x111;
pub const BTN_MIDDLE: u32 = 0x112;

pub const TapButtonMap = enum { lrm, lmr };
pub const DragLock = enum { off, timeout, sticky };

pub const Config = struct {
    tap: bool = true,
    tap_button_map: TapButtonMap = .lrm,
    tap_drag: bool = true,
    drag_lock: DragLock = .off,
    dwt: bool = true,

    pub fn tapButton(self: Config, fingers: u32) ?u32 {
        if (!self.tap) return null;
        return switch (fingers) {
            1 => BTN_LEFT,
            2 => switch (self.tap_button_map) {
                .lrm => BTN_RIGHT,
                .lmr => BTN_MIDDLE,
            },
            3 => switch (self.tap_button_map) {
                .lrm => BTN_MIDDLE,
                .lmr => BTN_RIGHT,
            },
            else => null,
        };
    }
};

