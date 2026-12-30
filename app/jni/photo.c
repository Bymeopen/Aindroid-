// SPDX-License-Identifier: GPL-3.0-or-later
#include "photo.h"

static inline uint8_t within(int v, int most) { return (uint8_t)(v < 16 ? 16 : v > most ? most : v); }

static void brightness(const uint8_t* restrict p, uint8_t* restrict out, int w) {
  for (int x = 0; x < w; x++)
    out[x] = within(16 + ((16829 * p[4 * x] + 33039 * p[4 * x + 1] + 6416 * p[4 * x + 2] + 32768) >> 16), 235);
}

static void colour(const uint8_t* restrict p, const uint8_t* restrict q, uint8_t* restrict out, int w) {
  for (int x = 0; x < w / 2; x++) {
    const uint8_t *a = p + 8 * x, *b = q + 8 * x;
    int r = (a[0] + a[4] + b[0] + b[4] + 2) >> 2, g = (a[1] + a[5] + b[1] + b[5] + 2) >> 2, l = (a[2] + a[6] + b[2] + b[6] + 2) >> 2;
    out[2 * x] = within(((-9714 * r - 19070 * g + 28784 * l + 32768) >> 16) + 128, 240);
    out[2 * x + 1] = within(((28784 * r - 24103 * g - 4681 * l + 32768) >> 16) + 128, 240);
  }
}

static void turn(uint8_t* p, int n, int size) {
  for (int a = 0, b = n - 1; a < b; a++, b--) for (int k = 0; k < size; k++) {
    uint8_t t = p[a * size + k];
    p[a * size + k] = p[b * size + k];
    p[b * size + k] = t;
  }
}

void photo_nv12(const uint8_t* rgba, size_t row, int w, int h, int turned, uint8_t* out) {
  uint8_t* uv = out + (size_t)w * h;
  for (int y = 0; y < h; y += 2) {
    const uint8_t *p = rgba + (size_t)y * row, *q = p + row;
    uint8_t *up = out + (size_t)(turned ? h - 1 - y : y) * w, *down = turned ? up - w : up + w, *c = uv + (size_t)(turned ? h - 2 - y : y) / 2 * w;
    brightness(p, up, w);
    brightness(q, down, w);
    colour(p, q, c, w);
    if (!turned) continue;
    turn(up, w, 1);
    turn(down, w, 1);
    turn(c, w / 2, 2);
  }
}
