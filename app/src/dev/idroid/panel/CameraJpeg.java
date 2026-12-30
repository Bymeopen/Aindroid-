// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decodes Camera2 ImageFormat.JPEG still captures into the guest provider's
 * [tag=1, timestamp, NV12] wire frame, applying EXIF orientation and software copyRotation.
 */
final class CameraJpeg {
    private static final int HEADER_BYTES = 1 + Long.BYTES;

    private CameraJpeg() {}

    static byte[] decodeToNv12Frame(byte[] jpegBytes, int wireW, int wireH,
                                    int copyRotation, long timestampNs) {
        if (jpegBytes == null || jpegBytes.length == 0 || wireW <= 0 || wireH <= 0
                || ((wireW | wireH) & 1) != 0) return null;
        int exifOrientation = ExifInterface.ORIENTATION_NORMAL;
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(jpegBytes));
            exifOrientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException ignored) {}

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length, opts);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) return null;

        int exifDeg = CameraYuv.exifRotationDegrees(exifOrientation);
        boolean flipH = CameraYuv.exifFlipHorizontal(exifOrientation);
        int rot = ((copyRotation % 360) + 360) % 360;
        int turned = (exifDeg + rot) % 360;
        if (!flipH && (turned == 0 || turned == 180 && DisplayLink.LOADED) && decoded.getWidth() == wireW && decoded.getHeight() == wireH) {
            try {
                return bitmapToNv12Frame(decoded, timestampNs, turned == 180);
            } finally {
                decoded.recycle();
            }
        }
        Bitmap target = null;
        try {
            target = transform(decoded, wireW, wireH, exifDeg, flipH, rot);
            decoded.recycle();
            decoded = null;
            return bitmapToNv12Frame(target, timestampNs, false);
        } finally {
            if (target != null) target.recycle();
            if (decoded != null) decoded.recycle();
        }
    }

    private static Bitmap transform(Bitmap src, int wireW, int wireH,
                                    int exifDeg, boolean flipH, int extraDeg) {
        int srcW = src.getWidth(), srcH = src.getHeight();
        Matrix m = new Matrix();
        m.postTranslate(-srcW * 0.5f, -srcH * 0.5f);
        if (flipH) m.postScale(-1f, 1f);
        if (exifDeg != 0) m.postRotate(exifDeg);
        if (extraDeg != 0) m.postRotate(extraDeg);

        int totalDeg = (exifDeg + extraDeg) % 360;
        boolean swapped = (totalDeg == 90 || totalDeg == 270);
        float rotW = swapped ? srcH : srcW;
        float rotH = swapped ? srcW : srcH;
        float scale = Math.max(wireW / rotW, wireH / rotH);
        m.postScale(scale, scale);
        m.postTranslate(wireW * 0.5f, wireH * 0.5f);

        Bitmap dst = Bitmap.createBitmap(wireW, wireH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(dst);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        canvas.drawBitmap(src, m, paint);
        return dst;
    }

    /** A frame that was sent or merged, for the next photo. Each is 19 MB: to collect those of a few photos stops the preview. */
    private static java.lang.ref.SoftReference<byte[]> spare;

    static synchronized void reuse(byte[] frame) { spare = new java.lang.ref.SoftReference<>(frame); }

    static synchronized byte[] room(int length) {
        byte[] f = spare == null ? null : spare.get();
        if (f == null || f.length != length) return new byte[length];
        spare = null;
        return f;
    }

    /** False when it cannot be told what the bitmap is made of. */
    private static native boolean convert(Bitmap from, boolean turned, byte[] into, int at);

    private static byte[] bitmapToNv12Frame(Bitmap bitmap, long timestampNs, boolean turned) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        byte[] frame = room(HEADER_BYTES + w * h * 3 / 2);
        frame[0] = 1;
        ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).putLong(1, timestampNs);
        if (DisplayLink.LOADED && convert(bitmap, turned, frame, HEADER_BYTES)) return frame;
        if (turned) return null;
        int[] twoRows = new int[w * 2];
        int yBase = HEADER_BYTES;
        int uvBase = HEADER_BYTES + w * h;
        for (int y = 0; y < h; y += 2) {
            bitmap.getPixels(twoRows, 0, w, 0, y, w, 2);
            CameraYuv.argbRowPairToNv12(twoRows, w, frame, yBase + y * w, uvBase + (y / 2) * w);
        }
        return frame;
    }
}
