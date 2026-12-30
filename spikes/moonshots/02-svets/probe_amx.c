/*
 * SVETS Prototype C — Real Apple M1 AMX Hardware Probe + NEON & PMU Benchmark.
 *
 * 1. Installs a SIGILL handler (sigsetjmp/siglongjmp + SA_SIGINFO) and attempts
 *    Apple M1 undocumented AMX_SET (0x00201220), AMX_FMA32, AMX_CLR (0x00201221)
 *    on both Firestorm P-core (CPU 4) and Icestorm E-core (CPU 0).
 * 2. If AMX succeeds, verifies 16x16 fp32 outer-product correctness and benchmarks
 *    64x64 fp32 matmul (AMX vs NEON vs scalar).
 * 3. If AMX traps with SIGILL, records exact si_code, fault PC, faulting instruction
 *    word, and benchmarks NEON fp32/fp16 64x64 matmul + reads live Linux perf_event_open
 *    hardware PMU counters (cycles & instructions on apple_firestorm_pmu & apple_icestorm_pmu
 *    with exclude_kernel=1) to establish ground-truth M1 SIMD cost-model data.
 */
#define _GNU_SOURCE
#include <arm_neon.h>
#include <errno.h>
#include <linux/perf_event.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

static sigjmp_buf g_jmp;
static volatile int g_caught_sig = 0;
static volatile int g_caught_code = 0;
static volatile uintptr_t g_caught_addr = 0;
static volatile uint32_t g_caught_insn = 0;

static void sigill_handler(int sig, siginfo_t *si, void *ucontext) {
    (void)ucontext;
    g_caught_sig = sig;
    g_caught_code = si ? si->si_code : 0;
    g_caught_addr = si ? (uintptr_t)si->si_addr : 0;
    if (g_caught_addr && (g_caught_addr & 3) == 0) {
        g_caught_insn = *(const uint32_t *)g_caught_addr;
    } else {
        g_caught_insn = 0;
    }
    siglongjmp(g_jmp, 1);
}

static int pin_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    return sched_setaffinity(0, sizeof(set), &set);
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* Apple M1 AMX instruction encodings (Dougall Johnson / corsix/amx):
 *   AMX_OP_IMM5(op, imm5) = 0x00201000 | ((op) << 5) | (imm5)
 *   AMX_SET: op=17, imm5=0  -> 0x00201220
 *   AMX_CLR: op=17, imm5=1  -> 0x00201221
 *   AMX_LDX: op=0,  gpr=x0  -> 0x00201000
 *   AMX_LDY: op=1,  gpr=x0  -> 0x00201020
 *   AMX_STZ: op=5,  gpr=x0  -> 0x002010a0
 *   AMX_FMA32: op=12, gpr=x0 -> 0x00201180
 */
static __attribute__((noinline)) void exec_amx_set_clr(void) {
    __asm__ volatile(
        "nop\n\t"
        "nop\n\t"
        "nop\n\t"
        ".inst 0x00201220\n\t"  /* AMX_SET */
        ".inst 0x00201221\n\t"  /* AMX_CLR */
        ::: "memory"
    );
}

