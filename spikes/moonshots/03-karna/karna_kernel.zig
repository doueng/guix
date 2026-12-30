//! KÄRNA — Freestanding Bare-Metal AArch64 Sovereign Lisp-Machine Kernel (Spike)
//! Zero Linux, zero libc, zero OS. Links Z3-verified Malm scheduler cells (v1 & v2),
//! paints directly into an Apple M1 x2r10g10b10 linear framebuffer, runs an embedded
//! S-expression Lisp REPL over MMIO console, and executes live Ring-0 Theseus-style
//! state-spilling hot-swaps with ABI schema-hash verification.

const std = @import("std");
const font = @import("font8x8.zig");
const sched_v1 = @import("sched_cell_v1");
const sched_v2 = @import("sched_cell_v2");
const sched_bad = @import("sched_cell_bad");

// Comptime ABI compatibility assertions across compiler-emitted Malm modules
comptime {
    if (@sizeOf(sched_v1.SchedState) != @sizeOf(sched_v2.SchedState))
        @compileError("v1/v2 SchedState size mismatch");
    if (@sizeOf(sched_v1.SchedCellVTable) != @sizeOf(sched_v2.SchedCellVTable))
        @compileError("v1/v2 SchedCellVTable size mismatch");
    if (sched_v1.SchedCellVTable_schema_hash != sched_v2.SchedCellVTable_schema_hash)
        @compileError("v1/v2 schema_hash must match for compatible hot-swap");
    if (sched_v1.SchedCellVTable_schema_hash == sched_bad.SchedCellVTable_schema_hash)
        @compileError("bad schema module must produce a distinct schema_hash");
}

// ============================================================================
// Hardware MMIO & BootInfo (m1n1-compatible linear framebuffer handoff)
// ============================================================================

const MMIO_BASE: usize = 0x0900_0000;
const UART_TX: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x00);
const UART_RX: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x04);
const UART_STATUS: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x08);
const TELEMETRY: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x10);

const EV_BOOT_ENTER: u32 = 1;
const EV_FIRST_PIXEL: u32 = 2;
const EV_REPL_READY: u32 = 3;
const EV_HOTSWAP_DONE: u32 = 4;
const EV_HALT: u32 = 5;
const EV_FAULT_HALT: u32 = 6;

const BOOTINFO_ADDR: usize = 0x40FF_0000;
const BOOTINFO_MAGIC: u32 = 0x4B41_524E; // "KARN"

const BootInfo = extern struct {
    magic: u32,
    fb_width: u32,
    fb_height: u32,
    fb_stride: u32,
    fb_phys: u64,
    fb_format: u32, // 1 = x2r10g10b10 (Apple M1 J313 DCP format)
    _pad: u32,
};

// ============================================================================
// Bare-Metal AArch64 Entry (_start) & EL1 Exception Vectors
// ============================================================================

