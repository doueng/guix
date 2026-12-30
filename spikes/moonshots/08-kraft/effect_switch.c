#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

/*
 * KRAFT Prototype A: Native AArch64 One-Shot Delimited Stack-Switching
 * Algebraic Effect Engine & Microbenchmark Suite (Apple M1 / Asahi Linux).
 *
 * Implements CompCertFX-style one-shot delimited continuations:
 *   - Dedicated 16 KiB fiber stack + 16 KiB PROT_NONE hardware guard page
 *     (matching Apple M1's native 16 KiB hardware page size).
 *   - Zero heap allocations and zero stack copies per perform/resume.
 *   - Affine one-shot linearity check (CONT_SUSPENDED -> CONT_RESUMED);
 *     attempting a second resume deterministically returns KRAFT_ERR_DOUBLE_RESUME.
 *   - Four AArch64 context-switch ABIs benchmarked side-by-side:
 *       1) kraft_swap_full_ret : Full AAPCS64 (x19-x30, sp, d8-d15), `ret` (RAS)
 *       2) kraft_swap_full_br  : Full AAPCS64 (x19-x30, sp, d8-d15), `br x16` (BTB)
 *       3) kraft_swap_int_ret  : Integer-only (x19-x30, sp — 104 B), `ret` (RAS)
 *       4) kraft_swap_int_br   : Integer-only (x19-x30, sp — 104 B), `br x16` (BTB)
 */

typedef struct __attribute__((aligned(64))) KraftCtx {
    uint64_t x19, x20; /* offset   0 */
    uint64_t x21, x22; /* offset  16 */
    uint64_t x23, x24; /* offset  32 */
    uint64_t x25, x26; /* offset  48 */
    uint64_t x27, x28; /* offset  64 */
    uint64_t x29, x30; /* offset  80 (FP, LR) */
    uint64_t sp;       /* offset  96 */
    uint64_t d8,  d9;  /* offset 104 */
    uint64_t d10, d11; /* offset 120 */
    uint64_t d12, d13; /* offset 136 */
    uint64_t d14, d15; /* offset 152 */
    uint64_t _pad[3];  /* pad to 192 B (3 * 64 B) */
} KraftCtx;

_Static_assert(offsetof(KraftCtx, x19) == 0,   "x19 offset mismatch");
_Static_assert(offsetof(KraftCtx, x29) == 80,  "x29 offset mismatch");
_Static_assert(offsetof(KraftCtx, sp)  == 96,  "sp offset mismatch");
_Static_assert(offsetof(KraftCtx, d8)  == 104, "d8 offset mismatch");
_Static_assert(offsetof(KraftCtx, d15) == 160, "d15 offset mismatch");

enum {
    CONT_IDLE      = 0,
    CONT_SUSPENDED = 1,
    CONT_RESUMED   = 2,
    CONT_FINISHED  = 3,
};

enum {
    STATUS_PERFORM = 1,
    STATUS_DONE    = 2,
};

enum {
    KRAFT_OK                = 0,
    KRAFT_ERR_DOUBLE_RESUME = -1,
};

enum {
    EFF_STEP_HASH = 1,
    EFF_CHECK_FP  = 2,
};

enum {
    ABI_FULL_RET = 0,
    ABI_FULL_BR  = 1,
    ABI_INT_RET  = 2,
    ABI_INT_BR   = 3,
};

typedef struct KraftFiber KraftFiber;
typedef uint64_t (*KraftEntryFn)(KraftFiber *fiber, uint64_t arg);

struct KraftFiber {
    KraftCtx  handler_ctx;
    KraftCtx  fiber_ctx;
    void     *mmap_base;
    size_t    mmap_len;
    uintptr_t stack_low;
    uintptr_t stack_high;
    uint32_t  eff_tag;
    uint32_t  abi_mode;
    uint64_t  eff_payload;
    uint64_t  result;
    uint64_t  cont_state;
    uint64_t  cont_gen;
    uintptr_t observed_sp;
};

typedef struct KraftCont {
    KraftFiber *fiber;
    uint64_t    expected_gen;
    int         consumed;
} KraftCont;

