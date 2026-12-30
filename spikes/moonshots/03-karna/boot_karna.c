#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/kvm.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define GUEST_RAM_BASE   0x40000000ULL
#define GUEST_RAM_SIZE   (32ULL * 1024ULL * 1024ULL)
#define BOOTINFO_OFFSET  0x00FF0000ULL
#define FB_OFFSET        0x01000000ULL
#define FB_WIDTH         640U
#define FB_HEIGHT        400U
#define FB_STRIDE        (FB_WIDTH * 4U)

#define MMIO_UART_TX     0x09000000ULL
#define MMIO_UART_RX     0x09000004ULL
#define MMIO_UART_STATUS 0x09000008ULL
#define MMIO_TELEMETRY   0x09000010ULL

#define EV_BOOT_ENTER    1U
#define EV_FIRST_PIXEL   2U
#define EV_REPL_READY    3U
#define EV_HOTSWAP_DONE  4U
#define EV_HALT          5U
#define EV_FAULT_HALT    6U

#define BOOTINFO_MAGIC   0x4B41524EU

struct BootInfo {
    uint32_t magic;
    uint32_t fb_width;
    uint32_t fb_height;
    uint32_t fb_stride;
    uint64_t fb_phys;
    uint32_t fb_format;
    uint32_t _pad;
};

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static int set_core_reg(int vcpu_fd, uint64_t core_off, uint64_t val) {
    struct kvm_one_reg reg;
    reg.id = KVM_REG_ARM64 | KVM_REG_SIZE_U64 | KVM_REG_ARM_CORE | core_off;
    reg.addr = (uint64_t)(uintptr_t)&val;
    return ioctl(vcpu_fd, KVM_SET_ONE_REG, &reg);
}

struct RunMetrics {
    uint64_t vm_setup_ns;
    uint64_t boot_enter_ns;
    uint64_t first_pixel_ns;
    uint64_t repl_ready_ns;
    uint64_t total_run_ns;
    uint64_t mmio_exits;
    uint32_t fb_non_bg_pixels;
    uint32_t fb_bar_pixels;
    uint32_t fb_accent_pixels;
    uint32_t fb_fg_pixels;
    int faulted;
};

static uint32_t rgb10(uint8_t r8, uint8_t g8, uint8_t b8) {
    uint32_t r10 = ((uint32_t)r8 << 2) | ((uint32_t)r8 >> 6);
    uint32_t g10 = ((uint32_t)g8 << 2) | ((uint32_t)g8 >> 6);
    uint32_t b10 = ((uint32_t)b8 << 2) | ((uint32_t)b8 >> 6);
    return (r10 << 20) | (g10 << 10) | b10;
}

