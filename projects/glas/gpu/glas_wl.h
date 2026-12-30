#pragma once
#include <stdint.h>
/* Show a linear ABGR8888 dma-buf (w x h, stride bytes) in a window win_h tall; auto_steps>0 scrolls unattended then returns. */
int glas_wl_show(int fd, uint32_t w, uint32_t h, uint32_t stride, uint32_t win_h, int auto_steps);
