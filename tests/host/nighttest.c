// SPDX-License-Identifier: GPL-3.0-or-later
// Noisy photos of a made-up scene, from a hand that shifts and turns, merged by app/jni/night.c:
// less noise, no detail lost, and nothing doubled where something moved.
#include "../../app/jni/night.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static int fails, W = 2048, H = 1536;
static void check(int ok, const char* what, double got) { if (!ok) { fails++; printf("FAIL: %s (%g)\n", what, got); } }
static uint32_t seed = 1;
static double uniform(void) { seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5; return seed / 4294967296.0; }
static double gauss(void) { return sqrt(-2 * log(uniform() + 1e-12)) * cos(2 * M_PI * uniform()); }

// Fine texture above, a plain wall below, lamps, and a ball at (bx, by).
static int patch;  // a patch of colour as bright as what is around it
static double scene(double x, double y, double bx, double by, int* colour) {
  double d = hypot(x - bx, y - by);
  *colour = 0;
  if (d < 140) { *colour = 1; return 150 + 25 * sin(x - bx) ; }
  double v = 60 + 0.02 * x;
  if (y < 960) v += 28 * sin(0.5 * x + 3 * sin(0.013 * y)) * sin(0.011 * x + 0.02 * y) + 25 * sin(0.071 * x) * sin(0.083 * y) + 15 * sin(0.45 * y + 0.02 * x);
  if (fmod(x + 5000, 300) < 14 && fmod(y + 5000, 260) < 14) v = 250;
  return v;
}
typedef struct { double dx, dy, turn, bx, by, blur; } Shot;
static int patched(int x, int y, Shot s) {
  double c = cos(s.turn), n = sin(s.turn), X = x - W / 2 - s.dx, Y = y - H / 2 - s.dy, a = c * X + n * Y + W / 2, b = -n * X + c * Y + H / 2;
  return patch && a > 700 && a < 1300 && b > 1100 && b < 1400;
}
static void shoot(uint8_t* out, Shot s, double noise) {
  double c = cos(s.turn), n = sin(s.turn);
  uint8_t* uv = out + W * H;
  for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
    double v = 0;
    int ball = 0, tries = s.blur > 0 ? 7 : 1;
    for (int i = 0; i < tries; i++) {
      double X = x - W / 2 - s.dx + (tries > 1 ? s.blur * (i / 6.0 - 0.5) : 0), Y = y - H / 2 - s.dy;
      v += scene(c * X + n * Y + W / 2, -n * X + c * Y + H / 2, s.bx, s.by, &ball) / tries;
    }
    double g = v + noise * gauss();
    out[y * W + x] = (uint8_t)fmax(0, fmin(255, g + 0.5));
    if (!(x & 1) && !(y & 1)) for (int e = 0; e < 2; e++)
      uv[y / 2 * W + x + e] = (uint8_t)fmax(0, fmin(255, (ball ? 90 + 70 * e : patched(x, y, s) ? 128 + 50 * e : 128) + noise * 0.6 * gauss() + 0.5));
  }
}
static double error(const uint8_t* a, const uint8_t* b, int x0, int y0, int x1, int y1) {
  double s = 0;
  for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) { double e = a[y * W + x] - b[y * W + x]; s += e * e; }
  return sqrt(s / ((x1 - x0) * (double)(y1 - y0)));
}

static NightStats run(const char* name, const Shot* shots, int count, double noise, double r[4]) {
  size_t size = (size_t)W * H * 3 / 2;
  uint8_t *f = malloc(size), *clean = malloc(size), *single = malloc(size);
  Night* n = night_new(W, H, count);
  for (int i = 0; i < count; i++) {
    shoot(f, shots[i], noise);
    check(night_add(n, f, 100 + i), "taken in", i);
    }
  check(!night_add(n, f, 0), "no more than asked for", 0);
  int64_t ts = 0;
  NightStats st;
  const uint8_t* out = night_merge(n, &ts, &st);
  check(out && ts == 100 + st.reference, "the reference's time", (double)ts);
  shoot(clean, shots[st.reference], 0);
  shoot(single, shots[st.reference], noise);
  int b = 40, bx = (int)(shots[st.reference].bx + shots[st.reference].dx), by = (int)(shots[st.reference].by + shots[st.reference].dy);
  r[0] = error(out, clean, b, b, W - b, 900) / error(single, clean, b, b, W - b, 900);
  r[1] = error(out, clean, b, 1000, W - b, H - b) / error(single, clean, b, 1000, W - b, H - b);
  r[2] = error(out + W * H, clean + W * H, b, 500, W - b, H / 2 - b) / error(single + W * H, clean + W * H, b, 500, W - b, H / 2 - b);
  r[3] = shots[0].bx > 0 ? error(out, clean, bx - 320 > 0 ? bx - 320 : 0, by - 160, bx + 320 < W ? bx + 320 : W, by + 160) : 0;
  printf("%s: frame %d of %d, used %d, kept %.2f, noise %.1f, moved %.0f px; error left: texture %.2f, wall %.2f, colour %.2f, ball %.1f\n", name,
         st.reference, count, st.used, st.kept, st.noise, st.shift, r[0], r[1], r[2], r[3]);
  night_free(n);
  free(f); free(clean); free(single);
  return st;
}

