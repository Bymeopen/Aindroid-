// SPDX-License-Identifier: GPL-3.0-or-later
#include "look.h"
#include <math.h>
#include <stddef.h>
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

static uint8_t byte(double v) { return (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v + 0.5); }

void look_make(Look* l, double contrast, double saturation, double warmth, double light, double shadows, double highlights) {
  for (int i = 0; i < 256; i++) {
    double t = (i - 16) / 219.0;
    if (t > 0 && t < 1) {
      t = pow(t, exp(-light));
      t -= contrast * sin(2 * M_PI * t) / (2 * M_PI);  // steeper in the middle, and nothing lost at either end
      double r = 1 - t;
      t += shadows * t * r * r * r - highlights * t * t * t * r;
      l->y[i] = byte(16 + 219 * t);
    } else {
      l->y[i] = (uint8_t)i;
    }
    // Strong colours are raised less than faint ones, or a red shirt would become a plain red patch.
    double c = i - 128, k = 1 + (saturation - 1) * (saturation > 1 ? 1 - fabs(c) / 160 : 1);
    l->u[i] = byte(128 + c * k - warmth);
    l->v[i] = byte(128 + c * k + warmth * 0.7);
  }
}

void look_apply(const Look* l, uint8_t* p, int w, int h) {
  size_t all = (size_t)w * h, i = 0;
  uint8_t* c = p + all;
#ifdef __ARM_NEON
  uint8x16x4_t y[4], u[4], v[4];
  for (int k = 0; k < 4; k++) {
    y[k] = vld1q_u8_x4(l->y + 64 * k);
    u[k] = vld1q_u8_x4(l->u + 64 * k);
    v[k] = vld1q_u8_x4(l->v + 64 * k);
  }
  const uint8x16_t step = vdupq_n_u8(64);
#define LOOK(t, x) ({ uint8x16_t at = (x), o = vqtbl4q_u8((t)[0], at); \
    for (int k = 1; k < 4; k++) { at = vsubq_u8(at, step); o = vqtbx4q_u8(o, (t)[k], at); } o; })
  for (; i + 16 <= all; i += 16) vst1q_u8(p + i, LOOK(y, vld1q_u8(p + i)));
#endif
  for (; i < all; i++) p[i] = l->y[p[i]];
  size_t j = 0;
#ifdef __ARM_NEON
  for (; j + 32 <= all / 2; j += 32) {
    uint8x16x2_t q = vld2q_u8(c + j);
    q.val[0] = LOOK(u, q.val[0]);
    q.val[1] = LOOK(v, q.val[1]);
    vst2q_u8(c + j, q);
  }
#endif
  for (; j + 1 < all / 2; j += 2) { c[j] = l->u[c[j]]; c[j + 1] = l->v[c[j + 1]]; }
}
