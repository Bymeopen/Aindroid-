// SPDX-License-Identifier: GPL-3.0-or-later
//
// Video stabilization from the phone's gyroscope. The gyroscope gives the camera's orientation at
// every moment; a second, imaginary camera follows it smoothly, and each frame is redrawn as that
// one would have seen it. Rows are exposed one after another, so each row has its own orientation.
// Only turning is corrected: a gyroscope does not feel the phone being moved sideways.
//
// The gyroscope's motion is compared with the picture's all along. That finds a constant offset
// between the two clocks, and notices axes that do not belong together, which would double the shake.
#define _GNU_SOURCE
#include "stabilize.h"
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

enum { RING = 1024, NODES = 17, SEG = 32, REACH = 96, SHIFTS = 9, THREADS = 4, BAND = 48 };
#define SHIFT_STEP 4000000LL  // ns between the clock offsets tried, -16 to 16 ms

typedef struct { double w, x, y, z; } Quat;
typedef struct { int64_t t; double v[3]; Quat q; } Sample;
typedef struct { double n, pp, mm, pm; } Fit;

struct Stab {
  int w, h, ow, oh, count, head;  // source and output size
  double f, crop, axes[9];
  Sample ring[RING];
  Quat view;
  double rate[3];  // of the imaginary camera
  double pace[3];  // of the phone, without its shake
  double push[3];  // the acceleration in use while looking ahead
  int64_t ahead;   // how much later the gyroscope is known than a frame is drawn
  int64_t last;    // middle of the previous frame, 0 before the first
  int64_t shift;
  // A camera of several lenses changes them while it zooms, and each looks a little elsewhere: the picture jumps, and no
  // gyroscope feels it. `mount` is how the lens in use points against the phone, found from the picture.
  Quat mount;
  double usual, seen_f;  // how far off the gyroscope a picture is anyway, that of `small[old]`
  uint8_t* small[2];           // the last two pictures, every `less`th pixel
  int less, sw, sh, small_ok, row, watch;  // row: frames in a row that jumped; watch: frames for which one may
  Fit fit[SHIFTS][2], recent[2];
  double gain[2];  // how far the picture moves for what the gyroscope tells
  float *cols, *rows, *old_cols, *old_rows;
  double was_in[2], was_out[2], sum_in, sum_out;
  int calm;
  int firm;  // how much more the drawn picture is sharpened, in 256ths; below 0 it is not at all
  int runs, off, zoomed;  // zoomed: the picture's size changed since the previous frame
  StabStats st;
  // Threads that draw, kept from frame to frame: new ones every time start on slow cores, and the phone cannot be told of them.
  pthread_t threads[THREADS];
  int running, tid[THREADS], started, busy, quit;
  void* job;  // Job*, while there are bands to take
  pthread_mutex_t lock;
  pthread_cond_t wake, idle;
};
static void* worker(void* arg);

static Quat mul(Quat a, Quat b) {
  Quat r = {a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z, a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x, a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w};
  return r;
}
static Quat inv(Quat a) { a.x = -a.x; a.y = -a.y; a.z = -a.z; return a; }
static Quat unit(Quat a) {
  double n = 1 / sqrt(a.w * a.w + a.x * a.x + a.y * a.y + a.z * a.z);
  a.w *= n; a.x *= n; a.y *= n; a.z *= n;
  return a;
}
static Quat turn(const double v[3], double k) {
  double a = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]) * k;
  double c = fabs(a) < 1e-9 ? k / 2 : sin(a / 2) / (a / k);
  Quat r = {cos(a / 2), v[0] * c, v[1] * c, v[2] * c};
  return r;
}
static void angles(Quat q, double v[3]) {
  if (q.w < 0) { q.w = -q.w; q.x = -q.x; q.y = -q.y; q.z = -q.z; }
  double n = sqrt(q.x * q.x + q.y * q.y + q.z * q.z);
  double k = n < 1e-9 ? 2 : 2 * atan2(n, q.w) / n;
  v[0] = q.x * k; v[1] = q.y * k; v[2] = q.z * k;
}
static void matrix(Quat q, double m[9]) {
  m[0] = 1 - 2 * (q.y * q.y + q.z * q.z); m[1] = 2 * (q.x * q.y - q.w * q.z); m[2] = 2 * (q.x * q.z + q.w * q.y);
  m[3] = 2 * (q.x * q.y + q.w * q.z); m[4] = 1 - 2 * (q.x * q.x + q.z * q.z); m[5] = 2 * (q.y * q.z - q.w * q.x);
  m[6] = 2 * (q.x * q.z - q.w * q.y); m[7] = 2 * (q.y * q.z + q.w * q.x); m[8] = 1 - 2 * (q.x * q.x + q.y * q.y);
}

Stab* stab_new(int w, int h, int ow, int oh, double focal, const double axes[9], double crop) {
  if (w < 4 * REACH || h < 4 * REACH || ow < 2 * SEG || oh < 2 * SEG || ((w | h | ow | oh) & 1) || w > 16384 || h > 16384 ||
      !(focal > 0) || !(crop > 1)) return NULL;
  Stab* s = calloc(1, sizeof *s);
  if (!s) return NULL;
  s->mount.w = 1;
  s->less = w / 320 > 1 ? w / 320 : 1; s->sw = w / s->less; s->sh = h / s->less;
  s->small[0] = malloc(2 * (size_t)s->sw * s->sh);
  if (!s->small[0]) { free(s); return NULL; }
  s->small[1] = s->small[0] + (size_t)s->sw * s->sh;
  s->w = w; s->h = h; s->gain[0] = s->gain[1] = 1; s->ow = ow; s->oh = oh; s->f = focal; s->crop = crop;
  memcpy(s->axes, axes, sizeof s->axes);
  s->cols = calloc(2 * (size_t)(w + h), sizeof(float));
  if (!s->cols) { free(s->small[0]); free(s); return NULL; }
  pthread_mutex_init(&s->lock, NULL);
  pthread_cond_init(&s->wake, NULL);
  pthread_cond_init(&s->idle, NULL);
  while (s->running < THREADS - 1 && !pthread_create(&s->threads[s->running], NULL, worker, s)) s->running++;
  s->rows = s->cols + w; s->old_cols = s->rows + h; s->old_rows = s->old_cols + w;
  return s;
}
void stab_free(Stab* s) {
  if (!s) return;
  pthread_mutex_lock(&s->lock);
  s->quit = 1;
  pthread_cond_broadcast(&s->wake);
  pthread_mutex_unlock(&s->lock);
  for (int i = 0; i < s->running; i++) pthread_join(s->threads[i], NULL);
  pthread_mutex_destroy(&s->lock);
  pthread_cond_destroy(&s->wake);
  pthread_cond_destroy(&s->idle);
  free(s->cols < s->old_cols ? s->cols : s->old_cols);
  free(s->small[0] < s->small[1] ? s->small[0] : s->small[1]);
  free(s);
}

