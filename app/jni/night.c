// SPDX-License-Identifier: GPL-3.0-or-later
//
// Several photos of a dark scene made into one with less noise. The sharpest is the reference. Every
// other one is laid on it tile by tile (the hand moves, and turns, between two photos), coarse to
// fine, and then averaged in, block by block, as far as it shows the same thing: where something
// moved, the difference is larger than noise explains and the reference stands alone.
#include "night.h"
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

enum { MAX = 16, BANDS = 6, STRIPS = 48, TILE = 64, BLOCK = 8, BINS = 8, FULL = 32, LEVELS = 1020 };

typedef struct { float x, y; } Vec;

struct Night {
  int w, h, limit, count, ref;
  uint8_t* frame[MAX];
  int64_t ts[MAX];
  uint8_t *quarter[MAX], *small[MAX];  // brightness at 1/4 and 1/16
  double sharp[MAX];
  int use[MAX];
  int tw, th, bw, bh;
  Vec all[MAX];          // the whole picture's move, at a quarter
  Vec* field[MAX];       // per tile, where the reference's tile lies in the frame
  int16_t* move[MAX];    // per block, the same in whole pixels
  uint8_t* weight[MAX];  // per block, 0 to FULL
  float *ms[MAX], *mean[MAX];  // per block, difference from the reference: mean square, and square of the mean
  double base_ms[BINS], base_mean[BINS];
  uint8_t *out, *done;
  float colour;  // noise of the colours against that of the brightness
  float smooth, detail;  // how much of the noise left is taken away, and how firmly fine detail is drawn: 1 as usual
  double target;  // average brightness wanted, or 0
  int tones;      // the merged one gets its contrast back
  uint8_t levels[256], colours[256];  // what stretch() makes of each
  int sw, sh;     // the picture at 1/16, for its light: brightness there is light_a * brightness + light_b
  float *light_a, *light_b;
  float curve[LEVELS + 1], gain[LEVELS + 1];
  float most;    // no more noise than this is believed: frames of different things differ by more than noise
};

typedef struct { Night* n; void (*f)(Night*, int); int items; atomic_int next; } Work;
static void* one(void* p) {
  Work* w = p;
  for (int i; (i = atomic_fetch_add(&w->next, 1)) < w->items;) w->f(w->n, i);
  return NULL;
}
// Runs f for 0..items-1, BANDS at a time. Each thread takes the next one as it is ready: the phone's cores are not equally fast.
static void spread(Night* n, void (*f)(Night*, int), int items) {
  Work w = {.n = n, .f = f, .items = items};
  pthread_t t[BANDS];
  int running = 1;
  while (running < BANDS && running < items && !pthread_create(&t[running], NULL, one, &w)) running++;
  one(&w);
  for (int i = 1; i < running; i++) pthread_join(t[i], NULL);
}

Night* night_new(int w, int h, int frames) {
  if (w < 512 || h < 512 || w > 8192 || h > 8192 || w % 16 || h % 16 || frames < 1 || frames > MAX) return NULL;
  Night* n = calloc(1, sizeof *n);
  if (!n) return NULL;
  n->w = w; n->h = h; n->limit = frames;
  n->smooth = n->detail = 1;
  n->tw = (w + TILE - 1) / TILE; n->th = (h + TILE - 1) / TILE;
  n->bw = w / BLOCK; n->bh = h / BLOCK;
  return n;
}
void night_free(Night* n) {
  if (!n) return;
  for (int i = 0; i < MAX; i++) {
    free(n->frame[i]); free(n->quarter[i]); free(n->small[i]); free(n->field[i]);
    free(n->move[i]); free(n->weight[i]); free(n->ms[i]); free(n->mean[i]);
  }
  free(n->out); free(n->done); free(n->light_a); free(n->light_b);
  free(n);
}
int night_add(Night* n, const uint8_t* nv12, int64_t ts) {
  if (n->count >= n->limit) return 0;
  size_t size = (size_t)n->w * n->h * 3 / 2;
  uint8_t* f = malloc(size);
  if (!f) return 0;
  memcpy(f, nv12, size);
  n->ts[n->count] = ts;
  n->frame[n->count++] = f;
  return 1;
}

static void shrink(const uint8_t* src, uint8_t* dst, int w, int h) {
  for (int y = 0; y < h / 4; y++) {
    const uint8_t* p = src + (size_t)4 * y * w;
    for (int x = 0; x < w / 4; x++) {
      int s = 8;
      for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) s += p[(size_t)j * w + 4 * x + i];
      dst[(size_t)y * (w / 4) + x] = (uint8_t)(s >> 4);
    }
  }
}

static void prepare(Night* n, int i) {
  int w = n->w, h = n->h, qw = w / 4, qh = h / 4;
  shrink(n->frame[i], n->quarter[i], w, h);
  shrink(n->quarter[i], n->small[i], qw, qh);
  // At a quarter noise is mostly averaged away and what a shaking hand blurs is not yet lost.
  const uint8_t* q = n->quarter[i];
  double sum = 0;
  for (int y = 0; y < qh - 1; y++) {
    int64_t row = 0;
    const uint8_t* p = q + (size_t)y * qw;
    for (int x = 0; x < qw - 1; x++) {
      int dx = p[x + 1] - p[x], dy = p[x + qw] - p[x];
      row += dx * dx + dy * dy;
    }
    sum += row;
  }
  n->sharp[i] = sum / ((double)qw * qh);
}

