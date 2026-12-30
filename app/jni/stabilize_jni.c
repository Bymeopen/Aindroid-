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

JNIEXPORT jintArray FN(threads)(JNIEnv* e, jclass type, jlong s) {
  (void)type;
  int tids[16];
  int n = stab_threads((Stab*)(intptr_t)s, tids, 16);
  jintArray a = (*e)->NewIntArray(e, n);
  if (a) (*e)->SetIntArrayRegion(e, a, 0, n, tids);
  return a;
}

JNIEXPORT void FN(gyro)(JNIEnv* e, jclass type, jlong s, jlong t, jfloat x, jfloat y, jfloat z) {
  (void)e; (void)type;
  stab_gyro((Stab*)(intptr_t)s, t, x, y, z);
}

JNIEXPORT void FN(calm)(JNIEnv* e, jclass type, jlong s, jboolean calm) {
  (void)e; (void)type;
  stab_calm((Stab*)(intptr_t)s, calm);
}

JNIEXPORT void FN(firm)(JNIEnv* e, jclass type, jlong s, jint amount) {
  (void)e; (void)type;
  stab_firm((Stab*)(intptr_t)s, amount);
}

JNIEXPORT void FN(ahead)(JNIEnv* e, jclass type, jlong s, jlong ns) {
  (void)e; (void)type;
  stab_ahead((Stab*)(intptr_t)s, ns);
}

JNIEXPORT void FN(zoom)(JNIEnv* e, jclass type, jlong s, jdouble focal, jdouble crop) {
  (void)e; (void)type;
  stab_zoom((Stab*)(intptr_t)s, focal, crop);
}

// The caller has checked both arrays' lengths.
JNIEXPORT jint FN(frame)(JNIEnv* e, jclass type, jlong s, jbyteArray src, jbyteArray dst, jint at, jlong ts, jlong exposure, jlong skew) {
  (void)type;
  jint result = -1;
  // Not the critical accessors: the warp takes a whole frame's time and waits for its workers, which a
  // critical section may not, and it holds up the garbage collector and with it the app's other threads.
  jbyte* in = (*e)->GetByteArrayElements(e, src, NULL);
  jbyte* out = in ? (*e)->GetByteArrayElements(e, dst, NULL) : NULL;
  if (out) {
    result = stab_frame((Stab*)(intptr_t)s, (uint8_t*)in, (uint8_t*)out + at, ts, exposure, skew);
    (*e)->ReleaseByteArrayElements(e, dst, out, 0);
  }
  if (in) (*e)->ReleaseByteArrayElements(e, src, in, JNI_ABORT);
  return result;
}

// Straight from the camera's buffers, without a copy: u and v are views of one plane of pairs. -1 when they are not.
JNIEXPORT jint FN(picture)(JNIEnv* e, jclass type, jlong s, jint w, jint h, jobject y, jint yRow, jobject u, jobject v, jint uvRow,
                           jbyteArray dst, jint at, jlong ts, jlong exposure, jlong skew) {
  (void)type;
  const uint8_t *py = (*e)->GetDirectBufferAddress(e, y), *pu = (*e)->GetDirectBufferAddress(e, u), *pv = (*e)->GetDirectBufferAddress(e, v);
  if (!py || !pu || !pv || (pu - pv != 1 && pv - pu != 1) || yRow < w || uvRow < w ||
      (*e)->GetDirectBufferCapacity(e, y) < (jlong)yRow * (h - 1) + w ||
      (*e)->GetDirectBufferCapacity(e, u) < (jlong)uvRow * (h / 2 - 1) + w - 1 ||
      (*e)->GetDirectBufferCapacity(e, v) < (jlong)uvRow * (h / 2 - 1) + w - 1) return -1;
  StabPicture p = {py, pu < pv ? pu : pv, yRow, uvRow, pv < pu};
  jbyte* out = (*e)->GetByteArrayElements(e, dst, NULL);
  if (!out) return -1;
  jint result = stab_picture((Stab*)(intptr_t)s, &p, (uint8_t*)out + at, ts, exposure, skew);
  (*e)->ReleaseByteArrayElements(e, dst, out, 0);
  return result;
}

JNIEXPORT void FN(stats)(JNIEnv* e, jclass type, jlong s, jdoubleArray into) {
  (void)type;
  StabStats t;
  stab_stats((const Stab*)(intptr_t)s, &t);
  double v[] = {t.frames, t.blind, t.clamped, t.samples, t.slope[0], t.slope[1], t.corr[0], t.corr[1], t.shift_ms, t.shake_in, t.shake_out, t.gain[0], t.gain[1], t.ahead_ms, t.lenses};
  if ((*e)->GetArrayLength(e, into) == sizeof v / sizeof *v) (*e)->SetDoubleArrayRegion(e, into, 0, sizeof v / sizeof *v, v);
}
