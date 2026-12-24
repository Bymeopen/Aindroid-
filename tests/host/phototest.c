// SPDX-License-Identifier: GPL-3.0-or-later
// app/jni/photo.c: known colours, full range, and the four turns.
#include "../../app/jni/photo.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int fails;
static void check(int ok, const char* what, int a, int b) {
  if (!ok) { fails++; printf("FAIL: %s (%d, %d)\n", what, a, b); }
}
static int near(int a, double b) { return fabs(a - b) <= 1.01; }

int main(void) {
  enum { W = 12, H = 8, ROW = W * 4 + 16 };
  static const uint8_t colours[][3] = {{0, 0, 0}, {255, 255, 255}, {128, 128, 128}, {255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {200, 120, 90}};
  uint8_t in[ROW * H], out[W * H * 3 / 2];
  for (size_t c = 0; c < sizeof colours / sizeof *colours; c++) {
    double r = colours[c][0], g = colours[c][1], b = colours[c][2], y = 0.299 * r + 0.587 * g + 0.114 * b;
    memset(in, 77, sizeof in);
    for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) memcpy(in + j * ROW + i * 4, colours[c], 3);
    photo_nv12(in, ROW, W, H, 0, out);
    for (int i = 0; i < W * H; i++) check(near(out[i], y), "brightness", (int)c, out[i]);
    for (int i = W * H; i < W * H * 3 / 2; i += 2) {
      check(near(out[i], fmin(255, 128 + (b - y) / 1.772)), "Cb", (int)c, out[i]);
      check(near(out[i + 1], fmin(255, 128 + (r - y) / 1.402)), "Cr", (int)c, out[i + 1]);
    }
  }
  // Each pair of pixels its own colour: where does it go?
  for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) {
    uint8_t* p = in + j * ROW + i * 4;
    p[0] = (uint8_t)(i / 2 * 40); p[1] = (uint8_t)(j / 2 * 60); p[2] = 90; p[3] = 255;
  }
  uint8_t plain[sizeof out];
  photo_nv12(in, ROW, W, H, 0, plain);
  for (int turn = 90; turn < 360; turn += 90) {
    int ow = turn == 180 ? W : H;
    photo_nv12(in, ROW, W, H, turn, out);
    for (int n = 1; n <= 2; n++) for (int j = 0; j < H / n; j++) for (int i = 0; i < W / n; i++) {
      int w = W / n, h = H / n, x = turn == 90 ? h - 1 - j : turn == 180 ? w - 1 - i : j, y = turn == 90 ? i : turn == 180 ? h - 1 - j : w - 1 - i;
      const uint8_t *a = plain + (n == 2 ? W * H : 0) + j * W + i * n, *b = out + (n == 2 ? W * H : 0) + y * ow + x * n;
      check(!memcmp(a, b, n), n == 1 ? "turned" : "turned colours", turn, j * 100 + i);
    }
  }
  puts(fails ? "phototest: FAILED" : "phototest: all passed");
  return fails != 0;
}