static int run_karna_once(int kvm_fd, const uint8_t *kernel_buf, size_t kernel_len,
                          const char *repl_script, int verbose, const char *dump_ppm_path,
                          struct RunMetrics *out) {
    memset(out, 0, sizeof(*out));
    uint64_t t_setup0 = now_ns();

    int ipa = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_VM_IPA_SIZE);
    unsigned long vm_type = (ipa > 0) ? KVM_VM_TYPE_ARM_IPA_SIZE((unsigned long)ipa) : 0;
    int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm_fd < 0) {
        perror("KVM_CREATE_VM");
        return -1;
    }

    uint8_t *ram = mmap(NULL, GUEST_RAM_SIZE, PROT_READ | PROT_WRITE,
                        MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (ram == MAP_FAILED) {
        perror("mmap guest ram");
        close(vm_fd);
        return -1;
    }

    memcpy(ram, kernel_buf, kernel_len);

    struct BootInfo *bi = (struct BootInfo *)(ram + BOOTINFO_OFFSET);
    bi->magic = BOOTINFO_MAGIC;
    bi->fb_width = FB_WIDTH;
    bi->fb_height = FB_HEIGHT;
    bi->fb_stride = FB_STRIDE;
    bi->fb_phys = GUEST_RAM_BASE + FB_OFFSET;
    bi->fb_format = 1; // x2r10g10b10
    bi->_pad = 0;

    struct kvm_userspace_memory_region region = {
        .slot = 0,
        .flags = 0,
        .guest_phys_addr = GUEST_RAM_BASE,
        .memory_size = GUEST_RAM_SIZE,
        .userspace_addr = (uint64_t)(uintptr_t)ram,
    };
    if (ioctl(vm_fd, KVM_SET_USER_MEMORY_REGION, &region) < 0) {
        perror("KVM_SET_USER_MEMORY_REGION");
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }

    int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
    if (vcpu_fd < 0) {
        perror("KVM_CREATE_VCPU");
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }

    struct kvm_vcpu_init init;
    memset(&init, 0, sizeof(init));
    if (ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &init) < 0) {
        perror("KVM_ARM_PREFERRED_TARGET");
        close(vcpu_fd);
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }
    if (ioctl(vcpu_fd, KVM_ARM_VCPU_INIT, &init) < 0) {
        perror("KVM_ARM_VCPU_INIT");
        close(vcpu_fd);
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }

    // Set PC = 0x40000000 and PSTATE = EL1h with DAIF masked (0x3c5)
    if (set_core_reg(vcpu_fd, KVM_REG_ARM_CORE_REG(regs.pc), GUEST_RAM_BASE) < 0 ||
        set_core_reg(vcpu_fd, KVM_REG_ARM_CORE_REG(regs.pstate), 0x3c5ULL) < 0) {
        perror("KVM_SET_ONE_REG");
        close(vcpu_fd);
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }

    int mmap_size = ioctl(kvm_fd, KVM_GET_VCPU_MMAP_SIZE, 0);
    if (mmap_size <= 0) {
        perror("KVM_GET_VCPU_MMAP_SIZE");
        close(vcpu_fd);
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }
    struct kvm_run *run = mmap(NULL, (size_t)mmap_size, PROT_READ | PROT_WRITE,
                               MAP_SHARED, vcpu_fd, 0);
    if (run == MAP_FAILED) {
        perror("mmap kvm_run");
        close(vcpu_fd);
        munmap(ram, GUEST_RAM_SIZE);
        close(vm_fd);
        return -1;
    }

    size_t script_len = repl_script ? strlen(repl_script) : 0;
    size_t script_pos = 0;

    uint64_t t_run0 = now_ns();
    out->vm_setup_ns = t_run0 - t_setup0;

    int running = 1;
    while (running) {
        int rc = ioctl(vcpu_fd, KVM_RUN, 0);
        if (rc < 0) {
            if (errno == EINTR) continue;
            perror("KVM_RUN");
            out->faulted = 1;
            break;
        }
        switch (run->exit_reason) {
        case KVM_EXIT_MMIO: {
            out->mmio_exits++;
            uint64_t addr = run->mmio.phys_addr;
            if (run->mmio.is_write) {
                uint32_t val = 0;
                memcpy(&val, run->mmio.data, run->mmio.len > 4 ? 4 : run->mmio.len);
                if (addr == MMIO_UART_TX) {
                    if (verbose) {
                        putchar((int)(val & 0xFF));
                        if ((val & 0xFF) == '\n') fflush(stdout);
                    }
                } else if (addr == MMIO_TELEMETRY) {
                    uint64_t dt = now_ns() - t_run0;
                    if (val == EV_BOOT_ENTER && out->boot_enter_ns == 0)
                        out->boot_enter_ns = dt;
                    else if (val == EV_FIRST_PIXEL && out->first_pixel_ns == 0)
                        out->first_pixel_ns = dt;
                    else if (val == EV_REPL_READY && out->repl_ready_ns == 0)
                        out->repl_ready_ns = dt;
                    else if (val == EV_HALT)
                        running = 0;
                    else if (val == EV_FAULT_HALT) {
                        out->faulted = 1;
                        running = 0;
                    }
                }
            } else {
                uint32_t resp = 0;
                if (addr == MMIO_UART_STATUS) {
                    resp = (script_pos < script_len) ? 1U : 0U;
                } else if (addr == MMIO_UART_RX) {
                    if (script_pos < script_len)
                        resp = (uint8_t)repl_script[script_pos++];
                    else
                        resp = 0xFFFFFFFFU;
                }
                memset(run->mmio.data, 0, 8);
                memcpy(run->mmio.data, &resp, run->mmio.len > 4 ? 4 : run->mmio.len);
            }
            break;
        }
        default:
            fprintf(stderr, "Unexpected KVM exit_reason=%u\n", run->exit_reason);
            out->faulted = 1;
            running = 0;
            break;
        }
    }

    out->total_run_ns = now_ns() - t_run0;

    // Inspect the guest x2r10g10b10 linear framebuffer directly from RAM!
    const uint32_t *fb = (const uint32_t *)(ram + FB_OFFSET);
    uint32_t col_bg = rgb10(14, 17, 23);
    uint32_t col_bar = rgb10(20, 48, 38);
    uint32_t col_accent = rgb10(72, 224, 152);
    uint32_t col_fg = rgb10(232, 238, 245);
    for (uint32_t i = 0; i < FB_WIDTH * FB_HEIGHT; i++) {
        uint32_t p = fb[i];
        if (p != col_bg) out->fb_non_bg_pixels++;
        if (p == col_bar) out->fb_bar_pixels++;
        if (p == col_accent) out->fb_accent_pixels++;
        if (p == col_fg) out->fb_fg_pixels++;
    }

    if (dump_ppm_path) {
        FILE *f = fopen(dump_ppm_path, "wb");
        if (f) {
            fprintf(f, "P6\n%u %u\n255\n", FB_WIDTH, FB_HEIGHT);
            for (uint32_t i = 0; i < FB_WIDTH * FB_HEIGHT; i++) {
                uint32_t p = fb[i];
                uint8_t rgb[3] = {
                    (uint8_t)((p >> 22) & 0xFF),
                    (uint8_t)((p >> 12) & 0xFF),
                    (uint8_t)((p >> 2) & 0xFF),
                };
                fwrite(rgb, 1, 3, f);
            }
            fclose(f);
        }
    }

    munmap(run, (size_t)mmap_size);
    close(vcpu_fd);
    munmap(ram, GUEST_RAM_SIZE);
    close(vm_fd);
    return out->faulted ? -1 : 0;
}