extern uint64_t kraft_swap_full_ret(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_full_br(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_int_ret(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_int_br(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern void     kraft_fiber_trampoline(void);

void kraft_fiber_finish(KraftFiber *f, uint64_t ret) {
    f->result = ret;
    f->cont_state = CONT_FINISHED;
    switch (f->abi_mode) {
        case ABI_FULL_RET: (void)kraft_swap_full_ret(&f->fiber_ctx, &f->handler_ctx, STATUS_DONE); break;
        case ABI_FULL_BR:  (void)kraft_swap_full_br(&f->fiber_ctx,  &f->handler_ctx, STATUS_DONE); break;
        case ABI_INT_RET:  (void)kraft_swap_int_ret(&f->fiber_ctx,  &f->handler_ctx, STATUS_DONE); break;
        default:           (void)kraft_swap_int_br(&f->fiber_ctx,   &f->handler_ctx, STATUS_DONE); break;
    }
    __builtin_trap();
}

__asm__(
    ".text\n"
    ".balign 64\n"
    ".global kraft_swap_full_ret\n"
    ".type kraft_swap_full_ret, %function\n"
    "kraft_swap_full_ret:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    stp d8,  d9,  [x0, #104]\n"
    "    stp d10, d11, [x0, #120]\n"
    "    stp d12, d13, [x0, #136]\n"
    "    stp d14, d15, [x0, #152]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x30, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    ldp d8,  d9,  [x1, #104]\n"
    "    ldp d10, d11, [x1, #120]\n"
    "    ldp d12, d13, [x1, #136]\n"
    "    ldp d14, d15, [x1, #152]\n"
    "    mov x0, x2\n"
    "    ret\n"
    ".size kraft_swap_full_ret, .-kraft_swap_full_ret\n"

    ".balign 64\n"
    ".global kraft_swap_full_br\n"
    ".type kraft_swap_full_br, %function\n"
    "kraft_swap_full_br:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    stp d8,  d9,  [x0, #104]\n"
    "    stp d10, d11, [x0, #120]\n"
    "    stp d12, d13, [x0, #136]\n"
    "    stp d14, d15, [x0, #152]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x16, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    ldp d8,  d9,  [x1, #104]\n"
    "    ldp d10, d11, [x1, #120]\n"
    "    ldp d12, d13, [x1, #136]\n"
    "    ldp d14, d15, [x1, #152]\n"
    "    mov x0, x2\n"
    "    br  x16\n"
    ".size kraft_swap_full_br, .-kraft_swap_full_br\n"

    ".balign 64\n"
    ".global kraft_swap_int_ret\n"
    ".type kraft_swap_int_ret, %function\n"
    "kraft_swap_int_ret:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x30, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    mov x0, x2\n"
    "    ret\n"
    ".size kraft_swap_int_ret, .-kraft_swap_int_ret\n"

    ".balign 64\n"
    ".global kraft_swap_int_br\n"
    ".type kraft_swap_int_br, %function\n"
    "kraft_swap_int_br:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x16, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    mov x0, x2\n"
    "    br  x16\n"
    ".size kraft_swap_int_br, .-kraft_swap_int_br\n"

    ".balign 64\n"
    ".global kraft_fiber_trampoline\n"
    ".type kraft_fiber_trampoline, %function\n"
    "kraft_fiber_trampoline:\n"
    "    mov x1, x0\n"
    "    mov x0, x20\n"
    "    blr x19\n"
    "    mov x1, x0\n"
    "    mov x0, x20\n"
    "    bl kraft_fiber_finish\n"
    "    brk #0\n"
    ".size kraft_fiber_trampoline, .-kraft_fiber_trampoline\n"
);

static int kraft_fiber_alloc(KraftFiber *f, uint32_t abi_mode) {
    memset(f, 0, sizeof(*f));
    long page = sysconf(_SC_PAGESIZE);
    if (page < 4096) page = 16384;
    size_t stack_bytes = 16384;
    if ((size_t)page > stack_bytes) stack_bytes = (size_t)page;
    size_t guard_bytes = (size_t)page;
    size_t total = guard_bytes + stack_bytes;

    void *mem = mmap(NULL, total, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return -1;
    if (mprotect(mem, guard_bytes, PROT_NONE) != 0) {
        munmap(mem, total);
        return -1;
    }

    f->mmap_base  = mem;
    f->mmap_len   = total;
    f->stack_low  = (uintptr_t)mem + guard_bytes;
    f->stack_high = (uintptr_t)mem + total;
    f->abi_mode   = abi_mode;
    return 0;
}

static void kraft_fiber_free(KraftFiber *f) {
    if (f->mmap_base) {
        munmap(f->mmap_base, f->mmap_len);
        f->mmap_base = NULL;
    }
}

static inline void kraft_fiber_reset(KraftFiber *f, KraftEntryFn entry) {
    memset(&f->fiber_ctx, 0, sizeof(f->fiber_ctx));
    f->fiber_ctx.x19 = (uint64_t)(uintptr_t)entry;
    f->fiber_ctx.x20 = (uint64_t)(uintptr_t)f;
    f->fiber_ctx.x29 = 0;
    f->fiber_ctx.x30 = (uint64_t)(uintptr_t)kraft_fiber_trampoline;
    f->fiber_ctx.sp  = (uint64_t)(f->stack_high & ~(uintptr_t)15);
    f->cont_state    = CONT_IDLE;
    f->cont_gen     += 1;
    f->result        = 0;
}

#define DEFINE_EFFECT_OPS(SUFFIX, SWAP_FN)                                              \
static inline uint64_t kraft_perform_##SUFFIX(KraftFiber *f, uint32_t tag, uint64_t p) { \
    f->eff_tag     = tag;                                                               \
    f->eff_payload = p;                                                                 \
    f->cont_state  = CONT_SUSPENDED;                                                    \
    f->cont_gen   += 1;                                                                 \
    return SWAP_FN(&f->fiber_ctx, &f->handler_ctx, STATUS_PERFORM);                     \
}                                                                                       \
static inline int kraft_resume_##SUFFIX(KraftCont *k, uint64_t reply, uint64_t *st) {   \
    KraftFiber *f = k->fiber;                                                           \
    if (__builtin_expect(k->consumed ||                                                 \
                         f->cont_state != CONT_SUSPENDED ||                             \
                         f->cont_gen != k->expected_gen, 0)) {                          \
        return KRAFT_ERR_DOUBLE_RESUME;                                                 \
    }                                                                                   \
    k->consumed   = 1;                                                                  \
    f->cont_state = CONT_RESUMED;                                                       \
    *st           = SWAP_FN(&f->handler_ctx, &f->fiber_ctx, reply);                     \
    return KRAFT_OK;                                                                    \
}

DEFINE_EFFECT_OPS(full_ret, kraft_swap_full_ret)
DEFINE_EFFECT_OPS(full_br,  kraft_swap_full_br)
DEFINE_EFFECT_OPS(int_ret,  kraft_swap_int_ret)
DEFINE_EFFECT_OPS(int_br,   kraft_swap_int_br)

static inline uint64_t kraft_start(KraftFiber *f, uint64_t arg) {
    f->cont_state = CONT_RESUMED;
    switch (f->abi_mode) {
        case ABI_FULL_RET: return kraft_swap_full_ret(&f->handler_ctx, &f->fiber_ctx, arg);
        case ABI_FULL_BR:  return kraft_swap_full_br(&f->handler_ctx,  &f->fiber_ctx, arg);
        case ABI_INT_RET:  return kraft_swap_int_ret(&f->handler_ctx,  &f->fiber_ctx, arg);
        default:           return kraft_swap_int_br(&f->handler_ctx,   &f->fiber_ctx, arg);
    }
}

/* ---------- Timing & Hardware Inspection ---------- */

static inline uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC_RAW, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint64_t read_cntfrq(void) {
    uint64_t v = 0;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(v));
    return v;
}

static uint64_t read_ctr_el0(void) {
    uint64_t v = 0;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(v));
    return v;
}

static int pin_to_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) return -1;
    sched_yield();
    return sched_getcpu();
}