// Sum of differences of a size x size square, every other row, at x, y of a and at x+dx, y+dy of b.
// Parts outside the pictures are left out.
static uint32_t differ(const uint8_t* a, const uint8_t* b, int w, int h, int x, int y, int size, int dx, int dy) {
  int x0 = x > -dx ? x : -dx, y0 = y > -dy ? y : -dy, x1 = x + size, y1 = y + size;
  if (x0 < 0) x0 = 0;
  if (y0 < 0) y0 = 0;
  if (x1 > w) x1 = w;
  if (y1 > h) y1 = h;
  if (x1 > w - dx) x1 = w - dx;
  if (y1 > h - dy) y1 = h - dy;
  int area = (x1 - x0) * (y1 - y0);
  if (x1 <= x0 || y1 <= y0 || area * 4 < size * size) return UINT32_MAX;
  uint32_t sum = 0;
  area = (x1 - x0) * ((y1 - y0 + 1) / 2);
  int whole = size * (size / 2);
  for (int j = y0; j < y1; j += 2) {
    const uint8_t *p = a + (size_t)j * w, *q = b + (size_t)(j + dy) * w + dx;
    uint32_t row = 0;
    for (int i = x0; i < x1; i++) row += (uint32_t)abs(p[i] - q[i]);
    sum += row;
  }
  return area == whole ? sum : (uint32_t)((uint64_t)sum * whole / area);
}

// The best move within reach of (cx, cy); a little dearer the farther, so that plain areas stay with their neighbours.
static void search(const uint8_t* a, const uint8_t* b, int w, int h, int x, int y, int size, int cx, int cy, int reach,
                   double per_step, int fine, float* bx, float* by) {
  double best = 1e30;
  int mx = cx, my = cy;
  for (int dy = -reach; dy <= reach; dy++) for (int dx = -reach; dx <= reach; dx++) {
    uint32_t c = differ(a, b, w, h, x, y, size, cx + dx, cy + dy);
    if (c == UINT32_MAX) continue;
    double cost = c + per_step * size * size * sqrt(dx * dx + dy * dy);
    if (cost < best) { best = cost; mx = cx + dx; my = cy + dy; }
  }
  *bx = (float)mx; *by = (float)my;
  if (!fine) return;
  uint32_t m = differ(a, b, w, h, x, y, size, mx, my);
  uint32_t l = differ(a, b, w, h, x, y, size, mx - 1, my), r = differ(a, b, w, h, x, y, size, mx + 1, my);
  uint32_t u = differ(a, b, w, h, x, y, size, mx, my - 1), d = differ(a, b, w, h, x, y, size, mx, my + 1);
  if (m == UINT32_MAX) return;
  if (l != UINT32_MAX && r != UINT32_MAX && l > m && r > m) *bx += (float)(0.5 * ((double)l - r) / ((double)l + r - 2.0 * m));
  if (u != UINT32_MAX && d != UINT32_MAX && u > m && d > m) *by += (float)(0.5 * ((double)u - d) / ((double)u + d - 2.0 * m));
}

static float middle(float* v, int n) {
  for (int i = 1; i < n; i++) for (int j = i; j > 0 && v[j] < v[j - 1]; j--) { float t = v[j]; v[j] = v[j - 1]; v[j - 1] = t; }
  return v[n / 2];
}
static void settle(Vec* f, Vec* tmp, int tw, int th) {
  for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) {
    float a[9], b[9];
    int n = 0;
    for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
      if (x + i < 0 || y + j < 0 || x + i >= tw || y + j >= th) continue;
      a[n] = f[(y + j) * tw + x + i].x; b[n++] = f[(y + j) * tw + x + i].y;
    }
    tmp[y * tw + x] = (Vec){middle(a, n), middle(b, n)};
  }
  memcpy(f, tmp, sizeof(Vec) * tw * th);
}

static int bin(int brightness) { return brightness * BINS / 256; }

// The whole picture's move, from what most regions of it say, so that something large passing by does
// not carry it off. `from`: a frame next to it, already known; the hand does not jump between the two.
static void overall(Night* n, int i, int from) {
  enum { ACROSS = 6, DOWN = 4 };
  int w = n->w / 16, h = n->h / 16, size = w / ACROSS < h / DOWN ? w / ACROSS : h / DOWN, votes = 0;
  int cx = (int)lroundf(n->all[from].x / 4), cy = (int)lroundf(n->all[from].y / 4);
  const uint8_t* ref = n->small[n->ref];
  float vx[ACROSS * DOWN], vy[ACROSS * DOWN];
  for (int k = 0; k < ACROSS * DOWN; k++) {
    int x = (2 * (k % ACROSS) + 1) * w / ACROSS / 2 - size / 2, y = (2 * (k / ACROSS) + 1) * h / DOWN / 2 - size / 2;
    int64_t sum = 0, square = 0;
    for (int j = 0; j < size; j++) for (int e = 0; e < size; e++) { int v = ref[(y + j) * w + x + e]; sum += v; square += v * v; }
    double area = (double)size * size, spread = square / area - (sum / area) * (sum / area);
    if (spread < 4) continue;  // a plain region has no say
    search(ref, n->small[i], w, h, x, y, size, cx, cy, 8, 0.05, 1, &vx[votes], &vy[votes]);
    votes++;
  }
  n->all[i] = votes ? (Vec){4 * middle(vx, votes), 4 * middle(vy, votes)} : n->all[from];
}