void stab_zoom(Stab* s, double focal, double crop) {
  if (!(focal > 0) || !(crop > 1) || !isfinite(focal) || !isfinite(crop)) return;
  if (fabs(focal / s->f - 1) > 0.001) s->zoomed = 1;
  s->f = focal;
  s->crop = crop;
}

static const Sample* at(const Stab* s, int back) { return &s->ring[(s->head - 1 - back + RING) % RING]; }

void stab_gyro(Stab* s, int64_t t, double x, double y, double z) {
  if (!isfinite(x) || !isfinite(y) || !isfinite(z)) return;  // every orientation after it would be none
  Sample n = {t, {0}, {1, 0, 0, 0}};
  for (int i = 0; i < 3; i++) n.v[i] = s->axes[3 * i] * x + s->axes[3 * i + 1] * y + s->axes[3 * i + 2] * z;
  if (s->count) {
    const Sample* p = at(s, 0);
    if (t <= p->t) return;
    if (t - p->t > 200000000) { s->count = 0; s->last = 0; }  // a gap: what came between is unknown
    else {
      double mid[3];
      for (int i = 0; i < 3; i++) mid[i] = (p->v[i] + n.v[i]) / 2;
      n.q = unit(mul(p->q, turn(mid, (t - p->t) * 1e-9)));
    }
  }
  s->ring[s->head] = n;
  s->head = (s->head + 1) % RING;
  if (s->count < RING) s->count++;
}

// The camera's orientation at t; past the newest sample the turn goes on, for 60 ms at most.
static int orientation(const Stab* s, int64_t t, Quat* q) {
  if (!s->count || t < at(s, s->count - 1)->t || t > at(s, 0)->t + 60000000) return 0;
  int lo = 0, hi = s->count - 1;  // the newest sample not after t
  while (lo < hi) {
    int mid = (lo + hi) / 2;
    if (at(s, mid)->t <= t) hi = mid; else lo = mid + 1;
  }
  const Sample* a = at(s, lo);
  double v[3] = {a->v[0], a->v[1], a->v[2]}, dt = (t - a->t) * 1e-9;
  if (lo > 0) {
    const Sample* b = at(s, lo - 1);
    double k = (double)(t - a->t) / (double)(b->t - a->t) / 2;
    for (int i = 0; i < 3; i++) v[i] += (b->v[i] - a->v[i]) * k;
  }
  *q = mul(mul(a->q, turn(v, dt)), s->mount);
  return 1;
}

// Where the middle of a picture taken at orientation a lies in one taken at b.
static void moved(const Stab* s, Quat a, Quat b, double out[2]) {
  double m[9];
  matrix(mul(inv(b), a), m);
  out[0] = s->f * m[2] / m[8];
  out[1] = s->f * m[5] / m[8];
}

// Source position, from the middle, of a point of the output (in source pixels, from the middle) for the orientation change m.
static void place(const Stab* s, const double m[9], double x, double y, double* sx, double* sy) {
  double fx = s->f * s->gain[0], fy = s->f * s->gain[1], X = x / s->crop / fx, Y = y / s->crop / fy;
  double z = m[6] * X + m[7] * Y + m[8];
  *sx = fx * (m[0] * X + m[1] * Y + m[2]) / z;
  *sy = fy * (m[3] * X + m[4] * Y + m[5]) / z;
}

static int fits(const Stab* s, Quat view, const Quat edge[3]) {
  double hw = s->w / 2.0, hh = s->h / 2.0;
  for (int r = 0; r < 3; r++) {
    double m[9], sx, sy;
    matrix(mul(inv(edge[r]), view), m);
    for (int c = -1; c <= 1; c++) {
      place(s, m, c * hw, (r - 1) * hh, &sx, &sy);
      if (fabs(sx) > hw - 2 || fabs(sy) > hh - 2) return 0;
    }
  }
  return 1;
}

