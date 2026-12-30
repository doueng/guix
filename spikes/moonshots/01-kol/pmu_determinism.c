#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/perf_event.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

/*
 * KÖL (Keel) Hardest-Unknown Stress Test #1:
 * Apple M1 Hardware PMU Determinism & Interrupt Skid Probe
 * (Firestorm P-core CPU 4 vs Icestorm E-core CPU 0)
 *
 * Tests:
 *  W1. Pure deterministic branchy compute (CRC + graph walk + SplitMix64), 100 runs
 *      on Firestorm (CPU 4) and Icestorm (CPU 0) across generic HW and raw Apple PMU events
 *      (with corrected Apple M1 event names: 0x95 INT_LD, 0x96 INT_ST, 0x9a SIMD_ALU, 0x9b LDST).
 *  Cross-cluster parity: separate pinned runs on P-core (CPU 4) vs E-core (CPU 0).
 *  W2. Syscall boundary perturbation (exclude_kernel=1 across 100 syscalls: 50 getpid + 25 write + 25 read).
 *  W3. ARMv8.1 LSE atomics (ldaddal) vs LL/SC (ldaxr/stlxr) uncontended & contended drift.
 *  W4a. Baseline PMU overflow interrupt skid (perf mmap ring, fresh counter per trial).
 *  W4b. High-N (N=5000 fresh 1-shot trials per workload/cluster) PMI skid tail vs branch density
 *       across 3 workloads:
 *         (A) branchy compute (W1)
 *         (B) tight taken-branch loop (subs/b.ne)
 *         (C) unrolled not-taken conditional branch chain (32x cmp+b.eq per iter)
 *       reporting min, p50, p99, p99.9, max, mean, measured br/cycle, and threshold exceedances
 *       against KÖL's original guards (32 / 128) and rr's Apple M1 skid_size (1000).
 */

#define N_RUNS 100
#define RING_DATA_PAGES 16
#define ONESHOT_RING_PAGES 1
#define W4B_TRIALS 10000

static long perf_event_open_sys(struct perf_event_attr *hw_event, pid_t pid,
                                int cpu, int group_fd, unsigned long flags) {
    return syscall(__NR_perf_event_open, hw_event, pid, cpu, group_fd, flags);
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint64_t read_cntfrq(void) {
    uint64_t v;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(v));
    return v;
}

static int read_pmu_type(const char *name) {
    char path[256];
    snprintf(path, sizeof(path), "/sys/bus/event_source/devices/%s/type", name);
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    int t = -1;
    if (fscanf(f, "%d", &t) != 1) t = -1;
    fclose(f);
    return t;
}

static int pin_to_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) return -1;
    sched_yield();
    int cur = sched_getcpu();
    if (cur != cpu) {
        sched_yield();
        cur = sched_getcpu();
    }
    return (cur == cpu) ? 0 : -1;
}

static int cmp_i64(const void *a, const void *b) {
    int64_t x = *(const int64_t *)a;
    int64_t y = *(const int64_t *)b;
    return (x > y) - (x < y);
}

/* Deterministic graph + branchy CRC + SplitMix64 workload.
 * Marked noinline + volatile sink to prevent dead-code elimination. */
static volatile uint64_t g_sink = 0;

__attribute__((noinline))
static uint64_t workload_pure_compute(uint64_t seed) {
    uint64_t s = seed;
    uint32_t crc = 0xFFFFFFFFu;
    uint32_t adj[64];
    for (uint32_t i = 0; i < 64; i++) {
        s += 0x9e3779b97f4a7c15ULL;
        uint64_t z = s;
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
        z ^= (z >> 31);
        adj[i] = (uint32_t)(z & 63u);
    }

    uint64_t acc = 0;
    uint32_t cur = 0;
    for (uint32_t step = 0; step < 8192; step++) {
        if ((s & 1ULL) != 0) {
            cur = adj[cur];
            crc ^= cur;
        } else {
            cur = (cur + 7u) & 63u;
            crc = (crc >> 1) ^ ((crc & 1u) ? 0xEDB88320u : 0u);
        }
        if ((step & 15u) == 0) {
            for (int b = 0; b < 8; b++) {
                crc = (crc >> 1) ^ ((crc & 1u) ? 0xEDB88320u : 0u);
            }
        }
        s = s * 6364136223846793005ULL + 1442695040888963407ULL;
        acc ^= (((uint64_t)crc << 32) | (s >> 32)) ^ cur;
    }
    return acc;
}

/* 100 syscalls: 50x getpid + 25x pipe write + 25x pipe read */
__attribute__((noinline))
static uint64_t workload_with_syscalls(uint64_t seed, int pipe_rd, int pipe_wr) {
    uint64_t acc = workload_pure_compute(seed);
    uint64_t buf = acc;
    for (int i = 0; i < 50; i++) {
        long pid = syscall(SYS_getpid);
        acc ^= (uint64_t)pid + (uint64_t)i;
        if ((i & 1) == 0) {
            ssize_t w = syscall(SYS_write, pipe_wr, &buf, sizeof(buf));
            ssize_t r = syscall(SYS_read, pipe_rd, &buf, sizeof(buf));
            acc ^= (uint64_t)(w + r) + buf;
        }
    }
    return acc;
}