// Lays frame i on the reference and measures, per block, how they differ.
static void align(Night* n, int i) {
  if (i == n->ref || !n->use[i]) return;
  int w = n->w, h = n->h, qw = w / 4, qh = h / 4, tw = n->tw, th = n->th;
  Vec* tmp = malloc(sizeof(Vec) * tw * th);
  if (!tmp) { n->use[i] = 0; return; }
  float gx = n->all[i].x, gy = n->all[i].y;
  Vec* f = n->field[i];
  for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) {
    Vec* v = &f[y * tw + x];
    search(n->quarter[n->ref], n->quarter[i], qw, qh, x * TILE / 4 - 8, y * TILE / 4 - 8, 32, (int)lroundf(gx), (int)lroundf(gy), 6,
           0.02, 1, &v->x, &v->y);
  }
  settle(f, tmp, tw, th);
  for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) {
    Vec* v = &f[y * tw + x];
    search(n->frame[n->ref], n->frame[i], w, h, x * TILE, y * TILE, TILE, (int)lroundf(v->x * 4), (int)lroundf(v->y * 4), 2, 0.025, 1,
           &v->x, &v->y);
  }
  settle(f, tmp, tw, th);
  free(tmp);
  const uint8_t *ref = n->frame[n->ref], *src = n->frame[i];
  for (int by = 0; by < n->bh; by++) for (int bx = 0; bx < n->bw; bx++) {
    float px = (bx * BLOCK + BLOCK / 2.0f) / TILE - 0.5f, py = (by * BLOCK + BLOCK / 2.0f) / TILE - 0.5f;
    px = px < 0 ? 0 : px > tw - 1 ? tw - 1 : px;
    py = py < 0 ? 0 : py > th - 1 ? th - 1 : py;
    int tx = (int)px, ty = (int)py, tx1 = tx + 1 < tw ? tx + 1 : tx, ty1 = ty + 1 < th ? ty + 1 : ty;
    float fx = px - tx, fy = py - ty;
    Vec a = f[ty * tw + tx], b = f[ty * tw + tx1], c = f[ty1 * tw + tx], d = f[ty1 * tw + tx1];
    int dx = (int)lroundf((a.x * (1 - fx) + b.x * fx) * (1 - fy) + (c.x * (1 - fx) + d.x * fx) * fy);
    int dy = (int)lroundf((a.y * (1 - fx) + b.y * fx) * (1 - fy) + (c.y * (1 - fx) + d.y * fx) * fy);
    int k = by * n->bw + bx, x = bx * BLOCK, y = by * BLOCK;
    n->move[i][2 * k] = (int16_t)dx;
    n->move[i][2 * k + 1] = (int16_t)dy;
    // One pixel to spare for the colours' rounding.
    if (x + dx < 2 || y + dy < 2 || x + dx + BLOCK > w - 2 || y + dy + BLOCK > h - 2) { n->ms[i][k] = -1; continue; }
    int sum = 0, square = 0;
    for (int j = 0; j < BLOCK; j++) {
      const uint8_t *p = ref + (size_t)(y + j) * w + x, *q = src + (size_t)(y + dy + j) * w + x + dx;
      for (int e = 0; e < BLOCK; e++) { int t = q[e] - p[e]; sum += t; square += t * t; }
    }
    // Colours too: something can move before a background as bright as itself.
    int cu = 0, cv = 0;
    const uint8_t *cr = ref + (size_t)w * h, *cs = src + (size_t)w * h;
    int ox = (dx + (dx > 0)) / 2, oy = (dy + (dy > 0)) / 2;
    for (int j = 0; j < BLOCK / 2; j++) {
      const uint8_t *p = cr + (size_t)(y / 2 + j) * w + x, *q = cs + (size_t)(y / 2 + oy + j) * w + x + 2 * ox;
      for (int e = 0; e < BLOCK; e += 2) { cu += q[e] - p[e]; cv += q[e + 1] - p[e + 1]; }
    }
    float m = sum / 64.0f, mu = cu / 16.0f, mv = cv / 16.0f;
    n->ms[i][k] = square / 64.0f;
    n->mean[i][k] = m * m + mu * mu + mv * mv;
  }
}

static int level(const Night* n, int k) {  // brightness of the reference's block
  int bx = k % n->bw, by = k / n->bw;
  return n->quarter[n->ref][(size_t)by * 2 * (n->w / 4) + bx * 2];
}

