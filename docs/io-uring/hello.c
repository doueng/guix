// cc hello.c -o hello -luring && ./hello FILE
// Read the first 4 KiB of FILE through io_uring.
#include <liburing.h>
#include <fcntl.h>
#include <stdio.h>

int main(int argc, char **argv) {
  struct io_uring ring;
  io_uring_queue_init(8, &ring, 0);                 // make the two rings, 8 slots

  int fd = open(argv[1], O_RDONLY);
  char buf[4096];
  struct io_uring_sqe *sqe = io_uring_get_sqe(&ring); // a free slot in the submission ring
  io_uring_prep_read(sqe, fd, buf, sizeof buf, 0);  // fill it: read(fd, buf, 4096) at offset 0
  io_uring_sqe_set_data64(sqe, 42);                 // our tag, handed back in the answer

  io_uring_submit(&ring);                           // one syscall: here is my work

  struct io_uring_cqe *cqe;
  io_uring_wait_cqe(&ring, &cqe);                   // wait for an answer in the completion ring
  printf("tag %llu: read %d bytes\n", (unsigned long long)cqe->user_data, cqe->res);
  io_uring_cqe_seen(&ring, cqe);                    // give the slot back
  io_uring_queue_exit(&ring);
}