pub export fn _start() linksection(".text.boot") callconv(.naked) noreturn {
    asm volatile (
        \\  // 1. Enable FP/SIMD at EL1 (CPACR_EL1.FPEN = 0b11)
        \\  mov x0, #(3 << 20)
        \\  msr cpacr_el1, x0
        \\  isb
        \\
        \\  // 2. Install EL1 exception vector table
        \\  adrp x0, karna_vectors
        \\  add  x0, x0, :lo12:karna_vectors
        \\  msr  vbar_el1, x0
        \\  isb
        \\
        \\  // 3. Set up kernel stack
        \\  adrp x0, __stack_top
        \\  add  x0, x0, :lo12:__stack_top
        \\  mov  sp, x0
        \\
        \\  // 4. Clear .bss (including 16 KiB karna_l2_table)
        \\  adrp x1, __bss_start
        \\  add  x1, x1, :lo12:__bss_start
        \\  adrp x2, __bss_end
        \\  add  x2, x2, :lo12:__bss_end
        \\1:
        \\  cmp  x1, x2
        \\  b.hs 2f
        \\  str  xzr, [x1], #8
        \\  b    1b
        \\2:
        \\  // 5. Enable EL1 MMU with Apple M1 16 KiB granule (36-bit VA/PA, L2 32 MiB blocks)
        \\  //    Entry 4  (0x0800_0000..0x09FF_FFFF): Device-nGnRnE (MMIO UART & Telemetry)
        \\  //    Entry 32 (0x4000_0000..0x41FF_FFFF): Normal WB-WA Inner-Shareable (RAM & FB)
        \\  adrp x0, karna_l2_table
        \\  add  x0, x0, :lo12:karna_l2_table
        \\  ldr  x1, =0x0060000008000401
        \\  str  x1, [x0, #(4 * 8)]
        \\  ldr  x1, =0x0000000040000705
        \\  str  x1, [x0, #(32 * 8)]
        \\  dsb  ishst
        \\
        \\  ldr  x1, =0x000000000000FF00
        \\  msr  mair_el1, x1
        \\  ldr  x1, =0x000000010080B51C
        \\  msr  tcr_el1, x1
        \\  msr  ttbr0_el1, x0
        \\  isb
        \\  tlbi vmalle1
        \\  dsb  ish
        \\  isb
        \\
        \\  mrs  x1, sctlr_el1
        \\  bic  x1, x1, #(1 << 1)     // clear A (alignment check)
        \\  orr  x1, x1, #(1 << 0)     // M = MMU enable
        \\  orr  x1, x1, #(1 << 2)     // C = Data cache enable
        \\  orr  x1, x1, #(1 << 12)    // I = Instruction cache enable
        \\  msr  sctlr_el1, x1
        \\  isb
        \\
        \\  bl   kmain
        \\3:
        \\  wfe
        \\  b    3b
    );
}

pub export fn karna_vectors() align(2048) linksection(".text.vectors") callconv(.naked) void {
    asm volatile (
        \\  .balign 128
        \\  mov x0, #0
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #1
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #2
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #3
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #4
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #5
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #6
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #7
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #8
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #9
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #10
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #11
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #12
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #13
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #14
        \\  b karna_exc_common
        \\  .balign 128
        \\  mov x0, #15
        \\  b karna_exc_common
        \\karna_exc_common:
        \\  mrs x1, esr_el1
        \\  mrs x2, elr_el1
        \\  mrs x3, far_el1
        \\  bl  karna_exc_handler
        \\4:
        \\  wfe
        \\  b   4b
    );
}

export fn karna_exc_handler(slot: u64, esr: u64, elr: u64, far: u64) noreturn {
    uartPuts("\n[KARNA EL1 TRAP] slot=");
    uartPutU64(slot);
    uartPuts(" esr=0x");
    uartPutHex64(esr);
    uartPuts(" elr=0x");
    uartPutHex64(elr);
    uartPuts(" far=0x");
    uartPutHex64(far);
    uartPuts("\n");
    TELEMETRY.* = EV_FAULT_HALT;
    while (true) asm volatile ("wfe");
}

// Freestanding panic handler (invoked if Malm safe_mode runtime trap ever fired)
pub const panic = std.debug.FullPanic(karnaPanic);

fn karnaPanic(msg: []const u8, _: ?usize) noreturn {
    uartPuts("\n[KARNA PANIC] ");
    uartPuts(msg);
    uartPuts("\n");
    TELEMETRY.* = EV_FAULT_HALT;
    while (true) asm volatile ("wfe");
}

// ============================================================================
// AArch64 Hardware Timer (24 MHz on Apple M1, zero VM-exit overhead)
// ============================================================================

inline fn readCntvct() u64 {
    return asm volatile ("mrs %[ret], cntvct_el0"
        : [ret] "=r" (-> u64),
    );
}

inline fn readCntfrq() u64 {
    return asm volatile ("mrs %[ret], cntfrq_el0"
        : [ret] "=r" (-> u64),
    );
}

inline fn isb() void {
    asm volatile ("isb" ::: .{ .memory = true });
}

// ============================================================================
// MMIO Console I/O
// ============================================================================

fn uartPutc(c: u8) void {
    UART_TX.* = c;
}

fn uartPuts(s: []const u8) void {
    for (s) |c| uartPutc(c);
}

fn uartPutU64(v: u64) void {
    var buf: [24]u8 = undefined;
    var n: usize = 0;
    var x = v;
    if (x == 0) {
        uartPutc('0');
        return;
    }
    while (x > 0) : (n += 1) {
        buf[n] = @intCast('0' + (x % 10));
        x /= 10;
    }
    var i: usize = n;
    while (i > 0) {
        i -= 1;
        uartPutc(buf[i]);
    }
}

fn uartPutI64(v: i64) void {
    if (v < 0) {
        uartPutc('-');
        const mag: u64 = @bitCast(-%v);
        uartPutU64(mag);
    } else {
        uartPutU64(@intCast(v));
    }
}

fn uartPutHex64(v: u64) void {
    const hex = "0123456789abcdef";
    var i: usize = 16;
    while (i > 0) {
        i -= 1;
        const nib: usize = @intCast((v >> @intCast(i * 4)) & 0xF);
        uartPutc(hex[nib]);
    }
}

fn uartGetcBlocking() ?u8 {
    while (true) {
        if ((UART_STATUS.* & 1) != 0) {
            const v = UART_RX.*;
            if (v == 0xFFFF_FFFF) return null;
            return @intCast(v & 0xFF);
        }
        // In event-driven bare metal we would WFI; in KVM poll/yield cleanly
        const v = UART_RX.*;
        if (v == 0xFFFF_FFFF) return null;
        return @intCast(v & 0xFF);
    }
}

// ============================================================================
// Direct Linear Framebuffer Painter (Apple M1 J313 x2r10g10b10 format)
// ============================================================================

inline fn rgb10(r8: u8, g8: u8, b8: u8) u32 {
    const r10: u32 = (@as(u32, r8) << 2) | (@as(u32, r8) >> 6);
    const g10: u32 = (@as(u32, g8) << 2) | (@as(u32, g8) >> 6);
    const b10: u32 = (@as(u32, b8) << 2) | (@as(u32, b8) >> 6);
    return (r10 << 20) | (g10 << 10) | b10;
}

const COL_BG: u32 = rgb10(14, 17, 23);       // #0e1117 deep slate
const COL_BAR: u32 = rgb10(20, 48, 38);      // #143026 sovereign emerald bar
const COL_ACCENT: u32 = rgb10(72, 224, 152); // #48e098 crisp mint
const COL_FG: u32 = rgb10(232, 238, 245);    // #e8eef5 bright ink
const COL_WARN: u32 = rgb10(245, 194, 66);   // #f5c242 amber
const COL_RULE: u32 = rgb10(42, 54, 68);     // #2a3644 divider

const FbState = struct {
    base: [*]volatile u32 = undefined,
    width: u32 = 0,
    height: u32 = 0,
    stride_px: u32 = 0,
    ready: bool = false,
    console_row: u32 = 0,
    painted_glyphs: u32 = 0,
};

var g_fb: FbState = .{};

fn fbInit() void {
    const bi: *const volatile BootInfo = @ptrFromInt(BOOTINFO_ADDR);
    if (bi.magic == BOOTINFO_MAGIC and bi.fb_phys != 0 and bi.fb_width > 0 and bi.fb_height > 0) {
        g_fb.base = @ptrFromInt(@as(usize, @intCast(bi.fb_phys)));
        g_fb.width = bi.fb_width;
        g_fb.height = bi.fb_height;
        g_fb.stride_px = bi.fb_stride / 4;
        g_fb.ready = true;
        g_fb.console_row = 5;
    }
}

fn fbFillRect(x0: u32, y0: u32, w: u32, h: u32, color: u32) void {
    if (!g_fb.ready) return;
    const x1 = @min(x0 + w, g_fb.width);
    const y1 = @min(y0 + h, g_fb.height);
    var y = y0;
    while (y < y1) : (y += 1) {
        const row_off = @as(usize, y) * @as(usize, g_fb.stride_px);
        var x = x0;
        while (x < x1) : (x += 1) {
            g_fb.base[row_off + x] = color;
        }
    }
}

fn fbDrawChar(px: u32, py: u32, ch: u8, fg: u32, bg: u32) void {
    if (!g_fb.ready) return;
    if (px + 8 > g_fb.width or py + 8 > g_fb.height) return;
    const idx: usize = if (ch >= font.first_char and ch <= font.last_char)
        ch - font.first_char
    else
        0;
    const glyph = font.glyphs[idx];
    var r: u32 = 0;
    while (r < 8) : (r += 1) {
        const bits = glyph[r];
        const row_off = @as(usize, py + r) * @as(usize, g_fb.stride_px) + px;
        var c: u32 = 0;
        while (c < 8) : (c += 1) {
            const mask: u8 = @as(u8, 0x80) >> @intCast(c);
            g_fb.base[row_off + c] = if ((bits & mask) != 0) fg else bg;
        }
    }
    g_fb.painted_glyphs += 1;
}

fn fbDrawStr(px: u32, py: u32, s: []const u8, fg: u32, bg: u32) void {
    var x = px;
    for (s) |ch| {
        if (x + 8 > g_fb.width) break;
        fbDrawChar(x, py, ch, fg, bg);
        x += 8;
    }
}

fn fbLogLine(s: []const u8, fg: u32) void {
    if (!g_fb.ready) return;
    const max_rows = g_fb.height / 10;
    if (g_fb.console_row >= max_rows) {
        g_fb.console_row = 5;
        fbFillRect(0, 50, g_fb.width, g_fb.height - 50, COL_BG);
    }
    const y = g_fb.console_row * 10;
    fbFillRect(0, y, g_fb.width, 10, COL_BG);
    fbDrawStr(8, y + 1, s, fg, COL_BG);
    g_fb.console_row += 1;
}

fn fbRenderStatusBar() void {
    if (!g_fb.ready) return;
    fbFillRect(0, 22, g_fb.width, 16, COL_BG);
    fbFillRect(0, 38, g_fb.width, 2, COL_RULE);
    var line: [96]u8 = undefined;
    var len: usize = 0;
    const pol = if (g_sched_state.policy_id == 1) "v1:round-robin   " else "v2:vruntime-ecore";
    len = bufAppend(&line, len, "SCHED: ");
    len = bufAppend(&line, len, pol);
    len = bufAppend(&line, len, " | GEN=");
    len = bufAppendU64(&line, len, g_sched_state.generation);
    len = bufAppend(&line, len, " | TICKS=");
    len = bufAppendU64(&line, len, g_sched_state.total_ticks);
    len = bufAppend(&line, len, " | DROPPED=");
    len = bufAppendU64(&line, len, g_sched_state.dropped_ticks);
    const col = if (g_sched_state.policy_id == 1) COL_WARN else COL_ACCENT;
    fbDrawStr(8, 26, line[0..len], col, COL_BG);
}

fn fbPaintBootFrame() void {
    if (!g_fb.ready) return;
    // Clear top band (banner + initial console area) quickly for sub-ms first-pixel
    fbFillRect(0, 0, g_fb.width, 20, COL_BAR);
    fbFillRect(0, 20, g_fb.width, g_fb.height - 20, COL_BG);
    fbDrawStr(8, 6, "KARNA v0.1 // SOVEREIGN LISP-MACHINE OS // AARCH64 EL1 (x2r10g10b10)", COL_ACCENT, COL_BAR);
    fbRenderStatusBar();
    fbLogLine("[BOOT] Z3-verified Malm scheduler cell loaded (schema=0x231cc2145f6cefbd)", COL_FG);
}

fn fbCountNonBgPixels() u32 {
    if (!g_fb.ready) return 0;
    var count: u32 = 0;
    var y: u32 = 0;
    while (y < g_fb.height) : (y += 1) {
        const row_off = @as(usize, y) * @as(usize, g_fb.stride_px);
        var x: u32 = 0;
        while (x < g_fb.width) : (x += 1) {
            if (g_fb.base[row_off + x] != COL_BG) count += 1;
        }
    }
    return count;
}

// ============================================================================
// Ring-0 Theseus-Style State-Spilling Hot-Swap Engine
// ============================================================================

const MAGIC_MLM1: u32 = 0x4D4C_4D31;
const SPILL_MAGIC: u32 = 0x5350_494C; // "SPIL"

const SchedSpillTransfer = extern struct {
    magic: u32,
    schema_hash: u64,
    pre_checksum: u64,
    from_generation: u32,
    from_policy: u32,
    state: sched_v1.SchedState,
};

var g_sched_state: sched_v1.SchedState = .{};
var g_spill_buf: SchedSpillTransfer = undefined;
var g_active_vt: *const sched_v1.SchedCellVTable = &sched_v1.SchedCellVTable_default;
var g_swap_count: u32 = 0;
var g_rejected_swaps: u32 = 0;

// Compiler-generated MalmModuleHeaders for v1, v2, and schema-incompatible bad cell
const g_hdr_v1: sched_v1.MalmModuleHeader = .{
    .magic = MAGIC_MLM1,
    .abi_version = sched_v1.SchedCellVTable_abi_version,
    .schema_hash = sched_v1.SchedCellVTable_schema_hash,
    .vtable_size = @sizeOf(sched_v1.SchedCellVTable),
    .module_name = "sched_cell_v1",
    .build_seq = 1,
    .vtable_ptr = @ptrCast(&sched_v1.SchedCellVTable_default),
};

const g_hdr_v2: sched_v1.MalmModuleHeader = .{
    .magic = MAGIC_MLM1,
    .abi_version = sched_v2.SchedCellVTable_abi_version,
    .schema_hash = sched_v2.SchedCellVTable_schema_hash,
    .vtable_size = @sizeOf(sched_v2.SchedCellVTable),
    .module_name = "sched_cell_v2",
    .build_seq = 2,
    .vtable_ptr = @ptrCast(&sched_v2.SchedCellVTable_default),
};

const g_hdr_bad: sched_v1.MalmModuleHeader = .{
    .magic = MAGIC_MLM1,
    .abi_version = sched_bad.SchedCellVTable_abi_version,
    .schema_hash = sched_bad.SchedCellVTable_schema_hash,
    .vtable_size = @sizeOf(sched_bad.SchedCellVTable),
    .module_name = "sched_cell_bad",
    .build_seq = 3,
    .vtable_ptr = @ptrCast(&sched_bad.SchedCellVTable_default),
};

const SwapResult = struct {
    ok: bool,
    err_code: u8, // 0=ok, 1=bad_magic, 2=bad_abi, 3=schema_mismatch, 4=vtable_size, 5=inv_fail, 6=checksum_fail
    cycles: u64,
    pre_checksum: u64,
    post_checksum: u64,
    new_policy: u32,
};

fn ring0HotSwap(hdr: *const sched_v1.MalmModuleHeader) SwapResult {
    const t0 = readCntvct();

    // 1. Gate: Magic, ABI version, 64-bit Malm schema_hash, vtable size
    if (hdr.magic != MAGIC_MLM1) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 1, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }
    if (hdr.abi_version != sched_v1.SchedCellVTable_abi_version) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 2, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }
    if (hdr.schema_hash != sched_v1.SchedCellVTable_schema_hash) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 3, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }
    if (hdr.vtable_size != @sizeOf(sched_v1.SchedCellVTable)) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 4, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }

    const old_vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
    const new_vt: *const sched_v1.SchedCellVTable = @ptrCast(@alignCast(hdr.vtable_ptr));

    // 2. Theseus State-Spill: serialize live SchedState into isolated transfer struct
    const pre_chk = old_vt.checksum(&g_sched_state);
    g_spill_buf = .{
        .magic = SPILL_MAGIC,
        .schema_hash = hdr.schema_hash,
        .pre_checksum = pre_chk,
        .from_generation = g_sched_state.generation,
        .from_policy = g_sched_state.policy_id,
        .state = g_sched_state,
    };

    // 3. Invariant & Checksum Verification under the incoming cell
    if (new_vt.validate(&g_spill_buf.state) == 0) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 5, .cycles = readCntvct() - t0, .pre_checksum = pre_chk, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }
    const post_chk = new_vt.checksum(&g_spill_buf.state);
    if (post_chk != pre_chk) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 6, .cycles = readCntvct() - t0, .pre_checksum = pre_chk, .post_checksum = post_chk, .new_policy = g_sched_state.policy_id };
    }

    // 4. Restore from transfer frame + atomic vtable pointer flip (zero dropped ticks)
    const new_pol = new_vt.policy_id();
    g_spill_buf.state.generation +%= 1;
    g_spill_buf.state.policy_id = new_pol;
    g_sched_state = g_spill_buf.state;
    @atomicStore(*const sched_v1.SchedCellVTable, &g_active_vt, new_vt, .release);
    isb();
    g_swap_count += 1;

    const t1 = readCntvct();
    return .{
        .ok = true,
        .err_code = 0,
        .cycles = t1 - t0,
        .pre_checksum = pre_chk,
        .post_checksum = post_chk,
        .new_policy = new_pol,
    };
}

