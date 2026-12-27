// SPDX-License-Identifier: GPL-3.0-or-later
// A made-up scene filmed by a shaking camera with a gyroscope: app/jni/stabilize.c has to redraw it
// as its steadied camera would have seen it, find a clock offset, and refuse axes that do not match.
#include "../../app/jni/stabilize.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

enum { W = 640, H = 480, OW = 480, OH = 360 };  // as 2880x2160 becomes 1920x1440, two thirds and more
static const double F = 444;  // the phone's main lens, scaled to 640
static int fails;
static void check(int ok, const char* what, double got) {
  if (!ok) { fails++; printf("FAIL: %s (%g)\n", what, got); }
}

// Back camera of a phone: right is down the phone (-Y), down is -X, forward is -Z.
static const double BACK[9] = {0, -1, 0, -1, 0, 0, 0, 0, -1};

typedef struct { double m[9]; } Mat;
static Mat mm(Mat a, Mat b) {
  Mat r;
  for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
    r.m[3 * i + j] = a.m[3 * i] * b.m[j] + a.m[3 * i + 1] * b.m[3 + j] + a.m[3 * i + 2] * b.m[6 + j];
  return r;
}
static Mat rodrigues(double x, double y, double z) {
  double a = sqrt(x * x + y * y + z * z), c = cos(a), s = a < 1e-12 ? 1 : sin(a) / a, k = a < 1e-12 ? 0.5 : (1 - c) / (a * a);
  Mat r = {{c + k * x * x, k * x * y - s * z, k * x * z + s * y, k * x * y + s * z, c + k * y * y, k * y * z - s * x,
            k * x * z - s * y, k * y * z + s * x, c + k * z * z}};
  return r;
}

// Device turning rate: hand shake, steps, and a pan (from side to side, held sideways). pan in rad/s.
static double lens = 1;  // the zoom ratio of the camera that films
static double aside[2];  // where a second lens looks beside the first, in pixels
static double pan, hand = 1, near = 1;  // near: how much further than turning alone the picture moves
static void rate(double t, double w[3]) {
  w[0] = 0.10 * sin(2 * M_PI * 1.9 * t) + 0.12 * sin(2 * M_PI * 5.3 * t + 1) + pan;
  w[1] = 0.12 * sin(2 * M_PI * 1.6 * t + 2) + 0.10 * sin(2 * M_PI * 6.1 * t);
  w[2] = 0.08 * sin(2 * M_PI * 2.3 * t + 0.5);
  for (int i = 0; i < 3; i++) w[i] *= hand;
}
enum { FINE = 4000 };  // orientation steps per second
static Mat* path;      // camera to world
static int steps;
static void film(double seconds) {
  steps = (int)(seconds * FINE) + 1;
  path = realloc(path, steps * sizeof(Mat));
  Mat r = rodrigues(0, 0, 0);
  for (int i = 0; i < steps; i++) {
    path[i] = r;
    double w[3], c[3];
    rate((i + 0.5) / FINE, w);
    for (int j = 0; j < 3; j++) c[j] = (BACK[3 * j] * w[0] + BACK[3 * j + 1] * w[1] + BACK[3 * j + 2] * w[2]) / FINE;
    r = mm(r, rodrigues(c[0], c[1], c[2]));
  }
}
static double scene(const Mat* r, double x, double y) {
  const double* m = r->m;
  double X = x / F / near / lens, Y = y / F / near / lens, a = m[0] * X + m[1] * Y + m[2], b = m[3] * X + m[4] * Y + m[5], c = m[6] * X + m[7] * Y + m[8];
  double u = atan2(a, c), v = b / sqrt(a * a + c * c);
  double g = sin(23 * u + 3 * sin(5 * v)) + sin(31 * v + 2 * sin(7 * u)) + sin(47 * u - 11) * 0.7 + sin(13 * u + 41 * v) * 0.6;
  return 128 + 28 * g;
}
static void shoot(uint8_t* out, double start, double skew) {
  for (int y = 0; y < H; y++) {
    const Mat* r = &path[(int)((start + skew * (y + 0.5) / H) * FINE + 0.5)];
    for (int x = 0; x < W; x++) out[y * W + x] = (uint8_t)(scene(r, x + 0.5 - W / 2 - aside[0], y + 0.5 - H / 2 - aside[1]) + 0.5);
  }
  for (int y = 0; y < H / 2; y++) for (int x = 0; x < W / 2; x++) {
    out[W * H + y * W + 2 * x] = out[2 * y * W + 2 * x];
    out[W * H + y * W + 2 * x + 1] = 255 - out[2 * y * W + 2 * x];
  }
}

