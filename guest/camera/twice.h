// SPDX-License-Identifier: GPL-3.0-or-later
// A plane at twice its width and height, for films of 4K: vImage's scaling took a Xiaomi 17 some 90 ms a frame, and films came
// to ten pictures a second. A new sample is the mean of its two neighbours, which is all there is to see in either.
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

// `each`: bytes a sample, 1 or 2; w and h in samples.
static inline void twice_row(const uint8_t *restrict in, size_t w, uint8_t *restrict out, size_t each) {
  size_t n = w * each, i = 0;
#if defined(__ARM_NEON)
  // The sample after the last one is read as well, so the last ones are left to the loops below.
  if (each == 1) {
    for (; i + 17 <= n; i += 16) {
      uint8x16_t a = vld1q_u8(in + i);
      vst2q_u8(out + 2 * i, ((uint8x16x2_t){{a, vrhaddq_u8(a, vld1q_u8(in + i + 1))}}));
    }
  } else {
    for (; i + 18 <= n; i += 16) {
      uint8x16_t a = vld1q_u8(in + i);
      uint16x8x2_t both = {{vreinterpretq_u16_u8(a), vreinterpretq_u16_u8(vrhaddq_u8(a, vld1q_u8(in + i + 2)))}};
      vst2q_u8(out + 2 * i, vuzpq_u8(vreinterpretq_u8_u16(vzip1q_u16(both.val[0], both.val[1])),
                                     vreinterpretq_u8_u16(vzip2q_u16(both.val[0], both.val[1]))));
    }
  }
#endif
  for (; i < n; i += each)
    for (size_t k = 0; k < each; k++) {
      uint8_t a = in[i + k], b = i + each < n ? in[i + each + k] : a;
      out[2 * i + k] = a;
      out[2 * i + each + k] = (uint8_t)((a + b + 1) / 2);
    }
}

static inline void twice(const uint8_t *in, size_t inRow, size_t w, size_t h, uint8_t *out, size_t outRow, size_t each) {
  size_t length = 2 * w * each;
  for (size_t y = 0; y < h; y++) twice_row(in + y * inRow, w, out + 2 * y * outRow, each);
  for (size_t y = 0; y < h; y++) {
    const uint8_t *restrict a = out + 2 * y * outRow, *restrict b = y + 1 < h ? a + 2 * outRow : a;
    uint8_t *restrict m = out + (2 * y + 1) * outRow;
    size_t i = 0;
#if defined(__ARM_NEON)
    for (; i + 16 <= length; i += 16) vst1q_u8(m + i, vrhaddq_u8(vld1q_u8(a + i), vld1q_u8(b + i)));
#endif
    for (; i < length; i++) m[i] = (uint8_t)((a[i] + b[i] + 1) / 2);
  }
}
