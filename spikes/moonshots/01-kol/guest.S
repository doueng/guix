/*
 * KÖL (Keel) Bare-Metal AArch64 EL1 Guest Payload for /dev/kvm Stress Test
 *
 * Mapped at GPA 0x40000000 (16 MiB guest RAM = 1024 x 16 KB pages).
 * Control block at GPA 0x40003000 (inside page 0):
 *   +0x00: mode          (0=MMIO exit bench, 1=multiverse dirty-page workload, 2=HVC SMCCC bench)
 *   +0x08: param_count   (MMIO/HVC count in mode 0/2; dirty page count D in mode 1, 1..1000)
 *   +0x10: compute_iters (deterministic PRNG/branch loop iters in mode 1)
 *   +0x18: seed          (initial 64-bit seed)
 *   +0x20: out_hash      (output hash written by guest)
 *   +0x28: out_cntvct_0  (CNTVCT_EL0 at start)
 *   +0x30: out_cntvct_1  (CNTVCT_EL0 at end)
 *   +0x38: out_mmio_in   (value read from virtual device MMIO 0x10000004)
 *   +0x40: out_hvc_ret   (return value from HVC #0 in mode 2)
 *
 * Unmapped MMIO trap region at GPA 0x10000000 (all 8-byte aligned for Device-nGnRnE):
 *   0x10000000 (W64): MMIO exit ping
 *   0x10000008 (W64): Checkpoint / Done trap (val=1: S0 checkpoint, val=2: done)
 *   0x10000010 (R64): Virtual device deterministic input / fault injection word
 *
 * All MMIO accesses use non-writeback ldr/str so ARMv8 ESR_EL2.ISV=1 is guaranteed.
 */

.section .text
.global _start
.align 4

_start:
    /* Leading nop absorbs KVM pending mmio_needed PC+=4 on mode reset */
    nop
    /* x19 = control block base (0x40003000) */
    movz x19, #0x3000
    movk x19, #0x4000, lsl #16

    /* x20 = MMIO trap base (0x10000000) */
    movz x20, #0x0000
    movk x20, #0x1000, lsl #16

    /* x21 = data pages base (0x40004000 = page 1) */
    movz x21, #0x4000
    movk x21, #0x4000, lsl #16

    /* Load mode, param_count, compute_iters, seed */
    ldr  x0, [x19, #0x00]   /* mode */
    ldr  x1, [x19, #0x08]   /* param_count */
    ldr  x2, [x19, #0x10]   /* compute_iters */
    ldr  x3, [x19, #0x18]   /* seed */

    cmp  x0, #0
    b.eq mode_mmio_bench
    cmp  x0, #1
    b.eq mode_multiverse
    cmp  x0, #2
    b.eq mode_hvc_bench
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 0: MMIO VM-exit round-trip microbenchmark
 * Performs param_count MMIO 64-bit writes to 0x10000000, then signals done.
 * ------------------------------------------------------------------------- */
mode_mmio_bench:
    mov  x4, x1
1:
    cbz  x4, 2f
    str  x4, [x20]          /* -> KVM_EXIT_MMIO (write to 0x10000000) */
    sub  x4, x4, #1
    b    1b
2:
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 2: HVC #0 SMCCC_VERSION (0x80000000) in-kernel hypercall bench
 * Followed by one vendor HVC (0x86000000) to observe KVM behavior.
 * ------------------------------------------------------------------------- */
mode_hvc_bench:
    mov  x4, x1
1:
    cbz  x4, 2f
    movz x0, #0x0000
    movk x0, #0x8000, lsl #16   /* ARM_SMCCC_VERSION_FUNC_ID = 0x80000000 */
    hvc  #0
    sub  x4, x4, #1
    b    1b
2:
    str  x0, [x19, #0x40]       /* save SMCCC_VERSION return */
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 1: Deterministic compute + CNTVCT_EL0 + MMIO input + dirty D pages
 * Emits checkpoint S0 (MMIO write 1 to 0x10000008) BEFORE reading MMIO input
 * or dirtying pages, so the hypervisor can snapshot S0 cleanly and fork!
 * ------------------------------------------------------------------------- */
mode_multiverse:
    /* Signal hypervisor: reached Checkpoint S0! */
    mov  x5, #1
    add  x6, x20, #8        /* 0x10000008 */
    str  x5, [x6]           /* -> KVM_EXIT_MMIO (checkpoint S0) */

    /* ---- Execution resumes here on EVERY multiverse replay from S0 ---- */

    /* Read CNTVCT_EL0 start */
    isb
    mrs  x10, cntvct_el0

    /* Read deterministic device input / fault-injection word from MMIO 0x10000010 (8B-aligned!) */
    add  x6, x20, #16
    ldr  x11, [x6]          /* -> KVM_EXIT_MMIO (read from 0x10000010) */

    /* Mix seed with MMIO device input */
    eor  x7, x3, x11        /* state = seed ^ mmio_input */
    movz x8, #0x7c15
    movk x8, #0x7f4a, lsl #16
    movk x8, #0x79b9, lsl #32
    movk x8, #0x9e37, lsl #48   /* golden ratio gamma */

    movz x9, #0xe5b9
    movk x9, #0x1ce4, lsl #16
    movk x9, #0x476d, lsl #32
    movk x9, #0xbf58, lsl #48   /* splitmix mul1 */

    /* Deterministic branchy compute loop (compute_iters) */
    mov  x12, x2
    mov  x13, #0            /* accumulator */
3:
    cbz  x12, 4f
    add  x7, x7, x8
    eor  x14, x7, x7, lsr #30
    mul  x14, x14, x9
    eor  x14, x14, x14, lsr #27
    tst  x14, #1
    b.eq 31f
    eor  x13, x13, x14
    b    32f
31:
    add  x13, x13, x14, lsr #13
32:
    sub  x12, x12, #1
    b    3b
4:
    /* Dirty exactly param_count (D) distinct 16 KB pages starting at page 1 (0x40004000).
     * Write 4 deterministic 64-bit words spread across each 16 KB page. */
    mov  x12, #0            /* page_idx = 0 .. D-1 */
    mov  x15, x21           /* page_ptr = 0x40004000 */
5:
    cmp  x12, x1
    b.hs 6f
    add  x7, x7, x8
    eor  x14, x7, x12
    mul  x14, x14, x9
    eor  x13, x13, x14
    str  x14, [x15, #0]
    str  x13, [x15, #4096]
    eor  x14, x14, x11
    str  x14, [x15, #8192]
    str  x12, [x15, #16376]
    add  x15, x15, #16384   /* next 16 KB page */
    add  x12, x12, #1
    b    5b
6:
    /* Read CNTVCT_EL0 end */
    isb
    mrs  x16, cntvct_el0

    /* Write telemetry to page 0 control block (Note: this also dirties page 0!) */
    str  x13, [x19, #0x20]  /* out_hash */
    str  x10, [x19, #0x28]  /* out_cntvct_0 */
    str  x16, [x19, #0x30]  /* out_cntvct_1 */
    str  x11, [x19, #0x38]  /* out_mmio_in */
    /* Scrub raw wall-clock CNTVCT values from GPRs so core-reg digest checks
     * deterministic architectural state (raw CNTVCT drift is checked separately in RAM). */
    mov  x10, #0
    mov  x16, #0

done_halt:
    mov  x5, #2
    add  x6, x20, #8        /* 0x10000008 */
    str  x5, [x6]           /* -> KVM_EXIT_MMIO (done=2) */
    b    done_halt