// The value a share of the blocks stay under, by brightness, over [0, top).
static void typical(const Night* n, const float* v, double top, double share, double out[BINS]) {
  enum { CELLS = 1024 };
  int (*hist)[CELLS] = calloc(BINS, sizeof *hist);
  for (int b = 0; b < BINS; b++) out[b] = 0;
  if (!hist) return;
  int total[BINS] = {0};
  for (int k = 0; k < n->bw * n->bh; k++) {
    if (v[k] < 0) continue;
    int b = bin(level(n, k)), c = (int)(sqrt(v[k] / top) * CELLS);  // finer for small values
    hist[b][c < CELLS ? c : CELLS - 1]++;
    total[b]++;
  }
  for (int b = 0; b < BINS; b++) {
    int seen = 0;
    if (total[b] < 200) continue;
    for (int c = 0; c < CELLS; c++) if ((seen += hist[b][c]) >= total[b] * share) {
      out[b] = (c + 0.5) * (c + 0.5) / CELLS / CELLS * top;
      break;
    }
  }
  free(hist);
}

static double falling(double r, double from, double to) { return r <= from ? 1 : r >= to ? 0 : (to - r) / (to - from); }

static void weigh(Night* n, int i) {
  if (i == n->ref || !n->use[i]) return;
  int all = n->bw * n->bh;
  uint8_t* raw = malloc(all);
  if (!raw) { n->use[i] = 0; return; }
  for (int k = 0; k < all; k++) {
    int b = bin(level(n, k));
    raw[k] = n->ms[i][k] < 0 ? 0 : (uint8_t)lround(FULL * falling(n->ms[i][k] / n->base_ms[b], 2.2, 5) * falling(n->mean[i][k] / n->base_mean[b], 6, 16));
  }
  // What moves is larger than a block: a doubtful block makes its neighbours doubtful.
  for (int y = 0; y < n->bh; y++) for (int x = 0; x < n->bw; x++) {
    int k = y * n->bw + x, low = raw[k], sum = 0, c = 0;
    for (int j = -1; j <= 1; j++) for (int e = -1; e <= 1; e++) {
      if (x + e < 0 || y + j < 0 || x + e >= n->bw || y + j >= n->bh) continue;
      sum += raw[k + j * n->bw + e];
      c++;
    }
    int around = sum / c;
    n->weight[i][k] = (uint8_t)(low < around ? low : around);
  }
  for (int k = 0; k < all; k++) if (n->ms[i][k] < 0) n->weight[i][k] = 0;
  free(raw);
}

static void blend(Night* n, int band) {
  int w = n->w, bw = n->bw;
  uint16_t *sum = malloc(sizeof(uint16_t) * w * BLOCK);
  uint8_t* out = n->out;
  const uint8_t* ref = n->frame[n->ref];
  size_t uv = (size_t)w * n->h;
  for (int by = n->bh * band / STRIPS; by < n->bh * (band + 1) / STRIPS; by++) {
    int y = by * BLOCK;
    if (!sum) {
      memcpy(out + (size_t)y * w, ref + (size_t)y * w, (size_t)w * BLOCK);
      memcpy(out + uv + (size_t)y / 2 * w, ref + uv + (size_t)y / 2 * w, (size_t)w * BLOCK / 2);
      continue;
    }
    for (int colour = 0; colour < 2; colour++) {
      int rows = colour ? BLOCK / 2 : BLOCK;
      size_t at = colour ? uv + (size_t)y / 2 * w : (size_t)y * w;
      const uint8_t* p = ref + at;
      for (int e = 0; e < w * rows; e++) sum[e] = (uint16_t)(p[e] * (FULL / 2));
      // The reference counts as one frame; everything is in halves of FULL to stay within 16 bits.
      for (int bx = 0; bx < bw; bx++) {
        int total = FULL / 2;
        for (int i = 0; i < n->count; i++) {
          if (i == n->ref || !n->use[i]) continue;
          int k = by * bw + bx, g = n->weight[i][k] / 2;
          if (!g) continue;
          int dx = n->move[i][2 * k], dy = n->move[i][2 * k + 1];
          if (colour) { dx = (dx + (dx > 0)) / 2 * 2; dy = (dy + (dy > 0)) / 2; }
          total += g;
          for (int j = 0; j < rows; j++) {
            const uint8_t* q = n->frame[i] + at + (ptrdiff_t)(j + dy) * w + bx * BLOCK + dx;
            uint16_t* s = sum + (size_t)j * w + bx * BLOCK;
            for (int e = 0; e < BLOCK; e++) s[e] = (uint16_t)(s[e] + q[e] * g);
          }
        }
        uint32_t inverse = ((1u << 20) + total / 2) / total;
        for (int j = 0; j < rows; j++) {
          uint8_t* o = out + at + (size_t)j * w + bx * BLOCK;
          const uint16_t* s = sum + (size_t)j * w + bx * BLOCK;
          for (int e = 0; e < BLOCK; e++) {
            uint32_t v = (s[e] * inverse + (1u << 19)) >> 20;
            o[e] = (uint8_t)(v > 255 ? 255 : v);
          }
        }
      }
    }
  }
  free(sum);
}

// What noise is left after the merging, in the brightness at this value, for a pixel made of `total` halves of FULL.
static void left(const Night* n, float sigma[256]) {
  for (int v = 0; v < 256; v++) {
    double p = v * BINS / 256.0 - 0.5;
    int a = p < 0 ? 0 : (int)p, b = a + 1 < BINS ? a + 1 : a;
    double f = p < 0 ? 0 : p - a;
    sigma[v] = fminf(n->most, (float)sqrt((n->base_ms[a] * (1 - f) + n->base_ms[b] * f) / 2));  // two frames differ by the noise of both
  }
}

