// SPDX-License-Identifier: GPL-3.0-or-later
// A decoded photo as the guest's camera takes it.
#pragma once
#include <stddef.h>
#include <stdint.h>

// RGBA of even size to brightness and pairs of colours, BT.601 in full range as Camera2's own YUV, turned clockwise by
// 0, 90, 180 or 270 degrees. dst: w * h * 3 / 2 bytes.
void photo_nv12(const uint8_t* rgba, size_t row, int w, int h, int turn, uint8_t* dst);
