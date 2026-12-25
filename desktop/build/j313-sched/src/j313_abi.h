#ifndef J313_ABI_H
#define J313_ABI_H

#ifndef __BPF__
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

#define J313_FOCUS_STALE_NS    500000000ULL
#define J313_POLICY_STALE_NS   15000000000ULL
#define J313_STARVE_NS         250000000ULL
#define J313_OVERDUE_NS        1000000000ULL
#define J313_RESCUE_SCAN_NS    20000000ULL
#define J313_SLICE_DFL_NS      4000000ULL
#define J313_VBLANK_LEAD_NS    2000000ULL
#define J313_VBLANK_PREEMPT_NS 4000000ULL
#define J313_WATCHDOG_MS       5000U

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
    REGIME_COOL_AC    = 0,
    REGIME_COOL_BAT   = 1,
    REGIME_WARM       = 2,
    REGIME_HOT_STRESS = 3,
};

#define J313_FOCUS_FLAG_ANIMATING  (1U << 0)

#define J313_POLICY_FLAG_PSI_HIGH  (1U << 0)
#define J313_POLICY_FLAG_ON_BAT    (1U << 1)
#define J313_POLICY_FLAG_PINNED    (1U << 2)

struct j313_focus {
    __u32 seq;
    __u32 compositor_tgid;
    __u32 focused_tgid;
    __u32 focused_aux_tgid;
    __u64 frame_start_ns;
    __u64 next_vblank_ns;
    __u32 refresh_mhz;
    __u32 flags;
    __u32 reserved[6];
};

struct j313_policy {
    __u32 seq;
    __u32 regime;
    __u32 batch_slice_us;
    __u32 allow_p_spill;
    __u32 p_cap_hint;
    __u32 flags;
    __u64 updated_ns;
    __u32 e_cap_hint;
    __u32 reserved[7];
};

#define J313_LAT_BUCKETS 8
struct j313_stats {
    __u64 dispatches[CLS_COUNT];
    __u64 direct_local;
    __u64 preempt_kicks;
    __u64 starve_boosts;
    __u64 p_spills;
    __u64 affinity_fallbacks;
    __u64 wake_lat_buckets[J313_LAT_BUCKETS];
};

struct j313_exit_state {
    __u32 kind;
    __s32 exit_cpu;
    __s64 exit_code;
    char  reason[128];
};

#endif
