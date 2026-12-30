// SPDX-License-Identifier: GPL-3.0-or-later
// CameraJpeg.java's call into photo.c.
#include <android/bitmap.h>
#include <jni.h>
#include "photo.h"

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_CameraJpeg_convert(JNIEnv* e, jclass type, jobject bitmap, jboolean turned, jbyteArray into, jint at) {
  (void)type;
  AndroidBitmapInfo b;
  if (AndroidBitmap_getInfo(e, bitmap, &b) || b.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !b.width || !b.height ||
      ((b.width | b.height) & 1) || at < 0 || (jlong)b.width * b.height * 3 / 2 > (*e)->GetArrayLength(e, into) - at) return 0;
  void* pixels;
  if (AndroidBitmap_lockPixels(e, bitmap, &pixels)) return 0;
  uint8_t* p = (*e)->GetPrimitiveArrayCritical(e, into, NULL);
  if (p) {
    photo_nv12(pixels, b.stride, (int)b.width, (int)b.height, turned, p + at);
    (*e)->ReleasePrimitiveArrayCritical(e, into, p, 0);
  }
  AndroidBitmap_unlockPixels(e, bitmap);
  return p != NULL;
}