/* Workload B for W4b: tight taken-branch loop (subs + b.ne: 1 branch per 2 insns) */
__attribute__((noinline))
static uint64_t workload_tight_branch_loop(uint64_t iters) {
    uint64_t n = iters;
    __asm__ volatile(
        "1:\n"
        "subs %0, %0, #1\n"
        "b.ne 1b\n"
        : "+r"(n)
        :
        : "cc"
    );
    return n;
}

/* Workload C for W4b: chain of 64 independent not-taken b.eq conditional branches per iter.
 * Zero register dependency; hits Firestorm's peak ~2.0 br/cycle and deeper ROB occupancy. */
#define NT_BEQ_1  "b.eq 2f\n"
#define NT_BEQ_4  NT_BEQ_1 NT_BEQ_1 NT_BEQ_1 NT_BEQ_1
#define NT_BEQ_16 NT_BEQ_4 NT_BEQ_4 NT_BEQ_4 NT_BEQ_4
#define NT_BEQ_64 NT_BEQ_16 NT_BEQ_16 NT_BEQ_16 NT_BEQ_16

__attribute__((noinline))
static uint64_t workload_not_taken_chain(uint64_t outer_iters, uint64_t nonzero_val) {
    uint64_t n = outer_iters | 1ULL;
    __asm__ volatile(
        "cmp %0, #0\n"
        "1:\n"
        NT_BEQ_64
        "subs %0, %0, #1\n"
        "b.ne 1b\n"
        "2:\n"
        : "+r"(n)
        : "r"(nonzero_val)
        : "cc"
    );
    return n ^ nonzero_val;
}

/* Explicit LSE atomic add loop (single instruction, no retry loop) */
__attribute__((noinline))
static uint64_t workload_lse_atomics(volatile uint64_t *target, int iters) {
    uint64_t sum = 0;
    for (int i = 0; i < iters; i++) {
        uint64_t old;
        uint64_t one = 1;
        __asm__ volatile(
            "ldaddal %1, %0, [%2]"
            : "=&r"(old)
            : "r"(one), "r"(target)
            : "memory"
        );
        sum += old;
    }
    return sum;
}

/* Explicit LL/SC (ldaxr/stlxr) atomic add loop (can retry under contention or IRQ!) */
__attribute__((noinline))
static uint64_t workload_llsc_atomics(volatile uint64_t *target, int iters) {
    uint64_t sum = 0;
    for (int i = 0; i < iters; i++) {
        uint64_t old, tmp;
        uint32_t status;
        __asm__ volatile(
            "1:\n"
            "ldaxr %0, [%3]\n"
            "add   %1, %0, #1\n"
            "stlxr %w2, %1, [%3]\n"
            "cbnz  %w2, 1b\n"
            : "=&r"(old), "=&r"(tmp), "=&r"(status)
            : "r"(target)
            : "memory"
        );
        sum += old;
    }
    return sum;
}

struct stats {
    uint64_t min;
    uint64_t max;
    double mean;
    double stddev;
    int multiplexed;
};

static struct stats compute_stats(const uint64_t *vals, int n, int mux) {
    struct stats st;
    st.min = UINT64_MAX;
    st.max = 0;
    double sum = 0.0;
    for (int i = 0; i < n; i++) {
        if (vals[i] < st.min) st.min = vals[i];
        if (vals[i] > st.max) st.max = vals[i];
        sum += (double)vals[i];
    }
    st.mean = sum / (double)n;
    double var = 0.0;
    for (int i = 0; i < n; i++) {
        double d = (double)vals[i] - st.mean;
        var += d * d;
    }
    st.stddev = sqrt(var / (double)n);
    st.multiplexed = mux;
    return st;
}

struct pmu_event_def {
    const char *name;
    bool is_raw;
    uint64_t code;
};

/* Corrected Apple M1 event labels matching upstream drivers/perf/apple_m1_cpu_pmu.c:
 *   0x95 = INST_INT_LD, 0x96 = INST_INT_ST, 0x9a = INST_SIMD_ALU, 0x9b = INST_LDST */
