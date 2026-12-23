/* Shared ABI between j313_sched.bpf.c (Clang 19 BPF) and Zig daemons
 * (j313-schedd, j313-schedctl, segel, root-helper, obs-sampler).
 *
 * All mmap'd structs are 64-byte cache-line sized with explicit padding so
 * Clang BPF and Zig extern structs have identical size and field offsets
 * (verified at compile time and in abi.zig tests).
 */
#ifndef J313_ABI_H
#define J313_ABI_H

#ifdef __BPF__
/* vmlinux.h defines __u32/__u64/__s32/__s64 or u32/u64/s32/s64 */
#else
#include <stdint.h>
typedef uint32_t __u32;
typedef uint64_t __u64;
typedef int32_t  __s32;
typedef int64_t  __s64;
#endif

#define J313_PIN_DIR_DEFAULT "/sys/fs/bpf/j313_sched"

/* Fixed J313 M1 silicon topology: CPUs 0..3 Icestorm (E), CPUs 4..7 Firestorm (P). */
#define J313_NR_CPUS   8
#define J313_E_START   0
#define J313_E_END     4
#define J313_P_START   4
#define J313_P_END     8
#define J313_E_MASK    0x0FULL
#define J313_P_MASK    0xF0ULL

/* Safety & staleness bounds (nanoseconds). */
#define J313_FOCUS_STALE_NS    500000000ULL   /* 500 ms segel heartbeat timeout */
#define J313_POLICY_STALE_NS   15000000000ULL /* 15 s obs-sampler timeout       */
#define J313_STARVE_NS         250000000ULL   /* 250 ms DSQ-head starve floor    */
#define J313_OVERDUE_NS        1000000000ULL  /* 1 s: rescued from anywhere in a DSQ */
#define J313_RESCUE_SCAN_NS    20000000ULL    /* one rescue scan per CPU per 20 ms */
#define J313_SLICE_DFL_NS      4000000ULL     /* FOCUSED/NORMAL, stale-policy batch */
#define J313_VBLANK_LEAD_NS    2000000ULL     /* 2 ms compositor vblank lead    */
#define J313_VBLANK_PREEMPT_NS 4000000ULL     /* <4 ms to vblank: preempt P     */
#define J313_WATCHDOG_MS       5000U          /* 5 s strict sched_ext watchdog  */

/* BPF_F_MMAPABLE maps align to ARM64 16 KiB pages on linux-asahi. */
#define J313_PAGE_SIZE         16384U

enum j313_dsq {
    DSQ_RT_INTERACTIVE = 1,
    DSQ_COMPOSITOR     = 2,
    DSQ_FOCUSED        = 3,
    DSQ_NORMAL         = 4,
    DSQ_BATCH_BG       = 5,
};

enum j313_class {
    CLS_RT_INTERACTIVE = 0,
    CLS_COMPOSITOR     = 1,
    CLS_FOCUSED        = 2,
    CLS_NORMAL         = 3,
    CLS_BATCH_BG       = 4,
    CLS_COUNT          = 5,
};

enum j313_regime {
    REGIME_COOL_AC    = 0, /* AC, heatpipe < 6 W, temp < 52 C, PSI low   */
    REGIME_COOL_BAT   = 1, /* Battery, cool: no P-core spill for batch   */
    REGIME_WARM       = 2, /* Heatpipe >= 6 W (5 W bat) or temp >= 52 C  */
    REGIME_HOT_STRESS = 3, /* Heatpipe >= 9 W, temp >= 58 C, or PSI >10% */
};

#define J313_FOCUS_FLAG_ANIMATING  (1U << 0)

#define J313_POLICY_FLAG_PSI_HIGH  (1U << 0)
#define J313_POLICY_FLAG_ON_BAT    (1U << 1)
#define J313_POLICY_FLAG_PINNED    (1U << 2) /* manual j313-schedctl override */

/* Pinned /sys/fs/bpf/j313_sched/focus_map (ARRAY, 1 elem, BPF_F_MMAPABLE). */
struct j313_focus {
    __u32 seq;              /* even = stable, odd = writer in progress      */
    __u32 compositor_tgid;  /* segel PID                                    */
    __u32 focused_tgid;     /* focused Wayland client PID (0 = none)        */
    __u32 focused_aux_tgid; /* optional helper (e.g. focused browser GPU)   */
    __u64 frame_start_ns;   /* CLOCK_MONOTONIC at onOutputFrame entry       */
    __u64 next_vblank_ns;   /* expected next vblank deadline                */
    __u32 refresh_mhz;      /* 60000 or 120000                              */
    __u32 flags;            /* J313_FOCUS_FLAG_*                            */
    __u32 reserved[6];      /* pad to 64 bytes                              */
};

/* Pinned /sys/fs/bpf/j313_sched/policy_map (ARRAY, 1 elem, BPF_F_MMAPABLE). */
struct j313_policy {
    __u32 seq;              /* even = stable, odd = writer in progress      */
    __u32 regime;           /* enum j313_regime                             */
    __u32 batch_slice_us;   /* 6000 cool_ac, 4000 cool_bat, 3000 warm, 2000 hot */
    __u32 allow_p_spill;    /* 1 only in REGIME_COOL_AC                     */
    __u32 p_cap_hint;       /* 0 = uncapped, 1..1024 scx_bpf_cpuperf_set()  */
    __u32 flags;            /* J313_POLICY_FLAG_*                           */
    __u64 updated_ns;       /* CLOCK_MONOTONIC; >15 s stale => safe default */
    __u32 e_cap_hint;       /* 0 = uncapped, 1..1024 BATCH_BG hint on E     */
    __u32 reserved[7];      /* pad to 64 bytes                              */
};

/* Pinned /sys/fs/bpf/j313_sched/stats_map (PERCPU_ARRAY, 1 elem). */
#define J313_LAT_BUCKETS 8
struct j313_stats {
    __u64 dispatches[CLS_COUNT];       /* per-class dispatch count          */
    __u64 direct_local;                /* select_cpu SCX_DSQ_LOCAL hits     */
    __u64 preempt_kicks;               /* SCX_KICK_PREEMPT count            */
    __u64 starve_boosts;               /* >1 s waiters rescued from a DSQ   */
    __u64 p_spills;                    /* BATCH_BG run on P-core in COOL_AC */
    __u64 affinity_fallbacks;          /* pinned tasks from skipped DSQs    */
    __u64 wake_lat_buckets[J313_LAT_BUCKETS]; /* <50u,<200u,<500u,<1m,<2m,<5m,<15m,>=15m */
};

/* Internal exit_map (ARRAY, 1 elem) written by j313_exit(). */
struct j313_exit_state {
    __u32 kind;
    __s32 exit_cpu;
    __s64 exit_code;
    char  reason[128];
};

#endif /* J313_ABI_H */