// The noise of the colours, as a share of the brightness's: from how much neighbours differ within the reference, taking the
// quieter part of the picture, where nothing but noise makes them differ.
static float colours(Night* n) {
  enum { CELLS = 64 };
  int hy[CELLS * 8] = {0}, hc[CELLS * 8] = {0}, all = 0;
  const uint8_t *y = n->frame[n->ref], *c = y + (size_t)n->w * n->h;
  for (int by = 1; by < n->bh - 1; by += 2) for (int bx = 1; bx < n->bw - 1; bx += 2) {
    int a = 0, b = 0;
    for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) {
      const uint8_t *p = y + (size_t)(by * BLOCK + 2 * j) * n->w + bx * BLOCK + 2 * i, *q = c + (size_t)(by * BLOCK / 2 + j) * n->w + bx * BLOCK + 2 * i;
      a += abs(p[0] - p[1]);
      b += abs(q[0] - q[2]);
    }
    hy[a < CELLS * 8 ? a : CELLS * 8 - 1]++;
    hc[b < CELLS * 8 ? b : CELLS * 8 - 1]++;
    all++;
  }
  int seen = 0, a = 0, b = 0;
  while (a < CELLS * 8 - 1 && (seen += hy[a]) < all * 3 / 10) a++;
  seen = 0;
  while (b < CELLS * 8 - 1 && (seen += hc[b]) < all * 3 / 10) b++;
  n->most = 2.5f * (a + 1) / 16;
  float share = (b + 1.0f) / (a + 1.0f);
  return share < 0.3f ? 0.3f : share > 1.5f ? 1.5f : share;
}

// How many frames a block is made of.
static float frames(const Night* n, int k) {
  int sum = FULL;
  for (int i = 0; i < n->count; i++) if (i != n->ref && n->use[i]) sum += n->weight[i][k];
  return (float)sum / FULL;
}

// The camera's own noise reduction is off for these photos: at high sensitivity it washes a colour over the edge of what
// is as bright as its surroundings. So what the merging leaves is taken away here: a pixel becomes the mean of those
// around it that differ by no more than noise does, brightness and colours alike. Fine detail is then drawn a little firmer.
// Rows at a time, with plain loops that the compiler turns into vector instructions: 12 million pixels, each with 24 others.
static void finish(Night* n, int band) {
  int w = n->w, h = n->h, from = n->bh * band / STRIPS * BLOCK, to = n->bh * (band + 1) / STRIPS * BLOCK;
  const uint8_t *y0 = n->out, *c0 = n->out + (size_t)w * h;
  uint8_t *y1 = n->done, *c1 = n->done + (size_t)w * h;
  float sigma[256];
  left(n, sigma);
  for (int y = from; y < to; y += BLOCK) for (int x = 0; x < w; x += BLOCK) {
    float f = 1 / sqrtf(frames(n, y / BLOCK * n->bw + x / BLOCK));
    int inside = x >= 4 && y >= 4 && x + BLOCK + 4 <= w && y + BLOCK + 4 <= h;
    float s = sigma[y0[(size_t)(y + 4) * w + x + 4]] * f;
    const int32_t firm = (int32_t)(102 * n->detail + 0.5f);  // of 256: two fifths as usual
    // Triangles instead of bell curves; at 2.5 times the noise another pixel is something else.
    int16_t reach = (int16_t)(2.5f * s * n->smooth * 16 + 0.5f), soft = (int16_t)(s * 1.5f + 0.5f);
    for (int j = y; j < y + BLOCK; j++) {
      const uint8_t* p = y0 + (size_t)j * w + x;
      uint8_t* o = y1 + (size_t)j * w + x;
      if (!inside || reach < 16) { memcpy(o, p, BLOCK); continue; }
      int32_t sum[BLOCK], total[BLOCK];
      int16_t near[BLOCK] = {0};
      for (int i = 0; i < BLOCK; i++) { total[i] = reach; sum[i] = reach * p[i]; }
      for (int b = -2; b <= 2; b++) for (int a = -2; a <= 2; a++) {
        const uint8_t* q = p + (ptrdiff_t)b * w + a;
        if (a || b) for (int i = 0; i < BLOCK; i++) {
          int16_t d = (int16_t)(q[i] - p[i]), t = (int16_t)(reach - 16 * (d < 0 ? -d : d));
          t = t < 0 ? 0 : t;
          sum[i] += t * q[i];
          total[i] += t;
        }
        if (a * a <= 1 && b * b <= 1) for (int i = 0; i < BLOCK; i++) near[i] = (int16_t)(near[i] + q[i]);
      }
      for (int i = 0; i < BLOCK; i++) {
        int32_t flat = (int32_t)((float)sum[i] / (float)total[i] + 0.5f), detail = p[i] - (((near[i] + 4) * 7282) >> 16);  // a ninth
        int32_t size = (detail < 0 ? -detail : detail) - soft;  // more than noise
        size = size < 0 ? 0 : size > 24 ? 24 : size;
        size = size * firm / 256;
        flat += detail < 0 ? -size : size;
        o[i] = (uint8_t)(flat < 0 ? 0 : flat > 255 ? 255 : flat);
      }
    }
  }
  // Colours: a wider look, as the eye forgives less detail there but no stains.
  enum { EDGE = 6, PART = 256 };
  int cw = w / 2, ch = h / 2;
  int16_t reach[PART], bright[PART];
  int32_t su[PART], sv[PART], total[PART];
  for (int y = from / 2; y < to / 2; y++) {
    const uint8_t *row = c0 + (size_t)y * w, *lit = y0 + (size_t)2 * y * w;
    uint8_t* o = c1 + (size_t)y * w;
    memcpy(o, row, w);
    if (y < EDGE || y >= ch - EDGE) continue;
    for (int at = EDGE; at < cw - EDGE; at += PART) {
      int m = cw - EDGE - at < PART ? cw - EDGE - at : PART, any = 0;
      float few = 1;
      const uint8_t *p = row + 2 * at, *l = lit + 2 * at;
      for (int x = 0, k = -1; x < m; x++) {
        int block = y / (BLOCK / 2) * n->bw + (at + x) / (BLOCK / 2);
        if (block != k) { few = n->colour / sqrtf(frames(n, block)); k = block; }
        float s = sigma[l[2 * x]];
        reach[x] = (int16_t)(5 * s * few * n->smooth * 16 + 0.5f);
        bright[x] = (int16_t)(1 + 6 * s);
        if (reach[x] < 16) reach[x] = 1;
        any |= reach[x] > 1;
        total[x] = reach[x];
        su[x] = reach[x] * p[2 * x];
        sv[x] = reach[x] * p[2 * x + 1];
      }
      if (!any) continue;
      for (int b = -EDGE; b <= EDGE; b += 3) for (int a = -EDGE; a <= EDGE; a += 3) {
        if (!a && !b) continue;
        const uint8_t *q = p + (ptrdiff_t)b * w + 2 * a, *g = l + (ptrdiff_t)2 * b * w + 2 * a;
        for (int x = 0; x < m; x++) {
          int16_t du = (int16_t)(q[2 * x] - p[2 * x]), dv = (int16_t)(q[2 * x + 1] - p[2 * x + 1]), dl = (int16_t)(g[2 * x] - l[2 * x]);
          du = du < 0 ? -du : du; dv = dv < 0 ? -dv : dv; dl = dl < 0 ? -dl : dl;
          int16_t t = (int16_t)(reach[x] - 16 * (du + dv));
          t = t < 0 || dl > bright[x] ? 0 : t;
          su[x] += t * q[2 * x];
          sv[x] += t * q[2 * x + 1];
          total[x] += t;
        }
      }
      for (int x = 0; x < m; x++) {
        float k = 1 / (float)total[x];
        o[2 * (at + x)] = (uint8_t)(int32_t)((float)su[x] * k + 0.5f);
        o[2 * (at + x) + 1] = (uint8_t)(int32_t)((float)sv[x] * k + 0.5f);
      }
    }
  }
}

