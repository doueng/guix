
// Random 4 KiB O_DIRECT reads from one file for SECONDS.
// cc -O2 fileread.c -o fileread -luring -lpthread
// ./fileread FILE pread THREADS SECONDS     (blocking pread, one per thread)
// ./fileread FILE uring DEPTH SECONDS       (one thread, DEPTH reads in flight)
#define _GNU_SOURCE
#include <liburing.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#define BS 4096
static int fd; static off_t blocks; static volatile int stop; static int secs;
static long long done_total; static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static off_t rnd(unsigned *s) { *s = *s * 1103515245 + 12345; return (off_t)((*s >> 1) % blocks) * BS; }

static void *preader(void *arg) {
  unsigned seed = (unsigned)(long)arg * 7919 + 1; char *b = aligned_alloc(BS, BS); long long n = 0;
  while (!stop) { if (pread(fd, b, BS, rnd(&seed)) != BS) { perror("pread"); exit(1); } n++; }
  pthread_mutex_lock(&mu); done_total += n; pthread_mutex_unlock(&mu); return NULL;
}
static void *stopper(void *a) { (void)a; sleep(secs); stop = 1; return NULL; }

int main(int argc, char **argv) {
  if (argc < 5) { fprintf(stderr, "usage: see top of file\n"); return 2; }
  fd = open(argv[1], O_RDONLY | O_DIRECT); if (fd < 0) { perror("open"); return 1; }
  struct stat st; fstat(fd, &st); blocks = st.st_size / BS;
  int k = atoi(argv[3]); secs = atoi(argv[4]);
  struct timespec t0, t1; clock_gettime(CLOCK_MONOTONIC, &t0);
  pthread_t stp; pthread_create(&stp, NULL, stopper, NULL);
  if (!strcmp(argv[2], "pread")) {
    pthread_t t[256];
    for (long i = 0; i < k; i++) pthread_create(&t[i], NULL, preader, (void *)i);
    for (int i = 0; i < k; i++) pthread_join(t[i], NULL);
  } else {
    struct io_uring ring; io_uring_queue_init(k, &ring, 0);
    io_uring_register_files(&ring, &fd, 1);          // fixed file: slot 0
    char *pool = aligned_alloc(BS, (size_t)k * BS);
    struct iovec iov = { pool, (size_t)k * BS };
    io_uring_register_buffers(&ring, &iov, 1);        // registered buffer: pinned once
    unsigned seed = 1;
    for (int i = 0; i < k; i++) {
      struct io_uring_sqe *s = io_uring_get_sqe(&ring);
      io_uring_prep_read_fixed(s, 0, pool + (size_t)i * BS, BS, rnd(&seed), 0);
      s->flags |= IOSQE_FIXED_FILE; io_uring_sqe_set_data64(s, i);
    }
    long long n = 0;
    while (!stop) {
      io_uring_submit_and_wait(&ring, 1);
      struct io_uring_cqe *c; unsigned head, seen = 0;
      io_uring_for_each_cqe(&ring, head, c) {
        if (c->res != BS) { fprintf(stderr, "read: %d\n", c->res); return 1; }
        seen++; n++; int i = (int)c->user_data;
        struct io_uring_sqe *s = io_uring_get_sqe(&ring);  // refill the slot that finished
        io_uring_prep_read_fixed(s, 0, pool + (size_t)i * BS, BS, rnd(&seed), 0);
        s->flags |= IOSQE_FIXED_FILE; io_uring_sqe_set_data64(s, i);
      }
      io_uring_cq_advance(&ring, seen);
    }
    done_total = n;
  }
  clock_gettime(CLOCK_MONOTONIC, &t1);
  double el = (t1.tv_sec - t0.tv_sec) + (t1.tv_nsec - t0.tv_nsec) / 1e9;
  struct rusage ru; getrusage(RUSAGE_SELF, &ru);
  double cpu = ru.ru_utime.tv_sec + ru.ru_stime.tv_sec + (ru.ru_utime.tv_usec + ru.ru_stime.tv_usec) / 1e6;
  printf("%s %d: %.0f reads/s, %.1f us CPU per read, %ld threads\n", argv[2], k, done_total / el, cpu * 1e6 / done_total,
         !strcmp(argv[2], "pread") ? (long)k : 1L);
}
