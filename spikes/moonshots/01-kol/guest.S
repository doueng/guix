/*
 * KÖL (Keel) Bare-Metal AArch64 EL1/EL0 Guest Payload for /dev/kvm Stress Test
 *
 * Mapped at GPA 0x40000000 (16 MiB guest RAM = 1024 x 16 KB pages).
 * EL1 exception vector table aligned at GPA 0x40000800 (2048-byte aligned).
 * Control block at GPA 0x40003000 (inside page 0):
 *   +0x00: mode          (0=MMIO bench, 1=multiverse dirty-page, 2=HVC SMCCC bench,
 *                         3=guest EL0t PMU det w/ VBAR+SVC/ERET+unmasked IRQs [for host exclude_host=1,exclude_kernel=1],
 *                         4=guest EL0t PMI skid w/ VBAR+SVC/ERET+unmasked IRQs [for host sample_period+SIGRTMIN],
 *                         5=guest EL1h KVM PMUv3 det w/ VBAR+SVC/ERET+unmasked IRQs [event in param2/seed_hi])
 *   +0x08: param_count   (MMIO/HVC count in mode 0/2; dirty D in mode 1; outer iters in mode 3/4/5)
 *   +0x10: compute_iters (inner loop iters in mode 1/3/4/5)
 *   +0x18: seed          (initial 64-bit seed; in mode 5 low 16 bits = PMUv3 event code, e.g. 0x21 BR_RETIRED, 0x08 INST_RETIRED)
 *   +0x20: out_hash      (output hash written by guest)
 *   +0x28: out_cntvct_0  (CNTVCT_EL0 at start)
 *   +0x30: out_cntvct_1  (CNTVCT_EL0 at end)
 *   +0x38: out_mmio_in   (value read from virtual device MMIO 0x10000010)
 *   +0x40: out_hvc_ret   (return value from HVC #0 in mode 2)
 *   +0x48: out_svc_count (SVC exceptions handled via VBAR_EL1+0x200 / +0x400)
 *   +0x50: out_irq_count (IRQ exceptions handled via VBAR_EL1+0x280 / +0x480)
 *   +0x58: out_pmu_val   (mode 5: guest PMEVCNTR0_EL0 reading per iter)
 *   +0x60: out_pmceid0   (mode 5: PMCEID0_EL0)
 *   +0x68: out_pmceid1   (mode 5: PMCEID1_EL0)
 *   +0x70: out_pmcr      (mode 5: PMCR_EL0)
 *
 * Unmapped MMIO trap region at GPA 0x10000000 (all 8-byte aligned for Device-nGnRnE):
 *   0x10000000 (W64): MMIO exit ping
 *   0x10000008 (W64): Control trap (1=S0 checkpoint, 2=done, 3=PMU start, 4=PMU stop/sample)
 *   0x10000010 (R64): Virtual device deterministic input / fault injection word
 */

.section .text
.global _start
.align 4

