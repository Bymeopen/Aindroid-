// SPDX-License-Identifier: GPL-3.0-or-later
// CameraJpeg.java's call into photo.c.
#include <android/bitmap.h>
#include <jni.h>
#include "photo.h"

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_CameraJpeg_nv12(JNIEnv* e, jclass type, jobject bitmap, jint turn, jbyteArray dst, jint at) {
  (void)type;
  AndroidBitmapInfo i;
  void* pixels;
  if (AndroidBitmap_getInfo(e, bitmap, &i) || i.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || (i.width | i.height) & 1 || at < 0 ||
      (jlong)(*e)->GetArrayLength(e, dst) - at < (jlong)i.width * i.height * 3 / 2 || AndroidBitmap_lockPixels(e, bitmap, &pixels)) return JNI_FALSE;
  uint8_t* out = (*e)->GetPrimitiveArrayCritical(e, dst, NULL);
  if (out) {
    photo_nv12(pixels, i.stride, (int)i.width, (int)i.height, turn, out + at);
    (*e)->ReleasePrimitiveArrayCritical(e, dst, out, 0);
  }
  AndroidBitmap_unlockPixels(e, bitmap);
  return out ? JNI_TRUE : JNI_FALSE;
}