static long read_khz_fd(int fd) {
    if (fd < 0) return -1;
    char buf[32];
    ssize_t n = pread(fd, buf, sizeof(buf) - 1, 0);
    if (n <= 0) return -1;
    buf[n] = '\0';
    return strtol(buf, NULL, 10);
}

static int open_cpu_khz_fd(int cpu) {
    char path[128];
    snprintf(path, sizeof(path),
             "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", cpu);
    return open(path, O_RDONLY);
}

static long read_cpu_khz(int cpu) {
    int fd = open_cpu_khz_fd(cpu);
    long khz = read_khz_fd(fd);
    if (fd >= 0) close(fd);
    return khz;
}

static long read_cpu_max_khz(int cpu) {
    char path[128];
    snprintf(path, sizeof(path),
             "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    FILE *fp = fopen(path, "r");
    if (!fp) return -1;
    long khz = -1;
    if (fscanf(fp, "%ld", &khz) != 1) khz = -1;
    fclose(fp);
    return khz;
}

static long ramp_cpu_dvfs(int cpu, uint64_t min_ms, uint64_t max_ms) {
    long max_khz = read_cpu_max_khz(cpu);
    long target_khz = (max_khz > 0) ? (max_khz * 98 / 100) : 0;
    volatile uint64_t acc = 0x123456789abcdef0ULL;
    uint64_t start = now_ns();
    long cur = read_cpu_khz(cpu);
    while (now_ns() - start < max_ms * 1000000ULL) {
        for (int i = 0; i < 65536; i++) {
            acc = acc * 6364136223846793005ULL + 1442695040888963407ULL;
        }
        cur = read_cpu_khz(cpu);
        if (target_khz > 0 && cur >= target_khz && (now_ns() - start) >= min_ms * 1000000ULL) {
            break;
        }
    }
    (void)acc;
    return cur;
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

typedef struct Stats {
    double mean, p50, p95, min, max;
    double peak_p50; /* p50 among samples locked at >=98% max MHz (or min if none) */
    double cyc_p50;  /* median estimated cycles using per-sample observed MHz */
    int    peak_n;
    long   max_mhz;
} Stats;

static Stats compute_stats_ex(const double *ns_arr, const double *cyc_arr,
                              const double *peak_arr, int n, int peak_n, long max_khz) {
    double tmp_ns[64], tmp_cyc[64], tmp_pk[64];
    memcpy(tmp_ns,  ns_arr,  (size_t)n * sizeof(double));
    memcpy(tmp_cyc, cyc_arr, (size_t)n * sizeof(double));
    qsort(tmp_ns,  (size_t)n, sizeof(double), cmp_double);
    qsort(tmp_cyc, (size_t)n, sizeof(double), cmp_double);

    double sum = 0.0;
    for (int i = 0; i < n; i++) sum += tmp_ns[i];
    Stats s;
    s.mean    = sum / (double)n;
    s.min     = tmp_ns[0];
    s.max     = tmp_ns[n - 1];
    s.p50     = tmp_ns[n / 2];
    s.p95     = tmp_ns[(int)((n - 1) * 0.95)];
    s.cyc_p50 = tmp_cyc[n / 2];
    s.peak_n  = peak_n;
    s.max_mhz = max_khz / 1000;
    if (peak_n > 0) {
        memcpy(tmp_pk, peak_arr, (size_t)peak_n * sizeof(double));
        qsort(tmp_pk, (size_t)peak_n, sizeof(double), cmp_double);
        s.peak_p50 = tmp_pk[peak_n / 2];
    } else {
        s.peak_p50 = s.min;
    }
    return s;
}

/* ---------- Pure Reference & Baselines ---------- */

static inline uint64_t mix_step(uint64_t x) {
    return (x ^ 0x9e3779b97f4a7c15ULL) + 0x517cc1b727220a95ULL;
}

__attribute__((noinline))
static uint64_t direct_handler_fn(uint64_t payload) {
    __asm__ volatile("" : "+r"(payload));
    return mix_step(payload);
}

static uint64_t (*volatile indirect_handler_ptr)(uint64_t) = direct_handler_fn;

/* ---------- Fiber Entry Functions ---------- */

static uint64_t bench_fiber_full_ret(KraftFiber *f, uint64_t iters) {
    volatile uint64_t local_sentinel = 0;
    f->observed_sp = (uintptr_t)&local_sentinel;
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_full_ret(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_full_br(KraftFiber *f, uint64_t iters) {
    volatile uint64_t local_sentinel = 0;
    f->observed_sp = (uintptr_t)&local_sentinel;
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_full_br(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_int_ret(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_int_ret(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_int_br(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_int_br(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t fp_verify_fiber_full_br(KraftFiber *f, uint64_t iters) {
    double a0 = 1.125, a1 = 2.25, a2 = 3.5, a3 = 4.75;
    double a4 = 5.125, a5 = 6.25, a6 = 7.5, a7 = 8.75;
    uint64_t acc = 42;
    for (uint64_t i = 0; i < iters; i++) {
        __asm__ volatile("" : "+w"(a0), "+w"(a1), "+w"(a2), "+w"(a3),
                              "+w"(a4), "+w"(a5), "+w"(a6), "+w"(a7));
        acc = kraft_perform_full_br(f, EFF_CHECK_FP, acc + i);
        a0 += 0.25; a1 += 0.5; a2 += 0.75; a3 += 1.0;
        a4 += 0.125; a5 += 0.375; a6 += 0.625; a7 += 0.875;
    }
    double sum = a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7;
    return acc ^ (uint64_t)llround(sum * 8.0);
}

typedef struct NestedNode {
    KraftFiber child_fiber;
    uint64_t   iters;
} NestedNode;

static uint64_t nested_forward_full_br(KraftFiber *self, uint64_t arg) {
    NestedNode *node = (NestedNode *)(uintptr_t)arg;
    uint64_t st = kraft_start(&node->child_fiber, node->iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &node->child_fiber, node->child_fiber.cont_gen, 0 };
        uint64_t reply = kraft_perform_full_br(self, node->child_fiber.eff_tag,
                                               node->child_fiber.eff_payload);
        if (__builtin_expect(kraft_resume_full_br(&k, reply, &st) != KRAFT_OK, 0)) abort();
    }
    return node->child_fiber.result;
}

static uint64_t single_op_fiber_full_br(KraftFiber *f, uint64_t arg) {
    return kraft_perform_full_br(f, EFF_STEP_HASH, arg);
}

/* ---------- Correctness & Safety Self-Tests ---------- */

static void run_safety_tests(void) {
    uint64_t iters = 10000;
    uint64_t expected = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) expected = mix_step(expected ^ i);

    /* 1. Verify full_br + 16 KiB stack bounds */
    KraftFiber f;
    if (kraft_fiber_alloc(&f, ABI_FULL_BR) != 0) { perror("kraft_fiber_alloc"); exit(1); }
    kraft_fiber_reset(&f, bench_fiber_full_br);
    uint64_t st = kraft_start(&f, iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_br(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != expected || !(f.observed_sp >= f.stack_low && f.observed_sp < f.stack_high)) {
        fprintf(stderr, "FAIL: full_br checksum or stack range\n");
        exit(1);
    }

    /* 2. Verify d8..d15 FP preservation under aggressive handler clobbering */
    uint64_t fp_iters = 1000;
    double ref_a[8] = {1.125, 2.25, 3.5, 4.75, 5.125, 6.25, 7.5, 8.75};
    double ref_d[8] = {0.25, 0.5, 0.75, 1.0, 0.125, 0.375, 0.625, 0.875};
    uint64_t fp_acc = 42;
    for (uint64_t i = 0; i < fp_iters; i++) {
        fp_acc = mix_step(fp_acc + i);
        for (int j = 0; j < 8; j++) ref_a[j] += ref_d[j];
    }
    double ref_sum = 0;
    for (int j = 0; j < 8; j++) ref_sum += ref_a[j];
    uint64_t fp_expected = fp_acc ^ (uint64_t)llround(ref_sum * 8.0);

    kraft_fiber_reset(&f, fp_verify_fiber_full_br);
    st = kraft_start(&f, fp_iters);
    while (st == STATUS_PERFORM) {
        volatile double trash = (double)f.eff_payload * 3.14159265358979;
        __asm__ volatile(
            "fmov d8,  %d0\n fmov d9,  %d0\n fmov d10, %d0\n fmov d11, %d0\n"
            "fmov d12, %d0\n fmov d13, %d0\n fmov d14, %d0\n fmov d15, %d0\n"
            :: "w"(trash) : "d8","d9","d10","d11","d12","d13","d14","d15"
        );
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_br(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != fp_expected) {
        fprintf(stderr, "FAIL: FP d8..d15 corruption!\n");
        exit(1);
    }

    /* 3. Verify CompCertFX affine one-shot linearity guard (double resume rejected) */
    kraft_fiber_reset(&f, single_op_fiber_full_br);
    st = kraft_start(&f, 999);
    KraftCont k1 = { &f, f.cont_gen, 0 };
    KraftCont k_alias = k1;
    int rc1 = kraft_resume_full_br(&k1, 1234, &st);
    int rc2 = kraft_resume_full_br(&k_alias, 5678, &st);
    if (rc1 != KRAFT_OK || rc2 != KRAFT_ERR_DOUBLE_RESUME || f.result != 1234) {
        fprintf(stderr, "FAIL: 1-shot guard failed\n");
        exit(1);
    }

    kraft_fiber_free(&f);
    printf("SAFETY_TESTS: PASS (16KiB guarded stack verified, d8-d15 FP preservation verified, 1-shot double-resume rejected with KRAFT_ERR_DOUBLE_RESUME)\n");
}

static void print_row(const char *name, Stats s) {
    printf("%-38s %8.2f %8.2f %8.2f %8.2f %7.1f (%2d/%2d)\n",
           name, s.peak_p50, s.min, s.p50, s.p95, s.cyc_p50, s.peak_n, 25);
}

#define RUN_BENCH_SAMPLES(OUT_STATS, N_SAMPLES, N_OPS, ...) do {             \
    double _ns[64], _cyc[64], _pk[64];                                       \
    int _pkn = 0;                                                            \
    long _thresh = (max_khz > 0) ? (max_khz * 98 / 100) : 0;                 \
    for (int _s = 0; _s < (N_SAMPLES); _s++) {                               \
        long _k0 = read_khz_fd(khz_fd);                                      \
        uint64_t _t0 = now_ns();                                             \
        __VA_ARGS__;                                                         \
        uint64_t _dt = now_ns() - _t0;                                       \
        long _k1 = read_khz_fd(khz_fd);                                      \
        double _per = (double)_dt / (double)(N_OPS);                         \
        double _ghz = ((_k0 > 0 && _k1 > 0) ? ((double)(_k0 + _k1) / 2e6)    \
                                            : ((double)max_khz / 1e6));      \
        _ns[_s]  = _per;                                                     \
        _cyc[_s] = _per * _ghz;                                              \
        if (_thresh > 0 && _k0 >= _thresh && _k1 >= _thresh) {               \
            _pk[_pkn++] = _per;                                              \
        }                                                                    \
    }                                                                        \
    OUT_STATS = compute_stats_ex(_ns, _cyc, _pk, (N_SAMPLES), _pkn, max_khz);\
} while (0)

static void run_core_suite(int cpu, const char *core_label) {
    int actual_cpu = pin_to_cpu(cpu);
    long max_khz = read_cpu_max_khz(cpu);
    int khz_fd = open_cpu_khz_fd(cpu);

    KraftFiber f_int_br, f_full_br, f_int_ret, f_full_ret, f_life, root_fiber;
    NestedNode n1, n2, n3;
    memset(&n1, 0, sizeof(n1));
    memset(&n2, 0, sizeof(n2));
    memset(&n3, 0, sizeof(n3));
    kraft_fiber_alloc(&f_int_br,   ABI_INT_BR);
    kraft_fiber_alloc(&f_full_br,  ABI_FULL_BR);
    kraft_fiber_alloc(&f_int_ret,  ABI_INT_RET);
    kraft_fiber_alloc(&f_full_ret, ABI_FULL_RET);
    kraft_fiber_alloc(&f_life,     ABI_FULL_BR);
    kraft_fiber_alloc(&root_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n1.child_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n2.child_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n3.child_fiber, ABI_FULL_BR);

    /* Pre-fault every 16 KiB fiber stack page */
    kraft_fiber_reset(&f_int_br,   bench_fiber_int_br);  (void)kraft_start(&f_int_br, 1);
    kraft_fiber_reset(&f_full_br,  bench_fiber_full_br); (void)kraft_start(&f_full_br, 1);
    kraft_fiber_reset(&f_int_ret,  bench_fiber_int_ret); (void)kraft_start(&f_int_ret, 1);
    kraft_fiber_reset(&f_full_ret, bench_fiber_full_ret);(void)kraft_start(&f_full_ret, 1);
    kraft_fiber_reset(&f_life,     single_op_fiber_full_br);
    {
        uint64_t st = kraft_start(&f_life, 1);
        KraftCont k = { &f_life, f_life.cont_gen, 0 };
        (void)kraft_resume_full_br(&k, 1, &st);
    }

    int pfd[2];
    if (pipe(pfd) != 0) { perror("pipe"); exit(1); }

    long ramped_khz = ramp_cpu_dvfs(cpu, 250, 450);

    const int SAMPLES = 25;
    const uint64_t N_FAST = 400000; /* 10M ops per benchmark */
    volatile uint64_t sink = 0;

    Stats st_direct, st_indirect, st_int_br, st_full_br, st_int_ret, st_full_ret;
    Stats st_nested4, st_life, st_pipe1, st_pipe2;

    RUN_BENCH_SAMPLES(st_direct, SAMPLES, N_FAST, {
        uint64_t acc = 0x1337c0deULL;
        for (uint64_t i = 0; i < N_FAST; i++) acc = direct_handler_fn(acc ^ i);
        sink ^= acc;
    });

    RUN_BENCH_SAMPLES(st_indirect, SAMPLES, N_FAST, {
        uint64_t acc = 0x1337c0deULL;
        for (uint64_t i = 0; i < N_FAST; i++) acc = indirect_handler_ptr(acc ^ i);
        sink ^= acc;
    });

    RUN_BENCH_SAMPLES(st_int_br, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_int_br, bench_fiber_int_br);
        uint64_t st = kraft_start(&f_int_br, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_int_br, f_int_br.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_int_br(&k, mix_step(f_int_br.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_int_br.result;
    });

    RUN_BENCH_SAMPLES(st_full_br, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_full_br, bench_fiber_full_br);
        uint64_t st = kraft_start(&f_full_br, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_full_br, f_full_br.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_br(&k, mix_step(f_full_br.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_full_br.result;
    });

    RUN_BENCH_SAMPLES(st_int_ret, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_int_ret, bench_fiber_int_ret);
        uint64_t st = kraft_start(&f_int_ret, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_int_ret, f_int_ret.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_int_ret(&k, mix_step(f_int_ret.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_int_ret.result;
    });

    RUN_BENCH_SAMPLES(st_full_ret, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_full_ret, bench_fiber_full_ret);
        uint64_t st = kraft_start(&f_full_ret, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_full_ret, f_full_ret.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_ret(&k, mix_step(f_full_ret.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_full_ret.result;
    });

    const uint64_t N_NEST = 100000;
    RUN_BENCH_SAMPLES(st_nested4, SAMPLES, N_NEST, {
        n3.iters = N_NEST;
        n2.iters = (uint64_t)(uintptr_t)&n3;
        n1.iters = (uint64_t)(uintptr_t)&n2;
        kraft_fiber_reset(&n3.child_fiber, bench_fiber_full_br);
        kraft_fiber_reset(&n2.child_fiber, nested_forward_full_br);
        kraft_fiber_reset(&n1.child_fiber, nested_forward_full_br);
        kraft_fiber_reset(&root_fiber, nested_forward_full_br);
        uint64_t st = kraft_start(&root_fiber, (uint64_t)(uintptr_t)&n1);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &root_fiber, root_fiber.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_br(&k, mix_step(root_fiber.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= root_fiber.result;
    });

    const uint64_t N_LIFE = 100000;
    RUN_BENCH_SAMPLES(st_life, SAMPLES, N_LIFE, {
        uint64_t acc = 0;
        for (uint64_t i = 0; i < N_LIFE; i++) {
            kraft_fiber_reset(&f_life, single_op_fiber_full_br);
            uint64_t st = kraft_start(&f_life, i);
            KraftCont k = { &f_life, f_life.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_br(&k, mix_step(f_life.eff_payload), &st) != KRAFT_OK, 0)) abort();
            acc ^= f_life.result;
        }
        sink ^= acc;
    });

    const uint64_t N_PIPE = 25000;
    RUN_BENCH_SAMPLES(st_pipe1, SAMPLES, N_PIPE, {
        uint8_t b = 0x5a;
        for (uint64_t i = 0; i < N_PIPE; i++) {
            if (write(pfd[1], &b, 1) != 1) abort();
            if (read(pfd[0], &b, 1) != 1) abort();
        }
        sink ^= b;
    });
    close(pfd[0]);
    close(pfd[1]);

    kraft_fiber_free(&f_int_br);
    kraft_fiber_free(&f_full_br);
    kraft_fiber_free(&f_int_ret);
    kraft_fiber_free(&f_full_ret);
    kraft_fiber_free(&f_life);
    kraft_fiber_free(&n3.child_fiber);
    kraft_fiber_free(&n2.child_fiber);
    kraft_fiber_free(&n1.child_fiber);
    kraft_fiber_free(&root_fiber);

    /* Cross-process POSIX pipe ping-pong (real kernel context switch) */
    const int SAMPLES_IPC = 10;
    const uint64_t N_IPC = 5000;
    int c2p[2], p2c[2];
    if (pipe(c2p) != 0 || pipe(p2c) != 0) { perror("pipe"); exit(1); }
    pid_t pid = fork();
    if (pid < 0) { perror("fork"); exit(1); }
    if (pid == 0) {
        pin_to_cpu(cpu);
        close(p2c[1]);
        close(c2p[0]);
        uint8_t b = 0;
        while (read(p2c[0], &b, 1) == 1) {
            b ^= 1;
            if (write(c2p[1], &b, 1) != 1) _exit(1);
        }
        close(p2c[0]);
        close(c2p[1]);
        _exit(0);
    }
    close(p2c[0]);
    close(c2p[1]);
    RUN_BENCH_SAMPLES(st_pipe2, SAMPLES_IPC, N_IPC, {
        uint8_t b = 0x42;
        for (uint64_t i = 0; i < N_IPC; i++) {
            if (write(p2c[1], &b, 1) != 1) abort();
            if (read(c2p[0], &b, 1) != 1) abort();
        }
        sink ^= b;
    });
    close(p2c[1]);
    close(c2p[0]);
    int wstatus = 0;
    waitpid(pid, &wstatus, 0);
    if (khz_fd >= 0) close(khz_fd);

    printf("\n=== CORE SUITE: %s (CPU %d, ramped=%ld MHz, max=%ld MHz) ===\n",
           core_label, actual_cpu, ramped_khz / 1000, max_khz / 1000);
    printf("%-38s %8s %8s %8s %8s %7s %s\n",
           "Benchmark", "peak(ns)", "min(ns)", "p50(ns)", "p95(ns)", "cyc/op", "peak-n");
    print_row("direct_fn_call (noinline)", st_direct);
    print_row("indirect_fn_ptr_call", st_indirect);
    print_row("effect_perform_resume (int, br x16)", st_int_br);
    print_row("effect_perform_resume (full, br x16)", st_full_br);
    print_row("effect_perform_resume (int, ret/RAS)", st_int_ret);
    print_row("effect_perform_resume (full, ret/RAS)", st_full_ret);
    print_row("effect_nested_4_handlers (full, br)", st_nested4);
    print_row("fiber_reset+1op+finish (full, br)", st_life);
    print_row("unix_pipe_write_read (1-thread)", st_pipe1);
    printf("%-38s %8.2f %8.2f %8.2f %8.2f %7.1f (%2d/%2d)\n",
           "unix_pipe_pingpong (2-proc IPC)", st_pipe2.peak_p50, st_pipe2.min,
           st_pipe2.p50, st_pipe2.p95, st_pipe2.cyc_p50, st_pipe2.peak_n, SAMPLES_IPC);

    printf("RATIOS (%s, peak-clock): int_br/direct=%.2fx | full_br/direct=%.2fx | full_ret/full_br=%.2fx (RAS penalty) | pipe_1t/full_br=%.1fx | pipe_2proc/full_br=%.1fx\n",
           core_label,
           st_int_br.peak_p50   / st_direct.peak_p50,
           st_full_br.peak_p50  / st_direct.peak_p50,
           st_full_ret.peak_p50 / st_full_br.peak_p50,
           st_pipe1.peak_p50    / st_full_br.peak_p50,
           st_pipe2.peak_p50    / st_full_br.peak_p50);
    (void)sink;
}

int main(void) {
    uint64_t ctr = read_ctr_el0();
    uint64_t dminline = 4ULL << ((ctr >> 16) & 0xf);
    uint64_t iminline = 4ULL << (ctr & 0xf);
    uint64_t cntfrq   = read_cntfrq();
    long pagesize     = sysconf(_SC_PAGESIZE);

    printf("KRAFT Prototype A — Native AArch64 One-Shot Algebraic Effect Stack-Switch Benchmark\n");
    printf("HW_INFO: pagesize=%ld B | CTR_EL0 DminLine=%llu B IminLine=%llu B | CNTFRQ_EL0=%llu Hz | sizeof(KraftCtx)=%zu B\n",
           pagesize,
           (unsigned long long)dminline,
           (unsigned long long)iminline,
           (unsigned long long)cntfrq,
           sizeof(KraftCtx));

    run_safety_tests();
    run_core_suite(4, "Firestorm P-core");
    run_core_suite(0, "Icestorm E-core");
    return 0;
}
