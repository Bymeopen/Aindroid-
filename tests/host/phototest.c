// SPDX-License-Identifier: GPL-3.0-or-later
// photo_nv12 (app/jni/photo.c): reads a size, whether to turn and the pixels, writes the picture.
#include <stdio.h>
#include <stdlib.h>
#include "../../app/jni/photo.h"

int main(int argc, char** argv) {
  if (argc != 4) return 2;
  int w = atoi(argv[1]), h = atoi(argv[2]), gap = 12;
  size_t row = 4 * (size_t)w + gap, in = row * h, size = (size_t)w * h * 3 / 2;
  unsigned char *from = malloc(in), *to = malloc(size);
  if (!from || !to || fread(from, 1, in, stdin) != in) return 2;
  photo_nv12(from, row, w, h, atoi(argv[3]), to);
  return fwrite(to, 1, size, stdout) != size;
}