static int zooming;
typedef struct { int code; double worst; StabStats st; } Run;
// late: how much later the gyroscope's clock is. sign: -1 for a gyroscope that turns the other way.
static Run run(double seconds, double skew, double late, double sign, const double axes[9]) {
  Run r = {0};
  uint8_t *in = malloc(W * H * 3 / 2), *out = malloc(OW * OH * 3 / 2);
  Stab* s = stab_new(W, H, OW, OH, F, axes, 1.2);
  film(seconds + 0.5);
  double fed = 0;
  int64_t base = 5000000000000LL;
  for (int n = 0; n < seconds * 30; n++) {
    double t = 0.1 + n / 30.0;
    for (; fed < t + 0.05; fed += 0.005) {
      double w[3];
      rate(fed, w);
      stab_gyro(s, base + (int64_t)((fed + late) * 1e9), sign * w[0], sign * w[1], sign * w[2]);
    }
    // Zooming to 5: the camera follows late and in steps, for a quarter less, and drawing makes up for the difference.
    double want = 1, crop = 1.2;
    if (zooming) {
      double late_t = (n / 5 * 5 - 3) / 30.0;
      want = fmin(5, pow(5, t / 3));
      double had = late_t < 0 ? 1 : fmin(5, pow(5, late_t / 3));
      lens = had / fmax(1, fmin(1.25, had));
      crop = 1.2 * want / lens;
      stab_zoom(s, F * lens, crop);
    }
    shoot(in, t, skew);
    lens = 1;
    int code = stab_frame(s, in, out, base + (int64_t)(t * 1e9), 0, (int64_t)(skew * 1e9));
    if (code == 2) { r.code = 2; break; }
    if (code) r.code = code;
    if (late || n % 15 != 14 || (near > 1 && n < 150)) continue;
    // The world starts where the gyroscope did, so the steadied view can be drawn directly.
    double q[4], sum = 0;
    int count = 0;
    stab_view(s, q);
    double half = acos(fmax(-1, fmin(1, q[0]))), k = half < 1e-9 ? 2 : 2 * half / sin(half);
    Mat view = rodrigues(q[1] * k, q[2] * k, q[3] * k);
    for (int y = 4; y < OH - 4; y += 3) for (int x = 4; x < OW - 4; x += 3) {
      double k = (double)W / OW / 1.2 / want, e = out[y * OW + x] - scene(&view, (x + 0.5 - OW / 2) * k, (y + 0.5 - OH / 2) * k);
      sum += e * e;
      count++;
    }
    double rms = sqrt(sum / count);
    if (rms > r.worst) r.worst = rms;
    sum = 0;
    for (int y = 4; y < OH / 2 - 4; y += 3) for (int x = 4; x < OW / 2 - 4; x += 3) {
      const uint8_t* uv = out + OW * OH + y * OW + 2 * x;
      double e = uv[0] - out[2 * y * OW + 2 * x], o = uv[0] + uv[1] - 255;
      sum += e * e + o * o;
    }
    check(sqrt(sum / (OH / 6 * OW / 6)) < 9, "colours lie where the picture does", sqrt(sum / (OH / 6 * OW / 6)));
  }
  stab_stats(s, &r.st);
  stab_free(s);
  free(in); free(out);
  return r;
}
static void show(const char* name, Run r) {
  printf("%s: code %d, off by %.1f, shake %.2f -> %.2f px, slope %.2f %.2f, corr %.2f %.2f, clock %.0f ms, clamped %d/%d, samples %d\n", name,
         r.code, r.worst, r.st.shake_in, r.st.shake_out, r.st.slope[0], r.st.slope[1], r.st.corr[0], r.st.corr[1],
         r.st.shift_ms, r.st.clamped, r.st.frames, r.st.samples);
}