// Moves the imaginary camera to the middle of this frame, never so far that an edge would show.
static void spring(Stab* s, Quat now, const double turning[3], double dt) {
  double d[3], limit = atan(s->w / 2.0 * (1 - 1 / s->crop) / s->f), size = 0;
  s->view = unit(mul(s->view, turn(s->rate, dt)));
  angles(mul(inv(s->view), now), d);
  double soon = 0;
  for (int i = 0; i < 3; i++) {
    s->pace[i] += (1 - exp(-dt / 0.03)) * (turning[i] - s->pace[i]);
    double a = d[i] + 0.16 * (s->pace[i] - s->rate[i]);
    size += d[i] * d[i];
    soon += a * a;
  }
  size = fmin(1, sqrt(size) / limit);
  soon = fmin(1, sqrt(soon) / limit);
  // A pan has to be joined before the edge: at the edge the picture would jump to the phone's speed in one frame. And one
  // that stopped has to be left again, or the picture glides on, across all the room there is, into the other edge. Both
  // show in where the two will be in a moment, at the speeds they have; a hand's shake and most steps stay below that.
  // What is joined is the whole speed, the spring's own step with it, or the picture would swing back after a stop.
  double join = 1 - exp(-dt * 45 * pow(soon, 8));
  // A damped spring, slow while there is room and stiffer only near the edge: the steps of someone walking (1 to 2 a
  // second) stay well within it, and a stiffer one would follow them.
  double k = 2 * M_PI * (0.15 + 2.0 * pow(size, 6)) * dt;
  if (k > 0.7) k = 0.7;
  double step[3];
  for (int i = 0; i < 3; i++) {
    step[i] = fmin(1, 1.4 * k) * d[i];
    s->rate[i] += k * k * d[i] / dt + join * (s->pace[i] - step[i] / dt - s->rate[i]);
  }
  s->view = unit(mul(s->view, turn(step, 1)));
}
static const double ROOM = 0.9;
enum { LOOKS = 24 };  // points looked at ahead
// Moves the imaginary camera by dt to time t, knowing where the phone will be until t + reach: with the smallest steady
// acceleration that keeps every point of that way within the room there is, and otherwise slowly back to the middle.
static void foresee(Stab* s, int64_t t, double reach, double dt) {
  // How far a turn may go until the picture's own edge shows. Less than all of it, for a roll takes from both.
  double X = s->w / 2.0 / s->f / s->gain[0], Y = s->h / 2.0 / s->f / s->gain[1];
  double room[3] = {ROOM * (atan(Y) - atan(Y / s->crop)), ROOM * (atan(X) - atan(X / s->crop)), 0.15 * (1 - 1 / s->crop)};
  double lo[3], hi[3], here[3], there[3] = {0};
  Quat q, back = inv(s->view);
  if (!orientation(s, t, &q)) return;
  angles(mul(back, q), here);
  for (int i = 0; i < 3; i++) { lo[i] = -1e9; hi[i] = 1e9; }
  for (int n = 1; n <= LOOKS; n++) {
    double h = reach * n / LOOKS, half = h * h / 2;
    if (!orientation(s, t + (int64_t)(h * 1e9), &q)) return;
    angles(mul(back, q), there);
    for (int i = 0; i < 3; i++) {
      double d = there[i] - s->rate[i] * h;
      lo[i] = fmax(lo[i], (d - room[i]) / half);
      hi[i] = fmin(hi[i], (d + room[i]) / half);
    }
  }
  const double w = 2 * M_PI * 0.15;
  for (int i = 0; i < 3; i++) {
    double a = w * w * here[i] + 1.4 * w * ((there[i] - here[i]) / reach - s->rate[i]);
    a = lo[i] > hi[i] ? (lo[i] + hi[i]) / 2 : fmin(hi[i], fmax(lo[i], a));
    s->push[i] += (1 - exp(-dt / 0.015)) * (a - s->push[i]);
    s->rate[i] += s->push[i] * dt;
  }
  s->view = unit(mul(s->view, turn(s->rate, dt)));
}

// How far ahead of t the gyroscope is known, in seconds, or 0 when not far enough to go by.
static double reach(const Stab* s, int64_t t) {
  if (!s->ahead || !s->count) return 0;
  int64_t known = at(s, 0)->t - t;
  if (known > s->ahead) known = s->ahead;
  return known < 60000000 ? 0 : known * 1e-9;
}

static void follow(Stab* s, Quat old, Quat now, const Quat edge[3], double dt, int64_t t) {
  double d[3], known = reach(s, t);
  Quat before = s->view;
  // Step by step along the way the phone went: near the edge, where the spring is stiff, one step as long as a frame at
  // 30 a second overshoots, and the picture swings back and forth when a fast pan starts or stops.
  int steps = (int)ceil(dt / 0.02);
  angles(mul(inv(old), now), d);
  double turning[3] = {d[0] / dt, d[1] / dt, d[2] / dt};
  s->st.ahead_ms += (known * 1e3 - s->st.ahead_ms) * 0.1;
  if (known > 0) {
    int n = (int)ceil(dt / 0.0085);
    for (int i = 1; i <= n; i++) foresee(s, t - (int64_t)(dt * 1e9 * (n - i + 1) / n), known, dt / n);
  } else for (int i = 1; i <= steps; i++) spring(s, i == steps ? now : mul(old, turn(d, (double)i / steps)), turning, dt / steps);
  if (fits(s, s->view, edge)) return;
  s->st.clamped++;
  angles(mul(inv(now), s->view), d);
  double lo = 0, hi = 1;
  for (int i = 0; i < 12; i++) {
    double mid = (lo + hi) / 2;
    if (fits(s, mul(now, turn(d, mid)), edge)) lo = mid; else hi = mid;
  }
  s->view = unit(mul(now, turn(d, lo)));
  angles(mul(inv(before), s->view), d);
  for (int i = 0; i < 3; i++) s->rate[i] += 0.2 * (d[i] / dt - s->rate[i]);
}

typedef struct {
  const Stab* s;
  const StabPicture* src;
  uint8_t* dst;
  double (*nodes)[9];
  atomic_int next;  // band of rows that no thread has taken yet: the phone's cores are not equally fast
} Job;

// Between four neighbours, by 256ths.
static inline uint8_t blend(int p00, int p01, int p10, int p11, int fx, int fy) {
  int a = (p00 << 8) + fx * (p01 - p00), b = (p10 << 8) + fx * (p11 - p10);
  return (uint8_t)(((a << 8) + fy * (b - a) + 32768) >> 16);
}