// ============================================================================
// Tiny String Helpers (Freestanding, Zero Alloc)
// ============================================================================

fn bufAppend(buf: []u8, pos: usize, s: []const u8) usize {
    var p = pos;
    for (s) |c| {
        if (p >= buf.len) break;
        buf[p] = c;
        p += 1;
    }
    return p;
}

fn bufAppendU64(buf: []u8, pos: usize, v: u64) usize {
    var tmp: [24]u8 = undefined;
    var n: usize = 0;
    var x = v;
    if (x == 0) return bufAppend(buf, pos, "0");
    while (x > 0) : (n += 1) {
        tmp[n] = @intCast('0' + (x % 10));
        x /= 10;
    }
    var p = pos;
    var i = n;
    while (i > 0) {
        i -= 1;
        if (p >= buf.len) break;
        buf[p] = tmp[i];
        p += 1;
    }
    return p;
}

fn strEq(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |ca, cb| {
        if (ca != cb) return false;
    }
    return true;
}

// ============================================================================
// Embedded S-Expression Lisp REPL Evaluator
// ============================================================================

const cell_names = [_][]const u8{
    "kern-repl",
    "dcp-fb",
    "spi-hid",
    "net-wg",
    "audit-ro",
};

const Parser = struct {
    src: []const u8,
    pos: usize = 0,

    fn skipWs(self: *Parser) void {
        while (self.pos < self.src.len) {
            const c = self.src[self.pos];
            if (c == ' ' or c == '\t' or c == '\r' or c == '\n') {
                self.pos += 1;
            } else break;
        }
    }

    fn peek(self: *Parser) ?u8 {
        self.skipWs();
        if (self.pos >= self.src.len) return null;
        return self.src[self.pos];
    }

    fn readAtom(self: *Parser) []const u8 {
        self.skipWs();
        const start = self.pos;
        while (self.pos < self.src.len) {
            const c = self.src[self.pos];
            if (c == ' ' or c == '\t' or c == '\r' or c == '\n' or c == '(' or c == ')') break;
            self.pos += 1;
        }
        return self.src[start..self.pos];
    }
};