// An argument picks one of the eight cases.
int main(int argc, char** argv) {
  int only = argc > 1 ? atoi(argv[1]) : -1;
  NightStats st;
  double r[4];
  Shot hand[7] = {{0, 0, 0, -900, 0, 0}, {5.3, -3.1, 0.002, -900, 0, 0}, {11.7, -8.4, 0.004, -900, 0, 0}, {19.2, -9.9, 0.007, -900, 0, 0},
                  {31.6, -4.2, 0.010, -900, 0, 0}, {44.1, 6.7, 0.012, -900, 0, 0}, {58.5, 21.3, 0.013, -900, 0, 0}};
  if (only < 0 || only == 0) {
  st = run("hand", hand, 7, 10, r);
  check(r[0] < 0.62, "less noise in fine texture", r[0]);
  check(r[1] < 0.45, "less noise on a wall", r[1]);
  check(r[2] < 0.45, "less noise in the colours", r[2]);
  check(st.kept > 0.75, "most of it used", st.kept);
  }

  if (only < 0 || only == 1) {
  run("quiet", hand, 4, 2, r);
  check(r[0] < 1.6, "a clean picture stays one", r[0]);
  }

  if (only < 0 || only == 2) {
  Shot ball[7];
  memcpy(ball, hand, sizeof ball);
  for (int i = 0; i < 7; i++) { ball[i].bx = 300 + 45 * i; ball[i].by = 1200; }
  run("something moves", ball, 7, 8, r);
  check(r[3] < 8.6, "nothing doubled", r[3]);
  check(r[0] < 0.75, "the rest still better", r[0]);
  }

  if (only < 0 || only == 3) {
  Shot shaken[7];
  memcpy(shaken, hand, sizeof shaken);
  shaken[0].blur = 14; shaken[1].blur = 9; shaken[4].blur = 20;
  st = run("shaken", shaken, 7, 8, r);
  check(st.reference != 0 && st.reference != 1 && st.reference != 4, "a sharp one is the reference", st.reference);
  check(r[0] < 0.8, "not blurred by the others", r[0]);
  }

  if (only < 0 || only == 4) {
  Shot apart[2] = {{0, 0, 0, -900, 0, 0}, {900, 700, 0.5, -900, 0, 0}};
  run("nothing in common", apart, 2, 8, r);
  check(r[0] < 1.05, "a stranger is left out", r[0]);
  }

  if (only < 0 || only == 5) {
  check(!night_new(1000, 768, 3) && !night_new(1024, 768, 17), "refuses what it cannot do", 0);
  // As large as the phone's photos: how long it takes.
  W = 4096; H = 3072;
  size_t size = (size_t)W * H * 3 / 2;
  uint8_t* f = malloc(size);
  for (size_t i = 0; i < size; i++) { seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5; f[i] = (uint8_t)(100 + (seed >> 28) + ((i / 97) & 31)); }
  Night* n = night_new(W, H, 7);
  for (int i = 0; i < 7; i++) night_add(n, f, i);
  struct timespec a, b;
  int64_t ts;
  clock_gettime(CLOCK_MONOTONIC, &a);
  night_merge(n, &ts, &st);
  clock_gettime(CLOCK_MONOTONIC, &b);
  printf("7 of 12 MP: %.0f ms here\n", (b.tv_sec - a.tv_sec) * 1e3 + (b.tv_nsec - a.tv_nsec) / 1e6);
  night_free(n);
  free(f);
  }
  if (only < 0 || only == 6) {
  patch = 1;
  W = 2048; H = 1536;
  size_t size = (size_t)W * H * 3 / 2;
  uint8_t* f = malloc(size);
  Night* n = night_new(W, H, 7);
  for (int i = 0; i < 7; i++) { shoot(f, hand[i], 10); night_add(n, f, i); }
  int64_t ts;
  const uint8_t* out = night_merge(n, &ts, &st) + (size_t)W * H;
  int left = 700 + (int)lround(hand[st.reference].dx);
  double in = 0, outside = 0;
  for (int y = 580; y < 670; y++) { in += out[y * W + ((left + 12) | 1)] / 90.0; outside += out[y * W + ((left - 12) | 1)] / 90.0; }
  printf("colour edge: %.1f inside, %.1f outside\n", in, outside);
  check(in > 170 && outside < 136, "a colour stays within its edge", in - outside);
  night_free(n);
  free(f);
  }
  if (only < 0 || only == 7) {
  // Taken darker: a dark room with fine stripes, and a bright window with stripes of its own, that has to keep them.
  W = 2048; H = 1536;
  size_t size = (size_t)W * H * 3 / 2;
  uint8_t* f = malloc(size);
  for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
    int window = x > 1200 && x < 1800 && y > 300 && y < 1000;
    f[y * W + x] = (uint8_t)((window ? 215 : 45) + ((x / 6) % 2 ? 6 : -6));
  }
  for (size_t i = (size_t)W * H; i < size; i++) f[i] = i % 2 ? 118 : 138;
  for (int count = 1; count <= 4; count += 3) {
    Night* n = night_new(W, H, count);
    for (int i = 0; i < count; i++) night_add(n, f, i);
    night_target(n, 100);
    int64_t ts;
    const uint8_t* out = night_merge(n, &ts, &st);
    double all = 0, room[2] = {0}, window[2] = {0}, near = 0;
    for (size_t i = 0; i < (size_t)W * H; i++) all += out[i];
    for (int x = 0; x < 240; x++) { room[(x + 300) / 6 % 2] += out[700 * W + 300 + x] / 120.0; window[(x + 1380) / 6 % 2] += out[640 * W + 1380 + x] / 120.0; }
    for (int x = 1158; x < 1194; x++) near += out[640 * W + x] / 36.0;
    all /= (double)W * H;
    double dark = (room[0] + room[1]) / 2, bright = (window[0] + window[1]) / 2;
    printf("range, %d: mean %.1f, room %.1f +-%.1f, window %.1f +-%.1f, beside it %.1f, lift %.2f, colour %d\n", count, all, dark, (room[1] - room[0]) / 2,
           bright, (window[1] - window[0]) / 2, near, st.lift, out[(size_t)W * H + (size_t)300 * W + 300]);
    check(fabs(all - 100) < 5, "as bright as asked", all);
    check(dark > 60 && bright > dark + 60 && bright < 250, "lifted, in order", dark);
    check((room[1] - room[0]) / 2 > 7, "detail in the dark lifted with it", room[1] - room[0]);
    check((window[1] - window[0]) / 2 > 4, "detail in the light kept", window[1] - window[0]);
    check(fabs(near - dark) < 12, "no halo", near - dark);
    check(out[(size_t)W * H + (size_t)300 * W + 300] > 141, "colours lifted too", out[(size_t)W * H + (size_t)300 * W + 300]);
    night_free(n);
  }
  free(f);
  }
  if (only < 0 || only == 8) {
  // Contrast: a flat scene gets some, by a bounded amount; one with black and white in it stays as it is.
  W = 640; H = 512;
  size_t size = (size_t)W * H * 3 / 2;
  uint8_t* f = malloc(size);
  for (int flat = 0; flat < 2; flat++) {
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) f[y * W + x] = (uint8_t)(flat ? 30 + x * 110 / W : x * 255 / (W - 1));
    memset(f + (size_t)W * H, 140, size - (size_t)W * H);
    Night* n = night_new(W, H, 1);
    night_add(n, f, 1);
    night_tones(n);
    int64_t ts;
    const uint8_t* out = night_merge(n, &ts, &st);
    int first = out[100 * W + 2], last = out[100 * W + W - 3], order = 1;
    for (int x = 1; x < W; x++) order &= out[100 * W + x] >= out[100 * W + x - 1];
    printf("contrast, flat %d: %d to %d, by %.2f, colour %d\n", flat, first, last, st.stretch, out[(size_t)W * H]);
    check(order, "in order", flat);
    check(flat ? first >= 10 && first < 24 && last > 160 && last < 180 : first < 4 && last > 252, "as far as it goes", last - first);
    check(flat ? out[(size_t)W * H] == 143 : out[(size_t)W * H] == 140, "colours with it", out[(size_t)W * H]);
    night_free(n);
  }
  free(f);
  }
  puts(fails ? "nighttest: FAILED" : "nighttest: all passed");
  return fails != 0;
}