#ifdef __ARM_NEON
// blend() for eight bytes at a time, to the same result: brightness, or four pairs of colours (n 2; `swap`: Cr lies first). Those
// that do not all come from sixteen bytes of the same two rows go one by one.
static int eights(const uint8_t* src, int row, uint8_t* out, int x, int to, int32_t* X, int32_t* Y, int32_t dx, int32_t dy, int n, int swap, int pw) {
  const int each = 8 / n;
  if (dx < 0) return x;
  static const int32_t STEPS[2][8] = {{0, 1, 2, 3, 4, 5, 6, 7}, {0, 0, 1, 1, 2, 2, 3, 3}};
  const int32x4_t s0 = vmulq_n_s32(vld1q_s32(STEPS[n - 1]), dx), s1 = vmulq_n_s32(vld1q_s32(STEPS[n - 1] + 4), dx);
  const int32x4_t t0 = vmulq_n_s32(vld1q_s32(STEPS[n - 1]), dy), t1 = vmulq_n_s32(vld1q_s32(STEPS[n - 1] + 4), dy);
  const uint8x8_t kind = n == 1 ? vdup_n_u8(0) : vreinterpret_u8_u16(vdup_n_u16(swap ? 0x0001 : 0x0100)), next = vdup_n_u8((uint8_t)n);
  for (; x + each <= to; x += each, *X += each * dx, *Y += each * dy) {
    int first = *X >> 16, last = (*X + (each - 1) * dx) >> 16, y = *Y >> 16;
    if ((*Y + (each - 1) * dy) >> 16 != y || (last - first + 2) * n > 16 || first * n + 16 >= pw * n) {
      // One by one, as the caller does it.
      int32_t px = *X, py = *Y;
      for (int k = 0; k < each; k++, px += dx, py += dy) {
        const uint8_t *p = src + (size_t)(py >> 16) * row + (px >> 16) * n, *q = p + row;
        for (int c = 0; c < n; c++) {
          int b = c ^ swap;
          out[n * (x + k) + c] = blend(p[b], p[b + n], q[b], q[b + n], px >> 8 & 255, py >> 8 & 255);
        }
      }
      continue;
    }
    const uint8_t* p = src + (size_t)y * row + first * n;
    uint8x16_t up = vld1q_u8(p), down = vld1q_u8(p + row);
    int32x4_t base = vdupq_n_s32(*X), high = vdupq_n_s32(*Y);
    int32x4_t xa = vaddq_s32(base, s0), xb = vaddq_s32(base, s1), ya = vaddq_s32(high, t0), yb = vaddq_s32(high, t1);
    uint8x8_t fx = vmovn_u16(vcombine_u16(vreinterpret_u16_s16(vshrn_n_s32(xa, 8)), vreinterpret_u16_s16(vshrn_n_s32(xb, 8))));
    uint16x8_t fy = vandq_u16(vcombine_u16(vreinterpret_u16_s16(vshrn_n_s32(ya, 8)), vreinterpret_u16_s16(vshrn_n_s32(yb, 8))), vdupq_n_u16(255));
    int32x4_t from = vdupq_n_s32(first);
    uint8x8_t at = vmovn_u16(vcombine_u16(vreinterpret_u16_s16(vmovn_s32(vsubq_s32(vshrq_n_s32(xa, 16), from))),
                                          vreinterpret_u16_s16(vmovn_s32(vsubq_s32(vshrq_n_s32(xb, 16), from)))));
    at = vadd_u8(vmul_u8(at, next), kind);
    uint8x8_t a = vqtbl1_u8(up, at), b = vqtbl1_u8(up, vadd_u8(at, next)), c = vqtbl1_u8(down, at), d = vqtbl1_u8(down, vadd_u8(at, next));
    uint16x8_t top = vmlsl_u8(vmlal_u8(vshll_n_u8(a, 8), b, fx), a, fx), low = vmlsl_u8(vmlal_u8(vshll_n_u8(c, 8), d, fx), c, fx);
    uint32x4_t l = vshll_n_u16(vget_low_u16(top), 8), h = vshll_n_u16(vget_high_u16(top), 8);
    l = vmlsl_u16(vmlal_u16(l, vget_low_u16(low), vget_low_u16(fy)), vget_low_u16(top), vget_low_u16(fy));
    h = vmlsl_u16(vmlal_u16(h, vget_high_u16(low), vget_high_u16(fy)), vget_high_u16(top), vget_high_u16(fy));
    vst1_u8(out + n * x, vmovn_u16(vcombine_u16(vrshrn_n_u32(l, 16), vrshrn_n_u32(h, 16))));
  }
  return x;
}
#endif

// A pixel drawn between four others is softer than they are, the more so the less the picture is made smaller: some of what
// sets it off from its neighbours is given back, in 256ths, but not what is as small as noise.
static void crisp(const uint8_t* restrict up, const uint8_t* restrict p, const uint8_t* restrict down, uint8_t* restrict out, int w, int amount) {
  out[0] = p[0];
  out[w - 1] = p[w - 1];
  for (int x = 1; x < w - 1; x++) {
    int16_t d = (int16_t)(4 * p[x] - up[x] - down[x] - p[x - 1] - p[x + 1]);
    int16_t size = (int16_t)((d < 0 ? -d : d) - 8);
    size = size < 0 ? 0 : size > 96 ? 96 : size;
    size = (int16_t)(size * amount >> 8);
    int16_t v = (int16_t)(p[x] + (d < 0 ? -size : size));
    out[x] = (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v);
  }
}

static void* warp_band(void* arg) {
  Job* j = arg;
  const Stab* s = j->s;
  const uint8_t *src = j->src->y, *suv = j->src->uv;
  const int row = j->src->y_row, uvrow = j->src->uv_row, u = j->src->cr_first, v = 1 - u;
  uint8_t* dst = j->dst;
  double (*nodes)[9] = j->nodes;
  int w = s->w, h = s->h;
  int ow = s->ow, oh = s->oh;
  // Source pixels to one drawn: from 1.4 on nothing is lost.
  double coarse = (double)w / ow / s->crop;
  int amount = coarse >= 1.4 ? 0 : coarse <= 1 ? 64 : (int)(160 * (1.4 - coarse));
  amount = s->firm < 0 ? 0 : amount + s->firm > 192 ? 192 : amount + s->firm;
  uint8_t* soft = amount ? malloc((size_t)(BAND + 2) * ow) : NULL;  // a band with the rows around it
  int bands = (oh + BAND - 1) / BAND;  // of the brightness, then as many of the colours
  for (int band; (band = atomic_fetch_add(&j->next, 1)) < 2 * bands;) {
    int uv = band >= bands, top = (uv ? band - bands : band) * BAND;
    int step = uv ? 2 : 1, pw = w / step, ph = h / step;
    int qw = ow / step, qh = oh / step, segs = (qw + SEG - 1) / SEG;
    double kx = (double)w / ow, ky = (double)h / oh;
    int bottom = top + BAND < qh ? top + BAND : qh, firm = soft && !uv;
    for (int y = top - (firm && top > 0); y < bottom + (firm && bottom < qh); y++) {
      uint8_t* out = firm ? soft + (size_t)(y - top + 1) * ow : dst + (uv ? (size_t)ow * oh : 0) + (size_t)y * ow;
      double oy = ((y + 0.5) * step - oh / 2.0) * ky, sx, sy, m[9];
      // The row's own time: that of the source row it comes from.
      place(s, nodes[NODES / 2], 0, oy, &sx, &sy);
      double n = (sy / h + 0.5) * (NODES - 1);
      n = n < 0 ? 0 : n > NODES - 1.001 ? NODES - 1.001 : n;
      int i = (int)n;
      for (int e = 0; e < 9; e++) m[e] = nodes[i][e] + (nodes[i + 1][e] - nodes[i][e]) * (n - i);
      int32_t x0 = 0, y0 = 0;
      for (int g = 0; g <= segs; g++) {
        place(s, m, ((g * SEG + 0.5) * step - ow / 2.0) * kx, oy, &sx, &sy);
        double px = (sx + w / 2.0) / step - 0.5, py = (sy + h / 2.0) / step - 0.5;
        px = px < 0 ? 0 : px > pw - 1.01 ? pw - 1.01 : px;
        py = py < 0 ? 0 : py > ph - 1.01 ? ph - 1.01 : py;
        int32_t x1 = (int32_t)(px * 65536), y1 = (int32_t)(py * 65536);
        if (g) {
          int32_t dx = (x1 - x0) / SEG, dy = (y1 - y0) / SEG, X = x0, Y = y0;
          int from = (g - 1) * SEG, to = g * SEG < qw ? g * SEG : qw;
          int x = from;
#ifdef __ARM_NEON
          x = eights(uv ? suv : src, uv ? uvrow : row, out, x, to, &X, &Y, dx, dy, uv ? 2 : 1, uv ? u : 0, pw);
#endif
          for (; x < to; x++, X += dx, Y += dy) {
            int fx = X >> 8 & 255, fy = Y >> 8 & 255;
            if (!uv) {
              const uint8_t* p = src + (size_t)(Y >> 16) * row + (X >> 16);
              out[x] = blend(p[0], p[1], p[row], p[row + 1], fx, fy);
            } else {
              const uint8_t *p = suv + (size_t)(Y >> 16) * uvrow + 2 * (X >> 16), *q = p + uvrow;
              out[2 * x] = blend(p[u], p[u + 2], q[u], q[u + 2], fx, fy);
              out[2 * x + 1] = blend(p[v], p[v + 2], q[v], q[v + 2], fx, fy);
            }
          }
        }
        x0 = x1; y0 = y1;
      }
    }
    for (int y = top; firm && y < bottom; y++) {
      const uint8_t* p = soft + (size_t)(y - top + 1) * ow;
      crisp(y ? p - ow : p, p, y < qh - 1 ? p + ow : p, dst + (size_t)y * ow, ow, amount);
    }
  }
  free(soft);
  return NULL;
}

