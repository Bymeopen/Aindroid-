// SPDX-License-Identifier: GPL-3.0-or-later
// CameraTune.java's calls into look.c.
#include <jni.h>
#include <stdlib.h>
#include "look.h"

#define FN(name) JNICALL Java_dev_idroid_panel_CameraTune_##name

// `into`: 768 bytes, the tables of the brightness and the two colours.
JNIEXPORT void FN(make)(JNIEnv* e, jclass type, jbyteArray into, jdouble contrast, jdouble saturation, jdouble warmth, jdouble light, jdouble shadows, jdouble highlights) {
  (void)type;
  Look l;
  if ((*e)->GetArrayLength(e, into) != sizeof l) return;
  look_make(&l, contrast, saturation, warmth, light, shadows, highlights);
  (*e)->SetByteArrayRegion(e, into, 0, sizeof l, (const jbyte*)&l);
}

JNIEXPORT void FN(apply)(JNIEnv* e, jclass type, jbyteArray tables, jbyteArray picture, jint at, jint w, jint h) {
  (void)type;
  Look l;
  if ((*e)->GetArrayLength(e, tables) != sizeof l || at < 0 || w <= 0 || h <= 0 || ((w | h) & 1) ||
      (jlong)w * h * 3 / 2 > (*e)->GetArrayLength(e, picture) - at) return;
  (*e)->GetByteArrayRegion(e, tables, 0, sizeof l, (jbyte*)&l);
  uint8_t* p = (*e)->GetPrimitiveArrayCritical(e, picture, NULL);
  if (!p) return;
  look_apply(&l, p + at, w, h);
  (*e)->ReleasePrimitiveArrayCritical(e, picture, p, 0);
}
