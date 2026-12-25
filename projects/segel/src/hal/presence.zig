const std = @import("std");
const limits = @import("limits");
const m = @import("presence_malm");

comptime {
    std.debug.assert(limits.outputs_max <= 8);
}

pub const Mask = u8;

pub const Box = m.Box;
pub const bit = m.bit;
pub const outputsOf = m.outputs_of;
pub const Change = m.Change;
pub const change = m.change;
pub const Token = m.Token;
pub const Activation = m.Activation;
pub const activation = m.activation;
pub const Inhibitor = m.Inhibitor;
pub const inhibitorActive = m.inhibitor_active;
pub const idleInhibited = m.idle_inhibited;