// Without a recording: the same picture as when nothing turns, from any layout, and a start from there.
static void calm(void) {
  enum { ROW = W + 32 };
  uint8_t *src = malloc(ROW * H * 3 / 2), *plain = malloc(W * H * 3 / 2), *a = malloc(OW * OH * 3 / 2), *b = malloc(OW * OH * 3 / 2);
  double crops[] = {1.2, 1.15, 1.9};
  for (int c = 0; c < 3; c++) {
    memset(src, 0, ROW * H * 3 / 2);
    for (int y = 0; y < H * 3 / 2; y++) for (int x = 0; x < W; x++) {
      int uv = y >= H, k = uv ? x / 2 : x, v = uv && (x & 1);
      int value = (int)(128 + 90 * sin(k * 0.13 + y * 0.05 + 2 * v) * cos(y * 0.11));
      plain[y * W + x] = (uint8_t)value;
      src[y * ROW + (uv ? x ^ 1 : x)] = (uint8_t)value;  // Cr first
    }
    Stab* s = stab_new(W, H, OW, OH, F, BACK, crops[c]);
    int code = stab_frame(s, plain, a, 1000000000, 10000000, 0);
    check(code == 1, "no gyroscope: only enlarged", code);
    stab_calm(s, 1);
    StabPicture p = {src, src + ROW * H, ROW, ROW, 1};
    code = stab_picture(s, &p, b, 1033000000, 10000000, 0);
    check(code == 0, "calm", code);
    int most = 0;
    for (int i = 0; i < OW * OH * 3 / 2; i++) if (abs(a[i] - b[i]) > most) most = abs(a[i] - b[i]);
    check(most <= 4, "calm draws the same picture", most);
    stab_free(s);
  }
  free(src); free(plain); free(a); free(b);
}

// A fast pan at 30 frames a second that starts and stops within a third of one: the view may lag behind, but never
// swings back. One reading that is not a number must not spoil what comes after it.
static void swing(void) {
  uint8_t *in = calloc(1, W * H * 3 / 2), *out = malloc(OW * OH * 3 / 2);
  Stab* s = stab_new(W, H, OW, OH, F, BACK, 1.2);
  const int64_t base = 5000000000000LL;
  double fed = 0, before = 0, back = 0, last = 0;
  for (int n = 0; n < 120; n++) {
    double t = 0.1 + n / 30.0, q[4];
    for (; fed < t + 0.05; fed += 0.005) {
      double up = fmin(1, fmax(0, (fed - 1) / 0.3)), down = fmin(1, fmax(0, (fed - 2.5) / 0.3));
      stab_gyro(s, base + (int64_t)(fed * 1e9), 2.5 * (up - down), 0, 0);
      if (n == 10) stab_gyro(s, base + (int64_t)(fed * 1e9) + 1000000, NAN, 0, 0);
    }
    check(stab_frame(s, in, out, base + (int64_t)(t * 1e9), 0, 0) == 0, "steadied on a fast pan", n);
    stab_view(s, q);
    double angle = 2 * atan2(-q[2], q[0]), step = remainder(angle - before, 2 * M_PI);  // turning about the phone's x is about -y of the picture
    if (n && step < back) back = step;
    before = angle;
    last += n ? step : 0;
  }
  printf("fast pan: turned by %.2f, back by %.4f rad\n", last, -back);
  check(fabs(last - 3.75) < 0.1, "the view arrives where the phone does", last);
  check(back > -0.002, "the view does not swing back", back);
  stab_free(s);

  // An ordinary pan: joined and left before an edge is reached, not from one frame to the next.
  s = stab_new(W, H, OW, OH, F, BACK, 1.2);
  double jump = 0, was = 0;
  fed = before = 0;
  for (int n = 0; n < 120; n++) {
    double t = 0.1 + n / 30.0, q[4];
    for (; fed < t + 0.05; fed += 0.005) {
      double up = fmin(1, fmax(0, (fed - 1) / 0.25)), down = fmin(1, fmax(0, (fed - 1.7) / 0.1));
      stab_gyro(s, base + (int64_t)(fed * 1e9), up - down, 0, 0);
    }
    stab_frame(s, in, out, base + (int64_t)(t * 1e9), 0, 0);
    stab_view(s, q);
    double angle = 2 * atan2(-q[2], q[0]), step = remainder(angle - before, 2 * M_PI);
    if (n > 1) jump = fmax(jump, fabs(step - was));
    was = step;
    before = angle;
  }
  printf("ordinary pan: speed changes by %.4f rad a frame at most\n", jump);
  check(jump < 0.013, "a pan starts and stops smoothly", jump);
  stab_free(s);
  free(in); free(out);
}

