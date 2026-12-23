/* Pure enqueue routing and dispatch drain order for j313_sched.
 *
 * j313_sched.bpf.c calls these with values it read from the kernel; the
 * host deterministic simulation (src/sched_sim_test.zig) calls the very same
 * functions under a model of sched_ext's DSQ semantics, so the starvation
 * properties it checks are properties of the shipped policy.
 * No kernel helpers here: plain integer logic only.
 */
#ifndef J313_ROUTE_H
#define J313_ROUTE_H

#include "j313_abi.h"

#ifdef __BPF__
#define J313_INLINE static __always_inline
#else
#define J313_INLINE static inline
#endif

/* Drain-order entries are a DSQ id, optionally restricted to tasks that
 * cannot run on the other cluster.  A cluster that skips a DSQ for thermal or
 * latency reasons still owes its own pinned tasks there: nobody else can run
 * them, and leaving them is what tripped the 5 s runnable-task watchdog. */
#define J313_DSQ_MASK    0xFFU
#define J313_PINNED_ONLY 0x100U
#define J313_NR_ORDER    8U

/* Which DSQ ops.enqueue inserts a task of class cls into.  Not
 * SCX_DSQ_GLOBAL for pinned tasks: balance_one drains it ahead of
 * ops.dispatch, so pinned batch hogs there outrank every class. */
J313_INLINE __u32 j313_enqueue_dsq(__u32 cls)
{
    switch (cls) {
    case CLS_RT_INTERACTIVE: return DSQ_RT_INTERACTIVE;
    case CLS_COMPOSITOR:     return DSQ_COMPOSITOR;
    case CLS_FOCUSED:        return DSQ_FOCUSED;
    case CLS_BATCH_BG:       return DSQ_BATCH_BG;
    default:                 return DSQ_NORMAL;
    }
}

/* ops.dispatch drain order for a CPU; writes up to J313_NR_ORDER entries into
 * out and returns how many.  starved has bit (1 << dsq) set for every DSQ whose
 * head has waited longer than J313_STARVE_NS; those entries move to the front
 * (in their usual order) because strict class priority alone lets a steady
 * higher class outwait the watchdog. */
J313_INLINE __u32 j313_dispatch_order(__u32 is_p, __u32 reg, __u32 spill,
                                      __u32 starved, __u32 out[J313_NR_ORDER])
{
    __u32 base[J313_NR_ORDER];
    __u32 n = 0, k = 0, i;
    if (is_p) {
        base[n++] = DSQ_RT_INTERACTIVE;
        base[n++] = DSQ_COMPOSITOR;
        base[n++] = DSQ_FOCUSED;
        /* Firestorm takes E-capable NORMAL in cool/warm (only restricted in
         * hot-stress) and E-capable BATCH_BG whenever P-spill is active. */
        base[n++] = DSQ_NORMAL | (reg < REGIME_HOT_STRESS ? 0U : J313_PINNED_ONLY);
        base[n++] = DSQ_BATCH_BG | (spill ? 0U : J313_PINNED_ONLY);
    } else {
        base[n++] = DSQ_RT_INTERACTIVE;
        /* E-pinned COMPOSITOR/FOCUSED keep their class rank here; E-capable
         * ones are left for Firestorm until NORMAL and BATCH_BG are empty. */
        base[n++] = DSQ_COMPOSITOR | J313_PINNED_ONLY;
        base[n++] = DSQ_FOCUSED | J313_PINNED_ONLY;
        base[n++] = DSQ_NORMAL;
        base[n++] = DSQ_BATCH_BG;
        base[n++] = DSQ_FOCUSED;
        base[n++] = DSQ_COMPOSITOR;
    }
    for (i = 0; i < J313_NR_ORDER; i++)
        if (i < n && (starved & (1U << (base[i] & J313_DSQ_MASK))))
            out[k++] = base[i];
    for (i = 0; i < J313_NR_ORDER; i++)
        if (i < n && !(starved & (1U << (base[i] & J313_DSQ_MASK))))
            out[k++] = base[i];
    return k;
}

#endif /* J313_ROUTE_H */
