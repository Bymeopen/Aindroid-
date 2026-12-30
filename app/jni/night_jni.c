// SPDX-License-Identifier: GPL-3.0-or-later
// CameraNight.java's calls into night.c. The class makes them one at a time and checks the lengths.
#include <jni.h>
#include <stddef.h>
#include "night.h"

#define FN(name) JNICALL Java_dev_idroid_panel_CameraNight_##name

JNIEXPORT jlong FN(create)(JNIEnv* e, jclass type, jint w, jint h, jint frames) {
  (void)e; (void)type;
  return (jlong)(intptr_t)night_new(w, h, frames);
}

JNIEXPORT void FN(destroy)(JNIEnv* e, jclass type, jlong n) {
  (void)e; (void)type;
  night_free((Night*)(intptr_t)n);
}

JNIEXPORT jboolean FN(add)(JNIEnv* e, jclass type, jlong n, jbyteArray src, jint at, jlong ts) {
  (void)type;
  uint8_t* p = (*e)->GetPrimitiveArrayCritical(e, src, NULL);
  if (!p) return JNI_FALSE;
  int ok = night_add((Night*)(intptr_t)n, p + at, ts);
  (*e)->ReleasePrimitiveArrayCritical(e, src, p, JNI_ABORT);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void FN(finish)(JNIEnv* e, jclass type, jlong n, jdouble smooth, jdouble detail) {
  (void)e; (void)type;
  night_finish((Night*)(intptr_t)n, smooth, detail);
}

// Works on memory of its own: holding Java's for so long would stop the app's other threads.
JNIEXPORT jlong FN(merge)(JNIEnv* e, jclass type, jlong n, jbyteArray dst, jint at, jint size, jdouble target, jdoubleArray into) {
  (void)type;
  NightStats s;
  int64_t ts = 0;
  night_target((Night*)(intptr_t)n, target);
  if (target >= 0) night_tones((Night*)(intptr_t)n);
  const uint8_t* out = night_merge((Night*)(intptr_t)n, &ts, &s);
  if (!out) return 0;
  (*e)->SetByteArrayRegion(e, dst, at, size, (const jbyte*)out);
  double v[7 + 16] = {s.reference, s.used, s.kept, s.noise, s.shift, s.lift, s.stretch};
  for (int i = 0; i < 16; i++) v[7 + i] = s.sharp[i];
  if ((*e)->GetArrayLength(e, into) == 7 + 16) (*e)->SetDoubleArrayRegion(e, into, 0, 7 + 16, v);
  return ts;
}
