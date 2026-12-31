// SPDX-License-Identifier: GPL-3.0-or-later
// guest/camera/twice.h against the same said plainly, at sizes that end anywhere in a vector, and that it writes nothing else.
#include <stdio.h>
#include <stdlib.h>
#include "../../guest/camera/twice.h"

static int one(size_t w, size_t h, size_t each, size_t pad) {
  size_t row = w * each + pad, wide = 2 * w * each + pad;
  uint8_t *in = malloc(row * h), *out = malloc(wide * 2 * h);
  for (size_t i = 0; i < row * h; i++) in[i] = (uint8_t)rand();
  memset(out, 0xA5, wide * 2 * h);
  twice(in, row, w, h, out, wide, each);
  int bad = 0;
  for (size_t y = 0; y < 2 * h; y++) {
    size_t y0 = y / 2, y1 = y % 2 && y0 + 1 < h ? y0 + 1 : y0;
    for (size_t x = 0; x < 2 * w; x++) for (size_t k = 0; k < each; k++) {
      size_t x0 = x / 2, x1 = x % 2 && x0 + 1 < w ? x0 + 1 : x0;
      int a = (in[y0 * row + x0 * each + k] + in[y0 * row + x1 * each + k] + 1) / 2,
          b = (in[y1 * row + x0 * each + k] + in[y1 * row + x1 * each + k] + 1) / 2;
      bad += out[y * wide + x * each + k] != (a + b + 1) / 2;
    }
    for (size_t x = 2 * w * each; x < wide; x++) bad += out[y * wide + x] != 0xA5;
  }
  free(in);
  free(out);
  if (bad) printf("%zux%zu, %zu bytes each: %d wrong\n", w, h, each, bad);
  return bad;
}

int main(void) {
  int bad = 0;
  for (size_t each = 1; each <= 2; each++)
    for (size_t w = 1; w < 70; w++) bad += one(w, 1 + w % 5, each, w % 3 * 7);
  bad += one(1920, 1080, 1, 64) + one(960, 540, 2, 64);
  puts(bad ? "FAIL" : "OK");
  return bad != 0;
}
