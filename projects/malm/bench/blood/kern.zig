const std = @import("std");

inline fn mix(z0: u64) u64 {
    var z = z0;
    z = (z ^ (z >> 30)) *% 0xbf58476d1ce4e5b9;
    z = (z ^ (z >> 27)) *% 0x94d049bb133111eb;
    return z ^ (z >> 31);
}

fn kernel(a: std.mem.Allocator, n: u64, keyspace: u64, ring_log: u6, tab_log: u6) !u64 {
    const rsz: usize = @as(usize, 1) << ring_log;
    const tsz: usize = @as(usize, 1) << tab_log;
    const rmask: u64 = rsz - 1;
    const tmask: u64 = tsz - 1;
    const ring_k = try a.alloc(u64, rsz);
    const ring_v = try a.alloc(u64, rsz);
    const tk = try a.alloc(u64, tsz);
    const tv = try a.alloc(u64, tsz);
    @memset(ring_k, 0);
    @memset(ring_v, 0);
    @memset(tk, 0);
    @memset(tv, 0);
    var head: u64 = 0;
    var tail: u64 = 0;
    var seed: u64 = 12345;
    var count: u64 = 0;
    var i: u64 = 0;
    while (i < n) : (i += 1) {
        seed = mix(seed +% 0x9e3779b97f4a7c15);
        const key = (seed % keyspace) + 1;
        ring_k[head & rmask] = key;
        ring_v[head & rmask] = seed >> 7;
        head += 1;
        if (head - tail == rsz or i + 1 == n) {
            while (tail < head) {
                const k = ring_k[tail & rmask];
                const v = ring_v[tail & rmask];
                tail += 1;
                var s = mix(k) & tmask;
                while (true) {
                    if (tk[s] == k) {
                        tv[s] = v;
                        break;
                    }
                    if (tk[s] == 0) {
                        tk[s] = k;
                        tv[s] = v;
                        count += 1;
                        break;
                    }
                    s = (s + 1) & tmask;
                }
            }
        }
    }
    var sum: u64 = count;
    var j: usize = 0;
    while (j <= tmask) : (j += 1) sum +%= tv[j] ^ tk[j];
    return sum;
}

pub fn main() !void {
    const a = std.heap.page_allocator;
    const r = try kernel(a, 20000000, 500000, 12, 20);
    std.debug.print("checksum={d}\n", .{r});
}