static int cmp_u64(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a;
    uint64_t y = *(const uint64_t *)b;
    return (x > y) - (x < y);
}

int main(int argc, char **argv) {
    const char *bin_path = "karna.bin";
    const char *ppm_path = NULL;
    int bench_iters = 15;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--bin") == 0 && i + 1 < argc) bin_path = argv[++i];
        else if (strcmp(argv[i], "--dump-ppm") == 0 && i + 1 < argc) ppm_path = argv[++i];
        else if (strcmp(argv[i], "--bench-boot") == 0 && i + 1 < argc) bench_iters = atoi(argv[++i]);
    }

    int fd = open(bin_path, O_RDONLY);
    if (fd < 0) {
        perror("open karna.bin");
        return 1;
    }
    struct stat st;
    if (fstat(fd, &st) < 0) {
        perror("fstat");
        close(fd);
        return 1;
    }
    size_t kernel_len = (size_t)st.st_size;
    uint8_t *kernel_buf = malloc(kernel_len);
    if (!kernel_buf || read(fd, kernel_buf, kernel_len) != (ssize_t)kernel_len) {
        perror("read karna.bin");
        close(fd);
        free(kernel_buf);
        return 1;
    }
    close(fd);

    int kvm_fd = open("/dev/kvm", O_RDWR | O_CLOEXEC);
    if (kvm_fd < 0) {
        perror("open /dev/kvm");
        free(kernel_buf);
        return 1;
    }

    const char *repl_script =
        "(+ 10 (* 4 8))\n"
        "(timer)\n"
        "(sched-status)\n"
        "(cells)\n"
        "(tick 5)\n"
        "(sched-status)\n"
        "(hotswap)\n"
        "(sched-status)\n"
        "(tick 5)\n"
        "(sched-status)\n"
        "(cells)\n"
        "(hotswap-bad)\n"
        "(hotswap-bench 1000)\n"
        "(fb-info)\n"
        "(halt)\n";

    int ipa_bits = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_VM_IPA_SIZE);
    printf("=== [1/2] LIVE BARE-METAL AARCH64 EL1 SESSION ON APPLE M1 /dev/kvm ===\n");
    printf("Host KVM IPA  : %d-bit (Apple M1 t8103 PARange)\n", ipa_bits);
    printf("Kernel binary : %s (%zu bytes / %.2f KiB)\n\n", bin_path, kernel_len,
           (double)kernel_len / 1024.0);

    struct RunMetrics m;
    if (run_karna_once(kvm_fd, kernel_buf, kernel_len, repl_script, 1, ppm_path, &m) != 0) {
        fprintf(stderr, "ERROR: KÄRNA VM run faulted!\n");
        close(kvm_fd);
        free(kernel_buf);
        return 1;
    }

    printf("\n=== FRAMEBUFFER VERIFICATION (HOST RAM INSPECTION, x2r10g10b10) ===\n");
    printf("Resolution      : %ux%u (stride=%u B, %.2f MiB)\n",
           FB_WIDTH, FB_HEIGHT, FB_STRIDE, (double)(FB_STRIDE * FB_HEIGHT) / (1024.0 * 1024.0));
    printf("Non-BG pixels   : %u\n", m.fb_non_bg_pixels);
    printf("Emerald bar px  : %u\n", m.fb_bar_pixels);
    printf("Accent glyph px : %u\n", m.fb_accent_pixels);
    printf("Bright ink px   : %u\n", m.fb_fg_pixels);
    if (m.fb_accent_pixels < 100 || m.fb_fg_pixels < 200) {
        fprintf(stderr, "ERROR: Framebuffer verification failed (too few glyph pixels)!\n");
        close(kvm_fd);
        free(kernel_buf);
        return 1;
    }

    printf("\n=== [2/2] COLD-BOOT LATENCY BENCHMARK (%d FRESH /dev/kvm BOOTS) ===\n", bench_iters);
    uint64_t *vm_setup = calloc((size_t)bench_iters, sizeof(uint64_t));
    uint64_t *boot_enter = calloc((size_t)bench_iters, sizeof(uint64_t));
    uint64_t *first_px = calloc((size_t)bench_iters, sizeof(uint64_t));
    uint64_t *repl_rdy = calloc((size_t)bench_iters, sizeof(uint64_t));

    for (int i = 0; i < bench_iters; i++) {
        struct RunMetrics bm;
        if (run_karna_once(kvm_fd, kernel_buf, kernel_len, "(halt)\n", 0, NULL, &bm) != 0) {
            fprintf(stderr, "ERROR: benchmark boot %d failed\n", i);
            return 1;
        }
        vm_setup[i] = bm.vm_setup_ns;
        boot_enter[i] = bm.boot_enter_ns;
        first_px[i] = bm.first_pixel_ns;
        repl_rdy[i] = bm.repl_ready_ns;
    }

    qsort(vm_setup, (size_t)bench_iters, sizeof(uint64_t), cmp_u64);
    qsort(boot_enter, (size_t)bench_iters, sizeof(uint64_t), cmp_u64);
    qsort(first_px, (size_t)bench_iters, sizeof(uint64_t), cmp_u64);
    qsort(repl_rdy, (size_t)bench_iters, sizeof(uint64_t), cmp_u64);

    int mid = bench_iters / 2;
    int p95 = (int)((bench_iters * 95) / 100);
    if (p95 >= bench_iters) p95 = bench_iters - 1;

    printf("VM setup (KVM_CREATE_VM + load) : min=%.1f us  med=%.1f us  p95=%.1f us\n",
           (double)vm_setup[0] / 1e3, (double)vm_setup[mid] / 1e3, (double)vm_setup[p95] / 1e3);
    printf("Reset -> kmain() entry          : min=%.1f us  med=%.1f us  p95=%.1f us\n",
           (double)boot_enter[0] / 1e3, (double)boot_enter[mid] / 1e3, (double)boot_enter[p95] / 1e3);
    printf("Reset -> First Framebuffer Frame: min=%.1f us  med=%.1f us  p95=%.1f us\n",
           (double)first_px[0] / 1e3, (double)first_px[mid] / 1e3, (double)first_px[p95] / 1e3);
    printf("Reset -> Lisp REPL Ready        : min=%.1f us  med=%.1f us  p95=%.1f us\n",
           (double)repl_rdy[0] / 1e3, (double)repl_rdy[mid] / 1e3, (double)repl_rdy[p95] / 1e3);

    free(vm_setup);
    free(boot_enter);
    free(first_px);
    free(repl_rdy);
    close(kvm_fd);
    free(kernel_buf);
    return 0;
}
