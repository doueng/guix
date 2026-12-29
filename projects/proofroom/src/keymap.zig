//! Evdev keycode + modifier state -> Proofroom KeyEvent translation.
//! Standalone (no editor dependency) and preserves Shift+Enter vs Enter for Cmd+I Lens.
const std = @import("std");

pub const Mods = struct {
    shift: bool = false,
    ctrl: bool = false,
    alt: bool = false,
    super: bool = false,
    caps: bool = false,
};

pub const Key = union(enum) {
    esc,
    enter,
    shift_enter,
    backspace,
    tab,
    up,
    down,
    left,
    right,
    page_up,
    page_down,
    home,
    end,
    ctrl_u,
    ctrl_d,
    ctrl_c,
    ctrl_l,
    char: u8,
};

pub fn translate(keycode: u32, mods: Mods) ?Key {
    if (mods.super) return null;
    const sh = mods.shift != mods.caps;

    switch (keycode) {
        1 => return .esc,
        14 => return .backspace,
        15 => return .tab,
        28, 96 => return if (mods.shift) .shift_enter else .enter,
        102 => return .home,
        103 => return .up,
        104 => return .page_up,
        105 => return .left,
        106 => return .right,
        107 => return .end,
        108 => return .down,
        109 => return .page_down,
        57 => return .{ .char = ' ' },
        else => {},
    }

    const ch: ?u8 = switch (keycode) {
        2 => if (mods.shift) '!' else '1',
        3 => if (mods.shift) '@' else '2',
        4 => if (mods.shift) '#' else '3',
        5 => if (mods.shift) '$' else '4',
        6 => if (mods.shift) '%' else '5',
        7 => if (mods.shift) '^' else '6',
        8 => if (mods.shift) '&' else '7',
        9 => if (mods.shift) '*' else '8',
        10 => if (mods.shift) '(' else '9',
        11 => if (mods.shift) ')' else '0',
        12 => if (mods.shift) '_' else '-',
        13 => if (mods.shift) '+' else '=',
        16 => if (sh) 'Q' else 'q',
        17 => if (sh) 'W' else 'w',
        18 => if (sh) 'E' else 'e',
        19 => if (sh) 'R' else 'r',
        20 => if (sh) 'T' else 't',
        21 => if (sh) 'Y' else 'y',
        22 => if (sh) 'U' else 'u',
        23 => if (sh) 'I' else 'i',
        24 => if (sh) 'O' else 'o',
        25 => if (sh) 'P' else 'p',
        26 => if (mods.shift) '{' else '[',
        27 => if (mods.shift) '}' else ']',
        30 => if (sh) 'A' else 'a',
        31 => if (sh) 'S' else 's',
        32 => if (sh) 'D' else 'd',
        33 => if (sh) 'F' else 'f',
        34 => if (sh) 'G' else 'g',
        35 => if (sh) 'H' else 'h',
        36 => if (sh) 'J' else 'j',
        37 => if (sh) 'K' else 'k',
        38 => if (sh) 'L' else 'l',
        39 => if (mods.shift) ':' else ';',
        40 => if (mods.shift) '"' else '\'',
        41 => if (mods.shift) '~' else '`',
        43 => if (mods.shift) '|' else '\\',
        44 => if (sh) 'Z' else 'z',
        45 => if (sh) 'X' else 'x',
        46 => if (sh) 'C' else 'c',
        47 => if (sh) 'V' else 'v',
        48 => if (sh) 'B' else 'b',
        49 => if (sh) 'N' else 'n',
        50 => if (sh) 'M' else 'm',
        51 => if (mods.shift) '<' else ',',
        52 => if (mods.shift) '>' else '.',
        53 => if (mods.shift) '?' else '/',
        else => null,
    };
    const c = ch orelse return null;
    if (mods.ctrl) {
        return switch (std.ascii.toLower(c)) {
            'u' => .ctrl_u,
            'd' => .ctrl_d,
            'c' => .ctrl_c,
            'l' => .ctrl_l,
            else => null,
        };
    }
    if (mods.alt) return null;
    return .{ .char = c };
}