void night_target(Night* n, double mean) { n->target = mean; }
void night_tones(Night* n) { n->tones = 1; }
void night_finish(Night* n, double smooth, double detail) {
  n->smooth = (float)fmin(2, fmax(0, smooth));
  n->detail = (float)fmin(2, fmax(0, detail));
}

// The mean of the (2r+1)^2 around each point, as far as they lie inside. `tmp` is as large.
static void around(const float* from, float* to, float* tmp, int w, int h, int r) {
  for (int turn = 0; turn < 2; turn++) {
    const float* p = turn ? tmp : from;
    float* o = turn ? to : tmp;
    int length = turn ? h : w, lines = turn ? w : h, step = turn ? w : 1, line = turn ? 1 : w;
    for (int l = 0; l < lines; l++) {
      double sum = 0;
      int n = 0;
      for (int i = 0; i < r && i < length; i++, n++) sum += p[l * line + i * step];
      for (int i = 0; i < length; i++) {
        if (i + r < length) { sum += p[l * line + (i + r) * step]; n++; }
        if (i - r - 1 >= 0) { sum -= p[l * line + (i - r - 1) * step]; n--; }
        o[l * line + i * step] = (float)(sum / n);
      }
    }
  }
}

// Photos taken darker, to keep what lamps and sky would lose, are made as bright as the scene was seen: the light in the
// picture goes along a curve that lifts the dark most and leaves white where it is, and the detail on it is kept. The light is
// what remains of the picture without its detail but with its large edges, or there would be halos around them (He et al.,
// "Guided Image Filtering", 2010, with the picture as its own guide). False when there is nothing to do.
static int lighting(Night* n) {
  const uint8_t* y = n->done;
  int w = n->w, sw = n->sw = w / 16, sh = n->sh = n->h / 16, all = sw * sh, r = (sw < sh ? sw : sh) / 16;
  float* v = malloc(sizeof(float) * all * 5);
  n->light_a = malloc(sizeof(float) * all);
  n->light_b = malloc(sizeof(float) * all);
  if (!v || !n->light_a || !n->light_b) { free(v); return 0; }
  float *square = v + all, *mean = v + 2 * all, *squares = v + 3 * all, *tmp = v + 4 * all;
  int counts[256] = {0};
  for (int k = 0; k < all; k++) {
    int sum = 0;
    for (int j = 0; j < 16; j++) {
      const uint8_t* p = y + (size_t)(k / sw * 16 + j) * w + k % sw * 16;
      for (int i = 0; i < 16; i++) sum += p[i];
      counts[p[j]]++;
    }
    v[k] = sum / (256 * 255.0f);
    square[k] = v[k] * v[k];
  }
  // 1 - (1 - v)^p: found by halving, as a larger p is always brighter.
  double low = 1, high = 2.1, p = 1;
  for (int turn = 0; turn < 12; turn++) {
    double sum = 0;
    p = (low + high) / 2;
    for (int i = 0; i < 256; i++) sum += counts[i] * (1 - pow(1 - i / 255.0, p));
    if (sum * 255 / (all * 16.0) < n->target) low = p; else high = p;
  }
  if (p < 1.03) { free(v); return 0; }
  for (int i = 0; i <= LEVELS; i++) {
    double b = (i ? i : 0.5) / LEVELS, f = 1 - pow(1 - b, p);
    n->curve[i] = i ? (float)(255 * f) : 0;
    n->gain[i] = (float)(f / b);
  }
  around(v, mean, tmp, sw, sh, r);
  around(square, squares, tmp, sw, sh, r);
  for (int k = 0; k < all; k++) {
    float spread = squares[k] - mean[k] * mean[k];
    if (spread < 0) spread = 0;
    square[k] = spread / (spread + 0.005f);
    v[k] = (1 - square[k]) * mean[k];
  }
  around(square, n->light_a, tmp, sw, sh, r);
  around(v, n->light_b, tmp, sw, sh, r);
  free(v);
  return 1;
}

