// SPDX-License-Identifier: GPL-3.0-or-later
// A decoded photo as the picture iOS takes (photo.c).
#pragma once
#include <stddef.h>
#include <stdint.h>

// Rows of R, G, B, A bytes, `row` bytes apart, to NV12 of the same even size: BT.601, 16 to 235, the same to the bit as
// CameraYuv.argbRowPairToNv12. turned: upside down.
void photo_nv12(const uint8_t* rgba, size_t row, int w, int h, int turned, uint8_t* out);
