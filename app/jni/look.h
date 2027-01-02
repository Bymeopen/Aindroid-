// SPDX-License-Identifier: GPL-3.0-or-later
// The colours and the contrast of an NV12 picture (look.c).
#pragma once
#include <stdint.h>

typedef struct { uint8_t y[256], u[256], v[256]; } Look;

// contrast: 0 none, 0.3 much, below 0 flatter. saturation: 1 as it is. warmth: above 0 warmer, in steps of the colours.
// light: 0 as it is, above 0 brighter in the middle tones, black and white staying where they are.
// shadows: above 0 lifts the dark parts. highlights: above 0 darkens the brightest, for what is in them to be seen. Full-range BT.601, as the camera gives it.
void look_make(Look* l, double contrast, double saturation, double warmth, double light, double shadows, double highlights);
void look_apply(const Look* l, uint8_t* nv12, int w, int h);
