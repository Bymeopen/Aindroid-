// SPDX-License-Identifier: GPL-3.0-or-later
// CameraSteady.java's calls into stabilize.c. The class makes them one at a time.
#include <jni.h>
#include <stddef.h>
#include "stabilize.h"

#define FN(name) JNICALL Java_dev_idroid_panel_CameraSteady_##name

JNIEXPORT jlong FN(create)(JNIEnv* e, jclass type, jint sw, jint sh, jint w, jint h, jdouble focal, jdoubleArray axes, jdouble crop) {
  (void)type;
  double a[9];
  if ((*e)->GetArrayLength(e, axes) != 9) return 0;
  (*e)->GetDoubleArrayRegion(e, axes, 0, 9, a);
  return (jlong)(intptr_t)stab_new(sw, sh, w, h, focal, a, crop);
}

JNIEXPORT void FN(destroy)(JNIEnv* e, jclass type, jlong s) {
  (void)e; (void)type;
  stab_free((Stab*)(intptr_t)s);
}

JNIEXPORT void FN(gyro)(JNIEnv* e, jclass type, jlong s, jlong t, jfloat x, jfloat y, jfloat z) {
  (void)e; (void)type;
  stab_gyro((Stab*)(intptr_t)s, t, x, y, z);
}

JNIEXPORT void FN(zoom)(JNIEnv* e, jclass type, jlong s, jdouble focal, jdouble crop) {
  (void)e; (void)type;
  stab_zoom((Stab*)(intptr_t)s, focal, crop);
}

// The caller has checked both arrays' lengths.
JNIEXPORT jint FN(frame)(JNIEnv* e, jclass type, jlong s, jbyteArray src, jbyteArray dst, jint at, jlong ts, jlong exposure, jlong skew) {
  (void)type;
  jint result = -1;
  uint8_t* in = (*e)->GetPrimitiveArrayCritical(e, src, NULL);
  uint8_t* out = in ? (*e)->GetPrimitiveArrayCritical(e, dst, NULL) : NULL;
  if (out) {
    result = stab_frame((Stab*)(intptr_t)s, in, out + at, ts, exposure, skew);
    (*e)->ReleasePrimitiveArrayCritical(e, dst, out, 0);
  }
  if (in) (*e)->ReleasePrimitiveArrayCritical(e, src, in, JNI_ABORT);
  return result;
}

JNIEXPORT void FN(stats)(JNIEnv* e, jclass type, jlong s, jdoubleArray into) {
  (void)type;
  StabStats t;
  stab_stats((const Stab*)(intptr_t)s, &t);
  double v[] = {t.frames, t.blind, t.clamped, t.samples, t.slope[0], t.slope[1], t.corr[0], t.corr[1], t.shift_ms, t.shake_in, t.shake_out, t.gain[0], t.gain[1]};
  if ((*e)->GetArrayLength(e, into) == sizeof v / sizeof *v) (*e)->SetDoubleArrayRegion(e, into, 0, sizeof v / sizeof *v, v);
}