static void lit(Night* n, int band) {
  int w = n->w, sw = n->sw, sh = n->sh;
  float *a = malloc(sizeof(float) * (sw + 2) * 2), *b = a + sw + 2;
  if (!a) return;
  for (int y = n->bh * band / STRIPS * BLOCK; y < n->bh * (band + 1) / STRIPS * BLOCK; y++) {
    float at = (y - 7.5f) / 16;
    at = at < 0 ? 0 : at > sh - 1 ? sh - 1 : at;
    int k = (int)at < sh - 2 ? (int)at : sh - 2;
    float f = at - k;
    for (int i = 0; i < sw; i++) {
      int e = k * sw + i;
      a[i + 1] = n->light_a[e] + f * (n->light_a[e + sw] - n->light_a[e]);
      b[i + 1] = LEVELS * (n->light_b[e] + f * (n->light_b[e + sw] - n->light_b[e]));
    }
    a[0] = a[1]; b[0] = b[1]; a[sw + 1] = a[sw]; b[sw + 1] = b[sw];
    uint8_t *row = n->done + (size_t)y * w, *c = y % 2 ? NULL : n->done + (size_t)w * n->h + (size_t)y / 2 * w;
    for (int x = 0; x < w; x++) {
      int i = (x + 8) / 16;
      float g = ((x + 8) % 16 + 0.5f) / 16, v = row[x];
      float light = (a[i] + g * (a[i + 1] - a[i])) * v * (LEVELS / 255.0f) + b[i] + g * (b[i + 1] - b[i]);
      int l = light < 0 ? 0 : light > LEVELS ? LEVELS : (int)(light + 0.5f);
      float gain = n->gain[l], o = n->curve[l] + (v - l * (255.0f / LEVELS)) * gain + 0.5f;
      row[x] = (uint8_t)(o < 0 ? 0 : o > 255 ? 255 : o);
      if (c && x % 2 == 0) for (int e = 0; e < 2; e++) {
        float q = 128.5f + (c[x + e] - 128) * gain;
        c[x + e] = (uint8_t)(q < 0 ? 0 : q > 255 ? 255 : q);
      }
    }
  }
  free(a);
}

// Several photos of a dark scene come out flat: nothing in them is black, and nothing white. The darkest that there is goes
// towards black and the brightest towards white, both by a bounded amount, or a wall in the dark would become a white one.
static void stretched(Night* n, int band) {
  int w = n->w;
  for (int y = n->bh * band / STRIPS * BLOCK; y < n->bh * (band + 1) / STRIPS * BLOCK; y++) {
    uint8_t *row = n->done + (size_t)y * w, *c = y % 2 ? NULL : n->done + (size_t)w * n->h + (size_t)y / 2 * w;
    for (int x = 0; x < w; x++) row[x] = n->levels[row[x]];
    if (c) for (int x = 0; x < w; x++) c[x] = n->colours[c[x]];
  }
}
static double stretch(Night* n) {
  int counts[256] = {0}, all = 0, black = 0, white = 255;
  for (int y = 0; y < n->h; y += 8) for (int x = 0; x < n->w; x += 8, all++) counts[n->done[(size_t)y * n->w + x]]++;
  for (int sum = 0; black < 255 && (sum += counts[black]) < all * 0.003; black++);
  for (int sum = 0; white > 0 && (sum += counts[white]) < all * 0.003; white--);
  double cut = fmin(16, fmax(0, black - 4)), gain = fmin(1.35, 235 / fmax(1, white - cut));
  if (gain < 1.03) {
    if (cut < 3) return 1;
    gain = 1;  // white is there already: it stays where it is, and the rest is spread below it
    if (white > cut + 1) gain = white / (white - cut);
  }
  for (int i = 0; i < 256; i++) {
    double v = fmax(0, i - cut) * gain, c = 128 + (i - 128) * fmin(gain, 1.25);
    n->levels[i] = (uint8_t)(v > 255 ? 255 : v + 0.5);
    n->colours[i] = (uint8_t)(c < 0 ? 0 : c > 255 ? 255 : c + 0.5);
  }
  spread(n, stretched, STRIPS);
  return gain;
}