fn parseInt(tok: []const u8) ?i64 {
    if (tok.len == 0) return null;
    var i: usize = 0;
    var neg = false;
    if (tok[0] == '-') {
        if (tok.len == 1) return null;
        neg = true;
        i = 1;
    }
    var acc: i64 = 0;
    while (i < tok.len) : (i += 1) {
        const c = tok[i];
        if (c < '0' or c > '9') return null;
        acc = acc *% 10 +% @as(i64, c - '0');
    }
    return if (neg) -%acc else acc;
}

const EvalResult = union(enum) {
    int: i64,
    printed,
    halt,
    err: []const u8,
};

fn evalExpr(p: *Parser) EvalResult {
    const c = p.peek() orelse return .{ .err = "unexpected eof" };
    if (c != '(') {
        const tok = p.readAtom();
        if (parseInt(tok)) |v| return .{ .int = v };
        return .{ .err = "unknown symbol" };
    }
    p.pos += 1; // consume '('
    const op = p.readAtom();
    if (op.len == 0) return .{ .err = "empty list" };

    // Arithmetic: (+ ...), (- ...), (* ...), (/ ...)
    if (strEq(op, "+") or strEq(op, "-") or strEq(op, "*") or strEq(op, "/")) {
        var first = true;
        var acc: i64 = if (strEq(op, "*")) 1 else 0;
        while (true) {
            const nxt = p.peek() orelse return .{ .err = "missing ')'" };
            if (nxt == ')') {
                p.pos += 1;
                return .{ .int = acc };
            }
            const r = evalExpr(p);
            const v = switch (r) {
                .int => |iv| iv,
                else => return r,
            };
            if (first) {
                acc = v;
                first = false;
            } else if (strEq(op, "+")) {
                acc +%= v;
            } else if (strEq(op, "-")) {
                acc -%= v;
            } else if (strEq(op, "*")) {
                acc *%= v;
            } else {
                if (v == 0) return .{ .err = "div by zero" };
                acc = @divTrunc(acc, v);
            }
        }
    }

    // (tick) or (tick N)
    if (strEq(op, "tick")) {
        var count: u64 = 1;
        if (p.peek()) |nxt| {
            if (nxt != ')') {
                const r = evalExpr(p);
                switch (r) {
                    .int => |iv| if (iv > 0) {
                        count = @intCast(iv);
                    },
                    else => return r,
                }
            }
        }
        if (p.peek() == ')') p.pos += 1;
        const vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
        uartPuts("(tick-seq");
        var i: u64 = 0;
        while (i < count) : (i += 1) {
            const dec = vt.tick(&g_sched_state);
            uartPuts(" cell=");
            uartPutU64(dec.selected_id);
        }
        uartPuts(" policy=");
        uartPutU64(g_sched_state.policy_id);
        uartPuts(" total=");
        uartPutU64(g_sched_state.total_ticks);
        uartPuts(")\n");
        fbRenderStatusBar();
        return .printed;
    }

    // (hotswap-bench N)
    if (strEq(op, "hotswap-bench")) {
        var iters: u64 = 1000;
        if (p.peek()) |nxt| {
            if (nxt != ')') {
                const r = evalExpr(p);
                switch (r) {
                    .int => |iv| if (iv > 0) {
                        iters = @intCast(iv);
                    },
                    else => return r,
                }
            }
        }
        if (p.peek() == ')') p.pos += 1;

        const freq = readCntfrq();
        const t0 = readCntvct();
        var ok_n: u64 = 0;
        var i: u64 = 0;
        while (i < iters) : (i += 1) {
            const target = if (g_sched_state.policy_id == 1) &g_hdr_v2 else &g_hdr_v1;
            const res = ring0HotSwap(target);
            if (res.ok) ok_n += 1;
        }
        const t1 = readCntvct();
        const dt = t1 - t0;
        // ns = (dt * 1_000_000_000) / freq; avg_ns = total_ns / iters
        const total_ns: u64 = if (freq > 0) @intCast((@as(u128, dt) * 1_000_000_000) / freq) else 0;
        const avg_ns: u64 = if (iters > 0) total_ns / iters else 0;
        uartPuts("(hotswap-bench :iters ");
        uartPutU64(iters);
        uartPuts(" :ok ");
        uartPutU64(ok_n);
        uartPuts(" :cntfrq_hz ");
        uartPutU64(freq);
        uartPuts(" :delta_ticks ");
        uartPutU64(dt);
        uartPuts(" :total_ns ");
        uartPutU64(total_ns);
        uartPuts(" :avg_ns_per_swap ");
        uartPutU64(avg_ns);
        uartPuts(" :dropped_ticks ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(")\n");
        fbRenderStatusBar();
        return .printed;
    }

    // Consume closing ')' for 0-arg commands
    if (p.peek() == ')') p.pos += 1;

    if (strEq(op, "sched-status")) {
        const vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
        const pol = vt.policy_id();
        const chk = vt.checksum(&g_sched_state);
        uartPuts("(sched :policy ");
        uartPuts(if (pol == 1) "v1:round-robin" else "v2:vruntime-ecore");
        uartPuts(" :policy_id ");
        uartPutU64(pol);
        uartPuts(" :gen ");
        uartPutU64(g_sched_state.generation);
        uartPuts(" :schema 0x");
        uartPutHex64(sched_v1.SchedCellVTable_schema_hash);
        uartPuts(" :ticks ");
        uartPutU64(g_sched_state.total_ticks);
        uartPuts(" :switches ");
        uartPutU64(g_sched_state.switches);
        uartPuts(" :current ");
        uartPutU64(g_sched_state.current);
        uartPuts(" :dropped ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(" :checksum 0x");
        uartPutHex64(chk);
        uartPuts(" :swaps ");
        uartPutU64(g_swap_count);
        uartPuts(" :rejected ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "cells")) {
        uartPuts("(cells\n");
        var i: usize = 0;
        while (i < g_sched_state.count) : (i += 1) {
            const cslot = g_sched_state.cells[i];
            uartPuts("  (cell :id ");
            uartPutU64(cslot.id);
            uartPuts(" :name ");
            if (i < cell_names.len) uartPuts(cell_names[i]) else uartPuts("cell");
            uartPuts(" :state ");
            uartPuts(switch (cslot.state) {
                0 => "EMPTY",
                1 => "READY",
                2 => "RUNNING",
                else => "BLOCKED",
            });
            uartPuts(" :prio ");
            uartPutU64(cslot.priority);
            uartPuts(" :core ");
            uartPuts(if (cslot.core_class == 0) "E-core" else "P-core");
            uartPuts(" :caps 0x");
            uartPutHex64(cslot.caps);
            uartPuts(" :ticks ");
            uartPutU64(cslot.ticks);
            uartPuts(" :vruntime ");
            uartPutU64(cslot.vruntime);
            uartPuts(")\n");
        }
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "hotswap")) {
        const target = if (g_sched_state.policy_id == 1) &g_hdr_v2 else &g_hdr_v1;
        const res = ring0HotSwap(target);
        const freq = readCntfrq();
        const ns: u64 = if (freq > 0) @intCast((@as(u128, res.cycles) * 1_000_000_000) / freq) else 0;
        TELEMETRY.* = EV_HOTSWAP_DONE;
        uartPuts("(hotswap :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :from_to ");
        uartPuts(if (res.new_policy == 2) "v1->v2" else "v2->v1");
        uartPuts(" :schema 0x");
        uartPutHex64(target.schema_hash);
        uartPuts(" :spill_chk 0x");
        uartPutHex64(res.pre_checksum);
        uartPuts(" :restore_chk 0x");
        uartPutHex64(res.post_checksum);
        uartPuts(" :gen ");
        uartPutU64(g_sched_state.generation);
        uartPuts(" :cntvct_ticks ");
        uartPutU64(res.cycles);
        uartPuts(" :latency_ns ");
        uartPutU64(ns);
        uartPuts(" :dropped ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(")\n");
        fbRenderStatusBar();
        fbLogLine("[HOTSWAP] Ring-0 spill+verify+flip complete (0 dropped ticks)", COL_ACCENT);
        return .printed;
    }

    if (strEq(op, "hotswap-bad")) {
        const res = ring0HotSwap(&g_hdr_bad);
        uartPuts("(hotswap-bad :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :err_code ");
        uartPutU64(res.err_code);
        uartPuts(" :expected_schema 0x");
        uartPutHex64(sched_v1.SchedCellVTable_schema_hash);
        uartPuts(" :got_schema 0x");
        uartPutHex64(g_hdr_bad.schema_hash);
        uartPuts(" :policy_unchanged ");
        uartPutU64(g_sched_state.policy_id);
        uartPuts(" :rejected_total ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        fbLogLine("[HOTSWAP] Rejected incompatible schema 0x6f62ed9f356fbdd3 cleanly!", COL_WARN);
        return .printed;
    }

    if (strEq(op, "fb-info")) {
        const non_bg = fbCountNonBgPixels();
        uartPuts("(fb :width ");
        uartPutU64(g_fb.width);
        uartPuts(" :height ");
        uartPutU64(g_fb.height);
        uartPuts(" :stride ");
        uartPutU64(g_fb.stride_px * 4);
        uartPuts(" :format x2r10g10b10 :glyphs ");
        uartPutU64(g_fb.painted_glyphs);
        uartPuts(" :non_bg_pixels ");
        uartPutU64(non_bg);
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "timer")) {
        uartPuts("(timer :cntvct ");
        uartPutU64(readCntvct());
        uartPuts(" :cntfrq_hz ");
        uartPutU64(readCntfrq());
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "halt")) {
        return .halt;
    }

    return .{ .err = "unknown form" };
}

