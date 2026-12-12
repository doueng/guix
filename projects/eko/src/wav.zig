//! Reads 16 kHz mono 16-bit PCM WAV files (what pw-record and the test
//! corpus write) into f32 samples. Other formats are refused, not
//! converted: eko captures 16 kHz itself.
const std = @import("std");

pub const Error = error{ NotWav, UnsupportedFormat, TooLong };

pub fn decode(bytes: []const u8, out: []f32) Error![]f32 {
    if (bytes.len < 12 or !std.mem.eql(u8, bytes[0..4], "RIFF") or !std.mem.eql(u8, bytes[8..12], "WAVE")) return error.NotWav;
    var pos: usize = 12;
    var channels: u16 = 0;
    var rate: u32 = 0;
    var bits: u16 = 0;
    while (pos + 8 <= bytes.len) {
        const id = bytes[pos..][0..4];
        const size = std.mem.readInt(u32, bytes[pos + 4 ..][0..4], .little);
        const body = bytes[pos + 8 .. @min(bytes.len, pos + 8 + size)];
        if (std.mem.eql(u8, id, "fmt ")) {
            if (body.len < 16) return error.NotWav;
            const format = std.mem.readInt(u16, body[0..2], .little);
            channels = std.mem.readInt(u16, body[2..4], .little);
            rate = std.mem.readInt(u32, body[4..8], .little);
            bits = std.mem.readInt(u16, body[14..16], .little);
            if (format != 1 and format != 0xfffe) return error.UnsupportedFormat;
        } else if (std.mem.eql(u8, id, "data")) {
            if (rate != 16000 or bits != 16 or channels == 0) return error.UnsupportedFormat;
            const frames = body.len / (2 * channels);
            if (frames > out.len) return error.TooLong;
            for (0..frames) |i| {
                var s: i32 = 0;
                for (0..channels) |c| s += std.mem.readInt(i16, body[(i * channels + c) * 2 ..][0..2], .little);
                out[i] = @as(f32, @floatFromInt(s)) / (32768.0 * @as(f32, @floatFromInt(channels)));
            }
            return out[0..frames];
        }
        pos += 8 + size + (size & 1);
    }
    return error.NotWav;
}
