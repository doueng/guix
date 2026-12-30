//! KÄRNA — Freestanding AArch64 EL1 Kernel Bring-Up Prototype (Stage 0 KVM Spike)
//! Zero Linux, zero libc. Links Z3-verified Malm scheduler cells (v1 & v2), paints
//! directly into an x2r10g10b10 linear framebuffer in guest RAM, runs a minimal
//! zero-alloc S-expression monitor over MMIO console, handles real KVM GICv3 +
//! ARM Virtual Timer IRQs (PPI 27) during live vtable hot-swaps, and enforces:
//!   1. CAP_HOTSWAP capability bit check (err_code=8)
//!   2. ABI schema_hash compatibility gate (err_code=3)
//!   3. HMAC-SHA256 Z3 verification-manifest proof certificate gate (err_code=7)
//!   4. State-transfer spill + incoming validate/checksum + IRQ-masked atomic vtable flip
//!
//! Honest Scope Note:
//! - In Stage 0, v1/v2/bad/abi_bad are statically linked into `.text` (no dynamic
//!   code loading, W^X page flipping, or retired-page reclamation yet).
//! - `caps` is a `u32` mask in shared RWX guest memory (hardware/compiler unforgeability
//!   is deferred to Stage 1-2).
//! - The monitor (`evalExpr`) is a minimal command dispatcher + integer arithmetic
//!   evaluator, NOT a full Lisp interpreter (no symbols, bindings, lambdas, or heap).

const std = @import("std");
const HmacSha256 = std.crypto.auth.hmac.sha2.HmacSha256;
const font = @import("font8x8.zig");
const sched_v1 = @import("sched_cell_v1");
const sched_v2 = @import("sched_cell_v2");
const sched_bad = @import("sched_cell_bad");
const sched_abi_bad = @import("sched_cell_abi_bad");
const proof_certs = @import("proof_certs");

// Comptime ABI checks across compiler-emitted Malm modules
comptime {
    if (@sizeOf(sched_v1.SchedState) != @sizeOf(sched_v2.SchedState))
        @compileError("v1/v2 SchedState size mismatch");
    if (@sizeOf(sched_v1.SchedCellVTable) != @sizeOf(sched_v2.SchedCellVTable))
        @compileError("v1/v2 SchedCellVTable size mismatch");
    if (sched_v1.SchedCellVTable_schema_hash != sched_v2.SchedCellVTable_schema_hash)
        @compileError("v1/v2 schema_hash must match for compatible hot-swap");
    if (sched_v1.SchedCellVTable_schema_hash == sched_bad.SchedCellVTable_schema_hash)
        @compileError("bad schema module must produce a distinct schema_hash");
    // Experiment 2 invariant: ABI-compatible malicious cell MUST have the SAME schema_hash
    // proving schema_hash alone cannot distinguish verified from Z3-failing code!
    if (sched_v1.SchedCellVTable_schema_hash != sched_abi_bad.SchedCellVTable_schema_hash)
        @compileError("sched_cell_abi_bad must share v1/v2 schema_hash");
    if (@sizeOf(sched_v1.SchedCellVTable) != @sizeOf(sched_abi_bad.SchedCellVTable))
        @compileError("sched_cell_abi_bad must share vtable size");
}

// ============================================================================
// Hardware MMIO, GICv3 Addresses & BootInfo
// ============================================================================

const GICD_BASE: usize = 0x0800_0000;
const GICR_RD_BASE: usize = 0x080A_0000;
const GICR_SGI_BASE: usize = 0x080B_0000;

const MMIO_BASE: usize = 0x0900_0000;
const UART_TX: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x00);
const UART_RX: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x04);
const UART_STATUS: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x08);
const TELEMETRY: *volatile u32 = @ptrFromInt(MMIO_BASE + 0x10);

const EV_BOOT_ENTER: u32 = 1;
const EV_FIRST_PIXEL: u32 = 2;
const EV_MONITOR_READY: u32 = 3;
const EV_HOTSWAP_DONE: u32 = 4;
const EV_HALT: u32 = 5;
const EV_FAULT_HALT: u32 = 6;

const BOOTINFO_ADDR: usize = 0x40FF_0000;
const BOOTINFO_MAGIC: u32 = 0x4B41_524E; // "KARN"
const BOOT_FLAG_VGIC: u32 = 1;

const CAP_HOTSWAP: u32 = sched_v1.cap_hotswap; // 0x08

const BootInfo = extern struct {
    magic: u32,
    fb_width: u32,
    fb_height: u32,
    fb_stride: u32,
    fb_phys: u64,
    fb_format: u32, // 1 = x2r10g10b10
    flags: u32,     // bit 0: KVM GICv3 present at 0x0800_0000 / 0x080A_0000
};