// Someone turning, or walking, with a hand's shake, and a gyroscope that is known unevenly far ahead: the most and the usual change of the view's speed, in rad a frame.
static void moving(int64_t ahead, double speed, double stride, double* most, double* usual, int* clamped, double* arrived) {
  uint8_t *in = calloc(1, W * H * 3 / 2), *out = malloc(OW * OH * 3 / 2);
  Stab* s = stab_new(W, H, OW, OH, F, BACK, 1.2);
  stab_ahead(s, ahead ? 200000000 : 0);
  double fed = 0, before = 0, was = 0, sum = 0, all = 0;
  *most = 0;
  for (int n = 0; n < 150; n++) {
    double t = 0.1 + n / 30.0, q[4];
    for (; fed < t + 0.015 + ahead * 1e-9 + 0.03 * (n % 2); fed += 0.005) {
      double up = fmin(1, fmax(0, (fed - 1) / 0.25)), down = fmin(1, fmax(0, (fed - 2.2) / 0.12));
      double w = speed * (up - down) + stride * 2 * M_PI * 0.95 * cos(2 * M_PI * 0.95 * fed) + 0.05 * sin(2 * M_PI * 5.3 * fed);
      stab_gyro(s, 5000000000000LL + (int64_t)(fed * 1e9), w, 0.05 * sin(2 * M_PI * 6.1 * fed), 0);
    }
    check(stab_frame(s, in, out, 5000000000000LL + (int64_t)(t * 1e9), 0, 0) == 0, "steadied while moving", n);
    stab_view(s, q);
    double angle = 2 * atan2(-q[2], q[0]), step = remainder(angle - before, 2 * M_PI);
    if (n > 5) { *most = fmax(*most, fabs(step - was)); sum += (step - was) * (step - was); }
    was = step;
    before = angle;
    if (n) all += step;
  }
  StabStats st;
  stab_stats(s, &st);
  *usual = sqrt(sum / 144);
  *clamped = st.clamped;
  *arrived = all;
  stab_free(s);
  free(in); free(out);
}
// With frames held back the view knows of a turn before it comes.
static void foreseen(void) {
  const struct { int64_t ahead; double speed, stride, share; } how[] = {
      {200000000, 0.5, 0, 0.5}, {200000000, 1.5, 0, 0.4}, {100000000, 1, 0, 0.8}, {100000000, 1.5, 0, 0.7}, {200000000, 0, 0.035, 0.9}};
  for (int i = 0; i < 5; i++) {
    double most[2], usual[2], arrived[2];
    int clamped[2];
    for (int k = 0; k < 2; k++) moving(k ? how[i].ahead : 0, how[i].speed, how[i].stride, &most[k], &usual[k], &clamped[k], &arrived[k]);
    printf("%d ms ahead, turn %.1f rad/s, stride %.3f: speed changes by %.4f -> %.4f at most, %.4f -> %.4f usually, at the edge %d -> %d\n", (int)(how[i].ahead / 1000000), how[i].speed, how[i].stride,
           most[0], most[1], usual[0], usual[1], clamped[0], clamped[1]);
    check(most[1] < how[i].share * most[0], "looking ahead smooths starts, stops and steps", most[1] / most[0]);
    check(clamped[1] == 0, "looking ahead keeps off the edge", clamped[1]);
    check(fabs(arrived[1] - how[i].speed * (1.2 - 0.125 + 0.06)) < 0.1, "the view arrives where the phone does", arrived[1]);
  }
}