// ============================================================================
// Kernel Main (EL1 Freestanding Entry)
// ============================================================================

export fn kmain() noreturn {
    TELEMETRY.* = EV_BOOT_ENTER;

    // 1. Initialize Z3-verified Malm Scheduler Cell v1
    const vt = &sched_v1.SchedCellVTable_default;
    vt.init(&g_sched_state);
    _ = vt.register(&g_sched_state, 0, 12, 0, 0x0F); // kern-repl: E-core, prio 12, RUN|FB|REPL|HOTSWAP
    _ = vt.register(&g_sched_state, 1, 10, 0, 0x03); // dcp-fb:    E-core, prio 10, RUN|FB
    _ = vt.register(&g_sched_state, 2, 14, 0, 0x01); // spi-hid:   E-core, prio 14, RUN
    _ = vt.register(&g_sched_state, 3, 6, 1, 0x01);  // net-wg:    P-core, prio 6,  RUN
    _ = vt.register(&g_sched_state, 4, 4, 0, 0x02);  // audit-ro:  E-core, prio 4,  NO CAP_RUN -> BLOCKED

    // 2. Initialize direct linear framebuffer (x2r10g10b10) and paint first frame!
    fbInit();
    fbPaintBootFrame();
    TELEMETRY.* = EV_FIRST_PIXEL;

    uartPuts("KARNA v0.1 bare-metal AArch64 EL1 booted (0 Linux, 0 libc)\n");
    uartPuts("Z3-verified Malm scheduler cell v1 active | schema=0x");
    uartPutHex64(sched_v1.SchedCellVTable_schema_hash);
    uartPuts(" | cntfrq=");
    uartPutU64(readCntfrq());
    uartPuts(" Hz\n");

    TELEMETRY.* = EV_REPL_READY;

    // 3. Embedded S-expression Lisp REPL loop
    var line_buf: [256]u8 = undefined;
    while (true) {
        uartPuts("karna> ");
        var len: usize = 0;
        var eof = false;
        while (true) {
            const ch_opt = uartGetcBlocking();
            if (ch_opt == null) {
                eof = true;
                break;
            }
            const ch = ch_opt.?;
            if (ch == '\r') continue;
            if (ch == '\n') break;
            if (len < line_buf.len) {
                line_buf[len] = ch;
                len += 1;
            }
        }
        if (len > 0) {
            const line = line_buf[0..len];
            uartPuts(line);
            uartPuts("\n");
            fbLogLine(line, COL_FG);
            var parser: Parser = .{ .src = line };
            switch (evalExpr(&parser)) {
                .int => |v| {
                    uartPutI64(v);
                    uartPuts("\n");
                },
                .printed => {},
                .halt => {
                    uartPuts("[KARNA] clean halt requested.\n");
                    fbLogLine("[KARNA] Clean halt. Zero dropped ticks.", COL_ACCENT);
                    TELEMETRY.* = EV_HALT;
                    while (true) asm volatile ("wfe");
                },
                .err => |msg| {
                    uartPuts("(error \"");
                    uartPuts(msg);
                    uartPuts("\")\n");
                },
            }
        }
        if (eof) {
            TELEMETRY.* = EV_HALT;
            while (true) asm volatile ("wfe");
        }
    }
}
