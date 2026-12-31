// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stddef.h>
#include <stdint.h>

// The bytes half() makes of a picture of w by h, both to be divided by 4.
static inline size_t half_size(size_t w, size_t h) { return w / 2 * (h / 2) * 3 / 2; }

// An NV12 picture at half its width and height, each pixel the mean of four; the planes one after another, without gaps.
static inline void half(const uint8_t *restrict luma, size_t row, const uint8_t *restrict colour, size_t colour_row,
                        size_t w, size_t h, uint8_t *restrict out) {
  for (size_t y = 0; y + 1 < h; y += 2, out += w / 2) {
    const uint8_t *restrict a = luma + y * row, *restrict b = a + row;
    for (size_t x = 0; x < w / 2; x++) out[x] = (uint8_t)((a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1] + 2) >> 2);
  }
  for (size_t y = 0; y + 1 < h / 2; y += 2, out += w / 2) {
    const uint8_t *restrict a = colour + y * colour_row, *restrict b = a + colour_row;
    for (size_t x = 0; x < w / 4; x++) {
      out[2 * x] = (uint8_t)((a[4 * x] + a[4 * x + 2] + b[4 * x] + b[4 * x + 2] + 2) >> 2);
      out[2 * x + 1] = (uint8_t)((a[4 * x + 1] + a[4 * x + 3] + b[4 * x + 1] + b[4 * x + 3] + 2) >> 2);
    }
  }
}