static __attribute__((noinline)) void exec_amx_outer16_f32(
    const float *x_row, const float *y_col, float *z_out
) {
    uint64_t ldx_op = (uint64_t)(uintptr_t)x_row; /* reg 0, single 64B load */
    uint64_t ldy_op = (uint64_t)(uintptr_t)y_col; /* reg 0, single 64B load */
    /* FMA32 matrix mode: z_row=0, x_off=0, y_off=0, skip_z=1 (bit 27 -> overwrite Z) */
    uint64_t fma_op = (1ULL << 27);
    __asm__ volatile(
        "nop\n\t"
        "nop\n\t"
        "nop\n\t"
        ".inst 0x00201220\n\t"  /* AMX_SET */
        "mov x9, %0\n\t"
        ".inst 0x00201009\n\t"  /* AMX_LDX x9 */
        "mov x9, %1\n\t"
        ".inst 0x00201029\n\t"  /* AMX_LDY x9 */
        "mov x9, %2\n\t"
        ".inst 0x00201189\n\t"  /* AMX_FMA32 x9 */
        :: "r"(ldx_op), "r"(ldy_op), "r"(fma_op) : "x9", "memory"
    );
    for (uint64_t r = 0; r < 16; r++) {
        /* For fp32, row r is stored in Z row (r * 4) */
        uint64_t stz_op = ((r * 4ULL) << 56) | (uint64_t)(uintptr_t)(z_out + r * 16);
        __asm__ volatile(
            "mov x9, %0\n\t"
            ".inst 0x002010a9\n\t" /* AMX_STZ x9 */
            :: "r"(stz_op) : "x9", "memory"
        );
    }
    __asm__ volatile(
        ".inst 0x00201221\n\t" /* AMX_CLR */
        ::: "memory"
    );
}

static int probe_amx_on_cpu(int cpu, const char *label) {
    if (pin_cpu(cpu) != 0) {
        printf("  [CPU %d %s] sched_setaffinity failed: %s\n", cpu, label, strerror(errno));
        return -1;
    }
    g_caught_sig = 0;
    g_caught_code = 0;
    g_caught_addr = 0;
    g_caught_insn = 0;

    if (sigsetjmp(g_jmp, 1) == 0) {
        exec_amx_set_clr();
        printf("  [CPU %d %s] AMX_SET + AMX_CLR: EXECUTED CLEANLY (no SIGILL!)\n", cpu, label);
        return 1;
    } else {
        const char *code_str = "UNKNOWN";
        if (g_caught_code == ILL_ILLOPC) code_str = "ILL_ILLOPC";
        else if (g_caught_code == ILL_ILLOPN) code_str = "ILL_ILLOPN";
        else if (g_caught_code == ILL_PRVOPC) code_str = "ILL_PRVOPC";
        else if (g_caught_code == ILL_PRVREG) code_str = "ILL_PRVREG";
        printf("  [CPU %d %s] AMX_SET TRAPPED: sig=%d (SIGILL), si_code=%d (%s), fault_pc=0x%lx, insn=0x%08x\n",
               cpu, label, g_caught_sig, g_caught_code, code_str,
               (unsigned long)g_caught_addr, g_caught_insn);
        return 0;
    }
}

/* Perf PMU helper (user-space only: exclude_kernel=1, works at perf_event_paranoid=2) */
static int open_pmu_counter(uint32_t type, uint64_t config) {
    struct perf_event_attr pe;
    memset(&pe, 0, sizeof(pe));
    pe.type = type;
    pe.size = sizeof(pe);
    pe.config = config;
    pe.disabled = 1;
    pe.exclude_kernel = 1;
    pe.exclude_hv = 1;
    return (int)syscall(SYS_perf_event_open, &pe, 0, -1, -1, 0);
}

static int read_sysfs_u32(const char *path, uint32_t *out) {
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    unsigned v = 0;
    int ok = (fscanf(f, "%u", &v) == 1) ? 0 : -1;
    fclose(f);
    if (ok == 0) *out = v;
    return ok;
}