// Where the pixels of an enlarged row come from: byte `at` and the next of its kind, and how much of that one, in 128ths. The same
// for every row; `last`: how many of them, by eights, can be read sixteen bytes at a time.
typedef struct { int32_t* at; uint8_t *part, *near; int n, w, last; } Row;

static int row_plan(Row* r, int width, int w, double from, double step, int n, int swap) {
  r->n = n;
  r->w = w * n;
  r->last = 0;
  r->at = malloc(sizeof(int32_t) * r->w);
  r->part = malloc(r->w);
  r->near = malloc(r->w);
  if (!r->at || !r->part || !r->near) return 0;
  for (int x = 0; x < w; x++) {
    double p = from + x * step;
    p = p < 0 ? 0 : p > width - 1.01 ? width - 1.01 : p;
    for (int c = 0; c < n; c++) {
      r->at[n * x + c] = (int)p * n + (c ^ swap);
      r->part[n * x + c] = (uint8_t)((p - (int)p) * 128);
    }
  }
  for (int x = 0; x + 8 <= r->w; x += 8) {
    int first = r->at[x] & ~(n - 1), most = 0;
    for (int k = 0; k < 8; k++) {
      int d = r->at[x + k] - first;
      r->near[x + k] = (uint8_t)d;
      if (d + n > most) most = d + n;
    }
    if (most > 15 || first + 16 > width * n) break;
    r->last = x + 8;
  }
  return 1;
}

static void row_free(Row* r) { free(r->at); free(r->part); free(r->near); }

static void across(const Row* r, const uint8_t* restrict p, uint16_t* restrict out) {
  int x = 0, n = r->n;
#ifdef __ARM_NEON
  const uint8x8_t next = vdup_n_u8((uint8_t)n), all = vdup_n_u8(128);
  for (; x < r->last; x += 8) {
    uint8x16_t from = vld1q_u8(p + (r->at[x] & ~(n - 1)));
    uint8x8_t a = vld1_u8(r->near + x), f = vld1_u8(r->part + x);
    vst1q_u16(out + x, vmlal_u8(vmull_u8(vqtbl1_u8(from, a), vsub_u8(all, f)), vqtbl1_u8(from, vadd_u8(a, next)), f));
  }
#endif
  for (; x < r->w; x++) {
    const uint8_t* q = p + r->at[x];
    out[x] = (uint16_t)(q[0] * (128 - r->part[x]) + q[n] * r->part[x]);
  }
}

static void between(const uint16_t* restrict a, const uint16_t* restrict b, uint8_t* restrict out, int w, int f) {
  for (int x = 0; x < w; x++) out[x] = (uint8_t)(((uint32_t)a[x] * (uint32_t)(256 - f) + (uint32_t)b[x] * (uint32_t)f + 16384) >> 15);
}

// The middle of the picture, as warp() draws it when nothing turned.
static int enlarge(const Stab* s, const StabPicture* src, uint8_t* dst) {
  int ow = s->ow, oh = s->oh;
  double coarse = (double)s->w / ow / s->crop;
  int amount = coarse >= 1.4 ? 0 : coarse <= 1 ? 64 : (int)(160 * (1.4 - coarse));
  uint16_t* lines = malloc(sizeof(uint16_t) * 2 * ow);
  uint8_t* soft = malloc((size_t)3 * ow);
  int done = lines && soft;
  for (int uv = 0; uv < 2 && done; uv++) {
    int n = uv ? 2 : 1, pw = s->w / n, ph = s->h / n, qw = ow / n, qh = oh / n, row = uv ? src->uv_row : src->y_row;
    const uint8_t* from = uv ? src->uv : src->y;
    uint8_t* to = dst + (uv ? (size_t)ow * oh : 0);
    double sx = (double)s->w / ow / s->crop, sy = (double)s->h / oh / s->crop;
    double x0 = ((0.5 * n - ow / 2.0) * sx + s->w / 2.0) / n - 0.5;
    int have[2] = {-1, -1};
    Row plan;
    done = row_plan(&plan, pw, qw, x0, sx, n, uv && src->cr_first);
    for (int y = 0; y < qh && done; y++) {
      double at = (((y + 0.5) * n - oh / 2.0) * sy + s->h / 2.0) / n - 0.5;
      at = at < 0 ? 0 : at > ph - 1.01 ? ph - 1.01 : at;
      int i = (int)at;
      for (int k = i; k <= i + 1; k++) if (have[k & 1] != k) {
        across(&plan, from + (size_t)k * row, lines + (size_t)(k & 1) * ow);
        have[k & 1] = k;
      }
      uint8_t* out = uv || !amount ? to + (size_t)y * ow : soft + (size_t)(y % 3) * ow;
      between(lines + (size_t)(i & 1) * ow, lines + (size_t)(~i & 1) * ow, out, ow, (int)((at - i) * 256));
      if (uv || !amount) continue;
      // The row before now has both its neighbours.
      if (y) crisp(soft + (size_t)((y > 1 ? y - 2 : 0) % 3) * ow, soft + (size_t)((y - 1) % 3) * ow, out, to + (size_t)(y - 1) * ow, ow, amount);
      if (y == qh - 1) crisp(soft + (size_t)((y - 1) % 3) * ow, out, out, to + (size_t)y * ow, ow, amount);
    }
    row_free(&plan);
  }
  free(lines);
  free(soft);
  return done;
}

