// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.util.Log;

/**
 * Photos as the camera's JPEG: phones put their own processing (several frames, tone, sharpening) into those, and often not
 * into plain YUV. Taking JPEG stills for this is upstream's idea (#4632).
 */
final class CameraJpeg {
    private CameraJpeg() {}

    /** Decodes into `into` from `at` on, as the guest's camera takes it. False when it is not a photo of that size. */
    static boolean decode(byte[] jpeg, int width, int height, int turn, byte[] into, int at) {
        if (!DisplayLink.LOADED) return false;
        long start = System.nanoTime();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
        Bitmap photo = null;
        try {
            photo = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (photo == null || photo.getWidth() != width || photo.getHeight() != height) {
                Log.w("iDroidCamera", "JPEG photo of " + jpeg.length + " bytes is " + (photo == null ? "unreadable" : photo.getWidth() + "x" + photo.getHeight()));
                return false;
            }
            long decoded = System.nanoTime();
            if (!nv12(photo, turn, into, at)) return false;
            Log.i("iDroidCamera", "JPEG photo: " + jpeg.length / 1024 + " KB, decoded in " + (decoded - start) / 1_000_000 + " ms, converted in "
                    + (System.nanoTime() - decoded) / 1_000_000 + " ms");
            return true;
        } catch (OutOfMemoryError e) {
            Log.w("iDroidCamera", "no memory for the JPEG photo", e);
            return false;
        } finally {
            if (photo != null) photo.recycle();
        }
    }

    private static native boolean nv12(Bitmap photo, int turn, byte[] into, int at);
}
