
// Echo benchmark: one single-threaded server, epoll or io_uring, and an epoll
// client that keeps CONNS connections each with one 64-byte message in flight.
// cc -O2 echo.c -o echo -luring -lpthread
// ./echo server epoll|uring|uring-mshot PORT   ./echo client PORT CONNS SECONDS THREADS
#define _GNU_SOURCE
#include <liburing.h>
#include <sys/epoll.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <time.h>

#define MSG 64
#define MAXFD 65536
static void die(const char *m) { perror(m); exit(1); }
static void pin(int cpu) { cpu_set_t s; CPU_ZERO(&s); CPU_SET(cpu, &s); sched_setaffinity(0, sizeof s, &s); }

static int listener(int port) {
  int fd = socket(AF_INET, SOCK_STREAM, 0), one = 1;
  setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
  struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
  if (bind(fd, (void *)&a, sizeof a) || listen(fd, 1024)) die("bind/listen");
  return fd;
}

// ---- epoll server: wait for readiness, then read and write ourselves ----
static void serve_epoll(int lfd) {
  int ep = epoll_create1(0);
  struct epoll_event ev = { .events = EPOLLIN, .data.fd = lfd }, evs[256];
  epoll_ctl(ep, EPOLL_CTL_ADD, lfd, &ev);
  char buf[4096];
  for (;;) {
    int n = epoll_wait(ep, evs, 256, -1);            // syscall 1: who is ready?
    for (int i = 0; i < n; i++) {
      int fd = evs[i].data.fd;
      if (fd == lfd) {
        int c = accept(lfd, NULL, NULL), one = 1;
        setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        ev.events = EPOLLIN; ev.data.fd = c; epoll_ctl(ep, EPOLL_CTL_ADD, c, &ev);
        continue;
      }
      ssize_t r = read(fd, buf, sizeof buf);          // syscall 2 per ready socket
      if (r <= 0) { close(fd); continue; }
      write(fd, buf, r);                              // syscall 3 per ready socket
    }
  }
}

// ---- io_uring server: ask the kernel to do the recv and send for us ----
enum { ACCEPT, RECV, SEND };
#define TAG(op, fd) (((uint64_t)(op) << 32) | (uint32_t)(fd))
static char bufs[MAXFD][MSG * 4];

