// SPDX-License-Identifier: GPL-3.0-or-later
// The viewfinder's picture at half its size (guest/camera/half.h).
#include "../../guest/camera/half.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main(void) {
  static const size_t sizes[][2] = {{4, 4}, {36, 8}, {1920, 1440}};
  for (int s = 0; s < 3; s++) {
    size_t w = sizes[s][0], h = sizes[s][1], row = w + 24, n = half_size(w, h);
    uint8_t *y = malloc(row * h), *c = malloc(row * h / 2), *out = malloc(n + 1);
    if (!y || !c || !out) return 2;
    for (size_t i = 0; i < row * h; i++) y[i] = (uint8_t)(i * 2654435761u >> 24);
    for (size_t i = 0; i < row * h / 2; i++) c[i] = (uint8_t)(i * 2246822519u >> 24);
    out[n] = 0xA5;
    half(y, row, c, row, w, h, out);
    int bad = out[n] != 0xA5;
    for (size_t v = 0; v < h / 2; v++) for (size_t u = 0; u < w / 2; u++)
      bad += out[v * (w / 2) + u] != (y[2 * v * row + 2 * u] + y[2 * v * row + 2 * u + 1] + y[(2 * v + 1) * row + 2 * u] + y[(2 * v + 1) * row + 2 * u + 1] + 2) / 4;
    const uint8_t *uv = out + w / 2 * (h / 2);
    for (size_t v = 0; v < h / 4; v++) for (size_t u = 0; u < w / 4; u++) for (size_t k = 0; k < 2; k++)
      bad += uv[v * (w / 2) + 2 * u + k] != (c[2 * v * row + 4 * u + k] + c[2 * v * row + 4 * u + 2 + k] + c[(2 * v + 1) * row + 4 * u + k] + c[(2 * v + 1) * row + 4 * u + 2 + k] + 2) / 4;
    if (bad) { printf("%zux%zu: %d bytes wrong\n", w, h, bad); return 1; }
    free(y); free(c); free(out);
  }
  puts("halftest: ok");
  return 0;
}
