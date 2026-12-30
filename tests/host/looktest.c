// SPDX-License-Identifier: GPL-3.0-or-later
// app/jni/look.c: what each setting does to a picture, and that whole vectors and single bytes agree.
#include "../../app/jni/look.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static int fails;
static void check(int ok, const char* what) { if (!ok) { fails++; printf("FAIL %s\n", what); } }

int main(void) {
  Look l;
  look_make(&l, 0, 1, 0, 0, 0, 0);
  int same = 1;
  for (int i = 0; i < 256; i++) same &= l.y[i] == i && l.u[i] == i && l.v[i] == i;
  check(same, "nothing asked for changes nothing");
  for (int c = -32; c <= 40; c += 6) for (int g = -24; g <= 30; g += 6) {
   for (int e = 0; e < 9; e++) {
    look_make(&l, c / 100.0, 1, 0, g / 100.0, (e % 3 - 1) * 0.3, (e / 3 - 1) * 0.3);
    int up = 1;
    for (int i = 1; i < 256; i++) up &= l.y[i] >= l.y[i - 1];
    check(up, "brighter stays brighter");
    check(l.y[16] == 16 && l.y[235] == 235, "black and white stay");
   }
  }
  look_make(&l, 0.2, 1, 0, 0, 0, 0);
  check(l.y[60] < 60 && l.y[190] > 190, "contrast");
  look_make(&l, 0, 1.3, 0, 0, 0, 0);
  check(l.u[128] == 128 && l.v[128] == 128 && l.v[150] > 150 && l.v[106] < 106, "stronger colours, grey stays grey");
  look_make(&l, 0, 1, 4, 0, 0, 0);
  check(l.v[128] > 128 && l.u[128] < 128, "warmer");
  look_make(&l, 0, 1, 0, 0.2, 0, 0);
  check(l.y[125] > 125, "lighter");
  look_make(&l, 0, 1, 0, 0, 0.3, 0);
  check(l.y[60] > 65 && l.y[210] < 213, "shadows lifted, the bright left alone");
  look_make(&l, 0, 1, 0, 0, 0, 0.3);
  check(l.y[200] <= 194 && l.y[50] > 48, "highlights held back, the dark left alone");

  look_make(&l, 0.14, 1.18, 2, 0.07, 0, 0);
  const int sizes[][2] = {{2, 2}, {34, 6}, {1920, 1440}, {4096, 3072}};
  for (int k = 0; k < 4; k++) {
    int w = sizes[k][0], h = sizes[k][1], all = w * h * 3 / 2, right = 1;
    uint8_t *a = malloc(all + 1), *b = malloc(all);
    unsigned r = 5;
    for (int i = 0; i < all; i++) a[i] = b[i] = (uint8_t)((r = r * 1103515245 + 12345) >> 16);
    a[all] = 77;
    struct timespec s, e;
    clock_gettime(CLOCK_MONOTONIC, &s);
    look_apply(&l, a, w, h);
    clock_gettime(CLOCK_MONOTONIC, &e);
    for (int i = 0; i < all; i++) right &= a[i] == (i < w * h ? l.y[b[i]] : i % 2 ? l.v[b[i]] : l.u[b[i]]);
    check(right, "every pixel by its table");
    check(a[all] == 77, "nothing written behind the picture");
    printf("%dx%d: %.1f ms here\n", w, h, (e.tv_sec - s.tv_sec) * 1e3 + (e.tv_nsec - s.tv_nsec) / 1e6);
    free(a); free(b);
  }
  puts(fails ? "looktest: FAILED" : "looktest: all passed");
  return fails != 0;
}