// A longer lens that takes over in the middle of a film, and one that does not: no jump, and nothing found where nothing is.
static void lenses(int change) {
  uint8_t *in = malloc(W * H * 3 / 2), *out = malloc(OW * OH * 3 / 2);
  Stab* s = stab_new(W, H, OW, OH, F, BACK, 1.2);
  hand = 0.25;
  film(4);
  double fed = 0, worst = 0, far = 0, was[2] = {0};
  int64_t base = 5000000000000LL;
  for (int n = 0; n < 90; n++) {
    double t = 0.1 + n / 30.0, q[4];
    for (; fed < t + 0.05; fed += 0.005) {
      double w[3];
      rate(fed, w);
      stab_gyro(s, base + (int64_t)((fed + 0) * 1e9), w[0], w[1], w[2]);
    }
    lens = n < 40 ? 2.5 : n < 50 ? 2.5 + (n - 40) * 0.02 : 2.7;  // zooming while the lens changes
    stab_zoom(s, F * lens, 1.2);
    aside[0] = change && n > 45 ? 9 : 0;
    aside[1] = !change ? 0 : n > 46 ? -22 : n > 45 ? -13 : 0;
    shoot(in, t, 0.01);
    check(stab_frame(s, in, out, base + (int64_t)(t * 1e9), 0, 10000000) == 0, "steadied over a change of lenses", n);
    stab_view(s, q);
    if (n > 1) far = fmax(far, hypot(q[1] - was[0], q[2] - was[1]) * 2 * F * 2.5);
    was[0] = q[1]; was[1] = q[2];
    if (n % 5 == 4) {
      double half = acos(fmax(-1, fmin(1, q[0]))), k = half < 1e-9 ? 2 : 2 * half / sin(half), sum = 0;
      Mat view = rodrigues(q[1] * k, q[2] * k, q[3] * k);
      int count = 0;
      for (int y = 4; y < OH - 4; y += 3) for (int x = 4; x < OW - 4; x += 3, count++) {
        double z = (double)W / OW / 1.2, e = out[y * OW + x] - scene(&view, (x + 0.5 - OW / 2) * z, (y + 0.5 - OH / 2) * z);
        sum += e * e;
      }
      worst = fmax(worst, sqrt(sum / count));
    }
  }
  StabStats st;
  stab_stats(s, &st);
  printf("%s: found %d, off by %.1f, view moves %.1f px a frame at most\n", change ? "lens changed" : "one lens", st.lenses, worst, far);
  check(change ? st.lenses >= 1 && st.lenses <= 2 : st.lenses == 0, "changes of lenses found", st.lenses);
  check(worst < 5 && far < 6, "the picture does not jump", worst);
  lens = hand = 1;
  aside[0] = aside[1] = 0;
  stab_free(s);
  free(in); free(out);
}

