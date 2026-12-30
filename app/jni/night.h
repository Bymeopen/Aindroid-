// SPDX-License-Identifier: GPL-3.0-or-later
// Several photos of a dark scene made into one with less noise (night.c).
#pragma once
#include <stdint.h>

typedef struct Night Night;

typedef struct {
  int reference;       // the frame the others were laid on, the sharpest
  int used;            // frames with a part in the photo, the reference included
  double kept;         // how much of the other frames was used, 0 to 1
  double noise;        // typical difference between two frames, in brightness steps
  double shift;        // farthest a frame had to be moved, pixels
  double lift;         // how much brighter the darkest parts were made
  double stretch;      // how much its contrast was raised, 1 for not
  double sharp[16];    // sharpness of each frame, the reference's being 1
} NightStats;

// Frames are NV12 of w x h, multiples of 16; at most 16 frames. NULL when it cannot be.
Night* night_new(int w, int h, int frames);
void night_free(Night* n);
int night_add(Night* n, const uint8_t* nv12, int64_t ts);  // 0 when full or out of memory
// The merged photo, valid until night_free, and the time of its reference. NULL without frames.
const uint8_t* night_merge(Night* n, int64_t* ts, NightStats* stats);
// For photos taken darker so that lamps and sky keep their detail: how bright the merged one is to be on average, 1 to 255,
// or 0 to leave it. Before night_merge.
void night_target(Night* n, double mean);
// Gives a merged photo without black or white in it more contrast. Before night_merge.
void night_tones(Night* n);
// How much of the noise that merging leaves is taken away, and how firmly fine detail is drawn: 0 to 2, 1 at first.
void night_finish(Night* n, double smooth, double detail);