_start:
    /* Leading nop absorbs KVM pending mmio_needed PC+=4 on mode reset */
    nop
    movz x19, #0x3000
    movk x19, #0x4000, lsl #16       /* x19 = control block (0x40003000) */
    movz x20, #0x0000
    movk x20, #0x1000, lsl #16       /* x20 = MMIO base (0x10000000) */
    movz x21, #0x4000
    movk x21, #0x4000, lsl #16       /* x21 = data pages base (0x40004000) */

    ldr  x0, [x19, #0x00]            /* mode */
    ldr  x1, [x19, #0x08]            /* param_count */
    ldr  x2, [x19, #0x10]            /* compute_iters */
    ldr  x3, [x19, #0x18]            /* seed / pmuevt */

    cmp  x0, #0
    b.eq mode_mmio_bench
    cmp  x0, #1
    b.eq mode_multiverse
    cmp  x0, #2
    b.eq mode_hvc_bench
    cmp  x0, #3
    b.eq mode_guest_el0_pmu_det
    cmp  x0, #4
    b.eq mode_guest_el0_pmu_skid
    cmp  x0, #5
    b.eq mode_guest_el1_pmuv3_det
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 0: MMIO VM-exit round-trip microbenchmark
 * ------------------------------------------------------------------------- */
mode_mmio_bench:
    mov  x4, x1
1:
    cbz  x4, 2f
    str  x4, [x20]
    sub  x4, x4, #1
    b    1b
2:
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 2: HVC #0 SMCCC_VERSION (0x80000000) in-kernel hypercall bench
 * ------------------------------------------------------------------------- */
mode_hvc_bench:
    mov  x4, x1
1:
    cbz  x4, 2f
    movz x0, #0x0000
    movk x0, #0x8000, lsl #16
    hvc  #0
    sub  x4, x4, #1
    b    1b
2:
    str  x0, [x19, #0x40]
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 1: Deterministic compute + CNTVCT_EL0 + MMIO input + dirty D pages
 * ------------------------------------------------------------------------- */
mode_multiverse:
    mov  x5, #1
    add  x6, x20, #8
    str  x5, [x6]                    /* -> MMIO_CTRL=1 (S0 checkpoint) */

    isb
    mrs  x10, cntvct_el0
    add  x6, x20, #16
    ldr  x11, [x6]                   /* -> MMIO_DEV_IN read */

    eor  x7, x3, x11
    movz x8, #0x7c15
    movk x8, #0x7f4a, lsl #16
    movk x8, #0x79b9, lsl #32
    movk x8, #0x9e37, lsl #48
    movz x9, #0xe5b9
    movk x9, #0x1ce4, lsl #16
    movk x9, #0x476d, lsl #32
    movk x9, #0xbf58, lsl #48

    mov  x12, x2
    mov  x13, #0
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
    mov  x12, #0
    mov  x15, x21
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
    add  x15, x15, #16384
    add  x12, x12, #1
    b    5b
6:
    isb
    mrs  x16, cntvct_el0
    str  x13, [x19, #0x20]
    str  x10, [x19, #0x28]
    str  x16, [x19, #0x30]
    str  x11, [x19, #0x38]
    mov  x10, #0
    mov  x16, #0
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 3: Guest EL0t execution with EL1 VBAR_EL1 vectors, 2x EL0->EL1->EL0
 * svc #0 / eret round-trips, and unmasked IRQs (SPSR_EL1 = 0x0 = EL0t, DAIF=0).
 * Measured from host via perf_event_open(exclude_host=1, exclude_kernel=1).
 * ------------------------------------------------------------------------- */
mode_guest_el0_pmu_det:
    adr  x5, el1_vectors
    msr  vbar_el1, x5
    isb
    mov  x5, sp
    msr  sp_el0, x5
    msr  daifclr, #2
    isb

    mov  x22, #0                     /* SVC counter */
    mov  x23, #0                     /* IRQ counter */
    mov  x24, x1                     /* outer iters */
    add  x6, x20, #8                 /* MMIO_CTRL */
    mov  x13, #0
    movz x8, #0x7c15
    movk x8, #0x7f4a, lsl #16
    movk x8, #0x79b9, lsl #32
    movk x8, #0x9e37, lsl #48
    movz x9, #0xe5b9
    movk x9, #0x1ce4, lsl #16
    movk x9, #0x476d, lsl #32
    movk x9, #0xbf58, lsl #48

el0_det_outer:
    cbz  x24, el0_det_done
    mov  x5, #3
    str  x5, [x6]                    /* -> MMIO_CTRL=3: host enables exclude_host=1 counter */

    /* Drop to EL0t with IRQs unmasked (SPSR_EL1 = 0) */
    adr  x5, el0_det_body
    msr  elr_el1, x5
    msr  spsr_el1, xzr               /* EL0t, DAIF = 0 (unmasked!) */
    adr  x25, el0_det_after_el0      /* return address in EL1h when EL0 does svc #1 */
    eret

el0_det_body:
    mov  x7, x3
    mov  x12, x2
el0_det_inner:
    cbz  x12, el0_det_svcs
    add  x7, x7, x8
    eor  x14, x7, x7, lsr #30
    mul  x14, x14, x9
    eor  x14, x14, x14, lsr #27
    tst  x14, #1
    b.eq el0_det_even
    eor  x13, x13, x14
    b    el0_det_next
el0_det_even:
    add  x13, x13, x14, lsr #13
el0_det_next:
    sub  x12, x12, #1
    b    el0_det_inner
el0_det_svcs:
    mov  x0, #0
    svc  #0                          /* EL0t -> VBAR_EL1+0x400 -> eret back to EL0t */
    svc  #0                          /* second EL0t -> EL1 -> EL0t round-trip */
    mov  x0, #1
    svc  #0                          /* return to EL1h at x25 (el0_det_after_el0) */

el0_det_after_el0:
    mov  x5, #4
    str  x5, [x6]                    /* -> MMIO_CTRL=4: host disables & reads counter */
    sub  x24, x24, #1
    b    el0_det_outer

el0_det_done:
    msr  daifset, #2
    isb
    str  x13, [x19, #0x20]
    str  x22, [x19, #0x48]
    str  x23, [x19, #0x50]
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 4: Guest EL0t PMI overflow skid workload (long branchy EL0 compute +
 * periodic EL0->EL1->EL0 svc/eret with IRQs unmasked) for host exclude_host=1
 * sample_period + SIGRTMIN EINTR test.
 * ------------------------------------------------------------------------- */
mode_guest_el0_pmu_skid:
    adr  x5, el1_vectors
    msr  vbar_el1, x5
    isb
    mov  x5, sp
    msr  sp_el0, x5
    msr  daifclr, #2
    isb

    mov  x22, #0
    mov  x23, #0
    mov  x24, x1
    add  x6, x20, #8
    movz x8, #0x7c15
    movk x8, #0x7f4a, lsl #16
    movk x8, #0x79b9, lsl #32
    movk x8, #0x9e37, lsl #48
    movz x9, #0xe5b9
    movk x9, #0x1ce4, lsl #16
    movk x9, #0x476d, lsl #32
    movk x9, #0xbf58, lsl #48

el0_skid_outer:
    cbz  x24, el0_skid_done
    mov  x5, #3
    str  x5, [x6]                    /* -> MMIO_CTRL=3: host arms 1-shot guest PMI */

    adr  x5, el0_skid_body
    msr  elr_el1, x5
    msr  spsr_el1, xzr
    adr  x25, el0_skid_after
    eret

el0_skid_body:
    mov  x7, x3
    mov  x12, x2
    mov  x13, #0
el0_skid_inner:
    cbz  x12, el0_skid_exit
    add  x7, x7, x8
    eor  x14, x7, x7, lsr #30
    mul  x14, x14, x9
    eor  x14, x14, x14, lsr #27
    tst  x14, #1
    b.eq el0_skid_even
    eor  x13, x13, x14
    b    el0_skid_chk_svc
el0_skid_even:
    add  x13, x13, x14, lsr #13
el0_skid_chk_svc:
    tst  x12, #0x3ff
    b.ne el0_skid_next
    mov  x0, #0
    svc  #0                          /* periodic EL0 -> EL1 -> EL0 svc/eret */
el0_skid_next:
    sub  x12, x12, #1
    b    el0_skid_inner
el0_skid_exit:
    mov  x0, #1
    svc  #0

el0_skid_after:
    mov  x5, #4
    str  x5, [x6]                    /* -> MMIO_CTRL=4: trial window ended */
    sub  x24, x24, #1
    b    el0_skid_outer

el0_skid_done:
    msr  daifset, #2
    isb
    str  x13, [x19, #0x20]
    str  x22, [x19, #0x48]
    str  x23, [x19, #0x50]
    b    done_halt

/* -------------------------------------------------------------------------
 * Mode 5: Guest EL1h+EL0t determinism using KVM_ARM_VCPU_PMU_V3 directly!
 * KVM backs PMEVCNTR0_EL0 (event 0x21 BR_RETIRED -> Apple 0x8d, or 0x08
 * INST_RETIRED -> Apple 0x8c) with a kernel-side exclude_host=1 counter
 * covering FULL guest EL1 + EL0 (even when perf_event_paranoid=2!).
 * Runs VBAR_EL1 + 2x EL1h svc/eret + unmasked IRQs (daifclr #2) each iter.
 * ------------------------------------------------------------------------- */
mode_guest_el1_pmuv3_det:
    adr  x5, el1_vectors
    msr  vbar_el1, x5
    isb
    msr  daifclr, #2                 /* unmask EL1 IRQs */
    isb

    /* Save PMUv3 capability registers for host inspection */
    mrs  x5, pmceid0_el0
    str  x5, [x19, #0x60]
    mrs  x5, pmceid1_el0
    str  x5, [x19, #0x68]
    mrs  x5, pmcr_el0
    str  x5, [x19, #0x70]

    /* Configure PMEVTYPER0_EL0 with requested PMUv3 event (bits[15:0] of seed, EL1+EL0 enabled) */
    and  x26, x3, #0xffff
    msr  pmcr_el0, xzr               /* stop PMU */
    isb
    msr  pmevtyper0_el0, x26
    mov  x5, #1
    msr  pmcntenset_el0, x5          /* enable counter 0 */
    isb

    mov  x22, #0
    mov  x23, #0
    mov  x24, x1                     /* outer iterations */
    add  x6, x20, #8
    mov  x13, #0
    movz x8, #0x7c15
    movk x8, #0x7f4a, lsl #16
    movk x8, #0x79b9, lsl #32
    movk x8, #0x9e37, lsl #48
    movz x9, #0xe5b9
    movk x9, #0x1ce4, lsl #16
    movk x9, #0x476d, lsl #32
    movk x9, #0xbf58, lsl #48

pmuv3_outer:
    cbz  x24, pmuv3_done
    msr  pmevcntr0_el0, xzr
    isb
    mov  x5, #1
    msr  pmcr_el0, x5                /* PMCR_EL0.E = 1 (start counting guest EL1+EL0!) */
    isb

    mov  x7, x3
    mov  x12, x2
pmuv3_inner:
    cbz  x12, pmuv3_svcs
    add  x7, x7, x8
    eor  x14, x7, x7, lsr #30
    mul  x14, x14, x9
    eor  x14, x14, x14, lsr #27
    tst  x14, #1
    b.eq pmuv3_even
    eor  x13, x13, x14
    b    pmuv3_next
pmuv3_even:
    add  x13, x13, x14, lsr #13
pmuv3_next:
    sub  x12, x12, #1
    b    pmuv3_inner

pmuv3_svcs:
    svc  #0                          /* EL1h sync -> VBAR_EL1+0x200 -> eret! */
    svc  #0                          /* second EL1h svc/eret round-trip */

    isb
    msr  pmcr_el0, xzr               /* PMCR_EL0.E = 0 (stop counting) */
    isb
    mrs  x27, pmevcntr0_el0          /* read exact guest EL1+EL0 count */
    str  x27, [x19, #0x58]           /* out_pmu_val */
    mov  x5, #4
    str  x5, [x6]                    /* -> MMIO_CTRL=4: host records out_pmu_val */

    sub  x24, x24, #1
    b    pmuv3_outer

pmuv3_done:
    msr  daifset, #2
    isb
    str  x13, [x19, #0x20]
    str  x22, [x19, #0x48]
    str  x23, [x19, #0x50]

done_halt:
    mov  x5, #2
    add  x6, x20, #8
    str  x5, [x6]
    b    done_halt

/* =========================================================================
 * ARMv8-A EL1 Exception Vector Table (2048-byte aligned -> GPA 0x40000800)
 * ========================================================================= */
.balign 2048
el1_vectors:
    /* 0x000..0x1ff: Current EL with SP0 */
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected

    /* 0x200: Current EL with SPx (EL1h) - Synchronous (svc #0 in Mode 5) */
    .balign 128
    add  x22, x22, #1
    eret

    /* 0x280: Current EL with SPx (EL1h) - IRQ */
    .balign 128
    add  x23, x23, #1
    eret

    /* 0x300: Current EL with SPx (EL1h) - FIQ */
    .balign 128
    eret

    /* 0x380: Current EL with SPx (EL1h) - SError */
    .balign 128
    b    vec_unexpected

    /* 0x400: Lower EL using AArch64 (EL0t) - Synchronous (svc #0 in Mode 3/4)
     * x0 == 0: normal syscall round-trip -> increment x22 and eret to EL0t.
     * x0 == 1: exit EL0t back to EL1h at address in x25. */
    .balign 128
    cbnz x0, el0_return_el1
    add  x22, x22, #1
    eret
el0_return_el1:
    msr  daifclr, #2
    isb
    br   x25

    /* 0x480: Lower EL using AArch64 (EL0t) - IRQ */
    .balign 128
    add  x23, x23, #1
    eret

    /* 0x500..0x7ff: remaining vectors */
    .balign 128
    eret
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected
    .balign 128
    b    vec_unexpected

vec_unexpected:
    mov  x5, #99
    add  x6, x20, #8
    str  x5, [x6]
    b    vec_unexpected