void stab_calm(Stab* s, int calm) { s->calm = calm; }
void stab_firm(Stab* s, int amount) { s->firm = amount < 0 ? -1 : amount > 192 ? 192 : amount; }
void stab_ahead(Stab* s, int64_t ns) { s->ahead = ns > 0 ? ns : 0; }

static void* worker(void* arg) {
  Stab* s = arg;
  pthread_mutex_lock(&s->lock);
  s->tid[s->started++] = (int)syscall(SYS_gettid);
  pthread_cond_broadcast(&s->idle);
  void* did = NULL;
  int64_t frame = -1;
  while (!s->quit) {
    if (!s->job || (s->job == did && frame == s->st.frames)) { pthread_cond_wait(&s->wake, &s->lock); continue; }
    did = s->job;
    frame = s->st.frames;
    s->busy++;
    pthread_mutex_unlock(&s->lock);
    warp_band(did);
    pthread_mutex_lock(&s->lock);
    if (!--s->busy) pthread_cond_broadcast(&s->idle);
  }
  pthread_mutex_unlock(&s->lock);
  return NULL;
}

int stab_threads(Stab* s, int* tids, int most) {
  pthread_mutex_lock(&s->lock);
  while (s->started < s->running) pthread_cond_wait(&s->idle, &s->lock);
  int n = s->running < most ? s->running : most;
  memcpy(tids, s->tid, n * sizeof *tids);
  pthread_mutex_unlock(&s->lock);
  return n;
}

static void warp(Stab* s, const StabPicture* src, uint8_t* dst, double nodes[NODES][9]) {
  Job job = {.s = s, .src = src, .dst = dst, .nodes = nodes};
  pthread_mutex_lock(&s->lock);
  s->job = &job;
  pthread_cond_broadcast(&s->wake);
  pthread_mutex_unlock(&s->lock);
  warp_band(&job);
  pthread_mutex_lock(&s->lock);
  s->job = NULL;  // who has not begun has nothing left to do
  while (s->busy) pthread_cond_wait(&s->idle, &s->lock);
  pthread_mutex_unlock(&s->lock);
}

// Brightness across and down the picture's middle half, as slopes: enough to see it shift.
static void profiles(Stab* s, const uint8_t* src, int row) {
  int w = s->w, h = s->h;
  float* t = s->cols; s->cols = s->old_cols; s->old_cols = t;
  t = s->rows; s->rows = s->old_rows; s->old_rows = t;
  memset(s->cols, 0, sizeof(float) * w);
  for (int y = h / 4; y < h * 3 / 4; y += 8) {
    const uint8_t* p = src + (size_t)y * row;
    for (int x = 0; x < w; x++) s->cols[x] += p[x];
  }
  for (int y = 0; y < h; y++) {
    const uint8_t* p = src + (size_t)y * row;
    int sum = 0;
    for (int x = w / 4; x < w * 3 / 4; x += 8) sum += p[x];
    s->rows[y] = (float)sum;
  }
  for (int x = 0; x + 4 < w; x++) s->cols[x] = s->cols[x + 4] - s->cols[x];
  for (int y = 0; y + 4 < h; y++) s->rows[y] = s->rows[y + 4] - s->rows[y];
}

// By how much `now` is shifted from `old`, or no answer when nothing stands out.
static int shifted(const float* old, const float* now, int n, double* out) {
  double cost[2 * REACH + 1], sum = 0;
  int best = 0;
  for (int d = -REACH; d <= REACH; d++) {
    float c = 0;
    for (int i = REACH; i < n - REACH - 4; i++) {
      float e = now[i + d] - old[i];
      c += e * e;
    }
    cost[d + REACH] = c;
    sum += c;
    if (c < cost[best]) best = d + REACH;
  }
  if (best == 0 || best == 2 * REACH || cost[best] > 0.35 * sum / (2 * REACH + 1)) return 0;
  double a = cost[best - 1], b = cost[best], c = cost[best + 1], q = a - 2 * b + c;
  *out = best - REACH + (q > 0 ? 0.5 * (a - c) / q : 0);
  return 1;
}

static double corr(const Fit* f) { return f->pp > 0 && f->mm > 0 ? f->pm / sqrt(f->pp * f->mm) : 0; }

