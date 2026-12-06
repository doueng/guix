// A Ghostty snapshot of an empty COLS x ROWS terminal on stdout: the start of
// a pane's data stream, for gfx_check.clj to feed brygga-render without Rex.
#include <ghostty/vt.h>
#include <stdio.h>
#include <stdlib.h>

int main(int argc, char **argv) {
  int cols = argc > 2 ? atoi(argv[1]) : 40, rows = argc > 2 ? atoi(argv[2]) : 10;
  GhosttyTerminal t = NULL;
  uint8_t *buf = NULL; size_t len = 0;
  if (ghostty_terminal_new(NULL, &t, (uint16_t)cols, (uint16_t)rows) != GHOSTTY_SUCCESS ||
      ghostty_snapshot_encode_alloc(t, NULL, &buf, &len) != GHOSTTY_SUCCESS) {
    fprintf(stderr, "snapshot: encode failed\n");
    return 1;
  }
  fwrite(buf, 1, len, stdout);
  return 0;
}