static void serve_uring(int lfd, int mshot) {
  struct io_uring ring;
  struct io_uring_params p = { .flags = IORING_SETUP_SINGLE_ISSUER | IORING_SETUP_DEFER_TASKRUN, .cq_entries = 8192 };
  p.flags |= IORING_SETUP_CQSIZE;
  if (io_uring_queue_init_params(1024, &ring, &p)) die("io_uring_queue_init");
  struct io_uring_buf_ring *br = NULL; char *pool = NULL; const int NB = 4096, BS = MSG * 4;
  if (mshot) {                                        // provided buffer ring: the kernel picks a buffer
    int err; br = io_uring_setup_buf_ring(&ring, NB, 0, 0, &err);
    if (!br) die("buf ring");
    pool = aligned_alloc(4096, (size_t)NB * BS);
    for (int i = 0; i < NB; i++) io_uring_buf_ring_add(br, pool + (size_t)i * BS, BS, i, io_uring_buf_ring_mask(NB), i);
    io_uring_buf_ring_advance(br, NB);
  }
  struct io_uring_sqe *s = io_uring_get_sqe(&ring);
  io_uring_prep_multishot_accept(s, lfd, NULL, NULL, 0); // one SQE, a CQE per new connection
  io_uring_sqe_set_data64(s, TAG(ACCEPT, lfd));
  for (;;) {
    io_uring_submit_and_wait(&ring, 1);               // one syscall: submit all, wait for >= 1
    struct io_uring_cqe *c; unsigned head, seen = 0;
    io_uring_for_each_cqe(&ring, head, c) {
      seen++;
      int op = c->user_data >> 32, fd = (uint32_t)c->user_data;
      if (op == ACCEPT) {
        int one = 1, cfd = c->res; setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        s = io_uring_get_sqe(&ring);
        if (mshot) { io_uring_prep_recv_multishot(s, cfd, NULL, 0, 0); s->flags |= IOSQE_BUFFER_SELECT; s->buf_group = 0; }
        else io_uring_prep_recv(s, cfd, bufs[cfd], sizeof bufs[cfd], 0);
        io_uring_sqe_set_data64(s, TAG(RECV, cfd));
      } else if (op == RECV) {
        if (c->res <= 0) { close(fd); continue; }
        char *data = bufs[fd];
        if (mshot) {                                  // copy out, hand the buffer straight back
          int bid = c->flags >> IORING_CQE_BUFFER_SHIFT;
          memcpy(data, pool + (size_t)bid * BS, c->res);
          io_uring_buf_ring_add(br, pool + (size_t)bid * BS, BS, bid, io_uring_buf_ring_mask(NB), 0);
          io_uring_buf_ring_advance(br, 1);
        }
        s = io_uring_get_sqe(&ring);
        io_uring_prep_send(s, fd, data, c->res, 0);
        io_uring_sqe_set_data64(s, TAG(SEND, fd));
        if (!mshot) {                                 // re-arm the recv, linked after the send
          s->flags |= IOSQE_IO_LINK;
          s = io_uring_get_sqe(&ring);
          io_uring_prep_recv(s, fd, bufs[fd], sizeof bufs[fd], 0);
          io_uring_sqe_set_data64(s, TAG(RECV, fd));
        } else if (!(c->flags & IORING_CQE_F_MORE)) { // multishot ended: arm it again
          s = io_uring_get_sqe(&ring);
          io_uring_prep_recv_multishot(s, fd, NULL, 0, 0); s->flags |= IOSQE_BUFFER_SELECT; s->buf_group = 0;
          io_uring_sqe_set_data64(s, TAG(RECV, fd));
        }
      }
    }
    io_uring_cq_advance(&ring, seen);
  }
}

// ---- client ----
static int g_port, g_conns, g_secs, g_threads; static volatile int stop, started;
static long long total;
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static void *client(void *arg) {
  long id = (long)arg; pin(4 + id % 3);              // server owns CPU 7
  int n = g_conns / g_threads, ep = epoll_create1(0);
  char msg[MSG], in[MSG * 4]; memset(msg, 'x', MSG);
  struct epoll_event ev, evs[256];
  for (int i = 0; i < n; i++) {
    int fd = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(g_port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    if (connect(fd, (void *)&a, sizeof a)) die("connect");
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    ev.events = EPOLLIN; ev.data.fd = fd; epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev);
    write(fd, msg, MSG);
  }
  long long count = 0;
  while (!stop) {
    int k = epoll_wait(ep, evs, 256, 100);
    for (int i = 0; i < k; i++) {
      ssize_t r = read(evs[i].data.fd, in, sizeof in);
      if (r <= 0) die("client read");
      if (started) count += r / MSG;
      write(evs[i].data.fd, msg, MSG);
    }
  }
  pthread_mutex_lock(&mu); total += count; pthread_mutex_unlock(&mu);
  return NULL;
}

int main(int argc, char **argv) {
  if (argc >= 4 && !strcmp(argv[1], "server")) {
    pin(7);
    int lfd = listener(atoi(argv[3]));
    if (!strcmp(argv[2], "epoll")) serve_epoll(lfd);
    else serve_uring(lfd, !strcmp(argv[2], "uring-mshot"));
  } else if (argc >= 6 && !strcmp(argv[1], "client")) {
    g_port = atoi(argv[2]); g_conns = atoi(argv[3]); g_secs = atoi(argv[4]); g_threads = atoi(argv[5]);
    pthread_t t[64];
    for (long i = 0; i < g_threads; i++) pthread_create(&t[i], NULL, client, (void *)i);
    sleep(1); started = 1;                            // 1 s warm-up
    sleep(g_secs); stop = 1;
    for (int i = 0; i < g_threads; i++) pthread_join(t[i], NULL);
    printf("%d conns: %.0f round trips/s\n", g_conns, total / (double)g_secs);
  } else { fprintf(stderr, "usage: see top of file\n"); return 2; }
}