// Compares the picture's motion since the previous frame with the gyroscope's; 0 when they contradict.
static int compare(Stab* s, int64_t before, int64_t now) {
  double seen[2];
  int ok[2] = {shifted(s->old_cols, s->cols, s->w, &seen[0]), shifted(s->old_rows, s->rows, s->h, &seen[1])};
  if (!ok[0] && !ok[1]) return 1;
  // Away from the middle a turn moves the picture further than in it, and the profiles see all of it: a
  // share found with a scene whose motion is known (stabilizetest.c).
  seen[0] /= 1 + 0.13 * pow(s->w / 2.0 / s->f, 2);
  seen[1] /= 1 + 0.13 * pow(s->h / 2.0 / s->f, 2);
  double told[SHIFTS][2];
  for (int i = 0; i < SHIFTS; i++) {
    int64_t by = (i - SHIFTS / 2) * SHIFT_STEP;
    Quat a, b;
    if (!orientation(s, before + by, &a) || !orientation(s, now + by, &b)) return 1;
    moved(s, a, b, told[i]);
  }
  int zero = SHIFTS / 2, used = zero + (int)(s->shift / SHIFT_STEP);
  for (int axis = 0; axis < 2; axis++) {
    double told0 = fabs(told[zero][axis]);
    // A phone held still tells nothing, whatever moves before it, and a fast turn is beyond the search.
    if (!ok[axis] || told0 > REACH * 0.75 || told0 < 1.5) continue;
    for (int i = 0; i < SHIFTS; i++) {
      Fit* f = &s->fit[i][axis];
      f->n++;
      f->pp += told[i][axis] * told[i][axis];
      f->mm += seen[axis] * seen[axis];
      f->pm += told[i][axis] * seen[axis];
    }
    // A wrist turns the phone about a point behind it, so the phone also moves sideways, and what is near
    // moves further than turning alone explains, in proportion. Follow that while it holds.
    Fit* r = &s->recent[axis];
    double p = told[used][axis], m = seen[axis];
    r->n = 0.985 * r->n + 1;
    r->pp = 0.985 * r->pp + p * p;
    r->mm = 0.985 * r->mm + m * m;
    r->pm = 0.985 * r->pm + p * m;
    double want = r->n > 25 && corr(r) > 0.93 ? fmin(1.25, fmax(0.9, r->pm / r->pp)) : 1;
    s->gain[axis] += 0.04 * (want - s->gain[axis]);
  }
  const Fit* x = &s->fit[zero][0], *y = &s->fit[zero][1];
  s->st.samples = (int)(x->n + y->n);
  double best = -2, all[SHIFTS];
  int pick = zero;
  for (int i = 0; i < SHIFTS; i++) {
    all[i] = (corr(&s->fit[i][0]) * x->n + corr(&s->fit[i][1]) * y->n) / (x->n + y->n + 1e-9);
    if (all[i] > best) { best = all[i]; pick = i; }
  }
  if (s->st.samples >= 90 && best > 0.8 && best > all[zero] + 0.005) s->shift = (pick - zero) * SHIFT_STEP;
  int strangers = 0;
  for (int axis = 0; axis < 2; axis++) {
    const Fit* f = &s->fit[pick][axis];
    s->st.corr[axis] = corr(f);
    s->st.slope[axis] = f->pp > 0 ? f->pm / f->pp : 0;
    if (f->n >= 60 && corr(f) < -0.4) return 0;
    strangers += f->n >= 90 && corr(f) < 0.25;
  }
  return strangers < 2;  // one axis alone may be fooled, by a scene of stripes for one
}

static void shrink(Stab* s, const uint8_t* src, int row) {
  uint8_t* t = s->small[0]; s->small[0] = s->small[1]; s->small[1] = t;
  int n = s->less, half = n / 2;
  for (int y = 0; y < s->sh; y++) {
    const uint8_t *p = src + (size_t)y * n * row, *q = p + (size_t)half * row;
    uint8_t* out = s->small[1] + (size_t)y * s->sw;
    for (int x = 0; x < s->sw; x++) out[x] = (uint8_t)((p[x * n] + p[x * n + half] + q[x * n] + q[x * n + half] + 2) >> 2);
  }
}

enum { FAR = 20, ACROSS = 72, DOWN = 54 };  // small pixels searched each way, and points compared
// How alike the small picture is to `was` when moved by (dx, dy): 1 is the same but for its brightness and contrast.
static float alike(const Stab* s, float was[DOWN][ACROSS], const int* px, const int* py, int dx, int dy, int step) {
  float a = 0, b = 0, c = 0, d = 0, e = 0;
  int n = 0;
  for (int j = 0; j < DOWN; j += step) {
    const uint8_t* p = s->small[1] + (size_t)(py[j] + dy) * s->sw + dx;
    for (int i = 0; i < ACROSS; i += step) {
      float o = was[j][i], v = p[px[i]];
      if (o < 0) continue;
      a += v; b += v * v; c += v * o; d += o; e += o * o;
      n++;
    }
  }
  double x = b - (double)a * a / (n + 1e-9), y = e - (double)d * d / (n + 1e-9);
  return x > 0 && y > 0 ? (float)((c - (double)a * d / n) / sqrt(x * y)) : 0;
}

// Whether the picture jumped from the previous one by more than the zoom and the turn from old to now explain: to where, in source pixels.
static int jumped(Stab* s, Quat old, Quat now, double out[2]) {
  double k = s->f / s->seen_f, g[2];
  if (!(k > 0.6 && k < 1.7)) return 0;
  moved(s, old, now, g);
  float was[DOWN][ACROSS], cost[2 * FAR + 1][2 * FAR + 1];
  int px[ACROSS], py[DOWN], n = 0;
  double sum = 0, sq = 0;
  for (int i = 0; i < ACROSS; i++) px[i] = FAR + 1 + i * (s->sw - 2 * FAR - 3) / (ACROSS - 1);
  for (int j = 0; j < DOWN; j++) py[j] = FAR + 1 + j * (s->sh - 2 * FAR - 3) / (DOWN - 1);
  for (int j = 0; j < DOWN; j++) for (int i = 0; i < ACROSS; i++) {
    double x = ((px[i] - s->sw / 2.0) - g[0] / s->less) / k + s->sw / 2.0, y = ((py[j] - s->sh / 2.0) - g[1] / s->less) / k + s->sh / 2.0;
    was[j][i] = -1;
    if (x < 0 || y < 0 || x >= s->sw - 1.01 || y >= s->sh - 1.01) continue;
    const uint8_t* p = s->small[0] + (size_t)(int)y * s->sw + (int)x;
    double a = x - (int)x, b = y - (int)y;
    was[j][i] = (float)((p[0] * (1 - a) + p[1] * a) * (1 - b) + (p[s->sw] * (1 - a) + p[s->sw + 1] * a) * b);
    sum += was[j][i]; sq += was[j][i] * was[j][i]; n++;
  }
  double spread = sq - sum * sum / (n + 1e-9);
  if (n < ACROSS * DOWN / 3 || spread < 60.0 * n) return 0;  // nothing to hold on to
  // The two lenses do not see the same brightness: only how alike the patterns are counts. First every second place by a
  // quarter of the points, then all around the best of them.
  int bx = 0, by = 0;
  float best = -1;
  for (int dy = -FAR; dy <= FAR; dy += 2) for (int dx = -FAR; dx <= FAR; dx += 2) {
    float c = alike(s, was, px, py, dx, dy, 2);
    if (c > best) { best = c; bx = dx; by = dy; }
  }
  int mx = bx, my = by;
  best = -1;
  for (int dy = my - 2; dy <= my + 2; dy++) for (int dx = mx - 2; dx <= mx + 2; dx++) {
    if (abs(dx) > FAR || abs(dy) > FAR) continue;
    float c = cost[dy + FAR][dx + FAR] = alike(s, was, px, py, dx, dy, 1);
    if (c > best) { best = c; bx = dx; by = dy; }
  }
  if (abs(bx - mx) == 2 || abs(by - my) == 2) return 0;  // no clear best
  float still = alike(s, was, px, py, 0, 0, 1);
  if (abs(bx) == FAR || abs(by) == FAR) return 0;
  const float* m = &cost[by + FAR][bx + FAR];
  double cx = m[-1] - 2 * m[0] + m[1], up = cost[by + FAR - 1][bx + FAR], down = cost[by + FAR + 1][bx + FAR], cy = up - 2 * m[0] + down;
  out[0] = (bx + (cx < 0 ? 0.5 * (m[-1] - m[1]) / cx : 0)) * s->less;
  out[1] = (by + (cy < 0 ? 0.5 * (up - down) / cy : 0)) * s->less;
  double far = hypot(out[0], out[1]), usual = s->usual;
  int jump = m[0] > 0.8 && 1 - still > 1.5 * (1 - m[0]) + 0.003 && far > s->w / 360.0 && far > 3 * usual
      && far > 0.35 * hypot(g[0], g[1]);  // of a fast turn the gyroscope tells the most, not all
  if (!jump && m[0] > 0.8) s->usual += 0.2 * (far - usual);
  // A change of lenses is over in three frames. What goes on is the phone moving sideways, or what it films.
  s->row = jump ? s->row + 1 : 0;
  return jump && s->row <= 4;
}