static const uint8_t* brighten(Night* n, NightStats* st) {
  st->lift = 1;
  if (n->target > 0 && lighting(n)) {
    spread(n, lit, STRIPS);
    st->lift = n->gain[0];
  }
  st->stretch = n->tones ? stretch(n) : 1;
  return n->done;
}

const uint8_t* night_merge(Night* n, int64_t* ts, NightStats* st) {
  memset(st, 0, sizeof *st);
  if (!n->count) return NULL;
  *ts = n->ts[0];
  st->used = 1;
  st->sharp[0] = 1;
  size_t all = (size_t)n->bw * n->bh;
  n->out = n->out ? n->out : malloc((size_t)n->w * n->h * 3 / 2);
  n->done = n->done ? n->done : malloc((size_t)n->w * n->h * 3 / 2);
  int ok = n->out && n->done;
  for (int i = 0; i < n->count && ok; i++) {
    n->quarter[i] = malloc((size_t)n->w * n->h / 16);
    n->small[i] = malloc((size_t)n->w * n->h / 256);
    n->field[i] = malloc(sizeof(Vec) * n->tw * n->th);
    n->move[i] = calloc(all, 2 * sizeof(int16_t));
    n->weight[i] = calloc(all, 1);
    n->ms[i] = malloc(all * sizeof(float));
    n->mean[i] = calloc(all, sizeof(float));
    ok = n->quarter[i] && n->small[i] && n->field[i] && n->move[i] && n->weight[i] && n->ms[i] && n->mean[i];
  }
  st->lift = 1;
  if (n->count == 1 || !ok) {
    if (!n->done) return n->frame[0];
    memcpy(n->done, n->frame[0], (size_t)n->w * n->h * 3 / 2);
    return brighten(n, st);
  }
  spread(n, prepare, n->count);
  n->ref = 0;
  // Sooner is better, unless a later one is clearly sharper: the moment pressed is the one wanted.
  for (int i = 1; i < n->count; i++) if (n->sharp[i] > n->sharp[n->ref] * 1.03) n->ref = i;
  for (int i = 0; i < n->count; i++) {
    st->sharp[i] = n->sharp[i] / (n->sharp[n->ref] + 1e-9);
    n->use[i] = st->sharp[i] > 0.6;  // a blurred one would blur the photo
  }
  for (int i = n->ref + 1; i < n->count; i++) overall(n, i, i - 1);
  for (int i = n->ref - 1; i >= 0; i--) overall(n, i, i + 1);
  spread(n, align, n->count);
  // What two frames of the same thing differ by is noise: of all frames, the one that agrees best tells.
  for (int b = 0; b < BINS; b++) n->base_ms[b] = n->base_mean[b] = 1e30;
  for (int i = 0; i < n->count; i++) {
    if (i == n->ref || !n->use[i]) continue;
    double a[BINS], b[BINS];
    typical(n, n->ms[i], 2000, 0.4, a);
    typical(n, n->mean[i], 400, 0.4, b);
    for (int k = 0; k < BINS; k++) {
      if (a[k] > 0 && a[k] < n->base_ms[k]) n->base_ms[k] = a[k];
      if (b[k] > 0 && b[k] < n->base_mean[k]) n->base_mean[k] = b[k];
    }
  }
  double sum = 0;
  int bins = 0;
  for (int b = 0; b < BINS; b++) {
    // Never so tolerant that a frame laid wrong would pass for a noisy one, nor so strict that rounding counts.
    if (n->base_ms[b] < 1e29) { sum += sqrt(n->base_ms[b]); bins++; }
    n->base_ms[b] = n->base_ms[b] > 1e29 ? 12 : fmin(300, fmax(2, n->base_ms[b]));
    n->base_mean[b] = n->base_mean[b] > 1e29 ? 1 : fmin(6, fmax(0.3, n->base_mean[b]));
  }
  st->noise = bins ? sum / bins : 0;
  spread(n, weigh, n->count);
  spread(n, blend, STRIPS);
  n->colour = colours(n);
  spread(n, finish, STRIPS);
  double kept = 0;
  for (int i = 0; i < n->count; i++) {
    if (i == n->ref || !n->use[i]) continue;
    int64_t g = 0;
    for (size_t k = 0; k < all; k++) g += n->weight[i][k];
    kept += (double)g / all / FULL;
    st->used += g > 0;
    for (int k = 0; k < n->tw * n->th; k++) st->shift = fmax(st->shift, hypot(n->field[i][k].x, n->field[i][k].y));
  }
  st->kept = kept / (n->count - 1);
  st->reference = n->ref;
  *ts = n->ts[n->ref];
  return brighten(n, st);
}