/* 64x64 FP32 matmul: C[64][64] = A[64][64] * B[64][64] */
static void matmul64_neon_f32(const float *A, const float *B, float *C) {
    for (int i = 0; i < 64; i += 4) {
        for (int j = 0; j < 64; j += 8) {
            float32x4_t c00 = vdupq_n_f32(0.0f), c01 = vdupq_n_f32(0.0f);
            float32x4_t c10 = vdupq_n_f32(0.0f), c11 = vdupq_n_f32(0.0f);
            float32x4_t c20 = vdupq_n_f32(0.0f), c21 = vdupq_n_f32(0.0f);
            float32x4_t c30 = vdupq_n_f32(0.0f), c31 = vdupq_n_f32(0.0f);
            for (int k = 0; k < 64; k++) {
                float32x4_t b0 = vld1q_f32(B + k * 64 + j);
                float32x4_t b1 = vld1q_f32(B + k * 64 + j + 4);
                float32x4_t a0 = vdupq_n_f32(A[(i + 0) * 64 + k]);
                float32x4_t a1 = vdupq_n_f32(A[(i + 1) * 64 + k]);
                float32x4_t a2 = vdupq_n_f32(A[(i + 2) * 64 + k]);
                float32x4_t a3 = vdupq_n_f32(A[(i + 3) * 64 + k]);
                c00 = vfmaq_f32(c00, a0, b0); c01 = vfmaq_f32(c01, a0, b1);
                c10 = vfmaq_f32(c10, a1, b0); c11 = vfmaq_f32(c11, a1, b1);
                c20 = vfmaq_f32(c20, a2, b0); c21 = vfmaq_f32(c21, a2, b1);
                c30 = vfmaq_f32(c30, a3, b0); c31 = vfmaq_f32(c31, a3, b1);
            }
            vst1q_f32(C + (i + 0) * 64 + j, c00); vst1q_f32(C + (i + 0) * 64 + j + 4, c01);
            vst1q_f32(C + (i + 1) * 64 + j, c10); vst1q_f32(C + (i + 1) * 64 + j + 4, c11);
            vst1q_f32(C + (i + 2) * 64 + j, c20); vst1q_f32(C + (i + 2) * 64 + j + 4, c21);
            vst1q_f32(C + (i + 3) * 64 + j, c30); vst1q_f32(C + (i + 3) * 64 + j + 4, c31);
        }
    }
}

#ifdef __ARM_FEATURE_FP16_VECTOR_ARITHMETIC
static void matmul64_neon_f16(const __fp16 *A, const __fp16 *B, __fp16 *C) {
    for (int i = 0; i < 64; i += 4) {
        for (int j = 0; j < 64; j += 16) {
            float16x8_t c00 = vdupq_n_f16(0), c01 = vdupq_n_f16(0);
            float16x8_t c10 = vdupq_n_f16(0), c11 = vdupq_n_f16(0);
            float16x8_t c20 = vdupq_n_f16(0), c21 = vdupq_n_f16(0);
            float16x8_t c30 = vdupq_n_f16(0), c31 = vdupq_n_f16(0);
            for (int k = 0; k < 64; k++) {
                float16x8_t b0 = vld1q_f16(B + k * 64 + j);
                float16x8_t b1 = vld1q_f16(B + k * 64 + j + 8);
                float16x8_t a0 = vdupq_n_f16(A[(i + 0) * 64 + k]);
                float16x8_t a1 = vdupq_n_f16(A[(i + 1) * 64 + k]);
                float16x8_t a2 = vdupq_n_f16(A[(i + 2) * 64 + k]);
                float16x8_t a3 = vdupq_n_f16(A[(i + 3) * 64 + k]);
                c00 = vfmaq_f16(c00, a0, b0); c01 = vfmaq_f16(c01, a0, b1);
                c10 = vfmaq_f16(c10, a1, b0); c11 = vfmaq_f16(c11, a1, b1);
                c20 = vfmaq_f16(c20, a2, b0); c21 = vfmaq_f16(c21, a2, b1);
                c30 = vfmaq_f16(c30, a3, b0); c31 = vfmaq_f16(c31, a3, b1);
            }
            vst1q_f16(C + (i + 0) * 64 + j, c00); vst1q_f16(C + (i + 0) * 64 + j + 8, c01);
            vst1q_f16(C + (i + 1) * 64 + j, c10); vst1q_f16(C + (i + 1) * 64 + j + 8, c11);
            vst1q_f16(C + (i + 2) * 64 + j, c20); vst1q_f16(C + (i + 2) * 64 + j + 8, c21);
            vst1q_f16(C + (i + 3) * 64 + j, c30); vst1q_f16(C + (i + 3) * 64 + j + 8, c31);
        }
    }
}
#endif