int stab_frame(Stab* s, const uint8_t* src, uint8_t* dst, int64_t ts, int64_t exposure, int64_t skew) {
  StabPicture p = {src, src + (size_t)s->w * s->h, s->w, s->w, 0};
  return stab_picture(s, &p, dst, ts, exposure, skew);
}

int stab_picture(Stab* s, const StabPicture* src, uint8_t* dst, int64_t ts, int64_t exposure, int64_t skew) {
  int64_t span = llabs(skew), first = ts + exposure / 2 + (skew < 0 ? span : 0) + s->shift;
  int64_t middle = first + skew / 2;
  Quat now, edge[3];
  double nodes[NODES][9];
  s->st.frames++;
  if (s->calm && enlarge(s, src, dst)) {
    s->last = 0;
    s->small_ok = 0;
    s->watch = 30;  // the lens is let go when a recording starts, and falls to its middle
    return 0;
  }
  // The camera changes its lens while it zooms or soon after. At any other time what jumps is what is filmed.
  if (s->small_ok && fabs(s->f / s->seen_f - 1) > 0.004) s->watch = 20;
  int compared = s->watch > 0 && s->small_ok && !s->off;
  if (s->watch > 0) s->watch--;
  if (!s->off) shrink(s, src->y, src->y_row);
  s->small_ok = !s->off;
  if (!s->off) profiles(s, src->y, src->y_row);
  int seen = !s->off && orientation(s, middle, &now);
  for (int r = 0; r < 3 && seen; r++) seen = orientation(s, first + skew * r / 2, &edge[r]);
  if (!seen) {
    if (!s->off) s->st.blind++;
    s->last = 0;
    for (int i = 0; i < NODES; i++) matrix((Quat){1, 0, 0, 0}, nodes[i]);
    warp(s, src, dst, nodes);
    return 1;
  }
  int64_t mine = middle - s->shift;
  double dt = (mine - s->last) * 1e-9;
  Quat old;
  int fine = 1;
  if (!s->last || dt <= 0 || dt > 0.5 || !orientation(s, s->last + s->shift, &old)) {
    s->view = now;
    memset(s->rate, 0, sizeof s->rate);
    memset(s->pace, 0, sizeof s->pace);
    memset(s->push, 0, sizeof s->push);
    double known = reach(s, middle);
    Quat then;
    if (known > 0 && orientation(s, middle + (int64_t)(known * 1e9), &then)) {  // a film that starts within a turn
      angles(mul(inv(now), then), s->rate);
      for (int i = 0; i < 3; i++) s->rate[i] /= known;
    }
    s->runs = 0;
  } else {
    Quat was = s->view;
    double in[2], out[2], jump[2];
    int changed = compared && jumped(s, old, now, jump);
    if (changed) {
      double v[3] = {jump[1] / s->f, -jump[0] / s->f, 0};
      Quat q = turn(v, 1);
      s->mount = unit(mul(s->mount, q));
      old = mul(old, q);
      now = mul(now, q);
      for (int r = 0; r < 3; r++) edge[r] = mul(edge[r], q);
      s->st.lenses++;
    }
    follow(s, old, now, edge, dt, middle);
    moved(s, old, now, in);
    moved(s, was, s->view, out);
    for (int i = 0; i < 2; i++) { in[i] /= 30 * dt; out[i] /= 30 * dt; }  // a dropped frame is not a shake
    if (s->runs++) {
      for (int i = 0; i < 2; i++) {
        s->sum_in += fabs(in[i] - s->was_in[i]);
        s->sum_out += fabs(out[i] - s->was_out[i]);
      }
    }
    memcpy(s->was_in, in, sizeof in);
    memcpy(s->was_out, out, sizeof out);
    fine = s->zoomed || changed || compare(s, s->last, mine);  // two pictures of different size do not compare
  }
  s->last = mine;
  s->seen_f = s->f;
  s->zoomed = 0;
  for (int i = 0; i < NODES; i++) {
    Quat q = now;
    orientation(s, first + skew * i / (NODES - 1), &q);
    matrix(mul(inv(q), s->view), nodes[i]);
  }
  warp(s, src, dst, nodes);
  if (fine) return 0;
  s->off = 1;  // only enlarged from here on
  return 2;
}

void stab_stats(const Stab* s, StabStats* out) {
  *out = s->st;
  int n = s->st.frames > 0 ? s->st.frames : 1;
  memcpy(out->gain, s->gain, sizeof s->gain);
  out->shift_ms = s->shift / 1e6;
  out->shake_in = s->sum_in / n;
  out->shake_out = s->sum_out / n;
}
void stab_view(const Stab* s, double q[4]) { q[0] = s->view.w; q[1] = s->view.x; q[2] = s->view.y; q[3] = s->view.z; }