static const struct pmu_event_def k_events[] = {
    { "HW_INSTRUCTIONS",    false, PERF_COUNT_HW_INSTRUCTIONS },
    { "HW_BRANCH_INST",     false, PERF_COUNT_HW_BRANCH_INSTRUCTIONS },
    { "HW_BRANCH_MISSES",   false, PERF_COUNT_HW_BRANCH_MISSES },
    { "HW_CPU_CYCLES",      false, PERF_COUNT_HW_CPU_CYCLES },
    { "RAW_0x8c_INST_ALL",  true,  0x8c },
    { "RAW_0x8d_BRANCH",    true,  0x8d },
    { "RAW_0x8e_BR_CALL",   true,  0x8e },
    { "RAW_0x8f_BR_RET",    true,  0x8f },
    { "RAW_0x90_BR_TAKEN",  true,  0x90 },
    { "RAW_0x95_INT_LD",    true,  0x95 },
    { "RAW_0x96_INT_ST",    true,  0x96 },
    { "RAW_0x9a_SIMD_ALU",  true,  0x9a },
    { "RAW_0x9b_LDST",      true,  0x9b },
    { "RAW_0x02_CYCLES",    true,  0x02 },
    { "RAW_0xcb_BR_MISP",   true,  0xcb },
};
#define N_EVENTS (sizeof(k_events) / sizeof(k_events[0]))