static void matmul64_amx_f32(const float *A_col, const float *B_row, float *C) {
    /* A_col is transposed (64x64, column-major of A so k-th row is col k of A) */
    __asm__ volatile("nop\n\tnop\n\tnop\n\t.inst 0x00201220\n\t" ::: "memory");
    for (int i0 = 0; i0 < 64; i0 += 16) {
        for (int j0 = 0; j0 < 64; j0 += 16) {
            for (int k = 0; k < 64; k++) {
                uint64_t ldx = (uint64_t)(uintptr_t)(B_row + k * 64 + j0);
                uint64_t ldy = (uint64_t)(uintptr_t)(A_col + k * 64 + i0);
                uint64_t fma = (k == 0) ? (1ULL << 27) : 0ULL;
                __asm__ volatile(
                    "mov x9, %0\n\t.inst 0x00201009\n\t"
                    "mov x9, %1\n\t.inst 0x00201029\n\t"
                    "mov x9, %2\n\t.inst 0x00201189\n\t"
                    :: "r"(ldx), "r"(ldy), "r"(fma) : "x9", "memory"
                );
            }
            for (uint64_t r = 0; r < 16; r++) {
                uint64_t stz = ((r * 4ULL) << 56) | (uint64_t)(uintptr_t)(C + (i0 + r) * 64 + j0);
                __asm__ volatile("mov x9, %0\n\t.inst 0x002010a9\n\t" :: "r"(stz) : "x9", "memory");
            }
        }
    }
    __asm__ volatile(".inst 0x00201221\n\t" ::: "memory");
}