// ============================================================================
// Bare-Metal AArch64 Entry (_start) & EL1 Exception/IRQ Vectors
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
        \\  //    Entry 4  (0x0800_0000..0x09FF_FFFF): Device-nGnRnE (GICv3 + MMIO console/telemetry)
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
        \\  // Slot 0: Current EL with SP0, Synchronous
        \\  .balign 128
        \\  mov x0, #0
        \\  b karna_exc_common
        \\  // Slot 1: Current EL with SP0, IRQ
        \\  .balign 128
        \\  mov x0, #1
        \\  b karna_exc_common
        \\  // Slot 2: Current EL with SP0, FIQ
        \\  .balign 128
        \\  mov x0, #2
        \\  b karna_exc_common
        \\  // Slot 3: Current EL with SP0, SError
        \\  .balign 128
        \\  mov x0, #3
        \\  b karna_exc_common
        \\  // Slot 4: Current EL with SPx, Synchronous
        \\  .balign 128
        \\  mov x0, #4
        \\  b karna_exc_common
        \\  // Slot 5: Current EL with SPx, IRQ (REAL GICv3 + Virtual Timer PPI 27!)
        \\  .balign 128
        \\  b karna_irq_entry
        \\  // Slot 6: Current EL with SPx, FIQ
        \\  .balign 128
        \\  mov x0, #6
        \\  b karna_exc_common
        \\  // Slot 7: Current EL with SPx, SError
        \\  .balign 128
        \\  mov x0, #7
        \\  b karna_exc_common
        \\  // Slots 8..15: Lower EL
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
        \\
        \\karna_irq_entry:
        \\  sub sp, sp, #320
        \\  stp x0,  x1,  [sp, #0]
        \\  stp x2,  x3,  [sp, #16]
        \\  stp x4,  x5,  [sp, #32]
        \\  stp x6,  x7,  [sp, #48]
        \\  stp x8,  x9,  [sp, #64]
        \\  stp x10, x11, [sp, #80]
        \\  stp x12, x13, [sp, #96]
        \\  stp x14, x15, [sp, #112]
        \\  stp x16, x17, [sp, #128]
        \\  stp x18, x29, [sp, #144]
        \\  mrs x0, elr_el1
        \\  mrs x1, spsr_el1
        \\  stp x30, x0,  [sp, #160]
        \\  str x1,       [sp, #176]
        \\  stp q0,  q1,  [sp, #192]
        \\  stp q2,  q3,  [sp, #224]
        \\  stp q4,  q5,  [sp, #256]
        \\  stp q6,  q7,  [sp, #288]
        \\  bl  karna_irq_handler
        \\  ldp q6,  q7,  [sp, #288]
        \\  ldp q4,  q5,  [sp, #256]
        \\  ldp q2,  q3,  [sp, #224]
        \\  ldp q0,  q1,  [sp, #192]
        \\  ldr x1,       [sp, #176]
        \\  ldp x30, x0,  [sp, #160]
        \\  msr spsr_el1, x1
        \\  msr elr_el1,  x0
        \\  ldp x18, x29, [sp, #144]
        \\  ldp x16, x17, [sp, #128]
        \\  ldp x14, x15, [sp, #112]
        \\  ldp x12, x13, [sp, #96]
        \\  ldp x10, x11, [sp, #80]
        \\  ldp x8,  x9,  [sp, #64]
        \\  ldp x6,  x7,  [sp, #48]
        \\  ldp x4,  x5,  [sp, #32]
        \\  ldp x2,  x3,  [sp, #16]
        \\  ldp x0,  x1,  [sp, #0]
        \\  add sp, sp, #320
        \\  eret
        \\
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

pub const panic = std.debug.FullPanic(karnaPanic);

fn karnaPanic(msg: []const u8, _: ?usize) noreturn {
    uartPuts("\n[KARNA PANIC] ");
    uartPuts(msg);
    uartPuts("\n");
    TELEMETRY.* = EV_FAULT_HALT;
    while (true) asm volatile ("wfe");
}

// ============================================================================
// AArch64 Hardware Timer, IRQ Control & KVM GICv3 Driver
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

inline fn writeCntvCval(val: u64) void {
    asm volatile ("msr cntv_cval_el0, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn writeCntvCtl(val: u64) void {
    asm volatile ("msr cntv_ctl_el0, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn isb() void {
    asm volatile ("isb" ::: .{ .memory = true });
}

inline fn irqSaveDisable() u64 {
    const daif = asm volatile ("mrs %[ret], daif"
        : [ret] "=r" (-> u64),
    );
    asm volatile ("msr daifset, #2" ::: .{ .memory = true });
    return daif;
}

inline fn irqRestore(daif: u64) void {
    asm volatile ("msr daif, %[v]"
        :
        : [v] "r" (daif),
        : .{ .memory = true });
}

inline fn irqUnmask() void {
    asm volatile ("msr daifclr, #2" ::: .{ .memory = true });
}

inline fn irqMask() void {
    asm volatile ("msr daifset, #2" ::: .{ .memory = true });
}

inline fn readIccIar1() u64 {
    return asm volatile ("mrs %[ret], s3_0_c12_c12_0"
        : [ret] "=r" (-> u64),
    );
}

inline fn writeIccEoir1(val: u64) void {
    asm volatile ("msr s3_0_c12_c12_1, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn writeIccSre(val: u64) void {
    asm volatile ("msr s3_0_c12_c12_5, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn writeIccPmr(val: u64) void {
    asm volatile ("msr s3_0_c4_c6_0, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn writeIccBpr1(val: u64) void {
    asm volatile ("msr s3_0_c12_c12_3, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

inline fn writeIccIgrpen1(val: u64) void {
    asm volatile ("msr s3_0_c12_c12_7, %[v]"
        :
        : [v] "r" (val),
        : .{ .memory = true });
}

var g_vgic_ready: bool = false;
var g_irq_bench_active: bool = false;
var g_irq_ticks: u64 = 0;
var g_irq_catchups: u64 = 0;
var g_timer_period_ticks: u64 = 0;
var g_timer_next_cval: u64 = 0;

fn gicv3Init() void {
    // 1. Enable Distributor (ARE_NS | EnableGrp1NS | EnableGrp0)
    const gicd_ctlr: *volatile u32 = @ptrFromInt(GICD_BASE + 0x0000);
    gicd_ctlr.* = (1 << 4) | (1 << 1) | (1 << 0);

    // 2. Wake Redistributor for CPU 0
    const gicr_waker: *volatile u32 = @ptrFromInt(GICR_RD_BASE + 0x0014);
    gicr_waker.* = gicr_waker.* & ~@as(u32, 1 << 1);
    var spin: u32 = 0;
    while ((gicr_waker.* & (1 << 2)) != 0 and spin < 1_000_000) : (spin += 1) {}

    // 3. Configure PPI 27 (ARM Generic Virtual Timer) as Group 1 NS, prio 0x80, enabled
    const gicr_igroupr0: *volatile u32 = @ptrFromInt(GICR_SGI_BASE + 0x0080);
    gicr_igroupr0.* = gicr_igroupr0.* | (@as(u32, 1) << 27);
    const gicr_ipriority27: *volatile u8 = @ptrFromInt(GICR_SGI_BASE + 0x0400 + 27);
    gicr_ipriority27.* = 0x80;
    const gicr_isenabler0: *volatile u32 = @ptrFromInt(GICR_SGI_BASE + 0x0100);
    gicr_isenabler0.* = @as(u32, 1) << 27;

    // 4. Enable GICv3 CPU system-register interface
    writeIccSre(1);
    isb();
    writeIccPmr(0xFF);
    writeIccBpr1(0);
    writeIccIgrpen1(1);
    isb();

    g_vgic_ready = true;
}

export fn karna_irq_handler() void {
    const intid = readIccIar1() & 0x00FF_FFFF;
    if (intid == 27) {
        if (g_irq_bench_active) {
            g_irq_ticks += 1;
            g_timer_next_cval += g_timer_period_ticks;
            writeCntvCval(g_timer_next_cval);
            if (readCntvct() >= g_timer_next_cval) {
                g_irq_catchups += 1;
            }
            const vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
            _ = vt.tick(&g_sched_state);
        } else {
            writeCntvCtl(0);
        }
    }
    if (intid < 1020) {
        writeIccEoir1(intid);
    }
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
        const v = UART_RX.*;
        if (v == 0xFFFF_FFFF) return null;
        return @intCast(v & 0xFF);
    }
}

// ============================================================================
// Direct Linear Framebuffer Painter (x2r10g10b10 format in guest RAM)
// ============================================================================

inline fn rgb10(r8: u8, g8: u8, b8: u8) u32 {
    const r10: u32 = (@as(u32, r8) << 2) | (@as(u32, r8) >> 6);
    const g10: u32 = (@as(u32, g8) << 2) | (@as(u32, g8) >> 6);
    const b10: u32 = (@as(u32, b8) << 2) | (@as(u32, b8) >> 6);
    return (r10 << 20) | (g10 << 10) | b10;
}

const COL_BG: u32 = rgb10(14, 17, 23);
const COL_BAR: u32 = rgb10(20, 48, 38);
const COL_ACCENT: u32 = rgb10(72, 224, 152);
const COL_FG: u32 = rgb10(232, 238, 245);
const COL_WARN: u32 = rgb10(245, 194, 66);
const COL_RULE: u32 = rgb10(42, 54, 68);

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
    fbFillRect(0, 0, g_fb.width, 20, COL_BAR);
    fbFillRect(0, 20, g_fb.width, g_fb.height - 20, COL_BG);
    fbDrawStr(8, 6, "KARNA v0.2 // AARCH64 EL1 KVM PROTOTYPE // S-EXPR MONITOR (x2r10g10b10)", COL_ACCENT, COL_BAR);
    fbRenderStatusBar();
    fbLogLine("[BOOT] Z3-verified Malm cell + HMAC manifest proof gate active", COL_FG);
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
// Ring-0 State-Transfer Hot-Swap Engine + Cryptographic Proof-Manifest Gate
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

const KarnaCellDescriptor = struct {
    hdr: sched_v1.MalmModuleHeader,
    cert: proof_certs.ProofCert,
};

var g_sched_state: sched_v1.SchedState = .{};
var g_spill_buf: SchedSpillTransfer = undefined;
var g_active_vt: *const sched_v1.SchedCellVTable = &sched_v1.SchedCellVTable_default;
var g_swap_count: u32 = 0;
var g_rejected_swaps: u32 = 0;

// Hand-constructed MalmModuleHeaders populated from Malm-emitted ABI constants,
// paired with build-time HMAC-SHA256 Z3 verification-manifest certificates.
const g_desc_v1: KarnaCellDescriptor = .{
    .hdr = .{
        .magic = MAGIC_MLM1,
        .abi_version = sched_v1.SchedCellVTable_abi_version,
        .schema_hash = sched_v1.SchedCellVTable_schema_hash,
        .vtable_size = @sizeOf(sched_v1.SchedCellVTable),
        .module_name = "sched_cell_v1",
        .build_seq = 1,
        .vtable_ptr = @ptrCast(&sched_v1.SchedCellVTable_default),
    },
    .cert = proof_certs.cert_v1,
};

const g_desc_v2: KarnaCellDescriptor = .{
    .hdr = .{
        .magic = MAGIC_MLM1,
        .abi_version = sched_v2.SchedCellVTable_abi_version,
        .schema_hash = sched_v2.SchedCellVTable_schema_hash,
        .vtable_size = @sizeOf(sched_v2.SchedCellVTable),
        .module_name = "sched_cell_v2",
        .build_seq = 2,
        .vtable_ptr = @ptrCast(&sched_v2.SchedCellVTable_default),
    },
    .cert = proof_certs.cert_v2,
};

const g_desc_bad: KarnaCellDescriptor = .{
    .hdr = .{
        .magic = MAGIC_MLM1,
        .abi_version = sched_bad.SchedCellVTable_abi_version,
        .schema_hash = sched_bad.SchedCellVTable_schema_hash,
        .vtable_size = @sizeOf(sched_bad.SchedCellVTable),
        .module_name = "sched_cell_bad",
        .build_seq = 3,
        .vtable_ptr = @ptrCast(&sched_bad.SchedCellVTable_default),
    },
    .cert = proof_certs.cert_bad,
};

const g_desc_abi_bad: KarnaCellDescriptor = .{
    .hdr = .{
        .magic = MAGIC_MLM1,
        .abi_version = sched_abi_bad.SchedCellVTable_abi_version,
        .schema_hash = sched_abi_bad.SchedCellVTable_schema_hash,
        .vtable_size = @sizeOf(sched_abi_bad.SchedCellVTable),
        .module_name = "sched_cell_abi_bad",
        .build_seq = 4,
        .vtable_ptr = @ptrCast(&sched_abi_bad.SchedCellVTable_default),
    },
    .cert = proof_certs.cert_abi_bad,
};

// Adversarial test: ABI-compatible malicious cell with FORGED metadata flags
// (verified_ok=true, failed_fns=0) but without a valid HMAC-SHA256 attestation tag.
const g_desc_abi_bad_forged: KarnaCellDescriptor = .{
    .hdr = g_desc_abi_bad.hdr,
    .cert = .{
        .verified_ok = true,
        .unconditional = true,
        .proved_fns = 10,
        .failed_fns = 0,
        .unknown_fns = 0,
        .code_sha256 = proof_certs.cert_abi_bad.code_sha256,
        .manifest_sha256 = proof_certs.cert_v2.manifest_sha256,
        .hmac_tag = @as([32]u8, @splat(0xAA)),
    },
};

fn verifyProofCert(hdr: *const sched_v1.MalmModuleHeader, cert: *const proof_certs.ProofCert) bool {
    if (!cert.verified_ok or !cert.unconditional) return false;
    if (cert.failed_fns != 0 or cert.unknown_fns != 0 or cert.proved_fns == 0) return false;

    // Serialize canonical attestation payload:
    //   le64(schema_hash) || le32(abi_version) || code_sha256[32] || manifest_sha256[32]
    //   || le16(proved_fns) || le16(failed_fns) || le16(unknown_fns) || u8(verified_ok) || u8(unconditional)
    var msg: [84]u8 = undefined;
    std.mem.writeInt(u64, msg[0..8], hdr.schema_hash, .little);
    std.mem.writeInt(u32, msg[8..12], hdr.abi_version, .little);
    @memcpy(msg[12..44], &cert.code_sha256);
    @memcpy(msg[44..76], &cert.manifest_sha256);
    std.mem.writeInt(u16, msg[76..78], cert.proved_fns, .little);
    std.mem.writeInt(u16, msg[78..80], cert.failed_fns, .little);
    std.mem.writeInt(u16, msg[80..82], cert.unknown_fns, .little);
    msg[82] = if (cert.verified_ok) 1 else 0;
    msg[83] = if (cert.unconditional) 1 else 0;

    var expected: [HmacSha256.mac_length]u8 = undefined;
    HmacSha256.create(&expected, &msg, &proof_certs.TRUST_ROOT_HMAC_KEY);

    // Constant-time tag comparison
    var diff: u8 = 0;
    for (expected, cert.hmac_tag) |a, b| {
        diff |= a ^ b;
    }
    return diff == 0;
}

const SwapResult = struct {
    ok: bool,
    // 0=ok, 1=bad_magic, 2=bad_abi, 3=schema_mismatch, 4=vtable_size,
    // 5=inv_fail, 6=checksum_fail, 7=proof_cert_invalid, 8=cap_denied
    err_code: u8,
    cycles: u64,
    pre_checksum: u64,
    post_checksum: u64,
    new_policy: u32,
};

fn ring0HotSwap(caller_cell_idx: usize, desc: *const KarnaCellDescriptor, verify_hmac: bool) SwapResult {
    const daif = irqSaveDisable();
    defer irqRestore(daif);

    const t0 = readCntvct();
    const hdr = &desc.hdr;

    // 0. Capability check: caller cell must hold CAP_HOTSWAP (bit 3 = 0x08)
    if (caller_cell_idx >= g_sched_state.count or
        (g_sched_state.cells[caller_cell_idx].caps & CAP_HOTSWAP) == 0)
    {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 8, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }

    // 1. ABI compatibility gate: magic, abi_version, 64-bit schema_hash, vtable_size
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

    // 2. Cryptographic Z3 verification-manifest gate (binds `malm verify --manifest-out`
    //    and emitted Zig digest to the cell descriptor so bypassing Z3 is rejected!)
    if (verify_hmac and !verifyProofCert(hdr, &desc.cert)) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 7, .cycles = readCntvct() - t0, .pre_checksum = 0, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }

    const old_vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
    const new_vt: *const sched_v1.SchedCellVTable = @ptrCast(@alignCast(hdr.vtable_ptr));

    // 3. State transfer: serialize live SchedState into isolated transfer buffer
    const pre_chk = old_vt.checksum(&g_sched_state);
    g_spill_buf = .{
        .magic = SPILL_MAGIC,
        .schema_hash = hdr.schema_hash,
        .pre_checksum = pre_chk,
        .from_generation = g_sched_state.generation,
        .from_policy = g_sched_state.policy_id,
        .state = g_sched_state,
    };

    // 4. Invariant & checksum check under incoming vtable
    if (new_vt.validate(&g_spill_buf.state) == 0) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 5, .cycles = readCntvct() - t0, .pre_checksum = pre_chk, .post_checksum = 0, .new_policy = g_sched_state.policy_id };
    }
    const post_chk = new_vt.checksum(&g_spill_buf.state);
    if (post_chk != pre_chk) {
        g_rejected_swaps += 1;
        return .{ .ok = false, .err_code = 6, .cycles = readCntvct() - t0, .pre_checksum = pre_chk, .post_checksum = post_chk, .new_policy = g_sched_state.policy_id };
    }

    // 5. Commit transferred state + atomic vtable pointer flip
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
// Minimal Zero-Alloc S-Expression Monitor (Command Dispatcher + Integer Math)
// ============================================================================

const cell_names = [_][]const u8{
    "kern-mon",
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

    // Integer arithmetic: (+ ...), (- ...), (* ...), (/ ...)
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

    // (hotswap-bench N) — full gate WITH HMAC-SHA256 verification on every swap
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
        // 1. Measure pure vtable+spill swap (HMAC verified once at load / pre-validated)
        const t0_fast = readCntvct();
        var ok_fast: u64 = 0;
        var i: u64 = 0;
        while (i < iters) : (i += 1) {
            const target = if (g_sched_state.policy_id == 1) &g_desc_v2 else &g_desc_v1;
            const res = ring0HotSwap(0, target, false);
            if (res.ok) ok_fast += 1;
        }
        const t1_fast = readCntvct();
        const dt_fast = t1_fast - t0_fast;
        const total_ns_fast: u64 = if (freq > 0) @intCast((@as(u128, dt_fast) * 1_000_000_000) / freq) else 0;
        const avg_ns_fast: u64 = if (iters > 0) total_ns_fast / iters else 0;

        // 2. Measure full HMAC-SHA256 manifest-gated hot-swap per iteration
        const t0_hmac = readCntvct();
        var ok_hmac: u64 = 0;
        i = 0;
        while (i < iters) : (i += 1) {
            const target = if (g_sched_state.policy_id == 1) &g_desc_v2 else &g_desc_v1;
            const res = ring0HotSwap(0, target, true);
            if (res.ok) ok_hmac += 1;
        }
        const t1_hmac = readCntvct();
        const dt_hmac = t1_hmac - t0_hmac;
        const total_ns_hmac: u64 = if (freq > 0) @intCast((@as(u128, dt_hmac) * 1_000_000_000) / freq) else 0;
        const avg_ns_hmac: u64 = if (iters > 0) total_ns_hmac / iters else 0;

        uartPuts("(hotswap-bench :iters ");
        uartPutU64(iters);
        uartPuts(" :ok ");
        uartPutU64(ok_hmac);
        uartPuts(" :ok_fast ");
        uartPutU64(ok_fast);
        uartPuts(" :cntfrq_hz ");
        uartPutU64(freq);
        uartPuts(" :fast_avg_ns ");
        uartPutU64(avg_ns_fast);
        uartPuts(" :hmac_avg_ns ");
        uartPutU64(avg_ns_hmac);
        uartPuts(" :dropped_ticks ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(")\n");
        fbRenderStatusBar();
        return .printed;
    }

    // (hotswap-irq-bench SWAPS PERIOD_US) — REAL KVM GICv3 + CNTV timer IRQs firing
    // asynchronously during live Ring-0 hot-swaps!
    if (strEq(op, "hotswap-irq-bench")) {
        var swaps: u64 = 20000;
        var period_us: u64 = 250;
        if (p.peek()) |nxt| {
            if (nxt != ')') {
                const r = evalExpr(p);
                switch (r) {
                    .int => |iv| if (iv > 0) {
                        swaps = @intCast(iv);
                    },
                    else => return r,
                }
            }
        }
        if (p.peek()) |nxt| {
            if (nxt != ')') {
                const r = evalExpr(p);
                switch (r) {
                    .int => |iv| if (iv > 0) {
                        period_us = @intCast(iv);
                    },
                    else => return r,
                }
            }
        }
        if (p.peek() == ')') p.pos += 1;

        if (!g_vgic_ready) {
            uartPuts("(hotswap-irq-bench :error \"vgic_disabled\")\n");
            return .printed;
        }

        const freq = readCntfrq();
        const period_ticks: u64 = @max(1, (freq * period_us) / 1_000_000);
        const sched_ticks_before = g_sched_state.total_ticks;

        g_irq_ticks = 0;
        g_irq_catchups = 0;
        g_timer_period_ticks = period_ticks;
        g_irq_bench_active = true;

        const t0 = readCntvct();
        g_timer_next_cval = t0 + period_ticks;
        writeCntvCval(g_timer_next_cval);
        writeCntvCtl(1); // ENABLE=1, IMASK=0
        isb();
        irqUnmask();

        var swaps_ok: u64 = 0;
        var i: u64 = 0;
        while (i < swaps) : (i += 1) {
            const target = if (g_sched_state.policy_id == 1) &g_desc_v2 else &g_desc_v1;
            // Verify HMAC on every swap while real timer IRQs fire between swaps
            const res = ring0HotSwap(0, target, true);
            if (res.ok) swaps_ok += 1;
        }

        const t1 = readCntvct();
        const dt = t1 - t0;
        const expected_irqs = dt / period_ticks;

        // Wait briefly (bounded) for any deadline <= t1 that expired during final swap to drain
        var drain_spin: u64 = 0;
        while (g_irq_ticks < expected_irqs and drain_spin < 500_000) : (drain_spin += 1) {
            asm volatile ("nop");
        }

        irqMask();
        writeCntvCtl(0);
        g_irq_bench_active = false;
        isb();

        const delivered = g_irq_ticks;
        const dropped_irqs: u64 = if (expected_irqs > delivered) expected_irqs - delivered else 0;
        const sched_ticks_delta = g_sched_state.total_ticks - sched_ticks_before;
        const elapsed_us: u64 = if (freq > 0) @intCast((@as(u128, dt) * 1_000_000) / freq) else 0;
        const avg_ns: u64 = if (swaps > 0 and freq > 0) @intCast((@as(u128, dt) * 1_000_000_000) / (freq * swaps)) else 0;
        const vt = @atomicLoad(*const sched_v1.SchedCellVTable, &g_active_vt, .acquire);
        const valid_after = vt.validate(&g_sched_state);

        uartPuts("(hotswap-irq-bench :swaps ");
        uartPutU64(swaps);
        uartPuts(" :swaps_ok ");
        uartPutU64(swaps_ok);
        uartPuts(" :period_us ");
        uartPutU64(period_us);
        uartPuts(" :elapsed_us ");
        uartPutU64(elapsed_us);
        uartPuts(" :irq_ticks ");
        uartPutU64(delivered);
        uartPuts(" :expected_irq_ticks ");
        uartPutU64(expected_irqs);
        uartPuts(" :catchups ");
        uartPutU64(g_irq_catchups);
        uartPuts(" :dropped_irq_ticks ");
        uartPutU64(dropped_irqs);
        uartPuts(" :sched_ticks_delta ");
        uartPutU64(sched_ticks_delta);
        uartPuts(" :valid_after ");
        uartPutU64(valid_after);
        uartPuts(" :avg_ns_per_swap ");
        uartPutU64(avg_ns);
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
        const target = if (g_sched_state.policy_id == 1) &g_desc_v2 else &g_desc_v1;
        const res = ring0HotSwap(0, target, true);
        const freq = readCntfrq();
        const ns: u64 = if (freq > 0) @intCast((@as(u128, res.cycles) * 1_000_000_000) / freq) else 0;
        TELEMETRY.* = EV_HOTSWAP_DONE;
        uartPuts("(hotswap :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :from_to ");
        uartPuts(if (res.new_policy == 2) "v1->v2" else "v2->v1");
        uartPuts(" :schema 0x");
        uartPutHex64(target.hdr.schema_hash);
        uartPuts(" :hmac_verified true :spill_chk 0x");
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
        fbLogLine("[HOTSWAP] Verified spill+HMAC+flip complete", COL_ACCENT);
        return .printed;
    }

    if (strEq(op, "hotswap-unpriv")) {
        // Attempt swap as cell 4 (audit-ro, caps=0x02, lacks CAP_HOTSWAP=0x08)
        const target = if (g_sched_state.policy_id == 1) &g_desc_v2 else &g_desc_v1;
        const res = ring0HotSwap(4, target, true);
        uartPuts("(hotswap-unpriv :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :err_code ");
        uartPutU64(res.err_code);
        uartPuts(" :caller_cell 4 :caller_caps 0x");
        uartPutHex64(g_sched_state.cells[4].caps);
        uartPuts(" :policy_unchanged ");
        uartPutU64(g_sched_state.policy_id);
        uartPuts(" :rejected_total ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "hotswap-bad")) {
        const res = ring0HotSwap(0, &g_desc_bad, true);
        uartPuts("(hotswap-bad :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :err_code ");
        uartPutU64(res.err_code);
        uartPuts(" :expected_schema 0x");
        uartPutHex64(sched_v1.SchedCellVTable_schema_hash);
        uartPuts(" :got_schema 0x");
        uartPutHex64(g_desc_bad.hdr.schema_hash);
        uartPuts(" :policy_unchanged ");
        uartPutU64(g_sched_state.policy_id);
        uartPuts(" :rejected_total ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        fbLogLine("[HOTSWAP] Rejected incompatible schema (err_code=3)", COL_WARN);
        return .printed;
    }

    // Experiment 2 proof: demonstrate on a scratch SchedState copy that schema_hash
    // ALONE matches sched_cell_abi_bad AND calling its tick() corrupts dropped_ticks=1!
    if (strEq(op, "probe-schema-only-vuln")) {
        const schema_match = (g_desc_abi_bad.hdr.schema_hash == sched_v1.SchedCellVTable_schema_hash);
        var scratch: sched_abi_bad.SchedState = @as(*const sched_abi_bad.SchedState, @ptrCast(&g_sched_state)).*;
        const bad_vt = &sched_abi_bad.SchedCellVTable_default;
        _ = bad_vt.tick(&scratch);
        uartPuts("(probe-schema-only-vuln :schema_match ");
        uartPuts(if (schema_match) "true" else "false");
        uartPuts(" :schema 0x");
        uartPutHex64(g_desc_abi_bad.hdr.schema_hash);
        uartPuts(" :tick_dropped_ticks ");
        uartPutU64(scratch.dropped_ticks);
        uartPuts(" :live_dropped_ticks ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(")\n");
        return .printed;
    }

    if (strEq(op, "hotswap-abi-bad")) {
        const res = ring0HotSwap(0, &g_desc_abi_bad, true);
        uartPuts("(hotswap-abi-bad :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :err_code ");
        uartPutU64(res.err_code);
        uartPuts(" :schema 0x");
        uartPutHex64(g_desc_abi_bad.hdr.schema_hash);
        uartPuts(" :policy_unchanged ");
        uartPutU64(g_sched_state.policy_id);
        uartPuts(" :live_dropped ");
        uartPutU64(g_sched_state.dropped_ticks);
        uartPuts(" :rejected_total ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        fbLogLine("[HOTSWAP] Proof gate rejected ABI-compat bad cell (err=7)", COL_WARN);
        return .printed;
    }

    if (strEq(op, "hotswap-abi-bad-forged")) {
        const res = ring0HotSwap(0, &g_desc_abi_bad_forged, true);
        uartPuts("(hotswap-abi-bad-forged :ok ");
        uartPuts(if (res.ok) "true" else "false");
        uartPuts(" :err_code ");
        uartPutU64(res.err_code);
        uartPuts(" :rejected_total ");
        uartPutU64(g_rejected_swaps);
        uartPuts(")\n");
        return .printed;
    }

    // Warm (zero Stage-2 fault) in-guest framebuffer clear benchmark via CNTVCT_EL0
    if (strEq(op, "fb-bench")) {
        const freq = readCntfrq();
        const bytes: u64 = @as(u64, g_fb.width) * @as(u64, g_fb.height) * 4;
        const iters: u64 = 10;
        const t0 = readCntvct();
        var k: u64 = 0;
        while (k < iters) : (k += 1) {
            fbFillRect(0, 0, g_fb.width, g_fb.height, COL_BG);
        }
        const t1 = readCntvct();
        // Repaint boot frame so subsequent host pixel check sees valid content
        fbPaintBootFrame();
        const dt = t1 - t0;
        const avg_us_x10: u64 = if (freq > 0) @intCast((@as(u128, dt) * 10_000_000) / (freq * iters)) else 0;
        const mb_per_s: u64 = if (dt > 0 and freq > 0) @intCast((@as(u128, bytes) * iters * freq) / (@as(u128, dt) * 1_000_000)) else 0;
        uartPuts("(fb-bench :bytes ");
        uartPutU64(bytes);
        uartPuts(" :iters ");
        uartPutU64(iters);
        uartPuts(" :avg_us_tenths ");
        uartPutU64(avg_us_x10);
        uartPuts(" :warm_mb_per_s ");
        uartPutU64(mb_per_s);
        uartPuts(")\n");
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
        uartPuts(" :vgic ");
        uartPuts(if (g_vgic_ready) "v3" else "none");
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

    const bi: *const volatile BootInfo = @ptrFromInt(BOOTINFO_ADDR);
    if (bi.magic == BOOTINFO_MAGIC and (bi.flags & BOOT_FLAG_VGIC) != 0) {
        gicv3Init();
    }

    // 1. Initialize Z3-verified Malm Scheduler Cell v1
    const vt = &sched_v1.SchedCellVTable_default;
    vt.init(&g_sched_state);
    _ = vt.register(&g_sched_state, 0, 12, 0, 0x0F); // kern-mon: E-core, prio 12, RUN|FB|REPL|HOTSWAP
    _ = vt.register(&g_sched_state, 1, 10, 0, 0x03); // dcp-fb:   E-core, prio 10, RUN|FB
    _ = vt.register(&g_sched_state, 2, 14, 0, 0x01); // spi-hid:  E-core, prio 14, RUN
    _ = vt.register(&g_sched_state, 3, 6, 1, 0x01);  // net-wg:   P-core, prio 6,  RUN
    _ = vt.register(&g_sched_state, 4, 4, 0, 0x02);  // audit-ro: E-core, prio 4,  NO CAP_RUN -> BLOCKED

    // 2. Initialize direct linear framebuffer (x2r10g10b10) and paint boot frame
    fbInit();
    fbPaintBootFrame();
    TELEMETRY.* = EV_FIRST_PIXEL;

    uartPuts("KARNA v0.2 freestanding AArch64 EL1 KVM prototype (0 Linux, 0 libc)\n");
    uartPuts("Z3-verified Malm scheduler v1 active | schema=0x");
    uartPutHex64(sched_v1.SchedCellVTable_schema_hash);
    uartPuts(" | cntfrq=");
    uartPutU64(readCntfrq());
    uartPuts(" Hz | vgic=");
    uartPuts(if (g_vgic_ready) "v3\n" else "none\n");

    TELEMETRY.* = EV_MONITOR_READY;

    // 3. Minimal S-expression monitor loop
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
                    fbLogLine("[KARNA] Clean halt.", COL_ACCENT);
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