static int open_single_event(int pmu_type, const struct pmu_event_def *ev) {
    struct perf_event_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.size = sizeof(attr);
    if (ev->is_raw) {
        attr.type = (uint32_t)pmu_type;
        attr.config = ev->code;
    } else {
        attr.type = PERF_TYPE_HARDWARE;
        attr.config = ((uint64_t)(uint32_t)pmu_type << 32) | ev->code;
    }
    attr.disabled = 1;
    attr.exclude_kernel = 1;
    attr.exclude_hv = 1;
    attr.read_format = PERF_FORMAT_TOTAL_TIME_ENABLED | PERF_FORMAT_TOTAL_TIME_RUNNING;
    return (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
}

struct read_single {
    uint64_t value;
    uint64_t time_enabled;
    uint64_t time_running;
};

static int measure_event_workload(int fd, int mode, int pipe_rd, int pipe_wr,
                                  volatile uint64_t *atomic_var,
                                  uint64_t *out_vals, int n_runs, int *out_mux) {
    *out_mux = 0;
    uint64_t w = workload_pure_compute(0x12345678ULL);
    g_sink ^= w;

    for (int i = 0; i < n_runs; i++) {
        ioctl(fd, PERF_EVENT_IOC_RESET, 0);
        __asm__ volatile("isb" ::: "memory");
        ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
        __asm__ volatile("isb" ::: "memory");

        uint64_t r = 0;
        if (mode == 0) {
            r = workload_pure_compute(0xA5A5A5A5DEADBEEFULL);
        } else if (mode == 1) {
            r = workload_with_syscalls(0xA5A5A5A5DEADBEEFULL, pipe_rd, pipe_wr);
        } else if (mode == 2) {
            r = workload_lse_atomics(atomic_var, 4096);
        } else if (mode == 3) {
            r = workload_llsc_atomics(atomic_var, 4096);
        }

        __asm__ volatile("isb" ::: "memory");
        ioctl(fd, PERF_EVENT_IOC_DISABLE, 0);
        g_sink ^= r;

        struct read_single rs;
        ssize_t got = read(fd, &rs, sizeof(rs));
        if (got != (ssize_t)sizeof(rs)) return -1;
        if (rs.time_running < rs.time_enabled) (*out_mux)++;
        out_vals[i] = rs.value;
    }
    return 0;
}

/* Contender thread for W3 atomic contention test */
struct contender_arg {
    int cpu;
    volatile uint64_t *target;
    atomic_int *stop_flag;
    atomic_int *ready_flag;
};

static void *contender_thread(void *p) {
    struct contender_arg *arg = (struct contender_arg *)p;
    pin_to_cpu(arg->cpu);
    atomic_store(arg->ready_flag, 1);
    while (!atomic_load_explicit(arg->stop_flag, memory_order_relaxed)) {
        uint64_t old;
        uint64_t one = 1;
        __asm__ volatile("ldaddal %1, %0, [%2]"
                         : "=&r"(old) : "r"(one), "r"(arg->target) : "memory");
    }
    return NULL;
}

/* Measure branches/cycle of a skid workload on a given pinned CPU */
static double measure_br_per_cycle(int cpu, int pmu_type, int wl_kind) {
    if (pin_to_cpu(cpu) != 0) return 0.0;
    struct pmu_event_def ev_br  = { "br",  true, 0x8d };
    struct pmu_event_def ev_cyc = { "cyc", true, 0x02 };
    int fd_br  = open_single_event(pmu_type, &ev_br);
    int fd_cyc = open_single_event(pmu_type, &ev_cyc);
    if (fd_br < 0 || fd_cyc < 0) {
        if (fd_br >= 0) close(fd_br);
        if (fd_cyc >= 0) close(fd_cyc);
        return 0.0;
    }
    uint64_t tot_br = 0, tot_cyc = 0;
    for (int i = 0; i < 10; i++) {
        ioctl(fd_br, PERF_EVENT_IOC_RESET, 0);
        ioctl(fd_cyc, PERF_EVENT_IOC_RESET, 0);
        ioctl(fd_br, PERF_EVENT_IOC_ENABLE, 0);
        ioctl(fd_cyc, PERF_EVENT_IOC_ENABLE, 0);
        if (wl_kind == 0) {
            g_sink ^= workload_pure_compute(0x11223344ULL + (uint64_t)i);
        } else if (wl_kind == 1) {
            g_sink ^= workload_tight_branch_loop(30000);
        } else {
            g_sink ^= workload_not_taken_chain(1000, 0x1234567ULL + (uint64_t)i);
        }
        ioctl(fd_br, PERF_EVENT_IOC_DISABLE, 0);
        ioctl(fd_cyc, PERF_EVENT_IOC_DISABLE, 0);
        struct read_single rb, rc;
        if (read(fd_br, &rb, sizeof(rb)) == (ssize_t)sizeof(rb) &&
            read(fd_cyc, &rc, sizeof(rc)) == (ssize_t)sizeof(rc)) {
            tot_br  += rb.value;
            tot_cyc += rc.value;
        }
    }
    close(fd_br);
    close(fd_cyc);
    return (tot_cyc > 0) ? ((double)tot_br / (double)tot_cyc) : 0.0;
}

/* W4a: Baseline PMU Overflow Interrupt Skid probe (n=30 1-shot + periodic delta) */
static void run_skid_probe(const char *cluster_name, int cpu, int pmu_type,
                           const char *ev_name, uint64_t raw_code, uint64_t period) {
    if (pin_to_cpu(cpu) != 0) {
        printf("  [%s] pin to CPU %d failed\n", cluster_name, cpu);
        return;
    }

    long page_size = sysconf(_SC_PAGESIZE);
    size_t mmap_len = (size_t)(1 + RING_DATA_PAGES) * (size_t)page_size;
    size_t one_len  = (size_t)(1 + ONESHOT_RING_PAGES) * (size_t)page_size;
    size_t one_data_sz = (size_t)ONESHOT_RING_PAGES * (size_t)page_size;

    struct perf_event_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.size = sizeof(attr);
    attr.type = (uint32_t)pmu_type;
    attr.config = raw_code;
    attr.sample_period = period;
    attr.sample_type = PERF_SAMPLE_IP | PERF_SAMPLE_READ;
    attr.disabled = 1;
    attr.exclude_kernel = 1;
    attr.exclude_hv = 1;
    attr.wakeup_events = 1;

    int fd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
    if (fd < 0) {
        printf("  [%s %s period=%" PRIu64 "] perf_event_open failed: errno=%d (%s)\n",
               cluster_name, ev_name, period, errno, strerror(errno));
        return;
    }

    void *ring = mmap(NULL, mmap_len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (ring == MAP_FAILED) {
        printf("  [%s %s] mmap failed: errno=%d (%s)\n",
               cluster_name, ev_name, errno, strerror(errno));
        close(fd);
        return;
    }

    struct perf_event_mmap_page *meta = (struct perf_event_mmap_page *)ring;
    uint8_t *data = (uint8_t *)ring + page_size;
    size_t data_size = (size_t)RING_DATA_PAGES * (size_t)page_size;

    int64_t oneshot_skids[64];
    int n_oneshot = 0;
    for (int run = 0; run < 30; run++) {
        int sfd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
        if (sfd < 0) break;
        void *sring = mmap(NULL, one_len, PROT_READ | PROT_WRITE, MAP_SHARED, sfd, 0);
        if (sring == MAP_FAILED) { close(sfd); break; }
        struct perf_event_mmap_page *smeta = (struct perf_event_mmap_page *)sring;
        uint8_t *sdata = (uint8_t *)sring + page_size;

        ioctl(sfd, PERF_EVENT_IOC_ENABLE, 0);
        uint64_t a = workload_pure_compute(0x5555666677778888ULL + (uint64_t)run);
        a ^= workload_pure_compute(0x9999AAAABBBBCCCCULL + (uint64_t)run);
        g_sink ^= a;
        ioctl(sfd, PERF_EVENT_IOC_DISABLE, 0);

        uint64_t h = __atomic_load_n(&smeta->data_head, __ATOMIC_ACQUIRE);
        uint64_t t = smeta->data_tail;
        while (t < h) {
            struct perf_event_header hdr;
            for (size_t k = 0; k < sizeof(hdr); k++)
                ((uint8_t *)&hdr)[k] = sdata[(t + k) % one_data_sz];
            if (hdr.size == 0) break;
            if (hdr.type == PERF_RECORD_SAMPLE && hdr.size >= sizeof(hdr) + 16) {
                uint64_t rec[2];
                for (size_t k = 0; k < sizeof(rec); k++)
                    ((uint8_t *)rec)[k] = sdata[(t + sizeof(hdr) + k) % one_data_sz];
                oneshot_skids[n_oneshot++] = (int64_t)rec[1] - (int64_t)period;
                break;
            }
            t += hdr.size;
        }
        munmap(sring, one_len);
        close(sfd);
    }

    if (n_oneshot > 0) {
        int64_t os_min = INT64_MAX, os_max = INT64_MIN;
        double os_sum = 0.0;
        for (int i = 0; i < n_oneshot; i++) {
            if (oneshot_skids[i] < os_min) os_min = oneshot_skids[i];
            if (oneshot_skids[i] > os_max) os_max = oneshot_skids[i];
            os_sum += (double)oneshot_skids[i];
        }
        printf("  [%s %-17s period=%7" PRIu64 "] 1-shot overshoot (n=%2d): min=%+5" PRId64
               " max=%+5" PRId64 " mean=%+6.1f | ",
               cluster_name, ev_name, period, n_oneshot, os_min, os_max, os_sum / (double)n_oneshot);
    } else {
        printf("  [%s %-17s period=%7" PRIu64 "] 1-shot: 0 samples | ", cluster_name, ev_name, period);
    }

    ioctl(fd, PERF_EVENT_IOC_RESET, 0);
    ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
    uint64_t acc = 0;
    for (int i = 0; i < 40; i++) {
        acc ^= workload_pure_compute(0x1111222233334444ULL + (uint64_t)i);
    }
    g_sink ^= acc;
    ioctl(fd, PERF_EVENT_IOC_DISABLE, 0);

    uint64_t head = __atomic_load_n(&meta->data_head, __ATOMIC_ACQUIRE);
    uint64_t tail = meta->data_tail;
    uint64_t prev_val = 0;
    int64_t skids[512];
    int n_samples = 0;

    while (tail < head && n_samples < 512) {
        struct perf_event_header hdr;
        for (size_t k = 0; k < sizeof(hdr); k++)
            ((uint8_t *)&hdr)[k] = data[(tail + k) % data_size];
        if (hdr.size == 0) break;
        if (hdr.type == PERF_RECORD_SAMPLE && hdr.size >= sizeof(hdr) + 16) {
            uint64_t rec[2];
            for (size_t k = 0; k < sizeof(rec); k++)
                ((uint8_t *)rec)[k] = data[(tail + sizeof(hdr) + k) % data_size];
            uint64_t val = rec[1];
            if (prev_val > 0) {
                skids[n_samples++] = (int64_t)(val - prev_val) - (int64_t)period;
            }
            prev_val = val;
        }
        tail += hdr.size;
    }
    __atomic_store_n(&meta->data_tail, head, __ATOMIC_RELEASE);

    if (n_samples == 0) {
        printf("periodic: 0 samples\n");
    } else {
        int64_t min_s = INT64_MAX, max_s = INT64_MIN;
        double sum_s = 0.0;
        for (int i = 0; i < n_samples; i++) {
            if (skids[i] < min_s) min_s = skids[i];
            if (skids[i] > max_s) max_s = skids[i];
            sum_s += (double)skids[i];
        }
        double mean_s = sum_s / (double)n_samples;
        double var_s = 0.0;
        for (int i = 0; i < n_samples; i++) {
            double d = (double)skids[i] - mean_s;
            var_s += d * d;
        }
        printf("periodic delta-period (n=%3d): min=%+5" PRId64 " max=%+5" PRId64 " sd=%5.1f\n",
               n_samples, min_s, max_s, sqrt(var_s / (double)n_samples));
    }

    munmap(ring, mmap_len);
    close(fd);
}

/* W4b: High-N 1-shot skid tail probe across varying branch densities (RAW_0x8d_BRANCH) */
static void run_skid_tail_workload(const char *cluster_name, int cpu, int pmu_type,
                                   const char *wl_name, int wl_kind,
                                   uint64_t period, int n_trials) {
    if (pin_to_cpu(cpu) != 0) {
        printf("  [%s %-16s] pin to CPU %d failed\n", cluster_name, wl_name, cpu);
        return;
    }

    double br_per_cyc = measure_br_per_cycle(cpu, pmu_type, wl_kind);

    long page_size = sysconf(_SC_PAGESIZE);
    size_t one_len = (size_t)(1 + ONESHOT_RING_PAGES) * (size_t)page_size;
    size_t one_data_sz = (size_t)ONESHOT_RING_PAGES * (size_t)page_size;

    struct perf_event_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.size = sizeof(attr);
    attr.type = (uint32_t)pmu_type;
    attr.config = 0x8d; /* RAW_0x8d_BRANCH */
    attr.sample_period = period;
    attr.sample_type = PERF_SAMPLE_IP | PERF_SAMPLE_READ;
    attr.disabled = 1;
    attr.exclude_kernel = 1;
    attr.exclude_hv = 1;
    attr.wakeup_events = 1;

    int64_t *skids = malloc((size_t)n_trials * sizeof(int64_t));
    if (!skids) return;
    int got = 0;

    uint64_t t0 = now_ns();
    for (int i = 0; i < n_trials; i++) {
        int sfd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
        if (sfd < 0) break;
        void *sring = mmap(NULL, one_len, PROT_READ | PROT_WRITE, MAP_SHARED, sfd, 0);
        if (sring == MAP_FAILED) { close(sfd); break; }
        struct perf_event_mmap_page *smeta = (struct perf_event_mmap_page *)sring;
        uint8_t *sdata = (uint8_t *)sring + page_size;

        ioctl(sfd, PERF_EVENT_IOC_ENABLE, 0);
        if (wl_kind == 0) {
            g_sink ^= workload_pure_compute(0x5555666677778888ULL + (uint64_t)i);
        } else if (wl_kind == 1) {
            g_sink ^= workload_tight_branch_loop(period + 4096);
        } else {
            /* 65 branches per outer iter -> enough iters to guarantee overflow */
            uint64_t outer = (period / 65ULL) + 64ULL;
            g_sink ^= workload_not_taken_chain(outer, 0x1234567ULL + (uint64_t)i);
        }
        ioctl(sfd, PERF_EVENT_IOC_DISABLE, 0);

        uint64_t h = __atomic_load_n(&smeta->data_head, __ATOMIC_ACQUIRE);
        uint64_t t = smeta->data_tail;
        while (t < h) {
            struct perf_event_header hdr;
            for (size_t k = 0; k < sizeof(hdr); k++)
                ((uint8_t *)&hdr)[k] = sdata[(t + k) % one_data_sz];
            if (hdr.size == 0) break;
            if (hdr.type == PERF_RECORD_SAMPLE && hdr.size >= sizeof(hdr) + 16) {
                uint64_t rec[2];
                for (size_t k = 0; k < sizeof(rec); k++)
                    ((uint8_t *)rec)[k] = sdata[(t + sizeof(hdr) + k) % one_data_sz];
                skids[got++] = (int64_t)rec[1] - (int64_t)period;
                break;
            }
            t += hdr.size;
        }
        munmap(sring, one_len);
        close(sfd);
    }
    uint64_t t1 = now_ns();

    if (got == 0) {
        printf("  %-10s | %-16s | 0 samples collected!\n", cluster_name, wl_name);
        free(skids);
        return;
    }

    double sum = 0.0;
    int gt32 = 0, gt128 = 0, gt1000 = 0;
    for (int i = 0; i < got; i++) {
        sum += (double)skids[i];
        if (skids[i] > 32) gt32++;
        if (skids[i] > 128) gt128++;
        if (skids[i] > 1000) gt1000++;
    }
    qsort(skids, (size_t)got, sizeof(int64_t), cmp_i64);
    int64_t s_min  = skids[0];
    int64_t s_p50  = skids[got / 2];
    int64_t s_p99  = skids[(got * 99) / 100];
    int64_t s_p999 = skids[(got * 999) / 1000];
    int64_t s_max  = skids[got - 1];

    printf("  %-10s | %-16s | %5.2f | %5d | %+4" PRId64 " | %+4" PRId64 " | %+4" PRId64
           " | %+5" PRId64 " | %+5" PRId64 " | %+6.1f | >32:%4d >128:%4d >1k:%2d (%.2fs)\n",
           cluster_name, wl_name, br_per_cyc, got,
           s_min, s_p50, s_p99, s_p999, s_max, sum / (double)got,
           gt32, gt128, gt1000, (double)(t1 - t0) / 1e9);

    free(skids);
}

int main(void) {
    printf("================================================================================\n");
    printf("KÖL Stress Test #1: Apple M1 Hardware PMU Determinism & Skid Probe\n");
    printf("================================================================================\n");

    int p_type = read_pmu_type("apple_firestorm_pmu");
    int e_type = read_pmu_type("apple_icestorm_pmu");
    long page_size = sysconf(_SC_PAGESIZE);
    uint64_t cntfrq = read_cntfrq();

    printf("System: page_size=%ld B | CNTFRQ_EL0=%" PRIu64 " Hz (%.2f ns/tick)\n",
           page_size, cntfrq, 1e9 / (double)cntfrq);
    printf("PMUs:   apple_firestorm_pmu type=%d (CPU 4) | apple_icestorm_pmu type=%d (CPU 0)\n\n",
           p_type, e_type);

    if (p_type < 0 || e_type < 0) {
        fprintf(stderr, "ERROR: Apple PMU sysfs types not found.\n");
        return 1;
    }

    int pipes[2];
    if (pipe(pipes) != 0) {
        perror("pipe");
        return 1;
    }

    struct stats p_w1[N_EVENTS], e_w1[N_EVENTS];
    bool p_ok[N_EVENTS] = {0}, e_ok[N_EVENTS] = {0};
    uint64_t vals[N_RUNS];
    volatile uint64_t atomic_var = 0;

    printf("--- [W1] Pure Deterministic Compute (N=%d runs, exclude_kernel=1) ---\n", N_RUNS);
    printf("%-18s | %-10s | %12s | %12s | %8s | %8s | %s\n",
           "Event", "Cluster", "Min", "Max", "Span", "StdDev", "Verdict");
    printf("-------------------+------------+--------------+--------------+----------+----------+----------\n");

    for (size_t e = 0; e < N_EVENTS; e++) {
        if (pin_to_cpu(4) == 0) {
            int fd = open_single_event(p_type, &k_events[e]);
            if (fd >= 0) {
                int mux = 0;
                if (measure_event_workload(fd, 0, pipes[0], pipes[1], &atomic_var, vals, N_RUNS, &mux) == 0) {
                    p_w1[e] = compute_stats(vals, N_RUNS, mux);
                    p_ok[e] = true;
                    uint64_t span = p_w1[e].max - p_w1[e].min;
                    printf("%-18s | P-core(c4) | %12" PRIu64 " | %12" PRIu64 " | %8" PRIu64 " | %8.2f | %s%s\n",
                           k_events[e].name, p_w1[e].min, p_w1[e].max, span, p_w1[e].stddev,
                           (span == 0 && p_w1[e].min > 0) ? "0-DRIFT" : (p_w1[e].max == 0 ? "ZERO" : "NOISY"),
                           mux ? " [MUX]" : "");
                }
                close(fd);
            } else {
                printf("%-18s | P-core(c4) | open failed: errno=%d (%s)\n",
                       k_events[e].name, errno, strerror(errno));
            }
        }
        if (pin_to_cpu(0) == 0) {
            int fd = open_single_event(e_type, &k_events[e]);
            if (fd >= 0) {
                int mux = 0;
                if (measure_event_workload(fd, 0, pipes[0], pipes[1], &atomic_var, vals, N_RUNS, &mux) == 0) {
                    e_w1[e] = compute_stats(vals, N_RUNS, mux);
                    e_ok[e] = true;
                    uint64_t span = e_w1[e].max - e_w1[e].min;
                    printf("%-18s | E-core(c0) | %12" PRIu64 " | %12" PRIu64 " | %8" PRIu64 " | %8.2f | %s%s\n",
                           k_events[e].name, e_w1[e].min, e_w1[e].max, span, e_w1[e].stddev,
                           (span == 0 && e_w1[e].min > 0) ? "0-DRIFT" : (e_w1[e].max == 0 ? "ZERO" : "NOISY"),
                           mux ? " [MUX]" : "");
                }
                close(fd);
            } else {
                printf("%-18s | E-core(c0) | open failed: errno=%d (%s)\n",
                       k_events[e].name, errno, strerror(errno));
            }
        }
    }

    printf("\n--- [Cross-Cluster Parity] Separate Pinned Runs: Firestorm (CPU 4) vs Icestorm (CPU 0) on W1 ---\n");
    for (size_t e = 0; e < N_EVENTS; e++) {
        if (p_ok[e] && e_ok[e] && (p_w1[e].max == p_w1[e].min) && (e_w1[e].max == e_w1[e].min) && p_w1[e].min > 0) {
            int64_t diff = (int64_t)p_w1[e].min - (int64_t)e_w1[e].min;
            printf("  %-18s: P=%12" PRIu64 "  E=%12" PRIu64 "  delta(P-E)=%+" PRId64 "  => %s\n",
                   k_events[e].name, p_w1[e].min, e_w1[e].min, diff,
                   diff == 0 ? "EXACT PINNED-RUN PARITY" : "CLUSTER DIVERGENCE!");
        }
    }

    printf("\n--- [W2] Syscall Boundary Perturbation (100 syscalls: 50x getpid + 25x write + 25x read, N=%d, exclude_kernel=1) ---\n", N_RUNS);
    const size_t key_events[] = { 0, 1, 4, 5, 8 }; /* HW_INST, HW_BR, RAW 0x8c, 0x8d, 0x90 */
    for (size_t k = 0; k < sizeof(key_events)/sizeof(key_events[0]); k++) {
        size_t e = key_events[k];
        int cpus[2] = { 4, 0 };
        int types[2] = { p_type, e_type };
        const char *names[2] = { "P-core(c4)", "E-core(c0)" };
        for (int c = 0; c < 2; c++) {
            pin_to_cpu(cpus[c]);
            int fd = open_single_event(types[c], &k_events[e]);
            if (fd < 0) continue;
            int mux = 0;
            measure_event_workload(fd, 1, pipes[0], pipes[1], &atomic_var, vals, N_RUNS, &mux);
            struct stats st = compute_stats(vals, N_RUNS, mux);
            printf("  %-18s | %-10s | min=%10" PRIu64 " max=%10" PRIu64 " span=%6" PRIu64 " sd=%6.2f | %s\n",
                   k_events[e].name, names[c], st.min, st.max, st.max - st.min, st.stddev,
                   (st.max == st.min) ? "0-DRIFT" : "DRIFT!");
            close(fd);
        }
    }

    printf("\n--- [W3] LSE Atomics (ldaddal) vs LL/SC (ldaxr/stlxr) Drift (4096 ops, N=%d, P-core c4) ---\n", N_RUNS);
    pin_to_cpu(4);
    const size_t w3_ev_idx[2] = { 4, 5 }; /* RAW_0x8c_INST_ALL, RAW_0x8d_BRANCH */
    const char *w3_ev_lbl[2]  = { "INST_ALL(0x8c)", "BRANCH  (0x8d)" };
    for (int ei = 0; ei < 2; ei++) {
        for (int mode = 2; mode <= 3; mode++) {
            int fd = open_single_event(p_type, &k_events[w3_ev_idx[ei]]);
            int mux = 0;
            measure_event_workload(fd, mode, pipes[0], pipes[1], &atomic_var, vals, N_RUNS, &mux);
            struct stats st = compute_stats(vals, N_RUNS, mux);
            printf("  %-18s (uncontended) | %s: min=%8" PRIu64 " max=%8" PRIu64 " span=%7" PRIu64 " sd=%9.2f | %s\n",
                   mode == 2 ? "LSE ldaddal" : "LL/SC ldaxr+stlxr", w3_ev_lbl[ei],
                   st.min, st.max, st.max - st.min, st.stddev,
                   (st.max == st.min) ? "0-DRIFT" : "DRIFT!");
            close(fd);
        }
    }
    atomic_int stop_flag = 0, ready_flag = 0;
    struct contender_arg carg = { .cpu = 5, .target = &atomic_var, .stop_flag = &stop_flag, .ready_flag = &ready_flag };
    pthread_t th;
    if (pthread_create(&th, NULL, contender_thread, &carg) == 0) {
        while (!atomic_load(&ready_flag)) sched_yield();
        for (int ei = 0; ei < 2; ei++) {
            for (int mode = 2; mode <= 3; mode++) {
                int fd = open_single_event(p_type, &k_events[w3_ev_idx[ei]]);
                int mux = 0;
                measure_event_workload(fd, mode, pipes[0], pipes[1], &atomic_var, vals, N_RUNS, &mux);
                struct stats st = compute_stats(vals, N_RUNS, mux);
                printf("  %-18s (CONTENDED c5)| %s: min=%8" PRIu64 " max=%8" PRIu64 " span=%7" PRIu64 " sd=%9.2f | %s\n",
                       mode == 2 ? "LSE ldaddal" : "LL/SC ldaxr+stlxr", w3_ev_lbl[ei],
                       st.min, st.max, st.max - st.min, st.stddev,
                       (st.max == st.min) ? "0-DRIFT" : "RETRY DRIFT!");
                close(fd);
            }
        }
        atomic_store(&stop_flag, 1);
        pthread_join(th, NULL);
    }

    printf("\n--- [W4a] Baseline Hardware PMU Overflow Interrupt (PMI) Skid Probe (perf mmap ring, n=30) ---\n");
    run_skid_probe("P-core(c4)", 4, p_type, "RAW_0x8c_INST_ALL", 0x8c, 100000);
    run_skid_probe("E-core(c0)", 0, e_type, "RAW_0x8c_INST_ALL", 0x8c, 100000);
    run_skid_probe("P-core(c4)", 4, p_type, "RAW_0x8d_BRANCH",   0x8d, 20000);
    run_skid_probe("E-core(c0)", 0, e_type, "RAW_0x8d_BRANCH",   0x8d, 20000);
    run_skid_probe("P-core(c4)", 4, p_type, "RAW_0x90_BR_TAKEN", 0x90, 20000);
    run_skid_probe("E-core(c0)", 0, e_type, "RAW_0x90_BR_TAKEN", 0x90, 20000);

    printf("\n--- [W4b] High-N PMI Skid Tail vs Branch Density (RAW_0x8d_BRANCH, N=%d fresh 1-shot trials) ---\n", W4B_TRIALS);
    printf("  %-10s | %-16s | %5s | %5s | %4s | %4s | %4s | %5s | %5s | %6s | Threshold Exceedances\n",
           "Cluster", "Workload", "Br/Cy", "N", "Min", "p50", "p99", "p99.9", "Max", "Mean");
    printf("  -----------+------------------+-------+-------+------+------+------+-------+-------+--------+--------------------------\n");
    run_skid_tail_workload("P-core(c4)", 4, p_type, "A:compute(W1)",    0, 20000, W4B_TRIALS);
    run_skid_tail_workload("E-core(c0)", 0, e_type, "A:compute(W1)",    0, 20000, W4B_TRIALS);
    run_skid_tail_workload("P-core(c4)", 4, p_type, "B:tight-loop",     1,  8192, W4B_TRIALS);
    run_skid_tail_workload("E-core(c0)", 0, e_type, "B:tight-loop",     1,  8192, W4B_TRIALS);
    run_skid_tail_workload("P-core(c4)", 4, p_type, "C:not-taken-64x",  2, 20000, W4B_TRIALS);
    run_skid_tail_workload("E-core(c0)", 0, e_type, "C:not-taken-64x",  2, 20000, W4B_TRIALS);

    close(pipes[0]);
    close(pipes[1]);
    printf("\nPMU probe complete (sink=0x%016" PRIx64 ").\n", (uint64_t)g_sink);
    return 0;
}