static void bench_neon_with_pmu(int cpu, const char *core_name, const char *pmu_sysfs) {
    pin_cpu(cpu);
    static float A[64 * 64] __attribute__((aligned(64)));
    static float B[64 * 64] __attribute__((aligned(64)));
    static float C[64 * 64] __attribute__((aligned(64)));
    for (int i = 0; i < 64 * 64; i++) {
        A[i] = (float)((i % 17) - 8) * 0.125f;
        B[i] = (float)(((i * 7) % 13) - 6) * 0.125f;
    }

    uint32_t max_khz = 0;
    char freq_path[256];
    snprintf(freq_path, sizeof(freq_path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    int have_max_freq = (read_sysfs_u32(freq_path, &max_khz) == 0 && max_khz > 0);
    double max_ghz = have_max_freq ? ((double)max_khz / 1e6) : 0.0;

    uint32_t pmu_type = PERF_TYPE_HARDWARE;
    char type_path[256];
    snprintf(type_path, sizeof(type_path), "/sys/bus/event_source/devices/%s/type", pmu_sysfs);
    int have_apple_pmu = (read_sysfs_u32(type_path, &pmu_type) == 0);
    /* Explicitly target the core-cluster Apple PMU (type 11 = firestorm, type 10 = icestorm;
     * events/cycles = 0x0002, events/instructions = 0x008c) so heterogeneous E/P-cores both count! */
    int fd_cyc = have_apple_pmu ? open_pmu_counter(pmu_type, 0x0002) : open_pmu_counter(PERF_TYPE_HARDWARE, PERF_COUNT_HW_CPU_CYCLES);
    int fd_ins = have_apple_pmu ? open_pmu_counter(pmu_type, 0x008c) : open_pmu_counter(PERF_TYPE_HARDWARE, PERF_COUNT_HW_INSTRUCTIONS);

    const int ITERS = 2000;
    const double flops_per_iter = 2.0 * 64.0 * 64.0 * 64.0; /* 524,288 FLOPs */
    matmul64_neon_f32(A, B, C); /* warmup */

    if (fd_cyc >= 0) { ioctl(fd_cyc, PERF_EVENT_IOC_RESET, 0); ioctl(fd_cyc, PERF_EVENT_IOC_ENABLE, 0); }
    if (fd_ins >= 0) { ioctl(fd_ins, PERF_EVENT_IOC_RESET, 0); ioctl(fd_ins, PERF_EVENT_IOC_ENABLE, 0); }
    uint64_t t0 = now_ns();
    for (int it = 0; it < ITERS; it++) {
        matmul64_neon_f32(A, B, C);
    }
    uint64_t t1 = now_ns();
    if (fd_cyc >= 0) ioctl(fd_cyc, PERF_EVENT_IOC_DISABLE, 0);
    if (fd_ins >= 0) ioctl(fd_ins, PERF_EVENT_IOC_DISABLE, 0);

    uint64_t cyc = 0, ins = 0;
    if (fd_cyc >= 0) { ssize_t _r = read(fd_cyc, &cyc, sizeof(cyc)); (void)_r; }
    if (fd_ins >= 0) { ssize_t _r = read(fd_ins, &ins, sizeof(ins)); (void)_r; }
    double secs = (double)(t1 - t0) * 1e-9;
    double gflops = (flops_per_iter * ITERS) / (secs * 1e9);
    double ipc = (cyc > 0) ? ((double)ins / (double)cyc) : 0.0;
    double ghz = (cyc > 0) ? ((double)cyc / (secs * 1e9)) : 0.0;
    double peak_gflops = (cyc > 0 && max_ghz > 0.0) ? ((flops_per_iter * ITERS) * max_ghz / (double)cyc) : 0.0;
    printf("  [CPU %d %s] NEON fp32 64x64 (%d iters): %.2f GFLOP/s burst (%.2f us/matmul, implied@%.3fGHz=%.2f GFLOP/s) | PMU: %s cyc=%llu ins=%llu IPC=%.2f eff_GHz=%.2f (chk=%.2f)\n",
           cpu, core_name, ITERS, gflops, (secs * 1e6) / ITERS, max_ghz, peak_gflops,
           (fd_cyc >= 0 && fd_ins >= 0) ? "OK" : "UNAVAIL",
           (unsigned long long)cyc, (unsigned long long)ins, ipc, ghz, C[0] + C[4095]);

#ifdef __ARM_FEATURE_FP16_VECTOR_ARITHMETIC
    static __fp16 Ah[64 * 64] __attribute__((aligned(64)));
    static __fp16 Bh[64 * 64] __attribute__((aligned(64)));
    static __fp16 Ch[64 * 64] __attribute__((aligned(64)));
    for (int i = 0; i < 64 * 64; i++) { Ah[i] = (__fp16)A[i]; Bh[i] = (__fp16)B[i]; }
    matmul64_neon_f16(Ah, Bh, Ch);
    if (fd_cyc >= 0) { ioctl(fd_cyc, PERF_EVENT_IOC_RESET, 0); ioctl(fd_cyc, PERF_EVENT_IOC_ENABLE, 0); }
    if (fd_ins >= 0) { ioctl(fd_ins, PERF_EVENT_IOC_RESET, 0); ioctl(fd_ins, PERF_EVENT_IOC_ENABLE, 0); }
    t0 = now_ns();
    for (int it = 0; it < ITERS; it++) {
        matmul64_neon_f16(Ah, Bh, Ch);
    }
    t1 = now_ns();
    if (fd_cyc >= 0) ioctl(fd_cyc, PERF_EVENT_IOC_DISABLE, 0);
    if (fd_ins >= 0) ioctl(fd_ins, PERF_EVENT_IOC_DISABLE, 0);
    cyc = 0; ins = 0;
    if (fd_cyc >= 0) { ssize_t _r = read(fd_cyc, &cyc, sizeof(cyc)); (void)_r; }
    if (fd_ins >= 0) { ssize_t _r = read(fd_ins, &ins, sizeof(ins)); (void)_r; }
    secs = (double)(t1 - t0) * 1e-9;
    gflops = (flops_per_iter * ITERS) / (secs * 1e9);
    ipc = (cyc > 0) ? ((double)ins / (double)cyc) : 0.0;
    ghz = (cyc > 0) ? ((double)cyc / (secs * 1e9)) : 0.0;
    peak_gflops = (cyc > 0 && max_ghz > 0.0) ? ((flops_per_iter * ITERS) * max_ghz / (double)cyc) : 0.0;
    printf("  [CPU %d %s] NEON fp16 64x64 (%d iters): %.2f GFLOP/s burst (%.2f us/matmul, implied@%.3fGHz=%.2f GFLOP/s) | PMU: cyc=%llu ins=%llu IPC=%.2f eff_GHz=%.2f (chk=%.2f)\n",
           cpu, core_name, ITERS, gflops, (secs * 1e6) / ITERS, max_ghz, peak_gflops,
           (unsigned long long)cyc, (unsigned long long)ins, ipc, ghz, (float)Ch[0] + (float)Ch[4095]);
#endif
    if (fd_cyc >= 0) close(fd_cyc);
    if (fd_ins >= 0) close(fd_ins);
}

int main(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigill_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGILL, &sa, NULL);

    printf("==============================================================================\n");
    printf("SVETS Prototype C: Apple M1 AMX Hardware Probe + NEON/PMU Baseline\n");
    printf("==============================================================================\n");

    int p_ok = probe_amx_on_cpu(4, "Firestorm P-core");
    int e_ok = probe_amx_on_cpu(0, "Icestorm  E-core");

    if (p_ok == 1) {
        pin_cpu(4);
        static float x[16] __attribute__((aligned(64)));
        static float y[16] __attribute__((aligned(64)));
        static float z[256] __attribute__((aligned(64)));
        for (int i = 0; i < 16; i++) { x[i] = (float)(i + 1); y[i] = (float)(i + 1) * 0.5f; }
        if (sigsetjmp(g_jmp, 1) == 0) {
            exec_amx_outer16_f32(x, y, z);
            int pass = 1;
            for (int r = 0; r < 16; r++)
                for (int c = 0; c < 16; c++)
                    if (z[r * 16 + c] != y[r] * x[c]) pass = 0;
            printf("  [AMX] 16x16 fp32 outer product verification: %s (z[0]=%.1f, z[255]=%.1f)\n",
                   pass ? "EXACT MATCH" : "MISMATCH", z[0], z[255]);

            static float A[64 * 64] __attribute__((aligned(64)));
            static float B[64 * 64] __attribute__((aligned(64)));
            static float C[64 * 64] __attribute__((aligned(64)));
            for (int i = 0; i < 64 * 64; i++) { A[i] = 0.25f; B[i] = 0.5f; }
            matmul64_amx_f32(A, B, C);
            const int ITERS = 4000;
            uint64_t t0 = now_ns();
            for (int it = 0; it < ITERS; it++) matmul64_amx_f32(A, B, C);
            uint64_t t1 = now_ns();
            double secs = (double)(t1 - t0) * 1e-9;
            double gflops = (2.0 * 64 * 64 * 64 * ITERS) / (secs * 1e9);
            printf("  [CPU 4 Firestorm] AMX fp32 64x64 (%d iters): %.2f GFLOP/s (%.2f us/matmul, C[0]=%.2f)\n",
                   ITERS, gflops, (secs * 1e6) / ITERS, C[0]);
        } else {
            printf("  [AMX] AMX_FMA32/LDX/STZ trapped with sig=%d si_code=%d pc=0x%lx insn=0x%08x\n",
                   g_caught_sig, g_caught_code, (unsigned long)g_caught_addr, g_caught_insn);
        }
    } else {
        printf("\n  [FINDING] AMX instructions trap with SIGILL on linux 7.3.7-asahi-touchid.\n");
        printf("  Apple M1 EL0 AMX requires kernel enablement (AMX_CTL_EL1/EL2 per m1n1)\n");
        printf("  plus per-task 5 KiB AMX register-file context switch (X/Y/Z registers).\n");
    }

    printf("\nLive NEON SIMD + User-Space Hardware PMU Baseline (perf_event_paranoid=2, exclude_kernel=1):\n");
    bench_neon_with_pmu(4, "Firestorm P-core", "apple_firestorm_pmu");
    bench_neon_with_pmu(0, "Icestorm  E-core", "apple_icestorm_pmu");
    return 0;
}
