// SPDX-License-Identifier: GPL-3.0-or-later
//
// Several photos of a dark scene made into one with less noise. The sharpest is the reference. Every
// other one is laid on it tile by tile (the hand moves, and turns, between two photos), coarse to
// fine, and then averaged in, block by block, as far as it shows the same thing: where something
// moved, the difference is larger than noise explains and the reference stands alone.
#include "night.h"
#include <math.h>
#include <pthread.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

enum { MAX = 16, BANDS = 4, TILE = 64, BLOCK = 8, BINS = 8, FULL = 32 };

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
  uint8_t* out;
};

static void* one(void* p) { void** a = p; ((void (*)(Night*, int))a[0])(a[1], (int)(intptr_t)a[2]); return NULL; }
// Runs f for 0..items-1, BANDS at a time.
static void spread(Night* n, void (*f)(Night*, int), int items) {
  for (int at = 0; at < items; at += BANDS) {
    pthread_t t[BANDS];
    void* a[BANDS][3];
    int running[BANDS] = {0}, m = items - at < BANDS ? items - at : BANDS;
    for (int i = 0; i < m; i++) {
      a[i][0] = (void*)f; a[i][1] = n; a[i][2] = (void*)(intptr_t)(at + i);
      if (i) running[i] = !pthread_create(&t[i], NULL, one, a[i]);
    }
    for (int i = 0; i < m; i++) if (!running[i]) one(a[i]);
    for (int i = 0; i < m; i++) if (running[i]) pthread_join(t[i], NULL);
  }
}

Night* night_new(int w, int h, int frames) {
  if (w < 512 || h < 512 || w > 8192 || h > 8192 || w % 16 || h % 16 || frames < 1 || frames > MAX) return NULL;
  Night* n = calloc(1, sizeof *n);
  if (!n) return NULL;
  n->w = w; n->h = h; n->limit = frames;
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
  free(n->out);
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
  for (int by = n->bh * band / BANDS; by < n->bh * (band + 1) / BANDS; by++) {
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

const uint8_t* night_merge(Night* n, int64_t* ts, NightStats* st) {
  memset(st, 0, sizeof *st);
  if (!n->count) return NULL;
  *ts = n->ts[0];
  st->used = 1;
  st->sharp[0] = 1;
  size_t all = (size_t)n->bw * n->bh;
  n->out = n->out ? n->out : malloc((size_t)n->w * n->h * 3 / 2);
  int ok = n->out != NULL;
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
  if (n->count == 1 || !ok) return n->frame[0];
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
  spread(n, blend, BANDS);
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
  return n->out;
}
