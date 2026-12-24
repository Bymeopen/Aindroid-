// SPDX-License-Identifier: GPL-3.0-or-later
#include "photo.h"

static uint8_t byte(int v) { return (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v); }

// Coefficients in 65536ths; each row of them adds up to 65536 or to 0, so that grey stays grey.
static uint8_t bright(const uint8_t* p) { return (uint8_t)((19595 * p[0] + 38470 * p[1] + 7471 * p[2] + 32768) >> 16); }

void photo_nv12(const uint8_t* rgba, size_t row, int w, int h, int turn, uint8_t* dst) {
  int swap = turn == 90 || turn == 270, ow = swap ? h : w;
  uint8_t* uv = dst + (size_t)w * h;
  if (turn == 0) {  // most photos; simple enough for the compiler to do many pixels at once
    for (int y = 0; y < h; y++) {
      const uint8_t* restrict p = rgba + (size_t)y * row;
      uint8_t* restrict out = dst + (size_t)y * w;
      for (int x = 0; x < w; x++) out[x] = (uint8_t)((19595 * p[4 * x] + 38470 * p[4 * x + 1] + 7471 * p[4 * x + 2] + 32768) >> 16);
    }
  } else {
    for (int y = 0; y < h; y++) {
      const uint8_t* p = rgba + (size_t)y * row;
      for (int x = 0; x < w; x++) {
        int tx = turn == 90 ? h - 1 - y : turn == 180 ? w - 1 - x : y, ty = turn == 90 ? x : turn == 180 ? h - 1 - y : w - 1 - x;
        dst[(size_t)ty * ow + tx] = bright(p + 4 * x);
      }
    }
  }
  int cw = w / 2, ch = h / 2;
  for (int y = 0; y < ch; y++) {
    const uint8_t *p = rgba + (size_t)2 * y * row, *q = p + row;
    for (int x = 0; x < cw; x++, p += 8, q += 8) {
      int r = p[0] + p[4] + q[0] + q[4], g = p[1] + p[5] + q[1] + q[5], b = p[2] + p[6] + q[2] + q[6];  // of four pixels
      int tx = turn == 0 ? x : turn == 90 ? ch - 1 - y : turn == 180 ? cw - 1 - x : y;
      int ty = turn == 0 ? y : turn == 90 ? x : turn == 180 ? ch - 1 - y : cw - 1 - x;
      uint8_t* out = uv + (size_t)ty * ow + 2 * tx;
      out[0] = byte(((-11059 * r - 21709 * g + 32768 * b + 131072) >> 18) + 128);
      out[1] = byte(((32768 * r - 27439 * g - 5329 * b + 131072) >> 18) + 128);
    }
  }
}
