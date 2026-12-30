// SPDX-License-Identifier: GPL-3.0-or-later
// Video stabilization from the phone's gyroscope (stabilize.c).
#pragma once
#include <stdint.h>

typedef struct Stab Stab;

// NV12 frames of sw x sh are redrawn as w x h, of the same shape. Focal length in source pixels, the camera's x (right), y (down) and z (forward)
// axes as rows in the sensors' coordinates, and how much the picture is enlarged to have edges to spare.
Stab* stab_new(int sw, int sh, int w, int h, double focal, const double axes[9], double crop);
// The threads that draw beside the caller, by their system ids; how many.
int stab_threads(Stab* s, int* tids, int most);
void stab_free(Stab* s);
// Sharpens what is drawn while not calm by that much more, 0 to 192 (0 at first); below 0 nothing is sharpened, which is less work.
void stab_firm(Stab* s, int amount);
// The camera zoomed: the next frame's focal length, and the enlargement to draw it with. Both may change with every frame.
void stab_zoom(Stab* s, double focal, double crop);
// calm: frames are only enlarged, by the caller alone and at a fraction of the work, until it is taken back; steadying then starts anew
// from where the phone points, so that the picture does not jump.
void stab_calm(Stab* s, int calm);
// The caller holds frames back until the gyroscope has told this many ns more: a turn is then joined and left over all that time
// instead of at the edge. 0: not at all. Frames for which the gyroscope is not that far are steadied as without.
void stab_ahead(Stab* s, int64_t ns);
// Turning rate in rad/s about the device's axes; ns on the clock the frames have.
void stab_gyro(Stab* s, int64_t t, double x, double y, double z);
// ts: start of the first row's exposure. skew: from the first row to the last, negative when the
// picture is upside down to the readout. Returns 0 for a steadied frame, 1 for one only
// enlarged (no gyroscope data), 2 once when the gyroscope does not match the picture: later frames are only enlarged.
// The picture may lie in memory as the camera left it: rows further apart than its width, and Cr before Cb.
typedef struct {
  const uint8_t *y, *uv;
  int y_row, uv_row, cr_first;
} StabPicture;
int stab_picture(Stab* s, const StabPicture* src, uint8_t* dst, int64_t ts, int64_t exposure, int64_t skew);
// The same with the planes one after another.
int stab_frame(Stab* s, const uint8_t* src, uint8_t* dst, int64_t ts, int64_t exposure, int64_t skew);

typedef struct {
  int frames, blind, clamped, samples;  // blind: without gyroscope data; samples: measured motions
  double slope[2], corr[2];             // picture's motion against the gyroscope's, x and y (1 is perfect)
  double shift_ms;                      // correction found for the clocks
  double shake_in, shake_out;           // mean change of motion between frames, source pixels, before and after
  double ahead_ms;                      // how far ahead the gyroscope was known lately
  int lenses;                           // jumps of the picture taken up, as when the camera changes its lens
  double gain[2];                       // enlargement of the gyroscope's motion in use
} StabStats;
void stab_stats(const Stab* s, StabStats* out);
void stab_view(const Stab* s, double q[4]);  // the steadied camera's orientation (tests)