int main(void) {
  // The phone reports the pose of its back camera as this quaternion (x, y, z, w): the same axes.
  double x = -0.707107, y = 0.707107, pose[9] = {1 - 2 * y * y, 2 * x * y, 0, 2 * x * y, 1 - 2 * x * x, 0, 0, 0, 1 - 2 * (x * x + y * y)};
  for (int i = 0; i < 9; i++) check(fabs(pose[i] - BACK[i]) < 1e-3, "axes match the phone's own", i);

  calm();
  swing();
  foreseen();
  lenses(0);
  lenses(1);
  Run r = run(4, 0, 0, 1, BACK);
  show("shake", r);
  check(r.code == 0, "steadied", r.code);
  check(r.worst < 4, "drawn as the steadied camera sees it", r.worst);
  check(r.st.shake_out < 0.15 * r.st.shake_in, "far less shake", r.st.shake_out / r.st.shake_in);
  check(fabs(r.st.slope[0] - 1) < 0.1 && fabs(r.st.slope[1] - 1) < 0.1, "picture moves as told", r.st.slope[0]);

  r = run(4, 0.02, 0, 1, BACK);
  show("rows one after another", r);
  check(r.worst < 5, "slanted rows straightened", r.worst);

  pan = 0.5;
  r = run(4, 0.02, 0, 1, BACK);
  show("panning", r);
  check(r.worst < 5, "a pan is drawn right, edges included", r.worst);
  check(r.code == 0, "a pan is no reason to stop", r.code);
  check(r.st.shake_out < 0.3 * r.st.shake_in, "a pan is smooth", r.st.shake_out / r.st.shake_in);
  pan = 0;

  zooming = 1;
  hand = 0.4;
  r = run(6, 0.01, 0, 1, BACK);
  show("zooming", r);
  check(r.worst < 6, "the size iOS asked for in every frame", r.worst);
  check(r.code == 0, "zooming is no reason to stop", r.code);
  check(r.st.shake_out < 0.2 * r.st.shake_in, "steady while zooming", r.st.shake_out / r.st.shake_in);
  zooming = 0;

  // Hardly any motion: not enough to judge by, even where the gyroscope contradicts the picture.
  hand = 0.02;
  r = run(8, 0, 0, -1, BACK);
  show("held still", r);
  check(r.code == 0 && r.st.samples == 0, "nothing learnt without motion", r.st.samples);
  hand = 1;

  near = 1.15;
  r = run(8, 0, 0, 1, BACK);
  show("near things", r);
  check(r.worst < 5, "near things held still too", r.worst);
  near = 1;

  r = run(8, 0, 0.008, 1, BACK);
  show("late clock", r);
  check(r.st.shift_ms == 8, "clock offset found", r.st.shift_ms);

  r = run(8, 0, 0, -1, BACK);
  show("wrong direction", r);
  check(r.code == 2, "wrong direction refused", r.code);
  const double swapped[9] = {-1, 0, 0, 0, 1, 0, 0, 0, -1};
  r = run(12, 0, 0, 1, swapped);
  show("wrong axes", r);
  check(r.code == 2, "wrong axes refused", r.code);

  // Without a gyroscope: only enlarged, and as large as a real frame, how long it takes.
  int w = 2880, h = 2160;
  uint8_t *in = calloc(1, w * h * 3 / 2), *out = malloc(1920 * 1440 * 3 / 2);
  Stab* s = stab_new(w, h, 1920, 1440, 1996, BACK, 1.2);
  check(stab_frame(s, in, out, 1000, 0, 0) == 1, "no gyroscope data", 0);
  struct timespec a, b;
  clock_gettime(CLOCK_MONOTONIC, &a);
  for (int i = 0; i < 20; i++) stab_frame(s, in, out, 1000 + i, 0, 0);
  clock_gettime(CLOCK_MONOTONIC, &b);
  printf("2880x2160 to 1920x1440: %.1f ms a frame here\n", ((b.tv_sec - a.tv_sec) * 1e3 + (b.tv_nsec - a.tv_nsec) / 1e6) / 20);
  stab_calm(s, 1);
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &a);
  for (int i = 0; i < 20; i++) stab_frame(s, in, out, 1000 + i, 0, 0);
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &b);
  stab_calm(s, 0);
  printf("the same, only enlarged: %.1f ms of one core\n", ((b.tv_sec - a.tv_sec) * 1e3 + (b.tv_nsec - a.tv_nsec) / 1e6) / 20);
  // The camera's own layout, with wider rows and Cr first, gives the very same picture.
  {
    int yr = w + 64, cr = w + 128, size = 1920 * 1440 * 3 / 2;
    uint8_t *y = malloc((size_t)yr * h), *uv = malloc((size_t)cr * h / 2), *other = malloc(size);
    unsigned seed = 7;
    for (int i = 0; i < w * h * 3 / 2; i++) in[i] = (uint8_t)((seed = seed * 1103515245 + 12345) >> 16);
    for (int j = 0; j < h; j++) memcpy(y + (size_t)j * yr, in + (size_t)j * w, w);
    for (int j = 0; j < h / 2; j++) for (int i = 0; i < w; i++) uv[(size_t)j * cr + i] = in[(size_t)(h + j) * w + (i ^ 1)];
    StabPicture p = {y, uv, yr, cr, 1};
    stab_zoom(s, 1996 * 1.6, 1.5);
    stab_frame(s, in, out, 5000, 0, 0);
    stab_picture(s, &p, other, 5000, 0, 0);
    check(!memcmp(out, other, size), "rows apart, Cr first", 0);
    free(y); free(uv); free(other);
  }
  stab_free(s);
  free(in); free(out); free(path);
  puts(fails ? "stabilizetest: FAILED" : "stabilizetest: all passed");
  return fails != 0;
}
